package com.hxy.codeforge.ui

import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hxy.codeforge.AppVisibility
import com.hxy.codeforge.core.BuiltinSkills
import com.hxy.codeforge.core.CoreEvent
import com.hxy.codeforge.core.CoreService
import com.hxy.codeforge.core.CoreTransport
import com.hxy.codeforge.core.EnvKit
import com.hxy.codeforge.core.KernelApi
import com.hxy.codeforge.core.KernelState
import com.hxy.codeforge.core.LiveTransport
import com.hxy.codeforge.core.MessageOptions
import com.hxy.codeforge.core.ModelPresets
import com.hxy.codeforge.core.NOTICE_COMPRESS_DONE
import com.hxy.codeforge.core.NOTICE_COMPRESS_START
import com.hxy.codeforge.core.PluginInstaller
import com.hxy.codeforge.core.PluginSkills
import com.hxy.codeforge.core.effectiveThinkingWire
import com.hxy.codeforge.core.resolveThinkingWire
import com.hxy.codeforge.netinspect.NetCaptureService
import com.hxy.codeforge.netinspect.NetTrafficStore
import com.hxy.codeforge.netinspect.TrafficSkillDeployer
import com.hxy.codeforge.phone.PhoneAppSkillStore
import com.hxy.codeforge.phone.PhoneControlPrefs
import com.hxy.codeforge.phone.PhoneObservationService
import com.hxy.codeforge.phone.PhoneQuickCommands
import com.hxy.codeforge.phone.PhoneRoutineStore
import com.hxy.codeforge.phone.PhoneRuntime
import com.hxy.codeforge.phone.PhoneSkillDeployer
import com.hxy.codeforge.phone.PhoneTaskController
import com.hxy.codeforge.phone.PhoneTaskStatus
import com.hxy.codeforge.phone.PhoneToolDispatcher
import com.hxy.codeforge.phone.VisionModelConfig
import org.json.JSONArray
import org.json.JSONObject
import com.hxy.codeforge.model.BuiltinPluginInfo
import com.hxy.codeforge.model.InstallVersionRelation
import com.hxy.codeforge.model.InstalledPlugin
import com.hxy.codeforge.model.KernelConfigSummary
import com.hxy.codeforge.model.LibraryModel
import com.hxy.codeforge.model.PendingPluginInstall
import com.hxy.codeforge.model.SkillInfo
import com.hxy.codeforge.model.SubagentPolicy
import com.hxy.codeforge.model.ApprovalCard
import com.hxy.codeforge.model.ActionPanelState
import com.hxy.codeforge.ui.browser.ElementInsert
import com.hxy.codeforge.ui.browser.PickedElement
import com.hxy.codeforge.ui.chat.ThinkingLevel
import com.hxy.codeforge.model.BackgroundTask
import com.hxy.codeforge.model.ChatMessage
import com.hxy.codeforge.model.ContextUsage
import com.hxy.codeforge.model.MessageSegment
import com.hxy.codeforge.model.MsgRole
import com.hxy.codeforge.model.NoticeKind
import com.hxy.codeforge.model.PermissionMode
import com.hxy.codeforge.model.ProjectItem
import com.hxy.codeforge.model.SessionItem
import com.hxy.codeforge.model.SubagentTask
import com.hxy.codeforge.model.TodoItem
import com.hxy.codeforge.model.ToolCall
import com.hxy.codeforge.model.ToolState
import com.hxy.codeforge.model.TreeEntry
import com.hxy.codeforge.ui.settings.AppSettings
import com.hxy.codeforge.voice.CloudVoiceEngine
import com.hxy.codeforge.voice.LocalPhraseKws
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.common.trf

/**
 * 流式增量（Delta / Thinking）的合帧窗口。内核对上游每个分片各发一帧，每秒几十上百条；
 * 攒满一个窗口再合并折叠，界面重组降到每秒十几次。60ms 内眼见仍是连续吐字（P-071）。
 */
private const val STREAM_BATCH_WINDOW_MS = 60L

/** 界面全部状态。单一数据源，UI 只读不写。 */
data class ChatUiState(
    val connected: Boolean = false,
    val sessions: List<SessionItem> = emptyList(),
    val currentSessionId: String = "",
    val title: String = "CodeForge",
    val messages: List<ChatMessage> = emptyList(),
    val running: Boolean = false,
    /** 发送后到首段助手输出/工具开始之间的等待阶段文案（如「正在准备会话…」「正在连接模型…」）。 */
    val pendingStage: String = "",
    /** 内核已把转向指令排队（steer_queued）：输入框占位符据此提示，并入/轮次结束即清。 */
    val steerQueued: Boolean = false,
    val approvals: List<ApprovalCard> = emptyList(),
    val permissionMode: PermissionMode = PermissionMode.Ask,
    val banner: Banner? = null,
    /** 任务清单（内核 todo 帧），空列表不渲染面板。 */
    val todos: List<TodoItem> = emptyList(),
    /** 后台脚本任务（GET /api/tasks 拉取；task 帧只做刷新提示），最新在前。 */
    val tasks: List<BackgroundTask> = emptyList(),
    /** 子智能体任务卡（内核 subagent 帧），按 id 增量维护。 */
    val subagents: List<SubagentTask> = emptyList(),
    /** 上下文占用（内核 context 帧），null = 还没收到过。 */
    val contextUsage: ContextUsage? = null,
    /** 目标模式账本（goal 帧），null = 当前会话没有目标模式。 */
    val goal: com.hxy.codeforge.model.GoalStatus? = null,
    /** 当前生效模型名（ready 帧 config.display_name），输入卡模型胶囊展示。 */
    val modelName: String = "",
    /** 模型库（/api/models/list，Ready 后拉取；空 = 内核没提供，弹层回退演示列表）。 */
    val models: List<KernelApi.ModelEntry> = emptyList(),
    /** 供应商名单（/api/providers/list）。 */
    val providers: List<String> = emptyList(),
    /** 思考强度规格（config.thinking）；null = 内核没给，下发时按档位原值兜底。 */
    val thinkingSpec: KernelApi.ThinkingSpec? = null,
    /** 思考强度规格里的档位原值列表（thinkingSpec.steps 的扁平副本）。 */
    val thinkingSteps: List<String> = emptyList(),
    /** 已归档会话（侧栏折叠组，展开时拉取）。 */
    val archivedSessions: List<SessionItem> = emptyList(),
    /** 编辑重发 / 入站分享预填：正文回填输入卡（editBack 空时发送=普通发送）。 */
    val editText: String? = null,
    val editAttachments: List<String> = emptyList(),
    /** 回填请求序号：Composer 以此为触发 key，同一内容两次也要触发。 */
    val editSeq: Long = 0,
    /** 外部分享/批量透传入站文件待处理弹层状态（null = 无待处理分享）。 */
    val incomingShare: IncomingShareState? = null,
    /** 内核 REST 配置摘要（Ready 后拉取，设置页展示；null=内核不可用）。 */
    val kernelConfig: KernelConfigSummary? = null,
    /** 子智能体策略（设置页）。 */
    val subagentPolicy: SubagentPolicy? = null,
    /** 内置插件 @ 补全（token=内核下发的触发词, 显示名, 启用），Ready 后拉取。 */
    val builtinPlugins: List<Triple<String, String, Boolean>> = emptyList(),
    /** 内置插件完整信息（用途/使用场景说明）；[builtinPlugins] 保留给 Composer 的 @ 补全。 */
    val builtinPluginInfos: List<BuiltinPluginInfo> = emptyList(),
    /** MCP 插件开关。 */
    val mcpPlugins: List<com.hxy.codeforge.core.KernelApi.McpPluginInfo> = emptyList(),
    /** 动态插件安装器已落盘的插件（`filesDir/plugins/<id>/install.json`，含纯文本包与可执行包）。 */
    val installedPlugins: List<InstalledPlugin> = emptyList(),
    /** 刚从 SAF 选入、已完成校验等待用户确认安装的 `.cfplugin` 预览态。 */
    val pendingPluginInstall: PendingPluginInstall? = null,
    /** 插件导入/安装/卸载进行中标记。 */
    val pluginBusy: Boolean = false,
    /** 远端插件商店目录快照。 */
    val storeCatalog: com.hxy.codeforge.model.PluginStoreCatalog? = null,
    val storeLoading: Boolean = false,
    val storeError: String? = null,
    val storeDownloadingId: String? = null,
    /** 技能（名称 → 描述），只读展示。 */
    val skills: List<Pair<String, String>> = emptyList(),
    /** 技能完整信息（显示名/触发词/启用态）；[skills] 保留给 Composer 的 @ 补全。 */
    val skillInfos: List<SkillInfo> = emptyList(),
    /** 用户记忆（id → 内容），设置页可增删。 */
    val memories: List<Pair<String, String>> = emptyList(),
    /** 模型库真数据（/api/models/list；空 = 未拉到，弹层回退演示数据）。 */
    val libraryModels: List<com.hxy.codeforge.model.LibraryModel> = emptyList(),
    /** 供应商真数据。 */
    val libraryProviders: List<String> = emptyList(),
    /** 供应商完整信息（设置 → 模型服务 → 供应商管理）。 */
    val providerDetails: List<KernelApi.ProviderInfo> = emptyList(),
    /** 当前会话检查点（回滚菜单数据源）。 */
    val checkpoints: List<com.hxy.codeforge.model.CheckpointStep> = emptyList(),
    /** resume_back：有未跑完的轮次时可挂「继续上一轮」。 */
    val resumeBack: Int = -1,
    /** 编辑重发锚点（距最后一条用户消息偏移；null=普通发送）。 */
    val editBack: Int? = null,
    /** 被编辑的用户消息 id，用于本地立即截断其后的旧消息。 */
    val editMessageId: String? = null,
    /** 可编辑用户消息锚点表（checkpoints.editables）。 */
    val editableAnchors: List<com.hxy.codeforge.model.EditableUserMessage> = emptyList(),
    /** 侧栏项目（由 [sessions] 按 workspace 分组聚合，见 aggregateProjects）。 */
    val projects: List<ProjectItem> = emptyList(),
    /** 当前项目（会话归属的工作区绝对路径；空 = 未选择工作区）。 */
    val currentWorkspace: String = "",
    /** 当前项目显示名（内核 workspace_names，空则界面回落路径末段）。 */
    val currentWorkspaceName: String = "",
    /** 正在切换工作区（侧栏转圈/禁用入口）。 */
    val workspaceSwitching: Boolean = false,
    /** 文件树（GET /api/tree 的当前层）。 */
    val treeEntries: List<TreeEntry> = emptyList(),
    /** 文件树当前目录（绝对路径）。 */
    val treePath: String = "",
    /** 文件树上一级目录（内核算好；空 = 已在根）。 */
    val treeParent: String = "",
    /** 文件树错误（路径不存在 / 无权限，与「空目录」分开）。 */
    val treeError: String? = null,
    /** @plan 回合结束后的计划书操作面板；null = 不显示。 */
    val actionPanel: ActionPanelState? = null,
    /**
     * 已「添加到对话」的页面元素（元素1、元素2……）。
     *
     * 它们挂在输入卡上以 chip 展示，发送时随消息带给内核 —— 内核协议没有
     * 专门承载「页面元素」的字段，所以走的是「文本 + 结构化描述」。
     */
    val attachedElements: List<PickedElement> = emptyList(),
    /**
     * 一次性插入请求：Composer 消费后把 [ElementInsert.ref] 插到输入框。
     *
     * 用 seq 而不是 ref 本身做 key —— 连续两次都是「元素1」时，
     * 只看 ref 会以为没变化，第二次就不会插了。
     */
    val elementInsert: ElementInsert? = null,
)

/**
 * 顶部横幅：区分错误与警告，两者不能长得一样。 */
data class Banner(
    val text: String,
    val isError: Boolean,
    /** 是否给一个「重试」按钮。内核连不上/异常退出时置 true —— 自动重连兜不住时得让用户有手动手段。 */
    val retryable: Boolean = false,
    /** 附件/上传因内核体积限制被拒绝时置 true —— 横幅常驻并附「前往设置」直达文件传输页。 */
    val openFileTransfer: Boolean = false,
)

internal fun isAttachmentLimitError(detail: String): Boolean =
    listOf("413", "too large", "20mib", "20mb", "不能超过", "过大").any {
        detail.contains(it, ignoreCase = true)
    }

internal fun isTrafficMention(text: String): Boolean =
    text.contains("@traffic", ignoreCase = true) ||
        text.contains("@流量分析") ||
        text.contains("@流量只读分析")

internal fun needsTrafficMcp(text: String): Boolean =
    isTrafficMention(text) ||
        text.contains("流量分析") ||
        text.contains("抓包") ||
        text.contains("抓取流量") ||
        text.contains("监测流量")

internal fun requestsContinuousTrafficWatch(text: String): Boolean =
    needsTrafficMcp(text) && (
        text.contains("@traffic:watch", ignoreCase = true) ||
            text.contains("持续监测") ||
            text.contains("持续抓") ||
            text.contains("实时监测") ||
            text.contains("一直监测") ||
            text.contains("监控") ||
            text.contains("监测") ||
            text.contains("后台")
        )

internal fun attachmentLimitBanner(detail: String): Banner = Banner(
    text = trf("上传受限（{0}），请前往「设置 → 文件传输」直接将文件上传至工作区", detail.trim().take(80)),
    isError = true,
    openFileTransfer = true,
)

/**
 * 按注入标记从历史消息中剥离客户端注入段（能力说明与元素布局），仅保留用户原文。
 * 暴露为 internal 以便单测直接覆盖。
 */
internal fun stripInjectedText(text: String): String {
    val i1 = text.indexOf(INJECT_CAPABILITY_MARKER)
    val i2 = text.indexOf(INJECT_ELEMENT_MARKER)
    val idx = listOfNotNull(i1.takeIf { it >= 0 }, i2.takeIf { it >= 0 }).minOrNull()
        ?: return text
    return text.substring(0, idx).trimEnd()
}

/** 将大文件提示插入注入标记之前，确保上行能传递相对路径且回放剥离标记时不误删文件引用。 */
internal fun appendNoteBeforeInjectedMarkers(wireText: String, note: String): String {
    if (note.isBlank()) return wireText
    val i1 = wireText.indexOf(INJECT_CAPABILITY_MARKER)
    val i2 = wireText.indexOf(INJECT_ELEMENT_MARKER)
    val idx = listOfNotNull(i1.takeIf { it >= 0 }, i2.takeIf { it >= 0 }).minOrNull()
        ?: return if (wireText.isBlank()) note else "$wireText\n\n$note"
    val head = wireText.substring(0, idx).trimEnd()
    val tail = wireText.substring(idx)
    val mergedHead = if (head.isEmpty()) note else "$head\n\n$note"
    return "$mergedHead\n\n$tail"
}


/**
 * 聊天页状态持有者：所有内核交互经由 [transport]，事件流折叠为 [ChatUiState]。
 * transport 在 [CoreService] 完成端口握手并进入 Ready 后创建绑定。
 */
class ChatViewModel(app: android.app.Application) : androidx.lifecycle.AndroidViewModel(app) {

    /** 当前绑定的传输来源；决定内核 Ready/Failed 时要不要换绑。 */
    private enum class BoundKind { None, Kernel }

    internal var transport: CoreTransport? = null
    private var eventsJob: Job? = null
    private var boundPort = -1
    private var boundKind = BoundKind.None

    /** 内核 REST 客户端：随内核端口创建/重建。UI 的服务操作都经它。 */
    var api: KernelApi? = null
        private set

    // 冷启动恢复：继承上次打开的会话，进程重建后仍回到「刚才的会话」。
    // currentSessionId 只在内存里的话，后台被回收重启就退回空白新对话。
    internal val _state = MutableStateFlow(ChatUiState(currentSessionId = AppSettings.lastSessionId.value))
    // 冷启动兜底自动加载只做一次（内核重启重连走 Link 分支，见下）
    private var didColdStartLoad = false
    // 正在等待 edit_user_message 触发的 edit→history 权威快照：
    // 紧随 edit 帧到达的那一帧 history 仍处在重跑流开始前的空窗，不能清掉 running 与等待提示。
    private var awaitingEditRerun = false
    // 已知的内核当前工作区根（来自 ready / GET /api/workspace / setWorkspace 成功回调），
    // 用于幂等短路避免同目录重复 POST /api/workspace 撞 409。
    internal var kernelWorkspace: String = ""
    // 当前正在等待的 load_session 目标会话 id：配合 shouldAcceptHistory 防止并发推送的 history 拽走视图。
    internal var awaitingHistoryFor: String? = null
    // 按 sessionId 缓冲后台运行中会话尚未落盘的流式助手消息，切回该会话时无缝还原。
    internal val inFlightBySession = mutableMapOf<String, ChatMessage>()
    // 当前会话的流式增量合帧窗口：先攒在这里，定时或遇顺序屏障时由 flushStreamBatch 合并折叠
    private val pendingStream = ArrayList<CoreEvent>(16)
    private var streamFlushJob: Job? = null
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private val seq = AtomicInteger(0)

    /**
     * 本轮是否由 @plan 触发（用户在消息里点名计划书）。
     * 只有为 true 时，本轮 idle 才会把最后一条助手正文装进 actionPanel ——
     * 普通回合弹面板是打扰。
     */
    private var planPending = false

    /** 用户消息里点名计划书的触发词；`\b` 避免把 "xx@plane.com" 之类算进来。 */
    private val planMention = Regex("""@plan\b""", RegexOption.IGNORE_CASE)

    /**
     * 待发送的一条消息。附件此时是**本地暂存绝对路径**（[EnvKit.outboxDir]），
     * 真正的落点要等会话/工作区就绪后由 `/api/upload_file` 决定。
     */
    internal data class PendingSend(
        val text: String,
        val attachments: List<String>,
        val bubbleText: String,
        val targetSessionId: String = "",
        /** 是否 @phone 手机操控回合（默认关闭思考的判据）。 */
        val phoneTurn: Boolean = false,
        /** 发送瞬间已在本地执行的确定性指令备注（非空时拼进上行文本，让模型只核验不重复执行）。 */
        val localNote: String = "",
    )

    /**
     * 元素序号。
     *
     * 自增，不回收 —— 「元素1」这个编号一旦在对话里出现过，后面就不能再
     * 复用同一个号，否则历史里两处「元素1」指向不同东西。
     */
    internal var elementSeq = 0L

    /** 插入请求的序号（[ElementInsert.seq]）。 */
    internal var insertSeq = 0L

    /** 回填请求的序号（[ChatUiState.editSeq]）：编辑重发与入站分享共用。 */
    internal var editSeqCounter = 0L

    /**
     * 发送串行队列。
     *
     * 为什么不能直接发：新建会话是异步的（new_session → session 帧 → 切工作区），
     * 用户点完「+」立刻打字发送时，currentSessionId 还是旧的；直接发会把消息
     * 送进旧会话，或带空 id 让内核再建一个会话 —— 这正是「会话错乱」的来源。
     * 排队后统一在 [deliver] 里等会话与工作区落定再上行。
     */
    private val pendingSends = ArrayDeque<PendingSend>()
    private val sendGate = Mutex()
    internal val phoneSyncMutex = Mutex()

    /** new_session 已发出、尚未收到 session 帧；发送队列等它落定。 */
    internal var newSessionGate: CompletableDeferred<String>? = null

    /**
     * 「正在压缩上下文」提示是否已插进消息流。
     *
     * 内核没有压缩开始帧：手动压缩时由壳侧立即置位；自动压缩按 context 帧的
     * over_budget && !compressed 推断（与内核 Web 界面同一条判断）。
     * 收到 compress 帧（完成）后清掉，下一轮越线再提示一次。
     */
    internal var compressStartShown = false

    /** 最近一次收到内核 compress 帧的时间：手动压缩用它判断要不要本地补完成提示。 */
    internal var lastCompressFrameAt = 0L

    // 已经自动补齐过默认上下文的旧模型 id（本进程内只补一次，避免反复写库）
    internal val backfilledCtxModels = mutableSetOf<String>()

    // approvalId → 会话 id：审批通知的跳转目标。ApprovalCard 不带 sessionId，
    // 只在 ApprovalRequested 事件现场记录一次；切后台补发通知时从这里取
    // （全部访问都在 viewModelScope 的主线程协程里，无需并发保护）。
    private val approvalSessions = mutableMapOf<String, String>()

    /** 悬浮转向输入卡当前占用的云端语音引擎（同一时间只允许一路录音）。 */
    private var phoneVoiceEngine: CloudVoiceEngine? = null

    // 流量持续监测已分析游标：与 CoreService 无 UI 后台兜底共用进程级原子游标，防前后台切换重复分析
    private var lastAutoAnalyzedFlowId: Long
        get() = NetTrafficStore.lastAutoAnalyzedFlowId.get()
        set(value) {
            NetTrafficStore.lastAutoAnalyzedFlowId.set(value)
        }
    // 用户在 VPN 尚未启动时发送了「@流量分析 持续监测」：待 AI 自动申请打开 VPN 就绪后自动激活持续监测
    private var pendingContinuousTrafficWatch = false

    init {
        LiveTransport.uiAttached = true
        // 应用内一次性提示统一走系统 Toast：非动作类 banner（非 retryable / openFileTransfer）写入后立即弹出并清掉；
        // retryable / openFileTransfer 仍留在 state.banner 由顶部常驻横幅（BannerBar）展示，保留重试/前往设置按钮。
        viewModelScope.launch {
            _state.map { it.banner }.distinctUntilChanged().collect { b ->
                if (b != null && !b.retryable && !b.openFileTransfer) {
                    Toast.makeText(
                        getApplication(),
                        b.text,
                        if (b.isError) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
                    ).show()
                    // 只清掉刚弹出的这一条：期间若有新的 retryable 横幅写入，不能被顺手抹掉
                    _state.update { s -> if (s.banner == b) s.copy(banner = null) else s }
                }
            }
        }

        PhoneRuntime.onStopAgentTurn = { stop() }
        // 极小本地语音短语匹配：模板与技能库同目录；只有能解析成确定性手机指令的短句才学成模板
        LocalPhraseKws.init(java.io.File(getApplication<android.app.Application>().filesDir, "phone_control"))
        LocalPhraseKws.learnGate = { text ->
            PhoneControlPrefs.config.value.masterEnabled && PhoneQuickCommands.parse(text) != null
        }
        PhoneRuntime.onSteerFromOverlay = { text ->
            val t = text.trim()
            // 只在本回合仍在运行时接受转向（悬浮输入卡本身只在任务运行/暂停时可见）；
            // steer() 内部先试本地确定性指令，未命中才并入内核
            if (t.isNotEmpty() && _state.value.running) steer(t)
        }
        PhoneRuntime.startCloudVoice = { onFinal, onError ->
            phoneVoiceEngine?.cancel()
            val engine = CloudVoiceEngine(getApplication())
            phoneVoiceEngine = engine
            engine.onFinal = { text ->
                if (phoneVoiceEngine === engine) phoneVoiceEngine = null
                onFinal(text)
                engine.destroy()
            }
            engine.onError = { msg ->
                if (phoneVoiceEngine === engine) phoneVoiceEngine = null
                onError(msg)
                engine.destroy()
            }
            engine.start()
        }
        PhoneRuntime.stopCloudVoice = { phoneVoiceEngine?.stop() }
        PhoneRuntime.cancelCloudVoice = {
            phoneVoiceEngine?.cancel()
            phoneVoiceEngine?.destroy()
            phoneVoiceEngine = null
        }
        refreshInstalledPlugins()
        viewModelScope.launch {
            PhoneTaskController.state
                .map { it.startupNoticeNonce to it.startupNotice }
                .distinctUntilChanged()
                .collect { (nonce, notice) ->
                    if (nonce > 0L && notice.isNotBlank()) {
                        toast(notice)
                    }
                }
        }
        viewModelScope.launch {
            CoreService.state.collect { onKernelState(it) }
        }
        viewModelScope.launch {
            AppVisibility.hidden.collect { h ->
                transport?.sendVisibility(h)
                if (h) {
                    // 前台收到审批没决定就切走：通知只在「事件到达时后台」发，
                    // 覆盖不到这个方向 —— 切后台这一刻把还挂着的审批通知补上
                    _state.value.approvals.forEach { card ->
                        maybeNotifyApproval(card, approvalSessions[card.id].orEmpty())
                    }
                }
                // 从 APP 外回来：拉一次会话列表把「运行中」与最新顺序追平，
                // 并重载当前会话历史 —— 后台做完的新内容只在 History 快照里，
                // 不重载的话界面永远停在进后台前那一份。
                if (!h && transport != null) {
                    transport?.listSessions()
                    val sid = _state.value.currentSessionId
                    // 运行中不重载：History 会把 streaming 态清掉（见 wouldWipe 的教训）；改为按 lastSeq 补放
                    if (sid.isNotBlank()) {
                        transport?.pullTodos()
                        if (_state.value.running) {
                            val lastSeq = transport?.lastSeqFor(sid) ?: 0L
                            if (lastSeq > 0L) transport?.replay(sid, lastSeq)
                        } else {
                            requestLoadSession(sid)
                        }
                    }
                    // 从目标应用切回 CodeForge 时，若后台持续监测期间已捕获到增量新流，立刻补发一次增量分析
                    val tNow = NetTrafficStore.state.value
                    if (tNow.running && tNow.continuousAiWatch && tNow.latestFlowId > lastAutoAnalyzedFlowId) {
                        viewModelScope.launch {
                            delay(1_200L)
                            maybeTriggerContinuousTrafficReport()
                        }
                    }
                }
            }
        }
        // currentSessionId / currentWorkspace 变化即同步持久化与手机操控工作区根
        viewModelScope.launch {
            _state.map { it.currentSessionId }.distinctUntilChanged().collect { sid ->
                AppSettings.setLastSessionId(sid)
                PhoneRuntime.activeWorkspace.value = resolveSessionWorkspacePath(sid)
            }
        }
        viewModelScope.launch {
            _state.map { Triple(it.currentWorkspace, it.currentSessionId, it.sessions.size) }
                .distinctUntilChanged()
                .collect { (_, sid, _) ->
                    PhoneRuntime.activeWorkspace.value = resolveSessionWorkspacePath(sid)
                }
        }
        viewModelScope.launch {
            _state.map { Triple(it.kernelConfig, it.libraryModels, it.providerDetails) }
                .distinctUntilChanged()
                .collect { (cfg, models, providers) ->
                    val activeModel = cfg?.let { c -> models.firstOrNull { it.id == c.model } }
                    val prov = activeModel?.let { m -> providers.firstOrNull { it.id == m.provider } }
                    val baseUrl = activeModel?.baseUrl?.takeIf { it.isNotBlank() }
                        ?: prov?.baseUrl?.takeIf { it.isNotBlank() }
                        ?: ""
                    val protocol = activeModel?.protocol?.takeIf { it.isNotBlank() }
                        ?: prov?.protocol?.takeIf { it.isNotBlank() }
                        ?: cfg?.provider.orEmpty()
                    val apiKey = prov?.keyPlain?.takeIf { it.isNotBlank() } ?: ""
                    PhoneRuntime.visionModelConfig.value = if (cfg != null && cfg.model.isNotBlank() && baseUrl.isNotBlank() && apiKey.isNotBlank()) {
                        VisionModelConfig(baseUrl = baseUrl, protocol = protocol, model = cfg.model, apiKey = apiKey)
                    } else {
                        null
                    }
                }
        }
        // 再等 10 秒仍停在 Starting：前台服务没起来、或握手卡死。
        // 主动踢一次重启，用户不必去后台手动杀进程再打开。
        viewModelScope.launch {
            delay(25_000)
            if (CoreService.state.value is KernelState.Starting) {
                CoreService.restart(getApplication())
            }
        }
        // 当 AI 通过 start_capture/wait_flows 自动拉起 VPN 后，若存在待激活的持续监测请求则自动开启
        viewModelScope.launch {
            NetTrafficStore.state
                .map { it.running to it.continuousAiWatch }
                .distinctUntilChanged()
                .collect { (running, watchOn) ->
                    if (running && pendingContinuousTrafficWatch) {
                        pendingContinuousTrafficWatch = false
                        val stNow = NetTrafficStore.state.value
                        lastAutoAnalyzedFlowId = stNow.latestFlowId
                        if (!stNow.continuousAiWatch) {
                            NetTrafficStore.setContinuousWatch(true)
                        }
                    } else if (running && watchOn && lastAutoAnalyzedFlowId == 0L) {
                        // AI 在工具侧首次打开 continuous_watch 时对齐初始游标，仅对之后新捕获的后台流量增量汇报
                        lastAutoAnalyzedFlowId = NetTrafficStore.state.value.latestFlowId
                    }
                }
        }
        // 事件驱动 + 周期兜底后台持续监测：监听真实 flowEvents 并在 8 秒批次防抖后触发增量分析，
        // 相比纯轮询更能抵御切后台后的定时器节流，确保在目标应用操作时持续产出增量报告。
        viewModelScope.launch {
            var pendingBatchJob: Job? = null
            NetTrafficStore.flowEvents.collect {
                val tState = NetTrafficStore.state.value
                if (!tState.running || !tState.continuousAiWatch) return@collect
                if (pendingBatchJob?.isActive == true) return@collect
                pendingBatchJob = viewModelScope.launch {
                    delay(8_000L)
                    maybeTriggerContinuousTrafficReport()
                }
            }
        }
        viewModelScope.launch {
            while (true) {
                delay(15_000L)
                maybeTriggerContinuousTrafficReport()
            }
        }
    }

    private fun maybeTriggerContinuousTrafficReport() {
        val tState = NetTrafficStore.state.value
        if (!tState.running || !tState.continuousAiWatch) return
        val ui = _state.value
        if (!ui.connected || ui.running || transport == null) return
        val prevId = lastAutoAnalyzedFlowId
        val newFlows = NetTrafficStore.listFlows(
            appQuery = tState.watchAppFilter,
            hostQuery = tState.watchHostFilter,
            sinceFlowId = prevId,
            limit = 40,
        )
        if (newFlows.isEmpty()) return
        val nextCursor = maxOf(tState.latestFlowId, newFlows.maxOf { it.id })
        if (!NetTrafficStore.lastAutoAnalyzedFlowId.compareAndSet(prevId, nextCursor)) return
        val filterParts = buildList {
            if (tState.watchAppFilter.isNotBlank()) add("app_query=\"${tState.watchAppFilter}\"")
            if (tState.watchHostFilter.isNotBlank()) add("host_query=\"${tState.watchHostFilter}\"")
        }
        val filterHint = if (filterParts.isEmpty()) "" else "，${filterParts.joinToString("，")}"
        send(
            trf(
                "@traffic 持续监测增量报告：请调用 traffic.net_traffic_inspect(action=\"list_flows\", since_flow_id={0}{1}) 分析刚新增的 {2} 条流量及异常变化",
                prevId,
                filterHint,
                newFlows.size,
            ),
        )
    }

    private suspend fun onKernelState(kernel: KernelState) {
        when (kernel) {
            is KernelState.Ready -> {
                // 内核崩溃重启会换随机端口：端口变了由进程级 LiveTransport 换绑新连接；
                // Activity 重建时端口未变，直接无感复用已连通的进程级长连接（不断流、不重连）。
                if (boundKind != BoundKind.Kernel || boundPort != kernel.port) {
                    boundKind = BoundKind.Kernel
                    boundPort = kernel.port
                    kernelWorkspace = ""
                    awaitingHistoryFor = null
                    inFlightBySession.clear()
                    val shared = LiveTransport.ensureConnected(kernel.port)
                    _state.update { it.copy(connected = shared.isConnected, banner = null) }
                    bind(shared)
                    // REST 客户端随端口重建，并预拉设置页要展示的两份摘要
                    initKernelApi(kernel.port)
                }
                // 内核重启会丢运行时工作区：把当前会话的空间重新指回去
                applySessionSpace(_state.value.currentSessionId)
                // 内核就绪后按它**当前**的工作区铺内置技能（内核可能已从
                // state.yaml 恢复了上次的工作区，壳侧此刻还没切过）
                viewModelScope.launch { syncBuiltinSkillsToKernelWorkspace() }
            }

            is KernelState.Failed -> {
                _state.update {
                    it.copy(
                        running = false,
                        banner = Banner(
                            trf("内核异常：{0}", kernel.reason.take(80)),
                            isError = true,
                            retryable = true,
                        ),
                    )
                }
            }

            KernelState.Starting -> Unit
        }
    }

    /**
     * 绑定会话工作区：未归属项目的会话统一使用应用私有 inbox 空间，
     * 已归属项目的会话指向项目目录，保证归属、附件与文件工具同源。
     */
    private fun applySessionSpace(sessionId: String) {
        viewModelScope.launch { applySessionSpaceNow(sessionId) }
    }

    internal fun resolveSessionWorkspacePath(sessionId: String): String {
        val st = _state.value
        val session = st.sessions.firstOrNull { it.id == sessionId }
        // 优先级：会话元信息里的 workspace（真值）→ 当前项目 → 应用私有 inbox
        return session?.workspace?.takeUnless { it.isBlank() }
            ?: st.currentWorkspace.takeUnless { it.isBlank() }
            ?: EnvKit.inboxSpace(getApplication()).absolutePath
    }

    /** 切离当前正在运行的会话前，将其末尾流式助手消息存入内存缓冲，切回时无缝还原。 */
    internal fun snapshotCurrentInFlight() {
        val st = _state.value
        val curId = st.currentSessionId
        if (!st.running || curId.isBlank()) return
        val idx = currentTurnAssistantIndex(st.messages)
        if (idx >= 0) {
            val msg = st.messages[idx]
            if (msg.streaming || msg.text.isNotEmpty() || !msg.thinking.isNullOrEmpty() || msg.tools.isNotEmpty()) {
                inFlightBySession[curId] = msg.copy(streaming = true)
            }
        }
    }

    /** 统一发起 load_session：切离前保留在途流式快照并登记 awaitingHistoryFor 守卫。 */
    internal fun requestLoadSession(sessionId: String) {
        if (sessionId.isBlank()) return
        if (sessionId != _state.value.currentSessionId) {
            snapshotCurrentInFlight()
        }
        awaitingHistoryFor = sessionId
        transport?.loadSession(sessionId)
    }

    /** 等待会话工作区切换完成再继续（发送附件前必须等待，防止落进旧工作区）。 */
    private suspend fun applySessionSpaceNow(sessionId: String): Boolean {
        if (sessionId.isEmpty() || boundKind != BoundKind.Kernel) return true
        val a = api ?: return true
        val target = resolveSessionWorkspacePath(sessionId)
        installBuiltinSkills(target)
        // 先用只读缓存 / GET /api/workspace 比对规范路径：目录已一致时跳过 POST /api/workspace，
        // 避免同工作区多会话并发或本轮刚启动时触发内核 409 工作区占用冲突。
        if (kernelWorkspace.isBlank()) {
            (a.currentWorkspace() as? KernelApi.ApiResult.Ok)?.value
                ?.takeIf { it.isNotBlank() }
                ?.let { kernelWorkspace = it }
        }
        if (sameWorkspacePath(target, kernelWorkspace)) {
            return true
        }
        return when (val r = a.setWorkspace(target)) {
            is KernelApi.ApiResult.Ok -> {
                kernelWorkspace = target
                true
            }
            is KernelApi.ApiResult.Err -> {
                _state.update { it.copy(banner = Banner(r.message, isError = true)) }
                false
            }
        }
    }

    /**
     * 将内置、插件与手机操控技能同步至目标工作区的 `.codeforge/skills/`。
     * 须在 `setWorkspace` 之前调用，确保内核切换后立即可见；失败不阻塞切换。
     */
    internal suspend fun installBuiltinSkills(workspace: String) {
        if (workspace.isBlank()) return
        withContext(Dispatchers.IO) {
            BuiltinSkills.install(getApplication(), workspace)
            PluginSkills.sync(getApplication(), workspace)
            PhoneSkillDeployer.sync(workspace, PhoneControlPrefs.config.value.masterEnabled)
            TrafficSkillDeployer.sync(workspace, true)
        }
        refreshInstalledPlugins(workspace)
    }

    /** 以内核 `GET /api/workspace` 返回根路径为基准同步技能（如冷启动恢复上次工作区时）。 */
    private suspend fun syncBuiltinSkillsToKernelWorkspace() {
        val a = api ?: return
        val root = when (val r = a.currentWorkspace()) {
            is KernelApi.ApiResult.Ok -> r.value
            is KernelApi.ApiResult.Err -> return
        }
        if (root.isBlank()) return
        kernelWorkspace = root
        installBuiltinSkills(root)
    }

    /** 绑定进程级传输层：订阅事件并同步前后台状态；若传输层已连通（如 Activity 重建恢复），立即拉平会话与流式态。 */
    private fun bind(t: CoreTransport) {
        transport = t
        // 登记进进程级 holder：通知栏审批快操作经它发决定（不依赖本 ViewModel 是否存活）
        LiveTransport.current = t
        val sid = _state.value.currentSessionId.ifBlank { AppSettings.lastSessionId.value }
        if (sid.isNotBlank()) t.setCurrentSession(sid)
        eventsJob?.cancel()
        eventsJob = viewModelScope.launch { t.events.collect(::onEvent) }
        // 同步前后台可见性（首次建连会在 onOpen 补发，复用长连接时即时生效）
        t.sendVisibility(AppVisibility.hidden.value)
        t.connect()
        if (t.isConnected) {
            didColdStartLoad = true
            val isActiveRunning = sid.isNotBlank() && sid in LiveTransport.activeRunningSessions.value
            _state.update { it.copy(connected = true, running = isActiveRunning, banner = null) }
            t.listSessions()
            if (sid.isNotBlank()) {
                t.pullTodos()
                if (isActiveRunning) {
                    val lastSeq = t.lastSeqFor(sid)
                    if (lastSeq > 0L) t.replay(sid, lastSeq) else requestLoadSession(sid)
                } else {
                    requestLoadSession(sid)
                }
            }
        }
    }

    /**
     * 初始化内核 REST 客户端，失败按 1/2/4 秒退避重试 4 次。
     *
     * 为什么不能只试一次：`/api/config` 与 WebSocket 是**两条独立链路**，
     * 内核刚 bind 完那一瞬间 REST 也可能还没接客。只试一次会让设置页永久
     * 停在「内核未连接」——而实际上内核是好的（通知栏都在报端口）。
     */
    private fun initKernelApi(port: Int) {
        val newApi = KernelApi("127.0.0.1", port)
        api = newApi
        viewModelScope.launch {
            repeat(4) { i ->
                when (val r = newApi.init()) {
                    is KernelApi.ApiResult.Ok -> {
                        refreshKernelSummaries()
                        return@launch
                    }

                    is KernelApi.ApiResult.Err -> {
                        if (i == 3) {
                            _state.update { it.copy(banner = Banner(r.message, isError = true)) }
                        } else {
                            delay(1_000L shl i)
                        }
                    }
                }
            }
        }
    }

    /**
     * 「后台事件」= 带 sessionId 且不属于当前会话、且属于消息流折叠类型。
     * History/SessionClaimed（切会话本身）与 ApprovalRequested（审批卡带来源
     * 标注、阻塞的可能是后台会话，必须显示）不在此列，照常走主分支。
     */
    private fun isBackgroundSessionEvent(e: CoreEvent): Boolean =
        isBackgroundSessionEvent(e, _state.value.currentSessionId)

    /**
     * 后台会话事件：只更新列表 busy 标记；完成通知由壳侧在 hidden 时发（Idle 分支）。
     *
     * 内核是 Go 二进制，调不到 Android 通知栏 —— 「由内核负责」是条死路
     * （没有任何通道能把内核的完成意图送进系统通知栏）。
     */
    private fun handleBackgroundEvent(e: CoreEvent) {
        when (e) {
            is CoreEvent.Busy -> _state.update { s ->
                s.applySessions(
                    s.sessions.map { if (it.id == e.sessionId) it.copy(busy = true) else it },
                )
            }

            is CoreEvent.Idle -> {
                inFlightBySession.remove(e.sessionId)
                // 刚才还在跑才算一轮完成 —— 否则重连/快照里的多余 idle 会刷屏
                val wasBusy = _state.value.sessions.firstOrNull { it.id == e.sessionId }?.busy == true
                val title = _state.value.sessions.firstOrNull { it.id == e.sessionId }?.title.orEmpty()
                _state.update { s ->
                    s.applySessions(
                        s.sessions.map { if (it.id == e.sessionId) it.copy(busy = false) else it },
                    )
                }
                if (wasBusy) notifyDone(tr("任务完成"), trf("会话「{0}」已完成", title.ifBlank { tr("新建会话") }), e.sessionId)
            }

            is CoreEvent.Delta, is CoreEvent.Thinking, is CoreEvent.ToolStart, is CoreEvent.ToolEnd -> {
                val sid = when (e) {
                    is CoreEvent.Delta -> e.sessionId
                    is CoreEvent.Thinking -> e.sessionId
                    is CoreEvent.ToolStart -> e.sessionId
                    is CoreEvent.ToolEnd -> e.sessionId
                }
                if (sid.isNotBlank()) {
                    foldInFlightEvent(inFlightBySession[sid], e, ::nextMsgId, System.currentTimeMillis())
                        ?.let { inFlightBySession[sid] = it }
                    if (_state.value.sessions.firstOrNull { it.id == sid }?.busy != true) {
                        _state.update { s ->
                            s.applySessions(
                                s.sessions.map { if (it.id == sid) it.copy(busy = true) else it },
                            )
                        }
                    }
                }
            }

            is CoreEvent.StreamReset -> {
                inFlightBySession.remove(e.sessionId)
            }

            is CoreEvent.Failure -> {
                inFlightBySession.remove(e.sessionId)
                val title = _state.value.sessions.firstOrNull { it.id == e.sessionId }?.title.orEmpty()
                _state.update { s ->
                    s.applySessions(
                        s.sessions.map { if (it.id == e.sessionId) it.copy(busy = false) else it },
                    )
                }
                toast(
                    trf("后台会话「{0}」出错：{1}", title.ifBlank { tr("新建会话") }, e.message),
                    isError = true,
                )
            }

            is CoreEvent.Warning -> {
                toast(e.message, isError = false)
            }

            else -> Unit
        }
    }

    /**
     * 完成通知（壳侧发）：页面隐藏 + 开关打开才发，点通知跳回对应会话。
     *
     * 前台在看的就是当前会话，再发通知是打扰；开关在设置 → 通知与工作区。
     */
    private fun notifyDone(title: String, body: String, sessionId: String) {
        if (!AppVisibility.hidden.value || !AppSettings.notifyEnabled.value) return
        CoreService.postDoneNotification(getApplication(), title, body, sessionId)
    }

    /**
     * 审批通知（壳侧发）：与 [notifyDone] 同款判定 —— 页面隐藏 + 开关打开。
     *
     * 前台时卡片就在屏幕上，通知是打扰；要捞的是「人不在 App 前」的空等 ——
     * 审批会挂到 15 分钟超时，比错过一条通知严重得多。「前台收到没决定就切走」
     * 的补发在 AppVisibility.collect 分支（切后台瞬间逐卡补）。
     */
    private fun maybeNotifyApproval(card: ApprovalCard, sessionId: String) {
        if (!AppVisibility.hidden.value || !AppSettings.notifyEnabled.value) return
        CoreService.postApprovalNotification(getApplication(), card, sessionId)
    }

    /**
     * 往消息流里插一条系统通知行（重试除外的那类折叠）。
     *
     * 压缩开始/完成这类「过程旁白」不该走气泡，统一用 [MsgRole.Notice]，
     * 由 MessageBubble 的 NoticeBubble 居中着色渲染。
     */
    internal fun appendNotice(text: String, kind: NoticeKind) {
        _state.update { s ->
            s.copy(
                messages = s.messages + ChatMessage(
                    id = "n-${seq.incrementAndGet()}",
                    role = MsgRole.Notice,
                    text = text,
                    kind = kind,
                    time = System.currentTimeMillis(),
                ),
            )
        }
    }

    private fun onEvent(event: CoreEvent) {
        // 后台会话事件仅更新列表状态，不污染当前前台消息区
        if (isBackgroundSessionEvent(event)) {
            handleBackgroundEvent(event)
            return
        }
        // 流式增量不逐帧折叠：攒满一个窗口再合并，否则界面会以内核发帧的频率重组（P-071）
        if (event is CoreEvent.Delta || event is CoreEvent.Thinking) {
            pendingStream.add(event)
            if (streamFlushJob?.isActive != true) {
                streamFlushJob = viewModelScope.launch {
                    delay(STREAM_BATCH_WINDOW_MS)
                    streamFlushJob = null
                    flushStreamBatch()
                }
            }
            return
        }
        // 其余事件都是顺序屏障（idle / 工具 / 切会话 / 重连）：先落盘窗口里的增量再处理它，
        // 否则 Idle 先清掉 streaming，窗口里的增量迟到后会另起一条永远「在流式」的消息。
        flushStreamBatch()
        when (event) {
            is CoreEvent.Ready -> {
                if (event.workspace.isNotBlank()) {
                    kernelWorkspace = event.workspace
                }
                inFlightBySession.keys.retainAll(event.runningSessions)
                _state.update { st ->
                    val sessions = event.sessions.ifEmpty { st.sessions }
                    val synced = mergeRunningSessions(sessions, event.runningSessions)
                    val curRunning = st.currentSessionId.isNotBlank() && st.currentSessionId in event.runningSessions
                    st.copy(
                        connected = true,
                        running = curRunning,
                        pendingStage = if (curRunning) st.pendingStage else "",
                        // ready 帧自带会话与配置；老内核 payload 为空则退回主动拉
                        modelName = event.model.ifEmpty { st.modelName },
                    ).applySessions(synced)
                }
                if (_state.value.sessions.isEmpty()) transport?.listSessions()
                // 项目名/最近会话顺序以 REST 为准补一次（ready 只带会话，不带 workspace_names 的完整表）
                refreshWorkspaces()
                val curSid = _state.value.currentSessionId
                val curMissing = curSid.isNotBlank() &&
                    event.sessions.isNotEmpty() &&
                    event.sessions.none { it.id == curSid } &&
                    curSid !in event.runningSessions
                if (curMissing) {
                    _state.update { it.copy(currentSessionId = "") }
                }
                val activeSid = _state.value.currentSessionId
                if (!didColdStartLoad) {
                    didColdStartLoad = true
                    if (activeSid.isBlank()) {
                        _state.value.sessions.firstOrNull()?.let { requestLoadSession(it.id) }
                    } else {
                        transport?.pullTodos()
                        if (activeSid in event.runningSessions) {
                            val lastSeq = transport?.lastSeqFor(activeSid) ?: 0L
                            if (lastSeq > 0L) {
                                transport?.replay(activeSid, lastSeq)
                            } else {
                                requestLoadSession(activeSid)
                            }
                        }
                    }
                } else if (activeSid.isNotBlank()) {
                    if (activeSid in event.runningSessions) {
                        val lastSeq = transport?.lastSeqFor(activeSid) ?: 0L
                        if (lastSeq > 0L) {
                            transport?.replay(activeSid, lastSeq)
                        } else {
                            requestLoadSession(activeSid)
                        }
                    } else {
                        requestLoadSession(activeSid)
                    }
                } else if (curMissing) {
                    _state.value.sessions.firstOrNull()?.let { requestLoadSession(it.id) }
                }
            }

            is CoreEvent.ReplayGap -> {
                if (event.sessionId.isNotBlank() && event.sessionId == _state.value.currentSessionId) {
                    requestLoadSession(event.sessionId)
                }
            }

            is CoreEvent.ReplayDone -> Unit

            is CoreEvent.Link -> {
                if (event.connected) {
                    _state.update { it.copy(connected = true, banner = null) }
                    // 链路刚接通且 REST 尚未初始化时补初始化
                    if (_state.value.kernelConfig == null && boundPort > 0) {
                        initKernelApi(boundPort)
                    }
                    // 重连恢复交给紧随其后的 Ready 帧按 running_sessions + lastSeq 决定走 replay 还是 load_session；
                    // 仅冷启动前（didColdStartLoad == false）提前拉一次历史，减少首屏等待。
                    val sid = _state.value.currentSessionId
                    if (!didColdStartLoad && sid.isNotBlank()) requestLoadSession(sid)
                } else {
                    _state.update {
                        it.copy(
                            connected = false,
                            // 服务端审批挂在连接上，断线即失效；先收掉卡片，
                            // 避免重连后点一个已经不存在于服务端的 approval_id。
                            approvals = emptyList(),
                            banner = Banner(
                                trf("内核连接中断，正在重连（第 {0} 次）", event.attempt),
                                isError = false,
                                retryable = true,
                            ),
                        )
                    }
                    // 通知与卡片同命运：服务端 pending 已随断线失效，按钮再按也发不进去
                    approvalSessions.clear()
                    CoreService.cancelAllApprovalNotifications(getApplication())
                }
            }

            is CoreEvent.SessionClaimed -> {
                val awaitingNew = newSessionGate != null
                if (!shouldClaimSession(event.sessionId, _state.value.currentSessionId, awaitingNew)) {
                    // 并发后台会话广播的 session 帧：不切换前台视图，仅确保会话列表里有该条目
                    if (event.sessionId.isNotBlank() && _state.value.sessions.none { it.id == event.sessionId }) {
                        _state.update { st ->
                            st.applySessions(
                                listOf(
                                    com.hxy.codeforge.model.SessionItem(
                                        id = event.sessionId,
                                        title = event.title.ifBlank { tr("新建会话") },
                                        updatedAt = System.currentTimeMillis(),
                                        busy = false,
                                        workspace = st.currentWorkspace,
                                        workspaceName = st.currentWorkspaceName,
                                    ),
                                ) + st.sessions,
                            )
                        }
                    }
                    return
                }
                if (event.sessionId != _state.value.currentSessionId) {
                    snapshotCurrentInFlight()
                    awaitingEditRerun = false
                }
                _state.update { it.foldSessionClaimed(event.sessionId, event.title, System.currentTimeMillis()) }
                if (event.sessionId != "") planPending = false
                transport?.setCurrentSession(event.sessionId)
                // 说明本次 new_session 已经落定：等它的发送队列可以继续
                newSessionGate?.complete(event.sessionId)
                newSessionGate = null
                // 不再在此处调 applySessionSpace：内核每轮启动都会先 acquireWorkspace 再发 session 帧，
                // 在此二次 POST /api/workspace 会固定撞上 409 工作区正在使用。
            }

            is CoreEvent.Sessions -> _state.update { it.foldSessions(event.items, System.currentTimeMillis()) }

            is CoreEvent.History -> {
                if (!shouldAcceptHistory(event.sessionId, _state.value.currentSessionId, awaitingHistoryFor)) {
                    return
                }
                if (awaitingHistoryFor == event.sessionId) {
                    awaitingHistoryFor = null
                }
                // 切会话（含重连后的快照重建）视作新的回合边界：@plan 标记不能跨会话残留
                planPending = false
                // 压缩提示同理：新会话的越线判断要重新算一次
                compressStartShown = false
                val sessionChanged = _state.value.currentSessionId.isNotBlank() &&
                    _state.value.currentSessionId != event.sessionId
                if (sessionChanged) {
                    snapshotCurrentInFlight()
                }
                // 历史帧是会话确立的另一条权威路径：传输层必须与界面同 id
                transport?.setCurrentSession(event.sessionId)
                val keepEditRunning = awaitingEditRerun && !sessionChanged
                awaitingEditRerun = false
                val targetBusy = _state.value.sessions.firstOrNull { it.id == event.sessionId }?.busy == true
                if (!targetBusy) {
                    inFlightBySession.remove(event.sessionId)
                }
                val inFlight = if (targetBusy) inFlightBySession[event.sessionId] else null
                val stillRunning = keepEditRunning || targetBusy
                // 空历史防抖：claim 过程推回的空 history 不应覆盖已发送的乐观消息，防止界面切回问候页抖动
                val wouldWipe = event.messages.isEmpty() &&
                    inFlight == null &&
                    _state.value.currentSessionId == event.sessionId &&
                    _state.value.messages.isNotEmpty()
                if (!wouldWipe) {
                    val stripped = event.messages.map { m ->
                        if (m.role == com.hxy.codeforge.model.MsgRole.User) {
                            m.copy(text = stripInjectedText(m.text))
                        } else {
                            m
                        }
                    }
                    val mergedMessages = mergeInFlightMessage(stripped, inFlight)
                    _state.update {
                        it.copy(
                            currentSessionId = event.sessionId,
                            title = event.title,
                            messages = mergedMessages,
                            running = stillRunning,
                            pendingStage = when {
                                keepEditRunning -> it.pendingStage
                                targetBusy && inFlight == null -> tr("正在处理中…")
                                else -> ""
                            },
                            approvals = emptyList(),
                            // 切到另一会话时必须清空上一会话遗留的编辑态与检查点，
                            // 防止 EditPromptBar 与 editBack 串台污染目标会话。
                            editBack = if (sessionChanged) null else it.editBack,
                            editMessageId = if (sessionChanged) null else it.editMessageId,
                            editText = if (sessionChanged) null else it.editText,
                            editAttachments = if (sessionChanged) emptyList() else it.editAttachments,
                            editableAnchors = if (sessionChanged) emptyList() else it.editableAnchors,
                            checkpoints = if (sessionChanged) emptyList() else it.checkpoints,
                            resumeBack = if (sessionChanged) -1 else it.resumeBack,
                            subagents = emptyList(),
                        ).applySessions(it.sessions)
                    }
                }
                applySessionSpace(event.sessionId)
            }

            // 当前会话的忙碌态也要写回会话列表：项目行的「转圈」是从 sessions 的
            // busy 聚合出来的，只改 running 的话侧栏看不到哪个项目在跑。
            is CoreEvent.Busy -> _state.update { it.foldBusy(event.sessionId) }

            is CoreEvent.Idle -> {
                inFlightBySession.remove(event.sessionId)
                awaitingEditRerun = false
                // @plan 回合结束：把最后一条助手正文装进操作面板。
                // 只认本轮（planPending 由 send 置位），普通回合不弹。
                val showPlan = planPending
                planPending = false
                // 刚才在跑才通知：前台用户自己在看，不需要；hidden 时这条就是完成信号
                val wasRunning = _state.value.running
                val doneTitle = _state.value.title.ifBlank { tr("新建会话") }
                _state.update { it.foldIdle(event.sessionId, showPlan) }
                if (wasRunning) notifyDone(tr("任务完成"), trf("会话「{0}」已完成", doneTitle), event.sessionId)
                PhoneTaskController.markTurnCompleted()
            }

            is CoreEvent.Checkpoints -> _state.update {
                it.copy(
                    checkpoints = event.steps,
                    resumeBack = event.resumeBack,
                    // 统一在入态前剥离客户端注入提示词，保证与气泡展示口径一致（见 P-042 / P-064）。
                    editableAnchors = event.editables.map { e ->
                        e.copy(text = stripInjectedText(e.text))
                    },
                )
            }

            is CoreEvent.StreamReset -> {
                inFlightBySession.remove(event.sessionId)
                planPending = false
                _state.update { s ->
                    val msgs = s.messages.map { m ->
                        if (m.role == MsgRole.Assistant && m.streaming) {
                            val text = if (m.text.isNotEmpty() && !m.text.endsWith("\n")) m.text + "\n" else m.text
                            m.copy(text = text, segments = emptyList())
                        } else {
                            m
                        }
                    }
                    s.copy(messages = msgs)
                }
            }

            // Delta / Thinking 在 onEvent 入口合帧，统一由 flushStreamBatch 折叠
            is CoreEvent.Delta, is CoreEvent.Thinking -> Unit

            is CoreEvent.ToolStart -> upsertTool(
                ToolCall(
                    id = event.toolCallId,
                    name = event.name,
                    input = event.input,
                    state = ToolState.Running,
                ),
            )

            is CoreEvent.ToolEnd -> finishTool(event)

            is CoreEvent.ApprovalRequested -> {
                approvalSessions[event.card.id] = event.sessionId
                _state.update { s ->
                    s.copy(approvals = s.approvals.filterNot { it.id == event.card.id } + event.card)
                }
                maybeNotifyApproval(event.card, event.sessionId)
            }

            is CoreEvent.ApprovalResolved -> {
                CoreService.cancelApprovalNotification(getApplication(), event.approvalId)
                approvalSessions.remove(event.approvalId)
                _state.update { s ->
                    s.copy(approvals = s.approvals.filterNot { it.id == event.approvalId })
                }
            }

            is CoreEvent.ApprovalTimedOut -> {
                // 超时必须与「用户拒绝」区分：拒绝是用户意图，超时是无人处理。
                CoreService.cancelApprovalNotification(getApplication(), event.approvalId)
                approvalSessions.remove(event.approvalId)
                _state.update { s ->
                    s.copy(
                        approvals = s.approvals.filterNot { it.id == event.approvalId },
                        messages = s.messages + ChatMessage(
                            id = "n-${seq.incrementAndGet()}",
                            role = MsgRole.Notice,
                            text = event.message,
                            kind = NoticeKind.Warn,
                            time = System.currentTimeMillis(),
                        ),
                    )
                }
            }

            is CoreEvent.Goal -> _state.update { it.copy(goal = event.status) }

            is CoreEvent.NoticeEvent -> {
                // 自动重试的提示静默：内核每次退避重试都发一条，5 次就是 5 行，
                // 消息流会被「正在重试（2/5）」刷屏。最终失败时 CoreEvent.Failure
                // 会给结论和重试入口，过程没必要逐条留痕。
                if (event.kind == NoticeKind.Compress) {
                    // 压缩完成帧：清「正在压缩」标记并记下时间（手动路径靠它判重）
                    compressStartShown = false
                    lastCompressFrameAt = System.currentTimeMillis()
                    appendNotice(event.text, event.kind)
                } else if (event.kind != NoticeKind.Retry) {
                    // 转向队列状态：内核排队（steer_queued）与并入（steer）都会发 Steer
                    // 通知，输入框占位符据此区分「已排队」与「仍可转向」两种提示
                    if (event.kind == NoticeKind.Steer) {
                        val queued = event.text.contains("排队")
                        _state.update { it.copy(steerQueued = queued) }
                    }
                    appendNotice(event.text, event.kind)
                }
            }

            is CoreEvent.Todos -> _state.update { it.copy(todos = event.items) }

            is CoreEvent.ContextUpdate -> {
                val u = event.usage
                // 自动压缩的开始信号：内核没有开始帧，越线且尚未压缩就是「正在压缩」
                // （与内核 Web 界面的 ctx 提示同一条判断）
                if (u.overBudget && !u.compressed && !compressStartShown) {
                    compressStartShown = true
                    appendNotice(NOTICE_COMPRESS_START, NoticeKind.Compress)
                }
                // 压缩态出现 = 这轮压缩已经结束，标记可以清掉（完成文案由 compress 帧给）
                if (u.compressed) compressStartShown = false
                _state.update { it.copy(contextUsage = u) }
            }

            is CoreEvent.SubagentUpdate -> _state.update { s ->
                val list = s.subagents.toMutableList()
                val at = list.indexOfFirst { it.id == event.task.id }
                if (at >= 0) list[at] = event.task else list.add(event.task)
                s.copy(subagents = list)
            }

            // 后台任务状态变化：只刷新列表（帧里没有输出，避免大日志挤占 WS）
            is CoreEvent.TaskChanged -> {
                // 刚从运行中进入终态才通知（status != running）；重复的终态帧不刷屏
                val oldStatus = _state.value.tasks.firstOrNull { it.id == event.id }?.status
                refreshTasks()
                if (event.status != "running" && (oldStatus == null || oldStatus == "running")) {
                    val outcome = if (event.exitCode == 0) tr("已完成") else trf("已退出（码 {0}）", event.exitCode)
                    notifyDone(tr("后台任务"), trf("任务 {0}…{1}", event.id.take(8), outcome), _state.value.currentSessionId)
                }
            }

            is CoreEvent.Failure -> {
                val targetSid = event.sessionId.ifBlank { _state.value.currentSessionId }
                inFlightBySession.remove(targetSid)
                awaitingEditRerun = false
                val retryable = listOf(
                    "限流", "429", "超时", "timeout", "网络", "连接", "断开", "上游",
                ).any { event.message.contains(it, ignoreCase = true) }
                // 失败没有 idle，本轮不会再有「计划书已生成」的时机，标记要作废
                planPending = false
                val errBanner = if (isAttachmentLimitError(event.message)) {
                    attachmentLimitBanner(event.message)
                } else {
                    Banner(event.message, isError = true, retryable = retryable)
                }
                _state.update { st ->
                    val folded = st.foldFailure(errBanner, targetSid)
                    if (event.message.contains("会话不存在") && targetSid == st.currentSessionId) {
                        if (awaitingHistoryFor == targetSid) awaitingHistoryFor = null
                        folded.copy(currentSessionId = "")
                    } else {
                        folded
                    }
                }
                PhoneTaskController.markTurnCompleted()
            }

            is CoreEvent.Warning -> _state.update {
                it.copy(banner = Banner(event.message, isError = false))
            }

            // 被打断 / 被新任务取代的那一轮收尾：**只交耗时，不动运行态** ——
            // 内核随后会发 idle 清掉新任务的忙状态，这里若当结束处理会误杀正在跑的新一轮。
            is CoreEvent.WorkDone -> Unit

            // 本轮用户输入已入内核历史：界面在发送时已画乐观气泡，这里再画一次会重复。
            is CoreEvent.UserInput -> Unit

        }
    }

    private fun nextMsgId(): String = "m-${seq.incrementAndGet()}"

    /**
     * 落盘合帧窗口里的流式增量：相邻同类增量先合并（[mergeStreamBatch]），再按原顺序折叠。
     * 一批通常只有一种类型，所以一个窗口一般只触发一次状态更新。
     */
    private fun flushStreamBatch() {
        streamFlushJob?.cancel()
        streamFlushJob = null
        if (pendingStream.isEmpty()) return
        val batch = pendingStream.toMutableList()
        pendingStream.clear()
        for (e in mergeStreamBatch(batch)) {
            when (e) {
                is CoreEvent.Delta -> appendAssistantText(e.text)
                is CoreEvent.Thinking -> appendThinking(e.text)
                else -> Unit
            }
        }
    }

    /** 助手正文增量：纯折叠见 [foldAssistantText]（ChatStateFold.kt）。 */
    private fun appendAssistantText(text: String) {
        _state.update { it.foldAssistantText(text, ::nextMsgId, System.currentTimeMillis()) }
    }

    /** 思考增量：纯折叠见 [foldThinking]；同步给手机任务控制器的是副作用，留在这里。 */
    private fun appendThinking(text: String) {
        _state.update { it.foldThinking(text, ::nextMsgId, System.currentTimeMillis()) }
        PhoneTaskController.appendThinkingDelta(text)
    }

    private fun upsertTool(call: ToolCall) {
        _state.update { it.foldToolStart(call, ::nextMsgId, System.currentTimeMillis()) }
    }

    private fun finishTool(event: CoreEvent.ToolEnd) {
        _state.update { it.foldToolEnd(event) }
    }

    /** 把交互卡片或网页/SVG 回传的文本填入输入卡，供用户确认或编辑后再发送。 */
    fun prefillInput(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        _state.update {
            it.copy(
                editText = trimmed,
                editAttachments = emptyList(),
                editSeq = ++editSeqCounter,
                editBack = null,
                editMessageId = null,
            )
        }
    }

    fun send(text: String, attachments: List<String> = emptyList()) {
        val trimmed = text.trim()
        // 内核允许「纯附件无文本」；壳同样放行
        if (trimmed.isEmpty() && attachments.isEmpty()) return
        if (transport == null) {
            _state.update { it.copy(banner = Banner(tr("内核启动中，稍候再发"), isError = false)) }
            return
        }
        val mentionsPhone = PhoneTaskController.isExplicitPhoneTrigger(trimmed)
        if (trimmed.contains("@phone", ignoreCase = true) && !PhoneControlPrefs.config.value.masterEnabled) {
            val msg = tr("请先在「设置 → 手机操控」中打开总开关以启用 @phone 工具，再发送任务")
            _state.update { it.copy(banner = Banner(msg, isError = true)) }
            toast(msg)
            return
        }
        // 运行中的消息会走 steer 分流：此时不能 prepareForTurn/activateForPhoneTurn，
        // 否则会把进行中的手机操控任务重置成 IDLE 并清掉授权，转向后的 phone.* 调用全被拒。
        // 转向对手机操控状态的同步统一交给 steer() 里的 PhoneTaskController.applySteer。
        if (!_state.value.running) {
            if (mentionsPhone && PhoneControlPrefs.config.value.masterEnabled) {
                PhoneTaskController.activateForPhoneTurn(trimmed)
            } else {
                PhoneTaskController.prepareForTurn(trimmed)
            }
        }
        if (needsTrafficMcp(trimmed) && _state.value.permissionMode == PermissionMode.ReadOnly) {
            toast(tr("当前为只读权限模式，如需调用流量分析工具请切换为「询问」或「自主」模式"), isError = false)
        }
        if (isTrafficMention(trimmed)) {
            val tState = NetTrafficStore.state.value
            if (trimmed.contains("停止持续监测") || trimmed.contains("关闭持续监测")) {
                pendingContinuousTrafficWatch = false
                NetTrafficStore.setContinuousWatch(false)
                toast(tr("已关闭 AI 流量持续监测"))
            } else if (requestsContinuousTrafficWatch(trimmed)) {
                if (tState.running) {
                    if (!tState.continuousAiWatch) {
                        lastAutoAnalyzedFlowId = tState.latestFlowId
                        NetTrafficStore.setContinuousWatch(true)
                        toast(tr("已开启流量持续监测：后续新增流量将自动增量推送给 AI"))
                    }
                } else {
                    pendingContinuousTrafficWatch = true
                }
            }
        }
        // @plan 之后本轮结束要弹计划书面板；普通回合不弹
        if (planMention.containsMatchIn(trimmed)) planPending = true
        // 编辑重发（带 back 锚点）：走内核原语义（截断后续历史 + 回退文件改动 + 重跑），
        // 绝不静默降级为追加发送。本地先同步截断后续气泡，随后 edit→StreamReset→history 对齐真值。
        val back = _state.value.editBack
        val targetEditId = _state.value.editMessageId
        if (back != null) {
            if (trimmed.isEmpty()) {
                toast(tr("编辑后的内容不能为空"), isError = true)
                return
            }
            if (attachments.any { java.io.File(it).isAbsolute }) {
                clearEdit()
                toast(tr("编辑重发暂不支持新增本地附件，请取消后直接发送"), isError = true)
                return
            }
            val wireText = buildWireText(trimmed, _state.value.attachedElements)
            clearEdit()
            awaitingEditRerun = true
            _state.update { s ->
                s.copy(
                    banner = null,
                    running = true,
                    pendingStage = tr("正在回溯并重新生成…"),
                    approvals = emptyList(),
                    attachedElements = emptyList(),
                    messages = truncateMessagesForEdit(s.messages, targetEditId, back, trimmed),
                )
            }
            transport?.editUserMessage(wireText, back, thinking = currentThinkingWire())
            return
        }
        if (_state.value.running) {
            steer(trimmed)
            return
        }
        clearEdit()

        // @phone 纯确定性指令：发送瞬间就在本地执行（不等模型规划），再带备注交给内核核验
        val quickNote = if (mentionsPhone && PhoneControlPrefs.config.value.masterEnabled) {
            runQuickCommandNow(trimmed)
        } else {
            null
        }

        val bubbleText = trimmed.ifEmpty {
            attachments.joinToString(" ") { "📎 ${it.substringAfterLast('/')}" }
        }
        // 上行文本 = 用户的话 + 元素布局信息 + 能力说明；气泡文本仍是用户原话。
        val wireText = buildWireText(trimmed, _state.value.attachedElements)
        // 若正在新建会话（newSessionGate != null），目标 id 留空交由 awaitSession 等新 id；
        // 否则在此刻立即锁定当前会话 id，防止异步上传期间切会话导致串台。
        val lockedSid = if (newSessionGate != null) "" else _state.value.currentSessionId
        enqueueSend(PendingSend(wireText, attachments, bubbleText, lockedSid, phoneTurn = mentionsPhone && PhoneControlPrefs.config.value.masterEnabled, localNote = quickNote.orEmpty()))
    }

    /**
     * 发送队列的串行入口：任何一条用户消息都从这里进，保证「会话就绪 → 切工作区
     * → 上传附件 → 上行」的顺序不被并发打乱。
     */
    internal fun enqueueSend(req: PendingSend) {
        pendingSends.addLast(req)
        viewModelScope.launch { drainSends() }
    }

    private suspend fun drainSends() {
        sendGate.withLock {
            while (pendingSends.isNotEmpty()) {
                deliver(pendingSends.removeFirst())
            }
        }
    }

    /** 投递消息：等待会话落定、切好工作区并上传附件后上行；上传完成将气泡本地路径替换为工作区相对路径。 */
    private suspend fun deliver(req: PendingSend) {
        val t = transport ?: return
        val initialStage = when {
            !_state.value.connected -> tr("正在启动或连接内核…")
            newSessionGate != null || _state.value.currentSessionId.isBlank() -> tr("正在准备会话…")
            else -> tr("正在连接模型，等待响应…")
        }
        val needAwaitSession = req.targetSessionId.isBlank()
        if (needAwaitSession) {
            _state.update { it.copy(banner = null, pendingStage = initialStage) }
        }
        val sid = req.targetSessionId.takeIf { it.isNotBlank() } ?: awaitSession(t) ?: run {
            _state.update { it.copy(pendingStage = "") }
            return
        }
        val bubbleId = "m-${seq.incrementAndGet()}"
        val userBubble = ChatMessage(
            id = bubbleId,
            role = MsgRole.User,
            // 纯附件消息在气泡里给出可见文案，正文里仍是原始文本
            text = req.bubbleText,
            attachments = req.attachments,
            time = System.currentTimeMillis(),
        )
        // 先等会话落定再写入乐观气泡，避免新会话 SessionClaimed 的 foldSessionClaimed 清空刚插入的气泡。
        if (_state.value.currentSessionId == sid) {
            _state.update { s ->
                s.copy(
                    banner = null,
                    pendingStage = if (s.connected) tr("正在连接模型，等待响应…") else initialStage,
                    messages = s.messages + userBubble,
                )
            }
        }
        // 附件路径相对工作区解析，须先完成工作区校验/切换再上传，保证内核与 UI 归属一致；
        // 若跨项目切换确实被拒，中止发送并回滚乐观气泡，绝不盲发给错工作区。
        val workspaceDir = java.io.File(resolveSessionWorkspacePath(sid))
        if (!applySessionSpaceNow(sid)) {
            _state.update { s ->
                s.copy(
                    pendingStage = if (s.currentSessionId == sid) "" else s.pendingStage,
                    messages = s.messages.filterNot { it.id == bubbleId },
                )
            }
            return
        }
        val trafficPluginLoaded = _state.value.mcpPlugins.any {
            it.id.equals("traffic", ignoreCase = true) && it.running
        }
        val needSyncLoopback = when {
            needsTrafficMcp(req.bubbleText) && (!trafficPluginLoaded || !com.hxy.codeforge.phone.PhoneToolDispatcher.isServerRunning()) -> true
            PhoneControlPrefs.config.value.masterEnabled && (
                PhoneRuntime.mcpStatus.value !is com.hxy.codeforge.phone.PhoneMcpStatus.Running ||
                    req.bubbleText.contains("@phone", ignoreCase = true) ||
                    !trafficPluginLoaded
                ) -> true
            else -> false
        }
        if (PhoneControlPrefs.config.value.masterEnabled || needsTrafficMcp(req.bubbleText)) {
            withContext(Dispatchers.IO) {
                if (PhoneControlPrefs.config.value.masterEnabled) {
                    PhoneSkillDeployer.sync(workspaceDir.absolutePath, true)
                }
                TrafficSkillDeployer.sync(workspaceDir.absolutePath, true)
            }
        }
        if (needSyncLoopback) {
            // 确保内置 `traffic` 通道（traffic.net_traffic_inspect）与已启用的 `phone` 通道在首帧送模前已完成热加载。
            syncPhoneControlPluginNow(forceForTraffic = true)
        }
        if (req.attachments.isNotEmpty() && _state.value.currentSessionId == sid) {
            _state.update { it.copy(pendingStage = tr("正在上传附件…")) }
        }
        val outcome = uploadAttachments(req.attachments, workspaceDir, sid) ?: run {
            _state.update { s ->
                s.copy(
                    pendingStage = if (s.currentSessionId == sid) "" else s.pendingStage,
                    messages = s.messages.filterNot { it.id == bubbleId },
                )
            }
            return
        }
        if (outcome.bubbleAttachments != req.attachments && outcome.bubbleAttachments.isNotEmpty()) {
            _state.update { s ->
                s.copy(
                    messages = s.messages.map {
                        if (it.id == bubbleId) it.copy(attachments = outcome.bubbleAttachments) else it
                    },
                )
            }
        }
        // 本地暂存已经复制进工作区：删掉副本，避免 outbox 无限增长。
        // 只删绝对路径（相对路径是内核工作区里的文件，绝不能动）。
        req.attachments.forEach { p ->
            val f = java.io.File(p)
            if (f.isAbsolute) runCatching { f.delete() }
        }
        val wireText = if (outcome.directImports.isEmpty()) {
            req.text
        } else {
            val summary = outcome.directImports.joinToString("\n") { (rel, size) ->
                "- $rel (${EnvKit.formatFileSize(size)})"
            }
            val note = "[以下大文件超过 20MiB 内核直传限制，已自动上传至工作区，请使用文件或终端工具访问：\n$summary]"
            _state.update {
                it.copy(
                    banner = Banner(
                        trf("{0} 个大文件已自动直传至工作区 imports/", outcome.directImports.size),
                        isError = false,
                    )
                )
            }
            appendNoteBeforeInjectedMarkers(req.text, note)
        }
        // @phone 回合先看有没有可回放的经验模板（本地执行），再交给内核；
        // 发送瞬间已本地执行过的确定性指令不再走回放，只把备注带给模型核验
        val replayNote = if (req.phoneTurn && req.localNote.isBlank()) {
            _state.update { it.copy(pendingStage = tr("正在按历史经验回放…")) }
            runRoutineReplay(req.bubbleText)
        } else {
            null
        }
        val notes = listOfNotNull(req.localNote.takeIf { it.isNotBlank() }, replayNote)
        val finalWireText = if (notes.isEmpty()) wireText else notes.joinToString("\n\n") + "\n\n" + wireText
        if (req.phoneTurn) {
            // @phone 回合：模型首 token 前先预抓一份控件树写入 L1 短缓存，首个 screen_observe 可直接命中
            runCatching { PhoneObservationService.active?.captureScreenSnapshot(120) }
        }
        if (_state.value.currentSessionId == sid) {
            _state.update { it.copy(pendingStage = tr("已发送，正在等待模型响应…")) }
        }
        val sent = t.sendMessageTo(sid, finalWireText, outcome.wireAttachments, currentMessageOptions(req.phoneTurn))
        if (!sent) {
            _state.update { s ->
                s.copy(
                    pendingStage = if (s.currentSessionId == sid) "" else s.pendingStage,
                    messages = s.messages.filterNot { it.id == bubbleId },
                    banner = Banner(tr("连接尚未就绪，稍等一下再试"), isError = true, retryable = true),
                )
            }
            return
        }
        // 元素已经随这条消息走了 —— 清掉待发列表，输入卡上的 chip 一并消失。
        // 序号不复用：历史里的「元素1」还得指着同一个东西。
        _state.update { s -> s.copy(attachedElements = emptyList()) }
    }

    /**
     * 发送前的会话闸门：正在新建会话就等 `session` 帧；一条都没有就先建一条。
     *
     * 等不到（内核没响应 / WS 未就绪）时宁可报错也不发 —— 发出去的消息
     * 会落进旧会话或触发内核自动新建，那正是用户报告的「会话错乱」。
     */
    /**
     * 当前生效的上行 `thinking` 字段（用户档位 + 内核规格解析，@phone 回合默认关闭思考）。
     *
     * user_message 与 regenerate / edit_user_message / continue_turn / retry 共用内核同一个 `thinking` 字段，
     * 任何一条不带都会退回模型默认档（DeepSeek V4 默认开启思考）—— 所以所有触发「模型开始跑一轮」的帧
     * 都必须经过这里取值。顺带写入 [LiveTransport.defaultThinking] 供无 UI 的后台触发沿用。
     */
    internal fun currentThinkingWire(phoneTurn: Boolean = false): String {
        val level = ThinkingLevel.fromIndex(AppSettings.thinkingLevel.value)
        val wire = effectiveThinkingWire(level.wire, AppSettings.thinkingLevelChosen.value, phoneTurn)
        val resolved = resolveThinkingWire(wire, _state.value.thinkingSpec)
        LiveTransport.defaultThinking = resolved
        return resolved
    }

    /** 组装单轮上行可选参数：思考强度按当前档位 + 内核 thinking 规格解析成协议原值。 */
    private fun currentMessageOptions(phoneTurn: Boolean = false): MessageOptions =
        MessageOptions(thinking = currentThinkingWire(phoneTurn))

    private suspend fun awaitSession(t: CoreTransport): String? {
        var gate = newSessionGate
        if (gate == null && _state.value.currentSessionId.isBlank()) {
            gate = requestNewSession(t)
        }
        if (gate != null) {
            val sid = withTimeoutOrNull(8_000) { gate.await() }
            if (sid == null) {
                // 超时要把闸门撤掉，否则后续每条消息都白等 8 秒
                if (newSessionGate === gate) newSessionGate = null
                _state.update {
                    it.copy(banner = Banner(tr("新建会话没有响应，请检查内核连接后重试"), isError = true))
                }
            }
            return sid
        }
        val sid = _state.value.currentSessionId
        if (sid.isBlank()) {
            _state.update { it.copy(banner = Banner(tr("会话尚未就绪，稍候再发"), isError = true)) }
            return null
        }
        return sid
    }

    /**
     * 请求内核新建会话，并登记一个闸门给发送队列等待。
     *
     * 未选择项目且内核当前没有工作区时，先把默认私有空间指好再建会话 ——
     * 会话的 workspace 在创建那一刻就固定下来，事后补切工作区改不回来。
     */
    internal suspend fun requestNewSession(t: CoreTransport): CompletableDeferred<String>? {
        val gate = CompletableDeferred<String>()
        newSessionGate = gate
        val a = api
        val st = _state.value
        // 未选工作区时落到应用私有空间（inbox）；内核已支持会话级工作区隔离，不因其它会话在跑而跳过。
        if (a != null && st.currentWorkspace.isBlank()) {
            val root = EnvKit.inboxSpace(getApplication()).absolutePath
            installBuiltinSkills(root)
            if (kernelWorkspace.isBlank()) {
                (a.currentWorkspace() as? KernelApi.ApiResult.Ok)?.value
                    ?.takeIf { it.isNotBlank() }
                    ?.let { kernelWorkspace = it }
            }
            if (sameWorkspacePath(root, kernelWorkspace)) {
                _state.update {
                    it.copy(currentWorkspace = root, currentWorkspaceName = tr("应用私有空间"))
                }
            } else {
                when (val r = a.setWorkspace(root)) {
                    is KernelApi.ApiResult.Ok -> {
                        kernelWorkspace = root
                        _state.update {
                            it.copy(currentWorkspace = root, currentWorkspaceName = tr("应用私有空间"))
                        }
                    }

                    is KernelApi.ApiResult.Err -> {
                        newSessionGate = null
                        _state.update { it.copy(banner = Banner(r.message, isError = true)) }
                        return null
                    }
                }
            }
        }
        if (!t.newSession()) {
            // WS 没连上（或刚断）：帧发不出去。不提示的话用户只会觉得按钮坏了。
            newSessionGate = null
            _state.update { it.copy(banner = Banner(tr("连接尚未就绪，稍等一下再试"), isError = true)) }
            return null
        }
        return gate
    }

    private data class UploadOutcome(
        val wireAttachments: List<String>,
        val bubbleAttachments: List<String>,
        val directImports: List<Pair<String, Long>>,
    )

    /**
     * 附件上传：本地暂存绝对路径 → 内核工作区。
     *
     * - 小于 20MiB 的文件走 `/api/upload_file`，返回相对路径并随 WS `attachments[]` 上行。
     * - 达到或超过 [EnvKit.KERNEL_UPLOAD_LIMIT_BYTES]（或 `/api/upload_file` 返回 413/超限）时，
     *   自动直写入工作区 `imports/`，气泡保留该相对路径以便预览，同时从 WS `attachments[]`
     *   剥离并改为在上行文本说明路径 —— 避开内核 20MiB 单次上传与 Base64 编码体积上限，
     *   仅当直接写工作区也失败时才弹出「前往设置」横幅兜底。
     */
    private suspend fun uploadAttachments(
        paths: List<String>,
        workspaceDir: java.io.File,
        sessionId: String = "",
    ): UploadOutcome? {
        if (paths.isEmpty()) return UploadOutcome(emptyList(), emptyList(), emptyList())
        val a = api ?: run {
            _state.update { it.copy(banner = Banner(tr("内核未连接，附件无法发送"), isError = true)) }
            return null
        }
        val wireAttachments = ArrayList<String>(paths.size)
        val bubbleAttachments = ArrayList<String>(paths.size)
        val directImports = ArrayList<Pair<String, Long>>()

        suspend fun fallbackDirectImport(srcFile: java.io.File, errDetail: String): Boolean {
            val dest = withContext(Dispatchers.IO) {
                EnvKit.stageOutboxFileToWorkspaceImports(workspaceDir, srcFile)
            }
            if (dest == null) {
                _state.update { it.copy(banner = attachmentLimitBanner(errDetail)) }
                return false
            }
            val rel = "imports/${dest.name}"
            bubbleAttachments += rel
            directImports += rel to srcFile.length()
            return true
        }

        for (p in paths) {
            val f = java.io.File(p)
            if (!f.isAbsolute) {
                val existing = java.io.File(workspaceDir, p)
                bubbleAttachments += p
                if (existing.isFile && existing.length() >= EnvKit.KERNEL_UPLOAD_LIMIT_BYTES) {
                    directImports += p to existing.length()
                } else {
                    wireAttachments += p
                }
                continue
            }
            if (!f.isFile) {
                _state.update { it.copy(banner = Banner(trf("附件不存在：{0}", f.name), isError = true)) }
                return null
            }
            val size = f.length()
            if (size >= EnvKit.KERNEL_UPLOAD_LIMIT_BYTES) {
                if (!fallbackDirectImport(f, EnvKit.formatFileSize(size))) return null
                continue
            }
            when (val r = a.uploadFile(f, sessionId)) {
                is KernelApi.ApiResult.Ok -> {
                    wireAttachments += r.value
                    bubbleAttachments += r.value
                }
                is KernelApi.ApiResult.Err -> {
                    if (isAttachmentLimitError(r.message)) {
                        if (!fallbackDirectImport(f, r.message)) return null
                    } else {
                        _state.update { it.copy(banner = Banner(trf("附件上传失败：{0}", r.message), isError = true)) }
                        return null
                    }
                }
            }
        }
        return UploadOutcome(wireAttachments, bubbleAttachments, directImports)
    }

    /** 运行中转向：命中本地确定性指令则直接执行（零模型调用），否则并入内核当前轮次。 */
    private fun steer(text: String) {
        if (runQuickCommand(text)) return
        steerToKernel(text)
    }

    /**
     * 本地确定性指令短路：命中固定短语表就在本地执行，不经过内核 LLM。
     *
     * 只在手机操控回合进行中生效（普通对话不会被吞）；执行仍走 [PhoneToolDispatcher] 的
     * 总开关 / 能力开关 / 黑名单 / 确认门禁，短路只省掉模型往返，不绕过任何防线。
     * 本地执行失败时回落给内核处理。
     */
    private fun runQuickCommand(text: String): Boolean {
        if (!PhoneControlPrefs.config.value.masterEnabled) return false
        if (!_state.value.running) return false
        if (!PhoneTaskController.isExplicitPhoneTurn() || PhoneTaskController.isTurnCompleted()) return false
        val cmd = PhoneQuickCommands.parse(text) ?: return false
        toast(trf("已本地执行：{0}", cmd.label))
        viewModelScope.launch {
            // 悬浮输入卡打开期间任务是暂停态：本地执行前先恢复，否则分发层会一直等恢复
            if (PhoneTaskController.state.value.status == PhoneTaskStatus.PAUSED) PhoneTaskController.resume()
            if (cmd.tool.isEmpty()) {
                delay(cmd.waitMs)
                return@launch
            }
            val outcome = PhoneToolDispatcher.dispatch(cmd.tool, cmd.args)
            if (!outcome.success && _state.value.running) {
                toast(outcome.text, isError = true)
                steerToKernel(text)
            }
        }
        return true
    }

    /**
     * 非运行态新发的 @phone 确定性指令：立即在本地执行，不等模型规划；返回给模型的备注让它只核验不重复执行。
     * 执行失败不在这里重试：备注措辞是「已尝试」，模型会用 screen_observe 核验后自行处理。
     */
    private fun runQuickCommandNow(text: String): String? {
        val cmd = PhoneQuickCommands.parse(text) ?: return null
        toast(trf("已本地执行：{0}", cmd.label))
        viewModelScope.launch {
            if (cmd.tool.isEmpty()) {
                delay(cmd.waitMs)
                return@launch
            }
            PhoneToolDispatcher.dispatch(cmd.tool, cmd.args)
        }
        return "【本地已执行】系统已在本机直接尝试执行「${cmd.label}」（未调用模型规划）；" +
            "请先用 screen_observe 核验是否生效，已生效则简短汇报用户，未生效再继续处理，不要盲目重复同一步。"
    }

    /**
     * 经验回放：目标与已晋升模板（成功 ≥2 次）匹配时，先在本地按模板执行，
     * 再把结果写进上行文本交给内核（成功只核验并汇报，失败从当前屏幕继续）。
     */
    private suspend fun runRoutineReplay(goal: String): String? {
        val cfg = PhoneControlPrefs.config.value
        if (!cfg.masterEnabled || !cfg.appSkillsEnabled || !cfg.allowSkillSelfLearning) return null
        if (PhoneTaskController.isTurnCompleted()) return null
        val routine = PhoneRoutineStore.find(goal) ?: return null
        PhoneToolDispatcher.beginRoutineReplay()
        try {
            PhoneTaskController.beginAction("routine_replay", "按经验回放：${routine.goalText.take(40)}", routine.appLabel)
            // 已经在该应用前台时跳过启动前导：省掉一次启动等待（连说两句同一 App 的任务很常见）
            val inApp = PhoneObservationService.active?.foregroundPackage() == routine.packageName
            if (!inApp) {
                for (p in routine.prelude) {
                    val o = PhoneToolDispatcher.dispatch("app_manage", JSONObject(p.toString()))
                    if (!o.success) {
                        PhoneRoutineStore.markReplay(routine.goalKey, ok = false)
                        recordReplayPitfall(routine, 0, o.text)
                        return replayFailedNote(routine, 0, o.text)
                    }
                }
            }
            val batchArgs = JSONObject()
                .put("steps", JSONArray().apply { routine.steps.forEach { put(JSONObject(it.toString())) } })
                .put("stay_in_package", true)
                .put("observe_after", true)
                // 回放是确定性链路，UI 稳定即走（比默认 850ms 上限更快；锚点不符仍会熔断）
                .put("settle_timeout_ms", 600)
            val o = PhoneToolDispatcher.dispatch("ui_batch", batchArgs)
            val result = runCatching { JSONObject(o.text) }.getOrNull()
            val aborted = !o.success || result?.optBoolean("aborted", false) == true
            PhoneRoutineStore.markReplay(routine.goalKey, ok = !aborted)
            if (aborted) {
                val at = result?.optInt("aborted_at_step", 0) ?: 0
                val reason = result?.optString("abort_reason")?.ifBlank { o.text } ?: o.text
                recordReplayPitfall(routine, at, reason)
                return replayFailedNote(routine, at, reason)
            }
            val done = result?.optInt("completed_steps", routine.steps.size) ?: routine.steps.size
            return "【本地经验回放已完成】系统已按历史成功轨迹自动执行 $done 步（目标：${routine.goalText}，应用：${routine.appLabel}），" +
                "当前屏幕应已处于目标状态。请只调用一次 screen_observe 核验并直接向用户汇报结果，不要重复执行这些步骤。"
        } finally {
            PhoneToolDispatcher.endRoutineReplay()
        }
    }

    private fun replayFailedNote(routine: com.hxy.codeforge.phone.PhoneRoutine, atStep: Int, reason: String): String =
        "【本地经验回放未完成】按历史轨迹回放「${routine.goalText}」" +
            (if (atStep > 0) "在第 $atStep 步" else "在准备阶段") +
            "中止（$reason）。请从当前屏幕继续完成目标，不要假设前面的步骤已生效。"

    /**
     * 回放失败原因回流到应用技能库（pitfall 经验）：模型以后读 app_skill 时能看到这条不可靠路径与失败点，
     * 下次换更稳的选择器或重新探索，而不是反复踩同一个坑。
     */
    private fun recordReplayPitfall(routine: com.hxy.codeforge.phone.PhoneRoutine, atStep: Int, reason: String) {
        val app = routine.appLabel.ifBlank { routine.packageName }
        runCatching {
            PhoneAppSkillStore.appendExperience(
                id = "",
                kind = "pitfall",
                lesson = "回放「${routine.goalText.take(60)}」${if (atStep > 0) "在第 $atStep 步" else "在准备阶段"}中止：${reason.take(120)}（下次请从当前屏幕重新探索，不要假设前序步骤已生效）",
                name = app,
                description = "$app（${routine.packageName}）自动沉淀的操作路径与经验",
                packages = listOf(routine.packageName),
                appNames = listOf(app),
                packageName = routine.packageName,
            )
        }
    }

    /** 运行中转向并入内核：乐观气泡照常上屏，内核确认后追加「已并入」通知行。 */
    private fun steerToKernel(text: String) {
        _state.update { s ->
            s.copy(
                messages = s.messages + ChatMessage(
                    id = "m-${seq.incrementAndGet()}",
                    role = MsgRole.User,
                    text = text,
                    time = System.currentTimeMillis(),
                ),
            )
        }
        // 先把壳侧手机操控状态对齐（任务目标/授权上下文/通知），再发给内核并入当前轮次
        PhoneTaskController.applySteer(text)
        // steer 并入当前轮次，能力说明同样要带 —— 否则这一轮里模型不知道能出 HTML
        transport?.steer(buildWireText(text, _state.value.attachedElements))
    }

    /** 重新生成最后一轮：回退最后一条用户提问之后的所有消息，交给内核 regenerate 语义。 */
    fun regenerate() {
        if (_state.value.running) return
        planPending = false
        _state.update { s ->
            val lastUserIdx = s.messages.indexOfLast { it.role == MsgRole.User }
            val truncatedMessages = if (lastUserIdx >= 0) {
                s.messages.take(lastUserIdx + 1)
            } else {
                s.messages
            }
            s.copy(
                banner = null,
                running = true,
                messages = truncatedMessages,
                approvals = emptyList(),
            )
        }
        transport?.regenerate(currentThinkingWire())
    }

    fun stop() {
        // 窗口里还没折叠的增量先并入流式消息，再统一收尾清 streaming（否则它们会在收尾后另起一条）
        flushStreamBatch()
        awaitingEditRerun = false
        PhoneTaskController.stop(tr("用户已停止当前任务"), stopAgentTurn = false)
        transport?.cancel()
        _state.update { s ->
            s.copy(
                running = false,
                pendingStage = "",
                // 手动打断后转向队列作废，占位符提示恢复中性
                steerQueued = false,
                messages = s.messages.map { m ->
                    sweepMessage(if (m.streaming) m.copy(streaming = false) else m)
                },
            )
        }
    }

    fun decideApproval(id: String, allow: Boolean) {
        transport?.decideApproval(id, allow)
        // 本地即撤（不等 hitl_resolved）：通知栏那条不能再按第二次
        CoreService.cancelApprovalNotification(getApplication(), id)
        approvalSessions.remove(id)
        _state.update { s -> s.copy(approvals = s.approvals.filterNot { it.id == id }) }
    }

    /** 主动向内核对齐当前会话的最新任务清单。 */
    fun refreshTodos() {
        transport?.pullTodos()
    }

    /** 每会话草稿缓存（仅保留进程内内存态）。 */
    internal val drafts = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 将本地记录的选中模型同步至内核（内核仅认模型库配置，不读 AppSettings）。 */
    private var modelSynced = false

    internal fun syncModelToKernel() {
        if (modelSynced) return
        val want = AppSettings.lastModel.value
        if (want.isBlank()) return
        val entry = _state.value.libraryModels.firstOrNull { it.id == want } ?: return
        modelSynced = true
        // 内核报的模型已经就是要的那个，不用再切
        if (_state.value.modelName == entry.id) return
        applyModel(entry.id)
    }

    /** 发送应用内一次性提示：经 state.banner 由 init 收集器弹出系统 Toast。 */
    internal fun toast(text: String, isError: Boolean = false) {
        _state.update { it.copy(banner = Banner(text, isError)) }
    }

    /** 本次进程是否已经尝试过预置 DeepSeek（防止空列表时反复写）。 */
    internal var seededDeepSeek = false

    internal fun bannerNoKernel() {
        _state.update { it.copy(banner = Banner(tr("内核未连接，此项暂不可用"), isError = false)) }
    }

    fun dismissBanner() = _state.update { it.copy(banner = null) }

    /** 手动重启内核进程（处理传输层自愈无法恢复的进程卡死或未拉起）。 */
    fun retryKernel() {
        CoreService.restart(getApplication())
        _state.update { it.copy(banner = Banner(tr("正在重新启动内核…"), isError = false)) }
    }

    /** 判断无障碍服务当前是否由系统绑定在主进程中（绑定态下杀进程会被 system_server 自动拉起）。 */
    fun isAccessibilityServiceBound(): Boolean =
        com.hxy.codeforge.phone.PhoneObservationService.active != null

    /** 切换 AI 流量持续监测（事件驱动批次自动增量分析新流）。 */
    fun toggleContinuousTrafficWatch() {
        val st = NetTrafficStore.state.value
        if (!st.running) {
            toast(tr("请先在「设置 → 能力与扩展 → 流量只读分析」开启 VPN 捕获"))
            return
        }
        val next = !st.continuousAiWatch
        if (next) {
            lastAutoAnalyzedFlowId = st.latestFlowId
        }
        NetTrafficStore.setContinuousWatch(next)
        toast(
            if (next) tr("已开启流量持续监测")
            else tr("已暂停流量持续监测"),
        )
    }

    /** 在主界面点击「分析」时立刻触发一次增量实时分析。 */
    fun triggerImmediateTrafficInspect() {
        val st = NetTrafficStore.state.value
        val prevId = lastAutoAnalyzedFlowId
        val prompt = if (prevId > 0L && st.latestFlowId > prevId) {
            lastAutoAnalyzedFlowId = st.latestFlowId
            trf(
                "@traffic 请调用 traffic.net_traffic_inspect(action=\"list_flows\", since_flow_id={0}) 实时分析最新捕获流量与异常",
                prevId,
            )
        } else {
            lastAutoAnalyzedFlowId = st.latestFlowId
            tr("@traffic 分析当前捕获的流量态势与异常")
        }
        send(prompt)
    }

    /** 停止本地只读流量分析 VPN 与持续监测。 */
    fun stopTrafficMonitor() {
        NetTrafficStore.setContinuousWatch(false)
        NetCaptureService.stop(getApplication())
        toast(tr("已停止流量只读分析"))
    }

    /** 主动停掉全部后台任务、内置 MCP、传输连接、通知绑定与内核子进程后回调销毁进程。 */
    fun shutdownAndExit(
        disableAccessibility: Boolean = false,
        onReadyToKill: () -> Unit,
    ) {
        viewModelScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { transport?.cancel() }
                LiveTransport.shutdownAndClear()
                runCatching { NetCaptureService.stop(getApplication(), syncPrefs = true) }
                runCatching {
                    val phStatus = com.hxy.codeforge.phone.PhoneTaskController.state.value.status
                    if (phStatus == com.hxy.codeforge.phone.PhoneTaskStatus.RUNNING ||
                        phStatus == com.hxy.codeforge.phone.PhoneTaskStatus.PAUSED
                    ) {
                        com.hxy.codeforge.phone.PhoneTaskController.stop(
                            reason = "退出 CodeForge",
                            stopAgentTurn = false,
                        )
                    }
                    com.hxy.codeforge.phone.PhoneTaskController.cancelTaskNotification()
                    com.hxy.codeforge.phone.PhoneMediaController.stopAllOnAbort()
                    com.hxy.codeforge.phone.PhoneToolDispatcher.stopServer()
                }
                if (disableAccessibility) {
                    runCatching {
                        com.hxy.codeforge.phone.PhoneObservationService.active?.disableSelf()
                    }
                }
                runCatching {
                    com.hxy.codeforge.phone.PhoneNotificationService.active?.requestUnbind()
                }
                CoreService.stopAndAwaitDestroy(getApplication())
            }
            onReadyToKill()
        }
    }

    override fun onCleared() {
        // Activity 被系统回收或划掉任务卡片时，不得断开进程级 LiveTransport 或撤销审批通知：
        // 连接、审批快操作、后台完成通知与持续流量监测均由 CoreService 接管保活；
        // 仅在「设置 → 退出 CodeForge」(shutdownAndExit) 或系统「强制停止」时才真正销毁进程与连接。
        LiveTransport.uiAttached = false
        if (PhoneRuntime.onStopAgentTurn != null) {
            PhoneRuntime.onStopAgentTurn = null
        }
        if (PhoneRuntime.onSteerFromOverlay != null) {
            PhoneRuntime.onSteerFromOverlay = null
        }
        PhoneRuntime.startCloudVoice = null
        PhoneRuntime.stopCloudVoice = null
        PhoneRuntime.cancelCloudVoice = null
        phoneVoiceEngine?.cancel()
        phoneVoiceEngine?.destroy()
        phoneVoiceEngine = null
        transport?.sendVisibility(true)
        super.onCleared()
    }
}
