package com.maifeipin.webmusic.ui.music

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.maifeipin.webmusic.core.network.DirectoryNodeDto
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 音频目录独立 ViewModel（阶段 2）：
 * - 复用 DirectoryRef / DirectoryBreadcrumb / DirectoryListItem；
 * - 严格按需懒加载：仅当用户切入「音乐 → 目录」时才请求音频扫描源根节点；
 * - 播放队列与视频完全独立，直接向音频 Media3 队列提交当前目录歌曲列表。
 */
class MusicDirectoryViewModel(application: Application) : AndroidViewModel(application) {

    private var tokenManager: TokenManager? = null
    private var boundScopeSignature: String? = null
    private var hasLoadedRootsForSession: Boolean = false
    private var isDirectoryTabActive: Boolean = false

    var rootSources by mutableStateOf<List<DirectoryNodeDto>>(emptyList())
        private set
    var isRootLoading by mutableStateOf(false)
        private set
    var rootError by mutableStateOf<String?>(null)
        private set

    var navStack by mutableStateOf(AudioDirectoryNavStack())
        private set
    var directoryState by mutableStateOf<AudioDirectoryViewState?>(null)
        private set

    private var rootFetchJob: Job? = null
    private var searchDebounceJob: Job? = null

    private val coordinator = MusicDirectoryCoordinator(
        scope = viewModelScope,
        dataSource = RetrofitAudioDirectoryDataSource { tokenManager },
        readState = { directoryState },
        writeState = { directoryState = it }
    )

    fun bind(tm: TokenManager, directoryTabActive: Boolean = isDirectoryTabActive) {
        tokenManager = tm
        isDirectoryTabActive = directoryTabActive
        val sig = "${tm.serverUrl}|${tm.username.orEmpty()}|${tm.token != null}"
        if (boundScopeSignature != sig) {
            boundScopeSignature = sig
            onSessionReset()
            if (tm.token != null && directoryTabActive && navStack.current == null) {
                loadRootSources()
            }
        }
    }

    fun onDirectoryTabActiveChanged(active: Boolean) {
        isDirectoryTabActive = active
        if (!active) return
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) return
        if (navStack.current == null && !hasLoadedRootsForSession && !isRootLoading) {
            loadRootSources()
        }
    }

    fun onSessionCleared() {
        boundScopeSignature = null
        onSessionReset()
    }

    private fun onSessionReset() {
        rootFetchJob?.cancel()
        searchDebounceJob?.cancel()
        coordinator.cancelAll()
        hasLoadedRootsForSession = false
        rootSources = emptyList()
        rootError = null
        isRootLoading = false
        navStack = AudioDirectoryNavStack()
        directoryState = null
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
                    api.getDirectory(path = "", mediaType = "audio", foldersOnly = true)
                }
                rootSources = nodes.filter { it.isFolder() }
                hasLoadedRootsForSession = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                rootError = "加载音频目录失败：${e.message ?: "请检查网络连接"}"
            } finally {
                isRootLoading = false
            }
        }
    }

    fun openRootSource(node: DirectoryNodeDto) {
        val ref = DirectoryRef(
            sourceId = node.sourceId,
            path = "",
            displayName = node.name,
            parentPath = null,
            sourceName = node.name
        )
        openDirectory(ref)
    }

    fun openDirectory(ref: DirectoryRef) {
        val enriched = enrichSourceName(ref)
        navStack = navStack.push(enriched)
        val next = AudioDirectoryViewState(ref = enriched, isLoading = true)
        directoryState = next
        if (tokenManager?.token.isNullOrBlank()) {
            directoryState = next.copy(isLoading = false, error = "尚未登录")
            return
        }
        coordinator.fetchCurrentDirectory(next)
    }

    fun openSongParentDirectory(song: MediaFileDto) {
        val dirPath = song.parentPath?.takeIf { it.isNotBlank() }
            ?: VideoEpisodeSorter.parentDirectoryOf(song.filePath)
            ?: return
        val norm = DirectoryRef.normalizeDirPath(dirPath)
        val ref = enrichSourceName(
            DirectoryRef(
                sourceId = song.scanSourceId,
                path = norm,
                displayName = DirectoryRef.leafNameOf(norm),
                parentPath = norm.substringBeforeLast('/', "").ifEmpty { null }
            )
        )
        navStack = AudioDirectoryNavStack(listOf(ref))
        val next = AudioDirectoryViewState(ref = ref, isLoading = true)
        directoryState = next
        if (!tokenManager?.token.isNullOrBlank()) {
            coordinator.fetchCurrentDirectory(next)
        }
    }

    fun navigateToRoot() {
        searchDebounceJob?.cancel()
        coordinator.cancelAll()
        navStack = navStack.clear()
        directoryState = null
        if (!hasLoadedRootsForSession && !isRootLoading) {
            loadRootSources()
        }
    }

    fun navigateToBreadcrumb(segment: DirectoryRef) {
        searchDebounceJob?.cancel()
        val enriched = enrichSourceName(segment)
        navStack = navStack.navigateToBreadcrumb(enriched)
        val next = AudioDirectoryViewState(ref = enriched, isLoading = true)
        directoryState = next
        if (!tokenManager?.token.isNullOrBlank()) {
            coordinator.fetchCurrentDirectory(next)
        }
    }

    fun popBack(): Boolean {
        if (!navStack.canPop) return false
        searchDebounceJob?.cancel()
        coordinator.cancelAll()
        navStack = navStack.pop()
        val top = navStack.current
        if (top == null) {
            directoryState = null
            if (!hasLoadedRootsForSession && !isRootLoading) {
                loadRootSources()
            }
        } else {
            val next = AudioDirectoryViewState(ref = top, isLoading = true)
            directoryState = next
            if (!tokenManager?.token.isNullOrBlank()) {
                coordinator.fetchCurrentDirectory(next)
            }
        }
        return true
    }

    fun reloadCurrentDirectory() {
        val cur = directoryState ?: return
        if (tokenManager?.token.isNullOrBlank()) return
        coordinator.fetchCurrentDirectory(cur)
    }

    fun toggleRecursive(recursive: Boolean) {
        searchDebounceJob?.cancel()
        if (tokenManager?.token.isNullOrBlank()) return
        coordinator.toggleRecursive(recursive)
    }

    fun toggleSortOrder() {
        searchDebounceJob?.cancel()
        if (tokenManager?.token.isNullOrBlank()) return
        coordinator.toggleSortOrder()
    }

    fun setSearchActive(active: Boolean) {
        val cur = directoryState ?: return
        if (!active) {
            val hadPending = searchDebounceJob?.isActive == true
            searchDebounceJob?.cancel()
            coordinator.exitSearch(hadPendingDebounce = hadPending)
        } else {
            directoryState = cur.copy(searchActive = true)
        }
    }

    fun updateSearchQuery(query: String) {
        val cur = directoryState ?: return
        directoryState = cur.copy(searchQuery = query)
        searchDebounceJob?.cancel()
        searchDebounceJob = viewModelScope.launch {
            delay(350)
            val latest = directoryState ?: return@launch
            if (latest.ref.stableKey == cur.ref.stableKey && latest.searchQuery == query) {
                if (!tokenManager?.token.isNullOrBlank()) {
                    coordinator.applySearchQuery(query)
                }
            }
        }
    }

    fun loadNextPage() {
        if (tokenManager?.token.isNullOrBlank()) return
        coordinator.loadNextPage()
    }

    private fun enrichSourceName(ref: DirectoryRef): DirectoryRef {
        if (!ref.sourceName.isNullOrBlank()) return ref
        val srcName = ref.sourceId?.let { id ->
            rootSources.firstOrNull { it.sourceId == id }?.name
        }
        return if (!srcName.isNullOrBlank()) ref.copy(sourceName = srcName) else ref
    }
}
