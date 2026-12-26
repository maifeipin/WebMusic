package com.maifeipin.webmusic.core.player

import com.maifeipin.webmusic.core.network.MediaFileDto
import kotlin.random.Random

/**
 * 窗口化音频队列只读状态快照（供服务日志与 UI 展示总曲目与当前窗口区间）。
 */
data class AudioQueueWindowSnapshot(
    val isActive: Boolean = false,
    val totalCount: Int = 0,
    val windowStart: Int = 0,
    val windowEnd: Int = 0,
    val hasMoreHead: Boolean = false,
    val hasMoreTail: Boolean = false,
    val isShuffleEnabled: Boolean = false
)

/**
 * 轻量级 ID 索引**有限滑动窗口**音频播放队列协调器（阶段 2.2 增强）：
 * - 完整有序曲目序列以 `originalIds` + `mutableAllIds` 仅持有 `List<Int>`，避免十万级 DTO/MediaItem 内存峰值；
 * - 初始注入活跃窗口（默认 80 首），接近头/尾边界按 `chunkSize`（默认 50 首）双向扩展；
 * - 自动扩展与手动「下一首播放」插播统一受 `maxWindowSize`（默认 240 首）严格约束，自动从安全远端淘汰；
 * - 全局随机播放与全局列表循环覆盖完整 ID 集合（而非仅限当前 240 首窗口）；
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

    /**
     * 只读预备全局首尾跳转计划：在网络拉取成功前绝不修改协调器状态，
     * 失败时原队列与窗口边界 100% 保持原样不漂移。
     */
    data class PreparedGlobalJump(
        val baseSessionVersion: Long,
        val nextAllIds: List<Int>,
        val windowStart: Int,
        val windowEnd: Int,
        val windowIds: List<Int>,
        val localStartIndex: Int,
        val totalCount: Int
    )

    /**
     * 只读预备全局随机开关重排计划：仅在网络拉取与构建全部成功后提交，
     * 断网失败时自动回滚，确保协调器状态与 ExoPlayer 实际队列始终一致。
     */
    data class PreparedShuffleToggle(
        val baseSessionVersion: Long,
        val shuffleEnabled: Boolean,
        val nextAllIds: List<Int>,
        val windowStart: Int,
        val windowEnd: Int,
        val anchorGlobalIndex: Int,
        val anchorSongId: Int,
        val beforeIds: List<Int>,
        val afterIds: List<Int>
    )

    data class CommitOutcome(
        val accepted: Boolean,
        val evictDirection: Direction? = null,
        val evictCount: Int = 0
    )

    var sessionVersion: Long = 0L
        private set

    private val originalIds = mutableListOf<Int>()
    private val mutableAllIds = mutableListOf<Int>()
    val allIds: List<Int>
        get() = mutableAllIds

    val orderedOriginalIds: List<Int>
        get() = originalIds

    var isShuffleEnabled: Boolean = false
        private set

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
        hasMoreTail = hasMoreTail,
        isShuffleEnabled = isShuffleEnabled
    )

    fun reset(): Long {
        sessionVersion++
        originalIds.clear()
        mutableAllIds.clear()
        isShuffleEnabled = false
        windowStart = 0
        windowEnd = 0
        inFlightDirection = null
        metadataCache.clear()
        return sessionVersion
    }

    /**
     * 使用完整有序 ID 列表初始化窗口计划，并预填充已加载页面的曲目元数据缓存，避免重复请求。
     * 若启动时已处于全局随机模式，直接基于全量 ID 集合生成全局随机播放序列。
     */
    fun startSession(
        orderedIds: List<Int>,
        startSongId: Int? = null,
        seedSongs: List<MediaFileDto> = emptyList(),
        shuffleEnabled: Boolean = false,
        random: Random = Random.Default
    ): InitialWindowPlan? {
        val uniqueIds = orderedIds.distinct()
        if (uniqueIds.isEmpty()) {
            reset()
            return null
        }

        val version = ++sessionVersion
        originalIds.clear()
        originalIds.addAll(uniqueIds)
        mutableAllIds.clear()
        isShuffleEnabled = shuffleEnabled
        inFlightDirection = null
        metadataCache.clear()
        seedSongs.forEach { putMetadata(it) }

        val startGlobalIndex: Int
        if (shuffleEnabled) {
            val anchorId = startSongId?.takeIf { it in originalIds }
                ?: originalIds[random.nextInt(originalIds.size)]
            val rest = originalIds.filter { it != anchorId }.shuffled(random)
            mutableAllIds.add(anchorId)
            mutableAllIds.addAll(rest)
            startGlobalIndex = 0
        } else {
            mutableAllIds.addAll(originalIds)
            startGlobalIndex = startSongId?.let { id ->
                mutableAllIds.indexOf(id).takeIf { it >= 0 }
            } ?: 0
        }

        return buildInitialPlanForGlobalIndex(version, startGlobalIndex)
    }

    /**
     * 只读预备全局首尾跳转（不修改任何内部状态，供网络拉取成功后再原子提交）。
     */
    fun prepareJumpToGlobalIndex(
        targetGlobalIndex: Int,
        reshuffleIfShuffleEnabled: Boolean = false,
        random: Random = Random.Default
    ): PreparedGlobalJump? {
        if (mutableAllIds.isEmpty()) return null
        val candidateIds = if (isShuffleEnabled && reshuffleIfShuffleEnabled && originalIds.size > 1) {
            val lastPlayedId = mutableAllIds.lastOrNull()
            val reshuffled = originalIds.shuffled(random).toMutableList()
            if (lastPlayedId != null && reshuffled.firstOrNull() == lastPlayedId && reshuffled.size > 1) {
                val swapIdx = 1 + random.nextInt(reshuffled.size - 1)
                val tmp = reshuffled[0]
                reshuffled[0] = reshuffled[swapIdx]
                reshuffled[swapIdx] = tmp
            }
            reshuffled
        } else {
            mutableAllIds.toList()
        }

        val safeIdx = targetGlobalIndex.coerceIn(0, candidateIds.lastIndex)
        val boundedInitial = minOf(initialWindowSize, maxWindowSize, candidateIds.size)
        val idealStart = (safeIdx - leadingPadding).coerceAtLeast(0)
        val maxStart = (candidateIds.size - boundedInitial).coerceAtLeast(0)
        val start = minOf(idealStart, maxStart)
        val end = (start + boundedInitial).coerceAtMost(candidateIds.size)

        return PreparedGlobalJump(
            baseSessionVersion = sessionVersion,
            nextAllIds = candidateIds,
            windowStart = start,
            windowEnd = end,
            windowIds = candidateIds.subList(start, end).toList(),
            localStartIndex = (safeIdx - start).coerceIn(0, (end - start - 1).coerceAtLeast(0)),
            totalCount = candidateIds.size
        )
    }

    /**
     * 原子提交已拉取并构建成功的全局跳转计划；若期间会话已变更则拒绝提交。
     */
    fun commitPreparedJump(prepared: PreparedGlobalJump, validIds: List<Int>): Boolean {
        if (prepared.baseSessionVersion != sessionVersion) return false
        sessionVersion++
        inFlightDirection = null
        mutableAllIds.clear()
        mutableAllIds.addAll(prepared.nextAllIds)
        val validSet = validIds.toHashSet()
        val removedCount = removeInvalidIdsInRange(prepared.windowStart, prepared.windowEnd, validSet)
        windowStart = prepared.windowStart.coerceIn(0, mutableAllIds.size)
        windowEnd = (prepared.windowEnd - removedCount).coerceIn(windowStart, mutableAllIds.size)
        return true
    }

    /**
     * 只读预备全局随机开关切换计划（不修改任何内部状态，断网失败时零副作用）。
     */
    fun prepareShuffleToggle(
        enabled: Boolean,
        currentSongId: Int?,
        random: Random = Random.Default
    ): PreparedShuffleToggle? {
        if (!isActive || enabled == isShuffleEnabled) return null
        val anchorId = currentSongId?.takeIf { it in originalIds } ?: return null

        val boundedInitial = minOf(initialWindowSize, maxWindowSize, originalIds.size)
        return if (enabled) {
            val candidateIds = ArrayList<Int>(originalIds.size)
            candidateIds.add(anchorId)
            candidateIds.addAll(originalIds.filter { it != anchorId }.shuffled(random))
            PreparedShuffleToggle(
                baseSessionVersion = sessionVersion,
                shuffleEnabled = true,
                nextAllIds = candidateIds,
                windowStart = 0,
                windowEnd = boundedInitial,
                anchorGlobalIndex = 0,
                anchorSongId = anchorId,
                beforeIds = emptyList(),
                afterIds = if (boundedInitial > 1) candidateIds.subList(1, boundedInitial).toList() else emptyList()
            )
        } else {
            val candidateIds = originalIds.toList()
            val anchorIdx = candidateIds.indexOf(anchorId).coerceAtLeast(0)
            val idealStart = (anchorIdx - leadingPadding).coerceAtLeast(0)
            val maxStart = (candidateIds.size - boundedInitial).coerceAtLeast(0)
            val start = minOf(idealStart, maxStart)
            val end = (start + boundedInitial).coerceAtMost(candidateIds.size)
            PreparedShuffleToggle(
                baseSessionVersion = sessionVersion,
                shuffleEnabled = false,
                nextAllIds = candidateIds,
                windowStart = start,
                windowEnd = end,
                anchorGlobalIndex = anchorIdx,
                anchorSongId = anchorId,
                beforeIds = candidateIds.subList(start, anchorIdx).toList(),
                afterIds = if (anchorIdx + 1 < end) candidateIds.subList(anchorIdx + 1, end).toList() else emptyList()
            )
        }
    }

    /**
     * 原子提交已成功水化的全局随机切换计划；若期间会话已变更则拒绝提交。
     */
    fun commitPreparedShuffleToggle(
        prepared: PreparedShuffleToggle,
        validBeforeIds: List<Int>,
        validAfterIds: List<Int>
    ): Boolean {
        if (prepared.baseSessionVersion != sessionVersion) return false
        sessionVersion++
        inFlightDirection = null
        isShuffleEnabled = prepared.shuffleEnabled
        mutableAllIds.clear()
        mutableAllIds.addAll(prepared.nextAllIds)
        val validSet = HashSet<Int>(validBeforeIds.size + validAfterIds.size + 1).apply {
            add(prepared.anchorSongId)
            addAll(validBeforeIds)
            addAll(validAfterIds)
        }
        val removedCount = removeInvalidIdsInRange(prepared.windowStart, prepared.windowEnd, validSet)
        windowStart = prepared.windowStart.coerceIn(0, mutableAllIds.size)
        windowEnd = (prepared.windowEnd - removedCount).coerceIn(windowStart, mutableAllIds.size)
        return true
    }

    /**
     * 初始窗口水化完成后对齐真实可播音频 ID，确保 `windowEnd - windowStart == validIds.size`。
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
        ids.filter { metadataCache[it] == null }

    /**
     * 结合本地缓存与按需批量拉取结果，严格按输入顺序输出可播放音频曲目。
     * 先快照本次命中的缓存条目再写入新拉取结果，防止满容 LRU 缓存自我淘汰刚命中的同批曲目。
     */
    fun resolveOrderedSongs(ids: List<Int>, fetched: List<MediaFileDto> = emptyList()): List<MediaFileDto> {
        val localById = HashMap<Int, MediaFileDto>(ids.size + fetched.size)
        for (id in ids) {
            metadataCache[id]?.let { localById[id] = it }
        }
        for (song in fetched) {
            localById[song.id] = song
            putMetadata(song)
        }
        return ids.mapNotNull { id -> localById[id]?.takeIf { !it.isVideo() } }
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
            val removedId = mutableAllIds.removeAt(globalIdx)
            if (removedId !in mutableAllIds) {
                originalIds.remove(removedId)
            }
            windowEnd = (windowEnd - 1).coerceAtLeast(windowStart)
        }
    }

    /**
     * 手动向播放器队列插入「下一首播放」时，统一纳入 [maxWindowSize] 窗口容量管理：
     * - 插入后若活跃窗口超过上限（240），自动从安全远端（头部或尾部）淘汰溢出条目；
     * - 绝不淘汰正在播放的当前曲目 (`currentPlayerIndex`) 或刚插入的下一首 (`playerIndex`)，保证播放零中断。
     */
    fun onItemInsertedAt(
        playerIndex: Int,
        song: MediaFileDto,
        currentPlayerIndex: Int = (playerIndex - 1).coerceAtLeast(0),
        currentPlayerItemCount: Int = activeWindowSize
    ): CommitOutcome {
        putMetadata(song)
        if (!isActive) return CommitOutcome(accepted = true)

        val safeInsertLocal = playerIndex.coerceIn(0, currentPlayerItemCount)
        val globalIdx = (windowStart + safeInsertLocal).coerceIn(windowStart, windowEnd)
        mutableAllIds.add(globalIdx, song.id)
        if (song.id !in originalIds) {
            val anchorGlobal = (windowStart + currentPlayerIndex).coerceIn(0, mutableAllIds.lastIndex)
            val anchorId = mutableAllIds.getOrNull(anchorGlobal)
            val origPos = anchorId?.let { originalIds.indexOf(it).takeIf { i -> i >= 0 } }
            if (origPos != null) {
                originalIds.add((origPos + 1).coerceAtMost(originalIds.size), song.id)
            } else {
                originalIds.add(song.id)
            }
        }
        windowEnd++

        val projectedCount = currentPlayerItemCount + 1
        val overflow = (projectedCount - maxWindowSize).coerceAtLeast(0)
        if (overflow <= 0) {
            return CommitOutcome(accepted = true)
        }

        // 计算插入后当前曲目与刚插播曲目所在的保护区间 [protectedLow, protectedHigh]
        val shiftedCurrent = if (safeInsertLocal <= currentPlayerIndex) currentPlayerIndex + 1 else currentPlayerIndex
        val protectedLow = minOf(shiftedCurrent, safeInsertLocal)
        val protectedHigh = maxOf(shiftedCurrent, safeInsertLocal)

        val safeHeadSoft = (protectedLow - leadingPadding).coerceAtLeast(0)
        val safeTailSoft = (projectedCount - 1 - protectedHigh - prefetchThreshold).coerceAtLeast(0)
        val safeHeadHard = protectedLow.coerceAtLeast(0)
        val safeTailHard = (projectedCount - 1 - protectedHigh).coerceAtLeast(0)

        val evictDir: Direction?
        val evictCount: Int
        when {
            safeHeadSoft >= safeTailSoft && safeHeadSoft >= overflow -> {
                evictDir = Direction.HEAD
                evictCount = overflow
            }
            safeTailSoft >= overflow -> {
                evictDir = Direction.TAIL
                evictCount = overflow
            }
            safeHeadHard >= safeTailHard && safeHeadHard > 0 -> {
                evictDir = Direction.HEAD
                evictCount = minOf(overflow, safeHeadHard)
            }
            safeTailHard > 0 -> {
                evictDir = Direction.TAIL
                evictCount = minOf(overflow, safeTailHard)
            }
            else -> {
                evictDir = null
                evictCount = 0
            }
        }

        if (evictCount > 0) {
            when (evictDir) {
                Direction.HEAD -> windowStart = (windowStart + evictCount).coerceAtMost(windowEnd)
                Direction.TAIL -> windowEnd = (windowEnd - evictCount).coerceAtLeast(windowStart)
                null -> Unit
            }
        }

        return CommitOutcome(
            accepted = true,
            evictDirection = evictDir,
            evictCount = evictCount
        )
    }

    private fun buildInitialPlanForGlobalIndex(version: Long, startGlobalIndex: Int): InitialWindowPlan {
        val boundedInitial = minOf(initialWindowSize, maxWindowSize, mutableAllIds.size)
        val idealStart = (startGlobalIndex - leadingPadding).coerceAtLeast(0)
        val maxStart = (mutableAllIds.size - boundedInitial).coerceAtLeast(0)
        val start = minOf(idealStart, maxStart)
        val end = (start + boundedInitial).coerceAtMost(mutableAllIds.size)
        windowStart = start
        windowEnd = end

        return InitialWindowPlan(
            sessionVersion = version,
            windowStart = start,
            windowEnd = end,
            windowIds = mutableAllIds.subList(start, end).toList(),
            localStartIndex = (startGlobalIndex - start).coerceIn(0, (end - start - 1).coerceAtLeast(0)),
            totalCount = mutableAllIds.size
        )
    }

    private fun removeInvalidIdsInRange(rangeStart: Int, rangeEnd: Int, validSet: Set<Int>): Int {
        val safeStart = rangeStart.coerceIn(0, mutableAllIds.size)
        val safeEnd = rangeEnd.coerceIn(safeStart, mutableAllIds.size)
        var removed = 0
        for (idx in safeEnd - 1 downTo safeStart) {
            val id = mutableAllIds[idx]
            if (id !in validSet) {
                mutableAllIds.removeAt(idx)
                originalIds.remove(id)
                removed++
            }
        }
        return removed
    }
}
