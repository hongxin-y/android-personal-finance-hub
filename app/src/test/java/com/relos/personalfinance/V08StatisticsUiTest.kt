package com.relos.personalfinance

import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.StatisticsCalculator
import com.relos.personalfinance.data.StatisticsDateRange
import com.relos.personalfinance.data.StatisticsFilters
import com.relos.personalfinance.data.StatisticsRange
import com.relos.personalfinance.data.StatisticsSnapshot
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionSummaryRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * v0.8 本地 UI 验收（Robolectric + Compose，不是真机验收）：
 *
 * - 统计页显示热力图、分类/商户汇总、样本范围与可删除 chips；
 * - 时间段 chip 点击会下发新的筛选条件（由 ViewModel 解析后下推 SQL）；
 * - 统计卡与列表之间的**分界线可以拖动**收起/展开，全程不点任何按钮。
 *
 * 所有金额/商户均为虚构合成数据。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-notnight")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class V08StatisticsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun statisticsScreenShowsSampleRangeHeatmapGroupsAndChips() {
        val filters = StatisticsFilters(
            range = StatisticsRange.LAST_30_DAYS,
            merchant = "示例咖啡店",
            excludeSelfTransfers = true,
        )
        val snapshot = StatisticsCalculator.calculate(
            rows = listOf(
                row("a", "2026-10-01 09:00:00", "15.00", "OUT", "示例咖啡店", "FOOD"),
                row("b", "2026-10-02 19:00:00", "88.00", "OUT", "示例超市", "GROCERIES"),
                row("c", "2026-10-03 10:00:00", "1000.00", "IN", "示例公司", "INCOME"),
            ),
        )
        compose.setContent {
            FinanceTheme {
                StatisticsScreen(
                    feed = StatisticsFeed(
                        demoMode = false,
                        filters = filters,
                        dateRange = StatisticsDateRange("2026-09-16", "2026-10-15"),
                        snapshot = snapshot,
                        loading = false,
                    ),
                    onFilters = {},
                    onReset = {},
                    onOpenMerchant = {},
                )
            }
        }

        compose.onNodeWithTag("statistics-screen").assertIsDisplayed()
        compose.onNodeWithText("统计").assertIsDisplayed()
        // 样本范围与可删除 chips。
        compose.onNodeWithTag("statistics-sample-range").assertIsDisplayed()
        compose.onNodeWithTag("statistics-chip-商户").assertIsDisplayed()
        compose.onNodeWithTag("statistics-chip-时间段").assertIsDisplayed()
        // 热力图与分类/商户汇总图。
        compose.onNodeWithTag("statistics-screen").performScrollToNode(hasTestTag("statistics-heatmap"))
        compose.onNodeWithTag("statistics-heatmap").assertIsDisplayed()
        compose.onNodeWithTag("statistics-screen").performScrollToNode(hasTestTag("statistics-groups"))
        compose.onNodeWithTag("statistics-groups").assertIsDisplayed()
        compose.onNodeWithText("示例咖啡店").assertExists()
        // 币种分别展示（CNY 单独一行，不跨币种相加）。
        compose.onNodeWithTag("statistics-screen").performScrollToNode(hasTestTag("statistics-fx-button"))
        compose.onNodeWithTag("statistics-fx-button").assertIsDisplayed()
    }

    @Test
    fun rangeChipAndChipRemovalSendNewFilters() {
        var last: StatisticsFilters? = null
        val filters = StatisticsFilters(merchant = "示例咖啡店", range = StatisticsRange.ALL)
        compose.setContent {
            FinanceTheme {
                StatisticsScreen(
                    feed = StatisticsFeed(
                        demoMode = false,
                        filters = filters,
                        dateRange = null,
                        snapshot = StatisticsSnapshot(sampleCount = 1, includedCount = 1),
                        loading = false,
                    ),
                    onFilters = { last = it },
                    onReset = {},
                    onOpenMerchant = {},
                )
            }
        }
        compose.onNodeWithTag("statistics-range-LAST_7_DAYS").performClick()
        assertEquals(StatisticsRange.LAST_7_DAYS, last?.range)
        compose.onNodeWithTag("statistics-chip-商户").performClick()
        assertEquals("", last?.merchant)
    }

    @Test
    fun emptyStatisticsAreReadableInsteadOfBlank() {
        compose.setContent {
            FinanceTheme {
                StatisticsScreen(
                    feed = StatisticsFeed(
                        demoMode = false,
                        filters = StatisticsFilters(),
                        dateRange = null,
                        snapshot = StatisticsSnapshot(),
                        loading = false,
                    ),
                    onFilters = {},
                    onReset = {},
                    onOpenMerchant = {},
                )
            }
        }
        compose.onNodeWithText("这个筛选范围还没有记录：可以放宽时间段、清空商户或换个来源。").assertIsDisplayed()
        compose.onNodeWithText("没有可计入的记录（被排除的本人互转、待核对或失败记录不计入）。").assertExists()
        compose.onNodeWithTag("statistics-screen").performScrollToNode(hasTestTag("statistics-heatmap"))
        compose.onNodeWithTag("statistics-heatmap").assertIsDisplayed()
        // 空数据也有可读说明，不是一片空白。
        compose.onNodeWithText("当前范围内没有可计入的记录").assertExists()
    }

    @Test
    fun draggingTheDividerCollapsesAndExpandsWithoutClickingAnyButton() {
        compose.setContent {
            FinanceTheme {
                TransactionsScreen(
                    feed = sampleFeed(),
                    filters = TransactionFilters(),
                    enriching = false,
                    enrichmentNotice = null,
                    onFilters = {},
                    onImport = {},
                    onEvent = {},
                    onCategory = {},
                    onLoadMore = {},
                    stats = sampleSummary(),
                )
            }
        }
        compose.onNodeWithTag("summary-card-expanded").assertIsDisplayed()
        // 主路径：按住分界线向上拖 -> 收起。
        compose.onNodeWithTag("summary-divider").performTouchInput {
            swipe(start = center, end = center + Offset(0f, -260f), durationMillis = 120)
        }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("summary-card-compact")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("summary-card-compact").assertIsDisplayed()
        // 向下拖 -> 展开。
        compose.onNodeWithTag("summary-divider").performTouchInput {
            swipe(start = center, end = center + Offset(0f, 260f), durationMillis = 120)
        }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("summary-card-expanded")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("summary-card-expanded").assertIsDisplayed()
        // 分界线有明确的无障碍说明（向上拖收起 / 向下拖展开）。
        val description = compose.onNodeWithTag("summary-divider")
            .fetchSemanticsNode().config
            .getOrNull(SemanticsProperties.ContentDescription)
            .orEmpty()
            .joinToString()
        assertTrue(description.contains("分界线"))
        assertTrue(description.contains("向上拖动收起"))
    }

    @Test
    fun clickingTheMerchantNameStartsAMerchantFilter() {
        var merchant: String? = null
        compose.setContent {
            FinanceTheme {
                TransactionsScreen(
                    feed = sampleFeed(),
                    filters = TransactionFilters(),
                    enriching = false,
                    enrichmentNotice = null,
                    onFilters = {},
                    onImport = {},
                    onEvent = {},
                    onCategory = {},
                    onLoadMore = {},
                    onMerchantFilter = { merchant = it },
                    stats = sampleSummary(),
                )
            }
        }
        compose.onNodeWithTag("merchant-filter:evt-food").performClick()
        assertEquals("示例咖啡店", merchant)
    }

    @Test
    fun listOffersSelfTransferToggleAndRemovableMerchantChip() {
        var last: TransactionFilters? = null
        compose.setContent {
            FinanceTheme {
                TransactionsScreen(
                    feed = sampleFeed(),
                    filters = TransactionFilters(),
                    enriching = false,
                    enrichmentNotice = null,
                    onFilters = { last = it },
                    onImport = {},
                    onEvent = {},
                    onCategory = {},
                    onLoadMore = {},
                    stats = sampleSummary(),
                )
            }
        }
        // 一键「只看本人互转」（含朝朝宝转入/转出）。
        compose.onNodeWithTag("filter-self-transfer-toggle").performClick()
        assertEquals(true, last?.selfTransferOnly)
    }

    @Test
    fun activeMerchantFilterShowsARemovableChip() {
        var last: TransactionFilters? = null
        compose.setContent {
            FinanceTheme {
                TransactionsScreen(
                    feed = sampleFeed(),
                    filters = TransactionFilters(merchant = "示例咖啡店", selfTransferOnly = true),
                    enriching = false,
                    enrichmentNotice = null,
                    onFilters = { last = it },
                    onImport = {},
                    onEvent = {},
                    onCategory = {},
                    onLoadMore = {},
                    stats = sampleSummary(),
                )
            }
        }
        compose.onNodeWithTag("filter-chip-merchant").assertIsDisplayed().performClick()
        assertEquals(null, last?.merchant)
        compose.onNodeWithTag("filter-chip-self-transfer").assertIsDisplayed().performClick()
        assertEquals(false, last?.selfTransferOnly)
    }

    // ------------------------------------------------------------------ 数据

    private fun row(
        id: String,
        date: String,
        amount: String,
        direction: String,
        merchant: String,
        category: String,
    ) = TransactionSummaryRow(
        eventId = id,
        providerId = "ALIPAY",
        amountDecimal = amount,
        currency = "CNY",
        direction = direction,
        status = "交易成功",
        eventType = "TRANSACTION",
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
        occurredAtText = date,
        merchant = merchant,
        effectiveCategory = category,
    )

    private fun sampleFeed(): TransactionFeed = TransactionFeed(
        demoMode = false,
        filters = TransactionFilters(),
        events = listOf(
            EventWithProvenance(
                eventId = "evt-food",
                providerId = "ALIPAY",
                occurredAtText = "2026-10-01 09:00:00",
                direction = "OUT",
                amountDecimal = "15.00",
                currency = "CNY",
                status = "交易成功",
                eventType = "TRANSACTION",
                quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
                nativeId = null,
                documentId = null,
                sourceRowNumber = null,
                fileName = null,
                fileSha256 = null,
                rowParserVersion = null,
                merchant = "示例咖啡店",
                product = "拿铁咖啡",
                transactionType = "支付",
                suggestedCategory = "FOOD",
                categoryOrigin = CategoryOrigin.BILL,
                effectiveCategory = "FOOD",
                effectiveCategoryOrigin = CategoryOrigin.BILL,
            ),
        ),
        matchingCount = 1,
        months = listOf("2026-10"),
        limit = 200,
        loading = false,
    )

    private fun sampleSummary() = com.relos.personalfinance.data.TransactionSummary(
        matchingCount = 1,
        includedCount = 1,
        currencies = listOf(
            com.relos.personalfinance.data.CurrencySummary(
                currency = "CNY",
                incomeDecimal = "0.00",
                expenseDecimal = "15.00",
                includedCount = 1,
            ),
        ),
    )

    @Suppress("unused")
    private val mode = SummaryMode.PERSONAL
}
