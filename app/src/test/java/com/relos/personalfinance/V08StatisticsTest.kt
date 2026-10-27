package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.StatisticsCalculator
import com.relos.personalfinance.data.StatisticsDateRange
import com.relos.personalfinance.data.StatisticsDay
import com.relos.personalfinance.data.StatisticsFilters
import com.relos.personalfinance.data.StatisticsHeatmapBuilder
import com.relos.personalfinance.data.StatisticsRange
import com.relos.personalfinance.data.StatisticsRanges
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.TransactionSummaryRow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.math.BigDecimal
import java.time.LocalDate

/**
 * v0.8 验收：统计页的时间段 / 筛选 / 聚合 / 热力图。
 *
 * 覆盖：
 * - 时间段解析（全部、最近 7 天、最近 30 天、本月、上月、自定义；无效自定义不猜测）；
 * - 按天 / 按分类 / 按商户聚合，**不同币种分别累计**（绝不相加）；
 * - 本人互转排除与两种口径与顶部统计卡逐条一致（同一计算器）；
 * - GitHub 风格热力图的周/月布局与颜色分级；
 * - 统计 SQL 筛选（平台 / 方向 / 商户 / 起止日期）与列表/汇总条件一致。
 *
 * 所有数据都是**虚构合成数据**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V08StatisticsTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var transactions: TransactionRepository
    private val today = LocalDate.of(2026, 10, 15)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        transactions = TransactionRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // -------------------------------------------------------------- 时间段

    @Test
    fun presetRangesResolveToInclusiveClosedIntervals() {
        assertNull(StatisticsRanges.resolve(StatisticsFilters(range = StatisticsRange.ALL), today))
        assertEquals(
            StatisticsDateRange("2026-10-09", "2026-10-15"),
            StatisticsRanges.resolve(StatisticsFilters(range = StatisticsRange.LAST_7_DAYS), today),
        )
        assertEquals(
            StatisticsDateRange("2026-09-16", "2026-10-15"),
            StatisticsRanges.resolve(StatisticsFilters(range = StatisticsRange.LAST_30_DAYS), today),
        )
        assertEquals(
            StatisticsDateRange("2026-10-01", "2026-10-31"),
            StatisticsRanges.resolve(StatisticsFilters(range = StatisticsRange.THIS_MONTH), today),
        )
        assertEquals(
            StatisticsDateRange("2026-09-01", "2026-09-30"),
            StatisticsRanges.resolve(StatisticsFilters(range = StatisticsRange.LAST_MONTH), today),
        )
        // 上月跨年：1 月的上个月是去年 12 月。
        assertEquals(
            StatisticsDateRange("2025-12-01", "2025-12-31"),
            StatisticsRanges.resolve(StatisticsFilters(range = StatisticsRange.LAST_MONTH), LocalDate.of(2026, 1, 5)),
        )
    }

    @Test
    fun customRangeNeedsTwoParsableDatesInOrder() {
        assertEquals(
            StatisticsDateRange("2026-03-01", "2026-03-31"),
            StatisticsRanges.resolve(
                StatisticsFilters(range = StatisticsRange.CUSTOM, customFrom = "2026-03-01", customTo = "2026-03-31"),
                today,
            ),
        )
        // 倒置、缺一端、格式非法 -> null（不猜测，也不悄悄变成「全部」）。
        assertNull(StatisticsRanges.custom("2026-03-31", "2026-03-01"))
        assertNull(StatisticsRanges.custom("2026-03-01", ""))
        assertNull(StatisticsRanges.custom("2026/03/01", "2026-03-31"))
        assertFalse(StatisticsFilters(range = StatisticsRange.CUSTOM, customFrom = "x", customTo = "y").customRangeValid())
        assertTrue(StatisticsFilters(range = StatisticsRange.CUSTOM, customFrom = "2026-03-01", customTo = "2026-03-01").customRangeValid())
    }

    // -------------------------------------------------------------- 纯计算

    @Test
    fun calculatorGroupsByDayCategoryAndMerchantWithoutMixingCurrencies() {
        val rows = listOf(
            row("a", date = "2026-10-01 09:00:00", amount = "100.00", direction = "OUT", merchant = "演示咖啡店（虚构）", category = "FOOD"),
            row("b", date = "2026-10-01 19:00:00", amount = "50.00", direction = "OUT", merchant = "演示超市（虚构）", category = "GROCERIES"),
            row("c", date = "2026-10-02 10:00:00", amount = "1000.00", direction = "IN", merchant = "演示公司（虚构）", category = "INCOME"),
            row("d", date = "2026-10-02 12:00:00", amount = "20.00", direction = "OUT", merchant = "Demo Shop", category = "SHOPPING", currency = "USD"),
        )

        val snapshot = StatisticsCalculator.calculate(rows, excludeSelfTransfers = true, mode = SummaryMode.PERSONAL)
        assertEquals(4, snapshot.sampleCount)
        assertEquals(4, snapshot.includedCount)
        assertEquals("2026-10-01", snapshot.minDate)
        assertEquals("2026-10-02", snapshot.maxDate)

        // 按天：两天的笔数与币种金额。
        assertEquals(listOf("2026-10-01", "2026-10-02"), snapshot.days.map { it.date })
        assertEquals(2, snapshot.days[0].includedCount)
        assertEquals("150.00", snapshot.days[0].amounts.single { it.currency == "CNY" }.expenseDecimal)
        assertEquals(2, snapshot.days[1].includedCount)
        val day2Cny = snapshot.days[1].amounts.single { it.currency == "CNY" }
        assertEquals("1000.00", day2Cny.incomeDecimal)
        // 美元单独一行，绝不与人民币相加。
        assertEquals("20.00", snapshot.days[1].amounts.single { it.currency == "USD" }.expenseDecimal)
        assertEquals(2, snapshot.currencies.size)
        assertEquals("1000.00", snapshot.currencies.single { it.currency == "CNY" }.incomeDecimal)
        assertEquals("150.00", snapshot.currencies.single { it.currency == "CNY" }.expenseDecimal)
        assertEquals("20.00", snapshot.currencies.single { it.currency == "USD" }.expenseDecimal)

        // 按分类 / 按商户：支出降序。
        assertEquals("FOOD", snapshot.categories.first().key)
        assertEquals("100.00", snapshot.categories.first().amounts.single().expenseDecimal)
        assertEquals("演示咖啡店（虚构）", snapshot.merchants.first().key)
        assertTrue(snapshot.merchants.any { it.key == "Demo Shop" })
    }

    @Test
    fun calculatorExcludesSelfTransfersPerModeAndKeepsChaoChaoBaoInCashFlow() {
        val rows = listOf(
            row("chao-in", date = "2026-10-03 09:00:00", amount = "10000.00", direction = "OUT", transactionType = "朝朝宝转入", status = "未知", provider = ProviderKey.CMB),
            row("chao-out", date = "2026-10-04 09:00:00", amount = "10000.00", direction = "IN", transactionType = "朝朝宝转出", status = "未知", provider = ProviderKey.CMB),
            row("food", date = "2026-10-05 12:00:00", amount = "100.00", direction = "OUT", merchant = "演示便利店（虚构）"),
        )

        val personal = StatisticsCalculator.calculate(rows, excludeSelfTransfers = true, mode = SummaryMode.PERSONAL)
        assertEquals(3, personal.sampleCount)
        assertEquals(1, personal.includedCount)
        assertEquals(2, personal.excludedSelfTransferCount)
        assertEquals("10000.00", personal.selfTransferAmounts.single { it.currency == "CNY" }.expenseDecimal)
        assertEquals("10000.00", personal.selfTransferAmounts.single { it.currency == "CNY" }.incomeDecimal)
        // 被排除的朝朝宝不产生按天数据。
        assertEquals(listOf("2026-10-05"), personal.days.map { it.date })

        val cash = StatisticsCalculator.calculate(rows, excludeSelfTransfers = true, mode = SummaryMode.CASH_FLOW)
        assertEquals(3, cash.includedCount)
        assertEquals(0, cash.excludedSelfTransferCount)
        assertEquals("10000.00", cash.currencies.single().incomeDecimal)
        assertEquals("10100.00", cash.currencies.single().expenseDecimal)

        // 未勾选排除：朝朝宝按资金划转单列，不进个人收支。
        val unchecked = StatisticsCalculator.calculate(rows, excludeSelfTransfers = false, mode = SummaryMode.PERSONAL)
        assertEquals(1, unchecked.includedCount)
        assertEquals(0, unchecked.excludedSelfTransferCount)
        assertEquals("100.00", unchecked.currencies.single().expenseDecimal)
    }

    @Test
    fun emptyInputProducesReadableEmptySnapshot() {
        val snapshot = StatisticsCalculator.calculate(emptyList())
        assertTrue(snapshot.isEmpty)
        assertFalse(snapshot.hasNoIncluded)
        assertTrue(snapshot.days.isEmpty())
        assertTrue(snapshot.currencies.isEmpty())
        assertEquals("", snapshot.minDate)
        assertEquals(0, snapshot.includedCount)
        // 有记录但全部被排除：hasNoIncluded = true（界面据此给出解释）。
        val excludedOnly = StatisticsCalculator.calculate(
            listOf(row("chao", date = "2026-10-03", amount = "5.00", direction = "OUT", transactionType = "朝朝宝转入", status = "未知", provider = ProviderKey.CMB)),
            excludeSelfTransfers = true,
        )
        assertEquals(1, excludedOnly.sampleCount)
        assertEquals(0, excludedOnly.includedCount)
        assertTrue(excludedOnly.hasNoIncluded)
    }

    @Test
    fun barFractionClampsBetweenZeroAndOne() {
        assertEquals(0f, StatisticsCalculator.barFraction(BigDecimal.ZERO, BigDecimal("10")), 0.0001f)
        assertEquals(0f, StatisticsCalculator.barFraction(BigDecimal("5"), BigDecimal.ZERO), 0.0001f)
        assertEquals(0.5f, StatisticsCalculator.barFraction(BigDecimal("5"), BigDecimal("10")), 0.0001f)
        assertEquals(1f, StatisticsCalculator.barFraction(BigDecimal("10"), BigDecimal("10")), 0.0001f)
        assertEquals(1f, StatisticsCalculator.barFraction(BigDecimal("99"), BigDecimal("10")), 0.0001f)
    }

    // -------------------------------------------------------------- 热力图

    @Test
    fun heatmapLevelsAreRelativeToTheBusiestDay() {
        assertEquals(0, StatisticsHeatmapBuilder.levelOf(0, 10))
        assertEquals(0, StatisticsHeatmapBuilder.levelOf(-3, 10))
        assertEquals(1, StatisticsHeatmapBuilder.levelOf(1, 10))
        assertEquals(1, StatisticsHeatmapBuilder.levelOf(1, 1))
        assertEquals(4, StatisticsHeatmapBuilder.levelOf(10, 10))
        assertEquals(2, StatisticsHeatmapBuilder.levelOf(4, 10))
        assertEquals(3, StatisticsHeatmapBuilder.levelOf(7, 10))
    }

    @Test
    fun heatmapAlignsWeeksToMondayAndLabelsMonths() {
        val days = listOf(
            StatisticsDay("2026-10-01", 3),
            StatisticsDay("2026-10-02", 1),
            StatisticsDay("2026-11-05", 7),
        )
        val heatmap = StatisticsHeatmapBuilder.build(
            days = days,
            range = StatisticsDateRange("2026-10-01", "2026-11-05"),
            today = today,
        )
        // 2026-10-01 是周四：第一列从 9/28（周一）开始。
        assertEquals("2026-10-01", heatmap.firstDate)
        assertEquals("2026-11-05", heatmap.lastDate)
        assertTrue(heatmap.weeks.size >= 5)
        assertEquals(7, heatmap.weeks.first().cells.size)
        // 第一周周一是窗口外 -> null 占位。
        assertNull(heatmap.weeks.first().cells.first())
        // 月份标签：10 月与 11 月各一个，且落在对应列。
        assertEquals(listOf("10月", "11月"), heatmap.monthLabels.map { it.label })
        assertTrue(heatmap.monthLabels.all { it.weekIndex >= 0 && it.weekIndex < heatmap.weeks.size })
        // 颜色分级：最忙的一天（7 笔）是 4 级。
        val busiest = heatmap.weeks.flatMap { it.cells }.filterNotNull().maxByOrNull { it.count }!!
        assertEquals(4, busiest.level)
        assertEquals(11, heatmap.totalCount)
    }

    @Test
    fun heatmapTruncatesVeryLongWindowsToTheMostRecentWeeks() {
        val heatmap = StatisticsHeatmapBuilder.build(
            days = emptyList(),
            range = StatisticsDateRange("2020-01-01", "2026-10-15"),
            today = today,
        )
        assertTrue(heatmap.truncated)
        assertTrue(heatmap.weeks.size <= StatisticsHeatmapBuilder.MAX_WEEKS + 1)
        assertEquals("2026-10-15", heatmap.lastDate)
        assertEquals(0, heatmap.maxCount)
    }

    // ------------------------------------------------- 数据库：SQL 筛选一致性

    @Test
    fun statisticsFlowAppliesDateProviderDirectionAndMerchantFilters() = runBlocking {
        insert(
            event("oct-food", direction = "OUT", amount = "100.00", merchant = "演示便利店（虚构）", occurredAt = "2026-10-05 12:00:00", provider = ProviderKey.ALIPAY),
            event("oct-salary", direction = "IN", amount = "1000.00", merchant = "演示公司（虚构）", occurredAt = "2026-10-06 09:00:00", provider = ProviderKey.ALIPAY),
            event("sep-food", direction = "OUT", amount = "30.00", merchant = "演示便利店（虚构）", occurredAt = "2026-09-20 12:00:00", provider = ProviderKey.WECHAT),
            event("aug-food", direction = "OUT", amount = "7.00", merchant = "演示便利店（虚构）", occurredAt = "2026-08-01 12:00:00", provider = ProviderKey.WECHAT),
        )

        // 日期范围（本月 = 2026-10-01..10-31）。
        val october = transactions.observeStatistics(
            dateFrom = "2026-10-01", dateTo = "2026-10-31",
        ).first()
        assertEquals(2, october.sampleCount)
        assertEquals("2026-10-05", october.minDate)
        assertEquals("2026-10-06", october.maxDate)

        // 来源 + 方向 + 商户 + 日期叠加。
        val filtered = transactions.observeStatistics(
            providerId = ProviderKey.WECHAT.name,
            merchant = "便利店",
            direction = "OUT",
            dateFrom = "2026-08-01",
            dateTo = "2026-09-30",
        ).first()
        assertEquals(2, filtered.sampleCount)
        assertEquals("2026-08-01", filtered.minDate)
        assertEquals("2026-09-20", filtered.maxDate)
        assertEquals("37.00", filtered.currencies.single().expenseDecimal)

        // 与列表 / 汇总使用完全相同的条件：条数一致。
        assertEquals(
            filtered.sampleCount,
            transactions.observeMatchingCount(
                ProviderKey.WECHAT.name, null, null, "", merchant = "便利店",
                direction = "OUT", dateFrom = "2026-08-01", dateTo = "2026-09-30",
            ).first(),
        )
        assertEquals(
            filtered.sampleCount,
            transactions.observeSummary(
                ProviderKey.WECHAT.name, null, null, "", false, merchant = "便利店",
                direction = "OUT", dateFrom = "2026-08-01", dateTo = "2026-09-30",
            ).first().matchingCount,
        )
    }

    @Test
    fun statisticsTotalsMatchTheSummaryCardForTheSameFilters() = runBlocking {
        insert(
            event("chao-in", direction = "OUT", amount = "10000.00", transactionType = "朝朝宝转入", status = "未知", occurredAt = "2026-10-03 09:00:00", provider = ProviderKey.CMB),
            event("food", direction = "OUT", amount = "88.00", merchant = "演示咖啡店（虚构）", occurredAt = "2026-10-04 12:00:00", provider = ProviderKey.ALIPAY),
            event("usd", direction = "OUT", amount = "9.90", merchant = "Demo Shop", occurredAt = "2026-10-05 12:00:00", provider = ProviderKey.WECHAT, currency = "USD"),
        )

        val statistics = transactions.observeStatistics(excludeSelfTransfers = true, mode = SummaryMode.PERSONAL).first()
        val summary = transactions.observeSummary(null, null, null, "", true, SummaryMode.PERSONAL).first()
        assertEquals(summary.matchingCount, statistics.sampleCount)
        assertEquals(summary.includedCount, statistics.includedCount)
        assertEquals(summary.excludedSelfTransferCount, statistics.excludedSelfTransferCount)
        assertEquals(summary.currencies.map { it.currency }, statistics.currencies.map { it.currency })
        assertEquals(
            summary.currencies.associate { it.currency to it.expenseDecimal },
            statistics.currencies.associate { it.currency to it.expenseDecimal },
        )

        val cashStatistics = transactions.observeStatistics(excludeSelfTransfers = true, mode = SummaryMode.CASH_FLOW).first()
        val cashSummary = transactions.observeSummary(null, null, null, "", true, SummaryMode.CASH_FLOW).first()
        assertEquals(cashSummary.includedCount, cashStatistics.includedCount)
        assertEquals(
            cashSummary.currencies.associate { it.currency to it.incomeDecimal },
            cashStatistics.currencies.associate { it.currency to it.incomeDecimal },
        )
    }

    // ------------------------------------------------------------------ 辅助

    private fun row(
        id: String,
        date: String,
        amount: String,
        direction: String,
        currency: String = "CNY",
        merchant: String = "",
        category: String = TransactionCategory.UNCATEGORIZED.name,
        transactionType: String = "",
        status: String = "交易成功",
        provider: ProviderKey = ProviderKey.ALIPAY,
    ) = TransactionSummaryRow(
        eventId = id,
        providerId = provider.name,
        amountDecimal = amount,
        currency = currency,
        direction = direction,
        status = status,
        eventType = "TRANSACTION",
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
        occurredAtText = date,
        merchant = merchant,
        transactionType = transactionType,
        effectiveCategory = category,
    )

    private fun event(
        id: String,
        direction: String,
        amount: String,
        occurredAt: String,
        provider: ProviderKey,
        merchant: String = "",
        currency: String = "CNY",
        transactionType: String = "支付",
        status: String = "交易成功",
    ) = NormalizedEventEntity(
        eventId = id,
        providerId = provider.name,
        accountId = "default-${provider.name.lowercase()}",
        nativeId = null,
        eventFingerprint = "FP|$id",
        eventType = "TRANSACTION",
        direction = direction,
        amountDecimal = amount,
        currency = currency,
        occurredAtText = occurredAt,
        status = status,
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
        rawId = "raw-$id",
        merchant = merchant,
        product = "",
        transactionType = transactionType,
        note = "",
        suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        categoryOrigin = CategoryOrigin.NONE,
    )

    private fun insert(vararg events: NormalizedEventEntity) = runBlocking {
        db.dao().insertEvents(events.toList())
    }
}
