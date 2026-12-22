package com.hxy.codeforge.phone

import com.hxy.codeforge.ui.cleanStagedDisplayName
import com.hxy.codeforge.ui.chat.toolLabel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖三项原生能力增强的核心纯 JVM 逻辑：
 * 1. 入站批量分享文件名还原（cleanStagedDisplayName）；
 * 2. 安装包提取与打开应用的自动调用策略及工具 schema / 展示标签；
 * 3. 系统设置修改的逐次用户确认规则（alwaysRequired）与休眠时长解析。
 */
class PhoneNativeEnhancementsTest {

    @Test
    fun cleanStagedDisplayName_stripsOutboxTimestampPrefix() {
        assertEquals("report.pdf", cleanStagedDisplayName("1797820082412_report.pdf"))
        assertEquals("my_file_2026.zip", cleanStagedDisplayName("1234567890_my_file_2026.zip"))
        assertEquals("plain.apk", cleanStagedDisplayName("plain.apk"))
        assertEquals("123_short.txt", cleanStagedDisplayName("123_short.txt"))
    }

    @Test
    fun registryIncludesExtractApkAndExpandedSystemSettings() {
        val appManage = PhoneToolRegistry.find("app_manage")!!
        val appActions = appManage.schema
            .getJSONObject("properties")
            .getJSONObject("action")
            .getJSONArray("enum")
        val actionList = (0 until appActions.length()).map { appActions.getString(it) }
        assertTrue(actionList.contains("extract_apk"))
        assertTrue(actionList.contains("launch"))
        assertTrue(appManage.schema.getJSONObject("properties").has("include_splits"))

        val sysSetting = PhoneToolRegistry.find("system_setting")!!
        val settingsEnum = sysSetting.schema
            .getJSONObject("properties")
            .getJSONObject("setting")
            .getJSONArray("enum")
        val settingList = (0 until settingsEnum.length()).map { settingsEnum.getString(it) }
        listOf("brightness", "volume", "rotation", "dnd", "screen_timeout", "wifi", "bluetooth", "hotspot", "location", "nfc", "airplane", "battery_saver")
            .forEach { expected ->
                assertTrue("missing setting: $expected", settingList.contains(expected))
            }
    }

    @Test
    fun systemSettingsConfirmationIsAlwaysRequiredEvenIfMapHasFalse() {
        assertTrue(PhoneConfirmRule.SYSTEM_SETTINGS.defaultEnabled)
        assertTrue(PhoneConfirmRule.SYSTEM_SETTINGS.alwaysRequired)
        val cfg = PhoneControlConfig(
            confirmations = mapOf(PhoneConfirmRule.SYSTEM_SETTINGS to false),
        )
        assertTrue(cfg.isConfirmationRequired(PhoneConfirmRule.SYSTEM_SETTINGS))
    }

    @Test
    fun directAutoNativeCallsAllowAppOpenExtractApkAndSystemSettingOnly() {
        assertTrue(PhoneToolDispatcher.isDirectAutoNativeCall("app_manage", JSONObject().put("action", "launch")))
        assertTrue(PhoneToolDispatcher.isDirectAutoNativeCall("app_manage", JSONObject().put("action", "switch")))
        assertTrue(PhoneToolDispatcher.isDirectAutoNativeCall("app_manage", JSONObject().put("action", "extract_apk")))
        assertTrue(PhoneToolDispatcher.isDirectAutoNativeCall("app_manage", JSONObject().put("action", "list")))
        assertFalse(PhoneToolDispatcher.isDirectAutoNativeCall("app_manage", JSONObject().put("action", "close")))
        assertTrue(PhoneToolDispatcher.isDirectAutoNativeCall("system_setting", JSONObject().put("setting", "brightness").put("action", "set")))
        assertFalse(PhoneToolDispatcher.isDirectAutoNativeCall("ui_click", JSONObject()))
        assertFalse(PhoneToolDispatcher.isDirectAutoNativeCall("screen_observe", JSONObject()))
    }

    @Test
    fun phoneIntentRegexCoversApkExtractionAppOpenAndSystemSettings() {
        assertTrue(PhoneTaskController.isPhoneControlLikelyNeeded("把微信安装包提取到工作区"))
        assertTrue(PhoneTaskController.isPhoneControlLikelyNeeded("帮我导出系统设置的 apk"))
        assertTrue(PhoneTaskController.isPhoneControlLikelyNeeded("打开高德地图"))
        assertTrue(PhoneTaskController.isPhoneControlLikelyNeeded("把屏幕亮度调到 60%"))
        assertTrue(PhoneTaskController.isPhoneControlLikelyNeeded("把休眠时长改成 120 秒"))
        assertTrue(PhoneTaskController.isPhoneControlLikelyNeeded("打开省电模式"))
        assertFalse(PhoneTaskController.isPhoneControlLikelyNeeded("帮我写一个快速排序算法"))
    }

    @Test
    fun parseTimeoutSecondsHandlesMultipleUnits() {
        assertEquals(30, PhoneSystemCapabilities.parseTimeoutSeconds("30"))
        assertEquals(60, PhoneSystemCapabilities.parseTimeoutSeconds("60s"))
        assertEquals(120, PhoneSystemCapabilities.parseTimeoutSeconds("2m"))
        assertEquals(300, PhoneSystemCapabilities.parseTimeoutSeconds("5min"))
        assertEquals(180, PhoneSystemCapabilities.parseTimeoutSeconds("3分钟"))
        assertEquals(45, PhoneSystemCapabilities.parseTimeoutSeconds("45秒"))
        assertEquals(60, PhoneSystemCapabilities.parseTimeoutSeconds("60000"))
        assertEquals(30, PhoneSystemCapabilities.parseTimeoutSeconds("30000ms"))
    }

    @Test
    fun sanitizeApkBaseNameProducesSafeFilename() {
        assertEquals(
            "微信_com.tencent.mm_v8.0.50",
            PhoneSystemCapabilities.sanitizeApkBaseName("微信/com.tencent.mm:v8.0.50"),
        )
        assertEquals("extracted_app", PhoneSystemCapabilities.sanitizeApkBaseName("   ...///   "))
    }

    @Test
    fun toolLabelsCoverExtractApkAndNewSystemSettings() {
        assertEquals(
            "提取安装包 微信",
            toolLabel("app_manage", """{"action":"extract_apk","app_name":"微信"}"""),
        )
        assertEquals(
            "提取应用安装包",
            toolLabel("app_manage", """{"action":"extract_apk"}"""),
        )
        assertEquals(
            "调整休眠时长",
            toolLabel("system_setting", """{"setting":"screen_timeout","action":"set","value":"60"}"""),
        )
        assertEquals(
            "调整NFC",
            toolLabel("system_setting", """{"setting":"nfc","action":"set"}"""),
        )
        assertEquals(
            "调整飞行模式",
            toolLabel("system_setting", """{"setting":"airplane","action":"set"}"""),
        )
        assertEquals(
            "调整省电模式",
            toolLabel("system_setting", """{"setting":"battery_saver","action":"set"}"""),
        )
    }
}
