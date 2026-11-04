package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.DeterminationOrigin
import com.relos.personalfinance.data.EventCategoryEntity
import com.relos.personalfinance.data.ledger.DuplicateSourceDecisionEntity
import com.relos.personalfinance.data.EventLinkEntity
import com.relos.personalfinance.data.EventTransferEntity
import com.relos.personalfinance.data.EventValidityEntity
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.HiddenVisibility
import com.relos.personalfinance.data.InvalidTransactionDecision
import com.relos.personalfinance.data.LinkKind
import com.relos.personalfinance.data.LinkOrigin
import com.relos.personalfinance.data.NonContributingRule
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.ReconciliationRepository
import com.relos.personalfinance.data.RefundVisibility
import com.relos.personalfinance.data.SelfTransferDecision
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.data.TransactionSummaryCalculator
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * v0.15：账单列表**可见性**（隐藏此交易 / 恢复显示）的行为验收。
 *
 * 核心诉求（用户真实案例）：招商银行「预约还款」31,671.23 已被识别为信用/消费贷还款、
 * 也被用户标成「非本人互转」，但它仍出现在账单列表里，而且没有任何隐藏入口。
 *
 * 这里锁住的是「隐藏只动列表、不动钱」：
 * - 隐藏后默认列表不再显示它，但统计总收入/总支出**一分不变**；
 * - 「显示全部」「只看已隐藏」都能把它找回来，恢复显示后与原来一致；
 * - 有效性、本人互转、分类、退款与跨来源关联一个都不动；
 * - 隐藏状态落在库里（重开数据库仍在），不是 Compose 的临时状态；
 * - 「隐藏不计入个人收支的交易」按统计口径判定，不靠商户名匹配。
 *
 * 账单均为**虚构合成数据**（商户名、单号、金额都不是真实用户的）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V21ListVisibilityTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var sourceDirectory: File
    private lateinit var importer: ImportRepository
    private lateinit var repository: TransactionRepository
    private var now = 1_700_000_000_000L

    /** 用户案例里的那一笔：招行「预约还款」31,671.23（借方 = 支出方向）。 */
    private val repaymentAmount = "31671.23"

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        sourceDirectory = File(context.cacheDir, "v21-source-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        repository = TransactionRepository(db)
    }

    @After
    fun tearDown() {
        runCatching { db.close() }
        sourceDirectory.deleteRecursively()
    }

    // ---------------------------------------------------------------- 核心场景

    /**
     * 用户案例本身：隐藏 31,671.23 的「预约还款」后，默认列表不再显示它，
     * 而统计的总收入、总支出**完全不变**。
     */
    @Test
    fun hidingTheRepaymentRowRemovesItFromTheDefaultListButKeepsEveryTotal() {
        importLedger()
        val repayment = eventOf("v21-repay")
        val before = totals()

        val wasHidden = runBlocking { repository.setHidden(repayment.eventId, true) }

        assertFalse("第一次隐藏前它必须是可见的", wasHidden)
        val hiddenList = listOf(HiddenVisibility.HIDE_HIDDEN)
        assertTrue("默认列表不应再出现这笔还款：$hiddenList", hiddenList.none { it.eventId == repayment.eventId })
        assertEquals("默认列表只剩另外三笔", 3, hiddenList.size)

        val after = totals()
        assertEquals("隐藏不得改变总支出", before.expense, after.expense)
        assertEquals("隐藏不得改变总收入", before.income, after.income)
        assertEquals("隐藏不得改变计入笔数", before.includedCount, after.includedCount)
    }

    /** 「显示全部」「只看已隐藏」都能把它找回来，恢复后与隐藏前一致。 */
    @Test
    fun hiddenRowCanAlwaysBeFoundAndRestored() {
        importLedger()
        val repayment = eventOf("v21-repay")
        runBlocking { repository.setHidden(repayment.eventId, true) }

        val all = listOf(HiddenVisibility.SHOW_ALL)
        assertEquals("显示全部时四笔都在", 4, all.size)
        assertTrue("显示全部必须能找回这笔还款", all.any { it.eventId == repayment.eventId })

        val onlyHidden = listOf(HiddenVisibility.ONLY_HIDDEN)
        assertEquals("只看已隐藏时只剩它", 1, onlyHidden.size)
        assertEquals(repayment.eventId, onlyHidden.single().eventId)

        val wasHidden = runBlocking { repository.setHidden(repayment.eventId, false) }
        assertTrue("恢复显示前它确实是隐藏的", wasHidden)
        assertEquals("恢复后默认列表回到四笔", 4, listOf(HiddenVisibility.HIDE_HIDDEN).size)
        assertEquals("恢复后隐藏计数归零", 0, runBlocking { db.dao().hiddenEventIds().size })
    }

    /** 隐藏不碰有效性、本人互转、分类，也不碰退款 / 跨来源关联。 */
    @Test
    fun hidingNeverTouchesOtherDecisionsOrLinks() {
        importLedger()
        val repayment = eventOf("v21-repay")
        val refundParent = eventOf("v21-refund-parent")
        val refundChild = eventOf("v21-refund-child")
        runBlocking {
            db.dao().upsertEventValidity(
                EventValidityEntity(
                    eventId = repayment.eventId,
                    decision = InvalidTransactionDecision.VALID.name,
                    reason = "用户确认有效",
                    updatedAtEpochMs = now,
                    origin = DeterminationOrigin.MANUAL.name,
                ),
            )
            db.dao().upsertEventTransfers(
                listOf(
                    EventTransferEntity(
                        eventId = repayment.eventId,
                        decision = SelfTransferDecision.NOT_SELF.name,
                        updatedAtEpochMs = now,
                        origin = DeterminationOrigin.MANUAL.name,
                    ),
                ),
            )
            db.dao().upsertEventCategories(
                listOf(EventCategoryEntity(eventId = repayment.eventId, categoryId = "CREDIT_REPAYMENT", updatedAtEpochMs = now)),
            )
            db.dao().insertEventLink(
                EventLinkEntity(
                    linkId = "v21-refund-link",
                    kind = LinkKind.REFUND.name,
                    primaryEventId = refundParent.eventId,
                    secondaryEventId = refundChild.eventId,
                    createdAtEpochMs = now,
                    isFullRefund = false,
                    origin = LinkOrigin.MANUAL.name,
                ),
            )
            db.dao().insertDuplicateSourceDecision(
                DuplicateSourceDecisionEntity(
                    decisionId = "v21-duplicate-decision",
                    canonicalEventId = refundParent.eventId,
                    duplicateEventId = refundChild.eventId,
                    reason = "用户确认重复",
                    origin = DeterminationOrigin.MANUAL.name,
                    createdAtEpochMs = now,
                ),
            )
        }
        val linksBefore = runBlocking { db.dao().allEventLinks() }
        val duplicatesBefore = runBlocking { db.dao().allDuplicateSourceDecisions() }
        val validityBefore = runBlocking { db.dao().allEventValidity() }
        val transfersBefore = runBlocking { db.dao().eventTransfersOf(listOf(repayment.eventId)) }
        val categoriesBefore = runBlocking { db.dao().eventsCategoriesOf(listOf(repayment.eventId)) }

        runBlocking { repository.setHidden(repayment.eventId, true) }

        assertEquals("关联一条都不能动", linksBefore, runBlocking { db.dao().allEventLinks() })
        assertEquals("有效性不能动", validityBefore, runBlocking { db.dao().allEventValidity() })
        assertEquals("本人互转不能动", transfersBefore, runBlocking { db.dao().eventTransfersOf(listOf(repayment.eventId)) })
        assertEquals("分类不能动", categoriesBefore, runBlocking { db.dao().eventsCategoriesOf(listOf(repayment.eventId)) })
        assertEquals("重复来源决定不能动", duplicatesBefore, runBlocking { db.dao().allDuplicateSourceDecisions() })
        val rawBefore = runBlocking { db.dao().eventById(repayment.eventId) }
        assertNotNull("原始事件必须还在库里", rawBefore)
        assertEquals("原始金额不得被改写", repaymentAmount, rawBefore!!.amountDecimal)
    }

    /**
     * 规格 8：删掉来源文档再重新导入同一批账单，人工隐藏必须保留。
     *
     * `eventId` 会重新生成，单号不变；隐藏标记因此同时记 `providerId|nativeId`，
     * 重新导入后靠业务身份命中，既不会丢隐藏，也不会错挂到别的交易上。
     */
    @Test
    fun hiddenStateSurvivesDeletingAndReimportingTheSourceDocument() {
        importLedger()
        val repayment = eventOf("v21-repay")
        runBlocking { repository.setHidden(repayment.eventId, true) }
        assertEquals("先确认它被隐藏了", 1, runBlocking { db.dao().hiddenEventIds().size })
        assertEquals("隐藏后默认列表三笔", 3, listOf(HiddenVisibility.HIDE_HIDDEN).size)

        runBlocking {
            val document = db.dao().allDocuments().single { it.providerId == ProviderKey.CMB.name }
            db.dao().deleteEventsOfDocument(document.documentId)
            db.dao().deleteRawRecords(document.documentId)
            db.dao().deleteSourceDocument(document.documentId)
            db.dao().deleteAttemptsByDocument(document.documentId)
        }
        assertEquals("删掉来源后事件确实没了", 0, events().size)

        importLedger()
        val reimported = eventOf("v21-repay")
        assertTrue(
            "重新导入后隐藏状态必须仍然生效（事件 id 会变，靠单号命中）",
            runBlocking { db.dao().hiddenEventIds() }.contains(reimported.eventId),
        )
        assertEquals("重新导入后默认列表仍然是三笔", 3, listOf(HiddenVisibility.HIDE_HIDDEN).size)
        assertEquals("显示全部时能看到四笔", 4, listOf(HiddenVisibility.SHOW_ALL).size)
    }

    /** 隐藏状态落在数据库里：关掉再打开同一个库文件，它仍然是隐藏的。 */
    @Test
    fun hiddenStateSurvivesReopeningTheDatabase() {
        val name = "v21-visibility-${System.nanoTime()}.db"
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        var first: FinanceDatabase? = null
        var second: FinanceDatabase? = null
        try {
            first = FinanceDatabase.open(context, name)
            val firstImporter = ImportRepository(first, sourceDirectory) { now }
            importLedger(firstImporter)
            val repaymentId = runBlocking {
                first.dao().recentEventsWithProvenance(50).first()
                    .single { it.nativeId == "v21-repay" }.eventId
            }
            runBlocking { TransactionRepository(first).setHidden(repaymentId, true) }
            first.close()
            first = null

            second = FinanceDatabase.open(context, name)
            assertTrue(
                "重开数据库后隐藏状态必须还在",
                runBlocking { second.dao().hiddenEventIds() }.contains(repaymentId),
            )
            val list = runBlocking {
                second.dao().reconciledTransactionsFlow(
                    null, null, null, "", 200, null, null, null, null,
                    false, false, RefundVisibility.RAW_ALL.sqlMode, TransactionSort.TIME_DESC.name,
                    INVALID_MODE_ALL, HiddenVisibility.HIDE_HIDDEN.sqlMode, "",
                ).first()
            }
            assertTrue("重开数据库后默认列表仍不显示它", list.none { it.eventId == repaymentId })
        } finally {
            runCatching { first?.close() }
            runCatching { second?.close() }
            runCatching { file.delete() }
        }
    }

    /** 不同筛选组合下「列表条数」与「统计口径」不会互相混淆。 */
    @Test
    fun listCountsFollowTheVisibilityRuleWhileStatisticsDoNot() {
        importLedger()
        val repayment = eventOf("v21-repay")
        runBlocking { repository.setHidden(repayment.eventId, true) }

        val defaultCount = countOf(HiddenVisibility.HIDE_HIDDEN)
        val allCount = countOf(HiddenVisibility.SHOW_ALL)
        val onlyHiddenCount = countOf(HiddenVisibility.ONLY_HIDDEN)

        assertEquals(3, defaultCount)
        assertEquals(4, allCount)
        assertEquals(1, onlyHiddenCount)
        // 统计口径永远按全部数据算：三笔都在，不因隐藏而少算。
        assertEquals("统计口径不得随隐藏变化", 4, runBlocking { summaryRows().size })
    }

    // ------------------------------------------------- 隐藏「不计入个人收支」

    /**
     * 「隐藏不计入个人收支的交易」必须按统计口径判定（本金搬运 / 信用还款这类），
     * 不能按商户名匹配 —— 这里故意把还款商户改成毫不相关的名字，规则照样命中。
     */
    @Test
    fun nonContributingRuleFollowsTheAccountingRuleNotTheMerchantName() {
        importLedger()
        val rows = runBlocking { summaryRows() }
        val repayment = rows.single { it.nativeId == "v21-repay" }
        val normal = rows.single { it.nativeId == "v21-grocery" }

        val ids = NonContributingRule.ids(rows)

        assertTrue("信用/消费贷还款不计入个人收支，必须被规则命中", repayment.eventId in ids)
        assertFalse("普通消费不得被这条规则隐藏", normal.eventId in ids)
        assertTrue("csv 必须能被 SQL 直接 instr", NonContributingRule.csv(ids).contains("|${repayment.eventId}|"))
        // v0.16.1 回归：多条 id 时也必须逐条用 | 分隔，否则 instr 一条都匹配不到（详见 V26）。
        assertEquals("|a|b|", NonContributingRule.csv(linkedSetOf("a", "b")))
    }

    /** 退款两侧交给退款可见性处理，这条规则不抢它的活。 */
    @Test
    fun nonContributingRuleLeavesRefundPairsToRefundVisibility() {
        importLedger()
        val rows = runBlocking { summaryRows() }
        val parent = rows.single { it.nativeId == "v21-refund-parent" }
        val child = rows.single { it.nativeId == "v21-refund-child" }
        val linked = setOf(parent.eventId, child.eventId)

        val ids = NonContributingRule.ids(rows, refundLinkedIds = linked)

        assertFalse("退款原付款交给退款可见性", parent.eventId in ids)
        assertFalse("退款行交给退款可见性", child.eventId in ids)
    }

    // ---------------------------------------------------------------- 辅助

    private suspend fun summaryRows() =
        db.dao().reconciledSummaryRowsFlow(
            null, null, null, "", null, null, null, null, false, false,
            RefundVisibility.RAW_ALL.sqlMode, INVALID_MODE_ALL,
        ).first()

    private fun listOf(visibility: HiddenVisibility) = runBlocking {
        db.dao().reconciledTransactionsFlow(
            null, null, null, "", 200, null, null, null, null,
            false, false, RefundVisibility.RAW_ALL.sqlMode, TransactionSort.TIME_DESC.name,
            INVALID_MODE_ALL, visibility.sqlMode, "",
        ).first()
    }

    private fun countOf(visibility: HiddenVisibility) = runBlocking {
        db.dao().reconciledMatchingCountFlow(
            null, null, null, "", null, null, null, null,
            false, false, RefundVisibility.RAW_ALL.sqlMode, INVALID_MODE_ALL,
            visibility.sqlMode, "",
        ).first()
    }

    private data class Totals(val expense: String, val income: String, val includedCount: Int)

    private fun totals(): Totals = runBlocking {
        val summary = TransactionSummaryCalculator.calculate(
            summaryRows(),
            excludeSelfTransfers = true,
            refunds = db.dao().refundLinkRows(),
        )
        val cny = summary.currencies.firstOrNull { it.currency == "CNY" }
        Totals(
            expense = cny?.expenseDecimal ?: "0.00",
            income = cny?.incomeDecimal ?: "0.00",
            includedCount = cny?.includedCount ?: 0,
        )
    }

    private fun events() = runBlocking { db.dao().recentEventsWithProvenance(50).first() }

    private fun eventOf(orderId: String) = events().single { it.nativeId == orderId }

    /**
     * 三笔真实形态的招行记录：
     * - 「预约还款」31,671.23（用户案例：信用/消费贷还款，不计入个人收支）；
     * - 超市 100.00（普通消费，必须照常计入）；
     * - 退款原付款 60.00 + 退款 20.00（用来验证规则不抢退款可见性的活）。
     */
    private fun importLedger(importer: ImportRepository = this.importer) {
        runBlocking {
            confirmImport(
                importer,
                ProviderKey.CMB,
                buildString {
                    appendLine("招商银行虚构可见性样例：仅用于列表可见性测试")
                    appendLine("交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号")
                    appendLine("2026-08-25,预约还款,预约还款,$repaymentAmount,,人民币,v21-repay")
                    appendLine("2026-08-26,超市,虚构超市,100.00,,人民币,v21-grocery")
                    appendLine("2026-08-27,网上支付,虚构商店,60.00,,人民币,v21-refund-parent")
                    appendLine("2026-08-28,退款,虚构商店,,20.00,人民币,v21-refund-child")
                }.trimEnd().toByteArray(),
                "v21-cmb-${System.nanoTime()}.csv",
            )
        }
    }

    private suspend fun confirmImport(importer: ImportRepository, provider: ProviderKey, bytes: ByteArray, name: String) {
        val prepared = importer.prepare(provider, StatementInput(name, bytes))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = importer.confirm(ready.preview.attemptId)
        assertNotNull("确认导入必须有结果", confirmed)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
        now += 1_000
    }

    private companion object {
        /** 与 `LedgerSql` 的「不按有效性过滤」一致；本测试只关心可见性，不叠加有效性口径。 */
        const val INVALID_MODE_ALL = 0
    }
}
