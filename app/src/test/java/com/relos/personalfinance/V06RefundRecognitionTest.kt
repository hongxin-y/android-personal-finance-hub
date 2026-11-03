package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationException
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.RefundRecognition
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * v0.6 退款识别与候选验收（真实 SQLite / Robolectric API 34）。
 *
 * 覆盖任务书 A/B/C 的退款部分：
 * - 「退款-店名」前缀、退款类型、已完成退款状态才算退款；普通商品中间出现「退款」不算；
 * - 标准店名去掉退款标签/空白/连字符，单条候选与**全局退款建议**都能按店名+金额匹配；
 * - 确认前退款不计收入（个人口径 pendingRefund），确认后净支出 0；部分退款 100−20=80；
 * - 支付宝「不计收支」留下的 UNKNOWN + 待复核退款：显式确认后按退款入账解释，
 *   原始方向/质量/指纹/事件类型**一个都不改**；
 * - 待复核原单只在「明确退款线索 + 同店名 + 同平台」时例外，失败状态一律拒绝；
 * - 工资等普通入账永远不会被建议成退款；不同店名/币种/逆时/重复/超额不错误配对；
 * - 同店同额多笔只展示选项，绝不自动确认；
 * - v0.5 已保存的记录无需重导即生效；同一文件重导 0 新增，既有分类/SELF 保留。
 *
 * 全部数据都是**虚构合成数据**，不对应任何真实账单。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V06RefundRecognitionTest {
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
        sourceDirectory = File(context.cacheDir, "v06-refund-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
    }

    @After
    fun tearDown() {
        db.close()
        sourceDirectory.deleteRecursively()
    }

    // -------------------------------------------------- 纯函数：识别与归一化

    @Test
    fun refundLabelVariantsAreRecognized() {
        listOf("退款-示例便利店", "退款－示例便利店", "退款—示例便利店", "退款：示例便利店", "退款 示例便利店")
            .forEach { merchant ->
                assertTrue("应识别为退款：$merchant", RefundRecognition.isRefund(merchant = merchant))
            }
        assertTrue(RefundRecognition.isRefund(merchant = "退款"))
        assertTrue(RefundRecognition.isRefund(transactionType = "退款"))
        assertTrue(RefundRecognition.isRefund(status = "退款成功"))
        assertTrue(RefundRecognition.isRefund(status = "已全额退款"))
        assertTrue(RefundRecognition.isRefund(status = "已部分退款"))
        assertTrue(RefundRecognition.isRefund(eventType = "REFUND"))
        // 失败/处理中的退款措辞不是「成功退款状态」，不能当有效退款线索。
        assertTrue(!RefundRecognition.isRefund(status = "退款失败"))
        assertTrue(!RefundRecognition.isCompletedRefundStatus("退款失败"))
        assertTrue(!RefundRecognition.isCompletedRefundStatus("退款处理中"))
        assertTrue(!RefundRecognition.isCompletedRefundStatus("部分退款处理中"))
        assertTrue(RefundRecognition.isCompletedRefundStatus("交易成功"))
    }

    @Test
    fun refundWordInsideProductIsNotRefund() {
        val event = sampleEvent(merchant = "示例便利店（虚构）", product = "退款险服务费", status = "交易成功")
        assertTrue("商品中间的「退款」不算退款线索", !RefundRecognition.isRefund(event))
        assertTrue(RefundRecognition.isRefund(sampleEvent(merchant = "退款-示例便利店（虚构）")))
    }

    @Test
    fun normalizedMerchantStripsLabelSpacesAndHyphens() {
        val expected = RefundRecognition.normalizedMerchant(sampleEvent(merchant = "示例便利店（虚构）"))
        assertEquals(
            expected,
            RefundRecognition.normalizedMerchant(sampleEvent(merchant = "退款-示例便利店（虚构）")),
        )
        assertEquals(
            expected,
            RefundRecognition.normalizedMerchant(sampleEvent(merchant = "示例 便利店（虚构）")),
        )
        assertEquals(
            expected,
            RefundRecognition.normalizedMerchant(sampleEvent(merchant = "示例－便利店（虚构）")),
        )
        // 商户只有退款标签时退到商品/备注，绝不把标签当店名。
        assertEquals(
            "演示商店",
            RefundRecognition.normalizedMerchant(sampleEvent(merchant = "退款-", product = "演示商店")),
        )
        assertEquals("", RefundRecognition.normalizedMerchant(sampleEvent(merchant = "退款-")))
    }

    // -------------------------------------------- 单条候选 + 全局建议（同店 80/80）

    @Test
    fun prefixRefundIsFoundByCandidatesAndGlobalSuggestions() = runBlocking {
        val payment = outEvent("out-80", "80.00", "演示前缀商店（虚构）", "2026-10-01 12:00:00")
        val refund = inRefundEvent(
            id = "refund-80",
            amount = "80.00",
            merchant = "退款-演示前缀商店（虚构）",
            status = "退款成功",
            occurredAt = "2026-10-02 12:00:00",
        )
        insert(payment, refund)

        // 单条候选：从原消费找退款、从退款找原消费都能按标准店名匹配。
        val fromPayment = reconciliation.candidates(payment.eventId, LinkKind.REFUND)
        assertEquals(1, fromPayment.size)
        assertEquals(refund.eventId, fromPayment.single().event.eventId)
        assertTrue(fromPayment.single().reasons.any { it.contains("店名相同") })
        val fromRefund = reconciliation.candidates(refund.eventId, LinkKind.REFUND)
        assertEquals(payment.eventId, fromRefund.single().event.eventId)

        // 全局退款建议：返回真实店名 + 金额证据。
        val suggestions = reconciliation.refundSuggestions()
        assertEquals(1, suggestions.size)
        val suggestion = suggestions.single()
        assertEquals(payment.eventId, suggestion.payment.eventId)
        assertEquals(refund.eventId, suggestion.refund.eventId)
        assertTrue(suggestion.reasons.any { it.contains("标准店名相同：演示前缀商店（虚构）") })
        assertTrue(suggestion.reasons.any { it.contains("80.00") })

        // 只是建议：绝不自动确认。
        assertEquals(0, db.dao().eventLinkCount())
    }

    @Test
    fun refundIsNotIncomeBeforeConfirmAndNetsToZeroAfter() = runBlocking {
        val payment = outEvent("out-80", "80.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val refund = inRefundEvent("refund-80", "80.00", "退款-演示商店（虚构）", occurredAt = "2026-10-02 12:00:00")
        insert(payment, refund)

        val before = summary(SummaryMode.PERSONAL)
        assertReconciles(before)
        assertEquals(2, before.matchingCount)
        assertEquals(1, before.includedCount)
        assertEquals(1, before.pendingRefundCount)
        assertEquals("80.00", before.currencies.single().expenseDecimal)
        assertEquals("0.00", before.currencies.single().incomeDecimal)
        assertEquals("80.00", before.currencies.single().pendingRefundDecimal)

        reconciliation.confirm(LinkKind.REFUND, payment.eventId, refund.eventId)

        val after = summary(SummaryMode.PERSONAL)
        assertReconciles(after)
        assertEquals(1, after.includedCount)
        assertEquals(1, after.excludedReconciledCount)
        assertEquals(0, after.pendingRefundCount)
        assertEquals("0.00", after.currencies.single().expenseDecimal)
        assertEquals("0.00", after.currencies.single().incomeDecimal)
        assertEquals("80.00", after.currencies.single().refundOffsetDecimal)
    }

    @Test
    fun fullRefundStatusIsAcceptedAsACompletedRefundInflow() = runBlocking {
        val payment = outEvent("out-full-status", "80.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val refund = inRefundEvent(
            id = "refund-full-status",
            amount = "80.00",
            merchant = "演示商店（虚构）",
            status = "已全额退款",
            occurredAt = "2026-10-02 12:00:00",
        )
        insert(payment, refund)

        reconciliation.confirm(LinkKind.REFUND, payment.eventId, refund.eventId)

        assertEquals(1, db.dao().eventLinkCount())
        assertEquals("0.00", summary(SummaryMode.PERSONAL).currencies.single().expenseDecimal)
    }

    @Test
    fun partialRefundNetsEightyInPersonalAndKeepsBothSidesInCashFlow() = runBlocking {
        val payment = outEvent("out-100", "100.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val refund = inRefundEvent("refund-20", "20.00", "退款-演示商店（虚构）", occurredAt = "2026-10-02 12:00:00")
        insert(payment, refund)
        reconciliation.confirm(LinkKind.REFUND, payment.eventId, refund.eventId)

        val personal = summary(SummaryMode.PERSONAL)
        assertEquals("80.00", personal.currencies.single().expenseDecimal)
        assertEquals("0.00", personal.currencies.single().incomeDecimal)
        assertEquals("20.00", personal.currencies.single().refundOffsetDecimal)

        val cash = summary(SummaryMode.CASH_FLOW)
        assertEquals("100.00", cash.currencies.single().expenseDecimal)
        assertEquals("20.00", cash.currencies.single().incomeDecimal)
        assertEquals("0.00", cash.currencies.single().refundOffsetDecimal)
    }

    // ------------------------------------- UNKNOWN + 待复核退款（支付宝不计收支）

    @Test
    fun unknownDirectionPrefixRefundIsConfirmedWithoutChangingOriginalFields() = runBlocking {
        val payment = outEvent("out-80", "80.00", "演示前缀商店（虚构）", "2026-10-01 12:00:00")
        val refund = event(
            id = "refund-unknown",
            direction = "UNKNOWN",
            amount = "80.00",
            status = "交易成功",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "退款-演示前缀商店（虚构）",
            occurredAt = "2026-10-02 12:00:00",
        )
        insert(payment, refund)

        // 确认前：方向未知的退款线索仍按待复核处理，不能算收入。
        val before = summary(SummaryMode.PERSONAL)
        assertReconciles(before)
        assertEquals(1, before.includedCount)
        assertEquals(1, before.excludedUncertainCount)
        assertEquals(0, before.pendingRefundCount)
        assertEquals("0.00", before.currencies.single().incomeDecimal)

        // 候选与全局建议都能看到这一组（店名 + 金额）。
        val candidateIds = reconciliation.candidates(payment.eventId, LinkKind.REFUND).map { it.event.eventId }
        assertEquals(listOf(refund.eventId), candidateIds)
        val suggestion = reconciliation.refundSuggestions().single()
        assertEquals(refund.eventId, suggestion.refund.eventId)
        assertTrue(suggestion.reasons.any { it.contains("不计收支") })

        reconciliation.confirm(LinkKind.REFUND, payment.eventId, refund.eventId)

        // 确认后：个人口径净支出 0、收入 0；退款按角色解释抵扣，原始字段一个都不改。
        val after = summary(SummaryMode.PERSONAL)
        assertReconciles(after)
        assertEquals(1, after.includedCount)
        assertEquals(1, after.excludedReconciledCount)
        assertEquals(0, after.excludedUncertainCount)
        assertEquals("0.00", after.currencies.single().expenseDecimal)
        assertEquals("0.00", after.currencies.single().incomeDecimal)
        val stored = db.dao().eventById(refund.eventId)!!
        assertEquals("UNKNOWN", stored.direction)
        assertEquals(DataQuality.NEEDS_REVIEW.name, stored.quality)
        assertEquals("TRANSACTION", stored.eventType)
        assertEquals("FP|${refund.eventId}", stored.eventFingerprint)

        // 现金口径：消费 OUT 80 与退款 IN 80 都保留（不是净 0）。
        val cash = summary(SummaryMode.CASH_FLOW)
        assertEquals("80.00", cash.currencies.single().expenseDecimal)
        assertEquals("80.00", cash.currencies.single().incomeDecimal)
    }

    @Test
    fun unknownDirectionRefundWithoutClueIsNotCandidateNorConfirmable() = runBlocking {
        val payment = outEvent("out-80", "80.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val refund = event(
            id = "unknown-no-clue",
            direction = "UNKNOWN",
            amount = "80.00",
            status = "交易成功",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "演示商店（虚构）",
            occurredAt = "2026-10-02 12:00:00",
        )
        insert(payment, refund)

        assertTrue(reconciliation.candidates(payment.eventId, LinkKind.REFUND).isEmpty())
        assertTrue(reconciliation.refundSuggestions().isEmpty())
        assertRejected("退款记录必须成功入账") {
            reconciliation.confirm(LinkKind.REFUND, payment.eventId, refund.eventId)
        }
        assertEquals(0, db.dao().eventLinkCount())
    }

    // ------------------------------------------------- 待复核原单的限定例外

    @Test
    fun needsReviewOriginalPaymentIsAllowedOnlyWithClueAndSameStore() = runBlocking {
        val parent = event(
            id = "out-needs-review",
            direction = "OUT",
            amount = "100.00",
            status = "交易成功",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "演示商店（虚构）",
            occurredAt = "2026-10-01 12:00:00",
        )
        val sameStoreRefund = inRefundEvent(
            "refund-same-store",
            "100.00",
            "退款-演示商店（虚构）",
            occurredAt = "2026-10-02 12:00:00",
        )
        val otherStoreRefund = inRefundEvent(
            "refund-other-store",
            "100.00",
            "退款-别的商店（虚构）",
            occurredAt = "2026-10-03 12:00:00",
        )
        insert(parent, sameStoreRefund, otherStoreRefund)

        // 不同店名：不允许用待复核原单例外。
        assertRejected("不可信") {
            reconciliation.confirm(LinkKind.REFUND, parent.eventId, otherStoreRefund.eventId)
        }
        // 同店名 + 明确退款线索 + 同平台：允许确认，且不抹去原 NEEDS_REVIEW。
        reconciliation.confirm(LinkKind.REFUND, parent.eventId, sameStoreRefund.eventId)
        assertEquals(1, db.dao().eventLinkCount())
        assertEquals(DataQuality.NEEDS_REVIEW.name, db.dao().eventById(parent.eventId)!!.quality)

        val after = summary(SummaryMode.PERSONAL)
        assertReconciles(after)
        assertEquals(1, after.includedCount)
        assertEquals(1, after.excludedReconciledCount)
        assertEquals(0, after.excludedUncertainCount)
        assertEquals("0.00", after.currencies.single().expenseDecimal)
    }

    @Test
    fun failedOriginalPaymentIsStillRejected() = runBlocking {
        // v0.13.9：「交易关闭」不再等于「不可信」——支付宝把已全额退款的原订单
        // 导出成「交易关闭」。真正不可参与的是失败/撤销这类状态。
        val failedParent = event(
            id = "out-failed",
            direction = "OUT",
            amount = "100.00",
            status = "支付失败",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "演示商店（虚构）",
            occurredAt = "2026-10-01 12:00:00",
        )
        val refund = inRefundEvent("refund-100", "100.00", "退款-演示商店（虚构）", occurredAt = "2026-10-02 12:00:00")
        insert(failedParent, refund)

        assertRejected("不可信") {
            reconciliation.confirm(LinkKind.REFUND, failedParent.eventId, refund.eventId)
        }
        assertTrue(reconciliation.refundSuggestions().none { it.payment.eventId == failedParent.eventId })
    }

    @Test
    fun closedOriginalPaymentWithFullRefundIsStillConfirmable() = runBlocking {
        // 用户那笔 996 的真实形态：原单「交易关闭」+ 退款成功、同额同店，
        // 但库里是旧版本写下的 NEEDS_REVIEW（且订单号可能缺失）。
        // v0.13.9：这种组合必须能确认，否则已退款的订单永远停在待匹配。
        val closedParent = event(
            id = "out-closed-full",
            direction = "OUT",
            amount = "996.00",
            status = "交易关闭",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "演示携程（虚构）",
            occurredAt = "2026-01-07 23:16:20",
        )
        val refund = inRefundEvent("refund-996", "996.00", "退款-演示携程（虚构）", occurredAt = "2026-01-21 17:54:27")
        insert(closedParent, refund)

        reconciliation.confirm(LinkKind.REFUND, closedParent.eventId, refund.eventId)

        assertEquals(1, db.dao().eventLinkCount())
        // 确认关联不改原始质量：库里的 NEEDS_REVIEW 保持原样，只多了一条关联。
        assertEquals(DataQuality.NEEDS_REVIEW.name, db.dao().eventById(closedParent.eventId)!!.quality)
    }

    @Test
    fun closedOriginalPaymentWithPartialRefundIsStillRejected() = runBlocking {
        val closedParent = event(
            id = "out-closed-partial",
            direction = "OUT",
            amount = "996.00",
            status = "交易关闭",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "演示携程（虚构）",
            occurredAt = "2026-01-07 23:16:20",
        )
        val refund = inRefundEvent("refund-500", "500.00", "退款-演示携程（虚构）", occurredAt = "2026-01-21 17:54:27")
        insert(closedParent, refund)

        assertRejected("不可信") {
            reconciliation.confirm(LinkKind.REFUND, closedParent.eventId, refund.eventId)
        }
    }

    @Test
    fun failedRefundIsNeverSuggestedNorConfirmed() = runBlocking {
        val payment = outEvent("out-80", "80.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val failedRefund = inRefundEvent(
            "refund-failed",
            "80.00",
            "退款-演示商店（虚构）",
            status = "退款失败",
            occurredAt = "2026-10-02 12:00:00",
        )
        insert(payment, failedRefund)

        assertTrue(reconciliation.refundSuggestions().isEmpty())
        assertRejected("退款记录必须成功入账") {
            reconciliation.confirm(LinkKind.REFUND, payment.eventId, failedRefund.eventId)
        }
        assertEquals(0, db.dao().eventLinkCount())
    }

    // --------------------------------------------------- 不该建议/不该配对的组合

    @Test
    fun salaryIncomeIsNeverSuggestedAsRefund() = runBlocking {
        val salary = event(
            id = "salary",
            direction = "IN",
            amount = "5000.00",
            status = "已收钱",
            merchant = "演示公司（虚构）",
            occurredAt = "2026-10-05 09:00:00",
        )
        val payment = outEvent("out-5000", "5000.00", "演示公司（虚构）", "2026-10-01 09:00:00")
        insert(salary, payment)

        assertTrue("普通工资入账绝不能成为退款建议", reconciliation.refundSuggestions().isEmpty())
        // 单条手动候选仍按 v0.5 的严格口径列出（用户自己判断）；全局建议绝不自动挑它。
        assertTrue(reconciliation.refundSuggestions().none { it.refund.eventId == salary.eventId })
    }

    @Test
    fun differentStoreSameAmountStaysOutOfGlobalSuggestions() = runBlocking {
        val payment = outEvent("out-80", "80.00", "乙商店（虚构）", "2026-10-01 12:00:00")
        val refund = inRefundEvent("refund-80", "80.00", "退款-甲商店（虚构）", occurredAt = "2026-10-02 12:00:00")
        insert(payment, refund)

        assertTrue("同金额但店名不同，不得进入强匹配全局建议", reconciliation.refundSuggestions().isEmpty())
        // 单条手动候选仍可选择（扩展候选），但理由里不会说店名相同。
        val manual = reconciliation.candidates(refund.eventId, LinkKind.REFUND)
        assertEquals(listOf(payment.eventId), manual.map { it.event.eventId })
        assertTrue(manual.single().reasons.none { it.contains("店名相同") })
    }

    @Test
    fun differentCurrencyIsNotSuggested() = runBlocking {
        val payment = outEvent("out-usd", "80.00", "演示商店（虚构）", "2026-10-01 12:00:00", currency = "USD")
        val refund = inRefundEvent("refund-cny", "80.00", "退款-演示商店（虚构）", occurredAt = "2026-10-02 12:00:00")
        insert(payment, refund)

        assertTrue(reconciliation.refundSuggestions().isEmpty())
        assertTrue(reconciliation.candidates(payment.eventId, LinkKind.REFUND).isEmpty())
    }

    @Test
    fun sameStoreSameAmountShowsOptionsWithoutAutoConfirming() = runBlocking {
        val first = outEvent("out-a", "80.00", "演示商店（虚构）", "2026-10-01 12:00:00")
        val second = outEvent("out-b", "80.00", "演示商店（虚构）", "2026-10-01 18:00:00")
        val refund = inRefundEvent("refund-80", "80.00", "退款-演示商店（虚构）", occurredAt = "2026-10-02 12:00:00")
        insert(first, second, refund)

        val suggestions = reconciliation.refundSuggestions()
        assertEquals(2, suggestions.size)
        assertEquals(setOf(first.eventId, second.eventId), suggestions.map { it.payment.eventId }.toSet())
        assertEquals(0, db.dao().eventLinkCount())
    }

    @Test
    fun backdatedDuplicateAndOverLimitAreRejected() = runBlocking {
        val payment = outEvent("out-100", "100.00", "演示商店（虚构）", "2026-10-05 12:00:00")
        val early = inRefundEvent("refund-early", "50.00", "退款-演示商店（虚构）", occurredAt = "2026-10-04 12:00:00")
        val first = inRefundEvent("refund-60", "60.00", "退款-演示商店（虚构）", occurredAt = "2026-10-06 12:00:00")
        val second = inRefundEvent("refund-50", "50.00", "退款-演示商店（虚构）", occurredAt = "2026-10-07 12:00:00")
        insert(payment, early, first, second)

        assertRejected("不能早于原消费") {
            reconciliation.confirm(LinkKind.REFUND, payment.eventId, early.eventId)
        }
        reconciliation.confirm(LinkKind.REFUND, payment.eventId, first.eventId)
        assertRejected("超过原消费") {
            reconciliation.confirm(LinkKind.REFUND, payment.eventId, second.eventId)
        }
        assertRejected("已存在") {
            reconciliation.confirm(LinkKind.REFUND, payment.eventId, first.eventId)
        }
        assertEquals(1, db.dao().eventLinkCount())
    }

    // ---------------------------------------------- 导入：身份不变、重导 0 新增

    @Test
    fun importedPrefixRefundKeepsIdentityAndReimportAddsNothing() = runBlocking {
        val bytes = alipayCsv()
        importCsv(bytes)

        val events = db.dao().eventsOnce(50)
        assertEquals(3, events.size)
        val payment = events.single { it.nativeId == "DEMO-PREFIX-P1" }
        val unknownRefund = events.single { it.nativeId == "DEMO-PREFIX-R1" }
        val incomeRefund = events.single { it.nativeId == "DEMO-PREFIX-R2" }

        // 原始方向/类型/质量不改：支付宝「不计收支」保持 UNKNOWN + 待复核。
        assertEquals("OUT", payment.direction)
        assertEquals("UNKNOWN", unknownRefund.direction)
        assertEquals(DataQuality.NEEDS_REVIEW.name, unknownRefund.quality)
        assertEquals("TRANSACTION", unknownRefund.eventType)
        assertEquals("IN", incomeRefund.direction)
        assertEquals("REFUND", incomeRefund.eventType)
        // 分类建议用退款前缀（只影响建议分类，不改身份）。
        assertEquals(TransactionCategory.REFUND.name, incomeRefund.suggestedCategory)

        // v0.5 已保存的记录无需重导：直接按 v0.6 口径统计与出候选。
        val personal = summary(SummaryMode.PERSONAL)
        assertReconciles(personal)
        assertEquals(1, personal.includedCount)
        assertEquals(1, personal.pendingRefundCount)
        assertEquals(1, personal.excludedUncertainCount)
        assertEquals("80.00", personal.currencies.single().expenseDecimal)
        assertEquals("30.00", personal.currencies.single().pendingRefundDecimal)
        val suggestions = reconciliation.refundSuggestions()
        assertTrue(suggestions.any { it.refund.eventId == unknownRefund.eventId && it.payment.eventId == payment.eventId })
        assertTrue(suggestions.any { it.refund.eventId == incomeRefund.eventId && it.payment.eventId == payment.eventId })

        // 手动分类与本人互转标记：重导后必须保留。
        transactions.setCategory(payment.eventId, TransactionCategory.FOOD)
        transactions.setSelfTransfer(incomeRefund.eventId, SelfTransferDecision.NOT_SELF)
        val fingerprintBefore = unknownRefund.eventFingerprint

        importCsv(bytes)

        assertEquals("同一文件重导不得新增事件", 3, db.dao().eventCount())
        assertEquals(fingerprintBefore, db.dao().eventById(unknownRefund.eventId)!!.eventFingerprint)
        val listed = transactions.observeTransactions(null, null, null, "", 50).first()
        assertEquals(
            TransactionCategory.FOOD.name,
            listed.single { it.eventId == payment.eventId }.effectiveCategory,
        )
        assertEquals(
            SelfTransferDecision.NOT_SELF.name,
            listed.single { it.eventId == incomeRefund.eventId }.selfTransferDecision,
        )
    }

    /**
     * 规格 §3.3-4 / §4.5 X01 / §6.3：**退款链证明原付款确实发生过**。
     *
     * 携程场景：支付宝导出状态后来变成「交易关闭」，但钱真的扣了、后来也真的退了。
     * 因此原付款不能因为「关闭」被当成未发生（否则退款会被算成凭空收入），
     * 个人消费净额 = 996 − 996 = 0，资金流水里也各计一次真相腿。
     */
    @Test
    fun refundChainProvesTheClosedPaymentReallyHappened() = runBlocking {
        val closedParent = event(
            id = "out-closed-refunded",
            direction = "OUT",
            amount = "996.00",
            status = "交易关闭",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "演示携程（虚构）",
            occurredAt = "2026-01-07 23:16:20",
        )
        val refund = inRefundEvent("refund-996b", "996.00", "退款-演示携程（虚构）", occurredAt = "2026-01-21 17:54:27")
        insert(closedParent, refund)
        reconciliation.confirm(LinkKind.REFUND, closedParent.eventId, refund.eventId)

        val personal = summary(SummaryMode.PERSONAL)
        assertEquals("退款后个人净消费为 0", "0.00", personal.currencies.single().expenseDecimal)
        assertEquals("退款不计收入", "0.00", personal.currencies.single().incomeDecimal)
        assertEquals("有退款原付款证据 → 不是待核对", 0, personal.needsReviewCount)

        val cash = summary(SummaryMode.CASH_FLOW)
        assertEquals("资金流水里原付款真实流出", "996.00", cash.currencies.single().expenseDecimal)
        assertEquals("资金流水里退款真实流入", "996.00", cash.currencies.single().incomeDecimal)
    }

    // ---------------------------------------------------------------- 辅助

    private suspend fun summary(mode: SummaryMode): TransactionSummary =
        transactions.observeSummary(null, null, null, "", false, mode).first()

    private fun assertReconciles(summary: TransactionSummary) {
        assertEquals(
            "计数恒等式：$summary",
            summary.matchingCount,
            summary.includedCount + summary.excludedSelfTransferCount +
                summary.excludedUncertainCount + summary.excludedReconciledCount +
                summary.excludedCapitalTransferCount + summary.pendingRefundCount,
        )
    }

    private inline fun assertRejected(expectedMessagePart: String, block: () -> Unit) {
        try {
            block()
            fail("应当拒绝：$expectedMessagePart")
        } catch (error: ReconciliationException) {
            assertTrue(
                "错误提示应包含「$expectedMessagePart」，实际：${error.message}",
                error.message.orEmpty().contains(expectedMessagePart),
            )
        }
    }

    private fun sampleEvent(
        merchant: String = "",
        product: String = "",
        status: String = "交易成功",
        direction: String = "IN",
        eventType: String = "TRANSACTION",
    ) = EventWithProvenance(
        eventId = "sample",
        providerId = ProviderKey.ALIPAY.name,
        occurredAtText = "2026-10-02 12:00:00",
        direction = direction,
        amountDecimal = "80.00",
        currency = "CNY",
        status = status,
        eventType = eventType,
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
        nativeId = null,
        documentId = null,
        sourceRowNumber = null,
        fileName = null,
        fileSha256 = null,
        rowParserVersion = null,
        merchant = merchant,
        product = product,
    )

    private fun outEvent(
        id: String,
        amount: String,
        merchant: String,
        occurredAt: String,
        currency: String = "CNY",
    ) = event(
        id = id,
        direction = "OUT",
        amount = amount,
        currency = currency,
        status = "交易成功",
        merchant = merchant,
        occurredAt = occurredAt,
    )

    private fun inRefundEvent(
        id: String,
        amount: String,
        merchant: String,
        status: String = "退款成功",
        occurredAt: String = "2026-10-02 12:00:00",
    ) = event(
        id = id,
        direction = "IN",
        amount = amount,
        status = status,
        eventType = "REFUND",
        merchant = merchant,
        occurredAt = occurredAt,
    )

    private fun event(
        id: String,
        direction: String,
        amount: String,
        currency: String = "CNY",
        status: String = "交易成功",
        eventType: String = "TRANSACTION",
        quality: DataQuality = DataQuality.AUTHORITATIVE_UNRECONCILED,
        merchant: String = "",
        product: String = "",
        occurredAt: String = "2026-10-02 12:00:00",
    ) = NormalizedEventEntity(
        eventId = id,
        providerId = ProviderKey.ALIPAY.name,
        accountId = "default-alipay",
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
        product = product,
        transactionType = if (eventType == "REFUND") "退款" else "商户消费",
        suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        categoryOrigin = CategoryOrigin.NONE,
    )

    private fun insert(vararg events: NormalizedEventEntity) = runBlocking {
        db.dao().insertEvents(events.toList())
    }

    /** 虚构支付宝账单：付款 80、不计收支退款 80（UNKNOWN）、明确退款入账 30。 */
    private fun alipayCsv(): ByteArray {
        val header = "交易时间,交易分类,交易对方,商品说明,金额,收/支,交易状态,交易订单号,支付方式,备注"
        return buildString {
            appendLine(header)
            appendLine("2026-10-01 12:00:00,购物,演示前缀商店（虚构）,虚构商品,80.00,支出,交易成功,DEMO-PREFIX-P1,余额,用于退款前缀回归")
            appendLine("2026-10-02 12:00:00,其他,退款-演示前缀商店（虚构）,虚构商品退款,80.00,不计收支,交易成功,DEMO-PREFIX-R1,余额,原始收支不明")
            appendLine("2026-10-03 12:00:00,其他,退款-演示前缀商店（虚构）,虚构部分退款,30.00,收入,退款成功,DEMO-PREFIX-R2,余额,明确退款入账")
        }.trimEnd().toByteArray()
    }

    private suspend fun importCsv(bytes: ByteArray) {
        val prepared = importer.prepare(ProviderKey.ALIPAY, StatementInput("v06_prefix.csv", bytes))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = importer.confirm(ready.preview.attemptId)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed || confirmed is ConfirmOutcome.AlreadyCommitted)
        now += 1_000
    }
}
