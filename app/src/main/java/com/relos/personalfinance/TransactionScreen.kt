package com.relos.personalfinance

import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.VerticalDivider
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.AmountSplitPart
import com.relos.personalfinance.data.AmountSplitRules
import com.relos.personalfinance.data.CustomCategory
import com.relos.personalfinance.data.CategoryBulkPreview
import com.relos.personalfinance.data.EditResult
import com.relos.personalfinance.data.categoryLabelOf
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.HiddenVisibility
import com.relos.personalfinance.data.LedgerViewOptions
import com.relos.personalfinance.data.RefundVisibility
import com.relos.personalfinance.data.RefundBreakdown
import com.relos.personalfinance.data.SelfTransferVisibility
import com.relos.personalfinance.data.ValidityVisibility
import com.relos.personalfinance.data.InvalidTransactionRules
import com.relos.personalfinance.data.InvalidTransactionDecision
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

@OptIn(ExperimentalLayoutApi::class)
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
    /**
     * 旧布尔入口（**只读**兼容，默认关闭）。
     *
     * v0.13 起显示规则只由 [viewOptions] 决定，这两个布尔仅在没有传入 viewOptions 的老调用点
     * 上折算成 HIDE / NET_FOLD 用于显示；界面切换**不会**再回调它们（否则「仅看 / 仅退款」
     * 会被 false 覆盖成「全部 / 原始行」，见用户反馈的两个 bug）。默认值必须是 false：
     * 若默认 true，任何只传默认参数的调用方都会平白无故进入「排除本人互转」。
     * v0.14（规格 §2.2）：对应的 `onExcludeSelfTransfers` / `onExcludeReconciledRefunds`
     * 写回调**已删除** —— 业务写操作只能走 [onViewOptions]，留着空回调只会让「点了没反应」复发。
     */
    excludeSelfTransfers: Boolean = false,
    excludeReconciledRefunds: Boolean = false,
    onSelfTransfer: (EventWithProvenance) -> Unit = {},
    summaryMode: SummaryMode = SummaryMode.PERSONAL,
    onSummaryMode: (SummaryMode) -> Unit = {},
    onOrganize: () -> Unit = {},
    fxPanel: FxPanelState? = null,
    fxResult: FxConversionResult? = null,
    onFxOpen: () -> Unit = {},
    onFxClear: () -> Unit = {},
    customCategories: List<CustomCategory> = emptyList(),
    onDismissEnrichment: () -> Unit = {},
    /** v0.9：为账单列表注入的滚动状态，由 MainActivity 提升持有，保证标签页切换与“显示更多”后滚动位置不回到顶部。 */
    listState: LazyListState = rememberLazyListState(),
    /**
     * v0.13（审计 P0-01 / P0-02 / §9.1）：交易可见性只有**一个**来源。
     *
     * 列表、笔数、汇总、统计全部由它派生的 SQL 谓词决定；界面不再持有第二个
     * 「仅看本人互转 / 排除本人互转 / 排除已匹配退款」布尔，因此不可能出现
     * 「只看 A 又同时排除 A」这种结果必然为空的自相矛盾状态。
     */
    viewOptions: LedgerViewOptions,
    onViewOptions: (LedgerViewOptions) -> Unit,
    /** 后台修复/复查诊断详情：首屏只显示一行摘要，详情按需展开（审计 L-09 / L-04）。 */
    diagnosticDetail: String? = null,
    /** v0.13.2：金额守恒的多分类拆分；交易行据此显示多个分类标签而不是原始分类。 */
    splitsByEvent: Map<String, List<AmountSplitPart>> = emptyMap(),
) {
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var beforeSearch by rememberSaveable { mutableStateOf<Int?>(null) }
    var beforeSearchOffset by rememberSaveable { mutableStateOf(0) }
    LaunchedEffect(filters.search, feed.loading, feed.events.size) {
        if (filters.search.isBlank() && !feed.loading && feed.events.isNotEmpty()) {
            beforeSearch?.let { listState.scrollToItem(it, beforeSearchOffset) }
            beforeSearch = null
        }
    }
    var compact by rememberSaveable { mutableStateOf(false) }
    // 低频的三态显示规则默认收起，让首页先呈现汇总、筛选和交易本身；
    // 原有规则入口和 testTag 保留在展开区域内，不改变任何口径。
    var displayRulesOpen by rememberSaveable { mutableStateOf(false) }
    // 高频筛选保持在首行，分类、排序和日期等低频条件放进明确的抽屉，避免
    // 横向滚动把用户最常用的月份入口藏在屏幕外。
    var moreFiltersOpen by rememberSaveable { mutableStateOf(false) }
    val scrollAccumulator = remember { floatArrayOf(0f) }
    val threshold = with(LocalDensity.current) { 40.dp.toPx() }
    val collapseEnabled = stats != null || statsLoading
    val convertedAmounts = fxResult?.convertedAmountByEvent.orEmpty()
    val displayEvents = remember(feed.visibleEvents, filters.sort, convertedAmounts) {
        if ((filters.sort == TransactionSort.AMOUNT_DESC || filters.sort == TransactionSort.AMOUNT_ASC) && convertedAmounts.isNotEmpty()) {
            val keyed = feed.visibleEvents.map { event ->
                val amount = convertedAmounts[event.eventId]?.toBigDecimalOrNull()
                    ?: event.amountDecimal.toBigDecimalOrNull()
                    ?: java.math.BigDecimal.ZERO
                event to amount
            }
            val desc = filters.sort == TransactionSort.AMOUNT_DESC
            keyed.sortedWith { left, right ->
                val cmp = left.second.compareTo(right.second)
                if (cmp != 0) {
                    if (desc) -cmp else cmp
                } else {
                    val idCmp = left.first.eventId.compareTo(right.first.eventId)
                    if (desc) -idCmp else idCmp
                }
            }.map { it.first }
        } else {
            feed.visibleEvents
        }
    }
    // 外部（统计页下钻、旧调用点）仍可能用 filters.selfTransferOnly / excludeSelfTransfers
    // 这些旧布尔表达同一件事，这里统一折算成显示规则，界面永远只有一组三态开关（审计 P0-01 / P0-02）。
    val displayedOptions = viewOptions
        .let { if (filters.selfTransferOnly) it.withSelfTransfer(SelfTransferVisibility.ONLY) else it }
        .let { if (excludeSelfTransfers && it.selfTransfer == SelfTransferVisibility.ALL) it.withSelfTransfer(SelfTransferVisibility.HIDE) else it }
        .let { if (excludeReconciledRefunds && it.refund == RefundVisibility.RAW_ALL) it.withRefund(RefundVisibility.NET_FOLD) else it }
    // 显示规则隐藏的条数：SQL 判定 + 自定义规则补充扣除（审计 P0-10 / P0-01）。
    val hiddenByDisplayRule = (feed.allMatchingCount - feed.matchingCount).coerceAtLeast(0) + feed.customRuleHiddenCount
    // 审计 P0-01：切换显示规则只改「一个」来源（viewOptions）。
    // 这里**绝对不能**再用旧布尔回调（onExcludeSelfTransfers / onExcludeReconciledRefunds，已删除）
    // 这类回调去「顺手同步」，因为它们无法表达第三个状态：
    // 选「仅看 / 仅退款」后回调会把 false 解释成「显示全部 / 原始行」，刚选的三态立刻被冲掉
    // （用户反馈的两个 bug 都源于此）。旧布尔参数因此只作为「只读兼容入口」保留。
    fun applySelfTransfer(next: SelfTransferVisibility) {
        onViewOptions(displayedOptions.withSelfTransfer(next))
        val only = next == SelfTransferVisibility.ONLY
        if (filters.selfTransferOnly != only) onFilters(filters.copy(selfTransferOnly = only))
    }
    fun applyRefundVisibility(next: RefundVisibility) {
        onViewOptions(displayedOptions.withRefund(next))
    }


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
    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
    val expandedHeaderLimit = maxHeight * 0.42f
    val wrapLedgerTools = maxWidth < 360.dp || LocalDensity.current.fontScale >= 1.25f
    Column(Modifier.fillMaxSize()) {
        AnimatedVisibility(!compact) {
        Column(
            Modifier.heightIn(max = expandedHeaderLimit).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
        // ── 段 1：标题 + 主任务（导入账单）与紧凑次操作（交易整理）
        // 审计 §1：底部「整理」已是主导航，页头不再用同权重按钮抢占第一屏；
        // 「导入账单」保留为唯一显式主任务，并与次操作在视觉层级上明显区分。
        val hasLedgerData = feed.months.isNotEmpty() || feed.allMatchingCount > 0 || feed.events.isNotEmpty()
        LedgerHeader(
            "账单",
            Modifier.padding(start = LedgerGutter, end = LedgerGutter, top = LedgerTopInset),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onOrganize, contentPadding = PaddingValues(horizontal = 6.dp)) {
                        Text("整理", style = MaterialTheme.typography.labelMedium)
                }
                IconButton(
                    onClick = {
                        if (searchOpen || filters.search.isNotEmpty()) {
                            searchOpen = false
                            if (filters.search.isNotEmpty()) onFilters(filters.copy(search = ""))
                        } else {
                            searchOpen = true
                        }
                    },
                    modifier = Modifier.semantics { contentDescription = "搜索交易" },
                ) {
                    LedgerIcon(LedgerGlyph.Search, MaterialTheme.colorScheme.onSurface)
                }
                PButtonSmall(
                    onClick = onImport,
                    modifier = Modifier.testTag("transaction-import"),
                ) { Text(if (hasLedgerData || wrapLedgerTools) "导入" else "导入账单") }
            }
        }
        // ── 段 2：常用筛选。首项始终完整可见（审计 §1 / L-03），结果数移到列表上方单独一行。
        Surface(
            Modifier.fillMaxWidth().padding(horizontal = LedgerGutter),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ProtoFilterMenu(
                    modifier = Modifier.weight(1f), inGroup = true,
                    label = filters.month?.replace("-", "年")?.plus("月") ?: "全部月份",
                    options = listOf(null to "全部月份") + feed.months.map { it to it.replace("-", "年") + "月" },
                    selected = filters.month,
                    onSelected = { onFilters(filters.copy(month = it)) },
                )
                VerticalDivider(Modifier.height(18.dp), color = MaterialTheme.colorScheme.outlineVariant)
                ProtoFilterMenu(
                    modifier = Modifier.weight(1f), inGroup = true,
                    label = when (filters.direction) { "IN" -> "仅收入 +"; "OUT" -> "仅支出 −"; else -> "全部收支" },
                    options = listOf(null to "全部收支", "IN" to "仅收入 +", "OUT" to "仅支出 −"),
                    selected = filters.direction,
                    onSelected = { onFilters(filters.copy(direction = it)) },
                )
                VerticalDivider(Modifier.height(18.dp), color = MaterialTheme.colorScheme.outlineVariant)
                ProtoFilterMenu(
                    modifier = Modifier.weight(1f), inGroup = true,
                    label = filters.providerId?.let(::providerText) ?: "全部平台",
                    options = listOf(null to "全部平台") + ProviderKey.entries.map { it.name to it.label },
                    selected = filters.providerId,
                    onSelected = { onFilters(filters.copy(providerId = it)) },
                )
            }
        }
        AnimatedVisibility(searchOpen || filters.search.isNotEmpty()) {
            ProtoTextField(
                value = filters.search,
                    onValueChange = {
                        if (filters.search.isBlank() && it.isNotBlank()) {
                            beforeSearch = listState.firstVisibleItemIndex
                            beforeSearchOffset = listState.firstVisibleItemScrollOffset
                        }
                        onFilters(filters.copy(search = it))
                    },
                placeholder = { Text("搜索商户、商品、备注或金额") },
                modifier = Modifier.fillMaxWidth().padding(horizontal = LedgerGutter),
                singleLine = true,
                trailingIcon = {
                    if (filters.search.isNotEmpty()) {
                        TextButton(onClick = {
                            searchOpen = false
                            onFilters(filters.copy(search = ""))
                        }) { Text("清除搜索") }
                    }
                },
            )
        }
        // ── 段 4：已生效筛选。商户、分类、日期等所有附加条件统一以可删除标签呈现（S2 去重上下文横幅）。
        if (filters.providerId != null || filters.categoryId != null || filters.month != null ||
            filters.dateFrom != null || filters.dateTo != null ||
            filters.merchant != null || filters.selfTransferOnly || filters.direction != null ||
            filters.sort != TransactionSort.TIME_DESC
        ) {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = LedgerGutter),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                filters.merchant?.let { merchant ->
                    ActiveFilterChip(
                        label = "商户：$merchant",
                        testTag = "filter-chip-merchant",
                        onClick = { onFilters(filters.copy(merchant = null)) },
                    )
                }
                filters.providerId?.let { providerId ->
                    ActiveFilterChip(
                        label = "平台：${providerText(providerId)}",
                        testTag = "filter-chip-provider",
                        onClick = { onFilters(filters.copy(providerId = null)) },
                    )
                }
                filters.categoryId?.let { categoryId ->
                    ActiveFilterChip(
                        label = "分类：${categoryLabelOf(categoryId, customCategories)}",
                        testTag = "filter-chip-category",
                        onClick = { onFilters(filters.copy(categoryId = null)) },
                    )
                }
                filters.month?.let { month ->
                    ActiveFilterChip(
                        label = "月份：${month.replace("-", "年")}月",
                        testTag = "filter-chip-month",
                        onClick = { onFilters(filters.copy(month = null)) },
                    )
                }
                if (filters.dateFrom != null || filters.dateTo != null) {
                    val dateLabel = if (filters.dateFrom == filters.dateTo) {
                        filters.dateFrom.orEmpty()
                    } else {
                        "${filters.dateFrom.orEmpty()} 至 ${filters.dateTo.orEmpty()}"
                    }
                    ActiveFilterChip(
                        label = "日期：$dateLabel",
                        testTag = "filter-chip-date",
                        onClick = { onFilters(filters.copy(dateFrom = null, dateTo = null)) },
                    )
                }
                if (filters.selfTransferOnly || displayedOptions.selfTransfer == SelfTransferVisibility.ONLY) {
                    ActiveFilterChip(
                        label = "只看本人互转",
                        testTag = "filter-chip-self-transfer",
                        onClick = {
                            onFilters(filters.copy(selfTransferOnly = false))
                            if (displayedOptions.selfTransfer == SelfTransferVisibility.ONLY) {
                                onViewOptions(displayedOptions.withSelfTransfer(SelfTransferVisibility.ALL))
                            }
                        },
                    )
                }
                filters.direction?.let { direction ->
                    ActiveFilterChip(
                        label = if (direction == "IN") "仅收入" else "仅支出",
                        testTag = "filter-chip-direction",
                        onClick = { onFilters(filters.copy(direction = null)) },
                    )
                }
                if (filters.sort != TransactionSort.TIME_DESC) {
                    ActiveFilterChip(
                        label = "排序：${filters.sort.label}",
                        testTag = "filter-chip-sort",
                        onClick = { onFilters(filters.copy(sort = TransactionSort.TIME_DESC)) },
                    )
                }
            }
        }
        if (enriching || !enrichmentNotice.isNullOrBlank()) {
            Surface(
                modifier = Modifier.fillMaxWidth().padding(horizontal = LedgerGutter),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.56f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (enriching) "正在补全已导入账单的交易说明…" else enrichmentNotice.orEmpty(),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!enriching && !enrichmentNotice.isNullOrBlank()) {
                        TextButton(onClick = onDismissEnrichment, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("收起") }
                    }
                }
            }
        }
        }
        }
        if (stats != null || statsLoading) {
            val scope = when {
                filters.month != null -> "统计月份：${filters.month}"
                feed.months.size > 1 -> "全部月份：${feed.months.last()} 至 ${feed.months.first()}"
                else -> "当前筛选范围"
            }
            // 收支汇总在展开与收起态都保持可见：收起态自动切换为紧凑收支视图，不丢失金额与未折算提示。
            FlowSummaryCard(
                summary = stats,
                loading = statsLoading,
                mode = summaryMode,
                onModeChange = onSummaryMode,
                scopeLabel = scope,
                fxPanel = fxPanel,
                onFxOpen = onFxOpen,
                onFxClear = onFxClear,
                compact = compact,
                onCompactChange = { compact = SummaryScrollCollapse.toggle(compact); scrollAccumulator[0] = 0f },
                viewOptions = displayedOptions,
            )
        }
        if (collapseEnabled) {
            SummaryDivider(compact = compact, onCompactChange = { compact = it; scrollAccumulator[0] = 0f })
        } else {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        if (moreFiltersOpen) {
            ProtoSheet(
                scope = ProtoSheetScope(onDismiss = { moreFiltersOpen = false }),
                title = { Text("分类与排序", style = MaterialTheme.typography.titleLarge) },
                foot = {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PButtonQuiet(
                            onClick = {
                                onFilters(filters.copy(categoryId = null, dateFrom = null, dateTo = null, sort = TransactionSort.TIME_DESC))
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("重置条件") }
                        PButtonPrimary(
                            onClick = { moreFiltersOpen = false },
                            modifier = Modifier.weight(1f),
                        ) { Text("完成") }
                    }
                },
            ) {
                ProtoFilterMenu(
                    label = filters.categoryId?.let { categoryLabelOf(it, customCategories) } ?: "全部分类",
                    options = listOf(null to "全部分类") + TransactionCategory.entries.map { it.name to it.label } + customCategories.map { it.id to it.label },
                    selected = filters.categoryId,
                    onSelected = { onFilters(filters.copy(categoryId = it)) },
                )
                ProtoFilterMenu(
                    label = "排序：${filters.sort.label}",
                    options = TransactionSort.entries.map { it.name to it.label },
                    selected = filters.sort.name,
                    onSelected = { value ->
                        value?.let { name -> TransactionSort.entries.firstOrNull { it.name == name } }?.let { onFilters(filters.copy(sort = it)) }
                    },
                    modifier = Modifier.testTag("transaction-sort-menu"),
                )
                if (filters.sort == TransactionSort.AMOUNT_DESC || filters.sort == TransactionSort.AMOUNT_ASC) {
                    Text(
                        if (convertedAmounts.isNotEmpty()) "按折算金额 · 仅已加载" else "按原币金额 · 仅已加载",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("transaction-sort-scope"),
                    )
                }
                if (filters.dateFrom != null || filters.dateTo != null) {
                    TextButton(
                        onClick = { onFilters(filters.copy(dateFrom = null, dateTo = null)) },
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) { Text("清除日期范围") }
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = LedgerGutter).padding(bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            // 徽标只统计「分类与排序」抽屉内实际可调的条件（分类、排序、日期范围），
            // 避免主栏选了月份却让「分类与排序 · 1」亮起但点进去空空如也。
            val sheetFilterCount = (if (filters.categoryId != null) 1 else 0) +
                (if (filters.sort != TransactionSort.TIME_DESC) 1 else 0) +
                (if (filters.dateFrom != null || filters.dateTo != null) 1 else 0)
            val hasFilters = filters != TransactionFilters()
            val hasCustomRules = !displayedOptions.isDefault
            val clearAllLabel = when {
                hasFilters -> "重置筛选"
                hasCustomRules -> "恢复默认显示"
                else -> "重置筛选"
            }
            LedgerPair(minimumStart = 76.dp, centered = true, alignEndWhenStacked = false,
                start = { Text("交易明细", style = MaterialTheme.typography.titleMedium) },
                end = {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (hasCustomRules) "显示选项 · 已调" else "显示选项",
                            Modifier
                                .clip(MaterialTheme.shapes.small)
                                .semantics {
                                    contentDescription = "展开交易显示选项"
                                    stateDescription = "${displayedOptions.selfTransfer.shortLabel}，退款${displayedOptions.refund.shortLabel}，${displayedOptions.validity.shortLabel}"
                                }
                                .clickable(role = Role.Button, onClick = { displayRulesOpen = true })
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            if (sheetFilterCount > 0) "分类与排序 · $sheetFilterCount" else "分类与排序",
                            Modifier
                                .clip(MaterialTheme.shapes.small)
                                .testTag("transaction-more-filters")
                                .clickable(role = Role.Button, onClick = { moreFiltersOpen = true })
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (hasFilters || hasCustomRules) {
                            Text(
                                clearAllLabel,
                                Modifier
                                    .clip(MaterialTheme.shapes.small)
                                    .testTag("clear-all-filters")
                                    .semantics { contentDescription = "重置全部筛选和显示选项" }
                                    .clickable(role = Role.Button) {
                                        beforeSearch = null
                                        searchOpen = false
                                        onFilters(TransactionFilters())
                                        if (!displayedOptions.isDefault) onViewOptions(LedgerViewOptions.DEFAULT)
                                    }
                                    .padding(horizontal = 4.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                },
            )
            val shown = (feed.matchingCount - feed.customRuleHiddenCount).coerceAtLeast(0)
            FlowRow(Modifier.fillMaxWidth().testTag("transaction-counts"),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                val labels = if (feed.loading) listOf("正在加载…") else listOfNotNull(
                    "显示 ${TransactionPresentation.formatCount(shown)} 笔",
                    if (hiddenByDisplayRule > 0) "隐藏 ${TransactionPresentation.formatCount(hiddenByDisplayRule)} 笔" else null,
                    if (feed.events.size < shown) "已加载 ${TransactionPresentation.formatCount(feed.events.size)} 笔" else null,
                )
                labels.forEach { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
        if (filters.sort != TransactionSort.TIME_DESC && filters.sort != TransactionSort.TIME_ASC && displayEvents.isNotEmpty()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        if (displayRulesOpen) {
            ProtoSheet(
                scope = ProtoSheetScope(onDismiss = { displayRulesOpen = false }),
                title = { Text("明细显示选项", style = MaterialTheme.typography.titleLarge) },
                foot = {
                    PButtonPrimary(onClick = { displayRulesOpen = false }, modifier = Modifier.fillMaxWidth()) {
                        Text("完成")
                    }
                },
            ) {
                VisibilityRulesRow(
                    options = displayedOptions,
                    onSelfTransfer = ::applySelfTransfer,
                    onRefund = ::applyRefundVisibility,
                    onValidity = { next -> onViewOptions(displayedOptions.withValidity(next)) },
                    onHidden = { next -> onViewOptions(displayedOptions.withHidden(next)) },
                    onHideNonContributing = { next -> onViewOptions(displayedOptions.withHideNonContributing(next)) },
                    hiddenCount = feed.hiddenCount,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
        when {
            feed.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
            }
            displayEvents.isEmpty() -> Column(
                Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                val hasLedgerRows = feed.months.isNotEmpty() || feed.allMatchingCount > 0 || feed.events.isNotEmpty()
                val title = when {
                    !hasLedgerRows -> "还没有账单"
                    hiddenByDisplayRule > 0 -> "当前显示选项下没有交易"
                    else -> "没有找到符合条件的交易"
                }
                val explanation = when {
                    !hasLedgerRows -> "导入微信、支付宝或银行账单，查看商户和分类。"
                    hiddenByDisplayRule > 0 -> "当前筛选匹配的交易已被显示选项隐藏。"
                    else -> "试试其他月份、分类，或换一个搜索词。"
                }
                Text(title, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(explanation, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))
                PButtonPrimary(
                    onClick = {
                        when {
                            !hasLedgerRows -> onImport()
                            hiddenByDisplayRule > 0 -> {
                                compact = false
                                displayRulesOpen = true
                            }
                            else -> {
                                onFilters(TransactionFilters())
                                if (!displayedOptions.isDefault) onViewOptions(LedgerViewOptions.DEFAULT)
                            }
                        }
                    },
                    modifier = Modifier.testTag("transaction-empty-action"),
                ) {
                    Text(
                        when {
                            !hasLedgerRows -> "导入第一份账单"
                            hiddenByDisplayRule > 0 -> "调整显示选项"
                            !displayedOptions.isDefault -> "重置筛选与显示"
                            else -> "重置筛选"
                        },
                    )
                }
            }
            else -> LazyColumn(
                Modifier.fillMaxSize().nestedScroll(headerScroll).testTag("transaction-list"),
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
                                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                    .padding(horizontal = LedgerGutter, vertical = 6.dp),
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
                                splitParts = splitsByEvent[event.eventId].orEmpty(),
                                dateGrouped = true,
                                searchQuery = filters.search,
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
                            splitParts = splitsByEvent[event.eventId].orEmpty(),
                            dateGrouped = false,
                            searchQuery = filters.search,
                        )
                    }
                }
                // 审计 P0-10：分页、笔数、隐藏数必须由同一套 SQL 条件决定。
                // 这里用「显示口径的实际匹配数」判断是否还能继续加载，用 allMatchingCount 说明被规则隐藏的差额，
                // 因此「前 200 笔全被隐藏」不会再卡住分页。
                val loadedCount = feed.events.size
                if (loadedCount < feed.matchingCount) {
                    item {
                        TextButton(
                            onClick = onLoadMore,
                            modifier = Modifier.fillMaxWidth().testTag("transactions-load-more"),
                        ) {
                            Text(
                                buildString {
                                    if (feed.limit < 2_000) {
                                        append("继续加载 · 已加载 $loadedCount / ${feed.matchingCount} 笔")
                                    } else {
                                        append("已加载前 2000 笔，请按月份或分类缩小范围")
                                    }
                                    if (hiddenByDisplayRule > 0) append(" · 另有 $hiddenByDisplayRule 笔被显示规则隐藏")
                                },
                            )
                        }
                    }
                }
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
/**
 * 审计 U-02：可删除的「已生效筛选」标签，形态与「可选中的一个」chip 明确区分 ——
 * 描边 + 独立 ✕ 关闭区，点击整块即移除该筛选。
 */
@Composable
fun ActiveFilterChip(label: String, testTag: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.primaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
        modifier = Modifier.testTag(testTag).semantics {
            contentDescription = "$label，点按移除这个筛选"
        },
    ) {
        Row(
            Modifier.padding(start = 12.dp, end = 7.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                maxLines = 1,
            )
            Box(
                Modifier
                    .size(16.dp)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text("✕", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
    }
}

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
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            Modifier.background(MaterialTheme.colorScheme.background).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.width(36.dp).height(3.dp).background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(3.dp)))
            Text(
                if (compact) "向下拖展开" else "向上拖收起",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Box(Modifier.width(36.dp).height(3.dp).background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(3.dp)))
        }
    }
}

/**
 * 统一的「交易显示规则」行（审计 §9.1 / §9.2 第 3 段 / P0-01 / P0-02 / L-02）。
 *
 * 互转与退款各**一行三选一**，列表、笔数、汇总、统计都由同一组枚举派生，
 * 因此不会再出现「只看 A 又同时排除 A」这种必然为空的自相矛盾状态。
 * 每组互斥单选，窄屏和大字体下允许选项换行。
 */
@Composable
internal fun VisibilityRulesRow(
    options: LedgerViewOptions,
    onSelfTransfer: (SelfTransferVisibility) -> Unit,
    onRefund: (RefundVisibility) -> Unit,
    onValidity: (ValidityVisibility) -> Unit,
    modifier: Modifier = Modifier,
    /**
     * v0.15：列表可见性（手动隐藏 + 「隐藏不计入个人收支」显示规则）。
     *
     * 传 `null` 表示这一页不提供列表可见性入口（统计页传 null：隐藏只影响账单列表，
     * 统计金额永远按全部数据算，把入口放在统计页只会让人以为「隐藏会改统计」）。
     */
    onHidden: ((HiddenVisibility) -> Unit)? = null,
    onHideNonContributing: ((Boolean) -> Unit)? = null,
    hiddenCount: Int = 0,
) {
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RuleOptionGroup("本人互转") {
            RuleSegment(
                label = "全部",
                selected = options.selfTransfer == SelfTransferVisibility.ALL,
                testTag = "view-self-transfer-all",
                onClick = { onSelfTransfer(SelfTransferVisibility.ALL) },
            )
            RuleSegment(
                label = "仅看",
                selected = options.selfTransfer == SelfTransferVisibility.ONLY,
                testTag = "filter-self-transfer-toggle",
                contentDescription = "只看本人互转（含朝朝宝转入转出）",
                onClick = { onSelfTransfer(SelfTransferVisibility.ONLY) },
            )
            RuleSegment(
                label = "排除",
                selected = options.selfTransfer == SelfTransferVisibility.HIDE,
                testTag = "view-self-transfer-hide",
                contentDescription = "统计排除本人互转",
                toggle = true,
                // 三态是单选：再点一次「排除」仍然保持「排除」，要放开请点「全部」。
                // 旧实现是自翻转（HIDE → ALL），用户按字面意思点「排除」反而把排除关掉了，
                // 于是「选了排除本人互转，列表里还是能看到本人互转」（用户反馈 bug 2）。
                onClick = { onSelfTransfer(SelfTransferVisibility.HIDE) },
            )
        }
        RuleOptionGroup("退款") {
            RuleSegment(
                label = "逐笔显示",
                selected = options.refund == RefundVisibility.RAW_ALL,
                testTag = "view-refund-raw",
                onClick = { onRefund(RefundVisibility.RAW_ALL) },
            )
            RuleSegment(
                label = "合并净额",
                selected = options.refund == RefundVisibility.NET_FOLD,
                testTag = "view-refund-net",
                contentDescription = "统计按净额折叠退款",
                toggle = true,
                // 同「排除」：单选语义，再点保持选中，要放开请点「逐笔显示」。
                onClick = { onRefund(RefundVisibility.NET_FOLD) },
            )
            RuleSegment(
                label = "仅退款",
                selected = options.refund == RefundVisibility.REFUND_ONLY,
                testTag = "view-refund-only",
                onClick = { onRefund(RefundVisibility.REFUND_ONLY) },
            )
        }
        // v0.13.4：无效交易（状态未成交且没匹配到退款）的可见性。
        // 与上面两行同构的单选三态；默认「全部」—— 用户自己标错时还能在列表里找回来改。
        RuleOptionGroup("无效交易") {
            RuleSegment(
                label = "全部",
                selected = options.validity == ValidityVisibility.SHOW_ALL,
                testTag = "view-validity-all",
                onClick = { onValidity(ValidityVisibility.SHOW_ALL) },
            )
            RuleSegment(
                label = "排除",
                selected = options.validity == ValidityVisibility.HIDE_INVALID,
                testTag = "view-validity-hide",
                contentDescription = "统计排除无效交易",
                toggle = true,
                onClick = { onValidity(ValidityVisibility.HIDE_INVALID) },
            )
            RuleSegment(
                label = "仅看",
                selected = options.validity == ValidityVisibility.ONLY_INVALID,
                testTag = "view-validity-only",
                contentDescription = "只看被标为无效的交易",
                onClick = { onValidity(ValidityVisibility.ONLY_INVALID) },
            )
        }
        // v0.15：列表可见性。与上面三行**不同**的是它只影响列表显示，不影响任何金额；
        // 所以文案直接写「隐藏」而不是「排除」，避免用户以为隐藏会改统计。
        //
        // 默认收起：这两行是低频操作（大多数时候没有隐藏记录），常驻会把明细列表挤到
        // 一屏都放不下一行交易。收起时按钮直接显示「已隐藏 N」与当前口径，仍然一眼可见。
        if (onHidden != null) {
            var hiddenRulesOpen by rememberSaveable { mutableStateOf(false) }
            val hiddenSummary = buildString {
                if (hiddenCount > 0) append("已隐藏 $hiddenCount")
                if (options.hidden == HiddenVisibility.ONLY_HIDDEN) {
                    if (isNotEmpty()) append(" · ")
                    append("仅看隐藏")
                }
                if (options.hideNonContributing) {
                    if (isNotEmpty()) append(" · ")
                    append("已隐藏非收支")
                }
            }
            TextButton(
                onClick = { hiddenRulesOpen = !hiddenRulesOpen },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                modifier = Modifier.testTag("view-hidden-rules-toggle"),
            ) {
                Text(
                    text = "隐藏与过滤" + (if (hiddenSummary.isEmpty()) "" else "（$hiddenSummary）"),
                    style = MaterialTheme.typography.labelMedium,
                )
                LedgerChevron(hiddenRulesOpen)
            }
            AnimatedVisibility(visible = hiddenRulesOpen) {
                Column {
                    RuleOptionGroup("已隐藏项") {
                        RuleSegment(
                            label = "显示",
                            selected = options.hidden == HiddenVisibility.SHOW_ALL,
                            testTag = "view-hidden-all",
                            contentDescription = "显示全部交易，包括已隐藏的",
                            onClick = { onHidden(HiddenVisibility.SHOW_ALL) },
                        )
                        RuleSegment(
                            label = if (hiddenCount > 0) "不显示 $hiddenCount" else "不显示",
                            selected = options.hidden == HiddenVisibility.HIDE_HIDDEN,
                            testTag = "view-hidden-hide",
                            contentDescription = "默认：不显示已隐藏的交易（不影响统计金额）",
                            toggle = true,
                            onClick = { onHidden(HiddenVisibility.HIDE_HIDDEN) },
                        )
                        RuleSegment(
                            label = "仅看",
                            selected = options.hidden == HiddenVisibility.ONLY_HIDDEN,
                            testTag = "view-hidden-only",
                            contentDescription = "只看已隐藏的交易，便于找回并恢复显示",
                            onClick = { onHidden(HiddenVisibility.ONLY_HIDDEN) },
                        )
                    }
                    if (onHideNonContributing != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("非消费项", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            RuleChip(
                                label = "隐藏不计收支项",
                                selected = options.hideNonContributing,
                                testTag = "view-non-contributing-toggle",
                                contentDescription = "按当前统计口径隐藏不计入个人收支的交易（如信用还款、本金搬运）",
                                toggle = true,
                                onClick = { onHideNonContributing(!options.hideNonContributing) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RuleOptionGroup(label: String, content: @Composable RowScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LedgerSegments(content = content)
    }
}

@Composable
private fun RowScope.RuleSegment(
    label: String,
    selected: Boolean,
    testTag: String,
    onClick: () -> Unit,
    contentDescription: String? = null,
    toggle: Boolean = false,
) {
    LedgerSegment(
        label = label,
        selected = selected,
        onClick = onClick,
        modifier = Modifier.testTag(testTag).semantics {
            if (contentDescription != null) this.contentDescription = contentDescription
            if (toggle) toggleableState = if (selected) ToggleableState.On else ToggleableState.Off
        },
    )
}

/** Independent toggles can have much longer descriptions than the exclusive groups. */
@Composable
internal fun RuleChip(
    label: String,
    selected: Boolean,
    testTag: String,
    onClick: () -> Unit,
    contentDescription: String? = null,
    toggle: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = if (selected) scheme.primaryContainer else scheme.surfaceVariant,
        modifier = Modifier
            .testTag(testTag)
            .semantics {
                if (contentDescription != null) {
                    this.contentDescription = contentDescription
                }
                this.selected = selected
                if (toggle) {
                    toggleableState = if (selected) ToggleableState.On else ToggleableState.Off
                }
            },
    ) {
        Text(
            label,
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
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
    /** v0.13.2：金额守恒的拆分项；非空时行内显示多个分类标签。 */
    splitParts: List<AmountSplitPart> = emptyList(),
    dateGrouped: Boolean = true,
    searchQuery: String = "",
) {
    // 有拆分时，分类图标也跟随第一个拆分项，避免「待分类」图标 + 「宠物 / 餐饮」标签自相矛盾。
    val categoryId = splitParts.firstOrNull()?.categoryId ?: event.effectiveCategory
    val category = TransactionCategory.fromId(categoryId)
    val categoryLabel = categoryLabelOf(event.effectiveCategory, customCategories)
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "查看交易详情", onClick = onClick)
                    .padding(horizontal = LedgerGutter, vertical = 10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                CategoryAvatar(category, custom = customCategories.any { it.id == categoryId })
                Spacer(Modifier.width(CategoryGap))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    val merchant = event.merchant.trim()
                    val personal = summaryMode == SummaryMode.PERSONAL
                    val amount = if (personal) TransactionPresentation.displayAmount(event) else TransactionPresentation.amount(event)
                    val equivalent = fxResult?.convertedAmountByEvent?.get(event.eventId)
                    val raw = if (personal) event.netExpenseDecimal ?: event.amountDecimal else event.amountDecimal
                    val rawNumber = raw.toBigDecimalOrNull()?.abs()
                    val eqNumber = equivalent?.toBigDecimalOrNull()?.abs()
                    val same = rawNumber != null && eqNumber != null && event.currency == fxResult?.targetCurrency &&
                        rawNumber.compareTo(eqNumber) == 0
                    val isFxMissing = fxResult != null && event.eventId in fxResult.missingEventIds
                    val fxLabel = when {
                        fxResult == null -> null
                        isFxMissing -> "未折算"
                        equivalent == null || same -> null
                        else -> "≈ " + TransactionPresentation.currencyAmount(equivalent, fxResult.targetCurrency)
                    }
                    val dim = MaterialTheme.colorScheme.onSurfaceVariant
                    val highlightBg = MaterialTheme.colorScheme.primaryContainer
                    val highlightFg = MaterialTheme.colorScheme.onPrimaryContainer
                    val titleText = TransactionPresentation.title(event)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            highlightSearchMatches(titleText, searchQuery, highlightBg, highlightFg),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).then(
                                if (merchant.isEmpty()) Modifier else Modifier
                                    .clickable(role = Role.Button, onClickLabel = "只看该商户", onClick = onMerchant)
                                    .semantics { contentDescription = "只看商户 $merchant" }
                                    .testTag("merchant-filter:${event.eventId}"),
                            ),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (same) {
                                Text(
                                    "原币",
                                    Modifier.padding(end = 6.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = dim,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                            Text(
                                amount,
                                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                                color = if (TransactionPresentation.effectiveDirection(event) == "IN") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                    val source = TransactionPresentation.sourceLabel(event)
                    val endRow2 = fxLabel ?: source
                    val rawSubtitle = TransactionPresentation.rowSubtitle(event, endRow2)
                    val capital = summaryMode == SummaryMode.PERSONAL && !RefundRecognition.isRefund(event) && CapitalTransferRules.isCapitalTransfer(event)
                    val subtitleText = when {
                        capital && rawSubtitle.isNotBlank() -> "资金划转 · $rawSubtitle"
                        capital -> "资金划转"
                        else -> rawSubtitle
                    }
                    LedgerPair(minimumStart = 88.dp, start = {
                        if (subtitleText.isNotBlank()) {
                            Text(
                                highlightSearchMatches(subtitleText, searchQuery, highlightBg, highlightFg),
                                style = MaterialTheme.typography.bodySmall,
                                color = dim,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }, end = {
                        Text(
                            endRow2,
                            style = MaterialTheme.typography.bodySmall,
                            color = when {
                                fxLabel == null -> dim
                                isFxMissing -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.primary
                            },
                            maxLines = 1,
                            softWrap = false,
                        )
                    })
                    val selfStatus = SelfTransferProjection.of(event)
                    val isSuspectedTransfer = !selfStatus.isSelf && SelfTransferRules.suggestion(event) != null
                    val rowTime = if (dateGrouped) {
                        TransactionPresentation.timeOfDay(event.occurredAtText)
                    } else {
                        TransactionPresentation.shortTime(event.occurredAtText)
                    }
                    LedgerPair(minimumStart = 104.dp, centered = true, start = {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(rowTime, Modifier.align(Alignment.CenterVertically),
                                style = MaterialTheme.typography.bodySmall, color = dim)
                            if (splitParts.size < 2) {
                                Text(
                                    categoryLabel,
                                    Modifier.background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(6.dp))
                                        .clickable(role = Role.Button, onClickLabel = "修改分类", onClick = onCategory)
                                        .semantics { contentDescription = "修改${TransactionPresentation.title(event)}的分类，当前$categoryLabel" }
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                        }
                    }, end = {
                        Text(
                            when {
                                selfStatus.isSelf -> "本人互转 ✓"
                                isSuspectedTransfer -> "疑似互转 ›"
                                else -> "标记互转 ›"
                            },
                            Modifier
                                .then(
                                    when {
                                        selfStatus.isSelf -> Modifier.background(
                                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                            RoundedCornerShape(6.dp),
                                        ).padding(horizontal = 6.dp, vertical = 2.dp)
                                        isSuspectedTransfer -> Modifier.background(
                                            MaterialTheme.colorScheme.secondaryContainer,
                                            RoundedCornerShape(6.dp),
                                        ).padding(horizontal = 6.dp, vertical = 2.dp)
                                        else -> Modifier.padding(vertical = 3.dp)
                                    },
                                )
                                .clickable(role = Role.Button, onClickLabel = "设置自己账户间转账", onClick = onSelfTransfer)
                                // 无障碍标签使用账单原始交易对方，避免“转账给 …/退款 · …”
                                // 等展示标题变体让用户和自动化测试无法定位同一笔记录。
                                .semantics { contentDescription = "修改本人互转标记：${event.merchant.ifBlank { TransactionPresentation.title(event) }}" },
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (selfStatus.isSelf) FontWeight.SemiBold else FontWeight.Normal,
                            color = when {
                                selfStatus.isSelf -> MaterialTheme.colorScheme.primary
                                isSuspectedTransfer -> MaterialTheme.colorScheme.onSecondaryContainer
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            textAlign = androidx.compose.ui.text.style.TextAlign.End,
                        )
                    })
                    if (splitParts.size >= 2) {
                        SplitCategoryTags(
                            event = event,
                            parts = splitParts,
                            customCategories = customCategories,
                            onCategory = onCategory,
                        )
                    }
                    if (fxLabel != null) Text(source, Modifier.align(Alignment.End), style = MaterialTheme.typography.labelSmall, color = dim)
                    val refundText = TransactionPresentation.refundLabel(event, summaryMode)
                    val isNeedsReview = event.quality == DataQuality.NEEDS_REVIEW.name
                    val isInvalidRow = InvalidTransactionRules.isInvalid(event.validityDecision)
                    if (refundText != null || isNeedsReview || isInvalidRow) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            refundText?.let { label ->
                                Text(label, Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                            if (isNeedsReview) {
                                val reviewLabel = when {
                                    event.direction == "UNKNOWN" && CapitalTransferRules.isCapitalTransfer(event) -> "资金划转 · 方向未注"
                                    event.direction != "OUT" && RefundRecognition.isRefund(event) -> if (event.refundParentEventId == null) "核对退款关系" else "退款关系已确认"
                                    else -> "待核对 · 点详情"
                                }
                                Text(reviewLabel, Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                            }
                            // v0.13.4：被一键识别（或用户手工）标为无效的交易必须在列表里看得见，
                            // 否则「排除无效」打开后用户无从核对到底排除了什么。
                            if (isInvalidRow) {
                                Text(
                                    "无效交易",
                                    Modifier
                                        .align(Alignment.CenterVertically)
                                        .testTag("row-invalid-badge:${event.eventId}")
                                        .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(7.dp))
                                        .padding(horizontal = 7.dp, vertical = 3.dp)
                                        .semantics { contentDescription = "这笔交易被标为无效，不计入收支" },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                    }
                }
            }
            HorizontalDivider(
                Modifier.padding(start = LedgerGutter + CategoryIconSize + CategoryGap, end = LedgerGutter),
                color = MaterialTheme.colorScheme.outlineVariant,
            )
        }
    }
}

/**
 * v0.13.2：拆分交易在行内显示**多个**分类标签（每个拆分项一个，带分摊金额）。
 *
 * 拆分是分类维度的事实来源，因此这里必须替代原来的单一分类标签；点任一标签都进入
 * 同一个「分类与拆分」面板，避免在列表里直接改分类而误伤已保存的拆分。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SplitCategoryTags(
    event: EventWithProvenance,
    parts: List<AmountSplitPart>,
    customCategories: List<CustomCategory>,
    onCategory: () -> Unit,
) {
    val title = TransactionPresentation.title(event)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        parts.forEach { part ->
            val label = categoryLabelOf(part.categoryId, customCategories)
            val amountText = AmountSplitRules.format(part.amount)
            Text(
                "$label $amountText",
                Modifier.background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(6.dp))
                    .clickable(role = Role.Button, onClickLabel = "修改分类", onClick = onCategory)
                    .semantics { contentDescription = "$title 的拆分分类：$label $amountText，点按修改拆分" }
                    .testTag("row-split-category:${event.eventId}:${part.categoryId}")
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

private val CategoryIconSize = 26.dp
private val CategoryGap = 10.dp

@Composable
internal fun CategoryAvatar(category: TransactionCategory, modifier: Modifier = Modifier, custom: Boolean = false) {
    LedgerIcon(
        if (custom) LedgerGlyph.Tag else category.glyph(),
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.size(CategoryIconSize).padding(2.dp),
    )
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
    /** v0.13.4：把「无效交易」标记翻转（有效 ⇄ 无效），用户判断优先于自动规则。 */
    onToggleInvalid: () -> Unit = {},
    /** v0.13.4：清除人工决定，回到「按账单状态计入」。 */
    onClearInvalid: () -> Unit = {},
    /** v0.13.15：这笔付款的退款拆解（一笔支付可以分多次部分退款，这里逐条列出）。 */
    breakdown: RefundBreakdown? = null,
    /** v0.13.15：取消其中一条退款关联（多笔部分退款时逐笔撤，其余不受影响）。 */
    onCancelRefundPart: (String) -> Unit = {},
    /** v0.15：这笔交易当前是否被手动隐藏（只影响账单列表显示）。 */
    isHidden: Boolean = false,
    /** v0.15：隐藏 / 恢复显示。null = 本页不提供入口。 */
    onToggleHidden: (() -> Unit)? = null,
    /** v0.15：撤销刚才那次隐藏 / 恢复（null = 当前没有可撤销的操作）。 */
    onUndoHidden: (() -> Unit)? = null,
    /** v0.16（规格 §B4）：这笔交易的「规则命中诊断」（只读，取不到就显示未计算）。 */
    diagnosis: RuleDiagnosisState? = null,
    /** v0.16（规格 §B5）：点规则名进入规则详情页；null = 本页不提供跳转。 */
    onOpenRuleCatalog: ((String) -> Unit)? = null,
) {
    var fullValueDialog by remember(event.eventId) { mutableStateOf<Pair<String, String>?>(null) }
    val avatarCategoryId = existingSplits.firstOrNull()?.categoryId ?: event.effectiveCategory
    ProtoSheet(
        scope = ProtoSheetScope(onDismiss = onDismiss),
        title = { Text(TransactionPresentation.title(event), style = MaterialTheme.typography.titleLarge) },
        foot = {
            PButtonSecondary(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("返回交易列表") }
        },
    ) {
        // ── 1. 金额与状态
        CategoryAvatar(
            TransactionCategory.fromId(avatarCategoryId),
            Modifier.align(Alignment.CenterHorizontally),
            custom = customCategories.any { it.id == avatarCategoryId },
        )
        Text(
            TransactionPresentation.amount(event),
            Modifier.align(Alignment.CenterHorizontally),
            fontSize = 30.sp,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum"),
        )
        Text(event.status, Modifier.align(Alignment.CenterHorizontally), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TransactionPresentation.refundLabel(event)?.let { Text(it, Modifier.align(Alignment.CenterHorizontally), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
        if (event.quality == DataQuality.NEEDS_REVIEW.name) {
            Text("原始复核标记保留。若为退款，可先确认退款与付款关系；修改用途分类不会改变原始收支或自动删除记录。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
        }
        event.netExpenseDecimal?.let { DetailLine("净支出", TransactionPresentation.currencyAmount(it, event.currency)) }
        if (event.refundParentEventId != null) {
            PButtonSecondary(onClick = onReconcile, modifier = Modifier.fillMaxWidth()) { Text("查看对应原付款与退款") }
        } else if (event.refundTotalDecimal != "0.00") {
            PButtonSecondary(onClick = onReconcile, modifier = Modifier.fillMaxWidth()) { Text("查看对应退款明细") }
        }
        // v0.13.15：多笔部分退款逐条列出。
        if (breakdown != null && breakdown.parts.isNotEmpty()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text("退款明细", style = MaterialTheme.typography.titleSmall)
            Text(
                breakdown.summary(),
                style = MaterialTheme.typography.bodySmall,
                color = if (breakdown.isFullyRefunded) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("refund-parts-summary"),
            )
            breakdown.parts.forEach { part ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${TransactionPresentation.shortTime(part.occurredAtText)} · " +
                                TransactionPresentation.currencyAmount(part.amountDecimal, part.currency),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            part.status.ifBlank { part.merchant },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    PButtonQuiet(
                        onClick = { onCancelRefundPart(part.linkId) },
                        modifier = Modifier.testTag("refund-part-cancel:${part.eventId}"),
                    ) { Text("取消这条") }
                }
            }
        }
        // ── 2. 商户、时间、来源
        LedgerSectionTitle("商户、时间、来源")
        if (event.merchant.isNotBlank()) DetailLine("交易对方", event.merchant)
        if (event.product.isNotBlank()) DetailLine("商品或用途", event.product)
        if (event.note.isNotBlank()) DetailLine("备注", event.note)
        DetailLine("交易时间", event.occurredAtText)
        DetailLine("来源平台", TransactionPresentation.sourceLabel(event))
        if (event.paymentMethod.isNotBlank()) DetailLine("支付方式", event.paymentMethod)
        if (event.transactionType.isNotBlank()) DetailLine("交易类型", event.transactionType)
        if (event.sourceCategory.isNotBlank()) DetailLine("账单分类", event.sourceCategory)
        // ── 3. 分类与整理
        LedgerSectionTitle("分类与整理")
        // v0.13.3：完整拆分后来源分类不参与筛选与统计；原始值就是「待分类」时不显示这一行。
        if (TransactionPresentation.showsSourceCategoryRow(event, existingSplits)) {
            DetailLine(
                TransactionPresentation.sourceCategoryRowTitle(event, existingSplits),
                categoryLabelOf(event.effectiveCategory, customCategories),
            )
        }
        if (existingSplits.isNotEmpty() || onEditSplit != null) {
            val splitSummary = existingSplits.takeIf { it.isNotEmpty() }?.joinToString("、") { part ->
                "${categoryLabelOf(part.categoryId, customCategories)} ${AmountSplitRules.format(AmountSplitRules.parse(part.amountDecimal) ?: BigDecimal.ZERO)}"
            }
            DetailLine(
                "实际统计分类拆分",
                if (splitSummary != null) splitSummary else "未拆分",
            )
        }
        DetailLine("分类来源", when (event.effectiveCategoryOrigin) { "MANUAL" -> "手动设置"; "BILL" -> "账单提供"; "RULE" -> "本地规则建议，可修改"; else -> "尚未分类" })
        DetailLine("本人互转标记", when (event.selfTransferDecision) {
            "SELF" -> "已确认为本人账户互转"
            "NOT_SELF" -> "已确认为非本人互转"
            else -> SelfTransferProjection.of(event).let { status ->
                if (status.isSelf) "本人互转" else status.label
            } ?: if (SelfTransferRules.suggestion(event) != null) "疑似本人互转，待你确认" else "未标记"
        })
        LedgerPair(
            minimumStart = 140.dp,
            centered = true,
            alignEndWhenStacked = false,
            start = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("是否有效", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        when (event.validityDecision) {
                            InvalidTransactionDecision.INVALID.name -> "已标为无效 · 不计入收支"
                            InvalidTransactionDecision.VALID.name -> "已确认为有效 · 照常计入"
                            else -> if (InvalidTransactionRules.isNotCompletedStatus(event.status)) {
                                "账单状态「${event.status.trim()}」，未匹配退款时会判为无效"
                            } else {
                                "按账单状态计入收支"
                            }
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            },
            end = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = onToggleInvalid,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        modifier = Modifier.testTag("detail-toggle-invalid"),
                    ) {
                        Text(if (InvalidTransactionRules.isInvalid(event.validityDecision)) "改回有效" else "标为无效")
                    }
                    if (event.validityDecision != null) {
                        TextButton(
                            onClick = onClearInvalid,
                            contentPadding = PaddingValues(horizontal = 6.dp),
                            modifier = Modifier.testTag("detail-clear-invalid"),
                        ) { Text("按账单判断") }
                    }
                }
            },
        )
        if (onToggleHidden != null) {
            LedgerPair(
                minimumStart = 140.dp,
                centered = true,
                alignEndWhenStacked = false,
                start = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("列表显示", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            if (isHidden) "已隐藏 · 账单列表默认不显示" else "正常显示",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                },
                end = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = onToggleHidden,
                            contentPadding = PaddingValues(horizontal = 8.dp),
                            modifier = Modifier.testTag("detail-toggle-hidden"),
                        ) { Text(if (isHidden) "恢复显示" else "隐藏此交易") }
                        if (onUndoHidden != null) {
                            TextButton(
                                onClick = onUndoHidden,
                                contentPadding = PaddingValues(horizontal = 6.dp),
                                modifier = Modifier.testTag("detail-undo-hidden"),
                            ) { Text("撤销") }
                        }
                    }
                },
            )
            Text(
                "隐藏只影响账单列表的显示，统计金额、分类统计、退款净额与历史重算都不受影响；可随时在筛选里「只看隐藏」找回。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text("编辑这笔交易", style = MaterialTheme.typography.titleSmall)
        val hasSplitAction = existingSplits.isNotEmpty() || onEditSplit != null
        val hasTopReconcileLink = event.refundParentEventId != null || event.refundTotalDecimal != "0.00"
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stackEditButtons = maxWidth < 320.dp && LocalDensity.current.fontScale >= 1.25f
            if (!hasSplitAction || stackEditButtons) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PButtonPrimary(onClick = onEditCategory, modifier = Modifier.fillMaxWidth().testTag("detail-edit-category")) { Text("修改分类") }
                    if (hasSplitAction) {
                        PButtonSecondary(onClick = onEditSplit ?: { }, modifier = Modifier.fillMaxWidth().testTag("detail-edit-split")) { Text("金额拆分") }
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PButtonPrimary(onClick = onEditCategory, modifier = Modifier.weight(1f).testTag("detail-edit-category")) { Text("修改分类") }
                    PButtonSecondary(onClick = onEditSplit ?: { }, modifier = Modifier.weight(1f).testTag("detail-edit-split")) { Text("金额拆分") }
                }
            }
        }
        var moreOpen by remember(event.eventId) { mutableStateOf(false) }
        TextButton(
            onClick = { moreOpen = !moreOpen },
            modifier = Modifier.fillMaxWidth().testTag("detail-more-toggle"),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(if (moreOpen) "收起更多操作" else "更多操作")
                LedgerIcon(if (moreOpen) LedgerGlyph.Up else LedgerGlyph.Down, MaterialTheme.colorScheme.primary, Modifier.size(16.dp))
            }
        }
        AnimatedVisibility(visible = moreOpen) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PButtonSecondary(onClick = onEditSelfTransfer, modifier = Modifier.fillMaxWidth()) { Text("标记本人互转") }
                if (!hasTopReconcileLink) {
                    PButtonSecondary(onClick = onReconcile, modifier = Modifier.fillMaxWidth()) { Text("关联退款 / 合并同笔") }
                }
                if (onMerchantFilter != null && event.merchant.isNotBlank()) {
                    PButtonSecondary(
                        onClick = onMerchantFilter,
                        modifier = Modifier.fillMaxWidth().testTag("detail-merchant-filter"),
                    ) { Text("只看该商户（${event.merchant}）") }
                }
            }
        }
        // ── 4. 记录依据
        LedgerSectionTitle("记录依据")
        if (event.status.isNotBlank()) {
            DetailLine(
                "原始状态码",
                event.status,
                onClick = { fullValueDialog = "原始状态码" to event.status },
            )
        }
        event.nativeId?.takeIf { it.isNotBlank() }?.let { nativeId ->
            DetailLine(
                "原始订单号",
                if (nativeId.length > 26) nativeId.take(12) + "…" + nativeId.takeLast(10) else nativeId,
                onClick = { fullValueDialog = "原始订单号" to nativeId },
            )
        }
        event.fileName?.takeIf { it.isNotBlank() }?.let { file ->
            val loc = event.sourceRowNumber?.let { "第 $it 行" } ?: ""
            DetailLine(
                "账单来源",
                if (loc.isNotBlank()) "$file · $loc" else file,
                onClick = { fullValueDialog = "账单来源" to if (loc.isNotBlank()) "$file（$loc）" else file },
            )
        }
        val explainedReasons = explanation?.takeIf { it.eventId == event.eventId }?.value?.reasons.orEmpty()
        if (explanation?.eventId == event.eventId) {
            Text(if (explanation.loading) "正在核对记录说明…" else explanation.value?.title ?: "记录说明", style = MaterialTheme.typography.titleSmall)
            explainedReasons.forEach { reason -> Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        CapitalTransferRules.reason(event)?.takeIf { reason -> explainedReasons.none { it.contains(reason) } }?.let { reason ->
            Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        RuleDiagnosisSection(
            diagnosis = diagnosis?.takeIf { it.eventId == event.eventId },
            onOpenRuleCatalog = onOpenRuleCatalog,
        )
    }
    fullValueDialog?.let { (label, fullValue) ->
        AlertDialog(
            onDismissRequest = { fullValueDialog = null },
            title = { Text(label) },
            text = {
                SelectionContainer {
                    Text(fullValue, style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = { TextButton(onClick = { fullValueDialog = null }) { Text("知道了") } },
        )
    }
}

/**
 * v0.16（规格 §B4）：「规则命中诊断」——把「为什么这么记」讲清楚。
 *
 * 数据全部来自 [RuleDiagnosisRepository]（与正式统计同一个解析器），这里只做展示：
 * 不重新判定、不猜结果。算不出来的项显示「未计算」，不会伪造命中。
 */
@Composable
private fun RuleDiagnosisSection(
    diagnosis: RuleDiagnosisState?,
    onOpenRuleCatalog: ((String) -> Unit)?,
) {
    var open by rememberSaveable(diagnosis?.eventId) { mutableStateOf(false) }
    TextButton(
        onClick = { open = !open },
        modifier = Modifier.fillMaxWidth().testTag("detail-rule-diagnosis-toggle"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(if (open) "收起计入原因" else "查看计入原因")
            LedgerIcon(if (open) LedgerGlyph.Up else LedgerGlyph.Down, MaterialTheme.colorScheme.primary, Modifier.size(16.dp))
        }
    }
    AnimatedVisibility(visible = open) {
        Column(Modifier.fillMaxWidth().testTag("detail-rule-diagnosis-body"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val value = diagnosis?.value
            if (diagnosis == null) {
                Text("未计算：本页还没有拿到这笔交易的诊断结果。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                return@Column
            }
            if (value == null) {
                Text(
                    if (diagnosis.loading) "正在计算…" else "当前不可用：这笔交易可能已被删除，请刷新后重试。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }
            Text("资金性质识别", style = MaterialTheme.typography.titleSmall)
            if (value.capitalRuleLabel != null) {
                val label = "${value.capitalRuleLabel}${value.capitalPriority?.let { "（优先级 #$it）" } ?: ""}"
                if (onOpenRuleCatalog != null && value.capitalRuleId != null) {
                    DiagRow("命中规则", "$label  ›", onClick = { onOpenRuleCatalog(value.capitalRuleId) })
                } else {
                    DiagRow("命中规则", label)
                }
                DiagRow("命中关键词", value.capitalPhrase ?: "—")
                DiagRow("命中字段", value.capitalField ?: "—")
                DiagRow("字段原文", value.capitalFieldValue ?: "—")
                DiagRow("规则来源", value.capitalSource ?: "—")
            } else {
                DiagRow("命中规则", "未命中任何本金/划转规则")
            }
            value.guardLabel?.let { guard ->
                DiagRow("保护条件", "$guard${value.guardPhrase?.let { " · 命中「$it」" } ?: ""}")
            }
            Text("资金是否真的发生", style = MaterialTheme.typography.titleSmall)
            DiagRow(
                "入账判定",
                when (value.postingTruth) {
                    "POSTED" -> "已发生（有账单/银行/退款等证据）"
                    "NOT_POSTED" -> "未发生（不计入任何口径）"
                    "UNKNOWN" -> "无法确认"
                    else -> value.postingTruth ?: "未计算"
                },
            )
            if (value.postingReasons.isNotEmpty()) DiagRow("判定依据", value.postingReasons.joinToString("、"))
            if (value.requiresReview) DiagRow("需要核对", "是（先核对再计入）")
            Text("统计贡献", style = MaterialTheme.typography.titleSmall)
            DiagRow("计入个人支出", if (value.countsPersonalExpense == true) "是 ${moneyText(value.personalExpense)}" else "否")
            DiagRow("计入现金流出", if (value.cashOut != null && value.cashOut.signum() > 0) moneyText(value.cashOut) else "否")
            DiagRow("计入现金流入", if (value.cashIn != null && value.cashIn.signum() > 0) moneyText(value.cashIn) else "否")
            DiagRow("不计入原因", value.notCountedReason ?: "无（按账单金额正常计入）")
            Text("其他状态", style = MaterialTheme.typography.titleSmall)
            DiagRow("交易有效性", value.validityDecision ?: "未计算")
            DiagRow("本人互转", buildString {
                append(value.selfTransferDecision ?: "未标记")
                value.selfTransferAutoReason?.let { append("（自动语义：$it）") }
            })
            DiagRow("退款抵扣", value.refundRole ?: "未计算")
            DiagRow("跨来源去重", value.crossSourceRole ?: "未计算")
            DiagRow("重复来源", value.duplicateSourceNote ?: "未计算")
            DiagRow("列表可见性", if (value.hidden == true) "已隐藏（列表默认不显示）" else "正常显示")
            if (value.unavailable.isNotEmpty()) {
                DiagRow("暂不可用", value.unavailable.joinToString("、"))
            }
            Text(
                "诊断与正式统计使用同一个解析器；这里只读展示，不会改动任何金额或决定。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DiagRow(label: String, value: String, onClick: (() -> Unit)? = null) {
    val modifier = Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
    if (label.length > 6 || LocalDensity.current.fontScale > 1.15f) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                value,
                style = MaterialTheme.typography.bodySmall,
                color = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
    } else {
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                label,
                Modifier.width(96.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                value,
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

private fun moneyText(value: BigDecimal?): String =
    (value ?: BigDecimal.ZERO).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()

@Composable
private fun DetailLine(label: String, value: String, onClick: (() -> Unit)? = null) {
    val modifier = Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
    val name: @Composable () -> Unit = {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val content: @Composable () -> Unit = {
        Text(value + if (onClick != null) "  ›" else "", style = MaterialTheme.typography.bodyMedium,
            color = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
    }
    if (label.length > 6 || LocalDensity.current.fontScale > 1.15f) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) { name(); content() }
    } else {
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.width(104.dp)) { name() }
            Box(Modifier.weight(1f)) { content() }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CategoryPickerSheet(
    event: EventWithProvenance,
    onDismiss: () -> Unit,
    onSelectForMerchant: ((TransactionCategory?) -> Unit)? = null,
    onSelectForCategory: ((TransactionCategory, TransactionCategory?) -> Unit)? = null,
    customCategories: List<CustomCategory> = emptyList(),
    onSelectCustom: ((String?) -> Unit)? = null,
    onSelectForMerchantCustom: ((String?) -> Unit)? = null,
    onSelectForCategoryCustom: ((String, String?) -> Unit)? = null,
    onCreateCustomCategory: ((String) -> CustomCategory?)? = null,
    /**
     * v0.16.2：设置页的「按商户记住分类」总开关。
     * 关闭时「同商户全部交易」仍然改现有记录，但不会写记忆 —— 文案要说清楚。
     */
    merchantLearningEnabled: Boolean = true,
    /**
     * 审计 D-05：批量范围的影响面预览（笔数 / 跨月 / 已有手动分类数）。
     * 为空时对话框只说明范围，不编造数字。
     */
    onBulkPreview: (suspend (String) -> CategoryBulkPreview)? = null,
    /** 审计 D-12：保存结果驱动的提示与失败原因（失败时不关闭、保留选择）。 */
    editResult: EditResult = EditResult.Idle,
    onSelect: (TransactionCategory?) -> Unit,
) {
    var applyScope by rememberSaveable(event.eventId) { mutableStateOf("CURRENT") }
    var pendingSelection by rememberSaveable(event.eventId) { mutableStateOf<String?>(null) }
    var bulkDialogOpen by rememberSaveable(event.eventId) { mutableStateOf(false) }
    var customDialogOpen by rememberSaveable(event.eventId) { mutableStateOf(false) }
    var customDraft by rememberSaveable(event.eventId) { mutableStateOf("") }
    // 审计 D-06：当前交易即时应用，但必须给出可撤销反馈。
    var undoSelection by remember(event.eventId) { mutableStateOf<Pair<String?, String>?>(null) }
    var bulkPreview by remember(event.eventId) { mutableStateOf<CategoryBulkPreview?>(null) }
    var bulkPreviewLoading by remember(event.eventId) { mutableStateOf(false) }
    LaunchedEffect(bulkDialogOpen, applyScope, event.eventId) {
        if (!bulkDialogOpen) return@LaunchedEffect
        val loader = onBulkPreview
        if (loader == null) {
            bulkPreview = null
            return@LaunchedEffect
        }
        bulkPreviewLoading = true
        bulkPreview = runCatching { loader(applyScope) }.getOrNull()
        bulkPreviewLoading = false
    }
    fun commitSelection(requestedSelection: String? = null) {
        val selection = requestedSelection ?: pendingSelection ?: return
        val category = selection.takeIf { it.isNotEmpty() }?.let { TransactionCategory.fromId(it) }
        val custom = selection.takeIf { it.isNotEmpty() }?.let { id -> customCategories.firstOrNull { it.id == id } }
        var applied = false
        if (applyScope == "CATEGORY" && event.effectiveCategory.isNotBlank()) {
            // 目标既可能是内置分类也可能是自定义分类；统一走 ID 回调，
            // 否则「内置来源 -> 自定义目标」会把目标误转成 null。
            if (onSelectForCategoryCustom != null) {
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
            // 记住改动前的分类，供「撤销」回到原值（审计 D-06）。
            undoSelection = event.effectiveCategory to categoryId
            commitSelection(categoryId)
        } else {
            pendingSelection = categoryId
            bulkDialogOpen = true
        }
    }
    // 审计 §9.3 / D-12：与拆分弹窗共用同一个编辑协议和结果状态行。
    TransactionEditSheetScaffold(
        title = "修改分类",
        event = event,
        scope = ProtoSheetScope(onDismiss = onDismiss),
        editResult = editResult,
        errorTestTag = "category-edit-error",
        loadingTestTag = "category-edit-loading",
        scopeSelector = {
            EditScopeSelector(
                scope = applyScope,
                onScope = { applyScope = it; pendingSelection = null; bulkDialogOpen = false },
                merchant = event.merchant.trim().takeIf { it.isNotEmpty() },
                category = event.effectiveCategory.takeIf { it.isNotBlank() }?.let { categoryLabelOf(it, customCategories) },
                enabledMerchant = onSelectForMerchant != null,
                enabledCategory = onSelectForCategory != null,
                rememberMerchantOnBulk = true,
                merchantLearningEnabled = merchantLearningEnabled,
            )
        },
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns = if (maxWidth < 340.dp && LocalDensity.current.fontScale >= 1.25f) 2 else 3
            LazyVerticalGrid(columns = GridCells.Fixed(columns), modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
        }
        if (onCreateCustomCategory != null) {
            PButtonSecondary(onClick = { customDraft = ""; customDialogOpen = true }, modifier = Modifier.fillMaxWidth()) { Text("＋ 新增自定义标签") }
        }
        PButtonQuiet(onClick = { requestSelection("") }, modifier = Modifier.fillMaxWidth()) { Text("恢复账单 / 自动分类") }
        // 保存中 / 保存失败由 §9.3 骨架的底部固定结果行显示，内容区不再重复。
        val undo = undoSelection
        if (undo != null && editResult !is EditResult.Loading) {
            Row(
                Modifier.fillMaxWidth().testTag("category-edit-undo"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "已改为「${undo.second.takeIf { it.isNotEmpty() }?.let { categoryLabelOf(it, customCategories) } ?: "账单 / 自动分类"}」",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = {
                    val previous = undo.first
                    undoSelection = null
                    commitSelection(previous.orEmpty())
                }) { Text("撤销") }
            }
        }
        Text("手动分类只修改用途标签，原始账单和金额保持不变。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
        val scopeLabel = if (applyScope == "MERCHANT") {
            "同商户全部交易"
        } else {
            "当前分类全部交易"
        }
        AlertDialog(
            onDismissRequest = { bulkDialogOpen = false; pendingSelection = null },
            title = { Text("确认批量修改分类") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("已选择「$selectedLabel」，将按「$scopeLabel」执行。")
                    if (applyScope == "MERCHANT") {
                        val restoring = pendingSelection.isNullOrEmpty()
                        Text(
                            when {
                                !merchantLearningEnabled && restoring ->
                                    "设置里的「按商户记住分类」已关闭：本次只把现有记录恢复成自动分类。"
                                !merchantLearningEnabled ->
                                    "设置里的「按商户记住分类」已关闭：本次只改现有记录，不会记住以后。"
                                restoring ->
                                    "同时会取消「${event.merchant.trim()}」的记住分类，以后导入不再自动套用。"
                                else ->
                                    "同时会记住「${event.merchant.trim()}」：以后导入的同商户交易自动用这个分类。"
                            },
                            Modifier.testTag("bulk-merchant-remember"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val preview = bulkPreview
                    when {
                        bulkPreviewLoading -> Text("正在统计影响面…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        preview != null -> {
                            Text(
                                "影响 ${preview.affectedCount} 笔交易 · 期间 ${preview.spanLabel}",
                                Modifier.testTag("bulk-preview-count"),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            if (preview.manualCount > 0) {
                                Text(
                                    "其中 ${preview.manualCount} 笔已有手动分类，会被这次选择覆盖。",
                                    Modifier.testTag("bulk-preview-manual"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                        else -> Text("可能跨月份和平台。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        "批量修改只改用途标签，不改原始金额与记录；确认后会写入并可在交易详情里再次修改。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = ::commitSelection, enabled = editResult !is EditResult.Loading) { Text("应用") }
            },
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
    /**
     * v0.16.2：分类弹窗专用 —— 选「同商户全部交易」等于勾选「应用到所有商户」，
     * 会把这个商户记进「按商户记住分类」，以后导入自动套用。别的弹窗传 false。
     */
    rememberMerchantOnBulk: Boolean = false,
    /** 「按商户记住分类」总开关；关闭时只改现有记录，不写记忆。 */
    merchantLearningEnabled: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    val options = buildList {
        add("CURRENT" to "仅当前交易")
        if (enabledMerchant && merchant != null) {
            add(
                "MERCHANT" to if (rememberMerchantOnBulk) {
                    "同商户全部交易 · $merchant（以后自动套用）"
                } else {
                    "同商户全部交易 · $merchant"
                },
            )
        }
        if (enabledCategory && category != null) add("CATEGORY" to "当前分类全部交易 · $category")
    }
    val label = options.firstOrNull { it.first == scope }?.second ?: options.first().second
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("应用范围", style = MaterialTheme.typography.labelMedium)
        Box {
            // 审计 U-01：应用范围是同一层级的下拉动作，与筛选菜单共用次按钮造型。
            PButtonSecondary(
                onClick = {
                    // 即使只有一个批量目标也先展开选择器，避免一次点击隐式改变应用范围。
                    expanded = true
                },
                modifier = Modifier.fillMaxWidth()
                    .testTag(if (enabledMerchant) "bulk-merchant-category" else "bulk-category-category"),
            ) {
                Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                LedgerChevron(false)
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
            when {
                scope == "CURRENT" && rememberMerchantOnBulk ->
                    "只改这一笔：不记住商户，也不动同商户的其它记录和以后导入。"
                scope == "CURRENT" -> "默认只修改当前交易；批量范围会在选择分类后再次确认。"
                scope == "MERCHANT" && rememberMerchantOnBulk && merchantLearningEnabled ->
                    "会记住这个商户：本次同商户记录一起改，以后导入的新交易也自动套用（可在设置里关掉）。"
                scope == "MERCHANT" && rememberMerchantOnBulk ->
                    "只改现有记录：设置里的「按商户记住分类」已关闭，以后导入不会自动套用。"
                else -> "批量操作仅作用于上述范围，原始金额与账单记录保持不变。"
            },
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

/**
 * v0.12 拆分项：窄屏/大字体下改为上下两行（审计 D-09），金额带币种单位与就地校验（D-10）。
 * 第一行：分类下拉 + 删除；第二行：金额输入 + 币种后缀 + 错误说明。
 */
@Composable
private fun SplitRow(
    index: Int,
    draft: SplitDraft,
    currency: String,
    customCategories: List<CustomCategory>,
    onCategory: (String) -> Unit,
    onAmount: (String) -> Unit,
    onRemove: () -> Unit,
) {
    val amountError = AmountSplitRules.inputError(draft.amountText, currency)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .testTag("split-row-$index"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            var menuOpen by remember(draft.key) { mutableStateOf(false) }
            Box(Modifier.weight(1f)) {
                Surface(
                    onClick = { menuOpen = true },
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            categoryLabelOf(draft.categoryId, customCategories),
                            Modifier.padding(vertical = 12.dp).weight(1f, fill = false),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        LedgerChevron(false)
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
            IconButton(onClick = onRemove, modifier = Modifier.testTag("split-remove-$index")) {
                Text("✕", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ProtoTextField(
                value = draft.amountText,
                onValueChange = onAmount,
                modifier = Modifier.weight(1f).testTag("split-amount-$index"),
                singleLine = true,
                isError = amountError != null,
                label = { Text("金额") },
                supportingText = if (amountError != null) {
                    { Text(amountError, style = MaterialTheme.typography.bodySmall) }
                } else {
                    null
                },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal),
            )
            Text(
                currency,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("split-currency-$index"),
            )
        }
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
    /** 审计 D-12 / P0-07：保存失败时把结果留在原处说明，不关闭弹窗。 */
    errorMessage: String? = null,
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
        if (distinct.size < 2) {
            return@run false
        }
        if (cats.any { it.isBlank() }) return@run false
        if (cats.distinct().size != cats.size) return@run false
        if (drafts.any { draft ->
                val a = AmountSplitRules.parse(draft.amountText)
                a == null || a.signum() <= 0 || AmountSplitRules.inputError(draft.amountText, event.currency) != null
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

    // 审计 §9.3：走统一的编辑弹窗骨架（标题+交易摘要 / 结果状态 / 底部固定操作区）。
    TransactionEditSheetScaffold(
        title = "分类拆分",
        event = event,
        scope = ProtoSheetScope(onDismiss = ::requestDismiss),
        editResult = when {
            saving -> EditResult.Loading
            errorMessage != null -> EditResult.Error(errorMessage)
            else -> EditResult.Idle
        },
        errorTestTag = "split-error",
        footer = {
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
                },
                enabled = canSave && !saving,
                modifier = Modifier.fillMaxWidth().testTag("split-save"),
            ) { Text(if (saving) "正在保存…" else "完成拆分") }

            LedgerPair(
                minimumStart = 150.dp,
                centered = true,
                alignEndWhenStacked = false,
                start = {
                    PButtonSecondary(
                        onClick = { restoreDialog = true },
                        enabled = !saving,
                    ) { Text("恢复整笔单分类") }
                },
                end = {
                    TextButton(onClick = ::requestDismiss, shape = RoundedCornerShape(12.dp)) {
                        Text("取消", color = MaterialTheme.colorScheme.primary)
                    }
                },
            )
        },
    ) {
        if (total == null || total.signum() <= 0) {
            Text("该笔交易金额无法解析，无法拆分。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }

        drafts.forEachIndexed { index, draft ->
            SplitRow(
                index = index,
                draft = draft,
                currency = event.currency,
                customCategories = customCategories,
                onCategory = { id -> dirty = true; drafts[index] = drafts[index].withCategory(id) },
                onAmount = {
                    dirty = true
                    // 审计 D-10：不再靠字符过滤"看起来合法"，而是保留输入并就地校验。
                    drafts[index] = drafts[index].withAmount(AmountSplitRules.normalizeInput(it, event.currency))
                },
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
        if (remaining == null || remaining.signum() != 0) {
            Text(
                when {
                    remaining == null -> "原金额无法解析"
                    remaining.signum() > 0 -> "剩余待分配 ${AmountSplitRules.format(remaining)}"
                    else -> "已超出原金额 ${AmountSplitRules.format(remaining.abs())}"
                },
                modifier = Modifier.fillMaxWidth().testTag("split-remaining"),
                style = MaterialTheme.typography.bodySmall,
                color = remainingColor,
            )
        }
        // 保存失败的错误由 §9.3 骨架在底部固定区显示（tag split-error），这里不再重复。
        Text("拆分只用于分类统计展示，原始账单/金额/记录保持不变。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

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

/** 大小写不敏感高亮搜索关键词；未搜索或无命中时零额外样式，保持语义文本完全不变。 */
internal fun highlightSearchMatches(
    text: String,
    query: String,
    highlightBackground: Color,
    highlightForeground: Color,
): AnnotatedString {
    val needle = query.trim()
    if (needle.isEmpty() || text.isEmpty()) return AnnotatedString(text)
    val first = text.indexOf(needle, ignoreCase = true)
    if (first < 0) return AnnotatedString(text)
    return buildAnnotatedString {
        var cursor = 0
        var match = first
        while (match >= 0) {
            if (match > cursor) append(text.substring(cursor, match))
            withStyle(
                SpanStyle(
                    background = highlightBackground,
                    color = highlightForeground,
                    fontWeight = FontWeight.SemiBold,
                ),
            ) {
                append(text.substring(match, match + needle.length))
            }
            cursor = match + needle.length
            match = text.indexOf(needle, startIndex = cursor, ignoreCase = true)
        }
        if (cursor < text.length) append(text.substring(cursor))
    }
}
