package com.maifeipin.webmusic.tv.ui.favorites

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvContextMenuDialog
import com.maifeipin.webmusic.tv.ui.components.TvEmptyOrErrorCard
import com.maifeipin.webmusic.tv.ui.components.TvLoadingPane
import com.maifeipin.webmusic.tv.ui.components.TvMenuActionItem
import com.maifeipin.webmusic.tv.ui.components.TvMusicRow
import com.maifeipin.webmusic.tv.ui.components.TvVideoCardFormatter
import com.maifeipin.webmusic.tv.ui.components.TvVideoPosterCard
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.focus.TvFocusMemory
import com.maifeipin.webmusic.tv.ui.focus.TvFocusSnapshot
import com.maifeipin.webmusic.tv.ui.focus.TvRestoreGridFocusEffect
import com.maifeipin.webmusic.tv.ui.focus.TvRestoreListFocusEffect
import com.maifeipin.webmusic.tv.ui.focus.rememberTvItemFocusRegistry
import com.maifeipin.webmusic.tv.ui.focus.tvFocusItem
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.tv.ui.video.TvPagingFooterButton
import com.maifeipin.webmusic.ui.host.WebMusicHostState

enum class TvFavoritesSubTab(val label: String) {
    FAV_MUSIC("收藏音乐"),
    FAV_VIDEO("收藏视频"),
    RECENT_HISTORY("最近播放")
}

/**
 * TV 收藏与最近播放历史页（阶段 3.1E-2）：
 * - 收藏音乐 / 收藏视频 / 最近播放三段切换，真分页加载且失败不循环自动重试；
 * - 收藏音乐与最近播放支持「播放全部」（直连后台完整滑动窗口队列）；
 * - 收藏视频支持等高大卡片浏览、直接播放、菜单定位目录与取消收藏；
 * - 完整焦点记忆与返回恢复。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvFavoritesScreen(
    host: WebMusicHostState,
    focusMemory: TvFocusMemory,
    firstFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onLocateVideoInDirectory: (MediaFileDto) -> Unit,
    onLocateAudioInDirectory: (MediaFileDto) -> Unit
) {
    val context = LocalContext.current
    var activeSubTab by rememberSaveable { mutableStateOf(TvFavoritesSubTab.FAV_MUSIC) }
    var menuItem by remember { mutableStateOf<MediaFileDto?>(null) }

    LaunchedEffect(activeSubTab, host.auth.isAuthenticated) {
        if (!host.auth.isAuthenticated) return@LaunchedEffect
        when (activeSubTab) {
            TvFavoritesSubTab.FAV_MUSIC,
            TvFavoritesSubTab.FAV_VIDEO -> host.library.loadFavoritesList(forceRefresh = false)
            TvFavoritesSubTab.RECENT_HISTORY -> host.library.loadHistoryList(forceRefresh = false)
        }
    }

    val favState = host.library.favoritesState
    val histState = host.library.historyState
    val allFavDtos = remember(favState.items) { favState.items.mapNotNull { it.mediaFile?.toMediaFileDto() } }
    val favAudioDtos = remember(allFavDtos) { allFavDtos.filter { !it.isVideo() } }
    val favVideoDtos = remember(allFavDtos) { allFavDtos.filter { it.isVideo() } }
    val historyAudioDtos = remember(histState.items) {
        histState.items.mapNotNull { it.mediaFile?.toMediaFileDto() }.filter { !it.isVideo() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 顶部子页签 + 播放全部 + 刷新
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvFavoritesSubTab.values().forEachIndexed { idx, tab ->
                    TvActionChip(
                        label = tab.label,
                        selected = activeSubTab == tab,
                        modifier = Modifier
                            .then(if (idx == 0) Modifier.focusRequester(firstFocusRequester) else Modifier)
                            .focusProperties { if (idx == 0) left = leftRailFocusRequester },
                        onClick = { activeSubTab = tab }
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (activeSubTab == TvFavoritesSubTab.FAV_MUSIC && favAudioDtos.isNotEmpty()) {
                    TvFocusButton(
                        text = "播放全部收藏",
                        isPrimary = true,
                        leadingIcon = {
                            Icon(Icons.Default.PlayArrow, null, tint = Color.Black, modifier = Modifier.size(22.dp))
                        },
                        onClick = { host.audio.onPlayFavoritesQueue(favAudioDtos, null) }
                    )
                } else if (activeSubTab == TvFavoritesSubTab.RECENT_HISTORY && historyAudioDtos.isNotEmpty()) {
                    TvFocusButton(
                        text = "播放全部历史",
                        isPrimary = true,
                        leadingIcon = {
                            Icon(Icons.Default.PlayArrow, null, tint = Color.Black, modifier = Modifier.size(22.dp))
                        },
                        onClick = { host.audio.onPlayHistoryQueue(historyAudioDtos, null) }
                    )
                }
                TvActionChip(
                    label = "刷新",
                    icon = Icons.Default.Refresh,
                    onClick = {
                        if (activeSubTab == TvFavoritesSubTab.RECENT_HISTORY) {
                            host.library.loadHistoryList(forceRefresh = true)
                        } else {
                            host.library.loadFavoritesList(forceRefresh = true)
                        }
                    }
                )
            }
        }

        when (activeSubTab) {
            TvFavoritesSubTab.FAV_MUSIC -> {
                TvPagedMusicCollectionPane(
                    host = host,
                    songs = favAudioDtos,
                    total = favState.total,
                    loadedRawCount = favState.items.size,
                    isLoading = favState.isInitialLoading,
                    isLoadingMore = favState.isLoadingMore,
                    hasMore = favState.hasMore,
                    error = favState.error,
                    emptyTitle = "暂无收藏的音乐",
                    emptySubtitle = "在曲库或播放器中收藏歌曲后，会集中展示在这里",
                    routeKey = "tv_fav_music",
                    focusMemory = focusMemory,
                    firstFocusRequester = firstFocusRequester,
                    leftRailFocusRequester = leftRailFocusRequester,
                    focusRestoreToken = focusRestoreToken,
                    onRetry = { host.library.loadFavoritesList(forceRefresh = true) },
                    onLoadMore = { host.library.loadMoreFavorites() },
                    onPlaySong = { song -> host.audio.onPlayFavoritesQueue(favAudioDtos, song.id) },
                    onMenuSong = { menuItem = it }
                )
            }
            TvFavoritesSubTab.FAV_VIDEO -> {
                TvFavoriteVideosPane(
                    host = host,
                    videos = favVideoDtos,
                    total = favState.total,
                    loadedRawCount = favState.items.size,
                    isLoading = favState.isInitialLoading,
                    isLoadingMore = favState.isLoadingMore,
                    hasMore = favState.hasMore,
                    error = favState.error,
                    focusMemory = focusMemory,
                    firstFocusRequester = firstFocusRequester,
                    leftRailFocusRequester = leftRailFocusRequester,
                    focusRestoreToken = focusRestoreToken,
                    onRetry = { host.library.loadFavoritesList(forceRefresh = true) },
                    onLoadMore = { host.library.loadMoreFavorites() },
                    onMenuVideo = { menuItem = it }
                )
            }
            TvFavoritesSubTab.RECENT_HISTORY -> {
                TvPagedMusicCollectionPane(
                    host = host,
                    songs = historyAudioDtos,
                    total = histState.total,
                    loadedRawCount = histState.items.size,
                    isLoading = histState.isInitialLoading,
                    isLoadingMore = histState.isLoadingMore,
                    hasMore = histState.hasMore,
                    error = histState.error,
                    emptyTitle = "暂无最近播放历史",
                    emptySubtitle = "播放音乐满 3 秒后将自动记入最近播放",
                    routeKey = "tv_recent_history",
                    focusMemory = focusMemory,
                    firstFocusRequester = firstFocusRequester,
                    leftRailFocusRequester = leftRailFocusRequester,
                    focusRestoreToken = focusRestoreToken,
                    onRetry = { host.library.loadHistoryList(forceRefresh = true) },
                    onLoadMore = { host.library.loadMoreHistory() },
                    onPlaySong = { song -> host.audio.onPlayHistoryQueue(historyAudioDtos, song.id) },
                    onMenuSong = { menuItem = it }
                )
            }
        }
    }

    menuItem?.let { item ->
        val isFav = host.library.favoriteSongIds.contains(item.id)
        TvContextMenuDialog(
            title = item.title ?: "媒体 #${item.id}",
            subtitle = item.parentPath ?: item.artist ?: item.filePath,
            actions = buildList {
                if (item.isVideo()) {
                    add(
                        TvMenuActionItem("立即播放") {
                            host.video.openVideo(
                                song = item,
                                candidates = listOf(item),
                                playbackContext = VideoPlaybackContext.forMediaItem(item)
                            )
                        }
                    )
                    add(
                        TvMenuActionItem("定位到所在目录") {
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
                    TvMenuActionItem(if (isFav) "取消收藏" else "加入收藏", isDanger = isFav) {
                        host.library.toggleFavorite(item.id)
                        Toast.makeText(context, if (isFav) "已取消收藏" else "已加入收藏", Toast.LENGTH_SHORT).show()
                    }
                )
            },
            onDismiss = { menuItem = null }
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvPagedMusicCollectionPane(
    host: WebMusicHostState,
    songs: List<MediaFileDto>,
    total: Int,
    loadedRawCount: Int,
    isLoading: Boolean,
    isLoadingMore: Boolean,
    hasMore: Boolean,
    error: String?,
    emptyTitle: String,
    emptySubtitle: String,
    routeKey: String,
    focusMemory: TvFocusMemory,
    firstFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onPlaySong: (MediaFileDto) -> Unit,
    onMenuSong: (MediaFileDto) -> Unit
) {
    val currentId = host.audio.currentMediaItem?.mediaId?.toIntOrNull()
    val listState = rememberLazyListState()
    val registry = rememberTvItemFocusRegistry()
    val itemKeys = remember(songs) { songs.map { "${routeKey}_${it.id}" } }

    TvRestoreListFocusEffect(
        restoreToken = focusRestoreToken,
        listState = listState,
        itemKeys = itemKeys,
        snapshot = focusMemory.get(routeKey),
        registry = registry,
        fallbackRequester = firstFocusRequester,
        enabled = songs.isNotEmpty()
    )

    when {
        isLoading && songs.isEmpty() -> TvLoadingPane("正在加载...")
        error != null && songs.isEmpty() -> TvEmptyOrErrorCard(
            title = "加载失败",
            subtitle = error,
            actionLabel = "重试",
            isError = true,
            onAction = onRetry
        )
        songs.isEmpty() -> TvEmptyOrErrorCard(
            title = emptyTitle,
            subtitle = emptySubtitle,
            actionLabel = if (hasMore) "加载下一页" else "刷新",
            icon = if (routeKey.contains("history")) Icons.Default.History else Icons.Default.Star,
            onAction = if (hasMore) onLoadMore else onRetry
        )
        else -> {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(top = 4.dp, bottom = 44.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(songs, key = { _, s -> "${routeKey}_${s.id}" }) { idx, song ->
                    val itemKey = "${routeKey}_${song.id}"
                    TvMusicRow(
                        song = song,
                        serverUrl = host.auth.activeServerUrl,
                        isCurrent = currentId == song.id,
                        isPlaying = currentId == song.id && host.audio.isPlaying,
                        isFavorite = host.library.favoriteSongIds.contains(song.id),
                        indexLabel = "${idx + 1}",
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
                            if (idx >= songs.size - 8 && hasMore && !isLoadingMore && error == null) {
                                onLoadMore()
                            }
                        },
                        onMenuAction = { onMenuSong(song) },
                        onClick = { onPlaySong(song) }
                    )
                }

                if (hasMore || error != null) {
                    item(key = "${routeKey}_more") {
                        TvPagingFooterButton(
                            isLoading = isLoadingMore,
                            error = error,
                            loaded = loadedRawCount,
                            total = maxOf(total, loadedRawCount),
                            onLoadMore = onLoadMore
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvFavoriteVideosPane(
    host: WebMusicHostState,
    videos: List<MediaFileDto>,
    total: Int,
    loadedRawCount: Int,
    isLoading: Boolean,
    isLoadingMore: Boolean,
    hasMore: Boolean,
    error: String?,
    focusMemory: TvFocusMemory,
    firstFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onMenuVideo: (MediaFileDto) -> Unit
) {
    val layout = TvTheme.layout
    val watchById = host.library.videoViewModel.watchRecordsById
    val gridState = rememberLazyGridState()
    val registry = rememberTvItemFocusRegistry()
    val routeKey = "tv_fav_video"
    val itemKeys = remember(videos) { videos.map { "fv_${it.id}" } }

    TvRestoreGridFocusEffect(
        restoreToken = focusRestoreToken,
        gridState = gridState,
        itemKeys = itemKeys,
        snapshot = focusMemory.get(routeKey),
        registry = registry,
        fallbackRequester = firstFocusRequester,
        enabled = videos.isNotEmpty() && host.video.activeSong == null
    )

    when {
        isLoading && videos.isEmpty() -> TvLoadingPane("正在加载收藏视频...")
        error != null && videos.isEmpty() -> TvEmptyOrErrorCard(
            title = "加载收藏失败",
            subtitle = error,
            actionLabel = "重试",
            isError = true,
            onAction = onRetry
        )
        videos.isEmpty() -> TvEmptyOrErrorCard(
            title = "暂无收藏的视频",
            subtitle = "在视频目录或搜索结果中按遥控器菜单键即可收藏喜爱的影片",
            actionLabel = if (hasMore) "加载更多收藏" else "刷新",
            icon = Icons.Default.Star,
            onAction = if (hasMore) onLoadMore else onRetry
        )
        else -> {
            val cols = layout.videoGridColumns
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(cols),
                contentPadding = PaddingValues(top = 6.dp, bottom = 44.dp),
                horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                verticalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(videos, key = { _, v -> "fv_${v.id}" }) { idx, video ->
                    val itemKey = "fv_${video.id}"
                    val watch = watchById[video.id]
                    val display = remember(video.id, video.title, host.auth.activeServerUrl) {
                        TvVideoCardFormatter.formatMedia(video, host.auth.activeServerUrl)
                    }
                    val badge = when {
                        watch?.status == PersistedWatchStatus.COMPLETED -> "✓ 已看完"
                        watch != null && watch.positionMs > 0L -> "看到 ${TvVideoCardFormatter.formatDurationCompact(watch.positionMs)}"
                        else -> null
                    }
                    TvVideoPosterCard(
                        display = display,
                        watchStatusBadge = badge,
                        isCompleted = watch?.status == PersistedWatchStatus.COMPLETED,
                        progressFraction = watch?.progressFraction ?: 0f,
                        modifier = Modifier
                            .tvFocusItem(registry, itemKey)
                            .focusProperties { if (idx % cols == 0) left = leftRailFocusRequester },
                        onFocused = {
                            registry.markFocused(itemKey)
                            focusMemory.save(
                                TvFocusSnapshot(
                                    routeKey = routeKey,
                                    itemKey = itemKey,
                                    itemIndex = idx,
                                    firstVisibleIndex = gridState.firstVisibleItemIndex,
                                    scrollOffset = gridState.firstVisibleItemScrollOffset
                                )
                            )
                            if (idx >= videos.size - cols * 2 && hasMore && !isLoadingMore && error == null) {
                                onLoadMore()
                            }
                        },
                        onMenuAction = { onMenuVideo(video) },
                        onClick = {
                            host.video.openVideo(
                                song = video,
                                candidates = listOf(video),
                                playbackContext = VideoPlaybackContext.forMediaItem(video)
                            )
                        }
                    )
                }

                if (hasMore || error != null) {
                    item(span = { GridItemSpan(cols) }, key = "fv_more") {
                        TvPagingFooterButton(
                            isLoading = isLoadingMore,
                            error = error,
                            loaded = loadedRawCount,
                            total = maxOf(total, loadedRawCount),
                            onLoadMore = onLoadMore
                        )
                    }
                }
            }
        }
    }
}
