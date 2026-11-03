package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.EventLinkEntity
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.LinkOrigin
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.TransactionSummaryCalculator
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
 * v0.14.1 验收（规格 §5.4-4 / §5.4-5 / §5.4-6）：退款与跨来源重新对账**真正接入**历史重算。
 *
 * 这几条测试要挡住三种「假成功」：
 * 1. 预览显示「扫描成功」但模块其实什么都没做 → 必须有真实笔数与候选条目；
 * 2. 预览说的笔数与应用后写入的笔数不一致 → 预览用真实重建逻辑跑一遍再回滚；
 * 3. 应用后无法撤销 → 关联差异必须写进逆操作日志，撤销后逐条还原。
 *
 * 所有账单均为**虚构合成数据**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V17ReanalysisLinkReconciliationTest {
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
        sourceDirectory = File(context.cacheDir, "v17-source-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        repository = HistoricalReanalysisRepository(context, db, now = { now })
    }

    @After
    fun tearDown() {
        db.close()
        sourceDirectory.deleteRecursively()
    }

    @Test
    fun refundModulePreviewsTheRealDeltaAndOnlyWritesAfterApproval() = runBlocking {
        importRows(
            listOf(
                Row("2026-10-01 09:00:00", "示例小馆", "32.00", "wx-v17-food"),
                Row("2026-10-02 09:00:00", "示例小馆", "12.00", "wx-v17-refund", status = "退款成功", direction = "收入"),
            ),
        )
        val payment = eventOf("wx-v17-food")
        val refund = eventOf("wx-v17-refund")
        assertEquals("导入时不得自动建关联", 0, db.dao().allEventLinks().size)

        val plan = repository.preview(
            ReanalysisRequest(modules = setOf(ReanalysisModule.REFUND_RECONCILIATION)),
        )
        val change = plan.changes.single { it.changeKind == "RECONCILE_REFUND_LINKS" }
        assertEquals("有真实差异时必须是「需要你确认」", ReanalysisTier.REVIEW_REQUIRED, change.tier)
        assertTrue("关联会改统计口径，必须逐项确认", change.requiresHumanApproval)
        assertTrue("可安全应用里不得出现关联重建", plan.safeAutomatic.none { it.changeId == change.changeId })
        assertTrue("候选要带上是哪几笔", change.reasonCodes.any { it.startsWith("REFUND_LINKS_ADDED=") })
        assertTrue("预览不得写库", db.dao().allEventLinks().isEmpty())
        assertEquals("预览要能算出现有口径的支出", 0, personalExpense().compareTo(BigDecimal("32.00")))

        // 不勾选：一条都不写。
        val nothing = repository.apply(plan, emptySet())
        assertEquals(0, nothing.applied)
        assertTrue(db.dao().allEventLinks().isEmpty())

        // 勾选后：真的建立退款关联，并且支出按净额计算。
        val applied = repository.apply(plan, setOf(change.changeId))
        assertEquals(1, applied.applied)
        val link = db.dao().allEventLinks().single()
        assertEquals(LinkKind.REFUND.name, link.kind)
        assertEquals(payment.eventId, link.primaryEventId)
        assertEquals(refund.eventId, link.secondaryEventId)
        assertEquals("自动重建写入的关联必须是 AUTO，才能被下一次重建替换", LinkOrigin.AUTO.name, link.origin)
        assertEquals("退款抵扣后净支出应为 20.00", 0, personalExpense().compareTo(BigDecimal("20.00")))

        // 撤销：关联被删掉，支出回到全额。
        val restored = repository.restore(applied.operationId)
        assertTrue("撤销应成功：${restored.message}", restored.restored >= 1)
        assertTrue("撤销后不得留下本次新增的关联", db.dao().allEventLinks().isEmpty())
        assertEquals(0, personalExpense().compareTo(BigDecimal("32.00")))
    }

    @Test
    fun crossSourceModuleReportsItsOwnDeltaAndIsUndoable() = runBlocking {
        // 同一笔付款在钱包与银行各有一条（金额/日期/账户一致），跨来源重建应当成对。
        importRows(
            listOf(
                Row(
                    "2026-10-03 12:00:00",
                    "示例超市",
                    "58.00",
                    "wx-v17-cross",
                    paymentMethod = "招商银行储蓄卡(9805)",
                ),
            ),
            provider = ProviderKey.WECHAT,
        )
        importRows(
            listOf(
                Row(
                    "2026-10-03 12:00:00",
                    "示例超市",
                    "58.00",
                    "cmb-v17-cross",
                    summary = "微信支付 招商银行储蓄卡9805",
                ),
            ),
            provider = ProviderKey.CMB,
            name = "v17-cmb-${System.nanoTime()}.csv",
            header = CMB_HEADER,
        )
        val plan = repository.preview(
            ReanalysisRequest(modules = setOf(ReanalysisModule.CROSS_SOURCE_RECONCILIATION)),
        )
        val change = plan.changes.single { it.changeKind == "RECONCILE_CROSS_SOURCE_LINKS" }
        assertEquals(ReanalysisTier.REVIEW_REQUIRED, change.tier)
        assertTrue(change.requiresHumanApproval)
        assertTrue(
            "跨来源候选必须报告自己的笔数：${change.reasonCodes}",
            change.reasonCodes.any { it.startsWith("CROSS_SOURCE_LINKS_ADDED=") },
        )
        assertTrue("预览不得写库", db.dao().allEventLinks().isEmpty())

        val applied = repository.apply(plan, setOf(change.changeId))
        assertEquals(1, applied.applied)
        val link = db.dao().allEventLinks().single()
        assertEquals(LinkKind.SAME_TRANSACTION.name, link.kind)

        val restored = repository.restore(applied.operationId)
        assertTrue("撤销应成功：${restored.message}", restored.restored >= 1)
        assertTrue(db.dao().allEventLinks().isEmpty())
    }

    @Test
    fun modulesWithoutAnyDeltaAreReportedAsNoChangeInsteadOfSilentSuccess() = runBlocking {
        importRows(listOf(Row("2026-10-04 09:00:00", "示例小馆", "18.00", "wx-v17-solo")))
        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val refund = plan.changes.single { it.changeKind == "RECONCILE_REFUND_LINKS" }
        val cross = plan.changes.single { it.changeKind == "RECONCILE_CROSS_SOURCE_LINKS" }
        assertEquals("没有差异时必须显式给出「无需修改」", ReanalysisTier.NO_CHANGE, refund.tier)
        assertEquals(ReanalysisTier.NO_CHANGE, cross.tier)
        assertTrue(refund.reasonCodes.contains("NO_LINK_DELTA"))
        assertTrue(plan.applicable.none { it.changeKind == "RECONCILE_REFUND_LINKS" })
        // 只剩「分类统计投影」仍然显式报告未接入，其它模块必须已经有真实结论。
        val notImplemented = plan.changes.filter { it.changeKind == "MODULE_NOT_IMPLEMENTED" }
        assertEquals(1, notImplemented.size)
        assertTrue(
            notImplemented.single().beforeJson.contains(ReanalysisModule.CATEGORY_STATISTICS.name),
        )
    }

    @Test
    fun selectedRefundReconciliationChangesThePreviewAmountOnlyWhenChecked() = runBlocking {
        importRows(
            listOf(
                Row("2026-10-01 09:00:00", "示例小馆", "32.00", "wx-v17-amount"),
                Row("2026-10-02 09:00:00", "示例小馆", "12.00", "wx-v17-amount-refund", status = "退款成功", direction = "收入"),
            ),
        )
        val plan = repository.preview(
            ReanalysisRequest(modules = setOf(ReanalysisModule.REFUND_RECONCILIATION)),
        )
        val change = plan.changes.single { it.changeKind == "RECONCILE_REFUND_LINKS" }
        assertEquals("默认不勾选 → 预览仍是全额", "32.00", plan.summaryAfterPreview.personalExpenseDecimal)

        val selected = repository.previewSummary(plan.planId, setOf(change.changeId))
        assertEquals("勾选后必须按应用后的退款抵扣重算", "20.00", selected.personalExpenseDecimal)

        val cleared = repository.previewSummary(plan.planId, emptySet())
        assertEquals("取消勾选要回到原口径", "32.00", cleared.personalExpenseDecimal)
    }

    @Test
    fun restoreRefusesWhenTheRebuiltLinkWasManuallyConfirmedAfterwards() = runBlocking {
        importRows(
            listOf(
                Row("2026-10-01 09:00:00", "示例小馆", "32.00", "wx-v17-manual"),
                Row("2026-10-02 09:00:00", "示例小馆", "12.00", "wx-v17-manual-refund", status = "退款成功", direction = "收入"),
            ),
        )
        val plan = repository.preview(
            ReanalysisRequest(modules = setOf(ReanalysisModule.REFUND_RECONCILIATION)),
        )
        val change = plan.changes.single { it.changeKind == "RECONCILE_REFUND_LINKS" }
        val applied = repository.apply(plan, setOf(change.changeId))
        assertEquals(1, applied.applied)

        // 用户随后手动重新确认了同一条关联 → 撤销不能把人工决定吃掉。
        val link = db.dao().allEventLinks().single()
        db.dao().deleteEventLinksByIds(listOf(link.linkId))
        db.dao().insertEventLink(
            EventLinkEntity(
                linkId = link.linkId,
                kind = link.kind,
                primaryEventId = link.primaryEventId,
                secondaryEventId = link.secondaryEventId,
                createdAtEpochMs = now + 1_000,
                isFullRefund = false,
                origin = LinkOrigin.MANUAL.name,
            ),
        )
        val error = runCatching { repository.restore(applied.operationId) }.exceptionOrNull()
        assertNotNull("人工确认过的关联必须拒绝盲目回滚", error)
        assertTrue(
            "应报告 RESTORE_CONFLICT：${error?.message}",
            error?.message.orEmpty().contains("人工确认") || error?.message.orEmpty().contains("停止回滚"),
        )
        assertEquals("拒绝回滚时不得删除关联", 1, db.dao().allEventLinks().size)
    }

    // ------------------------------------------------------------- 辅助

    private suspend fun personalExpense(): BigDecimal {
        val rows = db.dao().reconciledSummaryRowsFlow(null, null, null, "", null, null, null, null, false, false, 0, 0).first()
        val summary = TransactionSummaryCalculator.calculate(
            rows,
            excludeSelfTransfers = true,
            refunds = db.dao().refundLinkRows(),
        )
        return summary.currencies.firstOrNull { it.currency == "CNY" }?.expenseDecimal?.let(::BigDecimal)
            ?: BigDecimal.ZERO
    }

    private fun importRows(
        rows: List<Row>,
        provider: ProviderKey = ProviderKey.WECHAT,
        name: String = "v17-${System.nanoTime()}.csv",
        header: String? = null,
    ): Unit = runBlocking {
        val bytes = if (provider == ProviderKey.WECHAT) wechatCsv(rows) else cmbCsv(rows, header ?: CMB_HEADER)
        val prepared = importer.prepare(provider, StatementInput(name, bytes))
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
                        "${row.amount},${row.paymentMethod},${row.status},${row.orderId},",
                )
            }
        }.trimEnd().toByteArray()
    }

    /** 招行流水：借方金额（支出）/ 贷方金额（收入）分列，币种列固定人民币。 */
    private fun cmbCsv(rows: List<Row>, header: String): ByteArray = buildString {
        appendLine("招商银行虚构回归样例：仅用于跨来源重算测试")
        appendLine(header)
        rows.forEach { row ->
            val debit = if (row.direction == "支出") row.amount else ""
            val credit = if (row.direction == "支出") "" else row.amount
            appendLine("${row.time.substring(0, 10)},${row.summary},${row.merchant},$debit,$credit,人民币,${row.orderId}")
        }
    }.trimEnd().toByteArray()

    private data class Row(
        val time: String,
        val merchant: String,
        val amount: String,
        val orderId: String,
        val transactionType: String = "商户消费",
        val direction: String = "支出",
        val status: String = "支付成功",
        val product: String = "",
        /** 钱包侧的支付方式：跨来源配对要求账户归属一致。 */
        val paymentMethod: String = "零钱",
        /** 招行侧「摘要」列：跨来源识别要靠「支付宝支付 / 微信支付」这类字样。 */
        val summary: String = "支付宝支付 招商银行储蓄卡9805",
    )

    private companion object {
        const val CMB_HEADER = "交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号"
    }
}
