package com.relos.personalfinance

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.SelfTransferRules
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.data.SummaryMode
import java.math.BigDecimal

@Composable
internal fun FlowSummaryCard(summary: TransactionSummary?, loading: Boolean, excludeSelfTransfers: Boolean, onExcludeChange: (Boolean) -> Unit,
    mode: SummaryMode = SummaryMode.PERSONAL, onModeChange: (SummaryMode) -> Unit = {}, scopeLabel: String = "当前筛选范围",
    fxPanel: FxPanelState? = null, onFxOpen: () -> Unit = {}, onFxClear: () -> Unit = {},
    compact: Boolean = false, onCompactChange: (Boolean) -> Unit = {},
    excludeReconciledRefunds: Boolean = false, onExcludeReconciledRefundsChange: (Boolean) -> Unit = {}) {
    var showScope by remember { mutableStateOf(false) }
    var modeMenu by remember { mutableStateOf(false) }
    val currency = summary?.currencies?.firstOrNull { it.currency == "CNY" }
        ?: summary?.currencies?.firstOrNull()
    val converted = fxPanel?.result?.takeIf { !fxPanel.loading }
    val noFxCoverage = converted != null && converted.convertedCount == 0 && converted.missingCount > 0
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)
            .testTag(if (compact) "summary-card-compact" else "summary-card-expanded"),
        shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // 可访问性补充：点击/拖拽这条横杠也能切换；v0.8 主路径是拖动卡片下方的分界线。
            Box(Modifier.fillMaxWidth().height(20.dp)
                .testTag("summary-collapse-toggle")
                .semantics { contentDescription = if (compact) "展开统计与筛选" else "收起统计与筛选" }
                .clickable(role = Role.Button) { onCompactChange(!compact) }
                .pointerInput(compact) {
                    var drag = 0f
                    detectVerticalDragGestures(onDragStart = { drag = 0f }, onDragEnd = { drag = 0f }) { change, delta ->
                        drag += delta
                        if ((!compact && drag < -24.dp.toPx()) || (compact && drag > 24.dp.toPx())) {
                            change.consume()
                            onCompactChange(!compact)
                            drag = 0f
                        }
                    }
                }, contentAlignment = Alignment.Center) {
                Box(Modifier.width(34.dp).height(4.dp).background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp)))
            }
            if (!compact) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.foundation.layout.Box {
                        TextButton(onClick = { modeMenu = true }) { Text(if (mode == SummaryMode.PERSONAL) "消费收支 ⌄" else "资金流水 ⌄", fontWeight = FontWeight.Medium) }
                        DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                            DropdownMenuItem(text = { Text("消费收支：剔除本金划转") }, onClick = { onModeChange(SummaryMode.PERSONAL); modeMenu = false })
                            DropdownMenuItem(text = { Text("资金流水：查看原始进出") }, onClick = { onModeChange(SummaryMode.CASH_FLOW); modeMenu = false })
                        }
                    }
                    if (summary != null && summary.currencies.size > 1 && converted == null) {
                        Text("${summary.currencies.size} 种币种", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Column(horizontalAlignment = Alignment.End) {
                    Row(
                        Modifier.toggleable(value = excludeSelfTransfers, role = Role.Checkbox, onValueChange = onExcludeChange)
                            .semantics { contentDescription = "统计排除本人互转" },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = excludeSelfTransfers, onCheckedChange = null)
                        Text("排除本人互转", style = MaterialTheme.typography.bodySmall)
                    }
                    Row(
                        Modifier.toggleable(value = excludeReconciledRefunds, role = Role.Checkbox, onValueChange = onExcludeReconciledRefundsChange)
                            .semantics { contentDescription = "统计排除已匹配退款及对应原消费" },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = excludeReconciledRefunds, onCheckedChange = null)
                        Text("排除已匹配退款对", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Text(scopeLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (loading || summary == null) {
                Text("正在计算当前筛选范围…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                if (currency == null) {
                    Text("当前范围暂无可统计收支", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    if (converted == null && summary.currencies.size > 1) {
                        MultiCurrencySummaryRows(summary.currencies, mode, excludeSelfTransfers)
                    } else {
                        val displayIncome = if (mode == SummaryMode.PERSONAL && !excludeSelfTransfers && converted == null) {
                            BigDecimal(currency.incomeDecimal).add(BigDecimal(currency.capitalInDecimal)).toPlainString()
                        } else currency.incomeDecimal
                        val displayExpense = if (mode == SummaryMode.PERSONAL && !excludeSelfTransfers && converted == null) {
                            BigDecimal(currency.expenseDecimal).add(BigDecimal(currency.capitalOutDecimal)).toPlainString()
                        } else currency.expenseDecimal
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text((if (mode == SummaryMode.PERSONAL) "收入" else "流入") + if (compact && converted?.missingCount?.let { it > 0 } == true) "（部分）" else "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(if (noFxCoverage) "—" else TransactionPresentation.currencyAmount(converted?.incomeDecimal ?: displayIncome, converted?.targetCurrency ?: currency.currency), color = MaterialTheme.colorScheme.primary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Column(Modifier.weight(1f)) {
                                Text((if (mode == SummaryMode.PERSONAL) "净支出" else "流出") + if (compact && converted?.missingCount?.let { it > 0 } == true) "（部分）" else "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(if (noFxCoverage) "—" else TransactionPresentation.currencyAmount(converted?.expenseDecimal ?: displayExpense, converted?.targetCurrency ?: currency.currency), fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    if (!compact && converted == null && summary.currencies.size > 1) Text("共 ${summary.currencies.size} 种币种，分别展示；统一折算后可查看人民币合计。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!compact && converted != null) Text(if (converted.missingCount == 0) "已折算为${if (converted.targetCurrency == "CNY") "人民币 CNY" else converted.targetCurrency} · 按交易日参考价" else "仅已折算 ${converted.convertedCount} 笔 · ${converted.missingCount} 笔未折算", style = MaterialTheme.typography.labelSmall, color = if (converted.missingCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
                if (!compact) {
                Text("参与 ${summary.includedCount} 笔 · 排除本人互转 ${summary.excludedSelfTransferCount} 笔", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (mode == SummaryMode.PERSONAL && (summary.excludedCapitalTransferCount > 0 || summary.pendingRefundCount > 0)) {
                    val capitalDetail = currency?.let {
                        " · 流入 ${TransactionPresentation.currencyAmount(it.capitalInDecimal, it.currency)} · 流出 ${TransactionPresentation.currencyAmount(it.capitalOutDecimal, it.currency)}"
                    }.orEmpty()
                    Text("单列资金划转 ${summary.excludedCapitalTransferCount} 笔 · 待匹配退款 ${summary.pendingRefundCount} 笔$capitalDetail", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                if (summary.excludedReconciledCount > 0 || summary.deduplicatedSourceCount > 0) {
                    Text("已抵扣退款 ${summary.excludedReconciledCount} 笔 · 已归并来源 ${summary.deduplicatedSourceCount} 笔", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (summary.excludedUncertainCount > 0) {
                    Text("另有 ${summary.excludedUncertainCount} 笔待核对或未完成，未计入", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                }
            }
            if (!compact) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onFxOpen, modifier = Modifier.weight(1f)) { Text(if (fxPanel?.loading == true) "正在获取历史汇率…" else if (converted != null) "查看 / 设置折算" else "统一币种（历史汇率）", style = MaterialTheme.typography.bodySmall) }
                if (fxPanel != null) TextButton(onClick = onFxClear) { Text("原币种", style = MaterialTheme.typography.bodySmall) }
            }
            fxPanel?.error?.let { Text("折算未完成，仍按原币显示", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
            Text(
                "上滑交易列表收起为仅收入/支出 · 回到列表顶部恢复完整标题与筛选",
                Modifier.testTag("summary-scroll-hint").padding(vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "查看计算说明 · 未匹配的跨来源记录可能重复",
                Modifier.clickable { showScope = true }.padding(vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            }
        }
    }
    if (showScope) AlertDialog(
        onDismissRequest = { showScope = false }, title = { Text("统计口径") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("$scopeLabel。汇总筛选范围全部匹配记录，每种币种单算；全部月份可能覆盖数个月。")
                Text("消费收支：朝朝宝等明确申赎、充值提现和信用卡还款单列，不把本金反复转入转出当收入和消费。普通转账不会凭金额或店名自动认定本人互转。")
                Text("已确认退款抵扣原消费，归原消费月份；未匹配的明确退款单列，不计普通收入，确认前原消费仍按原额。方向不明或待复核记录需核对；确认退款关系只覆盖该关系的解释，不改原账单。")
                if (mode == SummaryMode.PERSONAL) currency?.let { c ->
                    Text("${c.currency} 本金/资金划转流入：${TransactionPresentation.currencyAmount(c.capitalInDecimal, c.currency)}\n本金/资金划转流出：${TransactionPresentation.currencyAmount(c.capitalOutDecimal, c.currency)}\n方向未注明的资金划转：${TransactionPresentation.currencyAmount(c.capitalUnknownDecimal, c.currency)}\n未匹配退款：${TransactionPresentation.currencyAmount(c.pendingRefundDecimal, c.currency)}", color = MaterialTheme.colorScheme.primary)
                }
                Text("资金流水：按各条记录的原始日期、方向和原额展示进出，包含本金和退款，不把退款净抵到过去月份；已确认的跨来源同笔仍只计一次。")
                Text("勾选时排除已确认的本人互转。未自动匹配的跨来源记录仍可能重复，可在交易整理里自动匹配或手动确认。默认各币种分别统计；开启统一折算后按交易日参考汇率合计，不代表完整余额或投资收益。")
                Text("已识别的本金划转在消费口径中始终单列，不受本人互转勾选影响；需要查看这些资金移动时切换“资金流水”。统一折算只改变当前汇总显示，不改原币账单。")
            }
        },
        confirmButton = { TextButton(onClick = { showScope = false }) { Text("知道了") } },
    )
}

@Composable
private fun MultiCurrencySummaryRows(
    currencies: List<com.relos.personalfinance.data.CurrencySummary>,
    mode: SummaryMode,
    excludeSelfTransfers: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        currencies.forEach { item ->
            val displayIncome = if (mode == SummaryMode.PERSONAL && !excludeSelfTransfers) {
                BigDecimal(item.incomeDecimal).add(BigDecimal(item.capitalInDecimal)).toPlainString()
            } else item.incomeDecimal
            val displayExpense = if (mode == SummaryMode.PERSONAL && !excludeSelfTransfers) {
                BigDecimal(item.expenseDecimal).add(BigDecimal(item.capitalOutDecimal)).toPlainString()
            } else item.expenseDecimal
            Row(
                Modifier.fillMaxWidth().testTag("summary-currency-${item.currency}"),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(item.currency, Modifier.width(48.dp), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                Column(Modifier.weight(1f)) {
                    Text(if (mode == SummaryMode.PERSONAL) "收入" else "流入", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(TransactionPresentation.currencyAmount(displayIncome, item.currency), color = MaterialTheme.colorScheme.primary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                }
                Column(Modifier.weight(1f)) {
                    Text(if (mode == SummaryMode.PERSONAL) "净支出" else "流出", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(TransactionPresentation.currencyAmount(displayExpense, item.currency), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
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
    onSelect: (SelfTransferDecision?) -> Unit,
) {
    val suggestion = SelfTransferRules.suggestion(event)
    val selfStatus = com.relos.personalfinance.data.SelfTransferProjection.of(event)
    val automaticSelf = selfStatus.isAutomaticOnly && selfStatus.isSelf
    var transferScope by rememberSaveable(event.eventId) { mutableStateOf("CURRENT") }
    fun choose(decision: SelfTransferDecision?) {
        if (transferScope == "MERCHANT" && event.merchant.trim().isNotEmpty() && onSelectForMerchant != null) {
            onSelectForMerchant(decision)
        } else {
            onSelect(decision)
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 22.dp, end = 22.dp, bottom = 30.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("自己账户间转账", style = MaterialTheme.typography.titleLarge)
            Text(TransactionPresentation.title(event), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
            TransferDecisionOption("确认为本人账户互转", if (automaticSelf) "自动识别中；排除开关开启时不计入收支汇总" else "排除开关开启时，不计入收支汇总", event.selfTransferDecision == "SELF" || automaticSelf) { choose(SelfTransferDecision.SELF) }
            TransferDecisionOption("不是本人互转", "保留普通收支，不再提示这条记录", event.selfTransferDecision == "NOT_SELF") { choose(SelfTransferDecision.NOT_SELF) }
            TextButton(onClick = { choose(null) }, modifier = Modifier.fillMaxWidth()) { Text("恢复自动提示") }
            Text("未确认的疑似互转不会自动排除。若转出和转入各有一条记录，请分别标记。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun TransferDecisionOption(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(14.dp), color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 14.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = selected, onClick = null)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.bodyMedium)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
