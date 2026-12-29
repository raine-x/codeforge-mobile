package com.hxy.codeforge.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内核 REST 契约的解析回归测试：`/api/diff` 与 `/api/cost`。
 *
 * `/api/diff` 的契约是「会话 + 路径」，响应里**没有 output 字段** ——
 * 壳侧此前按 call_id 请求且读 output，必然拿不到数据。
 */
class KernelApiContractTest {

    @Test
    fun `api diff 解析 unified diff 与行数`() {
        val o = JSONObject(
            """{"path":"src/main.go","step":2,"existed":true,"diff":"@@ -1 +1 @@\n-a\n+b\n","added":1,"removed":1,"compare":"current"}"""
        )
        val r = parseToolReplay(o)
        assertEquals("src/main.go", r.path)
        assertEquals("@@ -1 +1 @@\n-a\n+b\n", r.diff)
        assertEquals(1, r.added)
        assertEquals(1, r.removed)
        assertEquals("current", r.compare)
        assertEquals("", r.note)
    }

    @Test
    fun `api diff 没匹配到路径时保留内核说明且 diff 为空`() {
        val r = parseToolReplay(
            JSONObject("""{"path":"a.txt","diff":"","note":"按这个路径没匹配到本会话的改动记录"}""")
        )
        assertNull(r.diff)
        assertTrue(r.note.contains("没匹配到"))
    }

    @Test
    fun `api cost 解析汇总行`() {
        val summary = parseCostSummary(
            JSONObject(
                """{"input_tokens":100,"cached_tokens":40,"cache_creation_tokens":5,"output_tokens":20,"total_tokens":120,"requests":3,"cache_hit_percent":40.0}"""
            )
        )
        assertEquals(100L, summary.inputTokens)
        assertEquals(40L, summary.cachedTokens)
        assertEquals(5L, summary.cacheCreationTokens)
        assertEquals(20L, summary.outputTokens)
        assertEquals(120L, summary.totalTokens)
        assertEquals(3L, summary.requests)
        assertEquals(40.0, summary.cacheHitPercent, 0.001)
    }

    @Test
    fun `api cost 解析按模型聚合的行`() {
        val models = parseCostModels(
            JSONArray(
                """[{"model_id":"deepseek-chat","input_tokens":100,"cached_tokens":40,"output_tokens":20,"total_tokens":120,"requests":3,"cache_hit_percent":40.0}]"""
            )
        )
        assertEquals(1, models.size)
        assertEquals("deepseek-chat", models[0].modelId)
        assertEquals(120L, models[0].totalTokens)
        assertEquals(40L, models[0].cachedTokens)
    }

    @Test
    fun `api cost 缺字段时按零值处理`() {
        val models = parseCostModels(JSONArray("""[{"model_id":"m1"}]"""))
        assertEquals(1, models.size)
        assertEquals(0L, models[0].totalTokens)
        assertEquals(0.0, models[0].cacheHitPercent, 0.001)
    }
}
