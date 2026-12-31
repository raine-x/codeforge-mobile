package com.hxy.codeforge.core

import com.hxy.codeforge.model.BackgroundTask
import com.hxy.codeforge.model.BuiltinPluginInfo
import com.hxy.codeforge.model.KernelConfigSummary
import com.hxy.codeforge.model.SkillInfo
import com.hxy.codeforge.model.SubagentPolicy
import com.hxy.codeforge.model.TreeEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 内核 REST API 客户端（/api 系列端点，Cookie 鉴权与 WS 同一套，见 P-003）。
 *
 * 覆盖设置页需要的端点：config（读/写生成与重试参数）、perm（权限模式）、
 * context/compress（手动压缩）、sessions（重命名/归档/删除）、subagents（子智能体
 * 策略）、notify（通知偏好）、workspace（工作区）。
 *
 * 生命周期由 ChatViewModel 管理：内核 Ready(port) 时创建，重启换端口时重建。
 * 所有方法挂起且切 IO；错误不抛异常，返回 [ApiResult]——设置页要能显示
 * 「内核未就绪」而不是白屏。
 */
class KernelApi(private val host: String, private val port: Int) {

    sealed class ApiResult<out T> {
        data class Ok<T>(val value: T) : ApiResult<T>()
        data class Err(val message: String) : ApiResult<Nothing>()
    }

    private val cookieJar = MemoryCookieJar()
    private val client = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val base: String get() = "http://$host:$port"

    private var handshaked = false

    /** GET / 获取鉴权 Cookie（见 P-003），幂等。 */
    suspend fun init(): ApiResult<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            client.newCall(Request.Builder().url("$base/").build()).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
            }
        }.fold(
            onSuccess = { handshaked = true; ApiResult.Ok(Unit) },
            onFailure = { ApiResult.Err("连接内核失败：${it.message}") },
        )
    }

    /** GET /api/config → 设置页配置摘要。 */
    suspend fun getConfig(): ApiResult<KernelConfigSummary> =
        get("/api/config") { body ->
            val o = JSONObject(body)
            // permission 段历史上有两种形态：对象 {mode} 或裸字符串，都认；缺省 ask
            val perm = o.optJSONObject("permission")?.optString("mode")
                ?: o.optString("permission").ifEmpty { "ask" }
            // tools 数组：防御解析字符串数组或 {name/id} 对象数组（P-008）
            val toolsArr = o.optJSONArray("tools")
            val tools = if (toolsArr == null) {
                emptyList()
            } else {
                (0 until toolsArr.length()).mapNotNull { i ->
                    val item = toolsArr.optJSONObject(i)
                    (item?.optString("name")?.ifEmpty { item.optString("id") } ?: toolsArr.optString(i))
                        .takeIf { it.isNotBlank() }
                }
            }
            KernelConfigSummary(
                model = o.optString("model"),
                displayName = o.optString("display_name").ifEmpty { o.optString("model") },
                provider = o.optString("provider"),
                maxTokens = o.optInt("max_tokens", 0),
                temperature = o.optDouble("temperature", 0.0),
                retryMaxAttempts = o.optInt("retry_max_attempts", 0),
                retryMode = o.optString("retry_mode").ifEmpty { "backoff" },
                retryIntervalSec = o.optInt("retry_interval_sec", 0),
                maxSteps = o.optInt("max_steps", 0),
                permMode = perm,
                workDir = o.optString("work_dir"),
                apiKeySet = o.optBoolean("api_key_set", false),
                // 内核专门给「模型库被清空、生效配置还在」这一种情况准备的信号
                modelInLibrary = o.optBoolean("model_in_library", true),
                tools = tools,
            )
        }

    /** POST /api/config：部分更新（null 字段不下发）。 */
    suspend fun updateConfig(
        retryMaxAttempts: Int? = null,
        retryMode: String? = null,
        retryIntervalSec: Int? = null,
        model: String? = null,
        provider: String? = null,
        maxSteps: Int? = null,
    ): ApiResult<Unit> = post("/api/config", JSONObject().apply {
        retryMaxAttempts?.let { put("retry_max_attempts", it) }
        retryMode?.let { put("retry_mode", it) }
        retryIntervalSec?.let { put("retry_interval_sec", it) }
        model?.let { put("model", it) }
        provider?.let { put("provider", it) }
        maxSteps?.let { put("max_steps", it) }
    }) { body ->
        // 与 saveModelFull 同理：HTTP 200 且 ok:false 仍视为失败
        val o = runCatching { JSONObject(body) }.getOrNull()
        if (o != null && !o.optBoolean("ok", true)) {
            throw IllegalStateException(o.optString("error").ifEmpty { "配置保存失败" })
        }
    }

    // 后台任务

    /**
     * GET /api/tasks：全部后台脚本任务（含最近输出尾部）。
     *
     * 任务归内核进程，不归会话 —— 页面关掉脚本照跑，重开 App 也能拉回列表。
     */
    suspend fun listTasks(): ApiResult<List<BackgroundTask>> =
        get("/api/tasks") { body ->
            val arr = JSONObject(body).optJSONArray("items") ?: org.json.JSONArray()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id")
                if (id.isBlank()) {
                    null
                } else {
                    BackgroundTask(
                        id = id,
                        label = o.optString("label"),
                        command = o.optString("command"),
                        cwd = o.optString("cwd"),
                        status = o.optString("status", "running"),
                        exitCode = o.optInt("exit_code", 0),
                        startedAt = o.optLong("started_at", 0),
                        endedAt = o.optLong("ended_at", 0),
                        output = o.optString("output"),
                    )
                }
            }
        }

    /**
     * POST /api/tasks/start：手动启动后台脚本。返回任务 id。
     *
     * [cwd] 留空 = 内核当前工作区根；内核会做工作区围栏校验。
     */
    suspend fun startTask(command: String, label: String = "", cwd: String = ""): ApiResult<String> =
        post("/api/tasks/start", JSONObject().apply {
            put("command", command)
            if (label.isNotBlank()) put("label", label)
            if (cwd.isNotBlank()) put("cwd", cwd)
        }) { body ->
            JSONObject(body).optJSONObject("task")?.optString("id").orEmpty()
                .ifEmpty { error("内核未返回任务 id") }
        }

    /** POST /api/tasks/kill：取消运行中的任务（连同子进程整组杀掉）。 */
    suspend fun killTask(id: String): ApiResult<Unit> =
        post("/api/tasks/kill", JSONObject().put("id", id)) { }

    // 权限

    /** POST /api/perm：readonly / ask / auto 三档，热生效。 */
    suspend fun setPerm(mode: String): ApiResult<Unit> =
        post("/api/perm", JSONObject().put("mode", mode)) { }

    // 附件

    /**
     * POST /api/upload_file：将本地文件原子写入目标工作区的 attachments/ 并返回相对路径（staged_path）。
     * [sessionId] 非空时通过 `?session_id=` 显式归属到该会话绑定的工作区，支持跨项目多会话并发上传。
     */
    suspend fun uploadFile(file: java.io.File, sessionId: String = ""): ApiResult<String> = withContext(Dispatchers.IO) {
        if (!handshaked) {
            (init() as? ApiResult.Err)?.let { return@withContext it as ApiResult<String> }
        }
        runCatching {
            val body = okhttp3.MultipartBody.Builder()
                .setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    file.name,
                    file.asRequestBody(
                        okhttp3.MediaType.Companion.run { "application/octet-stream".toMediaType() },
                    ),
                )
                .build()
            val url = if (sessionId.isNotBlank()) {
                "$base/api/upload_file?session_id=${encode(sessionId)}"
            } else {
                "$base/api/upload_file"
            }
            // 大视频/大文件上传不吃默认 10s 写超时；newBuilder 共享连接池与 cookieJar，零额外线程开销
            client.newBuilder()
                .writeTimeout(120, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .build()
                .newCall(Request.Builder().url(url).post(body).build())
                .execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext ApiResult.Err("HTTP ${resp.code}：${text.take(120)}")
                    }
                    val staged = JSONObject(text).optString("staged_path")
                    if (staged.isBlank()) {
                        return@withContext ApiResult.Err("内核未返回附件路径")
                    }
                    ApiResult.Ok(staged)
                }
        }.getOrElse { ApiResult.Err(it.message ?: it.javaClass.simpleName) }
    }

    /** GET /api/perm：读内核当前权限档（Ready 后回填 UI，防两端不一致）。 */
    suspend fun getPerm(): ApiResult<String> =
        get("/api/perm") { body ->
            val raw = JSONObject(body).optString("mode").ifEmpty { "ask" }
            when (raw) {
                "readonly", "ask", "auto" -> raw
                // CodeForge-GO v2.1.0 新增 accept_edits 档位，当前移动端三档 UI 向下映射为 ask 避免报错
                "accept_edits" -> "ask"
                else -> error("未知档位：$raw")
            }
        }

    /**
     * POST /api/shutdown：请求内核优雅退出（需带与 Cookie 同源的 X-CodeForge-Token 请求头）。
     */
    suspend fun shutdown(): ApiResult<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val token = cookieJar.loadForRequest(
                okhttp3.HttpUrl.Companion.run {
                    "http://$host:$port/".toHttpUrl()
                },
            ).firstOrNull { it.name == "codeforge_token" }?.value
                ?: return@withContext ApiResult.Err("缺少内核令牌")
            client.newCall(
                Request.Builder()
                    .url("$base/api/shutdown")
                    .header("X-CodeForge-Token", token)
                    .post("{}".toRequestBody(null as okhttp3.MediaType?))
                    .build(),
            ).execute().use { resp ->
                if (!resp.isSuccessful) ApiResult.Err("HTTP ${resp.code}")
                else ApiResult.Ok(Unit)
            }
        }.getOrElse { ApiResult.Err(it.message ?: it.javaClass.simpleName) }
    }

    // 上下文

    /** POST /api/context/compress：手动压缩当前会话。结果同时会经 WS compress 帧进消息流。 */
    suspend fun compressContext(sessionId: String?): ApiResult<String> =
        post(
            "/api/context/compress",
            JSONObject().apply { sessionId?.let { put("session_id", it) } },
        ) { body ->
            val o = JSONObject(body)
            if (!o.optBoolean("ok", false)) error(o.optString("error", "压缩失败"))
            "已压缩：${o.optLong("before")} → ${o.optLong("after")} tokens（摘要 +${o.optLong("added")}）"
        }

    // 会话

    /** 会话/项目置顶操作结果。 */
    data class PinResult(
        val pinned: Boolean,
        val pinnedAt: Long = 0L,
    )

    /** PATCH /api/sessions：重命名 / 归档（archived=true）或取消归档 / 置顶（pinned）。 */
    suspend fun patchSession(
        id: String,
        title: String? = null,
        archived: Boolean? = null,
        pinned: Boolean? = null,
    ): ApiResult<Unit> =
        request("PATCH", "/api/sessions", JSONObject().apply {
            put("id", id)
            title?.let { put("title", it) }
            archived?.let { put("archived", it) }
            pinned?.let { put("pinned", it) }
        }) { }

    /** POST /api/sessions/pinned：置顶或取消置顶指定会话并触发内核 sessions 广播。 */
    suspend fun pinSession(id: String, pinned: Boolean): ApiResult<PinResult> =
        post(
            "/api/sessions/pinned",
            JSONObject().put("id", id).put("pinned", pinned),
        ) { body ->
            val o = JSONObject(body)
            PinResult(
                pinned = o.optBoolean("pinned", pinned),
                pinnedAt = o.optLong("pinned_at", if (pinned) System.currentTimeMillis() else 0L),
            )
        }

    /** POST /api/workspaces/pinned：置顶或取消置顶指定项目分组（空串代表未选工作区组）。 */
    suspend fun pinWorkspace(workspace: String, pinned: Boolean): ApiResult<PinResult> =
        post(
            "/api/workspaces/pinned",
            JSONObject().put("workspace", workspace).put("pinned", pinned),
        ) { body ->
            val o = JSONObject(body)
            PinResult(
                pinned = o.optBoolean("pinned", pinned),
                pinnedAt = o.optLong("pinned_at", if (pinned) System.currentTimeMillis() else 0L),
            )
        }

    /** DELETE /api/sessions?id= */
    suspend fun deleteSession(id: String): ApiResult<Unit> =
        request("DELETE", "/api/sessions?id=$id", null) { }

    // 子智能体

    suspend fun getSubagentPolicy(): ApiResult<SubagentPolicy> =
        get("/api/subagents") { body ->
            val o = JSONObject(body)
            SubagentPolicy(
                enabled = o.optBoolean("enabled", false),
                maxConcurrent = o.optInt("max_concurrent", 0),
                maxSteps = o.optInt("max_steps", 0),
                allowWrite = o.optBoolean("allow_write", false),
                allowDelete = o.optBoolean("allow_delete", false),
                allowMemory = o.optBoolean("allow_memory", false),
            )
        }

    suspend fun updateSubagentPolicy(p: SubagentPolicy): ApiResult<Unit> =
        post("/api/subagents", JSONObject().apply {
            put("enabled", p.enabled)
            put("max_concurrent", p.maxConcurrent)
            put("max_steps", p.maxSteps)
            put("allow_write", p.allowWrite)
            put("allow_delete", p.allowDelete)
            put("allow_memory", p.allowMemory)
        }) { }

    // 通知 / 工作区

    suspend fun setNotifyEnabled(enabled: Boolean): ApiResult<Unit> =
        post("/api/notify", JSONObject().put("enabled", enabled)) { ApiResult.Ok(Unit) }

    suspend fun setWorkspace(path: String): ApiResult<Unit> =
        post("/api/workspace", JSONObject().put("path", path)) { ApiResult.Ok(Unit) }

    /**
     * GET /api/workspace —— 内核**当前**的工作区根（`{root}`）。
     *
     * 这是内核扫技能的目录（`<root>/.codeforge/skills/`）。壳侧不能自己猜：
     * 内核启动时从 state.yaml 恢复上次的工作区，壳侧此刻可能还没发过
     * `setWorkspace`，两者会对不上。铺内置技能必须以这里的 root 为准。
     */
    suspend fun currentWorkspace(): ApiResult<String> =
        get("/api/workspace") { body ->
            JSONObject(body).optString("root")
        }

    // 以下端点兼容 {items:[…]} 与裸数组两种响应形态

    data class ModelEntry(
        val id: String,
        val name: String,
        /** 归属供应商 id（内核下发的键是 `provider_id`；空 = 未归属/旧格式自带连接）。 */
        val provider: String,
        val badge: String = "",
        /** 供应商显示名（`provider_name`，内核已拼好，界面不必再拉供应商表）。 */
        val providerName: String = "",
        val ctxIn: Int = 0,
        val ctxOut: Int = 0,
        /** 三态：null = 未声明（≠ 不支持，见 [saveModelFull] 注释）。 */
        val vision: Boolean? = null,
        val video: Boolean? = null,
        val rpm: Int = 0,
        val keySource: String = "",
        val keyName: String = "",
        val keySet: Boolean = false,
        val baseUrl: String = "",
        val protocol: String = "",
    )

    /** GET /api/models/list：可用模型库。 */
    suspend fun listModels(): ApiResult<List<ModelEntry>> =
        get("/api/models/list") { body ->
            // P-008 同款陷阱：这个端点的载荷是 {models, providers, active}，
            // 模型数组键就叫 models（items 键不存在，旧解析永远空）
            val arr = JSONObject(body).optJSONArray("models")
                ?: JSONObject(body).optJSONArray("items")
                ?: org.json.JSONArray(body)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").ifEmpty { o.optString("model") }
                if (id.isEmpty()) {
                    null
                } else {
                    ModelEntry(
                        id = id,
                        name = o.optString("display_name").ifEmpty { o.optString("name").ifEmpty { id } },
                        // 内核 models[] 的归属键是 provider_id（provider_name 只是显示名）。
                        // 旧解析读的 `provider` 键内核从不下发 → 分组与回填永远是空。
                        provider = o.optString("provider_id").ifEmpty { o.optString("provider") },
                        badge = o.optString("badge"),
                        providerName = o.optString("provider_name"),
                        ctxIn = o.optInt("ctx_in", 0),
                        ctxOut = o.optInt("ctx_out", 0),
                        vision = triState(o, "vision"),
                        video = triState(o, "video"),
                        rpm = o.optInt("rpm", 0),
                        keySource = o.optString("key_source"),
                        keyName = o.optString("key_name"),
                        keySet = o.optBoolean("key_set", false),
                        baseUrl = o.optString("base_url"),
                        protocol = o.optString("protocol"),
                    )
                }
            }
        }

    /** GET /api/providers/list：供应商名单。 */
    suspend fun listProviders(): ApiResult<List<String>> =
        get("/api/providers/list") { body ->
            // 与 /api/models/list 共用同一份载荷（见内核 modelLibraryPayload）
            val arr = JSONObject(body).optJSONArray("providers")
                ?: JSONObject(body).optJSONArray("items")
                ?: org.json.JSONArray(body)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i)
                o?.optString("name")?.ifEmpty { o.optString("id") }?.ifEmpty { null } ?: arr.optString(i).ifEmpty { null }
            }
        }

    /**
     * 当前生效模型的思考规格（/api/config 的 thinking）。
     *
     * - `mode`：`steps`（枚举档）/ `range`（token 预算数值域）/ `none`（不支持思考）；
     * - `steps`：枚举档原值列表（内核 steps 元素是 `{value,label}` 对象，也兼容纯字符串）；
     * - `default`：规格默认档原值（可能为空）。
     */
    data class ThinkingSpec(
        val mode: String = "",
        val steps: List<String> = emptyList(),
        val default: String = "",
        val min: Int = 0,
        val max: Int = 0,
        val step: Int = 1,
    )

    /** 供应商完整信息（管理页要编辑，光有名字不够）。 */
    data class ProviderInfo(
        val id: String,
        val name: String,
        val baseUrl: String,
        val protocol: String,
        val keySource: String,
        val keyName: String,
        val disabled: Boolean,
        /** 供应商明文密钥（探测时须携带，避免内核 `handleModelDiscover` 回退到当前生效模型的密钥）。 */
        val keyPlain: String = "",
    )

    /**
     * GET /api/providers/list 的完整字段版。 */
    suspend fun listProviderDetails(): ApiResult<List<ProviderInfo>> =
        get("/api/providers/list") { body ->
            val arr = JSONObject(body).optJSONArray("providers") ?: org.json.JSONArray()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id")
                if (id.isEmpty()) return@mapNotNull null
                ProviderInfo(
                    id = id,
                    name = o.optString("name").ifEmpty { id },
                    baseUrl = o.optString("base_url"),
                    protocol = o.optString("protocol").ifEmpty { "openai" },
                    keySource = o.optString("key_source").ifEmpty { "plain" },
                    keyName = o.optString("key_name"),
                    disabled = o.optBoolean("disabled", false),
                    keyPlain = o.optString("key_plain"),
                )
            }
        }

    /**
     * POST /api/providers/save —— 新增或按 id 更新。
     *
     * [keyTouched] 为 false 且 [keyValue] 为空时，内核沿用库里的旧密钥
     * （界面拿到的是脱敏视图，空输入框不代表用户清空了密钥，见内核 providerSaveReq 注释）。
     */
    suspend fun saveProvider(
        id: String,
        name: String,
        baseUrl: String,
        protocol: String,
        keySource: String,
        keyName: String,
        keyValue: String,
        keyTouched: Boolean,
        disabled: Boolean = false,
    ): ApiResult<Unit> = post("/api/providers/save", JSONObject().apply {
        put("id", id)
        put("name", name)
        put("base_url", baseUrl)
        put("protocol", protocol)
        put("key_source", keySource)
        put("key_name", keyName)
        put("disabled", disabled)
        put("key_touched", keyTouched)
        if (keyTouched && keyValue.isNotEmpty()) put("key_value", keyValue)
    }) { }

    /** POST /api/providers/delete —— 按 id 删；内核会顺带解绑该供应商下的模型。 */
    suspend fun deleteProvider(id: String): ApiResult<Unit> =
        post("/api/providers/delete", JSONObject().put("provider", id)) { }

    /** GET /api/config 里的 thinking 规格（steps 档位 / range 数值域），驱动档位校验与拉条。 */
    suspend fun getThinkingSpec(): ApiResult<ThinkingSpec> =
        get("/api/config") { body -> parseThinkingSpec(body) }

    /** POST /api/models/apply：把库里的模型应用到当前配置（切通道）。 */
    suspend fun applyModel(id: String): ApiResult<Unit> =
        post("/api/models/apply", JSONObject().put("model", id)) { }

    /**
     * POST /api/models/test：连通性测试。
     * 字段名须与内核 modelTestReq 一致（provider_id / protocol / base_url / model /
     * key_source / key_name / key_value），传 providerId 与 keyValue 可直接按编辑中表单测试。
     */
    suspend fun testModel(
        model: String,
        providerId: String = "",
        baseUrl: String = "",
        protocol: String = "",
        keyValue: String = "",
    ): ApiResult<String> =
        post("/api/models/test", JSONObject().apply {
            put("model", model)
            if (providerId.isNotBlank()) put("provider_id", providerId)
            if (baseUrl.isNotBlank()) put("base_url", baseUrl)
            if (protocol.isNotBlank()) put("protocol", protocol)
            if (keyValue.isNotBlank()) {
                put("key_source", "plain")
                put("key_value", keyValue)
            }
        }) { body ->
            val o = JSONObject(body)
            if (o.optBoolean("ok", false)) "连通（${o.optLong("latency_ms", -1)} ms）"
            else error(o.optString("error", "测试失败"))
        }

    /**
     * POST /api/models/discover：列出上游可用模型。
     * 传 [provider] 或 [keyValue] 可防止无密钥配置触发内核回退到当前生效模型的密钥。
     */
    suspend fun discoverModels(
        provider: String = "",
        baseUrl: String = "",
        protocol: String = "",
        keyName: String = "",
        keyValue: String = "",
    ): ApiResult<DiscoverResult> =
        post(
            "/api/models/discover",
            JSONObject().apply {
                if (provider.isNotBlank()) put("provider_id", provider)
                if (baseUrl.isNotBlank()) put("base_url", baseUrl)
                if (protocol.isNotBlank()) put("protocol", protocol)
                // 内核的 modelTestReq 用 key_source 区分「环境变量名」与「明文」。
                // 这里统一走明文：keyValue 是从内核拿到的**已解析**密钥，
                // 原样转交不会丢语义。
                if (keyName.isNotBlank()) {
                    put("key_source", "env")
                    put("key_name", keyName)
                } else if (keyValue.isNotBlank()) {
                    put("key_source", "plain")
                    put("key_value", keyValue)
                }
            },
        ) { body ->
            val o = JSONObject(body)
            // 内核失败时也是 200，用 ok:false + error 表达
            if (!o.optBoolean("ok", true)) {
                throw IllegalStateException(o.optString("error").ifEmpty { "探测失败" })
            }
            val arr = o.optJSONArray("models")
                ?: o.optJSONArray("items")
                ?: org.json.JSONArray()
            val models = (0 until arr.length()).mapNotNull { i ->
                val e = arr.optJSONObject(i)
                e?.optString("id")?.ifEmpty { null } ?: arr.optString(i).ifEmpty { null }
            }
            DiscoverResult(
                models = models,
                // 内核用了「当前生效模型」的密钥 —— 必须让用户看见，
                // 否则「探测用的到底是谁的密钥」是黑箱。
                keyFromActive = o.optBoolean("key_from_active", false),
                endpoint = o.optString("endpoint"),
            )
        }

    /** POST /api/models/discover 的结果。 */
    data class DiscoverResult(
        val models: List<String>,
        /** 内核回退到了**当前生效模型**的密钥（该供应商自己没有独立密钥）。 */
        val keyFromActive: Boolean,
        /** 实际请求的上游地址（内核回报，便于核对是不是打到了预期网关）。 */
        val endpoint: String,
    )

    /**
     * POST /api/models/save —— 新增/更新一条模型（按 id 判重）。
     *
     * 与 `save_batch` 的区别：这个端点接受**完整字段**，包括
     * `ctx_in` / `ctx_out`（上下文与输出上限）、`vision` / `video`（三态多模态能力）、
     * `rpm`（客户端节流）、`key_source` / `key_name` / `key_value`（密钥覆盖）、
     * `inherit_key`（是否清掉条目上的密钥覆盖、改用供应商的）。
     * 批量接口只带 id/name/provider，规格会丢。
     *
     * [vision] / [video] 传 null 表示**未声明**，不能传 false —— 内核把
     * 「未声明」和「明确不支持」分得很开：前者乐观发送、撞墙再记忆，后者直接拦。
     *
     * 密钥三件套：[keySource] 取 `env`（用 [keyName] 指向的环境变量）或 `plain`
     * （用 [keyValue] 明文）；编辑时 [keyValue] 留空 = 不动库里的旧密钥。
     * 只要给了密钥字段，`inherit_key` 会被强制为 false —— 内核在 inherit_key=true
     * 时会把 [keyValue] 清掉（见 handleModelSave），声明继承与会手输密钥互斥。
     */
    suspend fun saveModelFull(
        id: String,
        name: String,
        providerId: String,
        ctxIn: Int = 0,
        ctxOut: Int = 0,
        vision: Boolean? = null,
        video: Boolean? = null,
        rpm: Int = 0,
        baseUrl: String = "",
        protocol: String = "",
        keySource: String = "",
        keyName: String = "",
        keyValue: String = "",
        inheritKey: Boolean = true,
    ): ApiResult<Unit> = post("/api/models/save", JSONObject().apply {
        put("id", id)
        put("name", name)
        put("provider_id", providerId)
        if (ctxIn > 0) put("ctx_in", ctxIn)
        if (ctxOut > 0) put("ctx_out", ctxOut)
        vision?.let { put("vision", it) }
        video?.let { put("video", it) }
        if (rpm > 0) put("rpm", rpm)
        if (baseUrl.isNotBlank()) put("base_url", baseUrl)
        if (protocol.isNotBlank()) put("protocol", protocol)
        if (keySource.isNotBlank()) put("key_source", keySource)
        if (keyName.isNotBlank()) put("key_name", keyName)
        if (keyValue.isNotBlank()) put("key_value", keyValue)
        put(
            "inherit_key",
            inheritKey && keySource.isBlank() && keyName.isBlank() && keyValue.isBlank(),
        )
    }) { body ->
        // 内核失败时也是 200，用 ok:false + error 表达；不校验响应体的话
        // 壳侧会把失败当成成功，还弹「模型已保存」（与 discoverModels 同款）
        val o = runCatching { JSONObject(body) }.getOrNull()
        if (o != null && !o.optBoolean("ok", true)) {
            throw IllegalStateException(o.optString("error").ifEmpty { "模型保存失败" })
        }
    }

    /** POST /api/models/delete —— 从模型库移除一个模型。 */
    suspend fun deleteModel(id: String): ApiResult<Unit> =
        post("/api/models/delete", JSONObject().put("model", id)) { }

    /** POST /api/models/save_batch：批量增改（壳侧一次提交一条）。 */
    suspend fun saveModel(id: String, displayName: String, provider: String): ApiResult<Unit> =
        post(
            "/api/models/save_batch",
            org.json.JSONArray().put(
                JSONObject().put("id", id).put("display_name", displayName).put("provider", provider),
            ),
        ) { }

    // 归档 / diff

    /**
     * GET /api/sessions：全部未归档会话（含会话级模型绑定 `model_id`）。
     *
     * 模型弹层用它读「当前会话绑定的是哪个模型」—— 内核没有单独的查询端点，
     * 会话列表项里的 `model_id` 就是唯一真相（空串 = 跟随全局默认）。
     */
    suspend fun listSessions(): ApiResult<List<com.hxy.codeforge.model.SessionItem>> =
        get("/api/sessions") { body ->
            val arr = JSONObject(body).optJSONArray("items") ?: org.json.JSONArray()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id")
                if (id.isEmpty()) {
                    null
                } else {
                    com.hxy.codeforge.model.SessionItem(
                        id = id,
                        title = o.optString("title"),
                        updatedAt = o.optLong("updated_at", 0L),
                        busy = o.optBoolean("busy", false),
                        workspace = o.optString("workspace"),
                        workspaceName = o.optString("workspace_name"),
                        pinnedAt = o.optLong("pinned_at", 0L),
                        workspacePinnedAt = o.optLong("workspace_pinned_at", 0L),
                        modelId = o.optString("model_id"),
                    )
                }
            }
        }

    /**
     * GET /api/sessions?archived=1：已归档会话（归档管理页）。
     *
     * 这个端点的条目同样带 workspace/workspace_name/archived_at，
     * 字段解析与 WS 的 sessions 帧保持一致（P-008 的教训：不跨帧类推键名）。
     */
    suspend fun listArchivedSessions(): ApiResult<List<com.hxy.codeforge.model.SessionItem>> =
        get("/api/sessions?archived=1") { body ->
            val arr = JSONObject(body).optJSONArray("items") ?: org.json.JSONArray(body)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                com.hxy.codeforge.model.SessionItem(
                    id = o.optString("id"),
                    title = o.optString("title").ifEmpty { "已归档会话" },
                    updatedAt = o.optLong("updated_at", 0L),
                    busy = o.optBoolean("busy", false),
                    workspace = o.optString("workspace"),
                    workspaceName = o.optString("workspace_name"),
                    archived = true,
                    pinnedAt = o.optLong("pinned_at", 0L),
                    workspacePinnedAt = o.optLong("workspace_pinned_at", 0L),
                )
            }.filter { it.id.isNotEmpty() }
        }

    /**
     * POST /api/undo {session_id}：撤销该会话最近一次文件写入。
     * 内核按会话分桶、带字节预算与 spill；成功/失败都必须把 [message] 原样给用户。
     */
    data class UndoResult(
        val ok: Boolean,
        val path: String = "",
        val remaining: Int = 0,
        val message: String = "",
    )

    suspend fun undo(sessionId: String): ApiResult<UndoResult> =
        post("/api/undo", JSONObject().put("session_id", sessionId)) { body ->
            val o = JSONObject(body)
            UndoResult(
                ok = o.optBoolean("ok", false),
                path = o.optString("path"),
                remaining = o.optInt("remaining", 0),
                message = o.optString("message"),
            )
        }

    /**
     * GET /api/diff?session_id=&path=：历史工具卡的 diff 回放。
     *
     * 内核契约（API.md 2.5）：查询维度是「会话 + 路径 + 可选 step」，**没有 call_id 维度**，
     * 响应也只有 `{path, step?, existed?, diff, added?, removed?, compare?, note?}` —— **没有 output 字段**。
     * 壳侧此前请求的 `call_id` 必然 400，这里按内核契约改成 session_id + path。
     */
    suspend fun fetchToolReplay(sessionId: String, path: String): ApiResult<ToolReplay> =
        get("/api/diff?session_id=${encode(sessionId)}&path=${encode(path)}") { body ->
            parseToolReplay(JSONObject(body))
        }

    /**
     * `/api/diff` 的响应体。
     *
     * [note] 是内核在「按这个路径没匹配到本会话的改动记录」时给出的说明（diff 为空串）；
     * [compare] 固定为 `current` —— 拿到的是「改动前 → 现在」的**累计**改动，不是当时那一次编辑的精确 diff。
     */
    data class ToolReplay(
        val path: String = "",
        val diff: String? = null,
        val added: Int = 0,
        val removed: Int = 0,
        val compare: String = "",
        val note: String = "",
    )

    // 诊断 / 记忆 / 技能 / 插件

    /** GET /api/health：原始 JSON 美化后给诊断页。 */
    suspend fun getHealth(): ApiResult<String> =
        get("/api/health") { body ->
            runCatching { JSONObject(body).toString(2) }.getOrDefault(body)
        }

    // 系统自检 / 用量

    /** GET /api/doctor 的一条自检项。 */
    data class DoctorCheck(
        val name: String = "",
        /** ok / warn / error */
        val status: String = "ok",
        val detail: String = "",
    )

    /** GET /api/doctor 的完整结果（运行态自检）。 */
    data class DoctorReport(
        /** ok / warn / error（整体状态，取各项最差者） */
        val status: String = "ok",
        val platform: String = "",
        val cachedModels: List<String> = emptyList(),
        val checks: List<DoctorCheck> = emptyList(),
    )

    /** GET /api/cost 的按模型聚合行。 */
    data class CostModel(
        val modelId: String = "",
        val inputTokens: Long = 0L,
        val cachedTokens: Long = 0L,
        val cacheCreationTokens: Long = 0L,
        val outputTokens: Long = 0L,
        val totalTokens: Long = 0L,
        val requests: Long = 0L,
        val cacheHitPercent: Double = 0.0,
    )

    /** GET /api/cost 的汇总行。 */
    data class CostSummary(
        val inputTokens: Long = 0L,
        val cachedTokens: Long = 0L,
        val cacheCreationTokens: Long = 0L,
        val outputTokens: Long = 0L,
        val totalTokens: Long = 0L,
        val requests: Long = 0L,
        val cacheHitPercent: Double = 0.0,
    )

    /** GET /api/cost 的响应：全局用量 + （给了 session_id 才有）当前会话用量。 */
    data class CostReport(
        val global: CostSummary = CostSummary(),
        val globalModels: List<CostModel> = emptyList(),
        val sessionId: String = "",
        val session: CostSummary? = null,
        val sessionModels: List<CostModel> = emptyList(),
    )

    /**
     * GET /api/doctor —— 运行态系统自检（模型密钥/热池、策略正则、Diff 契约、工作区、插件与技能）。
     */
    suspend fun getDoctor(): ApiResult<DoctorReport> =
        get("/api/doctor") { body ->
            val o = JSONObject(body)
            val arr = o.optJSONArray("checks") ?: org.json.JSONArray()
            DoctorReport(
                status = o.optString("status", "ok"),
                platform = o.optString("platform"),
                cachedModels = o.optJSONArray("cached_models")?.let { a ->
                    (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() }
                } ?: emptyList(),
                checks = (0 until arr.length()).mapNotNull { i ->
                    val c = arr.optJSONObject(i) ?: return@mapNotNull null
                    DoctorCheck(
                        name = c.optString("name"),
                        status = c.optString("status", "ok"),
                        detail = c.optString("detail"),
                    )
                },
            )
        }

    /**
     * GET /api/cost?session_id= —— 按模型聚合的 token 消耗与提示词缓存命中率。
     *
     * [sessionId] 传空串只取全局合计；传会话 id 则同时给出该会话的行与合计。
     */
    suspend fun getCost(sessionId: String = ""): ApiResult<CostReport> =
        get(if (sessionId.isBlank()) "/api/cost" else "/api/cost?session_id=${encode(sessionId)}") { body ->
            val o = JSONObject(body)
            val g = o.optJSONObject("global")
            val s = o.optJSONObject("session")
            CostReport(
                global = g?.let { parseCostSummary(it) } ?: CostSummary(),
                globalModels = g?.optJSONArray("models")?.let { parseCostModels(it) } ?: emptyList(),
                sessionId = o.optString("session_id"),
                session = s?.let { parseCostSummary(it) },
                sessionModels = s?.optJSONArray("models")?.let { parseCostModels(it) } ?: emptyList(),
            )
        }

    // 常用模型置顶 / 会话级模型绑定

    /** GET /api/models/pinned：输入栏快速切换区固定的常用模型 id 列表。 */
    suspend fun listPinnedModels(): ApiResult<List<String>> =
        get("/api/models/pinned") { body ->
            val o = JSONObject(body)
            val arr = o.optJSONArray("pinned") ?: org.json.JSONArray()
            (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotEmpty() }
        }

    /**
     * POST /api/models/pinned：整体覆盖常用模型列表（内核自动去重清洗）。
     *
     * 内核只有 GET / POST 两种方法，没有 DELETE —— 取消置顶 = 把该 id 从列表里去掉再整体提交。
     */
    suspend fun setPinnedModels(models: List<String>): ApiResult<List<String>> =
        post("/api/models/pinned", JSONObject().put("models", org.json.JSONArray(models))) { body ->
            val o = JSONObject(body)
            val arr = o.optJSONArray("pinned") ?: org.json.JSONArray()
            (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotEmpty() }
        }

    /**
     * POST /api/sessions/model —— 给指定会话独立绑定模型。
     *
     * [modelId] 传空串表示解除绑定、恢复跟随全局默认；不动全局默认，也不影响其它会话。
     * 返回该会话生效模型的显示名（便于界面直接显示）。
     */
    /** POST /api/sessions/model 的响应摘要。 */
    data class SessionModelBinding(
        val sessionId: String = "",
        /** 生效模型 id（空串 = 已解除绑定，跟随全局默认）。 */
        val modelId: String = "",
        val displayName: String = "",
    )

    suspend fun bindSessionModel(sessionId: String, modelId: String): ApiResult<SessionModelBinding> =
        post(
            "/api/sessions/model",
            JSONObject().put("session_id", sessionId).put("model_id", modelId),
        ) { body ->
            val o = JSONObject(body)
            if (!o.optBoolean("ok", true)) {
                throw IllegalStateException(o.optString("error").ifEmpty { "会话模型绑定失败" })
            }
            SessionModelBinding(
                sessionId = o.optString("session_id").ifEmpty { sessionId },
                modelId = o.optString("model_id"),
                displayName = o.optString("display_name"),
            )
        }

    /** GET /api/memory：记忆条目（字符串数组或 {items:[{id,content}]} 双形态）。 */
    suspend fun listMemories(): ApiResult<List<Pair<String, String>>> =
        get("/api/memory") { body ->
            val arr = JSONObject(body).optJSONArray("items") ?: org.json.JSONArray(body)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i)
                if (o != null) {
                    val id = o.optString("id").ifEmpty { i.toString() }
                    val content = o.optString("content").ifEmpty { o.optString("text") }
                    id to content
                } else {
                    i.toString() to arr.optString(i)
                }
            }
        }

    suspend fun deleteMemory(id: String): ApiResult<Unit> =
        request("DELETE", "/api/memory?id=$id", null) { }

    /** POST /api/memory：新增一条用户记忆（按当前工作区隔离）。 */
    suspend fun addMemory(content: String): ApiResult<Unit> =
        post("/api/memory", JSONObject().put("content", content)) { }

    /** PATCH /api/memory：按数字 id 更新记忆内容。 */
    suspend fun updateMemory(id: String, content: String): ApiResult<Unit> =
        request(
            "PATCH",
            "/api/memory",
            JSONObject().put("id", id.toLongOrNull() ?: 0L).put("content", content),
        ) { }

    /**
     * GET /api/skills：技能列表（{items:[{name,display_name,description,triggers,enabled}]}）。
     *
     * 内核的 `name` 是 SKILL.md 目录名（= @ 补全 token），`display_name` 才是界面文案；
     * 旧解析只取 name/description，技能页因此看不到触发词与显示名。
     */
    suspend fun listSkills(): ApiResult<List<SkillInfo>> =
        get("/api/skills") { body ->
            val arr = JSONObject(body).optJSONArray("items") ?: org.json.JSONArray(body)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i)
                if (o == null) {
                    // 裸字符串数组形态：只能拿到 slug
                    val raw = arr.optString(i)
                    if (raw.isEmpty()) return@mapNotNull null
                    SkillInfo(slug = raw, name = raw)
                } else {
                    val slug = o.optString("name").ifEmpty { o.optString("id") }
                    if (slug.isEmpty()) {
                        null
                    } else {
                        SkillInfo(
                            slug = slug,
                            name = o.optString("display_name").ifEmpty { slug },
                            description = o.optString("description"),
                            triggers = jsonStringList(o.optJSONArray("triggers")),
                            enabled = o.optBoolean("enabled", true),
                            // scope 决定能不能编辑/删除：只有 workspace 与 global 是用户可写的层
                            scope = o.optString("scope").ifEmpty { "workspace" },
                            path = o.optString("path"),
                            body = o.optString("body"),
                        )
                    }
                }
            }
        }

    // 技能增删改 + zip 导入导出

    /**
     * POST /api/skills —— 在指定层级创建或更新技能。
     *
     * 内核用同一个端点做「创建或更新」：[name] + [scope] 定位到技能目录，已存在就覆盖写回。
     * [body] 是 SKILL.md 正文；[triggers] 是触发词列表。
     */
    suspend fun saveSkill(
        name: String,
        scope: String = "workspace",
        displayName: String = "",
        description: String = "",
        triggers: List<String> = emptyList(),
        body: String = "",
        enabled: Boolean? = null,
    ): ApiResult<Unit> = post("/api/skills", JSONObject().apply {
        put("name", name)
        put("scope", scope)
        if (displayName.isNotBlank()) put("display_name", displayName)
        if (description.isNotBlank()) put("description", description)
        if (triggers.isNotEmpty()) put("triggers", org.json.JSONArray(triggers))
        enabled?.let { put("enabled", it) }
        put("body", body)
    }) { body ->
        val o = runCatching { JSONObject(body) }.getOrNull()
        if (o != null && !o.optBoolean("ok", true)) {
            throw IllegalStateException(o.optString("error").ifEmpty { "技能保存失败" })
        }
    }

    /** PATCH /api/skills —— 切换指定层级技能的启用开关（原子写回 SKILL.md）。 */
    suspend fun setSkillEnabled(name: String, scope: String, enabled: Boolean): ApiResult<Unit> =
        request(
            "PATCH",
            "/api/skills",
            JSONObject().apply {
                put("name", name)
                put("scope", scope)
                put("enabled", enabled)
            },
        ) { }

    /** DELETE /api/skills?name=&scope= —— 删除指定层级下的技能目录。 */
    suspend fun deleteSkill(name: String, scope: String = "workspace"): ApiResult<Unit> =
        request("DELETE", "/api/skills?name=${encode(name)}&scope=${encode(scope)}", null) { }

    /** GET /api/skills/export?name= —— 导出技能 zip（application/zip 二进制流）。 */
    suspend fun exportSkill(name: String): ApiResult<ByteArray> =
        getBytes("/api/skills/export?name=${encode(name)}")

    /**
     * POST /api/skills/import?scope= —— 导入技能 zip（原始 zip 请求体，内核做防穿越与 zip bomb 校验）。
     *
     * 返回导入后的技能名。
     */
    suspend fun importSkill(zipBytes: ByteArray, scope: String = "workspace"): ApiResult<String> =
        postBytes("/api/skills/import?scope=${encode(scope)}", zipBytes) { body ->
            val o = JSONObject(body)
            if (!o.optBoolean("ok", true)) {
                throw IllegalStateException(o.optString("error").ifEmpty { "技能导入失败" })
            }
            o.optString("name")
        }

    /**
     * 一个 MCP 插件的状态。     *
     * [configured] 与 [loaded] 必须分开看：
     * 内核 GET 返回 `enabled = configured && loaded`、`configured = 纯配置态`。
     * 停用后插件进程被卸载 → loaded=false → enabled=false，开关会「弹回」。
     * 若 UI 只读 enabled，用户点开开关、加载又失败（比如 npx 不存在），
     * 界面永远显示「关」，看起来就是「打不开」。
     */
    data class McpPluginInfo(
        val id: String,
        val name: String,
        val configured: Boolean,
        val loaded: Boolean,
        val type: String = "",
        val description: String = "",
        val command: String = "",
        val args: List<String> = emptyList(),
        val endpoint: String = "",
        val path: String = "",
    ) {
        /** 运行态：进程真的起来了（工具已注册）。 */
        val running: Boolean get() = configured && loaded
    }

    suspend fun listPlugins(): ApiResult<List<McpPluginInfo>> =
        get("/api/plugins") { body ->
            val arr = JSONObject(body).optJSONArray("items") ?: org.json.JSONArray(body)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                // 内核下发的字段名是 name（没有 id），display_name 只是文案
                val id = o.optString("id").ifEmpty { o.optString("name") }
                if (id.isEmpty()) {
                    null
                } else {
                    McpPluginInfo(
                        id = id,
                        name = o.optString("display_name").ifEmpty { id },
                        configured = o.optBoolean("configured", o.optBoolean("enabled", false)),
                        loaded = o.optBoolean("enabled", false),
                        type = o.optString("type"),
                        description = o.optString("description"),
                        command = o.optString("command"),
                        args = jsonStringList(o.optJSONArray("args")),
                        endpoint = o.optString("endpoint"),
                        path = o.optString("path"),
                    )
                }
            }
        }

    /** PATCH /api/plugins：按 name 字段启停插件（POST 为新增插件，不可混用）。 */
    suspend fun setPlugin(id: String, enabled: Boolean): ApiResult<Unit> =
        request("PATCH", "/api/plugins", JSONObject().put("name", id).put("enabled", enabled)) { }

    /**
     * POST /api/plugins —— 添加一个 MCP 插件。
     *
     * [type] 取 `mcp`（stdio，需 [command]）或 `mcp-http`（远程，需 [endpoint]）。
     * [env] 是子进程的环境变量（内核按 `map[string]string` 的 `env` 键接收，
     * 见 handlePlugins 的 POST 分支），空列表时不写这个键。
     * 内核会做增量热加载：只拉起新增插件，不重启其他运行中的 MCP。
     */
    suspend fun addMcpPlugin(
        name: String,
        displayName: String,
        type: String,
        command: String,
        args: List<String>,
        endpoint: String,
        description: String,
        env: List<Pair<String, String>> = emptyList(),
    ): ApiResult<Unit> = post("/api/plugins", JSONObject().apply {
        put("name", name)
        put("display_name", displayName)
        put("type", type)
        if (command.isNotBlank()) put("command", command)
        if (args.isNotEmpty()) put("args", org.json.JSONArray(args))
        if (endpoint.isNotBlank()) put("endpoint", endpoint)
        if (description.isNotBlank()) put("description", description)
        if (env.isNotEmpty()) {
            put("env", JSONObject().apply { env.forEach { (k, v) -> put(k, v) } })
        }
    }) { }

    /** DELETE /api/plugins?name= —— 删除一个 MCP 插件。 */
    suspend fun deleteMcpPlugin(name: String): ApiResult<Unit> =
        request("DELETE", "/api/plugins?name=$name", null) { }

    /**
     * GET /api/builtin-plugins：内置功能（{items:[{id,name,purpose,when_to_use,enabled}]}）。
     *
     * 内核同时下发 `purpose`（做什么）与 `when_to_use`（何时该开），
     * 设置页的说明文案直接来自这里，不必在壳侧另编一份映射表。
     */
    suspend fun listBuiltinPlugins(): ApiResult<List<BuiltinPluginInfo>> =
        get("/api/builtin-plugins") { body ->
            val arr = JSONObject(body).optJSONArray("items") ?: org.json.JSONArray(body)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                parseBuiltinPluginInfo(o)
            }
        }

    /** PATCH /api/builtin-plugins：启停内置功能（见 P-025）。 */
    suspend fun setBuiltinPlugin(id: String, enabled: Boolean): ApiResult<Unit> =
        request("PATCH", "/api/builtin-plugins", JSONObject().put("id", id).put("enabled", enabled)) { }

    suspend fun setBuiltinPluginModify(id: String, allowModify: Boolean): ApiResult<Unit> =
        request("PATCH", "/api/builtin-plugins", JSONObject().put("id", id).put("allow_modify", allowModify)) { }

    /** 项目（工作区）条目：GET /api/workspaces 的完整结构。 */
    data class WorkspaceEntry(
        val workspace: String,
        val name: String = "",
        val count: Int = 0,
        val archived: Boolean = false,
    )

    /**
     * GET /api/workspaces —— 项目列表。
     *
     * 内核当前实际返回 `{items: ["<路径>", …]}`（纯字符串数组，见
     * history.ListWorkspaces），未来若升级成对象数组要能直接吃下，
     * 所以两种形态都解析（P-008：契约按写方代码核对，不按相似端点类推）。
     */
    suspend fun listWorkspaces(): ApiResult<List<WorkspaceEntry>> =
        get("/api/workspaces") { body ->
            val arr = JSONObject(body).optJSONArray("items") ?: org.json.JSONArray(body)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i)
                if (o != null) {
                    val ws = o.optString("workspace")
                        .ifEmpty { o.optString("path").ifEmpty { o.optString("id") } }
                    if (ws.isEmpty() && !o.has("name")) {
                        null
                    } else {
                        WorkspaceEntry(
                            workspace = ws,
                            name = o.optString("name").ifEmpty { dirName(ws) },
                            count = o.optInt("count", o.optInt("session_count", 0)),
                            archived = o.optBoolean("archived", false),
                        )
                    }
                } else {
                    // 纯字符串数组形态：拿不到显示名，回落路径末段（界面同款兜底）
                    val ws = arr.optString(i)
                    if (ws.isEmpty()) null else WorkspaceEntry(workspace = ws, name = dirName(ws))
                }
            }
        }

    /**
     * PATCH /api/workspaces —— 重命名（只改显示名）/ 归档整组 / 置顶项目。
     *
     * `archive` / `pinned` 在内核均是 `*bool`：显式传 false 才是「恢复整组 / 取消置顶」。
     */
    suspend fun patchWorkspace(
        workspace: String,
        newName: String? = null,
        archive: Boolean? = null,
        pinned: Boolean? = null,
    ): ApiResult<Unit> =
        request("PATCH", "/api/workspaces", JSONObject().apply {
            put("workspace", workspace)
            newName?.let { put("new_name", it) }
            archive?.let { put("archive", it) }
            pinned?.let { put("pinned", it) }
        }) { }

    /** DELETE /api/workspaces?workspace= —— 删除整个项目及其全部会话。 */
    suspend fun deleteWorkspace(workspace: String): ApiResult<Unit> =
        request("DELETE", "/api/workspaces?workspace=${encode(workspace)}", null) { }

    // 全局搜索（API.md 2.8）

    /** /api/search 的单条命中（字段按内核 searchResultItem 的下发口径解析）。 */
    data class SearchResultItem(
        val type: String,
        val id: String,
        val title: String = "",
        val subtitle: String = "",
        val snippet: String = "",
        val workspace: String = "",
        val workspaceName: String = "",
        val sessionId: String = "",
        val seq: Int? = null,
        val role: String = "",
        val origin: String = "",
        val archived: Boolean? = null,
        val messageCount: Int? = null,
        val memoryId: Long = 0L,
        val skillName: String = "",
        val scope: String = "",
        val enabled: Boolean? = null,
        val path: String = "",
        val fullPath: String = "",
        val updatedAt: String = "",
        val score: Int = 0,
    )

    /** /api/search 的响应：`{ok, query, total, truncated, counts, results}`。 */
    data class SearchResponse(
        val ok: Boolean = true,
        val query: String = "",
        val total: Int = 0,
        val truncated: Boolean = false,
        val counts: Map<String, Int> = emptyMap(),
        val results: List<SearchResultItem> = emptyList(),
        val error: String = "",
    )

    /**
     * GET /api/search —— 跨项目、会话、消息、记忆、技能与文件的全局检索。
     *
     * [types] 留空 = 全部类型；[archived] 取 all / 0 / 1；[limit] 内核上限 100。
     * 关键词 trim 后为空直接返回 Err，不请求内核（内核也会 400）。
     */
    suspend fun search(
        query: String,
        types: List<String> = emptyList(),
        workspace: String = "",
        archived: String = "all",
        limit: Int = 40,
    ): ApiResult<SearchResponse> {
        val keyword = query.trim()
        if (keyword.isEmpty()) return ApiResult.Err("搜索关键字不能为空")
        val typeParam = types.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        val path = buildString {
            append("/api/search?q=").append(encode(keyword))
            if (typeParam.isNotEmpty()) append("&types=").append(encode(typeParam.joinToString(",")))
            if (workspace.isNotBlank()) append("&workspace=").append(encode(workspace))
            if (archived.isNotBlank()) append("&archived=").append(encode(archived))
            append("&limit=").append(limit.coerceIn(1, 100))
        }
        return get(path) { body ->
            val parsed = parseSearchResponse(body)
            if (!parsed.ok) error(parsed.error.ifBlank { "搜索失败，请稍后重试" })
            parsed
        }
    }

    /** GET /api/tree 的响应：root/path/parent/items + 读取错误（权限等）。 */
    data class TreeResult(
        val root: String = "",
        val path: String = "",
        val parent: String = "",
        val items: List<TreeEntry> = emptyList(),
        val error: String? = null,
    )

    /**
     * GET /api/tree —— 工作区文件树（懒加载）。
     *
     * [path] 空 = 工作区根；绝对路径必须落在工作区内，除非 [picker]（选工作区
     * 的目录选择器要能浏览区外）。`read_error` 与「空目录」必须分开报：
     * 安卓未授权存储时目录 stat 成功但读不出内容，吞掉错误会渲染成一个假的空目录。
     */
    suspend fun listTree(path: String = "", depth: Int = 1, picker: Boolean = false): ApiResult<TreeResult> {
        val q = buildString {
            append("/api/tree?depth=").append(depth.coerceIn(1, 5))
            if (path.isNotBlank()) append("&path=").append(encode(path))
            if (picker) append("&picker=1")
        }
        return get(q) { body ->
            val o = JSONObject(body)
            val arr = o.optJSONArray("items") ?: org.json.JSONArray()
            TreeResult(
                root = o.optString("root"),
                path = o.optString("path"),
                parent = o.optString("parent"),
                items = (0 until arr.length()).mapNotNull { i ->
                    val e = arr.optJSONObject(i) ?: return@mapNotNull null
                    TreeEntry(
                        name = e.optString("name"),
                        path = e.optString("path"),
                        isDir = e.optBoolean("is_dir", false),
                        size = e.optLong("size", 0L),
                    )
                },
                error = o.optString("read_error").ifEmpty { null },
            )
        }
    }

    /** 路径末段（项目默认显示名）；空串回落空串，由调用方决定占位文案。 */
    private fun dirName(path: String): String =
        path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')

    /**
     * 三态布尔：键缺失或为 null → null（未声明），否则取真值。
     *
     * `optBoolean(key, false)` 会把「没写这个字段」读成 false —— 对 vision/video
     * 这类三态字段，那就等于替用户声明了「不支持图片」，图片从此收不到（P-027 同源）。
     */
    private fun triState(o: JSONObject, key: String): Boolean? =
        if (!o.has(key) || o.isNull(key)) null else o.optBoolean(key)

    /** JSON 字符串数组 → List<String>；null 或空数组给空列表。 */
    private fun jsonStringList(arr: org.json.JSONArray?): List<String> =
        if (arr == null) {
            emptyList()
        } else {
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }
        }

    /** query 参数必须编码：工作区是绝对路径，含 `/`、`: `、中文与空格。 */
    private fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

    // 通用

    private suspend fun <T> get(path: String, parse: (String) -> T): ApiResult<T> =
        request("GET", path, null, parse)

    private suspend fun <T> post(path: String, body: JSONObject, parse: (String) -> T): ApiResult<T> =
        request("POST", path, body, parse)

    /** 批量端点（save_batch 等）要数组体：body 实际只 toString，加一个数组重载即可。 */
    private suspend fun <T> post(path: String, body: org.json.JSONArray, parse: (String) -> T): ApiResult<T> =
        request("POST", path, body, parse)

    /**
     * GET 二进制流（技能 zip 导出）。
     *
     * 不能走 [request]：那条路径把响应体当文本读，zip 会被 UTF-8 解码毁掉。
     */
    private suspend fun getBytes(path: String): ApiResult<ByteArray> = withContext(Dispatchers.IO) {
        if (!handshaked) {
            (init() as? ApiResult.Err)?.let { return@withContext it as ApiResult<ByteArray> }
        }
        runCatching {
            client.newCall(Request.Builder().url(base + path).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty().take(120)
                    return@withContext ApiResult.Err("HTTP ${resp.code}：$err")
                }
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (bytes.isEmpty()) return@withContext ApiResult.Err("内核没有返回技能包内容")
                ApiResult.Ok(bytes)
            }
        }.getOrElse { ApiResult.Err(it.message ?: it.javaClass.simpleName) }
    }

    /** POST 原始二进制体（技能 zip 导入）。 */
    private suspend fun <T> postBytes(
        path: String,
        bytes: ByteArray,
        parse: (String) -> T,
    ): ApiResult<T> = withContext(Dispatchers.IO) {
        if (!handshaked) {
            (init() as? ApiResult.Err)?.let { return@withContext it as ApiResult<T> }
        }
        runCatching {
            val body = bytes.toRequestBody(
                okhttp3.MediaType.Companion.run { "application/zip".toMediaType() },
            )
            client.newCall(Request.Builder().url(base + path).post(body).build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext ApiResult.Err("HTTP ${resp.code}：${text.take(120)}")
                }
                ApiResult.Ok(parse(text))
            }
        }.getOrElse { ApiResult.Err(it.message ?: it.javaClass.simpleName) }
    }
    private suspend fun <T> request(
        method: String,
        path: String,
        body: Any?,
        parse: (String) -> T,
    ): ApiResult<T> = withContext(Dispatchers.IO) {
        if (!handshaked) {
            (init() as? ApiResult.Err)?.let { return@withContext it as ApiResult<T> }
        }
        runCatching {
            val builder = Request.Builder().url(base + path)
            when (method) {
                "GET" -> builder.get()
                else -> builder.method(
                    method,
                    (body?.toString() ?: "").toRequestBody(
                        okhttp3.MediaType.Companion.run { "application/json".toMediaType() },
                    ),
                )
            }
            client.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext ApiResult.Err("HTTP ${resp.code}：${text.take(120)}")
                }
                ApiResult.Ok(parse(text))
            }
        }.getOrElse { ApiResult.Err(it.message ?: it.javaClass.simpleName) }
    }

    companion object {
        /**
         * 进程级「当前内核 REST 客户端」。
         *
         * 内核就绪后由 ChatViewModel 创建客户端；模型弹层等**界面组件**也要调内核 REST，
         * 但它们拿不到 ViewModel（界面组件不应反向依赖状态持有者）。
         * 这里登记最近创建的实例，界面侧取回的是**同一个对象** —— 共用一套 Cookie 通道，
         * 不会多握手一次，也不会出现两个客户端各持一套令牌。
         */
        @Volatile
        private var latestInstance: KernelApi? = null

        /** 取进程级最近创建的客户端（内核未就绪时返回 null）。 */
        fun latest(): KernelApi? = latestInstance
    }

    init {
        latestInstance = this
    }

    /** 与 HttpCoreTransport 同款：只服务一个 host，不需要持久化。 */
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
 * 解析 `/api/search` 响应（API.md 2.8）。
 *
 * `seq` / `archived` / `message_count` / `enabled` 在内核是可选字段（omitempty/指针），
 * 缺失或 null 必须保留 null，不能读成 0/false。
 */
internal fun parseSearchResponse(body: String): KernelApi.SearchResponse {
    val o = JSONObject(body)
    fun str(key: String): String = if (!o.has(key) || o.isNull(key)) "" else o.optString(key, "")
    val countsObj = o.optJSONObject("counts")
    val counts = buildMap {
        if (countsObj != null) {
            val keys = countsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                put(k, countsObj.optInt(k, 0))
            }
        }
    }
    val arr = o.optJSONArray("results") ?: org.json.JSONArray()
    val results = (0 until arr.length()).mapNotNull { i ->
        val r = arr.optJSONObject(i) ?: return@mapNotNull null
        val type = if (r.isNull("type")) "" else r.optString("type")
        val id = if (r.isNull("id")) "" else r.optString("id")
        if (type.isBlank() && id.isBlank()) return@mapNotNull null
        fun rs(key: String): String = if (!r.has(key) || r.isNull(key)) "" else r.optString(key, "")
        KernelApi.SearchResultItem(
            type = type,
            id = id,
            title = rs("title"),
            subtitle = rs("subtitle"),
            snippet = rs("snippet"),
            workspace = rs("workspace"),
            workspaceName = rs("workspace_name"),
            sessionId = rs("session_id"),
            seq = if (r.has("seq") && !r.isNull("seq")) r.optInt("seq") else null,
            role = rs("role"),
            origin = rs("origin"),
            archived = if (r.has("archived") && !r.isNull("archived")) r.optBoolean("archived") else null,
            messageCount = if (r.has("message_count") && !r.isNull("message_count")) r.optInt("message_count") else null,
            memoryId = r.optLong("memory_id", 0L),
            skillName = rs("skill_name"),
            scope = rs("scope"),
            enabled = if (r.has("enabled") && !r.isNull("enabled")) r.optBoolean("enabled") else null,
            path = rs("path"),
            fullPath = rs("full_path"),
            updatedAt = rs("updated_at"),
            score = r.optInt("score", 0),
        )
    }
    return KernelApi.SearchResponse(
        ok = o.optBoolean("ok", true),
        query = str("query"),
        total = o.optInt("total", results.size),
        truncated = o.optBoolean("truncated", false),
        counts = counts,
        results = results,
        error = str("error"),
    )
}

/** 解析 `/api/builtin-plugins` 单条 JSON（抽出以便 JVM 单测直接覆盖 P-031 三态语义）。 */
internal fun parseBuiltinPluginInfo(o: JSONObject): BuiltinPluginInfo? {
    val id = o.optString("id").ifEmpty { o.optString("name") }
    if (id.isEmpty()) return null
    return BuiltinPluginInfo(
        id = id,
        name = o.optString("name").ifEmpty { id },
        purpose = o.optString("purpose"),
        whenToUse = o.optString("when_to_use"),
        enabled = o.optBoolean("enabled", false),
        // triggers 是数组，旧内核不下发（null）→ 空列表；缺失 ≠ 否定（同 P-031 的三态语义）
        triggers = o.optJSONArray("triggers")?.let { a ->
            (0 until a.length()).mapNotNull { k -> a.optString(k).takeIf { it.isNotBlank() } }
        } ?: emptyList(),
        // allow_modify 遵循 P-031 三态语义：只有服务端显式下发布尔值才解析，否则为 null。
        allowModify = if (o.has("allow_modify") && !o.isNull("allow_modify")) {
            o.optBoolean("allow_modify", false)
        } else {
            null
        },
    )
}

/**
 * 解析 `/api/diff` 的响应体（抽出便于 JVM 单测直接覆盖内核契约）。
 *
 * 内核契约（API.md 2.5）：`{path, step?, existed?, diff, added?, removed?, compare?, note?}`。
 * 注意**没有 output 字段** —— 历史工具卡的「输出」内核从不提供，别去读它。
 */
internal fun parseToolReplay(o: JSONObject): KernelApi.ToolReplay {
    val diff = o.optString("diff").takeIf { it.isNotEmpty() && it != "null" }
    return KernelApi.ToolReplay(
        path = o.optString("path"),
        diff = diff,
        added = o.optInt("added", 0),
        removed = o.optInt("removed", 0),
        compare = o.optString("compare"),
        note = o.optString("note"),
    )
}

/** 解析 `/api/cost` 的 summary 段。 */
internal fun parseCostSummary(o: JSONObject): KernelApi.CostSummary = KernelApi.CostSummary(
    inputTokens = o.optLong("input_tokens", 0L),
    cachedTokens = o.optLong("cached_tokens", 0L),
    cacheCreationTokens = o.optLong("cache_creation_tokens", 0L),
    outputTokens = o.optLong("output_tokens", 0L),
    totalTokens = o.optLong("total_tokens", 0L),
    requests = o.optLong("requests", 0L),
    cacheHitPercent = o.optDouble("cache_hit_percent", 0.0),
)

/**
 * 解析 `/api/config` 的 `thinking` 规格（纯函数，可 JVM 单测）。
 *
 * 内核 steps 元素是 `{value,label}` 对象（也兼容纯字符串）；旧实现直接 optString
 * 会把整个对象序列化成键值文本，档位值永远对不上。
 */
internal fun parseThinkingSpec(body: String): KernelApi.ThinkingSpec {
    val th = JSONObject(body).optJSONObject("thinking") ?: JSONObject()
    val stepsArr = th.optJSONArray("steps")
    val steps = if (stepsArr == null) emptyList() else (0 until stepsArr.length()).mapNotNull { i ->
        val obj = stepsArr.optJSONObject(i)
        val v = if (obj != null) obj.optString("value") else stepsArr.optString(i)
        v.trim().takeIf { it.isNotEmpty() }
    }
    val range = th.optJSONObject("range")
    return KernelApi.ThinkingSpec(
        mode = th.optString("mode").trim(),
        steps = steps,
        default = th.optString("default").trim(),
        min = range?.optInt("min", 0) ?: 0,
        max = range?.optInt("max", 0) ?: 0,
        step = th.optInt("step", 1).takeIf { it > 0 } ?: 1,
    )
}

/**
 * 选出本轮真正生效的思考档位原值（纯函数）。
 *
 * @phone 回合默认关闭思考：用户从未手动切过档位时用 `disable`（内核会转成显式
 * `reasoning_effort:"none"` / `thinking.type:"disabled"`，避免 DeepSeek V4 这类
 * 默认 high 的模型在每次定位、点按前都生成思维链）；用户手动切过档位则完全尊重所选。
 */
internal fun effectiveThinkingWire(selectedWire: String, selectedByUser: Boolean, phoneTurn: Boolean): String =
    if (phoneTurn && !selectedByUser) "disable" else selectedWire

/**
 * 把界面档位原值解析成上行 `thinking` 字段（纯函数）。
 *
 * 关闭思考必须让内核收到明确的关闭值，不能落成「不下发」（不下发 = 交给上游默认，
 * DeepSeek V4 这类模型默认开启思考且强度 high，等于没关）。内核 `ThinkingSpec.NormalizeThinking`
 * 会把 steps 模式的 `disable` 规整成 `reasoning_effort: "none"`、range 模式规整成
 * `thinking: {"type":"disabled"}`（见内核 `pkg/llm/thinking.go`）。
 *
 * - 规格缺失（旧内核/尚未拉到）时直接按档位原值下发；
 * - `mode=none`（当前模型不支持思考）不下发；
 * - `mode=range`（Anthropic）原值直传：关闭档 `disable` 由内核转成显式 disabled，
 *   低/中/高/超高/最高 由内核按旧枚举映射为 budget_tokens；
 * - `mode=steps`：关闭档优先取规格里可用的 `disable`/`none`，两者都不可用时仍下发
 *   `disable` 由内核按默认档处理；其余档位只下发当前模型规格里真实存在的值，避免误关。
 */
internal fun resolveThinkingWire(selectedWire: String, spec: KernelApi.ThinkingSpec?): String {
    val wire = selectedWire.trim().lowercase()
    if (wire.isEmpty()) return ""
    if (spec == null) return wire
    return when (spec.mode.lowercase()) {
        "none" -> ""
        "range" -> wire
        "steps" -> {
            if (wire == "disable") {
                when {
                    "disable" in spec.steps -> "disable"
                    "none" in spec.steps -> "none"
                    else -> "disable"
                }
            } else if (spec.steps.isEmpty() || wire in spec.steps) {
                wire
            } else {
                ""
            }
        }
        else -> wire
    }
}

/** 解析 `/api/cost` 的 models 数组（按模型聚合）。 */
internal fun parseCostModels(arr: org.json.JSONArray): List<KernelApi.CostModel> =
    (0 until arr.length()).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        val id = o.optString("model_id")
        if (id.isBlank()) {
            null
        } else {
            KernelApi.CostModel(
                modelId = id,
                inputTokens = o.optLong("input_tokens", 0L),
                cachedTokens = o.optLong("cached_tokens", 0L),
                cacheCreationTokens = o.optLong("cache_creation_tokens", 0L),
                outputTokens = o.optLong("output_tokens", 0L),
                totalTokens = o.optLong("total_tokens", 0L),
                requests = o.optLong("requests", 0L),
                cacheHitPercent = o.optDouble("cache_hit_percent", 0.0),
            )
        }
    }