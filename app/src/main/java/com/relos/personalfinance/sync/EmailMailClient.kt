package com.relos.personalfinance.sync

import com.sun.mail.imap.IMAPStore
import com.relos.personalfinance.BuildConfig
import com.relos.personalfinance.data.EmailAccountEntity
import com.relos.personalfinance.data.ProviderKey
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.concurrent.TimeUnit
import javax.mail.Address
import javax.mail.Folder
import javax.mail.Message
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.Session
import javax.mail.Store
import javax.mail.Transport
import javax.mail.internet.ContentType
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeUtility
import javax.mail.search.ReceivedDateTerm

data class DownloadedEmailAttachment(
    val messageKey: String,
    val subject: String,
    val receivedAtEpochMs: Long,
    val fileName: String,
    val mimeType: String?,
    val bytes: ByteArray,
    /** 根据邮件标题/发件人/文件名推断；无法安全判断的附件不会自动入账。 */
    val provider: ProviderKey,
    /** 加密压缩包等需要用户配合时的非敏感取码提示（绝不包含密码）。 */
    val passwordHint: String? = null,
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
                // IMAP SEARCH SINCE 只有日期粒度（不含时分秒），使用 GE + 1 天缓冲避免当天验证邮件被跳过。
                val since = Date((requestedAtEpochMs - VERIFICATION_LOOKBACK_MS).coerceAtLeast(0))
                val messages = inbox.search(ReceivedDateTerm(ReceivedDateTerm.GE, since))
                messages.reversed().take(MAX_SEARCH_MESSAGES).any { message ->
                    val subject = EmailMimeDecoder.decodeHeaderText(message.subject)
                    subject.contains("个人记账 App 邮箱验证") && subject.contains(code)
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
        skipDownloadMessageKeys: Set<String> = emptySet(),
    ): List<DownloadedEmailAttachment> {
        val store = openStore(account, password)
        return try {
            val inbox = store.getFolder("INBOX")
            inbox.open(Folder.READ_ONLY)
            try {
                val since = computeSearchSinceDate(sinceEpochMs, System.currentTimeMillis())
                // 使用 GE（IMAP SEARCH SINCE）配合 2 天重叠窗口；已入账附件靠 SHA-256 幂等跳过，
                // 彻底避免旧版 GT 在同日内映射到「SINCE 明天」而漏掉当天新账单。
                val messages = inbox.search(ReceivedDateTerm(ReceivedDateTerm.GE, since))
                    .reversed()
                    .take(MAX_SYNC_MESSAGES)
                messages.flatMap { message ->
                    extractBillItemsFromMessage(message, skipDownloadMessageKeys)
                }
            } finally {
                runCatching { inbox.close(false) }
            }
        } finally {
            runCatching { store.close() }
        }
    }

    internal fun extractBillItemsFromMessage(
        message: Message,
        skipDownloadMessageKeys: Set<String> = emptySet(),
        urlDownloader: (String) -> DownloadedUrlPayload? = ::downloadWechatOfficialZip,
    ): List<DownloadedEmailAttachment> {
        val subject = EmailMimeDecoder.decodeHeaderText(message.subject)
        val from = EmailMimeDecoder.decodeAddresses(message.from)
        val receivedAt = message.receivedDate?.time ?: System.currentTimeMillis()
        val messageKey = message.getHeader("Message-ID")?.firstOrNull()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "${receivedAt}:${message.messageNumber}"
        val result = mutableListOf<DownloadedEmailAttachment>()
        val messageProvider = detectProvider(subject, from)
        collectAttachments(message, result, messageKey, subject, receivedAt, messageProvider)
        if (result.isNotEmpty()) {
            return if (isBillCandidate(subject, from) || result.any { isBillFileCandidate(it.fileName) }) {
                result
            } else {
                emptyList()
            }
        }
        // 微信支付邮件不带直接附件，而是在 HTML 正文给出 7 天有效的官方加密 ZIP 下载链接。
        if (isWechatBillLinkEmail(subject, from, messageProvider)) {
            if (messageKey in skipDownloadMessageKeys) return emptyList()
            val html = collectFirstHtmlBody(message)
            val downloadUrl = html?.let(::extractOfficialWechatDownloadUrl)
            if (downloadUrl != null) {
                val downloaded = runCatching { urlDownloader(downloadUrl) }.getOrNull()
                if (downloaded != null && isZipPayload(downloaded.bytes)) {
                    val fileName = downloaded.fileName?.takeIf { it.lowercase(Locale.ROOT).endsWith(".zip") }
                        ?: buildWechatFallbackZipName(subject, receivedAt)
                    return listOf(
                        DownloadedEmailAttachment(
                            messageKey = messageKey,
                            subject = subject,
                            receivedAtEpochMs = receivedAt,
                            fileName = fileName,
                            mimeType = "application/zip",
                            bytes = downloaded.bytes,
                            provider = ProviderKey.WECHAT,
                            passwordHint = defaultPasswordHint(ProviderKey.WECHAT),
                        ),
                    )
                }
            }
            return emptyList()
        }
        // 无附件邮件：支持抓取招商银行信用卡月度电子账单的 HTML 正文（免密全自动同步）。
        // 刻意不自动抓取「每日信用管家」，避免与月度电子账单同来源重复记账且缺失退款/还款/外币入账金额。
        if (isCmbMonthlyHtmlStatementCandidate(subject, from, messageProvider)) {
            val html = collectFirstHtmlBody(message)
            if (html != null && looksLikeCmbMonthlyStatementHtml(html)) {
                val fileName = buildCmbHtmlFileName(html, receivedAt)
                return listOf(
                    DownloadedEmailAttachment(
                        messageKey = messageKey,
                        subject = subject,
                        receivedAtEpochMs = receivedAt,
                        fileName = fileName,
                        mimeType = "text/html",
                        bytes = html.toByteArray(Charsets.UTF_8),
                        provider = ProviderKey.CMB,
                    ),
                )
            }
        }
        return emptyList()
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

    private fun isBillCandidate(subject: String, from: String): Boolean {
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
            ALIPAY_KEYWORDS.any { text.contains(it) } -> ProviderKey.ALIPAY
            WECHAT_KEYWORDS.any { text.contains(it) } -> ProviderKey.WECHAT
            CMB_KEYWORDS.any { text.contains(it) } -> ProviderKey.CMB
            else -> null
        }
    }

    private fun providerForAttachment(fileName: String, messageProvider: ProviderKey?): ProviderKey? {
        if (messageProvider != null) return messageProvider
        val lower = fileName.lowercase()
        return when {
            ALIPAY_FILE_KEYWORDS.any { lower.contains(it) } -> ProviderKey.ALIPAY
            WECHAT_FILE_KEYWORDS.any { lower.contains(it) } -> ProviderKey.WECHAT
            CMB_FILE_KEYWORDS.any { lower.contains(it) } -> ProviderKey.CMB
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
        val fileName = EmailMimeDecoder.resolvePartFileName(part) ?: return
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (extension !in BILL_EXTENSIONS) return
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
            passwordHint = if (extension == "zip") defaultPasswordHint(provider) else null,
        )
    }

    private fun collectFirstHtmlBody(part: Part): String? {
        if (part.isMimeType("multipart/*")) {
            val multipart = part.content as? Multipart ?: return null
            for (index in 0 until multipart.count) {
                val found = collectFirstHtmlBody(multipart.getBodyPart(index))
                if (found != null) return found
            }
            return null
        }
        if (Part.ATTACHMENT.equals(part.disposition, ignoreCase = true)) return null
        if (!part.isMimeType("text/html")) return null
        val bytes = runCatching { part.inputStream.use { it.readBytes() } }.getOrNull() ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_HTML_BODY_BYTES) return null
        val declaredCharset = runCatching { ContentType(part.contentType).getParameter("charset") }.getOrNull()
        val charset = EmailMimeDecoder.resolveCharset(declaredCharset) ?: Charsets.UTF_8
        return String(bytes, charset)
    }

    private fun isCmbMonthlyHtmlStatementCandidate(
        subject: String,
        from: String,
        provider: ProviderKey?,
    ): Boolean {
        if (provider != ProviderKey.CMB) return false
        if (subject.contains("每日信用管家") || subject.contains("满意度调查")) return false
        return subject.contains("信用卡电子账单") ||
            subject.contains("信用卡对账单") ||
            (subject.contains("电子账单") && from.lowercase(Locale.ROOT).contains("cmbchina"))
    }

    private fun looksLikeCmbMonthlyStatementHtml(html: String): Boolean =
        html.contains("fixBand15") ||
            (html.contains("statementCycle") && (html.contains("&yen;") || html.contains("¥") || html.contains("￥")))

    private fun buildCmbHtmlFileName(html: String, receivedAtEpochMs: Long): String {
        val cycle = CMB_CYCLE_REGEX.find(html)
        if (cycle != null) {
            val start = cycle.groupValues[1].replace('/', '-')
            val end = cycle.groupValues[2].replace('/', '-')
            return "招商银行信用卡电子账单_${start}_${end}.html"
        }
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(receivedAtEpochMs))
        return "招商银行信用卡电子账单_${day}.html"
    }

    internal data class DownloadedUrlPayload(
        val fileName: String?,
        val bytes: ByteArray,
    )

    private fun isWechatBillLinkEmail(
        subject: String,
        from: String,
        provider: ProviderKey?,
    ): Boolean {
        if (provider != ProviderKey.WECHAT) return false
        val lowerFrom = from.lowercase(Locale.ROOT)
        val officialSender = lowerFrom.contains("wechatpay@tencent.com") ||
            lowerFrom.contains("@tencent.com") ||
            lowerFrom.contains("@tenpay.com")
        val billSubject = subject.contains("账单") || subject.contains("流水")
        return officialSender && billSubject
    }

    internal fun extractOfficialWechatDownloadUrl(html: String): String? {
        val hrefMatches = HREF_REGEX.findAll(html).map { decodeBasicHtmlAmp(it.groupValues[1].trim()) }
        val plainMatches = PLAIN_HTTPS_URL_REGEX.findAll(html).map { decodeBasicHtmlAmp(it.value.trim()) }
        return (hrefMatches + plainMatches).firstOrNull { isTrustedWechatBillDownloadUrl(it) }
    }

    internal fun isTrustedWechatBillDownloadUrl(rawUrl: String): Boolean {
        val parsed = rawUrl.toHttpUrlOrNull() ?: return false
        if (!parsed.isHttps) return false
        val host = parsed.host.lowercase(Locale.ROOT)
        val trustedHost = host == "tenpay.wechatpay.cn" ||
            host.endsWith(".wechatpay.cn") ||
            host == "tenpay.com" ||
            host.endsWith(".tenpay.com")
        if (!trustedHost) return false
        val path = parsed.encodedPath.lowercase(Locale.ROOT)
        return path.contains("userbilldownload") || path.contains("downloadfilefromemail")
    }

    private fun downloadWechatOfficialZip(url: String): DownloadedUrlPayload? {
        if (!isTrustedWechatBillDownloadUrl(url)) return null
        val client = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "PersonalFinanceHub/${BuildConfig.VERSION_NAME}")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            if (!isTrustedWechatBillDownloadUrl(response.request.url.toString())) return null
            val body = response.body ?: return null
            val bytes = readBoundedResponse(body.byteStream(), MAX_ATTACHMENT_BYTES) ?: return null
            if (!isZipPayload(bytes)) return null
            val cd = response.header("Content-Disposition")
            val fileName = EmailMimeDecoder.extractHeaderParameter(cd, "filename")
                ?.let(::percentDecodeUtf8IfNeeded)
            return DownloadedUrlPayload(fileName = fileName, bytes = bytes)
        }
    }

    private fun readBoundedResponse(stream: java.io.InputStream, maxBytes: Long): ByteArray? = stream.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }

    private fun isZipPayload(bytes: ByteArray): Boolean =
        bytes.size >= 22 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()

    private fun buildWechatFallbackZipName(subject: String, receivedAtEpochMs: Long): String {
        val range = Regex("\\((\\d{8}-\\d{8})\\)").find(subject)?.groupValues?.get(1)
        if (range != null) return "微信支付账单流水文件($range).zip"
        val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(receivedAtEpochMs))
        return "微信支付账单流水文件($day).zip"
    }

    private fun decodeBasicHtmlAmp(url: String): String =
        url.replace("&amp;", "&").replace("&#38;", "&")

    private fun percentDecodeUtf8IfNeeded(value: String): String {
        if (!value.contains('%')) return value
        return runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)
    }

    internal companion object {
        const val CONNECT_TIMEOUT_MS = 20_000
        const val VERIFICATION_LOOKBACK_MS = 24L * 60 * 60 * 1000
        const val FIRST_SYNC_LOOKBACK_MS = 90L * 24 * 60 * 60 * 1000
        const val SYNC_OVERLAP_MS = 2L * 24 * 60 * 60 * 1000
        const val MAX_SEARCH_MESSAGES = 100
        const val MAX_SYNC_MESSAGES = 200
        const val MAX_ATTACHMENT_BYTES = 25L * 1024 * 1024
        const val MAX_HTML_BODY_BYTES = 4L * 1024 * 1024
        private val CMB_CYCLE_REGEX = Regex("(20\\d{2}/\\d{2}/\\d{2})\\s*-\\s*(20\\d{2}/\\d{2}/\\d{2})")
        private val HREF_REGEX = Regex("href\\s*=\\s*['\"]([^'\"]+)['\"]", RegexOption.IGNORE_CASE)
        private val PLAIN_HTTPS_URL_REGEX = Regex("https://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
        val BILL_EXTENSIONS = setOf("csv", "tsv", "xlsx", "pdf", "zip", "html", "htm")
        val BILL_KEYWORDS = listOf(
            "支付宝", "微信", "账单", "流水", "交易", "alipay", "wechat", "statement", "transaction",
        )
        val BILL_FILE_KEYWORDS = listOf(
            "支付宝", "微信", "账单", "流水", "交易", "alipay", "wechat", "statement", "transaction", "record",
        )
        val ALIPAY_KEYWORDS = listOf("支付宝", "alipay", "蚂蚁金服", "alipay.com")
        val WECHAT_KEYWORDS = listOf("微信支付", "微信账单", "wechat", "tenpay", "财付通", "weixin")
        val CMB_KEYWORDS = listOf("招商银行", "招行", "cmbchina", "cmb", "信用卡对账单", "信用卡电子账单")
        val ALIPAY_FILE_KEYWORDS = listOf("支付宝", "alipay")
        val WECHAT_FILE_KEYWORDS = listOf("微信", "wechat", "tenpay")
        val CMB_FILE_KEYWORDS = listOf("招商", "招行", "cmb", "信用卡", "对账单")

        fun computeSearchSinceDate(sinceEpochMs: Long?, nowEpochMs: Long): Date {
            val base = sinceEpochMs?.let { it - SYNC_OVERLAP_MS }
                ?: (nowEpochMs - FIRST_SYNC_LOOKBACK_MS)
            return Date(base.coerceAtLeast(0L))
        }

        fun defaultPasswordHint(provider: ProviderKey): String = when (provider) {
            ProviderKey.ALIPAY -> "解压码请在「支付宝 → 我的 → 账单 → 右上角… → 开具交易流水证明 → 申请记录」查看"
            ProviderKey.CMB -> "解压码请在「招商银行 App → 流水打印 → 申请记录」查看"
            ProviderKey.WECHAT -> "解压码请在「微信 → 微信支付公众号」查看（已自动从 7 天有效下载链接拉取并缓存到本机）"
        }
    }
}

/**
 * 专门处理国内银行与支付平台常见的 MIME 编码（RFC 2047 折叠编码词、GB18030/GBK/UTF-8 跨块拆分、
 * RFC 2231 `filename*=` / `filename*0*=` 延续参数），避免 `android-mail` 默认返回未解码原文导致
 * 附件后缀匹配失败（例如 `...zip?=` 或整段 Base64）。
 */
internal object EmailMimeDecoder {
    private val ENCODED_WORD = Regex("=\\?([^?\\s]+)\\?([BbQq])\\?([^?\\s]*)\\?=")
    private val FOLDING_WHITESPACE = Regex("\\r?\\n[ \\t]+")
    private val RFC2231_VALUE = Regex("^([^']*)'[^']*'(.*)$")

    fun resolvePartFileName(part: Part): String? {
        val rawDirect = runCatching { part.fileName }.getOrNull()
        val decodedDirect = decodeFileNameValue(rawDirect)
        if (!decodedDirect.isNullOrBlank()) return decodedDirect

        val disposition = runCatching { part.getHeader("Content-Disposition")?.firstOrNull() }.getOrNull()
        val fromDisposition = extractHeaderParameter(disposition, "filename")
        if (!fromDisposition.isNullOrBlank()) return fromDisposition

        val contentType = runCatching { part.getHeader("Content-Type")?.firstOrNull() }.getOrNull()
        return extractHeaderParameter(contentType, "name")
    }

    fun decodeAddresses(addresses: Array<Address>?): String {
        if (addresses.isNullOrEmpty()) return ""
        return addresses.joinToString(" ") { address ->
            if (address is InternetAddress) {
                val personal = decodeHeaderText(address.personal)
                val email = address.address.orEmpty()
                if (personal.isNotBlank()) "$personal <$email>" else email
            } else {
                decodeHeaderText(address.toString())
            }
        }
    }

    fun decodeHeaderText(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val unfolded = FOLDING_WHITESPACE.replace(raw, " ").trim()
        if (!unfolded.contains("=?")) return unfolded
        return decodeEncodedWords(unfolded)
    }

    fun decodeFileNameValue(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = FOLDING_WHITESPACE.replace(raw, " ").trim().trim('"')
        if (cleaned.isBlank()) return null
        val rfc2231 = decodeRfc2231(cleaned)
        if (rfc2231 != null) return rfc2231.trim().takeIf { it.isNotBlank() }
        val decoded = if (cleaned.contains("=?")) decodeEncodedWords(cleaned) else cleaned
        val fallback = if (decoded.contains("=?")) {
            runCatching { MimeUtility.decodeText(cleaned) }.getOrDefault(decoded)
        } else {
            decoded
        }
        return fallback.trim().trim('"').takeIf { it.isNotBlank() }
    }

    fun resolveCharset(name: String?): Charset? {
        val normalized = name?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        val candidates = when (normalized) {
            "gb2312", "gbk", "gb18030", "gb_2312-80", "csgb2312" -> listOf("GB18030", "GBK", "UTF-8")
            "utf8", "utf-8" -> listOf("UTF-8")
            else -> listOf(name.trim(), "UTF-8")
        }
        return candidates.firstNotNullOfOrNull { runCatching { Charset.forName(it) }.getOrNull() }
    }

    private fun decodeEncodedWords(input: String): String {
        val matches = ENCODED_WORD.findAll(input).toList()
        if (matches.isEmpty()) return input

        val out = StringBuilder(input.length)
        var cursor = 0
        var index = 0
        while (index < matches.size) {
            val first = matches[index]
            if (first.range.first > cursor) {
                out.append(input, cursor, first.range.first)
            }
            val charsetName = first.groupValues[1]
            val bytesOut = ByteArrayOutputStream()
            var lastEnd = first.range.last + 1
            var groupIndex = index
            // 同字符集且中间仅有空白的连续编码词先拼字节再统一解码，避免多字节汉字跨块被截断成乱码。
            while (groupIndex < matches.size) {
                val current = matches[groupIndex]
                if (groupIndex > index) {
                    val between = input.substring(lastEnd, current.range.first)
                    if (between.any { !it.isWhitespace() }) break
                    if (!current.groupValues[1].equals(charsetName, ignoreCase = true)) break
                }
                val chunk = decodeWordBytes(current.groupValues[2], current.groupValues[3])
                if (chunk == null) break
                bytesOut.write(chunk)
                lastEnd = current.range.last + 1
                groupIndex++
            }
            if (groupIndex == index) {
                out.append(first.value)
                cursor = first.range.last + 1
                index++
            } else {
                val charset = resolveCharset(charsetName) ?: Charsets.UTF_8
                out.append(String(bytesOut.toByteArray(), charset))
                cursor = lastEnd
                index = groupIndex
            }
        }
        if (cursor < input.length) {
            out.append(input, cursor, input.length)
        }
        return out.toString()
    }

    private fun decodeWordBytes(encoding: String, payload: String): ByteArray? = when (encoding.uppercase(Locale.ROOT)) {
        "B" -> runCatching { Base64.getMimeDecoder().decode(payload) }.getOrNull()
        "Q" -> decodeQPayload(payload)
        else -> null
    }

    private fun decodeQPayload(payload: String): ByteArray {
        val out = ByteArrayOutputStream(payload.length)
        var i = 0
        while (i < payload.length) {
            val c = payload[i]
            when {
                c == '_' -> {
                    out.write(' '.code)
                    i++
                }
                c == '=' && i + 2 < payload.length -> {
                    val hex = payload.substring(i + 1, i + 3).toIntOrNull(16)
                    if (hex != null) {
                        out.write(hex)
                        i += 3
                    } else {
                        out.write(c.code)
                        i++
                    }
                }
                else -> {
                    out.write(c.code)
                    i++
                }
            }
        }
        return out.toByteArray()
    }

    private fun decodeRfc2231(value: String): String? {
        val match = RFC2231_VALUE.matchEntire(value) ?: return null
        val charset = resolveCharset(match.groupValues[1]) ?: Charsets.UTF_8
        val encoded = match.groupValues[2]
        return runCatching { percentDecode(encoded, charset) }.getOrNull()
    }

    private fun percentDecode(input: String, charset: Charset): String {
        val out = ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            if (input[i] == '%' && i + 2 < input.length) {
                val hex = input.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    out.write(hex)
                    i += 3
                    continue
                }
            }
            out.write(input[i].code)
            i++
        }
        return String(out.toByteArray(), charset)
    }

    internal fun extractHeaderParameter(header: String?, paramName: String): String? {
        if (header.isNullOrBlank()) return null
        val unfolded = FOLDING_WHITESPACE.replace(header, " ")
        val segments = unfolded.split(';').drop(1)
        val continuations = mutableListOf<Pair<Int, Pair<Boolean, String>>>()
        var starSingle: String? = null
        var plain: String? = null
        for (segment in segments) {
            val eq = segment.indexOf('=')
            if (eq <= 0) continue
            val key = segment.substring(0, eq).trim().lowercase(Locale.ROOT)
            val rawVal = segment.substring(eq + 1).trim().trim('"')
            when {
                key == "$paramName*" -> starSingle = rawVal
                key == paramName -> plain = rawVal
                key.startsWith("$paramName*") -> {
                    val rest = key.removePrefix("$paramName*")
                    val isEncoded = rest.endsWith("*")
                    val idx = rest.removeSuffix("*").toIntOrNull()
                    if (idx != null) continuations += idx to (isEncoded to rawVal)
                }
            }
        }
        if (starSingle != null) {
            return decodeFileNameValue(starSingle)
        }
        if (continuations.isNotEmpty()) {
            val ordered = continuations.sortedBy { it.first }
            val combined = ordered.joinToString("") { it.second.second }
            return if (ordered.any { it.second.first }) {
                decodeRfc2231(combined) ?: runCatching { URLDecoder.decode(combined, "UTF-8") }.getOrDefault(combined)
            } else {
                decodeFileNameValue(combined)
            }
        }
        return decodeFileNameValue(plain)
    }
}
