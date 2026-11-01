package com.relos.personalfinance

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.semantics.getOrNull
import com.relos.personalfinance.data.FinanceDatabase
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * v0.8 验收：底部导航新增「统计」tab，且账单 / 整理 / 导入 / 记录**都还在**。
 *
 * 真实 Activity + 真实 ViewModel + Room（空账本），只验证导航接线与空数据可读，
 * 不代表真机验收。数据全部为虚构（这里是空库，不涉及任何真实账单）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-notnight")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class V08StatisticsNavigationTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val databaseIsolation = object : ExternalResource() {
        override fun before() { reset() }
        override fun after() { reset() }
    }

    @get:Rule val rules: TestRule = RuleChain.outerRule(databaseIsolation).around(compose)

    private fun reset() {
        // v0.13.19：让这个「空账本」用例真的从空库开始。
        //
        // 之前试过「关单例 + 删库文件」，仍然会读到上一个用例的 27 笔数据 —— Robolectric
        // 同一 sandbox 里 MainActivity/ViewModel 可能已经持有旧库连接，删文件只能影响
        // 下一次 open。改成把 `get()` 的单例换成内存库：不管谁先创建、谁后创建，
        // 这个用例读到的都必然是空库。
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        FinanceDatabase.swapInstanceForTest(FinanceDatabase.inMemory(context))?.close()
    }

    @Test
    fun bottomNavigationKeepsEveryTabAndAddsStatistics() {
        listOf("账单", "统计", "整理", "导入", "记录").forEach { label ->
            assertTrue(
                "底部导航应有「$label」",
                compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty(),
            )
        }
    }

    @Test
    fun statisticsTabOpensTheStatisticsScreenWithReadableEmptyState() {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("统计").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("统计").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("statistics-screen")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("statistics-screen").assertIsDisplayed()
        compose.onNodeWithTag("statistics-sample-range").assertIsDisplayed()

        // 空账本也要可读。统计流是 WhileSubscribed + IO 取值，等待必须自己推进 Robolectric
        // 主线程队列（compose.waitUntil 只调用 waitForIdle，不会 idle 主 Looper，
        // 协程就永远停在 Dispatchers.Main 上）—— 用本仓库既有的 awaitMain。
        assertTrue(
            "空账本也要能读到「还没有记录」的提示；实际样本行=「" +
                sampleLineText() + "」",
            awaitMain {
                compose.onAllNodes(hasText(emptyHint, substring = true))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            },
        )
    }

    /** 逐帧推进 Robolectric 主 Looper 的等待；超时返回最后结果，由调用方断言。 */
    private fun awaitMain(timeoutMs: Long = 30_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            compose.waitForIdle()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    private fun sampleLineText(): String =
        compose.onAllNodes(hasTestTag("statistics-sample-range"))
            .fetchSemanticsNodes()
            .joinToString(" | ") { node ->
                val texts = mutableListOf<String>()
                for (key in node.config) {
                    if (key.key.name == "Text") texts += key.value.toString()
                }
                texts.joinToString("")
            }

    private companion object {
        const val emptyHint = "还没有记录"
    }
}
