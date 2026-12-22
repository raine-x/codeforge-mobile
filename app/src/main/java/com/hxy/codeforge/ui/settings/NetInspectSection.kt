package com.hxy.codeforge.ui.settings

import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.net.VpnService
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hxy.codeforge.core.EnvKit
import com.hxy.codeforge.netinspect.NetCaptureScope
import com.hxy.codeforge.netinspect.NetCaptureService
import com.hxy.codeforge.netinspect.NetFlowRecord
import com.hxy.codeforge.netinspect.NetTrafficStore
import com.hxy.codeforge.phone.PhoneRuntime
import com.hxy.codeforge.phone.PhoneScope
import com.hxy.codeforge.ui.ChatViewModel
import com.hxy.codeforge.ui.common.noRippleClickable
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.common.trf
import com.hxy.codeforge.ui.theme.Clay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 内置只读网络流量分析页（设置 → 能力与扩展 → 流量只读分析）。
 *
 * 硬约束：
 * - 内置能力（不作为外部插件发布），每次启动均由用户经系统 VPN 授权框确认；
 * - 强制排除本软件（CodeForge）与黑名单应用；
 * - 仅只读被动观察元数据（DNS / TLS SNI / 明文 HTTP 头与延迟），不篡改报文、不绕过 TLS，敏感凭据本地脱敏。
 */
@Composable
internal fun NetInspectSection(
    vm: ChatViewModel,
    onDismissSettings: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by NetTrafficStore.state.collectAsStateWithLifecycle()

    var feedback by remember { mutableStateOf("") }
    var filterTab by rememberSaveable { mutableIntStateOf(0) } // 0=全部 1=异常 2=TLS 3=HTTP 4=DNS
    var showAppPicker by remember { mutableStateOf(false) }
    var batteryIgnored by remember {
        mutableStateOf(
            runCatching {
                context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
            }.getOrDefault(false),
        )
    }

    val batteryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) {
        batteryIgnored = runCatching {
            context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(false)
        if (batteryIgnored) {
            feedback = tr("已开启后台保活，切后台可稳定捕获")
        }
    }

    val vpnLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            feedback = tr("正在请求启动本地 VPN…")
            NetCaptureService.start(context)
        } else {
            feedback = tr("未授予系统 VPN 权限，已取消启动")
        }
    }

    androidx.compose.runtime.LaunchedEffect(state.running, state.lastError) {
        when {
            state.lastError.isNotBlank() -> feedback = ""
            state.running -> feedback = if (state.scope == NetCaptureScope.SELECTED_APPS) {
                trf("VPN 已连接 · 仅分析指定的 {0} 个应用（本软件已排除）", state.allowedPackages.size)
            } else {
                tr("VPN 已连接 · 分析全部其他应用（本软件已排除）")
            }
        }
    }

    fun startWithConsent(restartIfRunning: Boolean = false) {
        if (state.scope == NetCaptureScope.SELECTED_APPS && state.allowedPackages.isEmpty()) {
            feedback = tr("当前为「仅选定目标应用」模式，请先选择至少一个待诊断应用")
            return
        }
        val prep = VpnService.prepare(context)
        if (prep != null) {
            vpnLauncher.launch(prep)
        } else if (restartIfRunning && state.running) {
            feedback = tr("正在按新目标重启 VPN…")
            NetCaptureService.restart(context)
        } else {
            feedback = tr("正在请求启动本地 VPN…")
            NetCaptureService.start(context)
        }
    }

    // 1. 顶部状态与启停卡片
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (state.running) tr("流量只读分析 · 运行中") else tr("流量只读分析 · 未启动"),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (state.running) Clay else MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = tr("内置只读能力：强制排除本软件与黑名单，仅观测 DNS / TLS SNI / 明文 HTTP 元数据与延迟，不篡改报文、不绕过加密，敏感头自动脱敏。"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (state.running) MaterialTheme.colorScheme.error else Clay)
                    .noRippleClickable {
                        if (state.running) {
                            NetCaptureService.stop(context)
                            feedback = tr("已停止流量只读分析")
                        } else {
                            startWithConsent()
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    text = if (state.running) tr("停止分析") else tr("开始分析"),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            }
        }

        if (state.lastError.isNotBlank()) {
            Text(
                text = state.lastError,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (feedback.isNotBlank()) {
            Text(
                text = feedback,
                style = MaterialTheme.typography.labelSmall,
                color = Clay,
            )
        }
    }

    Spacer(Modifier.height(10.dp))

    // 1.5 后台保活（忽略电池优化）：避免国产 ROM 切去其他应用后冻结 VPN 线程
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = if (batteryIgnored) tr("后台保活已就绪（已忽略电池优化）") else tr("后台捕获可能被省电策略冻结"),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (batteryIgnored) Clay else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = tr("点击申请忽略电池优化，切换至其他应用时持续稳定抓包"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!batteryIgnored) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(Clay)
                    .noRippleClickable {
                        runCatching {
                            batteryLauncher.launch(
                                Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:${context.packageName}"),
                                ),
                            )
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    text = tr("开启保活"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    // 2. 捕获范围选择（本软件始终排除）
    Text(
        text = tr("捕获范围（本软件始终自动排除）"),
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
    )
    Spacer(Modifier.height(6.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf(
            NetCaptureScope.ALL_OTHER_APPS to tr("全部其他应用"),
            NetCaptureScope.SELECTED_APPS to trf("指定目标 ({0})", state.allowedPackages.size),
        ).forEach { (sc, label) ->
            val selected = state.scope == sc
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selected) Clay else MaterialTheme.colorScheme.surfaceVariant)
                    .noRippleClickable {
                        val wasRunning = state.running
                        NetTrafficStore.updateScope(sc)
                        if (sc == NetCaptureScope.SELECTED_APPS && state.allowedPackages.isEmpty()) {
                            showAppPicker = true
                        } else if (wasRunning) {
                            startWithConsent(restartIfRunning = true)
                        }
                    }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
    if (state.scope == NetCaptureScope.SELECTED_APPS) {
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .noRippleClickable { showAppPicker = true }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            ) {
                Text(
                    text = tr("选择待诊断目标应用"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            if (state.allowedPackages.isNotEmpty()) {
                val namesPreview = remember(state.allowedPackages) {
                    val pm = context.packageManager
                    state.allowedPackages.take(3).joinToString("、") { pkg ->
                        runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
                    } + if (state.allowedPackages.size > 3) "…" else ""
                }
                Text(
                    text = namesPreview,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    // 3. 实时统计 + AI 诊断操作行
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        StatMini(tr("总流数"), "${state.totalFlows}")
        StatMini(tr("异常"), "${state.totalAnomalies}", highlight = state.totalAnomalies > 0L)
        StatMini(tr("上行"), EnvKit.formatFileSize(state.totalUpBytes))
        StatMini(tr("下行"), EnvKit.formatFileSize(state.totalDownBytes))
    }

    Spacer(Modifier.height(10.dp))

    // AI 持续监测开关行
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = tr("AI 持续监测"),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = tr("开启后每 12 秒自动将新增流量增量推送给当前会话 AI 分析"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = state.continuousAiWatch,
            onCheckedChange = { want ->
                if (want && !state.running) {
                    feedback = tr("请先在「设置 → 能力与扩展 → 流量只读分析」开启 VPN 捕获")
                } else {
                    NetTrafficStore.setContinuousWatch(want)
                }
            },
        )
    }

    Spacer(Modifier.height(10.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .background(Clay)
                .noRippleClickable {
                    if (state.running) {
                        NetTrafficStore.setContinuousWatch(true)
                    }
                    vm.send(tr("@traffic 持续监测当前捕获的流量态势、特定应用请求与异常"))
                    onDismissSettings()
                }
                .padding(vertical = 9.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = tr("开启持续监测"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onPrimary,
            )
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .noRippleClickable {
                    vm.send(tr("@traffic 分析当前捕获的流量态势与异常"))
                    onDismissSettings()
                }
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            Text(
                text = tr("单次分析"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .noRippleClickable {
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            NetTrafficStore.exportToWorkspace(PhoneRuntime.workspaceRoot(context))
                        }
                        feedback = res.fold(
                            onSuccess = { f -> trf("已导出脱敏报告：{0}", PhoneRuntime.toWorkspaceRelativePath(context, f)) },
                            onFailure = { e -> trf("导出失败：{0}", e.message ?: "") },
                        )
                    }
                }
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            Text(
                text = tr("导出报告"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .noRippleClickable {
                    NetTrafficStore.clear()
                    feedback = tr("已清空捕获记录")
                }
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            Text(
                text = tr("清空"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }

    Spacer(Modifier.height(12.dp))
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Spacer(Modifier.height(10.dp))

    // 4. 过滤标签 + 实时只读流列表
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(
            0 to tr("全部"),
            1 to tr("异常"),
            2 to "TLS",
            3 to "HTTP",
            4 to "DNS",
        ).forEach { (idx, label) ->
            val sel = filterTab == idx
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (sel) Clay else MaterialTheme.colorScheme.surfaceVariant)
                    .noRippleClickable { filterTab = idx }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (sel) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }

    Spacer(Modifier.height(8.dp))

    val filtered = remember(state.recentFlows, filterTab) {
        when (filterTab) {
            1 -> state.recentFlows.filter { it.anomaly.isNotEmpty() }
            2 -> state.recentFlows.filter { it.protocol == "TLS" }
            3 -> state.recentFlows.filter { it.protocol == "HTTP" }
            4 -> state.recentFlows.filter { it.protocol == "DNS" }
            else -> state.recentFlows
        }
    }

    if (filtered.isEmpty()) {
        Text(
            text = tr("暂无流量记录。启动后切到其他应用操作，这里会实时展示只读元数据与本地异常检测结果。"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp),
        )
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            filtered.take(40).forEach { flow ->
                NetFlowCard(flow)
            }
        }
    }

    if (showAppPicker) {
        NetTargetAppPickerDialog(
            selected = state.allowedPackages,
            onDismiss = { showAppPicker = false },
            onConfirm = { chosen ->
                val wasRunning = state.running
                NetTrafficStore.updateScope(NetCaptureScope.SELECTED_APPS, chosen)
                showAppPicker = false
                if (chosen.isEmpty()) {
                    if (wasRunning) {
                        NetCaptureService.stop(context)
                        feedback = tr("未选择目标应用，已停止 VPN 以防全局拦截")
                    }
                } else if (wasRunning) {
                    feedback = tr("正在按新目标重启 VPN…")
                    NetCaptureService.restart(context)
                }
            },
        )
    }
}

@Composable
private fun StatMini(label: String, value: String, highlight: Boolean = false) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
            fontWeight = FontWeight.SemiBold,
            color = if (highlight) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun NetFlowCard(flow: NetFlowRecord) {
    val hasAnom = flow.anomaly.isNotEmpty()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(
                width = 1.dp,
                color = if (hasAnom) MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                shape = RoundedCornerShape(10.dp),
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = flow.protocol,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                fontWeight = FontWeight.Bold,
                color = Clay,
            )
            val appBadge = flow.appName.ifBlank { flow.appPackage }
            if (appBadge.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = appBadge.take(12),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            Text(
                text = flow.host.ifBlank { "${flow.dstIp}:${flow.dstPort}" },
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${flow.durationMs}ms",
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val subtitle = buildString {
            if (flow.httpMethod.isNotEmpty()) {
                append("${flow.httpMethod} ${flow.httpPath}")
                if (flow.httpStatus > 0) append(" · HTTP ${flow.httpStatus}")
                append(" · ")
            }
            append("${flow.dstIp}:${flow.dstPort} · ↑${EnvKit.formatFileSize(flow.bytesUp)} ↓${EnvKit.formatFileSize(flow.bytesDown)}")
        }
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (hasAnom) {
            Text(
                text = flow.anomaly,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun NetTargetAppPickerDialog(
    selected: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: (Set<String>) -> Unit,
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf(selected) }
    val apps = remember {
        val pm = context.packageManager
        val blocked = PhoneScope.blockedPackages(context)
        pm.getInstalledApplications(0)
            .asSequence()
            .filter { info ->
                info.packageName != context.packageName &&
                    info.packageName !in blocked &&
                    ((info.flags and ApplicationInfo.FLAG_SYSTEM) == 0 || pm.getLaunchIntentForPackage(info.packageName) != null)
            }
            .map { info ->
                info.packageName to pm.getApplicationLabel(info).toString().ifBlank { info.packageName }
            }
            .sortedBy { it.second.lowercase() }
            .toList()
    }
    val filtered = remember(apps, query) {
        val q = query.trim()
        if (q.isEmpty()) apps
        else apps.filter { (pkg, name) -> name.contains(q, ignoreCase = true) || pkg.contains(q, ignoreCase = true) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 1f),
        title = { Text(tr("选择待诊断目标应用")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(tr("搜索应用名称或包名")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp),
                ) {
                    items(filtered, key = { it.first }) { (pkg, name) ->
                        val checked = pkg in draft
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .noRippleClickable {
                                    draft = if (checked) draft - pkg else draft + pkg
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { c ->
                                    draft = if (c) draft + pkg else draft - pkg
                                },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = pkg,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(draft) }) { Text(tr("确定"), color = Clay) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(tr("取消")) }
        },
    )
}
