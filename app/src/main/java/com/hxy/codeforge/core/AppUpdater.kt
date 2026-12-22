package com.hxy.codeforge.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * 远端更新清单（对齐 Gitee Update Hub `codeforge-app/latest.json` 协议）。
 */
data class UpdateManifest(
    val appId: String,
    val appName: String,
    val platform: String,
    val versionCode: Int,
    val versionName: String,
    val sizeBytes: Long,
    val sha256: String,
    val downloadUrl: String,
    val changelog: String,
    val updatedAt: String,
)

data class UpdateCheckResult(
    val manifest: UpdateManifest,
    val hasUpdate: Boolean,
    val source: String,
)

/**
 * 对接 Gitee Update Hub 的版本检查、APK 下载校验与系统安装拉起工具（纯 core 层，不依赖 Compose）。
 */
object AppUpdater {
    const val APP_SLUG = "codeforge-app"
    const val MANIFEST_URL = "https://gitee.com/cola_estarhy/update/raw/master/$APP_SLUG/latest.json"
    const val OPENAPI_FALLBACK_URL =
        "https://gitee.com/api/v5/repos/cola_estarhy/update/contents/$APP_SLUG/latest.json"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    suspend fun check(
        currentVersionCode: Int,
        currentVersionName: String,
        rawUrl: String = MANIFEST_URL,
        fallbackUrl: String = OPENAPI_FALLBACK_URL,
    ): Result<UpdateCheckResult> = withContext(Dispatchers.IO) {
        runCatching {
            val (manifest, source) = fetchManifest(rawUrl, fallbackUrl)
            UpdateCheckResult(
                manifest = manifest,
                hasUpdate = isNewer(manifest, currentVersionCode, currentVersionName),
                source = source,
            )
        }
    }

    private fun fetchManifest(rawUrl: String, fallbackUrl: String): Pair<UpdateManifest, String> {
        val rawErr = try {
            val req = Request.Builder()
                .url(rawUrl)
                .header("Cache-Control", "no-cache")
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.startsWith("text/html")) error("响应为 HTML 页面，非更新清单")
                val body = resp.body?.string().orEmpty()
                return Pair(parseManifest(body), "raw")
            }
        } catch (t: Throwable) {
            t
        }

        val req = Request.Builder()
            .url(fallbackUrl)
            .header("Cache-Control", "no-cache")
            .header("Accept", "application/json")
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.startsWith("text/html")) error("响应为 HTML 页面")
                val body = resp.body?.string().orEmpty()
                return Pair(decodeOpenApiManifest(body), "openapi")
            }
        } catch (fbErr: Throwable) {
            throw IllegalStateException("主源(${rawErr.message})；备用源(${fbErr.message})", fbErr)
        }
    }

    /**
     * 下载 APK 至 `cacheDir/updates/` 并校验大小与 SHA-256（小写十六进制）。
     */
    suspend fun downloadApk(
        context: Context,
        manifest: UpdateManifest,
        onProgress: (Float) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            updatesDir.listFiles()?.forEach { old -> if (old.isFile) old.delete() }
            val safeVer = manifest.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "latest" }
            val target = File(updatesDir, "codeforge-$safeVer.apk")

            val req = Request.Builder()
                .url(manifest.downloadUrl)
                .header("Cache-Control", "no-cache")
                .build()
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            var usedBlobFallback = false

            client.newCall(req).execute().use { resp ->
                if (resp.code == 403) {
                    val giteeRef = parseGiteeRawUrl(manifest.downloadUrl)
                    if (giteeRef != null) {
                        usedBlobFallback = true
                    } else {
                        error("下载失败：HTTP 403")
                    }
                } else {
                    if (!resp.isSuccessful) error("下载失败：HTTP ${resp.code}")
                    val ct = resp.header("Content-Type").orEmpty().lowercase()
                    if (ct.startsWith("text/html")) error("下载链接返回了 HTML 页面，请稍后重试或用浏览器打开")
                    val body = resp.body ?: error("响应体为空")
                    val expectedTotal = when {
                        manifest.sizeBytes > 0L -> manifest.sizeBytes
                        body.contentLength() > 0L -> body.contentLength()
                        else -> -1L
                    }
                    val buf = ByteArray(32 * 1024)
                    body.byteStream().use { input ->
                        FileOutputStream(target).use { output ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                digest.update(buf, 0, n)
                                written += n
                                if (expectedTotal > 0L) {
                                    onProgress((written.toFloat() / expectedTotal.toFloat()).coerceIn(0f, 1f))
                                }
                            }
                        }
                    }
                }
            }

            if (usedBlobFallback) {
                // Gitee 对匿名 /raw/ 超过 10 MiB 的单文件返回 403；改走官方 OpenAPI v5 git/blobs/{sha} 流式解码落盘。
                val giteeRef = parseGiteeRawUrl(manifest.downloadUrl) ?: error("下载失败：HTTP 403")
                written = downloadViaGiteeBlobApi(giteeRef, target, digest, manifest.sizeBytes, onProgress)
            }

            if (manifest.sizeBytes > 0L && written != manifest.sizeBytes) {
                target.delete()
                error("文件大小校验失败（期望 ${manifest.sizeBytes} 字节，实得 $written 字节）")
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            val wantSha = manifest.sha256.trim().lowercase()
            if (wantSha.isNotEmpty() && actualSha != wantSha) {
                target.delete()
                error("SHA-256 校验失败，已丢弃损坏文件")
            }
            onProgress(1f)
            target
        }
    }

    internal data class GiteeRawRef(
        val owner: String,
        val repo: String,
        val branch: String,
        val dirPath: String,
        val fileName: String,
    )

    internal fun parseGiteeRawUrl(url: String): GiteeRawRef? {
        val m = Regex("""^https?://gitee\.com/([^/]+)/([^/]+)/raw/([^/]+)/(.+)$""").matchEntire(url.trim())
            ?: return null
        val fullPath = m.groupValues[4].substringBefore('?').trim('/')
        if (fullPath.isEmpty()) return null
        val slash = fullPath.lastIndexOf('/')
        val dirPath = if (slash >= 0) fullPath.substring(0, slash) else ""
        val fileName = if (slash >= 0) fullPath.substring(slash + 1) else fullPath
        if (fileName.isEmpty()) return null
        return GiteeRawRef(
            owner = m.groupValues[1],
            repo = m.groupValues[2],
            branch = m.groupValues[3],
            dirPath = dirPath,
            fileName = fileName,
        )
    }

    internal fun extractBlobShaFromDirListing(rawJson: String, fileName: String): String {
        val arr = JSONArray(rawJson.trim())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("name") == fileName) {
                val sha = item.optString("sha").trim()
                if (sha.isNotEmpty()) return sha
            }
        }
        error("Gitee 目录清单未找到目标文件：$fileName")
    }

    private fun downloadViaGiteeBlobApi(
        ref: GiteeRawRef,
        target: File,
        digest: MessageDigest,
        expectedSize: Long,
        onProgress: (Float) -> Unit,
    ): Long {
        val dirSegment = if (ref.dirPath.isEmpty()) "" else "/${ref.dirPath}"
        val dirUrl = "https://gitee.com/api/v5/repos/${ref.owner}/${ref.repo}/contents$dirSegment?ref=${ref.branch}"
        val dirReq = Request.Builder()
            .url(dirUrl)
            .header("Cache-Control", "no-cache")
            .header("Accept", "application/json")
            .build()
        val blobSha = client.newCall(dirReq).execute().use { resp ->
            if (!resp.isSuccessful) error("Gitee 目录查询失败：HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            extractBlobShaFromDirListing(body, ref.fileName)
        }

        val blobUrl = "https://gitee.com/api/v5/repos/${ref.owner}/${ref.repo}/git/blobs/$blobSha"
        val blobReq = Request.Builder()
            .url(blobUrl)
            .header("Cache-Control", "no-cache")
            .header("Accept", "application/json")
            .build()
        return client.newCall(blobReq).execute().use { resp ->
            if (!resp.isSuccessful) error("Gitee Blob 下载失败：HTTP ${resp.code}")
            val body = resp.body ?: error("Gitee Blob 响应体为空")
            body.byteStream().use { input ->
                FileOutputStream(target).use { output ->
                    decodeJsonBase64ContentToStream(
                        input = BufferedInputStream(input, 32 * 1024),
                        output = output,
                        digest = digest,
                        expectedBytes = expectedSize,
                        onProgress = onProgress,
                    )
                }
            }
        }
    }

    /**
     * 流式解析 Gitee `git/blobs/{sha}` JSON 中的 `"content":"<base64>"` 字段并边解码边落盘，
     * 避免把几十 MB 的 Base64 字符串整块读进堆内存导致 OOM。
     */
    internal fun decodeJsonBase64ContentToStream(
        input: InputStream,
        output: OutputStream,
        digest: MessageDigest,
        expectedBytes: Long,
        onProgress: (Float) -> Unit,
    ): Long {
        val keyBytes = "\"content\"".toByteArray(Charsets.US_ASCII)
        var matched = 0
        var foundKey = false
        while (true) {
            val b = input.read()
            if (b == -1) break
            if (b == keyBytes[matched].toInt()) {
                matched++
                if (matched == keyBytes.size) {
                    foundKey = true
                    break
                }
            } else {
                matched = if (b == keyBytes[0].toInt()) 1 else 0
            }
        }
        if (!foundKey) error("Gitee Blob 响应缺少 content 字段")

        // 跳过冒号与空白直到值字符串的起始双引号
        var sawColon = false
        var started = false
        while (true) {
            val b = input.read()
            if (b == -1) break
            when (b) {
                ':'.code -> sawColon = true
                '"'.code -> if (sawColon) {
                    started = true
                    break
                }
            }
        }
        if (!started) error("Gitee Blob content 字段格式无效")

        val decoder = Base64.getDecoder()
        val b64Chunk = ByteArray(16 * 1024) // 必须为 4 的倍数
        var chunkLen = 0
        var written = 0L

        fun flushChunk(finalFlush: Boolean) {
            val usable = if (finalFlush) chunkLen else (chunkLen / 4) * 4
            if (usable <= 0) return
            val decoded = decoder.decode(b64Chunk.copyOf(usable))
            output.write(decoded)
            digest.update(decoded)
            written += decoded.size
            if (expectedBytes > 0L) {
                onProgress((written.toFloat() / expectedBytes.toFloat()).coerceIn(0f, 1f))
            }
            val rem = chunkLen - usable
            if (rem > 0) {
                System.arraycopy(b64Chunk, usable, b64Chunk, 0, rem)
            }
            chunkLen = rem
        }

        while (true) {
            val b = input.read()
            if (b == -1 || b == '"'.code) break
            if (b == '\\'.code) {
                // JSON 字符串里的转义（如 \n、\r、\/）：只保留 Base64 字符 `/`
                val esc = input.read()
                if (esc == -1) break
                if (esc == '/'.code) {
                    b64Chunk[chunkLen++] = '/'.code.toByte()
                    if (chunkLen == b64Chunk.size) flushChunk(false)
                }
                continue
            }
            if ((b in 'A'.code..'Z'.code) ||
                (b in 'a'.code..'z'.code) ||
                (b in '0'.code..'9'.code) ||
                b == '+'.code || b == '/'.code || b == '='.code
            ) {
                b64Chunk[chunkLen++] = b.toByte()
                if (chunkLen == b64Chunk.size) flushChunk(false)
            }
        }
        flushChunk(true)
        return written
    }

    /** Android 8+ 是否已授予“安装未知应用”权限。 */
    fun canRequestPackageInstalls(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    fun installApk(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    internal fun parseManifest(rawJson: String): UpdateManifest {
        val obj = JSONObject(rawJson)
        val versionName = obj.optString("versionName").trim()
        require(versionName.isNotEmpty()) { "清单缺少 versionName" }
        val downloadUrl = obj.optString("downloadUrl").trim()
        require(downloadUrl.isNotEmpty()) { "清单缺少 downloadUrl" }
        return UpdateManifest(
            appId = obj.optString("appId").trim(),
            appName = obj.optString("appName").trim(),
            platform = obj.optString("platform").trim(),
            versionCode = obj.optInt("versionCode", 0),
            versionName = versionName,
            sizeBytes = obj.optLong("sizeBytes", 0L),
            sha256 = obj.optString("sha256").trim().lowercase(),
            downloadUrl = downloadUrl,
            changelog = obj.optString("changelog").trim(),
            updatedAt = obj.optString("updatedAt").trim(),
        )
    }

    internal fun decodeOpenApiManifest(rawJson: String): UpdateManifest {
        val trimmed = rawJson.trim()
        // Gitee v5 Contents API 在路径不存在时返回 HTTP 200 与空数组 `[]`，而非 404。
        if (trimmed == "[]" || trimmed.startsWith("[")) {
            error("远端尚未发布更新清单（HTTP 404）")
        }
        val env = JSONObject(trimmed)
        val encoding = env.optString("encoding").trim().lowercase()
        require(encoding == "base64") { "不支持的编码: $encoding" }
        val clean = env.optString("content").replace(Regex("\\s+"), "")
        val decoded = String(Base64.getDecoder().decode(clean), Charsets.UTF_8)
        return parseManifest(decoded)
    }

    internal fun isNewer(remote: UpdateManifest, localVersionCode: Int, localVersionName: String): Boolean {
        if (remote.versionCode > 0 && localVersionCode > 0) {
            return remote.versionCode > localVersionCode
        }
        return compareSemVer(remote.versionName, localVersionName) > 0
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
