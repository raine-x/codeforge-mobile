package com.hxy.codeforge.ui.chat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨端显示契约一致性单测：跑网页端同一份夹具 `/display-parity.json`。
 *
 * 夹具改动必须同时改 web/dist/display-contract.js 与 web/dist/ui.js，
 * 否则这里就会红 —— 两端各写一份规则时，漂移就是这样被测出来的。
 */
class DisplayParityTest {

    @Test
    fun `链接协议判定与夹具一致`() {
        val link = fixture().getJSONObject("link")
        val cases = link.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val url = c.getString("url")
            assertEquals("链接判定不一致：$url", c.getBoolean("linked"), DisplayContract.isLinkable(url))
        }
        // 自定义协议：APP 侧放行（手机操控深链需要），但仍受黑名单约束
        assertTrue(DisplayContract.isLinkable("amapuri://route?ll=31.2,121.5&name=dest"))
        assertFalse(DisplayContract.isLinkable("javascript:alert(1)"))
    }

    @Test
    fun `围栏别名与夹具一致`() {
        val fence = fixture().getJSONObject("fence")
        for (kind in fence.keys()) {
            val aliases = fence.getJSONArray(kind)
            for (i in 0 until aliases.length()) {
                val alias = aliases.getString(i)
                assertEquals("围栏别名不一致：$alias", kind, DisplayContract.fenceKind(alias))
            }
        }
        // 大小写与首尾空白不敏感；查不到返回空串
        assertEquals("image", DisplayContract.fenceKind("  IMAGE "))
        assertEquals("", DisplayContract.fenceKind("kotlin"))
    }

    @Test
    fun `后台任务输出尾部按夹具参数截断`() {
        val task = fixture().getJSONObject("task_output")
        val maxLines = task.getInt("tail_lines")
        val maxChars = task.getInt("tail_chars")
        assertEquals(maxLines, DisplayContract.TASK_TAIL_LINES)
        assertEquals(maxChars, DisplayContract.TASK_TAIL_CHARS)
        assertTrue("夹具要求丢掉半行", task.getBoolean("drop_partial_first_line"))

        val many = (1..100).joinToString("\n") { "行$it" }
        val tail = DisplayContract.taskTail(many)
        assertEquals(maxLines, tail.lines().size)
        assertTrue("应保留最后一行", tail.endsWith("行100"))

        // 字符截断落在行中间：丢掉那半行，只留完整行的尾部
        val cut = DisplayContract.taskTail("a".repeat(10) + "\n" + "b".repeat(5000) + "\n" + "结尾")
        assertEquals("结尾", cut)
        assertTrue("字符数不应超限", cut.length <= maxChars)

        // 截断点正好落在行首：该行完整保留
        val aligned = DisplayContract.taskTail("p".repeat(100) + "\n" + "q".repeat(4000))
        assertEquals(maxChars, aligned.length)
        assertTrue(aligned.startsWith("q"))
    }

    @Test
    fun `工具文案与夹具逐条一致`() {
        val labels = fixture().getJSONArray("tool_labels")
        for (i in 0 until labels.length()) {
            val entry = labels.getJSONObject(i)
            val tool = entry.getString("tool")
            val args = entry.getJSONObject("args").toString()
            assertEquals("工具文案不一致：$tool", entry.getString("expect"), toolLabel(tool, args))
        }
    }

    @Test
    fun `diff 行分类与双列行号与夹具一致`() {
        val diff = fixture().getJSONObject("diff")
        val kinds = diff.getJSONArray("kinds")
        assertEquals(DiffContract.KINDS.size, kinds.length())
        for (i in 0 until kinds.length()) {
            assertEquals(kinds.getString(i), DiffContract.KINDS[i])
        }
        val roles = diff.getJSONObject("color_roles")
        assertEquals(DiffContract.COLOR_ROLES.size, roles.length())
        for (kind in DiffContract.KINDS) {
            assertTrue("夹具缺少 diff 着色角色：$kind", roles.has(kind))
            assertEquals("diff 着色角色不一致：$kind", roles.getString(kind), DiffContract.colorRole(kind))
        }

        val cases = diff.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name")
            val rows = DiffContract.diffRows(c.getString("input")).rows
            val expect = c.getJSONArray("expect")
            assertEquals("diff 行数不一致：$name", expect.length(), rows.size)
            for (j in 0 until expect.length()) {
                val e = expect.getJSONObject(j)
                val row = rows[j]
                assertEquals("diff line 不一致：$name #$j", e.getString("line"), row.line)
                assertEquals("diff kind 不一致：$name #$j", e.getString("kind"), row.kind)
                assertEquals("diff before 不一致：$name #$j", optIntOrNull(e, "before"), row.before)
                assertEquals("diff after 不一致：$name #$j", optIntOrNull(e, "after"), row.after)
            }
        }
    }

    private fun optIntOrNull(obj: JSONObject, key: String): Int? =
        if (obj.isNull(key)) null else obj.getInt(key)

    /** 夹具：与网页端 web/test/fixtures/display-parity.json 逐字相同。 */
    private fun fixture(): JSONObject {
        val stream = DisplayParityTest::class.java.getResourceAsStream("/display-parity.json")
            ?: error("找不到夹具 /display-parity.json")
        val text = stream.use { String(it.readBytes(), Charsets.UTF_8) }
        return JSONObject(text)
    }
}
