package com.hxy.codeforge.netinspect

/**
 * 内置只读网络流量分析数据模型（纯非 UI 层，不依赖 Compose）。
 *
 * 仅用于授权本机调试与只读诊断分析：
 * - 始终排除本软件（CodeForge）与已选黑名单应用；
 * - 不修改报文、不绕过 TLS/SSL Pinning；
 * - 所有送入 AI 的文本字段均在本地完成凭据/Cookie/Token 脱敏。
 */

enum class NetCaptureScope(val key: String) {
    /** 捕获除本软件与黑名单外的全部应用流量。 */
    ALL_OTHER_APPS("all_other"),
    /** 仅捕获用户显式勾选的白名单目标应用流量。 */
    SELECTED_APPS("selected"),
}

data class NetFlowRecord(
    val id: Long,
    val startedAtMs: Long,
    val updatedAtMs: Long,
    val protocol: String, // "TCP" | "UDP" | "DNS" | "HTTP" | "TLS"
    val srcIp: String,
    val srcPort: Int,
    val dstIp: String,
    val dstPort: Int,
    val appPackage: String = "",
    val appName: String = "",
    val host: String = "", // DNS 域名 / TLS SNI / HTTP Host
    val httpMethod: String = "",
    val httpPath: String = "",
    val httpStatus: Int = 0,
    val sanitizedHeaders: String = "",
    val bytesUp: Long = 0L,
    val bytesDown: Long = 0L,
    val durationMs: Long = 0L,
    val anomaly: String = "",
    val closed: Boolean = false,
)

data class NetDomainStat(
    val host: String,
    val flowCount: Int,
    val errorCount: Int,
    val anomalyCount: Int,
    val totalUpBytes: Long,
    val totalDownBytes: Long,
    val avgDurationMs: Long,
    val maxDurationMs: Long,
    val protocols: Set<String>,
    val apps: Set<String> = emptySet(),
)

data class NetCaptureState(
    val running: Boolean = false,
    val scope: NetCaptureScope = NetCaptureScope.ALL_OTHER_APPS,
    val allowedPackages: Set<String> = emptySet(),
    val continuousAiWatch: Boolean = false,
    val watchAppFilter: String = "",
    val watchHostFilter: String = "",
    val startedAtMs: Long = 0L,
    val latestFlowId: Long = 0L,
    val totalFlows: Long = 0L,
    val totalAnomalies: Long = 0L,
    val totalUpBytes: Long = 0L,
    val totalDownBytes: Long = 0L,
    val activeTcpSessions: Int = 0,
    val lastError: String = "",
    val recentFlows: List<NetFlowRecord> = emptyList(),
)
