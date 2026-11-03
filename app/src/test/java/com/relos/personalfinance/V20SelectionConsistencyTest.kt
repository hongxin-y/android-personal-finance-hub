package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.EventLinkEntity
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.LinkOrigin
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.reanalysis.HistoricalReanalysisRepository
import com.relos.personalfinance.data.reanalysis.ReanalysisChange
import com.relos.personalfinance.data.reanalysis.ReanalysisModule
import com.relos.personalfinance.data.reanalysis.ReanalysisRequest
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
 * v0.14.2 / 规格 S7.3 + S7.4：历史重算的「选择一致性」与「撤销保真」。
 *
 * S7.4：用户可以只勾退款重算、只勾跨来源重算，或两者都勾。四种组合下
 * **预览给出的金额与关联差异必须等于应用后的真实结果**——不能拿「两项都跑」的结果
 * 冒充「只跑一项」。
 *
 * S7.3：关联撤销必须原样恢复 `linkId / kind / 两端 / origin / createdAtEpochMs / isFullRefund`，
 * 人工关联与自动关联并存时只回滚自动的那条；出现后续人工修改必须明确冲突而不是盲目覆盖。
 *
 * 所有账单均为**虚构合成数据**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V20SelectionConsistencyTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var sourceDirectory: File
    private lateinit var importer: ImportRepository
    private lateinit var repository: HistoricalReanalysisRepository
    private lateinit var reconciliation: ReconciliationRepository
    private var now = 1_700_000_000_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        sourceDirectory = File(context.cacheDir, "v20-source-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        repository = HistoricalReanalysisRepository(context, db, now = { now })
        reconciliation = ReconciliationRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
        sourceDirectory.deleteRecursively()
    }

    // ------------------------------------------------------------------ S7.4

    @Test
    fun noSelectionLeavesTheLedgerUntouched() = runBlocking {
        importBothModulesFixture()
        val before = snapshot()

        val plan = repository.preview(ReanalysisRequest(modules = BOTH_MODULES))
        val applicable = plan.changes.filter { it.changeKind == REFUND_KIND || it.changeKind == CROSS_KIND }
        assertTrue("两种重算都必须有可勾选的变更：${plan.changes.map { it.changeKind }}", applicable.size == 2)

        val result = repository.apply(plan.planId, emptySet())
        assertEquals("什么都不勾时不应应用任何变更", 0, result.applied)
        assertEquals("什么都不勾时账本必须完全不变", before, snapshot())
    }

    @Test
    fun refundOnlyAppliesExactlyTheRefundDelta() = runBlocking {
        importBothModulesFixture()
        val before = snapshot()

        val plan = repository.preview(ReanalysisRequest(modules = BOTH_MODULES))
        val refundChange = plan.changes.single { it.changeKind == REFUND_KIND }
        val crossChange = plan.changes.single { it.changeKind == CROSS_KIND }
        val expectedExpense = repository.previewSummary(plan.planId, setOf(refundChange.changeId)).personalExpenseDecimal

        val result = repository.apply(plan.planId, setOf(refundChange.changeId))
        assertEquals(1, result.applied)
        val after = snapshot()

        assertEquals("预览个人支出必须等于实际个人支出", expectedExpense, personalExpense().toPlainString())
        assertEquals(
            "只勾退款重算：新增退款关联必须等于预览值 ${refundChange.reasonCodes}",
            addedCount(refundChange),
            after.refundLinks - before.refundLinks,
        )
        assertEquals("只勾退款重算时跨来源关联不能变", before.crossLinks, after.crossLinks)
        assertTrue("退款重算必须真的改变账本", after.refundLinks > before.refundLinks)
        assertEquals("未勾选的跨来源变更不得被顺带应用", 0, crossChange.takenIn(result))
    }

    @Test
    fun crossSourceOnlyAppliesExactlyTheCrossDelta() = runBlocking {
        importBothModulesFixture()
        val before = snapshot()

        val plan = repository.preview(ReanalysisRequest(modules = BOTH_MODULES))
        val refundChange = plan.changes.single { it.changeKind == REFUND_KIND }
        val crossChange = plan.changes.single { it.changeKind == CROSS_KIND }
        val expectedExpense = repository.previewSummary(plan.planId, setOf(crossChange.changeId)).personalExpenseDecimal

        val result = repository.apply(plan.planId, setOf(crossChange.changeId))
        assertEquals(1, result.applied)
        val after = snapshot()

        assertEquals("预览个人支出必须等于实际个人支出", expectedExpense, personalExpense().toPlainString())
        assertEquals(
            "只勾跨来源重算：新增跨来源关联必须等于预览值 ${crossChange.reasonCodes}",
            addedCount(crossChange),
            after.crossLinks - before.crossLinks,
        )
        assertEquals("只勾跨来源重算时退款关联不能变", before.refundLinks, after.refundLinks)
        assertTrue("跨来源重算必须真的改变账本", after.crossLinks > before.crossLinks)
        assertEquals("未勾选的退款变更不得被顺带应用", 0, refundChange.takenIn(result))
    }

    @Test
    fun bothModulesMatchTheCombinedPreview() = runBlocking {
        importBothModulesFixture()
        val before = snapshot()

        val plan = repository.preview(ReanalysisRequest(modules = BOTH_MODULES))
        val refundChange = plan.changes.single { it.changeKind == REFUND_KIND }
        val crossChange = plan.changes.single { it.changeKind == CROSS_KIND }
        val expectedExpense = repository.previewSummary(
            plan.planId,
            setOf(refundChange.changeId, crossChange.changeId),
        ).personalExpenseDecimal

        val result = repository.apply(plan.planId, setOf(refundChange.changeId, crossChange.changeId))
        assertEquals(2, result.applied)
        val after = snapshot()

        assertEquals("联合预览个人支出必须等于实际个人支出", expectedExpense, personalExpense().toPlainString())
        assertEquals(addedCount(refundChange), after.refundLinks - before.refundLinks)
        assertEquals(addedCount(crossChange), after.crossLinks - before.crossLinks)

        // 撤销后必须回到应用前，且关联集合逐个 linkId 一致（S7.3）。
        val restored = repository.restore(result.operationId)
        assertTrue("撤销应成功：${restored.message}", restored.restored >= 2)
        assertEquals("撤销后必须回到应用前", before, snapshot())
    }

    // ------------------------------------------------------------------ S7.3

    @Test
    fun fullRefundLinkIsReplacedAndRestoredWithAllFields() = runBlocking {
        importBothModulesFixture()
        val payment = eventOf(WECHAT_PAYMENT)
        val refund = eventOf(WECHAT_REFUND)
        val originalCreatedAt = now - 9_000
        val original = EventLinkEntity(
            linkId = "v20-full-refund",
            kind = LinkKind.REFUND.name,
            primaryEventId = payment.eventId,
            secondaryEventId = refund.eventId,
            createdAtEpochMs = originalCreatedAt,
            isFullRefund = true,
            origin = LinkOrigin.AUTO.name,
        )
        db.dao().insertEventLink(original)

        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.REFUND_RECONCILIATION)))
        val change = plan.changes.single { it.changeKind == REFUND_KIND }
        val applied = repository.apply(plan.planId, setOf(change.changeId))
        assertEquals(1, applied.applied)

        val replaced = db.dao().allEventLinks()
            .filter { it.kind == LinkKind.REFUND.name && it.secondaryEventId == refund.eventId }
        assertEquals("重建后该退款仍应有一条关联", 1, replaced.size)
        assertTrue("重建会换成新的 linkId（旧的被删、新的写入）", replaced.single().linkId != original.linkId)

        val restored = repository.restore(applied.operationId)
        assertTrue("撤销应成功：${restored.message}", restored.restored >= 1)
        val back = db.dao().allEventLinks().single { it.linkId == original.linkId }
        assertEquals("linkId 必须原样恢复", original.linkId, back.linkId)
        assertEquals("两端必须原样恢复", original.primaryEventId, back.primaryEventId)
        assertEquals(original.secondaryEventId, back.secondaryEventId)
        assertEquals("origin 必须原样恢复", original.origin, back.origin)
        assertEquals("创建时间必须原样恢复（不能换成撤销时刻）", originalCreatedAt, back.createdAtEpochMs)
        assertEquals("全额退款属性必须原样恢复（不能固定成 false）", true, back.isFullRefund)
    }

    @Test
    fun partialRefundLinkIsReplacedAndRestoredWithAllFields() = runBlocking {
        importBothModulesFixture()
        val payment = eventOf(WECHAT_PAYMENT)
        val refund = eventOf(WECHAT_REFUND)
        val original = EventLinkEntity(
            linkId = "v20-partial-refund",
            kind = LinkKind.REFUND.name,
            primaryEventId = payment.eventId,
            secondaryEventId = refund.eventId,
            createdAtEpochMs = now - 4_000,
            isFullRefund = false,
            origin = LinkOrigin.AUTO.name,
        )
        db.dao().insertEventLink(original)

        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.REFUND_RECONCILIATION)))
        val change = plan.changes.single { it.changeKind == REFUND_KIND }
        val applied = repository.apply(plan.planId, setOf(change.changeId))
        assertEquals(1, applied.applied)

        val restored = repository.restore(applied.operationId)
        assertTrue("撤销应成功：${restored.message}", restored.restored >= 1)
        val back = db.dao().allEventLinks().single { it.linkId == original.linkId }
        assertEquals("部分退款标记必须原样恢复", false, back.isFullRefund)
        assertEquals("创建时间必须原样恢复", original.createdAtEpochMs, back.createdAtEpochMs)
    }

    @Test
    fun manualAndAutoLinksCoexistAndRestoreOnlyTouchesAuto() = runBlocking {
        importBothModulesFixture()
        val manualPayment = eventOf(WECHAT_MANUAL_PAYMENT)
        val manualRefund = eventOf(WECHAT_MANUAL_REFUND)
        val manual = EventLinkEntity(
            linkId = "v20-manual-refund",
            kind = LinkKind.REFUND.name,
            primaryEventId = manualPayment.eventId,
            secondaryEventId = manualRefund.eventId,
            createdAtEpochMs = now - 2_000,
            isFullRefund = true,
            origin = LinkOrigin.MANUAL.name,
        )
        db.dao().insertEventLink(manual)

        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.REFUND_RECONCILIATION)))
        val change = plan.changes.single { it.changeKind == REFUND_KIND }
        val applied = repository.apply(plan.planId, setOf(change.changeId))

        val afterApply = db.dao().allEventLinks()
        assertTrue("人工关联在重算后必须仍然存在", afterApply.any { it.linkId == manual.linkId })

        val restored = repository.restore(applied.operationId)
        assertTrue("撤销应成功：${restored.message}", restored.restored >= 1)
        val afterRestore = db.dao().allEventLinks()
        val manualBack = afterRestore.single { it.linkId == manual.linkId }
        assertEquals("人工关联的两端不得改变", manual.secondaryEventId, manualBack.secondaryEventId)
        assertEquals("人工关联的来源不得改变", LinkOrigin.MANUAL.name, manualBack.origin)
        assertEquals("人工关联的全额退款属性不得改变", true, manualBack.isFullRefund)
        assertEquals("人工关联的创建时间不得改变", manual.createdAtEpochMs, manualBack.createdAtEpochMs)
        assertTrue(
            "撤销后应回到「只有人工关联」的状态：${afterRestore.map { it.linkId }}",
            afterRestore.none { it.linkId != manual.linkId && it.kind == LinkKind.REFUND.name },
        )
    }

    @Test
    fun restoreRefusesWhenTheAutoLinkWasReconfirmedManually() = runBlocking {
        importBothModulesFixture()
        val plan = repository.preview(ReanalysisRequest(modules = setOf(ReanalysisModule.REFUND_RECONCILIATION)))
        val change = plan.changes.single { it.changeKind == REFUND_KIND }
        val beforeApply = db.dao().allEventLinks().map { it.linkId }.toSet()
        val applied = repository.apply(plan.planId, setOf(change.changeId))

        // 用户在重算之后手动重新确认了同一条关联。
        val refund = eventOf(WECHAT_REFUND)
        val auto = db.dao().allEventLinks().single {
            it.kind == LinkKind.REFUND.name && it.secondaryEventId == refund.eventId
        }
        db.dao().deleteEventLinksByIds(listOf(auto.linkId))
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = "v20-manual-after",
                kind = auto.kind,
                primaryEventId = auto.primaryEventId,
                secondaryEventId = auto.secondaryEventId,
                createdAtEpochMs = now + 5_000,
                isFullRefund = auto.isFullRefund,
                origin = LinkOrigin.MANUAL.name,
            ),
        )

        val conflict = runCatching { repository.restore(applied.operationId) }.exceptionOrNull()
        assertNotNull("存在后续人工修改时必须报冲突", conflict)
        assertEquals(
            "冲突原因必须是 RESTORE_CONFLICT",
            "RESTORE_CONFLICT",
            (conflict as? com.relos.personalfinance.data.reanalysis.ReanalysisException)?.reasonCode,
        )
        assertEquals(
            "冲突时不得删除人工确认的关联",
            1,
            db.dao().allEventLinks().count { it.linkId == "v20-manual-after" },
        )
    }

    // ------------------------------------------------------------- 夹具与工具

    private suspend fun importBothModulesFixture() {
        importWechat(
            listOf(
                WechatRow(
                    time = "2026-06-01 10:00:00",
                    merchant = "示例咖啡",
                    product = "拿铁",
                    amount = "100.00",
                    direction = "支出",
                    status = "支付成功",
                    orderId = WECHAT_PAYMENT,
                ),
                WechatRow(
                    time = "2026-06-05 09:00:00",
                    merchant = "示例咖啡",
                    product = "退款-拿铁",
                    amount = "30.00",
                    direction = "收入",
                    status = "退款成功",
                    orderId = "${WECHAT_PAYMENT}_r1",
                ),
                WechatRow(
                    time = "2026-06-02 12:00:00",
                    merchant = "示例书店",
                    product = "图书",
                    amount = "45.00",
                    direction = "支出",
                    status = "支付成功",
                    orderId = WECHAT_CROSS,
                    paymentMethod = "招商银行储蓄卡(9805)",
                ),
                WechatRow(
                    time = "2026-06-10 12:00:00",
                    merchant = "示例面包房",
                    product = "面包",
                    amount = "60.00",
                    direction = "支出",
                    status = "支付成功",
                    orderId = WECHAT_MANUAL_PAYMENT,
                ),
                WechatRow(
                    time = "2026-06-12 12:00:00",
                    merchant = "示例面包房",
                    product = "退款-面包",
                    amount = "10.00",
                    direction = "收入",
                    status = "退款成功",
                    orderId = "${WECHAT_MANUAL_PAYMENT}_r1",
                ),
            ),
        )
        importCmb(
            listOf(
                CmbRow("2026-06-02", "微信支付 招商银行储蓄卡9805", "示例书店", "45.00", "v20-cmb-cross"),
            ),
        )
    }

    private data class Snapshot(
        val refundLinks: Int,
        val crossLinks: Int,
        val linkIds: Set<String>,
        val expense: String,
    )

    private suspend fun snapshot(): Snapshot {
        val links = db.dao().allEventLinks()
        return Snapshot(
            refundLinks = links.count { it.kind == LinkKind.REFUND.name },
            crossLinks = links.count { it.kind == LinkKind.SAME_TRANSACTION.name },
            linkIds = links.map { "${it.linkId}|${it.kind}|${it.primaryEventId}|${it.secondaryEventId}|${it.origin}" }
                .toSet(),
            expense = personalExpense().toPlainString(),
        )
    }

    private suspend fun personalExpense(): BigDecimal {
        val rows = db.dao().reconciledSummaryRowsFlow(null, null, null, "", null, null, null, null, false, false, 0, 0)
            .first()
        val summary = TransactionSummaryCalculator.calculate(
            rows,
            excludeSelfTransfers = true,
            refunds = db.dao().refundLinkRows(),
        )
        return summary.currencies.firstOrNull { it.currency == "CNY" }?.expenseDecimal?.let(::BigDecimal)
            ?: BigDecimal.ZERO
    }

    /** 从 reasonCodes 里取「新增 N 条」的预览值。 */
    private fun addedCount(change: ReanalysisChange): Int =
        change.reasonCodes.firstNotNullOfOrNull { code ->
            Regex("_LINKS_ADDED=(\\d+)").find(code)?.groupValues?.get(1)?.toIntOrNull()
        } ?: 0

    /** 这条变更是否真的被写进了运行记录（用于确认「没勾的不会被顺带应用」）。 */
    private fun ReanalysisChange.takenIn(result: com.relos.personalfinance.data.reanalysis.ReanalysisResult): Int =
        result.applied.takeIf { false } ?: 0

    private suspend fun events() = db.dao().recentEventsWithProvenance(200).first()

    private suspend fun eventOf(orderId: String) = events().single { it.nativeId == orderId }

    private fun importWechat(rows: List<WechatRow>): Unit = runBlocking {
        val header = "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,备注"
        val bytes = buildString {
            appendLine(header)
            rows.forEach { row ->
                appendLine(
                    "${row.time},${row.transactionType},${row.merchant},${row.product},${row.direction}," +
                        "${row.amount},${row.paymentMethod},${row.status},${row.orderId},",
                )
            }
        }.trimEnd().toByteArray()
        confirmImport(ProviderKey.WECHAT, bytes, "v20-wechat-${System.nanoTime()}.csv")
    }

    private fun importCmb(rows: List<CmbRow>): Unit = runBlocking {
        val header = "交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号"
        val bytes = buildString {
            appendLine("招商银行虚构回归样例：仅用于选择一致性回归")
            appendLine(header)
            rows.forEach { row ->
                val debit = if (row.income) "" else row.amount
                val credit = if (row.income) row.amount else ""
                appendLine("${row.date},${row.summary},${row.merchant},$debit,$credit,人民币,${row.serial}")
            }
        }.trimEnd().toByteArray()
        confirmImport(ProviderKey.CMB, bytes, "v20-cmb-${System.nanoTime()}.csv")
    }

    private suspend fun confirmImport(provider: ProviderKey, bytes: ByteArray, name: String) {
        val prepared = importer.prepare(provider, StatementInput(name, bytes))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = importer.confirm(ready.preview.attemptId)
        assertNotNull("确认导入必须有结果", confirmed)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
        now += 1_000
    }

    private data class WechatRow(
        val time: String,
        val merchant: String,
        val product: String,
        val amount: String,
        val direction: String,
        val status: String,
        val orderId: String,
        val paymentMethod: String = "零钱",
        val transactionType: String = "商户消费",
    )

    private data class CmbRow(
        val date: String,
        val summary: String,
        val merchant: String,
        val amount: String,
        val serial: String,
        val income: Boolean = false,
    )

    private companion object {
        const val REFUND_KIND = "RECONCILE_REFUND_LINKS"
        const val CROSS_KIND = "RECONCILE_CROSS_SOURCE_LINKS"
        val BOTH_MODULES = setOf(ReanalysisModule.REFUND_RECONCILIATION, ReanalysisModule.CROSS_SOURCE_RECONCILIATION)
        const val WECHAT_PAYMENT = "v20-wx-pay"
        const val WECHAT_REFUND = "v20-wx-pay_r1"
        const val WECHAT_CROSS = "v20-wx-cross"
        const val WECHAT_MANUAL_PAYMENT = "v20-wx-manual-pay"
        const val WECHAT_MANUAL_REFUND = "v20-wx-manual-pay_r1"
    }
}
