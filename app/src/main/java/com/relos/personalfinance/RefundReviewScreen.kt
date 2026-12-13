package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import com.relos.personalfinance.data.RefundMatch
import com.relos.personalfinance.data.RefundSuggestion
import com.relos.personalfinance.data.UnmatchedRefund
import com.relos.personalfinance.data.RefundAutoMatchRule
import com.relos.personalfinance.data.RefundAutoMatchRules
import com.relos.personalfinance.data.RefundDataAudit
import java.math.BigDecimal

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
    /** v0.13.4：当前库内已标为「无效交易」的笔数（用于「一键识别」卡片的状态行）。 */
    val invalidCount: Int = 0,
    /** v0.13.4：正在跑一键识别。 */
    val detectingInvalid: Boolean = false,
    /** v0.13.5：退款数据只读自检结果；null = 还没跑过。 */
    val audit: RefundDataAudit? = null,
    /** v0.13.5：正在跑自检。 */
    val auditing: Boolean = false,
    /** v0.13.5：自检失败原因。 */
    val auditError: String? = null,
)

@Composable
internal fun RefundReviewScreen(
    feed: RefundReviewFeed,
    onRefresh: (() -> Unit)?,
    onConfirm: (RefundSuggestion) -> Unit,
    onManual: (EventWithProvenance) -> Unit,
    onAutoMatch: (RefundAutoMatchRule) -> Unit = {},
    onConfirmAll: () -> Unit = {},
    onUnlinkMatch: (String) -> Unit = {},
    initialRule: RefundAutoMatchRule = RefundAutoMatchRules.DEFAULT,
    onRuleSelected: (RefundAutoMatchRule) -> Unit = {},
    /** v0.13.4：一键识别无效交易（状态未成交且没匹配到退款）。 */
    onDetectInvalid: () -> Unit = {},
    /** v0.13.13：清空已有退款关联后按当前规则重配。 */
    onRebuildLinks: () -> Unit = {},
    /** v0.16：整理页三个入口各自的滚动位置，切换入口后仍停在原处。 */
    listState: LazyListState = rememberLazyListState(),
    // v0.13.18：自检 / 账本概况 / 查单笔记录已整体移到「设置」页，
    // 这里只保留实际操作（自动匹配、重建关联、识别无效）。
) {
    var selected by remember(feed.suggestions) { mutableStateOf<RefundSuggestion?>(null) }
    var matchesExpanded by rememberSaveable { mutableStateOf(feed.suggestions.isEmpty() && feed.unmatched.isEmpty()) }
    var suggestionsExpanded by rememberSaveable { mutableStateOf(true) }
    var unmatchedExpanded by rememberSaveable { mutableStateOf(true) }
    // v0.13.4（反馈之二）：已匹配退款列表的搜索与排序。
    var query by rememberSaveable { mutableStateOf("") }
    var rebuildDialog by rememberSaveable { mutableStateOf(false) }
    var sort by rememberSaveable { mutableStateOf(OrganizeSort.TIME_DESC) }
    val matchedRefunds = remember(feed.matches, query, sort) {
        val filtered = feed.matches.filter { match ->
            OrganizeSearch.matches(query, OrganizeSearch.fieldsOf(match.payment, match.refund))
        }
        OrganizeSearch.sort(
            filtered,
            sort,
            occurredAt = { match -> OrganizeSearch.newest(listOf(match.refund, match.payment))?.occurredAtText.orEmpty() },
            amount = { match -> match.payment.amountDecimal.orEmpty() },
        )
    }
    // v0.13.8：搜索必须同时覆盖「待核对候选」和「未匹配退款」。
    // 之前搜索框只筛「已匹配退款」，用户搜一笔还没配上的退款（例如 996）会得到 0 条，
    // 于是误判成「这笔不在库里」。现在三个分区共用同一个关键词。
    val filteredSuggestions = remember(feed.suggestions, query) {
        if (query.isBlank()) feed.suggestions
        else feed.suggestions.filter { suggestion ->
            OrganizeSearch.matches(query, OrganizeSearch.fieldsOf(suggestion.payment, suggestion.refund) + suggestion.reasons)
        }
    }
    val filteredUnmatched = remember(feed.unmatched, query) {
        if (query.isBlank()) feed.unmatched
        else feed.unmatched.filter { unmatched ->
            OrganizeSearch.matches(query, OrganizeSearch.fieldsOf(unmatched.refund))
        }
    }
    /** 关键词在三个分区里一共命中多少条（组）。 */
    val totalHits = matchedRefunds.size + filteredSuggestions.size + filteredUnmatched.size
    val hasAnyContent = feed.matches.isNotEmpty() || feed.suggestions.isNotEmpty() || feed.unmatched.isNotEmpty()
    var rule by remember(initialRule) { mutableStateOf(initialRule) }
    var confirmAllDialog by remember { mutableStateOf(false) }
    var resetRuleDialog by remember { mutableStateOf(false) }
    var rulesExpanded by rememberSaveable { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize().testTag("refund-suggestions"), state = listState, contentPadding = PaddingValues(start = LedgerGutter, end = LedgerGutter, top = 6.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(LedgerSectionGap)) {
        if (onRefresh != null) item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("退款匹配", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onRefresh, enabled = !feed.loading && !feed.autoMatching && feed.busyKey == null) { Text("刷新候选") }
            }
        }
        item {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MatchRuleHeader(
                        title = "退款匹配与无效订单清理",
                        current = rule.label,
                        expanded = rulesExpanded,
                        onToggle = { rulesExpanded = !rulesExpanded },
                    )
                    if (rulesExpanded) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("自动匹配要求同平台、同币种、同标准店名，并满足时间窗与剩余额度。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("默认先选金额一致且时间最近的唯一付款；金额不同、最近距离并列或超出剩余额度的记录保留待核对。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("同一步还会清理无效订单：状态未成交、且没有匹配到退款的记录标为无效交易，不再计入收支。顺序是先配退款再清理 —— 已全额退款的原单不会被误标。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    PButtonPrimary(
                        onClick = { onAutoMatch(rule) },
                        enabled = !feed.loading && !feed.autoMatching && feed.busyKey == null,
                        modifier = Modifier.fillMaxWidth().testTag("refund-auto-match"),
                    ) {
                        Text(if (feed.autoMatching) "正在匹配并清理…" else "自动匹配退款并清理无效订单")
                    }
                }
            }
        }
        if (feed.loading || feed.autoMatching) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        feed.error?.let { error -> item { Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) } }
        feed.message?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium) } }
        if (hasAnyContent) {
            item {
                OrganizeSearchBar(
                    query = query,
                    onQuery = { query = it },
                    sort = sort,
                    onSort = { sort = it },
                    placeholder = "搜索商户、商品、订单号或金额（含未匹配）",
                    tag = "refund-search",
                    resultLabel = if (query.isBlank()) {
                        "待核对 ${feed.suggestions.size} 组 · 未匹配 ${feed.unmatched.size} 笔 · " +
                            "已匹配 ${feed.matches.size} 组 · 按${sort.label}排列"
                    } else {
                        "「$query」命中 $totalHits 条（待核对 ${filteredSuggestions.size} / 未匹配 " +
                            "${filteredUnmatched.size} / 已匹配 ${matchedRefunds.size}）"
                    },
                )
            }
        }
        if (query.isNotBlank() && hasAnyContent && totalHits == 0) {
            item {
                Text(
                    "退款匹配页里没有包含「$query」的记录。这不代表库里没有这笔 —— " +
                        "可到「设置 → 数据维护与诊断 → 查单笔记录」或账单页搜索全库。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("refund-search-empty"),
                )
            }
        }
        if (feed.suggestions.isNotEmpty() && (query.isBlank() || filteredSuggestions.isNotEmpty())) {
            item {
                Row(
                    Modifier.fillMaxWidth().testTag("refund-suggestions-toggle")
                        .clickable { suggestionsExpanded = !suggestionsExpanded }
                        .semantics { contentDescription = if (suggestionsExpanded) "收起待核对候选 ${filteredSuggestions.size} 组" else "展开待核对候选 ${filteredSuggestions.size} 组" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("待核对候选（${filteredSuggestions.size} 组）", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    LedgerChevron(suggestionsExpanded)
                }
            }
            if (suggestionsExpanded) {
                if (query.isBlank()) {
                    item {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            // 审计 R-05：批量确认比「全部自动匹配退款」风险更高，用次要按钮 + 确认弹窗。
                            PButtonSecondary(onClick = { confirmAllDialog = true }, enabled = !feed.loading && !feed.autoMatching && feed.busyKey == null, modifier = Modifier.testTag("refund-confirm-all")) { Text("确认全部 ${feed.suggestions.size} 组候选") }
                        }
                    }
                }
                items(filteredSuggestions, key = { "suggestion-${it.payment.eventId}/${it.refund.eventId}" }) { suggestion ->
                    RefundSuggestionCard(
                        suggestion = suggestion,
                        enabled = feed.busyKey == null && !feed.loading && !feed.autoMatching,
                        onConfirm = { selected = suggestion },
                        onManual = { onManual(suggestion.refund) },
                    )
                }
            }
        }
        if (feed.unmatched.isNotEmpty() && (query.isBlank() || filteredUnmatched.isNotEmpty())) {
            item {
                Row(
                    Modifier.fillMaxWidth().testTag("refund-unmatched-toggle")
                        .clickable { unmatchedExpanded = !unmatchedExpanded }
                        .semantics { contentDescription = if (unmatchedExpanded) "收起未匹配退款 ${filteredUnmatched.size} 笔" else "展开未匹配退款 ${filteredUnmatched.size} 笔" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("未匹配退款（${filteredUnmatched.size} 笔）", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    LedgerChevron(unmatchedExpanded)
                }
            }
            if (unmatchedExpanded) {
                items(filteredUnmatched, key = { it.refund.eventId }) { unmatched ->
                    UnmatchedRefundCard(unmatched, enabled = !feed.loading && !feed.autoMatching && feed.busyKey == null, onManual = onManual)
                }
            }
        }
        if (feed.matches.isNotEmpty() && (query.isBlank() || matchedRefunds.isNotEmpty())) {
            item {
                Row(
                    Modifier.fillMaxWidth().testTag("refund-matched-toggle")
                        .clickable { matchesExpanded = !matchesExpanded }
                        .semantics { contentDescription = if (matchesExpanded) "收起已匹配退款 ${matchedRefunds.size} 组" else "展开已匹配退款 ${matchedRefunds.size} 组" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("已匹配退款（${matchedRefunds.size} 组）", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    LedgerChevron(matchesExpanded)
                }
            }
            if (matchesExpanded || query.isNotBlank()) {
                items(matchedRefunds, key = { it.linkId }) { match ->
                    RefundMatchCard(match, enabled = !feed.loading && !feed.autoMatching && feed.busyKey == null, onUnlink = onUnlinkMatch)
                }
            }
        }
        // v0.13.4：无效交易识别与维护操作分区放在候选列表之后，不挤占待核对候选的首屏位置。
        item {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("无效交易", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "账单里状态是「交易关闭 / 取消 / 失败」、但已经匹配到退款的记录按净额抵扣处理；" +
                            "没有匹配到退款的才算没花钱，标为「无效交易」后不再计入收支。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (feed.invalidCount > 0) {
                        Text(
                            "当前有 ${feed.invalidCount} 笔已标为无效，可在账单页「无效交易」一行切换查看或排除。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("invalid-count"),
                        )
                    }
                    TextButton(
                        onClick = onDetectInvalid,
                        enabled = !feed.loading && !feed.autoMatching && feed.busyKey == null && !feed.detectingInvalid,
                        modifier = Modifier.testTag("invalid-detect"),
                    ) {
                        Text(if (feed.detectingInvalid) "正在识别…" else "仅重新识别无效交易（不重新匹配退款）")
                    }
                    LedgerSectionTitle("规则与关联维护")
                    MatchRecoveryActions(
                        onReset = { resetRuleDialog = true },
                        onRebuild = { rebuildDialog = true },
                        enabled = !feed.loading && !feed.autoMatching && feed.busyKey == null,
                        tag = "refund-rebuild-links", label = "重建退款关联",
                    )
                }
            }
        }
        if (!feed.loading && !feed.autoMatching && feed.suggestions.isEmpty() && feed.matches.isEmpty() && feed.unmatched.isEmpty()) item {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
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
    if (rebuildDialog) {
        AlertDialog(
            onDismissRequest = { rebuildDialog = false },
            title = { Text("重建退款关联？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("会先清空当前 ${feed.matches.size} 条已确认的退款抵扣，再按当前规则重新配一遍。")
                    Text(
                        "为什么需要它：自动匹配只处理「还没被关联」的退款。如果旧版本把某笔退款配给了错误的原消费，" +
                            "之后点多少次「自动匹配」都不会再看它。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "只删退款关联：交易、分类、标签、拆分、汇率、跨平台同笔关联都不动，随时可以重跑。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    rebuildDialog = false
                    onRebuildLinks()
                }) { Text("清空并重配", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { rebuildDialog = false }) { Text("取消") } },
        )
    }
    if (resetRuleDialog) {
        AlertDialog(
            onDismissRequest = { resetRuleDialog = false },
            title = { Text("恢复默认退款匹配规则？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("当前规则：${rule.label}")
                    Text("恢复为：${RefundAutoMatchRules.DEFAULT.label}")
                    Text("只改规则偏好，不会删除任何已确认的退款抵扣；下次自动匹配才使用默认规则。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    resetRuleDialog = false
                    rule = RefundAutoMatchRules.DEFAULT
                    onRuleSelected(RefundAutoMatchRules.DEFAULT)
                }) { Text("恢复默认", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { resetRuleDialog = false }) { Text("保留当前规则") } },
        )
    }
    if (confirmAllDialog) {
        val months = feed.suggestions.mapNotNull { it.payment.occurredAtText.take(7).takeIf { m -> m.length == 7 } }.distinct().sorted()
        val refundsByCurrency = feed.suggestions
            .mapNotNull { suggestion ->
                val amount = runCatching { BigDecimal(suggestion.refund.amountDecimal).abs() }.getOrNull()
                amount?.let { suggestion.refund.currency to it }
            }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, values) -> values.fold(BigDecimal.ZERO, BigDecimal::add) }
            .toSortedMap()
        AlertDialog(
            onDismissRequest = { if (!feed.autoMatching) confirmAllDialog = false },
            title = { Text("确认批量抵扣退款") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("将确认 ${feed.suggestions.size} 组候选，并把退款按对应原付款抵扣。")
                    // 审计 P0-12：先说清「预期净支出变化、影响月数、还剩多少歧义未处理」。
                    if (refundsByCurrency.isNotEmpty()) {
                        val amounts = refundsByCurrency.entries.joinToString(" · ") { (currency, amount) ->
                            TransactionPresentation.currencyAmount(amount.stripTrailingZeros().toPlainString(), currency)
                        }
                        Text(
                            "预期影响：净支出减少 $amounts（按原付款月份归集，不动各月收入）。",
                            Modifier.testTag("refund-confirm-all-effect"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (months.isNotEmpty()) {
                        Text(
                            "受影响月份 ${months.size} 个：${months.joinToString("、") { it.replace("-", "年") + "月" }}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text("仍有 ${feed.unmatched.size} 笔未匹配退款；候选不唯一的记录不会被自动确认。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("确认后会立即影响净支出统计，可在交易整理/交易详情中逐组取消关联。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { confirmAllDialog = false; onConfirmAll() },
                    enabled = !feed.autoMatching && feed.busyKey == null,
                ) { Text("确认批量抵扣") }
            },
            dismissButton = { TextButton(onClick = { confirmAllDialog = false }, enabled = !feed.autoMatching) { Text("返回核对") } },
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
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(TransactionPresentation.refundMerchant(suggestion.refund).ifBlank { TransactionPresentation.title(suggestion.refund) }, style = MaterialTheme.typography.titleMedium)
            PairRow("原付款", suggestion.payment)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            PairRow("退款", suggestion.refund)
            Text(suggestion.reasons.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            if (suggestion.payment.quality == "NEEDS_REVIEW" || suggestion.refund.quality == "NEEDS_REVIEW") {
                Text("原记录有待复核标记。请核对原账单；本次确认只确认这组退款关系，保留原始标记。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stackActions = maxWidth < 320.dp && LocalDensity.current.fontScale >= 1.25f
                if (stackActions) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PButtonPrimary(
                            onClick = onConfirm,
                            enabled = enabled,
                            modifier = Modifier.fillMaxWidth().testTag("refund-confirm:${suggestion.payment.eventId}/${suggestion.refund.eventId}"),
                        ) { Text("核对并确认") }
                        PButtonSecondary(onClick = onManual, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text("查看其他候选") }
                    }
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PButtonPrimary(
                            onClick = onConfirm,
                            enabled = enabled,
                            modifier = Modifier.weight(1f).testTag("refund-confirm:${suggestion.payment.eventId}/${suggestion.refund.eventId}"),
                        ) { Text("核对并确认") }
                        PButtonSecondary(onClick = onManual, enabled = enabled, modifier = Modifier.weight(1f)) { Text("查看其他候选") }
                    }
                }
            }
        }
    }
}

@Composable
private fun RefundMatchCard(match: RefundMatch, enabled: Boolean, onUnlink: (String) -> Unit) {
    var unlinkDialog by remember { mutableStateOf(false) }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.testTag("refund-matched:${match.linkId}"),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("已抵扣 · 不计收入", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            PairRow("原付款", match.payment)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            PairRow("退款", match.refund)
            val paymentAmount = runCatching { BigDecimal(match.payment.amountDecimal).abs() }.getOrNull()
            val refundAmount = runCatching { BigDecimal(match.refund.amountDecimal).abs() }.getOrNull()
            if (paymentAmount != null && refundAmount != null) {
                val remaining = paymentAmount.subtract(refundAmount).max(BigDecimal.ZERO)
                Text(
                    "已退 ${TransactionPresentation.currencyAmount(refundAmount.toPlainString(), match.payment.currency)} · " +
                        "剩余净支出 ${TransactionPresentation.currencyAmount(remaining.toPlainString(), match.payment.currency)} · " +
                        if (remaining.signum() == 0) "全额退款" else "部分退款",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            TextButton(onClick = { unlinkDialog = true }, enabled = enabled) { Text("取消此匹配") }
        }
    }
    if (unlinkDialog) {
        AlertDialog(
            onDismissRequest = { unlinkDialog = false },
            title = { Text("取消退款匹配？") },
            text = { Text("取消后原付款和退款会恢复为两条原始记录，统计中的退款抵扣也会撤销。") },
            confirmButton = {
                TextButton(onClick = { unlinkDialog = false; onUnlink(match.linkId) }) { Text("确认取消") }
            },
            dismissButton = { TextButton(onClick = { unlinkDialog = false }) { Text("保留匹配") } },
        )
    }
}

@Composable
private fun UnmatchedRefundCard(
    unmatched: UnmatchedRefund,
    enabled: Boolean,
    onManual: (EventWithProvenance) -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.testTag("refund-unmatched:${unmatched.refund.eventId}"),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // 审计 U-15：「未匹配」是待处理状态，不是错误；红色只留给真正的失败。
            Text("待处理的退款记录", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            PairRow("退款", unmatched.refund)
            Text(unmatched.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
