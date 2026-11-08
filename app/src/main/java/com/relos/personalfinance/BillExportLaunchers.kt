package com.relos.personalfinance

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * 账单申请入口只负责把用户带到官方 App。微信和招商银行没有向本应用开放
 * 可代填邮箱、日期或身份验证的公开接口，因此后续字段由官方 App 弹窗完成。
 */
object WechatBillExportLauncher {
    const val WECHAT_PACKAGE = "com.tencent.mm"

    /** 微信内部的支付账单页面入口，微信版本不支持时回退到首页。 */
    private const val WECHAT_PAYMENT_RECORD_URI = "weixin://dl/paymentrecord"

    fun launch(context: Context): Boolean {
        val paymentRecordIntent = Intent(Intent.ACTION_VIEW, Uri.parse(WECHAT_PAYMENT_RECORD_URI)).apply {
            setPackage(WECHAT_PACKAGE)
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        // 直接把解析到的微信 Activity 写入 ComponentName，避免双开/分身环境
        // 弹出选择器后路由没有继续执行。找不到账单路由时再回退到微信首页。
        if (launchResolvedActivity(context, paymentRecordIntent)) return true
        return launchPackage(context, WECHAT_PACKAGE)
    }

    private fun launchResolvedActivity(context: Context, intent: Intent): Boolean {
        val activityInfo = context.packageManager.queryIntentActivities(intent, 0)
            .firstOrNull { it.activityInfo.packageName == WECHAT_PACKAGE }
            ?.activityInfo
            ?: return false
        val explicitIntent = intent.setComponent(ComponentName(activityInfo.packageName, activityInfo.name))
        return launchIntent(context, explicitIntent)
    }
}

object CmbBillExportLauncher {
    /** 招商银行 App（普通账户流水）的包名。 */
    const val CMB_BANK_PACKAGE = "cmb.pb"

    /** 掌上生活（信用卡账单）的包名。 */
    const val CMB_LIFE_PACKAGE = "com.cmbchina.ccd.pluto.cmbActivity"

    /**
     * 掌上生活旧版兼容路由，通常会落到信用卡账单/还款入口。
     * 新版如果不再接受该路由，会回退到掌上生活首页。
     */
    private const val CMB_LIFE_BILL_URI =
        "cmblife://cfp/BillRepayment?needLogin=1&bindCard=1000"

    /** 保留旧入口，普通账单始终打开招商银行 App。 */
    fun launch(context: Context): Boolean = launchStatement(context)

    fun launchStatement(context: Context): Boolean = launchPackage(context, CMB_BANK_PACKAGE)

    fun launchCreditCard(context: Context): Boolean {
        val billIntent = Intent(Intent.ACTION_VIEW, Uri.parse(CMB_LIFE_BILL_URI)).apply {
            setPackage(CMB_LIFE_PACKAGE)
        }
        if (launchIntent(context, billIntent)) return true
        return launchPackage(context, CMB_LIFE_PACKAGE)
    }
}

private fun launchPackage(context: Context, packageName: String): Boolean {
    val intent = context.packageManager.getLaunchIntentForPackage(packageName)
        ?: Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setPackage(packageName)
        }
    return launchIntent(context, intent)
}

private fun launchIntent(context: Context, intent: Intent): Boolean {
    return try {
        if (intent.resolveActivity(context.packageManager) == null) return false
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
