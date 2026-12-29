package com.hxy.codeforge.model

import kotlin.math.roundToInt

/** 消息角色；Notice 为客户端合成的流程提示行（重试/压缩/回滚等）。 */
enum class MsgRole { User, Assistant, Notice }

enum class NoticeKind { Info, Retry, Compress, Rewind, Steer, Warn }

/** 工具调用状态；[Interrupted] 表示回合结束时仍未返回结果的调用（后续若到达会按 id 覆盖）。 */
enum class ToolState { Running, Ok, Failed, Interrupted }

data class ToolCall(
    val id: String,
    val name: String,
    val input: String,
    val output: String? = null,
    val state: ToolState = ToolState.Running,
    val diffAdded: Int = 0,
    val diffRemoved: Int = 0,
    val diff: String? = null,
)

/** 按实际发生顺序排列的对话流片段，避免工具卡一律前置遮挡正文。 */
sealed interface MessageSegment {
    data class Thinking(val text: String) : MessageSegment
    data class Tool(val call: ToolCall) : MessageSegment
    data class Text(val text: String) : MessageSegment
}

data class ChatMessage(
    val id: String,
    val role: MsgRole,
    val text: String,
    val thinking: String? = null,
    val tools: List<ToolCall> = emptyList(),
    val streaming: Boolean = false,
    val isError: Boolean = false,
    val isWarn: Boolean = false,
    val time: Long = 0L,
    val kind: NoticeKind? = null,
    /** 为 true 时按等宽纯文本原样展示源码，不交由富文本渲染。 */
    val verbatim: Boolean = false,
    val attachments: List<String> = emptyList(),
    val segments: List<MessageSegment> = emptyList(),
)

data class SessionItem(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val busy: Boolean = false,
    val workspace: String = "",
    val workspaceName: String = "",
    val archived: Boolean = false,
    /** 会话置顶时间戳（Unix 毫秒，0 表示未置顶）。 */
    val pinnedAt: Long = 0L,
    /** 所属项目分组置顶时间戳（Unix 毫秒，0 表示未置顶）。 */
    val workspacePinnedAt: Long = 0L,
    /** 会话级绑定的模型 id（空串 = 跟随全局默认模型）。 */
    val modelId: String = "",
) {
    val pinned: Boolean get() = pinnedAt > 0L
}

/** 侧栏项目聚合视图（按会话 [workspace] 分组生成）。 */
data class ProjectItem(
    val workspace: String,
    val name: String,
    val sessionCount: Int = 0,
    val busy: Boolean = false,
    val archived: Boolean = false,
    /** 项目置顶时间戳（Unix 毫秒，0 表示未置顶）。 */
    val pinnedAt: Long = 0L,
) {
    val pinned: Boolean get() = pinnedAt > 0L
}

data class TreeEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long = 0,
)

data class ActionPanelState(
    val title: String = "计划书已生成",
    val content: String,
)

enum class TodoStatus { Pending, InProgress, Completed, Cancelled }

data class TodoItem(
    val content: String,
    val status: TodoStatus,
    val priority: Int = 0,
    val sort: Int = 0,
)

data class SubagentTask(
    val id: String,
    val mode: String,
    val status: String,
    val detail: String = "",
    val summary: String = "",
)

/** 上下文占用展示级别（只由内核下发的 percent 与 over_budget 判定）。 */
enum class ContextSeverity { Normal, Warn, Danger }

/**
 * 上下文占用展示层换算：直接用内核 `context` 帧下发的 percent，
 * 不再拿本地 used/window 换算（口径归服务端，避免与内核漂移）。
 */
internal fun contextDisplayFraction(percent: Float?): Float {
    if (percent == null || percent.isNaN() || percent <= 0f) return 0f
    return (percent / 100f).coerceIn(0f, 1f)
}

/** 展示用百分比取整；缺失/非法按 0，超 100% 照实显示（条宽另外封顶）。 */
internal fun contextDisplayPercent(percent: Float?): Int {
    if (percent == null || percent.isNaN() || percent <= 0f) return 0
    return percent.roundToInt()
}

/** 颜色阈值与网页端一致：>= 70% 警告，>= 90% 或越过压缩线危险。 */
internal fun contextSeverity(percent: Float?, overBudget: Boolean = false): ContextSeverity {
    if (percent == null || percent.isNaN()) {
        return if (overBudget) ContextSeverity.Danger else ContextSeverity.Normal
    }
    return when {
        overBudget || percent >= 90f -> ContextSeverity.Danger
        percent >= 70f -> ContextSeverity.Warn
        else -> ContextSeverity.Normal
    }
}

data class ContextUsage(
    val used: Long,
    val budget: Long,
    val percent: Float,
    val model: String = "",
    val overBudget: Boolean = false,
    /** 输入上下文窗口（0 表示模型库未声明，内核将按默认预算 120K 估算）。 */
    val window: Long = 0,
    val compressed: Boolean = false,
) {
    /** 环宽/条宽占比：直接用内核 percent，展示层封顶 0..1。 */
    val displayFraction: Float get() = contextDisplayFraction(percent)

    /** 展示层取整后的百分比（超 100% 照实显示）。 */
    val displayPercent: Int get() = contextDisplayPercent(percent)

    /** 展示层颜色级别。 */
    val severity: ContextSeverity get() = contextSeverity(percent, overBudget)
}

data class KernelConfigSummary(
    val model: String,
    val displayName: String,
    /** 内核 `llm.provider` 为协议族（anthropic | openai），非供应商 id（P-045）。 */
    val provider: String,
    val maxTokens: Int,
    val temperature: Double,
    val retryMaxAttempts: Int,
    val retryMode: String,
    val retryIntervalSec: Int,
    val maxSteps: Int,
    val permMode: String,
    val workDir: String,
    val apiKeySet: Boolean,
    val modelInLibrary: Boolean = true,
    val tools: List<String> = emptyList(),
)

data class SubagentPolicy(
    val enabled: Boolean,
    val maxConcurrent: Int,
    val maxSteps: Int,
    val allowWrite: Boolean,
    val allowDelete: Boolean,
    val allowMemory: Boolean,
)

data class ApprovalCard(
    val id: String,
    val tool: String,
    val action: String,
    val reason: String,
    val detail: String,
    val diff: String? = null,
    val subagentId: String? = null,
)

enum class PermissionMode(val label: String) {
    ReadOnly("只读"),
    Ask("请求"),
    Auto("自主"),
}

data class CheckpointStep(
    val step: Int,
    val files: Int,
    val at: Long,
    val sample: String = "",
)

data class EditableUserMessage(
    val back: Int,
    val text: String,
)

data class GoalStatus(
    val goal: String = "",
    val round: Int = 0,
    val maxRounds: Int = 0,
    val verdict: String = "",
    val findings: String = "",
    val step: Int = 0,
    val open: Boolean = false,
    val exhausted: Boolean = false,
)

/**
 * 模型库条目（`/api/models/list`）。
 * [vision] / [video] 为三态：null 表示未声明（乐观放行），false 表示明确不支持。
 */
data class LibraryModel(
    val id: String,
    val name: String,
    val provider: String = "",
    val providerName: String = "",
    val ctxIn: Int = 0,
    val ctxOut: Int = 0,
    val vision: Boolean? = null,
    val video: Boolean? = null,
    val rpm: Int = 0,
    val keySource: String = "",
    val keyName: String = "",
    val keySet: Boolean = false,
    val baseUrl: String = "",
    val protocol: String = "",
)

data class SkillInfo(
    val slug: String,
    val name: String,
    val description: String = "",
    val triggers: List<String> = emptyList(),
    val enabled: Boolean = true,
    /** 技能所属层级（workspace / global / compat / builtin）；只有 workspace 与 global 可改可删。 */
    val scope: String = "",
    /** 技能目录绝对路径（内核下发）。 */
    val path: String = "",
    /** SKILL.md 正文（不含 frontmatter）。编辑保存时必须原样带回，否则会把技能内容清空。 */
    val body: String = "",
)

data class BuiltinPluginInfo(
    val id: String,
    val name: String,
    val purpose: String = "",
    val whenToUse: String = "",
    val enabled: Boolean = false,
    val triggers: List<String> = emptyList(),
    /** 授权重构子开关；null 表示不支持或旧内核未下发（P-031）。 */
    val allowModify: Boolean? = null,
)

/** 后台任务快照；[output] 为最近 128KiB 尾部输出。 */
data class BackgroundTask(
    val id: String,
    val label: String,
    val command: String,
    val cwd: String = "",
    val status: String = "running",
    val exitCode: Int = 0,
    val startedAt: Long = 0L,
    val endedAt: Long = 0L,
    val output: String = "",
)