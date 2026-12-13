package com.relos.personalfinance.importer

import androidx.room.withTransaction
import com.relos.personalfinance.data.AccountEntity
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.ExistingNativeEvent
import com.relos.personalfinance.data.FinanceDao
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ImportAttemptEntity
import com.relos.personalfinance.data.ImportStatus
import com.relos.personalfinance.data.LegacyUnnumberedEvent
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.RawRecordEntity
import com.relos.personalfinance.data.SourceDocumentEntity
import com.relos.personalfinance.data.SyncRunEntity
import com.relos.personalfinance.data.SyncStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID

/** 导入记录删除范围。RECORD_ONLY 永远保留原始文件、源文档和交易。 */
enum class ImportDeleteMode {
    RECORD_ONLY,
    BILL_AND_TRANSACTIONS,
}

/** 删除前的只读预览，UI 必须展示后才能让用户二次确认。 */
data class ImportDeletePreview(
    val attemptId: String,
    val providerId: String,
    val fileName: String,
    val localPath: String,
    val sha256: String,
    val status: String,
    val documentId: String?,
    val originalRange: String?,
    val transactionCount: Int,
    val rawRecordCount: Int,
    val linkedCount: Int,
    val splitCount: Int,
    val referencingAttemptCount: Int,
    val sharedDocument: Boolean,
)

data class ImportDeleteResult(
    val deleted: Boolean,
    val mode: ImportDeleteMode,
    val deletedEvents: Int = 0,
    val deletedLinks: Int = 0,
    val preservedSharedDocument: Boolean = false,
)

/**
 * 两阶段离线账单导入：
 *
 * 1. [prepare] 只保存原始文件字节 + 解析 + 写一条审计记录，**不写**源文档/原始行/事件；
 * 2. [confirm] 在**一个** Room 事务里写入源文档、原始行和规范化事件；重复确认不会二次写入；
 * 3. [cancel] 保留审计记录和原始文件，不写任何事件。
 *
 * 仓库不依赖 SAF：调用方通过 [StatementInput] 提供文件名 + 字节，
 * 因此可以在本机（Robolectric + 真实 SQLite）完整测试。
 */
class ImportRepository(
    private val database: FinanceDatabase,
    private val sourceDirectory: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** 串行化 prepare/confirm/cancel，避免并发点击导致重复写入。 */
    private val mutex = Mutex()

    /** 仅供测试注入「事务中途失败」，用于验证回滚后不会残留任何事件。 */
    internal var transactionFailureHook: (() -> Unit)? = null

    fun attemptsFlow(limit: Int = HISTORY_LIMIT): Flow<List<ImportAttemptEntity>> =
        database.dao().attemptsFlow(limit)

    fun recentEventsFlow(limit: Int = EVENT_LIMIT): Flow<List<EventWithProvenance>> =
        database.dao().recentEventsWithProvenance(limit)

    suspend fun attempts(limit: Int = HISTORY_LIMIT): List<ImportAttemptEntity> =
        withContext(Dispatchers.IO) { database.dao().attemptsOnce(limit) }

    suspend fun prepare(provider: ProviderKey, input: StatementInput): PrepareOutcome =
        withContext(Dispatchers.IO) { mutex.withLock { prepareLocked(provider, input) } }

    suspend fun confirm(attemptId: String): ConfirmOutcome =
        withContext(Dispatchers.IO) { mutex.withLock { confirmLocked(attemptId) } }

    suspend fun cancel(attemptId: String): CancelOutcome =
        withContext(Dispatchers.IO) { mutex.withLock { cancelLocked(attemptId) } }

    /** 查询删除影响范围；不修改任何数据，供确认对话框展示。 */
    suspend fun previewImportDelete(attemptId: String): ImportDeletePreview? =
        withContext(Dispatchers.IO) { mutex.withLock { previewImportDeleteLocked(attemptId) } }

    private suspend fun previewImportDeleteLocked(attemptId: String): ImportDeletePreview? {
        val dao = database.dao()
        val attempt = dao.attempt(attemptId) ?: return null
        val documentId = attempt.documentId
        val document = documentId?.let { dao.documentById(it) }
        val events = documentId?.let { dao.eventsOfDocument(it) }.orEmpty()
        val references = documentId?.let { dao.attemptCountByDocument(it) } ?: 0
        return ImportDeletePreview(
            attemptId = attempt.attemptId,
            providerId = attempt.providerId,
            fileName = attempt.fileName,
            localPath = attempt.localPath,
            sha256 = attempt.sha256,
            status = attempt.status,
            documentId = documentId,
            originalRange = document?.originalRange,
            transactionCount = events.size,
            rawRecordCount = documentId?.let { dao.rawRecordCountByDocument(it) } ?: 0,
            linkedCount = documentId?.let { dao.eventLinkCountByDocument(it) } ?: 0,
            splitCount = documentId?.let { dao.splitCountByDocument(it) } ?: 0,
            referencingAttemptCount = references,
            sharedDocument = references > 1,
        )
    }

    /**
     * 删除导入记录。共享 documentId 时，即使选择删除账单，也只删除当前审计记录，
     * 保留共享源文档和交易，避免重复导入记录误删原始账单。
     */
    /** 保留 d256f2e5 的布尔返回 API，默认按账单及交易删除并执行共享文档保护。 */
    suspend fun deleteImportAttempt(attemptId: String): Boolean =
        deleteImportAttempt(attemptId, ImportDeleteMode.BILL_AND_TRANSACTIONS).deleted

    suspend fun deleteImportAttempt(
        attemptId: String,
        mode: ImportDeleteMode,
    ): ImportDeleteResult = withContext(Dispatchers.IO) {
        mutex.withLock { deleteImportAttemptLocked(attemptId, mode) }
    }

    private suspend fun deleteImportAttemptLocked(attemptId: String, mode: ImportDeleteMode): ImportDeleteResult {
        val dao = database.dao()
        val attempt = dao.attempt(attemptId) ?: return ImportDeleteResult(false, mode)
        if (mode == ImportDeleteMode.RECORD_ONLY || attempt.documentId == null) {
            val deleted = dao.deleteAttempt(attemptId) > 0
            return ImportDeleteResult(deleted, mode)
        }
        val documentId = attempt.documentId
        val document = dao.documentById(documentId)
        if (document == null) {
            val deleted = dao.deleteAttempt(attemptId) > 0
            return ImportDeleteResult(deleted, mode)
        }
        // 同一文件重复导入会共享 documentId。当前记录没有独占交易，绝不能级联清理。
        val referencingAttempts = dao.attemptCountByDocument(documentId)
        if (referencingAttempts > 1) {
            val deleted = dao.deleteAttempt(attemptId) > 0
            return ImportDeleteResult(
                deleted = deleted,
                mode = mode,
                preservedSharedDocument = true,
            )
        }
        val events = dao.eventsOfDocument(documentId)
        val eventIds = events.map { it.eventId }
        val sha256 = attempt.sha256.takeIf { it.isNotBlank() }
        var deletedLinks = 0
        database.withTransaction {
            if (eventIds.isNotEmpty()) {
                dao.deleteEventCategoriesByEventIds(eventIds)
                dao.deleteEventTransfersByEventIds(eventIds)
                dao.deleteSplitsByEventIds(eventIds)
                // 若被删钱包事件参与了合并付款（多笔钱包 ↔ 单笔银行），同步解绑同组银行流水，避免残缺半组。
                val affectedMergedBanks = dao.sameTransactionSecondariesByPrimaryIds(eventIds)
                deletedLinks = dao.deleteEventLinksByEventIds(eventIds)
                affectedMergedBanks.forEach { bankId ->
                    deletedLinks += dao.deleteEventLinksByKindAndSecondary("SAME_TRANSACTION", bankId)
                }
            }
            dao.deleteEventsOfDocument(documentId)
            dao.deleteRawRecords(documentId)
            dao.deleteAttemptsByDocument(documentId)
            dao.deleteSourceDocument(documentId)
        }
        // 原始文件：仅当没有其他源文档仍引用该 sha256 时才删除（尽力而为，忽略失败）。
        if (sha256 != null) {
            runCatching {
                if (dao.documentCountBySha(sha256) == 0) {
                    val localPath = attempt.localPath.takeIf { it.isNotBlank() }
                    if (localPath != null) {
                        val file = File(localPath)
                        val canonicalSource = runCatching { sourceDirectory.canonicalFile }.getOrDefault(sourceDirectory)
                        if (file.isFile && runCatching { file.canonicalFile.parentFile == canonicalSource }.getOrDefault(false)) {
                            file.delete()
                        }
                    }
                }
            }
        }
        return ImportDeleteResult(
            deleted = true,
            mode = mode,
            deletedEvents = events.size,
            deletedLinks = deletedLinks,
        )
    }

    /**
     * 记录一次「还没进入 prepare 就失败」的审计（例如 SAF 读取失败、文件超过大小上限）。
     * 没有任何字节可用时 sha256/localPath 为空，但仍然保留文件名与中文原因。
     */
    suspend fun recordFailure(
        provider: ProviderKey,
        fileName: String?,
        sha256: String?,
        localPath: String?,
        message: String,
    ): String = withContext(Dispatchers.IO) {
        val now = clock()
        val attemptId = UUID.randomUUID().toString()
        database.dao().insertAttempt(
            baseAttempt(
                attemptId = attemptId,
                provider = provider,
                accountId = defaultAccountId(provider),
                fileName = fileName?.takeIf { it.isNotBlank() } ?: UNKNOWN_FILE_NAME,
                format = fileName?.let(::safeExtension) ?: "bin",
                sha256 = sha256.orEmpty(),
                localPath = localPath.orEmpty(),
                status = ImportStatus.FAILED,
                now = now,
                errorMessage = message,
            ),
        )
        attemptId
    }

    // ---------------------------------------------------------------- prepare

    private suspend fun prepareLocked(declaredProvider: ProviderKey, input: StatementInput): PrepareOutcome {
        val dao = database.dao()
        val now = clock()
        val attemptId = UUID.randomUUID().toString()
        val resolvedName = resolveFileName(input)
        val sha = StatementParser.sha256(input.bytes)
        val format = resolvedName?.let(::safeExtension) ?: "bin"

        // v0.13.27：文件自己的版式说了算，界面上的「来源」只是 CSV/XLSX 无法自证时的默认值。
        //
        // 以前这里全程用界面传入的 provider。批量导入时那个值整批共用一个（默认支付宝），
        // 于是招行信用卡对账单被写进库里的 providerId 是 ALIPAY，连带两个后果：
        //   1. 招行「未知」状态的行只对 providerId == CMB 放宽，被写错后整批不计入收支；
        //   2. 跨来源同笔要求两侧 provider 不同，被写成同一个平台就永远配不上。
        // PDF 的解析结果自带 provider（招行 PDF 恒为 CMB），这里以它为准。
        val detectedProvider = StatementParser.detectProvider(declaredProvider, resolvedName, input.bytes)
        val provider = detectedProvider ?: declaredProvider
        val accountId = defaultAccountId(provider)

        if (input.bytes.size > StatementParser.MAX_FILE_BYTES) {
            // 超限文件不落盘，但仍留下失败审计。
            val message = "文件约 ${input.bytes.size / 1024 / 1024} MiB，超过 " +
                "${StatementParser.MAX_FILE_BYTES / 1024 / 1024} MiB 导入上限，未保存原始文件；请拆分账单后再导入"
            dao.insertAttempt(
                baseAttempt(
                    attemptId = attemptId,
                    provider = provider,
                    accountId = accountId,
                    fileName = resolvedName ?: UNKNOWN_FILE_NAME,
                    format = format,
                    sha256 = sha,
                    localPath = "",
                    status = ImportStatus.FAILED,
                    now = now,
                    errorMessage = message,
                ),
            )
            return PrepareOutcome.Failed(attemptId, message)
        }

        if (resolvedName == null) {
            val message = "无法确定文件类型（既没有文件名也没有可识别 MIME）。" +
                "请从文件管理器选择 .csv/.tsv/.xlsx 账单文件后重试。"
            val localPath = runCatching { saveOriginal(sha, format, input.bytes) }.getOrDefault("")
            dao.insertAttempt(
                baseAttempt(
                    attemptId = attemptId,
                    provider = provider,
                    accountId = accountId,
                    fileName = UNKNOWN_FILE_NAME,
                    format = format,
                    sha256 = sha,
                    localPath = localPath,
                    status = ImportStatus.FAILED,
                    now = now,
                    errorMessage = message,
                ),
            )
            return PrepareOutcome.Failed(attemptId, message)
        }

        val localPath = try {
            saveOriginal(sha, format, input.bytes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val message = "原始文件保存失败：${error.message ?: error::class.java.simpleName}"
            dao.insertAttempt(
                baseAttempt(
                    attemptId = attemptId,
                    provider = provider,
                    accountId = accountId,
                    fileName = resolvedName,
                    format = format,
                    sha256 = sha,
                    localPath = "",
                    status = ImportStatus.FAILED,
                    now = now,
                    errorMessage = message,
                ),
            )
            return PrepareOutcome.Failed(attemptId, message)
        }

        dao.insertAttempt(
            baseAttempt(
                attemptId = attemptId,
                provider = provider,
                accountId = accountId,
                fileName = resolvedName,
                format = format,
                sha256 = sha,
                localPath = localPath,
                status = ImportStatus.PREPARED,
                now = now,
            ),
        )

        return try {
            val parsed = StatementParser.parse(provider, resolvedName, input.bytes)
            val plan = buildPlan(provider, accountId, sha, parsed)
            val warnings = parsed.warnings + planWarnings(plan)
            val preview = ImportPreview(
            attemptId = attemptId,
            provider = provider,
            accountId = accountId,
            fileName = resolvedName,
            sha256 = sha,
            localPath = localPath,
            encoding = parsed.detectedEncoding,
            delimiterLabel = parsed.delimiterLabel,
            headerRowIndex = parsed.headerRowIndex,
            rawRowCount = parsed.rawRows.size,
            parsedCount = parsed.events.size,
            invalidCount = parsed.invalidRowCount,
            duplicateInFileCount = parsed.duplicateRowCount,
            duplicateExistingCount = plan.duplicatesExisting,
            crossFileCandidateCount = plan.needsReviewCount,
            warnings = warnings,
            samples = plan.planned.take(SAMPLE_LIMIT).map { planned ->
                PreviewSample(
                    rowNumber = planned.event.sourceRowNumber,
                    occurredAtText = planned.event.occurredAtText,
                    direction = planned.event.direction,
                    amountDecimal = planned.event.amountDecimal,
                    currency = planned.event.currency,
                    status = planned.event.status,
                    eventType = planned.event.eventType,
                    nativeId = planned.nativeId,
                    needsReview = planned.quality == DataQuality.NEEDS_REVIEW,
                    merchant = planned.event.merchant,
                    product = planned.event.product,
                )
            },
            sampleLimit = SAMPLE_LIMIT,
        )
        val current = dao.attempt(attemptId)
            ?: throw IllegalStateException("导入记录写入后无法读取")
        dao.updateAttempt(
            current.copy(
                encoding = parsed.detectedEncoding,
                delimiterLabel = parsed.delimiterLabel,
                headerRowIndex = parsed.headerRowIndex,
                rawRowCount = parsed.rawRows.size,
                parsedCount = parsed.events.size,
                invalidCount = parsed.invalidRowCount,
                duplicateInFileCount = parsed.duplicateRowCount,
                duplicateExistingCount = plan.duplicatesExisting,
                crossFileCandidateCount = plan.needsReviewCount,
                warningsText = warnings.takeIf { it.isNotEmpty() }?.joinToString("\n"),
                updatedAtEpochMs = clock(),
            ),
        )
            PrepareOutcome.Ready(preview)
        } catch (cancelled: CancellationException) {
            // 协程取消不是失败，也不能被记成成功。
            throw cancelled
        } catch (error: Throwable) {
            val message = error.message?.takeIf { it.isNotBlank() }
                ?: "解析或预览失败（${error::class.java.simpleName}）"
            markFailed(dao, attemptId, message)
            PrepareOutcome.Failed(attemptId, message)
        }
    }

    // ---------------------------------------------------------------- confirm

    private suspend fun confirmLocked(attemptId: String): ConfirmOutcome {
        val dao = database.dao()
        val attempt = dao.attempt(attemptId)
            ?: return ConfirmOutcome.Failed(null, "找不到这条导入记录，可能已被清理")
        when (attempt.status) {
            ImportStatus.COMPLETED.name -> return ConfirmOutcome.AlreadyCommitted(
                attemptId,
                attempt.documentId,
                attempt.committedEventCount,
            )
            ImportStatus.CANCELLED.name -> return ConfirmOutcome.Failed(attemptId, "这条导入已取消，不能再确认；请重新选择文件")
            ImportStatus.FAILED.name -> return ConfirmOutcome.Failed(
                attemptId,
                "这条导入已失败：${attempt.errorMessage ?: "未知原因"}",
            )
        }
        val provider = ProviderKey.entries.firstOrNull { it.name == attempt.providerId }
            ?: return failAttempt(dao, attemptId, "导入记录的来源平台无法识别：${attempt.providerId}")
        val bytes = try {
            readOriginalBounded(File(attempt.localPath))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            return failAttempt(
                dao,
                attemptId,
                "原始文件已丢失或不可读（${attempt.localPath}）：${error.message ?: "未知原因"}；未写入任何账本数据",
            )
        }
        // 预览之后文件被替换/截断时，绝不能用旧 hash 写入新内容。
        val actualSha256 = StatementParser.sha256(bytes)
        if (!actualSha256.equals(attempt.sha256, ignoreCase = true)) {
            return failAttempt(
                dao,
                attemptId,
                "原始文件在预览后已被修改或截断（SHA-256 不一致：预览时 ${attempt.sha256.take(16)}…，" +
                    "当前 ${actualSha256.take(16)}…），未写入任何账本数据；请重新选择文件导入",
            )
        }
        val parsed = try {
            StatementParser.parse(provider, attempt.fileName, bytes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            return failAttempt(
                dao,
                attemptId,
                error.message?.takeIf { it.isNotBlank() } ?: "重新解析原始文件失败，未写入任何账本数据",
            )
        }
        if (parsed.events.isEmpty()) {
            return failAttempt(dao, attemptId, "没有有效事件（有效 0 条），无法确认导入；未写入任何账本数据")
        }

        var outcome: ConfirmOutcome = ConfirmOutcome.Failed(attemptId, "确认导入未完成")
        try {
            database.withTransaction {
                val current = dao.attempt(attemptId)
                if (current == null) {
                    outcome = ConfirmOutcome.Failed(attemptId, "导入记录已不存在")
                    return@withTransaction
                }
                if (current.status != ImportStatus.PREPARED.name) {
                    outcome = if (current.status == ImportStatus.COMPLETED.name) {
                        ConfirmOutcome.AlreadyCommitted(attemptId, current.documentId, current.committedEventCount)
                    } else {
                        ConfirmOutcome.Failed(attemptId, "导入状态为 ${current.status}，不能再确认")
                    }
                    return@withTransaction
                }
                val plan = buildPlan(provider, current.accountId, current.sha256, parsed)
                val now = clock()
                val runId = UUID.randomUUID().toString()
                dao.insertProvider(ProviderEntity(provider.name, provider.label, "FILE_IMPORT"))
                dao.insertAccount(AccountEntity(current.accountId, provider.name, maskedRef = null))
                dao.insertSyncRun(
                    SyncRunEntity(
                        runId = runId,
                        providerId = provider.name,
                        accountId = current.accountId,
                        mode = "FILE_IMPORT",
                        status = SyncStatus.RUNNING.name,
                        startedAtEpochMs = now,
                    ),
                )
                val documentId = ensureDocument(provider, current, now)
                dao.insertRawRecords(
                    parsed.rawRows.map { raw ->
                        RawRecordEntity(
                            rawId = rawIdOf(documentId, raw.rowIndex),
                            documentId = documentId,
                            rowIndex = raw.rowIndex,
                            nativeRecordId = raw.nativeId,
                            rawPayload = raw.payload,
                            parseStatus = raw.status.name,
                        )
                    },
                )
                transactionFailureHook?.invoke()
                val inserted = dao.insertEvents(
                    plan.planned
                        .filterNot { it.duplicateOfExisting }
                        .map { planned ->
                            NormalizedEventEntity(
                                eventId = UUID.randomUUID().toString(),
                                providerId = provider.name,
                                accountId = current.accountId,
                                nativeId = planned.nativeId,
                                eventFingerprint = planned.fingerprint,
                                eventType = planned.event.eventType,
                                direction = planned.event.direction,
                                amountDecimal = planned.event.amountDecimal,
                                currency = planned.event.currency,
                                occurredAtText = planned.event.occurredAtText,
                                status = planned.event.status,
                                quality = planned.quality.name,
                                rawId = rawIdOf(documentId, planned.event.sourceRowNumber),
                                documentId = documentId,
                                sourceRowNumber = planned.event.sourceRowNumber,
                                importAttemptId = attemptId,
                                merchant = planned.event.merchant,
                                product = planned.event.product,
                                note = planned.event.note,
                                paymentMethod = planned.event.paymentMethod,
                                transactionType = planned.event.transactionType,
                                sourceCategory = planned.event.sourceCategory,
                                suggestedCategory = planned.event.suggestedCategory,
                                categoryOrigin = planned.event.categoryOrigin,
                                metadataVersion = planned.event.metadataVersion,
                            )
                        },
                )
                val insertedCount = inserted.count { it != -1L }
                // v0.13.21：插入阶段被 IGNORE 掉的行（指纹/主键冲突）必须如实报出来。
                // 旧版只统计 plan.duplicatesExisting，于是「122 行待导入 → 实际只进 51 行」
                // 这类丢数据会被界面说成「0 条重复」，用户毫不知情。
                val ignoredOnInsert = inserted.size - insertedCount
                if (ignoredOnInsert > 0) {
                    throw IllegalStateException(
                        "写入时 $ignoredOnInsert 条记录与已有记录的身份指纹冲突（解析 ${plan.planned.size} 条、" +
                            "实际写入 $insertedCount 条）。这通常意味着解析器给出的行号在文件内重复；" +
                            "本次导入已整体回滚，没有写入任何数据",
                    )
                }
                if (plan.existingToReview.isNotEmpty()) {
                    dao.updateEventQuality(plan.existingToReview.toList(), DataQuality.NEEDS_REVIEW.name)
                }
                val warnings = parsed.warnings + planWarnings(plan)
                dao.updateAttempt(
                    current.copy(
                        status = ImportStatus.COMPLETED.name,
                        documentId = documentId,
                        encoding = parsed.detectedEncoding,
                        delimiterLabel = parsed.delimiterLabel,
                        headerRowIndex = parsed.headerRowIndex,
                        rawRowCount = parsed.rawRows.size,
                        parsedCount = parsed.events.size,
                        invalidCount = parsed.invalidRowCount,
                        duplicateInFileCount = parsed.duplicateRowCount,
                        duplicateExistingCount = plan.duplicatesExisting,
                        crossFileCandidateCount = plan.needsReviewCount,
                        committedEventCount = insertedCount,
                        warningsText = warnings.takeIf { it.isNotEmpty() }?.joinToString("\n"),
                        errorMessage = null,
                        updatedAtEpochMs = clock(),
                    ),
                )
                dao.insertSyncRun(
                    SyncRunEntity(
                        runId = runId,
                        providerId = provider.name,
                        accountId = current.accountId,
                        mode = "FILE_IMPORT",
                        status = SyncStatus.COMPLETED.name,
                        startedAtEpochMs = now,
                        endedAtEpochMs = clock(),
                        lastError = null,
                    ),
                )
                outcome = ConfirmOutcome.Committed(
                    attemptId = attemptId,
                    documentId = documentId,
                    insertedEvents = insertedCount,
                    skippedExisting = plan.duplicatesExisting,
                    needsReviewEvents = plan.needsReviewCount,
                    warnings = warnings,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            // 事务已回滚：不会留下任何源文档/原始行/事件，只留一条 FAILED 审计。
            return failAttempt(
                dao,
                attemptId,
                "确认导入失败（已回滚，未写入任何事件）：${error.message ?: error::class.java.simpleName}",
            )
        }
        return outcome
    }

    // ----------------------------------------------------------------- cancel

    private suspend fun cancelLocked(attemptId: String): CancelOutcome {
        val dao = database.dao()
        val attempt = dao.attempt(attemptId) ?: return CancelOutcome.Failed(null, "找不到这条导入记录")
        return when (attempt.status) {
            ImportStatus.COMPLETED.name -> CancelOutcome.Failed(attemptId, "这条导入已经完成，无法取消")
            ImportStatus.CANCELLED.name -> CancelOutcome.Cancelled(attemptId)
            else -> {
                dao.updateAttempt(
                    attempt.copy(
                        status = ImportStatus.CANCELLED.name,
                        errorMessage = null,
                        updatedAtEpochMs = clock(),
                    ),
                )
                CancelOutcome.Cancelled(attemptId)
            }
        }
    }

    // ------------------------------------------------------------------ plan

    private data class PlannedEvent(
        val event: ParsedEvent,
        val nativeId: String?,
        val fingerprint: String,
        val quality: DataQuality,
        val duplicateOfExisting: Boolean,
    )

    private data class CommitPlan(
        val planned: List<PlannedEvent>,
        val duplicatesExisting: Int,
        val needsReviewCount: Int,
        val existingToReview: Set<String>,
    )

    /**
     * 计算确认时要写入的事件，并标记待复核候选：
     *
     * - 同原生订单号且语义元组完全一致 -> 已存在，跳过（幂等）；
     * - 同原生订单号但金额/状态/时间不同 -> 新行保留为 NEEDS_REVIEW，同时把账本里已有的同号事件也标为待复核；
     * - 无订单号 -> 以「文件哈希 + 行号」保持文件内多重性；跨文件先按方向/金额/时间建立候选，
     *   再按整份交易序列顺序对齐；至少三笔连续顺序锚定后才自动跳过，证据不足仍提示复核。
     */
    private suspend fun buildPlan(
        provider: ProviderKey,
        accountId: String,
        sha256: String,
        parsed: ParseResult,
    ): CommitPlan {
        val dao = database.dao()
        val existingDocumentId = dao.documentBySha(provider.name, accountId, sha256)?.documentId
        val existingFingerprints = existingDocumentId
            ?.let { dao.fingerprintsOfDocument(provider.name, accountId, it).toSet() }
            .orEmpty()
        // 跨文件「无订单号」候选：先尝试用相邻交易顺序唯一对齐；无法唯一对齐的才待复核。
        val unnumberedKeys = dao.unnumberedEventKeys(provider.name, accountId, existingDocumentId.orEmpty())
            .groupBy {
                EventIdentity.unnumberedCandidateKey(it.direction, it.amountDecimal, it.occurredAtText)
            }
        val autoUnnumberedMatches = automaticUnnumberedMatches(parsed.events, unnumberedKeys.values.flatten())
        val autoConsumed = mutableSetOf<String>()
        // v1 遗留的无订单号事件：v0.1 行号是「去掉空行后的序号」，升级后按语义元组做多重集匹配。
        val legacyUnnumbered = existingDocumentId
            ?.let { dao.legacyUnnumberedEvents(provider.name, accountId, it) }
            .orEmpty()
        val legacyQueues = legacyUnnumbered
            .groupBy { legacySemanticKey(it) }
            .mapValues { (_, events) -> ArrayDeque(events) }
        val consumedLegacy = mutableSetOf<String>()
        val variantNativeIds = parsed.events
            .filter { it.nativeId != null }
            .groupBy { it.nativeId!! }
            .filterValues { group -> group.map(::tupleKey).distinct().size > 1 }
            .keys
        val existingCache = HashMap<String, List<ExistingNativeEvent>>()
        val existingToReview = linkedSetOf<String>()
        var duplicates = 0
        var reviewCount = 0

        val planned = parsed.events.map { event ->
            val nativeId = event.nativeId
            var duplicate = false
            var quality = event.quality
            val fingerprint: String
            if (nativeId != null) {
                fingerprint = EventIdentity.nativeFingerprint(
                    provider = provider,
                    accountId = accountId,
                    nativeId = nativeId,
                    eventType = event.eventType,
                    direction = event.direction,
                    amountDecimal = event.amountDecimal,
                    currency = event.currency,
                    occurredAtText = event.occurredAtText,
                    status = event.status,
                )
                val existing = existingCache.getOrPut(nativeId) {
                    dao.existingNativeEvents(provider.name, accountId, nativeId)
                }
                val key = tupleKey(event)
                val existingKeys = existing.map(::tupleKey)
                val compatibleExisting = existing.firstOrNull { sameNativeEventIgnoringUnknownDirection(event, it) }
                if (key in existingKeys || compatibleExisting != null) duplicate = true
                val materialVariant = existing.any { !sameNativeEventIgnoringUnknownDirection(event, it) }
                if (materialVariant || nativeId in variantNativeIds) {
                    quality = DataQuality.NEEDS_REVIEW
                    existingToReview += existing.map { it.eventId }
                }
            } else {
                fingerprint = EventIdentity.rawFingerprint(provider, accountId, sha256, event.sourceRowNumber)
                if (fingerprint in existingFingerprints) {
                    duplicate = true
                } else {
                    // 旧版本行号（去掉空行后的序号 / XLSX 列表下标）与新版本物理行号可能不同：
                    // 对旧事件按语义元组做多重集匹配，逐条消费，保留同金额多笔交易的数量。
                    val queue = legacyQueues[tupleKey(event)]
                    val candidate = queue?.firstOrNull { it.eventId !in consumedLegacy }
                    if (candidate != null) {
                        duplicate = true
                        consumedLegacy += candidate.eventId
                    }
                }
                val crossFileKey = EventIdentity.unnumberedCandidateKey(
                    event.direction,
                    event.amountDecimal,
                    event.occurredAtText,
                )
                val autoMatched = autoUnnumberedMatches[event.sourceRowNumber]
                    ?.takeUnless { it in autoConsumed }
                if (autoMatched != null) {
                    duplicate = true
                    autoConsumed += autoMatched
                } else {
                    unnumberedKeys[crossFileKey]?.let { matches ->
                        quality = DataQuality.NEEDS_REVIEW
                        existingToReview += matches.map { it.eventId }
                    }
                }
            }
            if (duplicate) duplicates++
            if (!duplicate && quality == DataQuality.NEEDS_REVIEW) reviewCount++
            PlannedEvent(event, nativeId, fingerprint, quality, duplicate)
        }
        return CommitPlan(planned, duplicates, reviewCount, existingToReview)
    }

    private fun tupleKey(event: ParsedEvent): String = EventIdentity.semanticKey(
        event.eventType,
        event.direction,
        event.amountDecimal,
        event.currency,
        event.occurredAtText,
        event.status,
    )

    private fun tupleKey(event: ExistingNativeEvent): String = EventIdentity.semanticKey(
        event.eventType,
        event.direction,
        event.amountDecimal,
        event.currency,
        event.occurredAtText,
        event.status,
    )

    /**
     * 规则升级后，旧库里支付宝“ 不计收支 ”可能保存为 UNKNOWN，而新解析器会把退款/基金
     * 动作恢复为 IN/OUT。只要其余身份字段完全一致，UNKNOWN 与已推断方向视为同一笔，
     * 避免用户升级后重导同一文件产生第二条记录；金额、时间、状态、类型等任一变化仍是变体。
     */
    private fun sameNativeEventIgnoringUnknownDirection(
        event: ParsedEvent,
        existing: ExistingNativeEvent,
    ): Boolean {
        if (event.eventType != existing.eventType) return false
        if (EventIdentity.canonicalAmount(event.amountDecimal) != EventIdentity.canonicalAmount(existing.amountDecimal)) return false
        if (event.currency != existing.currency || event.occurredAtText != existing.occurredAtText || event.status != existing.status) return false
        return event.direction == existing.direction || event.direction == "UNKNOWN" || existing.direction == "UNKNOWN"
    }

    private fun legacySemanticKey(event: LegacyUnnumberedEvent): String = EventIdentity.semanticKey(
        event.eventType,
        event.direction,
        event.amountDecimal,
        event.currency,
        event.occurredAtText,
        event.status,
    )

    /**
     * 没有原生流水号的账单（典型是招行 PDF）跨文件重叠导入时的保守去重。
     *
     * 当前行与历史行必须方向、金额、时间一致。对每个历史文档，把新文件中的
     * 候选按历史行顺序逐笔消费；只有出现至少三笔连续的 (新序列、历史序列)
     * 同步前进锚点，才接受该文档的整段顺序映射。这样表头行数变化、中间少量
     * 非交易行或同日同额重复不会破坏整体对齐；没有唯一历史文档或没有锚点则待复核。
     * 返回值按新文件物理行号索引，值为应跳过的历史 eventId。
     */
    private fun automaticUnnumberedMatches(
        events: List<ParsedEvent>,
        historical: List<com.relos.personalfinance.data.UnnumberedEventKey>,
    ): Map<Int, String> {
        if (historical.isEmpty()) return emptyMap()
        val current = events.filter { it.nativeId == null }.sortedBy { it.sourceRowNumber }
        if (current.size < MIN_SEQUENCE_ANCHOR) return emptyMap()
        val historyByDocument = historical
            .filter { it.documentId != null && it.sourceRowNumber != null }
            .groupBy { it.documentId!! }
            .mapValues { (_, rows) -> rows.sortedBy { it.sourceRowNumber } }
        val plans = historyByDocument.mapNotNull { (documentId, history) ->
            val indicesByKey = history.indices.groupBy { index ->
                val row = history[index]
                EventIdentity.unnumberedCandidateKey(row.direction, row.amountDecimal, row.occurredAtText)
            }
            val cursors = HashMap<String, Int>()
            var lastHistoryIndex = -1
            val pairs = ArrayList<Pair<Int, Int>>()
            current.forEachIndexed { currentIndex, event ->
                val key = EventIdentity.unnumberedCandidateKey(event.direction, event.amountDecimal, event.occurredAtText)
                val indices = indicesByKey[key] ?: return@forEachIndexed
                var cursor = cursors[key] ?: 0
                while (cursor < indices.size && indices[cursor] <= lastHistoryIndex) cursor++
                val oldIndex = indices.getOrNull(cursor) ?: return@forEachIndexed
                cursors[key] = cursor + 1
                lastHistoryIndex = oldIndex
                pairs += currentIndex to oldIndex
            }
            if (pairs.isEmpty()) return@mapNotNull null
            var run = 1
            var bestRun = 1
            pairs.zipWithNext().forEach { (previous, next) ->
                run = if (next.first == previous.first + 1 && next.second == previous.second + 1) run + 1 else 1
                if (run > bestRun) bestRun = run
            }
            if (bestRun < MIN_SEQUENCE_ANCHOR) return@mapNotNull null
            documentId to pairs
        }
        val bestSize = plans.maxOfOrNull { it.second.size } ?: return emptyMap()
        val best = plans.filter { it.second.size == bestSize }
        if (best.size != 1) return emptyMap()
        return best.single().second.associate { (currentIndex, historyIndex) ->
            current[currentIndex].sourceRowNumber to historyByDocument.getValue(best.single().first)[historyIndex].eventId
        }
    }

    private fun planWarnings(plan: CommitPlan): List<String> = buildList {
        if (plan.duplicatesExisting > 0) {
            add("${plan.duplicatesExisting} 条事件在账本中已存在，确认时会自动跳过（不会重复记账）")
        }
        if (plan.needsReviewCount > 0) {
            add(
                "${plan.needsReviewCount} 条事件被标记为待复核" +
                    "（同订单号的退款/状态/金额变体，或跨文件无订单号但无法用相邻顺序唯一对齐），不会被自动合并",
            )
        }
    }

    // --------------------------------------------------------------- helpers

    private suspend fun ensureDocument(
        provider: ProviderKey,
        attempt: ImportAttemptEntity,
        now: Long,
    ): String {
        val dao = database.dao()
        val proposed = documentIdOf(provider, attempt.accountId, attempt.sha256)
        dao.insertDocument(
            SourceDocumentEntity(
                documentId = proposed,
                providerId = provider.name,
                accountId = attempt.accountId,
                fileName = attempt.fileName,
                format = attempt.format,
                sha256 = attempt.sha256,
                localPath = attempt.localPath,
                importedAtEpochMs = now,
            ),
        )
        // 唯一键是 (providerId, accountId, sha256)：若同文件此前已导入（含 v1 旧 ID），沿用既有 documentId。
        return dao.documentBySha(provider.name, attempt.accountId, attempt.sha256)?.documentId ?: proposed
    }

    private fun baseAttempt(
        attemptId: String,
        provider: ProviderKey,
        accountId: String,
        fileName: String,
        format: String,
        sha256: String,
        localPath: String,
        status: ImportStatus,
        now: Long,
        errorMessage: String? = null,
    ): ImportAttemptEntity = ImportAttemptEntity(
        attemptId = attemptId,
        providerId = provider.name,
        accountId = accountId,
        fileName = fileName,
        format = format,
        sha256 = sha256,
        localPath = localPath,
        status = status.name,
        createdAtEpochMs = now,
        updatedAtEpochMs = now,
        errorMessage = errorMessage,
    )

    private suspend fun markFailed(dao: FinanceDao, attemptId: String, message: String) {
        runCatching {
            dao.attempt(attemptId)?.let { attempt ->
                dao.updateAttempt(
                    attempt.copy(
                        status = ImportStatus.FAILED.name,
                        errorMessage = message,
                        updatedAtEpochMs = clock(),
                    ),
                )
            }
        }
    }

    private suspend fun failAttempt(dao: FinanceDao, attemptId: String, message: String): ConfirmOutcome.Failed {
        markFailed(dao, attemptId, message)
        return ConfirmOutcome.Failed(attemptId, message)
    }

    private fun saveOriginal(sha256: String, extension: String, bytes: ByteArray): String {
        sourceDirectory.mkdirs()
        val file = File(sourceDirectory, "$sha256.$extension")
        if (!file.exists()) file.writeBytes(bytes)
        return file.absolutePath
    }

    /** 确认阶段重新读取原始文件时同样执行大小上限，避免预览后被替换成超大文件。 */
    private fun readOriginalBounded(file: File): ByteArray {
        if (!file.isFile) throw IllegalArgumentException("文件不存在")
        val limitText = "${StatementParser.MAX_FILE_BYTES / 1024 / 1024} MiB"
        if (file.length() > StatementParser.MAX_FILE_BYTES) {
            throw IllegalArgumentException("文件约 ${file.length() / 1024 / 1024} MiB，超过 $limitText 上限")
        }
        val bytes = file.readBytes()
        if (bytes.size > StatementParser.MAX_FILE_BYTES) {
            throw IllegalArgumentException("文件约 ${bytes.size / 1024 / 1024} MiB，超过 $limitText 上限")
        }
        return bytes
    }

    private fun rawIdOf(documentId: String, sourceRowNumber: Int): String = "$documentId-parser2-row-$sourceRowNumber"

    /** 文档 ID 按平台/账户命名空间化；旧库中的 documentId 保持原样。 */
    private fun documentIdOf(provider: ProviderKey, accountId: String, sha256: String): String =
        "doc-${provider.name.lowercase(Locale.ROOT)}-$accountId-${sha256.take(24)}"

    /**
     * 通过 SAF 查询真实文件名（OpenableColumns.DISPLAY_NAME）由调用方完成；
     * 这里只做「文件名缺失时按 MIME 补后缀」的兜底。
     */
    private fun resolveFileName(input: StatementInput): String? {
        val base = input.fileName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() }
        val mimeExtension = input.mimeType?.let(::extensionForMime)
        return when {
            base == null -> mimeExtension?.let { "statement.$it" }
            base.substringAfterLast('.', "").isNotBlank() -> base
            mimeExtension != null -> "$base.$mimeExtension"
            else -> base
        }
    }

    private fun extensionForMime(mime: String): String? = when (mime.lowercase(Locale.ROOT)) {
        "text/csv", "text/comma-separated-values" -> "csv"
        "text/tab-separated-values", "text/tsv" -> "tsv"
        "text/plain" -> "txt"
        "text/html" -> "html"
        "application/pdf" -> "pdf"
        "application/zip", "application/x-zip-compressed" -> "zip"
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
        else -> null
    }

    private fun safeExtension(fileName: String): String = fileName
        .substringAfterLast('.', "bin")
        .lowercase(Locale.ROOT)
        .filter { it.isLetterOrDigit() }
        .take(8)
        .ifBlank { "bin" }

    companion object {
        const val SAMPLE_LIMIT = 20
        const val HISTORY_LIMIT = 100
        const val EVENT_LIMIT = 200
        private const val UNKNOWN_FILE_NAME = "未命名文件"
        private const val MIN_SEQUENCE_ANCHOR = 3

        /** PoC 阶段每个平台只有一个默认导入账户（UI 中会明确说明）。 */
        fun defaultAccountId(provider: ProviderKey): String = "default-${provider.name.lowercase(Locale.ROOT)}"
    }
}
