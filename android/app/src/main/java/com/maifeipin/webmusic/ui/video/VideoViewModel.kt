package com.maifeipin.webmusic.ui.video

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.maifeipin.webmusic.core.network.DirectoryNodeDto
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.DirectoryResumeAction
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.PinnedVideoDirectory
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoPinnedDirectoryRepository
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoSortMode
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DirectoryViewState(
    val ref: DirectoryRef,
    val recursive: Boolean = false,
    val sortDescending: Boolean = false,
    val inDirectorySearch: String = "",
    val searchActive: Boolean = false,
    val subfolders: List<DirectoryNodeDto> = emptyList(),
    val videos: List<MediaFileDto> = emptyList(),
    val fullPlaylist: List<MediaFileDto> = emptyList(),
    val totalVideos: Int = 0,
    val loadedStartPage: Int = 1,
    val loadedEndPage: Int = 1,
    val highlightMediaId: Int? = null,
    val locatedIndex: Int? = null,
    val isLoading: Boolean = false,
    val isLoadingPrev: Boolean = false,
    val isLoadingNext: Boolean = false,
    val error: String? = null
) {
    val hasPrevPage: Boolean get() = loadedStartPage > 1
    val hasNextPage: Boolean get() = (loadedEndPage * VideoViewModel.PAGE_SIZE) < totalVideos
}

/**
 * 视频模块独立 ViewModel（解耦出 MainActivity）：
 * 管理视频首页（目录 / 列表 / 最近）、收藏目录、观看记录、目录钻取栈、双向分页定位（支持第 300 集直达）
 * 与完整目录选集加载。
 */
class VideoViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        const val PAGE_SIZE = 40
        val BUILT_IN_CATEGORIES = listOf("PT剧集", "影视", "PT电影", "儿童动画", "MV")
    }

    val watchRepository: VideoWatchRepository = VideoWatchRepository.create(application)
    val pinnedRepository: VideoPinnedDirectoryRepository = VideoPinnedDirectoryRepository.create(application)

    private var tokenManager: TokenManager? = null
    private var boundScopeSignature: String? = null

    // 导航栈
    var navStack by mutableStateOf(VideoNavStack())
        private set

    // 根扫描源目录列表
    var rootSources by mutableStateOf<List<DirectoryNodeDto>>(emptyList())
        private set
    var isRootLoading by mutableStateOf(false)
        private set
    var rootError by mutableStateOf<String?>(null)
        private set

    // 收藏目录 & 观看记录（随 serverUrl + username 隔离刷新）
    var pinnedDirectories by mutableStateOf<List<PinnedVideoDirectory>>(emptyList())
        private set
    var watchRecords by mutableStateOf<List<VideoWatchRecord>>(emptyList())
        private set
    var watchRecordsById by mutableStateOf<Map<Int, VideoWatchRecord>>(emptyMap())
        private set
    var continueWatchingCards by mutableStateOf<List<VideoWatchRecord>>(emptyList())
        private set
    // 首页继续观看卡片动态推导的下一集（key = record.mediaId，仅对 COMPLETED 生效，绝不持久化）
    var continueWatchingNextUp by mutableStateOf<Map<Int, MediaFileDto>>(emptyMap())
        private set

    // 全库视频列表 & 筛选状态
    val listVideos = mutableStateListOf<MediaFileDto>()
    var listPage by mutableIntStateOf(1)
        private set
    var totalVideos by mutableIntStateOf(0)
        private set
    var isListLoading by mutableStateOf(false)
        private set
    var listError by mutableStateOf<String?>(null)
        private set
    var listSearchQuery by mutableStateOf("")
    var confirmedListQuery by mutableStateOf("")
        private set
    var isDebouncingListSearch by mutableStateOf(false)
        private set
    var listFilterExpanded by mutableStateOf(false)
    var selectedCategory by mutableStateOf<String?>(null)
    var selectedQuality by mutableStateOf<String?>(null)
    var selectedFormat by mutableStateOf<String?>(null)
    var listSortDescending by mutableStateOf(false)
    var customTags by mutableStateOf<List<String>>(emptyList())
        private set

    // 当前目录页状态
    var directoryState by mutableStateOf<DirectoryViewState?>(null)
        private set

    // 从搜索返回后触发一次滚回恢复的递增令牌
    var pendingRestoreSnapshot by mutableStateOf<VideoSearchSnapshot?>(null)
        private set

    private var listQueryVersion = 0L
    private var listFetchJob: Job? = null
    private var rootFetchJob: Job? = null
    private var directoryFetchJob: Job? = null
    private var directoryPlaylistJob: Job? = null
    private var directorySearchDebounceJob: Job? = null
    private var nextUpResolveJob: Job? = null

    val listActiveFilterCount: Int
        get() = listOfNotNull(selectedCategory, selectedQuality, selectedFormat).size +
            if (listSortDescending) 1 else 0

    fun bind(tm: TokenManager) {
        tokenManager = tm
        val sig = "${tm.serverUrl}|${tm.username.orEmpty()}|${tm.token != null}"
        if (boundScopeSignature != sig) {
            val prevHadUser = boundScopeSignature != null
            boundScopeSignature = sig
            refreshLocalStores()
            customTags = VideoProgressStore.getCustomVideoTags(getApplication(), tm.serverUrl)
            if (tm.token == null) {
                clearRemoteData()
            } else {
                if (prevHadUser) {
                    navStack = VideoNavStack()
                    directoryState = null
                    listVideos.clear()
                    totalVideos = 0
                }
                loadRootSources()
                if (listVideos.isEmpty()) {
                    refreshList(reset = true)
                }
            }
        }
    }

    fun onSessionCleared() {
        listFetchJob?.cancel()
        rootFetchJob?.cancel()
        directoryFetchJob?.cancel()
        directoryPlaylistJob?.cancel()
        directorySearchDebounceJob?.cancel()
        nextUpResolveJob?.cancel()
        clearRemoteData()
        navStack = VideoNavStack()
        directoryState = null
        boundScopeSignature = null
    }

    private fun clearRemoteData() {
        rootSources = emptyList()
        rootError = null
        isRootLoading = false
        listVideos.clear()
        totalVideos = 0
        listPage = 1
        listSearchQuery = ""
        confirmedListQuery = ""
        isDebouncingListSearch = false
        listError = null
        selectedCategory = null
        selectedQuality = null
        selectedFormat = null
        listSortDescending = false
        listFilterExpanded = false
        continueWatchingNextUp = emptyMap()
        refreshLocalStores()
    }

    fun refreshLocalStores() {
        val tm = tokenManager ?: return
        val server = tm.serverUrl
        val user = tm.username
        pinnedDirectories = pinnedRepository.getAll(server, user)
        val all = watchRepository.getAllRecords(server, user)
        watchRecords = all
        watchRecordsById = all.associateBy { it.mediaId }
        val cards = watchRepository.getContinueWatchingCards(server, user)
        continueWatchingCards = cards
        resolveContinueWatchingNextUpAsync(cards)
    }

    private fun resolveContinueWatchingNextUpAsync(cards: List<VideoWatchRecord>) {
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) return
        val completedCards = cards.filter { it.status == PersistedWatchStatus.COMPLETED }.take(6)
        if (completedCards.isEmpty()) {
            continueWatchingNextUp = emptyMap()
            return
        }
        nextUpResolveJob?.cancel()
        nextUpResolveJob = viewModelScope.launch {
            val api = WebMusicNetwork.createApi(tm)
            val resolved = LinkedHashMap<Int, MediaFileDto>()
            for (rec in completedCards) {
                val ctx = rec.toPlaybackContext()
                if (!ctx.canFetchServerDirectoryPlaylist) continue
                runCatching {
                    val pl = withContext(Dispatchers.IO) {
                        api.getDirectoryPlaylist(
                            sourceId = ctx.sourceId,
                            path = ctx.normalizedDirectoryPath,
                            recursive = ctx.recursive,
                            mediaType = "video",
                            sortBy = ctx.effectiveSortBy()
                        )
                    }
                    val idx = pl.items.indexOfFirst { it.id == rec.mediaId }
                    if (idx >= 0 && idx + 1 < pl.items.size) {
                        resolved[rec.mediaId] = pl.items[idx + 1]
                    }
                }
            }
            if (isActive) {
                continueWatchingNextUp = resolved
            }
        }
    }

    fun loadRootSources() {
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) return
        rootFetchJob?.cancel()
        rootFetchJob = viewModelScope.launch {
            isRootLoading = true
            rootError = null
            try {
                val api = WebMusicNetwork.createApi(tm)
                val nodes = withContext(Dispatchers.IO) {
                    api.getDirectory(path = "", mediaType = "video", foldersOnly = true)
                }
                rootSources = nodes.filter { it.isFolder() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                rootError = "加载视频目录失败：${e.message ?: "请检查网络连接"}"
            } finally {
                isRootLoading = false
            }
        }
    }

    // ==================== 导航操作 ====================

    fun selectHomeTab(tab: VideoHomeTab) {
        navStack = navStack.switchHomeTab(tab)
        directoryState = null
        if (tab == VideoHomeTab.DIRECTORY && rootSources.isEmpty()) {
            loadRootSources()
        } else if (tab == VideoHomeTab.LIST && listVideos.isEmpty()) {
            refreshList(reset = true)
        } else if (tab == VideoHomeTab.RECENT) {
            refreshLocalStores()
        }
    }

    fun openDirectory(
        ref: DirectoryRef,
        highlightMediaId: Int? = null,
        initialRecursive: Boolean = false,
        searchSnapshot: VideoSearchSnapshot? = null
    ) {
        val enrichedRef = enrichSourceName(ref)
        navStack = navStack.pushDirectory(
            ref = enrichedRef,
            highlightMediaId = highlightMediaId,
            initialRecursive = initialRecursive,
            searchSnapshotToPreserve = searchSnapshot
        )
        loadDirectoryRoute(
            VideoRoute.Directory(
                ref = enrichedRef,
                highlightMediaId = highlightMediaId,
                initialRecursive = initialRecursive,
                fromSearch = searchSnapshot != null
            )
        )
    }

    fun openVideoParentDirectory(song: MediaFileDto, searchSnapshot: VideoSearchSnapshot? = null) {
        val dirPath = song.parentPath?.takeIf { it.isNotBlank() }
            ?: VideoEpisodeSorter.parentDirectoryOf(song.filePath)
            ?: return
        val ref = enrichSourceName(
            DirectoryRef(
                sourceId = song.scanSourceId,
                path = dirPath,
                displayName = DirectoryRef.leafNameOf(dirPath),
                parentPath = DirectoryRef.normalizeDirPath(dirPath).substringBeforeLast('/', "").ifEmpty { null }
            )
        )
        openDirectory(ref = ref, highlightMediaId = song.id, searchSnapshot = searchSnapshot)
    }

    fun navigateToBreadcrumb(segment: DirectoryRef) {
        val enriched = enrichSourceName(segment)
        navStack = navStack.navigateToBreadcrumb(enriched)
        loadDirectoryRoute(VideoRoute.Directory(ref = enriched))
    }

    fun navigateToRoot() {
        navStack = navStack.navigateToRoot()
        directoryState = null
        if (rootSources.isEmpty()) loadRootSources()
    }

    /**
     * 系统返回键：严格按访问历史退回。若返回到由搜索跳转过来的 Home(LIST)，发出滚动位置恢复令牌。
     */
    fun popBack(): Boolean {
        if (!navStack.canPop) return false
        navStack = navStack.pop()
        when (val top = navStack.current) {
            is VideoRoute.Home -> {
                directoryState = null
                top.restoredSnapshot?.let { snap ->
                    listSearchQuery = snap.query
                    selectedCategory = snap.selectedCategory
                    selectedQuality = snap.selectedQuality
                    selectedFormat = snap.selectedFormat
                    listSortDescending = snap.sortDescending
                    pendingRestoreSnapshot = snap
                }
            }
            is VideoRoute.Directory -> {
                loadDirectoryRoute(top)
            }
        }
        return true
    }

    fun consumePendingRestoreSnapshot() {
        pendingRestoreSnapshot = null
    }

    fun jumpFromDirectorySearchToGlobalSearch(query: String) {
        listSearchQuery = query
        navStack = navStack.switchHomeTab(VideoHomeTab.LIST)
        directoryState = null
        refreshList(reset = true)
    }

    private fun enrichSourceName(ref: DirectoryRef): DirectoryRef {
        if (!ref.sourceName.isNullOrBlank()) return ref
        val srcName = ref.sourceId?.let { id ->
            rootSources.firstOrNull { it.sourceId == id }?.name
        }
        return if (!srcName.isNullOrBlank()) ref.copy(sourceName = srcName) else ref
    }

    // ==================== 目录页数据加载与双向定位分页 ====================

    private fun loadDirectoryRoute(route: VideoRoute.Directory) {
        val initial = DirectoryViewState(
            ref = route.ref,
            recursive = route.initialRecursive,
            highlightMediaId = route.highlightMediaId,
            isLoading = true
        )
        directoryState = initial
        fetchDirectoryContent(
            state = initial,
            targetPage = 1,
            locateMediaId = route.highlightMediaId,
            loadFullPlaylist = true
        )
    }

    fun reloadCurrentDirectory() {
        val cur = directoryState ?: return
        fetchDirectoryContent(
            state = cur.copy(isLoading = true, error = null),
            targetPage = 1,
            locateMediaId = null,
            loadFullPlaylist = true
        )
    }

    fun toggleDirectoryRecursive(recursive: Boolean) {
        val cur = directoryState ?: return
        if (cur.recursive == recursive) return
        val next = cur.copy(
            recursive = recursive,
            highlightMediaId = null,
            isLoading = true,
            error = null
        )
        directoryState = next
        fetchDirectoryContent(next, targetPage = 1, locateMediaId = null, loadFullPlaylist = true)
    }

    fun toggleDirectorySortOrder() {
        val cur = directoryState ?: return
        val next = cur.copy(
            sortDescending = !cur.sortDescending,
            highlightMediaId = null,
            isLoading = true,
            error = null
        )
        directoryState = next
        fetchDirectoryContent(next, targetPage = 1, locateMediaId = null, loadFullPlaylist = false)
    }

    fun setDirectorySearchActive(active: Boolean) {
        val cur = directoryState ?: return
        if (!active && cur.inDirectorySearch.isNotEmpty()) {
            val next = cur.copy(searchActive = false, inDirectorySearch = "", isLoading = true, error = null)
            directoryState = next
            fetchDirectoryContent(next, targetPage = 1, locateMediaId = null, loadFullPlaylist = false)
        } else {
            directoryState = cur.copy(searchActive = active)
        }
    }

    fun updateDirectorySearchQuery(query: String) {
        val cur = directoryState ?: return
        val next = cur.copy(inDirectorySearch = query)
        directoryState = next
        directorySearchDebounceJob?.cancel()
        directorySearchDebounceJob = viewModelScope.launch {
            delay(350)
            val latest = directoryState ?: return@launch
            if (latest.ref.stableKey == cur.ref.stableKey && latest.inDirectorySearch == query) {
                fetchDirectoryContent(
                    latest.copy(isLoading = true, error = null),
                    targetPage = 1,
                    locateMediaId = null,
                    loadFullPlaylist = false
                )
            }
        }
    }

    fun loadPreviousDirectoryPage() {
        val cur = directoryState ?: return
        if (cur.isLoading || cur.isLoadingPrev || !cur.hasPrevPage) return
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) return
        val prevPage = cur.loadedStartPage - 1
        directoryState = cur.copy(isLoadingPrev = true)
        viewModelScope.launch {
            try {
                val api = WebMusicNetwork.createApi(tm)
                val effectiveRecursive = cur.recursive || cur.inDirectorySearch.isNotBlank()
                val sortBy = if (effectiveRecursive) VideoSortMode.PATH_EPISODE.apiSortBy else VideoSortMode.EPISODE.apiSortBy
                val res = withContext(Dispatchers.IO) {
                    api.getMediaFiles(
                        page = prevPage,
                        pageSize = PAGE_SIZE,
                        search = cur.inDirectorySearch.trim().ifEmpty { null },
                        mediaType = "video",
                        sourceId = cur.ref.sourceId,
                        path = cur.ref.normalizedPath,
                        recursive = effectiveRecursive,
                        sortBy = sortBy,
                        sortDirection = if (cur.sortDescending) "desc" else "asc"
                    )
                }
                val latest = directoryState
                if (latest != null && latest.ref.stableKey == cur.ref.stableKey) {
                    val existingIds = latest.videos.mapTo(HashSet()) { it.id }
                    val prepended = res.files.filter { it.id !in existingIds }
                    directoryState = latest.copy(
                        videos = prepended + latest.videos,
                        loadedStartPage = prevPage,
                        totalVideos = res.total,
                        isLoadingPrev = false
                    )
                }
            } catch (_: CancellationException) {
                // ignore
            } catch (e: Exception) {
                val latest = directoryState
                if (latest != null && latest.ref.stableKey == cur.ref.stableKey) {
                    directoryState = latest.copy(isLoadingPrev = false, error = "加载上一页失败：${e.message ?: "网络异常"}")
                }
            }
        }
    }

    fun loadNextDirectoryPage() {
        val cur = directoryState ?: return
        if (cur.isLoading || cur.isLoadingNext || !cur.hasNextPage) return
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) return
        val nextPage = cur.loadedEndPage + 1
        directoryState = cur.copy(isLoadingNext = true)
        viewModelScope.launch {
            try {
                val api = WebMusicNetwork.createApi(tm)
                val effectiveRecursive = cur.recursive || cur.inDirectorySearch.isNotBlank()
                val sortBy = if (effectiveRecursive) VideoSortMode.PATH_EPISODE.apiSortBy else VideoSortMode.EPISODE.apiSortBy
                val res = withContext(Dispatchers.IO) {
                    api.getMediaFiles(
                        page = nextPage,
                        pageSize = PAGE_SIZE,
                        search = cur.inDirectorySearch.trim().ifEmpty { null },
                        mediaType = "video",
                        sourceId = cur.ref.sourceId,
                        path = cur.ref.normalizedPath,
                        recursive = effectiveRecursive,
                        sortBy = sortBy,
                        sortDirection = if (cur.sortDescending) "desc" else "asc"
                    )
                }
                val latest = directoryState
                if (latest != null && latest.ref.stableKey == cur.ref.stableKey) {
                    val existingIds = latest.videos.mapTo(HashSet()) { it.id }
                    val appended = res.files.filter { it.id !in existingIds }
                    directoryState = latest.copy(
                        videos = latest.videos + appended,
                        loadedEndPage = nextPage,
                        totalVideos = res.total,
                        isLoadingNext = false
                    )
                }
            } catch (_: CancellationException) {
                // ignore
            } catch (e: Exception) {
                val latest = directoryState
                if (latest != null && latest.ref.stableKey == cur.ref.stableKey) {
                    directoryState = latest.copy(isLoadingNext = false, error = "加载下一页失败：${e.message ?: "网络异常"}")
                }
            }
        }
    }

    private fun fetchDirectoryContent(
        state: DirectoryViewState,
        targetPage: Int,
        locateMediaId: Int?,
        loadFullPlaylist: Boolean
    ) {
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) {
            directoryState = state.copy(isLoading = false, error = "尚未登录")
            return
        }
        directoryFetchJob?.cancel()
        val ref = state.ref
        val inDirQuery = state.inDirectorySearch.trim().ifEmpty { null }
        val effectiveRecursive = state.recursive || inDirQuery != null
        val sortBy = if (effectiveRecursive) VideoSortMode.PATH_EPISODE.apiSortBy else VideoSortMode.EPISODE.apiSortBy
        val sortDir = if (state.sortDescending) "desc" else "asc"

        directoryFetchJob = viewModelScope.launch {
            directoryState = state.copy(isLoading = true, error = null)
            try {
                val api = WebMusicNetwork.createApi(tm)
                val foldersDeferred = async(Dispatchers.IO) {
                    if (inDirQuery != null) {
                        emptyList()
                    } else {
                        api.getDirectory(
                            path = ref.normalizedPath,
                            sourceId = ref.sourceId,
                            mediaType = "video",
                            foldersOnly = true
                        ).filter { it.isFolder() }
                    }
                }
                val filesDeferred = async(Dispatchers.IO) {
                    api.getMediaFiles(
                        page = targetPage,
                        pageSize = PAGE_SIZE,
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

                val folders = foldersDeferred.await()
                val filesRes = filesDeferred.await()
                val latest = directoryState
                if (isActive && latest != null && latest.ref.stableKey == ref.stableKey) {
                    directoryState = latest.copy(
                        subfolders = folders,
                        videos = filesRes.files,
                        totalVideos = filesRes.total,
                        loadedStartPage = filesRes.page,
                        loadedEndPage = filesRes.page,
                        locatedIndex = filesRes.locatedIndex,
                        isLoading = false,
                        error = null
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val latest = directoryState
                if (isActive && latest != null && latest.ref.stableKey == ref.stableKey) {
                    directoryState = latest.copy(
                        isLoading = false,
                        error = "加载目录失败：${e.message ?: "请检查网络连接"}"
                    )
                }
            }
        }

        if (loadFullPlaylist && inDirQuery == null) {
            directoryPlaylistJob?.cancel()
            directoryPlaylistJob = viewModelScope.launch {
                runCatching {
                    val api = WebMusicNetwork.createApi(tm)
                    val pl = withContext(Dispatchers.IO) {
                        api.getDirectoryPlaylist(
                            sourceId = ref.sourceId,
                            path = ref.normalizedPath,
                            recursive = state.recursive,
                            mediaType = "video",
                            sortBy = if (state.recursive) VideoSortMode.PATH_EPISODE.apiSortBy else VideoSortMode.EPISODE.apiSortBy
                        )
                    }
                    val latest = directoryState
                    if (isActive && latest != null && latest.ref.stableKey == ref.stableKey && latest.recursive == state.recursive) {
                        directoryState = latest.copy(fullPlaylist = pl.items)
                    }
                }
            }
        }
    }

    fun resolveCurrentDirectoryAction(): DirectoryResumeAction? {
        val state = directoryState ?: return null
        val ordered = state.fullPlaylist.ifEmpty { state.videos }
        return VideoWatchRepository.resolveDirectoryAction(ordered, watchRecordsById)
    }

    // ==================== 收藏目录 & 观看状态管理 ====================

    fun isPinned(ref: DirectoryRef): Boolean {
        val tm = tokenManager ?: return false
        return pinnedRepository.isPinned(tm.serverUrl, tm.username, ref)
    }

    fun togglePin(ref: DirectoryRef): Boolean {
        val tm = tokenManager ?: return false
        val enriched = enrichSourceName(ref)
        val nowPinned = if (pinnedRepository.isPinned(tm.serverUrl, tm.username, enriched)) {
            pinnedDirectories = pinnedRepository.unpin(tm.serverUrl, tm.username, enriched.stableKey)
            false
        } else {
            pinnedDirectories = pinnedRepository.pin(tm.serverUrl, tm.username, enriched)
            true
        }
        return nowPinned
    }

    fun unpinDirectory(stableKey: String) {
        val tm = tokenManager ?: return
        pinnedDirectories = pinnedRepository.unpin(tm.serverUrl, tm.username, stableKey)
    }

    fun renamePinnedDirectory(stableKey: String, customName: String?) {
        val tm = tokenManager ?: return
        pinnedDirectories = pinnedRepository.rename(tm.serverUrl, tm.username, stableKey, customName)
    }

    fun movePinnedDirectory(stableKey: String, delta: Int) {
        val tm = tokenManager ?: return
        pinnedDirectories = pinnedRepository.move(tm.serverUrl, tm.username, stableKey, delta)
    }

    fun markVideoCompleted(song: MediaFileDto, context: VideoPlaybackContext) {
        val tm = tokenManager ?: return
        watchRepository.markCompleted(tm.serverUrl, tm.username, song, context)
        refreshLocalStores()
    }

    fun removeVideoWatchRecord(mediaId: Int) {
        val tm = tokenManager ?: return
        watchRepository.removeRecord(tm.serverUrl, tm.username, mediaId)
        refreshLocalStores()
    }

    fun clearCurrentDirectoryProgress(): Int {
        val tm = tokenManager ?: return 0
        val state = directoryState ?: return 0
        val removed = watchRepository.clearDirectoryProgress(
            canonicalServerUrl = tm.serverUrl,
            username = tm.username,
            sourceId = state.ref.sourceId,
            dirPath = state.ref.normalizedPath,
            recursive = state.recursive
        )
        refreshLocalStores()
        return removed
    }

    // ==================== 全库列表搜索与筛选 ====================

    fun buildListCriteria(): List<String>? {
        val list = buildList {
            selectedCategory?.let { add("genre:contains:$it") }
            selectedQuality?.let { add("filename:contains:$it") }
            selectedFormat?.let { add("filename:contains:$it") }
        }
        return list.ifEmpty { null }
    }

    fun onListSearchQueryChanged(newQuery: String) {
        listSearchQuery = newQuery
        isDebouncingListSearch = true
        listFetchJob?.cancel()
        val version = ++listQueryVersion
        viewModelScope.launch {
            delay(400)
            if (isActive && version == listQueryVersion) {
                executeListQuery(page = 1, search = newQuery, append = false, targetVersion = version)
            }
        }
    }

    fun clearListSearchQuery() {
        listSearchQuery = ""
        isDebouncingListSearch = true
        listFetchJob?.cancel()
        val version = ++listQueryVersion
        executeListQuery(page = 1, search = null, append = false, targetVersion = version)
    }

    fun refreshList(reset: Boolean = true) {
        listFetchJob?.cancel()
        val version = ++listQueryVersion
        val targetPage = if (reset) 1 else listPage + 1
        executeListQuery(
            page = targetPage,
            search = if (reset) listSearchQuery else confirmedListQuery,
            append = !reset,
            targetVersion = version
        )
    }

    fun loadMoreList() {
        if (isListLoading || isDebouncingListSearch || listVideos.size >= totalVideos) return
        val version = listQueryVersion
        executeListQuery(page = listPage + 1, search = confirmedListQuery, append = true, targetVersion = version)
    }

    fun onVideoTagsUpdated(mediaId: Int, joinedGenre: String, finalTags: List<String>) {
        val tm = tokenManager ?: return
        val listIdx = listVideos.indexOfFirst { it.id == mediaId }
        if (listIdx >= 0) {
            listVideos[listIdx] = listVideos[listIdx].copy(genre = joinedGenre)
        }
        directoryState?.let { st ->
            directoryState = st.copy(
                videos = st.videos.map { if (it.id == mediaId) it.copy(genre = joinedGenre) else it },
                fullPlaylist = st.fullPlaylist.map { if (it.id == mediaId) it.copy(genre = joinedGenre) else it }
            )
        }
        customTags = VideoProgressStore.rememberCustomVideoTags(
            context = getApplication(),
            canonicalServerUrl = tm.serverUrl,
            tags = finalTags,
            builtInCategories = BUILT_IN_CATEGORIES.toSet()
        )
    }

    private fun executeListQuery(page: Int, search: String?, append: Boolean, targetVersion: Long) {
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) return
        listFetchJob?.cancel()
        val criteria = buildListCriteria()
        val sortBy = if (listSortDescending) "title" else null
        val sortDirection = if (listSortDescending) "desc" else null

        listFetchJob = viewModelScope.launch {
            isListLoading = true
            listError = null
            try {
                val api = WebMusicNetwork.createApi(tm)
                val res = withContext(Dispatchers.IO) {
                    api.getMediaFiles(
                        page = page,
                        pageSize = PAGE_SIZE,
                        search = search?.trim()?.ifEmpty { null },
                        mediaType = "video",
                        criteria = criteria,
                        sortBy = sortBy,
                        sortDirection = sortDirection
                    )
                }
                if (isActive && targetVersion == listQueryVersion) {
                    totalVideos = res.total
                    if (!append) listVideos.clear()
                    listVideos.addAll(res.files)
                    listPage = page
                    confirmedListQuery = search?.trim().orEmpty()
                    val discoveredTags = res.files
                        .flatMap { VideoProgressStore.parseTags(it.genre) }
                        .filter { it !in BUILT_IN_CATEGORIES }
                        .distinct()
                    if (discoveredTags.any { it !in customTags }) {
                        customTags = VideoProgressStore.rememberCustomVideoTags(
                            context = getApplication(),
                            canonicalServerUrl = tm.serverUrl,
                            tags = discoveredTags,
                            builtInCategories = BUILT_IN_CATEGORIES.toSet()
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && targetVersion == listQueryVersion) {
                    listError = "加载视频失败：${e.message ?: "请检查网络连接"}"
                }
            } finally {
                if (isActive && targetVersion == listQueryVersion) {
                    isListLoading = false
                    isDebouncingListSearch = false
                }
            }
        }
    }
}
