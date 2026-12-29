package com.hxy.codeforge.ui

import com.hxy.codeforge.core.parseBuiltinPluginInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 内置插件 @ 补全 token：只认内核下发的 triggers，不再保留壳侧回落映射表。 */
class BuiltinPluginMentionTest {

    @Test
    fun `内核下发 triggers 时使用下发的第一个触发词`() {
        val p = parseBuiltinPluginInfo(
            JSONObject("""{"id":"vulnerability_research","name":"漏洞挖掘","enabled":true,"triggers":["@vuln_hunt","@安全审计"]}"""),
        )!!
        assertEquals("vuln_hunt", builtinMentionToken(p))
        assertEquals(
            listOf(Triple("vuln_hunt", "漏洞挖掘", true)),
            builtinMentionPlugins(listOf(p)),
        )
    }

    @Test
    fun `内核未下发 triggers 时触发词为空且不崩`() {
        val p = parseBuiltinPluginInfo(
            JSONObject("""{"id":"vulnerability_research","name":"漏洞挖掘","enabled":true}"""),
        )!!
        assertTrue(p.triggers.isEmpty())
        // 不再查询本地回落表（旧映射表里 vulnerability_research 会猜到 vuln_hunt）
        assertEquals("", builtinMentionToken(p))
        assertTrue(builtinMentionPlugins(listOf(p)).isEmpty())
        // 空串 / 仅 @ / 空列表都要安全返回空串
        assertEquals("", builtinMentionToken(p.copy(triggers = listOf("", "@"))))
        assertEquals("", builtinMentionToken(p.copy(triggers = emptyList())))
    }

    @Test
    fun `内核触发词带 @ 前缀时去掉前缀`() {
        val p = parseBuiltinPluginInfo(
            JSONObject("""{"id":"reverse_analysis","name":"逆向分析","enabled":false,"triggers":["@reverse_analysis","@逆向分析"]}"""),
        )!!
        assertEquals("reverse_analysis", builtinMentionToken(p))
        assertEquals(
            listOf(Triple("reverse_analysis", "逆向分析", false)),
            builtinMentionPlugins(listOf(p)),
        )
    }
}
