package com.relos.personalfinance

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent

/**
 * 账单申请入口只负责把用户带到官方 App。微信和招商银行没有向本应用开放
 * 可代填邮箱、日期或身份验证的公开接口，因此后续字段由官方 App 弹窗完成。
 */
object WechatBillExportLauncher {
    const val WECHAT_PACKAGE = "com.tencent.mm"

    fun launch(context: Context): Boolean = launchPackage(context, WECHAT_PACKAGE)
}

object CmbBillExportLauncher {
    /** 不同版本的招商银行 App 使用过两个包名，按顺序尝试。 */
    private val CANDIDATE_PACKAGES = listOf("cmb.pb", "com.cmbchina.ccd.pluto.cmbActivity")

    fun launch(context: Context): Boolean = CANDIDATE_PACKAGES.any { launchPackage(context, it) }
}

private fun launchPackage(context: Context, packageName: String): Boolean {
    val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
    return try {
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}
