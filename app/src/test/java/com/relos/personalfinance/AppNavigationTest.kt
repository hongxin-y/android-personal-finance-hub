package com.relos.personalfinance

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.RefundVisibility
import com.relos.personalfinance.data.SelfTransferProjection
import com.relos.personalfinance.data.SelfTransferVisibility
import com.relos.personalfinance.data.SummaryMode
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.math.BigDecimal

/** 真实 Activity + ViewModel + Room；不为断言额外打开仍在被 UI 使用的 SQLite 连接。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-notnight")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppNavigationTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private var activeJob: Job? = null
    private val databaseIsolation = object : ExternalResource() {
        override fun before() { resetDatabaseSingleton() }
        override fun after() {
            activeJob?.let { job ->
                job.cancel()
                val deadline = System.nanoTime() + 3_000_000_000L
                while (!job.isCompleted && System.nanoTime() < deadline) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    Thread.sleep(10)
                }
            }
            resetDatabaseSingleton()
        }
    }
    @get:Rule val rules: TestRule = RuleChain.outerRule(databaseIsolation).around(compose)

    private fun resetDatabaseSingleton() {
        // Robolectric 每个用例会重置原生连接表，自定义单例也需按测试生命周期释放。
        val field = FinanceDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }
        (field.get(null) as? FinanceDatabase)?.close()
        field.set(null, null)
    }

    private fun enterDemo(): MainViewModel {
        val vm = ViewModelProvider(compose.activity)[MainViewModel::class.java]
        activeJob = vm.viewModelScope.coroutineContext[Job]
        compose.onNodeWithText("＋ 导入账单").performClick()
        compose.onNodeWithText("进入演示模式").performScrollTo().performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("账单")).fetchSemanticsNodes()
            !vm.transactions.value.loading && vm.transactions.value.demoMode && vm.state.value.demoMode && vm.transactions.value.events.isNotEmpty()
        }
        compose.waitForIdle()
        return vm
    }

    /**
     * 等待 ViewModel 的后台任务完成：Robolectric 的主 Looper 需要显式 idle，
     * 仅靠 Compose waitUntil 不会推进从 IO 恢复的协程。
     */
    private fun awaitState(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (System.nanoTime() < deadline) {
            compose.runOnIdle { }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("等待超时：$description")
    }

    private fun exitDemo(vm: MainViewModel) {
        compose.onNodeWithText("退出演示").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("账单")).fetchSemanticsNodes()
            !vm.transactions.value.loading && !vm.transactions.value.demoMode &&
                !vm.summary.value.loading && !vm.summary.value.demoMode &&
                compose.onAllNodes(hasText("导入第一份账单")).fetchSemanticsNodes().isNotEmpty()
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
        assertEquals(0, included.excludedSelfTransferCount)
        val oldOut = BigDecimal(excluded.currencies.first { it.currency == "CNY" }.expenseDecimal)
        val newOut = BigDecimal(included.currencies.first { it.currency == "CNY" }.expenseDecimal)
        assertEquals(0, newOut.subtract(oldOut).compareTo(BigDecimal(marked.amountDecimal)))
        assertEquals(0, runBlocking { FinanceDatabase.get(compose.activity.applicationContext).dao().eventCount() })
        compose.onNodeWithContentDescription("统计排除本人互转").performClick().assertIsOn()
        exitDemo(vm)
        compose.onNodeWithContentDescription("统计排除本人互转").assertIsOn()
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
        assertEquals(0, runBlocking { FinanceDatabase.get(compose.activity.applicationContext).dao().eventCount() })
        exitDemo(vm)
    }

    @Test
    fun autoMatchedBankSourceShowsCombinedLabelAndCanBeUndoneAndRematched() {
        val vm = enterDemo()
        val purchase = vm.transactions.value.events.single { it.nativeId == "DEMO-RECON-P1" }
        // 演示库导入后会自动匹配唯一跨来源同笔：钱包记录已带 CMB 资金来源。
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
        assertEquals(0, runBlocking { FinanceDatabase.get(compose.activity.applicationContext).dao().eventCount() })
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
        assertEquals(0, runBlocking { FinanceDatabase.get(compose.activity.applicationContext).dao().eventCount() })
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
        assertEquals(0, runBlocking { FinanceDatabase.get(compose.activity.applicationContext).dao().eventCount() })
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
        exitDemo(vm)
        assertEquals(SummaryMode.PERSONAL, vm.summaryMode.value)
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
