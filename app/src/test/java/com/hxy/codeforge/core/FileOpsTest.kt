package com.hxy.codeforge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

/** EnvKit 文件批量原语：复制/移动边界与多条目 zip 打包。 */
class FileOpsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `copyEntryTo copies a directory recursively and de-duplicates names`() {
        val root = tmp.newFolder("root")
        val dest = File(root, "dest").apply { mkdirs() }
        val src = File(root, "folder").apply { mkdirs() }
        File(src, "a.txt").writeText("hello")
        File(src, "sub").mkdirs()
        File(src, "sub/b.txt").writeText("world")

        val first = EnvKit.copyEntryTo(src, dest)
        assertNotNull(first)
        assertEquals("folder", first!!.name)
        assertEquals("hello", File(first, "a.txt").readText())
        assertEquals("world", File(first, "sub/b.txt").readText())
        assertTrue("源目录仍在", src.exists())

        val second = EnvKit.copyEntryTo(src, dest)
        assertNotNull(second)
        assertEquals("folder-2", second!!.name)
    }

    @Test
    fun `copyEntryTo refuses copying a directory into itself or its child`() {
        val root = tmp.newFolder("root")
        val src = File(root, "folder").apply { mkdirs() }
        val child = File(src, "child").apply { mkdirs() }
        assertNull(EnvKit.copyEntryTo(src, src))
        assertNull(EnvKit.copyEntryTo(src, child))
    }

    @Test
    fun `moveEntryTo moves into target dir and skips same parent or own subtree`() {
        val root = tmp.newFolder("root")
        val dest = File(root, "dest").apply { mkdirs() }
        val srcDir = File(root, "work").apply { mkdirs() }
        val file = File(srcDir, "note.txt").apply { writeText("x") }

        assertNull("原地移动应跳过", EnvKit.moveEntryTo(file, srcDir))
        val moved = EnvKit.moveEntryTo(file, dest)
        assertNotNull(moved)
        assertFalse(file.exists())
        assertEquals("x", moved!!.readText())

        val dir = File(root, "tree").apply { mkdirs() }
        File(dir, "inside.txt").writeText("y")
        assertNull("目录不能移进自己", EnvKit.moveEntryTo(dir, dir))
        val childDir = File(dir, "nested").apply { mkdirs() }
        assertNull("目录不能移进自己的子目录", EnvKit.moveEntryTo(dir, childDir))

        // 重名与特殊文件名：保留原文件名，重名只在扩展名前加序号
        val odd = File(root, "a.b.c.txt").apply { writeText("odd") }
        assertEquals("a.b.c.txt", EnvKit.copyEntryTo(odd, dest)!!.name)
        assertEquals("a.b.c-2.txt", EnvKit.copyEntryTo(odd, dest)!!.name)
    }

    @Test
    fun `zipEntriesTo packs files and folder trees with unique names`() {
        val root = tmp.newFolder("ziproot")
        val a = File(root, "a.txt").apply { writeText("A") }
        val dir = File(root, "pics").apply { mkdirs() }
        File(dir, "1.png").writeText("P1")
        val out = File(root, "out.zip")

        assertTrue(EnvKit.zipEntriesTo(listOf(a, dir), out))
        ZipFile(out).use { zip ->
            val names = zip.entries().toList().map { it.name }.toSet()
            assertTrue(names.contains("a.txt"))
            assertTrue(names.contains("pics/1.png"))
            assertEquals("A", zip.getInputStream(zip.getEntry("a.txt")).bufferedReader().readText())
        }
        assertFalse("不存在的条目不应写入", EnvKit.zipEntriesTo(listOf(File(root, "missing")), File(root, "out2.zip")))
    }

    @Test
    fun `isSameOrInside distinguishes nested and sibling paths`() {
        val root = tmp.newFolder("ins")
        val parent = File(root, "workspace").apply { mkdirs() }
        val child = File(parent, "sub").apply { mkdirs() }
        val sibling = File(root, "workspace2").apply { mkdirs() }
        assertTrue(EnvKit.isSameOrInside(parent, parent))
        assertTrue(EnvKit.isSameOrInside(child, parent))
        assertFalse(EnvKit.isSameOrInside(sibling, parent))
    }
}
