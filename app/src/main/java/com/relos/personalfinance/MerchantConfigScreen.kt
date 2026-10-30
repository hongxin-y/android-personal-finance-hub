package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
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
    LazyColumn(
        Modifier.fillMaxSize().imePadding().testTag("merchant-config-screen"),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("商户配置", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                    TextButton(onClick = onClose) { Text("返回统计") }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("管理统计商户别名", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = onUndo, enabled = undoAvailable) { Text("回退一步") }
                }
            }
            Text("把同一商户的不同账单名称合并到一个统计名称。原始账单字段不改写，只影响统计分组。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            Surface(Modifier.fillMaxWidth(), shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("手动合并", style = MaterialTheme.typography.titleMedium)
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
                    PButtonPrimary(
                        onClick = { onMerge(canonical.ifBlank { selected.firstOrNull().orEmpty() }, selected.toList()); selected = emptySet(); canonical = "" },
                        enabled = selected.size >= 2 && canonical.isNotBlank(),
                        modifier = Modifier.fillMaxWidth().testTag("merchant-merge-selected"),
                    ) { Text("合并选中商户") }
                }
            }
        }
        if (suggestions.isNotEmpty()) {
            item {
                Text("可能是同一商户（请确认）", style = MaterialTheme.typography.titleMedium)
                Text("系统只按名称相似度提出建议，不会自动合并。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(suggestions, key = { "${it.left}|${it.right}" }) { suggestion ->
                Surface(Modifier.fillMaxWidth(), shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${suggestion.left}  ↔  ${suggestion.right}", style = MaterialTheme.typography.bodyMedium)
                        Text(suggestion.reason, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val suggestionKey = "${suggestion.left}|${suggestion.right}"
                        if (suggestionKey !in ignoredSuggestions) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PButtonPrimary(onClick = { onMerge(suggestion.left, listOf(suggestion.left, suggestion.right)) }, modifier = Modifier.testTag("merchant-merge-suggestion")) { Text("确认合并") }
                                TextButton(onClick = { ignoredSuggestions = ignoredSuggestions + suggestionKey }) { Text("不合并") }
                            }
                        }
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
        if (groups.isNotEmpty()) {
            item { HorizontalDivider(); Text("已保存合并", style = MaterialTheme.typography.titleMedium) }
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
}
