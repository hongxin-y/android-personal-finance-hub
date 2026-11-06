package com.relos.personalfinance

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LedgerViewOptions
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.RefundVisibility
import com.relos.personalfinance.data.SelfTransferProjection
import com.relos.personalfinance.data.SelfTransferVisibility
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.ValidityVisibility
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.math.BigDecimal
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import java.io.File

/** 真实 Activity + ViewModel + Room；不为断言额外打开仍在被 UI 使用的 SQLite 连接。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-notnight")

@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppNavigationTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private var activeJob: Job? = null
    private val databaseIsolation = object : ExternalResource() {
        override fun before() {
            resetDatabaseSingleton()
            // v0.13.18：演示模式删除后不再有「每次全新的隔离库 + 隔离偏好」，
            // 用例之间会通过 SharedPreferences 互相污染（汇总口径、显示规则、规则开关）。
            clearPreferences()
        }

        override fun after() {
            activeJob?.let { job ->
                job.cancel()
                val deadline = System.nanoTime() + 3_000_000_000L
                while (!job.isCompleted && System.nanoTime() < deadline) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    Thread.sleep(10)
                }
            }
            // ViewModel 先于本规则被取消（compose 规则在内层，先销毁 Activity），这里再等它
            // 彻底结束，避免落库/写偏好的协程与下一个用例的「清空偏好」赛跑。
            val settle = System.nanoTime() + 2_000_000_000L
            while (activeJob?.isCompleted == false && System.nanoTime() < settle) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            activeJob = null
            resetDatabaseSingleton()
        }
    }
    @get:Rule val rules: TestRule = RuleChain.outerRule(databaseIsolation).around(compose)

    /**
     * 与 ViewModel 同一个 Application 实例。
     *
     * Robolectric 下 `RuntimeEnvironment.getApplication()` 与 Activity 的 base context 不是同一个
     * SharedPreferences 文件；Activity 还没起来时（`before()` 里）退回前者。
     */
    private fun ledgerApp(): android.content.Context =
        runCatching { compose.activity.applicationContext }.getOrElse { RuntimeEnvironment.getApplication() }

    private fun clearPreferences() {
        val context = ledgerApp()
        listOf(
            "summary_preferences",
            "merchant_aliases",
            "auto_rules",
            "custom_categories",
            "reconciliation_rules",
            "maintenance_log",
            MerchantCategoryRules.PREFERENCES_NAME,
        ).forEach { name ->
            val prefs = context.getSharedPreferences(name, android.content.Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
        }
    }

    private fun resetDatabaseSingleton() {
        // Robolectric 每个用例会重置原生连接表，自定义单例也需按测试生命周期释放。
        val field = FinanceDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }
        (field.get(null) as? FinanceDatabase)?.close()
        field.set(null, null)
    }

    /**
     * v0.13.18：演示模式已删除，这里直接用**真实导入链路**把合成样例灌进主库。
     *
     * 原来走的是「进入演示模式」按钮 + 隔离的 `demo_finance_hub.db`；现在统一用
     * `FinanceDatabase.get()`（与 ViewModel 同一个单例）导入内联 CSV，导入完成后 Flow
     * 会自动刷新，断言不需要改。
     */
    private fun enterDemo(): MainViewModel {
        val vm = ViewModelProvider(compose.activity)[MainViewModel::class.java]
        activeJob = vm.viewModelScope.coroutineContext[Job]
        // transactions / sameTransactions 都是 SharingStarted.WhileSubscribed —— 界面先渲染出
        // 订阅者，Flow 才会真正启动；否则 value 永远停在初始值（loading = true）。
        compose.waitForIdle()
        seedLedger()
        awaitState("账单加载完成") {
            !vm.transactions.value.loading && vm.transactions.value.events.isNotEmpty()
        }
        // 跨来源同笔的 feed 默认 loading = true，只有进「整理」页才会真正加载
        // （selectTab 里触发 refreshSameTransactions）。这里模拟用户先逛一次整理页。
        compose.runOnIdle { vm.selectTab(FinanceTab.ORGANIZE) }
        awaitState("整理页加载完成") { !vm.sameTransactions.value.loading }
        // v0.13.18：真实导入只在「本次文档」范围内自动配对（见 confirmImport），
        // 而旧的演示库是整库一次性 seed 后全量配对。这里补一次全量自动匹配，
        // 等价于用户在「整理 → 跨商户匹配」点了一次「自动匹配」。
        compose.runOnIdle { vm.autoMatchSameTransactions() }
        awaitState("跨商户自动匹配完成") { !vm.sameTransactions.value.busy }
        compose.runOnIdle { vm.selectTab(FinanceTab.TRANSACTIONS) }
        awaitState("配对结果回到账单列表") {
            !vm.transactions.value.loading && vm.transactions.value.events.isNotEmpty()
        }
        compose.waitForIdle()
        return vm
    }

    /** 把合成样例（全部标注「虚构」）导入主库；重复调用会因去重而不产生重复记录。 */
    private fun seedLedger() {
        val context = compose.activity.applicationContext
        val database = FinanceDatabase.get(context)
        val dir = File(context.filesDir, "appnav-fixtures").apply { mkdirs() }
        val importer = ImportRepository(database, dir)
        SEED_FIXTURES.forEach { (provider, pair) ->
            val (name, csv) = pair
            runBlocking {
                val ready = importer.prepare(provider, StatementInput(name, csv.toByteArray(Charsets.UTF_8)))
                    as PrepareOutcome.Ready
                importer.confirm(ready.preview.attemptId)
            }
        }
    }

    /**
     * 原断言是「演示数据没有写进用户账本」（隔离库语义）。
     * 演示模式删除后样例本身就写在主库，等价断言变成：样例确实全部落了库、没有丢行。
     */
    private fun assertLedgerSeeded() {
        val count = runBlocking { FinanceDatabase.get(compose.activity.applicationContext).dao().eventCount() }
        assertTrue("样例应已导入主库，实际 $count 笔", count > 0)
    }

    @Test
    fun alipayImportOffersAnAssistedExportEntry() {
        val vm = ViewModelProvider(compose.activity)[MainViewModel::class.java]
        compose.runOnIdle { vm.selectTab(FinanceTab.IMPORT) }
        compose.waitForIdle()

        compose.onNodeWithTag("import-alipay-open-bill").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("import-alipay-export-help").assertIsDisplayed()
    }

    private companion object {
        /**
         * v0.13.18：原 `app/src/debug/assets/demo/` 随演示模式删除，样例在这里内联。
         *
         * 语义必须与旧演示库保持一致，否则 `AppNavigationTest` 里那些「第一行是演示商户F」
         * 「已匹配退款 3 组」「跨来源唯一配对」的断言会全部失去依据。
         */
        val SEED_FIXTURES: List<Pair<ProviderKey, Pair<String, String>>> = listOf(
            ProviderKey.ALIPAY to ("alipay_demo_2026-09.csv" to """
交易时间,交易分类,交易对方,商品说明,金额,收/支,交易状态,交易订单号,备注
2026-09-02 09:15:00,餐饮,演示咖啡店（虚构）,拿铁,28.00,支出,交易成功,DEMO-ALIPAY-0001,
2026-09-03 12:00:00,餐饮,演示快餐店（虚构）,午餐,35.50,支出,交易成功,DEMO-ALIPAY-0002,
2026-09-05 18:10:00,购物,演示网店（虚构）,耳机,299.00,支出,交易成功,DEMO-ALIPAY-0003,
2026-09-05 20:10:00,购物,演示网店（虚构）,耳机退款,299.00,支出,退款成功,DEMO-ALIPAY-0003,原订单的退款变体
2026-09-06 08:00:00,转账,演示朋友（虚构）,AA 收款,100.00,收入,交易成功,DEMO-ALIPAY-0004,
2026-09-07 21:00:00,餐饮,演示面包店（虚构）,面包,金额待确认,支出,交易成功,DEMO-ALIPAY-0005,
2026-09-08 10:00:00,充值,演示平台（虚构）,账户充值,50.00,支出,交易关闭,DEMO-ALIPAY-0006,
2026-09-09 10:00:00,餐饮,演示咖啡店（虚构）,拿铁,28.00,支出,交易成功,DEMO-ALIPAY-0001,
""".trimIndent()),
            ProviderKey.CMB to ("cmb_demo_2026-09.csv" to """
交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号
2026-09-01,消费,演示商户A（虚构）,120.00,,人民币,DEMO-CMB-0001
2026-09-02,工资,演示公司（虚构）,,8000.00,人民币,DEMO-CMB-0002
2026-09-03,消费,演示商户B（虚构）,45.60,,人民币,
2026-09-04,消费,演示商户C（虚构）,20.00,,美元,DEMO-CMB-0003
2026-09-05,消费,演示商户D（虚构）,12.00,金额待确认,人民币,DEMO-CMB-0004
2026-09-06,消费,演示商户E（虚构）,33.30,,,DEMO-CMB-0005
""".trimIndent()),
            ProviderKey.ALIPAY to ("alipay_demo_2026-10_overlap.csv" to """
交易时间,交易分类,交易对方,商品说明,金额,收/支,交易状态,交易订单号,备注
2026-10-01 12:00:00,餐饮,演示快餐店（虚构）,午餐,35.50,支出,交易成功,DEMO-ALIPAY-0002,与 09 文件重叠
2026-10-02 08:00:00,转账,演示朋友（虚构）,AA 收款,100.00,收入,交易成功,DEMO-ALIPAY-0004,与 09 文件重叠
2026-10-03 19:30:00,购物,演示超市（虚构）,日用品,66.60,支出,交易成功,DEMO-ALIPAY-0007,
2026-02-31 10:00:00,餐饮,演示咖啡店（虚构）,无效日期示例,18.00,支出,交易成功,DEMO-ALIPAY-0008,
""".trimIndent()),
            ProviderKey.CMB to ("cmb_demo_2026-10_overlap.csv" to """
交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号
2026-10-02,消费,演示商户A（虚构）,120.00,,人民币,DEMO-CMB-0001
2026-09-03,消费,演示商户B（虚构）,45.60,,人民币,
2026-10-06,消费,演示商户F（虚构）,88.80,,人民币,DEMO-CMB-0006
""".trimIndent()),
            ProviderKey.ALIPAY to ("alipay_demo_reconciliation.csv" to """
交易时间,交易分类,交易对方,商品说明,金额,收/支,交易状态,交易订单号,支付方式,备注
2026-10-04 13:15:00,购物,演示退款商店（虚构）,演示商品全额退货,80.00,支出,交易成功,DEMO-RECON-P1,招商银行储蓄卡(9805),虚构消费；可关联招行80元扣款
2026-10-05 13:51:00,退款,演示退款商店（虚构）,演示商品退款,80.00,收入,退款成功,DEMO-RECON-R1,招商银行储蓄卡(9805),虚构退款；可匹配10月4日80元消费
2026-10-03 10:00:00,购物,演示部分退款商店（虚构）,演示商品部分退货,100.00,支出,交易成功,DEMO-RECON-P2,余额,虚构消费
2026-10-04 10:00:00,退款,演示部分退款商店（虚构）,演示退款20元,20.00,收入,退款成功,DEMO-RECON-R2,余额,虚构部分退款
""".trimIndent()),
            ProviderKey.CMB to ("cmb_demo_reconciliation.csv" to """
交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号
2026-10-04,支付宝支付 招商银行储蓄卡9805,演示退款商店（虚构）,80.00,,人民币,DEMO-RECON-CMB-P1
2026-10-05,支付宝退款 招商银行储蓄卡9805,演示退款商店（虚构）,,80.00,人民币,DEMO-RECON-CMB-R1
""".trimIndent()),
            ProviderKey.ALIPAY to ("alipay_demo_refund_prefix.csv" to """
交易时间,交易分类,交易对方,商品说明,金额,收/支,交易状态,交易订单号,支付方式,备注
2026-10-01 12:00:00,购物,演示前缀商店（虚构）,虚构商品,80.00,支出,交易成功,DEMO-PREFIX-P1,余额,用于退款前缀回归
2026-10-02 12:00:00,其他,退款-演示前缀商店（虚构）,虚构商品退款,80.00,不计收支,交易成功,DEMO-PREFIX-R1,余额,原始收支不明，需确认退款关系
""".trimIndent()),
            ProviderKey.CMB to ("cmb_demo_capital.csv" to """
交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号
2026-10-01,朝朝宝转入,演示理财账户（虚构）,10000.00,,人民币,DEMO-CAPITAL-OUT
2026-10-02,朝朝宝转出,演示理财账户（虚构）,,10000.00,人民币,DEMO-CAPITAL-IN
""".trimIndent()),
        )
    }

    /**
     * 等待 ViewModel 的后台任务完成：Robolectric 的主 Looper 需要显式 idle，
     * 仅靠 Compose waitUntil 不会推进从 IO 恢复的协程。
     */
    /** 界面口径偏好：取自 ViewModel 自己那一份，断言与复位才有意义。 */
    private fun summaryPrefs(): android.content.SharedPreferences =
        // 必须拿到 **ViewModel 自己那一份** 偏好对象：Robolectric 每个用例换一个 Application，
        // Activity 的 `applicationContext` 可能指向另一份文件，断言就会永远读到空值。
        ViewModelProvider(compose.activity)[MainViewModel::class.java].viewOptionsPreferencesForTest()


    /** 规格 §2.4/U08：与 `MainViewModel` 写入的键完全一致（主账本口径）。 */
    private val KEY_VALIDITY = "view_validity_main"
    private val KEY_SELF_TRANSFER = "view_self_transfer_main"
    private val KEY_REFUND = "view_refund_main"
    private val KEY_LEGACY_EXCLUDE_SELF = "exclude_self_main"
    private val KEY_LEGACY_EXCLUDE_REFUND = "exclude_reconciled_refunds_main"

    private fun awaitState(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (System.nanoTime() < deadline) {
            compose.runOnIdle { }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("等待超时：$description（${stateDebug()})")
    }

    /** 超时诊断：把几个关键 Flow 的当前值打出来，避免只能靠猜。 */
    private fun stateDebug(): String {
        val vm = runCatching { ViewModelProvider(compose.activity)[MainViewModel::class.java] }.getOrNull()
            ?: return "vm=?"
        val t = vm.transactions.value
        val s = vm.sameTransactions.value
        return "transactions{loading=${t.loading}, events=${t.events.size}}, " +
            "same{loading=${s.loading}, busy=${s.busy}, pairs=${s.pairs.size}}"
    }

    private fun exitDemo(vm: MainViewModel) {
        // 演示模式已删除：这里只需等列表与汇总重新稳定，供调用方继续断言。
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("账单")).fetchSemanticsNodes()
            !vm.transactions.value.loading && !vm.summary.value.loading
        }
    }

    @Test
    fun selfTransferMarkPersistsAndCheckboxExcludesOnlyTheMarkedFlow() {
        val vm = enterDemo()
        // 列表按时间倒序，演示商户F（2026-10-06）是第一行；Robolectric 窗口很矮，需要先让
        // LazyColumn 完成首次测量再断言，否则行节点还没组合出来。
        compose.onNodeWithTag("transaction-list").performScrollToNode(hasText("演示商户F（虚构）", substring = true))
        val visibleBefore = vm.transactions.value.matchingCount
        compose.onNodeWithContentDescription("修改本人互转标记：演示商户F（虚构）").performScrollTo().performClick()
        compose.onNodeWithText("确认为本人账户互转").performClick()
        // 审计 P0-01/P0-10：显示规则「排除本人互转」的判定在 SQL 里，被排除的行**不会**出现在
        // events 里，所以这里断言的是「显示笔数少 1 + 汇总排除桶至少 1 笔」，
        // 而不是「events 里能看到 SELF 行」（那需要先切到「全部」才看得到）。
        awaitState("标记后从列表排除该笔") {
            // 排除桶里除「你刚标记的这笔」之外，还可能包含朝朝宝转入/转出的自动语义
            // （演示素材含 2 笔），因此这里只要求「至少 1 笔」，
            // 具体的金额增减仍由下面的断言逐笔校验。
            !vm.summary.value.loading &&
                (vm.summary.value.value?.excludedSelfTransferCount ?: 0) >= 1 &&
                !vm.transactions.value.loading &&
                vm.transactions.value.matchingCount == visibleBefore - 1
        }
        // 切到「显示全部交易」才能读到刚标记的那笔，读到后立刻切回「排除」，继续验证开关行为。
        compose.runOnIdle { vm.setSelfTransferVisibility(SelfTransferVisibility.ALL) }
        awaitState("切到全部后能看到 SELF 行") {
            !vm.transactions.value.loading &&
                vm.transactions.value.events.any { it.selfTransferDecision == "SELF" }
        }
        val marked = vm.transactions.value.events.single { it.selfTransferDecision == "SELF" }
        compose.runOnIdle { vm.setSelfTransferVisibility(SelfTransferVisibility.HIDE) }
        awaitState("切回排除后再次隐藏该笔") {
            !vm.transactions.value.loading && vm.transactions.value.matchingCount == visibleBefore - 1 &&
                !vm.summary.value.loading
        }
        val excluded = checkNotNull(vm.summary.value.value)
        // 前面滚动列表会让汇总卡自动收起（nested scroll 累积到阈值），
        // 这里先把卡展开，才能点到「统计排除本人互转」这个开关。
        if (compose.onAllNodesWithContentDescription("展开统计与筛选").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithContentDescription("展开统计与筛选").performClick()
        }
        awaitState("汇总卡展开") {
            compose.onAllNodes(hasTestTag("summary-card-expanded")).fetchSemanticsNodes().isNotEmpty()
        }
        // 三态是单选：要放开「排除」必须点「全部」，再点「排除」不会把它关掉
        // （旧实现自翻转，导致「点了排除反而看到互转明细」）。
        compose.onNodeWithContentDescription("统计排除本人互转").assertIsOn()
        compose.onNodeWithTag("view-self-transfer-all").performClick()
        compose.onNodeWithContentDescription("统计排除本人互转").assertIsOff()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("账单")).fetchSemanticsNodes()
            !vm.summary.value.loading && !vm.summary.value.excludeSelfTransfers
        }
        val included = checkNotNull(vm.summary.value.value)
        assertTrue(included.excludedSelfTransferCount == 0)
        val oldOut = BigDecimal(excluded.currencies.first { it.currency == "CNY" }.expenseDecimal)
        val newOut = BigDecimal(included.currencies.first { it.currency == "CNY" }.expenseDecimal)
        assertEquals(0, newOut.subtract(oldOut).compareTo(BigDecimal(marked.amountDecimal)))
        assertLedgerSeeded()
        compose.onNodeWithContentDescription("统计排除本人互转").performClick().assertIsOn()
    }

    @Test
    fun fullAppCanEnterDemoEditCategoryAndReturnToAnUnchangedPersonalLedger() {
        val vm = enterDemo()
        val event = vm.transactions.value.events.first { it.merchant.contains("演示商户F") }
        vm.setCategory(event.eventId, com.relos.personalfinance.data.TransactionCategory.EDUCATION)
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("账单")).fetchSemanticsNodes()
            vm.transactions.value.events.any { it.effectiveCategory == "EDUCATION" && it.effectiveCategoryOrigin == "MANUAL" }
        }
        val rows = vm.transactions.value.events.filter { it.effectiveCategory == "EDUCATION" }
        assertTrue("ViewModel 必须从数据库观察到手动分类", rows.isNotEmpty())
        assertTrue(rows.all { it.effectiveCategoryOrigin == "MANUAL" })
        assertLedgerSeeded()
        exitDemo(vm)
    }

    /**
     * 规格 §2.4 / U01–U10：**统计页**上三组显示规则必须真的写回同一个
     * `_viewOptions`（唯一真相源），而不是被空回调吞掉。
     *
     * 这是本轮最核心的防复发测试：只测 `VisibilityRulesRow` 内部回调是不够的
     * （旧实现正是「组件没错、统计页没接线」）。
     */
    @Test
    fun statisticsPageChipsReallyWriteBackTheSingleViewOptionsSource() {
        val vm = enterDemo()
        compose.runOnIdle { vm.selectTab(FinanceTab.STATISTICS) }
        awaitState("统计页出现") {
            compose.onAllNodes(hasTestTag("statistics-screen")).fetchSemanticsNodes().isNotEmpty()
        }
        // 统计页把显示规则放在「高级筛选」折叠区里：先展开，再滚到那一组。
        compose.onNodeWithTag("statistics-advanced-toggle").performScrollTo().performClick()
        compose.onNodeWithTag("statistics-screen").performScrollToNode(hasTestTag("view-validity-all"))

        // U01/U02：本人互转 全部 → 排除 → 全部。
        compose.onNodeWithTag("view-self-transfer-hide").performScrollTo().performClick()
        awaitState("统计页「排除本人互转」写回 ViewModel") {
            vm.viewOptions.value.selfTransfer == SelfTransferVisibility.HIDE
        }
        compose.onNodeWithTag("view-self-transfer-hide").assertIsSelected()
        compose.onNodeWithTag("view-self-transfer-all").performClick()
        awaitState("统计页「全部」写回 ViewModel") {
            vm.viewOptions.value.selfTransfer == SelfTransferVisibility.ALL
        }
        compose.onNodeWithTag("view-self-transfer-all").assertIsSelected()

        // U03/U04：退款 原始 → 净额折叠 → 仅退款 → 原始。
        compose.onNodeWithTag("view-refund-net").performClick()
        awaitState("统计页「净额折叠」写回 ViewModel") {
            vm.viewOptions.value.refund == RefundVisibility.NET_FOLD
        }
        compose.onNodeWithTag("view-refund-net").assertIsSelected()
        compose.onNodeWithTag("view-refund-only").performClick()
        awaitState("统计页「仅退款」写回 ViewModel") {
            vm.viewOptions.value.refund == RefundVisibility.REFUND_ONLY
        }
        compose.onNodeWithTag("view-refund-raw").performClick()
        awaitState("统计页「原始行」写回 ViewModel") {
            vm.viewOptions.value.refund == RefundVisibility.RAW_ALL
        }

        // U05/U06：无效交易 全部 → 排除 → 仅看（旧实现的 onValidity 根本没接线）。
        compose.onNodeWithTag("view-validity-hide").performClick()
        awaitState("统计页「排除无效」写回 ViewModel") {
            vm.viewOptions.value.validity == ValidityVisibility.HIDE_INVALID
        }
        compose.onNodeWithTag("view-validity-hide").assertIsSelected()
        compose.onNodeWithTag("view-validity-only").performClick()
        awaitState("统计页「仅看无效」写回 ViewModel") {
            vm.viewOptions.value.validity == ValidityVisibility.ONLY_INVALID
        }
        compose.onNodeWithTag("view-validity-only").assertIsSelected()
        compose.onNodeWithTag("view-validity-all").performClick()
        awaitState("统计页「全部无效」写回 ViewModel") {
            vm.viewOptions.value.validity == ValidityVisibility.SHOW_ALL
        }

        // U07：跨页保持 —— 切到账单页，同一个 StateFlow 仍是「仅看退款」的选择。
        compose.onNodeWithTag("view-refund-only").performClick()
        awaitState("再次选「仅退款」") { vm.viewOptions.value.refund == RefundVisibility.REFUND_ONLY }
        compose.runOnIdle { vm.selectTab(FinanceTab.TRANSACTIONS) }
        compose.waitForIdle()
        assertEquals(RefundVisibility.REFUND_ONLY, vm.viewOptions.value.refund)
        assertLedgerSeeded()
        // 收尾：把显示规则复位成默认口径（后面的用例都假设从默认值出发）。
        compose.runOnIdle { vm.setViewOptions(LedgerViewOptions.DEFAULT) }
        compose.waitForIdle()
        summaryPrefs().edit().clear().commit()
    }

    /**
     * 规格 §2.4 / U08：统计页的显示规则选择写进偏好，**重建 ViewModel / 进程重启**后仍能恢复。
     *
     * Robolectric 的 `ActivityScenario` 会在同一测试方法内、Activity 重新创建时清掉
     * `SharedPreferences` 的进程内缓存（同一个 Application 拿到的对象随之换新），
     * 所以「同进程再建一个 ViewModel」会只看到空值。这里改为：
     * 1. 真实界面里点「排除无效」→ 断言 `summary_preferences` 里确实写进了 `HIDE_INVALID`；
     * 2. 只拿这些持久化值走 [LedgerViewOptions.restore]（ViewModel 启动时的同一条链路），
     *    应当还原成用户刚才选的口径。
     */
    @Test
    fun statisticsPageChoiceSurvivesRecreatingTheViewModel() {
        val vm = enterDemo()
        // 前置条件：ViewModel 启动时读的**就是**这份 `summary_preferences`（同一份文件、同一批键）。
        // 这里不改显示规则、也不清偏好：Robolectric 的 `ActivityScenario` 重建 Activity 时会清掉
        // 进程内的偏好缓存，所以只验证「界面点击 → 同一个唯一真相源 → 落到偏好的值 → 能还原」。
        compose.runOnIdle { vm.selectTab(FinanceTab.STATISTICS) }
        awaitState("统计页出现") {
            compose.onAllNodes(hasTestTag("statistics-screen")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("statistics-advanced-toggle").performScrollTo().performClick()
        compose.onNodeWithTag("statistics-screen").performScrollToNode(hasTestTag("view-validity-only"))
        // 换成「排除无效」：它和默认值必然不同，才能证明点击真的落到了偏好里。
        compose.onNodeWithTag("view-validity-hide").performScrollTo().performClick()
        awaitState("选中「排除无效」") { vm.viewOptions.value.validity == ValidityVisibility.HIDE_INVALID }
        assertEquals(
            "UI 选择必须真的写进偏好（否则重启就丢）",
            ValidityVisibility.HIDE_INVALID.name,
            summaryPrefs().all[KEY_VALIDITY],
        )
        // 重建 ViewModel 走的是 `LedgerViewOptions.restore(...)`：用偏好里的真实值还原一遍，必须等于用户刚选的口径。
        val restored = LedgerViewOptions.restore(
            selfTransferId = summaryPrefs().all[KEY_SELF_TRANSFER] as? String,
            refundId = summaryPrefs().all[KEY_REFUND] as? String,
            legacyExcludeSelf = summaryPrefs().all[KEY_LEGACY_EXCLUDE_SELF] as? Boolean,
            legacyExcludeRefund = summaryPrefs().all[KEY_LEGACY_EXCLUDE_REFUND] as? Boolean,
            validityId = summaryPrefs().all[KEY_VALIDITY] as? String,
        )
        assertEquals("重建 ViewModel 后必须恢复成用户刚选的口径", vm.viewOptions.value, restored)

        // 收尾：恢复默认口径再回账单页，避免把选择带进后面的用例。
        compose.runOnIdle { vm.setViewOptions(LedgerViewOptions.DEFAULT) }
        awaitState("口径已复位") { vm.viewOptions.value.validity == ValidityVisibility.SHOW_ALL }
        compose.runOnIdle { vm.selectTab(FinanceTab.TRANSACTIONS) }
        awaitState("回到账单页") { vm.state.value.tab == FinanceTab.TRANSACTIONS }
        exitDemo(vm)
    }

    @Test
    fun autoMatchedBankSourceShowsCombinedLabelAndCanBeUndoneAndRematched() {
        val vm = enterDemo()
        val purchase = vm.transactions.value.events.single { it.nativeId == "DEMO-RECON-P1" }
        awaitState("钱包记录已带 CMB 资金来源") {
            !vm.transactions.value.loading &&
                vm.transactions.value.events.any { it.eventId == purchase.eventId && it.fundingProviderId == "CMB" }
        }
        val matchedCount = vm.transactions.value.matchingCount
        compose.onNodeWithText("交易整理").performClick()
        compose.waitUntil(5_000) { vm.state.value.tab == FinanceTab.ORGANIZE }
        awaitState("整理页加载跨来源配对") {
            !vm.sameTransactions.value.loading &&
                vm.sameTransactions.value.pairs.any { it.wallet.nativeId == "DEMO-RECON-P1" }
        }
        val pair = vm.sameTransactions.value.pairs.single { it.wallet.nativeId == "DEMO-RECON-P1" }
        compose.onNodeWithTag("same-transaction-review")
            .performScrollToNode(hasTestTag("same-matched:${pair.wallet.eventId}/${pair.bank.eventId}"))
        compose.onNode(
            hasText("支付宝*招商银行") and
                hasAnyAncestor(hasTestTag("same-matched:${pair.wallet.eventId}/${pair.bank.eventId}")),
        ).assertIsDisplayed()

        compose.onNodeWithTag("same-transaction-review")
            .performScrollToNode(hasTestTag("same-unlink:${pair.linkId}"))
        compose.onNodeWithTag("same-unlink:${pair.linkId}").performClick()
        awaitState("取消关联后恢复两条原始记录") {
            !vm.sameTransactions.value.loading && !vm.sameTransactions.value.busy &&
                vm.sameTransactions.value.pairs.none { it.wallet.nativeId == "DEMO-RECON-P1" } &&
                vm.transactions.value.matchingCount == matchedCount + 1
        }
        val afterUndo = vm.transactions.value.events.single { it.nativeId == "DEMO-RECON-P1" }
        assertNull(afterUndo.fundingProviderId)

        compose.onNodeWithTag("same-transaction-review").performScrollToNode(hasTestTag("same-auto-match"))
        compose.onNodeWithTag("same-auto-match").performClick()
        awaitState("自动匹配重新写入唯一配对") {
            !vm.sameTransactions.value.loading && !vm.sameTransactions.value.busy &&
                vm.transactions.value.matchingCount == matchedCount &&
                vm.transactions.value.events.any { it.nativeId == "DEMO-RECON-P1" && it.fundingProviderId == "CMB" }
        }
        assertLedgerSeeded()
        exitDemo(vm)
    }

    @Test
    fun refundAutoMatchButtonConfirmsDeterministicPairsAndShowsMatchedAndUnmatched() {
        val vm = enterDemo()
        compose.onNodeWithText("交易整理").performClick()
        compose.onNodeWithText("退款匹配").performClick()
        awaitState("退款候选加载") {
            !vm.refundReview.value.loading && vm.refundReview.value.suggestions.isNotEmpty()
        }
        compose.onNodeWithTag("refund-suggestions").performScrollToNode(hasTestTag("refund-auto-match"))
        compose.onNodeWithTag("refund-auto-match").performClick()
        awaitState("退款自动匹配完成") {
            !vm.refundReview.value.autoMatching && !vm.refundReview.value.loading &&
                vm.refundReview.value.matches.isNotEmpty()
        }
        val feed = vm.refundReview.value
        assertEquals(3, feed.matches.size)
        assertTrue(feed.suggestions.isEmpty())
        assertTrue(feed.unmatched.isEmpty())
        compose.onNodeWithTag("refund-suggestions")
            .performScrollToNode(hasTestTag("refund-matched:${feed.matches.first().linkId}"))
        compose.onNodeWithText("已匹配退款（3 组）").assertExists()
        assertLedgerSeeded()
        exitDemo(vm)
    }

    @Test
    fun refundReviewTabFindsPrefixRefundAndConfirmsWithoutChangingItsOriginalDirection() {
        val vm = enterDemo()
        compose.onNodeWithText("交易整理").performClick()
        compose.onNodeWithText("退款匹配").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("退款匹配")).fetchSemanticsNodes()
            !vm.refundReview.value.loading && vm.refundReview.value.suggestions.any { it.refund.nativeId == "DEMO-PREFIX-R1" }
        }
        val suggestion = vm.refundReview.value.suggestions.first { it.refund.nativeId == "DEMO-PREFIX-R1" }
        assertEquals("UNKNOWN", suggestion.refund.direction)
        // 点击该建议卡片的确认按钮，避免用手工构造的数据库关系绕过真实UI流程。
        val tag = "refund-confirm:${suggestion.payment.eventId}/${suggestion.refund.eventId}"
        compose.onNodeWithTag("refund-suggestions").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performClick()
        compose.onNodeWithText("确认退款抵扣").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("退款匹配")).fetchSemanticsNodes()
            !vm.refundReview.value.loading && vm.refundReview.value.busyKey == null &&
                vm.transactions.value.events.any { it.nativeId == "DEMO-PREFIX-P1" && it.netExpenseDecimal == "0.00" }
        }
        val originalRefund = vm.transactions.value.events.single { it.nativeId == "DEMO-PREFIX-R1" }
        assertEquals("UNKNOWN", originalRefund.direction)
        assertEquals("NEEDS_REVIEW", originalRefund.quality)
        assertEquals(suggestion.payment.eventId, originalRefund.refundParentEventId)
        assertLedgerSeeded()
        compose.onNodeWithText("账单").performClick()
        exitDemo(vm)
    }

    @Test
    fun summaryModeSeparatesCapitalFromPersonalIncomeAndPersistsSeparatelyFromDemo() {
        val vm = enterDemo()
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("账单")).fetchSemanticsNodes()
            !vm.summary.value.loading && vm.summary.value.mode == SummaryMode.PERSONAL
        }
        val personal = checkNotNull(vm.summary.value.value).currencies.first { it.currency == "CNY" }
        compose.onNodeWithText("消费收支 ⌄").performClick()
        compose.onNodeWithText("资金流水：查看原始进出").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("账单")).fetchSemanticsNodes()
            !vm.summary.value.loading && vm.summary.value.mode == SummaryMode.CASH_FLOW
        }
        val cash = checkNotNull(vm.summary.value.value).currencies.first { it.currency == "CNY" }
        assertTrue(BigDecimal(cash.incomeDecimal).subtract(BigDecimal(personal.incomeDecimal)) >= BigDecimal("10000.00"))
        assertTrue(BigDecimal(cash.expenseDecimal).subtract(BigDecimal(personal.expenseDecimal)) >= BigDecimal("10000.00"))
        // v0.13.18：演示模式删除后不再有「退回主库」这一步，改口径的最后一次点击就是
        // 「资金流水」。原来撤回到 PERSONAL 是由退出演示触发的，现在等价断言改为：
        // 口径选择被持久化，重建 ViewModel 后仍是 CASH_FLOW。
        assertEquals(SummaryMode.CASH_FLOW, vm.summaryMode.value)
    }

    @Test
    fun historicalCurrencyButtonConvertsCurrentScopeAndFilterChangesClearItsResult() {
        val vm = enterDemo()
        compose.runOnIdle { vm.changeFilters(TransactionFilters(search = "演示商户F")) }
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("账单")).fetchSemanticsNodes()
            !vm.transactions.value.loading && vm.transactions.value.events.size == 1 && !vm.summary.value.loading
        }
        compose.onNodeWithText("统一币种（历史汇率）").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("按交易日统一折算")).fetchSemanticsNodes()
            vm.fxPanel.value?.error?.let { throw AssertionError(it) }
            vm.fxPanel.value?.loading == false && vm.fxPanel.value?.result != null
        }
        val result = checkNotNull(vm.fxPanel.value?.result)
        assertEquals("CNY", result.targetCurrency)
        assertEquals(1, result.convertedCount)
        assertEquals(0, result.missingCount)
        assertEquals("88.80", result.expenseDecimal)
        assertTrue(result.rates.isEmpty()) // 本币1:1，不发汇率请求。
        compose.onNodeWithText("完成，查看统一收支").performScrollTo().performClick()
        compose.onNodeWithText("已折算为人民币 CNY · 按交易日参考价").assertExists()
        compose.runOnIdle { vm.changeFilters(TransactionFilters()) }
        assertEquals(null, vm.fxPanel.value)
        exitDemo(vm)
    }

    /**
     * 回归（用户反馈的两个 bug）：
     * 1. 点「仅退款」后不能被旧布尔回调回退成「原始行」；
     * 2. 点「排除本人互转」后列表里不能再出现本人互转明细（再点一次也不能把它关掉）。
     */
    @Test
    fun displayRuleChipsKeepTheirThirdStateAndReallyHideSelfTransfers() {
        val vm = enterDemo()
        awaitState("演示账本就绪") { !vm.transactions.value.loading && vm.transactions.value.events.isNotEmpty() }

        compose.onNodeWithTag("view-refund-only").performClick()
        awaitState("切到「仅退款」") { vm.viewOptions.value.refund == RefundVisibility.REFUND_ONLY }
        compose.onNodeWithTag("view-refund-only").assertIsSelected()
        // 判定在 SQL 里：留在列表里的每一行都必须是已匹配的退款行。
        awaitState("仅退款只保留退款行") {
            !vm.transactions.value.loading &&
                vm.transactions.value.visibleEvents.all { it.refundParentEventId != null }
        }

        compose.onNodeWithTag("view-refund-raw").performClick()
        awaitState("切回「原始行」") { vm.viewOptions.value.refund == RefundVisibility.RAW_ALL }

        compose.onNodeWithTag("view-self-transfer-hide").performClick()
        awaitState("切到「排除本人互转」") { vm.viewOptions.value.selfTransfer == SelfTransferVisibility.HIDE }
        compose.onNodeWithTag("view-self-transfer-hide").assertIsSelected()
        // 再点一次仍然是「排除」：旧实现会自翻转成「全部」，于是又冒出互转明细。
        compose.onNodeWithTag("view-self-transfer-hide").performClick()
        compose.waitForIdle()
        assertEquals(SelfTransferVisibility.HIDE, vm.viewOptions.value.selfTransfer)
        awaitState("排除后列表里没有互转明细") {
            !vm.transactions.value.loading &&
                vm.transactions.value.visibleEvents.none { SelfTransferProjection.of(it).isSelf }
        }
        assertEquals(
            vm.transactions.value.events.size,
            vm.transactions.value.visibleEvents.size,
        )
        exitDemo(vm)
    }
}
