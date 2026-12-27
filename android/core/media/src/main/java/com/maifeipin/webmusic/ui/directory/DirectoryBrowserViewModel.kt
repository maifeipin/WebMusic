package com.maifeipin.webmusic.ui.directory

import android.app.Application
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.maifeipin.webmusic.core.directory.DirectoryBrowserStateStore
import com.maifeipin.webmusic.core.directory.PersistedDirectoryBrowserState
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.player.PinnedVideoDirectory
import com.maifeipin.webmusic.core.player.VideoPinnedDirectoryRepository
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 单个隔离浏览上下文（Scope）：
 * 例如 TV 主目录 ("tv_main")、手机视频目录 ("mobile_video")、手机音乐目录 ("mobile_music")，
 * 彼此拥有完全独立的树展开态、当前目录、筛选、排序、搜索词与持久化存储键，来回切换绝不串目录。
 */
@Stable
class DirectoryBrowserSession(
    val scopeId: String,
    val defaultFilter: DirectoryMediaFilter,
    val defaultViewMode: DirectoryContentViewMode,
    private val autoSelectDefaultSource: Boolean,
    private val scope: CoroutineScope,
    private val stateStore: DirectoryBrowserStateStore,
    private val tokenManagerProvider: () -> TokenManager?,
    private val readPinnedKeys: () -> Set<String>,
    private val dataSource: DirectoryBrowserRemoteDataSource = RetrofitDirectoryBrowserDataSource(tokenManagerProvider),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    var uiState by mutableStateOf(
        DirectoryBrowserUiState(
            mediaFilter = defaultFilter,
            sortField = DirectorySortField.defaultFor(defaultFilter),
            viewMode = defaultViewMode
        )
    )
        private set

    var hasInitializedForSession by mutableStateOf(false)
        private set

    private var searchDebounceJob: Job? = null
    private var previewDebounceJob: Job? = null

    val coordinator = DirectoryBrowserCoordinator(
        scope = scope,
        dataSource = dataSource,
        ioDispatcher = ioDispatcher,
        readPinnedKeys = readPinnedKeys,
        readState = { uiState },
        writeState = { uiState = it },
        onPersistState = { persisted ->
            val tm = tokenManagerProvider()
            if (tm != null && !tm.token.isNullOrBlank()) {
                stateStore.save(tm.serverUrl, tm.username, scopeId, persisted)
            }
        }
    )

    val canPopHistory: Boolean get() = coordinator.canPopHistory

    fun ensureInitialized(forceRefresh: Boolean = false) {
        val tm = tokenManagerProvider() ?: return
        if (tm.token.isNullOrBlank()) return
        if (hasInitializedForSession && !forceRefresh && (uiState.roots.isNotEmpty() || uiState.isRootsLoading)) return
        hasInitializedForSession = true
        val persisted = stateStore.load(
            canonicalServerUrl = tm.serverUrl,
            username = tm.username,
            scopeId = scopeId,
            defaultFilter = defaultFilter,
            defaultViewMode = defaultViewMode
        )
        coordinator.initialize(
            persisted = persisted,
            forceRefresh = forceRefresh,
            autoSelectDefaultSource = autoSelectDefaultSource
        )
    }

    fun resetOnAccountChange() {
        searchDebounceJob?.cancel()
        previewDebounceJob?.cancel()
        hasInitializedForSession = false
        coordinator.reset(
            DirectoryBrowserUiState(
                mediaFilter = defaultFilter,
                sortField = DirectorySortField.defaultFor(defaultFilter),
                viewMode = defaultViewMode
            )
        )
    }

    fun refreshPinnedProjection() = coordinator.refreshPinnedProjection()

    fun refreshAll() {
        searchDebounceJob?.cancel()
        previewDebounceJob?.cancel()
        val tm = tokenManagerProvider() ?: return
        if (tm.token.isNullOrBlank()) return
        hasInitializedForSession = true
        coordinator.refreshAll()
    }

    fun setMediaFilter(filter: DirectoryMediaFilter) {
        searchDebounceJob?.cancel()
        previewDebounceJob?.cancel()
        coordinator.setMediaFilter(filter)
    }

    fun expandNode(nodeKey: String, forceRefresh: Boolean = false) =
        coordinator.expandNode(nodeKey, forceRefresh)

    fun collapseNode(nodeKey: String) = coordinator.collapseNode(nodeKey)

    fun toggleNodeExpanded(nodeKey: String) = coordinator.toggleNodeExpanded(nodeKey)

    /** TV 左侧树上下移焦 280ms 防抖预览（绝不提前建队列、绝不覆写正式历史）。 */
    fun scheduleFocusPreview(node: DirectoryTreeNode, delayMs: Long = 280L) {
        searchDebounceJob?.cancel()
        previewDebounceJob?.cancel()
        coordinator.updateFocusMemory(focusedTreeKey = node.nodeKey)
        if (uiState.selectedNodeKey == node.nodeKey && !uiState.isContentLoading && uiState.contentError == null) {
            return
        }
        previewDebounceJob = scope.launch {
            delay(delayMs)
            coordinator.previewDirectory(node)
        }
    }

    fun cancelPendingPreview() {
        previewDebounceJob?.cancel()
    }

    fun selectDirectory(
        ref: DirectoryRef,
        highlightMediaId: Int? = null,
        pushToHistory: Boolean = true,
        alsoExpandInTree: Boolean = false
    ) {
        searchDebounceJob?.cancel()
        previewDebounceJob?.cancel()
        coordinator.selectDirectory(
            ref = ref,
            highlightMediaId = highlightMediaId,
            pushToHistory = pushToHistory,
            alsoExpandInTree = alsoExpandInTree
        )
    }

    fun openChildFolder(child: DirectoryTreeNode) {
        searchDebounceJob?.cancel()
        previewDebounceJob?.cancel()
        coordinator.openChildFolder(child)
    }

    fun revealAndSelectDirectory(request: DirectoryLocateRequest) {
        previewDebounceJob?.cancel()
        searchDebounceJob?.cancel()
        hasInitializedForSession = true
        coordinator.revealAndSelectDirectory(request)
    }

    fun openMediaParentDirectory(
        media: MediaFileDto,
        mediaFilter: DirectoryMediaFilter? = null,
        originRouteKey: String? = null
    ) {
        val dirPath = media.parentPath?.takeIf { it.isNotBlank() }
            ?: VideoEpisodeSorter.parentDirectoryOf(media.filePath)
            ?: ""
        val norm = DirectoryRef.normalizeDirPath(dirPath)
        val ref = DirectoryRef(
            sourceId = media.scanSourceId,
            path = norm,
            displayName = if (norm.isEmpty()) "根目录" else DirectoryRef.leafNameOf(norm),
            parentPath = norm.substringBeforeLast('/', "").ifEmpty { null }
        )
        revealAndSelectDirectory(
            DirectoryLocateRequest(
                targetRef = ref,
                highlightMediaId = media.id,
                mediaFilter = mediaFilter,
                originRouteKey = originRouteKey
            )
        )
    }

    fun popHistory(): Boolean {
        searchDebounceJob?.cancel()
        previewDebounceJob?.cancel()
        return coordinator.popHistory()
    }

    fun navigateToRootOverview() {
        searchDebounceJob?.cancel()
        previewDebounceJob?.cancel()
        coordinator.navigateToRootOverview()
    }

    fun navigateUpOneLevel(): Boolean {
        searchDebounceJob?.cancel()
        previewDebounceJob?.cancel()
        return coordinator.navigateUpOneLevel()
    }

    fun toggleRecursive(recursive: Boolean) = coordinator.toggleRecursive(recursive)

    fun setSort(field: DirectorySortField, descending: Boolean) = coordinator.setSort(field, descending)

    fun toggleSortDirection() = coordinator.toggleSortDirection()

    fun setViewMode(mode: DirectoryContentViewMode) = coordinator.setViewMode(mode)

    fun setTreeCollapsed(collapsed: Boolean) = coordinator.setTreeCollapsed(collapsed)

    fun setSearchActive(active: Boolean) {
        if (!active) searchDebounceJob?.cancel()
        coordinator.setSearchActive(active)
    }

    fun updateInDirectorySearch(query: String, debounceMs: Long = 350L) {
        val targetNodeKey = uiState.selectedNodeKey
        uiState = uiState.copy(inDirSearch = query)
        searchDebounceJob?.cancel()
        searchDebounceJob = scope.launch {
            delay(debounceMs)
            // P1 边界守卫：防抖落点必须校验仍在原目录且搜索仍开启，杜绝搜索词串到新目录
            if (uiState.selectedNodeKey == targetNodeKey && uiState.searchActive) {
                coordinator.applyInDirectorySearch(query)
            }
        }
    }

    fun submitInDirectorySearchImmediately(query: String) {
        searchDebounceJob?.cancel()
        coordinator.applyInDirectorySearch(query)
    }

    fun reloadCurrentDirectory(forceRefresh: Boolean = true) =
        coordinator.reloadCurrentDirectory(forceRefresh)

    fun loadPreviousPage() = coordinator.loadPreviousPage()

    fun loadNextPage() = coordinator.loadNextPage()

    fun updateFocusMemory(focusedMediaId: Int? = null, focusedTreeKey: String? = null) =
        coordinator.updateFocusMemory(focusedMediaId, focusedTreeKey)

    fun clearFallbackNotice() = coordinator.clearFallbackNotice()

    suspend fun getOrFetchVideoPlaylist(
        ref: DirectoryRef,
        recursive: Boolean,
        sortDescending: Boolean,
        sortField: DirectorySortField = uiState.sortField,
        forceRefresh: Boolean = false
    ): List<MediaFileDto> = coordinator.getOrFetchVideoPlaylist(ref, recursive, sortDescending, sortField, forceRefresh)
}

/**
 * 手机与 TV 共享目录浏览器 ViewModel：
 * - 统一管理按 scopeId 隔离的 DirectoryBrowserSession（如 tv_main / mobile_video / mobile_music）；
 * - 统一管理常用收藏目录（与现有 VideoPinnedDirectoryRepository 完全兼容互通）；
 * - 账号或服务器切换时自动重置全部会话，确保零跨账号泄漏。
 */
class DirectoryBrowserViewModel(application: Application) : AndroidViewModel(application) {

    val stateStore: DirectoryBrowserStateStore = DirectoryBrowserStateStore.create(application)
    val pinnedRepository: VideoPinnedDirectoryRepository = VideoPinnedDirectoryRepository.create(application)

    private var tokenManager: TokenManager? = null
    private var boundSignature: String? = null

    var pinnedDirectories by mutableStateOf<List<PinnedVideoDirectory>>(emptyList())
        private set

    private val sessions = LinkedHashMap<String, DirectoryBrowserSession>()

    fun sessionFor(
        scopeId: String,
        defaultFilter: DirectoryMediaFilter = DirectoryMediaFilter.ALL,
        defaultViewMode: DirectoryContentViewMode = DirectoryContentViewMode.GRID,
        autoSelectDefaultSource: Boolean = true
    ): DirectoryBrowserSession {
        return sessions.getOrPut(scopeId) {
            DirectoryBrowserSession(
                scopeId = scopeId,
                defaultFilter = defaultFilter,
                defaultViewMode = defaultViewMode,
                autoSelectDefaultSource = autoSelectDefaultSource,
                scope = viewModelScope,
                stateStore = stateStore,
                tokenManagerProvider = { tokenManager },
                readPinnedKeys = { pinnedDirectories.mapTo(HashSet()) { it.stableKey } }
            )
        }
    }

    fun bind(tm: TokenManager) {
        tokenManager = tm
        val sig = "${tm.serverUrl}|${tm.username.orEmpty()}|${tm.token != null}"
        if (boundSignature != sig) {
            boundSignature = sig
            refreshPinned()
            sessions.values.forEach { it.resetOnAccountChange() }
        }
    }

    fun onSessionCleared() {
        boundSignature = null
        pinnedDirectories = emptyList()
        sessions.values.forEach { it.resetOnAccountChange() }
    }

    fun refreshPinned() {
        val tm = tokenManager ?: return
        pinnedDirectories = pinnedRepository.getAll(tm.serverUrl, tm.username)
        sessions.values.forEach { it.refreshPinnedProjection() }
    }

    fun isPinned(ref: DirectoryRef): Boolean {
        val tm = tokenManager ?: return false
        return pinnedRepository.isPinned(tm.serverUrl, tm.username, ref)
    }

    fun togglePin(ref: DirectoryRef, mediaFilter: DirectoryMediaFilter = DirectoryMediaFilter.ALL): Boolean {
        val tm = tokenManager ?: return false
        val nowPinned = if (pinnedRepository.isPinned(tm.serverUrl, tm.username, ref)) {
            pinnedDirectories = pinnedRepository.unpin(tm.serverUrl, tm.username, ref.stableKey)
            false
        } else {
            pinnedDirectories = pinnedRepository.pin(tm.serverUrl, tm.username, ref, mediaFilter.apiValue)
            true
        }
        sessions.values.forEach { it.refreshPinnedProjection() }
        return nowPinned
    }

    fun unpin(stableKey: String) {
        val tm = tokenManager ?: return
        pinnedDirectories = pinnedRepository.unpin(tm.serverUrl, tm.username, stableKey)
        sessions.values.forEach { it.refreshPinnedProjection() }
    }

    fun renamePinned(stableKey: String, newName: String?) {
        val tm = tokenManager ?: return
        pinnedDirectories = pinnedRepository.rename(tm.serverUrl, tm.username, stableKey, newName)
    }

    fun movePinned(stableKey: String, delta: Int) {
        val tm = tokenManager ?: return
        pinnedDirectories = pinnedRepository.move(tm.serverUrl, tm.username, stableKey, delta)
    }
}
