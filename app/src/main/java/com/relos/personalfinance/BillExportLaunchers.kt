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
    private const val WECHAT_LAUNCHER_UI = "com.tencent.mm.ui.LauncherUI"

    /**
     * 微信 8.x 关闭了钱包/账单页面的外部 Scheme，内部 Activity 均为非导出，
     * 无法像支付宝那样直接打开账单页；系统级双开（如三星应用分身/MIUI 双开）
     * 共用 `com.tencent.mm` 包名，Android 多用户隔离要求由系统选择器决定具体分身。
     * 这里优先显式指向官方 `LauncherUI`（过滤非官方包名分身），失败时回退标准启动器。
     */
    fun launch(context: Context): Boolean {
        val explicit = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = ComponentName(WECHAT_PACKAGE, WECHAT_LAUNCHER_UI)
        }
        if (launchIntent(context, explicit)) return true
        return launchPackage(context, WECHAT_PACKAGE)
    }
}

object CmbBillExportLauncher {
    /** 招商银行 App（普通账户流水）的包名。 */
    const val CMB_BANK_PACKAGE = "cmb.pb"

    /**
     * 招行公开的跨应用入口协议。它只负责把请求交给招行并打开首页，
     * 不绕过登录、设备风控或账户选择；招行没有公开“流水打印”的稳定
     * functionId，因此不能安全地拼接一个未经支持的直达地址。
     */
    const val CMB_HOME_URI =
        "cmbmobilebank://CMBLS/FunctionJump?action=gochannel&channelname=Home"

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

    /** 手机安全策略可能把招行标记为“停用直到使用”，此时启动 Intent 会静默失败。 */
    fun isDisabled(context: Context, packageName: String = CMB_BANK_PACKAGE): Boolean {
        return try {
            !context.packageManager.getApplicationInfo(packageName, 0).enabled
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            false
        }
    }

    fun launchStatement(context: Context): Boolean {
        // 优先走招行公开的 URI 请求；部分版本未注册该协议时回退到官方启动入口。
        val requestIntent = Intent(Intent.ACTION_VIEW, Uri.parse(CMB_HOME_URI)).apply {
            setPackage(CMB_BANK_PACKAGE)
        }
        if (launchIntent(context, requestIntent)) return true
        return launchPackage(context, CMB_BANK_PACKAGE)
    }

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
