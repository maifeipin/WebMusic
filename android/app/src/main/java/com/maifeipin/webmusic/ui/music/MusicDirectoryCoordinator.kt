package com.maifeipin.webmusic.ui.music

import com.maifeipin.webmusic.core.network.DirectoryNodeDto
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.PagedResult
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.ui.directory.DirectoryRef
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
 * 音频目录远程数据源抽象（支持生产 Retrofit 实现与 JVM 单元测试假数据源注入）。
 */
interface AudioDirectoryRemoteDataSource {
    suspend fun getAudioDirectories(
        path: String?,
        sourceId: Int?
    ): List<DirectoryNodeDto>

    suspend fun getAudioFiles(
        page: Int,
        pageSize: Int,
        search: String?,
        sourceId: Int?,
        path: String?,
        recursive: Boolean,
        sortDirection: String?
    ): PagedResult<MediaFileDto>
}

class RetrofitAudioDirectoryDataSource(
    private val tokenManagerProvider: () -> TokenManager?
) : AudioDirectoryRemoteDataSource {

    private fun requireApi() = WebMusicNetwork.createApi(
        tokenManagerProvider() ?: throw IllegalStateException("TokenManager 未初始化")
    )

    override suspend fun getAudioDirectories(
        path: String?,
        sourceId: Int?
    ): List<DirectoryNodeDto> = requireApi().getDirectory(
        path = path,
        sourceId = sourceId,
        mediaType = "audio",
        foldersOnly = true
    )

    override suspend fun getAudioFiles(
        page: Int,
        pageSize: Int,
        search: String?,
        sourceId: Int?,
        path: String?,
        recursive: Boolean,
        sortDirection: String?
    ): PagedResult<MediaFileDto> = requireApi().getMediaFiles(
        page = page,
        pageSize = pageSize,
        search = search,
        mediaType = "audio",
        sourceId = sourceId,
        path = path,
        recursive = recursive,
        sortBy = if (sortDirection != null) "title" else null,
        sortDirection = sortDirection
    )
}

data class AudioDirectoryViewState(
    val ref: DirectoryRef,
    val recursive: Boolean = false,
    val sortDescending: Boolean = false,
    val searchActive: Boolean = false,
    val searchQuery: String = "",
    val subfolders: List<DirectoryNodeDto> = emptyList(),
    val songs: List<MediaFileDto> = emptyList(),
    val totalSongs: Int = 0,
    val currentPage: Int = 1,
    val scrollToTopEventId: Long = 0L,
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val error: String? = null
) {
    val hasMore: Boolean
        get() = songs.size < totalSongs
}

/**
 * 音频目录浏览导航栈：与视频目录共用 DirectoryRef，但完全独立维护音频目录栈与音频播放队列语义。
 */
data class AudioDirectoryNavStack(
    val entries: List<DirectoryRef> = emptyList()
) {
    val current: DirectoryRef? get() = entries.lastOrNull()
    val canPop: Boolean get() = entries.isNotEmpty()

    fun push(ref: DirectoryRef): AudioDirectoryNavStack =
        copy(entries = entries + ref)

    fun navigateToBreadcrumb(target: DirectoryRef): AudioDirectoryNavStack {
        val existingIdx = entries.indexOfLast { it.stableKey == target.stableKey }
        return if (existingIdx >= 0) {
            copy(entries = entries.take(existingIdx + 1))
        } else {
            copy(entries = listOf(target))
        }
    }

    fun pop(): AudioDirectoryNavStack =
        if (entries.isEmpty()) this else copy(entries = entries.dropLast(1))

    fun clear(): AudioDirectoryNavStack = AudioDirectoryNavStack()
}

/**
 * 纯 Kotlin 音频目录查询协调器：
 * 1. 使用 coroutineScope 包裹并行目录与音频列表请求，任一失败安全落入错误态供重试；
 * 2. 维护 queryVersion 与任务取消，切换目录/排序/递归/搜索时零串页、零旧数据回写；
 * 3. 仅在主动切换排序或递归时递增 scrollToTopEventId。
 */
class MusicDirectoryCoordinator(
    private val scope: CoroutineScope,
    private val dataSource: AudioDirectoryRemoteDataSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pageSize: Int = 50,
    private val readState: () -> AudioDirectoryViewState?,
    private val writeState: (AudioDirectoryViewState?) -> Unit
) {
    private var queryVersion: Long = 0L
    private var fetchJob: Job? = null
    private var loadMoreJob: Job? = null

    fun cancelAll() {
        queryVersion++
        fetchJob?.cancel()
        loadMoreJob?.cancel()
        fetchJob = null
        loadMoreJob = null
    }

    fun fetchCurrentDirectory(state: AudioDirectoryViewState) {
        cancelAll()
        val version = queryVersion
        val query = state.searchQuery.trim().ifEmpty { null }
        val effectiveRecursive = state.recursive || query != null
        val sortDir = if (state.sortDescending) "desc" else "asc"

        writeState(
            state.copy(
                isLoading = true,
                isLoadingMore = false,
                error = null
            )
        )

        fetchJob = scope.launch {
            try {
                val (folders, filesRes) = coroutineScope {
                    val foldersDeferred = async(ioDispatcher) {
                        if (query != null) {
                            emptyList()
                        } else {
                            dataSource.getAudioDirectories(
                                path = state.ref.normalizedPath,
                                sourceId = state.ref.sourceId
                            ).filter { it.isFolder() }
                        }
                    }
                    val filesDeferred = async(ioDispatcher) {
                        dataSource.getAudioFiles(
                            page = 1,
                            pageSize = pageSize,
                            search = query,
                            sourceId = state.ref.sourceId,
                            path = state.ref.normalizedPath,
                            recursive = effectiveRecursive,
                            sortDirection = sortDir
                        )
                    }
                    foldersDeferred.await() to filesDeferred.await()
                }

                val latest = readState()
                if (isActive && version == queryVersion && latest != null && matchesQuery(latest, state)) {
                    writeState(
                        latest.copy(
                            subfolders = folders,
                            songs = filesRes.files.filter { !it.isVideo() },
                            totalSongs = filesRes.total,
                            currentPage = filesRes.page,
                            isLoading = false,
                            isLoadingMore = false,
                            error = null
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val latest = readState()
                if (isActive && version == queryVersion && latest != null && matchesQuery(latest, state)) {
                    writeState(
                        latest.copy(
                            isLoading = false,
                            isLoadingMore = false,
                            error = "加载音频目录失败：${e.message ?: "请检查网络连接"}"
                        )
                    )
                }
            }
        }
    }

    fun loadNextPage() {
        val cur = readState() ?: return
        if (cur.isLoading || cur.isLoadingMore || !cur.hasMore) return
        val expectedVersion = queryVersion
        val nextPage = cur.currentPage + 1
        writeState(cur.copy(isLoadingMore = true, error = null))

        loadMoreJob?.cancel()
        loadMoreJob = scope.launch {
            try {
                val query = cur.searchQuery.trim().ifEmpty { null }
                val effectiveRecursive = cur.recursive || query != null
                val sortDir = if (cur.sortDescending) "desc" else "asc"
                val res = withContext(ioDispatcher) {
                    dataSource.getAudioFiles(
                        page = nextPage,
                        pageSize = pageSize,
                        search = query,
                        sourceId = cur.ref.sourceId,
                        path = cur.ref.normalizedPath,
                        recursive = effectiveRecursive,
                        sortDirection = sortDir
                    )
                }
                val latest = readState()
                if (isActive && expectedVersion == queryVersion && latest != null && matchesQuery(latest, cur)) {
                    val existing = latest.songs.mapTo(HashSet()) { it.id }
                    val appended = res.files.filter { !it.isVideo() && it.id !in existing }
                    val merged = latest.songs + appended
                    val resolvedTotal = if (res.files.isEmpty()) merged.size else maxOf(res.total, merged.size)
                    writeState(
                        latest.copy(
                            songs = merged,
                            totalSongs = resolvedTotal,
                            currentPage = nextPage,
                            isLoadingMore = false,
                            error = null
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val latest = readState()
                if (isActive && expectedVersion == queryVersion && latest != null && matchesQuery(latest, cur)) {
                    writeState(
                        latest.copy(
                            isLoadingMore = false,
                            error = "加载更多歌曲失败：${e.message ?: "网络异常"}"
                        )
                    )
                }
            }
        }
    }

    fun toggleRecursive(recursive: Boolean) {
        val cur = readState() ?: return
        if (cur.recursive == recursive) return
        val next = cur.copy(
            recursive = recursive,
            scrollToTopEventId = cur.scrollToTopEventId + 1
        )
        writeState(next)
        fetchCurrentDirectory(next)
    }

    fun toggleSortOrder() {
        val cur = readState() ?: return
        val next = cur.copy(
            sortDescending = !cur.sortDescending,
            scrollToTopEventId = cur.scrollToTopEventId + 1
        )
        writeState(next)
        fetchCurrentDirectory(next)
    }

    fun applySearchQuery(query: String) {
        val cur = readState() ?: return
        val next = cur.copy(searchQuery = query)
        writeState(next)
        fetchCurrentDirectory(next)
    }

    fun exitSearch(hadPendingDebounce: Boolean = false) {
        val cur = readState() ?: return
        if (cur.searchQuery.isNotEmpty() || hadPendingDebounce) {
            val next = cur.copy(searchActive = false, searchQuery = "")
            writeState(next)
            fetchCurrentDirectory(next)
        } else {
            writeState(cur.copy(searchActive = false))
        }
    }

    private fun matchesQuery(a: AudioDirectoryViewState, b: AudioDirectoryViewState): Boolean {
        return a.ref.stableKey == b.ref.stableKey &&
            a.recursive == b.recursive &&
            a.sortDescending == b.sortDescending &&
            a.searchQuery == b.searchQuery
    }
}
