package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.DeterminationOrigin
import com.relos.personalfinance.data.EventLinkEntity
import com.relos.personalfinance.data.EventTransferEntity
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.LinkOrigin
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.TransactionSummaryRow
import com.relos.personalfinance.data.reanalysis.HistoricalReanalysisRepository
import com.relos.personalfinance.data.reanalysis.ReanalysisModule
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.math.BigDecimal

/**
 * v0.14 验收（规格 §六「模式 B」）：**历史错误数据库**的修复。
 *
 * 与 [V14HistoricalReanalysisTest] 的「全新库重放」不同，这里先把旧版本可能留下的
 * 脏状态直接写进库（重复导入的事件、旧规则给出的本人互转决定、已有关联），
 * 再跑新版重算，验证：
 * 1. 已经建立退款关联的记录照样能被当作重复参照（规格 §5.4-2）；
 * 2. 旧规则的「本人互转」只能在用户勾选后改回「不是互转」，且可撤销（§5.4 / §5.5-3）；
 * 3. 修复只动被勾选的那几项，未勾选的人工决定保持原样。
 *
 * 所有账单均为**虚构合成数据**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V16LegacyLedgerRepairTest {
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
        sourceDirectory = File(context.cacheDir, "v16-source-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        repository = HistoricalReanalysisRepository(context, db, now = { now })
    }

    @After
    fun tearDown() {
        backups.forEach { it.delete() }
        db.close()
        sourceDirectory.deleteRecursively()
    }

    @Test
    fun duplicateReferenceStillWorksWhenTheRowIsAlreadyRefundLinked() = runBlocking {
        // 旧版本重复导入：同一天、同一商户、同一金额，但订单号不同（物理上是两次入账）。
        importRows(
            listOf(
                Row("2026-10-01 09:00:00", "示例小馆", "32.00", "wx-dup-1"),
                Row("2026-10-01 09:00:00", "示例小馆", "32.00", "wx-dup-2"),
                Row("2026-10-02 09:00:00", "示例小馆", "32.00", "wx-dup-refund", status = "退款成功", direction = "收入"),
            ),
        )
        val first = eventOf("wx-dup-1")
        val second = eventOf("wx-dup-2")
        val refund = eventOf("wx-dup-refund")

        // 旧库里的既有关联：第二条已经作为某笔退款的「原付款」。
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "v16-legacy-refund",
                kind = LinkKind.REFUND.name,
                primaryEventId = second.eventId,
                secondaryEventId = refund.eventId,
                createdAtEpochMs = now,
                isFullRefund = false,
                origin = LinkOrigin.MANUAL.name,
            ),
        )

        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val duplicate = plan.changes.single { it.changeKind == "DUPLICATE_SOURCE_CANDIDATE" }
        assertTrue("已关联的行也必须参与重复比对", second.eventId in duplicate.eventIds)
        assertEquals(ReanalysisTier.REVIEW_REQUIRED, duplicate.tier)
        assertTrue("重复来源永远只能建议，不能自动裁决", duplicate.requiresHumanApproval)
        assertTrue("可安全应用里不得出现重复来源", plan.safeAutomatic.none { it.changeId == duplicate.changeId })

        val applied = repository.apply(plan, setOf(duplicate.changeId))
        assertEquals(1, applied.applied)
        val decision = db.dao().allDuplicateSourceDecisions().single()
        assertTrue("重复来源决定必须指向这一对", setOf(decision.canonicalEventId, decision.duplicateEventId) == setOf(first.eventId, second.eventId))
        assertEquals("既有的退款关联不能被重算删掉", 1, db.dao().allEventLinks().size)

        // 撤销：重复来源决定被清掉，原有退款关联还在。
        val restored = repository.restore(applied.operationId)
        assertTrue("撤销应成功：${restored.message}", restored.restored >= 1)
        assertTrue(db.dao().allDuplicateSourceDecisions().isEmpty())
        assertEquals(1, db.dao().allEventLinks().size)
        assertNotNull("第一条仍然存在", eventOf("wx-dup-1"))
    }

    @Test
    fun legacySelfTransferDecisionIsOnlyRepairedWithApprovalAndCanBeUndone() = runBlocking {
        importRows(listOf(Row("2026-10-01 09:00:00", "示例小馆", "32.00", "wx-legacy-self")))
        val target = eventOf("wx-legacy-self")

        // 旧规则（v0.13 之前的「基金」关键词规则）留下的本人互转决定：origin 已无法考证。
        db.dao().upsertEventTransfers(
            listOf(
                EventTransferEntity(
                    eventId = target.eventId,
                    decision = SelfTransferDecision.SELF.name,
                    updatedAtEpochMs = now,
                    origin = DeterminationOrigin.LEGACY_UNKNOWN.name,
                ),
            ),
        )
        val before = personalExpense()
        assertEquals("旧决定生效时这笔不计支出", 0, before.compareTo(BigDecimal.ZERO))

        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val change = plan.changes.single { it.changeKind == "SELF_TRANSFER_TO_NOT_SELF" }
        assertEquals(target.eventId, change.eventIds.single())
        assertEquals(ReanalysisTier.REVIEW_REQUIRED, change.tier)
        assertTrue("旧决定必须由用户确认", change.requiresHumanApproval)
        assertTrue("旧决定属于受保护项", change.conflict)
        assertTrue(plan.safeAutomatic.isEmpty())

        // 未勾选：一行都不改。
        val nothing = repository.apply(plan, emptySet())
        assertEquals(0, nothing.applied)
        assertEquals(
            SelfTransferDecision.SELF.name,
            db.dao().eventTransfersOf(listOf(target.eventId)).single().decision,
        )

        // 勾选后：改回「不是互转」，并记下是自动规则（可被下一次重算复核）。
        val applied = repository.apply(plan, setOf(change.changeId))
        assertEquals(1, applied.applied)
        val repaired = db.dao().eventTransfersOf(listOf(target.eventId)).single()
        assertEquals(SelfTransferDecision.NOT_SELF.name, repaired.decision)
        assertEquals(DeterminationOrigin.AUTO.name, repaired.origin)
        assertEquals("修复后这笔应重新计入个人支出", 0, personalExpense().compareTo(BigDecimal("32.00")))

        // 撤销：回到旧决定与旧来源。
        val restored = repository.restore(applied.operationId)
        assertTrue("撤销应成功：${restored.message}", restored.restored >= 1)
        val back = db.dao().eventTransfersOf(listOf(target.eventId)).single()
        assertEquals(SelfTransferDecision.SELF.name, back.decision)
        assertEquals(DeterminationOrigin.LEGACY_UNKNOWN.name, back.origin)
        assertEquals(0, personalExpense().compareTo(BigDecimal.ZERO))
    }

    @Test
    fun legacyMeituanMonthlyPaymentMarkedAsSelfTransferIsRepairedToSpending() = runBlocking {
        // 规格 §六「模式 B 至少包含……美团错误本人互转状态」：
        // 旧版 `self-douyin-monthly-repay` 规则把「美团月付主动还款」当成本人互转，
        // 用户账上这笔消费被整笔排除。新版规则已收窄（月付还款属于消费），
        // 但旧库里那条 SELF 决定还在，必须能在勾选后修回「不是互转」。
        importRows(
            listOf(
                Row(
                    "2026-05-01 13:10:32",
                    "美团",
                    "2596.52",
                    "wx-legacy-meituan",
                    transactionType = "商户消费",
                    status = "支付成功",
                    product = "美团订单-【美团月付】主动还款2026年5月账单",
                ),
            ),
        )
        val target = eventOf("wx-legacy-meituan")
        db.dao().upsertEventTransfers(
            listOf(
                EventTransferEntity(
                    eventId = target.eventId,
                    decision = SelfTransferDecision.SELF.name,
                    updatedAtEpochMs = now,
                    origin = DeterminationOrigin.LEGACY_UNKNOWN.name,
                ),
            ),
        )
        assertEquals("旧决定生效时这笔不计支出", 0, personalExpense().compareTo(BigDecimal.ZERO))

        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val change = plan.changes.single { it.changeKind == "SELF_TRANSFER_TO_NOT_SELF" }
        assertEquals(target.eventId, change.eventIds.single())
        assertEquals(ReanalysisTier.REVIEW_REQUIRED, change.tier)
        assertTrue("旧的人工/历史决定必须由用户确认", change.requiresHumanApproval)
        assertTrue("不能默认勾选历史决定", plan.safeAutomatic.isEmpty())

        val applied = repository.apply(plan, setOf(change.changeId))
        assertEquals(1, applied.applied)
        val repaired = db.dao().eventTransfersOf(listOf(target.eventId)).single()
        assertEquals(SelfTransferDecision.NOT_SELF.name, repaired.decision)
        assertEquals(DeterminationOrigin.AUTO.name, repaired.origin)
        assertEquals(
            "修复后这笔美团月付必须重新计入个人支出",
            0,
            personalExpense().compareTo(BigDecimal("2596.52")),
        )

        val restored = repository.restore(applied.operationId)
        assertTrue("撤销应成功：${restored.message}", restored.restored >= 1)
        assertEquals(
            SelfTransferDecision.SELF.name,
            db.dao().eventTransfersOf(listOf(target.eventId)).single().decision,
        )
    }

    @Test
    fun crossSourceLinkedDuplicateIsStillDetectedInLegacyLedger() = runBlocking {
        // 黄金用例 X02：同一笔银行扣款被重复导入两次（¥996），其中一条已经作为
        // 「同一笔交易」的银行侧参与了跨来源关联。旧实现会因为「已有关联」直接跳过，
        // 导致这条真实重复永远发现不了（规格 §5.4-2）。
        importRows(
            listOf(
                Row("2026-10-05 12:00:00", "示例商旅", "996.00", "wx-x02-a"),
                Row("2026-10-05 12:00:00", "示例商旅", "996.00", "wx-x02-b"),
                Row("2026-10-06 09:00:00", "示例商旅", "996.00", "wx-x02-wallet"),
            ),
        )
        val first = eventOf("wx-x02-a")
        val second = eventOf("wx-x02-b")
        val wallet = eventOf("wx-x02-wallet")

        // 旧库状态：第二条已经和钱包侧建立了「同一笔交易」关联。
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "v16-legacy-same",
                kind = LinkKind.SAME_TRANSACTION.name,
                primaryEventId = second.eventId,
                secondaryEventId = wallet.eventId,
                createdAtEpochMs = now,
                isFullRefund = false,
                origin = LinkOrigin.MANUAL.name,
            ),
        )

        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val duplicate = plan.changes.single { it.changeKind == "DUPLICATE_SOURCE_CANDIDATE" }
        assertEquals(
            "已参与跨来源关联的那一条仍然必须进入重复比对",
            setOf(first.eventId, second.eventId),
            duplicate.eventIds.toSet(),
        )
        assertEquals(ReanalysisTier.REVIEW_REQUIRED, duplicate.tier)
        assertTrue(duplicate.requiresHumanApproval)

        val applied = repository.apply(plan, setOf(duplicate.changeId))
        assertEquals(1, applied.applied)
        assertEquals(1, db.dao().allDuplicateSourceDecisions().size)
        assertEquals("既有的跨来源关联不能被重算删掉", 1, db.dao().allEventLinks().size)
        assertEquals(
            LinkKind.SAME_TRANSACTION.name,
            db.dao().allEventLinks().single().kind,
        )
    }

    // ------------------------------------------------------------- 辅助

    private suspend fun personalExpense(): BigDecimal {
        val rows = db.dao().reconciledSummaryRowsFlow(null, null, null, "", null, null, null, null, false, false, 0, 0).first()
        val summary = TransactionSummaryCalculator.calculate(rows, excludeSelfTransfers = true)
        return summary.currencies.firstOrNull { it.currency == "CNY" }?.expenseDecimal?.let(::BigDecimal)
            ?: BigDecimal.ZERO
    }

    private fun importRows(rows: List<Row>, name: String = "v16-${System.nanoTime()}.csv"): Unit = runBlocking {
        val bytes = wechatCsv(rows)
        val prepared = importer.prepare(ProviderKey.WECHAT, StatementInput(name, bytes))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = importer.confirm(ready.preview.attemptId)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
        now += 1_000
    }

    private suspend fun events() = db.dao().recentEventsWithProvenance(200).first()

    private suspend fun eventOf(orderId: String) = events().single { it.nativeId == orderId }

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
}
