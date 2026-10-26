package com.relos.personalfinance

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.SummaryMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
            !vm.transactions.value.loading && vm.transactions.value.demoMode && vm.transactions.value.events.isNotEmpty()
        }
        return vm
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
        compose.onNodeWithContentDescription("修改本人互转标记：演示商户F（虚构）").performScrollTo().performClick()
        compose.onNodeWithText("确认为本人账户互转").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("账单")).fetchSemanticsNodes()
            vm.transactions.value.events.any { it.selfTransferDecision == "SELF" } &&
                !vm.summary.value.loading && vm.summary.value.value?.excludedSelfTransferCount == 1
        }
        val excluded = checkNotNull(vm.summary.value.value)
        val marked = vm.transactions.value.events.single { it.selfTransferDecision == "SELF" }
        compose.onNodeWithContentDescription("统计排除本人互转").assertIsOn().performClick().assertIsOff()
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
        compose.onAllNodes(hasContentDescription("修改", substring = true))[0].performClick()
        compose.onNodeWithText("教育").performClick()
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
    fun appConfirmsRefundAndBankSourceAndCanUndoTheBankLink() {
        val vm = enterDemo()
        val originalCount = vm.transactions.value.matchingCount
        val purchase = vm.transactions.value.events.single { it.nativeId == "DEMO-RECON-P1" }
        // 用真实 ViewModel 打开选定交易，之后点击实际整理界面，写入真实 Room 演示库。
        compose.runOnIdle { vm.openReconciliation(purchase) }
        fun awaitSheet(kind: LinkKind, linkCount: Int) {
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasText("交易整理")).fetchSemanticsNodes()
                val sheet = vm.reconciliation.value
                sheet != null && !sheet.loading && !sheet.busy && sheet.kind == kind && sheet.links.size == linkCount
            }
        }
        awaitSheet(LinkKind.REFUND, 0)
        compose.onAllNodesWithText("演示退款商店（虚构）").onLast().performScrollTo().performClick()
        compose.onNodeWithText("确认退款抵扣").performScrollTo().performClick()
        awaitSheet(LinkKind.REFUND, 1)
        compose.onNodeWithText("跨平台同笔").performScrollTo().performClick()
        awaitSheet(LinkKind.SAME_TRANSACTION, 1)
        compose.onAllNodesWithText("演示退款商店（虚构）").onLast().performScrollTo().performClick()
        compose.onNodeWithText("确认同一笔交易").performScrollTo().performClick()
        awaitSheet(LinkKind.SAME_TRANSACTION, 2)
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("交易整理")).fetchSemanticsNodes()
            vm.transactions.value.events.any { it.eventId == purchase.eventId && it.fundingProviderId == "CMB" && it.netExpenseDecimal == "0.00" } &&
                vm.transactions.value.matchingCount == originalCount - 1
        }
        val bankLink = checkNotNull(vm.reconciliation.value).links.single { it.link.kind == "SAME_TRANSACTION" }.link.linkId
        compose.runOnIdle { vm.unlinkReconciliation(bankLink) }
        awaitSheet(LinkKind.SAME_TRANSACTION, 1)
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("交易整理")).fetchSemanticsNodes()
            vm.transactions.value.matchingCount == originalCount && vm.transactions.value.events.any { it.eventId == purchase.eventId && it.fundingProviderId == null && it.netExpenseDecimal == "0.00" }
        }
        assertEquals(0, runBlocking { FinanceDatabase.get(compose.activity.applicationContext).dao().eventCount() })
        compose.runOnIdle { vm.closeReconciliation() }
        exitDemo(vm)
    }

    @Test
    fun refundReviewTabFindsPrefixRefundAndConfirmsWithoutChangingItsOriginalDirection() {
        val vm = enterDemo()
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
}
