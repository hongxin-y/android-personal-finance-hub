package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * 回归样例与数据层的对齐验收。
 *
 * 样例是**合成**账单（文件名与内容都标注「虚构」），不含任何真实账单。
 * 协调者的界面测试会在「整理」页真的点击确认前缀 UNKNOWN 退款，并核对个人/现金口径数字，
 * 因此这里先把同一份样例跑通数据层：导入 → 识别 → 候选 → 确认 → 统计。
 *
 * v0.13.18 起样例改为内联常量（原 `app/src/debug/assets/demo/` 已随演示模式一并删除）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V06DemoFixtureTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var transactions: TransactionRepository
    private lateinit var reconciliation: ReconciliationRepository
    private lateinit var sourceDirectory: File
    private lateinit var importer: ImportRepository
    private var now = 1_700_000_000_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        transactions = TransactionRepository(db)
        reconciliation = ReconciliationRepository(db)
        sourceDirectory = File(context.cacheDir, "v06-demo-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
    }

    @After
    fun tearDown() {
        db.close()
        sourceDirectory.deleteRecursively()
    }

    @Test
    fun prefixRefundAndCapitalDemoFixturesMatchDataLayer() = runBlocking {
        importText(ProviderKey.ALIPAY, PREFIX_REFUND_CSV)
        importText(ProviderKey.CMB, CAPITAL_CSV)

        val events = db.dao().eventsOnce(50)
        assertEquals(4, events.size)
        val payment = events.single { it.nativeId == "DEMO-PREFIX-P1" }
        val refund = events.single { it.nativeId == "DEMO-PREFIX-R1" }
        // 原始字段保持：退款行仍是 UNKNOWN + 待复核，没有为了配对改方向/质量。
        assertEquals("OUT", payment.direction)
        assertEquals("UNKNOWN", refund.direction)
        assertEquals(DataQuality.NEEDS_REVIEW.name, refund.quality)
        assertEquals("退款-演示前缀商店（虚构）", refund.merchant)

        // 个人口径：本金 10000/10000 不进日常收支；未确认退款不算收入。
        val personal = summary(SummaryMode.PERSONAL)
        assertReconciles(personal)
        assertEquals(4, personal.matchingCount)
        assertEquals(1, personal.includedCount)
        assertEquals(2, personal.excludedCapitalTransferCount)
        assertEquals(1, personal.excludedUncertainCount)
        assertEquals(0, personal.pendingRefundCount)
        val personalCny = personal.currencies.single()
        assertEquals("80.00", personalCny.expenseDecimal)
        assertEquals("0.00", personalCny.incomeDecimal)
        assertEquals("10000.00", personalCny.capitalInDecimal)
        assertEquals("10000.00", personalCny.capitalOutDecimal)

        // 现金口径：本金完整显示，退款未确认前仍按待复核（不计入）。
        val cash = summary(SummaryMode.CASH_FLOW)
        assertReconciles(cash)
        assertEquals(3, cash.includedCount)
        assertEquals("10000.00", cash.currencies.single().incomeDecimal)
        assertEquals("10080.00", cash.currencies.single().expenseDecimal)

        // 全局退款候选：按「退款-店名」+ 金额找到之前的付款。
        val suggestion = reconciliation.refundSuggestions().single()
        assertEquals(payment.eventId, suggestion.payment.eventId)
        assertEquals(refund.eventId, suggestion.refund.eventId)
        assertTrue(suggestion.reasons.any { it.contains("标准店名相同：演示前缀商店（虚构）") })

        // 界面会点击确认：确认后个人口径净支出 0，原始方向/质量不变。
        reconciliation.confirm(LinkKind.REFUND, payment.eventId, refund.eventId)
        val confirmed = summary(SummaryMode.PERSONAL)
        assertReconciles(confirmed)
        assertEquals(1, confirmed.includedCount)
        assertEquals(1, confirmed.excludedReconciledCount)
        assertEquals("0.00", confirmed.currencies.single().expenseDecimal)
        assertEquals("0.00", confirmed.currencies.single().incomeDecimal)
        assertEquals("UNKNOWN", db.dao().eventById(refund.eventId)!!.direction)
        assertEquals(DataQuality.NEEDS_REVIEW.name, db.dao().eventById(refund.eventId)!!.quality)

        // 确认后的现金口径：消费 OUT 80 + 退款 IN 80 都在（不是净 0）。
        val cashAfter = summary(SummaryMode.CASH_FLOW)
        assertEquals("10080.00", cashAfter.currencies.single().expenseDecimal)
        assertEquals("10080.00", cashAfter.currencies.single().incomeDecimal)
    }

    private suspend fun summary(mode: SummaryMode) =
        transactions.observeSummary(null, null, null, "", false, mode).first()

    private fun assertReconciles(summary: com.relos.personalfinance.data.TransactionSummary) {
        assertEquals(
            "计数恒等式：$summary",
            summary.matchingCount,
            summary.includedCount + summary.excludedSelfTransferCount +
                summary.excludedUncertainCount + summary.excludedReconciledCount +
                summary.excludedCapitalTransferCount + summary.pendingRefundCount,
        )
    }

    private suspend fun importText(provider: ProviderKey, csv: String) {
        val fileName = "${provider.name.lowercase()}-v06-${now}.csv"
        val bytes = csv.toByteArray(Charsets.UTF_8)
        val ready = importer.prepare(provider, StatementInput(fileName, bytes)) as PrepareOutcome.Ready
        val result = importer.confirm(ready.preview.attemptId)
        assertTrue("确认导入应成功：$result", result is ConfirmOutcome.Committed)
        now += 1_000
    }

    private companion object {
        const val PREFIX_REFUND_CSV = """支付宝虚构回归样例：退款前缀及不计收支，非真实账单
交易时间,交易分类,交易对方,商品说明,金额,收/支,交易状态,交易订单号,支付方式,备注
2026-10-01 12:00:00,购物,演示前缀商店（虚构）,虚构商品,80.00,支出,交易成功,DEMO-PREFIX-P1,余额,用于退款前缀回归
2026-10-02 12:00:00,其他,退款-演示前缀商店（虚构）,虚构商品退款,80.00,不计收支,交易成功,DEMO-PREFIX-R1,余额,原始收支不明，需确认退款关系"""

        const val CAPITAL_CSV = """招商银行虚构回归样例：本金资金移动，非真实账单
交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号
2026-10-01,朝朝宝转入,演示理财账户（虚构）,10000.00,,人民币,DEMO-CAPITAL-OUT
2026-10-02,朝朝宝转出,演示理财账户（虚构）,,10000.00,人民币,DEMO-CAPITAL-IN"""
    }
}
