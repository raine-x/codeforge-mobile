package com.hxy.codeforge.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.hxy.codeforge.R
import com.hxy.codeforge.model.ApprovalCard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 内核宿主前台服务：拉起 `libcodeforge.so`，监听 `PORT=` 握手并维护保活与退避重启。
 * stdout 排水线程必须与内核进程同寿命，否则缓冲区满后内核阻塞在日志输出；
 * 全天候常驻使用 `specialUse` 前台服务类型以规避 `dataSync` 配额限制（P-005）。
 */
sealed class KernelState {
    data object Starting : KernelState()
    data class Ready(val port: Int) : KernelState()
    data class Failed(val reason: String) : KernelState()
}

class CoreService : LifecycleService() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        activeInstance = this
        ensureChannel()
        val fgType = if (Build.VERSION.SDK_INT >= 34 &&
            applicationInfo.targetSdkVersion >= 34
        ) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        // 每次回前台都会触发 onStartCommand，通知正文需按当前 _state 生成，避免覆盖已有 Ready 文案
        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            buildNotification(notificationTextFor(_state.value)),
            fgType,
        )
        if (intent?.action == ACTION_STOP || appExiting.get()) {
            shuttingDown.set(true)
            lifecycleScope.launch(Dispatchers.IO) {
                KernelProcess.destroyAndAwait(this@CoreService)
                withContext(Dispatchers.Main) {
                    ServiceCompat.stopForeground(this@CoreService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            return START_NOT_STICKY
        }
        shuttingDown.set(false)
        val firstBootstrap = bootstrapped.compareAndSet(false, true)
        if (firstBootstrap) {
            observeState()
            lifecycleScope.launch(Dispatchers.IO) { superviseLoop() }
        }
        if (intent?.action == ACTION_RESTART && !firstBootstrap) {
            lifecycleScope.launch(Dispatchers.IO) { KernelProcess.destroy() }
        }
        // 主动退出或异常杀进程后不应由 AMS 自动复活，重新打开界面时会从 MainActivity 拉起
        return START_NOT_STICKY
    }

    /** 划除最近任务时同步终止内核子进程（SIGTERM 触发内核落盘收敛）。 */
    override fun onTaskRemoved(rootIntent: android.content.Intent?) {
        shuttingDown.set(true)
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        KernelProcess.destroyAndAwait(this)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // onDestroy 时先阻止后续状态推送，再移除前台状态、清理子进程并唤醒停服等待方
        shuttingDown.set(true)
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) }
        KernelProcess.destroy()
        bootstrapped.set(false)
        if (activeInstance === this) activeInstance = null
        val waiter = destroyWaiter
        destroyWaiter = null
        super.onDestroy()
        _state.value = KernelState.Starting
        waiter?.complete(Unit)
    }

    private suspend fun superviseLoop() {
        var backoff = 1_000L
        var restarts = 0
        var readyAtMs = 0L
        while (!shuttingDown.get() && !appExiting.get()) {
            val port = KernelProcess.startAndAwaitHandshake(this)
            if (shuttingDown.get() || appExiting.get()) break
            if (port != null) {
                _state.value = KernelState.Ready(port)
                readyAtMs = System.currentTimeMillis()
                backoff = 1_000L
                restarts = 0
            } else {
                _state.value = KernelState.Failed(
                    "内核进程未就绪${KernelProcess.logTail().take(120)}",
                )
            }

            KernelProcess.exited.first { it }
            if (shuttingDown.get() || appExiting.get()) return

            if (readyAtMs > 0 && System.currentTimeMillis() - readyAtMs > 60_000) {
                restarts = 0
            }
            restarts++
            if (restarts > 5) {
                _state.value = KernelState.Failed("内核反复退出（已试 $restarts 次），已停止重试")
                return
            }
            _state.value = KernelState.Starting
            withContext(Dispatchers.IO) { Thread.sleep(backoff) }
            if (shuttingDown.get() || appExiting.get()) return
            backoff = (backoff * 2).coerceAtMost(8_000L)
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            _state.collect { st ->
                if (shuttingDown.get() || appExiting.get()) return@collect
                getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIF_ID, buildNotification(notificationTextFor(st)))
            }
        }
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val openApp = android.app.PendingIntent.getActivity(
            this, 0,
            Intent(this, com.hxy.codeforge.MainActivity::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val newChat = android.app.PendingIntent.getActivity(
            this, 1,
            Intent(this, com.hxy.codeforge.MainActivity::class.java)
                .setAction(com.hxy.codeforge.MainActivity.ACTION_NEW_CHAT),
            android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = android.app.PendingIntent.getService(
            this, 2,
            Intent(this, CoreService::class.java).setAction(ACTION_STOP),
            android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        return builder
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_menu_add, "新建对话", newChat)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stop)
            .setOngoing(true)
            .build()
    }

    /** 独立容器对象，跨服务生命周期管理子进程句柄、日志排水与退出状态。 */
    private object KernelProcess {
        var process: Process? = null
        var exited = MutableStateFlow(true)
        private var logFile: File? = null

        fun startAndAwaitHandshake(service: CoreService): Int? {
            try {
                val exe = File(service.applicationInfo.nativeLibraryDir, "libcodeforge.so")
                if (!exe.canExecute()) {
                    appendLog("可执行文件不存在或不可执行：$exe")
                    exited.value = true
                    return null
                }
                val configDir = File(service.filesDir, "kernel-config").apply { mkdirs() }
                val workspace = File(service.filesDir, "workspace").apply { mkdirs() }
                val log = File(service.filesDir, "logs").apply { mkdirs() }
                    .resolve("kernel.log")
                    .apply { writeText("") }
                logFile = log

                val dnsServer = systemDns(service)

                val proc = ProcessBuilder(
                    exe.absolutePath,
                    "-config", configDir.absolutePath,
                    "-workdir", workspace.absolutePath,
                    "-no-open",
                )
                    .apply {
                        EnvKit.kernelEnv(service).forEach { (k, v) ->
                            environment()[k] = v
                        }
                        environment()["CODEFORGE_PORT"] = "0"
                        // Android 无 /etc/resolv.conf，需注入系统活动网络的 IPv4 DNS 供内核解析器使用
                        dnsServer?.let { environment()["CODEFORGE_DNS"] = it }
                        environment().remove("PREFIX")
                        redirectErrorStream(true)
                        directory(workspace)
                    }
                    .start()
                process = proc
                exited.value = false

                val handshake = MutableStateFlow<Int?>(null)
                Thread {
                    val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
                    try {
                        while (true) {
                            val line = reader.readLine() ?: break
                            appendLog(line)
                            if (handshake.value == null && line.startsWith("PORT=")) {
                                handshake.value = line.removePrefix("PORT=").trim().toIntOrNull()
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        exited.value = true
                    }
                }.start()

                val deadline = System.currentTimeMillis() + 20_000
                while (System.currentTimeMillis() < deadline) {
                    if (shuttingDown.get() || appExiting.get()) {
                        proc.destroy()
                        exited.value = true
                        return null
                    }
                    if (exited.value) return null
                    handshake.value?.let { return it }
                    Thread.sleep(100)
                }
                proc.destroy()
                exited.value = true
                return null
            } catch (e: Exception) {
                appendLog("启动异常：$e")
                exited.value = true
                return null
            }
        }

        fun destroy() {
            val proc = process
            val pid = proc?.let(::readProcessPid)
            val descendants = pid?.let { findDescendantPids(it) }.orEmpty()
            proc?.destroy()
            process = null
            exited.value = true
            killOtherPids(descendants)
        }

        /** 先发送 SIGTERM 让内核落盘收敛，超时未退则强杀并连带清理衍生子进程。 */
        fun destroyAndAwait(context: android.content.Context? = null, timeoutMs: Long = 800L) {
            val proc = process
            val rootPid = proc?.let(::readProcessPid)
            val descendants = rootPid?.let { findDescendantPids(it) }.orEmpty()
            process = null
            if (proc != null) {
                runCatching { proc.destroy() }
                runCatching {
                    if (!proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        proc.destroyForcibly()
                        proc.waitFor(300L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    }
                }
            }
            val lateDescendants = rootPid?.let { findDescendantPids(it) }.orEmpty()
            val lingering = context?.let { ctx ->
                val prefixes = listOfNotNull(
                    runCatching { ctx.applicationInfo.nativeLibraryDir + "/libcodeforge.so" }.getOrNull(),
                    runCatching { ctx.filesDir.absolutePath + "/" }.getOrNull(),
                )
                findOwnedLingeringPids(android.os.Process.myPid(), prefixes)
            }.orEmpty()
            killOtherPids(descendants + lateDescendants + lingering)
            exited.value = true
        }

        private fun killOtherPids(pids: List<Int>) {
            val self = android.os.Process.myPid()
            pids.distinct().filter { it > 1 && it != self }.forEach { pid ->
                runCatching { android.os.Process.killProcess(pid) }
            }
        }

        fun logTail(): String {
            val f = logFile ?: return ""
            if (!f.exists()) return ""
            return f.readLines().takeLast(3).joinToString(" / ")
        }

        private fun appendLog(text: String) {
            runCatching { logFile?.appendText(text + "\n") }
        }
    }

    companion object {
        private const val CHANNEL_ID = "codeforge.core"
        private const val DONE_CHANNEL_ID = "codeforge.done"
        private const val APPROVAL_CHANNEL_ID = "codeforge.approval"
        private const val NOTIF_ID = 1001
        private const val APPROVAL_NOTIF_ID = 1002
        const val ACTION_STOP = "com.hxy.codeforge.core.STOP"
        const val ACTION_RESTART = "com.hxy.codeforge.core.RESTART"
        const val ACTION_APPROVAL_DECIDE = "com.hxy.codeforge.core.APPROVAL_DECIDE"
        const val EXTRA_APPROVAL_ID = "com.hxy.codeforge.core.APPROVAL_ID"
        const val EXTRA_APPROVAL_ALLOWED = "com.hxy.codeforge.core.APPROVAL_ALLOWED"

        fun isAppExiting(): Boolean = appExiting.get()

        /** 使用 startForegroundService 拉起，避免超后备重试窗口时因后台限制抛异常。 */
        fun restart(context: android.content.Context) {
            appExiting.set(false)
            shuttingDown.set(false)
            val intent = android.content.Intent(context, CoreService::class.java)
                .setAction(ACTION_RESTART)
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        /** 主动停掉内核子进程、衍生 proot 子进程与前台服务，并等待 onDestroy 完成后再返还主线程杀进程。 */
        suspend fun stopAndAwaitDestroy(context: android.content.Context, timeoutMs: Long = 1_500L) {
            appExiting.set(true)
            shuttingDown.set(true)
            withContext(Dispatchers.IO) {
                KernelProcess.destroyAndAwait(context)
            }
            val hasActive = activeInstance != null
            val waiter = if (hasActive) CompletableDeferred<Unit>().also { destroyWaiter = it } else null
            withContext(Dispatchers.Main) {
                activeInstance?.let { svc ->
                    runCatching { ServiceCompat.stopForeground(svc, ServiceCompat.STOP_FOREGROUND_REMOVE) }
                    runCatching { svc.stopSelf() }
                }
                runCatching { context.stopService(Intent(context, CoreService::class.java)) }
                runCatching {
                    context.stopService(Intent(context, com.hxy.codeforge.phone.PhoneMediaService::class.java))
                }
            }
            if (waiter != null) {
                withTimeoutOrNull(timeoutMs) { waiter.await() }
                if (destroyWaiter === waiter) destroyWaiter = null
            }
            clearAllNotifications(context)
        }

        /** 非挂起方式立即请求停服与清进程。 */
        fun stopNow(context: android.content.Context) {
            appExiting.set(true)
            shuttingDown.set(true)
            KernelProcess.destroyAndAwait(context)
            activeInstance?.let { svc ->
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    runCatching { ServiceCompat.stopForeground(svc, ServiceCompat.STOP_FOREGROUND_REMOVE) }
                    runCatching { svc.stopSelf() }
                }
            }
            runCatching { context.stopService(Intent(context, CoreService::class.java)) }
            runCatching {
                context.stopService(Intent(context, com.hxy.codeforge.phone.PhoneMediaService::class.java))
            }
            clearAllNotifications(context)
        }

        private fun clearAllNotifications(context: android.content.Context) {
            cancelAllApprovalNotifications(context)
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
                context.getSystemService(NotificationManager::class.java)?.cancelAll()
            }
        }

        private val _state = MutableStateFlow<KernelState>(KernelState.Starting)
        val state: StateFlow<KernelState> = _state.asStateFlow()

        private val bootstrapped = AtomicBoolean(false)
        private val shuttingDown = AtomicBoolean(false)
        private val appExiting = AtomicBoolean(false)

        @Volatile
        private var activeInstance: CoreService? = null

        @Volatile
        private var destroyWaiter: CompletableDeferred<Unit>? = null

        /** 后台任务/会话完成时投递系统通知（使用 DEFAULT 独立渠道，点击回跳指定会话）。 */
        fun postDoneNotification(
            context: android.content.Context,
            title: String,
            body: String,
            sessionId: String,
        ) {
            runCatching {
                val mgr = context.getSystemService(android.app.NotificationManager::class.java) ?: return
                if (mgr.getNotificationChannel(DONE_CHANNEL_ID) == null) {
                    mgr.createNotificationChannel(
                        android.app.NotificationChannel(
                            DONE_CHANNEL_ID,
                            "任务完成",
                            android.app.NotificationManager.IMPORTANCE_DEFAULT,
                        ),
                    )
                }
                val open = android.app.PendingIntent.getActivity(
                    context, 3,
                    android.content.Intent(context, com.hxy.codeforge.MainActivity::class.java)
                        .putExtra(com.hxy.codeforge.MainActivity.EXTRA_SESSION_ID, sessionId),
                    android.app.PendingIntent.FLAG_IMMUTABLE or
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val builder = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    android.app.Notification.Builder(context, DONE_CHANNEL_ID)
                } else {
                    @Suppress("DEPRECATION")
                    android.app.Notification.Builder(context)
                }
                val notif = builder
                    .setContentTitle(title)
                    .setContentText(body)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build()
                mgr.notify(System.currentTimeMillis().toInt(), notif)
            }
        }

        /**
         * 应用在后台时通过 HIGH 渠道投递待审批通知（按 `card.id` 打 tag 隔离多并发卡），
         * 按钮经 [ApprovalReceiver] 走当前活动 WS 提交决定，仅由代码路径显式撤销。
         */
        fun postApprovalNotification(
            context: android.content.Context,
            card: ApprovalCard,
            sessionId: String,
        ) {
            runCatching {
                val mgr = context.getSystemService(NotificationManager::class.java) ?: return
                if (mgr.getNotificationChannel(APPROVAL_CHANNEL_ID) == null) {
                    mgr.createNotificationChannel(
                        NotificationChannel(
                            APPROVAL_CHANNEL_ID,
                            context.getString(R.string.notif_approval_channel),
                            NotificationManager.IMPORTANCE_HIGH,
                        ),
                    )
                }
                val decide = { allow: Boolean, requestCode: Int ->
                    android.app.PendingIntent.getBroadcast(
                        context, requestCode,
                        Intent(context, ApprovalReceiver::class.java)
                            .setAction(ACTION_APPROVAL_DECIDE)
                            .putExtra(EXTRA_APPROVAL_ID, card.id)
                            .putExtra(EXTRA_APPROVAL_ALLOWED, allow),
                        android.app.PendingIntent.FLAG_IMMUTABLE or
                            android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                }
                val open = android.app.PendingIntent.getActivity(
                    context, 4,
                    Intent(context, com.hxy.codeforge.MainActivity::class.java)
                        .putExtra(com.hxy.codeforge.MainActivity.EXTRA_SESSION_ID, sessionId),
                    android.app.PendingIntent.FLAG_IMMUTABLE or
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val text = card.action.ifBlank { card.tool } +
                    (card.subagentId?.let { " · 子任务 $it" } ?: "")
                val big = listOf(text, card.reason, card.detail)
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
                val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Notification.Builder(context, APPROVAL_CHANNEL_ID)
                } else {
                    @Suppress("DEPRECATION")
                    Notification.Builder(context)
                        .setPriority(Notification.PRIORITY_HIGH)
                }
                val notif = builder
                    .setContentTitle("需要你的批准")
                    .setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(big))
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentIntent(open)
                    .addAction(android.R.drawable.checkbox_on_background, "批准", decide(true, 5))
                    .addAction(android.R.drawable.ic_menu_close_clear_cancel, "拒绝", decide(false, 6))
                    .setAutoCancel(false)
                    .build()
                // requestCode 需与其它 PendingIntent 错开，避免 UPDATE_CURRENT 互相覆盖
                mgr.notify(card.id, APPROVAL_NOTIF_ID, notif)
            }
        }

        fun cancelApprovalNotification(context: android.content.Context, approvalId: String) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)
                    ?.cancel(approvalId, APPROVAL_NOTIF_ID)
            }
        }

        fun cancelAllApprovalNotifications(context: android.content.Context) {
            runCatching {
                val mgr = context.getSystemService(NotificationManager::class.java) ?: return
                mgr.activeNotifications
                    .filter { it.id == APPROVAL_NOTIF_ID }
                    .forEach { mgr.cancel(it.tag, it.id) }
            }
        }
    }
}

internal fun notificationTextFor(state: KernelState): String = when (state) {
    is KernelState.Starting -> "内核启动中…"
    is KernelState.Ready -> "内核运行中 · 127.0.0.1:${state.port}"
    is KernelState.Failed -> "内核异常：${state.reason.take(60)}"
}

/** 获取首个 IPv4 DNS 地址（过滤带接口作用域后缀的 IPv6 地址，避免内核拼地址报错）。 */
private fun systemDns(service: android.app.Service): String? = runCatching {
    val cm = service.getSystemService(android.net.ConnectivityManager::class.java) ?: return null
    val net = cm.activeNetwork ?: return null
    val props = cm.getLinkProperties(net) ?: return null
    props.dnsServers.firstOrNull { it is java.net.Inet4Address }?.hostAddress
}.getOrNull()

private fun readProcessPid(proc: Process): Int? = runCatching {
    val viaMethod = runCatching {
        Process::class.java.getMethod("pid").invoke(proc) as? Number
    }.getOrNull()?.toInt()
    if (viaMethod != null && viaMethod > 0) return@runCatching viaMethod
    var cls: Class<*>? = proc.javaClass
    while (cls != null) {
        val field = runCatching { cls.getDeclaredField("pid") }.getOrNull()
        if (field != null) {
            field.isAccessible = true
            val v = (field.get(proc) as? Number)?.toInt()
            if (v != null && v > 0) return@runCatching v
        }
        cls = cls.superclass
    }
    null
}.getOrNull()

/** 扫描 `/proc/<pid>/stat`（使用 `lastIndexOf(')')` 兼容含空格与括号的进程名）并广度收集衍生子进程 PID。 */
internal fun findDescendantPids(rootPid: Int, procDir: File = File("/proc")): List<Int> {
    if (rootPid <= 0 || !procDir.isDirectory) return emptyList()
    val children = HashMap<Int, MutableList<Int>>()
    procDir.listFiles()?.forEach { entry ->
        val pid = entry.name.toIntOrNull() ?: return@forEach
        if (!entry.isDirectory) return@forEach
        val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: return@forEach
        val rparen = stat.lastIndexOf(')')
        if (rparen <= 0 || rparen + 2 >= stat.length) return@forEach
        val after = stat.substring(rparen + 2).trimStart()
        val parts = after.split(' ', limit = 3)
        val ppid = parts.getOrNull(1)?.toIntOrNull() ?: return@forEach
        children.getOrPut(ppid) { mutableListOf() }.add(pid)
    }
    val result = ArrayList<Int>()
    val visited = HashSet<Int>()
    val queue = ArrayDeque<Int>()
    queue.addLast(rootPid)
    visited.add(rootPid)
    while (queue.isNotEmpty()) {
        val cur = queue.removeFirst()
        children[cur].orEmpty().forEach { child ->
            if (visited.add(child)) {
                result.add(child)
                queue.addLast(child)
            }
        }
    }
    return result
}

/** 检索同 UID 且命令行前缀命中本应用私有路径的残留子进程，避免脱离父进程树的 proot/内核残留。 */
internal fun findOwnedLingeringPids(
    myPid: Int,
    pathPrefixes: List<String>,
    procDir: File = File("/proc"),
): List<Int> {
    if (pathPrefixes.isEmpty() || !procDir.isDirectory) return emptyList()
    val out = ArrayList<Int>()
    procDir.listFiles()?.forEach { entry ->
        val pid = entry.name.toIntOrNull() ?: return@forEach
        if (pid <= 1 || pid == myPid || !entry.isDirectory) return@forEach
        val raw = runCatching { File(entry, "cmdline").readBytes() }.getOrNull() ?: return@forEach
        if (raw.isEmpty()) return@forEach
        val argv0 = String(raw, Charsets.UTF_8).substringBefore('\u0000')
        if (argv0.isNotEmpty() && pathPrefixes.any { argv0.startsWith(it) }) {
            out.add(pid)
        }
    }
    return out
}
