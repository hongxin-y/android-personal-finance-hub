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
        // 审计 R-08：确认操作固定在面板底部，不在可滚动内容里。
        compose.onNodeWithText("确认退款抵扣").assertIsDisplayed()
        saveScreenshot("refund-confirmation.png")
        compose.onNodeWithText("确认退款抵扣").performClick()
        compose.runOnIdle { assertEquals("refund", confirmed) }
        compose.onNodeWithText("取消此关联").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("link-1", unlinked) }
    }

    @Test fun organizeCrossSourcePageShowsCombinedLabelAndKeepsAmbiguousCandidatesUnmatched() {
        val wallet = event("wallet-1").copy(
            fundingProviderId = "CMB",
            fundingEventId = "bank-1",
            sameTransactionLinkId = "link-1",
            paymentMethod = "招商银行储蓄卡(9805)",
        )
        val bank = event("bank-1", provider = "CMB").copy(merchant = "支付宝（虚构渠道名）")
        val ambiguousWallet = event("wallet-2").copy(
            merchant = "演示商店（虚构）",
            paymentMethod = "招商银行储蓄卡(9805)",
        )
        val ambiguousBankA = event("bank-2", provider = "CMB").copy(merchant = "候选 A（虚构）")
        val ambiguousBankB = event("bank-3", provider = "CMB").copy(merchant = "候选 B（虚构）")
        val pair = SameTransactionPair(
            linkId = "link-1",
            wallet = wallet,
            bank = bank,
            reasons = listOf("钱包记录使用招商银行，招行流水显示经支付宝扣款"),
        )
        val ambiguity = SameTransactionAmbiguity(
            wallet = ambiguousWallet,
            candidates = listOf(ambiguousBankA, ambiguousBankB),
            competingWalletCount = 1,
            reason = "有 2 笔招商银行流水同时满足来源、币种、金额、时间和支付语义，无法唯一确定",
        )
        val pendingWallet = event("wallet-3").copy(paymentMethod = "招商银行储蓄卡(9805)")
        val pendingBank = event("bank-4", provider = "CMB").copy(merchant = "候选 C（虚构）")
        val pending = SameTransactionPending(
            wallet = pendingWallet,
            bank = pendingBank,
            reasons = listOf("钱包记录使用招商银行资金来源"),
        )
        val unmatchedWallet = event("wallet-9").copy(merchant = "无候选商店（虚构）", amountDecimal = "66.00")
        var autoMatchClicks = 0
        var unlinked: String? = null
        compose.setContent { FinanceTheme {
            OrganizeScreen(
                sameTransactions = SameTransactionFeed(
                    loading = false,
                    pairs = listOf(pair),
                    pending = listOf(pending),
                    ambiguous = listOf(ambiguity),
                    unmatchedWallets = listOf(unmatchedWallet),
                    unmatchedWalletCount = 3,
                ),
                refunds = RefundReviewFeed(loading = false),
                onSameRefresh = {},
                onAutoMatch = { autoMatchClicks++ },
                onUnlinkSameTransaction = { unlinked = it },
                onManualSameTransaction = {},
                onRefundRefresh = {},
                onConfirmRefund = {},
                onManualRefund = {},
            )
        } }
        compose.onNodeWithTag("same-transaction-review")
            .performScrollToNode(hasTestTag("same-matched:wallet-1/bank-1"))
        compose.onNodeWithText("支付宝*招商银行").assertIsDisplayed()
        compose.onNodeWithTag("same-transaction-review")
            .performScrollToNode(hasTestTag("same-pending:wallet-3/bank-4"))
        compose.onNodeWithText("待匹配 · 候选唯一（1 组）").assertExists()
        compose.onNodeWithTag("same-transaction-review")
            .performScrollToNode(hasTestTag("same-ambiguous:wallet-2"))
        compose.onNodeWithText("未匹配 · 候选不唯一").assertIsDisplayed()
        compose.onNodeWithText("有 2 笔招商银行流水同时满足来源、币种、金额、时间和支付语义，无法唯一确定").assertIsDisplayed()
        // 未匹配（无招行候选）单独一列：逐笔列出 + 总数说明。
        compose.onNodeWithTag("same-transaction-review").performScrollToNode(hasTestTag("same-unmatched:wallet-9"))
        compose.onNodeWithText("未匹配 · 无招行候选（3 笔）").assertIsDisplayed()
        compose.onNodeWithText("未匹配 · 无招行候选").assertExists()
        compose.onNodeWithTag("same-transaction-review").performScrollToNode(hasTestTag("same-unmatched-count"))
        compose.onNodeWithText("另有 2 笔未匹配钱包记录未在此列出。").assertIsDisplayed()
        compose.onNodeWithText(
            "这 3 笔钱包记录没有同时满足来源、币种、金额、时间、方向和支付语义的招行候选，" +
                "仍按原始记录参与统计；导入对应的招商银行流水后可再刷新。",
        ).assertIsDisplayed()
        compose.onNodeWithTag("same-transaction-review").performScrollToNode(hasTestTag("same-auto-match"))
        compose.onNodeWithTag("same-auto-match").performClick()
        compose.runOnIdle { assertEquals(1, autoMatchClicks) }
        compose.onNodeWithTag("same-transaction-review").performScrollToNode(hasTestTag("same-unlink:link-1"))
        compose.onNodeWithTag("same-unlink:link-1").performClick()
        compose.runOnIdle { assertEquals("link-1", unlinked) }
    }

    @Test fun canonicalRowShowsCombinedSourceAndNetExpenseButDetailsKeepOriginalAmount() {
        val merged = event("merged").copy(fundingProviderId = "CMB", fundingEventId = "bank", sameTransactionLinkId = "same", refundTotalDecimal = "20.00", netExpenseDecimal = "60.00")
        compose.setContent { FinanceTheme {
            TransactionsScreen(TransactionFeed(events = listOf(merged), matchingCount = 1, loading = false), TransactionFilters(), false, null, {}, {}, {}, {}, {},
                viewOptions = LedgerViewOptions.DEFAULT, onViewOptions = {},
                stats = TransactionSummary(matchingCount = 1, includedCount = 1, currencies = listOf(CurrencySummary("CNY", "0.00", "60.00", 1)), deduplicatedSourceCount = 1))
        } }
        compose.onNodeWithText("支付宝*招商银行").assertIsDisplayed()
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
                viewOptions = LedgerViewOptions.DEFAULT, onViewOptions = {},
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
        compose.onNodeWithTag("refund-suggestions").performScrollToNode(hasTestTag("refund-confirm:prefix-payment/prefix-refund"))
        compose.onNodeWithTag("refund-confirm:prefix-payment/prefix-refund").performClick()
        compose.runOnIdle { assertNull(confirmed) }
        compose.onNodeWithText("确认退款抵扣").assertIsDisplayed()
        saveScreenshot("refund-prefix-confirmation.png")
        compose.onNodeWithText("确认退款抵扣").performClick()
        compose.runOnIdle { assertEquals(suggestion, confirmed) }
    }

    @Test fun refundAutoMatchButtonAndMatchedUnmatchedSectionsAreVisible() {
        val payment = event("payment-1")
        val refund = event("refund-1", direction = "IN").copy(
            eventType = "REFUND",
            status = "退款成功",
            merchant = "演示商店",
            occurredAtText = "2026-10-21 10:00:00",
        )
        val unmatchedRefund = event("refund-2", direction = "IN").copy(
            eventType = "REFUND",
            status = "退款成功",
            merchant = "另一商店",
            occurredAtText = "2026-10-22 10:00:00",
        )
        val match = RefundMatch("link-1", payment, refund)
        val suggestion = RefundSuggestion(
            payment,
            refund.copy(eventId = "refund-3", occurredAtText = "2026-10-23 10:00:00"),
            listOf("同店同额候选，金额不同/待核对"),
        )
        var autoMatchClicks = 0
        compose.setContent { FinanceTheme {
            RefundReviewScreen(
                feed = RefundReviewFeed(
                    loading = false,
                    suggestions = listOf(suggestion),
                    matches = listOf(match),
                    unmatched = listOf(
                        UnmatchedRefund(unmatchedRefund, "没有同平台、同币种、同标准店名且在时间窗内的付款候选"),
                    ),
                ),
                onRefresh = {},
                onConfirm = {},
                onManual = {},
                onAutoMatch = { autoMatchClicks++ },
            )
        } }
        compose.onNodeWithTag("refund-suggestions").performScrollToNode(hasTestTag("refund-auto-match"))
        compose.onNodeWithText("自动匹配退款并清理无效订单").assertIsDisplayed()
        compose.onNodeWithTag("refund-auto-match").performClick()
        compose.runOnIdle { assertEquals(1, autoMatchClicks) }
        compose.onNodeWithTag("refund-suggestions").performScrollToNode(hasTestTag("refund-matched:link-1"))
        compose.onNodeWithText("已匹配退款（1 组）").assertExists()
        compose.onNodeWithTag("refund-suggestions").performScrollToNode(hasTestTag("refund-unmatched:refund-2"))
        compose.onNodeWithText("未匹配退款（1 笔）").assertExists()
        compose.onNodeWithText("没有同平台、同币种、同标准店名且在时间窗内的付款候选").assertIsDisplayed()
        compose.onNodeWithTag("refund-suggestions").performScrollToNode(hasTestTag("refund-confirm:payment-1/refund-3"))
        // 折叠标题在滚动到列表末尾后可能被 LazyColumn 回收，先滚回标题再断言。
        compose.onNodeWithTag("refund-suggestions").performScrollToNode(hasTestTag("refund-suggestions-toggle"))
        compose.onNodeWithText("待核对候选（1 组）").assertExists()
    }

    @Test fun convertedSummaryClearlyLabelsMissingForeignRatesInsteadOfClaimingACompleteTotal() {
        val summary = TransactionSummary(matchingCount = 2, includedCount = 2, currencies = listOf(CurrencySummary("USD", "0.00", "20.00", 1), CurrencySummary("CNY", "0.00", "80.00", 1)))
        val converted = FxConversionResult("CNY", "0.00", "80.00", 1, 1, emptyList(), listOf(FxMissing("USD", "2026-10-20", 1, "离线且无缓存")))
        compose.setContent { FinanceTheme { FlowSummaryCard(summary, false, fxPanel = FxPanelState(loading = false, result = converted)) } }
        compose.onNodeWithText("¥80.00").assertIsDisplayed()
        compose.onNodeWithText("仅已折算 1 笔 · 1 笔未折算").assertIsDisplayed()
        compose.onNodeWithText("USD ⌄").assertDoesNotExist()
        saveScreenshot("converted-summary-partial.png")
    }

    @Test fun exchangeRateSheetShowsTradeDateAndEarlierReferenceDateAndNeverReportsMissingCoverageAsZero() {
        val converted = FxConversionResult("CNY", "0.00", "50.00", 1, 0, listOf(FxRateUse("USD", "2026-09-06", "2026-09-04", "5.0", "ECB via Frankfurter", true, 1)), emptyList())
        compose.setContent { FinanceTheme { FxConversionSheet(FxPanelState(loading = false, result = converted), listOf("USD"), {}, { _, _ -> }, {}) } }
        // 审计 I-07：汇率明细默认收起，先展开再看明细。
        compose.onNodeWithTag("fx-rates-toggle").performScrollTo().performClick()
        compose.onNodeWithText("所用汇率与日期").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("交易日 2026-09-06 · 参考价日期 2026-09-04 · 1 笔").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("ECB via Frankfurter · 本地缓存").assertIsDisplayed()
        // 收起后明细不再占首屏。
        compose.onNodeWithTag("fx-rates-toggle").performScrollTo().performClick()
        compose.onNodeWithText("交易日 2026-09-06 · 参考价日期 2026-09-04 · 1 笔").assertDoesNotExist()
        saveScreenshot("historical-fx-details.png")
    }

    @Test fun missingAllForeignRatesShowsUnavailableAmountsRatherThanZeroTotals() {
        val summary = TransactionSummary(matchingCount = 1, includedCount = 1, currencies = listOf(CurrencySummary("USD", "0.00", "20.00", 1)))
        val converted = FxConversionResult("CNY", "0.00", "0.00", 0, 1, emptyList(), listOf(FxMissing("USD", "2026-10-20", 1, "离线且无缓存")))
        compose.setContent { FinanceTheme { FlowSummaryCard(summary, false, fxPanel = FxPanelState(loading = false, result = converted)) } }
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
