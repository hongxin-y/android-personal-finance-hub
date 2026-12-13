package com.relos.personalfinance

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.ImportAttemptEntity
import com.relos.personalfinance.data.ImportStatus
import com.relos.personalfinance.data.ProviderKey
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun directionText(direction: String): String = when (direction) { "IN" -> "收入"; "OUT" -> "支出"; else -> "方向待核对" }
internal fun providerText(providerId: String): String = ProviderKey.entries.firstOrNull { it.name == providerId }?.label ?: providerId
internal fun attemptStatusText(status: String): String = when (status) {
    ImportStatus.PREPARED.name -> "待确认"; ImportStatus.COMPLETED.name -> "已导入"; ImportStatus.FAILED.name -> "未导入"; ImportStatus.CANCELLED.name -> "已取消"; else -> status
}
internal fun formatTime(epochMs: Long): String = runCatching {
    Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
}.getOrDefault("—")

/**
 * 导入历史（审计 I-01/I-02/I-03/I-04、U-13）。
 *
 * - 术语统一：页面叫「导入历史」，每条记录是一个「导入任务」。
 * - 展开是明确的按钮（不是只有一个小箭头），读操作与危险操作分区展示。
 * - 删除入口说清三种后果：仅删记录 / 删账单及交易 / 共享文档不受影响。
 */
@Composable
internal fun HistoryTab(
    attempts: List<ImportAttemptEntity>,
    counts: DatabaseCounts,
    onDeleteAttempt: (String) -> Unit = {},
    // v0.13.29：多选删除（用户要求历史页与导入页都能批量删）
    selectionMode: Boolean = false,
    selection: Set<String> = emptySet(),
    onStartSelection: () -> Unit = {},
    onStopSelection: () -> Unit = {},
    onToggleSelection: (String) -> Unit = {},
    onSelectAll: (List<String>, Boolean) -> Unit = { _, _ -> },
    onBatchDelete: () -> Unit = {},
    onImport: (() -> Unit)? = null,
) {
    val attentionAttempts = attempts.filter { it.status == ImportStatus.FAILED.name || it.status == ImportStatus.PREPARED.name }
    LazyColumn(
        Modifier.fillMaxSize(),
        state = rememberLazyListState(),
        contentPadding = LedgerPagePadding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            LedgerHeader("导入历史") {
                if (!selectionMode && attempts.isNotEmpty()) {
                    TextButton(onClick = onStartSelection, modifier = Modifier.testTag("history-selection-start")) {
                        Text("多选删除")
                    }
                }
            }
            Text(
                "共 ${counts.attempts} 个导入任务",
                Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (selectionMode) {
                // 多选态：只露「选了几条 / 全选 / 删除」，不再显示逐条的展开按钮。
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("已选 ${selection.size} 个", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    TextButton(
                        onClick = { onSelectAll(attempts.map { it.attemptId }, selection.size != attempts.size) },
                        modifier = Modifier.testTag("history-select-all"),
                    ) { Text(if (selection.size == attempts.size && attempts.isNotEmpty()) "全不选" else "全选") }
                    TextButton(onClick = onStopSelection, modifier = Modifier.testTag("history-selection-cancel")) { Text("取消") }
                }
                PButtonDanger(
                    onClick = onBatchDelete,
                    enabled = selection.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().testTag("history-batch-delete"),
                ) { Text(if (selection.isEmpty()) "删除选中的导入任务…" else "删除选中的 ${selection.size} 个导入任务…") }
            }
        }
        if (attentionAttempts.isNotEmpty() && !selectionMode) item {
            Surface(
                Modifier.fillMaxWidth().testTag("history-attention-summary"),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.42f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.38f)),
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("待处理导入任务 ${attentionAttempts.size} 个", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
                    attentionAttempts.take(3).forEach { attempt ->
                        val shortName = if (attempt.fileName.length <= 22) attempt.fileName
                        else attempt.fileName.take(8) + "…" + attempt.fileName.takeLast(12)
                        Text(
                            "· ${providerText(attempt.providerId)} · $shortName · ${attemptStatusText(attempt.status)}",
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                    if (attentionAttempts.size > 3) {
                        Text("其余任务见下方列表。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        if (attempts.isEmpty()) item {
            LedgerCard(Modifier.fillMaxWidth(), containerColor = MaterialTheme.colorScheme.surfaceVariant) {
                Text("还没有导入任务", style = MaterialTheme.typography.titleMedium)
                Text("导入成功、待确认和失败的结果都会显示在这里。", style = MaterialTheme.typography.bodyMedium)
                if (onImport != null) PButtonSecondary(onClick = onImport) { Text("去导入账单") }
            }
        }
        items(attempts, key = { it.attemptId }) { attempt ->
            var expanded by rememberSaveable(attempt.attemptId) { mutableStateOf(false) }
            val checked = attempt.attemptId in selection
            Card(
                Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).clickable {
                    if (selectionMode) onToggleSelection(attempt.attemptId) else expanded = !expanded
                },
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(
                    containerColor = if (selectionMode && checked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                ),
                border = BorderStroke(
                    1.dp,
                    if (selectionMode && checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (selectionMode) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { onToggleSelection(attempt.attemptId) },
                                modifier = Modifier.testTag("history-select-${attempt.attemptId}"),
                            )
                        } else {
                            LedgerIcon(LedgerGlyph.File, MaterialTheme.colorScheme.primary, Modifier.size(20.dp))
                        }
                        Text(
                            "${providerText(attempt.providerId)} · ${formatTime(attempt.createdAtEpochMs)}",
                            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                        Text(
                            attemptStatusText(attempt.status),
                            style = MaterialTheme.typography.bodySmall,
                            color = when (attempt.status) {
                                ImportStatus.FAILED.name -> MaterialTheme.colorScheme.error
                                ImportStatus.CANCELLED.name -> MaterialTheme.colorScheme.onSurfaceVariant
                                else -> MaterialTheme.colorScheme.primary
                            },
                        )
                    }
                    val fullName = attempt.fileName
                    Text(
                        if (expanded || fullName.length <= 22) fullName
                        else fullName.take(9) + "…" + fullName.takeLast(12),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    val resultText = if (attempt.status == ImportStatus.COMPLETED.name &&
                        attempt.committedEventCount == 0 && attempt.duplicateExistingCount > 0
                    ) {
                        "已处理 · 无新增 · 跳过已有 ${attempt.duplicateExistingCount} 笔"
                    } else {
                        "新增 ${attempt.committedEventCount} 笔 · 跳过 ${attempt.duplicateExistingCount} 笔"
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(resultText, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        if (!selectionMode) {
                            TextButton(
                                onClick = { expanded = !expanded },
                                contentPadding = PaddingValues(horizontal = 4.dp),
                                modifier = Modifier.testTag("history-expand-${attempt.attemptId}"),
                            ) {
                                Text(if (expanded) "收起详情" else "展开详情", style = MaterialTheme.typography.labelMedium)
                                LedgerChevron(expanded)
                            }
                        } else if (fullName.length > 22) {
                            TextButton(
                                onClick = { expanded = !expanded },
                                contentPadding = PaddingValues(horizontal = 4.dp),
                            ) {
                                Text(if (expanded) "收起全名" else "查看全名", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    attempt.errorMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (expanded && !selectionMode) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Text("识别 ${attempt.parsedCount} 笔 · 待复核 ${attempt.crossFileCandidateCount} 笔", style = MaterialTheme.typography.bodySmall)
                        Text("未识别 ${attempt.invalidCount} 条 · 文件内重复 ${attempt.duplicateInFileCount} 条", style = MaterialTheme.typography.bodySmall)
                        attempt.warningsText?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        LedgerSectionTitle("删除范围")
                        Text("仅删除记录会保留交易和文件。删除账单会一并移除关联交易，解除退款和同账关系，无法撤销。",
                            style = MaterialTheme.typography.bodySmall)
                        Text("共享文件会保留。需要恢复时，请在删除前备份 source_documents 目录。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        PButtonDanger(
                            onClick = { onDeleteAttempt(attempt.attemptId) },
                            enabled = attempt.status != ImportStatus.PREPARED.name || attempt.documentId == null,
                            modifier = Modifier.fillMaxWidth().testTag("history-delete-${attempt.attemptId}"),
                        ) { Text("删除这个导入任务…") }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
    }
}
