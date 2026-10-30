package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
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
 */
@Composable
internal fun MaintenanceSheet(
    state: MainUiState,
    records: List<MaintenanceRecord>,
    onDismiss: () -> Unit,
    onRun: () -> Unit,
) {
    ProtoSheet(
        scope = ProtoSheetScope(onDismiss = onDismiss),
        title = { Text("数据维护与诊断", style = MaterialTheme.typography.titleLarge) },
        foot = {
            PButtonPrimary(
                onClick = onRun,
                enabled = !state.enrichmentBusy,
                modifier = Modifier.fillMaxWidth().testTag("maintenance-run"),
            ) { Text(if (state.enrichmentBusy) "正在检查…" else "立即检查并补全") }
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
            Text("本次运行的处理记录", style = MaterialTheme.typography.titleMedium)
            if (records.isEmpty()) {
                Text(
                    "尚无记录。执行一次检查后，这里会保留最近 20 条结果，方便回看当时发生了什么。",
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
                "记录只在本次运行内保留；重启应用后清空。需要长期留存的凭证请保留原始账单文件。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun timeLabel(epochMs: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))
