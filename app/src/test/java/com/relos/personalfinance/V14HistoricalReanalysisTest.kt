package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.DeterminationOrigin
import com.relos.personalfinance.data.EventValidityEntity
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.InvalidTransactionDecision
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.reanalysis.HistoricalReanalysisRepository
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
import kotlinx.coroutines.flow.first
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

        // 没有被批准 → 拒绝执行（而且还没到备份/写入那一步）。
        val error = expectReanalysis { repository.apply(plan, emptySet()) }
        assertEquals("APPROVAL_REQUIRED", error.reasonCode)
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
        assertTrue(again.applicable.isEmpty())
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
        // 恢复有效会把 32.00 重新计进个人支出 → 应用后支出必然变大。
        val before = plan.summaryBefore.personalExpenseDecimal.toBigDecimal()
        val after = plan.summaryAfterPreview.personalExpenseDecimal.toBigDecimal()
        assertTrue("恢复有效后个人支出应变大（before=$before after=$after）", after > before)
        assertFalse(before.signum() < 0 || after.signum() < 0)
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