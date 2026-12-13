package com.hxy.codeforge.ui

import com.hxy.codeforge.core.EnvKit
import com.hxy.codeforge.model.PermissionMode
import com.hxy.codeforge.phone.PhoneAppSkillSource
import com.hxy.codeforge.phone.PhoneArtifactType
import com.hxy.codeforge.phone.PhoneCapability
import com.hxy.codeforge.phone.PhoneClickDelayPreset
import com.hxy.codeforge.phone.PhoneConfirmRule
import com.hxy.codeforge.phone.PhoneTaskStatus
import com.hxy.codeforge.ui.chat.ThinkingLevel
import com.hxy.codeforge.ui.common.AppStrings
import com.hxy.codeforge.ui.common.UiLanguage
import com.hxy.codeforge.ui.settings.AppSettings
import com.hxy.codeforge.ui.settings.RotationSensitivity
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 界面多语言词典与系统默认语言解析单测：
 * - 验证四档语言代码解析、系统语言自动映射与索引占位符格式化；
 * - 扫描 `ui/` 下全部 `tr(...)` / `trf(...)` 调用及枚举展示文案，确保词典零遗漏且占位符完全一致。
 */
class AppI18nTest {

    @Test
    fun `language code resolution supports all four UI languages with fallback`() {
        assertEquals(UiLanguage.ZH_CN, UiLanguage.fromCode("zh-CN"))
        assertEquals(UiLanguage.EN, UiLanguage.fromCode("en"))
        assertEquals(UiLanguage.JA, UiLanguage.fromCode("JA"))
        assertEquals(UiLanguage.KO, UiLanguage.fromCode("ko"))
        assertEquals(UiLanguage.ZH_CN, UiLanguage.fromCode("unknown"))
        assertEquals(UiLanguage.EN, UiLanguage.fromCode("unknown", fallback = UiLanguage.EN))
    }

    @Test
    fun `initial system locale resolves zh ja ko and falls back to English`() {
        assertEquals(UiLanguage.ZH_CN, UiLanguage.resolveSystemLanguage(Locale.SIMPLIFIED_CHINESE))
        assertEquals(UiLanguage.ZH_CN, UiLanguage.resolveSystemLanguage(Locale.TRADITIONAL_CHINESE))
        assertEquals(UiLanguage.JA, UiLanguage.resolveSystemLanguage(Locale.JAPAN))
        assertEquals(UiLanguage.KO, UiLanguage.resolveSystemLanguage(Locale.KOREA))
        assertEquals(UiLanguage.EN, UiLanguage.resolveSystemLanguage(Locale.US))
        assertEquals(UiLanguage.EN, UiLanguage.resolveSystemLanguage(Locale.FRANCE))
        assertEquals(UiLanguage.EN, UiLanguage.resolveSystemLanguage(Locale.GERMAN))
    }

    @Test
    fun `uninitialized AppSettings keeps ZH_CN for deterministic JVM tests`() {
        assertEquals(UiLanguage.ZH_CN, AppSettings.language.value)
    }

    @Test
    fun `indexed placeholder formatting supports multi-arg and reordered templates`() {
        assertEquals("向 down 滑动", AppStrings.trf(UiLanguage.ZH_CN, "向 {0} {1}", "down", AppStrings.tr("滑动", UiLanguage.ZH_CN)))
        assertEquals("Swipe down", AppStrings.trf(UiLanguage.EN, "向 {0} {1}", "down", AppStrings.tr("滑动", UiLanguage.EN)))
        assertEquals("downへスワイプ", AppStrings.trf(UiLanguage.JA, "向 {0} {1}", "down", AppStrings.tr("滑动", UiLanguage.JA)))
        assertEquals("down 스와이프", AppStrings.trf(UiLanguage.KO, "向 {0} {1}", "down", AppStrings.tr("滑动", UiLanguage.KO)))
    }

    @Test
    fun `every dictionary entry has non-blank translations and matching placeholders`() {
        val placeholderRe = Regex("\\{(\\d+)\\}")
        val hanRe = Regex("[\\u4e00-\\u9fff]")
        val table = AppStrings.translations
        assertTrue("词典条目不应为空", table.isNotEmpty())
        table.forEach { (zh, entry) ->
            assertTrue("EN 为空：$zh", entry.en.isNotBlank())
            assertTrue("JA 为空：$zh", entry.ja.isNotBlank())
            assertTrue("KO 为空：$zh", entry.ko.isNotBlank())
            assertFalse("EN 存在未翻译汉字：$zh -> ${entry.en}", hanRe.containsMatchIn(entry.en))
            assertFalse("KO 存在未翻译汉字：$zh -> ${entry.ko}", hanRe.containsMatchIn(entry.ko))
            val expected = placeholderRe.findAll(zh).map { it.groupValues[1] }.sorted().toList()
            listOf("en" to entry.en, "ja" to entry.ja, "ko" to entry.ko).forEach { (lang, text) ->
                val actual = placeholderRe.findAll(text).map { it.groupValues[1] }.sorted().toList()
                assertEquals("占位符不一致 [$lang] $zh -> $text", expected, actual)
            }
        }
    }

    @Test
    fun `all static tr and trf calls in ui sources exist in dictionary`() {
        val uiRoot = locateUiRoot()
        val callKeys = linkedSetOf<String>()
        uiRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && !it.name.startsWith("AppTranslations") && it.name != "AppStrings.kt" }
            .forEach { file ->
                val src = file.readText()
                var i = 0
                val n = src.length
                while (i < n) {
                    if (src.startsWith("//", i)) {
                        val nl = src.indexOf('\n', i)
                        i = if (nl == -1) n else nl + 1
                        continue
                    }
                    if (src.startsWith("/*", i)) {
                        var depth = 1
                        i += 2
                        while (i < n && depth > 0) {
                            when {
                                src.startsWith("/*", i) -> { depth++; i += 2 }
                                src.startsWith("*/", i) -> { depth--; i += 2 }
                                else -> i++
                            }
                        }
                        continue
                    }
                    if (src.startsWith("\"\"\"", i)) {
                        val end = src.indexOf("\"\"\"", i + 3)
                        i = if (end == -1) n else end + 3
                        continue
                    }
                    val matchLen = when {
                        src.startsWith("trf(\"", i) && (i == 0 || !src[i - 1].isLetterOrDigit() && src[i - 1] != '_' && src[i - 1] != '.') -> 4
                        src.startsWith("tr(\"", i) && (i == 0 || !src[i - 1].isLetterOrDigit() && src[i - 1] != '_' && src[i - 1] != '.') -> 3
                        else -> 0
                    }
                    if (matchLen > 0) {
                        var j = i + matchLen + 1
                        val sb = StringBuilder()
                        while (j < n && src[j] != '"') {
                            if (src[j] == '\\' && j + 1 < n) {
                                when (val esc = src[j + 1]) {
                                    'n' -> sb.append('\n')
                                    't' -> sb.append('\t')
                                    '\\' -> sb.append('\\')
                                    '"' -> sb.append('"')
                                    '$' -> sb.append('$')
                                    else -> { sb.append('\\'); sb.append(esc) }
                                }
                                j += 2
                            } else {
                                sb.append(src[j])
                                j++
                            }
                        }
                        callKeys += sb.toString()
                        i = j + 1
                    } else {
                        i++
                    }
                }
            }

        assertTrue("应扫描到大量 UI 词条", callKeys.size > 900)
        val missing = callKeys.filter { it !in AppStrings.translations }
        assertTrue("存在缺失翻译的词条 (${missing.size}): ${missing.take(20)}", missing.isEmpty())
    }

    @Test
    fun `all enum display labels rendered via tr exist in dictionary`() {
        val labels = buildList {
            PermissionMode.entries.forEach { add(it.label) }
            ThinkingLevel.entries.forEach { add(it.label); it.badge?.let(::add) }
            RotationSensitivity.entries.forEach { add(it.label) }
            PhoneCapability.entries.forEach { add(it.label); add(it.summary) }
            PhoneConfirmRule.entries.forEach { add(it.label); add(it.summary) }
            PhoneClickDelayPreset.entries.forEach { add(it.label) }
            PhoneTaskStatus.entries.forEach { add(it.label) }
            PhoneArtifactType.entries.forEach { add(it.label) }
            PhoneAppSkillSource.entries.forEach { add(it.label) }
            EnvKit.packages.filter { it.label.any { ch -> ch in '\u4e00'..'\u9fff' } }.forEach { add(it.label) }
        }
        val missing = labels.filter { it !in AppStrings.translations }
        assertTrue("存在缺失翻译的枚举标签: $missing", missing.isEmpty())
    }

    private fun locateUiRoot(): File {
        val candidates = listOf(
            File("src/main/java/com/hxy/codeforge/ui"),
            File("app/src/main/java/com/hxy/codeforge/ui"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("找不到 ui 源码目录：${candidates.joinToString()}")
    }
}
