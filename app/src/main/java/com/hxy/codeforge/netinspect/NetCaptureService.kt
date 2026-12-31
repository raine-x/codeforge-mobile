package com.hxy.codeforge.netinspect

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.system.OsConstants
import androidx.core.app.ServiceCompat
import com.hxy.codeforge.MainActivity
import com.hxy.codeforge.core.CoreService
import com.hxy.codeforge.phone.PhoneScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 内置只读网络流量分析 VpnService：
 * - 强制排除本软件（`addDisallowedApplication(packageName)`）及黑名单应用，绝不自锁；
 * - 完整用户态流控 TCP 转发（SYN-ACK 协商 MSS=1360、接收窗口流控、未确认队列 + 3-DupACK / RTO 自动重传、
 *   对旧连接秒回 RST 避免挂起）+ 持久 NAT UDP 转发 + 对 UDP:443 QUIC 秒回 ICMP 端口不可达促使应用平滑切回 TCP HTTPS；
 * - Android 10+ 通过 `ConnectivityManager.getConnectionOwnerUid` 精确归属每条流到具体应用包名与名称；
 * - 仅做只读被动元数据观察（DNS A 记录/查询、TLS SNI、明文 HTTP 头/状态码、延迟与本地异常规则），不篡改报文、不绕过 TLS。
 */
class NetCaptureService : VpnService() {

    companion object {
        const val ACTION_START = "com.hxy.codeforge.netinspect.START"
        const val ACTION_STOP = "com.hxy.codeforge.netinspect.STOP"
        const val ACTION_RESTART = "com.hxy.codeforge.netinspect.RESTART"
        private const val CHANNEL_ID = "cf_net_inspect_v2"
        private const val NOTIF_ID = 4108
        private const val TUN_ADDRESS = "10.215.173.1"
        private const val TUN_MTU = 1500
        private const val TCP_MSS = 1360
        private const val MAX_TCP_SESSIONS = 192
        private const val MAX_UDP_SESSIONS = 128
        private const val RTO_MS = 320L
        private const val MAX_RETRIES = 12
        private const val WAKELOCK_TIMEOUT_MS = 4L * 60L * 60L * 1000L

        @Volatile
        private var activeInstance: NetCaptureService? = null

        fun start(context: Context) {
            NetTrafficStore.init(context)
            NetTrafficStore.setUserWantRunning(true)
            val intent = Intent(context, NetCaptureService::class.java).setAction(ACTION_START)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { err ->
                NetTrafficStore.setUserWantRunning(false)
                NetTrafficStore.setRunning(false, "无法启动 VPN 服务：${err.message ?: err.javaClass.simpleName}")
            }
        }

        fun restart(context: Context) {
            NetTrafficStore.init(context)
            NetTrafficStore.setUserWantRunning(true)
            val intent = Intent(context, NetCaptureService::class.java).setAction(ACTION_RESTART)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { err ->
                NetTrafficStore.setRunning(false, "无法重启 VPN 服务：${err.message ?: err.javaClass.simpleName}")
            }
        }

        /**
         * 后台安全停止：绝不在后台调用 `startService(ACTION_STOP)`（Android 8+ 可能抛 IllegalStateException），
         * 改为先清除自动复活标记，再通过同进程实例直接停止并用 `stopService` 兜底。
         */
        fun stop(context: Context, syncPrefs: Boolean = false) {
            NetTrafficStore.init(context)
            NetTrafficStore.setUserWantRunning(false, sync = syncPrefs)
            val active = activeInstance
            if (active != null) {
                Handler(Looper.getMainLooper()).post {
                    runCatching {
                        active.stopCapture(removeForeground = true)
                        active.stopSelf()
                    }
                }
            }
            runCatching { context.stopService(Intent(context, NetCaptureService::class.java)) }
        }
    }

    private data class FlowKey(
        val srcIp: String,
        val srcPort: Int,
        val dstIp: String,
        val dstPort: Int,
    )

    private data class SentSegment(
        val seq: Long,
        val length: Int,
        val packet: ByteArray,
        var sentAtMs: Long,
        var retries: Int = 0,
    )

    private inner class TcpSession(
        val key: FlowKey,
        val flowId: Long,
        val clientIpBytes: ByteArray,
        val serverIpBytes: ByteArray,
        val clientPort: Int,
        val serverPort: Int,
        val serverInitSeq: Long,
        @Volatile var clientNextSeq: Long,
        @Volatile var serverNextSeq: Long,
        @Volatile var clientAckedSeq: Long,
        @Volatile var clientWindow: Int,
    ) {
        @Volatile var socket: Socket? = null
        @Volatile var connected: Boolean = false
        @Volatile var closed: Boolean = false
        @Volatile var inspectedClientHead: Boolean = false
        @Volatile var inspectedServerHead: Boolean = false
        @Volatile var lastActivityMs: Long = System.currentTimeMillis()
        @Volatile var dupAckCount: Int = 0
        var readerJob: Job? = null
        var writerJob: Job? = null
        val uplinkQueue = Channel<ByteArray>(capacity = 256)
        val ackSignal = Channel<Unit>(capacity = Channel.CONFLATED)
        val unackedLock = Any()
        val unacked = ArrayDeque<SentSegment>()

        fun onClientAck(ackNum: Long, win: Int) {
            lastActivityMs = System.currentTimeMillis()
            if (win > 0) clientWindow = win
            var fastRetransmit: ByteArray? = null
            synchronized(unackedLock) {
                val advance = NetPacketParser.seqDiff(ackNum, clientAckedSeq)
                if (advance > 0) {
                    clientAckedSeq = ackNum
                    dupAckCount = 0
                    while (unacked.isNotEmpty()) {
                        val first = unacked.first()
                        val segEnd = (first.seq + first.length.toLong()) and 0xFFFFFFFFL
                        if (NetPacketParser.seqDiff(ackNum, segEnd) >= 0) {
                            unacked.removeFirst()
                        } else {
                            break
                        }
                    }
                    ackSignal.trySend(Unit)
                } else if (advance == 0 && unacked.isNotEmpty()) {
                    dupAckCount++
                    if (dupAckCount == 3) {
                        val oldest = unacked.first()
                        if (oldest.retries < MAX_RETRIES) {
                            oldest.retries++
                            oldest.sentAtMs = System.currentTimeMillis()
                            fastRetransmit = oldest.packet
                        }
                    }
                }
            }
            fastRetransmit?.let { writeToTun(it) }
        }

        fun checkRetransmitExpired(): Boolean {
            val now = System.currentTimeMillis()
            var resend: ByteArray? = null
            synchronized(unackedLock) {
                val oldest = unacked.firstOrNull() ?: return true
                if (now - oldest.sentAtMs >= RTO_MS) {
                    if (oldest.retries >= MAX_RETRIES) {
                        return false
                    }
                    oldest.retries++
                    oldest.sentAtMs = now
                    resend = oldest.packet
                }
            }
            resend?.let { writeToTun(it) }
            return true
        }

        fun closeQuietly() {
            if (closed) return
            closed = true
            uplinkQueue.close()
            ackSignal.close()
            synchronized(unackedLock) { unacked.clear() }
            runCatching { socket?.close() }
            readerJob?.cancel()
            writerJob?.cancel()
            tcpSessions.remove(key)
            NetTrafficStore.updateFlow(flowId, closed = true)
            NetTrafficStore.updateActiveTcpCount(tcpSessions.size)
        }
    }

    private inner class UdpSession(
        val key: FlowKey,
        val flowId: Long,
        val clientIpBytes: ByteArray,
        val serverIpBytes: ByteArray,
        val clientPort: Int,
        val serverPort: Int,
        val isDns: Boolean,
        val sock: DatagramSocket,
    ) {
        @Volatile var closed: Boolean = false
        @Volatile var lastActivityMs: Long = System.currentTimeMillis()
        var readerJob: Job? = null

        fun closeQuietly() {
            if (closed) return
            closed = true
            runCatching { sock.close() }
            readerJob?.cancel()
            udpSessions.remove(key)
            NetTrafficStore.updateFlow(flowId, closed = true)
        }
    }

    private val tunWriteLock = Any()
    private val tcpSessions = ConcurrentHashMap<FlowKey, TcpSession>()
    private val udpSessions = ConcurrentHashMap<FlowKey, UdpSession>()
    private val initialSeqGen = AtomicLong(100_000L)
    private val dnsCache = ConcurrentHashMap<String, String>()
    private val uidAppCache = ConcurrentHashMap<Int, Pair<String, String>>()
    private val lastNotifUpdateMs = AtomicLong(0L)
    private val udpCounter = AtomicInteger(0)

    @Volatile private var singleAllowedApp: Pair<String, String>? = null
    @Volatile private var targetSummaryLabel: String = "全部其他应用"
    private var serviceScope: CoroutineScope? = null
    private var tunReaderThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var tunInterface: ParcelFileDescriptor? = null
    private var tunOutput: FileOutputStream? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        NetTrafficStore.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeInstance = this
        NetTrafficStore.init(this)
        when (intent?.action) {
            ACTION_STOP -> {
                NetTrafficStore.setUserWantRunning(false)
                stopCapture(removeForeground = true)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                NetTrafficStore.setUserWantRunning(true)
                stopCapture(removeForeground = false)
                startCapture()
                return START_STICKY
            }
            ACTION_START -> {
                NetTrafficStore.setUserWantRunning(true)
                startCapture()
                return START_STICKY
            }
            else -> {
                // intent == null 为系统 START_STICKY 进程复活：仅在用户仍在抓包、未退出且 VPN 仍获授权时恢复
                if (CoreService.isAppExiting() ||
                    !NetTrafficStore.isUserWantRunning() ||
                    runCatching { prepare(this) }.getOrNull() != null
                ) {
                    stopCapture(removeForeground = true)
                    stopSelf()
                    return START_NOT_STICKY
                }
                startCapture()
                return START_STICKY
            }
        }
    }

    /** 划掉最近任务卡片保持后台 VPN 持续捕获，不随卡片移除而中止。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
    }

    private fun startCapture() {
        if (tunInterface != null) return
        ensureNotificationChannel()
        val stateSnapshot = NetTrafficStore.state.value
        val blocked = PhoneScope.blockedPackages(this)
        val effectiveAllowed = if (stateSnapshot.scope == NetCaptureScope.SELECTED_APPS) {
            stateSnapshot.allowedPackages.filter { it != packageName && it !in blocked }.toSet()
        } else {
            emptySet()
        }

        // 防自锁硬守卫：Android 上若一次都不调 addAllowedApplication()，会静默变成全局接管（含本软件自身）！
        if (stateSnapshot.scope == NetCaptureScope.SELECTED_APPS && effectiveAllowed.isEmpty()) {
            NetTrafficStore.setRunning(false, "未选择任何有效目标应用（已自动排除本软件与黑名单），已阻止启动以防全局拦截")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        singleAllowedApp = if (effectiveAllowed.size == 1) {
            val onlyPkg = effectiveAllowed.first()
            onlyPkg to PhoneScope.appLabel(this, onlyPkg)
        } else {
            null
        }

        val scopeLabel = if (stateSnapshot.scope == NetCaptureScope.SELECTED_APPS) {
            val names = effectiveAllowed.take(2).map { PhoneScope.appLabel(this, it) }
            val extra = if (effectiveAllowed.size > 2) " 等${effectiveAllowed.size}个" else ""
            names.joinToString("、") + extra
        } else {
            "全部其他应用"
        }
        targetSummaryLabel = scopeLabel
        val fgType = if (Build.VERSION.SDK_INT >= 34 && applicationInfo.targetSdkVersion >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            buildNotification("后台捕获中 · $scopeLabel · 切去使用目标应用即可记录"),
            fgType,
        )

        val dnsServers = resolveUpstreamDnsServers()
        val builder = Builder()
            .setSession("CodeForge 只读流量分析 ($scopeLabel)")
            .setMtu(TUN_MTU)
            .addAddress(TUN_ADDRESS, 24)
            .addRoute("0.0.0.0", 0)
        dnsServers.forEach { dns -> runCatching { builder.addDnsServer(dns) } }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        // 强制排除本软件（防回环死锁）及黑名单应用：绝不静默吞掉排除失败异常
        if (stateSnapshot.scope == NetCaptureScope.SELECTED_APPS) {
            var addedCount = 0
            effectiveAllowed.forEach { pkg ->
                runCatching {
                    builder.addAllowedApplication(pkg)
                    addedCount++
                }
            }
            if (addedCount == 0) {
                NetTrafficStore.setRunning(false, "所选应用均无法加入 VPN 白名单（可能已卸载），已取消启动以防自锁")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
        } else {
            val selfExcluded = runCatching {
                builder.addDisallowedApplication(packageName)
                true
            }.getOrElse { err ->
                NetTrafficStore.setRunning(false, "排除本软件失败（${err.message}），已阻止启动以防网络自锁")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
            if (!selfExcluded) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
            blocked.forEach { pkg ->
                runCatching { builder.addDisallowedApplication(pkg) }
            }
        }

        val pfd = runCatching { builder.establish() }.getOrElse { err ->
            NetTrafficStore.setRunning(false, "建立本地 VPN 通道失败：${err.message}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (pfd == null) {
            NetTrafficStore.setRunning(false, "尚未授予系统 VPN 权限")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        // 告知系统继承当前 Wi-Fi / 5G 底层网络，使 Android 正确标记 VPN 为已联网（VALIDATED），
        // 并监听切网实时刷新底层网络绑定，避免 Wi-Fi ⇄ 5G 切换导致 VPN 断流。
        runCatching { setUnderlyingNetworks(null) }
        registerNetworkCallback()

        tunInterface = pfd
        tunOutput = FileOutputStream(pfd.fileDescriptor)
        acquireWakeLock()
        NetTrafficStore.setRunning(true, "")

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        serviceScope = scope
        // 使用独立前台优先级 OS 线程专职阻塞读 TUN，避免后台场景下与通用协程线程池互相抢占或被 OEM 降权
        val reader = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_FOREGROUND) }
            readTunLoop(pfd, scope)
        }, "cf-vpn-tun").apply {
            isDaemon = true
            start()
        }
        tunReaderThread = reader
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CodeForge:NetCapture").apply {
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

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runCatching { setUnderlyingNetworks(null) }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                runCatching { setUnderlyingNetworks(null) }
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

    private fun stopCapture(removeForeground: Boolean = true) {
        unregisterNetworkCallback()
        NetTrafficStore.persistRollingSnapshot(filesDir)
        serviceScope?.cancel()
        serviceScope = null
        tunReaderThread?.interrupt()
        tunReaderThread = null
        tcpSessions.values.toList().forEach { it.closeQuietly() }
        tcpSessions.clear()
        udpSessions.values.toList().forEach { it.closeQuietly() }
        udpSessions.clear()
        runCatching { tunOutput?.close() }
        tunOutput = null
        runCatching { tunInterface?.close() }
        tunInterface = null
        singleAllowedApp = null
        releaseWakeLock()
        // 重启切换目标应用时（removeForeground == false）保留持续监测开关状态，避免热切目标时被意外关闭
        NetTrafficStore.setRunning(false, "", preserveWatch = !removeForeground)
        if (removeForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    /** 优先沿用当前活跃底层 Wi-Fi/蜂窝网络的 IPv4 DNS（兼容校园/企业内网路由 DNS），再以国内公共 DNS 兜底。 */
    private fun resolveUpstreamDnsServers(): List<String> {
        val result = LinkedHashSet<String>()
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return@runCatching
            val active = cm.activeNetwork ?: return@runCatching
            val props = cm.getLinkProperties(active) ?: return@runCatching
            props.dnsServers.forEach { addr ->
                if (addr is Inet4Address) {
                    val ip = addr.hostAddress.orEmpty()
                    if (ip.isNotBlank() && !ip.startsWith("127.") && !ip.startsWith("10.215.173.")) {
                        result.add(ip)
                    }
                }
            }
        }
        result.add("223.5.5.5")
        result.add("119.29.29.29")
        return result.take(3)
    }

    /** Android 10+ 通过系统官方 ConnectivityManager.getConnectionOwnerUid 精确归属每条流的来源应用。 */
    private fun resolveFlowApp(
        proto: Int,
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
    ): Pair<String, String> {
        singleAllowedApp?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uid = runCatching {
                val cm = getSystemService(ConnectivityManager::class.java) ?: return@runCatching -1
                val osProto = if (proto == NetPacketParser.PROTO_TCP) OsConstants.IPPROTO_TCP else OsConstants.IPPROTO_UDP
                cm.getConnectionOwnerUid(
                    osProto,
                    InetSocketAddress(InetAddress.getByAddress(srcIp), srcPort),
                    InetSocketAddress(InetAddress.getByAddress(dstIp), dstPort),
                )
            }.getOrDefault(-1)
            if (uid > 0) {
                uidAppCache[uid]?.let { return it }
                val pkgs = runCatching { packageManager.getPackagesForUid(uid) }.getOrNull().orEmpty()
                val pkg = pkgs.firstOrNull().orEmpty()
                if (pkg.isNotEmpty()) {
                    val label = PhoneScope.appLabel(this, pkg)
                    val pair = pkg to label
                    uidAppCache[uid] = pair
                    return pair
                }
            }
        }
        return "" to ""
    }

    private fun readTunLoop(pfd: ParcelFileDescriptor, scope: CoroutineScope) {
        val input = FileInputStream(pfd.fileDescriptor)
        val buf = ByteArray(4096)
        try {
            while (scope.isActive) {
                val len = input.read(buf)
                if (len <= 0) {
                    if (len < 0) break
                    continue
                }
                val ip = NetPacketParser.parseIpv4Header(buf, len) ?: continue
                when (ip.protocol) {
                    NetPacketParser.PROTO_UDP -> handleUdpPacket(buf, len, ip, scope)
                    NetPacketParser.PROTO_TCP -> handleTcpPacket(buf, ip, scope)
                }
            }
        } catch (_: Throwable) {
            // 停止服务关闭 TUN 时 read 会抛出 IOException，属正常退出
        } finally {
            runCatching { input.close() }
        }
    }

    private fun handleUdpPacket(buf: ByteArray, rawLen: Int, ip: NetPacketParser.Ipv4Header, scope: CoroutineScope) {
        val udp = NetPacketParser.parseUdp(buf, ip) ?: return

        // 对 UDP:443（QUIC/HTTP3）即时回 ICMP Port Unreachable，让浏览器/OkHttp/Cronet 毫秒级平滑降级为 TCP HTTPS，
        // 避免 QUIC 握手黑洞并保证能完整提取 TLS SNI 域名。
        if (udp.dstPort == 443) {
            val icmp = NetPacketParser.buildIpv4IcmpPortUnreachable(
                origPacket = buf,
                origLen = rawLen,
                srcIp = ip.dstIpBytes,
                dstIp = ip.srcIpBytes,
            )
            writeToTun(icmp)
            return
        }

        val payload = buf.copyOfRange(udp.payloadOffset, udp.payloadOffset + udp.payloadLength)
        val key = FlowKey(ip.srcIp, udp.srcPort, ip.dstIp, udp.dstPort)
        val existing = udpSessions[key]
        if (existing != null && !existing.closed) {
            existing.lastActivityMs = System.currentTimeMillis()
            NetTrafficStore.updateFlow(existing.flowId, addUpBytes = payload.size.toLong())
            scope.launch {
                runCatching {
                    val dstAddr = InetAddress.getByAddress(existing.serverIpBytes)
                    existing.sock.send(DatagramPacket(payload, payload.size, dstAddr, existing.serverPort))
                }.onFailure { existing.closeQuietly() }
            }
            return
        }

        if (udpSessions.size >= MAX_UDP_SESSIONS) {
            val oldest = udpSessions.values.minByOrNull { it.lastActivityMs }
            oldest?.closeQuietly()
        }

        val isDns = udp.dstPort == 53
        val dnsHost = if (isDns) NetPacketParser.extractDnsQueryName(payload, 0, payload.size).orEmpty() else ""
        val proto = if (isDns) "DNS" else "UDP"
        val host = dnsHost.ifBlank { dnsCache[ip.dstIp].orEmpty() }
        val (appPkg, appName) = resolveFlowApp(NetPacketParser.PROTO_UDP, ip.srcIpBytes, udp.srcPort, ip.dstIpBytes, udp.dstPort)

        val flowId = NetTrafficStore.beginFlow(
            protocol = proto,
            srcIp = ip.srcIp,
            srcPort = udp.srcPort,
            dstIp = ip.dstIp,
            dstPort = udp.dstPort,
            appPackage = appPkg,
            appName = appName,
            host = host,
            bytesUp = payload.size.toLong(),
        )
        refreshNotificationThrottled()
        if (udpCounter.incrementAndGet() % 50 == 0) {
            NetTrafficStore.persistRollingSnapshot(filesDir)
        }

        val srcIpBytes = ip.srcIpBytes
        val dstIpBytes = ip.dstIpBytes
        scope.launch {
            // 必须用 DatagramChannel.open() 提前分配未绑定的底层 Linux socket FD，
            // 再调 protect(sock) 绕过 VPN 路由（普通 DatagramSocket() 会先 bind 导致部分 ROM 上路由锁定）。
            val channel = runCatching { DatagramChannel.open() }.getOrNull() ?: return@launch
            val sock = channel.socket()
            if (!protect(sock)) {
                runCatching { channel.close() }
                return@launch
            }
            val session = UdpSession(
                key = key,
                flowId = flowId,
                clientIpBytes = srcIpBytes,
                serverIpBytes = dstIpBytes,
                clientPort = udp.srcPort,
                serverPort = udp.dstPort,
                isDns = isDns,
                sock = sock,
            )
            udpSessions[key] = session
            try {
                sock.soTimeout = if (isDns) 2_500 else 15_000
                val dstAddr = InetAddress.getByAddress(dstIpBytes)
                sock.send(DatagramPacket(payload, payload.size, dstAddr, udp.dstPort))

                val respBuf = ByteArray(2048)
                while (!session.closed && isActive) {
                    val respPkt = DatagramPacket(respBuf, respBuf.size)
                    try {
                        sock.receive(respPkt)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    val respLen = respPkt.length
                    if (respLen > 0) {
                        session.lastActivityMs = System.currentTimeMillis()
                        if (isDns) {
                            NetPacketParser.extractDnsResponseARecords(respBuf, 0, respLen)?.let { (domain, ips) ->
                                ips.forEach { resolvedIp -> dnsCache[resolvedIp] = domain }
                            }
                        }
                        val replyIp = NetPacketParser.buildIpv4UdpPacket(
                            srcIp = dstIpBytes,
                            srcPort = udp.dstPort,
                            dstIp = srcIpBytes,
                            dstPort = udp.srcPort,
                            payload = respBuf,
                            payloadLen = respLen,
                        )
                        writeToTun(replyIp)
                        NetTrafficStore.updateFlow(flowId, addDownBytes = respLen.toLong())
                    }
                }
            } catch (_: Throwable) {
                // 正常超时或关闭
            } finally {
                session.closeQuietly()
            }
        }
    }

    private fun handleTcpPacket(buf: ByteArray, ip: NetPacketParser.Ipv4Header, scope: CoroutineScope) {
        val tcp = NetPacketParser.parseTcp(buf, ip) ?: return
        val key = FlowKey(ip.srcIp, tcp.srcPort, ip.dstIp, tcp.dstPort)
        val isSyn = (tcp.flags and NetPacketParser.TCP_SYN) != 0 && (tcp.flags and NetPacketParser.TCP_ACK) == 0
        val isAck = (tcp.flags and NetPacketParser.TCP_ACK) != 0
        val isRst = (tcp.flags and NetPacketParser.TCP_RST) != 0
        val isFin = (tcp.flags and NetPacketParser.TCP_FIN) != 0

        if (isSyn) {
            val existing = tcpSessions[key]
            if (existing != null) {
                // 客户端重传 SYN：若上游已连上则立即重发 SYN-ACK，避免握手超时
                if (existing.connected) {
                    val synAck = NetPacketParser.buildIpv4TcpPacket(
                        srcIp = existing.serverIpBytes,
                        srcPort = existing.serverPort,
                        dstIp = existing.clientIpBytes,
                        dstPort = existing.clientPort,
                        seqNum = existing.serverInitSeq,
                        ackNum = existing.clientNextSeq,
                        flags = NetPacketParser.TCP_SYN or NetPacketParser.TCP_ACK,
                        mss = TCP_MSS,
                    )
                    writeToTun(synAck)
                }
                return
            }
            if (tcpSessions.size >= MAX_TCP_SESSIONS) {
                val stale = tcpSessions.values.minByOrNull { it.lastActivityMs }
                stale?.closeQuietly()
            }

            val serverInitSeq = initialSeqGen.addAndGet(65_537L) and 0xFFFFFFFFL
            val knownHost = dnsCache[ip.dstIp].orEmpty()
            val initProto = when (tcp.dstPort) {
                443 -> "TLS"
                80, 8080 -> "HTTP"
                else -> "TCP"
            }
            val (appPkg, appName) = resolveFlowApp(NetPacketParser.PROTO_TCP, ip.srcIpBytes, tcp.srcPort, ip.dstIpBytes, tcp.dstPort)
            val flowId = NetTrafficStore.beginFlow(
                protocol = initProto,
                srcIp = ip.srcIp,
                srcPort = tcp.srcPort,
                dstIp = ip.dstIp,
                dstPort = tcp.dstPort,
                appPackage = appPkg,
                appName = appName,
                host = knownHost,
            )
            val initWin = tcp.windowSize.takeIf { it > 0 } ?: 32_768
            val session = TcpSession(
                key = key,
                flowId = flowId,
                clientIpBytes = ip.srcIpBytes,
                serverIpBytes = ip.dstIpBytes,
                clientPort = tcp.srcPort,
                serverPort = tcp.dstPort,
                serverInitSeq = serverInitSeq,
                clientNextSeq = (tcp.seqNum + 1L) and 0xFFFFFFFFL,
                serverNextSeq = serverInitSeq,
                clientAckedSeq = serverInitSeq,
                clientWindow = initWin,
            )
            tcpSessions[key] = session
            NetTrafficStore.updateActiveTcpCount(tcpSessions.size)
            refreshNotificationThrottled()

            scope.launch {
                try {
                    // 关键修复：new Socket() 在 Android 上尚未创建底层 Linux FD，直接调 protect(Socket()) 会返回 false
                    // 导致所有 TCP 连接都被秒回 RST 彻底断网；必须用 SocketChannel.open() 先建 FD 再 protect！
                    val channel = SocketChannel.open()
                    val sock = channel.socket()
                    if (!protect(sock)) {
                        runCatching { channel.close() }
                        sendTcpControl(session, NetPacketParser.TCP_RST or NetPacketParser.TCP_ACK)
                        session.closeQuietly()
                        return@launch
                    }
                    sock.tcpNoDelay = true
                    sock.connect(InetSocketAddress(InetAddress.getByAddress(session.serverIpBytes), session.serverPort), 8_000)
                    sock.soTimeout = 350 // 周期唤醒检查未确认段 RTO 重传，防止 TLS 握手尾包静默超时
                    session.socket = sock
                    // 回带 MSS=1360 选项的 SYN-ACK（禁用窗口缩放，避免 windowSize 错算）
                    val synAck = NetPacketParser.buildIpv4TcpPacket(
                        srcIp = session.serverIpBytes,
                        srcPort = session.serverPort,
                        dstIp = session.clientIpBytes,
                        dstPort = session.clientPort,
                        seqNum = session.serverInitSeq,
                        ackNum = session.clientNextSeq,
                        flags = NetPacketParser.TCP_SYN or NetPacketParser.TCP_ACK,
                        mss = TCP_MSS,
                    )
                    session.serverNextSeq = (session.serverInitSeq + 1L) and 0xFFFFFFFFL
                    session.clientAckedSeq = session.serverNextSeq
                    session.connected = true
                    writeToTun(synAck)

                    session.writerJob = scope.launch { relayClientToServer(session, sock) }
                    session.readerJob = scope.launch { relayServerToTun(session, sock) }
                } catch (_: Throwable) {
                    sendTcpControl(session, NetPacketParser.TCP_RST or NetPacketParser.TCP_ACK)
                    session.closeQuietly()
                }
            }
            return
        }

        val session = tcpSessions[key]
        if (session == null) {
            // 关键：VPN 刚启动时，应用里残留的旧 Keep-Alive 连接会继续发 ACK/PSH；
            // 立即回 RST 促使其 20ms 内重连，否则应用会干等 30~60 秒超时表现为「啥也加载不出来」！
            if (!isRst) {
                val rst = NetPacketParser.buildIpv4TcpPacket(
                    srcIp = ip.dstIpBytes,
                    srcPort = tcp.dstPort,
                    dstIp = ip.srcIpBytes,
                    dstPort = tcp.srcPort,
                    seqNum = if (isAck) tcp.ackNum else 0L,
                    ackNum = (tcp.seqNum + tcp.payloadLength.toLong() + if (isFin) 1L else 0L) and 0xFFFFFFFFL,
                    flags = NetPacketParser.TCP_RST or if (isAck) 0 else NetPacketParser.TCP_ACK,
                )
                writeToTun(rst)
            }
            return
        }

        if (isRst) {
            session.closeQuietly()
            return
        }

        if (isAck) {
            session.onClientAck(tcp.ackNum, tcp.windowSize)
        }

        if (tcp.payloadLength > 0) {
            // 严格按 TCP 序号接收：重传或乱序包仅回 ACK，绝不重复/乱序写入上游 Socket
            if (tcp.seqNum != session.clientNextSeq) {
                sendTcpControl(session, NetPacketParser.TCP_ACK)
                return
            }
            val payload = buf.copyOfRange(tcp.payloadOffset, tcp.payloadOffset + tcp.payloadLength)
            if (!session.inspectedClientHead) {
                session.inspectedClientHead = true
                inspectClientPayloadReadOnly(session, payload)
            }
            session.clientNextSeq = (tcp.seqNum + payload.size.toLong()) and 0xFFFFFFFFL
            session.lastActivityMs = System.currentTimeMillis()
            NetTrafficStore.updateFlow(session.flowId, addUpBytes = payload.size.toLong())
            sendTcpControl(session, NetPacketParser.TCP_ACK)
            session.uplinkQueue.trySend(payload)
        }

        if (isFin) {
            val finSeq = (tcp.seqNum + tcp.payloadLength.toLong()) and 0xFFFFFFFFL
            if (finSeq == session.clientNextSeq || tcp.payloadLength == 0) {
                session.clientNextSeq = (finSeq + 1L) and 0xFFFFFFFFL
                sendTcpControl(session, NetPacketParser.TCP_ACK)
                session.uplinkQueue.trySend(ByteArray(0))
            }
        }
    }

    private suspend fun relayClientToServer(session: TcpSession, sock: Socket) {
        try {
            val outs = sock.getOutputStream()
            for (chunk in session.uplinkQueue) {
                if (session.closed) break
                if (chunk.isEmpty()) {
                    runCatching { sock.shutdownOutput() }
                    break
                }
                outs.write(chunk)
                outs.flush()
            }
        } catch (_: Throwable) {
            if (!session.closed) {
                sendTcpControl(session, NetPacketParser.TCP_RST or NetPacketParser.TCP_ACK)
                session.closeQuietly()
            }
        }
    }

    private fun inspectClientPayloadReadOnly(session: TcpSession, payload: ByteArray) {
        val sni = NetPacketParser.extractTlsSni(payload, 0, payload.size)
        if (!sni.isNullOrBlank()) {
            dnsCache[session.key.dstIp] = sni
            NetTrafficStore.updateFlow(session.flowId, protocol = "TLS", host = sni)
            return
        }
        val http = NetPacketParser.extractPlainHttpRequest(payload, 0, payload.size)
        if (http != null) {
            if (http.host.isNotBlank()) dnsCache[session.key.dstIp] = http.host
            NetTrafficStore.updateFlow(
                id = session.flowId,
                protocol = "HTTP",
                host = http.host,
                httpMethod = http.method,
                httpPath = http.path,
                sanitizedHeaders = http.sanitizedHeaders,
            )
        }
    }

    private suspend fun relayServerToTun(session: TcpSession, sock: Socket) {
        val buf = ByteArray(TCP_MSS)
        try {
            val ins = sock.getInputStream()
            while (!session.closed) {
                // 1. 下行窗口流控：未确认在途字节接近客户端接收窗口时，等待 ACK 或按 RTO 重传最旧段
                while (!session.closed) {
                    val effectiveWin = session.clientWindow.coerceIn(TCP_MSS * 2, 32_768)
                    val inFlight = NetPacketParser.seqDiff(session.serverNextSeq, session.clientAckedSeq)
                    if (inFlight < effectiveWin) break
                    if (!session.checkRetransmitExpired()) {
                        sendTcpControl(session, NetPacketParser.TCP_RST or NetPacketParser.TCP_ACK)
                        return
                    }
                    withTimeoutOrNull(180L) { session.ackSignal.receiveCatching() }
                }
                if (session.closed) break

                val effectiveWin = session.clientWindow.coerceIn(TCP_MSS * 2, 32_768)
                val inFlight = NetPacketParser.seqDiff(session.serverNextSeq, session.clientAckedSeq).coerceAtLeast(0)
                val maxRead = minOf(TCP_MSS, (effectiveWin - inFlight).coerceAtLeast(1))

                val n = try {
                    ins.read(buf, 0, maxRead)
                } catch (_: SocketTimeoutException) {
                    if (!session.checkRetransmitExpired()) {
                        sendTcpControl(session, NetPacketParser.TCP_RST or NetPacketParser.TCP_ACK)
                        return
                    }
                    // 空闲超过 90 秒自动回收僵尸连接
                    if (System.currentTimeMillis() - session.lastActivityMs > 90_000L) break
                    continue
                }
                if (n < 0) break
                if (n == 0) continue

                session.lastActivityMs = System.currentTimeMillis()
                if (!session.inspectedServerHead) {
                    session.inspectedServerHead = true
                    val status = NetPacketParser.extractPlainHttpStatus(buf, 0, n)
                    if (status > 0) {
                        NetTrafficStore.updateFlow(session.flowId, httpStatus = status)
                    }
                }
                val segSeq = session.serverNextSeq
                val pkt = NetPacketParser.buildIpv4TcpPacket(
                    srcIp = session.serverIpBytes,
                    srcPort = session.serverPort,
                    dstIp = session.clientIpBytes,
                    dstPort = session.clientPort,
                    seqNum = segSeq,
                    ackNum = session.clientNextSeq,
                    flags = NetPacketParser.TCP_PSH or NetPacketParser.TCP_ACK,
                    payload = buf,
                    payloadLen = n,
                )
                session.serverNextSeq = (segSeq + n.toLong()) and 0xFFFFFFFFL
                synchronized(session.unackedLock) {
                    session.unacked.addLast(
                        SentSegment(seq = segSeq, length = n, packet = pkt, sentAtMs = System.currentTimeMillis()),
                    )
                }
                writeToTun(pkt)
                NetTrafficStore.updateFlow(session.flowId, addDownBytes = n.toLong())
            }

            // 排空尚未被客户端确认的尾段再发 FIN
            var drainTries = 0
            while (!session.closed && drainTries++ < 6) {
                val hasUnacked = synchronized(session.unackedLock) { session.unacked.isNotEmpty() }
                if (!hasUnacked) break
                if (!session.checkRetransmitExpired()) break
                withTimeoutOrNull(200L) { session.ackSignal.receiveCatching() }
            }
            if (!session.closed) {
                sendTcpControl(session, NetPacketParser.TCP_FIN or NetPacketParser.TCP_ACK)
                session.serverNextSeq = (session.serverNextSeq + 1L) and 0xFFFFFFFFL
                withTimeoutOrNull(300L) { session.ackSignal.receiveCatching() }
            }
        } catch (_: Throwable) {
            if (!session.closed) {
                sendTcpControl(session, NetPacketParser.TCP_RST or NetPacketParser.TCP_ACK)
            }
        } finally {
            session.closeQuietly()
        }
    }

    private fun sendTcpControl(session: TcpSession, flags: Int) {
        val pkt = NetPacketParser.buildIpv4TcpPacket(
            srcIp = session.serverIpBytes,
            srcPort = session.serverPort,
            dstIp = session.clientIpBytes,
            dstPort = session.clientPort,
            seqNum = session.serverNextSeq,
            ackNum = session.clientNextSeq,
            flags = flags,
        )
        writeToTun(pkt)
    }

    private fun writeToTun(packet: ByteArray) {
        val out = tunOutput ?: return
        synchronized(tunWriteLock) {
            runCatching { out.write(packet) }
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "内置流量后台捕获",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                    description = "保持本地只读 VPN 在后台持续捕获，并在通知栏实时展示进度与快捷分析按钮"
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(subtitle: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val inspectIntent = PendingIntent.getActivity(
            this,
            3,
            Intent(this, MainActivity::class.java)
                .setAction(MainActivity.ACTION_INSPECT_TRAFFIC)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, NetCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("CodeForge 后台流量捕获 · $targetSummaryLabel")
            .setContentText(subtitle)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(null, "切回分析", inspectIntent).build(),
            )
            .addAction(
                Notification.Action.Builder(null, "停止捕获", stopIntent).build(),
            )
            .build()
    }

    private fun refreshNotificationThrottled() {
        val now = System.currentTimeMillis()
        val prev = lastNotifUpdateMs.get()
        if (now - prev < 1_200L) return
        if (lastNotifUpdateMs.compareAndSet(prev, now)) {
            refreshNotification()
        }
    }

    private fun refreshNotification() {
        val st = NetTrafficStore.state.value
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val watchTag = if (st.continuousAiWatch) " · AI 监测中" else ""
        val latestHost = st.recentFlows.firstOrNull()?.let { it.host.ifBlank { it.dstIp } }.orEmpty()
        val hostPart = if (latestHost.isNotBlank()) " · 最新 $latestHost" else ""
        nm.notify(
            NOTIF_ID,
            buildNotification("已抓 ${st.totalFlows} 条（异常 ${st.totalAnomalies}）$watchTag$hostPart"),
        )
    }

    override fun onRevoke() {
        NetTrafficStore.setUserWantRunning(false)
        stopCapture(removeForeground = true)
        super.onRevoke()
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        stopCapture(removeForeground = true)
        super.onDestroy()
    }
}
