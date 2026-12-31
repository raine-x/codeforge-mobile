package com.hxy.codeforge.ui.settings

import android.content.Context
import android.os.Build
import com.hxy.codeforge.BuildConfig
import com.hxy.codeforge.core.CoreService
import com.hxy.codeforge.core.LiveTransport
import com.hxy.codeforge.phone.PhoneAppSkillStore
import com.hxy.codeforge.phone.PhoneControlPrefs
import com.hxy.codeforge.phone.PhoneRoutineStore
import com.hxy.codeforge.phone.PhoneTaskController
import com.hxy.codeforge.ui.ChatUiState
import com.hxy.codeforge.ui.chat.ThinkingLevel
import com.hxy.codeforge.voice.LocalPhraseKws
import com.hxy.codeforge.voice.SttRuntimeDiag
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 构建「设置 → 关于与更新 → 诊断」的完整快照（纯同步、只读、无副作用）：
 * 应用/设备/内核连接/关键设置/云端语音（Key 仅示尾号与长度）/手机操控与经验库存/日志文件清单。
 * 打开诊断面板、导出与分享日志时都会把它放在最前面，避免只看到崩溃栈却缺运行状态。
 */
internal fun buildDiagnosticsReport(context: Context, state: ChatUiState? = null): String {
    val sb = StringBuilder()
    fun line(key: String, value: Any?) {
        sb.append(key).append(": ").append(value ?: "—").append('\n')
    }
    sb.append("===== CodeForge 诊断快照 =====\n")
    line("生成时间", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
    line("应用", "${context.packageName} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
    line("构建类型", if (BuildConfig.DEBUG) "debug" else "release")
    line("界面语言", AppSettings.language.value)

    sb.append("\n----- 设备 -----\n")
    line("厂商/型号", "${Build.MANUFACTURER} ${Build.MODEL}")
    line("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
    line("ABI", Build.SUPPORTED_ABIS.joinToString(","))
    val dm = context.resources.displayMetrics
    line("屏幕", "${dm.widthPixels}x${dm.heightPixels} density=${dm.density} dpi=${dm.densityDpi}")
    val rt = Runtime.getRuntime()
    line("JVM 内存", "total=${rt.totalMemory() / 1048576}MB max=${rt.maxMemory() / 1048576}MB free=${rt.freeMemory() / 1048576}MB")

    sb.append("\n----- 内核与连接 -----\n")
    line("CoreService", CoreService.state.value)
    line("WS 连接", "connected=${LiveTransport.current?.isConnected} port=${LiveTransport.boundPort} session=${LiveTransport.activeSessionId}")
    line("运行中会话", LiveTransport.activeRunningSessions.value.joinToString(", "))
    state?.let { s ->
        line("界面连接", s.connected)
        line("当前模型(显示)", s.modelName)
        line("权限模式", s.permissionMode)
        line("运行中/转向排队", "${s.running} / ${s.steerQueued}")
        s.kernelConfig?.let { c ->
            line("内核配置", "model=${c.model} provider=${c.provider} workDir=${c.workDir} maxSteps=${c.maxSteps} perm=${c.permMode}")
        }
        line(
            "思考规格",
            s.thinkingSpec?.let { "mode=${it.mode} steps=${it.steps} default=${it.default} min=${it.min} max=${it.max}" } ?: "null",
        )
    }

    sb.append("\n----- 关键设置 -----\n")
    val level = ThinkingLevel.fromIndex(AppSettings.thinkingLevel.value)
    line("思考档位", "${level.label} wire=${level.wire} index=${AppSettings.thinkingLevel.value} chosen=${AppSettings.thinkingLevelChosen.value}")
    line("深色模式", AppSettings.darkMode.value)
    line("跟随设备旋转", AppSettings.rotateWithDevice.value)
    line("显示状态栏", AppSettings.showStatusBar.value)
    line("通知开关", AppSettings.notifyEnabled.value)
    line("输入框外观", AppSettings.inputBoxStyle.value)
    line("背景图", AppSettings.backgroundImagePath.value.ifBlank { "未设置" })
    line("背景模糊/亮度", "${AppSettings.backgroundBlur.value} / ${AppSettings.backgroundBrightness.value}")
    line("文字色覆盖", AppSettings.textColorOverride.value.ifBlank { "默认" })
    line("上次模型/权限", "${AppSettings.lastModel.value} / ${AppSettings.lastPermission.value}")
    line("上次会话", AppSettings.lastSessionId.value)
    line("插件商店", AppSettings.pluginStoreUrl.value.ifBlank { "默认官方源" })

    sb.append("\n----- 语音输入（云端转写） -----\n")
    val keyRaw = AppSettings.sttCloudApiKey.value
    line("启用", AppSettings.sttCloudEnabled.value)
    line("服务地址", AppSettings.sttCloudBaseUrl.value)
    line("模型", AppSettings.sttCloudModel.value)
    line("API Key", if (keyRaw.isBlank()) "未配置" else "尾号 ${keyRaw.takeLast(4)}（共 ${keyRaw.length} 位）")
    line("过滤情感标记", AppSettings.sttCloudClean.value)
    line("最近成功", fmtDiagMillis(SttRuntimeDiag.lastSuccessAtMs))
    line("最近请求", "endpoint=${SttRuntimeDiag.lastEndpoint.ifBlank { "—" }} key=${SttRuntimeDiag.lastKeyTail.ifBlank { "—" }}")
    line("最近错误", if (SttRuntimeDiag.lastError.isBlank()) "无" else "${fmtDiagMillis(SttRuntimeDiag.lastErrorAtMs)} ${SttRuntimeDiag.lastError}")
    val phrases = LocalPhraseKws.phrases()
    line("本地语音短语模板", "${phrases.size} 条" + if (phrases.isNotEmpty()) "：" + phrases.joinToString("、") { it.take(12) } else "")

    sb.append("\n----- 手机操控 -----\n")
    val pcfg = PhoneControlPrefs.config.value
    val tstate = PhoneTaskController.state.value
    line("总开关", pcfg.masterEnabled)
    line("任务状态", "${tstate.status.label} 步骤=${tstate.stepCount} 任务=${tstate.currentTask.take(40)}")
    line("能力启用", "${pcfg.capabilities.count { it.value }}/${pcfg.capabilities.size}")
    line("黑名单", "${pcfg.excludedPackages.size} 个")
    line("确认项", "${pcfg.confirmations.count { it.value }}/${pcfg.confirmations.size} 自动跳过弹窗=${pcfg.autoSkipPopups} 技能自学习=${pcfg.allowSkillSelfLearning}")
    line("应用技能库", "${PhoneAppSkillStore.skills.value.size} 条")
    val routines = PhoneRoutineStore.all()
    line("经验模板", "${routines.size} 条（晋升 ${routines.count { it.promoted }}；回放 ${routines.sumOf { it.replayCount }} 次/成功 ${routines.sumOf { it.replayOkCount }}）")

    sb.append("\n----- 日志文件 (filesDir/logs) -----\n")
    val dir = File(context.filesDir, "logs")
    val files = dir.listFiles()?.sortedByDescending { it.name }.orEmpty()
    if (files.isEmpty()) {
        sb.append("(无)\n")
    } else {
        files.forEach { f -> sb.append("${f.name}: ${f.length()} B\n") }
    }
    return sb.toString()
}

private fun fmtDiagMillis(ms: Long): String =
    if (ms <= 0L) "—" else SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(ms))
