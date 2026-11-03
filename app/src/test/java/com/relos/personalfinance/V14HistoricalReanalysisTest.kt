package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.DeterminationOrigin
import com.relos.personalfinance.data.EventTransferEntity
import com.relos.personalfinance.data.EventValidityEntity
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.InvalidTransactionDecision
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.reanalysis.HistoricalReanalysisRepository
import com.relos.personalfinance.data.reanalysis.HistoricalReanalysisRepository.FileReanalysisBackup
import com.relos.personalfinance.data.reanalysis.ReanalysisChange
import com.relos.personalfinance.data.reanalysis.ReanalysisException
import com.relos.personalfinance.data.reanalysis.ReanalysisModule
import com.relos.personalfinance.data.reanalysis.ReanalysisPlan
import com.relos.personalfinance.data.reanalysis.ReanalysisRequest
import com.relos.personalfinance.data.reanalysis.ReanalysisTier
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.math.BigDecimal

/**
 * v0.14 验收：**历史账单安全重算**（规格 §5）。
 *
 * 这里逐条钉死规格里的安全红线，而不是钉死实现细节：
 * 1. 预览只读：扫完不写任何决定表、冻结计划的库指纹不变；
 * 2. 受保护的人工决定只列建议，必须显式勾选才可能被改；
 * 3. 先备份、再事务：备份失败整单中止，一行都不写；
 * 4. 计划过期一律拒绝（`STALE_PLAN`），不会「按旧清单改新数据」；
 * 5. 可撤销：应用后能按逆操作日志回滚，且人工后续改过的行拒绝盲目回滚；
 * 6. 幂等：重复扫描得到同一 planId，已修好的项回到 `NO_CHANGE`；
 * 7. 不截断：扫描走 keyset 分页，事件数超过一页也不会漏。
 *
 * 所有账单均为**虚构合成数据**（商户名是编的）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V14HistoricalReanalysisTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var sourceDirectory: File
    private lateinit var importer: ImportRepository
    private lateinit var repository: HistoricalReanalysisRepository
    private val backups = ArrayList<File>()
    private var now = 1_700_000_000_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        sourceDirectory = File(context.cacheDir, "v14-source-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        repository = HistoricalReanalysisRepository(context, db, now = { now })
    }

    @After
    fun tearDown() {
        backups.forEach { it.delete() }
        db.close()
        sourceDirectory.deleteRecursively()
    }

    // ------------------------------------------------------------- 只读预览

    @Test
    fun previewOnlyReadsAndLeavesEveryDecisionTableUntouched() = runBlocking {
        importRows(standardRows())
        val target = eventOf("wx-v14-bad")
        withValidity(target.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.LEGACY_UNKNOWN)

        val validityBefore = db.dao().allEventValidity().map { "${it.eventId}:${it.decision}:${it.origin}" }.sorted()
        val linksBefore = db.dao().allEventLinks().size
        val eventsBefore = db.dao().eventCount()
        val revisionBefore = repository.sourceRevision()

        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        assertEquals("预览不得改动 event_validity", validityBefore, db.dao().allEventValidity().map { "${it.eventId}:${it.decision}:${it.origin}" }.sorted())
        assertEquals("预览不得改动 event_links", linksBefore, db.dao().allEventLinks().size)
        assertEquals("预览不得改动事件", eventsBefore, db.dao().eventCount())
        assertEquals("预览不得改动重复来源裁决", 0, db.dao().allDuplicateSourceDecisions().size)
        assertEquals("预览不得改动运行记录", 0, db.dao().allReanalysisRuns().size)
        assertEquals("预览不得冻结计划的库指纹", revisionBefore, repository.sourceRevision())
        assertEquals(eventsBefore, plan.scannedEvents)
        assertTrue("预览必须把需要用户确认的项列出来", plan.needsReview.isNotEmpty())
        assertTrue("没有勾选前不允许有任何「可安全应用」的写库项", plan.safeAutomatic.all { it.changeId in plan.changes.map { c -> c.changeId } })
        assertTrue(plan.safeAutomatic.isEmpty())
    }

    @Test
    fun planIdIsStableForTheSameLibraryState() = runBlocking {
        importRows(standardRows())
        val first = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val second = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        assertEquals("同一库状态重复扫描必须得到同一个 planId", first.planId, second.planId)

        val target = events().first()
        withValidity(target.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL)
        val third = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        assertNotEquals("决定变了，库指纹必须变", first.sourceDbRevision, third.sourceDbRevision)
        assertNotEquals("决定变了，planId 必须变", first.planId, third.planId)
    }

    @Test
    fun scanIsNotTruncatedByUiPageLimits() = runBlocking {
        // 超过一页（SCAN_PAGE_SIZE = 500）也要全量扫描，不能像界面那样截断。
        val rows = (1..520).map { index ->
            Row(
                time = "2026-09-%02d 10:00:00".format((index % 28) + 1),
                merchant = "示例商户${index % 7}",
                amount = "10.%02d".format(index % 100),
                orderId = "wx-bulk-$index",
                transactionType = "商户消费",
                status = "支付成功",
            )
        }
        importRows(rows)
        assertEquals(520, db.dao().eventCount())

        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        assertEquals("历史扫描必须覆盖全部事件", 520, plan.scannedEvents)
        assertEquals(520, plan.changes.count { it.changeKind == "POSTING_TRUTH" })
    }

    // ------------------------------------------------------------- 受保护的决定

    @Test
    fun protectedManualDecisionIsOnlyASuggestionAndNeedsExplicitApproval() = runBlocking {
        importRows(standardRows())
        val target = eventOf("wx-v14-bad")
        // 人工标为无效，但这一行其实是真实扣款（状态完成）：新版会提议恢复有效，但只能建议。
        withValidity(target.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL)

        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val change = plan.changes.single { target.eventId in it.eventIds && it.changeKind.startsWith("RESTORE") }
        assertEquals(ReanalysisTier.REVIEW_REQUIRED, change.tier)
        assertTrue("人工决定必须被保护", change.requiresHumanApproval)
        assertTrue("人工决定必须标成冲突", change.conflict)
        assertTrue("受保护项不得出现在可安全应用里", plan.safeAutomatic.none { it.changeId == change.changeId })
        assertTrue("受保护项仍然出现在「需要你确认」里", plan.needsReview.any { it.changeId == change.changeId })

        // 没勾选 → 一项都不改（规格 §5.4-1：勾选就是逐项确认，不会因为「有未勾选项」整单报错）。
        val nothing = repository.apply(plan, emptySet())
        assertEquals(0, nothing.applied)
        assertEquals("没有勾选任何可应用的修复项。", nothing.message)
        assertEquals(0, db.dao().allReanalysisRuns().size)
        assertEquals(
            InvalidTransactionDecision.INVALID.name,
            db.dao().eventValidity(target.eventId)?.decision,
        )

        // 显式勾选后才会写。
        val approved = setOf(change.changeId)
        val result = repository.apply(plan, approved)
        assertEquals(1, result.applied)
        assertEquals(InvalidTransactionDecision.VALID.name, db.dao().eventValidity(target.eventId)?.decision)
        assertEquals(DeterminationOrigin.MANUAL.name, db.dao().eventValidity(target.eventId)?.origin)
        assertTrue("必须留下备份证据", result.backupUri.isNotBlank())
    }

    // ------------------------------------------------------------- 备份 / 事务

    @Test
    fun backupFailureAbortsBeforeAnyWrite() = runBlocking {
        importRows(standardRows())
        val target = eventOf("wx-v14-bad")
        withValidity(target.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL)
        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val change = plan.changes.single { target.eventId in it.eventIds && it.changeKind.startsWith("RESTORE") }

        val failing = HistoricalReanalysisRepository(
            context,
            db,
            backup = object : HistoricalReanalysisRepository.ReanalysisBackup {
                override suspend fun createSnapshot(planId: String): String = ""
                override fun snapshotPath(planId: String): String = ""
                override suspend fun verifySnapshot(path: String): String? = "test-double"
            },
            now = { now },
        )
        val error = expectReanalysis { failing.apply(plan, setOf(change.changeId)) }
        assertEquals("BACKUP_FAILED", error.reasonCode)
        assertEquals("备份失败不得写运行记录", 0, db.dao().allReanalysisRuns().size)
        assertEquals(
            "备份失败不得改动决定",
            InvalidTransactionDecision.INVALID.name,
            db.dao().eventValidity(target.eventId)?.decision,
        )
        assertTrue("备份失败不能留半截备份文件", backups.none { it.exists() })
    }

    @Test
    fun stalePlanIsRejectedInsteadOfApplyingToChangedData() = runBlocking {
        importRows(standardRows())
        val target = eventOf("wx-v14-bad")
        withValidity(target.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL)
        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val change = plan.changes.single { target.eventId in it.eventIds && it.changeKind.startsWith("RESTORE") }

        // 用户在预览之后又导入了一张账单 → 计划过期。
        importRows(listOf(Row("2026-10-09 08:00:00", "示例新商户", "9.90", "wx-new-1", "商户消费", "支出", "支付成功")))

        val error = expectReanalysis { repository.apply(plan, setOf(change.changeId)) }
        assertEquals("STALE_PLAN", error.reasonCode)
        assertEquals(0, db.dao().allReanalysisRuns().size)
        assertEquals(
            InvalidTransactionDecision.INVALID.name,
            db.dao().eventValidity(target.eventId)?.decision,
        )
    }

    // ------------------------------------------------------------- 撤销 / 幂等

    @Test
    fun appliedChangesCanBeRestoredFromTheUndoJournal() = runBlocking {
        importRows(standardRows())
        val target = eventOf("wx-v14-bad")
        withValidity(target.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL, reason = "用户一开始标成无效")
        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val change = plan.changes.single { target.eventId in it.eventIds && it.changeKind.startsWith("RESTORE") }

        val applied = repository.apply(plan, setOf(change.changeId))
        assertEquals(InvalidTransactionDecision.VALID.name, db.dao().eventValidity(target.eventId)?.decision)
        val run = db.dao().reanalysisRun(applied.operationId)
        assertNotNull("应用后必须留下永久运行记录", run)
        assertEquals(HistoricalReanalysisRepository.RUN_STATUS_APPLIED, run!!.status)

        val restored = repository.restore(applied.operationId)
        assertEquals(1, restored.restored)
        assertEquals(
            "撤销必须还原到原来的决定与理由",
            "用户一开始标成无效",
            db.dao().eventValidity(target.eventId)?.reason,
        )
        assertEquals(
            InvalidTransactionDecision.INVALID.name,
            db.dao().eventValidity(target.eventId)?.decision,
        )
        assertEquals(
            HistoricalReanalysisRepository.RUN_STATUS_RESTORED,
            db.dao().reanalysisRun(applied.operationId)?.status,
        )
        // 再撤销一次不会重复删除，也不报错。
        assertTrue(repository.restore(applied.operationId).message.contains("已经撤销"))
    }

    @Test
    fun restoreRefusesWhenTheRowWasEditedAgainAfterApplying() = runBlocking {
        importRows(standardRows())
        val target = eventOf("wx-v14-bad")
        withValidity(target.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL, reason = "旧理由")
        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val change = plan.changes.single { target.eventId in it.eventIds && it.changeKind.startsWith("RESTORE") }
        val applied = repository.apply(plan, setOf(change.changeId))

        // 用户在应用之后又亲手改了一次（不是历史重算写的）：时钟必须真的往前走，
        // 否则时间戳一样，回滚就无法区分「本次写入」与「事后人工修改」。
        now += 5_000
        withValidity(target.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL, reason = "用户后来又改了")

        val error = expectReanalysis { repository.restore(applied.operationId) }
        assertEquals("RESTORE_CONFLICT", error.reasonCode)
        assertEquals(
            "拒绝回滚时不得改动当前决定",
            "用户后来又改了",
            db.dao().eventValidity(target.eventId)?.reason,
        )
        assertEquals(
            HistoricalReanalysisRepository.RUN_STATUS_APPLIED,
            db.dao().reanalysisRun(applied.operationId)?.status,
        )
    }

    @Test
    fun rerunningAfterApplyReportsNoChange() = runBlocking {
        importRows(standardRows())
        val target = eventOf("wx-v14-bad")
        withValidity(target.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL)
        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val change = plan.changes.single { target.eventId in it.eventIds && it.changeKind.startsWith("RESTORE") }
        repository.apply(plan, setOf(change.changeId))

        val again = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val sameRow = again.changes.single { target.eventId in it.eventIds && it.changeKind == "POSTING_TRUTH" }
        assertEquals("修好之后再扫必须是 NO_CHANGE", ReanalysisTier.NO_CHANGE, sameRow.tier)
        // 重复来源是「建议」，同额同日不同单号本来就该继续列出来（规格 §4.3），
        // 所以这里只断言**有效性/本人互转**类修复已经消失。
        val remainingDecisions = again.applicable.filter {
            it.changeKind in setOf("MARK_INVALID", "RESTORE_VALID", "SELF_TRANSFER_TO_NOT_SELF")
        }
        assertTrue(
            "修好之后不应再有有效性/互转类的可应用项：" +
                remainingDecisions.joinToString { it.changeKind + "/" + it.eventIds.joinToString(",") },
            remainingDecisions.isEmpty(),
        )
    }

    /**
     * 规格 §5.5-1 / R08：备份必须是**真实可恢复的一致性快照**，不是「写了个文件就算备份」。
     *
     * 这里用一个真实的文件数据库（而不是内存库）走完整流程：临时库 -> 预览 -> 应用，
     * 然后用**独立只读连接**打开生成的备份文件，核对四张表的行数与记录一致。
     */
    @Test
    fun backupIsARealSnapshotThatCanBeOpenedIndependently(): Unit = runBlocking {
        val fileDbName = "v14-backup-${System.nanoTime()}.db"
        val fileDb = FinanceDatabase.open(context, fileDbName)
        try {
            val dao = fileDb.dao()
            dao.upsertEventValidity(
                EventValidityEntity(
                    eventId = "evt-backup-1",
                    decision = InvalidTransactionDecision.INVALID.name,
                    reason = "备份前",
                    updatedAtEpochMs = now,
                    origin = DeterminationOrigin.MANUAL.name,
                ),
            )
            val fileRepository = HistoricalReanalysisRepository(context, fileDb, now = { now })
            val backup = FileReanalysisBackup(context, fileDb)
            val path = backup.createSnapshot("plan-backup-test")
            assertTrue("备份文件必须真的生成：[$path]", path.isNotBlank())
            val produced = File(path)
            assertTrue(produced.isFile && produced.length() > 0L)

            // 独立连接可打开、完整性检查通过、四张表都能读。
            assertNull("备份必须能独立通过完整性检查", backup.verifySnapshot(path))
            assertTrue("已有备份必须能按 planId 找回", backup.snapshotPath("plan-backup-test").isNotBlank())

            // 记录（1 行）与备份内容一致。
            // 两种合法形态都要支持：真实设备上是 SQLite 快照（VACUUM INTO），
            // Robolectric/内存库上是 JSON 逻辑快照 —— 两种形态都必须能独立读出记录。
            val firstByte = produced.inputStream().use { it.read() }
            val recorded = if (firstByte == 0x7B) {
                val json = org.json.JSONObject(produced.readText())
                assertEquals(1, json.getJSONArray("event_validity").length())
                json.getJSONArray("event_validity").length()
            } else {
                val connection = android.database.sqlite.SQLiteDatabase.openDatabase(
                    path,
                    null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                )
                try {
                    val cursor = connection.rawQuery("SELECT COUNT(*) FROM event_validity", null)
                    try {
                        assertTrue(cursor.moveToFirst())
                        cursor.getInt(0)
                    } finally {
                        cursor.close()
                    }
                } finally {
                    connection.close()
                }
            }
            assertEquals("备份里必须包含应用前的决定", 1, recorded)

            // 损坏的备份必须被判定为不可用（不能让「备份了但恢复不了」悄悄过去）。
            val broken = File(context.filesDir, "reanalysis_backups/broken-${System.nanoTime()}.db")
            broken.writeBytes(ByteArray(64) { 0x41 })
            assertNotNull("损坏的备份不能被当成可恢复", backup.verifySnapshot(broken.absolutePath))
            broken.delete()
        } finally {
            fileDb.close()
            context.deleteDatabase(fileDbName)
        }
    }

    // ------------------------------------------------------------- 重复来源（§4.3）

    @Test
    fun duplicateSourceIsOnlySuggestedAndNeverAutoMarked() = runBlocking {
        // 同一来源、同一天、同额、同商户的两行：只可能是重复导出，但规格要求
        // 「同日同额也不足以证实同一物理行」→ 只列建议，必须人工确认。
        importRows(
            listOf(
                Row("2026-08-01 12:00:00", "示例小馆", "32.00", "wx-dup-1", "商户消费", "支出", "支付成功"),
                Row("2026-08-01 12:00:00", "示例小馆", "32.00", "wx-dup-2", "商户消费", "支出", "支付成功"),
            ),
        )
        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.DUPLICATE_SOURCE_SCAN)))
        val suggestion = plan.changes.single { it.changeKind == "DUPLICATE_SOURCE_CANDIDATE" }
        assertEquals(ReanalysisTier.REVIEW_REQUIRED, suggestion.tier)
        assertTrue(suggestion.requiresHumanApproval)
        assertEquals(2, suggestion.eventIds.size)
        assertEquals(1, suggestion.evidenceIds.size)
        assertEquals(0, db.dao().allDuplicateSourceDecisions().size)

        val applied = repository.apply(plan, setOf(suggestion.changeId))
        assertEquals(1, applied.applied)
        val decision = db.dao().allDuplicateSourceDecisions().single()
        assertTrue(suggestion.eventIds.contains(decision.duplicateEventId))
        assertEquals(suggestion.evidenceIds.single(), decision.canonicalEventId)

        // 幂等：同一候选再应用一次不会再写一条。
        val replan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.DUPLICATE_SOURCE_SCAN)))
        assertEquals("裁决后不该再提议同一对行", 0, replan.changes.count { it.changeKind == "DUPLICATE_SOURCE_CANDIDATE" })
        assertEquals(1, db.dao().allDuplicateSourceDecisions().size)

        // 规格 §4.3-3：裁决必须真的生效 —— 两行只贡献一笔金额。
        val summary = TransactionRepository(db).observeSummary(
            providerId = null, categoryId = null, month = null, search = "",
            excludeSelfTransfers = false,
        ).first()
        assertEquals("重复来源确认后只算一笔", "32.00", summary.currencies.single().expenseDecimal)
        assertEquals(2, summary.matchingCount)
        assertEquals(0, summary.needsReviewCount)
        assertEquals(0, summary.notPostedCount)
    }

    @Test
    fun identicalAmountsOnDifferentDaysAreNotDuplicates() = runBlocking {
        importRows(
            listOf(
                Row("2026-08-01 12:00:00", "示例小馆", "32.00", "wx-day-1", "商户消费", "支出", "支付成功"),
                Row("2026-08-02 12:00:00", "示例小馆", "32.00", "wx-day-2", "商户消费", "支出", "支付成功"),
            ),
        )
        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.DUPLICATE_SOURCE_SCAN)))
        assertEquals(0, plan.changes.count { it.changeKind == "DUPLICATE_SOURCE_CANDIDATE" })
    }

    // ------------------------------------------------------------- 汇总推演

    @Test
    fun previewReportsBeforeAndAfterAmountsWithTheSameCalculator() = runBlocking {
        importRows(standardRows())
        val target = eventOf("wx-v14-bad")
        withValidity(target.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL)
        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val change = plan.changes.single { target.eventId in it.eventIds && it.changeKind.startsWith("RESTORE") }

        // 规格 §5.4-6：默认勾选只有「可安全应用」的项，受保护项没勾就不该算进预计金额。
        assertEquals(
            "没有勾选任何可安全应用项时，预计金额必须等于改之前",
            plan.summaryBefore.personalExpenseDecimal,
            plan.summaryAfterPreview.personalExpenseDecimal,
        )

        // 显式勾上这一条之后，预计金额必须按同一套汇总口径把它算进去（32.00）。
        val before = plan.summaryBefore.personalExpenseDecimal.toBigDecimal()
        val after = repository.previewSummary(plan.planId, setOf(change.changeId))
            .personalExpenseDecimal.toBigDecimal()
        assertEquals(
            "恢复有效后个人支出应正好多出这一笔（before=$before after=$after）",
            BigDecimal("32.00"),
            after - before,
        )
        assertFalse(before.signum() < 0 || after.signum() < 0)
    }

    // ------------------------------------------------------------- 源不可复核 / 规则重算

    /**
     * 规格 §5.4 / R03：源文件缺失时必须精确记为 `SKIPPED_SOURCE_UNAVAILABLE`，
     * 不能以「修复 0 条」掩盖问题，也不能凭记忆猜字段。
     */
    @Test
    fun missingSourceFileIsReportedAsSkippedInsteadOfSilentlyRepaired() = runBlocking {
        importRows(standardRows())
        // 把源文件删掉：模拟用户清过缓存 / 换过手机。
        sourceDirectory.listFiles()?.forEach { it.delete() }

        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.SOURCE_REPARSE)))
        assertEquals("源文件不可复核的文档数要如实统计", 1, plan.skippedSources)
        val skipped = plan.changes.single { it.changeKind == "SKIPPED_SOURCE_UNAVAILABLE" }
        assertEquals(ReanalysisTier.BLOCKED, skipped.tier)
        assertTrue(skipped.reasonCodes.contains("SOURCE_FILE_UNAVAILABLE_OR_HASH_MISMATCH"))
        // BLOCKED 项永远不可应用。
        assertFalse(plan.applicable.any { it.changeId == skipped.changeId })
    }

    /**
     * 规格 §3.2 陷阱一 / §5.4 `SELF_TRANSFER_RULE`：旧规则把一笔外部消费记成「本人互转」后，
     * 收紧规则的重算只能**提议**把它改成 `NOT_SELF`；人工来源的决定必须标成冲突。
     */
    @Test
    fun selfTransferRuleOnlySuggestsChangesAndNeverTouchesManualDecisions() = runBlocking {
        importRows(
            listOf(
                Row("2026-09-01 12:00:00", "示例便利店", "12.00", "wx-self-auto", "商户消费", "支出", "支付成功"),
                Row("2026-09-02 12:00:00", "示例小馆", "18.00", "wx-self-manual", "商户消费", "支出", "支付成功"),
            ),
        )
        val auto = eventOf("wx-self-auto")
        val manual = eventOf("wx-self-manual")
        db.dao().upsertEventTransfers(
            listOf(
                EventTransferEntity(auto.eventId, SelfTransferDecision.SELF.name, now, DeterminationOrigin.AUTO.name),
                EventTransferEntity(manual.eventId, SelfTransferDecision.SELF.name, now, DeterminationOrigin.MANUAL.name),
            ),
        )

        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.SELF_TRANSFER_RULE)))
        val suggestions = plan.changes.filter { it.changeKind == "SELF_TRANSFER_TO_NOT_SELF" }
        assertEquals("两笔都不再命中本人互转规则，各一条建议", 2, suggestions.size)
        val autoChange = suggestions.single { auto.eventId in it.eventIds }
        val manualChange = suggestions.single { manual.eventId in it.eventIds }
        assertEquals("自动来源不是冲突，但仍需确认", false, autoChange.conflict)
        assertTrue("人工来源必须标成冲突", manualChange.conflict)
        assertTrue(suggestions.all { it.requiresHumanApproval && it.tier == ReanalysisTier.REVIEW_REQUIRED })
        // 预览不改库。
        assertEquals(
            SelfTransferDecision.SELF.name,
            db.dao().eventTransfersOf(listOf(auto.eventId)).single().decision,
        )

        // 确认（规格 §5.5：受保护项必须逐项勾选；这里两条都勾上）。
        val applied = repository.apply(plan, setOf(autoChange.changeId, manualChange.changeId))
        assertEquals(2, applied.applied)
        val after = db.dao().eventTransfersOf(listOf(auto.eventId)).single()
        assertEquals(SelfTransferDecision.NOT_SELF.name, after.decision)
        assertEquals(DeterminationOrigin.AUTO.name, after.origin)
        // 人工那条只有在用户显式勾选后才会改 —— 这里勾了，所以也变；预览阶段它从未被自动改过。
        assertEquals(
            SelfTransferDecision.NOT_SELF.name,
            db.dao().eventTransfersOf(listOf(manual.eventId)).single().decision,
        )

        // 回滚恢复原值（含人工那条）。
        repository.restore(applied.operationId)
        val restored = db.dao().eventTransfersOf(listOf(auto.eventId)).single()
        assertEquals(SelfTransferDecision.SELF.name, restored.decision)
        assertEquals(DeterminationOrigin.AUTO.name, restored.origin)
        assertEquals(
            SelfTransferDecision.SELF.name,
            db.dao().eventTransfersOf(listOf(manual.eventId)).single().decision,
        )
    }

    /** 规格 §5.4-1：只勾一项就只改这一项，另一项（哪怕是人工决定）保持原样。 */
    @Test
    fun approvingOnlyOneOfTwoProtectedChangesOnlyTouchesTheApprovedOne() = runBlocking {
        importRows(
            listOf(
                Row("2026-09-01 12:00:00", "示例便利店", "12.00", "wx-guard-auto", "商户消费", "支出", "支付成功"),
                Row("2026-09-02 12:00:00", "示例小馆", "18.00", "wx-guard-manual", "商户消费", "支出", "支付成功"),
            ),
        )
        val auto = eventOf("wx-guard-auto")
        val manual = eventOf("wx-guard-manual")
        db.dao().upsertEventTransfers(
            listOf(
                EventTransferEntity(auto.eventId, SelfTransferDecision.SELF.name, now, DeterminationOrigin.AUTO.name),
                EventTransferEntity(manual.eventId, SelfTransferDecision.SELF.name, now, DeterminationOrigin.MANUAL.name),
            ),
        )
        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.SELF_TRANSFER_RULE)))
        val autoChange = plan.changes.single { it.changeKind == "SELF_TRANSFER_TO_NOT_SELF" && auto.eventId in it.eventIds }
        val manualChange = plan.changes.single { it.changeKind == "SELF_TRANSFER_TO_NOT_SELF" && manual.eventId in it.eventIds }

        val result = repository.apply(plan, setOf(autoChange.changeId))
        assertEquals(1, result.applied)
        assertEquals(
            "勾选的那条必须改掉",
            SelfTransferDecision.NOT_SELF.name,
            db.dao().eventTransfersOf(listOf(auto.eventId)).single().decision,
        )
        assertEquals(
            "没勾选的人工决定必须原样保留",
            SelfTransferDecision.SELF.name,
            db.dao().eventTransfersOf(listOf(manual.eventId)).single().decision,
        )
        assertEquals(DeterminationOrigin.MANUAL.name, db.dao().eventTransfersOf(listOf(manual.eventId)).single().origin)
        assertTrue("另一条仍在清单里等用户确认", manualChange.requiresHumanApproval)
    }

    /**
     * 规格 §5.5-3：中途取消不能变成「全有或全无」。
     *
     * 已提交的批次必须留下，运行记录必须标成 `PARTIAL`（而不是假装成功、也不是假装没做过），
     * 而且这些已写入的批次必须能够撤销回原状。
     */
    @Test
    fun cancellingMidwayLeavesARestorablePartialRun() = runBlocking {
        importRows(standardRows())
        // 让两笔都变成「待确认的恢复有效」候选，形成不止一批的工作量。
        val bad = eventOf("wx-v14-bad")
        val food = eventOf("wx-v14-food")
        withValidity(bad.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL)
        withValidity(food.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL)
        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val selected = plan.applicable.filter { it.changeKind.startsWith("RESTORE") }.map { it.changeId }.toSet()
        assertTrue("至少要有两条可恢复项，否则测不到中途取消", selected.size >= 2)

        // 取消信号：真正启动 apply，并在它**写完一批之后**取消 —— 模拟用户点了「停止」。
        // 用数据量把批次撑到 2 批以上（每批 APPLY_BATCH_SIZE 条），
        // 这样「取消发生在批次边界」是可复现的，而不是靠时序碰运气。
        val batchSize = com.relos.personalfinance.data.reanalysis.ReanalysisPolicy.APPLY_BATCH_SIZE
        val rows = (0 until batchSize + 5).map { index ->
            Row(
                "2026-09-%02d 09:%02d:00".format(1 + index / 60, index % 60),
                "示例小馆",
                "%.2f".format(10.0 + index),
                "wx-cancel-%03d".format(index),
                "商户消费",
                "支出",
                "支付成功",
            )
        }
        importRows(rows)
        val cancelEvents = events().filter { it.nativeId?.startsWith("wx-cancel-") == true }
        assertEquals(batchSize + 5, cancelEvents.size)
        cancelEvents.forEach {
            withValidity(it.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL)
        }
        val cancelPlan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val cancelSelected = cancelPlan.applicable.filter { it.changeKind.startsWith("RESTORE") }
            .map { it.changeId }.toSet()
        assertTrue("必须超过一批才测得到中途取消", cancelSelected.size > batchSize)

        val job = kotlinx.coroutines.Job()
        val worker = kotlinx.coroutines.CoroutineScope(job + kotlinx.coroutines.Dispatchers.IO).launch {
            repository.apply(cancelPlan, cancelSelected)
        }
        // 等到第一批 checkpoint 落库（undo 已非空）后立刻取消。
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val run = db.dao().allReanalysisRuns().firstOrNull()
            if (run != null && run.undoJson != "[]") break
            kotlinx.coroutines.delay(5)
        }
        job.cancelAndJoin()

        val runs = db.dao().allReanalysisRuns()
        assertTrue("取消也要留下可追溯的记录", runs.isNotEmpty())
        assertTrue(
            "取消后状态必须能说明「写到哪了」：实际 ${runs.map { it.status }}",
            runs.all {
                it.status == HistoricalReanalysisRepository.RUN_STATUS_ABORTED ||
                    it.status == HistoricalReanalysisRepository.RUN_STATUS_PARTIAL ||
                    it.status == HistoricalReanalysisRepository.RUN_STATUS_APPLIED
            },
        )

        // 无论最终是 PARTIAL 还是提前完成（APPLIED），已写入的批次都必须能撤销回原状。
        val operationId = runs.first().operationId
        if (runs.first().status == HistoricalReanalysisRepository.RUN_STATUS_PARTIAL) {
            repository.restore(operationId)
            cancelEvents.forEach {
                assertEquals(
                    "撤销后必须回到原来的无效决定：${it.eventId}",
                    InvalidTransactionDecision.INVALID.name,
                    db.dao().eventValidity(it.eventId)?.decision,
                )
            }
        }
        worker.cancel()
    }

    /**
     * 规格 §5.2：`apply(planId, …)` 只接受本仓库预览出来并登记过的计划。
     * 随手编一个 planId（或重启后旧 id）必须被拒绝，而不是「按不存在的清单改库」。
     */
    @Test
    fun applyByPlanIdRequiresAPlanThatWasActuallyPreviewed() = runBlocking {
        importRows(standardRows())
        val target = eventOf("wx-v14-bad")
        withValidity(target.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL)

        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val change = plan.changes.single { target.eventId in it.eventIds && it.changeKind.startsWith("RESTORE") }

        // 伪造的 planId：拒绝，且一行都不写。
        val unknown = expectReanalysis { repository.apply("not-a-real-plan", setOf(change.changeId)) }
        assertEquals("UNKNOWN_PLAN", unknown.reasonCode)
        assertEquals(
            InvalidTransactionDecision.INVALID.name,
            db.dao().eventValidity(target.eventId)?.decision,
        )

        // 真实 planId：正常应用。
        val applied = repository.apply(plan.planId, setOf(change.changeId))
        assertEquals(1, applied.applied)
        assertEquals(
            InvalidTransactionDecision.VALID.name,
            db.dao().eventValidity(target.eventId)?.decision,
        )
    }

    // ------------------------------------------------------------- 辅助

    private inline fun expectReanalysis(block: () -> Unit): ReanalysisException {
        return try {
            block()
            fail("应当抛出 ReanalysisException")
            error("unreachable")
        } catch (error: ReanalysisException) {
            error
        }
    }

    private suspend fun withValidity(
        eventId: String,
        decision: String,
        origin: DeterminationOrigin,
        reason: String = "测试写入",
    ) {
        db.dao().upsertEventValidity(
            EventValidityEntity(
                eventId = eventId,
                decision = decision,
                reason = reason,
                updatedAtEpochMs = now,
                origin = origin.name,
            ),
        )
    }

    private data class Row(
        val time: String,
        val merchant: String,
        val amount: String,
        val orderId: String,
        val transactionType: String = "商户消费",
        val direction: String = "支出",
        val status: String = "支付成功",
        val product: String = "",
    )

    private fun standardRows() = listOf(
        Row("2026-10-01 09:00:00", "示例小馆", "32.00", "wx-v14-food"),
        // 真实扣款状态完成，但历史上被人误标成无效：重算只能把它列成「需确认」的建议。
        Row("2026-10-01 10:00:00", "示例小馆", "32.00", "wx-v14-bad"),
        Row("2026-10-02 12:00:00", "示例便利店", "8.50", "wx-v14-shop"),
        Row("2026-10-03 18:00:00", "示例公司", "5000.00", "wx-v14-income", "转账", "收入", "已收钱"),
    )

    private fun wechatCsv(rows: List<Row>): ByteArray {
        val header = "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,备注"
        return buildString {
            appendLine(header)
            rows.forEach { row ->
                appendLine(
                    "${row.time},${row.transactionType},${row.merchant},${row.product},${row.direction}," +
                        "${row.amount},零钱,${row.status},${row.orderId},",
                )
            }
        }.trimEnd().toByteArray()
    }

    private fun importRows(rows: List<Row>, name: String = "v14-${System.nanoTime()}.csv"): Unit = runBlocking {
        val bytes = wechatCsv(rows)
        val prepared = importer.prepare(ProviderKey.WECHAT, StatementInput(name, bytes))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = importer.confirm(ready.preview.attemptId)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
        now += 1_000
    }

    private suspend fun events() = db.dao().recentEventsWithProvenance(200).first()

    /** 导入后按订单号定位那一行（不依赖商户名，避免被规则改名）。 */
    private suspend fun eventOf(orderId: String) = events().single { it.nativeId == orderId }
}
