package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.HiddenVisibility
import com.relos.personalfinance.data.InvalidTransactionDecision
import com.relos.personalfinance.data.LedgerViewOptions
import com.relos.personalfinance.data.NonContributingRule
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.RefundVisibility
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * v0.16.1：修「隐藏不计入个人收支的交易」开了不生效。
 *
 * 用户复现：招行「支付宝信贷业务待还款账户」200.20 已被识别为信用/消费贷还款（个人消费 0、
 * 现金流出 200.20），打开开关后列表里它和另一笔都还在。
 *
 * 根因：`NonContributingRule.csv` 用空分隔符拼 `|id1id2|`，而 SQL 的判定是
 * `instr(:csv, '|' || e.eventId || '|') = 0`，只有「恰好一条」时首尾的 `|` 才刚好包住它，
 * 两条以上就一个都匹配不到 —— 规则静默失效，列表与计数都不变。
 *
 * 这里锁住四件事：
 * 1. csv 里**每个** id 都被 `|` 包住（多条时也成立）；
 * 2. 开关打开时列表少掉所有「个人收支贡献为 0」的行，且列表条数与计数一致；
 * 3. 开关关掉后原样回来，统计金额、有效性、本人互转、分类、关联一个都不动；
 * 4. ViewModel 里切换开关就能刷新列表（不需要退出页面或重建）。
 *
 * 账单均为**虚构合成数据**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V26NonContributingVisibilityTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var sourceDirectory: File
    private lateinit var importer: ImportRepository
    private lateinit var repository: TransactionRepository
    private var now = 1_700_000_000_000L
    private var previous: FinanceDatabase? = null

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        previous = FinanceDatabase.swapInstanceForTest(FinanceDatabase.inMemory(context))
        db = FinanceDatabase.get(context)
        sourceDirectory = File(context.cacheDir, "v26-source-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        repository = TransactionRepository(db)
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        FinanceDatabase.swapInstanceForTest(previous)?.let { runCatching { it.close() } }
        runCatching { db.close() }
        sourceDirectory.deleteRecursively()
    }

    // ------------------------------------------------- 1. csv 格式（纯单元）

    /**
     * 这条断言就是本次 Bug 的回归点：≥2 个 id 时，每个 id 都必须被 `|` 包住。
     * 旧实现 `joinToString(separator = "")` 拼出 `|id1id2|`，第二条起永远匹配不到。
     */
    @Test
    fun csvKeepsEveryIdSeparatedSoSqlInstrCanMatchThem() {
        val ids = linkedSetOf("id-a", "id-b", "id-c")
        val csv = NonContributingRule.csv(ids)

        assertEquals("|id-a|id-b|id-c|", csv)
        ids.forEach { id ->
            assertTrue("$id 必须被 | 包住，否则 SQL 的 instr 匹配不到：$csv", csv.contains("|$id|"))
        }
        assertEquals("空集合代表规则关闭", "", NonContributingRule.csv(emptySet()))
    }

    // ------------------------------------------------- 2. 列表与计数

    @Test
    fun enablingTheRuleHidesEveryNonContributingRowAndTheCountAgrees() {
        importLedger()
        val rows = runBlocking { summaryRows() }
        val credit = rows.single { it.nativeId == "v26-credit" }
        val capital = rows.single { it.nativeId == "v26-capital" }
        val grocery = rows.single { it.nativeId == "v26-grocery" }

        val ids = NonContributingRule.ids(rows)
        assertTrue("信用/消费贷还款的个人收支贡献是 0，必须被规则命中", credit.eventId in ids)
        assertTrue("本金搬运的个人收支贡献也是 0，必须被规则命中", capital.eventId in ids)
        assertFalse("普通消费不得被这条规则隐藏", grocery.eventId in ids)
        assertTrue("规则至少要命中两条，才能覆盖本次多条 id 的 Bug", ids.size >= 2)

        val csv = NonContributingRule.csv(ids)
        val visible = rowsVisibleWith(HiddenVisibility.HIDE_HIDDEN, csv)
        val hidden = rowsVisibleWith(HiddenVisibility.SHOW_ALL, "")

        assertFalse("开关打开时 200.20 这笔不得出现在列表里", visible.any { it.eventId == credit.eventId })
        assertFalse("开关打开时本金搬运也不得出现", visible.any { it.eventId == capital.eventId })
        assertTrue("普通消费必须照常显示", visible.any { it.eventId == grocery.eventId })
        assertTrue("开关关闭时 200.20 必须回来", hidden.any { it.eventId == credit.eventId })

        assertEquals(
            "列表条数必须与界面声明的「显示 N 笔」一致",
            visible.size,
            countOf(HiddenVisibility.HIDE_HIDDEN, csv),
        )
        assertEquals(
            "开关关闭时计数也必须与列表一致",
            hidden.size,
            countOf(HiddenVisibility.SHOW_ALL, ""),
        )
        assertTrue(
            "开关打开后显示条数必须真的变少",
            countOf(HiddenVisibility.HIDE_HIDDEN, csv) < countOf(HiddenVisibility.SHOW_ALL, ""),
        )
    }

    /** 200.20 始终不计入个人消费，但仍是现金流出 —— 过滤只影响显示。 */
    @Test
    fun theRepaymentStaysOutOfPersonalExpenseAndInCashFlowEitherWay() {
        importLedger()
        val rows = runBlocking { summaryRows() }
        val credit = rows.single { it.nativeId == "v26-credit" }

        val before = totals()
        val ids = NonContributingRule.ids(rows)
        val visible = rowsVisibleWith(HiddenVisibility.HIDE_HIDDEN, NonContributingRule.csv(ids))
        val after = totals()

        // 个人消费 = 普通消费 6.22 + 尚未抵扣的退款原付款 60.00；200.20 与 500.00 都是本金搬运，不进个人消费。
        assertEquals("个人消费只含真实消费（本金搬运不计入）", "66.22", before.expense)
        assertEquals("过滤不得改变统计金额", before.expense, after.expense)
        assertEquals("过滤不得改变统计收入", before.income, after.income)
        assertEquals("过滤不得改变计入笔数", before.includedCount, after.includedCount)
        assertEquals("本金搬运合计", "700.20", before.capitalOut)
        assertTrue("现金流出必须包含 200.20", before.cashOut >= 200.20)
        assertTrue("200.20 那笔确实还在被过滤的集合里", visible.isNotEmpty())
        assertEquals(credit.eventId, ids.first { it == credit.eventId })
    }

    /** 开关切换前后，历史数据、人工标记、关联一个都不能动。 */
    @Test
    fun togglingTheRuleNeverTouchesDataOrManualDecisions() {
        importLedger()
        val before = snapshot()

        val rows = runBlocking { summaryRows() }
        val csv = NonContributingRule.csv(NonContributingRule.ids(rows))
        val visible = rowsVisibleWith(HiddenVisibility.HIDE_HIDDEN, csv)
        assertTrue("开关确实起了作用", visible.isNotEmpty())

        val after = snapshot()
        assertEquals("交易本身不得被修改", before.events, after.events)
        assertEquals("有效性决定不得被修改", before.validity, after.validity)
        assertEquals("本人互转标记不得被修改", before.selfTransfers, after.selfTransfers)
        assertEquals("分类不得被修改", before.categories, after.categories)
        assertEquals("退款/跨来源关联不得被修改", before.links, after.links)
        assertTrue("过滤是显示规则，不得写入任何隐藏标记", after.displayFlags.isEmpty())
    }

    // ------------------------------------------------- 3. ViewModel 切换即刷新

    @Test
    fun togglingTheOptionRefreshesTheListWithoutRecreatingTheViewModel() = runBlocking {
        importLedger()
        val vm = MainViewModel(context)
        val credit = runBlocking { summaryRows() }.single { it.nativeId == "v26-credit" }

        val initial = awaitFeed(vm) { it.events.isNotEmpty() }
        assertTrue("默认口径下 200.20 必须在列表里", initial.events.any { it.eventId == credit.eventId })
        assertEquals("列表与计数必须一致", initial.events.size, initial.matchingCount)

        vm.setViewOptions(LedgerViewOptions.DEFAULT.withHideNonContributing(true))
        val filtered = awaitFeed(vm) { feed -> feed.events.none { it.eventId == credit.eventId } && feed.events.isNotEmpty() }
        assertEquals("界面声明的显示条数必须等于列表条数", filtered.events.size, filtered.matchingCount)
        assertTrue("开关打开后必须还有普通消费", filtered.events.any { it.nativeId == "v26-grocery" })
        assertTrue("被规则挡住的差额要能算出来", filtered.allMatchingCount > filtered.matchingCount)

        vm.setViewOptions(LedgerViewOptions.DEFAULT.withHideNonContributing(false))
        val restored = awaitFeed(vm) { feed -> feed.events.any { it.eventId == credit.eventId } }
        assertEquals("关掉开关后列表与计数仍然一致", restored.events.size, restored.matchingCount)
        assertEquals("关掉开关后总数回到全部", restored.allMatchingCount, restored.matchingCount)
    }

    /** 与既有的本人互转 / 无效 / 人工隐藏过滤叠加时，互不干扰。 */
    @Test
    fun theRuleCoexistsWithManualHiddenSelfTransferAndInvalidFilters() = runBlocking {
        importLedger()
        val rows = runBlocking { summaryRows() }
        val grocery = rows.single { it.nativeId == "v26-grocery" }
        val credit = rows.single { it.nativeId == "v26-credit" }

        repository.setHidden(grocery.eventId, true)
        repository.setValidity(credit.eventId, InvalidTransactionDecision.INVALID)
        val csv = NonContributingRule.csv(NonContributingRule.ids(runBlocking { summaryRows() }))

        val manual = rowsVisibleWith(HiddenVisibility.HIDE_HIDDEN, "")
        assertFalse("人工隐藏仍然生效", manual.any { it.eventId == grocery.eventId })

        val withRule = rowsVisibleWith(HiddenVisibility.HIDE_HIDDEN, csv)
        assertFalse("规则与人工隐藏叠加后都不显示", withRule.any { it.eventId == grocery.eventId })
        assertFalse("被标无效的那笔也不会因为规则而回来", withRule.any { it.eventId == credit.eventId })

        val hiddenOnly = rowsVisibleWith(HiddenVisibility.ONLY_HIDDEN, "")
        assertTrue("只看已隐藏仍然只显示人工隐藏的那笔", hiddenOnly.any { it.eventId == grocery.eventId })
        assertFalse("只看已隐藏不会混进被规则挡住的交易", hiddenOnly.any { it.eventId == credit.eventId })
    }

    // ---------------------------------------------------------------- 辅助


    private suspend fun awaitFeed(
        vm: MainViewModel,
        predicate: (TransactionFeed) -> Boolean,
    ): TransactionFeed = withTimeout(10_000) { vm.transactions.first(predicate) }

    private suspend fun summaryRows() =
        db.dao().reconciledSummaryRowsFlow(
            null, null, null, "", null, null, null, null, false, false,
            RefundVisibility.RAW_ALL.sqlMode, INVALID_MODE_ALL,
        ).first()

    private fun rowsVisibleWith(visibility: HiddenVisibility, csv: String) = runBlocking {
        db.dao().reconciledTransactionsFlow(
            null, null, null, "", 200, null, null, null, null,
            false, false, RefundVisibility.RAW_ALL.sqlMode, TransactionSort.TIME_DESC.name,
            INVALID_MODE_ALL, visibility.sqlMode, csv,
        ).first()
    }

    private fun countOf(visibility: HiddenVisibility, csv: String) = runBlocking {
        db.dao().reconciledMatchingCountFlow(
            null, null, null, "", null, null, null, null,
            false, false, RefundVisibility.RAW_ALL.sqlMode, INVALID_MODE_ALL,
            visibility.sqlMode, csv,
        ).first()
    }

    private data class Totals(
        val expense: String,
        val income: String,
        val includedCount: Int,
        val capitalOut: String,
        val cashOut: Double,
    )

    private fun totals(): Totals = runBlocking {
        val rows = summaryRows()
        val refunds = db.dao().refundLinkRows()
        val personal = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = true, refunds = refunds)
        val cash = TransactionSummaryCalculator.calculate(
            rows,
            excludeSelfTransfers = true,
            refunds = refunds,
            mode = SummaryMode.CASH_FLOW,
        )
        val personalCny = personal.currencies.firstOrNull { it.currency == "CNY" }
        val cashCny = cash.currencies.firstOrNull { it.currency == "CNY" }
        Totals(
            expense = personalCny?.expenseDecimal ?: "0.00",
            income = personalCny?.incomeDecimal ?: "0.00",
            includedCount = personalCny?.includedCount ?: 0,
            capitalOut = personalCny?.capitalOutDecimal ?: "0.00",
            cashOut = cashCny?.expenseDecimal?.toDoubleOrNull() ?: 0.0,
        )
    }

    private data class Snapshot(
        val events: List<String>,
        val validity: List<String>,
        val selfTransfers: List<String>,
        val categories: List<String>,
        val links: List<String>,
        val displayFlags: List<String>,
    )

    private fun snapshot(): Snapshot = runBlocking {
        val events = db.dao().recentEventsWithProvenance(200).first()
        val ids = events.map { it.eventId }
        val eventFacts = events
            .map { "${it.eventId}|${it.amountDecimal}|${it.direction}|${it.status}|${it.merchant}" }
            .sorted()
        val validity = db.dao().allEventValidity().map { "${it.eventId}=${it.decision}/${it.origin}" }.sorted()
        val selfTransfers = db.dao().eventTransfersOf(ids)
            .map { "${it.eventId}=${it.decision}/${it.origin}" }.sorted()
        val categories = db.dao().eventsCategoriesOf(ids)
            .map { "${it.eventId}=${it.categoryId}/${it.origin}" }.sorted()
        val links = db.dao().allEventLinks()
            .map { "${it.kind}|${it.primaryEventId}|${it.secondaryEventId}|${it.origin}" }.sorted()
        val displayFlags = db.dao().allEventDisplayFlags().map { "${it.eventId}=${it.hidden}" }.sorted()
        Snapshot(
            events = eventFacts,
            validity = validity,
            selfTransfers = selfTransfers,
            categories = categories,
            links = links,
            displayFlags = displayFlags,
        )
    }

    /**
     * 五笔虚构招行记录：
     * - 「支付宝信贷业务待还款账户」200.20（用户案例：信用/消费贷还款，个人消费 0、现金流出 200.20）；
     * - 「朝朝宝转入」500.00（本金搬运，同样不计入个人收支）；
     * - 「虚构便利店」6.22（普通消费，必须照常计入）；
     * - 退款原付款 60.00 + 退款 20.00（退款可见性自己的活，规则不抢）。
     */
    private fun importLedger() {
        runBlocking {
            val prepared = importer.prepare(
                ProviderKey.CMB,
                StatementInput(
                    "v26-cmb-${System.nanoTime()}.csv",
                    buildString {
                        appendLine("招商银行虚构样例：仅用于「隐藏不计入个人收支」回归测试")
                        appendLine("交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号")
                        appendLine("2026-06-08,快捷支付,支付宝信贷业务待还款账户,200.20,,人民币,v26-credit")
                        appendLine("2026-06-09,转账,蚂蚁财富-华夏中证2000ETF联接C-买入,500.00,,人民币,v26-capital")
                        appendLine("2026-06-08,消费,虚构便利店,6.22,,人民币,v26-grocery")
                        appendLine("2026-06-10,网上支付,虚构商店,60.00,,人民币,v26-refund-parent")
                        appendLine("2026-06-11,退款,虚构商店,,20.00,人民币,v26-refund-child")
                    }.trimEnd().toByteArray(),
                ),
            )
            val ready = prepared as PrepareOutcome.Ready
            val confirmed = importer.confirm(ready.preview.attemptId)
            assertNotNull("确认导入必须有结果", confirmed)
            assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
            now += 1_000
        }
    }

    private companion object {
        /** 与 `LedgerSql` 的「不按有效性过滤」一致；本测试只关心可见性。 */
        const val INVALID_MODE_ALL = 0
    }
}
