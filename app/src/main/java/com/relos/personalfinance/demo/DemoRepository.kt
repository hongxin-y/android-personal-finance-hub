package com.relos.personalfinance.demo

import android.content.Context
import com.relos.personalfinance.BuildConfig
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.FinanceDao
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ImportAttemptEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 调试演示模式：**完全隔离**的数据库与源文件目录。
 *
 * - 数据库：`demo_finance_hub.db`（不是用户账本 `finance_hub.db`）
 * - 原始文件：`filesDir/demo_source_documents/`
 * - 素材：`assets/demo/` 下的合成账单，全部标注「虚构」，不含真实数据
 *
 * 因此演示数据永远不会进入用户账本，也不会参与任何真实统计。
 * 仅在 `BuildConfig.DEBUG` 构建中可用。
 */
class DemoRepository(context: Context) {
    private val appContext = context.applicationContext
    private val database: FinanceDatabase
    val importer: ImportRepository
    val transactions: TransactionRepository
    val reconciliation: ReconciliationRepository

    init {
        check(BuildConfig.DEBUG) { "演示模式只在 Debug 构建中可用" }
        database = FinanceDatabase.open(appContext, DEMO_DATABASE_NAME)
        importer = ImportRepository(database, File(appContext.filesDir, DEMO_SOURCE_DIRECTORY))
        transactions = TransactionRepository(database)
        reconciliation = ReconciliationRepository(database)
    }

    fun dao(): FinanceDao = database.dao()

    fun attemptsFlow(limit: Int = ImportRepository.HISTORY_LIMIT): Flow<List<ImportAttemptEntity>> =
        importer.attemptsFlow(limit)

    fun eventsFlow(limit: Int = ImportRepository.EVENT_LIMIT): Flow<List<EventWithProvenance>> =
        importer.recentEventsFlow(limit)

    /** 首次进入演示模式时导入内置合成素材；已导入过则直接复用。 */
    suspend fun seedIfEmpty(): DemoSeedResult = withContext(Dispatchers.IO) {
        val existing = database.dao().eventCount()
        // 旧版本演示库补入本次虚构整理样例；真实账本从不调用这里。
        val existingIds = if (existing > 0) database.dao().eventsOnce(100_000).mapNotNull { it.nativeId }.toSet() else emptySet()
        val hasReconciliationExamples = "DEMO-RECON-P1" in existingIds
        val hasPrefixExamples = "DEMO-PREFIX-P1" in existingIds
        val hasCapitalExamples = "DEMO-CAPITAL-OUT" in existingIds
        // 旧演示库可能已包含三组整理样例，但缺少重叠月份里的 F 商户；补齐素材
        // 让演示模式升级可重复且不会因为历史缓存导致回归用例/用户看不到该记录。
        val hasOverlapMerchantF = "DEMO-CMB-0006" in existingIds
        if (existing > 0 && hasReconciliationExamples && hasPrefixExamples && hasCapitalExamples && hasOverlapMerchantF) {
            return@withContext DemoSeedResult(importedFiles = 0, events = existing, failures = emptyList())
        }
        val inputs = fixtureInputs().filter { existing == 0 ||
            !hasReconciliationExamples && it.fileName.orEmpty().endsWith("_reconciliation.csv") ||
            !hasPrefixExamples && it.fileName.orEmpty().endsWith("_refund_prefix.csv") ||
            !hasCapitalExamples && it.fileName.orEmpty().endsWith("_capital.csv") ||
            !hasOverlapMerchantF && it.fileName.orEmpty().endsWith("_2026-10_overlap.csv") }
        val failures = mutableListOf<String>()
        var importedFiles = 0
        inputs.forEach { input ->
            when (val prepared = importer.prepare(providerOf(input.fileName.orEmpty()), input)) {
                is PrepareOutcome.Ready -> when (val confirmed = importer.confirm(prepared.preview.attemptId)) {
                    is ConfirmOutcome.Committed -> importedFiles++
                    is ConfirmOutcome.AlreadyCommitted -> Unit
                    is ConfirmOutcome.Failed -> failures += "${input.fileName}：${confirmed.message}"
                }
                is PrepareOutcome.Failed -> failures += "${input.fileName}：${prepared.message}"
            }
        }
        DemoSeedResult(importedFiles, database.dao().eventCount(), failures)
    }

    suspend fun clear(): Unit = withContext(Dispatchers.IO) {
        database.clearAllTables()
    }

    fun close() {
        database.close()
    }

    /** 读取 `assets/demo/` 下的合成素材（CSV 与不支持的 PDF 各一份，用于演示失败审计）。 */
    fun fixtureInputs(): List<StatementInput> {
        val names = runCatching { appContext.assets.list(DEMO_ASSET_DIRECTORY)?.toList() }.getOrNull().orEmpty()
        return names.sorted().mapNotNull { name ->
            val bytes = runCatching {
                appContext.assets.open("$DEMO_ASSET_DIRECTORY/$name").use { it.readBytes() }
            }.getOrNull() ?: return@mapNotNull null
            StatementInput(fileName = name, bytes = bytes, mimeType = null)
        }
    }

    private fun providerOf(fileName: String): ProviderKey =
        if (fileName.startsWith("cmb", ignoreCase = true)) ProviderKey.CMB else ProviderKey.ALIPAY

    data class DemoSeedResult(
        val importedFiles: Int,
        val events: Int,
        val failures: List<String>,
    )

    companion object {
        const val DEMO_DATABASE_NAME = "demo_finance_hub.db"
        const val DEMO_SOURCE_DIRECTORY = "demo_source_documents"
        const val DEMO_ASSET_DIRECTORY = "demo"
    }
}
