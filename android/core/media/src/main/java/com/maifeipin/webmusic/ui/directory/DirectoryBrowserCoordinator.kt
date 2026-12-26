package com.maifeipin.webmusic.ui.directory

import com.maifeipin.webmusic.core.directory.PersistedDirectoryBrowserState
import com.maifeipin.webmusic.core.network.DirectoryNodeDto
import com.maifeipin.webmusic.core.network.DirectoryPlaylistResponse
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.PagedResult
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoPlaybackSource
import com.maifeipin.webmusic.core.player.VideoSortMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 统一目录浏览器远端数据源接口（支持生产 Retrofit 实现与 JVM 单元测试假数据源注入）。
 */
interface DirectoryBrowserRemoteDataSource {
    suspend fun getDirectory(
        path: String?,
        sourceId: Int?,
        mediaType: String,
        foldersOnly: Boolean,
        refresh: Boolean? = null
    ): List<DirectoryNodeDto>

    suspend fun getMediaFiles(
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

class RetrofitDirectoryBrowserDataSource(
    private val tokenManagerProvider: () -> TokenManager?
) : DirectoryBrowserRemoteDataSource {

    private fun requireApi() = WebMusicNetwork.createApi(
        tokenManagerProvider() ?: throw IllegalStateException("TokenManager 未初始化")
    )

    override suspend fun getDirectory(
        path: String?,
        sourceId: Int?,
        mediaType: String,
        foldersOnly: Boolean,
        refresh: Boolean?
    ): List<DirectoryNodeDto> = requireApi().getDirectory(
        path = path,
        sourceId = sourceId,
        mediaType = mediaType,
        foldersOnly = foldersOnly,
        refresh = refresh
    )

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

/**
 * 统一 NAS 目录浏览器不可变 UI 状态快照（供 TV 双栏与手机端共享消费）。
 */
data class DirectoryBrowserUiState(
    val roots: List<DirectoryTreeNode> = emptyList(),
    val isRootsLoading: Boolean = false,
    val rootsError: String? = null,
    val visibleTreeRows: List<VisibleTreeRow> = emptyList(),
    val expandedNodeKeys: Set<String> = emptySet(),
    val loadingNodeKeys: Set<String> = emptySet(),
    val nodeErrors: Map<String, String> = emptyMap(),
    val mediaFilter: DirectoryMediaFilter = DirectoryMediaFilter.ALL,
    val selectedRef: DirectoryRef? = null,
    val selectedNode: DirectoryTreeNode? = null,
    val isPreviewSelection: Boolean = false,
    val recursive: Boolean = false,
    val sortField: DirectorySortField = DirectorySortField.EPISODE_NATURAL,
    val sortDescending: Boolean = false,
    val viewMode: DirectoryContentViewMode = DirectoryContentViewMode.GRID,
    val treeCollapsed: Boolean = false,
    val searchActive: Boolean = false,
    val inDirSearch: String = "",
    val contentSubfolders: List<DirectoryTreeNode> = emptyList(),
    val contentItems: List<MediaFileDto> = emptyList(),
    val videoFullPlaylist: List<MediaFileDto> = emptyList(),
    val totalItems: Int = 0,
    val loadedStartPage: Int = 1,
    val loadedEndPage: Int = 1,
    val highlightMediaId: Int? = null,
    val locatedIndex: Int? = null,
    val isContentLoading: Boolean = false,
    val isLoadingPrev: Boolean = false,
    val isLoadingNext: Boolean = false,
    val contentError: String? = null,
    val scrollToTopEventId: Long = 0L,
    val treeScrollToNodeKey: String? = null,
    val treeScrollEventId: Long = 0L,
    val fallbackNotice: String? = null,
    val lastFocusedMediaId: Int? = null,
    val lastTreeNodeKey: String? = null
) {
    val selectedNodeKey: String? get() = selectedRef?.stableKey
    val hasPrevPage: Boolean get() = loadedStartPage > 1
    val hasNextPage: Boolean get() = (loadedEndPage * DirectoryBrowserCoordinator.PAGE_SIZE) < totalItems

    /** 当前范围内可播放视频总数（混合目录双按钮精确计数，区分是否含子目录）。 */
    val playableVideoCount: Int
        get() {
            if (mediaFilter == DirectoryMediaFilter.AUDIO) return 0
            if (inDirSearch.isNotBlank()) {
                return if (mediaFilter == DirectoryMediaFilter.VIDEO) totalItems else contentItems.count { it.isVideo() }
            }
            val node = selectedNode
            if (node != null) {
                val fromNode = if (recursive) node.videoCount else node.directVideoCount
                if (fromNode > 0) return fromNode
                // 兼容老服务端未返回 directVideoCount / videoCount 字段的场景
                if (node.videoCount == 0 && node.audioCount == 0 && contentItems.any { it.isVideo() }) {
                    return contentItems.count { it.isVideo() }
                }
                return fromNode
            }
            return contentItems.count { it.isVideo() }
        }

    /** 当前范围内可播放音频总数（混合目录双按钮精确计数，区分是否含子目录）。 */
    val playableAudioCount: Int
        get() {
            if (mediaFilter == DirectoryMediaFilter.VIDEO) return 0
            if (inDirSearch.isNotBlank()) {
                return if (mediaFilter == DirectoryMediaFilter.AUDIO) totalItems else contentItems.count { !it.isVideo() }
            }
            val node = selectedNode
            if (node != null) {
                val fromNode = if (recursive) node.audioCount else node.directAudioCount
                if (fromNode > 0) return fromNode
                if (node.videoCount == 0 && node.audioCount == 0 && contentItems.any { !it.isVideo() }) {
                    return contentItems.count { !it.isVideo() }
                }
                return fromNode
            }
            return contentItems.count { !it.isVideo() }
        }
}

private data class TreeChildrenCacheKey(
    val filter: DirectoryMediaFilter,
    val nodeKey: String
)

private data class CachedTreeChildren(
    val children: List<DirectoryTreeNode>,
    val cachedAtMs: Long
)

private data class VideoPlaylistCacheKey(
    val sourceId: Int?,
    val normalizedPath: String,
    val recursive: Boolean,
    val sortBy: String,
    val sortDirection: String
)

private data class CachedVideoPlaylist(
    val items: List<MediaFileDto>,
    val cachedAtMs: Long
)

private sealed class AncestorFetchResult {
    object Cached : AncestorFetchResult()
    data class Success(val dtos: List<DirectoryNodeDto>) : AncestorFetchResult()
    data class AuthDenied(val code: Int, val message: String) : AncestorFetchResult()
    data class NetworkFailure(val message: String) : AncestorFetchResult()
}

/**
 * 解析混合目录中点击视频时的真实播放上下文与候选列表：
 * - 目录内搜索（自动递归子树）按该视频自身真实所属目录构造上下文；
 * - 常规目录浏览使用当前目录 ref、recursive 与 sortDescending，确保与列表顺序一致。
 */
fun resolveBrowserVideoPlayback(
    state: DirectoryBrowserUiState,
    video: MediaFileDto
): Pair<VideoPlaybackContext, List<MediaFileDto>> {
    val ref = state.selectedRef
    return if (ref == null || state.inDirSearch.isNotBlank()) {
        VideoPlaybackContext.forMediaItem(
            song = video,
            source = VideoPlaybackSource.SEARCH,
            sortDescending = state.sortDescending
        ) to listOf(video)
    } else {
        val sortMode = when (state.sortField) {
            DirectorySortField.TITLE -> VideoSortMode.TITLE
            DirectorySortField.EPISODE_NATURAL -> if (state.recursive) VideoSortMode.PATH_EPISODE else VideoSortMode.EPISODE
        }
        val ctx = VideoPlaybackContext.forDirectory(
            ref = ref,
            recursive = state.recursive,
            sortDescending = state.sortDescending,
            sortMode = sortMode
        )
        val candidates = state.videoFullPlaylist.ifEmpty { state.contentItems.filter { it.isVideo() } }
        ctx to candidates
    }
}

/**
 * 纯 Kotlin 共享目录树协调器（无 Android Context 依赖，JVM 单测直验）：
 * 1. 按需懒加载扫描源及各层子目录，配备 256 节点有界 LRU 缓存（TTL 120s）；
 * 2. 严格区分「焦点预览 (previewDirectory)」与「正式选中 (selectDirectory)」：
 *    预览态绝不提前拉取完整视频选集、绝不建音频队列、绝不覆写正式历史与持久化状态；
 * 3. 所有请求显式传递 mediaType (all / video / audio)，彻底消除 /api/media 默认 audio 错配；
 * 4. 切换目录/筛选/排序/递归/搜索递增 contentVersion 并取消过期任务，杜绝慢请求串页；
 * 5. 搜索定位 / 常用目录 / 历史恢复自动并行展开全部祖先节点，若目标已删除自动回退至最近有效祖先。
 */
class DirectoryBrowserCoordinator(
    private val scope: CoroutineScope,
    private val dataSource: DirectoryBrowserRemoteDataSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pageSize: Int = PAGE_SIZE,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val nodeCacheTtlMs: Long = 120_000L,
    private val maxCachedNodes: Int = 256,
    private val playlistCacheTtlMs: Long = 60_000L,
    private val maxPlaylistCacheEntries: Int = 32,
    private val readPinnedKeys: () -> Set<String> = { emptySet() },
    private val readState: () -> DirectoryBrowserUiState,
    private val writeState: (DirectoryBrowserUiState) -> Unit,
    private val onPersistState: (PersistedDirectoryBrowserState) -> Unit = {}
) {
    companion object {
        const val PAGE_SIZE = 40
    }

    private var treeEpoch: Long = 0L
    private var navigationVersion: Long = 0L
    private var contentVersion: Long = 0L

    private var rootsJob: Job? = null
    private var revealJob: Job? = null
    private var contentJob: Job? = null
    private var prevPageJob: Job? = null
    private var nextPageJob: Job? = null
    private var playlistJob: Job? = null
    private val nodeExpandJobs = HashMap<String, Job>()

    private val nodeRegistry = HashMap<String, DirectoryTreeNode>()

    // 与临时焦点预览严格隔离的「正式确认选中目录」快照：任何设置变更持久化绝不泄露预览目录
    private var confirmedSelectedRef: DirectoryRef? = null
    private var confirmedLastFocusedMediaId: Int? = null
    private var confirmedLastTreeNodeKey: String? = null

    private val childrenCache = object : LinkedHashMap<TreeChildrenCacheKey, CachedTreeChildren>(
        maxCachedNodes, 0.75f, true
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TreeChildrenCacheKey, CachedTreeChildren>?): Boolean {
            return size > maxCachedNodes
        }
    }

    private val videoPlaylistCache = object : LinkedHashMap<VideoPlaylistCacheKey, CachedVideoPlaylist>(
        maxPlaylistCacheEntries, 0.75f, true
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<VideoPlaylistCacheKey, CachedVideoPlaylist>?): Boolean {
            return size > maxPlaylistCacheEntries
        }
    }

    // 正式访问历史栈（仅记录用户正式确认进入的目录，焦点预览不写入）
    private val confirmedNavHistory = ArrayDeque<DirectoryRef>()

    val canPopHistory: Boolean get() = confirmedNavHistory.size > 1

    private fun beginUserNavigation(): Long {
        revealJob?.cancel()
        revealJob = null
        return ++navigationVersion
    }

    private fun isAuthError(t: Throwable): Boolean {
        val code = (t as? retrofit2.HttpException)?.code()
        return code == 401 || code == 403
    }

    private fun authErrorCode(t: Throwable): Int =
        (t as? retrofit2.HttpException)?.code() ?: 403

    private fun evictSourceCache(sourceId: Int?) {
        if (sourceId == null) return
        val prefix = "$sourceId:"
        synchronized(childrenCache) {
            val iter = childrenCache.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().key.nodeKey.startsWith(prefix)) iter.remove()
            }
        }
        synchronized(videoPlaylistCache) {
            val iter = videoPlaylistCache.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().key.sourceId == sourceId) iter.remove()
            }
        }
        val regIter = nodeRegistry.entries.iterator()
        while (regIter.hasNext()) {
            if (regIter.next().key.startsWith(prefix)) regIter.remove()
        }
    }

    fun cancelAll() {
        treeEpoch++
        navigationVersion++
        contentVersion++
        rootsJob?.cancel()
        revealJob?.cancel()
        contentJob?.cancel()
        prevPageJob?.cancel()
        nextPageJob?.cancel()
        playlistJob?.cancel()
        nodeExpandJobs.values.forEach { it.cancel() }
        nodeExpandJobs.clear()
        rootsJob = null
        revealJob = null
        contentJob = null
        prevPageJob = null
        nextPageJob = null
        playlistJob = null
    }

    fun clearAllCaches() {
        synchronized(childrenCache) { childrenCache.clear() }
        synchronized(videoPlaylistCache) { videoPlaylistCache.clear() }
        nodeRegistry.clear()
        confirmedNavHistory.clear()
        confirmedSelectedRef = null
        confirmedLastFocusedMediaId = null
        confirmedLastTreeNodeKey = null
    }

    fun reset(initialState: DirectoryBrowserUiState) {
        cancelAll()
        clearAllCaches()
        writeState(initialState)
    }

    fun refreshPinnedProjection() {
        val cur = readState()
        writeState(cur.copy(visibleTreeRows = rebuildVisibleRows(cur)))
    }

    fun updateFocusMemory(focusedMediaId: Int? = null, focusedTreeKey: String? = null) {
        val cur = readState()
        val next = cur.copy(
            lastFocusedMediaId = focusedMediaId ?: cur.lastFocusedMediaId,
            lastTreeNodeKey = focusedTreeKey ?: cur.lastTreeNodeKey
        )
        if (next != cur) {
            writeState(next)
            if (!next.isPreviewSelection) {
                if (focusedMediaId != null) confirmedLastFocusedMediaId = focusedMediaId
                if (focusedTreeKey != null) confirmedLastTreeNodeKey = focusedTreeKey
                persistCurrentState(next)
            }
        }
    }

    fun clearFallbackNotice() {
        val cur = readState()
        if (cur.fallbackNotice != null) {
            writeState(cur.copy(fallbackNotice = null))
        }
    }

    fun setTreeCollapsed(collapsed: Boolean) {
        val cur = readState()
        if (cur.treeCollapsed == collapsed) return
        val next = cur.copy(treeCollapsed = collapsed)
        writeState(next)
        persistCurrentState(next)
    }

    fun setViewMode(mode: DirectoryContentViewMode) {
        val cur = readState()
        if (cur.viewMode == mode) return
        val next = cur.copy(viewMode = mode)
        writeState(next)
        persistCurrentState(next)
    }

    /**
     * 初始化加载：恢复持久化状态（含已展开节点与上次目录），若目标已删除自动回退至最近有效祖先；
     * 若无持久化记录，动态选择当前筛选下媒体最多的扫描源作为默认主源并自动展开（严禁硬编码 sourceId/名称）。
     */
    fun initialize(
        persisted: PersistedDirectoryBrowserState?,
        forceRefresh: Boolean = false,
        autoSelectDefaultSource: Boolean = true
    ) {
        cancelAll()
        val epoch = treeEpoch
        val expectedNavVersion = navigationVersion
        confirmedSelectedRef = persisted?.toSelectedDirectoryRef()
        confirmedLastFocusedMediaId = persisted?.lastFocusedMediaId
        confirmedLastTreeNodeKey = persisted?.lastTreeNodeKey
        val initialFilter = persisted?.mediaFilter ?: readState().mediaFilter
        val initialSort = persisted?.sortField ?: DirectorySortField.defaultFor(initialFilter)
        val baseState = readState().copy(
            mediaFilter = initialFilter,
            recursive = persisted?.recursive ?: false,
            sortField = initialSort,
            sortDescending = persisted?.sortDescending ?: false,
            viewMode = persisted?.viewMode ?: readState().viewMode,
            treeCollapsed = persisted?.treeCollapsed ?: false,
            lastFocusedMediaId = persisted?.lastFocusedMediaId,
            lastTreeNodeKey = persisted?.lastTreeNodeKey,
            isRootsLoading = true,
            rootsError = null,
            fallbackNotice = null
        )
        writeState(baseState)

        rootsJob = scope.launch {
            try {
                val rootDtos = withContext(ioDispatcher) {
                    dataSource.getDirectory(
                        path = "",
                        sourceId = null,
                        mediaType = initialFilter.apiValue,
                        foldersOnly = true,
                        refresh = if (forceRefresh) true else null
                    ).filter { it.isFolder() }
                }
                if (!isActive || epoch != treeEpoch) return@launch

                val rootNodes = rootDtos.map { DirectoryTreeNode.fromRootDto(it) }
                rootNodes.forEach { nodeRegistry[it.nodeKey] = it }

                val latest = readState()
                val updated = latest.copy(
                    roots = rootNodes,
                    isRootsLoading = false,
                    rootsError = null,
                    visibleTreeRows = rebuildVisibleRows(latest.copy(roots = rootNodes))
                )
                writeState(updated)

                val savedRef = persisted?.toSelectedDirectoryRef()
                if (savedRef != null && rootNodes.isNotEmpty()) {
                    revealAndSelectInternal(
                        targetRef = savedRef,
                        highlightMediaId = persisted.lastFocusedMediaId,
                        extraExpandedKeys = persisted.expandedNodeKeys.toSet(),
                        isFromRestore = true,
                        pushToHistory = true,
                        epoch = epoch,
                        expectedNavVersion = expectedNavVersion
                    )
                } else if (autoSelectDefaultSource && rootNodes.isNotEmpty()) {
                    val defaultRoot = DirectoryTreeHelpers.selectDefaultRootSource(
                        roots = rootNodes,
                        preferredSourceId = null,
                        filter = initialFilter
                    ) ?: return@launch
                    val nextExpanded = if (defaultRoot.hasSubfolders) {
                        updated.expandedNodeKeys + defaultRoot.nodeKey
                    } else {
                        updated.expandedNodeKeys
                    }
                    val withExp = updated.copy(
                        expandedNodeKeys = nextExpanded,
                        lastTreeNodeKey = defaultRoot.nodeKey
                    )
                    writeState(withExp.copy(visibleTreeRows = rebuildVisibleRows(withExp)))
                    // 单次选中并由 fetchContent 同步填充一级子目录缓存与右侧内容，避免重复请求
                    selectDirectoryInternal(
                        ref = defaultRoot.ref,
                        node = defaultRoot,
                        highlightMediaId = null,
                        isPreview = false,
                        pushToHistory = true
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && epoch == treeEpoch) {
                    writeState(
                        readState().copy(
                            isRootsLoading = false,
                            rootsError = "加载目录源失败：${e.message ?: "请检查网络连接"}"
                        )
                    )
                }
            }
        }
    }

    /**
     * 刷新全部目录树（击穿客户端 LRU 缓存与服务端 DirectoryTreeIndexCache）。
     */
    fun refreshAll() {
        val cur = readState()
        val snap = toPersistedState(cur)
        synchronized(childrenCache) { childrenCache.clear() }
        synchronized(videoPlaylistCache) { videoPlaylistCache.clear() }
        initialize(persisted = snap, forceRefresh = true, autoSelectDefaultSource = true)
    }

    /**
     * 切换媒体类型筛选（全部 / 视频 / 音乐）：
     * 显式以 filter.apiValue 重新拉取树计数与当前目录文件列表，保证数量、文件和定位完全一致。
     */
    fun setMediaFilter(newFilter: DirectoryMediaFilter) {
        val cur = readState()
        if (cur.mediaFilter == newFilter) return
        val nextSort = when (newFilter) {
            DirectoryMediaFilter.AUDIO -> if (cur.sortField == DirectorySortField.EPISODE_NATURAL) DirectorySortField.TITLE else cur.sortField
            DirectoryMediaFilter.VIDEO -> if (cur.sortField == DirectorySortField.TITLE) DirectorySortField.EPISODE_NATURAL else cur.sortField
            DirectoryMediaFilter.ALL -> cur.sortField
        }
        val preserved = toPersistedState(cur).copy(
            mediaFilter = newFilter,
            sortField = nextSort
        )
        persistCurrentState(cur.copy(mediaFilter = newFilter, sortField = nextSort))
        initialize(persisted = preserved, forceRefresh = false, autoSelectDefaultSource = true)
    }

    /**
     * 按需懒加载并展开单个目录节点；命中 256 节点 LRU 缓存时瞬间 0ms 展开。
     */
    fun expandNode(nodeKey: String, forceRefresh: Boolean = false) {
        val cur = readState()
        val node = findRegisteredNode(nodeKey, cur) ?: return
        if (!node.hasSubfolders && !forceRefresh) return

        val cacheKey = TreeChildrenCacheKey(cur.mediaFilter, nodeKey)
        val cached = if (!forceRefresh) getValidCachedChildren(cacheKey) else null
        if (cached != null) {
            cached.forEach { nodeRegistry[it.nodeKey] = it }
            val nextExpanded = cur.expandedNodeKeys + nodeKey
            val nextErrors = cur.nodeErrors - nodeKey
            val next = cur.copy(
                expandedNodeKeys = nextExpanded,
                nodeErrors = nextErrors
            )
            writeState(next.copy(visibleTreeRows = rebuildVisibleRows(next)))
            if (!next.isPreviewSelection) persistCurrentState(next)
            return
        }

        // 正在加载同一节点时不重复发起请求
        if (!forceRefresh && nodeExpandJobs[nodeKey]?.isActive == true) {
            if (nodeKey !in cur.expandedNodeKeys) {
                val next = cur.copy(expandedNodeKeys = cur.expandedNodeKeys + nodeKey)
                writeState(next.copy(visibleTreeRows = rebuildVisibleRows(next)))
            }
            return
        }

        val epoch = treeEpoch
        val targetFilter = cur.mediaFilter
        val loadingNext = cur.copy(
            expandedNodeKeys = cur.expandedNodeKeys + nodeKey,
            loadingNodeKeys = cur.loadingNodeKeys + nodeKey,
            nodeErrors = cur.nodeErrors - nodeKey
        )
        writeState(loadingNext.copy(visibleTreeRows = rebuildVisibleRows(loadingNext)))

        nodeExpandJobs[nodeKey]?.cancel()
        nodeExpandJobs[nodeKey] = scope.launch {
            try {
                val childDtos = withContext(ioDispatcher) {
                    dataSource.getDirectory(
                        path = node.ref.normalizedPath,
                        sourceId = node.ref.sourceId,
                        mediaType = targetFilter.apiValue,
                        foldersOnly = true,
                        refresh = if (forceRefresh) true else null
                    ).filter { it.isFolder() }
                }
                if (!isActive || epoch != treeEpoch) return@launch

                val children = childDtos.map { DirectoryTreeNode.fromChildDto(it, node) }
                children.forEach { nodeRegistry[it.nodeKey] = it }
                putCachedChildren(cacheKey, children)

                val latest = readState()
                val done = latest.copy(
                    loadingNodeKeys = latest.loadingNodeKeys - nodeKey,
                    nodeErrors = latest.nodeErrors - nodeKey
                )
                writeState(done.copy(visibleTreeRows = rebuildVisibleRows(done)))
                if (!done.isPreviewSelection) persistCurrentState(done)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && epoch == treeEpoch) {
                    val errMsg = if (isAuthError(e)) {
                        evictSourceCache(node.ref.sourceId)
                        "无权访问该目录（HTTP ${authErrorCode(e)}）"
                    } else {
                        e.message ?: "加载失败"
                    }
                    val latest = readState()
                    val failed = latest.copy(
                        loadingNodeKeys = latest.loadingNodeKeys - nodeKey,
                        nodeErrors = latest.nodeErrors + (nodeKey to errMsg)
                    )
                    writeState(failed.copy(visibleTreeRows = rebuildVisibleRows(failed)))
                }
            } finally {
                nodeExpandJobs.remove(nodeKey)
            }
        }
    }

    fun collapseNode(nodeKey: String) {
        val cur = readState()
        if (nodeKey !in cur.expandedNodeKeys) return
        val next = cur.copy(
            expandedNodeKeys = cur.expandedNodeKeys - nodeKey,
            loadingNodeKeys = cur.loadingNodeKeys - nodeKey
        )
        writeState(next.copy(visibleTreeRows = rebuildVisibleRows(next)))
        if (!next.isPreviewSelection) persistCurrentState(next)
    }

    fun toggleNodeExpanded(nodeKey: String) {
        val cur = readState()
        if (nodeKey in cur.expandedNodeKeys) {
            collapseNode(nodeKey)
        } else {
            expandNode(nodeKey)
        }
    }

    /**
     * TV 遥控器焦点防抖预览（280ms 后触发）：
     * 严格遵守复核约束：不提前拉取完整视频选集、不建音频队列、不覆写正式访问历史与持久化状态。
     */
    fun previewDirectory(node: DirectoryTreeNode) {
        val cur = readState()
        if (cur.selectedNodeKey == node.nodeKey && !cur.isContentLoading && cur.contentError == null) {
            return
        }
        beginUserNavigation()
        nodeRegistry[node.nodeKey] = node
        selectDirectoryInternal(
            ref = node.ref,
            node = node,
            highlightMediaId = null,
            isPreview = true,
            pushToHistory = false
        )
    }

    /**
     * 正式确认选中某目录（确认键 / 右键入内容 / 点子目录 / 点面包屑）：
     * 记入正式导航历史、按需预取视频完整选集并持久化状态；同时立即取消任何在途深层定位任务，确保最后一次操作优先。
     */
    fun selectDirectory(
        ref: DirectoryRef,
        highlightMediaId: Int? = null,
        pushToHistory: Boolean = true,
        alsoExpandInTree: Boolean = false
    ) {
        beginUserNavigation()
        val enriched = enrichSourceName(ref)
        val node = findRegisteredNode(enriched.stableKey, readState())
        if (alsoExpandInTree && node != null && node.hasSubfolders) {
            expandNode(node.nodeKey)
        }
        selectDirectoryInternal(
            ref = enriched,
            node = node,
            highlightMediaId = highlightMediaId,
            isPreview = false,
            pushToHistory = pushToHistory
        )
    }

    /**
     * 进入右侧子文件夹（同时在左侧目录树自动展开父节点并高亮该子目录）。
     */
    fun openChildFolder(childNode: DirectoryTreeNode) {
        beginUserNavigation()
        nodeRegistry[childNode.nodeKey] = childNode
        val cur = readState()
        val parentKey = cur.selectedNodeKey
        if (parentKey != null && parentKey !in cur.expandedNodeKeys) {
            expandNode(parentKey)
        }
        selectDirectoryInternal(
            ref = childNode.ref,
            node = childNode,
            highlightMediaId = null,
            isPreview = false,
            pushToHistory = true
        )
        val after = readState()
        writeState(
            after.copy(
                treeScrollToNodeKey = childNode.nodeKey,
                treeScrollEventId = after.treeScrollEventId + 1,
                lastTreeNodeKey = childNode.nodeKey
            )
        )
    }

    /**
     * 从全局搜索 / 常用目录 / 继续观看 / 未来影视详情页直达任意深层目录：
     * 并行补齐全部祖先层、自动展开整条路径、高亮定位目标媒体；若目标已删除自动回退最近有效祖先。
     */
    fun revealAndSelectDirectory(request: DirectoryLocateRequest) {
        val cur = readState()
        val targetFilter = request.mediaFilter ?: cur.mediaFilter
        val filterChanged = targetFilter != cur.mediaFilter
        if (filterChanged || cur.roots.isEmpty()) {
            cancelAll()
            val epoch = treeEpoch
            val expectedNavVersion = navigationVersion
            val nextSort = if (filterChanged) DirectorySortField.defaultFor(targetFilter) else cur.sortField
            val nextRecursive = request.initialRecursive ?: cur.recursive
            writeState(
                cur.copy(
                    mediaFilter = targetFilter,
                    sortField = nextSort,
                    recursive = nextRecursive,
                    isRootsLoading = true,
                    rootsError = null,
                    fallbackNotice = null
                )
            )
            rootsJob = scope.launch {
                try {
                    val rootDtos = withContext(ioDispatcher) {
                        dataSource.getDirectory(
                            path = "",
                            sourceId = null,
                            mediaType = targetFilter.apiValue,
                            foldersOnly = true
                        ).filter { it.isFolder() }
                    }
                    if (!isActive || epoch != treeEpoch || expectedNavVersion != navigationVersion) return@launch
                    val rootNodes = rootDtos.map { DirectoryTreeNode.fromRootDto(it) }
                    rootNodes.forEach { nodeRegistry[it.nodeKey] = it }
                    val updated = readState().copy(roots = rootNodes, isRootsLoading = false, rootsError = null)
                    writeState(updated.copy(visibleTreeRows = rebuildVisibleRows(updated)))

                    revealAndSelectInternal(
                        targetRef = request.targetRef,
                        highlightMediaId = request.highlightMediaId,
                        extraExpandedKeys = emptySet(),
                        isFromRestore = false,
                        pushToHistory = true,
                        epoch = epoch,
                        expectedNavVersion = expectedNavVersion
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isActive && epoch == treeEpoch && expectedNavVersion == navigationVersion) {
                        writeState(
                            readState().copy(
                                isRootsLoading = false,
                                rootsError = "定位目录失败：${e.message ?: "请检查网络"}"
                            )
                        )
                    }
                }
            }
        } else {
            val epoch = treeEpoch
            val expectedNavVersion = beginUserNavigation()
            val reqRecursive = request.initialRecursive
            if (reqRecursive != null && reqRecursive != cur.recursive) {
                writeState(cur.copy(recursive = reqRecursive))
            }
            revealJob = scope.launch {
                revealAndSelectInternal(
                    targetRef = request.targetRef,
                    highlightMediaId = request.highlightMediaId,
                    extraExpandedKeys = emptySet(),
                    isFromRestore = false,
                    pushToHistory = true,
                    epoch = epoch,
                    expectedNavVersion = expectedNavVersion
                )
            }
        }
    }

    /**
     * 手机端导航返回：按正式访问历史退回上一目录；返回 true 表示已消费。
     */
    fun popHistory(): Boolean {
        if (confirmedNavHistory.size <= 1) return false
        confirmedNavHistory.removeLast()
        val prev = confirmedNavHistory.lastOrNull() ?: return false
        selectDirectory(prev, highlightMediaId = null, pushToHistory = false)
        return true
    }

    fun navigateToRootOverview() {
        beginUserNavigation()
        cancelContentQueries()
        confirmedNavHistory.clear()
        confirmedSelectedRef = null
        val cur = readState()
        val next = cur.copy(
            selectedRef = null,
            selectedNode = null,
            isPreviewSelection = false,
            contentSubfolders = emptyList(),
            contentItems = emptyList(),
            videoFullPlaylist = emptyList(),
            totalItems = 0,
            isContentLoading = false,
            contentError = null,
            searchActive = false,
            inDirSearch = ""
        )
        writeState(next.copy(visibleTreeRows = rebuildVisibleRows(next)))
    }

    fun navigateUpOneLevel(): Boolean {
        val cur = readState()
        val ref = cur.selectedRef ?: return false
        val norm = ref.normalizedPath
        if (norm.isEmpty()) return false
        val parentPath = norm.substringBeforeLast('/', "")
        val parentRef = DirectoryRef(
            sourceId = ref.sourceId,
            path = parentPath,
            displayName = if (parentPath.isEmpty()) {
                ref.sourceName ?: "扫描源 #${ref.sourceId ?: 0}"
            } else {
                DirectoryRef.leafNameOf(parentPath)
            },
            parentPath = parentPath.substringBeforeLast('/', "").ifEmpty { null },
            sourceName = ref.sourceName
        )
        selectDirectory(parentRef, pushToHistory = true)
        val after = readState()
        writeState(
            after.copy(
                treeScrollToNodeKey = parentRef.stableKey,
                treeScrollEventId = after.treeScrollEventId + 1,
                lastTreeNodeKey = parentRef.stableKey
            )
        )
        return true
    }

    fun toggleRecursive(recursive: Boolean) {
        val cur = readState()
        if (cur.recursive == recursive) return
        val next = cur.copy(
            recursive = recursive,
            videoFullPlaylist = emptyList(),
            highlightMediaId = null,
            scrollToTopEventId = cur.scrollToTopEventId + 1
        )
        writeState(next)
        persistCurrentState(next)
        val ref = next.selectedRef ?: return
        fetchContent(next, ref, targetPage = 1, locateMediaId = null, loadFullVideoPlaylist = !next.isPreviewSelection)
    }

    fun setSort(field: DirectorySortField, descending: Boolean) {
        val cur = readState()
        if (cur.sortField == field && cur.sortDescending == descending) return
        val next = cur.copy(
            sortField = field,
            sortDescending = descending,
            videoFullPlaylist = emptyList(),
            highlightMediaId = null,
            scrollToTopEventId = cur.scrollToTopEventId + 1
        )
        writeState(next)
        persistCurrentState(next)
        val ref = next.selectedRef ?: return
        fetchContent(next, ref, targetPage = 1, locateMediaId = null, loadFullVideoPlaylist = !next.isPreviewSelection)
    }

    fun toggleSortDirection() {
        val cur = readState()
        setSort(cur.sortField, !cur.sortDescending)
    }

    fun setSearchActive(active: Boolean) {
        val cur = readState()
        if (!active) {
            val hadQuery = cur.inDirSearch.isNotEmpty()
            val next = cur.copy(searchActive = false, inDirSearch = "")
            writeState(next)
            if (hadQuery) {
                next.selectedRef?.let { ref ->
                    fetchContent(next, ref, targetPage = 1, locateMediaId = null, loadFullVideoPlaylist = !next.isPreviewSelection)
                }
            }
        } else {
            writeState(cur.copy(searchActive = true))
        }
    }

    fun applyInDirectorySearch(query: String) {
        val cur = readState()
        val next = cur.copy(
            inDirSearch = query,
            highlightMediaId = null,
            scrollToTopEventId = cur.scrollToTopEventId + 1
        )
        writeState(next)
        val ref = next.selectedRef ?: return
        fetchContent(
            state = next,
            ref = ref,
            targetPage = 1,
            locateMediaId = null,
            loadFullVideoPlaylist = query.trim().isEmpty() && !next.isPreviewSelection
        )
    }

    fun reloadCurrentDirectory(forceRefresh: Boolean = true) {
        val cur = readState()
        val ref = cur.selectedRef ?: return
        if (forceRefresh) {
            synchronized(childrenCache) {
                childrenCache.remove(TreeChildrenCacheKey(cur.mediaFilter, ref.stableKey))
            }
        }
        fetchContent(
            state = cur,
            ref = ref,
            targetPage = 1,
            locateMediaId = null,
            loadFullVideoPlaylist = !cur.isPreviewSelection,
            forceRefresh = forceRefresh
        )
    }

    fun loadPreviousPage() {
        val cur = readState()
        val ref = cur.selectedRef ?: return
        if (cur.isContentLoading || cur.isLoadingPrev || !cur.hasPrevPage) return
        val expectedVer = contentVersion
        val prevPage = cur.loadedStartPage - 1
        writeState(cur.copy(isLoadingPrev = true, contentError = null))

        prevPageJob?.cancel()
        prevPageJob = scope.launch {
            try {
                val query = cur.inDirSearch.trim().ifEmpty { null }
                val effRec = cur.recursive || query != null
                val res = withContext(ioDispatcher) {
                    dataSource.getMediaFiles(
                        page = prevPage,
                        pageSize = pageSize,
                        search = query,
                        mediaType = cur.mediaFilter.apiValue,
                        sourceId = ref.sourceId,
                        path = ref.normalizedPath,
                        recursive = effRec,
                        sortBy = cur.sortField.apiSortBy(effRec),
                        sortDirection = if (cur.sortDescending) "desc" else "asc",
                        locateMediaId = null
                    )
                }
                val latest = readState()
                if (isActive && expectedVer == contentVersion && latest.selectedNodeKey == ref.stableKey) {
                    val seen = latest.contentItems.mapTo(HashSet()) { it.id }
                    val prepended = res.files.filter { it.id !in seen }
                    writeState(
                        latest.copy(
                            contentItems = prepended + latest.contentItems,
                            loadedStartPage = prevPage,
                            totalItems = res.total,
                            isLoadingPrev = false,
                            contentError = null
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val latest = readState()
                if (isActive && expectedVer == contentVersion && latest.selectedNodeKey == ref.stableKey) {
                    writeState(
                        latest.copy(
                            isLoadingPrev = false,
                            contentError = "加载上一页失败：${e.message ?: "网络异常"}"
                        )
                    )
                }
            }
        }
    }

    fun loadNextPage() {
        val cur = readState()
        val ref = cur.selectedRef ?: return
        if (cur.isContentLoading || cur.isLoadingNext || !cur.hasNextPage) return
        val expectedVer = contentVersion
        val nextPage = cur.loadedEndPage + 1
        writeState(cur.copy(isLoadingNext = true, contentError = null))

        nextPageJob?.cancel()
        nextPageJob = scope.launch {
            try {
                val query = cur.inDirSearch.trim().ifEmpty { null }
                val effRec = cur.recursive || query != null
                val res = withContext(ioDispatcher) {
                    dataSource.getMediaFiles(
                        page = nextPage,
                        pageSize = pageSize,
                        search = query,
                        mediaType = cur.mediaFilter.apiValue,
                        sourceId = ref.sourceId,
                        path = ref.normalizedPath,
                        recursive = effRec,
                        sortBy = cur.sortField.apiSortBy(effRec),
                        sortDirection = if (cur.sortDescending) "desc" else "asc",
                        locateMediaId = null
                    )
                }
                val latest = readState()
                if (isActive && expectedVer == contentVersion && latest.selectedNodeKey == ref.stableKey) {
                    val seen = latest.contentItems.mapTo(HashSet()) { it.id }
                    val appended = res.files.filter { it.id !in seen }
                    writeState(
                        latest.copy(
                            contentItems = latest.contentItems + appended,
                            loadedEndPage = nextPage,
                            totalItems = res.total,
                            isLoadingNext = false,
                            contentError = null
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val latest = readState()
                if (isActive && expectedVer == contentVersion && latest.selectedNodeKey == ref.stableKey) {
                    writeState(
                        latest.copy(
                            isLoadingNext = false,
                            contentError = "加载下一页失败：${e.message ?: "网络异常"}"
                        )
                    )
                }
            }
        }
    }

    /**
     * 拉取当前目录完整视频选集（供点击「▶ 播放视频 N」按钮按需触发，支持预览态点击时即刻拉取）。
     */
    suspend fun getOrFetchVideoPlaylist(
        ref: DirectoryRef,
        recursive: Boolean,
        sortDescending: Boolean,
        sortField: DirectorySortField = DirectorySortField.EPISODE_NATURAL,
        forceRefresh: Boolean = false
    ): List<MediaFileDto> {
        val sortBy = sortField.apiSortBy(recursive)
        val sortDir = if (sortDescending) "desc" else "asc"
        val key = VideoPlaylistCacheKey(
            sourceId = ref.sourceId,
            normalizedPath = ref.normalizedPath,
            recursive = recursive,
            sortBy = sortBy,
            sortDirection = sortDir
        )
        val now = clock()
        if (!forceRefresh) {
            synchronized(videoPlaylistCache) {
                val cached = videoPlaylistCache[key]
                if (cached != null && now - cached.cachedAtMs <= playlistCacheTtlMs) {
                    return cached.items
                }
            }
        }
        val res = withContext(ioDispatcher) {
            dataSource.getDirectoryPlaylist(
                sourceId = ref.sourceId,
                path = ref.normalizedPath,
                recursive = recursive,
                mediaType = "video",
                sortBy = sortBy,
                sortDirection = sortDir
            )
        }
        synchronized(videoPlaylistCache) {
            videoPlaylistCache[key] = CachedVideoPlaylist(res.items, clock())
        }
        return res.items
    }

    // ==================== 内部实现 ====================

    private suspend fun revealAndSelectInternal(
        targetRef: DirectoryRef,
        highlightMediaId: Int?,
        extraExpandedKeys: Set<String>,
        isFromRestore: Boolean,
        pushToHistory: Boolean,
        epoch: Long,
        expectedNavVersion: Long
    ) {
        if (epoch != treeEpoch || expectedNavVersion != navigationVersion) return
        val cur = readState()
        val roots = cur.roots
        if (roots.isEmpty()) return
        val filter = cur.mediaFilter

        val matchedRoot = roots.firstOrNull { it.ref.sourceId == targetRef.sourceId }
        if (matchedRoot == null) {
            val fallback = DirectoryTreeHelpers.selectDefaultRootSource(roots, filter = filter) ?: return
            val notice = if (isFromRestore) {
                "上次访问的扫描源已不可用，已切换至「${fallback.ref.displayName}」"
            } else {
                "目标扫描源当前不可用，已切换至「${fallback.ref.displayName}」"
            }
            val next = cur.copy(
                expandedNodeKeys = (cur.expandedNodeKeys + fallback.nodeKey),
                fallbackNotice = notice,
                treeScrollToNodeKey = fallback.nodeKey,
                treeScrollEventId = cur.treeScrollEventId + 1,
                lastTreeNodeKey = fallback.nodeKey
            )
            writeState(next.copy(visibleTreeRows = rebuildVisibleRows(next)))
            selectDirectoryInternal(fallback.ref, fallback, null, isPreview = false, pushToHistory = pushToHistory)
            return
        }

        val enrichedTarget = targetRef.copy(sourceName = matchedRoot.ref.sourceName ?: matchedRoot.ref.displayName)
        val chain = DirectoryTreeHelpers.buildAncestorChain(enrichedTarget)

        // 并行拉取缺失缓存的祖先层直属子目录，并严格区分：成功空列表 vs 网络异常 vs 401/403 权限失效
        val parentPathsToFetch = chain.dropLast(1).map { it.normalizedPath }
        val fetchResults = HashMap<String, AncestorFetchResult>()
        val pairs = coroutineScope {
            parentPathsToFetch.map { parentPath ->
                async(ioDispatcher) {
                    val key = TreeChildrenCacheKey(filter, "${matchedRoot.ref.sourceId}:${parentPath.lowercase()}")
                    val cached = getValidCachedChildren(key)
                    if (cached != null) {
                        parentPath.lowercase() to AncestorFetchResult.Cached
                    } else {
                        val outcome = try {
                            val dtos = dataSource.getDirectory(
                                path = parentPath,
                                sourceId = matchedRoot.ref.sourceId,
                                mediaType = filter.apiValue,
                                foldersOnly = true
                            ).filter { it.isFolder() }
                            AncestorFetchResult.Success(dtos)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (isAuthError(e)) {
                                AncestorFetchResult.AuthDenied(authErrorCode(e), e.message ?: "无权限")
                            } else {
                                AncestorFetchResult.NetworkFailure(e.message ?: "网络异常")
                            }
                        }
                        parentPath.lowercase() to outcome
                    }
                }
            }.awaitAll()
        }

        // 严格竞态守卫：若等待期间用户已主动切换至其他目录，立刻放弃本次定位，绝不覆盖用户操作
        if (epoch != treeEpoch || expectedNavVersion != navigationVersion) return
        for ((k, v) in pairs) {
            fetchResults[k] = v
        }

        // 1) 权限失效（401/403）：清理该扫描源目录缓存并提示，绝不误报目录已删除
        val authFailure = fetchResults.values.filterIsInstance<AncestorFetchResult.AuthDenied>().firstOrNull()
        if (authFailure != null) {
            evictSourceCache(matchedRoot.ref.sourceId)
            val latest = readState()
            val cleaned = latest.copy(
                isContentLoading = false,
                contentError = "无权访问该扫描源目录（HTTP ${authFailure.code}），已清除本地目录缓存",
                fallbackNotice = null
            )
            writeState(cleaned.copy(visibleTreeRows = rebuildVisibleRows(cleaned)))
            return
        }

        // 2) 网络异常：绝不可误判为目录删除！保留当前目录位置与内容，只提示网络错误供重试
        val netFailure = fetchResults.values.filterIsInstance<AncestorFetchResult.NetworkFailure>().firstOrNull()
        if (netFailure != null) {
            val latest = readState()
            val msg = "定位目录「${enrichedTarget.displayName}」失败（网络异常，已保留当前位置）：${netFailure.message}"
            writeState(
                if (latest.selectedRef == null) {
                    latest.copy(isRootsLoading = false, rootsError = msg, fallbackNotice = null)
                } else {
                    latest.copy(isContentLoading = false, contentError = msg, fallbackNotice = null)
                }
            )
            return
        }

        // 3) 所有必需祖先均明确查询成功或命中缓存：若目标确实不在服务端返回子目录中，才安全回退至最近有效祖先
        val expanded = LinkedHashSet<String>()
        expanded.addAll(cur.expandedNodeKeys)
        expanded.addAll(extraExpandedKeys)

        var deepestValid: DirectoryTreeNode = matchedRoot
        var fellBackFromDeleted = false

        for (i in 0 until chain.size - 1) {
            val parentNode = deepestValid
            val parentLower = parentNode.ref.normalizedPath.lowercase()
            val cacheKey = TreeChildrenCacheKey(filter, parentNode.nodeKey)

            val children: List<DirectoryTreeNode> = getValidCachedChildren(cacheKey) ?: run {
                val res = fetchResults[parentLower] as? AncestorFetchResult.Success
                if (res != null) {
                    val built = res.dtos.map { DirectoryTreeNode.fromChildDto(it, parentNode) }
                    built.forEach { nodeRegistry[it.nodeKey] = it }
                    putCachedChildren(cacheKey, built)
                    built
                } else {
                    emptyList()
                }
            }

            expanded.add(parentNode.nodeKey)

            val desiredChildKey = chain[i + 1].stableKey
            val foundChild = children.firstOrNull { it.nodeKey == desiredChildKey }
            if (foundChild != null) {
                deepestValid = foundChild
            } else {
                fellBackFromDeleted = true
                break
            }
        }

        val notice = if (fellBackFromDeleted) {
            "目录「${enrichedTarget.displayName}」已不存在或当前筛选下无内容，已回退至「${deepestValid.ref.displayName}」"
        } else null

        // 若最终命中的是根节点且未展开，加入展开集由下方 fetchContent 单次加载并同步到树
        if (deepestValid.isSourceRoot && deepestValid.hasSubfolders) {
            expanded.add(deepestValid.nodeKey)
        }

        val latest = readState()
        val withTree = latest.copy(
            expandedNodeKeys = expanded,
            fallbackNotice = notice,
            treeScrollToNodeKey = deepestValid.nodeKey,
            treeScrollEventId = latest.treeScrollEventId + 1,
            lastTreeNodeKey = deepestValid.nodeKey
        )
        writeState(withTree.copy(visibleTreeRows = rebuildVisibleRows(withTree)))

        selectDirectoryInternal(
            ref = deepestValid.ref,
            node = deepestValid,
            highlightMediaId = if (fellBackFromDeleted) null else highlightMediaId,
            isPreview = false,
            pushToHistory = pushToHistory
        )
    }

    private fun selectDirectoryInternal(
        ref: DirectoryRef,
        node: DirectoryTreeNode?,
        highlightMediaId: Int?,
        isPreview: Boolean,
        pushToHistory: Boolean
    ) {
        if (!isPreview) {
            confirmedSelectedRef = ref
            confirmedLastTreeNodeKey = ref.stableKey
            if (highlightMediaId != null) {
                confirmedLastFocusedMediaId = highlightMediaId
            }
            if (pushToHistory) {
                val last = confirmedNavHistory.lastOrNull()
                if (last == null || last.stableKey != ref.stableKey) {
                    confirmedNavHistory.addLast(ref)
                    while (confirmedNavHistory.size > 32) {
                        confirmedNavHistory.removeFirst()
                    }
                }
            }
        }

        val cur = readState()
        val resolvedNode = node ?: findRegisteredNode(ref.stableKey, cur)
        val sameDir = cur.selectedNodeKey == ref.stableKey
        val next = cur.copy(
            selectedRef = ref,
            selectedNode = resolvedNode,
            isPreviewSelection = isPreview,
            searchActive = if (sameDir) cur.searchActive else false,
            inDirSearch = if (sameDir) cur.inDirSearch else "",
            // P1 边界守卫：跨目录切换时立即清空上一目录的子目录与媒体列表，杜绝弱网失败后残留旧目录内容
            contentSubfolders = if (sameDir) cur.contentSubfolders else emptyList(),
            contentItems = if (sameDir) cur.contentItems else emptyList(),
            totalItems = if (sameDir) cur.totalItems else 0,
            loadedStartPage = if (sameDir) cur.loadedStartPage else 1,
            loadedEndPage = if (sameDir) cur.loadedEndPage else 1,
            contentError = null,
            highlightMediaId = highlightMediaId,
            locatedIndex = null,
            videoFullPlaylist = if (sameDir && !isPreview) cur.videoFullPlaylist else emptyList(),
            lastTreeNodeKey = ref.stableKey
        )
        val withRows = next.copy(visibleTreeRows = rebuildVisibleRows(next))
        writeState(withRows)

        if (!isPreview) {
            persistCurrentState(withRows)
        }

        fetchContent(
            state = withRows,
            ref = ref,
            targetPage = 1,
            locateMediaId = highlightMediaId,
            loadFullVideoPlaylist = !isPreview && withRows.inDirSearch.isBlank()
        )
    }

    private fun cancelContentQueries() {
        contentVersion++
        contentJob?.cancel()
        prevPageJob?.cancel()
        nextPageJob?.cancel()
        playlistJob?.cancel()
    }

    private fun fetchContent(
        state: DirectoryBrowserUiState,
        ref: DirectoryRef,
        targetPage: Int,
        locateMediaId: Int?,
        loadFullVideoPlaylist: Boolean,
        forceRefresh: Boolean = false
    ) {
        cancelContentQueries()
        val version = contentVersion
        val filter = state.mediaFilter
        val query = state.inDirSearch.trim().ifEmpty { null }
        val effRecursive = state.recursive || query != null
        val sortBy = state.sortField.apiSortBy(effRecursive)
        val sortDir = if (state.sortDescending) "desc" else "asc"
        val parentNode = state.selectedNode ?: findRegisteredNode(ref.stableKey, state)

        writeState(
            state.copy(
                isContentLoading = true,
                isLoadingPrev = false,
                isLoadingNext = false,
                contentError = null
            )
        )

        contentJob = scope.launch {
            try {
                val cacheKey = TreeChildrenCacheKey(filter, ref.stableKey)
                val cachedFolders = if (!forceRefresh && query == null) getValidCachedChildren(cacheKey) else null

                val (folders, filesRes) = coroutineScope {
                    val foldersDeferred = async(ioDispatcher) {
                        when {
                            query != null -> emptyList()
                            cachedFolders != null -> cachedFolders
                            else -> {
                                val dtos = dataSource.getDirectory(
                                    path = ref.normalizedPath,
                                    sourceId = ref.sourceId,
                                    mediaType = filter.apiValue,
                                    foldersOnly = true,
                                    refresh = if (forceRefresh) true else null
                                ).filter { it.isFolder() }
                                val syntheticParent = parentNode ?: DirectoryTreeNode(
                                    ref = ref,
                                    depth = if (ref.normalizedPath.isEmpty()) 0 else ref.normalizedPath.count { it == '/' } + 1,
                                    isSourceRoot = ref.normalizedPath.isEmpty(),
                                    totalCount = 0,
                                    videoCount = 0,
                                    audioCount = 0,
                                    directFileCount = 0,
                                    directVideoCount = 0,
                                    directAudioCount = 0,
                                    subfolderCount = dtos.size,
                                    hasSubfolders = dtos.isNotEmpty()
                                )
                                val built = dtos.map { DirectoryTreeNode.fromChildDto(it, syntheticParent) }
                                built.forEach { nodeRegistry[it.nodeKey] = it }
                                putCachedChildren(cacheKey, built)
                                built
                            }
                        }
                    }
                    val filesDeferred = async(ioDispatcher) {
                        dataSource.getMediaFiles(
                            page = targetPage,
                            pageSize = pageSize,
                            search = query,
                            mediaType = filter.apiValue,
                            sourceId = ref.sourceId,
                            path = ref.normalizedPath,
                            recursive = effRecursive,
                            sortBy = sortBy,
                            sortDirection = sortDir,
                            locateMediaId = locateMediaId
                        )
                    }
                    foldersDeferred.await() to filesDeferred.await()
                }

                val latest = readState()
                if (isActive && version == contentVersion && latest.selectedNodeKey == ref.stableKey) {
                    val updated = latest.copy(
                        contentSubfolders = folders,
                        contentItems = filesRes.files,
                        totalItems = filesRes.total,
                        loadedStartPage = filesRes.page,
                        loadedEndPage = filesRes.page,
                        locatedIndex = filesRes.locatedIndex,
                        isContentLoading = false,
                        contentError = null
                    )
                    writeState(updated.copy(visibleTreeRows = rebuildVisibleRows(updated)))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val latest = readState()
                if (isActive && version == contentVersion && latest.selectedNodeKey == ref.stableKey) {
                    val errMsg = if (isAuthError(e)) {
                        evictSourceCache(ref.sourceId)
                        "无权访问该目录（HTTP ${authErrorCode(e)}），已清除本地目录缓存"
                    } else {
                        "加载目录内容失败：${e.message ?: "请检查网络连接"}"
                    }
                    val updated = latest.copy(
                        isContentLoading = false,
                        contentError = errMsg
                    )
                    writeState(updated.copy(visibleTreeRows = rebuildVisibleRows(updated)))
                }
            }
        }

        // 严格约束：仅正式选中态（非焦点预览）且允许视频时按需拉取完整视频选集，绝不用于音频目录！
        val mayHaveVideos = filter != DirectoryMediaFilter.AUDIO &&
            (parentNode == null || (if (state.recursive) parentNode.videoCount else parentNode.directVideoCount) > 0 || (parentNode.videoCount == 0 && parentNode.audioCount == 0))
        if (loadFullVideoPlaylist && query == null && mayHaveVideos) {
            playlistJob = scope.launch {
                runCatching {
                    val items = getOrFetchVideoPlaylist(
                        ref = ref,
                        recursive = state.recursive,
                        sortDescending = state.sortDescending,
                        sortField = state.sortField,
                        forceRefresh = forceRefresh
                    )
                    val latest = readState()
                    if (isActive && version == contentVersion && latest.selectedNodeKey == ref.stableKey && !latest.isPreviewSelection) {
                        writeState(latest.copy(videoFullPlaylist = items))
                    }
                }
            }
        }
    }

    private fun getValidCachedChildren(key: TreeChildrenCacheKey): List<DirectoryTreeNode>? {
        val now = clock()
        synchronized(childrenCache) {
            val entry = childrenCache[key] ?: return null
            if (now - entry.cachedAtMs <= nodeCacheTtlMs) {
                return entry.children
            }
            childrenCache.remove(key)
            return null
        }
    }

    private fun putCachedChildren(key: TreeChildrenCacheKey, children: List<DirectoryTreeNode>) {
        synchronized(childrenCache) {
            childrenCache[key] = CachedTreeChildren(children, clock())
        }
    }

    private fun findRegisteredNode(nodeKey: String, state: DirectoryBrowserUiState): DirectoryTreeNode? {
        return nodeRegistry[nodeKey]
            ?: state.roots.firstOrNull { it.nodeKey == nodeKey }
            ?: state.contentSubfolders.firstOrNull { it.nodeKey == nodeKey }
    }

    private fun enrichSourceName(ref: DirectoryRef): DirectoryRef {
        if (!ref.sourceName.isNullOrBlank()) return ref
        val name = ref.sourceId?.let { id ->
            readState().roots.firstOrNull { it.ref.sourceId == id }?.ref?.displayName
        }
        return if (!name.isNullOrBlank()) ref.copy(sourceName = name) else ref
    }

    private fun rebuildVisibleRows(state: DirectoryBrowserUiState): List<VisibleTreeRow> {
        val map = HashMap<String, List<DirectoryTreeNode>>()
        val now = clock()
        synchronized(childrenCache) {
            for ((k, v) in childrenCache) {
                if (k.filter == state.mediaFilter && now - v.cachedAtMs <= nodeCacheTtlMs) {
                    map[k.nodeKey] = v.children
                }
            }
        }
        return DirectoryTreeHelpers.buildVisibleTreeRows(
            roots = state.roots,
            childrenByParentKey = map,
            expandedNodeKeys = state.expandedNodeKeys,
            selectedNodeKey = state.selectedNodeKey,
            loadingNodeKeys = state.loadingNodeKeys,
            nodeErrors = state.nodeErrors,
            pinnedNodeKeys = readPinnedKeys()
        )
    }

    private fun toPersistedState(state: DirectoryBrowserUiState): PersistedDirectoryBrowserState {
        // 严格约束：预览目录绝不经由设置切换（折叠树/视图模式/排序/递归等）间接持久化
        val persistedRef = if (state.isPreviewSelection) {
            confirmedSelectedRef
        } else {
            state.selectedRef ?: confirmedSelectedRef
        }
        val persistedFocusedId = if (state.isPreviewSelection) {
            confirmedLastFocusedMediaId
        } else {
            state.lastFocusedMediaId ?: confirmedLastFocusedMediaId
        }
        val persistedTreeKey = if (state.isPreviewSelection) {
            confirmedLastTreeNodeKey ?: persistedRef?.stableKey
        } else {
            state.lastTreeNodeKey ?: persistedRef?.stableKey
        }
        return PersistedDirectoryBrowserState(
            selectedSourceId = persistedRef?.sourceId,
            selectedPath = persistedRef?.normalizedPath,
            selectedDisplayName = persistedRef?.displayName,
            selectedSourceName = persistedRef?.sourceName,
            expandedNodeKeys = state.expandedNodeKeys.toList(),
            mediaFilter = state.mediaFilter,
            recursive = state.recursive,
            sortField = state.sortField,
            sortDescending = state.sortDescending,
            viewMode = state.viewMode,
            treeCollapsed = state.treeCollapsed,
            lastFocusedMediaId = persistedFocusedId,
            lastTreeNodeKey = persistedTreeKey
        )
    }

    private fun persistCurrentState(state: DirectoryBrowserUiState) {
        onPersistState(toPersistedState(state))
    }
}
