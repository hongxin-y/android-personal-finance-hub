package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

internal enum class CmbExportKind {
    STATEMENT,
    CREDIT_CARD,
}

@Composable
internal fun WechatExportGuideDialog(
    onDismiss: () -> Unit,
    onLaunchWechat: () -> Unit = {},
    onOpenEmailSettings: () -> Unit = {},
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("微信导出账单") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("微信不会向第三方 App 开放直接代填邮箱和身份验证，下面的步骤需要在微信内确认：")
                Text("1. 点击下方“打开微信”后，会优先尝试进入微信支付账单页面；如果当前微信版本不支持，请进入微信 → 我 → 服务 → 钱包 → 账单")
                Text("2. 点击右上角“…” → 账单下载")
                Text("3. 选择个人账单和时间范围，填写收件邮箱并完成身份验证")
                Text("4. 邮件到达后，已验证的邮箱会自动识别微信账单并导入；也可以返回本页手动选择文件")
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onLaunchWechat) { Text("打开微信") }
                TextButton(onClick = onOpenEmailSettings) { Text("配置收件邮箱") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("知道了") } },
    )
}

@Composable
internal fun CmbExportGuideDialog(
    kind: CmbExportKind,
    onDismiss: () -> Unit,
    onLaunchCmb: () -> Unit = {},
    onOpenEmailSettings: () -> Unit = {},
) {
    val title = if (kind == CmbExportKind.CREDIT_CARD) "招商银行信用卡账单" else "招商银行普通账单"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (kind == CmbExportKind.CREDIT_CARD) {
                    Text("申请和身份验证必须在掌上生活内完成：")
                    Text("1. 进入“查账还款 → 账单”，选择本期或历史账期，打开账单明细后使用“发送到邮箱”或“电子账单”")
                    Text("2. 点击下方“打开掌上生活”后，会优先尝试进入信用卡账单/还款入口；如果当前版本不支持该兼容路由，就会打开首页，请按上面的路径进入账单")
                } else {
                    Text("申请和身份验证必须在招商银行 App 内完成：")
                    Text("1. 点击下方“打开招商银行”后，请进入“账户总览 → 选择账户 → 收支明细/交易明细”，查看明细后选择“导出”或“发送到邮箱”")
                    Text("2. 招商银行没有向普通第三方公开稳定的交易明细直达路由，登录态和卡片选择仍需在招行 App 内完成")
                }
                Text("3. 收件邮箱必须是本 App 已验证的邮箱；普通流水通常是 PDF/Excel，信用卡对账单通常是带文字层的 PDF")
                Text("4. 邮件到达后会自动识别招商银行普通账单或信用卡账单并导入；扫描图片和加密 PDF 仍需在银行重新导出")
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onLaunchCmb) {
                    Text(if (kind == CmbExportKind.CREDIT_CARD) "打开掌上生活" else "打开招商银行")
                }
                TextButton(onClick = onOpenEmailSettings) { Text("配置收件邮箱") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("知道了") } },
    )
}
