package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.RefundAutoMatchRule
import com.relos.personalfinance.data.SameTransactionAutoMatchRule

/** 跨来源与退款的自动匹配规则配置；这里只改变规则偏好，不改历史关联。 */
@Composable
internal fun ReconciliationRuleConfigScreen(
    sameRule: SameTransactionAutoMatchRule,
    refundRule: RefundAutoMatchRule,
    onSameRule: (SameTransactionAutoMatchRule) -> Unit,
    onRefundRule: (RefundAutoMatchRule) -> Unit,
    onReset: () -> Unit,
    onUndo: () -> Unit = {},
    undoAvailable: Boolean = false,
    onClose: () -> Unit,
) {
    var resetConfirm by remember { mutableStateOf(false) }
    LazyColumn(
        Modifier.fillMaxSize().testTag("reconciliation-rule-config"),
        contentPadding = LedgerPagePadding,
        verticalArrangement = Arrangement.spacedBy(LedgerSectionGap),
    ) {
        item {
            LedgerHeader("去重与退款规则") {
                TextButton(onClick = onClose) { Text("完成") }
            }
            Text(
                "这里配置的是跨来源去重和退款抵扣规则，不是收入/支出或本人互转识别规则。规则只在本机运行，已确认的历史关联不会被自动改写。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            RuleSection(
                title = "跨来源同笔（支付宝/微信 ↔ 招商银行）",
                description = "金额、币种、方向和支付语义先通过硬条件；就近规则再按时间距离选择候选。招商银行 PDF 只有记账日期时，时间并列无法证明是同一笔。",
            ) {
                SameTransactionAutoMatchRule.entries.forEach { option ->
                    RuleOption(option.label, option.description, option == sameRule) { onSameRule(option) }
                }
            }
        }
        item {
            RuleSection(
                title = "退款抵扣",
                description = "退款必须在原付款之后、同平台同币种同商户，并且不超过原付款剩余额度。金额 + 就近规则会优先匹配金额完全相同的原付款。",
            ) {
                RefundAutoMatchRule.entries.forEach { option ->
                    RuleOption(option.label, option.description, option == refundRule) { onRefundRule(option) }
                }
            }
        }
        item {
            RuleRecoveryActions(
                undoAvailable = undoAvailable,
                onUndo = onUndo,
                onReset = { resetConfirm = true },
                resetLabel = "恢复默认规则",
            )
            Text("撤销最多回退最近 10 步，且只在本次运行内有效，重启后不可回退。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (resetConfirm) {
        AlertDialog(
            onDismissRequest = { resetConfirm = false },
            title = { Text("恢复默认对账规则？") },
            text = { Text("将覆盖当前跨来源和退款规则配置。历史已确认关联不会被删除。") },
            confirmButton = { TextButton(onClick = { resetConfirm = false; onReset() }) { Text("确认恢复") } },
            dismissButton = { TextButton(onClick = { resetConfirm = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun RuleSection(title: String, description: String, content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

@Composable
private fun RuleOption(label: String, description: String, selected: Boolean, onClick: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ProtoChip(selected = selected, onClick = onClick, label = { Text(if (selected) "✓ $label" else label) })
        Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun RuleRecoveryActions(
    undoAvailable: Boolean,
    onUndo: () -> Unit,
    onReset: () -> Unit,
    resetLabel: String,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        androidx.compose.material3.HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PButtonSecondary(
                onClick = onUndo,
                enabled = undoAvailable,
                modifier = Modifier.weight(1f),
            ) { Text("撤销上一次规则修改") }
        }
        androidx.compose.material3.HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onReset) { Text(resetLabel, color = MaterialTheme.colorScheme.error) }
        }
    }
}
