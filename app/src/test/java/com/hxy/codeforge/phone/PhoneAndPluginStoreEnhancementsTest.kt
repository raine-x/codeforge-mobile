package com.hxy.codeforge.phone

import com.hxy.codeforge.core.PluginStoreClient
import com.hxy.codeforge.model.InstalledPlugin
import com.hxy.codeforge.model.PluginManifest
import com.hxy.codeforge.model.StoreInstallState
import com.hxy.codeforge.model.StorePluginItem
import com.hxy.codeforge.ui.chat.toolLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * 覆盖控件树增强、停滞/弹窗检测、Deep Link、示范录制与远端插件商店核心逻辑（纯 JVM 单测）。
 */
class PhoneAndPluginStoreEnhancementsTest {

    private fun sampleNode(
        ref: String,
        text: String = "",
        desc: String = "",
        resId: String = "",
        clickable: Boolean = false,
        selected: Boolean = false,
    ) = UiNodeSnapshot(
        ref = ref,
        packageName = "com.example.shop",
        className = "TextView",
        text = text,
        contentDesc = desc,
        resourceId = resId,
        left = 100,
        top = 200,
        right = 400,
        bottom = 280,
        clickable = clickable,
        longClickable = false,
        editable = false,
        scrollable = false,
        checkable = false,
        checked = false,
        selected = selected,
        focused = false,
        password = false,
        enabled = true,
        depth = 2,
    )

    @Test
    fun formatCompactNodes_filtersAndFormatsConcisely() {
        val nodes = listOf(
            sampleNode("n1", text = "立即购买", resId = "btn_buy", clickable = true, selected = true),
            sampleNode("n2", text = "商品详情标题", clickable = false),
            sampleNode("n3", desc = "关闭按钮", clickable = true),
        )
        val (allText, allCount) = PhoneToolDispatcher.formatCompactNodes(nodes)
        assertEquals(3, allCount)
        assertTrue(allText.contains("n1 [click,sel] \"立即购买\" id=btn_buy (250,240) [100,200,400,280]"))

        val (onlyClickText, onlyClickCount) = PhoneToolDispatcher.formatCompactNodes(nodes, onlyInteractive = true)
        assertEquals(2, onlyClickCount)
        assertFalse(onlyClickText.contains("商品详情标题"))

        val (kwText, kwCount) = PhoneToolDispatcher.formatCompactNodes(nodes, keyword = "购买")
        assertEquals(1, kwCount)
        assertTrue(kwText.contains("n1"))
    }

    @Test
    fun detectOverlayPopupHint_identifiesSplashAdAndTeenMode() {
        val adSnap = ScreenSnapshot(
            packageName = "com.demo",
            appLabel = "Demo",
            className = "",
            windowId = 1,
            screenWidth = 1080,
            screenHeight = 2400,
            signature = "sig1",
            nodes = listOf(
                sampleNode("n1", text = "品牌广告"),
                sampleNode("n2", text = "跳过 3s", clickable = true),
            ),
        )
        val adHint = PhoneToolDispatcher.detectOverlayPopupHint(adSnap)
        assertNotNull(adHint)
        assertEquals("splash_ad", adHint!!.kind)
        assertEquals("n2", adHint.ref)
        assertTrue(adHint.autoSkippable)

        val teenSnap = adSnap.copy(
            nodes = listOf(
                sampleNode("n1", text = "开启青少年模式保护未成年人"),
                sampleNode("n2", text = "我知道了", clickable = true),
            ),
        )
        val teenHint = PhoneToolDispatcher.detectOverlayPopupHint(teenSnap)
        assertNotNull(teenHint)
        assertEquals("teen_mode_dialog", teenHint!!.kind)
        assertEquals("n2", teenHint.ref)
        assertTrue(teenHint.autoSkippable)

        val cleanSnap = adSnap.copy(nodes = listOf(sampleNode("n1", text = "首页", clickable = true)))
        assertNull(PhoneToolDispatcher.detectOverlayPopupHint(cleanSnap))
    }

    @Test
    fun stagnationDetector_warnsOnRepeatedUnchangedSignature() {
        PhoneToolDispatcher.resetStagnationForTest()
        assertNull(PhoneToolDispatcher.recordAndCheckStagnation("ui_click", "提交", "sig-aaa"))
        val warn = PhoneToolDispatcher.recordAndCheckStagnation("ui_click", "提交", "sig-aaa")
        assertNotNull(warn)
        assertTrue(warn!!.contains("停滞警告"))
        assertNull(PhoneToolDispatcher.recordAndCheckStagnation("ui_click", "提交", "sig-bbb"))
    }

    @Test
    fun deepLinkValidation_blocksUnsafeSchemes() {
        assertTrue(PhoneSystemCapabilities.validateDeepLinkUri("https://example.com").isSuccess)
        assertTrue(PhoneSystemCapabilities.validateDeepLinkUri("amapuri://route/plan/?dname=北京站").isSuccess)
        assertTrue(PhoneSystemCapabilities.validateDeepLinkUri("bilibili://video/BV1xx").isSuccess)
        assertTrue(PhoneSystemCapabilities.validateDeepLinkUri("file:///etc/passwd").isFailure)
        assertTrue(PhoneSystemCapabilities.validateDeepLinkUri("content://com.android.contacts").isFailure)
        assertTrue(PhoneSystemCapabilities.validateDeepLinkUri("javascript:alert(1)").isFailure)
        assertTrue(PhoneSystemCapabilities.validateDeepLinkUri("intent://scan/#Intent").isFailure)
    }

    @Test
    fun macroRecorder_buildsReadableMarkdownAndBatchTemplate() {
        val steps = listOf(
            PhoneMacroRecorder.RecordedStep(1000L, "com.demo.app", "示例App", "open"),
            PhoneMacroRecorder.RecordedStep(2000L, "com.demo.app", "示例App", "click", text = "搜索", resourceId = "search_bar", ratioX = 0.5f, ratioY = 0.08f),
            PhoneMacroRecorder.RecordedStep(3000L, "com.demo.app", "示例App", "input", resourceId = "search_input"),
            PhoneMacroRecorder.RecordedStep(4000L, "com.demo.app", "示例App", "scroll"),
        )
        val md = PhoneMacroRecorder.buildSkillMarkdown("搜索流程", "示例App", "com.demo.app", steps)
        assertTrue(md.contains("## 示范操作步骤（搜索流程）"))
        assertTrue(md.contains("search_bar"))
        assertTrue(md.contains("## 可复放 `ui_batch` 模板"))
        assertTrue(md.contains("\"type\": \"click\""))
        assertTrue(md.contains("<替换为实际输入>"))
    }

    @Test
    fun pluginStoreClient_parsesCatalogOpenApiAndInstallStates() {
        assertEquals(
            "https://gitee.com/api/v5/repos/cola_estarhy/update/contents/codeforge-plugins/index.json?ref=master",
            PluginStoreClient.deriveGiteeOpenApiUrl(PluginStoreClient.DEFAULT_INDEX_URL),
        )
        assertNull(PluginStoreClient.deriveGiteeOpenApiUrl("https://example.com/plugins/index.json"))

        val rawCatalog = """
            {
              "schema": 1,
              "name": "CodeForge 官方插件源",
              "updatedAt": "2026-12-21T14:30:00+08:00",
              "plugins": [
                {
                  "id": "office-pro",
                  "name": "办公文档精排",
                  "version": "1.2.0",
                  "description": "高质量 Word/PPT/Excel/PDF 排版技能",
                  "author": "CodeForge",
                  "category": "效率办公",
                  "type": "skill",
                  "sizeBytes": 4096,
                  "sha256": "abcdef0123456789",
                  "downloadUrl": "https://gitee.com/cola_estarhy/update/raw/master/codeforge-plugins/packages/office-pro-1.2.0.cfplugin",
                  "tags": ["office", "pdf"]
                }
              ]
            }
        """.trimIndent()
        val catalog = PluginStoreClient.parseCatalog(rawCatalog, PluginStoreClient.DEFAULT_INDEX_URL)
        assertEquals("CodeForge 官方插件源", catalog.storeName)
        assertEquals(1, catalog.items.size)
        val item: StorePluginItem = catalog.items.first()
        assertEquals("office-pro", item.id)
        assertEquals("1.2.0", item.version)

        val encoded = Base64.getEncoder().encodeToString(rawCatalog.toByteArray(Charsets.UTF_8))
        val openApiResp = """{"encoding":"base64","content":"$encoded"}"""
        val decoded = PluginStoreClient.decodeOpenApiFileJson(openApiResp)
        assertEquals(1, PluginStoreClient.parseCatalog(decoded, PluginStoreClient.DEFAULT_INDEX_URL).items.size)

        assertEquals(StoreInstallState.NOT_INSTALLED, PluginStoreClient.installState(item, emptyMap()))
        val oldInstalled = InstalledPlugin(
            manifest = PluginManifest(id = "office-pro", name = "办公文档精排", version = "1.0.0", type = "skill"),
        )
        assertEquals(
            StoreInstallState.UPDATE_AVAILABLE,
            PluginStoreClient.installState(item, mapOf("office-pro" to oldInstalled)),
        )
        val sameInstalled = InstalledPlugin(
            manifest = PluginManifest(id = "office-pro", name = "办公文档精排", version = "1.2.0", type = "skill"),
        )
        assertEquals(
            StoreInstallState.INSTALLED,
            PluginStoreClient.installState(item, mapOf("office-pro" to sameInstalled)),
        )
    }

    @Test
    fun registryAndToolLabelsCoverNewGesturesAndDeepLink() {
        val gesture = PhoneToolRegistry.find("ui_gesture")!!
        val gEnum = gesture.schema.getJSONObject("properties").getJSONObject("action").getJSONArray("enum")
        val actions = (0 until gEnum.length()).map { gEnum.getString(it) }
        assertTrue(actions.containsAll(listOf("swipe", "drag", "scroll", "scroll_to", "pinch", "seek")))

        val appManage = PhoneToolRegistry.find("app_manage")!!
        val aEnum = appManage.schema.getJSONObject("properties").getJSONObject("action").getJSONArray("enum")
        val aActions = (0 until aEnum.length()).map { aEnum.getString(it) }
        assertTrue(aActions.contains("open_uri"))

        assertEquals("滚动查找 隐私设置", toolLabel("ui_gesture", """{"action":"scroll_to","target_text":"隐私设置"}"""))
        assertEquals("双指缩放", toolLabel("ui_gesture", """{"action":"pinch","scale":1.5}"""))
        assertEquals("拖动滑块", toolLabel("ui_gesture", """{"action":"seek","percent":60}"""))
        assertEquals("通过链接直达应用", toolLabel("app_manage", """{"action":"open_uri","uri":"amapuri://..."}"""))
    }
}
