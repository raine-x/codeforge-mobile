package com.hxy.codeforge.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 控件树缓存策略与元数据 TTL 的纯函数单测（零设备）。 */
class PhoneCachePolicyTest {

    @Test
    fun `控件树缓存命中条件`() {
        // 同代次、未超时、上限足够、允许缓存 → 命中
        assertTrue(canUseCachedTree(true, true, 3L, 3L, 200L, 120, 120))
        assertTrue(canUseCachedTree(true, true, 3L, 3L, TREE_CACHE_TTL_MS, 60, 120))
        // 代次变化（无障碍事件 / 本服务动作）→ 不命中
        assertFalse(canUseCachedTree(true, true, 3L, 4L, 100L, 120, 120))
        // 超时 → 不命中
        assertFalse(canUseCachedTree(true, true, 3L, 3L, TREE_CACHE_TTL_MS + 1, 120, 120))
        // 本次请求上限大于缓存采集上限 → 不命中（避免把被截断的快照当全量）
        assertFalse(canUseCachedTree(true, true, 3L, 3L, 100L, 140, 120))
        // 调用方显式绕过缓存（等待变化 / 等稳定 / 滚动查找）或无缓存 → 不命中
        assertFalse(canUseCachedTree(false, true, 3L, 3L, 100L, 120, 120))
        assertFalse(canUseCachedTree(true, false, 3L, 3L, 100L, 120, 120))
        // 时钟回拨（age 为负）→ 不命中
        assertFalse(canUseCachedTree(true, true, 3L, 3L, -1L, 120, 120))
    }

    @Test
    fun `元数据 TTL 判定`() {
        assertTrue(isCacheFresh(1000L, 1000L, 60_000L))
        assertTrue(isCacheFresh(1000L, 61_000L, 60_000L))
        assertFalse(isCacheFresh(1000L, 61_001L, 60_000L))
        assertFalse(isCacheFresh(0L, 1000L, 60_000L))
        assertFalse(isCacheFresh(2000L, 1000L, 60_000L))
    }

    @Test
    fun `缓存年龄默认值表示新鲜快照`() {
        val snap = ScreenSnapshot(
            packageName = "com.example.app",
            appLabel = "示例",
            className = "MainActivity",
            windowId = 1,
            screenWidth = 1080,
            screenHeight = 2400,
            signature = "sig",
            nodes = emptyList(),
        )
        assertEquals(-1L, snap.cachedAgeMs)
        assertEquals(300L, snap.copy(cachedAgeMs = 300L).cachedAgeMs)
    }
}
