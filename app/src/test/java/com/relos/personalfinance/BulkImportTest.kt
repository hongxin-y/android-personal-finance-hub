package com.relos.personalfinance

import android.app.Application
import android.net.Uri
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ProviderKey
import com.relos.personalfinance.importer.ConfirmOutcome
import com.relos.personalfinance.importer.ImportRepository
import com.relos.personalfinance.importer.PrepareOutcome
import com.relos.personalfinance.importer.StatementInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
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
 * v0.13.23 批量导入：一次选多个文件 → 逐份解析成预览 → 用户确认后再写入。
 *
 * 这里只用 [BulkImportSession] 的状态机做纯单元断言，不去驱动整个 Activity：
 * SAF 读取在 Robolectric 下走 `ContentResolver`，与真机路径一致。
 * 关键约束（审计 §10「同一文件重复导入」「删除一整份账单」两行）：
 * 批量导入**不许**跳过预览直接写入，**不许**因为一份失败就丢掉整批。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BulkImportTest {
    private lateinit var context: Application
    private lateinit var db: FinanceDatabase
    private var previous: FinanceDatabase? = null

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        previous = FinanceDatabase.swapInstanceForTest(FinanceDatabase.inMemory(context))
        db = FinanceDatabase.get(context)
        // viewModelScope 走 Dispatchers.Main；Robolectric 的 Main 需要主 Looper 在跑，
        // 这里换成 Unconfined，让批量导入的协程在当前线程直接跑完。
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        FinanceDatabase.swapInstanceForTest(previous)?.let { runCatching { it.close() } }
        runCatching { db.close() }
    }

    // ------------------------------------------------------ 队列状态机

    @Test
    fun queuedItemsAreNeitherReadyNorImportable() {
        val item = BulkImportItem(queueId = "q1", fileName = "", provider = ProviderKey.ALIPAY)
        assertEquals(BulkImportState.QUEUED, item.state)
        assertTrue(item.isPending)
        assertTrue(!item.isReady)
    }

    @Test
    fun summaryCountsEachOutcomeSeparately() {
        val session = BulkImportSession(
            items = listOf(
                BulkImportItem("q1", "a.csv", ProviderKey.ALIPAY, BulkImportState.READY),
                BulkImportItem("q2", "b.csv", ProviderKey.ALIPAY, BulkImportState.IMPORTED, insertedEvents = 12),
                BulkImportItem("q3", "c.csv", ProviderKey.ALIPAY, BulkImportState.FAILED, message = "解析失败"),
            ),
        )
        assertEquals(3, session.total)
        assertEquals(1, session.readyCount)
        assertEquals(1, session.importedCount)
        assertEquals(1, session.failedCount)
        assertTrue(session.finished)
        assertTrue(session.summary().contains("1 份待确认"))
        assertTrue(session.summary().contains("1 份未导入"))
    }

    @Test
    fun sessionIsNotFinishedWhileAnythingIsStillParsingOrCommitting() {
        val parsing = BulkImportSession(
            items = listOf(BulkImportItem("q1", "a.csv", ProviderKey.ALIPAY, BulkImportState.PARSING)),
            parsing = true,
            parsedCount = 1,
        )
        assertTrue(!parsing.finished)
        assertTrue(parsing.hasWorkLeft)

        val committing = BulkImportSession(
            items = listOf(BulkImportItem("q1", "a.csv", ProviderKey.ALIPAY, BulkImportState.COMMITTING)),
            committing = true,
        )
        assertTrue(!committing.finished)
        // 写入中的条目既不是「待确认」也不是「待解析」——不会重复提交。
        assertTrue(!committing.hasWorkLeft)
    }

    @Test
    fun addingMoreFilesKeepsTheOnesAlreadyQueued() = runBlocking {
        // v0.13.25：有些 ROM 的文件选择器只给单选，用户只能「选一个 → 再点入口 → 再加一个」。
        // 第二次调用必须**追加**，不能把第一份冲掉。
        val vm = MainViewModel(context)
        vm.prepareBulkImport(ProviderKey.ALIPAY, listOf(fileUri("first.csv", MERCHANT_A)))
        awaitBulkParsed(vm)
        assertEquals(1, checkNotNull(vm.bulkImport.value).total)

        vm.prepareBulkImport(ProviderKey.ALIPAY, listOf(fileUri("second.csv", MERCHANT_B)))
        awaitBulkParsed(vm)
        val afterSecond = checkNotNull(vm.bulkImport.value)

        assertEquals("第二次选择必须追加而不是覆盖", 2, afterSecond.total)
        assertEquals(2, afterSecond.readyCount)
        assertTrue(afterSecond.items.map { it.fileName }.containsAll(listOf("first.csv", "second.csv")))
    }

    @Test
    fun addingTheSameFileTwiceIsReportedInsteadOfSilentlyDuplicated() = runBlocking {
        val vm = MainViewModel(context)
        vm.prepareBulkImport(ProviderKey.ALIPAY, listOf(fileUri("dup.csv", MERCHANT_A)))
        awaitBulkParsed(vm)
        vm.prepareBulkImport(ProviderKey.ALIPAY, listOf(fileUri("dup.csv", MERCHANT_A)))
        awaitBulkParsed(vm)

        val session = checkNotNull(vm.bulkImport.value)
        assertEquals(2, session.total)
        assertEquals(1, session.readyCount)
        assertEquals(1, session.failedCount)
        assertTrue(
            session.items.first { it.state == BulkImportState.FAILED }
                .message.orEmpty().contains("已经在队列里"),
        )
    }

    /** 把一份 CSV 写进 cacheDir 并用 file:// Uri 交给批量导入（Robolectric 能直接读）。 */
    private fun fileUri(fileName: String, merchant: String): Uri {
        val file = File(context.cacheDir, fileName)
        file.writeText(
            """
            交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号
            2026-09-01 10:00:00,餐饮,$merchant,12.50,支出,交易成功,$merchant-1
            """.trimIndent(),
        )
        return Uri.fromFile(file)
    }

    private suspend fun awaitBulkParsed(vm: MainViewModel) {
        repeat(200) {
            val session = vm.bulkImport.value
            if (session != null && !session.parsing) return
            kotlinx.coroutines.delay(10)
        }
        throw AssertionError("批量导入解析没有结束：${vm.bulkImport.value}")
    }

    @Test
    fun failedItemKeepsItsReasonAndFileName() {
        val failed = BulkImportItem(
            queueId = "q1",
            fileName = "坏账单.csv",
            provider = ProviderKey.CMB,
            state = BulkImportState.FAILED,
            message = "没有识别到 招商银行 账单表头",
        )
        assertEquals("坏账单.csv", failed.fileName)
        assertNotNull(failed.message)
        assertNull(failed.preview)
        assertTrue(!failed.isReady)
    }

    @Test
    fun bulkImportStartsEmptySoThePanelStaysHiddenForSingleFileImports() {
        val session = BulkImportSession()
        assertNull(if (session.items.isEmpty()) null else session)
    }

    @Test
    fun everyFileInABatchKeepsItsOwnOriginalCopyBeforeAnythingIsWritten() = runBlocking {
        // 批量导入逐份调用 prepare：每份都会先落原始副本、生成预览，但**不写账本**。
        // 这正是「一份失败不影响其他份」的基础 —— 失败的那份连事件都没产生。
        val repository = ImportRepository(db, File(context.cacheDir, "bulk-fixtures"))
        val first = repository.prepare(ProviderKey.ALIPAY, statement("bulk-a.csv", MERCHANT_A))
        val second = repository.prepare(ProviderKey.ALIPAY, statement("bulk-b.csv", MERCHANT_B))

        assertTrue(first is PrepareOutcome.Ready)
        assertTrue(second is PrepareOutcome.Ready)
        assertEquals(0, db.dao().eventCount())

        val a = (first as PrepareOutcome.Ready).preview
        val b = (second as PrepareOutcome.Ready).preview
        assertTrue(File(a.localPath).isFile)
        assertTrue(File(b.localPath).isFile)

        val committedA = repository.confirm(a.attemptId) as ConfirmOutcome.Committed
        assertEquals("第一份应写入 1 条", 1, committedA.insertedEvents)
        assertEquals("第一份写完后库里应有 1 条", 1, db.dao().eventCount())
        val committedB = repository.confirm(b.attemptId) as ConfirmOutcome.Committed
        assertEquals(1, committedB.insertedEvents)
        assertEquals(2, db.dao().eventCount())
    }

    private fun statement(fileName: String, merchant: String) = StatementInput(
        fileName = fileName,
        bytes = """
            交易时间,交易分类,交易对方,金额,收/支,交易状态,交易订单号
            2026-09-01 10:00:00,餐饮,$merchant,12.50,支出,交易成功,$merchant-1
        """.trimIndent().toByteArray(),
    )

    private companion object {
        const val MERCHANT_A = "批量商户A"
        const val MERCHANT_B = "批量商户B"
    }
}
