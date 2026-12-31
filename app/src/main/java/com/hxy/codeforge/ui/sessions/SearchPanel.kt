package com.hxy.codeforge.ui.sessions

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hxy.codeforge.core.KernelApi
import com.hxy.codeforge.ui.ChatViewModel
import com.hxy.codeforge.ui.common.Glyph
import com.hxy.codeforge.ui.common.GlyphIcon
import com.hxy.codeforge.ui.common.noRippleClickable
import com.hxy.codeforge.ui.common.splitHighlightParts
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.common.trf
import com.hxy.codeforge.ui.theme.Clay
import com.hxy.codeforge.ui.theme.SerifDisplay
import kotlinx.coroutines.delay

/**
 * 侧栏「搜索」入口：会话标题与对话内容联合搜索。
 *
 * 为什么合并成一份结果：以前侧栏搜索框只按会话标题过滤，历史对话正文还要另点一次内核全局搜索；
 * 两处输入、两份结果，找一句话得先确认自己搜的是标题还是正文。现在一个入口、一次输入：
 * 本地已加载会话标题命中 + 内核 /api/search（session / message / project / file / skill / memory）
 * 经 [buildJointSearch] 去重合并成「会话 / 对话内容 / 其他」三段。
 */
@Composable
fun GlobalSearchPanel(
    vm: ChatViewModel,
    onClose: () -> Unit,
    onSelectSession: (String) -> Unit,
    onSelectProject: (String) -> Unit,
    onOpenFiles: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var kernelHits by remember { mutableStateOf<List<JointSearchHit>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var kernelTotal by remember { mutableStateOf(0) }
    var truncated by remember { mutableStateOf(false) }

    val q = query.trim()

    // 输入防抖：连续打字只对最后一次查询打 /api/search，避免每敲一个字发一次请求。
    // 注意：防抖/内核未就绪/报错期间不能把本地会话标题命中藏掉——那是「搜索会话」原本就有的能力。
    LaunchedEffect(q) {
        error = null
        if (q.isEmpty()) {
            kernelHits = emptyList()
            loading = false
            kernelTotal = 0
            truncated = false
            return@LaunchedEffect
        }
        // 先清掉上一关键词的内核命中：防抖/请求期间旧消息错配到新查询词下、高亮错位
        kernelHits = emptyList()
        kernelTotal = 0
        truncated = false
        loading = true
        delay(300)
        val api = KernelApi.latest()
        if (api == null) {
            loading = false
            error = tr("内核未就绪")
            kernelHits = emptyList()
            kernelTotal = 0
            truncated = false
            return@LaunchedEffect
        }
        when (val r = api.search(q, limit = 60)) {
            is KernelApi.ApiResult.Ok -> {
                loading = false
                error = null
                kernelHits = r.value.results.map { it.toJointSearchHit() }
                kernelTotal = r.value.total
                truncated = r.value.truncated
            }
            is KernelApi.ApiResult.Err -> {
                loading = false
                error = r.message
                kernelHits = emptyList()
                kernelTotal = 0
                truncated = false
            }
        }
    }

    val result = remember(q, state.sessions, kernelHits) {
        buildJointSearch(state.sessions, q, kernelHits)
    }

    // 选中壁纸时 background 会被 Theme 设为 Transparent；面板是全屏叠加层，必须实底防透字
    val panelBg = MaterialTheme.colorScheme.background.let {
        if (it.alpha < 1f) MaterialTheme.colorScheme.surface.copy(alpha = 1f) else it
    }

    fun openHit(hit: JointSearchHit) {
        when (hit.kind) {
            "session" -> hit.sessionId.ifBlank { hit.id }.takeIf { it.isNotBlank() }?.let(onSelectSession)
            "message" -> hit.sessionId.takeIf { it.isNotBlank() }?.let(onSelectSession)
            "project" -> if (hit.workspace.isNotBlank()) {
                onSelectProject(hit.workspace)
            } else {
                hit.sessionId.takeIf { it.isNotBlank() }?.let(onSelectSession)
            }
            "file" -> onOpenFiles()
            "skill", "memory" -> onOpenSettings()
            else -> hit.sessionId.takeIf { it.isNotBlank() }?.let(onSelectSession)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(panelBg)
            // 吞掉空白处点击，避免穿透到底层侧栏/聊天页触发误点
            .noRippleClickable {},
    ) {
        // 顶栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .noRippleClickable(onClick = onClose),
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(
                    glyph = Glyph.Back,
                    size = 18.dp,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 4.dp),
            ) {
                Text(
                    text = tr("搜索"),
                    style = SerifDisplay.copy(fontSize = 19.sp),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = tr("会话与对话内容"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            placeholder = { Text(tr("搜索会话标题与对话内容…")) },
            textStyle = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 16.dp),
        ) {
            when {
                q.isEmpty() -> item(key = "__hint__") {
                    Text(
                        text = tr("输入关键词搜索会话标题与对话内容"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 20.dp),
                    )
                }
                result.isEmpty -> {
                    if (loading) {
                        item(key = "__loading__") {
                            Row(
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(12.dp),
                                    strokeWidth = 1.6.dp,
                                    color = Clay,
                                )
                                Text(
                                    text = tr("正在搜索…"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    } else if (error != null) {
                        item(key = "__error__") {
                            Text(
                                text = trf("搜索失败：{0}", error ?: ""),
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFD25757),
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                            )
                        }
                    } else {
                        item(key = "__empty__") {
                            Text(
                                text = trf("未找到与「{0}」匹配的内容", q),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                            )
                        }
                    }
                }
                else -> {
                    item(key = "__summary__") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (truncated) {
                                    trf("显示 {0} / 共 {1} 条", result.total, maxOf(kernelTotal, result.total))
                                } else {
                                    trf("共 {0} 条", result.total)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (loading) {
                                Spacer(Modifier.width(8.dp))
                                CircularProgressIndicator(
                                    modifier = Modifier.size(11.dp),
                                    strokeWidth = 1.5.dp,
                                    color = Clay,
                                )
                            } else if (error != null) {
                                Spacer(Modifier.weight(1f))
                                Text(
                                    text = trf("搜索失败：{0}", error ?: ""),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFD25757),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    if (result.sessions.isNotEmpty()) {
                        item(key = "__sec_sessions__") {
                            SearchSectionHeader(title = tr("会话"), count = result.sessions.size)
                        }
                        items(result.sessions, key = { "s-${it.kind}-${it.id}" }) { hit ->
                            SearchHitRow(hit = hit, query = q, showKind = false, onClick = { openHit(hit) })
                        }
                    }
                    if (result.messages.isNotEmpty()) {
                        item(key = "__sec_messages__") {
                            SearchSectionHeader(title = tr("对话内容"), count = result.messages.size)
                        }
                        items(result.messages, key = { "m-${it.kind}-${it.id}" }) { hit ->
                            SearchHitRow(hit = hit, query = q, showKind = false, onClick = { openHit(hit) })
                        }
                    }
                    if (result.others.isNotEmpty()) {
                        item(key = "__sec_others__") {
                            SearchSectionHeader(title = tr("其他"), count = result.others.size)
                        }
                        items(result.others, key = { "o-${it.kind}-${it.id}" }) { hit ->
                            SearchHitRow(hit = hit, query = q, showKind = true, onClick = { openHit(hit) })
                        }
                    }
                }
            }
        }
    }
}

private fun KernelApi.SearchResultItem.toJointSearchHit(): JointSearchHit = JointSearchHit(
    kind = type,
    id = id,
    title = title,
    subtitle = subtitle,
    snippet = snippet,
    workspace = workspace,
    workspaceName = workspaceName,
    sessionId = sessionId,
    archived = archived == true,
    enabled = enabled,
)

@Composable
private fun SearchSectionHeader(title: String, count: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = Clay,
        )
        Text(
            text = "$count",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SearchHitRow(
    hit: JointSearchHit,
    query: String,
    showKind: Boolean,
    onClick: () -> Unit,
) {
    val title = hit.title.ifBlank { hit.id }
    val subtitle = hit.subtitle.ifBlank { hit.workspaceName }
    val snippet = hit.snippet.takeIf { it.isNotBlank() && it != title }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .noRippleClickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showKind) {
                Text(
                    text = searchTypeLabel(hit.kind),
                    style = MaterialTheme.typography.labelSmall,
                    color = Clay,
                    maxLines = 1,
                )
            }
            HighlightedSearchText(
                text = title,
                query = query,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (hit.archived) {
                Text(
                    text = tr("已归档"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (hit.kind == "skill" && hit.enabled == false) {
                Text(
                    text = tr("已停用"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (subtitle.isNotBlank()) {
            HighlightedSearchText(
                text = subtitle,
                query = query,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (snippet != null) {
            HighlightedSearchText(
                text = snippet,
                query = query,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
                maxLines = 2,
            )
        }
    }
}

@Composable
private fun HighlightedSearchText(
    text: String,
    query: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
) {
    Text(
        text = buildAnnotatedString {
            splitHighlightParts(text, query).forEach { part ->
                if (part.hit) {
                    withStyle(
                        SpanStyle(
                            background = Clay.copy(alpha = 0.22f),
                            fontWeight = FontWeight.Medium,
                        ),
                    ) { append(part.text) }
                } else {
                    append(part.text)
                }
            }
        },
        style = style,
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

private fun searchTypeLabel(type: String): String = when (type) {
    "project" -> tr("项目")
    "session" -> tr("会话")
    "message" -> tr("消息")
    "memory" -> tr("记忆")
    "skill" -> tr("技能")
    "file" -> tr("文件")
    else -> type
}
