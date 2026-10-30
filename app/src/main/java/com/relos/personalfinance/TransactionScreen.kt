package com.relos.personalfinance

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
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
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.AmountSplitRules
import com.relos.personalfinance.data.CustomCategory
import com.relos.personalfinance.data.categoryLabelOf
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.data.SelfTransferProjection
import com.relos.personalfinance.data.SelfTransferRules
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.CapitalTransferRules
import com.relos.personalfinance.data.RefundRecognition
import com.relos.personalfinance.forex.FxConversionResult

import java.math.BigDecimal

/** 手势滚动（用户拖动 + 惯性）才触发统计卡收起/展开；程序化滚动不触发。 */
private fun NestedScrollSource.isUserScroll(): Boolean =
    this == NestedScrollSource.UserInput || this == NestedScrollSource.Fling

/**
 * 顶部统计卡收起/展开的**纯逻辑**状态机（无 Compose/Android 依赖，可直接单测）。
 *
 * v0.8 主路径是**拖动统计卡与交易列表之间的分界线**（见 [SummaryDividerGesture]）；
 * 这里的滚动累计只作辅助：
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

/**
 * v0.8：统计卡与交易列表之间**分界线/把手**的拖拽状态机（纯函数，可直接单测）。
 *
 * 交互契约（用户最新要求）：
 * - **向上拖**（`deltaY < 0`）累计到阈值 -> 收起统计卡；
 * - **向下拖**（`deltaY > 0`）累计到阈值 -> 展开统计卡；
 * - 方向与当前状态不一致（已收起还继续向上拖 / 已展开还继续向下拖）时清零累计，
 *   不会「拖一半反向」误触发；
 * - 阈值按像素传入（界面用 `24.dp`），`thresholdPx <= 0` 时永不触发（防御除零/误配）；
 * - 点击分界线仍可切换（无障碍路径），但**主路径是拖拽**：用户不需要点按钮，
 *   也不需要在列表里滚到顶再下拉。
 */
internal object SummaryDividerGesture {
    /** 分界线把手的高度（dp）：可拖拽区域要足够大，便于手指按住。 */
    const val HANDLE_HEIGHT_DP = 28

    /** 触发折叠/展开的拖拽阈值（dp）。 */
    const val THRESHOLD_DP = 24

    /** 一次拖拽累计的结果：新的累计距离、是否切换了状态。 */
    data class Step(val accumulated: Float, val changed: Boolean)

    /**
     * @param collapsed 当前是否已收起
     * @param accumulated 上一次累计的拖拽距离（像素，正负按本次方向）
     * @param deltaY 本次拖拽的纵向位移（像素；向上为负）
     * @param thresholdPx 触发阈值（像素）
     */
    fun drag(collapsed: Boolean, accumulated: Float, deltaY: Float, thresholdPx: Float): Step {
        if (thresholdPx <= 0f) return Step(0f, false)
        if (deltaY == 0f) return Step(accumulated, false)
        val wantsCollapse = deltaY < 0f
        // 与目标方向不一致（已经收起还要收起 / 已经展开还要展开）-> 清零，不累计。
        if (wantsCollapse == collapsed) return Step(0f, false)
        val total = accumulated + kotlin.math.abs(deltaY)
        return if (total >= thresholdPx) Step(0f, true) else Step(total, false)
    }

    /** 点击分界线（无障碍路径）：直接切换。 */
    fun click(collapsed: Boolean): Boolean = !collapsed

    /** 分界线的无障碍说明：明确「向上拖收起 / 向下拖展开」这条主路径。 */
    fun contentDescription(collapsed: Boolean): String =
        if (collapsed) {
            "统计与交易列表分界线：向下拖动展开统计与筛选（也可点击）"
        } else {
            "统计与交易列表分界线：向上拖动收起统计与筛选（也可点击）"
        }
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
    /** v0.8：从一笔交易快速只看该商户（下推 SQL，与汇总使用同一条件）。 */
    onMerchantFilter: (String) -> Unit = {},
    stats: TransactionSummary? = null,
    statsLoading: Boolean = false,
    excludeSelfTransfers: Boolean = true,
    onExcludeSelfTransfers: (Boolean) -> Unit = {},
    excludeReconciledRefunds: Boolean = false,
    onExcludeReconciledRefunds: (Boolean) -> Unit = {},
    onSelfTransfer: (EventWithProvenance) -> Unit = {},
    summaryMode: SummaryMode = SummaryMode.PERSONAL,
    onSummaryMode: (SummaryMode) -> Unit = {},
    onOrganize: () -> Unit = {},
    fxPanel: FxPanelState? = null,
    fxResult: FxConversionResult? = null,
    onFxOpen: () -> Unit = {},
    onFxClear: () -> Unit = {},
    customCategories: List<CustomCategory> = emptyList(),
    /** v0.9：为账单列表注入的滚动状态，由 MainActivity 提升持有，保证标签页切换与“显示更多”后滚动位置不回到顶部。 */
    listState: LazyListState = rememberLazyListState(),
) {
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var compact by rememberSaveable { mutableStateOf(false) }
    val scrollAccumulator = remember { floatArrayOf(0f) }
    val threshold = with(LocalDensity.current) { 40.dp.toPx() }
    val collapseEnabled = stats != null || statsLoading
    val convertedAmounts = fxResult?.convertedAmountByEvent.orEmpty()
    val displayEvents = if ((filters.sort == TransactionSort.AMOUNT_DESC || filters.sort == TransactionSort.AMOUNT_ASC) && convertedAmounts.isNotEmpty()) {
        val comparator = compareBy<EventWithProvenance> {
            convertedAmounts[it.eventId]?.toBigDecimalOrNull()
                ?: it.amountDecimal.toBigDecimalOrNull()
                ?: java.math.BigDecimal.ZERO
        }
            .thenBy { it.eventId }
        if (filters.sort == TransactionSort.AMOUNT_DESC) feed.visibleEvents.sortedWith(comparator.reversed()) else feed.visibleEvents.sortedWith(comparator)
    } else feed.visibleEvents

    // v0.8 辅助路径：交易列表滚动（主路径是拖动下方的分界线 SummaryDivider）。
    // - 列表向上滚（手指上滑）累计到阈值 -> 统计卡收起为「仅收入/支出」；
    // - 列表已经到顶后继续下拉的剩余距离累计到阈值 -> 恢复完整标题与筛选。
    // 两条路径都只由 LazyColumn 的 nested scroll 触发，用户不需要滚到最顶再点按钮。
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
            Box(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilterMenu(
                        label = when (filters.direction) { "IN" -> "仅收入 +"; "OUT" -> "仅支出 −"; else -> "全部收支" },
                        options = listOf(null to "全部收支", "IN" to "仅收入 +", "OUT" to "仅支出 −"),
                        selected = filters.direction,
                        onSelected = { onFilters(filters.copy(direction = it)) },
                    )
                    Spacer(Modifier.width(8.dp))
                    FilterMenu(
                        label = filters.providerId?.let(::providerText) ?: "全部平台",
                        options = listOf(null to "全部平台") + ProviderKey.entries.map { it.name to it.label },
                        selected = filters.providerId,
                        onSelected = { onFilters(filters.copy(providerId = it)) },
                    )
                    Spacer(Modifier.width(8.dp))
                    FilterMenu(
                        label = filters.categoryId?.let { categoryLabelOf(it, customCategories) } ?: "全部分类",
                        options = listOf(null to "全部分类") + TransactionCategory.entries.map { it.name to it.label } + customCategories.map { it.id to it.label },
                        selected = filters.categoryId,
                        onSelected = { onFilters(filters.copy(categoryId = it)) },
                    )
                    Spacer(Modifier.width(8.dp))
                    // v0.8：本人互转语义（手动 SELF 或朝朝宝转入/转出）的一键过滤入口。
                    ProtoChip(
                        selected = filters.selfTransferOnly,
                        onClick = { onFilters(filters.copy(selfTransferOnly = !filters.selfTransferOnly)) },
                        label = { Text("本人互转", fontSize = 12.sp) },
                        modifier = Modifier
                            .testTag("filter-self-transfer-toggle")
                            .semantics { contentDescription = "只看本人互转（含朝朝宝转入转出）" },
                    )
                    // 给横向筛选条留出末端缓冲，最后一个筛选项不会只露出半个胶囊。
                    Spacer(Modifier.width(12.dp))
                }
            }
            IconButton(onClick = { searchOpen = !searchOpen }, modifier = Modifier.semantics { contentDescription = "搜索交易" }) {
                LedgerIcon("search", MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        AnimatedVisibility(searchOpen || filters.search.isNotEmpty()) {
            ProtoTextField(
                value = filters.search,
                onValueChange = { onFilters(filters.copy(search = it)) },
                placeholder = { Text("搜索商户、商品或备注") },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                singleLine = true,
                trailingIcon = {
                    if (filters.search.isNotEmpty()) TextButton(onClick = { onFilters(filters.copy(search = "")) }) { Text("清除") }
                },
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
            Spacer(Modifier.width(8.dp))
            FilterMenu(
                label = "排序：${filters.sort.label}",
                options = TransactionSort.entries.map { it.name to it.label },
                selected = filters.sort.name,
                onSelected = { value ->
                    value?.let { name -> TransactionSort.entries.firstOrNull { it.name == name } }?.let { onFilters(filters.copy(sort = it)) }
                },
                filled = false,
                modifier = Modifier.testTag("transaction-sort-menu"),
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
        // 所有跳转/筛选条件都在明细页显式显示；尤其是从统计页点分类进入后，
        // 用户无需回统计页即可点分类 chip 右侧的 ✕ 清除。
        if (filters.providerId != null || filters.categoryId != null || filters.month != null ||
            filters.dateFrom != null || filters.dateTo != null ||
            filters.merchant != null || filters.selfTransferOnly || filters.direction != null || excludeReconciledRefunds
        ) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                filters.providerId?.let { providerId ->
                    ProtoChip(
                        selected = true,
                        onClick = { onFilters(filters.copy(providerId = null)) },
                        label = { Text("平台：${providerText(providerId)} ✕") },
                        modifier = Modifier.testTag("filter-chip-provider"),
                    )
                }
                filters.categoryId?.let { categoryId ->
                    ProtoChip(
                        selected = true,
                        onClick = { onFilters(filters.copy(categoryId = null)) },
                        label = { Text("分类：${categoryLabelOf(categoryId, customCategories)} ✕") },
                        modifier = Modifier.testTag("filter-chip-category"),
                    )
                }
                filters.month?.let { month ->
                    ProtoChip(
                        selected = true,
                        onClick = { onFilters(filters.copy(month = null)) },
                        label = { Text("月份：${month.replace("-", "年")}月 ✕") },
                        modifier = Modifier.testTag("filter-chip-month"),
                    )
                }
                if (filters.dateFrom != null || filters.dateTo != null) {
                    val dateLabel = if (filters.dateFrom == filters.dateTo) {
                        filters.dateFrom.orEmpty()
                    } else {
                        "${filters.dateFrom.orEmpty()} 至 ${filters.dateTo.orEmpty()}"
                    }
                    ProtoChip(
                        selected = true,
                        onClick = { onFilters(filters.copy(dateFrom = null, dateTo = null)) },
                        label = { Text("日期：$dateLabel ✕") },
                        modifier = Modifier.testTag("filter-chip-date"),
                    )
                }
                filters.merchant?.let { merchant ->
                    ProtoChip(
                        selected = true,
                        onClick = { onFilters(filters.copy(merchant = null)) },
                        label = { Text("商户：$merchant ✕") },
                        modifier = Modifier.testTag("filter-chip-merchant"),
                    )
                }
                if (filters.selfTransferOnly) {
                    ProtoChip(
                        selected = true,
                        onClick = { onFilters(filters.copy(selfTransferOnly = false)) },
                        label = { Text("只看本人互转 ✕") },
                        modifier = Modifier.testTag("filter-chip-self-transfer"),
                    )
                }
                if (excludeReconciledRefunds) {
                    ProtoChip(
                        selected = true,
                        onClick = { onExcludeReconciledRefunds(false) },
                        label = { Text("排除已匹配退款 ✕") },
                        modifier = Modifier.testTag("filter-chip-reconciled-refund"),
                    )
                }
                filters.direction?.let { direction ->
                    ProtoChip(
                        selected = true,
                        onClick = { onFilters(filters.copy(direction = null)) },
                        label = { Text(if (direction == "IN") "仅收入 ✕" else "仅支出 ✕") },
                        modifier = Modifier.testTag("filter-chip-direction"),
                    )
                }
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
                excludeReconciledRefunds = excludeReconciledRefunds,
                onExcludeReconciledRefundsChange = onExcludeReconciledRefunds,
            )
        }
        // v0.8 主路径：拖动这条分界线收起/展开统计与筛选（向上拖收起、向下拖展开），
        // 列表回到顶部只是辅助路径，不需要再点按钮。
        SummaryDivider(compact = compact, onCompactChange = { compact = it; scrollAccumulator[0] = 0f })
        when {
            feed.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
            }
            displayEvents.isEmpty() -> Column(
                Modifier.fillMaxWidth().weight(1f).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                val hiddenBySelfTransfer = feed.events.isNotEmpty()
                Text(
                    if (hiddenBySelfTransfer) "本人互转已按当前勾选隐藏" else if (filters == TransactionFilters()) "每一笔交易，都有来处" else "没有找到符合条件的交易",
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    if (hiddenBySelfTransfer) "取消统计卡中的“排除本人互转”后，可恢复查看这些明细。" else if (filters == TransactionFilters()) "导入微信、支付宝或银行账单，查看商户和分类。" else "试试其他月份、分类，或换一个搜索词。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(20.dp))
                Button(onClick = when {
                    hiddenBySelfTransfer -> ({ onExcludeSelfTransfers(false) })
                    filters == TransactionFilters() -> onImport
                    else -> ({ onFilters(TransactionFilters()) })
                }) {
                    Text(if (hiddenBySelfTransfer) "显示本人互转" else if (filters == TransactionFilters()) "导入第一份账单" else "清除筛选")
                }
            }
            else -> LazyColumn(
                Modifier.fillMaxSize().testTag("transaction-list"),
                state = listState,
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                // 金额排序必须是整个筛选结果的全局顺序。日期分组只适用于时间排序；
                // 否则会把已经按金额排好的记录重新搬回日期块里，视觉上就变成“每天取一个最大值”。
                if (filters.sort == TransactionSort.TIME_DESC || filters.sort == TransactionSort.TIME_ASC) {
                    displayEvents.groupBy { TransactionPresentation.dayKey(it.occurredAtText) }.forEach { (day, records) ->
                        item(key = "day-$day") {
                            Text(
                                TransactionPresentation.dayLabel(day),
                                Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 12.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        items(records, key = { it.eventId }) { event ->
                            TransactionRow(
                                event = event,
                                onClick = { onEvent(event) },
                                onCategory = { onCategory(event) },
                                onSelfTransfer = { onSelfTransfer(event) },
                                onMerchant = { onMerchantFilter(event.merchant) },
                                summaryMode = summaryMode,
                                customCategories = customCategories,
                                fxResult = fxResult,
                            )
                        }
                    }
                } else {
                    items(displayEvents, key = { it.eventId }) { event ->
                        TransactionRow(
                            event = event,
                            onClick = { onEvent(event) },
                            onCategory = { onCategory(event) },
                            onSelfTransfer = { onSelfTransfer(event) },
                            onMerchant = { onMerchantFilter(event.merchant) },
                            summaryMode = summaryMode,
                            customCategories = customCategories,
                            fxResult = fxResult,
                        )
                    }
                }
                // 分页数量必须使用 SQL 实际加载的原始结果；displayEvents 还会经过本人互转/
                // 已匹配退款的展示层隐藏，拿它和全库 matchingCount 比较会造成数量错位，
                // 继续加载后看起来像没有生效。
                val loadedCount = feed.events.size
                if (loadedCount < feed.matchingCount) {
                    item {
                        TextButton(
                            onClick = onLoadMore,
                            modifier = Modifier.fillMaxWidth().testTag("transactions-load-more"),
                        ) {
                            Text(if (feed.limit < 2_000) "继续加载 · 已加载 $loadedCount / ${feed.matchingCount} 笔" else "已加载前 2000 笔，请按月份或分类缩小范围")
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

/**
 * v0.8：统计卡与交易列表之间的**可拖动分界线/把手**（主路径）。
 *
 * - 向上拖 -> 收起统计卡（[SummaryDividerGesture.drag]）；向下拖 -> 展开；
 * - 点击同样可切换（无障碍路径），说明文字明确「主路径是拖这条分界线」；
 * - `testTag = "summary-divider"`，`contentDescription` 随状态变化，便于无障碍与测试。
 */
@Composable
private fun SummaryDivider(compact: Boolean, onCompactChange: (Boolean) -> Unit) {
    val threshold = with(LocalDensity.current) { SummaryDividerGesture.THRESHOLD_DP.dp.toPx() }
    var accumulated = remember { mutableFloatStateOf(0f) }
    val height = SummaryDividerGesture.HANDLE_HEIGHT_DP.dp
    Box(
        Modifier
            .fillMaxWidth()
            .height(height)
            .background(MaterialTheme.colorScheme.background)
            .testTag("summary-divider")
            .semantics { contentDescription = SummaryDividerGesture.contentDescription(compact) }
            .clickable(role = Role.Button, onClickLabel = if (compact) "展开统计" else "收起统计") {
                accumulated.floatValue = 0f
                onCompactChange(SummaryDividerGesture.click(compact))
            }
            .pointerInput(compact) {
                detectVerticalDragGestures(
                    onDragStart = { accumulated.floatValue = 0f },
                    onDragEnd = { accumulated.floatValue = 0f },
                    onDragCancel = { accumulated.floatValue = 0f },
                ) { change, delta ->
                    val step = SummaryDividerGesture.drag(compact, accumulated.floatValue, delta, threshold)
                    accumulated.floatValue = step.accumulated
                    if (step.changed) {
                        change.consume()
                        accumulated.floatValue = 0f
                        onCompactChange(!compact)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.width(46.dp).height(4.dp).background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp)))
            Text(
                if (compact) "向下拖展开" else "向上拖收起",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Box(Modifier.width(46.dp).height(4.dp).background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp)))
        }
    }
}

@Composable
private fun FilterMenu(label: String, options: List<Pair<String?, String>>, selected: String?, onSelected: (String?) -> Unit, filled: Boolean = true, modifier: Modifier = Modifier) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Box {
        Surface(
            modifier = modifier,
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
private fun TransactionRow(
    event: EventWithProvenance,
    onClick: () -> Unit,
    onCategory: () -> Unit,
    onSelfTransfer: () -> Unit,
    onMerchant: () -> Unit,
    summaryMode: SummaryMode,
    customCategories: List<CustomCategory> = emptyList(),
    fxResult: FxConversionResult? = null,
) {
    val category = TransactionCategory.fromId(event.effectiveCategory)
    val categoryLabel = categoryLabelOf(event.effectiveCategory, customCategories)
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CategoryAvatar(category)
                Spacer(Modifier.width(13.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    // v0.8：点商户名即可「只看该商户」（下推 SQL，可与来源/分类/月份/搜索叠加）。
                    val merchant = event.merchant.trim()
                    Text(
                        TransactionPresentation.title(event),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (merchant.isEmpty()) Modifier else Modifier
                            .clickable(role = Role.Button, onClickLabel = "只看该商户", onClick = onMerchant)
                            .semantics { contentDescription = "只看商户 $merchant" }
                            .testTag("merchant-filter:${event.eventId}"),
                    )
                    val subtitle = TransactionPresentation.subtitle(event)
                    val capital = summaryMode == SummaryMode.PERSONAL && !RefundRecognition.isRefund(event) && CapitalTransferRules.isCapitalTransfer(event)
                    Text(if (capital) "资金划转 · $subtitle" else subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(TransactionPresentation.shortTime(event.occurredAtText), Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            categoryLabel,
                            Modifier.background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(6.dp))
                                .clickable(role = Role.Button, onClickLabel = "修改分类", onClick = onCategory)
                                .semantics { contentDescription = "修改${TransactionPresentation.title(event)}的分类，当前$categoryLabel" }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            fontSize = 10.sp, color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.widthIn(max = 142.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        if (summaryMode == SummaryMode.PERSONAL) TransactionPresentation.displayAmount(event) else TransactionPresentation.amount(event), fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                            color = if (TransactionPresentation.effectiveDirection(event) == "IN") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    fxResult?.convertedAmountByEvent?.get(event.eventId)?.let { equivalent ->
                        Text(
                            "≈ ${TransactionPresentation.currencyAmount(equivalent, fxResult.targetCurrency)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                        )
                    }
                    TransactionPresentation.refundLabel(event, summaryMode)?.let { label ->
                        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 2)
                    }
                    // v0.8：朝朝宝转入/转出带上自动 SELF 语义（只在读取时投影，未改写 event_transfers）。
                    val selfStatus = SelfTransferProjection.of(event)
                    val hasTransferBadge = selfStatus.isSelf || SelfTransferRules.suggestion(event) != null
                    Text(
                            when {
                                selfStatus.manual == com.relos.personalfinance.data.SelfTransferDecision.SELF -> "本人互转 ✓"
                                selfStatus.isAutomaticOnly -> "本人互转 ✓"
                                hasTransferBadge -> "疑似本人互转 ›"
                                else -> "标记自己转账 ›"
                            },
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
internal fun TransactionDetailsSheet(
    event: EventWithProvenance,
    onDismiss: () -> Unit,
    onEditCategory: () -> Unit,
    onEditSelfTransfer: () -> Unit = {},
    onReconcile: () -> Unit = {},
    explanation: RecordExplanationState? = null,
    /** v0.8：只看该商户（商户为空时不显示按钮）。 */
    onMerchantFilter: (() -> Unit)? = null,
    customCategories: List<CustomCategory> = emptyList(),
    /** v0.6 多分类金额拆分：已保存的拆分项（空 = 未拆分）。 */
    existingSplits: List<EventAmountSplitEntity> = emptyList(),
    /** v0.6 打开分类拆分编辑（为空时只在存在拆分项时提示、不提供入口）。 */
    onEditSplit: (() -> Unit)? = null,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            CategoryAvatar(TransactionCategory.fromId(event.effectiveCategory), Modifier.align(Alignment.CenterHorizontally))
            Text(TransactionPresentation.title(event), Modifier.align(Alignment.CenterHorizontally), style = MaterialTheme.typography.titleLarge)
            Text(TransactionPresentation.amount(event), Modifier.align(Alignment.CenterHorizontally), fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
            Text(event.status, Modifier.align(Alignment.CenterHorizontally), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            PButtonPrimary(onClick = onEditSelfTransfer, modifier = Modifier.fillMaxWidth()) { Text(if (event.selfTransferDecision == "SELF") "修改自己转账标记" else "标记自己转账（本人互转）") }
            TransactionPresentation.refundLabel(event)?.let { Text(it, Modifier.align(Alignment.CenterHorizontally), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
            event.netExpenseDecimal?.let { DetailLine("净支出", TransactionPresentation.currencyAmount(it, event.currency)) }
            if (event.refundParentEventId != null) {
                PButtonPrimary(onClick = onReconcile, modifier = Modifier.fillMaxWidth()) {
                    Text("查看对应原付款与退款")
                }
            } else if (event.refundTotalDecimal != "0.00") {
                PButtonPrimary(onClick = onReconcile, modifier = Modifier.fillMaxWidth()) {
                    Text("查看对应退款明细")
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (explanation?.eventId == event.eventId) {
                Text(if (explanation.loading) "正在核对记录说明…" else explanation.value?.title ?: "记录说明", style = MaterialTheme.typography.titleSmall)
                explanation.value?.reasons?.forEach { reason -> Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            CapitalTransferRules.reason(event)?.let { reason -> Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
            OutlinedButton(onClick = onReconcile, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) { Text("交易整理 · 跨来源与退款") }
            DetailLine("分类", categoryLabelOf(event.effectiveCategory, customCategories), onClick = onEditCategory)
            if (existingSplits.isNotEmpty() || onEditSplit != null) {
                val splitSummary = existingSplits.takeIf { it.isNotEmpty() }?.joinToString("、") { part ->
                    "${categoryLabelOf(part.categoryId, customCategories)} ${AmountSplitRules.format(AmountSplitRules.parse(part.amountDecimal) ?: BigDecimal.ZERO)}"
                }
                DetailLine(
                    "分类拆分",
                    if (splitSummary != null) splitSummary else "点击拆分到多个分类",
                    onClick = onEditSplit,
                )
            }
            DetailLine("分类来源", when (event.effectiveCategoryOrigin) { "MANUAL" -> "手动设置"; "BILL" -> "账单提供"; "RULE" -> "本地规则建议，可修改"; else -> "尚未分类" })
            DetailLine("本人互转标记", when (event.selfTransferDecision) {
                "SELF" -> "已确认为本人账户互转"
                "NOT_SELF" -> "已确认为非本人互转"
                else -> SelfTransferProjection.of(event).let { status ->
                    if (status.isSelf) "本人互转" else status.label
                } ?: if (SelfTransferRules.suggestion(event) != null) "疑似本人互转，待你确认" else "未标记，点击设置"
            }, onClick = onEditSelfTransfer)
            DetailLine("交易时间", event.occurredAtText)
            DetailLine("平台", TransactionPresentation.sourceLabel(event))
            if (event.merchant.isNotBlank()) DetailLine("交易对方", event.merchant)
            if (event.product.isNotBlank()) DetailLine("商品或用途", event.product)
            if (event.note.isNotBlank()) DetailLine("备注", event.note)
            if (event.paymentMethod.isNotBlank()) DetailLine("支付方式", event.paymentMethod)
            if (event.transactionType.isNotBlank()) DetailLine("交易类型", event.transactionType)
            if (event.sourceCategory.isNotBlank()) DetailLine("账单分类", event.sourceCategory)
            if (onMerchantFilter != null && event.merchant.isNotBlank()) {
                PButtonPrimary(
                    onClick = onMerchantFilter,
                    modifier = Modifier.fillMaxWidth().testTag("detail-merchant-filter"),
                ) { Text("只看该商户（${event.merchant}）") }
            }
            if (event.quality == DataQuality.NEEDS_REVIEW.name) {
                Text("原始复核标记保留。若为退款，可先确认退款与付款关系；修改用途分类不会改变原始收支或自动删除记录。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            }
            PButtonPrimary(onClick = onEditCategory, modifier = Modifier.fillMaxWidth()) { Text("修改分类标签") }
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
internal fun CategoryPickerSheet(
    event: EventWithProvenance,
    onDismiss: () -> Unit,
    onSelfTransfer: (() -> Unit)? = null,
    onSelectForMerchant: ((TransactionCategory?) -> Unit)? = null,
    onSelectForCategory: ((TransactionCategory, TransactionCategory?) -> Unit)? = null,
    customCategories: List<CustomCategory> = emptyList(),
    onSelectCustom: ((String?) -> Unit)? = null,
    onSelectForMerchantCustom: ((String?) -> Unit)? = null,
    onSelectForCategoryCustom: ((String, String?) -> Unit)? = null,
    onCreateCustomCategory: ((String) -> CustomCategory?)? = null,
    onSelect: (TransactionCategory?) -> Unit,
) {
    var applyScope by rememberSaveable(event.eventId) { mutableStateOf("CURRENT") }
    var pendingSelection by rememberSaveable(event.eventId) { mutableStateOf<String?>(null) }
    var bulkDialogOpen by rememberSaveable(event.eventId) { mutableStateOf(false) }
    var customDialogOpen by rememberSaveable(event.eventId) { mutableStateOf(false) }
    var customDraft by rememberSaveable(event.eventId) { mutableStateOf("") }
    fun commitSelection(requestedSelection: String? = null) {
        val selection = requestedSelection ?: pendingSelection ?: return
        val category = selection.takeIf { it.isNotEmpty() }?.let { TransactionCategory.fromId(it) }
        val custom = selection.takeIf { it.isNotEmpty() }?.let { id -> customCategories.firstOrNull { it.id == id } }
        var applied = false
        if (applyScope == "CATEGORY" && event.effectiveCategory.isNotBlank()) {
            val sourceIsCustom = customCategories.any { it.id == event.effectiveCategory }
            if (sourceIsCustom && onSelectForCategoryCustom != null) {
                onSelectForCategoryCustom(event.effectiveCategory, selection.takeIf { it.isNotEmpty() })
                applied = true
            } else if (onSelectForCategory != null) {
                onSelectForCategory(TransactionCategory.fromId(event.effectiveCategory), category)
                applied = true
            }
        }
        if (applyScope == "MERCHANT" && event.merchant.trim().isNotEmpty()) {
            if (custom != null && onSelectForMerchantCustom != null) {
                onSelectForMerchantCustom(custom.id)
                applied = true
            } else if (onSelectForMerchant != null) {
                onSelectForMerchant(category)
                applied = true
            }
        }
        if (!applied) {
            if (custom != null) onSelectCustom?.invoke(custom.id) else onSelect(category)
        }
        bulkDialogOpen = false
        pendingSelection = null
    }
    fun requestSelection(categoryId: String) {
        if (applyScope == "CURRENT") {
            commitSelection(categoryId)
        } else {
            pendingSelection = categoryId
            bulkDialogOpen = true
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().heightIn(max = 720.dp).verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
            Text("修改分类", style = MaterialTheme.typography.titleLarge)
            onSelfTransfer?.let { onMark ->
                OutlinedButton(onClick = onMark, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) { Text("自己转账：设置统计标记") }
            }
            Text(TransactionPresentation.title(event), Modifier.padding(top = 4.dp, bottom = 20.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            EditScopeSelector(
                scope = applyScope,
                onScope = { applyScope = it; pendingSelection = null; bulkDialogOpen = false },
                merchant = event.merchant.trim().takeIf { it.isNotEmpty() },
                category = event.effectiveCategory.takeIf { it.isNotBlank() }?.let { categoryLabelOf(it, customCategories) },
                enabledMerchant = onSelectForMerchant != null,
                enabledCategory = onSelectForCategory != null,
            )
            LazyVerticalGrid(columns = GridCells.Fixed(3), modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(TransactionCategory.entries) { category ->
                    val selected = category.name == event.effectiveCategory
                    Surface(onClick = { requestSelection(category.name) }, shape = RoundedCornerShape(14.dp), color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant) {
                        Text(category.label + if (selected) " ✓" else "", Modifier.padding(vertical = 16.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = MaterialTheme.typography.bodyMedium, color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
                    }
                }
                items(customCategories) { category ->
                    val selected = category.id == event.effectiveCategory
                    Surface(onClick = { requestSelection(category.id) }, shape = RoundedCornerShape(14.dp), color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant) {
                        Text(category.label + if (selected) " ✓" else "", Modifier.padding(vertical = 16.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = MaterialTheme.typography.bodyMedium, color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (onCreateCustomCategory != null) {
                OutlinedButton(onClick = { customDraft = ""; customDialogOpen = true }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp), shape = RoundedCornerShape(14.dp)) { Text("＋ 新增自定义标签") }
            }
            TextButton(onClick = { requestSelection("") }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) { Text("恢复账单 / 自动分类") }
            Text("手动分类只修改用途标签，原始账单和金额保持不变。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (customDialogOpen && onCreateCustomCategory != null) {
        AlertDialog(
            onDismissRequest = { customDialogOpen = false },
            title = { Text("新增自定义标签") },
            text = {
                ProtoTextField(
                    value = customDraft,
                    onValueChange = { customDraft = it.take(30) },
                    label = { Text("标签名称") },
                    placeholder = { Text("例如：宠物、旅行、订阅") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onCreateCustomCategory(customDraft)?.let { created ->
                        customDialogOpen = false
                        requestSelection(created.id)
                    }
                }, enabled = customDraft.trim().isNotEmpty()) { Text("保存并应用") }
            },
            dismissButton = { TextButton(onClick = { customDialogOpen = false }) { Text("取消") } },
        )
    }
    if (bulkDialogOpen && pendingSelection != null) {
        val selectedLabel = pendingSelection.orEmpty().takeIf { it.isNotEmpty() }?.let { id -> categoryLabelOf(id, customCategories) } ?: "账单 / 自动分类"
        AlertDialog(
            onDismissRequest = { bulkDialogOpen = false; pendingSelection = null },
            title = { Text("应用范围") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("已选择「$selectedLabel」。将按“${if (applyScope == "MERCHANT") "同商户全部交易" else "当前分类全部交易"}”执行，保存前会再次确认。")
                }
            },
            confirmButton = { TextButton(onClick = ::commitSelection) { Text("应用") } },
            dismissButton = { TextButton(onClick = { bulkDialogOpen = false; pendingSelection = null }) { Text("取消") } },
        )
    }
}

@Composable
internal fun EditScopeSelector(
    scope: String,
    onScope: (String) -> Unit,
    merchant: String?,
    category: String?,
    enabledMerchant: Boolean,
    enabledCategory: Boolean,
) {
    var expanded by remember { mutableStateOf(false) }
    val options = buildList {
        add("CURRENT" to "仅当前交易")
        if (enabledMerchant && merchant != null) add("MERCHANT" to "同商户全部交易 · $merchant")
        if (enabledCategory && category != null) add("CATEGORY" to "当前分类全部交易 · $category")
    }
    val label = options.firstOrNull { it.first == scope }?.second ?: options.first().second
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("应用范围 · Apply for", style = MaterialTheme.typography.labelMedium)
        Box {
            OutlinedButton(
                onClick = {
                    // 仅存在一个批量目标时，保留旧版“一次点击进入批量范围”的快捷路径；
                    // 同时存在多个目标时使用明确的下拉选择。
                    if (enabledMerchant && !enabledCategory && scope == "CURRENT") onScope("MERCHANT") else expanded = true
                },
                modifier = Modifier.fillMaxWidth()
                    .testTag(if (enabledMerchant) "bulk-merchant-category" else "bulk-category-category"),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("⌄")
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { (id, text) ->
                    DropdownMenuItem(
                        text = { Text(text, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        onClick = { expanded = false; onScope(id) },
                    )
                }
            }
        }
        Text(
            if (scope == "CURRENT") "默认只修改当前交易；批量范围会在选择分类后再次确认。"
            else "批量操作仅作用于上述范围，原始金额与账单记录保持不变。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** v0.6 一笔交易在草稿中的一行拆分项。 */
private data class SplitDraft(
    val key: Int,
    val categoryId: String,
    val amountText: String,
    val note: String = "",
) {
    fun withCategory(id: String) = copy(categoryId = id)
    fun withAmount(text: String) = copy(amountText = text)
}

/** v0.6 单行拆分项：分类下拉 + 金额输入 + 删除。 */
@Composable
private fun SplitRow(
    index: Int,
    draft: SplitDraft,
    customCategories: List<CustomCategory>,
    onCategory: (String) -> Unit,
    onAmount: (String) -> Unit,
    onRemove: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        var menuOpen by remember(draft.key) { mutableStateOf(false) }
        Box {
            Surface(
                onClick = { menuOpen = true },
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        categoryLabelOf(draft.categoryId, customCategories),
                        Modifier.padding(vertical = 12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                    )
                    Text("  ⌄", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                TransactionCategory.entries.forEach { category ->
                    DropdownMenuItem(
                        text = { Text(category.label) },
                        onClick = { menuOpen = false; onCategory(category.name) },
                    )
                }
                customCategories.forEach { custom ->
                    DropdownMenuItem(
                        text = { Text(custom.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = { menuOpen = false; onCategory(custom.id) },
                    )
                }
            }
        }
        ProtoTextField(
            value = draft.amountText,
            onValueChange = onAmount,
            modifier = Modifier.weight(1f).testTag("split-amount-$index"),
            singleLine = true,
            label = { Text("金额") },
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal),
        )
        IconButton(onClick = onRemove) { Text("✕", color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/**
 * v0.6 多分类金额拆分编辑：把一整笔金额分配到多个分类。
 * 约束：金额守恒（各分类合计必须等于原金额）、分类不重复、≥2 个分类才算拆分
 * （单分类=恢复整笔，走 onRestoreWhole 显式确认）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TransactionSplitSheet(
    event: EventWithProvenance,
    existingSplits: List<EventAmountSplitEntity>,
    customCategories: List<CustomCategory>,
    saving: Boolean,
    onDismiss: () -> Unit,
    onSave: (List<EventAmountSplitEntity>) -> Unit,
    onRestoreWhole: () -> Unit,
) {
    val total = AmountSplitRules.parse(event.amountDecimal)?.abs()
    val drafts = remember(event.eventId) { mutableStateListOf<SplitDraft>() }
    var dirty by remember(event.eventId) { mutableStateOf(false) }
    var nextKey by remember(event.eventId) { mutableIntStateOf(0) }
    LaunchedEffect(event.eventId, existingSplits) {
        // 仅在用户尚未改动草稿时按最新已存拆分重置一排；已编辑则保留用户的输入。
        if (dirty) return@LaunchedEffect
        drafts.clear()
        if (existingSplits.isNotEmpty()) {
            existingSplits.sortedBy { it.position }.forEach { split ->
                drafts.add(SplitDraft(nextKey++, split.categoryId, split.amountDecimal, split.note))
            }
        } else {
            // 单分类：预选当前分类为第一行，金额留空，剩余=全款。
            drafts.add(SplitDraft(nextKey++, event.effectiveCategory.takeIf { it.isNotBlank() } ?: TransactionCategory.UNCATEGORIZED.name, ""))
        }
    }

    var restoreDialog by remember(event.eventId) { mutableStateOf(false) }

    val allocated = drafts.mapNotNull { AmountSplitRules.parse(it.amountText) }.fold(BigDecimal.ZERO) { acc, v -> acc.add(v) }
    val remaining = total?.subtract(allocated)

    val canSave = run {
        // BigDecimal.equals 比较数值和 scale；例如 32.00 - (20.00 + 12.00)
        // 得到 0.00，与 BigDecimal.ZERO 并不 equals，导致金额已守恒时按钮仍被禁用。
        if (total == null || remaining == null || remaining.signum() != 0) return@run false
        val cats = drafts.map { it.categoryId.trim() }
        val distinct = cats.filter { it.isNotEmpty() }.distinct()
        if (distinct.size < 2) return@run false
        if (cats.any { it.isBlank() }) return@run false
        if (cats.distinct().size != cats.size) return@run false
        if (drafts.any { draft ->
                val a = AmountSplitRules.parse(draft.amountText)
                a == null || a.signum() <= 0
            }) return@run false
        true
    }

    // v0.11 未保存拆分草稿退出确认（任务书 NAV-06 / §4）：只要草稿被改动过，
    // 无论用滑下、放弃按钮或系统返回关闭，都先弹出「放弃未保存的拆分？」确认，
    // 只有确认放弃或根本没有改动时才真正关闭。
    var discardConfirm by remember(event.eventId) { mutableStateOf(false) }
    fun requestDismiss() {
        if (dirty) discardConfirm = true else onDismiss()
    }

    ModalBottomSheet(onDismissRequest = ::requestDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().heightIn(max = 720.dp).verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("分类拆分", style = MaterialTheme.typography.titleLarge)
                    Text(TransactionPresentation.title(event), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(
                    "总额 ${AmountSplitRules.format(total ?: BigDecimal.ZERO)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (total == null || total.signum() <= 0) {
                Text("该笔交易金额无法解析，无法拆分。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }

            drafts.forEachIndexed { index, draft ->
                SplitRow(
                    index = index,
                    draft = draft,
                    customCategories = customCategories,
                    onCategory = { id -> dirty = true; drafts[index] = drafts[index].withCategory(id) },
                    onAmount = { text -> dirty = true; drafts[index] = drafts[index].withAmount(text.filter { c -> c.isDigit() || c == '.' }.take(14)) },
                    onRemove = { dirty = true; drafts.removeAt(index) },
                )
            }

            TextButton(
                onClick = { dirty = true; drafts.add(SplitDraft(nextKey++, "", "")) },
                enabled = drafts.size < TransactionCategory.entries.size + customCategories.size,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("＋ 添加分类") }

            val remainingColor = when {
                remaining == null -> MaterialTheme.colorScheme.onSurfaceVariant
                remaining.signum() < 0 -> MaterialTheme.colorScheme.error
                remaining.signum() > 0 -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Text(
                when {
                    remaining == null -> "原金额无法解析"
                    remaining.signum() > 0 -> "剩余待分配 ${AmountSplitRules.format(remaining)}"
                    remaining.signum() < 0 -> "已超出原金额 ${AmountSplitRules.format(remaining.abs())}"
                    else -> "已分配完成，金额合计 = 原金额"
                },
                modifier = Modifier.fillMaxWidth().testTag("split-remaining"),
                style = MaterialTheme.typography.bodySmall,
                color = remainingColor,
            )

            PButtonPrimary(
                onClick = {
                    onSave(
                        drafts.mapIndexed { index, draft ->
                            EventAmountSplitEntity(
                                splitId = "",
                                eventId = event.eventId,
                                categoryId = draft.categoryId.trim(),
                                amountDecimal = AmountSplitRules.format(AmountSplitRules.parse(draft.amountText) ?: BigDecimal.ZERO),
                                note = draft.note,
                                position = index,
                                updatedAtEpochMs = System.currentTimeMillis(),
                            )
                        },
                    )
                    onDismiss()
                },
                enabled = canSave && !saving,
                modifier = Modifier.fillMaxWidth().testTag("split-save"),
            ) { Text(if (saving) "正在保存…" else "完成拆分") }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PButtonSecondary(
                    onClick = { restoreDialog = true },
                    enabled = !saving,
                    modifier = Modifier.weight(1f),
                ) { Text("恢复整笔单分类") }
                TextButton(onClick = ::requestDismiss, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) { Text("放弃", color = MaterialTheme.colorScheme.primary) }
            }
            Text("拆分只用于分类统计展示，原始账单/金额/记录保持不变。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    if (restoreDialog) {
        AlertDialog(
            onDismissRequest = { restoreDialog = false },
            title = { Text("恢复整笔单分类") },
            text = { Text("将清除这笔交易的全部分类拆分，恢复到单分类统计。此操作不会改变原始账单或金额。") },
            confirmButton = {
                TextButton(onClick = {
                    restoreDialog = false
                    onRestoreWhole()
                    onDismiss()
                }) { Text("恢复") }
            },
            dismissButton = { TextButton(onClick = { restoreDialog = false }) { Text("取消") } },
        )
    }

    if (discardConfirm) {
        AlertDialog(
            onDismissRequest = { discardConfirm = false },
            title = { Text("放弃未保存的拆分？") },
            text = { Text("当前金额分配草稿尚未保存，关闭将丢弃这些改动。原始账单与已保存的分类拆分不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    discardConfirm = false
                    onDismiss()
                }) { Text("放弃修改") }
            },
            dismissButton = {
                TextButton(onClick = { discardConfirm = false }) { Text("继续编辑") }
            },
        )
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
            // v0.8 统计 tab：三根高低不同的柱子（自绘，不引入图标依赖）。
            "stats" -> {
                line(.14f, .84f, .86f, .84f)
                line(.28f, .84f, .28f, .52f); line(.5f, .84f, .5f, .26f); line(.72f, .84f, .72f, .64f)
            }
            else -> { line(.24f, .19f, .76f, .19f); line(.24f, .19f, .24f, .82f); line(.76f, .19f, .76f, .82f); line(.24f, .82f, .76f, .82f); line(.38f, .39f, .62f, .39f); line(.38f, .57f, .62f, .57f) }
        }
    }
}
