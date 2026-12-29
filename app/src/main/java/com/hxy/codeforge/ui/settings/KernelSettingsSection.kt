package com.hxy.codeforge.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hxy.codeforge.core.EnvKit
import com.hxy.codeforge.core.KernelApi
import com.hxy.codeforge.model.SkillInfo
import com.hxy.codeforge.model.SubagentPolicy
import com.hxy.codeforge.ui.ChatViewModel
import com.hxy.codeforge.ui.addMcpPlugin
import com.hxy.codeforge.ui.addMemory
import com.hxy.codeforge.ui.common.Glyph
import com.hxy.codeforge.ui.common.GlyphIcon
import com.hxy.codeforge.ui.common.noRippleClickable
import com.hxy.codeforge.ui.compressContext
import com.hxy.codeforge.ui.deleteMcpPlugin
import com.hxy.codeforge.ui.deleteMemory
import com.hxy.codeforge.ui.loadKernelExtras
import com.hxy.codeforge.ui.setBuiltinPlugin
import com.hxy.codeforge.ui.setBuiltinPluginModify
import com.hxy.codeforge.ui.setMcpPlugin
import com.hxy.codeforge.ui.setNotifyEnabled
import com.hxy.codeforge.ui.setPermissionMode
import com.hxy.codeforge.ui.theme.Clay
import com.hxy.codeforge.ui.updateAgentConfig
import com.hxy.codeforge.ui.updateMemory
import com.hxy.codeforge.ui.updateRetryConfig
import com.hxy.codeforge.ui.updateSubagentPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.common.trf

/**
 * 内核设置区：重试机制 / 上下文压缩 / 子智能体策略 / 权限 / 步数 / 通知 / 工作区。
 *
 * 数据全部来自 [ChatViewModel.state] 的 kernelConfig / subagentPolicy / contextUsage
 * （内核 Ready 后 KernelApi 拉取）；写操作经 VM 走 REST，成功后摘要自动回灌。
 *
 * 技能 / 记忆 / 内置插件 / MCP 已拆成独立子页（见本文件下方四个 public 组合函数），
 * 这里不再混排 —— 原来六组挤在一页，手机上要滑很久才能找到目标项。
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun KernelSettingsSection(vm: ChatViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val cfg = state.kernelConfig
    val usage = state.contextUsage

    Text(
        text = tr("内核设置"),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
    )

    if (cfg == null) {
        // 三种「没配置」的原因完全不同，共用一句话会让人无从下手：
        //  - 链路没通：内核进程没起来或 WS 没连上，等自愈循环或点「重试」；
        //  - 链路通了但 /api/config 没读到：REST 那条腿在退避重试，稍等即可。
        val hint = when {
            !state.connected -> tr("内核未连接 —— 等待内核就绪，或点上方横幅的「重试」")
            else -> tr("已连上内核，但配置还没读到 —— 正在自动重试，稍候")
        }
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp),
        )
        return
    }

    Text(
        text = trf("生效模型：{0}（provider={1}，Key {2}）", cfg.displayName, cfg.provider, if (cfg.apiKeySet) tr("已配置") else tr("未配置")),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
    )

    // 重试机制
    SettingsLabel(tr("重试机制"))
    Text(
        text = tr("上游限流/抖动时自动重试；间隔模式 backoff = 1×→2×→3×→6× 封顶。"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
    )
    var attempts by rememberSaveable(cfg.retryMaxAttempts) {
        mutableStateOf(cfg.retryMaxAttempts.takeIf { it > 0 }?.toString() ?: "")
    }
    var intervalSec by rememberSaveable(cfg.retryIntervalSec) {
        mutableStateOf(cfg.retryIntervalSec.takeIf { it > 0 }?.toString() ?: "")
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = attempts,
            onValueChange = { attempts = it.filter { c -> c.isDigit() }.take(2) },
            label = { Text(tr("总尝试次数")) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f),
        )
        OutlinedTextField(
            value = intervalSec,
            onValueChange = { intervalSec = it.filter { c -> c.isDigit() }.take(3) },
            label = { Text(tr("基础间隔(秒)")) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f),
        )
    }
    var retryMode by rememberSaveable(cfg.retryMode) { mutableStateOf(cfg.retryMode) }
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(top = 10.dp),
    ) {
        listOf("backoff" to tr("递增间隔"), "fixed" to tr("固定间隔")).forEach { (id, label) ->
            val selected = retryMode == id
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(18.dp))
                    .background(if (selected) Clay else MaterialTheme.colorScheme.surfaceVariant)
                    .noRippleClickable { retryMode = id }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
    SavePill(tr("保存重试设置")) {
        vm.updateRetryConfig(
            attempts = attempts.toIntOrNull(),
            mode = retryMode,
            intervalSec = intervalSec.toIntOrNull(),
        )
    }

    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(vertical = 14.dp),
    )

    // 上下文压缩
    SettingsLabel(tr("上下文"))
    if (usage != null) {
        // 窗口为 0 时内核按默认预算（120000）执行压缩
        val windowText = if (usage.window > 0) {
            trf("{0} tokens 窗口，压缩线 {1}", usage.window, usage.budget)
        } else {
            trf("未声明模型窗口，内核按默认预算 {0} 压缩", usage.budget)
        }
        val compressedText = if (usage.compressed) tr(" · 已摘要压缩") else ""
        Text(
            text = trf(
                "当前：{0} tokens（占窗口 {1}%）\n{2}{3}",
                usage.used,
                usage.displayPercent,
                windowText,
                compressedText,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp, bottom = 6.dp),
        )
        if (usage.window <= 0) {
            Text(
                text = tr("到「模型服务 → 模型库」给当前模型填输入上限（ctx_in），压缩线才会按真实窗口走。"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
    }
    var compressing by remember { mutableStateOf(false) }
    var compressFeedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    SavePill(
        label = if (compressing) tr("正在压缩上下文…") else tr("立即压缩当前会话"),
        icon = true,
    ) {
        if (!compressing) {
            compressing = true
            compressFeedback = null
            vm.compressContext { ok, msg ->
                compressing = false
                compressFeedback = ok to msg
            }
        }
    }
    compressFeedback?.let { (ok, msg) ->
        Text(
            text = msg,
            style = MaterialTheme.typography.bodySmall,
            color = if (ok) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 6.dp),
        )
    }

    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(vertical = 14.dp),
    )

    // 子智能体策略
    val policy = state.subagentPolicy
    SettingsLabel(tr("子智能体"))
    if (policy == null) {
        Text(
            text = tr("策略读取中或内核不支持。"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 6.dp),
        )
    } else {
        SubagentPolicyEditor(policy) { vm.updateSubagentPolicy(it) }
    }

    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(vertical = 14.dp),
    )

    // 权限三档
    SettingsLabel(tr("权限"))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            "readonly" to tr("只读"),
            "ask" to tr("每次询问"),
            "auto" to tr("自动允许"),
        ).forEach { (id, label) ->
            val selected = cfg.permMode.equals(id, ignoreCase = true)
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(18.dp))
                    .background(if (selected) Clay else MaterialTheme.colorScheme.surfaceVariant)
                    .noRippleClickable {
                        vm.setPermissionMode(
                            com.hxy.codeforge.model.PermissionMode.entries.firstOrNull { it.name.equals(id, true) }
                                ?: return@noRippleClickable,
                        )
                    }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }

    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(vertical = 14.dp),
    )

    // 智能体（步数上限）
    SettingsLabel(tr("智能体"))
    var maxSteps by rememberSaveable(cfg.maxSteps) {
        mutableStateOf(cfg.maxSteps.takeIf { it > 0 }?.toString() ?: "")
    }
    OutlinedTextField(
        value = maxSteps,
        onValueChange = { maxSteps = it.filter { c -> c.isDigit() }.take(4) },
        label = { Text(tr("单轮步数上限（max_steps）")) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
    SavePill(tr("保存智能体设置")) {
        vm.updateAgentConfig(maxSteps = maxSteps.toIntOrNull())
    }

    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(vertical = 14.dp),
    )

    // 通知 & 工作区
    SettingsLabel(tr("通知与工作区"))
    var notifyOn by rememberSaveable { mutableStateOf(AppSettings.notifyEnabled.value) }
    SwitchRow(
        title = tr("任务完成/审批通知"),
        subtitle = tr("后台完成与审批通知"),
        checked = notifyOn,
        onChange = { notifyOn = it; vm.setNotifyEnabled(it) },
    )
    Text(
        text = trf("工作区：{0}", cfg.workDir.ifBlank { tr("未选择（等待界面选择）") }),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 6.dp),
    )

    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(vertical = 14.dp),
    )

    // 诊断：系统自检 + Token 用量
    DiagnosticsBlock(vm)
}

/**
 * 诊断区：系统自检（`GET /api/doctor`）与 Token 用量 / 缓存命中（`GET /api/cost`）。
 *
 * 自检结果要**逐条**展示 —— 内核给的是 `{status, platform, cached_models, checks:[…]}`，
 * 只报一句「正常」等于把有用的细节（哪条策略正则无效、哪个工作区不可用）藏起来。
 */
@Composable
private fun DiagnosticsBlock(vm: ChatViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var doctor by remember { mutableStateOf<KernelApi.DoctorReport?>(null) }
    var doctorError by remember { mutableStateOf<String?>(null) }
    var cost by remember { mutableStateOf<KernelApi.CostReport?>(null) }
    var costError by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    SettingsLabel(tr("诊断"))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(bottom = 6.dp)) {
        SavePillSmall(tr("运行系统自检")) {
            if (busy) return@SavePillSmall
            busy = true
            doctor = null
            doctorError = null
            scope.launch {
                val api = vm.api
                if (api == null) {
                    busy = false
                    doctorError = tr("内核未连接")
                    return@launch
                }
                when (val r = api.getDoctor()) {
                    is KernelApi.ApiResult.Ok -> doctor = r.value
                    is KernelApi.ApiResult.Err -> doctorError = r.message
                }
                busy = false
            }
        }
        SavePillSmall(tr("查看 Token 用量")) {
            if (busy) return@SavePillSmall
            busy = true
            cost = null
            costError = null
            scope.launch {
                val api = vm.api
                if (api == null) {
                    busy = false
                    costError = tr("内核未连接")
                    return@launch
                }
                when (val r = api.getCost(state.currentSessionId)) {
                    is KernelApi.ApiResult.Ok -> cost = r.value
                    is KernelApi.ApiResult.Err -> costError = r.message
                }
                busy = false
            }
        }
    }
    doctorError?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(bottom = 4.dp),
        )
    }
    doctor?.let { d ->
        Text(
            text = trf(
                "自检：{0} · 平台 {1} · 热池 {2} 个模型",
                doctorStatusLabel(d.status),
                d.platform,
                d.cachedModels.size,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        d.checks.forEach { c ->
            Text(
                text = trf("[{0}] {1}：{2}", doctorStatusLabel(c.status), c.name, c.detail),
                style = MaterialTheme.typography.labelSmall,
                color = if (c.status.equals("ok", ignoreCase = true)) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.error
                },
                modifier = Modifier.padding(bottom = 2.dp),
            )
        }
    }
    costError?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(bottom = 4.dp),
        )
    }
    cost?.let { c ->
        c.session?.let { s ->
            Text(
                text = trf(
                    "本会话：输入 {0} · 输出 {1} · 合计 {2} · 缓存命中 {3}%",
                    s.inputTokens,
                    s.outputTokens,
                    s.totalTokens,
                    s.cacheHitPercent.toInt(),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 2.dp),
            )
        }
        Text(
            text = trf(
                "合计：输入 {0} · 输出 {1} · 合计 {2} · 缓存命中 {3}%",
                c.global.inputTokens,
                c.global.outputTokens,
                c.global.totalTokens,
                c.global.cacheHitPercent.toInt(),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 2.dp),
        )
    }
}

/** 自检状态标签（内核给 ok / warn / error）。 */
private fun doctorStatusLabel(status: String): String = when (status.lowercase()) {
    "ok" -> tr("正常")
    "warn" -> tr("警告")
    "error" -> tr("异常")
    else -> status
}

// 记忆

/**
 * 记忆管理（独立子页）。
 *
 * 就地编辑走 `PATCH /api/memory`：内核按数字 id 更新内容，id 不是数字时
 * （字符串回退形态）会把 0 发下去，必然失败 —— 失败横幅会说明原因。
 */
@Composable
fun MemorySection(vm: ChatViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()

    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var draft by rememberSaveable { mutableStateOf("") }
    var memoryInput by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(Unit) { vm.loadKernelExtras() }

    SettingsLabel(trf("记忆（{0}）", state.memories.size))
    if (state.memories.isEmpty()) {
        Text(
            text = tr("暂无记忆（对话中让模型保存，或在这里手动新增）。"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 4.dp),
        )
    }
    state.memories.forEach { (id, content) ->
        if (editingId == id) {
            Column(modifier = Modifier.padding(vertical = 4.dp)) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it.take(400) },
                    label = { Text(tr("编辑记忆内容")) },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 4,
                )
                Row(
                    modifier = Modifier.padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SavePillSmall(tr("保存")) {
                        if (draft.isNotBlank()) {
                            vm.updateMemory(id, draft.trim())
                            editingId = null
                        }
                    }
                    SavePillSmall(tr("取消"), primary = false) { editingId = null }
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = content,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 3,
                )
                Text(
                    text = tr("编辑"),
                    style = MaterialTheme.typography.labelSmall,
                    color = Clay,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .noRippleClickable {
                            editingId = id
                            draft = content
                        }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
                GlyphIcon(
                    glyph = Glyph.Close,
                    size = 14.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.noRippleClickable { vm.deleteMemory(id) },
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = memoryInput,
            onValueChange = { memoryInput = it.take(400) },
            placeholder = { Text(tr("新增一条记忆…")) },
            modifier = Modifier.weight(1f),
            maxLines = 3,
        )
        Text(
            text = tr("添加"),
            style = MaterialTheme.typography.labelMedium,
            color = Clay,
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .noRippleClickable {
                    vm.addMemory(memoryInput)
                    memoryInput = ""
                }
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

// 技能

/**
 * 技能独立页。
 *
 * 数据来自 `state.skillInfos`（内核 `/api/skills` 的 `name` / `display_name` /
 * `description` / `triggers`）。触发词逐个渲染成小胶囊 —— 内核按这些词命中技能，
 * 只写一句固定说明的话，用户没法知道哪些词真的能触发。
 */
@Composable
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
fun SkillsSection(vm: ChatViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    LaunchedEffect(Unit) { vm.loadKernelExtras() }

    var editorTarget by remember { mutableStateOf<SkillInfo?>(null) }
    var editorOpen by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<SkillInfo?>(null) }
    var feedback by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    // 导入 zip：系统选择器拿字节流，直接喂内核 /api/skills/import（内核做防穿越与 zip bomb 校验）
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input -> input.readBytes() }
                }.getOrNull()
            }
            val api = vm.api
            when {
                bytes == null || bytes.isEmpty() -> feedback = false to tr("读取技能包失败")
                api == null -> feedback = false to tr("内核未连接")
                else -> when (val r = api.importSkill(bytes, "workspace")) {
                    is KernelApi.ApiResult.Ok -> {
                        vm.loadKernelExtras()
                        feedback = true to trf("已导入技能 {0}", r.value)
                    }
                    is KernelApi.ApiResult.Err -> feedback = false to r.message
                }
            }
        }
    }

    SettingsLabel(trf("技能（{0}）", state.skillInfos.size))
    Text(
        text = tr("输入框键入 @ 调用技能"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(bottom = 6.dp)) {
        SavePillSmall(tr("新增技能")) {
            editorTarget = null
            editorOpen = true
        }
        SavePillSmall(tr("导入 zip")) { importLauncher.launch("application/zip") }
    }
    feedback?.let { (ok, msg) ->
        Text(
            text = msg,
            style = MaterialTheme.typography.bodySmall,
            color = if (ok) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(bottom = 6.dp),
        )
    }
    if (state.skillInfos.isEmpty()) {
        Text(
            text = tr("暂无技能（在工作区创建 SKILL.md 后由内核发现）。"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 4.dp),
        )
    }
    state.skillInfos.forEach { skill ->
        Column(modifier = Modifier.padding(vertical = 6.dp)) {
            Text(
                text = skill.name.ifBlank { skill.slug },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            // 显示名与 slug 不同时把 slug 也亮出来：@ 补全里用的是 slug
            if (skill.slug.isNotBlank() && skill.slug != skill.name) {
                Text(
                    text = skill.slug,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
            if (skill.description.isNotBlank()) {
                Text(
                    text = skill.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            if (skill.triggers.isNotEmpty()) {
                Text(
                    text = tr("触发"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp, bottom = 3.dp),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    skill.triggers.forEach { t -> TagChip(t) }
                }
            } else if (skill.name.isNotBlank()) {
                Text(
                    text = trf("触发：在输入框键入 @{0}，或在对话中提及该技能", skill.name),
                    style = MaterialTheme.typography.labelSmall,
                    color = Clay,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            // 动作行：只有 workspace / global 两层是用户可写的，内置与兼容层不给开关
            val editable = skill.scope == "workspace" || skill.scope == "global"
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 6.dp),
            ) {
                if (editable) {
                    SavePillSmall(if (skill.enabled) tr("停用") else tr("启用")) {
                        scope.launch {
                            val api = vm.api ?: return@launch
                            when (val r = api.setSkillEnabled(skill.slug, skill.scope, !skill.enabled)) {
                                is KernelApi.ApiResult.Ok -> {
                                    vm.loadKernelExtras()
                                    feedback = true to trf(
                                        "技能 {0} 已{1}",
                                        skill.slug,
                                        if (skill.enabled) tr("停用") else tr("启用"),
                                    )
                                }
                                is KernelApi.ApiResult.Err -> feedback = false to r.message
                            }
                        }
                    }
                    SavePillSmall(tr("编辑")) {
                        editorTarget = skill
                        editorOpen = true
                    }
                }
                SavePillSmall(tr("导出")) {
                    scope.launch {
                        val api = vm.api ?: return@launch
                        when (val r = api.exportSkill(skill.slug)) {
                            is KernelApi.ApiResult.Ok -> {
                                val tmp = java.io.File(context.cacheDir, "${skill.slug}.zip")
                                val written = withContext(Dispatchers.IO) {
                                    runCatching { tmp.writeBytes(r.value) }.isSuccess
                                }
                                val saved = if (written) {
                                    withContext(Dispatchers.IO) { EnvKit.exportFileToDownloads(context, tmp) }
                                } else {
                                    null
                                }
                                tmp.delete()
                                feedback = if (saved != null) {
                                    true to trf("已导出到 {0}", saved.absolutePath)
                                } else {
                                    false to tr("导出失败")
                                }
                            }
                            is KernelApi.ApiResult.Err -> feedback = false to r.message
                        }
                    }
                }
                if (editable) {
                    SavePillSmall(tr("删除")) { pendingDelete = skill }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }

    // 删除是破坏性操作：必须二次确认
    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(tr("删除技能")) },
            text = { Text(trf("确定删除技能「{0}」？该技能目录会被移除，无法撤销。", target.slug)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    scope.launch {
                        val api = vm.api ?: return@launch
                        when (
                            val r = api.deleteSkill(target.slug, target.scope.ifBlank { "workspace" })
                        ) {
                            is KernelApi.ApiResult.Ok -> {
                                vm.loadKernelExtras()
                                feedback = true to tr("技能已删除")
                            }
                            is KernelApi.ApiResult.Err -> feedback = false to r.message
                        }
                    }
                }) { Text(tr("删除")) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text(tr("取消")) }
            },
        )
    }

    if (editorOpen) {
        SkillEditorDialog(
            original = editorTarget,
            onDismiss = { editorOpen = false },
            onSave = { id, scopeSel, display, desc, triggers, body ->
                editorOpen = false
                scope.launch {
                    val api = vm.api ?: return@launch
                    when (
                        val r = api.saveSkill(
                            name = id,
                            scope = scopeSel,
                            displayName = display,
                            description = desc,
                            triggers = triggers,
                            body = body,
                        )
                    ) {
                        is KernelApi.ApiResult.Ok -> {
                            vm.loadKernelExtras()
                            feedback = true to trf("技能 {0} 已保存", id)
                        }
                        is KernelApi.ApiResult.Err -> feedback = false to r.message
                    }
                }
            },
        )
    }
}

/**
 * 技能编辑对话框：新增或修改一个技能的元数据与正文。
 *
 * 编辑时**必须把原正文原样带回**：内核的 POST /api/skills 是整体写回，
 * body 传空等于把 SKILL.md 清空 —— 技能会「保存成功但内容没了」。
 */
@Composable
private fun SkillEditorDialog(
    original: SkillInfo?,
    onDismiss: () -> Unit,
    onSave: (
        name: String,
        scope: String,
        displayName: String,
        description: String,
        triggers: List<String>,
        body: String,
    ) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(original?.slug.orEmpty()) }
    var display by rememberSaveable { mutableStateOf(original?.name.orEmpty()) }
    var desc by rememberSaveable { mutableStateOf(original?.description.orEmpty()) }
    var triggers by rememberSaveable { mutableStateOf(original?.triggers?.joinToString(", ").orEmpty()) }
    // 正文不进 rememberSaveable：SKILL.md 可能很长，塞进 Bundle 有 TransactionTooLarge 风险
    var body by remember { mutableStateOf(original?.body.orEmpty()) }
    var scopeSel by rememberSaveable {
        mutableStateOf(if (original?.scope == "global") "global" else "workspace")
    }
    var err by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (original == null) tr("新增技能") else tr("编辑技能")) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.trim() },
                    label = { Text(tr("技能 ID（英文/短横线）")) },
                    singleLine = true,
                    enabled = original == null,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("workspace" to tr("工作区"), "global" to tr("全局")).forEach { (id, label) ->
                        val selected = scopeSel == id
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (selected) Clay else MaterialTheme.colorScheme.surfaceVariant)
                                .noRippleClickable { scopeSel = id }
                                .padding(horizontal = 14.dp, vertical = 7.dp),
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.onPrimary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = display,
                    onValueChange = { display = it },
                    label = { Text(tr("显示名（可选）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = desc,
                    onValueChange = { desc = it },
                    label = { Text(tr("描述（可选）")) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = triggers,
                    onValueChange = { triggers = it },
                    label = { Text(tr("触发词（逗号分隔）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    label = { Text(tr("正文（SKILL.md）")) },
                    modifier = Modifier.fillMaxWidth(),
                )
                err?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val id = name.trim()
                if (id.isEmpty()) {
                    err = tr("技能 ID 不能为空")
                    return@TextButton
                }
                onSave(
                    id,
                    scopeSel,
                    display.trim(),
                    desc.trim(),
                    triggers.split(",").map { it.trim() }.filter { it.isNotEmpty() },
                    body,
                )
            }) { Text(tr("保存")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(tr("取消")) }
        },
    )
}

// 内置插件

/**
 * 内置插件页。
 *
 * 数据来自 `state.builtinPluginInfos`（内核 `/api/builtin-plugins` 的
 * `id` / `name` / `purpose` / `when_to_use` / `enabled`）。用途与使用场景必须展示：
 * 只有名字和开关的话，用户不知道打开它到底会改变什么行为。
 * 开关沿用 `vm.setBuiltinPlugin`（成功后 VM 自己重拉列表）。
 */
@Composable
fun BuiltinPluginsSection(vm: ChatViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.loadKernelExtras() }

    // 内核没给中文名时用这份兜底（id → 中文名）；内核给了非 id 的 name 优先用它的
    val names = mapOf(
        "skill_creator" to tr("技能创建器"),
        "multi_agent" to tr("多智能体"),
        "plan" to tr("计划模式"),
        "goal_mode" to tr("目标模式"),
        "vulnerability_research" to tr("漏洞挖掘"),
        "reverse_analysis" to tr("逆向分析"),
    )

    SettingsLabel(tr("内置插件"))
    if (state.builtinPluginInfos.isEmpty()) {
        Text(
            text = tr("未读到列表（内核未连接或旧版内核不支持该端点）。"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 4.dp),
        )
    }
    var pendingModifyConfirmId by rememberSaveable { mutableStateOf<String?>(null) }

    state.builtinPluginInfos.forEach { plugin ->
        val title = plugin.name.takeIf { it.isNotBlank() && it != plugin.id }
            ?: names[plugin.id]
            ?: plugin.id
        SwitchRow(
            title = title,
            subtitle = builtinSubtitle(plugin.purpose, plugin.whenToUse),
            checked = plugin.enabled,
            onChange = { vm.setBuiltinPlugin(plugin.id, it) },
        )
        if (plugin.allowModify != null) {
            val modifyOn = plugin.allowModify
            val canToggleModify = plugin.enabled
            val modifySubtitle = when {
                !canToggleModify -> tr("请先开启上方的「逆向分析」总开关；默认仅支持只读分析。")
                modifyOn -> tr("已开启：允许在授权样本中修改字节码/资源并重打包，操作前请保留原始备份。")
                else -> trf("默认关闭（仅只读分析）。开启需先阅读并确认 {0} 秒免责协议。", REVERSE_MODIFY_DISCLAIMER_SECONDS)
            }
            SwitchRow(
                title = tr("允许修改与重打包"),
                subtitle = modifySubtitle,
                checked = modifyOn,
                enabled = canToggleModify,
                modifier = Modifier.padding(start = 16.dp, bottom = 4.dp),
                onChange = { wantEnable ->
                    if (wantEnable) {
                        pendingModifyConfirmId = plugin.id
                    } else {
                        vm.setBuiltinPluginModify(plugin.id, false)
                    }
                },
            )
        }
    }

    pendingModifyConfirmId?.let { targetId ->
        ReverseModifyDisclaimerDialog(
            pluginId = targetId,
            onDismiss = { pendingModifyConfirmId = null },
            onConfirm = {
                pendingModifyConfirmId = null
                vm.setBuiltinPluginModify(targetId, true)
            },
        )
    }
}

internal const val REVERSE_MODIFY_DISCLAIMER_SECONDS = 5

@Composable
private fun ReverseModifyDisclaimerDialog(
    pluginId: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    var secondsLeft by remember(pluginId) { mutableIntStateOf(REVERSE_MODIFY_DISCLAIMER_SECONDS) }
    LaunchedEffect(pluginId) {
        for (s in REVERSE_MODIFY_DISCLAIMER_SECONDS downTo 1) {
            secondsLeft = s
            delay(1000L)
        }
        secondsLeft = 0
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = false),
        shape = RoundedCornerShape(20.dp),
        containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 1f),
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = {
            Text(
                text = tr("开启修改能力免责协议"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = tr("「允许修改与重打包」属于高风险能力，默认关闭。请在确认前完整阅读以下条款："),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = tr("1. 能力范围：开启后，@reverse_analysis 可对 DEX/Smali 字节码、资源、配置或 ELF 产物执行修改、补丁、重打包与重签名调试。"),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = tr("2. 授权边界：仅限用于您拥有合法著作权/所有权的应用、已获书面明确授权的安全评估目标，或合法的 CTF 与教学研究样本。"),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = tr("3. 严禁用途：严禁破解未授权第三方商业软件、绕过付费或许可证校验、植入持久化后门、窃取凭据或实施任何侵权、破坏性操作。"),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = tr("4. 责任与备份：修改与重打包可能导致程序崩溃、签名失效或数据损坏；所有合规审查、风险与法律责任由使用者本人自行承担，操作前请务必备份原始产物。"),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = secondsLeft == 0,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Clay,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Text(if (secondsLeft > 0) trf("请先阅读（{0}s）", secondsLeft) else tr("我已知晓并开启"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(tr("取消"), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
    )
}

/** 内置插件的副标题：用途 + 何时使用；内核没给说明时不编造。 */
private fun builtinSubtitle(purpose: String, whenToUse: String): String {
    val parts = mutableListOf<String>()
    if (purpose.isNotBlank()) parts.add(purpose)
    if (whenToUse.isNotBlank()) parts.add(trf("何时用：{0}", whenToUse))
    return if (parts.isEmpty()) tr("内核未提供用途说明") else parts.joinToString("；")
}

// MCP

/**
 * MCP 服务页（完整表单）。
 *
 * 类型两档：`mcp`（stdio，填启动命令 + 参数）与 `mcp-http`（远程端点）。
 * 环境变量按「键值对」逐行编辑，可增删 —— 单个多行文本框要求用户自己敲
 * `KEY=VALUE`，漏个等号整条就悄悄丢了；提交时聚合成 `Map` 传给
 * `vm.addMcpPlugin(..., env = env)`。
 */
@Composable
fun McpPluginsSection(vm: ChatViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.loadKernelExtras() }

    var adding by rememberSaveable { mutableStateOf(false) }
    var pendingDelete by rememberSaveable { mutableStateOf<String?>(null) }
    var fName by rememberSaveable { mutableStateOf("") }
    var fDisplay by rememberSaveable { mutableStateOf("") }
    var fHttp by rememberSaveable { mutableStateOf(false) }
    var fCommand by rememberSaveable { mutableStateOf("") }
    var fArgs by rememberSaveable { mutableStateOf("") }
    var fEndpoint by rememberSaveable { mutableStateOf("") }
    var fDesc by rememberSaveable { mutableStateOf("") }
    // 环境变量用两条等长列表存键与值：rememberSaveable 能直接存 List<String>，
    // 摆成 Pair 列表就得自己写 Saver，得不偿失。
    var envKeys by rememberSaveable { mutableStateOf(listOf("")) }
    var envValues by rememberSaveable { mutableStateOf(listOf("")) }
    var formError by rememberSaveable { mutableStateOf<String?>(null) }

    SettingsLabel(tr("MCP 服务"))
    Text(
        text = tr("支持 stdio 命令与 HTTP 端点"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 6.dp),
    )

    if (state.mcpPlugins.isEmpty()) {
        Text(
            text = tr("（暂无 MCP 服务，点下方添加）"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 4.dp),
        )
    }

    state.mcpPlugins.forEach { p ->
        val id = p.id
        val name = p.name
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name.ifBlank { id },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = id,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (p.configured && !p.loaded) {
                    // 配置开了但没跑起来：多半是启动命令不可用（npx 缺失 /
                    // 端点不可达）。不提示的话用户只会以为开关坏了。
                    Text(
                        text = tr("已启用但未运行 —— 检查启动命令或端点是否可用"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            // 删除：两次确认，避免误删已配好的服务
            Text(
                text = if (pendingDelete == id) tr("确认删除") else tr("删除"),
                style = MaterialTheme.typography.labelSmall,
                color = if (pendingDelete == id) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .noRippleClickable {
                        if (pendingDelete == id) {
                            vm.deleteMcpPlugin(id)
                            pendingDelete = null
                        } else {
                            pendingDelete = id
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
            // 开关读「配置态」而不是「运行态」：
            // 内核 enabled = configured && loaded，插件加载失败时 loaded=false，
            // 若开关跟着它走，用户点「开」后立刻弹回，看着就是「打不开」。
            // 运行态另用一行小字标注。
            Switch(
                checked = p.configured,
                onCheckedChange = { vm.setMcpPlugin(id, it) },
                colors = SwitchDefaults.colors(checkedTrackColor = Clay),
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }

    if (!adding) {
        Box(
            modifier = Modifier
                .padding(top = 10.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .noRippleClickable { adding = true }
                .padding(horizontal = 14.dp, vertical = 8.dp),
        ) {
            Text(
                text = tr("+ 添加 MCP 服务"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    } else {
        Column(
            modifier = Modifier.padding(top = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = fName,
                onValueChange = { fName = it },
                label = { Text(tr("名称（唯一，用作工具前缀）")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = fDisplay,
                onValueChange = { fDisplay = it },
                label = { Text(tr("显示名（可选）")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    false to "stdio（mcp）",
                    true to "HTTP（mcp-http）",
                ).forEach { (http, label) ->
                    val sel = fHttp == http
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (sel) Clay else MaterialTheme.colorScheme.surfaceVariant)
                            .noRippleClickable { fHttp = http }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (sel) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }

            if (fHttp) {
                OutlinedTextField(
                    value = fEndpoint,
                    onValueChange = { fEndpoint = it },
                    label = { Text(tr("端点 URL（https://…）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                OutlinedTextField(
                    value = fCommand,
                    onValueChange = { fCommand = it },
                    label = { Text(tr("启动命令（如 npx）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = fArgs,
                    onValueChange = { fArgs = it },
                    label = { Text(tr("参数（空格分隔，如 -y @modelcontextprotocol/server-filesystem /sdcard）")) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // 环境变量：一行一对键值，可增删；键为空的行提交时忽略
            Text(
                text = tr("环境变量（可选，KEY 与 VALUE 都填才算一条）"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
            envKeys.indices.forEach { i ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(
                        value = envKeys.getOrElse(i) { "" },
                        onValueChange = { v ->
                            envKeys = envKeys.toMutableList().also { it[i] = v }
                        },
                        label = { Text("KEY") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = envValues.getOrElse(i) { "" },
                        onValueChange = { v ->
                            envValues = envValues.toMutableList().also { it[i] = v }
                        },
                        label = { Text("VALUE") },
                        singleLine = true,
                        modifier = Modifier.weight(1.3f),
                    )
                    Text(
                        text = tr("删"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .noRippleClickable {
                                val k = envKeys.toMutableList().also { it.removeAt(i) }
                                val v = envValues.toMutableList().also { it.removeAt(i) }
                                // 至少留一行空壳，否则整块表单会消失
                                envKeys = k.ifEmpty { listOf("") }
                                envValues = v.ifEmpty { listOf("") }
                            }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .padding(top = 2.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .noRippleClickable {
                        envKeys = envKeys + ""
                        envValues = envValues + ""
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    text = tr("+ 添加变量"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            OutlinedTextField(
                value = fDesc,
                onValueChange = { fDesc = it },
                label = { Text(tr("描述（可选）")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            formError?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(Clay)
                        .noRippleClickable {
                            if (fName.isBlank()) {
                                formError = tr("名称不能为空（内核用作工具前缀）")
                                return@noRippleClickable
                            }
                            if (fHttp && fEndpoint.isBlank()) {
                                formError = tr("HTTP 类型需要填端点 URL")
                                return@noRippleClickable
                            }
                            if (!fHttp && fCommand.isBlank()) {
                                formError = tr("stdio 类型需要填启动命令")
                                return@noRippleClickable
                            }
                            formError = null
                            val envMap = envKeys.indices
                                .mapNotNull { i ->
                                    val key = envKeys[i].trim()
                                    if (key.isEmpty()) {
                                        null
                                    } else {
                                        key to envValues.getOrElse(i) { "" }.trim()
                                    }
                                }
                                .toMap()
                            vm.addMcpPlugin(
                                name = fName.trim(),
                                displayName = fDisplay.trim(),
                                type = if (fHttp) "mcp-http" else "mcp",
                                command = fCommand.trim(),
                                args = fArgs.trim().split(Regex("\\s+")).filter { it.isNotBlank() },
                                endpoint = fEndpoint.trim(),
                                description = fDesc.trim(),
                                env = envMap.toList(),
                            )
                            adding = false
                            fName = ""; fDisplay = ""; fCommand = ""; fArgs = ""
                            fEndpoint = ""; fDesc = ""
                            envKeys = listOf("")
                            envValues = listOf("")
                        }
                        .padding(horizontal = 18.dp, vertical = 9.dp),
                ) {
                    Text(
                        text = tr("添加"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .noRippleClickable {
                            adding = false
                            formError = null
                        }
                        .padding(horizontal = 18.dp, vertical = 9.dp),
                ) {
                    Text(
                        text = tr("取消"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

// 子件

@Composable
private fun SettingsLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(vertical = 6.dp),
    )
}

/** 保存/动作胶囊：复用设置页既有陶土胶囊形态。 */
@Composable
private fun SavePill(label: String, icon: Boolean = false, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .padding(top = 10.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Clay)
            .noRippleClickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon) {
            GlyphIcon(
                glyph = Glyph.Check,
                size = 13.dp,
                color = MaterialTheme.colorScheme.onPrimary,
                strokeWidth = 2.2.dp,
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onPrimary,
        )
    }
}

/** 行内的次级动作（保存/取消）：不占整行，也不抢主按钮的陶土橘。 */
@Composable
private fun SavePillSmall(label: String, primary: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (primary) Clay else MaterialTheme.colorScheme.surfaceVariant)
            .noRippleClickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (primary) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(checkedTrackColor = Clay),
        )
    }
}

/** 触发词小胶囊：纯展示，不加点击手势（点它没有任何语义）。 */
@Composable
private fun TagChip(text: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun SubagentPolicyEditor(policy: SubagentPolicy, onApply: (SubagentPolicy) -> Unit) {
    var enabled by rememberSaveable(policy.enabled) { mutableStateOf(policy.enabled) }
    var maxConcurrent by rememberSaveable(policy.maxConcurrent) { mutableStateOf(policy.maxConcurrent.toString()) }
    var maxSteps by rememberSaveable(policy.maxSteps) { mutableStateOf(policy.maxSteps.toString()) }
    var allowWrite by rememberSaveable(policy.allowWrite) { mutableStateOf(policy.allowWrite) }
    var allowDelete by rememberSaveable(policy.allowDelete) { mutableStateOf(policy.allowDelete) }
    var allowMemory by rememberSaveable(policy.allowMemory) { mutableStateOf(policy.allowMemory) }

    SwitchRow(tr("启用子智能体"), tr("允许主智能体并行委派探查/实现/验证任务"), enabled) { enabled = it }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
        OutlinedTextField(
            value = maxConcurrent,
            onValueChange = { maxConcurrent = it.filter { c -> c.isDigit() }.take(2) },
            label = { Text(tr("并发上限")) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f),
        )
        OutlinedTextField(
            value = maxSteps,
            onValueChange = { maxSteps = it.filter { c -> c.isDigit() }.take(5) },
            label = { Text(tr("步数上限")) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f),
        )
    }
    SwitchRow(tr("允许写文件"), tr("子任务可直接落盘（否则只读）"), allowWrite) { allowWrite = it }
    SwitchRow(tr("允许删文件"), "", allowDelete) { allowDelete = it }
    SwitchRow(tr("允许写记忆"), tr("子任务可保存用户记忆"), allowMemory) { allowMemory = it }
    SavePill(tr("保存子智能体策略")) {
        onApply(
            SubagentPolicy(
                enabled = enabled,
                maxConcurrent = maxConcurrent.toIntOrNull() ?: policy.maxConcurrent,
                maxSteps = maxSteps.toIntOrNull() ?: policy.maxSteps,
                allowWrite = allowWrite,
                allowDelete = allowDelete,
                allowMemory = allowMemory,
            ),
        )
    }
}
