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
import kotlin.math.abs

/** 招行六列文字 PDF。按列坐标提取，不对扫描图 OCR，不猜丢失的正负号或日期。 */
internal object CmbPdfStatementReader {
    private val headers = listOf("记账日期", "货币", "交易金额", "联机余额", "交易摘要", "对手信息")
    private val datePattern = Regex("\\d{4}-\\d{2}-\\d{2}")
    private val numberPattern = Regex("[+-]?(?:\\d+|\\d{1,3}(?:,\\d{3})+)\\.\\d{2}")
    private const val MAX_PAGES = 100
    private const val MAX_GLYPHS_PER_PAGE = 100_000

    fun read(bytes: ByteArray): ParseResult {
        if (bytes.size < 32 || !bytes.take(8).toByteArray().toString(Charsets.US_ASCII).startsWith("%PDF-")) fail("PDF 文件不完整或损坏")
        try {
            PDDocument.load(bytes).use { document ->
                if (document.isEncrypted) fail("加密 PDF 暂不支持，请在银行重新导出未加密流水")
                if (!document.currentAccessPermission.canExtractContent()) fail("该 PDF 不允许提取文字")
                if (document.numberOfPages !in 1..MAX_PAGES) fail("仅支持 1–$MAX_PAGES 页的交易流水，请按日期拆分")
                val extractor = GlyphExtractor()
                val events = ArrayList<ParsedEvent>()
                val rawRows = ArrayList<RawRow>()
                val warnings = mutableListOf("招行 PDF 仅提供记账日期，没有具体时刻及交易流水号；跨文件同日同金额可能重复，需复核。", "银行资金流水含理财申赎、还款等资金移动，请标记本人互转或匹配跨平台记录后再看净支出。")
                val previousBalance = mutableMapOf<String, BigDecimal>()
                var balanceMismatches = 0
                for (pageIndex in 0 until document.numberOfPages) {
                    if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("PDF 解析已取消")
                    extractor.startPage = pageIndex + 1
                    extractor.endPage = pageIndex + 1
                    extractor.writeText(document, StringWriter())
                    val glyphs = extractor.glyphs.toList()
                    val lines = lines(glyphs)
                    val allText = lines.joinToString("") { it.text }
                    if (pageIndex == 0 && !allText.contains("招商银行交易流水")) fail("未识别到招商银行交易流水标题；扫描图片需要 OCR，本版尚未接入")
                    val header = lines.firstOrNull { line -> headers.all { line.text.contains(it) } }
                        ?: fail("第 ${pageIndex + 1} 页未识别六列表头，已停止，避免漏导；扫描图片暂不支持")
                    val columnX = headers.map { header.xOf(it) }
                    if (columnX.zipWithNext().any { (a, b) -> b - a < 12f }) fail("第 ${pageIndex + 1} 页表格列位置异常")
                    val dateLines = lines.filter { line ->
                        line.y > header.y && (
                            datePattern.matches(line.column(columnX[0], columnX[1]).replace(" ", "")) ||
                                Regex("[A-Z]{3}").matches(line.column(columnX[1], columnX[2]).replace(" ", "")) &&
                                line.column(columnX[2], columnX[3]).isNotBlank()
                            )
                    }
                    if (dateLines.isEmpty()) fail("第 ${pageIndex + 1} 页没有可确认的交易记录，已停止；请检查是否为扫描件或不同版式")
                    dateLines.forEachIndexed { rowIndex, dateLine ->
                        val upper = if (rowIndex == 0) dateLine.y - 12f else (dateLines[rowIndex - 1].y + dateLine.y) / 2f
                        val lower = if (rowIndex == dateLines.lastIndex) dateLine.y + 14f else (dateLine.y + dateLines[rowIndex + 1].y) / 2f
                        val rowLines = lines.filter { it.y >= upper && it.y < lower }
                        fun cell(column: Int): String = rowLines.map { it.column(columnX[column], columnX.getOrElse(column + 1) { Float.MAX_VALUE }) }
                            .filter { it.isNotBlank() }.joinToString("")
                        val day = cell(0).replace(" ", "")
                        val ccy = cell(1).replace(" ", "")
                        val amountText = cell(2).replace(" ", "").replace('−', '-')
                        val balanceText = cell(3).replace(" ", "").replace('−', '-')
                        if (!datePattern.matches(day) || runCatching { LocalDate.parse(day) }.isFailure || !Regex("[A-Z]{3}").matches(ccy) ||
                            !numberPattern.matches(amountText) || !numberPattern.matches(balanceText)) {
                            fail("第 ${pageIndex + 1} 页第 ${rowIndex + 1} 笔的日期、币种、金额或余额无法完整确认，未导入任何交易")
                        }
                        val amount = BigDecimal(amountText.replace(",", ""))
                        val balance = BigDecimal(balanceText.replace(",", ""))
                        val summary = cell(4).trim()
                        val merchant = cell(5).trim()
                        val direction = when (amount.signum()) { -1 -> "OUT"; 1 -> "IN"; else -> "UNKNOWN" }
                        val previous = previousBalance.put(ccy, balance)
                        val mismatch = previous != null && previous.add(amount).compareTo(balance) != 0
                        if (mismatch) balanceMismatches++
                        val type = if (summary.contains("退款") && direction == "IN") "REFUND" else "TRANSACTION"
                        val category = TransactionClassifier.classify(merchant, summary, "", summary, "", type, direction)
                        val ordinal = events.size + 1
                        val raw = listOf("PDF page=${pageIndex + 1} row=${rowIndex + 1}", day, ccy, amountText, balanceText, summary, merchant).joinToString("\t")
                        events += ParsedEvent(null, type, direction, amount.abs().setScale(2).toPlainString(), ccy, day, "未知", raw, ordinal,
                            quality = if (mismatch || amount.signum() == 0) DataQuality.NEEDS_REVIEW else DataQuality.AUTHORITATIVE_UNRECONCILED,
                            merchant = merchant, product = summary, transactionType = summary,
                            suggestedCategory = category.categoryId, categoryOrigin = category.origin)
                        rawRows += RawRow(ordinal, raw, null, RawRowStatus.PARSED)
                        if (events.size > StatementParser.MAX_RECORDS) fail("交易条数超过导入上限，请拆分文件")
                    }
                }
                if (balanceMismatches > 0) warnings += "$balanceMismatches 笔记录与上一笔同币种余额不连续，已标记待复核；请核对银行原件和导出范围。"
                warnings += "已解析 ${document.numberOfPages} 页、${events.size} 笔；逐行保留原始 PDF 与提取字段。未验证银行电子签章或验真码。"
                return ParseResult(ProviderKey.CMB, "PDF文字层", 0, events, warnings, "PDF(招行六列文字流水)", rawRows)
            }
        } catch (error: StatementParseException) { throw error }
        catch (error: java.io.InterruptedIOException) { throw error }
        catch (error: Exception) { fail("PDF 无法读取或缺少可提取文字；加密、损坏、扫描图片及不同版式暂不支持") }
    }

    private fun fail(reason: String): Nothing = throw StatementParseException("原始 PDF 已保存；$reason")

    private data class Glyph(val x: Float, val y: Float, val text: String)
    private data class Line(val y: Float, val glyphs: List<Glyph>) {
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
