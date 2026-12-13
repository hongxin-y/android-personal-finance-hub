package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.testTag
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

@Composable
internal fun FxConversionSheet(state: FxPanelState?, currencies: List<String>, onDismiss: () -> Unit, onConvert: (String, Boolean) -> Unit, onClear: () -> Unit) {
    var target by remember(state?.targetCurrency) { mutableStateOf(state?.targetCurrency ?: "CNY") }
    var menu by remember { mutableStateOf(false) }
    // 审计 I-07：汇率明细与口径说明默认折叠，弹窗首屏只放「选币种 + 结果 + 主操作」。
    var ratesOpen by rememberSaveable { mutableStateOf(false) }
    var scopeOpen by rememberSaveable { mutableStateOf(false) }
    val choices = (listOf("CNY", "USD", "HKD", "EUR", "JPY", "GBP", "SGD") + currencies).distinct().sortedBy { if (it == "CNY") "0" else it }
    val canClearFx = state != null && (state.result != null || state.loading || state.error != null)
    ProtoSheet(
        scope = ProtoSheetScope(onDismiss = onDismiss),
        title = { Text("按交易日统一折算", style = MaterialTheme.typography.titleLarge) },
        foot = {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (canClearFx) {
                    TextButton(onClick = onClear, modifier = Modifier.weight(1f)) { Text("取消折算") }
                }
                PButtonPrimary(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("完成") }
            }
        },
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            state?.result?.let { result ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "已折算 ${TransactionPresentation.formatCount(result.convertedCount)} 笔 · 未折算 ${TransactionPresentation.formatCount(result.missingCount)} 笔",
                            style = MaterialTheme.typography.titleSmall,
                            color = if (result.missingCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            if (result.missingCount > 0) "仅已折算部分 · ${result.targetCurrency}" else "统一折算结果 · ${result.targetCurrency}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (result.convertedCount == 0 && result.missingCount > 0) {
                            Text("当前没有可折算记录，原币金额仍保留。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        } else {
                            Text(
                                "收入 / 流入  ${TransactionPresentation.currencyAmount(result.incomeDecimal, result.targetCurrency)}\n支出 / 流出  ${TransactionPresentation.currencyAmount(result.expenseDecimal, result.targetCurrency)}",
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                    }
                }
            }
            Text("使用每笔交易发生日的日参考价，不用今天的价格改写历史；原币种账单保留。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            androidx.compose.foundation.layout.Box {
                TextButton(onClick = { menu = true }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("目标币种：${if (target == "CNY") "人民币 CNY" else target}")
                        LedgerIcon(LedgerGlyph.Down, MaterialTheme.colorScheme.primary, Modifier.size(16.dp))
                    }
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    choices.forEach { code -> DropdownMenuItem(text = { Text(if (code == "CNY") "人民币 CNY" else code) }, onClick = { target = code; menu = false }) }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PButtonPrimary(onClick = { onConvert(target, false) }, enabled = state?.loading != true || target != state?.targetCurrency, modifier = Modifier.weight(1f)) { Text("折算为 $target") }
                PButtonSecondary(onClick = { onConvert(target, true) }, enabled = state?.loading != true, modifier = Modifier.weight(1f)) { Text("刷新汇率") }
            }
            if (state?.loading == true) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(state.progress, style = MaterialTheme.typography.bodySmall)
            }
            state?.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            state?.result?.let { result ->
                result.warnings.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (result.missing.isNotEmpty()) {
                    val missingGroups = result.missing.groupBy { it.currency to it.date }.entries.toList()
                    Text("未折算原因（按币种与日期）", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
                    missingGroups.take(30).forEach { (key, entries) ->
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("${key.first} · ${key.second.ifBlank { "日期不明" }}", style = MaterialTheme.typography.labelMedium)
                            entries.forEach { Text("${it.recordCount} 笔 · ${it.reason}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                    }
                    if (missingGroups.size > 30) {
                        Text("仅展示前 30 组缺失原因（共 ${missingGroups.size} 组），合计不包含所有未折算记录。", style = MaterialTheme.typography.labelSmall)
                    }
                }
                if (result.rates.isNotEmpty()) {
                    HorizontalDivider()
                    // 审计 I-07：汇率明细默认收起，避免首屏被上百行参考价占满。
                    TextButton(onClick = { ratesOpen = !ratesOpen }, modifier = Modifier.testTag("fx-rates-toggle")) {
                        Text(if (ratesOpen) "收起所用汇率与日期（${result.rates.size} 组）" else "查看所用汇率与日期（${result.rates.size} 组）")
                    }
                }
                if (ratesOpen && result.rates.isNotEmpty()) {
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
            }
            // 审计 I-07：长段口径说明默认折叠，需要时再展开。
            TextButton(onClick = { scopeOpen = !scopeOpen }, modifier = Modifier.testTag("fx-scope-toggle")) {
                Text(if (scopeOpen) "收起折算口径说明" else "折算口径与隐私说明")
            }
            if (scopeOpen) {
                Text("参考价不等于银行卡实际结算价。周末节假日只用交易日之前最近可用参考价；超过7天或不支持的币种单列未折算，不按1:1补齐。金额最后统一保留2位小数。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("只折算当前统计口径内参与收支的记录。本金划转等在消费口径中仍单列；切换资金流水可查看其折算。联网只请求币种与日期，不上传金额、商户、账号或原账单。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
