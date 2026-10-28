package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.AutoRule
import com.relos.personalfinance.data.AutoRuleAction
import com.relos.personalfinance.data.AutoRuleDefaults
import com.relos.personalfinance.data.AutoRuleField
import com.relos.personalfinance.data.AutoRuleMatchType
import com.relos.personalfinance.data.AutoRuleDirection
import java.util.UUID

@Composable
internal fun AutoRuleConfigScreen(
    rules: List<AutoRule>,
    onSave: (List<AutoRule>) -> Unit,
    onReset: () -> Unit,
    onUndo: () -> Unit = {},
    undoAvailable: Boolean = false,
    onClose: () -> Unit,
) {
    var localRules by remember(rules) { mutableStateOf(rules) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf<AutoRule?>(null) }
    var resetConfirm by remember { mutableStateOf(false) }
    LazyColumn(
        Modifier.fillMaxSize().testTag("auto-rule-config"),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("自动规则", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                TextButton(onClick = onClose) { Text("完成") }
            }
            Text("规则只在本机匹配账单字段，不修改原始记录。每条规则都明确作用对象：本人互转、收入或支出；收入/支出规则还可限制生效方向。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp)) {
                Button(onClick = {
                    val rule = AutoRule(UUID.randomUUID().toString(), pattern = "", action = AutoRuleAction.SELF_TRANSFER)
                    localRules = localRules + rule
                    editingId = rule.id
                    draft = rule
                }, shape = RoundedCornerShape(12.dp)) { Text("新增自定义规则") }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(onClick = onUndo, enabled = undoAvailable) { Text("回退一步") }
                TextButton(onClick = { resetConfirm = true }) { Text("恢复新版规则") }
            }
            Text("最多保留最近 10 步修改；恢复新版规则会覆盖自定义规则。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(localRules, key = { it.id }) { rule ->
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("${rule.action.label} · ${rule.field.label} · ${rule.matchType.label}", style = MaterialTheme.typography.titleSmall)
                            Text("作用方向：${rule.direction.label}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            Text(rule.pattern.ifBlank { "未填写匹配内容" }, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                            if (rule.description.isNotBlank()) Text(rule.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = rule.enabled, onCheckedChange = { checked ->
                            val updated = localRules.map { if (it.id == rule.id) it.copy(enabled = checked) else it }
                            localRules = updated
                            onSave(updated)
                        })
                        TextButton(onClick = { editingId = rule.id; draft = rule }) { Text("编辑") }
                    }
                    if (editingId == rule.id && draft != null) {
                        RuleEditor(draft = draft!!, onDraft = { draft = it }, onSave = {
                            localRules = localRules.map { if (it.id == rule.id) draft!! else it }
                            onSave(localRules)
                            editingId = null
                            draft = null
                        }, onDelete = {
                            localRules = localRules.filterNot { it.id == rule.id }
                            onSave(localRules)
                            editingId = null
                            draft = null
                        })
                    }
                }
            }
        }
    }
    if (resetConfirm) {
        AlertDialog(
            onDismissRequest = { resetConfirm = false },
            title = { Text("覆盖全部自定义规则？") },
            text = { Text("这会删除当前自定义规则并立即应用新版内置规则。已有账单会重新按新版规则计算。") },
            confirmButton = { TextButton(onClick = { resetConfirm = false; localRules = AutoRuleDefaults.rules; editingId = null; draft = null; onReset() }) { Text("确认覆盖") } },
            dismissButton = { TextButton(onClick = { resetConfirm = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun RuleEditor(
    draft: AutoRule,
    onDraft: (AutoRule) -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(draft.pattern, { onDraft(draft.copy(pattern = it)) }, label = { Text("匹配内容 / 正则") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(draft.description, { onDraft(draft.copy(description = it)) }, label = { Text("规则说明（可选）") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RuleDropdown(draft.field.label, AutoRuleField.entries.map { it.label }) { label -> onDraft(draft.copy(field = AutoRuleField.entries.first { it.label == label })) }
            RuleDropdown(draft.matchType.label, AutoRuleMatchType.entries.map { it.label }) { label -> onDraft(draft.copy(matchType = AutoRuleMatchType.entries.first { it.label == label })) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RuleDropdown(draft.action.label, AutoRuleAction.entries.map { it.label }) { label -> onDraft(draft.copy(action = AutoRuleAction.entries.first { it.label == label })) }
            RuleDropdown(draft.direction.label, AutoRuleDirection.entries.map { it.label }) { label -> onDraft(draft.copy(direction = AutoRuleDirection.entries.first { it.label == label })) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onSave, enabled = draft.pattern.isNotBlank()) { Text("保存规则") }
            TextButton(onClick = onDelete) { Text("删除") }
        }
    }
}

@Composable
private fun RuleDropdown(label: String, options: List<String>, onSelected: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        FilterChip(selected = true, onClick = { expanded = true }, label = { Text(label, maxLines = 1) })
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option -> DropdownMenuItem(text = { Text(option) }, onClick = { expanded = false; onSelected(option) }) }
        }
    }
}
