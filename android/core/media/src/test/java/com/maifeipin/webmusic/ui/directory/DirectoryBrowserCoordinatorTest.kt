package com.maifeipin.webmusic.ui.directory

import com.maifeipin.webmusic.core.directory.PersistedDirectoryBrowserState
import com.maifeipin.webmusic.core.network.DirectoryNodeDto
import com.maifeipin.webmusic.core.network.DirectoryPlaylistResponse
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.PagedResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

private class FakeDirectoryBrowserDataSource : DirectoryBrowserRemoteDataSource {
    data class DirCall(
        val path: String?,
        val sourceId: Int?,
        val mediaType: String,
        val foldersOnly: Boolean,
        val refresh: Boolean?
    )

    data class MediaCall(
        val page: Int,
        val pageSize: Int,
        val search: String?,
        val mediaType: String,
        val sourceId: Int?,
        val path: String?,
        val recursive: Boolean,
        val sortBy: String?,
        val sortDirection: String?,
        val locateMediaId: Int?
    )

    val dirCalls = CopyOnWriteArrayList<DirCall>()
    val mediaCalls = CopyOnWriteArrayList<MediaCall>()
    val playlistSortCalls = CopyOnWriteArrayList<Pair<String?, String?>>()
    val playlistCallCount = AtomicInteger(0)

    var onGetDirectory: suspend (DirCall) -> List<DirectoryNodeDto> = { emptyList() }
    var onGetMediaFiles: suspend (MediaCall) -> PagedResult<MediaFileDto> = { call ->
        PagedResult(total = 0, page = call.page, pageSize = call.pageSize, files = emptyList())
    }
    var onGetDirectoryPlaylist: suspend (Int?, String?, Boolean, String) -> DirectoryPlaylistResponse =
        { sourceId, path, recursive, _ ->
            DirectoryPlaylistResponse(
                total = 0,
                sourceId = sourceId,
                path = path,
                recursive = recursive,
                sortBy = "episode",
                items = emptyList()
            )
        }

    override suspend fun getDirectory(
        path: String?,
        sourceId: Int?,
        mediaType: String,
        foldersOnly: Boolean,
        refresh: Boolean?
    ): List<DirectoryNodeDto> {
        val call = DirCall(path, sourceId, mediaType, foldersOnly, refresh)
        dirCalls.add(call)
        return onGetDirectory(call)
    }

    override suspend fun getMediaFiles(
        page: Int,
        pageSize: Int,
        search: String?,
        mediaType: String,
        sourceId: Int?,
        path: String?,
        recursive: Boolean,
        sortBy: String?,
        sortDirection: String?,
        locateMediaId: Int?
    ): PagedResult<MediaFileDto> {
        val call = MediaCall(page, pageSize, search, mediaType, sourceId, path, recursive, sortBy, sortDirection, locateMediaId)
        mediaCalls.add(call)
        return onGetMediaFiles(call)
    }

    override suspend fun getDirectoryPlaylist(
        sourceId: Int?,
        path: String?,
        recursive: Boolean,
        mediaType: String,
        sortBy: String?,
        sortDirection: String?
    ): DirectoryPlaylistResponse {
        playlistCallCount.incrementAndGet()
        playlistSortCalls.add(sortBy to sortDirection)
        return onGetDirectoryPlaylist(sourceId, path, recursive, mediaType)
    }
}

class DirectoryBrowserCoordinatorTest {

    private fun folderDto(
        sourceId: Int,
        name: String,
        path: String,
        count: Int,
        videoCount: Int,
        audioCount: Int,
        directVideoCount: Int = 0,
        directAudioCount: Int = 0,
        subfolderCount: Int = 0
    ) = DirectoryNodeDto(
        name = name,
        path = path,
        dbPath = path.ifEmpty { null },
        type = "folder",
        count = count,
        sourceId = sourceId,
        hasSubfolders = subfolderCount > 0,
        subfolderCount = subfolderCount,
        directFileCount = directVideoCount + directAudioCount,
        videoCount = videoCount,
        audioCount = audioCount,
        directVideoCount = directVideoCount,
        directAudioCount = directAudioCount
    )

    private fun mediaDto(id: Int, sourceId: Int, dir: String, name: String, isVideo: Boolean) = MediaFileDto(
        id = id,
        filePath = if (dir.isEmpty()) name else "$dir/$name",
        title = name.substringBeforeLast('.'),
        artist = if (isVideo) null else "邓紫棋",
        album = if (isVideo) null else "T.I.M.E.",
        genre = null,
        year = null,
        duration = "240",
        sizeBytes = 10_000_000L,
        fileHash = null,
        totalSeconds = 240.0,
        mediaType = if (isVideo) "video" else "audio",
        scanSourceId = sourceId,
        parentPath = dir
    )

    private suspend fun waitUntil(timeoutMs: Long = 2_000L, condition: () -> Boolean) {
        val start = System.currentTimeMillis()
        while (!condition()) {
            if (System.currentTimeMillis() - start > timeoutMs) {
                fail("Timed out waiting for condition")
            }
            delay(10)
        }
    }

    @Test
    fun `explicitly passes mediaType=all on both getDirectory and getMediaFiles and dynamically picks largest source`() = runBlocking {
        val ds = FakeDirectoryBrowserDataSource()
        ds.onGetDirectory = { call ->
            when {
                call.sourceId == null -> listOf(
                    folderDto(19, "mp3", "", count = 6, videoCount = 0, audioCount = 6, directAudioCount = 6, subfolderCount = 0),
                    folderDto(22, "DSM918-Media", "", count = 137487, videoCount = 6411, audioCount = 131076, subfolderCount = 2),
                    folderDto(23, "DSM918-PT-Pter", "", count = 114, videoCount = 114, audioCount = 0, subfolderCount = 1)
                )
                call.sourceId == 22 && call.path == "" -> listOf(
                    folderDto(22, "media", "media", count = 132255, videoCount = 1179, audioCount = 131076, subfolderCount = 2),
                    folderDto(22, "sharedata", "sharedata", count = 5232, videoCount = 5232, audioCount = 0, subfolderCount = 3)
                )
                else -> emptyList()
            }
        }
        ds.onGetMediaFiles = { call ->
            PagedResult(total = 0, page = call.page, pageSize = call.pageSize, files = emptyList())
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = DirectoryBrowserUiState()
        val coordinator = DirectoryBrowserCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )

        coordinator.initialize(persisted = null, autoSelectDefaultSource = true)
        waitUntil { !state.isRootsLoading && !state.isContentLoading && state.visibleTreeRows.size >= 5 }

        // 3 个扫描源全部保留，且动态选中最大的源 22 并自动展开 sharedata + media
        assertEquals(3, state.roots.size)
        assertEquals(22, state.selectedRef?.sourceId)
        assertEquals("", state.selectedRef?.normalizedPath)
        assertTrue(state.expandedNodeKeys.contains("22:"))
        assertEquals(listOf("media", "sharedata"), state.contentSubfolders.map { it.ref.displayName })

        // 关键复核红线：ALL 模式下 /api/media/directory 与 /api/media 必须全部显式传 "all"
        assertTrue(ds.dirCalls.all { it.mediaType == "all" })
        assertTrue(ds.mediaCalls.isNotEmpty() && ds.mediaCalls.all { it.mediaType == "all" })

        // 折叠后再展开，命中客户端 256 节点 LRU 缓存，零额外远端请求
        val callsBeforeReexpand = ds.dirCalls.size
        coordinator.collapseNode("22:")
        assertFalse(state.expandedNodeKeys.contains("22:"))
        coordinator.expandNode("22:")
        assertTrue(state.expandedNodeKeys.contains("22:"))
        assertEquals(callsBeforeReexpand, ds.dirCalls.size)

        scope.cancel()
    }

    @Test
    fun `previewDirectory never fetches full video playlist and never persists or mutates nav history`() = runBlocking {
        val ds = FakeDirectoryBrowserDataSource()
        val rootNode = DirectoryTreeNode.fromRootDto(
            folderDto(22, "DSM918-Media", "", count = 100, videoCount = 50, audioCount = 50, subfolderCount = 2)
        )
        val previewTarget = DirectoryTreeNode.fromChildDto(
            folderDto(22, "剧集", "sharedata/MOVIE/剧集", count = 30, videoCount = 30, audioCount = 0, directVideoCount = 30, subfolderCount = 0),
            rootNode
        )
        ds.onGetDirectory = { emptyList() }
        ds.onGetMediaFiles = { call ->
            PagedResult(
                total = 2,
                page = 1,
                pageSize = call.pageSize,
                files = listOf(
                    mediaDto(1, 22, "sharedata/MOVIE/剧集", "EP01.mkv", isVideo = true),
                    mediaDto(2, 22, "sharedata/MOVIE/剧集", "EP02.mkv", isVideo = true)
                )
            )
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = DirectoryBrowserUiState(roots = listOf(rootNode))
        var persistCalls = 0
        val coordinator = DirectoryBrowserCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it },
            onPersistState = { persistCalls++ }
        )

        coordinator.previewDirectory(previewTarget)
        waitUntil { !state.isContentLoading && state.contentItems.size == 2 }

        assertTrue(state.isPreviewSelection)
        assertEquals(0, ds.playlistCallCount.get())
        assertEquals(0, persistCalls)
        assertFalse(coordinator.canPopHistory)

        // 正式确认后，才拉取视频完整选集并持久化
        coordinator.selectDirectory(previewTarget.ref)
        waitUntil { !state.isContentLoading && ds.playlistCallCount.get() == 1 }
        assertFalse(state.isPreviewSelection)
        assertTrue(persistCalls >= 1)

        scope.cancel()
    }

    @Test
    fun `revealAndSelectDirectory expands 5 levels in parallel and falls back to nearest valid ancestor when deleted`() = runBlocking {
        val ds = FakeDirectoryBrowserDataSource()
        ds.onGetDirectory = { call ->
            when {
                call.sourceId == null -> listOf(
                    folderDto(22, "DSM918-Media", "", count = 1000, videoCount = 1000, audioCount = 0, subfolderCount = 1)
                )
                call.sourceId == 22 && call.path == "" -> listOf(
                    folderDto(22, "sharedata", "sharedata", count = 1000, videoCount = 1000, audioCount = 0, subfolderCount = 1)
                )
                call.sourceId == 22 && call.path == "sharedata" -> listOf(
                    folderDto(22, "MOVIE", "sharedata/MOVIE", count = 1000, videoCount = 1000, audioCount = 0, subfolderCount = 1)
                )
                call.sourceId == 22 && call.path == "sharedata/MOVIE" -> listOf(
                    folderDto(22, "剧集", "sharedata/MOVIE/剧集", count = 300, videoCount = 300, audioCount = 0, subfolderCount = 1)
                )
                call.sourceId == 22 && call.path == "sharedata/MOVIE/剧集" -> listOf(
                    folderDto(22, "斗罗大陆", "sharedata/MOVIE/剧集/斗罗大陆", count = 264, videoCount = 264, audioCount = 0, directVideoCount = 264, subfolderCount = 0)
                )
                else -> emptyList()
            }
        }
        ds.onGetMediaFiles = { call ->
            if (call.path == "sharedata/MOVIE/剧集/斗罗大陆" && call.locateMediaId == 2450) {
                PagedResult(
                    total = 264,
                    page = 7,
                    pageSize = 40,
                    locatedIndex = 4,
                    files = listOf(mediaDto(2450, 22, "sharedata/MOVIE/剧集/斗罗大陆", "E245.mkv", isVideo = true))
                )
            } else {
                PagedResult(total = 0, page = 1, pageSize = 40, files = emptyList())
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = DirectoryBrowserUiState()
        val coordinator = DirectoryBrowserCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )

        // 1) 定位 4 层深目录第 245 集：全部祖先自动展开 + 精准跳第 7 页
        coordinator.revealAndSelectDirectory(
            DirectoryLocateRequest(
                targetRef = DirectoryRef(22, "sharedata/MOVIE/剧集/斗罗大陆", "斗罗大陆"),
                highlightMediaId = 2450,
                mediaFilter = DirectoryMediaFilter.VIDEO
            )
        )
        waitUntil { !state.isRootsLoading && !state.isContentLoading && state.loadedStartPage == 7 }

        assertEquals("sharedata/MOVIE/剧集/斗罗大陆", state.selectedRef?.normalizedPath)
        assertEquals(2450, state.highlightMediaId)
        assertEquals(4, state.locatedIndex)
        assertNull(state.fallbackNotice)
        assertTrue(state.expandedNodeKeys.containsAll(listOf("22:", "22:sharedata", "22:sharedata/movie", "22:sharedata/movie/剧集")))

        // 2) 目标深层目录已删除：自动回退到最近有效祖先 "sharedata/MOVIE/剧集" 并给出明确提示
        coordinator.revealAndSelectDirectory(
            DirectoryLocateRequest(
                targetRef = DirectoryRef(22, "sharedata/MOVIE/剧集/已删除剧集/第1季", "第1季"),
                highlightMediaId = 9999
            )
        )
        waitUntil { !state.isContentLoading && state.fallbackNotice != null }

        assertEquals("sharedata/MOVIE/剧集", state.selectedRef?.normalizedPath)
        assertNull(state.highlightMediaId)
        assertTrue(state.fallbackNotice!!.contains("回退至"))

        scope.cancel()
    }

    @Test
    fun `rapid directory switching cancels stale slow requests and prevents cross-page bleed`() = runBlocking {
        val ds = FakeDirectoryBrowserDataSource()
        val gateSlowA = CompletableDeferred<Unit>()
        ds.onGetDirectory = { emptyList() }
        ds.onGetMediaFiles = { call ->
            if (call.path == "dirA") {
                gateSlowA.await()
                PagedResult(total = 1, page = 1, pageSize = 40, files = listOf(mediaDto(101, 22, "dirA", "A.mkv", true)))
            } else {
                PagedResult(total = 1, page = 1, pageSize = 40, files = listOf(mediaDto(202, 22, "dirB", "B.mkv", true)))
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var state = DirectoryBrowserUiState()
        val coordinator = DirectoryBrowserCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Default,
            readState = { state },
            writeState = { state = it }
        )

        coordinator.selectDirectory(DirectoryRef(22, "dirA", "dirA"))
        delay(20)
        coordinator.selectDirectory(DirectoryRef(22, "dirB", "dirB"))
        waitUntil { !state.isContentLoading && state.contentItems.firstOrNull()?.id == 202 }

        // 放行旧请求 dirA，绝不可覆盖 dirB 的内容
        gateSlowA.complete(Unit)
        delay(50)
        assertEquals("dirB", state.selectedRef?.normalizedPath)
        assertEquals(listOf(202), state.contentItems.map { it.id })

        scope.cancel()
    }

    @Test
    fun `mixed directory computes accurate playableVideoCount and playableAudioCount across all three filters`() = runBlocking {
        val ds = FakeDirectoryBrowserDataSource()
        val mixedPath = "media/music/artists/邓紫棋/2023-T.I.M.E."
        val gemVideos = (1..6).map { mediaDto(it, 22, mixedPath, "MV_$it.mkv", isVideo = true) }
        val gemAudios = (11..16).map { mediaDto(it, 22, mixedPath, "Song_$it.flac", isVideo = false) }

        ds.onGetDirectory = { call ->
            when {
                call.sourceId == null -> listOf(
                    folderDto(22, "DSM918-Media", "", count = 12, videoCount = 6, audioCount = 6, subfolderCount = 1)
                )
                call.sourceId == 22 && call.path == "" -> listOf(
                    folderDto(22, "2023-T.I.M.E.", mixedPath, count = 12, videoCount = 6, audioCount = 6, directVideoCount = 6, directAudioCount = 6, subfolderCount = 0)
                )
                else -> emptyList()
            }
        }
        ds.onGetMediaFiles = { call ->
            val list = when (call.mediaType) {
                "video" -> gemVideos
                "audio" -> gemAudios
                else -> gemVideos + gemAudios
            }
            PagedResult(total = list.size, page = 1, pageSize = 40, files = list)
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = DirectoryBrowserUiState()
        val coordinator = DirectoryBrowserCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )

        val mixedNode = DirectoryTreeNode.fromChildDto(
            folderDto(22, "2023-T.I.M.E.", mixedPath, count = 12, videoCount = 6, audioCount = 6, directVideoCount = 6, directAudioCount = 6),
            DirectoryTreeNode.fromRootDto(folderDto(22, "DSM918-Media", "", count = 12, videoCount = 6, audioCount = 6, subfolderCount = 1))
        )
        state = state.copy(roots = listOf(DirectoryTreeNode.fromRootDto(folderDto(22, "DSM918-Media", "", 12, 6, 6, subfolderCount = 1))))
        coordinator.openChildFolder(mixedNode)
        waitUntil { !state.isContentLoading && state.contentItems.size == 12 }

        assertEquals(DirectoryMediaFilter.ALL, state.mediaFilter)
        assertEquals(6, state.playableVideoCount)
        assertEquals(6, state.playableAudioCount)

        // 切至仅视频
        coordinator.setMediaFilter(DirectoryMediaFilter.VIDEO)
        waitUntil { !state.isRootsLoading && !state.isContentLoading && state.mediaFilter == DirectoryMediaFilter.VIDEO }
        assertEquals(0, state.playableAudioCount)
        assertTrue(ds.mediaCalls.last().mediaType == "video")

        // 切至仅音乐
        coordinator.setMediaFilter(DirectoryMediaFilter.AUDIO)
        waitUntil { !state.isRootsLoading && !state.isContentLoading && state.mediaFilter == DirectoryMediaFilter.AUDIO }
        assertEquals(0, state.playableVideoCount)
        assertTrue(ds.mediaCalls.last().mediaType == "audio")

        scope.cancel()
    }

    @Test
    fun `revealAndSelectDirectory network error never triggers deleted fallback and preserves current directory`() = runBlocking {
        val ds = FakeDirectoryBrowserDataSource()
        val rootNode = DirectoryTreeNode.fromRootDto(
            folderDto(22, "DSM918-Media", "", count = 100, videoCount = 100, audioCount = 0, subfolderCount = 2)
        )
        ds.onGetDirectory = { call ->
            if (call.sourceId == 22 && call.path == "sharedata") {
                throw java.io.IOException("Simulated transient timeout")
            }
            listOf(folderDto(22, "sharedata", "sharedata", 100, 100, 0, subfolderCount = 1))
        }
        ds.onGetMediaFiles = { call ->
            PagedResult(
                total = 1,
                page = 1,
                pageSize = call.pageSize,
                files = listOf(mediaDto(77, 22, "keepDir", "Keep.mkv", isVideo = true))
            )
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = DirectoryBrowserUiState(roots = listOf(rootNode))
        val coordinator = DirectoryBrowserCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )

        // 先正式停留在 keepDir
        coordinator.selectDirectory(DirectoryRef(22, "keepDir", "keepDir"))
        waitUntil { !state.isContentLoading && state.contentItems.firstOrNull()?.id == 77 }

        // 深层定位遇到网络超时：绝不可误判为目录已删除，也绝不可丢掉原目录 keepDir
        coordinator.revealAndSelectDirectory(
            DirectoryLocateRequest(
                targetRef = DirectoryRef(22, "sharedata/MOVIE/剧集", "剧集"),
                highlightMediaId = 999
            )
        )
        waitUntil { state.contentError != null }

        assertNull(state.fallbackNotice)
        assertEquals("keepDir", state.selectedRef?.normalizedPath)
        assertEquals(listOf(77), state.contentItems.map { it.id })
        assertTrue(state.contentError!!.contains("网络异常"))

        scope.cancel()
    }

    @Test
    fun `user selectDirectory cancels in-flight revealAndSelectDirectory so stale locate cannot overwrite`() = runBlocking {
        val ds = FakeDirectoryBrowserDataSource()
        val rootNode = DirectoryTreeNode.fromRootDto(
            folderDto(22, "DSM918-Media", "", count = 100, videoCount = 100, audioCount = 0, subfolderCount = 2)
        )
        val slowLocateGate = CompletableDeferred<Unit>()
        ds.onGetDirectory = { call ->
            when {
                call.sourceId == 22 && call.path == "slowA" -> {
                    slowLocateGate.await()
                    listOf(folderDto(22, "targetA", "slowA/targetA", 10, 10, 0))
                }
                call.sourceId == 22 && call.path == "" -> listOf(
                    folderDto(22, "slowA", "slowA", 10, 10, 0, subfolderCount = 1),
                    folderDto(22, "dirB", "dirB", 5, 5, 0)
                )
                else -> emptyList()
            }
        }
        ds.onGetMediaFiles = { call ->
            if (call.path == "dirB") {
                PagedResult(total = 1, page = 1, pageSize = 40, files = listOf(mediaDto(222, 22, "dirB", "B.mkv", true)))
            } else {
                PagedResult(total = 1, page = 1, pageSize = 40, files = listOf(mediaDto(111, 22, "slowA/targetA", "A.mkv", true)))
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var state = DirectoryBrowserUiState(roots = listOf(rootNode))
        val coordinator = DirectoryBrowserCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Default,
            readState = { state },
            writeState = { state = it }
        )

        // 先发起慢速深层定位 A
        coordinator.revealAndSelectDirectory(
            DirectoryLocateRequest(targetRef = DirectoryRef(22, "slowA/targetA", "targetA"))
        )
        delay(25)
        // 用户不等定位完成，主动切到目录 B
        coordinator.selectDirectory(DirectoryRef(22, "dirB", "dirB"))
        waitUntil { !state.isContentLoading && state.selectedRef?.normalizedPath == "dirB" && state.contentItems.firstOrNull()?.id == 222 }

        // 放行旧定位请求：界面必须稳停在 B，绝不被 A 覆盖
        slowLocateGate.complete(Unit)
        delay(60)
        assertEquals("dirB", state.selectedRef?.normalizedPath)
        assertEquals(listOf(222), state.contentItems.map { it.id })

        scope.cancel()
    }

    @Test
    fun `preview directory is never leaked to persisted state when toggling treeCollapsed, viewMode, or sort`() = runBlocking {
        val ds = FakeDirectoryBrowserDataSource()
        val rootNode = DirectoryTreeNode.fromRootDto(
            folderDto(22, "DSM918-Media", "", count = 100, videoCount = 100, audioCount = 0, subfolderCount = 2)
        )
        val confirmedNode = DirectoryTreeNode.fromChildDto(
            folderDto(22, "Confirmed", "sharedata/Confirmed", 20, 20, 0),
            rootNode
        )
        val previewNode = DirectoryTreeNode.fromChildDto(
            folderDto(22, "PreviewOnly", "sharedata/PreviewOnly", 10, 10, 0),
            rootNode
        )
        ds.onGetDirectory = { emptyList() }
        ds.onGetMediaFiles = { PagedResult(total = 0, page = 1, pageSize = 40, files = emptyList()) }

        val persistedHistory = mutableListOf<PersistedDirectoryBrowserState>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = DirectoryBrowserUiState(roots = listOf(rootNode))
        val coordinator = DirectoryBrowserCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it },
            onPersistState = { persistedHistory.add(it) }
        )

        // 1) 正式确认 Confirmed 目录
        coordinator.selectDirectory(confirmedNode.ref)
        waitUntil { !state.isContentLoading && persistedHistory.isNotEmpty() }
        assertEquals("sharedata/Confirmed", persistedHistory.last().selectedPath)

        // 2) 进入临时焦点预览 PreviewOnly
        coordinator.previewDirectory(previewNode)
        waitUntil { !state.isContentLoading && state.selectedRef?.normalizedPath == "sharedata/PreviewOnly" }
        assertTrue(state.isPreviewSelection)

        // 3) 在预览态下切换目录树收起、列表模式、排序方向：所有持久化记录都必须保留 Confirmed，绝不写入 PreviewOnly
        coordinator.setTreeCollapsed(true)
        coordinator.setViewMode(DirectoryContentViewMode.LIST)
        coordinator.toggleSortDirection()
        waitUntil { !state.isContentLoading }

        assertTrue(persistedHistory.isNotEmpty())
        assertTrue(persistedHistory.all { it.selectedPath == "sharedata/Confirmed" })
        assertTrue(persistedHistory.last().treeCollapsed)
        assertEquals(DirectoryContentViewMode.LIST, persistedHistory.last().viewMode)
        assertTrue(persistedHistory.last().sortDescending)

        scope.cancel()
    }

    @Test
    fun `permission denied 403 evicts source cache and surfaces auth error instead of deleted fallback`() = runBlocking {
        val ds = FakeDirectoryBrowserDataSource()
        val rootNode = DirectoryTreeNode.fromRootDto(
            folderDto(22, "DSM918-Media", "", count = 100, videoCount = 100, audioCount = 0, subfolderCount = 1)
        )
        var revoke = false
        ds.onGetDirectory = { call ->
            if (revoke) {
                throw retrofit2.HttpException(
                    retrofit2.Response.error<Any>(403, okhttp3.ResponseBody.create(null, "Forbidden"))
                )
            }
            if (call.sourceId == 22 && call.path == "") {
                listOf(folderDto(22, "sharedata", "sharedata", 100, 100, 0, subfolderCount = 1))
            } else {
                emptyList()
            }
        }
        ds.onGetMediaFiles = { PagedResult(total = 0, page = 1, pageSize = 40, files = emptyList()) }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = DirectoryBrowserUiState(roots = listOf(rootNode))
        val coordinator = DirectoryBrowserCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )

        // 先正常展开根节点使其入缓存
        coordinator.expandNode("22:")
        waitUntil { state.visibleTreeRows.size == 2 }

        // 撤销权限后深层定位子目录 -> 必须清空该源缓存并报权限错误，不可报"目录已不存在"
        revoke = true
        coordinator.revealAndSelectDirectory(
            DirectoryLocateRequest(targetRef = DirectoryRef(22, "sharedata/MOVIE/剧集", "剧集"))
        )
        waitUntil { state.contentError != null }

        assertNull(state.fallbackNotice)
        assertTrue(state.contentError!!.contains("403"))
        // 缓存被清空后，展开的根节点下不再残留旧缓存子节点
        assertEquals(1, state.visibleTreeRows.size)

        scope.cancel()
    }

    @Test
    fun `switching to directory B that fails immediately clears directory A items so stale media never bleeds`() = runBlocking {
        val ds = FakeDirectoryBrowserDataSource()
        ds.onGetDirectory = { emptyList() }
        ds.onGetMediaFiles = { call ->
            if (call.path == "dirA") {
                PagedResult(total = 1, page = 1, pageSize = 40, files = listOf(mediaDto(101, 22, "dirA", "A.mkv", true)))
            } else {
                throw java.io.IOException("Weak network on dirB")
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = DirectoryBrowserUiState()
        val coordinator = DirectoryBrowserCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )

        coordinator.selectDirectory(DirectoryRef(22, "dirA", "dirA"))
        waitUntil { !state.isContentLoading && state.contentItems.size == 1 }
        assertEquals(listOf(101), state.contentItems.map { it.id })

        // 切至目录 B 且网络失败：必须立刻清空目录 A 的内容，不可在 B 的标题下残留 A.mkv
        coordinator.selectDirectory(DirectoryRef(22, "dirB", "dirB"))
        waitUntil { !state.isContentLoading && state.contentError != null }
        assertEquals("dirB", state.selectedRef?.normalizedPath)
        assertTrue(state.contentItems.isEmpty())
        assertTrue(state.contentSubfolders.isEmpty())
        assertEquals(0, state.totalItems)

        scope.cancel()
    }

    @Test
    fun `browse sortField TITLE descending propagates consistently to both video playlist request and playback context`() = runBlocking {
        val ds = FakeDirectoryBrowserDataSource()
        ds.onGetDirectory = { emptyList() }
        val vid = mediaDto(501, 22, "mix", "Zeta.mkv", isVideo = true)
        ds.onGetMediaFiles = { PagedResult(total = 1, page = 1, pageSize = 40, files = listOf(vid)) }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = DirectoryBrowserUiState()
        val coordinator = DirectoryBrowserCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )

        coordinator.selectDirectory(DirectoryRef(22, "mix", "mix"))
        waitUntil { !state.isContentLoading && ds.playlistSortCalls.isNotEmpty() }

        // 切换为「名称倒序」
        coordinator.setSort(DirectorySortField.TITLE, descending = true)
        waitUntil { !state.isContentLoading && ds.playlistSortCalls.size >= 2 }

        assertEquals("title" to "desc", ds.playlistSortCalls.last())
        val (ctx, _) = resolveBrowserVideoPlayback(state, vid)
        assertEquals("title", ctx.effectiveSortBy())
        assertEquals("desc", ctx.effectiveSortDirection())

        scope.cancel()
    }

    @Test
    fun `DirectoryBrowserSession cancels pending search debounce when switching directory so stale query never bleeds`() = runBlocking {
        val ds = FakeDirectoryBrowserDataSource()
        ds.onGetDirectory = { emptyList() }
        val fileCalls = mutableListOf<Pair<String, String?>>()
        ds.onGetMediaFiles = { call ->
            val p = call.path ?: ""
            synchronized(fileCalls) { fileCalls.add(p to call.search) }
            PagedResult(
                total = 1,
                page = 1,
                pageSize = 40,
                files = listOf(mediaDto(if (p == "dirA") 1 else 2, 22, p, "$p.mp3", false))
            )
        }

        val memStore = object : com.maifeipin.webmusic.core.player.KeyValueStore {
            private val map = HashMap<String, String>()
            override fun getString(key: String): String? = map[key]
            override fun putString(key: String, value: String) { map[key] = value }
            override fun remove(key: String) { map.remove(key) }
        }
        val stateStore = com.maifeipin.webmusic.core.directory.DirectoryBrowserStateStore(memStore)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val session = DirectoryBrowserSession(
            scopeId = "mobile_music",
            defaultFilter = DirectoryMediaFilter.AUDIO,
            defaultViewMode = DirectoryContentViewMode.LIST,
            autoSelectDefaultSource = false,
            scope = scope,
            stateStore = stateStore,
            tokenManagerProvider = { null },
            readPinnedKeys = { emptySet() },
            dataSource = ds,
            ioDispatcher = Dispatchers.Default
        )

        // 1) 进入目录 A，开启目录内搜索并键入关键词（350ms 防抖待触发）
        session.selectDirectory(DirectoryRef(22, "dirA", "dirA"))
        waitUntil { !session.uiState.isContentLoading && session.uiState.selectedRef?.normalizedPath == "dirA" }
        session.setSearchActive(true)
        session.updateInDirectorySearch("周杰伦", debounceMs = 120L)

        // 2) 在防抖触发前立即切换至目录 B
        delay(20)
        session.selectDirectory(DirectoryRef(22, "dirB", "dirB"))
        waitUntil { !session.uiState.isContentLoading && session.uiState.selectedRef?.normalizedPath == "dirB" }

        // 3) 等待超过防抖窗口，确认目录 B 从未收到旧搜索词 "周杰伦"
        delay(200)
        assertEquals("", session.uiState.inDirSearch)
        assertFalse(session.uiState.searchActive)
        val dirBCalls = synchronized(fileCalls) { fileCalls.filter { it.first == "dirB" } }
        assertTrue(dirBCalls.isNotEmpty())
        assertTrue(dirBCalls.none { !it.second.isNullOrBlank() })

        scope.cancel()
    }
}
