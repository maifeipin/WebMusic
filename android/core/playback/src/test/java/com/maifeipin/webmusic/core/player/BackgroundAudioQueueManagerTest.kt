package com.maifeipin.webmusic.core.player

import androidx.media3.common.Player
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
import kotlin.random.Random

class BackgroundAudioQueueManagerTest {

    private data class FakeQueueItem(val id: Int, val title: String)

    /**
     * 模拟 Media3 ExoPlayer 队列行为（含头尾增删/围绕当前曲重排时 currentIndex 自动偏移与原生模式），
     * 用于无 Activity 依赖验证后台队列扩展、有限滑动窗口淘汰、全局循环、全局随机与连续插播容量严控。
     */
    private class FakeAudioQueuePlayerPort : AudioQueuePlayerPort<FakeQueueItem> {
        private val items = mutableListOf<FakeQueueItem>()
        private var _currentIndex = 0
        private var _isPlaying = false
        var nativeRepeatMode: Int = Player.REPEAT_MODE_ALL
        var nativeShuffleEnabled: Boolean = false
        var setItemsCallCount: Int = 0
        var onTransitionListener: (() -> Unit)? = null

        override val currentIndex: Int get() = _currentIndex
        override val itemCount: Int get() = items.size
        override val isPlaying: Boolean get() = _isPlaying
        override val currentMediaId: String? get() = items.getOrNull(_currentIndex)?.id?.toString()

        val currentItem: FakeQueueItem? get() = items.getOrNull(_currentIndex)
        val snapshotIds: List<Int> get() = items.map { it.id }

        override fun setItemsAndPlay(items: List<FakeQueueItem>, startIndex: Int) {
            setItemsCallCount++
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

        override fun replaceSurroundingItems(beforeItems: List<FakeQueueItem>, afterItems: List<FakeQueueItem>) {
            if (items.isEmpty()) return
            val anchor = items[_currentIndex]
            items.clear()
            items.addAll(beforeItems)
            items.add(anchor)
            items.addAll(afterItems)
            _currentIndex = beforeItems.size
        }

        override fun seekToIndexAndPlay(index: Int) {
            if (items.isEmpty()) return
            _currentIndex = index.coerceIn(0, items.lastIndex)
            _isPlaying = true
            onTransitionListener?.invoke()
        }

        override fun setNativePlaybackMode(repeatMode: Int, shuffleEnabled: Boolean) {
            nativeRepeatMode = repeatMode
            nativeShuffleEnabled = shuffleEnabled
        }

        fun simulateTrackEnded() {
            _isPlaying = false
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
        player.onTransitionListener = { manager.onPlayerPositionChanged() }

        manager.playWindowedIdQueue(
            seedSongs = (1..50).map { song(it) },
            startSongId = 1,
            idLoader = { allIds }
        )

        assertEquals(80, player.itemCount)
        assertEquals(1, player.currentItem?.id)
        assertEquals(listOf((51..80).toList()), fetchBatches)

        val playedIds = mutableListOf(player.currentItem!!.id)
        while (player.next()) {
            val curId = player.currentItem!!.id
            playedIds.add(curId)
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

        manager.playWindowedIdQueue(seedSongs = emptyList(), startSongId = 250, idLoader = { allIds })
        assertEquals(250, player.currentItem?.id)

        val backwardPlayed = mutableListOf(player.currentItem!!.id)
        while (player.previous()) {
            backwardPlayed.add(player.currentItem!!.id)
            assertTrue(player.itemCount <= 240)
            assertEquals(coordinator.activeWindowSize, player.itemCount)
        }
        assertEquals((250 downTo 1).toList(), backwardPlayed)
        assertEquals(0, coordinator.windowStart)
        assertTrue(coordinator.hasMoreTail)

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

        val playedIds = mutableListOf(player.currentItem!!.id)
        repeat(63) {
            assertTrue(player.next())
            playedIds.add(player.currentItem!!.id)
        }
        assertEquals(64, player.currentItem?.id)
        networkDown.set(true)

        repeat(6) {
            assertTrue(player.next())
            playedIds.add(player.currentItem!!.id)
        }
        assertEquals(70, player.currentItem?.id)
        assertEquals(80, coordinator.windowEnd)
        assertEquals(80, player.itemCount)

        networkDown.set(false)
        player.pause()
        player.resume()
        manager.retryPendingExpansionIfNeeded()

        assertEquals(130, coordinator.windowEnd)
        assertEquals(130, player.itemCount)
        assertEquals(81, player.snapshotIds[80])

        while (player.next()) {
            playedIds.add(player.currentItem!!.id)
        }
        assertEquals(allIds, playedIds)
        scope.cancel()
    }

    @Test
    fun sequenceLoop1052TracksWrapsFrom1052To1AndFrom1To1052Globally() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val player = FakeAudioQueuePlayerPort()
        val coordinator = AudioQueueWindowCoordinator(
            initialWindowSize = 80,
            chunkSize = 50,
            leadingPadding = 15,
            prefetchThreshold = 15,
            maxWindowSize = 240
        )
        val allIds = (1..1052).toList()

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

        manager.setPlaybackMode(Player.REPEAT_MODE_ALL, shuffleEnabled = false)
        manager.playWindowedIdQueue(seedSongs = emptyList(), startSongId = 1, idLoader = { allIds })

        // 局部窗口下底层 ExoPlayer 必须处于 REPEAT_MODE_OFF，防止局部回绕
        assertEquals(Player.REPEAT_MODE_OFF, player.nativeRepeatMode)

        // 从 #1 点击上一首：直接全局回绕至 #1052（而非窗口末尾 #80）
        assertTrue(manager.handleSeekPrevious())
        assertEquals(1052, player.currentItem?.id)
        assertEquals(972, coordinator.windowStart)
        assertEquals(1052, coordinator.windowEnd)

        // 在 #1052（位于 [972, 1052) 尾部）触发自然播放结束：必须直接回到全局 #1（而非窗口头部 #973）
        manager.onPlaybackEnded()
        assertEquals(1, player.currentItem?.id)
        assertEquals(0, coordinator.windowStart)
        assertEquals(80, coordinator.windowEnd)

        // 一路顺序播放到 #1052，再按下一首回到 #1
        while (player.next()) {
            assertTrue(player.itemCount <= 240)
        }
        assertEquals(1052, player.currentItem?.id)
        assertEquals(812, coordinator.windowStart)
        assertEquals(240, player.itemCount)

        assertTrue(manager.handleSeekNext())
        assertEquals(1, player.currentItem?.id)
        assertEquals(0, coordinator.windowStart)
        scope.cancel()
    }

    @Test
    fun globalShuffleCoversFull1052IdSetWithoutInterruptingCurrentTrack() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val player = FakeAudioQueuePlayerPort()
        val coordinator = AudioQueueWindowCoordinator(
            initialWindowSize = 80,
            chunkSize = 50,
            leadingPadding = 15,
            prefetchThreshold = 15,
            maxWindowSize = 240
        )
        val allIds = (1..1052).toList()

        val manager = BackgroundAudioQueueManager(
            serviceScope = scope,
            playerPort = player,
            fetchSongsByIds = { ids -> ids.map { song(it) } },
            buildItems = { songs -> songs.map { FakeQueueItem(it.id, it.title ?: "") } },
            coordinator = coordinator,
            ioDispatcher = Dispatchers.Unconfined,
            retryDelayMs = 0L,
            random = Random(2026)
        )
        player.onTransitionListener = { manager.onPlayerPositionChanged() }

        manager.playWindowedIdQueue(seedSongs = emptyList(), startSongId = 1, idLoader = { allIds })
        val initialSetCalls = player.setItemsCallCount
        assertEquals(1, player.currentItem?.id)

        // 开启全局随机：不调用 setItemsAndPlay（不中断当前曲 #1），且后续窗口覆盖远超 240 的全局 ID
        manager.setPlaybackMode(Player.REPEAT_MODE_ALL, shuffleEnabled = true)
        assertEquals(initialSetCalls, player.setItemsCallCount)
        assertEquals(1, player.currentItem?.id)
        assertTrue(coordinator.isShuffleEnabled)
        assertFalse(player.nativeShuffleEnabled)
        assertTrue(
            "Global shuffle window should include IDs far beyond 240",
            player.snapshotIds.any { it > 800 }
        )

        // 连续遍历完完整一轮 1052 首：不重不漏覆盖全量 ID 且活跃窗口恒 <= 240
        val visited = mutableListOf(player.currentItem!!.id)
        while (player.next()) {
            visited.add(player.currentItem!!.id)
            assertTrue(player.itemCount <= 240)
            assertEquals(coordinator.activeWindowSize, player.itemCount)
        }
        assertEquals(1052, visited.size)
        assertEquals(allIds.toSet(), visited.toSet())

        // 关闭随机：不中断当前播放曲目并恢复顺序上下文
        val anchorBeforeUnshuffle = player.currentItem!!.id
        val setCallsBeforeUnshuffle = player.setItemsCallCount
        manager.setPlaybackMode(Player.REPEAT_MODE_ALL, shuffleEnabled = false)
        assertEquals(setCallsBeforeUnshuffle, player.setItemsCallCount)
        assertEquals(anchorBeforeUnshuffle, player.currentItem?.id)
        assertFalse(coordinator.isShuffleEnabled)
        // 恢复顺序后窗口内曲目应严格递增
        val sortedWindow = player.snapshotIds
        assertEquals(sortedWindow.sorted(), sortedWindow)
        scope.cancel()
    }

    @Test
    fun consecutiveInsertNextAt240WindowCapNeverExceeds240OrInterruptsCurrentTrack() = runBlocking {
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
        // 向前走到窗口满载 240 首（#225 左右）
        repeat(224) { assertTrue(player.next()) }
        assertEquals(240, player.itemCount)
        val playingBeforeInserts = player.currentItem!!.id
        val setCallsBefore = player.setItemsCallCount

        // 在 240 满窗状态下连续执行 25 次「下一首播放」
        for (extraId in 9001..9025) {
            manager.insertNextInQueue(song(extraId))
            assertTrue("Active window exceeded 240 after inserting $extraId: ${player.itemCount}", player.itemCount <= 240)
            assertEquals(coordinator.activeWindowSize, player.itemCount)
            // 当前正在播放曲目不被打断、ID 保持不变
            assertEquals(playingBeforeInserts, player.currentItem?.id)
            assertEquals(setCallsBefore, player.setItemsCallCount)
            // 刚插播的曲目紧跟在当前曲目之后
            assertEquals(extraId, player.snapshotIds[player.currentIndex + 1])
        }

        // 切到下一首立即播放最后插播的 9025
        assertTrue(player.next())
        assertEquals(9025, player.currentItem?.id)
        scope.cancel()
    }

    @Test
    fun globalWrapAndShuffleFailureRollsBackCleanlyWithoutCorruptingQueue() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val player = FakeAudioQueuePlayerPort()
        val coordinator = AudioQueueWindowCoordinator(
            initialWindowSize = 80,
            chunkSize = 50,
            leadingPadding = 15,
            prefetchThreshold = 15,
            maxWindowSize = 240
        )
        val allIds = (1..1052).toList()
        val networkDown = AtomicBoolean(false)
        var modeRollbackCallbacks = 0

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
            retryDelayMs = 0L,
            random = Random(99),
            onPlaybackModeChanged = { modeRollbackCallbacks++ }
        )
        player.onTransitionListener = { manager.onPlayerPositionChanged() }

        manager.playWindowedIdQueue(seedSongs = emptyList(), startSongId = 1, idLoader = { allIds })
        assertEquals(0, coordinator.windowStart)
        assertEquals(80, coordinator.windowEnd)

        // 1. 断网状态下切换全局随机：必须完整回滚，协调器与播放器队列保持原样一致
        networkDown.set(true)
        manager.setPlaybackMode(Player.REPEAT_MODE_ALL, shuffleEnabled = true)
        assertFalse(coordinator.isShuffleEnabled)
        assertFalse(manager.logicalShuffleEnabled)
        assertEquals(1, modeRollbackCallbacks)
        assertEquals(0, coordinator.windowStart)
        assertEquals(80, coordinator.windowEnd)
        assertEquals(80, player.itemCount)
        assertEquals(1, player.currentItem?.id)

        // 2. 恢复网络走到全量末曲 #1052（窗口 [812, 1052)），再断网触发全局循环回绕
        networkDown.set(false)
        while (player.next()) { /* walk to #1052 */ }
        assertEquals(1052, player.currentItem?.id)
        assertEquals(812, coordinator.windowStart)
        assertEquals(1052, coordinator.windowEnd)

        networkDown.set(true)
        player.simulateTrackEnded()
        manager.onPlaybackEnded()
        // 断网全局回绕失败：原队列与窗口边界不得被污染（仍严格保持 [812, 1052) 与 240 条）
        assertEquals(812, coordinator.windowStart)
        assertEquals(1052, coordinator.windowEnd)
        assertEquals(240, player.itemCount)
        assertEquals(1052, player.currentItem?.id)

        // 3. 网络恢复后自动重试全局回绕：无缝回到全局 #1 并自动起播
        networkDown.set(false)
        manager.retryPendingExpansionIfNeeded()
        assertEquals(1, player.currentItem?.id)
        assertTrue(player.isPlaying)
        assertEquals(0, coordinator.windowStart)
        assertEquals(80, coordinator.windowEnd)
        scope.cancel()
    }

    @Test
    fun weakNetworkAtWindowTailNaturalEndAutoAdvancesToNextTrackOnNetworkRecovery() = runBlocking {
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
        // 播到 #64（尚未触发预取），随后断网
        repeat(63) { assertTrue(player.next()) }
        assertEquals(64, player.currentItem?.id)
        networkDown.set(true)

        // 依靠已缓存曲目一路播完局部窗口末曲 #80（第 80 首），预取 [81..130] 全部失败
        repeat(16) { assertTrue(player.next()) }
        assertEquals(80, player.currentItem?.id)
        assertEquals(80, coordinator.windowEnd)
        assertEquals(80, player.itemCount)

        // 第 80 首自然播放结束（STATE_ENDED，isPlaying=false），此时仍断网：保留待续播下一首意图
        player.simulateTrackEnded()
        manager.onPlaybackEnded()
        assertFalse(player.isPlaying)
        assertEquals(80, player.currentItem?.id)
        assertEquals(80, coordinator.windowEnd)

        // 网络恢复触发自动重试：无需用户再次点击，自动补齐 [81..130] 并直接切到 #81 开始播放！
        networkDown.set(false)
        manager.retryPendingExpansionIfNeeded()
        assertEquals(130, coordinator.windowEnd)
        assertEquals(130, player.itemCount)
        assertEquals(81, player.currentItem?.id)
        assertTrue("Expected player to auto-resume playing #81 after network recovery", player.isPlaying)
        scope.cancel()
    }
}
