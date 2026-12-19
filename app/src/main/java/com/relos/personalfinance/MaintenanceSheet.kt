package com.relos.personalfinance

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.reanalysis.ReanalysisChange
import com.relos.personalfinance.data.reanalysis.ReanalysisPlan
import com.relos.personalfinance.data.reanalysis.ReanalysisResult
import com.relos.personalfinance.data.reanalysis.ReanalysisSummary
import com.relos.personalfinance.data.reanalysis.ReanalysisTier
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 审计 U-16 / L-04 / L-09 / U-10：
 * 「补全交易说明」「招行信用卡年份复查」这类维护动作原来挤在账单页顶部当常驻横幅，
 * 既占用首屏又把技术术语摊在主任务上。这里集中到「数据维护与诊断」：
 *  - 只在用户主动进入时展示；
 *  - 每次执行结果留一条记录（可回看最近 20 次），不会被下一条提示覆盖；
 *  - 危险/不可逆的数据操作不放在这里，避免与维护动作混淆。
 *
 * v0.14（规格 §5.6）新增「重新分析历史账单」：先只读预览，再让用户逐项确认后才写库。
 * 顺序刻意是「预览 → 勾选 → 应用」，界面上没有一步到位的按钮。
 */
@Composable
internal fun MaintenanceSheet(
    state: MainUiState,
    records: List<MaintenanceRecord>,
    onDismiss: () -> Unit,
    onRun: () -> Unit,
    reanalysisBusy: Boolean = false,
    reanalysisPlan: ReanalysisPlan? = null,
    reanalysisSelection: Set<String> = emptySet(),
    reanalysisResult: ReanalysisResult? = null,
    onPreviewReanalysis: () -> Unit = {},
    onToggleReanalysis: (String) -> Unit = {},
    onSelectAllReanalysis: () -> Unit = {},
    onClearReanalysisSelection: () -> Unit = {},
    onDismissReanalysis: () -> Unit = {},
    onApplyReanalysis: () -> Unit = {},
    onRestoreReanalysis: () -> Unit = {},
    reanalysisSelectionSummary: ReanalysisSummary? = null,
) {
    ProtoSheet(
        scope = ProtoSheetScope(onDismiss = onDismiss),
        title = { Text("数据维护与诊断", style = MaterialTheme.typography.titleLarge) },
        foot = {
            if (reanalysisPlan != null) {
                PButtonPrimary(
                    onClick = onApplyReanalysis,
                    enabled = !reanalysisBusy && reanalysisSelection.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().testTag("reanalysis-apply"),
                ) { Text("应用所选（${reanalysisSelection.size} 项）") }
            } else {
                PButtonPrimary(
                    onClick = onRun,
                    enabled = !state.enrichmentBusy,
                    modifier = Modifier.fillMaxWidth().testTag("maintenance-run"),
                ) { Text(if (state.enrichmentBusy) "正在检查…" else "补全说明并修复日期") }
            }
        },
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = 26.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "这里的动作只补全说明、修复已知的日期与收支方向问题，不会删除交易，也不会改写原始账单。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.enrichmentBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("当前状态", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Text(
                        when {
                            state.enrichmentBusy -> "正在补全交易说明并复查年份…"
                            !state.enrichmentNotice.isNullOrBlank() -> state.enrichmentNotice
                            else -> "本次运行还没有需要报告的问题。"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("maintenance-status"),
                    )
                }
            }
            ReanalysisSection(
                busy = reanalysisBusy,
                plan = reanalysisPlan,
                selection = reanalysisSelection,
                result = reanalysisResult,
                onPreview = onPreviewReanalysis,
                onToggle = onToggleReanalysis,
                onSelectAll = onSelectAllReanalysis,
                onClear = onClearReanalysisSelection,
                onDismissPlan = onDismissReanalysis,
                onApply = onApplyReanalysis,
                onRestore = onRestoreReanalysis,
                selectionSummary = reanalysisSelectionSummary,
            )
            Text("处理记录（永久保留）", style = MaterialTheme.typography.titleMedium)
            if (records.isEmpty()) {
                Text(
                    "尚无记录。执行一次检查后，这里会保留最近 100 条结果，重启应用也不会清空。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("maintenance-empty"),
                )
            } else {
                records.forEachIndexed { index, record ->
                    if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            timeLabel(record.atEpochMs),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(record.title, style = MaterialTheme.typography.bodyMedium)
                            Text(record.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            Text(
                "记录会永久保留（最近 100 条），重启应用后仍可回看；长期凭证仍建议保留原始账单文件。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 「重新分析历史账单（先预览）」区块（规格 §5.6）。
 *
 * 界面只承担三件事：**说清楚会发生什么**、**把每一项的改动和理由摆出来**、
 * **让用户逐条确认**。判定与写入全在 [com.relos.personalfinance.data.reanalysis.HistoricalReanalysisRepository]，
 * 这里不重算、不猜金额。
 */
@Composable
private fun ReanalysisSection(
    busy: Boolean,
    plan: ReanalysisPlan?,
    selection: Set<String>,
    result: ReanalysisResult?,
    onPreview: () -> Unit,
    onToggle: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClear: () -> Unit,
    onDismissPlan: () -> Unit,
    onApply: () -> Unit,
    onRestore: () -> Unit,
    selectionSummary: ReanalysisSummary? = null,
) {
    Text("重新分析历史账单（先预览）", style = MaterialTheme.typography.titleMedium)
    Text(
        "根据当前解析器和规则重新检查历史账单、关联与有效性，不会未经确认覆盖手动修改。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("reanalysis-subtitle"),
    )
    Text(
        "预览不改任何数据；应用前会自动备份数据库，按你的勾选只改这几项，并保留可撤销记录。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PButtonSecondary(
            onClick = onPreview,
            enabled = !busy,
            modifier = Modifier.weight(1f).testTag("reanalysis-preview"),
        ) { Text(if (busy) "正在扫描…" else "扫描并预览") }
        PButtonSecondary(
            onClick = onDismissPlan,
            enabled = !busy && plan != null,
            modifier = Modifier.weight(1f).testTag("reanalysis-dismiss"),
        ) { Text("关闭预览") }
    }
    if (plan == null) {
        PButtonPrimary(
            onClick = onApply,
            enabled = false,
            modifier = Modifier.fillMaxWidth().testTag("reanalysis-apply"),
        ) { Text("应用所选（0 项）") }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    result?.let { done ->
        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("上次重算结果", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(done.message, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("reanalysis-result"))
                if (done.backupUri.isNotBlank()) {
                    Text(
                        "已备份数据库：${done.backupUri.substringAfterLast('/')}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // 规格 §5.6「撤销本次操作（可用时）」：只对刚应用且尚未撤销的这次修复开放。
                // 之后又被人工改过的行，仓库会整组拒绝回滚并说明原因，这里不做乐观假设。
                if (done.applied > 0 && !done.message.startsWith("已撤销")) {
                    TextButton(
                        onClick = onRestore,
                        enabled = !busy,
                        modifier = Modifier.testTag("reanalysis-restore"),
                    ) { Text("撤销本次操作") }
                }
            }
        }
    }
    plan?.let { current -> ReanalysisPlanBody(current, selection, onToggle, onSelectAll, onClear, selectionSummary = selectionSummary) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReanalysisPlanBody(
    plan: ReanalysisPlan,
    selection: Set<String>,
    onToggle: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClear: () -> Unit,
    selectionSummary: ReanalysisSummary? = null,
) {
    var expandedKinds by remember { mutableStateOf(setOf<String>()) }
    // 规格 §5.6「按问题类型展开」：分组是本地 UI 状态，不写库、不影响勾选。
    val onToggleGroup: (String) -> Unit = { kind ->
        expandedKinds = if (kind in expandedKinds) expandedKinds - kind else expandedKinds + kind
    }
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("预览结果 · 已选 ${selection.size} 项", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Text(
                "扫描 ${plan.scannedEvents} 笔（${plan.scannedDocuments} 份账单）：" +
                    "可安全应用 ${plan.safeAutomatic.size} 项、" +
                    "需你确认 ${plan.needsReview.size} 项、" +
                    "无法自动处理 ${plan.blocked.size} 项、" +
                    "无需修改 ${plan.noChange.size} 项。",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("reanalysis-summary"),
            )
            Text(
                "个人支出 ${plan.summaryBefore.personalExpenseDecimal} → ${plan.summaryAfterPreview.personalExpenseDecimal}；" +
                    "现金流出 ${plan.summaryBefore.cashFlowDecimal} → ${plan.summaryAfterPreview.cashFlowDecimal}（同口径推演）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (selectionSummary != null) {
                // 规格 §5.4-6：这一行只算**已勾选**的项，勾选一变就重算。
                Text(
                    "按当前勾选：个人支出 ${plan.summaryBefore.personalExpenseDecimal} → " +
                        "${selectionSummary.personalExpenseDecimal}；现金流出 ${plan.summaryBefore.cashFlowDecimal} → " +
                        "${selectionSummary.cashFlowDecimal}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("reanalysis-selected-summary"),
                )
            }
            plan.errors.forEach { message ->
                Text(message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            }
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PButtonSecondary(onClick = onSelectAll, modifier = Modifier.testTag("reanalysis-select-all")) {
                    Text("全选可处理项")
                }
                PButtonSecondary(onClick = onClear, modifier = Modifier.testTag("reanalysis-clear")) {
                    Text("取消全选")
                }
            }
            val applicable = plan.applicable
            if (applicable.isEmpty()) {
                Text(
                    "没有需要修改的项。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("reanalysis-no-change"),
                )
            } else {
                // 规格 §5.6「按问题类型展开」：先按改动类型分组，每组给出条数与可展开入口，
                // 用户不必在几百行里翻找；展开后**全部**逐条列出（不再只显示前 20 条）。
                val groups = applicable.groupBy { it.changeKind }.toList()
                    .sortedByDescending { (_, items) -> items.size }
                groups.forEach { (kind, items) ->
                    val expanded = kind in expandedKinds
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                changeKindLabel(kind),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.testTag("reanalysis-group-$kind"),
                            )
                            Text(
                                "${items.size} 项 · ${tierLabel(items.first().tier)}" +
                                    if (items.any { !it.conflict }) "" else " · 含受保护项",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = { onToggleGroup(kind) },
                            modifier = Modifier.testTag("reanalysis-group-toggle-$kind"),
                        ) { Text(if (expanded) "收起" else "展开") }
                    }
                    if (expanded) {
                        items.forEach { change ->
                            ReanalysisChangeRow(change, change.changeId in selection, onToggle)
                        }
                    }
                }
            }
        }
    }
}

/** 规格 §5.6：问题类型的中文名（与实现种类一一对应，未知种类原样显示）。 */
private fun changeKindLabel(kind: String): String = when (kind) {
    "MARK_INVALID" -> "标为无效（不计入收支）"
    "RESTORE_VALID" -> "恢复有效（重新计入收支）"
    "DUPLICATE_SOURCE_CANDIDATE" -> "重复账单（仅保留一条）"
    "SELF_TRANSFER_TO_NOT_SELF" -> "本人互转改回「不是互转」"
    "SELF_TRANSFER" -> "本人互转（不计入个人收支）"
    "RECONCILE_REFUND_LINKS" -> "重新核对退款抵扣关联"
    "RECONCILE_CROSS_SOURCE_LINKS" -> "重新核对跨来源（同一笔交易）关联"
    "MODULE_NOT_IMPLEMENTED" -> "尚未接入重算"
    "SKIPPED_SOURCE_UNAVAILABLE" -> "无法复核（源文件缺失或已变更）"
    "POSTING_TRUTH" -> "资金是否真实发生（无需修改）"
    else -> kind
}

private fun tierLabel(tier: ReanalysisTier): String = when (tier) {
    ReanalysisTier.SAFE_AUTOMATIC -> "可安全应用"
    ReanalysisTier.REVIEW_REQUIRED -> "需要你确认"
    ReanalysisTier.BLOCKED -> "无法自动修复"
    ReanalysisTier.NO_CHANGE -> "无需修改"
}

@Composable
private fun ReanalysisChangeRow(change: ReanalysisChange, selected: Boolean, onToggle: (String) -> Unit) {
    val label = when (change.changeKind) {
        "MARK_INVALID" -> "标为无效（不计入收支）"
        "RESTORE_VALID" -> "恢复有效（重新计入收支）"
        "DUPLICATE_SOURCE_CANDIDATE" -> if ("DUPLICATE_EXACT" in change.reasonCodes) {
            // 规格 §5.4-3：按证据强度区分确定重复与疑似重复。
            "重复来源·确定（同一交易单号）"
        } else {
            "重复来源·疑似（同日同额，需你判断）"
        }
        "SELF_TRANSFER_TO_NOT_SELF" -> "本人互转改回「不是互转」"
        "SELF_TRANSFER" -> "本人互转（不计入个人收支）"
        "MODULE_NOT_IMPLEMENTED" -> "尚未接入重算"
        "SKIPPED_SOURCE_UNAVAILABLE" -> "源文件缺失或已变更"
        else -> change.changeKind
    }
    val detail = buildString {
        append(label)
        // 规格 §5.4-7：候选必须能看出「哪来的一笔、什么时候、多少钱、来自哪个文件」，
        // 而不是只给一个事件 ID 尾号。
        val evidence = evidenceOf(change.beforeJson)
        evidence?.let { append(" · ").append(it) }
        if (change.reasonCodes.isNotEmpty()) append(" · ").append(change.reasonCodes.take(2).joinToString(","))
        if (change.requiresHumanApproval) append(" · 需确认")
    }
    Surface(
        onClick = { onToggle(change.changeId) },
        modifier = Modifier.fillMaxWidth().testTag("reanalysis-change-${change.changeId}"),
        shape = RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Text(
            (if (selected) "✓ " else "○ ") + detail,
            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            style = MaterialTheme.typography.bodySmall,
            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** 从预览计划的证据 JSON 里拼出「日期 商户 金额 · 文件」；解析失败时返回 null。 */
internal fun evidenceOf(beforeJson: String): String? {
    if (beforeJson.isBlank()) return null
    val json = runCatching { org.json.JSONObject(beforeJson) }.getOrNull() ?: return null
    val merchant = json.optString("merchant").ifBlank { json.optString("product") }
    val amount = json.optString("amount")
    val currency = json.optString("currency")
    val occurredAt = json.optString("occurredAt")
    val fileName = json.optString("fileName")
    val provider = json.optString("providerId")
    val parts = listOfNotNull(
        occurredAt.take(10).takeIf { it.isNotBlank() },
        merchant.takeIf { it.isNotBlank() },
        amount.takeIf { it.isNotBlank() }?.let { if (currency.isBlank()) it else "$it $currency" },
        provider.takeIf { it.isNotBlank() },
        fileName.takeIf { it.isNotBlank() },
    )
    return parts.joinToString(" ").takeIf { it.isNotBlank() }
}

/** 列表最多展示多少行（其余靠「全选」一次勾上；不在界面里堆几百行）。 */
private const val MAX_LISTED_CHANGES = 20

private fun timeLabel(epochMs: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))
