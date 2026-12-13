package com.relos.personalfinance.importer

import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.CapitalTransferRules
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.RawRowStatus
import com.relos.personalfinance.data.RefundRecognition
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionMetadata
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

data class ParsedEvent(
    val nativeId: String?,
    val eventType: String,
    val direction: String,
    val amountDecimal: String,
    val currency: String,
    val occurredAtText: String,
    val status: String,
    val rawRow: String,
    /** 该记录在原始文件中的起始物理行号（1 起），用于无订单号时保持文件内多重性。 */
    val sourceRowNumber: Int,
    val quality: DataQuality = DataQuality.AUTHORITATIVE_UNRECONCILED,
    // ---- v3 展示元数据（不参与身份/指纹/金额口径）----
    val merchant: String = "",
    val product: String = "",
    val note: String = "",
    val paymentMethod: String = "",
    val transactionType: String = "",
    val sourceCategory: String = "",
    val suggestedCategory: String = TransactionCategory.UNCATEGORIZED.name,
    val categoryOrigin: String = CategoryOrigin.NONE,
    /** 新解析出来的行一律标记为当前元数据版本（1）。 */
    val metadataVersion: Int = 1,
)

/** 表头之后每一非空原始行的去向，用于显式报告被跳过的行。 */
data class RawRow(
    val rowIndex: Int,
    val payload: String,
    val nativeId: String?,
    val status: RawRowStatus,
)

data class ParseResult(
    val provider: ProviderKey,
    val detectedEncoding: String,
    val headerRowIndex: Int,
    val events: List<ParsedEvent>,
    val warnings: List<String>,
    /** 实际使用的分隔符说明，例如 CSV(逗号) / TSV(制表符) / XLSX(第一个工作表)。 */
    val delimiterLabel: String = "CSV(逗号)",
    /** 表头之后的所有非空原始行（含重复行、无效行、页脚行）。 */
    val rawRows: List<RawRow> = emptyList(),
    val invalidRowCount: Int = 0,
    val duplicateRowCount: Int = 0,
    val footerRowCount: Int = 0,
)

class StatementParseException(message: String) : IllegalArgumentException(message)

/**
 * 保守的 CSV/TSV/XLSX 账单解析器。
 *
 * - CSV/TSV 使用 [DelimitedScanner] 做真正的记录扫描：引号内逗号、`""` 转义、
 *   CRLF/LF/CR 与引号内换行都能正确处理，行号始终指向记录起始物理行。
 * - 金额使用 [BigDecimal] 且必须整体匹配（不会从 `约 12 元` 这类畸形文本里硬抽数字）。
 * - 日期只做保守校验：无法确认时给出警告并保留原文，不丢弃记录。
 * - 页脚/说明行保留为原始行，不会被当成交易。
 *
 * 文本/表格回归使用合成样本；招行 PDF 的真实文字流水验证记录保存在项目产物库，不随源码发布。
 * 单一样本通过不代表所有银行导出格式或真机路径已验证。
 */
object StatementParser {
    /** 单个账单文件上限，避免任意大文件把内存吃满。 */
    const val MAX_FILE_BYTES: Long = 16L * 1024 * 1024

    /**
     * 单文件最大记录数。文本解析会在内存中保留解析后的记录，因此这里取较保守的上限
     * （与 16 MiB 文件上限共同约束内存；超限直接报错而不是继续增长）。
     */
    const val MAX_RECORDS: Int = 100_000

    fun parse(provider: ProviderKey, fileName: String, bytes: ByteArray): ParseResult {
        if (bytes.size > MAX_FILE_BYTES) {
            throw StatementParseException(
                "文件约 ${sizeText(bytes.size.toLong())}，超过 ${sizeText(MAX_FILE_BYTES)} 的导入上限，已停止解析；请拆分账单后再导入",
            )
        }
        val lower = fileName.lowercase(Locale.ROOT)
        if (lower.endsWith(".pdf")) {
            // v0.13.26：先按 PDF 自己的标题判断版式，再回头看界面选的平台。
            //
            // 以前这里第一行就是 `if (provider != CMB) throw`，于是批量导入里
            // 平台默认是「支付宝」时，整批招行信用卡对账单都会被判「不支持 PDF」——
            // 用户看到的是「信用卡 pdf 怎么不支持了」。版式由文件内容决定，
            // 不该被一个界面选择挡住；只有认不出招行版式时才给出针对平台的提示。
            return CmbPdfRouter.read(bytes, declaredProvider = provider)
        }
        if (lower.endsWith(".html") || lower.endsWith(".htm")) {
            return CmbEmailHtmlReader.read(bytes)
        }
        if (lower.endsWith(".xls")) {
            throw StatementParseException(
                "${provider.label} 文件已保存，但当前版本还不能解析旧版 Excel：$fileName。" +
                    "请在官方渠道导出 CSV/TSV/XLSX 后重新导入。",
            )
        }
        if (lower.endsWith(".zip")) {
            return when (val extracted = ZipStatementExtractor.extract(fileName, bytes, password = null)) {
                is ZipExtractResult.Extracted -> {
                    if (extracted.entries.size == 1) {
                        val inner = extracted.entries.single()
                        parse(provider, inner.fileName ?: fileName, inner.bytes)
                    } else {
                        throw StatementParseException(
                            "压缩包内包含 ${extracted.entries.size} 个账单文件，请先解压再通过「选择文件 · 可多选」批量导入。",
                        )
                    }
                }
                is ZipExtractResult.PasswordRequired, is ZipExtractResult.WrongPassword ->
                    throw StatementParseException(
                        "这是加密压缩包：若来自绑定邮箱，可在「设置 → 邮箱账单」或「导入」页直接输入解压码导入；" +
                            "本地手动文件请先在手机解压后再选择 CSV/TSV/XLSX/PDF。",
                    )
                is ZipExtractResult.Unsupported -> throw StatementParseException(extracted.reason)
            }
        }
        val extension = lower.substringAfterLast('.', "")
        // v0.13.24：有些系统/网盘 provider 不返回文件名，或返回的文件名没有后缀
        // （`OpenMultipleDocuments` 在某些机型上就是这样）。这时按**字节内容**判断类型，
        // 而不是把一份能读的账单直接判死 —— 「选了 1 份却显示 0 份待确认」多半就是这个原因。
        val resolvedExtension = if (extension.isBlank()) sniffExtension(bytes) else extension
        if (resolvedExtension !in TEXT_EXTENSIONS && resolvedExtension != XLSX_EXTENSION) {
            throw StatementParseException(
                "无法识别文件类型「$fileName」（后缀：${extension.ifBlank { "无" }}）。" +
                    "请选择 .csv/.tsv/.txt/.xlsx 官方账单文件；原始文件已保存，不会写入账本。",
            )
        }

        val isXlsx = resolvedExtension == XLSX_EXTENSION
        val table: List<TableRow>
        val encoding: String
        val delimiterLabel: String
        if (isXlsx) {
            table = XlsxTableReader.read(bytes).map { TableRow(it.rowNumber, it.cells) }
            encoding = "XLSX"
            delimiterLabel = "XLSX(第一个工作表)"
        } else {
            val decoded = decode(bytes)
            encoding = decoded.encoding
            val chosen = chooseDelimiter(provider, decoded.text)
            table = chosen.rows
            delimiterLabel = chosen.label
        }
        if (table.isEmpty()) throw StatementParseException("文件没有可解析的行")

        val headerIndex = table.take(HEADER_SCAN_LIMIT).indexOfFirst { isHeader(provider, it.cells) }
        if (headerIndex < 0) throw StatementParseException("没有识别到 ${provider.label} 账单表头")

        val headers = uniqueHeaders(table[headerIndex].cells)
        val warnings = mutableListOf<String>()
        val events = ArrayList<ParsedEvent>()
        val rawRows = ArrayList<RawRow>()
        val seenNativeKeys = HashMap<String, MutableList<Pair<String, Int>>>()
        var invalidCount = 0
        var duplicateCount = 0
        var footerCount = 0
        var afterFooter = false

        for (row in table.drop(headerIndex + 1)) {
            val cells = row.cells
            if (cells.all { it.isBlank() }) continue
            val payload = cells.joinToString("\t")
            if (isFooterRow(cells)) {
                footerCount++
                afterFooter = true
                rawRows += RawRow(row.lineNumber, payload, null, RawRowStatus.FOOTER)
                continue
            }
            val values = headers.mapIndexed { index, header ->
                header to cells.getOrNull(index).orEmpty().trim()
            }.toMap()
            val event = parseEvent(values, payload, row.lineNumber, warnings)
            if (event == null) {
                if (afterFooter) {
                    footerCount++
                    rawRows += RawRow(row.lineNumber, payload, null, RawRowStatus.FOOTER)
                } else {
                    invalidCount++
                    warnings += "第 ${row.lineNumber} 行没有可识别的金额或日期，已保留原始行但未生成事件"
                    rawRows += RawRow(row.lineNumber, payload, null, RawRowStatus.INVALID)
                }
                continue
            }
            afterFooter = false
            val nativeId = event.nativeId
            if (nativeId != null) {
                val key = EventIdentity.semanticKey(
                    event.eventType,
                    event.direction,
                    event.amountDecimal,
                    event.currency,
                    event.occurredAtText,
                    event.status,
                )
                val seen = seenNativeKeys.getOrPut(nativeId) { mutableListOf() }
                val identical = seen.firstOrNull { it.first == key }
                if (identical != null) {
                    duplicateCount++
                    rawRows += RawRow(row.lineNumber, payload, nativeId, RawRowStatus.DUPLICATE)
                    continue
                }
                if (seen.isNotEmpty()) {
                    warnings += "第 ${row.lineNumber} 行与第 ${seen.first().second} 行订单号相同但金额/状态/时间不同，" +
                        "已保留为独立候选并标记待复核"
                }
                seen += key to row.lineNumber
            }
            events += event
            rawRows += RawRow(row.lineNumber, payload, nativeId, RawRowStatus.PARSED)
        }

        if (duplicateCount > 0) {
            warnings += "已跳过 $duplicateCount 条文件内重复记录（同一订单号且金额/状态/时间完全一致）"
        }
        if (footerCount > 0) {
            warnings += "已跳过 $footerCount 行页脚/说明行（保留为原始行，不生成事件）"
        }
        if (events.isEmpty()) warnings += "没有识别到有效金额和日期；原始文件仍会保留，本条导入无法确认"
        return ParseResult(
            provider = provider,
            detectedEncoding = encoding,
            headerRowIndex = headerIndex,
            events = events,
            warnings = warnings,
            delimiterLabel = delimiterLabel,
            rawRows = rawRows,
            invalidRowCount = invalidCount,
            duplicateRowCount = duplicateCount,
            footerRowCount = footerCount,
        )
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

    /**
     * v0.13.27：这份文件**自己**声明的平台；返回 null 表示无法自证，应沿用界面选择。
     *
     * 只有 PDF 能自证（招行版式带明确标题，读取器返回的 [ParseResult.provider] 恒为 CMB）。
     * CSV/XLSX 没有可靠的平台标识，仍以界面选择为准 —— 一旦猜错，跨来源同笔会全部错位。
     */
    fun detectProvider(declared: ProviderKey, fileName: String?, bytes: ByteArray): ProviderKey? {
        val lower = fileName?.lowercase(Locale.ROOT).orEmpty()
        if (lower.endsWith(".html") || lower.endsWith(".htm")) {
            return if (CmbEmailHtmlReader.looksLikeCmbHtml(bytes)) ProviderKey.CMB else null
        }
        if (!lower.endsWith(".pdf")) return null
        return try {
            CmbPdfRouter.read(bytes, declaredProvider = declared).provider
        } catch (_: Exception) {
            // 让后续真正的解析抛出准确的错误，这里只负责「如果能看出来」。
            null
        }
    }

    private data class TableRow(val lineNumber: Int, val cells: List<String>)

    private data class ChosenTable(val rows: List<TableRow>, val label: String)

    private fun isHeader(provider: ProviderKey, row: List<String>): Boolean {
        val set = row.map { it.trim() }.toSet()
        val hasTime = set.any { it in TIME_HEADERS }
        val hasAmount = set.any { it in AMOUNT_HEADERS }
        return when (provider) {
            ProviderKey.ALIPAY, ProviderKey.WECHAT -> hasTime && hasAmount &&
                set.any { it in setOf("收/支", "当前状态", "交易状态", "交易分类") }
            ProviderKey.CMB -> hasTime && hasAmount &&
                set.any { it in setOf("摘要", "交易对方", "对方户名", "余额", "借方金额", "贷方金额") }
        }
    }

    private fun parseEvent(
        values: Map<String, String>,
        rawRow: String,
        rowIndex: Int,
        warnings: MutableList<String>,
    ): ParsedEvent? {
        val rawTime = first(values, "交易时间", "交易日期", "记账日期", "发生时间", "入账时间", "时间")
        val time = normalizeTime(rawTime)
        if (time.isBlank()) return null
        var needsReview = false
        if (!confirmableDate(time)) {
            // 保守处理：日期无法确认时保留原文，但必须降级为待复核，绝不猜测日期。
            warnings += "第 $rowIndex 行日期「$time」无法确认（不是有效日期），已按原文保留并标记待复核"
            needsReview = true
        }

        // 招商银行通用文件常同时给出「借方金额」和「贷方金额」两列：
        // 没有发生额的那一列可能是空串，也可能是 0.00，因此必须按数值判断。
        val genericText = first(values, "金额", "金额(元)", "交易金额", "发生额")
        val debitText = first(values, "借方金额", "借方发生额", "支出金额")
        val creditText = first(values, "贷方金额", "贷方发生额", "收入金额")
        val generic = amountOf(genericText)
        val debit = amountOf(debitText)
        val credit = amountOf(creditText)
        // 一列非空但金额畸形时不能当成 0 参与相减，否则会凭空算出「有效」净额。
        if (debitText.isNotBlank() && debit == null) return null
        if (creditText.isNotBlank() && credit == null) return null
        if (genericText.isNotBlank() && generic == null && debit == null && credit == null) return null
        // v0.13.13：只有**真的存在**借方/贷方列时才走相减分支。
        // 之前把「金额列的值等于 0」也当成「该列不存在」，于是支付宝里真实的 0.00 行
        // （退款 0 元、0 元下单）会在下面 `?: return null` 处被整条丢掉 ——
        // 真实账单 2122 行只入库 1986 行，差的 136 行全是 0.00，用户看到的就是
        // 「这份账单明明有这么多行，却只导进来 1986 条」。
        val hasDebitCreditColumns = debitText.isNotBlank() || creditText.isNotBlank()
        val usesDebitCredit = hasDebitCreditColumns && (genericText.isBlank() || (generic != null && generic.signum() == 0))
        val net: BigDecimal = when {
            !usesDebitCredit -> generic
            debit != null || credit != null ->
                (credit ?: BigDecimal.ZERO).subtract(debit ?: BigDecimal.ZERO).takeIf { it.signum() != 0 }
            else -> null
        } ?: return null
        val amountText = storeAmount(net.abs())

        val status = first(values, "交易状态", "当前状态", "状态").ifBlank { "未知" }
        val marker = first(values, "收/支", "收支", "借贷标志", "借贷方向")
        val markerDirection = when {
            marker.contains("收入") || marker.contains("入账") || marker.contains("贷") -> "IN"
            marker.contains("支出") || marker.contains("出账") || marker.contains("借") -> "OUT"
            else -> null
        }
        val signedDirection = if (usesDebitCredit) {
            if (net.signum() > 0) "IN" else "OUT"
        } else {
            when {
                genericText.trim().startsWith("-") -> "OUT"
                genericText.trim().startsWith("+") -> "IN"
                else -> null
            }
        }
        var direction = markerDirection ?: signedDirection ?: "UNKNOWN"
        val currencyResolution = resolveCurrency(values, rowIndex, warnings)
        if (currencyResolution.needsReview) needsReview = true
        val nativeId = resolveNativeId(first(values, *NATIVE_ID_HEADERS), rowIndex, warnings)
        val typeWording = first(values, "交易类型", "摘要", "交易分类")
        val eventType = when {
            // 「交易类型/摘要」写退款才是真的退款行（整笔记录就是一次退款）。
            typeWording.contains("退款") -> "REFUND"
            // v0.14.0：「已退款」「已全额退款」这类进度措辞只说明**这笔支出被退过**，
            // 它仍然是那笔支出（退款另有独立入账行）。eventType 仍按既有口径记 REFUND，
            // 但退款识别（[RefundRecognition]）不再把 OUT 方向的进度措辞当成退款入账。
            status.contains("退款") -> "REFUND"
            typeWording.contains("转账") -> "TRANSFER"
            else -> "TRANSACTION"
        }
        if (status.contains("失败") || status.contains("关闭") || status.contains("撤销")) {
            warnings += "第 $rowIndex 行状态为 $status，已保留为非成功事件"
        }
        // 展示元数据：只从明确的展示列取值，占位符归一化为空；绝不把订单号/文件名当商户。
        val metadata = readMetadata(values, nativeId)
        // “不计收支”类账单常把收益记录导出为 UNKNOWN。已明确命中收入/支出规则时，
        // 规则本身就是方向证据：用它修正方向，并避免把这条确定收益错误降级为待复核。
        val explicitIncome = CapitalTransferRules.isExplicitIncomeCredit(
            merchant = metadata.merchant,
            product = metadata.product,
            transactionType = metadata.transactionType,
            note = metadata.note,
            sourceCategory = metadata.sourceCategory,
            paymentMethod = metadata.paymentMethod,
            direction = direction,
        )
        val explicitExpense = CapitalTransferRules.isExplicitExpenseDebit(
            merchant = metadata.merchant,
            product = metadata.product,
            transactionType = metadata.transactionType,
            note = metadata.note,
            sourceCategory = metadata.sourceCategory,
            paymentMethod = metadata.paymentMethod,
            direction = direction,
        )
        when {
            explicitIncome -> direction = "IN"
            explicitExpense -> direction = "OUT"
            direction == "UNKNOWN" -> inferKnownDirection(
                eventType = eventType,
                status = status,
                metadata = metadata,
            )?.let { direction = it }
        }
        if (direction == "UNKNOWN" && !isTerminalNonCompletedStatus(status)) {
                warnings += "第 $rowIndex 行无法判断收支方向，已保留为待复核记录"
                needsReview = true
        }
        val suggestion = TransactionClassifier.classify(
            merchant = metadata.merchant,
            product = metadata.product,
            note = metadata.note,
            transactionType = metadata.transactionType,
            sourceCategory = metadata.sourceCategory,
            eventType = eventType,
            direction = direction,
        )
        return ParsedEvent(
            nativeId = nativeId,
            eventType = eventType,
            direction = direction,
            amountDecimal = amountText,
            currency = currencyResolution.currency,
            occurredAtText = time,
            status = status,
            rawRow = rawRow,
            sourceRowNumber = rowIndex,
            quality = if (needsReview) DataQuality.NEEDS_REVIEW else DataQuality.AUTHORITATIVE_UNRECONCILED,
            merchant = metadata.merchant,
            product = metadata.product,
            note = metadata.note,
            paymentMethod = metadata.paymentMethod,
            transactionType = metadata.transactionType,
            sourceCategory = metadata.sourceCategory,
            suggestedCategory = suggestion.categoryId,
            categoryOrigin = suggestion.origin,
            metadataVersion = 1,
        )
    }

    /**
     * 支付宝常把基金、余额宝、退款和还款导出成「不计收支」，但这些文本本身仍带有
     * 足够明确的方向语义。这里仅识别白名单动作，不根据商户名、金额或支付方式猜方向。
     * 这会把真实新增记录从“待复核”恢复为正常新增，同时保持本金由本人互转规则处理。
     */
    fun inferKnownDirection(
        eventType: String,
        status: String,
        metadata: TransactionMetadata,
    ): String? {
        if (eventType == RefundRecognition.REFUND_TYPE && RefundRecognition.isCompletedRefundStatus(status)) {
            return "IN"
        }
        val text = listOf(
            metadata.merchant,
            metadata.product,
            metadata.transactionType,
            metadata.note,
            metadata.sourceCategory,
            metadata.paymentMethod,
        ).joinToString(" ") { it.trim() }
        if (text.isBlank()) return null
        if (listOf("卖出至余额宝", "赎回至余额宝", "卖出到余额宝", "赎回到余额宝").any(text::contains)) {
            return "IN"
        }
        if (listOf(
                "买入", "购买", "申购", "认购", "定投", "自动转入", "转入余额宝",
                "转出到银行卡",
            ).any(text::contains)
        ) {
            return "OUT"
        }
        // v0.13.20：**美团月付还款必须推成支出。**
        //
        // 支付宝把「美团订单-【美团月付】主动还款」导出成「不计收支」，于是这条记录
        // 方向是 UNKNOWN、金额 2596.52、状态「交易关闭」。但美团的消费明细**不在支付宝
        // 账单里** —— 这笔记账里出现的第一条相关记录就是它，如果它不算支出，这笔钱就
        // 彻底从账本上消失了。用户明确纠正过：「美团月付还款就是支出啊，美团又不在我们系统里。」
        //
        // 花呗/借呗/白条/抖音月付则不在这里推方向：它们的消费明细本身就在账单里，
        // 下单时已经算过一次支出，方向交给本人互转规则裁决（见 [DefaultLedgerRules]）。
        // 先判还款语义，再判具体是哪家：`isMeituanRepayment` 只认美团。
        if (isMeituanRepayment(text)) return "OUT"
        // 其余还款类动作不在这里推断支出：花呗等额度账户的消费已经在账单里算过，
        // 还款再算一次就是重复扣减。
        if (isRepaymentWording(text)) return null
        return null
    }

    /** 还款语义（信用借还）：方向不在此处猜测，交给用户可配置规则。 */
    fun isRepaymentWording(text: String): Boolean =
        REPAYMENT_WORDS.any { text.contains(it) }

    /**
     * 美团月付/月付账单的还款语义。
     *
     * 单独拎出来是因为它是**唯一**一个「还款即支出」的额度账户：美团的消费明细
     * 不在支付宝账单里，还款是这笔钱在账本上唯一能出现的位置。
     */
    fun isMeituanRepayment(text: String): Boolean =
        text.contains("美团") &&
            (REPAYMENT_WORDS.any { text.contains(it) } || text.contains("月付"))

    private val REPAYMENT_WORDS = listOf("还款", "还清", "代还", "还本期账单")

    private fun isTerminalNonCompletedStatus(status: String): Boolean =
        listOf("关闭", "失败", "撤销", "取消").any(status::contains)

    /**
     * 从原始列读取展示元数据。
     *
     * - 微信：交易对方/商品/商品名称/备注/支付方式/交易类型
     * - 支付宝：交易对方/对方/商品说明/商品名称/交易分类/收付款方式/备注
     * - 银行：对方户名/交易对方/摘要/用途/附言
     *
     * 取不到就是空串：不推断、不拼接、不把订单号当商户。
     */
    private fun readMetadata(values: Map<String, String>, nativeId: String?): TransactionMetadata {
        fun display(vararg names: String): String {
            val raw = first(values, *names)
            val normalized = TransactionMetadata.normalizeDisplay(raw)
            if (normalized.isEmpty()) return ""
            // 订单号不是商户名：即使某平台把单号放在「交易对方」列也直接丢弃。
            if (nativeId != null && normalized == nativeId) return ""
            return normalized
        }
        return TransactionMetadata(
            merchant = display(*MERCHANT_HEADERS),
            product = display(*PRODUCT_HEADERS),
            note = display(*NOTE_HEADERS),
            paymentMethod = display(*PAYMENT_METHOD_HEADERS),
            transactionType = display(*TRANSACTION_TYPE_HEADERS),
            sourceCategory = display(*SOURCE_CATEGORY_HEADERS),
        )
    }

    private data class CurrencyResolution(val currency: String, val needsReview: Boolean)

    /**
     * 币种解析：有币种列时只接受能识别的取值。
     * 无法识别时保留原始文本并标记待复核，**不会**默认按人民币处理。
     */
    private fun resolveCurrency(
        values: Map<String, String>,
        rowIndex: Int,
        warnings: MutableList<String>,
    ): CurrencyResolution {
        val hasColumn = CURRENCY_HEADERS.any { values.containsKey(it) }
        val raw = first(values, *CURRENCY_HEADERS)
        if (raw.isBlank()) {
            if (!hasColumn) return CurrencyResolution(DEFAULT_CURRENCY, needsReview = false)
            warnings += "第 $rowIndex 行币种为空，已暂按 $DEFAULT_CURRENCY 处理并标记待复核"
            return CurrencyResolution(DEFAULT_CURRENCY, needsReview = true)
        }
        val normalized = normalizeCurrency(raw)
        if (normalized == null) {
            warnings += "第 $rowIndex 行币种「$raw」无法识别，已保留原始币种并标记待复核（未按人民币处理）"
            return CurrencyResolution(raw.trim(), needsReview = true)
        }
        return CurrencyResolution(normalized, needsReview = false)
    }

    private fun normalizeCurrency(raw: String): String? {
        val text = raw.trim().uppercase(Locale.ROOT).replace(" ", "")
        if (text.isEmpty()) return null
        return CURRENCY_ALIASES[text] ?: text.takeIf { CURRENCY_CODE.matches(it) }
    }

    /**
     * 订单号占位符（`-`、`--`、`/`、`N/A`、`无` 等）不是真实订单号，
     * 不能参与跨文件自动去重，否则不同交易会被错误合并。
     */
    private fun resolveNativeId(raw: String, rowIndex: Int, warnings: MutableList<String>): String? {
        // 支付宝/微信导出的订单号常带尾部制表符、不换行空格（U+00A0）、全角空格（U+3000）、
        // 零宽字符，Kotlin 的 trim() 只认 Char.isWhitespace()，去不掉后三者。
        // 这些残留会让同一笔账在去重时算成两条，所以这里统一按「所有空白 + 零宽」裁剪。
        val text = raw.trim { it.isWhitespace() || it == '\u00A0' || it == '\u3000' || it == '\u200B' || it == '\uFEFF' }
        if (text.isEmpty()) return null
        val isPlaceholder = text.uppercase(Locale.ROOT) in NATIVE_ID_PLACEHOLDERS ||
            text.none { it.isLetterOrDigit() }
        if (isPlaceholder) {
            warnings += "第 $rowIndex 行订单号为占位符「$text」，已按无订单号处理（不参与自动去重）"
            return null
        }
        return text
    }


    /** 金额落库：至少两位小数，但不丢弃原始精度（外币 3 位小数保留 3 位）。 */
    private fun storeAmount(value: BigDecimal): String =
        if (value.scale() < 2) value.setScale(2).toPlainString() else value.toPlainString()

    private fun first(values: Map<String, String>, vararg names: String): String =
        names.firstNotNullOfOrNull { values[it]?.takeIf(String::isNotBlank) }.orEmpty()

    /**
     * 严格金额解析：整串必须匹配「普通数字」或「千分位数字」，
     * 不会从 `约12元`、`12.5.6` 这类畸形文本里抽出部分数字。
     * 只容忍常见的「¥/￥ 前缀 + 空格 + 结尾『元』」写法。
     */
    private fun amountOf(text: String): BigDecimal? {
        val cleaned = text
            .replace("¥", "")
            .replace("￥", "")
            .replace("\u00A0", "")
            .replace(" ", "")
            .trim()
            .removeSuffix("元")
        if (cleaned.isEmpty()) return null
        return when {
            PLAIN_AMOUNT.matches(cleaned) -> cleaned.toBigDecimalOrNull()
            THOUSANDS_AMOUNT.matches(cleaned) -> cleaned.replace(",", "").toBigDecimalOrNull()
            else -> null
        }
    }

    /**
     * 保守日期校验：只确认「是 1990..2100 之间的真实日期」。
     * 用 [LocalDate] 判断，因此 2026-02-31 这类不存在的日期会被拒绝（原文保留 + 待复核）。
     */
    private fun confirmableDate(text: String): Boolean {
        val parts = parseDateParts(text) ?: return false
        val year = parts[0].toIntOrNull() ?: return false
        val month = parts[1].toIntOrNull() ?: return false
        val day = parts[2].toIntOrNull() ?: return false
        if (year !in VALID_YEARS) return false
        return runCatching { LocalDate.of(year, month, day) }.isSuccess
    }

    private fun parseDateParts(text: String): List<String>? {
        COMPACT_DATE.matchEntire(text)?.let { match ->
            return listOf(match.groupValues[1], match.groupValues[2], match.groupValues[3])
        }
        DATE_PREFIX.find(text)?.let { match ->
            return listOf(match.groupValues[1], match.groupValues[2], match.groupValues[3])
        }
        return null
    }

    /** 页脚/说明行：只有一个非空单元格且带明显的页脚标记。 */
    private fun isFooterRow(cells: List<String>): Boolean {
        val nonBlank = cells.filter { it.isNotBlank() }
        if (nonBlank.size != 1) return false
        val text = nonBlank.single()
        return FOOTER_MARKERS.any { text.contains(it) }
    }

    /**
     * XLSX 里的日期单元格常常是 Excel 序列号（例如 45292），
     * 只对 1954..2119 之间的纯数字做转换，其余文本原样返回。
     */
    private fun normalizeTime(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || !EXCEL_SERIAL_PATTERN.matches(trimmed)) return trimmed
        val serial = trimmed.toDoubleOrNull() ?: return trimmed
        if (serial < MIN_EXCEL_SERIAL || serial > MAX_EXCEL_SERIAL) return trimmed
        return excelSerialToText(serial)
    }

    private fun excelSerialToText(serial: Double): String {
        val days = serial.toLong()
        val secondsOfDay = ((serial - days) * SECONDS_PER_DAY).roundToLong()
            .coerceIn(0L, SECONDS_PER_DAY.toLong() - 1)
        val dateText = EXCEL_EPOCH.plusDays(days).format(DATE_FORMAT)
        if (secondsOfDay == 0L) return dateText
        return "$dateText ${LocalTime.ofSecondOfDay(secondsOfDay).format(TIME_FORMAT)}"
    }

    private fun uniqueHeaders(header: List<String>): List<String> {
        val counts = mutableMapOf<String, Int>()
        return header.mapIndexed { index, raw ->
            val base = raw.trim().ifBlank { "_extra_$index" }
            val count = (counts[base] ?: 0) + 1
            counts[base] = count
            if (count == 1) base else "${base}_$count"
        }
    }

    private data class Decoded(val text: String, val encoding: String)

    private fun decode(bytes: ByteArray): Decoded {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) {
            val text = decodeStrict(bytes.copyOfRange(3, bytes.size), Charsets.UTF_8)
            if (text != null) return Decoded(text, "UTF-8")
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            decodeStrict(bytes, Charsets.UTF_16LE)?.let { return Decoded(it, "UTF-16LE") }
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            decodeStrict(bytes, Charsets.UTF_16BE)?.let { return Decoded(it, "UTF-16BE") }
        }
        // 先严格按 UTF-8 解码：失败才认为是 GB18030，避免把 GBK 文件读成乱码。
        decodeStrict(bytes, Charsets.UTF_8)?.let { return Decoded(it.removePrefix("\uFEFF"), "UTF-8") }
        decodeStrict(bytes, GB18030)?.let { return Decoded(it, "GB18030") }
        decodeStrict(bytes, Charsets.UTF_16)?.let { return Decoded(it, "UTF-16") }
        throw StatementParseException("无法识别文件编码；已尝试 UTF-8、GB18030、UTF-16")
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String? = runCatching {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }.getOrNull()

    /**
     * CSV 与 TSV 只能二选一：支付宝导出的 CSV 字段尾部常带制表符，
     * 若同时把逗号和制表符都当分隔符会导致列错位。
     * 这里用「哪种分隔符能最早识别出表头」来决定，另一种仅作为普通字符保留。
     */
    private fun chooseDelimiter(provider: ProviderKey, text: String): ChosenTable {
        val candidates = listOf(',' to "CSV(逗号)", '\t' to "TSV(制表符)").map { (delimiter, label) ->
            val records = DelimitedScanner.scan(text, delimiter, MAX_RECORDS)
            ChosenTable(
                rows = records.map { TableRow(it.startLine, it.fields) },
                label = label,
            )
        }
        val scored = candidates.map { it to headerScore(provider, it.rows) }
        val best = scored.filter { it.second >= 0 }.maxByOrNull { it.second }
        return best?.first ?: candidates.first()
    }

    /** 表头越靠前、识别到的列越多越可信；无法识别表头时返回 -1。 */
    private fun headerScore(provider: ProviderKey, rows: List<TableRow>): Int {
        val index = rows.take(HEADER_SCAN_LIMIT).indexOfFirst { isHeader(provider, it.cells) }
        if (index < 0) return -1
        return HEADER_SCORE_BASE - index * HEADER_SCORE_ROW_PENALTY + rows[index].cells.count { it.isNotBlank() }
    }

    private fun sizeText(bytes: Long): String =
        if (bytes >= 1024 * 1024) String.format(Locale.ROOT, "%.1f MiB", bytes / 1024.0 / 1024.0)
        else String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)

    private val PLAIN_AMOUNT = Regex("[-+]?\\d{1,18}(?:\\.\\d{1,6})?")
    private val THOUSANDS_AMOUNT = Regex("[-+]?\\d{1,3}(?:,\\d{3}){1,5}(?:\\.\\d{1,6})?")
    private val COMPACT_DATE = Regex("(\\d{4})(\\d{2})(\\d{2})")
    private val DATE_PREFIX = Regex("^(\\d{4})[-/年.](\\d{1,2})[-/月.](\\d{1,2})")
    private val EXCEL_SERIAL_PATTERN = Regex("\\d{5}(?:\\.\\d+)?")
    private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
    private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
    private val EXCEL_EPOCH: LocalDate = LocalDate.of(1899, 12, 30)
    private val GB18030: Charset = Charset.forName("GB18030")
    private val TEXT_EXTENSIONS = setOf("csv", "tsv", "txt")

    /**
     * v0.13.24：文件名没有后缀时按内容猜类型。
     *
     * 只区分「XLSX（ZIP 容器，头 4 字节是 PK\x03\x04）」和「文本」两类：
     * XLSX 之外的文本账单（CSV/TSV/微信支付宝导出）都交给同一个表格解析路径，
     * 用哪套分隔符由现有逻辑自己判断，所以这里不需要精确到 csv/tsv。
     *
     * PDF 不在这里处理 —— 它在上面的 `lower.endsWith(".pdf")` 分支里，
     * 没后缀的 PDF 没法可靠地自动识别成招行对账单，仍然要求文件名正确。
     */
    private fun sniffExtension(bytes: ByteArray): String {
        if (bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
        ) {
            return XLSX_EXTENSION
        }
        if (bytes.size >= 5 &&
            bytes[0] == 0x25.toByte() && bytes[1] == 0x50.toByte() && // %P
            bytes[2] == 0x44.toByte() && bytes[3] == 0x46.toByte() // DF
        ) {
            return "pdf"
        }
        return "csv"
    }
    private val TIME_HEADERS = setOf("交易时间", "交易日期", "记账日期", "发生时间", "入账时间")
    private val AMOUNT_HEADERS = setOf("金额", "金额(元)", "交易金额", "发生额", "借方金额", "贷方金额")
    private val NATIVE_ID_HEADERS = arrayOf(
        "交易订单号", "交易单号", "商户订单号", "商家订单号", "流水号", "交易流水号", "参考号",
    )
    private val CURRENCY_HEADERS = arrayOf(
        "币种", "交易币种", "货币", "币别", "交易货币", "结算币种",
    )
    /** 展示元数据列别名（顺序即优先级）：微信 -> 支付宝 -> 银行。 */
    private val MERCHANT_HEADERS = arrayOf(
        "交易对方", "对方", "对方户名", "商户名称", "商户", "收款方",
    )
    private val PRODUCT_HEADERS = arrayOf(
        "商品", "商品名称", "商品说明", "商品详情",
    )
    private val NOTE_HEADERS = arrayOf(
        "备注", "附言", "用途",
    )
    private val PAYMENT_METHOD_HEADERS = arrayOf(
        // 支付宝导出的列名带斜杠（收/付款方式），两种写法都要认。
        "支付方式", "收/付款方式", "收付款方式", "付款方式", "交易渠道", "渠道",
    )
    private val TRANSACTION_TYPE_HEADERS = arrayOf(
        "交易类型", "摘要",
    )
    private val SOURCE_CATEGORY_HEADERS = arrayOf(
        "交易分类", "账单分类", "分类",
    )
    private val NATIVE_ID_PLACEHOLDERS = setOf(
        "N/A", "NA", "NULL", "NONE", "无", "未知", "NIL", "-", "--", "---", "/", "//", "—", "－", "*",
    )
    private val CURRENCY_ALIASES = mapOf(
        "CNY" to "CNY", "RMB" to "CNY", "CNH" to "CNY", "人民币" to "CNY", "元" to "CNY",
        "¥" to "CNY", "￥" to "CNY",
        "USD" to "USD", "US$" to "USD", "$" to "USD", "美元" to "USD", "美金" to "USD",
        "HKD" to "HKD", "HK$" to "HKD", "港币" to "HKD", "港元" to "HKD",
        "EUR" to "EUR", "€" to "EUR", "欧元" to "EUR",
        "JPY" to "JPY", "JP¥" to "JPY", "日元" to "JPY", "日圆" to "JPY",
        "GBP" to "GBP", "£" to "GBP", "英镑" to "GBP",
        "SGD" to "SGD", "新加坡元" to "SGD",
        "CAD" to "CAD", "加元" to "CAD",
        "AUD" to "AUD", "澳元" to "AUD",
    )
    private val CURRENCY_CODE = Regex("[A-Z]{3}")
    private val FOOTER_MARKERS = listOf(
        "-----", "共", "导出时间", "本账单", "仅供参考", "电子客户回单", "说明：", "以上为",
    )
    private val VALID_YEARS = 1990..2100
    private const val DEFAULT_CURRENCY = "CNY"
    private const val XLSX_EXTENSION = "xlsx"
    private const val HEADER_SCAN_LIMIT = 80
    private const val HEADER_SCORE_BASE = 1_000
    private const val HEADER_SCORE_ROW_PENALTY = 10
    private const val SECONDS_PER_DAY = 86_400.0
    private const val MIN_EXCEL_SERIAL = 20_000.0
    private const val MAX_EXCEL_SERIAL = 80_000.0
}
