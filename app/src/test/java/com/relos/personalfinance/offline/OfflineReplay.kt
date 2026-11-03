package com.relos.personalfinance.offline

import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.FinanceDao
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import java.io.File

/**
 * 一次导入的可比较结果：解析了多少、真正插入多少、跳过多少、待复核多少。
 *
 * 这些数字本身就是证据：例如「同一份重叠导出再导一次」必须插入 0 条、
 * 而「同一份文件两次导入」连源文档都不能多出来。
 */
data class ReplayImportResult(
    val key: String,
    val provider: ProviderKey,
    val fileName: String,
    val sha256: String,
    val parsed: Int,
    val committed: Int,
    val skippedDuplicate: Int,
    val needsReview: Int,
    val rawRows: Int,
    val invalidRows: Int,
    val duplicatesInFile: Int,
    val warnings: List<String>,
    val failure: String? = null,
) {
    val ok: Boolean get() = failure == null

    fun reportLine(): String = buildString {
        append(key)
        append(" | 解析 ").append(parsed)
        append(" | 写入 ").append(committed)
        append(" | 跳过重复 ").append(skippedDuplicate)
        append(" | 待复核 ").append(needsReview)
        append(" | 原始行 ").append(rawRows)
        append(" | 无效行 ").append(invalidRows)
        if (duplicatesInFile > 0) append(" | 文件内重复 ").append(duplicatesInFile)
        if (failure != null) append(" | 失败：").append(failure)
    }
}

/**
 * 真实账单离线回放入口（规格 S1）。
 *
 * 只调用生产代码：`ImportRepository.prepare/confirm` → `StatementParser` → Room。
 * **不**修改原始账单文件：`ImportRepository` 会把字节复制到临时目录再导入。
 */
class OfflineReplay(
    private val database: FinanceDatabase,
    private val sourceDirectory: File,
    private val clock: () -> Long = { 1_760_000_000_000L },
) {
    val dao: FinanceDao get() = database.dao()
    val importer = ImportRepository(database, sourceDirectory, clock)
    var reuseSameAttempt: Boolean = false

    private val results = mutableListOf<ReplayImportResult>()

    fun results(): List<ReplayImportResult> = results.toList()

    suspend fun importAll(bills: List<RealBillCatalog.Bill>): List<ReplayImportResult> =
        bills.map { import(it) }

    suspend fun import(bill: RealBillCatalog.Bill): ReplayImportResult {
        val bytes = bill.file.readBytes()
        val input = StatementInput(fileName = bill.fileName, bytes = bytes)
        val prepared = importer.prepare(bill.provider, input)
        val ready = when (prepared) {
            is PrepareOutcome.Ready -> prepared.preview
            is PrepareOutcome.Failed -> {
                val failed = ReplayImportResult(
                    key = bill.key,
                    provider = bill.provider,
                    fileName = bill.fileName,
                    sha256 = bill.sha256,
                    parsed = 0,
                    committed = 0,
                    skippedDuplicate = 0,
                    needsReview = 0,
                    rawRows = 0,
                    invalidRows = 0,
                    duplicatesInFile = 0,
                    warnings = emptyList(),
                    failure = "prepare 失败：${prepared.message}",
                )
                results += failed
                return failed
            }
        }
        val confirmed = importer.confirm(ready.attemptId)
        val result = when (confirmed) {
            is ConfirmOutcome.Committed -> ReplayImportResult(
                key = bill.key,
                provider = bill.provider,
                fileName = bill.fileName,
                sha256 = bill.sha256,
                parsed = ready.parsedCount,
                committed = confirmed.insertedEvents,
                skippedDuplicate = confirmed.skippedExisting,
                needsReview = confirmed.needsReviewEvents,
                rawRows = ready.rawRowCount,
                invalidRows = ready.invalidCount,
                duplicatesInFile = ready.duplicateInFileCount,
                warnings = confirmed.warnings,
            )
            is ConfirmOutcome.AlreadyCommitted -> ReplayImportResult(
                key = bill.key,
                provider = bill.provider,
                fileName = bill.fileName,
                sha256 = bill.sha256,
                parsed = ready.parsedCount,
                committed = 0,
                skippedDuplicate = ready.parsedCount,
                needsReview = 0,
                rawRows = ready.rawRowCount,
                invalidRows = ready.invalidCount,
                duplicatesInFile = ready.duplicateInFileCount,
                warnings = listOf("已提交过（幂等跳过）"),
            )
            is ConfirmOutcome.Failed -> ReplayImportResult(
                key = bill.key,
                provider = bill.provider,
                fileName = bill.fileName,
                sha256 = bill.sha256,
                parsed = ready.parsedCount,
                committed = 0,
                skippedDuplicate = 0,
                needsReview = 0,
                rawRows = ready.rawRowCount,
                invalidRows = ready.invalidCount,
                duplicatesInFile = ready.duplicateInFileCount,
                warnings = emptyList(),
                failure = "confirm 失败：${confirmed.message}",
            )
        }
        results += result
        return result
    }

    /** 报告用：每个文件的解析/写入/跳过/待复核/错误。 */
    fun importReport(): String = results.joinToString("\n") { it.reportLine() }
}
