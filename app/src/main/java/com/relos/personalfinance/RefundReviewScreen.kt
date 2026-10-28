package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.RefundMatch
import com.relos.personalfinance.data.RefundSuggestion
import com.relos.personalfinance.data.UnmatchedRefund
import com.relos.personalfinance.data.RefundAutoMatchRule
import com.relos.personalfinance.data.RefundAutoMatchRules

data class RefundReviewFeed(
    val demoMode: Boolean = false,
    val suggestions: List<RefundSuggestion> = emptyList(),
    val loading: Boolean = true,
    val busyKey: String? = null,
    val error: String? = null,
    val message: String? = null,
    val matches: List<RefundMatch> = emptyList(),
    val unmatched: List<UnmatchedRefund> = emptyList(),
    val autoMatching: Boolean = false,
)

@Composable
internal fun RefundReviewScreen(
    feed: RefundReviewFeed,
    onRefresh: () -> Unit,
    onConfirm: (RefundSuggestion) -> Unit,
    onManual: (EventWithProvenance) -> Unit,
    onAutoMatch: (RefundAutoMatchRule) -> Unit = {},
    onConfirmAll: () -> Unit = {},
    initialRule: RefundAutoMatchRule = RefundAutoMatchRules.DEFAULT,
    onRuleSelected: (RefundAutoMatchRule) -> Unit = {},
) {
    var selected by remember(feed.suggestions) { mutableStateOf<RefundSuggestion?>(null) }
    var matchesExpanded by remember { mutableStateOf(true) }
    var suggestionsExpanded by remember { mutableStateOf(true) }
    var unmatchedExpanded by remember { mutableStateOf(true) }
    var rule by remember(initialRule) { mutableStateOf(initialRule) }
    var ruleDialog by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize().testTag("refund-suggestions"), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("退款匹配", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                TextButton(onClick = onRefresh, enabled = !feed.loading && !feed.autoMatching && feed.busyKey == null) { Text("刷新候选") }
            }
            Text("按店名、金额和时间寻找之前的付款，确认后抵扣净支出。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("自动匹配退款", style = MaterialTheme.typography.titleMedium)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("当前规则：${rule.label}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { ruleDialog = true }) { Text("规则配置") }
                        TextButton(onClick = { rule = RefundAutoMatchRules.DEFAULT; onRuleSelected(RefundAutoMatchRules.DEFAULT) }) { Text("恢复默认") }
                    }
                    Text(
                        "按现有退款规则一次确认确定性候选：同平台、同币种、同标准店名、时间窗与剩余额度都符合；" +
                            "默认规则是「商户 + 币种 + 金额一致 + 就近」：存在精确金额候选时优先在其中选择唯一最近的一笔付款；" +
                            "没有精确金额候选时才允许同商户部分退款规则，最近距离并列时保留待核对（不按 eventId 任意挑一笔）；" +
                            "超出剩余额度的仍不自动。没有候选的退款会在下方单独显示。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = { onAutoMatch(rule) },
                        enabled = !feed.loading && !feed.autoMatching && feed.busyKey == null,
                        modifier = Modifier.fillMaxWidth().testTag("refund-auto-match"),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Text(if (feed.autoMatching) "正在匹配…" else "全部自动匹配退款")
                    }
                }
            }
        }
        if (feed.loading || feed.autoMatching) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        feed.error?.let { error -> item { Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) } }
        feed.message?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium) } }
        if (feed.matches.isNotEmpty()) {
            item {
                Row(
                    Modifier.fillMaxWidth().testTag("refund-matched-toggle")
                        .clickable { matchesExpanded = !matchesExpanded }
                        .semantics { contentDescription = if (matchesExpanded) "收起已匹配退款 ${feed.matches.size} 组" else "展开已匹配退款 ${feed.matches.size} 组" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("已匹配退款（${feed.matches.size} 组）", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Text(if (matchesExpanded) "⌃" else "⌄", style = MaterialTheme.typography.titleMedium)
                }
            }
            if (matchesExpanded) items(feed.matches, key = { it.linkId }) { match ->
                    RefundMatchCard(match)
                }
        }
        if (feed.suggestions.isNotEmpty()) {
            item {
                Row(
                    Modifier.fillMaxWidth().testTag("refund-suggestions-toggle")
                        .clickable { suggestionsExpanded = !suggestionsExpanded }
                        .semantics { contentDescription = if (suggestionsExpanded) "收起待核对候选 ${feed.suggestions.size} 组" else "展开待核对候选 ${feed.suggestions.size} 组" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("待核对候选（${feed.suggestions.size} 组）", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Button(onClick = onConfirmAll, enabled = !feed.loading && !feed.autoMatching && feed.busyKey == null, modifier = Modifier.testTag("refund-confirm-all"), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) { Text("一键确认全部唯一候选") }
                    Text(if (suggestionsExpanded) "⌃" else "⌄", Modifier.padding(start = 6.dp), style = MaterialTheme.typography.titleMedium)
                }
            }
            if (suggestionsExpanded) {
                items(feed.suggestions, key = { "suggestion-${it.payment.eventId}/${it.refund.eventId}" }) { suggestion ->
                    RefundSuggestionCard(
                        suggestion = suggestion,
                        enabled = feed.busyKey == null && !feed.loading && !feed.autoMatching,
                        onConfirm = { selected = suggestion },
                        onManual = { onManual(suggestion.refund) },
                    )
                }
            }
        }
        if (feed.unmatched.isNotEmpty()) {
            item {
                Row(
                    Modifier.fillMaxWidth().testTag("refund-unmatched-toggle")
                        .clickable { unmatchedExpanded = !unmatchedExpanded }
                        .semantics { contentDescription = if (unmatchedExpanded) "收起未匹配退款 ${feed.unmatched.size} 笔" else "展开未匹配退款 ${feed.unmatched.size} 笔" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("未匹配退款（${feed.unmatched.size} 笔）", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                    Text(if (unmatchedExpanded) "⌃" else "⌄", style = MaterialTheme.typography.titleMedium)
                }
            }
            if (unmatchedExpanded) {
                items(feed.unmatched, key = { it.refund.eventId }) { unmatched ->
                    UnmatchedRefundCard(unmatched, enabled = !feed.loading && !feed.autoMatching && feed.busyKey == null, onManual = onManual)
                }
            }
        }
        if (!feed.loading && !feed.autoMatching && feed.suggestions.isEmpty() && feed.matches.isEmpty() && feed.unmatched.isEmpty()) item {
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("暂未找到退款 / 付款对", style = MaterialTheme.typography.titleMedium)
                    Text("需要同时导入退款和此前的付款记录。可以从账单里的任一条退款进入详情，手动核对其他候选；不同店名、币种或缺少可确认时间的记录不会强行配对。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            Text("自动匹配只写入确定性候选；同店同额可能有多笔，金额不同或排序并列的仍需核对。确认后可在交易详情 → 交易整理中取消。这里展示有限数量的候选，完整历史仍在账单中。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("自己账户间转账：回到账单，点击每笔右侧的“标记自己转账”。", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
    }
    selected?.let { suggestion ->
        AlertDialog(onDismissRequest = { selected = null }, title = { Text("确认这笔退款对应原付款？") },
            text = {
                Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    PairRow("原付款", suggestion.payment)
                    PairRow("退款", suggestion.refund)
                    Text("确认后从原消费抵扣退款，归原消费月份；同店同额并不能单独证明是同一订单。", style = MaterialTheme.typography.bodySmall)
                    if (suggestion.payment.quality == "NEEDS_REVIEW" || suggestion.refund.quality == "NEEDS_REVIEW") Text("这组含待复核记录。请先核对原账单；本次确认只确认退款关系，不清除原始复核标记。", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { selected = null; onConfirm(suggestion) }) { Text("确认退款抵扣") } },
            dismissButton = { TextButton(onClick = { selected = null }) { Text("返回核对") } },
        )
    }
    if (ruleDialog) {
        AlertDialog(
            onDismissRequest = { ruleDialog = false },
            title = { Text("退款自动匹配规则") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    RefundAutoMatchRule.entries.forEach { candidate ->
                        TextButton(onClick = { rule = candidate; onRuleSelected(candidate); ruleDialog = false }) {
                            Text(if (candidate == rule) "✓ ${candidate.label}" else candidate.label)
                        }
                        Text(candidate.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { ruleDialog = false }) { Text("关闭") } },
        )
    }
}

@Composable
private fun RefundSuggestionCard(
    suggestion: RefundSuggestion,
    enabled: Boolean,
    onConfirm: () -> Unit,
    onManual: () -> Unit,
) {
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(TransactionPresentation.refundMerchant(suggestion.refund).ifBlank { TransactionPresentation.title(suggestion.refund) }, style = MaterialTheme.typography.titleMedium)
            PairRow("原付款", suggestion.payment)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            PairRow("退款", suggestion.refund)
            Text(suggestion.reasons.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            if (suggestion.payment.quality == "NEEDS_REVIEW" || suggestion.refund.quality == "NEEDS_REVIEW") {
                Text("原记录有待复核标记。请核对原账单；本次确认只确认这组退款关系，保留原始标记。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onConfirm, enabled = enabled, modifier = Modifier.weight(1f).testTag("refund-confirm:${suggestion.payment.eventId}/${suggestion.refund.eventId}")) { Text("核对并确认") }
                TextButton(onClick = onManual, enabled = enabled) { Text("查看其他候选") }
            }
        }
    }
}

@Composable
private fun RefundMatchCard(match: RefundMatch) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.testTag("refund-matched:${match.linkId}"),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("已抵扣 · 不计收入", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            PairRow("原付款", match.payment)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            PairRow("退款", match.refund)
        }
    }
}

@Composable
private fun UnmatchedRefundCard(
    unmatched: UnmatchedRefund,
    enabled: Boolean,
    onManual: (EventWithProvenance) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.testTag("refund-unmatched:${unmatched.refund.eventId}"),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("未匹配退款", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onErrorContainer)
            PairRow("退款", unmatched.refund)
            Text(unmatched.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            TextButton(onClick = { onManual(unmatched.refund) }, enabled = enabled) { Text("手动核对候选") }
        }
    }
}

@Composable
private fun PairRow(label: String, event: EventWithProvenance) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(TransactionPresentation.amount(event), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
        }
        Text("${providerText(event.providerId)} · ${event.occurredAtText}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("${event.status} · ${when (event.direction) { "OUT" -> "原始支出"; "IN" -> "原始入账"; else -> "原账单收支未注明" }}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(TransactionPresentation.title(event), style = MaterialTheme.typography.bodySmall)
        if (event.paymentMethod.isNotBlank()) Text(event.paymentMethod, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
