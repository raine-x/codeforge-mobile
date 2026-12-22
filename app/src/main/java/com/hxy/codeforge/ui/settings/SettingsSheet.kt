package com.hxy.codeforge.ui.settings

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hxy.codeforge.core.EnvKit
import com.hxy.codeforge.ui.ChatViewModel
import com.hxy.codeforge.ui.applyModel
import com.hxy.codeforge.ui.common.Glyph
import com.hxy.codeforge.ui.common.GlyphIcon
import com.hxy.codeforge.ui.common.SyncDialogStatusBar
import com.hxy.codeforge.ui.common.UiLanguage
import com.hxy.codeforge.ui.common.isLandscape
import com.hxy.codeforge.ui.common.noRippleClickable
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.common.trf
import com.hxy.codeforge.ui.deleteModel
import com.hxy.codeforge.ui.deleteProvider
import com.hxy.codeforge.ui.deleteSession
import com.hxy.codeforge.ui.discoverModels
import com.hxy.codeforge.ui.loadArchived
import com.hxy.codeforge.ui.loadKernelExtras
import com.hxy.codeforge.ui.refreshProviderDetails
import com.hxy.codeforge.ui.saveModel
import com.hxy.codeforge.ui.saveProvider
import com.hxy.codeforge.ui.theme.Clay
import com.hxy.codeforge.ui.unarchive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * 设置弹层（抽屉底栏入口）。
 *
 * 二级导航：主列表 → 各子页（外观/模型/记忆/技能/内置插件/MCP/归档/环境/内核/语音/诊断）。
 * 滚动容器放在 `AnimatedContent` **内部各子页各自持有**，绝不能套在 `AnimatedContent` 外层，
 * 否则在无界纵向约束下新旧页高度测量会塌陷并永久叠在一起（P-023）。
 *
 * 本页只负责「写 AppSettings / 调 VM 服务方法」，所有状态仍来自 [ChatViewModel.state]。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    vm: ChatViewModel,
    onDismiss: () -> Unit,
    initialPage: String? = null,
    onOpenFileManager: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    var exiting by remember { mutableStateOf(false) }
    var showExitAccessibilityDialog by remember { mutableStateOf(false) }

    fun launchExit(disableAccessibility: Boolean) {
        if (exiting) return
        exiting = true
        val appCtx = context.applicationContext
        val act = context.findActivity()
        vm.shutdownAndExit(disableAccessibility = disableAccessibility) {
            onDismiss()
            runCatching {
                appCtx.getSystemService(android.app.ActivityManager::class.java)
                    ?.appTasks
                    ?.forEach { runCatching { it.finishAndRemoveTask() } }
            }
            runCatching { act?.finishAndRemoveTask() }
            runCatching { act?.finishAffinity() }
            // 退出延迟放在进程级主 Looper：finishAndRemoveTask 会销毁 Activity 并取消 viewModelScope，
            // 留出 220ms 让任务移除、CoreService 销毁与 NotificationListener.requestUnbind 向系统提交。
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                {
                    runCatching {
                        appCtx.getSystemService(android.app.NotificationManager::class.java)?.cancelAll()
                    }
                    android.os.Process.killProcess(android.os.Process.myPid())
                    kotlin.system.exitProcess(0)
                },
                220L,
            )
        }
    }

    // null = 主列表；其余为子页 key
    var page by rememberSaveable(initialPage) { mutableStateOf<String?>(initialPage) }
    // 提升「模型服务」的子页层级到设置顶层：让系统返回键和顶栏返回键能逐级退回，而不是直接关掉整个设置
    var modelSub by rememberSaveable { mutableStateOf<String?>(null) }
    var modelReturnSub by rememberSaveable { mutableStateOf<String?>(null) }

    fun stepBack() {
        if (page == "model" && modelSub != null) {
            when (modelSub) {
                "modelEdit", "providerEdit" -> {
                    modelSub = modelReturnSub
                    modelReturnSub = null
                }
                else -> {
                    modelSub = null
                    modelReturnSub = null
                }
            }
        } else {
            page = page?.let { PARENT_PAGE[it] }
            modelSub = null
            modelReturnSub = null
        }
    }

    // 竖屏（高大于宽，不论手机或平板）设置全屏展开；横屏平板布局保持底部弹层形态
    val portraitFullScreen = !isLandscape()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetMaxWidth = if (portraitFullScreen) Dp.Unspecified else BottomSheetDefaults.SheetMaxWidth,
        shape = if (portraitFullScreen) {
            RoundedCornerShape(0.dp)
        } else {
            RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        },
        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 1f),
        dragHandle = if (portraitFullScreen) null else ({ BottomSheetDefaults.DragHandle() }),
        contentWindowInsets = if (portraitFullScreen) {
            { WindowInsets.safeDrawing }
        } else {
            { BottomSheetDefaults.windowInsets }
        },
        // 在任意子页内禁止 Dialog 默认的「按返回键直接关闭整张弹层」，把返回权交给下方的 BackHandler
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = page == null),
    ) {
        SyncDialogStatusBar()
        BackHandler(enabled = page != null) { stepBack() }

        Column(
            modifier = if (portraitFullScreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth(),
        ) {
            val pageTitle = PAGE_TITLES[page]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (pageTitle != null) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .noRippleClickable { stepBack() },
                        contentAlignment = Alignment.Center,
                    ) {
                        GlyphIcon(
                            glyph = Glyph.Back,
                            size = 18.dp,
                            color = MaterialTheme.colorScheme.onSurface,
                            strokeWidth = 2.6.dp,
                        )
                    }
                }
                Text(
                    text = pageTitle?.let(::tr) ?: tr("设置"),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = if (pageTitle != null) 4.dp else 0.dp),
                )
                if (portraitFullScreen) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .noRippleClickable { onDismiss() },
                        contentAlignment = Alignment.Center,
                    ) {
                        GlyphIcon(
                            glyph = Glyph.Close,
                            size = 18.dp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            strokeWidth = 2.2.dp,
                        )
                    }
                }
            }

            AnimatedContent(
                targetState = page,
                transitionSpec = {
                    val forward = (initialState == null && targetState != null) ||
                        (initialState != null && targetState != null)
                    horizontalSlide(forward)
                },
                label = "settings-page",
                modifier = if (portraitFullScreen) {
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                } else {
                    Modifier.fillMaxWidth()
                },
            ) { currentPage ->
                if (currentPage == "model") {
                    ModelSection(
                        vm = vm,
                        sub = modelSub,
                        returnSub = modelReturnSub,
                        onNavigateSub = { next, returnTo ->
                            modelReturnSub = returnTo
                            modelSub = next
                        },
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp)
                            .padding(bottom = 28.dp),
                    ) {
                        when (currentPage) {
                            null -> SettingsHome(
                                exiting = exiting,
                                onOpen = {
                                    modelSub = null
                                    modelReturnSub = null
                                    page = it
                                },
                                onExitApp = {
                                    if (!exiting) {
                                        if (vm.isAccessibilityServiceBound()) {
                                            showExitAccessibilityDialog = true
                                        } else {
                                            launchExit(disableAccessibility = false)
                                        }
                                    }
                                },
                            )
                            "general" -> SettingsGroupMenu(
                                items = listOf(
                                    Triple("appearance", tr("外观与交互"), tr("输入框样式、背景图、模糊/亮度、文字颜色、旋转")),
                                    Triple("language", tr("语言"), trf("当前：{0}", AppSettings.language.value.displayName)),
                                    Triple("voice", tr("语音输入"), tr("云端语音转写配置")),
                                ),
                                onOpen = { page = it },
                            )
                            "extensions" -> SettingsGroupMenu(
                                items = listOf(
                                    Triple("memory", tr("记忆"), tr("增删改用户记忆")),
                                    Triple("skills", tr("技能"), tr("技能列表与触发说明")),
                                    Triple("plugins", tr("内置插件"), tr("开关与用途说明")),
                                    Triple("mcp", tr("MCP 服务"), tr("外部 MCP 的增删与开关")),
                                    Triple("phone", tr("手机操控"), tr("总开关、权限、能力、黑名单、确认与产物")),
                                    Triple("netinspect", tr("流量只读分析"), tr("内置只读网络分析：排除本软件、自动脱敏、AI 实时诊断")),
                                ),
                                onOpen = { page = it },
                            )
                            "runtime" -> SettingsGroupMenu(
                                items = listOf(
                                    Triple("kernel", tr("内核设置"), tr("重试、权限、智能体")),
                                    Triple("env", tr("运行环境"), tr("Linux 兼容环境、语言软件包")),
                                ),
                                onOpen = { page = it },
                            )
                            "data" -> SettingsGroupMenu(
                                items = listOf(
                                    Triple("archive", tr("已归档会话"), tr("恢复或永久删除")),
                                    Triple("transfer", tr("文件传输"), tr("导入到工作区、导出到手机 Download")),
                                    Triple("storage", tr("存储空间管理"), tr("查看占用分布、清理缓存与孤立目录")),
                                ),
                                onOpen = { page = it },
                            )
                            "about" -> AboutUpdateSection(onOpenDiagnostics = { page = "diag" })
                            "language" -> LanguageSection()
                            "appearance" -> AppearanceSection()
                            "memory" -> MemorySection(vm)
                            "skills" -> SkillsSection(vm)
                            "plugins" -> BuiltinPluginsSection(vm)
                            "mcp" -> McpPluginsSection(vm)
                            "archive" -> ArchiveSection(vm)
                            "env" -> EnvSection(context)
                            "transfer" -> FileTransferSection(vm, onOpenFileManager = onOpenFileManager)
                            "storage" -> StorageSection(vm)
                            "phone" -> PhoneControlSettings(vm)
                            "netinspect" -> NetInspectSection(vm, onDismissSettings = onDismiss)
                            "kernel" -> KernelSettingsSection(vm)
                            "voice" -> VoiceSection(context)
                            "diag" -> DiagnosticsSection()
                        }
                    }
                }
            }
        }
    }

    if (showExitAccessibilityDialog) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { if (!exiting) showExitAccessibilityDialog = false },
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 1f),
            title = { Text(tr("检测到无障碍服务仍在运行")) },
            text = {
                Text(
                    tr("手机操控无障碍服务由 Android 系统强绑定：若保留开启，退出后系统会立即重新拉起后台进程。\n\n建议选择「彻底杀死（停用无障碍）」以确保进程完全终止（下次使用 @phone 需重新授权无障碍）。"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    enabled = !exiting,
                    onClick = {
                        showExitAccessibilityDialog = false
                        launchExit(disableAccessibility = true)
                    },
                ) {
                    Text(tr("彻底杀死（停用无障碍）"), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    androidx.compose.material3.TextButton(
                        enabled = !exiting,
                        onClick = { showExitAccessibilityDialog = false },
                    ) {
                        Text(tr("取消"))
                    }
                    androidx.compose.material3.TextButton(
                        enabled = !exiting,
                        onClick = {
                            showExitAccessibilityDialog = false
                            launchExit(disableAccessibility = false)
                        },
                    ) {
                        Text(tr("仅停内核"))
                    }
                }
            },
        )
    }
}

internal fun <T> AnimatedContentTransitionScope<T>.horizontalSlide(forward: Boolean): ContentTransform =
    if (forward) {
        (slideInHorizontally(tween(260, easing = FastOutSlowInEasing)) { it } +
            fadeIn(tween(200)))
            .togetherWith(
                slideOutHorizontally(tween(260, easing = FastOutSlowInEasing)) { -it / 3 } +
                    fadeOut(tween(160)),
            )
    } else {
        (slideInHorizontally(tween(260, easing = FastOutSlowInEasing)) { -it / 3 } +
            fadeIn(tween(200)))
            .togetherWith(
                slideOutHorizontally(tween(260, easing = FastOutSlowInEasing)) { it } +
                    fadeOut(tween(160)),
            )
    }

private val PARENT_PAGE = mapOf(
    "appearance" to "general",
    "language" to "general",
    "voice" to "general",
    "memory" to "extensions",
    "skills" to "extensions",
    "plugins" to "extensions",
    "mcp" to "extensions",
    "phone" to "extensions",
    "netinspect" to "extensions",
    "kernel" to "runtime",
    "env" to "runtime",
    "archive" to "data",
    "transfer" to "data",
    "storage" to "data",
    "diag" to "about",
)

private val PAGE_TITLES = mapOf(
    "general" to "通用与外观",
    "extensions" to "能力与扩展",
    "runtime" to "运行与内核",
    "data" to "数据与文件",
    "about" to "关于与更新",
    "language" to "语言",
    "appearance" to "外观与交互",
    "model" to "模型服务",
    "memory" to "记忆",
    "skills" to "技能",
    "plugins" to "内置插件",
    "mcp" to "MCP 服务",
    "archive" to "已归档会话",
    "env" to "运行环境",
    "transfer" to "文件传输",
    "storage" to "存储空间管理",
    "phone" to "手机操控",
    "netinspect" to "流量只读分析",
    "kernel" to "内核设置",
    "voice" to "语音输入",
    "diag" to "诊断",
)

@Composable
private fun SettingsGroupMenu(
    items: List<Triple<String, String, String>>,
    onOpen: (String) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        items.forEach { (key, title, sub) ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .noRippleClickable { onOpen(key) }
                    .padding(horizontal = 4.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = sub,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Text(
                    text = "›",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

/**
 * 设置主列表（精简为 6 个分类入口，细项下沉至各自子页）。
 */
@Composable
private fun SettingsHome(
    exiting: Boolean,
    onOpen: (String) -> Unit,
    onExitApp: () -> Unit,
) {
    val activeLang = AppSettings.language.value
    val items = listOf(
        Triple("model", tr("模型服务"), tr("模型库、供应商、添加与探测")),
        Triple("general", tr("通用与外观"), trf("外观、语言（{0}）、语音输入", activeLang.displayName)),
        Triple("extensions", tr("能力与扩展"), tr("记忆、技能、内置插件、MCP、手机操控")),
        Triple("runtime", tr("运行与内核"), tr("内核设置、Linux 环境与软件包")),
        Triple("data", tr("数据与文件"), tr("归档会话、文件传输、存储空间")),
        Triple("about", tr("关于与更新"), trf("v{0} · 检查更新与诊断日志", com.hxy.codeforge.BuildConfig.VERSION_NAME)),
    )
    Column(modifier = Modifier.fillMaxWidth()) {
        SettingsGroupMenu(items = items, onOpen = onOpen)

        // 最后一行：主动终止内核与服务并杀死当前进程退出程序
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .noRippleClickable { if (!exiting) onExitApp() }
                .padding(horizontal = 4.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (exiting) tr("正在退出 CodeForge…") else tr("退出 CodeForge"),
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.error,
                )
                Text(
                    text = tr("停止内核与服务并结束当前进程"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.78f),
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Text(
                text = "›",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.error.copy(alpha = 0.78f),
            )
        }
    }
}

@Composable
private fun LanguageSection() {
    val selected = AppSettings.language.value
    SectionTitle(tr("界面语言"))
    Text(
        text = tr("仅切换应用界面显示语言，不改变 AI 对话回复、技能提示词与内核协议。"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 12.dp),
    )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        UiLanguage.entries.forEach { lang ->
            val active = lang == selected
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        if (active) Clay.copy(alpha = 0.14f)
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    )
                    .noRippleClickable { AppSettings.setLanguage(lang) }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = lang.displayName,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (active) Clay else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = lang.nativeSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (active) {
                    GlyphIcon(glyph = Glyph.Check, size = 18.dp, color = Clay, strokeWidth = 2.4.dp)
                }
            }
        }
    }
}

private tailrec fun Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}

// 外观

/**
 * 外观与交互。
 *
 * 这里的值只落到 [AppSettings]（持久化），真正的绘制在聊天页：
 * 输入框外观由 Composer 读 `inputBoxStyle`，背景图/模糊/亮度与文字颜色由
 * AppRoot 的根容器读。壳侧**不调**内核 `/api/appearance` —— 那是网页端
 * CSS 变量的入口，原生主题不需要绕一圈。
 */
@Composable
private fun AppearanceSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var copyError by remember { mutableStateOf<String?>(null) }

    // 输入框外观
    SectionTitle(tr("输入框外观"))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            "default" to tr("默认"),
            "black" to tr("黑色"),
            "white" to tr("白色"),
            "clear" to tr("透明"),
        ).forEach { (id, label) ->
            ChoiceChip(label, AppSettings.inputBoxStyle.value == id) {
                AppSettings.setInputBoxStyle(id)
            }
        }
    }
    Text(
        text = tr("「默认」跟随主题；透明会露出背景图。样式在聊天页的输入卡上生效。"),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 6.dp),
    )

    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(vertical = 14.dp),
    )

    // 背景图
    SectionTitle(tr("背景图"))
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val path = copyBackgroundImage(context, uri)
                if (path != null) {
                    AppSettings.setBackgroundImage(path)
                    copyError = null
                } else {
                    // 相册给的 uri 可能读不了（云端图片/权限），不能让用户以为选上了
                    copyError = tr("读取所选图片失败，换一张本地图片试试")
                }
            }
        }
    }
    val bgPath = AppSettings.backgroundImagePath.value
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = if (bgPath.isBlank()) {
                tr("未设置（默认纯色背景）")
            } else {
                trf("当前：{0}", bgPath.substringAfterLast('/'))
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        SmallPill(tr("选择图片")) {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        if (bgPath.isNotBlank()) {
            SmallPill(tr("清除")) {
                AppSettings.setBackgroundImage("")
                runCatching { java.io.File(bgPath).delete() }
            }
        }
    }
    copyError?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 4.dp),
        )
    }

    // 模糊 / 亮度
    var blur by remember { mutableFloatStateOf(AppSettings.backgroundBlur.intValue.toFloat()) }
    Text(
        text = trf("背景模糊：{0} dp", blur.roundToInt()),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(top = 12.dp),
    )
    Slider(
        value = blur,
        onValueChange = { blur = it },
        // 拖拽期间只改本地值，松手才落盘 —— 每一帧都写 prefs 会白刷一串磁盘 IO
        onValueChangeFinished = { AppSettings.setBackgroundBlur(blur.roundToInt()) },
        valueRange = 0f..AppSettings.BACKGROUND_BLUR_MAX.toFloat(),
        steps = AppSettings.BACKGROUND_BLUR_MAX - 1,
    )

    var brightness by remember {
        mutableFloatStateOf(AppSettings.backgroundBrightness.intValue.toFloat())
    }
    Text(
        text = trf("背景亮度：{0}%", brightness.roundToInt()),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
    )
    Slider(
        value = brightness,
        onValueChange = { brightness = it },
        onValueChangeFinished = { AppSettings.setBackgroundBrightness(brightness.roundToInt()) },
        valueRange = AppSettings.BACKGROUND_BRIGHTNESS_MIN.toFloat()..AppSettings.BACKGROUND_BRIGHTNESS_MAX.toFloat(),
        steps = AppSettings.BACKGROUND_BRIGHTNESS_MAX - AppSettings.BACKGROUND_BRIGHTNESS_MIN - 1,
    )

    // 文字颜色
    SectionTitle(tr("文字颜色"))
    val colorOverride = AppSettings.textColorOverride.value
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("" to tr("自动"), "#1F1E1C" to tr("深色"), "#FAF7F0" to tr("浅色")).forEach { (id, label) ->
            ChoiceChip(label, colorOverride == id) { AppSettings.setTextColorOverride(id) }
        }
    }
    Text(
        text = tr("「自动」按背景亮度决定黑/白；手动设置优先级更高。"),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 6.dp),
    )
    var hexDraft by remember(colorOverride) {
        mutableStateOf(colorOverride)
    }
    OutlinedTextField(
        value = hexDraft,
        onValueChange = { raw ->
            val v = raw.filter { it == '#' || it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }.take(7)
            hexDraft = v
            // 合法才写回；半截输入不落盘，避免把主题刷成随机色
            if (v.matches(Regex("^#[0-9A-Fa-f]{6}$"))) AppSettings.setTextColorOverride(v)
        },
        label = { Text(tr("自定义颜色（#RRGGBB，留空=自动）")) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    )

    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(vertical = 14.dp),
    )

    // 系统状态栏
    // 默认关闭（= 隐藏状态栏）：聊天页要的是整屏，状态栏那条会把顶栏往下压。
    // 真正的 show/hide 在 MainActivity 的 WindowInsetsController 里做，
    // 这里只落持久化值；隐藏后 safeDrawing 顶 inset 自动变 0，布局不用跟着改。
    SectionTitle(tr("系统状态栏"))
    val showStatusBar = AppSettings.showStatusBar.value
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { AppSettings.setShowStatusBar(!showStatusBar) }
            .padding(vertical = 12.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = tr("显示系统状态栏"),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = tr("关闭后 app 内容顶到屏幕最上方"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Switch(
            checked = showStatusBar,
            onCheckedChange = { AppSettings.setShowStatusBar(it) },
            colors = SwitchDefaults.colors(checkedTrackColor = Clay),
        )
    }

    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(vertical = 14.dp),
    )

    // 横屏旋转
    SectionTitle(tr("横屏旋转"))
    val rotateEnabled = AppSettings.rotateWithDevice.value
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { AppSettings.setRotateWithDevice(!rotateEnabled) }
            .padding(vertical = 12.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = tr("横持时旋转界面"),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = tr("开启后跟随系统方向自动旋转（竖屏手机布局、横屏平板布局）；关闭后锁定竖屏"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Switch(
            checked = rotateEnabled,
            onCheckedChange = { AppSettings.setRotateWithDevice(it) },
            colors = SwitchDefaults.colors(checkedTrackColor = Clay),
        )
    }
}

/**
 * 把相册选的图复制到应用私有目录。
 *
 * 不保存 content:// —— Photo Picker 给的临时读权限进程死后就失效，
 * 下次启动背景会白屏。落地成一个固定文件名，旧图顺手删掉。
 */
private suspend fun copyBackgroundImage(context: Context, uri: Uri): String? =
    withContext(Dispatchers.IO) {
        runCatching {
            val dir = java.io.File(context.filesDir, "appearance").apply { mkdirs() }
            val ext = when (context.contentResolver.getType(uri)) {
                "image/png" -> "png"
                "image/webp" -> "webp"
                else -> "jpg"
            }
            val target = java.io.File(dir, "background.$ext")
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { out -> input.copyTo(out) }
            } ?: return@runCatching null
            // 旧背景（换过扩展名会留下另一个文件）在写入成功后再删
            dir.listFiles()?.forEach { if (it != target) it.delete() }
            target.absolutePath
        }.getOrNull()
    }

// 归档

/**
 * 已归档会话管理页。
 *
 * 归档后的会话不再出现在侧栏；这里给恢复与永久删除两个出口。
 * 内核按「归档满 10 天」自动清理 —— 这是内核行为，壳侧只展示说明，不做定时任务。
 */
@Composable
private fun ArchiveSection(vm: ChatViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    var pendingDelete by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { vm.loadArchived() }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = trf("已归档会话（{0}）", state.archivedSessions.size),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        SmallPill(tr("刷新")) { vm.loadArchived() }
    }
    Text(
        text = tr("归档满 10 天由内核自动永久删除（内核行为，壳侧不做定时任务）。这里的「永久删除」立即移除，不可恢复。"),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
    )
    if (state.archivedSessions.isEmpty()) {
        Text(
            text = tr("（没有已归档的会话）"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp),
        )
    }
    state.archivedSessions.forEach { s ->
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (s.title == "新建会话") tr("新建会话") else s.title.ifBlank { tr("未命名会话") },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
                if (s.updatedAt > 0) {
                    Text(
                        text = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                            .format(java.util.Date(s.updatedAt)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                text = tr("恢复"),
                style = MaterialTheme.typography.labelSmall,
                color = Clay,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .noRippleClickable {
                        vm.unarchive(s.id)
                        // 恢复后归档列表要自己重拉（内核不推帧，同 P-022）
                        vm.loadArchived()
                    }
                    .padding(horizontal = 8.dp, vertical = 5.dp),
            )
            Text(
                text = if (pendingDelete == s.id) tr("确认删除") else tr("永久删除"),
                style = MaterialTheme.typography.labelSmall,
                color = if (pendingDelete == s.id) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .noRippleClickable {
                        if (pendingDelete == s.id) {
                            vm.deleteSession(s.id)
                            pendingDelete = null
                            // deleteSession 只刷新主列表，归档列表要补一次
                            vm.loadArchived()
                        } else {
                            pendingDelete = s.id
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 5.dp),
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

// 运行环境

@Composable
private fun EnvSection(context: Context) {
    SectionTitle(tr("兼容环境"))
    LaunchedEffect(Unit) { EnvKit.refresh(context) }
    val envStatus = EnvKit.status.collectAsStateWithLifecycle().value
    val envText = when (envStatus) {
        is EnvKit.Status.Preparing -> trf("准备中 {0}%", envStatus.percent)
        EnvKit.Status.Ready -> tr("已就绪")
        is EnvKit.Status.Failed -> envStatus.message
        EnvKit.Status.Idle -> tr("未就绪")
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = envText,
            style = MaterialTheme.typography.bodySmall,
            color = if (envStatus is EnvKit.Status.Failed) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.weight(1f),
        )
        if (envStatus !is EnvKit.Status.Preparing) {
            Text(
                text = if (envStatus is EnvKit.Status.Ready) tr("重新准备") else tr("立即准备"),
                style = MaterialTheme.typography.labelMedium,
                color = Clay,
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .noRippleClickable {
                        // 重装走 IO 线程（reset 主线程删 3800+ 文件会 ANR）
                        EnvKit.reprepare(context)
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }

    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(vertical = 16.dp),
    )

    // 环境软件包（apk 安装语言运行时）
    EnvPackagesSection()
}

// 语音

@Composable
private fun VoiceSection(context: Context) {
    val keyboard = LocalSoftwareKeyboardController.current
    SectionTitle(tr("语音输入"))

    Text(
        text = tr("语音输入只走云端识别：请在下方启用并填入 API Key（需自备），由云端完成转写。"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 10.dp),
    )

    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(vertical = 14.dp),
    )

    // 云端识别（硅基流动）
    // 语音识别单独一套云 API 配置：不与聊天模型供应商混用 —— 两套 Key、两套计费，
    // 共用一份配置会让「换个聊天模型」顺手把语音链路改坏，故两边互不污染。
    SectionTitle(tr("云端识别（硅基流动）"))

    val cloudEnabled = AppSettings.sttCloudEnabled.value
    val cloudClean = AppSettings.sttCloudClean.value
    var saveNotice by remember { mutableStateOf<String?>(null) }

    var keyDraft by rememberSaveable { mutableStateOf(AppSettings.sttCloudApiKey.value) }
    var baseDraft by rememberSaveable { mutableStateOf(AppSettings.sttCloudBaseUrl.value) }
    var modelDraft by rememberSaveable { mutableStateOf(AppSettings.sttCloudModel.value) }

    val latestEnabled by rememberUpdatedState(cloudEnabled)
    val latestClean by rememberUpdatedState(cloudClean)
    val latestKey by rememberUpdatedState(keyDraft)
    val latestBase by rememberUpdatedState(baseDraft)
    val latestModel by rememberUpdatedState(modelDraft)

    // 离开或收起设置页时再按当前输入框内容同步落盘一次，防止中文输入法组合缓冲区或快速返回漏写
    DisposableEffect(Unit) {
        onDispose {
            AppSettings.saveSttCloudConfig(
                enabled = latestEnabled,
                apiKey = latestKey,
                baseUrl = latestBase,
                model = latestModel,
                clean = latestClean,
            )
        }
    }

    fun applyAndConfirm() {
        keyboard?.hide()
        val trimmedKey = keyDraft.trim()
        val normalizedBase = baseDraft.trim().ifBlank { AppSettings.STT_CLOUD_DEFAULT_BASE_URL }
        val normalizedModel = modelDraft.trim().ifBlank { AppSettings.STT_CLOUD_DEFAULT_MODEL }
        val targetEnabled = cloudEnabled || trimmedKey.isNotBlank()
        keyDraft = trimmedKey
        baseDraft = normalizedBase
        modelDraft = normalizedModel
        AppSettings.saveSttCloudConfig(
            enabled = targetEnabled,
            apiKey = trimmedKey,
            baseUrl = normalizedBase,
            model = normalizedModel,
            clean = cloudClean,
        )
        saveNotice = if (targetEnabled && trimmedKey.isNotBlank()) {
            if (!cloudEnabled) tr("已保存并自动开启，立即生效") else tr("已保存并实时生效")
        } else {
            tr("配置已保存；请填写 API Key 后使用语音输入")
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable {
                AppSettings.setSttCloudEnabled(!cloudEnabled)
                saveNotice = null
            }
            .padding(vertical = 10.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = tr("启用云端语音识别"),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = tr("开启且填好 Key 后，语音优先走云端转写"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Switch(
            checked = cloudEnabled,
            onCheckedChange = {
                AppSettings.setSttCloudEnabled(it)
                saveNotice = null
            },
            colors = SwitchDefaults.colors(checkedTrackColor = Clay),
        )
    }

    OutlinedTextField(
        value = keyDraft,
        onValueChange = {
            keyDraft = it
            AppSettings.setSttCloudApiKey(it)
            saveNotice = null
        },
        label = { Text("API Key") },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { applyAndConfirm() }),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
    )
    Text(
        text = tr("仅存本机加密存储；音频会发送到上面的服务地址，由云端完成转写。"),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
    )

    OutlinedTextField(
        value = baseDraft,
        onValueChange = {
            baseDraft = it
            AppSettings.setSttCloudBaseUrl(it)
            saveNotice = null
        },
        label = { Text(tr("服务地址（默认硅基流动）")) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { applyAndConfirm() }),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
    )
    Text(
        text = trf("默认 {0}（OpenAI 兼容 /audio/transcriptions）。", AppSettings.STT_CLOUD_DEFAULT_BASE_URL),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
    )

    OutlinedTextField(
        value = modelDraft,
        onValueChange = {
            modelDraft = it
            AppSettings.setSttCloudModel(it)
            saveNotice = null
        },
        label = { Text(trf("模型（默认 {0}）", AppSettings.STT_CLOUD_DEFAULT_MODEL)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { applyAndConfirm() }),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable {
                AppSettings.setSttCloudClean(!cloudClean)
                saveNotice = null
            }
            .padding(vertical = 10.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = tr("过滤情感标记（🎼😼 等）"),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = tr("去掉 SenseVoice 插进正文的符号，只留文字"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Switch(
            checked = cloudClean,
            onCheckedChange = {
                AppSettings.setSttCloudClean(it)
                saveNotice = null
            },
            colors = SwitchDefaults.colors(checkedTrackColor = Clay),
        )
    }

    val readyNow = cloudEnabled && AppSettings.sttCloudApiKey.value.isNotBlank()
    Text(
        text = when {
            readyNow -> tr("当前状态：已就绪并实时生效，回到聊天页即可直接使用")
            !cloudEnabled && keyDraft.isNotBlank() -> tr("当前状态：已填 Key，开启开关或点下方保存即可立即生效")
            !cloudEnabled -> tr("当前状态：未启用，请打开开关并填入 API Key")
            else -> tr("当前状态：已开启，请填写 API Key")
        },
        style = MaterialTheme.typography.labelSmall,
        color = if (readyNow) Clay else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = tr("保存并应用"),
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
            color = androidx.compose.ui.graphics.Color.White,
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(Clay)
                .clickable { applyAndConfirm() }
                .padding(horizontal = 16.dp, vertical = 9.dp),
        )
        saveNotice?.let { msg ->
            Text(
                text = msg,
                style = MaterialTheme.typography.labelSmall,
                color = Clay,
                modifier = Modifier.weight(1f),
            )
        }
    }

    Spacer(Modifier.height(4.dp))
}

@Composable
private fun DiagnosticsSection() {
    SectionTitle(tr("诊断"))
    DiagnosticsRow()
}

/** 诊断面板：查看、复制与导出崩溃现场及运行日志。 */
@Composable
private fun DiagnosticsRow() {
    val context = LocalContext.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    var logText by remember { mutableStateOf("") }
    var exportResult by remember { mutableStateOf<String?>(null) }
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val scope = rememberCoroutineScope()

    fun latestLogs(): String {
        val dir = java.io.File(context.filesDir, "logs")
        val crashes = dir.listFiles { f -> f.name.startsWith("crash-") }
            ?.sortedByDescending { it.name }?.take(2)
            ?.map { "===== ${it.name} =====\n" + it.readText().take(2000) }
            ?.joinToString("\n\n").orEmpty()
        val env = java.io.File(dir, "env.log").takeIf { it.exists() }?.readText()?.takeLast(1500).orEmpty()
        return buildString {
            if (crashes.isNotBlank()) append(trf("【崩溃记录】\n{0}\n\n", crashes))
            if (env.isNotBlank()) append(trf("【环境日志】\n{0}\n\n", env))
            if (isEmpty()) append(tr("暂无日志（无崩溃记录、环境未跑过流水线）"))
        }
    }

    /**
     * 全量日志导出到系统下载文件夹：崩溃文件不截断，env/kernel 各留尾 100KB。
     * 29+ 走 MediaStore.Downloads（免权限）；26-28 直写公共目录（需存储权限，
     * 未授权给指引不弹窗 —— 老系统占比极低，不值得为此加一套权限流程）。
     * 读文件在 IO 线程（kernel.log 可能上 MB，主线程读必卡）。
     */
    fun exportLogs(): String {
        val dir = java.io.File(context.filesDir, "logs")
        val sb = StringBuilder()
        dir.listFiles { f -> f.name.startsWith("crash-") }
            ?.sortedByDescending { it.name }
            ?.forEach { sb.append("===== ${it.name} =====\n").append(it.readText()).append("\n\n") }
        java.io.File(dir, "env.log").takeIf { it.exists() }?.let {
            sb.append(tr("===== env.log（尾 100KB）=====\n")).append(it.readText().takeLast(100 * 1024)).append("\n\n")
        }
        java.io.File(dir, "kernel.log").takeIf { it.exists() }?.let {
            sb.append(tr("===== kernel.log（尾 100KB）=====\n")).append(it.readText().takeLast(100 * 1024)).append("\n\n")
        }
        if (sb.isEmpty()) return tr("没有可导出的日志")
        val name = "CodeForge-logs-" +
            java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) +
            ".txt"
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val cv = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
                }
                val uri = context.contentResolver.insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    cv,
                ) ?: return tr("写入下载文件夹失败")
                context.contentResolver.openOutputStream(uri)?.use {
                    it.write(sb.toString().toByteArray())
                } ?: return tr("写入下载文件夹失败")
                trf("已导出：Download/{0}", name)
            } else {
                if (androidx.core.content.ContextCompat.checkSelfPermission(
                        context,
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    return tr("此系统版本导出需要存储权限，请在系统设置中授予后重试")
                }
                val d = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS,
                )
                d.mkdirs()
                java.io.File(d, name).writeText(sb.toString())
                trf("已导出：Download/{0}", name)
            }
        } catch (e: Exception) {
            trf("导出失败：{0}", e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 把日志写成文件、挂到系统分享面板。
     *
     * 与「导出」的区别：导出是落到 Download 让用户自己找，发送是直接拉系统分享
     * （即时通讯 / 邮件 / 网盘等系统分享目标）。日志先写 cache/logs/，经 FileProvider 授权读取，
     * 分享结束后系统回收 cache，不占用户空间。
     */
    fun shareLogs() {
        val text = StringBuilder()
        val dir = java.io.File(context.filesDir, "logs")
        dir.listFiles { f -> f.name.startsWith("crash-") }
            ?.sortedByDescending { it.name }
            ?.forEach { text.append("===== ${it.name} =====\n").append(it.readText()).append("\n\n") }
        listOf("env.log", "kernel.log").forEach { n ->
            java.io.File(dir, n).takeIf { it.exists() }?.let {
                text.append(trf("===== {0}（尾 100KB）=====\n", n))
                    .append(it.readText().takeLast(100 * 1024)).append("\n\n")
            }
        }
        if (text.isEmpty()) {
            exportResult = tr("没有可发送的日志")
            return
        }
        val name = "CodeForge-logs-" +
            java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                .format(java.util.Date()) + ".txt"
        runCatching {
            val cacheDir = java.io.File(context.cacheDir, "logs").apply { mkdirs() }
            val f = java.io.File(cacheDir, name)
            f.writeText(text.toString())
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                f,
            )
            val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                putExtra(android.content.Intent.EXTRA_SUBJECT, tr("CodeForge 诊断日志"))
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(
                android.content.Intent.createChooser(send, tr("发送日志")),
            )
        }.onFailure {
            exportResult = trf("发送失败：{0}", it.message ?: it.javaClass.simpleName)
        }
    }

    // 导出结果短暂展示后自清
    LaunchedEffect(exportResult) {
        if (exportResult != null) {
            kotlinx.coroutines.delay(3_200)
            exportResult = null
        }
    }

    Column(modifier = Modifier.padding(top = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = tr("崩溃与环境日志"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = tr("导出"),
                style = MaterialTheme.typography.labelMedium,
                color = Clay,
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .noRippleClickable {
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val r = exportLogs()
                            exportResult = r
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
            Text(
                text = tr("发送"),
                style = MaterialTheme.typography.labelMedium,
                color = Clay,
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .noRippleClickable {
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) { shareLogs() }
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
            Text(
                text = if (expanded) tr("收起") else tr("查看"),
                style = MaterialTheme.typography.labelMedium,
                color = Clay,
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .noRippleClickable {
                        expanded = !expanded
                        if (expanded) logText = latestLogs()
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
            if (expanded) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = tr("复制"),
                    style = MaterialTheme.typography.labelMedium,
                    color = Clay,
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .noRippleClickable {
                            scope.launch {
                                val data = android.content.ClipData.newPlainText("logs", logText)
                                clipboard.setClipEntry(androidx.compose.ui.platform.ClipEntry(data))
                            }
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
        if (exportResult != null) {
            Text(
                text = exportResult.orEmpty(),
                style = MaterialTheme.typography.labelSmall,
                color = Clay,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        if (expanded) {
            Text(
                text = logText,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(top = 8.dp)
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
                    .padding(10.dp),
            )
        }
    }
}

// 通用子件

/** 子页里的小节标题（本文件内若干区块共用；私有不外泄，避免与其他并行文件同名冲突）。 */
@Composable
internal fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(top = 4.dp, bottom = 6.dp),
    )
}

/** 胶囊选择片：选中填陶土橘，未选中暖灰。 */
@Composable
internal fun ChoiceChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(if (selected) Clay else MaterialTheme.colorScheme.surfaceVariant)
            .noRippleClickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

/** 行内动作胶囊；primary = 陶土橘实心，danger = 红字。 */
@Composable
internal fun SmallPill(
    label: String,
    primary: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = if (primary) Clay else MaterialTheme.colorScheme.surfaceVariant
    val fg = when {
        primary -> MaterialTheme.colorScheme.onPrimary
        danger -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurface
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .noRippleClickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = label, style = MaterialTheme.typography.labelMedium, color = fg)
    }
}

/** 子页顶部的返回行。 */
@Composable
internal fun BackRow(onBack: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .noRippleClickable(onClick = onBack)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlyphIcon(Glyph.Back, 16.dp, Clay, strokeWidth = 2.4.dp)
        Spacer(Modifier.width(6.dp))
        Text(
            text = tr("返回"),
            style = MaterialTheme.typography.bodyMedium,
            color = Clay,
        )
    }
}

/** 主列表里的子页入口：标题 + 右侧计数 + 箭头。 */
@Composable
internal fun SubPageEntry(title: String, count: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .noRippleClickable(onClick = onClick)
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (count.isNotEmpty()) {
            Text(
                text = count,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = "  ›",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

