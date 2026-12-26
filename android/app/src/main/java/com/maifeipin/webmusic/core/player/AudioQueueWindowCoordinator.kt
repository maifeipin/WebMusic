package com.maifeipin.webmusic.core.player

import com.maifeipin.webmusic.core.network.MediaFileDto

/**
 * 窗口化音频队列只读状态快照（供服务日志与 UI 展示总曲目与当前窗口区间）。
 */
data class AudioQueueWindowSnapshot(
    val isActive: Boolean = false,
    val totalCount: Int = 0,
    val windowStart: Int = 0,
    val windowEnd: Int = 0,
    val hasMoreHead: Boolean = false,
    val hasMoreTail: Boolean = false
)

/**
 * 轻量级 ID 索引**有限滑动窗口**音频播放队列协调器（阶段 2.2）：
 * - 完整有序曲目序列仅以 `List<Int>` 持有，避免十万级 DTO/MediaItem 内存峰值；
 * - 初始注入活跃窗口（默认 80 首），接近头/尾边界按 `chunkSize`（默认 50 首）双向扩展；
 * - 超过 `maxWindowSize`（默认 240 首）时自动从对端淘汰远端条目，保证 ExoPlayer 活跃 MediaItem 恒定有界；
 * - 严格维护不变量：`player.mediaItemCount == windowEnd - windowStart`，且弱网失败绝不推进边界、不永久跳过曲目。
 */
class AudioQueueWindowCoordinator(
    val initialWindowSize: Int = DEFAULT_INITIAL_WINDOW_SIZE,
    val chunkSize: Int = DEFAULT_CHUNK_SIZE,
    val leadingPadding: Int = DEFAULT_LEADING_PADDING,
    val prefetchThreshold: Int = DEFAULT_PREFETCH_THRESHOLD,
    val maxWindowSize: Int = DEFAULT_MAX_WINDOW_SIZE
) {
    companion object {
        const val DEFAULT_INITIAL_WINDOW_SIZE = 80
        const val DEFAULT_CHUNK_SIZE = 50
        const val DEFAULT_LEADING_PADDING = 15
        const val DEFAULT_PREFETCH_THRESHOLD = 15
        const val DEFAULT_MAX_WINDOW_SIZE = 240
    }

    enum class Direction {
        HEAD,
        TAIL
    }

    data class InitialWindowPlan(
        val sessionVersion: Long,
        val windowStart: Int,
        val windowEnd: Int,
        val windowIds: List<Int>,
        val localStartIndex: Int,
        val totalCount: Int
    )

    data class ExpansionPlan(
        val sessionVersion: Long,
        val direction: Direction,
        val rangeStart: Int,
        val rangeEnd: Int,
        val ids: List<Int>
    )

    data class CommitOutcome(
        val accepted: Boolean,
        val evictDirection: Direction? = null,
        val evictCount: Int = 0
    )

    var sessionVersion: Long = 0L
        private set

    private val mutableAllIds = mutableListOf<Int>()
    val allIds: List<Int>
        get() = mutableAllIds

    var windowStart: Int = 0
        private set
    var windowEnd: Int = 0
        private set

    private var inFlightDirection: Direction? = null
    private val metadataCache = LinkedHashMap<Int, MediaFileDto>(256, 0.75f, true)

    val isActive: Boolean
        get() = mutableAllIds.isNotEmpty()

    val hasMoreTail: Boolean
        get() = windowEnd < mutableAllIds.size

    val hasMoreHead: Boolean
        get() = windowStart > 0

    val totalCount: Int
        get() = mutableAllIds.size

    val activeWindowSize: Int
        get() = (windowEnd - windowStart).coerceAtLeast(0)

    fun snapshot(): AudioQueueWindowSnapshot = AudioQueueWindowSnapshot(
        isActive = isActive,
        totalCount = totalCount,
        windowStart = windowStart,
        windowEnd = windowEnd,
        hasMoreHead = hasMoreHead,
        hasMoreTail = hasMoreTail
    )

    fun reset(): Long {
        sessionVersion++
        mutableAllIds.clear()
        windowStart = 0
        windowEnd = 0
        inFlightDirection = null
        metadataCache.clear()
        return sessionVersion
    }

    /**
     * 使用完整有序 ID 列表初始化窗口计划，并预填充已加载页面的曲目元数据缓存，避免重复请求。
     */
    fun startSession(
        orderedIds: List<Int>,
        startSongId: Int? = null,
        seedSongs: List<MediaFileDto> = emptyList()
    ): InitialWindowPlan? {
        val uniqueIds = orderedIds.distinct()
        if (uniqueIds.isEmpty()) {
            reset()
            return null
        }

        val version = ++sessionVersion
        mutableAllIds.clear()
        mutableAllIds.addAll(uniqueIds)
        inFlightDirection = null
        metadataCache.clear()
        seedSongs.forEach { putMetadata(it) }

        val startGlobalIndex = startSongId?.let { id ->
            mutableAllIds.indexOf(id).takeIf { it >= 0 }
        } ?: 0

        val start = (startGlobalIndex - leadingPadding).coerceAtLeast(0)
        val boundedInitial = minOf(initialWindowSize, maxWindowSize)
        val end = (start + boundedInitial).coerceAtMost(mutableAllIds.size)
        windowStart = start
        windowEnd = end

        return InitialWindowPlan(
            sessionVersion = version,
            windowStart = start,
            windowEnd = end,
            windowIds = mutableAllIds.subList(start, end).toList(),
            localStartIndex = startGlobalIndex - start,
            totalCount = mutableAllIds.size
        )
    }

    /**
     * 初始窗口水化完成后对齐真实可播音频 ID（移除已删除/视频条目），确保 `windowEnd - windowStart == validIds.size`。
     */
    fun finalizeInitialWindow(plan: InitialWindowPlan, validIds: List<Int>): Boolean {
        if (plan.sessionVersion != sessionVersion) return false
        val validSet = validIds.toHashSet()
        val removedCount = removeInvalidIdsInRange(plan.windowStart, plan.windowEnd, validSet)
        windowEnd = (plan.windowEnd - removedCount).coerceIn(windowStart, mutableAllIds.size)
        return true
    }

    fun getCachedMetadata(id: Int): MediaFileDto? = metadataCache[id]

    fun putMetadata(song: MediaFileDto) {
        metadataCache[song.id] = song
        val cacheLimit = maxOf(600, maxWindowSize * 2)
        if (metadataCache.size > cacheLimit) {
            val oldest = metadataCache.keys.firstOrNull()
            if (oldest != null) metadataCache.remove(oldest)
        }
    }

    fun missingMetadataIds(ids: List<Int>): List<Int> =
        ids.filter { !metadataCache.containsKey(it) }

    /**
     * 结合本地缓存与按需批量拉取结果，严格按输入顺序输出可播放音频曲目。
     */
    fun resolveOrderedSongs(ids: List<Int>, fetched: List<MediaFileDto> = emptyList()): List<MediaFileDto> {
        fetched.forEach { putMetadata(it) }
        return ids.mapNotNull { id -> metadataCache[id]?.takeIf { !it.isVideo() } }
    }

    /**
     * 当播放器切歌时评估是否需要向尾部追加或向头部预加载下一批曲目。
     * 返回非空 [ExpansionPlan] 时会标记在途，完成后须调用 [commitExpansion] 或 [failExpansion]。
     */
    fun planExpansionIfNeeded(
        currentPlayerIndex: Int,
        currentPlayerItemCount: Int
    ): ExpansionPlan? {
        if (mutableAllIds.isEmpty() || currentPlayerItemCount <= 0 || inFlightDirection != null) return null

        val distanceToTail = (currentPlayerItemCount - 1) - currentPlayerIndex
        if (hasMoreTail && distanceToTail <= prefetchThreshold) {
            val nextEnd = (windowEnd + chunkSize).coerceAtMost(mutableAllIds.size)
            val ids = mutableAllIds.subList(windowEnd, nextEnd).toList()
            inFlightDirection = Direction.TAIL
            return ExpansionPlan(
                sessionVersion = sessionVersion,
                direction = Direction.TAIL,
                rangeStart = windowEnd,
                rangeEnd = nextEnd,
                ids = ids
            )
        }

        if (hasMoreHead && currentPlayerIndex <= prefetchThreshold) {
            val nextStart = (windowStart - chunkSize).coerceAtLeast(0)
            val ids = mutableAllIds.subList(nextStart, windowStart).toList()
            inFlightDirection = Direction.HEAD
            return ExpansionPlan(
                sessionVersion = sessionVersion,
                direction = Direction.HEAD,
                rangeStart = nextStart,
                rangeEnd = windowStart,
                ids = ids
            )
        }

        return null
    }

    /**
     * 提交扩展并计算对端淘汰数量，实现真正的有限滑动窗口（不变量：窗口大小 <= maxWindowSize，且绝不淘汰当前曲目邻域）。
     */
    fun commitExpansion(
        plan: ExpansionPlan,
        validIds: List<Int> = plan.ids,
        currentPlayerIndex: Int = 0,
        currentPlayerItemCount: Int = activeWindowSize
    ): CommitOutcome {
        if (plan.sessionVersion != sessionVersion) {
            return CommitOutcome(accepted = false)
        }

        val validSet = validIds.toHashSet()
        val removedInvalid = removeInvalidIdsInRange(plan.rangeStart, plan.rangeEnd, validSet)
        val addedCount = validIds.size

        var evictDir: Direction? = null
        var evictCount = 0

        when (plan.direction) {
            Direction.TAIL -> {
                windowEnd = (plan.rangeEnd - removedInvalid).coerceIn(windowStart, mutableAllIds.size)
                val projectedCount = currentPlayerItemCount + addedCount
                val overflow = (projectedCount - maxWindowSize).coerceAtLeast(0)
                val safeHeadRemovable = (currentPlayerIndex - leadingPadding).coerceAtLeast(0)
                evictCount = minOf(overflow, safeHeadRemovable)
                if (evictCount > 0) {
                    windowStart = (windowStart + evictCount).coerceAtMost(windowEnd)
                    evictDir = Direction.HEAD
                }
            }
            Direction.HEAD -> {
                windowStart = plan.rangeStart.coerceIn(0, mutableAllIds.size)
                windowEnd = (windowEnd - removedInvalid).coerceIn(windowStart, mutableAllIds.size)
                val projectedCount = currentPlayerItemCount + addedCount
                val shiftedPlayerIndex = currentPlayerIndex + addedCount
                val overflow = (projectedCount - maxWindowSize).coerceAtLeast(0)
                val safeTailRemovable = (projectedCount - 1 - shiftedPlayerIndex - prefetchThreshold).coerceAtLeast(0)
                evictCount = minOf(overflow, safeTailRemovable)
                if (evictCount > 0) {
                    windowEnd = (windowEnd - evictCount).coerceAtLeast(windowStart)
                    evictDir = Direction.TAIL
                }
            }
        }

        inFlightDirection = null
        return CommitOutcome(
            accepted = true,
            evictDirection = evictDir,
            evictCount = evictCount
        )
    }

    /**
     * 弱网/异常失败时回退在途标记，绝不推进 windowStart / windowEnd，保证网络恢复后自动重拉同一区间不漏歌。
     */
    fun failExpansion(plan: ExpansionPlan) {
        if (plan.sessionVersion == sessionVersion) {
            inFlightDirection = null
        }
    }

    /** 主动取消在途扩展（如用户手动编辑当前队列），释放锁并允许重新规划。 */
    fun cancelInFlight() {
        inFlightDirection = null
    }

    /** 手动从播放器队列移除指定位置条目时，同步维护完整索引与窗口边界不变量。 */
    fun onItemRemovedAt(playerIndex: Int) {
        if (!isActive) return
        val globalIdx = windowStart + playerIndex
        if (globalIdx in windowStart until windowEnd && globalIdx in mutableAllIds.indices) {
            mutableAllIds.removeAt(globalIdx)
            windowEnd = (windowEnd - 1).coerceAtLeast(windowStart)
        }
    }

    /** 手动向播放器队列插入「下一首播放」时，同步维护完整索引、元数据缓存与窗口边界不变量。 */
    fun onItemInsertedAt(playerIndex: Int, song: MediaFileDto) {
        putMetadata(song)
        if (!isActive) return
        val globalIdx = (windowStart + playerIndex).coerceIn(windowStart, windowEnd)
        mutableAllIds.add(globalIdx, song.id)
        windowEnd++
    }

    private fun removeInvalidIdsInRange(rangeStart: Int, rangeEnd: Int, validSet: Set<Int>): Int {
        val safeStart = rangeStart.coerceIn(0, mutableAllIds.size)
        val safeEnd = rangeEnd.coerceIn(safeStart, mutableAllIds.size)
        var removed = 0
        for (idx in safeEnd - 1 downTo safeStart) {
            if (mutableAllIds[idx] !in validSet) {
                mutableAllIds.removeAt(idx)
                removed++
            }
        }
        return removed
    }
}
