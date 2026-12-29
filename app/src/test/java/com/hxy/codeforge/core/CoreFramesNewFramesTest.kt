package com.hxy.codeforge.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内核下行新帧的解析回归测试：`work_done` / `user`。
 *
 * 这两帧此前壳侧**完全没有解析器**，收到即被丢弃（内核 3.2 表里都列了）。
 * `step` 帧**故意不解析** —— 解析后会把「等待首次响应」显示成「第 N 步」，用户不要那个改动。
 */
class CoreFramesNewFramesTest {

    private val nextId: () -> String = { "h-1" }

    @Test
    fun `work_done 保留耗时与被打断标记，且不回落当前会话`() {
        val ev = CoreFrames.parse(
            JSONObject(
                """{"type":"work_done","session_id":"s2","event_seq":11,"started_at":1700000000000,"worked_ms":1500,"interrupted":true}"""
            ),
            currentSession = "s1",
            nextHistoryId = nextId,
        ) as CoreEvent.WorkDone
        assertEquals("s2", ev.sessionId)
        assertEquals(1500L, ev.workedMs)
        assertEquals(1700000000000L, ev.startedAt)
        assertTrue(ev.interrupted)
    }

    @Test
    fun `user 帧带回本轮用户输入`() {
        val ev = CoreFrames.parse(
            JSONObject("""{"type":"user","session_id":"s1","text":"帮我看看这段代码"}"""),
            currentSession = "s1",
            nextHistoryId = nextId,
        ) as CoreEvent.UserInput
        assertEquals("s1", ev.sessionId)
        assertEquals("帮我看看这段代码", ev.text)
    }

    @Test
    fun `work_done 与 user 已登记，step 不再解析`() {
        assertTrue(CoreFrames.knownTypes.containsAll(setOf("work_done", "user")))
        assertFalse(CoreFrames.knownTypes.contains("step"))
    }

    @Test
    fun `user_message 的三个可选字段为空时不下发`() {
        val bare = buildUserMessage("s1", "你好")
        assertEquals("user_message", bare.getString("type"))
        assertEquals("s1", bare.getString("session_id"))
        assertEquals("你好", bare.getString("text"))
        assertFalse(bare.has("thinking"))
        assertFalse(bare.has("model_id"))
        assertFalse(bare.has("phone_tools"))
        assertFalse(bare.has("attachments"))
    }

    @Test
    fun `user_message 可带思考档位、单轮模型与手机工具白名单`() {
        val full = buildUserMessage(
            "s1",
            "你好",
            listOf("attachments/a.png"),
            MessageOptions(thinking = "high", modelId = "gpt-5", phoneTools = listOf("ui_click")),
        )
        assertEquals("high", full.getString("thinking"))
        assertEquals("gpt-5", full.getString("model_id"))
        assertEquals(1, full.getJSONArray("phone_tools").length())
        assertEquals("ui_click", full.getJSONArray("phone_tools").getString(0))
        assertEquals(1, full.getJSONArray("attachments").length())
    }

    @Test
    fun `phone_tools 空数组表示显式隐藏手机工具，与不下发语义不同`() {
        val hidden = buildUserMessage("s1", "你好", emptyList(), MessageOptions(phoneTools = emptyList()))
        assertTrue(hidden.has("phone_tools"))
        assertEquals(0, hidden.getJSONArray("phone_tools").length())
    }
}
