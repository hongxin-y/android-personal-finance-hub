package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.EditResult
import com.relos.personalfinance.data.EventWithProvenance

/**
 * 审计 §9.3：所有「改一笔交易」的弹窗共用同一个编辑协议。
 *
 * 结构固定为四段：
 * 1. 标题 + 这笔交易的摘要（商户 / 金额 / 日期），让用户始终知道在改哪一笔；
 * 2. 可选的作用范围选择器（只改这一笔 / 同商户 / 同分类）；
 * 3. 内容区（分类网格、拆分行……）；
 * 4. 底部固定操作区 + **保存结果状态**。
 *
 * 结果状态是这个协议的核心（D-12 / P0-07）：
 * - [EditResult.Loading] 时底部显示进度，调用方负责禁用重复提交；
 * - [EditResult.Error] 时错误留在原地显示，弹窗不关闭、草稿不丢；
 * - 只有 [EditResult.Success] 才允许调用方关闭弹窗。
 */
@Composable
internal fun TransactionEditSheetScaffold(
    title: String,
    event: EventWithProvenance,
    scope: ProtoSheetScope,
    editResult: EditResult = EditResult.Idle,
    errorTestTag: String = "edit-sheet-error",
    loadingTestTag: String = "edit-sheet-loading",
    scopeSelector: (@Composable () -> Unit)? = null,
    footer: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    ProtoSheet(
        scope = scope,
        title = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Text(
                    listOf(
                        TransactionPresentation.title(event),
                        TransactionPresentation.amount(event),
                        TransactionPresentation.dayLabel(event.occurredAtText).ifBlank { event.occurredAtText },
                    ).filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        foot = {
            EditResultStatus(editResult, errorTestTag = errorTestTag, loadingTestTag = loadingTestTag)
            footer()
        },
    ) {
        scopeSelector?.invoke()
        content()
    }
}

/** 底部固定的保存结果行：进度 / 错误都留在弹窗里，不靠 Snackbar。 */
@Composable
private fun EditResultStatus(
    result: EditResult,
    errorTestTag: String,
    loadingTestTag: String,
) {
    when (result) {
        is EditResult.Loading -> {
            HorizontalDivider()
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                "正在保存…保存完成前不会关闭这个弹窗。",
                Modifier.fillMaxWidth().testTag(loadingTestTag),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        is EditResult.Error -> {
            HorizontalDivider()
            Text(
                result.message,
                Modifier.fillMaxWidth().testTag(errorTestTag),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                "草稿仍然保留在这里，可以直接重试或修改后再保存。",
                Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        EditResult.Idle, is EditResult.Success -> Unit
    }
}

/** 编辑弹窗里的一行「名称 - 值」，避免每个弹窗自己写间距。 */
@Composable
internal fun EditSheetSummaryLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            Modifier.testTag("edit-sheet-summary-$label"),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text("  $value", style = MaterialTheme.typography.bodyMedium)
    }
}
