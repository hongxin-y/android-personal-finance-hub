package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.TransactionSummary
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 「排除已匹配退款对」的语义修正：只有**全额退款**（累计退款 ≥ 原付款）的整对
 * （原消费 + 退款）才从列表/统计中隐藏；**部分退款**对保留，原消费按净支出计入。
 *
 * `isFullRefund` 在确认退款关联时用 BigDecimal 精确判定额度是否覆盖原付款。
 * 全部为虚构合成数据。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RefundHoldbackFilterTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var transactions: TransactionRepository
    private lateinit var reconciliation: ReconciliationRepository

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        transactions = TransactionRepository(db)
        reconciliation = ReconciliationRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ------------------------------------------------------------- 全额：整对隐藏

    @Test
    fun fullRefundPairIsHiddenWhenExcludedAndFlagsIsFullRefund() = runBlocking {
        val payment = payment("pay-full", "80.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val refund = refund("refund-full", "80.00", "演示商店（虚构）", "2026-10-02 12:00:00")
        insert(payment, refund)
        val linkId = reconciliation.confirm(LinkKind.REFUND, payment.eventId, refund.eventId)

        // 关联命中全额：isFullRefund 置 1。
        assertTrue(db.dao().eventLink(linkId)!!.isFullRefund)

        // 不勾选：两者都在（原消费净支出 0.00，仍计入 includedCount）。
        assertEquals(2, transactions.observeTransactions(null, null, null, "", 50).first().size)
        assertEquals("0.00", summary().currencies.single().expenseDecimal)

        // 勾选排除：整对隐藏（列表、计数、汇总一致为 0）。
        assertEquals(0, transactions.observeTransactions(null, null, null, "", 50, excludeReconciledRefunds = true).first().size)
        assertEquals(0, transactions.observeMatchingCount(null, null, null, "", excludeReconciledRefunds = true).first())
        assertEquals(0, transactions.observeSummary(null, null, null, "", false, excludeReconciledRefunds = true).first().matchingCount)
    }

    // ------------------------------------------------------------- 部分：保留整对

    @Test
    fun partialRefundPairStaysVisibleWhenExcludedWithNetExpense() = runBlocking {
        val payment = payment("pay-part", "100.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val refund = refund("refund-part", "30.00", "演示商店（虚构）", "2026-10-02 12:00:00")
        insert(payment, refund)
        val linkId = reconciliation.confirm(LinkKind.REFUND, payment.eventId, refund.eventId)

        // 部分退款：isFullRefund 保持 false。
        assertFalse(db.dao().eventLink(linkId)!!.isFullRefund)

        // 勾选排除：原消费 + 退款都在列表；原消费净支出 70.00，退款不计收入。
        val rows = transactions.observeTransactions(null, null, null, "", 50, excludeReconciledRefunds = true).first()
        assertEquals(2, rows.size)
        val summary = transactions.observeSummary(null, null, null, "", false, excludeReconciledRefunds = true).first()
        assertEquals("70.00", summary.currencies.single().expenseDecimal)
        assertEquals("0.00", summary.currencies.single().incomeDecimal)
        assertEquals(2, summary.matchingCount)
    }

    // ------------------------------------------------------------- 多次部分退款累加至全额

    @Test
    fun multiplePartialRefundsReachingFullAreHiddenTogether() = runBlocking {
        val payment = payment("pay-multi", "100.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val first = refund("refund-m1", "60.00", "演示商店（虚构）", "2026-10-02 12:00:00")
        val second = refund("refund-m2", "40.00", "演示商店（虚构）", "2026-10-03 12:00:00")
        insert(payment, first, second)
        val firstLink = reconciliation.confirm(LinkKind.REFUND, payment.eventId, first.eventId)
        assertFalse(db.dao().eventLink(firstLink)!!.isFullRefund)
        val secondLink = reconciliation.confirm(LinkKind.REFUND, payment.eventId, second.eventId)

        // 累计 60+40=100 = 原额：第二笔触发全额标记（该笔是累计“盖满”的一笔）。
        assertTrue(db.dao().eventLink(secondLink)!!.isFullRefund)

        // 勾选排除：整对（原消费 + 两笔退款）都隐藏。
        assertEquals(0, transactions.observeTransactions(null, null, null, "", 50, excludeReconciledRefunds = true).first().size)
    }

    @Test
    fun multiplePartialRefundsBelowFullStayVisible() = runBlocking {
        val payment = payment("pay-part2", "100.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val first = refund("refund-p1", "20.00", "演示商店（虚构）", "2026-10-02 12:00:00")
        val second = refund("refund-p2", "30.00", "演示商店（虚构）", "2026-10-03 12:00:00")
        insert(payment, first, second)
        val firstLink = reconciliation.confirm(LinkKind.REFUND, payment.eventId, first.eventId)
        val secondLink = reconciliation.confirm(LinkKind.REFUND, payment.eventId, second.eventId)

        // 累计 50 < 100：都不是全额标记。
        assertFalse(db.dao().eventLink(firstLink)!!.isFullRefund)
        assertFalse(db.dao().eventLink(secondLink)!!.isFullRefund)

        // 勾选排除：原消费 + 两笔退款都在，净支出 50.00。
        assertEquals(3, transactions.observeTransactions(null, null, null, "", 50, excludeReconciledRefunds = true).first().size)
        val summary = transactions.observeSummary(null, null, null, "", false, excludeReconciledRefunds = true).first()
        assertEquals("50.00", summary.currencies.single().expenseDecimal)
        assertEquals(3, summary.matchingCount)
    }

    // ------------------------------------------------------------- 工具

    private fun payment(id: String, amount: String, merchant: String, occurredAt: String) = event(
        id = id, direction = "OUT", amount = amount, status = "交易成功",
        eventType = "TRANSACTION", merchant = merchant, occurredAt = occurredAt,
    )

    private fun refund(id: String, amount: String, merchant: String, occurredAt: String) = event(
        id = id, direction = "IN", amount = amount, status = "退款成功",
        eventType = "REFUND", merchant = merchant, occurredAt = occurredAt,
    )

    private fun event(
        id: String, direction: String, amount: String, status: String, eventType: String,
        merchant: String, occurredAt: String, currency: String = "CNY",
        quality: DataQuality = DataQuality.AUTHORITATIVE_UNRECONCILED,
        provider: ProviderKey = ProviderKey.ALIPAY,
    ) = NormalizedEventEntity(
        eventId = id,
        providerId = provider.name,
        accountId = "default-${provider.name.lowercase()}",
        nativeId = null,
        eventFingerprint = "FP|$id",
        eventType = eventType,
        direction = direction,
        amountDecimal = amount,
        currency = currency,
        occurredAtText = occurredAt,
        status = status,
        quality = quality.name,
        rawId = "raw-$id",
        merchant = merchant,
        transactionType = if (eventType == "REFUND") "退款" else "商户消费",
        suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        categoryOrigin = CategoryOrigin.NONE,
    )

    private fun insert(vararg events: NormalizedEventEntity) = runBlocking {
        db.dao().insertEvents(events.toList())
    }

    private suspend fun summary(excludeReconciledRefunds: Boolean = false): TransactionSummary =
        transactions.observeSummary(null, null, null, "", false, excludeReconciledRefunds = excludeReconciledRefunds).first()
}
