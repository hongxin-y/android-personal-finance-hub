package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.ReconciliationRules
import com.relos.personalfinance.data.RefundAutoRanking
import com.relos.personalfinance.data.RefundCandidateRank
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.TransactionSummary
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * v0.7 退款整理页「自动匹配全部」验收。
 *
 * 口径：
 * - 使用既有退款候选规则（同平台、同币种、同标准店名、退款不早于付款、365 天、
 *   原消费状态可信、剩余额度足够）；
 * - 只提交确定性候选；同额同店多候选按最近时间 + 付款 eventId；
 * - 金额不同、排序并列或同一原消费合计超额时保留未匹配/待核对；
 * - 自动匹配后整理页能刷新「已匹配」与「未匹配」。
 *
 * 全部为虚构合成数据。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V07RefundAutoMatchTest {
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

    @Test
    fun uniqueCandidateIsAutoMatchedAndReviewShowsMatched() = runBlocking {
        val payment = payment("pay-1", "100.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val refund = refund("refund-1", "100.00", "演示商店（虚构）", "2026-10-02 12:00:00")
        insert(payment, refund)

        val result = reconciliation.autoMatchRefunds()

        assertEquals(1, result.matchedPairs)
        assertEquals(0, result.ambiguousRefunds)
        assertEquals(0, result.unmatchedRefunds)
        assertEquals(1, db.dao().eventLinkCount())
        // 幂等：第二次没有可匹配的未占用退款。
        assertEquals(0, reconciliation.autoMatchRefunds().matchedPairs)

        val summary = summary()
        assertEquals("0.00", summary.currencies.single().expenseDecimal)
        assertEquals("0.00", summary.currencies.single().incomeDecimal)
        assertEquals(1, summary.excludedReconciledCount)
        val review = reconciliation.refundReview()
        assertEquals(1, review.matches.size)
        assertEquals(payment.eventId, review.matches.single().payment.eventId)
        assertEquals(refund.eventId, review.matches.single().refund.eventId)
        assertTrue(review.suggestions.isEmpty())
        assertTrue(review.unmatched.isEmpty())
        // 原始字段不改。
        val storedRefund = db.dao().eventById(refund.eventId)!!
        assertEquals("IN", storedRefund.direction)
        assertEquals("退款成功", storedRefund.status)
    }

    @Test
    fun equallyNearCandidatesAreKeptUnmatchedInsteadOfPickingByEventId() = runBlocking {
        // 两笔同店同额付款时间完全相同（08:00），距退款（12:00）都是 4 小时：
        // 最近时间并列 -> 不自动挑一笔，交给整理页待核对。
        val refund = refund("refund-1", "50.00", "演示商店（虚构）", "2026-10-10 12:00:00")
        val first = payment("pay-first", "50.00", "演示商店（虚构）", "2026-10-10 08:00:00")
        val second = payment("pay-second", "50.00", "演示商店（虚构）", "2026-10-10 08:00:00")
        val far = payment("pay-far", "50.00", "演示商店（虚构）", "2026-10-09 08:00:00")
        insert(refund, first, second, far)

        val result = reconciliation.autoMatchRefunds()

        assertEquals(0, result.matchedPairs)
        assertEquals(1, result.ambiguousRefunds)
        assertTrue(db.dao().allEventLinks().isEmpty())
        // 并列的退款仍在整理页「待核对候选」里，没有被写成任何关联。
        val review = reconciliation.refundReview()
        assertTrue(review.matches.isEmpty())
        assertTrue(review.unmatched.isEmpty())
        assertEquals(refund.eventId, review.suggestions.first().refund.eventId)
    }

    @Test
    fun nearestPaymentWinsWhenTimesDiffer() = runBlocking {
        val refund = refund("refund-1", "60.00", "演示商店（虚构）", "2026-10-10 12:00:00")
        val near = payment("pay-near", "60.00", "演示商店（虚构）", "2026-10-10 10:00:00")
        val far = payment("pay-far", "60.00", "演示商店（虚构）", "2026-10-09 08:00:00")
        insert(refund, near, far)

        assertEquals(1, reconciliation.autoMatchRefunds().matchedPairs)
        assertEquals("pay-near", db.dao().allEventLinks().single().primaryEventId)
    }

    @Test
    fun refundRankingOnlyAcceptsAUniqueNearestTime() {
        assertNull(RefundAutoRanking.choose(emptyList()))
        // 时间距离与 eventId 都相同：视为并列，不自动。
        assertNull(
            RefundAutoRanking.choose(
                listOf(
                    RefundCandidateRank(1_000L, "same"),
                    RefundCandidateRank(1_000L, "same"),
                ),
            ),
        )
        // v0.7 口径：时间距离相同就是并列，**不再**用 eventId 打破并列。
        assertNull(
            RefundAutoRanking.choose(
                listOf(
                    RefundCandidateRank(1_000L, "b"),
                    RefundCandidateRank(1_000L, "a"),
                ),
            ),
        )
        // 唯一最近时间才自动匹配。
        assertEquals(
            "near",
            RefundAutoRanking.choose(
                listOf(
                    RefundCandidateRank(2_000L, "a"),
                    RefundCandidateRank(1_000L, "near"),
                ),
            )?.paymentEventId,
        )
        // 单候选直接自动。
        assertEquals(
            "only",
            RefundAutoRanking.choose(listOf(RefundCandidateRank(9_000L, "only")))?.paymentEventId,
        )
    }

    @Test
    fun autoMatchProcessesMoreThanTheUiSuggestionAnchorLimit() = runBlocking {
        val events = ArrayList<NormalizedEventEntity>()
        for (index in 1..60) {
            events += payment(
                "pay-$index",
                "10.00",
                "演示商店 $index（虚构）",
                "2026-09-01 12:00:00",
            )
            events += refund(
                "refund-$index",
                "10.00",
                "演示商店 $index（虚构）",
                "2026-09-02 12:00:00",
            )
        }
        insert(*events.toTypedArray())

        val result = reconciliation.autoMatchRefunds()

        // UI 候选只分析最近 50 个锚点；「自动匹配全部」必须处理扫描范围内的全部 60 组。
        assertEquals(60, result.matchedPairs)
        assertEquals(60, db.dao().eventLinkCount())
    }

    @Test
    fun differentPaymentAmountsAreNotAutoMatched() = runBlocking {
        val refund = refund("refund-1", "80.00", "演示商店（虚构）", "2026-10-10 12:00:00")
        val exact = payment("pay-exact", "80.00", "演示商店（虚构）", "2026-10-09 12:00:00")
        val larger = payment("pay-larger", "100.00", "演示商店（虚构）", "2026-10-08 12:00:00")
        insert(refund, exact, larger)

        val result = reconciliation.autoMatchRefunds()

        // v0.9.4：存在同店同币种同金额候选时，优先忽略更大金额的部分退款候选。
        assertEquals(1, result.matchedPairs)
        assertEquals(0, result.ambiguousRefunds)
        assertEquals(1, db.dao().eventLinkCount())
        val review = reconciliation.refundReview()
        assertEquals(1, review.matches.size)
        assertTrue(review.unmatched.isEmpty())
        assertTrue(review.suggestions.none { it.refund.eventId == refund.eventId })
    }

    @Test
    fun capacityConflictLeavesAllCompetingRefundsPending() = runBlocking {
        val payment = payment("pay-1", "100.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val first = refund("refund-1", "80.00", "演示商店（虚构）", "2026-10-02 12:00:00")
        val second = refund("refund-2", "30.00", "演示商店（虚构）", "2026-10-03 12:00:00")
        insert(payment, first, second)

        val result = reconciliation.autoMatchRefunds()

        assertEquals(0, result.matchedPairs)
        assertEquals(2, result.ambiguousRefunds)
        assertEquals(0, db.dao().eventLinkCount())
        val review = reconciliation.refundReview()
        assertTrue(review.matches.isEmpty())
        assertEquals(2, review.suggestions.size)
    }

    @Test
    fun equalRefundsAreAssignedToDistinctEqualPaymentsWhenAvailable() = runBlocking {
        val firstPayment = payment("pay-5000-a", "5000.00", "蚂蚁财富基金（虚构）", "2026-07-14 23:40:55")
        val secondPayment = payment("pay-5000-b", "5000.00", "蚂蚁财富基金（虚构）", "2026-07-21 19:56:02")
        val firstRefund = refund("refund-5000-a", "5000.00", "蚂蚁财富基金（虚构）", "2026-07-28 14:12:01")
        val secondRefund = refund("refund-5000-b", "5000.00", "蚂蚁财富基金（虚构）", "2026-07-28 14:10:45")
        insert(firstPayment, secondPayment, firstRefund, secondRefund)

        val result = reconciliation.autoMatchRefunds()

        assertEquals(2, result.matchedPairs)
        assertEquals(2, db.dao().allEventLinks().size)
        assertEquals(setOf(firstPayment.eventId, secondPayment.eventId), db.dao().allEventLinks().map { it.primaryEventId }.toSet())
    }

    @Test
    fun closedAlipayPaymentWithRefundSuffixOrderIdIsAutoMatched() = runBlocking {
        // 支付宝真实导出格式：原支付是基础订单号，退款订单号为
        // 基础订单号_退款流水号；两边商户和金额相同，原支付状态为交易关闭。
        val payment = payment(
            "pay-closed",
            "222.28",
            "梓墨**店",
            "2026-10-26 11:55:14",
        ).copy(
            status = "交易关闭",
            nativeId = "2026102623001114281430561971",
        )
        val refund = refund(
            "refund-closed",
            "222.28",
            "梓墨**店",
            "2026-10-26 11:56:01",
        ).copy(
            nativeId = "2026102623001114281430561971_5127384243253088824",
        )
        insert(payment, refund)

        val result = reconciliation.autoMatchRefunds()

        assertEquals(1, result.matchedPairs)
        assertEquals(0, result.skippedConflicts)
        assertEquals(payment.eventId, db.dao().allEventLinks().single().primaryEventId)
        assertEquals(refund.eventId, db.dao().allEventLinks().single().secondaryEventId)
    }

    @Test
    fun maskedMerchantNameStillMatchesByOrderRoot() = runBlocking {
        // v0.13.5 真实案例（2026-04-26 ¥11.80）：支付宝导出里商户名被永久脱敏成 `zo**9`，
        // 商品名也不同（退款行带「退款-」前缀 + 长标题），同店名/同金额候选本来对不上；
        // 唯一稳定证据是订单根号。修复前这类退款会一直停在「待匹配」。
        val payment = payment(
            "pay-masked",
            "11.80",
            "zo**9",
            "2026-04-26 23:24:40",
        ).copy(
            status = "交易关闭",
            nativeId = "2026042623001114281447164202",
            product = "114184新品玫瑰珠帘点丝线水溶花刺绣花立体花洋装Lolita配饰辅料",
        )
        val refund = refund(
            "refund-masked",
            "11.80",
            "zo**9",
            "2026-04-26 23:27:08",
        ).copy(
            nativeId = "2026042623001114281447164202_5112584569294006805",
            product = "退款-114184新品玫瑰珠帘点丝线水溶花刺绣花立体花洋装Lolita配饰辅料",
        )
        insert(payment, refund)

        val result = reconciliation.autoMatchRefunds()

        assertEquals(1, result.matchedPairs)
        assertEquals(payment.eventId, db.dao().allEventLinks().single().primaryEventId)
        assertEquals(refund.eventId, db.dao().allEventLinks().single().secondaryEventId)
        // 匹配之后这两笔都不该再被「一键识别无效」当成没花钱的订单。
        val detection = transactions.autoDetectInvalidTransactions()
        assertEquals(0, detection.markedCount)
        assertEquals(0, transactions.countInvalidTransactions())
    }

    @Test
    fun refundWithDifferentOrderRootIsNotMatchedToClosedPayment() = runBlocking {
        // 订单根号是硬证据：根号不同、只有店名和金额相同，不能判定为同一笔。
        // 原来「同店名 + 同金额」会把它配上去，这里确认脱敏名相等但订单号不同时仍然不配。
        val payment = payment("pay-root-a", "11.80", "zo**9", "2026-04-26 23:24:40").copy(
            status = "交易关闭",
            nativeId = "2026042623001114281447164202",
        )
        val other = refund("refund-root-b", "11.80", "zo**9", "2026-04-26 23:27:08").copy(
            nativeId = "2026042623001114281499999999_5112584569294006805",
        )
        insert(payment, other)

        reconciliation.autoMatchRefunds()

        // 同店名同金额仍可按既有规则成为候选（保持原行为），但绝不能被判定为「订单号同一笔」。
        val rows = db.dao().compactRows(10)
        assertFalse(
            ReconciliationRules.isExactRefundOrderPair(
                rows.first { it.eventId == payment.eventId },
                rows.first { it.eventId == other.eventId },
            ),
        )
    }

    @Test
    fun excludingReconciledRefundsHidesPaymentAndRefundTogether() = runBlocking {
        val payment = payment("pay-pair", "80.00", "退款配对商店（虚构）", "2026-10-01 12:00:00")
        val refund = refund("refund-pair", "80.00", "退款配对商店（虚构）", "2026-10-02 12:00:00")
        insert(payment, refund)
        reconciliation.confirm(LinkKind.REFUND, payment.eventId, refund.eventId)

        assertEquals(2, transactions.observeTransactions(null, null, null, "", 50).first().size)
        assertEquals(
            0,
            transactions.observeTransactions(
                null, null, null, "", 50,
                excludeReconciledRefunds = true,
            ).first().size,
        )
        assertEquals(
            0,
            transactions.observeMatchingCount(
                null, null, null, "",
                excludeReconciledRefunds = true,
            ).first(),
        )
        assertEquals(
            0,
            transactions.observeSummary(
                null, null, null, "", false,
                excludeReconciledRefunds = true,
            ).first().matchingCount,
        )
    }

    @Test
    fun partialRefundsWithinRemainingAreAutoMatched() = runBlocking {
        val payment = payment("pay-1", "100.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val first = refund("refund-1", "20.00", "演示商店（虚构）", "2026-10-02 12:00:00")
        val second = refund("refund-2", "30.00", "演示商店（虚构）", "2026-10-03 12:00:00")
        insert(payment, first, second)

        val result = reconciliation.autoMatchRefunds()

        assertEquals(2, result.matchedPairs)
        assertEquals(2, db.dao().eventLinkCount())
        val summary = summary()
        assertEquals("50.00", summary.currencies.single().expenseDecimal)
        assertEquals("0.00", summary.currencies.single().incomeDecimal)
        val review = reconciliation.refundReview()
        assertEquals(2, review.matches.size)
        assertTrue(review.suggestions.isEmpty())
    }

    @Test
    fun refundWithoutCandidateIsShownSeparatelyAsUnmatched() = runBlocking {
        val payment = payment("pay-1", "100.00", "演示商店 A（虚构）", "2026-10-01 12:00:00")
        val refund = refund("refund-1", "100.00", "演示商店 B（虚构）", "2026-10-02 12:00:00")
        insert(payment, refund)

        val result = reconciliation.autoMatchRefunds()

        assertEquals(0, result.matchedPairs)
        assertEquals(1, result.unmatchedRefunds)
        val review = reconciliation.refundReview()
        assertTrue(review.matches.isEmpty())
        assertTrue(review.suggestions.isEmpty())
        assertEquals(1, review.unmatched.size)
        assertEquals(refund.eventId, review.unmatched.single().refund.eventId)
    }

    @Test
    fun prefixUnknownRefundIsAutoMatchedWithoutChangingOriginalFields() = runBlocking {
        val payment = payment("pay-1", "80.00", "演示前缀商店（虚构）", "2026-10-01 12:00:00")
        val refund = event(
            id = "refund-1",
            direction = "UNKNOWN",
            amount = "80.00",
            status = "交易成功",
            eventType = "TRANSACTION",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "退款-演示前缀商店（虚构）",
            occurredAt = "2026-10-02 12:00:00",
        )
        insert(payment, refund)

        val result = reconciliation.autoMatchRefunds()

        assertEquals(1, result.matchedPairs)
        val stored = db.dao().eventById(refund.eventId)!!
        assertEquals("UNKNOWN", stored.direction)
        assertEquals(DataQuality.NEEDS_REVIEW.name, stored.quality)
        assertEquals("退款-演示前缀商店（虚构）", stored.merchant)
        val review = reconciliation.refundReview()
        assertEquals(1, review.matches.size)
    }

    @Test
    fun existingPartialRefundIsRespectedWhenAutoMatchingAnother() = runBlocking {
        val payment = payment("pay-1", "100.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val first = refund("refund-1", "30.00", "演示商店（虚构）", "2026-10-02 12:00:00")
        val second = refund("refund-2", "80.00", "演示商店（虚构）", "2026-10-03 12:00:00")
        insert(payment, first, second)
        reconciliation.confirm(LinkKind.REFUND, payment.eventId, first.eventId)

        val result = reconciliation.autoMatchRefunds()

        // 剩余 70，80 的退款不能自动匹配；已有 30 的关系保留。
        assertEquals(0, result.matchedPairs)
        assertEquals(1, db.dao().eventLinkCount())
        val review = reconciliation.refundReview()
        assertEquals(1, review.matches.size)
        assertEquals(1, review.unmatched.size)
        assertEquals(second.eventId, review.unmatched.single().refund.eventId)
    }

    // ------------------------------------------------------------- helpers

    private fun payment(
        id: String,
        amount: String,
        merchant: String,
        occurredAt: String,
    ) = event(
        id = id,
        direction = "OUT",
        amount = amount,
        status = "交易成功",
        eventType = "TRANSACTION",
        merchant = merchant,
        occurredAt = occurredAt,
    )

    private fun refund(
        id: String,
        amount: String,
        merchant: String,
        occurredAt: String,
    ) = event(
        id = id,
        direction = "IN",
        amount = amount,
        status = "退款成功",
        eventType = "REFUND",
        merchant = merchant,
        occurredAt = occurredAt,
    )

    private fun event(
        id: String,
        direction: String,
        amount: String,
        status: String,
        eventType: String,
        merchant: String,
        occurredAt: String,
        currency: String = "CNY",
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

    private suspend fun summary(): TransactionSummary =
        transactions.observeSummary(null, null, null, "", false).first()
}
