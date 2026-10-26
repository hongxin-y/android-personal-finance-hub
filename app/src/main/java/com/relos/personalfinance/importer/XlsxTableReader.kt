package com.relos.personalfinance.importer

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 最小 XLSX 读取器：共享字符串 + 第一个工作表。
 *
 * 安全/内存边界：解压总量 64 MiB、单个内部文件 32 MiB、条目数 64、行数 20 万、列数 256。
 * 行号取自 `row/@r`（真实 Excel 行号），缺失时才退回顺序号，避免稀疏行导致来源行号错位。
 */
internal object XlsxTableReader {
    const val MAX_TOTAL_UNCOMPRESSED_BYTES: Long = 64L * 1024 * 1024
    const val MAX_ENTRY_BYTES: Long = 32L * 1024 * 1024
    const val MAX_ENTRIES: Int = 64
    const val MAX_ROWS: Int = 200_000
    const val MAX_COLUMNS: Int = 256

    data class XlsxRow(val rowNumber: Int, val cells: List<String>)

    private const val SHARED_STRINGS = "xl/sharedStrings.xml"
    private const val WORKBOOK = "xl/workbook.xml"
    private const val WORKBOOK_RELS = "xl/_rels/workbook.xml.rels"

    fun read(bytes: ByteArray): List<XlsxRow> {
        val entries = readEntries(bytes)
        val sheetPath = firstSheetPath(entries)
            ?: throw StatementParseException("XLSX 中没有找到第一个工作表")
        val shared = entries[SHARED_STRINGS]?.let(::readSharedStrings).orEmpty()
        return readSheet(entries.getValue(sheetPath), shared)
    }

    private fun readEntries(bytes: ByteArray): Map<String, ByteArray> {
        val entries = mutableMapOf<String, ByteArray>()
        var totalUncompressed = 0L
        var entryCount = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                entryCount++
                if (entryCount > MAX_ENTRIES) {
                    throw StatementParseException("XLSX 内部条目超过 $MAX_ENTRIES 个上限，已停止解析")
                }
                val name = entry.name
                val wanted = name == SHARED_STRINGS || name == WORKBOOK || name == WORKBOOK_RELS ||
                    (name.startsWith("xl/worksheets/") && name.endsWith(".xml"))
                if (wanted) {
                    val content = readEntry(zip)
                    totalUncompressed += content.size
                    if (totalUncompressed > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                        throw StatementParseException(
                            "XLSX 解压后内容超过 ${MAX_TOTAL_UNCOMPRESSED_BYTES / 1024 / 1024} MiB 上限，已停止解析",
                        )
                    }
                    entries[name] = content
                }
            }
        }
        if (entries.isEmpty()) throw StatementParseException("不是可解析的 XLSX 文件（未找到工作簿内容）")
        return entries
    }

    private fun readEntry(zip: ZipInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = zip.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > MAX_ENTRY_BYTES) throw StatementParseException("XLSX 内部文件过大，已停止解析")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /**
     * 第一个工作表不一定叫 sheet1.xml，顺序由 xl/workbook.xml 的 sheet 顺序决定，
     * 因此优先按 workbook + rels 解析，失败时退回 sheet1.xml / 最小序号的工作表。
     */
    private fun firstSheetPath(entries: Map<String, ByteArray>): String? {
        val workbook = entries[WORKBOOK]
        val rels = entries[WORKBOOK_RELS]
        if (workbook != null && rels != null) {
            val relationId = runCatching {
                val sheets = factory().newDocumentBuilder()
                    .parse(ByteArrayInputStream(workbook))
                    .getElementsByTagName("sheet")
                (0 until sheets.length)
                    .map { sheets.item(it) }
                    .firstOrNull()
                    ?.attributes
                    ?.getNamedItem("r:id")
                    ?.nodeValue
            }.getOrNull()
            if (!relationId.isNullOrBlank()) {
                val target = runCatching {
                    val relationships = factory().newDocumentBuilder()
                        .parse(ByteArrayInputStream(rels))
                        .getElementsByTagName("Relationship")
                    (0 until relationships.length)
                        .map { relationships.item(it) }
                        .firstOrNull { it.attributes?.getNamedItem("Id")?.nodeValue == relationId }
                        ?.attributes
                        ?.getNamedItem("Target")
                        ?.nodeValue
                }.getOrNull()
                if (!target.isNullOrBlank()) {
                    val normalized = target.removePrefix("/").let { if (it.startsWith("xl/")) it else "xl/$it" }
                    if (entries.containsKey(normalized)) return normalized
                }
            }
        }
        entries["xl/worksheets/sheet1.xml"]?.let { return "xl/worksheets/sheet1.xml" }
        return entries.keys
            .filter { it.startsWith("xl/worksheets/") && it.endsWith(".xml") }
            .minByOrNull(::sheetOrder)
    }

    private fun sheetOrder(path: String): Int =
        Regex("(\\d+)").findAll(path).lastOrNull()?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE

    private fun factory() = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = false
        runCatching { isExpandEntityReferences = false }
        runCatching { isXIncludeAware = false }
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
    }

    private fun readSharedStrings(bytes: ByteArray): List<String> {
        val document = factory().newDocumentBuilder().parse(ByteArrayInputStream(bytes))
        return (0 until document.getElementsByTagName("si").length).map { index ->
            document.getElementsByTagName("si").item(index).textContent.orEmpty()
        }
    }

    private fun readSheet(bytes: ByteArray, shared: List<String>): List<XlsxRow> {
        val document = factory().newDocumentBuilder().parse(ByteArrayInputStream(bytes))
        val rows = document.getElementsByTagName("row")
        if (rows.length > MAX_ROWS) {
            throw StatementParseException("XLSX 行数 ${rows.length} 超过 $MAX_ROWS 行上限，已停止解析")
        }
        val result = mutableListOf<XlsxRow>()
        for (rowIndex in 0 until rows.length) {
            val row = rows.item(rowIndex)
            val excelRowNumber = row.attributes?.getNamedItem("r")?.nodeValue?.toIntOrNull()
                ?: (rowIndex + 1)
            val cells = row.childNodes
            val values = mutableMapOf<Int, String>()
            var maxColumn = -1
            for (cellIndex in 0 until cells.length) {
                val cell = cells.item(cellIndex)
                if (cell.nodeName != "c") continue
                val ref = cell.attributes?.getNamedItem("r")?.nodeValue.orEmpty()
                val column = columnIndex(ref)
                if (column >= MAX_COLUMNS) {
                    throw StatementParseException("XLSX 列数超过 $MAX_COLUMNS 列上限，已停止解析")
                }
                val type = cell.attributes?.getNamedItem("t")?.nodeValue.orEmpty()
                val rawValue = childText(cell, "v")
                val value = when (type) {
                    "s" -> shared.getOrNull(rawValue.toIntOrNull() ?: -1).orEmpty()
                    "inlineStr" -> childText(cell, "is")
                    else -> rawValue
                }
                values[column] = value
                maxColumn = maxOf(maxColumn, column)
            }
            result += XlsxRow(excelRowNumber, (0..maxColumn).map { values[it].orEmpty() })
        }
        return result
    }

    private fun childText(node: org.w3c.dom.Node, name: String): String =
        (0 until node.childNodes.length)
            .map { node.childNodes.item(it) }
            .firstOrNull { it.nodeName == name }
            ?.textContent.orEmpty()

    private fun columnIndex(ref: String): Int {
        val letters = ref.takeWhile { it.isLetter() }.uppercase()
        var value = 0
        for (letter in letters) value = value * 26 + (letter - 'A' + 1)
        return (value - 1).coerceAtLeast(0)
    }
}
