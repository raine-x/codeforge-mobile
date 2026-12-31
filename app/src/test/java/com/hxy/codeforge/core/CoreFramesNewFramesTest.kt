package com.hxy.codeforge.core

import com.hxy.codeforge.ui.chat.ThinkingLevel
import com.hxy.codeforge.ui.settings.migrateThinkingLevelIndex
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

    @Test
    fun `thinking spec 解析对象 steps 并按规格解析关闭档`() {
        val spec = parseThinkingSpec(
            """{"thinking":{"mode":"steps","steps":[{"value":"disable","label":"Disable"},{"value":"low","label":"Low"},{"value":"high","label":"High"}],"default":"high"}}""",
        )
        assertEquals("steps", spec.mode)
        assertEquals(listOf("disable", "low", "high"), spec.steps)
        assertEquals("high", spec.default)

        assertEquals("disable", resolveThinkingWire("disable", spec))
        assertEquals("low", resolveThinkingWire("low", spec))
        // 当前模型规格里没有的档位不下发，避免覆盖成内核无法识别的值
        assertEquals("", resolveThinkingWire("max", spec))
        // 模型不支持思考不下发
        assertEquals("", resolveThinkingWire("disable", KernelApi.ThinkingSpec(mode = "none")))
        // range（Anthropic）：关闭档直传 disable（内核转成 thinking.type=disabled），其余档位直传（内核映射预算）
        val rangeSpec = KernelApi.ThinkingSpec(mode = "range", min = 0, max = 16384, step = 512)
        assertEquals("disable", resolveThinkingWire("disable", rangeSpec))
        assertEquals("high", resolveThinkingWire("high", rangeSpec))
        // steps 规格缺少 disable 时优先用 none；两者都没有也绝不能落成不下发（否则 DeepSeek V4 默认开启思考）
        val noDisable = KernelApi.ThinkingSpec(mode = "steps", steps = listOf("none", "low", "high"))
        assertEquals("none", resolveThinkingWire("disable", noDisable))
        assertEquals("disable", resolveThinkingWire("disable", KernelApi.ThinkingSpec(mode = "steps", steps = listOf("low", "high"))))
        assertEquals("disable", resolveThinkingWire("disable", KernelApi.ThinkingSpec(mode = "steps")))
        // 规格尚未拉到：按档位原值兜底
        assertEquals("disable", resolveThinkingWire("disable", null))
    }

    @Test
    fun `思考强度关闭档与旧索引迁移`() {
        assertEquals("disable", ThinkingLevel.Off.wire)
        assertEquals("high", ThinkingLevel.fromIndex(ThinkingLevel.DEFAULT_INDEX).wire)
        assertEquals(ThinkingLevel.Off, ThinkingLevel.entries[0])
        assertEquals(ThinkingLevel.Max, ThinkingLevel.entries.last())
        assertEquals(ThinkingLevel.High, ThinkingLevel.fromIndex(999))
        // 旧 5 档索引 0..4（低…最高）迁移后整体右移一位
        assertEquals(1, migrateThinkingLevelIndex(0, migratedV2 = false))
        assertEquals(3, migrateThinkingLevelIndex(2, migratedV2 = false))
        assertEquals(5, migrateThinkingLevelIndex(4, migratedV2 = false))
        assertEquals(3, migrateThinkingLevelIndex(3, migratedV2 = true))
        assertEquals(5, migrateThinkingLevelIndex(99, migratedV2 = true))
    }

    @Test
    fun `手机操控回合未手动切档时默认关闭思考`() {
        // @phone 回合 + 用户没手动切过档 → 强制 disable（再经 resolveThinkingWire 解析）
        val spec = KernelApi.ThinkingSpec(mode = "steps", steps = listOf("disable", "low", "medium", "high", "xhigh", "max"))
        assertEquals("disable", effectiveThinkingWire("high", selectedByUser = false, phoneTurn = true))
        assertEquals("disable", resolveThinkingWire(effectiveThinkingWire("high", false, true), spec))
        // 用户手动切过档位：@phone 回合完全尊重所选
        assertEquals("high", effectiveThinkingWire("high", selectedByUser = true, phoneTurn = true))
        assertEquals("low", effectiveThinkingWire("low", selectedByUser = true, phoneTurn = true))
        // 非手机回合保持默认高
        assertEquals("high", effectiveThinkingWire("high", selectedByUser = false, phoneTurn = false))
    }

    @Test
    fun `重跑帧同样按需下发 thinking 且空值不下发`() {
        val blank = JSONObject().put("type", "regenerate").putThinkingIfPresent("  ")
        assertFalse(blank.has("thinking"))
        val sent = JSONObject().put("type", "regenerate").putThinkingIfPresent("disable")
        assertEquals("disable", sent.getString("thinking"))
        val edit = JSONObject().put("type", "edit_user_message").put("back", 1).putThinkingIfPresent("disable")
        assertEquals("disable", edit.getString("thinking"))
        val cont = JSONObject().put("type", "continue_turn").putThinkingIfPresent("high")
        assertEquals("high", cont.getString("thinking"))
        val retry = JSONObject().put("type", "retry").putThinkingIfPresent("")
        assertFalse(retry.has("thinking"))
    }

    @Test
    fun `buildUserMessage 在关闭思考时下发 disable`() {
        val off = buildUserMessage("s1", "你好", options = MessageOptions(thinking = ThinkingLevel.Off.wire))
        assertEquals("disable", off.getString("thinking"))
    }
}
