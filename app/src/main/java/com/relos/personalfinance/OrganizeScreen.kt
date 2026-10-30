package com.relos.personalfinance

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.RefundSuggestion
import com.relos.personalfinance.data.SameTransactionAmbiguity
import com.relos.personalfinance.data.SameTransactionPair
import com.relos.personalfinance.data.SameTransactionPending
import com.relos.personalfinance.data.SameTransactionAutoMatchRule
import com.relos.personalfinance.data.SameTransactionAutoMatchRules
import com.relos.personalfinance.data.RefundAutoMatchRule
import com.relos.personalfinance.data.RefundAutoMatchRules

/** 整理页的两个工具：跨来源同笔（默认）与退款匹配。 */
internal enum class OrganizeMode(val label: String) {
    SAME_TRANSACTION("跨商户匹配"),
    REFUND("退款匹配"),
}

/**
 * 整理页「跨来源同笔」的只读 UI 状态。
 *
 * - [pairs]：已确认（自动或手动）的钱包↔招行配对，显示组合来源标签；
 * - [ambiguous]：有多个招行候选、或一笔招行流水对应多笔钱包记录的记录，**保留未匹配**；
 * - [unmatchedWallets]：没有任何符合硬条件的招行候选的钱包记录（单独一列，最多 20 笔）；
 * - [unmatchedWalletCount]：这类钱包记录的总数。
 */
data class SameTransactionFeed(
    val demoMode: Boolean = false,
    val loading: Boolean = true,
    val busy: Boolean = false,
    val pairs: List<SameTransactionPair> = emptyList(),
    val pending: List<SameTransactionPending> = emptyList(),
    val ambiguous: List<SameTransactionAmbiguity> = emptyList(),
    val unmatchedWallets: List<EventWithProvenance> = emptyList(),
    val unmatchedWalletCount: Int = 0,
    val error: String? = null,
    val message: String? = null,
)

/**
 * 交易整理页：顶部切换「跨来源同笔 / 退款匹配」，两个工具互不混淆。
 *
 * 跨来源同笔只接受：钱包 primary + 招行 secondary、同币种、金额完全一致、方向一致、
 * 支付语义可核对、时间窗内且候选双向唯一。商户显示名可以不同。
 */
@Composable
internal fun OrganizeScreen(
    sameTransactions: SameTransactionFeed,
    refunds: RefundReviewFeed,
    onSameRefresh: () -> Unit,
    onAutoMatch: () -> Unit,
    onAutoMatchRule: (SameTransactionAutoMatchRule) -> Unit = { onAutoMatch() },
    onUnlinkSameTransaction: (String) -> Unit,
    onManualSameTransaction: (EventWithProvenance) -> Unit,
    onRefundRefresh: () -> Unit,
    onConfirmRefund: (RefundSuggestion) -> Unit,
    onManualRefund: (EventWithProvenance) -> Unit,
    onAutoMatchRefund: (RefundAutoMatchRule) -> Unit = {},
    onConfirmAllRefunds: () -> Unit = {},
    onConfirmAllSamePending: () -> Unit = {},
    onOpenAutoRuleConfig: () -> Unit = {},
    onOpenReconciliationRuleConfig: () -> Unit = {},
    sameRule: SameTransactionAutoMatchRule = SameTransactionAutoMatchRules.DEFAULT,
    refundRule: RefundAutoMatchRule = RefundAutoMatchRules.DEFAULT,
    onSameRuleSelected: (SameTransactionAutoMatchRule) -> Unit = {},
    onRefundRuleSelected: (RefundAutoMatchRule) -> Unit = {},
) {
    var mode by rememberSaveable { mutableStateOf(OrganizeMode.SAME_TRANSACTION) }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp)) {
            Text("交易整理", style = MaterialTheme.typography.headlineSmall)
            Text("处理跨来源同笔、退款匹配和需要人工核对的记录。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // 页面切换与配置入口分两层，避免用户把四个入口误认为同级 Tab。
        Row(
            // 窄屏上保留完整的二级切换项，允许横向滑动而不压缩文字。
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OrganizeMode.entries.forEach { candidate ->
                ProtoChip(
                    selected = mode == candidate,
                    onClick = { mode = candidate },
                    label = { Text(candidate.label) },
                    modifier = Modifier.testTag("organize-mode:${candidate.name}"),
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onOpenAutoRuleConfig) { Text("自动规则") }
            TextButton(onClick = onOpenReconciliationRuleConfig) { Text("对账规则") }
        }
        when (mode) {
            OrganizeMode.SAME_TRANSACTION -> SameTransactionReviewScreen(
                feed = sameTransactions,
                onRefresh = onSameRefresh,
                onAutoMatch = onAutoMatch,
                onAutoMatchRule = onAutoMatchRule,
                initialRule = sameRule,
                onRuleSelected = onSameRuleSelected,
                onUnlink = onUnlinkSameTransaction,
                onManual = onManualSameTransaction,
                onConfirmAll = onConfirmAllSamePending,
            )

            OrganizeMode.REFUND -> RefundReviewScreen(
                feed = refunds,
                onRefresh = onRefundRefresh,
                onConfirm = onConfirmRefund,
                onManual = onManualRefund,
                onAutoMatch = onAutoMatchRefund,
                initialRule = refundRule,
                onRuleSelected = onRefundRuleSelected,
                onConfirmAll = onConfirmAllRefunds,
            )
        }
    }
}

@Composable
private fun SameTransactionReviewScreen(
    feed: SameTransactionFeed,
    onRefresh: () -> Unit,
    onAutoMatch: () -> Unit,
    onAutoMatchRule: (SameTransactionAutoMatchRule) -> Unit,
    initialRule: SameTransactionAutoMatchRule,
    onRuleSelected: (SameTransactionAutoMatchRule) -> Unit,
    onUnlink: (String) -> Unit,
    onManual: (EventWithProvenance) -> Unit,
    onConfirmAll: () -> Unit,
) {
    var ruleDialog by remember { mutableStateOf(false) }
    var rule by remember(initialRule) { mutableStateOf(initialRule) }
    var matchedExpanded by rememberSaveable { mutableStateOf(true) }
    var pendingExpanded by rememberSaveable { mutableStateOf(true) }
    var ambiguousExpanded by rememberSaveable { mutableStateOf(true) }
    var unmatchedExpanded by rememberSaveable { mutableStateOf(true) }
    LazyColumn(
        Modifier.fillMaxSize().testTag("same-transaction-review"),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("跨商户匹配（跨来源同笔）", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                TextButton(onClick = onRefresh, enabled = !feed.loading && !feed.busy) { Text("刷新") }
            }
            Text(
                "支付宝/微信钱包记录与招商银行扣款代表同一笔交易时，显示为「支付宝*招商银行」并只统计一次。" +
                    "商户显示名可以不同；必须来源角色（钱包↔招行）、币种、金额、时间、方向和支付语义一致，且候选唯一。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("自动匹配", style = MaterialTheme.typography.titleMedium)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("当前规则：${rule.label}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { ruleDialog = true }) { Text("规则配置") }
                        TextButton(onClick = { rule = SameTransactionAutoMatchRules.DEFAULT; onRuleSelected(SameTransactionAutoMatchRules.DEFAULT); ruleDialog = false }) { Text("恢复默认") }
                    }
                    Text(
                        "只写入双向唯一的配对：一笔钱包记录只有一个招行候选，且这笔招行流水也只对应这一笔钱包记录。" +
                            "多个候选（或一笔流水对应多笔钱包记录）时保留未匹配，交给下面手动核对。" +
                            "招商银行 PDF 只有记账日期而同日同额时，默认不会猜；可在规则配置中选择‘并列按导入顺序’后自动选择。" +
                            "已取消的配对会回到“待匹配”；再次点击本按钮会重新写入。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    PButtonPrimary(
                        onClick = { onAutoMatchRule(rule) },
                        enabled = !feed.loading && !feed.busy,
                        modifier = Modifier.fillMaxWidth().testTag("same-auto-match"),
                    ) {
                        Text(if (feed.busy) "正在匹配…" else "全部自动匹配跨商户")
                    }
                }
            }
        }
        if (feed.loading || feed.busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        feed.error?.let { error ->
            item { Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        }
        feed.message?.let { message ->
            item { Text(message, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium) }
        }
        if (!feed.loading && feed.pairs.isEmpty() && feed.pending.isEmpty() && feed.ambiguous.isEmpty()) {
            item {
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("暂无可整理的跨来源记录", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "先导入支付宝/微信和招商银行账单。只有支付语义可核对、金额/币种/方向/时间都一致且候选唯一的记录会自动匹配；" +
                                "商户名不同不影响判断。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (feed.pairs.isNotEmpty()) {
            item {
                Row(
                    Modifier.fillMaxWidth().testTag("same-matched-toggle")
                        .clickable { matchedExpanded = !matchedExpanded }
                        .semantics { contentDescription = if (matchedExpanded) "收起已匹配 ${feed.pairs.size} 组" else "展开已匹配 ${feed.pairs.size} 组" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("已匹配 ${feed.pairs.size} 组", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Text(if (matchedExpanded) "⌃" else "⌄", style = MaterialTheme.typography.titleMedium)
                }
            }
            if (matchedExpanded) {
                items(feed.pairs, key = { it.linkId }) { pair ->
                    MatchedPairCard(pair, enabled = !feed.busy, onUnlink = onUnlink)
                }
            }
        }
        if (feed.pending.isNotEmpty()) {
            item {
                Row(
                    Modifier.fillMaxWidth().testTag("same-pending-toggle")
                        .clickable { pendingExpanded = !pendingExpanded }
                        .semantics { contentDescription = if (pendingExpanded) "收起待匹配候选唯一 ${feed.pending.size} 组" else "展开待匹配候选唯一 ${feed.pending.size} 组" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("待匹配 · 候选唯一（${feed.pending.size} 组）", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    Text(if (pendingExpanded) "⌃" else "⌄", Modifier.padding(start = 6.dp), style = MaterialTheme.typography.titleMedium)
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    PButtonPrimary(onClick = onConfirmAll, enabled = !feed.busy && !feed.loading, modifier = Modifier.testTag("same-confirm-all")) { Text("一键确认全部") }
                }
            }
            if (pendingExpanded) {
                items(feed.pending, key = { "${it.wallet.eventId}/${it.bank.eventId}" }) { pending ->
                    PendingPairCard(pending, enabled = !feed.busy, onManual = onManual)
                }
            }
        }
        if (feed.ambiguous.isNotEmpty()) {
            item {
                Row(
                    Modifier.fillMaxWidth().testTag("same-ambiguous-toggle")
                        .clickable { ambiguousExpanded = !ambiguousExpanded }
                        .semantics { contentDescription = if (ambiguousExpanded) "收起候选不唯一 ${feed.ambiguous.size} 组" else "展开候选不唯一 ${feed.ambiguous.size} 组" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("候选不唯一 · 保留未匹配（${feed.ambiguous.size} 组）", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                    Text(if (ambiguousExpanded) "⌃" else "⌄", style = MaterialTheme.typography.titleMedium)
                }
            }
            if (ambiguousExpanded) {
                items(feed.ambiguous, key = { it.wallet.eventId }) { ambiguity ->
                    AmbiguousPairCard(ambiguity, enabled = !feed.busy, onManual = onManual)
                }
            }
        }
        if (feed.unmatchedWallets.isNotEmpty()) {
            item {
                Row(
                    Modifier.fillMaxWidth().testTag("same-unmatched-toggle")
                        .clickable { unmatchedExpanded = !unmatchedExpanded }
                        .semantics { contentDescription = if (unmatchedExpanded) "收起未匹配无招行候选 ${feed.unmatchedWalletCount} 笔" else "展开未匹配无招行候选 ${feed.unmatchedWalletCount} 笔" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("未匹配 · 无招行候选（${feed.unmatchedWalletCount} 笔）", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(if (unmatchedExpanded) "⌃" else "⌄", style = MaterialTheme.typography.titleMedium)
                }
            }
            if (unmatchedExpanded) {
                items(feed.unmatchedWallets, key = { "unmatched-${it.eventId}" }) { wallet ->
                    UnmatchedWalletCard(wallet)
                }
            }
        }
        if (unmatchedExpanded && feed.unmatchedWalletCount > feed.unmatchedWallets.size) {
            item {
                Text(
                    "另有 ${feed.unmatchedWalletCount - feed.unmatchedWallets.size} 笔未匹配钱包记录未在此列出。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("same-unmatched-more"),
                )
            }
        }
        if (unmatchedExpanded && feed.unmatchedWalletCount > 0) {
            item {
                Text(
                    "这 ${feed.unmatchedWalletCount} 笔钱包记录没有同时满足来源、币种、金额、时间、方向和支付语义的招行候选，" +
                        "仍按原始记录参与统计；导入对应的招商银行流水后可再刷新。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("same-unmatched-count"),
                )
            }
        }
        item {
            Text(
                "自动匹配只新增关联，不删除、不改写任何原始金额/方向/状态/商户/指纹。取消关联后恢复两条原始记录与原始统计。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (ruleDialog) {
        AlertDialog(
            onDismissRequest = { ruleDialog = false },
            title = { Text("跨来源自动匹配规则") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SameTransactionAutoMatchRule.entries.forEach { candidate ->
                        TextButton(onClick = { rule = candidate; onRuleSelected(candidate); ruleDialog = false }) {
                            Text(if (candidate == rule) "✓ ${candidate.label}" else candidate.label)
                        }
                        Text(candidate.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { ruleDialog = false }) { Text("知道了") } },
        )
    }
}

@Composable
private fun MatchedPairCard(
    pair: SameTransactionPair,
    enabled: Boolean,
    onUnlink: (String) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.testTag("same-matched:${pair.wallet.eventId}/${pair.bank.eventId}"),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    TransactionPresentation.sourceLabel(pair.wallet),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
                Text("只计一次", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            OriginalTransactionContent(pair.wallet)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            OriginalTransactionContent(pair.bank)
            pair.reasons.forEach {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            TextButton(
                onClick = { onUnlink(pair.linkId) },
                enabled = enabled,
                modifier = Modifier.testTag("same-unlink:${pair.linkId}"),
            ) { Text("取消此关联") }
        }
    }
}

@Composable
private fun PendingPairCard(
    pending: SameTransactionPending,
    enabled: Boolean,
    onManual: (EventWithProvenance) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.testTag("same-pending:${pending.wallet.eventId}/${pending.bank.eventId}"),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("候选唯一 · 尚未匹配", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            OriginalTransactionContent(pending.wallet)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            OriginalTransactionContent(pending.bank)
            pending.reasons.forEach {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            TextButton(onClick = { onManual(pending.wallet) }, enabled = enabled) { Text("手动核对并确认") }
        }
    }
}

@Composable
private fun UnmatchedWalletCard(wallet: EventWithProvenance) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.testTag("same-unmatched:${wallet.eventId}"),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("未匹配 · 无招行候选", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OriginalTransactionContent(wallet)
        }
    }
}

@Composable
private fun AmbiguousPairCard(
    ambiguity: SameTransactionAmbiguity,
    enabled: Boolean,
    onManual: (EventWithProvenance) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.testTag("same-ambiguous:${ambiguity.wallet.eventId}"),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("未匹配 · 候选不唯一", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onErrorContainer)
            OriginalTransactionContent(ambiguity.wallet)
            Text(ambiguity.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            Text("招商银行候选", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onErrorContainer)
            ambiguity.candidates.forEach { candidate ->
                Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        OriginalTransactionContent(candidate)
                    }
                }
            }
            TextButton(onClick = { onManual(ambiguity.wallet) }, enabled = enabled) { Text("手动核对候选") }
        }
    }
}
