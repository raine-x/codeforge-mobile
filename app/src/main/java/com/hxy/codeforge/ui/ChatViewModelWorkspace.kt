package com.hxy.codeforge.ui

import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.hxy.codeforge.core.CoreTransport
import com.hxy.codeforge.core.EnvKit
import com.hxy.codeforge.core.KernelApi
import com.hxy.codeforge.core.ModelPresets
import com.hxy.codeforge.core.NOTICE_COMPRESS_DONE
import com.hxy.codeforge.core.NOTICE_COMPRESS_START
import com.hxy.codeforge.core.PluginInstaller
import com.hxy.codeforge.core.PluginSkills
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
import com.hxy.codeforge.ui.chat.toolInputPath
import com.hxy.codeforge.ui.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.common.trf

/**
 * 把一个从网页里挑中的元素加进当前对话。
 *
 * 序号自增；文本插入由 Composer 侧完成（它才持有输入框的真实内容），
 * 这里只负责登记元素并发出一次插入请求。
 */
fun ChatViewModel.addElement(el: PickedElement) {
    val tagged = el.copy(index = (++elementSeq).toInt())
    insertSeq += 1
    _state.update { s ->
        s.copy(
            attachedElements = s.attachedElements + tagged,
            // 备注一起下发：Composer 把它与「元素N」一并插进输入框
            elementInsert = ElementInsert(insertSeq, tagged.ref, tagged.userNote),
        )
    }
}

/** 从待发列表里撤掉一个元素（chip 上的删除）。 */
fun ChatViewModel.removeElement(index: Int) {
    _state.update { s ->
        s.copy(attachedElements = s.attachedElements.filterNot { it.index == index })
    }
}

/** 构造上行文本，附加用户挑选的页面元素布局、客户端能力说明与手机操控门控提示（不影响 UI 显示的用户气泡）。 */
internal fun ChatViewModel.buildWireText(userText: String, elements: List<PickedElement>): String {
    val sb = StringBuilder()
    sb.append(userText)
    if (elements.isNotEmpty()) {
        sb.append('\n').append('\n')
        sb.append(
            elements.joinToString("\n\n") {
                "（下面是从应用内置浏览器里挑出的页面元素，编号即对话中的引用名）\n" + it.toWireBlock()
            }
        )
    }
    sb.append('\n').append('\n').append(CLIENT_CAPABILITY_PROMPT)
    val isTrafficTurn = needsTrafficMcp(userText)
    if (isTrafficTurn) {
        sb.append("\n\n（本轮为内置流量只读分析任务：请直接调用 traffic.net_traffic_inspect 工具自动申请系统 VPN、添加目标应用并实时抓取分析；无需开启 @phone，严禁要求用户去设置页手动打开。）")
    } else if (com.hxy.codeforge.phone.PhoneControlPrefs.config.value.masterEnabled &&
        !com.hxy.codeforge.phone.PhoneTaskController.isExplicitPhoneTurn() &&
        !com.hxy.codeforge.phone.PhoneTaskController.isPhoneControlLikelyNeeded(userText)
    ) {
        sb.append("\n\n（本轮注意：当前问题无需手机操控，请直接回答，不要调用 phone.* 工具或进入手机操控模式。）")
    }
    return sb.toString()
}
/**
 * 懒加载一层目录结构（[path] 为空时读取工作区根目录）。
 */
fun ChatViewModel.loadTree(path: String = "") {
    val a = api ?: run {
        _state.update { it.copy(treeError = tr("内核未连接，无法读取文件树")) }
        return
    }
    viewModelScope.launch {
        when (val r = a.listTree(path, depth = 1)) {
            is KernelApi.ApiResult.Ok -> _state.update {
                it.copy(
                    treeEntries = r.value.items,
                    treePath = r.value.path,
                    treeParent = r.value.parent,
                    treeError = r.value.error,
                )
            }

            is KernelApi.ApiResult.Err -> _state.update {
                it.copy(treeEntries = emptyList(), treeError = r.message)
            }
        }
    }
}

fun ChatViewModel.dismissActionPanel() = _state.update { it.copy(actionPanel = null) }

/** 面板里的「直接发送」：关闭面板并把这句当作普通用户消息发出去。 */
fun ChatViewModel.sendActionPanel(text: String) {
    _state.update { it.copy(actionPanel = null) }
    send(text)
}
/**
 * 按消息位置计算 `edit_user_message` 所需的 `back`（距最后一条用户消息的偏移，0 = 最后一条）。
 *
 * 为什么不能只靠字符串相等查 `checkpoints.editables`：
 * 1. 内核存储的是带 `【CodeForge 客户端渲染能力】` 等注入后缀的原文，而 UI 气泡是 `stripInjectedText`
 *    之后的纯文本，直接比较会 100% 失配；
 * 2. 内核 `editables` 仅下发最近 3 条且只在特定帧推送，而 `RerunFrom` 实际支持任意 `back >= 0`；
 * 3. 同会话若有重复文本，按位置从末尾数才能命中用户点中的那一条。
 */
internal fun resolveEditBack(
    messages: List<ChatMessage>,
    editableAnchors: List<com.hxy.codeforge.model.EditableUserMessage>,
    target: ChatMessage,
): Int? {
    val cleanTarget = stripInjectedText(target.text).trim()
    val byId = messages.indexOfLast { it.id == target.id && it.role == MsgRole.User }
    val idx = if (byId >= 0) {
        byId
    } else {
        messages.indexOfLast {
            it.role == MsgRole.User && stripInjectedText(it.text).trim() == cleanTarget
        }
    }
    if (idx >= 0) {
        val ordinalFromEnd = (idx + 1 until messages.size).count { messages[it].role == MsgRole.User }
        // 若锚点表里有唯一匹配的剥离文本且仍在内核最近窗口内，以服务端 back 校准（可抵消运行中 steer 占位偏移）。
        val anchorMatches = editableAnchors.filter {
            stripInjectedText(it.text).trim() == cleanTarget
        }
        val maxAnchorBack = editableAnchors.maxOfOrNull { it.back } ?: -1
        if (anchorMatches.size == 1 && ordinalFromEnd <= maxAnchorBack) {
            return anchorMatches.single().back
        }
        return ordinalFromEnd
    }
    return editableAnchors.lastOrNull {
        stripInjectedText(it.text).trim() == cleanTarget
    }?.back
}

/**
 * 本地立即截断被编辑消息之后的所有消息（回复、工具、后续轮次），
 * 防止等待内核 `edit` + `history` 快照期间旧回复仍挂在界面上。
 */
internal fun truncateMessagesForEdit(
    messages: List<ChatMessage>,
    targetMessageId: String?,
    back: Int,
    newText: String,
): List<ChatMessage> {
    val idxById = if (!targetMessageId.isNullOrBlank()) {
        messages.indexOfLast { it.id == targetMessageId && it.role == MsgRole.User }
    } else {
        -1
    }
    val idx = if (idxById >= 0) {
        idxById
    } else {
        var remaining = back.coerceAtLeast(0)
        var found = -1
        for (i in messages.indices.reversed()) {
            if (messages[i].role == MsgRole.User) {
                if (remaining == 0) {
                    found = i
                    break
                }
                remaining--
            }
        }
        found
    }
    if (idx < 0) return messages
    val updated = messages[idx].copy(text = newText, streaming = false)
    return messages.take(idx) + updated
}

/**
 * 编辑重发：回填输入卡，并按位置/剥离后锚点计算 `back` 走内核 `edit_user_message`
 * （从被编辑消息截断后续对话 + 回退文件改动 + 重跑）。
 */
fun ChatViewModel.requestEdit(message: ChatMessage) {
    val state = _state.value
    val anchor = resolveEditBack(state.messages, state.editableAnchors, message)
    if (anchor == null) {
        toast(tr("未定位到可回溯的用户消息"), isError = true)
        return
    }
    _state.update {
        it.copy(
            editText = message.text,
            editAttachments = message.attachments,
            editBack = anchor,
            editMessageId = message.id,
            editSeq = ++editSeqCounter,
        )
    }
}

fun ChatViewModel.clearEdit() {
    _state.update {
        it.copy(
            editText = null,
            editAttachments = emptyList(),
            editBack = null,
            editMessageId = null,
        )
    }
}

/** 入站批量分享的单个暂存文件条目。 */
data class IncomingShareFile(
    val stagedPath: String,
    val displayName: String,
    val sizeBytes: Long,
)

/** 入站分享待处理状态：支持一键批量透传至当前工作区 `imports/`、引用路径或装入输入卡附件。 */
data class IncomingShareState(
    val files: List<IncomingShareFile>,
    val text: String? = null,
    val skippedCount: Int = 0,
    val busy: Boolean = false,
) {
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }
}

/** 剥离暂存文件名前置时间戳（`1797..._foo.pdf` -> `foo.pdf`）用于清晰展示。 */
internal fun cleanStagedDisplayName(stagedPath: String): String {
    val base = java.io.File(stagedPath).name
    val idx = base.indexOf('_')
    return if (idx in 10..15 && base.substring(0, idx).all(Char::isDigit) && idx + 1 < base.length) {
        base.substring(idx + 1)
    } else {
        base
    }
}

/**
 * 接收系统分享或文本选中动作：
 * - 纯文本（如划词 `PROCESS_TEXT`）直接静默回填输入卡；
 * - 单文件或批量多文件分享则暂存并弹出「一键透传至工作区 / 装入对话附件」面板，支持任意类型与大文件无损透传。
 */
fun ChatViewModel.onExternalContent(text: CharSequence?, uris: List<Uri>) {
    val body = text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    if (body == null && uris.isEmpty()) return
    viewModelScope.launch {
        if (uris.isEmpty()) {
            _state.update {
                it.copy(
                    editText = body,
                    editAttachments = emptyList(),
                    editBack = null,
                    editMessageId = null,
                    editSeq = ++editSeqCounter,
                )
            }
            return@launch
        }
        val stagedFiles = uris.mapNotNull { uri ->
            val path = EnvKit.stageUriToOutbox(getApplication(), uri) ?: return@mapNotNull null
            val f = java.io.File(path)
            IncomingShareFile(
                stagedPath = path,
                displayName = cleanStagedDisplayName(path),
                sizeBytes = f.length().coerceAtLeast(0L),
            )
        }
        val skipped = uris.size - stagedFiles.size
        if (stagedFiles.isEmpty()) {
            _state.update { s ->
                s.copy(banner = Banner(trf("已跳过 {0} 个无法读取的附件", skipped.coerceAtLeast(1)), isError = true))
            }
            if (body != null) {
                _state.update {
                    it.copy(editText = body, editAttachments = emptyList(), editBack = null, editMessageId = null, editSeq = ++editSeqCounter)
                }
            }
            return@launch
        }
        _state.update {
            it.copy(
                incomingShare = IncomingShareState(
                    files = stagedFiles,
                    text = body,
                    skippedCount = skipped,
                ),
            )
        }
    }
}

/** 将入站分享文件一键批量透传到当前工作区 `imports/`（不经过大模型、不设客户端体积上限、运行中随时可用）。 */
fun ChatViewModel.importIncomingShareToWorkspace(quoteToInput: Boolean) {
    val pending = _state.value.incomingShare ?: return
    if (pending.busy) return
    _state.update { it.copy(incomingShare = pending.copy(busy = true)) }
    viewModelScope.launch {
        val wsPath = resolveActiveWorkspace().ifBlank { EnvKit.inboxSpace(getApplication()).absolutePath }
        val wsDir = java.io.File(wsPath)
        val importedRels = mutableListOf<String>()
        withContext(Dispatchers.IO) {
            pending.files.forEach { item ->
                val src = java.io.File(item.stagedPath)
                if (src.isFile) {
                    val dest = EnvKit.stageOutboxFileToWorkspaceImports(wsDir, src)
                    if (dest != null) {
                        importedRels += "imports/${dest.name}"
                        runCatching { src.delete() }
                    }
                }
            }
        }
        _state.update { it.copy(incomingShare = null) }
        if (importedRels.isEmpty()) {
            toast(tr("透传到工作区失败，请检查存储空间"), isError = true)
            return@launch
        }
        val wsLabel = _state.value.currentWorkspaceName.ifBlank { tr("当前工作区") }
        toast(trf("已一键透传 {0} 个文件到「{1}」imports/", importedRels.size, wsLabel))
        if (quoteToInput) {
            val refs = importedRels.joinToString(" ") { "@$it" }
            val combined = listOfNotNull(pending.text?.takeIf { it.isNotBlank() }, refs).joinToString("\n")
            _state.update {
                it.copy(
                    elementInsert = ElementInsert(seq = ++insertSeq, ref = combined),
                )
            }
        }
    }
}

/** 将入站分享文件直接装入输入卡待发附件槽。 */
fun ChatViewModel.attachIncomingShareToComposer() {
    val pending = _state.value.incomingShare ?: return
    _state.update {
        it.copy(
            incomingShare = null,
            editText = pending.text,
            editAttachments = pending.files.map { f -> f.stagedPath },
            editBack = null,
            editMessageId = null,
            editSeq = ++editSeqCounter,
        )
    }
}

/** 取消入站分享并清理临时暂存文件。 */
fun ChatViewModel.dismissIncomingShare() {
    val pending = _state.value.incomingShare ?: return
    _state.update { it.copy(incomingShare = null) }
    viewModelScope.launch(Dispatchers.IO) {
        pending.files.forEach { runCatching { java.io.File(it.stagedPath).delete() } }
    }
}

/** 从文件管理器引用路径到输入框，不覆盖用户已写文本或已有附件。 */
fun ChatViewModel.quoteFileToInput(displayPath: String) {
    val clean = displayPath.trim()
    if (clean.isEmpty()) return
    _state.update { it.copy(elementInsert = ElementInsert(seq = ++insertSeq, ref = clean)) }
}

/** 从文件管理器把文件装入输入卡附件槽；已在当前工作区内则直接带相对路径，避免大图/大视频二次复制。 */
fun ChatViewModel.attachFileToInput(file: java.io.File, activeWorkspaceRoot: String) {
    if (!file.isFile) {
        toast(trf("文件不存在：{0}", file.name), isError = true)
        return
    }
    viewModelScope.launch {
        val target = withContext(Dispatchers.IO) {
            val rootDir = activeWorkspaceRoot.takeIf { it.isNotBlank() }?.let { java.io.File(it) }
            val fileCanon = runCatching { file.canonicalFile }.getOrNull()
            val rootCanon = rootDir?.let { runCatching { it.canonicalFile }.getOrNull() }
            val prefix = rootCanon?.path?.trimEnd(java.io.File.separatorChar)?.plus(java.io.File.separator)
            if (fileCanon != null && prefix != null && fileCanon.path.startsWith(prefix)) {
                rootCanon.toPath().relativize(fileCanon.toPath()).toString().replace('\\', '/')
            } else {
                EnvKit.stageFileToOutbox(getApplication(), file)
            }
        }
        if (target == null) {
            toast(trf("读取文件失败：{0}", file.name), isError = true)
            return@launch
        }
        _state.update {
            it.copy(
                editText = null,
                editAttachments = listOf(target),
                editBack = null,
                editMessageId = null,
                editSeq = ++editSeqCounter,
            )
        }
    }
}

/**
 * 批量装入附件槽：文件管理器多选后一次附加。
 *
 * 不能循环调 [attachFileToInput] —— 后者每次都把 editAttachments 覆盖成 listOf(target)，
 * 循环只会留下最后一个文件；这里统一解析工作区相对路径或暂存副本后追加到现有附件。
 */
fun ChatViewModel.attachFilesToInput(files: List<java.io.File>, activeWorkspaceRoot: String) {
    val valid = files.filter { it.isFile }
    if (valid.isEmpty()) {
        toast(tr("没有可附加的文件"), isError = true)
        return
    }
    viewModelScope.launch {
        val targets = withContext(Dispatchers.IO) {
            val rootDir = activeWorkspaceRoot.takeIf { it.isNotBlank() }?.let { java.io.File(it) }
            val rootCanon = rootDir?.let { runCatching { it.canonicalFile }.getOrNull() }
            val prefix = rootCanon?.path?.trimEnd(java.io.File.separatorChar)?.plus(java.io.File.separator)
            valid.mapNotNull { file ->
                val fileCanon = runCatching { file.canonicalFile }.getOrNull()
                if (fileCanon != null && prefix != null && fileCanon.path.startsWith(prefix)) {
                    rootCanon.toPath().relativize(fileCanon.toPath()).toString().replace('\\', '/')
                } else {
                    EnvKit.stageFileToOutbox(getApplication(), file)
                }
            }
        }
        if (targets.isEmpty()) {
            toast(tr("没有可附加的文件"), isError = true)
            return@launch
        }
        val skipped = valid.size - targets.size
        _state.update {
            it.copy(
                editText = null,
                editAttachments = (it.editAttachments + targets).distinct(),
                editBack = null,
                editMessageId = null,
                editSeq = ++editSeqCounter,
            )
        }
        if (skipped > 0) {
            toast(trf("已附加 {0} 个文件，{1} 个跳过", targets.size, skipped), isError = false)
        } else {
            toast(trf("已附加 {0} 个文件", targets.size), isError = false)
        }
    }
}

/** 原样重发：原文+附件按一条新用户消息再走一遍（运行中自动并入 steer），先退出未发出的编辑态。 */
fun ChatViewModel.resendUser(message: ChatMessage) {
    clearEdit()
    send(message.text, message.attachments)
}

/**
 * 历史工具卡 diff 回放：内核 `/api/diff` 按「会话 + 路径」给 diff。
 *
 * 内核没有 call_id 维度（API.md 2.5）—— 壳侧此前按 `call_id` 请求必然 400，
 * 路径只能从工具入参里取；diff 文本不随历史持久化，所以是**先取 diff 再填卡片**。
 */
fun ChatViewModel.fetchToolReplay(callId: String) {
    val a = api ?: run { bannerNoKernel(); return }
    val sid = _state.value.currentSessionId
    val path = _state.value.messages.asSequence()
        .flatMap { it.tools.asSequence() }
        .firstOrNull { it.id == callId }
        ?.let { toolInputPath(it.input) }
        .orEmpty()
    if (path.isBlank()) {
        _state.update { it.copy(banner = Banner(tr("该工具没有文件改动，无法回放 diff"), true)) }
        return
    }
    viewModelScope.launch {
        when (val r = a.fetchToolReplay(sid, path)) {
            is KernelApi.ApiResult.Ok -> {
                val diff = r.value.diff
                if (diff.isNullOrEmpty()) {
                    // 内核没匹配到这条路径的改动记录：把它的说明原样透出（路径写法不一致 / 文件已被回退）
                    val note = r.value.note.ifBlank { tr("内核没有该路径的改动记录") }
                    _state.update { it.copy(banner = Banner(note, true)) }
                    return@launch
                }
                _state.update { s ->
                    val msgs = s.messages.toMutableList()
                    for (i in msgs.indices.reversed()) {
                        val at = msgs[i].tools.indexOfFirst { it.id == callId }
                        if (at >= 0) {
                            // List 没有按位赋值：copy 整条消息，工具数组按位替换
                            val m = msgs[i]
                            val t = m.tools[at]
                            msgs[i] = m.copy(
                                tools = m.tools.mapIndexed { j, tc ->
                                    if (j == at) {
                                        tc.copy(
                                            diff = t.diff ?: diff,
                                            diffAdded = if (tc.diffAdded > 0) tc.diffAdded else r.value.added,
                                            diffRemoved = if (tc.diffRemoved > 0) tc.diffRemoved else r.value.removed,
                                        )
                                    } else {
                                        tc
                                    }
                                },
                            )
                            break
                        }
                    }
                    s.copy(messages = msgs)
                }
            }
            is KernelApi.ApiResult.Err ->
                _state.update { it.copy(banner = Banner(r.message, true)) }
        }
    }
}
fun ChatViewModel.draftOf(sessionId: String): String = drafts[sessionId] ?: ""

fun ChatViewModel.saveDraft(sessionId: String, text: String) {
    if (sessionId.isEmpty()) return
    if (text.isEmpty()) drafts.remove(sessionId) else drafts[sessionId] = text
}
/** 新增一条用户记忆，成功后重拉列表（内核按工作区隔离）。 */
fun ChatViewModel.addMemory(content: String) {
    val text = content.trim()
    if (text.isEmpty()) return
    val a = api ?: run { bannerNoKernel(); return }
    viewModelScope.launch {
        when (val r = a.addMemory(text)) {
            is KernelApi.ApiResult.Ok -> loadKernelExtras()
            is KernelApi.ApiResult.Err ->
                _state.update { it.copy(banner = Banner(r.message, true)) }
        }
    }
}

fun ChatViewModel.deleteMemory(id: String) {
    val a = api ?: run { bannerNoKernel(); return }
    viewModelScope.launch {
        when (val r = a.deleteMemory(id)) {
            is KernelApi.ApiResult.Ok -> loadKernelExtras()
            is KernelApi.ApiResult.Err ->
                _state.update { it.copy(banner = Banner(r.message, true)) }
        }
    }
}

/** 就地编辑一条记忆（PATCH /api/memory）：成功后重拉列表把真值带回来。 */
fun ChatViewModel.updateMemory(id: String, content: String) {
    val text = content.trim()
    if (text.isEmpty()) return
    val a = api ?: run { bannerNoKernel(); return }
    viewModelScope.launch {
        when (val r = a.updateMemory(id, text)) {
            is KernelApi.ApiResult.Ok -> {
                loadKernelExtras()
                toast(tr("记忆已保存"))
            }

            is KernelApi.ApiResult.Err ->
                _state.update { it.copy(banner = Banner(r.message, true)) }
        }
    }
}
/**
 * 手动压缩当前会话上下文。
 *
 * 内核压缩要调用一次模型生成摘要，几秒到几十秒不等 —— 期间必须给反馈，
 * 否则用户以为点了没反应。若用户刚无工作区新建对话、`session` 帧尚在路上，
 * 先等 [newSessionGate] 落定，避免把空 id 发给内核落空。
 */
fun ChatViewModel.compressContext(onResult: ((ok: Boolean, message: String) -> Unit)? = null) {
    val a = api ?: run {
        bannerNoKernel()
        onResult?.invoke(false, tr("内核未连接"))
        return
    }
    viewModelScope.launch {
        if (_state.value.currentSessionId.isBlank()) {
            val gate = newSessionGate
            if (gate != null) {
                withTimeoutOrNull(8_000) { gate.await() }
            }
        }
        val sid = _state.value.currentSessionId
        if (sid.isBlank() && _state.value.messages.isEmpty()) {
            val msg = tr("当前没有活动会话可压缩")
            toast(msg, isError = true)
            onResult?.invoke(false, msg)
            return@launch
        }
        compressStartShown = true
        lastCompressFrameAt = 0L
        appendNotice(NOTICE_COMPRESS_START, NoticeKind.Compress)
        val requestAt = System.currentTimeMillis()
        when (val r = a.compressContext(sid.ifBlank { null })) {
            is KernelApi.ApiResult.Ok -> {
                // 压缩后主动拉一次占用（内核压缩路径不总是回推 context 帧）
                transport?.pullContext()
                onResult?.invoke(true, r.value.ifBlank { NOTICE_COMPRESS_DONE })
                // 完成提示优先用内核 compress 帧；3 秒内没等到才本地补，
                // 避免与帧重复（帧先到还是响应先到，两种顺序都会出现）
                launch {
                    delay(3_000)
                    if (lastCompressFrameAt < requestAt) {
                        // API 的文案是「已压缩：before → after tokens（摘要 +n）」
                        val detail = r.value.removePrefix("已压缩：").trim()
                        val msg = if (detail.isNotBlank()) "$NOTICE_COMPRESS_DONE · $detail" else NOTICE_COMPRESS_DONE
                        appendNotice(msg, NoticeKind.Compress)
                        compressStartShown = false
                    }
                }
            }
            is KernelApi.ApiResult.Err -> {
                compressStartShown = false
                appendNotice(trf("压缩失败：{0}", r.message), NoticeKind.Warn)
                onResult?.invoke(false, r.message)
            }
        }
    }
}
