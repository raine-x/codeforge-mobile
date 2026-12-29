package com.hxy.codeforge.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hxy.codeforge.model.ChatMessage
import com.hxy.codeforge.model.MessageSegment
import com.hxy.codeforge.model.MsgRole
import com.hxy.codeforge.model.NoticeKind
import com.hxy.codeforge.model.ToolCall
import com.hxy.codeforge.model.ToolState
import com.hxy.codeforge.ui.common.Glyph
import com.hxy.codeforge.ui.common.GlyphIcon
import com.hxy.codeforge.ui.common.Sparkle
import com.hxy.codeforge.ui.common.ThumbIcon
import com.hxy.codeforge.ui.common.noRippleClickable
import com.hxy.codeforge.ui.theme.Clay
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.common.trf

/**
 * 单条对话消息的排版形态：
 *
 *  - 用户消息：右对齐的暖灰圆角气泡（保持中性低调底色）；
 *  - 助手消息：无气泡通栏排版，衬线正文；「思考过程」默认收起成一行，
 *    思考流式期间自动展开、正文开始后自动收起（用户手动切换过则尊重用户）；
 *  - 完整回复下方是操作行（复制/分享/朗读/赞/踩/重试）；
 *  - 最后一条完整回复下挂 AI 免责声明。
 *
 * 所有文本包在 [SelectionContainer] 里 —— 长按复制是最高频的需求。
 */
@Composable
fun MessageBubble(
    message: ChatMessage,
    showActions: Boolean,
    showDisclaimer: Boolean,
    onRetry: () -> Unit,
    onEditResend: ((ChatMessage) -> Unit)? = null,
    onResendUser: ((ChatMessage) -> Unit)? = null,
    onFetchOutput: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    when (message.role) {
        MsgRole.User -> UserBubble(message, onEditResend, onResendUser, modifier)
        MsgRole.Assistant ->
            AssistantBlock(message, showActions, showDisclaimer, onRetry, onFetchOutput, modifier)
        MsgRole.Notice -> NoticeBubble(message, modifier)
    }
}

// 通知行

/**
 * 流程性通知行（重试/压缩/回滚/转向/提示）。
 *
 * 视觉上必须与气泡明确区分：它是「系统的旁白」，不是谁说的话 ——
 * 居中、无气泡、小字、按种类着色。重试行带一枚慢转的图标，
 * 压缩行用陶土橘强调（上下文状态变化值得被看见）。
 */
@Composable
private fun NoticeBubble(message: ChatMessage, modifier: Modifier) {
    val kind = message.kind ?: NoticeKind.Info
    if (kind == NoticeKind.Compress) {
        CompressNoticeBar(message, modifier)
        return
    }

    val accent = when (kind) {
        NoticeKind.Retry -> MaterialTheme.colorScheme.onSurfaceVariant
        NoticeKind.Compress -> Clay
        NoticeKind.Rewind -> MaterialTheme.colorScheme.onSurfaceVariant
        NoticeKind.Steer -> Clay
        NoticeKind.Warn -> MaterialTheme.colorScheme.secondary
        NoticeKind.Info -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val spin = rememberInfiniteTransition(label = "notice-spin")
        val rotation by spin.animateFloat(
            0f, 360f,
            infiniteRepeatable(tween(1_400, easing = androidx.compose.animation.core.LinearEasing)),
            label = "notice-rot",
        )

        when (kind) {
            NoticeKind.Retry -> GlyphIcon(
                glyph = Glyph.Retry,
                size = 12.dp,
                color = accent,
                modifier = Modifier
                    .padding(end = 5.dp)
                    .rotate(rotation),
            )

            NoticeKind.Steer -> GlyphIcon(
                glyph = Glyph.ChatBubble,
                size = 12.dp,
                color = accent,
                modifier = Modifier.padding(end = 5.dp),
            )

            else -> Box(
                modifier = Modifier
                    .padding(end = 5.dp)
                    .size(5.dp)
                    .background(accent, CircleShape),
            )
        }

        Text(
            text = message.text,
            style = MaterialTheme.typography.labelSmall,
            color = accent,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

/**
 * 上下文压缩提示条：左右渐隐细线 + 中间圆角微型胶囊。
 *
 * 替换粗糙的破折号文本，视觉上呈现轻量高级的系统分界，
 * 兼容历史消息中可能残留的破折号格式。
 */
@Composable
private fun CompressNoticeBar(message: ChatMessage, modifier: Modifier = Modifier) {
    val raw = message.text.replace(Regex("^-+|-+$"), "").trim()
    val isStarting = raw.contains("正在压缩")
    val (title, detail) = if (isStarting) {
        tr("正在压缩上下文…") to ""
    } else {
        val cleaned = raw.replace(Regex("^.*上下文已压缩[\\s·]*"), "").trim()
        tr("上下文已压缩") to cleaned
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp, horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(0.8.dp)
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(
                            Color.Transparent,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                        ),
                    ),
                ),
        )

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            border = BorderStroke(1.dp, Clay.copy(alpha = 0.22f)),
            modifier = Modifier.padding(horizontal = 8.dp),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                if (isStarting) {
                    ArcSpinner(
                        color = Clay,
                        size = 11.dp,
                        modifier = Modifier.padding(end = 5.dp),
                    )
                } else {
                    GlyphIcon(
                        glyph = Glyph.Collapse,
                        size = 12.dp,
                        color = Clay,
                        modifier = Modifier.padding(end = 5.dp),
                    )
                }

                Text(
                    text = title,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = Clay,
                )

                if (detail.isNotBlank()) {
                    Text(
                        text = " · $detail",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .height(0.8.dp)
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                            Color.Transparent,
                        ),
                    ),
                ),
        )
    }
}

// 用户

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun UserBubble(
    message: ChatMessage,
    onEditResend: ((ChatMessage) -> Unit)?,
    onResendUser: ((ChatMessage) -> Unit)?,
    modifier: Modifier,
) {
    var actionsOpen by remember { mutableStateOf(false) }
    var viewer by remember { mutableStateOf<String?>(null) }
    // 「缩略」：长提问默认整段铺开会把后续对话顶到很远，折成 5 行后仍可展开。
    // 只有真的长才给这个入口 —— 短消息上多一个图标反而让人犹豫。
    var collapsed by rememberSaveable(message.id) { mutableStateOf(false) }
    val canCollapse = message.text.length > 260 || message.text.count { it == '\n' } > 6
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    // 长按/点气泡切换操作栏（操作直接内联落在气泡下方，不弹出遮挡菜单）。
    // 长按仍交给 SelectionContainer 选文字，两者不冲突。
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        Spacer(modifier = Modifier.weight(1f))
        Column(
            modifier = Modifier.weight(4f, fill = false),
            horizontalAlignment = Alignment.End,
        ) {
            Box(
                modifier = Modifier
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(20.dp),
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { actionsOpen = !actionsOpen }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (message.text.isNotEmpty()) {
                        SelectionContainer {
                            Text(
                                text = message.text,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = if (collapsed) 5 else Int.MAX_VALUE,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    // 附件：图片类出缩略图（点开全屏），其余出文件片
                    message.attachments.forEach { att ->
                        if (att.isImagePath()) {
                            LocalAttachmentThumb(path = att, onClick = { viewer = att })
                        } else {
                            AttachmentFileChip(att)
                        }
                    }
                }
            }

            // 操作栏：气泡正下方右对齐，点一下出现、再点收起。
            // 图标顺序固定为「缩略 / 编辑 / 复制 / 重发」，全部是纯描边的精简线框 ——
            // 早期那版铅笔带实心笔尖、重发借用刷新箭头，观感偏「可爱化」，用户要求换掉。
            AnimatedVisibility(
                visible = actionsOpen,
                enter = fadeIn(tween(120)) + expandVertically(tween(160)),
                exit = fadeOut(tween(100)) + shrinkVertically(tween(140)),
            ) {
                Row(
                    modifier = Modifier.padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (canCollapse) {
                        MsgAction(
                            glyph = Glyph.Collapse,
                            rotation = if (collapsed) 180f else 0f,
                        ) { collapsed = !collapsed }
                    }
                    if (onEditResend != null) {
                        MsgAction(Glyph.Edit) {
                            actionsOpen = false
                            onEditResend(message)
                        }
                    }
                    MsgAction(Glyph.Copy) {
                        scope.launch {
                            clipboard.setClipEntry(
                                androidx.compose.ui.platform.ClipEntry(
                                    android.content.ClipData.newPlainText("text", message.text),
                                ),
                            )
                        }
                        actionsOpen = false
                    }
                    if (onResendUser != null) {
                        MsgAction(Glyph.Resend) {
                            actionsOpen = false
                            onResendUser(message)
                        }
                    }
                }
            }
        }
    }
    viewer?.let { FullscreenImageViewer(it) { viewer = null } }
}

// 助手

@Composable
private fun AssistantBlock(
    message: ChatMessage,
    showActions: Boolean,
    showDisclaimer: Boolean,
    onRetry: () -> Unit,
    onFetchOutput: ((String) -> Unit)?,
    modifier: Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 有 segments 时按真实思考/执行/正文顺序交错渲染；历史老消息回退传统三块布局
        if (message.segments.isNotEmpty()) {
            SegmentedContent(message, onFetchOutput)
        } else {
            LegacyContent(message, onFetchOutput)
        }

        if (showActions) {
            ActionsRow(message, onRetry)
        }

        if (showDisclaimer) {
            Text(
                text = tr("CodeForge 是 AI，生成内容可能出错。"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/**
 * 按 [ChatMessage.segments] 真实发生顺序渲染助手内容：
 * 相邻只读工具合并为「已探索 N 项」（不跨正文或思考边界）；
 * 正文前含多项思考/工具前缀时整组收折为 [ProcessGroup]；全为只读工具时直接交由 ExploreGroup 处理。
 */
@Composable
private fun ColumnScope.SegmentedContent(
    message: ChatMessage,
    onFetchOutput: ((String) -> Unit)?,
) {
    val segments = message.segments
    val firstText = segments.indexOfFirst { it is MessageSegment.Text }
    val prefixEnd = if (firstText == -1) segments.size else firstText
    val prefix = segments.take(prefixEnd)
    val prefixAllReadOnly = prefix.isNotEmpty() &&
        prefix.all { it is MessageSegment.Tool && isReadOnlyTool(it.call.name) }
    // 单思考或单工具本身只有一行，无需额外包一层折叠容器
    val wrap = prefix.size >= 2 && !prefixAllReadOnly

    if (wrap) {
        val hasThinking = prefix.any { it is MessageSegment.Thinking }
        val hasTool = prefix.any { it is MessageSegment.Tool }
        val label = when {
            hasThinking && hasTool -> trf("思考与执行 · {0} 项", prefix.size)
            hasTool -> trf("执行过程 · {0} 项", prefix.size)
            else -> trf("思考过程 · {0} 项", prefix.size)
        }
        val running = prefix.count { it is MessageSegment.Tool && it.call.state == ToolState.Running }
        ProcessGroup(
            message = message,
            label = label,
            running = running,
            autoCollapsed = firstText != -1 || !message.streaming,
            stateKey = message.id + "-process",
        ) {
            RenderSegmentRange(segments, 0, prefixEnd, message, onFetchOutput)
        }
        RenderSegmentRange(segments, prefixEnd, segments.size, message, onFetchOutput)
    } else {
        RenderSegmentRange(segments, 0, segments.size, message, onFetchOutput)
    }

    // 流刚开始、还没有任何正文/思考片段时给等待点；已经有工具卡就不必再画
    val hasNarrative = segments.any { it is MessageSegment.Text || it is MessageSegment.Thinking }
    val hasTool = segments.any { it is MessageSegment.Tool }
    if (message.streaming && !hasNarrative && !hasTool) WaitingIndicator()
}

/**
 * 渲染 [segments] 的 `[from, to)` 区间（沿用原有的只读工具聚组逻辑）。
 *
 * 区间里的下标始终是**整条消息段列表**的原下标 —— ThinkingBlock 的 stateKey
 * （"thinking-$i"）依赖它，分组折叠不能让同一段思考换 key 丢掉展开状态。
 */
@Composable
private fun RenderSegmentRange(
    segments: List<MessageSegment>,
    from: Int,
    to: Int,
    message: ChatMessage,
    onFetchOutput: ((String) -> Unit)?,
) {
    var i = from
    while (i < to) {
        when (val seg = segments[i]) {
            is MessageSegment.Thinking -> {
                if (seg.text.isNotBlank()) {
                    ThinkingBlock(
                        text = seg.text,
                        message = message,
                        live = message.streaming && i == segments.lastIndex,
                        stateKey = "thinking-$i",
                    )
                }
                i++
            }

            is MessageSegment.Text -> {
                if (seg.text.isNotBlank()) {
                    BodyText(message, seg.text, caret = message.streaming && i == segments.lastIndex)
                }
                i++
            }

            is MessageSegment.Tool -> {
                if (isReadOnlyTool(seg.call.name)) {
                    val group = ArrayList<ToolCall>()
                    val start = i
                    while (i < to) {
                        val next = segments[i]
                        if (next is MessageSegment.Tool && isReadOnlyTool(next.call.name)) {
                            group.add(next.call)
                            i++
                        } else {
                            break
                        }
                    }
                    if (group.size == 1) {
                        ToolCard(tool = group[0], onFetchOutput = replayOf(group[0], onFetchOutput))
                    } else {
                        ExploreGroup(
                            tools = group,
                            onFetchOutput = onFetchOutput,
                            stateKey = message.id + "-explore-" + (group.firstOrNull()?.id ?: start),
                        )
                    }
                } else {
                    ToolCard(tool = seg.call, onFetchOutput = replayOf(seg.call, onFetchOutput))
                    i++
                }
            }
        }
    }
}

/** 旧字段回退：thinking + tools + text 三段式（历史消息没有 segments）。 */
@Composable
private fun ColumnScope.LegacyContent(
    message: ChatMessage,
    onFetchOutput: ((String) -> Unit)?,
) {
    val hasThinking = !message.thinking.isNullOrBlank()
    val hasTools = message.tools.isNotEmpty()
    val hasText = message.text.isNotBlank()
    // 历史重放没有段序：前缀 = 思考在前、工具随后（与旧渲染顺序一致）
    val prefixCount = (if (hasThinking) 1 else 0) + message.tools.size
    // 纯连续只读工具（无思考）已由 ExploreGroup 收成一行，不再包组
    val allReadOnly = !hasThinking && hasTools && message.tools.all { isReadOnlyTool(it.name) }
    val wrap = hasText && prefixCount >= 2 && !allReadOnly

    if (wrap) {
        val label = when {
            hasThinking && hasTools -> trf("思考与执行 · {0} 项", prefixCount)
            hasTools -> trf("执行过程 · {0} 项", prefixCount)
            else -> trf("思考过程 · {0} 项", prefixCount)
        }
        ProcessGroup(
            message = message,
            label = label,
            running = message.tools.count { it.state == ToolState.Running },
            // 历史重放是静态快照，有正文就该收起
            autoCollapsed = true,
            stateKey = message.id + "-legacy-process",
        ) {
            if (hasThinking) {
                ThinkingBlock(
                    text = message.thinking.orEmpty(),
                    message = message,
                    live = false,
                    stateKey = "legacy-thinking",
                )
            }
            RenderLegacyTools(message, onFetchOutput)
        }
    } else {
        if (hasThinking) {
            ThinkingBlock(
                text = message.thinking.orEmpty(),
                message = message,
                live = message.streaming && message.text.isBlank(),
                stateKey = "legacy-thinking",
            )
        }
        RenderLegacyTools(message, onFetchOutput)
    }

    if (hasText) {
        BodyText(message, message.text, caret = message.streaming)
    }

    if (message.streaming && message.text.isBlank() && message.thinking.isNullOrBlank()) {
        WaitingIndicator()
    }
}

/** 旧字段里的工具循环（含只读聚组），从 SegmentedContent 的对应段抽出来共用。 */
@Composable
private fun RenderLegacyTools(
    message: ChatMessage,
    onFetchOutput: ((String) -> Unit)?,
) {
    var i = 0
    val tools = message.tools
    while (i < tools.size) {
        val tool = tools[i]
        if (isReadOnlyTool(tool.name)) {
            val group = ArrayList<ToolCall>()
            val start = i
            while (i < tools.size && isReadOnlyTool(tools[i].name)) {
                group.add(tools[i])
                i++
            }
            if (group.size == 1) {
                ToolCard(tool = group[0], onFetchOutput = replayOf(group[0], onFetchOutput))
            } else {
                ExploreGroup(
                    tools = group,
                    onFetchOutput = onFetchOutput,
                    stateKey = message.id + "-legacy-explore-" + (group.firstOrNull()?.id ?: start),
                )
            }
        } else {
            ToolCard(tool = tool, onFetchOutput = replayOf(tool, onFetchOutput))
            i++
        }
    }
}

/**
 * 历史工具卡的「回放」入口：内核 `/api/diff` 只能补回**文件改动的 diff 文本**
 * （diff 不随历史持久化），所以只对写类工具、且卡片上还没有 diff 时给入口。
 *
 * 旧判据是「output 为空」，但历史回放与实时折叠都会把 output 填成字符串（非 null），
 * 结果入口永远不出现 —— 回放等于没有。
 */
private fun replayOf(tool: ToolCall, onFetchOutput: ((String) -> Unit)?): ((String) -> Unit)? =
    if (tool.diff == null && isFileMutatingTool(tool.name) && tool.state != ToolState.Running) {
        onFetchOutput
    } else {
        null
    }

/** 正文段：verbatim 走等宽纯文本，其余交给 OpenRender 块渲染。 */
@Composable
private fun BodyText(message: ChatMessage, text: String, caret: Boolean) {
    SelectionContainer {
        if (message.verbatim) {
            // 原样输出：用途见 ChatMessage.verbatim 的注释 —— 模型输出
            // markdown 源码本身时按纯文本展示，等宽字体暗示「这是代码态」
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                ),
                color = MaterialTheme.colorScheme.onSurface,
            )
        } else {
            MessageContentBlocks(text = text, caret = caret)
        }
    }
}

// 思考过程

/**
 * 思考过程折叠行。
 *
 * 自动展开/收起的规则（用户手动点过就 [pinned]，之后不再自动动）：
 *  - 模型正在思考、正文还没开始 → 展开，流式灰字直接可见；
 *  - 正文开始输出或整条流结束 → 自动收起，把屏幕还给回答；
 *  - 历史消息（非流式）→ 默认收起。
 *
 * 展开态**限高约 5 行**并随流式增长自动贴底滚动 —— 长思考不再把回答顶出屏幕。
 * 展开内容分两条渲染路径：[live] 时走 [LiveThinkingText]（按段 LazyColumn，排版成本
 * 只跟可见区挂钩）；流结束或用户点开回看时走整段一个 Text（text 不再变化，全量排版
 * 只发生一次，长按选择完整）。
 *
 * [live] 由调用方判定：这条思考是不是「整条消息里最后一段、且流还在跑」。
 * 不能再用 `message.streaming && message.text.isBlank()` 推断 —— 一轮里可能
 * 出现好几段思考，那样所有段都会同时判成「正在思考」。
 * [stateKey] 让同一消息里的多段思考各自记住展开状态。
 */
@Composable
private fun ThinkingBlock(
    text: String,
    message: ChatMessage,
    live: Boolean,
    stateKey: String,
) {
    var pinned by rememberSaveable(message.id, stateKey) { mutableStateOf(false) }
    var expanded by rememberSaveable(message.id, stateKey) { mutableStateOf(false) }

    LaunchedEffect(live) {
        if (!pinned) expanded = live
    }
    // 思考整体结束（流断掉）也收起 —— 思考和正文都完了不该再占着屏
    LaunchedEffect(message.streaming) {
        if (!message.streaming && !pinned) expanded = false
    }

    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(180),
        label = "thinking-chevron",
    )

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .clickable {
                    pinned = true
                    expanded = !expanded
                }
                .padding(horizontal = 2.dp, vertical = 4.dp)
                .height(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (live) {
                Sparkle(size = 14.dp, color = Clay, animate = true)
            } else {
                Sparkle(size = 14.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                text = if (live) tr("正在思考…") else tr("思考过程"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp),
            )
            GlyphIcon(
                glyph = Glyph.Chevron,
                size = 13.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(start = 2.dp)
                    .rotate(chevronRotation),
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(tween(140)) + expandVertically(tween(180)),
            exit = fadeOut(tween(100)) + shrinkVertically(tween(160)),
        ) {
            val textColor = MaterialTheme.colorScheme.onSurfaceVariant
            if (live) {
                SelectionContainer {
                    LiveThinkingText(text = text, color = textColor)
                }
            } else {
                // 限高 ≈ 5 行（bodySmall 13sp×~1.4 行高 ×5 ≈ 115dp），超高内部滚动
                val scrollState = rememberScrollState()
                SelectionContainer {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodySmall,
                        color = textColor,
                        modifier = Modifier
                            .padding(start = 2.dp, top = 2.dp)
                            .heightIn(max = 118.dp)
                            .verticalScroll(scrollState),
                    )
                }
            }
        }
    }
}

/**
 * 流式中的思考正文：按段落拆成 LazyColumn 条目，每个条目是一个独立的 Text。
 *
 * 不能沿用整段一个 Text：Compose 的 Text 没有增量排版，text 变一个字就重建整段布局；
 * 外面再套 verticalScroll 时子节点拿到的高度约束是无限大，屏幕外的行也照样排版 ——
 * 思考越长每帧越贵，一两万字时单帧就超过 16ms 预算（P-071）。
 * 拆段后已完成的段落字符串实例不变，对应节点直接跳过；LazyColumn 只组合视口内
 * （≈118dp）的条目，每帧排版成本与可见区挂钩，而不是与全文长度挂钩。
 *
 * 贴底用瞬时 [LazyListState.scrollToItem] 而不是 animateScrollTo：后者是 spring 动画，
 * 以 text 为 key 时每个增量都会把它取消重启，思考期间这块区域每帧都处在滚动动画里。
 */
@Composable
private fun LiveThinkingText(text: String, color: Color) {
    // 切分器不是快照状态，组合期直接调用：流式只在末尾追加，上一版除末段外的段落全部复用
    val splitter = remember { StreamingParagraphSplitter() }
    val paragraphs = splitter.split(text)
    val listState = rememberLazyListState()
    LaunchedEffect(paragraphs.size, text.length) {
        // 末尾 1dp 哨兵的索引：滚到它才能让最后一段完整露出来（P-002）
        listState.scrollToItem(paragraphs.size)
    }
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 118.dp),
    ) {
        itemsIndexed(paragraphs, key = { i, _ -> i }) { _, paragraph ->
            Text(
                text = paragraph,
                style = MaterialTheme.typography.bodySmall,
                color = color,
                modifier = Modifier.padding(start = 2.dp),
            )
        }
        item(key = "__tail__") {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp),
            )
        }
    }
}

/** [splitParagraphsIncremental] 的有状态封装：记住上一版全文与切段，供组合期直接调用。 */
internal class StreamingParagraphSplitter {
    private var lastText: String = ""
    // 初值与 "".split('\n') 对齐（得到 listOf("")），首帧空文本不至于返回空列表
    private var lastParagraphs: List<String> = listOf("")

    fun split(text: String): List<String> {
        if (text == lastText) return lastParagraphs
        val next = splitParagraphsIncremental(lastText, lastParagraphs, text)
        lastText = text
        lastParagraphs = next
        return next
    }
}

/**
 * 增量切段：[text] 以 [lastText] 为前缀（流式追加）时，上一版除末段外的段落直接复用，
 * 只重切「旧尾段 + 新追加部分」；非前缀替换（编辑 / 重生成）整段重切。
 * 结果与 `text.split('\n')` 逐项相等；末元素是尚未闭合的尾段（刚输出换行的瞬间为空串）。
 */
internal fun splitParagraphsIncremental(
    lastText: String,
    lastParagraphs: List<String>,
    text: String,
): List<String> {
    if (lastText.isEmpty() || !text.startsWith(lastText)) return text.split('\n')
    val lastTail = lastParagraphs.lastOrNull() ?: ""
    // 旧尾段在 lastText 里的起点：从这里到新末尾只有它可能含新的换行
    val tailStart = lastText.length - lastTail.length
    return lastParagraphs.dropLast(1) + text.substring(tailStart).split('\n')
}

// 过程组折叠

/**
 * 「思考 + 工具」过程前缀的整组折叠行。
 *
 * 正文开始输出（或整条流结束）时，前面的一串思考行/工具行收成一行
 * 「思考与执行 · N 项」，把屏幕还给回答；点开恢复为逐行渲染（与分组前
 * 完全相同的内部组件与状态键）。自动收起的规则与 ThinkingBlock 一致：
 * 用户点过（pinned）就不再自动动 —— 流式期间展开看进度，之后由用户自己收。
 *
 * [autoCollapsed] 由调用方算：正文已出现或流已结束 = true；false = 展开跟进度。
 * [running] 是组内还在执行的工具数 —— 收起状态下用动画图标提示「里面还在跑」。
 * 分组只动「是否折叠」，不动数据：折叠期间工具结果照样更新，展开即见最新。
 */
@Composable
private fun ProcessGroup(
    message: ChatMessage,
    label: String,
    running: Int,
    autoCollapsed: Boolean,
    stateKey: String,
    content: @Composable () -> Unit,
) {
    var pinned by rememberSaveable(message.id, stateKey) { mutableStateOf(false) }
    var expanded by rememberSaveable(message.id, stateKey) { mutableStateOf(!autoCollapsed) }
    LaunchedEffect(autoCollapsed) {
        if (!pinned) expanded = !autoCollapsed
    }

    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(180),
        label = "process-chevron",
    )

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .clickable {
                    pinned = true
                    expanded = !expanded
                }
                .padding(horizontal = 2.dp, vertical = 4.dp)
                .height(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (running > 0) {
                Sparkle(size = 14.dp, color = Clay, animate = true)
            } else {
                Sparkle(size = 14.dp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp),
            )
            GlyphIcon(
                glyph = Glyph.Chevron,
                size = 13.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(start = 2.dp)
                    .rotate(chevronRotation),
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(tween(140)) + expandVertically(tween(180)),
            exit = fadeOut(tween(100)) + shrinkVertically(tween(160)),
        ) {
            Column(modifier = Modifier.padding(start = 2.dp)) {
                content()
            }
        }
    }
}

/**
 * 跨消息的过程组行（MessageList 在行层级合并后交给这里）。
 *
 * 历史重放会把一轮拆成多条「纯过程」消息（工具一条、思考一条、正文各一条），
 * 单条消息内的前缀折叠（SegmentedContent）够不着它们 —— 必须在行层级合并。
 * 展开态逐条渲染每条消息的过程内容（复用段循环/旧字段渲染），状态键取首条
 * 消息 id：重载后 id 稳定，展开状态不丢。默认收起 —— 能被合并到这里的都是
 * 没有正文的消息，收起即把屏幕还给正文。
 */
@Composable
fun ProcessGroupRowContent(
    messages: List<ChatMessage>,
    onFetchOutput: ((String) -> Unit)?,
) {
    if (messages.isEmpty()) return
    var count = 0
    var running = 0
    var hasThinking = false
    var hasTool = false
    messages.forEach { m ->
        if (m.segments.isNotEmpty()) {
            m.segments.forEach { seg ->
                when (seg) {
                    is MessageSegment.Thinking -> { hasThinking = true; count++ }
                    is MessageSegment.Tool -> {
                        hasTool = true
                        count++
                        if (seg.call.state == ToolState.Running) running++
                    }
                    is MessageSegment.Text -> Unit
                }
            }
        } else {
            if (!m.thinking.isNullOrBlank()) { hasThinking = true; count++ }
            m.tools.forEach {
                hasTool = true
                count++
                if (it.state == ToolState.Running) running++
            }
        }
    }
    val label = when {
        hasThinking && hasTool -> trf("思考与执行 · {0} 项", count)
        hasTool -> trf("执行过程 · {0} 项", count)
        else -> trf("思考过程 · {0} 项", count)
    }
    ProcessGroup(
        message = messages.first(),
        label = label,
        running = running,
        autoCollapsed = true,
        stateKey = "pgrp-" + messages.first().id,
    ) {
        messages.forEach { m ->
            if (m.segments.isNotEmpty()) {
                RenderSegmentRange(m.segments, 0, m.segments.size, m, onFetchOutput)
            } else {
                m.thinking?.takeIf { it.isNotBlank() }?.let {
                    ThinkingBlock(
                        text = it,
                        message = m,
                        live = false,
                        stateKey = "pg-thinking-" + m.id,
                    )
                }
                RenderLegacyTools(m, onFetchOutput)
            }
        }
    }
}

/** 等待首个 token：三颗错峰呼吸的暖灰点。 */
@Composable
private fun WaitingIndicator() {
    val transition = rememberInfiniteTransition(label = "waiting")
    val dotColor = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier.padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(3) { i ->
            val alpha by transition.animateFloat(
                initialValue = 0.25f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 600, delayMillis = i * 160),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "waiting-$i",
            )
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .drawBehind { drawCircle(dotColor.copy(alpha = alpha)) },
            )
        }
    }
}

// 操作行

/**
 * 助手回复下方的快捷操作行（复制/分享/朗读/赞/踩/重试）。
 *
 * 现阶段真正接了行为的是「复制」与「重试」；分享、朗读、赞、踩只做
 * 按压与选中反馈 —— UI 层先占位，等内核接入后再接 TTS 与反馈上报。
 */
@Composable
private fun ActionsRow(message: ChatMessage, onRetry: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var copied by rememberSaveable(message.id) { mutableStateOf(false) }
    var liked by rememberSaveable(message.id) { mutableStateOf(false) }
    var disliked by rememberSaveable(message.id) { mutableStateOf(false) }
    // 朗读：系统 TTS（中文），speaking 期间图标高亮、再点停止；
    // 初始化结果要收下——失败时点朗读给明确提示而不是无声无息
    var ttsReady by remember { mutableStateOf(false) }
    val tts = remember {
        runCatching {
            android.speech.tts.TextToSpeech(ctx) { st ->
                ttsReady = st == android.speech.tts.TextToSpeech.SUCCESS
            }
        }.getOrNull()
    }
    var speaking by remember(message.id) { mutableStateOf(false) }
    var ttsNotice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(ttsNotice) {
        if (ttsNotice != null) {
            delay(2_600)
            ttsNotice = null
        }
    }
    DisposableEffect(Unit) { onDispose { runCatching { tts?.shutdown() } } }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_400)
            copied = false
        }
    }

    val tint = MaterialTheme.colorScheme.onSurfaceVariant

    Row(
        modifier = Modifier.padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        ActionIcon(glyph = if (copied) Glyph.Check else Glyph.Copy, tint = if (copied) Clay else tint, label = tr("复制")) {
            // 新剪贴板 API 是 suspend 的，丢进协程；旧 API 已标废弃
            scope.launch {
                val data = android.content.ClipData.newPlainText("text", message.text)
                clipboard.setClipEntry(androidx.compose.ui.platform.ClipEntry(data))
            }
            copied = true
        }
        ActionIcon(glyph = Glyph.Share, tint = tint, label = tr("分享")) {
            val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(android.content.Intent.EXTRA_TEXT, message.text)
            }
            runCatching { ctx.startActivity(android.content.Intent.createChooser(send, tr("分享回复"))) }
        }
        ActionIcon(glyph = Glyph.Speaker, tint = if (speaking) Clay else tint, label = tr("朗读")) {
            if (tts == null || !ttsReady) {
                ttsNotice = tr("此设备没有可用的语音合成（TTS）引擎")
                return@ActionIcon
            }
            val engine = tts
            if (speaking) {
                runCatching { engine.stop() }
                speaking = false
            } else {
                runCatching {
                    engine.language = java.util.Locale.SIMPLIFIED_CHINESE
                    // TextToSpeech 没有单参 onCompletion：完成/出错回调走
                    // UtteranceProgressListener（TTS binder 线程回调，快照写跨线程安全）
                    engine.setOnUtteranceProgressListener(
                        object : android.speech.tts.UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {}
                            override fun onDone(utteranceId: String?) { speaking = false }
                            override fun onError(utteranceId: String?) { speaking = false }
                        },
                    )
                    engine.speak(
                        message.text,
                        android.speech.tts.TextToSpeech.QUEUE_FLUSH,
                        null,
                        "speak-" + message.id,
                    )
                    speaking = true
                }
            }
        }
        ActionIcon(thumbsUp = true, active = liked, label = tr("赞")) { liked = !liked; if (liked) disliked = false }
        ActionIcon(thumbsUp = false, active = disliked, label = tr("踩")) { disliked = !disliked; if (disliked) liked = false }
        ActionIcon(glyph = Glyph.Retry, tint = tint, label = tr("重试"), onClick = onRetry)
    }
    if (ttsNotice != null) {
        Text(
            text = ttsNotice.orEmpty(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(start = 4.dp),
        )
    }
}

@Composable
private fun ActionIcon(
    glyph: Glyph? = null,
    thumbsUp: Boolean = false,
    active: Boolean = false,
    tint: Color = Color.Unspecified,
    label: String,
    onClick: (() -> Unit)? = null,
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(if (active) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent)
            .noRippleClickable(enabled = onClick != null, onClick = { onClick?.invoke() }),
        contentAlignment = Alignment.Center,
    ) {
        val color = when {
            active -> MaterialTheme.colorScheme.primary
            tint != Color.Unspecified -> tint
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
        if (glyph != null) {
            GlyphIcon(glyph = glyph, size = 17.dp, color = color)
        } else {
            ThumbIcon(size = 17.dp, color = color, flip = !thumbsUp)
        }
    }
}

/**
 * 消息下方的小圆角操作按钮（缩略 / 编辑 / 复制 / 重发）。
 *
 * 只放图标不放文字：气泡下方空间窄，四个图标一眼能认出来，
 * 加文字反而会把操作栏撑得比气泡还宽。图标统一 1.6dp 描边、无填充。
 */
@Composable
private fun MsgAction(glyph: Glyph, rotation: Float = 0f, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        GlyphIcon(
            glyph = glyph,
            size = 15.dp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            strokeWidth = 1.6.dp,
            modifier = Modifier.rotate(rotation),
        )
    }
}
