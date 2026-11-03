package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.DeterminationOrigin
import com.relos.personalfinance.data.EventLinkEntity
import com.relos.personalfinance.data.EventValidityEntity
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.InvalidTransactionDecision
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.LinkOrigin
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.reanalysis.HistoricalReanalysisRepository
import com.relos.personalfinance.data.reanalysis.ReanalysisChange
import com.relos.personalfinance.data.reanalysis.ReanalysisException
import com.relos.personalfinance.data.reanalysis.ReanalysisModule
import com.relos.personalfinance.data.reanalysis.ReanalysisRequest
import com.relos.personalfinance.data.reanalysis.ReanalysisTier
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
 * v0.14 验收（规格 §5.4 逐条）：**历史重算的选择性应用、按勾选重算、未实现模块、
 * 证据字段、过期计划、以及「已关联也能当重复参照」**。
 *
 * V14 钉的是安全红线（只读、备份、撤销、幂等），这里补的是 §5.4 里「必须做对、
 * 但之前没覆盖」的几条行为约定。全部使用虚构合成账单。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V15ReanalysisSpecTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var sourceDirectory: File
    private lateinit var importer: ImportRepository
    private lateinit var repository: HistoricalReanalysisRepository
    private var now = 1_700_000_000_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        sourceDirectory = File(context.cacheDir, "v15-source-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        repository = HistoricalReanalysisRepository(context, db, now = { now })
    }

    @After
    fun tearDown() {
        db.close()
        sourceDirectory.deleteRecursively()
    }

    // ------------------------------------------------- 选择性应用（§5.4-1）

    @Test
    fun approvingTwoOfManyChangesOnlyTouchesThoseTwo() = runBlocking {
        // 四条「历史误标无效」的真实扣款：重算会各给一条 RESTORE_VALID 建议。
        importRows(
            listOf(
                Row("2026-10-01 09:00:00", "示例小馆", "32.00", "v15-a"),
                Row("2026-10-02 09:00:00", "示例小馆", "33.00", "v15-b"),
                Row("2026-10-03 09:00:00", "示例小馆", "34.00", "v15-c"),
                Row("2026-10-04 09:00:00", "示例小馆", "35.00", "v15-d"),
            ),
        )
        val rows = db.dao().recentEventsWithProvenance(50).first()
        rows.forEach { event ->
            withValidity(event.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL)
        }

        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.POSTING_TRUTH)))
        val changes = plan.changes.filter { it.changeKind == "RESTORE_VALID" }
        assertEquals("四条误标记录都应给出恢复有效的建议", 4, changes.size)

        // 只批准前两条：其余两条**绝不能**被顺手改掉。
        val approved = changes.take(2).map { it.changeId }.toSet()
        val result = repository.apply(plan.planId, approved)
        assertEquals(2, result.applied)
        assertEquals(0, result.conflicts)

        val restored = changes.take(2).map { it.eventIds.single() }.toSet()
        val untouched = changes.drop(2).map { it.eventIds.single() }.toSet()
        restored.forEach { eventId ->
            assertEquals(
                "被勾选的记录必须恢复有效",
                InvalidTransactionDecision.VALID.name,
                db.dao().eventValidity(eventId)?.decision,
            )
        }
        untouched.forEach { eventId ->
            assertEquals(
                "没勾选的记录必须保持原样（不能因为同批提交被顺手改掉）",
                InvalidTransactionDecision.INVALID.name,
                db.dao().eventValidity(eventId)?.decision,
            )
        }
    }

    // --------------------------------------- 预览金额按勾选重算（§5.4-5/6）

    @Test
    fun previewSummaryFollowsTheCurrentSelectionInsteadOfAllCandidates() = runBlocking {
        importRows(
            listOf(
                Row("2026-10-01 09:00:00", "示例小馆", "32.00", "v15-s1"),
                Row("2026-10-02 09:00:00", "示例小馆", "33.00", "v15-s2"),
            ),
        )
        val rows = db.dao().recentEventsWithProvenance(50).first()
        rows.forEach { withValidity(it.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL) }

        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.POSTING_TRUTH)))
        val changes = plan.changes.filter { it.changeKind == "RESTORE_VALID" }
        assertEquals(2, changes.size)

        // 默认一条都不勾：预计金额必须与「改之前」完全一致。
        val none = repository.previewSummary(plan.planId, emptySet())
        assertEquals(plan.summaryBefore.personalExpenseDecimal, none.personalExpenseDecimal)

        // 只勾一条：金额只能按这一条算，不能把两条的假设效果都算进去。
        val one = repository.previewSummary(plan.planId, setOf(changes.first().changeId))
        val all = repository.previewSummary(plan.planId, changes.map { it.changeId }.toSet())
        val base = BigDecimal(plan.summaryBefore.personalExpenseDecimal)
        val single = BigDecimal(one.personalExpenseDecimal)
        val both = BigDecimal(all.personalExpenseDecimal)
        assertEquals(
            "只勾一条时，个人支出增量必须正好是那一条的金额",
            BigDecimal(changes.first().eventIds.single().let { id -> rows.single { it.eventId == id }.amountDecimal }),
            single - base,
        )
        assertTrue("勾两条必须比勾一条多（否则说明没有按勾选集合重算）", both > single)
    }

    // ------------------------------------ 未实现模块必须显式报告（§5.4-4）

    @Test
    fun modulesThatAreNotWiredReportNotImplementedInsteadOfFakeSuccess() = runBlocking {
        importRows(listOf(Row("2026-10-01 09:00:00", "示例小馆", "32.00", "v15-mod")))

        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val notImplemented = plan.changes.filter { it.changeKind == "MODULE_NOT_IMPLEMENTED" }

        assertEquals(
            "未接入的模块（当前只剩分类统计投影）必须各报一条 NOT_IMPLEMENTED",
            ReanalysisModule.NOT_IMPLEMENTED.size,
            notImplemented.size,
        )
        assertTrue(
            "未实现模块只能是 BLOCKED，不能显示成可应用",
            notImplemented.all { it.tier == ReanalysisTier.BLOCKED },
        )
        assertTrue(
            "未实现模块必须带 NOT_IMPLEMENTED 原因码",
            notImplemented.all { "NOT_IMPLEMENTED" in it.reasonCodes },
        )
        assertTrue(
            "计划里必须有文字说明，不能只说「扫描成功」",
            plan.errors.any { it.contains("NOT_IMPLEMENTED") },
        )
        assertTrue(
            "未实现模块不得进入可应用清单",
            notImplemented.none { it.changeId in plan.applicable.map { change -> change.changeId } },
        )
    }

    // ----------------------------------------- 证据字段（§5.4-7）

    @Test
    fun duplicateCandidateCarriesMerchantAmountAndSourceFileEvidence() = runBlocking {
        importRows(
            listOf(
                Row("2026-10-05 12:00:00", "示例便利店", "8.50", "v15-dup-1"),
                Row("2026-10-05 12:00:00", "示例便利店", "8.50", "v15-dup-2"),
            ),
            name = "v15-duplicate.csv",
        )

        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.DUPLICATE_SOURCE_SCAN)))
        val duplicate = plan.changes.single { it.changeKind == "DUPLICATE_SOURCE_CANDIDATE" }

        val evidence = JSONObject(duplicate.beforeJson)
        assertEquals("示例便利店", evidence.getString("merchant"))
        assertEquals("8.5", BigDecimal(evidence.getString("amount")).stripTrailingZeros().toPlainString())
        assertEquals("2026-10-05 12:00:00", evidence.getString("occurredAt"))
        assertEquals("WECHAT", evidence.getString("providerId"))
        assertEquals("原始文件必须能显示出来", "v15-duplicate.csv", evidence.getString("fileName"))
        assertTrue(
            "证据里必须有身份标识（订单号或事件 ID）",
            evidence.optString("nativeId").isNotBlank() || evidence.getString("eventId").isNotBlank(),
        )

        val proposed = JSONObject(duplicate.proposedAfterJson)
        assertEquals("保留的那条也要能看出是哪一份文件", "v15-duplicate.csv", proposed.getString("canonicalFileName"))
    }

    // --------------------------------- 重复来源的证据强度（§5.4-3）

    @Test
    fun duplicateStrengthSeparatesProvableIdentityFromSameDaySameAmount() = runBlocking {
        // 同一交易单号、同一天、同金额的两行：只可能是同一条物理交易被重复导入 → 确定重复。
        // 单号不同的两行：只能算「同日同额同商户」的疑似重复。
        importRows(
            listOf(
                Row("2026-10-06 12:00:00", "示例便利店", "8.50", "v15-same-order"),
                Row("2026-10-06 12:30:00", "示例便利店", "8.50", "v15-same-order"),
                Row("2026-10-07 12:00:00", "示例便利店", "9.50", "v15-other-1"),
                Row("2026-10-07 12:00:00", "示例便利店", "9.50", "v15-other-2"),
            ),
            name = "v15-strength.csv",
        )

        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.DUPLICATE_SOURCE_SCAN)))
        val duplicates = plan.changes.filter { it.changeKind == "DUPLICATE_SOURCE_CANDIDATE" }
        assertEquals("两组各一条候选", 2, duplicates.size)

        val exact = duplicates.single { "DUPLICATE_EXACT" in it.reasonCodes }
        assertEquals(
            "单号一致必须归为确定重复",
            "DUPLICATE_EXACT",
            JSONObject(exact.proposedAfterJson).getString("strength"),
        )
        val suspected = duplicates.single { "DUPLICATE_SUSPECTED" in it.reasonCodes }
        assertEquals(
            "单号不同只能归为疑似重复",
            "DUPLICATE_SUSPECTED",
            JSONObject(suspected.proposedAfterJson).getString("strength"),
        )
        assertTrue(
            "无论证据强弱，都不能自动裁决（downloadfile-13 §4.3）",
            duplicates.all { it.requiresHumanApproval && it.tier == ReanalysisTier.REVIEW_REQUIRED },
        )
        assertTrue("疑似重复不得进入可安全应用", suspected.changeId !in plan.safeAutomatic.map { it.changeId })
    }

    // ------------------------------------- 过期计划检测（§5.4-8）

    @Test
    fun stalePlanIsRejectedAfterACategoryDecisionChanges() = runBlocking {
        importRows(
            listOf(
                Row("2026-10-01 09:00:00", "示例小馆", "32.00", "v15-stale"),
                Row("2026-10-02 09:00:00", "示例小馆", "33.00", "v15-stale-2"),
            ),
        )
        val rows = db.dao().recentEventsWithProvenance(50).first()
        rows.forEach { withValidity(it.eventId, InvalidTransactionDecision.INVALID.name, DeterminationOrigin.MANUAL) }

        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.POSTING_TRUTH)))
        val change = plan.changes.first { it.changeKind == "RESTORE_VALID" }

        // 预览之后用户改了分类：库指纹变化，旧计划必须作废（否则会「按旧清单改新数据」）。
        TransactionRepository(db).setCategoryId(rows.first().eventId, "FOOD")

        val error = expectReanalysis { repository.apply(plan.planId, setOf(change.changeId)) }
        assertEquals("STALE_PLAN", error.reasonCode)
        assertEquals(
            "被拒绝时不得写入任何决定",
            InvalidTransactionDecision.INVALID.name,
            db.dao().eventValidity(change.eventIds.single())?.decision,
        )
    }

    // --------------------------- 已关联的行照样能当重复参照（§5.4-2）

    @Test
    fun duplicateDetectionStillWorksWhenOneRowIsAlreadyLinked() = runBlocking {
        importRows(
            listOf(
                Row("2026-10-06 12:00:00", "示例药房", "66.00", "v15-link-1"),
                Row("2026-10-06 12:00:00", "示例药房", "66.00", "v15-link-2"),
                Row("2026-10-07 12:00:00", "示例药房", "12.00", "v15-link-3"),
            ),
        )
        val rows = db.dao().recentEventsWithProvenance(50).first()
        val first = rows.single { it.nativeId == "v15-link-1" }
        val third = rows.single { it.nativeId == "v15-link-3" }

        // 第一条已经参与退款关联：旧实现会因此把整组排除，永远发现不了重复导入。
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "v15-link-refund",
                kind = LinkKind.REFUND.name,
                primaryEventId = third.eventId,
                secondaryEventId = first.eventId,
                createdAtEpochMs = now,
                isFullRefund = false,
                origin = LinkOrigin.MANUAL.name,
            ),
        )

        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.DUPLICATE_SOURCE_SCAN)))
        val duplicate = plan.changes.filter { it.changeKind == "DUPLICATE_SOURCE_CANDIDATE" }
        assertEquals("已关联的同额同日记录仍然必须能作为重复候选被发现", 1, duplicate.size)
        assertTrue(
            "候选里必须包含那条已关联的记录",
            duplicate.single().eventIds.contains(first.eventId),
        )
        assertTrue(
            "重复候选只能是「需要你确认」，不能自动裁决",
            duplicate.single().requiresHumanApproval &&
                duplicate.single().tier == ReanalysisTier.REVIEW_REQUIRED,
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

    private fun importRows(rows: List<Row>, name: String = "v15-${System.nanoTime()}.csv"): Unit = runBlocking {
        val bytes = wechatCsv(rows)
        val prepared = importer.prepare(ProviderKey.WECHAT, StatementInput(name, bytes))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = importer.confirm(ready.preview.attemptId)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
        now += 1_000
    }
}
