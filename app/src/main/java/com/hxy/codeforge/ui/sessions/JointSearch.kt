package com.hxy.codeforge.ui.sessions

import com.hxy.codeforge.model.SessionItem

/**
 * 「会话 + 对话」联合搜索的纯数据与合并逻辑（可纯 JVM 单测）。
 *
 * 为什么把本地标题过滤与内核 /api/search 合并成一份结果：
 * 内核索引只覆盖已落盘的会话，新建不久/尚未索引的会话在标题里明明能搜到却召不回来；
 * 反过来只看本地标题又搜不到历史对话正文。两者按会话 id 去重后统一成「会话 / 对话内容 / 其他」三段。
 */
internal data class JointSearchHit(
    val kind: String,
    val id: String,
    val title: String = "",
    val subtitle: String = "",
    val snippet: String = "",
    val workspace: String = "",
    val workspaceName: String = "",
    val sessionId: String = "",
    val archived: Boolean = false,
    val enabled: Boolean? = null,
)

internal data class JointSearchResult(
    val sessions: List<JointSearchHit> = emptyList(),
    val messages: List<JointSearchHit> = emptyList(),
    val others: List<JointSearchHit> = emptyList(),
) {
    val total: Int get() = sessions.size + messages.size + others.size
    val isEmpty: Boolean get() = total == 0
}

/**
 * 合并本地会话标题命中与内核命中。
 *
 * 排序约定：
 * - 会话：本地标题命中在前（不依赖内核索引），内核额外召回的会话在后；
 * - 对话内容：保持内核返回顺序（内核已按相关度排序）；
 * - 其他（项目/文件/技能/记忆）：保持内核顺序。
 */
internal fun buildJointSearch(
    localSessions: List<SessionItem>,
    query: String,
    kernelHits: List<JointSearchHit>,
): JointSearchResult {
    val q = query.trim()
    if (q.isEmpty()) return JointSearchResult()

    val kernelSessions = kernelHits.filter { it.kind == "session" }
    val messages = kernelHits.filter { it.kind == "message" }
    val others = kernelHits.filter { it.kind != "session" && it.kind != "message" }

    val seenSessions = HashSet<String>()
    val sessions = ArrayList<JointSearchHit>()
    localSessions.asSequence()
        .filterNot { it.archived }
        .filter { it.title.contains(q, ignoreCase = true) }
        .forEach { s ->
            if (seenSessions.add(s.id)) {
                sessions += JointSearchHit(
                    kind = "session",
                    id = s.id,
                    title = s.title,
                    subtitle = s.workspaceName,
                    workspace = s.workspace,
                    workspaceName = s.workspaceName,
                    sessionId = s.id,
                )
            }
        }
    kernelSessions.forEach { hit ->
        val sid = hit.sessionId.ifBlank { hit.id }
        if (seenSessions.add(sid)) {
            sessions += hit.copy(sessionId = sid)
        }
    }
    return JointSearchResult(sessions = sessions, messages = messages, others = others)
}
