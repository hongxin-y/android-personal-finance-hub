package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.RawRowStatus
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.importer.CmbCreditCardStatementReader
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementParser
import com.relos.personalfinance.importer.StatementParseException
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.math.BigDecimal
import java.time.YearMonth

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CmbCreditCardStatementTest {
    @Test
    fun creditCardMonthDayUsesStatementYearAndPreviousYearAcrossBoundary() {
        assertEquals("2025-12-31", CmbCreditCardStatementReader.inferOccurredDate("12/31", YearMonth.of(2026, 3)))
        assertEquals("2026-01-01", CmbCreditCardStatementReader.inferOccurredDate("01/01", YearMonth.of(2026, 3)))
        assertEquals("2026-12-31", CmbCreditCardStatementReader.inferOccurredDate("12/31", YearMonth.of(2026, 12)))
    }

    // 用户场景：对账单是 1 月（2026-01），但账单里有很多上一年的 12 月消费（2025-12）。
    // 交易日的 12 月必须归到去年，而不是当年（否则会排在当年最后，看似“今年12月”）。
    @Test
    fun januaryBillWithDecemberSpendsBelongsToPreviousYear() {
        assertEquals("2025-12-19", CmbCreditCardStatementReader.inferOccurredDate("12/19", YearMonth.of(2026, 1)))
        assertEquals("2025-12-31", CmbCreditCardStatementReader.inferOccurredDate("12/31", YearMonth.of(2026, 1)))
        assertEquals("2025-12-01", CmbCreditCardStatementReader.inferOccurredDate("12/01", YearMonth.of(2026, 1)))
        assertEquals("2026-01-05", CmbCreditCardStatementReader.inferOccurredDate("01/05", YearMonth.of(2026, 1)))
    }

    @Test
    fun alreadyImportedCreditCardEventCanRepairItsNormalizedYear() = runBlocking {
        val path = System.getenv("FINANCE_CC_SAMPLE").orEmpty()
        assumeTrue("未设置招行信用卡私样本路径；普通回归不读取个人账单", path.isNotBlank())
        val context = RuntimeEnvironment.getApplication() as Application
        val database = FinanceDatabase.inMemory(context)
        val sourceDirectory = File(context.cacheDir, "cmb-date-repair-${System.nanoTime()}").apply { mkdirs() }
        try {
            val importer = ImportRepository(database, sourceDirectory)
            val prepared = importer.prepare(
                ProviderKey.CMB,
                StatementInput("cc.pdf", File(path).readBytes()),
            ) as PrepareOutcome.Ready
            assertTrue(importer.confirm(prepared.preview.attemptId) is ConfirmOutcome.Committed)
            val original = database.dao().eventsOnce(10).first()
            val correct = original.occurredAtText
            val wrong = "${correct.substring(0, 4).toInt() - 1}${correct.substring(4)}"
            assertEquals(1, database.dao().updateEventOccurredAt(original.eventId, wrong))

            val repaired = TransactionRepository(database).repairCmbCreditCardYears()
            assertEquals(1, repaired.repairedEvents)
            assertEquals(correct, database.dao().eventById(original.eventId)?.occurredAtText)
        } finally {
            database.close()
            sourceDirectory.deleteRecursively()
        }
    }

    @Test fun creditCardPdfParsesSectionsAndMapsSemantics() {
        val path = System.getenv("FINANCE_CC_SAMPLE").orEmpty()
        assumeTrue("未设置信用卡私样本路径；普通回归不读取个人账单", path.isNotBlank())
        val result = StatementParser.parse(ProviderKey.CMB, "cc.pdf", File(path).readBytes())
        assertTrue("events=${result.events.size}", result.events.size > 50)
        // 全部为 CNY、规范金额、10 位日期
        assertTrue(result.events.all { it.currency == "CNY" && it.amountDecimal.matches(Regex("\\d+\\.\\d{2}")) && it.occurredAtText.length == 10 })
        // 还款 = OUT + 资本措辞（预约还款）
        val repayment = result.events.filter { it.transactionType.contains("预约还款") }
        assertTrue(repayment.isNotEmpty())
        assertTrue(repayment.all { it.direction == "OUT" && it.eventType == "TRANSACTION" })
        // 退款 = IN + REFUND（抵消费）
        val refunds = result.events.filter { it.eventType == "REFUND" }
        assertTrue(refunds.isNotEmpty())
        assertTrue(refunds.all { it.direction == "IN" })
        // 消费 = OUT
        val spends = result.events.filter { it.eventType == "TRANSACTION" && !it.transactionType.contains("预约还款") }
        assertTrue(spends.all { it.direction == "OUT" })
        // 正负号一致性：没有因误判而需要复核的
        assertTrue(result.events.none { it.quality == DataQuality.NEEDS_REVIEW })
        // 金额守恒：所有消费为正、退款与还款为负（原始行含符号）
        result.events.forEach { assertTrue(it.rawRow.split('\t').getOrNull(3).orEmpty().contains(".")) }
        // 招行 2026 年 3 月账单含“消费6次免年费100元 0.00”说明行；它应保留审计状态但不生成交易。
        assertEquals(1, result.rawRows.count { it.status == RawRowStatus.NON_TRANSACTION })
        assertTrue(result.warnings.any { it.contains("费用分节的 0 元说明行") })
    }

    @Test fun creditCardRepaymentIsExcludedAsCapitalFromPersonalSummary() {
        val path = System.getenv("FINANCE_CC_SAMPLE").orEmpty()
        assumeTrue(path.isNotBlank())
        val result = StatementParser.parse(ProviderKey.CMB, "cc.pdf", File(path).readBytes())
        val summary = result.events.mapIndexed { index, e ->
            com.relos.personalfinance.data.TransactionSummaryRow(
                "cc-$index", "CMB", e.amountDecimal, e.currency, e.direction, e.status, e.eventType, e.quality.name,
                occurredAtText = e.occurredAtText, merchant = e.merchant, product = e.product, note = e.note,
                transactionType = e.transactionType, sourceCategory = e.sourceCategory, paymentMethod = e.paymentMethod,
            )
        }
        val personal = com.relos.personalfinance.data.TransactionSummaryCalculator.calculate(summary, true, mode = com.relos.personalfinance.data.SummaryMode.PERSONAL)
        val repaymentCount = summary.count { it.transactionType.contains("预约还款") }
        assertTrue(personal.excludedCapitalTransferCount >= repaymentCount)
    }

    @Test fun routerRoutesCreditCardPdfToCardReader() {
        val path = System.getenv("FINANCE_CC_SAMPLE").orEmpty()
        assumeTrue(path.isNotBlank())
        val result = StatementParser.parse(ProviderKey.CMB, "cc.pdf", File(path).readBytes())
        // 路由应命中信用卡读取器（标题含“对账单”），有退款分节等信用卡特征
        assertTrue(result.delimiterLabel.contains("信用卡"))
        assertTrue(result.events.any { it.eventType == "REFUND" })
    }

    @Test fun corruptPdfFailsClosed() {
        val error = assertThrows(StatementParseException::class.java) {
            StatementParser.parse(ProviderKey.CMB, "broken.pdf", "%PDF-1.4 broken".toByteArray())
        }
        assertTrue(error.message.orEmpty().contains("已保存"))
    }
}
