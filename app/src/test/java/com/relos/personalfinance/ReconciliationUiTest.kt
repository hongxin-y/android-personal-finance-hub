package com.relos.personalfinance

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.relos.personalfinance.data.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import com.relos.personalfinance.forex.FxConversionResult
import com.relos.personalfinance.forex.FxMissing
import com.relos.personalfinance.forex.FxRateUse

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-notnight")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReconciliationUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun event(id: String, provider: String = "ALIPAY", direction: String = "OUT") = EventWithProvenance(
        id, provider, "2026-10-20 13:15:00", direction, "80.00", "CNY", "交易成功", "TRANSACTION",
        "AUTHORITATIVE_UNRECONCILED", null, null, null, null, null, null,
        merchant = "示例商店", product = "秋季生活用品", paymentMethod = "招商银行储蓄卡(9805)", effectiveCategory = "SHOPPING",
    )

    @Test fun refundCandidateRequiresExplicitConfirmationAndAllowsUnlinking() {
        val purchase = event("purchase")
        val refund = event("refund", direction = "IN").copy(eventType = "REFUND", status = "退款成功", occurredAtText = "2026-10-20 13:51:00")
        var ui by mutableStateOf(ReconciliationUiState(false, purchase, loading = false,
            candidates = listOf(LinkCandidate(refund, listOf("同商户，退款金额不超过原消费")))))
        var confirmed: String? = null
        var unlinked: String? = null
        compose.setContent { FinanceTheme {
            ReconciliationSheet(ui, {}, {}, {}, { selected ->
                confirmed = selected.eventId
                ui = ui.copy(candidates = emptyList(), links = listOf(LinkedTransaction(EventLinkEntity("link-1", "REFUND", "purchase", "refund", 1), refund)))
            }, { unlinked = it })
        } }
        compose.runOnIdle { assertNull(confirmed) }
        compose.onNodeWithText("退款 · 示例商店").performScrollTo().performClick()
        compose.runOnIdle { assertNull(confirmed) }
        compose.waitForIdle()
        compose.onNodeWithText("确认退款抵扣").performScrollTo().assertIsDisplayed()
        saveScreenshot("refund-confirmation.png")
        compose.onNodeWithText("确认退款抵扣").performClick()
        compose.runOnIdle { assertEquals("refund", confirmed) }
        compose.onNodeWithText("取消此关联").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("link-1", unlinked) }
    }

    @Test fun canonicalRowShowsCombinedSourceAndNetExpenseButDetailsKeepOriginalAmount() {
        val merged = event("merged").copy(fundingProviderId = "CMB", fundingEventId = "bank", sameTransactionLinkId = "same", refundTotalDecimal = "20.00", netExpenseDecimal = "60.00")
        compose.setContent { FinanceTheme {
            TransactionsScreen(TransactionFeed(events = listOf(merged), matchingCount = 1, loading = false), TransactionFilters(), false, null, {}, {}, {}, {}, {},
                stats = TransactionSummary(matchingCount = 1, includedCount = 1, currencies = listOf(CurrencySummary("CNY", "0.00", "60.00", 1)), deduplicatedSourceCount = 1))
        } }
        compose.onNodeWithText("支付宝 · 招商银行").assertIsDisplayed()
        compose.onNodeWithText("−¥60.00").assertIsDisplayed()
        compose.onNodeWithText("已退 ¥20.00 · 显示净支出").assertIsDisplayed()
        assertEquals("−¥80.00", TransactionPresentation.amount(merged))
        saveScreenshot("combined-source.png")
    }

    @Test fun ordinaryPaymentAlwaysShowsOwnTransferEntryAndCanBeMarked() {
        var payment by mutableStateOf(event("ordinary"))
        var editing by mutableStateOf(false)
        compose.setContent { FinanceTheme {
            TransactionsScreen(TransactionFeed(events = listOf(payment), matchingCount = 1, loading = false), TransactionFilters(), false, null, {}, {}, {}, {}, {},
                onSelfTransfer = { editing = true })
            if (editing) SelfTransferSheet(payment, { editing = false }) { decision -> payment = payment.copy(selfTransferDecision = decision?.name); editing = false }
        } }
        compose.onNodeWithText("标记自己转账 ›").assertIsDisplayed()
        saveScreenshot("self-transfer-entry.png")
        compose.onNodeWithContentDescription("修改本人互转标记：示例商店").performClick()
        compose.onNodeWithText("自己账户间转账").assertIsDisplayed()
        saveScreenshot("self-transfer-picker.png")
        compose.onNodeWithText("确认为本人账户互转").performClick()
        compose.onNodeWithText("本人互转 ✓").assertIsDisplayed()
        compose.runOnIdle { assertEquals("SELF", payment.selfTransferDecision) }
    }

    @Test fun prefixRefundSuggestionIsVisibleButDoesNotConfirmUntilTheUserChecksThePair() {
        val payment = event("prefix-payment")
        val refund = event("prefix-refund", direction = "UNKNOWN").copy(merchant = "退款-示例商店", occurredAtText = "2026-10-21 10:00:00", quality = "NEEDS_REVIEW")
        val suggestion = RefundSuggestion(payment, refund, listOf("去掉退款前缀后店名相同", "金额相同"))
        var confirmed: RefundSuggestion? = null
        compose.setContent { FinanceTheme {
            RefundReviewScreen(RefundReviewFeed(suggestions = listOf(suggestion), loading = false), {}, { confirmed = it }, {})
        } }
        compose.onNodeWithText("退款匹配").assertIsDisplayed()
        compose.onNodeWithText("确认退款抵扣").assertDoesNotExist()
        compose.onNodeWithText("核对并确认").performScrollTo().performClick()
        compose.runOnIdle { assertNull(confirmed) }
        compose.onNodeWithText("确认退款抵扣").assertIsDisplayed()
        saveScreenshot("refund-prefix-confirmation.png")
        compose.onNodeWithText("确认退款抵扣").performClick()
        compose.runOnIdle { assertEquals(suggestion, confirmed) }
    }

    @Test fun convertedSummaryClearlyLabelsMissingForeignRatesInsteadOfClaimingACompleteTotal() {
        val summary = TransactionSummary(matchingCount = 2, includedCount = 2, currencies = listOf(CurrencySummary("USD", "0.00", "20.00", 1), CurrencySummary("CNY", "0.00", "80.00", 1)))
        val converted = FxConversionResult("CNY", "0.00", "80.00", 1, 1, emptyList(), listOf(FxMissing("USD", "2026-10-20", 1, "离线且无缓存")))
        compose.setContent { FinanceTheme { FlowSummaryCard(summary, false, true, {}, fxPanel = FxPanelState(loading = false, result = converted)) } }
        compose.onNodeWithText("¥80.00").assertIsDisplayed()
        compose.onNodeWithText("仅已折算 1 笔 · 1 笔未折算").assertIsDisplayed()
        compose.onNodeWithText("USD ⌄").assertDoesNotExist()
        saveScreenshot("converted-summary-partial.png")
    }

    @Test fun exchangeRateSheetShowsTradeDateAndEarlierReferenceDateAndNeverReportsMissingCoverageAsZero() {
        val converted = FxConversionResult("CNY", "0.00", "50.00", 1, 0, listOf(FxRateUse("USD", "2026-09-06", "2026-09-04", "5.0", "ECB via Frankfurter", true, 1)), emptyList())
        compose.setContent { FinanceTheme { FxConversionSheet(FxPanelState(loading = false, result = converted), listOf("USD"), {}, { _, _ -> }, {}) } }
        compose.onNodeWithText("所用汇率与日期").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("交易日 2026-09-06 · 参考价日期 2026-09-04 · 1 笔").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("ECB via Frankfurter · 本地缓存").assertIsDisplayed()
        saveScreenshot("historical-fx-details.png")
    }

    @Test fun missingAllForeignRatesShowsUnavailableAmountsRatherThanZeroTotals() {
        val summary = TransactionSummary(matchingCount = 1, includedCount = 1, currencies = listOf(CurrencySummary("USD", "0.00", "20.00", 1)))
        val converted = FxConversionResult("CNY", "0.00", "0.00", 0, 1, emptyList(), listOf(FxMissing("USD", "2026-10-20", 1, "离线且无缓存")))
        compose.setContent { FinanceTheme { FlowSummaryCard(summary, false, true, {}, fxPanel = FxPanelState(loading = false, result = converted)) } }
        compose.onNodeWithText("仅已折算 0 笔 · 1 笔未折算").assertIsDisplayed()
        compose.onNodeWithText("¥0.00").assertDoesNotExist()
        compose.onAllNodesWithText("—").assertCountEquals(2)
    }

    @android.annotation.SuppressLint("NewApi") // This fixture explicitly runs Robolectric API 34.
    private fun saveScreenshot(name: String) {
        compose.waitForIdle()
        val cwd = File(checkNotNull(System.getProperty("user.dir")))
        val root = if (File(cwd, "settings.gradle.kts").exists()) cwd else checkNotNull(cwd.parentFile)
        val destination = File(root, "work/v06-ui/screenshots/$name")
        checkNotNull(destination.parentFile).mkdirs()
        val bitmap = compose.runOnIdle {
            // ModalBottomSheet owns a dialog window. Capture its actual decor, rather than the empty Activity behind it.
            val view = android.view.inspector.WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.width > 0 && it.height > 0 }
                ?: compose.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        destination.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
