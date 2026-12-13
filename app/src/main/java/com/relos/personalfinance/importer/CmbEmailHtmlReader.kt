package com.relos.personalfinance.importer

import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.RawRowStatus
import java.math.BigDecimal
import java.nio.charset.Charset
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale

/**
 * 招商银行信用卡 HTML 邮件账单解析器。
 *
 * - 主力支持：**招行信用卡月度电子账单**（邮箱主题「招商银行信用卡电子账单」），
 *   按 `fixBand15` 明细行 + 分节标题（还款/退款/消费/费用）解析，语义与
 *   [CmbCreditCardStatementReader] PDF 版保持完全一致，跨来源核对与卡号末四位对齐行为一致。
 * - 同时兼容手动导入保存的 **招行「每日信用管家」** HTML（邮箱同步默认不抓取每日摘要，
 *   避免与月度电子账单同来源重复入账）。
 */
internal object CmbEmailHtmlReader {
    private val META_CHARSET = Regex("charset\\s*=\\s*['\"]?([a-zA-Z0-9._-]+)", RegexOption.IGNORE_CASE)
    private val CYCLE_PATTERN = Regex("(20\\d{2})/(\\d{2})/(\\d{2})\\s*-\\s*(20\\d{2})/(\\d{2})/(\\d{2})")
    private val MONTH_TITLE_PATTERN = Regex("(20\\d{2})年\\s*([01]?\\d)月")
    private val FIX_BAND_SPLIT = Regex("(?=<[^>]+\\bid\\s*=\\s*['\"]?fixBand\\w+)", RegexOption.IGNORE_CASE)
    private val FIX_BAND_ID = Regex("^<[^>]+\\bid\\s*=\\s*['\"]?(fixBand\\w+)", RegexOption.IGNORE_CASE)
    private val TEXT_NODE = Regex(">([^<]+)<")
    private val YEN_AMOUNT = Regex("^[¥￥]\\s*([+-]?(?:\\d+|\\d{1,3}(?:,\\d{3})+)\\.\\d{2})$")
    private val MMDD_COMPACT = Regex("^(\\d{2})(\\d{2})$")
    private val MMDD_SLASH = Regex("^(\\d{2})/(\\d{2})$")
    private val CARD_TAIL = Regex("^\\d{4}$")
    private val SECTION_HEADERS = setOf("消费", "退款", "还款", "费用", "分期", "调整", "利息", "取现")

    private val DAILY_DATE_PATTERN = Regex("(20\\d{2})/(\\d{2})/(\\d{2})(?:\\s|&nbsp;)*您的消费明细如下")
    private val DAILY_TIME_PATTERN = Regex("^\\d{2}:\\d{2}:\\d{2}$")
    private val DAILY_AMOUNT_PATTERN = Regex("^([A-Z]{3})\\s*([+-]?(?:\\d+|\\d{1,3}(?:,\\d{3})+)\\.\\d{2})$")
    private val DAILY_DESC_PATTERN = Regex("^尾号(\\d{4})\\s+(\\S+)\\s+(.+)$")

    private val NUMERIC_ENTITY_DEC = Regex("&#(\\d+);")
    private val NUMERIC_ENTITY_HEX = Regex("&#[xX]([0-9a-fA-F]+);")

    fun looksLikeCmbHtml(bytes: ByteArray): Boolean {
        val text = decodeHtml(bytes).first
        return isMonthlyStatement(text) || isDailyDigest(text)
    }

    fun read(bytes: ByteArray): ParseResult {
        if (bytes.isEmpty()) throw StatementParseException("HTML 账单文件为空")
        val (html, encoding) = decodeHtml(bytes)
        return when {
            isMonthlyStatement(html) -> parseMonthlyStatement(html, encoding)
            isDailyDigest(html) -> parseDailyDigest(html, encoding)
            else -> throw StatementParseException(
                "未识别到招商银行信用卡电子账单 HTML 结构；目前仅支持招行信用卡电子账单或每日信用管家邮件正文。",
            )
        }
    }

    private fun isMonthlyStatement(html: String): Boolean =
        html.contains("fixBand15") ||
            (html.contains("statementCycle") && (html.contains("账单") || html.contains("&yen;") || html.contains("¥") || html.contains("￥")))

    private fun isDailyDigest(html: String): Boolean =
        DAILY_DATE_PATTERN.containsMatchIn(html) && html.contains("fixBand4")

    private fun parseMonthlyStatement(html: String, encoding: String): ParseResult {
        val cycleMatch = CYCLE_PATTERN.find(html)
        val cycleStart = cycleMatch?.let {
            runCatching {
                LocalDate.of(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt())
            }.getOrNull()
        }
        val cycleEnd = cycleMatch?.let {
            runCatching {
                LocalDate.of(it.groupValues[4].toInt(), it.groupValues[5].toInt(), it.groupValues[6].toInt())
            }.getOrNull()
        }
        val statementPeriod: YearMonth = cycleEnd?.let { YearMonth.from(it) }
            ?: MONTH_TITLE_PATTERN.find(html)?.let {
                runCatching { YearMonth.of(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }.getOrNull()
            }
            ?: throw StatementParseException("招行电子账单 HTML 中未找到账单周期或年月，无法确认交易年份")

        val events = ArrayList<ParsedEvent>()
        val rawRows = ArrayList<RawRow>()
        val warnings = mutableListOf(
            "信用卡电子账单交易日与记账日仅到日，无具体时刻与流水号；跨文件同日同金额可能重复，需复核。",
            "退款笔已解析为退款（抵消费），还款为资本划转，不计入个人收支。",
        )
        var section: String? = null
        var rowOrdinal = 0
        var sectionSignMismatches = 0
        var zeroAmountNonTransactionRows = 0

        val blocks = FIX_BAND_SPLIT.split(html)
        for (block in blocks) {
            val bandId = FIX_BAND_ID.find(block)?.groupValues?.get(1) ?: continue
            val cells = extractTextCells(block)
            if (cells.isEmpty()) continue
            if (cells.size == 1 && cells[0] in SECTION_HEADERS) {
                section = cells[0]
                continue
            }
            if (!bandId.equals("fixBand15", ignoreCase = true)) continue

            val amountIndex = cells.indexOfFirst { YEN_AMOUNT.matches(it) }
            if (amountIndex < 2) continue

            val amountMatch = YEN_AMOUNT.matchEntire(cells[amountIndex]) ?: continue
            val amountText = amountMatch.groupValues[1].replace(" ", "").replace('−', '-')
            val summary = cells[amountIndex - 1].trim()
            val dateCells = cells.subList(0, amountIndex - 1).mapNotNull(::normalizeMmDd)
            val dayMmDd = dateCells.firstOrNull()
                ?: throw StatementParseException("招行电子账单 HTML 第 ${rowOrdinal + 1} 笔缺少有效交易日期，已停止导入")

            val card = cells.getOrNull(amountIndex + 1)?.takeIf { CARD_TAIL.matches(it) }.orEmpty()
            val tailStart = if (card.isNotEmpty()) amountIndex + 2 else amountIndex + 1
            val original = if (tailStart < cells.size) {
                cells.subList(tailStart, cells.size).joinToString(" ").trim()
            } else {
                ""
            }

            rowOrdinal++
            val amount = BigDecimal(amountText.replace(",", "")).abs()
            val signIsNegative = amountText.startsWith("-")
            val selected = section
            val (direction, type) = CmbCreditCardStatementReader.rowSemantics(selected, signIsNegative)
            val expectNegative = selected != null && selected != "消费" && selected != "分期" && selected != "取现" && selected != "利息"
            val rowMismatch = expectNegative != signIsNegative
            if (rowMismatch) sectionSignMismatches++

            val day = inferOccurredDate(dayMmDd, cycleStart, cycleEnd, statementPeriod)
            val raw = listOf("HTML row=$rowOrdinal", day, summary, amountText, card, original).joinToString("\t")

            val isZeroAmountNonTransaction = amount.signum() == 0 && (
                selected == "费用" || summary.contains("费用") || summary.contains("免年费")
            )
            if (isZeroAmountNonTransaction) {
                zeroAmountNonTransactionRows++
                rawRows += RawRow(rowOrdinal, raw, null, RawRowStatus.NON_TRANSACTION)
                continue
            }
            if (amount.signum() == 0) {
                throw StatementParseException("招行电子账单 HTML 第 $rowOrdinal 笔金额为 0，未导入任何交易")
            }

            val repaymentKeyword = if (selected == "还款") "预约还款" else ""
            val category = TransactionClassifier.classify(
                merchant = summary,
                product = summary,
                note = original,
                transactionType = repaymentKeyword,
                eventType = type,
                direction = direction,
            )
            events += ParsedEvent(
                nativeId = null,
                eventType = type,
                direction = direction,
                amountDecimal = amount.setScale(2).toPlainString(),
                currency = "CNY",
                occurredAtText = day,
                status = "未知",
                rawRow = raw,
                sourceRowNumber = rowOrdinal,
                quality = if (rowMismatch) DataQuality.NEEDS_REVIEW else DataQuality.AUTHORITATIVE_UNRECONCILED,
                merchant = summary,
                product = summary,
                note = original,
                paymentMethod = buildPaymentMethod(summary, card),
                transactionType = repaymentKeyword,
                suggestedCategory = category.categoryId,
                categoryOrigin = category.origin,
            )
            rawRows += RawRow(rowOrdinal, raw, null, RawRowStatus.PARSED)
            if (events.size > StatementParser.MAX_RECORDS) {
                throw StatementParseException("交易条数超过导入上限，请拆分文件")
            }
        }

        if (sectionSignMismatches > 0) {
            warnings += "$sectionSignMismatches 笔记录的金额正负号与所在分节不一致，已标记待复核。"
        }
        if (zeroAmountNonTransactionRows > 0) {
            warnings += "已跳过 $zeroAmountNonTransactionRows 条费用分节的 0 元说明行，未生成交易。"
        }
        if (events.isEmpty()) {
            throw StatementParseException("招行信用卡电子账单 HTML 中未解析到任何交易记录")
        }
        val cycleLabel = if (cycleStart != null && cycleEnd != null) "$cycleStart ~ $cycleEnd" else statementPeriod.toString()
        warnings += "已从招行信用卡电子账单 HTML（账期 $cycleLabel）解析 ${events.size} 笔交易。"
        return ParseResult(
            provider = ProviderKey.CMB,
            detectedEncoding = encoding,
            headerRowIndex = 0,
            events = events,
            warnings = warnings,
            delimiterLabel = "HTML(招行信用卡电子账单)",
            rawRows = rawRows,
        )
    }

    private fun parseDailyDigest(html: String, encoding: String): ParseResult {
        val dateMatch = DAILY_DATE_PATTERN.find(html)
            ?: throw StatementParseException("招行每日信用管家 HTML 缺少交易日期")
        val day = "${dateMatch.groupValues[1]}-${dateMatch.groupValues[2]}-${dateMatch.groupValues[3]}"
        val blocks = Regex("(?=<[^>]+\\bid\\s*=\\s*['\"]?fixBand4['\"]?)", RegexOption.IGNORE_CASE).split(html).drop(1)
        val events = ArrayList<ParsedEvent>()
        val rawRows = ArrayList<RawRow>()
        var rowOrdinal = 0
        for (block in blocks) {
            val cells = extractTextCells(block)
            val timeText = cells.firstOrNull { DAILY_TIME_PATTERN.matches(it) } ?: continue
            val amountMatch = cells.firstNotNullOfOrNull { DAILY_AMOUNT_PATTERN.matchEntire(it) } ?: continue
            val descMatch = cells.firstNotNullOfOrNull { DAILY_DESC_PATTERN.matchEntire(it) } ?: continue

            val currency = amountMatch.groupValues[1].uppercase(Locale.ROOT)
            val rawAmount = amountMatch.groupValues[2].replace(",", "")
            val amount = BigDecimal(rawAmount).abs()
            if (amount.signum() == 0) continue

            val card = descMatch.groupValues[1]
            val txKind = descMatch.groupValues[2].trim()
            val summary = descMatch.groupValues[3].trim()
            val isRefund = txKind.contains("退") || rawAmount.startsWith("-")
            val direction = if (isRefund) "IN" else "OUT"
            val eventType = if (isRefund) "REFUND" else "TRANSACTION"
            val occurredAt = "$day $timeText"

            rowOrdinal++
            val raw = listOf("HTML-DAILY row=$rowOrdinal", occurredAt, "$currency $rawAmount", card, txKind, summary).joinToString("\t")
            val category = TransactionClassifier.classify(
                merchant = summary,
                product = summary,
                note = txKind,
                transactionType = txKind,
                eventType = eventType,
                direction = direction,
            )
            events += ParsedEvent(
                nativeId = null,
                eventType = eventType,
                direction = direction,
                amountDecimal = amount.setScale(2).toPlainString(),
                currency = currency,
                occurredAtText = occurredAt,
                status = "未知",
                rawRow = raw,
                sourceRowNumber = rowOrdinal,
                quality = DataQuality.AUTHORITATIVE_UNRECONCILED,
                merchant = summary,
                product = summary,
                note = txKind,
                paymentMethod = buildPaymentMethod(summary, card),
                transactionType = txKind,
                suggestedCategory = category.categoryId,
                categoryOrigin = category.origin,
            )
            rawRows += RawRow(rowOrdinal, raw, null, RawRowStatus.PARSED)
        }
        if (events.isEmpty()) {
            throw StatementParseException("招行每日信用管家 HTML 中未解析到消费明细")
        }
        return ParseResult(
            provider = ProviderKey.CMB,
            detectedEncoding = encoding,
            headerRowIndex = 0,
            events = events,
            warnings = listOf("已从招行每日信用管家 HTML（$day）解析 ${events.size} 笔消费；若后续导入同月电子账单请注意去重。"),
            delimiterLabel = "HTML(招行每日信用管家)",
            rawRows = rawRows,
        )
    }

    private fun buildPaymentMethod(summary: String, card: String): String = buildString {
        val channel = summary.substringBefore('-').takeIf { it != summary }
        if (!channel.isNullOrBlank()) append(channel)
        if (card.isNotBlank() && card.all { it.isDigit() }) {
            if (isNotEmpty()) append(' ')
            append("卡号").append(card)
        }
    }

    private fun normalizeMmDd(cell: String): String? {
        val trimmed = cell.trim()
        MMDD_SLASH.matchEntire(trimmed)?.let { return trimmed }
        MMDD_COMPACT.matchEntire(trimmed)?.let { match ->
            val mm = match.groupValues[1].toIntOrNull() ?: return null
            val dd = match.groupValues[2].toIntOrNull() ?: return null
            if (mm in 1..12 && dd in 1..31) return "${match.groupValues[1]}/${match.groupValues[2]}"
        }
        return null
    }

    internal fun inferOccurredDate(
        dayMmDd: String,
        cycleStart: LocalDate?,
        cycleEnd: LocalDate?,
        statementPeriod: YearMonth,
    ): String {
        if (cycleStart != null && cycleEnd != null) {
            val match = MMDD_SLASH.matchEntire(dayMmDd)
            if (match != null) {
                val month = match.groupValues[1].toInt()
                val day = match.groupValues[2].toInt()
                val windowStart = cycleStart.minusDays(7)
                val windowEnd = cycleEnd.plusDays(7)
                val inWindow = (cycleStart.year - 1..cycleEnd.year + 1)
                    .mapNotNull { year -> runCatching { LocalDate.of(year, month, day) }.getOrNull() }
                    .firstOrNull { !it.isBefore(windowStart) && !it.isAfter(windowEnd) }
                if (inWindow != null) return inWindow.toString()
            }
        }
        return CmbCreditCardStatementReader.inferOccurredDate(dayMmDd, statementPeriod)
    }

    private fun extractTextCells(htmlChunk: String): List<String> =
        TEXT_NODE.findAll(htmlChunk)
            .map { decodeHtmlEntities(it.groupValues[1]).replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotEmpty() }
            .toList()

    private fun decodeHtmlEntities(raw: String): String {
        var text = raw
            .replace("&nbsp;", " ")
            .replace("&yen;", "¥")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
        if (text.contains("&#")) {
            text = NUMERIC_ENTITY_DEC.replace(text) { match ->
                match.groupValues[1].toIntOrNull()?.let { cp -> runCatching { String(Character.toChars(cp)) }.getOrNull() }
                    ?: match.value
            }
            text = NUMERIC_ENTITY_HEX.replace(text) { match ->
                match.groupValues[1].toIntOrNull(16)?.let { cp -> runCatching { String(Character.toChars(cp)) }.getOrNull() }
                    ?: match.value
            }
        }
        return text
    }

    private fun decodeHtml(bytes: ByteArray): Pair<String, String> {
        val headAscii = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1)
        val declared = META_CHARSET.find(headAscii)?.groupValues?.get(1)?.trim()
        if (!declared.isNullOrBlank()) {
            val cs = resolveCharset(declared)
            if (cs != null) return String(bytes, cs) to cs.name()
        }
        val utf8 = String(bytes, Charsets.UTF_8)
        if (!utf8.contains('\uFFFD')) return utf8 to "UTF-8"
        val gb = resolveCharset("GB18030") ?: Charsets.UTF_8
        return String(bytes, gb) to gb.name()
    }

    private fun resolveCharset(name: String): Charset? {
        val lower = name.lowercase(Locale.ROOT)
        val candidates = when (lower) {
            "gb2312", "gbk", "gb18030" -> listOf("GB18030", "GBK", "UTF-8")
            "utf8", "utf-8" -> listOf("UTF-8")
            else -> listOf(name, "UTF-8")
        }
        return candidates.firstNotNullOfOrNull { runCatching { Charset.forName(it) }.getOrNull() }
    }
}
