package com.relos.personalfinance.importer

import com.relos.personalfinance.data.ProviderKey
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper

/**
 * 招行 PDF 路由：按首页标题区分“信用卡对账单”与“银行交易流水”，分别交给对应读取器。
 *
 * 两个读取器各自重新打开 PDF（解析路径不频繁、文件小，可接受）。
 *
 * v0.13.26：版式由**文件内容**决定，[declaredProvider] 只是界面上的选择，仅用于
 * 在认不出招行版式时给出一句说得通的错误提示。以前它在调用方就当成硬门禁，
 * 导致「界面选了支付宝 → 招行信用卡账单被判不支持」。
 */
internal object CmbPdfRouter {
    fun read(bytes: ByteArray, declaredProvider: ProviderKey = ProviderKey.CMB): ParseResult {
        if (bytes.size < 32 || !bytes.take(8).toByteArray().toString(Charsets.US_ASCII).startsWith("%PDF-"))
            throw StatementParseException("原始 PDF 已保存；PDF 文件不完整或损坏")
        val title = firstPageText(bytes)
        return when {
            title.contains("信用卡对账单") || title.contains("对账单") ->
                CmbCreditCardStatementReader.read(bytes)
            title.contains("交易流水") ->
                CmbPdfStatementReader.read(bytes)
            // 认不出招行版式：说明当前看到的到底是什么，而不是笼统地说「不支持 PDF」。
            else -> throw StatementParseException(
                buildString {
                    append("原始文件已保存；这个 PDF 里没有找到招商银行的「交易流水」或「信用卡对账单」标题")
                    if (declaredProvider != ProviderKey.CMB) {
                        append("（当前选择的来源是「${declaredProvider.label}」，如果要导招行 PDF，可以先把来源切到「招商银行」）")
                    }
                    append("。扫描图片或不同版式的 PDF 暂不支持，请在官方渠道导出 CSV/XLSX 后重试")
                },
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
            throw StatementParseException("原始文件已保存；PDF 无法读取或缺少可提取文字（加密、损坏或扫描图片暂不支持）")
        }
    }
}
