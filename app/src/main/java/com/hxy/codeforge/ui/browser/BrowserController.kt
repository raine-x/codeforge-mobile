package com.hxy.codeforge.ui.browser

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 右栏浏览器的一个标签页。
 *
 * 三类来源：远程网址（[url]）、对话流里的内联 HTML（[html]）、本地 HTML 文件（[localPath]，右栏会监听改动自动刷新）。
 * 三者都空就是空白页，用来显示地址输入与「使用 CodeForge 生成」入口。
 */
data class BrowserTab(
    val id: Long,
    val title: String = "",
    val url: String = "",
    val html: String = "",
    val localPath: String = "",
) {
    val isBlank: Boolean get() = url.isBlank() && html.isBlank() && localPath.isBlank()
    val displayTitle: String
        get() = title.ifBlank {
            when {
                url.isNotBlank() -> url
                localPath.isNotBlank() -> localPath.substringAfterLast('/').substringAfterLast('\\')
                html.isNotBlank() -> "网页"
                else -> ""
            }
        }
}

/**
 * 内置浏览器的壳侧控制器。
 *
 * 横屏（[rightPaneAvailable] = true）走右侧栏：多标签 + 拖拽调宽，一个标签页一条记录；
 * 竖屏仍走整屏浮层 [target]（保持旧交互）。消息流里的 HTML 块、链接卡与 AI 的浏览器围栏都调到 [open]，
 * 由控制器按当前方向决定落点。
 */
class BrowserController {

    /** 全屏浮层目标；null = 浮层没开。竖屏的「打开」与右栏的「全屏」都走这里。 */
    var target by mutableStateOf<BrowserTarget?>(null)
        private set

    /** 当前窗口是否支持右栏（仅横屏双栏为 true）。 */
    var rightPaneAvailable by mutableStateOf(false)

    /** 右侧浏览器栏是否展开。 */
    var paneVisible by mutableStateOf(false)
        private set

    /** 右栏是否全屏铺满窗口（仍是右栏本身放大，不新建 WebView，所以切换全屏不重载页面）。 */
    var paneFullscreen by mutableStateOf(false)
        private set

    /** 右栏标签页列表与当前激活标签。 */
    var tabs by mutableStateOf<List<BrowserTab>>(emptyList())
        private set
    var activeTabId by mutableStateOf(0L)
        private set

    /** 右栏宽度占窗口宽度的比例（0.25..0.72），拖拽结束后由 AppSettings 持久化。 */
    var paneFraction by mutableStateOf(0.45f)

    /** 元素被「添加到对话」时的回调（由 AppRoot 接到 ChatViewModel）。 */
    var onElementAdded: ((PickedElement) -> Unit)? = null

    /** 「用系统浏览器打开」的回调。 */
    var onOpenExternal: ((String) -> Unit)? = null

    private var nextTabId = 1L

    /** 已经自动拉起过的地址：列表滚动/消息重建不重复弹标签页（手动「打开」不受限）。 */
    private val autoOpenedAddresses = HashSet<String>()

    fun claimAutoOpen(address: String): Boolean = autoOpenedAddresses.add(address.trim())

    private fun newTabId(): Long = nextTabId++

    private fun tabFromTarget(t: BrowserTarget): BrowserTab = when (t) {
        is BrowserTarget.Url -> BrowserTab(id = newTabId(), title = t.title, url = t.url)
        is BrowserTarget.Html -> BrowserTab(id = newTabId(), title = t.title, html = t.html)
        is BrowserTarget.File -> BrowserTab(id = newTabId(), title = t.title, localPath = t.path)
    }

    /** 统一入口：横屏进右栏，竖屏走整屏浮层。 */
    fun open(t: BrowserTarget) {
        if (rightPaneAvailable) openInPane(t) else target = t
    }

    /**
     * 在右栏打开：当前是空白标签就替换它（不留多余空标签），否则新建标签并激活。
     * 打开后清掉全屏浮层，避免同一页面同时出现在两处。
     */
    fun openInPane(t: BrowserTarget) {
        paneVisible = true
        val active = tabs.firstOrNull { it.id == activeTabId }
        if (active != null && active.isBlank) {
            val tab = tabFromTarget(t).copy(id = active.id)
            tabs = tabs.map { if (it.id == active.id) tab else it }
            activeTabId = tab.id
        } else {
            val tab = tabFromTarget(t)
            tabs = tabs + tab
            activeTabId = tab.id
        }
        target = null
    }

    fun openBlankTab() {
        val tab = BrowserTab(id = newTabId())
        tabs = tabs + tab
        activeTabId = tab.id
        paneVisible = true
    }

    fun selectTab(id: Long) {
        if (tabs.any { it.id == id }) activeTabId = id
    }

    /** 关标签：关掉激活标签后激活相邻标签；关完最后一个就收起右栏。 */
    fun closeTab(id: Long) {
        val idx = tabs.indexOfFirst { it.id == id }
        if (idx < 0) return
        val rest = tabs.filterNot { it.id == id }
        tabs = rest
        if (rest.isEmpty()) {
            paneVisible = false
            paneFullscreen = false
            activeTabId = 0L
            return
        }
        if (activeTabId == id) {
            activeTabId = rest[idx.coerceAtMost(rest.lastIndex)].id
        }
    }

    fun updateTab(id: Long, transform: (BrowserTab) -> BrowserTab) {
        tabs = tabs.map { if (it.id == id) transform(it) else it }
    }

    /** 右栏内全屏切换：放大/还原同一棵组合树里的浏览器栏，不重建 WebView、不重载页面。 */
    fun togglePaneFullscreen() {
        if (!paneVisible) return
        paneFullscreen = !paneFullscreen
    }

    /** 顶栏菜单开关右栏：展开时若没有任何标签就补一个空白标签页。 */
    fun togglePane() {
        if (paneVisible) {
            paneVisible = false
            paneFullscreen = false
        } else {
            paneVisible = true
            paneFullscreen = false
            if (tabs.isEmpty()) openBlankTab()
        }
    }

    fun closePane() {
        paneVisible = false
        paneFullscreen = false
    }

    fun close() {
        target = null
    }
}

/**
 * 浏览器控制器。null 表示「本处没有浏览器能力」——
 * 比如单测或预览环境，调用方要能优雅降级而不是崩。
 */
val LocalBrowserController = compositionLocalOf<BrowserController?> { null }
