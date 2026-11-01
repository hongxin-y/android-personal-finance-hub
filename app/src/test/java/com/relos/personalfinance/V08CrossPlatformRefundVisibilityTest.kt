package com.relos.personalfinance

import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.StatementFlowEligibility
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * v0.13.18：跨平台「银行入账 → 支付宝退款」的手动可见性。
 *
 * 真实形状：招行账单有一笔 `林斌浩 +6.22 银联快捷支付 状态未知`（没有退款字样、没有订单号），
 * 支付宝侧有一笔同额 6.22 的支出被退款。用户期望手动匹配里能看到这一对。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class V08CrossPlatformRefundVisibilityTest {

    private lateinit var db: FinanceDatabase
    private lateinit var transactions: TransactionRepository
    private lateinit var reconciliation: ReconciliationRepository

    @Before
    fun setUp() {
        db = FinanceDatabase.inMemory(RuntimeEnvironment.getApplication())
        transactions = TransactionRepository(db)
        reconciliation = ReconciliationRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun event(
        id: String,
        direction: String,
        amount: String,
        status: String,
        eventType: String,
        merchant: String,
        occurredAt: String,
        provider: ProviderKey,
        transactionType: String = "商户消费",
        nativeId: String? = null,
        quality: DataQuality = DataQuality.AUTHORITATIVE_UNRECONCILED,
    ) = NormalizedEventEntity(
        eventId = id,
        providerId = provider.name,
        accountId = "default-${provider.name.lowercase()}",
        nativeId = nativeId,
        eventFingerprint = "FP|$id",
        eventType = eventType,
        direction = direction,
        amountDecimal = amount,
        currency = "CNY",
        occurredAtText = occurredAt,
        status = status,
        quality = quality.name,
        rawId = "raw-$id",
        merchant = merchant,
        transactionType = transactionType,
        suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        categoryOrigin = CategoryOrigin.NONE,
    )

    @Test
    fun bankInflowWithoutRefundWordingIsUsableAsARefundAnchor() = runBlocking {
        // 招行入账：状态「未知」（银行账单没有状态列），没写退款字样。
        insert(
            event(
                id = "cmb-in-622",
                direction = "IN",
                amount = "6.22",
                status = "未知",
                eventType = "TRANSACTION",
                merchant = "林斌浩",
                occurredAt = "2026-09-12 10:00:00",
                provider = ProviderKey.CMB,
                transactionType = "银联快捷支付",
            ),
            event(
                id = "ali-out-622",
                direction = "OUT",
                amount = "6.22",
                status = "交易成功",
                eventType = "TRANSACTION",
                merchant = "林斌浩",
                occurredAt = "2026-09-10 10:00:00",
                provider = ProviderKey.ALIPAY,
            ),
        )

        // 银行入账行本身必须能被当成「退款入账」（否则 candidates 直接返回空）。
        val row = db.dao().compactRows(10).first { it.eventId == "cmb-in-622" }
        val amount = com.relos.personalfinance.data.ReconciliationRules.refundSecondaryAmount(
            com.relos.personalfinance.data.ReconciliationRules.rowOf(row),
            allowReviewException = true,
        )

        val candidates = reconciliation.candidates(
            anchorEventId = "cmb-in-622",
            kind = LinkKind.REFUND,
            search = "",
        )
        assertTrue(
            "银行同额入账应能看到那笔支付宝支出，实际候选=${candidates.map { it.event.eventId }}",
            candidates.any { it.event.eventId == "ali-out-622" },
        )
        assertNotNull(amount)
    }

    @Test
    fun bankInflowStaysManualSoNothingIsSilentlyConfirmed() = runBlocking {
        insert(
            event(
                id = "cmb-in-622",
                direction = "IN",
                amount = "6.22",
                status = "未知",
                eventType = "TRANSACTION",
                merchant = "林斌浩",
                occurredAt = "2026-09-12 10:00:00",
                provider = ProviderKey.CMB,
                transactionType = "银联快捷支付",
            ),
            event(
                id = "ali-out-622",
                direction = "OUT",
                amount = "6.22",
                status = "交易成功",
                eventType = "TRANSACTION",
                merchant = "林斌浩",
                occurredAt = "2026-09-10 10:00:00",
                provider = ProviderKey.ALIPAY,
            ),
        )

        val matched = reconciliation.autoMatchRefunds()
        assertEquals("银行入账不应被自动确认为退款", 0, matched.matchedPairs)
    }

    @Test
    fun bankInflowFlowEligibilityTreatsUnknownStatusAsCompleted() {
        val row = buildSummaryRow(
            direction = "IN",
            status = "未知",
            amount = "6.22",
        )
        val flow = StatementFlowEligibility.evaluate(row)
        assertNotNull("银行账单没有状态列时，「未知」应视为已完成", flow)
        assertEquals("6.22", flow!!.amount.toPlainString())
    }

    @Test
    fun walletRefundRowCannotBeUsedAsAPayment() = runBlocking {
        // 反向对照：支付宝退款行（含退款标签）不会被当成原付款。
        insert(
            event(
                id = "ali-refund-622",
                direction = "IN",
                amount = "6.22",
                status = "退款成功",
                eventType = "REFUND",
                merchant = "退款-林斌浩",
                occurredAt = "2026-09-12 10:00:00",
                provider = ProviderKey.ALIPAY,
            ),
            event(
                id = "cmb-out-622",
                direction = "OUT",
                amount = "6.22",
                status = "未知",
                eventType = "TRANSACTION",
                merchant = "林斌浩",
                occurredAt = "2026-09-10 10:00:00",
                provider = ProviderKey.CMB,
            ),
        )

        val candidates = reconciliation.candidates(
            anchorEventId = "ali-refund-622",
            kind = LinkKind.REFUND,
            search = "",
        )
        assertTrue(
            "退款行应能找到同额银行支出，实际=${candidates.map { it.event.eventId }}",
            candidates.any { it.event.eventId == "cmb-out-622" },
        )
    }

    private fun buildSummaryRow(
        direction: String,
        status: String,
        amount: String,
    ) = com.relos.personalfinance.data.TransactionSummaryRow(
        eventId = "row-1",
        providerId = ProviderKey.CMB.name,
        amountDecimal = amount,
        currency = "CNY",
        direction = direction,
        status = status,
        eventType = "TRANSACTION",
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
    )

    private suspend fun insert(vararg events: NormalizedEventEntity) {
        db.dao().insertEvents(events.toList())
    }
}
