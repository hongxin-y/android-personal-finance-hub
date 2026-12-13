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
    verifiedEmail: String? = null,
    onDismiss: () -> Unit,
    onLaunchWechat: () -> Unit = {},
    onOpenEmailSettings: () -> Unit = {},
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("微信导出账单") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("微信未向第三方开放钱包/账单页直达协议，因此会先打开微信首页；若开启了系统双开，请先在系统弹窗中选择要导出的微信账号：")
                Text("1. 进入微信 → 我 → 服务 → 钱包 → 账单")
                Text("2. 点击右上角“…” → 账单下载 → 用于个人对账")
                Text(
                    if (verifiedEmail != null) {
                        "3. 选择时间范围，粘贴已自动复制的收件邮箱（$verifiedEmail）并完成验证"
                    } else {
                        "3. 选择时间范围，填写已绑定的收件邮箱并完成身份验证"
                    },
                )
                Text("4. 邮件到达后，App 会自动从微信 7 天有效链接拉取加密压缩包；在「导入」或「邮箱账单」页粘贴「微信支付」公众号收到的 6 位解压码即可导入")
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onLaunchWechat) {
                    Text(if (verifiedEmail != null) "复制邮箱并打开微信" else "打开微信")
                }
                if (verifiedEmail == null) {
                    TextButton(onClick = onOpenEmailSettings) { Text("配置收件邮箱") }
                }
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
                    Text("1. 点击下方“打开招商银行”后，请在首页点击“流水打印”，进入流水打印页面，选择卡号、时间跨度和交易币种，填写收件邮箱并提交")
                    Text("2. “流水打印”是招行 App 内部页面，没有向第三方公开稳定的直达路由；登录态、卡号和身份验证仍需在招行 App 内完成")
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
