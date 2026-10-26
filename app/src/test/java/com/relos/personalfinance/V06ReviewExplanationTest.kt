package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.ReviewExplainer
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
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

/**
 * v0.6 待复核原因解释与「方向未注明的本金」验收（真实 SQLite / Robolectric API 34）。
 *
 * 覆盖要求：
 * - 支付宝大量待复核、余额宝待复核必须能说明原因：方向未注明、同订单号多个语义版本、
 *   无订单号跨文件相似候选、历史复核标记；
 * - 原因全部来自真实库字段，**不编造**原始「不计收支」值，也不改 `quality`/方向/指纹；
 * - 摘要明确是本金/账户间划转但方向 UNKNOWN、状态已完成、金额/币种/日期有效时，
 *   个人口径单列为本金（`capitalUnknownDecimal`），不计日常收支，也不猜方向；
 * - 无明确本金摘要的 UNKNOWN 仍按待复核处理；现金口径不计入；
 * - 失败/无效日期/无效币种/无效金额的本金不得放行。
 *
 * 全部数据都是**虚构合成数据**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V06ReviewExplanationTest {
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

    // ------------------------------------------------- 方向未注明（支付宝不计收支）

    @Test
    fun unknownDirectionRowExplainsDirectionWithoutFabricatingRawValue() = runBlocking {
        val event = event(
            id = "ali-unknown",
            direction = "UNKNOWN",
            amount = "80.00",
            status = "交易成功",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "演示前缀商店（虚构）",
            nativeId = "ALI-UNKNOWN-1",
            occurredAt = "2026-10-02 12:00:00",
        )
        insert(event)

        val explanation = transactions.explainReview(event.eventId)

        assertEquals(ReviewExplainer.TITLE_NEEDS_REVIEW, explanation.title)
        assertTrue(
            "必须说明方向未注明：${explanation.reasons}",
            explanation.reasons.any { it.contains("账单未提供收支方向") && it.contains("部分支付宝行可能标不计收支") },
        )
        // 复述真实字段：金额/币种/状态/时间都在。
        assertTrue(explanation.reasons.any { it.contains("80.00") && it.contains("CNY") })
        assertTrue(explanation.reasons.any { it.contains("交易成功") })
        assertTrue(explanation.reasons.any { it.contains("2026-10-02 12:00:00") })
        // 不编造原始「不计收支」值：理由里不出现被引用的原文值。
        assertTrue(
            "不得声称本行原始值就是「不计收支」：${explanation.reasons}",
            explanation.reasons.none { it.contains("「不计收支」") },
        )
        // 只读：质量没有被「解释」改掉。
        assertEquals(DataQuality.NEEDS_REVIEW.name, db.dao().eventById(event.eventId)!!.quality)
        assertEquals("UNKNOWN", db.dao().eventById(event.eventId)!!.direction)
    }

    @Test
    fun historicalReviewFlagWithoutLocatableCauseIsAdmitted() = runBlocking {
        val event = event(
            id = "legacy-review",
            direction = "OUT",
            amount = "15.00",
            status = "支付成功",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "演示面馆（虚构）",
            occurredAt = "2026-10-03 12:00:00",
        )
        insert(event)

        val explanation = transactions.explainReview(event.eventId)

        assertEquals(ReviewExplainer.TITLE_NEEDS_REVIEW, explanation.title)
        assertTrue(
            "无法定位原因时必须坦言历史复核标记：${explanation.reasons}",
            explanation.reasons.any { it.contains("历史复核标记") && it.contains("核对原始账单文件") },
        )
    }

    @Test
    fun sameOrderWithMultipleVersionsIsExplained() = runBlocking {
        val first = event(
            id = "dup-1",
            direction = "OUT",
            amount = "80.00",
            status = "交易成功",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "演示商店（虚构）",
            nativeId = "ALI-DUP-1",
            occurredAt = "2026-10-04 12:00:00",
        )
        val second = first.copy(
            eventId = "dup-2",
            eventFingerprint = "FP|dup-2",
            rawId = "raw-dup-2",
            status = "交易关闭",
            amountDecimal = "81.00",
        )
        insert(first, second)

        val explanation = transactions.explainReview(first.eventId)

        assertTrue(
            "必须说明同订单号多版本：${explanation.reasons}",
            explanation.reasons.any { it.contains("同订单号「ALI-DUP-1」") && it.contains("2 条状态、金额或时间不同的记录") },
        )
    }

    @Test
    fun unnumberedCrossFileSimilarCandidateIsExplained() = runBlocking {
        val first = event(
            id = "no-native-1",
            direction = "OUT",
            amount = "12.50",
            status = "支付成功",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "演示超市（虚构）",
            occurredAt = "2026-10-05 09:00:00",
        ).copy(documentId = "doc-a")
        val second = first.copy(
            eventId = "no-native-2",
            eventFingerprint = "FP|no-native-2",
            rawId = "raw-no-native-2",
            documentId = "doc-b",
        )
        insert(first, second)

        val explanation = transactions.explainReview(first.eventId)

        assertTrue(
            "必须说明无订单号的跨文件相似候选：${explanation.reasons}",
            explanation.reasons.any {
                it.contains("无订单号") && it.contains("同方向、同金额、同日期") && it.contains("跨文件相似候选")
            },
        )
    }

    // ------------------------------------------- 方向未注明的本金：单列 + 原因

    @Test
    fun unknownDirectionCapitalIsListedSeparatelyAndExplained() = runBlocking {
        val capital = event(
            id = "ali-capital-unknown",
            direction = "UNKNOWN",
            amount = "1000.00",
            status = "交易成功",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "演示理财账户（虚构）",
            transactionType = "余额宝转出",
            nativeId = "ALI-CAP-1",
            occurredAt = "2026-10-06 12:00:00",
        )
        insert(capital)
        insert(
            event(
                id = "salary",
                direction = "IN",
                amount = "1000.00",
                status = "交易成功",
                merchant = "演示公司（虚构）",
                occurredAt = "2026-10-07 09:00:00",
            ),
            event(
                id = "food",
                direction = "OUT",
                amount = "100.00",
                status = "交易成功",
                merchant = "演示便利店（虚构）",
                occurredAt = "2026-10-07 12:00:00",
            ),
        )

        val personal = summary(SummaryMode.PERSONAL)
        assertReconciles(personal)
        assertEquals(3, personal.matchingCount)
        assertEquals(2, personal.includedCount)
        assertEquals(1, personal.excludedCapitalTransferCount)
        assertEquals(0, personal.excludedUncertainCount)
        val cny = personal.currencies.single()
        // 本金单列：不计收入/支出，也不猜方向。
        assertEquals("1000.00", cny.incomeDecimal)
        assertEquals("100.00", cny.expenseDecimal)
        assertEquals("0.00", cny.capitalInDecimal)
        assertEquals("0.00", cny.capitalOutDecimal)
        assertEquals("1000.00", cny.capitalUnknownDecimal)

        // 现金口径：方向未知的记录不计入流水。
        val cash = summary(SummaryMode.CASH_FLOW)
        assertReconciles(cash)
        assertEquals(2, cash.includedCount)
        assertEquals(1, cash.excludedUncertainCount)
        assertEquals("0.00", cash.currencies.single().capitalUnknownDecimal)

        val explanation = transactions.explainReview(capital.eventId)
        assertEquals(ReviewExplainer.TITLE_CAPITAL_DIRECTION_UNKNOWN, explanation.title)
        assertTrue(explanation.reasons.any { it.contains("余额宝转出") })
        assertTrue(explanation.reasons.any { it.contains("方向未注明") })
        assertTrue(
            "本金桶不代表已审核重复：${explanation.reasons}",
            explanation.reasons.any { it.contains("不代表") && it.contains("待复核") },
        )
        // 原质量、方向、身份都不变。
        val stored = db.dao().eventById(capital.eventId)!!
        assertEquals(DataQuality.NEEDS_REVIEW.name, stored.quality)
        assertEquals("UNKNOWN", stored.direction)
        assertEquals("FP|${capital.eventId}", stored.eventFingerprint)
    }

    @Test
    fun unknownRowWithoutCapitalSummaryStaysUncertain() = runBlocking {
        val event = event(
            id = "ali-plain-unknown",
            direction = "UNKNOWN",
            amount = "66.00",
            status = "交易成功",
            quality = DataQuality.NEEDS_REVIEW,
            merchant = "演示商店（虚构）",
            transactionType = "商户消费",
            occurredAt = "2026-10-08 12:00:00",
        )
        insert(event)

        val personal = summary(SummaryMode.PERSONAL)
        assertReconciles(personal)
        assertEquals(0, personal.excludedCapitalTransferCount)
        assertEquals(1, personal.excludedUncertainCount)
        assertTrue(personal.currencies.isEmpty())
        assertEquals(ReviewExplainer.TITLE_NEEDS_REVIEW, transactions.explainReview(event.eventId).title)
    }

    @Test
    fun invalidCapitalRowsAreNeverReleasedAsCapital() = runBlocking {
        // 失败状态、无效日期、零金额、空币种：都不能因为摘要像本金就放行。
        val rows = listOf(
            row("cap-failed", status = "支付失败", amount = "100.00", transactionType = "朝朝宝转入"),
            row("cap-bad-date", status = "交易成功", amount = "100.00", transactionType = "朝朝宝转入", occurredAt = "2026-02-30"),
            row("cap-zero", status = "交易成功", amount = "0.00", transactionType = "朝朝宝转入"),
            row("cap-blank-currency", status = "交易成功", amount = "100.00", transactionType = "朝朝宝转入", currency = " "),
        )

        val personal = com.relos.personalfinance.data.TransactionSummaryCalculator.calculate(
            rows,
            excludeSelfTransfers = false,
        )
        assertEquals(0, personal.excludedCapitalTransferCount)
        assertEquals(4, personal.excludedUncertainCount)
        assertEquals(0, personal.includedCount)
        assertTrue(personal.currencies.isEmpty())
    }

    // ------------------------------------------------------ 退款与本人互转说明

    @Test
    fun refundPendingTitleAndConfirmedLinkExplanation() = runBlocking {
        val payment = event(
            id = "out-80",
            direction = "OUT",
            amount = "80.00",
            status = "交易成功",
            merchant = "演示商店（虚构）",
            occurredAt = "2026-10-01 12:00:00",
        )
        val refund = event(
            id = "refund-80",
            direction = "IN",
            amount = "80.00",
            status = "退款成功",
            eventType = "REFUND",
            merchant = "退款-演示商店（虚构）",
            occurredAt = "2026-10-02 12:00:00",
        )
        insert(payment, refund)

        val pending = transactions.explainReview(refund.eventId)
        assertEquals(ReviewExplainer.TITLE_REFUND_PENDING, pending.title)
        assertTrue(pending.reasons.any { it.contains("尚未匹配原消费") })

        reconciliation.confirm(LinkKind.REFUND, payment.eventId, refund.eventId)

        val linked = transactions.explainReview(refund.eventId)
        assertEquals(ReviewExplainer.TITLE_INFO, linked.title)
        assertTrue(
            "确认后要说明关联对象：${linked.reasons}",
            linked.reasons.any { it.contains("已确认退款关联") && it.contains("这笔是退款，原消费") },
        )
    }

    @Test
    fun selfTransferDecisionIsExplainedWithoutTouchingQuality() = runBlocking {
        val event = event(
            id = "self-1",
            direction = "OUT",
            amount = "100.00",
            status = "转账成功",
            merchant = "本人账户 示例用户",
            occurredAt = "2026-10-09 12:00:00",
        )
        insert(event)
        transactions.setSelfTransfer(event.eventId, SelfTransferDecision.SELF)

        val explanation = transactions.explainReview(event.eventId)
        assertTrue(explanation.reasons.any { it.contains("已标记本人账户互转") })
        assertEquals(
            DataQuality.AUTHORITATIVE_UNRECONCILED.name,
            db.dao().eventById(event.eventId)!!.quality,
        )
    }

    @Test
    fun missingEventReturnsExplanationInsteadOfThrowing() = runBlocking {
        val explanation = transactions.explainReview("does-not-exist")
        assertEquals(ReviewExplainer.TITLE_INFO, explanation.title)
        assertTrue(explanation.reasons.isNotEmpty())
    }

    // ---------------------------------------------------------------- 辅助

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

    private fun row(
        id: String,
        status: String,
        amount: String,
        transactionType: String,
        currency: String = "CNY",
        occurredAt: String = "2026-10-06 12:00:00",
    ) = com.relos.personalfinance.data.TransactionSummaryRow(
        eventId = id,
        providerId = ProviderKey.ALIPAY.name,
        amountDecimal = amount,
        currency = currency,
        direction = "UNKNOWN",
        status = status,
        eventType = "TRANSACTION",
        quality = DataQuality.NEEDS_REVIEW.name,
        occurredAtText = occurredAt,
        transactionType = transactionType,
    )

    private fun event(
        id: String,
        direction: String,
        amount: String,
        status: String = "交易成功",
        quality: DataQuality = DataQuality.AUTHORITATIVE_UNRECONCILED,
        eventType: String = "TRANSACTION",
        merchant: String = "",
        product: String = "",
        transactionType: String = "",
        note: String = "",
        nativeId: String? = null,
        occurredAt: String = "2026-10-05 12:00:00",
    ) = NormalizedEventEntity(
        eventId = id,
        providerId = ProviderKey.ALIPAY.name,
        accountId = "default-alipay",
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
        product = product,
        transactionType = transactionType,
        note = note,
        suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        categoryOrigin = CategoryOrigin.NONE,
    )

    private fun insert(vararg events: NormalizedEventEntity) = runBlocking {
        db.dao().insertEvents(events.toList())
    }
}
