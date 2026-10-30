package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.AmountSplitRules
import com.relos.personalfinance.data.EventAmountSplitEntity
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
