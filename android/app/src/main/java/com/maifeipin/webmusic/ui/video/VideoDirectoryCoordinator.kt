package com.maifeipin.webmusic.ui.video

import com.maifeipin.webmusic.core.network.DirectoryNodeDto
import com.maifeipin.webmusic.core.network.DirectoryPlaylistResponse
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.PagedResult
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoPlaybackSource
import com.maifeipin.webmusic.core.player.VideoSortMode
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 可测试的视频目录远端数据源抽象（生产实现走 Retrofit WebMusicApi，单测可注入假数据源验证竞态/缓存/断网）。
 */
interface VideoDirectoryRemoteDataSource {
    suspend fun getDirectory(
        path: String?,
        sourceId: Int?,
        mediaType: String?,
        foldersOnly: Boolean
    ): List<DirectoryNodeDto>

    suspend fun getMediaFiles(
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
    ): PagedResult<MediaFileDto>

    suspend fun getDirectoryPlaylist(
        sourceId: Int?,
        path: String?,
        recursive: Boolean,
        mediaType: String,
        sortBy: String?,
        sortDirection: String?
    ): DirectoryPlaylistResponse
}

class RetrofitVideoDirectoryDataSource(
    private val tokenManagerProvider: () -> TokenManager?
) : VideoDirectoryRemoteDataSource {

    private fun requireApi() = WebMusicNetwork.createApi(
        tokenManagerProvider() ?: throw IllegalStateException("TokenManager 未初始化")
    )

    override suspend fun getDirectory(
        path: String?,
        sourceId: Int?,
        mediaType: String?,
        foldersOnly: Boolean
    ): List<DirectoryNodeDto> = requireApi().getDirectory(
        path = path,
        sourceId = sourceId,
        mediaType = mediaType,
        foldersOnly = foldersOnly
    )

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
    ): PagedResult<MediaFileDto> = requireApi().getMediaFiles(
        page = page,
        pageSize = pageSize,
        search = search,
        mediaType = mediaType,
        sourceId = sourceId,
        path = path,
        recursive = recursive,
        sortBy = sortBy,
        sortDirection = sortDirection,
        locateMediaId = locateMediaId
    )

    override suspend fun getDirectoryPlaylist(
        sourceId: Int?,
        path: String?,
        recursive: Boolean,
        mediaType: String,
        sortBy: String?,
        sortDirection: String?
    ): DirectoryPlaylistResponse = requireApi().getDirectoryPlaylist(
        sourceId = sourceId,
        path = path,
        recursive = recursive,
        mediaType = mediaType,
        sortBy = sortBy,
        sortDirection = sortDirection
    )
}

data class PlaylistCacheKey(
    val sourceId: Int?,
    val normalizedPath: String,
    val recursive: Boolean,
    val sortBy: String,
    val sortDirection: String
)

private data class CachedDirectoryPlaylist(
    val items: List<MediaFileDto>,
    val cachedAtMs: Long
)

/**
 * 视频模块按需懒加载状态机：
 * - 音乐页冷启动（isVideoTabActive == false）时绝不触发任何视频网络请求（根目录、全库列表、NEXT_UP 均跳过）；
 * - 首次切入视频「目录」Tab 仅加载根目录与 NEXT_UP，不提前拉取全库视频列表；
 * - 首次切入视频「列表」Tab 才加载全库视频列表；
 * - 切换账号或服务器时重置会话加载标记，保持懒加载语义。
 */
class VideoTabLazyLoadCoordinator {
    var isVideoTabActive: Boolean = false
        private set
    var hasLoadedRootSources: Boolean = false
        private set
    var hasLoadedList: Boolean = false
        private set

    data class LoadDirectives(
        val loadRootSources: Boolean = false,
        val loadList: Boolean = false,
        val resolveNextUp: Boolean = false
    )

    fun resetSession() {
        hasLoadedRootSources = false
        hasLoadedList = false
    }

    fun markRootSourcesLoaded() {
        hasLoadedRootSources = true
    }

    fun markListLoaded() {
        hasLoadedList = true
    }

    fun onSessionBound(
        isAuthenticated: Boolean,
        videoTabActive: Boolean,
        currentRoute: VideoRoute
    ): LoadDirectives {
        isVideoTabActive = videoTabActive
        resetSession()
        if (!isAuthenticated || !videoTabActive) {
            return LoadDirectives()
        }
        return directivesForRoute(currentRoute)
    }

    fun onVideoTabActiveChanged(
        active: Boolean,
        isAuthenticated: Boolean,
        currentRoute: VideoRoute
    ): LoadDirectives {
        isVideoTabActive = active
        if (!active || !isAuthenticated) {
            return LoadDirectives()
        }
        return directivesForRoute(currentRoute)
    }

    fun onHomeTabSelected(
        tab: VideoHomeTab,
        isAuthenticated: Boolean
    ): LoadDirectives {
        if (!isAuthenticated || !isVideoTabActive) {
            return LoadDirectives()
        }
        return directivesForRoute(VideoRoute.Home(tab))
    }

    private fun directivesForRoute(route: VideoRoute): LoadDirectives {
        return when (route) {
            is VideoRoute.Home -> when (route.tab) {
                VideoHomeTab.DIRECTORY -> LoadDirectives(
                    loadRootSources = !hasLoadedRootSources,
                    loadList = false,
                    resolveNextUp = true
                )
                VideoHomeTab.LIST -> LoadDirectives(
                    loadRootSources = false,
                    loadList = !hasLoadedList,
                    resolveNextUp = false
                )
                VideoHomeTab.RECENT -> LoadDirectives()
            }
            is VideoRoute.Directory -> LoadDirectives()
        }
    }
}

/**
 * 解析目录页中点击视频时的真实播放上下文与初始候选列表：
 * - 目录内搜索激活时（自动递归查询子树），按视频实际所属目录构建播放上下文，避免误用外层父目录导致下一集错乱；
 * - 普通浏览时使用当前目录 ref、recursive 与 sortDescending，确保列表顺序与播放器连播顺序完全一致。
 */
fun resolveDirectoryItemPlayback(
    state: DirectoryViewState,
    video: MediaFileDto
): Pair<VideoPlaybackContext, List<MediaFileDto>> {
    return if (state.inDirectorySearch.isNotBlank()) {
        val ctx = VideoPlaybackContext.forMediaItem(
            song = video,
            source = VideoPlaybackSource.SEARCH,
            sortDescending = state.sortDescending
        )
        ctx to listOf(video)
    } else {
        val ctx = VideoPlaybackContext.forDirectory(
            ref = state.ref,
            recursive = state.recursive,
            sortDescending = state.sortDescending
        )
        val candidates = state.fullPlaylist.ifEmpty { state.videos }
        ctx to candidates
    }
}

/**
 * 纯 Kotlin 目录查询与完整选集缓存协调器：
 * 1. 使用 coroutineScope 包裹并行目录/文件请求，确保任一接口失败时安全落入外层 catch，不取消父作用域、不闪退；
 * 2. 统一维护 directoryQueryVersion，切换排序/递归/搜索/目录时取消所有在途分页与列表任务，彻底消除双向分页竞态；
 * 3. 提供有界 TTL 选集缓存与完播指纹去重，避免播放器每 10 秒保存断点时重复拉取完整目录选集；
 * 4. 完整透传 sortDirection，保证倒序浏览、目录选集、动态 NEXT_UP 与恢复播放顺序一致。
 */
class VideoDirectoryCoordinator(
    private val scope: CoroutineScope,
    private val dataSource: VideoDirectoryRemoteDataSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pageSize: Int = VideoViewModel.PAGE_SIZE,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val playlistCacheTtlMs: Long = 60_000L,
    private val maxPlaylistCacheEntries: Int = 32,
    private val readDirectoryState: () -> DirectoryViewState?,
    private val writeDirectoryState: (DirectoryViewState?) -> Unit,
    private val writeContinueWatchingNextUp: (Map<Int, MediaFileDto>) -> Unit
) {
    private var directoryQueryVersion: Long = 0L
    private var directoryFetchJob: Job? = null
    private var directoryPrevPageJob: Job? = null
    private var directoryNextPageJob: Job? = null
    private var directoryPlaylistJob: Job? = null
    private var nextUpResolveJob: Job? = null

    private var lastResolvedCompletedSignature: String? = null
    private var lastResolvedCompletedAtMs: Long = 0L
    private var inFlightNextUpSignature: String? = null
    private var nextUpRequestSeq: Long = 0L
    private val playlistCache = object : LinkedHashMap<PlaylistCacheKey, CachedDirectoryPlaylist>(
        maxPlaylistCacheEntries, 0.75f, true
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PlaylistCacheKey, CachedDirectoryPlaylist>?): Boolean {
            return size > maxPlaylistCacheEntries
        }
    }

    fun cancelAll() {
        directoryQueryVersion++
        nextUpRequestSeq++
        directoryFetchJob?.cancel()
        directoryPrevPageJob?.cancel()
        directoryNextPageJob?.cancel()
        directoryPlaylistJob?.cancel()
        nextUpResolveJob?.cancel()
        directoryFetchJob = null
        directoryPrevPageJob = null
        directoryNextPageJob = null
        directoryPlaylistJob = null
        nextUpResolveJob = null
        inFlightNextUpSignature = null
    }

    fun clearCaches() {
        synchronized(playlistCache) {
            playlistCache.clear()
        }
        lastResolvedCompletedSignature = null
        lastResolvedCompletedAtMs = 0L
    }

    fun cancelDirectoryQueries() {
        directoryQueryVersion++
        directoryFetchJob?.cancel()
        directoryPrevPageJob?.cancel()
        directoryNextPageJob?.cancel()
        directoryPlaylistJob?.cancel()
    }

    suspend fun getOrFetchPlaylist(
        key: PlaylistCacheKey,
        forceRefresh: Boolean = false
    ): List<MediaFileDto> {
        val now = clock()
        if (!forceRefresh) {
            synchronized(playlistCache) {
                val cached = playlistCache[key]
                if (cached != null && now - cached.cachedAtMs <= playlistCacheTtlMs) {
                    return cached.items
                }
            }
        }
        val res = withContext(ioDispatcher) {
            dataSource.getDirectoryPlaylist(
                sourceId = key.sourceId,
                path = key.normalizedPath,
                recursive = key.recursive,
                mediaType = "video",
                sortBy = key.sortBy,
                sortDirection = key.sortDirection
            )
        }
        synchronized(playlistCache) {
            playlistCache[key] = CachedDirectoryPlaylist(res.items, clock())
        }
        return res.items
    }

    /**
     * 仅为已完成观看（COMPLETED）的继续观看卡片推导动态下一集。
     * - 仅在「完播指纹有效期内且上次解析全部成功」时跳过请求；超过 playlistCacheTtlMs 后自动重新拉取以感知 NAS 新增剧集；
     * - 若上次解析存在网络失败，绝不固化指纹，网络恢复后下次调用立即重试；
     * - 相同目录播放列表复用 TTL 内存缓存，避免周期性断点保存引发重复拉流。
     */
    fun resolveContinueWatchingNextUpIfNeeded(
        cards: List<VideoWatchRecord>,
        isAuthenticated: Boolean,
        force: Boolean = false
    ) {
        if (!isAuthenticated) return
        val completedCards = cards.filter { it.status == PersistedWatchStatus.COMPLETED }.take(6)
        if (completedCards.isEmpty()) {
            nextUpRequestSeq++
            nextUpResolveJob?.cancel()
            inFlightNextUpSignature = null
            lastResolvedCompletedSignature = ""
            lastResolvedCompletedAtMs = clock()
            writeContinueWatchingNextUp(emptyMap())
            return
        }

        val signature = completedCards.joinToString("|") { rec ->
            val ctx = rec.toPlaybackContext()
            "${rec.mediaId}:${ctx.sourceId}:${ctx.normalizedDirectoryPath}:${ctx.recursive}:${ctx.effectiveSortBy()}:${ctx.effectiveSortDirection()}"
        }
        val now = clock()
        val isFreshResolved = signature == lastResolvedCompletedSignature &&
            (now - lastResolvedCompletedAtMs) <= playlistCacheTtlMs
        val isSameInFlight = signature == inFlightNextUpSignature &&
            nextUpResolveJob?.isActive == true
        if (!force && (isFreshResolved || isSameInFlight)) {
            return
        }

        val reqSeq = ++nextUpRequestSeq
        inFlightNextUpSignature = signature
        nextUpResolveJob?.cancel()
        nextUpResolveJob = scope.launch {
            try {
                val resolved = LinkedHashMap<Int, MediaFileDto>()
                var allSucceeded = true
                for (rec in completedCards) {
                    val ctx = rec.toPlaybackContext()
                    if (!ctx.canFetchServerDirectoryPlaylist) continue
                    val key = PlaylistCacheKey(
                        sourceId = ctx.sourceId,
                        normalizedPath = ctx.normalizedDirectoryPath.orEmpty(),
                        recursive = ctx.recursive,
                        sortBy = ctx.effectiveSortBy(),
                        sortDirection = ctx.effectiveSortDirection()
                    )
                    try {
                        val items = getOrFetchPlaylist(key, forceRefresh = force)
                        val idx = items.indexOfFirst { it.id == rec.mediaId }
                        if (idx >= 0 && idx + 1 < items.size) {
                            resolved[rec.mediaId] = items[idx + 1]
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        allSucceeded = false
                    }
                }
                if (isActive && reqSeq == nextUpRequestSeq) {
                    if (allSucceeded) {
                        lastResolvedCompletedSignature = signature
                        lastResolvedCompletedAtMs = clock()
                        writeContinueWatchingNextUp(resolved)
                    } else {
                        // 任一卡片拉取失败时不固化指纹，确保网络恢复后下次触发立即重试
                        if (lastResolvedCompletedSignature == signature) {
                            lastResolvedCompletedSignature = null
                            lastResolvedCompletedAtMs = 0L
                        }
                        if (resolved.isNotEmpty()) {
                            writeContinueWatchingNextUp(resolved)
                        }
                    }
                }
            } finally {
                if (reqSeq == nextUpRequestSeq) {
                    inFlightNextUpSignature = null
                }
            }
        }
    }

    /**
     * 切换目录递归开关：立即清除旧 fullPlaylist（防止搜索期间残留过期选集）并按新范围重新加载。
     */
    fun toggleRecursive(recursive: Boolean) {
        val cur = readDirectoryState() ?: return
        if (cur.recursive == recursive) return
        val next = cur.copy(
            recursive = recursive,
            fullPlaylist = emptyList(),
            highlightMediaId = null,
            scrollToTopEventId = cur.scrollToTopEventId + 1,
            isLoading = true,
            error = null
        )
        writeDirectoryState(next)
        fetchDirectoryContent(next, targetPage = 1, locateMediaId = null, loadFullPlaylist = true)
    }

    /**
     * 切换目录正/倒序：立即清除旧 fullPlaylist（防止搜索期间切换排序后残留反向旧选集）并按新顺序加载。
     */
    fun toggleSortOrder() {
        val cur = readDirectoryState() ?: return
        val next = cur.copy(
            sortDescending = !cur.sortDescending,
            fullPlaylist = emptyList(),
            highlightMediaId = null,
            scrollToTopEventId = cur.scrollToTopEventId + 1,
            isLoading = true,
            error = null
        )
        writeDirectoryState(next)
        fetchDirectoryContent(next, targetPage = 1, locateMediaId = null, loadFullPlaylist = true)
    }

    /**
     * 退出目录内搜索：若之前处于搜索态、存在待执行防抖查询、或搜索期间清空了 fullPlaylist，
     * 立即按最新 recursive / sortDescending 条件重载列表并恢复完整选集（命中未变化缓存时零额外请求）。
     */
    fun exitSearch(hadPendingSearchDebounce: Boolean = false) {
        val cur = readDirectoryState() ?: return
        val shouldReload = cur.inDirectorySearch.isNotEmpty() ||
            hadPendingSearchDebounce ||
            (cur.totalVideos > 0 && cur.fullPlaylist.isEmpty())
        if (shouldReload) {
            val next = cur.copy(
                searchActive = false,
                inDirectorySearch = "",
                isLoading = true,
                error = null
            )
            writeDirectoryState(next)
            fetchDirectoryContent(next, targetPage = 1, locateMediaId = null, loadFullPlaylist = true)
        } else {
            writeDirectoryState(cur.copy(searchActive = false))
        }
    }

    /**
     * 执行目录内搜索查询；当搜索词清空时按最新 recursive / sortDescending 恢复完整选集。
     */
    fun applySearchQuery(query: String) {
        val cur = readDirectoryState() ?: return
        val next = cur.copy(
            inDirectorySearch = query,
            isLoading = true,
            error = null
        )
        writeDirectoryState(next)
        fetchDirectoryContent(
            state = next,
            targetPage = 1,
            locateMediaId = null,
            loadFullPlaylist = query.trim().isEmpty()
        )
    }

    fun fetchDirectoryContent(
        state: DirectoryViewState,
        targetPage: Int,
        locateMediaId: Int?,
        loadFullPlaylist: Boolean,
        forceRefreshPlaylist: Boolean = false
    ) {
        // 递增查询版本并取消全部旧目录与双向分页任务，防止过期数据回写
        cancelDirectoryQueries()
        val version = directoryQueryVersion
        val ref = state.ref
        val inDirQuery = state.inDirectorySearch.trim().ifEmpty { null }
        val effectiveRecursive = state.recursive || inDirQuery != null
        val sortBy = if (effectiveRecursive) VideoSortMode.PATH_EPISODE.apiSortBy else VideoSortMode.EPISODE.apiSortBy
        val sortDir = if (state.sortDescending) "desc" else "asc"

        writeDirectoryState(
            state.copy(
                isLoading = true,
                isLoadingPrev = false,
                isLoadingNext = false,
                error = null
            )
        )

        directoryFetchJob = scope.launch {
            try {
                // 使用 coroutineScope 包裹并行请求，确保任一子请求异常时安全回抛至外层 try/catch，不取消父作用域
                val (folders, filesRes) = coroutineScope {
                    val foldersDeferred = async(ioDispatcher) {
                        if (inDirQuery != null) {
                            emptyList()
                        } else {
                            dataSource.getDirectory(
                                path = ref.normalizedPath,
                                sourceId = ref.sourceId,
                                mediaType = "video",
                                foldersOnly = true
                            ).filter { it.isFolder() }
                        }
                    }
                    val filesDeferred = async(ioDispatcher) {
                        dataSource.getMediaFiles(
                            page = targetPage,
                            pageSize = pageSize,
                            search = inDirQuery,
                            mediaType = "video",
                            sourceId = ref.sourceId,
                            path = ref.normalizedPath,
                            recursive = effectiveRecursive,
                            sortBy = sortBy,
                            sortDirection = sortDir,
                            locateMediaId = locateMediaId
                        )
                    }
                    foldersDeferred.await() to filesDeferred.await()
                }

                val latest = readDirectoryState()
                if (isActive && version == directoryQueryVersion && latest != null && matchesQueryState(latest, state)) {
                    writeDirectoryState(
                        latest.copy(
                            subfolders = folders,
                            videos = filesRes.files,
                            totalVideos = filesRes.total,
                            loadedStartPage = filesRes.page,
                            loadedEndPage = filesRes.page,
                            locatedIndex = filesRes.locatedIndex,
                            isLoading = false,
                            error = null
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val latest = readDirectoryState()
                if (isActive && version == directoryQueryVersion && latest != null && matchesQueryState(latest, state)) {
                    writeDirectoryState(
                        latest.copy(
                            isLoading = false,
                            error = "加载目录失败：${e.message ?: "请检查网络连接"}"
                        )
                    )
                }
            }
        }

        if (loadFullPlaylist && inDirQuery == null) {
            val playlistKey = PlaylistCacheKey(
                sourceId = ref.sourceId,
                normalizedPath = ref.normalizedPath,
                recursive = state.recursive,
                sortBy = if (state.recursive) VideoSortMode.PATH_EPISODE.apiSortBy else VideoSortMode.EPISODE.apiSortBy,
                sortDirection = sortDir
            )
            directoryPlaylistJob = scope.launch {
                runCatching {
                    val items = getOrFetchPlaylist(playlistKey, forceRefresh = forceRefreshPlaylist)
                    val latest = readDirectoryState()
                    if (isActive && version == directoryQueryVersion && latest != null && matchesQueryState(latest, state)) {
                        writeDirectoryState(latest.copy(fullPlaylist = items))
                    }
                }
            }
        }
    }

    fun loadPreviousPage() {
        val cur = readDirectoryState() ?: return
        if (cur.isLoading || cur.isLoadingPrev || !cur.hasPrevPage) return
        val expectedVersion = directoryQueryVersion
        val prevPage = cur.loadedStartPage - 1
        writeDirectoryState(cur.copy(isLoadingPrev = true, error = null))

        directoryPrevPageJob?.cancel()
        directoryPrevPageJob = scope.launch {
            try {
                val inDirQuery = cur.inDirectorySearch.trim().ifEmpty { null }
                val effectiveRecursive = cur.recursive || inDirQuery != null
                val sortBy = if (effectiveRecursive) VideoSortMode.PATH_EPISODE.apiSortBy else VideoSortMode.EPISODE.apiSortBy
                val sortDir = if (cur.sortDescending) "desc" else "asc"
                val res = withContext(ioDispatcher) {
                    dataSource.getMediaFiles(
                        page = prevPage,
                        pageSize = pageSize,
                        search = inDirQuery,
                        mediaType = "video",
                        sourceId = cur.ref.sourceId,
                        path = cur.ref.normalizedPath,
                        recursive = effectiveRecursive,
                        sortBy = sortBy,
                        sortDirection = sortDir,
                        locateMediaId = null
                    )
                }
                val latest = readDirectoryState()
                if (isActive && expectedVersion == directoryQueryVersion && latest != null && matchesQueryState(latest, cur)) {
                    val existingIds = latest.videos.mapTo(HashSet()) { it.id }
                    val prepended = res.files.filter { it.id !in existingIds }
                    writeDirectoryState(
                        latest.copy(
                            videos = prepended + latest.videos,
                            loadedStartPage = prevPage,
                            totalVideos = res.total,
                            isLoadingPrev = false,
                            error = null
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val latest = readDirectoryState()
                if (isActive && expectedVersion == directoryQueryVersion && latest != null && matchesQueryState(latest, cur)) {
                    writeDirectoryState(
                        latest.copy(
                            isLoadingPrev = false,
                            error = "加载上一页失败：${e.message ?: "网络异常"}"
                        )
                    )
                }
            }
        }
    }

    fun loadNextPage() {
        val cur = readDirectoryState() ?: return
        if (cur.isLoading || cur.isLoadingNext || !cur.hasNextPage) return
        val expectedVersion = directoryQueryVersion
        val nextPage = cur.loadedEndPage + 1
        writeDirectoryState(cur.copy(isLoadingNext = true, error = null))

        directoryNextPageJob?.cancel()
        directoryNextPageJob = scope.launch {
            try {
                val inDirQuery = cur.inDirectorySearch.trim().ifEmpty { null }
                val effectiveRecursive = cur.recursive || inDirQuery != null
                val sortBy = if (effectiveRecursive) VideoSortMode.PATH_EPISODE.apiSortBy else VideoSortMode.EPISODE.apiSortBy
                val sortDir = if (cur.sortDescending) "desc" else "asc"
                val res = withContext(ioDispatcher) {
                    dataSource.getMediaFiles(
                        page = nextPage,
                        pageSize = pageSize,
                        search = inDirQuery,
                        mediaType = "video",
                        sourceId = cur.ref.sourceId,
                        path = cur.ref.normalizedPath,
                        recursive = effectiveRecursive,
                        sortBy = sortBy,
                        sortDirection = sortDir,
                        locateMediaId = null
                    )
                }
                val latest = readDirectoryState()
                if (isActive && expectedVersion == directoryQueryVersion && latest != null && matchesQueryState(latest, cur)) {
                    val existingIds = latest.videos.mapTo(HashSet()) { it.id }
                    val appended = res.files.filter { it.id !in existingIds }
                    writeDirectoryState(
                        latest.copy(
                            videos = latest.videos + appended,
                            loadedEndPage = nextPage,
                            totalVideos = res.total,
                            isLoadingNext = false,
                            error = null
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val latest = readDirectoryState()
                if (isActive && expectedVersion == directoryQueryVersion && latest != null && matchesQueryState(latest, cur)) {
                    writeDirectoryState(
                        latest.copy(
                            isLoadingNext = false,
                            error = "加载下一页失败：${e.message ?: "网络异常"}"
                        )
                    )
                }
            }
        }
    }

    private fun matchesQueryState(a: DirectoryViewState, b: DirectoryViewState): Boolean {
        return a.ref.stableKey == b.ref.stableKey &&
            a.recursive == b.recursive &&
            a.sortDescending == b.sortDescending &&
            a.inDirectorySearch == b.inDirectorySearch
    }
}
