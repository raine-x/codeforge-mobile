package com.hxy.codeforge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 守护 CoreService 常驻通知正文映射、退出停服策略与衍生子进程树解析。
 */
class CoreServiceNotificationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `notificationTextFor maps each KernelState accurately`() {
        assertEquals("内核启动中…", notificationTextFor(KernelState.Starting))
        assertEquals("内核运行中 · 127.0.0.1:43210", notificationTextFor(KernelState.Ready(43210)))

        val longReason = "x".repeat(100)
        assertEquals("内核异常：${"x".repeat(60)}", notificationTextFor(KernelState.Failed(longReason)))
    }

    @Test
    fun `onStartCommand uses live state and non-sticky restart policy`() {
        val src = listOf(
            File("src/main/java/com/hxy/codeforge/core/CoreService.kt"),
            File("app/src/main/java/com/hxy/codeforge/core/CoreService.kt"),
        ).firstOrNull { it.exists() }?.readText().orEmpty()

        assertTrue("CoreService.kt 应能被定位读取", src.isNotEmpty())
        assertTrue(src.contains("buildNotification(notificationTextFor(_state.value))"))
        assertFalse(src.contains("buildNotification(\"内核启动中…\")"))
        assertTrue(src.contains("bootstrapped.set(false)"))
        assertFalse("CoreService 不得返回 START_STICKY 否则杀进程后会被 AMS 复活", src.contains("START_STICKY"))
        assertTrue(src.contains("STOP_FOREGROUND_REMOVE"))
        assertTrue(src.contains("stopAndAwaitDestroy"))
    }

    @Test
    fun `findDescendantPids handles spaced comm names and multi-level trees`() {
        val proc = tmp.newFolder("proc")
        fun writeStat(pid: Int, comm: String, ppid: Int) {
            val d = File(proc, pid.toString()).apply { mkdirs() }
            File(d, "stat").writeText("$pid ($comm) S $ppid 1 1 0 -1 0 0 0")
        }
        writeStat(100, "libcodeforge.so", 50)
        writeStat(101, "sh", 100)
        writeStat(102, "proot (arm64) v5", 101)
        writeStat(103, "python3 worker", 102)
        writeStat(200, "other", 1)

        val descendants = findDescendantPids(100, procDir = proc).sorted()
        assertEquals(listOf(101, 102, 103), descendants)
    }

    @Test
    fun `findOwnedLingeringPids matches only same-app binaries and skips self`() {
        val proc = tmp.newFolder("proc-own")
        fun writeCmd(pid: Int, argv: String) {
            val d = File(proc, pid.toString()).apply { mkdirs() }
            File(d, "cmdline").writeBytes(argv.toByteArray(Charsets.UTF_8))
        }
        val appLib = "/data/app/com.hxy.codeforge/lib/arm64/libcodeforge.so"
        val appFiles = "/data/user/0/com.hxy.codeforge/files/"
        writeCmd(10, "$appLib\u0000-no-open\u0000")
        writeCmd(20, "${appFiles}usr/bin/proot\u0000-0\u0000")
        writeCmd(30, "/system/bin/sh\u0000")
        writeCmd(40, "$appLib\u0000-config\u0000")

        val matched = findOwnedLingeringPids(
            myPid = 10,
            pathPrefixes = listOf(appLib, appFiles),
            procDir = proc,
        ).sorted()
        assertEquals(listOf(20, 40), matched)
    }
}
