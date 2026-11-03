package com.relos.personalfinance.offline

import android.content.Context
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ProviderKey
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * 离线回放测试的公共夹具（规格 S1 / 二）。
 *
 * 约束：
 * - 每个用例一个**全新临时 Room 库**，不碰开发库，也不改原始账单文件；
 * - 真实账单目录只读，导入时 [com.relos.personalfinance.importer.ImportRepository]
 *   会把字节复制进临时源目录；
 * - 环境里没有真实账单时直接跳过，并写明 `SKIPPED_REAL_BILLS`。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-notnight")
abstract class OfflineReplayTestCase {
    protected lateinit var tempDir: File
    protected lateinit var database: FinanceDatabase
    protected lateinit var catalog: RealBillCatalog.Catalog
    protected lateinit var replay: OfflineReplay

    @Before
    fun setUpOfflineReplay() {
        tempDir = Files.createTempDirectory("offline-replay").toFile()
        database = FinanceDatabase.inMemory(context())
        catalog = try {
            RealBillCatalog.load()
        } catch (skip: RealBillCatalog.SkipRealBills) {
            assumeTrue(RealBillCatalog.SKIPPED_REAL_BILLS + ": " + skip.message, false)
            error("unreachable")
        }
        replay = OfflineReplay(database, File(tempDir, "imports").apply { mkdirs() })
        // 黄金用例报告落盘到项目内的离线输出目录（不含任何账单路径）。
        GoldenReportSink.configure(File(GoldenReportSink.outputDirectory(), "golden-cases.txt"))
    }

    @After
    fun tearDownOfflineReplay() {
        if (::database.isInitialized) database.close()
        if (::tempDir.isInitialized) tempDir.deleteRecursively()
    }

    protected fun context(): Context = RuntimeEnvironment.getApplication()

    /** 当前库的经济事实快照。 */
    protected fun snapshot(): EconomicSnapshot = ReplayQueries.snapshot(database)

    /** 规格 B09：整批导入结束后做一次全局自动关联（不再按单文件）。 */
    protected suspend fun reconcileAll() {
        // 规格 §四/S2：自动关联必须一次性对**整本账**做，不能按文件顺序累积。
        LedgerAutoReconcile.run(database)
    }

    /** 换一个全新的临时库（用于「同一组账单、不同顺序」对照）：旧库关闭，回放器重建。 */
    protected fun freshLedger() {
        database.close()
        database = FinanceDatabase.inMemory(context())
        replay = OfflineReplay(database, File(tempDir, "imports").apply { mkdirs() })
    }

    protected fun allBills(): List<RealBillCatalog.Bill> = catalog.ordered()

    protected fun billsOf(provider: ProviderKey): List<RealBillCatalog.Bill> =
        allBills().filter { it.provider == provider }
}
