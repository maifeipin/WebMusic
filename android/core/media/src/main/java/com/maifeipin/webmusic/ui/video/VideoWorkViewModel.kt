package com.maifeipin.webmusic.ui.video

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.maifeipin.webmusic.core.network.MediaArtworkLookupItemDto
import com.maifeipin.webmusic.core.network.MediaArtworkLookupRequest
import com.maifeipin.webmusic.core.network.PersonRoleFilter
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.VideoWorkDetailDto
import com.maifeipin.webmusic.core.network.VideoWorkGenreFacetDto
import com.maifeipin.webmusic.core.network.VideoWorkPersonDto
import com.maifeipin.webmusic.core.network.VideoWorkShelfDto
import com.maifeipin.webmusic.core.network.VideoWorkSortOption
import com.maifeipin.webmusic.core.network.VideoWorkSummaryDto
import com.maifeipin.webmusic.core.network.VideoWorkWallFilter
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 影视作品海报墙与详情页共享 ViewModel（Emby / Jellyfin / Infuse 成熟分组+分类方案）：
 * - 默认「精选」分组模式：一次拉取非空横排分类货架（高分必看 / 最新上映 / 科幻 / 悬疑 / 奇幻玄幻 / 动作 / 剧集 / 动画 / 纪录）；
 * - 切换分组（「全部 / 电影 / 剧集 / 纪录片 / 动画 / 高分 8.0+」）：立即清空旧组数据、取消过期请求，并拉取该组真实非空分类（genre facets）与第 1 页网格；
 * - 切换分类标签（悬疑 / 奇幻 / 科幻 / 动作 ...）：立即用新分组+分类重新加载单屏滚动分页网格；
 * - 请求版本号 + Job 取消 + 账号/服务器隔离，彻底防止切组串页。
 */
class VideoWorkViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        const val WALL_PAGE_SIZE = 36
        const val PERSON_PAGE_SIZE = 40
        const val HERO_LIMIT = 8
        const val SHELF_PREVIEW_LIMIT = 12
    }

    private var tokenManager: TokenManager? = null
    private var boundScopeSignature: String? = null

    // 首页精选 Hero 作品（仅取含 16:9 背景图且高分的前几部）
    var heroWorks by mutableStateOf<List<VideoWorkSummaryDto>>(emptyList())
        private set
    var isHeroLoading by mutableStateOf(false)
        private set
    private var heroLoadedOnce = false

    // 「精选」分组横排货架
    var shelves by mutableStateOf<List<VideoWorkShelfDto>>(emptyList())
        private set
    var isShelvesLoading by mutableStateOf(false)
        private set
    var shelvesError by mutableStateOf<String?>(null)
        private set
    var hasLoadedShelvesOnce by mutableStateOf(false)
        private set

    // 分组下的动态真实分类（仅包含非空类型及实时数量）
    var genreFacets by mutableStateOf<List<VideoWorkGenreFacetDto>>(emptyList())
        private set
    var selectedGenre by mutableStateOf<String?>(null)
        private set

    // 单屏滚动分页网格列表
    val wallItems = mutableStateListOf<VideoWorkSummaryDto>()
    var totalWorks by mutableIntStateOf(0)
        private set
    var currentPage by mutableIntStateOf(1)
        private set
    var isWallLoading by mutableStateOf(false)
        private set
    var isWallLoadingMore by mutableStateOf(false)
        private set
    var wallError by mutableStateOf<String?>(null)
        private set
    var hasLoadedWallOnce by mutableStateOf(false)
        private set

    var selectedFilter by mutableStateOf(VideoWorkWallFilter.FEATURED)
        private set
    var selectedSort by mutableStateOf(VideoWorkSortOption.COMPOSITE)
        private set
    var selectedSortDescending by mutableStateOf(true)
        private set

    // 作品详情页状态
    var activeWorkId by mutableStateOf<Int?>(null)
        private set
    var activeDetail by mutableStateOf<VideoWorkDetailDto?>(null)
        private set
    var isDetailLoading by mutableStateOf(false)
        private set
    var detailError by mutableStateOf<String?>(null)
        private set

    // 人物反查作品页状态（区分 全部 / 导演作品 / 参演作品）
    var activePersonName by mutableStateOf<String?>(null)
        private set
    var activePersonRole by mutableStateOf(PersonRoleFilter.ALL)
        private set
    var personWorks by mutableStateOf<List<VideoWorkSummaryDto>>(emptyList())
        private set
    var personTotalWorks by mutableIntStateOf(0)
        private set
    var personPage by mutableIntStateOf(1)
        private set
    var isPersonLoading by mutableStateOf(false)
        private set
    var isPersonLoadingMore by mutableStateOf(false)
        private set
    var personError by mutableStateOf<String?>(null)
        private set
    var activePersonProfile by mutableStateOf<VideoWorkPersonDto?>(null)
        private set

    // 媒体文件 ID -> 所属影视作品海报/剧照缓存（命中会话保留，未命中 5 分钟 TTL，并发任务可真正取消）
    var workArtworkByMediaId by mutableStateOf<Map<Int, MediaArtworkLookupItemDto>>(emptyMap())
        private set
    private val artworkCache = ArtworkLookupCache()
    private val artworkInFlightJobs = HashSet<Job>()
    private var artworkLookupJob: Job? = null

    private var heroJob: Job? = null
    private var shelvesJob: Job? = null
    private var facetsJob: Job? = null
    private var wallJob: Job? = null
    private var detailJob: Job? = null
    private var personJob: Job? = null
    private var shelvesVersion = 0L
    private var facetsVersion = 0L
    private var wallQueryVersion = 0L
    private var detailQueryVersion = 0L
    private var personQueryVersion = 0L

    fun bind(tm: TokenManager) {
        tokenManager = tm
        val sig = "${tm.serverUrl}|${tm.username.orEmpty()}|${tm.token != null}"
        if (boundScopeSignature != sig) {
            boundScopeSignature = sig
            onSessionCleared()
        }
    }

    fun onSessionCleared() {
        artworkCache.clearAndAdvanceSession()
        artworkLookupJob?.cancel()
        artworkLookupJob = null
        artworkInFlightJobs.toList().forEach { it.cancel() }
        artworkInFlightJobs.clear()
        workArtworkByMediaId = emptyMap()
        heroJob?.cancel()
        shelvesJob?.cancel()
        facetsJob?.cancel()
        wallJob?.cancel()
        detailJob?.cancel()
        personJob?.cancel()
        shelvesVersion++
        facetsVersion++
        wallQueryVersion++
        detailQueryVersion++
        personQueryVersion++
        heroWorks = emptyList()
        heroLoadedOnce = false
        isHeroLoading = false
        shelves = emptyList()
        isShelvesLoading = false
        shelvesError = null
        hasLoadedShelvesOnce = false
        genreFacets = emptyList()
        selectedGenre = null
        wallItems.clear()
        totalWorks = 0
        currentPage = 1
        isWallLoading = false
        isWallLoadingMore = false
        wallError = null
        hasLoadedWallOnce = false
        selectedFilter = VideoWorkWallFilter.FEATURED
        activeWorkId = null
        activeDetail = null
        isDetailLoading = false
        detailError = null
        activePersonName = null
        activePersonRole = PersonRoleFilter.ALL
        personWorks = emptyList()
        personTotalWorks = 0
        isPersonLoading = false
        personError = null
        activePersonProfile = null
    }

    fun loadArtworkForMediaIds(ids: Collection<Int>, forceRetryMisses: Boolean = false) {
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) return
        val (version, missing) = artworkCache.beginLookup(
            ids = ids,
            maxBatchSize = 120,
            forceRetryMisses = forceRetryMisses
        )
        if (missing.isEmpty()) return
        val expectedScope = boundScopeSignature
        val job = viewModelScope.launch {
            try {
                val api = WebMusicNetwork.createApi(tm)
                val resp = withContext(Dispatchers.IO) {
                    api.lookupVideoWorkArtwork(MediaArtworkLookupRequest(missing))
                }
                if (boundScopeSignature == expectedScope) {
                    val updated = artworkCache.completeSuccess(version, missing, resp.items)
                    if (updated != null) {
                        workArtworkByMediaId = updated
                    }
                }
            } catch (e: CancellationException) {
                artworkCache.completeFailureOrCancel(version, missing)
                throw e
            } catch (_: Exception) {
                // 允许后续进入首页或重试时重新查询（例如网络临时断开）
                artworkCache.completeFailureOrCancel(version, missing)
            }
        }
        artworkLookupJob = job
        artworkInFlightJobs.add(job)
        job.invokeOnCompletion {
            artworkInFlightJobs.remove(job)
            if (artworkLookupJob === job) {
                artworkLookupJob = null
            }
        }
    }

    fun loadHeroWorksIfNeeded(forceRefresh: Boolean = false) {
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) return
        if (heroLoadedOnce && !forceRefresh && heroWorks.isNotEmpty()) return
        if (isHeroLoading && !forceRefresh) return

        heroJob?.cancel()
        heroJob = viewModelScope.launch {
            isHeroLoading = true
            try {
                val api = WebMusicNetwork.createApi(tm)
                val resp = withContext(Dispatchers.IO) {
                    api.getVideoWorks(
                        workType = null,
                        sortBy = VideoWorkSortOption.COMPOSITE.apiSortBy,
                        sortDirection = "desc",
                        page = 1,
                        pageSize = 20
                    )
                }
                if (isActive) {
                    val withBackdrop = resp.items.filter { !it.backdropUrl.isNullOrBlank() }
                    val authoritative = withBackdrop.filter { item ->
                        val douban = item.doubanScore
                        val imdb = item.imdbScore
                        (douban != null && douban > 0.0) || (imdb != null && imdb > 0.0)
                    }
                    heroWorks = when {
                        authoritative.isNotEmpty() -> authoritative
                        withBackdrop.isNotEmpty() -> withBackdrop
                        else -> resp.items
                    }.take(HERO_LIMIT)
                    heroLoadedOnce = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Hero 为增强体验层，失败时静默保留原有首页结构，不弹窗打断用户
            } finally {
                if (isActive) isHeroLoading = false
            }
        }
    }

    fun loadWallIfNeeded(forceRefresh: Boolean = false) {
        if (selectedFilter.isShelvesMode) {
            if (!hasLoadedShelvesOnce || forceRefresh) refreshShelves()
        } else {
            if (!hasLoadedWallOnce || forceRefresh) {
                refreshFacets()
                refreshWall(clearExisting = forceRefresh)
            }
        }
    }

    fun selectFilter(filter: VideoWorkWallFilter) {
        if (selectedFilter == filter) return
        // 切换分组时立即终止上一分组请求并清空旧内容，杜绝旧海报短暂残留或串页
        shelvesJob?.cancel()
        facetsJob?.cancel()
        wallJob?.cancel()
        shelvesVersion++
        facetsVersion++
        wallQueryVersion++

        selectedFilter = filter
        selectedGenre = null
        genreFacets = emptyList()
        wallItems.clear()
        totalWorks = 0
        currentPage = 1
        wallError = null
        hasLoadedWallOnce = false

        if (filter.isShelvesMode) {
            shelves = emptyList()
            shelvesError = null
            refreshShelves()
        } else {
            refreshFacets()
            refreshWall(clearExisting = true)
        }
    }

    fun selectGenre(genre: String?) {
        val normalized = genre?.takeIf { it.isNotBlank() }
        if (selectedGenre == normalized && hasLoadedWallOnce) return
        selectedGenre = normalized
        refreshWall(clearExisting = true)
    }

    /** 从「精选」某个分类货架点击「查看全部 ›」，一键切换到对应分组+分类的单屏分页网格。 */
    fun openShelfMore(shelf: VideoWorkShelfDto) {
        val minScore = shelf.minScore
        val targetFilter = when {
            minScore != null && minScore >= 8.0 -> VideoWorkWallFilter.HIGH_SCORE
            shelf.workType.equals("movie", ignoreCase = true) -> VideoWorkWallFilter.MOVIE
            shelf.workType.equals("tv", ignoreCase = true) -> VideoWorkWallFilter.TV
            shelf.workType.equals("documentary", ignoreCase = true) -> VideoWorkWallFilter.DOCUMENTARY
            shelf.workType.equals("anime", ignoreCase = true) -> VideoWorkWallFilter.ANIME
            else -> VideoWorkWallFilter.ALL
        }
        val targetSort = when (shelf.sortBy?.lowercase()) {
            "year" -> VideoWorkSortOption.YEAR
            "douban" -> VideoWorkSortOption.DOUBAN
            "imdb" -> VideoWorkSortOption.IMDB
            "tmdb" -> VideoWorkSortOption.TMDB
            "title" -> VideoWorkSortOption.TITLE
            else -> VideoWorkSortOption.COMPOSITE
        }

        shelvesJob?.cancel()
        facetsJob?.cancel()
        wallJob?.cancel()
        shelvesVersion++
        facetsVersion++
        wallQueryVersion++

        selectedFilter = targetFilter
        selectedGenre = shelf.genre?.takeIf { it.isNotBlank() }
        selectedSort = targetSort
        selectedSortDescending = targetSort != VideoWorkSortOption.TITLE
        genreFacets = emptyList()
        wallItems.clear()
        totalWorks = 0
        currentPage = 1
        wallError = null
        hasLoadedWallOnce = false

        refreshFacets()
        refreshWall(clearExisting = true)
    }

    fun cycleSortOption() {
        val values = VideoWorkSortOption.values()
        val next = values[(values.indexOf(selectedSort) + 1) % values.size]
        selectedSort = next
        selectedSortDescending = next != VideoWorkSortOption.TITLE
        if (!selectedFilter.isShelvesMode) {
            refreshWall(clearExisting = true)
        }
    }

    fun refreshCurrent() {
        if (selectedFilter.isShelvesMode) refreshShelves()
        else {
            refreshFacets()
            refreshWall(clearExisting = true)
        }
    }

    fun refreshShelves() {
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) return
        shelvesJob?.cancel()
        val version = ++shelvesVersion
        shelvesJob = viewModelScope.launch {
            isShelvesLoading = true
            shelvesError = null
            try {
                val api = WebMusicNetwork.createApi(tm)
                val resp = withContext(Dispatchers.IO) {
                    api.getVideoWorkShelves(workType = null, limitPerShelf = SHELF_PREVIEW_LIMIT)
                }
                if (isActive && version == shelvesVersion) {
                    shelves = resp.shelves
                    hasLoadedShelvesOnce = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && version == shelvesVersion) {
                    shelvesError = "加载精选分组失败：${e.message ?: "请检查网络"}"
                }
            } finally {
                if (isActive && version == shelvesVersion) {
                    isShelvesLoading = false
                }
            }
        }
    }

    private fun refreshFacets() {
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) return
        val filter = selectedFilter
        if (filter.isShelvesMode) return
        facetsJob?.cancel()
        val version = ++facetsVersion
        facetsJob = viewModelScope.launch {
            try {
                val api = WebMusicNetwork.createApi(tm)
                val resp = withContext(Dispatchers.IO) {
                    api.getVideoWorkFacets(
                        workType = filter.apiWorkType,
                        minScore = filter.apiMinScore
                    )
                }
                if (isActive && version == facetsVersion) {
                    genreFacets = resp.genres
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 分类计数获取失败不影响主列表浏览
            }
        }
    }

    fun refreshWall(clearExisting: Boolean = false) {
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) return
        if (selectedFilter.isShelvesMode) {
            refreshShelves()
            return
        }
        wallJob?.cancel()
        val version = ++wallQueryVersion
        val filter = selectedFilter
        val genre = selectedGenre
        val sort = selectedSort
        val sortDir = if (selectedSortDescending) "desc" else "asc"
        if (clearExisting) {
            wallItems.clear()
            totalWorks = 0
            currentPage = 1
        }
        wallJob = viewModelScope.launch {
            isWallLoading = true
            isWallLoadingMore = false
            wallError = null
            try {
                val api = WebMusicNetwork.createApi(tm)
                val resp = withContext(Dispatchers.IO) {
                    api.getVideoWorks(
                        workType = filter.apiWorkType,
                        genre = genre,
                        minScore = filter.apiMinScore,
                        sortBy = sort.apiSortBy,
                        sortDirection = sortDir,
                        page = 1,
                        pageSize = WALL_PAGE_SIZE
                    )
                }
                if (isActive && version == wallQueryVersion) {
                    wallItems.clear()
                    wallItems.addAll(resp.items)
                    totalWorks = resp.total
                    currentPage = resp.page
                    hasLoadedWallOnce = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && version == wallQueryVersion) {
                    wallError = "加载海报墙失败：${e.message ?: "请检查网络"}"
                }
            } finally {
                if (isActive && version == wallQueryVersion) {
                    isWallLoading = false
                }
            }
        }
    }

    fun loadMoreWall() {
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank() || selectedFilter.isShelvesMode) return
        if (isWallLoading || isWallLoadingMore || wallItems.size >= totalWorks) return
        val version = wallQueryVersion
        val nextPage = currentPage + 1
        val filter = selectedFilter
        val genre = selectedGenre
        val sort = selectedSort
        val sortDir = if (selectedSortDescending) "desc" else "asc"
        wallJob = viewModelScope.launch {
            isWallLoadingMore = true
            wallError = null
            try {
                val api = WebMusicNetwork.createApi(tm)
                val resp = withContext(Dispatchers.IO) {
                    api.getVideoWorks(
                        workType = filter.apiWorkType,
                        genre = genre,
                        minScore = filter.apiMinScore,
                        sortBy = sort.apiSortBy,
                        sortDirection = sortDir,
                        page = nextPage,
                        pageSize = WALL_PAGE_SIZE
                    )
                }
                if (isActive && version == wallQueryVersion) {
                    val existingIds = wallItems.mapTo(HashSet()) { it.id }
                    wallItems.addAll(resp.items.filter { existingIds.add(it.id) })
                    totalWorks = resp.total
                    currentPage = resp.page
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && version == wallQueryVersion) {
                    wallError = "加载更多失败：${e.message ?: "请重试"}"
                }
            } finally {
                if (isActive && version == wallQueryVersion) {
                    isWallLoadingMore = false
                }
            }
        }
    }

    fun openWorkDetail(workId: Int) {
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) return
        detailJob?.cancel()
        val version = ++detailQueryVersion
        activeWorkId = workId
        activeDetail = null
        detailError = null
        isDetailLoading = true
        detailJob = viewModelScope.launch {
            try {
                val api = WebMusicNetwork.createApi(tm)
                val detail = withContext(Dispatchers.IO) { api.getVideoWorkDetail(workId) }
                if (isActive && version == detailQueryVersion) {
                    activeDetail = detail
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && version == detailQueryVersion) {
                    detailError = "加载影视详情失败：${e.message ?: "请检查网络"}"
                }
            } finally {
                if (isActive && version == detailQueryVersion) {
                    isDetailLoading = false
                }
            }
        }
    }

    fun retryActiveDetail() {
        activeWorkId?.let { openWorkDetail(it) }
    }

    fun dismissWorkDetail() {
        detailJob?.cancel()
        detailQueryVersion++
        activeWorkId = null
        activeDetail = null
        detailError = null
        isDetailLoading = false
    }

    fun openPerson(name: String, initialRole: PersonRoleFilter = PersonRoleFilter.ALL, profile: VideoWorkPersonDto? = null) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        // 若从详情页点演员进入，先收起详情页，再展示人物页，用户点新作品可无缝进新详情
        dismissWorkDetail()
        activePersonName = clean
        activePersonRole = initialRole
        activePersonProfile = profile
        loadPersonWorks(clean, initialRole)
    }

    fun selectPersonRole(role: PersonRoleFilter) {
        val name = activePersonName ?: return
        if (activePersonRole == role) return
        activePersonRole = role
        loadPersonWorks(name, role)
    }

    fun retryPersonWorks() {
        val name = activePersonName ?: return
        loadPersonWorks(name, activePersonRole)
    }

    fun dismissPerson() {
        personJob?.cancel()
        personQueryVersion++
        activePersonName = null
        activePersonRole = PersonRoleFilter.ALL
        personWorks = emptyList()
        personTotalWorks = 0
        personPage = 1
        isPersonLoading = false
        isPersonLoadingMore = false
        personError = null
        activePersonProfile = null
    }

    fun loadMorePersonWorks() {
        val tm = tokenManager ?: return
        val name = activePersonName ?: return
        if (tm.token.isNullOrBlank()) return
        if (isPersonLoading || isPersonLoadingMore || personWorks.size >= personTotalWorks) return
        val role = activePersonRole
        val nextPage = personPage + 1
        val version = personQueryVersion
        personJob = viewModelScope.launch {
            isPersonLoadingMore = true
            personError = null
            try {
                val api = WebMusicNetwork.createApi(tm)
                val resp = withContext(Dispatchers.IO) {
                    api.getVideoWorks(
                        person = name,
                        role = role.apiValue,
                        exactPerson = true,
                        sortBy = VideoWorkSortOption.COMPOSITE.apiSortBy,
                        sortDirection = "desc",
                        page = nextPage,
                        pageSize = PERSON_PAGE_SIZE
                    )
                }
                if (isActive && version == personQueryVersion) {
                    val existing = personWorks.mapTo(HashSet()) { it.id }
                    personWorks = personWorks + resp.items.filter { existing.add(it.id) }
                    personTotalWorks = resp.total
                    personPage = resp.page
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && version == personQueryVersion) {
                    personError = "加载更多作品失败：${e.message ?: "请重试"}"
                }
            } finally {
                if (isActive && version == personQueryVersion) {
                    isPersonLoadingMore = false
                }
            }
        }
    }

    private fun loadPersonWorks(name: String, role: PersonRoleFilter) {
        val tm = tokenManager ?: return
        if (tm.token.isNullOrBlank()) return
        personJob?.cancel()
        val version = ++personQueryVersion
        personWorks = emptyList()
        personTotalWorks = 0
        personPage = 1
        personError = null
        isPersonLoading = true
        isPersonLoadingMore = false
        personJob = viewModelScope.launch {
            try {
                val api = WebMusicNetwork.createApi(tm)
                val resp = withContext(Dispatchers.IO) {
                    api.getVideoWorks(
                        person = name,
                        role = role.apiValue,
                        exactPerson = true,
                        sortBy = VideoWorkSortOption.COMPOSITE.apiSortBy,
                        sortDirection = "desc",
                        page = 1,
                        pageSize = PERSON_PAGE_SIZE
                    )
                }
                if (isActive && version == personQueryVersion) {
                    personWorks = resp.items
                    personTotalWorks = resp.total
                    personPage = resp.page
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && version == personQueryVersion) {
                    personError = "加载人物作品失败：${e.message ?: "请检查网络"}"
                }
            } finally {
                if (isActive && version == personQueryVersion) {
                    isPersonLoading = false
                }
            }
        }
    }
}
