package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.data.reanalysis.HistoricalReanalysisRepository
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
 * v0.14.2 / 规格 S7.5：携程 ¥996 的真实回归。
 *
 * 真实场景是五条记录：支付宝付款 ¥996 + 支付宝退款 ¥996 + 招行扣款 ¥996 + 招行退款 ¥996，
 * 手机历史库里**还多出一条**招行 ¥996 扣款（旧解析器重复导入）。要点：
 * - 重复识别必须允许「已参与退款 / 跨来源关联」的记录当候选参照；
 * - 同日同额同商户只能算**疑似**，不能自动确认；
 * - 确认重复后，银行侧只贡献一次，付款与退款的净消费是 ¥0；
 * - 重算与撤销都不能破坏支付宝付款 ↔ 退款的正确关联，也不能反复生成新的重复裁决。
 *
 * 所有账单均为**虚构合成数据**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V19CtripRefundRegressionTest {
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
        sourceDirectory = File(context.cacheDir, "v19-source-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        repository = HistoricalReanalysisRepository(context, db, now = { now })
        reconciliation = ReconciliationRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
        sourceDirectory.deleteRecursively()
    }

    @Test
    fun extraBankChargeIsOnlyASuggestionAndNeverDoubleCounts() = runBlocking {
        // 1) 支付宝：付款 996 + 退款 996。
        importAlipay(
            listOf(
                AlipayRow(
                    time = "2026-01-07 23:16:20",
                    category = "酒店旅游",
                    merchant = "上海携程国际旅行社有限公司",
                    product = "沙特阿拉伯过境签证",
                    amount = "996.00",
                    direction = "支出",
                    status = "交易成功",
                    orderId = "s75-alipay-pay",
                ),
                AlipayRow(
                    time = "2026-01-21 17:54:27",
                    category = "退款",
                    merchant = "上海携程国际旅行社有限公司",
                    product = "退款-沙特阿拉伯过境签证",
                    amount = "996.00",
                    direction = "不计收支",
                    status = "退款成功",
                    orderId = "s75-alipay-pay_20260121ALRP001847461805",
                ),
            ),
        )
        // 2) 招行：同一笔消费的扣款与退款，外加一条旧解析器重复导入的扣款。
        importCmb(
            listOf(
                CmbRow("2026-01-07", "支付宝支付 招商银行储蓄卡9805", "上海携程国际旅行社有限公司", "996.00", "s75-cmb-pay"),
                CmbRow("2026-01-21", "支付宝退款 招商银行储蓄卡9805", "上海携程国际旅行社有限公司", "996.00", "s75-cmb-refund", income = true),
                CmbRow("2026-01-07", "支付宝支付 招商银行储蓄卡9805", "上海携程国际旅行社有限公司", "996.00", "s75-cmb-extra"),
            ),
        )

        val all = events()
        assertEquals("五条历史记录都必须能加载", 5, all.size)

        reconciliation.rebuildSameTransactionLinks()
        reconciliation.rebuildRefundLinks()

        val refundLinks = db.dao().allEventLinks().filter { it.kind == LinkKind.REFUND.name }
        assertTrue("退款必须能和付款对上：${refundLinks.size}", refundLinks.isNotEmpty())
        assertEquals(
            "支付宝那条已被退款抵掉，此时剩下两条银行扣款各 996（多导入的那条还没确认）",
            0,
            personalExpense().compareTo(BigDecimal("1992.00")),
        )

        // 3) 重复候选：多出来的那条招行扣款必须被列出来，但**不能自动确认**。
        val plan = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        val duplicate = plan.changes.filter { it.changeKind == "DUPLICATE_SOURCE_CANDIDATE" }
        assertTrue("多出来的银行扣款必须进入重复候选：${duplicate.size}", duplicate.isNotEmpty())
        val extra = eventOf("s75-cmb-extra")
        val candidate = duplicate.first { extra.eventId in it.eventIds }
        assertTrue("证据不足时必须保持待确认", candidate.requiresHumanApproval)
        assertTrue(
            "疑似重复不能进「可安全应用」：${candidate.reasonCodes}",
            candidate.reasonCodes.none { it == "DUPLICATE_EXACT" },
        )
        assertEquals("预览不得写任何重复裁决", 0, db.dao().allDuplicateSourceDecisions().size)

        // 4) 确认之后：那条重复的银行扣款退出配对，重算后银行侧只贡献一次，净消费归零。
        val applied = repository.apply(plan, setOf(candidate.changeId))
        assertEquals(1, applied.applied)
        assertEquals(1, db.dao().allDuplicateSourceDecisions().size)
        reconciliation.rebuildSameTransactionLinks()
        reconciliation.rebuildRefundLinks()
        assertEquals(
            "确认重复后银行侧只贡献一次，付款与退款相抵后必须是 0.00",
            0,
            personalExpense().compareTo(BigDecimal.ZERO),
        )
        val afterApplyLinks = db.dao().allEventLinks().filter { it.kind == LinkKind.REFUND.name }
        assertEquals("确认重复不能破坏付款 ↔ 退款关联", refundLinks.size, afterApplyLinks.size)

        // 5) 再次重算：已有裁决，不应再生成新的重复裁决，也不应重复提议。
        val again = repository.preview(ReanalysisRequest(modules = ReanalysisModule.ALL))
        assertTrue(
            "已有裁决的那一对不应再次提议：${again.changes.map { it.changeKind }}",
            again.changes.none { it.changeKind == "DUPLICATE_SOURCE_CANDIDATE" && extra.eventId in it.eventIds },
        )

        // 6) 撤销：裁决消失，多出来的银行扣款重新计入，付款 ↔ 退款关联保持完整。
        val restored = repository.restore(applied.operationId)
        assertTrue("撤销应成功：${restored.message}", restored.restored >= 1)
        assertEquals(0, db.dao().allDuplicateSourceDecisions().size)
        assertEquals(
            "撤销后付款 ↔ 退款关联仍然完整",
            refundLinks.size,
            db.dao().allEventLinks().count { it.kind == LinkKind.REFUND.name },
        )
        assertEquals(
            "撤销重复裁决后，那条多余的银行扣款重新计入（996.00）",
            0,
            personalExpense().compareTo(BigDecimal("996.00")),
        )
    }

    // ------------------------------------------------------------- 辅助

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

    private suspend fun events() = db.dao().recentEventsWithProvenance(200).first()

    private suspend fun eventOf(orderId: String) = events().single { it.nativeId == orderId }

    private fun importAlipay(rows: List<AlipayRow>): Unit = runBlocking {
        val header = "交易时间,交易分类,交易对方,商品说明,金额,收/支,交易状态,交易订单号,支付方式,备注"
        val bytes = buildString {
            appendLine(header)
            rows.forEach { row ->
                appendLine(
                    "${row.time},${row.category},${row.merchant},${row.product},${row.amount}," +
                        "${row.direction},${row.status},${row.orderId},招商银行储蓄卡(9805),",
                )
            }
        }.trimEnd().toByteArray()
        confirmImport(ProviderKey.ALIPAY, bytes, "v19-alipay-${System.nanoTime()}.csv")
    }

    private fun importCmb(rows: List<CmbRow>): Unit = runBlocking {
        val header = "交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号"
        val bytes = buildString {
            appendLine("招商银行虚构回归样例：仅用于携程退款回归")
            appendLine(header)
            rows.forEach { row ->
                val debit = if (row.income) "" else row.amount
                val credit = if (row.income) row.amount else ""
                appendLine("${row.date},${row.summary},${row.merchant},$debit,$credit,人民币,${row.serial}")
            }
        }.trimEnd().toByteArray()
        confirmImport(ProviderKey.CMB, bytes, "v19-cmb-${System.nanoTime()}.csv")
    }

    private suspend fun confirmImport(provider: ProviderKey, bytes: ByteArray, name: String) {
        val prepared = importer.prepare(provider, StatementInput(name, bytes))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = importer.confirm(ready.preview.attemptId)
        assertNotNull("确认导入必须有结果", confirmed)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
        now += 1_000
    }

    private data class AlipayRow(
        val time: String,
        val category: String,
        val merchant: String,
        val product: String,
        val amount: String,
        val direction: String,
        val status: String,
        val orderId: String,
    )

    private data class CmbRow(
        val date: String,
        val summary: String,
        val merchant: String,
        val amount: String,
        val serial: String,
        val income: Boolean = false,
    )
}
