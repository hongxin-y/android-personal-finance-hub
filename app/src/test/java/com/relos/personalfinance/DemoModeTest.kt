package com.relos.personalfinance

import android.app.Application
import com.relos.personalfinance.data.DataQuality
import com.relos.personalfinance.data.FinanceDatabase
import com.relos.personalfinance.data.ImportStatus
import com.relos.personalfinance.demo.DemoRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 调试演示模式隔离性测试：演示数据必须只写独立数据库，绝不污染真实账本。
 * 素材全部是 `assets/demo/` 下的合成账单（虚构）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DemoModeTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        context.deleteDatabase(DemoRepository.DEMO_DATABASE_NAME)
    }

    @Test
    fun demoSeedStaysInIsolatedDatabase() = runBlocking {
        val mainDatabase = FinanceDatabase.get(context)
        val demo = DemoRepository(context)
        try {
            val result = demo.seedIfEmpty()

            // 演示库拿到了数据与一条「不支持类型」的失败审计。
            assertTrue("演示库应有候选事件", result.events > 0)
            assertTrue("至少导入两个合成文件", result.importedFiles >= 2)
            assertTrue("PDF 场景应失败并留审计", result.failures.any { it.contains("PDF") })
            assertTrue(demo.dao().eventCount() > 0)
            val demoAttempts = demo.dao().attemptsOnce(50)
            assertTrue(demoAttempts.any { it.status == ImportStatus.FAILED.name })
            assertTrue(demoAttempts.any { it.status == ImportStatus.COMPLETED.name })
            // 演示素材包含退款/状态变体，必须标为待复核。
            assertTrue(
                demo.dao().eventsOnce(200).any { it.quality == DataQuality.NEEDS_REVIEW.name },
            )

            // 真实账本完全不受影响。
            assertEquals(0, mainDatabase.dao().eventCount())
            assertEquals(0, mainDatabase.dao().documentCount())
            assertEquals(0, mainDatabase.dao().attemptCount())

            // 演示库使用独立文件。
            assertTrue(context.getDatabasePath(DemoRepository.DEMO_DATABASE_NAME).isFile)

            // 再次进入演示模式不会重复导入。
            val again = demo.seedIfEmpty()
            assertEquals(0, again.importedFiles)
            assertEquals(result.events, demo.dao().eventCount())
        } finally {
            demo.close()
            mainDatabase.close()
        }
    }
}
