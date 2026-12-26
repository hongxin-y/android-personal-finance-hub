package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.EmailAccountDraft
import com.relos.personalfinance.data.EmailAccountEntity
import com.relos.personalfinance.data.EmailAttachmentImportEntity
import com.relos.personalfinance.data.EmailProviderPresets
import com.relos.personalfinance.data.EmailVerificationStatus
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.sync.EmailSyncNotifier
import com.relos.personalfinance.sync.ZipUnlockCodeExtractor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun formatEmailSyncTime(epochMs: Long?): String = epochMs?.let {
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(it))
} ?: "尚未检查"

@Composable
internal fun EmailAccountsCard(
    accounts: List<EmailAccountEntity>,
    pendingAttachments: List<EmailAttachmentImportEntity> = emptyList(),
    busy: Boolean,
    notice: String?,
    onAdd: () -> Unit,
    onResendVerification: (String) -> Unit,
    onCheckVerification: (String) -> Unit,
    onVerifyCode: (String, String) -> Unit,
    onSyncNow: () -> Unit,
    onSetEnabled: (String, Boolean) -> Unit,
    onEdit: (String) -> Unit,
    onDelete: (String) -> Unit,
    onUnlockAttachment: (EmailAttachmentImportEntity) -> Unit = {},
    onDismissAttachment: (String) -> Unit = {},
) {
    ContentCard {
        LedgerSectionHeading(
            title = "邮箱账单",
            subtitle = if (accounts.isEmpty()) null else "已添加 ${accounts.size} 个邮箱",
        )
        Text(
            "App 会在本机检查支付宝、微信和招商银行账单邮件（含招行信用卡 HTML 电子账单）；加密压缩包拉回后可在此输入解压码导入，授权码与解压码不会上传。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (busy) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().testTag("email-busy-progress"),
            )
        }
        notice?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (it.contains("失败") || it.contains("不正确") || it.contains("错误")) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                },
                modifier = Modifier.testTag("email-notice"),
            )
        }
        if (pendingAttachments.isNotEmpty()) {
            PendingEncryptedAttachmentsSection(
                pendingAttachments = pendingAttachments,
                busy = busy,
                onUnlock = onUnlockAttachment,
                onDismiss = onDismissAttachment,
            )
        }
        accounts.forEachIndexed { index, account ->
            EmailAccountRow(
                account = account,
                busy = busy,
                onResendVerification = { onResendVerification(account.accountId) },
                onCheckVerification = { onCheckVerification(account.accountId) },
                onVerifyCode = onVerifyCode,
                onSetEnabled = { enabled -> onSetEnabled(account.accountId, enabled) },
                onEdit = { onEdit(account.accountId) },
                onDelete = { onDelete(account.accountId) },
            )
            if (index < accounts.lastIndex) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
        PButtonPrimary(onClick = onAdd, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            LedgerActionLabel(LedgerGlyph.Mail, if (accounts.isEmpty()) "添加邮箱" else "添加更多邮箱")
        }
        if (accounts.any { it.verificationStatus == EmailVerificationStatus.VERIFIED.name }) {
            val context = LocalContext.current
            var notifyGranted by remember(context) { mutableStateOf(EmailSyncNotifier.hasNotificationPermission(context)) }
            val notifyPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission(),
            ) { granted -> notifyGranted = granted || EmailSyncNotifier.hasNotificationPermission(context) }
            PButtonSecondary(onClick = onSyncNow, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("正在拉取账单邮件…")
                } else {
                    Text("立即拉取账单邮件")
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifyGranted) {
                TextButton(
                    onClick = { notifyPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                    modifier = Modifier.fillMaxWidth().testTag("email-enable-notifications"),
                ) {
                    Text("开启后台同步完成提醒（新账单与加密附件通知）")
                }
            }
        }
    }
}

@Composable
private fun EmailAccountRow(
    account: EmailAccountEntity,
    busy: Boolean,
    onResendVerification: () -> Unit,
    onCheckVerification: () -> Unit,
    onVerifyCode: (String, String) -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var deleteConfirmOpen by rememberSaveable(account.accountId) { mutableStateOf(false) }
    var verificationCode by rememberSaveable(account.accountId) { mutableStateOf("") }
    val verified = account.verificationStatus == EmailVerificationStatus.VERIFIED.name
    val statusLabel = when (account.verificationStatus) {
        EmailVerificationStatus.VERIFIED.name -> "已验证"
        EmailVerificationStatus.PENDING.name -> "待验证"
        else -> "配置有误"
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                Text(account.email, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    account.provider,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                statusLabel,
                style = MaterialTheme.typography.labelMedium,
                color = if (verified) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
        if (verified) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (account.enabled) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    )
                    .clickable(enabled = !busy) { onSetEnabled(!account.enabled) }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        if (account.enabled) "自动拉取已开启" else "自动拉取已暂停",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (account.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        if (account.enabled) "定期自动读取账单邮件；点击此处暂停" else "暂不自动读取；点击此处开启",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "最近同步：${formatEmailSyncTime(account.lastSyncAtEpochMs)} · 约 6 小时一次",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = account.enabled, onCheckedChange = onSetEnabled, enabled = !busy)
            }
        } else {
            Text("验证邮箱", style = MaterialTheme.typography.titleSmall)
            Text("填写邮件中的验证码完成绑定。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(
                value = verificationCode,
                onValueChange = { verificationCode = it.filter(Char::isDigit).take(6) },
                label = { Text("邮件中的 6 位验证码") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            PButtonPrimary(
                onClick = { onVerifyCode(account.accountId, verificationCode) },
                enabled = !busy && verificationCode.length == 6,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("确认验证码") }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onCheckVerification, enabled = !busy, modifier = Modifier.weight(1f)) { Text("自动读取验证码") }
                TextButton(onClick = onResendVerification, enabled = !busy, modifier = Modifier.weight(1f)) { Text("重发验证邮件") }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(onClick = onEdit, enabled = !busy, modifier = Modifier.weight(1f)) { Text("编辑邮箱") }
            TextButton(onClick = { deleteConfirmOpen = true }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("解绑邮箱", color = MaterialTheme.colorScheme.error) }
        }
        if (account.lastSyncError != null) {
            Text(
                "上次检查失败：${account.lastSyncError}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
    if (deleteConfirmOpen) {
        AlertDialog(
            onDismissRequest = { deleteConfirmOpen = false },
            title = { Text("解绑 ${account.email}？") },
            text = { Text("只会删除邮箱连接和本机凭证，已经导入的账单、交易和分类全部保留。") },
            confirmButton = {
                TextButton(onClick = { deleteConfirmOpen = false; onDelete() }) { Text("解绑") }
            },
            dismissButton = { TextButton(onClick = { deleteConfirmOpen = false }) { Text("取消") } },
        )
    }
}

@Composable
internal fun EmailAccountEditorDialog(
    account: EmailAccountEntity? = null,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (EmailAccountDraft) -> Unit,
) {
    var email by rememberSaveable(account?.accountId) { mutableStateOf(account?.email.orEmpty()) }
    var displayName by rememberSaveable(account?.accountId) { mutableStateOf(account?.displayName.orEmpty()) }
    var password by rememberSaveable(account?.accountId) { mutableStateOf("") }
    var imapHost by rememberSaveable(account?.accountId) { mutableStateOf(account?.imapHost.orEmpty()) }
    var imapPort by rememberSaveable(account?.accountId) { mutableStateOf((account?.imapPort ?: 993).toString()) }
    var imapSsl by rememberSaveable(account?.accountId) { mutableStateOf(account?.imapSsl ?: true) }
    var smtpHost by rememberSaveable(account?.accountId) { mutableStateOf(account?.smtpHost.orEmpty()) }
    var smtpPort by rememberSaveable(account?.accountId) { mutableStateOf((account?.smtpPort ?: 465).toString()) }
    var smtpSsl by rememberSaveable(account?.accountId) { mutableStateOf(account?.smtpSsl ?: true) }
    var smtpStartTls by rememberSaveable(account?.accountId) { mutableStateOf(account?.smtpStartTls ?: false) }
    var advanced by rememberSaveable(account?.accountId) { mutableStateOf(account != null) }
    var credentialInfoOpen by rememberSaveable(account?.accountId) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (account == null) "添加邮箱" else "编辑邮箱") },
        text = {
            Column(
                Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    if (account == null) {
                        "需要填写邮箱应用专用密码/客户端授权码，不要填写网页登录密码。保存后 App 会向该邮箱发送验证邮件，请把邮件中的 6 位验证码填回这里。"
                    } else {
                        "不会显示已保存的授权码。请重新填写客户端授权码，保存后会重新验证这个邮箱，已有账单不会删除。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(email, { email = it }, label = { Text("邮箱地址") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(displayName, { displayName = it }, label = { Text("显示名称（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    password,
                    { password = it },
                    label = { Text("应用专用密码 / 客户端授权码") },
                    trailingIcon = {
                        IconButton(
                            onClick = { credentialInfoOpen = true },
                            modifier = Modifier.semantics { contentDescription = "如何获取邮箱授权码" },
                        ) {
                            Text("ⓘ", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
                        }
                    },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    onClick = {
                        val preset = EmailProviderPresets.forAddress(email)
                        imapHost = preset.imapHost
                        imapPort = preset.imapPort.toString()
                        imapSsl = preset.imapSsl
                        smtpHost = preset.smtpHost
                        smtpPort = preset.smtpPort.toString()
                        smtpSsl = preset.smtpSsl
                        smtpStartTls = preset.smtpStartTls
                    },
                    enabled = email.contains("@"),
                ) { Text("自动填写服务器") }
                if (email.contains("@") && (imapHost.isBlank() || smtpHost.isBlank())) {
                    Text(
                        "尚未填写 IMAP / SMTP 服务器：可点上方「按邮箱域名填充服务器」或展开下方自定义设置。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起服务器设置" else "自定义服务器设置") }
                if (advanced) {
                    OutlinedTextField(imapHost, { imapHost = it }, label = { Text("IMAP 服务器") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(imapPort, { imapPort = it.filter(Char::isDigit) }, label = { Text("IMAP 端口") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = imapSsl, onCheckedChange = { imapSsl = it })
                        Text("IMAP 使用 SSL")
                    }
                    OutlinedTextField(smtpHost, { smtpHost = it }, label = { Text("SMTP 服务器") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(smtpPort, { smtpPort = it.filter(Char::isDigit) }, label = { Text("SMTP 端口") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = smtpSsl, onCheckedChange = { smtpSsl = it })
                        Text("SMTP 使用 SSL")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = smtpStartTls, onCheckedChange = { smtpStartTls = it })
                        Text("SMTP 使用 STARTTLS")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        EmailAccountDraft(
                            email = email,
                            displayName = displayName,
                            password = password,
                            imapHost = imapHost,
                            imapPort = imapPort.toIntOrNull() ?: 993,
                            imapSsl = imapSsl,
                            smtpHost = smtpHost,
                            smtpPort = smtpPort.toIntOrNull() ?: 465,
                            smtpSsl = smtpSsl,
                            smtpStartTls = smtpStartTls,
                        ),
                    )
                    onDismiss()
                },
                enabled = !busy && email.contains("@") && password.isNotBlank() && imapHost.isNotBlank() && smtpHost.isNotBlank(),
            ) { Text(if (account == null) "发送验证邮件" else "保存并重新验证") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
    )
    if (credentialInfoOpen) {
        AlertDialog(
            onDismissRequest = { credentialInfoOpen = false },
            title = { Text("如何获取邮箱授权码") },
            text = {
                Column(
                    Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("这里填写邮箱服务商生成的第三方客户端密码，不是邮箱网页登录密码。")
                    Text("163 邮箱：用浏览器打开 mail.163.com → 设置 → POP3/SMTP/IMAP → 开启 IMAP/SMTP 服务 → 按提示验证 → 复制客户端授权码。")
                    Text("QQ 邮箱：网页版邮箱设置 → 账户 → POP3/IMAP/SMTP 服务 → 开启 IMAP/SMTP → 生成授权码。")
                    Text("Gmail：Google 账号 → 安全性 → 开启两步验证 → 应用专用密码 → 生成邮件客户端密码。")
                    Text("Outlook：Microsoft 账号的高级安全选项 → 两步验证 → 应用密码（如果账号提供此选项）。")
                    Text("授权码通常只显示一次，可以在邮箱安全设置中撤销并重新生成。不要把邮箱主密码填在这里。")
                }
            },
            confirmButton = {
                TextButton(onClick = { credentialInfoOpen = false }) { Text("知道了") }
            },
        )
    }
}

@Composable
internal fun PendingEncryptedAttachmentsSection(
    pendingAttachments: List<EmailAttachmentImportEntity>,
    busy: Boolean,
    onUnlock: (EmailAttachmentImportEntity) -> Unit,
    onDismiss: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f))
            .border(
                BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.25f)),
                RoundedCornerShape(12.dp),
            )
            .padding(12.dp)
            .testTag("pending-email-zips"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "待输入解压码（${pendingAttachments.size} 份）",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )
        pendingAttachments.forEachIndexed { index, item ->
            val providerLabel = ProviderKey.entries.firstOrNull { it.name == item.providerId }?.label ?: "账单"
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "$providerLabel · ${item.attachmentName}",
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "收到于 ${formatEmailSyncTime(item.receivedAtEpochMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                item.passwordHint?.takeIf { it.isNotBlank() }?.let { hint ->
                    Text(
                        hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PButtonPrimary(
                        onClick = { onUnlock(item) },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) { Text("输入解压码导入") }
                    TextButton(
                        onClick = { onDismiss(item.attachmentSha256) },
                        enabled = !busy,
                    ) { Text("忽略") }
                }
            }
            if (index < pendingAttachments.lastIndex) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

@Composable
internal fun UnlockEmailAttachmentDialog(
    attachment: EmailAttachmentImportEntity,
    busy: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onConfirmPassword: (String) -> Unit,
) {
    var password by rememberSaveable(attachment.attachmentSha256) { mutableStateOf("") }
    val context = LocalContext.current
    val clipboardCode = remember(attachment.attachmentSha256) {
        runCatching {
            val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clipText = manager?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)
            ZipUnlockCodeExtractor.extract(clipText)
        }.getOrNull()
    }
    val providerLabel = ProviderKey.entries.firstOrNull { it.name == attachment.providerId }?.label ?: "账单"
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("输入解压码 · $providerLabel") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    attachment.attachmentName,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    attachment.passwordHint?.takeIf { it.isNotBlank() }
                        ?: "请粘贴官方 App 中显示的 6 位解压码；密码仅用于本次内存解压，不会保存。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it.trim() },
                    label = { Text("解压密码") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("zip-unlock-password"),
                )
                if (clipboardCode != null && password != clipboardCode) {
                    TextButton(
                        onClick = { password = clipboardCode },
                        enabled = !busy,
                        modifier = Modifier.testTag("zip-unlock-paste-clipboard"),
                    ) {
                        Text("一键填入剪贴板解压码：$clipboardCode")
                    }
                }
                if (!errorMessage.isNullOrBlank()) {
                    Text(
                        errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirmPassword(password) },
                enabled = !busy && password.isNotBlank(),
            ) { Text(if (busy) "正在解压导入…" else "解压并导入") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") }
        },
    )
}
