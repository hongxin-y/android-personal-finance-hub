package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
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

/**
 * 商户配置：把同一商户的不同账单名称合并到一个统计名称。
 *
 * 审计 I-05：页面明确区分「方式一 手工选择」与「方式二 确认系统建议」，
 * 已选名称与合并动作固定在底部状态栏，不再随列表滚走。
 * 审计 I-06：建议合并前先展示名称关系（谁是保留名、谁变成别名）并二次确认，避免误触。
 */
@Composable
internal fun MerchantConfigScreen(
    merchantNames: List<String>,
    groups: List<MerchantAliasGroup>,
    onMerge: (String, List<String>) -> Unit,
    onRemove: (String) -> Unit,
    onUndo: () -> Unit = {},
    undoAvailable: Boolean = false,
    onClose: () -> Unit,
) {
    val names = remember(merchantNames) { merchantNames.map(String::trim).filter(String::isNotEmpty).distinct().sorted() }
    var search by remember { mutableStateOf("") }
    var ignoredSuggestions by remember { mutableStateOf(setOf<String>()) }
    val suggestions = remember(names, groups) {
        val grouped = groups.flatMap { listOf(it.canonical) + it.aliases }.toSet()
        MerchantAliasSuggestions.suggest(names.filterNot { it in grouped })
    }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var canonical by remember { mutableStateOf("") }
    var namesExpanded by remember { mutableStateOf(false) }
    var selectedExpanded by remember { mutableStateOf(false) }
    var pendingSuggestion by remember { mutableStateOf<MerchantAliasSuggestions.Suggestion?>(null) }
    Column(Modifier.fillMaxSize().imePadding()) {
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().testTag("merchant-config-screen"),
            contentPadding = LedgerPagePadding,
            verticalArrangement = Arrangement.spacedBy(LedgerSectionGap),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LedgerHeader("合并同名商户") {
                        TextButton(onClick = onClose) { Text("返回统计") }
                    }
                    LedgerPair(minimumStart = 120.dp, centered = true, start = {
                        Text("本次运行可撤销最近 10 步，重启后失效", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }, end = {
                        TextButton(onClick = onUndo, enabled = undoAvailable) { Text("撤销上一次合并") }
                    })
                    Text(
                        "合并仅改变统计分组，保留原始账单名称。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item {
                Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("方式一 · 手工选择名称合并", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "填写统计名称，再从下方账单商户中选择至少两个名称。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        ProtoTextField(canonical, { canonical = it }, label = { Text("合并后的商户名称") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("merchant-canonical-input"))
                        Row(
                            Modifier.fillMaxWidth().clickable { selectedExpanded = !selectedExpanded },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("已选择 ${selected.size} 个名称", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text(if (selectedExpanded) "收起 ▲" else "查看 ▼", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        if (selectedExpanded) {
                            if (selected.isEmpty()) {
                                Text("还没有选择商户名称", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else {
                                selected.sorted().forEach { name ->
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                        TextButton(onClick = { selected = selected - name }) { Text("移除") }
                                    }
                                }
                            }
                        }
                        val mergeReady = selected.size >= 2 && canonical.isNotBlank()
                        PButtonPrimary(
                            onClick = {
                                onMerge(canonical.ifBlank { selected.firstOrNull().orEmpty() }, selected.toList())
                                selected = emptySet()
                                canonical = ""
                            },
                            enabled = mergeReady,
                            modifier = Modifier.fillMaxWidth().testTag("merchant-merge-selected"),
                        ) {
                            Text(if (selected.isEmpty()) "合并选中商户" else "合并选中的 ${selected.size} 个商户")
                        }
                        if (!mergeReady) {
                            Text(
                                when {
                                    canonical.isBlank() && selected.size < 2 -> "请填写合并名称并至少选择 2 个商户"
                                    canonical.isBlank() -> "请先填写合并后的商户名称"
                                    else -> "请再选择至少 ${2 - selected.size} 个商户名称"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            if (names.isNotEmpty()) {
                item {
                    Row(
                        Modifier.fillMaxWidth().clickable { namesExpanded = !namesExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("账单商户名称（可多选 · ${names.size} 个）", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Text(if (namesExpanded) "收起 ▲" else "展开 ▼", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                    if (namesExpanded) {
                        ProtoTextField(
                            search,
                            { search = it },
                            label = { Text("搜索商户名称") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("merchant-search"),
                        )
                    }
                }
                if (namesExpanded) {
                    val visibleNames = names.filter { search.isBlank() || it.contains(search.trim(), ignoreCase = true) }
                    items(visibleNames, key = { "merchant-name-$it" }) { name ->
                        val checked = name in selected
                        Row(
                            Modifier.fillMaxWidth().clickable { selected = if (checked) selected - name else selected + name },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null)
                            Text(name, Modifier.weight(1f))
                        }
                    }
                }
            }
            if (suggestions.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LedgerSectionTitle("方式二 · 确认系统建议")
                        Text("名称相近的商户需要你确认后才会合并。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                items(suggestions, key = { "${it.left}|${it.right}" }) { suggestion ->
                    Surface(Modifier.fillMaxWidth(), shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("${suggestion.left}  ↔  ${suggestion.right}", style = MaterialTheme.typography.bodyMedium)
                            Text(suggestion.reason, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            val suggestionKey = "${suggestion.left}|${suggestion.right}"
                            if (suggestionKey !in ignoredSuggestions) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    PButtonSecondary(
                                        onClick = { pendingSuggestion = suggestion },
                                        modifier = Modifier.testTag("merchant-merge-suggestion"),
                                    ) { Text("预览合并") }
                                    TextButton(onClick = { ignoredSuggestions = ignoredSuggestions + suggestionKey }) { Text("不合并") }
                                }
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("已选择不合并", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                                    TextButton(onClick = { ignoredSuggestions = ignoredSuggestions - suggestionKey }) { Text("恢复建议") }
                                }
                            }
                        }
                    }
                }
            }
            if (groups.isNotEmpty()) {
                item { LedgerSectionTitle("已保存合并") }
                items(groups, key = { "merchant-group-${it.canonical}" }) { group ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(group.canonical, style = MaterialTheme.typography.bodyMedium)
                            Text(group.aliases.joinToString("、"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = { onRemove(group.canonical) }) { Text("取消合并") }
                    }
                }
            }
        }
        if (namesExpanded && selected.isNotEmpty()) {
            // 仅在展开多选长列表时提供底部便捷栏，避免与方式一卡片内确认按钮重复堆叠。
            Surface(
                Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 6.dp,
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        "已选 ${selected.size} 个 · ${canonical.trim().ifBlank { "待填合并名称" }}",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    PButtonSmall(
                        onClick = {
                            onMerge(canonical.ifBlank { selected.firstOrNull().orEmpty() }, selected.toList())
                            selected = emptySet()
                            canonical = ""
                        },
                        enabled = selected.size >= 2 && canonical.isNotBlank(),
                    ) { Text("合并") }
                }
            }
        }
    }
    // 审计 I-06：建议合并先给出关系预览（保留名 / 变成别名的名称），再确认。
    pendingSuggestion?.let { suggestion ->
        AlertDialog(
            onDismissRequest = { pendingSuggestion = null },
            title = { Text("确认合并这两家商户？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("统计名称保留为「${suggestion.left}」", style = MaterialTheme.typography.titleSmall)
                    Text("「${suggestion.right}」会作为别名并入，账单里的原始名称不会改写。", style = MaterialTheme.typography.bodySmall)
                    Text("依据：${suggestion.reason}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("合并后可用页面顶部的「撤销上一次合并」回退（仅本次运行内有效）。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onMerge(suggestion.left, listOf(suggestion.left, suggestion.right))
                        pendingSuggestion = null
                    },
                    modifier = Modifier.testTag("merchant-merge-suggestion-confirm"),
                ) { Text("确认合并") }
            },
            dismissButton = { TextButton(onClick = { pendingSuggestion = null }) { Text("取消") } },
        )
    }
}
