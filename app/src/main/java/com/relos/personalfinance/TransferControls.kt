package com.relos.personalfinance

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relos.personalfinance.data.CategoryBulkPreview
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.LedgerViewOptions
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.SelfTransferRules
import com.relos.personalfinance.data.TransactionSummary
import com.relos.personalfinance.data.SummaryMode

/**
 * 收支汇总卡（审计 §1 / §9.2 第 4 段）。
 *
 * 设计约束：
 * - 卡片**只展示**口径，不再放「排除本人互转 / 按净额折叠退款」勾选 —— 这两个开关是列表级的
 *   显示规则，统一在账单页那一行（[TransactionsScreen] 的「交易显示规则」）里三选一（P0-01 / P0-02）。
 * - 首屏只保留「收入 / 净支出」两个大数字 + 参与笔数；币种、本金、待匹配退款、归并来源等技术性
 *   小字全部收进「统计口径」说明（L-10），不再和大数字抢空间（§1 第 11 行）。
 * - 收起/展开由卡片下方那条分界线主导；卡片上只保留一个可点击的「收起/展开」按钮（P1：不并列多套手势）。
 * - 显示金额严格等于计算器的 `incomeDecimal / expenseDecimal`，UI 永不加回本金（P0-04）。
 */
@Composable
internal fun FlowSummaryCard(summary: TransactionSummary?, loading: Boolean,
    mode: SummaryMode = SummaryMode.PERSONAL, onModeChange: (SummaryMode) -> Unit = {}, scopeLabel: String = "当前筛选范围",
    fxPanel: FxPanelState? = null, onFxOpen: () -> Unit = {}, onFxClear: () -> Unit = {},
    compact: Boolean = false, onCompactChange: (Boolean) -> Unit = {},
    viewOptions: LedgerViewOptions = LedgerViewOptions.DEFAULT) {
    var showScope by remember { mutableStateOf(false) }
    var modeMenu by remember { mutableStateOf(false) }
    val currency = summary?.currencies?.firstOrNull { it.currency == "CNY" }
        ?: summary?.currencies?.firstOrNull()
    val converted = fxPanel?.result?.takeIf { !fxPanel.loading }
    val noFxCoverage = converted != null && converted.convertedCount == 0 && converted.missingCount > 0
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)
            .testTag(if (compact) "summary-card-compact" else "summary-card-expanded"),
        shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box {
                    TextButton(onClick = { modeMenu = true }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Text(if (mode == SummaryMode.PERSONAL) "消费收支 ⌄" else "资金流水 ⌄", fontWeight = FontWeight.Medium)
                    }
                    DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                        DropdownMenuItem(text = { Text("消费收支：剔除本金划转") }, onClick = { onModeChange(SummaryMode.PERSONAL); modeMenu = false })
                        DropdownMenuItem(text = { Text("资金流水：查看原始进出") }, onClick = { onModeChange(SummaryMode.CASH_FLOW); modeMenu = false })
                    }
                }
                if (!compact && summary != null && summary.currencies.size > 1 && converted == null) {
                    Text("${summary.currencies.size} 种币种", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = { onCompactChange(!compact) },
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    modifier = Modifier
                        .testTag("summary-collapse-toggle")
                        .semantics { contentDescription = if (compact) "展开统计与筛选" else "收起统计与筛选" },
                ) { Text(if (compact) "展开" else "收起", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (!compact) {
                // 当前显示规则只用一行文字说明，切换入口在账单页的「交易显示规则」里（避免两处口径打架）。
                Text(
                    "${viewOptions.selfTransfer.label} · ${viewOptions.refund.label}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("summary-visibility-rule"),
                )
            }
            if (loading || summary == null) {
                Text("正在计算当前筛选范围…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                if (currency == null) {
                    Text("当前范围暂无可统计收支", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    if (converted == null && summary.currencies.size > 1) {
                        MultiCurrencySummaryRows(summary.currencies, mode)
                    } else {
                        // 本金划转始终是独立桶；消费收支卡只显示计算器的 income/expense，
                        // 不能因为取消“排除本人互转”而由 UI 擅自把 capital 加回消费金额。
                        val displayIncome = currency.incomeDecimal
                        val displayExpense = currency.expenseDecimal
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text((if (mode == SummaryMode.PERSONAL) "收入" else "流入") + if (compact && converted?.missingCount?.let { it > 0 } == true) "（部分）" else "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(if (noFxCoverage) "—" else TransactionPresentation.currencyAmount(converted?.incomeDecimal ?: displayIncome, converted?.targetCurrency ?: currency.currency), color = MaterialTheme.colorScheme.primary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Column(Modifier.weight(1f)) {
                                Text((if (mode == SummaryMode.PERSONAL) "净支出" else "流出") + if (compact && converted?.missingCount?.let { it > 0 } == true) "（部分）" else "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(if (noFxCoverage) "—" else TransactionPresentation.currencyAmount(converted?.expenseDecimal ?: displayExpense, converted?.targetCurrency ?: currency.currency), fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    // 参与笔数是「金额与列表条数是否一致」的锚点（P0-10 / L-06）。
                    // 收起态只保留收入/支出两个数字（审计 §1：首屏不被说明文字挤占），
                    // 展开后在卡片内给出口径锚点与排除明细。
                    if (!compact) {
                        Text(
                            "参与 ${summary.includedCount} 笔 · 排除本人互转 ${summary.excludedSelfTransferCount} 笔",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (mode == SummaryMode.PERSONAL && summary.excludedCapitalTransferCount > 0) {
                        // 本金只给一行提示，具体金额放到说明里（P0-04：不加回消费金额，但要说清去哪了）。
                        Text(
                            "单列资金划转 ${summary.excludedCapitalTransferCount} 笔 · 待匹配退款 ${summary.pendingRefundCount} 笔",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!compact) {
                        if (converted == null && summary.currencies.size > 1) Text("共 ${summary.currencies.size} 种币种，分别展示；统一折算后可查看人民币合计。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (converted != null) Text(if (converted.missingCount == 0) "已折算为${if (converted.targetCurrency == "CNY") "人民币 CNY" else converted.targetCurrency} · 按交易日参考价" else "仅已折算 ${converted.convertedCount} 笔 · ${converted.missingCount} 笔未折算", style = MaterialTheme.typography.labelSmall, color = if (converted.missingCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    }
                }
            }
            if (!compact) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onFxOpen, modifier = Modifier.weight(1f)) { Text(if (fxPanel?.loading == true) "正在获取历史汇率…" else if (converted != null) "查看 / 设置折算" else "统一币种（历史汇率）", style = MaterialTheme.typography.bodySmall) }
                    if (fxPanel != null) TextButton(onClick = onFxClear) { Text("取消折算，恢复原币金额", style = MaterialTheme.typography.bodySmall) }
                }
                fxPanel?.error?.let { Text("折算未完成，仍按原币显示", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
                Text(
                    "上滑交易列表收起为仅收入/支出 · 回到列表顶部恢复完整标题与筛选",
                    Modifier.testTag("summary-scroll-hint").padding(vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // 技术术语与明细（币种/本金/未匹配退款/归并来源/口径）统一收进这一个入口（L-10）。
                Text(
                    "统计口径与排除明细…",
                    Modifier.clickable { showScope = true }.padding(vertical = 2.dp).testTag("summary-scope-link"),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (showScope) AlertDialog(
        onDismissRequest = { showScope = false }, title = { Text("统计口径") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("$scopeLabel。汇总筛选范围全部匹配记录，每种币种单算；全部月份可能覆盖数个月。")
                Text("当前显示规则：${viewOptions.selfTransfer.label} · ${viewOptions.refund.label}。列表条数与这里的金额使用同一套规则，所以「参与笔数」始终能和列表对上。")
                Text("消费收支：朝朝宝等明确申赎、充值提现和信用卡还款单列，不把本金反复转入转出当收入和消费。普通转账不会凭金额或店名自动认定本人互转。")
                Text("退款：按净额折叠时，部分退款的退款行折叠进原消费、原消费显示净支出；累计退款盖满原付款的整组才隐藏。显示原始退款行时，退款行与原消费各自出现。")
                if (mode == SummaryMode.PERSONAL) currency?.let { c ->
                    Text("${c.currency} 本金/资金划转流入：${TransactionPresentation.currencyAmount(c.capitalInDecimal, c.currency)}\n本金/资金划转流出：${TransactionPresentation.currencyAmount(c.capitalOutDecimal, c.currency)}\n方向未注明的资金划转：${TransactionPresentation.currencyAmount(c.capitalUnknownDecimal, c.currency)}\n未匹配退款：${TransactionPresentation.currencyAmount(c.pendingRefundDecimal, c.currency)}", color = MaterialTheme.colorScheme.primary)
                }
                Text("资金流水：按各条记录的原始日期、方向和原额展示进出，包含本金和退款，不把退款净抵到过去月份；已确认的跨来源同笔仍只计一次。")
                if (summary != null) {
                    Text("未计入：已抵扣退款 ${summary.excludedReconciledCount} 笔 · 已归并来源 ${summary.deduplicatedSourceCount} 笔 · 待核对或未完成 ${summary.excludedUncertainCount} 笔 · 单列资金划转 ${summary.excludedCapitalTransferCount} 笔 · 待匹配退款 ${summary.pendingRefundCount} 笔。")
                }
                Text("未自动匹配的跨来源记录仍可能重复，可在交易整理里自动匹配或手动确认。默认各币种分别统计；开启统一折算后按交易日参考汇率合计，不代表完整余额或投资收益。")
                Text("已识别的本金划转在消费口径中始终单列，不受互转规则影响；需要查看这些资金移动时切换“资金流水”。统一折算只改变当前汇总显示，不改原币账单。")
            }
        },
        confirmButton = { TextButton(onClick = { showScope = false }) { Text("知道了") } },
    )
}

@Composable
private fun MultiCurrencySummaryRows(
    currencies: List<com.relos.personalfinance.data.CurrencySummary>,
    mode: SummaryMode,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        currencies.forEach { item ->
            // 各币种消费收支同样不把 capitalIn/capitalOut 加回展示金额。
            val displayIncome = item.incomeDecimal
            val displayExpense = item.expenseDecimal
            Row(
                Modifier.fillMaxWidth().testTag("summary-currency-${item.currency}"),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(item.currency, Modifier.width(48.dp), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                Column(Modifier.weight(1f)) {
                    Text(if (mode == SummaryMode.PERSONAL) "收入" else "流入", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(TransactionPresentation.currencyAmount(displayIncome, item.currency), color = MaterialTheme.colorScheme.primary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                }
                Column(Modifier.weight(1f)) {
                    Text(if (mode == SummaryMode.PERSONAL) "净支出" else "流出", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(TransactionPresentation.currencyAmount(displayExpense, item.currency), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SelfTransferSheet(
    event: EventWithProvenance,
    onDismiss: () -> Unit,
    onSelectForMerchant: ((SelfTransferDecision?) -> Unit)? = null,
    /** 审计 D-07：批量范围的影响笔数预览（为空时只说明范围）。 */
    onBulkPreview: (suspend (String) -> CategoryBulkPreview)? = null,
    onSelect: (SelfTransferDecision?) -> Unit,
) {
    val suggestion = SelfTransferRules.suggestion(event)
    val selfStatus = com.relos.personalfinance.data.SelfTransferProjection.of(event)
    val automaticSelf = selfStatus.isAutomaticOnly && selfStatus.isSelf
    var transferScope by rememberSaveable(event.eventId) { mutableStateOf("CURRENT") }
    var pendingDecision by remember { mutableStateOf<SelfTransferDecision?>(null) }
    var bulkConfirmOpen by remember { mutableStateOf(false) }
    var bulkPreview by remember(event.eventId) { mutableStateOf<CategoryBulkPreview?>(null) }
    var bulkPreviewLoading by remember(event.eventId) { mutableStateOf(false) }
    LaunchedEffect(bulkConfirmOpen, transferScope, event.eventId) {
        if (!bulkConfirmOpen) return@LaunchedEffect
        val loader = onBulkPreview
        if (loader == null) {
            bulkPreview = null
            return@LaunchedEffect
        }
        bulkPreviewLoading = true
        bulkPreview = runCatching { loader(event.merchant.trim()) }.getOrNull()
        bulkPreviewLoading = false
    }
    fun choose(decision: SelfTransferDecision?) {
        if (transferScope == "MERCHANT" && event.merchant.trim().isNotEmpty() && onSelectForMerchant != null) {
            pendingDecision = decision
            bulkConfirmOpen = true
        } else {
            onSelect(decision)
        }
    }
    // 审计 §9.3：与分类 / 拆分弹窗共用同一个编辑协议（标题 + 交易摘要 + 固定底部操作区）。
    TransactionEditSheetScaffold(
        title = "自己账户间转账",
        event = event,
        scope = ProtoSheetScope(onDismiss = onDismiss),
        // 底部固定区就是这个弹窗的主操作 —— 否决/确认不随内容滚动，
        // 窄屏（含 320dp 宽的 Robolectric）也永远点得到（审计 R-08）。
        footer = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TransferDecisionButton(
                    title = "确认为本人账户互转",
                    selected = event.selfTransferDecision == "SELF" || automaticSelf,
                    onClick = { choose(SelfTransferDecision.SELF) },
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PButtonSecondary(
                        onClick = { choose(SelfTransferDecision.NOT_SELF) },
                        modifier = Modifier.weight(1f),
                    ) { Text(if (event.selfTransferDecision == "NOT_SELF") "已确认非本人 ✓" else "不是本人互转") }
                    PButtonQuiet(onClick = { choose(null) }, modifier = Modifier.weight(1f)) { Text("恢复自动提示") }
                }
            }
        },
    ) {
        if (automaticSelf) {
            Text("已按账单规则自动识别为本人互转；当前仅是读取时投影，尚未写入手动标记。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        } else if (suggestion != null) {
            Text("待确认提示：$suggestion", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        Text("用于自己不同账户之间的资金移动，例如银行卡与微信零钱之间转钱。用途分类仍单独保留。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        EditScopeSelector(
            scope = transferScope,
            onScope = { transferScope = it },
            merchant = event.merchant.trim().takeIf { it.isNotEmpty() },
            category = null,
            enabledMerchant = onSelectForMerchant != null,
            enabledCategory = false,
        )
        // 审计 D-07：批量标记必须看清影响范围，确认前给出笔数与后果。
        if (transferScope == "MERCHANT") {
            Text(
                "确认后会作用于该商户的全部交易，可能跨月份和平台。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text("未确认的疑似互转不会自动排除。若转出和转入各有一条记录，请分别标记。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (bulkConfirmOpen) {
        AlertDialog(
            onDismissRequest = { bulkConfirmOpen = false },
            title = { Text("确认批量标记") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("将把商户「${event.merchant.trim()}」的全部交易标记为${when (pendingDecision) {
                        SelfTransferDecision.SELF -> "本人互转"
                        SelfTransferDecision.NOT_SELF -> "非本人互转"
                        null -> "恢复自动提示"
                    }}，这会影响统计口径。")
                    val preview = bulkPreview
                    when {
                        bulkPreviewLoading -> Text("正在统计影响面…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        preview != null && preview.affectedCount > 0 -> {
                            Text(
                                "影响 ${preview.affectedCount} 笔交易，可能跨月份和平台。",
                                Modifier.testTag("transfer-bulk-preview-count"),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            if (preview.manualCount > 0) {
                                Text(
                                    "其中 ${preview.manualCount} 笔已有人工标记，会被这次选择覆盖。",
                                    Modifier.testTag("transfer-bulk-preview-manual"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                        else -> Text("可能跨月份和平台。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (pendingDecision == SelfTransferDecision.SELF) {
                        Text(
                            "已参与退款或跨来源关联的记录会被拒绝改动，需要先取消关联。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    bulkConfirmOpen = false
                    onSelectForMerchant?.invoke(pendingDecision)
                }) { Text("确认") }
            },
            dismissButton = { TextButton(onClick = { bulkConfirmOpen = false }) { Text("返回") } },
        )
    }
}

/** 固定底部操作区里的主决定按钮：整行可点、带单选标记，窄屏也始终可见。 */
@Composable
private fun TransferDecisionButton(title: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = 4.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = null)
            Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        }
    }
}
