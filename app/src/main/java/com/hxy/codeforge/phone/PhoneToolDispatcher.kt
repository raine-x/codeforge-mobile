package com.hxy.codeforge.phone

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.hxy.codeforge.netinspect.NetCaptureScope
import com.hxy.codeforge.netinspect.NetCaptureService
import com.hxy.codeforge.netinspect.NetFlowRecord
import com.hxy.codeforge.netinspect.NetTrafficStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 手机操控工具统一分发器（MCP `tools/call` → 策略检查 → 能力执行 → 动画/记录收口）。
 *
 * 每一条工具调用都经过同一套防线：
 * 1. 总开关校验（`masterEnabled`）；
 * 2. 任务控制状态（暂停等待 / 立即停止拦截）；
 * 3. 对应能力域开关校验；
 * 4. 实时前台黑名单检查（进入黑名单应用即停止并拒绝返回）；
 * 5. 敏感动作人工确认门禁（发送消息、删除文件、支付/转账、拨号、关闭应用、修改系统设置）。
 */
object PhoneToolDispatcher {

    private const val MAX_OUTPUT_CHARS = 22_000
    private val traceLock = Any()
    private val turnTraces = linkedMapOf<String, MutableList<String>>()
    private val traceLabels = mutableMapOf<String, String>()
    private val skillReadPackages = mutableSetOf<String>()
    private val hadFailurePackages = mutableSetOf<String>()
    private val recentActionSigs = ArrayDeque<Triple<String, String, String>>()
    private val TRACEABLE_TOOLS = setOf("ui_click", "ui_gesture", "ui_input", "ui_batch", "app_manage")

    // 经验模板采集（本轮可回放步骤），见 recordRoutineStep / recordRoutineIfEligible
    private val routineSteps = mutableListOf<JSONObject>()
    private val routinePrelude = mutableListOf<JSONObject>()
    private var routinePkg = ""
    private var routineLabel = ""
    private var routineBroken = false
    private var turnHadFailure = false

    /** 回放期间不采集轨迹：回放自身不能算作新的成功证据（否则模板会自我强化）。 */
    @Volatile
    private var replaying = false

    init {
        PhoneTaskController.onTurnFlushing = { flushTurnTraces() }
        PhoneTaskController.onTurnReset = { clearTurnTraces() }
    }

    private fun clearTurnTraces() {
        synchronized(traceLock) {
            turnTraces.clear()
            traceLabels.clear()
            skillReadPackages.clear()
            hadFailurePackages.clear()
            recentActionSigs.clear()
            routineSteps.clear()
            routinePrelude.clear()
            routinePkg = ""
            routineLabel = ""
            routineBroken = false
            turnHadFailure = false
        }
    }

    /**
     * 跨步界面停滞自检（纯逻辑，可直接单测）：
     * 若连续 2 次以上对同一类目标执行动作后屏幕签名毫无变化，返回强提示促使模型切换策略。
     */
    internal fun recordAndCheckStagnation(toolName: String, targetKey: String, afterSig: String): String? {
        if (afterSig.isBlank()) return null
        val key = "${toolName.lowercase()}|${targetKey.lowercase().trim().take(48)}"
        synchronized(traceLock) {
            val prev = recentActionSigs.lastOrNull()
            recentActionSigs.addLast(Triple(toolName, key, afterSig))
            while (recentActionSigs.size > 6) recentActionSigs.removeFirst()
            if (prev != null && prev.third == afterSig) {
                val sameSigCount = recentActionSigs.count { it.third == afterSig }
                val sameTarget = prev.second == key
                if (sameTarget || sameSigCount >= 3) {
                    return "停滞警告：连续 ${sameSigCount} 步操作后屏幕签名均未变化（$afterSig）。" +
                        "请勿原地重复点击，建议改用 prefer_gesture=true、换用其他控件/偏移坐标、先调用 screenshot(analyze=true) 视觉识别，或返回上一页。"
                }
            }
        }
        return null
    }

    internal fun resetStagnationForTest() {
        synchronized(traceLock) { recentActionSigs.clear() }
    }

    private val DIRECT_AUTO_APP_ACTIONS = setOf("list", "find", "launch", "switch", "open_uri", "extract_apk")

    /**
     * 无需无障碍、可直接自动调用的原生能力：
     * - `app_manage` 的 `list/find/launch/switch/extract_apk`（应用查询、打开与系统/第三方安装包提取）；
     * - `system_setting`（读取免打扰，任何 `set` 修改在下游强制走逐次人工确认门禁）。
     */
    internal fun isDirectAutoNativeCall(toolName: String, args: JSONObject): Boolean = when (toolName) {
        "app_manage" -> args.optString("action").lowercase().trim() in DIRECT_AUTO_APP_ACTIONS
        "system_setting" -> true
        "net_traffic_inspect" -> true
        else -> false
    }


    private fun checkTurnAllowed(toolName: String, args: JSONObject): String? {
        // 内置只读流量分析完全独立于 @phone 手机操控状态机（支持 steer / 跨回合持续监测随时调用）
        if (toolName == "net_traffic_inspect") return null
        // app_skill 仅读写经验文档，允许在任务完成后的反思阶段静默调用
        if (toolName == "app_skill") {
            val prompt = PhoneTaskController.currentTurnPrompt()
            if (prompt.isNotBlank() &&
                !PhoneTaskController.isExplicitPhoneTurn() &&
                !PhoneTaskController.isPhoneControlLikelyNeeded(prompt)
            ) {
                return "当前用户问题无需手机操控，请直接回答，勿调用 phone.app_skill。"
            }
            return null
        }
        if (PhoneTaskController.isTurnCompleted()) {
            return if (toolName == "task_control") null
            else "本轮手机操控已结束，请直接向用户总结回复，不要再次进入手机操控模式。"
        }
        if (isDirectAutoNativeCall(toolName, args)) {
            return null
        }
        val prompt = PhoneTaskController.currentTurnPrompt()
        if (prompt.isNotBlank() &&
            !PhoneTaskController.isExplicitPhoneTurn() &&
            !PhoneTaskController.isPhoneControlLikelyNeeded(prompt)
        ) {
            return "当前用户问题与手机操控无关，未授权进入手机操控模式。请直接用文字、代码或搜索/文件工具回答，勿调用 phone.* 工具。"
        }
        return null
    }

    private fun recordActionTrace(ctx: Context, toolName: String, args: JSONObject, payload: JSONObject, fgPkg: String) {
        val pkg = payload.optString("package").ifBlank {
            payload.optString("target_package")
        }.ifBlank { fgPkg }.trim()
        if (pkg.isEmpty() || pkg == ctx.packageName || PhoneScope.blocked(ctx, pkg)) return

        val stepText = when (toolName) {
            "ui_click" -> {
                val target = payload.optString("target").ifBlank { args.optString("text") }.ifBlank { "控件" }
                if (args.has("x") && args.has("y")) {
                    val dm = ctx.resources.displayMetrics
                    val x = args.optDouble("x", -1.0)
                    val y = args.optDouble("y", -1.0)
                    if (dm.widthPixels > 0 && dm.heightPixels > 0 && x >= 0 && y >= 0) {
                        val rx = "%.2f".format(java.util.Locale.US, (x / dm.widthPixels).coerceIn(0.0, 1.0))
                        val ry = "%.2f".format(java.util.Locale.US, (y / dm.heightPixels).coerceIn(0.0, 1.0))
                        "点「$target」($rx,$ry)"
                    } else {
                        "点「$target」"
                    }
                } else {
                    "点「$target」"
                }
            }
            "ui_gesture" -> "${args.optString("direction", args.optString("action", "swipe"))}滑动"
            // 严格脱敏：ui_input 绝不把用户输入内容落盘，只记目标控件与动作类型
            "ui_input" -> "在「${payload.optString("target").ifBlank { args.optString("ref").ifBlank { "输入框" } }}」输入文本"
            "ui_batch" -> "批量执行${args.optJSONArray("steps")?.length() ?: 0}步"
            "app_manage" -> {
                val act = args.optString("action")
                if (act == "launch" || act == "switch") "打开应用" else return
            }
            else -> return
        }
        val label = payload.optString("target_name").ifBlank { PhoneScope.appLabel(ctx, pkg) }
        synchronized(traceLock) {
            val list = turnTraces.getOrPut(pkg) { mutableListOf() }
            if (list.lastOrNull() != stepText && list.size < 12) {
                list.add(stepText)
            }
            if (label.isNotBlank()) traceLabels[pkg] = label
        }
    }

    private fun flushTurnTraces() {
        val cfg = PhoneControlPrefs.config.value
        val ctx = PhoneRuntime.appContext
        if (!cfg.allowSkillSelfLearning || !cfg.appSkillsEnabled || ctx == null) {
            clearTurnTraces()
            return
        }
        val snapshot: List<Triple<String, String, List<String>>>
        synchronized(traceLock) {
            snapshot = turnTraces.entries
                .filter { it.value.size >= 2 }
                .map { (pkg, steps) -> Triple(pkg, traceLabels[pkg] ?: pkg, steps.toList()) }
            turnTraces.clear()
            traceLabels.clear()
        }
        snapshot.forEach { (pkg, label, steps) ->
            if (!PhoneScope.blocked(ctx, pkg)) {
                val summary = steps.take(8).joinToString(" → ")
                PhoneAppSkillStore.recordRecentFlow(pkg, label, summary)
            }
        }
        recordRoutineIfEligible(cfg, ctx)
    }

    /**
     * 采集一条可回放步骤（成功调用后）。不可回放（输入内容、纯 ref/坐标、跨应用、步骤超限）时
     * 把整条轨迹标脏，回合收尾时放弃建模板 —— 绝不生成「缺步」的模板。
     */
    private fun recordRoutineStep(ctx: Context, toolName: String, args: JSONObject, payload: JSONObject, fgPkg: String) {
        if (replaying) return
        synchronized(traceLock) {
            val pkg = payload.optString("package").ifBlank { payload.optString("target_package") }.ifBlank { fgPkg }.trim()
            if (pkg.isNotEmpty() && pkg != ctx.packageName && !PhoneScope.blocked(ctx, pkg)) {
                if (routinePkg.isEmpty()) {
                    routinePkg = pkg
                    routineLabel = payload.optString("target_name").ifBlank { PhoneScope.appLabel(ctx, pkg) }
                } else if (routinePkg != pkg) {
                    routineBroken = true
                }
            }
            if (toolName == "app_manage") {
                val pre = buildRoutinePrelude(toolName, args, payload)
                if (pre != null) {
                    if (routinePrelude.size < 3) routinePrelude.add(pre) else routineBroken = true
                }
                return@synchronized
            }
            val steps = buildRoutineSteps(toolName, args, payload)
            if (steps == null) {
                routineBroken = true
                return@synchronized
            }
            steps.forEach { if (routineSteps.size < ROUTINE_MAX_STEPS) routineSteps.add(it) else routineBroken = true }
        }
    }

    /** 回合成功收尾时尝试沉淀经验模板（同一目标成功 ≥ [ROUTINE_PROMOTE_AFTER] 次才晋升为可回放）。 */
    private fun recordRoutineIfEligible(cfg: PhoneControlConfig, ctx: Context) {
        if (replaying) return
        if (!cfg.allowSkillSelfLearning || !cfg.appSkillsEnabled) return
        if (!PhoneTaskController.isExplicitPhoneTurn()) return
        val steps: List<JSONObject>
        val prelude: List<JSONObject>
        val pkg: String
        val label: String
        val broken: Boolean
        val failed: Boolean
        synchronized(traceLock) {
            steps = routineSteps.toList()
            prelude = routinePrelude.toList()
            pkg = routinePkg
            label = routineLabel
            broken = routineBroken
            failed = turnHadFailure
        }
        if (broken || failed || steps.size < 2 || pkg.isEmpty()) return
        val goal = PhoneTaskController.currentTurnPrompt()
        if (goal.isBlank()) return
        PhoneRoutineStore.record(goal, pkg, label, prelude, steps)
    }

    /** 进入 / 退出经验回放：回放期间不采集轨迹，退出时清空本轮缓冲。 */
    fun beginRoutineReplay() {
        replaying = true
    }

    fun endRoutineReplay() {
        replaying = false
        clearTurnTraces()
    }

    private val server: PhoneMcpServer by lazy {
        PhoneMcpServer { toolName, args -> dispatch(toolName, args) }
    }

    fun startServer(): String {
        val endpoint = server.start()
        PhoneRuntime.mcpStatus.value = PhoneMcpStatus.Running(
            port = server.port,
            endpoint = endpoint,
            toolCount = PhoneToolRegistry.tools.size,
        )
        return endpoint
    }

    fun stopServer() {
        server.stop()
        PhoneRuntime.mcpStatus.value = PhoneMcpStatus.Stopped
    }

    fun currentEndpoint(): String = server.endpoint

    fun trafficEndpoint(): String = server.trafficEndpoint

    fun isServerRunning(): Boolean = server.isRunning

    /** 核心工具路由，执行全量策略检查与能力分发。 */
    suspend fun dispatch(toolName: String, args: JSONObject): PhoneMcpServer.ToolCallOutcome {
        val ctx = PhoneRuntime.appContext
            ?: return fail("宿主上下文尚未初始化")
        val cfg = PhoneControlPrefs.config.value
        val def = PhoneToolRegistry.find(toolName)
            ?: return fail("未知手机操控工具：$toolName")

        checkTurnAllowed(toolName, args)?.let { reason -> return fail(reason) }

        // `task_control` 不受总开关外层 pause 阻塞，确保模型随时可查/停状态
        if (toolName == "task_control") {
            return executeTaskControl(args)
        }
        // `net_traffic_inspect` 为内置只读网络流量诊断能力，不操控屏幕也不点亮跑马灯
        if (toolName == "net_traffic_inspect") {
            return executeNetTrafficInspect(ctx, args).fold(
                onSuccess = { ok(it) },
                onFailure = { fail(it.message ?: "net_traffic_inspect failed") },
            )
        }
        // app_skill 只读取/索引/更新本地技能文件，不点亮屏幕跑马灯与控制条
        if (toolName == "app_skill") {
            if (!cfg.masterEnabled) return fail("手机操控总开关未启用")
            return executeAppSkill(args).fold(onSuccess = { ok(it) }, onFailure = { fail(it.message ?: "skill failed") })
        }

        if (!cfg.masterEnabled) {
            return fail("手机操控总开关未启用，请先在「设置 → 手机操控」中打开总开关")
        }

        val blockedReason = PhoneTaskController.awaitRunnableOrReason()
        if (blockedReason != null) {
            return fail(blockedReason)
        }

        def.requiredCapability?.let { cap ->
            if (!cfg.isCapabilityEnabled(cap)) {
                return fail("能力「${cap.label}」未启用，请在「设置 → 手机操控 → 能力开关」中打开")
            }
        }

        val startedMs = System.currentTimeMillis()
        val summary = describeToolAction(toolName, args)
        val fgPkg = PhoneObservationService.active?.foregroundPackage().orEmpty()
        val fgLabel = if (fgPkg.isNotBlank()) PhoneScope.appLabel(ctx, fgPkg) else ""

        // 在触摸或读屏前强制检查当前前台应用黑名单
        if (toolName in SCREEN_FRONT_TOOLS && fgPkg.isNotBlank() && PhoneScope.blocked(ctx, fgPkg)) {
            val msg = "当前前台应用「$fgLabel ($fgPkg)」在禁止操控黑名单内，已停止操作"
            PhoneTaskController.stop(msg)
            PhoneObservationService.active?.showOverlayBadge("命中黑名单：$fgLabel", isError = true)
            return fail(msg)
        }

        PhoneTaskController.beginAction(toolName, summary, fgLabel.ifBlank { fgPkg })

        var artifactPath = ""
        val result: Result<JSONObject> = runCatching {
            when (toolName) {
                "screen_observe" -> executeScreenObserve(ctx, args)
                "screen_wait_change" -> executeScreenWaitChange(ctx, args)
                "ui_click" -> executeUiClick(ctx, cfg, args)
                "ui_gesture" -> executeUiGesture(ctx, args)
                "ui_input" -> executeUiInput(ctx, cfg, args)
                "ui_batch" -> executeUiBatch(ctx, cfg, args)
                "ui_global_action" -> executeGlobalAction(args)
                "app_manage" -> executeAppManage(ctx, cfg, args)
                "system_setting" -> executeSystemSetting(ctx, cfg, args)
                "screenshot" -> executeScreenshot(ctx, args)
                "screen_analyze" -> executeScreenAnalyze(ctx, args)
                "screen_record" -> executeScreenRecord(ctx, args)
                "audio_record" -> executeAudioRecord(ctx, args)
                "notifications" -> executeNotifications(ctx, args)
                "file_media" -> executeFileMedia(ctx, cfg, args)
                "calendar_reminder" -> executeCalendarReminder(ctx, args)
                "communication" -> executeCommunication(ctx, cfg, args)
                "device_status" -> Result.success(PhoneSystemCapabilities.deviceStatus(ctx))
                "app_skill" -> executeAppSkill(args)
                else -> Result.failure(IllegalArgumentException("未实现工具：$toolName"))
            }
        }.getOrElse { Result.failure(it) }

        val duration = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        return result.fold(
            onSuccess = { payload ->
                artifactPath = payload.optString("workspace_path")
                val detail = payload.optString("summary")
                    .ifBlank { payload.optString("message") }
                    .ifBlank { "执行成功" }
                if (toolName in TRACEABLE_TOOLS) {
                    recordActionTrace(ctx, toolName, args, payload, fgPkg)
                    recordRoutineStep(ctx, toolName, args, payload, fgPkg)
                }
                PhoneTaskController.finishAction(
                    tool = toolName,
                    summary = summary,
                    targetApp = fgLabel.ifBlank { fgPkg },
                    success = true,
                    detail = detail,
                    durationMs = duration,
                    artifactPath = artifactPath,
                )
                ok(payload)
            },
            onFailure = { err ->
                val msg = err.message ?: err.javaClass.simpleName
                if (fgPkg.isNotBlank()) {
                    synchronized(traceLock) {
                        if (fgPkg in skillReadPackages) hadFailurePackages.add(fgPkg)
                    }
                }
                if (toolName in TRACEABLE_TOOLS) {
                    synchronized(traceLock) { turnHadFailure = true }
                }
                PhoneTaskController.finishAction(
                    tool = toolName,
                    summary = summary,
                    targetApp = fgLabel.ifBlank { fgPkg },
                    success = false,
                    detail = msg,
                    durationMs = duration,
                    artifactPath = "",
                )
                fail(msg)
            },
        )
    }

    private val SCREEN_FRONT_TOOLS = setOf(
        "screen_observe",
        "screen_wait_change",
        "ui_click",
        "ui_gesture",
        "ui_input",
        "ui_batch",
        "screenshot",
        "screen_analyze",
    )

    // 具体工具实现

    private fun executeTaskControl(args: JSONObject): PhoneMcpServer.ToolCallOutcome {
        val action = args.optString("action").lowercase().trim()
        val returnOverride = if (args.has("return_to_app") && !args.isNull("return_to_app")) {
            args.optBoolean("return_to_app")
        } else {
            null
        }
        when (action) {
            "report_step" -> {
                PhoneTaskController.reportStep(
                    args.optString("task_title").takeIf { it.isNotBlank() },
                    args.optString("step_summary"),
                )
            }
            "pause" -> PhoneTaskController.pause("由 Agent 请求暂停")
            "resume" -> PhoneTaskController.resume()
            "stop" -> {
                val summary = args.optString("step_summary").ifBlank { "由 Agent 停止手机操控任务" }
                PhoneTaskController.stop(summary, stopAgentTurn = false)
                if (returnOverride ?: PhoneControlPrefs.config.value.autoReturnToAppOnFinish) {
                    PhoneTaskController.bringCodeForgeToFront()
                }
            }
            "complete" -> {
                val summary = args.optString("step_summary").ifBlank { "手机操控任务已完成" }
                PhoneTaskController.completeByAgent(summary, returnOverride)
            }
            "status" -> Unit
            else -> return fail("不支持的 task_control 动作：$action")
        }
        val st = PhoneTaskController.state.value
        val out = JSONObject().apply {
            put("status", st.status.name.lowercase())
            put("status_label", st.status.label)
            put("current_task", st.currentTask)
            put("current_action", st.currentAction)
            put("step_count", st.stepCount)
            put("last_result", st.lastResult)
            // 收尾反思提示：写在工具结果里比放在长提示词里更容易被模型看到。
            // app_skill 不依赖手机操控状态，complete/stop 之后仍可调用。
            if ((action == "complete" || action == "stop") &&
                PhoneControlPrefs.config.value.allowSkillSelfLearning
            ) {
                val fallbackPkgs = synchronized(traceLock) { hadFailurePackages.toList() }
                val replaceTip = if (fallbackPkgs.isNotEmpty()) {
                    "本轮曾在 ${fallbackPkgs.joinToString()} 上调过旧技能后重探成功，请先调 app_skill(action=\"index\", package_name=...) 查行号，再用 append(target_line=...) 或 prune 原地替换过时条目；"
                } else {
                    ""
                }
                put(
                    "reflect_hint",
                    replaceTip + "如本次出现新发现（坐标比例/避坑/无布局页面），请用 phone.app_skill(action=\"append\", ...) 追加 1~3 条；最近成功路径已由系统按包自动记录，无新经验可不写。",
                )
            }
        }
        return ok(out)
    }

    private suspend fun executeScreenObserve(ctx: Context, args: JSONObject): Result<JSONObject> {
        val service = PhoneObservationService.active
            ?: return Result.failure(IllegalStateException("无障碍服务未开启，请先在「设置 → 手机操控」中授权并启用「CodeForge 手机操控」无障碍服务"))
        val maxNodes = args.optInt("max_nodes", 120)
        val compact = !args.optString("format", "compact").equals("json", ignoreCase = true)
        val onlyInteractive = args.optBoolean("only_interactive", false)
        val keyword = args.optString("keyword").trim()

        var snap = service.captureScreenSnapshot(maxNodes).getOrElse { return Result.failure(it) }
        var autoSkippedLabel = ""
        if (PhoneControlPrefs.config.value.autoSkipPopups) {
            val hint = detectOverlayPopupHint(snap)
            if (hint != null && hint.autoSkippable) {
                val target = service.resolveTarget(ref = hint.ref)
                val skipped = if (target?.node != null) {
                    service.performNodeClick(target.node, longPress = false, preferGesture = true)
                } else if (target?.bounds != null) {
                    service.performClickAt(target.bounds.exactCenterX(), target.bounds.exactCenterY(), label = "跳过弹窗")
                } else {
                    false
                }
                if (skipped) {
                    autoSkippedLabel = hint.label
                    delay(450L)
                    snap = service.captureScreenSnapshot(maxNodes).getOrDefault(snap)
                }
            }
        }

        val json = snapshotToJson(
            snap = snap,
            compact = compact,
            onlyInteractive = onlyInteractive,
            keyword = keyword,
        )
        if (autoSkippedLabel.isNotEmpty()) {
            json.put("auto_skipped_popup", autoSkippedLabel)
        }

        if (args.optBoolean("include_screenshot", false)) {
            if (!PhoneControlPrefs.config.value.isCapabilityEnabled(PhoneCapability.SCREENSHOT)) {
                json.put("screenshot_error", "截图能力开关已关闭")
            } else {
                val shot = captureAndSaveScreenshot(
                    ctx = ctx,
                    service = service,
                    scope = "screen",
                    analyze = args.optBoolean("analyze", false),
                    question = args.optString("question"),
                    drawGrid = true,
                    snap = snap,
                )
                shot.onSuccess { json.put("screenshot", it) }
                    .onFailure { json.put("screenshot_error", it.message) }
            }
        }
        // 控件树不可读（WebView / 自绘 / 游戏画面）：可交互节点少于 5 个时自动附带截图，
        // 避免模型在空树上盲猜坐标再失败一轮；视觉兜底只在必要时触发，平时不传图。
        val interactiveCount = snap.nodes.count {
            it.clickable || it.longClickable || it.editable || it.checkable || it.scrollable
        }
        if (interactiveCount < 5 && !args.optBoolean("include_screenshot", false)) {
            json.put("tree_unreliable", true)
            json.put(
                "suggestion",
                "当前界面可交互控件仅 $interactiveCount 个（可能是 WebView/自绘/游戏画面），控件树不可靠；" +
                    "已自动附带截图，请结合截图定位目标，必要时调用 screen_analyze。",
            )
            if (PhoneControlPrefs.config.value.isCapabilityEnabled(PhoneCapability.SCREENSHOT)) {
                val shot = captureAndSaveScreenshot(
                    ctx = ctx,
                    service = service,
                    scope = "screen",
                    analyze = PhoneRuntime.visionModelConfig.value != null,
                    question = "识别当前界面的主要可交互元素及其位置",
                    drawGrid = true,
                    snap = snap,
                )
                shot.onSuccess { json.put("screenshot", it) }
                    .onFailure { json.put("screenshot_error", it.message) }
            }
        }
        attachMatchedSkills(json, snap.packageName, snap.appLabel)
        json.put("summary", "已读取「${snap.appLabel}」控件树（${snap.nodes.size} 个节点，${snap.windowCount} 个窗口）")
        return Result.success(json)
    }

    private suspend fun executeScreenWaitChange(ctx: Context, args: JSONObject): Result<JSONObject> {
        val service = PhoneObservationService.active
            ?: return Result.failure(IllegalStateException("无障碍服务未开启"))
        val timeoutMs = args.optLong("timeout_ms", 5_000L).coerceIn(400L, 25_000L)
        val intervalMs = args.optLong("interval_ms", 350L).coerceIn(150L, 2_000L)
        val expectText = args.optString("expect_text").trim()
        val expectPkg = args.optString("expect_package").trim()

        val initial = service.captureScreenSnapshot(100, allowCache = false).getOrNull()
        val baselineSig = initial?.signature.orEmpty()
        val deadline = System.currentTimeMillis() + timeoutMs

        while (System.currentTimeMillis() < deadline) {
            delay(intervalMs)
            if (PhoneTaskController.state.value.status == PhoneTaskStatus.STOPPED) {
                return Result.failure(IllegalStateException("任务已被停止"))
            }
            val fg = service.foregroundPackage()
            if (PhoneScope.blocked(ctx, fg)) {
                val label = PhoneScope.appLabel(ctx, fg)
                PhoneTaskController.stop("等待期间进入黑名单应用「$label」")
                return Result.failure(IllegalStateException("等待期间进入黑名单应用「$label」"))
            }
            val current = service.captureScreenSnapshot(100, allowCache = false).getOrNull() ?: continue
            val matchedPkg = expectPkg.isNotEmpty() && current.packageName.contains(expectPkg, ignoreCase = true)
            val matchedText = expectText.isNotEmpty() && current.nodes.any {
                it.text.contains(expectText, ignoreCase = true) ||
                    it.contentDesc.contains(expectText, ignoreCase = true)
            }
            val changed = expectPkg.isEmpty() && expectText.isEmpty() && current.signature != baselineSig

            if (matchedPkg || matchedText || changed) {
                val res = snapshotToJson(current)
                res.put("changed", true)
                attachMatchedSkills(res, current.packageName, current.appLabel)
                res.put("summary", "屏幕已变化至「${current.appLabel}」(${current.nodes.size} 个控件)")
                return Result.success(res)
            }
        }
        val finalSnap = service.captureScreenSnapshot(100, allowCache = false).getOrNull()
        val out = if (finalSnap != null) snapshotToJson(finalSnap) else JSONObject()
        out.put("changed", false)
        out.put("timeout", true)
        out.put("summary", "在 ${timeoutMs}ms 内未检测到预期页面变化")
        return Result.success(out)
    }

    private suspend fun executeUiClick(
        ctx: Context,
        cfg: PhoneControlConfig,
        args: JSONObject,
    ): Result<JSONObject> {
        val service = PhoneObservationService.active
            ?: return Result.failure(IllegalStateException("无障碍服务未开启"))
        val action = args.optString("action", "click").lowercase().trim()
        val ref = args.optString("ref").takeIf { it.isNotBlank() }
        val text = args.optString("text").takeIf { it.isNotBlank() }
        val desc = args.optString("content_desc").takeIf { it.isNotBlank() }
        val resId = args.optString("resource_id").takeIf { it.isNotBlank() }
        val index = args.optInt("index", 0)
        val hasCoords = args.has("x") && args.has("y") && !args.isNull("x") && !args.isNull("y")

        val lookup = if (ref != null || text != null || desc != null || resId != null) {
            service.resolveTarget(ref, text, desc, resId, index)
                ?: if (!hasCoords) {
                    return Result.failure(IllegalStateException("未在当前屏幕找到匹配的控件，请重新调用 screen_observe 或改用像素坐标 x/y"))
                } else {
                    null
                }
        } else {
            null
        }
        if (lookup?.drifted == true) {
            return Result.failure(
                IllegalStateException("控件引用 $ref（原为「${lookup.label}」）已随页面刷新或滚动发生位置漂移，已取消盲点；请先重新调用 screen_observe"),
            )
        }

        val targetPkg = lookup?.packageName?.takeIf { it.isNotBlank() } ?: service.foregroundPackage()
        if (PhoneScope.blocked(ctx, targetPkg)) {
            return Result.failure(IllegalStateException("目标控件属于黑名单应用「$targetPkg」"))
        }

        val targetLabel = listOfNotNull(lookup?.label, text, desc, ref).firstOrNull { it.isNotBlank() }
            ?: if (hasCoords) "(${args.optDouble("x").toInt()}, ${args.optDouble("y").toInt()})" else "目标控件"

        // 支付与高风险确认门禁
        if (cfg.isConfirmationRequired(PhoneConfirmRule.PAYMENT) &&
            PhoneControlPrefs.isLikelyPaymentAction(targetLabel, targetPkg)
        ) {
            val outcome = PhoneConfirmationGate.request(
                context = ctx,
                rule = PhoneConfirmRule.PAYMENT,
                title = "即将点击疑似支付/转账控件「$targetLabel」",
                detail = "请确认是否允许继续执行此点击动作",
                targetApp = PhoneScope.appLabel(ctx, targetPkg),
            )
            if (outcome != PhoneConfirmationGate.Outcome.APPROVED) {
                return Result.failure(IllegalStateException("支付/转账确认未通过（$outcome）"))
            }
        }

        val success = when {
            hasCoords && lookup == null -> {
                val x = args.optDouble("x").toFloat()
                val y = args.optDouble("y").toFloat()
                service.performClickAt(
                    x = x,
                    y = y,
                    doubleClick = action == "double_click",
                    longPress = action == "long_press",
                    label = targetLabel,
                )
            }
            action == "double_click" -> {
                val rect = lookup?.bounds
                    ?: return Result.failure(IllegalStateException("无法解析目标控件坐标"))
                service.performClickAt(
                    x = rect.exactCenterX(),
                    y = rect.exactCenterY(),
                    doubleClick = true,
                    label = targetLabel,
                    targetBounds = rect,
                )
            }
            lookup?.node != null -> {
                service.performNodeClick(
                    node = lookup.node,
                    longPress = action == "long_press",
                    preferGesture = args.optBoolean("prefer_gesture", false),
                )
            }
            lookup?.bounds != null -> {
                val r = lookup.bounds
                service.performClickAt(
                    x = r.exactCenterX(),
                    y = r.exactCenterY(),
                    longPress = action == "long_press",
                    label = targetLabel,
                    targetBounds = r,
                )
            }
            else -> return Result.failure(IllegalArgumentException("请提供控件选择器（ref/text/content_desc/resource_id）或坐标 x, y"))
        }

        return if (success) {
            val out = JSONObject().apply {
                put("action", action)
                put("target", targetLabel)
                put("package", targetPkg)
                put("summary", "已$action：$targetLabel")
            }
            if (args.optBoolean("observe_after", false)) {
                attachPostActionObservation(service, out)
                val sig = out.optJSONObject("screen")?.optString("signature").orEmpty()
                recordAndCheckStagnation("ui_click", targetLabel, sig)?.let { warn ->
                    out.put("stagnant_warning", warn)
                }
            } else {
                val quickSig = service.captureScreenSnapshot(60).getOrNull()?.signature.orEmpty()
                recordAndCheckStagnation("ui_click", targetLabel, quickSig)?.let { warn ->
                    out.put("stagnant_warning", warn)
                }
            }
            Result.success(out)
        } else {
            Result.failure(IllegalStateException("手势或点击未生效（$targetLabel）"))
        }
    }

    private suspend fun executeUiGesture(ctx: Context, args: JSONObject): Result<JSONObject> {
        val service = PhoneObservationService.active
            ?: return Result.failure(IllegalStateException("无障碍服务未开启"))
        val action = args.optString("action", "swipe").lowercase().trim()
        val direction = args.optString("direction").lowercase().trim()
        val ref = args.optString("ref").takeIf { it.isNotBlank() }

        if (action == "scroll_to") {
            return executeScrollTo(ctx, service, args)
        }
        if (action == "pinch") {
            val dm = ctx.resources.displayMetrics
            val cx = if (args.has("x") && !args.isNull("x")) args.optDouble("x").toFloat() else dm.widthPixels * 0.5f
            val cy = if (args.has("y") && !args.isNull("y")) args.optDouble("y").toFloat() else dm.heightPixels * 0.5f
            val scale = args.optDouble("scale", 1.5)
            val zoomIn = scale >= 1.0
            val dist = (minOf(dm.widthPixels, dm.heightPixels) * if (zoomIn) 0.28f else 0.32f)
            val dur = args.optLong("duration_ms", 420L)
            val ok = service.performPinch(cx, cy, zoomIn, dist, dur)
            return if (ok) {
                val out = JSONObject()
                    .put("action", "pinch")
                    .put("zoom_in", zoomIn)
                    .put("scale", scale)
                    .put("center", JSONArray(listOf(cx.toInt(), cy.toInt())))
                    .put("summary", if (zoomIn) "已执行双指放大" else "已执行双指缩小")
                if (args.optBoolean("observe_after", false)) {
                    attachPostActionObservation(service, out)
                }
                Result.success(out)
            } else {
                Result.failure(IllegalStateException("双指缩放手势未生效"))
            }
        }
        if (action == "seek") {
            if (!args.has("percent") || args.isNull("percent")) {
                return Result.failure(IllegalArgumentException("seek 必须提供目标百分比 percent（0~100）"))
            }
            val pct = args.optDouble("percent").toFloat().coerceIn(0f, 100f)
            val tText = args.optString("target_text").takeIf { it.isNotBlank() }
            val tDesc = args.optString("content_desc").takeIf { it.isNotBlank() }
            val tId = args.optString("resource_id").takeIf { it.isNotBlank() }
            val lookup = service.resolveTarget(ref = ref, text = tText, contentDesc = tDesc, resourceId = tId)
                ?: return Result.failure(IllegalStateException("未找到目标滑块控件，请提供 ref 或 resource_id"))
            val bounds = lookup.bounds
                ?: return Result.failure(IllegalStateException("无法获取滑块控件边界"))
            val ok = service.performSeek(bounds, pct, args.optLong("duration_ms", 320L))
            return if (ok) {
                val out = JSONObject()
                    .put("action", "seek")
                    .put("percent", pct.toDouble())
                    .put("target", lookup.label.ifBlank { ref.orEmpty() })
                    .put("summary", "已拖动滑块至 ${pct.toInt()}%")
                if (args.optBoolean("observe_after", false)) {
                    attachPostActionObservation(service, out)
                }
                Result.success(out)
            } else {
                Result.failure(IllegalStateException("滑块拖动未生效"))
            }
        }

        if (action == "scroll") {
            val lookup = if (ref != null) service.resolveTarget(ref = ref) else null
            val ok = service.performScroll(direction.ifBlank { "down" }, lookup?.node)
            return if (ok) {
                val out = JSONObject()
                    .put("action", "scroll")
                    .put("direction", direction.ifBlank { "down" })
                    .put("summary", "已执行滚动")
                if (args.optBoolean("observe_after", false)) {
                    attachPostActionObservation(service, out)
                }
                Result.success(out)
            } else {
                Result.failure(IllegalStateException("滚动未生效"))
            }
        }

        val dm = ctx.resources.displayMetrics
        val defaultDur = if (action == "drag") 850L else 350L
        val dur = args.optLong("duration_ms", defaultDur).coerceIn(80L, 2500L)

        val (x1, y1, x2, y2) = if (args.has("start_x") && args.has("start_y") && args.has("end_x") && args.has("end_y")) {
            listOf(
                args.optDouble("start_x").toFloat(),
                args.optDouble("start_y").toFloat(),
                args.optDouble("end_x").toFloat(),
                args.optDouble("end_y").toFloat(),
            )
        } else {
            val lookup = if (ref != null) service.resolveTarget(ref = ref) else null
            val cx = lookup?.bounds?.exactCenterX() ?: (dm.widthPixels * 0.5f)
            val cy = lookup?.bounds?.exactCenterY() ?: (dm.heightPixels * 0.5f)
            val dy = dm.heightPixels * 0.28f
            val dx = dm.widthPixels * 0.34f
            when (direction) {
                "up" -> listOf(cx, cy + dy, cx, cy - dy)
                "down" -> listOf(cx, cy - dy, cx, cy + dy)
                "left" -> listOf(cx + dx, cy, cx - dx, cy)
                "right" -> listOf(cx - dx, cy, cx + dx, cy)
                else -> return Result.failure(IllegalArgumentException("请提供 direction 或 start_x/start_y/end_x/end_y"))
            }
        }

        val ok = service.performSwipe(x1, y1, x2, y2, dur, if (action == "drag") "拖拽" else "滑动")
        return if (ok) {
            val out = JSONObject()
                .put("action", action)
                .put("from", JSONArray(listOf(x1.toInt(), y1.toInt())))
                .put("to", JSONArray(listOf(x2.toInt(), y2.toInt())))
                .put("summary", "已执行$action")
            if (args.optBoolean("observe_after", false)) {
                attachPostActionObservation(service, out)
            }
            Result.success(out)
        } else {
            Result.failure(IllegalStateException("$action 手势未执行"))
        }
    }

    private suspend fun executeUiInput(
        ctx: Context,
        cfg: PhoneControlConfig,
        args: JSONObject,
    ): Result<JSONObject> {
        val service = PhoneObservationService.active
            ?: return Result.failure(IllegalStateException("无障碍服务未开启"))
        val action = args.optString("action").lowercase().trim()
        val text = if (args.has("text") && !args.isNull("text")) args.optString("text") else null
        val ref = args.optString("ref").takeIf { it.isNotBlank() }
        val resId = args.optString("resource_id").takeIf { it.isNotBlank() }
        val hint = args.optString("hint").takeIf { it.isNotBlank() }

        val lookup = if (ref != null || resId != null || hint != null) {
            service.resolveTarget(ref = ref, text = hint, contentDesc = hint, resourceId = resId)
        } else {
            null
        }
        val fg = lookup?.packageName?.takeIf { it.isNotBlank() } ?: service.foregroundPackage()
        if (PhoneScope.blocked(ctx, fg)) {
            return Result.failure(IllegalStateException("目标窗口在黑名单内"))
        }

        if (action == "submit" &&
            cfg.isConfirmationRequired(PhoneConfirmRule.PAYMENT) &&
            PhoneControlPrefs.isLikelyPaymentAction(lookup?.label.orEmpty() + " " + text.orEmpty(), fg)
        ) {
            val outcome = PhoneConfirmationGate.request(
                context = ctx,
                rule = PhoneConfirmRule.PAYMENT,
                title = "即将提交疑似支付/敏感表单",
                detail = "是否允许执行 submit？",
                targetApp = PhoneScope.appLabel(ctx, fg),
            )
            if (outcome != PhoneConfirmationGate.Outcome.APPROVED) {
                return Result.failure(IllegalStateException("支付提交确认未通过（$outcome）"))
            }
        }

        return service.performInputAction(
            action = action,
            targetNode = lookup?.node,
            text = text,
            selectionStart = args.optInt("start", 0),
            selectionEnd = args.optInt("end", 0),
        ).map { msg ->
            val out = JSONObject().put("action", action).put("summary", msg)
            if (args.optBoolean("observe_after", false)) {
                attachPostActionObservation(service, out)
            }
            out
        }
    }

    /**
     * 执行同一页面内的连续确定性动作链（`ui_batch`）。
     *
     * 核心防误触保证：
     * 1. 每步前检查任务停止态、黑名单与 `stay_in_package`（若上一步已导致跨应用跳转则立即截断）；
     * 2. 支持 `wait_for_text` 等待目标控件出现且可用；
     * 3. 每步后执行动态 UI 稳定轮询（`awaitUiSettledAndObserve`），避免动画未结束就点下一步；
     * 4. 支持 `expect_text` 与 `expect_selected` 断言（筛选标签未选中时自动用真实触摸手势补按一次，仍未选中则立即熔断，绝不盲点「确定」）。
     */
    private suspend fun executeUiBatch(
        ctx: Context,
        cfg: PhoneControlConfig,
        args: JSONObject,
    ): Result<JSONObject> {
        val service = PhoneObservationService.active
            ?: return Result.failure(IllegalStateException("无障碍服务未开启"))
        val stepsArr = args.optJSONArray("steps")
            ?: return Result.failure(IllegalArgumentException("ui_batch 需要提供 steps 数组"))
        if (stepsArr.length() == 0) {
            return Result.failure(IllegalArgumentException("steps 数组不能为空"))
        }
        val total = stepsArr.length().coerceAtMost(10)
        val stayInPackage = args.optBoolean("stay_in_package", true)
        val settleTimeoutMs = args.optLong("settle_timeout_ms", 850L).coerceIn(200L, 4_000L)
        val observeAfter = args.optBoolean("observe_after", true)

        val startPkg = service.foregroundPackage()
        val executedLogs = JSONArray()
        var abortedStepIndex = -1
        var abortReason = ""
        var latestSnap: ScreenSnapshot? = null

        for (i in 0 until total) {
            if (PhoneTaskController.state.value.status == PhoneTaskStatus.STOPPED) {
                abortedStepIndex = i
                abortReason = "任务已被停止"
                break
            }
            val step = stepsArr.optJSONObject(i) ?: continue
            val type = step.optString("type", "click").lowercase().trim()

            val curPkg = service.foregroundPackage()
            if (curPkg.isNotBlank() && PhoneScope.blocked(ctx, curPkg)) {
                val label = PhoneScope.appLabel(ctx, curPkg)
                PhoneTaskController.stop("批量操作期间进入黑名单应用「$label」")
                return Result.failure(IllegalStateException("进入黑名单应用「$label」，已停止"))
            }
            if (stayInPackage && i > 0 && startPkg.isNotBlank() && curPkg.isNotBlank() && curPkg != startPkg) {
                abortedStepIndex = i
                abortReason = "第 $i 步后前台已切换至「${PhoneScope.appLabel(ctx, curPkg)} ($curPkg)」，为防跨页误触已中止后续同页步骤"
                break
            }

            // 步前等待特定文本控件就绪
            val waitForText = step.optString("wait_for_text").trim()
            if (waitForText.isNotEmpty()) {
                val waitTimeout = step.optLong("wait_timeout_ms", 2_500L).coerceIn(300L, 10_000L)
                val ready = awaitTargetTextReady(service, waitForText, waitTimeout)
                if (!ready) {
                    abortedStepIndex = i
                    abortReason = "第 ${i + 1} 步前置等待超时：屏幕未出现可用控件「$waitForText」，已熔断中止后续步骤"
                    break
                }
            }

            val stepOutcome: Result<JSONObject> = when (type) {
                "click" -> executeUiClick(ctx, cfg, JSONObject(step.toString()).put("observe_after", false))
                "input" -> executeUiInput(ctx, cfg, JSONObject(step.toString()).put("observe_after", false))
                "gesture" -> executeUiGesture(ctx, JSONObject(step.toString()).put("observe_after", false))
                "global_action" -> executeGlobalAction(step)
                "wait" -> {
                    val waitMs = step.optLong("duration_ms", 400L).coerceIn(60L, 5_000L)
                    delay(waitMs)
                    Result.success(JSONObject().put("action", "wait").put("summary", "已等待 ${waitMs}ms"))
                }
                else -> Result.failure(IllegalArgumentException("不支持的批量步骤类型：$type"))
            }

            if (stepOutcome.isFailure) {
                abortedStepIndex = i
                abortReason = "第 ${i + 1} 步 ($type) 执行失败：${stepOutcome.exceptionOrNull()?.message}"
                break
            }

            val stepSummary = stepOutcome.getOrNull()?.optString("summary").orEmpty()
            latestSnap = awaitUiSettledAndObserve(service, settleTimeoutMs)

            // 步后选中态断言（专门针对购物软件筛选条件未点上就点「确定」的场景）
            if (type == "click" && step.optBoolean("expect_selected", false)) {
                val targetText = step.optString("text").trim()
                    .ifBlank { step.optString("content_desc").trim() }
                val targetRef = step.optString("ref").trim()
                var isSelectedNow = isTargetSelectedInSnapshot(latestSnap, targetRef, targetText)
                if (!isSelectedNow) {
                    // 自动用真实坐标触摸手势补按一次并再次等稳
                    val retryArgs = JSONObject(step.toString())
                        .put("prefer_gesture", true)
                        .put("observe_after", false)
                    executeUiClick(ctx, cfg, retryArgs)
                    latestSnap = awaitUiSettledAndObserve(service, settleTimeoutMs)
                    isSelectedNow = isTargetSelectedInSnapshot(latestSnap, targetRef, targetText)
                }
                if (!isSelectedNow && latestSnap != null) {
                    // 仅当该节点在树上显式报告了 selected=false && checked=false 且无高亮变化时熔断
                    val nodeStillUnselected = findMatchingSnapshotNode(latestSnap, targetRef, targetText)
                        ?.let { !it.selected && !it.checked } == true
                    if (nodeStillUnselected) {
                        abortedStepIndex = i
                        abortReason = "第 ${i + 1} 步点击「${targetText.ifBlank { targetRef }}」后控件仍未处于选中状态，已熔断中止后续步骤（防止未选中就误点确定）"
                        break
                    }
                }
            }

            // 步后期望文本断言
            val expectText = step.optString("expect_text").trim()
            if (expectText.isNotEmpty()) {
                var hit = snapshotContainsText(latestSnap, expectText)
                if (!hit) {
                    delay(320L)
                    latestSnap = service.captureScreenSnapshot(110).getOrNull() ?: latestSnap
                    hit = snapshotContainsText(latestSnap, expectText)
                }
                if (!hit) {
                    abortedStepIndex = i
                    abortReason = "第 ${i + 1} 步后未检测到预期文本「$expectText」，已熔断中止后续步骤"
                    break
                }
            }

            executedLogs.put(
                JSONObject()
                    .put("step", i + 1)
                    .put("type", type)
                    .put("summary", stepSummary),
            )
        }

        val completedCount = executedLogs.length()
        val out = JSONObject().apply {
            put("total_steps", total)
            put("completed_steps", completedCount)
            put("aborted", abortedStepIndex >= 0)
            if (abortedStepIndex >= 0) {
                put("aborted_at_step", abortedStepIndex + 1)
                put("abort_reason", abortReason)
            }
            put("steps_executed", executedLogs)
            put(
                "summary",
                if (abortedStepIndex < 0) {
                    "已连贯完成全部 $completedCount/$total 步操作"
                } else {
                    "已完成 $completedCount/$total 步，在第 ${abortedStepIndex + 1} 步熔断：$abortReason"
                },
            )
        }

        if (observeAfter) {
            val snap = latestSnap ?: service.captureScreenSnapshot(110).getOrNull()
            if (snap != null) {
                out.put("screen", snapshotToJson(snap))
                attachMatchedSkills(out, snap.packageName, snap.appLabel)
            }
        }
        return Result.success(out)
    }

    private suspend fun awaitTargetTextReady(
        service: PhoneObservationService,
        needle: String,
        timeoutMs: Long,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val snap = service.captureScreenSnapshot(110, allowCache = false).getOrNull()
            if (snap != null && snap.nodes.any {
                    it.enabled && (it.text.contains(needle, ignoreCase = true) ||
                        it.contentDesc.contains(needle, ignoreCase = true))
                }
            ) {
                return true
            }
            delay(100L)
        }
        return false
    }

    private fun snapshotContainsText(snap: ScreenSnapshot?, needle: String): Boolean {
        if (snap == null || needle.isEmpty()) return false
        return snap.nodes.any {
            it.text.contains(needle, ignoreCase = true) ||
                it.contentDesc.contains(needle, ignoreCase = true)
        }
    }

    private fun findMatchingSnapshotNode(
        snap: ScreenSnapshot?,
        ref: String,
        text: String,
    ): UiNodeSnapshot? {
        if (snap == null) return null
        if (text.isNotEmpty()) {
            snap.nodes.firstOrNull {
                it.text.contains(text, ignoreCase = true) ||
                    it.contentDesc.contains(text, ignoreCase = true)
            }?.let { return it }
        }
        if (ref.isNotEmpty()) {
            snap.nodes.firstOrNull { it.ref.equals(ref, ignoreCase = true) }?.let { return it }
        }
        return null
    }

    private fun isTargetSelectedInSnapshot(
        snap: ScreenSnapshot?,
        ref: String,
        text: String,
    ): Boolean {
        val node = findMatchingSnapshotNode(snap, ref, text) ?: return false
        return node.selected || node.checked
    }

    private suspend fun awaitUiSettledAndObserve(
        service: PhoneObservationService,
        settleTimeoutMs: Long = 750L,
        maxNodes: Int = 110,
    ): ScreenSnapshot? {
        val deadline = System.currentTimeMillis() + settleTimeoutMs
        delay(110L)
        var prev = service.captureScreenSnapshot(maxNodes, allowCache = false).getOrNull()
        while (System.currentTimeMillis() < deadline) {
            delay(95L)
            val cur = service.captureScreenSnapshot(maxNodes, allowCache = false).getOrNull() ?: continue
            if (prev != null && cur.signature == prev.signature) {
                return cur
            }
            prev = cur
        }
        return prev
    }

    private suspend fun attachPostActionObservation(
        service: PhoneObservationService,
        targetJson: JSONObject,
    ) {
        val snap = awaitUiSettledAndObserve(service) ?: return
        targetJson.put("screen", snapshotToJson(snap))
        attachMatchedSkills(targetJson, snap.packageName, snap.appLabel)
    }

    private suspend fun executeGlobalAction(args: JSONObject): Result<JSONObject> {
        val service = PhoneObservationService.active
            ?: return Result.failure(IllegalStateException("无障碍服务未开启"))
        val action = args.optString("action")
        return service.performGlobal(action).map { msg ->
            JSONObject().put("action", action).put("summary", msg)
        }
    }

    private suspend fun executeAppManage(
        ctx: Context,
        cfg: PhoneControlConfig,
        args: JSONObject,
    ): Result<JSONObject> {
        val action = args.optString("action").lowercase().trim()
        val appName = args.optString("app_name")
        val pkg = args.optString("package_name")
        return when (action) {
            "list", "find" -> Result.success(
                PhoneSystemCapabilities.listInstalledApps(
                    context = ctx,
                    query = appName.ifBlank { pkg },
                    includeSystem = args.optBoolean("include_system", false),
                    limit = args.optInt("limit", 60),
                ).also { out ->
                    if (appName.isNotBlank() || pkg.isNotBlank()) {
                        attachMatchedSkills(out, pkg.ifBlank { null }, appName.ifBlank { null })
                    }
                },
            )
            "launch", "switch" -> PhoneSystemCapabilities.launchOrSwitchApp(ctx, appName, pkg).map { out ->
                val resolvedPkg = out.optString("target_package").ifBlank { pkg }
                val resolvedName = out.optString("target_name").ifBlank { appName }
                attachMatchedSkills(out, resolvedPkg, resolvedName)
                out
            }
            "open_uri" -> {
                val uri = args.optString("uri")
                PhoneSystemCapabilities.openDeepLinkUri(ctx, uri).map { out ->
                    val resolvedPkg = out.optString("target_package")
                    val resolvedName = out.optString("target_name")
                    if (resolvedPkg.isNotBlank() || resolvedName.isNotBlank()) {
                        attachMatchedSkills(out, resolvedPkg.ifBlank { null }, resolvedName.ifBlank { null })
                    }
                    out
                }
            }
            "extract_apk" -> {
                val includeSplits = args.optBoolean("include_splits", false)
                val wsDir = PhoneRuntime.workspaceRoot(ctx)
                PhoneSystemCapabilities.extractInstalledApk(
                    context = ctx,
                    workspaceDir = wsDir,
                    appName = appName,
                    packageName = pkg,
                    includeSplits = includeSplits,
                )
            }
            "close" -> {
                if (cfg.isConfirmationRequired(PhoneConfirmRule.CLOSE_APP)) {
                    val outcome = PhoneConfirmationGate.request(
                        context = ctx,
                        rule = PhoneConfirmRule.CLOSE_APP,
                        title = "关闭应用「${appName.ifBlank { pkg }.ifBlank { "当前应用" }}」",
                        detail = "将打开最近任务并上滑关闭应用卡片",
                        targetApp = appName.ifBlank { pkg },
                    )
                    if (outcome != PhoneConfirmationGate.Outcome.APPROVED) {
                        return Result.failure(IllegalStateException("用户取消了关闭应用操作（$outcome）"))
                    }
                }
                PhoneSystemCapabilities.closeAppViaRecents(ctx, appName, pkg)
            }
            else -> Result.failure(IllegalArgumentException("不支持的 app_manage 动作：$action"))
        }
    }

    private suspend fun executeSystemSetting(
        ctx: Context,
        cfg: PhoneControlConfig,
        args: JSONObject,
    ): Result<JSONObject> {
        val setting = args.optString("setting")
        val action = args.optString("action", "get")
        val value = if (args.has("value") && !args.isNull("value")) args.optString("value") else null
        val stream = if (args.has("stream") && !args.isNull("stream")) args.optString("stream") else null

        if (action.equals("set", ignoreCase = true)) {
            // 系统设置修改强制每次经过用户逐次同意（不因旧配置跳过），弹窗并推送通知供用户批准或拒绝。
            val (title, detail) = PhoneSystemCapabilities.describeSystemSettingRequest(
                context = ctx,
                setting = setting,
                value = value,
                streamName = stream,
            )
            val outcome = PhoneConfirmationGate.request(
                context = ctx,
                rule = PhoneConfirmRule.SYSTEM_SETTINGS,
                title = title,
                detail = detail,
            )
            if (outcome != PhoneConfirmationGate.Outcome.APPROVED) {
                return Result.failure(IllegalStateException("修改系统设置未获用户同意（$outcome）"))
            }
        }
        return PhoneSystemCapabilities.handleSystemSetting(ctx, setting, action, value, stream)
    }

    private suspend fun executeScreenshot(ctx: Context, args: JSONObject): Result<JSONObject> {
        val service = PhoneObservationService.active
            ?: return Result.failure(IllegalStateException("截图需要无障碍服务开启（Android 10 及以下需屏幕捕获授权）"))
        val scope = args.optString("scope", "screen")
        val analyze = args.optBoolean("analyze", false)
        val question = args.optString("question")
        val drawGrid = args.optBoolean("draw_grid", true)
        val scale = args.optDouble("scale", PhoneVisionAnalyzer.DEFAULT_SCREENSHOT_SCALE.toDouble())
            .toFloat()
            .coerceIn(0.4f, 1.0f)
        val quality = args.optInt("quality", PhoneVisionAnalyzer.DEFAULT_SCREENSHOT_JPEG_QUALITY)
            .coerceIn(40, 100)
        val snap = service.captureScreenSnapshot(80).getOrNull()
        return captureAndSaveScreenshot(ctx, service, scope, analyze, question, drawGrid, snap, scale, quality)
    }

    private suspend fun captureAndSaveScreenshot(
        ctx: Context,
        service: PhoneObservationService,
        scope: String,
        analyze: Boolean,
        question: String,
        drawGrid: Boolean,
        snap: ScreenSnapshot?,
        scale: Float = PhoneVisionAnalyzer.DEFAULT_SCREENSHOT_SCALE,
        quality: Int = PhoneVisionAnalyzer.DEFAULT_SCREENSHOT_JPEG_QUALITY,
    ): Result<JSONObject> {
        val bmp = service.captureScreenshotBitmap(scope).getOrElse { return Result.failure(it) }
        val screenW = bmp.width
        val screenH = bmp.height
        val (targetW, targetH) = PhoneVisionAnalyzer.computeScaledDimensions(screenW, screenH, scale)
        val scaledBmp = if (targetW < screenW || targetH < screenH) {
            Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
        } else {
            bmp
        }
        return try {
            val dir = PhoneRuntime.artifactDir(ctx, "screenshots")
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val file = File(dir, "shot_$stamp.jpg")
            file.outputStream().use { out ->
                check(scaledBmp.compress(Bitmap.CompressFormat.JPEG, quality, out)) { "JPEG 编码失败" }
            }
            val dhash = PhoneVisionAnalyzer.computeDHash(scaledBmp)
            val artifact = PhoneArtifactStore.register(
                context = ctx,
                type = PhoneArtifactType.SCREENSHOT,
                file = file,
                width = scaledBmp.width,
                height = scaledBmp.height,
            )
            PhoneObservationService.active?.showOverlayBadge("已截图 ${scaledBmp.width}x${scaledBmp.height} (80% 精度)")

            val out = JSONObject().apply {
                put("artifact_id", artifact.id)
                put("file_name", artifact.fileName)
                put("workspace_path", artifact.workspacePath)
                put("absolute_path", artifact.absolutePath)
                put("width", scaledBmp.width)
                put("height", scaledBmp.height)
                put("screen_width", screenW)
                put("screen_height", screenH)
                put("scale", scale.toDouble())
                put("quality", quality)
                put("format", "jpeg")
                put("dhash", dhash)
                put("size_bytes", artifact.sizeBytes)
                put(
                    "summary",
                    "已保存 ${(scale * 100).toInt()}% 精度截图 ${artifact.workspacePath} (${scaledBmp.width}x${scaledBmp.height} JPEG，原始触控坐标 ${screenW}x${screenH})",
                )
            }
            if (analyze) {
                val uiSummary = snap?.nodes?.take(30)?.joinToString(" | ") { n ->
                    "${n.ref}:${n.text.ifBlank { n.contentDesc }}@[${n.centerX},${n.centerY}]"
                }.orEmpty()
                val vision = PhoneVisionAnalyzer.analyzeBitmap(
                    bitmap = scaledBmp,
                    question = question,
                    drawGrid = drawGrid,
                    uiSummary = uiSummary,
                    config = PhoneRuntime.visionModelConfig.value,
                    screenWidth = screenW,
                    screenHeight = screenH,
                    nodes = snap?.nodes.orEmpty(),
                )
                vision.onSuccess { out.put("analysis", it) }
                    .onFailure { out.put("analysis_fallback", it.message) }
            }
            Result.success(out)
        } finally {
            if (scaledBmp !== bmp) scaledBmp.recycle()
            bmp.recycle()
        }
    }

    private suspend fun executeScreenAnalyze(ctx: Context, args: JSONObject): Result<JSONObject> {
        val question = args.optString("question").ifBlank { "请描述当前屏幕内容与可点击目标坐标" }
        val drawGrid = args.optBoolean("draw_grid", true)
        val imagePath = args.optString("image_path").trim()

        val service = PhoneObservationService.active
        val snap = service?.captureScreenSnapshot(80)?.getOrNull()
        val uiSummary = snap?.nodes?.take(40)?.joinToString(" | ") { n ->
            "${n.ref}:${n.text.ifBlank { n.contentDesc }}@[${n.centerX},${n.centerY}]"
        }.orEmpty()

        if (imagePath.isNotBlank()) {
            val file = File(imagePath).let { f -> if (f.isAbsolute) f else File(PhoneRuntime.workspaceRoot(ctx), imagePath) }
            if (!file.isFile) return Result.failure(IllegalArgumentException("找不到指定图片：$imagePath"))
            val bmp = BitmapFactory.decodeFile(file.absolutePath)
                ?: return Result.failure(IllegalStateException("图片解码失败：${file.name}"))
            val realW = snap?.screenWidth?.takeIf { it > 0 } ?: bmp.width
            val realH = snap?.screenHeight?.takeIf { it > 0 } ?: bmp.height
            return try {
                val vision = PhoneVisionAnalyzer.analyzeBitmap(
                    bitmap = bmp,
                    question = question,
                    drawGrid = drawGrid,
                    uiSummary = uiSummary,
                    config = PhoneRuntime.visionModelConfig.value,
                    screenWidth = realW,
                    screenHeight = realH,
                )
                val out = JSONObject().apply {
                    put("workspace_path", PhoneRuntime.toWorkspaceRelativePath(ctx, file))
                    put("width", bmp.width)
                    put("height", bmp.height)
                }
                vision.onSuccess {
                    out.put("analysis", it)
                    out.put("summary", "已完成视觉分析")
                }.onFailure {
                    out.put("analysis_fallback", it.message)
                    out.put("ui_summary", uiSummary)
                    out.put("summary", "视觉模型暂不可用，已回退控件摘要")
                }
                Result.success(out)
            } finally {
                bmp.recycle()
            }
        }

        val obsService = service
            ?: return Result.failure(IllegalStateException("无障碍服务未开启，无法现场截屏分析"))
        return captureAndSaveScreenshot(
            ctx = ctx,
            service = obsService,
            scope = "screen",
            analyze = true,
            question = question,
            drawGrid = drawGrid,
            snap = snap,
        )
    }

    private suspend fun executeScreenRecord(ctx: Context, args: JSONObject): Result<JSONObject> {
        return when (val act = args.optString("action").lowercase().trim()) {
            "status" -> Result.success(
                JSONObject()
                    .put("recording", PhoneMediaController.isScreenRecording())
                    .put("authorized", PhoneMediaController.hasScreenCaptureConsent()),
            )
            "start" -> {
                val withAudio = args.optBoolean("with_audio", false)
                PhoneMediaController.startScreenRecording(ctx, withAudio).map { wsPath ->
                    PhoneObservationService.active?.showOverlayBadge("开始录屏")
                    JSONObject()
                        .put("recording", true)
                        .put("workspace_path", wsPath)
                        .put("summary", "录屏已开始：$wsPath")
                }
            }
            "stop" -> {
                PhoneMediaController.stopScreenRecording(ctx).map { art ->
                    PhoneObservationService.active?.showOverlayBadge("录屏已保存")
                    JSONObject()
                        .put("recording", false)
                        .put("artifact_id", art.id)
                        .put("file_name", art.fileName)
                        .put("workspace_path", art.workspacePath)
                        .put("absolute_path", art.absolutePath)
                        .put("duration_ms", art.durationMs)
                        .put("size_bytes", art.sizeBytes)
                        .put("summary", "录屏已保存至 ${art.workspacePath}")
                }
            }
            else -> Result.failure(IllegalArgumentException("不支持的 screen_record 动作：$act"))
        }
    }

    private suspend fun executeAudioRecord(ctx: Context, args: JSONObject): Result<JSONObject> {
        return when (val act = args.optString("action").lowercase().trim()) {
            "status" -> Result.success(
                JSONObject()
                    .put("recording", PhoneMediaController.isAudioRecording())
                    .put("paused", PhoneMediaController.isAudioPaused()),
            )
            "start" -> PhoneMediaController.startAudioRecording(ctx).map { wsPath ->
                PhoneObservationService.active?.showOverlayBadge("开始录音")
                JSONObject()
                    .put("recording", true)
                    .put("workspace_path", wsPath)
                    .put("summary", "录音已开始：$wsPath")
            }
            "pause" -> PhoneMediaController.pauseAudioRecording().map { msg ->
                JSONObject().put("paused", true).put("summary", msg)
            }
            "resume" -> PhoneMediaController.resumeAudioRecording().map { msg ->
                JSONObject().put("paused", false).put("summary", msg)
            }
            "stop" -> PhoneMediaController.stopAudioRecording(ctx).map { art ->
                PhoneObservationService.active?.showOverlayBadge("录音已保存")
                JSONObject()
                    .put("recording", false)
                    .put("artifact_id", art.id)
                    .put("file_name", art.fileName)
                    .put("workspace_path", art.workspacePath)
                    .put("absolute_path", art.absolutePath)
                    .put("duration_ms", art.durationMs)
                    .put("size_bytes", art.sizeBytes)
                    .put("summary", "录音已保存至 ${art.workspacePath}")
            }
            else -> Result.failure(IllegalArgumentException("不支持的 audio_record 动作：$act"))
        }
    }

    private suspend fun executeNotifications(ctx: Context, args: JSONObject): Result<JSONObject> {
        val action = args.optString("action").lowercase().trim()
        if (action == "expand_shade") {
            val service = PhoneObservationService.active
                ?: return Result.failure(IllegalStateException("展开通知栏需要开启无障碍服务"))
            return service.performGlobal("notifications").map { msg ->
                JSONObject().put("action", "expand_shade").put("summary", msg)
            }
        }
        val listener = PhoneNotificationService.active
            ?: return Result.failure(IllegalStateException("通知读取服务未授权，请在系统设置「通知使用权」中启用「CodeForge 手机通知读取」"))
        return when (action) {
            "list" -> {
                val filter = args.optString("package_filter")
                val arr = listener.listVisibleNotifications(ctx, filter)
                Result.success(
                    JSONObject()
                        .put("count", arr.length())
                        .put("notifications", arr)
                        .put("summary", "共读取到 ${arr.length()} 条可见通知"),
                )
            }
            "open" -> listener.openNotification(ctx, args.optString("key"))
                .map { JSONObject().put("summary", it) }
            "clear" -> listener.clearNotification(ctx, args.optString("key"))
                .map { JSONObject().put("summary", it) }
            "click_action" -> listener.triggerNotificationAction(
                ctx,
                args.optString("key"),
                args.optInt("action_index", 0),
            ).map { JSONObject().put("summary", it) }
            else -> Result.failure(IllegalArgumentException("不支持的 notifications 动作：$action"))
        }
    }

    private suspend fun executeFileMedia(
        ctx: Context,
        cfg: PhoneControlConfig,
        args: JSONObject,
    ): Result<JSONObject> {
        val action = args.optString("action").lowercase().trim()
        val path = args.optString("path")
        if (action == "delete" && cfg.isConfirmationRequired(PhoneConfirmRule.DELETE_FILE)) {
            val outcome = PhoneConfirmationGate.request(
                context = ctx,
                rule = PhoneConfirmRule.DELETE_FILE,
                title = "删除文件「${path.substringAfterLast('/')}」",
                detail = "完整路径：$path",
            )
            if (outcome != PhoneConfirmationGate.Outcome.APPROVED) {
                return Result.failure(IllegalStateException("删除文件未获确认（$outcome）"))
            }
        }
        if (action == "share" && cfg.isConfirmationRequired(PhoneConfirmRule.SEND_MESSAGE)) {
            val outcome = PhoneConfirmationGate.request(
                context = ctx,
                rule = PhoneConfirmRule.SEND_MESSAGE,
                title = "对外分享文件「${path.substringAfterLast('/')}」",
                detail = "将调起系统分享面板发送该文件",
            )
            if (outcome != PhoneConfirmationGate.Outcome.APPROVED) {
                return Result.failure(IllegalStateException("分享文件未获确认（$outcome）"))
            }
        }
        return PhoneSystemCapabilities.handleFileMedia(
            context = ctx,
            action = action,
            path = path,
            destPath = args.optString("dest_path"),
            newName = args.optString("new_name"),
            mimeType = args.optString("mime_type"),
        )
    }

    private suspend fun executeCalendarReminder(ctx: Context, args: JSONObject): Result<JSONObject> =
        PhoneSystemCapabilities.handleCalendarReminder(
            context = ctx,
            action = args.optString("action"),
            title = args.optString("title"),
            description = args.optString("description"),
            startMs = if (args.has("start_ms") && !args.isNull("start_ms")) args.optLong("start_ms") else null,
            endMs = if (args.has("end_ms") && !args.isNull("end_ms")) args.optLong("end_ms") else null,
            hour = if (args.has("hour") && !args.isNull("hour")) args.optInt("hour") else null,
            minute = if (args.has("minute") && !args.isNull("minute")) args.optInt("minute") else null,
            seconds = if (args.has("seconds") && !args.isNull("seconds")) args.optInt("seconds") else null,
        )

    private suspend fun executeCommunication(
        ctx: Context,
        cfg: PhoneControlConfig,
        args: JSONObject,
    ): Result<JSONObject> {
        val action = args.optString("action").lowercase().trim()
        val phone = args.optString("phone")
        val body = args.optString("body")
        val filePath = args.optString("file_path")

        if (action == "open_dialer" && cfg.isConfirmationRequired(PhoneConfirmRule.CALL_DIAL)) {
            val outcome = PhoneConfirmationGate.request(
                context = ctx,
                rule = PhoneConfirmRule.CALL_DIAL,
                title = "准备打开拨号盘：$phone",
                detail = "确认后将跳转到系统拨号界面",
            )
            if (outcome != PhoneConfirmationGate.Outcome.APPROVED) {
                return Result.failure(IllegalStateException("打开拨号未获确认（$outcome）"))
            }
        }
        if ((action == "send_sms" || action == "share_text" || action == "share_file") &&
            cfg.isConfirmationRequired(PhoneConfirmRule.SEND_MESSAGE)
        ) {
            val outcome = PhoneConfirmationGate.request(
                context = ctx,
                rule = PhoneConfirmRule.SEND_MESSAGE,
                title = when (action) {
                    "send_sms" -> "发送短信给 $phone"
                    "share_file" -> "对外分享文件 ${filePath.substringAfterLast('/')}"
                    else -> "对外分享文本消息"
                },
                detail = body.ifBlank { filePath }.take(180),
            )
            if (outcome != PhoneConfirmationGate.Outcome.APPROVED) {
                return Result.failure(IllegalStateException("发送/分享确认未通过（$outcome）"))
            }
        }
        return PhoneSystemCapabilities.handleCommunication(
            context = ctx,
            action = action,
            query = args.optString("query"),
            phone = phone,
            body = body,
            subject = args.optString("subject"),
            filePath = filePath,
        )
    }

    /** 本地高速循环滚动查找：一次调用自动翻页直到目标出现或触底，避免多轮 LLM 往返。 */
    private suspend fun executeScrollTo(
        ctx: Context,
        service: PhoneObservationService,
        args: JSONObject,
    ): Result<JSONObject> {
        val targetText = args.optString("target_text").ifBlank { args.optString("text") }.trim()
        val targetDesc = args.optString("content_desc").trim()
        val targetId = args.optString("resource_id").trim()
        if (targetText.isEmpty() && targetDesc.isEmpty() && targetId.isEmpty()) {
            return Result.failure(IllegalArgumentException("scroll_to 至少需要提供 target_text、content_desc 或 resource_id 之一"))
        }
        val maxSwipes = args.optInt("max_swipes", 8).coerceIn(1, 15)
        val dir = args.optString("direction", "down").lowercase().trim().ifBlank { "down" }
        val ref = args.optString("ref").takeIf { it.isNotBlank() }

        fun findInSnap(snap: ScreenSnapshot): UiNodeSnapshot? = snap.nodes.firstOrNull { n ->
            val okT = targetText.isEmpty() || n.text.contains(targetText, ignoreCase = true) || n.contentDesc.contains(targetText, ignoreCase = true)
            val okD = targetDesc.isEmpty() || n.contentDesc.contains(targetDesc, ignoreCase = true)
            val okI = targetId.isEmpty() || n.resourceId.equals(targetId, ignoreCase = true) || n.resourceId.contains(targetId, ignoreCase = true)
            okT && okD && okI
        }

        var currentSnap = service.captureScreenSnapshot(140, allowCache = false).getOrElse { return Result.failure(it) }
        var matched = findInSnap(currentSnap)
        var swipes = 0
        var reachedEnd = false
        var sameSigStreak = 0

        while (matched == null && swipes < maxSwipes) {
            if (PhoneTaskController.state.value.status == PhoneTaskStatus.STOPPED) {
                return Result.failure(IllegalStateException("任务已停止"))
            }
            val prevSig = currentSnap.signature
            val lookup = if (ref != null) service.resolveTarget(ref = ref) else null
            val scrolled = service.performScroll(dir, lookup?.node)
            if (!scrolled) {
                reachedEnd = true
                break
            }
            swipes++
            delay(380L)
            val nextSnap = service.captureScreenSnapshot(140, allowCache = false).getOrNull() ?: break
            currentSnap = nextSnap
            matched = findInSnap(currentSnap)
            if (matched != null) break
            if (nextSnap.signature == prevSig) {
                sameSigStreak++
                if (sameSigStreak >= 2) {
                    reachedEnd = true
                    break
                }
            } else {
                sameSigStreak = 0
            }
        }

        val out = snapshotToJson(currentSnap, compact = true)
        out.put("action", "scroll_to")
        out.put("found", matched != null)
        out.put("swipes", swipes)
        out.put("reached_end", reachedEnd)
        if (matched != null) {
            out.put("matched_ref", matched.ref)
            out.put("matched_text", matched.text.ifBlank { matched.contentDesc })
            out.put("matched_center", JSONArray(listOf(matched.centerX, matched.centerY)))
            out.put("summary", "滚动 $swipes 次后已找到「${matched.text.ifBlank { matched.contentDesc }}」(${matched.ref})")
        } else {
            val needle = targetText.ifBlank { targetDesc }.ifBlank { targetId }
            out.put("summary", "滚动 $swipes 次未找到「$needle」${if (reachedEnd) "（已触底）" else ""}")
        }
        return Result.success(out)
    }

    // 序列化与辅助

    internal data class OverlayPopupHint(
        val kind: String,
        val ref: String,
        val label: String,
        val autoSkippable: Boolean,
    )

    /** 识别常见开屏广告跳过、升级提示与青少年模式等干扰浮层（纯函数，可直接单测）。 */
    internal fun detectOverlayPopupHint(snap: ScreenSnapshot): OverlayPopupHint? {
        val nodes = snap.nodes
        if (nodes.isEmpty()) return null
        val splashRegex = Regex("^(跳过|跳过广告|关闭广告|skip)(\\s*\\d+\\s*[s秒]?)?$", RegexOption.IGNORE_CASE)
        val dismissRegex = Regex("^(暂不更新|以后再说|稍后再说|暂不开启|下次再说|残忍拒绝)$")
        val teenModeHint = nodes.any {
            it.text.contains("青少年模式", ignoreCase = true) || it.text.contains("未成年人模式", ignoreCase = true)
        }
        nodes.firstOrNull { n ->
            val t = n.text.ifBlank { n.contentDesc }.trim()
            t.isNotEmpty() && splashRegex.matches(t)
        }?.let { n ->
            return OverlayPopupHint(
                kind = "splash_ad",
                ref = n.ref,
                label = n.text.ifBlank { n.contentDesc },
                autoSkippable = true,
            )
        }
        if (teenModeHint) {
            nodes.firstOrNull { n ->
                val t = n.text.ifBlank { n.contentDesc }.trim()
                t == "我知道了" || t == "知道了"
            }?.let { n ->
                return OverlayPopupHint(
                    kind = "teen_mode_dialog",
                    ref = n.ref,
                    label = n.text.ifBlank { n.contentDesc },
                    autoSkippable = true,
                )
            }
        }
        nodes.firstOrNull { n ->
            val t = n.text.ifBlank { n.contentDesc }.trim()
            t.isNotEmpty() && dismissRegex.matches(t)
        }?.let { n ->
            return OverlayPopupHint(
                kind = "update_or_promo_popup",
                ref = n.ref,
                label = n.text.ifBlank { n.contentDesc },
                autoSkippable = false,
            )
        }
        return null
    }

    /** 将控件列表格式化为省 Token 的紧凑行式文本（每节点一行，纯函数可直接单测）。 */
    internal fun formatCompactNodes(
        nodes: List<UiNodeSnapshot>,
        onlyInteractive: Boolean = false,
        keyword: String = "",
    ): Pair<String, Int> {
        val kw = keyword.trim()
        val filtered = nodes.filter { n ->
            val passInteractive = !onlyInteractive ||
                n.clickable || n.longClickable || n.editable || n.scrollable || n.checkable || n.focused
            val passKw = kw.isEmpty() ||
                n.text.contains(kw, ignoreCase = true) ||
                n.contentDesc.contains(kw, ignoreCase = true) ||
                n.resourceId.contains(kw, ignoreCase = true)
            passInteractive && passKw
        }
        val text = filtered.joinToString("\n") { n ->
            val flags = buildList {
                if (n.clickable) add("click")
                if (n.longClickable) add("long")
                if (n.editable) add("edit")
                if (n.scrollable) add("scroll")
                if (n.checkable) add(if (n.checked) "checked" else "check")
                if (n.selected) add("sel")
                if (n.focused) add("focus")
                if (n.password) add("pwd")
                if (!n.enabled) add("off")
            }
            buildString {
                append(n.ref)
                if (flags.isNotEmpty()) append(" [").append(flags.joinToString(",")).append("]")
                if (n.text.isNotEmpty()) append(" \"").append(n.text.replace('\n', ' ')).append("\"")
                if (n.contentDesc.isNotEmpty() && n.contentDesc != n.text) {
                    append(" desc=\"").append(n.contentDesc.replace('\n', ' ')).append("\"")
                }
                if (n.resourceId.isNotEmpty()) append(" id=").append(n.resourceId)
                append(" (").append(n.centerX).append(',').append(n.centerY).append(')')
                append(" [").append(n.left).append(',').append(n.top).append(',').append(n.right).append(',').append(n.bottom).append(']')
            }
        }
        return text to filtered.size
    }

    private fun snapshotToJson(
        snap: ScreenSnapshot,
        compact: Boolean = true,
        onlyInteractive: Boolean = false,
        keyword: String = "",
    ): JSONObject {
        val out = JSONObject().apply {
            put("package", snap.packageName)
            put("app_name", snap.appLabel)
            if (snap.className.isNotBlank()) put("activity", snap.className)
            put("screen", JSONArray(listOf(snap.screenWidth, snap.screenHeight)))
            put("signature", snap.signature)
            put("window_count", snap.windowCount)
            put("truncated", snap.truncated)
        }
        if (snap.cachedAgeMs >= 0L) {
            // 命中 L1 短缓存的快照：告诉调用方/模型这是缓存结果与年龄，便于判断是否需要重新观察
            out.put("cached", true)
            out.put("cache_age_ms", snap.cachedAgeMs)
        }
        if (compact) {
            val (lines, count) = formatCompactNodes(snap.nodes, onlyInteractive, keyword)
            out.put("node_count", count)
            out.put("format", "compact")
            out.put("nodes_text", lines)
        } else {
            val kw = keyword.trim()
            val nodesArr = JSONArray()
            snap.nodes.forEach { n ->
                val passInteractive = !onlyInteractive ||
                    n.clickable || n.longClickable || n.editable || n.scrollable || n.checkable || n.focused
                val passKw = kw.isEmpty() ||
                    n.text.contains(kw, ignoreCase = true) ||
                    n.contentDesc.contains(kw, ignoreCase = true) ||
                    n.resourceId.contains(kw, ignoreCase = true)
                if (!passInteractive || !passKw) return@forEach
                nodesArr.put(
                    JSONObject().apply {
                        put("ref", n.ref)
                        put("cls", n.className)
                        if (n.text.isNotEmpty()) put("text", n.text)
                        if (n.contentDesc.isNotEmpty()) put("desc", n.contentDesc)
                        if (n.resourceId.isNotEmpty()) put("id", n.resourceId)
                        put("bounds", JSONArray(listOf(n.left, n.top, n.right, n.bottom)))
                        put("center", JSONArray(listOf(n.centerX, n.centerY)))
                        val flags = buildList {
                            if (n.clickable) add("clickable")
                            if (n.longClickable) add("long_clickable")
                            if (n.editable) add("editable")
                            if (n.scrollable) add("scrollable")
                            if (n.checkable) add("checkable")
                            if (n.checked) add("checked")
                            if (n.selected) add("selected")
                            if (n.focused) add("focused")
                            if (n.password) add("password")
                            if (!n.enabled) add("disabled")
                        }
                        if (flags.isNotEmpty()) put("flags", JSONArray(flags))
                    },
                )
            }
            out.put("node_count", nodesArr.length())
            out.put("format", "json")
            out.put("nodes", nodesArr)
        }
        detectOverlayPopupHint(snap)?.let { hint ->
            out.put(
                "popup_hint",
                JSONObject()
                    .put("kind", hint.kind)
                    .put("ref", hint.ref)
                    .put("label", hint.label)
                    .put("suggestion", "检测到干扰弹窗，可直接 ui_click(ref=\"${hint.ref}\") 关闭「${hint.label}」"),
            )
        }
        return out
    }

    private fun describeToolAction(toolName: String, args: JSONObject): String = when (toolName) {
        "screen_observe" -> "观察当前屏幕控件"
        "screen_wait_change" -> "等待屏幕变化"
        "ui_click" -> "点击 ${args.optString("text").ifBlank { args.optString("ref") }.ifBlank { "坐标" }}"
        "ui_gesture" -> when (args.optString("action", "swipe").lowercase().trim()) {
            "scroll_to" -> "滚动查找 ${args.optString("target_text").ifBlank { args.optString("content_desc") }}"
            "pinch" -> if (args.optDouble("scale", 1.5) >= 1.0) "双指放大" else "双指缩小"
            "seek" -> "拖动滑块至 ${args.optDouble("percent").toInt()}%"
            else -> "${args.optString("action", "swipe")} ${args.optString("direction")}"
        }
        "ui_input" -> "输入操作 (${args.optString("action")})"
        "ui_batch" -> "连贯执行 ${args.optJSONArray("steps")?.length() ?: 0} 步界面动作"
        "ui_global_action" -> "系统按键 (${args.optString("action")})"
        "app_manage" -> when (args.optString("action").lowercase().trim()) {
            "extract_apk" -> "提取安装包：${args.optString("app_name").ifBlank { args.optString("package_name") }}"
            "open_uri" -> "直达链接：${args.optString("uri").take(40)}"
            "launch", "switch" -> "打开应用：${args.optString("app_name").ifBlank { args.optString("package_name") }}"
            else -> "应用管理：${args.optString("action")} ${args.optString("app_name").ifBlank { args.optString("package_name") }}"
        }
        "system_setting" -> "系统设置：${args.optString("setting")} ${args.optString("action", "get")}"
        "screenshot" -> "截取屏幕"
        "screen_analyze" -> "分析屏幕画面"
        "screen_record" -> "录屏：${args.optString("action")}"
        "audio_record" -> "录音：${args.optString("action")}"
        "notifications" -> "通知操作：${args.optString("action")}"
        "file_media" -> "文件操作：${args.optString("action")}"
        "calendar_reminder" -> "日程与提醒：${args.optString("action")}"
        "communication" -> "通讯操作：${args.optString("action")}"
        "device_status" -> "查询设备状态"
        "net_traffic_inspect" -> when (args.optString("action", "status").lowercase().trim()) {
            "start_capture" -> {
                val target = args.optString("app_name").ifBlank { args.optString("package_name") }
                if (target.isNotBlank()) "自动申请 VPN 并抓包：$target" else "自动申请并启动流量捕获 VPN"
            }
            "stop_capture" -> "停止流量分析 VPN"
            "request_keepalive" -> "申请系统后台保活（忽略电池优化）"
            "wait_flows" -> {
                val target = listOf(args.optString("app_query"), args.optString("app_name"), args.optString("host_query"), args.optString("path_query"))
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString("/")
                if (target.isNotEmpty()) "实时等待抓取流量：$target" else "实时等待抓取新流量"
            }
            "set_target_apps" -> "配置流量监测目标：${args.optString("app_name").ifBlank { args.optString("package_name") }.ifBlank { "all" }}"
            else -> "只读流量分析：${args.optString("action", "status")}"
        }
        "app_skill" -> "应用技能库：${args.optString("action", "list")}"
        else -> toolName
    }.trim()

    private fun attachMatchedSkills(
        targetJson: JSONObject,
        packageName: String?,
        appLabel: String?,
    ) {
        if (!PhoneControlPrefs.config.value.appSkillsEnabled) return
        val matched = PhoneAppSkillStore.match(
            packageName = packageName,
            appLabel = appLabel,
            includeDisabled = false,
            limit = 3,
        )
        if (matched.isEmpty()) return
        targetJson.put("matched_app_skills", PhoneAppSkillStore.toSummaryJsonArray(matched))
        targetJson.put(
            "app_skill_hint",
            "命中当前应用的操作技能（见 total_lines）。推荐先调 phone.app_skill(action=\"index\", id=\"...\") 看章节与条目行号，再用 get(start_line, end_line) 精准读取。",
        )
    }

    private fun executeAppSkill(args: JSONObject): Result<JSONObject> {
        val cfg = PhoneControlPrefs.config.value
        val action = args.optString("action", "list").lowercase().trim()
        return when (action) {
            "list" -> {
                val query = args.optString("query").trim()
                val all = if (query.isNotEmpty()) {
                    PhoneAppSkillStore.match(query = query, includeDisabled = false, limit = 50)
                } else {
                    PhoneAppSkillStore.listAll(includeDisabled = false)
                }
                Result.success(
                    JSONObject().apply {
                        put("count", all.size)
                        put("skills", PhoneAppSkillStore.toSummaryJsonArray(all))
                        put("summary", "当前共有 ${all.size} 条可用应用技能")
                    }
                )
            }
            "match" -> {
                if (!cfg.appSkillsEnabled) {
                    return Result.success(
                        JSONObject().apply {
                            put("count", 0)
                            put("skills", JSONArray())
                            put("summary", "应用技能库自动匹配已关闭")
                        }
                    )
                }
                val pkg = args.optString("package_name").trim().ifBlank { null }
                val appName = args.optString("app_name").trim().ifBlank { null }
                val query = args.optString("query").trim().ifBlank { null }
                val matched = PhoneAppSkillStore.match(
                    packageName = pkg,
                    appLabel = appName,
                    query = query,
                    includeDisabled = false,
                    limit = 5,
                )
                Result.success(
                    JSONObject().apply {
                        put("count", matched.size)
                        put("skills", PhoneAppSkillStore.toSummaryJsonArray(matched))
                        put("summary", "匹配到 ${matched.size} 条应用技能")
                    }
                )
            }
            "index" -> {
                val idOrName = args.optString("id").trim().ifBlank { args.optString("name").trim() }
                val pkg = args.optString("package_name").trim()
                val skill = PhoneAppSkillStore.resolveSkill(idOrName, pkg, includeDisabled = false)
                    ?: return Result.failure(IllegalArgumentException("未找到匹配的应用技能（id=$idOrName, package_name=$pkg）"))
                synchronized(traceLock) {
                    skill.packages.forEach { if (!it.contains('*')) skillReadPackages.add(it) }
                    if (pkg.isNotEmpty()) skillReadPackages.add(pkg)
                }
                Result.success(
                    PhoneAppSkillStore.toIndexJson(skill).apply {
                        put("summary", "已生成「${skill.name}」行号索引（共 ${optInt("total_lines")} 行），可用 get(start_line, end_line) 精准读取")
                    }
                )
            }
            "get" -> {
                val idOrName = args.optString("id").trim().ifBlank { args.optString("name").trim() }
                val pkg = args.optString("package_name").trim()
                if (idOrName.isEmpty() && pkg.isEmpty()) {
                    return Result.failure(IllegalArgumentException("get 需要提供技能 id、name 或 package_name"))
                }
                val skill = PhoneAppSkillStore.resolveSkill(idOrName, pkg, includeDisabled = false)
                    ?: return Result.failure(IllegalArgumentException("未找到或未启用应用技能：${idOrName.ifBlank { pkg }}"))
                synchronized(traceLock) {
                    skill.packages.forEach { if (!it.contains('*')) skillReadPackages.add(it) }
                    if (pkg.isNotEmpty()) skillReadPackages.add(pkg)
                }
                val startLine = if (args.has("start_line") && !args.isNull("start_line")) args.optInt("start_line") else null
                val endLine = if (args.has("end_line") && !args.isNull("end_line")) args.optInt("end_line") else null
                val totalLines = PhoneAppSkillStore.buildSkillIndex(skill.content).totalLines
                val out = when {
                    startLine != null || endLine != null -> {
                        PhoneAppSkillStore.toLineSliceJson(skill, startLine, endLine).apply {
                            put("summary", "已精准读取「${skill.name}」第 ${optInt("start_line")}–${optInt("end_line")} 行")
                        }
                    }
                    totalLines <= PhoneAppSkillStore.SMALL_SKILL_INLINE_LINES -> {
                        PhoneAppSkillStore.toDetailJson(skill).apply {
                            put("summary", "已读取应用技能「${skill.name}」（共 $totalLines 行）")
                        }
                    }
                    else -> {
                        PhoneAppSkillStore.toLineSliceJson(skill, 1, PhoneAppSkillStore.SMALL_SKILL_INLINE_LINES).apply {
                            put("truncated", true)
                            put("index", PhoneAppSkillStore.toIndexJson(skill))
                            put("summary", "文档共 $totalLines 行，已截断前 ${PhoneAppSkillStore.SMALL_SKILL_INLINE_LINES} 行并返回索引表；请按 index 行号用 start_line/end_line 精准读取")
                        }
                    }
                }
                Result.success(out)
            }
            "save" -> {
                if (!cfg.allowSkillSelfLearning) {
                    return Result.failure(
                        IllegalStateException("用户已关闭「允许模型自动沉淀应用技能」，无法写入自定义技能库")
                    )
                }
                val id = args.optString("id").trim()
                val name = args.optString("name").trim()
                val desc = args.optString("description").trim()
                val content = args.optString("content").trim()
                val packages = jsonStringList(args, "packages")
                val appNames = jsonStringList(args, "app_names")
                val tags = jsonStringList(args, "tags")
                val priority = args.optInt("priority", 80)
                PhoneAppSkillStore.saveCustomSkill(
                    id = id.ifBlank { name },
                    name = name.ifBlank { id },
                    description = desc,
                    packages = packages,
                    appNames = appNames,
                    tags = tags,
                    priority = priority,
                    content = content,
                ).map { saved ->
                    PhoneAppSkillStore.toDetailJson(saved).apply {
                        put("saved", true)
                        put("file_path", saved.filePath)
                        put("summary", "已保存应用技能「${saved.name}」(${saved.id})")
                    }
                }
            }
            "append" -> {
                if (!cfg.allowSkillSelfLearning) {
                    return Result.failure(
                        IllegalStateException("用户已关闭「允许模型自动沉淀应用技能」，无法写入自定义技能库，请不要重试")
                    )
                }
                val id = args.optString("id").trim()
                val name = args.optString("name").trim()
                val pkg = args.optString("package_name").trim()
                if (id.isEmpty() && name.isEmpty() && pkg.isEmpty()) {
                    return Result.failure(IllegalArgumentException("append 需要提供技能 id、package_name 或新建时的 name"))
                }
                val targetLine = if (args.has("target_line") && !args.isNull("target_line")) args.optInt("target_line") else null
                PhoneAppSkillStore.appendExperience(
                    id = id.ifBlank { name },
                    kind = args.optString("kind"),
                    lesson = args.optString("lesson"),
                    name = name,
                    description = args.optString("description").trim(),
                    packages = jsonStringList(args, "packages"),
                    appNames = jsonStringList(args, "app_names"),
                    packageName = pkg,
                    targetLine = targetLine,
                    replaces = args.optString("replaces"),
                ).map { (saved, merged) ->
                    JSONObject().apply {
                        put("id", saved.id)
                        put("name", saved.name)
                        put("saved", merged.added)
                        put("replaced", merged.replaced)
                        put("lesson_count", merged.lessonCount)
                        put("file_path", saved.filePath)
                        put(
                            "summary",
                            when {
                                merged.replaced -> "已原地替换「${saved.name}」的过时经验（共 ${merged.lessonCount} 条）"
                                merged.added -> "已追加经验到应用技能「${saved.name}」（共 ${merged.lessonCount} 条）"
                                else -> "该经验已存在，未重复写入"
                            },
                        )
                        if (merged.lessonCount > 20) {
                            put("consolidate_hint", "经验已超过 20 条：请 index 查看行号后用 prune 清理过时条目")
                        }
                    }
                }
            }
            "prune" -> {
                if (!cfg.allowSkillSelfLearning) {
                    return Result.failure(
                        IllegalStateException("用户已关闭「允许模型自动沉淀应用技能」，无法修改自定义技能库")
                    )
                }
                val id = args.optString("id").trim().ifBlank { args.optString("name").trim() }
                val pkg = args.optString("package_name").trim()
                val targetLine = if (args.has("target_line") && !args.isNull("target_line")) args.optInt("target_line") else null
                val match = args.optString("match").ifBlank { args.optString("replaces") }.trim()
                if (targetLine == null && match.isEmpty()) {
                    return Result.failure(IllegalArgumentException("prune 需要提供 target_line 或 match 关键词"))
                }
                PhoneAppSkillStore.pruneCustomExperience(id, pkg, targetLine, match).map { (saved, removed) ->
                    JSONObject().apply {
                        put("id", saved.id)
                        put("name", saved.name)
                        put("removed", removed)
                        put("summary", if (removed > 0) "已从「${saved.name}」移除 $removed 条过时经验" else "未匹配到要删除的条目")
                    }
                }
            }
            else -> Result.failure(IllegalArgumentException("不支持的 app_skill 动作：$action"))
        }
    }

    /** 按应用名/包名解析可监测的合法应用（自动排除本软件与黑名单）。 */
    private fun resolveTrafficTargetApps(
        ctx: Context,
        rawNames: String,
        rawPkgs: String,
    ): Pair<List<Pair<String, String>>, List<String>> {
        val queries = buildList {
            rawPkgs.split(',', '，', ';', '；').map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
            rawNames.split(',', '，', ';', '；').map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
        }
        if (queries.isEmpty()) return emptyList<Pair<String, String>>() to emptyList()
        val pm = ctx.packageManager
        val blocked = PhoneScope.blockedPackages(ctx)
        val installed = pm.getInstalledApplications(0)
            .map { info ->
                val label = pm.getApplicationLabel(info).toString().ifBlank { info.packageName }
                Triple(info.packageName, label, (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
            }
        val seenPkgs = LinkedHashSet<String>()
        val resolved = ArrayList<Pair<String, String>>()
        val rejected = ArrayList<String>()
        for (q in queries) {
            val qCompact = q.filterNot { it.isWhitespace() }.lowercase()
            val match = installed.firstOrNull { it.first.equals(q, ignoreCase = true) }
                ?: installed.firstOrNull { it.second.equals(q, ignoreCase = true) }
                ?: installed.firstOrNull { it.second.filterNot { c -> c.isWhitespace() }.equals(qCompact, ignoreCase = true) }
                ?: installed.firstOrNull { !it.third && it.second.filterNot { c -> c.isWhitespace() }.lowercase().contains(qCompact) }
                ?: installed.firstOrNull {
                    it.second.filterNot { c -> c.isWhitespace() }.lowercase().contains(qCompact) ||
                        it.first.contains(q, ignoreCase = true)
                }
            if (match == null) {
                rejected.add("$q(未找到)")
                continue
            }
            val (pkg, label, _) = match
            if (pkg == ctx.packageName) {
                rejected.add("$label(本软件强制排除)")
                continue
            }
            if (pkg in blocked) {
                rejected.add("$label(位于黑名单)")
                continue
            }
            if (seenPkgs.add(pkg)) {
                resolved.add(pkg to label)
            }
        }
        return resolved to rejected
    }

    /**
     * 统一启动或热切换内置只读流量分析 VPN：
     * - 未授系统 VPN 权限时自动通过 `PhonePermissionBridge.requestVpnConsent` 弹出官方系统授权框；
     * - 支持指定/追加目标应用或切回全部其他应用（始终强制排除本软件与黑名单）；
     * - 启动/重启后等待 `NetTrafficStore.state.running == true` 就绪再返回，确保后续抓包零空窗。
     */
    private suspend fun ensureVpnCaptureReady(
        ctx: Context,
        rawNames: String,
        rawPkgs: String,
        append: Boolean,
        enableContinuousWatch: Boolean?,
        watchAppFilter: String = "",
        watchHostFilter: String = "",
        allowFallbackAllIfUnresolved: Boolean = false,
    ): Result<JSONObject> {
        val before = NetTrafficStore.state.value
        val wantAll = rawNames.equals("all", ignoreCase = true) ||
            rawNames == "全部" ||
            rawNames == "*" ||
            rawPkgs.equals("all", ignoreCase = true)
        val hasTargetQuery = !wantAll && (rawNames.isNotBlank() || rawPkgs.isNotBlank())

        var scopeChanged = false
        val rejected = ArrayList<String>()

        if (wantAll) {
            if (before.scope != NetCaptureScope.ALL_OTHER_APPS) {
                NetTrafficStore.updateScope(NetCaptureScope.ALL_OTHER_APPS)
                scopeChanged = true
            }
        } else if (hasTargetQuery) {
            val (resolved, rej) = resolveTrafficTargetApps(ctx, rawNames, rawPkgs)
            rejected.addAll(rej)
            if (resolved.isEmpty()) {
                if (!allowFallbackAllIfUnresolved) {
                    return Result.failure(IllegalArgumentException("未能匹配到合法目标应用：${rej.joinToString("、")}"))
                }
                if (before.scope == NetCaptureScope.SELECTED_APPS && before.allowedPackages.isEmpty()) {
                    NetTrafficStore.updateScope(NetCaptureScope.ALL_OTHER_APPS)
                    scopeChanged = true
                }
            } else {
                val targetSet = resolved.map { it.first }.toSet()
                val finalPkgs = if (append && before.scope == NetCaptureScope.SELECTED_APPS) {
                    before.allowedPackages + targetSet
                } else {
                    targetSet
                }
                if (before.scope != NetCaptureScope.SELECTED_APPS || before.allowedPackages != finalPkgs) {
                    NetTrafficStore.updateScope(NetCaptureScope.SELECTED_APPS, finalPkgs)
                    scopeChanged = true
                }
            }
        } else if (before.scope == NetCaptureScope.SELECTED_APPS && before.allowedPackages.isEmpty()) {
            // 若此前停留在空的「指定应用」模式，自动兜底为「全部其他应用」避免空名单拦停
            NetTrafficStore.updateScope(NetCaptureScope.ALL_OTHER_APPS)
            scopeChanged = true
        }

        val wasRunning = before.running
        var restarted = false
        var startedNow = false

        if (!wasRunning) {
            val granted = PhonePermissionBridge.requestVpnConsent(ctx)
            if (!granted) {
                return Result.failure(IllegalStateException("用户取消了系统 VPN 授权或授权弹窗超时，未能启动流量只读分析"))
            }
            NetCaptureService.start(ctx)
            withTimeoutOrNull(4_500L) {
                NetTrafficStore.state.first { it.running || it.lastError.isNotBlank() }
            }
            val after = NetTrafficStore.state.value
            if (!after.running) {
                return Result.failure(IllegalStateException(after.lastError.ifBlank { "启动本地 VPN 通道超时，请重试" }))
            }
            startedNow = true
        } else if (scopeChanged) {
            NetCaptureService.restart(ctx)
            delay(350L)
            withTimeoutOrNull(3_500L) {
                NetTrafficStore.state.first { it.running || it.lastError.isNotBlank() }
            }
            val after = NetTrafficStore.state.value
            if (!after.running) {
                return Result.failure(IllegalStateException(after.lastError.ifBlank { "重启 VPN 切换目标应用失败" }))
            }
            restarted = true
        }

        val cur = NetTrafficStore.state.value
        val activeLabels = cur.allowedPackages.map { pkg -> "${PhoneScope.appLabel(ctx, pkg)} ($pkg)" }
        val batteryExempt = PhonePermissionBridge.isBatteryOptimizationIgnored(ctx)
        if (enableContinuousWatch != null) {
            // 当 VPN 已处于指定应用白名单模式时，内核已精准隔离目标应用流量，
            // 清空字符串 watchAppFilter 避免别名/空格差异误滤掉真实捕获流。
            val effectiveWatchApp = if (cur.scope == NetCaptureScope.SELECTED_APPS) "" else watchAppFilter
            NetTrafficStore.setContinuousWatch(
                enabled = enableContinuousWatch,
                appFilter = effectiveWatchApp,
                hostFilter = watchHostFilter,
            )
        }
        val finalState = NetTrafficStore.state.value
        val scopeDesc = if (finalState.scope == NetCaptureScope.SELECTED_APPS) {
            "仅监测：${activeLabels.joinToString("、")}"
        } else {
            "监测全部其他应用（本软件与黑名单已自动排除）"
        }
        val watchDesc = if (finalState.continuousAiWatch) "，已开启后台持续监测" else ""
        val keepaliveTip = if (!batteryExempt) "；注意：系统尚未忽略电池优化，如切后台后被省电策略冻结可调用 request_keepalive 或在设置开启后台保活" else ""
        val verb = when {
            startedNow -> "已自动授权并启动后台 VPN 流量捕获"
            restarted -> "已更新监测目标并热重启后台 VPN 通道"
            else -> "后台 VPN 流量捕获已在运行"
        }
        return Result.success(
            JSONObject().apply {
                put("running", finalState.running)
                put("background_ready", true)
                put("battery_optimization_ignored", batteryExempt)
                put("started_now", startedNow)
                put("restarted", restarted)
                put("scope", finalState.scope.key)
                put("packages", JSONArray(finalState.allowedPackages.toList()))
                put("apps", JSONArray(activeLabels))
                put("continuous_ai_watch", finalState.continuousAiWatch)
                put("latest_flow_id", finalState.latestFlowId)
                if (rejected.isNotEmpty()) put("skipped", JSONArray(rejected))
                put("summary", "$verb（$scopeDesc$watchDesc$keepaliveTip）")
            },
        )
    }

    private suspend fun executeNetTrafficInspect(ctx: Context, args: JSONObject): Result<JSONObject> {
        val action = args.optString("action", "status").lowercase().trim()
        val st = NetTrafficStore.state.value

        fun formatFlowLines(flows: List<NetFlowRecord>): String = flows.joinToString("\n") { f ->
            val appPart = f.appName.ifBlank { f.appPackage }.takeIf { it.isNotBlank() }?.let { "($it) " }.orEmpty()
            val target = f.host.ifBlank { f.dstIp }
            val httpPart = if (f.httpMethod.isNotEmpty()) " ${f.httpMethod} ${f.httpPath} [${f.httpStatus}]" else ""
            val anomPart = if (f.anomaly.isNotEmpty()) " ⚠${f.anomaly}" else ""
            "#${f.id} [${f.protocol}] $appPart$target:${f.dstPort}$httpPart ↑${f.bytesUp}B ↓${f.bytesDown}B ${f.durationMs}ms$anomPart"
        }

        return when (action) {
            "start_capture" -> {
                // 默认开启后台持续监测（true），确保用户切去使用目标 App 时后台自动持续抓包并增量分析
                val watchOpt = if (args.has("continuous_watch") && !args.isNull("continuous_watch")) {
                    args.optBoolean("continuous_watch")
                } else {
                    true
                }
                ensureVpnCaptureReady(
                    ctx = ctx,
                    rawNames = args.optString("app_name").ifBlank { args.optString("app_query") }.trim(),
                    rawPkgs = args.optString("package_name").trim(),
                    append = args.optBoolean("append", false),
                    enableContinuousWatch = watchOpt,
                    watchAppFilter = args.optString("app_query").trim(),
                    watchHostFilter = args.optString("host_query").trim(),
                )
            }
            "request_keepalive" -> {
                val granted = PhonePermissionBridge.requestBatteryOptimizationExemption(ctx)
                Result.success(
                    JSONObject().apply {
                        put("battery_optimization_ignored", granted)
                        put(
                            "summary",
                            if (granted) {
                                "已开启系统后台保活（已忽略电池优化），切去其他应用时 VPN 抓包可持续在后台稳定运行"
                            } else {
                                "未授予忽略电池优化权限，国产 ROM（MIUI/HyperOS/ColorOS）可能在切后台后暂停抓包，建议在系统设置中设为「无限制」并在最近任务中锁定 CodeForge"
                            },
                        )
                    },
                )
            }
            "stop_capture" -> {
                NetTrafficStore.setContinuousWatch(false)
                NetCaptureService.stop(ctx)
                delay(200L)
                Result.success(
                    JSONObject().apply {
                        put("running", false)
                        put("continuous_ai_watch", false)
                        put("summary", "已停止内置流量只读分析 VPN 与 AI 持续监测")
                    },
                )
            }
            "status" -> Result.success(
                JSONObject().apply {
                    val batteryExempt = PhonePermissionBridge.isBatteryOptimizationIgnored(ctx)
                    put("running", st.running)
                    put("background_ready", st.running)
                    put("battery_optimization_ignored", batteryExempt)
                    put("read_only", true)
                    put("self_excluded", true)
                    put("scope", st.scope.key)
                    put("allowed_app_count", st.allowedPackages.size)
                    put(
                        "allowed_apps",
                        JSONArray().apply {
                            st.allowedPackages.forEach { pkg ->
                                put("${PhoneScope.appLabel(ctx, pkg)} ($pkg)")
                            }
                        },
                    )
                    put("continuous_ai_watch", st.continuousAiWatch)
                    put("watch_app_filter", st.watchAppFilter)
                    put("watch_host_filter", st.watchHostFilter)
                    put("latest_flow_id", st.latestFlowId)
                    put("total_flows", st.totalFlows)
                    put("total_anomalies", st.totalAnomalies)
                    put("active_tcp_sessions", st.activeTcpSessions)
                    put("total_up_bytes", st.totalUpBytes)
                    put("total_down_bytes", st.totalDownBytes)
                    put("last_error", st.lastError)
                    put(
                        "summary",
                        if (st.running) {
                            val watchTag = if (st.continuousAiWatch) " · AI 持续监测已开启" else ""
                            "流量只读分析运行中（本软件已排除$watchTag）：已捕获 ${st.totalFlows} 条流，异常 ${st.totalAnomalies} 条，最新游标 #${st.latestFlowId}"
                        } else {
                            "流量只读分析尚未启动（历史保留 ${st.totalFlows} 条流）；可直接调用 net_traffic_inspect(action=\"start_capture\", app_name=...) 自动申请系统 VPN 权限并添加目标应用开始抓包，无需用户去设置页操作"
                        },
                    )
                },
            )
            "list_flows" -> {
                val sinceId = args.optLong("since_flow_id", 0L).coerceAtLeast(0L)
                val flows = NetTrafficStore.listFlows(
                    appQuery = args.optString("app_query").ifBlank { args.optString("app_name") },
                    hostQuery = args.optString("host_query"),
                    pathQuery = args.optString("path_query"),
                    protocol = args.optString("protocol"),
                    onlyAnomalies = args.optBoolean("only_anomalies", false),
                    sinceFlowId = sinceId,
                    limit = args.optInt("limit", 40),
                )
                val maxId = maxOf(flows.maxOfOrNull { it.id } ?: 0L, st.latestFlowId, sinceId)
                Result.success(
                    JSONObject().apply {
                        put("running", st.running)
                        put("count", flows.size)
                        put("latest_flow_id", maxId)
                        put("flows_text", formatFlowLines(flows))
                        put("summary", "返回 ${flows.size} 条脱敏只读流量记录（最新游标 #$maxId）")
                    },
                )
            }
            "wait_flows" -> {
                val appQuery = args.optString("app_query").ifBlank { args.optString("app_name") }.trim()
                val pkgQuery = args.optString("package_name").trim()
                val hostQuery = args.optString("host_query")
                val pathQuery = args.optString("path_query")
                val protocol = args.optString("protocol")
                val onlyAnomalies = args.optBoolean("only_anomalies", false)
                val sinceId = args.optLong("since_flow_id", 0L).coerceAtLeast(0L)
                val timeoutMs = args.optLong("timeout_ms", 25_000L).coerceIn(1_000L, 75_000L)
                val minCount = args.optInt("min_count", 1).coerceIn(1, 20)
                val limit = args.optInt("limit", 40).coerceIn(1, 200)
                val autoStart = args.optBoolean("auto_start", true)

                var autoStarted = false
                if (!NetTrafficStore.state.value.running) {
                    if (!autoStart) {
                        return Result.success(
                            JSONObject().apply {
                                put("running", false)
                                put("matched", false)
                                put("timed_out", false)
                                put("count", 0)
                                put("latest_flow_id", st.latestFlowId)
                                put("flows_text", "")
                                put("summary", "VPN 流量捕获尚未启动（auto_start=false），请先调用 start_capture 自动申请并开启 VPN")
                            },
                        )
                    }
                    val startRes = ensureVpnCaptureReady(
                        ctx = ctx,
                        rawNames = appQuery,
                        rawPkgs = pkgQuery,
                        append = false,
                        enableContinuousWatch = if (args.has("continuous_watch") && !args.isNull("continuous_watch")) {
                            args.optBoolean("continuous_watch")
                        } else {
                            true
                        },
                        watchAppFilter = appQuery,
                        watchHostFilter = hostQuery,
                        allowFallbackAllIfUnresolved = true,
                    )
                    if (startRes.isFailure) {
                        return Result.failure(startRes.exceptionOrNull() ?: IllegalStateException("自动启动 VPN 失败"))
                    }
                    autoStarted = true
                }

                // 若当前 VPN 已处于单目标 SELECTED_APPS 隔离模式，全部进入 TUN 的流均来自该应用，无需再做容易因别名失配的字符串过滤
                val curAfterStart = NetTrafficStore.state.value
                val effectiveAppFilter = if (curAfterStart.scope == NetCaptureScope.SELECTED_APPS && curAfterStart.allowedPackages.size == 1) {
                    ""
                } else {
                    appQuery.ifBlank { pkgQuery }
                }
                val matchedIds = LinkedHashSet<Long>()
                NetTrafficStore.listFlows(
                    appQuery = effectiveAppFilter,
                    hostQuery = hostQuery,
                    pathQuery = pathQuery,
                    protocol = protocol,
                    onlyAnomalies = onlyAnomalies,
                    sinceFlowId = sinceId,
                    limit = limit,
                ).forEach { matchedIds.add(it.id) }

                var timedOut = false
                if (matchedIds.size < minCount) {
                    val done = withTimeoutOrNull(timeoutMs) {
                        NetTrafficStore.flowEvents
                            .filter { rec ->
                                NetTrafficStore.matchesFilter(rec, effectiveAppFilter, hostQuery, pathQuery, protocol, onlyAnomalies, sinceId)
                            }
                            .first { rec ->
                                matchedIds.add(rec.id)
                                matchedIds.size >= minCount
                            }
                        true
                    }
                    timedOut = done == null
                }

                // 回读最新状态，确保带上已补全的 TLS SNI / HTTP 状态码 / 字节数
                val finalFlows = matchedIds.mapNotNull { NetTrafficStore.getFlow(it) }
                    .sortedByDescending { it.id }
                    .take(limit)
                val latestCur = maxOf(
                    finalFlows.maxOfOrNull { it.id } ?: 0L,
                    NetTrafficStore.state.value.latestFlowId,
                    sinceId,
                )
                Result.success(
                    JSONObject().apply {
                        put("running", NetTrafficStore.state.value.running)
                        put("auto_started", autoStarted)
                        put("matched", finalFlows.isNotEmpty())
                        put("timed_out", timedOut)
                        put("count", finalFlows.size)
                        put("latest_flow_id", latestCur)
                        put("flows_text", formatFlowLines(finalFlows))
                        put(
                            "summary",
                            if (finalFlows.isNotEmpty()) {
                                val prefix = if (autoStarted) "已自动申请打开 VPN 并" else ""
                                "${prefix}实时捕获到 ${finalFlows.size} 条匹配流量（最新游标 #$latestCur）"
                            } else {
                                val prefix = if (autoStarted) "已自动开启 VPN，" else ""
                                "${prefix}在 ${timeoutMs}ms 内未捕获到匹配的新流量（最新游标 #$latestCur，可引导用户操作目标应用或再次 wait_flows）"
                            },
                        )
                    },
                )
            }
            "set_target_apps" -> {
                val rawNames = args.optString("app_name").ifBlank { args.optString("app_query") }.trim()
                val rawPkgs = args.optString("package_name").trim()
                if (rawNames.isEmpty() && rawPkgs.isEmpty()) {
                    return Result.failure(IllegalArgumentException("set_target_apps 需要提供 app_name、package_name 或 all"))
                }
                val watchOpt = if (args.has("continuous_watch") && !args.isNull("continuous_watch")) {
                    args.optBoolean("continuous_watch")
                } else {
                    null
                }
                ensureVpnCaptureReady(
                    ctx = ctx,
                    rawNames = rawNames,
                    rawPkgs = rawPkgs,
                    append = args.optBoolean("append", false),
                    enableContinuousWatch = watchOpt,
                    watchAppFilter = if (rawNames.equals("all", ignoreCase = true) || rawNames == "全部") "" else rawNames,
                )
            }
            "domain_stats" -> {
                val stats = NetTrafficStore.aggregateByDomain(
                    appQuery = args.optString("app_query"),
                    limit = args.optInt("limit", 30),
                )
                val arr = JSONArray()
                stats.forEach { d ->
                    arr.put(
                        JSONObject()
                            .put("host", d.host)
                            .put("apps", JSONArray(d.apps.toList()))
                            .put("flow_count", d.flowCount)
                            .put("error_count", d.errorCount)
                            .put("anomaly_count", d.anomalyCount)
                            .put("avg_duration_ms", d.avgDurationMs)
                            .put("max_duration_ms", d.maxDurationMs)
                            .put("up_bytes", d.totalUpBytes)
                            .put("down_bytes", d.totalDownBytes)
                            .put("protocols", JSONArray(d.protocols.toList())),
                    )
                }
                Result.success(
                    JSONObject().apply {
                        put("running", st.running)
                        put("domain_count", arr.length())
                        put("domains", arr)
                        put("summary", "已汇总 ${arr.length()} 个外联域名统计")
                    },
                )
            }
            "flow_detail" -> {
                val id = args.optLong("flow_id", -1L)
                val f = NetTrafficStore.getFlow(id)
                    ?: return Result.failure(IllegalArgumentException("未找到编号为 $id 的流量记录"))
                Result.success(
                    JSONObject().apply {
                        put("id", f.id)
                        put("app_package", f.appPackage)
                        put("app_name", f.appName)
                        put("protocol", f.protocol)
                        put("src", "${f.srcIp}:${f.srcPort}")
                        put("dst", "${f.dstIp}:${f.dstPort}")
                        put("host", f.host)
                        put("http_method", f.httpMethod)
                        put("http_path", f.httpPath)
                        put("http_status", f.httpStatus)
                        put("sanitized_headers", f.sanitizedHeaders)
                        put("up_bytes", f.bytesUp)
                        put("down_bytes", f.bytesDown)
                        put("duration_ms", f.durationMs)
                        put("anomaly", f.anomaly)
                        put("closed", f.closed)
                        put("summary", "已读取流量 #$id 脱敏详情")
                    },
                )
            }
            "export_report" -> {
                val ws = PhoneRuntime.workspaceRoot(ctx)
                NetTrafficStore.exportToWorkspace(ws).map { file ->
                    val rel = PhoneRuntime.toWorkspaceRelativePath(ctx, file)
                    JSONObject()
                        .put("workspace_path", rel)
                        .put("absolute_path", file.absolutePath)
                        .put("size_bytes", file.length())
                        .put("summary", "已导出脱敏流量分析报告至 $rel")
                }
            }
            else -> Result.failure(IllegalArgumentException("不支持的 net_traffic_inspect 动作：$action"))
        }
    }

    private fun jsonStringList(args: JSONObject, key: String): List<String> {
        val arr = args.optJSONArray(key)
        if (arr != null) {
            return buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }
        val single = args.optString(key).trim()
        if (single.isEmpty()) return emptyList()
        return single.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun ok(json: JSONObject): PhoneMcpServer.ToolCallOutcome {
        val text = json.toString()
        val bounded = if (text.length > MAX_OUTPUT_CHARS) {
            text.take(MAX_OUTPUT_CHARS) + "...(truncated)"
        } else {
            text
        }
        return PhoneMcpServer.ToolCallOutcome(success = true, text = bounded)
    }

    private fun fail(message: String): PhoneMcpServer.ToolCallOutcome =
        PhoneMcpServer.ToolCallOutcome(
            success = false,
            text = JSONObject().put("ok", false).put("error", message).toString(),
        )
}
