package com.hxy.codeforge.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 基于 HTTP + WebSocket 的本地内核传输实现（连接顺序：`/api/health` → GET `/` 取 Cookie → `/ws`，P-003）。
 */
class HttpCoreTransport(
    private val host: String,
    private val port: Int,
) : CoreTransport {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _events = MutableSharedFlow<CoreEvent>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<CoreEvent> = _events.asSharedFlow()

    private val cookieJar = MemoryCookieJar()

    private val client = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(5, TimeUnit.SECONDS)
        // WebSocket 长连接禁用读超时
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var ws: WebSocket? = null
    @Volatile override var isConnected: Boolean = false
        private set
    @Volatile private var currentSession = ""
    private var msgSeq = 0
    private val lastSeqBySession = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Volatile private var visibilityHidden: Boolean = false

    private val baseUrl: String get() = "http://$host:$port"

    private val running = AtomicBoolean(false)
    private var loopJob: Job? = null

    /** 启动带退避自愈的连接循环，直到 [disconnect] 停止。 */
    override fun connect() {
        if (!running.compareAndSet(false, true)) return
        loopJob = scope.launch {
            var attempt = 0
            while (running.get()) {
                val startedAt = System.currentTimeMillis()
                val everOpen = try {
                    connectOnce()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!running.get()) break

                // 稳定运行超过 30 秒再断开视为正常断开，退避归零
                val stable = everOpen && System.currentTimeMillis() - startedAt > 30_000
                attempt = if (stable) 1 else attempt + 1
                val wait = backoffMs(attempt)
                _events.tryEmit(CoreEvent.Link(connected = false, attempt = attempt, retryInMs = wait))
                delay(wait)
            }
        }
    }

    private suspend fun connectOnce(): Boolean {
        val healthOk = withContext(Dispatchers.IO) {
            runCatching {
                client.newCall(Request.Builder().url("$baseUrl/api/health").build())
                    .execute().use { it.isSuccessful }
            }.getOrDefault(false)
        }
        if (!healthOk) return false

        // 每次重连重新请求根路径获取最新的 codeforge_token Cookie
        val cookieOk = withContext(Dispatchers.IO) {
            runCatching {
                client.newCall(Request.Builder().url("$baseUrl/").build())
                    .execute().use { it.isSuccessful }
            }.getOrDefault(false)
        }
        if (!cookieOk) return false

        val done = CompletableDeferred<Boolean>()
        val everOpen = AtomicBoolean(false)
        val req = Request.Builder().url("ws://$host:$port/ws").build()
        val socket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                everOpen.set(true)
                isConnected = true
                _events.tryEmit(CoreEvent.Link(connected = true))
                send(JSONObject().put("type", "visibility").put("hidden", visibilityHidden))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { handleFrame(text) }
                    .onFailure { _events.tryEmit(CoreEvent.Failure("解析内核帧失败：${it.message}")) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isConnected = false
                if (!done.isCompleted) done.complete(everOpen.get())
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isConnected = false
                if (!done.isCompleted) done.complete(everOpen.get())
            }
        })
        ws = socket
        return done.await()
    }

    private fun backoffMs(attempt: Int): Long =
        (1_000L shl (attempt - 1).coerceIn(0, 3)).coerceAtMost(8_000L)

    override fun disconnect() {
        running.set(false)
        isConnected = false
        loopJob?.cancel()
        loopJob = null
        ws?.close(1000, "client closing")
        ws = null
        // 保留 client 实例以便后续重连复用
    }

    override fun shutdown() {
        disconnect()
        scope.cancel()
        runCatching { client.dispatcher.executorService.shutdownNow() }
        runCatching { client.connectionPool.evictAll() }
    }

    override fun sendMessage(text: String, attachments: List<String>, options: MessageOptions) {
        sendMessageTo(currentSession, text, attachments, options)
    }

    override fun sendMessageTo(
        sessionId: String,
        text: String,
        attachments: List<String>,
        options: MessageOptions,
    ): Boolean = send(buildUserMessage(sessionId, text, attachments, options))

    override fun replay(sessionId: String, lastSeq: Long) {
        if (sessionId.isBlank()) return
        send(
            JSONObject()
                .put("type", "replay")
                .put("session_id", sessionId)
                .put("last_seq", lastSeq.coerceAtLeast(0L)),
        )
    }

    override fun lastSeqFor(sessionId: String): Long = lastSeqBySession[sessionId] ?: 0L

    override fun steer(text: String) {
        send(
            JSONObject()
                .put("type", "steer")
                .put("session_id", currentSession)
                .put("text", text),
        )
    }

    override fun regenerate(thinking: String) {
        send(
            JSONObject()
                .put("type", "regenerate")
                .put("session_id", currentSession)
                .putThinkingIfPresent(thinking),
        )
    }

    override fun pullContext() {
        send(
            JSONObject()
                .put("type", "context")
                .put("session_id", currentSession),
        )
    }

    override fun pullTodos() {
        send(
            JSONObject()
                .put("type", "todos")
                .put("session_id", currentSession),
        )
    }

    override fun sendVisibility(hidden: Boolean) {
        visibilityHidden = hidden
        send(JSONObject().put("type", "visibility").put("hidden", hidden))
    }

    override fun cancel() {
        send(JSONObject().put("type", "cancel").put("session_id", currentSession))
    }

    override fun editUserMessage(text: String, back: Int, rollbackFiles: Boolean, thinking: String) {
        send(
            JSONObject()
                .put("type", "edit_user_message")
                .put("session_id", currentSession)
                .put("text", text)
                .put("back", back)
                .put("rollback_files", rollbackFiles)
                .putThinkingIfPresent(thinking),
        )
    }

    override fun continueTurn(thinking: String) {
        send(
            JSONObject()
                .put("type", "continue_turn")
                .put("session_id", currentSession)
                .putThinkingIfPresent(thinking),
        )
    }

    override fun retry(back: Int, rollbackFiles: Boolean, thinking: String) {
        send(
            JSONObject()
                .put("type", "retry")
                .put("session_id", currentSession)
                .put("back", back.coerceAtLeast(0))
                .put("rollback_files", rollbackFiles)
                .putThinkingIfPresent(thinking),
        )
    }

    override fun rewindFiles(toStep: Int) {
        send(
            JSONObject()
                .put("type", "rewind")
                .put("session_id", currentSession)
                .put("to_step", toStep),
        )
    }

    override fun pullCheckpoints() {
        send(JSONObject().put("type", "checkpoints").put("session_id", currentSession))
    }

    override fun decideApproval(approvalId: String, allow: Boolean) {
        send(
            JSONObject()
                .put("type", "hitl_decision")
                .put("approval_id", approvalId)
                .put("approved", allow),
        )
    }

    override fun listSessions() {
        send(JSONObject().put("type", "list_sessions"))
    }

    override fun loadSession(sessionId: String) {
        currentSession = sessionId
        send(JSONObject().put("type", "load_session").put("session_id", sessionId))
    }

    override fun setCurrentSession(sessionId: String) {
        if (sessionId.isNotBlank()) currentSession = sessionId
    }

    override fun newSession(): Boolean =
        send(JSONObject().put("type", "new_session"))

    private fun recordSessionSeq(sessionId: String, seq: Long) {
        while (true) {
            val prev = lastSeqBySession[sessionId]
            if (prev != null && prev >= seq) return
            if (prev == null) {
                if (lastSeqBySession.putIfAbsent(sessionId, seq) == null) return
            } else if (lastSeqBySession.replace(sessionId, prev, seq)) {
                return
            }
        }
    }

    private fun send(obj: JSONObject): Boolean {
        val socket = ws ?: return false
        return runCatching { socket.send(obj.toString()) }.getOrDefault(false)
    }

    private fun handleFrame(raw: String) {
        val obj = JSONObject(raw)
        val rawSid = obj.optString("session_id")
        val evSeq = obj.optLong("event_seq", 0L)
        if (rawSid.isNotEmpty() && evSeq > 0L) {
            recordSessionSeq(rawSid, evSeq)
        }
        val event = CoreFrames.parse(obj, currentSession) { "h-${msgSeq++}" } ?: return
        when (event) {
            // 仅在传输层尚未锁定会话时才自动采纳 session 帧，避免并发后台会话广播把 currentSession 拽走；
            // 显式切会话与新建认领统一由 ViewModel 调用 setCurrentSession() 控制。
            is CoreEvent.SessionClaimed -> if (currentSession.isEmpty()) currentSession = event.sessionId
            else -> Unit
        }
        _events.tryEmit(event)
    }

    private class MemoryCookieJar : CookieJar {
        private val store = mutableListOf<Cookie>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            synchronized(store) {
                for (c in cookies) {
                    store.removeAll { it.name == c.name }
                    store.add(c)
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> =
            synchronized(store) { store.toList() }
    }
}

/**
 * 组装上行 `user_message` 帧（纯函数，便于 JVM 单测覆盖三个可选字段）。
 *
 * 字段口径以内核 API.md 3.1 为准：
 * - `session_id` 必须显式带上，避免异步上传期间切会话导致串台；
 * - `thinking` / `model_id` **空值一律不下发** —— 发空串会被内核当成「显式指定」，
 *   反而覆盖掉默认档位；
 * - `phone_tools`：null = 不带该字段（内核按需自动给入口），
 *   空数组 = 显式下发空数组（内核语义是「隐藏全部手机工具」）。
 */
/**
 * 给上行帧按需附加 `thinking` 字段（纯函数）：空值一律不下发（语义见 buildUserMessage 的说明）。
 * 内核 `ws_handler.go` 的 regenerate / edit_user_message / continue_turn / retry 与 user_message 共用
 * 同一个 `thinking` 字段；不下发时这些帧会退回模型默认档（DeepSeek V4 默认开启思考），
 * 所以「关闭思考」必须在这四类帧上同样显式携带，不能只在 user_message 上带。
 */
internal fun JSONObject.putThinkingIfPresent(thinking: String): JSONObject {
    thinking.trim().takeIf { it.isNotEmpty() }?.let { put("thinking", it) }
    return this
}

internal fun buildUserMessage(
    sessionId: String,
    text: String,
    attachments: List<String> = emptyList(),
    options: MessageOptions = MessageOptions(),
): JSONObject {
    val o = JSONObject()
        .put("type", "user_message")
        .put("session_id", sessionId)
        .put("text", text)
    if (attachments.isNotEmpty()) {
        o.put("attachments", JSONArray(attachments))
    }
    o.putThinkingIfPresent(options.thinking)
    options.modelId.trim().takeIf { it.isNotEmpty() }?.let { o.put("model_id", it) }
    options.phoneTools?.let { o.put("phone_tools", JSONArray(it)) }
    return o
}

