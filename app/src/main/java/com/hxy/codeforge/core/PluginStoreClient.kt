package com.hxy.codeforge.core

import android.content.Context
import com.hxy.codeforge.model.InstalledPlugin
import com.hxy.codeforge.model.PluginStoreCatalog
import com.hxy.codeforge.model.StoreInstallState
import com.hxy.codeforge.model.StorePluginItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 远端插件商店客户端（纯 core 层，不依赖 Compose）：
 * - 拉取静态 `index.json` 目录（默认对接 Gitee `codeforge-plugins/`，自动支持 OpenAPI v5 兜底与自定义源 URL）；
 * - 按体积上限（8 MiB）与 SHA-256 校验流式下载 `.cfplugin` 至 `filesDir/plugins/incoming/`；
 * - 交由既有 [PluginInstaller.inspectStagedPackage] 执行权限审阅与原子安装。
 */
object PluginStoreClient {

    const val DEFAULT_INDEX_URL =
        "https://gitee.com/cola_estarhy/update/raw/master/codeforge-plugins/index.json"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    /** 推导 Gitee `/raw/<branch>/<path>` 对应的 OpenAPI v5 Contents 备用地址；非 Gitee 地址返回 null。 */
    internal fun deriveGiteeOpenApiUrl(rawUrl: String): String? {
        val m = Regex("""^https?://gitee\.com/([^/]+)/([^/]+)/raw/([^/]+)/(.+)$""")
            .matchEntire(rawUrl.trim())
            ?: return null
        val owner = m.groupValues[1]
        val repo = m.groupValues[2]
        val branch = m.groupValues[3]
        val path = m.groupValues[4].substringBefore('?').trim('/')
        if (path.isEmpty()) return null
        return "https://gitee.com/api/v5/repos/$owner/$repo/contents/$path?ref=$branch"
    }

    suspend fun fetchCatalog(customUrl: String = ""): Result<PluginStoreCatalog> = withContext(Dispatchers.IO) {
        runCatching {
            val targetUrl = customUrl.trim().ifBlank { DEFAULT_INDEX_URL }
            require(targetUrl.startsWith("http://", ignoreCase = true) || targetUrl.startsWith("https://", ignoreCase = true)) {
                "商店源地址必须以 http:// 或 https:// 开头"
            }
            val rawErr = try {
                val req = Request.Builder()
                    .url(targetUrl)
                    .header("Cache-Control", "no-cache")
                    .header("Accept", "application/json")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    val ct = resp.header("Content-Type").orEmpty().lowercase()
                    if (ct.startsWith("text/html")) error("返回了 HTML 页面，非商店索引 JSON")
                    val body = resp.body?.string().orEmpty()
                    return@runCatching parseCatalog(body, targetUrl)
                }
            } catch (t: Throwable) {
                t
            }

            val fallbackUrl = deriveGiteeOpenApiUrl(targetUrl) ?: throw rawErr
            val fbReq = Request.Builder()
                .url(fallbackUrl)
                .header("Cache-Control", "no-cache")
                .header("Accept", "application/json")
                .build()
            try {
                client.newCall(fbReq).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    val body = resp.body?.string().orEmpty()
                    val decoded = decodeOpenApiFileJson(body)
                    parseCatalog(decoded, targetUrl)
                }
            } catch (fbErr: Throwable) {
                throw IllegalStateException("主源(${rawErr.message})；备用源(${fbErr.message})", fbErr)
            }
        }
    }

    /**
     * 下载远端 `.cfplugin` 包至 `filesDir/plugins/incoming/<uuid>.cfplugin`，强制校验 8 MiB 上限与 SHA-256。
     */
    suspend fun downloadToIncoming(
        context: Context,
        item: StorePluginItem,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val url = item.downloadUrl.trim()
            require(url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
                "插件下载地址无效"
            }
            val incomingDir = File(File(context.filesDir, "plugins"), "incoming").apply { mkdirs() }
            val dest = File(incomingDir, "${UUID.randomUUID()}.cfplugin")

            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var written = 0L
                val req = Request.Builder()
                    .url(url)
                    .header("Cache-Control", "no-cache")
                    .build()
                var needOpenApiFallback = false
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 403 && deriveGiteeOpenApiUrl(url) != null) {
                        needOpenApiFallback = true
                    } else {
                        if (!resp.isSuccessful) error("下载失败：HTTP ${resp.code}")
                        val ct = resp.header("Content-Type").orEmpty().lowercase()
                        if (ct.startsWith("text/html")) error("下载链接返回了 HTML 页面")
                        val body = resp.body ?: error("响应体为空")
                        val buf = ByteArray(16 * 1024)
                        body.byteStream().use { input ->
                            FileOutputStream(dest).use { output ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    written += n
                                    if (written > PluginInstaller.MAX_ARCHIVE_BYTES) {
                                        error("插件包超过 8 MiB 安全上限")
                                    }
                                    output.write(buf, 0, n)
                                    digest.update(buf, 0, n)
                                }
                            }
                        }
                    }
                }

                if (needOpenApiFallback) {
                    val fbUrl = deriveGiteeOpenApiUrl(url) ?: error("下载失败：HTTP 403")
                    val fbReq = Request.Builder()
                        .url(fbUrl)
                        .header("Cache-Control", "no-cache")
                        .header("Accept", "application/json")
                        .build()
                    client.newCall(fbReq).execute().use { resp ->
                        if (!resp.isSuccessful) error("备用下载失败：HTTP ${resp.code}")
                        val env = JSONObject(resp.body?.string().orEmpty())
                        val cleanB64 = env.optString("content").replace(Regex("\\s+"), "")
                        val bytes = Base64.getDecoder().decode(cleanB64)
                        if (bytes.size.toLong() > PluginInstaller.MAX_ARCHIVE_BYTES) {
                            error("插件包超过 8 MiB 安全上限")
                        }
                        FileOutputStream(dest).use { it.write(bytes) }
                        digest.update(bytes)
                        written = bytes.size.toLong()
                    }
                }

                if (written <= 0L) error("下载的插件包为空")
                if (item.sizeBytes > 0L && written != item.sizeBytes) {
                    error("文件大小校验失败（期望 ${item.sizeBytes} 字节，实得 $written 字节）")
                }
                val wantSha = item.sha256.trim().lowercase()
                if (wantSha.isNotEmpty()) {
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (actualSha != wantSha) {
                        error("SHA-256 校验失败，已丢弃损坏或被篡改的插件包")
                    }
                }
                dest
            } catch (t: Throwable) {
                runCatching { dest.delete() }
                throw t
            }
        }
    }

    internal fun decodeOpenApiFileJson(rawJson: String): String {
        val trimmed = rawJson.trim()
        if (trimmed == "[]" || trimmed.startsWith("[")) {
            error("远端插件商店索引尚未发布（HTTP 404）")
        }
        val env = JSONObject(trimmed)
        val encoding = env.optString("encoding").trim().lowercase()
        require(encoding == "base64") { "不支持的编码: $encoding" }
        val clean = env.optString("content").replace(Regex("\\s+"), "")
        return String(Base64.getDecoder().decode(clean), Charsets.UTF_8)
    }

    internal fun parseCatalog(rawJson: String, sourceUrl: String): PluginStoreCatalog {
        val root = JSONObject(rawJson.trim())
        val storeName = root.optString("name").trim().ifBlank { "CodeForge 官方插件源" }
        val updatedAt = root.optString("updatedAt").trim()
        val arr = root.optJSONArray("plugins") ?: error("商店索引缺少 plugins 数组")
        val items = buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                val name = o.optString("name").trim()
                val version = o.optString("version").trim()
                val downloadUrl = o.optString("downloadUrl").trim()
                if (id.isEmpty() || name.isEmpty() || version.isEmpty() || downloadUrl.isEmpty()) continue
                val tagsArr = o.optJSONArray("tags")
                val tags = buildList {
                    if (tagsArr != null) {
                        for (j in 0 until tagsArr.length()) {
                            val t = tagsArr.optString(j).trim()
                            if (t.isNotEmpty()) add(t)
                        }
                    }
                }
                add(
                    StorePluginItem(
                        id = id,
                        name = name,
                        version = version,
                        description = o.optString("description").trim(),
                        author = o.optString("author").trim(),
                        category = o.optString("category").trim().ifBlank { "general" },
                        type = o.optString("type").trim().ifBlank { "skill" },
                        sizeBytes = o.optLong("sizeBytes", 0L),
                        sha256 = o.optString("sha256").trim().lowercase(),
                        downloadUrl = downloadUrl,
                        tags = tags,
                        homepage = o.optString("homepage").trim(),
                        updatedAt = o.optString("updatedAt").trim(),
                    ),
                )
            }
        }
        return PluginStoreCatalog(
            storeName = storeName,
            sourceUrl = sourceUrl,
            updatedAt = updatedAt,
            items = items,
        )
    }

    internal fun installState(item: StorePluginItem, installedById: Map<String, InstalledPlugin>): StoreInstallState {
        val existing = installedById[item.id] ?: return StoreInstallState.NOT_INSTALLED
        return if (compareSemVer(item.version, existing.manifest.version) > 0) {
            StoreInstallState.UPDATE_AVAILABLE
        } else {
            StoreInstallState.INSTALLED
        }
    }

    internal fun compareSemVer(a: String, b: String): Int {
        val pa = parseSemVer(a)
        val pb = parseSemVer(b)
        for (i in 0 until 3) {
            if (pa[i] != pb[i]) return pa[i].compareTo(pb[i])
        }
        return 0
    }

    private fun parseSemVer(raw: String): IntArray {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V").substringBefore('-').substringBefore('+')
        val parts = cleaned.split('.')
        val out = IntArray(3)
        for (i in 0 until minOf(3, parts.size)) {
            out[i] = parts[i].trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
        }
        return out
    }
}
