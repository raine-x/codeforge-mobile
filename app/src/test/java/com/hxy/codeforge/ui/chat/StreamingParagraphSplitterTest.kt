package com.hxy.codeforge.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.random.Random

/**
 * 流式思考增量切段的纯 JVM 回归测试（`MessageBubble.kt` 的 [StreamingParagraphSplitter]）。
 *
 * 守两条性质：① 结果始终与整段 `split('\n')` 逐项相等；② 前缀追加时已完成的段落
 * **实例**复用（实例不变对应 Text 节点才会被跳过，这是分块排版省掉重排的前提）。
 */
class StreamingParagraphSplitterTest {

    @Test
    fun `逐步追加的结果与整段 split 逐项相等`() {
        val steps = listOf(
            "第一段",
            "第一段继续",
            "第一段继续\n",
            "第一段继续\n第二行",
            "第一段继续\n第二行\n\n",
            "第一段继续\n第二行\n\n第四段\n尾",
            "第一段继续\n第二行\n\n第四段\n尾巴",
        )
        val splitter = StreamingParagraphSplitter()
        for (s in steps) assertEquals(s.split('\n'), splitter.split(s))
    }

    @Test
    fun `随机分块喂入仍与整段 split 一致`() {
        val rnd = Random(42)
        val alphabet = listOf('a', 'b', '中', '文', '。', '\n', '\n', ' ')
        val full = buildString { repeat(600) { append(alphabet[rnd.nextInt(alphabet.size)]) } }
        val splitter = StreamingParagraphSplitter()
        var end = 0
        while (end < full.length) {
            end = (end + rnd.nextInt(1, 12)).coerceAtMost(full.length)
            val prefix = full.substring(0, end)
            assertEquals("前缀长度 $end", prefix.split('\n'), splitter.split(prefix))
        }
    }

    @Test
    fun `前缀追加时已完成段落实例复用只重切末段`() {
        val splitter = StreamingParagraphSplitter()
        val before = splitter.split("a\nb\nc")
        val after = splitter.split("a\nb\ncd\ne")
        assertEquals(listOf("a", "b", "cd", "e"), after)
        assertSame(before[0], after[0])
        assertSame(before[1], after[1])
        assertNotSame(before[2], after[2])
    }

    @Test
    fun `同一文本重复调用返回同一实例`() {
        val splitter = StreamingParagraphSplitter()
        val first = splitter.split("x\ny")
        assertSame(first, splitter.split("x\ny"))
    }

    @Test
    fun `非前缀替换整段重切`() {
        val splitter = StreamingParagraphSplitter()
        splitter.split("旧内容\n第二行")
        assertEquals(listOf("新", "内容"), splitter.split("新\n内容"))
    }

    @Test
    fun `空串与连续换行`() {
        val splitter = StreamingParagraphSplitter()
        assertEquals(listOf(""), splitter.split(""))
        assertEquals(listOf("", "", ""), splitter.split("\n\n"))
    }
}
