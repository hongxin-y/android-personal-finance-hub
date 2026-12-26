package com.relos.personalfinance.sync

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.relos.personalfinance.MainActivity
import com.relos.personalfinance.R

/** 后台邮箱同步完成后的本地通知内容模型（纯数据，便于单测）。 */
data class EmailSyncNotificationSpec(
    val title: String,
    val body: String,
    val targetTabName: String,
)

/**
 * 后台邮箱同步本地通知：
 * - 仅在真正拉到新账单或发现待输入解压码的加密附件时发送；无新内容时完全静默；
 * - Android 13+ 未授予 `POST_NOTIFICATIONS` 权限时静默跳过，绝不抛异常；
 * - 点击通知直达对应页面（加密附件进设置页，新增账单进账单页）。
 */
object EmailSyncNotifier {
    const val CHANNEL_ID = "email_bill_sync"
    const val EXTRA_OPEN_TAB = "com.relos.personalfinance.extra.OPEN_TAB"
    private const val NOTIFICATION_ID = 4102

    fun buildSpec(summary: EmailSyncSummary): EmailSyncNotificationSpec? {
        val imported = summary.importedAttachments
        val pending = summary.pendingPasswordAttachments
        if (imported <= 0 && pending <= 0) return null
        return when {
            pending > 0 && imported > 0 -> EmailSyncNotificationSpec(
                title = "已同步 $imported 份账单，另有 $pending 份待输解压码",
                body = "点此输入 6 位解压码完成导入，或查看最新账单明细。",
                targetTabName = "SETTINGS",
            )
            pending > 0 -> EmailSyncNotificationSpec(
                title = "收到 $pending 份加密账单附件",
                body = "点此打开并输入 6 位解压码完成导入。",
                targetTabName = "SETTINGS",
            )
            else -> EmailSyncNotificationSpec(
                title = "已自动同步 $imported 份新账单",
                body = "点此查看最新账单与统计变化。",
                targetTabName = "TRANSACTIONS",
            )
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    fun notifySyncOutcome(context: Context, summary: EmailSyncSummary) {
        val spec = buildSpec(summary) ?: return
        if (!hasNotificationPermission(context)) return
        ensureChannel(context)
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_TAB, spec.targetTabName)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(spec.title)
            .setContentText(spec.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(spec.body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "邮箱账单同步提醒",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "后台自动同步到新账单或收到加密压缩包时提醒"
        }
        manager.createNotificationChannel(channel)
    }
}
