package com.hxy.codeforge.ui.browser

import java.io.File

/**
 * 右栏地址栏 / 浏览器围栏的地址解析（纯函数，可 JVM 单测）。
 *
 * 判定顺序：
 * 1. http(s):// → 远程网址；
 * 2. file:// → 本地文件；
 * 3. 绝对路径（/ 或盘符）→ 本地文件；
 * 4. 工作区里真实存在的相对路径文件 → 本地文件；
 * 5. 带路径分隔符（demo/index.html）或 ./ ../ 开头 → 本地文件（相对路径按工作区根拼绝对路径）；
 * 6. 裸域名（baidu.com / www.baidu.com / example.com/a?b=1）→ 自动补 https://（本机环回补 http://）；
 * 7. 其他（如「百度」这类纯文本）→ null，由调用方提示输入完整网址或本地路径。
 */
internal fun parseBrowserAddress(raw: String, workspaceRoot: String = ""): BrowserTarget? {
    val s = raw.trim()
    if (s.isEmpty()) return null
    if (s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)) {
        return BrowserTarget.Url(title = "", url = s)
    }
    if (s.startsWith("file://", ignoreCase = true)) {
        val p = s.substring("file://".length)
        // file:///C:/x 与 file:///sdcard/x：盘符前只去掉一位斜杠
        val path = if (p.length > 2 && p[0] == '/' && p[2] == ':') p.substring(1) else p
        return BrowserTarget.File(title = fileTitle(path), path = path)
    }
    if (s.startsWith("/") || Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(s)) {
        return BrowserTarget.File(title = fileTitle(s), path = s)
    }
    val noSpace = s.none { it.isWhitespace() }
    if (noSpace && workspaceRoot.isNotBlank() && !s.startsWith(".")) {
        val candidate = File(workspaceRoot.trimEnd('/', '\\'), s)
        if (candidate.isFile) {
            return BrowserTarget.File(title = candidate.name, path = candidate.absolutePath)
        }
    }
    val hostPart = s.substringBefore('/').substringBefore('?').substringBefore('#')
    val hostLike = hostPart.isNotEmpty() && hostPart.contains('.') &&
        hostPart.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == ':' } &&
        !s.startsWith(".")
    if (hostLike) {
        val scheme = if (hostPart.startsWith("127.0.0.1") || hostPart.startsWith("localhost")) "http://" else "https://"
        return BrowserTarget.Url(title = "", url = scheme + s)
    }
    if (s.contains('/') || s.contains('\\') || s.startsWith(".")) {
        val root = workspaceRoot.trimEnd('/', '\\')
        val path = if (root.isBlank() || s.startsWith(".")) s else "$root/$s"
        return BrowserTarget.File(title = fileTitle(path), path = path)
    }
    return null
}

private fun fileTitle(path: String): String =
    path.substringAfterLast('/').substringAfterLast('\\')
