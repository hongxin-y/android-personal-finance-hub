package com.relos.personalfinance

import android.app.Application
import android.content.Context
import com.relos.personalfinance.data.EditResult
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.data.TransactionCategory
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

/**
 * v0.16.2：把「按商户记住分类」的触发条件收回到「应用范围 = 同商户全部交易」。
 *
 * 用户的原话（m10486）：「应该是我勾选了应用到所有商户 才会记住未来的转账自动分类 没勾选就不，
 * 现在似乎是都记住」。旧实现正好是反的 —— `setCategoryId`（只改这一笔）无条件写规则并回填同商户
 * 的旧记录，而 `setCategoryForMerchantId`（同商户全部交易）只改现有行、完全不写规则。
 *
 * 这里锁住五件事：
 * 1. 只改一笔：不写规则、不动同商户其它记录、提示里不出现「已记住」；
 * 2. 选「同商户全部交易」：写规则、改该商户全部记录、其它商户不动；
 * 3. 设置里的总开关关闭：仍然改现有记录，但不写规则，提示说明「已关闭」；
 * 4. 在该范围恢复自动分类：同时撤销规则，避免下次导入又被改回去；
 * 5. 已经记住的规则不会被单笔修改覆盖（单笔只是这一笔的例外）。
 *
 * 账单均为**虚构合成数据**。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V27MerchantCategoryScopeTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private lateinit var sourceDirectory: File
    private lateinit var importer: ImportRepository
    private lateinit var preferences: android.content.SharedPreferences
    private var now = 1_700_000_000_000L
    private var previous: FinanceDatabase? = null

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        previous = FinanceDatabase.swapInstanceForTest(FinanceDatabase.inMemory(context))
        db = FinanceDatabase.get(context)
        sourceDirectory = File(context.cacheDir, "v27-source-${System.nanoTime()}").apply { mkdirs() }
        importer = ImportRepository(db, sourceDirectory) { now }
        preferences = context.getSharedPreferences(MerchantCategoryRules.PREFERENCES_NAME, Context.MODE_PRIVATE)
        preferences.edit().clear().apply()
        Dispatchers.setMain(UnconfinedTestDispatcher())
        importLedger()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        preferences.edit().clear().apply()
        FinanceDatabase.swapInstanceForTest(previous)?.let { runCatching { it.close() } }
        runCatching { db.close() }
        sourceDirectory.deleteRecursively()
    }

    // ------------------------------------------------ 1. 只改一笔：不记住

    @Test
    fun editingOneTransactionDoesNotRememberTheMerchant() = runBlocking {
        val vm = viewModel()

        vm.setCategoryId(eventId("v27-a1"), TransactionCategory.FOOD.name)
        val result = awaitEdit(vm)

        assertEquals(TransactionCategory.FOOD.name, categoryOf("v27-a1"))
        assertNotEquals(
            "单笔修改不得回填同商户的其它记录",
            TransactionCategory.FOOD.name,
            categoryOf("v27-a2"),
        )
        assertTrue("单笔分类不得写入商户记忆：${rules()}", rules().isEmpty())
        assertEquals("设置页的「已记住 N 个商户」也不该变", 0, vm.merchantCategoryRuleCount.value)
        assertFalse("提示里不该出现「已记住」：${result.message}", result.message.contains("已记住"))
    }

    // ------------------------------------------------ 2. 同商户全部交易：记住

    @Test
    fun choosingAllTransactionsOfTheMerchantRemembersItForFuture() = runBlocking {
        val vm = viewModel()

        vm.setCategoryForMerchantId(MERCHANT, TransactionCategory.FOOD.name)
        val result = awaitEdit(vm)

        assertEquals("同商户的第一笔要改", TransactionCategory.FOOD.name, categoryOf("v27-a1"))
        assertEquals("同商户的第二笔也要改", TransactionCategory.FOOD.name, categoryOf("v27-a2"))
        assertNotEquals("别的商户不得被牵连", TransactionCategory.FOOD.name, categoryOf("v27-b1"))
        assertEquals(
            "选「同商户全部交易」才写记忆",
            mapOf(MERCHANT to TransactionCategory.FOOD.name),
            rules(),
        )
        assertEquals(1, vm.merchantCategoryRuleCount.value)
        assertTrue("提示要说明已经记住：${result.message}", result.message.contains("已记住"))
    }

    // ------------------------------------------------ 3. 总开关关闭：只改现有记录

    @Test
    fun turningLearningOffKeepsBulkEditsButWritesNoMemory() = runBlocking {
        val vm = viewModel()
        vm.setMerchantCategoryLearning(false)
        assertFalse(vm.merchantCategoryLearning.value)

        vm.setCategoryForMerchantId(MERCHANT, TransactionCategory.FOOD.name)
        val result = awaitEdit(vm)

        assertEquals("关闭记忆不影响批量修改", TransactionCategory.FOOD.name, categoryOf("v27-a1"))
        assertEquals(TransactionCategory.FOOD.name, categoryOf("v27-a2"))
        assertTrue("关闭时不得写规则：${rules()}", rules().isEmpty())
        assertEquals(0, vm.merchantCategoryRuleCount.value)
        assertTrue("提示要说清楚以后不会自动套用：${result.message}", result.message.contains("已关闭"))
    }

    // ------------------------------------------------ 4. 恢复自动分类：撤销规则

    @Test
    fun restoringAutomaticCategoryAtMerchantScopeForgetsTheRule() = runBlocking {
        val vm = viewModel()
        vm.setCategoryForMerchantId(MERCHANT, TransactionCategory.FOOD.name)
        awaitEdit(vm)
        assertTrue("前置：规则应该已经记住", rules().isNotEmpty())

        vm.setCategoryForMerchantId(MERCHANT, null)
        val result = awaitEdit(vm, afterToken = 1L)

        assertNull("恢复自动分类要清掉这个商户的分类", categoryOf("v27-a1"))
        assertNull(categoryOf("v27-a2"))
        assertTrue("同时撤销记忆，否则下次导入又被改回去：${rules()}", rules().isEmpty())
        assertEquals(0, vm.merchantCategoryRuleCount.value)
        assertTrue("提示要说明已取消：${result.message}", result.message.contains("已取消"))
    }

    // ------------------------------------------------ 5. 单笔修改不覆盖已有规则

    @Test
    fun aSingleEditNeverOverwritesTheRememberedRule() = runBlocking {
        val vm = viewModel()
        vm.setCategoryForMerchantId(MERCHANT, TransactionCategory.FOOD.name)
        awaitEdit(vm)

        // 规则记住之后，用户又把其中一笔单独改成「交通」—— 这一笔是例外，规则本身不动。
        vm.setCategoryId(eventId("v27-a1"), TransactionCategory.TRANSPORT.name)
        awaitEdit(vm, afterToken = 1L)

        assertEquals(TransactionCategory.TRANSPORT.name, categoryOf("v27-a1"))
        assertEquals("同商户的另一笔仍然按规则", TransactionCategory.FOOD.name, categoryOf("v27-a2"))
        assertEquals(
            "单笔修改不得顺手改写记忆",
            mapOf(MERCHANT to TransactionCategory.FOOD.name),
            rules(),
        )
    }

    // ---------------------------------------------------------------- 辅助

    private fun viewModel() = MainViewModel(context)

    private suspend fun awaitEdit(vm: MainViewModel, afterToken: Long = 0L): EditResult.Success =
        withTimeout(10_000) {
            vm.transactionEdit.first { it is EditResult.Success && it.token > afterToken } as EditResult.Success
        }

    private fun rules(): Map<String, String> = MerchantCategoryRules.load(preferences)

    private fun categoryOf(nativeId: String): String? {
        val id = eventId(nativeId)
        return runBlocking { db.dao().eventCategoryOf(id)?.categoryId }
    }

    private fun eventId(nativeId: String): String {
        val events = runBlocking { db.dao().recentEventsWithProvenance(200).first() }
        return events.firstOrNull { it.nativeId == nativeId }?.eventId
            ?: error("找不到 $nativeId 这笔交易：${events.map { it.nativeId }}")
    }

    private fun importLedger() {
        runBlocking {
            val prepared = importer.prepare(
                ProviderKey.CMB,
                StatementInput(
                    "v27-cmb-${System.nanoTime()}.csv",
                    buildString {
                        appendLine("招商银行虚构样例：仅用于「按商户记住分类」触发范围回归测试")
                        appendLine("交易日期,摘要,交易对方,借方金额,贷方金额,币种,流水号")
                        appendLine("2026-07-01,消费,虚构咖啡,30.00,,人民币,v27-a1")
                        appendLine("2026-07-02,消费,虚构咖啡,12.00,,人民币,v27-a2")
                        appendLine("2026-07-03,消费,虚构书店,20.00,,人民币,v27-b1")
                    }.trimEnd().toByteArray(),
                ),
            )
            val ready = prepared as PrepareOutcome.Ready
            val confirmed = importer.confirm(ready.preview.attemptId)
            assertNotNull("确认导入必须有结果", confirmed)
            assertTrue("确认导入应成功：$confirmed", confirmed is ConfirmOutcome.Committed)
            now += 1_000
        }
    }

    private companion object {
        const val MERCHANT = "虚构咖啡"
    }
}
