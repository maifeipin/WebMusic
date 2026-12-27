package com.maifeipin.webmusic.ui.video

import com.maifeipin.webmusic.core.network.MediaArtworkLookupItemDto

/**
 * 作品剧照/海报映射会话级缓存（纯 Kotlin 可测）：
 * - 命中记录（hits）保留至会话结束；
 * - 未命中记录（misses）缓存 5 分钟（支持后台新匹配入库后自动重试补图）；
 * - 显式手动刷新（forceRetryMisses = true）立即重试未命中项而不重复请求已命中项；
 * - 通过 sessionVersion 严格隔离跨会话回调，避免旧请求异常或取消时误清新会话状态。
 */
class ArtworkLookupCache(
    private val missTtlMs: Long = DEFAULT_MISS_TTL_MS,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val DEFAULT_MISS_TTL_MS = 5L * 60L * 1000L
    }

    var sessionVersion: Long = 0L
        private set

    private val hits = HashMap<Int, MediaArtworkLookupItemDto>()
    private val missedAtMs = HashMap<Int, Long>()
    private val inFlight = HashSet<Int>()

    @Synchronized
    fun snapshotHits(): Map<Int, MediaArtworkLookupItemDto> = hits.toMap()

    @Synchronized
    fun beginLookup(
        ids: Collection<Int>,
        maxBatchSize: Int = 120,
        forceRetryMisses: Boolean = false
    ): Pair<Long, List<Int>> {
        val now = clock()
        val toFetch = ids.asSequence()
            .filter { it > 0 }
            .distinct()
            .filter { id ->
                if (id in hits || id in inFlight) return@filter false
                if (forceRetryMisses) return@filter true
                val missedAt = missedAtMs[id] ?: return@filter true
                (now - missedAt) >= missTtlMs
            }
            .take(maxBatchSize)
            .toList()
        if (toFetch.isNotEmpty()) {
            inFlight.addAll(toFetch)
        }
        return sessionVersion to toFetch
    }

    @Synchronized
    fun completeSuccess(
        version: Long,
        requestedIds: Collection<Int>,
        items: Collection<MediaArtworkLookupItemDto>
    ): Map<Int, MediaArtworkLookupItemDto>? {
        if (version != sessionVersion) return null
        val now = clock()
        inFlight.removeAll(requestedIds.toSet())
        val foundIds = HashSet<Int>()
        for (item in items) {
            if (item.mediaFileId > 0) {
                hits[item.mediaFileId] = item
                missedAtMs.remove(item.mediaFileId)
                foundIds.add(item.mediaFileId)
            }
        }
        for (id in requestedIds) {
            if (id !in foundIds && id !in hits) {
                missedAtMs[id] = now
            }
        }
        return hits.toMap()
    }

    @Synchronized
    fun completeFailureOrCancel(version: Long, requestedIds: Collection<Int>) {
        if (version != sessionVersion) return
        inFlight.removeAll(requestedIds.toSet())
    }

    @Synchronized
    fun clearAndAdvanceSession(): Long {
        sessionVersion++
        hits.clear()
        missedAtMs.clear()
        inFlight.clear()
        return sessionVersion
    }
}
