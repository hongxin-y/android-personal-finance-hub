package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CapitalTransferRules
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.RefundLinkRow
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.TransactionSummaryRow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * v0.6 统计口径验收：**个人收支**（PERSONAL，默认）与**去重后资金流水**（CASH_FLOW）。
 *
 * 覆盖任务书 C 组的数据侧要求：
 * - 朝朝宝本金 10 笔进出各 10000 + 工资 1000 + 消费 100：个人口径 1000 / 100，
 *   而不是 101000 / 100100；现金口径完整显示本金；
 * - 普通转账、真实分红/收益不因关键词被排除；用户手动分类不改变本金识别；
 * - **费用/收益反例**（验收补充）：`基金赎回手续费`、`朝朝宝转出手续费`、`信用卡还款手续费`
 *   等明确费用摘要仍是真实支出；独立收益摘要（朝朝宝收益/基金分红）仍是真实收入；
 *   本金与收益未拆分的整体赎回仍按本金单列（备注写「含收益」「含手续费」都不改变性质）；
 *   拆分字段（商品「余额宝」+ 摘要「转入」）仍能识别为本金；
 * - 已确认退款按净支出（个人），现金口径保留「消费 OUT 100 / 退款 IN 20」；
 * - 未匹配但明确退款线索的入账进 pendingRefund（不再当收入），方向 UNKNOWN 仍待复核；
 * - 零计入但有排除记录的币种也要有解释金额；
 * - 计数恒等式：matching = included + self + uncertain + reconciled + capital + pendingRefund。
 *
 * 全部数据都是**虚构合成数据**，不对应任何真实账单。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V06SummaryModeTest {
    @Test fun wholeRedemptionSummaryCanContainUnsplitYieldWithoutBecomingEntireIncome() {
        assertNotNull(CapitalTransferRules.reasonForSummary("基金赎回（含收益）", ""))
        assertNotNull(CapitalTransferRules.reasonForSummary("余额宝转出（含手续费）", ""))
        assertNotNull(CapitalTransferRules.reasonForSummary("理财赎回本金及收益", ""))
        assertNull(CapitalTransferRules.reasonForSummary("基金赎回手续费（含税）", ""))
    }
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

    // ------------------------------------------------- 本金循环不虚增个人收支

    @Test
    fun capitalLoopDoesNotInflatePersonalTotals() = runBlocking {
        val capital = ArrayList<NormalizedEventEntity>()
        for (index in 1..10) {
            capital += event(
                id = "capital-in-$index",
                provider = ProviderKey.CMB,
                direction = "IN",
                amount = "10000.00",
                status = "未知",
                merchant = "演示理财账户（虚构）",
                transactionType = "朝朝宝转出",
                occurredAt = "2026-10-${(index * 2).toString().padStart(2, '0')}",
            )
            capital += event(
                id = "capital-out-$index",
                provider = ProviderKey.CMB,
                direction = "OUT",
                amount = "10000.00",
                status = "未知",
                merchant = "演示理财账户（虚构）",
                transactionType = "朝朝宝转入",
                occurredAt = "2026-10-${(index * 2 - 1).toString().padStart(2, '0')}",
            )
        }
        insert(capital)
        insert(
            event(
                id = "salary",
                provider = ProviderKey.ALIPAY,
                direction = "IN",
                amount = "1000.00",
                merchant = "演示公司（虚构）",
                status = "交易成功",
                occurredAt = "2026-10-11 09:00:00",
            ),
            event(
                id = "food",
                provider = ProviderKey.ALIPAY,
                direction = "OUT",
                amount = "100.00",
                merchant = "演示便利店（虚构）",
                status = "交易成功",
                occurredAt = "2026-10-12 12:00:00",
            ),
        )

        val personal = summary(SummaryMode.PERSONAL)
        assertReconciles(personal)
        assertEquals(22, personal.matchingCount)
        assertEquals(2, personal.includedCount)
        assertEquals(20, personal.excludedCapitalTransferCount)
        assertEquals("1000.00", personal.currencies.single().incomeDecimal)
        assertEquals("100.00", personal.currencies.single().expenseDecimal)
        assertEquals("100000.00", personal.currencies.single().capitalInDecimal)
        assertEquals("100000.00", personal.currencies.single().capitalOutDecimal)

        // 现金口径：本金按原始方向完整显示，不是 0。
        val cash = summary(SummaryMode.CASH_FLOW)
        assertReconciles(cash)
        assertEquals(22, cash.matchingCount)
        assertEquals(22, cash.includedCount)
        assertEquals(0, cash.excludedCapitalTransferCount)
        val cashCny = cash.currencies.single()
        assertEquals("101000.00", cashCny.incomeDecimal)
        assertEquals("100100.00", cashCny.expenseDecimal)
        assertEquals("0.00", cashCny.capitalInDecimal)
        assertEquals("0.00", cashCny.capitalOutDecimal)
    }

    @Test
    fun ordinaryTransferAndRealIncomeAreNotCapital() {
        val rows = listOf(
            row("transfer", direction = "OUT", amount = "100.00", merchant = "张三", transactionType = "转账", status = "转账成功"),
            row("dividend", direction = "IN", amount = "1000.00", merchant = "演示基金（虚构）", product = "基金分红", status = "已收钱"),
            row("yield", direction = "IN", amount = "0.05", merchant = "朝朝宝收益", status = "已收钱"),
            row("capital", direction = "OUT", amount = "10000.00", merchant = "演示理财账户（虚构）", transactionType = "朝朝宝转入", status = "未知", provider = ProviderKey.CMB),
        )

        val personal = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = false)
        assertReconciles(personal)
        // 前三条都是真实收支；只有最后一条是本金额划转。
        assertEquals(3, personal.includedCount)
        assertEquals(1, personal.excludedCapitalTransferCount)
        val cny = personal.currencies.single()
        assertEquals("1000.05", cny.incomeDecimal)
        assertEquals("100.00", cny.expenseDecimal)
        assertEquals("10000.00", cny.capitalOutDecimal)
        assertEquals("0.00", cny.capitalInDecimal)
    }

    @Test
    fun manualCategoryDoesNotChangeCapitalRecognition() = runBlocking {
        val capital = event(
            id = "capital-manual",
            provider = ProviderKey.CMB,
            direction = "OUT",
            amount = "5000.00",
            status = "未知",
            merchant = "演示理财账户（虚构）",
            transactionType = "朝朝宝转入",
            occurredAt = "2026-10-03",
        )
        insert(capital)
        // 用户手动把用途改成餐饮：本金识别只读账单原文，不能被用途分类改写。
        transactions.setCategory(capital.eventId, TransactionCategory.FOOD)

        val personal = summary(SummaryMode.PERSONAL)
        assertEquals(1, personal.excludedCapitalTransferCount)
        assertEquals(0, personal.includedCount)
        assertEquals("5000.00", personal.currencies.single().capitalOutDecimal)
        assertEquals("0.00", personal.currencies.single().expenseDecimal)
        // 手动分类本身仍然生效（互不影响）。
        val listed = transactions.observeTransactions(null, null, null, "", 50).first()
        assertEquals(TransactionCategory.FOOD.name, listed.single().effectiveCategory)
    }

    @Test
    fun selfTransferExclusionStillWinsInBothModes() = runBlocking {
        val capital = event(
            id = "capital-self",
            provider = ProviderKey.CMB,
            direction = "OUT",
            amount = "3000.00",
            status = "未知",
            merchant = "演示理财账户（虚构）",
            transactionType = "朝朝宝转入",
            occurredAt = "2026-10-04",
        )
        insert(capital)
        transactions.setSelfTransfer(capital.eventId, SelfTransferDecision.SELF)

        listOf(SummaryMode.PERSONAL, SummaryMode.CASH_FLOW).forEach { mode ->
            val excluded = summary(mode, excludeSelfTransfers = true)
            assertReconciles(excluded)
            assertEquals(1, excluded.excludedSelfTransferCount)
            assertEquals(0, excluded.includedCount)
            assertEquals(0, excluded.excludedCapitalTransferCount)
            assertTrue(excluded.currencies.isEmpty())

            val included = summary(mode, excludeSelfTransfers = false)
            assertEquals(0, included.excludedSelfTransferCount)
        }
        // 未勾选排除时：个人口径仍是本金，现金口径计入流水。
        assertEquals(1, summary(SummaryMode.PERSONAL, excludeSelfTransfers = false).excludedCapitalTransferCount)
        assertEquals(1, summary(SummaryMode.CASH_FLOW, excludeSelfTransfers = false).includedCount)
    }

    // --------------------------------------------------- 退款：净支出 vs 原方向

    @Test
    fun confirmedRefundKeepsOriginalDirectionsInCashFlow() = runBlocking {
        val parent = event(
            id = "out-1",
            provider = ProviderKey.ALIPAY,
            direction = "OUT",
            amount = "100.00",
            status = "交易成功",
            merchant = "演示商店（虚构）",
            occurredAt = "2026-10-01 12:00:00",
        )
        val refund = event(
            id = "refund-1",
            provider = ProviderKey.ALIPAY,
            direction = "IN",
            amount = "20.00",
            status = "退款成功",
            eventType = "REFUND",
            merchant = "退款-演示商店（虚构）",
            occurredAt = "2026-10-02 12:00:00",
        )
        insert(parent, refund)
        reconciliation.confirm(LinkKind.REFUND, parent.eventId, refund.eventId)

        val personal = summary(SummaryMode.PERSONAL)
        assertReconciles(personal)
        assertEquals(1, personal.includedCount)
        assertEquals(1, personal.excludedReconciledCount)
        assertEquals("80.00", personal.currencies.single().expenseDecimal)
        assertEquals("0.00", personal.currencies.single().incomeDecimal)
        assertEquals("20.00", personal.currencies.single().refundOffsetDecimal)

        // 现金口径：保留消费 OUT 100 与退款 IN 20，不显示净 OUT 80。
        val cash = summary(SummaryMode.CASH_FLOW)
        assertReconciles(cash)
        assertEquals(2, cash.includedCount)
        assertEquals(0, cash.excludedReconciledCount)
        val cashCny = cash.currencies.single()
        assertEquals("100.00", cashCny.expenseDecimal)
        assertEquals("20.00", cashCny.incomeDecimal)
        assertEquals("0.00", cashCny.refundOffsetDecimal)
    }

    @Test
    fun unmatchedRefundIsPendingAndUnknownRefundStaysUncertain() {
        val rows = listOf(
            // 明确退款线索的入账：不再当普通收入。
            row("refund-in", direction = "IN", status = "退款成功", eventType = "REFUND", amount = "80.00", merchant = "退款-演示商店（虚构）"),
            // 支付宝把退款记成不计收支：方向 UNKNOWN + 待复核，不能直接算收入。
            row(
                "refund-unknown",
                direction = "UNKNOWN",
                status = "交易成功",
                quality = DataQuality.NEEDS_REVIEW,
                amount = "80.00",
                merchant = "退款-演示商店（虚构）",
            ),
            // 普通收入仍然是收入。
            row("salary", direction = "IN", status = "已收钱", amount = "1000.00", merchant = "演示公司（虚构）"),
        )

        val personal = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = false)
        assertReconciles(personal)
        assertEquals(1, personal.includedCount)
        assertEquals(1, personal.pendingRefundCount)
        assertEquals(1, personal.excludedUncertainCount)
        val cny = personal.currencies.single()
        assertEquals("1000.00", cny.incomeDecimal)
        assertEquals("80.00", cny.pendingRefundDecimal)

        // 现金口径：明确退款入账按原始方向计入流水，pendingRefund 桶为 0。
        val cash = TransactionSummaryCalculator.calculate(
            rows,
            excludeSelfTransfers = false,
            mode = SummaryMode.CASH_FLOW,
        )
        assertReconciles(cash)
        assertEquals(2, cash.includedCount)
        assertEquals(0, cash.pendingRefundCount)
        assertEquals("1080.00", cash.currencies.single().incomeDecimal)
        assertEquals("0.00", cash.currencies.single().pendingRefundDecimal)
    }

    @Test
    fun currencyExplanationVisibleEvenWhenNothingIncluded() {
        val rows = listOf(
            row("capital-in", direction = "IN", amount = "10000.00", merchant = "演示理财账户（虚构）", transactionType = "朝朝宝转出", status = "未知", provider = ProviderKey.CMB),
            row("pending-usd", direction = "IN", amount = "50.00", currency = "USD", status = "退款成功", eventType = "REFUND", merchant = "退款-Demo Store"),
        )

        val personal = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = false)
        assertReconciles(personal)
        assertEquals(0, personal.includedCount)
        assertEquals(2, personal.currencies.size)
        val cny = personal.currencies.single { it.currency == "CNY" }
        assertEquals(0, cny.includedCount)
        assertEquals("10000.00", cny.capitalInDecimal)
        assertEquals("0.00", cny.incomeDecimal)
        val usd = personal.currencies.single { it.currency == "USD" }
        assertEquals(0, usd.includedCount)
        assertEquals("50.00", usd.pendingRefundDecimal)
        assertEquals("0.00", usd.incomeDecimal)
    }

    @Test
    fun calculatorKeepsDefaultPersonalModeAndTrailingLambda() {
        val rows = listOf(
            row("capital", direction = "OUT", amount = "100.00", merchant = "演示理财账户（虚构）", transactionType = "朝朝宝转入", status = "未知", provider = ProviderKey.CMB),
        )
        var checks = 0
        // 既有源码调用形式（尾随 lambda = 取消钩子）必须继续编译并按 PERSONAL 口径计算。
        val summary = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = false, checkCancellation = { checks++ })
        assertTrue(checks >= 1)
        assertEquals(1, summary.excludedCapitalTransferCount)
        assertEquals(0, summary.includedCount)
    }

    // ------------------------------- 费用/收益摘要：含本金动作词也不算本金

    /**
     * 反例：`基金赎回手续费`、`朝朝宝转出手续费`、`信用卡还款手续费` 都包含本金动作词，
     * 但它们**是费用**（真实支出）。只做 contains 会把它们排除，让支出凭空变小。
     */
    @Test
    fun feeSummariesAreNotCapitalAndStayRealExpenses() {
        val rows = listOf(
            row(
                "fee-fund-redeem",
                direction = "OUT",
                amount = "5.00",
                status = "支付成功",
                transactionType = "基金赎回手续费",
            ),
            row(
                "fee-capital-out",
                direction = "OUT",
                amount = "2.00",
                status = "支付成功",
                transactionType = "朝朝宝转出手续费",
            ),
            row(
                "fee-card-repay",
                direction = "OUT",
                amount = "3.00",
                status = "支付成功",
                transactionType = "信用卡还款手续费",
            ),
            // 费用写在商品说明里、动作写在摘要里：同样是费用。
            row(
                "fee-split",
                direction = "OUT",
                amount = "1.00",
                status = "支付成功",
                transactionType = "基金赎回",
                product = "赎回手续费",
            ),
        )
        rows.forEach { row ->
            assertTrue("明确费用摘要不得当本金：$row", !CapitalTransferRules.isCapitalTransfer(row))
        }

        val personal = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = false)
        assertReconciles(personal)
        assertEquals(0, personal.excludedCapitalTransferCount)
        assertEquals(4, personal.includedCount)
        val cny = personal.currencies.single()
        assertEquals("11.00", cny.expenseDecimal)
        assertEquals("0.00", cny.capitalOutDecimal)
    }

    /** 反例：独立明确的收益摘要（含「朝朝宝」「基金」等产品名）是真实收入。 */
    @Test
    fun incomeSummariesAreNotCapitalAndStayRealIncome() {
        val rows = listOf(
            row("yield-capital", direction = "IN", amount = "1.23", status = "已收钱", transactionType = "朝朝宝收益"),
            row("dividend-fund", direction = "IN", amount = "50.00", status = "已收钱", transactionType = "基金分红"),
            row("yield-wealth", direction = "IN", amount = "20.00", status = "已收钱", transactionType = "理财收益"),
        )
        rows.forEach { row ->
            assertTrue("独立收益摘要不得当本金：$row", !CapitalTransferRules.isCapitalTransfer(row))
        }

        val personal = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = false)
        assertReconciles(personal)
        assertEquals(0, personal.excludedCapitalTransferCount)
        assertEquals(3, personal.includedCount)
        val cny = personal.currencies.single()
        assertEquals("71.23", cny.incomeDecimal)
        assertEquals("0.00", cny.capitalInDecimal)
    }

    /**
     * 整体赎回（本金+收益未拆分）仍单列本金；备注写「含手续费」「含收益」都不改变性质
     * —— 备注不是结构化摘要，不能把整笔本金反判成消费或收入。
     */
    @Test
    fun wholeRedemptionStaysCapitalEvenWhenNoteMentionsFeeOrYield() = runBlocking {
        val redemption = event(
            id = "redeem-unsplit",
            provider = ProviderKey.ALIPAY,
            direction = "IN",
            amount = "10000.00",
            status = "交易成功",
            transactionType = "朝朝宝赎回",
            note = "含收益 3.20 元，未拆分",
            occurredAt = "2026-10-05 12:00:00",
        )
        val withFeeNote = event(
            id = "transfer-out-fee-note",
            provider = ProviderKey.ALIPAY,
            direction = "IN",
            amount = "500.00",
            status = "交易成功",
            transactionType = "余额宝转出",
            note = "含手续费 1.00 元已扣",
            occurredAt = "2026-10-06 12:00:00",
        )
        insert(redemption, withFeeNote)

        // 备注完全不参与判定：只写备注的文本不应构成本金，也不应推翻本金。
        assertNull(CapitalTransferRules.reasonForSummary(transactionType = "", product = "", note = "朝朝宝转入"))
        assertNotNull(CapitalTransferRules.reasonForSummary(transactionType = "朝朝宝转入", product = "", note = "含手续费"))

        val personal = summary(SummaryMode.PERSONAL)
        assertReconciles(personal)
        assertEquals(2, personal.excludedCapitalTransferCount)
        assertEquals(0, personal.includedCount)
        val cny = personal.currencies.single()
        assertEquals("10500.00", cny.capitalInDecimal)
        assertEquals("0.00", cny.incomeDecimal)
        assertEquals("0.00", cny.expenseDecimal)
    }

    /** 拆分字段：商品是本金产品 + 摘要/交易类型是动作词，仍然识别为本金。 */
    @Test
    fun splitProductAndActionFieldsAreRecognizedAsCapital() {
        val rows = listOf(
            row("split-in", direction = "IN", amount = "1000.00", status = "交易成功", product = "余额宝", transactionType = "转入"),
            row("split-out", direction = "OUT", amount = "1000.00", status = "交易成功", product = "朝朝宝", transactionType = "转出"),
            // 产品名 + 收益词（不是动作词）：是收益，不是本金。
            row("split-yield", direction = "IN", amount = "10.00", status = "交易成功", product = "基金", transactionType = "分红"),
        )

        val personal = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = false)
        assertReconciles(personal)
        assertEquals(2, personal.excludedCapitalTransferCount)
        assertEquals(1, personal.includedCount)
        val cny = personal.currencies.single()
        assertEquals("1000.00", cny.capitalInDecimal)
        assertEquals("1000.00", cny.capitalOutDecimal)
        assertEquals("10.00", cny.incomeDecimal)
    }

    // -------------------------------------------------------------- 辅助

    private suspend fun summary(
        mode: SummaryMode,
        excludeSelfTransfers: Boolean = false,
    ): TransactionSummary =
        transactions.observeSummary(null, null, null, "", excludeSelfTransfers, mode).first()

    private fun assertReconciles(summary: TransactionSummary) {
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
        direction: String,
        amount: String = "10.00",
        currency: String = "CNY",
        status: String = "交易成功",
        provider: ProviderKey = ProviderKey.ALIPAY,
        quality: DataQuality = DataQuality.AUTHORITATIVE_UNRECONCILED,
        eventType: String = "TRANSACTION",
        merchant: String = "",
        product: String = "",
        transactionType: String = "",
    ) = TransactionSummaryRow(
        eventId = id,
        providerId = provider.name,
        amountDecimal = amount,
        currency = currency,
        direction = direction,
        status = status,
        eventType = eventType,
        quality = quality.name,
        merchant = merchant,
        product = product,
        transactionType = transactionType,
    )

    private fun event(
        id: String,
        provider: ProviderKey,
        direction: String,
        amount: String,
        currency: String = "CNY",
        status: String = "交易成功",
        eventType: String = "TRANSACTION",
        quality: DataQuality = DataQuality.AUTHORITATIVE_UNRECONCILED,
        merchant: String = "",
        product: String = "",
        transactionType: String = "",
        note: String = "",
        occurredAt: String = "2026-10-05 12:00:00",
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
        product = product,
        transactionType = transactionType,
        note = note,
        suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        categoryOrigin = CategoryOrigin.NONE,
    )

    private fun insert(vararg events: NormalizedEventEntity) = runBlocking {
        db.dao().insertEvents(events.toList())
    }

    private fun insert(events: List<NormalizedEventEntity>) = runBlocking {
        db.dao().insertEvents(events)
    }

    @Suppress("unused")
    private fun refundRow(
        linkId: String,
        primary: String,
        secondary: String,
        amount: String,
        currency: String = "CNY",
    ) = RefundLinkRow(linkId, primary, secondary, amount, currency)
}
