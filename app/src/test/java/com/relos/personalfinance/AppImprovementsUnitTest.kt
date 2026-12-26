package com.relos.personalfinance

import android.app.Application
import androidx.compose.ui.graphics.Color
import com.relos.personalfinance.data.StatisticsChartMetric
import com.relos.personalfinance.data.StatisticsFilters
import com.relos.personalfinance.data.StatisticsGroupMode
import com.relos.personalfinance.data.StatisticsHeatmapMetric
import com.relos.personalfinance.data.StatisticsRange
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.sync.EmailSyncNotifier
import com.relos.personalfinance.sync.EmailSyncSummary
import com.relos.personalfinance.sync.ZipUnlockCodeExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 体验优化项综合单测：剪贴板 6 位解压码提取、后台邮箱同步通知文案、
 * 搜索关键词高亮、以及 UI 视图偏好持久化。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppImprovementsUnitTest {

    @Test
    fun zipPasswordClipboardExtractorHandlesExactKeywordAndRejectsNoise() {
        assertEquals("654321", ZipUnlockCodeExtractor.extract("654321"))
        assertEquals("654321", ZipUnlockCodeExtractor.extract("  654321 \n"))
        assertEquals("123456", ZipUnlockCodeExtractor.extract("微信支付账单解压码：123456，请妥善保管"))
        assertEquals("889900", ZipUnlockCodeExtractor.extract("您的账单文件解压密码为 889900"))
        assertEquals("246810", ZipUnlockCodeExtractor.extract("ZIP password: 246810"))
        assertNull(ZipUnlockCodeExtractor.extract("13812345678"))
        assertNull(ZipUnlockCodeExtractor.extract("订单号 202604151234567890"))
        assertNull(ZipUnlockCodeExtractor.extract("普通剪贴板文本 12345"))
        assertNull(ZipUnlockCodeExtractor.extract(""))
    }

    @Test
    fun emailSyncNotifierBuildsSilentOrTargetedSpecsCorrectly() {
        assertNull(
            EmailSyncNotifier.buildSpec(
                EmailSyncSummary(checkedAccounts = 1, importedAttachments = 0, skippedAttachments = 3, failedAttachments = 0),
            ),
        )
        val importedOnly = EmailSyncNotifier.buildSpec(
            EmailSyncSummary(checkedAccounts = 1, importedAttachments = 2, skippedAttachments = 0, failedAttachments = 0),
        )
        assertNotNull(importedOnly)
        assertEquals("TRANSACTIONS", importedOnly!!.targetTabName)
        assertTrue(importedOnly.title.contains("2"))

        val pendingOnly = EmailSyncNotifier.buildSpec(
            EmailSyncSummary(
                checkedAccounts = 1,
                importedAttachments = 0,
                skippedAttachments = 0,
                failedAttachments = 0,
                pendingPasswordAttachments = 1,
            ),
        )
        assertNotNull(pendingOnly)
        assertEquals("SETTINGS", pendingOnly!!.targetTabName)

        val both = EmailSyncNotifier.buildSpec(
            EmailSyncSummary(
                checkedAccounts = 1,
                importedAttachments = 1,
                skippedAttachments = 0,
                failedAttachments = 0,
                pendingPasswordAttachments = 2,
            ),
        )
        assertNotNull(both)
        assertEquals("SETTINGS", both!!.targetTabName)
        assertTrue(both.title.contains("1") && both.title.contains("2"))
    }

    @Test
    fun highlightSearchMatchesPreservesTextAndAddsCaseInsensitiveSpans() {
        val plain = highlightSearchMatches("示例Coffee咖啡", "", Color.Yellow, Color.Black)
        assertEquals("示例Coffee咖啡", plain.text)
        assertTrue(plain.spanStyles.isEmpty())

        val matched = highlightSearchMatches("Coffee & coffee house", "COFFEE", Color.Yellow, Color.Black)
        assertEquals("Coffee & coffee house", matched.text)
        assertEquals(2, matched.spanStyles.size)
        assertEquals(0, matched.spanStyles[0].start)
        assertEquals(6, matched.spanStyles[0].end)
        assertEquals(9, matched.spanStyles[1].start)
        assertEquals(15, matched.spanStyles[1].end)
    }

    @Test
    fun uiPreferenceStorePersistsLedgerMonthAndStatisticsPreferences() {
        val app: Application = RuntimeEnvironment.getApplication()
        val prefs = UiPreferenceStore.prefs(app)
        prefs.edit().clear().commit()

        assertNull(UiPreferenceStore.loadLedgerMonth(prefs))
        UiPreferenceStore.saveLedgerMonth(prefs, "2026-04")
        assertEquals("2026-04", UiPreferenceStore.loadLedgerMonth(prefs))
        UiPreferenceStore.saveLedgerMonth(prefs, null)
        assertNull(UiPreferenceStore.loadLedgerMonth(prefs))

        val filters = StatisticsFilters(
            range = StatisticsRange.CUSTOM,
            customFrom = "2026-01-01",
            customTo = "2026-04-30",
            heatmapMetric = StatisticsHeatmapMetric.NET_INCOME,
        )
        UiPreferenceStore.saveStatisticsFilters(prefs, filters)
        val restoredFilters = UiPreferenceStore.loadStatisticsFilters(prefs, excludeSelfTransfers = true, mode = SummaryMode.PERSONAL)
        assertEquals(StatisticsRange.CUSTOM, restoredFilters.range)
        assertEquals("2026-01-01", restoredFilters.customFrom)
        assertEquals("2026-04-30", restoredFilters.customTo)
        assertEquals(StatisticsHeatmapMetric.NET_INCOME, restoredFilters.heatmapMetric)

        val chartPrefs = StatisticsChartPrefs(
            groupMode = StatisticsGroupMode.MERCHANT,
            chartMetric = StatisticsChartMetric.NET_INCOME,
            sortModeName = "SIGNED",
            sortOrderName = "ASCENDING",
        )
        UiPreferenceStore.saveStatisticsChartPrefs(prefs, chartPrefs)
        assertEquals(chartPrefs, UiPreferenceStore.loadStatisticsChartPrefs(prefs))

        // 验证 BudgetStore SharedPreferences & JSON 序列化往返
        val budgetPrefs = com.relos.personalfinance.data.BudgetStore.prefs(app)
        budgetPrefs.edit().clear().commit()
        val budgetConfig = com.relos.personalfinance.data.BudgetConfig(
            currency = "CNY",
            monthlyTotalLimit = java.math.BigDecimal("4000.00"),
            categoryLimits = mapOf("FOOD" to java.math.BigDecimal("800.00")),
            largeExpenseThreshold = java.math.BigDecimal("1000.00"),
        )
        com.relos.personalfinance.data.BudgetStore.save(budgetPrefs, budgetConfig)
        assertEquals(budgetConfig, com.relos.personalfinance.data.BudgetStore.load(budgetPrefs))
    }
}
