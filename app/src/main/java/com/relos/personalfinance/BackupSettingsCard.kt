package com.relos.personalfinance

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class BackupPassphraseAction {
    BACKUP_NAS,
    RESTORE_NAS,
    EXPORT_LOCAL,
    RESTORE_LOCAL,
}

@Composable
internal fun BackupAndExportCard(
    backupState: MainViewModel.BackupUiState,
    onRefreshNasMeta: () -> Unit,
    onSaveNasUrl: (String) -> Unit,
    onBackupToNas: (String) -> Unit,
    onRestoreFromNas: (String) -> Unit,
    onExportLocalBackup: (Uri, String) -> Unit,
    onRestoreLocalBackup: (Uri, String) -> Unit,
    onExportCsv: (Uri) -> Unit,
    onConsumeRestoreRestart: () -> Unit,
) {
    val context = LocalContext.current
    var pendingAction by remember { mutableStateOf<BackupPassphraseAction?>(null) }
    var pendingLocalUri by remember { mutableStateOf<Uri?>(null) }
    var nasUrlDialogOpen by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(backupState.nasUrl) {
        onRefreshNasMeta()
    }

    LaunchedEffect(backupState.restoreCompletedRestartNeeded) {
        if (backupState.restoreCompletedRestartNeeded) {
            onConsumeRestoreRestart()
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            if (launch != null) {
                val restart = Intent.makeRestartActivityTask(launch.component)
                context.startActivity(restart)
                Runtime.getRuntime().exit(0)
            }
        }
    }

    val createBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        if (uri != null) {
            pendingLocalUri = uri
            pendingAction = BackupPassphraseAction.EXPORT_LOCAL
        }
    }
    val openBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            pendingLocalUri = uri
            pendingAction = BackupPassphraseAction.RESTORE_LOCAL
        }
    }
    val createCsvLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri ->
        if (uri != null) onExportCsv(uri)
    }

    val timeFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
    val fileStampFmt = remember { SimpleDateFormat("yyyyMMdd-HHmm", Locale.getDefault()) }

    SettingsCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("加密备份与数据导出", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(
                onClick = { nasUrlDialogOpen = true },
                enabled = !backupState.busy,
                modifier = Modifier.testTag("backup-nas-url-edit"),
            ) { Text("NAS 地址") }
        }
        Text(
            "全量备份包含全部账单、分类、退款/跨源关联、商户别名、自动规则与预算设置（不含邮箱授权码）。所有备份均在手机本地用 AES-256-GCM 加密后保存或上传，NAS 端无明文。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (backupState.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth().testTag("backup-busy-progress"))
        }
        val nasMeta = backupState.nasMeta
        val metaLine = when {
            nasMeta == null -> "NAS 地址：${backupState.nasUrl}"
            nasMeta.exists -> {
                val kb = (nasMeta.sizeBytes / 1024L).coerceAtLeast(1L)
                "NAS 最新加密备份：${timeFmt.format(Date(nasMeta.updatedAtEpochMs))} · ${kb} KB（保留 ${nasMeta.historyCount} 份）"
            }
            else -> "NAS（${backupState.nasUrl}）尚未上传过加密备份"
        }
        Text(metaLine, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (backupState.lastBackupEpochMs > 0L) {
            Text(
                "本机上次备份：${timeFmt.format(Date(backupState.lastBackupEpochMs))}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        backupState.notice?.let { msg ->
            Text(
                msg,
                style = MaterialTheme.typography.bodySmall,
                color = if (backupState.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("backup-notice"),
            )
        }

        PButtonPrimary(
            onClick = { pendingAction = BackupPassphraseAction.BACKUP_NAS },
            enabled = !backupState.busy,
            modifier = Modifier.fillMaxWidth().testTag("backup-nas-upload"),
        ) { Text("一键加密备份到 NAS") }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PButtonSecondary(
                onClick = { pendingAction = BackupPassphraseAction.RESTORE_NAS },
                enabled = !backupState.busy,
                modifier = Modifier.weight(1f).testTag("backup-nas-restore"),
            ) { Text("从 NAS 恢复") }
            PButtonSecondary(
                onClick = {
                    val name = "ledger-backup-${fileStampFmt.format(Date())}.pfbackup"
                    createBackupLauncher.launch(name)
                },
                enabled = !backupState.busy,
                modifier = Modifier.weight(1f).testTag("backup-local-export"),
            ) { Text("导出本地文件") }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PButtonSecondary(
                onClick = { openBackupLauncher.launch(arrayOf("*/*")) },
                enabled = !backupState.busy,
                modifier = Modifier.weight(1f).testTag("backup-local-restore"),
            ) { Text("从文件恢复") }
            PButtonSecondary(
                onClick = {
                    val name = "ledger-clean-${fileStampFmt.format(Date())}.csv"
                    createCsvLauncher.launch(name)
                },
                enabled = !backupState.busy,
                modifier = Modifier.weight(1f).testTag("export-clean-csv"),
            ) { Text("导出标准 CSV") }
        }
    }

    pendingAction?.let { action ->
        val isRestore = action == BackupPassphraseAction.RESTORE_NAS || action == BackupPassphraseAction.RESTORE_LOCAL
        BackupPassphraseDialog(
            title = when (action) {
                BackupPassphraseAction.BACKUP_NAS -> "设置本次备份加密密码"
                BackupPassphraseAction.EXPORT_LOCAL -> "设置备份文件加密密码"
                BackupPassphraseAction.RESTORE_NAS -> "输入密码从 NAS 恢复"
                BackupPassphraseAction.RESTORE_LOCAL -> "输入密码从本地文件恢复"
            },
            description = if (isRestore) {
                "恢复会用备份覆盖当前手机上的账本数据库和规则设置，完成后 App 会自动重启加载数据。请确认密码与备份时一致。"
            } else {
                "至少 4 位密码，仅用于手机端本地 AES-256-GCM 加密，不会保存也不会上传，请妥善记住。"
            },
            confirmLabel = if (isRestore) "解密并覆盖恢复" else "加密并备份",
            requireConfirmInput = !isRestore,
            onDismiss = {
                pendingAction = null
                pendingLocalUri = null
            },
            onConfirm = { passphrase ->
                val uri = pendingLocalUri
                pendingAction = null
                pendingLocalUri = null
                when (action) {
                    BackupPassphraseAction.BACKUP_NAS -> onBackupToNas(passphrase)
                    BackupPassphraseAction.RESTORE_NAS -> onRestoreFromNas(passphrase)
                    BackupPassphraseAction.EXPORT_LOCAL -> uri?.let { onExportLocalBackup(it, passphrase) }
                    BackupPassphraseAction.RESTORE_LOCAL -> uri?.let { onRestoreLocalBackup(it, passphrase) }
                }
            },
        )
    }

    if (nasUrlDialogOpen) {
        var urlInput by remember(backupState.nasUrl) { mutableStateOf(backupState.nasUrl) }
        AlertDialog(
            onDismissRequest = { nasUrlDialogOpen = false },
            title = { Text("配置 NAS 备份地址") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "默认使用你的 Tailscale NAS 地址，与 App 更新共用同一个服务端口。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it.trim() },
                        label = { Text("NAS 服务地址") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onSaveNasUrl(urlInput)
                        nasUrlDialogOpen = false
                    },
                    enabled = urlInput.startsWith("http://") || urlInput.startsWith("https://"),
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { nasUrlDialogOpen = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun BackupPassphraseDialog(
    title: String,
    description: String,
    confirmLabel: String,
    requireConfirmInput: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var pwd by remember { mutableStateOf("") }
    var pwdConfirm by remember { mutableStateOf("") }
    val mismatch = requireConfirmInput && pwdConfirm.isNotEmpty() && pwd != pwdConfirm
    val valid = pwd.trim().length >= 4 && (!requireConfirmInput || pwd == pwdConfirm)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = pwd,
                    onValueChange = { pwd = it },
                    label = { Text("备份密码") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().testTag("backup-passphrase-input"),
                )
                if (requireConfirmInput) {
                    OutlinedTextField(
                        value = pwdConfirm,
                        onValueChange = { pwdConfirm = it },
                        label = { Text("再次输入确认密码") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth().testTag("backup-passphrase-confirm"),
                    )
                    if (mismatch) {
                        Text("两次输入的密码不一致", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(pwd.trim()) },
                enabled = valid,
                modifier = Modifier.testTag("backup-passphrase-submit"),
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
