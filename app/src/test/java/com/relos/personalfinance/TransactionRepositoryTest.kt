package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ProviderKey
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * 手动分类 + 筛选 + 旧数据元数据补齐（真实 SQLite / Robolectric API 34）。
 *
 * 所有账单样本均为合成数据：商户名是虚构的，只有 Manner Coffee / LAWSON 这类
 * 公开品牌名被用作关键词示例。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TransactionRepositoryTest {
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
        sourceDirectory = File(context.cacheDir, "v03-source-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        transactions = TransactionRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
        sourceDirectory.deleteRecursively()
    }

    // ------------------------------------------------------------ 手动分类

    @Test
    fun manualCategoryOverridesBillSuggestionAndClearingRestoresIt() = runBlocking {
        importCsv(alipayCsv, ProviderKey.ALIPAY)

        val before = transactionsFlow().single()
        assertEquals(TransactionCategory.FOOD.name, before.effectiveCategory)
        assertEquals(CategoryOrigin.BILL, before.effectiveCategoryOrigin)
        assertNull(before.manualCategory)

        transactions.setCategory(before.eventId, TransactionCategory.SHOPPING)

        val manual = transactionsFlow().single()
        assertEquals(TransactionCategory.SHOPPING.name, manual.manualCategory)
        assertEquals(TransactionCategory.SHOPPING.name, manual.effectiveCategory)
        assertEquals(CategoryOrigin.MANUAL, manual.effectiveCategoryOrigin)
        // 账单建议本身不被改写，清除覆盖后可以恢复。
        assertEquals(TransactionCategory.FOOD.name, manual.suggestedCategory)
        assertEquals(1, db.dao().eventCategoryCount())

        transactions.setCategory(before.eventId, null)

        val cleared = transactionsFlow().single()
        assertNull(cleared.manualCategory)
        assertEquals(TransactionCategory.FOOD.name, cleared.effectiveCategory)
        assertEquals(CategoryOrigin.BILL, cleared.effectiveCategoryOrigin)
        assertEquals(0, db.dao().eventCategoryCount())
    }

    @Test
    fun manualCategoryOnUnknownEventIdCreatesNoPhantomRow() = runBlocking {
        importCsv(alipayCsv, ProviderKey.ALIPAY)

        transactions.setCategory("does-not-exist", TransactionCategory.FOOD)

        assertEquals(0, db.dao().eventCategoryCount())
        assertEquals(1, db.dao().eventCount())
    }

    @Test
    fun manualCategorySurvivesReimportAndEnrichment() = runBlocking {
        importCsv(alipayCsv, ProviderKey.ALIPAY)
        val event = transactionsFlow().single()
        transactions.setCategory(event.eventId, TransactionCategory.HEALTH)

        // 重复导入同一文件：不新增事件，也不清除手动分类。
        importCsv(alipayCsv, ProviderKey.ALIPAY)
        assertEquals(1, db.dao().eventCount())
        assertEquals(1, db.dao().eventCategoryCount())

        // 补齐流程同样不得覆盖用户选择。
        downgradeToPreV03Metadata()
        val result = transactions.enrichStoredTransactions()
        assertEquals(1, result.updatedEvents)

        val after = transactionsFlow().single()
        assertEquals(TransactionCategory.HEALTH.name, after.manualCategory)
        assertEquals(TransactionCategory.HEALTH.name, after.effectiveCategory)
        assertEquals(CategoryOrigin.MANUAL, after.effectiveCategoryOrigin)
    }

    // --------------------------------------------------------------- 筛选

    @Test
    fun filtersApplyBeforeLimitAndCountCoversWholeDataset() = runBlocking {
        importCsv(mixedCsv)
        assertEquals(6, db.dao().eventCount())

        val dao = db.dao()
        // 全库 6 条，但列表只取 2 条：计数必须是全库匹配数，不是列表长度。
        val page = dao.transactionsFlow(null, null, null, "", 2).first()
        assertEquals(2, page.size)
        assertEquals(6, dao.matchingEventCountFlow(null, null, null, "").first())

        val foodPage = dao.transactionsFlow(null, TransactionCategory.FOOD.name, null, "", 1).first()
        assertEquals(1, foodPage.size)
        assertEquals(2, dao.matchingEventCountFlow(null, TransactionCategory.FOOD.name, null, "").first())
        assertTrue(foodPage.all { it.effectiveCategory == TransactionCategory.FOOD.name })

        val groceries = dao.transactionsFlow(null, TransactionCategory.GROCERIES.name, null, "", 10).first()
        assertEquals(1, groceries.size)
        assertEquals("罗森便利店", groceries.single().merchant)

        // 手动分类后，筛选按生效分类走。
        val unknown = dao.transactionsFlow(null, TransactionCategory.UNCATEGORIZED.name, null, "", 10).first()
        assertEquals(3, unknown.size)
        transactions.setCategory(unknown.first().eventId, TransactionCategory.EDUCATION)
        assertEquals(
            2,
            dao.matchingEventCountFlow(null, TransactionCategory.UNCATEGORIZED.name, null, "").first(),
        )
        assertEquals(
            1,
            dao.matchingEventCountFlow(null, TransactionCategory.EDUCATION.name, null, "").first(),
        )
    }

    @Test
    fun providerMonthAndLiteralSearchFilters() = runBlocking {
        importCsv(mixedCsv)
        val dao = db.dao()

        assertEquals(
            6,
            dao.matchingEventCountFlow(ProviderKey.WECHAT.name, null, null, "").first(),
        )
        assertEquals(0, dao.matchingEventCountFlow(ProviderKey.ALIPAY.name, null, null, "").first())

        val october = dao.transactionsFlow(null, null, "2026-10", "", 10).first()
        assertEquals(3, october.size)
        val november = dao.transactionsFlow(null, null, "2026-11", "", 10).first()
        assertEquals(3, november.size)

        // 搜索是字面子串：`%` 不是通配符。
        // mixedCsv 里只有一条「示例面馆」；这里是字面搜索，不是模糊聚类。
        assertEquals(1, dao.matchingEventCountFlow(null, null, null, "面馆").first())
        assertEquals(1, dao.matchingEventCountFlow(null, null, null, "拿铁").first())
        // LIKE 下 `%` 会匹配全部；字面搜索必须是 0 命中。
        assertEquals(0, dao.matchingEventCountFlow(null, null, null, "%").first())
        // `_` 也是普通字符：文件名 statement_v03.csv 里真的有下划线，因此 6 条都命中。
        assertEquals(6, dao.matchingEventCountFlow(null, null, null, "_").first())
        // 英文品牌大小写不敏感（SQLite lower() 只处理 ASCII，品牌名本身就是 ASCII）。
        assertEquals(1, dao.matchingEventCountFlow(null, null, null, "manner").first())
    }

    @Test
    fun availableMonthsAreNormalizedDescendingAndSkipUnparsable() = runBlocking {
        importCsv(mixedCsv)
        // 一条日期无法确认的记录（保留原文），不应出现在月份列表里。
        importCsv(wechatCsv(listOf(Row("2026-13-40 09:00:00", "示例商户丙", "9.90", "wx-bad"))))

        val months = db.dao().availableMonthsFlow().first()

        assertEquals(listOf("2026-11", "2026-10"), months)
    }

    // ------------------------------------------------------------ 元数据补齐

    @Test
    fun enrichmentFillsOldRowsWithoutTouchingMoneyOrIdentity() = runBlocking {
        importCsv(wechatCsv(rows = defaultRows))
        val before = db.dao().eventsOnce(10).sortedBy { it.eventId }
        downgradeToPreV03Metadata()
        val idsBefore = before.map { it.eventId }
        val amountsBefore = before.map { it.amountDecimal }
        val fingerprintsBefore = before.map { it.eventFingerprint }

        val result = transactions.enrichStoredTransactions()

        assertEquals(3, result.updatedEvents)
        assertEquals(0, result.unresolvedEvents)
        assertEquals(0, result.failedDocuments)

        val after = db.dao().eventsOnce(10).sortedBy { it.eventId }
        // 事件数量、ID、金额、指纹、来源关联完全不变。
        assertEquals(idsBefore, after.map { it.eventId })
        assertEquals(amountsBefore, after.map { it.amountDecimal })
        assertEquals(fingerprintsBefore, after.map { it.eventFingerprint })
        assertEquals(3, db.dao().eventCount())
        assertEquals(1, db.dao().documentCount())

        val coffee = after.first { it.merchant == "Manner Coffee" }
        assertEquals("拿铁", coffee.product)
        assertEquals("零钱", coffee.paymentMethod)
        assertEquals("商户消费", coffee.transactionType)
        assertEquals(TransactionCategory.FOOD.name, coffee.suggestedCategory)
        assertEquals(1, coffee.metadataVersion)

        val store = after.first { it.merchant == "罗森便利店" }
        assertEquals(TransactionCategory.GROCERIES.name, store.suggestedCategory)

        val unknown = after.first { it.merchant == "示例商户乙" }
        assertEquals(TransactionCategory.UNCATEGORIZED.name, unknown.suggestedCategory)
        assertEquals(CategoryOrigin.NONE, unknown.categoryOrigin)
    }

    @Test
    fun enrichmentIsIdempotent() = runBlocking {
        importCsv(wechatCsv(rows = defaultRows))
        downgradeToPreV03Metadata()

        assertEquals(3, transactions.enrichStoredTransactions().updatedEvents)
        val second = transactions.enrichStoredTransactions()

        assertEquals(0, second.updatedEvents)
        assertEquals(0, second.unresolvedEvents)
        assertEquals(0, second.failedDocuments)
        assertEquals(3, db.dao().eventCount())
    }

    @Test
    fun enrichmentLeavesRowsUntouchedWhenSourceFileIsMissingOrCorrupt() = runBlocking {
        importCsv(wechatCsv(rows = defaultRows))
        downgradeToPreV03Metadata()
        val documentId = db.dao().documentIdsNeedingMetadata().single()
        val document = db.dao().documentById(documentId)!!
        val original = File(document.localPath)
        val originalBytes = original.readBytes()

        // 1) 文件被删除：不猜，保持空元数据，可重试。
        assertTrue(original.delete())
        val missing = transactions.enrichStoredTransactions()
        assertEquals(0, missing.updatedEvents)
        assertEquals(3, missing.unresolvedEvents)
        assertEquals(1, missing.failedDocuments)
        assertTrue(db.dao().eventsOnce(10).all { it.metadataVersion == 0 && it.merchant.isEmpty() })

        // 2) 文件被替换（SHA-256 不符）：同样拒绝回填。
        original.writeBytes("tampered".toByteArray())
        val corrupt = transactions.enrichStoredTransactions()
        assertEquals(0, corrupt.updatedEvents)
        assertEquals(1, corrupt.failedDocuments)

        // 3) 恢复原文件后可以正常补齐。
        original.writeBytes(originalBytes)
        val recovered = transactions.enrichStoredTransactions()
        assertEquals(3, recovered.updatedEvents)
        assertEquals(0, recovered.failedDocuments)
    }

    @Test
    fun enrichmentReportsUnresolvedWhenRowNumberCannotBeMatched() = runBlocking {
        importCsv(wechatCsv(rows = defaultRows))
        downgradeToPreV03Metadata()
        // 破坏一条事件的行号：语义校验/行号匹配都必须拒绝回填。
        db.openHelper.writableDatabase.execSQL(
            "UPDATE normalized_events SET sourceRowNumber = 999 WHERE eventId = " +
                "(SELECT eventId FROM normalized_events ORDER BY eventId LIMIT 1)",
        )

        val result = transactions.enrichStoredTransactions()

        assertEquals(2, result.updatedEvents)
        assertEquals(1, result.unresolvedEvents)
        assertEquals(0, result.failedDocuments)
        val unresolved = db.dao().eventsOnce(10).single { it.sourceRowNumber == 999 }
        assertEquals("", unresolved.merchant)
        assertEquals(0, unresolved.metadataVersion)
    }

    @Test
    fun enrichmentRefusesRowsWhoseNativeIdDoesNotMatch() = runBlocking {
        importCsv(wechatCsv(rows = defaultRows))
        downgradeToPreV03Metadata()
        // 行号仍然指向真实行，但原生订单号被改成另一笔订单：金额/时间相同也不得贴商户。
        db.openHelper.writableDatabase.execSQL(
            "UPDATE normalized_events SET nativeId = 'wx-other-order' WHERE eventId = " +
                "(SELECT eventId FROM normalized_events ORDER BY eventId LIMIT 1)",
        )

        val result = transactions.enrichStoredTransactions()

        assertEquals(2, result.updatedEvents)
        assertEquals(1, result.unresolvedEvents)
        val mismatched = db.dao().eventsOnce(10).single { it.nativeId == "wx-other-order" }
        assertEquals("", mismatched.merchant)
        assertEquals(0, mismatched.metadataVersion)
    }

    @Test
    fun enrichmentMatchesLegacyV1RowsByNativeIdAndSemantics() = runBlocking {
        importCsv(wechatCsv(rows = defaultRows))
        downgradeToPreV03Metadata()
        // 模拟 v1 旧库：原始行标记 parserVersion = 1，事件行号是「去空行后的序号」而非物理行号。
        db.openHelper.writableDatabase.execSQL("UPDATE raw_records SET parserVersion = 1")
        db.openHelper.writableDatabase.execSQL("UPDATE normalized_events SET sourceRowNumber = 1")

        val result = transactions.enrichStoredTransactions()

        assertEquals(3, result.updatedEvents)
        assertEquals(0, result.unresolvedEvents)
        assertEquals(0, result.failedDocuments)
        val merchants = db.dao().eventsOnce(10).map { it.merchant }.sorted()
        assertEquals(listOf("Manner Coffee", "罗森便利店", "示例商户乙").sorted(), merchants)
    }

    // --------------------------------------------------------------- 辅助

    private data class Row(
        val time: String,
        val merchant: String,
        val amount: String,
        val orderId: String,
        val product: String = "",
        val note: String = "",
    )

    private val defaultRows = listOf(
        Row("2026-10-01 08:15:00", "Manner Coffee", "22.00", "wx-1", product = "拿铁"),
        Row("2026-10-02 19:40:00", "罗森便利店", "13.50", "wx-2", product = "咖啡"),
        Row("2026-10-03 12:00:00", "示例商户乙", "66.00", "wx-3", note = "日常"),
    )

    private fun wechatCsv(rows: List<Row>): ByteArray {
        val header = "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,备注"
        return buildString {
            appendLine(header)
            rows.forEach { row ->
                appendLine(
                    "${row.time},商户消费,${row.merchant},${row.product},支出,${row.amount},零钱,支付成功," +
                        "${row.orderId},${row.note}",
                )
            }
        }.trimEnd().toByteArray()
    }

    private val alipayCsv = """
        交易时间,交易分类,交易对方,商品说明,收/付款方式,金额,收/支,交易状态,交易订单号,备注
        2026-10-05 12:00:00,餐饮美食,示例面馆,牛肉面,余额宝,32.00,支出,交易成功,ali-1,
    """.trimIndent().toByteArray()

    private val mixedCsv: ByteArray = run {
        val rows = listOf(
            Row("2026-10-01 08:15:00", "Manner Coffee", "22.00", "wx-11", product = "拿铁"),
            Row("2026-10-02 12:00:00", "示例面馆", "32.00", "wx-12"),
            Row("2026-10-03 19:00:00", "罗森便利店", "13.50", "wx-13", product = "咖啡"),
            Row("2026-11-01 09:00:00", "示例商户甲", "11.00", "wx-14"),
            Row("2026-11-02 10:00:00", "示例商户乙", "12.00", "wx-15"),
            Row("2026-11-03 11:00:00", "示例商户丙", "13.00", "wx-16"),
        )
        wechatCsv(rows)
    }

    /** 模拟 v0.2 升级上来的行：展示元数据为空、`metadataVersion = 0`（与 MIGRATION_2_3 默认值一致）。 */
    private fun downgradeToPreV03Metadata() {
        db.openHelper.writableDatabase.execSQL(
            "UPDATE normalized_events SET merchant = '', product = '', note = '', paymentMethod = '', " +
                "transactionType = '', sourceCategory = '', suggestedCategory = 'UNCATEGORIZED', " +
                "categoryOrigin = 'NONE', metadataVersion = 0",
        )
    }

    private fun importCsv(bytes: ByteArray, provider: ProviderKey = ProviderKey.WECHAT): Unit = runBlocking {
        val prepared = importer.prepare(provider, StatementInput("statement_v03.csv", bytes))
        val ready = prepared as PrepareOutcome.Ready
        val confirmed = importer.confirm(ready.preview.attemptId)
        assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
        now += 1_000
    }

    private suspend fun transactionsFlow() = db.dao().transactionsFlow(null, null, null, "", 50).first()
}
