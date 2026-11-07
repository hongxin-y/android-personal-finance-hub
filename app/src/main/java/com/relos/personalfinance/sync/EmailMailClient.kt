package com.relos.personalfinance.sync

import com.sun.mail.imap.IMAPStore
import com.relos.personalfinance.BuildConfig
import com.relos.personalfinance.data.EmailAccountEntity
import com.relos.personalfinance.data.ProviderKey
import java.util.Date
import java.util.Properties
import javax.mail.BodyPart
import javax.mail.Folder
import javax.mail.Message
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.Session
import javax.mail.Store
import javax.mail.Transport
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import javax.mail.search.ReceivedDateTerm
import javax.mail.search.SearchTerm

data class DownloadedEmailAttachment(
    val messageKey: String,
    val subject: String,
    val receivedAtEpochMs: Long,
    val fileName: String,
    val mimeType: String?,
    val bytes: ByteArray,
    /** 根据邮件标题/发件人/文件名推断；无法安全判断的附件不会自动入账。 */
    val provider: ProviderKey,
)

/**
 * 只负责邮件协议和 MIME 附件读取，不知道 Room、账本或 Compose。
 * 所有连接均使用 TLS；异常向上抛给同步层转换成脱敏的用户提示。
 */
class EmailMailClient {
    fun sendVerification(account: EmailAccountEntity, password: String, code: String) {
        val normalizedPassword = password.trim()
        val props = Properties().apply {
            put("mail.smtp.auth", "true")
            put("mail.smtp.auth.mechanisms", "LOGIN")
            put("mail.smtp.sasl.enable", "false")
            put("mail.smtp.auth.login.disable", "false")
            put("mail.smtp.auth.plain.disable", "false")
            put("mail.smtp.connectiontimeout", CONNECT_TIMEOUT_MS.toString())
            put("mail.smtp.timeout", CONNECT_TIMEOUT_MS.toString())
            put("mail.smtp.writetimeout", CONNECT_TIMEOUT_MS.toString())
            if (account.smtpSsl) {
                put("mail.smtp.ssl.enable", "true")
                put("mail.smtps.ssl.enable", "true")
                put("mail.smtp.ssl.checkserveridentity", "true")
                put("mail.smtps.ssl.checkserveridentity", "true")
            }
            if (account.smtpStartTls) {
                put("mail.smtp.starttls.enable", "true")
                put("mail.smtp.starttls.required", "true")
            }
        }
        val session = Session.getInstance(props)
        val message = MimeMessage(session).apply {
            setFrom(InternetAddress(account.email, account.displayName, Charsets.UTF_8.name()))
            setRecipients(Message.RecipientType.TO, InternetAddress.parse(account.email, false))
            subject = "个人记账 App 邮箱验证 [$code]"
            setText(
                "这是个人记账 App 的邮箱验证邮件。验证码：$code\n" +
                    "如果不是你发起的操作，请忽略本邮件。",
                Charsets.UTF_8.name(),
            )
        }
        val protocol = if (account.smtpSsl) "smtps" else "smtp"
        val transport = session.getTransport(protocol)
        try {
            transport.connect(account.smtpHost, account.smtpPort, account.username, normalizedPassword)
            transport.sendMessage(message, message.allRecipients)
        } catch (error: Throwable) {
            val detail = error.message.orEmpty()
            val exceptionName = error::class.java.simpleName.lowercase()
            val lower = detail.lowercase()
            val kind = if (
                lower.contains("auth") || lower.contains("login") || lower.contains("password") ||
                    exceptionName.contains("authentication")
            ) {
                "SMTP authentication failed"
            } else {
                "SMTP connection failed"
            }
            throw IllegalStateException("$kind: $detail", error)
        } finally {
            runCatching { transport.close() }
        }
    }

    /** 验证邮件已经实际回到目标邮箱后才返回 true。 */
    fun hasVerificationMessage(
        account: EmailAccountEntity,
        password: String,
        code: String,
        requestedAtEpochMs: Long,
    ): Boolean {
        val store = openStore(account, password)
        return try {
            val inbox = store.getFolder("INBOX")
            inbox.open(Folder.READ_ONLY)
            try {
                val since = Date((requestedAtEpochMs - VERIFICATION_GRACE_MS).coerceAtLeast(0))
                val messages = inbox.search(ReceivedDateTerm(ReceivedDateTerm.GT, since))
                messages.reversed().take(MAX_SEARCH_MESSAGES).any { message ->
                    message.subject.orEmpty().contains("个人记账 App 邮箱验证") &&
                        message.subject.orEmpty().contains(code)
                }
            } finally {
                runCatching { inbox.close(false) }
            }
        } finally {
            runCatching { store.close() }
        }
    }

    fun fetchBillAttachments(
        account: EmailAccountEntity,
        password: String,
        sinceEpochMs: Long?,
    ): List<DownloadedEmailAttachment> {
        val store = openStore(account, password)
        return try {
            val inbox = store.getFolder("INBOX")
            inbox.open(Folder.READ_ONLY)
            try {
                val since = Date(((sinceEpochMs ?: (System.currentTimeMillis() - FIRST_SYNC_LOOKBACK_MS)) - 1).coerceAtLeast(0))
                val messages = inbox.search(ReceivedDateTerm(ReceivedDateTerm.GT, since))
                    .reversed()
                    .take(MAX_SYNC_MESSAGES)
                messages.flatMap { message ->
                    val subject = message.subject.orEmpty()
                    val from = message.from?.joinToString(" ").orEmpty()
                    val receivedAt = message.receivedDate?.time ?: System.currentTimeMillis()
                    val messageKey = message.getHeader("Message-ID")?.firstOrNull()?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?: "${receivedAt}:${message.messageNumber}"
                    val result = mutableListOf<DownloadedEmailAttachment>()
                    val messageProvider = detectProvider(subject, from)
                    collectAttachments(message, result, messageKey, subject, receivedAt, messageProvider)
                    if (isBillCandidate(message, subject) || result.any { isBillFileCandidate(it.fileName) }) {
                        result
                    } else {
                        emptyList()
                    }
                }
            } finally {
                runCatching { inbox.close(false) }
            }
        } finally {
            runCatching { store.close() }
        }
    }

    private fun openStore(account: EmailAccountEntity, password: String): Store {
        val protocol = if (account.imapSsl) "imaps" else "imap"
        val normalizedPassword = password.trim()
        val props = Properties().apply {
            put("mail.$protocol.auth", "true")
            put("mail.$protocol.auth.mechanisms", "LOGIN")
            put("mail.$protocol.sasl.enable", "false")
            put("mail.$protocol.auth.login.disable", "false")
            put("mail.$protocol.auth.plain.disable", "false")
            put("mail.$protocol.connectiontimeout", CONNECT_TIMEOUT_MS.toString())
            put("mail.$protocol.timeout", CONNECT_TIMEOUT_MS.toString())
            put("mail.$protocol.writetimeout", CONNECT_TIMEOUT_MS.toString())
            if (account.imapSsl) {
                put("mail.$protocol.ssl.enable", "true")
                put("mail.$protocol.ssl.checkserveridentity", "true")
            } else {
                put("mail.imap.starttls.enable", "true")
                put("mail.imap.starttls.required", "true")
            }
        }
        val session = Session.getInstance(props)
        return session.getStore(protocol).also {
            try {
                it.connect(account.imapHost, account.imapPort, account.username, normalizedPassword)
                // 网易邮箱会在未收到 RFC 2971 IMAP ID 时返回「Unsafe Login」，
                // 表现为登录成功后打开 INBOX 失败。JavaMail 的 IMAPStore 提供了
                // id 扩展，连接后立即发送客户端身份即可兼容这类服务器。
                if (it is IMAPStore) {
                    try {
                        it.id(
                            mapOf(
                                "name" to "PersonalFinanceHub",
                                "version" to "${BuildConfig.VERSION_NAME}",
                                "vendor" to "PersonalFinanceHub",
                                "support-email" to "support@personalfinance.local",
                            ),
                        )
                    } catch (idError: Throwable) {
                        if (!idError.message.orEmpty().contains("ID not supported", ignoreCase = true)) {
                            throw idError
                        }
                    }
                }
            } catch (error: Throwable) {
                runCatching { it.close() }
                val detail = error.message.orEmpty()
                val lower = detail.lowercase()
                val exceptionName = error::class.java.simpleName.lowercase()
                val kind = if (
                    lower.contains("auth") || lower.contains("login") || lower.contains("password") ||
                    exceptionName.contains("authentication")
                ) {
                    "IMAP authentication failed"
                } else {
                    "IMAP connection failed"
                }
                throw IllegalStateException("$kind: $detail", error)
            }
        }
    }

    /** 验证验证码时同步确认 IMAP 读取通道，避免 SMTP 成功但后台读取失败。 */
    fun testImapConnection(account: EmailAccountEntity, password: String) {
        val store = openStore(account, password)
        runCatching { store.close() }
    }

    private fun isBillCandidate(message: Message, subject: String): Boolean {
        val from = message.from?.joinToString(" ").orEmpty()
        val text = "$subject $from".lowercase()
        return BILL_KEYWORDS.any { text.contains(it) }
    }

    private fun isBillFileCandidate(fileName: String): Boolean {
        val text = fileName.lowercase()
        return BILL_FILE_KEYWORDS.any { text.contains(it) }
    }

    private fun detectProvider(subject: String, from: String): ProviderKey? {
        val text = "$subject $from".lowercase()
        return when {
            WECHAT_KEYWORDS.any { text.contains(it) } -> ProviderKey.WECHAT
            CMB_KEYWORDS.any { text.contains(it) } -> ProviderKey.CMB
            ALIPAY_KEYWORDS.any { text.contains(it) } -> ProviderKey.ALIPAY
            else -> null
        }
    }

    private fun providerForAttachment(fileName: String, messageProvider: ProviderKey?): ProviderKey? {
        if (messageProvider != null) return messageProvider
        val lower = fileName.lowercase()
        return when {
            CMB_FILE_KEYWORDS.any { lower.contains(it) } || lower.endsWith(".pdf") -> ProviderKey.CMB
            WECHAT_FILE_KEYWORDS.any { lower.contains(it) } -> ProviderKey.WECHAT
            ALIPAY_FILE_KEYWORDS.any { lower.contains(it) } -> ProviderKey.ALIPAY
            else -> null
        }
    }

    private fun collectAttachments(
        part: Part,
        output: MutableList<DownloadedEmailAttachment>,
        messageKey: String,
        subject: String,
        receivedAt: Long,
        messageProvider: ProviderKey?,
    ) {
        if (part.isMimeType("multipart/*")) {
            val multipart = part.content as? Multipart ?: return
            for (index in 0 until multipart.count) {
                collectAttachments(multipart.getBodyPart(index), output, messageKey, subject, receivedAt, messageProvider)
            }
            return
        }
        val fileName = PartFileName.resolve(part.fileName) ?: return
        if (fileName.substringAfterLast('.', "").lowercase() !in BILL_EXTENSIONS) return
        val bytes = runCatching { part.inputStream.use { it.readBytes() } }.getOrNull() ?: return
        if (bytes.isEmpty() || bytes.size > MAX_ATTACHMENT_BYTES) return
        val provider = providerForAttachment(fileName, messageProvider) ?: return
        output += DownloadedEmailAttachment(
            messageKey = messageKey,
            subject = subject,
            receivedAtEpochMs = receivedAt,
            fileName = fileName,
            mimeType = part.contentType?.substringBefore(';')?.trim(),
            bytes = bytes,
            provider = provider,
        )
    }

    private object PartFileName {
        fun resolve(raw: String?): String? = raw?.trim()?.takeIf { it.isNotBlank() }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 20_000
        const val VERIFICATION_GRACE_MS = 5 * 60 * 1000L
        const val FIRST_SYNC_LOOKBACK_MS = 90L * 24 * 60 * 60 * 1000
        const val MAX_SEARCH_MESSAGES = 100
        const val MAX_SYNC_MESSAGES = 200
        const val MAX_ATTACHMENT_BYTES = 25L * 1024 * 1024
        val BILL_EXTENSIONS = setOf("csv", "tsv", "xlsx", "pdf", "zip")
        val BILL_KEYWORDS = listOf(
            "支付宝", "微信", "账单", "流水", "交易", "alipay", "wechat", "statement", "transaction",
        )
        val BILL_FILE_KEYWORDS = listOf(
            "支付宝", "微信", "账单", "流水", "交易", "alipay", "wechat", "statement", "transaction", "record",
        )
        val ALIPAY_KEYWORDS = listOf("支付宝", "alipay", "蚂蚁金服", "alipay.com")
        val WECHAT_KEYWORDS = listOf("微信支付", "微信账单", "wechat", "tenpay", "财付通", "weixin")
        val CMB_KEYWORDS = listOf("招商银行", "招行", "cmbchina", "cmb", "信用卡对账单", "交易流水")
        val ALIPAY_FILE_KEYWORDS = listOf("支付宝", "alipay")
        val WECHAT_FILE_KEYWORDS = listOf("微信", "wechat", "tenpay")
        val CMB_FILE_KEYWORDS = listOf("招商", "招行", "cmb", "信用卡", "交易流水", "对账单")
    }
}
