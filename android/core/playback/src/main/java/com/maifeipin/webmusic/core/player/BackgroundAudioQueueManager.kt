package com.maifeipin.webmusic.core.player

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.WebMusicApi
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.storage.LocalSongDatabase
import com.maifeipin.webmusic.core.storage.MediaImportFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.random.Random

/**
 * 抽象播放器队列端口：生产环境直连 PlaybackService 持有的 ExoPlayer，单测注入纯 JVM 假播放器，
 * 彻底解耦 Activity 生命周期，确保后台销毁 Activity 后依然可靠执行滑动窗口扩展、淘汰、全局循环与全局随机。
 */
interface AudioQueuePlayerPort<TItem> {
    val currentIndex: Int
    val itemCount: Int
    val isPlaying: Boolean
    val currentMediaId: String?
    fun setItemsAndPlay(items: List<TItem>, startIndex: Int)
    fun appendTail(items: List<TItem>)
    fun prependHead(items: List<TItem>)
    fun removeHead(count: Int)
    fun removeTail(count: Int)
    fun insertAt(index: Int, item: TItem)
    fun removeAt(index: Int)
    fun replaceSurroundingItems(beforeItems: List<TItem>, afterItems: List<TItem>)
    fun seekToIndexAndPlay(index: Int)
    fun setNativePlaybackMode(repeatMode: Int, shuffleEnabled: Boolean)
}

/**
 * 生产环境 Media3 Player 适配器（运行在主线程）。
 */
class Media3AudioQueuePlayerPort(
    private val player: Player
) : AudioQueuePlayerPort<MediaItem> {
    override val currentIndex: Int
        get() = player.currentMediaItemIndex.coerceAtLeast(0)

    override val itemCount: Int
        get() = player.mediaItemCount

    override val isPlaying: Boolean
        get() = player.isPlaying || player.playWhenReady

    override val currentMediaId: String?
        get() = player.currentMediaItem?.mediaId

    override fun setItemsAndPlay(items: List<MediaItem>, startIndex: Int) {
        if (items.isEmpty()) return
        player.setMediaItems(items, startIndex.coerceIn(0, items.lastIndex), 0L)
        player.prepare()
        player.play()
    }

    override fun appendTail(items: List<MediaItem>) {
        if (items.isNotEmpty()) {
            player.addMediaItems(items)
        }
    }

    override fun prependHead(items: List<MediaItem>) {
        if (items.isNotEmpty()) {
            player.addMediaItems(0, items)
        }
    }

    override fun removeHead(count: Int) {
        val safeCount = count.coerceAtMost(player.mediaItemCount)
        if (safeCount > 0) {
            player.removeMediaItems(0, safeCount)
        }
    }

    override fun removeTail(count: Int) {
        val total = player.mediaItemCount
        val safeCount = count.coerceAtMost(total)
        if (safeCount > 0) {
            player.removeMediaItems(total - safeCount, total)
        }
    }

    override fun insertAt(index: Int, item: MediaItem) {
        val safeIdx = index.coerceIn(0, player.mediaItemCount)
        player.addMediaItem(safeIdx, item)
    }

    override fun removeAt(index: Int) {
        if (index in 0 until player.mediaItemCount) {
            player.removeMediaItem(index)
        }
    }

    override fun replaceSurroundingItems(beforeItems: List<MediaItem>, afterItems: List<MediaItem>) {
        if (player.mediaItemCount == 0) return
        val cur = player.currentMediaItemIndex.coerceIn(0, player.mediaItemCount - 1)
        if (cur + 1 < player.mediaItemCount) {
            player.removeMediaItems(cur + 1, player.mediaItemCount)
        }
        if (cur > 0) {
            player.removeMediaItems(0, cur)
        }
        if (beforeItems.isNotEmpty()) {
            player.addMediaItems(0, beforeItems)
        }
        if (afterItems.isNotEmpty()) {
            player.addMediaItems(afterItems)
        }
    }

    override fun seekToIndexAndPlay(index: Int) {
        if (player.mediaItemCount == 0) return
        val safeIdx = index.coerceIn(0, player.mediaItemCount - 1)
        player.seekToDefaultPosition(safeIdx)
        player.prepare()
        player.play()
    }

    override fun setNativePlaybackMode(repeatMode: Int, shuffleEnabled: Boolean) {
        if (player.repeatMode != repeatMode) {
            player.repeatMode = repeatMode
        }
        if (player.shuffleModeEnabled != shuffleEnabled) {
            player.shuffleModeEnabled = shuffleEnabled
        }
    }
}

/**
 * 播放服务级后台音频队列管理器（阶段 2.2 完整版）：
 * 1. 由 PlaybackService 持有，完全脱离 MainActivity 生命周期；
 * 2. 负责轻量 ID 索引起播、有限滑动窗口双向扩展、对端淘汰与手动插播容量严控（<= 240）；
 * 3. 基于完整 ID 索引管理全局列表循环（#1052 → #1 / #1 → #1052）与全局随机播放（覆盖全量曲目）；
 * 4. 弱网/断网导致扩展失败时不跳过缺失曲目，记录待恢复状态并在切歌、恢复播放或退避重试时自动补齐。
 */
class BackgroundAudioQueueManager<TItem>(
    private val serviceScope: CoroutineScope,
    private val playerPort: AudioQueuePlayerPort<TItem>,
    private val fetchSongsByIds: suspend (List<Int>) -> List<MediaFileDto>,
    private val buildItems: suspend (List<MediaFileDto>) -> List<TItem>,
    private val coordinator: AudioQueueWindowCoordinator = AudioQueueWindowCoordinator(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val retryDelayMs: Long = 5_000L,
    private val random: Random = Random.Default,
    private val onQueueMutated: () -> Unit = {},
    private val onPlaybackModeChanged: () -> Unit = {}
) {
    companion object {
        private const val TAG = "BgAudioQueueManager"
    }

    private enum class PendingBoundaryAction {
        ADVANCE_NEXT,
        ADVANCE_PREVIOUS,
        WRAP_START,
        WRAP_END
    }

    private var startJob: Job? = null
    private var expandJob: Job? = null
    private var retryJob: Job? = null
    private var modeJob: Job? = null
    private var jumpJob: Job? = null

    @Volatile
    private var hasPendingRetry: Boolean = false

    @Volatile
    private var pendingBoundaryAction: PendingBoundaryAction? = null

    @Volatile
    var logicalRepeatMode: Int = Player.REPEAT_MODE_ALL
        private set

    @Volatile
    var logicalShuffleEnabled: Boolean = false
        private set

    private val _windowState = MutableStateFlow(AudioQueueWindowSnapshot())
    val windowState: StateFlow<AudioQueueWindowSnapshot> = _windowState.asStateFlow()

    val currentSnapshot: AudioQueueWindowSnapshot
        get() = coordinator.snapshot()

    val isWindowedActive: Boolean
        get() = coordinator.isActive

    fun isPartialWindow(): Boolean =
        coordinator.isActive && (coordinator.hasMoreHead || coordinator.hasMoreTail)

    fun reset() {
        startJob?.cancel()
        expandJob?.cancel()
        retryJob?.cancel()
        modeJob?.cancel()
        jumpJob?.cancel()
        startJob = null
        expandJob = null
        retryJob = null
        modeJob = null
        jumpJob = null
        hasPendingRetry = false
        pendingBoundaryAction = null
        coordinator.reset()
        publishState()
    }

    /**
     * 统一设置逻辑播放模式（由 PlaybackService ForwardingPlayer 或测试驱动）：
     * - 非窗口化队列直接透传至底层 ExoPlayer；
     * - 窗口化队列下由本管理器基于完整 ID 索引实现全局随机与全局首尾循环。
     */
    fun setPlaybackMode(repeatMode: Int, shuffleEnabled: Boolean) {
        val shuffleChanged = shuffleEnabled != logicalShuffleEnabled
        logicalRepeatMode = repeatMode
        logicalShuffleEnabled = shuffleEnabled

        if (!coordinator.isActive) {
            playerPort.setNativePlaybackMode(repeatMode, shuffleEnabled)
            return
        }

        syncNativePlaybackMode()
        if (shuffleChanged && shuffleEnabled != coordinator.isShuffleEnabled) {
            applyGlobalShuffle(shuffleEnabled)
        }
    }

    /** 当前是否允许通过「下一首」跨全局首尾循环或继续向尾部加载。 */
    fun hasGlobalNext(): Boolean {
        if (!coordinator.isActive || coordinator.totalCount == 0) return false
        if (playerPort.currentIndex < playerPort.itemCount - 1) return true
        if (coordinator.hasMoreTail) return true
        return logicalRepeatMode == Player.REPEAT_MODE_ALL
    }

    /** 当前是否允许通过「上一首」跨全局首尾循环或继续向头部加载。 */
    fun hasGlobalPrevious(): Boolean {
        if (!coordinator.isActive || coordinator.totalCount == 0) return false
        if (playerPort.currentIndex > 0) return true
        if (coordinator.hasMoreHead) return true
        return logicalRepeatMode == Player.REPEAT_MODE_ALL
    }

    /**
     * 拦截「下一首」：当处于局部窗口末尾（如 #1052 位于 [812,1052)）时，
     * 阻止 ExoPlayer 原生回绕至窗口头部 #813，改为异步全局回绕至第 1 首（或新随机轮次）。
     * @return true 表示已由后台队列管理器接管；false 表示交回 ExoPlayer 执行普通窗口内切歌。
     */
    fun handleSeekNext(): Boolean {
        if (!coordinator.isActive || coordinator.totalCount == 0) return false
        if (playerPort.currentIndex < playerPort.itemCount - 1) {
            pendingBoundaryAction = null
            return false
        }

        if (coordinator.hasMoreTail) {
            // 弱网导致尾部尚未及时预取完成：保留待续播下一首意图，网络恢复并补齐后自动切歌播放
            pendingBoundaryAction = PendingBoundaryAction.ADVANCE_NEXT
            hasPendingRetry = true
            onPlayerPositionChanged()
            return true
        }

        if (logicalRepeatMode == Player.REPEAT_MODE_ALL) {
            if (coordinator.hasMoreHead || logicalShuffleEnabled) {
                pendingBoundaryAction = PendingBoundaryAction.WRAP_START
                jumpToGlobalIndexInternal(
                    targetGlobalIndex = 0,
                    reshuffleIfShuffleEnabled = logicalShuffleEnabled,
                    reason = "GLOBAL_WRAP_START"
                )
                return true
            }
        }
        return false
    }

    /**
     * 拦截「上一首」：当处于局部窗口首曲（如 #1 位于 [0,240)）且尾部还有未加载曲目时，
     * 改为异步全局回绕至全量最后一首（#1052），而不是窗口尾部 #240。
     */
    fun handleSeekPrevious(): Boolean {
        if (!coordinator.isActive || coordinator.totalCount == 0) return false
        if (playerPort.currentIndex > 0) {
            pendingBoundaryAction = null
            return false
        }

        if (coordinator.hasMoreHead) {
            pendingBoundaryAction = PendingBoundaryAction.ADVANCE_PREVIOUS
            hasPendingRetry = true
            onPlayerPositionChanged()
            return true
        }

        if (logicalRepeatMode == Player.REPEAT_MODE_ALL && coordinator.hasMoreTail) {
            pendingBoundaryAction = PendingBoundaryAction.WRAP_END
            jumpToGlobalIndexInternal(
                targetGlobalIndex = coordinator.totalCount - 1,
                reshuffleIfShuffleEnabled = false,
                reason = "GLOBAL_WRAP_END"
            )
            return true
        }
        return false
    }

    /**
     * 当 ExoPlayer 播放至窗口末曲自然结束（STATE_ENDED）时由 PlaybackService 回调：
     * - 若尾部仍有未加载曲目（弱网导致预取未完成）：保留 ADVANCE_NEXT 意图，网络恢复后自动续播下一首；
     * - 若已达全量末曲且处于列表循环：自动执行全局循环回绕（如第 1052 首播完后无缝回到第 1 首）。
     */
    fun onPlaybackEnded() {
        if (!coordinator.isActive || coordinator.totalCount == 0) return
        if (playerPort.currentIndex >= playerPort.itemCount - 1) {
            if (coordinator.hasMoreTail || logicalRepeatMode == Player.REPEAT_MODE_ALL) {
                handleSeekNext()
            }
        }
    }

    /**
     * 直接起播非窗口化列表（如单页曲库、离线曲库、歌单详情），清空旧滑动窗口。
     */
    fun playDirectQueue(songs: List<MediaFileDto>, startIndex: Int) {
        val audioList = songs.filter { !it.isVideo() }
        if (audioList.isEmpty()) return
        val targetSong = songs.getOrNull(startIndex)
        val safeStartIndex = if (targetSong != null) {
            audioList.indexOfFirst { it.id == targetSong.id }.takeIf { it >= 0 }
                ?: startIndex.coerceIn(0, audioList.lastIndex)
        } else {
            startIndex.coerceIn(0, audioList.lastIndex)
        }

        reset()
        val version = coordinator.sessionVersion
        runCatching { PlaybackTimeline.onClick(audioList.size) }
        startJob = serviceScope.launch {
            try {
                val items = withContext(ioDispatcher) { buildItems(audioList) }
                if (version != coordinator.sessionVersion || items.isEmpty()) return@launch
                runCatching { PlaybackTimeline.onQueueBuilt() }
                playerPort.setNativePlaybackMode(logicalRepeatMode, logicalShuffleEnabled)
                playerPort.setItemsAndPlay(items, safeStartIndex)
                onQueueMutated()
                runCatching { PlaybackTimeline.onPrepared() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logW("playDirectQueue failed: ${e.message}")
            }
        }
    }

    /**
     * 以轻量有序 ID 索引启动有限滑动窗口播放（目录 / 收藏 / 历史）：
     * - 仅水化初始窗口（默认 80 首），复用已加载页面种子元数据；
     * - 若已启用全局随机，直接在全量 ID 集合上乱序起播；
     * - 弱网导致 ID 索引拉取失败时优雅降级为种子列表起播，不打断听歌。
     */
    fun playWindowedIdQueue(
        seedSongs: List<MediaFileDto>,
        startSongId: Int?,
        idLoader: suspend () -> List<Int>
    ) {
        val audioSeeds = seedSongs.filter { !it.isVideo() }
        reset()
        val bootVersion = coordinator.sessionVersion

        startJob = serviceScope.launch {
            val orderedIds = withContext(ioDispatcher) {
                runCatching { idLoader() }.getOrDefault(emptyList())
            }
            if (bootVersion != coordinator.sessionVersion) return@launch

            if (orderedIds.isEmpty()) {
                if (audioSeeds.isNotEmpty()) {
                    val idx = startSongId?.let { id ->
                        audioSeeds.indexOfFirst { it.id == id }.takeIf { it >= 0 }
                    } ?: 0
                    playDirectQueue(audioSeeds, idx)
                }
                return@launch
            }

            val plan = coordinator.startSession(
                orderedIds = orderedIds,
                startSongId = startSongId,
                seedSongs = audioSeeds,
                shuffleEnabled = logicalShuffleEnabled,
                random = random
            ) ?: return@launch
            publishState()

            val missingIds = coordinator.missingMetadataIds(plan.windowIds)
            val fetched = if (missingIds.isNotEmpty()) {
                withContext(ioDispatcher) {
                    runCatching { fetchSongsByIds(missingIds) }.getOrNull()
                }
            } else {
                emptyList()
            }
            if (plan.sessionVersion != coordinator.sessionVersion) return@launch

            if (fetched == null) {
                if (audioSeeds.isNotEmpty()) {
                    val idx = startSongId?.let { id ->
                        audioSeeds.indexOfFirst { it.id == id }.takeIf { it >= 0 }
                    } ?: 0
                    playDirectQueue(audioSeeds, idx)
                } else {
                    reset()
                }
                return@launch
            }

            val windowSongs = coordinator.resolveOrderedSongs(plan.windowIds, fetched)
            if (windowSongs.isEmpty()) {
                if (audioSeeds.isNotEmpty()) {
                    val idx = startSongId?.let { id ->
                        audioSeeds.indexOfFirst { it.id == id }.takeIf { it >= 0 }
                    } ?: 0
                    playDirectQueue(audioSeeds, idx)
                } else {
                    reset()
                }
                return@launch
            }

            coordinator.finalizeInitialWindow(plan, windowSongs.map { it.id })
            publishState()

            val safeStartIdx = startSongId?.let { id ->
                windowSongs.indexOfFirst { it.id == id }.takeIf { it >= 0 }
            } ?: plan.localStartIndex.coerceIn(0, windowSongs.lastIndex)

            runCatching { PlaybackTimeline.onClick(plan.totalCount) }
            val items = withContext(ioDispatcher) { buildItems(windowSongs) }
            if (plan.sessionVersion != coordinator.sessionVersion || items.isEmpty()) return@launch

            runCatching { PlaybackTimeline.onQueueBuilt() }
            syncNativePlaybackMode()
            playerPort.setItemsAndPlay(items, safeStartIdx)
            onQueueMutated()
            runCatching { PlaybackTimeline.onPrepared() }
            logI(
                "Windowed queue started: total=${coordinator.totalCount} window=[${coordinator.windowStart},${coordinator.windowEnd}) startIdx=$safeStartIdx shuffle=${coordinator.isShuffleEnabled}"
            )
            onPlayerPositionChanged()
        }
    }

    /**
     * 播放器切歌或恢复播放时调用（由 PlaybackService 监听触发，不依赖 Activity 存活）。
     */
    fun onPlayerPositionChanged() {
        if (!coordinator.isActive) return
        val plan = coordinator.planExpansionIfNeeded(
            currentPlayerIndex = playerPort.currentIndex,
            currentPlayerItemCount = playerPort.itemCount
        ) ?: return

        hasPendingRetry = false
        retryJob?.cancel()
        expandJob?.cancel()
        expandJob = serviceScope.launch {
            try {
                val missing = coordinator.missingMetadataIds(plan.ids)
                val fetched = if (missing.isNotEmpty()) {
                    withContext(ioDispatcher) { fetchSongsByIds(missing) }
                } else {
                    emptyList()
                }
                if (plan.sessionVersion != coordinator.sessionVersion) return@launch

                val songs = coordinator.resolveOrderedSongs(plan.ids, fetched)
                val items = if (songs.isNotEmpty()) {
                    withContext(ioDispatcher) { buildItems(songs) }
                } else {
                    emptyList()
                }
                if (plan.sessionVersion != coordinator.sessionVersion) return@launch

                val curIdx = playerPort.currentIndex
                val curCount = playerPort.itemCount
                val outcome = coordinator.commitExpansion(
                    plan = plan,
                    validIds = songs.map { it.id },
                    currentPlayerIndex = curIdx,
                    currentPlayerItemCount = curCount
                )
                if (!outcome.accepted) return@launch

                when (plan.direction) {
                    AudioQueueWindowCoordinator.Direction.TAIL -> {
                        if (items.isNotEmpty()) playerPort.appendTail(items)
                        if (outcome.evictDirection == AudioQueueWindowCoordinator.Direction.HEAD && outcome.evictCount > 0) {
                            playerPort.removeHead(outcome.evictCount)
                        }
                    }
                    AudioQueueWindowCoordinator.Direction.HEAD -> {
                        if (items.isNotEmpty()) playerPort.prependHead(items)
                        if (outcome.evictDirection == AudioQueueWindowCoordinator.Direction.TAIL && outcome.evictCount > 0) {
                            playerPort.removeTail(outcome.evictCount)
                        }
                    }
                }
                syncNativePlaybackMode()
                publishState()
                onQueueMutated()
                logI(
                    "Window ${plan.direction} expanded +${items.size}, evicted ${outcome.evictDirection ?: "NONE"} -${outcome.evictCount}, now=[${coordinator.windowStart},${coordinator.windowEnd})/${coordinator.totalCount} active=${playerPort.itemCount}"
                )
                // 若此前在窗口边缘断网等待切歌/自然结束续播，补齐后自动切入下一首/上一首无需用户再点
                val pending = pendingBoundaryAction
                if (items.isNotEmpty()) {
                    if (pending == PendingBoundaryAction.ADVANCE_NEXT &&
                        plan.direction == AudioQueueWindowCoordinator.Direction.TAIL &&
                        playerPort.currentIndex + 1 < playerPort.itemCount
                    ) {
                        pendingBoundaryAction = null
                        playerPort.seekToIndexAndPlay(playerPort.currentIndex + 1)
                    } else if (pending == PendingBoundaryAction.ADVANCE_PREVIOUS &&
                        plan.direction == AudioQueueWindowCoordinator.Direction.HEAD &&
                        playerPort.currentIndex > 0
                    ) {
                        pendingBoundaryAction = null
                        playerPort.seekToIndexAndPlay(playerPort.currentIndex - 1)
                    }
                }
                if (items.isEmpty() && (coordinator.hasMoreTail || coordinator.hasMoreHead)) {
                    onPlayerPositionChanged()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logW("Window ${plan.direction} expansion failed (will retry without skipping): ${e.message}")
                coordinator.failExpansion(plan)
                hasPendingRetry = true
                scheduleRetryIfStillNeeded(plan.sessionVersion)
            }
        }
    }

    /** 播放恢复或网络回归时触发一次待补齐/待全局跳转重试（若窗口末曲已结束则自动续播下一首）。 */
    fun retryPendingExpansionIfNeeded() {
        if (!coordinator.isActive) return
        val pending = pendingBoundaryAction
        if (pending == PendingBoundaryAction.WRAP_START) {
            jumpToGlobalIndexInternal(
                targetGlobalIndex = 0,
                reshuffleIfShuffleEnabled = logicalShuffleEnabled,
                reason = "GLOBAL_WRAP_START_RETRY"
            )
            return
        }
        if (pending == PendingBoundaryAction.WRAP_END) {
            jumpToGlobalIndexInternal(
                targetGlobalIndex = coordinator.totalCount - 1,
                reshuffleIfShuffleEnabled = false,
                reason = "GLOBAL_WRAP_END_RETRY"
            )
            return
        }
        if (hasPendingRetry || pending == PendingBoundaryAction.ADVANCE_NEXT || pending == PendingBoundaryAction.ADVANCE_PREVIOUS) {
            onPlayerPositionChanged()
        }
    }

    /**
     * 将指定曲目插入当前播放位置的下一首：
     * 统一纳入 `maxWindowSize`（240）容量管理，达到上限时自动淘汰安全远端，绝不中断当前播放。
     */
    fun insertNextInQueue(song: MediaFileDto) {
        if (song.isVideo()) return
        if (playerPort.itemCount == 0) {
            playDirectQueue(listOf(song), 0)
            return
        }
        val version = coordinator.sessionVersion
        serviceScope.launch {
            try {
                val items = withContext(ioDispatcher) { buildItems(listOf(song)) }
                val item = items.firstOrNull() ?: return@launch
                if (version != coordinator.sessionVersion) return@launch
                expandJob?.cancel()
                coordinator.cancelInFlight()

                val curIdx = playerPort.currentIndex
                val curCount = playerPort.itemCount
                val insertIdx = (curIdx + 1).coerceIn(0, curCount)
                val outcome = coordinator.onItemInsertedAt(
                    playerIndex = insertIdx,
                    song = song,
                    currentPlayerIndex = curIdx,
                    currentPlayerItemCount = curCount
                )
                playerPort.insertAt(insertIdx, item)
                if (outcome.evictCount > 0) {
                    when (outcome.evictDirection) {
                        AudioQueueWindowCoordinator.Direction.HEAD -> playerPort.removeHead(outcome.evictCount)
                        AudioQueueWindowCoordinator.Direction.TAIL -> playerPort.removeTail(outcome.evictCount)
                        null -> Unit
                    }
                }
                syncNativePlaybackMode()
                publishState()
                onQueueMutated()
                logI(
                    "Inserted next song=${song.id}, evicted ${outcome.evictDirection ?: "NONE"} -${outcome.evictCount}, now=[${coordinator.windowStart},${coordinator.windowEnd})/${coordinator.totalCount} active=${playerPort.itemCount}"
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logW("insertNextInQueue failed: ${e.message}")
            }
        }
    }

    /** 手动移除播放器队列指定下标条目，并同步调整窗口边界避免越界漂移。 */
    fun removeItemAt(index: Int) {
        if (index !in 0 until playerPort.itemCount) return
        expandJob?.cancel()
        coordinator.cancelInFlight()
        coordinator.onItemRemovedAt(index)
        playerPort.removeAt(index)
        syncNativePlaybackMode()
        publishState()
        onQueueMutated()
        onPlayerPositionChanged()
    }

    private fun applyGlobalShuffle(enabled: Boolean) {
        val currentSongId = playerPort.currentMediaId?.toIntOrNull()
        // 先只读预备，拉取与构建全部成功后再原子提交；断网失败自动回滚，绝不破坏当前播放队列
        val prepared = coordinator.prepareShuffleToggle(
            enabled = enabled,
            currentSongId = currentSongId,
            random = random
        ) ?: return

        expandJob?.cancel()
        retryJob?.cancel()
        jumpJob?.cancel()
        modeJob?.cancel()
        coordinator.cancelInFlight()
        hasPendingRetry = false
        pendingBoundaryAction = null

        modeJob = serviceScope.launch {
            try {
                val neededIds = prepared.beforeIds + prepared.afterIds
                val missing = coordinator.missingMetadataIds(neededIds)
                val fetched = if (missing.isNotEmpty()) {
                    withContext(ioDispatcher) { fetchSongsByIds(missing) }
                } else {
                    emptyList()
                }
                if (prepared.baseSessionVersion != coordinator.sessionVersion) return@launch

                val resolvedById = coordinator.resolveOrderedSongs(neededIds, fetched).associateBy { it.id }
                val beforeSongs = prepared.beforeIds.mapNotNull { resolvedById[it] }
                val afterSongs = prepared.afterIds.mapNotNull { resolvedById[it] }

                val beforeItems = if (beforeSongs.isNotEmpty()) {
                    withContext(ioDispatcher) { buildItems(beforeSongs) }
                } else {
                    emptyList()
                }
                val afterItems = if (afterSongs.isNotEmpty()) {
                    withContext(ioDispatcher) { buildItems(afterSongs) }
                } else {
                    emptyList()
                }
                if (prepared.baseSessionVersion != coordinator.sessionVersion) return@launch

                if (!coordinator.commitPreparedShuffleToggle(prepared, beforeSongs.map { it.id }, afterSongs.map { it.id })) {
                    return@launch
                }
                playerPort.replaceSurroundingItems(beforeItems, afterItems)
                syncNativePlaybackMode()
                publishState()
                onQueueMutated()
                logI(
                    "Global shuffle=${enabled} applied around song=${prepared.anchorSongId}: window=[${coordinator.windowStart},${coordinator.windowEnd})/${coordinator.totalCount} active=${playerPort.itemCount} sampleNext=${afterSongs.take(5).map { it.id }}"
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 失败回滚：协调器与 ExoPlayer 均未被改写，仅恢复逻辑随机开关并通知 UI/MediaSession
                logW("applyGlobalShuffle($enabled) failed, rolling back to ${coordinator.isShuffleEnabled}: ${e.message}")
                if (prepared.baseSessionVersion == coordinator.sessionVersion) {
                    logicalShuffleEnabled = coordinator.isShuffleEnabled
                    syncNativePlaybackMode()
                    onPlaybackModeChanged()
                }
            }
        }
    }

    private fun jumpToGlobalIndexInternal(
        targetGlobalIndex: Int,
        reshuffleIfShuffleEnabled: Boolean,
        reason: String
    ) {
        if (jumpJob?.isActive == true) return
        // 先只读预备，网络拉取与 MediaItem 构建全部成功后才提交，失败保留原队列 100% 一致
        val prepared = coordinator.prepareJumpToGlobalIndex(
            targetGlobalIndex = targetGlobalIndex,
            reshuffleIfShuffleEnabled = reshuffleIfShuffleEnabled,
            random = random
        ) ?: return

        expandJob?.cancel()
        retryJob?.cancel()
        modeJob?.cancel()
        coordinator.cancelInFlight()
        hasPendingRetry = false

        jumpJob = serviceScope.launch {
            try {
                val missing = coordinator.missingMetadataIds(prepared.windowIds)
                val fetched = if (missing.isNotEmpty()) {
                    withContext(ioDispatcher) { fetchSongsByIds(missing) }
                } else {
                    emptyList()
                }
                if (prepared.baseSessionVersion != coordinator.sessionVersion) return@launch

                val songs = coordinator.resolveOrderedSongs(prepared.windowIds, fetched)
                if (songs.isEmpty()) {
                    throw IllegalStateException("目标全局窗口无可播放曲目")
                }

                val items = withContext(ioDispatcher) { buildItems(songs) }
                if (prepared.baseSessionVersion != coordinator.sessionVersion || items.isEmpty()) return@launch

                if (!coordinator.commitPreparedJump(prepared, songs.map { it.id })) {
                    return@launch
                }
                pendingBoundaryAction = null
                val startIdx = prepared.localStartIndex.coerceIn(0, items.lastIndex)
                syncNativePlaybackMode()
                playerPort.setItemsAndPlay(items, startIdx)
                publishState()
                onQueueMutated()
                logI(
                    "Window $reason: jumped to globalIdx=${coordinator.windowStart + startIdx} song=${songs[startIdx].id} window=[${coordinator.windowStart},${coordinator.windowEnd})/${coordinator.totalCount} active=${playerPort.itemCount}"
                )
                onPlayerPositionChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 失败保留原队列与原窗口边界不变，保留待重试意图等待网络恢复
                logW("Window $reason failed (kept original queue intact, will retry): ${e.message}")
                if (prepared.baseSessionVersion == coordinator.sessionVersion) {
                    hasPendingRetry = true
                    scheduleRetryIfStillNeeded(prepared.baseSessionVersion)
                }
            }
        }
    }

    private fun syncNativePlaybackMode() {
        if (!coordinator.isActive) {
            playerPort.setNativePlaybackMode(logicalRepeatMode, logicalShuffleEnabled)
            return
        }
        val nativeRepeat = when {
            logicalRepeatMode == Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ONE
            // 局部窗口或全局随机下禁止 ExoPlayer 原生局部回绕，统一交由本管理器执行全量首尾循环/新一轮洗牌
            isPartialWindow() || logicalShuffleEnabled -> Player.REPEAT_MODE_OFF
            else -> logicalRepeatMode
        }
        playerPort.setNativePlaybackMode(nativeRepeat, false)
    }

    private fun scheduleRetryIfStillNeeded(expectedVersion: Long) {
        if (retryDelayMs <= 0L) return
        retryJob?.cancel()
        retryJob = serviceScope.launch {
            delay(retryDelayMs)
            // 注意：窗口末曲自然结束后 playerPort.isPlaying 为 false，但 pendingBoundaryAction != null 时仍须自动重试续播
            if (expectedVersion == coordinator.sessionVersion &&
                (hasPendingRetry || pendingBoundaryAction != null) &&
                (playerPort.isPlaying || pendingBoundaryAction != null)
            ) {
                retryPendingExpansionIfNeeded()
            }
        }
    }

    private fun publishState() {
        _windowState.value = coordinator.snapshot()
    }

    private fun logI(message: String) {
        runCatching { Log.i(TAG, message) }
    }

    private fun logW(message: String) {
        runCatching { Log.w(TAG, message) }
    }
}

/**
 * 统一 MediaItem 构造器（本地离线优先 + 无碰撞 SHA-256 缓存键），供 PlaybackService 与 MainActivity 共享。
 */
object AudioQueueItemBuilder {
    fun buildSingleMediaItem(
        activeServerUrl: String,
        storageServerUrl: String,
        username: String?,
        song: MediaFileDto,
        localPath: String?
    ): MediaItem {
        val coverUrl = WebMusicNetwork.buildCoverUrl(activeServerUrl, song.coverArt)
        val metadata = MediaMetadata.Builder()
            .setTitle(song.title ?: "未知曲目 #${song.id}")
            .setArtist(song.artist ?: "未知艺术家")
            .setAlbumTitle(song.album ?: "未知专辑")
            .apply {
                if (!coverUrl.isNullOrBlank()) {
                    setArtworkUri(Uri.parse(coverUrl))
                }
            }
            .build()

        val uri = if (localPath != null) {
            MediaImportFilter.toPlayableUri(localPath)
        } else {
            Uri.parse(WebMusicNetwork.buildStreamUrl(activeServerUrl, song.id))
        }

        return MediaItem.Builder()
            .setUri(uri)
            .setMediaId(song.id.toString())
            .apply {
                if (localPath == null) {
                    val safeCacheKey = WebMusicNetwork.generateSafeCacheKey(storageServerUrl, username, song)
                    setCustomCacheKey(safeCacheKey)
                }
            }
            .setMediaMetadata(metadata)
            .build()
    }

    fun buildMediaItemsWithOfflinePreference(
        context: Context,
        tokenManager: TokenManager,
        songs: List<MediaFileDto>
    ): List<MediaItem> {
        val storageServerUrl = tokenManager.serverUrl
        val activeServerUrl = tokenManager.activeServerUrl
        val username = tokenManager.username

        val localPaths = runCatching {
            LocalSongDatabase.getInstance(context).getLocalPathsWithImports(
                LocalSongDatabase.computeServerHash(storageServerUrl),
                LocalSongDatabase.computeUserHash(username),
                songs.map { it.id }
            )
        }.getOrDefault(emptyMap())

        val verifiedLocalPaths = if (localPaths.isEmpty()) {
            emptyMap()
        } else {
            localPaths.filterValues { path ->
                if (path.startsWith("content://")) {
                    runCatching {
                        context.contentResolver.openInputStream(Uri.parse(path))?.use { true } ?: false
                    }.getOrDefault(false)
                } else {
                    runCatching { File(path).exists() }.getOrDefault(false)
                }
            }
        }

        return songs.map { song ->
            buildSingleMediaItem(activeServerUrl, storageServerUrl, username, song, verifiedLocalPaths[song.id])
        }
    }

    suspend fun fetchSongsByIdsWithApi(tokenManager: TokenManager, ids: List<Int>): List<MediaFileDto> {
        if (ids.isEmpty()) return emptyList()
        if (tokenManager.token.isNullOrBlank()) {
            throw IllegalStateException("未登录，暂停补充播放队列")
        }
        val api: WebMusicApi = WebMusicNetwork.createApi(tokenManager)
        return api.getSongsByIds(ids)
    }
}
