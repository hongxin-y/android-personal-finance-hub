package com.relos.personalfinance

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
        val field = FinanceDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }
        (field.get(null) as? FinanceDatabase)?.close()
        field.set(null, null)
        // v0.13.18：演示库已删除，用例数据现在写进主库文件；Robolectric 在同一个 sandbox
        // 里共享 filesDir，必须把库文件也删掉，否则前一个用例的数据会漏进这个「空账本」用例。
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase(FinanceDatabase.MAIN_DATABASE_NAME)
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
        // 空账本也要可读：样本为 0 笔并给出下一步建议。
        // v0.13.18：统计流是 WhileSubscribed + IO 取值，首帧可能还在「正在汇总…」，
        // 硬断言会随机失败；这里等真正汇总完再断言文案。
        val deadline = System.currentTimeMillis() + 20_000
        var emptyTextShown = false
        while (System.currentTimeMillis() < deadline) {
            emptyTextShown = compose.onAllNodesWithText(
                "这个筛选范围还没有记录：可以放宽时间段、清空商户或换个来源。",
            ).fetchSemanticsNodes().isNotEmpty()
            if (emptyTextShown) break
            compose.waitForIdle()
        }
        assertTrue(
            "空账本应显示空态提示；实际可见文本=" +
                compose.onAllNodes(androidx.compose.ui.test.isRoot()).fetchSemanticsNodes().size,
            emptyTextShown,
        )
        compose.onNodeWithTag("statistics-sample-range").assertIsDisplayed()
    }
}
