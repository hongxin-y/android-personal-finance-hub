package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.LinkCandidate
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.LinkedTransaction

data class ReconciliationUiState(
    val demoMode: Boolean,
    val anchor: EventWithProvenance,
    val kind: LinkKind = LinkKind.REFUND,
    val search: String = "",
    val sort: ReconciliationCandidateSort = ReconciliationCandidateSort.MATCHED_RULES_DESC,
    val loading: Boolean = true,
    val busy: Boolean = false,
    val candidates: List<LinkCandidate> = emptyList(),
    val links: List<LinkedTransaction> = emptyList(),
    val error: String? = null,
    val message: String? = null,
)

enum class ReconciliationCandidateSort(val label: String) {
    /** v0.13.10：默认按「命中几条自动匹配规则」降序 —— 自动匹配本来会选中的排最前。 */
    MATCHED_RULES_DESC("匹配度"),
    AMOUNT_DESC("金额↓"),
    AMOUNT_ASC("金额↑"),
    TIME_DESC("时间↓"),
    TIME_ASC("时间↑"),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReconciliationSheet(
    state: ReconciliationUiState,
    onDismiss: () -> Unit,
    onKind: (LinkKind) -> Unit,
    onSearch: (String) -> Unit,
    onConfirm: (EventWithProvenance) -> Unit,
    onUnlink: (String) -> Unit,
    onSort: (ReconciliationCandidateSort) -> Unit = {},
    onConfirmGroup: (LinkCandidate) -> Unit = {},
) {
    var selected by remember(state.anchor.eventId, state.kind, state.search, state.links) { mutableStateOf<LinkCandidate?>(null) }
    ProtoSheet(
        scope = ProtoSheetScope(onDismiss = { if (!state.busy) onDismiss() }),
        title = { Text("关联退款 / 合并同笔", style = MaterialTheme.typography.titleLarge) },
        // 审计 R-08：手动对账的决定放在固定底部操作区，不随长列表滚动，窄屏也始终可点。
        foot = {
            val candidate = selected
            if (candidate != null) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val stackFooter = maxWidth < 340.dp && LocalDensity.current.fontScale >= 1.25f
                    val confirmLabel = when {
                        candidate.groupParts.isNotEmpty() -> "确认 ${candidate.partCount} 笔抵扣"
                        state.kind == LinkKind.REFUND -> "确认退款抵扣"
                        else -> "确认同一笔"
                    }
                    if (stackFooter) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            PButtonPrimary(
                                onClick = {
                                    if (candidate.groupParts.isEmpty()) onConfirm(candidate.event) else onConfirmGroup(candidate)
                                },
                                enabled = !state.busy && !state.loading,
                                modifier = Modifier.fillMaxWidth().testTag("reconciliation-confirm"),
                            ) { Text(confirmLabel) }
                            PButtonSecondary(
                                onClick = { selected = null },
                                enabled = !state.busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("不是这笔") }
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PButtonSecondary(
                                onClick = { selected = null },
                                enabled = !state.busy,
                                modifier = Modifier.weight(1f),
                            ) { Text("不是这笔") }
                            PButtonPrimary(
                                onClick = {
                                    if (candidate.groupParts.isEmpty()) onConfirm(candidate.event) else onConfirmGroup(candidate)
                                },
                                enabled = !state.busy && !state.loading,
                                modifier = Modifier.weight(1.3f).testTag("reconciliation-confirm"),
                            ) { Text(confirmLabel) }
                        }
                    }
                }
            } else {
                Text(
                    "先在下方选择一条候选，再在这里确认；候选未经确认不会改变统计。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().padding(bottom = 30.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("确认后调整统计，原始明细始终保留。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // 审计 U-12：匹配必须走「选择 → 核对 → 确认」三步，这里把三步写清楚，
            // 底部固定区只承担第三步，避免长列表里误点即生效。
            Text(
                "① 选择一条候选　② 逐项核对　③ 到底部固定区确认",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("reconciliation-steps"),
            )
            if (selected == null) {
            OriginalTransactionCard(state.anchor, "当前记录")
            if (state.links.isNotEmpty()) {
                Text("已确认关联", style = MaterialTheme.typography.titleMedium)
                state.links.forEach { linked ->
                    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(if (linked.link.kind == LinkKind.REFUND.name) "退款抵扣" else "同一笔交易 · 跨来源", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            OriginalTransactionContent(linked.event)
                            TextButton(onClick = { onUnlink(linked.link.linkId) }, enabled = !state.busy) { Text("取消此关联") }
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ProtoChip(selected = state.kind == LinkKind.REFUND, onClick = { if (!state.busy) onKind(LinkKind.REFUND) }, label = { Text("匹配退款") }, enabled = !state.busy)
                ProtoChip(selected = state.kind == LinkKind.SAME_TRANSACTION, onClick = { if (!state.busy) onKind(LinkKind.SAME_TRANSACTION) }, label = { Text("合并跨源同笔") }, enabled = !state.busy)
            }
            Text(
                if (state.kind == LinkKind.REFUND) "把退款与原消费关联。支持部分或多次退款，净支出归原消费月份，退款不再计为收入。"
                else "把支付宝或微信钱包记录与招商银行扣款关联为同一笔交易。确认后显示组合来源（如「支付宝*招商银行」），只计算一次；退款入账也可同向归并。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ProtoTextField(value = state.search, onValueChange = onSearch, enabled = !state.busy,
                label = { Text("搜索候选商户或备注") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ReconciliationCandidateSort.entries.forEach { option ->
                    ProtoChip(selected = state.sort == option, onClick = { if (!state.busy) onSort(option) }, label = { Text(option.label) }, enabled = !state.busy)
                }
            }
            }
            if (state.loading || state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            state.message?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }
            selected?.let { candidate ->
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            if (candidate.groupParts.isEmpty()) "核对这两笔" else "核对这 ${candidate.partCount} 笔",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        OriginalTransactionContent(state.anchor)
                        HorizontalDivider()
                        if (candidate.groupParts.isEmpty()) {
                            OriginalTransactionContent(candidate.event)
                        } else {
                            candidate.groupParts.forEach { part ->
                                OriginalTransactionContent(part)
                                HorizontalDivider()
                            }
                        }
                        Text(if (state.kind == LinkKind.REFUND) "请确认这笔入账是该消费的实际退款。" else "请确认两份记录描述的是同一笔钱。金额和时间接近不能证明是同一笔。", style = MaterialTheme.typography.bodySmall)
                        Text("确认操作在面板底部固定区域。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (!state.loading && state.candidates.isEmpty()) {
                Text("暂无可匹配记录。请先导入另一份账单；这里只展示金额、方向、币种和时间符合条件的候选。待复核、未完成或已占用的记录不参与匹配。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (selected == null) {
                val sortedCandidates = when (state.sort) {
                    // 仓储层已按「命中规则条数 → 证据分 → 时间接近度」排好，这里保持原序即可；
                    // 再排一次只会把顺序打乱，所以显式用 matchedRules 兜底，保持确定性。
                    ReconciliationCandidateSort.MATCHED_RULES_DESC ->
                        state.candidates.sortedByDescending { it.matchedRules }
                    ReconciliationCandidateSort.AMOUNT_DESC -> state.candidates.sortedByDescending { it.event.amountDecimal.toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO }
                    ReconciliationCandidateSort.AMOUNT_ASC -> state.candidates.sortedBy { it.event.amountDecimal.toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO }
                    ReconciliationCandidateSort.TIME_DESC -> state.candidates.sortedByDescending { it.event.occurredAtText }
                    ReconciliationCandidateSort.TIME_ASC -> state.candidates.sortedBy { it.event.occurredAtText }
                }
                sortedCandidates.forEach { candidate ->
                    Surface(onClick = { selected = candidate }, enabled = !state.busy && !state.loading, shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (candidate.groupParts.isEmpty()) {
                                OriginalTransactionContent(candidate.event)
                            } else {
                                // 组合候选（1 对多）：不把第一笔当成「这笔退款」，而是把整组摊开。
                                Text(
                                    "组合匹配 · ${candidate.partCount} 笔退款合计抵扣",
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.testTag("candidate-group"),
                                )
                                candidate.groupParts.forEach { part ->
                                    Text(
                                        "${TransactionPresentation.shortTime(part.occurredAtText)} · " +
                                            "${TransactionPresentation.amount(part)} · ${part.status}",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                            // 第一条理由是「符合 N 条自动匹配规则：…」，单独强调，方便一眼看出为什么它排在前面。
                            candidate.reasons.firstOrNull()?.let { summary ->
                                Text(
                                    summary,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.testTag("candidate-rules"),
                                )
                            }
                            candidate.reasons.drop(1).forEach { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary) }
                            Text("选择并核对 ›", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (state.candidates.size >= 30) Text("先显示最多 30 个候选，可搜索缩小范围。", style = MaterialTheme.typography.labelSmall)
            }
            Text("候选仅供核对，未经确认不会改变统计。本人互转请使用独立标记；已有此类标记时需先取消。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun OriginalTransactionCard(event: EventWithProvenance, label: String) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OriginalTransactionContent(event)
        }
    }
}

@Composable
internal fun OriginalTransactionContent(event: EventWithProvenance) {
    Text(TransactionPresentation.title(event), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
    Text("${providerText(event.providerId)}  ${TransactionPresentation.amount(event)}", style = MaterialTheme.typography.bodyMedium)
    Text("${event.occurredAtText} · ${event.status}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (event.product.isNotBlank()) Text(event.product, style = MaterialTheme.typography.bodySmall)
    if (event.paymentMethod.isNotBlank()) Text("支付方式：${event.paymentMethod}", style = MaterialTheme.typography.bodySmall)
    if (event.note.isNotBlank()) Text(event.note, style = MaterialTheme.typography.bodySmall)
    var evidence by remember(event.eventId) { mutableStateOf(false) }
    if (!event.nativeId.isNullOrBlank() || !event.fileName.isNullOrBlank()) {
        TextButton(onClick = { evidence = !evidence }) { Text(if (evidence) "收起详情" else "查看订单号与来源") }
        if (evidence) {
            event.nativeId?.takeIf { it.isNotBlank() }?.let { Text("订单号：$it", style = MaterialTheme.typography.labelSmall) }
            event.fileName?.takeIf { it.isNotBlank() }?.let { Text("账单：$it", style = MaterialTheme.typography.labelSmall) }
        }
    }
}
