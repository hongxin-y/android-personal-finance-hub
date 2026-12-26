@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.relos.personalfinance

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.BudgetAnalysisSnapshot
import com.relos.personalfinance.data.BudgetConfig
import com.relos.personalfinance.data.BudgetHealth
import com.relos.personalfinance.data.BudgetProgress
import com.relos.personalfinance.data.CustomCategory
import com.relos.personalfinance.data.RecurringExpensesSnapshot
import com.relos.personalfinance.data.SpendingAlertKind
import com.relos.personalfinance.data.StatisticsChartMetric
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.TrendComparisonSnapshot
import com.relos.personalfinance.data.TrendPeriodPoint
import com.relos.personalfinance.data.categoryLabelOf
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.format.DateTimeFormatter

/** 统计页三大深度洞察的聚合快照（趋势复盘 + 固定订阅 + 预算预警）。 */
data class LedgerInsightsSnapshot(
    val trend: TrendComparisonSnapshot = TrendComparisonSnapshot(),
    val recurring: RecurringExpensesSnapshot = RecurringExpensesSnapshot(),
    val budget: BudgetAnalysisSnapshot = BudgetAnalysisSnapshot(),
    val loading: Boolean = true,
)

private enum class TrendWindow(val label: String) {
    MONTHS_6("近6月"),
    MONTHS_12("近12月"),
    YEARLY("按年"),
}

@Composable
internal fun TrendComparisonCard(
    trend: TrendComparisonSnapshot,
    loading: Boolean,
    customCategories: List<CustomCategory>,
    onOpenMonth: (String) -> Unit,
    onOpenCategory: (String) -> Unit,
    onOpenMerchant: (String) -> Unit,
) {
    var window by rememberSaveable { mutableStateOf(TrendWindow.MONTHS_6) }
    var metric by rememberSaveable { mutableStateOf(StatisticsChartMetric.EXPENSE) }

    Surface(
        Modifier.fillMaxWidth().testTag("statistics-trend-card"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("趋势与收支复盘", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (!trend.isEmpty) {
                    Text(
                        "${trend.currency} · 基准 ${trend.focusMonth}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (loading && trend.isEmpty) {
                Text("正在计算月度与年度趋势…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            if (trend.isEmpty) {
                Text("暂无可对比的历史趋势数据。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }

            LedgerSegments {
                TrendWindow.entries.forEach { item ->
                    LedgerSegment(
                        label = item.label,
                        selected = window == item,
                        onClick = { window = item },
                        modifier = Modifier.testTag("trend-window-${item.name}"),
                    )
                }
            }
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatisticsChartMetric.entries.forEach { item ->
                    ProtoChip(
                        selected = metric == item,
                        onClick = { metric = item },
                        label = { Text(item.label, style = MaterialTheme.typography.labelMedium) },
                        modifier = Modifier.testTag("trend-metric-${item.name}"),
                    )
                }
            }

            val points: List<TrendPeriodPoint> = when (window) {
                TrendWindow.MONTHS_6 -> trend.recent6Months
                TrendWindow.MONTHS_12 -> trend.recent12Months
                TrendWindow.YEARLY -> trend.yearly.takeLast(8)
            }
            TrendBarChart(
                points = points,
                metric = metric,
                clickableMonth = window != TrendWindow.YEARLY,
                onSelectPeriod = { period -> if (window != TrendWindow.YEARLY) onOpenMonth(period) },
            )

            // 环比 / 同比复盘摘要
            val mom = trend.mom
            val yoy = trend.yoy
            if (mom != null || yoy != null) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "收支复盘（${trend.focusMonth}）",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    mom?.let { delta ->
                        PeriodDeltaRow(
                            title = "环比 ${delta.baselinePeriod}",
                            currency = trend.currency,
                            expenseDelta = delta.expenseDelta,
                            expensePct = delta.expenseDeltaPercent,
                            incomeDelta = delta.incomeDelta,
                            incomePct = delta.incomeDeltaPercent,
                        )
                    }
                    yoy?.let { delta ->
                        PeriodDeltaRow(
                            title = "同比 ${delta.baselinePeriod}",
                            currency = trend.currency,
                            expenseDelta = delta.expenseDelta,
                            expensePct = delta.expenseDeltaPercent,
                            incomeDelta = delta.incomeDelta,
                            incomePct = delta.incomeDeltaPercent,
                        )
                    }
                }
            }

            if (trend.topIncreaseCategories.isNotEmpty() || trend.topDecreaseCategories.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (trend.topIncreaseCategories.isNotEmpty()) {
                        Text(
                            "环比支出增加最多",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        trend.topIncreaseCategories.forEach { driver ->
                            val catLabel = categoryLabelOf(driver.key, customCategories)
                            val pctText = driver.deltaPercent?.let { "（+${it}%）" } ?: ""
                            val merchantHint = driver.topMerchants.takeIf { it.isNotEmpty() }?.joinToString("、") {
                                "${it.merchant}(+${formatShortMoney(it.delta)})"
                            }
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onOpenCategory(driver.key) }
                                    .padding(vertical = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(catLabel, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        "+${TransactionPresentation.currencyAmount(TransactionSummaryCalculator.formatDecimal(driver.delta), trend.currency)}$pctText",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                                if (!merchantHint.isNullOrBlank()) {
                                    Text(
                                        "主要拉动：$merchantHint",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.clickable {
                                            driver.topMerchants.firstOrNull()?.merchant?.let(onOpenMerchant)
                                        },
                                    )
                                }
                            }
                        }
                    }
                    if (trend.topDecreaseCategories.isNotEmpty()) {
                        Text(
                            "环比支出减少最多",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        trend.topDecreaseCategories.take(2).forEach { driver ->
                            val catLabel = categoryLabelOf(driver.key, customCategories)
                            val pctText = driver.deltaPercent?.let { "（${it}%）" } ?: ""
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onOpenCategory(driver.key) }
                                    .padding(vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(catLabel, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "−${TransactionPresentation.currencyAmount(TransactionSummaryCalculator.formatDecimal(driver.delta.abs()), trend.currency)}$pctText",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrendBarChart(
    points: List<TrendPeriodPoint>,
    metric: StatisticsChartMetric,
    clickableMonth: Boolean,
    onSelectPeriod: (String) -> Unit,
) {
    if (points.isEmpty()) return
    val values = remember(points, metric) {
        points.map { point ->
            when (metric) {
                StatisticsChartMetric.EXPENSE -> point.expense
                StatisticsChartMetric.INCOME -> point.income
                StatisticsChartMetric.NET_INCOME -> point.netIncome
            }
        }
    }
    val maxAbs = remember(values) {
        values.maxOfOrNull { it.abs() }?.takeIf { it.signum() > 0 } ?: BigDecimal.ONE
    }
    val expenseColor = Color(0xFFE05A5A)
    val incomeColor = Color(0xFF4CB983)
    val barHeight = 112.dp
    val compactLabels = points.size > 7

    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(if (compactLabels) 3.dp else 6.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        points.forEachIndexed { index, point ->
            val value = values[index]
            val fraction = value.abs().divide(maxAbs, 4, RoundingMode.HALF_UP).toFloat().coerceIn(0f, 1f)
            val isLast = index == points.lastIndex
            val barColor = when (metric) {
                StatisticsChartMetric.EXPENSE -> if (isLast) expenseColor else expenseColor.copy(alpha = 0.65f)
                StatisticsChartMetric.INCOME -> if (isLast) incomeColor else incomeColor.copy(alpha = 0.65f)
                StatisticsChartMetric.NET_INCOME -> {
                    val base = if (value.signum() >= 0) incomeColor else expenseColor
                    if (isLast) base else base.copy(alpha = 0.65f)
                }
            }
            Column(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(6.dp))
                    .then(if (clickableMonth && point.count > 0) Modifier.clickable { onSelectPeriod(point.periodKey) } else Modifier)
                    .padding(vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!compactLabels || isLast || value.abs() == maxAbs) {
                    Text(
                        if (value.signum() == 0) "0" else formatShortMoney(value),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                    )
                } else {
                    Text(" ", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
                Box(
                    Modifier.fillMaxWidth().height(barHeight),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    val fillFraction = if (value.signum() == 0) 0.03f else fraction.coerceAtLeast(0.06f)
                    Box(
                        Modifier
                            .fillMaxWidth(if (compactLabels) 0.78f else 0.66f)
                            .fillMaxHeight(fillFraction)
                            .background(
                                if (value.signum() == 0) MaterialTheme.colorScheme.surfaceVariant else barColor,
                                RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp),
                            ),
                    )
                }
                Text(
                    point.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isLast) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    softWrap = false,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun PeriodDeltaRow(
    title: String,
    currency: String,
    expenseDelta: BigDecimal,
    expensePct: Int?,
    incomeDelta: BigDecimal,
    incomePct: Int?,
) {
    val expSign = if (expenseDelta.signum() >= 0) "+" else "−"
    val expPctStr = expensePct?.let { "（${if (it >= 0) "+" else ""}$it%）" } ?: ""
    val incSign = if (incomeDelta.signum() >= 0) "+" else "−"
    val incPctStr = incomePct?.let { "（${if (it >= 0) "+" else ""}$it%）" } ?: ""
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "支出 $expSign${TransactionPresentation.currencyAmount(TransactionSummaryCalculator.formatDecimal(expenseDelta.abs()), currency)}$expPctStr",
                style = MaterialTheme.typography.bodySmall,
                color = if (expenseDelta.signum() > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            Text(
                "收入 $incSign${TransactionPresentation.currencyAmount(TransactionSummaryCalculator.formatDecimal(incomeDelta.abs()), currency)}$incPctStr",
                style = MaterialTheme.typography.bodySmall,
                color = if (incomeDelta.signum() >= 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun BudgetAndAlertsCard(
    analysis: BudgetAnalysisSnapshot,
    config: BudgetConfig,
    customCategories: List<CustomCategory>,
    onOpenConfig: () -> Unit,
    onOpenMerchant: (String) -> Unit,
    onOpenCategory: (String) -> Unit,
) {
    Surface(
        Modifier.fillMaxWidth().testTag("statistics-budget-card"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("月度预算与异常提醒", style = MaterialTheme.typography.titleMedium)
                    if (analysis.month.isNotBlank()) {
                        Text(
                            "${analysis.month} · 第 ${analysis.dayOfMonth}/${analysis.daysInMonth} 天 · 预计月底支出 ${
                                TransactionPresentation.currencyAmount(
                                    TransactionSummaryCalculator.formatDecimal(analysis.projectedMonthEndSpent),
                                    analysis.currency,
                                )
                            }",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                TextButton(
                    onClick = onOpenConfig,
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    modifier = Modifier.testTag("budget-config-open"),
                ) { Text(if (config.hasAnyBudget) "调整预算" else "设置预算") }
            }

            if (analysis.overall == null && analysis.categories.isEmpty()) {
                Text(
                    "尚未设置月度总预算或分类预算；设置后可按当月进度自动推算月底是否超支。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                analysis.overall?.let { overall ->
                    BudgetProgressRow(
                        progress = overall,
                        displayLabel = "本月总支出预算",
                        onClick = null,
                    )
                }
                if (analysis.categories.isNotEmpty()) {
                    if (analysis.overall != null) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    analysis.categories.forEach { catProgress ->
                        BudgetProgressRow(
                            progress = catProgress,
                            displayLabel = categoryLabelOf(catProgress.key, customCategories),
                            onClick = { onOpenCategory(catProgress.key) },
                        )
                    }
                }
            }

            if (analysis.alerts.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text(
                    "本月异常与大额提醒（${analysis.alerts.size}）",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                analysis.alerts.forEach { alert ->
                    val title = if (alert.kind == SpendingAlertKind.CATEGORY_SURGE && alert.categoryId != null) {
                        "分类突增 · ${categoryLabelOf(alert.categoryId, customCategories)}"
                    } else {
                        alert.title
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f))
                            .clickable {
                                when {
                                    alert.merchant != null -> onOpenMerchant(alert.merchant)
                                    alert.categoryId != null -> onOpenCategory(alert.categoryId)
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(alert.detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            TransactionPresentation.currencyAmount(
                                TransactionSummaryCalculator.formatDecimal(alert.amount),
                                alert.currency,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BudgetProgressRow(
    progress: BudgetProgress,
    displayLabel: String,
    onClick: (() -> Unit)?,
) {
    val barColor = when (progress.health) {
        BudgetHealth.ON_TRACK -> MaterialTheme.colorScheme.primary
        BudgetHealth.FAST_PACE -> Color(0xFFD98A2B)
        BudgetHealth.PROJECTED_OVER -> Color(0xFFE0703C)
        BudgetHealth.EXCEEDED -> MaterialTheme.colorScheme.error
    }
    val pct = (progress.ratio * 100f).toInt()
    Column(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(displayLabel, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                "${progress.health.label} · $pct%",
                style = MaterialTheme.typography.labelSmall,
                color = barColor,
                fontWeight = FontWeight.Medium,
            )
        }
        LinearProgressIndicator(
            progress = { progress.ratio.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(4.dp)),
            color = barColor,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val spentText = TransactionPresentation.currencyAmount(TransactionSummaryCalculator.formatDecimal(progress.spent), progress.currency)
            val limitText = TransactionPresentation.currencyAmount(TransactionSummaryCalculator.formatDecimal(progress.limit), progress.currency)
            Text("已用 $spentText / 预算 $limitText", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val rem = progress.remaining
            Text(
                if (rem.signum() >= 0) {
                    "剩 ${TransactionPresentation.currencyAmount(TransactionSummaryCalculator.formatDecimal(rem), progress.currency)}"
                } else {
                    "超 ${TransactionPresentation.currencyAmount(TransactionSummaryCalculator.formatDecimal(rem.abs()), progress.currency)}"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (rem.signum() < 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun RecurringExpensesCard(
    snapshot: RecurringExpensesSnapshot,
    loading: Boolean,
    customCategories: List<CustomCategory>,
    onOpenMerchant: (String) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val dateFormatter = remember { DateTimeFormatter.ofPattern("MM-dd") }

    Surface(
        Modifier.fillMaxWidth().testTag("statistics-recurring-card"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("固定支出与订阅追踪", style = MaterialTheme.typography.titleMedium)
                    if (!snapshot.isEmpty) {
                        val totalText = snapshot.monthlyTotals.joinToString(" · ") {
                            "折合每月 ${TransactionPresentation.currencyAmount(TransactionSummaryCalculator.formatDecimal(it.monthlyTotal), it.currency)}"
                        }
                        Text(
                            "识别到 ${snapshot.items.size} 项 · $totalText",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (loading && snapshot.isEmpty) {
                Text("正在分析周期性固定扣款…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            if (snapshot.isEmpty) {
                Text(
                    "暂未识别到按月/按年稳定重复扣款（至少连续 2 期且金额稳定才会计入）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }
            if (snapshot.priceAlertCount > 0 || snapshot.duplicateAlertCount > 0) {
                val badges = buildList {
                    if (snapshot.priceAlertCount > 0) add("${snapshot.priceAlertCount} 项近期涨价")
                    if (snapshot.duplicateAlertCount > 0) add("${snapshot.duplicateAlertCount} 项疑似重复扣费")
                }
                Text(
                    "提醒：${badges.joinToString(" · ")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.Medium,
                )
            }

            val visible = if (expanded) snapshot.items else snapshot.items.take(5)
            visible.forEachIndexed { idx, item ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onOpenMerchant(item.merchant) }
                        .padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            item.merchant,
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${TransactionPresentation.currencyAmount(TransactionSummaryCalculator.formatDecimal(item.latestAmount), item.currency)} / ${if (item.cadence.name == "MONTHLY") "月" else "年"}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "${categoryLabelOf(item.categoryId, customCategories)} · ${item.cadence.label}（已扣 ${item.occurrenceCount} 次） · 下次预计 ${item.nextEstimatedDate.format(dateFormatter)}",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    item.priceChangeDelta?.let { delta ->
                        val sign = if (delta.signum() > 0) "涨价 +" else "降价 −"
                        val pct = item.priceChangePercent?.let { "（${if (it > 0) "+" else ""}$it%）" } ?: ""
                        Text(
                            "最新一期较历史均值$sign${TransactionPresentation.currencyAmount(TransactionSummaryCalculator.formatDecimal(delta.abs()), item.currency)}$pct",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (delta.signum() > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        )
                    }
                    item.duplicateChargeDate?.let { dupDate ->
                        Text(
                            "警告：${dupDate} 附近 3 天内出现同额重复扣款，建议点此核对",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
                if (idx < visible.lastIndex) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
            if (snapshot.items.size > 5) {
                TextButton(
                    onClick = { expanded = !expanded },
                    contentPadding = PaddingValues(horizontal = 6.dp),
                ) {
                    Text(if (expanded) "收起" else "查看全部 ${snapshot.items.size} 项固定支出")
                }
            }
        }
    }
}

@Composable
internal fun BudgetConfigDialog(
    current: BudgetConfig,
    customCategories: List<CustomCategory>,
    onDismiss: () -> Unit,
    onSave: (BudgetConfig) -> Unit,
) {
    var totalText by remember(current) { mutableStateOf(current.monthlyTotalLimit?.toPlainString().orEmpty()) }
    var largeText by remember(current) { mutableStateOf(current.largeExpenseThreshold?.toPlainString().orEmpty()) }
    val catInputs = remember(current) {
        mutableStateMapOf<String, String>().apply {
            current.categoryLimits.forEach { (k, v) -> put(k, v.toPlainString()) }
        }
    }
    val configurableCategories = remember(customCategories) {
        val core = listOf(
            TransactionCategory.FOOD,
            TransactionCategory.GROCERIES,
            TransactionCategory.SHOPPING,
            TransactionCategory.TRANSPORT,
            TransactionCategory.HOUSING,
            TransactionCategory.ENTERTAINMENT,
            TransactionCategory.HEALTH,
            TransactionCategory.UTILITIES,
            TransactionCategory.EDUCATION,
        ).map { it.name to it.label }
        core + customCategories.map { it.id to it.label }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设置月度预算与提醒") },
        text = {
            Column(
                Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "留空表示不限制。预算仅保存在本机并随加密备份同步，不改动任何账单记录。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = totalText,
                    onValueChange = { totalText = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("月度总支出预算（${current.currency}）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth().testTag("budget-total-input"),
                )
                OutlinedTextField(
                    value = largeText,
                    onValueChange = { largeText = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("单笔大额消费提醒阈值（留空自动推算）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth().testTag("budget-large-input"),
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("重点分类月度预算（可选）", style = MaterialTheme.typography.titleSmall)
                configurableCategories.forEach { (catId, label) ->
                    OutlinedTextField(
                        value = catInputs[catId].orEmpty(),
                        onValueChange = { catInputs[catId] = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = { Text("$label 月预算") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val limits = LinkedHashMap<String, BigDecimal>()
                    catInputs.forEach { (catId, raw) ->
                        raw.trim().toBigDecimalOrNull()?.takeIf { it.signum() > 0 }?.let { limits[catId] = it }
                    }
                    onSave(
                        BudgetConfig(
                            currency = current.currency,
                            monthlyTotalLimit = totalText.trim().toBigDecimalOrNull()?.takeIf { it.signum() > 0 },
                            categoryLimits = limits,
                            largeExpenseThreshold = largeText.trim().toBigDecimalOrNull()?.takeIf { it.signum() > 0 },
                        ),
                    )
                    onDismiss()
                },
                modifier = Modifier.testTag("budget-save-button"),
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

private fun formatShortMoney(value: BigDecimal): String {
    val abs = value.abs()
    val sign = if (value.signum() < 0) "-" else ""
    return when {
        abs >= BigDecimal("10000") -> "${sign}${abs.divide(BigDecimal("10000"), 1, RoundingMode.HALF_UP)}万"
        abs >= BigDecimal("1000") -> "${sign}${abs.setScale(0, RoundingMode.HALF_UP)}"
        else -> "${sign}${abs.setScale(0, RoundingMode.HALF_UP)}"
    }
}
