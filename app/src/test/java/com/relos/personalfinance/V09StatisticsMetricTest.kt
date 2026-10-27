package com.relos.personalfinance

import com.relos.personalfinance.data.StatisticsAmount
import com.relos.personalfinance.data.StatisticsDateRange
import com.relos.personalfinance.data.StatisticsDay
import com.relos.personalfinance.data.StatisticsHeatmapMetric
import com.relos.personalfinance.data.StatisticsHeatmapBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9：热力图金额指标必须按选定币种和 BigDecimal 结果计算。 */
class V09StatisticsMetricTest {
    private val days = listOf(
        StatisticsDay(
            date = "2026-10-01",
            includedCount = 3,
            amounts = listOf(
                StatisticsAmount("CNY", incomeDecimal = "120.10", expenseDecimal = "20.10", count = 3),
                StatisticsAmount("USD", incomeDecimal = "9.00", expenseDecimal = "1.00", count = 1),
            ),
        ),
        StatisticsDay(
            date = "2026-10-02",
            includedCount = 1,
            amounts = listOf(StatisticsAmount("CNY", incomeDecimal = "0.00", expenseDecimal = "80.00", count = 1)),
        ),
    )

    @Test
    fun amountMetricsStayInTheSelectedCurrency() {
        val heatmap = StatisticsHeatmapBuilder.build(
            days = days,
            range = StatisticsDateRange("2026-10-01", "2026-10-02"),
            metric = StatisticsHeatmapMetric.AMOUNT,
            currency = "CNY",
        )
        val cells = heatmap.weeks.flatMap { it.cells }.filterNotNull()
        assertEquals("CNY", heatmap.currency)
        assertEquals("140.20", cells.first { it.date == "2026-10-01" }.valueDecimal)
        assertEquals("80.00", cells.first { it.date == "2026-10-02" }.valueDecimal)
        assertTrue(cells.first { it.date == "2026-10-01" }.level > cells.first { it.date == "2026-10-02" }.level)
    }

    @Test
    fun netIncomeAndIncomeExpenseUseSignedValues() {
        val net = StatisticsHeatmapBuilder.build(
            days = days,
            range = StatisticsDateRange("2026-10-01", "2026-10-02"),
            metric = StatisticsHeatmapMetric.NET_INCOME,
            currency = "CNY",
        )
        val income = StatisticsHeatmapBuilder.build(
            days = days,
            range = StatisticsDateRange("2026-10-01", "2026-10-02"),
            metric = StatisticsHeatmapMetric.INCOME,
            currency = "CNY",
        )
        val expense = StatisticsHeatmapBuilder.build(
            days = days,
            range = StatisticsDateRange("2026-10-01", "2026-10-02"),
            metric = StatisticsHeatmapMetric.EXPENSE,
            currency = "CNY",
        )
        fun value(model: com.relos.personalfinance.data.StatisticsHeatmap, date: String) =
            model.weeks.flatMap { it.cells }.filterNotNull().first { it.date == date }.valueDecimal
        assertEquals("100.00", value(net, "2026-10-01"))
        assertEquals("120.10", value(income, "2026-10-01"))
        assertEquals("20.10", value(expense, "2026-10-01"))
        assertEquals("-80.00", value(net, "2026-10-02"))
    }
}
