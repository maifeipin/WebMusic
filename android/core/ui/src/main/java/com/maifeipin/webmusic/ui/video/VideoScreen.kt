package com.maifeipin.webmusic.ui.video

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maifeipin.webmusic.core.directory.DirectoryBrowserStateStore
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.VideoWorkFormatter
import com.maifeipin.webmusic.core.player.DisplayWatchStatus
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.PinnedVideoDirectory
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoPlaybackSource
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.core.storage.OfflineDownloadManager
import com.maifeipin.webmusic.ui.components.EmptyStateView
import com.maifeipin.webmusic.ui.components.ErrorRetryView
import com.maifeipin.webmusic.ui.components.InlineErrorBanner
import com.maifeipin.webmusic.ui.components.LoadingStateView
import com.maifeipin.webmusic.ui.directory.DirectoryBrowserViewModel
import com.maifeipin.webmusic.ui.directory.DirectoryContentViewMode
import com.maifeipin.webmusic.ui.directory.DirectoryListItem
import com.maifeipin.webmusic.ui.directory.DirectoryLocateRequest
import com.maifeipin.webmusic.ui.directory.DirectoryMediaFilter
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.directory.MobileDirectoryBrowserScreen
import com.maifeipin.webmusic.ui.discover.DeferredDiscoverMediaTarget
import com.maifeipin.webmusic.ui.discover.DiscoverDeferredPlaylistPlan
import com.maifeipin.webmusic.ui.discover.DiscoverViewModel
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary

/**
 * MV / 视频 Tab 总容器：
 * - 负责 VideoNavStack 路由切换（视频首页 ↔ 目录沉浸页）与系统 BackHandler 接管；
 * - 保留全库搜索/列表滚动状态，搜索进目录后按系统返回键无损恢复原搜索词、筛选条件与滚动位置。
 */
@Composable
fun VideoTabContainer(
    viewModel: VideoViewModel,
    videoWorkViewModel: VideoWorkViewModel? = null,
    directoryBrowserViewModel: DirectoryBrowserViewModel? = null,
    discoverViewModel: DiscoverViewModel? = null,
    tokenManager: TokenManager,
    favoriteSongIds: Set<Int>,
    currentSongId: Int? = null,
    isAudioPlaying: Boolean = false,
    offlineRefreshTrigger: Int,
    downloadStates: Map<String, Float>,
    updatedCoverUrls: Map<Int, String> = emptyMap(),
    onPlayVideo: (MediaFileDto, VideoPlaybackContext, List<MediaFileDto>) -> Unit,
    onRestartVideo: (MediaFileDto, VideoPlaybackContext, List<MediaFileDto>) -> Unit,
    onPlayDiscoveredVideoPlan: (
        plan: DiscoverDeferredPlaylistPlan,
        onResolveDeferred: suspend (DeferredDiscoverMediaTarget) -> Result<MediaFileDto>,
        onPlaybackExited: (mediaId: Int, playedSeconds: Double) -> Unit
    ) -> Unit = { _, _, _ -> },
    onPlayDiscoveredAudioSeed: (List<MediaFileDto>, Int) -> Unit = { _, _ -> },
    onPlayUnifiedDirectoryAudioQueue: (
        ref: DirectoryRef,
        recursive: Boolean,
        sortBy: String,
        sortDescending: Boolean,
        searchQuery: String,
        seedSongs: List<MediaFileDto>,
        startSongId: Int?
    ) -> Unit = { _, _, _, _, _, _, _ -> },
    onToggleFavorite: (Int) -> Unit,
    onAddToPlaylist: (MediaFileDto) -> Unit,
    onStartDownload: (MediaFileDto) -> Unit,
    onCancelDownload: (MediaFileDto) -> Unit = {},
    onEditTags: (MediaFileDto) -> Unit,
    onOpenAudioMore: (MediaFileDto) -> Unit = {}
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    // 手机视频目录独立会话（与音乐目录 SCOPE_MOBILE_MUSIC 严格隔离，来回切换互不覆盖）
    val videoDirSession = remember(directoryBrowserViewModel) {
        directoryBrowserViewModel?.sessionFor(
            scopeId = DirectoryBrowserStateStore.SCOPE_MOBILE_VIDEO,
            defaultFilter = DirectoryMediaFilter.ALL,
            defaultViewMode = DirectoryContentViewMode.LIST,
            autoSelectDefaultSource = false
        )
    }
    // 从全库搜索/最近观看定位进入统一目录浏览器时记录返回锚点，按返回键无损恢复原搜索快照
    var pendingSearchReturnSnapshot by remember { mutableStateOf<VideoSearchSnapshot?>(null) }
    var searchReturnEntryKey by remember { mutableStateOf<String?>(null) }
    var pendingReturnToRecent by remember { mutableStateOf(false) }

    // 列表滚动状态提升至容器级，进出目录与切换子标签均保留位置
    val homeDirListState = rememberLazyListState()
    val homeVideoListState = rememberLazyListState()
    val homeRecentListState = rememberLazyListState()

    // 从搜索进目录后系统返回，精准恢复滚动位置
    val pendingSnapshot = viewModel.pendingRestoreSnapshot
    LaunchedEffect(pendingSnapshot) {
        if (pendingSnapshot != null) {
            homeVideoListState.scrollToItem(
                index = pendingSnapshot.firstVisibleItemIndex.coerceAtLeast(0),
                scrollOffset = pendingSnapshot.firstVisibleItemScrollOffset.coerceAtLeast(0)
            )
            viewModel.consumePendingRestoreSnapshot()
        }
    }

    LaunchedEffect(homeVideoListState.isScrollInProgress) {
        if (homeVideoListState.isScrollInProgress) {
            focusManager.clearFocus()
            keyboardController?.hide()
        }
    }

    // 系统返回键：按访问历史逐级退回（兼容旧 VideoNavStack 路径）
    BackHandler(enabled = viewModel.navStack.canPop) {
        viewModel.popBack()
    }

    var pinnedForMenu by remember { mutableStateOf<PinnedVideoDirectory?>(null) }
    var pinnedToRename by remember { mutableStateOf<PinnedVideoDirectory?>(null) }
    var actionTargetVideo by remember { mutableStateOf<MediaFileDto?>(null) }
    var actionTargetFromRecent by remember { mutableStateOf<VideoWatchRecord?>(null) }

    fun openVideoParentInUnifiedBrowser(mv: MediaFileDto, searchSnap: VideoSearchSnapshot?) {
        val sess = videoDirSession
        if (sess == null) {
            viewModel.openVideoParentDirectory(mv, searchSnapshot = searchSnap)
            return
        }
        val rawDir = mv.parentPath?.takeIf { it.isNotBlank() }
            ?: com.maifeipin.webmusic.core.player.VideoEpisodeSorter.parentDirectoryOf(mv.filePath)
            ?: ""
        val norm = DirectoryRef.normalizeDirPath(rawDir)
        val ref = DirectoryRef(
            sourceId = mv.scanSourceId,
            path = norm,
            displayName = if (norm.isEmpty()) "根目录" else DirectoryRef.leafNameOf(norm),
            parentPath = norm.substringBeforeLast('/', "").ifEmpty { null }
        )
        pendingSearchReturnSnapshot = searchSnap
        pendingReturnToRecent = false
        searchReturnEntryKey = ref.stableKey
        viewModel.selectHomeTab(VideoHomeTab.DIRECTORY)
        sess.revealAndSelectDirectory(
            DirectoryLocateRequest(
                targetRef = ref,
                highlightMediaId = mv.id,
                mediaFilter = DirectoryMediaFilter.ALL
            )
        )
    }

    fun openRecentDirInUnifiedBrowser(rec: VideoWatchRecord) {
        val dir = rec.contextPath?.takeIf { it.isNotBlank() } ?: rec.parentPath
        if (dir.isNullOrBlank()) return
        val ref = DirectoryRef(
            sourceId = rec.contextSourceId ?: rec.scanSourceId,
            path = dir,
            displayName = rec.contextDisplayName ?: DirectoryRef.leafNameOf(dir)
        )
        val sess = videoDirSession
        if (sess == null) {
            viewModel.openDirectory(ref = ref, highlightMediaId = rec.mediaId, initialRecursive = rec.contextRecursive)
            return
        }
        pendingSearchReturnSnapshot = null
        pendingReturnToRecent = true
        searchReturnEntryKey = ref.stableKey
        viewModel.selectHomeTab(VideoHomeTab.DIRECTORY)
        sess.revealAndSelectDirectory(
            DirectoryLocateRequest(
                targetRef = ref,
                highlightMediaId = rec.mediaId,
                mediaFilter = DirectoryMediaFilter.ALL,
                initialRecursive = rec.contextRecursive
            )
        )
    }

    when (val route = viewModel.navStack.current) {
        is VideoRoute.Directory -> {
            val dirState = viewModel.directoryState ?: DirectoryViewState(ref = route.ref, isLoading = true)
            VideoDirectoryScreen(
                state = dirState,
                viewModel = viewModel,
                tokenManager = tokenManager,
                favoriteSongIds = favoriteSongIds,
                offlineRefreshTrigger = offlineRefreshTrigger,
                downloadStates = downloadStates,
                onBackClick = { viewModel.popBack() },
                onPlayVideo = onPlayVideo,
                onRestartVideo = onRestartVideo,
                onToggleFavorite = onToggleFavorite,
                onAddToPlaylist = onAddToPlaylist,
                onStartDownload = onStartDownload,
                onEditTags = onEditTags
            )
        }

        is VideoRoute.Home -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(DarkBackground)
            ) {
                // 仅在目录根总览态或非目录子页时展示 [目录 | 列表 | 最近] 顶部胶囊，钻入深层目录时沉浸全屏浏览
                val isInUnifiedSubdir = route.tab == VideoHomeTab.DIRECTORY && videoDirSession?.uiState?.selectedRef != null
                if (!isInUnifiedSubdir) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        VideoSegmentPill(
                            label = "目录",
                            selected = route.tab == VideoHomeTab.DIRECTORY,
                            onClick = { viewModel.selectHomeTab(VideoHomeTab.DIRECTORY) }
                        )
                        VideoSegmentPill(
                            label = if (viewModel.totalVideos > 0) "列表 (${viewModel.totalVideos})" else "列表",
                            selected = route.tab == VideoHomeTab.LIST,
                            onClick = { viewModel.selectHomeTab(VideoHomeTab.LIST) }
                        )
                        VideoSegmentPill(
                            label = if (viewModel.watchRecords.isNotEmpty()) "最近 (${viewModel.watchRecords.size})" else "最近",
                            selected = route.tab == VideoHomeTab.RECENT,
                            onClick = { viewModel.selectHomeTab(VideoHomeTab.RECENT) }
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        if (route.tab == VideoHomeTab.DIRECTORY) {
                            IconButton(
                                onClick = { viewModel.selectHomeTab(VideoHomeTab.LIST) },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = "搜索视频",
                                    tint = Color.LightGray,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }

                when (route.tab) {
                    VideoHomeTab.DIRECTORY -> {
                        if (videoDirSession != null && directoryBrowserViewModel != null) {
                            MobileDirectoryBrowserScreen(
                                session = videoDirSession,
                                directoryBrowserViewModel = directoryBrowserViewModel,
                                discoverViewModel = discoverViewModel,
                                videoViewModel = viewModel,
                                tokenManager = tokenManager,
                                favoriteSongIds = favoriteSongIds,
                                currentSongId = currentSongId,
                                isAudioPlaying = isAudioPlaying,
                                offlineRefreshTrigger = offlineRefreshTrigger,
                                downloadStates = downloadStates,
                                updatedCoverUrls = updatedCoverUrls,
                                rootListState = homeDirListState,
                                rootHeaderContent = if (viewModel.continueWatchingCards.isNotEmpty()) {
                                    {
                                        ContinueWatchingRow(
                                            records = viewModel.continueWatchingCards,
                                            nextUpByMediaId = viewModel.continueWatchingNextUp,
                                            activeServerUrl = tokenManager.activeServerUrl,
                                            workArtworkByMediaId = videoWorkViewModel?.workArtworkByMediaId ?: emptyMap(),
                                            authToken = tokenManager.token,
                                            onRequestArtworkForMediaIds = { ids ->
                                                videoWorkViewModel?.loadArtworkForMediaIds(ids)
                                            },
                                            onResumeRecord = { rec, dynamicNext ->
                                                val ctx = rec.toPlaybackContext()
                                                val targetSong = dynamicNext ?: rec.toMediaFileDto()
                                                if (dynamicNext == null && rec.status == PersistedWatchStatus.COMPLETED) {
                                                    onRestartVideo(targetSong, ctx, listOf(targetSong))
                                                } else {
                                                    onPlayVideo(targetSong, ctx, listOf(targetSong))
                                                }
                                            },
                                            onViewAllClick = { viewModel.selectHomeTab(VideoHomeTab.RECENT) },
                                            modifier = Modifier.padding(bottom = 10.dp)
                                        )
                                    }
                                } else null,
                                externalBackIntercept = {
                                    val snap = pendingSearchReturnSnapshot
                                    val atEntry = searchReturnEntryKey == null || videoDirSession.uiState.selectedNodeKey == searchReturnEntryKey
                                    when {
                                        snap != null && atEntry -> {
                                            pendingSearchReturnSnapshot = null
                                            searchReturnEntryKey = null
                                            viewModel.selectHomeTab(VideoHomeTab.LIST)
                                            viewModel.listSearchQuery = snap.query
                                            viewModel.selectedCategory = snap.selectedCategory
                                            viewModel.selectedQuality = snap.selectedQuality
                                            viewModel.selectedFormat = snap.selectedFormat
                                            viewModel.listSortDescending = snap.sortDescending
                                            true
                                        }
                                        pendingReturnToRecent && atEntry -> {
                                            pendingReturnToRecent = false
                                            searchReturnEntryKey = null
                                            viewModel.selectHomeTab(VideoHomeTab.RECENT)
                                            true
                                        }
                                        else -> false
                                    }
                                },
                                onJumpToGlobalSearch = { query ->
                                    viewModel.jumpFromDirectorySearchToGlobalSearch(query)
                                },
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
                                onOpenAudioMore = onOpenAudioMore
                            )
                        } else {
                            VideoDirectoryHomeTab(
                                viewModel = viewModel,
                                activeServerUrl = tokenManager.activeServerUrl,
                                listState = homeDirListState,
                                onResumeRecord = { rec, dynamicNext ->
                                    val ctx = rec.toPlaybackContext()
                                    val targetSong = dynamicNext ?: rec.toMediaFileDto()
                                    if (dynamicNext == null && rec.status == PersistedWatchStatus.COMPLETED) {
                                        onRestartVideo(targetSong, ctx, listOf(targetSong))
                                    } else {
                                        onPlayVideo(targetSong, ctx, listOf(targetSong))
                                    }
                                },
                                onOpenPinned = { pinned ->
                                    viewModel.openDirectory(pinned.toDirectoryRef())
                                },
                                onPinnedMore = { pinned -> pinnedForMenu = pinned },
                                onOpenRootSource = { node ->
                                    val ref = DirectoryRef(
                                        sourceId = node.sourceId,
                                        path = "",
                                        displayName = node.name,
                                        parentPath = null,
                                        sourceName = node.name
                                    )
                                    viewModel.openDirectory(ref)
                                },
                                onViewAllRecent = { viewModel.selectHomeTab(VideoHomeTab.RECENT) }
                            )
                        }
                    }

                    VideoHomeTab.LIST -> {
                        VideoAllListTab(
                            viewModel = viewModel,
                            tokenManager = tokenManager,
                            listState = homeVideoListState,
                            favoriteSongIds = favoriteSongIds,
                            offlineRefreshTrigger = offlineRefreshTrigger,
                            downloadStates = downloadStates,
                            onPlayVideo = { mv ->
                                onPlayVideo(
                                    mv,
                                    VideoPlaybackContext.forMediaItem(mv, VideoPlaybackSource.SEARCH),
                                    viewModel.listVideos.toList()
                                )
                            },
                            onOpenVideoDirectory = { mv ->
                                val snap = VideoSearchSnapshot(
                                    query = viewModel.listSearchQuery,
                                    selectedCategory = viewModel.selectedCategory,
                                    selectedQuality = viewModel.selectedQuality,
                                    selectedFormat = viewModel.selectedFormat,
                                    sortDescending = viewModel.listSortDescending,
                                    firstVisibleItemIndex = homeVideoListState.firstVisibleItemIndex,
                                    firstVisibleItemScrollOffset = homeVideoListState.firstVisibleItemScrollOffset
                                )
                                openVideoParentInUnifiedBrowser(mv, snap)
                            },
                            onMoreClick = { mv ->
                                actionTargetFromRecent = null
                                actionTargetVideo = mv
                            }
                        )
                    }

                    VideoHomeTab.RECENT -> {
                        VideoRecentTab(
                            viewModel = viewModel,
                            videoWorkViewModel = videoWorkViewModel,
                            tokenManager = tokenManager,
                            listState = homeRecentListState,
                            favoriteSongIds = favoriteSongIds,
                            offlineRefreshTrigger = offlineRefreshTrigger,
                            downloadStates = downloadStates,
                            onResumeRecord = { rec ->
                                val ctx = rec.toPlaybackContext()
                                val song = rec.toMediaFileDto()
                                if (rec.status == PersistedWatchStatus.COMPLETED) {
                                    onRestartVideo(song, ctx, listOf(song))
                                } else {
                                    onPlayVideo(song, ctx, listOf(song))
                                }
                            },
                            onOpenDirectory = { rec ->
                                openRecentDirInUnifiedBrowser(rec)
                            },
                            onMoreClick = { rec ->
                                actionTargetFromRecent = rec
                                actionTargetVideo = rec.toMediaFileDto()
                            }
                        )
                    }
                }
            }
        }
    }

    // 收藏目录快捷操作弹窗
    pinnedForMenu?.let { pinned ->
        val idx = viewModel.pinnedDirectories.indexOfFirst { it.stableKey == pinned.stableKey }
        AlertDialog(
            onDismissRequest = { pinnedForMenu = null },
            containerColor = DarkSurface,
            title = { Text(pinned.displayName, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = {
                            pinnedForMenu = null
                            pinnedToRename = pinned
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("重命名显示名称", color = Color.White, modifier = Modifier.fillMaxWidth())
                    }
                    if (idx > 0) {
                        TextButton(
                            onClick = {
                                viewModel.movePinnedDirectory(pinned.stableKey, -1)
                                pinnedForMenu = null
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("上移一位", color = Color.White, modifier = Modifier.fillMaxWidth())
                        }
                    }
                    if (idx in 0 until viewModel.pinnedDirectories.lastIndex) {
                        TextButton(
                            onClick = {
                                viewModel.movePinnedDirectory(pinned.stableKey, 1)
                                pinnedForMenu = null
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("下移一位", color = Color.White, modifier = Modifier.fillMaxWidth())
                        }
                    }
                    TextButton(
                        onClick = {
                            viewModel.unpinDirectory(pinned.stableKey)
                            pinnedForMenu = null
                            Toast.makeText(context, "已移除常用目录快捷入口", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("移除快捷入口（不删文件）", color = Color(0xFFFF6E6E), modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { pinnedForMenu = null }) {
                    Text("关闭", color = Color.Gray)
                }
            }
        )
    }

    // 收藏目录自定义名称弹窗
    pinnedToRename?.let { pinned ->
        var nameInput by remember(pinned.stableKey) { mutableStateOf(pinned.customName ?: pinned.defaultName) }
        AlertDialog(
            onDismissRequest = { pinnedToRename = null },
            containerColor = DarkSurface,
            title = { Text("自定义目录名称", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
            text = {
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text("显示名称（留空恢复默认）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.renamePinnedDirectory(pinned.stableKey, nameInput)
                        pinnedToRename = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary, contentColor = Color.Black)
                ) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { pinnedToRename = null }) {
                    Text("取消", color = Color.Gray)
                }
            }
        )
    }

    // 列表/最近页的「更多 ⋮」操作面板
    actionTargetVideo?.let { target ->
        val watchRec = actionTargetFromRecent ?: viewModel.watchRecordsById[target.id]
        val isDownloaded = OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, target.id)
        val hasDir = !target.parentPath.isNullOrBlank() || !target.filePath.isNullOrBlank()
        val playbackCtx = watchRec?.toPlaybackContext()
            ?: VideoPlaybackContext.forMediaItem(target, VideoPlaybackSource.SEARCH)

        VideoActionSheet(
            video = target,
            watchRecord = watchRec,
            isFavorite = favoriteSongIds.contains(target.id),
            isDownloaded = isDownloaded,
            canOpenDirectory = hasDir,
            onDismiss = {
                actionTargetVideo = null
                actionTargetFromRecent = null
            },
            onOpenDirectory = if (hasDir) {
                {
                    if (actionTargetFromRecent != null) {
                        openRecentDirInUnifiedBrowser(actionTargetFromRecent!!)
                    } else {
                        val snap = VideoSearchSnapshot(
                            query = viewModel.listSearchQuery,
                            selectedCategory = viewModel.selectedCategory,
                            selectedQuality = viewModel.selectedQuality,
                            selectedFormat = viewModel.selectedFormat,
                            sortDescending = viewModel.listSortDescending,
                            firstVisibleItemIndex = homeVideoListState.firstVisibleItemIndex,
                            firstVisibleItemScrollOffset = homeVideoListState.firstVisibleItemScrollOffset
                        )
                        openVideoParentInUnifiedBrowser(target, snap)
                    }
                }
            } else null,
            onToggleFavorite = { onToggleFavorite(target.id) },
            onAddToPlaylist = { onAddToPlaylist(target) },
            onStartDownload = { onStartDownload(target) },
            onEditTags = { onEditTags(target) },
            onMarkCompleted = {
                viewModel.markVideoCompleted(target, playbackCtx)
                Toast.makeText(context, "已标记为已看完", Toast.LENGTH_SHORT).show()
            },
            onRestartFromBeginning = {
                onRestartVideo(target, playbackCtx, listOf(target))
            },
            onRemoveWatchRecord = {
                viewModel.removeVideoWatchRecord(target.id)
                Toast.makeText(context, "已移除观看记录", Toast.LENGTH_SHORT).show()
            }
        )
    }
}

@Composable
private fun VideoSegmentPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        color = if (selected) GreenPrimary else DarkSurface,
        shape = RoundedCornerShape(18.dp),
        border = if (selected) null else BorderStroke(1.dp, Color(0xFF2E2E2E)),
        modifier = Modifier.clickable { onClick() }
    ) {
        Text(
            text = label,
            color = if (selected) Color.Black else Color.LightGray,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun VideoDirectoryHomeTab(
    viewModel: VideoViewModel,
    activeServerUrl: String,
    listState: androidx.compose.foundation.lazy.LazyListState,
    onResumeRecord: (VideoWatchRecord, MediaFileDto?) -> Unit,
    onOpenPinned: (PinnedVideoDirectory) -> Unit,
    onPinnedMore: (PinnedVideoDirectory) -> Unit,
    onOpenRootSource: (com.maifeipin.webmusic.core.network.DirectoryNodeDto) -> Unit,
    onViewAllRecent: () -> Unit
) {
    if (viewModel.isRootLoading && viewModel.rootSources.isEmpty() && viewModel.continueWatchingCards.isEmpty() && viewModel.pinnedDirectories.isEmpty()) {
        LoadingStateView()
        return
    }
    if (viewModel.rootError != null && viewModel.rootSources.isEmpty() && viewModel.pinnedDirectories.isEmpty()) {
        ErrorRetryView(
            message = viewModel.rootError!!,
            onRetry = { viewModel.loadRootSources() }
        )
        return
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 20.dp)
    ) {
        viewModel.rootError?.let { err ->
            item(key = "root_err") {
                InlineErrorBanner(message = err, onRetry = { viewModel.loadRootSources() })
            }
        }

        // 1. 继续观看横向卡片带（同剧集聚合）
        if (viewModel.continueWatchingCards.isNotEmpty()) {
            item(key = "continue_watching") {
                ContinueWatchingRow(
                    records = viewModel.continueWatchingCards,
                    nextUpByMediaId = viewModel.continueWatchingNextUp,
                    activeServerUrl = activeServerUrl,
                    onResumeRecord = onResumeRecord,
                    onViewAllClick = onViewAllRecent,
                    modifier = Modifier.padding(bottom = 12.dp)
                )
            }
        }

        // 2. 常用目录（收藏/固定目录）
        if (viewModel.pinnedDirectories.isNotEmpty()) {
            item(key = "pinned_header") {
                Text(
                    text = "常用目录",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                )
            }
            items(viewModel.pinnedDirectories, key = { "pin_${it.stableKey}" }) { pinned ->
                DirectoryListItem(
                    name = pinned.displayName,
                    subtitle = listOfNotNull(pinned.sourceName, pinned.path.ifBlank { null }).joinToString(" · ").ifBlank { null },
                    isPinned = true,
                    trailingAction = {
                        IconButton(
                            onClick = { onPinnedMore(pinned) },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = "管理常用目录",
                                tint = Color.Gray,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    },
                    onClick = { onOpenPinned(pinned) }
                )
            }
            item(key = "pinned_divider") {
                HorizontalDivider(
                    color = Color(0xFF242424),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }

        // 3. 我的目录（NAS 扫描源）
        item(key = "roots_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "我的目录",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
                if (viewModel.isRootLoading) {
                    CircularProgressIndicator(
                        color = GreenPrimary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }

        if (viewModel.rootSources.isEmpty() && !viewModel.isRootLoading) {
            item(key = "roots_empty") {
                Text(
                    text = "暂无含视频的目录\n服务端扫描到视频文件后将按目录在此展示",
                    color = Color.Gray,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 20.dp)
                )
            }
        } else {
            items(viewModel.rootSources, key = { "src_${it.sourceId}_${it.path}" }) { src ->
                DirectoryListItem(
                    name = src.name,
                    subtitle = src.path.takeIf { it.isNotBlank() && it != src.name },
                    countText = "${src.count} 部",
                    onClick = { onOpenRootSource(src) }
                )
            }
        }
    }
}

@Composable
private fun VideoAllListTab(
    viewModel: VideoViewModel,
    tokenManager: TokenManager,
    listState: androidx.compose.foundation.lazy.LazyListState,
    favoriteSongIds: Set<Int>,
    offlineRefreshTrigger: Int,
    downloadStates: Map<String, Float>,
    onPlayVideo: (MediaFileDto) -> Unit,
    onOpenVideoDirectory: (MediaFileDto) -> Unit,
    onMoreClick: (MediaFileDto) -> Unit
) {
    val context = LocalContext.current
    val watchRecordsById = viewModel.watchRecordsById

    val shouldLoadMore = remember {
        derivedStateOf {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= viewModel.listVideos.size - 5 &&
                !viewModel.isListLoading &&
                !viewModel.isDebouncingListSearch &&
                viewModel.listError == null &&
                viewModel.listVideos.size < viewModel.totalVideos
        }
    }
    LaunchedEffect(shouldLoadMore.value) {
        if (shouldLoadMore.value) {
            viewModel.loadMoreList()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 搜索框 + 筛选按钮
        OutlinedTextField(
            value = viewModel.listSearchQuery,
            onValueChange = { viewModel.onListSearchQueryChanged(it) },
            placeholder = {
                Text(
                    text = if (viewModel.totalVideos > 0) {
                        "搜索全库 ${viewModel.totalVideos} 部视频、目录、标签..."
                    } else {
                        "搜索视频、目录、标签..."
                    },
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
            },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = "搜索") },
            trailingIcon = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (viewModel.listSearchQuery.isNotEmpty()) {
                        IconButton(onClick = { viewModel.clearListSearchQuery() }) {
                            Icon(Icons.Default.Close, contentDescription = "清空")
                        }
                    }
                    IconButton(onClick = { viewModel.listFilterExpanded = !viewModel.listFilterExpanded }) {
                        Box(contentAlignment = Alignment.TopEnd) {
                            Icon(
                                imageVector = Icons.Default.Tune,
                                contentDescription = "筛选条件",
                                tint = if (viewModel.listFilterExpanded || viewModel.listActiveFilterCount > 0) GreenPrimary else Color.LightGray
                            )
                            if (viewModel.listActiveFilterCount > 0) {
                                Box(
                                    modifier = Modifier
                                        .size(14.dp)
                                        .clip(CircleShape)
                                        .background(GreenPrimary),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = viewModel.listActiveFilterCount.toString(),
                                        color = Color.Black,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            shape = RoundedCornerShape(24.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = GreenPrimary,
                unfocusedBorderColor = Color.DarkGray,
                focusedContainerColor = DarkSurface,
                unfocusedContainerColor = DarkSurface
            ),
            singleLine = true
        )

        // 可收缩多条件筛选区
        if (viewModel.listFilterExpanded) {
            val categories = remember(viewModel.customTags) {
                (VideoViewModel.BUILT_IN_CATEGORIES + viewModel.customTags).distinct()
            }
            val qualities = remember { listOf("4K" to "4k", "2160p" to "2160p", "1080p" to "1080p") }
            val formats = remember { listOf("MP4" to ".mp4", "MKV" to ".mkv", "TS" to ".ts") }

            Surface(
                color = DarkSurface,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, Color(0xFF2E2E2E)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 8.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        item { Text("类别", color = Color.Gray, fontSize = 11.sp, modifier = Modifier.padding(end = 2.dp)) }
                        item {
                            FilterChip(
                                selected = viewModel.selectedCategory == null,
                                onClick = {
                                    viewModel.selectedCategory = null
                                    viewModel.refreshList(reset = true)
                                },
                                label = { Text("全部", fontSize = 11.sp) }
                            )
                        }
                        items(categories) { cat ->
                            FilterChip(
                                selected = viewModel.selectedCategory == cat,
                                onClick = {
                                    viewModel.selectedCategory = if (viewModel.selectedCategory == cat) null else cat
                                    viewModel.refreshList(reset = true)
                                },
                                label = { Text(cat, fontSize = 11.sp) }
                            )
                        }
                    }

                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        item { Text("条件", color = Color.Gray, fontSize = 11.sp, modifier = Modifier.padding(end = 2.dp)) }
                        items(qualities) { (label, tokenVal) ->
                            FilterChip(
                                selected = viewModel.selectedQuality == tokenVal,
                                onClick = {
                                    viewModel.selectedQuality = if (viewModel.selectedQuality == tokenVal) null else tokenVal
                                    viewModel.refreshList(reset = true)
                                },
                                label = { Text(label, fontSize = 11.sp) }
                            )
                        }
                        items(formats) { (label, tokenVal) ->
                            FilterChip(
                                selected = viewModel.selectedFormat == tokenVal,
                                onClick = {
                                    viewModel.selectedFormat = if (viewModel.selectedFormat == tokenVal) null else tokenVal
                                    viewModel.refreshList(reset = true)
                                },
                                label = { Text(label, fontSize = 11.sp) }
                            )
                        }
                        item {
                            FilterChip(
                                selected = viewModel.listSortDescending,
                                onClick = {
                                    viewModel.listSortDescending = !viewModel.listSortDescending
                                    viewModel.refreshList(reset = true)
                                },
                                label = { Text(if (viewModel.listSortDescending) "名称 Z→A" else "名称 A→Z", fontSize = 11.sp) }
                            )
                        }
                        if (viewModel.listActiveFilterCount > 0) {
                            item {
                                TextButton(
                                    onClick = {
                                        viewModel.selectedCategory = null
                                        viewModel.selectedQuality = null
                                        viewModel.selectedFormat = null
                                        viewModel.listSortDescending = false
                                        viewModel.refreshList(reset = true)
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Text("清空", color = Color(0xFFFF6E6E), fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
        } else if (viewModel.listActiveFilterCount > 0) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                viewModel.selectedCategory?.let { cat ->
                    item {
                        FilterChip(
                            selected = true,
                            onClick = {
                                viewModel.selectedCategory = null
                                viewModel.refreshList(reset = true)
                            },
                            label = { Text("$cat ×", fontSize = 11.sp) }
                        )
                    }
                }
                viewModel.selectedQuality?.let { q ->
                    item {
                        FilterChip(
                            selected = true,
                            onClick = {
                                viewModel.selectedQuality = null
                                viewModel.refreshList(reset = true)
                            },
                            label = { Text("${if (q == "4k") "4K" else q} ×", fontSize = 11.sp) }
                        )
                    }
                }
                viewModel.selectedFormat?.let { f ->
                    item {
                        FilterChip(
                            selected = true,
                            onClick = {
                                viewModel.selectedFormat = null
                                viewModel.refreshList(reset = true)
                            },
                            label = { Text("${f.removePrefix(".").uppercase()} ×", fontSize = 11.sp) }
                        )
                    }
                }
                if (viewModel.listSortDescending) {
                    item {
                        FilterChip(
                            selected = true,
                            onClick = {
                                viewModel.listSortDescending = false
                                viewModel.refreshList(reset = true)
                            },
                            label = { Text("Z→A ×", fontSize = 11.sp) }
                        )
                    }
                }
            }
        }

        if (viewModel.isListLoading && viewModel.listVideos.isEmpty()) {
            LoadingStateView()
        } else if (viewModel.listError != null && viewModel.listVideos.isEmpty()) {
            ErrorRetryView(
                message = viewModel.listError!!,
                onRetry = { viewModel.refreshList(reset = true) }
            )
        } else if (viewModel.listVideos.isEmpty()) {
            EmptyStateView(
                message = if (viewModel.confirmedListQuery.isNotEmpty() || viewModel.listActiveFilterCount > 0) {
                    "未找到匹配的视频，请调整搜索词或筛选条件"
                } else {
                    "暂无视频\n服务端扫描到视频文件后将在此展示"
                }
            )
        } else {
            viewModel.listError?.let { err ->
                InlineErrorBanner(
                    message = err,
                    onRetry = {
                        if (viewModel.listVideos.isNotEmpty() && viewModel.listVideos.size < viewModel.totalVideos) {
                            viewModel.loadMoreList()
                        } else {
                            viewModel.refreshList(reset = true)
                        }
                    }
                )
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 16.dp)
            ) {
                items(viewModel.listVideos, key = { "all_${it.id}" }) { mv ->
                    val isFav = favoriteSongIds.contains(mv.id)
                    val isDownloaded = remember(mv.id, offlineRefreshTrigger, tokenManager.token) {
                        OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, mv.id)
                    }
                    val downloadTaskKey = remember(mv.id, tokenManager.serverUrl, tokenManager.username) {
                        OfflineDownloadManager.taskKeyFor(tokenManager.serverUrl, tokenManager.username, mv.id)
                    }
                    val downloadProgress = downloadStates[downloadTaskKey]
                    val rec = watchRecordsById[mv.id]
                    val status = when (rec?.status) {
                        PersistedWatchStatus.COMPLETED -> DisplayWatchStatus.COMPLETED
                        PersistedWatchStatus.IN_PROGRESS -> DisplayWatchStatus.IN_PROGRESS
                        null -> DisplayWatchStatus.UNWATCHED
                    }

                    VideoListItem(
                        video = mv,
                        activeServerUrl = tokenManager.activeServerUrl,
                        watchRecord = rec,
                        displayStatus = status,
                        isFavorite = isFav,
                        isDownloaded = isDownloaded,
                        downloadProgress = downloadProgress,
                        showDirectoryChip = true,
                        onClick = { onPlayVideo(mv) },
                        onDirectoryClick = { onOpenVideoDirectory(mv) },
                        onMoreClick = { onMoreClick(mv) }
                    )
                }

                if (viewModel.isListLoading) {
                    item(key = "all_loading_more") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = GreenPrimary, modifier = Modifier.size(28.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VideoRecentTab(
    viewModel: VideoViewModel,
    videoWorkViewModel: VideoWorkViewModel? = null,
    tokenManager: TokenManager,
    listState: androidx.compose.foundation.lazy.LazyListState,
    favoriteSongIds: Set<Int>,
    offlineRefreshTrigger: Int,
    downloadStates: Map<String, Float>,
    onResumeRecord: (VideoWatchRecord) -> Unit,
    onOpenDirectory: (VideoWatchRecord) -> Unit,
    onMoreClick: (VideoWatchRecord) -> Unit
) {
    val context = LocalContext.current
    val recentIds = remember(viewModel.watchRecords) {
        viewModel.watchRecords.map { it.mediaId }.distinct()
    }
    LaunchedEffect(recentIds, tokenManager.activeServerUrl, tokenManager.token) {
        if (recentIds.isNotEmpty() && !tokenManager.token.isNullOrBlank()) {
            videoWorkViewModel?.loadArtworkForMediaIds(recentIds)
        }
    }
    val artworkMap = videoWorkViewModel?.workArtworkByMediaId ?: emptyMap()

    if (viewModel.watchRecords.isEmpty()) {
        EmptyStateView(message = "暂无视频观看记录\n播放视频后将自动记录进度与所在目录")
        return
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        items(viewModel.watchRecords, key = { "rec_${it.mediaId}" }) { rec ->
            val dto = rec.toMediaFileDto()
            val isFav = favoriteSongIds.contains(rec.mediaId)
            val isDownloaded = remember(rec.mediaId, offlineRefreshTrigger, tokenManager.token) {
                OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, rec.mediaId)
            }
            val downloadTaskKey = remember(rec.mediaId, tokenManager.serverUrl, tokenManager.username) {
                OfflineDownloadManager.taskKeyFor(tokenManager.serverUrl, tokenManager.username, rec.mediaId)
            }
            val downloadProgress = downloadStates[downloadTaskKey]
            val status = if (rec.status == PersistedWatchStatus.COMPLETED) {
                DisplayWatchStatus.COMPLETED
            } else {
                DisplayWatchStatus.IN_PROGRESS
            }
            val artworkOverride = remember(tokenManager.activeServerUrl, artworkMap[rec.mediaId]) {
                VideoWorkFormatter.resolveFullArtworkUrl(
                    tokenManager.activeServerUrl,
                    artworkMap[rec.mediaId]?.preferredLandscapeArtwork()
                )
            }

            VideoListItem(
                video = dto,
                activeServerUrl = tokenManager.activeServerUrl,
                watchRecord = rec,
                displayStatus = status,
                isFavorite = isFav,
                isDownloaded = isDownloaded,
                downloadProgress = downloadProgress,
                showDirectoryChip = true,
                artworkOverrideUrl = artworkOverride,
                authToken = tokenManager.token,
                onClick = { onResumeRecord(rec) },
                onDirectoryClick = { onOpenDirectory(rec) },
                onMoreClick = { onMoreClick(rec) }
            )
        }
    }
}
