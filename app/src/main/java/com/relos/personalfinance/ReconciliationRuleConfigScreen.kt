package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
    onClose: () -> Unit,
) {
    LazyColumn(
        Modifier.fillMaxSize().testTag("reconciliation-rule-config"),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("对账规则", style = MaterialTheme.typography.headlineSmall)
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
            Button(onClick = onReset, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) { Text("恢复默认规则") }
        }
    }
}

@Composable
private fun RuleSection(title: String, description: String, content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface) {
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
        FilterChip(selected = selected, onClick = onClick, label = { Text(if (selected) "✓ $label" else label) })
        Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
