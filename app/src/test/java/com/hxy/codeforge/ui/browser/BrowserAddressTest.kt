package com.hxy.codeforge.ui.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 右栏地址栏 / 浏览器围栏地址解析：网址、裸域名补 https、本地绝对/相对路径、file:// 与纯文本拒绝。 */
class BrowserAddressTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `http and https become url targets`() {
        val http = parseBrowserAddress("http://example.com/a?b=1")
        assertTrue(http is BrowserTarget.Url)
        assertEquals("http://example.com/a?b=1", (http as BrowserTarget.Url).url)

        val https = parseBrowserAddress("  https://codeforge.local/x  ")
        assertTrue(https is BrowserTarget.Url)
        assertEquals("https://codeforge.local/x", (https as BrowserTarget.Url).url)
    }

    @Test
    fun `bare domains default to https`() {
        val baidu = parseBrowserAddress("baidu.com") as BrowserTarget.Url
        assertEquals("https://baidu.com", baidu.url)

        val www = parseBrowserAddress("www.baidu.com/s?wd=test") as BrowserTarget.Url
        assertEquals("https://www.baidu.com/s?wd=test", www.url)

        val lo = parseBrowserAddress("127.0.0.1:8080/a") as BrowserTarget.Url
        assertEquals("http://127.0.0.1:8080/a", lo.url)
    }

    @Test
    fun `plain text is rejected instead of treated as a file`() {
        assertNull(parseBrowserAddress("百度"))
        assertNull(parseBrowserAddress("hello world"))
    }

    @Test
    fun `blank input yields null`() {
        assertNull(parseBrowserAddress("   "))
        assertNull(parseBrowserAddress(""))
    }

    @Test
    fun `workspace relative path joins root and keeps file title`() {
        val t = parseBrowserAddress("demo/index.html", "/data/workspace/p1")
        assertTrue(t is BrowserTarget.File)
        val f = t as BrowserTarget.File
        assertEquals("/data/workspace/p1/demo/index.html", f.path)
        assertEquals("index.html", f.title)
    }

    @Test
    fun `existing workspace file wins over bare domain lookalike`() {
        val root = tmp.newFolder("ws")
        val page = java.io.File(root, "index.html").apply { writeText("<html></html>") }
        val t = parseBrowserAddress("index.html", root.absolutePath)
        assertTrue(t is BrowserTarget.File)
        assertEquals(page.absolutePath, (t as BrowserTarget.File).path)
    }

    @Test
    fun `absolute and windows paths stay untouched`() {
        val abs = parseBrowserAddress("/sdcard/Download/a.html", "/data/workspace") as BrowserTarget.File
        assertEquals("/sdcard/Download/a.html", abs.path)

        val win = parseBrowserAddress("D:\\docs\\page.html", "/data/workspace") as BrowserTarget.File
        assertEquals("D:\\docs\\page.html", win.path)
        assertEquals("page.html", win.title)
    }

    @Test
    fun `file scheme strips one leading slash before drive letters`() {
        val drive = parseBrowserAddress("file:///C:/tmp/page.html") as BrowserTarget.File
        assertEquals("C:/tmp/page.html", drive.path)

        val unix = parseBrowserAddress("file:///sdcard/page.html") as BrowserTarget.File
        assertEquals("/sdcard/page.html", unix.path)
    }
}
