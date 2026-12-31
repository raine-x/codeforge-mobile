package com.hxy.codeforge.phone

/** 控件树快照短缓存有效期：覆盖「发送前预抓 → 模型首 token → 首个 screen_observe」往返；真正失效靠事件/动作代次。 */
internal const val TREE_CACHE_TTL_MS = 2500L

/** 应用元数据（应用名 / 黑名单集合 / 可启动应用索引）缓存有效期：这些数据变化很慢。 */
internal const val APP_META_CACHE_TTL_MS = 5 * 60_000L

/**
 * L1 控件树快照缓存命中判定（纯函数）：
 * 调用方允许缓存、缓存存在、代次一致（期间没有无障碍事件或本服务动作）、未超时、
 * 且缓存采集时的节点上限不小于本次请求（保证本次请求的 maxNodes 语义不被放大）。
 */
internal fun canUseCachedTree(
    allowed: Boolean,
    hasCache: Boolean,
    cacheGeneration: Long,
    currentGeneration: Long,
    ageMs: Long,
    maxNodes: Int,
    cachedMaxNodes: Int,
    ttlMs: Long = TREE_CACHE_TTL_MS,
): Boolean = allowed && hasCache && cacheGeneration == currentGeneration &&
    ageMs in 0..ttlMs && cachedMaxNodes >= maxNodes

/** 简单 TTL 是否有效（纯函数）：storedAtMs <= 0 视为从未写入。 */
internal fun isCacheFresh(storedAtMs: Long, nowMs: Long, ttlMs: Long): Boolean =
    storedAtMs > 0L && nowMs >= storedAtMs && nowMs - storedAtMs <= ttlMs
