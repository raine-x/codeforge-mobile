package com.hxy.codeforge.ui.browser

import android.webkit.WebView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.hxy.codeforge.ui.common.Glyph
import com.hxy.codeforge.ui.common.GlyphIcon
import com.hxy.codeforge.ui.common.noRippleClickable
import com.hxy.codeforge.ui.theme.Clay
import com.hxy.codeforge.ui.common.tr

/**
 * 对话流内的嵌入式 WebView HTML 块，高度按内容自适应并限制在 [MIN_H]..[MAX_H] 之间。
 */
@Composable
fun HtmlBlockView(
    html: String,
    modifier: Modifier = Modifier,
    title: String = tr("网页"),
    onOpenInApp: ((BrowserTarget) -> Unit)? = null,
    onOpenExternal: ((String) -> Unit)? = null,
) {
    val density = LocalDensity.current
    val context = LocalContext.current
    val controller = LocalBrowserController.current
    val chatActions = com.hxy.codeforge.ui.chat.LocalChatUiActions.current
    val mainHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    val currentActions by rememberUpdatedState(chatActions)

    var heightPx by remember(html) { mutableIntStateOf(0) }
    val onHeight by rememberUpdatedState { h: Int -> heightPx = h }

    // 不额外包裹卡片边框，避免与页面自带圆角底色叠加多层嵌套
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlyphIcon(Glyph.CodeBrackets, 13.dp, Clay)
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(start = 6.dp)
                    .weight(1f),
            )
            ToolChip(tr("打开")) {
                val t = BrowserTarget.Html(title, html)
                if (onOpenInApp != null) onOpenInApp(t) else controller?.open(t)
            }
            ToolChip(tr("系统浏览器")) {
                if (onOpenExternal != null) {
                    onOpenExternal(html)
                } else {
                    openHtmlInSystemBrowser(context, html)
                }
            }
        }

        // 页面报的是 CSS px；要按密度换算成物理像素再夹取。
        // Dp * Float 得到的还是 Dp，所以必须走 Density.toPx()。
        val minPx = with(density) { MIN_H.toPx() }.toInt()
        val maxPx = with(density) { MAX_H.toPx() }.toInt()
        val fallbackPx = with(density) { DEFAULT_H.toPx() }.toInt()
        val contentHeight = if (heightPx > 0) {
            heightPx.coerceIn(minPx, maxPx)
        } else {
            fallbackPx
        }

        AndroidView(
            modifier = Modifier
                .fillMaxWidth()
                .height(with(density) { contentHeight.toDp() }),
            factory = { ctx ->
                WebView(ctx).apply {
                    // 背景透明：页面自带背景直接透出来，不闪白、不叠一层白底
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    BrowserWeb.configure(
                        webView = this,
                        interactive = true,
                        zoomAllowed = false,
                    )
                    addJavascriptInterface(
                        PageBridge.AndroidBridge { ev ->
                            when (ev.kind) {
                                "size" -> onHeight(ev.payload.toIntOrNull() ?: 0)
                                "send" -> mainHandler.post { currentActions?.onSend?.invoke(ev.payload) }
                                "prefill" -> mainHandler.post {
                                    currentActions?.onPrefill?.invoke(ev.payload)
                                    currentActions?.onToast?.invoke(tr("已填入下方输入框，点发送即可提交"))
                                }
                                "toast" -> mainHandler.post { currentActions?.onToast?.invoke(ev.payload) }
                            }
                        },
                        "__cfAndroid",
                    )
                }
            },
            update = { wv ->
                val tagKey = "cf-html-${html.hashCode()}"
                if (wv.tag != tagKey) {
                    wv.tag = tagKey
                    BrowserWeb.loadHtml(wv, html)
                }
            },
            onRelease = { wv ->
                runCatching { wv.stopLoading() }
                runCatching { wv.destroy() }
            },
        )
    }
}

/**
 * 流式占位：网页源码还没写完时先顶一个大框，写完再挂 [HtmlBlockView] 填充。
 *
 * 工具条与高度都与 [HtmlBlockView] 保持一致（[DEFAULT_H]），
 * 竖屏上切换时不跳动。高度固定、不随增量变化，所以流式期间 WebView 不重建、
 * 页面不抖。流式源码本身不展示（避免一屏尖括号刷屏）。
 */
@Composable
fun HtmlLoadingBlock(
    modifier: Modifier = Modifier,
    title: String = tr("网页"),
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlyphIcon(Glyph.CodeBrackets, 13.dp, Clay)
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(start = 6.dp)
                    .weight(1f),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(DEFAULT_H),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    color = Clay,
                    strokeWidth = 2.5.dp,
                )
                Text(
                    text = tr("正在生成"),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = tr("网页内容生成中，完成后自动显示"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * 把一份 HTML 交给系统浏览器打开。
 *
 * **必须走 FileProvider**：直接 `Uri.fromFile` 在 API 24+ 会抛
 * `FileUriExposedException`（StrictMode 禁止把 file:// 暴露给别的应用）。
 * 落地目录 `cache/pages/` 已在 `res/xml/file_paths.xml` 里登记。
 */
private fun openHtmlInSystemBrowser(context: android.content.Context, html: String) {
    runCatching {
        val dir = java.io.File(context.cacheDir, "pages")
        if (!dir.exists()) dir.mkdirs()
        val file = java.io.File(dir, "codeforge-page-${html.hashCode().toUInt().toString(16)}.html")
        file.writeText(html, Charsets.UTF_8)
        val uri = androidx.core.content.FileProvider.getUriForFile(
            context,
            context.packageName + ".fileprovider",
            file,
        )
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}

/**
 * 工具条上的小文字按钮。
 *
 * 只有文字，不带底色胶囊 —— 工具条本身已有浅色底，再套一层胶囊会显得套娃。
 */
@Composable
private fun ToolChip(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = Clay,
        modifier = Modifier
            .padding(horizontal = 6.dp, vertical = 6.dp)
            .noRippleClickable(onClick = onClick),
    )
}

/** 内容太矮不好看，给个下限。 */
private val MIN_H = 140.dp

/** 上限：再高就内部滚动，不把消息流撑开。 */
private val MAX_H = 520.dp

/** 还没量到高度时的兜底。 */
private val DEFAULT_H = 260.dp
