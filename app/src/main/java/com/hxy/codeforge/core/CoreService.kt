package com.hxy.codeforge.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.hxy.codeforge.R
import com.hxy.codeforge.model.ApprovalCard
import com.hxy.codeforge.netinspect.NetTrafficStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 内核宿主前台服务：拉起 `libcodeforge.so`，监听 `PORT=` 握手并维护进程级保活、断网 DNS 自愈、
 * 按需 `PARTIAL_WAKE_LOCK` 与无 UI 后台态通知兜底。
 *
 * 退出边界（仅允许两种方式终止）：
 * 1. 用户在「设置 → 退出 CodeForge」主动自杀（落盘 `keepalive_enabled=false` + `appExiting=true`）；
 * 2. 用户在 Android 系统「应用详情 → 强制停止」。
 * 划掉最近任务卡片（`onTaskRemoved`）与低内存重建均保持内核与传输链路持续运行。
 */
sealed class KernelState {
    data object Starting : KernelState()
    data class Ready(val port: Int) : KernelState()
    data class Failed(val reason: String) : KernelState()
}

class CoreService : LifecycleService() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var transportObserverJob: Job? = null
    private var observedTransportPort: Int = -1
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val lastDnsRestartMs = AtomicLong(0L)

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
        // 每次启动/复活都先提升为前台服务，通知正文按当前 _state 实时生成
        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            buildNotification(notificationTextFor(_state.value)),
            fgType,
        )

        val isSystemRevival = intent == null
        val explicitExit = appExiting.get() || (isSystemRevival && !isKeepAliveEnabled(this))
        if (explicitExit) {
            shuttingDown.set(true)
            releaseWakeLock()
            lifecycleScope.launch(Dispatchers.IO) {
                KernelProcess.destroyAndAwait(this@CoreService)
                withContext(Dispatchers.Main) {
                    ServiceCompat.stopForeground(this@CoreService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            return START_NOT_STICKY
        }

        // 非主动退出路径一律保持保活标记为 true，避免历史残留状态阻断复活
        if (!isSystemRevival) {
            setKeepAliveEnabled(this, enabled = true, sync = false)
        }
        shuttingDown.set(false)
        registerNetworkCallbackIfNeeded()

        if (observeStarted.compareAndSet(false, true)) {
            observeState()
            observeWakeLockNeed()
            observeHeadlessTrafficWatch()
        }

        val isManualRestart = intent?.action == ACTION_RESTART
        if (superviseRunning.compareAndSet(false, true)) {
            manualRestartRequested.set(false)
            _state.value = KernelState.Starting
            lifecycleScope.launch(Dispatchers.IO) { superviseLoop() }
        } else if (isManualRestart) {
            // 监督协程仍在运行：重置重试计数并终止当前内核以触发立刻重启
            manualRestartRequested.set(true)
            lifecycleScope.launch(Dispatchers.IO) { KernelProcess.destroy() }
        }

        // 返回 START_STICKY：非「设置退出」与非「系统强制停止」的后台回收后，由系统自动复活内核保活
        return START_STICKY
    }

    /**
     * 划掉最近任务卡片不杀死内核与前台服务（杀死入口仅保留「设置退出」与「系统强制停止」）。
     * 同时不在主线程做任何阻塞操作，彻底避免划卡 ANR。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "onTaskRemoved: keeping CoreService and kernel alive in background")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        shuttingDown.set(true)
        unregisterNetworkCallback()
        transportObserverJob?.cancel()
        transportObserverJob = null
        observedTransportPort = -1
        releaseWakeLock()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) }
        KernelProcess.destroy()
        observeStarted.set(false)
        superviseRunning.set(false)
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
        try {
            while (!shuttingDown.get() && !appExiting.get()) {
                if (manualRestartRequested.compareAndSet(true, false)) {
                    restarts = 0
                    backoff = 1_000L
                }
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

                if (manualRestartRequested.compareAndSet(true, false)) {
                    restarts = 0
                    backoff = 1_000L
                    _state.value = KernelState.Starting
                    continue
                }
                if (readyAtMs > 0 && System.currentTimeMillis() - readyAtMs > 60_000) {
                    restarts = 0
                }
                restarts++
                if (restarts > 5) {
                    _state.value = KernelState.Failed("内核反复退出（已试 $restarts 次），已停止重试")
                    return
                }
                _state.value = KernelState.Starting
                delay(backoff)
                if (shuttingDown.get() || appExiting.get()) return
                backoff = (backoff * 2).coerceAtMost(8_000L)
            }
        } finally {
            // 退出监督循环必须归位标记，确保用户点击「重试内核」或再次拉起时能重新进入循环（避免永久假死）
            superviseRunning.set(false)
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            _state.collect { st ->
                if (shuttingDown.get() || appExiting.get()) return@collect
                getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIF_ID, buildNotification(notificationTextFor(st)))
                if (st is KernelState.Ready) {
                    attachProcessTransport(st.port)
                }
            }
        }
    }

    /**
     * 在服务进程级维持 `LiveTransport` 长连接并兜底消费事件：
     * - 维护活跃运行会话集合，驱动按需 `PARTIAL_WAKE_LOCK`；
     * - 当 `MainActivity` 被回收（`!LiveTransport.uiAttached`）时，继续投递后台审批通知与任务完成通知。
     */
    private fun attachProcessTransport(port: Int) {
        if (observedTransportPort == port && transportObserverJob?.isActive == true) return
        val transport = LiveTransport.ensureConnected(port)
        observedTransportPort = port
        transportObserverJob?.cancel()
        transportObserverJob = lifecycleScope.launch {
            transport.events.collect { ev ->
                val justFinished = LiveTransport.recordEvent(ev)
                if (ev is CoreEvent.Link && !ev.connected) {
                    cancelAllApprovalNotifications(this@CoreService)
                }
                if (LiveTransport.uiAttached || !LiveTransport.notifyEnabled) return@collect
                when (ev) {
                    is CoreEvent.ApprovalRequested -> {
                        val sid = ev.sessionId.ifBlank { LiveTransport.activeSessionId }
                        postApprovalNotification(this@CoreService, ev.card, sid)
                    }
                    is CoreEvent.ApprovalResolved -> {
                        cancelApprovalNotification(this@CoreService, ev.approvalId)
                    }
                    is CoreEvent.ApprovalTimedOut -> {
                        cancelApprovalNotification(this@CoreService, ev.approvalId)
                    }
                    is CoreEvent.Idle -> {
                        if (justFinished) {
                            val sid = ev.sessionId.ifBlank { LiveTransport.activeSessionId }
                            postDoneNotification(this@CoreService, "任务已完成", "点击回到 CodeForge 查看结果", sid)
                        }
                    }
                    is CoreEvent.Failure -> {
                        val sid = ev.sessionId.ifBlank { LiveTransport.activeSessionId }
                        postDoneNotification(
                            this@CoreService,
                            "后台任务出错",
                            ev.message.ifBlank { "点击回到 CodeForge 查看详情" }.take(80),
                            sid,
                        )
                    }
                    else -> Unit
                }
            }
        }
    }

    /** 按需持有 CPU WakeLock：仅在内核握手或存在活跃运行会话时持有，全部空闲自动释放以兼顾续航。 */
    private fun observeWakeLockNeed() {
        lifecycleScope.launch {
            combine(_state, LiveTransport.activeRunningSessions) { st, running ->
                st is KernelState.Starting || running.isNotEmpty()
            }.distinctUntilChanged().collect { needLock ->
                if (needLock && !shuttingDown.get() && !appExiting.get()) {
                    acquireWakeLock()
                } else {
                    releaseWakeLock()
                }
            }
        }
    }

    /**
     * 无 UI 后台兜底持续流量分析：当 `MainActivity` 被系统回收但用户开启了 `@流量分析` 持续监测时，
     * 借助共享游标 `NetTrafficStore.lastAutoAnalyzedFlowId` 继续按 8 秒批次触发增量分析，防止后台断档。
     */
    private fun observeHeadlessTrafficWatch() {
        lifecycleScope.launch {
            var batchJob: Job? = null
            NetTrafficStore.flowEvents.collect {
                if (LiveTransport.uiAttached) return@collect
                val tState = NetTrafficStore.state.value
                if (!tState.running || !tState.continuousAiWatch) return@collect
                if (batchJob?.isActive == true) return@collect
                batchJob = lifecycleScope.launch {
                    delay(8_000L)
                    if (LiveTransport.uiAttached) return@launch
                    val nowState = NetTrafficStore.state.value
                    if (!nowState.running || !nowState.continuousAiWatch) return@launch
                    val transport = LiveTransport.current ?: return@launch
                    if (!transport.isConnected || LiveTransport.activeRunningSessions.value.isNotEmpty()) return@launch
                    val prevId = NetTrafficStore.lastAutoAnalyzedFlowId.get()
                    val newFlows = NetTrafficStore.listFlows(
                        appQuery = nowState.watchAppFilter,
                        hostQuery = nowState.watchHostFilter,
                        sinceFlowId = prevId,
                        limit = 40,
                    )
                    if (newFlows.isEmpty()) return@launch
                    val nextCursor = maxOf(nowState.latestFlowId, newFlows.maxOf { it.id })
                    if (!NetTrafficStore.lastAutoAnalyzedFlowId.compareAndSet(prevId, nextCursor)) return@launch
                    val filterParts = buildList {
                        if (nowState.watchAppFilter.isNotBlank()) add("app_query=\"${nowState.watchAppFilter}\"")
                        if (nowState.watchHostFilter.isNotBlank()) add("host_query=\"${nowState.watchHostFilter}\"")
                    }
                    val filterHint = if (filterParts.isEmpty()) "" else "，${filterParts.joinToString("，")}"
                    val prompt = "@traffic 持续监测增量报告：请调用 traffic.net_traffic_inspect(action=\"list_flows\", since_flow_id=$prevId$filterHint) 分析刚新增的 ${newFlows.size} 条流量及异常变化"
                    transport.sendMessageTo(
                        LiveTransport.activeSessionId,
                        prompt,
                        options = MessageOptions(thinking = LiveTransport.defaultThinking),
                    )
                }
            }
        }
    }

    private fun registerNetworkCallbackIfNeeded() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                maybeRefreshDnsOnIdleNetworkSwitch(linkProperties)
            }
        }
        runCatching {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        }
    }

    /**
     * 当内核启动时绑定了局域网私有 DNS（如 Wi-Fi 192.168.x.1），切到 5G 或其他网络后会失效；
     * 仅在内核**严格空闲**（无任何运行中会话）且距上次切换超过 20 秒时静默平滑重启以刷新 `CODEFORGE_DNS`。
     */
    private fun maybeRefreshDnsOnIdleNetworkSwitch(props: LinkProperties) {
        if (shuttingDown.get() || appExiting.get()) return
        if (_state.value !is KernelState.Ready) return
        if (LiveTransport.activeRunningSessions.value.isNotEmpty()) return
        val prevDns = KernelProcess.lastInjectedDns ?: return
        if (!isPrivateLanIpv4(prevDns)) return
        val nextDns = props.dnsServers.firstOrNull { it is Inet4Address }?.hostAddress ?: return
        if (nextDns == prevDns) return
        val now = System.currentTimeMillis()
        val last = lastDnsRestartMs.get()
        if (now - last < 20_000L) return
        if (lastDnsRestartMs.compareAndSet(last, now)) {
            Log.i(TAG, "Active IPv4 DNS changed ($prevDns -> $nextDns) while idle; refreshing kernel DNS")
            manualRestartRequested.set(true)
            lifecycleScope.launch(Dispatchers.IO) { KernelProcess.destroy() }
        }
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CodeForge:CoreActive").apply {
                setReferenceCounted(false)
                wakeLock = this
            }
            if (!wl.isHeld) {
                wl.acquire(WAKELOCK_TIMEOUT_MS)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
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
        // 常驻通知不放「停止」按钮：仅允许「设置 → 退出 CodeForge」或「系统应用详情 → 强制停止」终止进程
        return builder
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_menu_add, "新建对话", newChat)
            .setOngoing(true)
            .build()
    }

    /** 独立容器对象，跨服务生命周期管理子进程句柄、日志排水与退出状态。 */
    private object KernelProcess {
        @Volatile var process: Process? = null
        @Volatile var lastInjectedDns: String? = null
        var exited = MutableStateFlow(true)
        private var logFile: File? = null

        suspend fun startAndAwaitHandshake(service: CoreService): Int? {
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
                lastInjectedDns = dnsServer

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
                Thread({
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
                }, "cf-kernel-stdout").apply {
                    isDaemon = true
                    start()
                }

                val deadline = System.currentTimeMillis() + 20_000
                while (System.currentTimeMillis() < deadline) {
                    if (shuttingDown.get() || appExiting.get()) {
                        proc.destroy()
                        exited.value = true
                        return null
                    }
                    if (exited.value) return null
                    handshake.value?.let { return it }
                    delay(100)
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
        fun destroyAndAwait(context: Context? = null, timeoutMs: Long = 800L) {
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
        private const val TAG = "CoreService"
        private const val PREFS_KEEPALIVE = "core_keepalive"
        private const val KEY_KEEPALIVE_ENABLED = "keepalive_enabled"
        private const val CHANNEL_ID = "codeforge.core"
        private const val DONE_CHANNEL_ID = "codeforge.done"
        private const val APPROVAL_CHANNEL_ID = "codeforge.approval"
        private const val NOTIF_ID = 1001
        private const val APPROVAL_NOTIF_ID = 1002
        private const val WAKELOCK_TIMEOUT_MS = 60L * 60L * 1000L
        const val ACTION_STOP = "com.hxy.codeforge.core.STOP"
        const val ACTION_RESTART = "com.hxy.codeforge.core.RESTART"
        const val ACTION_APPROVAL_DECIDE = "com.hxy.codeforge.core.APPROVAL_DECIDE"
        const val EXTRA_APPROVAL_ID = "com.hxy.codeforge.core.APPROVAL_ID"
        const val EXTRA_APPROVAL_ALLOWED = "com.hxy.codeforge.core.APPROVAL_ALLOWED"

        fun isAppExiting(): Boolean = appExiting.get()

        internal fun isKeepAliveEnabled(context: Context): Boolean = runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_KEEPALIVE, Context.MODE_PRIVATE)
                .getBoolean(KEY_KEEPALIVE_ENABLED, false)
        }.getOrDefault(false)

        private fun setKeepAliveEnabled(context: Context, enabled: Boolean, sync: Boolean) {
            runCatching {
                val editor = context.applicationContext
                    .getSharedPreferences(PREFS_KEEPALIVE, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_KEEPALIVE_ENABLED, enabled)
                if (sync) editor.commit() else editor.apply()
            }
        }

        /** 由主入口拉起并开启保活标记（幂等）。 */
        fun startKeepAlive(context: Context) {
            appExiting.set(false)
            shuttingDown.set(false)
            setKeepAliveEnabled(context, enabled = true, sync = false)
            ContextCompat.startForegroundService(context, Intent(context, CoreService::class.java))
        }

        /** 使用 startForegroundService 拉起重启，确保即便此前 5 次失败退出也能重新拉起监督协程。 */
        fun restart(context: Context) {
            appExiting.set(false)
            shuttingDown.set(false)
            setKeepAliveEnabled(context, enabled = true, sync = false)
            val intent = Intent(context, CoreService::class.java)
                .setAction(ACTION_RESTART)
            ContextCompat.startForegroundService(context, intent)
        }

        /** 主动停掉内核子进程、衍生 proot 子进程与前台服务（仅限「设置 → 退出 CodeForge」调用）。 */
        suspend fun stopAndAwaitDestroy(context: Context, timeoutMs: Long = 1_500L) {
            appExiting.set(true)
            shuttingDown.set(true)
            // 同步落盘：确保杀进程前清除保活标记，彻底杜绝 AMS 复活
            setKeepAliveEnabled(context, enabled = false, sync = true)
            LiveTransport.shutdownAndClear()
            withContext(Dispatchers.IO) {
                KernelProcess.destroyAndAwait(context)
            }
            val hasActive = activeInstance != null
            val waiter = if (hasActive) CompletableDeferred<Unit>().also { destroyWaiter = it } else null
            withContext(Dispatchers.Main) {
                activeInstance?.let { svc ->
                    svc.releaseWakeLock()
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
        fun stopNow(context: Context) {
            appExiting.set(true)
            shuttingDown.set(true)
            setKeepAliveEnabled(context, enabled = false, sync = true)
            LiveTransport.shutdownAndClear()
            KernelProcess.destroyAndAwait(context)
            activeInstance?.let { svc ->
                svc.releaseWakeLock()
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

        private fun clearAllNotifications(context: Context) {
            cancelAllApprovalNotifications(context)
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
                context.getSystemService(NotificationManager::class.java)?.cancelAll()
            }
        }

        private val _state = MutableStateFlow<KernelState>(KernelState.Starting)
        val state: StateFlow<KernelState> = _state.asStateFlow()

        private val observeStarted = AtomicBoolean(false)
        private val superviseRunning = AtomicBoolean(false)
        private val manualRestartRequested = AtomicBoolean(false)
        private val shuttingDown = AtomicBoolean(false)
        private val appExiting = AtomicBoolean(false)

        @Volatile
        private var activeInstance: CoreService? = null

        @Volatile
        private var destroyWaiter: CompletableDeferred<Unit>? = null

        /** 后台任务/会话完成时投递系统通知（使用 DEFAULT 独立渠道，点击回跳指定会话）。 */
        fun postDoneNotification(
            context: Context,
            title: String,
            body: String,
            sessionId: String,
        ) {
            runCatching {
                val mgr = context.getSystemService(NotificationManager::class.java) ?: return
                if (mgr.getNotificationChannel(DONE_CHANNEL_ID) == null) {
                    mgr.createNotificationChannel(
                        NotificationChannel(
                            DONE_CHANNEL_ID,
                            "任务完成",
                            NotificationManager.IMPORTANCE_DEFAULT,
                        ),
                    )
                }
                val openReqCode = 20_000 + (sessionId.hashCode() and 0x0FFFFFFF)
                val open = android.app.PendingIntent.getActivity(
                    context,
                    openReqCode,
                    Intent(context, com.hxy.codeforge.MainActivity::class.java)
                        .putExtra(com.hxy.codeforge.MainActivity.EXTRA_SESSION_ID, sessionId),
                    android.app.PendingIntent.FLAG_IMMUTABLE or
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Notification.Builder(context, DONE_CHANNEL_ID)
                } else {
                    @Suppress("DEPRECATION")
                    Notification.Builder(context)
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
         * 应用在后台时通过 HIGH 渠道投递待审批通知（按 `card.id` 打 tag 且为每张卡派生独立 PendingIntent requestCode，
         * 防止并发审批卡互相覆盖导致误批），按钮经 [ApprovalReceiver] 走进程级 `LiveTransport` 提交决定。
         */
        fun postApprovalNotification(
            context: Context,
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
                val decide = { allow: Boolean ->
                    android.app.PendingIntent.getBroadcast(
                        context,
                        approvalRequestCode(card.id, allow),
                        Intent(context, ApprovalReceiver::class.java)
                            .setAction(ACTION_APPROVAL_DECIDE)
                            .putExtra(EXTRA_APPROVAL_ID, card.id)
                            .putExtra(EXTRA_APPROVAL_ALLOWED, allow),
                        android.app.PendingIntent.FLAG_IMMUTABLE or
                            android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                }
                val open = android.app.PendingIntent.getActivity(
                    context,
                    approvalOpenRequestCode(card.id),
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
                    .addAction(android.R.drawable.checkbox_on_background, "批准", decide(true))
                    .addAction(android.R.drawable.ic_menu_close_clear_cancel, "拒绝", decide(false))
                    .setAutoCancel(false)
                    .build()
                mgr.notify(card.id, APPROVAL_NOTIF_ID, notif)
            }
        }

        fun cancelApprovalNotification(context: Context, approvalId: String) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)
                    ?.cancel(approvalId, APPROVAL_NOTIF_ID)
            }
        }

        fun cancelAllApprovalNotifications(context: Context) {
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

/** 按审批卡 ID 派生互不冲突的批准/拒绝 PendingIntent requestCode（偶数=批准，奇数=拒绝）。 */
internal fun approvalRequestCode(approvalId: String, allow: Boolean): Int =
    10_000 + ((approvalId.hashCode() and 0x0FFFFFFF) * 2) + if (allow) 0 else 1

/** 按审批卡 ID 派生独立的点击跳转 requestCode，与批准/拒绝码段彻底错开。 */
internal fun approvalOpenRequestCode(approvalId: String): Int =
    0x4000_0000 + (approvalId.hashCode() and 0x0FFFFFFF)

/** 判定 IPv4 地址是否为私有局域网网段（10/8、172.16/12、192.168/16），用于切网后识别过期路由器 DNS。 */
internal fun isPrivateLanIpv4(ip: String): Boolean {
    val parts = ip.trim().split('.')
    if (parts.size != 4) return false
    val a = parts[0].toIntOrNull() ?: return false
    val b = parts[1].toIntOrNull() ?: return false
    return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
}

/** 获取首个 IPv4 DNS 地址（过滤带接口作用域后缀的 IPv6 地址，避免内核拼地址报错）。 */
private fun systemDns(service: Service): String? = runCatching {
    val cm = service.getSystemService(ConnectivityManager::class.java) ?: return null
    val net = cm.activeNetwork ?: return null
    val props = cm.getLinkProperties(net) ?: return null
    props.dnsServers.firstOrNull { it is Inet4Address }?.hostAddress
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
