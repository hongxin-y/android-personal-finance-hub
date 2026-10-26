package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.forex.FxConversionResult

data class FxPanelState(
    val demoMode: Boolean = false,
    val targetCurrency: String = "CNY",
    val loading: Boolean = true,
    val progress: String = "准备历史汇率…",
    val result: FxConversionResult? = null,
    val error: String? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FxConversionSheet(state: FxPanelState?, currencies: List<String>, onDismiss: () -> Unit, onConvert: (String, Boolean) -> Unit, onClear: () -> Unit) {
    var target by remember(state?.targetCurrency) { mutableStateOf(state?.targetCurrency ?: "CNY") }
    var menu by remember { mutableStateOf(false) }
    val choices = (listOf("CNY", "USD", "HKD", "EUR", "JPY", "GBP", "SGD") + currencies).distinct().sortedBy { if (it == "CNY") "0" else it }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().heightIn(max = 740.dp).verticalScroll(rememberScrollState()).padding(start = 22.dp, end = 22.dp, bottom = 30.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("按交易日统一折算", style = MaterialTheme.typography.titleLarge)
            Text("使用每笔交易发生日的日参考价，不用今天的价格改写历史；原币种账单保留。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            androidx.compose.foundation.layout.Box {
                TextButton(onClick = { menu = true }) { Text("目标币种：${if (target == "CNY") "人民币 CNY" else target} ⌄") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    choices.forEach { code -> DropdownMenuItem(text = { Text(if (code == "CNY") "人民币 CNY" else code) }, onClick = { target = code; menu = false }) }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { onConvert(target, false) }, enabled = state?.loading != true || target != state?.targetCurrency, modifier = Modifier.weight(1f)) { Text("折算为 $target") }
                TextButton(onClick = { onConvert(target, true) }, enabled = state?.loading != true) { Text("刷新汇率") }
            }
            if (state?.loading == true) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(state.progress, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onClear) { Text("取消换算") }
            }
            state?.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            state?.result?.let { result ->
                Text(if (result.missingCount > 0) "仅已折算部分 · ${result.targetCurrency}" else "统一折算结果 · ${result.targetCurrency}", style = MaterialTheme.typography.titleMedium)
                if (result.convertedCount == 0 && result.missingCount > 0) Text("当前没有可折算记录，原币金额仍保留。", color = MaterialTheme.colorScheme.error)
                else Text("收入 / 流入  ${TransactionPresentation.currencyAmount(result.incomeDecimal, result.targetCurrency)}\n支出 / 流出  ${TransactionPresentation.currencyAmount(result.expenseDecimal, result.targetCurrency)}", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                Text("已折算 ${result.convertedCount} 笔 · 未折算 ${result.missingCount} 笔", style = MaterialTheme.typography.bodyMedium)
                result.warnings.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (result.missing.isNotEmpty()) {
                    Text("未折算记录", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
                    result.missing.take(30).forEach { missing -> Text("${missing.currency} · ${missing.date.ifBlank { "日期不明" }} · ${missing.recordCount} 笔：${missing.reason}", style = MaterialTheme.typography.bodySmall) }
                    if (result.missing.size > 30) Text("仅展示前30组缺失原因，合计不包含所有未折算记录。", style = MaterialTheme.typography.labelSmall)
                }
                if (result.rates.isNotEmpty()) {
                    HorizontalDivider()
                    Text("所用汇率与日期", style = MaterialTheme.typography.titleSmall)
                    result.rates.take(100).forEach { rate ->
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("1 ${rate.currency} = ${rate.rateToTargetDecimal} ${result.targetCurrency}", style = MaterialTheme.typography.bodyMedium)
                            Text("交易日 ${rate.requestedDate} · 参考价日期 ${rate.rateDate} · ${rate.recordCount} 笔", style = MaterialTheme.typography.labelSmall)
                            Text("${rate.source} · ${if (rate.fromCache) "本地缓存" else "本次获取"}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (result.rates.size > 100) Text("展示前100/${result.rates.size}组汇率，不影响全部可折算记录的汇总。", style = MaterialTheme.typography.labelSmall)
                }
                TextButton(onClick = onClear, modifier = Modifier.fillMaxWidth()) { Text("恢复各币种显示") }
                Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("完成，查看统一收支") }
            }
            Text("参考价不等于银行卡实际结算价。周末节假日只用交易日之前最近可用参考价；超过7天或不支持的币种单列未折算，不按1:1补齐。金额最后统一保留2位小数。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("只折算当前统计口径内参与收支的记录。本金划转等在消费口径中仍单列；切换资金流水可查看其折算。联网只请求币种与日期，不上传金额、商户、账号或原账单。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
