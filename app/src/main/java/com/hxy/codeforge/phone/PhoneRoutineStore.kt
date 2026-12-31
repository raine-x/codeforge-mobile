package com.hxy.codeforge.phone

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 一条可回放的「目标 → 动作序列」经验模板（本地结构化存储，不依赖任何模型）。 */
internal data class PhoneRoutine(
    val goalKey: String,
    val goalText: String,
    val packageName: String,
    val appLabel: String,
    /** 回放前先执行的应用启动步骤（app_manage 参数）。 */
    val prelude: List<JSONObject>,
    /** 可直接交给 ui_batch 的步骤（最多 10 步）。 */
    val steps: List<JSONObject>,
    val successCount: Int,
    val promoted: Boolean,
    /** 连续回放失败次数；达到 [ROUTINE_DEMOTE_AFTER_FAILS] 即降级回未晋升。 */
    val replayFailCount: Int = 0,
    /** 累计回放次数。 */
    val replayCount: Int = 0,
    /** 累计回放成功次数。 */
    val replayOkCount: Int = 0,
    val updatedAtMs: Long,
)

/** 同一目标成功达到该次数后才允许自动回放。 */
internal const val ROUTINE_PROMOTE_AFTER = 2

/**
 * 目标文本相似度阈值（字符二元组 Jaccard），低于它不认为是同一目标。
 *
 * 0.6：短中文目标里多一个字（「并」）约 0.73，同应用不同子目标（「点搜索」对「点发现」）约 0.5，
 * 误命中还有 ui_batch 的 wait_for_text / stay_in_package 锚点兜底，锚点不符即中止并回落给模型。
 */
internal const val ROUTINE_MATCH_THRESHOLD = 0.6

/** ui_batch 一次最多 10 步，超出的轨迹不做模板。 */
internal const val ROUTINE_MAX_STEPS = 10

/** 连续回放失败达到该次数即降级：模板不再自动回放，需要重新成功两次才会再次晋升。 */
internal const val ROUTINE_DEMOTE_AFTER_FAILS = 2

private const val ROUTINE_MAX_COUNT = 60

/**
 * 目标同义/口头语归一表（按顺序替换，纯数据）：让「打开设置并进入 WLAN」「去设置里打开WLAN」
 * 「启动设置，再打开WLAN」归到同一个匹配键，提高模板命中率；只影响内部键，不改界面原文。
 */
private val GOAL_SYNONYM_RULES = listOf(
    "系统设置" to "设置",
    "设置页" to "设置",
    "设置界面" to "设置",
    "无线局域网" to "wlan",
    "无线网" to "wlan",
    "wifi" to "wlan",
    "切换到" to "打开",
    "切到" to "打开",
    "启动" to "打开",
    "开启" to "打开",
    "进入" to "打开",
    "点开" to "打开",
    "去" to "打开",
    "返回" to "回到",
    // 口头连接词/语气词不进匹配键
    "并且" to "",
    "然后" to "",
    "接着" to "",
    "并" to "",
    "再" to "",
    "的" to "",
    "里" to "",
    "一下" to "",
    "把" to "",
)

/** 归一化目标文本：去 @phone、礼貌前缀、标点与空白 → 只留字母数字与中日韩字符 → 同义归一（纯函数）。 */
internal fun normalizeGoal(raw: String): String {
    val s = PhoneQuickCommands.normalize(raw).lowercase()
    var key = buildString { for (c in s) if (c.isLetterOrDigit()) append(c) }
    for ((from, to) in GOAL_SYNONYM_RULES) key = key.replace(from, to)
    return key
}

/** 字符二元组 Jaccard 相似度（纯函数，无模型、无分词依赖）。 */
internal fun goalSimilarity(a: String, b: String): Double {
    if (a == b) return 1.0
    if (a.length < 2 || b.length < 2) return 0.0
    fun grams(s: String): Set<String> = (0 until s.length - 1).map { s.substring(it, it + 2) }.toSet()
    val ga = grams(a)
    val gb = grams(b)
    val inter = ga.count { it in gb }
    val union = ga.size + gb.size - inter
    return if (union == 0) 0.0 else inter.toDouble() / union
}

/** 在已晋升模板里找与目标最相近的一条（纯函数）。 */
internal fun findRoutine(list: List<PhoneRoutine>, goalText: String): PhoneRoutine? {
    val key = normalizeGoal(goalText)
    if (key.isEmpty()) return null
    return list.asSequence()
        .filter { it.promoted }
        .map { it to goalSimilarity(it.goalKey, key) }
        .filter { it.second >= ROUTINE_MATCH_THRESHOLD }
        .maxByOrNull { it.second }
        ?.first
}

/** 记一次成功：同目标累加次数并刷新步骤，达到阈值即晋升；超量时先淘汰最旧的未晋升条目（纯函数）。 */
internal fun mergeRoutine(list: MutableList<PhoneRoutine>, candidate: PhoneRoutine): PhoneRoutine {
    val idx = list.indexOfFirst { it.goalKey == candidate.goalKey }
    val merged = if (idx >= 0) {
        val old = list.removeAt(idx)
        val count = old.successCount + 1
        candidate.copy(
            successCount = count,
            promoted = count >= ROUTINE_PROMOTE_AFTER,
            replayFailCount = 0,
            replayCount = old.replayCount,
            replayOkCount = old.replayOkCount,
        )
    } else {
        candidate.copy(successCount = 1, promoted = false)
    }
    list.add(0, merged)
    while (list.size > ROUTINE_MAX_COUNT) {
        val victim = list.indexOfLast { !it.promoted }.takeIf { it >= 0 } ?: list.lastIndex
        list.removeAt(victim)
    }
    return merged
}

/**
 * 记一次回放结果（纯函数）：成功清零连续失败计数；连续失败达到上限即降级——
 * 撤销晋升并清零成功次数，需要重新成功两次才会再次被回放（经验质检，防止坏模板反复误触发）。
 */
internal fun markRoutineReplay(list: MutableList<PhoneRoutine>, goalKey: String, ok: Boolean): PhoneRoutine? {
    val i = list.indexOfFirst { it.goalKey == goalKey }
    if (i < 0) return null
    val old = list.removeAt(i)
    val nowMs = System.currentTimeMillis()
    val updated = if (ok) {
        old.copy(
            replayCount = old.replayCount + 1,
            replayOkCount = old.replayOkCount + 1,
            replayFailCount = 0,
            updatedAtMs = nowMs,
        )
    } else {
        val fails = old.replayFailCount + 1
        val demoted = fails >= ROUTINE_DEMOTE_AFTER_FAILS
        old.copy(
            replayCount = old.replayCount + 1,
            replayFailCount = fails,
            promoted = if (demoted) false else old.promoted,
            successCount = if (demoted) 0 else old.successCount,
            updatedAtMs = nowMs,
        )
    }
    list.add(0, updated)
    return updated
}

internal fun routineToJson(r: PhoneRoutine): JSONObject = JSONObject().apply {
    put("goal_key", r.goalKey)
    put("goal_text", r.goalText)
    put("package_name", r.packageName)
    put("app_label", r.appLabel)
    put("prelude", JSONArray().apply { r.prelude.forEach { put(it) } })
    put("steps", JSONArray().apply { r.steps.forEach { put(it) } })
    put("success_count", r.successCount)
    put("promoted", r.promoted)
    put("replay_fail_count", r.replayFailCount)
    put("replay_count", r.replayCount)
    put("replay_ok_count", r.replayOkCount)
    put("updated_at_ms", r.updatedAtMs)
}

internal fun routineFromJson(o: JSONObject): PhoneRoutine? {
    val key = o.optString("goal_key").trim()
    val stepsArr = o.optJSONArray("steps") ?: return null
    if (key.isEmpty() || stepsArr.length() == 0) return null
    val steps = (0 until stepsArr.length()).mapNotNull { stepsArr.optJSONObject(it) }
    if (steps.size != stepsArr.length()) return null
    val preludeArr = o.optJSONArray("prelude")
    val prelude = if (preludeArr == null) emptyList() else (0 until preludeArr.length()).mapNotNull { preludeArr.optJSONObject(it) }
    return PhoneRoutine(
        goalKey = key,
        goalText = o.optString("goal_text"),
        packageName = o.optString("package_name"),
        appLabel = o.optString("app_label"),
        prelude = prelude,
        steps = steps,
        successCount = o.optInt("success_count", 0),
        promoted = o.optBoolean("promoted", false),
        replayFailCount = o.optInt("replay_fail_count", 0),
        replayCount = o.optInt("replay_count", 0),
        replayOkCount = o.optInt("replay_ok_count", 0),
        updatedAtMs = o.optLong("updated_at_ms", 0L),
    )
}

/** 可回放标签：快照引用（n12）、纯坐标、密码占位都不能跨屏复用。 */
private fun isSemanticLabel(v: String): Boolean {
    if (v.isBlank() || v.length > 40) return false
    if (v.matches(Regex("^n\\d+$"))) return false
    if (v.startsWith("(") && v.endsWith(")")) return false
    if (v.contains("密码已隐藏")) return false
    return true
}

private fun clickStep(args: JSONObject, payload: JSONObject): JSONObject? {
    val text = args.optString("text").trim()
    val desc = args.optString("content_desc").trim()
    val resId = args.optString("resource_id").trim()
    val fallback = payload.optString("target").trim().takeIf { isSemanticLabel(it) }.orEmpty()
    val step = JSONObject().put("type", "click")
    val action = args.optString("action", "click").lowercase().trim()
    if (action.isNotBlank() && action != "click") step.put("action", action)
    val wait: String
    when {
        text.isNotEmpty() -> { step.put("text", text); wait = text }
        desc.isNotEmpty() -> { step.put("content_desc", desc); wait = desc }
        resId.isNotEmpty() -> { step.put("resource_id", resId); wait = "" }
        fallback.isNotEmpty() -> { step.put("text", fallback); wait = fallback }
        else -> return null
    }
    if (wait.isNotEmpty()) step.put("wait_for_text", wait)
    return step
}

private fun gestureStep(args: JSONObject): JSONObject? {
    val action = args.optString("action", "swipe").lowercase().trim()
    val direction = args.optString("direction").lowercase().trim()
    if (action !in setOf("swipe", "scroll", "drag")) return null
    if (direction !in setOf("up", "down", "left", "right")) return null
    return JSONObject().put("type", "gesture").put("action", action).put("direction", direction)
}

private fun flattenBatch(args: JSONObject): List<JSONObject>? {
    val arr = args.optJSONArray("steps") ?: return null
    val out = ArrayList<JSONObject>()
    for (i in 0 until arr.length()) {
        val s = arr.optJSONObject(i) ?: return null
        when (s.optString("type", "click").lowercase().trim()) {
            "click" -> out += clickStep(s, JSONObject()) ?: return null
            "gesture" -> out += gestureStep(s) ?: return null
            "global_action" -> {
                val a = s.optString("action").trim()
                if (a.isEmpty()) return null
                out += JSONObject().put("type", "global_action").put("action", a)
            }
            "wait" -> out += JSONObject().put("type", "wait").put("duration_ms", s.optLong("duration_ms", 400L).coerceIn(60L, 5_000L))
            // input 等带用户输入内容的步骤不落盘，整条轨迹即视为不可回放
            else -> return null
        }
    }
    return out.takeIf { it.isNotEmpty() }
}

/**
 * 把一次成功的工具调用转成可回放的 ui_batch 步骤（纯函数）。
 *
 * 返回 null = 这次调用不可回放（ui_input 输入内容不落盘、只有快照 ref / 坐标的点击、
 * scroll_to / pinch / seek 等），调用方据此放弃整条轨迹，绝不生成「缺步」的模板。
 */
internal fun buildRoutineSteps(toolName: String, args: JSONObject, payload: JSONObject): List<JSONObject>? =
    when (toolName) {
        "ui_click" -> clickStep(args, payload)?.let { listOf(it) }
        "ui_gesture" -> gestureStep(args)?.let { listOf(it) }
        "ui_global_action" -> args.optString("action").trim().takeIf { it.isNotEmpty() }
            ?.let { listOf(JSONObject().put("type", "global_action").put("action", it)) }
        "ui_batch" -> flattenBatch(args)
        else -> null
    }

/** 应用启动/切换转成回放前导步骤（纯函数）；其它 app_manage 动作返回 null。 */
internal fun buildRoutinePrelude(toolName: String, args: JSONObject, payload: JSONObject): JSONObject? {
    if (toolName != "app_manage") return null
    val action = args.optString("action").lowercase().trim()
    if (action != "launch" && action != "switch") return null
    val name = args.optString("app_name").trim().ifBlank { payload.optString("target_name").trim() }
    val pkg = args.optString("package_name").trim().ifBlank { payload.optString("target_package").trim() }
    if (name.isEmpty() && pkg.isEmpty()) return null
    return JSONObject().put("action", "launch").put("app_name", name).put("package_name", pkg)
}

/** 经验模板本地存储：`filesDir/phone_control/routines.json`，读写开销可忽略。 */
internal object PhoneRoutineStore {

    private val lock = Any()
    private var file: File? = null
    private val routines = mutableListOf<PhoneRoutine>()

    private val _items = MutableStateFlow<List<PhoneRoutine>>(emptyList())

    /** 供设置页展示已沉淀的经验模板（按更新时间倒序）。 */
    val items: StateFlow<List<PhoneRoutine>> = _items.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            val dir = File(context.applicationContext.filesDir, "phone_control").apply { mkdirs() }
            file = File(dir, "routines.json")
            loadLocked()
        }
    }

    fun all(): List<PhoneRoutine> = synchronized(lock) { routines.toList() }

    fun find(goalText: String): PhoneRoutine? = synchronized(lock) { findRoutine(routines, goalText) }

    /** 记一次成功轨迹；步骤少于 2 步或目标为空不建模板。返回合并后的条目。 */
    fun record(
        goalText: String,
        packageName: String,
        appLabel: String,
        prelude: List<JSONObject>,
        steps: List<JSONObject>,
    ): PhoneRoutine? = synchronized(lock) {
        val key = normalizeGoal(goalText)
        if (key.isEmpty() || steps.size < 2 || steps.size > ROUTINE_MAX_STEPS) return null
        val merged = mergeRoutine(
            routines,
            PhoneRoutine(
                goalKey = key,
                goalText = goalText.trim().take(80),
                packageName = packageName,
                appLabel = appLabel,
                prelude = prelude.take(3),
                steps = steps,
                successCount = 0,
                promoted = false,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
        saveLocked()
        _items.value = routines.toList()
        merged
    }

    /** 记录一次回放结果：回放成功不计入「成功次数」（避免自我强化），连续失败会降级模板。 */
    fun markReplay(goalKey: String, ok: Boolean) {
        synchronized(lock) {
            if (markRoutineReplay(routines, goalKey, ok) != null) {
                saveLocked()
                _items.value = routines.toList()
            }
        }
    }

    /** 删除一条已沉淀模板；返回是否真的删掉。 */
    fun delete(goalKey: String): Boolean = synchronized(lock) {
        val removed = routines.removeAll { it.goalKey == goalKey }
        if (removed) {
            saveLocked()
            _items.value = routines.toList()
        }
        removed
    }

    fun clearAll() {
        synchronized(lock) {
            routines.clear()
            saveLocked()
            _items.value = emptyList()
        }
    }

    private fun loadLocked() {
        routines.clear()
        val f = file ?: return
        if (!f.isFile) return
        runCatching {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { routineFromJson(it) }?.let { routines.add(it) }
            }
        }
        _items.value = routines.toList()
    }

    private fun saveLocked() {
        val f = file ?: return
        runCatching {
            val arr = JSONArray()
            routines.forEach { arr.put(routineToJson(it)) }
            f.writeText(arr.toString())
        }
    }
}
