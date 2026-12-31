package com.hxy.codeforge.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 进程级 [CoreTransport] 与后台运行态持有者（纯 core 层，不依赖 UI / Activity）。
 *
 * 为什么不能由 Activity 级 ViewModel 独占 transport：
 * - 用户划掉最近任务卡片或切去重型应用触发低内存回收 `MainActivity` 时，ViewModel 会走 `onCleared()`；
 * - 若由 ViewModel 断开 WS，即便 `CoreService` 与 `NetCaptureService` 前台服务都活着，
 *   后台审批通知、任务完成通知与持续流量监测也会立刻中断；
 * - 由 `LiveTransport` 持有进程级连接并在 `CoreService` 中保底消费事件，Activity 销毁与重建均可无感复用，
 *   仅在「设置 → 退出 CodeForge」主动自杀时才调用 [shutdownAndClear] 彻底释放。
 */
object LiveTransport {
    private const val FALLBACK_SESSION_KEY = "_active"

    @Volatile
    var current: CoreTransport? = null

    @Volatile
    var boundPort: Int = -1
        private set

    /** 当前是否有存活的 ChatViewModel 正在消费前台界面事件（为 false 时由 CoreService 兜底投递通知）。 */
    @Volatile
    var uiAttached: Boolean = false

    /** 镜像自用户通知开关（由 ui 层在初始化与切换时写入，遵守 core 不依赖 ui 的硬分层边界）。 */
    @Volatile
    var notifyEnabled: Boolean = true

    /** 最近活跃会话 id，供无 UI 后台态回跳通知与自动持续监测定位会话。 */
    @Volatile
    var activeSessionId: String = ""

    /**
     * 进程级默认思考字段（由 ChatViewModel 按当前档位与内核规格解析后写入）。
     * 无 UI 的后台触发（如持续流量监测自动上报）走 sendMessageTo 时沿用同一档位，
     * 否则这些帧不带 thinking 会退回模型默认思考档。
     */
    @Volatile
    var defaultThinking: String = ""

    private val runningLock = Any()
    private val _activeRunningSessions = MutableStateFlow<Set<String>>(emptySet())
    val activeRunningSessions: StateFlow<Set<String>> = _activeRunningSessions.asStateFlow()

    /** 确保进程级连接已绑定到内核 [port] 并启动自愈连接循环；端口未变时直接复用现有长连接。 */
    @Synchronized
    fun ensureConnected(port: Int): CoreTransport {
        val existing = current
        if (existing is HttpCoreTransport && boundPort == port) {
            existing.connect()
            return existing
        }
        runCatching { existing?.shutdown() }
        val fresh = HttpCoreTransport(host = "127.0.0.1", port = port)
        current = fresh
        boundPort = port
        synchronized(runningLock) {
            _activeRunningSessions.value = emptySet()
        }
        fresh.connect()
        return fresh
    }

    /**
     * 折叠内核事件中的活跃运行会话集合，供 [CoreService] 按需持有/释放 `PARTIAL_WAKE_LOCK`
     * 以及判定无 UI 后台态是否刚完成一轮执行。
     *
     * @return 当本事件导致某活跃会话从运行态转为结束态（`Idle`）时返回 `true`。
     */
    fun recordEvent(event: CoreEvent): Boolean = synchronized(runningLock) {
        val cur = _activeRunningSessions.value
        when (event) {
            is CoreEvent.Ready -> {
                _activeRunningSessions.value = event.runningSessions.filter { it.isNotBlank() }.toSet()
                false
            }
            is CoreEvent.Busy -> {
                val sid = event.sessionId.ifBlank { FALLBACK_SESSION_KEY }
                _activeRunningSessions.value = cur + sid
                false
            }
            is CoreEvent.Delta, is CoreEvent.Thinking, is CoreEvent.ToolStart -> {
                val rawSid = when (event) {
                    is CoreEvent.Delta -> event.sessionId
                    is CoreEvent.Thinking -> event.sessionId
                    is CoreEvent.ToolStart -> event.sessionId
                }
                val sid = rawSid.ifBlank { FALLBACK_SESSION_KEY }
                if (sid !in cur) _activeRunningSessions.value = cur + sid
                false
            }
            is CoreEvent.Idle -> {
                val sid = event.sessionId.ifBlank { FALLBACK_SESSION_KEY }
                val wasRunning = sid in cur || (event.sessionId.isNotBlank() && FALLBACK_SESSION_KEY in cur)
                _activeRunningSessions.value = cur - sid - FALLBACK_SESSION_KEY
                wasRunning
            }
            is CoreEvent.Failure -> {
                val sid = event.sessionId.ifBlank { FALLBACK_SESSION_KEY }
                _activeRunningSessions.value = cur - sid - FALLBACK_SESSION_KEY
                false
            }
            is CoreEvent.Link -> {
                if (!event.connected) {
                    _activeRunningSessions.value = emptySet()
                }
                false
            }
            else -> false
        }
    }

    /** 仅在「设置 → 退出 CodeForge」主动自杀时调用，彻底关闭 WS 与 OkHttp 线程池。 */
    @Synchronized
    fun shutdownAndClear() {
        val prev = current
        current = null
        boundPort = -1
        uiAttached = false
        synchronized(runningLock) {
            _activeRunningSessions.value = emptySet()
        }
        runCatching { prev?.shutdown() }
    }

    /** 测试重置辅助。 */
    internal fun resetForTest() {
        synchronized(runningLock) {
            _activeRunningSessions.value = emptySet()
        }
    }
}
