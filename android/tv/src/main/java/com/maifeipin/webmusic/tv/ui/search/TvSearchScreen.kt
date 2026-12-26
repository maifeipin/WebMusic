package com.maifeipin.webmusic.tv.ui.search

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvPreferences
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.tv.ui.video.TvPagingFooterButton
import com.maifeipin.webmusic.ui.host.WebMusicHostState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class TvSearchFilter(val label: String, val apiMediaType: String?) {
    ALL("全部", null),
    VIDEO("视频", "video"),
    AUDIO("音乐", "audio")
}

/**
 * TV 全局搜索与精确目录定位页（阶段 3.1E-2 核心 P0）：
 * - 支持遥控器输入搜索 + 最近搜索历史一键复用（减少电视端反复打字）；
 * - 支持 全部 / 视频 / 音乐 过滤、真分页加载与竞态版本隔离；
 * - 视频搜索结果按实际所属目录起播，并支持一键「定位到所在目录」（即使在第 300 集也可直达目标页并落焦）；
 * - 音乐结果支持立即播放、下一首播放、收藏与定位到所在音频目录。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvSearchScreen(
    host: WebMusicHostState,
    tvPrefs: TvPreferences,
    focusMemory: TvFocusMemory,
    firstFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onLocateVideoInDirectory: (MediaFileDto) -> Unit,
    onLocateAudioInDirectory: (MediaFileDto) -> Unit
) {
    val context = LocalContext.current
    val typography = TvTheme.typography
    val scope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current

    var queryText by rememberSaveable { mutableStateOf("") }
    var submittedQuery by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(TvSearchFilter.ALL) }
    var recentSearches by remember { mutableStateOf(tvPrefs.getRecentSearches()) }

    var results by remember { mutableStateOf<List<MediaFileDto>>(emptyList()) }
    var total by remember { mutableIntStateOf(0) }
    var page by remember { mutableIntStateOf(1) }
    var isLoading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var queryVersion by remember { mutableLongStateOf(0L) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var menuItem by remember { mutableStateOf<MediaFileDto?>(null) }

    val listState = rememberLazyListState()
    val registry = rememberTvItemFocusRegistry()
    val routeKey = "tv_search_results"

    fun executeSearch(term: String, nextPage: Int, append: Boolean, selectedFilter: TvSearchFilter = filter) {
        val clean = term.trim()
        if (clean.isEmpty()) {
            activeJob?.cancel()
            results = emptyList()
            total = 0
            page = 1
            error = null
            submittedQuery = ""
            isLoading = false
            return
        }
        if (!append) {
            recentSearches = tvPrefs.recordRecentSearch(clean)
            submittedQuery = clean
        }
        activeJob?.cancel()
        val version = ++queryVersion
        activeJob = scope.launch {
            isLoading = true
            error = null
            try {
                val api = WebMusicNetwork.createApi(host.auth.tokenManager)
                val resp = withContext(Dispatchers.IO) {
                    api.getMediaFiles(
                        page = nextPage,
                        pageSize = 40,
                        search = clean,
                        mediaType = selectedFilter.apiMediaType
                    )
                }
                if (version == queryVersion) {
                    total = resp.total
                    page = nextPage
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
                value = queryText,
                onValueChange = { queryText = it },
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
                        executeSearch(queryText, nextPage = 1, append = false)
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
                    executeSearch(queryText, nextPage = 1, append = false)
                }
            )

            if (queryText.isNotEmpty()) {
                TvActionChip(
                    label = "清空",
                    icon = Icons.Default.Clear,
                    onClick = {
                        queryText = ""
                        executeSearch("", nextPage = 1, append = false)
                    }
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
                        selected = filter == f,
                        modifier = Modifier.focusProperties {
                            if (idx == 0) left = leftRailFocusRequester
                        },
                        onClick = {
                            if (filter != f) {
                                filter = f
                                if (submittedQuery.isNotBlank()) {
                                    executeSearch(submittedQuery, nextPage = 1, append = false, selectedFilter = f)
                                }
                            }
                        }
                    )
                }
            }
            if (submittedQuery.isNotBlank()) {
                Text(
                    text = "「$submittedQuery」共 $total 条结果 · 菜单键可定位目录",
                    style = typography.subtitle.copy(color = TvColors.TextMuted)
                )
            }
        }

        // 最近搜索历史（未搜索或无结果时优先展示，支持遥控器一键复用）
        if (recentSearches.isNotEmpty() && (submittedQuery.isBlank() || results.isEmpty())) {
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
                        onClick = {
                            tvPrefs.clearRecentSearches()
                            recentSearches = emptyList()
                        }
                    )
                }

                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(vertical = 4.dp)
                ) {
                    itemsIndexed(recentSearches, key = { _, q -> "hist_$q" }) { idx, term ->
                        TvActionChip(
                            label = term,
                            modifier = Modifier.focusProperties {
                                if (idx == 0) left = leftRailFocusRequester
                            },
                            onClick = {
                                queryText = term
                                executeSearch(term, nextPage = 1, append = false)
                            }
                        )
                    }
                }
            }
        }

        // 结果区域
        when {
            isLoading && results.isEmpty() -> TvLoadingPane("正在全库搜索「$submittedQuery」...")
            error != null && results.isEmpty() -> {
                TvEmptyOrErrorCard(
                    title = "搜索失败",
                    subtitle = error ?: "请检查网络",
                    actionLabel = "重试",
                    isError = true,
                    onAction = { executeSearch(submittedQuery, nextPage = 1, append = false) }
                )
            }
            submittedQuery.isNotBlank() && results.isEmpty() -> {
                TvEmptyOrErrorCard(
                    title = "未找到相关内容",
                    subtitle = "尝试更换关键词，或将筛选切换为「全部」",
                    actionLabel = if (filter != TvSearchFilter.ALL) "切到全部" else null,
                    onAction = if (filter != TvSearchFilter.ALL) {
                        {
                            filter = TvSearchFilter.ALL
                            executeSearch(submittedQuery, nextPage = 1, append = false, selectedFilter = TvSearchFilter.ALL)
                        }
                    } else null
                )
            }
            submittedQuery.isBlank() -> {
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
                            text = "支持按片名、剧集、歌手、专辑或文件名搜索。找到视频后可直接播放，或按「定位目录 / 菜单键」直达所在目录与对应集数位置（第 300 集也可一键直达）。",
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
                    contentPadding = PaddingValues(top = 4.dp, bottom = 44.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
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
                                        .focusRequester(registry.requesterFor(itemKey))
                                        .focusProperties { left = leftRailFocusRequester },
                                    onFocused = {
                                        focusMemory.save(
                                            TvFocusSnapshot(
                                                routeKey = routeKey,
                                                itemKey = itemKey,
                                                itemIndex = idx,
                                                firstVisibleIndex = listState.firstVisibleItemIndex,
                                                scrollOffset = listState.firstVisibleItemScrollOffset
                                            )
                                        )
                                        if (idx >= results.size - 6 && results.size < total && error == null && !isLoading) {
                                            executeSearch(submittedQuery, nextPage = page + 1, append = true)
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
                                    onClick = { onLocateVideoInDirectory(item) }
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
                                    .focusRequester(registry.requesterFor(itemKey))
                                    .focusProperties { left = leftRailFocusRequester },
                                onFocused = {
                                    focusMemory.save(
                                        TvFocusSnapshot(
                                            routeKey = routeKey,
                                            itemKey = itemKey,
                                            itemIndex = idx,
                                            firstVisibleIndex = listState.firstVisibleItemIndex,
                                            scrollOffset = listState.firstVisibleItemScrollOffset
                                        )
                                    )
                                    if (idx >= results.size - 6 && results.size < total && error == null && !isLoading) {
                                        executeSearch(submittedQuery, nextPage = page + 1, append = true)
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

                    if (results.size < total || error != null) {
                        item(key = "sr_more") {
                            TvPagingFooterButton(
                                isLoading = isLoading,
                                error = error,
                                loaded = results.size,
                                total = total,
                                onLoadMore = { executeSearch(submittedQuery, nextPage = page + 1, append = true) }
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
