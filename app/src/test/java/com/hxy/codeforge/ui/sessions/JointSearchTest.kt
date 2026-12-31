package com.hxy.codeforge.ui.sessions

import com.hxy.codeforge.model.SessionItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 会话标题与对话内容联合搜索的合并/去重规则。 */
class JointSearchTest {

    private fun session(id: String, title: String, workspace: String = "", archived: Boolean = false) =
        SessionItem(
            id = id,
            title = title,
            updatedAt = 0L,
            workspace = workspace,
            workspaceName = workspace,
            archived = archived,
        )

    @Test
    fun `blank query returns empty result`() {
        val r = buildJointSearch(
            localSessions = listOf(session("s1", "部署脚本")),
            query = "   ",
            kernelHits = listOf(JointSearchHit(kind = "message", id = "s1:1", sessionId = "s1", snippet = "部署")),
        )
        assertTrue(r.isEmpty)
        assertEquals(0, r.total)
    }

    @Test
    fun `local title hits rank first and kernel session duplicates are dropped`() {
        val r = buildJointSearch(
            localSessions = listOf(session("s1", "部署脚本排查"), session("s2", "无关会话")),
            query = "部署",
            kernelHits = listOf(
                JointSearchHit(kind = "session", id = "s1", title = "部署脚本排查", sessionId = "s1"),
                JointSearchHit(kind = "session", id = "s9", title = "历史部署记录", sessionId = "s9"),
            ),
        )
        assertEquals(listOf("s1", "s9"), r.sessions.map { it.sessionId })
        assertTrue(r.messages.isEmpty())
        assertTrue(r.others.isEmpty())
    }

    @Test
    fun `archived local sessions are excluded`() {
        val r = buildJointSearch(
            localSessions = listOf(session("s1", "部署脚本", archived = true)),
            query = "部署",
            kernelHits = emptyList(),
        )
        assertTrue(r.sessions.isEmpty())
    }

    @Test
    fun `messages and other kinds are split into separate sections`() {
        val r = buildJointSearch(
            localSessions = emptyList(),
            query = "图标",
            kernelHits = listOf(
                JointSearchHit(kind = "message", id = "s1:3", title = "会话标题", snippet = "图标改成圆角", sessionId = "s1"),
                JointSearchHit(kind = "file", id = "res/icon.png", title = "icon.png"),
                JointSearchHit(kind = "skill", id = "ws:icon", title = "Icon Skill"),
            ),
        )
        assertEquals(1, r.messages.size)
        assertEquals("s1", r.messages[0].sessionId)
        assertEquals(listOf("file", "skill"), r.others.map { it.kind })
        assertTrue(r.sessions.isEmpty())
    }

    @Test
    fun `kernel session hit without sessionId falls back to its id`() {
        val r = buildJointSearch(
            localSessions = emptyList(),
            query = "发布",
            kernelHits = listOf(JointSearchHit(kind = "session", id = "s7", title = "发布流程")),
        )
        assertEquals(1, r.sessions.size)
        assertEquals("s7", r.sessions[0].sessionId)
    }
}
