package com.relos.personalfinance

import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.importer.StatementParser
import com.relos.personalfinance.importer.StatementParseException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.math.BigDecimal
import android.app.Application
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.TransactionSummaryRow
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.StatementInput
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.ConfirmOutcome
import kotlinx.coroutines.runBlocking
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CmbPdfStatementTest {
    @Test fun pdfUsesTheNormalPreviewConfirmAndIdempotentReimportPath() = runBlocking {
        val context: Application = RuntimeEnvironment.getApplication()
        val db = FinanceDatabase.inMemory(context)
        try {
            val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream("cmb_text_fixture.pdf")).use { it.readBytes() }
            val repository = ImportRepository(db, File(context.cacheDir, "fictional-pdf-import"))
            val input = StatementInput("fictional-cmb.pdf", bytes, "application/pdf")
            val preview = repository.prepare(ProviderKey.CMB, input) as PrepareOutcome.Ready
            assertEquals(6, preview.preview.parsedCount)
            assertEquals(0, db.dao().eventCount())
            assertTrue(repository.confirm(preview.preview.attemptId) is ConfirmOutcome.Committed)
            val firstIds = db.dao().eventsOnce(100).map { it.eventId }.toSet()
            assertEquals(6, firstIds.size)
            val again = repository.prepare(ProviderKey.CMB, input) as PrepareOutcome.Ready
            repository.confirm(again.preview.attemptId)
            assertEquals(firstIds, db.dao().eventsOnce(100).map { it.eventId }.toSet())
            assertEquals(6, db.dao().rawRecordCount())
        } finally { db.close() }
    }
    @Test fun fictionalMultiPagePdfPreservesSignsDecimalsWrapsAndRepeatedPayments() {
        val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream("cmb_text_fixture.pdf")).use { it.readBytes() }
        val result = StatementParser.parse(ProviderKey.CMB, "fictional.pdf", bytes)
        assertEquals(6, result.events.size)
        assertEquals(6, result.rawRows.size)
        assertEquals(listOf("IN", "OUT", "OUT", "IN", "OUT", "OUT"), result.events.map { it.direction })
        assertEquals(listOf("1000.00", "100.00", "80.00", "20.00", "0.01", "0.01"), result.events.map { it.amountDecimal })
        assertTrue(result.events.all { it.quality == DataQuality.AUTHORITATIVE_UNRECONCILED })
        assertTrue(result.events[2].merchant.contains("跨行的对手说明"))
        assertEquals("REFUND", result.events[3].eventType)
        assertTrue(result.events.all { it.nativeId == null && it.occurredAtText.length == 10 })
        assertTrue(result.events[3].rawRow.contains("page=2"))
        assertTrue(result.warnings.none { it.contains("余额不连续") })
    }

    @Test fun corruptPdfFailsClosedWithAnActionableError() {
        val error = assertThrows(StatementParseException::class.java) {
            StatementParser.parse(ProviderKey.CMB, "broken.pdf", "%PDF-1.4 broken".toByteArray())
        }
        assertTrue(error.message.orEmpty().contains("已保存"))
        assertTrue(error.message.orEmpty().contains("PDF"))
    }

    /** 手动指定本地私有样本才运行；不把真实账单打进源代码、测试资源或 APK。 */
    @Test fun privateThirtyPageSampleMatchesIndependentReferenceRowCountAndBalanceChain() {
        val samplePath = System.getenv("FINANCE_CMB_SAMPLE").orEmpty()
        assumeTrue("未设置私有样本路径；普通回归不读取个人账单", samplePath.isNotBlank())
        val result = StatementParser.parse(ProviderKey.CMB, "private-cmb.pdf", File(samplePath).readBytes())
        assertEquals(713, result.events.size)
        assertEquals(713, result.rawRows.size)
        assertTrue(result.events.all { it.amountDecimal.matches(Regex("\\d+\\.\\d{2}")) })
        assertTrue(result.events.none { it.quality == DataQuality.NEEDS_REVIEW })
        assertTrue(result.warnings.none { it.contains("余额不连续") })
        assertTrue(result.events.first().occurredAtText == "2026-04-24")
        assertTrue(result.events.last().occurredAtText == "2026-10-24")
        assertTrue(result.warnings.any { it.contains("30 页、713 笔") })
        val referencePath = System.getenv("FINANCE_CMB_REFERENCE").orEmpty()
        check(referencePath.isNotBlank()) { "真实样本验收需提供独立 Poppler 参考文件" }
        val reference = File(referencePath).readLines().filter { it.isNotBlank() }.map { it.split('\t') }
        assertEquals(reference.size, result.events.size)
        result.events.zip(reference).forEachIndexed { index, (event, row) ->
            assertEquals("date row ${index + 1}", row[0], event.occurredAtText)
            assertEquals("currency row ${index + 1}", row[1], event.currency)
            val signed = BigDecimal(row[2].replace(",", ""))
            assertEquals("direction row ${index + 1}", if (signed.signum() < 0) "OUT" else "IN", event.direction)
            assertEquals("amount row ${index + 1}", 0, signed.abs().compareTo(BigDecimal(event.amountDecimal)))
            assertEquals("balance row ${index + 1}", 0, BigDecimal(row[3].replace(",", "")).compareTo(BigDecimal(event.rawRow.split('\t')[4].replace(",", ""))))
            fun compact(value: String) = value.filterNot { it.isWhitespace() }
            assertEquals("summary row ${index + 1}", compact(row[4]), compact(event.product))
            assertEquals("counterparty row ${index + 1}", compact(row.getOrElse(5) { "" }), compact(event.merchant))
        }
        val summaryRows = result.events.mapIndexed { index, event ->
            TransactionSummaryRow("private-$index", "CMB", event.amountDecimal, event.currency, event.direction, event.status, event.eventType, event.quality.name,
                occurredAtText = event.occurredAtText, merchant = event.merchant, product = event.product, note = event.note, transactionType = event.transactionType,
                sourceCategory = event.sourceCategory, paymentMethod = event.paymentMethod)
        }
        val personal = TransactionSummaryCalculator.calculate(summaryRows, true, mode = SummaryMode.PERSONAL)
        val cash = TransactionSummaryCalculator.calculate(summaryRows, true, mode = SummaryMode.CASH_FLOW)
        val explicitlyNamedCapital = summaryRows.count { it.transactionType.contains("朝朝宝") && (it.transactionType.contains("转入") || it.transactionType.contains("转出")) }
        assertTrue(explicitlyNamedCapital > 0)
        assertTrue(personal.excludedCapitalTransferCount >= explicitlyNamedCapital)
        assertEquals(0, cash.excludedCapitalTransferCount)
        val personalCny = personal.currencies.first { it.currency == "CNY" }
        val cashCny = cash.currencies.first { it.currency == "CNY" }
        val cnyReference = reference.filter { it[1] == "CNY" }
        val incoming = cnyReference.map { BigDecimal(it[2].replace(",", "")) }.filter { it.signum() > 0 }.fold(BigDecimal.ZERO, BigDecimal::add)
        val outgoing = cnyReference.map { BigDecimal(it[2].replace(",", "")) }.filter { it.signum() < 0 }.fold(BigDecimal.ZERO, BigDecimal::add).abs()
        val firstCny = cnyReference.first()
        val opening = BigDecimal(firstCny[3].replace(",", "")).subtract(BigDecimal(firstCny[2].replace(",", "")))
        val closing = BigDecimal(cnyReference.last()[3].replace(",", ""))
        assertEquals(0, incoming.compareTo(BigDecimal(cashCny.incomeDecimal)))
        assertEquals(0, outgoing.compareTo(BigDecimal(cashCny.expenseDecimal)))
        assertEquals(0, incoming.subtract(outgoing).compareTo(closing.subtract(opening)))
        assertEquals("这个样本人民币期初期末相同，因此资金流入流出确实相等，不应强行改成不同", 0, incoming.compareTo(outgoing))
        assertTrue(BigDecimal(personalCny.incomeDecimal) < BigDecimal(cashCny.incomeDecimal))
        assertTrue(BigDecimal(personalCny.expenseDecimal) < BigDecimal(cashCny.expenseDecimal))
        val salary = summaryRows.first { it.transactionType.contains("代发工资") }
        val salaryOnly = TransactionSummaryCalculator.calculate(listOf(salary), true, mode = SummaryMode.PERSONAL)
        assertEquals(1, salaryOnly.includedCount)
        assertEquals(0, salaryOnly.excludedCapitalTransferCount)
    }
}
