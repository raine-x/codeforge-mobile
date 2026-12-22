package com.hxy.codeforge.phone

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 示范录制器（Teach by Demo）：
 * 用户手动在手机上演示一遍流程，无障碍事件流自动采集「切应用 / 点击 / 滚动 / 输入位（严格脱敏）」，
 * 停止后一键生成包含可读步骤与可复放 `ui_batch` 模板的自定义应用技能。
 */
object PhoneMacroRecorder {

    data class RecordedStep(
        val timestampMs: Long,
        val packageName: String,
        val appLabel: String,
        val action: String, // "open" | "click" | "input" | "scroll"
        val text: String = "",
        val contentDesc: String = "",
        val resourceId: String = "",
        val ratioX: Float? = null,
        val ratioY: Float? = null,
    )

    data class RecorderState(
        val recording: Boolean = false,
        val title: String = "",
        val startedAtMs: Long = 0L,
        val steps: List<RecordedStep> = emptyList(),
        val lastSavedSkillId: String = "",
    )

    private val lock = Any()
    private val _state = MutableStateFlow(RecorderState())
    val state: StateFlow<RecorderState> = _state.asStateFlow()

    private const val MAX_STEPS = 40

    fun startRecording(title: String = "") {
        synchronized(lock) {
            _state.value = RecorderState(
                recording = true,
                title = title.trim(),
                startedAtMs = System.currentTimeMillis(),
                steps = emptyList(),
                lastSavedSkillId = _state.value.lastSavedSkillId,
            )
        }
    }

    fun cancelRecording() {
        synchronized(lock) {
            _state.value = _state.value.copy(recording = false, steps = emptyList(), title = "")
        }
    }

    /** 由无障碍服务事件回调调用：严禁记录密码与明文输入内容。 */
    internal fun onAccessibilityEvent(context: Context, event: AccessibilityEvent?) {
        if (event == null || !_state.value.recording) return
        val pkg = event.packageName?.toString().orEmpty().trim()
        if (pkg.isEmpty() || pkg == context.packageName || PhoneScope.blocked(context, pkg)) return

        val now = System.currentTimeMillis()
        val label = PhoneScope.appLabel(context, pkg)
        val dm = context.resources.displayMetrics
        val sw = dm.widthPixels.coerceAtLeast(1)
        val sh = dm.heightPixels.coerceAtLeast(1)

        val step: RecordedStep? = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val lastPkg = _state.value.steps.lastOrNull()?.packageName
                if (lastPkg == pkg) null
                else RecordedStep(
                    timestampMs = now,
                    packageName = pkg,
                    appLabel = label,
                    action = "open",
                )
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val src = event.source
                val isPwd = src?.isPassword == true
                val rawText = if (isPwd) "" else {
                    (src?.text ?: event.text?.firstOrNull())?.toString()?.trim().orEmpty().take(48)
                }
                val desc = if (isPwd) "" else {
                    (src?.contentDescription ?: event.contentDescription)?.toString()?.trim().orEmpty().take(48)
                }
                val resId = src?.viewIdResourceName?.substringAfter(":id/")?.take(48).orEmpty()
                val rect = Rect()
                var rx: Float? = null
                var ry: Float? = null
                if (src != null) {
                    src.getBoundsInScreen(rect)
                    if (!rect.isEmpty) {
                        rx = (rect.exactCenterX() / sw).coerceIn(0f, 1f)
                        ry = (rect.exactCenterY() / sh).coerceIn(0f, 1f)
                    }
                }
                if (rawText.isEmpty() && desc.isEmpty() && resId.isEmpty() && rx == null) {
                    null
                } else {
                    RecordedStep(
                        timestampMs = now,
                        packageName = pkg,
                        appLabel = label,
                        action = "click",
                        text = rawText,
                        contentDesc = desc,
                        resourceId = resId,
                        ratioX = rx,
                        ratioY = ry,
                    )
                }
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                // 严格脱敏：只记「在某输入框输入文本」，绝不落盘用户键入的明文内容
                val src = event.source
                val resId = src?.viewIdResourceName?.substringAfter(":id/")?.take(48).orEmpty()
                val hint = if (src?.isPassword == true) "密码框" else {
                    src?.contentDescription?.toString()?.trim().orEmpty().take(32)
                }
                RecordedStep(
                    timestampMs = now,
                    packageName = pkg,
                    appLabel = label,
                    action = "input",
                    contentDesc = hint,
                    resourceId = resId,
                )
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                val last = _state.value.steps.lastOrNull()
                if (last != null && last.action == "scroll" && last.packageName == pkg && now - last.timestampMs < 900L) {
                    null
                } else {
                    RecordedStep(
                        timestampMs = now,
                        packageName = pkg,
                        appLabel = label,
                        action = "scroll",
                    )
                }
            }
            else -> null
        }

        if (step != null) {
            recordStep(step)
        }
    }

    internal fun recordStep(step: RecordedStep) {
        synchronized(lock) {
            val cur = _state.value
            if (!cur.recording || cur.steps.size >= MAX_STEPS) return
            val prev = cur.steps.lastOrNull()
            // 去重：避免同一输入框连续打字或重复事件刷屏
            if (prev != null &&
                prev.packageName == step.packageName &&
                prev.action == step.action &&
                prev.resourceId == step.resourceId &&
                prev.text == step.text &&
                step.timestampMs - prev.timestampMs < 1200L
            ) {
                return
            }
            _state.value = cur.copy(steps = cur.steps + step)
        }
    }

    /** 停止录制并将轨迹沉淀为可复用的自定义应用技能（含 `ui_batch` 复放模板）。 */
    fun stopAndSaveSkill(customTitle: String = ""): Result<PhoneAppSkill> {
        val snapshot: RecorderState
        synchronized(lock) {
            snapshot = _state.value
            _state.value = snapshot.copy(recording = false)
        }
        val steps = snapshot.steps
        if (steps.isEmpty()) {
            return Result.failure(IllegalStateException("尚未录制到其他应用的操作步骤"))
        }
        val primaryPkg = steps.groupingBy { it.packageName }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
        val primaryApp = steps.firstOrNull { it.packageName == primaryPkg }?.appLabel?.ifBlank { primaryPkg }.orEmpty()
        val finalTitle = customTitle.trim().ifBlank { snapshot.title }.ifBlank { "${primaryApp}示范流程" }
        val skillId = buildSkillId(primaryPkg, finalTitle)
        val markdown = buildSkillMarkdown(finalTitle, primaryApp, primaryPkg, steps)

        val saved = PhoneAppSkillStore.saveCustomSkill(
            id = skillId,
            name = finalTitle,
            description = "用户示范录制的「$primaryApp」自动化操作流程（共 ${steps.size} 步，可直接按 ui_batch 复放）",
            packages = steps.map { it.packageName }.distinct(),
            appNames = steps.map { it.appLabel }.filter { it.isNotBlank() }.distinct(),
            tags = listOf("recorded", "macro", "demo"),
            priority = 95,
            content = markdown,
        )
        saved.onSuccess { skill ->
            synchronized(lock) {
                _state.value = _state.value.copy(steps = emptyList(), title = "", lastSavedSkillId = skill.id)
            }
        }
        return saved
    }

    internal fun buildSkillId(primaryPkg: String, title: String): String {
        val pkgTail = primaryPkg.substringAfterLast('.').lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .ifBlank { "app" }
        val hash = (title + System.currentTimeMillis()).hashCode().toUInt().toString(16).take(6)
        return "demo-$pkgTail-$hash".take(36)
    }

    internal fun buildSkillMarkdown(
        title: String,
        primaryApp: String,
        primaryPkg: String,
        steps: List<RecordedStep>,
    ): String {
        val batchSteps = JSONArray()
        val lines = buildString {
            appendLine("## 示范操作步骤（$title）")
            appendLine()
            appendLine("- 主应用：$primaryApp (`$primaryPkg`)")
            appendLine("- 录制步数：${steps.size}（输入内容已脱敏，复放时请填入本次实际参数）")
            appendLine()
            steps.forEachIndexed { idx, s ->
                val no = idx + 1
                when (s.action) {
                    "open" -> appendLine("$no. 打开应用 **${s.appLabel}** (`${s.packageName}`)")
                    "click" -> {
                        val target = s.text.ifBlank { s.contentDesc }.ifBlank { s.resourceId.ifBlank { "坐标位置" } }
                        val ratio = if (s.ratioX != null && s.ratioY != null) {
                            String.format(Locale.US, " (比例 %.2f, %.2f)", s.ratioX, s.ratioY)
                        } else {
                            ""
                        }
                        appendLine("$no. 在「${s.appLabel}」点击 **$target**${if (s.resourceId.isNotBlank()) " (`id=${s.resourceId}`)" else ""}$ratio")
                        batchSteps.put(
                            JSONObject().apply {
                                put("type", "click")
                                if (s.text.isNotBlank()) put("text", s.text)
                                if (s.contentDesc.isNotBlank()) put("content_desc", s.contentDesc)
                                if (s.resourceId.isNotBlank()) put("resource_id", s.resourceId)
                            },
                        )
                    }
                    "input" -> {
                        val hint = s.contentDesc.ifBlank { s.resourceId.ifBlank { "当前聚焦输入框" } }
                        appendLine("$no. 在「${s.appLabel}」输入框（$hint）填入本次任务文本")
                        batchSteps.put(
                            JSONObject().apply {
                                put("type", "input")
                                put("action", "set_text")
                                if (s.resourceId.isNotBlank()) put("resource_id", s.resourceId)
                                put("text", "<替换为实际输入>")
                            },
                        )
                    }
                    "scroll" -> {
                        appendLine("$no. 在「${s.appLabel}」向下滚动查找内容")
                        batchSteps.put(
                            JSONObject().apply {
                                put("type", "gesture")
                                put("action", "scroll")
                                put("direction", "down")
                            },
                        )
                    }
                }
            }
            if (batchSteps.length() > 0) {
                appendLine()
                appendLine("## 可复放 `ui_batch` 模板")
                appendLine("```json")
                appendLine(batchSteps.toString(2))
                appendLine("```")
            }
        }
        return lines.trim()
    }
}
