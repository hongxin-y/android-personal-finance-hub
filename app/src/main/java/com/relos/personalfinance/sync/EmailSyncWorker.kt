package com.relos.personalfinance.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.util.concurrent.TimeUnit

class EmailSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val repository = EmailAccountRepository(
            database = com.relos.personalfinance.data.FinanceDatabase.get(applicationContext),
            sourceDirectory = File(applicationContext.filesDir, "source_documents"),
            secretStore = EmailSecretStore(applicationContext),
        )
        return runCatching { repository.syncAll() }
            .fold(
                onSuccess = { summary ->
                    EmailSyncNotifier.notifySyncOutcome(applicationContext, summary)
                    // 无效凭证不应让 WorkManager 连续重试耗电；网络/超时错误仍交给
                    // WorkManager 的退避机制重试，认证问题会保存在邮箱卡片上供用户处理。
                    val retryable = summary.errors.any { error ->
                        val text = error.lowercase()
                        "超时" in text || "timeout" in text || "网络" in text || "unknownhost" in text
                    }
                    if (retryable) Result.retry() else Result.success()
                },
                onFailure = { Result.retry() },
            )
    }
}

object EmailSyncScheduler {
    private const val PERIODIC_WORK_NAME = "email-bill-sync"
    private const val IMMEDIATE_WORK_NAME = "email-bill-sync-now"

    fun schedule(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<EmailSyncWorker>(6, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            // 更新版本后重新写入约束和 Worker 配置；KEEP 会让旧任务一直沿用旧请求。
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    fun runNow(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            IMMEDIATE_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<EmailSyncWorker>()
                .setConstraints(constraints)
                .build(),
        )
    }
}
