package com.relos.personalfinance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 顶部统计卡「上滑收起 / 回到顶部展开」的纯逻辑验收（不依赖 Compose 运行时）。
 *
 * 这条状态机是 Compose `NestedScrollConnection` 的唯一判定来源，因此这里覆盖：
 * - 向上滚（deltaY < 0）累计到阈值才收起，不到阈值不收；
 * - 反方向滚动清零累计（不会「上滑一半再下滑」误触发）；
 * - 收起后继续上滑不展开；到顶后继续下拉累计到阈值才展开；
 * - 卡片横杠点击只是补充路径（[SummaryScrollCollapse.toggle]）。
 */
class SummaryScrollCollapseTest {
    private val threshold = 100f

    @Test
    fun upwardScrollCollapsesOnlyAfterThreshold() {
        var step = SummaryScrollCollapse.accumulate(
            collapsed = false, accumulated = 0f, deltaY = -40f, thresholdPx = threshold,
        )
        assertFalse(step.changed)
        assertEquals(40f, step.accumulated, 0.001f)

        step = SummaryScrollCollapse.accumulate(
            collapsed = false, accumulated = step.accumulated, deltaY = -60f, thresholdPx = threshold,
        )
        assertTrue(step.changed)
        assertEquals(0f, step.accumulated, 0.001f)
    }

    @Test
    fun oppositeDirectionResetsAccumulation() {
        val first = SummaryScrollCollapse.accumulate(
            collapsed = false, accumulated = 0f, deltaY = -90f, thresholdPx = threshold,
        )
        assertEquals(90f, first.accumulated, 0.001f)
        // 回到向下滚：清零，不保留上一次的 90。
        val reset = SummaryScrollCollapse.accumulate(
            collapsed = false, accumulated = first.accumulated, deltaY = 30f, thresholdPx = threshold,
        )
        assertFalse(reset.changed)
        assertEquals(0f, reset.accumulated, 0.001f)
        // 再上滑 90 仍然不到阈值。
        val again = SummaryScrollCollapse.accumulate(
            collapsed = false, accumulated = reset.accumulated, deltaY = -90f, thresholdPx = threshold,
        )
        assertFalse(again.changed)
    }

    @Test
    fun collapsedCardDoesNotExpandWhileScrollingUp() {
        val step = SummaryScrollCollapse.accumulate(
            collapsed = true, accumulated = 0f, deltaY = -500f, thresholdPx = threshold,
        )
        assertFalse(step.changed)
        assertEquals(0f, step.accumulated, 0.001f)
    }

    @Test
    fun pullingDownAtTopExpandsOnlyAfterThreshold() {
        var step = SummaryScrollCollapse.accumulate(
            collapsed = true, accumulated = 0f, deltaY = 60f, thresholdPx = threshold,
        )
        assertFalse(step.changed)
        step = SummaryScrollCollapse.accumulate(
            collapsed = true, accumulated = step.accumulated, deltaY = 50f, thresholdPx = threshold,
        )
        assertTrue(step.changed)
    }

    @Test
    fun zeroThresholdNeverTriggersAndToggleIsTheAccessibilityPath() {
        assertFalse(
            SummaryScrollCollapse.accumulate(
                collapsed = false, accumulated = 0f, deltaY = -10_000f, thresholdPx = 0f,
            ).changed,
        )
        assertTrue(SummaryScrollCollapse.toggle(false))
        assertFalse(SummaryScrollCollapse.toggle(true))
    }
}
