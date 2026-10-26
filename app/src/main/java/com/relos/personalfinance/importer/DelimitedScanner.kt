package com.relos.personalfinance.importer

/**
 * 保守但正确的分隔符记录扫描器（RFC 4180 子集）：
 *
 * - 引号内的分隔符、换行（LF/CRLF/CR）和 `""` 转义都保留在字段内容里；
 * - 每条记录记录**起始物理行号**，因此多行字段不会打乱后续行号；
 * - 全空白记录被跳过，但物理行号继续累加。
 *
 * 内存与时间上界由调用方保证（文件字节上限 + [maxRecords]）。
 */
internal object DelimitedScanner {
    data class Record(val startLine: Int, val fields: List<String>)

    fun scan(text: String, delimiter: Char, maxRecords: Int): List<Record> {
        val records = ArrayList<Record>()
        var fields = ArrayList<String>()
        val field = StringBuilder()
        var quoted = false
        var line = 1
        var startLine = 1
        var index = 0
        val length = text.length

        fun endField() {
            fields.add(field.toString())
            field.setLength(0)
        }

        fun endRecord() {
            endField()
            if (fields.any { it.isNotBlank() }) {
                if (records.size >= maxRecords) {
                    throw StatementParseException(
                        "文件记录数超过上限 $maxRecords 行，已停止解析；请拆分账单后再导入",
                    )
                }
                records.add(Record(startLine, fields))
            }
            fields = ArrayList()
        }

        while (index < length) {
            val ch = text[index]
            if (quoted) {
                when {
                    ch == '"' && index + 1 < length && text[index + 1] == '"' -> {
                        field.append('"')
                        index += 2
                    }
                    ch == '"' -> {
                        quoted = false
                        index++
                    }
                    ch == '\r' -> {
                        if (index + 1 < length && text[index + 1] == '\n') index++
                        field.append('\n')
                        line++
                        index++
                    }
                    ch == '\n' -> {
                        field.append('\n')
                        line++
                        index++
                    }
                    else -> {
                        field.append(ch)
                        index++
                    }
                }
                continue
            }
            when {
                ch == '"' -> {
                    quoted = true
                    index++
                }
                ch == delimiter -> {
                    endField()
                    index++
                }
                ch == '\r' || ch == '\n' -> {
                    if (ch == '\r' && index + 1 < length && text[index + 1] == '\n') index++
                    index++
                    endRecord()
                    line++
                    startLine = line
                }
                else -> {
                    field.append(ch)
                    index++
                }
            }
        }
        if (quoted) {
            // 未闭合引号：宁可明确失败，也不能把后续所有记录吞成一行再当成解析成功。
            throw StatementParseException(
                "第 $startLine 行开始的记录存在未闭合的引号（缺少成对的 \"），已停止解析；" +
                    "请检查文件是否完整或重新导出",
            )
        }
        if (fields.isNotEmpty() || field.isNotEmpty()) endRecord()
        return records
    }
}
