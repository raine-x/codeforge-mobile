package com.hxy.codeforge.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 校验多会话并发相关的下行 WS 帧解析：
 * ready.running_sessions / config.work_dir、error/warn 保留原 session_id、replay_gap/replay_done。
 */
class CoreFramesConcurrencyTest {

    private var seq = 0
    private val nextId: () -> String = { "h-${++seq}" }

    @Test
    fun `ready 帧解析 running_sessions 与 config work_dir`() {
        val raw = JSONObject(
            """
            {
              "type": "ready",
              "sessions": [
                {"id": "s1", "title": "A", "updated_at": 100, "workspace": "/proj/a"},
                {"id": "s2", "title": "B", "updated_at": 200, "workspace": "/proj/b"}
              ],
              "tools": ["read_file"],
              "running_sessions": ["s2"],
              "config": {"display_name": "DeepSeek", "work_dir": "/proj/a"}
            }
            """.trimIndent(),
        )
        val ev = CoreFrames.parse(raw, currentSession = "", nextHistoryId = nextId) as CoreEvent.Ready
        assertEquals(setOf("s2"), ev.runningSessions)
        assertEquals("/proj/a", ev.workspace)
        assertEquals("DeepSeek", ev.model)
        assertEquals(2, ev.sessions.size)
    }

    @Test
    fun `error 与 warn 帧保留原始 session_id 不回退 currentSession`() {
        val bgErr = CoreFrames.parse(
            JSONObject("""{"type":"error","session_id":"s2","error":"后端超时"}"""),
            currentSession = "s1",
            nextHistoryId = nextId,
        ) as CoreEvent.Failure
        assertEquals("s2", bgErr.sessionId)
        assertEquals("后端超时", bgErr.message)

        val globalErr = CoreFrames.parse(
            JSONObject("""{"type":"error","error":"全局错误"}"""),
            currentSession = "s1",
            nextHistoryId = nextId,
        ) as CoreEvent.Failure
        assertEquals("", globalErr.sessionId)

        val bgWarn = CoreFrames.parse(
            JSONObject("""{"type":"warn","session_id":"s2","error":"限流"}"""),
            currentSession = "s1",
            nextHistoryId = nextId,
        ) as CoreEvent.Warning
        assertEquals("s2", bgWarn.sessionId)
    }

    @Test
    fun `replay_gap 与 replay_done 帧准确解析序号与会话`() {
        val gap = CoreFrames.parse(
            JSONObject("""{"type":"replay_gap","session_id":"s2","latest_seq":42}"""),
            currentSession = "s1",
            nextHistoryId = nextId,
        ) as CoreEvent.ReplayGap
        assertEquals("s2", gap.sessionId)
        assertEquals(42L, gap.latestSeq)

        val done = CoreFrames.parse(
            JSONObject("""{"type":"replay_done","session_id":"s2","latest_seq":42}"""),
            currentSession = "s1",
            nextHistoryId = nextId,
        ) as CoreEvent.ReplayDone
        assertEquals("s2", done.sessionId)
        assertEquals(42L, done.latestSeq)
        assertTrue(CoreFrames.knownTypes.containsAll(setOf("replay_gap", "replay_done")))
    }

    @Test
    fun `sessions 与 ready 帧准确解析 pinned_at 与 workspace_pinned_at`() {
        val raw = JSONObject(
            """
            {
              "type": "sessions",
              "items": [
                {
                  "id": "s-pinned",
                  "title": "Pinned Task",
                  "updated_at": 100,
                  "workspace": "/proj/a",
                  "workspace_name": "ProjA",
                  "pinned_at": 1700000005000,
                  "workspace_pinned_at": 1700000001000
                },
                {
                  "id": "s-normal",
                  "title": "Normal Task",
                  "updated_at": 200,
                  "workspace": "/proj/b"
                }
              ]
            }
            """.trimIndent(),
        )
        val ev = CoreFrames.parse(raw, currentSession = "s-normal", nextHistoryId = nextId) as CoreEvent.Sessions
        assertEquals(2, ev.items.size)
        val pinned = ev.items[0]
        assertTrue(pinned.pinned)
        assertEquals(1700000005000L, pinned.pinnedAt)
        assertEquals(1700000001000L, pinned.workspacePinnedAt)

        val normal = ev.items[1]
        org.junit.Assert.assertFalse(normal.pinned)
        assertEquals(0L, normal.pinnedAt)
        assertEquals(0L, normal.workspacePinnedAt)
    }
}
