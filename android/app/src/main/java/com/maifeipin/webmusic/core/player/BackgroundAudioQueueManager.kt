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

/**
 * 抽象播放器队列端口：生产环境直连 PlaybackService 持有的 ExoPlayer，单测注入纯 JVM 假播放器，
 * 彻底解耦 Activity 生命周期，确保后台销毁 Activity 后依然可靠执行滑动窗口扩展与淘汰。
 */
interface AudioQueuePlayerPort<TItem> {
    val currentIndex: Int
    val itemCount: Int
    val isPlaying: Boolean
    fun setItemsAndPlay(items: List<TItem>, startIndex: Int)
    fun appendTail(items: List<TItem>)
    fun prependHead(items: List<TItem>)
    fun removeHead(count: Int)
    fun removeTail(count: Int)
    fun insertAt(index: Int, item: TItem)
    fun removeAt(index: Int)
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

    override fun setItemsAndPlay(items: List<MediaItem>, startIndex: Int) {
        if (items.isEmpty()) return
        if (player.repeatMode == Player.REPEAT_MODE_OFF && !player.shuffleModeEnabled) {
            player.repeatMode = Player.REPEAT_MODE_ALL
        }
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
}

/**
 * 播放服务级后台音频队列管理器（阶段 2.2）：
 * 1. 由 PlaybackService 持有，完全脱离 MainActivity 生命周期；
 * 2. 负责轻量 ID 索引起播、有限滑动窗口双向扩展与远端淘汰；
 * 3. 弱网/断网导致扩展失败时不跳过缺失曲目，记录待恢复状态并在切歌、恢复播放或退避重试时自动补齐。
 */
class BackgroundAudioQueueManager<TItem>(
    private val serviceScope: CoroutineScope,
    private val playerPort: AudioQueuePlayerPort<TItem>,
    private val fetchSongsByIds: suspend (List<Int>) -> List<MediaFileDto>,
    private val buildItems: suspend (List<MediaFileDto>) -> List<TItem>,
    private val coordinator: AudioQueueWindowCoordinator = AudioQueueWindowCoordinator(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val retryDelayMs: Long = 5_000L,
    private val onQueueMutated: () -> Unit = {}
) {
    companion object {
        private const val TAG = "BgAudioQueueManager"
    }

    private var startJob: Job? = null
    private var expandJob: Job? = null
    private var retryJob: Job? = null

    @Volatile
    private var hasPendingRetry: Boolean = false

    private val _windowState = MutableStateFlow(AudioQueueWindowSnapshot())
    val windowState: StateFlow<AudioQueueWindowSnapshot> = _windowState.asStateFlow()

    val currentSnapshot: AudioQueueWindowSnapshot
        get() = coordinator.snapshot()

    fun reset() {
        startJob?.cancel()
        expandJob?.cancel()
        retryJob?.cancel()
        startJob = null
        expandJob = null
        retryJob = null
        hasPendingRetry = false
        coordinator.reset()
        publishState()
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
                seedSongs = audioSeeds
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
                // 初始窗口水化网络失败：优雅回退种子列表起播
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
            playerPort.setItemsAndPlay(items, safeStartIdx)
            onQueueMutated()
            runCatching { PlaybackTimeline.onPrepared() }
            logI(
                "Windowed queue started: total=${coordinator.totalCount} window=[${coordinator.windowStart},${coordinator.windowEnd}) startIdx=$safeStartIdx"
            )
            // 如果起播位置就在窗口边界（例如从倒数几首起播），立即评估一次扩展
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

                // 在主线程读取最新播放位置，执行追加 + 对端淘汰，保持窗口大小恒定有界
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
                publishState()
                onQueueMutated()
                logI(
                    "Window ${plan.direction} expanded +${items.size}, evicted ${outcome.evictDirection ?: "NONE"} -${outcome.evictCount}, now=[${coordinator.windowStart},${coordinator.windowEnd})/${coordinator.totalCount} active=${playerPort.itemCount}"
                )
                // 若该批次所有 ID 均已在服务端失效被清理且仍有后续曲目，立即继续向同方向顺延补齐
                if (items.isEmpty() && (coordinator.hasMoreTail || coordinator.hasMoreHead)) {
                    onPlayerPositionChanged()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 弱网/断网失败：绝不推进窗口边界，不永久跳过缺失曲目，等待网络恢复后重拉同一批次
                logW("Window ${plan.direction} expansion failed (will retry without skipping): ${e.message}")
                coordinator.failExpansion(plan)
                hasPendingRetry = true
                scheduleRetryIfStillNeeded(plan.sessionVersion)
            }
        }
    }

    /** 播放恢复或网络回归时触发一次待补齐重试。 */
    fun retryPendingExpansionIfNeeded() {
        if (hasPendingRetry && coordinator.isActive) {
            onPlayerPositionChanged()
        }
    }

    /** 将指定曲目插入当前播放位置的下一首，保持滑动窗口不变量同步。 */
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
                val insertIdx = (playerPort.currentIndex + 1).coerceIn(0, playerPort.itemCount)
                coordinator.onItemInsertedAt(insertIdx, song)
                playerPort.insertAt(insertIdx, item)
                publishState()
                onQueueMutated()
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
        publishState()
        onQueueMutated()
        onPlayerPositionChanged()
    }

    private fun scheduleRetryIfStillNeeded(expectedVersion: Long) {
        if (retryDelayMs <= 0L) return
        retryJob?.cancel()
        retryJob = serviceScope.launch {
            delay(retryDelayMs)
            if (expectedVersion == coordinator.sessionVersion && hasPendingRetry && playerPort.isPlaying) {
                onPlayerPositionChanged()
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

