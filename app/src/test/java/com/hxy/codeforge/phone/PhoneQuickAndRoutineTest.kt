package com.hxy.codeforge.phone

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本地确定性指令短路与经验模板的纯逻辑单测（零模型、零设备）。 */
class PhoneQuickAndRoutineTest {

    @Test
    fun `固定短语命中本地确定性指令`() {
        assertEquals("back", PhoneQuickCommands.parse("返回")!!.args.getString("action"))
        assertEquals("ui_global_action", PhoneQuickCommands.parse("返回")!!.tool)
        assertEquals("home", PhoneQuickCommands.parse("@phone 回到桌面")!!.args.getString("action"))
        assertEquals("recents", PhoneQuickCommands.parse("请帮我打开最近任务")!!.args.getString("action"))
        assertEquals("notifications", PhoneQuickCommands.parse("下拉通知栏！")!!.args.getString("action"))
        assertEquals("back", PhoneQuickCommands.parse("back")!!.args.getString("action"))

        val up = PhoneQuickCommands.parse("上滑")!!
        assertEquals("ui_gesture", up.tool)
        assertEquals("up", up.args.getString("direction"))
        assertEquals("right", PhoneQuickCommands.parse("向右滑动")!!.args.getString("direction"))

        val wait = PhoneQuickCommands.parse("等待 3 秒")!!
        assertEquals("", wait.tool)
        assertEquals(3000L, wait.waitMs)
        assertEquals(30000L, PhoneQuickCommands.parse("等待 99 秒")!!.waitMs)

        val open = PhoneQuickCommands.parse("打开微信")!!
        assertEquals("app_manage", open.tool)
        assertEquals("launch", open.args.getString("action"))
        assertEquals("微信", open.args.getString("app_name"))
        assertEquals("设置", PhoneQuickCommands.parse("打开应用 设置")!!.args.getString("app_name"))

        assertEquals("screenshot", PhoneQuickCommands.parse("截屏")!!.tool)
    }

    @Test
    fun `多步或指代不明的句子不短路`() {
        assertNull(PhoneQuickCommands.parse("打开微信给张三发消息"))
        assertNull(PhoneQuickCommands.parse("打开设置并连 WLAN"))
        assertNull(PhoneQuickCommands.parse("改成点第二家店"))
        assertNull(PhoneQuickCommands.parse("返回什么"))
        assertNull(PhoneQuickCommands.parse("打开应用"))
        assertNull(PhoneQuickCommands.parse(""))
        assertNull(PhoneQuickCommands.parse("帮我写一段快速排序"))
    }

    @Test
    fun `目标归一化与相似度`() {
        assertEquals("打开设置打开wlan", normalizeGoal("@phone 打开设置并进入 WLAN"))
        assertEquals("打开设置打开wlan", normalizeGoal("请帮我打开设置并进入 WLAN。"))
        assertEquals(1.0, goalSimilarity("打开设置", "打开设置"), 0.0001)
        assertTrue(goalSimilarity("打开设置进入wlan", "打开设置并进入wlan") >= ROUTINE_MATCH_THRESHOLD)
        assertTrue(goalSimilarity("打开微信", "打开设置") < ROUTINE_MATCH_THRESHOLD)
        // 同义/口头语归一：不同说法归到同一个匹配键
        assertEquals(normalizeGoal("打开设置并进入 WLAN"), normalizeGoal("去设置里打开WLAN"))
        assertEquals(normalizeGoal("打开设置并进入 WLAN"), normalizeGoal("启动设置，再打开WIFI"))
        assertEquals("打开微信", normalizeGoal("启动微信"))
    }

    @Test
    fun `同目标成功两次才晋升并可匹配`() {
        val list = mutableListOf<PhoneRoutine>()
        val steps = listOf(JSONObject().put("type", "click").put("text", "WLAN"))
        fun candidate() = PhoneRoutine(
            goalKey = normalizeGoal("打开设置并进入 WLAN"),
            goalText = "打开设置并进入 WLAN",
            packageName = "com.android.settings",
            appLabel = "设置",
            prelude = emptyList(),
            steps = steps,
            successCount = 0,
            promoted = false,
            updatedAtMs = 1L,
        )
        val first = mergeRoutine(list, candidate())
        assertEquals(1, first.successCount)
        assertFalse(first.promoted)
        // 未晋升的模板不参与匹配
        assertNull(findRoutine(list, "打开设置并进入 WLAN"))

        val second = mergeRoutine(list, candidate())
        assertEquals(2, second.successCount)
        assertTrue(second.promoted)
        assertEquals(1, list.size)
        assertNotNull(findRoutine(list, "@phone 打开设置并进入 WLAN"))
        // 相近说法命中同一模板，不相近的不命中
        assertNotNull(findRoutine(list, "打开设置进入 WLAN"))
        assertNull(findRoutine(list, "打开微信给张三发消息"))

        // JSON 往返保持步骤与晋升态
        val back = routineFromJson(routineToJson(second))!!
        assertEquals(second.goalKey, back.goalKey)
        assertEquals(1, back.steps.size)
        assertEquals("WLAN", back.steps[0].getString("text"))
        assertTrue(back.promoted)
    }

    @Test
    fun `连续回放失败两次自动降级`() {
        val list = mutableListOf<PhoneRoutine>()
        val steps = listOf(JSONObject().put("type", "click").put("text", "WLAN"))
        fun candidate() = PhoneRoutine(
            goalKey = normalizeGoal("打开设置并进入 WLAN"),
            goalText = "打开设置并进入 WLAN",
            packageName = "com.android.settings",
            appLabel = "设置",
            prelude = emptyList(),
            steps = steps,
            successCount = 0,
            promoted = false,
            updatedAtMs = 1L,
        )
        mergeRoutine(list, candidate())
        val promoted = mergeRoutine(list, candidate())
        assertTrue(promoted.promoted)

        // 一次回放失败：计数 +1，仍保持可回放
        val fail1 = markRoutineReplay(list, promoted.goalKey, ok = false)!!
        assertEquals(1, fail1.replayFailCount)
        assertEquals(1, fail1.replayCount)
        assertEquals(0, fail1.replayOkCount)
        assertTrue(fail1.promoted)
        // 一次成功后连续失败清零，累计统计累加
        val reset = markRoutineReplay(list, promoted.goalKey, ok = true)!!
        assertEquals(0, reset.replayFailCount)
        assertEquals(2, reset.replayCount)
        assertEquals(1, reset.replayOkCount)
        assertTrue(reset.promoted)

        // 连续两次失败：降级为未晋升且成功次数清零，需要重新成功两次才会再被回放
        markRoutineReplay(list, promoted.goalKey, ok = false)
        val demoted = markRoutineReplay(list, promoted.goalKey, ok = false)!!
        assertFalse(demoted.promoted)
        assertEquals(0, demoted.successCount)
        assertNull(findRoutine(list, "打开设置并进入 WLAN"))
        val round = routineFromJson(routineToJson(demoted))!!
        assertEquals(2, round.replayFailCount)
        assertEquals(4, round.replayCount)
        assertEquals(1, round.replayOkCount)
        assertFalse(round.promoted)

        val again = mergeRoutine(list, candidate())
        assertEquals(1, again.successCount)
        assertFalse(again.promoted)
        val repromoted = mergeRoutine(list, candidate())
        assertTrue(repromoted.promoted)
        assertNotNull(findRoutine(list, "打开设置并进入 WLAN"))
    }

    @Test
    fun `不可回放步骤返回 null`() {
        // 文本选择器可回放，并带步前等待
        val byText = buildRoutineSteps("ui_click", JSONObject().put("text", "搜索"), JSONObject())!!
        assertEquals("click", byText[0].getString("type"))
        assertEquals("搜索", byText[0].getString("text"))
        assertEquals("搜索", byText[0].getString("wait_for_text"))
        // 只给了 ref 时用解析出的控件标签回放
        val byLabel = buildRoutineSteps("ui_click", JSONObject().put("ref", "n12"), JSONObject().put("target", "搜索"))!!
        assertEquals("搜索", byLabel[0].getString("text"))
        // 标签本身是快照引用 / 坐标 / 密码占位：不可回放
        assertNull(buildRoutineSteps("ui_click", JSONObject().put("ref", "n12"), JSONObject().put("target", "n12")))
        assertNull(buildRoutineSteps("ui_click", JSONObject().put("x", 10).put("y", 20), JSONObject().put("target", "(10, 20)")))
        assertNull(buildRoutineSteps("ui_click", JSONObject().put("ref", "n3"), JSONObject().put("target", "[密码已隐藏]")))
        // 输入内容不落盘：整条轨迹不可回放
        assertNull(buildRoutineSteps("ui_input", JSONObject().put("text", "secret"), JSONObject()))
        // 方向手势可回放，scroll_to 不可
        val swipe = buildRoutineSteps("ui_gesture", JSONObject().put("action", "swipe").put("direction", "up"), JSONObject())!!
        assertEquals("up", swipe[0].getString("direction"))
        assertNull(buildRoutineSteps("ui_gesture", JSONObject().put("action", "scroll_to").put("target_text", "x"), JSONObject()))
        // ui_batch 展开：含 ref-only 子步骤或输入子步骤即整条不可回放
        val batch = JSONObject().put(
            "steps",
            org.json.JSONArray()
                .put(JSONObject().put("type", "click").put("text", "搜索框"))
                .put(JSONObject().put("type", "gesture").put("direction", "down"))
                .put(JSONObject().put("type", "wait").put("duration_ms", 300)),
        )
        assertEquals(3, buildRoutineSteps("ui_batch", batch, JSONObject())!!.size)
        val withRef = JSONObject().put("steps", org.json.JSONArray().put(JSONObject().put("type", "click").put("ref", "n5")))
        assertNull(buildRoutineSteps("ui_batch", withRef, JSONObject()))
        val withInput = JSONObject().put(
            "steps",
            org.json.JSONArray()
                .put(JSONObject().put("type", "click").put("text", "搜索框"))
                .put(JSONObject().put("type", "input").put("text", "ramen")),
        )
        assertNull(buildRoutineSteps("ui_batch", withInput, JSONObject()))
        // 应用启动转成回放前导
        val pre = buildRoutinePrelude("app_manage", JSONObject().put("action", "launch").put("app_name", "微信"), JSONObject())!!
        assertEquals("launch", pre.getString("action"))
        assertEquals("微信", pre.getString("app_name"))
        assertNull(buildRoutinePrelude("app_manage", JSONObject().put("action", "close"), JSONObject()))
    }
}
