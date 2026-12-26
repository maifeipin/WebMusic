package com.maifeipin.webmusic.ui.video

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.player.DirectoryResumeAction
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import com.maifeipin.webmusic.core.storage.OfflineDownloadManager
import com.maifeipin.webmusic.ui.components.EmptyStateView
import com.maifeipin.webmusic.ui.components.ErrorRetryView
import com.maifeipin.webmusic.ui.components.InlineErrorBanner
import com.maifeipin.webmusic.ui.components.LoadingStateView
import com.maifeipin.webmusic.ui.directory.DirectoryBreadcrumb
import com.maifeipin.webmusic.ui.directory.DirectoryListItem
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary

/**
 * 视频目录沉浸页：
 * 进入目录后隐藏全局继续观看与首页切换栏，保留顶部导航、面包屑、续播/收藏主操作、排序/递归开关、
 * 子目录与支持双向跳页定位的视频列表。
 */
@Composable
fun VideoDirectoryScreen(
    state: DirectoryViewState,
    viewModel: VideoViewModel,
    tokenManager: TokenManager,
    favoriteSongIds: Set<Int>,
    offlineRefreshTrigger: Int,
    downloadStates: Map<String, Float>,
    onBackClick: () -> Unit,
    onPlayVideo: (MediaFileDto, VideoPlaybackContext, List<MediaFileDto>) -> Unit,
    onRestartVideo: (MediaFileDto, VideoPlaybackContext, List<MediaFileDto>) -> Unit,
    onToggleFavorite: (Int) -> Unit,
    onAddToPlaylist: (MediaFileDto) -> Unit,
    onStartDownload: (MediaFileDto) -> Unit,
    onEditTags: (MediaFileDto) -> Unit
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val listState = rememberLazyListState()
    var showOverflowMenu by remember { mutableStateOf(false) }
    var actionTargetVideo by remember { mutableStateOf<MediaFileDto?>(null) }
    var pendingClearCount by remember { mutableStateOf<Int?>(null) }

    val watchRecordsById = viewModel.watchRecordsById
    val isPinned = remember(state.ref.stableKey, viewModel.pinnedDirectories) {
        viewModel.isPinned(state.ref)
    }

    val directoryPlaybackContext = remember(state.ref, state.recursive, state.sortDescending) {
        VideoPlaybackContext.forDirectory(state.ref, state.recursive, state.sortDescending)
    }

    // 动态推导当前目录的续播主按钮与 NEXT_UP 目标集（永不持久化 NEXT_UP）
    val effectivePlaylist = remember(state.fullPlaylist, state.videos) {
        state.fullPlaylist.ifEmpty { state.videos }
    }
    val resumeAction = remember(effectivePlaylist, watchRecordsById) {
        VideoWatchRepository.resolveDirectoryAction(effectivePlaylist, watchRecordsById)
    }
    val nextUpId = (resumeAction as? DirectoryResumeAction.ContinueNextUp)?.nextEpisode?.id

    val watchedCount = remember(effectivePlaylist, watchRecordsById) {
        effectivePlaylist.count { ep ->
            watchRecordsById[ep.id]?.status == PersistedWatchStatus.COMPLETED
        }
    }

    // 仅在用户主动切换排序或递归开关并加载完成后回滚到列表顶部，不干扰搜索定位高亮与返回时的滚动位置
    var handledScrollToTopEventId by remember(state.ref.stableKey) { mutableLongStateOf(state.scrollToTopEventId) }
    LaunchedEffect(state.scrollToTopEventId, state.isLoading) {
        if (state.scrollToTopEventId > handledScrollToTopEventId && !state.isLoading && state.error == null) {
            handledScrollToTopEventId = state.scrollToTopEventId
            listState.scrollToItem(0)
        }
    }

    // 从搜索定位进入目标视频（如第 300 集）后，自动滚动到目标行
    var scrolledToHighlightId by remember(state.ref.stableKey, state.highlightMediaId) { mutableStateOf<Int?>(null) }
    LaunchedEffect(state.videos, state.highlightMediaId) {
        val targetId = state.highlightMediaId ?: return@LaunchedEffect
        if (scrolledToHighlightId == targetId) return@LaunchedEffect
        val idxInVideos = state.videos.indexOfFirst { it.id == targetId }
        if (idxInVideos >= 0) {
            scrolledToHighlightId = targetId
            // 偏移量 = 子目录数 + 可能存在的「加载前序剧集」按钮
            val offset = state.subfolders.size + (if (state.hasPrevPage) 1 else 0)
            listState.scrollToItem((offset + idxInVideos).coerceAtLeast(0))
        }
    }

    // 触底自动加载下一页（错误态下禁止自动循环重试，等待用户点击重试）
    val shouldLoadMore = remember(
        state.videos.size,
        state.totalVideos,
        state.isLoading,
        state.isLoadingNext,
        state.hasNextPage,
        state.error
    ) {
        derivedStateOf {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val totalListItems = state.subfolders.size + state.videos.size + (if (state.hasPrevPage) 1 else 0)
            state.hasNextPage &&
                !state.isLoading &&
                !state.isLoadingNext &&
                state.error == null &&
                lastVisible >= totalListItems - 6
        }
    }
    LaunchedEffect(shouldLoadMore.value) {
        if (shouldLoadMore.value) {
            viewModel.loadNextDirectoryPage()
        }
    }

    // 滚动收起软键盘
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) {
            focusManager.clearFocus()
            keyboardController?.hide()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
    ) {
        // 1. 顶部目录栏：返回 + 目录名 + 目录内搜索 + 更多菜单
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBackClick) {
                Icon(
                    imageVector = Icons.Default.ArrowBack,
                    contentDescription = "返回",
                    tint = Color.White
                )
            }
            Text(
                text = state.ref.displayName,
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = { viewModel.setDirectorySearchActive(!state.searchActive) }) {
                Icon(
                    imageVector = if (state.searchActive) Icons.Default.SearchOff else Icons.Default.Search,
                    contentDescription = "在当前目录搜索",
                    tint = if (state.searchActive || state.inDirectorySearch.isNotEmpty()) GreenPrimary else Color.LightGray
                )
            }
            Box {
                IconButton(onClick = { showOverflowMenu = true }) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "目录操作",
                        tint = Color.LightGray
                    )
                }
                DropdownMenu(
                    expanded = showOverflowMenu,
                    onDismissRequest = { showOverflowMenu = false },
                    modifier = Modifier.background(DarkSurface)
                ) {
                    DropdownMenuItem(
                        text = { Text(if (isPinned) "取消收藏目录" else "收藏到首页常用目录", color = Color.White) },
                        leadingIcon = {
                            Icon(
                                imageVector = if (isPinned) Icons.Default.Star else Icons.Default.StarBorder,
                                contentDescription = null,
                                tint = GreenPrimary
                            )
                        },
                        onClick = {
                            showOverflowMenu = false
                            val pinned = viewModel.togglePin(state.ref)
                            Toast.makeText(
                                context,
                                if (pinned) "已固定到视频首页常用目录" else "已移除常用目录快捷入口",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("刷新当前目录", color = Color.White) },
                        leadingIcon = {
                            Icon(Icons.Default.Refresh, contentDescription = null, tint = Color.LightGray)
                        },
                        onClick = {
                            showOverflowMenu = false
                            viewModel.reloadCurrentDirectory()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("清除本目录观看进度", color = Color(0xFFFF6E6E)) },
                        leadingIcon = {
                            Icon(Icons.Default.CleaningServices, contentDescription = null, tint = Color(0xFFFF6E6E))
                        },
                        onClick = {
                            showOverflowMenu = false
                            val affected = viewModel.countCurrentDirectoryProgress()
                            if (affected == 0) {
                                Toast.makeText(context, "当前范围内暂无观看记录", Toast.LENGTH_SHORT).show()
                            } else {
                                pendingClearCount = affected
                            }
                        }
                    )
                }
            }
        }

        // 可展开的目录内搜索框（默认限定当前目录子树，可一键切换搜全库）
        if (state.searchActive) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = state.inDirectorySearch,
                    onValueChange = { viewModel.updateDirectorySearchQuery(it) },
                    placeholder = {
                        Text(
                            text = "在「${state.ref.displayName}」中搜索...",
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    trailingIcon = {
                        if (state.inDirectorySearch.isNotEmpty()) {
                            IconButton(onClick = { viewModel.updateDirectorySearchQuery("") }) {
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
                    modifier = Modifier.weight(1f)
                )
                if (state.inDirectorySearch.isNotBlank()) {
                    OutlinedButton(
                        onClick = { viewModel.jumpFromDirectorySearchToGlobalSearch(state.inDirectorySearch) },
                        shape = RoundedCornerShape(18.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        border = BorderStroke(1.dp, GreenPrimary.copy(alpha = 0.6f))
                    ) {
                        Text("搜全库", color = GreenPrimary, fontSize = 12.sp)
                    }
                }
            }
        }

        // 2. 可横滑面包屑
        DirectoryBreadcrumb(
            rootLabel = "全部视频",
            currentRef = state.ref,
            onNavigateRoot = { viewModel.navigateToRoot() },
            onNavigateSegment = { seg -> viewModel.navigateToBreadcrumb(seg) }
        )

        // 3. 紧凑目录摘要 + 续播主按钮 + 收藏按钮
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val summaryText = buildString {
                if (state.subfolders.isNotEmpty()) {
                    append("${state.subfolders.size} 个子目录")
                    if (state.totalVideos > 0) append(" · ")
                }
                if (state.totalVideos > 0 || state.subfolders.isEmpty()) {
                    append("${state.totalVideos} 集")
                }
                if (watchedCount > 0) {
                    append(" · 已观看 $watchedCount 集")
                }
            }
            Text(text = summaryText, color = Color.Gray, fontSize = 12.sp)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val primaryBtnText = when (val act = resumeAction) {
                    is DirectoryResumeAction.ResumeInProgress -> {
                        val badge = VideoEpisodeSorter.extractEpisodeKey(act.episode.filePath, act.episode.title).badge
                            ?: act.episode.title?.take(10) ?: "当前"
                        if (act.positionMs > 0L) "继续观看 $badge · ${VideoProgressStore.formatPosition(act.positionMs)}"
                        else "继续观看 $badge"
                    }
                    is DirectoryResumeAction.ContinueNextUp -> {
                        val badge = VideoEpisodeSorter.extractEpisodeKey(act.nextEpisode.filePath, act.nextEpisode.title).badge
                            ?: act.nextEpisode.title?.take(10) ?: "下一集"
                        "继续下一集 $badge"
                    }
                    is DirectoryResumeAction.PlayFromStart -> "从头连播"
                    null -> "暂无可播视频"
                }

                Button(
                    onClick = {
                        val target = when (val act = resumeAction) {
                            is DirectoryResumeAction.ResumeInProgress -> act.episode
                            is DirectoryResumeAction.ContinueNextUp -> act.nextEpisode
                            is DirectoryResumeAction.PlayFromStart -> act.firstEpisode
                            null -> null
                        }
                        if (target != null) {
                            onPlayVideo(target, directoryPlaybackContext, effectivePlaylist)
                        }
                    },
                    enabled = resumeAction != null,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = GreenPrimary,
                        contentColor = Color.Black
                    ),
                    shape = RoundedCornerShape(20.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = primaryBtnText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedIconButton(
                    onClick = {
                        val pinned = viewModel.togglePin(state.ref)
                        Toast.makeText(
                            context,
                            if (pinned) "已收藏到视频首页" else "已取消收藏目录",
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    border = BorderStroke(
                        1.dp,
                        if (isPinned) GreenPrimary else Color(0xFF3A3A3A)
                    ),
                    colors = IconButtonDefaults.outlinedIconButtonColors(
                        containerColor = if (isPinned) GreenPrimary.copy(alpha = 0.16f) else Color.Transparent
                    )
                ) {
                    Icon(
                        imageVector = if (isPinned) Icons.Default.Star else Icons.Default.StarBorder,
                        contentDescription = if (isPinned) "取消收藏目录" else "收藏目录",
                        tint = if (isPinned) GreenPrimary else Color.LightGray,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // 4. 紧凑排序与递归展开控制条
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    color = Color.White.copy(alpha = 0.08f),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.clickable { viewModel.toggleDirectorySortOrder() }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = if (state.sortDescending) Icons.Default.ArrowDownward else Icons.Default.ArrowUpward,
                            contentDescription = null,
                            tint = GreenPrimary,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = if (state.recursive) {
                                if (state.sortDescending) "分季集号 降序" else "分季集号 升序"
                            } else {
                                if (state.sortDescending) "集号 降序" else "集号 升序"
                            },
                            color = Color.White,
                            fontSize = 12.sp
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "包含子目录",
                        color = if (state.recursive) GreenPrimary else Color.LightGray,
                        fontSize = 12.sp
                    )
                    Switch(
                        checked = state.recursive,
                        onCheckedChange = { viewModel.toggleDirectoryRecursive(it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.Black,
                            checkedTrackColor = GreenPrimary
                        )
                    )
                }
            }
        }

        HorizontalDivider(color = Color(0xFF262626))

        // 5. 内容区：子目录 + 双向分页视频列表
        if (state.isLoading && state.subfolders.isEmpty() && state.videos.isEmpty()) {
            LoadingStateView()
        } else if (state.error != null && state.subfolders.isEmpty() && state.videos.isEmpty()) {
            ErrorRetryView(
                message = state.error.orEmpty(),
                onRetry = { viewModel.reloadCurrentDirectory() }
            )
        } else if (state.subfolders.isEmpty() && state.videos.isEmpty()) {
            EmptyStateView(
                message = if (state.inDirectorySearch.isNotBlank()) {
                    "当前目录下未找到「${state.inDirectorySearch}」"
                } else {
                    "该目录暂无视频文件\n可开启上方「包含子目录」查看深层内容"
                },
                actionLabel = if (state.inDirectorySearch.isNotBlank()) "在全库搜索" else null,
                onAction = if (state.inDirectorySearch.isNotBlank()) {
                    { viewModel.jumpFromDirectorySearchToGlobalSearch(state.inDirectorySearch) }
                } else null
            )
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                state.error?.let { err ->
                    InlineErrorBanner(
                        message = err,
                        onRetry = {
                            if (state.videos.isNotEmpty() && state.hasNextPage) {
                                viewModel.loadNextDirectoryPage()
                            } else {
                                viewModel.reloadCurrentDirectory()
                            }
                        }
                    )
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 20.dp)
                ) {
                    // 子目录区（非递归或有子目录时始终置顶，方便继续钻取）
                    if (state.subfolders.isNotEmpty()) {
                        items(state.subfolders, key = { "sub_${it.sourceId}_${it.dbPath ?: it.path}" }) { folder ->
                            val childRef = DirectoryRef(
                                sourceId = folder.sourceId ?: state.ref.sourceId,
                                path = folder.dbPath ?: folder.path,
                                displayName = folder.name,
                                parentPath = state.ref.normalizedPath,
                                sourceName = state.ref.sourceName
                            )
                            DirectoryListItem(
                                name = folder.name,
                                countText = "${folder.count} 部",
                                isPinned = viewModel.isPinned(childRef),
                                onClick = { viewModel.openDirectory(childRef) }
                            )
                        }
                    }

                    // 跳页定位到第 300 集等非第 1 页位置时，顶部提供加载前序剧集入口
                    if (state.hasPrevPage) {
                        item(key = "load_prev_page") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                OutlinedButton(
                                    onClick = { viewModel.loadPreviousDirectoryPage() },
                                    enabled = !state.isLoadingPrev,
                                    shape = RoundedCornerShape(18.dp)
                                ) {
                                    if (state.isLoadingPrev) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(14.dp),
                                            color = GreenPrimary,
                                            strokeWidth = 2.dp
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text("正在加载前序剧集...", color = Color.LightGray, fontSize = 12.sp)
                                    } else {
                                        Icon(
                                            imageVector = Icons.Default.ExpandLess,
                                            contentDescription = null,
                                            tint = GreenPrimary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = "加载前序剧集（前方还有 ${(state.loadedStartPage - 1) * VideoViewModel.PAGE_SIZE} 集）",
                                            color = GreenPrimary,
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 视频列表区
                    items(state.videos, key = { "vid_${it.id}" }) { mv ->
                        val isFav = favoriteSongIds.contains(mv.id)
                        val isDownloaded = remember(mv.id, offlineRefreshTrigger, tokenManager.token) {
                            OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, mv.id)
                        }
                        val downloadTaskKey = remember(mv.id, tokenManager.serverUrl, tokenManager.username) {
                            OfflineDownloadManager.taskKeyFor(tokenManager.serverUrl, tokenManager.username, mv.id)
                        }
                        val downloadProgress = downloadStates[downloadTaskKey]
                        val watchRec = watchRecordsById[mv.id]
                        val displayStatus = VideoWatchRepository.resolveDisplayStatus(
                            episodeId = mv.id,
                            recordsById = watchRecordsById,
                            nextUpEpisodeId = nextUpId
                        )

                        val isInDirSearch = state.inDirectorySearch.isNotBlank()
                        VideoListItem(
                            video = mv,
                            activeServerUrl = tokenManager.activeServerUrl,
                            watchRecord = watchRec,
                            displayStatus = displayStatus,
                            isFavorite = isFav,
                            isDownloaded = isDownloaded,
                            downloadProgress = downloadProgress,
                            showDirectoryChip = state.recursive || isInDirSearch,
                            isHighlighted = state.highlightMediaId == mv.id,
                            onClick = {
                                val (itemCtx, itemCandidates) = resolveDirectoryItemPlayback(state, mv)
                                onPlayVideo(mv, itemCtx, itemCandidates)
                            },
                            onDirectoryClick = if (state.recursive || isInDirSearch) {
                                { viewModel.openVideoParentDirectory(mv) }
                            } else null,
                            onMoreClick = { actionTargetVideo = mv }
                        )
                    }

                    if (state.isLoadingNext) {
                        item(key = "load_next_page") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(color = GreenPrimary, modifier = Modifier.size(26.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    // 清除目录观看进度二次确认弹窗（明确范围与影响条数，防止误删整个 NAS 进度）
    pendingClearCount?.let { affected ->
        val scopeDesc = if (state.recursive) {
            "「${state.ref.displayName}」及其全部子目录（递归）"
        } else {
            "「${state.ref.displayName}」直属目录（不包含子目录）"
        }
        AlertDialog(
            onDismissRequest = { pendingClearCount = null },
            containerColor = DarkSurface,
            title = { Text("清除目录观看进度", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp) },
            text = {
                Text(
                    text = "范围：$scopeDesc\n预计清除：$affected 条观看进度与已看完标记。\n\n此操作仅清除本账号的本地观看记录，不会删除任何视频文件。",
                    color = Color.LightGray,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingClearCount = null
                        val removed = viewModel.clearCurrentDirectoryProgress()
                        Toast.makeText(context, "已清除 $removed 条观看记录", Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Text("确认清除", color = Color(0xFFFF6E6E), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingClearCount = null }) {
                    Text("取消", color = Color.LightGray)
                }
            }
        )
    }

    // 条目「更多 ⋮」操作面板
    actionTargetVideo?.let { target ->
        val isDownloaded = OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, target.id)
        val isInDirSearch = state.inDirectorySearch.isNotBlank()
        val hasDifferentDir = (state.recursive || isInDirSearch) && !target.parentPath.isNullOrBlank() &&
            !DirectoryRef.normalizeDirPath(target.parentPath).equals(state.ref.normalizedPath, ignoreCase = true)
        val (targetCtx, targetCandidates) = resolveDirectoryItemPlayback(state, target)
        VideoActionSheet(
            video = target,
            watchRecord = watchRecordsById[target.id],
            isFavorite = favoriteSongIds.contains(target.id),
            isDownloaded = isDownloaded,
            canOpenDirectory = hasDifferentDir,
            onDismiss = { actionTargetVideo = null },
            onOpenDirectory = if (hasDifferentDir) {
                { viewModel.openVideoParentDirectory(target) }
            } else null,
            onToggleFavorite = { onToggleFavorite(target.id) },
            onAddToPlaylist = { onAddToPlaylist(target) },
            onStartDownload = { onStartDownload(target) },
            onEditTags = { onEditTags(target) },
            onMarkCompleted = {
                viewModel.markVideoCompleted(target, targetCtx)
                Toast.makeText(context, "已标记为已看完", Toast.LENGTH_SHORT).show()
            },
            onRestartFromBeginning = {
                onRestartVideo(target, targetCtx, targetCandidates)
            },
            onRemoveWatchRecord = {
                viewModel.removeVideoWatchRecord(target.id)
                Toast.makeText(context, "已移除观看记录", Toast.LENGTH_SHORT).show()
            }
        )
    }
}
