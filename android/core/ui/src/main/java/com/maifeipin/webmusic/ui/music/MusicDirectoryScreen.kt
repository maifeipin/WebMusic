package com.maifeipin.webmusic.ui.music

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maifeipin.webmusic.core.directory.DirectoryBrowserStateStore
import com.maifeipin.webmusic.core.network.MediaFileDto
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
import com.maifeipin.webmusic.ui.directory.DirectoryBreadcrumb
import com.maifeipin.webmusic.ui.directory.DirectoryBrowserViewModel
import com.maifeipin.webmusic.ui.directory.DirectoryContentViewMode
import com.maifeipin.webmusic.ui.directory.DirectoryListItem
import com.maifeipin.webmusic.ui.directory.DirectoryMediaFilter
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.directory.MobileDirectoryBrowserScreen
import com.maifeipin.webmusic.ui.discover.DeferredDiscoverMediaTarget
import com.maifeipin.webmusic.ui.discover.DiscoverDeferredPlaylistPlan
import com.maifeipin.webmusic.ui.discover.DiscoverViewModel
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary
import com.maifeipin.webmusic.ui.video.VideoViewModel

/**
 * 音频目录浏览页（阶段 2）：
 * 复用 DirectoryBreadcrumb / DirectoryListItem，独立管理音频目录播放队列（播放本目录全部 / 单曲起播）。
 */
@Composable
fun MusicDirectoryScreen(
    viewModel: MusicDirectoryViewModel,
    directoryBrowserViewModel: DirectoryBrowserViewModel? = null,
    discoverViewModel: DiscoverViewModel? = null,
    videoViewModel: VideoViewModel? = null,
    tokenManager: TokenManager,
    favoriteSongIds: Set<Int>,
    currentSongId: Int?,
    isPlaying: Boolean,
    offlineRefreshTrigger: Int,
    downloadStates: Map<String, Float>,
    updatedCoverUrls: Map<Int, String>,
    onPlayDirectoryQueue: (AudioDirectoryViewState, Int?) -> Unit,
    onPlayUnifiedDirectoryAudioQueue: (
        ref: DirectoryRef,
        recursive: Boolean,
        sortBy: String,
        sortDescending: Boolean,
        searchQuery: String,
        seedSongs: List<MediaFileDto>,
        startSongId: Int?
    ) -> Unit = { _, _, _, _, _, _, _ -> },
    onPlayVideo: (MediaFileDto, VideoPlaybackContext, List<MediaFileDto>) -> Unit = { _, _, _ -> },
    onRestartVideo: (MediaFileDto, VideoPlaybackContext, List<MediaFileDto>) -> Unit = { _, _, _ -> },
    onPlayDiscoveredVideoPlan: (
        plan: DiscoverDeferredPlaylistPlan,
        onResolveDeferred: suspend (DeferredDiscoverMediaTarget) -> Result<MediaFileDto>,
        onPlaybackExited: (mediaId: Int, playedSeconds: Double) -> Unit
    ) -> Unit = { _, _, _ -> },
    onPlayDiscoveredAudioSeed: (List<MediaFileDto>, Int) -> Unit = { _, _ -> },
    onToggleFavorite: (Int) -> Unit,
    onAddToPlaylist: (MediaFileDto) -> Unit = {},
    onStartDownload: (MediaFileDto) -> Unit = {},
    onCancelDownload: (MediaFileDto) -> Unit,
    onEditTags: (MediaFileDto) -> Unit = {},
    onOpenSongMore: (MediaFileDto) -> Unit
) {
    // 阶段 3.1E-4C：接入统一 NAS 目录浏览器，使用 SCOPE_MOBILE_MUSIC 独立状态（与视频目录 SCOPE_MOBILE_VIDEO 互不串目录）
    if (directoryBrowserViewModel != null && videoViewModel != null) {
        val musicDirSession = remember(directoryBrowserViewModel) {
            directoryBrowserViewModel.sessionFor(
                scopeId = DirectoryBrowserStateStore.SCOPE_MOBILE_MUSIC,
                defaultFilter = DirectoryMediaFilter.AUDIO,
                defaultViewMode = DirectoryContentViewMode.LIST,
                autoSelectDefaultSource = false
            )
        }
        MobileDirectoryBrowserScreen(
            session = musicDirSession,
            directoryBrowserViewModel = directoryBrowserViewModel,
            discoverViewModel = discoverViewModel,
            videoViewModel = videoViewModel,
            tokenManager = tokenManager,
            favoriteSongIds = favoriteSongIds,
            currentSongId = currentSongId,
            isAudioPlaying = isPlaying,
            offlineRefreshTrigger = offlineRefreshTrigger,
            downloadStates = downloadStates,
            updatedCoverUrls = updatedCoverUrls,
            onPlayVideo = onPlayVideo,
            onRestartVideo = onRestartVideo,
            onPlayDiscoveredVideoPlan = onPlayDiscoveredVideoPlan,
            onPlayDiscoveredAudioSeed = onPlayDiscoveredAudioSeed,
            onPlayUnifiedDirectoryAudioQueue = onPlayUnifiedDirectoryAudioQueue,
            onToggleFavorite = onToggleFavorite,
            onAddToPlaylist = onAddToPlaylist,
            onStartDownload = onStartDownload,
            onCancelDownload = onCancelDownload,
            onEditTags = onEditTags,
            onOpenAudioMore = onOpenSongMore
        )
        return
    }
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    BackHandler(enabled = viewModel.navStack.canPop) {
        viewModel.popBack()
    }

    val dirState = viewModel.directoryState
    if (dirState == null) {
        // 音频根目录（仅展示含音频文件的 NAS 扫描源）
        val rootListState = rememberLazyListState()
        if (viewModel.isRootLoading && viewModel.rootSources.isEmpty()) {
            LoadingStateView()
            return
        }
        if (viewModel.rootError != null && viewModel.rootSources.isEmpty()) {
            ErrorRetryView(
                message = viewModel.rootError!!,
                onRetry = { viewModel.loadRootSources() }
            )
            return
        }
        if (viewModel.rootSources.isEmpty()) {
            EmptyStateView(message = "暂无音频目录\n请先在服务端配置并扫描音频目录")
            return
        }

        LazyColumn(
            state = rootListState,
            modifier = Modifier
                .fillMaxSize()
                .background(DarkBackground),
            contentPadding = PaddingValues(bottom = 20.dp)
        ) {
            viewModel.rootError?.let { err ->
                item(key = "audio_root_err") {
                    InlineErrorBanner(message = err, onRetry = { viewModel.loadRootSources() })
                }
            }
            item(key = "audio_root_header") {
                Text(
                    text = "音频目录",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
            items(
                items = viewModel.rootSources,
                key = { node -> "audio_src_${node.sourceId ?: 0}_${node.path}" }
            ) { node ->
                DirectoryListItem(
                    name = node.name,
                    subtitle = node.path.takeIf { it.isNotBlank() && !it.equals(node.name, ignoreCase = true) },
                    countText = node.count.takeIf { it > 0 }?.let { "$it 首" },
                    onClick = { viewModel.openRootSource(node) }
                )
            }
        }
        return
    }

    // 目录内页
    val listState = rememberLazyListState()

    var handledScrollEventId by remember(dirState.ref.stableKey) {
        mutableLongStateOf(dirState.scrollToTopEventId)
    }
    LaunchedEffect(dirState.scrollToTopEventId, dirState.isLoading) {
        if (dirState.scrollToTopEventId > handledScrollEventId && !dirState.isLoading && dirState.error == null) {
            handledScrollEventId = dirState.scrollToTopEventId
            listState.scrollToItem(0)
        }
    }

    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) {
            focusManager.clearFocus()
            keyboardController?.hide()
        }
    }

    val shouldLoadMore = remember(
        dirState.songs.size,
        dirState.totalSongs,
        dirState.isLoading,
        dirState.isLoadingMore,
        dirState.error
    ) {
        derivedStateOf {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val totalRendered = dirState.subfolders.size + dirState.songs.size
            dirState.hasMore &&
                !dirState.isLoading &&
                !dirState.isLoadingMore &&
                dirState.error == null &&
                lastVisible >= totalRendered - 6
        }
    }
    LaunchedEffect(shouldLoadMore.value) {
        if (shouldLoadMore.value) {
            viewModel.loadNextPage()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
    ) {
        // 顶部目录栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { viewModel.popBack() }) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回",
                    tint = Color.White
                )
            }
            Text(
                text = dirState.ref.displayName,
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = { viewModel.setSearchActive(!dirState.searchActive) }) {
                Icon(
                    imageVector = if (dirState.searchActive) Icons.Default.SearchOff else Icons.Default.Search,
                    contentDescription = "在当前目录搜索",
                    tint = if (dirState.searchActive || dirState.searchQuery.isNotEmpty()) GreenPrimary else Color.LightGray
                )
            }
            IconButton(onClick = { viewModel.reloadCurrentDirectory() }) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "刷新目录",
                    tint = Color.LightGray
                )
            }
        }

        if (dirState.searchActive) {
            OutlinedTextField(
                value = dirState.searchQuery,
                onValueChange = { viewModel.updateSearchQuery(it) },
                placeholder = {
                    Text(
                        text = "在「${dirState.ref.displayName}」中搜索歌曲...",
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                trailingIcon = {
                    if (dirState.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { viewModel.updateSearchQuery("") }) {
                            Icon(Icons.Default.Close, contentDescription = "清空", modifier = Modifier.size(18.dp))
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(20.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = GreenPrimary,
                    unfocusedBorderColor = Color.DarkGray,
                    focusedContainerColor = DarkSurface,
                    unfocusedContainerColor = DarkSurface
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp)
            )
        }

        // 面包屑
        DirectoryBreadcrumb(
            rootLabel = "全部目录",
            currentRef = dirState.ref,
            onNavigateRoot = { viewModel.navigateToRoot() },
            onNavigateSegment = { seg -> viewModel.navigateToBreadcrumb(seg) }
        )

        // 目录摘要 + 播放全部 + 排序/递归开关
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    if (dirState.totalSongs > 0 || dirState.songs.isNotEmpty()) {
                        onPlayDirectoryQueue(dirState, null)
                    }
                },
                enabled = dirState.totalSongs > 0 || dirState.songs.isNotEmpty(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = GreenPrimary,
                    contentColor = Color.Black
                ),
                shape = RoundedCornerShape(20.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = if (dirState.totalSongs > 0) "播放本目录 (${dirState.totalSongs} 首)" else "暂无直属歌曲",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .padding(bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Surface(
                color = DarkSurface,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, Color(0xFF2E2E2E)),
                modifier = Modifier.clickable { viewModel.toggleSortOrder() }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = if (dirState.sortDescending) Icons.Default.ArrowDownward else Icons.Default.ArrowUpward,
                        contentDescription = null,
                        tint = GreenPrimary,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = if (dirState.sortDescending) "名称 降序" else "名称 升序",
                        color = Color.White,
                        fontSize = 12.sp
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("包含子目录", color = Color.LightGray, fontSize = 12.sp)
                Switch(
                    checked = dirState.recursive,
                    onCheckedChange = { viewModel.toggleRecursive(it) },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.Black,
                        checkedTrackColor = GreenPrimary
                    )
                )
            }
        }

        HorizontalDivider(color = Color(0xFF222222))

        when {
            dirState.isLoading && dirState.subfolders.isEmpty() && dirState.songs.isEmpty() -> {
                LoadingStateView()
            }
            dirState.error != null && dirState.subfolders.isEmpty() && dirState.songs.isEmpty() -> {
                ErrorRetryView(
                    message = dirState.error.orEmpty(),
                    onRetry = { viewModel.reloadCurrentDirectory() }
                )
            }
            dirState.subfolders.isEmpty() && dirState.songs.isEmpty() -> {
                EmptyStateView(
                    message = if (dirState.searchQuery.isNotBlank()) "当前目录下未找到匹配歌曲" else "该目录暂无音频文件"
                )
            }
            else -> {
                dirState.error?.let { err ->
                    InlineErrorBanner(
                        message = err,
                        onRetry = {
                            if (dirState.songs.isNotEmpty() && dirState.hasMore) {
                                viewModel.loadNextPage()
                            } else {
                                viewModel.reloadCurrentDirectory()
                            }
                        }
                    )
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 16.dp)
                ) {
                    items(
                        items = dirState.subfolders,
                        key = { folder -> "audio_folder_${folder.sourceId ?: 0}_${folder.dbPath ?: folder.path}" }
                    ) { folder ->
                        DirectoryListItem(
                            name = folder.name,
                            countText = folder.count.takeIf { it > 0 }?.let { "$it 首" },
                            onClick = {
                                val nextPath = folder.dbPath?.takeIf { it.isNotBlank() } ?: folder.path
                                viewModel.openDirectory(
                                    DirectoryRef(
                                        sourceId = folder.sourceId ?: dirState.ref.sourceId,
                                        path = nextPath,
                                        displayName = folder.name,
                                        parentPath = dirState.ref.normalizedPath,
                                        sourceName = dirState.ref.sourceName
                                    )
                                )
                            }
                        )
                    }

                    itemsIndexed(
                        items = dirState.songs,
                        key = { _, song -> "audio_song_${song.id}" }
                    ) { index, song ->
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
                                .clickable { onPlayDirectoryQueue(dirState, song.id) }
                                .padding(horizontal = 6.dp)
                        )
                    }

                    if (dirState.isLoadingMore) {
                        item(key = "audio_dir_loading_more") {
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
}
