package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * v0.8 验收：交易列表**按商户过滤**。
 *
 * 关键约束（用户明确要求）：
 * - 筛选必须**下沉 SQL**（DAO 的 `instr(lower(merchant), lower(:merchant))`），不是 UI 内存过滤；
 * - 列表条数、`matchingCount`、汇总的 `matchingCount` 使用**完全相同**的筛选条件；
 * - 可与来源 / 分类 / 月份 / 搜索叠加；清除筛选恢复全部；
 * - 只匹配账单「交易对方」字段，不把商品/备注里的同名词当成商户。
 *
 * 全部商户与金额均为虚构合成数据。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V08MerchantFilterTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var transactions: TransactionRepository

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        transactions = TransactionRepository(db)
        runBlocking {
            db.dao().insertEvents(
                listOf(
                    event(
                        id = "coffee-1", merchant = "示例咖啡店", amount = "15.00",
                        provider = ProviderKey.ALIPAY, occurredAt = "2026-10-03 09:00:00",
                        category = TransactionCategory.FOOD,
                    ),
                    event(
                        id = "coffee-2", merchant = "示例咖啡店 二店", amount = "22.50",
                        provider = ProviderKey.WECHAT, occurredAt = "2026-09-20 15:30:00",
                        category = TransactionCategory.FOOD,
                    ),
                    event(
                        id = "market-1", merchant = "示例超市", amount = "88.00",
                        provider = ProviderKey.ALIPAY, occurredAt = "2026-10-04 18:00:00",
                        category = TransactionCategory.GROCERIES,
                        note = "咖啡豆 一袋",
                    ),
                    event(
                        id = "cafe-en", merchant = "Demo Cafe", amount = "9.90",
                        provider = ProviderKey.WECHAT, occurredAt = "2026-10-05 08:00:00",
                        category = TransactionCategory.FOOD,
                    ),
                ),
            )
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun merchantFilterNarrowsListCountAndSummaryWithTheSameCondition() = runBlocking {
        val listed = transactions.observeTransactions(null, null, null, "", 200, merchant = "示例咖啡店").first()
        // 排序固定为「时间倒序 + 事件 ID」：10-03 的 coffee-1 在前。
        assertEquals(listOf("coffee-1", "coffee-2"), listed.map { it.eventId })

        val count = transactions.observeMatchingCount(null, null, null, "", merchant = "示例咖啡店").first()
        val summary = transactions.observeSummary(null, null, null, "", false, merchant = "示例咖啡店").first()
        assertEquals(2, count)
        assertEquals(listed.size, count)
        assertEquals(count, summary.matchingCount)
        assertEquals(2, summary.includedCount)
        assertEquals("37.50", summary.currencies.single().expenseDecimal)
    }

    @Test
    fun merchantFilterIsCaseInsensitiveAndMatchesSubstrings() = runBlocking {
        val lower = transactions.observeTransactions(null, null, null, "", 200, merchant = "demo cafe").first()
        assertEquals(listOf("cafe-en"), lower.map { it.eventId })
        val partial = transactions.observeTransactions(null, null, null, "", 200, merchant = "咖啡").first()
        assertEquals(2, partial.size)
        // 大小写不敏感：汇总与列表仍然一致。
        assertEquals(
            1,
            transactions.observeSummary(null, null, null, "", false, merchant = "DEMO CAFE").first().matchingCount,
        )
    }

    @Test
    fun merchantFilterOnlyLooksAtTheMerchantField() = runBlocking {
        // 「示例超市」的备注含「咖啡豆」，但商户筛选不能命中它。
        val listed = transactions.observeTransactions(null, null, null, "", 200, merchant = "咖啡").first()
        assertTrue(listed.none { it.eventId == "market-1" })
        // 全文搜索仍然能命中备注。
        val searched = transactions.observeTransactions(null, null, null, "咖啡豆", 200).first()
        assertEquals(listOf("market-1"), searched.map { it.eventId })
    }

    @Test
    fun merchantFilterStacksWithProviderCategoryMonthAndSearch() = runBlocking {
        val byProvider = transactions.observeTransactions(
            ProviderKey.WECHAT.name, null, null, "", 200, merchant = "示例咖啡店",
        ).first()
        assertEquals(listOf("coffee-2"), byProvider.map { it.eventId })

        val byMonth = transactions.observeTransactions(
            null, null, "2026-10", "", 200, merchant = "示例咖啡店",
        ).first()
        assertEquals(listOf("coffee-1"), byMonth.map { it.eventId })

        val byCategory = transactions.observeTransactions(
            null, TransactionCategory.GROCERIES.name, null, "", 200, merchant = "示例咖啡店",
        ).first()
        assertTrue(byCategory.isEmpty())

        val bySearch = transactions.observeTransactions(
            null, null, null, "二店", 200, merchant = "示例咖啡店",
        ).first()
        assertEquals(listOf("coffee-2"), bySearch.map { it.eventId })

        // 叠加后计数与汇总仍然逐字一致。
        assertEquals(
            byMonth.size,
            transactions.observeMatchingCount(null, null, "2026-10", "", merchant = "示例咖啡店").first(),
        )
        assertEquals(
            byMonth.size,
            transactions.observeSummary(null, null, "2026-10", "", false, merchant = "示例咖啡店").first().matchingCount,
        )
    }

    @Test
    fun clearingTheMerchantFilterRestoresEveryRecord() = runBlocking {
        val filtered = transactions.observeTransactions(null, null, null, "", 200, merchant = "示例咖啡店").first()
        assertEquals(2, filtered.size)
        val cleared = transactions.observeTransactions(null, null, null, "", 200, merchant = null).first()
        assertEquals(4, cleared.size)
        assertEquals(4, transactions.observeSummary(null, null, null, "", false, merchant = null).first().matchingCount)
        // 空串与 null 等价（DAO 里 `:merchant = ''` 视为未筛选）。
        assertEquals(4, transactions.observeTransactions(null, null, null, "", 200, merchant = "   ").first().size)
    }

    // ------------------------------------------------------------------ 辅助

    private fun event(
        id: String,
        merchant: String,
        amount: String,
        provider: ProviderKey,
        occurredAt: String,
        category: TransactionCategory,
        note: String = "",
    ) = NormalizedEventEntity(
        eventId = id,
        providerId = provider.name,
        accountId = "default-${provider.name.lowercase()}",
        nativeId = null,
        eventFingerprint = "FP|$id",
        eventType = "TRANSACTION",
        direction = "OUT",
        amountDecimal = amount,
        currency = "CNY",
        occurredAtText = occurredAt,
        status = "交易成功",
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
        rawId = "raw-$id",
        merchant = merchant,
        product = "虚构商品",
        transactionType = "支付",
        note = note,
        suggestedCategory = category.name,
        categoryOrigin = CategoryOrigin.BILL,
    )
}
