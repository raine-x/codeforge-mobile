package com.hxy.codeforge.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具入参路径提取的回归测试（历史工具卡 diff 回放的查询维度）。
 *
 * 内核 `/api/diff` 按「会话 + 路径」查询，路径只能从工具入参里取。
 */
class ToolReplayPathTest {

    @Test
    fun `从工具入参里取出 path`() {
        assertEquals("src/main.go", toolInputPath("""{"path":"src/main.go","content":"x"}"""))
    }

    @Test
    fun `Windows 风格的反斜杠路径原样保留`() {
        assertEquals("""C:\proj\a.txt""", toolInputPath("""{"path":"C:\\proj\\a.txt"}"""))
    }

    @Test
    fun `file_path 作为备用键`() {
        assertEquals("/sdcard/a.txt", toolInputPath("""{"file_path":"/sdcard/a.txt"}"""))
    }

    @Test
    fun `没有路径时返回空串`() {
        assertEquals("", toolInputPath(null))
        assertEquals("", toolInputPath(""))
        assertEquals("", toolInputPath("""{"command":"ls"}"""))
    }

    @Test
    fun `只有写类工具才算会改文件`() {
        assertTrue(isFileMutatingTool("write_file"))
        assertTrue(isFileMutatingTool("edit_file"))
        assertTrue(isFileMutatingTool("delete_file"))
        assertTrue(isFileMutatingTool("oss.write_file"))
        assertFalse(isFileMutatingTool("read_file"))
        assertFalse(isFileMutatingTool("run_command"))
        assertFalse(isFileMutatingTool(null))
    }
}
