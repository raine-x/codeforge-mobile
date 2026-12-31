package com.hxy.codeforge.ui

import com.hxy.codeforge.core.CoreEvent
import com.hxy.codeforge.model.ChatMessage
import com.hxy.codeforge.model.MessageSegment
import com.hxy.codeforge.model.MsgRole
import com.hxy.codeforge.model.SessionItem
import com.hxy.codeforge.model.ToolCall
import com.hxy.codeforge.model.ToolState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 事件折叠的纯 JVM 回归测试（`ChatStateFold.kt`）。
 *
 * 覆盖的都是历史上出过问题的点：流式拼接段序、工具卡挂错轮次、ToolEnd 只改一份拷贝、
 * 空闲/失败收尾不清运行中工具、会话切换残留旧状态、会话列表吞掉新会话、后台会话污染当前界面。
 */
class ChatEventFoldTest {

    private var seq = 0
    private val newId: () -> String = { "m-${++seq}" }

    private fun st(vararg msgs: ChatMessage, cur: String = "s1") =
        ChatUiState(currentSessionId = cur, messages = msgs.toList())

    private fun tool(id: String, state: ToolState = ToolState.Running) =
        ToolCall(id = id, name = "bash", input = "ls", state = state)

    // 流式拼接

    @Test
    fun `正文增量会并入同一条流式消息且段合并`() {
        var s = ChatUiState(currentSessionId = "s1")
        s = s.foldAssistantText("你", newId, 1L)
        s = s.foldAssistantText("好", newId, 2L)
        assertEquals(1, s.messages.size)
        val m = s.messages.single()
        assertEquals("你好", m.text)
        assertTrue(m.streaming)
        assertEquals(listOf<MessageSegment>(MessageSegment.Text("你好")), m.segments)
    }

    @Test
    fun `思考工具正文保持真实发生顺序`() {
        var s = ChatUiState(currentSessionId = "s1")
        s = s.foldThinking("想", newId, 1L)
        s = s.foldToolStart(tool("t1"), newId, 2L)
        s = s.foldAssistantText("答", newId, 3L)
        val segs = s.messages.single().segments
        assertEquals(3, segs.size)
        assertTrue(segs[0] is MessageSegment.Thinking)
        assertTrue(segs[1] is MessageSegment.Tool)
        assertTrue(segs[2] is MessageSegment.Text)
    }

    @Test
    fun `上一条消息已结束时正文会新开一条`() {
        val done = ChatMessage(id = "a", role = MsgRole.Assistant, text = "旧", streaming = false)
        val s = st(done).foldAssistantText("新", newId, 1L)
        assertEquals(2, s.messages.size)
        assertEquals("新", s.messages.last().text)
    }

    @Test
    fun `思考增量追加到同一思考段`() {
        var s = ChatUiState(currentSessionId = "s1")
        s = s.foldThinking("a", newId, 1L).foldThinking("b", newId, 2L)
        val m = s.messages.single()
        assertEquals("ab", m.thinking)
        assertEquals(listOf<MessageSegment>(MessageSegment.Thinking("ab")), m.segments)
    }

    // 工具卡

    @Test
    fun `新工具卡不会挂到上一轮已结束的助手消息`() {
        val oldAssistant = ChatMessage(id = "a", role = MsgRole.Assistant, text = "上一轮")
        val user = ChatMessage(id = "u", role = MsgRole.User, text = "再来")
        val s = st(oldAssistant, user).foldToolStart(tool("t1"), newId, 1L)
        assertTrue(s.messages.first().tools.isEmpty())
        assertEquals(3, s.messages.size)
        assertEquals("t1", s.messages.last().tools.single().id)
    }

    @Test
    fun `同 id 的工具开始事件按 id 更新而不是重复追加`() {
        var s = ChatUiState(currentSessionId = "s1")
        s = s.foldToolStart(tool("t1"), newId, 1L)
        s = s.foldToolStart(tool("t1").copy(input = "pwd"), newId, 2L)
        val m = s.messages.single()
        assertEquals(1, m.tools.size)
        assertEquals("pwd", m.tools.single().input)
        assertEquals(1, m.segments.size)
    }

    @Test
    fun `工具结束同时改 tools 与 segments 两份拷贝`() {
        var s = ChatUiState(currentSessionId = "s1")
        s = s.foldToolStart(tool("t1"), newId, 1L)
        s = s.foldToolEnd(CoreEvent.ToolEnd("s1", "t1", "ok", failed = false, diffAdded = 3))
        val m = s.messages.single()
        assertEquals(ToolState.Ok, m.tools.single().state)
        assertEquals(3, m.tools.single().diffAdded)
        val seg = m.segments.single() as MessageSegment.Tool
        assertEquals(ToolState.Ok, seg.call.state)
        assertEquals("ok", seg.call.output)
    }

    @Test
    fun `工具失败标记为 Failed`() {
        var s = ChatUiState(currentSessionId = "s1")
        s = s.foldToolStart(tool("t1"), newId, 1L)
        s = s.foldToolEnd(CoreEvent.ToolEnd("s1", "t1", "boom", failed = true))
        assertEquals(ToolState.Failed, s.messages.single().tools.single().state)
    }

    @Test
    fun `找不到对应工具的结束事件不改变状态`() {
        var s = ChatUiState(currentSessionId = "s1")
        s = s.foldToolStart(tool("t1"), newId, 1L)
        val after = s.foldToolEnd(CoreEvent.ToolEnd("s1", "nope", "x", failed = false))
        assertEquals(s.messages, after.messages)
    }

    // 收尾

    @Test
    fun `空闲收尾清流式标记并把运行中工具改为 Interrupted`() {
        var s = ChatUiState(currentSessionId = "s1", running = true, steerQueued = true)
        s = s.foldToolStart(tool("t1"), newId, 1L)
        s = s.foldAssistantText("hi", newId, 2L)
        val done = s.foldIdle("s1", showPlan = false)
        assertFalse(done.running)
        assertFalse(done.steerQueued)
        val m = done.messages.single()
        assertFalse(m.streaming)
        assertEquals(ToolState.Interrupted, m.tools.single().state)
        assertEquals(
            ToolState.Interrupted,
            (m.segments.first { it is MessageSegment.Tool } as MessageSegment.Tool).call.state,
        )
    }

    @Test
    fun `计划回合结束把最后一条非空助手正文装进操作面板`() {
        val s = st(
            ChatMessage(id = "u", role = MsgRole.User, text = "做计划"),
            ChatMessage(id = "a", role = MsgRole.Assistant, text = "计划正文", streaming = true),
            ChatMessage(id = "b", role = MsgRole.Assistant, text = "  ", streaming = true),
        )
        val done = s.foldIdle("s1", showPlan = true)
        assertEquals("计划正文", done.actionPanel?.content)
    }

    @Test
    fun `普通回合结束不弹计划面板`() {
        val s = st(ChatMessage(id = "a", role = MsgRole.Assistant, text = "x", streaming = true))
        assertNull(s.foldIdle("s1", showPlan = false).actionPanel)
    }

    @Test
    fun `失败收尾挂横幅并清运行中状态`() {
        var s = ChatUiState(currentSessionId = "s1", running = true)
        s = s.foldToolStart(tool("t1"), newId, 1L)
        val failed = s.foldFailure(Banner("限流", isError = true, retryable = true))
        assertFalse(failed.running)
        assertEquals("限流", failed.banner?.text)
        assertTrue(failed.banner!!.retryable)
        assertEquals(ToolState.Interrupted, failed.messages.single().tools.single().state)
    }

    // 会话

    @Test
    fun `忙碌事件同时置运行态与列表 busy 并清横幅`() {
        val s = ChatUiState(
            currentSessionId = "s1",
            banner = Banner("旧", isError = false),
            sessions = listOf(SessionItem("s1", "a", 1L), SessionItem("s2", "b", 1L)),
        ).foldBusy("s1")
        assertTrue(s.running)
        assertNull(s.banner)
        assertTrue(s.sessions.first { it.id == "s1" }.busy)
        assertFalse(s.sessions.first { it.id == "s2" }.busy)
    }

    @Test
    fun `会话列表帧不含当前会话时本地补一条`() {
        val s = ChatUiState(currentSessionId = "new").foldSessions(
            listOf(SessionItem("other", "x", 5L)),
            now = 99L,
        )
        assertTrue(s.sessions.any { it.id == "new" })
        assertEquals("新建会话", s.sessions.first { it.id == "new" }.title)
        assertTrue(s.sessions.any { it.id == "other" })
    }

    @Test
    fun `会话列表帧刷新时保留本地忙碌标记`() {
        val before = ChatUiState(
            currentSessionId = "s1",
            sessions = listOf(SessionItem("s1", "a", 1L, busy = true)),
        )
        val after = before.foldSessions(listOf(SessionItem("s1", "a", 2L, busy = false)), now = 3L)
        assertTrue(after.sessions.single().busy)
    }

    @Test
    fun `新建会话会清掉上一条会话的全部会话级状态`() {
        val old = ChatUiState(
            currentSessionId = "old",
            messages = listOf(ChatMessage(id = "1", role = MsgRole.User, text = "旧")),
            running = true,
            editText = "草稿",
            resumeBack = 2,
        )
        val s = old.foldSessionClaimed("new", "", now = 1L)
        assertEquals("new", s.currentSessionId)
        assertEquals("新建会话", s.title)
        assertTrue(s.messages.isEmpty())
        assertFalse(s.running)
        assertNull(s.editText)
        assertEquals(-1, s.resumeBack)
        assertNotNull(s.sessions.firstOrNull { it.id == "new" })
    }

    @Test
    fun `重复认领当前会话不清消息`() {
        val cur = ChatUiState(
            currentSessionId = "s1",
            messages = listOf(ChatMessage(id = "1", role = MsgRole.User, text = "保留")),
            sessions = listOf(SessionItem("s1", "旧标题", 1L)),
        )
        val s = cur.foldSessionClaimed("s1", "新标题", now = 2L)
        assertEquals(1, s.messages.size)
        assertEquals("新标题", s.sessions.single().title)
    }

    // 后台会话过滤

    @Test
    fun `别的会话的流式输出被判为后台事件`() {
        assertTrue(isBackgroundSessionEvent(CoreEvent.Delta("s2", "x"), "s1"))
        assertTrue(isBackgroundSessionEvent(CoreEvent.Busy("s2"), "s1"))
        assertTrue(isBackgroundSessionEvent(CoreEvent.Idle("s2"), "s1"))
    }

    @Test
    fun `当前会话与无当前会话时不算后台事件`() {
        assertFalse(isBackgroundSessionEvent(CoreEvent.Delta("s1", "x"), "s1"))
        assertFalse(isBackgroundSessionEvent(CoreEvent.Delta("s2", "x"), ""))
        assertFalse(isBackgroundSessionEvent(CoreEvent.Delta("", "x"), "s1"))
    }

    @Test
    fun `切会话本身的事件不被当作后台事件`() {
        assertFalse(isBackgroundSessionEvent(CoreEvent.SessionClaimed("s2", "t"), "s1"))
    }

    @Test
    fun `等待阶段文案在 Busy 时出现并在首段响应到达或结束时清除`() {
        val busy = ChatUiState(currentSessionId = "s1").foldBusy("s1")
        assertTrue(busy.running)
        assertTrue(busy.pendingStage.isNotBlank())

        val streamed = busy.foldAssistantText("你", newId, 1L)
        assertEquals("", streamed.pendingStage)

        val viaThinking = busy.foldThinking("想", newId, 1L)
        assertEquals("", viaThinking.pendingStage)

        val viaTool = busy.foldToolStart(tool("t1"), newId, 1L)
        assertEquals("", viaTool.pendingStage)

        val idled = busy.foldIdle("s1", showPlan = false)
        assertEquals("", idled.pendingStage)
    }

    // 多会话并发与状态隔离

    @Test
    fun `后台会话报错和警告被识别为后台事件且不杀死前台运行态`() {
        assertTrue(isBackgroundSessionEvent(CoreEvent.Failure("boom", sessionId = "s2"), "s1"))
        assertTrue(isBackgroundSessionEvent(CoreEvent.Warning("rate limit", sessionId = "s2"), "s1"))
        assertFalse(isBackgroundSessionEvent(CoreEvent.Failure("boom", sessionId = "s1"), "s1"))
        assertFalse(isBackgroundSessionEvent(CoreEvent.Failure("global", sessionId = ""), "s1"))

        val state = ChatUiState(
            currentSessionId = "s1",
            running = true,
            sessions = listOf(
                SessionItem("s1", "A", 1L, busy = true),
                SessionItem("s2", "B", 2L, busy = true),
            ),
        )
        val after = state.foldFailure(Banner("s1 fail", isError = true), sessionId = "s1")
        assertFalse(after.running)
        assertFalse(after.sessions.first { it.id == "s1" }.busy)
        assertTrue(after.sessions.first { it.id == "s2" }.busy)
    }

    @Test
    fun `session 广播认领守卫仅允许当前会话或显式新建切转`() {
        assertFalse(shouldClaimSession(eventSessionId = "s2", currentSessionId = "s1", awaitingNewSession = false))
        assertTrue(shouldClaimSession(eventSessionId = "s2", currentSessionId = "s1", awaitingNewSession = true))
        assertTrue(shouldClaimSession(eventSessionId = "s1", currentSessionId = "s1", awaitingNewSession = false))
        assertTrue(shouldClaimSession(eventSessionId = "s2", currentSessionId = "", awaitingNewSession = false))
        assertFalse(shouldClaimSession(eventSessionId = "", currentSessionId = "s1", awaitingNewSession = true))
    }

    @Test
    fun `history 守卫过滤迟到的旧会话历史回放`() {
        assertTrue(shouldAcceptHistory(eventSessionId = "s2", currentSessionId = "s1", awaitingHistoryFor = "s2"))
        assertFalse(shouldAcceptHistory(eventSessionId = "s1", currentSessionId = "s1", awaitingHistoryFor = "s2"))
        assertTrue(shouldAcceptHistory(eventSessionId = "s1", currentSessionId = "s1", awaitingHistoryFor = null))
        assertFalse(shouldAcceptHistory(eventSessionId = "s2", currentSessionId = "s1", awaitingHistoryFor = null))
        assertTrue(shouldAcceptHistory(eventSessionId = "s2", currentSessionId = "", awaitingHistoryFor = null))
    }

    @Test
    fun `mergeRunningSessions 同步后端运行态并清理过期 busy 标记`() {
        val sessions = listOf(
            SessionItem("s1", "A", 1L, busy = true),
            SessionItem("s2", "B", 2L, busy = false),
            SessionItem("s3", "C", 3L, busy = true),
        )
        val merged = mergeRunningSessions(sessions, setOf("s2"))
        assertFalse(merged.first { it.id == "s1" }.busy)
        assertTrue(merged.first { it.id == "s2" }.busy)
        assertFalse(merged.first { it.id == "s3" }.busy)
    }

    @Test
    fun `后台会话流式缓冲在切回后无缝并入历史且不丢内容`() {
        var inFlight: ChatMessage? = null
        inFlight = foldInFlightEvent(inFlight, CoreEvent.Thinking("s2", "思考中"), newId, 10L)
        inFlight = foldInFlightEvent(inFlight, CoreEvent.ToolStart("s2", "t1", "bash", "ls"), newId, 11L)
        inFlight = foldInFlightEvent(
            inFlight,
            CoreEvent.ToolEnd("s2", "t1", "done", failed = false, diffAdded = 2),
            newId,
            12L,
        )
        inFlight = foldInFlightEvent(inFlight, CoreEvent.Delta("s2", "部分回复"), newId, 13L)

        assertNotNull(inFlight)
        assertEquals("思考中", inFlight!!.thinking)
        assertEquals("部分回复", inFlight.text)
        assertEquals(ToolState.Ok, inFlight.tools.single().state)

        val history = listOf(ChatMessage(id = "u1", role = MsgRole.User, text = "你好"))
        val merged = mergeInFlightMessage(history, inFlight)
        assertEquals(2, merged.size)
        assertEquals("部分回复", merged.last().text)
        assertTrue(merged.last().streaming)

        // 若历史末尾已经落盘了相同正文与工具调用，避免重复叠加。
        val alreadyPersisted = listOf(
            ChatMessage(id = "u1", role = MsgRole.User, text = "你好"),
            ChatMessage(
                id = "a1",
                role = MsgRole.Assistant,
                text = "部分回复",
                tools = listOf(tool("t1", ToolState.Ok)),
            ),
        )
        assertEquals(2, mergeInFlightMessage(alreadyPersisted, inFlight).size)
    }

    @Test
    fun `会话与项目置顶按 pinnedAt 倒序置前且不破坏未置顶原序`() {
        val sessions = listOf(
            SessionItem("s-b-1", "B1", 500L, workspace = "/proj/b", workspaceName = "B"),
            SessionItem("s-a-1", "A1", 400L, workspace = "/proj/a", workspaceName = "A", workspacePinnedAt = 100L),
            SessionItem(
                "s-a-2",
                "A2",
                100L,
                workspace = "/proj/a",
                workspaceName = "A",
                pinnedAt = 900L,
                workspacePinnedAt = 100L,
            ),
            SessionItem(
                "s-c-1",
                "C1",
                200L,
                workspace = "/proj/c",
                workspaceName = "C",
                pinnedAt = 300L,
                workspacePinnedAt = 800L,
            ),
        )
        val st = ChatUiState(currentSessionId = "s-b-1").applySessions(sessions)
        assertEquals(listOf("s-a-2", "s-c-1", "s-b-1", "s-a-1"), st.sessions.map { it.id })
        assertEquals(listOf("/proj/c", "/proj/a", "/proj/b"), st.projects.map { it.workspace })
        assertTrue(st.projects.first { it.workspace == "/proj/c" }.pinned)
        org.junit.Assert.assertFalse(st.projects.first { it.workspace == "/proj/b" }.pinned)

        // 新建未落库空会话在已置顶项目内时继承项目置顶标记，避免短暂闪烁取消置顶。
        val claimed = st.copy(currentWorkspace = "/proj/c", currentWorkspaceName = "C")
            .foldSessionClaimed("s-c-new", "", now = 600L)
        assertEquals(800L, claimed.sessions.first { it.id == "s-c-new" }.workspacePinnedAt)
    }

    // 流式增量合帧（P-071）

    @Test
    fun `合帧只合并相邻同类的增量且顺序不变`() {
        val batch = listOf(
            CoreEvent.Delta("s1", "你"),
            CoreEvent.Thinking("s1", "想"),
            CoreEvent.Thinking("s1", "再想"),
            CoreEvent.Delta("s1", "好"),
            CoreEvent.Delta("s1", "吗"),
        )
        val merged = mergeStreamBatch(batch)
        assertEquals(3, merged.size)
        assertEquals("你", (merged[0] as CoreEvent.Delta).text)
        assertEquals("想再想", (merged[1] as CoreEvent.Thinking).text)
        assertEquals("好吗", (merged[2] as CoreEvent.Delta).text)
    }

    @Test
    fun `合帧后的折叠结果与逐帧折叠完全一致`() {
        val raw = listOf(
            CoreEvent.Thinking("s1", "想"),
            CoreEvent.ToolStart("s1", "t1", "bash", "{}"),
            CoreEvent.Thinking("s1", "一想"),
            CoreEvent.ToolEnd("s1", "t1", "out", failed = false),
            CoreEvent.Delta("s1", "答"),
            CoreEvent.Delta("s1", "案"),
        )
        var oneByOne: ChatMessage? = null
        var batched: ChatMessage? = null
        for (e in raw) oneByOne = foldInFlightEvent(oneByOne, e, { "m-1" }, 1L)
        for (e in mergeStreamBatch(raw)) batched = foldInFlightEvent(batched, e, { "m-1" }, 1L)
        assertEquals(oneByOne, batched)
    }

    @Test
    fun `合帧对非流式事件原样透传`() {
        val busy = CoreEvent.Busy("s1")
        val idle = CoreEvent.Idle("s1")
        assertEquals(listOf(busy, idle), mergeStreamBatch(listOf(busy, idle)))
    }

    @Test
    fun `合帧对空批次返回空`() {
        assertTrue(mergeStreamBatch(emptyList()).isEmpty())
    }
}
