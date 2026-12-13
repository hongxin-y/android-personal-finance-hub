package com.relos.personalfinance

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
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

/**
 * 整理页的三个同级入口（v0.16 规格 §A2）。
 *
 * 「跨商户匹配」更名为「跨源匹配」：它处理的是支付宝、微信、银行等**不同数据来源**
 * 之间的同一笔交易，与商户名无关；「规则配置」原来是退款匹配页里的一个下拉菜单，
 * 现在提升为同级入口——规则是全局配置，不应该从属于退款匹配。
 */
internal enum class OrganizeMode(val label: String) {
    SAME_TRANSACTION("跨源匹配"),
    REFUND("退款匹配"),
    RULES("规则配置"),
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
 * 交易整理页：顶部三个同级入口「跨源匹配 / 退款匹配 / 规则配置」。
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
    onUnlinkRefund: (String) -> Unit = {},
    onConfirmAllSamePending: () -> Unit = {},
    onOpenAutoRuleConfig: () -> Unit = {},
    onOpenReconciliationRuleConfig: () -> Unit = {},
    /** v0.16：规则配置里的第三个入口「资金性质与统计规则」（只读）。 */
    onOpenCapitalRuleCatalog: () -> Unit = {},
    sameRule: SameTransactionAutoMatchRule = SameTransactionAutoMatchRules.DEFAULT,
    refundRule: RefundAutoMatchRule = RefundAutoMatchRules.DEFAULT,
    onSameRuleSelected: (SameTransactionAutoMatchRule) -> Unit = {},
    onRefundRuleSelected: (RefundAutoMatchRule) -> Unit = {},
    /** v0.13.4：退款匹配页的「一键识别无效交易」。 */
    onDetectInvalid: () -> Unit = {},
    /** v0.13.13：清空退款关联后重配。 */
    onRebuildRefundLinks: () -> Unit = {},
    /** v0.13.30：清空跨来源关联后重配。 */
    onRebuildSameLinks: () -> Unit = {},
    /** 首次进入整理页时，优先打开有待处理项的入口。 */
    initialMode: OrganizeMode = OrganizeMode.SAME_TRANSACTION,
    // v0.13.18：自检 / 账本概况 / 查单笔记录已移到「设置」页，整理页不再接收这些参数。
) {
    var mode by rememberSaveable { mutableStateOf(initialMode) }
    var modeTouched by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(initialMode) {
        if (!modeTouched) mode = initialMode
    }
    val sameAttention = sameTransactions.pending.size + sameTransactions.ambiguous.size
    val refundAttention = refunds.suggestions.size
    // 规格 §A3：切换入口时保留各自的滚动位置（三个入口各自一份 LazyListState）。
    val sameListState = rememberLazyListState()
    val refundListState = rememberLazyListState()
    Column(Modifier.fillMaxSize()) {
        LedgerHeader(
            "交易整理",
            Modifier.padding(start = LedgerGutter, end = LedgerGutter, top = LedgerTopInset, bottom = LedgerSectionGap),
        )
        OrganizeModeRow(
            mode = mode,
            attentionCounts = mapOf(
                OrganizeMode.SAME_TRANSACTION to sameAttention,
                OrganizeMode.REFUND to refundAttention,
            ),
            onSelect = { mode = it; modeTouched = true },
        )
        if (mode != OrganizeMode.RULES) {
            Surface(
                Modifier.fillMaxWidth().padding(start = LedgerGutter, end = LedgerGutter, top = LedgerSectionGap).testTag("organize-attention-summary"),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            when (mode) {
                                OrganizeMode.SAME_TRANSACTION -> "跨源待处理"
                                OrganizeMode.REFUND -> "退款待处理"
                                OrganizeMode.RULES -> ""
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            when (mode) {
                                OrganizeMode.SAME_TRANSACTION -> "待确认 ${sameTransactions.pending.size} · 有歧义 ${sameTransactions.ambiguous.size} · 未匹配 ${sameTransactions.unmatchedWalletCount}"
                                OrganizeMode.REFUND -> "待确认 ${refunds.suggestions.size} · 未关联 ${refunds.unmatched.size} · 已关联 ${refunds.matches.size}"
                                OrganizeMode.RULES -> ""
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if ((mode == OrganizeMode.SAME_TRANSACTION && sameTransactions.busy) ||
                        (mode == OrganizeMode.REFUND && (refunds.busyKey != null || refunds.autoMatching))
                    ) {
                        LinearProgressIndicator(Modifier.width(52.dp))
                    } else when (mode) {
                        OrganizeMode.SAME_TRANSACTION -> TextButton(onClick = onSameRefresh, enabled = !sameTransactions.loading) { Text("刷新") }
                        OrganizeMode.REFUND -> TextButton(onClick = onRefundRefresh, enabled = !refunds.loading) { Text("刷新候选") }
                        OrganizeMode.RULES -> Unit
                    }
                }
            }
        }
        when (mode) {
            OrganizeMode.SAME_TRANSACTION -> SameTransactionReviewScreen(
                feed = sameTransactions,
                onAutoMatch = onAutoMatch,
                onAutoMatchRule = onAutoMatchRule,
                initialRule = sameRule,
                onRuleSelected = onSameRuleSelected,
                onUnlink = onUnlinkSameTransaction,
                onManual = onManualSameTransaction,
                onConfirmAll = onConfirmAllSamePending,
                onRebuildLinks = onRebuildSameLinks,
                listState = sameListState,
            )

            OrganizeMode.REFUND -> RefundReviewScreen(
                feed = refunds,
                onRefresh = null,
                onConfirm = onConfirmRefund,
                onManual = onManualRefund,
                onAutoMatch = onAutoMatchRefund,
                initialRule = refundRule,
                onRuleSelected = onRefundRuleSelected,
                onConfirmAll = onConfirmAllRefunds,
                onUnlinkMatch = onUnlinkRefund,
                onDetectInvalid = onDetectInvalid,
                onRebuildLinks = onRebuildRefundLinks,
                listState = refundListState,
            )

            OrganizeMode.RULES -> OrganizeRulesPane(
                onOpenAutoRuleConfig = onOpenAutoRuleConfig,
                onOpenReconciliationRuleConfig = onOpenReconciliationRuleConfig,
                onOpenCapitalRuleCatalog = onOpenCapitalRuleCatalog,
            )
        }
    }
}

/**
 * 三个同级入口，等宽居中、按最高项对齐（规格 §A3：窄屏不得被裁切或遮挡）。
 *
 * 不用 `horizontalScroll`：横向滚动会让第三个入口在窄屏上默认不可见，
 * 用户会以为只有两个入口。
 */
@Composable
private fun OrganizeModeRow(
    mode: OrganizeMode,
    attentionCounts: Map<OrganizeMode, Int> = emptyMap(),
    onSelect: (OrganizeMode) -> Unit,
) {
    LedgerSegments(Modifier.padding(horizontal = LedgerGutter)) {
        OrganizeMode.entries.forEach { candidate ->
            val attention = (attentionCounts[candidate] ?: 0).coerceAtLeast(0)
            LedgerSegment(
                label = candidate.label,
                selected = mode == candidate,
                onClick = { onSelect(candidate) },
                attention = attention,
                role = Role.Tab,
                modifier = Modifier.testTag("organize-mode:${candidate.name}").semantics {
                    contentDescription = if (attention > 0) {
                        "${candidate.label}，${attention.coerceAtMost(99)} 项待处理"
                    } else candidate.label
                },
            )
        }
    }
}

/**
 * 规则配置入口页（v0.16 规格 §A2）：三个全局规则入口，互不隶属。
 *
 * 原来是退款匹配页里的「规则设置 ⌄」下拉菜单；规则是全局配置，放在退款匹配下面
 * 会让人以为它只影响退款。这里改成独立入口页，每个入口一句话说明影响范围。
 */
@Composable
private fun OrganizeRulesPane(
    onOpenAutoRuleConfig: () -> Unit,
    onOpenReconciliationRuleConfig: () -> Unit,
    onOpenCapitalRuleCatalog: () -> Unit,
) {
    LazyColumn(
        Modifier.fillMaxSize().testTag("organize-rules"),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                "规则只在本机运行；修改规则不会自动改写已经确认的历史交易。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            RuleEntryCard(
                title = "自动分类规则",
                description = "按商户/商品/备注等字段匹配，决定一笔记录算收入、支出还是本人互转。可启用、编辑、恢复默认。",
                testTag = "organize-rule-entry:auto",
                onClick = onOpenAutoRuleConfig,
            )
        }
        item {
            RuleEntryCard(
                title = "对账 / 退款匹配规则",
                description = "跨来源同笔与退款抵扣的自动匹配口径（就近、金额、时间窗）。只影响自动匹配，不改已确认关联。",
                testTag = "organize-rule-entry:reconciliation",
                onClick = onOpenReconciliationRuleConfig,
            )
        }
        item {
            RuleEntryCard(
                title = "资金性质与统计规则",
                description = "查看内置的本金划转、信用/消费贷还款等规则：匹配哪些词、命中后是否计入个人消费与现金流。只读。",
                testTag = "organize-rule-entry:capital",
                onClick = onOpenCapitalRuleCatalog,
            )
        }
    }
}

@Composable
private fun RuleEntryCard(
    title: String,
    description: String,
    testTag: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().testTag(testTag),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                LedgerIcon(LedgerGlyph.Right, MaterialTheme.colorScheme.primary)
            }
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SameTransactionReviewScreen(
    feed: SameTransactionFeed,
    onAutoMatch: () -> Unit,
    onAutoMatchRule: (SameTransactionAutoMatchRule) -> Unit,
    initialRule: SameTransactionAutoMatchRule,
    onRuleSelected: (SameTransactionAutoMatchRule) -> Unit,
    onUnlink: (String) -> Unit,
    onManual: (EventWithProvenance) -> Unit,
    onConfirmAll: () -> Unit,
    onRebuildLinks: () -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
) {
    var ruleDialog by remember { mutableStateOf(false) }
    var rule by remember(initialRule) { mutableStateOf(initialRule) }
    var rebuildDialog by rememberSaveable { mutableStateOf(false) }
    var matchedExpanded by rememberSaveable { mutableStateOf(feed.pending.isEmpty() && feed.ambiguous.isEmpty()) }
    var pendingExpanded by rememberSaveable { mutableStateOf(true) }
    var ambiguousExpanded by rememberSaveable { mutableStateOf(true) }
    var unmatchedExpanded by rememberSaveable { mutableStateOf(true) }
    var confirmAllDialog by remember { mutableStateOf(false) }
    var resetRuleDialog by remember { mutableStateOf(false) }
    var rulesExpanded by rememberSaveable { mutableStateOf(false) }
    // v0.13.4（反馈之二）：已匹配列表的搜索与排序。
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(OrganizeSort.TIME_DESC) }
    val matchedPairs = remember(feed.pairs, query, sort) {
        val filtered = feed.pairs.filter { pair ->
            OrganizeSearch.matches(
                query,
                OrganizeSearch.fieldsOf(pair.wallet, pair.bank) + pair.reasons,
            )
        }
        OrganizeSearch.sort(
            filtered,
            sort,
            occurredAt = { pair -> OrganizeSearch.newest(listOf(pair.wallet, pair.bank))?.occurredAtText.orEmpty() },
            amount = { pair -> OrganizeSearch.newest(listOf(pair.wallet, pair.bank))?.amountDecimal.orEmpty() },
        )
    }
    LazyColumn(
        Modifier.fillMaxSize().testTag("same-transaction-review"),
        state = listState,
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(LedgerSectionGap),
    ) {
        item {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MatchRuleHeader(
                        title = "跨来源同笔交易",
                        current = rule.label,
                        expanded = rulesExpanded,
                        onToggle = { rulesExpanded = !rulesExpanded },
                        onConfigure = { ruleDialog = true },
                    )
                    if (rulesExpanded) Text(
                        "核对币种、金额、方向和时间，只写入双向唯一的配对（含同时间多笔钱包合并付款合计等于单笔招行扣款的自动关联）；候选不唯一会保留待核对。招行 PDF 同日同额默认不猜，可在规则配置中选择按导入顺序。取消后再次点击可重配。",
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
                Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("暂无可整理的跨来源记录", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "先导入支付宝/微信和招商银行账单；满足匹配条件且候选唯一的记录会自动处理。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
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
                    LedgerChevron(pendingExpanded)
                }
            }
            if (pendingExpanded) {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        // 审计 R-05：「确认全部候选」与「自动匹配」风险等级不同，不能都用同一个
                        // 主色按钮；这里降级为次要按钮 + 强制确认弹窗。
                        PButtonSecondary(onClick = { confirmAllDialog = true }, enabled = !feed.busy && !feed.loading, modifier = Modifier.testTag("same-confirm-all")) { Text("确认全部 ${feed.pending.size} 组候选") }
                    }
                }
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
                    LedgerChevron(ambiguousExpanded)
                }
            }
            if (ambiguousExpanded) {
                items(feed.ambiguous, key = { it.wallet.eventId }) { ambiguity ->
                    AmbiguousPairCard(ambiguity, enabled = !feed.busy, onManual = onManual)
                }
            }
        }
        if (feed.pairs.isNotEmpty()) {
            item {
                OrganizeSearchBar(
                    query = query,
                    onQuery = { query = it },
                    sort = sort,
                    onSort = { sort = it },
                    placeholder = "搜索已匹配商户、商品、订单号或金额",
                    tag = "same-search",
                    resultLabel = if (query.isBlank()) {
                        "共 ${feed.pairs.size} 组已匹配 · 按${sort.label}排列"
                    } else {
                        "匹配 「$query」 的 ${matchedPairs.size} / ${feed.pairs.size} 组"
                    },
                )
            }
            item {
                Row(
                    Modifier.fillMaxWidth().testTag("same-matched-toggle")
                        .clickable { matchedExpanded = !matchedExpanded }
                        .semantics { contentDescription = if (matchedExpanded) "收起已匹配 ${feed.pairs.size} 组" else "展开已匹配 ${feed.pairs.size} 组" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("已匹配 ${feed.pairs.size} 组", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    LedgerChevron(matchedExpanded)
                }
            }
            if (matchedExpanded || query.isNotBlank()) {
                if (matchedPairs.isEmpty()) {
                    item {
                        Text(
                            "没有匹配「$query」的已匹配记录。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("same-search-empty"),
                        )
                    }
                }
                items(matchedPairs, key = { it.linkId }) { pair ->
                    MatchedPairCard(pair, enabled = !feed.busy, onUnlink = onUnlink)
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
                    LedgerChevron(unmatchedExpanded)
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
                    "这 ${feed.unmatchedWalletCount} 笔钱包记录没有满足匹配条件的招行候选，仍按原始记录统计；导入对应流水后可刷新。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("same-unmatched-count"),
                )
            }
        }
        item {
            Surface(
                Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("规则与关联维护", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "重建会先清空跨来源关联再重新匹配，恢复默认不会删除已确认关联；两项均会先弹出确认说明。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    MatchRecoveryActions(
                        onReset = { resetRuleDialog = true },
                        onRebuild = { rebuildDialog = true },
                        enabled = !feed.loading && !feed.busy,
                        tag = "same-rebuild-links", label = "重建跨来源关联",
                    )
                }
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
    if (resetRuleDialog) {
        AlertDialog(
            onDismissRequest = { resetRuleDialog = false },
            title = { Text("恢复默认匹配规则？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("当前规则：${rule.label}")
                    Text("恢复为：${SameTransactionAutoMatchRules.DEFAULT.label}")
                    Text("只改规则偏好，不会删除或重写任何已有匹配；下次自动匹配才使用默认规则。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    resetRuleDialog = false
                    rule = SameTransactionAutoMatchRules.DEFAULT
                    onRuleSelected(SameTransactionAutoMatchRules.DEFAULT)
                    ruleDialog = false
                }) { Text("恢复默认", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { resetRuleDialog = false }) { Text("保留当前规则") } },
        )
    }
    if (rebuildDialog) {
        AlertDialog(
            onDismissRequest = { if (!feed.busy) rebuildDialog = false },
            title = { Text("重建跨来源关联") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("会先清掉当前 ${feed.pairs.size} 条跨来源（钱包 ↔ 招商银行）关联，再按当前规则重新匹配一遍。")
                    Text(
                        "只删关联关系：不会删除任何交易，也不会动退款关联、分类、拆分项和汇率折算。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "为什么需要它：已经参与过关联的记录不会再次进入候选，所以一条错配的关联会让那一对永远配不上。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { rebuildDialog = false; onRebuildLinks() },
                    enabled = !feed.busy,
                    modifier = Modifier.testTag("same-rebuild-confirm"),
                ) { Text("清空并重配", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { rebuildDialog = false }) { Text("取消") } },
        )
    }
    if (confirmAllDialog) {
        val months = feed.pending.mapNotNull { it.wallet.occurredAtText.take(7).takeIf { m -> m.length == 7 } }.distinct().sorted()
        AlertDialog(
            onDismissRequest = { if (!feed.busy) confirmAllDialog = false },
            title = { Text("确认批量关联跨来源同笔") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("将确认 ${feed.pending.size} 组候选，并把每组钱包与招商银行记录合并为一笔统计。")
                    // 审计 P0-12：确认前先说清「预期变化、影响范围、还剩多少没处理」。
                    Text(
                        "预期影响：统计笔数减少 ${feed.pending.size} 笔（两笔合并为一笔），净支出总额不变。",
                        Modifier.testTag("same-confirm-all-effect"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (months.isNotEmpty()) {
                        Text(
                            "受影响月份 ${months.size} 个：${months.joinToString("、") { it.replace("-", "年") + "月" }}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text("仍有 ${feed.ambiguous.size} 组候选不唯一、${feed.unmatchedWalletCount} 笔钱包记录没有可用候选，不会被处理。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("确认后会影响去重后的统计，可在已匹配列表中逐组取消关联。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { confirmAllDialog = false; onConfirmAll() },
                    enabled = !feed.busy,
                ) { Text("确认批量关联") }
            },
            dismissButton = { TextButton(onClick = { confirmAllDialog = false }, enabled = !feed.busy) { Text("返回核对") } },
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
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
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
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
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
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("same-unmatched:${wallet.eventId}"),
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
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.errorContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.3f)),
        modifier = Modifier.fillMaxWidth().testTag("same-ambiguous:${ambiguity.wallet.eventId}"),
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

/** Keep the active rule readable independently of the width of its commands. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun MatchRuleHeader(
    title: String,
    current: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    onConfigure: (() -> Unit)? = null,
) {
    Text(title, style = MaterialTheme.typography.titleMedium)
    Text("当前规则：$current", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    androidx.compose.foundation.layout.FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        TextButton(onClick = onToggle, contentPadding = PaddingValues(0.dp)) {
            Text(if (expanded) "收起匹配原则" else "查看匹配原则", style = MaterialTheme.typography.labelMedium)
            LedgerChevron(expanded)
        }
        if (onConfigure != null) {
            TextButton(onClick = onConfigure, contentPadding = PaddingValues(horizontal = 4.dp)) {
                Text("规则配置", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun MatchRecoveryActions(
    onReset: () -> Unit, onRebuild: () -> Unit, enabled: Boolean, tag: String, label: String,
) {
    androidx.compose.foundation.layout.FlowRow(
        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        TextButton(onClick = onReset, contentPadding = PaddingValues(0.dp)) { Text("恢复默认") }
        TextButton(onClick = onRebuild, enabled = enabled, modifier = Modifier.testTag(tag),
            contentPadding = PaddingValues(horizontal = 2.dp)) {
            Text("$label（清空后重配）", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
        }
    }
}
