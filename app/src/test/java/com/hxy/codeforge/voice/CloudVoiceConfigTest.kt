package com.hxy.codeforge.voice

import com.hxy.codeforge.ui.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 云端语音转写配置实时生效与参数规范化单元测试。 */
class CloudVoiceConfigTest {

    @Test
    fun `normalizes api key and bearer prefix`() {
        assertEquals("sk-test-123", normalizeCloudSttApiKey("  sk-test-123 \n"))
        assertEquals("sk-test-456", normalizeCloudSttApiKey("Bearer sk-test-456"))
        assertEquals("sk-test-789", normalizeCloudSttApiKey("bearer   sk-test-789  "))
        assertEquals("", normalizeCloudSttApiKey("   "))
    }

    @Test
    fun `strips zero width and quote artifacts from api key`() {
        assertEquals("sk-abc123", normalizeCloudSttApiKey("\u200Bsk-abc\u200B123\uFEFF"))
        assertEquals("sk-quoted", normalizeCloudSttApiKey("  \"sk-quoted\"  "))
        assertEquals("sk-x", normalizeCloudSttApiKey("Bearer \u200Bsk-x"))
        assertEquals("sk-inner", normalizeCloudSttApiKey("sk- in ner"))
    }

    @Test
    fun `normalizes transcription endpoint without duplicate path`() {
        assertEquals(
            "${AppSettings.STT_CLOUD_DEFAULT_BASE_URL}/audio/transcriptions",
            buildCloudSttTranscriptionUrl(""),
        )
        assertEquals(
            "https://api.example.com/v1/audio/transcriptions",
            buildCloudSttTranscriptionUrl("https://api.example.com/v1/"),
        )
        assertEquals(
            "https://api.example.com/v1/audio/transcriptions",
            buildCloudSttTranscriptionUrl("https://api.example.com/v1/audio/transcriptions/"),
        )
    }

    @Test
    fun `saveSttCloudConfig updates live observable settings immediately`() {
        AppSettings.saveSttCloudConfig(
            enabled = true,
            apiKey = "  sk-live-key  ",
            baseUrl = "  ",
            model = "  ",
            clean = false,
        )

        assertTrue(AppSettings.isCloudSttReady())
        assertTrue(AppSettings.sttCloudEnabled.value)
        assertEquals("sk-live-key", AppSettings.sttCloudApiKey.value)
        assertEquals(AppSettings.STT_CLOUD_DEFAULT_BASE_URL, AppSettings.sttCloudBaseUrl.value)
        assertEquals(AppSettings.STT_CLOUD_DEFAULT_MODEL, AppSettings.sttCloudModel.value)
        assertFalse(AppSettings.sttCloudClean.value)

        AppSettings.saveSttCloudConfig(
            enabled = false,
            apiKey = "",
            baseUrl = "https://custom.stt/v1",
            model = "whisper-1",
            clean = true,
        )
        assertFalse(AppSettings.isCloudSttReady())
        assertEquals("https://custom.stt/v1", AppSettings.sttCloudBaseUrl.value)
        assertEquals("whisper-1", AppSettings.sttCloudModel.value)
        assertTrue(AppSettings.sttCloudClean.value)
    }
}
