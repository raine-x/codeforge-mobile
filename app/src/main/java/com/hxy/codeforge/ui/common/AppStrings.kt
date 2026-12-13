package com.hxy.codeforge.ui.common

import com.hxy.codeforge.ui.settings.AppSettings

/** 支持的应用界面语言（仅影响壳侧 UI 展示，不改动模型能力提示词与内核协议）。 */
enum class UiLanguage(
    val code: String,
    val displayName: String,
    val nativeSubtitle: String,
) {
    ZH_CN("zh-CN", "中文（简体）", "简体中文界面"),
    EN("en", "English", "English interface"),
    JA("ja", "日本語", "日本語インターフェース"),
    KO("ko", "한국어", "한국어 인터페이스"),
    ;

    companion object {
        fun fromCode(raw: String?, fallback: UiLanguage = ZH_CN): UiLanguage =
            entries.firstOrNull { it.code.equals(raw?.trim(), ignoreCase = true) } ?: fallback

        /** 将系统默认语言映射到支持的界面语言；非中/日/韩统一回落为 English。 */
        fun resolveSystemLanguage(
            locale: java.util.Locale = java.util.Locale.getDefault(),
        ): UiLanguage = when (locale.language.lowercase(java.util.Locale.ROOT)) {
            "zh" -> ZH_CN
            "ja" -> JA
            "ko" -> KO
            else -> EN
        }
    }
}

/** 单条中文 UI 文案对应的英文、日文、韩文翻译。 */
data class TrEntry(
    val en: String,
    val ja: String,
    val ko: String,
)

/**
 * 纯 Kotlin 界面多语言解析器。
 *
 * 读取 [AppSettings.language] 状态：界面层读取时会自动订阅 Compose 重组，
 * 切换语言后无需重建 Activity 即可实时刷新全部界面文案。
 */
object AppStrings {

    internal val translations: Map<String, TrEntry> by lazy {
        HashMap<String, TrEntry>(1200).apply {
            buildCoreTranslations(this)
            buildChatTranslations(this)
            buildSettingsTranslations(this)
            buildPhoneAndFileTranslations(this)
        }
    }

    fun tr(zh: String, lang: UiLanguage = AppSettings.language.value): String {
        if (lang == UiLanguage.ZH_CN) return zh
        val entry = translations[zh] ?: return zh
        return when (lang) {
            UiLanguage.ZH_CN -> zh
            UiLanguage.EN -> entry.en
            UiLanguage.JA -> entry.ja
            UiLanguage.KO -> entry.ko
        }
    }

    fun trf(zhTemplate: String, vararg args: Any?): String =
        formatIndexed(tr(zhTemplate, AppSettings.language.value), args)

    fun trf(lang: UiLanguage, zhTemplate: String, vararg args: Any?): String =
        formatIndexed(tr(zhTemplate, lang), args)

    private val PLACEHOLDER_REGEX = Regex("\\{(\\d+)\\}")

    internal fun formatIndexed(template: String, args: Array<out Any?>): String {
        if (args.isEmpty() || !template.contains('{')) return template
        return PLACEHOLDER_REGEX.replace(template) { m ->
            val idx = m.groupValues[1].toIntOrNull()
            if (idx != null && idx in args.indices) {
                args[idx]?.toString().orEmpty()
            } else {
                m.value
            }
        }
    }
}

internal fun tr(zh: String): String = AppStrings.tr(zh)

internal fun trf(zhTemplate: String, vararg args: Any?): String =
    AppStrings.trf(zhTemplate, *args)
