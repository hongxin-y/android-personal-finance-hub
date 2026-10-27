package com.relos.personalfinance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.8 验收：统计卡与交易列表之间**分界线拖拽**的纯函数状态机。
 *
 * 用户要求：不再依赖「滚到最顶 + 点按钮」，而是拖动分界线；
 * 向上拖收起、向下拖展开，点击只是无障碍补充。这里逐条覆盖阈值、方向与边界。
 * 全部是合成数值，不涉及任何真实账单。
 */
class V08DividerGestureTest {
    private val threshold = 100f

    @Test
    fun draggingUpCollapsesOnlyAfterThreshold() {
        var step = SummaryDividerGesture.drag(
            collapsed = false, accumulated = 0f, deltaY = -30f, thresholdPx = threshold,
        )
        assertFalse(step.changed)
        assertEquals(30f, step.accumulated, 0.001f)

        step = SummaryDividerGesture.drag(
            collapsed = false, accumulated = step.accumulated, deltaY = -70f, thresholdPx = threshold,
        )
        assertTrue(step.changed)
        assertEquals(0f, step.accumulated, 0.001f)
    }

    @Test
    fun draggingDownExpandsOnlyAfterThreshold() {
        var step = SummaryDividerGesture.drag(
            collapsed = true, accumulated = 0f, deltaY = 40f, thresholdPx = threshold,
        )
        assertFalse(step.changed)
        assertEquals(40f, step.accumulated, 0.001f)

        step = SummaryDividerGesture.drag(
            collapsed = true, accumulated = step.accumulated, deltaY = 60f, thresholdPx = threshold,
        )
        assertTrue(step.changed)
    }

    @Test
    fun draggingInTheWrongDirectionResetsAccumulation() {
        // 已展开还继续向下拖：不是收起动作，清零，不累计。
        val down = SummaryDividerGesture.drag(
            collapsed = false, accumulated = 0f, deltaY = 500f, thresholdPx = threshold,
        )
        assertFalse(down.changed)
        assertEquals(0f, down.accumulated, 0.001f)

        // 已收起还继续向上拖：不会「越拖越展开」。
        val up = SummaryDividerGesture.drag(
            collapsed = true, accumulated = 0f, deltaY = -500f, thresholdPx = threshold,
        )
        assertFalse(up.changed)
        assertEquals(0f, up.accumulated, 0.001f)
    }

    @Test
    fun reversingDirectionDiscardsHalfwayProgress() {
        val first = SummaryDividerGesture.drag(
            collapsed = false, accumulated = 0f, deltaY = -90f, thresholdPx = threshold,
        )
        assertEquals(90f, first.accumulated, 0.001f)
        // 反向（向下）立即清零：不会把上滑 90 的进度留给下一次。
        val reset = SummaryDividerGesture.drag(
            collapsed = false, accumulated = first.accumulated, deltaY = 20f, thresholdPx = threshold,
        )
        assertFalse(reset.changed)
        assertEquals(0f, reset.accumulated, 0.001f)
        // 再上滑 90 仍然不到阈值。
        val again = SummaryDividerGesture.drag(
            collapsed = false, accumulated = reset.accumulated, deltaY = -90f, thresholdPx = threshold,
        )
        assertFalse(again.changed)
        assertEquals(90f, again.accumulated, 0.001f)
    }

    @Test
    fun zeroOrNegativeThresholdNeverTriggers() {
        listOf(0f, -1f).forEach { bad ->
            assertFalse(
                SummaryDividerGesture.drag(collapsed = false, accumulated = 0f, deltaY = -10_000f, thresholdPx = bad).changed,
            )
            assertFalse(
                SummaryDividerGesture.drag(collapsed = true, accumulated = 0f, deltaY = 10_000f, thresholdPx = bad).changed,
            )
        }
        // 零位移不改变累计。
        val idle = SummaryDividerGesture.drag(collapsed = false, accumulated = 12f, deltaY = 0f, thresholdPx = threshold)
        assertFalse(idle.changed)
        assertEquals(12f, idle.accumulated, 0.001f)
    }

    @Test
    fun clickIsTheAccessibilityPathAndDescriptionsExplainTheDrag() {
        assertTrue(SummaryDividerGesture.click(collapsed = false))
        assertFalse(SummaryDividerGesture.click(collapsed = true))

        val expanded = SummaryDividerGesture.contentDescription(collapsed = false)
        val collapsed = SummaryDividerGesture.contentDescription(collapsed = true)
        assertTrue(expanded.contains("向上拖动收起"))
        assertTrue(expanded.contains("也可点击"))
        assertTrue(collapsed.contains("向下拖动展开"))
        assertTrue(collapsed.contains("也可点击"))
        assertTrue(SummaryDividerGesture.THRESHOLD_DP in 16..48)
        assertTrue(SummaryDividerGesture.HANDLE_HEIGHT_DP >= SummaryDividerGesture.THRESHOLD_DP)
    }

    @Test
    fun scrollCollapseStateMachineIsUnchangedForTheAuxiliaryPath() {
        // 辅助路径（列表滚动）仍保持 v0.7 行为：向上滚收起、到顶下拉展开。
        val up = SummaryScrollCollapse.accumulate(
            collapsed = false, accumulated = 0f, deltaY = -threshold, thresholdPx = threshold,
        )
        assertTrue(up.changed)
        val down = SummaryScrollCollapse.accumulate(
            collapsed = true, accumulated = 0f, deltaY = threshold, thresholdPx = threshold,
        )
        assertTrue(down.changed)
    }
}
