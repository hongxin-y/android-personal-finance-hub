package com.relos.personalfinance.importer

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper

/**
 * 招行 PDF 路由：按首页标题区分“信用卡对账单”与“银行交易流水”，分别交给对应读取器。
 *
 * 两个读取器各自重新打开 PDF（解析路径不频繁、文件小，可接受）。
 */
internal object CmbPdfRouter {
    fun read(bytes: ByteArray): ParseResult {
        if (bytes.size < 32 || !bytes.take(8).toByteArray().toString(Charsets.US_ASCII).startsWith("%PDF-"))
            throw StatementParseException("原始 PDF 已保存；PDF 文件不完整或损坏")
        val title = firstPageText(bytes)
        return if (title.contains("信用卡对账单") || title.contains("对账单")) {
            CmbCreditCardStatementReader.read(bytes)
        } else if (title.contains("交易流水")) {
            CmbPdfStatementReader.read(bytes)
        } else {
            throw StatementParseException(
                "原始 PDF 已保存；未识别到招行“交易流水”或“信用卡对账单”标题，扫描图片或不同版式暂不支持",
            )
        }
    }

    private fun firstPageText(bytes: ByteArray): String {
        try {
            PDDocument.load(bytes).use { document ->
                val stripper = PDFTextStripper()
                stripper.startPage = 1
                stripper.endPage = 1
                return stripper.getText(document).replace(" ", "")
            }
        } catch (error: StatementParseException) { throw error }
        catch (error: Exception) {
            throw StatementParseException("原始 PDF 已保存；PDF 无法读取或缺少可提取文字（加密、损坏或扫描图片暂不支持）")
        }
    }
}
