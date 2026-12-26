@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.relos.personalfinance

import androidx.compose.foundation.layout.FlowRow

import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.ImeAction
import com.relos.personalfinance.data.BudgetConfig
import com.relos.personalfinance.data.LedgerViewOptions
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.StatisticsCalculator
import com.relos.personalfinance.data.StatisticsDateRange
import com.relos.personalfinance.data.StatisticsFilters
import com.relos.personalfinance.data.StatisticsGroup
import com.relos.personalfinance.data.StatisticsAmount
import com.relos.personalfinance.data.HeatmapCell
import com.relos.personalfinance.data.StatisticsHeatmap
import com.relos.personalfinance.data.StatisticsHeatmapBuilder
import com.relos.personalfinance.data.StatisticsHeatmapMetric
import com.relos.personalfinance.data.StatisticsGroupMode
import com.relos.personalfinance.data.StatisticsChartMetric
import com.relos.personalfinance.data.StatisticsRange
import com.relos.personalfinance.data.StatisticsSnapshot
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.CurrencySummary
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.CustomCategory
import com.relos.personalfinance.data.categoryLabelOf
import com.relos.personalfinance.forex.FxConversionResult
import com.relos.personalfinance.forex.FxGroupAmount
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.launch

/**
 * 选出统计图表的比较基准币种：先按计入统计的交易笔数，数量相同再优先 CNY，
 * 最后按币种代码稳定排序，避免同一份数据在重组后出现不同基准。
 */
internal fun dominantStatisticsCurrency(snapshot: StatisticsSnapshot): String? =
    snapshot.currencies
        .filter { it.currency.isNotBlank() && it.includedCount > 0 }
        .maxWithOrNull(
            compareBy<CurrencySummary> { it.includedCount }
                .thenBy { if (it.currency.equals("CNY", ignoreCase = true)) 1 else 0 }
                .thenBy { it.currency.uppercase() },
        )
        ?.currency

private enum class StatisticsChartSortMode(val label: String) {
    ABSOLUTE("不看正负"),
    SIGNED("区分正负"),
}

private enum class StatisticsChartSortOrder(val label: String) {
    ASCENDING("正序（小→大）"),
    DESCENDING("逆序（大→小）"),
}

/**
 * v0.8 独立统计页（底部导航「统计」）。
 *
 * 数据全部来自本机数据库；筛选条件（时间段 / 来源 / 方向 / 商户 / 分类）由 ViewModel
 * 下推 SQL，界面**不做内存过滤**。图表用 Compose 自绘（Canvas/Box/Row），不引入图表依赖。
 *
 * 页面结构（自上而下）：
 * 1. 样本范围说明 + 可删除的筛选 chips；
 * 2. 筛选区：时间段（含自定义起止日期）、来源、方向、分类、商户、排除本人互转、口径；
 * 3. 各币种收支（**分别展示，绝不跨币种相加**）+ 「统一币种（历史汇率）」（点击后才请求）；
 * 4. 按天 GitHub 风格热力图（颜色 = 当日计入笔数，含月份标签与图例）；
 * 5. 按分类 / 按商户的汇总条形图。
 */
@Composable
internal fun StatisticsScreen(
    feed: StatisticsFeed,
    onFilters: (StatisticsFilters) -> Unit,
    onReset: () -> Unit,
    onOpenMerchant: (String) -> Unit,
    onOpenCategory: (String) -> Unit = {},
    onOpenDate: (String) -> Unit = {},
    onFxOpen: () -> Unit = {},
    statisticsFxResult: FxConversionResult? = null,
    chartFxResult: FxConversionResult? = null,
    chartFxLoading: Boolean = false,
    chartFxError: String? = null,
    onFxClear: () -> Unit = {},
    onOpenMerchantConfig: () -> Unit = {},
    customCategories: List<CustomCategory> = emptyList(),
    listState: LazyListState? = null,
    // 规格 §2.2：这两个参数是**生产必填**，不再给静默 DEFAULT / {} 默认值 ——
    // 默认值正是「统计页按了没反应」的根因（事件被空回调吞掉）。
    // 需要无交互预览时请用 [StatisticsScreenPreview]，而不是在组件上留空回调。
    viewOptions: LedgerViewOptions,
    onViewOptions: (LedgerViewOptions) -> Unit,
    insights: LedgerInsightsSnapshot = LedgerInsightsSnapshot(loading = false),
    budgetConfig: BudgetConfig = BudgetConfig(),
    onSaveBudget: (BudgetConfig) -> Unit = {},
    onOpenMonth: (String) -> Unit = {},
) {
    val snapshot = feed.snapshot
    val filters = feed.filters
    val context = LocalContext.current
    val initialChartPrefs = remember(context) { UiPreferenceStore.loadStatisticsChartPrefs(context) }
    var budgetDialogOpen by rememberSaveable { mutableStateOf(false) }
    var merchantInput by rememberSaveable(filters.merchant) { mutableStateOf(filters.merchant) }
    var groupMode by rememberSaveable { mutableStateOf(initialChartPrefs.groupMode) }
    // 提升到统计页顶层并用 rememberSaveable + UiPreferenceStore 保存，
    // 从分类/商户下钻到交易明细再返回，或冷重启 App 后，净收入/排序/维度都不会重置回默认支出。
    var chartMetric by rememberSaveable { mutableStateOf(initialChartPrefs.chartMetric) }
    var chartSortMode by rememberSaveable {
        mutableStateOf(
            StatisticsChartSortMode.entries.firstOrNull { it.name == initialChartPrefs.sortModeName }
                ?: StatisticsChartSortMode.ABSOLUTE,
        )
    }
    var chartSortOrder by rememberSaveable {
        mutableStateOf(
            StatisticsChartSortOrder.entries.firstOrNull { it.name == initialChartPrefs.sortOrderName }
                ?: StatisticsChartSortOrder.DESCENDING,
        )
    }
    var showAllGroups by rememberSaveable { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(groupMode, chartMetric, chartSortMode, chartSortOrder) {
        UiPreferenceStore.saveStatisticsChartPrefs(
            context,
            StatisticsChartPrefs(
                groupMode = groupMode,
                chartMetric = chartMetric,
                sortModeName = chartSortMode.name,
                sortOrderName = chartSortOrder.name,
            ),
        )
    }
    val statisticsListState = listState ?: rememberLazyListState()
    val statisticsScrollScope = rememberCoroutineScope()

    LazyColumn(
        state = statisticsListState,
        modifier = Modifier.fillMaxSize().testTag("statistics-screen"),
        contentPadding = LedgerPagePadding,
        verticalArrangement = Arrangement.spacedBy(LedgerSectionGap),
    ) {
        item {
            LedgerHeader("统计") {
                TextButton(
                    onClick = { statisticsScrollScope.launch { statisticsListState.animateScrollToItem(4) } },
                    modifier = Modifier.testTag("statistics-jump-heatmap"),
                ) { Text("热力图") }
                TextButton(onClick = onOpenMerchantConfig) { Text("合并商户") }
            }
        }
        item {
            FilterCard(
                filters = filters,
                context = {
                        Surface(
                            Modifier.fillMaxWidth().testTag("statistics-context-bar"),
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                        ) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "当前范围",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        when {
                                            feed.dateRange != null -> feed.dateRange.label
                                            filters.range == StatisticsRange.CUSTOM -> "自定义日期未完整填写"
                                            feed.loading -> "正在读取账单日期"
                                            snapshot.minDate.isNotBlank() && snapshot.maxDate.isNotBlank() ->
                                                if (snapshot.minDate == snapshot.maxDate) snapshot.minDate
                                                else "${snapshot.minDate} 至 ${snapshot.maxDate}"
                                            else -> "暂无账单日期"
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                                Text(
                                    if (feed.loading) "计算中…" else "${snapshot.currencies.size.coerceAtLeast(0)} 种币种",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                },
                merchantInput = merchantInput,
                onMerchantInput = { merchantInput = it },
                onMerchantCommit = { onFilters(filters.copy(merchant = merchantInput.trim())) },
                onFilters = onFilters,
                onReset = onReset,
                customCategories = customCategories,
                viewOptions = viewOptions,
                onViewOptions = onViewOptions,
            )
        }
        item {
            CurrencyTotalsCard(
                snapshot = snapshot,
                mode = filters.mode,
                loading = feed.loading,
                onFxOpen = onFxOpen,
                fxResult = statisticsFxResult,
                onFxClear = onFxClear,
            )
        }
        item {
            BudgetAndAlertsCard(
                analysis = insights.budget,
                config = budgetConfig,
                customCategories = customCategories,
                onOpenConfig = { budgetDialogOpen = true },
                onOpenMerchant = onOpenMerchant,
                onOpenCategory = onOpenCategory,
            )
        }
        item {
            TrendComparisonCard(
                trend = insights.trend,
                loading = insights.loading,
                customCategories = customCategories,
                onOpenMonth = onOpenMonth,
                onOpenCategory = onOpenCategory,
                onOpenMerchant = onOpenMerchant,
            )
        }
        item {
            SampleRangeCard(
                filters = filters,
                dateRange = feed.dateRange,
                snapshot = snapshot,
                loading = feed.loading,
                rangeNotice = feed.rangeNotice,
            )
        }
        item {
            HeatmapCard(
                snapshot = snapshot,
                dateRange = feed.dateRange,
                loading = feed.loading,
                filters = filters,
                onFilters = onFilters,
                onOpenDate = onOpenDate,
            )
        }
        item {
            GroupChartCard(
                snapshot = snapshot,
                mode = if (filters.merchant.isNotBlank()) StatisticsGroupMode.MERCHANT else groupMode,
                onMode = {
                    groupMode = it
                    showAllGroups = false
                },
                metric = chartMetric,
                onMetric = {
                    chartMetric = it
                    showAllGroups = false
                },
                sortMode = chartSortMode,
                onSortMode = { chartSortMode = it },
                sortOrder = chartSortOrder,
                onSortOrder = { chartSortOrder = it },
                showAllGroups = showAllGroups,
                onShowAllGroups = { showAllGroups = it },
                onOpenMerchant = onOpenMerchant,
                onOpenCategory = onOpenCategory,
                currencyMode = filters.mode,
                customCategories = customCategories,
                fxResult = statisticsFxResult ?: chartFxResult,
                fxLoading = chartFxLoading && statisticsFxResult == null,
                fxError = chartFxError.takeIf { statisticsFxResult == null },
            )
        }
        item {
            RecurringExpensesCard(
                snapshot = insights.recurring,
                loading = insights.loading,
                customCategories = customCategories,
                onOpenMerchant = onOpenMerchant,
            )
        }
        item {
            Text(
                "只汇总已导入记录；热力图显示最近 ${StatisticsHeatmapBuilder.MAX_WEEKS} 周。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (budgetDialogOpen) {
        BudgetConfigDialog(
            current = budgetConfig,
            customCategories = customCategories,
            onDismiss = { budgetDialogOpen = false },
            onSave = onSaveBudget,
        )
    }
}

@Composable
private fun HeatmapControlsContent(
    snapshot: StatisticsSnapshot,
    filters: StatisticsFilters,
    dateRange: StatisticsDateRange?,
    onFilters: (StatisticsFilters) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ProtoFilterMenu(
                label = filters.heatmapRange?.label ?: "跟随统计时间段",
                options = listOf(null to "跟随统计时间段") + StatisticsRange.entries.map { it.name to it.label },
                selected = filters.heatmapRange?.name,
                onSelected = { id ->
                    val selected = id?.let { value -> StatisticsRange.entries.firstOrNull { it.name == value } }
                    onFilters(
                        filters.copy(
                            heatmapRange = selected,
                            heatmapCustomFrom = if (selected == StatisticsRange.CUSTOM) filters.heatmapCustomFrom else "",
                            heatmapCustomTo = if (selected == StatisticsRange.CUSTOM) filters.heatmapCustomTo else "",
                        ),
                    )
                },
            )
            val actualRange = filters.resolvedHeatmapRange(LocalDate.now(), dateRange)
            Text(
                if (actualRange == null) "按样本全部日期" else actualRange.label,
                Modifier.align(Alignment.CenterVertically),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (filters.heatmapRange == StatisticsRange.CUSTOM) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DateField("开始日期", filters.heatmapCustomFrom) { onFilters(filters.copy(heatmapCustomFrom = it)) }
                Text("至", Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.bodySmall)
                DateField("结束日期", filters.heatmapCustomTo) { onFilters(filters.copy(heatmapCustomTo = it)) }
            }
            if (!filters.heatmapCustomRangeValid()) {
                Text(
                    "热力图自定义时间段需要两个日期且开始不晚于结束。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("指标", Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            StatisticsHeatmapMetric.entries.forEach { metric ->
                ProtoChip(
                    selected = filters.heatmapMetric == metric,
                    onClick = { onFilters(filters.copy(heatmapMetric = metric)) },
                    label = { Text(metric.label) },
                    modifier = Modifier.testTag("statistics-heatmap-metric-${metric.name}"),
                )
            }
        }
        if (filters.heatmapMetric != StatisticsHeatmapMetric.COUNT) {
            val currencies = snapshot.currencies.map { it.currency }.distinct()
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("币种", Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                currencies.forEach { currency ->
                    ProtoChip(
                        selected = (filters.heatmapCurrency ?: currencies.firstOrNull()) == currency,
                        onClick = { onFilters(filters.copy(heatmapCurrency = currency)) },
                        label = { Text(currency) },
                        modifier = Modifier.testTag("statistics-heatmap-currency-$currency"),
                    )
                }
                if (currencies.isEmpty()) Text("暂无币种", Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                "金额指标只显示选定币种，不把不同币种直接相加。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * **仅用于 Compose Preview / 静态截图**的包装器（规格 §2.2）。
 *
 * 生产组件 [StatisticsScreen] 的 `viewOptions` / `onViewOptions` 是必填参数，
 * 这样任何真实页面都必须把状态接回 ViewModel；预览需要「无交互」时用这个包装器，
 * 让不回写状态的意图在调用点显式写出来，而不是靠组件上的空默认回调悄悄兜底。
 */
@Composable
internal fun StatisticsScreenPreview(
    feed: StatisticsFeed,
    viewOptions: LedgerViewOptions = LedgerViewOptions.DEFAULT,
    onFilters: (StatisticsFilters) -> Unit = {},
    onReset: () -> Unit = {},
    onOpenMerchant: (String) -> Unit = {},
) {
    StatisticsScreen(
        feed = feed,
        onFilters = onFilters,
        onReset = onReset,
        onOpenMerchant = onOpenMerchant,
        viewOptions = viewOptions,
        // 预览没有 ViewModel：显示规则的切换不回写任何业务状态。
        onViewOptions = {},
    )
}
/** 汇总图的分组维度。 */
@Composable
private fun FilterCard(
    filters: StatisticsFilters,
    context: @Composable () -> Unit,
    merchantInput: String,
    onMerchantInput: (String) -> Unit,
    onMerchantCommit: () -> Unit,
    onFilters: (StatisticsFilters) -> Unit,
    onReset: () -> Unit,
    customCategories: List<CustomCategory> = emptyList(),
    viewOptions: LedgerViewOptions,
    onViewOptions: (LedgerViewOptions) -> Unit,
) {
    var advancedOpen by rememberSaveable { mutableStateOf(false) }
    Surface(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            context()
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                StatisticsRange.entries.chunked(3).forEach { ranges ->
                    LedgerSegments {
                        ranges.forEach { range ->
                            LedgerSegment(
                                label = range.label,
                                selected = filters.range == range,
                                onClick = { onFilters(filters.copy(range = range)) },
                                modifier = Modifier.testTag("statistics-range-${range.name}"),
                            )
                        }
                    }
                }
            }
            if (filters.range == StatisticsRange.CUSTOM) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DateField("开始日期", filters.customFrom) { onFilters(filters.copy(customFrom = it)) }
                    Text("至", Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.bodySmall)
                    DateField("结束日期", filters.customTo) { onFilters(filters.copy(customTo = it)) }
                }
                if (!filters.customRangeValid()) {
                    Text(
                        "自定义时间段需要两个日期（yyyy-MM-dd）且开始不晚于结束；当前不按日期筛选。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            ActiveFilterChips(filters, onFilters, customCategories)
            if (filters.activeCount() > 0 || advancedOpen) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(
                        onClick = onReset,
                        enabled = filters.activeCount() > 0,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) { Text("重置筛选") }
                }
            }
            val advancedFilters = listOfNotNull(
                filters.providerId?.takeIf { it.isNotBlank() },
                filters.direction,
                filters.categoryId,
                filters.merchant.takeIf { it.isNotBlank() },
            ).size
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (advancedFilters == 0) "更多筛选与显示"
                    else "更多筛选（已用 $advancedFilters 项）",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = { advancedOpen = !advancedOpen },
                    modifier = Modifier.testTag("statistics-advanced-toggle"),
                ) {
                    Text(if (advancedOpen) "收起" else "展开", style = MaterialTheme.typography.labelMedium)
                    LedgerChevron(advancedOpen)
                }
            }
            if (advancedOpen) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ProtoFilterMenu(
                    label = filters.providerId?.let(::providerText) ?: "全部来源",
                    options = listOf(null to "全部来源") + ProviderKey.entries.map { it.name to it.label },
                    selected = filters.providerId,
                    onSelected = { onFilters(filters.copy(providerId = it)) },
                )
                ProtoFilterMenu(
                    label = when (filters.direction) { "IN" -> "仅收入"; "OUT" -> "仅支出"; else -> "全部方向" },
                    options = listOf(null to "全部方向", "IN" to "仅收入", "OUT" to "仅支出"),
                    selected = filters.direction,
                    onSelected = { onFilters(filters.copy(direction = it)) },
                )
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ProtoFilterMenu(
                    label = filters.categoryId?.let { categoryLabelOf(it, customCategories) } ?: "全部分类",
                    options = listOf(null to "全部分类") + TransactionCategory.entries.map { it.name to it.label } + customCategories.map { it.id to it.label },
                    selected = filters.categoryId,
                    onSelected = { onFilters(filters.copy(categoryId = it)) },
                )
                ProtoFilterMenu(
                    label = if (filters.mode == SummaryMode.PERSONAL) "消费收支" else "资金流水",
                    options = listOf(SummaryMode.PERSONAL.name to "消费收支", SummaryMode.CASH_FLOW.name to "资金流水"),
                    selected = filters.mode.name,
                    onSelected = { id -> SummaryMode.entries.firstOrNull { it.name == id }?.let { onFilters(filters.copy(mode = it)) } },
                )
            }
            // 审计 S-10：商户筛选统一「键盘搜索 + 单独确认」，未提交的文本要明确提示。
            ProtoTextField(
                value = merchantInput,
                onValueChange = onMerchantInput,
                placeholder = { Text("按商户筛选（例如 示例咖啡店）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onMerchantCommit() }),
                modifier = Modifier.fillMaxWidth().testTag("statistics-merchant-input"),
                trailingIcon = {
                    if (merchantInput.isNotBlank()) {
                        TextButton(onClick = { onMerchantInput(""); onFilters(filters.copy(merchant = "")) }) { Text("清除") }
                    }
                },
            )
            if (merchantInput.trim() != filters.merchant) {
                Text(
                    "未应用的商户筛选：「${merchantInput.trim()}」，点下面的按钮或键盘搜索键才会生效。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("statistics-merchant-draft"),
                )
            }
            PButtonPrimary(
                onClick = onMerchantCommit,
                enabled = merchantInput.trim() != filters.merchant,
                modifier = Modifier.fillMaxWidth().testTag("statistics-merchant-apply"),
            ) { Text(if (merchantInput.isBlank()) "应用商户筛选" else "应用商户：${merchantInput.trim()}") }
            // 审计 S-03：与账单页同一套「交易显示规则」，互转/退款各一行三选一，
            // 不再用「排除本人互转」单个开关表达三种语义（P0-01 / P0-02）。
            Text("显示选项", style = MaterialTheme.typography.titleSmall)
            VisibilityRulesRow(
                options = viewOptions,
                onSelfTransfer = { onViewOptions(viewOptions.withSelfTransfer(it)) },
                onRefund = { onViewOptions(viewOptions.withRefund(it)) },
                onValidity = { onViewOptions(viewOptions.withValidity(it)) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "显示选项决定哪些记录参与统计；统计方式决定按个人消费收支还是全部资金流水汇总。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateField(label: String, value: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
        Text(if (value.isBlank()) label else value, fontSize = 12.sp)
    }
    if (open) {
        val state = rememberDatePickerState()
        DatePickerDialog(
            onDismissRequest = { open = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { millis ->
                        onPick(Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toString())
                    }
                    open = false
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { open = false }) { Text("取消") } },
        ) { DatePicker(state = state) }
    }
}

@Composable
private fun ActiveFilterChips(
    filters: StatisticsFilters,
    onFilters: (StatisticsFilters) -> Unit,
    customCategories: List<CustomCategory> = emptyList(),
) {
    val chips = ArrayList<ActiveChip>()
    if (filters.range != StatisticsRange.ALL) {
        chips += ActiveChip("时间段", filters.range.label) {
            onFilters(filters.copy(range = StatisticsRange.ALL, customFrom = "", customTo = ""))
        }
    }
    filters.providerId?.let { id ->
        chips += ActiveChip("来源", providerText(id)) { onFilters(filters.copy(providerId = null)) }
    }
    filters.direction?.let { direction ->
        chips += ActiveChip("方向", if (direction == "IN") "仅收入" else "仅支出") {
            onFilters(filters.copy(direction = null))
        }
    }
    filters.categoryId?.let { id ->
        chips += ActiveChip("分类", categoryLabelOf(id, customCategories)) {
            onFilters(filters.copy(categoryId = null))
        }
    }
    if (filters.merchant.isNotBlank()) {
        chips += ActiveChip("商户", filters.merchant.trim()) { onFilters(filters.copy(merchant = "")) }
    }
    if (chips.isEmpty()) return
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        chips.forEach { chip ->
            ProtoChip(
                selected = true,
                onClick = chip.remove,
                label = { Text("${chip.prefix}：${chip.value} ✕") },
                modifier = Modifier.testTag("statistics-chip-${chip.prefix}"),
            )
        }
    }
}

/** 一个可删除的筛选 chip（前缀 + 值 + 删除动作）。 */
private class ActiveChip(val prefix: String, val value: String, val remove: () -> Unit)

@Composable
private fun SampleRangeCard(
    filters: StatisticsFilters,
    dateRange: StatisticsDateRange?,
    snapshot: StatisticsSnapshot,
    loading: Boolean,
    rangeNotice: String?,
) {
    val sampleRangeText = when {
        snapshot.minDate.isBlank() || snapshot.maxDate.isBlank() -> ""
        snapshot.minDate == snapshot.maxDate -> snapshot.minDate
        else -> "${snapshot.minDate} 至 ${snapshot.maxDate}"
    }
    val distinctRange = dateRange != null && sampleRangeText.isNotBlank() &&
        (snapshot.minDate != dateRange.from || snapshot.maxDate != dateRange.to)
    val summary = snapshot.summary
    val exclusionParts = buildList {
        if (snapshot.excludedSelfTransferCount > 0) add("本人互转 ${snapshot.excludedSelfTransferCount} 笔")
        if (summary.excludedCapitalTransferCount > 0) add("资金划转 ${summary.excludedCapitalTransferCount} 笔")
        if (summary.excludedReconciledCount > 0) add("已抵扣退款 ${summary.excludedReconciledCount} 笔")
        if (summary.deduplicatedSourceCount > 0) add("已合并来源 ${summary.deduplicatedSourceCount} 笔")
        if (summary.excludedUncertainCount > 0) add("未完成或待核对 ${summary.excludedUncertainCount} 笔")
        if (summary.pendingRefundCount > 0) add("待匹配退款 ${summary.pendingRefundCount} 笔")
    }
    Surface(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "当前样本 ${TransactionPresentation.formatCount(snapshot.sampleCount)} 笔" +
                    if (!distinctRange && sampleRangeText.isNotBlank()) " · $sampleRangeText" else "",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.testTag("statistics-sample-range"),
            )
            if (distinctRange) {
                Text(
                    "筛选区间：${dateRange.label} · 实际样本区间：$sampleRangeText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "计入 ${TransactionPresentation.formatCount(snapshot.includedCount)} 笔" +
                    (if (exclusionParts.isNotEmpty()) " · 排除：${exclusionParts.joinToString("、")}" else " · 无排除项") +
                    " · " + (if (filters.mode == SummaryMode.PERSONAL) "消费收支" else "资金流水") +
                    " · " + (if (filters.excludeSelfTransfers) "排除本人互转" else "计入本人互转"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("statistics-scope-summary"),
            )
            if (loading) Text("正在汇总…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            rangeNotice?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (snapshot.isEmpty) {
                Text(
                    // v0.13.19：汇总中的「空」是暂定状态，不能直接说成「没有记录」——
                    // 数据落下来之后这句会消失，用户会以为界面在闪。
                    if (loading) {
                        "正在读取这个范围的记录…"
                    } else {
                        "这个筛选范围还没有记录：可以放宽时间段、清空商户或换个来源。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (snapshot.hasNoIncluded) {
                Text(
                    "命中的 ${snapshot.sampleCount} 笔都被排除或方向不可信（本人互转 / 待核对），所以收支合计为 0。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun CurrencyTotalsCard(
    snapshot: StatisticsSnapshot,
    mode: SummaryMode,
    loading: Boolean,
    onFxOpen: () -> Unit,
    fxResult: FxConversionResult? = null,
    onFxClear: () -> Unit = {},
) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (fxResult == null) "各币种收支" else "统一币种收支",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    if (mode == SummaryMode.PERSONAL) "消费收支" else "资金流水",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            fxResult?.let { result ->
                Surface(
                    Modifier.fillMaxWidth().testTag("statistics-fx-result"),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.24f)),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (result.missingCount > 0) "统一币种（部分折算）· ${result.targetCurrency}"
                            else "统一币种收支 · ${result.targetCurrency}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            "收入 ${TransactionPresentation.currencyAmount(result.incomeDecimal, result.targetCurrency)}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            "支出 ${TransactionPresentation.currencyAmount(result.expenseDecimal, result.targetCurrency)}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            "已折算 ${result.convertedCount} 笔 · 未折算 ${result.missingCount} 笔；原币种明细仍保留。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        TextButton(onClick = onFxClear) { Text("恢复原币显示") }
                    }
                }
            }
            if (loading) {
                Text("正在计算收支…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (snapshot.currencies.isEmpty()) {
                Text(
                    "没有可计入的记录（被排除的本人互转、待核对或失败记录不计入）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (fxResult == null) snapshot.currencies.forEach { currency ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(currency.currency, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Text("${currency.includedCount} 笔", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                FlowSummaryValues(
                    netLabel = null,
                    incomeLabel = "收入",
                    expenseLabel = "支出",
                    income = TransactionPresentation.currencyAmount(currency.incomeDecimal, currency.currency),
                    expense = TransactionPresentation.currencyAmount(currency.expenseDecimal, currency.currency),
                )
            }
            if (snapshot.selfTransferAmounts.isNotEmpty()) {
                Text(
                    "已排除本人互转：" + snapshot.selfTransferAmounts.joinToString("；") {
                        "${it.currency} 收入 ${it.incomeDecimal} / 支出 ${it.expenseDecimal}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 审计 U-01 / I-08：折算入口与账单页共用次按钮造型和同一句文案。
            if (snapshot.currencies.size > 1) {
                PButtonSecondary(
                    onClick = onFxOpen,
                    modifier = Modifier.fillMaxWidth().testTag("statistics-fx-button"),
                ) { Text("统一币种（历史汇率）") }
            }
        }
    }
}

/** 热力图颜色分级：正值为绿、负值为红，绝对值越大颜色越深。 */
private val HEATMAP_NEUTRAL = Color(0xFF26332C)
private val HEATMAP_POSITIVE_COLORS = listOf(
    HEATMAP_NEUTRAL,
    Color(0xFF9BE9A8),
    Color(0xFF40C463),
    Color(0xFF30A14E),
    Color(0xFF216E39),
)
private val HEATMAP_NEGATIVE_COLORS = listOf(
    HEATMAP_NEUTRAL,
    Color(0xFFF8B4B4),
    Color(0xFFF05252),
    Color(0xFFE02424),
    Color(0xFF9B1C1C),
)

private fun heatmapColor(day: HeatmapCell?, metric: StatisticsHeatmapMetric): Color {
    if (day == null || day.level <= 0) return HEATMAP_NEUTRAL
    // 支出本身在模型里保存为正的“支出额”，展示时按负值着红色；净收入直接按符号判断。
    // level > 0 时 valueDecimal 必然非零，直接判负号避免 371 格热力图每次重组重复解析 BigDecimal。
    val negative = metric == StatisticsHeatmapMetric.EXPENSE || day.valueDecimal.startsWith('-')
    val palette = if (negative) HEATMAP_NEGATIVE_COLORS else HEATMAP_POSITIVE_COLORS
    return palette[day.level.coerceIn(0, palette.lastIndex)]
}

@Composable
private fun HeatmapCard(
    snapshot: StatisticsSnapshot,
    dateRange: StatisticsDateRange?,
    loading: Boolean,
    filters: StatisticsFilters,
    onFilters: (StatisticsFilters) -> Unit,
    onOpenDate: (String) -> Unit,
) {
    val heatmapRange = filters.resolvedHeatmapRange(LocalDate.now(), dateRange)
    val heatmap = remember(snapshot, heatmapRange, filters.heatmapMetric, filters.heatmapCurrency) {
        StatisticsHeatmapBuilder.build(snapshot.days, heatmapRange, metric = filters.heatmapMetric, currency = filters.heatmapCurrency ?: snapshot.currencies.firstOrNull()?.currency)
    }
    var selectedDay by remember { mutableStateOf<HeatmapCell?>(null) }
    Surface(
        Modifier.fillMaxWidth().testTag("statistics-heatmap"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "每日热度 · ${heatmap.metric.label}${heatmap.currency?.let { " · $it" } ?: ""}",
                style = MaterialTheme.typography.titleMedium,
            )
            HeatmapControlsContent(snapshot = snapshot, filters = filters, dateRange = dateRange, onFilters = onFilters)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            // 审计 S-11：标题里直接给出「当前热力图时间」，不用只写「可不同」。
            Text(
                if (heatmapRange == dateRange) "时间范围与上方统计一致" else "热力图范围 · ${heatmapRange?.label ?: "全部样本日期"}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("statistics-heatmap-range"),
            )
            Text(
                if (heatmap.maxCount > 0 || heatmap.maxValueDecimal != "0.00") {
                    if (heatmap.metric == StatisticsHeatmapMetric.COUNT) "颜色深浅 = 当日计入笔数（最多 ${heatmap.maxCount} 笔 · 合计 ${heatmap.totalCount} 笔）"
                    else "颜色深浅 = 当日${heatmap.metric.label}绝对值；示例值按${heatmap.currency ?: "所选币种"}显示"
                } else {
                    "当前范围内没有可计入的记录"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when {
                loading -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                heatmap.isEmpty -> Text("暂无热力图数据", style = MaterialTheme.typography.bodySmall)
                else -> {
                    val legend: @Composable () -> Unit = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            DateField("按日期查明细", value = "", onPick = onOpenDate)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (heatmap.metric == StatisticsHeatmapMetric.COUNT) {
                                    Text("少", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    HEATMAP_POSITIVE_COLORS.forEach { color ->
                                        Box(Modifier.size(11.dp).background(color, RoundedCornerShape(2.dp)))
                                    }
                                    Text("多", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                } else {
                                    Text("负", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    HEATMAP_NEGATIVE_COLORS.drop(1).reversed().forEach { color ->
                                        Box(Modifier.size(11.dp).background(color, RoundedCornerShape(2.dp)))
                                    }
                                    Box(Modifier.size(11.dp).background(HEATMAP_NEUTRAL, RoundedCornerShape(2.dp)))
                                    HEATMAP_POSITIVE_COLORS.drop(1).forEach { color ->
                                        Box(Modifier.size(11.dp).background(color, RoundedCornerShape(2.dp)))
                                    }
                                    Text("正", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
                        val gridWidth = (heatmap.weeks.size * 15).dp
                        val legendNeed = 190.dp * fontScale.coerceAtLeast(1f)
                        if (gridWidth + legendNeed <= maxWidth) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                HeatmapGrid(heatmap) { selectedDay = it }
                                androidx.compose.foundation.layout.Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                                    legend()
                                }
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                HeatmapGrid(heatmap) { selectedDay = it }
                                legend()
                            }
                        }
                    }
                }
            }
            if (heatmap.truncated) {
                Text(
                    "范围超过 ${StatisticsHeatmapBuilder.MAX_WEEKS} 周，只显示最近部分；请选择更窄的时间段。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
    selectedDay?.let { day ->
        AlertDialog(
            onDismissRequest = { selectedDay = null },
            title = { Text(day.date) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("计入 ${day.count} 笔", style = MaterialTheme.typography.bodyLarge)
                    if (day.currency != null) {
                        Text("收入 ${TransactionPresentation.currencyAmount(day.incomeDecimal, day.currency)}")
                        Text("支出 ${TransactionPresentation.currencyAmount(day.expenseDecimal, day.currency)}")
                        Text("净收入 ${signedCurrencyAmount(BigDecimal(day.incomeDecimal).subtract(BigDecimal(day.expenseDecimal)).toPlainString(), day.currency)}")
                        if (heatmap.metric == StatisticsHeatmapMetric.COUNT) {
                            Text("当前指标：${day.count} 笔")
                        } else {
                            Text(
                                "当前指标：${heatmap.metric.label} " +
                                    if (heatmap.metric == StatisticsHeatmapMetric.NET_INCOME) signedCurrencyAmount(day.valueDecimal, day.currency)
                                    else TransactionPresentation.currencyAmount(day.valueDecimal, day.currency),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = { onOpenDate(day.date); selectedDay = null }) { Text("查看当日明细") }
                    TextButton(onClick = { selectedDay = null }) { Text("关闭") }
                }
            },
        )
    }
}

private fun signedCurrencyAmount(amount: String, currency: String): String {
    val value = runCatching { BigDecimal(amount) }.getOrDefault(BigDecimal.ZERO)
    val sign = if (value.signum() < 0) "−" else "+"
    return sign + TransactionPresentation.currencyAmount(value.abs().toPlainString(), currency)
}

@Composable
private fun HeatmapGrid(heatmap: StatisticsHeatmap, onDayClick: (HeatmapCell) -> Unit) {
    val scroll = rememberScrollState()
    val cell = 12.dp
    val gap = 3.dp
    val platformConfiguration = LocalViewConfiguration.current
    // Expanding adjacent cells to the default minimum makes their touch bounds overlap.
    // The date picker supplies a full-sized alternative for jumping to an exact day.
    val gridConfiguration = remember(platformConfiguration) {
        object : ViewConfiguration by platformConfiguration {
            override val minimumTouchTargetSize = DpSize(cell, cell)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.horizontalScroll(scroll)) {
            MonthLabels(heatmap, cell, gap)
        }
        CompositionLocalProvider(LocalViewConfiguration provides gridConfiguration) {
            Row(Modifier.horizontalScroll(scroll)) {
                heatmap.weeks.forEach { week ->
                    Column(
                        Modifier.padding(end = gap).semantics {
                            contentDescription = "第 ${week.index + 1} 周"
                        },
                        verticalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        week.cells.forEach { day ->
                            Box(
                                Modifier
                                    .size(cell)
                                    .clickable(enabled = day != null) { day?.let(onDayClick) }
                                    .background(
                                        color = heatmapColor(day, heatmap.metric),
                                        shape = RoundedCornerShape(2.dp),
                                    )
                                    .semantics {
                                        contentDescription = when {
                                            day == null -> "无数据"
                                            day.count == 0 -> "${day.date} 没有计入记录"
                                            else -> if (heatmap.metric == StatisticsHeatmapMetric.COUNT) "${day.date} ${day.count} 笔" else "${day.date} ${heatmap.metric.label} ${if (heatmap.metric == StatisticsHeatmapMetric.NET_INCOME) signedCurrencyAmount(day.valueDecimal, day.currency.orEmpty()) else day.valueDecimal} ${day.currency.orEmpty()}"
                                        }
                                    },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MonthLabels(heatmap: StatisticsHeatmap, cell: androidx.compose.ui.unit.Dp, gap: androidx.compose.ui.unit.Dp) {
    val labels = heatmap.monthLabels
    if (labels.isEmpty()) return
    Row {
        labels.forEachIndexed { index, label ->
            val endWeek = labels.getOrNull(index + 1)?.weekIndex ?: heatmap.weeks.size
            val span = (endWeek - label.weekIndex).coerceAtLeast(1)
            Box(Modifier.width((cell + gap) * span)) {
                Text(
                    label.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun GroupChartCard(
    snapshot: StatisticsSnapshot,
    mode: StatisticsGroupMode,
    onMode: (StatisticsGroupMode) -> Unit,
    metric: StatisticsChartMetric,
    onMetric: (StatisticsChartMetric) -> Unit,
    sortMode: StatisticsChartSortMode,
    onSortMode: (StatisticsChartSortMode) -> Unit,
    sortOrder: StatisticsChartSortOrder,
    onSortOrder: (StatisticsChartSortOrder) -> Unit,
    showAllGroups: Boolean,
    onShowAllGroups: (Boolean) -> Unit,
    onOpenMerchant: (String) -> Unit,
    onOpenCategory: (String) -> Unit,
    currencyMode: SummaryMode,
    customCategories: List<CustomCategory> = emptyList(),
    fxResult: FxConversionResult? = null,
    fxLoading: Boolean = false,
    fxError: String? = null,
) {
    val groups: List<StatisticsGroup> =
        when (mode) {
            StatisticsGroupMode.CATEGORY -> snapshot.categories
            StatisticsGroupMode.MERCHANT -> snapshot.merchants
            StatisticsGroupMode.CHANNEL -> snapshot.channels
        }
    Surface(
        Modifier.fillMaxWidth().testTag("statistics-groups"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("收支分布", style = MaterialTheme.typography.titleMedium)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("维度", Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                StatisticsGroupMode.entries.forEach { item ->
                    ProtoChip(
                        selected = mode == item,
                        onClick = { onMode(item) },
                        label = { Text(item.label, style = MaterialTheme.typography.labelMedium) },
                        modifier = Modifier.testTag("statistics-group-${item.name}"),
                    )
                }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("指标", Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                StatisticsChartMetric.entries.forEach { item ->
                    ProtoChip(
                        selected = metric == item,
                        onClick = { onMetric(item) },
                        label = { Text(item.label, style = MaterialTheme.typography.labelMedium) },
                        modifier = Modifier.testTag("statistics-chart-${item.name}"),
                    )
                }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("排序", Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                StatisticsChartSortMode.entries.forEach { item ->
                    ProtoChip(
                        selected = sortMode == item,
                        onClick = { onSortMode(item) },
                        label = { Text(item.label, style = MaterialTheme.typography.labelMedium) },
                        modifier = Modifier.testTag("statistics-chart-sort-mode-${item.name}"),
                    )
                }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("顺序", Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                StatisticsChartSortOrder.entries.forEach { item ->
                    ProtoChip(
                        selected = sortOrder == item,
                        onClick = { onSortOrder(item) },
                        label = { Text(if (item == StatisticsChartSortOrder.ASCENDING) "升序 ↑" else "降序 ↓", style = MaterialTheme.typography.labelMedium) },
                        modifier = Modifier.testTag("statistics-chart-sort-order-${item.name}"),
                    )
                }
            }
            Text(
                if (fxResult != null) {
                    "柱子以 0 为中线：已按 ${fxResult.targetCurrency} 折算后比较长度；金额标签始终保留正负号。"
                } else if (fxLoading) {
                    "正在获取历史汇率，完成后按交易笔数最多的币种比较柱长…"
                } else if (fxError != null) {
                    "历史汇率暂不可用，当前只展示各币种金额，不比较跨币种柱长。"
                } else {
                    "柱子以 0 为中线：负数向左、正数向右；金额标签始终保留正负号。"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // 审计 S-09：多币种排序要让用户知道比较基准，避免把不同币种的柱长当成可直接比较。
            if (snapshot.currencies.size > 1) {
                Text(
                    "当前有 ${snapshot.currencies.size} 个币种：排序只在各币种内部按金额比较；未折算前不同币种的柱长不可直接对照，需要比较请先「统一币种」。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("statistics-multi-currency-note"),
                )
            }
            if (mode == StatisticsGroupMode.CATEGORY) {
                Text(
                    "分类拆分时，同一笔交易可涉及多个分类；各分类笔数不能直接相加。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (groups.isEmpty()) {
                Text(
                    "没有可汇总的分组：换个时间段或清空筛选试试。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 分组顺序跟随当前指标和排序口径：绝对值模式按柱长排序，相对值模式按带符号数值排序。
            // 缓存多币种判定、预解析排序键、排序结果与柱长上限，避免滚动或状态重组时在主线程重复排序与解析 BigDecimal。
            val chartLayout = remember(groups, mode, metric, sortMode, sortOrder, fxResult) {
                val currencies = HashSet<String>()
                var multiCurrency = false
                for (g in groups) {
                    for (amt in g.amounts) {
                        currencies.add(amt.currency)
                        if (currencies.size > 1) {
                            multiCurrency = true
                            break
                        }
                    }
                    if (multiCurrency) break
                }
                val canCompareRaw = !multiCurrency
                val keyed = ArrayList<Pair<StatisticsGroup, BigDecimal>>(groups.size)
                var maxAbs = BigDecimal.ZERO
                for (g in groups) {
                    val fx = fxAmountFor(g, mode, fxResult)
                    val amount = when {
                        fx != null -> chartMetricAmount(g, metric, fx)
                        canCompareRaw -> chartMetricAmount(g, metric)
                        else -> BigDecimal.ZERO
                    }
                    keyed.add(g to amount)
                    val absVal = amount.abs()
                    if (absVal > maxAbs) maxAbs = absVal
                }
                keyed.sortWith { left, right ->
                    val primary = when (sortMode) {
                        StatisticsChartSortMode.ABSOLUTE -> left.second.abs().compareTo(right.second.abs())
                        StatisticsChartSortMode.SIGNED -> left.second.compareTo(right.second)
                    }
                    val directed = if (sortOrder == StatisticsChartSortOrder.ASCENDING) primary else -primary
                    if (directed != 0) directed
                    else right.first.includedCount.compareTo(left.first.includedCount).takeIf { it != 0 }
                        ?: left.first.key.compareTo(right.first.key)
                }
                Triple(canCompareRaw, keyed.map { it.first }, maxAbs)
            }
            val canCompareRawCurrencies = chartLayout.first
            val orderedGroups = chartLayout.second
            // 不同币种的原始金额没有可比单位。没有折算结果时，混合币种柱子只展示
            // 金额标签和空轨道，避免把每个币种分别归一化后制造错误的相对长度。
            val maxValue = chartLayout.third
            val visibleGroups = if (showAllGroups) orderedGroups else orderedGroups.take(12)
            visibleGroups.forEach { group ->
                GroupBar(
                    group = group,
                    metric = metric,
                    maxValue = maxValue,
                    fxAmount = fxAmountFor(group, mode, fxResult),
                    allowRawBar = canCompareRawCurrencies && fxResult == null && !fxLoading && fxError == null,
                    label = if (mode == StatisticsGroupMode.CATEGORY) categoryLabelOf(group.key, customCategories) else group.label,
                    onClick = when (mode) {
                        StatisticsGroupMode.MERCHANT -> ({ onOpenMerchant(group.key) })
                        StatisticsGroupMode.CATEGORY -> ({ onOpenCategory(group.key) })
                        StatisticsGroupMode.CHANNEL -> null
                    },
                )
            }
            if (groups.size > 12) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (showAllGroups) "已显示全部 ${groups.size} 个分组。" else "只显示当前排序下前 12 个分组（共 ${groups.size} 个）。",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = { onShowAllGroups(!showAllGroups) },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                        modifier = Modifier.testTag("statistics-show-all-groups"),
                    ) {
                        Text(if (showAllGroups) "收起" else "查看全部 ${groups.size} 个")
                    }
                }
            }
        }
    }
}

private fun chartMetricAmount(group: StatisticsGroup, metric: StatisticsChartMetric, fxAmount: FxGroupAmount? = null): BigDecimal = when (metric) {
    StatisticsChartMetric.INCOME -> fxAmount?.let { BigDecimal(it.incomeDecimal) } ?: group.primaryIncome
    StatisticsChartMetric.EXPENSE -> fxAmount?.let { BigDecimal(it.expenseDecimal).negate() } ?: group.primaryExpense.negate()
    StatisticsChartMetric.NET_INCOME -> fxAmount?.let { BigDecimal(it.incomeDecimal).subtract(BigDecimal(it.expenseDecimal)) }
        ?: group.primaryIncome.subtract(group.primaryExpense)
}

private fun fxAmountFor(group: StatisticsGroup, mode: StatisticsGroupMode, result: FxConversionResult?): FxGroupAmount? = result?.let {
    when (mode) {
        StatisticsGroupMode.CATEGORY -> it.convertedCategoryAmounts[group.key]
        StatisticsGroupMode.MERCHANT -> it.convertedMerchantAmounts[group.key]
        StatisticsGroupMode.CHANNEL -> it.convertedChannelAmounts[group.key]
    }
}

@Composable
private fun GroupBar(
    group: StatisticsGroup,
    metric: StatisticsChartMetric,
    maxValue: BigDecimal,
    fxAmount: FxGroupAmount?,
    allowRawBar: Boolean,
    onClick: (() -> Unit)?,
    label: String = group.label,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        role = androidx.compose.ui.semantics.Role.Button,
                        onClickLabel = "查看${label}明细",
                        onClick = onClick,
                    )
                } else Modifier,
            )
            .padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                label,
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "涉及 ${group.includedCount} 笔" + if (onClick != null) "  ›" else "",
                style = MaterialTheme.typography.bodySmall,
                color = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
            )
        }
        if (fxAmount != null) {
            CurrencyGroupBar(fxAmount.currency, chartMetricAmount(fxAmount, metric), maxValue)
        } else if (allowRawBar) {
            // 只有单一币种时才可以直接用原币金额比较长度。
            group.amounts.forEach { amount ->
                CurrencyGroupBar(amount.currency, chartMetricAmount(amount, metric), maxValue)
            }
        } else {
            // 混合币种正在等待/缺少历史汇率：保留金额文字，但不绘制误导性的比例。
            group.amounts.forEach { amount ->
                CurrencyGroupBar(amount.currency, chartMetricAmount(amount, metric), BigDecimal.ZERO)
            }
        }
        if (fxAmount == null && group.amounts.isEmpty()) {
            Text("暂无金额", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun chartMetricAmount(amount: FxGroupAmount, metric: StatisticsChartMetric): BigDecimal = when (metric) {
    StatisticsChartMetric.INCOME -> BigDecimal(amount.incomeDecimal)
    StatisticsChartMetric.EXPENSE -> BigDecimal(amount.expenseDecimal).negate()
    StatisticsChartMetric.NET_INCOME -> BigDecimal(amount.incomeDecimal).subtract(BigDecimal(amount.expenseDecimal))
}

private fun chartMetricAmount(amount: StatisticsAmount, metric: StatisticsChartMetric): BigDecimal = when (metric) {
    StatisticsChartMetric.INCOME -> BigDecimal(amount.incomeDecimal)
    StatisticsChartMetric.EXPENSE -> BigDecimal(amount.expenseDecimal).negate()
    StatisticsChartMetric.NET_INCOME -> BigDecimal(amount.incomeDecimal).subtract(BigDecimal(amount.expenseDecimal))
}

@Composable
private fun CurrencyGroupBar(currency: String, amount: BigDecimal, maxValue: BigDecimal) {
    val fraction = StatisticsCalculator.barFraction(amount.abs(), maxValue)
    val amountLabel = "$currency ${signedCurrencyAmount(amount.toPlainString(), currency)}"
    Column(
        Modifier.fillMaxWidth().padding(vertical = 1.dp)
            .testTag("statistics-group-amount-$currency")
            .semantics { contentDescription = amountLabel },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            "$currency · ${signedCurrencyAmount(amount.toPlainString(), currency)}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(Modifier.fillMaxWidth().height(10.dp)) {
            Row(
                Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(4.dp)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.CenterEnd) {
                    if (amount.signum() < 0 && fraction > 0f) {
                        Box(
                            Modifier.fillMaxWidth(fraction.coerceIn(0.02f, 1f)).fillMaxHeight()
                                .background(Color(0xFFE05A5A), RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp)),
                        )
                    }
                }
                Box(Modifier.width(1.dp).fillMaxHeight().background(MaterialTheme.colorScheme.onSurfaceVariant))
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
                    if (amount.signum() >= 0 && fraction > 0f) {
                        Box(
                            Modifier.fillMaxWidth(fraction.coerceIn(0.02f, 1f)).fillMaxHeight()
                                .background(Color(0xFF63D6A1), RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp)),
                        )
                    }
                }
            }
        }
    }
}
