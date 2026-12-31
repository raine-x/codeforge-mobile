package com.hxy.codeforge.phone

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

/**
 * 黑名单与目标应用范围检查。
 *
 * 保留 `blocked(context, pkg)` 原有签名以兼容已有测试与旧调用方，
 * 同时提供读取集合、反查应用名以及保护本应用窗口的辅助方法。
 *
 * L0 元数据缓存（不缓存控件树）：
 * - 黑名单集合：TTL [APP_META_CACHE_TTL_MS]，且由 [invalidateBlockedCache] 在设置写入时立即失效；
 * - 应用名称：同 TTL（安装包名称几乎不变）。
 * 避免每次遍历控件树 / 每次分发工具都反复读 SharedPreferences 与 PackageManager。
 */
internal object PhoneScope {

    private val labelCache = ConcurrentHashMap<String, Pair<String, Long>>()

    @Volatile
    private var blockedCache: Set<String>? = null

    @Volatile
    private var blockedCachedAtMs: Long = 0L

    /** 黑名单被修改后立即失效（由 PhoneControlPrefs 的写入入口调用）。 */
    fun invalidateBlockedCache() {
        blockedCache = null
    }

    fun blocked(context: Context, pkg: String): Boolean {
        if (pkg.isBlank()) return false
        return pkg in blockedPackages(context)
    }

    fun blockedPackages(context: Context): Set<String> {
        val now = System.currentTimeMillis()
        val cached = blockedCache
        if (cached != null && isCacheFresh(blockedCachedAtMs, now, APP_META_CACHE_TTL_MS)) return cached
        val fresh = runCatching {
            context.getSharedPreferences("phone_controls", Context.MODE_PRIVATE)
                .getStringSet("excluded_packages", emptySet()).orEmpty().toSet()
        }.getOrDefault(emptySet())
        blockedCache = fresh
        blockedCachedAtMs = now
        return fresh
    }

    fun appLabel(context: Context, pkg: String): String {
        if (pkg.isBlank()) return ""
        val now = System.currentTimeMillis()
        labelCache[pkg]?.let { (label, at) ->
            if (isCacheFresh(at, now, APP_META_CACHE_TTL_MS)) return label
        }
        val label = runCatching {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info).toString()
        }.getOrDefault(pkg)
        labelCache[pkg] = label to now
        return label
    }
}
