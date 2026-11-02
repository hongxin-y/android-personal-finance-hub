package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.TransactionSummaryRow
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * v0.4「流水汇总 / 按导入记录统计，未对账」数据契约测试（真实 SQLite / Robolectric API 34）。
 *
 * 覆盖：计数恒等式、勾选「排除本人账户互转」只排除**用户手动确认**的记录、
 * 普通转账给他人仍按方向计入、汇总覆盖全部匹配（不受 200/2000 展示上限影响）、
 * BigDecimal 精确小数、币种分别合计（无汇率/无跨币种总额）、
 * 状态/方向/质量边界、筛选语义与列表一致、标记变化同时刷新列表与汇总。
 *
 * 所有账单样本均为**虚构**合成数据。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TransactionSummaryTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var sourceDirectory: File
    private lateinit var importer: ImportRepository
    private lateinit var transactions: TransactionRepository
    private var now = 1_700_000_000_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        sourceDirectory = File(context.cacheDir, "v04-summary-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        transactions = TransactionRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
        sourceDirectory.deleteRecursively()
    }

    // ------------------------------------------------------- 勾选排除的精确差异

    @Test
    fun checkboxOnlyExcludesConfirmedSelfTransfersAndCountsReconcile() = runBlocking {
        insert(ownAccountOut)          // A 本人账户线索，未确认
        insert(ordinaryTransferOut)    // B 普通转账给他人
        insert(income5000)             // C 收入
        insert(expense32)              // D 支出
        insert(failed20)               // E 失败
        insert(pending10)              // F 处理中

        val before = summary(excludeSelfTransfers = false)
        assertReconciles(before)
        assertEquals(6, before.matchingCount)
        assertEquals(4, before.includedCount)
        assertEquals(0, before.excludedSelfTransferCount)
        assertEquals(2, before.excludedUncertainCount)
        assertEquals(listOf(currency("CNY", income = "5000.00", expense = "232.00", count = 4)), before.currencies)

        // 勾选排除，但还没有任何确认：金额/条数完全不变（提示不是证据）。
        val uncheckedFirst = summary(excludeSelfTransfers = true)
        assertEquals(before, uncheckedFirst)

        // 用户确认 A 是本人互转、明确否认 B。
        transactions.setSelfTransfer(ownAccountOut.eventId, SelfTransferDecision.SELF)
        transactions.setSelfTransfer(ordinaryTransferOut.eventId, SelfTransferDecision.NOT_SELF)

        val excluded = summary(excludeSelfTransfers = true)
        assertReconciles(excluded)
        assertEquals(6, excluded.matchingCount)
        assertEquals(3, excluded.includedCount)
        assertEquals(1, excluded.excludedSelfTransferCount)
        assertEquals(2, excluded.excludedUncertainCount)
        // 支出从 232.00 精确减少 100.00（只少了那一笔本人互转），收入不变。
        assertEquals(listOf(currency("CNY", income = "5000.00", expense = "132.00", count = 3)), excluded.currencies)

        // 取消勾选：回到全部流水口径，决定本身不改变金额。
        val unexcluded = summary(excludeSelfTransfers = false)
        assertEquals(before, unexcluded)

        // 清除决定：即使勾选也恢复计入。
        transactions.setSelfTransfer(ownAccountOut.eventId, null)
        assertEquals(before, summary(excludeSelfTransfers = true))
    }

    @Test
    fun ordinaryTransferToAnotherPersonIsNeverExcluded() = runBlocking {
        insert(ordinaryTransferOut)
        // 普通转账：没有本人账户线索。
        val event = list().single()
        assertNull(com.relos.personalfinance.data.SelfTransferRules.suggestion(event))

        transactions.setSelfTransfer(ordinaryTransferOut.eventId, SelfTransferDecision.NOT_SELF)

        val excluded = summary(excludeSelfTransfers = true)
        assertEquals(1, excluded.matchingCount)
        assertEquals(1, excluded.includedCount)
        assertEquals(0, excluded.excludedSelfTransferCount)
        assertEquals("100.00", excluded.currencies.single().expenseDecimal)
    }

    @Test
    fun hintedButUnconfirmedRecordIsIncludedEvenWhenCheckboxIsOn() = runBlocking {
        insert(ownAccountOut)
        val event = list().single()
        assertTrue(com.relos.personalfinance.data.SelfTransferRules.suggestion(event)!!.isNotEmpty())

        val withCheckbox = summary(excludeSelfTransfers = true)

        assertEquals(1, withCheckbox.matchingCount)
        assertEquals(1, withCheckbox.includedCount)
        assertEquals(0, withCheckbox.excludedSelfTransferCount)
        assertEquals(0, withCheckbox.excludedUncertainCount)
        assertEquals("100.00", withCheckbox.currencies.single().expenseDecimal)
        // 提示本身没有写库。
        assertEquals(0, db.dao().eventTransferCount())
    }

    // ------------------------------------------------------ 全量覆盖 / 展示上限

    @Test
    fun summaryCoversAllMatchesBeyondTheListCap() = runBlocking {
        importCsv(bulkCsv(rows = 250))
        assertEquals(250, db.dao().eventCount())

        // 列表仍然只展示 200 条（既有展示契约不变）。
        assertEquals(200, db.dao().transactionsFlow(null, null, null, "", 200).first().size)

        val summary = summary(excludeSelfTransfers = false)
        assertEquals(250, summary.matchingCount)
        assertEquals(250, summary.includedCount)
        assertEquals("250.00", summary.currencies.single().expenseDecimal)

        // 超过展示上限的记录同样可以确认并排除：3 条 x 1.00。
        val ids = list(limit = 250).take(3).map { it.eventId }
        ids.forEach { transactions.setSelfTransfer(it, SelfTransferDecision.SELF) }

        val excluded = summary(excludeSelfTransfers = true)
        assertReconciles(excluded)
        assertEquals(250, excluded.matchingCount)
        assertEquals(247, excluded.includedCount)
        assertEquals(3, excluded.excludedSelfTransferCount)
        assertEquals("247.00", excluded.currencies.single().expenseDecimal)
    }

    // ------------------------------------------------------------ 精确小数

    @Test
    fun decimalSumsAreExactAndNeverBinaryFloatingPoint() = runBlocking {
        // 0.1 + 0.2 在 Double 下是 0.30000000000000004；这里必须是精确的 0.30。
        insert(simple("d-1", amount = "0.10", direction = "OUT"))
        insert(simple("d-2", amount = "0.20", direction = "OUT"))
        // 多次累加也不能漂移。
        (1..10).forEach { insert(simple("d-cents-$it", amount = "0.10", direction = "OUT")) }
        insert(simple("d-3", amount = "12.35", direction = "OUT"))
        insert(simple("d-4", amount = "0.65", direction = "IN"))

        val summary = summary(excludeSelfTransfers = false)
        val cny = summary.currencies.single()
        // 0.10 + 0.20 + 10 x 0.10 + 12.35 = 13.65（Double 累加会得到 13.650000000000002）。
        assertEquals("13.65", cny.expenseDecimal)
        assertEquals("0.65", cny.incomeDecimal)
        // 13 笔支出 + 1 笔收入 = 14 条计入（按币种统计）。
        assertEquals(14, cny.includedCount)
    }

    @Test
    fun currenciesAreSummedSeparatelyWithoutAnyCrossCurrencyTotal() = runBlocking {
        insert(simple("m-1", amount = "100.00", direction = "IN", currency = "CNY"))
        insert(simple("m-2", amount = "30.00", direction = "OUT", currency = "CNY"))
        insert(simple("m-3", amount = "50.00", direction = "IN", currency = "USD"))

        val summary = summary(excludeSelfTransfers = false)

        assertEquals(3, summary.matchingCount)
        assertEquals(
            listOf(
                currency("CNY", income = "100.00", expense = "30.00", count = 2),
                currency("USD", income = "50.00", expense = "0.00", count = 1),
            ),
            summary.currencies,
        )
        // 没有跨币种合计：不存在 150.00 这种数字。
        assertTrue(summary.currencies.none { it.incomeDecimal == "150.00" })
    }

    // ------------------------------------------------- 状态 / 方向 / 质量边界

    /**
     * 纯计算器边界矩阵：每条都只进一个桶，且计数恒等式成立。
     *
     * 唯一「无状态也算已发生」的例外是招商银行没有状态列时解析器写出的「未知」，
     * 这里与报告里都显式记录；其它平台的「未知」/空状态一律不可信。
     */
    @Test
    fun statusDirectionAndQualityEdgeCasesLandInUncertainBucket() {
        val counted = listOf(
            row("ok-1", "支付成功"),
            row("ok-2", "交易成功"),
            row("ok-3", "已收钱", direction = "IN"),
            row("ok-4", "对方已收钱", direction = "IN"),
            row("ok-5", "收款成功", direction = "IN"),
            row("ok-6", "转账成功"),
            row("ok-7", "充值成功"),
            row("ok-8", "提现成功"),
            row("ok-9", "成功"),
            row("ok-10", "已完成"),
            // 招行无状态列 -> 「未知」，方向/金额有效：按已发生的银行流水计入（显式例外）。
            row("cmb-absent-status", "未知", provider = ProviderKey.CMB),
        )
        // v0.6：未匹配但明确退款线索的入账不再当普通收入，进 pendingRefund 桶。
        val pendingRefundRows = listOf(
            row("refund-in", "退款成功", direction = "IN", eventType = "REFUND"),
            // 已全额退款是已完成退款入账状态：不计普通收入，但应进入待匹配退款桶。
            row("refund-full-status", "已全额退款", direction = "IN", eventType = "REFUND"),
        )
        val uncertain = listOf(
            // 白名单之外「含成功」的措辞都不是资金已完成的证据。
            row("bad-submit", "提交成功"),
            row("bad-apply", "申请成功"),
            row("bad-accept", "受理成功"),
            row("bad-not-success", "不成功"),
            row("bad-rate-unknown", "成功率未知"),
            row("bad-partial", "部分成功"),
            row("bad-failed", "支付失败"),
            row("bad-closed", "已关闭"),
            row("bad-cancelled", "已取消"),
            row("bad-revoked", "已撤销"),
            row("bad-pending", "处理中"),
            row("bad-waiting", "待付款"),
            row("bad-blank-status", ""),
            // 「未知」例外只对招行成立。
            row("bad-unknown-wechat", "未知"),
            row("bad-blank-cmb", "", provider = ProviderKey.CMB),
            row("bad-needs-review", "支付成功", quality = DataQuality.NEEDS_REVIEW),
            row("bad-unknown-direction", "支付成功", direction = "UNKNOWN"),
            row("bad-nonnumeric", "支付成功", amount = "abc"),
            row("bad-negative", "支付成功", amount = "-5.00"),
            row("bad-zero", "支付成功", amount = "0.00"),
            row("bad-currency", "支付成功", currency = " "),
            // 出账方向提到退款 / REFUND 但没有可靠入账语义：不重新解释成收入。
            row("bad-refund-out", "退款成功", direction = "OUT"),
            row("bad-refund-type-out", "成功", direction = "OUT", eventType = "REFUND"),
            row("bad-refund-partial", "部分退款成功", direction = "IN", eventType = "REFUND"),
        )

        val summary = TransactionSummaryCalculator.calculate(
            (counted + pendingRefundRows + uncertain).shuffled(java.util.Random(7)),
            excludeSelfTransfers = true,
        )

        assertEquals(counted.size + pendingRefundRows.size + uncertain.size, summary.matchingCount)
        assertEquals(counted.size, summary.includedCount)
        assertEquals(0, summary.excludedSelfTransferCount)
        assertEquals(uncertain.size, summary.excludedUncertainCount)
        assertEquals(pendingRefundRows.size, summary.pendingRefundCount)
        assertEquals(0, summary.excludedCapitalTransferCount)
        assertEquals(
            summary.matchingCount,
            summary.includedCount + summary.excludedSelfTransferCount + summary.excludedUncertainCount +
                summary.excludedReconciledCount + summary.excludedCapitalTransferCount +
                summary.pendingRefundCount,
        )
        // 收入 3 x 10.00（退款入账不再算收入）；支出 8 x 10.00（含招行「未知」那一笔）；
        // 未匹配退款 2 x 10.00 只出现在 pendingRefund 解释金额里。
        assertEquals(
            listOf(
                currency("CNY", income = "30.00", expense = "80.00", count = counted.size)
                    .copy(pendingRefundDecimal = "20.00"),
            ),
            summary.currencies,
        )
    }

    @Test
    fun decimalAdditionIsExactInThePureCalculator() {
        val summary = TransactionSummaryCalculator.calculate(
            listOf(
                row("a", "支付成功", amount = "0.10"),
                row("b", "支付成功", amount = "0.20"),
                row("c", "支付成功", amount = "0.10", direction = "IN"),
            ),
            excludeSelfTransfers = false,
        )

        assertEquals("0.30", summary.currencies.single().expenseDecimal)
        assertEquals("0.10", summary.currencies.single().incomeDecimal)
    }

    @Test
    fun reviewPendingRowsAreCountedButNeverSilentlyTreatedAsPosted() {
        // spec §3.3 / §6：交易关闭且无资金证据 = 待核对，既不独占 0 贡献，也不能凭空算成已入账。
        val summary = TransactionSummaryCalculator.calculate(
            listOf(
                row("posted", "支付成功", amount = "12.00"),
                row("closed", "交易关闭", amount = "99.00"),
            ),
            excludeSelfTransfers = false,
        )

        assertEquals(1, summary.needsReviewCount)
        assertEquals(0, summary.notPostedCount)
        assertEquals("12.00", summary.currencies.single().expenseDecimal)
    }

    @Test
    fun userConfirmedMissingRowsContributeZeroAndAreCountedSeparately() {
        // 用户确认没有发生（INVALID + 人工来源）→ 0 贡献，且单独计入 notPosted，不是待核对。
        val summary = TransactionSummaryCalculator.calculate(
            listOf(
                row("posted", "支付成功", amount = "12.00"),
                row(
                    "cancelled",
                    "交易关闭",
                    amount = "2596.52",
                    validityDecision = com.relos.personalfinance.data.InvalidTransactionDecision.INVALID.name,
                    validityOrigin = com.relos.personalfinance.data.DeterminationOrigin.MANUAL.name,
                ),
            ),
            excludeSelfTransfers = false,
        )

        assertEquals(1, summary.notPostedCount)
        assertEquals(0, summary.needsReviewCount)
        assertEquals("12.00", summary.currencies.single().expenseDecimal)
    }

    @Test
    fun aggregationChecksCancellationCooperatively() {
        val rows = (1..1_000).map { row("bulk-$it", "支付成功", amount = "1.00") }
        var checks = 0

        val summary = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = false, checkCancellation = { checks++ })

        // 每 256 行检查一次：1000 行 -> 4 次（0 / 256 / 512 / 768）。
        assertEquals(4, checks)
        assertEquals(1_000, summary.includedCount)
        assertEquals("1000.00", summary.currencies.single().expenseDecimal)

        // 取消钩子抛出（等价于 ensureActive 发现取消）时立即中止，不返回部分结果。
        var thrown = false
        try {
            TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = false) {
                throw kotlinx.coroutines.CancellationException("cancelled")
            }
        } catch (_: kotlinx.coroutines.CancellationException) {
            thrown = true
        }
        assertTrue("取消必须向外传播", thrown)
    }

    // -------------------------------------------------- 筛选语义 / 列表不变

    @Test
    fun filtersMatchListSemanticsAndExclusionNeverChangesTheList() = runBlocking {
        insert(ownAccountOut)
        insert(ordinaryTransferOut)
        insert(income5000)
        insert(expense32)
        insert(
            simple("cmb-1", amount = "66.00", direction = "OUT").copy(
                providerId = ProviderKey.CMB.name,
                accountId = "default-cmb",
                occurredAtText = "2026-11-02 09:00:00",
                status = "未知",
                merchant = "示例银行扣款",
            ),
        )
        // 手动分类覆盖：建议分类 FOOD，实际生效 SHOPPING（分类筛选必须按生效分类）。
        transactions.setCategory("evt-food-1", TransactionCategory.SHOPPING)

        data class Filter(val provider: String?, val category: String?, val month: String?, val search: String)

        val filters = listOf(
            Filter(null, null, null, ""),
            Filter("WECHAT", null, null, ""),
            Filter("CMB", null, null, ""),
            Filter(null, "SHOPPING", null, ""),
            Filter(null, "FOOD", null, ""),
            Filter(null, null, "2026-11", ""),
            Filter(null, null, null, "示例面馆"),
            Filter("WECHAT", "TRANSFER", "2026-10", ""),
        )
        filters.forEach { filter ->
            val expected = db.dao()
                .matchingEventCountFlow(filter.provider, filter.category, filter.month, filter.search.trim())
                .first()
            val summary = transactions
                .observeSummary(filter.provider, filter.category, filter.month, filter.search, excludeSelfTransfers = true)
                .first()
            val list = db.dao()
                .transactionsFlow(filter.provider, filter.category, filter.month, filter.search.trim(), 1_000)
                .first()
            assertEquals("筛选 $filter 的匹配条数应与列表计数一致", expected, summary.matchingCount)
            assertEquals("筛选 $filter 的列表条数应与计数一致", expected, list.size)
        }

        // 招行「未知」状态在真实查询链路里也计入（显式例外）。
        assertEquals(1, summaryOf(provider = "CMB").includedCount)

        // 标记本人互转：列表结果完全不变，只有汇总计数变化。
        val listBefore = db.dao().transactionsFlow("WECHAT", null, null, "", 1_000).first().map { it.eventId }
        transactions.setSelfTransfer(ownAccountOut.eventId, SelfTransferDecision.SELF)
        val listAfter = db.dao().transactionsFlow("WECHAT", null, null, "", 1_000).first().map { it.eventId }
        assertEquals(listBefore, listAfter)

        val excluded = summaryOf(provider = "WECHAT")
        assertEquals(4, excluded.matchingCount)
        assertEquals(1, excluded.excludedSelfTransferCount)
        assertEquals(3, excluded.includedCount)
        // 取消勾选：同样的筛选，金额回到包含本人互转的口径。
        val all = transactions.observeSummary("WECHAT", null, null, "", excludeSelfTransfers = false).first()
        assertEquals(4, all.includedCount)
        assertEquals(0, all.excludedSelfTransferCount)
        assertEquals("232.00", all.currencies.single().expenseDecimal)
        assertEquals("132.00", excluded.currencies.single().expenseDecimal)
    }

    // ------------------------------------------------------ 响应式失效

    @Test
    fun decisionChangeInvalidatesBothListAndSummaryFlows() = runBlocking {
        insert(ownAccountOut)
        val listFlow = db.dao().transactionsFlow(null, null, null, "", 50)
        val summaryFlow = transactions.observeSummary(null, null, null, "", excludeSelfTransfers = true)

        assertEquals(0, summaryFlow.first().excludedSelfTransferCount)

        // 先订阅（Room 立即发当前值），再写入决定：两条 Flow 都必须再发一次新值。
        val listUpdate = async(Dispatchers.Default) {
            withTimeout(10_000) {
                listFlow.drop(1).first { events -> events.any { it.selfTransferDecision == "SELF" } }
            }
        }
        val summaryUpdate = async(Dispatchers.Default) {
            withTimeout(10_000) { summaryFlow.drop(1).first { it.excludedSelfTransferCount == 1 } }
        }
        delay(500)
        transactions.setSelfTransfer(ownAccountOut.eventId, SelfTransferDecision.SELF)

        assertEquals("SELF", listUpdate.await().single().selfTransferDecision)
        val updated = summaryUpdate.await()
        assertEquals(1, updated.matchingCount)
        assertEquals(1, updated.excludedSelfTransferCount)
        assertEquals(0, updated.includedCount)
        assertTrue(updated.currencies.isEmpty())
    }

    private suspend fun summaryOf(provider: String?) =
        transactions.observeSummary(provider, null, null, "", excludeSelfTransfers = true).first()

    // -------------------------------------------------------------- 辅助断言

    private fun assertReconciles(summary: TransactionSummary) {
        assertEquals(
            "计数必须核对：matching = included + self + uncertain + reconciled + capital + pendingRefund",
            summary.matchingCount,
            summary.includedCount + summary.excludedSelfTransferCount + summary.excludedUncertainCount +
                summary.excludedReconciledCount + summary.excludedCapitalTransferCount +
                summary.pendingRefundCount,
        )
    }

    private fun currency(
        code: String,
        income: String,
        expense: String,
        count: Int,
    ) = com.relos.personalfinance.data.CurrencySummary(
        currency = code,
        incomeDecimal = income,
        expenseDecimal = expense,
        includedCount = count,
    )

    // --------------------------------------------------------------- 数据构造

    private fun insert(event: NormalizedEventEntity) = runBlocking { db.dao().insertEvents(listOf(event)) }

    private fun event(
        id: String,
        amount: String,
        direction: String,
        currency: String = "CNY",
        status: String = "支付成功",
        provider: ProviderKey = ProviderKey.WECHAT,
        eventType: String = "TRANSACTION",
        quality: DataQuality = DataQuality.AUTHORITATIVE_UNRECONCILED,
        merchant: String = "",
        transactionType: String = "",
        suggestedCategory: TransactionCategory = TransactionCategory.UNCATEGORIZED,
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
        transactionType = transactionType,
        suggestedCategory = suggestedCategory.name,
    )

    private fun simple(
        id: String,
        amount: String,
        direction: String,
        currency: String = "CNY",
    ) = event(id = id, amount = amount, direction = direction, currency = currency)

    /** 纯计算器用的紧凑投影行（不经过数据库）。 */
    private fun row(
        id: String,
        status: String,
        direction: String = "OUT",
        provider: ProviderKey = ProviderKey.WECHAT,
        quality: DataQuality = DataQuality.AUTHORITATIVE_UNRECONCILED,
        eventType: String = "TRANSACTION",
        amount: String = "10.00",
        currency: String = "CNY",
        validityDecision: String? = null,
        validityOrigin: String? = null,
    ) = TransactionSummaryRow(
        eventId = id,
        providerId = provider.name,
        amountDecimal = amount,
        currency = currency,
        direction = direction,
        status = status,
        eventType = eventType,
        quality = quality.name,
        selfTransferDecision = null,
        validityDecision = validityDecision,
        validityOrigin = validityOrigin,
    )

    /** A：本人账户线索（未确认），转账支出 100.00。 */
    private val ownAccountOut = event(
        id = "evt-self-1",
        amount = "100.00",
        direction = "OUT",
        status = "转账成功",
        eventType = "TRANSFER",
        merchant = "本人账户 示例用户",
        transactionType = "转账",
        suggestedCategory = TransactionCategory.TRANSFER,
        occurredAt = "2026-10-01 09:00:00",
    )

    /** B：普通转账给他人，同样是 100.00 / 转账成功 / TRANSFER —— 不得被当成本人互转。 */
    private val ordinaryTransferOut = event(
        id = "evt-other-1",
        amount = "100.00",
        direction = "OUT",
        status = "转账成功",
        eventType = "TRANSFER",
        merchant = "张三",
        transactionType = "转账",
        suggestedCategory = TransactionCategory.TRANSFER,
        occurredAt = "2026-10-01 09:00:00",
    )

    private val income5000 = event(
        id = "evt-income-1",
        amount = "5000.00",
        direction = "IN",
        status = "已收钱",
        eventType = "TRANSFER",
        merchant = "示例公司",
        suggestedCategory = TransactionCategory.INCOME,
        occurredAt = "2026-10-03 18:00:00",
    )

    private val expense32 = event(
        id = "evt-food-1",
        amount = "32.00",
        direction = "OUT",
        status = "支付成功",
        merchant = "示例面馆",
        suggestedCategory = TransactionCategory.FOOD,
        occurredAt = "2026-10-02 12:00:00",
    )

    private val failed20 = event(
        id = "evt-failed-1",
        amount = "20.00",
        direction = "OUT",
        status = "支付失败",
        occurredAt = "2026-10-04 12:00:00",
    )

    private val pending10 = event(
        id = "evt-pending-1",
        amount = "10.00",
        direction = "OUT",
        status = "处理中",
        occurredAt = "2026-10-04 13:00:00",
    )

    private suspend fun summary(excludeSelfTransfers: Boolean): TransactionSummary =
        transactions.observeSummary(null, null, null, "", excludeSelfTransfers).first()

    private suspend fun list(limit: Int = 50) =
        db.dao().transactionsFlow(null, null, null, "", limit).first()

    private fun bulkCsv(rows: Int): ByteArray {
        val header = "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,备注"
        return buildString {
            appendLine(header)
            for (index in 1..rows) {
                val day = ((index - 1) % 28) + 1
                val month = ((index - 1) / 28) % 12 + 1
                appendLine(
                    "2026-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')} " +
                        "12:00:00,商户消费,示例商户$index,,支出,1.00,零钱,支付成功,wx-bulk-$index,",
                )
            }
        }.trimEnd().toByteArray()
    }

    private fun importCsv(bytes: ByteArray): Unit = runBlocking {
        val prepared = importer.prepare(ProviderKey.WECHAT, StatementInput("bulk_v04.csv", bytes))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = importer.confirm(ready.preview.attemptId)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
        now += 1_000
    }
}
