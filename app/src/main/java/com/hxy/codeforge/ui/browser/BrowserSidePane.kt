package com.hxy.codeforge.ui.browser

import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.hxy.codeforge.ui.common.Glyph
import com.hxy.codeforge.ui.common.GlyphIcon
import com.hxy.codeforge.ui.common.noRippleClickable
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.common.trf
import com.hxy.codeforge.ui.theme.Clay
import java.io.File
import kotlinx.coroutines.delay

/**
 * 横屏右侧浏览器栏（只承载内置浏览器）。
 *
 * 结构：标签栏（多标签，可新建/关闭）→ 工具栏（返回/刷新/标题地址/选择元素/全屏/收起）→ 内容区。
 * 内容区三种形态：空白页（地址输入 + 使用 CodeForge 生成）、本地 HTML 文件（监听改动自动刷新）、远程网址 / 内联 HTML。
 * WebView 挂 [PageBridge]，元素挑选气泡与「添加到对话」直接复用整屏浏览器的链路。
 */
@Composable
fun BrowserSidePane(
    controller: BrowserController,
    workspaceRoot: String,
    onElementAdded: (PickedElement) -> Unit,
    onOpenExternal: (String) -> Unit,
    onGenerateWithCodeForge: () -> Unit,
    onToast: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = controller.tabs.firstOrNull { it.id == controller.activeTabId }
    val activeIdState = rememberUpdatedState(active?.id ?: 0L)
    val onElementAddedState = rememberUpdatedState(onElementAdded)
    val webViewRef = remember { arrayOfNulls<WebView>(1) }
    // JS 桥回调跑在 binder 线程，改 Compose 状态要回到主线程
    val mainHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }

    var currentUrl by remember { mutableStateOf("") }
    var pageTitle by remember { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var addressInput by rememberSaveable { mutableStateOf("") }

    // 切标签时重置本地展示状态；WebView 本体由下方 AndroidView 的 tag 判定重载
    LaunchedEffect(active?.id) {
        val tab = active
        currentUrl = tab?.url?.ifBlank { tab.localPath }.orEmpty()
        pageTitle = tab?.title.orEmpty()
        picking = false
        addressInput = ""
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2600)
            notice = null
        }
    }

    // 本地文件跟随改动自动刷新：每 500ms 看一次 mtime + 文件长度（同一秒内重写也能发现），变了就重新读取载入
    val localPath = active?.localPath.orEmpty()
    LaunchedEffect(localPath, active?.id) {
        if (localPath.isBlank()) return@LaunchedEffect
        fun stampOf(): Long = runCatching {
            val f = File(localPath)
            f.lastModified() * 31L + f.length()
        }.getOrDefault(0L)
        var lastStamp = stampOf()
        while (true) {
            delay(500)
            val stamp = stampOf()
            if (stamp != 0L && stamp != lastStamp) {
                lastStamp = stamp
                webViewRef[0]?.let { wv -> wv.post { BrowserWeb.loadLocalFile(wv, localPath) } }
            }
        }
    }

    fun refresh() {
        val wv = webViewRef[0] ?: return
        val tab = active ?: return
        when {
            tab.localPath.isNotBlank() -> BrowserWeb.loadLocalFile(wv, tab.localPath)
            tab.html.isNotBlank() -> BrowserWeb.loadHtml(wv, tab.html)
            else -> wv.reload()
        }
    }

    fun togglePick() {
        val wv = webViewRef[0] ?: return
        if (picking) {
            picking = false
            wv.evaluateJavascript("window.__cf && window.__cf.stopPick && window.__cf.stopPick();", null)
        } else {
            picking = true
            wv.evaluateJavascript("window.__cf && window.__cf.startPick && window.__cf.startPick();", null)
            notice = tr("点页面上的元素即可加入对话")
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        // 标签栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                controller.tabs.forEach { tab ->
                    val selected = tab.id == controller.activeTabId
                    Row(
                        modifier = Modifier
                            .padding(start = 4.dp, top = 4.dp, bottom = 4.dp)
                            .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                            .background(
                                if (selected) {
                                    MaterialTheme.colorScheme.surface
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                                },
                            )
                            .noRippleClickable { controller.selectTab(tab.id) }
                            .padding(start = 10.dp, end = 4.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = tab.displayTitle.ifBlank { tr("新标签页") },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 110.dp),
                        )
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .noRippleClickable { controller.closeTab(tab.id) },
                            contentAlignment = Alignment.Center,
                        ) {
                            GlyphIcon(Glyph.Close, 10.dp, MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .noRippleClickable { controller.openBlankTab() },
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(Glyph.Plus, 13.dp, MaterialTheme.colorScheme.onSurfaceVariant, strokeWidth = 2.dp)
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // 工具栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PaneIcon(Glyph.Back, active = false) {
                val wv = webViewRef[0]
                if (wv != null && wv.canGoBack()) wv.goBack()
            }
            PaneIcon(Glyph.Retry, active = false) { refresh() }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 6.dp),
            ) {
                Text(
                    text = pageTitle.ifBlank { active?.displayTitle?.ifBlank { tr("空白页") } ?: tr("空白页") },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (currentUrl.isNotBlank()) {
                    Text(
                        text = currentUrl,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (active != null && !active.isBlank) {
                PaneIcon(Glyph.Inspect, active = picking) { togglePick() }
                PaneIcon(
                    glyph = if (controller.paneFullscreen) Glyph.FullscreenExit else Glyph.Fullscreen,
                    active = controller.paneFullscreen,
                ) { controller.togglePaneFullscreen() }
            }
            PaneIcon(Glyph.Close, active = false) { controller.closePane() }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        if (active == null || active.isBlank) {
            BrowserHomeView(
                addressInput = addressInput,
                onAddressChange = { addressInput = it },
                onOpenAddress = {
                    val target = parseBrowserAddress(addressInput, workspaceRoot)
                    when {
                        target == null -> onToast(tr("请输入网址或本地网页路径"))
                        active != null -> controller.updateTab(active.id) { tab ->
                            when (target) {
                                is BrowserTarget.Url -> tab.copy(title = target.title, url = target.url, html = "", localPath = "")
                                is BrowserTarget.Html -> tab.copy(title = target.title, html = target.html, url = "", localPath = "")
                                is BrowserTarget.File -> tab.copy(title = target.title, localPath = target.path, url = "", html = "")
                            }
                        }
                        else -> controller.openInPane(target)
                    }
                },
                onGenerate = onGenerateWithCodeForge,
            )
        } else {
            val tab = active
            val tabKey = "pane-tab-${tab.id}-${tab.url}|${tab.localPath}|${tab.html.hashCode()}"
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            webViewRef[0] = this
                            BrowserWeb.configure(
                                webView = this,
                                interactive = true,
                                zoomAllowed = true,
                                onError = { msg -> notice = trf("页面打开失败：{0}", msg) },
                                listener = { url, title ->
                                    if (url.isNotBlank()) currentUrl = url
                                    if (title.isNotBlank()) pageTitle = title
                                    // 页面跳转/重载后旧的选择模式已失效，同步复位按钮状态
                                    if (picking) picking = false
                                    val id = activeIdState.value
                                    if (title.isNotBlank() && id != 0L) {
                                        controller.updateTab(id) { t -> if (t.title != title) t.copy(title = title) else t }
                                    }
                                },
                            )
                            PageBridge.attach(webView = this, allowBridge = true) { ev ->
                                when (ev.kind) {
                                    BridgeEvent.KIND_ELEMENT -> {
                                        val el = PageBridge.parseElement(ev.payload)
                                        mainHandler.post {
                                            picking = false
                                            if (el != null) onElementAddedState.value(el)
                                        }
                                    }
                                    BridgeEvent.KIND_PICK -> mainHandler.post { picking = false }
                                }
                            }
                            tag = tabKey
                            when {
                                tab.localPath.isNotBlank() -> BrowserWeb.loadLocalFile(this, tab.localPath)
                                tab.html.isNotBlank() -> BrowserWeb.loadHtml(this, tab.html)
                                else -> loadUrl(tab.url)
                            }
                        }
                    },
                    update = { wv ->
                        if (wv.tag != tabKey) {
                            wv.tag = tabKey
                            when {
                                tab.localPath.isNotBlank() -> BrowserWeb.loadLocalFile(wv, tab.localPath)
                                tab.html.isNotBlank() -> BrowserWeb.loadHtml(wv, tab.html)
                                else -> wv.loadUrl(tab.url)
                            }
                        }
                    },
                    onRelease = { wv ->
                        runCatching { wv.stopLoading() }
                        runCatching { wv.destroy() }
                        webViewRef[0] = null
                    },
                )

                if (picking) {
                    Text(
                        text = tr("选择元素中 —— 点页面上的元素，或再点一次选择按钮退出"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.inverseOnSurface,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 8.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.9f))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }

                notice?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.inverseOnSurface,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 16.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.92f))
                            .noRippleClickable { notice = null }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun BrowserHomeView(
    addressInput: String,
    onAddressChange: (String) -> Unit,
    onOpenAddress: () -> Unit,
    onGenerate: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = tr("浏览器"),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = tr("输入网址打开网页，或让 CodeForge 生成一个新的网页。"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = addressInput,
            onValueChange = onAddressChange,
            singleLine = true,
            placeholder = { Text(tr("输入网址（https://…）或本地网页路径"), style = MaterialTheme.typography.bodySmall) },
            textStyle = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(Clay)
                    .noRippleClickable { onOpenAddress() }
                    .padding(horizontal = 16.dp, vertical = 9.dp),
            ) {
                Text(tr("打开"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimary)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .noRippleClickable { onGenerate() }
                    .padding(horizontal = 16.dp, vertical = 9.dp),
            ) {
                Text(
                    text = tr("使用 CodeForge 生成"),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        Text(
            text = tr("让 CodeForge 生成时，在左侧对话框描述网页需求，生成完成后可在对话中查看，也可在右栏打开。"),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = tr("本地网页文件改动后会自动刷新。"),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PaneIcon(glyph: Glyph, active: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) Clay.copy(alpha = 0.16f) else Color.Transparent)
            .noRippleClickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        GlyphIcon(glyph, 18.dp, if (active) Clay else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
