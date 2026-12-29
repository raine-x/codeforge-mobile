package com.hxy.codeforge.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 全局搜索命中切分规则（与网页端 splitHighlightParts 语义对齐，独立实现并由单测锁住）。 */
class SearchHighlightTest {

    private fun hits(text: String, query: String): List<String> =
        splitHighlightParts(text, query).filter { it.hit }.map { it.text }

    private fun reassembled(text: String, query: String): String =
        splitHighlightParts(text, query).joinToString("") { it.text }

    @Test
    fun `命中片段按查询切分且保留原文大小写`() {
        val parts = splitHighlightParts("Hello World hello", "hello")
        assertEquals("Hello World hello", parts.joinToString("") { it.text })
        assertEquals(listOf("Hello", "hello"), parts.filter { it.hit }.map { it.text })
        assertTrue(parts.first().hit)
        assertEquals("Hello", parts.first().text)
        assertEquals(" World ", parts[1].text)
        assertFalse(parts[1].hit)
    }

    @Test
    fun `查询含空白时完整短语与拆分词都能命中`() {
        assertEquals("foo bar foobar", reassembled("foo bar foobar", "foo bar"))
        assertEquals(listOf("foo bar", "foo", "bar"), hits("foo bar foobar", "foo bar"))
    }

    @Test
    fun `查询含正则特殊字符时按字面量匹配`() {
        val text = "a.b axb (test)[x] c++ 100$ a\\b"
        assertEquals(listOf("a.b"), hits(text, "a.b"))
        assertEquals(listOf("(test)[x]"), hits(text, "(test)[x]"))
        assertEquals(listOf("c++"), hits(text, "c++"))
        assertEquals(listOf("100$"), hits(text, "100$"))
        assertEquals(listOf("a\\b"), hits(text, "a\\b"))
        assertEquals(text, reassembled(text, "a.b"))
        assertEquals(text, reassembled(text, "(test)[x]"))
    }

    @Test
    fun `中文命中切分与拼接不丢字符`() {
        val text = "查看搜索会话列表过滤"
        assertEquals(listOf("会话"), hits(text, "会话"))
        assertEquals(text, reassembled(text, "会话"))
        assertEquals(listOf("会话", "列表"), hits(text, "列表 会话"))
    }

    @Test
    fun `空查询与无命中返回整段未命中`() {
        listOf(
            splitHighlightParts("abc", ""),
            splitHighlightParts("abc", "   "),
            splitHighlightParts("abc", "zzz"),
        ).forEach { parts ->
            assertEquals(1, parts.size)
            assertEquals("abc", parts[0].text)
            assertFalse(parts[0].hit)
        }
        val empty = splitHighlightParts("", "abc")
        assertEquals(1, empty.size)
        assertEquals("", empty[0].text)
        assertFalse(empty[0].hit)
    }
}
