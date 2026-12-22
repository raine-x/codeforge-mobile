package com.hxy.codeforge.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class AppUpdaterTest {

    @Test
    fun parseAndCompareVersionCodeFirst() {
        val raw = JSONObject().apply {
            put("appId", "com.hxy.codeforge")
            put("appName", "CodeForge")
            put("platform", "android")
            put("versionCode", 7)
            put("versionName", "2.0.4")
            put("sizeBytes", 123456L)
            put("sha256", "ABCDEF")
            put("downloadUrl", "https://gitee.com/cola_estarhy/update/raw/master/codeforge-app/app-release.apk")
            put("changelog", "精简设置并支持检查更新")
        }.toString()

        val manifest = AppUpdater.parseManifest(raw)
        assertEquals("2.0.4", manifest.versionName)
        assertEquals("abcdef", manifest.sha256)
        assertTrue(AppUpdater.isNewer(manifest, 6, "2.0.3"))
        assertFalse(AppUpdater.isNewer(manifest, 7, "2.0.3"))
    }

    @Test
    fun decodeOpenApiBase64Fallback() {
        val inner = JSONObject().apply {
            put("versionName", "2.1.0")
            put("downloadUrl", "https://example.invalid/app.apk")
        }.toString()
        val encoded = Base64.getEncoder().encodeToString(inner.toByteArray(Charsets.UTF_8))
        val wrapped = JSONObject().apply {
            put("encoding", "base64")
            put("content", "$encoded\n")
        }.toString()

        val manifest = AppUpdater.decodeOpenApiManifest(wrapped)
        assertEquals("2.1.0", manifest.versionName)
        assertTrue(AppUpdater.isNewer(manifest, 0, "v2.0.3"))
        assertFalse(AppUpdater.isNewer(manifest, 0, "2.1.0"))
    }

    @Test
    fun compareSemVerVariants() {
        assertEquals(1, AppUpdater.compareSemVer("v2.1.0", "2.0.9"))
        assertEquals(0, AppUpdater.compareSemVer("2.0.3", "v2.0.3-rc1"))
        assertEquals(-1, AppUpdater.compareSemVer("1.9.9", "2.0.0"))
    }

    @Test
    fun decodeOpenApiEmptyArrayReportsMissingManifest() {
        val err = runCatching { AppUpdater.decodeOpenApiManifest("[]") }.exceptionOrNull()
        assertTrue(err != null && err.message.orEmpty().contains("远端尚未发布更新清单"))
    }

    @Test
    fun parseGiteeRawUrlAndDirectoryShaAndStreamDecodeBlob() {
        val ref = AppUpdater.parseGiteeRawUrl(
            "https://gitee.com/cola_estarhy/update/raw/master/codeforge-app/CodeForge-release.apk",
        )
        assertEquals("cola_estarhy", ref?.owner)
        assertEquals("update", ref?.repo)
        assertEquals("master", ref?.branch)
        assertEquals("codeforge-app", ref?.dirPath)
        assertEquals("CodeForge-release.apk", ref?.fileName)
        assertEquals(null, AppUpdater.parseGiteeRawUrl("https://github.com/raine-x/codeforge-mobile/releases/download/v2.0.4/app.apk"))

        val dirJson = """[{"name":"latest.json","sha":"aaa"},{"name":"CodeForge-release.apk","sha":"deadbeef1234"}]"""
        assertEquals("deadbeef1234", AppUpdater.extractBlobShaFromDirListing(dirJson, "CodeForge-release.apk"))

        // 校验跨多块流式 Base64 解码（含 JSON 转义 \n 与 \/）
        val payload = ByteArray(40_000) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val b64 = Base64.getEncoder().encodeToString(payload)
            .chunked(76)
            .joinToString("\\n")
            .replace("/", "\\/")
        val blobJson = """{"sha":"deadbeef","size":${payload.size},"encoding":"base64","content":"$b64"}"""

        val out = java.io.ByteArrayOutputStream()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var lastProgress = 0f
        val written = AppUpdater.decodeJsonBase64ContentToStream(
            input = blobJson.byteInputStream(Charsets.UTF_8),
            output = out,
            digest = digest,
            expectedBytes = payload.size.toLong(),
            onProgress = { p -> lastProgress = p },
        )
        assertEquals(payload.size.toLong(), written)
        assertTrue("Binary payload must match byte-for-byte", payload.contentEquals(out.toByteArray()))
        assertTrue("Progress should reach 1.0", lastProgress >= 0.99f)
        val expectedSha = java.security.MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it) }
        val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
        assertEquals(expectedSha, actualSha)
    }
}
