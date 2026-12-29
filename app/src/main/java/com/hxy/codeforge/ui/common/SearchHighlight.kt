package com.hxy.codeforge.ui.common

/** 搜索命中片段：hit=true 的片段需要高亮。 */
data class HighlightPart(val text: String, val hit: Boolean)

private val highlightRegexMeta = Regex("""[\\^$.|?*+()\[\]{}]""")

/**
 * 按查询词切分文本并标出命中片段（大小写不敏感）。
 *
 * 规则刻意保持简单、与网页端 splitHighlightParts 语义对齐，并由单测锁住：
 * - 文本或查询为空（trim 后）时整段不命中；
 * - 命中词 = 完整查询 + 按空白拆出的非空词（去重），按长度降序拼接成正则分支；
 * - 每个词先转义正则特殊字符，`a.b` / `[x]` / `c++` 不会被当成正则元字符；
 * - 从左到右非重叠扫描，命中片段原样保留大小写，其余片段按原文拼回。
 */
internal fun splitHighlightParts(text: String, query: String): List<HighlightPart> {
    if (text.isEmpty()) return listOf(HighlightPart(text, false))
    val q = query.trim()
    if (q.isEmpty()) return listOf(HighlightPart(text, false))
    val terms = LinkedHashSet<String>()
    terms.add(q)
    q.split(Regex("\\s+")).forEach { if (it.isNotEmpty()) terms.add(it) }
    val pattern = terms.sortedByDescending { it.length }
        .joinToString("|") { term -> highlightRegexMeta.replace(term) { m -> "\\" + m.value } }
    if (pattern.isEmpty()) return listOf(HighlightPart(text, false))
    val re = Regex("($pattern)", RegexOption.IGNORE_CASE)
    val out = ArrayList<HighlightPart>()
    var last = 0
    for (m in re.findAll(text)) {
        val value = m.value
        if (value.isEmpty()) continue
        if (m.range.first > last) out.add(HighlightPart(text.substring(last, m.range.first), false))
        out.add(HighlightPart(value, true))
        last = m.range.last + 1
    }
    if (last < text.length) out.add(HighlightPart(text.substring(last), false))
    return out.ifEmpty { listOf(HighlightPart(text, false)) }
}
