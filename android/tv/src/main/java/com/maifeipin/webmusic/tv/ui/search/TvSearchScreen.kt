package com.maifeipin.webmusic.tv.ui.search

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.PersonRoleFilter
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.VideoWorkPersonDto
import com.maifeipin.webmusic.core.network.VideoWorkSummaryDto
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvContextMenuDialog
import com.maifeipin.webmusic.tv.ui.components.TvEmptyOrErrorCard
import com.maifeipin.webmusic.tv.ui.components.TvLoadingPane
import com.maifeipin.webmusic.tv.ui.components.TvMenuActionItem
import com.maifeipin.webmusic.tv.ui.components.TvMusicRow
import com.maifeipin.webmusic.tv.ui.components.TvVideoCardFormatter
import com.maifeipin.webmusic.tv.ui.components.TvVideoListRow
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.focus.TvFocusMemory
import com.maifeipin.webmusic.tv.ui.focus.TvFocusSnapshot
import com.maifeipin.webmusic.tv.ui.focus.TvRestoreListFocusEffect
import com.maifeipin.webmusic.tv.ui.focus.rememberTvItemFocusRegistry
import com.maifeipin.webmusic.tv.ui.focus.tvFocusItem
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvPreferences
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.tv.ui.video.TvPagingFooterButton
import com.maifeipin.webmusic.tv.ui.video.TvWorkPosterCard
import com.maifeipin.webmusic.ui.host.WebMusicHostState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class TvSearchFilter(val label: String, val apiMediaType: String) {
    ALL("全部", "all"),
    VIDEO("视频", "video"),
    AUDIO("音乐", "audio")
}

/**
 * 提升至 TvAuthenticatedShell 级常驻的 TV 搜索状态托管器：
 * 确保「搜索 → 定位目录 → 播放 → 返回目录 → 返回搜索」整条链路中，搜索关键词、类型筛选、已加载结果与滚动位置绝不因切页离开组合而丢失。
 */
@Stable
class TvSearchStateHolder(
    private val scope: CoroutineScope,
    private val tvPrefs: TvPreferences
) {
    var queryText by mutableStateOf("")
    var submittedQuery by mutableStateOf("")
        private set
    var filter by mutableStateOf(TvSearchFilter.ALL)
        private set
    var recentSearches by mutableStateOf(tvPrefs.getRecentSearches())
        private set

    var results by mutableStateOf<List<MediaFileDto>>(emptyList())
        private set
    var matchedPeople by mutableStateOf<List<VideoWorkPersonDto>>(emptyList())
        private set
    var matchedWorks by mutableStateOf<List<VideoWorkSummaryDto>>(emptyList())
        private set
    var total by mutableIntStateOf(0)
        private set
    var page by mutableIntStateOf(1)
        private set
    var isLoading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    private var queryVersion by mutableLongStateOf(0L)
    private var activeJob: Job? = null

    fun selectFilter(nextFilter: TvSearchFilter, tokenManager: TokenManager) {
        if (filter == nextFilter) return
        filter = nextFilter
        if (submittedQuery.isNotBlank()) {
            executeSearch(submittedQuery, nextPage = 1, append = false, tokenManager = tokenManager, selectedFilter = nextFilter)
        }
    }

    fun executeSearch(
        term: String,
        nextPage: Int,
        append: Boolean,
        tokenManager: TokenManager,
        selectedFilter: TvSearchFilter = filter
    ) {
        val clean = term.trim()
        if (clean.isEmpty()) {
            clearResultsOnly()
            return
        }
        if (!append) {
            queryText = clean
            recentSearches = tvPrefs.recordRecentSearch(clean)
            submittedQuery = clean
        }
        activeJob?.cancel()
        val version = ++queryVersion
        activeJob = scope.launch {
            isLoading = true
            error = null
            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                val resp = withContext(Dispatchers.IO) {
                    api.getMediaFiles(
                        page = nextPage,
                        pageSize = 40,
                        search = clean,
                        mediaType = selectedFilter.apiMediaType
                    )
                }
                val metaPeople = if (!append && selectedFilter != TvSearchFilter.AUDIO) {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            api.getVideoWorkPeople(query = clean, role = "any", limit = 10).items
                        }
                    }.getOrDefault(emptyList())
                } else matchedPeople
                val metaWorks = if (!append && selectedFilter != TvSearchFilter.AUDIO) {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            api.getVideoWorks(tag = clean, sortBy = "composite", sortDirection = "desc", page = 1, pageSize = 12).items
                        }
                    }.getOrDefault(emptyList())
                } else matchedWorks
                if (version == queryVersion) {
                    total = resp.total
                    page = nextPage
                    if (!append) {
                        matchedPeople = metaPeople
                        matchedWorks = metaWorks
                    }
                    results = if (append) {
                        val seen = results.map { it.id }.toHashSet()
                        results + resp.files.filter { seen.add(it.id) }
                    } else {
                        resp.files
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (version == queryVersion) {
                    error = "搜索失败：${e.message ?: "请检查网络"}"
                }
            } finally {
                if (version == queryVersion) {
                    isLoading = false
                }
            }
        }
    }

    fun clearResultsOnly() {
        activeJob?.cancel()
        queryVersion++
        results = emptyList()
        matchedPeople = emptyList()
        matchedWorks = emptyList()
        total = 0
        page = 1
        error = null
        submittedQuery = ""
        isLoading = false
    }

    fun clearQueryAndResults() {
        queryText = ""
        clearResultsOnly()
    }

    fun clearRecentSearches() {
        tvPrefs.clearRecentSearches()
        recentSearches = emptyList()
    }

    fun resetOnSessionCleared() {
        clearQueryAndResults()
        filter = TvSearchFilter.ALL
        recentSearches = tvPrefs.getRecentSearches()
    }
}

/**
 * TV 全局搜索与精确目录定位页（阶段 3.1E-2.1 完整返回闭环版）：
 * - 搜索状态由 [searchState] 在壳层常驻保存，从搜索「定位目录」进入目录、播放、退回目录、再按返回键可原样回到搜索结果与原焦点；
 * - 支持最近搜索历史一键复用、全部 / 视频 / 音乐过滤、真分页加载与竞态版本隔离。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvSearchScreen(
    host: WebMusicHostState,
    searchState: TvSearchStateHolder,
    focusMemory: TvFocusMemory,
    firstFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onLocateVideoInDirectory: (MediaFileDto) -> Unit,
    onLocateAudioInDirectory: (MediaFileDto) -> Unit,
    onOpenWorkDetail: (Int) -> Unit = {},
    onOpenPerson: (VideoWorkPersonDto, PersonRoleFilter) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val typography = TvTheme.typography
    val keyboardController = LocalSoftwareKeyboardController.current

    var menuItem by remember { mutableStateOf<MediaFileDto?>(null) }

    val listState = rememberLazyListState()
    val registry = rememberTvItemFocusRegistry()
    val routeKey = "tv_search_results"

    val results = searchState.results
    val resultKeys = remember(results) { results.map { "sr_${it.id}" } }

    TvRestoreListFocusEffect(
        restoreToken = focusRestoreToken,
        listState = listState,
        itemKeys = resultKeys,
        snapshot = focusMemory.get(routeKey),
        registry = registry,
        fallbackRequester = firstFocusRequester,
        enabled = results.isNotEmpty() && host.video.activeSong == null
    )

    LaunchedEffect(Unit) {
        if (results.isEmpty()) {
            runCatching { firstFocusRequester.requestFocus() }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 搜索输入栏 + 立即搜索 + 清空
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedTextField(
                value = searchState.queryText,
                onValueChange = { searchState.queryText = it },
                singleLine = true,
                textStyle = typography.cardTitle,
                placeholder = {
                    Text(
                        text = "输入片名、歌名、歌手或目录关键词...",
                        style = typography.subtitle.copy(color = TvColors.TextMuted)
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = null,
                        tint = TvColors.AccentGreen,
                        modifier = Modifier.size(26.dp)
                    )
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = TvColors.FocusBorder,
                    unfocusedBorderColor = TvColors.SubtleBorder,
                    focusedContainerColor = TvColors.Surface,
                    unfocusedContainerColor = TvColors.Surface,
                    cursorColor = TvColors.AccentGreen,
                    focusedTextColor = TvColors.TextPrimary,
                    unfocusedTextColor = TvColors.TextPrimary
                ),
                shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        keyboardController?.hide()
                        searchState.executeSearch(searchState.queryText, nextPage = 1, append = false, tokenManager = host.auth.tokenManager)
                    }
                ),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(firstFocusRequester)
                    .focusProperties { left = leftRailFocusRequester }
            )

            TvFocusButton(
                text = "搜索",
                isPrimary = true,
                onClick = {
                    keyboardController?.hide()
                    searchState.executeSearch(searchState.queryText, nextPage = 1, append = false, tokenManager = host.auth.tokenManager)
                }
            )

            if (searchState.queryText.isNotEmpty()) {
                TvActionChip(
                    label = "清空",
                    icon = Icons.Default.Clear,
                    onClick = { searchState.clearQueryAndResults() }
                )
            }
        }

        // 类型过滤胶囊
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvSearchFilter.values().forEachIndexed { idx, f ->
                    TvActionChip(
                        label = f.label,
                        selected = searchState.filter == f,
                        modifier = Modifier.focusProperties {
                            if (idx == 0) left = leftRailFocusRequester
                        },
                        onClick = { searchState.selectFilter(f, host.auth.tokenManager) }
                    )
                }
            }
            if (searchState.submittedQuery.isNotBlank()) {
                Text(
                    text = "「${searchState.submittedQuery}」共 ${searchState.total} 条结果 · 菜单键可定位目录",
                    style = typography.subtitle.copy(color = TvColors.TextMuted)
                )
            }
        }

        // 最近搜索历史
        if (searchState.recentSearches.isNotEmpty() && (searchState.submittedQuery.isBlank() || results.isEmpty())) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.History,
                            contentDescription = null,
                            tint = TvColors.AccentGreen,
                            modifier = Modifier.size(22.dp)
                        )
                        Text(text = "最近搜索", style = typography.sectionTitle)
                    }
                    TvActionChip(
                        label = "清空历史",
                        onClick = { searchState.clearRecentSearches() }
                    )
                }

                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                ) {
                    itemsIndexed(searchState.recentSearches, key = { _, q -> "hist_$q" }) { idx, term ->
                        TvActionChip(
                            label = term,
                            modifier = Modifier.focusProperties {
                                if (idx == 0) left = leftRailFocusRequester
                            },
                            onClick = {
                                searchState.executeSearch(term, nextPage = 1, append = false, tokenManager = host.auth.tokenManager)
                            }
                        )
                    }
                }
            }
        }

        // 结果区域
        when {
            searchState.isLoading && results.isEmpty() -> TvLoadingPane("正在全库搜索「${searchState.submittedQuery}」...")
            searchState.error != null && results.isEmpty() -> {
                TvEmptyOrErrorCard(
                    title = "搜索失败",
                    subtitle = searchState.error ?: "请检查网络",
                    actionLabel = "重试",
                    isError = true,
                    onAction = {
                        searchState.executeSearch(searchState.submittedQuery, nextPage = 1, append = false, tokenManager = host.auth.tokenManager)
                    }
                )
            }
            searchState.submittedQuery.isNotBlank() && results.isEmpty() && searchState.matchedPeople.isEmpty() && searchState.matchedWorks.isEmpty() -> {
                TvEmptyOrErrorCard(
                    title = "未找到相关内容",
                    subtitle = "尝试更换关键词（支持片名、导演、演员、分类标签、歌名或歌手），或将筛选切换为「全部」",
                    actionLabel = if (searchState.filter != TvSearchFilter.ALL) "切到全部" else null,
                    onAction = if (searchState.filter != TvSearchFilter.ALL) {
                        { searchState.selectFilter(TvSearchFilter.ALL, host.auth.tokenManager) }
                    } else null
                )
            }
            searchState.submittedQuery.isBlank() -> {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = TvColors.Surface,
                    border = BorderStroke(1.dp, TvColors.SubtleBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(text = "全库跨源检索", style = typography.sectionTitle)
                        Text(
                            text = "支持按片名、导演（如 诺兰）、演员（如 周星驰）、分类标签（如 科幻 / 悬疑 / 玄幻）、国家、歌手或文件名搜索。点击人物可严格区分「导演作品」与「参演作品」。",
                            style = typography.subtitle
                        )
                    }
                }
            }
            else -> {
                val audioOnlyList = remember(results) { results.filter { !it.isVideo() } }
                val currentPlayingId = host.audio.currentMediaItem?.mediaId?.toIntOrNull()

                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 44.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    // 影视人物分区（导演 / 演员动态检索）
                    if (searchState.matchedPeople.isNotEmpty()) {
                        item(key = "sr_people_section") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = "影视人物（${searchState.matchedPeople.size}）",
                                    style = typography.sectionTitle
                                )
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    itemsIndexed(searchState.matchedPeople, key = { _, p -> "p_${p.name}" }) { _, person ->
                                        val desc = buildString {
                                            append(person.name)
                                            if (person.directorCount > 0 || person.actorCount > 0) {
                                                append(" · ")
                                                if (person.directorCount > 0) append("导${person.directorCount}")
                                                if (person.directorCount > 0 && person.actorCount > 0) append(" ")
                                                if (person.actorCount > 0) append("演${person.actorCount}")
                                            }
                                        }
                                        TvActionChip(
                                            label = desc,
                                            onClick = { onOpenPerson(person, PersonRoleFilter.ALL) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 影视作品标签/标题命中分区
                    if (searchState.matchedWorks.isNotEmpty()) {
                        item(key = "sr_works_section") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = "相关影视作品（${searchState.matchedWorks.size}）",
                                    style = typography.sectionTitle
                                )
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    itemsIndexed(searchState.matchedWorks, key = { _, w -> "sw_${w.id}" }) { _, work ->
                                        TvWorkPosterCard(
                                            work = work,
                                            serverUrl = host.auth.activeServerUrl,
                                            authToken = host.auth.tokenManager.token,
                                            modifier = Modifier.width(146.dp),
                                            onClick = { onOpenWorkDetail(work.id) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (results.isNotEmpty() && (searchState.matchedPeople.isNotEmpty() || searchState.matchedWorks.isNotEmpty())) {
                        item(key = "sr_files_header") {
                            Text(text = "NAS 文件匹配（${searchState.total}）", style = typography.sectionTitle)
                        }
                    }
                    itemsIndexed(results, key = { _, item -> "sr_${item.id}" }) { idx, item ->
                        val itemKey = "sr_${item.id}"
                        if (item.isVideo()) {
                            val display = remember(item.id, item.title, host.auth.activeServerUrl) {
                                TvVideoCardFormatter.formatMedia(item, host.auth.activeServerUrl)
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                TvVideoListRow(
                                    display = display,
                                    watchRecord = host.library.videoViewModel.watchRecordsById[item.id],
                                    modifier = Modifier
                                        .weight(1f)
                                        .tvFocusItem(registry, itemKey)
                                        .focusProperties { left = leftRailFocusRequester },
                                    onFocused = {
                                        registry.markFocused(itemKey)
                                        focusMemory.save(
                                            TvFocusSnapshot(
                                                routeKey = routeKey,
                                                itemKey = itemKey,
                                                itemIndex = idx,
                                                firstVisibleIndex = listState.firstVisibleItemIndex,
                                                scrollOffset = listState.firstVisibleItemScrollOffset
                                            )
                                        )
                                        if (idx >= results.size - 6 && results.size < searchState.total && searchState.error == null && !searchState.isLoading) {
                                            searchState.executeSearch(searchState.submittedQuery, nextPage = searchState.page + 1, append = true, tokenManager = host.auth.tokenManager)
                                        }
                                    },
                                    onMenuAction = { menuItem = item },
                                    onClick = {
                                        host.video.openVideo(
                                            song = item,
                                            candidates = listOf(item),
                                            playbackContext = VideoPlaybackContext.forMediaItem(item)
                                        )
                                    }
                                )
                                TvActionChip(
                                    label = "定位目录",
                                    icon = Icons.Default.FolderOpen,
                                    onFocused = {
                                        // 聚焦右侧「定位目录」按钮时也同步记忆当前行，确保返回时落回此条目
                                        focusMemory.save(
                                            TvFocusSnapshot(
                                                routeKey = routeKey,
                                                itemKey = itemKey,
                                                itemIndex = idx,
                                                firstVisibleIndex = listState.firstVisibleItemIndex,
                                                scrollOffset = listState.firstVisibleItemScrollOffset
                                            )
                                        )
                                    },
                                    onClick = {
                                        focusMemory.save(
                                            TvFocusSnapshot(
                                                routeKey = routeKey,
                                                itemKey = itemKey,
                                                itemIndex = idx,
                                                firstVisibleIndex = listState.firstVisibleItemIndex,
                                                scrollOffset = listState.firstVisibleItemScrollOffset
                                            )
                                        )
                                        onLocateVideoInDirectory(item)
                                    }
                                )
                            }
                        } else {
                            TvMusicRow(
                                song = item,
                                serverUrl = host.auth.activeServerUrl,
                                isCurrent = currentPlayingId == item.id,
                                isPlaying = currentPlayingId == item.id && host.audio.isPlaying,
                                isFavorite = host.library.favoriteSongIds.contains(item.id),
                                modifier = Modifier
                                    .tvFocusItem(registry, itemKey)
                                    .focusProperties { left = leftRailFocusRequester },
                                onFocused = {
                                    registry.markFocused(itemKey)
                                    focusMemory.save(
                                        TvFocusSnapshot(
                                            routeKey = routeKey,
                                            itemKey = itemKey,
                                            itemIndex = idx,
                                            firstVisibleIndex = listState.firstVisibleItemIndex,
                                            scrollOffset = listState.firstVisibleItemScrollOffset
                                        )
                                    )
                                    if (idx >= results.size - 6 && results.size < searchState.total && searchState.error == null && !searchState.isLoading) {
                                        searchState.executeSearch(searchState.submittedQuery, nextPage = searchState.page + 1, append = true, tokenManager = host.auth.tokenManager)
                                    }
                                },
                                onMenuAction = { menuItem = item },
                                onClick = {
                                    val audioIdx = audioOnlyList.indexOfFirst { it.id == item.id }.coerceAtLeast(0)
                                    host.audio.onPlaySongFromList(audioOnlyList, audioIdx)
                                }
                            )
                        }
                    }

                    if (results.size < searchState.total || searchState.error != null) {
                        item(key = "sr_more") {
                            TvPagingFooterButton(
                                isLoading = searchState.isLoading,
                                error = searchState.error,
                                loaded = results.size,
                                total = searchState.total,
                                onLoadMore = {
                                    searchState.executeSearch(searchState.submittedQuery, nextPage = searchState.page + 1, append = true, tokenManager = host.auth.tokenManager)
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    menuItem?.let { item ->
        val isFav = host.library.favoriteSongIds.contains(item.id)
        TvContextMenuDialog(
            title = item.title ?: "媒体 #${item.id}",
            subtitle = item.parentPath ?: item.filePath,
            actions = buildList {
                if (item.isVideo()) {
                    add(
                        TvMenuActionItem("立即播放", "按实际所在目录自动匹配选集连播") {
                            host.video.openVideo(
                                song = item,
                                candidates = listOf(item),
                                playbackContext = VideoPlaybackContext.forMediaItem(item)
                            )
                        }
                    )
                    add(
                        TvMenuActionItem("定位到所在目录", "打开所属文件夹并自动定位到该剧集") {
                            onLocateVideoInDirectory(item)
                        }
                    )
                } else {
                    add(
                        TvMenuActionItem("下一首播放") {
                            host.audio.onPlayNextSong(item)
                        }
                    )
                    add(
                        TvMenuActionItem("定位到所在音频目录") {
                            onLocateAudioInDirectory(item)
                        }
                    )
                }
                add(
                    TvMenuActionItem(if (isFav) "取消收藏" else "加入收藏") {
                        host.library.toggleFavorite(item.id)
                        Toast.makeText(
                            context,
                            if (isFav) "已取消收藏" else "已加入收藏",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                )
            },
            onDismiss = { menuItem = null }
        )
    }
}
