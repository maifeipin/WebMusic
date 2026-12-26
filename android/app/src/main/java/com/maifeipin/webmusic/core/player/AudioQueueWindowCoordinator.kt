package com.maifeipin.webmusic.core.player

import com.maifeipin.webmusic.core.network.MediaFileDto

/**
 * 轻量级 ID 索引窗口化音频播放队列协调器（阶段 2.1）：
 * - 面向 13 万首级大曲库、大目录、全量收藏与全量历史「播放全部 / 列表起播」；
 * - 仅持有完整有序 ID 列表（List<Int>），绝不一次性加载全量完整 DTO 或构造十万级 MediaItem；
 * - 初始仅注入活跃窗口 [windowStart, windowEnd)，播放接近窗口边界时按 chunkSize 按需补全。
 */
class AudioQueueWindowCoordinator(
    val initialWindowSize: Int = DEFAULT_INITIAL_WINDOW_SIZE,
    val chunkSize: Int = DEFAULT_CHUNK_SIZE,
    val leadingPadding: Int = DEFAULT_LEADING_PADDING,
    val prefetchThreshold: Int = DEFAULT_PREFETCH_THRESHOLD
) {
    companion object {
        const val DEFAULT_INITIAL_WINDOW_SIZE = 80
        const val DEFAULT_CHUNK_SIZE = 50
        const val DEFAULT_LEADING_PADDING = 15
        const val DEFAULT_PREFETCH_THRESHOLD = 15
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

    var sessionVersion: Long = 0L
        private set
    var allIds: List<Int> = emptyList()
        private set
    var windowStart: Int = 0
        private set
    var windowEnd: Int = 0
        private set

    private var inFlightDirection: Direction? = null
    private val metadataCache = LinkedHashMap<Int, MediaFileDto>(256, 0.75f, true)

    val isActive: Boolean
        get() = allIds.isNotEmpty()

    val hasMoreTail: Boolean
        get() = windowEnd < allIds.size

    val hasMoreHead: Boolean
        get() = windowStart > 0

    val totalCount: Int
        get() = allIds.size

    fun reset(): Long {
        sessionVersion++
        allIds = emptyList()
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
        allIds = uniqueIds
        inFlightDirection = null
        metadataCache.clear()
        seedSongs.forEach { putMetadata(it) }

        val startGlobalIndex = startSongId?.let { id ->
            uniqueIds.indexOf(id).takeIf { it >= 0 }
        } ?: 0

        val start = (startGlobalIndex - leadingPadding).coerceAtLeast(0)
        val end = (start + initialWindowSize).coerceAtMost(uniqueIds.size)
        windowStart = start
        windowEnd = end

        return InitialWindowPlan(
            sessionVersion = version,
            windowStart = start,
            windowEnd = end,
            windowIds = uniqueIds.subList(start, end),
            localStartIndex = startGlobalIndex - start,
            totalCount = uniqueIds.size
        )
    }

    fun getCachedMetadata(id: Int): MediaFileDto? = metadataCache[id]

    fun putMetadata(song: MediaFileDto) {
        metadataCache[song.id] = song
        // 限制内存缓存规模，防止长时间连续收听导致无限增长
        if (metadataCache.size > 600) {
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
     * 返回非空 [ExpansionPlan] 时会自动标记该方向为在途，调用方完成后须调用 [commitExpansion] 或 [failExpansion]。
     */
    fun planExpansionIfNeeded(
        currentPlayerIndex: Int,
        currentPlayerItemCount: Int
    ): ExpansionPlan? {
        if (allIds.isEmpty() || currentPlayerItemCount <= 0 || inFlightDirection != null) return null

        val distanceToTail = (currentPlayerItemCount - 1) - currentPlayerIndex
        if (hasMoreTail && distanceToTail <= prefetchThreshold) {
            val nextEnd = (windowEnd + chunkSize).coerceAtMost(allIds.size)
            val ids = allIds.subList(windowEnd, nextEnd)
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
            val ids = allIds.subList(nextStart, windowStart)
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

    fun commitExpansion(plan: ExpansionPlan): Boolean {
        if (plan.sessionVersion != sessionVersion) return false
        when (plan.direction) {
            Direction.TAIL -> windowEnd = maxOf(windowEnd, plan.rangeEnd)
            Direction.HEAD -> windowStart = minOf(windowStart, plan.rangeStart)
        }
        inFlightDirection = null
        return true
    }

    fun failExpansion(plan: ExpansionPlan) {
        if (plan.sessionVersion == sessionVersion) {
            inFlightDirection = null
        }
    }
}
