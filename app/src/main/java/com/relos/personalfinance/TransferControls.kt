package com.relos.personalfinance

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relos.personalfinance.data.CategoryBulkPreview
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.LedgerViewOptions
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.SelfTransferRules
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.data.SummaryMode

/**
 * 收支汇总卡（审计 §1 / §9.2 第 4 段）。
 *
 * 设计约束：
 * - 卡片**只展示**口径，不再放「排除本人互转 / 按净额折叠退款」勾选 —— 这两个开关是列表级的
 *   显示规则，统一在账单页那一行（[TransactionsScreen] 的「交易显示规则」）里三选一（P0-01 / P0-02）。
 * - 同币种的收支可显示净额，多币种原币金额分别展示。
 * - 收起/展开由卡片下方那条分界线主导；卡片上只保留一个可点击的「收起/展开」按钮（P1：不并列多套手势）。
 * - 显示金额严格等于计算器的 `incomeDecimal / expenseDecimal`，UI 永不加回本金（P0-04）。
 */
@Composable
internal fun FlowSummaryCard(summary: TransactionSummary?, loading: Boolean,
    mode: SummaryMode = SummaryMode.PERSONAL, onModeChange: (SummaryMode) -> Unit = {}, scopeLabel: String = "当前筛选范围",
    fxPanel: FxPanelState? = null, onFxOpen: () -> Unit = {}, onFxClear: () -> Unit = {},
    compact: Boolean = false, onCompactChange: (Boolean) -> Unit = {},
    viewOptions: LedgerViewOptions = LedgerViewOptions.DEFAULT) {
    var showScope by remember { mutableStateOf(false) }
    var modeMenu by remember { mutableStateOf(false) }
    val currency = summary?.currencies?.firstOrNull { it.currency == "CNY" }
        ?: summary?.currencies?.firstOrNull()
    val converted = fxPanel?.result?.takeIf { !fxPanel.loading }
    val noFxCoverage = converted != null && converted.convertedCount == 0 && converted.missingCount > 0
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = LedgerGutter)
            .testTag(if (compact) "summary-card-compact" else "summary-card-expanded"),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(Modifier.fillMaxWidth().padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box {
                    Row(
                        Modifier
                            .clip(MaterialTheme.shapes.small)
                            .clickable(role = Role.Button, onClickLabel = "切换统计口径") { modeMenu = true }
                            .padding(vertical = 4.dp, horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            if (mode == SummaryMode.PERSONAL) "消费收支" else "资金流水",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        LedgerIcon(LedgerGlyph.Down, MaterialTheme.colorScheme.primary, Modifier.size(16.dp))
                    }
                    DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                        DropdownMenuItem(text = { Text("消费收支：剔除本金划转") }, onClick = { onModeChange(SummaryMode.PERSONAL); modeMenu = false })
                        DropdownMenuItem(text = { Text("资金流水：查看原始进出") }, onClick = { onModeChange(SummaryMode.CASH_FLOW); modeMenu = false })
                    }
                }
                if (!compact && summary != null && summary.currencies.size > 1 && converted == null) {
                    Text(
                        "${summary.currencies.size} 种币种",
                        Modifier.padding(start = 6.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.weight(1f))
                Text(
                    if (compact) "展开" else "收起",
                    Modifier
                        .clip(MaterialTheme.shapes.small)
                        .testTag("summary-collapse-toggle")
                        .semantics { contentDescription = if (compact) "展开统计与筛选" else "收起统计与筛选" }
                        .clickable(role = Role.Button, onClickLabel = if (compact) "展开统计与筛选" else "收起统计与筛选") {
                            onCompactChange(!compact)
                        }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (loading || summary == null) {
                Text("正在计算当前筛选范围…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                if (currency == null) {
                    Text("当前范围暂无可统计收支", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    if ((converted == null || noFxCoverage) && summary.currencies.size > 1) {
                        MultiCurrencySummaryRows(summary.currencies, mode)
                    } else {
                        // 本金划转始终是独立桶；消费收支卡只显示计算器的 income/expense，
                        // 不能因为取消“排除本人互转”而由 UI 擅自把 capital 加回消费金额。
                        val effectiveConverted = converted?.takeUnless { noFxCoverage }
                        val income = effectiveConverted?.incomeDecimal ?: currency.incomeDecimal
                        val expense = effectiveConverted?.expenseDecimal ?: currency.expenseDecimal
                        val currencyCode = effectiveConverted?.targetCurrency ?: currency.currency
                        val partial = effectiveConverted?.missingCount?.let { it > 0 } == true
                        val net = if (!compact && !partial) {
                            income.toBigDecimalOrNull()?.let { totalIncome ->
                                expense.toBigDecimalOrNull()?.let { totalExpense -> totalIncome - totalExpense }
                            }
                        } else null
                        val netLabel = net?.let { value ->
                            val sign = when (value.signum()) {
                                1 -> "+"
                                -1 -> "−"
                                else -> ""
                            }
                            sign + TransactionPresentation.currencyAmount(value.toPlainString(), currencyCode)
                        }
                        FlowSummaryValues(
                            netLabel = netLabel,
                            incomeLabel = (if (mode == SummaryMode.PERSONAL) "收入" else "流入") +
                                if (compact && partial) "（部分）" else "",
                            expenseLabel = (if (mode == SummaryMode.PERSONAL) "净支出" else "流出") +
                                if (compact && partial) "（部分）" else "",
                            income = TransactionPresentation.currencyAmount(income, currencyCode),
                            expense = TransactionPresentation.currencyAmount(expense, currencyCode),
                        )
                    }
                    if (compact && converted != null && converted.missingCount > 0) {
                        Text(
                            if (noFxCoverage) {
                                "折算未完成（${converted.missingCount} 笔未折算），仍按原币显示"
                            } else {
                                "折算为 ${converted.targetCurrency} · 已折算 ${converted.convertedCount} 笔 · ${converted.missingCount} 笔未折算"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else if (compact && fxPanel?.error != null) {
                        Text("折算未完成，仍按原币显示", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        if (!compact && summary != null) {
            fxPanel?.error?.let { Text("折算未完成，仍按原币显示", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
            if (fxPanel != null) {
                LedgerPair(minimumStart = 136.dp, centered = true, start = {
                    if (converted != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                if (noFxCoverage) "折算为 ${converted.targetCurrency} 未完成 · 仍按原币显示"
                                else "折算为 ${converted.targetCurrency} · 交易日参考价",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (noFxCoverage) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (converted.missingCount > 0) Text(
                                "已折算 ${converted.convertedCount} 笔 · ${converted.missingCount} 笔未折算",
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error,
                            )
                        }
                    } else Text("币种折算", style = MaterialTheme.typography.labelSmall)
                }, end = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (fxPanel.loading) "获取汇率…" else if (converted != null) "查看折算" else "统一币种",
                            Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable(role = Role.Button, onClick = onFxOpen)
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            "取消折算",
                            Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable(role = Role.Button, onClick = onFxClear)
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                })
            }
            LedgerPair(minimumStart = 92.dp, centered = true, start = {
                Text("参与 ${TransactionPresentation.formatCount(summary.includedCount)} 笔", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }, end = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (fxPanel == null && summary.currencies.isNotEmpty()) {
                        Text(
                            "统一币种",
                            Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable(role = Role.Button, onClick = onFxOpen)
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Text(
                        "统计说明",
                        Modifier
                            .clip(MaterialTheme.shapes.small)
                            .testTag("summary-scope-link")
                            .clickable(role = Role.Button, onClick = { showScope = true })
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            })
        }
        }
    }
    if (showScope) AlertDialog(
        onDismissRequest = { showScope = false }, title = { Text("统计说明") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("$scopeLabel。各币种分别统计，列表金额和参与笔数使用同一显示规则。")
                Text("互转：${viewOptions.selfTransfer.label} · 退款：${viewOptions.refund.label}", modifier = Modifier.testTag("summary-visibility-rule"))
                Text("消费收支会单列本金划转；切换到“资金流水”可查看原始进出。")
                Text("退款按净额折叠时并入原消费；切换为原始退款行后，退款和原消费分别显示。")
                if (mode == SummaryMode.PERSONAL) currency?.let { c ->
                    Text("${c.currency} 本金/资金划转流入：${TransactionPresentation.currencyAmount(c.capitalInDecimal, c.currency)}\n本金/资金划转流出：${TransactionPresentation.currencyAmount(c.capitalOutDecimal, c.currency)}\n方向未注明的资金划转：${TransactionPresentation.currencyAmount(c.capitalUnknownDecimal, c.currency)}\n未匹配退款：${TransactionPresentation.currencyAmount(c.pendingRefundDecimal, c.currency)}", color = MaterialTheme.colorScheme.primary)
                }
                if (summary != null) {
                    Text("未计入：本人互转 ${summary.excludedSelfTransferCount} 笔 · 已抵扣退款 ${summary.excludedReconciledCount} 笔 · 已归并来源 ${summary.deduplicatedSourceCount} 笔 · 待核对或未完成 ${summary.excludedUncertainCount} 笔 · 单列资金划转 ${summary.excludedCapitalTransferCount} 笔 · 待匹配退款 ${summary.pendingRefundCount} 笔。")
                }
                Text("统一折算只改变当前显示，不改原币账单；未确认的跨来源记录可能重复，可到交易整理确认。")
            }
        },
        confirmButton = { TextButton(onClick = { showScope = false }) { Text("知道了") } },
    )
}

@Composable
internal fun FlowSummaryValues(
    netLabel: String?,
    incomeLabel: String,
    expenseLabel: String,
    income: String,
    expense: String,
) {
    val scheme = MaterialTheme.colorScheme
    val netStyle = MaterialTheme.typography.displaySmall
    val labelStyle = MaterialTheme.typography.labelMedium
    val valueStyle = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum")
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val netWidth = netLabel?.let { measurer.measure(AnnotatedString(it), style = netStyle, softWrap = false).size.width }
        val incomeWidth = maxOf(
            measurer.measure(AnnotatedString(incomeLabel), style = labelStyle, softWrap = false).size.width,
            measurer.measure(AnnotatedString(income), style = valueStyle, softWrap = false).size.width,
        )
        val expenseWidth = maxOf(
            measurer.measure(AnnotatedString(expenseLabel), style = labelStyle, softWrap = false).size.width,
            measurer.measure(AnnotatedString(expense), style = valueStyle, softWrap = false).size.width,
        )
        val detailWidth = maxOf(incomeWidth, expenseWidth)
        val fitsPair = with(density) { incomeWidth.toDp() + expenseWidth.toDp() + 14.dp <= maxWidth }
        val fitsSideBySide = netWidth != null && with(density) {
            netWidth.toDp() + detailWidth.toDp() + 24.dp <= maxWidth
        }
        val netValue: @Composable (Modifier) -> Unit = { modifier ->
            if (netLabel != null) {
                Column(modifier) {
                    Text("净额", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                    Text(netLabel, style = netStyle, modifier = Modifier.testTag("summary-net-amount"))
                }
            }
        }
        if (fitsSideBySide) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                netValue(Modifier.weight(1f))
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FlowSummaryMetric(incomeLabel, income, emphasize = true, alignEnd = true)
                    FlowSummaryMetric(expenseLabel, expense, alignEnd = true)
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                netValue(Modifier.fillMaxWidth())
                if (fitsPair) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        FlowSummaryMetric(incomeLabel, income, Modifier.weight(1f), emphasize = true)
                        FlowSummaryMetric(expenseLabel, expense, Modifier.weight(1f), alignEnd = true)
                    }
                } else {
                    // Keep the cents on the same line, even at large system font sizes.
                    FlowAmountLine(incomeLabel, income, scheme.primary)
                    FlowAmountLine(expenseLabel, expense, scheme.onSurface)
                }
            }
        }
    }
}

@Composable
private fun FlowAmountLine(label: String, amount: String, color: androidx.compose.ui.graphics.Color) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(amount, style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"), color = color)
    }
}

@Composable
private fun FlowSummaryMetric(label: String, amount: String, modifier: Modifier = Modifier, emphasize: Boolean = false, alignEnd: Boolean = false) {
    Column(modifier, horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            amount,
            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
            color = if (emphasize) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun MultiCurrencySummaryRows(
    currencies: List<com.relos.personalfinance.data.CurrencySummary>,
    mode: SummaryMode,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        currencies.forEach { item ->
            // 各币种消费收支同样不把 capitalIn/capitalOut 加回展示金额。
            val displayIncome = item.incomeDecimal
            val displayExpense = item.expenseDecimal
            Row(
                Modifier.fillMaxWidth().testTag("summary-currency-${item.currency}"),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(item.currency, Modifier.width(48.dp), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                Box(Modifier.weight(1f)) {
                    FlowSummaryValues(
                        netLabel = null,
                        incomeLabel = if (mode == SummaryMode.PERSONAL) "收入" else "流入",
                        expenseLabel = if (mode == SummaryMode.PERSONAL) "净支出" else "流出",
                        income = TransactionPresentation.currencyAmount(displayIncome, item.currency),
                        expense = TransactionPresentation.currencyAmount(displayExpense, item.currency),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SelfTransferSheet(
    event: EventWithProvenance,
    onDismiss: () -> Unit,
    onSelectForMerchant: ((SelfTransferDecision?) -> Unit)? = null,
    /** 审计 D-07：批量范围的影响笔数预览（为空时只说明范围）。 */
    onBulkPreview: (suspend (String) -> CategoryBulkPreview)? = null,
    onSelect: (SelfTransferDecision?) -> Unit,
) {
    val suggestion = SelfTransferRules.suggestion(event)
    val selfStatus = com.relos.personalfinance.data.SelfTransferProjection.of(event)
    val automaticSelf = selfStatus.isAutomaticOnly && selfStatus.isSelf
    var transferScope by rememberSaveable(event.eventId) { mutableStateOf("CURRENT") }
    var pendingDecision by remember { mutableStateOf<SelfTransferDecision?>(null) }
    var bulkConfirmOpen by remember { mutableStateOf(false) }
    var bulkPreview by remember(event.eventId) { mutableStateOf<CategoryBulkPreview?>(null) }
    var bulkPreviewLoading by remember(event.eventId) { mutableStateOf(false) }
    LaunchedEffect(bulkConfirmOpen, transferScope, event.eventId) {
        if (!bulkConfirmOpen) return@LaunchedEffect
        val loader = onBulkPreview
        if (loader == null) {
            bulkPreview = null
            return@LaunchedEffect
        }
        bulkPreviewLoading = true
        bulkPreview = runCatching { loader(event.merchant.trim()) }.getOrNull()
        bulkPreviewLoading = false
    }
    fun choose(decision: SelfTransferDecision?) {
        if (transferScope == "MERCHANT" && event.merchant.trim().isNotEmpty() && onSelectForMerchant != null) {
            pendingDecision = decision
            bulkConfirmOpen = true
        } else {
            onSelect(decision)
        }
    }
    // 审计 §9.3：与分类 / 拆分弹窗共用同一个编辑协议（标题 + 交易摘要 + 固定底部操作区）。
    TransactionEditSheetScaffold(
        title = "自己账户间转账",
        event = event,
        scope = ProtoSheetScope(onDismiss = onDismiss),
        // 底部固定区就是这个弹窗的主操作 —— 否决/确认不随内容滚动，
        // 窄屏（含 320dp 宽的 Robolectric）也永远点得到（审计 R-08）。
        footer = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TransferDecisionButton(
                    title = "确认为本人账户互转",
                    selected = event.selfTransferDecision == "SELF" || automaticSelf,
                    onClick = { choose(SelfTransferDecision.SELF) },
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PButtonSecondary(
                        onClick = { choose(SelfTransferDecision.NOT_SELF) },
                        modifier = Modifier.weight(1f),
                    ) { Text(if (event.selfTransferDecision == "NOT_SELF") "已确认非本人 ✓" else "不是本人互转") }
                    PButtonQuiet(onClick = { choose(null) }, modifier = Modifier.weight(1f)) { Text("恢复自动识别") }
                }
            }
        },
    ) {
        if (automaticSelf) {
            Text("已按账单规则自动识别为本人互转；当前仅是读取时投影，尚未写入手动标记。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        } else if (suggestion != null) {
            Text("待确认提示：$suggestion", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        Text("用于自己不同账户之间的资金移动，例如银行卡与微信零钱之间转钱。用途分类仍单独保留。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        EditScopeSelector(
            scope = transferScope,
            onScope = { transferScope = it },
            merchant = event.merchant.trim().takeIf { it.isNotEmpty() },
            category = null,
            enabledMerchant = onSelectForMerchant != null,
            enabledCategory = false,
        )
        // 审计 D-07：批量标记必须看清影响范围，确认前给出笔数与后果。
        if (transferScope == "MERCHANT") {
            Text(
                "确认后会作用于该商户的全部交易，可能跨月份和平台。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text("未确认的疑似互转不会自动排除。若转出和转入各有一条记录，请分别标记。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (bulkConfirmOpen) {
        AlertDialog(
            onDismissRequest = { bulkConfirmOpen = false },
            title = { Text("确认批量标记") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("将把商户「${event.merchant.trim()}」的全部交易标记为${when (pendingDecision) {
                        SelfTransferDecision.SELF -> "本人互转"
                        SelfTransferDecision.NOT_SELF -> "非本人互转"
                        null -> "恢复自动提示"
                    }}，这会影响统计口径。")
                    val preview = bulkPreview
                    when {
                        bulkPreviewLoading -> Text("正在统计影响面…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        preview != null && preview.affectedCount > 0 -> {
                            Text(
                                "影响 ${preview.affectedCount} 笔交易，可能跨月份和平台。",
                                Modifier.testTag("transfer-bulk-preview-count"),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            if (preview.manualCount > 0) {
                                Text(
                                    "其中 ${preview.manualCount} 笔已有人工标记，会被这次选择覆盖。",
                                    Modifier.testTag("transfer-bulk-preview-manual"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                        else -> Text("可能跨月份和平台。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (pendingDecision == SelfTransferDecision.SELF) {
                        Text(
                            "已参与退款或跨来源关联的记录会被拒绝改动，需要先取消关联。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    bulkConfirmOpen = false
                    onSelectForMerchant?.invoke(pendingDecision)
                }) { Text("确认") }
            },
            dismissButton = { TextButton(onClick = { bulkConfirmOpen = false }) { Text("返回") } },
        )
    }
}

/** 固定底部操作区里的主决定按钮：整行可点、带单选标记，窄屏也始终可见。 */
@Composable
private fun TransferDecisionButton(title: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = 4.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = null)
            Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        }
    }
}
