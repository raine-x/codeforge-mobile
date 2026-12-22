package com.hxy.codeforge.ui

import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.hxy.codeforge.core.BuiltinSkills
import com.hxy.codeforge.core.CoreTransport
import com.hxy.codeforge.core.EnvKit
import com.hxy.codeforge.core.KernelApi
import com.hxy.codeforge.core.ModelPresets
import com.hxy.codeforge.core.NOTICE_COMPRESS_DONE
import com.hxy.codeforge.core.NOTICE_COMPRESS_START
import com.hxy.codeforge.core.PluginInstaller
import com.hxy.codeforge.core.PluginSkills
import com.hxy.codeforge.netinspect.TrafficSkillDeployer
import com.hxy.codeforge.phone.PhoneControlPrefs
import com.hxy.codeforge.phone.PhoneMcpStatus
import com.hxy.codeforge.phone.PhoneRuntime
import com.hxy.codeforge.phone.PhoneSkillDeployer
import com.hxy.codeforge.phone.PhoneToolDispatcher
import com.hxy.codeforge.phone.PhoneToolRegistry
import kotlinx.coroutines.sync.withLock
import com.hxy.codeforge.model.BuiltinPluginInfo
import com.hxy.codeforge.model.ChatMessage
import com.hxy.codeforge.model.InstallVersionRelation
import com.hxy.codeforge.model.KernelConfigSummary
import com.hxy.codeforge.model.LibraryModel
import com.hxy.codeforge.model.MsgRole
import com.hxy.codeforge.model.NoticeKind
import com.hxy.codeforge.model.PendingPluginInstall
import com.hxy.codeforge.model.PermissionMode
import com.hxy.codeforge.model.ProjectItem
import com.hxy.codeforge.model.SessionItem
import com.hxy.codeforge.model.SubagentPolicy
import com.hxy.codeforge.ui.browser.ElementInsert
import com.hxy.codeforge.ui.browser.PickedElement
import com.hxy.codeforge.ui.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.common.trf

/** 添加一个 MCP 插件（stdio 或远程 HTTP），内核会增量热加载。 */
fun ChatViewModel.addMcpPlugin(
    name: String,
    displayName: String,
    type: String,
    command: String,
    args: List<String>,
    endpoint: String,
    description: String,
    env: List<Pair<String, String>> = emptyList(),
) {
    val a = api ?: run { bannerNoKernel(); return }
    viewModelScope.launch {
        when (val r = a.addMcpPlugin(name, displayName, type, command, args, endpoint, description, env)) {
            is KernelApi.ApiResult.Ok -> {
                loadKernelExtras()
                refreshConfigSummary()
                toast(trf("已添加 MCP：{0}", name))
            }

            is KernelApi.ApiResult.Err ->
                _state.update { it.copy(banner = Banner(r.message, true)) }
        }
    }
}

/** 删除一个 MCP 插件。 */
fun ChatViewModel.deleteMcpPlugin(name: String) {
    if (name.equals("phone", ignoreCase = true)) {
        setPhoneControlMasterEnabled(false)
        return
    }
    if (name.equals("traffic", ignoreCase = true)) {
        toast(tr("流量只读分析为内置能力，无法删除"))
        return
    }
    val a = api ?: run { bannerNoKernel(); return }
    viewModelScope.launch {
        when (val r = a.deleteMcpPlugin(name)) {
            is KernelApi.ApiResult.Ok -> {
                loadKernelExtras()
                refreshConfigSummary()
                toast(trf("已删除 MCP：{0}", name))
            }

            is KernelApi.ApiResult.Err ->
                _state.update { it.copy(banner = Banner(r.message, true)) }
        }
    }
}

/** 解析当前活跃工作区路径（与 applySessionSpaceNow 优先级一致）。 */
internal fun ChatViewModel.resolveActiveWorkspace(): String {
    val st = _state.value
    val sessionWs = st.sessions.firstOrNull { it.id == st.currentSessionId }
        ?.workspace?.takeUnless { it.isBlank() }
    return sessionWs
        ?: st.currentWorkspace.takeUnless { it.isBlank() }
        ?: st.kernelConfig?.workDir?.takeUnless { it.isBlank() }
        ?: EnvKit.inboxSpace(getApplication()).absolutePath
}

/** 刷新已安装插件列表（含当前工作区的技能同步状态）。 */
fun ChatViewModel.refreshInstalledPlugins(workspaceOverride: String? = null) {
    val app = getApplication<android.app.Application>()
    val ws = workspaceOverride?.takeUnless { it.isBlank() } ?: resolveActiveWorkspace()
    viewModelScope.launch(Dispatchers.IO) {
        val list = PluginInstaller.listInstalled(app.filesDir, ws)
        _state.update { it.copy(installedPlugins = list) }
    }
}

/** 单独刷新一次内核 config（用于插件变更后追平 `kernelConfig.tools` 工具清单）。 */
internal fun ChatViewModel.refreshConfigSummary() {
    val a = api ?: return
    viewModelScope.launch {
        when (val r = a.getConfig()) {
            is KernelApi.ApiResult.Ok -> _state.update { it.copy(kernelConfig = r.value) }
            is KernelApi.ApiResult.Err -> Unit
        }
    }
}

/**
 * 把插件技能同步到当前工作区与已知本地工作区，然后通知内核重读技能列表。
 */
private suspend fun ChatViewModel.syncPluginSkillsEverywhere() {
    val app = getApplication<android.app.Application>()
    val activeWs = resolveActiveWorkspace()
    val targets = buildSet {
        if (activeWs.isNotBlank()) add(activeWs)
        add(EnvKit.inboxSpace(app).absolutePath)
        _state.value.projects.forEach { p ->
            if (p.workspace.isNotBlank()) add(p.workspace)
        }
    }
    withContext(Dispatchers.IO) {
        targets.forEach { ws -> PluginSkills.sync(app.filesDir, ws) }
    }
    refreshInstalledPlugins(activeWs)
}

/**
 * 暂存并校验 `.cfplugin` 安装包，生成安装预览 [PendingPluginInstall]（校验失败即删暂存）。
 */
fun ChatViewModel.installPlugin(uri: Uri) {
    if (_state.value.pluginBusy) return
    val app = getApplication<android.app.Application>()
    _state.update { it.copy(pluginBusy = true) }
    viewModelScope.launch(Dispatchers.IO) {
        // 先清理旧暂存（若上次打开了预览还没确认又选了新包）
        _state.value.pendingPluginInstall?.stagedPath?.let { runCatching { java.io.File(it).delete() } }

        val fileName = resolveUriDisplayName(app, uri)
        val staged = when (val sr = PluginInstaller.stageUriToIncoming(app, uri, fileName)) {
            is PluginInstaller.InstallResult.Ok -> sr.value
            is PluginInstaller.InstallResult.Err -> {
                _state.update { it.copy(pluginBusy = false, banner = Banner(sr.message, isError = true)) }
                return@launch
            }
        }

        val st = _state.value
        val installed = PluginInstaller.listInstalled(app.filesDir, resolveActiveWorkspace())
        val installedIds = installed.map { it.id }.toSet()
        val manualIds = st.mcpPlugins.map { it.id }.filter { it !in installedIds }.toSet()
        val builtinSlugs = BuiltinSkills.builtinSlugs(app)
        val kernelTools = st.kernelConfig?.tools.orEmpty()

        when (val ir = PluginInstaller.inspectStagedPackage(
            stagedFile = staged,
            sourceFileName = fileName,
            installedPlugins = installed,
            kernelTools = kernelTools,
            builtinSkillSlugs = builtinSlugs,
            manualMcpIds = manualIds,
        )) {
            is PluginInstaller.InstallResult.Ok -> {
                _state.update {
                    it.copy(
                        installedPlugins = installed,
                        pendingPluginInstall = ir.value,
                        pluginBusy = false,
                    )
                }
            }
            is PluginInstaller.InstallResult.Err -> {
                staged.delete()
                _state.update {
                    it.copy(
                        pendingPluginInstall = null,
                        pluginBusy = false,
                        banner = Banner(ir.message, isError = true),
                    )
                }
            }
        }
    }
}

/** 取消待确认的插件安装预览并清理暂存包。 */
fun ChatViewModel.cancelPendingPluginInstall() {
    val pending = _state.value.pendingPluginInstall
    _state.update { it.copy(pendingPluginInstall = null) }
    if (pending != null) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { java.io.File(pending.stagedPath).delete() }
        }
    }
}

/** 拉取远端插件商店索引（默认 Gitee 官方源，支持自定义索引 URL）。 */
fun ChatViewModel.refreshPluginStore(force: Boolean = false) {
    val cur = _state.value
    if (cur.storeLoading) return
    if (!force && cur.storeCatalog != null) return
    val customUrl = com.hxy.codeforge.ui.settings.AppSettings.pluginStoreUrl.value
    _state.update { it.copy(storeLoading = true, storeError = null) }
    viewModelScope.launch {
        val res = com.hxy.codeforge.core.PluginStoreClient.fetchCatalog(customUrl)
        res.onSuccess { catalog ->
            _state.update {
                it.copy(
                    storeCatalog = catalog,
                    storeLoading = false,
                    storeError = null,
                )
            }
        }.onFailure { err ->
            _state.update {
                it.copy(
                    storeLoading = false,
                    storeError = err.message ?: tr("加载插件商店失败"),
                )
            }
        }
    }
}

/** 更新自定义插件商店源地址并立即刷新目录（空串恢复默认官方源）。 */
fun ChatViewModel.updatePluginStoreUrl(url: String) {
    com.hxy.codeforge.ui.settings.AppSettings.setPluginStoreUrl(url)
    _state.update { it.copy(storeCatalog = null, storeError = null) }
    refreshPluginStore(force = true)
}

/** 从远端插件商店下载并校验 `.cfplugin`，然后复用既有安全安装预览弹窗确认安装/升级。 */
fun ChatViewModel.downloadStorePlugin(item: com.hxy.codeforge.model.StorePluginItem) {
    if (_state.value.pluginBusy || _state.value.storeDownloadingId != null) return
    val app = getApplication<android.app.Application>()
    _state.update { it.copy(pluginBusy = true, storeDownloadingId = item.id) }
    viewModelScope.launch(Dispatchers.IO) {
        _state.value.pendingPluginInstall?.stagedPath?.let { runCatching { java.io.File(it).delete() } }

        val dlRes = com.hxy.codeforge.core.PluginStoreClient.downloadToIncoming(app, item)
        val staged = dlRes.getOrElse { err ->
            _state.update {
                it.copy(
                    pluginBusy = false,
                    storeDownloadingId = null,
                    banner = Banner(trf("下载插件失败：{0}", err.message ?: ""), isError = true),
                )
            }
            return@launch
        }

        val st = _state.value
        val installed = PluginInstaller.listInstalled(app.filesDir, resolveActiveWorkspace())
        val installedIds = installed.map { it.id }.toSet()
        val manualIds = st.mcpPlugins.map { it.id }.filter { it !in installedIds }.toSet()
        val builtinSlugs = BuiltinSkills.builtinSlugs(app)
        val kernelTools = st.kernelConfig?.tools.orEmpty()
        val fileName = "${item.id}-${item.version}.cfplugin"

        when (val ir = PluginInstaller.inspectStagedPackage(
            stagedFile = staged,
            sourceFileName = fileName,
            installedPlugins = installed,
            kernelTools = kernelTools,
            builtinSkillSlugs = builtinSlugs,
            manualMcpIds = manualIds,
        )) {
            is PluginInstaller.InstallResult.Ok -> {
                _state.update {
                    it.copy(
                        installedPlugins = installed,
                        pendingPluginInstall = ir.value,
                        pluginBusy = false,
                        storeDownloadingId = null,
                    )
                }
            }
            is PluginInstaller.InstallResult.Err -> {
                staged.delete()
                _state.update {
                    it.copy(
                        pendingPluginInstall = null,
                        pluginBusy = false,
                        storeDownloadingId = null,
                        banner = Banner(ir.message, isError = true),
                    )
                }
            }
        }
    }
}

/**
 * 确认安装 [ChatUiState.pendingPluginInstall]：
 * 1. 落盘到 `filesDir/plugins/<id>/<version>/` + `install.json`；
 * 2. 可执行插件向内核注册（升级/重装先 `DELETE` 再 `POST`）；若内核拒绝则回滚磁盘目录；
 * 3. 同步随包技能到工作区并刷新工具与技能列表。
 */
fun ChatViewModel.confirmPluginInstall(
    allowDowngrade: Boolean = false,
    secrets: Map<String, String> = emptyMap(),
    onDone: (ok: Boolean, error: String?) -> Unit = { _, _ -> },
) {
    val pending = _state.value.pendingPluginInstall ?: return
    if (_state.value.pluginBusy) return
    val manifest = pending.manifest
    val a = api
    if (!manifest.isPureSkill && a == null) {
        val msg = tr("内核未连接，暂时无法安装可执行插件")
        toast(msg, isError = true)
        onDone(false, msg)
        return
    }

    val app = getApplication<android.app.Application>()
    _state.update { it.copy(pluginBusy = true) }
    viewModelScope.launch {
        val commitRes = withContext(Dispatchers.IO) {
            PluginInstaller.commitStagedInstall(
                filesDir = app.filesDir,
                pending = pending,
                allowDowngrade = allowDowngrade,
                secrets = secrets,
            )
        }
        val installed = when (commitRes) {
            is PluginInstaller.InstallResult.Ok -> commitRes.value
            is PluginInstaller.InstallResult.Err -> {
                _state.update { it.copy(pluginBusy = false, banner = Banner(commitRes.message, isError = true)) }
                onDone(false, commitRes.message)
                return@launch
            }
        }

        if (!manifest.isPureSkill && a != null) {
            // 升级或重装先卸载旧工具，防残留旧 id.* 工具
            if (pending.versionRelation != InstallVersionRelation.FRESH ||
                _state.value.mcpPlugins.any { it.id == manifest.id }
            ) {
                a.deleteMcpPlugin(manifest.id)
            }
            val regRes = a.addMcpPlugin(
                name = manifest.id,
                displayName = manifest.name,
                type = manifest.type,
                command = manifest.command,
                args = manifest.args,
                endpoint = manifest.endpoint,
                description = manifest.description,
                env = installed.mergedEnv(),
            )
            if (regRes is KernelApi.ApiResult.Err) {
                // 注册失败且是新安装时回滚磁盘目录，不留半装状态
                if (pending.versionRelation == InstallVersionRelation.FRESH) {
                    withContext(Dispatchers.IO) {
                        PluginInstaller.uninstall(app.filesDir, manifest.id)
                    }
                }
                _state.update { it.copy(pluginBusy = false, banner = Banner(regRes.message, isError = true)) }
                onDone(false, regRes.message)
                return@launch
            }
            if (!installed.enabled) {
                a.setPlugin(manifest.id, false)
            }
        }

        withContext(Dispatchers.IO) {
            runCatching { java.io.File(pending.stagedPath).delete() }
        }
        syncPluginSkillsEverywhere()
        _state.update { it.copy(pendingPluginInstall = null, pluginBusy = false) }
        loadKernelExtras()
        refreshConfigSummary()
        val actionVerb = when (pending.versionRelation) {
            InstallVersionRelation.FRESH -> tr("已安装")
            InstallVersionRelation.UPGRADE -> tr("已升级")
            InstallVersionRelation.REINSTALL -> tr("已重新安装")
            InstallVersionRelation.DOWNGRADE -> tr("已降级安装")
        }
        toast("$actionVerb：${manifest.name} v${manifest.version}")
        onDone(true, null)
    }
}

/**
 * 启停已安装的插件（可执行包 + 纯文本技能包统一入口）。
 *
 * - 可执行包：写 `install.json.enabled` + 调内核 `PATCH /api/plugins` + 同步随包技能；
 * - 纯文本技能包：写 `install.json.enabled` + 同步工作区（停用即移除工作区副本，启用即重铺）。
 */
fun ChatViewModel.setPluginEnabled(id: String, enabled: Boolean) {
    val app = getApplication<android.app.Application>()
    val target = _state.value.installedPlugins.firstOrNull { it.id == id }
    if (target == null) {
        // 手动添加的 MCP 条目回退走原有方法
        setMcpPlugin(id, enabled)
        return
    }
    viewModelScope.launch {
        val a = api
        if (!target.manifest.isPureSkill) {
            if (a == null) {
                bannerNoKernel()
                return@launch
            }
            when (val r = a.setPlugin(id, enabled)) {
                is KernelApi.ApiResult.Ok -> Unit
                is KernelApi.ApiResult.Err -> {
                    _state.update { it.copy(banner = Banner(r.message, isError = true)) }
                    return@launch
                }
            }
        }
        withContext(Dispatchers.IO) {
            PluginInstaller.setPluginEnabled(app.filesDir, id, enabled)
        }
        syncPluginSkillsEverywhere()
        loadKernelExtras()
        refreshConfigSummary()
        toast(if (enabled) trf("已启用 {0}", target.manifest.name) else trf("已停用 {0}", target.manifest.name))
    }
}

/**
 * 卸载已安装的插件：
 * 1. 可执行插件先调 `DELETE /api/plugins?name=` 卸载工具；
 * 2. 删 `filesDir/plugins/<id>`；
 * 3. 同步器清理带 `plugin.marker` 的工作区技能目录（绝不碰用户自建或内置技能）；
 * 4. 刷新插件、技能与工具列表。
 */
fun ChatViewModel.uninstallPlugin(id: String) {
    val app = getApplication<android.app.Application>()
    val target = _state.value.installedPlugins.firstOrNull { it.id == id }
    if (target == null) {
        deleteMcpPlugin(id)
        return
    }
    viewModelScope.launch {
        val a = api
        if (!target.manifest.isPureSkill && a != null) {
            when (val r = a.deleteMcpPlugin(id)) {
                is KernelApi.ApiResult.Ok -> Unit
                is KernelApi.ApiResult.Err -> {
                    // 若内核里本就不存在该条目（比如曾被手动删过），仍允许继续卸载本地包
                    if (_state.value.mcpPlugins.any { it.id == id }) {
                        _state.update { it.copy(banner = Banner(r.message, isError = true)) }
                        return@launch
                    }
                }
            }
        }
        withContext(Dispatchers.IO) {
            PluginInstaller.uninstall(app.filesDir, id)
        }
        syncPluginSkillsEverywhere()
        loadKernelExtras()
        refreshConfigSummary()
        toast(trf("已卸载插件：{0}", target.manifest.name))
    }
}

/**
 * 保存插件密钥（`permissions.secrets`）：
 * 写回 `install.json`，并对可执行插件执行 `deleteMcpPlugin` + `addMcpPlugin(env=...)` 热重载生效。
 */
fun ChatViewModel.savePluginSecrets(
    id: String,
    secrets: Map<String, String>,
    onDone: (ok: Boolean, message: String?) -> Unit = { _, _ -> },
) {
    val app = getApplication<android.app.Application>()
    val target = _state.value.installedPlugins.firstOrNull { it.id == id } ?: run {
        onDone(false, trf("找不到插件：{0}", id))
        return
    }
    val a = api
    if (!target.manifest.isPureSkill && a == null) {
        bannerNoKernel()
        onDone(false, tr("内核未连接"))
        return
    }
    viewModelScope.launch {
        val updatedRes = withContext(Dispatchers.IO) {
            PluginInstaller.updatePluginSecrets(app.filesDir, id, secrets)
        }
        val updated = when (updatedRes) {
            is PluginInstaller.InstallResult.Ok -> updatedRes.value
            is PluginInstaller.InstallResult.Err -> {
                onDone(false, updatedRes.message)
                return@launch
            }
        }
        if (!updated.manifest.isPureSkill && a != null) {
            val m = updated.manifest
            a.deleteMcpPlugin(m.id)
            when (val ar = a.addMcpPlugin(
                name = m.id,
                displayName = m.name,
                type = m.type,
                command = m.command,
                args = m.args,
                endpoint = m.endpoint,
                description = m.description,
                env = updated.mergedEnv(),
            )) {
                is KernelApi.ApiResult.Ok -> {
                    if (!updated.enabled) {
                        a.setPlugin(m.id, false)
                    }
                }
                is KernelApi.ApiResult.Err -> {
                    _state.update { it.copy(banner = Banner(ar.message, isError = true)) }
                    onDone(false, ar.message)
                    return@launch
                }
            }
        }
        refreshInstalledPlugins()
        loadKernelExtras()
        refreshConfigSummary()
        onDone(true, tr("密钥已保存并生效"))
    }
}

private fun resolveUriDisplayName(context: android.content.Context, uri: Uri): String {
    val fromCursor = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
    return fromCursor?.takeIf { it.isNotBlank() }
        ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        ?: "plugin.cfplugin"
}

/** 切换手机操控总开关并同步内置 Streamable HTTP MCP 与 `@phone` 技能。 */
fun ChatViewModel.setPhoneControlMasterEnabled(enabled: Boolean) {
    val app = getApplication<android.app.Application>()
    PhoneControlPrefs.setMasterEnabled(app, enabled)
    syncPhoneControlPlugin()
    toast(if (enabled) tr("手机操控已开启（@phone）") else tr("手机操控已关闭"))
}

/**
 * 协调内置 `PhoneMcpServer` 生命周期、内核 `/api/plugins` (`phone` mcp-http) 与工作区 `.codeforge/skills/phone/`。
 *
 * 因本地环回服务每次启动使用随机端口与令牌，内核重启或总开关切换后需核对端点并在不一致时热重载。
 */
fun ChatViewModel.syncPhoneControlPlugin() {
    viewModelScope.launch {
        syncPhoneControlPluginNow()
    }
}

internal suspend fun ChatViewModel.syncPhoneControlPluginNow(forceForTraffic: Boolean = false) {
    val app = getApplication<android.app.Application>()
    phoneSyncMutex.withLock {
        val phoneMasterOn = PhoneControlPrefs.config.value.masterEnabled
        val targets = buildSet {
            val activeWs = resolveActiveWorkspace()
            if (activeWs.isNotBlank()) add(activeWs)
            add(EnvKit.inboxSpace(app).absolutePath)
            _state.value.projects.forEach { p ->
                if (p.workspace.isNotBlank()) add(p.workspace)
            }
        }

        // 1. 始终保持环回服务在线，为内置流量分析 `traffic` 通道（/mcp-traffic/<token>）提供零依赖服务；
        //    这样 `traffic.net_traffic_inspect` 不走 `phone.*` 前缀，不会被 Go 内核 `routeTool` 隐藏。
        val phoneEndpoint = runCatching {
            withContext(Dispatchers.IO) { PhoneToolDispatcher.startServer() }
        }.getOrElse { e ->
            if (phoneMasterOn) {
                PhoneRuntime.mcpStatus.value = PhoneMcpStatus.Error(trf("MCP 服务启动失败：{0}", e.message))
            }
            return@withLock
        }
        val trafficEndpoint = PhoneToolDispatcher.trafficEndpoint()

        withContext(Dispatchers.IO) {
            targets.forEach { ws ->
                PhoneSkillDeployer.sync(ws, phoneMasterOn)
                TrafficSkillDeployer.sync(ws, true)
            }
        }

        val a = api ?: return@withLock
        val currentPlugins = (a.listPlugins() as? KernelApi.ApiResult.Ok)?.value.orEmpty()

        // 2. 始终同步内置 `traffic` 通道（与手机操控总开关完全解耦）
        if (trafficEndpoint.isNotBlank()) {
            val existingTraffic = currentPlugins.firstOrNull { it.id.equals("traffic", ignoreCase = true) }
            if (existingTraffic == null || existingTraffic.endpoint != trafficEndpoint) {
                if (existingTraffic != null) {
                    a.deleteMcpPlugin("traffic")
                }
                a.addMcpPlugin(
                    name = "traffic",
                    displayName = tr("流量只读分析"),
                    type = "mcp-http",
                    command = "",
                    args = emptyList(),
                    endpoint = trafficEndpoint,
                    description = tr("内置只读网络流量全自动抓包、按应用筛选与持续监测"),
                )
            } else if (!existingTraffic.configured || !existingTraffic.loaded) {
                a.setPlugin("traffic", true)
            }
        }

        // 3. 按手机操控总开关同步 `phone` 通道（关闭时不杀共享环回 server，避免影响内置 `traffic` 通道）
        val existingPhone = currentPlugins.firstOrNull { it.id.equals("phone", ignoreCase = true) }
        if (!phoneMasterOn) {
            PhoneRuntime.mcpStatus.value = PhoneMcpStatus.Stopped
            if (existingPhone != null) {
                a.deleteMcpPlugin("phone")
            }
            loadKernelExtras()
            refreshConfigSummary()
            return@withLock
        }

        if (existingPhone == null || existingPhone.endpoint != phoneEndpoint) {
            if (existingPhone != null) {
                a.deleteMcpPlugin("phone")
            }
            when (
                val addRes = a.addMcpPlugin(
                    name = "phone",
                    displayName = tr("手机操控"),
                    type = "mcp-http",
                    command = "",
                    args = emptyList(),
                    endpoint = phoneEndpoint,
                    description = tr("手机屏幕观察、界面操控、应用管理、系统设置、截屏录屏录音与日程通讯 MCP"),
                )
            ) {
                is KernelApi.ApiResult.Err -> {
                    PhoneRuntime.mcpStatus.value = PhoneMcpStatus.Error(trf("向内核注册 @phone 失败：{0}", addRes.message))
                }
                is KernelApi.ApiResult.Ok -> Unit
            }
        } else if (!existingPhone.configured || !existingPhone.loaded) {
            a.setPlugin("phone", true)
        }

        // 确认内核实际加载结果
        val latest = (a.listPlugins() as? KernelApi.ApiResult.Ok)
            ?.value?.firstOrNull { it.id.equals("phone", ignoreCase = true) }
        if (latest?.loaded == true) {
            PhoneRuntime.mcpStatus.value = PhoneMcpStatus.Running(
                port = phoneEndpoint.substringAfter("127.0.0.1:").substringBefore('/').toIntOrNull() ?: 0,
                endpoint = phoneEndpoint,
                toolCount = PhoneToolRegistry.tools.size,
            )
        } else if (latest != null && !latest.loaded) {
            PhoneRuntime.mcpStatus.value = PhoneMcpStatus.Error(tr("内核已登记 phone 插件，等待加载或初始化失败"))
        }

        loadKernelExtras()
        refreshConfigSummary()
    }
}

