package com.maifeipin.webmusic.ui.video

import com.maifeipin.webmusic.core.network.MediaArtworkLookupItemDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkLookupCacheTest {

    @Test
    fun hitsPersistForSession_missesExpireAfterFiveMinutes_andForceRetryRefreshesMissesOnly() {
        var nowMs = 1_000_000L
        val cache = ArtworkLookupCache(missTtlMs = 300_000L, clock = { nowMs })

        val (v0, initialBatch) = cache.beginLookup(listOf(101, 102, 102, -5))
        assertEquals(0L, v0)
        assertEquals(listOf(101, 102), initialBatch)

        // 并发期间重复请求不会重复入队
        val (_, dupBatch) = cache.beginLookup(listOf(101, 102, 103))
        assertEquals(listOf(103), dupBatch)

        val item101 = MediaArtworkLookupItemDto(
            mediaFileId = 101,
            workId = 33,
            workTitle = "黑镜",
            backdropUrl = "/api/video-works/artwork/proxy?url=bm.jpg"
        )
        val updated = cache.completeSuccess(v0, initialBatch, listOf(item101))
        assertEquals(item101, updated?.get(101))

        // 102 为未命中，4 分钟内不重试；101 已命中永不重试
        nowMs += 240_000L
        assertTrue(cache.beginLookup(listOf(101, 102)).second.isEmpty())

        // 手动刷新立即重试未命中项 102，但跳过已命中项 101
        val (_, forced) = cache.beginLookup(listOf(101, 102), forceRetryMisses = true)
        assertEquals(listOf(102), forced)
        cache.completeSuccess(v0, forced, emptyList())

        // 超过 5 分钟 TTL 后自然重试未命中项 102
        nowMs += 300_001L
        val (_, expiredRetry) = cache.beginLookup(listOf(101, 102))
        assertEquals(listOf(102), expiredRetry)
    }

    @Test
    fun staleSessionCompletionAndFailureCannotMutateOrClearNewSession() {
        val cache = ArtworkLookupCache()
        val (oldVer, oldIds) = cache.beginLookup(listOf(10, 20))

        // 切换账号/登出，会话版本递增
        val newVer = cache.clearAndAdvanceSession()
        assertEquals(oldVer + 1L, newVer)

        val (_, newIds) = cache.beginLookup(listOf(10))
        assertEquals(listOf(10), newIds)

        // 旧会话异常/成功回调不得清除新会话 in-flight 状态，也不得污染新会话 hits
        cache.completeFailureOrCancel(oldVer, oldIds)
        assertTrue(cache.beginLookup(listOf(10)).second.isEmpty())

        val staleHit = MediaArtworkLookupItemDto(mediaFileId = 10, workId = 1, workTitle = "Old")
        assertNull(cache.completeSuccess(oldVer, oldIds, listOf(staleHit)))
        assertTrue(cache.snapshotHits().isEmpty())
    }
}
