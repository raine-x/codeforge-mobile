package com.hxy.codeforge.ui.chat

/**
 * 跨端显示契约（Android 侧唯一实现）。
 *
 * 与网页端 CodeForge-GO 的 `web/dist/display-contract.js` 共用同一份夹具
 * `app/src/test/resources/display-parity.json`：链接协议判定、围栏语言别名、
 * 后台任务输出尾部截断这三件事两端必须一致，改一处就要同步另一处。
 *
 * 为什么不放在 UI 层：这个文件被纯 JVM 单测直接跑，必须不依赖 Android / Compose。
 */
object DisplayContract {

    /**
     * 基础白名单协议：两端共用的常规协议。
     * 网页端只认这一份（浏览器没有对应的系统深链处理器），APP 侧在此之上额外放行自定义协议。
     */
    val LINK_BASE_SCHEMES = listOf("http", "https", "mailto", "tel", "sms", "ftp")

    /**
     * 黑名单协议：挂上链接等于把模型输出变成可执行入口（javascript: / data: 之类）。
     */
    val LINK_BLOCKED_SCHEMES = listOf(
        "javascript", "data", "vbscript", "blob", "about", "content", "intent", "android-app",
    )

    /** 围栏语言别名：同一张词表两端共用，各端按自身能力落地渲染。 */
    val FENCE_KINDS = linkedMapOf(
        "image" to listOf("image", "img", "图片"),
        "video" to listOf("video", "视频"),
        "audio" to listOf("audio", "音频"),
        "html" to listOf("html", "htm"),
        "svg" to listOf("svg", "xml"),
    )

    /** 后台任务输出尾部：内核只留 128KiB，界面再截一次，两端参数必须一致。 */
    const val TASK_TAIL_LINES = 40
    const val TASK_TAIL_CHARS = 4000

    private val SCHEME_REGEX = Regex("^([a-z][a-z0-9+.-]*):", RegexOption.IGNORE_CASE)

    private val LINE_BREAK = Regex("\\r?\\n")

    /**
     * 这个地址能不能挂成可点链接。
     *
     * 判定顺序：空串或没有协议前缀（相对路径）→ 不挂；命中黑名单 → 不挂；其余一律挂。
     * APP 侧放行基础白名单之外的自定义协议（amapuri:// 等），因为手机操控深链要交给
     * 系统应用接住，拦死会让深链能力失效；网页端没有这个能力，所以那边只认白名单。
     */
    fun isLinkable(url: String): Boolean {
        val raw = url.trim()
        if (raw.isEmpty()) return false
        val match = SCHEME_REGEX.find(raw) ?: return false
        val scheme = match.groupValues[1].lowercase()
        // 单字符「协议」是 Windows 盘符（C:\x\y.txt），不是协议 —— 不挂链接，
        // 否则聊天里一句路径就变成一个点不开的链接。
        if (scheme.length < 2) return false
        if (scheme in LINK_BLOCKED_SCHEMES) return false
        return true
    }

    /**
     * 围栏语言 → 渲染类别（image / video / audio / html / svg），查不到返回空串。
     * 大小写与首尾空白不敏感：模型写的 ```Image 与 ``` IMAGE 应落到同一类。
     */
    fun fenceKind(lang: String): String {
        val key = lang.trim().lowercase()
        if (key.isEmpty()) return ""
        FENCE_KINDS.forEach { (kind, aliases) ->
            if (aliases.contains(key)) return kind
        }
        return ""
    }

    /**
     * 后台任务输出尾部：先按字符截到 4000；截断点落在行中间时丢掉那半行，
     * 保证展示的仍是完整行的尾部；再取最后 40 行。
     * 与网页端 taskTail 等价 —— 此前 APP 侧会留下半行，两端口径不同。
     */
    fun taskTail(output: String): String {
        if (output.isEmpty()) return ""
        var out = output
        if (output.length > TASK_TAIL_CHARS) {
            val from = output.length - TASK_TAIL_CHARS
            out = output.substring(from)
            if (output[from - 1] != '\n') {
                val nl = out.indexOf('\n')
                if (nl >= 0) out = out.substring(nl + 1)
            }
        }
        val lines = out.split(LINE_BREAK)
        if (lines.size > TASK_TAIL_LINES) {
            out = lines.subList(lines.size - TASK_TAIL_LINES, lines.size).joinToString("\n")
        }
        return out
    }
}
