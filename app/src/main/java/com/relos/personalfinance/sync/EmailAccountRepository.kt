package com.relos.personalfinance.sync

import com.relos.personalfinance.data.EmailAccountDraft
import com.relos.personalfinance.data.EmailAccountEntity
import com.relos.personalfinance.data.EmailAttachmentImportEntity
import com.relos.personalfinance.data.EmailAttachmentImportStatus
import com.relos.personalfinance.data.EmailProviderPresets
import com.relos.personalfinance.data.EmailVerificationStatus
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import com.relos.personalfinance.importer.StatementParser
import com.relos.personalfinance.importer.ZipExtractResult
import com.relos.personalfinance.importer.ZipStatementExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID

data class EmailSyncSummary(
    val checkedAccounts: Int,
    val importedAttachments: Int,
    val skippedAttachments: Int,
    val failedAttachments: Int,
    val errors: List<String> = emptyList(),
    val pendingPasswordAttachments: Int = 0,
)

data class UnlockAttachmentResult(
    val attachmentName: String,
    val importedFiles: Int,
    val importedEvents: Int,
    val skippedExistingEvents: Int,
)

/** 本地邮箱账户、验证和附件同步的业务层。 */
class EmailAccountRepository(
    private val database: FinanceDatabase,
    private val sourceDirectory: File,
    private val secretStore: EmailSecretStore,
    private val mailClient: EmailMailClient = EmailMailClient(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val dao get() = database.dao()
    private val importRepository = ImportRepository(database, sourceDirectory, clock)
    private val reconciliationRepository = ReconciliationRepository(database)
    private val pendingZipDirectory get() = File(sourceDirectory, "email_pending")

    fun accountsFlow(): Flow<List<EmailAccountEntity>> = dao.emailAccountsFlow()

    fun pendingPasswordAttachmentsFlow(): Flow<List<EmailAttachmentImportEntity>> =
        dao.pendingPasswordEmailAttachmentsFlow()

    suspend fun addAndSendVerification(draft: EmailAccountDraft): Result<String> = withContext(Dispatchers.IO) {
        val email = draft.email.trim().lowercase()
        require(email.contains('@') && email.substringAfter('@').contains('.')) { "请输入有效邮箱地址" }
        val password = draft.password.trim()
        require(password.isNotBlank()) { "请输入邮箱应用专用密码" }
        require(draft.imapHost.isNotBlank() && draft.smtpHost.isNotBlank()) { "请填写 IMAP 和 SMTP 服务器" }
        val id = UUID.randomUUID().toString()
        val secretAlias = "email:$id"
        val now = clock()
        val account = EmailAccountEntity(
            accountId = id,
            email = email,
            displayName = draft.displayName.trim().ifBlank { email.substringBefore('@') },
            provider = EmailProviderPresets.forAddress(email).provider,
            username = email,
            imapHost = draft.imapHost.trim(),
            imapPort = draft.imapPort,
            imapSsl = draft.imapSsl,
            smtpHost = draft.smtpHost.trim(),
            smtpPort = draft.smtpPort,
            smtpSsl = draft.smtpSsl,
            smtpStartTls = draft.smtpStartTls,
            secretAlias = secretAlias,
            verificationStatus = EmailVerificationStatus.PENDING.name,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
        )
        secretStore.put(secretAlias, password)
        try {
            dao.insertEmailAccount(account)
            sendVerificationInternal(account)
            Result.success(id)
        } catch (error: Throwable) {
            runCatching { dao.deleteEmailAccount(id) }
            secretStore.delete(secretAlias)
            Result.failure(IllegalStateException(toUserMessage(error), error))
        }
    }

    suspend fun resendVerification(accountId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val account = dao.emailAccount(accountId)?.let { normalizeKnownProviderSettings(it) }
            ?: return@withContext Result.failure(IllegalArgumentException("邮箱不存在"))
        runCatching { sendVerificationInternal(account) }
            .fold(
                onSuccess = { Result.success(Unit) },
                onFailure = { Result.failure(IllegalStateException(toUserMessage(it), it)) },
            )
    }

    /** 编辑已绑定邮箱的服务器或授权码，并重新走一次邮箱验证。 */
    suspend fun updateAndSendVerification(accountId: String, draft: EmailAccountDraft): Result<Unit> =
        withContext(Dispatchers.IO) {
            val current = dao.emailAccount(accountId)
                ?: return@withContext Result.failure(IllegalArgumentException("邮箱不存在"))
            val email = draft.email.trim().lowercase()
            require(email.contains('@') && email.substringAfter('@').contains('.')) { "请输入有效邮箱地址" }
            val password = draft.password.trim()
            require(password.isNotBlank()) { "请输入邮箱应用专用密码" }
            require(draft.imapHost.isNotBlank() && draft.smtpHost.isNotBlank()) { "请填写 IMAP 和 SMTP 服务器" }
            val now = clock()
            val updated = current.copy(
                email = email,
                displayName = draft.displayName.trim().ifBlank { email.substringBefore('@') },
                provider = EmailProviderPresets.forAddress(email).provider,
                username = email,
                imapHost = draft.imapHost.trim(),
                imapPort = draft.imapPort,
                imapSsl = draft.imapSsl,
                smtpHost = draft.smtpHost.trim(),
                smtpPort = draft.smtpPort,
                smtpSsl = draft.smtpSsl,
                smtpStartTls = draft.smtpStartTls,
                verificationStatus = EmailVerificationStatus.PENDING.name,
                verificationCodeHash = null,
                verificationRequestedAtEpochMs = null,
                verifiedAtEpochMs = null,
                lastSyncError = null,
                updatedAtEpochMs = now,
            )
            val previousPassword = secretStore.get(current.secretAlias)
            secretStore.put(current.secretAlias, password)
            try {
                dao.updateEmailAccount(updated)
                sendVerificationInternal(updated)
                Result.success(Unit)
            } catch (error: Throwable) {
                // 邮箱地址重复等更新前错误不能让旧凭证被新密码覆盖。
                val persisted = dao.emailAccount(accountId)
                if (persisted?.email != email) {
                    previousPassword?.let { secretStore.put(current.secretAlias, it) }
                        ?: secretStore.delete(current.secretAlias)
                }
                Result.failure(IllegalStateException(toUserMessage(error, updated), error))
            }
        }

    suspend fun checkVerification(accountId: String): Result<Boolean> = withContext(Dispatchers.IO) {
        val account = dao.emailAccount(accountId)?.let { normalizeKnownProviderSettings(it) }
            ?: return@withContext Result.failure(IllegalArgumentException("邮箱不存在"))
        val password = secretStore.get(account.secretAlias)
            ?: return@withContext Result.failure(IllegalStateException("邮箱凭证已失效，请重新绑定"))
        val code = secretStore.get(verificationAlias(account.secretAlias))
            ?: return@withContext Result.failure(IllegalStateException("没有待验证的验证码，请重新发送验证邮件"))
        try {
            val requestedAt = account.verificationRequestedAtEpochMs ?: 0L
            val found = mailClient.hasVerificationMessage(account, password, code, requestedAt)
            if (found) {
                dao.updateEmailAccount(
                    account.copy(
                        verificationStatus = EmailVerificationStatus.VERIFIED.name,
                        verificationCodeHash = null,
                        verifiedAtEpochMs = clock(),
                        lastSyncError = null,
                        updatedAtEpochMs = clock(),
                    ),
                )
                secretStore.delete(verificationAlias(account.secretAlias))
            }
            Result.success(found)
        } catch (error: Throwable) {
            val message = toUserMessage(error, account)
            dao.updateEmailAccount(account.copy(lastSyncError = message, updatedAtEpochMs = clock()))
            Result.failure(IllegalStateException(message, error))
        }
    }

    /** 用户从邮箱复制验证码后直接确认；验证码只与本次请求的哈希比对，不落明文数据库。 */
    suspend fun verifyCode(accountId: String, code: String): Result<Boolean> = withContext(Dispatchers.IO) {
        val account = dao.emailAccount(accountId)?.let { normalizeKnownProviderSettings(it) }
            ?: return@withContext Result.failure(IllegalArgumentException("邮箱不存在"))
        val normalized = code.trim()
        if (!Regex("\\d{6}").matches(normalized)) return@withContext Result.success(false)
        val expected = account.verificationCodeHash
            ?: return@withContext Result.failure(IllegalStateException("没有待验证的验证码，请重新发送验证邮件"))
        if (sha256(normalized) != expected) return@withContext Result.success(false)
        val password = secretStore.get(account.secretAlias)
            ?: return@withContext Result.failure(IllegalStateException("邮箱凭证已失效，请重新绑定"))
        try {
            mailClient.testImapConnection(account, password)
        } catch (error: Throwable) {
            val message = toUserMessage(error, account)
            dao.updateEmailAccount(account.copy(lastSyncError = message, updatedAtEpochMs = clock()))
            return@withContext Result.failure(
                IllegalStateException("验证码正确，但 $message。请确认已开启 IMAP 服务并使用客户端授权码。", error),
            )
        }
        val now = clock()
        dao.updateEmailAccount(
            account.copy(
                verificationStatus = EmailVerificationStatus.VERIFIED.name,
                verificationCodeHash = null,
                verifiedAtEpochMs = now,
                lastSyncError = null,
                updatedAtEpochMs = now,
            ),
        )
        secretStore.delete(verificationAlias(account.secretAlias))
        Result.success(true)
    }

    suspend fun delete(accountId: String): Boolean = withContext(Dispatchers.IO) {
        val account = dao.emailAccount(accountId) ?: return@withContext false
        val pending = dao.pendingPasswordEmailAttachmentsOfAccount(accountId)
        val deleted = dao.deleteEmailAccount(accountId) > 0
        if (deleted) {
            secretStore.delete(account.secretAlias)
            secretStore.delete(verificationAlias(account.secretAlias))
            pending.forEach { deletePendingZipFile(it.localFilePath) }
            dao.deletePendingPasswordEmailAttachmentsOfAccount(accountId)
        }
        deleted
    }

    suspend fun setEnabled(accountId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        dao.emailAccount(accountId)?.let { dao.updateEmailAccount(it.copy(enabled = enabled, updatedAtEpochMs = clock())) }
    }

    /**
     * 使用用户输入的解压码在内存中解压已缓存的邮件加密 ZIP，提取内部的 CSV/PDF 并直接导入。
     * 解压码绝不保存、不写入数据库或日志；成功后立即删除临时加密压缩包。
     */
    suspend fun unlockPendingAttachment(sha256: String, password: String): Result<UnlockAttachmentResult> =
        withContext(Dispatchers.IO) {
            val cleanPassword = password.trim()
            if (cleanPassword.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("请输入解压码"))
            }
            val record = dao.emailAttachmentBySha(sha256)
                ?: return@withContext Result.failure(IllegalArgumentException("找不到这条待解锁的邮件附件"))
            if (record.status == EmailAttachmentImportStatus.IMPORTED) {
                return@withContext Result.failure(IllegalStateException("这份邮件账单已经导入过了"))
            }
            val cachedFile = record.localFilePath?.let(::File)
            if (cachedFile == null || !cachedFile.isFile) {
                dao.updateEmailAttachmentImport(
                    record.copy(
                        status = EmailAttachmentImportStatus.FAILED,
                        localFilePath = null,
                        errorMessage = "本地缓存的压缩包已不存在，请重新检查邮箱获取",
                    ),
                )
                return@withContext Result.failure(
                    IllegalStateException("本地缓存的压缩包已不存在，请先点击「检查所有已验证邮箱」重新拉取"),
                )
            }
            val zipBytes = runCatching { cachedFile.readBytes() }.getOrElse {
                return@withContext Result.failure(IllegalStateException("读取本地压缩包失败，请重试"))
            }
            val extracted = ZipStatementExtractor.extract(
                zipFileName = record.attachmentName,
                zipBytes = zipBytes,
                password = cleanPassword,
                tempDir = sourceDirectory,
            )
            when (extracted) {
                is ZipExtractResult.WrongPassword ->
                    Result.failure(IllegalArgumentException("解压密码不正确，请核对申请记录中的解压码后重试"))
                is ZipExtractResult.PasswordRequired ->
                    Result.failure(IllegalArgumentException("请输入解压码"))
                is ZipExtractResult.Unsupported ->
                    Result.failure(IllegalStateException(extracted.reason))
                is ZipExtractResult.Extracted -> {
                    val provider = resolveProviderForRecord(record)
                    val batch = importStatementInputs(provider, extracted.entries)
                    if (batch.importedFiles > 0) {
                        dao.updateEmailAttachmentImport(
                            record.copy(
                                status = EmailAttachmentImportStatus.IMPORTED,
                                attemptId = batch.lastAttemptId,
                                localFilePath = null,
                                errorMessage = null,
                            ),
                        )
                        deletePendingZipFile(record.localFilePath)
                        Result.success(
                            UnlockAttachmentResult(
                                attachmentName = record.attachmentName,
                                importedFiles = batch.importedFiles,
                                importedEvents = batch.importedEvents,
                                skippedExistingEvents = batch.skippedExistingEvents,
                            ),
                        )
                    } else {
                        val reason = batch.lastError ?: "解压成功，但账单解析失败"
                        dao.updateEmailAttachmentImport(record.copy(errorMessage = reason))
                        Result.failure(IllegalStateException(reason))
                    }
                }
            }
        }

    /** 忽略一条待解锁加密邮件附件：删除本地缓存压缩包并标记 DISMISSED，后续同步不再重复拉取。 */
    suspend fun dismissPendingAttachment(sha256: String): Boolean = withContext(Dispatchers.IO) {
        val record = dao.emailAttachmentBySha(sha256) ?: return@withContext false
        deletePendingZipFile(record.localFilePath)
        dao.updateEmailAttachmentImport(
            record.copy(
                status = EmailAttachmentImportStatus.DISMISSED,
                localFilePath = null,
                errorMessage = null,
            ),
        )
        true
    }

    suspend fun syncAll(): EmailSyncSummary = withContext(Dispatchers.IO) {
        val accounts = dao.emailAccountsOnce().filter {
            it.enabled && it.verificationStatus == EmailVerificationStatus.VERIFIED.name
        }
        var imported = 0
        var skipped = 0
        var pendingPassword = 0
        var failed = 0
        val errors = mutableListOf<String>()
        accounts.forEach { rawAccount ->
            val account = normalizeKnownProviderSettings(rawAccount)
            try {
                val result = syncAccount(account)
                imported += result.imported
                skipped += result.skipped
                pendingPassword += result.pendingPassword
                failed += result.failed
            } catch (error: Throwable) {
                val message = toUserMessage(error, account)
                errors += "${account.email}：$message"
                failed++
                // 连接失败时不要推进游标，否则修复凭证后新一轮同步会跳过此前未读的账单。
                dao.updateEmailAccount(account.copy(lastSyncError = message, updatedAtEpochMs = clock()))
            }
        }
        EmailSyncSummary(
            checkedAccounts = accounts.size,
            importedAttachments = imported,
            skippedAttachments = skipped,
            failedAttachments = failed,
            errors = errors,
            pendingPasswordAttachments = pendingPassword,
        )
    }

    private suspend fun sendVerificationInternal(account: EmailAccountEntity) {
        val password = secretStore.get(account.secretAlias) ?: error("邮箱凭证已失效，请重新绑定")
        val code = randomCode()
        val requestedAt = clock()
        secretStore.put(verificationAlias(account.secretAlias), code)
        try {
            mailClient.sendVerification(account, password, code)
            dao.updateEmailAccount(
                account.copy(
                    verificationStatus = EmailVerificationStatus.PENDING.name,
                    verificationCodeHash = sha256(code),
                    verificationRequestedAtEpochMs = requestedAt,
                    lastSyncError = null,
                    updatedAtEpochMs = clock(),
                ),
            )
        } catch (error: Throwable) {
            secretStore.delete(verificationAlias(account.secretAlias))
            dao.updateEmailAccount(
                account.copy(
                    verificationStatus = EmailVerificationStatus.ERROR.name,
                    lastSyncError = toUserMessage(error),
                    updatedAtEpochMs = clock(),
                ),
            )
            throw error
        }
    }

    private data class AccountSyncCounts(
        val imported: Int,
        val skipped: Int,
        val pendingPassword: Int,
        val failed: Int,
    )

    private data class BatchImportOutcome(
        val importedFiles: Int,
        val importedEvents: Int,
        val skippedExistingEvents: Int,
        val lastAttemptId: String?,
        val lastError: String?,
    )

    private suspend fun syncAccount(account: EmailAccountEntity): AccountSyncCounts {
        val password = secretStore.get(account.secretAlias) ?: error("邮箱凭证已失效，请重新绑定")
        val skipDownloadMessageKeys = dao.emailAttachmentImports(account.accountId, limit = 200)
            .filter { record ->
                record.status == EmailAttachmentImportStatus.IMPORTED ||
                    record.status == EmailAttachmentImportStatus.DISMISSED ||
                    (
                        record.status == EmailAttachmentImportStatus.PENDING_PASSWORD &&
                            record.localFilePath?.let { File(it).isFile } == true
                        )
            }
            .map { it.messageKey }
            .toSet()
        val attachments = mailClient.fetchBillAttachments(
            account = account,
            password = password,
            sinceEpochMs = account.lastSyncAtEpochMs,
            skipDownloadMessageKeys = skipDownloadMessageKeys,
        )
        var imported = 0
        var skipped = 0
        var pendingPassword = 0
        var failed = 0
        attachments.forEach { attachment ->
            val sha = StatementParser.sha256(attachment.bytes)
            val existing = dao.emailAttachmentBySha(sha)
            if (
                existing?.status == EmailAttachmentImportStatus.IMPORTED ||
                existing?.status == EmailAttachmentImportStatus.DISMISSED
            ) {
                skipped++
                return@forEach
            }
            if (
                existing?.status == EmailAttachmentImportStatus.PENDING_PASSWORD &&
                existing.localFilePath?.let { File(it).isFile } == true
            ) {
                skipped++
                return@forEach
            }
            val isZip = attachment.fileName.lowercase(Locale.ROOT).endsWith(".zip")
            val record = if (isZip) {
                handleZipAttachment(account, attachment, sha, existing) { kind ->
                    when (kind) {
                        "IMPORTED" -> imported++
                        "PENDING_PASSWORD" -> pendingPassword++
                        else -> failed++
                    }
                }
            } else {
                val batch = importStatementInputs(
                    attachment.provider,
                    listOf(StatementInput(attachment.fileName, attachment.bytes, attachment.mimeType)),
                )
                if (batch.importedFiles > 0) {
                    imported++
                    EmailAttachmentImportEntity(
                        accountId = account.accountId,
                        messageKey = existing?.messageKey ?: attachment.messageKey,
                        attachmentSha256 = sha,
                        attachmentName = attachment.fileName,
                        subject = attachment.subject,
                        receivedAtEpochMs = attachment.receivedAtEpochMs,
                        status = EmailAttachmentImportStatus.IMPORTED,
                        attemptId = batch.lastAttemptId,
                        createdAtEpochMs = existing?.createdAtEpochMs ?: clock(),
                        providerId = attachment.provider.name,
                    )
                } else {
                    failed++
                    EmailAttachmentImportEntity(
                        accountId = account.accountId,
                        messageKey = existing?.messageKey ?: attachment.messageKey,
                        attachmentSha256 = sha,
                        attachmentName = attachment.fileName,
                        subject = attachment.subject,
                        receivedAtEpochMs = attachment.receivedAtEpochMs,
                        status = EmailAttachmentImportStatus.FAILED,
                        attemptId = batch.lastAttemptId,
                        errorMessage = batch.lastError ?: "附件解析失败",
                        createdAtEpochMs = existing?.createdAtEpochMs ?: clock(),
                        providerId = attachment.provider.name,
                    )
                }
            }
            if (existing == null) {
                dao.insertEmailAttachmentImport(record)
            } else {
                // 失败记录允许重试；成功/已忽略/已缓存待解锁记录在上面直接跳过。
                dao.updateEmailAttachmentImport(record)
            }
        }
        // 解析失败的附件保留在本次同步窗口内，下一次检查可以重试；待输密码的加密 ZIP 已落盘缓存，不阻塞游标推进。
        val nextSyncAt = if (failed == 0) clock() else account.lastSyncAtEpochMs
        val syncError = if (failed > 0) "有 $failed 个邮件附件导入失败，已保留待下次重试" else null
        dao.updateEmailAccount(account.copy(lastSyncAtEpochMs = nextSyncAt, lastSyncError = syncError, updatedAtEpochMs = clock()))
        return AccountSyncCounts(imported, skipped, pendingPassword, failed)
    }

    private suspend fun handleZipAttachment(
        account: EmailAccountEntity,
        attachment: DownloadedEmailAttachment,
        sha: String,
        existing: EmailAttachmentImportEntity?,
        onOutcome: (String) -> Unit,
    ): EmailAttachmentImportEntity {
        val messageKey = existing?.messageKey ?: attachment.messageKey
        val createdAt = existing?.createdAtEpochMs ?: clock()
        return when (
            val extracted = ZipStatementExtractor.extract(
                zipFileName = attachment.fileName,
                zipBytes = attachment.bytes,
                password = null,
                tempDir = sourceDirectory,
            )
        ) {
            is ZipExtractResult.Extracted -> {
                val batch = importStatementInputs(attachment.provider, extracted.entries)
                if (batch.importedFiles > 0) {
                    onOutcome("IMPORTED")
                    EmailAttachmentImportEntity(
                        accountId = account.accountId,
                        messageKey = messageKey,
                        attachmentSha256 = sha,
                        attachmentName = attachment.fileName,
                        subject = attachment.subject,
                        receivedAtEpochMs = attachment.receivedAtEpochMs,
                        status = EmailAttachmentImportStatus.IMPORTED,
                        attemptId = batch.lastAttemptId,
                        createdAtEpochMs = createdAt,
                        providerId = attachment.provider.name,
                    )
                } else {
                    onOutcome("FAILED")
                    EmailAttachmentImportEntity(
                        accountId = account.accountId,
                        messageKey = messageKey,
                        attachmentSha256 = sha,
                        attachmentName = attachment.fileName,
                        subject = attachment.subject,
                        receivedAtEpochMs = attachment.receivedAtEpochMs,
                        status = EmailAttachmentImportStatus.FAILED,
                        attemptId = batch.lastAttemptId,
                        errorMessage = batch.lastError ?: "压缩包内账单解析失败",
                        createdAtEpochMs = createdAt,
                        providerId = attachment.provider.name,
                    )
                }
            }
            is ZipExtractResult.PasswordRequired -> {
                val pendingFile = savePendingZipFile(sha, attachment.bytes)
                onOutcome("PENDING_PASSWORD")
                EmailAttachmentImportEntity(
                    accountId = account.accountId,
                    messageKey = messageKey,
                    attachmentSha256 = sha,
                    attachmentName = attachment.fileName,
                    subject = attachment.subject,
                    receivedAtEpochMs = attachment.receivedAtEpochMs,
                    status = EmailAttachmentImportStatus.PENDING_PASSWORD,
                    createdAtEpochMs = createdAt,
                    providerId = attachment.provider.name,
                    localFilePath = pendingFile.absolutePath,
                    passwordHint = attachment.passwordHint ?: EmailMailClient.defaultPasswordHint(attachment.provider),
                )
            }
            is ZipExtractResult.Unsupported -> {
                onOutcome("FAILED")
                EmailAttachmentImportEntity(
                    accountId = account.accountId,
                    messageKey = messageKey,
                    attachmentSha256 = sha,
                    attachmentName = attachment.fileName,
                    subject = attachment.subject,
                    receivedAtEpochMs = attachment.receivedAtEpochMs,
                    status = EmailAttachmentImportStatus.FAILED,
                    errorMessage = extracted.reason,
                    createdAtEpochMs = createdAt,
                    providerId = attachment.provider.name,
                )
            }
            is ZipExtractResult.WrongPassword -> {
                onOutcome("FAILED")
                EmailAttachmentImportEntity(
                    accountId = account.accountId,
                    messageKey = messageKey,
                    attachmentSha256 = sha,
                    attachmentName = attachment.fileName,
                    subject = attachment.subject,
                    receivedAtEpochMs = attachment.receivedAtEpochMs,
                    status = EmailAttachmentImportStatus.FAILED,
                    errorMessage = "加密压缩包解压失败",
                    createdAtEpochMs = createdAt,
                    providerId = attachment.provider.name,
                )
            }
        }
    }

    private suspend fun importStatementInputs(
        provider: ProviderKey,
        inputs: List<StatementInput>,
    ): BatchImportOutcome {
        var importedFiles = 0
        var importedEvents = 0
        var skippedExistingEvents = 0
        var lastAttemptId: String? = null
        var lastError: String? = null
        inputs.forEach { input ->
            when (val outcome = importRepository.prepare(provider, input)) {
                is PrepareOutcome.Ready -> {
                    lastAttemptId = outcome.preview.attemptId
                    when (val confirm = importRepository.confirm(outcome.preview.attemptId)) {
                        is ConfirmOutcome.Committed -> {
                            importedFiles++
                            importedEvents += confirm.insertedEvents
                            skippedExistingEvents += confirm.skippedExisting
                            runCatching {
                                reconciliationRepository.autoMatchSameTransactions(documentId = confirm.documentId)
                            }
                        }
                        is ConfirmOutcome.AlreadyCommitted -> {
                            importedFiles++
                            importedEvents += confirm.committedEvents
                        }
                        is ConfirmOutcome.Failed -> {
                            lastError = confirm.message
                        }
                    }
                }
                is PrepareOutcome.Failed -> {
                    lastAttemptId = outcome.attemptId
                    lastError = outcome.message
                }
            }
        }
        return BatchImportOutcome(importedFiles, importedEvents, skippedExistingEvents, lastAttemptId, lastError)
    }

    private fun savePendingZipFile(sha: String, bytes: ByteArray): File {
        val dir = pendingZipDirectory
        if (!dir.exists()) dir.mkdirs()
        val target = File(dir, "$sha.zip")
        target.writeBytes(bytes)
        return target
    }

    private fun deletePendingZipFile(path: String?) {
        if (path.isNullOrBlank()) return
        runCatching {
            val file = File(path)
            val canonicalPending = runCatching { pendingZipDirectory.canonicalFile }.getOrDefault(pendingZipDirectory)
            if (file.isFile && runCatching { file.canonicalFile.parentFile == canonicalPending }.getOrDefault(false)) {
                file.delete()
            }
        }
    }

    private fun resolveProviderForRecord(record: EmailAttachmentImportEntity): ProviderKey {
        ProviderKey.entries.firstOrNull { it.name == record.providerId }?.let { return it }
        val text = "${record.attachmentName} ${record.subject}".lowercase(Locale.ROOT)
        return when {
            text.contains("微信") || text.contains("wechat") -> ProviderKey.WECHAT
            text.contains("招商") || text.contains("招行") || text.contains("cmb") -> ProviderKey.CMB
            else -> ProviderKey.ALIPAY
        }
    }

    private fun randomCode(): String = (100000 + SecureRandom().nextInt(900000)).toString()

    private fun verificationAlias(secretAlias: String): String = "$secretAlias:verification"

    private fun sha256(value: String): String = sha256(value.toByteArray())

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun toUserMessage(error: Throwable, account: EmailAccountEntity? = null): String {
        val text = error.message.orEmpty().lowercase()
        val endpoint = account?.let { "（${it.imapHost}:${it.imapPort}）" }.orEmpty()
        return when {
            "unsafe login" in text -> "邮箱服务器拒绝当前 IMAP 客户端身份$endpoint，请重新验证邮箱；客户端身份已自动补齐"
            "imap authentication" in text || "imap auth" in text -> "IMAP 认证失败$endpoint，请确认已开启 IMAP/SMTP 服务，并填写客户端授权码"
            "smtp authentication" in text || "smtp auth" in text -> "SMTP 认证失败，请确认已开启 SMTP 服务，并填写客户端授权码"
            "authentication" in text || "password" in text || "login" in text -> "邮箱认证失败，请确认应用专用密码和服务器设置"
            "timeout" in text || "timed out" in text -> "连接邮箱超时，请检查网络和服务器地址"
            "unknownhost" in text || "no such host" in text -> "找不到邮箱服务器，请检查 IMAP/SMTP 地址"
            else -> error.message?.takeIf { it.isNotBlank() } ?: "邮箱操作失败，请检查配置"
        }
    }

    /**
     * 163/126/yeah 的个人邮箱参数固定。早期版本允许账号留下错误端口或关闭 SSL，
     * 但账号没有编辑入口，导致 SMTP 绑定成功后 IMAP 一直失败。每次连接前按域名校正，
     * 不影响自定义域名邮箱。
     */
    private suspend fun normalizeKnownProviderSettings(account: EmailAccountEntity): EmailAccountEntity {
        val domain = account.email.substringAfter('@', "").lowercase()
        if (domain != "163.com" && domain != "126.com" && domain != "yeah.net") return account
        val preset = EmailProviderPresets.forAddress(account.email)
        val normalizedValues = account.copy(
            provider = preset.provider,
            username = account.email,
            imapHost = preset.imapHost,
            imapPort = preset.imapPort,
            imapSsl = preset.imapSsl,
            smtpHost = preset.smtpHost,
            smtpPort = preset.smtpPort,
            smtpSsl = preset.smtpSsl,
            smtpStartTls = preset.smtpStartTls,
        )
        if (normalizedValues == account) return account
        val normalized = normalizedValues.copy(updatedAtEpochMs = clock())
        dao.updateEmailAccount(normalized)
        return normalized
    }
}
