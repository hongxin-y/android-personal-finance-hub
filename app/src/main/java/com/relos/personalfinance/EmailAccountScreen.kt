package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.EmailAccountDraft
import com.relos.personalfinance.data.EmailAccountEntity
import com.relos.personalfinance.data.EmailProviderPresets
import com.relos.personalfinance.data.EmailVerificationStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun formatEmailSyncTime(epochMs: Long?): String = epochMs?.let {
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(it))
} ?: "尚未检查"

@Composable
internal fun EmailAccountsCard(
    accounts: List<EmailAccountEntity>,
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
) {
    ContentCard {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                Text("邮箱账单", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (accounts.isEmpty()) "尚未添加邮箱" else "已添加 ${accounts.size} 个邮箱",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "本机监控",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Text(
            "绑定多个邮箱后，App 会在设备上用 IMAP/SMTP 检查支付宝、微信和招商银行账单邮件。应用专用密码只保存在本机安全存储，已有账单不会因解绑邮箱而删除。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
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
        if (accounts.isEmpty()) {
            Text("还没有绑定邮箱。", style = MaterialTheme.typography.bodyMedium)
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
            Text("添加更多邮箱")
        }
        PButtonSecondary(
            onClick = onSyncNow,
            enabled = !busy && accounts.any { it.verificationStatus == EmailVerificationStatus.VERIFIED.name },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("检查所有已验证邮箱")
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
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.36f)),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            Modifier.padding(14.dp),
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
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !busy) { onSetEnabled(!account.enabled) },
                    colors = CardDefaults.cardColors(
                        containerColor = if (account.enabled) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                        },
                    ),
                    border = BorderStroke(
                        1.dp,
                        if (account.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    ),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (account.enabled) "自动监控已开启" else "自动监控已暂停",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (account.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                if (account.enabled) "收到账单附件后自动检查，点击此区域可暂停" else "当前不会读取这个邮箱，点击此区域即可开启",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                "最近检查：${formatEmailSyncTime(account.lastSyncAtEpochMs)}；后台约每 6 小时检查一次",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = account.enabled, onCheckedChange = onSetEnabled, enabled = !busy)
                    }
                }
            } else {
                Text(
                    "验证码已发送到这个邮箱，填写后完成绑定。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
                    TextButton(onClick = onCheckVerification, enabled = !busy, modifier = Modifier.weight(1f)) { Text("自动检查") }
                    TextButton(onClick = onResendVerification, enabled = !busy, modifier = Modifier.weight(1f)) { Text("重新发送") }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = onEdit, enabled = !busy, modifier = Modifier.weight(1f)) { Text("编辑邮箱") }
                TextButton(onClick = { deleteConfirmOpen = true }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("解绑邮箱") }
            }
            if (account.lastSyncError != null) {
                Text(
                    "上次检查失败：${account.lastSyncError}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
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
                    label = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("应用专用密码 / 客户端授权码")
                            Box(
                                modifier = Modifier
                                    .padding(start = 4.dp)
                                    .semantics { contentDescription = "如何获取邮箱授权码" }
                                    .clickable { credentialInfoOpen = true },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "ⓘ",
                                    color = MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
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
                ) { Text("按邮箱域名填充服务器") }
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
            title = { Text("如何获取这个码") },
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
