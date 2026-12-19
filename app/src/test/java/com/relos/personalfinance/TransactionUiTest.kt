package com.relos.personalfinance

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.onNodeWithTag
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.AmountSplitPart
import com.relos.personalfinance.data.CustomCategory
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.LedgerViewOptions
import com.relos.personalfinance.data.RefundVisibility
import com.relos.personalfinance.data.RefundBreakdown
import com.relos.personalfinance.data.RefundPart
import com.relos.personalfinance.data.SelfTransferVisibility
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.CurrencySummary
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.data.SelfTransferDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.math.BigDecimal

/** 本机 Android/Compose 交互测试，所有商户与金额均为虚构，不代表手机验收。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-notnight")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TransactionUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun summaryCanBePulledUpAndExpandedWithoutLosingItsAmounts() {
        compose.setContent { FinanceTheme { TransactionsScreen(sampleFeed(), TransactionFilters(), false, null, {}, {}, {}, {}, {}, viewOptions = LedgerViewOptions.DEFAULT, onViewOptions = {}, stats = sampleSummary()) } }
        compose.onNodeWithContentDescription("收起统计与筛选").assertIsDisplayed()
        saveScreenshot("summary-expanded.png")
        compose.onNodeWithTag("transaction-list").performTouchInput { swipeUp() }
        compose.onNodeWithContentDescription("展开统计与筛选").assertIsDisplayed()
        compose.onNodeWithText("¥88.50").assertIsDisplayed()
        compose.onNodeWithText("收入").assertIsDisplayed()
        compose.onNodeWithText("净支出").assertIsDisplayed()
        compose.onNodeWithText("参与 4 笔", substring = true).assertDoesNotExist()
        compose.onNodeWithText("排除本人互转").assertDoesNotExist()
        compose.onNodeWithText("全部平台  ⌄").assertDoesNotExist()
        saveScreenshot("summary-collapsed.png")
        compose.onNodeWithContentDescription("展开统计与筛选").performClick()
        compose.onNodeWithContentDescription("统计排除本人互转").assertIsDisplayed()
        compose.onNodeWithText("参与 4 笔", substring = true).assertIsDisplayed()
    }

    /**
     * 用户 v0.7 要求：收起/展开的**主路径是滚动交易列表**，不是拖动统计卡上的横杠。
     * 这里完全不碰卡片横杠：上滑列表收起，回到列表顶部（下拉）自动恢复完整标题与筛选。
     */
    @Test
    fun scrollingTheListCollapsesAndReturningToTopRestoresTitleAndFilters() {
        compose.setContent {
            FinanceTheme { TransactionsScreen(sampleFeed(), TransactionFilters(), false, null, {}, {}, {}, {}, {}, viewOptions = LedgerViewOptions.DEFAULT, onViewOptions = {}, stats = sampleSummary(income = "120.00")) }
        }
        // 展开态：完整标题、筛选、收入金额与滚动提示都在。
        compose.onNodeWithTag("summary-card-expanded").assertIsDisplayed()
        compose.onNodeWithText("账单").assertIsDisplayed()
        compose.onNodeWithText("全部平台  ⌄").assertIsDisplayed()
        compose.onNodeWithText("上滑交易列表收起为仅收入/支出 · 回到列表顶部恢复完整标题与筛选").assertIsDisplayed()
        compose.onNodeWithText("¥120.00").assertIsDisplayed()

        // 上滑交易列表 -> 统计卡收起为仅收入/支出，标题与筛选隐藏。
        compose.onNodeWithTag("transaction-list").performTouchInput { swipeUp() }
        compose.waitForIdle()
        compose.onNodeWithTag("summary-card-compact").assertIsDisplayed()
        compose.onNodeWithContentDescription("展开统计与筛选").assertIsDisplayed()
        compose.onNodeWithText("账单").assertDoesNotExist()
        compose.onNodeWithText("全部平台  ⌄").assertDoesNotExist()
        compose.onNodeWithText("收入").assertIsDisplayed()
        compose.onNodeWithText("¥120.00").assertIsDisplayed()
        saveScreenshot("summary-collapsed-by-scroll.png")

        // 回到列表顶部（继续下拉）-> 自动恢复完整标题与筛选，无需拖动卡片横杠。
        compose.onNodeWithTag("transaction-list").performTouchInput { swipeDown() }
        compose.waitForIdle()
        compose.onNodeWithTag("summary-card-expanded").assertIsDisplayed()
        compose.onNodeWithText("账单").assertIsDisplayed()
        compose.onNodeWithText("全部平台  ⌄").assertIsDisplayed()
        compose.onNodeWithContentDescription("收起统计与筛选").assertIsDisplayed()
        saveScreenshot("summary-expanded-by-scroll.png")
    }

    /** 可访问性补充：点击/拖动卡片横杠仍可切换，但不作为主路径。 */
    @Test
    fun cardToggleRemainsAvailableAsAccessibilitySupplement() {
        compose.setContent {
            FinanceTheme { TransactionsScreen(sampleFeed(), TransactionFilters(), false, null, {}, {}, {}, {}, {}, viewOptions = LedgerViewOptions.DEFAULT, onViewOptions = {}, stats = sampleSummary()) }
        }
        compose.onNodeWithTag("summary-collapse-toggle").assertIsDisplayed()
        compose.onNodeWithTag("summary-collapse-toggle").performClick()
        compose.onNodeWithTag("summary-card-compact").assertIsDisplayed()
        compose.onNodeWithTag("summary-collapse-toggle").performClick()
        compose.onNodeWithTag("summary-card-expanded").assertIsDisplayed()
    }

    @Test
    fun merchantAndPurposeAreVisibleAndSpreadsheetDiagnosticsAreAbsent() {
        compose.setContent {
            FinanceTheme { TransactionsScreen(sampleFeed(), TransactionFilters(), false, null, {}, {}, {}, {}, {}, viewOptions = LedgerViewOptions.DEFAULT, onViewOptions = {}, stats = sampleSummary()) }
        }
        compose.onNodeWithText("示例咖啡店").assertIsDisplayed()
        compose.onNodeWithText("拿铁咖啡").assertIsDisplayed()
        compose.onNodeWithText("−¥15.00").assertIsDisplayed()
        compose.onNodeWithText("demo.xlsx").assertDoesNotExist()
        compose.onNodeWithText("第 19 行", substring = true).assertDoesNotExist()
        saveScreenshot("transactions-light.png")
    }

    @Test
    fun tappingCategoryAllowsManualChangeAndRestoringAutomaticCategory() {
        var edit by mutableStateOf<EventWithProvenance?>(null)
        var selected: TransactionCategory? = TransactionCategory.OTHER
        compose.setContent {
            FinanceTheme {
                TransactionsScreen(sampleFeed(), TransactionFilters(), false, null, {}, {}, {}, { edit = it }, {}, viewOptions = LedgerViewOptions.DEFAULT, onViewOptions = {})
                edit?.let { event -> CategoryPickerSheet(event, { edit = null }) { selected = it; edit = null } }
            }
        }
        compose.onNodeWithContentDescription("修改示例咖啡店的分类，当前餐饮").performClick()
        compose.onNodeWithText("购物").performClick()
        compose.runOnIdle { assertEquals(TransactionCategory.SHOPPING, selected) }
        compose.onNodeWithContentDescription("修改示例咖啡店的分类，当前餐饮").performClick()
        compose.onNodeWithText("恢复账单 / 自动分类").performClick()
        compose.runOnIdle { assertEquals(null, selected) }
    }

    @Test
    fun categoryPickerCanApplySelectionToExactMerchant() {
        var edit by mutableStateOf<EventWithProvenance?>(sampleFeed().events.first())
        var bulk: TransactionCategory? = null
        compose.setContent {
            FinanceTheme {
                edit?.let { event ->
                    CategoryPickerSheet(
                        event = event,
                        onDismiss = { edit = null },
                        onSelectForMerchant = { bulk = it; edit = null },
                    ) { edit = null }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("bulk-merchant-category").performClick()
        compose.onNodeWithText("同商户全部交易", substring = true).performClick()
        compose.onNodeWithText("购物").performClick()
        compose.onNodeWithText("应用").performClick()
        compose.runOnIdle { assertEquals(TransactionCategory.SHOPPING, bulk) }
    }

    @Test
    fun searchAndMonthSelectionPassTheUsersFilters() {
        var filters by mutableStateOf(TransactionFilters())
        compose.setContent {
            FinanceTheme { TransactionsScreen(sampleFeed(), filters, false, null, { filters = it }, {}, {}, {}, {}, viewOptions = LedgerViewOptions.DEFAULT, onViewOptions = {}) }
        }
        compose.onNodeWithContentDescription("搜索交易").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("拿铁")
        compose.runOnIdle { assertEquals("拿铁", filters.search) }
        compose.onNodeWithText("全部月份  ⌄").performClick()
        compose.onNodeWithText("2026年09月").performClick()
        compose.runOnIdle { assertEquals("2026-09", filters.month) }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w411dp-h891dp-night")
    fun darkThemeKeepsTransactionContentReadable() {
        var textLuminance = 0f
        var backgroundLuminance = 0f
        compose.setContent {
            FinanceTheme {
                textLuminance = LocalContentColor.current.luminance()
                backgroundLuminance = MaterialTheme.colorScheme.background.luminance()
                TransactionsScreen(sampleFeed(), TransactionFilters(), false, null, {}, {}, {}, {}, {}, viewOptions = LedgerViewOptions.DEFAULT, onViewOptions = {}, stats = sampleSummary())
            }
        }
        compose.onNodeWithText("示例咖啡店").assertIsDisplayed()
        compose.onNodeWithText("拿铁咖啡").assertIsDisplayed()
        compose.runOnIdle {
            val contrast = (maxOf(textLuminance, backgroundLuminance) + .05f) / (minOf(textLuminance, backgroundLuminance) + .05f)
            assertTrue("默认页头文字应有足够对比度，实际 $contrast", contrast >= 4.5f)
        }
        saveScreenshot("transactions-dark.png")
    }

    @Test
    fun exclusionCheckboxChangesSummaryAndRetainsTheSelfTransferInTheList() {
        var options by mutableStateOf(LedgerViewOptions.DEFAULT.withSelfTransfer(SelfTransferVisibility.HIDE))
        compose.setContent {
            FinanceTheme {
                TransactionsScreen(sampleFeed(), TransactionFilters(), false, null, {}, {}, {}, {}, {},
                    stats = sampleSummary(options.selfTransfer == SelfTransferVisibility.HIDE),
                    viewOptions = options, onViewOptions = { options = it })
            }
        }
        compose.onNodeWithContentDescription("统计排除本人互转").assertIsOn()
        compose.onNodeWithText("¥88.50").assertIsDisplayed()
        compose.onNodeWithText("本人账户").assertIsDisplayed()
        // 三态是单选：再点一次「排除」仍然保持排除（旧实现自翻转成「全部」，
        // 于是用户点了「排除」反而又看到本人互转明细）。
        compose.onNodeWithContentDescription("统计排除本人互转").performClick()
        compose.onNodeWithContentDescription("统计排除本人互转").assertIsOn()
        compose.onNodeWithText("¥88.50").assertIsDisplayed()
        // 要放开排除只能显式点「全部」。
        compose.onNodeWithTag("view-self-transfer-all").performClick()
        compose.onNodeWithContentDescription("统计排除本人互转").assertIsOff()
        compose.onNodeWithText("¥588.50").assertIsDisplayed()
        compose.onNodeWithText("本人账户").assertIsDisplayed()
    }

    @Test
    fun clearingAllFiltersAlsoResetsTheVisibilityRules() {
        var filters by mutableStateOf(TransactionFilters(month = "2026-10"))
        var options by mutableStateOf(
            LedgerViewOptions.DEFAULT
                .withSelfTransfer(SelfTransferVisibility.HIDE)
                .withRefund(RefundVisibility.NET_FOLD),
        )
        compose.setContent {
            FinanceTheme {
                TransactionsScreen(sampleFeed(), filters, false, null, { filters = it }, {}, {}, {}, {},
                    viewOptions = options, onViewOptions = { options = it })
            }
        }
        // 审计 P0-03：「清除全部筛选」必须同时清掉显示规则，否则会留下看不见的隐藏条件。
        compose.onNodeWithTag("clear-all-filters").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(TransactionFilters(), filters)
            assertEquals(LedgerViewOptions.DEFAULT, options)
        }
    }

    @Test
    fun splitTransactionShowsOneTagPerCategoryInsteadOfTheSourceCategory() {
        // v0.13.2：把「待分类」的一笔 100.00 拆成「宠物 60 / 餐饮 40」后，
        // 行内必须显示两个分类标签，而不是继续显示原始分类「待分类」。
        val custom = CustomCategory(id = "CUSTOM_PET", label = "宠物")
        val event = sampleEvent().copy(
            eventId = "demo-split",
            merchant = "示例宠物店",
            amountDecimal = "100.00",
            suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
            categoryOrigin = "RULE",
            effectiveCategory = TransactionCategory.UNCATEGORIZED.name,
            effectiveCategoryOrigin = "RULE",
        )
        val feed = TransactionFeed(events = listOf(event), matchingCount = 1, months = listOf("2026-10"), loading = false)
        val parts = listOf(
            AmountSplitPart(custom.id, BigDecimal("60.00")),
            AmountSplitPart(TransactionCategory.FOOD.name, BigDecimal("40.00")),
        )
        compose.setContent {
            FinanceTheme {
                TransactionsScreen(
                    feed, TransactionFilters(), false, null, {}, {}, {}, {}, {},
                    viewOptions = LedgerViewOptions.DEFAULT, onViewOptions = {},
                    stats = sampleSummary(), customCategories = listOf(custom),
                    splitsByEvent = mapOf(event.eventId to parts),
                )
            }
        }

        compose.onNodeWithText("宠物 60.00").assertIsDisplayed()
        compose.onNodeWithText("餐饮 40.00").assertIsDisplayed()
        compose.onNodeWithText("待分类").assertDoesNotExist()
        // 点任一拆分标签都进入同一个分类/拆分面板，不会在列表里直接改分类。
        compose.onNodeWithTag("row-split-category:${event.eventId}:${custom.id}").performClick()
    }

    @Test
    fun ownTransferDialogCanConfirmRejectAndClearWithoutChangingPurposeCategory() {
        val event = sampleFeed().events.first().copy(selfTransferDecision = null)
        var edit by mutableStateOf<EventWithProvenance?>(event)
        var selected: SelfTransferDecision? = null
        compose.setContent {
            FinanceTheme { edit?.let { SelfTransferSheet(it, { edit = null }) { value -> selected = value; edit = null } } }
        }
        compose.onNodeWithText("确认为本人账户互转").performClick()
        compose.runOnIdle {
            assertEquals(SelfTransferDecision.SELF, selected)
            assertEquals("TRANSFER", event.effectiveCategory)
            edit = event.copy(selfTransferDecision = "SELF")
        }
        compose.onNodeWithText("不是本人互转").performClick()
        compose.runOnIdle {
            assertEquals(SelfTransferDecision.NOT_SELF, selected)
            edit = event.copy(selfTransferDecision = "NOT_SELF")
        }
        compose.onNodeWithText("恢复自动识别").performClick()
        compose.runOnIdle { assertEquals(null, selected) }
    }

    @Test
    fun automaticChaoChaoBaoDialogStartsAsSelfTransferAndCanBeOverridden() {
        val event = sampleEvent().copy(
            merchant = "招银理财有限公司",
            product = "",
            transactionType = "朝朝宝转入",
            selfTransferDecision = null,
        )
        var edit by mutableStateOf<EventWithProvenance?>(event)
        var selected: SelfTransferDecision? = null
        compose.setContent {
            FinanceTheme { edit?.let { SelfTransferSheet(it, { edit = null }) { value -> selected = value; edit = null } } }
        }
        compose.onNodeWithText("已按账单规则自动识别为本人互转；当前仅是读取时投影，尚未写入手动标记。").assertIsDisplayed()
        compose.onNodeWithText("不是本人互转").performClick()
        compose.runOnIdle { assertEquals(SelfTransferDecision.NOT_SELF, selected) }
    }

    @Test
    fun summariesKeepCurrenciesSeparateAndDisplayEveryCurrencyByDefault() {
        val summary = sampleSummary().copy(matchingCount = 6, includedCount = 5,
            currencies = sampleSummary().currencies + CurrencySummary("USD", "0.00", "20.00", 1))
        compose.setContent { FinanceTheme { FlowSummaryCard(summary, false) } }
        compose.onNodeWithText("¥88.50").assertIsDisplayed()
        compose.onNodeWithTag("summary-currency-CNY").assertIsDisplayed()
        compose.onNodeWithTag("summary-currency-USD").assertIsDisplayed()
        compose.onNodeWithText("US$20.00").assertIsDisplayed()
        compose.onNodeWithText("CNY ⌄").assertDoesNotExist()
    }

    @Test
    fun completedSplitIsEnabledWhenDecimalSumIsExactlyTheOriginalAmount() {
        val event = sampleEvent().copy(eventId = "split-ui", amountDecimal = "32.00", effectiveCategory = "FOOD")
        val existing = listOf(
            EventAmountSplitEntity("split-1", event.eventId, "FOOD", "20.00", position = 0, updatedAtEpochMs = 0),
            EventAmountSplitEntity("split-2", event.eventId, "SHOPPING", "12.00", position = 1, updatedAtEpochMs = 0),
        )
        var saved: List<EventAmountSplitEntity>? = null
        compose.setContent {
            FinanceTheme {
                TransactionSplitSheet(
                    event = event,
                    existingSplits = existing,
                    customCategories = emptyList(),
                    saving = false,
                    onDismiss = {},
                    onSave = { saved = it },
                    onRestoreWhole = {},
                )
            }
        }
        compose.onNodeWithTag("split-save").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(2, saved?.size) }
    }

    @Test
    fun loadMoreUsesTheRawLoadedCountWhenSomeRowsAreHiddenFromDisplay() {
        var loadMoreCalls = 0
        val events = (0 until 200).map { index ->
            sampleEvent().copy(eventId = "page-$index", amountDecimal = "${index + 1}.00")
        }
        compose.setContent {
            FinanceTheme {
                TransactionsScreen(
                    feed = TransactionFeed(
                        events = events,
                        visibleEvents = events.take(1),
                        matchingCount = 250,
                        limit = 200,
                        loading = false,
                    ),
                    filters = TransactionFilters(),
                    enriching = false,
                    enrichmentNotice = null,
                    onFilters = {},
                    onImport = {},
                    onEvent = {},
                    onCategory = {},
                    onLoadMore = { loadMoreCalls++ },
                    viewOptions = LedgerViewOptions.DEFAULT,
                    onViewOptions = {},
                    stats = null,
                )
            }
        }
        compose.onNodeWithTag("transactions-load-more").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, loadMoreCalls) }
    }

    private fun saveScreenshot(name: String) {
        compose.waitForIdle()
        val workingDirectory = File(checkNotNull(System.getProperty("user.dir")))
        val root = if (File(workingDirectory, "settings.gradle.kts").exists()) workingDirectory else checkNotNull(workingDirectory.parentFile)
        val destination = File(root, "work/v06-ui/screenshots/$name")
        checkNotNull(destination.parentFile).mkdirs()
        // Robolectric 没有真实显示器的 PixelCopy 回调；在其 Android Canvas 上绘制实际视图。
        val bitmap = compose.runOnIdle {
            val view = compose.activity.window.decorView
            check(view.width > 0 && view.height > 0)
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        destination.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun sampleFeed() = TransactionFeed(
        events = listOf(
            sampleEvent().copy(eventId = "demo-own-transfer", merchant = "本人账户", product = "零钱提现", transactionType = "零钱提现", amountDecimal = "500.00", occurredAtText = "2026-10-26 18:00:00", effectiveCategory = "TRANSFER", selfTransferDecision = "SELF"),
            sampleEvent(),
            sampleEvent().copy(eventId = "demo-health", merchant = "示例健康中心", product = "健康体检", amountDecimal = "64.00", occurredAtText = "2026-10-26 15:50:00", effectiveCategory = "HEALTH"),
            sampleEvent().copy(eventId = "demo-store", merchant = "示例便利店", product = "早餐与日用品", amountDecimal = "5.50", occurredAtText = "2026-10-26 14:14:00", effectiveCategory = "GROCERIES"),
            sampleEvent().copy(eventId = "demo-metro", merchant = "示例地铁", product = "地铁乘车", amountDecimal = "4.00", occurredAtText = "2026-10-25 09:00:00", effectiveCategory = "TRANSPORT"),
        ),
        matchingCount = 5, months = listOf("2026-10", "2026-09"), loading = false,
    )

    private fun sampleSummary(exclude: Boolean = true, income: String = "0.00") = TransactionSummary(
        matchingCount = 5, includedCount = if (exclude) 4 else 5, excludedSelfTransferCount = if (exclude) 1 else 0,
        currencies = listOf(CurrencySummary("CNY", income, if (exclude) "88.50" else "588.50", if (exclude) 4 else 5)),
    )

    @Test
    fun detailsSheetListsEveryPartialRefundAndLetsThemBeCancelledOneByOne() {
        val event = sampleEvent().copy(
            amountDecimal = "100.00",
            refundTotalDecimal = "60.00",
            netExpenseDecimal = "40.00",
        )
        var cancelled: String? = null
        compose.setContent {
            FinanceTheme {
                TransactionDetailsSheet(
                    event = event,
                    onDismiss = {},
                    onEditCategory = {},
                    onEditSelfTransfer = {},
                    onReconcile = {},
                    breakdown = RefundBreakdown(
                        paymentEventId = event.eventId,
                        grossDecimal = "100.00",
                        currency = "CNY",
                        parts = listOf(
                            RefundPart(
                                eventId = "ref-1", linkId = "link-1", occurredAtText = "2026-10-27 09:00:00",
                                amountDecimal = "30.00", currency = "CNY", status = "退款成功",
                                merchant = "示例咖啡店", product = "部分退款", direction = "IN",
                                quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
                            ),
                            RefundPart(
                                eventId = "ref-2", linkId = "link-2", occurredAtText = "2026-10-28 09:00:00",
                                amountDecimal = "30.00", currency = "CNY", status = "退款成功",
                                merchant = "示例咖啡店", product = "部分退款", direction = "IN",
                                quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
                            ),
                        ),
                    ),
                    onCancelRefundPart = { cancelled = it },
                )
            }
        }

        compose.onNodeWithTag("refund-parts-summary")
            .assertTextEquals("已退 2 笔 · 合计 CNY 60 · 剩余 CNY 40")
        compose.onNodeWithTag("refund-part-cancel:ref-2").performClick()
        compose.runOnIdle { assertEquals("link-2", cancelled) }
    }

    private fun sampleEvent() = EventWithProvenance(
        eventId = "demo-coffee", providerId = "WECHAT", occurredAtText = "2026-10-26 16:00:00",
        direction = "OUT", amountDecimal = "15.00", currency = "CNY", status = "支付成功", eventType = "TRANSACTION",
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name, nativeId = "DEMO-COFFEE", documentId = "demo-document",
        sourceRowNumber = 19, fileName = "demo.xlsx", fileSha256 = "a".repeat(64), rowParserVersion = 2,
        merchant = "示例咖啡店", product = "拿铁咖啡", paymentMethod = "零钱", transactionType = "商户消费",
        suggestedCategory = "FOOD", categoryOrigin = "RULE", effectiveCategory = "FOOD", effectiveCategoryOrigin = "RULE",
    )
}
