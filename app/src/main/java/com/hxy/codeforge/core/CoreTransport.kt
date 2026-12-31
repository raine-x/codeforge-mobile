package com.hxy.codeforge.core

import com.hxy.codeforge.model.ApprovalCard
import com.hxy.codeforge.model.ChatMessage
import com.hxy.codeforge.model.ContextUsage
import com.hxy.codeforge.model.NoticeKind
import com.hxy.codeforge.model.SessionItem
import com.hxy.codeforge.model.SubagentTask
import com.hxy.codeforge.model.TodoItem
import kotlinx.coroutines.flow.SharedFlow

/** 上下文压缩提示文案；内核仅在压缩完成后推 `compress` 帧，开始态由客户端补充。 */
const val NOTICE_COMPRESS_START = "正在压缩上下文…"
const val NOTICE_COMPRESS_DONE = "上下文已压缩"

/** 内核传输层输出的强类型领域事件。 */
sealed interface CoreEvent {
    data class Ready(
        val sessions: List<SessionItem> = emptyList(),
        val tools: List<String> = emptyList(),
        val model: String = "",
        val runningSessions: Set<String> = emptySet(),
        val workspace: String = "",
    ) : CoreEvent

    /** 传输层连通性事件，与携带业务负载的 [Ready] 帧分离。 */
    data class Link(
        val connected: Boolean,
        val attempt: Int = 0,
        val retryInMs: Long = 0,
    ) : CoreEvent

    data class SessionClaimed(val sessionId: String, val title: String = "") : CoreEvent
    data class Sessions(val items: List<SessionItem>) : CoreEvent
    data class History(val sessionId: String, val title: String, val messages: List<ChatMessage>) : CoreEvent
    data class Busy(val sessionId: String) : CoreEvent
    data class Idle(val sessionId: String) : CoreEvent
    data class Delta(val sessionId: String, val text: String) : CoreEvent
    data class Thinking(val sessionId: String, val text: String) : CoreEvent
    data class ToolStart(val sessionId: String, val toolCallId: String, val name: String, val input: String) : CoreEvent

    data class ToolEnd(
        val sessionId: String,
        val toolCallId: String,
        val output: String,
        val failed: Boolean,
        val diffAdded: Int = 0,
        val diffRemoved: Int = 0,
        val diff: String? = null,
    ) : CoreEvent

    data class ApprovalRequested(val sessionId: String, val card: ApprovalCard) : CoreEvent
    data class ApprovalResolved(val approvalId: String) : CoreEvent

    /** 审批超时通知，需与用户主动拒绝区分。 */
    data class ApprovalTimedOut(
        val approvalId: String,
        val sessionId: String,
        val message: String,
    ) : CoreEvent

    data class Goal(val status: com.hxy.codeforge.model.GoalStatus) : CoreEvent

    data class NoticeEvent(
        val sessionId: String?,
        val kind: NoticeKind,
        val text: String,
    ) : CoreEvent

    data class Todos(val sessionId: String, val items: List<TodoItem>) : CoreEvent
    data class ContextUpdate(val sessionId: String, val usage: ContextUsage) : CoreEvent
    data class SubagentUpdate(val sessionId: String, val task: SubagentTask) : CoreEvent

    /** 历史截断信号，清理当前流态并等待新 history 快照。 */
    data class StreamReset(val sessionId: String) : CoreEvent

    data class Failure(val message: String, val sessionId: String = "") : CoreEvent
    data class Warning(val message: String, val sessionId: String = "") : CoreEvent

    /** 断线重连后服务端事件缓冲不足以连续补放，提示客户端回退 load_session 拉全量快照。 */
    data class ReplayGap(val sessionId: String, val latestSeq: Long = 0L) : CoreEvent

    /** 断线重连补放结束信号。 */
    data class ReplayDone(val sessionId: String, val latestSeq: Long = 0L) : CoreEvent

    data class Checkpoints(
        val sessionId: String,
        val steps: List<com.hxy.codeforge.model.CheckpointStep> = emptyList(),
        val editables: List<com.hxy.codeforge.model.EditableUserMessage> = emptyList(),
        val resumeBack: Int = -1,
    ) : CoreEvent

    /** 后台任务状态变更信号；收到后按需拉取 `/api/tasks` 获取完整输出。 */
    data class TaskChanged(
        val id: String,
        val status: String,
        val exitCode: Int = 0,
    ) : CoreEvent

    /**
     * 被打断 / 被新任务取代的那一轮收尾（内核 `work_done` 帧）。
     *
     * 语义要点：**只交耗时，不动运行态** —— 内核随后会发 `idle` 清掉新任务的忙状态，
     * 这里若把它当「一轮结束」处理，会把正在跑的新一轮误判成结束。
     */
    data class WorkDone(
        val sessionId: String,
        val workedMs: Long = 0L,
        val startedAt: Long = 0L,
        val interrupted: Boolean = false,
    ) : CoreEvent

    /** 本轮用户输入已入内核历史（内核 `user` 帧）；不是新内容，界面别再画一条气泡。 */
    data class UserInput(val sessionId: String, val text: String = "") : CoreEvent

}

/**
 * 单轮上行消息的可选参数（内核 API.md 3.1 `user_message`）。
 *
 * - [thinking]：思考档位（如 `high`）。空串 = **不下发**，沿用内核当前档位。
 * - [modelId]：单轮临时模型覆盖。空串 = **不下发**，跟随会话 / 全局默认模型。
 * - [phoneTools]：手机操控工具白名单。`null` = **不下发该字段**（内核按需自动提供入口）；
 *   空列表 = 显式下发空数组（内核语义是「隐藏全部手机工具」）。两者语义不同，不可混用。
 */
data class MessageOptions(
    val thinking: String = "",
    val modelId: String = "",
    val phoneTools: List<String>? = null,
)

/** 内核通信传输抽象。 */
interface CoreTransport {

    val events: SharedFlow<CoreEvent>

    /** 当前底层 WebSocket 是否已处于打开连通态（用于 Activity 重建复用进程级传输时立即对齐 UI 状态）。 */
    val isConnected: Boolean get() = false

    fun connect()
    fun disconnect()
    fun shutdown() = disconnect()

    /**
     * 发送用户消息；[attachments] 为相对工作区路径（如 `attachments/xxx`）。
     *
     * [options] 携带单轮可选字段（思考档位 / 临时模型 / 手机工具白名单），见 [MessageOptions]。
     */
    fun sendMessage(
        text: String,
        attachments: List<String> = emptyList(),
        options: MessageOptions = MessageOptions(),
    )

    /** 向显式指定的 [sessionId] 发送用户消息，不依赖共享可变的 currentSession，防止并发切会话串台。 */
    fun sendMessageTo(
        sessionId: String,
        text: String,
        attachments: List<String> = emptyList(),
        options: MessageOptions = MessageOptions(),
    ): Boolean {
        if (sessionId.isNotBlank()) setCurrentSession(sessionId)
        sendMessage(text, attachments, options)
        return true
    }

    /** 断线重连后按 [lastSeq] 向内核请求补放该会话遗漏的事件帧。 */
    fun replay(sessionId: String, lastSeq: Long) {}

    /** 查询本地已收到的该会话最大 event_seq（0 表示尚无记录）。 */
    fun lastSeqFor(sessionId: String): Long = 0L

    /** 运行中追加指令并入当前上下文。 */
    fun steer(text: String)

    /** 重新生成：内核 regenerate 与 user_message 共用 `thinking` 字段；空串 = 不下发（会退回模型默认思考档）。 */
    fun regenerate(thinking: String = "")
    fun sendVisibility(hidden: Boolean) {}
    fun pullContext() {}
    fun pullTodos() {}
    fun cancel()
    fun decideApproval(approvalId: String, allow: Boolean)
    fun listSessions()
    fun loadSession(sessionId: String)

    /** 同步传输层记录的当前会话 id，确保上行帧携带正确的 `session_id` 而非触发服务端建新会话。 */
    fun setCurrentSession(sessionId: String) {}

    fun editUserMessage(text: String, back: Int, rollbackFiles: Boolean = true, thinking: String = "") {}
    fun continueTurn(thinking: String = "") {}
    fun retry(back: Int, rollbackFiles: Boolean = true, thinking: String = "") {}
    fun rewindFiles(toStep: Int) {}
    fun pullCheckpoints() {}
    fun newSession(): Boolean
}
