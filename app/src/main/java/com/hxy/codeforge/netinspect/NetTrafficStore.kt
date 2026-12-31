package com.hxy.codeforge.netinspect

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 进程级只读流量环形存储、配置持久化、事件流与聚合分析中心（不依赖 Compose / Android UI）。
 */
object NetTrafficStore {

    private const val PREFS_NAME = "net_inspect_prefs"
    private const val KEY_SCOPE = "scope"
    private const val KEY_ALLOWED_PKGS = "allowed_packages"
    private const val KEY_CONTINUOUS_WATCH = "continuous_ai_watch"
    private const val KEY_WATCH_APP = "watch_app_filter"
    private const val KEY_WATCH_HOST = "watch_host_filter"
    private const val KEY_USER_WANT_RUNNING = "user_want_running"

    private const val MAX_FLOWS = 3000
    private val lock = Any()
    private val seq = AtomicLong(0L)
    private val flowsById = LinkedHashMap<Long, NetFlowRecord>(256)

    @Volatile
    private var prefs: SharedPreferences? = null

    private val userWantRunning = AtomicBoolean(false)

    /** 前台 ChatViewModel 与无 UI 后台 CoreService 共享的增量分析游标，杜绝重复分析同一批流。 */
    val lastAutoAnalyzedFlowId = AtomicLong(0L)

    private val _state = MutableStateFlow(NetCaptureState())
    val state: StateFlow<NetCaptureState> = _state.asStateFlow()

    /** 实时流到达/更新事件，供 `wait_flows` 与持续监测模式零轮询即时响应。 */
    private val _flowEvents = MutableSharedFlow<NetFlowRecord>(
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val flowEvents: SharedFlow<NetFlowRecord> = _flowEvents.asSharedFlow()

    /** 装载持久化的抓包范围与持续监测配置，确保 `START_STICKY` 进程复活后不丢目标而误自停。 */
    fun init(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = sp
            val savedScope = runCatching {
                NetCaptureScope.valueOf(sp.getString(KEY_SCOPE, null) ?: NetCaptureScope.SELECTED_APPS.name)
            }.getOrDefault(NetCaptureScope.SELECTED_APPS)
            val savedAllowed = sp.getStringSet(KEY_ALLOWED_PKGS, emptySet()).orEmpty().toSet()
            val savedWatch = sp.getBoolean(KEY_CONTINUOUS_WATCH, false)
            val savedWatchApp = sp.getString(KEY_WATCH_APP, null).orEmpty()
            val savedWatchHost = sp.getString(KEY_WATCH_HOST, null).orEmpty()
            userWantRunning.set(sp.getBoolean(KEY_USER_WANT_RUNNING, false))
            _state.value = _state.value.copy(
                scope = savedScope,
                allowedPackages = savedAllowed,
                continuousAiWatch = savedWatch,
                watchAppFilter = savedWatchApp,
                watchHostFilter = savedWatchHost,
            )
        }
    }

    fun isUserWantRunning(): Boolean = userWantRunning.get()

    fun setUserWantRunning(want: Boolean, sync: Boolean = false) {
        userWantRunning.set(want)
        val editor = prefs?.edit()?.putBoolean(KEY_USER_WANT_RUNNING, want) ?: return
        if (sync) editor.commit() else editor.apply()
    }

    fun updateScope(scope: NetCaptureScope, allowedPackages: Set<String> = _state.value.allowedPackages) {
        synchronized(lock) {
            val clean = allowedPackages.toSet()
            _state.value = _state.value.copy(scope = scope, allowedPackages = clean)
            prefs?.edit()
                ?.putString(KEY_SCOPE, scope.name)
                ?.putStringSet(KEY_ALLOWED_PKGS, clean)
                ?.apply()
        }
    }

    fun setContinuousWatch(
        enabled: Boolean,
        appFilter: String = _state.value.watchAppFilter,
        hostFilter: String = _state.value.watchHostFilter,
    ) {
        synchronized(lock) {
            val cleanApp = appFilter.trim()
            val cleanHost = hostFilter.trim()
            _state.value = _state.value.copy(
                continuousAiWatch = enabled,
                watchAppFilter = cleanApp,
                watchHostFilter = cleanHost,
            )
            prefs?.edit()
                ?.putBoolean(KEY_CONTINUOUS_WATCH, enabled)
                ?.putString(KEY_WATCH_APP, cleanApp)
                ?.putString(KEY_WATCH_HOST, cleanHost)
                ?.apply()
        }
    }

    fun setRunning(running: Boolean, error: String = "", preserveWatch: Boolean = false) {
        synchronized(lock) {
            val cur = _state.value
            _state.value = cur.copy(
                running = running,
                continuousAiWatch = if (running || preserveWatch) cur.continuousAiWatch else false,
                startedAtMs = if (running) System.currentTimeMillis() else cur.startedAtMs,
                activeTcpSessions = if (running) cur.activeTcpSessions else 0,
                lastError = error,
            )
        }
    }

    fun updateActiveTcpCount(count: Int) {
        synchronized(lock) {
            val cur = _state.value
            if (cur.activeTcpSessions != count) {
                _state.value = cur.copy(activeTcpSessions = count)
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            flowsById.clear()
            _state.value = _state.value.copy(
                totalFlows = 0L,
                totalAnomalies = 0L,
                totalUpBytes = 0L,
                totalDownBytes = 0L,
                recentFlows = emptyList(),
            )
        }
    }

    fun beginFlow(
        protocol: String,
        srcIp: String,
        srcPort: Int,
        dstIp: String,
        dstPort: Int,
        appPackage: String = "",
        appName: String = "",
        host: String = "",
        bytesUp: Long = 0L,
    ): Long {
        val id = seq.incrementAndGet()
        val now = System.currentTimeMillis()
        val rec = NetFlowRecord(
            id = id,
            startedAtMs = now,
            updatedAtMs = now,
            protocol = protocol,
            srcIp = srcIp,
            srcPort = srcPort,
            dstIp = dstIp,
            dstPort = dstPort,
            appPackage = appPackage,
            appName = appName,
            host = host,
            bytesUp = bytesUp,
        )
        synchronized(lock) {
            flowsById[id] = rec
            trimOverflowLocked()
            val cur = _state.value
            _state.value = cur.copy(
                latestFlowId = maxOf(cur.latestFlowId, id),
                totalFlows = cur.totalFlows + 1L,
                totalUpBytes = cur.totalUpBytes + bytesUp,
                recentFlows = latestSnapshotLocked(),
            )
        }
        _flowEvents.tryEmit(rec)
        return id
    }

    fun updateFlow(
        id: Long,
        protocol: String? = null,
        appPackage: String? = null,
        appName: String? = null,
        host: String? = null,
        httpMethod: String? = null,
        httpPath: String? = null,
        httpStatus: Int? = null,
        sanitizedHeaders: String? = null,
        addUpBytes: Long = 0L,
        addDownBytes: Long = 0L,
        closed: Boolean? = null,
    ) {
        val updated: NetFlowRecord
        synchronized(lock) {
            val prev = flowsById[id] ?: return
            val now = System.currentTimeMillis()
            val nextProto = protocol?.takeIf { it.isNotBlank() } ?: prev.protocol
            val nextPkg = appPackage?.takeIf { it.isNotBlank() } ?: prev.appPackage
            val nextApp = appName?.takeIf { it.isNotBlank() } ?: prev.appName
            val nextHost = host?.takeIf { it.isNotBlank() } ?: prev.host
            val nextMethod = httpMethod?.takeIf { it.isNotBlank() } ?: prev.httpMethod
            val nextPath = httpPath?.takeIf { it.isNotBlank() } ?: prev.httpPath
            val nextStatus = httpStatus?.takeIf { it > 0 } ?: prev.httpStatus
            val nextHeaders = sanitizedHeaders?.takeIf { it.isNotBlank() } ?: prev.sanitizedHeaders
            val duration = (now - prev.startedAtMs).coerceAtLeast(0L)
            val nextAnomaly = NetPacketParser.detectAnomaly(
                protocol = nextProto,
                dstPort = prev.dstPort,
                httpPath = nextPath,
                httpStatus = nextStatus,
                durationMs = duration,
            )
            val hadAnomaly = prev.anomaly.isNotEmpty()
            val hasAnomaly = nextAnomaly.isNotEmpty()
            updated = prev.copy(
                updatedAtMs = now,
                protocol = nextProto,
                appPackage = nextPkg,
                appName = nextApp,
                host = nextHost,
                httpMethod = nextMethod,
                httpPath = nextPath,
                httpStatus = nextStatus,
                sanitizedHeaders = nextHeaders,
                bytesUp = prev.bytesUp + addUpBytes.coerceAtLeast(0L),
                bytesDown = prev.bytesDown + addDownBytes.coerceAtLeast(0L),
                durationMs = duration,
                anomaly = nextAnomaly,
                closed = closed ?: prev.closed,
            )
            flowsById[id] = updated
            val cur = _state.value
            _state.value = cur.copy(
                totalUpBytes = cur.totalUpBytes + addUpBytes.coerceAtLeast(0L),
                totalDownBytes = cur.totalDownBytes + addDownBytes.coerceAtLeast(0L),
                totalAnomalies = cur.totalAnomalies + if (!hadAnomaly && hasAnomaly) 1L else 0L,
                recentFlows = latestSnapshotLocked(),
            )
        }
        _flowEvents.tryEmit(updated)
    }

    private fun compactKey(s: String): String = s.filterNot { it.isWhitespace() }.lowercase()

    internal fun matchesFilter(
        f: NetFlowRecord,
        appQuery: String = "",
        hostQuery: String = "",
        pathQuery: String = "",
        protocol: String = "",
        onlyAnomalies: Boolean = false,
        sinceFlowId: Long = 0L,
    ): Boolean {
        val aq = appQuery.trim()
        val aqCompact = compactKey(aq)
        val hq = hostQuery.trim()
        val pathQ = pathQuery.trim()
        val pq = protocol.trim()
        val passSince = sinceFlowId <= 0L || f.id > sinceFlowId
        val passApp = aq.isEmpty() ||
            f.appName.contains(aq, ignoreCase = true) ||
            f.appPackage.contains(aq, ignoreCase = true) ||
            (aqCompact.isNotEmpty() && (
                compactKey(f.appName).contains(aqCompact) ||
                    compactKey(f.appPackage).contains(aqCompact)
                ))
        val passHost = hq.isEmpty() ||
            f.host.contains(hq, ignoreCase = true) ||
            f.dstIp.contains(hq, ignoreCase = true) ||
            f.httpPath.contains(hq, ignoreCase = true)
        val passPath = pathQ.isEmpty() ||
            f.httpPath.contains(pathQ, ignoreCase = true) ||
            f.host.contains(pathQ, ignoreCase = true)
        val passProto = pq.isEmpty() || f.protocol.equals(pq, ignoreCase = true)
        val passAnom = !onlyAnomalies || f.anomaly.isNotEmpty()
        return passSince && passApp && passHost && passPath && passProto && passAnom
    }

    fun listFlows(
        appQuery: String = "",
        hostQuery: String = "",
        pathQuery: String = "",
        protocol: String = "",
        onlyAnomalies: Boolean = false,
        sinceFlowId: Long = 0L,
        limit: Int = 50,
    ): List<NetFlowRecord> {
        val cap = limit.coerceIn(1, 200)
        synchronized(lock) {
            return flowsById.values.toList().asReversed().asSequence()
                .filter { f -> matchesFilter(f, appQuery, hostQuery, pathQuery, protocol, onlyAnomalies, sinceFlowId) }
                .take(cap)
                .toList()
        }
    }

    fun getFlow(id: Long): NetFlowRecord? = synchronized(lock) { flowsById[id] }

    fun aggregateByDomain(appQuery: String = "", limit: Int = 40): List<NetDomainStat> {
        val aq = appQuery.trim()
        val snapshot = synchronized(lock) { flowsById.values.toList() }
            .filter { f ->
                aq.isEmpty() ||
                    f.appName.contains(aq, ignoreCase = true) ||
                    f.appPackage.contains(aq, ignoreCase = true)
            }
        return snapshot
            .groupBy { it.host.ifBlank { "${it.dstIp}:${it.dstPort}" } }
            .map { (host, list) ->
                val count = list.size
                NetDomainStat(
                    host = host,
                    flowCount = count,
                    errorCount = list.count { it.httpStatus >= 400 },
                    anomalyCount = list.count { it.anomaly.isNotEmpty() },
                    totalUpBytes = list.sumOf { it.bytesUp },
                    totalDownBytes = list.sumOf { it.bytesDown },
                    avgDurationMs = if (count > 0) list.sumOf { it.durationMs } / count else 0L,
                    maxDurationMs = list.maxOfOrNull { it.durationMs } ?: 0L,
                    protocols = list.map { it.protocol }.toSet(),
                    apps = list.mapNotNull { it.appName.ifBlank { it.appPackage }.takeIf(String::isNotBlank) }.toSet(),
                )
            }
            .sortedWith(compareByDescending<NetDomainStat> { it.anomalyCount }.thenByDescending { it.flowCount })
            .take(limit.coerceIn(1, 100))
    }

    /** 生成适合直接喂给 AI 做实时分析/诊断的紧凑脱敏摘要文本（保留供导出或兜底）。 */
    fun buildAiAnalysisPrompt(): String {
        val st = _state.value
        val domains = aggregateByDomain(limit = 20)
        val anomalies = listFlows(onlyAnomalies = true, limit = 20)
        val latest = listFlows(limit = 25)
        return buildString {
            appendLine("请基于以下本机只读流量捕获快照（已排除 CodeForge 自身，已脱敏凭据/Cookie）进行实时诊断与分析，按「总体态势 → 异常/风险流定位 → 外联域名与延迟分布 → 优化/排查建议」输出结论：")
            appendLine()
            appendLine("- 捕获状态：${if (st.running) "运行中" else "已停止"} | 总流数：${st.totalFlows} | 异常流：${st.totalAnomalies} | 上行 ${st.totalUpBytes} B / 下行 ${st.totalDownBytes} B")
            if (domains.isNotEmpty()) {
                appendLine()
                appendLine("### Top 域名聚合")
                domains.forEach { d ->
                    val appPart = if (d.apps.isNotEmpty()) " [${d.apps.take(2).joinToString(",")}]" else ""
                    appendLine("- ${d.host}$appPart | ${d.protocols.joinToString("/")} | 请求 ${d.flowCount}（异常 ${d.anomalyCount}）| 均值 ${d.avgDurationMs}ms / 最大 ${d.maxDurationMs}ms | ↑${d.totalUpBytes}B ↓${d.totalDownBytes}B")
                }
            }
            if (anomalies.isNotEmpty()) {
                appendLine()
                appendLine("### 本地规则检出异常流")
                anomalies.forEach { f ->
                    val appPart = f.appName.ifBlank { f.appPackage }.takeIf { it.isNotBlank() }?.let { "($it) " }.orEmpty()
                    appendLine("- #${f.id} $appPart[${f.protocol}] ${f.host.ifBlank { f.dstIp }}:${f.dstPort} ${f.httpMethod} ${f.httpPath} HTTP=${f.httpStatus} ${f.durationMs}ms -> ${f.anomaly}")
                }
            }
            if (latest.isNotEmpty()) {
                appendLine()
                appendLine("### 最近流量样本（最多 25 条）")
                latest.forEach { f ->
                    val appPart = f.appName.ifBlank { f.appPackage }.takeIf { it.isNotBlank() }?.let { "($it) " }.orEmpty()
                    val target = f.host.ifBlank { f.dstIp }
                    val extra = if (f.httpMethod.isNotEmpty()) " ${f.httpMethod} ${f.httpPath} (${f.httpStatus})" else ""
                    appendLine("- #${f.id} $appPart[${f.protocol}] $target:${f.dstPort}$extra ↑${f.bytesUp}B ↓${f.bytesDown}B ${f.durationMs}ms")
                }
            }
        }.trim()
    }

    /** 将脱敏后的抓包只读报告写入当前工作区 `net_captures/` 目录。 */
    fun exportToWorkspace(workspaceDir: File): Result<File> = runCatching {
        val dir = File(workspaceDir, "net_captures").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outFile = File(dir, "traffic_$stamp.json")
        val st = _state.value
        val flows = listFlows(limit = 200)
        val domains = aggregateByDomain(limit = 60)

        val root = JSONObject().apply {
            put("generated_at", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(Date()))
            put("read_only", true)
            put("self_excluded", true)
            put("running", st.running)
            put("total_flows", st.totalFlows)
            put("total_anomalies", st.totalAnomalies)
            put("total_up_bytes", st.totalUpBytes)
            put("total_down_bytes", st.totalDownBytes)
            put(
                "domains",
                JSONArray().apply {
                    domains.forEach { d ->
                        put(
                            JSONObject()
                                .put("host", d.host)
                                .put("apps", JSONArray(d.apps.toList()))
                                .put("flow_count", d.flowCount)
                                .put("error_count", d.errorCount)
                                .put("anomaly_count", d.anomalyCount)
                                .put("avg_duration_ms", d.avgDurationMs)
                                .put("max_duration_ms", d.maxDurationMs)
                                .put("up_bytes", d.totalUpBytes)
                                .put("down_bytes", d.totalDownBytes),
                        )
                    }
                },
            )
            put(
                "flows",
                JSONArray().apply {
                    flows.forEach { f ->
                        put(
                            JSONObject()
                                .put("id", f.id)
                                .put("app_package", f.appPackage)
                                .put("app_name", f.appName)
                                .put("protocol", f.protocol)
                                .put("host", f.host)
                                .put("dst", "${f.dstIp}:${f.dstPort}")
                                .put("http_method", f.httpMethod)
                                .put("http_path", f.httpPath)
                                .put("http_status", f.httpStatus)
                                .put("up_bytes", f.bytesUp)
                                .put("down_bytes", f.bytesDown)
                                .put("duration_ms", f.durationMs)
                                .put("anomaly", f.anomaly)
                                .put("headers", f.sanitizedHeaders),
                        )
                    }
                },
            )
        }
        outFile.writeText(root.toString(2))
        outFile
    }

    /** 将当前后台捕获快照轻量落盘至 `filesDir/net_captures/last_capture.json`，防止长时后台记录丢失。 */
    fun persistRollingSnapshot(filesDir: File) {
        val flows = listFlows(limit = 300)
        if (flows.isEmpty()) return
        runCatching {
            val dir = File(filesDir, "net_captures").apply { mkdirs() }
            val outFile = File(dir, "last_capture.json")
            val st = _state.value
            val root = JSONObject().apply {
                put("updated_at_ms", System.currentTimeMillis())
                put("running", st.running)
                put("total_flows", st.totalFlows)
                put("total_anomalies", st.totalAnomalies)
                put(
                    "flows",
                    JSONArray().apply {
                        flows.forEach { f ->
                            put(
                                JSONObject()
                                    .put("id", f.id)
                                    .put("app_package", f.appPackage)
                                    .put("app_name", f.appName)
                                    .put("protocol", f.protocol)
                                    .put("host", f.host)
                                    .put("dst", "${f.dstIp}:${f.dstPort}")
                                    .put("http_method", f.httpMethod)
                                    .put("http_path", f.httpPath)
                                    .put("http_status", f.httpStatus)
                                    .put("up_bytes", f.bytesUp)
                                    .put("down_bytes", f.bytesDown)
                                    .put("duration_ms", f.durationMs)
                                    .put("anomaly", f.anomaly),
                            )
                        }
                    },
                )
            }
            outFile.writeText(root.toString())
        }
    }

    private fun trimOverflowLocked() {
        while (flowsById.size > MAX_FLOWS) {
            val firstKey = flowsById.entries.firstOrNull()?.key ?: break
            flowsById.remove(firstKey)
        }
    }

    private fun latestSnapshotLocked(): List<NetFlowRecord> =
        flowsById.values.toList().asReversed().take(80)
}
