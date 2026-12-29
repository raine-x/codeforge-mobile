package com.hxy.codeforge.core

import com.hxy.codeforge.model.ContextSeverity
import com.hxy.codeforge.model.ContextUsage
import com.hxy.codeforge.model.contextDisplayFraction
import com.hxy.codeforge.model.contextDisplayPercent
import com.hxy.codeforge.model.contextSeverity
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** 上下文占用展示：必须直接消费内核 context 帧的 percent，不再用本地 token 数换算。 */
class ContextUsagePercentTest {

    @Test
    fun `percent 缺失时环宽为 0 且不拿 used 与 window 折算`() {
        val ev = CoreFrames.parse(
            JSONObject(
                """{"type":"context","session_id":"s1","used":90000,"budget":100000,"window":200000,"over_budget":false}""",
            ),
            currentSession = "s1",
            nextHistoryId = { "h-1" },
        ) as CoreEvent.ContextUpdate
        val u = ev.usage
        assertEquals(0f, u.percent, 0.001f)
        assertEquals(0f, u.displayFraction, 0.001f)
        assertEquals(0, u.displayPercent)
        assertEquals(ContextSeverity.Normal, u.severity)
        // 辅助函数直接接收 null 也要安全
        assertEquals(0f, contextDisplayFraction(null), 0.001f)
        assertEquals(0, contextDisplayPercent(null))
        assertEquals(ContextSeverity.Normal, contextSeverity(null))
    }

    @Test
    fun `percent 为 0 时展示为 0 且忽略本地 token 比例`() {
        // 即使本地 used/window 看起来很大，也只看内核下发的 percent
        val u = ContextUsage(used = 199_000, budget = 200_000, percent = 0f, window = 200_000)
        assertEquals(0f, u.displayFraction, 0.001f)
        assertEquals(0, u.displayPercent)
        assertEquals(ContextSeverity.Normal, u.severity)
    }

    @Test
    fun `percent 超 100 时条宽封顶 100 而百分比照实显示并标记危险`() {
        val u = ContextUsage(used = 250_000, budget = 200_000, percent = 125.4f, window = 200_000)
        assertEquals(1f, u.displayFraction, 0.001f)
        assertEquals(125, u.displayPercent)
        assertEquals(ContextSeverity.Danger, u.severity)
        assertEquals(1f, contextDisplayFraction(999f), 0.001f)
        assertEquals(0f, contextDisplayFraction(-5f), 0.001f)
    }

    @Test
    fun `颜色阈值 70 警告 90 危险且百分比取整`() {
        assertEquals(ContextSeverity.Normal, contextSeverity(69.9f))
        assertEquals(ContextSeverity.Warn, contextSeverity(70f))
        assertEquals(ContextSeverity.Warn, contextSeverity(89.9f))
        assertEquals(ContextSeverity.Danger, contextSeverity(90f))
        assertEquals(ContextSeverity.Danger, contextSeverity(10f, overBudget = true))
        assertEquals(70, contextDisplayPercent(70.4f))
    }
}
