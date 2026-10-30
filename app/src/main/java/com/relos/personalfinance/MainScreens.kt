package com.relos.personalfinance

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.ImportAttemptEntity
import com.relos.personalfinance.data.ImportStatus
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.importer.ImportRepository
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

@Composable
internal fun HistoryTab(attempts: List<ImportAttemptEntity>, counts: DatabaseCounts) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("导入记录", style = MaterialTheme.typography.headlineSmall)
            Text("${counts.attempts} 次导入 · 每一份账单都有记录", Modifier.padding(top = 5.dp, bottom = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (attempts.isEmpty()) item {
            Text("还没有导入记录。选择一份账单后，结果会保存在这里。", Modifier.padding(vertical = 24.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(attempts, key = { it.attemptId }) { attempt ->
            var expanded by rememberSaveable(attempt.attemptId) { mutableStateOf(false) }
            Card(
                Modifier.fillMaxWidth().clickable { expanded = !expanded },
                shape = RoundedCornerShape(17.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(providerText(attempt.providerId), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Text(attemptStatusText(attempt.status), style = MaterialTheme.typography.bodySmall, color = if (attempt.status == ImportStatus.FAILED.name) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                        Text(if (expanded) "⌃" else "⌄", Modifier.padding(start = 8.dp), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        attempt.fileName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (expanded) Int.MAX_VALUE else 2,
                        overflow = if (expanded) androidx.compose.ui.text.style.TextOverflow.Clip else androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    val resultText = if (attempt.status == ImportStatus.COMPLETED.name &&
                        attempt.committedEventCount == 0 && attempt.duplicateExistingCount > 0
                    ) {
                        "已处理 · 无新增 · 跳过已有 ${attempt.duplicateExistingCount} 笔"
                    } else {
                        "新增 ${attempt.committedEventCount} 笔 · 跳过已有 ${attempt.duplicateExistingCount} 笔"
                    }
                    Text(resultText, style = MaterialTheme.typography.bodyMedium)
                    Text(formatTime(attempt.createdAtEpochMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    attempt.errorMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (expanded) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Text("识别 ${attempt.parsedCount} 笔 · 待复核 ${attempt.crossFileCandidateCount} 笔", style = MaterialTheme.typography.bodySmall)
                        Text("未识别 ${attempt.invalidCount} 条 · 文件内重复 ${attempt.duplicateInFileCount} 条", style = MaterialTheme.typography.bodySmall)
                        attempt.warningsText?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
        }
        if (counts.attempts > attempts.size) item { Text("这里展示最近 ${ImportRepository.HISTORY_LIMIT} 次导入记录。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item { Spacer(Modifier.height(8.dp)) }
    }
}
