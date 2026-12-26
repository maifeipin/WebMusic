package com.maifeipin.webmusic.ui.directory

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.DirectoryResumeAction
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.PinnedVideoDirectory
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoSortMode
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import com.maifeipin.webmusic.core.storage.OfflineDownloadManager
import com.maifeipin.webmusic.ui.components.AudioRowTrailingActions
import com.maifeipin.webmusic.ui.components.CompactMediaBadges
import com.maifeipin.webmusic.ui.components.EmptyStateView
import com.maifeipin.webmusic.ui.components.ErrorRetryView
import com.maifeipin.webmusic.ui.components.InlineErrorBanner
import com.maifeipin.webmusic.ui.components.LoadingStateView
import com.maifeipin.webmusic.ui.components.MediaCover
import com.maifeipin.webmusic.ui.discover.DeferredDiscoverMediaTarget
import com.maifeipin.webmusic.ui.discover.DiscoverDeferredPlaylistPlan
import com.maifeipin.webmusic.ui.discover.DiscoverViewModel
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary
import com.maifeipin.webmusic.ui.video.VideoActionSheet
import com.maifeipin.webmusic.ui.video.VideoListItem
import com.maifeipin.webmusic.ui.video.VideoViewModel
import kotlinx.coroutines.launch

/**
 * 手机端完整 NAS 目录浏览器（与 TV 共享 DirectoryBrowserSession / Coordinator）：
 * - 根总览态：完整授权扫描源（可原地展开一级子目录胶囊）+ 常用收藏目录 + 可选顶栏槽位（如视频继续观看）；
 * - 钻取态：横向自动滚动面包屑 + [全部/视频/音乐] 筛选 + 目录树抽屉 + 列表/双列网格切换 + 目录内搜索 +
 *   混合目录双独立播放按钮（[▶ 播放视频 N] / [♫ 播放音乐 M]）+ 双向分页与高亮定位；
 * - 通过独立 scopeId 确保「音乐 → 目录」与「视频 → 目录」互不干扰、各自持久记忆状态。
 */
@Composable
fun MobileDirectoryBrowserScreen(
    session: DirectoryBrowserSession,
    directoryBrowserViewModel: DirectoryBrowserViewModel,
    discoverViewModel: DiscoverViewModel? = null,
    videoViewModel: VideoViewModel,
    tokenManager: TokenManager,
    favoriteSongIds: Set<Int>,
    currentSongId: Int?,
    isAudioPlaying: Boolean,
    offlineRefreshTrigger: Int,
    downloadStates: Map<String, Float>,
    updatedCoverUrls: Map<Int, String>,
    rootListState: LazyListState = rememberLazyListState(),
    rootHeaderContent: (@Composable () -> Unit)? = null,
    externalBackIntercept: (() -> Boolean)? = null,
    onJumpToGlobalSearch: ((String) -> Unit)? = null,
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
    ) -> Unit,
    onToggleFavorite: (Int) -> Unit,
    onAddToPlaylist: (MediaFileDto) -> Unit,
    onStartDownload: (MediaFileDto) -> Unit,
    onCancelDownload: (MediaFileDto) -> Unit,
    onEditTags: (MediaFileDto) -> Unit,
    onOpenAudioMore: (MediaFileDto) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val uiState = session.uiState
    val pinnedDirs = directoryBrowserViewModel.pinnedDirectories

    var showTreeDrawer by remember { mutableStateOf(false) }
    var showDiscover by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var actionTargetVideo by remember { mutableStateOf<MediaFileDto?>(null) }
    var pendingClearWatched by remember { mutableStateOf<List<MediaFileDto>?>(null) }
    var pinnedForMenu by remember { mutableStateOf<PinnedVideoDirectory?>(null) }
    var pinnedToRename by remember { mutableStateOf<PinnedVideoDirectory?>(null) }

    LaunchedEffect(tokenManager.token, tokenManager.activeServerUrl) {
        if (!tokenManager.token.isNullOrBlank()) {
            directoryBrowserViewModel.refreshPinned()
            session.ensureInitialized()
        }
    }

    fun handleBack(): Boolean {
        if (showTreeDrawer) {
            showTreeDrawer = false
            return true
        }
        if (uiState.searchActive || uiState.inDirSearch.isNotEmpty()) {
            session.setSearchActive(false)
            return true
        }
        if (externalBackIntercept?.invoke() == true) {
            return true
        }
        if (session.popHistory()) {
            return true
        }
        if (uiState.selectedRef != null) {
            session.navigateToRootOverview()
            return true
        }
        return false
    }

    BackHandler(enabled = !showDiscover && (showTreeDrawer || uiState.searchActive || uiState.inDirSearch.isNotEmpty() || uiState.selectedRef != null)) {
        handleBack()
    }

    if (showDiscover && discoverViewModel != null) {
        MobileDiscoverScreen(
            discoverViewModel = discoverViewModel,
            tokenManager = tokenManager,
            onClose = { showDiscover = false },
            onPlayDiscoveredVideoPlan = onPlayDiscoveredVideoPlan,
            onPlayDiscoveredAudioSeed = onPlayDiscoveredAudioSeed,
            onLocateInLibrary = { item ->
                val mid = item.mediaId
                showDiscover = false
                if (mid != null && mid > 0) {
                    val normPath = DirectoryRef.normalizeDirPath(item.path)
                    val parentDir = normPath.substringBeforeLast('/', "")
                    val ref = DirectoryRef(
                        sourceId = item.sourceId,
                        path = parentDir,
                        displayName = if (parentDir.isEmpty()) "根目录" else DirectoryRef.leafNameOf(parentDir),
                        parentPath = parentDir.substringBeforeLast('/', "").ifEmpty { null }
                    )
                    session.revealAndSelectDirectory(
                        DirectoryLocateRequest(
                            targetRef = ref,
                            highlightMediaId = mid,
                            mediaFilter = DirectoryMediaFilter.ALL
                        )
                    )
                }
            }
        )
        return
    }

    Box(modifier = Modifier.fillMaxSize()) {
        val currentRef = uiState.selectedRef
        if (currentRef == null) {
            MobileDirectoryRootSection(
                uiState = uiState,
                pinnedDirectories = pinnedDirs,
                listState = rootListState,
                topHeaderContent = rootHeaderContent,
                onSelectFilter = { session.setMediaFilter(it) },
                onOpenDiscover = discoverViewModel?.let { { showDiscover = true } },
                onOpenTreeDrawer = { showTreeDrawer = true },
                onRefresh = { session.refreshAll() },
                onToggleExpandRoot = { node -> session.toggleNodeExpanded(node.nodeKey) },
                onOpenDirectory = { ref -> session.selectDirectory(ref, pushToHistory = true, alsoExpandInTree = true) },
                onOpenPinned = { pinned ->
                    session.revealAndSelectDirectory(
                        DirectoryLocateRequest(
                            targetRef = pinned.toDirectoryRef(),
                            mediaFilter = DirectoryMediaFilter.fromKey(pinned.mediaFilter)
                        )
                    )
                },
                onPinnedMore = { pinnedForMenu = it }
            )
        } else {
            val listState = rememberLazyListState()
            val gridState = rememberLazyGridState()
            val watchById = videoViewModel.watchRecordsById
            val isPinned = remember(currentRef.stableKey, pinnedDirs) {
                directoryBrowserViewModel.isPinned(currentRef)
            }

            val effectiveVideos = remember(uiState.videoFullPlaylist, uiState.contentItems) {
                uiState.videoFullPlaylist.ifEmpty { uiState.contentItems.filter { it.isVideo() } }
            }
            val resumeAction = remember(effectiveVideos, watchById) {
                VideoWatchRepository.resolveDirectoryAction(effectiveVideos, watchById)
            }
            val nextUpId = (resumeAction as? DirectoryResumeAction.ContinueNextUp)?.nextEpisode?.id
            val watchedVideos = remember(effectiveVideos, watchById) {
                effectiveVideos.filter { watchById[it.id]?.status == PersistedWatchStatus.COMPLETED }
            }

            // 切排序/递归后回顶
            var handledScrollTopId by remember(currentRef.stableKey) { mutableLongStateOf(uiState.scrollToTopEventId) }
            LaunchedEffect(uiState.scrollToTopEventId, uiState.isContentLoading) {
                if (uiState.scrollToTopEventId > handledScrollTopId && !uiState.isContentLoading && uiState.contentError == null) {
                    handledScrollTopId = uiState.scrollToTopEventId
                    runCatching { listState.scrollToItem(0) }
                    runCatching { gridState.scrollToItem(0) }
                }
            }

            // 搜索定位目标文件自动滚入视野
            var scrolledToHighlight by remember(currentRef.stableKey, uiState.highlightMediaId) { mutableStateOf<Int?>(null) }
            LaunchedEffect(uiState.contentItems, uiState.highlightMediaId, uiState.viewMode) {
                val targetId = uiState.highlightMediaId ?: return@LaunchedEffect
                if (scrolledToHighlight == targetId) return@LaunchedEffect
                val idx = uiState.contentItems.indexOfFirst { it.id == targetId }
                if (idx >= 0) {
                    scrolledToHighlight = targetId
                    val offset = uiState.contentSubfolders.size + (if (uiState.hasPrevPage) 1 else 0)
                    runCatching { listState.scrollToItem((offset + idx).coerceAtLeast(0)) }
                    runCatching { gridState.scrollToItem((offset + idx).coerceAtLeast(0)) }
                }
            }

            // 触底自动加载下一页
            val shouldLoadMoreList = remember(
                uiState.contentItems.size, uiState.totalItems, uiState.isContentLoading,
                uiState.isLoadingNext, uiState.hasNextPage, uiState.contentError
            ) {
                derivedStateOf {
                    val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                    val totalRendered = uiState.contentSubfolders.size + uiState.contentItems.size + (if (uiState.hasPrevPage) 1 else 0)
                    uiState.hasNextPage && !uiState.isContentLoading && !uiState.isLoadingNext &&
                        uiState.contentError == null && lastVisible >= totalRendered - 6
                }
            }
            val shouldLoadMoreGrid = remember(
                uiState.contentItems.size, uiState.totalItems, uiState.isContentLoading,
                uiState.isLoadingNext, uiState.hasNextPage, uiState.contentError
            ) {
                derivedStateOf {
                    val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                    val totalRendered = uiState.contentSubfolders.size + uiState.contentItems.size + (if (uiState.hasPrevPage) 1 else 0)
                    uiState.hasNextPage && !uiState.isContentLoading && !uiState.isLoadingNext &&
                        uiState.contentError == null && lastVisible >= totalRendered - 6
                }
            }
            LaunchedEffect(shouldLoadMoreList.value, shouldLoadMoreGrid.value) {
                if (shouldLoadMoreList.value || shouldLoadMoreGrid.value) {
                    session.loadNextPage()
                }
            }

            LaunchedEffect(listState.isScrollInProgress, gridState.isScrollInProgress) {
                if (listState.isScrollInProgress || gridState.isScrollInProgress) {
                    focusManager.clearFocus()
                    keyboardController?.hide()
                }
            }

            val scopeTag = if (uiState.recursive || uiState.inDirSearch.isNotBlank()) "含子目录" else "本目录"

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(DarkBackground)
            ) {
                // 1. 顶部栏：返回 + 目录名 + 目录树 + 搜索 + 视图切换 + 更多
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { handleBack() }) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                            tint = Color.White
                        )
                    }
                    Text(
                        text = currentRef.displayName,
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { showTreeDrawer = true }, modifier = Modifier.size(38.dp)) {
                        Icon(
                            imageVector = Icons.Default.AccountTree,
                            contentDescription = "目录树",
                            tint = GreenPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    IconButton(onClick = { session.setSearchActive(!uiState.searchActive) }, modifier = Modifier.size(38.dp)) {
                        Icon(
                            imageVector = if (uiState.searchActive) Icons.Default.SearchOff else Icons.Default.Search,
                            contentDescription = "目录内搜索",
                            tint = if (uiState.searchActive || uiState.inDirSearch.isNotEmpty()) GreenPrimary else Color.LightGray,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    IconButton(
                        onClick = {
                            session.setViewMode(
                                if (uiState.viewMode == DirectoryContentViewMode.LIST) DirectoryContentViewMode.GRID
                                else DirectoryContentViewMode.LIST
                            )
                        },
                        modifier = Modifier.size(38.dp)
                    ) {
                        Icon(
                            imageVector = if (uiState.viewMode == DirectoryContentViewMode.GRID) Icons.AutoMirrored.Filled.FormatListBulleted else Icons.Default.GridView,
                            contentDescription = "切换视图",
                            tint = Color.LightGray,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Box {
                        IconButton(onClick = { showOverflowMenu = true }, modifier = Modifier.size(38.dp)) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = "更多",
                                tint = Color.LightGray,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false },
                            modifier = Modifier.background(DarkSurface)
                        ) {
                            if (discoverViewModel != null) {
                                DropdownMenuItem(
                                    text = { Text("发现（实时 NAS 文件）", color = GreenPrimary, fontWeight = FontWeight.SemiBold) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Default.Explore,
                                            contentDescription = null,
                                            tint = GreenPrimary
                                        )
                                    },
                                    onClick = {
                                        showOverflowMenu = false
                                        showDiscover = true
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(if (isPinned) "取消收藏目录" else "收藏为常用目录", color = Color.White) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (isPinned) Icons.Default.Star else Icons.Default.StarOutline,
                                        contentDescription = null,
                                        tint = if (isPinned) Color(0xFFFFC107) else Color.LightGray
                                    )
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    val nowPinned = directoryBrowserViewModel.togglePin(currentRef, uiState.mediaFilter)
                                    videoViewModel.refreshLocalStores(resolveNextUp = false)
                                    Toast.makeText(
                                        context,
                                        if (nowPinned) "已收藏「${currentRef.displayName}」" else "已取消收藏",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            )
                            DropdownMenuItem(
                                text = {
                                    val nextField = if (uiState.sortField == DirectorySortField.EPISODE_NATURAL) "名称排序" else "集号自然序"
                                    Text("切换为$nextField", color = Color.White)
                                },
                                leadingIcon = { Icon(Icons.Default.Sort, contentDescription = null, tint = Color.LightGray) },
                                onClick = {
                                    showOverflowMenu = false
                                    val nextField = if (uiState.sortField == DirectorySortField.EPISODE_NATURAL) {
                                        DirectorySortField.TITLE
                                    } else {
                                        DirectorySortField.EPISODE_NATURAL
                                    }
                                    session.setSort(nextField, uiState.sortDescending)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("刷新目录", color = Color.White) },
                                leadingIcon = { Icon(Icons.Default.Refresh, contentDescription = null, tint = Color.LightGray) },
                                onClick = {
                                    showOverflowMenu = false
                                    session.reloadCurrentDirectory(forceRefresh = true)
                                }
                            )
                            if (watchedVideos.isNotEmpty()) {
                                DropdownMenuItem(
                                    text = { Text("清除本目录观看进度 (${watchedVideos.size})", color = Color(0xFFFF6E6E)) },
                                    leadingIcon = { Icon(Icons.Default.DeleteSweep, contentDescription = null, tint = Color(0xFFFF6E6E)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        pendingClearWatched = watchedVideos
                                    }
                                )
                            }
                        }
                    }
                }

                // 2. 目录内搜索输入框
                if (uiState.searchActive) {
                    OutlinedTextField(
                        value = uiState.inDirSearch,
                        onValueChange = { session.updateInDirectorySearch(it) },
                        placeholder = {
                            Text(
                                text = "在「${currentRef.displayName}」及子目录搜索...",
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        trailingIcon = {
                            if (uiState.inDirSearch.isNotEmpty()) {
                                IconButton(onClick = { session.submitInDirectorySearchImmediately("") }) {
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

                // 3. 横滑面包屑
                DirectoryBreadcrumb(
                    rootLabel = "全部目录",
                    currentRef = currentRef,
                    onNavigateRoot = { session.navigateToRootOverview() },
                    onNavigateSegment = { seg -> session.selectDirectory(seg, pushToHistory = true) }
                )

                // 4. [全部/视频/音乐] 筛选 + 排序 + 含子目录开关
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DirectoryMediaFilter.values().forEach { filter ->
                        val active = uiState.mediaFilter == filter
                        Surface(
                            color = if (active) GreenPrimary else DarkSurface,
                            shape = RoundedCornerShape(14.dp),
                            border = if (active) null else BorderStroke(1.dp, Color(0xFF2E2E2E)),
                            modifier = Modifier.clickable { session.setMediaFilter(filter) }
                        ) {
                            Text(
                                text = filter.label,
                                color = if (active) Color.Black else Color.LightGray,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    Surface(
                        color = DarkSurface,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, Color(0xFF2E2E2E)),
                        modifier = Modifier.clickable { session.toggleSortDirection() }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = if (uiState.sortDescending) Icons.Default.ArrowDownward else Icons.Default.ArrowUpward,
                                contentDescription = null,
                                tint = GreenPrimary,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = if (uiState.sortDescending) "倒序" else "正序",
                                color = Color.White,
                                fontSize = 11.sp
                            )
                        }
                    }

                    Surface(
                        color = if (uiState.recursive) GreenPrimary.copy(alpha = 0.18f) else DarkSurface,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, if (uiState.recursive) GreenPrimary else Color(0xFF2E2E2E)),
                        modifier = Modifier.clickable { session.toggleRecursive(!uiState.recursive) }
                    ) {
                        Text(
                            text = "含子目录",
                            color = if (uiState.recursive) GreenPrimary else Color.LightGray,
                            fontSize = 11.sp,
                            fontWeight = if (uiState.recursive) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }

                // 5. 混合目录双独立播放按钮（明确标出本目录 vs 含子目录，绝不靠猜）
                if (uiState.playableVideoCount > 0 || uiState.playableAudioCount > 0) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (uiState.playableVideoCount > 0) {
                            val label = when (resumeAction) {
                                is DirectoryResumeAction.ResumeInProgress -> "续播视频 ${uiState.playableVideoCount}（$scopeTag）"
                                is DirectoryResumeAction.ContinueNextUp -> "播下一集 ${uiState.playableVideoCount}（$scopeTag）"
                                else -> "播放视频 ${uiState.playableVideoCount}（$scopeTag）"
                            }
                            Button(
                                onClick = {
                                    scope.launch {
                                        val playlist = uiState.videoFullPlaylist.ifEmpty {
                                            runCatching {
                                                session.getOrFetchVideoPlaylist(currentRef, uiState.recursive, uiState.sortDescending, uiState.sortField)
                                            }.getOrDefault(uiState.contentItems.filter { it.isVideo() })
                                        }
                                        val target = when (val act = resumeAction) {
                                            is DirectoryResumeAction.ResumeInProgress -> act.episode
                                            is DirectoryResumeAction.ContinueNextUp -> act.nextEpisode
                                            else -> playlist.firstOrNull()
                                        } ?: return@launch
                                        val sortMode = when (uiState.sortField) {
                                            DirectorySortField.TITLE -> VideoSortMode.TITLE
                                            DirectorySortField.EPISODE_NATURAL -> if (uiState.recursive) VideoSortMode.PATH_EPISODE else VideoSortMode.EPISODE
                                        }
                                        val ctx = VideoPlaybackContext.forDirectory(currentRef, uiState.recursive, uiState.sortDescending, sortMode)
                                        onPlayVideo(target, ctx, playlist)
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary, contentColor = Color.Black),
                                shape = RoundedCornerShape(18.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }

                        if (uiState.playableAudioCount > 0) {
                            OutlinedButton(
                                onClick = {
                                    val seeds = uiState.contentItems.filter { !it.isVideo() }
                                    val effRec = uiState.recursive || uiState.inDirSearch.isNotBlank()
                                    onPlayUnifiedDirectoryAudioQueue(
                                        currentRef,
                                        uiState.recursive,
                                        uiState.sortField.apiSortBy(effRec),
                                        uiState.sortDescending,
                                        uiState.inDirSearch,
                                        seeds,
                                        null
                                    )
                                },
                                border = BorderStroke(1.dp, GreenPrimary),
                                shape = RoundedCornerShape(18.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.MusicNote, contentDescription = null, tint = GreenPrimary, modifier = Modifier.size(15.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "播放音乐 ${uiState.playableAudioCount}（$scopeTag）",
                                    color = GreenPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                // 删目录回退提示条
                uiState.fallbackNotice?.let { notice ->
                    Surface(
                        color = GreenPrimary.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 4.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = notice,
                                color = Color.White,
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = { session.clearFallbackNotice() }, modifier = Modifier.size(26.dp)) {
                                Icon(Icons.Default.Close, contentDescription = "关闭提示", tint = Color.LightGray, modifier = Modifier.size(15.dp))
                            }
                        }
                    }
                }

                HorizontalDivider(color = Color(0xFF222222))

                // 6. 主内容列表 / 双列网格
                when {
                    uiState.isContentLoading && uiState.contentSubfolders.isEmpty() && uiState.contentItems.isEmpty() -> {
                        LoadingStateView()
                    }
                    uiState.contentError != null && uiState.contentSubfolders.isEmpty() && uiState.contentItems.isEmpty() -> {
                        ErrorRetryView(
                            message = uiState.contentError!!,
                            onRetry = { session.reloadCurrentDirectory(forceRefresh = true) }
                        )
                    }
                    uiState.contentSubfolders.isEmpty() && uiState.contentItems.isEmpty() -> {
                        EmptyStateView(
                            message = if (uiState.inDirSearch.isNotBlank()) {
                                "当前目录及子目录未找到「${uiState.inDirSearch}」"
                            } else {
                                "该目录暂无匹配文件\n可点击上方「含子目录」或切换筛选条件"
                            },
                            actionLabel = if (uiState.inDirSearch.isNotBlank() && onJumpToGlobalSearch != null) "在全库搜索" else null,
                            onAction = if (uiState.inDirSearch.isNotBlank() && onJumpToGlobalSearch != null) {
                                { onJumpToGlobalSearch(uiState.inDirSearch) }
                            } else null
                        )
                    }
                    uiState.viewMode == DirectoryContentViewMode.GRID -> {
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Fixed(2),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            uiState.contentError?.let { err ->
                                item(span = { GridItemSpan(2) }, key = "mob_grid_err") {
                                    InlineErrorBanner(message = err, onRetry = { session.reloadCurrentDirectory(forceRefresh = true) })
                                }
                            }

                            if (uiState.contentSubfolders.isNotEmpty()) {
                                items(uiState.contentSubfolders, key = { "mob_gsub_${it.nodeKey}" }) { folder ->
                                    MobileFolderGridCard(
                                        folder = folder,
                                        isPinned = directoryBrowserViewModel.isPinned(folder.ref),
                                        onClick = { session.openChildFolder(folder) }
                                    )
                                }
                            }

                            if (uiState.hasPrevPage) {
                                item(span = { GridItemSpan(2) }, key = "mob_grid_prev") {
                                    MobilePrevPageButton(
                                        isLoading = uiState.isLoadingPrev,
                                        loadedStartPage = uiState.loadedStartPage,
                                        onClick = { session.loadPreviousPage() }
                                    )
                                }
                            }

                            items(
                                items = uiState.contentItems,
                                key = { "mob_gitem_${it.id}" },
                                span = { m -> GridItemSpan(if (m.isVideo()) 1 else 2) }
                            ) { media ->
                                if (media.isVideo()) {
                                    MobileVideoGridCard(
                                        video = media,
                                        activeServerUrl = tokenManager.activeServerUrl,
                                        watchRecord = watchById[media.id],
                                        isHighlighted = uiState.highlightMediaId == media.id,
                                        onClick = {
                                            val (ctx, candidates) = resolveBrowserVideoPlayback(uiState, media)
                                            onPlayVideo(media, ctx, candidates)
                                        },
                                        onMoreClick = { actionTargetVideo = media }
                                    )
                                } else {
                                    MobileAudioRowItem(
                                        song = media,
                                        tokenManager = tokenManager,
                                        currentSongId = currentSongId,
                                        isPlaying = isAudioPlaying,
                                        isFavorite = media.id in favoriteSongIds,
                                        offlineRefreshTrigger = offlineRefreshTrigger,
                                        downloadStates = downloadStates,
                                        updatedCoverUrls = updatedCoverUrls,
                                        onClick = {
                                            val seeds = uiState.contentItems.filter { !it.isVideo() }
                                            val effRec = uiState.recursive || uiState.inDirSearch.isNotBlank()
                                            onPlayUnifiedDirectoryAudioQueue(
                                                currentRef, uiState.recursive, uiState.sortField.apiSortBy(effRec), uiState.sortDescending, uiState.inDirSearch, seeds, media.id
                                            )
                                        },
                                        onToggleFavorite = { onToggleFavorite(media.id) },
                                        onCancelDownload = { onCancelDownload(media) },
                                        onMoreClick = { onOpenAudioMore(media) }
                                    )
                                }
                            }

                            if (uiState.isLoadingNext) {
                                item(span = { GridItemSpan(2) }, key = "mob_grid_next") {
                                    Box(modifier = Modifier.fillMaxWidth().padding(14.dp), contentAlignment = Alignment.Center) {
                                        CircularProgressIndicator(color = GreenPrimary, modifier = Modifier.size(24.dp))
                                    }
                                }
                            }
                        }
                    }
                    else -> {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp)
                        ) {
                            uiState.contentError?.let { err ->
                                item(key = "mob_list_err") {
                                    InlineErrorBanner(message = err, onRetry = { session.reloadCurrentDirectory(forceRefresh = true) })
                                }
                            }

                            if (uiState.contentSubfolders.isNotEmpty()) {
                                items(uiState.contentSubfolders, key = { "mob_lsub_${it.nodeKey}" }) { folder ->
                                    val countParts = buildList {
                                        if (folder.videoCount > 0) add("${folder.videoCount} 视频")
                                        if (folder.audioCount > 0) add("${folder.audioCount} 音乐")
                                    }
                                    DirectoryListItem(
                                        name = folder.ref.displayName,
                                        subtitle = if (folder.subfolderCount > 0) "${folder.subfolderCount} 子目录" else null,
                                        countText = countParts.joinToString(" · ").ifEmpty { "${folder.totalCount}" },
                                        isPinned = directoryBrowserViewModel.isPinned(folder.ref),
                                        onClick = { session.openChildFolder(folder) }
                                    )
                                }
                            }

                            if (uiState.hasPrevPage) {
                                item(key = "mob_list_prev") {
                                    MobilePrevPageButton(
                                        isLoading = uiState.isLoadingPrev,
                                        loadedStartPage = uiState.loadedStartPage,
                                        onClick = { session.loadPreviousPage() }
                                    )
                                }
                            }

                            items(uiState.contentItems, key = { "mob_litem_${it.id}" }) { media ->
                                if (media.isVideo()) {
                                    val isFav = media.id in favoriteSongIds
                                    val isDownloaded = remember(media.id, offlineRefreshTrigger, tokenManager.token) {
                                        OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, media.id)
                                    }
                                    val taskKey = remember(media.id, tokenManager.serverUrl, tokenManager.username) {
                                        OfflineDownloadManager.taskKeyFor(tokenManager.serverUrl, tokenManager.username, media.id)
                                    }
                                    val downloadProgress = downloadStates[taskKey]
                                    val watchRec = watchById[media.id]
                                    val displayStatus = VideoWatchRepository.resolveDisplayStatus(
                                        episodeId = media.id,
                                        recordsById = watchById,
                                        nextUpEpisodeId = nextUpId
                                    )
                                    VideoListItem(
                                        video = media,
                                        activeServerUrl = tokenManager.activeServerUrl,
                                        watchRecord = watchRec,
                                        displayStatus = displayStatus,
                                        isFavorite = isFav,
                                        isDownloaded = isDownloaded,
                                        downloadProgress = downloadProgress,
                                        showDirectoryChip = uiState.recursive || uiState.inDirSearch.isNotBlank(),
                                        isHighlighted = uiState.highlightMediaId == media.id,
                                        onClick = {
                                            val (ctx, candidates) = resolveBrowserVideoPlayback(uiState, media)
                                            onPlayVideo(media, ctx, candidates)
                                        },
                                        onDirectoryClick = if (uiState.recursive || uiState.inDirSearch.isNotBlank()) {
                                            { session.openMediaParentDirectory(media) }
                                        } else null,
                                        onMoreClick = { actionTargetVideo = media }
                                    )
                                } else {
                                    MobileAudioRowItem(
                                        song = media,
                                        tokenManager = tokenManager,
                                        currentSongId = currentSongId,
                                        isPlaying = isAudioPlaying,
                                        isFavorite = media.id in favoriteSongIds,
                                        offlineRefreshTrigger = offlineRefreshTrigger,
                                        downloadStates = downloadStates,
                                        updatedCoverUrls = updatedCoverUrls,
                                        onClick = {
                                            val seeds = uiState.contentItems.filter { !it.isVideo() }
                                            val effRec = uiState.recursive || uiState.inDirSearch.isNotBlank()
                                            onPlayUnifiedDirectoryAudioQueue(
                                                currentRef, uiState.recursive, uiState.sortField.apiSortBy(effRec), uiState.sortDescending, uiState.inDirSearch, seeds, media.id
                                            )
                                        },
                                        onToggleFavorite = { onToggleFavorite(media.id) },
                                        onCancelDownload = { onCancelDownload(media) },
                                        onMoreClick = { onOpenAudioMore(media) }
                                    )
                                }
                            }

                            if (uiState.isLoadingNext) {
                                item(key = "mob_list_next") {
                                    Box(modifier = Modifier.fillMaxWidth().padding(14.dp), contentAlignment = Alignment.Center) {
                                        CircularProgressIndicator(color = GreenPrimary, modifier = Modifier.size(24.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 左侧滑出目录树抽屉
        if (showTreeDrawer) {
            MobileDirectoryTreeDrawer(
                uiState = uiState,
                onSelectFilter = { session.setMediaFilter(it) },
                onToggleExpand = { node -> session.toggleNodeExpanded(node.nodeKey) },
                onSelectNode = { node -> session.selectDirectory(node.ref, pushToHistory = true, alsoExpandInTree = true) },
                onRefreshTree = { session.refreshAll() },
                onDismiss = { showTreeDrawer = false }
            )
        }
    }

    // 收藏目录快捷管理弹窗
    pinnedForMenu?.let { pinned ->
        val idx = pinnedDirs.indexOfFirst { it.stableKey == pinned.stableKey }
        AlertDialog(
            onDismissRequest = { pinnedForMenu = null },
            containerColor = DarkSurface,
            title = { Text(pinned.displayName, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = { pinnedForMenu = null; pinnedToRename = pinned },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("重命名显示名称", color = Color.White, modifier = Modifier.fillMaxWidth()) }
                    if (idx > 0) {
                        TextButton(
                            onClick = {
                                directoryBrowserViewModel.movePinned(pinned.stableKey, -1)
                                videoViewModel.refreshLocalStores(resolveNextUp = false)
                                pinnedForMenu = null
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("上移一位", color = Color.White, modifier = Modifier.fillMaxWidth()) }
                    }
                    if (idx in 0 until pinnedDirs.lastIndex) {
                        TextButton(
                            onClick = {
                                directoryBrowserViewModel.movePinned(pinned.stableKey, 1)
                                videoViewModel.refreshLocalStores(resolveNextUp = false)
                                pinnedForMenu = null
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("下移一位", color = Color.White, modifier = Modifier.fillMaxWidth()) }
                    }
                    TextButton(
                        onClick = {
                            directoryBrowserViewModel.unpin(pinned.stableKey)
                            videoViewModel.refreshLocalStores(resolveNextUp = false)
                            pinnedForMenu = null
                            Toast.makeText(context, "已移除常用目录快捷入口", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("移除快捷入口（不删文件）", color = Color(0xFFFF6E6E), modifier = Modifier.fillMaxWidth()) }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { pinnedForMenu = null }) { Text("关闭", color = Color.Gray) } }
        )
    }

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
                        directoryBrowserViewModel.renamePinned(pinned.stableKey, nameInput)
                        videoViewModel.refreshLocalStores(resolveNextUp = false)
                        pinnedToRename = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary, contentColor = Color.Black)
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { pinnedToRename = null }) { Text("取消", color = Color.Gray) } }
        )
    }

    // 清除观看进度二次确认
    pendingClearWatched?.let { list ->
        AlertDialog(
            onDismissRequest = { pendingClearWatched = null },
            containerColor = DarkSurface,
            title = { Text("清除目录观看进度", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
            text = {
                Text(
                    text = "将清除当前范围内 ${list.size} 条视频的本地观看记录，不影响任何 NAS 原文件。",
                    color = Color.LightGray,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        list.forEach { videoViewModel.removeVideoWatchRecord(it.id) }
                        pendingClearWatched = null
                        Toast.makeText(context, "已清除 ${list.size} 条观看记录", Toast.LENGTH_SHORT).show()
                    }
                ) { Text("确认清除", color = Color(0xFFFF6E6E), fontWeight = FontWeight.Bold) }
            },
            dismissButton = { TextButton(onClick = { pendingClearWatched = null }) { Text("取消", color = Color.LightGray) } }
        )
    }

    // 视频「更多 ⋮」操作面板
    actionTargetVideo?.let { target ->
        val isDownloaded = OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, target.id)
        val hasDifferentDir = (uiState.recursive || uiState.inDirSearch.isNotBlank()) &&
            !target.parentPath.isNullOrBlank() &&
            !DirectoryRef.normalizeDirPath(target.parentPath).equals(uiState.selectedRef?.normalizedPath, ignoreCase = true)
        val (targetCtx, targetCandidates) = resolveBrowserVideoPlayback(uiState, target)
        VideoActionSheet(
            video = target,
            watchRecord = videoViewModel.watchRecordsById[target.id],
            isFavorite = target.id in favoriteSongIds,
            isDownloaded = isDownloaded,
            canOpenDirectory = hasDifferentDir,
            onDismiss = { actionTargetVideo = null },
            onOpenDirectory = if (hasDifferentDir) {
                { session.openMediaParentDirectory(target) }
            } else null,
            onToggleFavorite = { onToggleFavorite(target.id) },
            onAddToPlaylist = { onAddToPlaylist(target) },
            onStartDownload = { onStartDownload(target) },
            onEditTags = { onEditTags(target) },
            onMarkCompleted = {
                videoViewModel.markVideoCompleted(target, targetCtx)
                Toast.makeText(context, "已标记为已看完", Toast.LENGTH_SHORT).show()
            },
            onRestartFromBeginning = { onRestartVideo(target, targetCtx, targetCandidates) },
            onRemoveWatchRecord = {
                videoViewModel.removeVideoWatchRecord(target.id)
                Toast.makeText(context, "已移除观看记录", Toast.LENGTH_SHORT).show()
            }
        )
    }
}

@Composable
private fun MobilePrevPageButton(
    isLoading: Boolean,
    loadedStartPage: Int,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        OutlinedButton(onClick = onClick, enabled = !isLoading, shape = RoundedCornerShape(18.dp)) {
            if (isLoading) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), color = GreenPrimary, strokeWidth = 2.dp)
                Spacer(modifier = Modifier.width(8.dp))
                Text("正在加载前面条目...", color = Color.LightGray, fontSize = 12.sp)
            } else {
                Icon(Icons.Default.ExpandLess, contentDescription = null, tint = GreenPrimary, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("加载前面条目（当前第 $loadedStartPage 页起）", color = GreenPrimary, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun MobileFolderGridCard(
    folder: DirectoryTreeNode,
    isPinned: Boolean,
    onClick: () -> Unit
) {
    Surface(
        color = DarkSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, Color(0xFF282828)),
        modifier = Modifier.fillMaxWidth().clickable { onClick() }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = if (isPinned) Icons.Default.Star else Icons.Default.Folder,
                contentDescription = null,
                tint = if (isPinned) GreenPrimary else Color(0xFFFFC107),
                modifier = Modifier.size(22.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = folder.ref.displayName,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${DirectoryTreeHelpers.formatCompactCount(folder.totalCount)} 项",
                    color = Color.Gray,
                    fontSize = 11.sp,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun MobileVideoGridCard(
    video: MediaFileDto,
    activeServerUrl: String,
    watchRecord: VideoWatchRecord?,
    isHighlighted: Boolean,
    onClick: () -> Unit,
    onMoreClick: () -> Unit
) {
    val coverUrl = remember(video.coverArt, activeServerUrl) {
        WebMusicNetwork.buildCoverUrl(activeServerUrl, video.coverArt)
    }
    val epBadge = remember(video.id, video.filePath, video.title) {
        VideoEpisodeSorter.extractEpisodeKey(video.filePath, video.title).badge
    }
    val progress = watchRecord?.progressFraction ?: 0f

    Surface(
        color = DarkSurface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(if (isHighlighted) 1.5.dp else 1.dp, if (isHighlighted) GreenPrimary else Color(0xFF282828)),
        modifier = Modifier.fillMaxWidth().clickable { onClick() }
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .background(Brush.linearGradient(listOf(Color(0xFF1F3B2C), Color(0xFF121815)))),
                contentAlignment = Alignment.Center
            ) {
                if (!coverUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = coverUrl,
                        contentDescription = video.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(Icons.Default.PlayCircleOutline, contentDescription = null, tint = Color.White.copy(alpha = 0.6f), modifier = Modifier.size(34.dp))
                }
                if (!epBadge.isNullOrBlank()) {
                    Surface(
                        color = Color.Black.copy(alpha = 0.72f),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.align(Alignment.TopStart).padding(6.dp)
                    ) {
                        Text(epBadge, color = Color.White, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp))
                    }
                }
                if (watchRecord?.status == PersistedWatchStatus.COMPLETED) {
                    Surface(
                        color = GreenPrimary.copy(alpha = 0.9f),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                    ) {
                        Text("已看", color = Color.Black, fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp))
                    }
                }
                if (progress > 0f) {
                    Box(
                        modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color.White.copy(alpha = 0.25f))
                    ) {
                        Box(modifier = Modifier.fillMaxWidth(progress.coerceIn(0.05f, 1f)).height(3.dp).background(GreenPrimary))
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = video.title?.ifBlank { null } ?: "视频 #${video.id}",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    minLines = 2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onMoreClick, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.MoreVert, contentDescription = "更多", tint = Color.Gray, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun MobileAudioRowItem(
    song: MediaFileDto,
    tokenManager: TokenManager,
    currentSongId: Int?,
    isPlaying: Boolean,
    isFavorite: Boolean,
    offlineRefreshTrigger: Int,
    downloadStates: Map<String, Float>,
    updatedCoverUrls: Map<Int, String>,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    onCancelDownload: () -> Unit,
    onMoreClick: () -> Unit
) {
    val context = LocalContext.current
    val isCurrent = currentSongId == song.id
    val isDownloaded = remember(song.id, offlineRefreshTrigger, tokenManager.token) {
        OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, song.id)
    }
    val taskKey = remember(song.id, tokenManager.serverUrl, tokenManager.username) {
        OfflineDownloadManager.taskKeyFor(tokenManager.serverUrl, tokenManager.username, song.id)
    }
    val downloadProgress = downloadStates[taskKey]
    val coverUrl = updatedCoverUrls[song.id] ?: WebMusicNetwork.buildCoverUrl(tokenManager.activeServerUrl, song.coverArt)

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
            MediaCover(coverUrl = coverUrl, isCurrent = isCurrent, isPlaying = isPlaying, size = 44.dp)
        },
        trailingContent = {
            AudioRowTrailingActions(
                isFavorite = isFavorite,
                showFavorite = true,
                downloadProgress = downloadProgress,
                onToggleFavorite = onToggleFavorite,
                onCancelDownload = onCancelDownload,
                onMoreClick = onMoreClick
            )
        },
        modifier = Modifier
            .clickable { onClick() }
            .padding(horizontal = 4.dp)
    )
}
