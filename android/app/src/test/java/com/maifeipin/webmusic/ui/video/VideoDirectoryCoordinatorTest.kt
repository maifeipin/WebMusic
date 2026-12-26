package com.maifeipin.webmusic.ui.video

import com.maifeipin.webmusic.core.network.DirectoryNodeDto
import com.maifeipin.webmusic.core.network.DirectoryPlaylistResponse
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.PagedResult
import com.maifeipin.webmusic.core.player.DirectoryResumeAction
import com.maifeipin.webmusic.core.player.KeyValueStore
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoPlaybackSource
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import com.maifeipin.webmusic.ui.components.formatVideoPlayerSubtitle
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

private class FakeVideoDirectoryDataSource : VideoDirectoryRemoteDataSource {
    val getDirectoryCalls = AtomicInteger(0)
    val getMediaFilesCalls = AtomicInteger(0)
    val getDirectoryPlaylistCalls = AtomicInteger(0)

    data class PlaylistCall(
        val sourceId: Int?,
        val path: String?,
        val recursive: Boolean,
        val sortBy: String?,
        val sortDirection: String?
    )

    val playlistCallLog = mutableListOf<PlaylistCall>()

    var onGetDirectory: suspend (path: String?, sourceId: Int?, mediaType: String?, foldersOnly: Boolean) -> List<DirectoryNodeDto> =
        { _, _, _, _ -> emptyList() }

    var onGetMediaFiles: suspend (
        page: Int,
        pageSize: Int,
        search: String?,
        sourceId: Int?,
        path: String?,
        recursive: Boolean?,
        sortBy: String?,
        sortDirection: String?,
        locateMediaId: Int?
    ) -> PagedResult<MediaFileDto> = { page, pageSize, _, _, _, _, _, _, _ ->
        PagedResult(total = 0, page = page, pageSize = pageSize, files = emptyList())
    }

    var onGetDirectoryPlaylist: suspend (
        sourceId: Int?,
        path: String?,
        recursive: Boolean,
        sortBy: String?,
        sortDirection: String?
    ) -> DirectoryPlaylistResponse = { sourceId, path, recursive, sortBy, _ ->
        DirectoryPlaylistResponse(
            total = 0,
            sourceId = sourceId,
            path = path,
            recursive = recursive,
            sortBy = sortBy,
            items = emptyList()
        )
    }

    override suspend fun getDirectory(
        path: String?,
        sourceId: Int?,
        mediaType: String?,
        foldersOnly: Boolean
    ): List<DirectoryNodeDto> {
        getDirectoryCalls.incrementAndGet()
        return onGetDirectory(path, sourceId, mediaType, foldersOnly)
    }

    override suspend fun getMediaFiles(
        page: Int,
        pageSize: Int,
        search: String?,
        mediaType: String?,
        sourceId: Int?,
        path: String?,
        recursive: Boolean?,
        sortBy: String?,
        sortDirection: String?,
        locateMediaId: Int?
    ): PagedResult<MediaFileDto> {
        getMediaFilesCalls.incrementAndGet()
        return onGetMediaFiles(page, pageSize, search, sourceId, path, recursive, sortBy, sortDirection, locateMediaId)
    }

    override suspend fun getDirectoryPlaylist(
        sourceId: Int?,
        path: String?,
        recursive: Boolean,
        mediaType: String,
        sortBy: String?,
        sortDirection: String?
    ): DirectoryPlaylistResponse {
        getDirectoryPlaylistCalls.incrementAndGet()
        playlistCallLog.add(PlaylistCall(sourceId, path, recursive, sortBy, sortDirection))
        return onGetDirectoryPlaylist(sourceId, path, recursive, sortBy, sortDirection)
    }
}

private class CoordinatorTestKeyValueStore : KeyValueStore {
    private val map = LinkedHashMap<String, String>()
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String) { map[key] = value }
    override fun remove(key: String) { map.remove(key) }
}

class VideoDirectoryCoordinatorTest {

    private fun video(
        id: Int,
        title: String,
        parentPath: String,
        sourceId: Int = 1,
        durationSec: Double = 720.0
    ) = MediaFileDto(
        id = id,
        filePath = "$parentPath/$title.mp4",
        title = title,
        artist = null,
        album = null,
        genre = "儿童动画",
        year = null,
        duration = durationSec.toString(),
        sizeBytes = 100_000_000L,
        fileHash = null,
        totalSeconds = durationSec,
        mediaType = "video",
        scanSourceId = sourceId,
        parentPath = parentPath
    )

    @Test
    fun `in-directory search playback uses item actual parent directory so next episode belongs to right series`() = runBlocking {
        // 场景：用户在「儿童动画」外层目录执行目录内搜索（会自动递归子树），点播子目录「超级飞侠/第十季」中的第 16 集
        val outerDir = DirectoryRef(sourceId = 1, path = "儿童动画", displayName = "儿童动画")
        val outerDirectEp = video(1, "儿童动画宣传片", parentPath = "儿童动画", sourceId = 1)
        val targetEp16 = video(16, "第16集", parentPath = "儿童动画/超级飞侠/第十季", sourceId = 1)
        val targetEp17 = video(17, "第17集", parentPath = "儿童动画/超级飞侠/第十季", sourceId = 1)

        val stateWithSearch = DirectoryViewState(
            ref = outerDir,
            recursive = false,
            sortDescending = false,
            inDirectorySearch = "16",
            searchActive = true,
            videos = listOf(targetEp16),
            fullPlaylist = listOf(outerDirectEp) // 外层直属目录的旧选集，绝不能被误用
        )

        val (ctx, initialCandidates) = resolveDirectoryItemPlayback(stateWithSearch, targetEp16)

        // 播放上下文必须指向视频真实所属目录，而不是外层「儿童动画」
        assertEquals(VideoPlaybackSource.SEARCH, ctx.source)
        assertEquals(1, ctx.sourceId)
        assertEquals("儿童动画/超级飞侠/第十季", ctx.normalizedDirectoryPath)
        assertFalse(ctx.recursive)
        assertEquals(listOf(targetEp16), initialCandidates)

        // 用该上下文向协调器拉取完整选集，下一集必须是「超级飞侠/第十季」的第 17 集
        val fake = FakeVideoDirectoryDataSource().apply {
            onGetDirectoryPlaylist = { srcId, path, _, _, _ ->
                if (srcId == 1 && path == "儿童动画/超级飞侠/第十季") {
                    DirectoryPlaylistResponse(total = 2, sourceId = srcId, path = path, items = listOf(targetEp16, targetEp17))
                } else {
                    DirectoryPlaylistResponse(total = 1, sourceId = srcId, path = path, items = listOf(outerDirectEp))
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = VideoDirectoryCoordinator(
                scope = scope,
                dataSource = fake,
                ioDispatcher = Dispatchers.Unconfined,
                readDirectoryState = { stateWithSearch },
                writeDirectoryState = {},
                writeContinueWatchingNextUp = {}
            )
            val playlist = coordinator.getOrFetchPlaylist(
                PlaylistCacheKey(
                    sourceId = ctx.sourceId,
                    normalizedPath = ctx.normalizedDirectoryPath.orEmpty(),
                    recursive = ctx.recursive,
                    sortBy = ctx.effectiveSortBy(),
                    sortDirection = ctx.effectiveSortDirection()
                )
            )
            val idx = playlist.indexOfFirst { it.id == targetEp16.id }
            assertEquals(0, idx)
            assertEquals(17, playlist[idx + 1].id)
            assertEquals("儿童动画/超级飞侠/第十季", playlist[idx + 1].parentPath)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `60-second continuous playback does not repeatedly refetch unchanged full directory playlists`() = runBlocking {
        var now = 1_000L
        val store = CoordinatorTestKeyValueStore()
        val repo = VideoWatchRepository(store) { now }
        val server = "https://music.example.com"

        val ep1 = video(1, "第01集", parentPath = "超级飞侠/第十季", sourceId = 1)
        val ep2 = video(2, "第02集", parentPath = "超级飞侠/第十季", sourceId = 1)
        val epPlaying = video(10, "演唱会2025", parentPath = "演唱会", sourceId = 1, durationSec = 3600.0)
        val seriesCtx = VideoPlaybackContext.forDirectory(DirectoryRef(1, "超级飞侠/第十季", "第十季"), recursive = false)
        val concertCtx = VideoPlaybackContext.forDirectory(DirectoryRef(1, "演唱会", "演唱会"), recursive = false)

        // 历史中已有 1 张已完成剧集卡片（需推导 NEXT_UP）
        repo.markCompleted(server, "alice", ep1, seriesCtx, durationMs = 720_000L)

        var resolvedNextUp: Map<Int, MediaFileDto> = emptyMap()
        val fake = FakeVideoDirectoryDataSource().apply {
            onGetDirectoryPlaylist = { srcId, path, rec, sortBy, _ ->
                DirectoryPlaylistResponse(
                    total = 2,
                    sourceId = srcId,
                    path = path,
                    recursive = rec,
                    sortBy = sortBy,
                    items = listOf(ep1, ep2)
                )
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = VideoDirectoryCoordinator(
                scope = scope,
                dataSource = fake,
                ioDispatcher = Dispatchers.Unconfined,
                clock = { now },
                playlistCacheTtlMs = 60_000L,
                readDirectoryState = { null },
                writeDirectoryState = {},
                writeContinueWatchingNextUp = { resolvedNextUp = it }
            )

            // 1. 首次进入首页解析下一集：恰好发 1 次完整选集请求
            coordinator.resolveContinueWatchingNextUpIfNeeded(
                cards = repo.getContinueWatchingCards(server, "alice"),
                isAuthenticated = true,
                force = false
            )
            assertEquals(1, fake.getDirectoryPlaylistCalls.get())
            assertEquals(2, resolvedNextUp[1]?.id)

            // 2. 模拟连续播放 60 秒（每 10 秒保存一次进度，共 6 次）：
            //    - 断点保存仅刷新本地状态，不触发 NEXT_UP 请求；
            //    - 即使外部顺带调用 resolveContinueWatchingNextUpIfNeeded（force=false），因已完成卡片指纹未变化，也必须 0 次新增请求；
            //    - 同一 60 秒内打开该目录或播放器读取选集命中内存缓存，同样 0 次新增请求。
            for (tick in 1..6) {
                now += 10_000L
                repo.savePlaybackProgress(
                    canonicalServerUrl = server,
                    username = "alice",
                    song = epPlaying,
                    playbackContext = concertCtx,
                    positionMs = tick * 10_000L,
                    durationMs = 3_600_000L
                )
                coordinator.resolveContinueWatchingNextUpIfNeeded(
                    cards = repo.getContinueWatchingCards(server, "alice"),
                    isAuthenticated = true,
                    force = false
                )
            }
            assertEquals(1, fake.getDirectoryPlaylistCalls.get())

            // 3. 在 TTL（60s）内直接读取同一目录选集：命中缓存，仍为 1 次
            val cachedItems = coordinator.getOrFetchPlaylist(
                PlaylistCacheKey(
                    sourceId = 1,
                    normalizedPath = "超级飞侠/第十季",
                    recursive = false,
                    sortBy = "episode",
                    sortDirection = "asc"
                )
            )
            assertEquals(listOf(1, 2), cachedItems.map { it.id })
            assertEquals(1, fake.getDirectoryPlaylistCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `weak network rapid sort toggle cancels stale bidirectional paging with zero duplicates or overwrite`() = runBlocking {
        val dirRef = DirectoryRef(sourceId = 1, path = "动画/长篇", displayName = "长篇")
        val ascPage1 = listOf(video(1, "第01集", "动画/长篇"), video(2, "第02集", "动画/长篇"))
        val ascPage2 = listOf(video(41, "第41集", "动画/长篇"), video(42, "第42集", "动画/长篇"))
        val descPage1 = listOf(video(80, "第80集", "动画/长篇"), video(79, "第79集", "动画/长篇"))
        val descPage0 = listOf(video(40, "第40集", "动画/长篇"), video(39, "第39集", "动画/长篇"))

        val slowAscPage2 = CompletableDeferred<PagedResult<MediaFileDto>>()
        val slowDescPrevPage = CompletableDeferred<PagedResult<MediaFileDto>>()

        var currentState: DirectoryViewState? = DirectoryViewState(
            ref = dirRef,
            recursive = false,
            sortDescending = false,
            videos = ascPage1,
            totalVideos = 80,
            loadedStartPage = 1,
            loadedEndPage = 1
        )

        val fake = FakeVideoDirectoryDataSource().apply {
            onGetDirectory = { _, _, _, _ -> emptyList() }
            onGetMediaFiles = { page, pageSize, _, _, _, _, _, sortDir, _ ->
                when {
                    sortDir == "asc" && page == 2 -> slowAscPage2.await()
                    sortDir == "desc" && page == 1 && currentState?.isLoadingPrev == true -> slowDescPrevPage.await()
                    sortDir == "desc" && page == 1 -> PagedResult(total = 80, page = 1, pageSize = pageSize, files = descPage1)
                    else -> PagedResult(total = 80, page = page, pageSize = pageSize, files = ascPage1)
                }
            }
            onGetDirectoryPlaylist = { srcId, path, rec, sortBy, sortDir ->
                val items = if (sortDir == "desc") descPage1 else ascPage1
                DirectoryPlaylistResponse(total = items.size, sourceId = srcId, path = path, recursive = rec, sortBy = sortBy, items = items)
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = VideoDirectoryCoordinator(
                scope = scope,
                dataSource = fake,
                ioDispatcher = Dispatchers.Unconfined,
                readDirectoryState = { currentState },
                writeDirectoryState = { currentState = it },
                writeContinueWatchingNextUp = {}
            )

            // 1. 弱网触发正序「加载下一页」（挂起在 slowAscPage2）
            coordinator.loadNextPage()
            assertTrue(currentState!!.isLoadingNext)

            // 2. 在旧分页请求未返回前，用户立刻切换为倒序
            val descState = currentState!!.copy(
                sortDescending = true,
                videos = emptyList(),
                fullPlaylist = emptyList(),
                loadedStartPage = 1,
                loadedEndPage = 1
            )
            currentState = descState
            coordinator.fetchDirectoryContent(
                state = descState,
                targetPage = 1,
                locateMediaId = null,
                loadFullPlaylist = true
            )

            // 3. 此时旧的正序第 2 页迟到返回 —— 必须已被取消/版本拦截，绝不混入倒序列表
            slowAscPage2.complete(PagedResult(total = 80, page = 2, pageSize = 40, files = ascPage2))

            assertNotNull(currentState)
            assertFalse(currentState!!.isLoading)
            assertFalse(currentState!!.isLoadingNext)
            assertEquals(listOf(80, 79), currentState!!.videos.map { it.id })
            assertEquals(listOf(80, 79), currentState!!.fullPlaylist.map { it.id })
            assertEquals(currentState!!.videos.size, currentState!!.videos.map { it.id }.toSet().size)

            // 4. 再测试「加载上一页」在途时切回正序：旧上一页同样不能回写
            currentState = currentState!!.copy(loadedStartPage = 2, loadedEndPage = 2)
            coordinator.loadPreviousPage()
            assertTrue(currentState!!.isLoadingPrev)

            val backToAscState = currentState!!.copy(
                sortDescending = false,
                videos = emptyList(),
                fullPlaylist = emptyList(),
                loadedStartPage = 1,
                loadedEndPage = 1
            )
            currentState = backToAscState
            coordinator.fetchDirectoryContent(
                state = backToAscState,
                targetPage = 1,
                locateMediaId = null,
                loadFullPlaylist = true
            )
            slowDescPrevPage.complete(PagedResult(total = 80, page = 1, pageSize = 40, files = descPage0))

            assertFalse(currentState!!.isLoadingPrev)
            assertEquals(listOf(1, 2), currentState!!.videos.map { it.id })
            assertEquals(listOf(1, 2), currentState!!.fullPlaylist.map { it.id })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `partial directory API failure does not cancel parent scope and supports clean retry`() = runBlocking {
        val dirRef = DirectoryRef(sourceId = 1, path = "儿童动画", displayName = "儿童动画")
        val ep1 = video(1, "第01集", "儿童动画")
        var failFolders = true
        var failFiles = false

        var currentState: DirectoryViewState? = DirectoryViewState(ref = dirRef)
        val fake = FakeVideoDirectoryDataSource().apply {
            onGetDirectory = { _, _, _, _ ->
                if (failFolders) throw IOException("directory endpoint 503")
                listOf(DirectoryNodeDto(type = "Folder", sourceId = 1, name = "第一季", path = "儿童动画/第一季", count = 26))
            }
            onGetMediaFiles = { page, pageSize, _, _, _, _, _, _, _ ->
                if (failFiles) throw IOException("media files timeout")
                PagedResult(total = 1, page = page, pageSize = pageSize, files = listOf(ep1))
            }
            onGetDirectoryPlaylist = { srcId, path, rec, sortBy, _ ->
                DirectoryPlaylistResponse(total = 1, sourceId = srcId, path = path, recursive = rec, sortBy = sortBy, items = listOf(ep1))
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = VideoDirectoryCoordinator(
                scope = scope,
                dataSource = fake,
                ioDispatcher = Dispatchers.Unconfined,
                readDirectoryState = { currentState },
                writeDirectoryState = { currentState = it },
                writeContinueWatchingNextUp = {}
            )

            // 1. 仅目录接口失败、文件接口正常 -> 不能崩溃或取消父协程，必须进入可重试错误态
            coordinator.fetchDirectoryContent(currentState!!, targetPage = 1, locateMediaId = null, loadFullPlaylist = false)
            assertTrue(scope.isActive)
            assertFalse(currentState!!.isLoading)
            assertNotNull(currentState!!.error)
            assertTrue(currentState!!.error!!.contains("503"))

            // 2. 反向验证：目录接口正常、文件接口失败 -> 同样不取消父协程，落入错误态
            failFolders = false
            failFiles = true
            coordinator.fetchDirectoryContent(currentState!!, targetPage = 1, locateMediaId = null, loadFullPlaylist = false)
            assertTrue(scope.isActive)
            assertFalse(currentState!!.isLoading)
            assertNotNull(currentState!!.error)
            assertTrue(currentState!!.error!!.contains("timeout"))

            // 3. 网络恢复后重试 -> 完整加载成功并清除错误
            failFiles = false
            coordinator.fetchDirectoryContent(currentState!!, targetPage = 1, locateMediaId = null, loadFullPlaylist = true)
            assertTrue(scope.isActive)
            assertFalse(currentState!!.isLoading)
            assertNull(currentState!!.error)
            assertEquals(listOf("第一季"), currentState!!.subfolders.map { it.name })
            assertEquals(listOf(1), currentState!!.videos.map { it.id })
            assertEquals(listOf(1), currentState!!.fullPlaylist.map { it.id })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `descending browse playlist next-up and resume remain strictly consistent`() = runBlocking {
        var now = 500_000L
        val store = CoordinatorTestKeyValueStore()
        val repo = VideoWatchRepository(store) { now += 1_000L; now }
        val server = "https://music.example.com"

        val dirRef = DirectoryRef(sourceId = 1, path = "超级飞侠/第十季", displayName = "第十季")
        val ascEpisodes = (1..5).map { video(it, "第0${it}集", "超级飞侠/第十季", sourceId = 1) }
        val descEpisodes = ascEpisodes.reversed() // [5, 4, 3, 2, 1]

        var currentState: DirectoryViewState? = DirectoryViewState(ref = dirRef, sortDescending = true)
        var resolvedNextUp: Map<Int, MediaFileDto> = emptyMap()

        val fake = FakeVideoDirectoryDataSource().apply {
            onGetDirectory = { _, _, _, _ -> emptyList() }
            onGetMediaFiles = { page, pageSize, _, _, _, _, _, sortDir, _ ->
                val list = if (sortDir == "desc") descEpisodes else ascEpisodes
                PagedResult(total = list.size, page = page, pageSize = pageSize, files = list)
            }
            onGetDirectoryPlaylist = { srcId, path, rec, sortBy, sortDir ->
                val list = if (sortDir == "desc") descEpisodes else ascEpisodes
                DirectoryPlaylistResponse(total = list.size, sourceId = srcId, path = path, recursive = rec, sortBy = sortBy, items = list)
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = VideoDirectoryCoordinator(
                scope = scope,
                dataSource = fake,
                ioDispatcher = Dispatchers.Unconfined,
                clock = { now },
                readDirectoryState = { currentState },
                writeDirectoryState = { currentState = it },
                writeContinueWatchingNextUp = { resolvedNextUp = it }
            )

            // 1. 倒序浏览目录：列表与完整选集都必须按倒序加载，并向服务端透传 sortDirection="desc"
            coordinator.fetchDirectoryContent(currentState!!, targetPage = 1, locateMediaId = null, loadFullPlaylist = true)
            assertEquals(listOf(5, 4, 3, 2, 1), currentState!!.videos.map { it.id })
            assertEquals(listOf(5, 4, 3, 2, 1), currentState!!.fullPlaylist.map { it.id })
            assertEquals("desc", fake.playlistCallLog.last().sortDirection)

            // 2. 在倒序目录下点击第 5 集：播放上下文带 sortDescending=true，候选播放列表为倒序
            val ep5 = descEpisodes.first()
            val (playCtx, candidates) = resolveDirectoryItemPlayback(currentState!!, ep5)
            assertTrue(playCtx.sortDescending)
            assertEquals("desc", playCtx.effectiveSortDirection())
            assertEquals(listOf(5, 4, 3, 2, 1), candidates.map { it.id })

            // 3. 第 5 集播完写入观看记录，重新加载记录并推导首页「继续观看」下一集：
            //    必须按倒序透传 sortDirection="desc"，下一集为第 4 集（而非正序的无下一集）
            repo.markCompleted(server, "alice", ep5, playCtx, durationMs = 720_000L)
            val cards = repo.getContinueWatchingCards(server, "alice")
            assertEquals(1, cards.size)
            assertTrue(cards.first().toPlaybackContext().sortDescending)

            coordinator.resolveContinueWatchingNextUpIfNeeded(cards, isAuthenticated = true, force = true)
            assertEquals("desc", fake.playlistCallLog.last().sortDirection)
            assertEquals(4, resolvedNextUp[5]?.id)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `next-up recovers after initial network failure and refreshes after TTL expires when NAS adds new episode`() = runBlocking {
        var now = 10_000L
        val store = CoordinatorTestKeyValueStore()
        val repo = VideoWatchRepository(store) { now }
        val server = "https://music.example.com"

        val ep1 = video(1, "第01集", "超级飞侠/第十季", sourceId = 1)
        val ep2 = video(2, "第02集", "超级飞侠/第十季", sourceId = 1)
        val ep3 = video(3, "第03集", "超级飞侠/第十季", sourceId = 1)
        val ctx = VideoPlaybackContext.forDirectory(DirectoryRef(1, "超级飞侠/第十季", "第十季"), recursive = false)
        repo.markCompleted(server, "alice", ep2, ctx, durationMs = 720_000L)
        val cards = repo.getContinueWatchingCards(server, "alice")

        var networkDown = true
        var serverEpisodes = listOf(ep1, ep2)
        var resolvedNextUp: Map<Int, MediaFileDto> = emptyMap()

        val fake = FakeVideoDirectoryDataSource().apply {
            onGetDirectoryPlaylist = { srcId, path, rec, sortBy, _ ->
                if (networkDown) throw IOException("network unreachable")
                DirectoryPlaylistResponse(
                    total = serverEpisodes.size,
                    sourceId = srcId,
                    path = path,
                    recursive = rec,
                    sortBy = sortBy,
                    items = serverEpisodes
                )
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = VideoDirectoryCoordinator(
                scope = scope,
                dataSource = fake,
                ioDispatcher = Dispatchers.Unconfined,
                clock = { now },
                playlistCacheTtlMs = 60_000L,
                readDirectoryState = { null },
                writeDirectoryState = {},
                writeContinueWatchingNextUp = { resolvedNextUp = it }
            )

            // 1. 首次请求断网失败：绝不能固化指纹，后续恢复后应可立即重新拉取
            coordinator.resolveContinueWatchingNextUpIfNeeded(cards, isAuthenticated = true, force = false)
            assertEquals(1, fake.getDirectoryPlaylistCalls.get())
            assertTrue(resolvedNextUp.isEmpty())

            // 2. 网络恢复（未传 force 且未超过 TTL）：立即重试成功（当前服务器只有 1..2 集，故暂无下一集）
            networkDown = false
            now += 5_000L
            coordinator.resolveContinueWatchingNextUpIfNeeded(cards, isAuthenticated = true, force = false)
            assertEquals(2, fake.getDirectoryPlaylistCalls.get())
            assertTrue(resolvedNextUp.isEmpty())

            // 3. 此时 NAS 新增了第 03 集：在 60s TTL 内保持节流不重复请求
            serverEpisodes = listOf(ep1, ep2, ep3)
            now += 30_000L
            coordinator.resolveContinueWatchingNextUpIfNeeded(cards, isAuthenticated = true, force = false)
            assertEquals(2, fake.getDirectoryPlaylistCalls.get())
            assertTrue(resolvedNextUp.isEmpty())

            // 4. 超过 60s TTL 后再次进入首页（未传 force）：自动过期刷新，及时识别 NAS 新增的第 03 集
            now += 31_000L
            coordinator.resolveContinueWatchingNextUpIfNeeded(cards, isAuthenticated = true, force = false)
            assertEquals(3, fake.getDirectoryPlaylistCalls.get())
            assertEquals(3, resolvedNextUp[2]?.id)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `toggling sort or recursive during directory search purges stale fullPlaylist and rebuilds on exit`() = runBlocking {
        var now = 20_000L
        val store = CoordinatorTestKeyValueStore()
        val repo = VideoWatchRepository(store) { now += 1_000L; now }
        val server = "https://music.example.com"

        val dirRef = DirectoryRef(sourceId = 1, path = "超级飞侠", displayName = "超级飞侠")
        val directAsc = (1..5).map { video(it, "第0${it}集", "超级飞侠", sourceId = 1) }
        val directDesc = directAsc.reversed() // [5, 4, 3, 2, 1]
        val recursiveAsc = listOf(
            video(101, "第一季第01集", "超级飞侠/第一季", sourceId = 1),
            video(102, "第二季第01集", "超级飞侠/第二季", sourceId = 1)
        )
        val recursiveDesc = recursiveAsc.reversed()

        var currentState: DirectoryViewState? = DirectoryViewState(ref = dirRef)
        val fake = FakeVideoDirectoryDataSource().apply {
            onGetDirectory = { _, _, _, _ -> emptyList() }
            onGetMediaFiles = { page, pageSize, search, _, _, rec, _, sortDir, _ ->
                val base = when {
                    rec == true && sortDir == "desc" -> recursiveDesc
                    rec == true -> recursiveAsc
                    sortDir == "desc" -> directDesc
                    else -> directAsc
                }
                val filtered = if (!search.isNullOrBlank()) {
                    base.filter { (it.title ?: "").contains(search) }
                } else {
                    base
                }
                PagedResult(total = filtered.size, page = page, pageSize = pageSize, files = filtered)
            }
            onGetDirectoryPlaylist = { srcId, path, rec, sortBy, sortDir ->
                val base = when {
                    rec && sortDir == "desc" -> recursiveDesc
                    rec -> recursiveAsc
                    sortDir == "desc" -> directDesc
                    else -> directAsc
                }
                DirectoryPlaylistResponse(
                    total = base.size,
                    sourceId = srcId,
                    path = path,
                    recursive = rec,
                    sortBy = sortBy,
                    items = base
                )
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = VideoDirectoryCoordinator(
                scope = scope,
                dataSource = fake,
                ioDispatcher = Dispatchers.Unconfined,
                clock = { now },
                readDirectoryState = { currentState },
                writeDirectoryState = { currentState = it },
                writeContinueWatchingNextUp = {}
            )

            // 1. 升序进入目录：列表与 fullPlaylist 均为 [1, 2, 3, 4, 5]
            coordinator.fetchDirectoryContent(currentState!!, targetPage = 1, locateMediaId = null, loadFullPlaylist = true)
            assertEquals(listOf(1, 2, 3, 4, 5), currentState!!.videos.map { it.id })
            assertEquals(listOf(1, 2, 3, 4, 5), currentState!!.fullPlaylist.map { it.id })

            // 2. 开启目录内搜索，随后在搜索期间切换为倒序：必须立即清除旧升序 fullPlaylist
            currentState = currentState!!.copy(searchActive = true)
            coordinator.applySearchQuery("01")
            coordinator.toggleSortOrder()
            assertTrue(currentState!!.sortDescending)
            assertTrue("搜索期间切换排序后不得残留旧升序 fullPlaylist", currentState!!.fullPlaylist.isEmpty())

            // 3. 退出搜索：列表与 fullPlaylist 均必须重建为倒序 [5, 4, 3, 2, 1]，且续播按钮推导下一集保持倒序
            coordinator.exitSearch()
            assertFalse(currentState!!.searchActive)
            assertEquals("", currentState!!.inDirectorySearch)
            assertEquals(listOf(5, 4, 3, 2, 1), currentState!!.videos.map { it.id })
            assertEquals(listOf(5, 4, 3, 2, 1), currentState!!.fullPlaylist.map { it.id })

            val descCtx = VideoPlaybackContext.forDirectory(dirRef, recursive = false, sortDescending = true)
            repo.markCompleted(server, "alice", directDesc.first(), descCtx, durationMs = 720_000L)
            val resumeAction = VideoWatchRepository.resolveDirectoryAction(
                currentState!!.fullPlaylist,
                repo.getRecordsMap(server, "alice")
            )
            assertTrue(resumeAction is DirectoryResumeAction.ContinueNextUp)
            assertEquals(4, (resumeAction as DirectoryResumeAction.ContinueNextUp).nextEpisode.id)

            // 4. 再次进入搜索并在搜索期间开启递归，随后通过清空搜索词退出搜索：必须重建为递归倒序 fullPlaylist
            currentState = currentState!!.copy(searchActive = true)
            coordinator.applySearchQuery("01")
            coordinator.toggleRecursive(true)
            assertTrue(currentState!!.recursive)
            assertTrue("搜索期间切换递归后不得残留旧直属 fullPlaylist", currentState!!.fullPlaylist.isEmpty())

            coordinator.applySearchQuery("")
            assertEquals(listOf(102, 101), currentState!!.videos.map { it.id })
            assertEquals(listOf(102, 101), currentState!!.fullPlaylist.map { it.id })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `lazy load coordinator triggers zero video requests on music cold start and loads directory and list on first entry`() {
        val lazy = VideoTabLazyLoadCoordinator()

        // 1. 音乐页冷启动（isVideoTabActive = false）：根目录、列表、NEXT_UP 全部不触发
        val coldStart = lazy.onSessionBound(
            isAuthenticated = true,
            videoTabActive = false,
            currentRoute = VideoRoute.Home(VideoHomeTab.DIRECTORY)
        )
        assertFalse(coldStart.loadRootSources)
        assertFalse(coldStart.loadList)
        assertFalse(coldStart.resolveNextUp)

        // 2. 首次切入视频 Tab（默认目录首页）：仅加载根目录与 NEXT_UP，绝不提前加载全库视频列表
        val firstEnterVideo = lazy.onVideoTabActiveChanged(
            active = true,
            isAuthenticated = true,
            currentRoute = VideoRoute.Home(VideoHomeTab.DIRECTORY)
        )
        assertTrue(firstEnterVideo.loadRootSources)
        assertFalse(firstEnterVideo.loadList)
        assertTrue(firstEnterVideo.resolveNextUp)
        lazy.markRootSourcesLoaded()

        // 3. 切回音乐页再回到视频页：根目录已加载不重复拉取，列表仍未加载
        assertEquals(
            VideoTabLazyLoadCoordinator.LoadDirectives(),
            lazy.onVideoTabActiveChanged(false, true, VideoRoute.Home(VideoHomeTab.DIRECTORY))
        )
        val reEnterVideo = lazy.onVideoTabActiveChanged(
            active = true,
            isAuthenticated = true,
            currentRoute = VideoRoute.Home(VideoHomeTab.DIRECTORY)
        )
        assertFalse(reEnterVideo.loadRootSources)
        assertFalse(reEnterVideo.loadList)
        assertTrue(reEnterVideo.resolveNextUp)

        // 4. 首次切到「列表」子标签：此时才触发全库视频列表加载，不拉根目录/NEXT_UP
        val firstEnterList = lazy.onHomeTabSelected(VideoHomeTab.LIST, isAuthenticated = true)
        assertFalse(firstEnterList.loadRootSources)
        assertTrue(firstEnterList.loadList)
        assertFalse(firstEnterList.resolveNextUp)
        lazy.markListLoaded()

        // 5. 再次切回「列表」不重复加载
        val secondEnterList = lazy.onHomeTabSelected(VideoHomeTab.LIST, isAuthenticated = true)
        assertFalse(secondEnterList.loadList)

        // 6. 停留在音乐页切换账号：重置状态但仍保持零网络请求，直到再次进入视频 Tab
        val switchOnMusic = lazy.onSessionBound(
            isAuthenticated = true,
            videoTabActive = false,
            currentRoute = VideoRoute.Home(VideoHomeTab.DIRECTORY)
        )
        assertFalse(switchOnMusic.loadRootSources)
        assertFalse(switchOnMusic.loadList)
        assertFalse(switchOnMusic.resolveNextUp)
        assertFalse(lazy.hasLoadedRootSources)
        assertFalse(lazy.hasLoadedList)
    }

    @Test
    fun `scrollToTopEventId only increments on active sort or recursive toggles and never on locate or exit search`() = runBlocking {
        val dirRef = DirectoryRef(sourceId = 22, path = "sharedata/MOVIE", displayName = "MOVIE")
        val ep1 = video(1, "第01集", "sharedata/MOVIE", sourceId = 22)
        val ep2 = video(2, "第02集", "sharedata/MOVIE", sourceId = 22)

        var currentState: DirectoryViewState? = DirectoryViewState(ref = dirRef, highlightMediaId = 2)
        val fake = FakeVideoDirectoryDataSource().apply {
            onGetDirectory = { _, _, _, _ -> emptyList() }
            onGetMediaFiles = { page, pageSize, _, _, _, _, _, sortDir, _ ->
                val list = if (sortDir == "desc") listOf(ep2, ep1) else listOf(ep1, ep2)
                PagedResult(total = list.size, page = page, pageSize = pageSize, files = list)
            }
            onGetDirectoryPlaylist = { srcId, path, rec, sortBy, sortDir ->
                val list = if (sortDir == "desc") listOf(ep2, ep1) else listOf(ep1, ep2)
                DirectoryPlaylistResponse(total = list.size, sourceId = srcId, path = path, recursive = rec, sortBy = sortBy, items = list)
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = VideoDirectoryCoordinator(
                scope = scope,
                dataSource = fake,
                ioDispatcher = Dispatchers.Unconfined,
                readDirectoryState = { currentState },
                writeDirectoryState = { currentState = it },
                writeContinueWatchingNextUp = {}
            )

            // 首次进入 / 搜索定位不触发回顶事件（保留定位滚动）
            coordinator.fetchDirectoryContent(currentState!!, targetPage = 1, locateMediaId = 2, loadFullPlaylist = true)
            assertEquals(0L, currentState!!.scrollToTopEventId)

            // 主动切换排序 -> 触发回顶事件 +1
            coordinator.toggleSortOrder()
            assertEquals(1L, currentState!!.scrollToTopEventId)

            // 主动切换递归 -> 触发回顶事件 +1
            coordinator.toggleRecursive(true)
            assertEquals(2L, currentState!!.scrollToTopEventId)

            // 搜索与退出搜索不触发强制回顶
            currentState = currentState!!.copy(searchActive = true)
            coordinator.applySearchQuery("01")
            assertEquals(2L, currentState!!.scrollToTopEventId)
            coordinator.exitSearch()
            assertEquals(2L, currentState!!.scrollToTopEventId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `formatVideoPlayerSubtitle trims ignores case for duplicates and filters blanks`() {
        // 相同 artist 与 album 去重
        assertEquals(
            "第 1/20 集 • 九阴真经.全20集",
            formatVideoPlayerSubtitle(0, 20, "九阴真经.全20集", "九阴真经.全20集")
        )
        // 首尾空格 + 忽略大小写判重
        assertEquals(
            "第 2/20 集 • Ancient Apocalypse",
            formatVideoPlayerSubtitle(1, 20, "  Ancient Apocalypse  ", "ancient apocalypse")
        )
        // 过滤空字符串与纯空白，不再强塞「未知艺术家」
        assertEquals(
            "第 1/5 集",
            formatVideoPlayerSubtitle(0, 5, "   ", null)
        )
        assertEquals(
            "",
            formatVideoPlayerSubtitle(0, 1, null, "   ")
        )
        // 两者不同且非空时均保留并去首尾空格
        assertEquals(
            "第 3/10 集 • 周杰伦 • 2025演唱会",
            formatVideoPlayerSubtitle(2, 10, " 周杰伦 ", " 2025演唱会 ")
        )
    }
}
