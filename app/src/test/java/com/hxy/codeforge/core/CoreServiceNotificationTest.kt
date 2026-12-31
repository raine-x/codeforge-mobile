package com.hxy.codeforge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 守护 CoreService 常驻通知正文映射、保活/退出边界策略（仅保留设置退出与系统强制停止）、
 * 并发审批 requestCode 隔离、进程级 LiveTransport 状态折叠与衍生子进程树解析。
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
    fun `keep-alive policy keeps kernel alive on swipe-away and only kills on explicit exit`() {
        val coreSrc = listOf(
            File("src/main/java/com/hxy/codeforge/core/CoreService.kt"),
            File("app/src/main/java/com/hxy/codeforge/core/CoreService.kt"),
        ).firstOrNull { it.exists() }?.readText().orEmpty()
        val vmSrc = listOf(
            File("src/main/java/com/hxy/codeforge/ui/ChatViewModel.kt"),
            File("app/src/main/java/com/hxy/codeforge/ui/ChatViewModel.kt"),
        ).firstOrNull { it.exists() }?.readText().orEmpty()

        assertTrue("CoreService.kt 应能被定位读取", coreSrc.isNotEmpty())
        assertTrue(coreSrc.contains("buildNotification(notificationTextFor(_state.value))"))
        assertFalse(coreSrc.contains("buildNotification(\"内核启动中…\")"))
        // 保活契约：START_STICKY + 显式退出落盘守卫 + 划卡不杀内核 + 常驻通知无停止按钮 + 无 Thread.sleep
        assertTrue(coreSrc.contains("return START_STICKY"))
        assertTrue(coreSrc.contains("isKeepAliveEnabled"))
        assertTrue(coreSrc.contains("FOREGROUND_SERVICE_IMMEDIATE"))
        assertTrue(coreSrc.contains("PARTIAL_WAKE_LOCK"))
        assertTrue(coreSrc.contains("superviseRunning.set(false)"))
        assertFalse("通知栏不应提供停止内核按钮", coreSrc.contains("\"停止\", stop"))
        assertFalse("superviseLoop 与握手轮询不应使用 Thread.sleep", coreSrc.contains("Thread.sleep"))
        val onTaskRemovedBody = coreSrc.substringAfter("override fun onTaskRemoved")
            .substringBefore("override fun onDestroy")
        assertFalse("划掉最近任务卡片不得调用 destroyAndAwait", onTaskRemovedBody.contains("destroyAndAwait"))
        assertFalse("划掉最近任务卡片不得调用 stopSelf", onTaskRemovedBody.contains("stopSelf"))
        assertTrue(coreSrc.contains("STOP_FOREGROUND_REMOVE"))
        assertTrue(coreSrc.contains("stopAndAwaitDestroy"))

        // Activity 回收时 ChatViewModel.onCleared 不得断开进程级 WS
        val onClearedBody = vmSrc.substringAfter("override fun onCleared()")
        assertFalse("ViewModel.onCleared 不得断开进程级 transport", onClearedBody.contains("transport?.disconnect()"))
        assertFalse("ViewModel.onCleared 不得置空 LiveTransport.current", onClearedBody.contains("LiveTransport.current = null"))
        assertFalse("ui 层不得直接 import HttpCoreTransport", vmSrc.contains("import com.hxy.codeforge.core.HttpCoreTransport"))
    }

    @Test
    fun `approvalRequestCode isolates concurrent cards and separates allow deny open`() {
        val aAllow = approvalRequestCode("card-alpha", allow = true)
        val aDeny = approvalRequestCode("card-alpha", allow = false)
        val aOpen = approvalOpenRequestCode("card-alpha")
        val bAllow = approvalRequestCode("card-beta", allow = true)
        val bDeny = approvalRequestCode("card-beta", allow = false)

        assertNotEquals(aAllow, aDeny)
        assertNotEquals(aAllow, aOpen)
        assertNotEquals(aDeny, aOpen)
        assertNotEquals(aAllow, bAllow)
        assertNotEquals(aDeny, bDeny)
        assertTrue(aAllow >= 10_000)
        assertTrue(aOpen >= 0x4000_0000)
    }

    @Test
    fun `isPrivateLanIpv4 identifies RFC1918 private networks only`() {
        assertTrue(isPrivateLanIpv4("192.168.1.1"))
        assertTrue(isPrivateLanIpv4("10.0.0.1"))
        assertTrue(isPrivateLanIpv4("172.16.0.1"))
        assertTrue(isPrivateLanIpv4("172.31.255.254"))
        assertFalse(isPrivateLanIpv4("172.32.0.1"))
        assertFalse(isPrivateLanIpv4("223.5.5.5"))
        assertFalse(isPrivateLanIpv4("8.8.8.8"))
    }

    @Test
    fun `LiveTransport recordEvent tracks active running sessions for WakeLock`() {
        LiveTransport.resetForTest()
        assertFalse(LiveTransport.recordEvent(CoreEvent.Busy("s1")))
        assertEquals(setOf("s1"), LiveTransport.activeRunningSessions.value)

        assertFalse(LiveTransport.recordEvent(CoreEvent.Delta("s2", "hi")))
        assertEquals(setOf("s1", "s2"), LiveTransport.activeRunningSessions.value)

        assertTrue(LiveTransport.recordEvent(CoreEvent.Idle("s1")))
        assertEquals(setOf("s2"), LiveTransport.activeRunningSessions.value)

        assertFalse(LiveTransport.recordEvent(CoreEvent.Failure("err", "s2")))
        assertTrue(LiveTransport.activeRunningSessions.value.isEmpty())

        assertFalse(LiveTransport.recordEvent(CoreEvent.Ready(runningSessions = setOf("s3"))))
        assertEquals(setOf("s3"), LiveTransport.activeRunningSessions.value)

        assertFalse(LiveTransport.recordEvent(CoreEvent.Link(connected = false)))
        assertTrue(LiveTransport.activeRunningSessions.value.isEmpty())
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
