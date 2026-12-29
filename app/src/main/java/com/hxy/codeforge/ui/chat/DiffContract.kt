package com.hxy.codeforge.ui.chat

/**
 * 跨端显示契约（Android 侧 diff 行分类唯一实现）。
 *
 * 与网页端 `web/dist/display-contract.js` 共用同一份夹具
 * `app/src/test/resources/display-parity.json` 的 `diff` 段：
 * 行首前缀归类与双列行号推进两端必须一致，改一处就要同步另一处。
 * 纯 Kotlin、不依赖 Android / Compose，供纯 JVM 单测直接调用。
 */
data class DiffRow(
    val kind: String,
    val line: String,
    val before: Int? = null,
    val after: Int? = null,
)

data class DiffRows(
    val rows: List<DiffRow>,
    val remaining: Int,
)

object DiffContract {

    val KINDS = listOf("add", "del", "context", "hunk", "file")

    /** 语义色角色：UI 层按角色映射主题色，与网页端 `.wb-diff` 的类名配色对齐。 */
    val COLOR_ROLES = linkedMapOf(
        "add" to "success",
        "del" to "error",
        "context" to "default",
        "hunk" to "muted",
        "file" to "muted",
    )

    private val HUNK_REGEX = Regex("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@")
    private val FILE_HEADER_REGEX = Regex("^(?:---|\\+\\+\\+)\\s")

    fun colorRole(kind: String): String = COLOR_ROLES[kind] ?: "default"

    /**
     * 把 unified diff 文本切成带 kind 与双列行号的行。
     *
     * 规则（与夹具 diff 段及网页端 diffRows 一致）：
     * - `@@ -a,b +c,d @@` 为 hunk 头：重置双列起点为 a / c，本身无行号；
     * - 首个 hunk 之前的一切、`diff ` 元信息、`\` 无换行标记、`--- ` / `+++ ` 文件头按 file 处理，不推进行号；
     * - `+` 新增只推进新侧、`-` 删除只推进旧侧、空格上下文两侧都推进；其余（含空行）按上下文处理；
     * - CRLF 归一为 LF，只丢弃末尾换行带来的一个空元素，超长行不截断。
     */
    fun diffRows(diff: String?, limit: Int = 2000): DiffRows {
        val text = (diff ?: "").replace("\r\n", "\n")
        if (text.isEmpty()) return DiffRows(emptyList(), 0)
        val lines = text.split("\n").toMutableList()
        if (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.size - 1)

        val cap = limit.coerceAtLeast(0)
        var before: Int? = null
        var after: Int? = null
        val rows = ArrayList<DiffRow>(minOf(lines.size, cap))
        for (line in lines.take(cap)) {
            val hunk = HUNK_REGEX.find(line)
            if (hunk != null) {
                before = hunk.groupValues[1].toIntOrNull() ?: 0
                after = hunk.groupValues[2].toIntOrNull() ?: 0
                rows.add(DiffRow("hunk", line))
                continue
            }
            val isMeta = line.startsWith("diff ") || line.startsWith("\\") || FILE_HEADER_REGEX.containsMatchIn(line)
            val curBefore = before
            val curAfter = after
            if (curBefore == null || curAfter == null || isMeta) {
                rows.add(DiffRow("file", line))
                continue
            }
            when {
                line.startsWith("+") -> {
                    rows.add(DiffRow("add", line, null, curAfter))
                    after = curAfter + 1
                }
                line.startsWith("-") -> {
                    rows.add(DiffRow("del", line, curBefore, null))
                    before = curBefore + 1
                }
                else -> {
                    rows.add(DiffRow("context", line, curBefore, curAfter))
                    before = curBefore + 1
                    after = curAfter + 1
                }
            }
        }
        return DiffRows(rows, maxOf(0, lines.size - cap))
    }
}
