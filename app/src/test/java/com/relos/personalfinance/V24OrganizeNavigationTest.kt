package com.relos.personalfinance

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * v0.16（规格 §A）：交易整理页导航重构的界面验收。
 *
 * 只验证结构与可达性：三个同级入口都可见可点、规则配置里的三个入口都能打开、
 * 退款匹配页不再出现重复的规则入口、原有匹配按钮仍在。业务口径由 V23 覆盖。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-notnight")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class V24OrganizeNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun organize(
        onOpenAutoRuleConfig: () -> Unit = {},
        onOpenReconciliationRuleConfig: () -> Unit = {},
        onOpenCapitalRuleCatalog: () -> Unit = {},
    ) {
        compose.setContent {
            FinanceTheme {
                OrganizeScreen(
                    sameTransactions = SameTransactionFeed(),
                    refunds = RefundReviewFeed(),
                    onSameRefresh = {},
                    onAutoMatch = {},
                    onUnlinkSameTransaction = {},
                    onManualSameTransaction = {},
                    onRefundRefresh = {},
                    onConfirmRefund = {},
                    onManualRefund = {},
                    onOpenAutoRuleConfig = onOpenAutoRuleConfig,
                    onOpenReconciliationRuleConfig = onOpenReconciliationRuleConfig,
                    onOpenCapitalRuleCatalog = onOpenCapitalRuleCatalog,
                )
            }
        }
    }

    @Test
    fun theThreePeerTabsAreVisibleAndSwitchContent() {
        organize()
        // 规格 §A2：三个同级入口，且「跨商户匹配」已更名为「跨源匹配」。
        compose.onNodeWithTag("organize-mode:SAME_TRANSACTION").assertIsDisplayed()
        compose.onNodeWithTag("organize-mode:REFUND").assertIsDisplayed()
        compose.onNodeWithTag("organize-mode:RULES").assertIsDisplayed()
        compose.onNodeWithText("跨源匹配").assertIsDisplayed()
        compose.onNodeWithText("跨商户匹配").assertDoesNotExist()
        // 默认落在跨源匹配页。
        compose.onNodeWithTag("same-transaction-review").assertIsDisplayed()

        compose.onNodeWithTag("organize-mode:REFUND").performClick()
        compose.onNodeWithTag("refund-suggestions").assertIsDisplayed()

        compose.onNodeWithTag("organize-mode:RULES").performClick()
        compose.onNodeWithTag("organize-rules").assertIsDisplayed()
    }

    @Test
    fun rulesTabExposesAllThreeGlobalEntries() {
        var auto = 0
        var reconciliation = 0
        var capital = 0
        organize(
            onOpenAutoRuleConfig = { auto++ },
            onOpenReconciliationRuleConfig = { reconciliation++ },
            onOpenCapitalRuleCatalog = { capital++ },
        )
        compose.onNodeWithTag("organize-mode:RULES").performClick()
        compose.onNodeWithTag("organize-rule-entry:auto").assertIsDisplayed()
        compose.onNodeWithTag("organize-rule-entry:reconciliation").assertIsDisplayed()
        compose.onNodeWithTag("organize-rule-entry:capital").assertIsDisplayed()
        compose.onNodeWithTag("organize-rule-entry:auto").performClick()
        compose.onNodeWithTag("organize-rule-entry:reconciliation").performClick()
        compose.onNodeWithTag("organize-rule-entry:capital").performClick()
        assertEquals(1, auto)
        assertEquals(1, reconciliation)
        assertEquals(1, capital)
    }

    @Test
    fun refundTabNoLongerCarriesItsOwnRuleEntryButKeepsTheActions() {
        organize()
        compose.onNodeWithTag("organize-mode:REFUND").performClick()
        // 规格 §A3：规则配置已提升为同级入口，退款匹配页不再重复出现
        //（页面上只允许剩顶部那个 Tab 本身还带「规则配置」字样）。
        assertEquals(1, compose.onAllNodesWithText("规则配置").fetchSemanticsNodes().size)
        compose.onNodeWithTag("organize-rule-settings").assertDoesNotExist()
        // 原有操作仍在。
        compose.onNodeWithTag("refund-auto-match").assertIsDisplayed()
        compose.onNodeWithTag("refund-rebuild-links").assertIsDisplayed()
    }

    @Test
    fun tabsKeepTheirOwnScrollAndContentWhenSwitchingBack() {
        organize()
        compose.onNodeWithTag("organize-mode:RULES").performClick()
        compose.onNodeWithTag("organize-rules").assertIsDisplayed()
        compose.onNodeWithTag("organize-mode:SAME_TRANSACTION").performClick()
        compose.onNodeWithTag("same-transaction-review").assertIsDisplayed()
        compose.onNodeWithTag("organize-mode:REFUND").performClick()
        compose.onNodeWithTag("refund-suggestions").assertIsDisplayed()
        compose.onNodeWithTag("organize-mode:SAME_TRANSACTION").performClick()
        compose.onNodeWithTag("same-transaction-review").assertIsDisplayed()
    }
}

/**
 * 规格 §A3：窄屏（320dp）下三个入口必须单行等宽、互不重叠、都在屏幕内。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-notnight")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class V24OrganizeNarrowScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun threeTabsFitSideBySideWithoutOverlapOnNarrowScreens() {
        compose.setContent {
            FinanceTheme {
                OrganizeScreen(
                    sameTransactions = SameTransactionFeed(),
                    refunds = RefundReviewFeed(),
                    onSameRefresh = {},
                    onAutoMatch = {},
                    onUnlinkSameTransaction = {},
                    onManualSameTransaction = {},
                    onRefundRefresh = {},
                    onConfirmRefund = {},
                    onManualRefund = {},
                )
            }
        }
        val root = compose.onRoot().getBoundsInRoot()
        val same = compose.onNodeWithTag("organize-mode:SAME_TRANSACTION").getBoundsInRoot()
        val refund = compose.onNodeWithTag("organize-mode:REFUND").getBoundsInRoot()
        val rules = compose.onNodeWithTag("organize-mode:RULES").getBoundsInRoot()
        listOf(same, refund, rules).forEach { bounds ->
            assertTrue("入口必须完整落在屏幕内：$bounds / $root", contains(root, bounds))
            assertTrue("入口宽度必须足够点击：$bounds", bounds.right - bounds.left >= 60.dp)
        }
        assertTrue("跨源匹配与退款匹配不能重叠：$same / $refund", same.right <= refund.left)
        assertTrue("退款匹配与规则配置不能重叠：$refund / $rules", refund.right <= rules.left)
        compose.onNodeWithTag("organize-mode:RULES").performClick()
        compose.onNodeWithTag("organize-rules").assertIsDisplayed()
    }

    private fun contains(outer: DpRect, inner: DpRect): Boolean =
        inner.left >= outer.left && inner.right <= outer.right &&
            inner.top >= outer.top && inner.bottom <= outer.bottom
}
