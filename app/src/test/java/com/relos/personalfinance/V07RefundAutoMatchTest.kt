package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventLinkEntity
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
import com.relos.personalfinance.importer.StatementParser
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
    fun alipayCtripClosedOrderWithNonNumericRefundFlowIsAutoMatched() = runBlocking {
        // 真实账单 2026-01-07 ¥996.00（交易关闭）→ 2026-01-21 ¥996.00（退款成功）。
        // 退款订单号第二段是 `20260121ALRP001847461805`：**纯字母+数字的携程流水号**，
        // 不是支付宝的纯数字退款流水号，而且退款比原单晚了 14 天。
        // 这条用例锁住「订单根号 + 金额 + 时间窗」这三项证据，不依赖店名（携程名字没脱敏）。
        val payment = payment(
            "pay-ctrip-996",
            "996.00",
            "上海携程国际旅行社有限公司",
            "2026-01-07 23:16:20",
        ).copy(
            status = "交易关闭",
            nativeId = "2026010722001414281415680028",
            product = "沙特阿拉伯过境签证3个月单次广州送签常规办理适用于需要在沙特过境的申请人沙特中转过境签有效期96小时",
        )
        val refund = refund(
            "refund-ctrip-996",
            "996.00",
            "上海携程国际旅行社有限公司",
            "2026-01-21 17:54:27",
        ).copy(
            nativeId = "2026010722001414281415680028_20260121ALRP001847461805",
            product = "退款-沙特阿拉伯过境签证3个月单次广州送签常规办理适用于需要在沙特过境的申请人沙特中转过境签有效期96小时",
        )
        insert(payment, refund)

        val result = reconciliation.autoMatchRefunds()

        assertEquals(1, result.matchedPairs)
        val link = db.dao().allEventLinks().single()
        assertEquals(payment.eventId, link.primaryEventId)
        assertEquals(refund.eventId, link.secondaryEventId)
        // 命中的是订单号强证据，不是「同店名 + 同金额」的弱匹配。
        assertTrue(
            ReconciliationRules.isExactRefundOrderPair(
                db.dao().compactRows(10).first { it.eventId == payment.eventId },
                db.dao().compactRows(10).first { it.eventId == refund.eventId },
            ),
        )
    }

    @Test
    fun closedOrderWithLostOrderNumberStillPairsByStoreAndAmount() = runBlocking {
        // 用户那笔 996 卡住的两种历史脏数据：
        // 1) 旧版本把「交易关闭」写成 NEEDS_REVIEW（判定为不可信原单）；
        // 2) 订单号没落库（nativeId = null），订单根号比对完全失效。
        // v0.13.9 起：关闭单允许走「同标准店名 + 全额相等 + 退款已完成」兜底，
        // 且手动匹配界面双向都能列出对方。
        val payment = payment("pay-closed", "996.00", "演示携程（虚构）", "2026-01-07 23:16:20")
            .copy(status = "交易关闭", quality = DataQuality.NEEDS_REVIEW.name, nativeId = null)
        val refund = refund("refund-full", "996.00", "演示携程（虚构）", "2026-01-21 17:54:27")
            .copy(nativeId = null)
        insert(payment, refund)

        // 手动匹配：点开原单能列出这笔退款，点开退款也能列出原单。
        assertEquals(
            listOf(refund.eventId),
            reconciliation.candidates(payment.eventId, LinkKind.REFUND).map { it.event.eventId },
        )
        assertEquals(
            listOf(payment.eventId),
            reconciliation.candidates(refund.eventId, LinkKind.REFUND).map { it.event.eventId },
        )

        // 自动匹配：唯一候选直接确认。
        assertEquals(1, reconciliation.autoMatchRefunds().matchedPairs)
    }

    @Test
    fun closedOrderIsNotPairedWithADifferentAmountByTheStoreFallback() = runBlocking {
        // 兜底只认「全额相等」：关闭单 ¥996 不能被 ¥500 的退款吃掉，
        // 否则部分退款场景会把净支出算错。
        val payment = payment("pay-closed-partial", "996.00", "演示携程（虚构）", "2026-01-07 23:16:20")
            .copy(status = "交易关闭", quality = DataQuality.NEEDS_REVIEW.name, nativeId = null)
        val refund = refund("refund-partial", "500.00", "演示携程（虚构）", "2026-01-21 17:54:27")
            .copy(nativeId = null)
        insert(payment, refund)

        assertTrue(reconciliation.candidates(payment.eventId, LinkKind.REFUND).isEmpty())
        assertEquals(0, reconciliation.autoMatchRefunds().matchedPairs)
    }

    @Test
    fun closedOrderStoreFallbackRequiresTheSameMerchant() = runBlocking {
        // 同额但不同店：关闭单不能靠「同金额」硬配。
        val payment = payment("pay-closed-other", "996.00", "演示携程（虚构）", "2026-01-07 23:16:20")
            .copy(status = "交易关闭", nativeId = null)
        val refund = refund("refund-other-store", "996.00", "演示电商（虚构）", "2026-01-21 17:54:27")
            .copy(nativeId = null)
        insert(payment, refund)

        assertTrue(reconciliation.candidates(payment.eventId, LinkKind.REFUND).isEmpty())
        assertEquals(0, reconciliation.autoMatchRefunds().matchedPairs)
    }

    @Test
    fun unaccountedClosedOrderIsNeverTreatedAsARefundParent() = runBlocking {
        // 「真正的交易关闭」：钱没动，支付宝记「不计收支」→ 方向 UNKNOWN。
        // 真实账单里 4 笔无退款的关闭单全部是这个形态（抚州晴朗 15.00 ×2、美团金融 2596.52、
        // 当阳市悦尔银百货店 0.70），和「付过款又被全额退回」的 33 笔（状态关闭 + 支出）
        // 完全不交叉 —— 所以方向就是区分依据。
        val cancelled = event(
            id = "closed-unaccounted",
            direction = "UNKNOWN",
            amount = "15.00",
            status = "交易关闭",
            eventType = "TRANSACTION",
            merchant = "演示商户（虚构）",
            occurredAt = "2026-05-27 20:47:43",
        )
        // 同店、同额、状态「退款成功」：看起来完美匹配，但它属于另一笔已付款的订单。
        val refund = refund("refund-same-store", "15.00", "演示商户（虚构）", "2026-05-28 10:00:00")
        insert(cancelled, refund)

        assertEquals(0, reconciliation.autoMatchRefunds().matchedPairs)
        assertTrue(reconciliation.candidates(refund.eventId, LinkKind.REFUND).isEmpty())
        // 关键：它不会被「配上一笔退款」变成净支出 0 的已抵扣原消费。
        // 方向 UNKNOWN 的关闭单本来就不计入收支（走「方向未注明」口径），
        // 因此也不该被标无效 —— 两条路径都不会让它混进统计。
        assertEquals(0, transactions.autoDetectInvalidTransactions().markedCount)
        val summary = transactions.observeSummary(null, null, null, "", false).first()
        assertEquals("0.00", summary.currencies.single().expenseDecimal)
    }

    @Test
    fun closedPaymentWithADifferentOrderNumberIsNotStoreMatched() = runBlocking {
        // 同店同额、都是「交易关闭 + 支出」，但订单号是两个不同的根号 → 必须当作两笔。
        // 否则「订单号不同」先让强证据返回 null，再被店名兜底接住，等于强行配错。
        val payment = payment("pay-closed-a", "996.00", "演示商户（虚构）", "2026-01-07 23:16:20")
            .copy(status = "交易关闭", nativeId = "ORDER-A")
        val refund = refund("refund-order-b", "996.00", "演示商户（虚构）", "2026-01-21 17:54:27")
            .copy(nativeId = "ORDER-B_refund-1")
        insert(payment, refund)

        assertEquals(0, reconciliation.autoMatchRefunds().matchedPairs)
        assertTrue(reconciliation.candidates(payment.eventId, LinkKind.REFUND).isEmpty())
    }

    @Test
    fun matchThenCleanLeavesRefundedClosedOrderAloneAndInvalidatesTheBareOne() = runBlocking {
        // v0.13.12：「自动匹配退款并清理无效订单」是一个动作，顺序必须是**先配退款再清理**。
        // 先清理会把「已全额退款」的原单也标成无效，净额口径就重复扣减了。
        val refundedPayment = payment("pay-refunded", "996.00", "上海携程国际旅行社有限公司", "2026-01-07 23:16:20")
            .copy(status = "交易关闭", nativeId = "2026010722001414281415680028")
        val refund = refund("refund-996", "996.00", "上海携程国际旅行社有限公司", "2026-01-21 17:54:27")
            .copy(nativeId = "2026010722001414281415680028_20260121ALRP001847461805")
        // 另一笔真正的交易关闭：钱没动，没有任何退款。
        val bareCancelled = payment("pay-bare", "15.00", "演示商户（虚构）", "2026-05-27 20:47:43")
            .copy(status = "交易关闭", nativeId = "ORDER-BARE-1")
        insert(refundedPayment, refund, bareCancelled)

        val matched = reconciliation.autoMatchRefunds()
        val cleaned = transactions.autoDetectInvalidTransactions()

        assertEquals(1, matched.matchedPairs)
        // 只有「真的没退款」的那笔被清理；已匹配退款的关闭单保留在净额口径里。
        assertEquals(1, cleaned.markedCount)
        assertEquals(1, cleaned.linkedRefundCount)
        val invalidIds = db.dao().allEventValidity()
            .filter { it.decision == "INVALID" }
            .map { it.eventId }
            .toSet()
        assertEquals(setOf("pay-bare"), invalidIds)
    }

    @Test
    fun candidatesRankByHowManyAutoMatchRulesTheySatisfy() = runBlocking {
        // 手动核对列表的默认排序：满足自动匹配规则越多的排越前。
        val payment = payment("pay-rank", "300.00", "演示商户（虚构）", "2026-10-01 12:00:00")
            .copy(nativeId = "ORDER-RANK-1")
        // 全中：同平台、同币种、同店名、同额、退款不早于付款、在窗口内、已完成、同订单号。
        val best = refund("refund-best", "300.00", "演示商户（虚构）", "2026-10-02 12:00:00")
            .copy(nativeId = "ORDER-RANK-1_refund-1")
        // 只中平台/币种/金额/时间：店名不同、没有订单号。
        val weaker = refund("refund-weaker", "300.00", "别的商户（虚构）", "2026-10-03 12:00:00")
        insert(payment, best, weaker)

        val candidates = reconciliation.candidates(payment.eventId, LinkKind.REFUND)

        assertEquals(listOf("refund-best", "refund-weaker"), candidates.map { it.event.eventId })
        assertTrue(candidates.first().matchedRules > candidates.last().matchedRules)
        assertTrue(candidates.first().reasons.first().startsWith("符合 "))
        assertTrue(candidates.first().reasons.first().contains("同订单号"))
        assertFalse(candidates.last().reasons.first().contains("同订单号"))
    }

    @Test
    fun refundOrderRootIgnoresEverythingAfterTheFirstUnderscore() {
        // 退款流水号形态多样：纯数字 / refund-UUID / 平台单号 / 三段 `_advance`。
        assertEquals(
            "2026010722001414281415680028",
            ReconciliationRules.refundOrderRoot("2026010722001414281415680028_20260121ALRP001847461805"),
        )
        assertEquals(
            "2026080123001414281449948563",
            ReconciliationRules.refundOrderRoot("2026080123001414281449948563_refund-7a7c6661-4671-4328-ac4f-de7b955c0a54"),
        )
        assertEquals(
            "2026081523001114281415484246",
            ReconciliationRules.refundOrderRoot("2026081523001114281415484246_5127367178291170026_advance"),
        )
        assertEquals("2026010722001414281415680028", ReconciliationRules.refundOrderRoot("2026010722001414281415680028\t"))
        assertEquals("", ReconciliationRules.refundOrderRoot(null))
        assertEquals("", ReconciliationRules.refundOrderRoot("   "))
    }

    @Test
    fun alipayCtripRefundRowIsReachableInTheLedgerList() = runBlocking {
        // 用户报「压根没找到 996 这笔退款在明细内」：这条用例锁住「真实 CSV 行 → 解析 → 数据库 → 列表」，
        // 确认退款行在默认筛选下能被查到，且被自动匹配到 1.07 那笔「交易关闭」的原单。
        val csv = """
            支付宝交易明细
            交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商户订单号,备注,
            2026-01-21 17:54:27,退款,上海携程国际旅行社有限公司,xcg***@trip.com,退款-沙特阿拉伯过境签证,不计收支,996.00,招商银行信用卡(4995),退款成功,2026010722001414281415680028_20260121ALRP001847461805,20260107ALPP000634511603,,
            2026-01-07 23:16:20,酒店旅游,上海携程国际旅行社有限公司,xcg***@trip.com,沙特阿拉伯过境签证,支出,996.00,招商银行信用卡(4995),交易关闭,2026010722001414281415680028,20260107ALPP000634511603,,
        """.trimIndent().toByteArray()
        val parsed = StatementParser.parse(ProviderKey.ALIPAY, "alipay.csv", csv)
        assertEquals(2, parsed.events.size)
        // 解析层：退款行方向推成 IN（否则在「收入/支出」维度上等于不存在），原单保持 OUT + 交易关闭。
        assertEquals(setOf("IN", "OUT"), parsed.events.map { it.direction }.toSet())
        assertEquals(setOf("REFUND", "TRANSACTION"), parsed.events.map { it.eventType }.toSet())
        parsed.events.forEach { assertEquals(DataQuality.AUTHORITATIVE_UNRECONCILED, it.quality) }

        val entities = parsed.events.mapIndexed { index, parsedEvent ->
            event(
                id = "evt-$index",
                direction = parsedEvent.direction,
                amount = parsedEvent.amountDecimal,
                status = parsedEvent.status,
                eventType = parsedEvent.eventType,
                merchant = parsedEvent.merchant,
                occurredAt = parsedEvent.occurredAtText,
                quality = parsedEvent.quality,
            ).copy(nativeId = parsedEvent.nativeId)
        }
        insert(*entities.toTypedArray())

        // 1) 默认筛选下两行都在列表里（退款行不会消失）。
        val listed = transactions.observeTransactions(null, null, null, "", 200).first()
        assertEquals(2, listed.size)

        // 2) 自动匹配把退款挂到「交易关闭」的原单上。
        val result = reconciliation.autoMatchRefunds()
        assertEquals(1, result.matchedPairs)

        val projected = transactions.observeTransactions(null, null, null, "", 200).first()
        // 退款行：通过 refundParentEventId 指向原单（详情页据此显示「查看对应原付款与退款」）。
        val refundRow = projected.first { it.eventType == "REFUND" }
        assertEquals("evt-1", refundRow.refundParentEventId)
        // 原单：累计退款额 = 996.00，净支出 = 0.00（全额退款按净额抵扣）。
        val paymentRow = projected.first { it.eventType == "TRANSACTION" }
        assertEquals("996.00", paymentRow.refundTotalDecimal)
        assertEquals("0.00", paymentRow.netExpenseDecimal)
    }

    @Test
    fun auditReportsRefundsThatOnlyNeedARefundMatchRun() = runBlocking {
        // 「能对上原消费但没关联」= 只需要点一次自动匹配，不需要重导。
        val payment = payment("pay-audit-1", "996.00", "上海携程国际旅行社有限公司", "2026-01-07 23:16:20")
            .copy(nativeId = "2026010722001414281415680028")
        val refund = refund("refund-audit-1", "996.00", "上海携程国际旅行社有限公司", "2026-01-21 17:54:27")
            .copy(nativeId = "2026010722001414281415680028_20260121ALRP001847461805")
        insert(payment, refund)

        val before = reconciliation.auditRefundData()
        assertEquals(1, before.refundRowCount)
        assertEquals(0, before.linkedRefundCount)
        assertEquals(1, before.matchableButUnlinked)
        assertEquals(0, before.unknownDirectionCount)
        assertFalse(before.isHealthy)
        assertEquals("refund-audit-1", before.orphanRefundSamples.single().eventId)

        reconciliation.autoMatchRefunds()

        val after = reconciliation.auditRefundData()
        assertEquals(1, after.linkedRefundCount)
        assertEquals(0, after.matchableButUnlinked)
        assertTrue(after.isHealthy)
    }

    @Test
    fun auditFlagsRefundRowsWhoseDirectionWasWrittenAsUnknown() = runBlocking {
        // 旧版本把退款行写成 UNKNOWN 的形态：它在收入/支出里都不可见，靠匹配也救不回来。
        val payment = payment("pay-audit-2", "88.80", "演示商店（虚构）", "2026-01-05 10:00:00")
        val brokenRefund = refund("refund-audit-2", "88.80", "演示商店（虚构）", "2026-01-06 10:00:00")
            .copy(direction = "UNKNOWN", nativeId = "order-88-1")
        insert(payment, brokenRefund)

        val audit = reconciliation.auditRefundData()

        assertEquals(1, audit.refundRowCount)
        assertEquals(1, audit.unknownDirectionCount)
        assertFalse(audit.isHealthy)
        assertTrue(audit.summary().contains("方向未知"))
    }

    @Test
    fun auditIsEmptyWhenThereAreNoRefunds() = runBlocking {
        insert(payment("pay-audit-3", "10.00", "演示商店（虚构）", "2026-01-05 10:00:00"))

        val audit = reconciliation.auditRefundData()

        assertEquals(0, audit.refundRowCount)
        assertTrue(audit.isHealthy)
        assertEquals("账本里还没有退款记录。", audit.summary())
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

    // ------------------------------------------------- v0.13.8 账本概况 + 单笔诊断

    @Test
    fun ledgerOverviewReportsMonthlyCoverageAndFlagsMissingMonths() = runBlocking {
        insert(
            payment("pay-mar", "10.00", "演示商户（虚构）", "2026-03-02 10:00:00"),
            payment("pay-may", "20.00", "演示商户（虚构）", "2026-05-06 10:00:00"),
        )

        val overview = reconciliation.ledgerOverview()

        assertEquals(2, overview.totalRows)
        assertEquals(1, overview.byMonth["2026-03"])
        assertEquals(1, overview.byMonth["2026-05"])
        assertNull(overview.byMonth["2026-04"])
        // 缺月必须显式占位，否则「某个月压根没导进来」会被静默跳过。
        val lines = overview.monthLines()
        assertEquals(listOf("2026-03", "2026-04", "2026-05"), lines.map { it.take(7) })
        assertTrue(lines[1].contains("没有记录"))
        assertTrue(overview.summary().contains("共 2 笔"))
    }

    @Test
    fun ledgerOverviewSeparatesRefundRowsFromUnknownDirectionRows() = runBlocking {
        insert(
            payment("pay-1", "100.00", "演示商户（虚构）", "2026-10-01 10:00:00"),
            refund("refund-1", "100.00", "演示商户（虚构）", "2026-10-02 10:00:00"),
            // 旧版本把支付宝「不计收支」退款写成 UNKNOWN —— 概况里必须单独计数。
            refund("refund-broken", "50.00", "演示商户（虚构）", "2026-10-03 10:00:00")
                .copy(direction = "UNKNOWN"),
        )

        val overview = reconciliation.ledgerOverview()

        assertEquals(3, overview.totalRows)
        assertEquals(2, overview.refundRows)
        assertEquals(1, overview.unknownDirection)
        assertEquals(3, overview.byProvider["ALIPAY"])
    }

    @Test
    fun diagnoseFindsBothSidesOfThe996PairByAmountSubstring() = runBlocking {
        insert(
            payment("pay-ctrip", "996.00", "演示旅行社（虚构）", "2026-01-07 23:16:20"),
            refund("refund-ctrip", "996.00", "演示旅行社（虚构）", "2026-01-21 17:54:27"),
        )

        val rows = reconciliation.diagnoseRows("996")

        assertEquals(2, rows.size)
        val refundRow = rows.first { it.eventType == "REFUND" }
        assertTrue(refundRow.recognizedAsRefund)
        assertTrue(refundRow.refundAmountUsable)
        assertNull(refundRow.linkedParentEventId)
        // 未关联且没有任何订单号时，结论必须明确指出「只能靠店名和金额」。
        assertTrue(refundRow.verdict().contains("订单号"))
    }

    @Test
    fun duplicateAlipayAndBankCopiesOfTheSameClosedOrderDoNotDoubleCount() = runBlocking {
        // 用户的真实数据形状：同一笔 996 在支付宝账单和招行信用卡账单里各出现一次。
        // 支付宝侧：原单「交易关闭」+ 退款「退款成功」，带订单号；
        // 招行侧：商户写法是「支付宝-商户名」，没有订单号，状态列缺失写成「未知」。
        insert(
            event(
                id = "pay-ali",
                direction = "OUT",
                amount = "996.00",
                status = "交易关闭",
                eventType = "TRANSACTION",
                merchant = "演示旅行社（虚构）",
                occurredAt = "2026-01-07 23:16:20",
                nativeId = "R996",
            ),
            event(
                id = "ref-ali",
                direction = "IN",
                amount = "996.00",
                status = "退款成功",
                eventType = "REFUND",
                merchant = "演示旅行社（虚构）",
                occurredAt = "2026-01-21 17:54:27",
                nativeId = "R996_20260121ALRP001847461805",
            ),
            event(
                id = "pay-cmb",
                direction = "OUT",
                amount = "996.00",
                status = "未知",
                eventType = "TRANSACTION",
                merchant = "支付宝-演示旅行社（虚构）",
                occurredAt = "2026-01-07 00:00:00",
                provider = ProviderKey.CMB,
            ),
            event(
                id = "ref-cmb",
                direction = "IN",
                amount = "996.00",
                status = "未知",
                eventType = "TRANSACTION",
                merchant = "支付宝-演示旅行社（虚构）",
                occurredAt = "2026-01-21 00:00:00",
                provider = ProviderKey.CMB,
            ),
        )

        // 关闭单也必须能与银行侧扣款配成同一笔，否则银行那一行会单独算成一笔支出。
        assertEquals(2, reconciliation.autoMatchSameTransactions().matchedPairs)
        assertEquals(1, reconciliation.autoMatchRefunds().matchedPairs)

        val summary = transactions.observeSummary(null, null, null, "", false).first()
        // 四行都还在库里，但账本只认两行（钱包侧的关闭单 + 退款行）：银行侧两份是影子副本，
        // 不参与统计。若这里出现 996.00，就是重复计了一笔根本没花过的钱。
        assertEquals(2, summary.matchingCount)
        assertEquals(
            0,
            summary.currencies.sumOf { it.expenseDecimal.toBigDecimal() }.compareTo(java.math.BigDecimal.ZERO),
        )
    }

    @Test
    fun crossSourcePairingDoesNotBlockRefundMatching() = runBlocking {
        // 用户的假设：某笔已经被「跨平台同笔」配走的记录，是不是就再也不能配退款了？
        // 真实场景：支付宝 996（钱包侧，primary）+ 招行信用卡 996（银行侧，shadow）。
        insert(
            event(
                id = "pay-ctrip",
                direction = "OUT",
                amount = "996.00",
                status = "交易关闭",
                eventType = "TRANSACTION",
                merchant = "演示旅行社（虚构）",
                occurredAt = "2026-01-07 23:16:20",
                nativeId = "R996",
            ),
            event(
                id = "refund-ctrip",
                direction = "IN",
                amount = "996.00",
                status = "退款成功",
                eventType = "REFUND",
                merchant = "演示旅行社（虚构）",
                occurredAt = "2026-01-21 17:54:27",
                nativeId = "R996_20260121ALRP001847461805",
            ),
            event(
                id = "bank-ctrip",
                direction = "OUT",
                amount = "996.00",
                status = "交易成功",
                eventType = "TRANSACTION",
                merchant = "演示旅行社（虚构）",
                occurredAt = "2026-01-08 09:00:00",
                provider = ProviderKey.CMB,
                nativeId = "CMB-996",
            ),
        )
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "link-same-1",
                kind = "SAME_TRANSACTION",
                primaryEventId = "pay-ctrip",
                secondaryEventId = "bank-ctrip",
                createdAtEpochMs = 1L,
            ),
        )

        // 钱包侧原单仍是 primary，所以退款必须照常配上（影子行只是不参与，不该拖累主行）。
        assertEquals(1, reconciliation.autoMatchRefunds().matchedPairs)
        assertTrue(db.dao().allEventLinks().any { it.kind == "REFUND" && it.secondaryEventId == "refund-ctrip" })
    }

    @Test
    fun refundShadowRowIsReportedAsShadowInsteadOfSilentlySkipped() = runBlocking {
        insert(
            event(
                id = "pay-ctrip",
                direction = "OUT",
                amount = "996.00",
                status = "交易关闭",
                eventType = "TRANSACTION",
                merchant = "演示旅行社（虚构）",
                occurredAt = "2026-01-07 23:16:20",
                nativeId = "R996",
            ),
            event(
                id = "refund-ctrip",
                direction = "IN",
                amount = "996.00",
                status = "退款成功",
                eventType = "REFUND",
                merchant = "演示旅行社（虚构）",
                occurredAt = "2026-01-21 17:54:27",
                nativeId = "R996_20260121ALRP001847461805",
            ),
            event(
                id = "bank-refund",
                direction = "IN",
                amount = "996.00",
                status = "交易成功",
                eventType = "TRANSACTION",
                merchant = "演示旅行社（虚构）",
                occurredAt = "2026-01-22 09:00:00",
                provider = ProviderKey.CMB,
                nativeId = "CMB-R996",
            ),
        )
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "link-same-2",
                kind = "SAME_TRANSACTION",
                primaryEventId = "refund-ctrip",
                secondaryEventId = "bank-refund",
                createdAtEpochMs = 1L,
            ),
        )

        val refundRow = reconciliation.diagnoseRows("996").first { it.eventId == "refund-ctrip" }

        assertTrue(refundRow.sameRootVerdicts.isNotEmpty())
        assertTrue(refundRow.sameRootVerdicts.any { it.contains("pay-ctrip") })
    }

    @Test
    fun diagnoseReturnsNothingWhenTheRowIsNotInTheDatabase() = runBlocking {
        insert(payment("pay-1", "10.00", "演示商户（虚构）", "2026-10-01 10:00:00"))

        assertTrue(reconciliation.diagnoseRows("996").isEmpty())
    }

    @Test
    fun diagnoseListsOtherRowsSharingTheSameOrderRoot() = runBlocking {
        // 订单号根号相同 = 同一笔：原单 `R996`，退款流水 `R996_20260121ALRP...`。
        insert(
            event(
                id = "pay-ctrip",
                direction = "OUT",
                amount = "996.00",
                status = "交易关闭",
                eventType = "TRANSACTION",
                merchant = "演示旅行社（虚构）",
                occurredAt = "2026-01-07 23:16:20",
                nativeId = "R996",
            ),
            event(
                id = "refund-ctrip",
                direction = "IN",
                amount = "996.00",
                status = "退款成功",
                eventType = "REFUND",
                merchant = "演示旅行社（虚构）",
                occurredAt = "2026-01-21 17:54:27",
                nativeId = "R996_20260121ALRP001847461805",
            ),
        )

        val refundRow = reconciliation.diagnoseRows("996").first { it.eventType == "REFUND" }

        assertEquals("R996", refundRow.orderRoot)
        // 诊断必须直接指出「同订单号的那一行是谁」，否则用户只能看到「没匹配上」这种无信息量的结论。
        assertEquals(1, refundRow.sameRootRows.size)
        assertTrue(refundRow.sameRootRows.single().contains("pay-ctrip"))
    }

    @Test
    fun rebuildClearsStaleRefundLinksAndMatchesThemAgain() = runBlocking {
        insert(
            event(
                id = "pay-ctrip",
                direction = "OUT",
                amount = "996.00",
                status = "交易关闭",
                eventType = "TRANSACTION",
                merchant = "演示旅行社（虚构）",
                occurredAt = "2026-01-07 23:16:20",
                nativeId = "R996",
            ),
            event(
                id = "refund-ctrip",
                direction = "IN",
                amount = "996.00",
                status = "退款成功",
                eventType = "REFUND",
                merchant = "演示旅行社（虚构）",
                occurredAt = "2026-01-21 17:54:27",
                nativeId = "R996_20260121ALRP001847461805",
            ),
        )

        assertEquals(1, reconciliation.autoMatchRefunds().matchedPairs)
        // 已经关联过的退款不会再次进入候选，所以「重建」必须先真的清空旧关联。
        assertEquals(0, reconciliation.autoMatchRefunds().matchedPairs)

        val rebuilt = reconciliation.rebuildRefundLinks()

        assertEquals(1, rebuilt.removedLinks)
        assertEquals(1, rebuilt.matched.matchedPairs)
        assertEquals(1, db.dao().allEventLinks().count { it.kind == "REFUND" })
    }

    // ------------------------------------------------------------- helpers

    @Test
    fun onePaymentCanAbsorbSeveralPartialRefunds() = runBlocking {
        insert(
            payment("pay-1", "100.00", "演示商户（虚构）", "2026-03-01 10:00:00"),
            refund("ref-1", "30.00", "演示商户（虚构）", "2026-03-05 10:00:00"),
            refund("ref-2", "30.00", "演示商户（虚构）", "2026-03-10 10:00:00"),
        )

        val matched = reconciliation.autoMatchRefunds()
        assertEquals(2, matched.matchedPairs)

        val sum = summary()
        assertEquals("40.00", sum.currencies.single().expenseDecimal)
        assertEquals("0.00", sum.currencies.single().incomeDecimal)

        // 详情页要能看到「退了几笔、每笔多少、还能退多少」，而不是只有一个合计。
        val breakdown = checkNotNull(reconciliation.refundBreakdown("pay-1"))
        assertEquals(2, breakdown.parts.size)
        assertEquals(0, breakdown.totalRefunded.compareTo(java.math.BigDecimal("60.00")))
        assertEquals(0, breakdown.remaining.compareTo(java.math.BigDecimal("40.00")))
        assertFalse(breakdown.isFullyRefunded)
    }

    @Test
    fun manualMatchingKeepsOfferingFurtherPartialRefundsAfterTheFirstOne() = runBlocking {
        insert(
            payment("pay-1", "100.00", "演示商户（虚构）", "2026-03-01 10:00:00"),
            refund("ref-1", "30.00", "演示商户（虚构）", "2026-03-05 10:00:00"),
            refund("ref-2", "30.00", "演示商户（虚构）", "2026-03-10 10:00:00"),
            refund("ref-3", "50.00", "演示商户（虚构）", "2026-03-12 10:00:00"),
            refund("ref-too-big", "80.00", "演示商户（虚构）", "2026-03-15 10:00:00"),
        )

        reconciliation.confirm(LinkKind.REFUND, "pay-1", "ref-1")

        // 已退 30，还剩 70：第二笔 30 和第三笔 50 都应该仍可手动配；80 超出剩余额度不行。
        val offered = reconciliation.candidates("pay-1", LinkKind.REFUND).map { it.event.eventId }
        assertTrue(offered.contains("ref-2"))
        assertTrue(offered.contains("ref-3"))
        assertTrue(!offered.contains("ref-too-big"))
    }

    @Test
    fun severalPartialRefundsThatAddUpToThePaymentAreMatchedAsAGroup() = runBlocking {
        // 同店两笔付款（100 / 50），两笔退款（30 + 70）。单笔匹配时每笔退款都能落到
        // 两笔付款上、金额又不同 → 只能判为「候选不唯一」，一笔也配不上。
        // 但 30 + 70 正好等于 100，商户也一致，这就是足够强的证据。
        insert(
            payment("pay-100", "100.00", "演示商户（虚构）", "2026-03-01 10:00:00"),
            payment("pay-50", "50.00", "演示商户（虚构）", "2026-03-02 10:00:00"),
            refund("ref-30", "30.00", "演示商户（虚构）", "2026-03-05 10:00:00"),
            refund("ref-70", "70.00", "演示商户（虚构）", "2026-03-06 10:00:00"),
        )

        val matched = reconciliation.autoMatchRefunds()
        assertEquals(2, matched.matchedPairs)

        val links = db.dao().allEventLinks().filter { it.kind == LinkKind.REFUND.name }
        assertTrue(links.all { it.primaryEventId == "pay-100" })
        assertEquals(setOf("ref-30", "ref-70"), links.map { it.secondaryEventId }.toSet())

        val breakdown = checkNotNull(reconciliation.refundBreakdown("pay-100"))
        assertEquals(2, breakdown.parts.size)
        assertTrue(breakdown.isFullyRefunded)
    }

    @Test
    fun aPaymentWithTwoDifferentWaysToAddUpIsLeftForManualReview() = runBlocking {
        // 100 = 40 + 60 = 50 + 50：两种凑法都成立，自动匹配不该替用户选。
        insert(
            payment("pay-100", "100.00", "演示商户（虚构）", "2026-03-01 10:00:00"),
            refund("ref-40", "40.00", "演示商户（虚构）", "2026-03-05 10:00:00"),
            refund("ref-60", "60.00", "演示商户（虚构）", "2026-03-06 10:00:00"),
            refund("ref-50a", "50.00", "演示商户（虚构）", "2026-03-07 10:00:00"),
            refund("ref-50b", "50.00", "演示商户（虚构）", "2026-03-08 10:00:00"),
        )

        val matched = reconciliation.autoMatchRefunds()
        assertEquals(0, matched.matchedPairs)
    }

    @Test
    fun manualCandidatesOfferTheRefundCombinationThatAddsUpToThePayment() = runBlocking {
        insert(
            payment("pay-100", "100.00", "演示商户（虚构）", "2026-03-01 10:00:00"),
            payment("pay-50", "50.00", "演示商户（虚构）", "2026-03-02 10:00:00"),
            refund("ref-30", "30.00", "演示商户（虚构）", "2026-03-05 10:00:00"),
            refund("ref-70", "70.00", "演示商户（虚构）", "2026-03-06 10:00:00"),
        )

        val candidates = reconciliation.candidates("pay-100", LinkKind.REFUND)
        val group = candidates.first()
        // 组合候选排在最前：它不是「可能相关」，而是金额加总对得上的硬约束。
        assertEquals(2, group.partCount)
        assertEquals(setOf("ref-30", "ref-70"), group.groupParts.map { it.eventId }.toSet())
        assertTrue(group.reasons.first().startsWith("组合匹配"))

        // 1 对多确认：一次写入两条关联，且必须是原子的（不能只写一半）。
        assertEquals(2, reconciliation.confirmRefundGroup("pay-100", group.groupParts.map { it.eventId }))
        val breakdown = checkNotNull(reconciliation.refundBreakdown("pay-100"))
        assertEquals(2, breakdown.parts.size)
        assertTrue(breakdown.isFullyRefunded)
    }

    @Test
    fun bankRefundsWithoutAStatusColumnStillCombineToTheFullPayment() = runBlocking {
        // 招行账单没有「状态」列，原文写成「未知」；1899.68 = 967.29 + 932.39。
        // 组合匹配曾经直接要求「退款成功」，于是整组被否 → 用户看到「为啥没自动配上」。
        insert(
            event(
                id = "pay-1899",
                direction = "OUT",
                amount = "1899.68",
                status = "未知",
                eventType = "TRANSACTION",
                merchant = "（特约）携程旅行网",
                occurredAt = "2026-08-11 10:00:00",
                provider = ProviderKey.CMB,
            ),
            event(
                id = "ref-967",
                direction = "IN",
                amount = "967.29",
                status = "未知",
                eventType = "REFUND",
                merchant = "（特约）携程旅行网",
                occurredAt = "2026-08-22 10:00:00",
                provider = ProviderKey.CMB,
            ),
            event(
                id = "ref-932",
                direction = "IN",
                amount = "932.39",
                status = "未知",
                eventType = "REFUND",
                merchant = "（特约）携程旅行网",
                occurredAt = "2026-08-22 11:00:00",
                provider = ProviderKey.CMB,
            ),
        )

        val matched = reconciliation.autoMatchRefunds()
        assertEquals(2, matched.matchedPairs)

        val breakdown = checkNotNull(reconciliation.refundBreakdown("pay-1899"))
        assertTrue(breakdown.isFullyRefunded)
        assertEquals(2, breakdown.parts.size)
    }

    /**
     * v0.13.28：2026 年 1 月的真实结构端到端。
     *
     * 招行：01/07 扣 996，01/21 冲正 -996。
     * 支付宝：01/07 的 996 是「交易关闭」（本就不计入收支），01/21 有一笔 996 退款。
     *
     * 断言的是最终口径而不是某一条规则：四行必须净额为 0，招行那笔必须被抵掉，
     * 且招行退款只能抵在招行付款上（退款候选按平台隔离）。
     */
    @Test
    fun januaryCtripNineNineSixNetsToZeroAcrossBothProviders() = runBlocking {
        insert(
            event(
                id = "ali-pay-996", direction = "OUT", amount = "996.00", status = "交易关闭",
                eventType = "TRANSACTION", merchant = "上海携程国际旅行社有限公司",
                occurredAt = "2026-01-07 00:00:00", provider = ProviderKey.ALIPAY,
                nativeId = "2026010722001414281415680028",
            ),
            event(
                id = "ali-ref-996", direction = "IN", amount = "996.00", status = "退款成功",
                eventType = "REFUND", merchant = "上海携程国际旅行社有限公司",
                occurredAt = "2026-01-21 00:00:00", provider = ProviderKey.ALIPAY,
                nativeId = "2026010722001414281415680028_20260121ALRP001847461805",
            ),
            event(
                id = "cmb-pay-996", direction = "OUT", amount = "996.00", status = "未知",
                eventType = "TRANSACTION", merchant = "支付宝-上海携程国际旅行社有限公司",
                occurredAt = "2026-01-07 00:00:00", provider = ProviderKey.CMB,
            ),
            event(
                id = "cmb-ref-996", direction = "IN", amount = "996.00", status = "未知",
                eventType = "REFUND", merchant = "支付宝-上海携程国际旅行社有限公司",
                occurredAt = "2026-01-21 00:00:00", provider = ProviderKey.CMB,
            ),
        )

        reconciliation.autoMatchRefunds()

        // 退款候选按平台隔离：招行退款只能抵招行付款。
        val parentOfCmbRefund = db.dao().allEventLinks()
            .filter { it.kind == LinkKind.REFUND.name }
            .firstOrNull { it.secondaryEventId == "cmb-ref-996" }
        assertEquals("cmb-pay-996", parentOfCmbRefund?.primaryEventId)

        val breakdown = reconciliation.refundBreakdown("cmb-pay-996")
        assertTrue("招行那笔 996 必须被退款抵掉", breakdown?.isFullyRefunded == true)
        val expense = checkNotNull(summary().currencies.firstOrNull()).expenseDecimal.toBigDecimal()
        assertEquals(0, expense.compareTo(java.math.BigDecimal.ZERO))
    }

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
        nativeId: String? = null,
    ) = NormalizedEventEntity(
        eventId = id,
        providerId = provider.name,
        accountId = "default-${provider.name.lowercase()}",
        nativeId = nativeId,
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
