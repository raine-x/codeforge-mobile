package com.hxy.codeforge.ui.chat

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hxy.codeforge.netinspect.NetTrafficStore
import com.hxy.codeforge.ui.common.trf
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import androidx.compose.runtime.State
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.hxy.codeforge.core.KernelApi
import com.hxy.codeforge.model.ActionPanelState
import com.hxy.codeforge.model.ContextSeverity
import com.hxy.codeforge.model.ContextUsage
import com.hxy.codeforge.model.PermissionMode
import com.hxy.codeforge.ui.common.Glyph
import com.hxy.codeforge.ui.common.GlyphIcon
import com.hxy.codeforge.ui.common.noRippleClickable
import com.hxy.codeforge.ui.settings.AppSettings
import com.hxy.codeforge.ui.theme.Clay
import com.hxy.codeforge.ui.theme.LocalAppTextColor
import com.hxy.codeforge.voice.CloudVoiceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.min
import com.hxy.codeforge.ui.common.tr

/**
 * 悬浮输入区组件：
 *
 *  - 底行从左到右：「+」附件、权限盾牌（三档下拉）、模型胶囊、主按钮；
 *  - 主按钮覆盖语音 / 打断 / 转向 / 发送：空闲空输入点按语音，有输入点击发送或 steer，运行中空输入长按 1 秒打断；
 *  - 模型胶囊打开「选择模型」底部弹层；「+」打开附件/技能/工作区面板；
 *  - 输入内 `@` 提及由技能与插件动态补全，外圈细线指示上下文占用，编辑重发时顶部显示确认条；
 *  - 回车保留换行语义，发送统一通过右侧主按钮触发。
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun Composer(
    running: Boolean,
    steerQueued: Boolean = false,
    permissionMode: PermissionMode,
    onPermissionChange: (PermissionMode) -> Unit,
    onSend: (String, List<String>) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    maxLines: Int = 6,
    modelName: String = "",
    onOpenSettings: () -> Unit = {},
    onOpenVoiceSettings: () -> Unit = onOpenSettings,
    sessionId: String = "",
    draftText: String = "",
    onDraftChange: (String, String) -> Unit = { _, _ -> },
    libraryModels: List<com.hxy.codeforge.model.LibraryModel> = emptyList(),
    libraryProviders: List<String> = emptyList(),
    /** 供应商详情（id 与显示名分离，身份判定以 id 为准）。 */
    providerDetails: List<KernelApi.ProviderInfo> = emptyList(),
    /** 内核当前生效模型 id，用于从模型库反查真实归属供应商。 */
    kernelModelId: String = "",
    modelInLibrary: Boolean = true,
    onApplyModel: (String) -> Unit = {},
    // /api/config 返回的 provider 为协议族名称，不可作为供应商身份显示（见 P-045）
    activeProvider: String = "",
    // 由外部持有附件面板开合，使消息区点击遮罩可收起面板
    attachPanelOpen: Boolean = false,
    onAttachPanelChange: (Boolean) -> Unit = {},
    // @ 动态补全与「+ → Skills 和技能」的数据源（技能、内置插件、MCP 插件；
    // 空列表时只剩附件与文件入口，不再回退写死的 plan/goal/vuln/reverse）
    skills: List<Pair<String, String>> = emptyList(),
    /** 技能 slug → 显示名（@ 补全标题与中文检索用；缺省回退 slug）。 */
    skillTitles: Map<String, String> = emptyMap(),
    builtinPlugins: List<Triple<String, String, Boolean>> = emptyList(),
    mcpPlugins: List<KernelApi.McpPluginInfo> = emptyList(),
    // @plan 等触发后内核算出的计划书面板（null = 不显示）
    actionPanel: ActionPanelState? = null,
    onDismissActionPanel: () -> Unit = {},
    onSendActionPanel: (String) -> Unit = {},
    // 上下文占比：非 null 时在输入卡外圈画一条细线（替代旧的上下文条）
    contextUsage: ContextUsage? = null,
    // 右上角三点菜单里的任务清单入口（B 接线；未接线时该参数不参与布局）
    onOpenTaskList: (() -> Unit)? = null,
    // 「+ → 当前目录的文件」：由 B 打开工作区文件树；为 null 时该入口不显示
    onOpenWorkspaceFiles: (() -> Unit)? = null,
    // 编辑重发：editBack 非空即处于编辑态，提示条与取消/发送按钮出现
    editBack: Int? = null,
    onCancelEdit: () -> Unit = {},
    // 编辑回填：内核侧 editables 取回的原消息正文与附件（null = 没有在编辑）
    editText: String? = null,
    editAttachments: List<String> = emptyList(),
    // 回填请求的序号：触发 key 用它而不用 editText 的值 —— 同一内容两次
    // （编辑重发同一消息、分享同一链接）也要触发；纯图片分享 text 为 null
    editSeq: Long = 0,
    // 内置浏览器里挑出来、已「添加到对话」的页面元素：以 chip 摆在输入框上方。
    // 文本引用（元素1）由本组件插入 —— 它才持有输入框的真实内容。
    elementChips: List<com.hxy.codeforge.ui.browser.PickedElement> = emptyList(),
    // 一次性插入请求；seq 变化时把 ref 插到输入内容最前面
    elementInsert: com.hxy.codeforge.ui.browser.ElementInsert? = null,
    onRemoveElement: (Int) -> Unit = {},
) {
    var input by rememberSaveable(sessionId) { mutableStateOf(draftText) }
    var editor by remember(sessionId) { mutableStateOf(TextFieldValue(input, TextRange(input.length))) }
    val fieldValue = if (editor.text == input) editor else TextFieldValue(input, TextRange(input.length))
    var sheet by rememberSaveable { mutableStateOf<String?>(null) }
    // DeepSeek 式附件面板：⊕ 展开 / ⊗ 收起；与键盘互斥（键盘弹起自动收起）。
    // 开合状态由外部持有 —— AppRoot 要在消息区盖一层遮罩，实现「点外部收起」。
    val imeVisible = WindowInsets.isImeVisible
    LaunchedEffect(imeVisible) { if (imeVisible) onAttachPanelChange(false) }
    // 待发附件（暂存区绝对路径，见 stageAttachment）。选中即复制落盘，
    // 发送时随消息上行；删除只是从待发列表去掉（文件留在暂存区，可再次引用）
    var attachments by rememberSaveable { mutableStateOf(listOf<String>()) }
    // 编辑回填 / 入站分享预填：把正文与附件拉回输入卡。key 用 editSeq 不用
    // editText 的值 —— 同一内容两次（编辑重发同一消息、分享同一链接）也要触发。
    // 正文与附件各自判断：纯图片分享 editText 为 null，只回填附件、不动文字。
    // editBack 变化但正文没变（重试同一轮）不该覆盖用户正在敲的字 —— 那条
    // 路径 vm 侧不会递增 seq，天然不触发。
    LaunchedEffect(editSeq) {
        if (editText != null) {
            input = editText
            // 与正常打字同口径存一次草稿：切会话/退后台回来还能看到在编辑的内容
            onDraftChange(sessionId, editText)
        }
        if (editBack != null) {
            // 进入编辑重发态时以原消息附件完全覆盖，避免输入区残留本地新选文件阻塞提交。
            attachments = editAttachments
        } else if (editAttachments.isNotEmpty()) {
            attachments = editAttachments
        }
    }
    val attachScope = androidx.compose.runtime.rememberCoroutineScope()
    // 内置浏览器挑出元素后的文本插入：把「元素N」放到输入内容最前面。
    // 空输入时就是「元素N」本身；有输入时是「元素N + 原有内容」。
    // 用 seq（不是 ref）做 key —— 连续两次可能都是「元素1」。
    //
    // 用户在气泡里同时输入的备注（note）跟着一起进输入框：
    // 「元素N 备注文字」——用户可以一边看着元素一边说怎么改，不用退出浏览器。
    LaunchedEffect(elementInsert?.seq) {
        val ins = elementInsert ?: return@LaunchedEffect
        if (ins.ref.isBlank()) return@LaunchedEffect
        val head = if (ins.note.isBlank()) ins.ref else "${ins.ref} ${ins.note}"
        input = if (input.isBlank()) head else "$head $input"
        onDraftChange(sessionId, input)
    }
    // 模型名：内核 ready 帧的 display_name 优先；用户在弹层里选过则尊重选择。
    var pickedModel by rememberSaveable { mutableStateOf<String?>(null) }
    // 内核生效模型不在模型库时（如默认回退模型）不将其展示为已选模型，遵循 modelInLibrary 标志
    val model = pickedModel
        ?: if (modelInLibrary) modelName.ifBlank { tr("未选择模型") } else tr("未选择模型")
    // 供应商真相来自当前生效模型在模型库中的归属 id（不可用 config.provider 协议族替代，见 P-045）
    var providerOverride by rememberSaveable { mutableStateOf("") }
    // 当前模型切换到库内模型时重置浏览覆盖值
    val effectiveModel = remember(pickedModel, modelName) { pickedModel ?: modelName }
    val activeEntry = remember(libraryModels, effectiveModel) {
        libraryModels.firstOrNull { it.id == effectiveModel || it.name == effectiveModel }
    }
    // 仅从模型库按生效模型 id 反查当前真正通道，库外或已删模型无当前供应商
    val activeProviderId = remember(libraryModels, effectiveModel, kernelModelId) {
        resolveActiveProviderId(libraryModels, kernelModelId, pickedModel.orEmpty())
    }
    val effectiveProviderId = providerOverride.ifBlank { activeProviderId }
    val provider = remember(providerDetails, libraryModels, effectiveProviderId) {
        if (effectiveProviderId.isBlank()) {
            ""
        } else {
            val fromDetails = providerDetails.firstOrNull { it.id == effectiveProviderId }
            if (fromDetails != null) {
                fromDetails.name.ifBlank { fromDetails.id }
            } else {
                val m = libraryModels.firstOrNull { it.provider == effectiveProviderId }
                if (m != null) m.providerName.ifBlank { m.provider } else effectiveProviderId
            }
        }
    }
    // 初始值取持久化档位（选过就不再回默认「高」）
    var thinkingIndex by rememberSaveable { mutableIntStateOf(AppSettings.thinkingLevel.value) }

    val context = LocalContext.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    var listening by rememberSaveable { mutableStateOf(false) }
    var voiceNotice by rememberSaveable { mutableStateOf<String?>(null) }
    // 听写开始时的文本快照：中间/最终结果都追加在它后面，识别失败则还原
    var listenBase by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingVoice by rememberSaveable { mutableStateOf(false) }
    // 本次聆听所用引擎（目前只有 cloud）；转写空档判定据此区分
    var voiceEngine by rememberSaveable { mutableStateOf("") }
    // 云端「录完 → 上传 → 回文本」期间的空档：录音已停、结果还没回来。
    // 单独一个状态而不是复用 listening，是因为这期间麦克风已关、不能再显示「正在聆听」
    var transcribing by rememberSaveable { mutableStateOf(false) }

    // 语音只剩云端一条路：系统 SpeechRecognizer 已移除（国产 ROM 上常无识别服务，
    // 保留它只会多出一条「点了没反应」的降级路径，见 P-060）。
    fun handleFinal(f: String) {
        voiceNotice = null
        listenBase?.let { input = (it + f).trim() }
        listenBase = null
        onDraftChange(sessionId, input)
    }

    fun handleVoiceError(e: String) {
        // 失败时回到听写前的文本，别让半截中间结果留在输入框里
        listenBase?.let { input = it }
        listenBase = null
        voiceNotice = e
    }

    val latestHandleFinal by rememberLatestRef<(String) -> Unit> { handleFinal(it) }
    val latestHandleVoiceError by rememberLatestRef<(String) -> Unit> { handleVoiceError(it) }

    // 云端引擎（硅基流动）：只在开关+Key 齐备时参与路由，见 toggleVoice
    val cloudEngine = remember { CloudVoiceEngine(context) }
    DisposableEffect(cloudEngine) {
        // 云端没有中间结果，onPartial 不接；转写期间由 transcribing 顶住输入区
        cloudEngine.onFinal = {
            transcribing = false
            latestHandleFinal(it)
        }
        cloudEngine.onError = {
            transcribing = false
            latestHandleVoiceError(it)
        }
        cloudEngine.onListeningChanged = { v ->
            listening = v
            // 录音结束（用户点停或 120 秒上限自动停）到上传返回之间是「转写中」：
            // 这期间麦克风已关，input 区必须挡住发送，避免把半截文字发出去。
            // 用户点停的路径 toggleVoice 也会置位，重复赋值无害。
            if (!v && voiceEngine == "cloud") transcribing = true
        }
        onDispose { cloudEngine.destroy() }
    }

    fun beginListening(start: () -> Unit) {
        listenBase = input
        voiceNotice = null
        start()
    }

    // 回调体在 toggleVoice 声明后回填；remember 住 holder，
    // 否则 launcher 闭包捕获的是首次组合的局部变量，重组后回填会丢
    var handlePermissionResult by remember {
        mutableStateOf<(Boolean) -> Unit>({ })
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> handlePermissionResult(granted) }

    /** 语音录音开关；点击时实时读取 AppSettings 避免强跳过模式下闭包持有旧配置。 */
    fun toggleVoice() {
        if (listening) {
            cloudEngine.stop()
            transcribing = true
            voiceNotice = tr("正在转写…")
            return
        }
        // 上传转写期间禁止重入排队
        if (transcribing) return
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            pendingVoice = true
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val enabledNow = AppSettings.sttCloudEnabled.value
        val keyNow = AppSettings.sttCloudApiKey.value
        if (enabledNow && keyNow.isNotBlank()) {
            // 仅在用户显式启用且填了 Key 时走（语音配置独立于聊天供应商）
            voiceEngine = "cloud"
            beginListening { cloudEngine.start() }
        } else {
            voiceNotice = if (!enabledNow) {
                tr("语音输入需要先在设置里启用云端语音识别")
            } else {
                tr("请先在「设置 → 语音输入」填写云端 API Key")
            }
            onOpenVoiceSettings()
        }
    }

    handlePermissionResult = { granted ->
        if (granted) {
            // 授权成功直接续上刚才想做的动作（引擎还没选定，重新走一遍路由）
            if (pendingVoice) toggleVoice()
        } else {
            voiceNotice = tr("需要麦克风权限才能语音输入")
        }
        pendingVoice = false
    }

    // 错误提示只停留 2.6 秒；「正在聆听」由 listening 态常驻显示，不走这里
    LaunchedEffect(voiceNotice) {
        if (voiceNotice != null) {
            delay(2_600)
            voiceNotice = null
        }
    }

    /**
     * 选择的 content URI → 应用私有暂存区。核心逻辑在
     * [com.hxy.codeforge.core.EnvKit.stageUriToOutbox]（入站分享共用同一份口径）。
     * 为什么落暂存区不落工作区，见 EnvKit 注释。
     */
    suspend fun stageAttachment(uri: Uri): String? =
        com.hxy.codeforge.core.EnvKit.stageUriToOutbox(context, uri)

    fun onPicked(uri: Uri?, tempFileToClean: java.io.File? = null) {
        if (uri == null) return
        sheet = null // 选完即收起附件弹层
        attachScope.launch {
            val path = stageAttachment(uri)
            // 相机 cache 原片已复制到 outbox，立即删掉避免一份照片占双份缓存
            if (tempFileToClean != null) {
                runCatching { tempFileToClean.delete() }
            }
            if (path != null) {
                attachments = attachments + path
                voiceNotice = null
            } else {
                voiceNotice = tr("附件读取失败")
            }
        }
    }

    // 相册（图片与视频）：Photo Picker（旧系统自动回退系统实现）；文件：SAF 任意类型
    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri -> onPicked(uri) }
    val photoEditPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        onAttachPanelChange(false)
        sheet = null
        attachScope.launch {
            val staged = stageAttachment(uri)
            if (staged != null) {
                if (staged !in attachments) {
                    attachments = attachments + staged
                }
                // 精修入口：选图后直接装入输入卡附件并带入 @image_edit 触发词，由 AI 按指令精修
                val hasTrigger = input.contains("@image_edit", ignoreCase = true) ||
                    input.contains("@图片编辑") ||
                    input.contains("@改图")
                if (!hasTrigger) {
                    input = if (input.isBlank()) "@image_edit " else "@image_edit $input"
                    onDraftChange(sessionId, input)
                }
                voiceNotice = null
            } else {
                voiceNotice = tr("图片读取失败")
            }
        }
    }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri -> onPicked(uri) }

    // 相机：TakePicture 经 FileProvider 出片到 cache，拍完走同一附件管道
    // （FileProvider URI 能查 DISPLAY_NAME/SIZE，stageAttachment 无需特判）
    var cameraUri by remember { mutableStateOf<Uri?>(null) }
    var cameraFile by remember { mutableStateOf<java.io.File?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture(),
    ) { ok ->
        val uri = cameraUri
        val file = cameraFile
        cameraUri = null
        cameraFile = null
        if (ok && uri != null) {
            onPicked(uri, file) // onPicked 里已收弹层并清理临时原片
        } else {
            runCatching { file?.delete() }
        }
    }

    fun takePhoto() {
        val dir = java.io.File(context.cacheDir, "camera")
        dir.mkdirs()
        val f = java.io.File(dir, "IMG_${System.currentTimeMillis()}.jpg")
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
        }.getOrNull()
        if (uri == null) {
            voiceNotice = tr("相机初始化失败")
            return
        }
        cameraUri = uri
        cameraFile = f
        // 个别 ROM 没有相机应用：launch 抛 ActivityNotFoundException，别让它带崩界面
        if (runCatching { cameraLauncher.launch(uri) }.isFailure) {
            cameraUri = null
            cameraFile = null
            runCatching { f.delete() }
            voiceNotice = tr("此设备没有可用的相机应用")
        }
    }

    // 运行中不再排除：有内容时主按钮变发送（运行中发送 = steer 并入当前轮，
    // 占位符「回复 CodeForge…」即此语义）—— 打断不再吞掉发送入口
    // 编辑重发时内核 EditAndResend 强制正文非空；普通发送允许纯附件无文本。
    val canSend = (input.isNotBlank() || (editBack == null && attachments.isNotEmpty())) &&
        !listening &&
        // 云端转写期间不许发：回来的文字还要接进输入框
        !transcribing

    // 外观（黑/白/透明 + 背景亮度反色 + 手动文字色）与上下文细线的进度
    val palette = rememberComposerColors()
    val ringProgress by animateFloatAsState(
        // 直接用内核 context 帧下发的 percent（条宽封顶 100%），
        // 不在壳侧按 token 数换算，避免与内核口径漂移
        targetValue = contextUsage?.displayFraction ?: 0f,
        animationSpec = tween(600),
        label = "context-ring",
    )
    // 输入文字样式与 @ 高亮都得用同一份 —— 高亮层只换颜色不改排版
    val inputTextStyle = MaterialTheme.typography.bodyLarge.copy(
        fontSize = 16.sp,
        lineHeight = 24.sp,
        color = palette.text,
    )
    val mentionTransform = remember(palette.mention) { mentionHighlight(palette.mention) }

    // @ 提及候选：技能（@slug）+ 内置插件（@触发词，ViewModel 已把 id 解析成
    // 内核认识的真实触发 token）+ 已加载的 MCP 插件（@名称）。
    // 不再写死 plan/goal/vuln/reverse —— 那四个只是内置插件里最常见的几个，
    // 拿它当全量候选会让「装了的技能补不出来」看起来像补全坏了。
    val trafficState by NetTrafficStore.state.collectAsStateWithLifecycle()
    val mentionCandidates = remember(skills, skillTitles, builtinPlugins, mcpPlugins, trafficState.running, trafficState.continuousAiWatch, trafficState.totalFlows, trafficState.totalAnomalies, AppSettings.language.value) {
        buildList {
            val seenTokens = HashSet<String>()
            val phoneRunning = mcpPlugins.any { it.id.equals("phone", ignoreCase = true) && it.running }
            add(
                MentionCandidate(
                    token = "phone",
                    title = tr("手机操控"),
                    description = if (phoneRunning) tr("已启用") else tr("请在设置中启用"),
                    kind = tr("插件"),
                ),
            )
            seenTokens.add("phone")
            val trafficDesc = when {
                trafficState.running && trafficState.continuousAiWatch ->
                    trf("持续监测 · {0} 流 · {1} 异常", trafficState.totalFlows, trafficState.totalAnomalies)
                trafficState.running ->
                    trf("运行中 · {0} 流 · {1} 异常", trafficState.totalFlows, trafficState.totalAnomalies)
                else ->
                    trf("历史 {0} 条流", trafficState.totalFlows)
            }
            add(
                MentionCandidate(
                    token = "traffic",
                    title = tr("流量分析"),
                    description = trafficDesc,
                    kind = tr("内置"),
                ),
            )
            seenTokens.add("traffic")
            skills.forEach { (slug, desc) ->
                val token = slug.removePrefix("@")
                if (token.isNotBlank() && seenTokens.add(token.lowercase())) {
                    // 标题用显示名（用户输入中文也能按标题/描述搜到技能），缺省回退 slug
                    val title = skillTitles[slug]?.trim()?.ifBlank { token } ?: token
                    add(MentionCandidate(token, title, desc, tr("技能")))
                }
            }
            builtinPlugins.forEach { (id, name, enabled) ->
                val token = id.removePrefix("@")
                if (token.isNotBlank() && seenTokens.add(token.lowercase())) {
                    add(
                        MentionCandidate(
                            token = token,
                            // 第二项是内核下发的显示名，token 是解析后的真实触发词，两者可以不同
                            title = name.ifBlank { token },
                            description = if (enabled) tr("内置插件") else tr("内置插件 · 已关闭"),
                            kind = tr("插件"),
                        ),
                    )
                }
            }
            // MCP 只补「已加载」的：未加载的插件工具还没注册，@ 进去内核也调不到
            mcpPlugins.filter { it.running }.forEach { p ->
                val token = p.id.removePrefix("@")
                if (token.isNotBlank() && seenTokens.add(token.lowercase())) {
                    add(MentionCandidate(token, p.name.ifBlank { token }, tr("MCP · 已启用"), "MCP"))
                }
            }
        }
    }
    val cursor = fieldValue.selection.min
    val mentionQuery = extractMentionQuery(input, cursor)
    val mentionMatches = if (mentionQuery == null) {
        emptyList()
    } else {
        val q = mentionQuery
        mentionCandidates
            .filter { c ->
                c.token != q && (
                    c.token.startsWith(q, ignoreCase = true) ||
                        c.title.contains(q, ignoreCase = true) ||
                        c.description.contains(q, ignoreCase = true)
                    )
            }
            // 排序：token 前缀命中优先，其次标题命中，最后描述命中；同组保持原有顺序
            .sortedBy { c ->
                when {
                    q.isEmpty() -> 0
                    c.token.startsWith(q, ignoreCase = true) -> 0
                    c.title.contains(q, ignoreCase = true) -> 1
                    else -> 2
                }
            }
            // 不再截断成 4 条：候选来自技能 / 内置插件 / MCP 三个来源，
            // 装多了几十条很正常，硬截断等于「后面那些根本补不出来」。
            // 上限留一个兜底，防止极端情况下渲染几百行；列表本身可滚。
            .take(50)
    }

    fun insertMention(token: String) {
        editor = completeMention(fieldValue, token)
        input = editor.text
        onDraftChange(sessionId, input)
    }

    // 编辑提示条与主按钮共用：发送即清空草稿，附件一起带走
    fun doSend() {
        // 运行中发送 = steer，而 steer 帧没有附件字段 —— 带附件时拒绝发送，
        // 附件留在输入框不丢（旧实现会静默把附件丢掉）。等本轮结束再发即可。
        if (running && attachments.isNotEmpty()) {
            voiceNotice = tr("运行中暂不支持带附件发送，请等本轮结束后再发")
            return
        }
        onSend(input, attachments)
        input = ""
        editor = TextFieldValue("")
        attachments = listOf()
        onDraftChange(sessionId, "")
    }

    // 「+ → 当前目录的文件」：先收起附件面板，再交给 B 打开工作区文件树
    val openWorkspaceFiles: (() -> Unit)? = if (onOpenWorkspaceFiles == null) {
        null
    } else {
        { onAttachPanelChange(false); onOpenWorkspaceFiles.invoke() }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        // 编辑重发提示条：编辑态下压在最上面，明确告知「发送会截断后面的轮次」
        AnimatedVisibility(
            visible = editBack != null,
            enter = expandVertically(tween(160)) + fadeIn(tween(140)),
            exit = shrinkVertically(tween(140)) + fadeOut(tween(120)),
        ) {
            // 禁止使用 ::doSend 局部函数引用：FunctionReference.equals 忽略捕获的 MutableState，
            // 切换会话/工作区后 rememberSaveable(sessionId) 重建 input 状态会导致子组件沿用旧闭包。
            EditPromptBar(canSend = canSend, onCancel = onCancelEdit, onSend = { doSend() })
        }

        // 计划书面板：输入卡整体上移，面板在它上方展开（不盖住正在输入的文字）
        AnimatedVisibility(
            visible = actionPanel != null,
            enter = expandVertically(tween(200)) + fadeIn(tween(160)),
            exit = shrinkVertically(tween(180)) + fadeOut(tween(120)),
        ) {
            actionPanel?.let { panel ->
                ActionPanel(
                    state = panel,
                    running = running,
                    onSend = onSendActionPanel,
                    onDismiss = onDismissActionPanel,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
        }

        // @ 提及候选：每行带描述（技能说明 / 插件用途），点选替换当前 @token
        //
        // 用 LazyColumn 而非 Column：候选来自技能 / 内置插件 / MCP 三个来源，
        // 装得多时能有几十条，普通 Column 会把整张输入卡顶出屏幕 ——
        // 装不下就得能滚。高度上限 240.dp（约 6 行），超出内部滚动。
        if (mentionMatches.isNotEmpty()) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 240.dp)
                    .padding(bottom = 6.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
            ) {
                items(mentionMatches.size, key = { mentionMatches[it].token + "#" + it }) { i ->
                    val c = mentionMatches[i]
                    MentionSuggestionRow(candidate = c, onClick = { insertMention(c.token) })
                }
            }
        }

        // @traffic / @流量分析 二级快捷片选条：选中后可直接点选持续监测/异常/域名统计/特定应用/具体域名，
        // 气泡里始终保持干净短指令，数据由 AI 实时调 net_traffic_inspect 拉取。
        val showTrafficSubPicker = mentionQuery?.equals("traffic", ignoreCase = true) == true ||
            mentionQuery?.startsWith("traffic:", ignoreCase = true) == true ||
            mentionQuery == "流量分析" ||
            Regex("""(?:^|\s)@(?:traffic|流量分析)\s*$""", RegexOption.IGNORE_CASE).containsMatchIn(input.take(cursor))
        if (showTrafficSubPicker) {
            val topHosts = remember(trafficState.totalFlows) {
                NetTrafficStore.aggregateByDomain(limit = 6).map { it.host }.filter { it.isNotBlank() }
            }
            val topApps = remember(trafficState.recentFlows) {
                trafficState.recentFlows.mapNotNull { it.appName.takeIf(String::isNotBlank) }.distinct().take(4)
            }
            val subChips = remember(topHosts, topApps, AppSettings.language.value) {
                buildList {
                    add("traffic:watch" to tr("持续监测"))
                    add("traffic:anomalies" to tr("异常流"))
                    add("traffic:domains" to tr("域名统计"))
                    add("traffic" to tr("实时全量"))
                    topApps.forEach { app -> add("traffic:$app" to app) }
                    topHosts.forEach { h -> add("traffic:$h" to h) }
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                subChips.forEach { (tok, label) ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f))
                            .noRippleClickable { insertMention(tok) }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = "@$label",
                            style = MaterialTheme.typography.labelSmall,
                            color = Clay,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        Surface(
            // 上下文细线画在卡片自己身上（drawWithContent 在 Surface 内容之后绘制），
            // 不用外面再包一层 Box —— 包一层会让圆角、阴影各算一遍
            modifier = Modifier
                .fillMaxWidth()
                .contextRing(usage = contextUsage, progress = ringProgress),
            shape = RoundedCornerShape(28.dp),
            color = palette.container,
            border = BorderStroke(1.dp, palette.border),
            // 透明底不画阴影：阴影会透出方形底边，看着像一块灰板
            shadowElevation = if (palette.container.alpha >= 0.5f) 2.dp else 0.dp,
        ) {
            Column {
                // 待发附件直接摆在输入卡内部（输入框上方）：
                // 图片出缩略图、文件出类型色标 + 名字，点击 × 移除
                if (attachments.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 8.dp, top = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        attachments.take(4).forEach { rel ->
                            AttachmentInline(
                                rel = rel,
                                sessionId = sessionId,
                                onRemove = {
                                    attachments = attachments - rel
                                    com.hxy.codeforge.core.EnvKit.deleteOutboxFileIfStaged(context, rel)
                                },
                            )
                        }
                        if (attachments.size > 4) {
                            Text(
                                text = "+${attachments.size - 4}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.align(Alignment.CenterVertically),
                            )
                        }
                    }
                }
                // 从内置浏览器挑出来的页面元素：编号 + 元素摘要，× 撤掉。
                // 元素本身的信息在发送时随消息带给内核（见 ChatViewModel.buildWireText），
                // 这里只负责让用户看得见「挂了哪几个」。
                if (elementChips.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 8.dp, top = if (attachments.isEmpty()) 10.dp else 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        elementChips.take(4).forEach { el ->
                            ElementChipInline(
                                ref = el.ref,
                                summary = el.summary,
                                onRemove = { onRemoveElement(el.index) },
                            )
                        }
                        if (elementChips.size > 4) {
                            Text(
                                text = "+${elementChips.size - 4}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.align(Alignment.CenterVertically),
                            )
                        }
                    }
                }
                // 占位符须放在 decorationBox 内，外层叠 Text 会与 BasicTextField 基线错位
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 54.dp, max = (maxLines * 24 + 30).dp)
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                ) {
                    BasicTextField(
                        value = fieldValue,
                        onValueChange = {
                            editor = it
                            if (it.text != input) {
                                input = it.text
                                onDraftChange(sessionId, input)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        textStyle = inputTextStyle,
                        cursorBrush = SolidColor(Clay),
                        maxLines = maxLines,
                        // @token 染主色：只看颜色的视觉变换，不碰文字/偏移/组字区
                        visualTransformation = mentionTransform,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                        keyboardActions = KeyboardActions(),
                        decorationBox = { inner ->
                            Box {
                                if (input.isEmpty()) {
                                    Text(
                                        text = when {
                                            transcribing -> tr("正在转写…")
                                            listening -> tr("正在聆听…")
                                            // 运行中空输入：主按钮此时是「点按说话 · 长按打断」，
                                            // 手势是隐形的 —— 占位符是唯一能教会它的地方；
                                            // 已排队的转向则提醒「在等并入」，别让用户以为没发出去
                                            running -> if (steerQueued) {
                                                tr("转向已排队 · 当前步骤结束后并入")
                                            } else {
                                                tr("点按说话 · 长按打断当前任务")
                                            }
                                            else -> tr("与 CodeForge 对话…")
                                        },
                                        style = inputTextStyle,
                                        color = if (listening || transcribing) {
                                            Clay
                                        } else {
                                            palette.secondary
                                        },
                                    )
                                }
                                inner()
                            }
                        },
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircleIconButton(
                        glyph = Glyph.Plus,
                        label = tr("添加到对话"),
                        contentColor = palette.text,
                        backgroundColor = palette.chrome,
                    ) {
                        keyboard?.hide()
                        onAttachPanelChange(!attachPanelOpen)
                    }
                    Spacer(Modifier.width(6.dp))
                    // 权限盾牌：三档下拉就地切换（onPermissionChange → 内核 /api/perm）
                    PermissionShield(
                        mode = permissionMode,
                        tint = palette.text,
                        background = palette.chrome,
                        onSelect = onPermissionChange,
                    )
                    Spacer(Modifier.width(6.dp))
                    ModelPill(
                        model = model,
                        thinkingLabel = tr(ThinkingLevel.fromIndex(thinkingIndex).label),
                        titleColor = palette.text,
                        subColor = palette.secondary,
                        onClick = { sheet = "model" },
                    )
                    Spacer(Modifier.weight(1f))
                    MainButton(
                        running = running,
                        canSend = canSend,
                        hasContent = input.isNotBlank() || attachments.isNotEmpty(),
                        listening = listening,
                        transcribing = transcribing,
                        voiceBg = palette.text,
                        voiceFg = palette.solid,
                        // 必须使用普通 lambda 而非 ::doSend / ::toggleVoice，防止 FunctionReference.equals
                        // 在切会话/工作区后被 Compose 判定为未变化而永久锁死首个会话的 input 状态。
                        onSend = { doSend() },
                        onStop = onStop,
                        onVoice = { toggleVoice() },
                    )
                }
            }
        }

        // 附件面板（DeepSeek 式）：最近文件横滑可选 + 拍照/相册/文件三动作
        AnimatedVisibility(
            // 键盘一弹就瞬间消失，不能跑收起动画：外层 inset 已按完整键盘高度把
            // 输入卡顶上去，此时再 shrinkVertically 会先缩掉面板高度、卡片回落，
            // 视觉上是「先弹高再回落」的一次抽搐。键盘收起时仍走原来的收缩淡出。
            visible = attachPanelOpen && !imeVisible,
            enter = expandVertically(tween(180)) + fadeIn(tween(140)),
            exit = if (imeVisible) {
                ExitTransition.None
            } else {
                shrinkVertically(tween(160)) + fadeOut(tween(120))
            },
        ) {
            AttachPanel(
                selected = attachments,
                onToggle = { rel ->
                    attachments = if (rel in attachments) attachments - rel else attachments + rel
                },
                onPickImage = {
                    // 支持从相册直接挑选图片或视频（不再限制为仅图片）
                    imagePicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                    )
                },
                onEditPhoto = {
                    photoEditPicker.launch("image/*")
                },
                onPickFile = { filePicker.launch("*/*") },
                onTakePhoto = { takePhoto() },
                // 二级入口：先收起附件面板再开弹层，否则面板会被弹层压住看不到收起
                onOpenSkills = {
                    onAttachPanelChange(false)
                    sheet = "skills"
                },
                onOpenWorkspaceFiles = openWorkspaceFiles,
            )
        }

        // 语音状态行：聆听中 / 云端转写中常驻；错误提示短暂停留后自己消失。
        AnimatedVisibility(
            visible = listening || transcribing || voiceNotice != null,
            enter = fadeIn(tween(140)) + expandVertically(tween(160)),
            exit = fadeOut(tween(120)) + shrinkVertically(tween(140)),
        ) {
            val text = when {
                transcribing -> tr("正在转写…")
                listening -> tr("正在聆听，再点一次麦克风结束")
                else -> voiceNotice.orEmpty()
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = if (listening || transcribing) Clay else MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 18.dp, top = 6.dp),
            )
        }
    }

    if (sheet == "model") {
        // 四行式选择弹层（供应商/模型/思考强度/权限），子页水平推入过渡
        ModelPickerSheet(
            currentModel = model,
            // 选模型即让内核切通道（/api/models/apply）
            onModelSelect = {
                pickedModel = it
                // 换模型后供应商必须跟随新模型：清掉浏览定位用的覆盖值
                providerOverride = ""
                libraryModels.firstOrNull { m -> m.id == it || m.name == it }
                    ?.let { m ->
                        AppSettings.setLastModel(m.id)
                        onApplyModel(m.id)
                    }
                // 选中后立即关闭弹层（切换反馈走系统 Toast，系统层展示无遮挡）
                sheet = null
            },
            libraryModels = libraryModels,
            libraryProviders = libraryProviders,
            providerDetails = providerDetails,
            kernelModelId = kernelModelId,
            modelInLibrary = modelInLibrary,
            // 仅传真实派生值，避免将「未选择」占位串当成真实供应商
            currentProvider = provider,
            currentProviderId = effectiveProviderId,
            onProviderSelect = { providerOverride = it },
            thinkingIndex = thinkingIndex,
            onThinkingSelect = { thinkingIndex = it; AppSettings.setThinkingLevel(it) },
            permissionMode = permissionMode,
            // 选完权限也收起（同模型：不收起的话气泡提示会被弹层盖住）
            onPermissionChange = { m -> onPermissionChange(m); sheet = null },
            onDismiss = { sheet = null },
        )
    }

    if (sheet == "skills") {
        // 复用模型弹层的上拉框样式：技能 + 内置插件，点选即插入 @ 提及
        SkillsSheet(
            skills = skills,
            builtinPlugins = builtinPlugins,
            onPick = { token ->
                insertMention(token)
                sheet = null
            },
            onDismiss = { sheet = null },
        )
    }
}

/**
 * 引用相等语义的最新回调持有器：避免 Kotlin 局部函数引用（FunctionReference.equals 忽略捕获状态）
 * 在 rememberUpdatedState 的默认结构相等策略下被误判为未变化而卡死旧闭包。
 */
@Composable
private fun <T> rememberLatestRef(value: T): State<T> =
    remember { mutableStateOf(value, referentialEqualityPolicy()) }.apply { this.value = value }

/**
 * 主按钮（按优先级覆盖语音 / 打断 / 转向 steer / 发送）：
 * `listening` 点击收口，`running` 且空输入点按语音、长按 1s 打断（外圈圆弧进度），有内容时发送或并入当前轮。
 */
@Composable
private fun MainButton(
    running: Boolean,
    canSend: Boolean,
    hasContent: Boolean,
    listening: Boolean,
    transcribing: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onVoice: () -> Unit,
    // 黑/白/透明底上，深色声纹键会跟底色糊在一起 —— 由调用方把反色传进来
    voiceBg: Color = MaterialTheme.colorScheme.onBackground,
    voiceFg: Color = MaterialTheme.colorScheme.background,
) {
    val latestOnSend by rememberLatestRef(onSend)
    val latestOnStop by rememberLatestRef(onStop)
    val latestOnVoice by rememberLatestRef(onVoice)
    val state = when {
        listening -> "listening"
        running && !hasContent -> "stopVoice"
        canSend -> "send"
        transcribing -> "transcribing"
        else -> "voice"
    }

    AnimatedContent(
        targetState = state,
        transitionSpec = {
            (fadeIn(tween(160)) + scaleIn(tween(160), initialScale = 0.7f))
                .togetherWith(fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.7f))
        },
        label = "main-button",
    ) { target ->
        if (target == "stopVoice") {
            StopVoiceButton(
                onTapVoice = { latestOnVoice() },
                onStop = { latestOnStop() },
                voiceBg = voiceBg,
                voiceFg = voiceFg,
            )
        } else {
            val noop: () -> Unit = {}
            val onClick: () -> Unit = when (target) {
                "listening" -> { { latestOnVoice() } }
                "stop" -> { { latestOnStop() } }
                "send" -> { { latestOnSend() } }
                "transcribing" -> noop
                else -> { { latestOnVoice() } }
            }
            val bg = when (target) {
                "listening" -> Clay
                "stop" -> MaterialTheme.colorScheme.surfaceVariant
                "send" -> Clay
                else -> voiceBg
            }
            val fg = when (target) {
                "voice", "transcribing" -> voiceFg
                else -> Color.White
            }
            val desc = when (target) {
                "listening" -> tr("收口，结束听写")
                "stop" -> tr("停止当前任务")
                "send" -> tr("发送")
                "transcribing" -> tr("正在转写")
                else -> tr("语音输入")
            }
            // 绘制块（Canvas lambda）里不能调 composable，颜色在这里先取好
            val stopColor = MaterialTheme.colorScheme.onSurface

            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(bg, CircleShape)
                    .semantics { contentDescription = desc }
                    .noRippleClickable(onClick = onClick),
                contentAlignment = Alignment.Center,
            ) {
                when (target) {
                    "stop" -> Canvas(modifier = Modifier.size(15.dp)) {
                        drawRoundRect(
                            color = stopColor,
                            topLeft = Offset.Zero,
                            size = size,
                            cornerRadius = CornerRadius(size.width * 0.2f),
                        )
                    }

                    "send" -> Canvas(modifier = Modifier.size(18.dp)) {
                        val w = size.width
                        val h = size.height
                        drawLine(
                            color = fg,
                            start = Offset(w * 0.5f, h * 0.08f),
                            end = Offset(w * 0.5f, h * 0.9f),
                            strokeWidth = w * 0.14f,
                            cap = androidx.compose.ui.graphics.StrokeCap.Round,
                        )
                        drawLine(color = fg, start = Offset(w * 0.14f, h * 0.46f), end = Offset(w * 0.5f, h * 0.08f), strokeWidth = w * 0.14f, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                        drawLine(color = fg, start = Offset(w * 0.86f, h * 0.46f), end = Offset(w * 0.5f, h * 0.08f), strokeWidth = w * 0.14f, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                    }

                    else -> VoiceWaveform(color = fg, active = target == "listening")
                }
            }
        }
    }
}

/**
 * 运行中且输入为空的主按钮：tap = 开始语音，长按 1 秒 = 打断。
 *
 * 长按进度画在按钮外缘一圈（Clay 色弧，从顶部顺时针），既提示「正在积累打断」，
 * 也不会像变色那样让人误以为按钮换了功能。松手早于 1 秒 = 一次点按（开始语音）；
 * 满圈触发打断并给长按触觉反馈 —— 打断是破坏性动作，触觉确认不能省。
 */
@Composable
private fun StopVoiceButton(
    onTapVoice: () -> Unit,
    onStop: () -> Unit,
    voiceBg: Color,
    voiceFg: Color,
) {
    val latestOnTapVoice by rememberLatestRef(onTapVoice)
    val latestOnStop by rememberLatestRef(onStop)
    val haptic = LocalHapticFeedback.current
    var progress by remember { mutableStateOf(0f) }
    var fired by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .size(40.dp)
            .background(voiceBg, CircleShape)
            .semantics { contentDescription = tr("语音输入") }
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        fired = false
                        // 进度循环放子协程：release 时 cancel，提前松手不会误触发打断。
                        // onPress 的 receiver（PressGestureScope）不是 CoroutineScope，
                        // launch 必须包进 coroutineScope，与 tryAwaitRelease 并行。
                        coroutineScope {
                            val loop = launch {
                                val start = System.nanoTime()
                                while (isActive) {
                                    withFrameNanos { now ->
                                        progress = ((now - start) / 1_000_000_000f).coerceIn(0f, 1f)
                                    }
                                    if (progress >= 1f) break
                                }
                                if (progress >= 1f && !fired) {
                                    fired = true
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    latestOnStop()
                                }
                            }
                            tryAwaitRelease()
                            loop.cancel()
                            progress = 0f
                        }
                        // 没按满一圈 = 一次点按 → 开始语音
                        if (!fired) latestOnTapVoice()
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        if (progress > 0f) {
            Canvas(modifier = Modifier.size(40.dp)) {
                drawArc(
                    color = Clay,
                    startAngle = -90f,
                    sweepAngle = 360f * progress,
                    useCenter = false,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(
                        width = 3.dp.toPx(),
                        cap = androidx.compose.ui.graphics.StrokeCap.Round,
                    ),
                )
            }
        }
        VoiceWaveform(color = voiceFg, active = false)
    }
}

/**
 * 声纹动画：四根错峰起伏的竖条。[active]（聆听中）时振幅加大、节奏加快，
 * 从「提示可以说话」变成「正在收音」。
 */
@Composable
private fun VoiceWaveform(color: Color, active: Boolean = false) {
    val transition = rememberInfiniteTransition(label = "waveform")
    val period = if (active) 300 else 520
    // 动画值必须收集在 Composable 层 —— Canvas 的绘制块不是 composable 上下文
    val p0 by transition.animateFloat(0.55f, 1f, infiniteRepeatable(tween(period), RepeatMode.Reverse), label = "wf-0")
    val p1 by transition.animateFloat(0.55f, 1f, infiniteRepeatable(tween(period, delayMillis = period / 4), RepeatMode.Reverse), label = "wf-1")
    val p2 by transition.animateFloat(0.55f, 1f, infiniteRepeatable(tween(period, delayMillis = period / 2), RepeatMode.Reverse), label = "wf-2")
    val p3 by transition.animateFloat(0.55f, 1f, infiniteRepeatable(tween(period, delayMillis = 3 * period / 4), RepeatMode.Reverse), label = "wf-3")
    val phases = listOf(p0, p1, p2, p3)

    Canvas(modifier = Modifier.size(width = 17.dp, height = 15.dp)) {
        val barW = size.width * 0.16f
        val gap = size.width * 0.13f
        // 聆听中把基线整体抬起来：视觉能量随状态升一档
        val lift = if (active) 1.35f else 1f
        val base = listOf(0.5f, 0.95f, 0.7f, 0.4f)
        phases.forEachIndexed { i, phase ->
            val barH = (size.height * base[i] * phase * lift).coerceAtMost(size.height)
            val x = i * (barW + gap)
            drawRoundRect(
                color = color,
                topLeft = Offset(x, (size.height - barH) / 2f),
                size = androidx.compose.ui.geometry.Size(barW, barH),
                cornerRadius = CornerRadius(barW / 2f),
            )
        }
    }
}

// 底行控件

@Composable
private fun CircleIconButton(
    glyph: Glyph,
    label: String,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    backgroundColor: Color = MaterialTheme.colorScheme.surfaceVariant,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .background(backgroundColor, CircleShape)
            .noRippleClickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        GlyphIcon(
            glyph = glyph,
            size = 17.dp,
            color = contentColor,
        )
    }
}

@Composable
private fun ModelPill(
    model: String,
    thinkingLabel: String,
    enabled: Boolean = true,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    subColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .heightIn(min = 36.dp)
            .clip(RoundedCornerShape(18.dp))
            .noRippleClickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = model,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = if (enabled) {
                    titleColor
                } else {
                    // 锁住时整颗胶囊压暗：测试模型不吃供应商配置，改也改不动
                    titleColor.copy(alpha = 0.38f)
                },
            )
            Text(
                text = " $thinkingLabel",
                style = MaterialTheme.typography.labelMedium,
                color = if (enabled) {
                    subColor
                } else {
                    subColor.copy(alpha = 0.38f)
                },
            )
        }
    }
}

// 编辑提示条
/**
 * 编辑重发提示条。编辑态下内核会截断这条消息之后的轮次并回退文件改动，
 * 这件事不写出来用户不知道 —— 点了发送才发现后面的对话没了。
 */
@Composable
private fun EditPromptBar(canSend: Boolean, onCancel: () -> Unit, onSend: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = tr("正在编辑这条消息"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = tr("发送将丢弃其后的对话与文件改动"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = tr("取消"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .noRippleClickable(onClick = onCancel)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
            Text(
                text = tr("发送"),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = if (canSend) Clay else Clay.copy(alpha = 0.4f),
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .noRippleClickable(enabled = canSend, onClick = onSend)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
}

// @ 提及高亮

/**
 * @ 提及染色。
 *
 * 用 [VisualTransformation] 而不是「输入文字透明 + 镜像 Text 叠层」：镜像层要让
 * 输入文字透明才看得见它自己的颜色，而中文输入法的组字区（composing region）
 * 也吃同一个文字色 —— 拼音打到一半整行看不见，等于没法用。视觉变换只给
 * @token 换颜色，文字、换行、光标、选区、组字全部按原样走。
 */
private fun mentionHighlight(mentionColor: Color): VisualTransformation =
    VisualTransformation { text ->
        val raw = text.text
        val annotated = buildAnnotatedString {
            append(raw)
            var i = 0
            while (i < raw.length) {
                var at = -1
                for (k in i until raw.length) {
                    if (raw[k] == '@' || raw[k] == '＠') {
                        at = k
                        break
                    }
                }
                if (at < 0) break
                var end = at + 1
                while (end < raw.length && !raw[end].isWhitespace()) end++
                // 行首、空白后、中文等非 ASCII 字符后都算提及（中文行文常不敲空格）；
                // ASCII 字母数字后的 @ 视为邮箱/装饰符，不染色
                val prev = if (at == 0) null else raw[at - 1]
                val boundary = prev == null || prev.isWhitespace() || prev.code > 0x7F
                if (boundary && end > at + 1) {
                    addStyle(SpanStyle(color = mentionColor, fontWeight = FontWeight.Medium), at, end)
                }
                i = end
            }
        }
        TransformedText(annotated, OffsetMapping.Identity)
    }

/**
 * 从光标前文本解析 @ 提及查询（纯函数）：
 * - 触发符兼容半角 '@' 与全角 '＠'（中文输入法常见）；
 * - 不要求 '@' 前有空格：中文行文里「帮我@微信」也能触发；
 * - 光标前最后一个触发符之后出现空白 → 不再处于提及中（返回 null）。
 */
internal fun extractMentionQuery(text: String, cursor: Int): String? {
    val end = cursor.coerceIn(0, text.length)
    val before = text.substring(0, end)
    val at = before.indexOfLast { it == '@' || it == '＠' }
    if (at < 0) return null
    val query = before.substring(at + 1)
    if (query.any { it.isWhitespace() }) return null
    return query
}

/** 一条 @ 候选：token 是插入的字符（不含 @），title/description 是展示用。 */
internal fun completeMention(fieldValue: TextFieldValue, token: String): TextFieldValue {
    val input = fieldValue.text
    val cursor = fieldValue.selection.min
    val tailToken = input.take(cursor).takeLastWhile { !it.isWhitespace() }
    // 触发符兼容半角 @ 与全角 ＠；且允许「文字@查询」不空格触发（替换从 @ 开始）
    val atIdx = tailToken.indexOfLast { it == '@' || it == '＠' }
    val completing = atIdx >= 0
    val prefix = input.take(if (completing) cursor - (tailToken.length - atIdx) else cursor)
    val afterSelection = input.drop(fieldValue.selection.max)
    val tokenEnd = afterSelection.takeWhile { !it.isWhitespace() }
    val suffix = if (completing && fieldValue.selection.collapsed && tokenEnd.isNotEmpty() &&
        token.startsWith(tailToken.drop(1) + tokenEnd, ignoreCase = true)
    ) afterSelection.drop(tokenEnd.length) else afterSelection
    // 从「Skills 和技能」点进来时不一定正好停在 @ 上：前面补一个空格，
    // 否则会粘成「你好@plan」
    val sep = if (prefix.isEmpty() || prefix.last().isWhitespace()) "" else " "
    val inserted = prefix + sep + "@" + token + " "
    val text = inserted + suffix.removePrefix(" ")
    return TextFieldValue(text, TextRange(inserted.length))
}

private data class MentionCandidate(
    val token: String,
    val title: String,
    val description: String,
    val kind: String,
)

@Composable
private fun MentionSuggestionRow(candidate: MentionCandidate, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .noRippleClickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "@" + candidate.token,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = Clay,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 140.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = listOf(candidate.title, candidate.description)
                .filter { it.isNotBlank() && it != candidate.token }
                .distinct()
                .joinToString(" · "),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = tr(candidate.kind),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
        )
    }
}

// 权限盾牌

/** 盾牌图标：轮廓常显，自主模式填充实心（一眼看出「不用问」）。 */
@Composable
private fun ShieldGlyph(color: Color, filled: Boolean) {
    Canvas(modifier = Modifier.size(15.dp)) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.5f, h * 0.05f)
            lineTo(w * 0.92f, h * 0.24f)
            lineTo(w * 0.92f, h * 0.54f)
            cubicTo(w * 0.92f, h * 0.82f, w * 0.72f, h * 0.94f, w * 0.5f, h * 0.97f)
            cubicTo(w * 0.28f, h * 0.94f, w * 0.08f, h * 0.82f, w * 0.08f, h * 0.54f)
            lineTo(w * 0.08f, h * 0.24f)
            close()
        }
        if (filled) {
            drawPath(path, color)
        } else {
            drawPath(path, color, style = Stroke(width = w * 0.11f))
        }
    }
}

private fun permissionHint(mode: PermissionMode): String = when (mode) {
    PermissionMode.ReadOnly -> tr("只看不改")
    PermissionMode.Ask -> tr("改动前先问")
    PermissionMode.Auto -> tr("自主执行")
}

/**
 * 权限盾牌 + 三档下拉。盾牌本身常驻在输入卡底行左侧，点开即切档；
 * 选择结果走 [onSelect] → `ChatViewModel.setPermissionMode` → 内核 `/api/perm`。
 */
@Composable
private fun PermissionShield(
    mode: PermissionMode,
    tint: Color,
    background: Color,
    onSelect: (PermissionMode) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(background, CircleShape)
                .noRippleClickable { open = true },
            contentAlignment = Alignment.Center,
        ) {
            ShieldGlyph(
                // 只读档压暗：这一档最安全，视觉上也该最「轻」
                color = if (mode == PermissionMode.ReadOnly) tint.copy(alpha = 0.55f) else tint,
                filled = mode == PermissionMode.Auto,
            )
        }
        // 显式给本项目暖色主题色：默认菜单容器走 M3 的 surfaceContainer 色板，
        // 与本项目 surface/outlineVariant 不是一个体系，展开时会突然变灰一块
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 1f),
            tonalElevation = 0.dp,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            PermissionMode.entries.forEach { m ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(tr(m.label), style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = permissionHint(m),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    trailingIcon = {
                        if (m == mode) {
                            GlyphIcon(glyph = Glyph.Check, size = 14.dp, color = Clay)
                        }
                    },
                    colors = MenuDefaults.itemColors(
                        textColor = MaterialTheme.colorScheme.onSurface,
                        trailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                    onClick = {
                        open = false
                        onSelect(m)
                    },
                )
            }
        }
    }
}

// 外观与上下文细线

/** 输入卡配色：容器 / 底行按钮底色 / 不透明等价色 / 描边 / 正文 / 次要文字 / @ 高亮。 */
private data class ComposerColors(
    val container: Color,
    val chrome: Color,
    val solid: Color,
    val border: Color,
    val text: Color,
    val secondary: Color,
    val mention: Color,
)

/** 解析手填文字颜色值（支持 `#RRGGBB` / `#AARRGGBB`，可省略 `#`）。 */
private fun parseColorPref(raw: String): Color? {
    val hex = raw.trim().removePrefix("#")
    if (hex.length != 6 && hex.length != 8) return null
    return runCatching {
        val v = hex.toLong(16)
        Color(if (hex.length == 8) v else 0xFF000000L or v)
    }.getOrNull()
}

/**
 * 解析输入卡外观：
 *  - 黑/白两档直接给定容器与反色文字（用户手填的颜色仍然优先）；
 *  - 透明档只留描边，文字跟随主题层判出的颜色；
 *  - 默认档跟随主题配色，有背景图时卡面留一点透明让背景透出来。
 */
@Composable
private fun rememberComposerColors(): ComposerColors {
    val style = AppSettings.inputBoxStyle.value
    val hasImage = AppSettings.backgroundImagePath.value.isNotBlank()
    val overrideColor = parseColorPref(AppSettings.textColorOverride.value)
    // 主题层在背景图偏暗时会把这里置成白字（或直接给出用户手填的颜色）
    val localText = LocalAppTextColor.current

    val themeSurface = MaterialTheme.colorScheme.surface
    val themeVariant = MaterialTheme.colorScheme.surfaceVariant
    val themeText = MaterialTheme.colorScheme.onSurface
    val themeBorder = MaterialTheme.colorScheme.outlineVariant

    val text = overrideColor ?: localText ?: themeText

    return when (style) {
        "black" -> {
            val ink = overrideColor ?: Color(0xFFECEBE7)
            ComposerColors(
                container = Color(0xFF131315),
                chrome = Color(0xFF26262A),
                solid = Color(0xFF131315),
                border = Color(0xFF33333A),
                text = ink,
                secondary = ink.copy(alpha = 0.6f),
                mention = Clay,
            )
        }

        "white" -> {
            val ink = overrideColor ?: Color(0xFF1F1F1D)
            ComposerColors(
                container = Color(0xFFFFFFFF),
                chrome = Color(0xFFF1F0EC),
                solid = Color(0xFFFFFFFF),
                border = Color(0xFFD8D5CC),
                text = ink,
                secondary = ink.copy(alpha = 0.6f),
                mention = Clay,
            )
        }

        "clear" -> ComposerColors(
            container = Color.Transparent,
            chrome = themeVariant.copy(alpha = 0.55f),
            solid = themeSurface,
            border = themeBorder,
            text = text,
            secondary = text.copy(alpha = 0.6f),
            mention = Clay,
        )

        else -> ComposerColors(
            // 有背景图时留一点透：完全遮住的话用户设了背景也看不到
            container = themeSurface.copy(alpha = if (hasImage) 0.92f else 1f),
            chrome = themeVariant,
            solid = themeSurface,
            border = themeBorder,
            text = text,
            secondary = text.copy(alpha = 0.6f),
            mention = Clay,
        )
    }
}

/** 上下文占用进度线：沿输入卡外圈绘制至 percent 处。 */
private fun Modifier.contextRing(usage: ContextUsage?, progress: Float): Modifier =
    if (usage == null) {
        this
    } else {
        this.drawWithContent {
            drawContent()
            val stroke = 1.6.dp.toPx()
            val inset = stroke / 2f
            val cardW = size.width - stroke
            val cardH = size.height - stroke
            if (cardW <= 0f || cardH <= 0f) return@drawWithContent
            val radius = (28.dp.toPx() - inset).coerceAtLeast(0f)
            val topLeftPx = Offset(inset, inset)
            val sizePx = Size(cardW, cardH)
            val color = when (usage.severity) {
                ContextSeverity.Danger -> Color(0xFFD25757)
                ContextSeverity.Warn -> Color(0xFFD97706)
                ContextSeverity.Normal -> Clay
            }
            drawRoundRect(
                color = color.copy(alpha = 0.14f),
                topLeft = topLeftPx,
                size = sizePx,
                cornerRadius = CornerRadius(radius, radius),
                style = Stroke(width = stroke),
            )
            drawRingProgress(topLeftPx, sizePx, radius, progress.coerceIn(0f, 1f), color, stroke)
        }
    }

/**
 * 圆角矩形周长进度。不用 Path/PathMeasure：PathMeasure.getSegment 在部分
 * Compose 版本上是实验 API，而这里只需要画四条直边 + 四段四分之一圆。
 */
private fun DrawScope.drawRingProgress(
    topLeft: Offset,
    box: Size,
    radius: Float,
    fraction: Float,
    color: Color,
    strokeWidth: Float,
) {
    if (fraction <= 0f) return
    val r = radius.coerceAtMost(min(box.width, box.height) / 2f)
    val edgeH = (box.width - 2 * r).coerceAtLeast(0f)
    val edgeV = (box.height - 2 * r).coerceAtLeast(0f)
    val arcLen = (PI * r).toFloat() / 2f
    val total = 2 * edgeH + 2 * edgeV + 4 * arcLen
    if (total <= 0f) return

    var quota = fraction * total
    val x0 = topLeft.x
    val y0 = topLeft.y
    val right = x0 + box.width
    val bottom = y0 + box.height
    val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round)

    fun line(from: Offset, to: Offset, length: Float) {
        if (quota <= 0f || length <= 0f) return
        val take = min(quota, length)
        val t = take / length
        drawLine(
            color = color,
            start = from,
            end = Offset(from.x + (to.x - from.x) * t, from.y + (to.y - from.y) * t),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round,
        )
        quota -= take
    }

    fun arc(cornerTopLeft: Offset, startAngle: Float) {
        if (quota <= 0f || arcLen <= 0f) return
        val sweep = (quota / arcLen).coerceAtMost(1f) * 90f
        drawArc(
            color = color,
            startAngle = startAngle,
            sweepAngle = sweep,
            useCenter = false,
            topLeft = cornerTopLeft,
            size = Size(2 * r, 2 * r),
            style = stroke,
        )
        quota -= min(quota, arcLen)
    }

    line(Offset(x0 + r, y0), Offset(right - r, y0), edgeH)
    arc(Offset(right - 2 * r, y0), -90f)
    line(Offset(right, y0 + r), Offset(right, bottom - r), edgeV)
    arc(Offset(right - 2 * r, bottom - 2 * r), 0f)
    line(Offset(right - r, bottom), Offset(x0 + r, bottom), edgeH)
    arc(Offset(x0, bottom - 2 * r), 90f)
    line(Offset(x0, bottom - r), Offset(x0, y0 + r), edgeV)
    arc(Offset(x0, y0), 180f)
}

