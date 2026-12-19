package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
    /**
     * v0.14（规格 §3.2 规则版本迁移）：读到旧配置时发现「默认规则被用户改过、因此没有
     * 随本版口径升级」的提示。null 表示没有冲突。这只是**提示**，不改变任何规则。
     */
    migrationNotice: String? = null,
    onClose: () -> Unit,
) {
    var localRules by remember(rules) { mutableStateOf(rules) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var unsavedNewId by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf<AutoRule?>(null) }
    var resetConfirm by remember { mutableStateOf(false) }
    // 审计 R-09：编辑中的规则是草稿，离开前必须明确放弃。
    var discardConfirm by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    fun cancelEdit() {
        if (unsavedNewId != null) {
            localRules = localRules.filterNot { it.id == unsavedNewId }
            unsavedNewId = null
        }
        editingId = null
        draft = null
    }
    fun requestClose() {
        if (editingId != null) discardConfirm = true else onClose()
    }
    LazyColumn(
        Modifier.fillMaxSize().testTag("auto-rule-config"),
        state = listState,
        contentPadding = LedgerPagePadding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LedgerHeader("收支与互转规则") {
                    TextButton(onClick = { requestClose() }) { Text("完成") }
                }
                Text("仅在本机匹配，不修改原始记录。右侧开关立即生效，展开编辑后需点「保存规则」才生效。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                PButtonPrimary(onClick = {
                    val rule = AutoRule(UUID.randomUUID().toString(), pattern = "", action = AutoRuleAction.SELF_TRANSFER)
                    localRules = localRules + rule
                    editingId = rule.id
                    unsavedNewId = rule.id
                    draft = rule
                    scope.launch { listState.animateScrollToItem(localRules.size) }
                }) { Text("新增自定义规则") }
                if (migrationNotice != null) {
                    // 规格 §3.2：被用户编辑过的规则不会被静默改写，但必须让用户看到「可能仍是旧口径」。
                    Text(
                        migrationNotice,
                        Modifier.fillMaxWidth().testTag("auto-rule-migration-notice"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                RuleRecoveryActions(
                    undoAvailable = undoAvailable,
                    onUndo = onUndo,
                    onReset = { resetConfirm = true },
                    resetLabel = "重置为默认规则",
                )
                Text(
                    "本次运行内可撤销最近 10 步，重启后失效。重置为默认规则会覆盖自定义规则。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(localRules, key = { it.id }) { rule ->
            val isEditing = editingId == rule.id && draft != null
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("${rule.action.label} · ${rule.field.label} · ${rule.matchType.label}", style = MaterialTheme.typography.titleSmall)
                            Text(
                                if (isEditing) "编辑中（未保存） · ${rule.direction.label}" else "作用方向：${rule.direction.label}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isEditing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            )
                        }
                        ProtoSwitch(checked = rule.enabled, onCheckedChange = { checked ->
                            val updated = localRules.map { if (it.id == rule.id) it.copy(enabled = checked) else it }
                            localRules = updated
                            val persistable = if (unsavedNewId != null) updated.filterNot { it.id == unsavedNewId } else updated
                            onSave(persistable)
                        })
                        TextButton(onClick = {
                            if (isEditing) {
                                cancelEdit()
                            } else {
                                if (unsavedNewId != null && unsavedNewId != rule.id) {
                                    localRules = localRules.filterNot { it.id == unsavedNewId }
                                    unsavedNewId = null
                                }
                                editingId = rule.id
                                draft = rule
                            }
                        }) { Text(if (isEditing) "收起" else "编辑") }
                    }
                    Text(rule.pattern.ifBlank { "未填写匹配内容" }, style = MaterialTheme.typography.bodySmall)
                    if (rule.description.isNotBlank()) Text(rule.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (isEditing) {
                        RuleEditor(
                            draft = draft!!,
                            onDraft = { draft = it },
                            onSave = {
                                localRules = localRules.map { if (it.id == rule.id) draft!! else it }
                                onSave(localRules)
                                unsavedNewId = null
                                editingId = null
                                draft = null
                            },
                            onCancel = ::cancelEdit,
                            onDelete = {
                                localRules = localRules.filterNot { it.id == rule.id }
                                if (unsavedNewId == rule.id) unsavedNewId = null else onSave(localRules)
                                editingId = null
                                draft = null
                            },
                        )
                    }
                }
            }
        }
    }
    if (discardConfirm) {
        AlertDialog(
            onDismissRequest = { discardConfirm = false },
            title = { Text("放弃未保存的规则修改？") },
            text = { Text("正在编辑的规则还没点「保存规则」。离开后这次改动不会保留；已保存的规则和开关状态不受影响。") },
            confirmButton = {
                TextButton(onClick = { discardConfirm = false; cancelEdit(); onClose() }) {
                    Text("放弃修改", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { discardConfirm = false }) { Text("继续编辑") } },
        )
    }
    if (resetConfirm) {
        AlertDialog(
            onDismissRequest = { resetConfirm = false },
            title = { Text("覆盖全部自定义规则？") },
            text = { Text("这会删除当前自定义规则并立即应用新版内置规则。已有账单会重新按新版规则计算。") },
            confirmButton = { TextButton(onClick = { resetConfirm = false; localRules = AutoRuleDefaults.rules; unsavedNewId = null; editingId = null; draft = null; onReset() }) { Text("确认覆盖", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { resetConfirm = false }) { Text("取消") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleEditor(
    draft: AutoRule,
    onDraft: (AutoRule) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ProtoTextField(draft.pattern, { onDraft(draft.copy(pattern = it)) }, label = { Text("关键词（支持正则）") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        ProtoTextField(draft.description, { onDraft(draft.copy(description = it)) }, label = { Text("规则说明（可选）") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            RuleDropdown(draft.field.label, AutoRuleField.entries.map { it.label }) { label -> onDraft(draft.copy(field = AutoRuleField.entries.first { it.label == label })) }
            RuleDropdown(draft.matchType.label, AutoRuleMatchType.entries.map { it.label }) { label -> onDraft(draft.copy(matchType = AutoRuleMatchType.entries.first { it.label == label })) }
            RuleDropdown(draft.action.label, AutoRuleAction.entries.map { it.label }) { label -> onDraft(draft.copy(action = AutoRuleAction.entries.first { it.label == label })) }
            RuleDropdown(draft.direction.label, AutoRuleDirection.entries.map { it.label }) { label -> onDraft(draft.copy(direction = AutoRuleDirection.entries.first { it.label == label })) }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PButtonPrimary(onClick = onSave, enabled = draft.pattern.isNotBlank()) { Text("保存规则") }
            PButtonSecondary(onClick = onCancel) { Text("取消") }
            PButtonDanger(onClick = onDelete) { Text("删除") }
        }
    }
}

@Composable
private fun RuleDropdown(label: String, options: List<String>, onSelected: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        ProtoChip(selected = true, onClick = { expanded = true }, label = { Text(label, maxLines = 1) })
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option -> DropdownMenuItem(text = { Text(option) }, onClick = { expanded = false; onSelected(option) }) }
        }
    }
}
