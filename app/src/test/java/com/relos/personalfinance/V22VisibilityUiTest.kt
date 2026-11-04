package com.relos.personalfinance

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.relos.personalfinance.data.CurrencySummary
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.HiddenVisibility
import com.relos.personalfinance.data.LedgerViewOptions
import com.relos.personalfinance.data.TransactionSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * v0.15：账单页「列表可见性」入口的界面验收（规格 5：高级筛选里能显示隐藏交易、能只看隐藏交易）。
 *
 * 这里只验证**入口与单源写回**：点击后必须把选择写回 `LedgerViewOptions`（唯一状态源），
 * 而不是各自保存一份布尔。金额口径由 `V21ListVisibilityTest` 覆盖。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-notnight")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class V22VisibilityUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun hiddenRulesAreCollapsedByDefaultAndWriteBackTheSingleOptionSource() {
        var options by mutableStateOf(LedgerViewOptions.DEFAULT)
        compose.setContent {
            FinanceTheme {
                TransactionsScreen(
                    feed = feed(hiddenCount = 2),
                    filters = TransactionFilters(),
                    enriching = false,
                    enrichmentNotice = null,
                    onFilters = {},
                    onImport = {},
                    onEvent = {},
                    onCategory = {},
                    onLoadMore = {},
                    viewOptions = options,
                    onViewOptions = { options = it },
                    stats = summary(),
                )
            }
        }

        // 收起状态：三态 chip 不在树上，但入口本身可见，并且带着「已隐藏 2」。
        compose.onNodeWithTag("view-hidden-only").assertDoesNotExist()
        compose.onNodeWithTag("view-hidden-rules-toggle").assertIsDisplayed()
        compose.onNodeWithText("列表可见性（已隐藏 2）", substring = true).assertIsDisplayed()

        compose.onNodeWithTag("view-hidden-rules-toggle").performClick()
        compose.onNodeWithTag("view-hidden-only").assertIsDisplayed()
        compose.onNodeWithTag("view-hidden-all").assertIsDisplayed()

        compose.onNodeWithTag("view-hidden-only").performClick()
        compose.runOnIdle { assertEquals(HiddenVisibility.ONLY_HIDDEN, options.hidden) }

        compose.onNodeWithTag("view-hidden-all").performClick()
        compose.runOnIdle { assertEquals(HiddenVisibility.SHOW_ALL, options.hidden) }
        compose.onNodeWithTag("view-hidden-hide").performClick()
        compose.runOnIdle { assertEquals(HiddenVisibility.HIDE_HIDDEN, options.hidden) }
    }

    @Test
    fun nonContributingRuleIsAToggleThatWritesBackToTheSameOptions() {
        var options by mutableStateOf(LedgerViewOptions.DEFAULT)
        compose.setContent {
            FinanceTheme {
                TransactionsScreen(
                    feed = feed(hiddenCount = 0),
                    filters = TransactionFilters(),
                    enriching = false,
                    enrichmentNotice = null,
                    onFilters = {},
                    onImport = {},
                    onEvent = {},
                    onCategory = {},
                    onLoadMore = {},
                    viewOptions = options,
                    onViewOptions = { options = it },
                    stats = summary(),
                )
            }
        }

        compose.onNodeWithTag("view-hidden-rules-toggle").performClick()
        compose.onNodeWithTag("view-non-contributing-toggle").assertIsOff()
        compose.onNodeWithTag("view-non-contributing-toggle").performClick()
        compose.runOnIdle { assertTrue("规则开关必须写回同一个状态源", options.hideNonContributing) }
        compose.onNodeWithTag("view-non-contributing-toggle").assertIsOn()

        compose.onNodeWithTag("view-non-contributing-toggle").performClick()
        compose.runOnIdle { assertEquals(false, options.hideNonContributing) }
    }

    private fun summary() = TransactionSummary(
        matchingCount = 1,
        includedCount = 1,
        currencies = listOf(CurrencySummary("CNY", "0.00", "15.00", 1)),
    )

    private fun feed(hiddenCount: Int) = TransactionFeed(
        events = listOf(event()),
        matchingCount = 1,
        months = listOf("2026-10"),
        loading = false,
        hiddenCount = hiddenCount,
    )

    private fun event() = EventWithProvenance(
        eventId = "demo-coffee", providerId = "WECHAT", occurredAtText = "2026-10-26 16:00:00",
        direction = "OUT", amountDecimal = "15.00", currency = "CNY", status = "支付成功", eventType = "TRANSACTION",
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name, nativeId = "DEMO-COFFEE", documentId = "demo-document",
        sourceRowNumber = 19, fileName = "demo.xlsx", fileSha256 = "a".repeat(64), rowParserVersion = 2,
        merchant = "示例咖啡店", product = "拿铁咖啡", paymentMethod = "零钱", transactionType = "商户消费",
        suggestedCategory = "FOOD", categoryOrigin = "RULE", effectiveCategory = "FOOD", effectiveCategoryOrigin = "RULE",
    )
}
