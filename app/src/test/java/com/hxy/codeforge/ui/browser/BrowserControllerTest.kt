package com.hxy.codeforge.ui.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 右栏状态机：栏内全屏开关、关栏/关最后标签复位，以及空白标签被新目标替换。 */
class BrowserControllerTest {

    @Test
    fun `fullscreen toggle only works while pane is visible`() {
        val c = BrowserController()
        c.togglePaneFullscreen()
        assertFalse(c.paneFullscreen)

        c.openInPane(BrowserTarget.Url("", "https://a.com"))
        assertTrue(c.paneVisible)
        c.togglePaneFullscreen()
        assertTrue(c.paneFullscreen)
        c.togglePaneFullscreen()
        assertFalse(c.paneFullscreen)
    }

    @Test
    fun `closing pane or last tab resets fullscreen`() {
        val c = BrowserController()
        c.openInPane(BrowserTarget.Url("", "https://a.com"))
        c.togglePaneFullscreen()
        assertTrue(c.paneFullscreen)
        c.closePane()
        assertFalse(c.paneVisible)
        assertFalse(c.paneFullscreen)

        c.openBlankTab()
        c.togglePaneFullscreen()
        assertTrue(c.paneFullscreen)
        c.tabs.map { it.id }.forEach { id -> c.closeTab(id) }
        assertFalse(c.paneVisible)
        assertFalse(c.paneFullscreen)
        assertTrue(c.tabs.isEmpty())
    }

    @Test
    fun `blank tab is replaced when opening a target`() {
        val c = BrowserController()
        c.openBlankTab()
        val blankId = c.activeTabId
        c.openInPane(BrowserTarget.Url("", "https://a.com"))
        assertEquals(1, c.tabs.size)
        assertEquals(blankId, c.activeTabId)
        assertEquals("https://a.com", c.tabs[0].url)
        assertEquals("https://a.com", c.tabs[0].displayTitle)
    }
}
