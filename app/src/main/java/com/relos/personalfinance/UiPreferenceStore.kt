package com.relos.personalfinance

import android.content.Context
import android.content.SharedPreferences
import com.relos.personalfinance.data.StatisticsChartMetric
import com.relos.personalfinance.data.StatisticsFilters
import com.relos.personalfinance.data.StatisticsGroupMode
import com.relos.personalfinance.data.StatisticsHeatmapMetric
import com.relos.personalfinance.data.StatisticsRange
import com.relos.personalfinance.data.SummaryMode

/** 统计页图表展示偏好（跨冷重启保留）。 */
internal data class StatisticsChartPrefs(
    val groupMode: StatisticsGroupMode = StatisticsGroupMode.CATEGORY,
    val chartMetric: StatisticsChartMetric = StatisticsChartMetric.EXPENSE,
    val sortModeName: String = "ABSOLUTE",
    val sortOrderName: String = "DESCENDING",
)

/**
 * 轻量 UI 视图偏好持久化（从 MainViewModel 拆出，独立保存展示/筛选状态）。
 *
 * 只存非敏感的界面视图偏好（时间段、热力图指标、图表维度/指标/排序、上次选中的月份），
 * 不存任何交易内容、商户名或凭据。
 */
internal object UiPreferenceStore {
    private const val PREF_NAME = "ui_view_prefs"
    private const val KEY_LEDGER_MONTH = "ledger_last_month"
    private const val KEY_STATS_RANGE = "stats_range"
    private const val KEY_STATS_CUSTOM_FROM = "stats_custom_from"
    private const val KEY_STATS_CUSTOM_TO = "stats_custom_to"
    private const val KEY_STATS_HEATMAP_METRIC = "stats_heatmap_metric"
    private const val KEY_STATS_GROUP_MODE = "stats_group_mode"
    private const val KEY_STATS_CHART_METRIC = "stats_chart_metric"
    private const val KEY_STATS_SORT_MODE = "stats_sort_mode"
    private const val KEY_STATS_SORT_ORDER = "stats_sort_order"

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun loadLedgerMonth(prefs: SharedPreferences): String? =
        prefs.getString(KEY_LEDGER_MONTH, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun saveLedgerMonth(prefs: SharedPreferences, month: String?) {
        val cleaned = month?.trim()?.takeIf { it.isNotEmpty() }
        prefs.edit().apply {
            if (cleaned == null) remove(KEY_LEDGER_MONTH) else putString(KEY_LEDGER_MONTH, cleaned)
        }.apply()
    }

    fun loadStatisticsFilters(
        prefs: SharedPreferences,
        excludeSelfTransfers: Boolean,
        mode: SummaryMode,
    ): StatisticsFilters {
        val range = StatisticsRange.entries.firstOrNull { it.name == prefs.getString(KEY_STATS_RANGE, null) }
            ?: StatisticsRange.ALL
        val customFrom = prefs.getString(KEY_STATS_CUSTOM_FROM, "").orEmpty()
        val customTo = prefs.getString(KEY_STATS_CUSTOM_TO, "").orEmpty()
        val heatmapMetric = StatisticsHeatmapMetric.entries.firstOrNull {
            it.name == prefs.getString(KEY_STATS_HEATMAP_METRIC, null)
        } ?: StatisticsHeatmapMetric.COUNT
        return StatisticsFilters(
            range = range,
            customFrom = customFrom,
            customTo = customTo,
            excludeSelfTransfers = excludeSelfTransfers,
            mode = mode,
            heatmapMetric = heatmapMetric,
        )
    }

    fun saveStatisticsFilters(prefs: SharedPreferences, filters: StatisticsFilters) {
        prefs.edit()
            .putString(KEY_STATS_RANGE, filters.range.name)
            .putString(KEY_STATS_CUSTOM_FROM, filters.customFrom)
            .putString(KEY_STATS_CUSTOM_TO, filters.customTo)
            .putString(KEY_STATS_HEATMAP_METRIC, filters.heatmapMetric.name)
            .apply()
    }

    fun loadStatisticsChartPrefs(context: Context): StatisticsChartPrefs = loadStatisticsChartPrefs(prefs(context))

    fun loadStatisticsChartPrefs(prefs: SharedPreferences): StatisticsChartPrefs {
        val groupMode = StatisticsGroupMode.entries.firstOrNull {
            it.name == prefs.getString(KEY_STATS_GROUP_MODE, null)
        } ?: StatisticsGroupMode.CATEGORY
        val chartMetric = StatisticsChartMetric.entries.firstOrNull {
            it.name == prefs.getString(KEY_STATS_CHART_METRIC, null)
        } ?: StatisticsChartMetric.EXPENSE
        val sortModeName = prefs.getString(KEY_STATS_SORT_MODE, "ABSOLUTE").orEmpty().ifBlank { "ABSOLUTE" }
        val sortOrderName = prefs.getString(KEY_STATS_SORT_ORDER, "DESCENDING").orEmpty().ifBlank { "DESCENDING" }
        return StatisticsChartPrefs(
            groupMode = groupMode,
            chartMetric = chartMetric,
            sortModeName = sortModeName,
            sortOrderName = sortOrderName,
        )
    }

    fun saveStatisticsChartPrefs(context: Context, value: StatisticsChartPrefs) =
        saveStatisticsChartPrefs(prefs(context), value)

    fun saveStatisticsChartPrefs(prefs: SharedPreferences, value: StatisticsChartPrefs) {
        prefs.edit()
            .putString(KEY_STATS_GROUP_MODE, value.groupMode.name)
            .putString(KEY_STATS_CHART_METRIC, value.chartMetric.name)
            .putString(KEY_STATS_SORT_MODE, value.sortModeName)
            .putString(KEY_STATS_SORT_ORDER, value.sortOrderName)
            .apply()
    }
}
