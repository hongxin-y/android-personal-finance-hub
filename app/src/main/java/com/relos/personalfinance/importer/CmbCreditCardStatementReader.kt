package com.relos.personalfinance.importer

import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.RawRowStatus
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.StringWriter
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import kotlin.math.abs

/**
 * 招行信用卡对账单 PDF（六列表格：交易日/记账日/交易摘要/人民币金额/卡号末四位/交易地金额）。
 *
 * 语义（与用户确认）：消费=支出(OUT)，退款=退款抵消费(REFUND/IN)，还款=资本划转(OUT，
 * 带「预约还款」措辞，由 [com.relos.personalfinance.data.CapitalTransferRules] 排除出个人收支)。
 *
 * 按列坐标提取，不 OCR；用账单分节标题（消费/退款/还款）决定收支方向，
 * 并在分节缺失时用金额的正负号兜底（v0.13.28，见 [rowSemantics]）。
 */
internal object CmbCreditCardStatementReader {
    private val headerWords = listOf("交易日", "记账日", "交易摘要", "人民币金额", "卡号末四位", "交易地金额")
    private val sectionWords = setOf("消费", "退款", "还款", "费用")
    private val dayPattern = Regex("\\d{2}/\\d{2}")
    private val numberPattern = Regex("[+-]?(?:\\d+|\\d{1,3}(?:,\\d{3})+)\\.\\d{2}")

    /**
     * v0.13.28：一行到底是支出还是入账。
     *
     * 以前只看分节标题。真实账单里「退款」分节一般能命中，但续页上没有分节标题，
     * 于是一笔冲正（人民币金额写 `-996.00`）会落进「消费」的默认分支，
     * 变成**又一笔 996 支出** —— 钱凭空多出来。金额符号是账单里最硬的事实：
     * 负数就是入账，正数就是支出；只有「还款」分节例外（还款写负数但它是支出方向的本金划转，
     * 由 [com.relos.personalfinance.data.CapitalTransferRules] 排除出个人收支）。
     */
    internal fun rowSemantics(section: String?, signIsNegative: Boolean): Pair<String, String> = when {
        section == "退款" -> "IN" to "REFUND"
        section == "还款" -> "OUT" to "TRANSACTION"
        signIsNegative -> "IN" to "REFUND"
        else -> "OUT" to "TRANSACTION"
    }
    private val statementPeriodPatterns = listOf(
        Regex("(20\\d{2})年\\s*([01]?\\d)月"),
        Regex("(20\\d{2})[./-]([01]?\\d)"),
    )

    private const val MAX_PAGES = 100
    private const val MAX_GLYPHS_PER_PAGE = 100_000

    fun read(bytes: ByteArray): ParseResult {
        if (bytes.size < 32 || !bytes.take(8).toByteArray().toString(Charsets.US_ASCII).startsWith("%PDF-")) fail("PDF 文件不完整或损坏")
        try {
            PDDocument.load(bytes).use { document ->
                if (document.isEncrypted) fail("加密 PDF 暂不支持，请在银行重新导出未加密对账单")
                if (!document.currentAccessPermission.canExtractContent()) fail("该 PDF 不允许提取文字")
                if (document.numberOfPages !in 1..MAX_PAGES) fail("仅支持 1–$MAX_PAGES 页的对账单，请按月份拆分")
                val extractor = GlyphExtractor()
                val events = ArrayList<ParsedEvent>()
                val rawRows = ArrayList<RawRow>()
                val warnings = mutableListOf(
                    "信用卡对账单交易日与记账日仅到日，无具体时刻与流水号；跨文件同日同金额可能重复，需复核。",
                    "退款笔已解析为退款（抵消费），可在“交易整理”中与对应消费匹配后按净支出统计；还款为资本划转，不计入个人收支。",
                )
                var sectionSignMismatches = 0
                var zeroAmountNonTransactionRows = 0
                var statementPeriod: YearMonth? = null
                var pageColumnX: List<Float>? = null
                // v0.13.21 修复丢行：行号必须是**全文件**累计，不能按页从 1 重来。
                // 旧实现在每页循环内 `var rowOrdinal = 0`，于是多页对账单每页都产出
                // 1..N 的行号，`EventIdentity.rawFingerprint` 只含文件 sha256 + 行号，
                // 同一文件内不同页的同号行撞键，插入时被 OnConflictStrategy.IGNORE
                // 静默丢弃 —— 真实账单 122 行只进 51 行，且界面提示「0 条重复」。
                var rowOrdinal = 0
                for (pageIndex in 0 until document.numberOfPages) {
                    if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("PDF 解析已取消")
                    extractor.startPage = pageIndex + 1
                    extractor.endPage = pageIndex + 1
                    extractor.writeText(document, StringWriter())
                    val glyphs = extractor.glyphs.toList()
                    val lines = lines(glyphs)
                    val allText = lines.joinToString("") { it.text }
                    if (pageIndex == 0) {
                        if (!allText.contains("招商银行信用卡对账单")) fail("未识别到招商银行信用卡对账单标题；扫描图片需要 OCR，本版尚未接入")
                        statementPeriod = extractStatementPeriod(allText)
                            ?: fail("未识别到账单标题中的年月，无法确认交易年份；请导出包含“YYYY年MM月”标题的原始对账单")
                    }
                    // 表头只在第 1 页出现；后续页直接从表头行正下方续接，复用第 1 页列位置，且不再按表头 y 过滤。
                    val header = lines.firstOrNull { line -> headerWords.all { line.text.contains(it) } }
                    if (header != null) {
                        val x = headerWords.map { header.xOf(it) }
                        if (x.zipWithNext().any { (a, b) -> b - a < 12f }) fail("第 ${pageIndex + 1} 页表格列位置异常")
                        pageColumnX = x
                    }
                    val columnX = pageColumnX
                        ?: fail("第 ${pageIndex + 1} 页未识别信用卡六列表头，已停止，避免漏导；扫描图片暂不支持")

                    fun cellOf(row: Line, column: Int): String =
                        lines.filter { it.y >= row.y - 4f && it.y < row.y + 10f }
                            .map { it.column(columnX[column], columnX.getOrElse(column + 1) { Float.MAX_VALUE }) }
                            .filter { it.isNotBlank() }
                            .joinToString("")
                            .trim()

                    var section: String? = null
                    val pageFirstOrdinal = rowOrdinal
                    // 表体：表头行之后，直到分节/数据行结束；数据行都是“人民币金额”列为数字的行。
                    lines.filter { it.y > (header?.y ?: 0f) }.forEach { line ->
                        val amountCell = cellOf(line, 3).replace(" ", "").replace('−', '-')
                        val trimmed = line.text.trim()
                        if (trimmed in sectionWords && amountCell.isBlank()) {
                            section = trimmed
                            return@forEach
                        }
                        // 数据行的“人民币金额”列必须是纯数字；英文表头副标注（RMB Amount 等）与分节标题都跳过。
                        if (!numberPattern.matches(amountCell)) return@forEach
                        val selected = section
                        rowOrdinal++
                        val pageRow = rowOrdinal - pageFirstOrdinal + 1
                        val dayTrans = cellOf(line, 0).replace(" ", "")
                        val dayPost = cellOf(line, 1).replace(" ", "")
                        val summary = cellOf(line, 2)
                        val card = cellOf(line, 4).replace(" ", "")
                        val original = cellOf(line, 5).replace(" ", "")
                        val dayMmDd = dayTrans.ifBlank { dayPost }
                        if (!dayPattern.matches(dayMmDd) || !numberPattern.matches(amountCell)) {
                            fail("第 ${pageIndex + 1} 页第 $pageRow 笔的日期或人民币金额无法完整确认，未导入任何交易")
                        }
                        val amount = BigDecimal(amountCell.replace(",", "")).abs()
                        val signIsNegative = amountCell.startsWith("-")
                        val (direction, type) = rowSemantics(selected, signIsNegative)
                        // 正负号校验：消费应为正；退款/还款应为负。不一致时保留符号结论并标记复核。
                        // 未命中分节（续页全是消费）按消费处理；只有明确分节才要求对应正负号。
                        val expectNegative = selected != null && selected != "消费"
                        val rowMismatch = expectNegative != signIsNegative
                        if (rowMismatch) sectionSignMismatches++
                        val repaymentKeyword = if (selected == "还款") "预约还款" else ""
                        val category = TransactionClassifier.classify(
                            merchant = summary,
                            product = summary,
                            note = original,
                            transactionType = repaymentKeyword,
                            eventType = type,
                            direction = direction,
                        )
                        // PDF 中可能有金额为 0 的费用说明行。行号必须按 PDF 数据行递增，
                        // 不能使用 events.size，否则跳过说明行后 raw_records 会出现行号冲突。
                        // v0.13.21：rowOrdinal 已提到页循环外，跨页连续递增（见上方注释）。
                        val ordinal = rowOrdinal
                        val day = inferOccurredDate(dayMmDd, statementPeriod ?: fail("账单年月缺失，无法确认交易年份"))
                        val raw = listOf("PDF page=${pageIndex + 1} row=$pageRow", day, summary, amountCell, card, original).joinToString("\t")
                        // 招行有时把“费用”标题与它的 0 元免年费明细分在不同的文字行，
                        // 坐标聚合后 section 可能仍保留上一节（例如“还款”）。摘要本身
                        // 命中费用/免年费时也按非交易说明行处理，避免误记成还款。
                        val isZeroAmountNonTransaction = amount.signum() == 0 && (
                            selected == "费用" || summary.contains("费用") || summary.contains("免年费")
                        )
                        if (isZeroAmountNonTransaction) {
                            zeroAmountNonTransactionRows++
                            rawRows += RawRow(ordinal, raw, null, RawRowStatus.NON_TRANSACTION)
                            return@forEach
                        }
                        if (amount.signum() == 0) {
                            fail("第 ${pageIndex + 1} 页第 $pageRow 笔金额为 0，未导入任何交易")
                        }
                        events += ParsedEvent(
                            null, type, direction, amount.setScale(2).toPlainString(), "CNY", day, "未知", raw, ordinal,
                            quality = if (rowMismatch) DataQuality.NEEDS_REVIEW else DataQuality.AUTHORITATIVE_UNRECONCILED,
                            merchant = summary, product = summary, note = original,
                            // v0.13.21：把「卡号末四位」并入 paymentMethod。支付宝侧记录的是
                            // 「招商银行信用卡(4995)」，招行侧只有独立的「卡号末四位」列；
                            // 两侧卡号对齐后，同时同额的多笔候选可以靠卡号唯一定位
                            // （见 SourceSemantics.cardTails），不再一律判成「候选不唯一」。
                            paymentMethod = buildString {
                                val channel = summary.substringBefore('-').takeIf { it != summary }
                                if (!channel.isNullOrBlank()) append(channel)
                                if (card.isNotBlank() && card.all { it.isDigit() }) {
                                    if (isNotEmpty()) append(' ')
                                    append("卡号").append(card)
                                }
                            },
                            transactionType = repaymentKeyword,
                            suggestedCategory = category.categoryId, categoryOrigin = category.origin,
                        )
                        rawRows += RawRow(ordinal, raw, null, RawRowStatus.PARSED)
                        if (events.size > StatementParser.MAX_RECORDS) fail("交易条数超过导入上限，请拆分文件")
                    }
                }
                if (sectionSignMismatches > 0) warnings += "$sectionSignMismatches 笔记录的金额正负号与所在分节不一致，已标记待复核，方向仍按分节处理。"
                if (zeroAmountNonTransactionRows > 0) {
                    warnings += "已跳过 $zeroAmountNonTransactionRows 条费用分节的 0 元说明行，未生成交易。"
                }
                if (events.isEmpty()) fail("没有可确认的交易记录，已停止；请检查是否为扫描件或不同版式")
                warnings += "已解析 ${document.numberOfPages} 页、${events.size} 笔；还款、退款与消费已按账单分节区分。未验证银行电子签章或验真码。"
                return ParseResult(ProviderKey.CMB, "PDF文字层", 0, events, warnings, "PDF(招行信用卡对账单)", rawRows)
            }
        } catch (error: StatementParseException) { throw error }
        catch (error: java.io.InterruptedIOException) { throw error }
        catch (error: Exception) { fail("PDF 无法读取或缺少可提取文字；加密、损坏、扫描图片及不同版式暂不支持") }
    }

    private fun fail(reason: String): Nothing = throw StatementParseException("原始 PDF 已保存；$reason")

    private fun extractStatementPeriod(text: String): YearMonth? {
        statementPeriodPatterns.firstNotNullOfOrNull { pattern ->
            pattern.find(text)?.let { match ->
                runCatching {
                    YearMonth.of(match.groupValues[1].toInt(), match.groupValues[2].toInt())
                }.getOrNull()
            }
        }?.let { return it }
        return null
    }

    /**
     * 信用卡 PDF 的交易日只有 MM/DD，没有年份。
     * 账单标题提供账单年月；在账单月份结束日之前的候选年份中，选择距离账单月份最近的一个。
     * 例如账单为 2026-03，12/31 会归到 2025-12，而不是硬编码到 2026 年。
     */
    internal fun inferOccurredDate(dayMmDd: String, statementPeriod: YearMonth): String {
        val match = Regex("(\\d{2})/(\\d{2})").matchEntire(dayMmDd)
            ?: throw StatementParseException("原始 PDF 已保存；交易日期「$dayMmDd」不是 MM/DD，无法确认年份")
        val month = match.groupValues[1].toInt()
        val day = match.groupValues[2].toInt()
        val candidates = (statementPeriod.year - 1..statementPeriod.year + 1).mapNotNull { year ->
            runCatching { LocalDate.of(year, month, day) }.getOrNull()
        }
        if (candidates.isEmpty()) {
            throw StatementParseException("原始 PDF 已保存；交易日期「$dayMmDd」不是有效日期")
        }
        val bounded = candidates.filter { !it.isAfter(statementPeriod.atEndOfMonth()) }
        val pool = bounded.ifEmpty { candidates }
        val chosen = pool.minWithOrNull(
            compareBy<LocalDate> {
                abs((it.year - statementPeriod.year) * 12L + it.monthValue - statementPeriod.monthValue)
            }.thenBy { it },
        ) ?: throw StatementParseException("原始 PDF 已保存；交易日期「$dayMmDd」无法归属到账单年月")
        return chosen.toString()
    }

    private data class Glyph(val x: Float, val y: Float, val text: String)    private data class Line(val y: Float, val glyphs: List<Glyph>) {
        val ordered = glyphs.sortedBy { it.x }
        val text = ordered.joinToString("") { it.text }.replace(" ", "")
        fun xOf(word: String): Float {
            var combined = ""
            val positions = mutableListOf<Float>()
            for (glyph in ordered) for (char in glyph.text) if (!char.isWhitespace()) { combined += char; positions += glyph.x }
            return positions[combined.indexOf(word)]
        }
        fun column(from: Float, to: Float): String = ordered.filter { it.x >= from - 1.5f && it.x < to - 1.5f }.joinToString("") { it.text }
    }
    private fun lines(glyphs: List<Glyph>): List<Line> {
        val groups = ArrayList<MutableList<Glyph>>()
        for (glyph in glyphs.sortedWith(compareBy<Glyph> { it.y }.thenBy { it.x })) {
            if (groups.isEmpty() || abs(groups.last().first().y - glyph.y) > 2f) groups += mutableListOf(glyph)
            else groups.last() += glyph
        }
        return groups.map { Line(it.first().y, it) }
    }
    private class GlyphExtractor : PDFTextStripper() {
        val glyphs = ArrayList<Glyph>()
        override fun startPage(page: PDPage) { glyphs.clear() }
        override fun processTextPosition(text: TextPosition) {
            if (glyphs.size >= MAX_GLYPHS_PER_PAGE) fail("单页文字量异常，已停止解析")
            text.unicode?.takeIf { it.isNotEmpty() }?.let { glyphs += Glyph(text.xDirAdj, text.yDirAdj, it) }
        }
    }
}
