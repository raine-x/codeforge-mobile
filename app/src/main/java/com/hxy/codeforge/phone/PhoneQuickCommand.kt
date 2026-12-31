package com.hxy.codeforge.phone

import org.json.JSONObject

/**
 * 一条本地可直接执行的确定性手机指令（零模型调用）。
 *
 * [tool] 为空串表示纯等待（[waitMs] 毫秒），不经过任何工具；其余为要交给
 * [PhoneToolDispatcher.dispatch] 的工具名与参数 —— 仍然走同一套总开关 / 能力开关 /
 * 黑名单 / 确认门禁，短路只省掉「内核 LLM 往返」，不绕过任何安全防线。
 */
internal data class PhoneQuickCommand(
    val tool: String,
    val args: JSONObject,
    val label: String,
    val waitMs: Long = 0L,
)

/**
 * 固定短语表：把高频、语义无歧义的手机指令解析成确定性动作。
 *
 * 只做**整句精确匹配**（去掉 @phone、礼貌前缀与句末标点后），命中即在本地执行；
 * 任何带多步语义（并 / 然后 / 给…）或不确定的句子一律返回 null 交给模型。
 */
internal object PhoneQuickCommands {

    /** 句首礼貌前缀，循环剥离（「请帮我」「麻烦先」…）。 */
    private val POLITE_PREFIXES = listOf(
        "请帮我", "帮我", "麻烦", "请", "给我", "现在", "立刻", "马上", "先", "再",
    )

    private val BACK = Regex("(?i)^(返回|后退|返回上一页|退回上一步|退回|back|go\\s*back)$")
    private val HOME = Regex("(?i)^(回桌面|回到桌面|返回桌面|桌面|主屏幕|回到主屏幕|主页|home|go\\s*home)$")
    private val RECENTS = Regex("(?i)^(打开|展开|调出)?(最近任务|多任务|后台任务|最近应用|recents|recent\\s*apps?)$")
    private val NOTIFICATIONS = Regex("(?i)^(下拉通知栏|打开通知栏|展开通知栏|通知栏|notifications?)$")
    private val SWIPE_UP = Regex("(?i)^(上滑|向上滑|向上滑动|往上滑|向上滚动|swipe\\s*up|scroll\\s*up)$")
    private val SWIPE_DOWN = Regex("(?i)^(下滑|向下滑|向下滑动|往下|往下滚|向下滚动|swipe\\s*down|scroll\\s*down)$")
    private val SWIPE_LEFT = Regex("(?i)^(左滑|向左滑|向左滑动|swipe\\s*left)$")
    private val SWIPE_RIGHT = Regex("(?i)^(右滑|向右滑|向右滑动|swipe\\s*right)$")
    private val WAIT = Regex("(?i)^(等待|等|稍等|wait)\\s*(\\d{1,3})\\s*(秒|s|sec|seconds?)$")
    private val SCREENSHOT = Regex("(?i)^(截屏|截图|截个屏|截张图|screenshot)$")
    private val OPEN_APP = Regex("(?i)^(打开|启动|切换到|切到|进入|open)\\s*(.+)$")

    /** 多步或指代不明的句子不短路：含这些连接词一律交给模型。 */
    private val MULTI_STEP_MARKERS = listOf(
        "并", "然后", "再", "，", ",", "；", ";", "和", "跟", "给", "向", "对", "之后", "接着",
    )
    private val GENERIC_APP_NAMES = setOf("应用", "app", "这个", "它", "这里", "当前应用", "这个应用", "软件")

    /** 系统级入口不是应用名：这些说法交给上面的全局动作，避免 app_manage 去启动一个不存在的应用。 */
    private val SYSTEM_TARGETS = setOf("最近任务", "多任务", "后台任务", "通知栏", "桌面", "主屏幕", "主页", "快捷设置", "电源菜单")

    fun parse(raw: String): PhoneQuickCommand? {
        val s = normalize(raw)
        if (s.isEmpty()) return null
        fun global(action: String, label: String) = PhoneQuickCommand(
            tool = "ui_global_action",
            args = JSONObject().put("action", action),
            label = label,
        )
        return when {
            NOTIFICATIONS.matches(s) -> global("notifications", s)
            BACK.matches(s) -> global("back", s)
            HOME.matches(s) -> global("home", s)
            RECENTS.matches(s) -> global("recents", s)
            SWIPE_UP.matches(s) -> swipe("up", s)
            SWIPE_DOWN.matches(s) -> swipe("down", s)
            SWIPE_LEFT.matches(s) -> swipe("left", s)
            SWIPE_RIGHT.matches(s) -> swipe("right", s)
            SCREENSHOT.matches(s) -> PhoneQuickCommand("screenshot", JSONObject(), s)
            WAIT.matches(s) -> {
                val sec = WAIT.find(s)?.groupValues?.getOrNull(2)?.toIntOrNull() ?: return null
                PhoneQuickCommand("", JSONObject(), s, waitMs = (sec * 1000L).coerceIn(500L, 30_000L))
            }
            else -> openApp(s)
        }
    }

    private fun swipe(direction: String, label: String) = PhoneQuickCommand(
        tool = "ui_gesture",
        args = JSONObject().put("action", "swipe").put("direction", direction),
        label = label,
    )

    private fun openApp(s: String): PhoneQuickCommand? {
        val m = OPEN_APP.find(s) ?: return null
        var name = m.groupValues[2].trim()
        // 「打开应用 微信」「open app WeChat」这类冗余词
        name = name.replace(Regex("(?i)^(应用|app)\\s*"), "").trim()
        if (name.isEmpty() || name.length > 24) return null
        if (name.lowercase() in GENERIC_APP_NAMES) return null
        if (name in SYSTEM_TARGETS) return null
        if (MULTI_STEP_MARKERS.any { name.contains(it) }) return null
        return PhoneQuickCommand(
            tool = "app_manage",
            args = JSONObject().put("action", "launch").put("app_name", name),
            label = s,
        )
    }

    /** 去掉 @phone、礼貌前缀、空白与标点后的整句（纯函数）。 */
    internal fun normalize(raw: String): String {
        var s = raw.replace(Regex("(?i)@phone\\b"), " ").trim()
        var changed = true
        while (changed) {
            changed = false
            val t = s.trimStart()
            for (p in POLITE_PREFIXES) {
                if (t.startsWith(p) && t.length > p.length) {
                    s = t.removePrefix(p)
                    changed = true
                    break
                }
            }
        }
        return s
            .trim()
            .trimEnd('。', '！', '!', '.', ',', '，', '、', '~', '；', ';', '?', '？', ' ', '　')
            .trim()
    }
}
