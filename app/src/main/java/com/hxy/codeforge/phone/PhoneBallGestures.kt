package com.hxy.codeforge.phone

import kotlin.math.abs

/** 悬浮球按住多久开始说话（毫秒）。 */
internal const val BALL_HOLD_MS = 250L

/** 两次单击在该窗口内视为双击（急停）。 */
internal const val BALL_DOUBLE_TAP_MS = 300L

/** 说话中向上滑出多远算「取消本次说话」（dp）。 */
internal const val BALL_CANCEL_SLOP_DP = 48f

/** 是否构成双击（纯函数）：上一次抬手时间有效且间隔在窗口内。 */
internal fun isBallDoubleTap(prevUpMs: Long, nowMs: Long, windowMs: Long = BALL_DOUBLE_TAP_MS): Boolean =
    prevUpMs > 0L && nowMs >= prevUpMs && nowMs - prevUpMs <= windowMs

/** 说话中是否已滑到取消区（纯函数）：向上位移超过阈值。 */
internal fun isBallTalkCancelArmed(dyPx: Float, slopPx: Float): Boolean = dyPx < -slopPx

/** 位移是否超过拖动阈值（纯函数）。 */
internal fun isBallDragBeyondSlop(dx: Float, dy: Float, touchSlopPx: Int): Boolean =
    abs(dx) > touchSlopPx || abs(dy) > touchSlopPx
