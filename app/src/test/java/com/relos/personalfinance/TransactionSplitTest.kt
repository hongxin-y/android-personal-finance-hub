package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.AmountSplitRules
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.EventAmountSplitEntity
import com.relos.personalfinance.data.EventWithProvenance
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.StatisticsGroupMode
import com.relos.personalfinance.data.SummaryMode
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * 交易明细「分类拆分」：金额守恒、持久化、统计分类分布与分类筛选命中。
 *
 * 拆分只影响分类维度的统计展示，不修改原始账单/金额/记录；合计必须等于原金额。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TransactionSplitTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var sourceDirectory: File
    private lateinit var importer: ImportRepository
    private lateinit var transactions: TransactionRepository
    private var now = 1_700_000_000_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        sourceDirectory = File(context.cacheDir, "v09-split-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        transactions = TransactionRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
        sourceDirectory.deleteRecursively()
    }

    private fun splitEntity(categoryId: String, amount: String, note: String = "") =
        EventAmountSplitEntity(
            splitId = "",
            eventId = "",
            categoryId = categoryId,
            amountDecimal = amount,
            note = note,
            position = 0,
            updatedAtEpochMs = now,
        )

    // ------------------------------------------------------------- 导入一笔记账

    private fun importOneAlipayExpense(amount: String = "32.00"): Unit = runBlocking {
        val csv = """
            交易时间,交易分类,交易对方,商品说明,收/付款方式,金额,收/支,交易状态,交易订单号,备注
            2026-10-05 12:00:00,餐饮美食,示例面馆,牛肉面,余额宝,$amount,支出,交易成功,ali-1,
        """.trimIndent().toByteArray()
        val prepared = importer.prepare(ProviderKey.ALIPAY, StatementInput("split_statement.csv", csv))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = importer.confirm(ready.preview.attemptId)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
    }

    private suspend fun singleEventId(): String = db.dao().eventsOnce(10).single().eventId

    // ------------------------------------------------------------- 金额守恒

    @Test
    fun saveSplitsPersistsRowsAndAppliesPositions() = runBlocking {
        importOneAlipayExpense()
        val eventId = singleEventId()
        val rows = listOf(
            splitEntity(TransactionCategory.FOOD.name, "20.00").copy(eventId = eventId, position = 0),
            splitEntity(TransactionCategory.SHOPPING.name, "12.00").copy(eventId = eventId, position = 1),
        )

        assertTrue(transactions.saveSplits(eventId, rows))

        val saved = transactions.observeSplits(eventId).first()
        assertEquals(2, saved.size)
        assertEquals(listOf("20.00", "12.00"), saved.map { it.amountDecimal })
        assertEquals(listOf(0, 1), saved.map { it.position })
        // 原始事件不会被克隆/改写，拆分行落在独立表。
        assertEquals(1, db.dao().eventCount())
        assertNull(AmountSplitRules.validate("32.00", saved))
    }

    @Test
    fun splitSumNotEqualToTotalIsRejectedAndNothingSaved() = runBlocking {
        importOneAlipayExpense()
        val eventId = singleEventId()
        val rows = listOf(
            splitEntity(TransactionCategory.FOOD.name, "20.00").copy(eventId = eventId, position = 0),
            splitEntity(TransactionCategory.SHOPPING.name, "8.00").copy(eventId = eventId, position = 1), // 合计 28 ≠ 32
        )

        assertFalse(transactions.saveSplits(eventId, rows))

        assertEquals(0, db.dao().observeSplitsFlow(eventId).first().size)
        // 保存失败不产生任何拆分行（原始数据也不受影响）。
        assertEquals(1, db.dao().eventCount())
    }

    @Test
    fun savingEmptyListRestoresWholeAndClearsSplits() = runBlocking {
        importOneAlipayExpense()
        val eventId = singleEventId()
        val rows = listOf(
            splitEntity(TransactionCategory.FOOD.name, "32.00").copy(eventId = eventId, position = 0),
        )
        assertTrue(transactions.saveSplits(eventId, rows))
        assertEquals(1, db.dao().observeSplitsFlow(eventId).first().size)

        assertTrue(transactions.saveSplits(eventId, emptyList()))

        assertEquals(0, db.dao().observeSplitsFlow(eventId).first().size)
        assertEquals(1, db.dao().eventCount())
    }

    @Test
    fun saveSplitsOnUnknownEventIdIsRejected() = runBlocking {
        val rows = listOf(
            splitEntity(TransactionCategory.FOOD.name, "20.00").copy(eventId = "missing", position = 0),
            splitEntity(TransactionCategory.SHOPPING.name, "12.00").copy(eventId = "missing", position = 1),
        )
        assertFalse(transactions.saveSplits("missing", rows))
        assertEquals(0, db.dao().observeSplitsFlow("missing").first().size)
    }

    // ------------------------------------------------------------- 统计分类分布

    @Test
    fun statisticsDistributesSplitAcrossCategoriesWhileTotalsStayPut() = runBlocking {
        importOneAlipayExpense()
        val eventId = singleEventId()
        val rows = listOf(
            splitEntity(TransactionCategory.FOOD.name, "20.00").copy(eventId = eventId, position = 0),
            splitEntity(TransactionCategory.SHOPPING.name, "12.00").copy(eventId = eventId, position = 1),
        )
        assertTrue(transactions.saveSplits(eventId, rows))

        val snap = transactions.observeStatistics(
            providerId = null,
            categoryId = null,
            merchant = null,
            direction = null,
            dateFrom = null,
            dateTo = null,
            excludeSelfTransfers = false,
            mode = SummaryMode.PERSONAL,
            merchantAliases = emptyMap(),
        ).first()

        // 总览/笔数不变（拆分不改原始记录与总笔数）。
        assertEquals("32.00", snap.summary.currencies.first { it.currency == "CNY" }.expenseDecimal)
        assertEquals(1, snap.summary.includedCount)

        // 分类维度：同一笔被分布到两个分类，各分类按拆分额计。
        val byId = snap.categories.associate { it.key to it }
        assertEquals(2, byId.size)
        assertEquals("20.00", byId[TransactionCategory.FOOD.name]!!.amounts.first().expenseDecimal)
        assertEquals("12.00", byId[TransactionCategory.SHOPPING.name]!!.amounts.first().expenseDecimal)
    }

    @Test
    fun statisticsWithoutSplitsFallsBackToSingleEffectiveCategory() = runBlocking {
        importOneAlipayExpense()
        val snap = transactions.observeStatistics(
            providerId = null, categoryId = null, merchant = null, direction = null,
            dateFrom = null, dateTo = null, excludeSelfTransfers = false,
            mode = SummaryMode.PERSONAL, merchantAliases = emptyMap(),
        ).first()
        val byId = snap.categories.associate { it.key to it }
        assertEquals(1, byId.size)
        assertEquals("32.00", byId[TransactionCategory.FOOD.name]!!.amounts.first().expenseDecimal)
    }

    @Test
    fun statisticsReturnsEmptyMapWhenNoData() = runBlocking {
        val snap = transactions.observeStatistics(
            providerId = null, categoryId = null, merchant = null, direction = null,
            dateFrom = null, dateTo = null, excludeSelfTransfers = false,
            mode = SummaryMode.PERSONAL, merchantAliases = emptyMap(),
        ).first()
        assertEquals(0, snap.includedCount)
        assertTrue(snap.categories.isEmpty())
    }

    // ------------------------------------------------------------- 分类筛选命中

    @Test
    fun categoryFilterMatchesSplitCategoryEvenWhenNotEffective() = runBlocking {
        importOneAlipayExpense()
        val eventId = singleEventId()
        val rows = listOf(
            splitEntity(TransactionCategory.FOOD.name, "20.00").copy(eventId = eventId, position = 0),
            splitEntity(TransactionCategory.SHOPPING.name, "12.00").copy(eventId = eventId, position = 1),
        )
        assertTrue(transactions.saveSplits(eventId, rows))

        // 按 SHOPPING 筛选（拆分分类，并非该笔的原始有效分类 FOOD）也应命中同一笔。
        val hits = db.dao().transactionsFlow(null, TransactionCategory.SHOPPING.name, null, "", 50).first()
        assertEquals(1, hits.size)
        assertEquals(eventId, hits.single().eventId)
    }

    /**
     * v0.13.3：完整拆分之后，这笔交易**不再属于**原始分类。
     *
     * 用户把「待分类」的一笔拆成「宠物 / 餐饮」，在「待分类」下仍能筛到它，
     * 统计柱状图也把它算进「待分类」——与拆分分类的口径自相矛盾。
     */
    @Test
    fun fullySplitTransactionLeavesItsSourceCategory() = runBlocking {
        importOneAlipayExpense()
        val eventId = singleEventId()
        // 账单给的原始分类（演示账单解析结果）。把它整个拆到**其它**分类里。
        val sourceCategory = db.dao().eventsOnce(10).single().suggestedCategory
        assertEquals(TransactionCategory.FOOD.name, sourceCategory)
        val rows = listOf(
            splitEntity(TransactionCategory.SHOPPING.name, "20.00").copy(eventId = eventId, position = 0),
            splitEntity(TransactionCategory.TRANSPORT.name, "12.00").copy(eventId = eventId, position = 1),
        )
        assertTrue(transactions.saveSplits(eventId, rows))

        suspend fun listFor(categoryId: String?) =
            transactions.observeTransactions(null, categoryId, null, "", 50).first().map { it.eventId }

        // 原始分类不再命中它（这正是「在待分类下还能看到已拆分的交易」的同一条规则）。
        assertTrue(
            "完整拆分后不应再出现在来源分类 $sourceCategory 下",
            listFor(sourceCategory).isEmpty(),
        )
        assertEquals(listOf(eventId), listFor(TransactionCategory.SHOPPING.name))
        assertEquals(listOf(eventId), listFor(TransactionCategory.TRANSPORT.name))

        // 统计的分类分布同样只按拆分分类计，不会有「待分类」桶。
        val snap = transactions.observeStatistics(
            providerId = null,
            categoryId = sourceCategory,
            merchant = null,
            direction = null,
            dateFrom = null,
            dateTo = null,
            excludeSelfTransfers = false,
            mode = SummaryMode.PERSONAL,
            merchantAliases = emptyMap(),
        ).first()
        assertTrue(
            "按来源分类统计时既不该有来源分类桶，也不该有金额：${snap.categories.map { it.key }}",
            snap.categories.none { it.key == sourceCategory },
        )
    }

    /**
     * v0.13.3：详情页「来源分类」行的显示规则。
     *
     * 完整拆分之后原始分类不参与筛选与统计，所以当原始值就是「待分类」时这一行必须消失；
     * 原始值是真实分类时仍显示，但要注明统计以拆分为准。
     */
    @Test
    fun detailHidesSourceCategoryOnlyWhenFullySplitIntoOtherCategories() {
        val uncategorized = EventWithProvenance(
            eventId = "e-split",
            providerId = "ALIPAY",
            occurredAtText = "2026-05-01 13:10:32",
            direction = "OUT",
            amountDecimal = "100.00",
            currency = "CNY",
            status = "交易关闭",
            eventType = "TRANSACTION",
            quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
            nativeId = null,
            documentId = null,
            sourceRowNumber = 1,
            fileName = "alipay.csv",
            fileSha256 = "sha",
            rowParserVersion = 2,
            suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
            effectiveCategory = TransactionCategory.UNCATEGORIZED.name,
        )
        val splits = listOf(
            splitEntity(TransactionCategory.FOOD.name, "60.00").copy(eventId = "e-split", position = 0),
            splitEntity(TransactionCategory.SHOPPING.name, "40.00").copy(eventId = "e-split", position = 1),
        )
        assertFalse(TransactionPresentation.showsSourceCategoryRow(uncategorized, splits))
        assertEquals(
            "来源默认分类（统计按拆分）",
            TransactionPresentation.sourceCategoryRowTitle(uncategorized, splits),
        )

        // 来源本身是真实分类：保留这一行（只是说明来源），标题标注统计按拆分。
        val categorized = uncategorized.copy(
            suggestedCategory = TransactionCategory.FOOD.name,
            effectiveCategory = TransactionCategory.FOOD.name,
        )
        assertTrue(TransactionPresentation.showsSourceCategoryRow(categorized, splits))

        // 没有拆分、或拆分金额不守恒：照原样显示来源分类。
        assertTrue(TransactionPresentation.showsSourceCategoryRow(uncategorized, emptyList()))
        assertEquals("分类", TransactionPresentation.sourceCategoryRowTitle(uncategorized, emptyList()))
        val unbalanced = listOf(
            splitEntity(TransactionCategory.FOOD.name, "60.00").copy(eventId = "e-split", position = 0),
            splitEntity(TransactionCategory.SHOPPING.name, "39.00").copy(eventId = "e-split", position = 1),
        )
        assertTrue(TransactionPresentation.showsSourceCategoryRow(uncategorized, unbalanced))
        assertEquals("来源默认分类", TransactionPresentation.sourceCategoryRowTitle(uncategorized, unbalanced))
    }

    // ------------------------------------------------------------- 金额精度
    @Test
    fun splitWithNonTwoDecimalAmountsPreservesExactConservation() = runBlocking {
        importOneAlipayExpense("100.00")
        val eventId = singleEventId()
        val rows = listOf(
            splitEntity(TransactionCategory.FOOD.name, "33.333").copy(eventId = eventId, position = 0),
            splitEntity(TransactionCategory.SHOPPING.name, "66.667").copy(eventId = eventId, position = 1),
        )
        assertEquals(null, AmountSplitRules.validate("100.00", rows))
        assertTrue(transactions.saveSplits(eventId, rows))
        assertEquals(2, db.dao().observeSplitsFlow(eventId).first().size)
    }

    @Test
    fun rulesEnforceSumEqualityButAllowDistinctParts() = runBlocking {
        // 规则层只强约束金额守恒；重复分类等 UI 级约束不属于数据层校验。
        val bad = listOf(
            splitEntity(TransactionCategory.FOOD.name, "20.00"),
            splitEntity(TransactionCategory.SHOPPING.name, "11.00"),
        )
        assertTrue("合计不等于原金额必须被拒绝", AmountSplitRules.validate("32.00", bad) != null)

        val good = listOf(
            splitEntity(TransactionCategory.FOOD.name, "20.00"),
            splitEntity(TransactionCategory.SHOPPING.name, "12.00"),
        )
        assertNull("守恒即有效", AmountSplitRules.validate("32.00", good))
        val parts = AmountSplitRules.validParts("32.00", good)
        assertEquals(2, parts!!.size)
        assertEquals(BigDecimal("12.00"), parts[1].amount)
    }
}
