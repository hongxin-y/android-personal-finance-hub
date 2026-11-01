package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.SelfTransferProjection
import com.relos.personalfinance.data.SelfTransferSource
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.TransactionSummaryRow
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
 * v0.8 验收：**朝朝宝转入/转出 = 本人账户互转**（自动 SELF 语义）。
 *
 * 覆盖用户要求与验收标准：
 * - 个人收支口径下朝朝宝转入/转出落进「本人互转排除桶」，**不是**资金划转桶；
 * - 资金流水口径仍按原始方向计入，一笔都不丢；
 * - 未勾选排除时退回 v0.7 的资金划转桶（不虚增收支）；
 * - 普通转账、朝朝宝手续费/收益**不被误判**成本人互转；
 * - 原始事件与 `event_transfers` 不被物理改写：自动语义只是读取时投影，
 *   用户仍可 `NOT_SELF` 否认或清除决定回到自动语义；
 * - 列表「只看本人互转」筛选与汇总使用同一套条件（条数一致）。
 *
 * 所有商户/金额均为**虚构合成数据**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V08ChaoChaoBaoSelfTransferTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var transactions: TransactionRepository

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        transactions = TransactionRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ------------------------------------------------------------- 纯函数判定

    @Test
    fun chaoChaoBaoTransferPhrasesAreAutomaticallySelfTransfers() {
        listOf("朝朝宝转入", "转入朝朝宝", "朝朝宝转出", "转出朝朝宝").forEach { text ->
            val status = SelfTransferProjection.of(transactionType = text, product = "", manualDecision = null)
            assertTrue("应识别为本人互转：$text", status.isSelf)
            assertEquals(SelfTransferSource.AUTO_CHAOCHAOBAO, status.source)
            assertTrue(status.isAutomaticOnly)
            assertTrue(status.label.orEmpty().contains("朝朝宝"))
        }
        // 拆分字段：商品「朝朝宝」+ 摘要「转出」。
        assertTrue(SelfTransferProjection.of("转出", "朝朝宝", null).isSelf)
        assertTrue(SelfTransferProjection.of("转入", "朝朝宝", null).isSelf)
    }

    @Test
    fun feeAndYieldSummariesStayRealIncomeAndExpense() {
        // 明确费用/收益摘要仍是真实收支：不能因为含「朝朝宝」就被当成本人互转。
        assertFalse(SelfTransferProjection.of("朝朝宝转出手续费", "", null).isSelf)
        assertFalse(SelfTransferProjection.of("朝朝宝收益", "", null).isSelf)
        assertFalse(SelfTransferProjection.of("基金分红", "", null).isSelf)
        // 「含手续费」只是补充说明，整体转出仍是本人互转。
        assertTrue(SelfTransferProjection.of("朝朝宝转出（含手续费）", "", null).isSelf)
    }

    @Test
    fun ordinaryTransfersAreNeverGuessedAsSelfTransfers() {
        // 普通「转账」「零钱提现」仍然只是动词，不能凭一个词推断账户归属。
        listOf("转账", "转账给张也", "零钱提现").forEach { text ->
            assertFalse("不应误判：$text", SelfTransferProjection.of(text, "", null).isSelf)
        }
        assertFalse(SelfTransferProjection.of("", "", null).isSelf)
        assertNull(SelfTransferProjection.of("", "", null).label)
    }

    @Test
    fun repaymentAndYuebaoTransfersAreSelfTransfersUnderTheDefaultRules() {
        // v0.13.19 口径变更（用户标准：「花呗的记录会在支付宝里出现，所以不算」）：
        //
        // 消费在下单时已经记过一次支出，之后的「信用卡还款 / 花呗还款 / 余额宝转入」
        // 都是把钱还回或搬进另一个账户，属于账户之间的移动，默认按本人互转排除。
        // 这些规则都能在「设置 → 自动分类规则」里关掉或改回支出。
        listOf("余额宝转入", "余额宝转出", "信用卡还款", "花呗还款", "美团月付还款", "借呗还款")
            .forEach { text ->
                assertTrue("默认应按本人互转处理：$text", SelfTransferProjection.of(text, "", null).isSelf)
            }
    }

    @Test
    fun manualDecisionAlwaysWinsAndCanDenyTheAutomaticSemantics() {
        val denied = SelfTransferProjection.of("朝朝宝转入", "", SelfTransferDecision.NOT_SELF.name)
        assertFalse(denied.isSelf)
        assertEquals(SelfTransferSource.MANUAL, denied.source)

        val confirmed = SelfTransferProjection.of("朝朝宝转入", "", SelfTransferDecision.SELF.name)
        assertTrue(confirmed.isSelf)
        assertEquals(SelfTransferSource.MANUAL, confirmed.source)
        // 未知值按「未决定」处理，自动语义仍然生效。
        assertTrue(SelfTransferProjection.of("朝朝宝转入", "", "SOME_UNKNOWN").isSelf)
    }

    @Test
    fun exclusionIsModeAwareAndSwitchAware() {
        val auto = SelfTransferProjection.of("朝朝宝转入", "", null)
        assertTrue(SelfTransferProjection.excludedFromSummary(auto, excludeSelfTransfers = true, mode = SummaryMode.PERSONAL))
        // 资金流水口径不排除：钱实际怎么流动要看得见。
        assertFalse(SelfTransferProjection.excludedFromSummary(auto, excludeSelfTransfers = true, mode = SummaryMode.CASH_FLOW))
        assertFalse(SelfTransferProjection.excludedFromSummary(auto, excludeSelfTransfers = false, mode = SummaryMode.PERSONAL))

        val manual = SelfTransferProjection.of("转账", "", SelfTransferDecision.SELF.name)
        assertTrue(SelfTransferProjection.excludedFromSummary(manual, true, SummaryMode.PERSONAL))
        assertTrue(SelfTransferProjection.excludedFromSummary(manual, true, SummaryMode.CASH_FLOW))
        assertFalse(SelfTransferProjection.excludedFromSummary(manual, false, SummaryMode.PERSONAL))
    }

    @Test
    fun calculatorBucketsChaoChaoBaoIntoTheSelfTransferBucketNotCapital() {
        val rows = listOf(
            row("chao-in", direction = "OUT", amount = "10000.00", transactionType = "朝朝宝转入", status = "未知", provider = ProviderKey.CMB),
            row("chao-out", direction = "IN", amount = "10000.00", transactionType = "朝朝宝转出", status = "未知", provider = ProviderKey.CMB),
            row("salary", direction = "IN", amount = "1000.00", merchant = "演示公司（虚构）"),
            row("food", direction = "OUT", amount = "100.00", merchant = "演示便利店（虚构）"),
        )

        val personal = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = true, mode = SummaryMode.PERSONAL)
        assertReconciles(personal)
        assertEquals(4, personal.matchingCount)
        assertEquals(2, personal.includedCount)
        assertEquals(2, personal.excludedSelfTransferCount)
        assertEquals(0, personal.excludedCapitalTransferCount)
        val cny = personal.currencies.single()
        assertEquals("1000.00", cny.incomeDecimal)
        assertEquals("100.00", cny.expenseDecimal)
        assertEquals("0.00", cny.capitalInDecimal)
        assertEquals("0.00", cny.capitalOutDecimal)

        // 资金流水：朝朝宝按原始方向计入，不丢。
        val cash = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = true, mode = SummaryMode.CASH_FLOW)
        assertReconciles(cash)
        assertEquals(4, cash.includedCount)
        assertEquals(0, cash.excludedSelfTransferCount)
        assertEquals(0, cash.excludedCapitalTransferCount)
        val cashCny = cash.currencies.single()
        assertEquals("11000.00", cashCny.incomeDecimal)
        assertEquals("10100.00", cashCny.expenseDecimal)

        // 未勾选排除：退回 v0.7 资金划转桶（个人收支不虚增）。
        val unchecked = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = false, mode = SummaryMode.PERSONAL)
        assertReconciles(unchecked)
        assertEquals(2, unchecked.excludedCapitalTransferCount)
        assertEquals(0, unchecked.excludedSelfTransferCount)
        assertEquals("10000.00", unchecked.currencies.single().capitalInDecimal)
        assertEquals("10000.00", unchecked.currencies.single().capitalOutDecimal)
    }

    @Test
    fun ordinaryTransferAndFeesStayCountedInPersonalTotals() {
        val rows = listOf(
            row("transfer", direction = "OUT", amount = "100.00", merchant = "张三", transactionType = "转账", status = "转账成功"),
            row("fee", direction = "OUT", amount = "1.00", transactionType = "朝朝宝转出手续费"),
            row("yield", direction = "IN", amount = "2.00", transactionType = "朝朝宝收益", status = "已收钱"),
        )
        val personal = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = true, mode = SummaryMode.PERSONAL)
        assertReconciles(personal)
        assertEquals(3, personal.includedCount)
        assertEquals(0, personal.excludedSelfTransferCount)
        assertEquals(0, personal.excludedCapitalTransferCount)
        assertEquals("2.00", personal.currencies.single().incomeDecimal)
        assertEquals("101.00", personal.currencies.single().expenseDecimal)
    }

    // --------------------------------------------------------- 数据库 / 投影层

    @Test
    fun summariesUseTheProjectionWithoutRewritingStoredRows() = runBlocking {
        insert(
            event("chao-in", direction = "OUT", amount = "10000.00", transactionType = "朝朝宝转入", status = "未知", provider = ProviderKey.CMB),
            event("chao-out", direction = "IN", amount = "10000.00", transactionType = "朝朝宝转出", status = "未知", provider = ProviderKey.CMB),
            event("salary", direction = "IN", amount = "1000.00", merchant = "演示公司（虚构）"),
        )

        val excluded = transactions.observeSummary(null, null, null, "", excludeSelfTransfers = true).first()
        assertReconciles(excluded)
        assertEquals(2, excluded.excludedSelfTransferCount)
        assertEquals(1, excluded.includedCount)
        assertEquals("1000.00", excluded.currencies.single().incomeDecimal)

        // 自动语义**不写** event_transfers：数据库里没有任何手动决定。
        assertEquals(0, db.dao().eventTransferCount())
        // 原始字段完全不变。
        val stored = db.dao().eventById("chao-in")!!
        assertEquals("OUT", stored.direction)
        assertEquals("10000.00", stored.amountDecimal)
        assertEquals("朝朝宝转入", stored.transactionType)
        assertEquals(DataQuality.AUTHORITATIVE_UNRECONCILED.name, stored.quality)
        // 列表里照常显示（排除只影响统计，不影响可见性）。
        val listed = transactions.observeTransactions(null, null, null, "", 50).first()
        assertEquals(3, listed.size)
        assertNull(listed.single { it.eventId == "chao-in" }.selfTransferDecision)
    }

    @Test
    fun userCanDenyAndThenUndoTheAutomaticSemantics() = runBlocking {
        insert(
            event("chao-in", direction = "OUT", amount = "10000.00", transactionType = "朝朝宝转入", status = "未知", provider = ProviderKey.CMB),
        )
        // 自动语义：勾选排除时个人收支不计入。
        assertEquals(1, transactions.observeSummary(null, null, null, "", true).first().excludedSelfTransferCount)

        // 用户否认：写 NOT_SELF，回到资金划转桶（真实本金移动，但不进本人互转桶）。
        transactions.setSelfTransfer("chao-in", SelfTransferDecision.NOT_SELF)
        val denied = transactions.observeSummary(null, null, null, "", true).first()
        assertEquals(0, denied.excludedSelfTransferCount)
        assertEquals(1, denied.excludedCapitalTransferCount)
        assertEquals("10000.00", denied.currencies.single().capitalOutDecimal)

        // 撤销决定：清除行后自动语义重新生效（用户可随时撤销，不必理解数据库）。
        transactions.setSelfTransfer("chao-in", null)
        val restored = transactions.observeSummary(null, null, null, "", true).first()
        assertEquals(1, restored.excludedSelfTransferCount)
        assertEquals(0, restored.excludedCapitalTransferCount)
        assertEquals(0, db.dao().eventTransferCount())
    }

    @Test
    fun selfTransferOnlyFilterUsesSqlAndStaysConsistentWithSummary() = runBlocking {
        insert(
            event("chao-in", direction = "OUT", amount = "10000.00", transactionType = "朝朝宝转入", status = "未知", provider = ProviderKey.CMB),
            event("manual-self", direction = "OUT", amount = "500.00", merchant = "演示零钱（虚构）", transactionType = "转账", status = "转账成功"),
            event("ordinary", direction = "OUT", amount = "30.00", merchant = "演示超市（虚构）"),
        )
        transactions.setSelfTransfer("manual-self", SelfTransferDecision.SELF)

        val listed = transactions.observeTransactions(null, null, null, "", 50, selfTransferOnly = true).first()
        val ids = listed.map { it.eventId }.toSet()
        assertEquals(setOf("chao-in", "manual-self"), ids)
        // 列表条数 = 条数计数 = 汇总 matchingCount（完全相同的 SQL 条件）。
        assertEquals(2, transactions.observeMatchingCount(null, null, null, "", selfTransferOnly = true).first())
        assertEquals(
            2,
            transactions.observeSummary(null, null, null, "", false, selfTransferOnly = true).first().matchingCount,
        )
        val selfSummary = transactions.observeSummary(null, null, null, "", false, selfTransferOnly = true).first()
        assertEquals(2, selfSummary.includedCount)
        assertEquals("10500.00", selfSummary.currencies.single().expenseDecimal)
        assertEquals("0.00", selfSummary.currencies.single().capitalOutDecimal)
        // 普通记录不会被本人互转筛选命中。
        assertFalse(ids.contains("ordinary"))
    }

    // ------------------------------------------------------------------ 辅助

    private fun row(
        id: String,
        direction: String,
        amount: String,
        currency: String = "CNY",
        status: String = "交易成功",
        provider: ProviderKey = ProviderKey.ALIPAY,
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
        eventType = "TRANSACTION",
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
        merchant = merchant,
        product = product,
        transactionType = transactionType,
    )

    private fun event(
        id: String,
        direction: String,
        amount: String,
        currency: String = "CNY",
        status: String = "交易成功",
        provider: ProviderKey = ProviderKey.ALIPAY,
        merchant: String = "",
        product: String = "",
        transactionType: String = "",
        occurredAt: String = "2026-10-05 12:00:00",
    ) = NormalizedEventEntity(
        eventId = id,
        providerId = provider.name,
        accountId = "default-${provider.name.lowercase()}",
        nativeId = null,
        eventFingerprint = "FP|$id",
        eventType = "TRANSACTION",
        direction = direction,
        amountDecimal = amount,
        currency = currency,
        occurredAtText = occurredAt,
        status = status,
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
        rawId = "raw-$id",
        merchant = merchant,
        product = product,
        transactionType = transactionType,
        note = "",
        suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        categoryOrigin = CategoryOrigin.NONE,
    )

    private fun insert(vararg events: NormalizedEventEntity) = runBlocking {
        db.dao().insertEvents(events.toList())
    }

    private fun assertReconciles(summary: com.relos.personalfinance.data.TransactionSummary) {
        assertEquals(
            "计数恒等式：$summary",
            summary.matchingCount,
            summary.includedCount + summary.excludedSelfTransferCount +
                summary.excludedUncertainCount + summary.excludedReconciledCount +
                summary.excludedCapitalTransferCount + summary.pendingRefundCount,
        )
    }
}
