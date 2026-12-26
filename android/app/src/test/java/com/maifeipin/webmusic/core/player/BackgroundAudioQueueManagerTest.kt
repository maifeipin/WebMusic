package com.maifeipin.webmusic.core.player

import com.maifeipin.webmusic.core.network.MediaFileDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class BackgroundAudioQueueManagerTest {

    private data class FakeQueueItem(val id: Int, val title: String)

    /**
     * 模拟 Media3 ExoPlayer 队列行为（含头尾增删时 currentIndex 自动偏移与切歌监听），
     * 用于无 Activity 依赖验证后台队列扩展、有限滑动窗口淘汰与弱网恢复。
     */
    private class FakeAudioQueuePlayerPort : AudioQueuePlayerPort<FakeQueueItem> {
        private val items = mutableListOf<FakeQueueItem>()
        private var _currentIndex = 0
        private var _isPlaying = false
        var onTransitionListener: (() -> Unit)? = null

        override val currentIndex: Int get() = _currentIndex
        override val itemCount: Int get() = items.size
        override val isPlaying: Boolean get() = _isPlaying

        val currentItem: FakeQueueItem? get() = items.getOrNull(_currentIndex)
        val snapshotIds: List<Int> get() = items.map { it.id }

        override fun setItemsAndPlay(items: List<FakeQueueItem>, startIndex: Int) {
            this.items.clear()
            this.items.addAll(items)
            _currentIndex = startIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
            _isPlaying = items.isNotEmpty()
        }

        override fun appendTail(items: List<FakeQueueItem>) {
            this.items.addAll(items)
        }

        override fun prependHead(items: List<FakeQueueItem>) {
            if (items.isEmpty()) return
            this.items.addAll(0, items)
            _currentIndex += items.size
        }

        override fun removeHead(count: Int) {
            val safe = count.coerceAtMost(items.size)
            if (safe <= 0) return
            repeat(safe) { items.removeAt(0) }
            _currentIndex = (_currentIndex - safe).coerceAtLeast(0)
        }

        override fun removeTail(count: Int) {
            val safe = count.coerceAtMost(items.size)
            if (safe <= 0) return
            repeat(safe) { items.removeAt(items.lastIndex) }
            if (items.isNotEmpty()) {
                _currentIndex = _currentIndex.coerceAtMost(items.lastIndex)
            }
        }

        override fun insertAt(index: Int, item: FakeQueueItem) {
            val safe = index.coerceIn(0, items.size)
            items.add(safe, item)
            if (safe <= _currentIndex) _currentIndex++
        }

        override fun removeAt(index: Int) {
            if (index !in items.indices) return
            items.removeAt(index)
            if (index < _currentIndex) _currentIndex--
            if (items.isNotEmpty()) _currentIndex = _currentIndex.coerceAtMost(items.lastIndex)
        }

        fun next(): Boolean {
            if (_currentIndex + 1 >= items.size) return false
            _currentIndex++
            onTransitionListener?.invoke()
            return true
        }

        fun previous(): Boolean {
            if (_currentIndex - 1 < 0) return false
            _currentIndex--
            onTransitionListener?.invoke()
            return true
        }

        fun pause() {
            _isPlaying = false
        }

        fun resume() {
            _isPlaying = true
        }
    }

    private fun song(id: Int): MediaFileDto = MediaFileDto(
        id = id,
        filePath = "Music/Track_$id.flac",
        scanSourceId = 22,
        parentPath = "Music",
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        genre = null,
        year = 2025,
        duration = null,
        sizeBytes = 10_000_000L,
        fileHash = "h_$id",
        mediaType = "audio"
    )

    @Test
    fun favorites198TracksPlayContinuouslyAcross80To81And130To131() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val player = FakeAudioQueuePlayerPort()
        val allIds = (1..198).toList()
        val fetchBatches = mutableListOf<List<Int>>()

        val manager = BackgroundAudioQueueManager(
            serviceScope = scope,
            playerPort = player,
            fetchSongsByIds = { ids ->
                fetchBatches.add(ids)
                ids.map { song(it) }
            },
            buildItems = { songs -> songs.map { FakeQueueItem(it.id, it.title ?: "") } },
            ioDispatcher = Dispatchers.Unconfined,
            retryDelayMs = 0L
        )
        // 模拟 PlaybackService 直接监听 ExoPlayer（不依赖任何 Activity）
        player.onTransitionListener = { manager.onPlayerPositionChanged() }

        manager.playWindowedIdQueue(
            seedSongs = (1..50).map { song(it) },
            startSongId = 1,
            idLoader = { allIds }
        )

        assertEquals(80, player.itemCount)
        assertEquals(1, player.currentItem?.id)
        // 初始仅水化缺失的 30 首（51..80），复用前 50 首种子
        assertEquals(listOf((51..80).toList()), fetchBatches)

        val playedIds = mutableListOf(player.currentItem!!.id)
        while (player.next()) {
            val curId = player.currentItem!!.id
            playedIds.add(curId)
            // 关键衔接点校验：80 -> 81 与 130 -> 131
            if (curId == 81) {
                assertEquals(80, playedIds[playedIds.size - 2])
            }
            if (curId == 131) {
                assertEquals(130, playedIds[playedIds.size - 2])
            }
        }

        assertEquals(allIds, playedIds)
        assertEquals(198, player.itemCount)
        assertFalse(manager.currentSnapshot.hasMoreTail)
        scope.cancel()
    }

    @Test
    fun large500TrackQueueKeepsBoundedSlidingWindowAtEveryStep() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val player = FakeAudioQueuePlayerPort()
        val coordinator = AudioQueueWindowCoordinator(
            initialWindowSize = 80,
            chunkSize = 50,
            leadingPadding = 15,
            prefetchThreshold = 15,
            maxWindowSize = 240
        )
        val allIds = (1..500).toList()

        val manager = BackgroundAudioQueueManager(
            serviceScope = scope,
            playerPort = player,
            fetchSongsByIds = { ids -> ids.map { song(it) } },
            buildItems = { songs -> songs.map { FakeQueueItem(it.id, it.title ?: "") } },
            coordinator = coordinator,
            ioDispatcher = Dispatchers.Unconfined,
            retryDelayMs = 0L
        )
        player.onTransitionListener = { manager.onPlayerPositionChanged() }

        manager.playWindowedIdQueue(seedSongs = emptyList(), startSongId = 1, idLoader = { allIds })

        val playedIds = mutableListOf(player.currentItem!!.id)
        var maxObservedActiveCount = player.itemCount

        while (player.next()) {
            val cur = player.currentItem!!
            playedIds.add(cur.id)
            maxObservedActiveCount = maxOf(maxObservedActiveCount, player.itemCount)
            assertTrue(
                "Active MediaItem count ${player.itemCount} exceeded maxWindowSize 240 at song #${cur.id}",
                player.itemCount <= 240
            )
            assertEquals(coordinator.activeWindowSize, player.itemCount)
            // 窗口首尾 ID 与当前协调器索引严格一致
            assertEquals(allIds[coordinator.windowStart], player.snapshotIds.first())
            assertEquals(allIds[coordinator.windowEnd - 1], player.snapshotIds.last())
        }

        assertEquals(allIds, playedIds)
        assertEquals(240, maxObservedActiveCount)
        assertEquals(240, player.itemCount)
        assertTrue(coordinator.hasMoreHead)
        assertFalse(coordinator.hasMoreTail)
        scope.cancel()
    }

    @Test
    fun midSongStartExpandsBidirectionallyAndEvictsOppositeEnd() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val player = FakeAudioQueuePlayerPort()
        val coordinator = AudioQueueWindowCoordinator(
            initialWindowSize = 80,
            chunkSize = 50,
            leadingPadding = 15,
            prefetchThreshold = 15,
            maxWindowSize = 240
        )
        val allIds = (1..500).toList()

        val manager = BackgroundAudioQueueManager(
            serviceScope = scope,
            playerPort = player,
            fetchSongsByIds = { ids -> ids.map { song(it) } },
            buildItems = { songs -> songs.map { FakeQueueItem(it.id, it.title ?: "") } },
            coordinator = coordinator,
            ioDispatcher = Dispatchers.Unconfined,
            retryDelayMs = 0L
        )
        player.onTransitionListener = { manager.onPlayerPositionChanged() }

        // 从中间曲目 #250 起播
        manager.playWindowedIdQueue(seedSongs = emptyList(), startSongId = 250, idLoader = { allIds })
        assertEquals(250, player.currentItem?.id)

        // 先向前一路切歌直到 #1（触发多次 HEAD 扩展 + TAIL 淘汰）
        val backwardPlayed = mutableListOf(player.currentItem!!.id)
        while (player.previous()) {
            backwardPlayed.add(player.currentItem!!.id)
            assertTrue(player.itemCount <= 240)
            assertEquals(coordinator.activeWindowSize, player.itemCount)
        }
        assertEquals((250 downTo 1).toList(), backwardPlayed)
        assertEquals(0, coordinator.windowStart)
        assertTrue(coordinator.hasMoreTail)

        // 再从 #1 向后一路切歌直到 #500（触发多次 TAIL 扩展 + HEAD 淘汰）
        val forwardPlayed = mutableListOf(player.currentItem!!.id)
        while (player.next()) {
            forwardPlayed.add(player.currentItem!!.id)
            assertTrue(player.itemCount <= 240)
            assertEquals(coordinator.activeWindowSize, player.itemCount)
        }
        assertEquals(allIds, forwardPlayed)
        assertEquals(500, coordinator.windowEnd)
        assertTrue(coordinator.hasMoreHead)
        scope.cancel()
    }

    @Test
    fun weakNetworkFailureNeverSkipsTracksAndRecoversOnNetworkRestore() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val player = FakeAudioQueuePlayerPort()
        val coordinator = AudioQueueWindowCoordinator(
            initialWindowSize = 80,
            chunkSize = 50,
            leadingPadding = 15,
            prefetchThreshold = 15,
            maxWindowSize = 240
        )
        val allIds = (1..198).toList()
        val networkDown = AtomicBoolean(false)

        val manager = BackgroundAudioQueueManager(
            serviceScope = scope,
            playerPort = player,
            fetchSongsByIds = { ids ->
                if (networkDown.get()) throw IOException("simulated offline")
                ids.map { song(it) }
            },
            buildItems = { songs -> songs.map { FakeQueueItem(it.id, it.title ?: "") } },
            coordinator = coordinator,
            ioDispatcher = Dispatchers.Unconfined,
            retryDelayMs = 0L
        )
        player.onTransitionListener = { manager.onPlayerPositionChanged() }

        manager.playWindowedIdQueue(seedSongs = (1..50).map { song(it) }, startSongId = 1, idLoader = { allIds })
        assertEquals(80, player.itemCount)

        // 切歌到 #64（尚未触及预取阈值），此时模拟断网
        val playedIds = mutableListOf(player.currentItem!!.id)
        repeat(63) {
            assertTrue(player.next())
            playedIds.add(player.currentItem!!.id)
        }
        assertEquals(64, player.currentItem?.id)
        networkDown.set(true)

        // 继续切歌穿过阈值到 #70：多次尝试拉取 [81..130] 失败，但绝不推进 windowEnd 跳过曲目
        repeat(6) {
            assertTrue(player.next())
            playedIds.add(player.currentItem!!.id)
        }
        assertEquals(70, player.currentItem?.id)
        assertEquals(80, coordinator.windowEnd)
        assertEquals(80, player.itemCount)

        // 网络恢复 + 播放器恢复播放触发待补齐重试 -> 精确补回 [81..130] 无一首遗漏
        networkDown.set(false)
        player.pause()
        player.resume()
        manager.retryPendingExpansionIfNeeded()

        assertEquals(130, coordinator.windowEnd)
        assertEquals(130, player.itemCount)
        assertEquals(81, player.snapshotIds[80])

        // 继续播放至 #198：全量 1..198 零遗漏
        while (player.next()) {
            playedIds.add(player.currentItem!!.id)
        }
        assertEquals(allIds, playedIds)
        scope.cancel()
    }
}
