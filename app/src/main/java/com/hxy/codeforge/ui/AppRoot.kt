package com.hxy.codeforge.ui

import androidx.activity.compose.BackHandler
import com.hxy.codeforge.ui.settings.AppSettings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hxy.codeforge.ui.chat.BackgroundTasksSheet
import com.hxy.codeforge.ui.chat.Composer
import com.hxy.codeforge.ui.chat.GoalStrip
import com.hxy.codeforge.ui.chat.LocalAttachmentRoot
import com.hxy.codeforge.ui.chat.MessageList
import com.hxy.codeforge.ui.chat.SubagentBar
import com.hxy.codeforge.netinspect.NetTrafficStore
import com.hxy.codeforge.ui.browser.BrowserController
import com.hxy.codeforge.ui.browser.BrowserOverlay
import com.hxy.codeforge.ui.browser.LocalBrowserController
import com.hxy.codeforge.ui.common.Glyph
import com.hxy.codeforge.ui.common.GlyphIcon
import com.hxy.codeforge.ui.common.FlameMark
import com.hxy.codeforge.ui.common.WindowMode
import com.hxy.codeforge.ui.common.currentWindowMode
import com.hxy.codeforge.ui.common.isLandscape
import com.hxy.codeforge.ui.common.noRippleClickable
import com.hxy.codeforge.ui.files.FileManagerSheet
import com.hxy.codeforge.ui.sessions.GlobalSearchPanel
import com.hxy.codeforge.ui.sessions.McpSidebarPanel
import com.hxy.codeforge.ui.sessions.NewProjectPanel
import com.hxy.codeforge.ui.sessions.ProjectActionsSheet
import com.hxy.codeforge.ui.sessions.SessionActionsSheet
import com.hxy.codeforge.ui.sessions.SessionPane
import com.hxy.codeforge.ui.settings.SettingsSheet
import com.hxy.codeforge.ui.theme.Clay
import com.hxy.codeforge.ui.theme.ClayDeep
import com.hxy.codeforge.core.EnvKit
import com.hxy.codeforge.phone.PendingPhoneConfirmation
import com.hxy.codeforge.phone.PhoneConfirmationGate
import com.hxy.codeforge.phone.PhoneTaskController
import com.hxy.codeforge.phone.PhoneTaskState
import com.hxy.codeforge.phone.PhoneTaskStatus
import com.hxy.codeforge.ui.theme.SerifDisplay
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Calendar
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.common.trf

/**
 * 应用根布局。
 *
 * ## 横屏策略：系统原生横竖屏旋转 + 按当前窗口宽高比切分布局
 *
 * 不锁 Activity 方向（由设置开关在 `SCREEN_ORIENTATION_UNSPECIFIED` 与
 * `SCREEN_ORIENTATION_PORTRAIT` 间切换），输入法、三点菜单与底部弹层随系统
 * 窗口原生同步旋转；[currentWindowMode] 在竖屏进入单栏抽屉、在横屏切到双栏。
 *
 * ## 空态与对话态
 *
 * 没有消息时显示极简问候页（星标 + 轮换问候语），有消息时交叉淡入
 * 消息列表 —— [AnimatedContent] 只切换中间那块区域，顶栏与输入卡保持原位，
 * 视觉上输入框像是从问候页「长」进对话页的。
 */
@Composable
fun CodeForgeApp(viewModel: ChatViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val phoneTask by PhoneTaskController.state.collectAsStateWithLifecycle()
    val pendingPhoneConfirm by PhoneConfirmationGate.pending.collectAsStateWithLifecycle()
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var settingsInitialPage by rememberSaveable { mutableStateOf<String?>(null) }
    var showFileManager by rememberSaveable { mutableStateOf(false) }
    var fileManagerInitialRoot by rememberSaveable { mutableStateOf("CURRENT") }
    var fileManagerPickerMode by rememberSaveable { mutableStateOf(false) }
    val openSettingsRoot: () -> Unit = {
        settingsInitialPage = null
        showSettings = true
    }
    val openVoiceSettings: () -> Unit = {
        settingsInitialPage = "voice"
        showSettings = true
    }
    val openFileTransferSettings: () -> Unit = {
        viewModel.dismissBanner()
        settingsInitialPage = "transfer"
        showSettings = true
    }
    val openFileManager: (String) -> Unit = { rootKey ->
        fileManagerInitialRoot = rootKey
        fileManagerPickerMode = false
        showFileManager = true
    }
    var sessionActions by remember { mutableStateOf<com.hxy.codeforge.model.SessionItem?>(null) }
    var projectActions by remember { mutableStateOf<com.hxy.codeforge.model.ProjectItem?>(null) }
    var showTodos by rememberSaveable { mutableStateOf(false) }
    // 后台脚本任务面板：从顶栏三点菜单进入（任务归内核进程，切会话不丢）
    var showTasks by rememberSaveable { mutableStateOf(false) }
    // 侧栏浮层："" = 会话主侧栏，mcp = MCP 面板，search = 会话与对话联合搜索（都铺满侧栏）
    var sidebarPage by rememberSaveable { mutableStateOf("") }
    // 退出动画期间 sidebarPage 已被清空：记住最后一个非空面板，否则 when 匹配不到分支，180ms 滑出会变成瞬间消失
    var sidebarShownPage by remember { mutableStateOf("") }
    LaunchedEffect(sidebarPage) { if (sidebarPage.isNotEmpty()) sidebarShownPage = sidebarPage }
    val sidebarVisiblePage = if (sidebarPage.isNotEmpty()) sidebarPage else sidebarShownPage
    var showNewProject by rememberSaveable { mutableStateOf(false) }
    var pickedWorkspace by rememberSaveable { mutableStateOf("") }

    // 内置浏览器控制器：消息流里的 HTML 块与链接卡通过它唤起全屏浏览器。
    // 用 CompositionLocal 往下传，是因为渲染树中间隔了好几层 Composable。
    val browserController = remember {
        BrowserController().apply {
            paneFraction = com.hxy.codeforge.ui.settings.AppSettings.browserPaneFraction.value
        }
    }
    val chatUiActions = remember(viewModel) {
        com.hxy.codeforge.ui.chat.ChatUiActions(
            onSend = { text -> viewModel.send(text) },
            onPrefill = { text -> viewModel.prefillInput(text) },
            onToast = { msg -> viewModel.toast(msg) },
        )
    }

    // 附件与媒体相对路径根：须与 ChatViewModel.applySessionSpace 优先级一致，确保缩略图与播放器路径同源
    val appCtx = androidx.compose.ui.platform.LocalContext.current
    val attachmentRoot = remember(state.currentSessionId, state.sessions, state.currentWorkspace) {
        state.sessions.firstOrNull { it.id == state.currentSessionId }
            ?.workspace?.takeIf { it.isNotBlank() }
            ?: state.currentWorkspace.takeIf { it.isNotBlank() }
            ?: EnvKit.inboxSpace(appCtx).absolutePath
    }

    val openNewProject: () -> Unit = {
        // 总是允许打开新建/选目录面板：不能因当前项目还是空白会话就堵死去「全部工作区」或自定义目录建项目的入口
        pickedWorkspace = ""
        showNewProject = true
    }

    // 输入卡「＋ → 当前目录的文件」：打开统一文件管理器（默认聚焦当前工作区）
    val openWorkspaceFiles: () -> Unit = {
        openFileManager("CURRENT")
    }

    // 用系统浏览器打开链接（内置浏览器的「系统浏览器」入口与链接卡的默认点按共用）
    val openInSystemBrowser: (String) -> Unit = { url ->
        runCatching {
            val intent = android.content.Intent(
                android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse(url),
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            appCtx.startActivity(intent)
        }.onFailure {
            viewModel.toast(tr("没有可用的浏览器"), isError = true)
        }
    }

    CompositionLocalProvider(
        LocalAttachmentRoot provides attachmentRoot,
        LocalBrowserController provides browserController,
        com.hxy.codeforge.ui.chat.LocalChatUiActions provides chatUiActions,
    ) {
    com.hxy.codeforge.ui.theme.AppBackground(Modifier.fillMaxSize()) {
    Box(Modifier.fillMaxSize()) {
        // 跟随系统原生旋转：竖屏单栏，横屏切双栏（输入法与弹层随系统同步旋转）
        val mode = currentWindowMode()
        // 右栏只在横屏双栏可用；竖屏的「打开」仍走整屏浮层
        LaunchedEffect(mode) { browserController.rightPaneAvailable = mode != WindowMode.Compact }
        Box(Modifier.fillMaxSize()) {
            when (mode) {
                WindowMode.Compact -> CompactLayout(
                    state,
                    viewModel,
                    phoneTask = phoneTask,
                    onOpenSettings = openSettingsRoot,
                    onOpenVoiceSettings = openVoiceSettings,
                    onOpenFileTransfer = openFileTransferSettings,
                    onSessionLongPress = { sessionActions = it },
                    onNewProject = openNewProject,
                    onOpenMcp = { sidebarPage = "mcp" },
                    onOpenSearch = { sidebarPage = "search" },
                    onProjectLongPress = { projectActions = it },
                    onOpenTodos = {
                        viewModel.refreshTodos()
                        showTodos = true
                    },
                    onOpenTasks = { showTasks = true },
                    onOpenWorkspaceFiles = openWorkspaceFiles,
                )
                WindowMode.Medium, WindowMode.Expanded ->
                    TwoPaneLayout(
                        state,
                        viewModel,
                        mode,
                        browserController = browserController,
                        phoneTask = phoneTask,
                        onOpenSettings = openSettingsRoot,
                        onOpenVoiceSettings = openVoiceSettings,
                        onOpenFileTransfer = openFileTransferSettings,
                        onSessionLongPress = { sessionActions = it },
                        onNewProject = openNewProject,
                        onOpenMcp = { sidebarPage = "mcp" },
                        onOpenSearch = { sidebarPage = "search" },
                        onProjectLongPress = { projectActions = it },
                        onOpenTodos = {
                            viewModel.refreshTodos()
                            showTodos = true
                        },
                        onOpenTasks = { showTasks = true },
                        onOpenWorkspaceFiles = openWorkspaceFiles,
                    )
            }

            // 不用 fadeIn/fadeOut：整层做 alpha 渐变会在进退场帧里把底层侧栏与聊天内容透出来叠字。
            AnimatedVisibility(
                visible = sidebarPage.isNotEmpty(),
                enter = slideInHorizontally(tween(200)) { -it },
                exit = slideOutHorizontally(tween(180)) { -it },
                modifier = Modifier.fillMaxSize(),
            ) {
                when (sidebarVisiblePage) {
                    "mcp" -> McpSidebarPanel(vm = viewModel, onClose = { sidebarPage = "" })
                    "search" -> GlobalSearchPanel(
                        vm = viewModel,
                        onClose = { sidebarPage = "" },
                        onSelectSession = { id ->
                            viewModel.switchSession(id)
                            sidebarPage = ""
                        },
                        onSelectProject = { workspace ->
                            viewModel.switchProject(workspace)
                            sidebarPage = ""
                        },
                        onOpenFiles = {
                            sidebarPage = ""
                            openWorkspaceFiles()
                        },
                        onOpenSettings = {
                            sidebarPage = ""
                            openSettingsRoot()
                        },
                    )
                }
            }
        }

        // 浮层打开时返回键先收浮层（抽屉自己的 BackHandler 在 CompactLayout 里）
        BackHandler(enabled = sidebarPage.isNotEmpty()) {
            sidebarPage = ""
        }

        // 首启「环境准备中」遮罩：模型解压期间盖住整屏，完成自动消失。
        // 放在旋转层外 —— 准备阶段还没到讲横竖屏的时候。
        EnvPreparingOverlay()

        if (showSettings) {
            SettingsSheet(
                vm = viewModel,
                onDismiss = {
                    showSettings = false
                    settingsInitialPage = null
                },
                initialPage = settingsInitialPage,
                onOpenFileManager = { rootKey ->
                    showSettings = false
                    settingsInitialPage = null
                    openFileManager(rootKey)
                },
            )
        }

        if (showFileManager) {
            FileManagerSheet(
                activeWorkspaceRoot = attachmentRoot,
                activeWorkspaceLabel = state.currentWorkspaceName.ifBlank { tr("应用私有空间") },
                initialRoot = fileManagerInitialRoot,
                projects = state.projects,
                pickerMode = fileManagerPickerMode,
                onPickDirectory = { dir ->
                    pickedWorkspace = dir.absolutePath
                    showFileManager = false
                    fileManagerPickerMode = false
                    showNewProject = true
                },
                onOpenFolderAsProject = { dir ->
                    viewModel.openDirectoryAsProject(dir)
                    showFileManager = false
                },
                onQuoteToChat = { pathForChat -> viewModel.quoteFileToInput(pathForChat) },
                onAttachToChat = { file -> viewModel.attachFileToInput(file, attachmentRoot) },
                onAttachFilesToChat = { files -> viewModel.attachFilesToInput(files, attachmentRoot) },
                onNotify = { text, isError -> viewModel.toast(text, isError) },
                onDismiss = {
                    val wasPicker = fileManagerPickerMode
                    showFileManager = false
                    fileManagerPickerMode = false
                    if (wasPicker) showNewProject = true
                },
            )
        }

        sessionActions?.let { session ->
            SessionActionsSheet(
                session = session,
                vm = viewModel,
                onDismiss = { sessionActions = null },
            )
        }

        projectActions?.let { project ->
            ProjectActionsSheet(
                project = project,
                vm = viewModel,
                onDismiss = { projectActions = null },
            )
        }

        if (showNewProject) {
            NewProjectPanel(
                initialWorkspace = pickedWorkspace,
                defaultPermission = state.permissionMode,
                onCreate = { name, workspace, permission ->
                    viewModel.createProject(name, workspace, permission)
                    showNewProject = false
                    pickedWorkspace = ""
                },
                onPickFolder = {
                    // 统一从「全部工作区（$CELL/workspace）」打开目录选择器，不再另起旧文件树从根目录兜圈子
                    showNewProject = false
                    fileManagerInitialRoot = "WORKSPACES"
                    fileManagerPickerMode = true
                    showFileManager = true
                },
                onDismiss = { showNewProject = false },
            )
        }

        // 任务清单：从右上角三点菜单进来，打开时主动拉一次并随 todo 帧实时更新
        if (showTodos) {
            com.hxy.codeforge.ui.chat.TaskListDialog(
                todos = state.todos,
                onDismiss = { showTodos = false },
            )
        }

        // 后台脚本任务：打开期间面板自己按 1s 轮询 /api/tasks
        if (showTasks) {
            BackgroundTasksSheet(
                tasks = state.tasks,
                onRefresh = viewModel::refreshTasks,
                onStart = viewModel::startTask,
                onKill = viewModel::killTask,
                onDismiss = { showTasks = false },
                // 错误同时在面板内显示一份（系统 Toast 由系统层展示，盖过弹层）。
                // 只传 error 横幅：成功提示走列表本身，避免把「已启动」染成红色。
                banner = state.banner?.takeIf { it.isError }?.text,
            )
        }

        // 内置浏览器：整屏盖住所有内容，放在最外层。
        // 选中元素 → 登记到对话（元素序号由 ViewModel 分配）。
        browserController.target?.let { target ->
            BrowserOverlay(
                target = target,
                onClose = { browserController.close() },
                onElementAdded = { el -> viewModel.addElement(el) },
                onOpenExternal = { url -> openInSystemBrowser(url) },
            )
        }

        // 入站批量文件分享 / 一键透传确认弹层（不透明实底，防壁纸透字）
        state.incomingShare?.let { incoming ->
            IncomingShareDialog(
                share = incoming,
                workspaceName = state.currentWorkspaceName.ifBlank { tr("当前工作区") },
                onImportOnly = { viewModel.importIncomingShareToWorkspace(quoteToInput = false) },
                onImportAndQuote = { viewModel.importIncomingShareToWorkspace(quoteToInput = true) },
                onAttachToChat = { viewModel.attachIncomingShareToComposer() },
                onDismiss = { viewModel.dismissIncomingShare() },
            )
        }

        // 手机操控高风险动作确认弹窗（不透明实底，防壁纸模式下透字）
        pendingPhoneConfirm?.let { req ->
            PhoneConfirmationDialog(
                request = req,
                onDecide = { allow -> PhoneConfirmationGate.resolve(req.id, allow) },
            )
        }
    }
    }
    }
}

/**
 * 首次启动的环境准备遮罩（proot/Alpine 兼容环境）。
 * 失败时不阻塞主界面，可在设置页查看原因并重试。
 */
@Composable
private fun EnvPreparingOverlay() {
    val env by EnvKit.status.collectAsStateWithLifecycle()
    val envPrep = env as? EnvKit.Status.Preparing
    val envPct = envPrep?.percent
    val visible = envPct != null

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(200)),
        exit = fadeOut(tween(280)),
    ) {
        val percent = envPct ?: 0
        val fill by animateFloatAsState(
            targetValue = percent / 100f,
            animationSpec = tween(240),
            label = "prep-fill",
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(horizontal = 48.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            FlameMark(size = 52.dp, color = Clay, deepColor = ClayDeep, animated = true)
            Spacer(Modifier.height(22.dp))
            Text(
                text = tr("环境准备中"),
                style = SerifDisplay.copy(fontSize = 22.sp),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "${envPrep?.step ?: ""} $percent%",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, bottom = 18.dp),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction = fill)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Clay),
                )
            }
            Text(
                text = "$percent%",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

// 竖屏单栏

@Composable
private fun CompactLayout(
    state: ChatUiState,
    vm: ChatViewModel,
    phoneTask: PhoneTaskState,
    onOpenSettings: () -> Unit,
    onOpenVoiceSettings: () -> Unit,
    onOpenFileTransfer: () -> Unit,
    onSessionLongPress: (com.hxy.codeforge.model.SessionItem) -> Unit,
    onNewProject: () -> Unit,
    onOpenMcp: () -> Unit,
    onOpenSearch: () -> Unit,
    onProjectLongPress: (com.hxy.codeforge.model.ProjectItem) -> Unit,
    onOpenTodos: () -> Unit,
    onOpenTasks: () -> Unit,
    onOpenWorkspaceFiles: () -> Unit,
) {
    // 附件面板开合（提升到这里才能盖遮罩实现「点外部收起」）
    var attachOpen by rememberSaveable { mutableStateOf(false) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    // 划出侧栏即收键盘：抽屉盖着输入框时 IME 悬着既碍事又顶布局
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focusMgr = androidx.compose.ui.platform.LocalFocusManager.current
    androidx.compose.runtime.LaunchedEffect(drawerState.targetValue) {
        if (drawerState.targetValue == androidx.compose.material3.DrawerValue.Open) {
            focusMgr.clearFocus()
            keyboard?.hide()
        }
    }

    // 抽屉开着时，返回键先关抽屉而不是退出 App —— 否则很容易误退出。
    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }

    val context = androidx.compose.ui.platform.LocalContext.current
    var renameDialog by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var rewindDialog by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var renameText by androidx.compose.runtime.remember(state.title) {
        androidx.compose.runtime.mutableStateOf(state.title)
    }
    if (rewindDialog) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { rewindDialog = false },
            title = { Text(tr("回滚文件到断点")) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 360.dp)
                        .verticalScroll(androidx.compose.foundation.rememberScrollState()),
                ) {
                    // 未完成轮次：保留用户原话、截掉未完成回复并回退文件（内核 retry 语义）
                    if (state.resumeBack >= 0) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                                .noRippleClickable {
                                    vm.retryUnfinished()
                                    rewindDialog = false
                                }
                                .padding(10.dp),
                        ) {
                            Text(
                                tr("重试未完成的轮次（保留提问、回退文件）"),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        androidx.compose.foundation.layout.Spacer(Modifier.height(6.dp))
                    }
                    if (state.checkpoints.isEmpty()) {
                        Text(
                            tr("暂无检查点（执行过文件改动的步骤才会产生）。"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    state.checkpoints.asReversed().forEach { cp ->
                        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                            .format(java.util.Date(cp.at * 1000))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .noRippleClickable {
                                    vm.rewindTo(cp.step)
                                    rewindDialog = false
                                }
                                .padding(10.dp),
                        ) {
                            Text(
                                trf("步骤 {0} · {1} 个文件 · {2}", cp.step, cp.files, time),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            if (cp.sample.isNotBlank()) {
                                Text(
                                    cp.sample.take(60),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                        androidx.compose.foundation.layout.Spacer(Modifier.height(6.dp))
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { rewindDialog = false }) { Text(tr("关闭")) }
            },
        )
    }
    if (renameDialog) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { renameDialog = false },
            title = { Text(tr("重命名对话")) },
            text = {
                androidx.compose.material3.OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it.take(60) },
                    singleLine = true,
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    vm.renameSession(state.currentSessionId, renameText.trim())
                    renameDialog = false
                }) { Text(tr("保存")) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { renameDialog = false }) { Text(tr("取消")) }
            },
        )
    }


    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = MaterialTheme.colorScheme.surface.copy(alpha = 1f),
                modifier = Modifier.width(310.dp),
            ) {
                SessionPane(
                    projects = state.projects,
                    sessions = state.sessions,
                    currentId = state.currentSessionId,
                    currentWorkspace = state.currentWorkspace,
                    currentWorkspaceName = state.currentWorkspaceName,
                    workspaceSwitching = state.workspaceSwitching,
                    onSelect = { id ->
                        vm.switchSession(id)
                        scope.launch { drawerState.close() }
                    },
                    onCreate = {
                        vm.createSession()
                        scope.launch { drawerState.close() }
                    },
                    onNewProject = {
                        // 新建项目是大幅弹层（Dialog 层级），抽屉先收起来
                        scope.launch { drawerState.close() }
                        onNewProject()
                    },
                    onOpenSettings = onOpenSettings,
                    onOpenMcp = {
                        scope.launch { drawerState.close() }
                        onOpenMcp()
                    },
                    onOpenSearch = {
                        scope.launch { drawerState.close() }
                        onOpenSearch()
                    },
                    onOpenFiles = {
                        scope.launch { drawerState.close() }
                        onOpenWorkspaceFiles()
                    },
                    onSelectProject = { project ->
                        vm.switchProject(project.workspace)
                        scope.launch { drawerState.close() }
                    },
                    onProjectLongPress = onProjectLongPress,
                    onTogglePinProject = { project -> vm.pinProject(project.workspace, !project.pinned) },
                    onNewSessionInProject = { workspace ->
                        // 切项目与建新会话须按序执行：先切工作区成功后再建会话，防止落进上一个项目
                        vm.newSessionInProject(workspace)
                        scope.launch { drawerState.close() }
                    },
                    onSessionLongPress = onSessionLongPress,
                    onTogglePinSession = { session -> vm.pinSession(session.id, !session.pinned) },
                    onDeleteSessions = vm::deleteSessions,
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            TopBar(
                title = if (state.title == "新建会话") tr("新建会话") else state.title,
                connected = state.connected,
                onMenuClick = { scope.launch { drawerState.open() } },
                onNewChat = vm::createSession,
                onRename = { renameDialog = true },
                onShare = { shareTranscript(context, state) },
                onBranch = vm::branchSession,
                onContinueTurn = if (state.resumeBack >= 0) {
                    { vm.continueTurn() }
                } else {
                    null
                },
                onRewind = {
                    vm.pullCheckpoints()
                    rewindDialog = true
                },
                onOpenSettings = onOpenSettings,
                projectName = state.currentWorkspaceName,
                switching = state.workspaceSwitching,
                running = state.running,
                todoLabel = todoMenuLabel(state.todos),
                onOpenTodos = onOpenTodos,
                taskLabel = taskMenuLabel(state.tasks),
                onOpenTasks = onOpenTasks,
                onOpenFiles = onOpenWorkspaceFiles,
            )
            // 需要「重试」或「前往文件传输」操作的横幅用常驻横幅（按钮得点得到）；
            // 其余一次性反馈已统一走系统 Toast（ChatViewModel init 收集器）。
            if (state.banner?.let { it.retryable || it.openFileTransfer } == true) {
                BannerBar(
                    state.banner,
                    onDismiss = vm::dismissBanner,
                    onRetry = vm::retryKernel,
                    onOpenFileTransfer = onOpenFileTransfer,
                )
            }

            Box(modifier = Modifier.weight(1f)) {
                ChatBody(state, vm, listState, Modifier.fillMaxSize())
                // 附件面板展开时，点消息区即收起（面板本身在输入卡下方，盖不到这里）
                if (attachOpen) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) { detectTapGestures { attachOpen = false } },
                    )
                }
            }

            // 状态区：目标账本 → 子智能体，有数据才占位。
            // 上下文条按用户要求删除（占比改由输入卡侧的细线表达）；
            // 任务清单折叠进右上角三点菜单，这里不再常驻。
            GoalStrip(state.goal)
            SubagentBar(state.subagents)
            PhoneTaskControlStrip(phoneTask)
            TrafficMonitorStrip(
                onToggleWatch = vm::toggleContinuousTrafficWatch,
                onInspectNow = vm::triggerImmediateTrafficInspect,
                onStop = vm::stopTrafficMonitor,
            )

            Composer(
                running = state.running,
                steerQueued = state.steerQueued,
                permissionMode = state.permissionMode,
                modelName = state.modelName,
                // 内核 config.provider 是协议族名（anthropic|openai），当前供应商由模型库反查
                activeProvider = state.kernelConfig?.provider.orEmpty(),
                kernelModelId = state.kernelConfig?.model.orEmpty(),
                modelInLibrary = state.kernelConfig?.modelInLibrary ?: true,
                sessionId = state.currentSessionId,
                draftText = vm.draftOf(state.currentSessionId),
                onDraftChange = vm::saveDraft,
                libraryModels = state.libraryModels,
                libraryProviders = state.libraryProviders,
                providerDetails = state.providerDetails,
                onApplyModel = vm::applyModel,
                onPermissionChange = vm::setPermissionMode,
                onSend = vm::send,
                onStop = vm::stop,
                onOpenSettings = onOpenSettings,
                onOpenVoiceSettings = onOpenVoiceSettings,
                maxLines = maxComposerLines(),
                attachPanelOpen = attachOpen,
                onAttachPanelChange = { attachOpen = it },
                skills = state.skills,
                skillTitles = state.skillInfos.associate { it.slug to it.name },
                builtinPlugins = state.builtinPlugins,
                mcpPlugins = state.mcpPlugins,
                actionPanel = state.actionPanel,
                onDismissActionPanel = vm::dismissActionPanel,
                onSendActionPanel = vm::sendActionPanel,
                contextUsage = state.contextUsage,
                onOpenTaskList = onOpenTodos,
                onOpenWorkspaceFiles = onOpenWorkspaceFiles,
                editBack = state.editBack,
                editText = state.editText,
                editAttachments = state.editAttachments,
                editSeq = state.editSeq,
                onCancelEdit = vm::clearEdit,
                elementChips = state.attachedElements,
                elementInsert = state.elementInsert,
                onRemoveElement = { idx -> vm.removeElement(idx) },
            )
        }
    }
}

// 横屏双栏

@Composable
private fun TwoPaneLayout(
    state: ChatUiState,
    vm: ChatViewModel,
    mode: WindowMode,
    browserController: com.hxy.codeforge.ui.browser.BrowserController,
    phoneTask: PhoneTaskState,
    onOpenSettings: () -> Unit,
    onOpenVoiceSettings: () -> Unit,
    onOpenFileTransfer: () -> Unit,
    onSessionLongPress: (com.hxy.codeforge.model.SessionItem) -> Unit,
    onNewProject: () -> Unit,
    onOpenMcp: () -> Unit,
    onOpenSearch: () -> Unit,
    onProjectLongPress: (com.hxy.codeforge.model.ProjectItem) -> Unit,
    onOpenTodos: () -> Unit,
    onOpenTasks: () -> Unit,
    onOpenWorkspaceFiles: () -> Unit,
) {
    var attachOpen by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    // Expanded（平板/折叠屏展开）给列表更宽一点，标题不容易被截断
    val paneWidth = if (mode == WindowMode.Expanded) 320.dp else 280.dp

    val context = androidx.compose.ui.platform.LocalContext.current
    var renameDialog by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var rewindDialog by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var renameText by androidx.compose.runtime.remember(state.title) {
        androidx.compose.runtime.mutableStateOf(state.title)
    }
    if (rewindDialog) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { rewindDialog = false },
            title = { Text(tr("回滚文件到断点")) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 360.dp)
                        .verticalScroll(androidx.compose.foundation.rememberScrollState()),
                ) {
                    // 未完成轮次：保留用户原话、截掉未完成回复并回退文件（内核 retry 语义）
                    if (state.resumeBack >= 0) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                                .noRippleClickable {
                                    vm.retryUnfinished()
                                    rewindDialog = false
                                }
                                .padding(10.dp),
                        ) {
                            Text(
                                tr("重试未完成的轮次（保留提问、回退文件）"),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        androidx.compose.foundation.layout.Spacer(Modifier.height(6.dp))
                    }
                    if (state.checkpoints.isEmpty()) {
                        Text(
                            tr("暂无检查点（执行过文件改动的步骤才会产生）。"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    state.checkpoints.asReversed().forEach { cp ->
                        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                            .format(java.util.Date(cp.at * 1000))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .noRippleClickable {
                                    vm.rewindTo(cp.step)
                                    rewindDialog = false
                                }
                                .padding(10.dp),
                        ) {
                            Text(
                                trf("步骤 {0} · {1} 个文件 · {2}", cp.step, cp.files, time),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            if (cp.sample.isNotBlank()) {
                                Text(
                                    cp.sample.take(60),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                        androidx.compose.foundation.layout.Spacer(Modifier.height(6.dp))
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { rewindDialog = false }) { Text(tr("关闭")) }
            },
        )
    }
    if (renameDialog) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { renameDialog = false },
            title = { Text(tr("重命名对话")) },
            text = {
                androidx.compose.material3.OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it.take(60) },
                    singleLine = true,
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    vm.renameSession(state.currentSessionId, renameText.trim())
                    renameDialog = false
                }) { Text(tr("保存")) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { renameDialog = false }) { Text(tr("取消")) }
            },
        )
    }


    val totalWidthDp = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp
    val paneWidthDp = (totalWidthDp * browserController.paneFraction).coerceIn(240.dp, totalWidthDp * 0.72f)
    val totalWidthPx = with(androidx.compose.ui.platform.LocalDensity.current) { totalWidthDp.toPx() }.coerceAtLeast(1f)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
    Row(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        // 横屏/双栏下左边那栏可以收起来。竖屏是抽屉，不需要这个。
        //
        // 收起时侧栏**完全消失**（不留窄轨）：窄轨看着像「还有一截没显示完」，
        // 而展开/收起的开关已经移到主界面顶栏（见 TopBar 的 onToggleSidebar），
        // 窄轨既挡视线又和顶栏按钮重复。
        var sidebarCollapsed by rememberSaveable { mutableStateOf(false) }
        // 右栏伸出时左栏自动收起，给对话和浏览器让位；左栏仍可手动点顶栏三横线重新展开
        LaunchedEffect(browserController.paneVisible) {
            if (browserController.paneVisible) sidebarCollapsed = true
        }
        // 右栏全屏预览时返回键先退回分栏，避免误退出应用
        BackHandler(enabled = browserController.paneVisible && browserController.paneFullscreen) {
            browserController.togglePaneFullscreen()
        }
        // 宽度用动画过渡：硬切会让整块内容瞬移，眼睛跟不上（用户反馈「没有过渡动画」）
        val sidebarWidth by animateDpAsState(
            targetValue = if (sidebarCollapsed) 0.dp else paneWidth,
            animationSpec = tween(durationMillis = 220),
            label = "sidebarWidth",
        )
        if (sidebarWidth > 0.dp) {
            SessionPane(
                projects = state.projects,
                sessions = state.sessions,
                currentId = state.currentSessionId,
                currentWorkspace = state.currentWorkspace,
                currentWorkspaceName = state.currentWorkspaceName,
                workspaceSwitching = state.workspaceSwitching,
                onSelect = vm::switchSession,
                onCreate = vm::createSession,
                onNewProject = onNewProject,
                onOpenSettings = onOpenSettings,
                onOpenMcp = onOpenMcp,
                onOpenSearch = onOpenSearch,
                onOpenFiles = onOpenWorkspaceFiles,
                onSelectProject = { project -> vm.switchProject(project.workspace) },
            onProjectLongPress = onProjectLongPress,
            onTogglePinProject = { project -> vm.pinProject(project.workspace, !project.pinned) },
            onNewSessionInProject = { workspace ->
                // 同上：切工作区与建会话串行，避免会话归属到上一个项目
                vm.newSessionInProject(workspace)
            },
            onSessionLongPress = onSessionLongPress,
            onTogglePinSession = { session -> vm.pinSession(session.id, !session.pinned) },
            onDeleteSessions = vm::deleteSessions,
                modifier = Modifier
                    .width(sidebarWidth)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surface)
                    .clipToBounds(),
            )
        }

        if (sidebarWidth > 0.dp) {
            VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }

        Column(modifier = Modifier.weight(1f)) {
            TopBar(
                title = if (state.title == "新建会话") tr("新建会话") else state.title,
                connected = state.connected,
                onMenuClick = null,
                // 三横线在主界面顶栏：收起侧栏后主区占满，它跟着主区走才找得到
                onToggleSidebar = { sidebarCollapsed = !sidebarCollapsed },
                sidebarExpanded = !sidebarCollapsed,
                onNewChat = vm::createSession,
                onRename = { renameDialog = true },
                onShare = { shareTranscript(context, state) },
                onBranch = vm::branchSession,
                onContinueTurn = if (state.resumeBack >= 0) {
                    { vm.continueTurn() }
                } else {
                    null
                },
                onRewind = {
                    vm.pullCheckpoints()
                    rewindDialog = true
                },
                onOpenSettings = onOpenSettings,
                projectName = state.currentWorkspaceName,
                switching = state.workspaceSwitching,
                running = state.running,
                todoLabel = todoMenuLabel(state.todos),
                onOpenTodos = onOpenTodos,
                taskLabel = taskMenuLabel(state.tasks),
                onOpenTasks = onOpenTasks,
                onOpenFiles = onOpenWorkspaceFiles,
                onToggleBrowserPane = { browserController.togglePane() },
            )
            // 需要「重试」或「前往文件传输」操作的横幅用常驻横幅（按钮得点得到）；
            // 一次性反馈已统一走系统 Toast。
            if (state.banner?.let { it.retryable || it.openFileTransfer } == true) {
                BannerBar(
                    state.banner,
                    onDismiss = vm::dismissBanner,
                    onRetry = vm::retryKernel,
                    onOpenFileTransfer = onOpenFileTransfer,
                )
            }

            Box(modifier = Modifier.weight(1f)) {
                ChatBody(state, vm, listState, Modifier.fillMaxSize())
                // 附件面板展开时，点消息区即收起（面板本身在输入卡下方，盖不到这里）
                if (attachOpen) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) { detectTapGestures { attachOpen = false } },
                    )
                }
            }

            // 状态区：目标账本 → 子智能体，有数据才占位。
            // 上下文条删除、任务清单进右上角菜单 —— 与竖屏一致。
            GoalStrip(state.goal)
            SubagentBar(state.subagents)
            PhoneTaskControlStrip(phoneTask)
            TrafficMonitorStrip(
                onToggleWatch = vm::toggleContinuousTrafficWatch,
                onInspectNow = vm::triggerImmediateTrafficInspect,
                onStop = vm::stopTrafficMonitor,
            )

            Composer(
                running = state.running,
                steerQueued = state.steerQueued,
                permissionMode = state.permissionMode,
                modelName = state.modelName,
                // 内核 config.provider 是协议族名（anthropic|openai），当前供应商由模型库反查
                activeProvider = state.kernelConfig?.provider.orEmpty(),
                kernelModelId = state.kernelConfig?.model.orEmpty(),
                modelInLibrary = state.kernelConfig?.modelInLibrary ?: true,
                sessionId = state.currentSessionId,
                draftText = vm.draftOf(state.currentSessionId),
                onDraftChange = vm::saveDraft,
                libraryModels = state.libraryModels,
                libraryProviders = state.libraryProviders,
                providerDetails = state.providerDetails,
                onApplyModel = vm::applyModel,
                onPermissionChange = vm::setPermissionMode,
                onSend = vm::send,
                onStop = vm::stop,
                onOpenSettings = onOpenSettings,
                onOpenVoiceSettings = onOpenVoiceSettings,
                maxLines = maxComposerLines(),
                attachPanelOpen = attachOpen,
                onAttachPanelChange = { attachOpen = it },
                skills = state.skills,
                skillTitles = state.skillInfos.associate { it.slug to it.name },
                builtinPlugins = state.builtinPlugins,
                mcpPlugins = state.mcpPlugins,
                actionPanel = state.actionPanel,
                onDismissActionPanel = vm::dismissActionPanel,
                onSendActionPanel = vm::sendActionPanel,
                contextUsage = state.contextUsage,
                onOpenTaskList = onOpenTodos,
                onOpenWorkspaceFiles = onOpenWorkspaceFiles,
                editBack = state.editBack,
                editText = state.editText,
                editAttachments = state.editAttachments,
                editSeq = state.editSeq,
                onCancelEdit = vm::clearEdit,
                elementChips = state.attachedElements,
                elementInsert = state.elementInsert,
                onRemoveElement = { idx -> vm.removeElement(idx) },
            )
        }

        if (browserController.paneVisible && !browserController.paneFullscreen) {
            // 拖拽分隔条调整比例 + 占位：浏览器栏本体是外层 Box 的覆盖子节点，
            // 这样切换全屏只改它的尺寸修饰符，同一棵组合树里的 WebView 不重建、页面不重载
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(10.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                    .pointerInput(totalWidthPx) {
                        detectHorizontalDragGestures(
                            onDragEnd = {
                                com.hxy.codeforge.ui.settings.AppSettings.setBrowserPaneFraction(browserController.paneFraction)
                            },
                        ) { change, dragAmount ->
                            change.consume()
                            val next = browserController.paneFraction - dragAmount / totalWidthPx
                            browserController.paneFraction = next.coerceIn(0.25f, 0.72f)
                        }
                    },
            )
            Spacer(Modifier.width(paneWidthDp).fillMaxHeight())
        }
    }

    if (browserController.paneVisible) {
        val paneModifier = if (browserController.paneFullscreen) {
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
        } else {
            Modifier
                .align(Alignment.CenterEnd)
                .width(paneWidthDp)
                .fillMaxHeight()
                .windowInsetsPadding(WindowInsets.safeDrawing)
        }
        com.hxy.codeforge.ui.browser.BrowserSidePane(
            controller = browserController,
            workspaceRoot = com.hxy.codeforge.ui.chat.LocalAttachmentRoot.current,
            onElementAdded = { el -> vm.addElement(el) },
            onOpenExternal = { url ->
                runCatching {
                    val intent = android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse(url),
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                }
            },
            onGenerateWithCodeForge = {
                vm.prefillInput(tr("请用 CodeForge 生成一个网页："))
            },
            onToast = { msg -> vm.toast(msg) },
            modifier = paneModifier.background(MaterialTheme.colorScheme.surface),
        )
    }
    }
}

@Composable
private fun ChatBody(
    state: ChatUiState,
    vm: ChatViewModel,
    listState: androidx.compose.foundation.lazy.LazyListState,
    modifier: Modifier = Modifier,
) {
    // running 时不回退问候页，避免新会话首帧窗口期触发 AnimatedContent 快速切换闪烁
    val showGreeting = state.messages.isEmpty() && state.approvals.isEmpty() && !state.running

    AnimatedContent(
        targetState = showGreeting,
        transitionSpec = {
            fadeIn(tween(260)) togetherWith fadeOut(tween(180))
        },
        label = "home-switch",
        modifier = modifier,
    ) { greeting ->
        if (greeting) {
            GreetingHome()
        } else {
            MessageList(
                messages = state.messages,
                approvals = state.approvals,
                onApprovalDecide = vm::decideApproval,
                onRegenerate = vm::regenerate,
                onEditResend = vm::requestEdit,
                onResendUser = vm::resendUser,
                onFetchOutput = vm::fetchToolReplay,
                listState = listState,
                running = state.running,
                pendingStage = state.pendingStage,
                onContinue = if (state.resumeBack >= 0 && !state.running) {
                    { vm.continueTurn() }
                } else {
                    null
                },
            )
        }
    }
}

/**
 * 空态问候页：星标 + 按时段问候，问候语每 7 秒轮换一次（淡出淡入）。
 * 极简空态视觉风格 —— 界面安静、有生命，但不催促。
 */
@Composable
private fun GreetingHome() {
    val lang = AppSettings.language.value
    val greetings = remember(lang) { buildGreetings() }
    var index by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(7_000)
            index = (index + 1) % greetings.size
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = 60.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FlameMark(size = 58.dp, color = Clay, deepColor = ClayDeep, animated = true)
        Spacer(Modifier.height(26.dp))
        AnimatedContent(
            targetState = index,
            transitionSpec = {
                (fadeIn(tween(420)) + slideInVertically(tween(420)) { it / 8 })
                    .togetherWith(fadeOut(tween(280)))
            },
            label = "greeting",
        ) { i ->
            Text(
                text = greetings[i],
                style = SerifDisplay,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp),
            )
        }
    }
}

/** 按当前时段生成问候语，后缀轮换。 */
private fun buildGreetings(): List<String> {
    val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    val base = when (hour) {
        in 5..10 -> tr("早上好")
        in 11..12 -> tr("中午好")
        in 13..17 -> tr("下午好")
        in 18..22 -> tr("晚上好")
        else -> tr("夜深了")
    }
    return listOf(
        tr("一切都好吗？"),
        tr("今天想做点什么？"),
        tr("有什么可以帮你的？"),
        tr("准备从哪里开始？"),
    ).map { trf("{0}，{1}", base, it) }
}

// 公共件

/**
 * 顶栏：不等长三线菜单 + 居中小标题 + 右侧新建。
 *
 * 标题下面补一行当前项目名与运行状态：用户要求「工作区切换/项目运行」在顶栏可见 ——
 * 多项目并行时，只靠输入卡的停止键看不出是哪个项目在跑。
 * 只有「未连接」还需要在最右提示，因为它影响的是所有操作。
 */
@Composable
private fun TopBar(
    title: String,
    connected: Boolean,
    onMenuClick: (() -> Unit)?,
    /** 折叠/展开侧栏（非空才显示三横线）。竖屏抽屉模式传 null。 */
    onToggleSidebar: (() -> Unit)? = null,
    /** 侧栏当前是否展开（只影响按钮配色）。 */
    sidebarExpanded: Boolean = true,
    onNewChat: () -> Unit,
    onRename: () -> Unit = {},
    onShare: () -> Unit = {},
    onBranch: () -> Unit = {},
    onContinueTurn: (() -> Unit)? = null,
    onRewind: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    projectName: String = "",
    switching: Boolean = false,
    running: Boolean = false,
    todoLabel: String = tr("任务清单"),
    onOpenTodos: () -> Unit = {},
    taskLabel: String = tr("后台任务"),
    onOpenTasks: () -> Unit = {},
    onOpenFiles: () -> Unit = {},
    /** 横屏专用：开关右侧浏览器栏；null 时菜单不显示该项（竖屏）。 */
    onToggleBrowserPane: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onToggleSidebar != null) {
            // 侧栏折叠开关：三条横杠。收起时侧栏完全消失，这个按钮跟着主区走，
            // 否则用户收起后就没法再把侧栏叫回来了。
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .noRippleClickable(onClick = onToggleSidebar),
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(
                    Glyph.Sidebar,
                    19.dp,
                    if (sidebarExpanded) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            }
        } else if (onMenuClick != null) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .noRippleClickable(onClick = onMenuClick),
                contentAlignment = Alignment.Center,
            ) {
                MenuGlyph()
            }
        } else {
            Spacer(Modifier.width(8.dp))
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            if (projectName.isNotBlank() || switching || running) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (switching) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(9.dp),
                            strokeWidth = 1.2.dp,
                            color = Clay,
                        )
                    } else if (running) {
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .background(Clay, CircleShape),
                        )
                    }
                    Text(
                        text = projectName.ifBlank { if (switching) tr("切换工作区…") else "" },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (!connected) {
            Text(
                text = tr("未连接"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(end = 4.dp),
            )
        } else {
            // 右上角三点菜单：新建 / 重命名 / 分享 / 分支（新建保留在这里，
            // 高频；其余从 Plus 里解放出来）
            var menuOpen by androidx.compose.runtime.remember {
                androidx.compose.runtime.mutableStateOf(false)
            }
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .noRippleClickable(onClick = { menuOpen = true }),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(3.dp),
                ) {
                    repeat(3) {
                        Box(
                            modifier = Modifier
                                .size(3.5.dp)
                                .background(MaterialTheme.colorScheme.onSurface, CircleShape),
                        )
                    }
                }
                androidx.compose.material3.DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    // 显式指定主题表面色，避免暖色主题下 M3 默认 surfaceContainer 导致菜单与背景割裂
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 0.dp,
                    shape = RoundedCornerShape(16.dp),
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant,
                    ),
                ) {
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(tr("新建对话")) },
                        onClick = { menuOpen = false; onNewChat() },
                    )
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(tr("重命名对话")) },
                        onClick = { menuOpen = false; onRename() },
                    )
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(tr("分享整段对话")) },
                        onClick = { menuOpen = false; onShare() },
                    )
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(tr("创建对话分支")) },
                        onClick = { menuOpen = false; onBranch() },
                    )
                    if (onContinueTurn != null) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(tr("继续上一轮")) },
                            onClick = { menuOpen = false; onContinueTurn() },
                        )
                    }
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(tr("回滚文件到断点…")) },
                        onClick = { menuOpen = false; onRewind() },
                    )
                    // 任务清单：原来常驻在输入卡上方，用户要求折叠进这个菜单。
                    // 标题带实时计数（state.todos），一眼看出还剩几项。
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(todoLabel) },
                        onClick = { menuOpen = false; onOpenTodos() },
                    )
                    // 后台脚本任务：AI（run_background）与手动启动都在这里查看/取消
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(taskLabel) },
                        onClick = { menuOpen = false; onOpenTasks() },
                    )
                    // 统一文件管理器：工作区/默认空间/手机存储/暂存缓存一站浏览与收发
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(tr("文件管理")) },
                        onClick = { menuOpen = false; onOpenFiles() },
                    )
                    if (onToggleBrowserPane != null) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(tr("浏览器侧栏")) },
                            onClick = { menuOpen = false; onToggleBrowserPane() },
                        )
                    }
                    // 设置入口在平板手势区易被遮挡时，顶栏菜单作为保底入口
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(tr("设置")) },
                        onClick = { menuOpen = false; onOpenSettings() },
                    )
                }
            }
        }
    }
}

/** 三点菜单里「任务清单」的标题：带实时进度，不必展开就知道还剩几项。 */
private fun todoMenuLabel(todos: List<com.hxy.codeforge.model.TodoItem>): String {
    if (todos.isEmpty()) return tr("任务清单")
    val done = todos.count { it.status == com.hxy.codeforge.model.TodoStatus.Completed }
    return trf("任务清单 {0}/{1}", done, todos.size)
}

/** 三点菜单里「后台任务」的标题：只报运行中的数量（已结束的不值得占标题）。 */
private fun taskMenuLabel(tasks: List<com.hxy.codeforge.model.BackgroundTask>): String {
    val running = tasks.count { it.status == "running" }
    return if (running > 0) trf("后台任务（{0} 运行中）", running) else tr("后台任务")
}

/** 把整段对话拼成纯文本走系统分享面板。 */
private fun shareTranscript(context: android.content.Context, state: ChatUiState) {
    val text = buildString {
        appendLine(trf("CodeForge 对话：{0}", state.title.ifBlank { tr("未命名") }))
        appendLine()
        state.messages.forEach { m ->
            when (m.role) {
                com.hxy.codeforge.model.MsgRole.User -> appendLine(trf("我：{0}", m.text))
                com.hxy.codeforge.model.MsgRole.Assistant -> appendLine("CodeForge：${m.text}")
                com.hxy.codeforge.model.MsgRole.Notice -> Unit
            }
        }
    }.trim()
    val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(android.content.Intent.EXTRA_TEXT, text)
    }
    runCatching { context.startActivity(android.content.Intent.createChooser(send, tr("分享对话"))) }
}

/** 三横线菜单图标：不等长（上短、中满、下中），极简线性菜单符号。 */
@Composable
private fun MenuGlyph() {
    val color = MaterialTheme.colorScheme.onSurface
    Canvas(modifier = Modifier.size(width = 19.dp, height = 15.dp)) {
        val w = size.width
        val gap = size.height / 3f
        val widths = listOf(0.58f, 1f, 0.8f)
        widths.forEachIndexed { i, ratio ->
            val y = gap * i + gap / 2f
            drawLine(
                color = color,
                start = Offset(0f, y),
                end = Offset(w * ratio, y),
                strokeWidth = w * 0.1f,
                cap = StrokeCap.Round,
            )
        }
    }
}

/**
 * 顶部横幅（浮动圆角卡）。
 *
 * error 与 warn 视觉上必须不同：error 是红的（请求本身有问题，改了才能好），
 * warn 是暖黄的（等一下重试就好，用户不需要改任何东西）。
 */
@Composable
private fun BannerBar(
    banner: Banner?,
    onDismiss: () -> Unit,
    onRetry: (() -> Unit)? = null,
    onOpenFileTransfer: (() -> Unit)? = null,
) {
    AnimatedVisibility(
        visible = banner != null,
        enter = fadeIn(tween(140)) + expandVertically(tween(160)),
        exit = fadeOut(tween(100)) + shrinkVertically(tween(140)),
    ) {
        val b = banner ?: return@AnimatedVisibility
        val (bg, fg) = if (b.isError) {
            MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(bg)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .background(fg, CircleShape),
            )
            Text(
                text = b.text,
                style = MaterialTheme.typography.bodySmall,
                color = fg,
                modifier = Modifier.weight(1f),
            )
            // 自动重连兜不住时（内核进程卡死、服务没起来）给用户一个手动出口
            if (b.retryable && onRetry != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(fg.copy(alpha = 0.12f))
                        .noRippleClickable(onClick = onRetry)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(text = tr("重试"), style = MaterialTheme.typography.labelSmall, color = fg)
                }
            }
            if (b.openFileTransfer && onOpenFileTransfer != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(fg.copy(alpha = 0.12f))
                        .noRippleClickable(onClick = onOpenFileTransfer)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(text = tr("前往设置"), style = MaterialTheme.typography.labelSmall, color = fg)
                }
            }
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .noRippleClickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(glyph = Glyph.Close, size = 13.dp, color = fg, strokeWidth = 1.8.dp)
            }
        }
    }
}

/**
 * 输入框最大行数。
 *
 * 横屏可用高度只有 400dp 上下，键盘一弹更少。上限收到 4 行，
 * 否则输入框会把消息区挤没。判定走内容坐标系（旋转层）。
 */
@Composable
private fun maxComposerLines(): Int = if (isLandscape()) 4 else 6

/**
 * 手机操控实时执行条：仅在任务运行中或暂停中占位，支持主界面快捷暂停/继续与立即停止。
 */
@Composable
private fun PhoneTaskControlStrip(task: PhoneTaskState) {
    val visible = task.status == PhoneTaskStatus.RUNNING || task.status == PhoneTaskStatus.PAUSED
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)) + expandVertically(tween(200)),
        exit = fadeOut(tween(140)) + shrinkVertically(tween(160)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = trf("{0} · 第 {1} 步", tr(task.status.label), task.stepCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = Clay,
                )
                Text(
                    text = task.currentAction.ifBlank { task.currentTask }.ifBlank { tr("正在操控手机") },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subHint = when {
                    task.thinkingPreview.isNotBlank() -> trf("思考：{0}", task.thinkingPreview)
                    task.stepCount == 0 -> tr("下拉通知栏点「停止操控」可随时终止")
                    else -> ""
                }
                if (subHint.isNotBlank()) {
                    Text(
                        text = subHint,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .noRippleClickable {
                        if (task.status == PhoneTaskStatus.PAUSED) {
                            PhoneTaskController.resume()
                        } else {
                            PhoneTaskController.pause(tr("已在主界面暂停"))
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = if (task.status == PhoneTaskStatus.PAUSED) tr("继续") else tr("暂停"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .noRippleClickable { PhoneTaskController.stop(tr("已在主界面立即停止")) }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = tr("停止"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

/**
 * 流量只读持续监测实时条：仅在本地 VPN 运行中占位，支持主界面一键启停「AI 持续监测」、立即增量分析与停止抓包。
 */
@Composable
private fun TrafficMonitorStrip(
    onToggleWatch: () -> Unit,
    onInspectNow: () -> Unit,
    onStop: () -> Unit,
) {
    val traffic by NetTrafficStore.state.collectAsStateWithLifecycle()
    AnimatedVisibility(
        visible = traffic.running,
        enter = fadeIn(tween(180)) + expandVertically(tween(200)),
        exit = fadeOut(tween(140)) + shrinkVertically(tween(160)),
    ) {
        val latest = traffic.recentFlows.firstOrNull()
        val latestPreview = remember(latest) {
            if (latest == null) {
                ""
            } else {
                val app = latest.appName.ifBlank { latest.appPackage }
                val target = latest.host.ifBlank { "${latest.dstIp}:${latest.dstPort}" }
                if (app.isNotBlank()) "($app) [${latest.protocol}] $target" else "[${latest.protocol}] $target"
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (traffic.continuousAiWatch) {
                        trf("流量持续监测中 · {0} 流 · {1} 异常", traffic.totalFlows, traffic.totalAnomalies)
                    } else {
                        trf("流量只读分析中 · {0} 流 · {1} 异常", traffic.totalFlows, traffic.totalAnomalies)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = Clay,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = latestPreview.ifBlank { tr("等待捕获应用网络请求…") },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (traffic.continuousAiWatch) Clay else MaterialTheme.colorScheme.surfaceVariant)
                    .noRippleClickable(onClick = onToggleWatch)
                    .padding(horizontal = 9.dp, vertical = 5.dp),
            ) {
                Text(
                    text = if (traffic.continuousAiWatch) tr("暂停监测") else tr("持续监测"),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (traffic.continuousAiWatch) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .noRippleClickable(onClick = onInspectNow)
                    .padding(horizontal = 9.dp, vertical = 5.dp),
            ) {
                Text(
                    text = tr("分析"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .noRippleClickable(onClick = onStop)
                    .padding(horizontal = 9.dp, vertical = 5.dp),
            ) {
                Text(
                    text = tr("停止"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

@Composable
private fun PhoneConfirmationDialog(
    request: PendingPhoneConfirmation,
    onDecide: (Boolean) -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { onDecide(false) },
        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 1f),
        title = {
            Text(
                text = trf("手机操控确认 · {0}", tr(request.rule.label)),
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = request.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (request.detail.isNotBlank()) {
                    Text(
                        text = request.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (request.targetApp.isNotBlank()) {
                    Text(
                        text = trf("目标应用：{0}", request.targetApp),
                        style = MaterialTheme.typography.labelSmall,
                        color = Clay,
                    )
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = { onDecide(true) }) {
                Text(tr("允许执行"), color = Clay)
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = { onDecide(false) }) {
                Text(tr("拒绝"), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

@Composable
private fun IncomingShareDialog(
    share: IncomingShareState,
    workspaceName: String,
    onImportOnly: () -> Unit,
    onImportAndQuote: () -> Unit,
    onAttachToChat: () -> Unit,
    onDismiss: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { if (!share.busy) onDismiss() },
        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 1f),
        title = {
            Text(
                text = trf("收到 {0} 个分享文件", share.files.size),
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = trf(
                        "总大小 {0} · 目标工作区「{1}」",
                        com.hxy.codeforge.core.EnvKit.formatFileSize(share.totalBytes),
                        workspaceName,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    share.files.take(6).forEach { f ->
                        Text(
                            text = "• ${f.displayName} (${com.hxy.codeforge.core.EnvKit.formatFileSize(f.sizeBytes)})",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                    if (share.files.size > 6) {
                        Text(
                            text = trf("…其余 {0} 个文件", share.files.size - 6),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (share.skippedCount > 0) {
                    Text(
                        text = trf("已跳过 {0} 个无法读取的附件", share.skippedCount),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (share.busy) {
                    Text(
                        text = tr("正在透传到工作区…"),
                        style = MaterialTheme.typography.labelSmall,
                        color = Clay,
                    )
                }
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    androidx.compose.material3.TextButton(
                        enabled = !share.busy,
                        onClick = onImportAndQuote,
                    ) {
                        Text(tr("透传并引用"), color = Clay)
                    }
                    androidx.compose.material3.TextButton(
                        enabled = !share.busy,
                        onClick = onImportOnly,
                    ) {
                        Text(tr("透传"), color = Clay)
                    }
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                androidx.compose.material3.TextButton(
                    enabled = !share.busy,
                    onClick = onAttachToChat,
                ) {
                    Text(tr("装入附件"))
                }
                androidx.compose.material3.TextButton(
                    enabled = !share.busy,
                    onClick = onDismiss,
                ) {
                    Text(tr("取消"))
                }
            }
        },
    )
}
