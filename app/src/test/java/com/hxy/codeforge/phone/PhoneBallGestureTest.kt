package com.hxy.codeforge.phone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 悬浮球手势判定的纯函数单测（双击窗口 / 上滑取消 / 拖动阈值）。 */
class PhoneBallGestureTest {

    @Test
    fun `双击判定窗口`() {
        assertTrue(isBallDoubleTap(1000L, 1000L))
        assertTrue(isBallDoubleTap(1000L, 1000L + BALL_DOUBLE_TAP_MS))
        assertFalse(isBallDoubleTap(1000L, 1000L + BALL_DOUBLE_TAP_MS + 1))
        // 没有上一次抬手（0）不算双击；时钟回拨不算
        assertFalse(isBallDoubleTap(0L, 200L))
        assertFalse(isBallDoubleTap(2000L, 1000L))
    }

    @Test
    fun `上滑取消与拖动阈值`() {
        assertFalse(isBallTalkCancelArmed(-10f, 100f))
        assertTrue(isBallTalkCancelArmed(-120f, 100f))
        assertFalse(isBallTalkCancelArmed(120f, 100f))
        assertFalse(isBallDragBeyondSlop(5f, -5f, 8))
        assertTrue(isBallDragBeyondSlop(9f, 0f, 8))
        assertTrue(isBallDragBeyondSlop(0f, -9f, 8))
    }
}
