package com.relos.personalfinance

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.data.SelfTransferRules
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.CapitalTransferRules
import com.relos.personalfinance.data.RefundRecognition

/** 手势滚动（用户拖动 + 惯性）才触发统计卡收起/展开；程序化滚动不触发。 */
private fun NestedScrollSource.isUserScroll(): Boolean =
    this == NestedScrollSource.UserInput || this == NestedScrollSource.Fling

/**
 * 顶部统计卡收起/展开的**纯逻辑**状态机（无 Compose/Android 依赖，可直接单测）。
 *
 * 交互主路径是交易列表的滚动，而不是拖动统计卡上的横杠：
 * - 列表向上滚（手指上滑、内容上移，`deltaY < 0`）累计到阈值 -> 收起为「仅收入/支出」；
 * - 列表到顶后继续下拉（剩余 `deltaY > 0`）累计到阈值 -> 恢复完整标题与筛选；
 * - 反方向滚动立即清零累计，避免「上滑一半再下滑」误触发；
 * - 卡片上的点击/横杠拖拽只是可访问性补充，走 [SummaryScrollCollapse.toggle]。
 */
internal object SummaryScrollCollapse {
    /** 一次滚动累计的结果：新的累计距离、是否切换了状态。 */
    data class Step(val accumulated: Float, val changed: Boolean)

    fun accumulate(
        collapsed: Boolean,
        accumulated: Float,
        deltaY: Float,
        thresholdPx: Float,
    ): Step {
        if (thresholdPx <= 0f) return Step(0f, false)
        // 未收起时只认「向上滚」（deltaY < 0）去收起；已收起时只认「向下拉」（deltaY > 0）去展开。
        val wanted = if (collapsed) deltaY > 0f else deltaY < 0f
        if (!wanted) return Step(0f, false)
        val total = accumulated + kotlin.math.abs(deltaY)
        return if (total >= thresholdPx) Step(0f, true) else Step(total, false)
    }

    /** 点击/横杠拖拽（可访问性补充）：直接切换并清空累计。 */
    fun toggle(collapsed: Boolean): Boolean = !collapsed
}

@Composable
internal fun TransactionsScreen(
    feed: TransactionFeed,
    filters: TransactionFilters,
    enriching: Boolean,
    enrichmentNotice: String?,
    onFilters: (TransactionFilters) -> Unit,
    onImport: () -> Unit,
    onEvent: (EventWithProvenance) -> Unit,
    onCategory: (EventWithProvenance) -> Unit,
    onLoadMore: () -> Unit,
    stats: TransactionSummary? = null,
    statsLoading: Boolean = false,
    excludeSelfTransfers: Boolean = true,
    onExcludeSelfTransfers: (Boolean) -> Unit = {},
    onSelfTransfer: (EventWithProvenance) -> Unit = {},
    summaryMode: SummaryMode = SummaryMode.PERSONAL,
    onSummaryMode: (SummaryMode) -> Unit = {},
    onOrganize: () -> Unit = {},
    fxPanel: FxPanelState? = null,
    onFxOpen: () -> Unit = {},
    onFxClear: () -> Unit = {},
) {
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var compact by rememberSaveable { mutableStateOf(false) }
    val scrollAccumulator = remember { floatArrayOf(0f) }
    val threshold = with(LocalDensity.current) { 40.dp.toPx() }
    val collapseEnabled = stats != null || statsLoading

    // 主路径：交易列表滚动。
    // - 列表向上滚（手指上滑）累计到阈值 -> 统计卡收起为「仅收入/支出」；
    // - 列表已经到顶后继续下拉的剩余距离累计到阈值 -> 恢复完整标题与筛选。
    // 两条路径都只由 LazyColumn 的 nested scroll 触发，不需要拖动卡片横杠。
    val headerScroll = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (!collapseEnabled || !source.isUserScroll()) return Offset.Zero
            if (compact || available.y >= 0f) {
                scrollAccumulator[0] = 0f
                return Offset.Zero
            }
            val step = SummaryScrollCollapse.accumulate(
                collapsed = false,
                accumulated = scrollAccumulator[0],
                deltaY = available.y,
                thresholdPx = threshold,
            )
            scrollAccumulator[0] = step.accumulated
            if (step.changed) compact = true
            // 不吞掉滚动距离：统计卡收起的同时列表继续自然滚动。
            return Offset.Zero
        }

        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            // 列表到顶后继续下拉的剩余距离才会出现在 available.y > 0 里（短列表同样适用）。
            if (!collapseEnabled || !compact || !source.isUserScroll() || available.y <= 0f) {
                return Offset.Zero
            }
            val step = SummaryScrollCollapse.accumulate(
                collapsed = true,
                accumulated = scrollAccumulator[0],
                deltaY = available.y,
                thresholdPx = threshold,
            )
            scrollAccumulator[0] = step.accumulated
            if (step.changed) compact = false
            return Offset.Zero
        }
    }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).nestedScroll(headerScroll)) {
        AnimatedVisibility(!compact) {
        Column {
        Row(
            Modifier.fillMaxWidth().padding(start = 22.dp, end = 14.dp, top = 18.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text("账单", style = MaterialTheme.typography.headlineSmall)
                Text("看清每一笔交易", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row {
                TextButton(onClick = onOrganize) { Text("交易整理") }
                TextButton(onClick = onImport) { Text("＋ 导入账单", fontWeight = FontWeight.SemiBold) }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterMenu(
                label = filters.providerId?.let(::providerText) ?: "全部平台",
                options = listOf(null to "全部平台") + ProviderKey.entries.map { it.name to it.label },
                selected = filters.providerId,
                onSelected = { onFilters(filters.copy(providerId = it)) },
            )
            Spacer(Modifier.width(8.dp))
            FilterMenu(
                label = filters.categoryId?.let { TransactionCategory.fromId(it).label } ?: "全部分类",
                options = listOf(null to "全部分类") + TransactionCategory.entries.map { it.name to it.label },
                selected = filters.categoryId,
                onSelected = { onFilters(filters.copy(categoryId = it)) },
            )
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { searchOpen = !searchOpen }, modifier = Modifier.semantics { contentDescription = "搜索交易" }) {
                LedgerIcon("search", MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        AnimatedVisibility(searchOpen || filters.search.isNotEmpty()) {
            OutlinedTextField(
                value = filters.search,
                onValueChange = { onFilters(filters.copy(search = it)) },
                placeholder = { Text("搜索商户、商品或备注") },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                trailingIcon = {
                    if (filters.search.isNotEmpty()) TextButton(onClick = { onFilters(filters.copy(search = "")) }) { Text("清除") }
                },
                colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant),
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterMenu(
                label = filters.month?.replace("-", "年")?.plus("月") ?: "全部月份",
                options = listOf(null to "全部月份") + feed.months.map { it to it.replace("-", "年") + "月" },
                selected = filters.month,
                onSelected = { onFilters(filters.copy(month = it)) },
                filled = false,
            )
            Spacer(Modifier.weight(1f))
            if (filters.month == null && feed.months.size > 1) {
                TextButton(onClick = { onFilters(filters.copy(month = feed.months.first())) }, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("只看最新月", fontSize = 12.sp) }
            }
            Text("${feed.matchingCount} 笔", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (filters != TransactionFilters()) {
                TextButton(onClick = { onFilters(TransactionFilters()) }, contentPadding = PaddingValues(start = 10.dp)) { Text("重置", fontSize = 12.sp) }
            }
        }
        if (enriching || !enrichmentNotice.isNullOrBlank()) {
            Text(
                if (enriching) "正在补全已导入账单的交易说明…" else enrichmentNotice.orEmpty(),
                modifier = Modifier.padding(start = 22.dp, end = 22.dp, bottom = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        }
        }
        if (stats != null || statsLoading) {
            val scope = when {
                filters.month != null -> "统计月份：${filters.month}"
                feed.months.size > 1 -> "全部月份：${feed.months.last()} 至 ${feed.months.first()}"
                else -> "当前筛选范围"
            }
            FlowSummaryCard(
                stats, statsLoading, excludeSelfTransfers, onExcludeSelfTransfers, summaryMode, onSummaryMode,
                scope, fxPanel, onFxOpen, onFxClear, compact,
                onCompactChange = { compact = SummaryScrollCollapse.toggle(compact); scrollAccumulator[0] = 0f },
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        when {
            feed.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
            }
            feed.events.isEmpty() -> Column(
                Modifier.fillMaxWidth().weight(1f).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(if (filters == TransactionFilters()) "每一笔交易，都有来处" else "没有找到符合条件的交易", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    if (filters == TransactionFilters()) "导入微信、支付宝或银行账单，查看商户和分类。" else "试试其他月份、分类，或换一个搜索词。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(20.dp))
                Button(onClick = if (filters == TransactionFilters()) onImport else { { onFilters(TransactionFilters()) } }) {
                    Text(if (filters == TransactionFilters()) "导入第一份账单" else "清除筛选")
                }
            }
            else -> LazyColumn(
                Modifier.fillMaxSize().testTag("transaction-list"),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                feed.events.groupBy { TransactionPresentation.dayKey(it.occurredAtText) }.forEach { (day, records) ->
                    item(key = "day-$day") {
                        Text(
                            TransactionPresentation.dayLabel(day),
                            Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    items(records, key = { it.eventId }) { event ->
                        TransactionRow(event = event, onClick = { onEvent(event) }, onCategory = { onCategory(event) }, onSelfTransfer = { onSelfTransfer(event) }, summaryMode = summaryMode)
                    }
                }
                if (feed.events.size < feed.matchingCount) {
                    item {
                        TextButton(onClick = onLoadMore, modifier = Modifier.fillMaxWidth()) {
                            Text(if (feed.limit < 2_000) "继续加载 · 已显示 ${feed.events.size} / ${feed.matchingCount} 笔" else "已显示前 2000 笔，请按月份或分类缩小范围")
                        }
                    }
                }
                item {
                    Text("点击分类标签可修改 · 交易记录尚未对账", Modifier.fillMaxWidth().padding(22.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun FilterMenu(label: String, options: List<Pair<String?, String>>, selected: String?, onSelected: (String?) -> Unit, filled: Boolean = true) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Box {
        Surface(
            onClick = { expanded = true },
            shape = RoundedCornerShape(24.dp),
            color = if (filled) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent,
        ) {
            Text("$label  ⌄", Modifier.padding(horizontal = if (filled) 13.dp else 0.dp, vertical = 10.dp), style = MaterialTheme.typography.bodyMedium)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.heightIn(max = 360.dp)) {
            options.forEach { (id, text) ->
                DropdownMenuItem(text = { Text(text, color = if (id == selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface) }, onClick = { expanded = false; onSelected(id) })
            }
        }
    }
}

@Composable
private fun TransactionRow(event: EventWithProvenance, onClick: () -> Unit, onCategory: () -> Unit, onSelfTransfer: () -> Unit, summaryMode: SummaryMode) {
    val category = TransactionCategory.fromId(event.effectiveCategory)
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CategoryAvatar(category)
                Spacer(Modifier.width(13.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(TransactionPresentation.title(event), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val subtitle = TransactionPresentation.subtitle(event)
                    val capital = summaryMode == SummaryMode.PERSONAL && !RefundRecognition.isRefund(event) && CapitalTransferRules.isCapitalTransfer(event)
                    Text(if (capital) "资金划转 · $subtitle" else subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(TransactionPresentation.shortTime(event.occurredAtText), Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            category.label,
                            Modifier.background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(6.dp))
                                .clickable(role = Role.Button, onClickLabel = "修改分类", onClick = onCategory)
                                .semantics { contentDescription = "修改${TransactionPresentation.title(event)}的分类，当前${category.label}" }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            fontSize = 10.sp, color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.widthIn(max = 142.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        if (summaryMode == SummaryMode.PERSONAL) TransactionPresentation.displayAmount(event) else TransactionPresentation.amount(event), fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                        color = if (event.direction == "IN") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    TransactionPresentation.refundLabel(event, summaryMode)?.let { label ->
                        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 2)
                    }
                    val hasTransferBadge = event.selfTransferDecision == "SELF" || SelfTransferRules.suggestion(event) != null
                    Text(
                            if (event.selfTransferDecision == "SELF") "本人互转 ✓" else if (hasTransferBadge) "疑似本人互转 ›" else "标记自己转账 ›",
                            Modifier.background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(7.dp))
                                .clickable(role = Role.Button, onClickLabel = "设置自己账户间转账", onClick = onSelfTransfer)
                                .semantics { contentDescription = "修改本人互转标记：${TransactionPresentation.title(event)}" }
                                .padding(horizontal = 7.dp, vertical = 5.dp),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary,
                        )
                    if (event.quality == DataQuality.NEEDS_REVIEW.name) {
                        val reviewLabel = when {
                            event.direction == "UNKNOWN" && CapitalTransferRules.isCapitalTransfer(event) -> "资金划转 · 方向未注"
                            event.direction != "OUT" && RefundRecognition.isRefund(event) -> if (event.refundParentEventId == null) "核对退款关系" else "退款关系已确认"
                            else -> "待核对 · 点详情"
                        }
                        Text(reviewLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                    }
                    Text(TransactionPresentation.sourceLabel(event), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            HorizontalDivider(Modifier.padding(start = 77.dp), color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
internal fun CategoryAvatar(category: TransactionCategory, modifier: Modifier = Modifier) {
    val symbol = when (category) {
        TransactionCategory.UNCATEGORIZED -> "·"; TransactionCategory.FOOD -> "餐"; TransactionCategory.GROCERIES -> "日"
        TransactionCategory.SHOPPING -> "购"; TransactionCategory.TRANSPORT -> "行"; TransactionCategory.HOUSING -> "住"
        TransactionCategory.UTILITIES -> "费"; TransactionCategory.HEALTH -> "医"; TransactionCategory.EDUCATION -> "学"
        TransactionCategory.ENTERTAINMENT -> "乐"; TransactionCategory.INCOME -> "入"; TransactionCategory.TRANSFER -> "转"
        TransactionCategory.REFUND -> "退"; TransactionCategory.INVESTMENT -> "投"; TransactionCategory.OTHER -> "其"
    }
    val tint = when (category) {
        TransactionCategory.FOOD, TransactionCategory.GROCERIES -> Color(0xFFB27633)
        TransactionCategory.TRANSPORT, TransactionCategory.EDUCATION -> Color(0xFF4D83AA)
        TransactionCategory.HEALTH, TransactionCategory.SHOPPING -> Color(0xFFB06B8F)
        else -> MaterialTheme.colorScheme.primary
    }
    Box(modifier.size(44.dp).background(tint.copy(alpha = 0.11f), RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
        Text(symbol, color = tint, fontSize = 19.sp, fontWeight = FontWeight.Medium)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TransactionDetailsSheet(event: EventWithProvenance, onDismiss: () -> Unit, onEditCategory: () -> Unit, onEditSelfTransfer: () -> Unit = {}, onReconcile: () -> Unit = {}, explanation: RecordExplanationState? = null) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            CategoryAvatar(TransactionCategory.fromId(event.effectiveCategory), Modifier.align(Alignment.CenterHorizontally))
            Text(TransactionPresentation.title(event), Modifier.align(Alignment.CenterHorizontally), style = MaterialTheme.typography.titleLarge)
            Text(TransactionPresentation.amount(event), Modifier.align(Alignment.CenterHorizontally), fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
            Text(event.status, Modifier.align(Alignment.CenterHorizontally), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = onEditSelfTransfer, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) { Text(if (event.selfTransferDecision == "SELF") "修改自己转账标记" else "标记自己转账（本人互转）") }
            TransactionPresentation.refundLabel(event)?.let { Text(it, Modifier.align(Alignment.CenterHorizontally), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
            event.netExpenseDecimal?.let { DetailLine("净支出", TransactionPresentation.currencyAmount(it, event.currency)) }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (explanation?.eventId == event.eventId) {
                Text(if (explanation.loading) "正在核对记录说明…" else explanation.value?.title ?: "记录说明", style = MaterialTheme.typography.titleSmall)
                explanation.value?.reasons?.forEach { reason -> Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            CapitalTransferRules.reason(event)?.let { reason -> Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
            OutlinedButton(onClick = onReconcile, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) { Text("交易整理 · 跨来源与退款") }
            DetailLine("分类", TransactionCategory.fromId(event.effectiveCategory).label, onClick = onEditCategory)
            DetailLine("分类来源", when (event.effectiveCategoryOrigin) { "MANUAL" -> "手动设置"; "BILL" -> "账单提供"; "RULE" -> "本地规则建议，可修改"; else -> "尚未分类" })
            DetailLine("本人互转标记", when (event.selfTransferDecision) {
                "SELF" -> "已确认为本人账户互转"
                "NOT_SELF" -> "已确认为非本人互转"
                else -> if (SelfTransferRules.suggestion(event) != null) "疑似本人互转，待你确认" else "未标记，点击设置"
            }, onClick = onEditSelfTransfer)
            DetailLine("交易时间", event.occurredAtText)
            DetailLine("平台", TransactionPresentation.sourceLabel(event))
            if (event.merchant.isNotBlank()) DetailLine("交易对方", event.merchant)
            if (event.product.isNotBlank()) DetailLine("商品或用途", event.product)
            if (event.note.isNotBlank()) DetailLine("备注", event.note)
            if (event.paymentMethod.isNotBlank()) DetailLine("支付方式", event.paymentMethod)
            if (event.transactionType.isNotBlank()) DetailLine("交易类型", event.transactionType)
            if (event.sourceCategory.isNotBlank()) DetailLine("账单分类", event.sourceCategory)
            if (event.quality == DataQuality.NEEDS_REVIEW.name) {
                Text("原始复核标记保留。若为退款，可先确认退款与付款关系；修改用途分类不会改变原始收支或自动删除记录。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            }
            Button(onClick = onEditCategory, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) { Text("修改分类标签") }
        }
    }
}

@Composable
private fun DetailLine(label: String, value: String, onClick: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(label, Modifier.width(72.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value + if (onClick != null) "  ›" else "", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CategoryPickerSheet(event: EventWithProvenance, onDismiss: () -> Unit, onSelfTransfer: (() -> Unit)? = null, onSelect: (TransactionCategory?) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().heightIn(max = 720.dp).verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
            Text("修改分类", style = MaterialTheme.typography.titleLarge)
            onSelfTransfer?.let { onMark ->
                OutlinedButton(onClick = onMark, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) { Text("自己转账：设置统计标记") }
            }
            Text(TransactionPresentation.title(event), Modifier.padding(top = 4.dp, bottom = 20.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LazyVerticalGrid(columns = GridCells.Fixed(3), modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(TransactionCategory.entries) { category ->
                    val selected = category.name == event.effectiveCategory
                    Surface(onClick = { onSelect(category) }, shape = RoundedCornerShape(14.dp), color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant) {
                        Text(category.label + if (selected) " ✓" else "", Modifier.padding(vertical = 16.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = MaterialTheme.typography.bodyMedium, color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
            TextButton(onClick = { onSelect(null) }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) { Text("恢复账单 / 自动分类") }
            Text("手动分类只修改用途标签，原始账单和金额保持不变。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Small native vector icons; no remote merchant avatar requests. */
@Composable
internal fun LedgerIcon(kind: String, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(23.dp)) {
        val w = size.width
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(color, Offset(x1 * w, y1 * w), Offset(x2 * w, y2 * w), strokeWidth = w * 0.075f, cap = StrokeCap.Round)
        when (kind) {
            "search" -> { drawCircle(color, radius = w * .28f, center = Offset(w * .42f, w * .42f), style = Stroke(w * .075f)); line(.63f, .63f, .87f, .87f) }
            "import" -> { line(.18f, .58f, .18f, .84f); line(.18f, .84f, .82f, .84f); line(.82f, .84f, .82f, .58f); line(.5f, .12f, .5f, .65f); line(.32f, .46f, .5f, .65f); line(.68f, .46f, .5f, .65f) }
            "history" -> { drawCircle(color, radius = w * .36f, style = Stroke(w * .075f)); line(.5f, .27f, .5f, .51f); line(.5f, .51f, .68f, .61f) }
            "organize" -> { line(.15f, .28f, .8f, .28f); line(.62f, .1f, .8f, .28f); line(.8f, .28f, .62f, .46f); line(.85f, .72f, .2f, .72f); line(.2f, .72f, .38f, .54f); line(.2f, .72f, .38f, .9f) }
            else -> { line(.24f, .19f, .76f, .19f); line(.24f, .19f, .24f, .82f); line(.76f, .19f, .76f, .82f); line(.24f, .82f, .76f, .82f); line(.38f, .39f, .62f, .39f); line(.38f, .57f, .62f, .57f) }
        }
    }
}
