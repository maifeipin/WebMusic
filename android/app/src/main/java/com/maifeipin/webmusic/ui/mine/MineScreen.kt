package com.maifeipin.webmusic.ui.mine

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maifeipin.webmusic.core.network.FavoriteItem
import com.maifeipin.webmusic.core.network.HistoryItem
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.PlaylistSummaryDto
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.storage.OfflineDownloadManager
import com.maifeipin.webmusic.ui.components.AudioRowTrailingActions
import com.maifeipin.webmusic.ui.components.CompactMediaBadges
import com.maifeipin.webmusic.ui.components.EmptyStateView
import com.maifeipin.webmusic.ui.components.ErrorRetryView
import com.maifeipin.webmusic.ui.components.InlineErrorBanner
import com.maifeipin.webmusic.ui.components.LoadingStateView
import com.maifeipin.webmusic.ui.components.MediaCover
import com.maifeipin.webmusic.ui.components.PlaylistDetailView
import com.maifeipin.webmusic.ui.navigation.MineSubTab
import com.maifeipin.webmusic.ui.navigation.SubTabPill
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary

/**
 * 「我的」一级页面（阶段 2）：
 * - 二级入口：最近播放（真分页） / 我的收藏（真分页） / 自建歌单；
 * - 列表项统一升级为 MediaCover 封面 + 精简行尾操作（收藏 ♥ + 更多 ⋮）；
 * - 彻底解决旧版收藏/历史固定只拉前 100 条截断问题。
 */
@Composable
fun MineScreen(
    selectedSubTab: MineSubTab,
    onSelectSubTab: (MineSubTab) -> Unit,
    tokenManager: TokenManager,
    favoriteSongIds: Set<Int>,
    favoritesState: PagedListState<FavoriteItem>,
    historyState: PagedListState<HistoryItem>,
    playlists: List<PlaylistSummaryDto>,
    isPlaylistsLoading: Boolean,
    playlistsError: String?,
    activePlaylistId: Int?,
    currentSongId: Int?,
    isPlaying: Boolean,
    offlineRefreshTrigger: Int,
    downloadStates: Map<String, Float>,
    updatedCoverUrls: Map<Int, String>,
    historyListState: LazyListState,
    favoritesListState: LazyListState,
    playlistsListState: LazyListState,
    onRefreshFavorites: () -> Unit,
    onLoadMoreFavorites: () -> Unit,
    onRefreshHistory: () -> Unit,
    onLoadMoreHistory: () -> Unit,
    onRefreshPlaylists: () -> Unit,
    onOpenPlaylist: (Int) -> Unit,
    onClosePlaylist: () -> Unit,
    onCreatePlaylistClick: () -> Unit,
    onDeletePlaylistRequest: (PlaylistSummaryDto) -> Unit,
    onPlayAudioFromList: (List<MediaFileDto>, Int) -> Unit,
    onPlayVideo: (MediaFileDto, List<MediaFileDto>, VideoPlaybackContext?) -> Unit,
    onToggleFavorite: (Int) -> Unit,
    onRemoveFavoriteItem: (Int) -> Unit,
    onStartDownload: (MediaFileDto) -> Unit,
    onCancelDownload: (MediaFileDto) -> Unit,
    onOpenSongMore: (MediaFileDto) -> Unit
) {
    val context = LocalContext.current

    // 歌单详情态直接全页沉浸展示（含 BackHandler 返回歌单列表）
    if (selectedSubTab == MineSubTab.PLAYLISTS && activePlaylistId != null) {
        PlaylistDetailView(
            playlistId = activePlaylistId,
            tokenManager = tokenManager,
            favoriteSongIds = favoriteSongIds,
            currentSongId = currentSongId,
            isPlaying = isPlaying,
            offlineRefreshTrigger = offlineRefreshTrigger,
            onBack = {
                onClosePlaylist()
                onRefreshPlaylists()
            },
            onPlaySongFromList = { songs, index ->
                val song = songs.getOrNull(index)
                if (song != null && song.isVideo()) {
                    onPlayVideo(song, songs, VideoPlaybackContext.forPlaylist())
                } else {
                    val audioList = songs.filter { !it.isVideo() }
                    val audioIndex = audioList.indexOfFirst { it.id == song?.id }
                    if (audioIndex >= 0) {
                        onPlayAudioFromList(audioList, audioIndex)
                    }
                }
            },
            onToggleFavorite = onToggleFavorite,
            onStartDownload = onStartDownload,
            onCancelDownload = onCancelDownload,
            onOpenSongMore = onOpenSongMore
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
    ) {
        // 二级分段胶囊：[ 最近播放 | 收藏 (N) | 歌单 (M) ]
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SubTabPill(
                label = if (historyState.total > 0) "最近播放 (${historyState.total})" else "最近播放",
                selected = selectedSubTab == MineSubTab.RECENT,
                onClick = { onSelectSubTab(MineSubTab.RECENT) }
            )
            val favBadgeCount = maxOf(favoriteSongIds.size, favoritesState.total)
            SubTabPill(
                label = if (favBadgeCount > 0) "收藏 ($favBadgeCount)" else "收藏",
                selected = selectedSubTab == MineSubTab.FAVORITES,
                onClick = { onSelectSubTab(MineSubTab.FAVORITES) }
            )
            SubTabPill(
                label = if (playlists.isNotEmpty()) "歌单 (${playlists.size})" else "歌单",
                selected = selectedSubTab == MineSubTab.PLAYLISTS,
                onClick = { onSelectSubTab(MineSubTab.PLAYLISTS) }
            )
        }

        when (selectedSubTab) {
            MineSubTab.RECENT -> {
                val historyDtos = remember(historyState.items) {
                    historyState.items.mapNotNull { it.mediaFile?.toMediaFileDto() }
                }

                // 触底分页加载更多历史记录
                val shouldLoadMoreHistory = remember(
                    historyState.items.size,
                    historyState.total,
                    historyState.isInitialLoading,
                    historyState.isLoadingMore
                ) {
                    derivedStateOf {
                        val lastVisible = historyListState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                        historyState.hasMore &&
                            !historyState.isInitialLoading &&
                            !historyState.isLoadingMore &&
                            lastVisible >= historyDtos.size - 6
                    }
                }
                LaunchedEffect(shouldLoadMoreHistory.value) {
                    if (shouldLoadMoreHistory.value) {
                        onLoadMoreHistory()
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (historyState.total > 0) {
                            "已加载 ${historyDtos.size} / ${historyState.total} 条"
                        } else {
                            "最近播放"
                        },
                        color = Color.Gray,
                        fontSize = 12.sp
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = onRefreshHistory,
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "刷新历史",
                                tint = Color.LightGray,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Button(
                            onClick = {
                                val playable = historyDtos.filter { !it.isVideo() }
                                if (playable.isNotEmpty()) {
                                    onPlayAudioFromList(playable, 0)
                                }
                            },
                            enabled = historyDtos.any { !it.isVideo() },
                            colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary),
                            shape = RoundedCornerShape(20.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, tint = Color.Black, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(3.dp))
                            Text("播放全部", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }
                }

                when {
                    historyState.isInitialLoading && historyDtos.isEmpty() -> LoadingStateView()
                    historyState.error != null && historyDtos.isEmpty() -> ErrorRetryView(
                        message = historyState.error,
                        onRetry = onRefreshHistory
                    )
                    historyDtos.isEmpty() -> EmptyStateView(message = "暂无播放历史\n播放音乐满 3 秒将自动记录")
                    else -> {
                        historyState.error?.let { err ->
                            InlineErrorBanner(
                                message = err,
                                onRetry = {
                                    if (historyState.hasMore) onLoadMoreHistory() else onRefreshHistory()
                                }
                            )
                        }
                        LazyColumn(
                            state = historyListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 16.dp)
                        ) {
                            itemsIndexed(
                                items = historyDtos,
                                key = { idx, song -> "hist_${song.id}_$idx" }
                            ) { _, song ->
                                val isCurrent = currentSongId == song.id
                                val isFav = favoriteSongIds.contains(song.id)
                                val isDownloaded = remember(song.id, offlineRefreshTrigger, tokenManager.token) {
                                    OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, song.id)
                                }
                                val taskKey = remember(song.id, tokenManager.serverUrl, tokenManager.username) {
                                    OfflineDownloadManager.taskKeyFor(tokenManager.serverUrl, tokenManager.username, song.id)
                                }
                                val downloadProgress = downloadStates[taskKey]
                                val coverUrl = updatedCoverUrls[song.id]
                                    ?: WebMusicNetwork.buildCoverUrl(tokenManager.activeServerUrl, song.coverArt)

                                ListItem(
                                    headlineContent = {
                                        Text(
                                            text = song.title ?: "未知标题",
                                            color = if (isCurrent) GreenPrimary else Color.White,
                                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    supportingContent = {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = "${song.artist ?: "未知艺术家"} • ${song.album ?: "未知专辑"}",
                                                color = Color.Gray,
                                                fontSize = 12.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            CompactMediaBadges(song = song, isDownloaded = isDownloaded)
                                        }
                                    },
                                    leadingContent = {
                                        MediaCover(
                                            coverUrl = coverUrl,
                                            isCurrent = isCurrent,
                                            isPlaying = isPlaying,
                                            isVideo = song.isVideo(),
                                            size = 44.dp
                                        )
                                    },
                                    trailingContent = {
                                        AudioRowTrailingActions(
                                            isFavorite = isFav,
                                            showFavorite = true,
                                            downloadProgress = downloadProgress,
                                            onToggleFavorite = { onToggleFavorite(song.id) },
                                            onCancelDownload = { onCancelDownload(song) },
                                            onMoreClick = { onOpenSongMore(song) }
                                        )
                                    },
                                    modifier = Modifier
                                        .clickable {
                                            if (song.isVideo()) {
                                                onPlayVideo(song, historyDtos, null)
                                            } else {
                                                val audioList = historyDtos.filter { !it.isVideo() }
                                                val audioIndex = audioList.indexOfFirst { it.id == song.id }
                                                if (audioIndex >= 0) {
                                                    onPlayAudioFromList(audioList, audioIndex)
                                                }
                                            }
                                        }
                                        .padding(horizontal = 6.dp)
                                )
                            }

                            if (historyState.isLoadingMore) {
                                item(key = "hist_loading_more") {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(16.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        CircularProgressIndicator(color = GreenPrimary, modifier = Modifier.size(24.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            MineSubTab.FAVORITES -> {
                val favDtos = remember(favoritesState.items) {
                    favoritesState.items.mapNotNull { it.mediaFile?.toMediaFileDto() }
                }

                // 触底分页加载更多收藏歌曲（完整支持超过 100 首的全部收藏）
                val shouldLoadMoreFavs = remember(
                    favoritesState.items.size,
                    favoritesState.total,
                    favoritesState.isInitialLoading,
                    favoritesState.isLoadingMore
                ) {
                    derivedStateOf {
                        val lastVisible = favoritesListState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                        favoritesState.hasMore &&
                            !favoritesState.isInitialLoading &&
                            !favoritesState.isLoadingMore &&
                            lastVisible >= favDtos.size - 6
                    }
                }
                LaunchedEffect(shouldLoadMoreFavs.value) {
                    if (shouldLoadMoreFavs.value) {
                        onLoadMoreFavorites()
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (favoritesState.total > 0) {
                            "已加载 ${favDtos.size} / ${favoritesState.total} 首收藏"
                        } else {
                            "我的收藏"
                        },
                        color = Color.Gray,
                        fontSize = 12.sp
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = onRefreshFavorites,
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "刷新收藏",
                                tint = Color.LightGray,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Button(
                            onClick = {
                                val playable = favDtos.filter { !it.isVideo() }
                                if (playable.isNotEmpty()) {
                                    onPlayAudioFromList(playable, 0)
                                }
                            },
                            enabled = favDtos.any { !it.isVideo() },
                            colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary),
                            shape = RoundedCornerShape(20.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, tint = Color.Black, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(3.dp))
                            Text("播放全部", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }
                }

                when {
                    favoritesState.isInitialLoading && favDtos.isEmpty() -> LoadingStateView()
                    favoritesState.error != null && favDtos.isEmpty() -> ErrorRetryView(
                        message = favoritesState.error,
                        onRetry = onRefreshFavorites
                    )
                    favDtos.isEmpty() -> EmptyStateView(message = "暂无收藏歌曲\n在曲库或播放器中点击心形即可收藏")
                    else -> {
                        favoritesState.error?.let { err ->
                            InlineErrorBanner(
                                message = err,
                                onRetry = {
                                    if (favoritesState.hasMore) onLoadMoreFavorites() else onRefreshFavorites()
                                }
                            )
                        }
                        LazyColumn(
                            state = favoritesListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 16.dp)
                        ) {
                            itemsIndexed(
                                items = favDtos,
                                key = { _, song -> "fav_${song.id}" }
                            ) { _, song ->
                                val isCurrent = currentSongId == song.id
                                val isDownloaded = remember(song.id, offlineRefreshTrigger, tokenManager.token) {
                                    OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, song.id)
                                }
                                val taskKey = remember(song.id, tokenManager.serverUrl, tokenManager.username) {
                                    OfflineDownloadManager.taskKeyFor(tokenManager.serverUrl, tokenManager.username, song.id)
                                }
                                val downloadProgress = downloadStates[taskKey]
                                val coverUrl = updatedCoverUrls[song.id]
                                    ?: WebMusicNetwork.buildCoverUrl(tokenManager.activeServerUrl, song.coverArt)

                                ListItem(
                                    headlineContent = {
                                        Text(
                                            text = song.title ?: "未知标题",
                                            color = if (isCurrent) GreenPrimary else Color.White,
                                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    supportingContent = {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = "${song.artist ?: "未知艺术家"} • ${song.album ?: "未知专辑"}",
                                                color = Color.Gray,
                                                fontSize = 12.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            CompactMediaBadges(song = song, isDownloaded = isDownloaded)
                                        }
                                    },
                                    leadingContent = {
                                        MediaCover(
                                            coverUrl = coverUrl,
                                            isCurrent = isCurrent,
                                            isPlaying = isPlaying,
                                            isVideo = song.isVideo(),
                                            size = 44.dp
                                        )
                                    },
                                    trailingContent = {
                                        AudioRowTrailingActions(
                                            isFavorite = true,
                                            showFavorite = true,
                                            downloadProgress = downloadProgress,
                                            onToggleFavorite = { onRemoveFavoriteItem(song.id) },
                                            onCancelDownload = { onCancelDownload(song) },
                                            onMoreClick = { onOpenSongMore(song) }
                                        )
                                    },
                                    modifier = Modifier
                                        .clickable {
                                            if (song.isVideo()) {
                                                onPlayVideo(song, favDtos, null)
                                            } else {
                                                val audioList = favDtos.filter { !it.isVideo() }
                                                val audioIndex = audioList.indexOfFirst { it.id == song.id }
                                                if (audioIndex >= 0) {
                                                    onPlayAudioFromList(audioList, audioIndex)
                                                }
                                            }
                                        }
                                        .padding(horizontal = 6.dp)
                                )
                            }

                            if (favoritesState.isLoadingMore) {
                                item(key = "fav_loading_more") {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(16.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        CircularProgressIndicator(color = GreenPrimary, modifier = Modifier.size(24.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            MineSubTab.PLAYLISTS -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "我的歌单 (${playlists.size})",
                        color = Color.Gray,
                        fontSize = 12.sp
                    )
                    Button(
                        onClick = onCreatePlaylistClick,
                        colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary),
                        shape = RoundedCornerShape(20.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, tint = Color.Black, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(3.dp))
                        Text("新建歌单", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }

                when {
                    isPlaylistsLoading && playlists.isEmpty() -> LoadingStateView()
                    playlistsError != null && playlists.isEmpty() -> ErrorRetryView(
                        message = playlistsError,
                        onRetry = onRefreshPlaylists
                    )
                    playlists.isEmpty() -> EmptyStateView(message = "暂无自建歌单\n点击右上角新建歌单")
                    else -> {
                        playlistsError?.let { err ->
                            InlineErrorBanner(message = err, onRetry = onRefreshPlaylists)
                        }
                        LazyColumn(
                            state = playlistsListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 16.dp)
                        ) {
                            itemsIndexed(playlists, key = { _, p -> p.id }) { _, playlist ->
                                ListItem(
                                    headlineContent = {
                                        Text(
                                            text = playlist.name,
                                            color = Color.White,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    supportingContent = {
                                        Text(
                                            text = "${playlist.count} 首歌曲",
                                            color = Color.Gray,
                                            fontSize = 12.sp
                                        )
                                    },
                                    leadingContent = {
                                        Box(
                                            modifier = Modifier
                                                .size(46.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(DarkSurface),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                                                contentDescription = null,
                                                tint = GreenPrimary,
                                                modifier = Modifier.size(24.dp)
                                            )
                                        }
                                    },
                                    trailingContent = {
                                        IconButton(
                                            onClick = { onDeletePlaylistRequest(playlist) },
                                            modifier = Modifier.size(36.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.DeleteOutline,
                                                contentDescription = "删除歌单",
                                                tint = Color(0xFFFF5252),
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .clickable { onOpenPlaylist(playlist.id) }
                                        .padding(horizontal = 6.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
