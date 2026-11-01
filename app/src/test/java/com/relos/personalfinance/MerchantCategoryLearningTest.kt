package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.CategoryOrigin
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.NormalizedEventEntity
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.data.TransactionRepository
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

/**
 * v0.13.29「按商户记住分类」（用户要求：必须有，而且默认开启）。
 *
 * 两条不能退让的行为：
 * 1. 默认就是开启的 —— 用户不需要先去设置里打开什么。
 * 2. 只补**还没有手动分类**的记录 —— 绝不覆盖用户逐笔改过的分类。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MerchantCategoryLearningTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var transactions: TransactionRepository
    private lateinit var preferences: android.content.SharedPreferences

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = FinanceDatabase.inMemory(context)
        transactions = TransactionRepository(db)
        preferences = context.getSharedPreferences(
            MerchantCategoryRules.PREFERENCES_NAME,
            android.content.Context.MODE_PRIVATE,
        )
        preferences.edit().clear().apply()
    }

    @After
    fun tearDown() {
        db.close()
        preferences.edit().clear().apply()
    }

    @Test
    fun learningIsOnByDefault() {
        assertTrue(MerchantCategoryRules.isLearningEnabled(preferences))
    }

    @Test
    fun rememberingAMerchantCategorySurvivesANewStoreInstance() {
        MerchantCategoryRules.remember(preferences, "  星巴克  ", TransactionCategory.FOOD.name)

        val reloaded = MerchantCategoryRules.load(preferences)
        assertEquals(TransactionCategory.FOOD.name, reloaded["星巴克"])
        // 归一化：大小写与多余空白不会变成第二条规则。
        MerchantCategoryRules.remember(preferences, "星巴克", TransactionCategory.FOOD.name)
        assertEquals(1, MerchantCategoryRules.load(preferences).size)
    }

    @Test
    fun clearingTheCategoryAlsoForgetsTheRule() {
        MerchantCategoryRules.remember(preferences, "星巴克", TransactionCategory.FOOD.name)
        MerchantCategoryRules.remember(preferences, "星巴克", null)
        // 否则用户把分类恢复成「自动」后，下次导入又被规则改回去 —— 那正是最让人困惑的行为。
        assertNull(MerchantCategoryRules.load(preferences)["星巴克"])
    }

    @Test
    fun ruleFillsOnlyRowsThatHaveNoManualCategory() = runBlocking {
        insert(
            event("evt-a", "星巴克", "2026-10-01 09:00:00"),
            event("evt-b", "星巴克", "2026-10-02 09:00:00"),
            event("evt-c", "星巴克", "2026-10-03 09:00:00"),
        )
        // evt-c 已经被用户手动改成「交通」，规则不得覆盖它。
        transactions.setCategoryId("evt-c", TransactionCategory.TRANSPORT.name)

        val filled = transactions.applyMerchantCategoryRule("星巴克", TransactionCategory.FOOD.name)

        assertEquals(2, filled)
        assertEquals(TransactionCategory.FOOD.name, db.dao().eventCategoryOf("evt-a")?.categoryId)
        assertEquals(TransactionCategory.FOOD.name, db.dao().eventCategoryOf("evt-b")?.categoryId)
        assertEquals(TransactionCategory.TRANSPORT.name, db.dao().eventCategoryOf("evt-c")?.categoryId)
    }

    @Test
    fun ruleIsIdempotentAndReportsNothingTheSecondTime() = runBlocking {
        insert(event("evt-a", "瑞幸咖啡", "2026-10-01 09:00:00"))

        assertEquals(1, transactions.applyMerchantCategoryRule("瑞幸咖啡", TransactionCategory.FOOD.name))
        assertEquals(0, transactions.applyMerchantCategoryRule("瑞幸咖啡", TransactionCategory.FOOD.name))
    }

    @Test
    fun ruleMatchesMerchantIgnoringCaseAndSurroundingSpaces() = runBlocking {
        insert(event("evt-a", "Starbucks", "2026-10-01 09:00:00"))

        val filled = transactions.applyMerchantCategoryRule("  starbucks  ", TransactionCategory.FOOD.name)

        assertEquals(1, filled)
        assertEquals(TransactionCategory.FOOD.name, db.dao().eventCategoryOf("evt-a")?.categoryId)
    }

    @Test
    fun learningCanBeTurnedOffWithoutLosingRememberedRules() {
        MerchantCategoryRules.remember(preferences, "星巴克", TransactionCategory.FOOD.name)
        MerchantCategoryRules.setLearningEnabled(preferences, false)

        assertFalse(MerchantCategoryRules.isLearningEnabled(preferences))
        assertEquals(1, MerchantCategoryRules.load(preferences).size)
        assertEquals("已记住 1 个商户的分类。", MerchantCategoryRules.describe(MerchantCategoryRules.load(preferences)))
    }

    private fun insert(vararg events: NormalizedEventEntity) = runBlocking {
        db.dao().insertEvents(events.toList())
    }

    private fun event(id: String, merchant: String, occurredAt: String) = NormalizedEventEntity(
        eventId = id,
        providerId = ProviderKey.ALIPAY.name,
        accountId = "default-alipay",
        nativeId = null,
        eventFingerprint = "FP|$id",
        eventType = "TRANSACTION",
        direction = "OUT",
        amountDecimal = "30.00",
        currency = "CNY",
        occurredAtText = occurredAt,
        status = "交易成功",
        quality = DataQuality.AUTHORITATIVE_UNRECONCILED.name,
        rawId = "raw-$id",
        merchant = merchant,
        transactionType = "商户消费",
        suggestedCategory = TransactionCategory.UNCATEGORIZED.name,
        categoryOrigin = CategoryOrigin.NONE,
    )
}
