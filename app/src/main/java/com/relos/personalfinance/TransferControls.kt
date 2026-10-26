package com.relos.personalfinance

import androidx.compose.foundation.clickable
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
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.SelfTransferRules
import com.relos.personalfinance.data.TransactionSummary

@Composable
internal fun FlowSummaryCard(summary: TransactionSummary?, loading: Boolean, excludeSelfTransfers: Boolean, onExcludeChange: (Boolean) -> Unit) {
    var showScope by remember { mutableStateOf(false) }
    var currencyMenu by remember { mutableStateOf(false) }
    var selectedCurrency by remember { mutableStateOf<String?>(null) }
    val currency = summary?.currencies?.firstOrNull { it.currency == selectedCurrency }
        ?: summary?.currencies?.firstOrNull { it.currency == "CNY" } ?: summary?.currencies?.firstOrNull()
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
        shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text("整理后统计", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    if (summary != null && summary.currencies.size > 1) {
                        androidx.compose.foundation.layout.Box {
                            TextButton(onClick = { currencyMenu = true }) { Text("${currency?.currency.orEmpty()} ⌄", style = MaterialTheme.typography.bodySmall) }
                            DropdownMenu(expanded = currencyMenu, onDismissRequest = { currencyMenu = false }) {
                                summary.currencies.forEach { option ->
                                    DropdownMenuItem(text = { Text(option.currency) }, onClick = { selectedCurrency = option.currency; currencyMenu = false })
                                }
                            }
                        }
                    }
                }
                Row(
                    Modifier.toggleable(value = excludeSelfTransfers, role = Role.Checkbox, onValueChange = onExcludeChange)
                        .semantics { contentDescription = "统计排除本人互转" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = excludeSelfTransfers, onCheckedChange = null)
                    Text("排除本人互转", style = MaterialTheme.typography.bodySmall)
                }
            }
            if (loading || summary == null) {
                Text("正在计算当前筛选范围…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                if (currency == null) {
                    Text("当前范围暂无可统计收支", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("收入", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(TransactionPresentation.currencyAmount(currency.incomeDecimal, currency.currency), color = MaterialTheme.colorScheme.primary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Column(Modifier.weight(1f)) {
                            Text("净支出", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(TransactionPresentation.currencyAmount(currency.expenseDecimal, currency.currency), fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (summary.currencies.size > 1) Text("共 ${summary.currencies.size} 种币种，点击币种切换，分别统计。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("参与 ${summary.includedCount} 笔 · 排除本人互转 ${summary.excludedSelfTransferCount} 笔", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (summary.excludedReconciledCount > 0 || summary.deduplicatedSourceCount > 0) {
                    Text("已抵扣退款 ${summary.excludedReconciledCount} 笔 · 已归并来源 ${summary.deduplicatedSourceCount} 笔", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (summary.excludedUncertainCount > 0) {
                    Text("另有 ${summary.excludedUncertainCount} 笔待核对或未完成，未计入", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(
                "仅处理已确认关联 · 查看统计口径",
                Modifier.clickable { showScope = true }.padding(vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (showScope) AlertDialog(
        onDismissRequest = { showScope = false }, title = { Text("统计口径") },
        text = { Text("汇总当前筛选范围的全部记录，按币种分别计算。\n\n勾选时排除已确认的本人互转。疑似提示不会自动排除。未完成、待复核等记录不计入。\n\n已确认退款从原消费抵扣，净支出归原消费月份；退款记录保留且不再计为收入。未匹配的成功退款暂计为收入。\n\n已确认的钱包与银行同笔记录只计一次，平台、分类和日期以钱包记录为准；招行筛选也包含已关联的钱包记录。未确认的候选仍各自统计。\n\n这份统计依赖已导入的账单和你的确认，不代表完整账户余额或投资收益。") },
        confirmButton = { TextButton(onClick = { showScope = false }) { Text("知道了") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SelfTransferSheet(event: EventWithProvenance, onDismiss: () -> Unit, onSelect: (SelfTransferDecision?) -> Unit) {
    val suggestion = SelfTransferRules.suggestion(event)
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 22.dp, end = 22.dp, bottom = 30.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("本人账户互转", style = MaterialTheme.typography.titleLarge)
            Text(TransactionPresentation.title(event), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (suggestion != null) Text("待确认提示：$suggestion", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            Text("用于自己不同账户之间的资金移动，例如银行卡与微信零钱之间转钱。用途分类仍单独保留。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TransferDecisionOption("确认为本人账户互转", "排除开关开启时，不计入收支汇总", event.selfTransferDecision == "SELF") { onSelect(SelfTransferDecision.SELF) }
            TransferDecisionOption("不是本人互转", "保留普通收支，不再提示这条记录", event.selfTransferDecision == "NOT_SELF") { onSelect(SelfTransferDecision.NOT_SELF) }
            TextButton(onClick = { onSelect(null) }, modifier = Modifier.fillMaxWidth()) { Text("恢复自动提示") }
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
