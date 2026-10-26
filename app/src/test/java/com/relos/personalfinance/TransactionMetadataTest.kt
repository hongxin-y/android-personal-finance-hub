package com.relos.personalfinance

import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.importer.StatementParser
import com.relos.personalfinance.importer.TransactionClassifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.3 展示元数据解析 + 本地分类规则测试。
 *
 * 全部样本均为虚构账单；品牌名（Manner Coffee、LAWSON 等）只作为**关键词**示例，
 * 不代表任何真实交易、真实商户关系或真实账单格式已验证。
 */
class TransactionMetadataTest {
    @Test
    fun wechatCsvParsesMerchantProductPaymentAndType() {
        val csv = """
            交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
            2026-10-01 08:15:00,商户消费,Manner Coffee,拿铁,支出,¥22.00,零钱,支付成功,wx-1,mch-1,/
        """.trimIndent().toByteArray()

        val event = StatementParser.parse(ProviderKey.WECHAT, "wechat.csv", csv).events.single()

        assertEquals("Manner Coffee", event.merchant)
        assertEquals("拿铁", event.product)
        assertEquals("", event.note)
        assertEquals("零钱", event.paymentMethod)
        assertEquals("商户消费", event.transactionType)
        assertEquals("", event.sourceCategory)
        assertEquals(TransactionCategory.FOOD.name, event.suggestedCategory)
        assertEquals(CategoryOrigin.RULE, event.categoryOrigin)
        assertEquals(1, event.metadataVersion)
        // 元数据不影响身份与金额。
        assertEquals("22.00", event.amountDecimal)
        assertEquals("wx-1", event.nativeId)
        assertEquals("OUT", event.direction)
    }

    @Test
    fun wechatXlsxMerchantProductAreReadFromSharedStringCells() {
        val xlsx = zipOf(
            "xl/worksheets/sheet1.xml" to worksheet(
                row(1, "交易时间", "交易类型", "交易对方", "商品", "收/支", "金额(元)", "支付方式", "当前状态", "交易单号"),
                row(2, "2026-10-02 19:40:00", "商户消费", "罗森便利店", "咖啡", "支出", "13.50", "零钱", "支付成功", "wx-2"),
            ),
        )

        val event = StatementParser.parse(ProviderKey.WECHAT, "wechat.xlsx", xlsx).events.single()

        assertEquals("罗森便利店", event.merchant)
        assertEquals("咖啡", event.product)
        assertEquals("零钱", event.paymentMethod)
        assertEquals(2, event.sourceRowNumber)
        // 便利店门店身份优先于货架商品：买咖啡仍记为日用。
        assertEquals(TransactionCategory.GROCERIES.name, event.suggestedCategory)
        assertEquals(CategoryOrigin.RULE, event.categoryOrigin)
    }

    @Test
    fun alipayAliasesAndBillCategoryTakePrecedence() {
        val csv = """
            交易时间,交易分类,交易对方,商品说明,收/付款方式,金额,收/支,交易状态,交易订单号,备注
            2026-10-02 12:00:00,餐饮美食,示例面馆,牛肉面,余额宝,32.00,支出,交易成功,ali-1,
        """.trimIndent().toByteArray()

        val event = StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", csv).events.single()

        assertEquals("示例面馆", event.merchant)
        assertEquals("牛肉面", event.product)
        assertEquals("余额宝", event.paymentMethod)
        assertEquals("餐饮美食", event.sourceCategory)
        assertEquals(TransactionCategory.FOOD.name, event.suggestedCategory)
        // 账单显式分类优先于关键词规则。
        assertEquals(CategoryOrigin.BILL, event.categoryOrigin)
    }

    @Test
    fun bankColumnsMapToCounterpartySummaryAndNote() {
        val csv = """
            交易日期,摘要,对方户名,借方金额,贷方金额,用途,附言,流水号
            2026-10-03,消费,示例商行,50.00,,,测试附言,cmb-1
            2026-10-04,消费,示例便利店,18.00,,采购款,,cmb-2
        """.trimIndent().toByteArray()

        val events = StatementParser.parse(ProviderKey.CMB, "cmb.csv", csv).events

        assertEquals("示例商行", events[0].merchant)
        assertEquals("消费", events[0].transactionType)
        assertEquals("测试附言", events[0].note)
        assertEquals("采购款", events[1].note)
        assertEquals("", events[1].paymentMethod)
        assertEquals(TransactionCategory.GROCERIES.name, events[1].suggestedCategory)
    }

    @Test
    fun placeholderMetadataIsNormalizedToEmptyAndNotClassified() {
        val csv = """
            交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,备注
            2026-10-05 09:00:00,--,/,-,支出,9.90,无,支付成功,wx-3,无
        """.trimIndent().toByteArray()

        val event = StatementParser.parse(ProviderKey.WECHAT, "wechat.csv", csv).events.single()

        assertEquals("", event.merchant)
        assertEquals("", event.product)
        assertEquals("", event.note)
        assertEquals("", event.paymentMethod)
        assertEquals("", event.transactionType)
        assertEquals(TransactionCategory.UNCATEGORIZED.name, event.suggestedCategory)
        assertEquals(CategoryOrigin.NONE, event.categoryOrigin)
        // 占位符不影响金额解析。
        assertEquals("9.90", event.amountDecimal)
    }

    @Test
    fun orderIdInCounterpartyColumnIsNotUsedAsMerchant() {
        val csv = """
            交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号
            2026-10-06 09:00:00,商户消费,4200001234567890,,支出,5.00,零钱,支付成功,4200001234567890
        """.trimIndent().toByteArray()

        val event = StatementParser.parse(ProviderKey.WECHAT, "wechat.csv", csv).events.single()

        assertEquals("", event.merchant)
        assertEquals(TransactionCategory.UNCATEGORIZED.name, event.suggestedCategory)
    }

    @Test
    fun refundedPurchaseStaysExpenseAndIsNotTurnedIntoRefundIncome() {
        val csv = """
            交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号
            2026-10-07 12:00:00,商户消费,示例面馆,牛肉面,支出,28.00,零钱,已退款,wx-4
            2026-10-08 12:00:00,商户消费,示例面馆,牛肉面,收入,28.00,零钱,退款成功,wx-5
        """.trimIndent().toByteArray()

        val events = StatementParser.parse(ProviderKey.WECHAT, "wechat.csv", csv).events

        val refundedPurchase = events.first { it.nativeId == "wx-4" }
        assertEquals("REFUND", refundedPurchase.eventType)
        assertEquals("OUT", refundedPurchase.direction)
        // 支出方向即便带退款字样也不能变成退款/收入分类，仍按商户判为餐饮。
        assertEquals(TransactionCategory.FOOD.name, refundedPurchase.suggestedCategory)

        val actualRefund = events.first { it.nativeId == "wx-5" }
        assertEquals("IN", actualRefund.direction)
        assertEquals(TransactionCategory.REFUND.name, actualRefund.suggestedCategory)
        assertEquals(CategoryOrigin.RULE, actualRefund.categoryOrigin)
    }

    @Test
    fun transferFollowsExplicitTypeOnly() {
        val explicit = TransactionClassifier.classify(
            merchant = "示例收款人",
            transactionType = "转账",
            direction = "OUT",
        )
        assertEquals(TransactionCategory.TRANSFER.name, explicit.categoryId)

        // 只出现「转账」字样的备注/模糊词，不构成转账分类。
        val vague = TransactionClassifier.classify(
            merchant = "示例商户",
            note = "转账说明",
            transactionType = "商户消费",
            direction = "OUT",
        )
        assertEquals(TransactionCategory.UNCATEGORIZED.name, vague.categoryId)
        assertEquals(CategoryOrigin.NONE, vague.origin)
    }

    @Test
    fun strongKeywordsAreClassifiedConservatively() {
        fun classify(merchant: String = "", product: String = "", note: String = ""): String =
            TransactionClassifier.classify(merchant = merchant, product = product, note = note, direction = "OUT")
                .categoryId

        assertEquals(TransactionCategory.FOOD.name, classify(merchant = "Manner Coffee"))
        assertEquals(TransactionCategory.GROCERIES.name, classify(merchant = "LAWSON convenience store"))
        assertEquals(TransactionCategory.FOOD.name, classify(merchant = "示例奶茶店", product = "珍珠奶茶"))
        assertEquals(TransactionCategory.FOOD.name, classify(merchant = "示例面馆"))
        assertEquals(TransactionCategory.HEALTH.name, classify(merchant = "示例体检中心"))
        // 明确商户名（美年大健康）作为医疗关键词；不使用泛化的「健康」二字。
        assertEquals(TransactionCategory.HEALTH.name, classify(merchant = "美年大健康"))
        assertEquals(TransactionCategory.UNCATEGORIZED.name, classify(merchant = "示例健康生活馆"))
        assertEquals(TransactionCategory.TRANSPORT.name, classify(merchant = "示例地铁", note = "乘车码"))
        // 没有任何强关键词 -> 明确留空，不猜。
        assertEquals(TransactionCategory.UNCATEGORIZED.name, classify(merchant = "示例商户甲", note = "日常"))
    }

    @Test
    fun incomeKeywordsRequireIncomingDirection() {
        val incoming = TransactionClassifier.classify(merchant = "示例公司", note = "工资", direction = "IN")
        assertEquals(TransactionCategory.INCOME.name, incoming.categoryId)

        val outgoing = TransactionClassifier.classify(merchant = "示例公司", note = "工资", direction = "OUT")
        assertEquals(TransactionCategory.UNCATEGORIZED.name, outgoing.categoryId)
    }

    @Test
    fun categoryIdsAreStableAndUnknownIdsFallBack() {
        assertEquals(TransactionCategory.FOOD, TransactionCategory.fromId("FOOD"))
        assertEquals(TransactionCategory.UNCATEGORIZED, TransactionCategory.fromId("NOT_A_CATEGORY"))
        assertEquals(TransactionCategory.UNCATEGORIZED, TransactionCategory.fromId(""))
        assertEquals("餐饮", TransactionCategory.FOOD.label)
        assertEquals("待分类", TransactionCategory.fromId("nope").label)
        assertNotEquals(TransactionCategory.FOOD.name, TransactionCategory.FOOD.label)
        assertTrue(TransactionCategory.entries.map { it.name }.toSet().size == TransactionCategory.entries.size)
    }

    // ------------------------------------------------------------- xlsx 辅助

    private fun worksheet(vararg rows: String): String =
        """<?xml version="1.0"?><worksheet><sheetData>${rows.joinToString("")}</sheetData></worksheet>"""

    /** 生成一行 inlineStr 单元格；列号按 A、B、C… 递增。 */
    private fun row(rowNumber: Int, vararg values: String): String {
        val cells = values.mapIndexed { index, value ->
            val column = ('A' + index)
            """<c r="$column$rowNumber" t="inlineStr"><is><t>$value</t></is></c>"""
        }
        return """<row r="$rowNumber">${cells.joinToString("")}</row>"""
    }

    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(buffer).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(java.util.zip.ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return buffer.toByteArray()
    }
}
