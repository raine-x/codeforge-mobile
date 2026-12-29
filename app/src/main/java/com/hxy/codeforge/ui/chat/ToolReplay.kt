package com.hxy.codeforge.ui.chat

/**
 * 历史工具卡的 diff 回放：从工具入参 JSON 里取出**文件路径**。
 *
 * 为什么需要它：内核 `/api/diff` 的查询维度是「会话 + 路径」（API.md 2.5），
 * **没有 call_id 维度** —— 壳侧此前按 call_id 请求必然 400。
 * 历史工具卡本身只带路径（工具入参里），diff 文本不随历史持久化，
 * 所以必须先从入参取到路径，再去内核取 diff，最后把 diff 填回卡片。
 *
 * 纯 Kotlin 实现（不依赖 org.json），便于纯 JVM 单测覆盖。
 */
internal fun toolInputPath(input: String?): String {
    val raw = input?.trim().orEmpty()
    if (raw.isEmpty()) return ""
    for (key in PATH_KEYS) {
        val v = jsonStringValue(raw, key)
        if (v.isNotEmpty()) return v
    }
    return ""
}

/** 工具入参里表示「目标文件」的键（按优先级）。 */
private val PATH_KEYS = listOf("path", "file_path", "target_file", "filePath")

/**
 * 取 `"key": "value"` 里的字符串值（单遍正则，不做完整的 JSON 解析）。
 *
 * 只需覆盖工具入参这种**扁平**结构：路径值里不会嵌套对象。
 */
private fun jsonStringValue(json: String, key: String): String {
    val m = Regex(""""$key"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(json) ?: return ""
    return unescapeJsonString(m.groupValues[1])
}

/**
 * JSON 字符串反转义：单遍扫描，不能链式 replace ——
 * `"C:\\new"` 里的 `\\n` 会被拆成反斜杠加换行。
 */
private fun unescapeJsonString(s: String): String {
    val sb = StringBuilder(s.length)
    var i = 0
    while (i < s.length) {
        val c = s[i]
        if (c != '\\' || i + 1 >= s.length) {
            sb.append(c)
            i++
            continue
        }
        when (val esc = s[i + 1]) {
            '"' -> { sb.append('"'); i += 2 }
            '\\' -> { sb.append('\\'); i += 2 }
            '/' -> { sb.append('/'); i += 2 }
            'b' -> { sb.append('\b'); i += 2 }
            'f' -> { sb.append('\u000C'); i += 2 }
            'n' -> { sb.append('\n'); i += 2 }
            'r' -> { sb.append('\r'); i += 2 }
            't' -> { sb.append('\t'); i += 2 }
            'u' -> {
                val hex = s.substring(i + 2, minOf(i + 6, s.length))
                val code = hex.toIntOrNull(16)
                if (hex.length == 4 && code != null) {
                    sb.append(code.toChar())
                    i += 6
                } else {
                    sb.append(c)
                    i++
                }
            }
            else -> { sb.append(c); i++ }
        }
    }
    return sb.toString()
}
