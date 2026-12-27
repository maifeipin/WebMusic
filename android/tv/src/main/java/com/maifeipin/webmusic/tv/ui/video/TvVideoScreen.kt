package com.maifeipin.webmusic.tv.ui.video

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.player.DirectoryResumeAction
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvContextMenuDialog
import com.maifeipin.webmusic.tv.ui.components.TvEmptyOrErrorCard
import com.maifeipin.webmusic.tv.ui.components.TvFolderTileCard
import com.maifeipin.webmusic.tv.ui.components.TvLoadingPane
import com.maifeipin.webmusic.tv.ui.components.TvMenuActionItem
import com.maifeipin.webmusic.tv.ui.components.TvVideoCardFormatter
import com.maifeipin.webmusic.tv.ui.components.TvVideoListRow
import com.maifeipin.webmusic.tv.ui.components.TvVideoPosterCard
import com.maifeipin.webmusic.tv.ui.focus.TvConfirmDialog
import com.maifeipin.webmusic.tv.ui.focus.TvDirectoryLayoutMapper
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.focus.TvFocusMemory
import com.maifeipin.webmusic.tv.ui.focus.TvFocusSnapshot
import com.maifeipin.webmusic.tv.ui.focus.TvRestoreGridFocusEffect
import com.maifeipin.webmusic.tv.ui.focus.TvRestoreListFocusEffect
import com.maifeipin.webmusic.tv.ui.focus.rememberTvItemFocusRegistry
import com.maifeipin.webmusic.tv.ui.focus.tvFocusItem
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.tv.ui.theme.TvVideoViewMode
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.host.WebMusicHostState
import com.maifeipin.webmusic.ui.video.DirectoryViewState
import com.maifeipin.webmusic.ui.video.VideoHomeTab
import com.maifeipin.webmusic.ui.video.VideoRoute
import com.maifeipin.webmusic.ui.video.VideoViewModel

/**
 * TV 视频全功能页（阶段 3.1E-2 核心 P0）：
 * 1. 视频主页：目录（固定目录 + 扫描源）/ 全部视频（分类筛选 + 排序）/ 最近观看；
 * 2. 视频目录钻取页：面包屑导航、大卡片网格（默认 3 列，超大字号自动 2 列）/ 大字紧凑列表一键切换并持久化记忆；
 * 3. 深分页遥控器焦点记忆：从第 300 集进入播放器退出后，或子目录按返回键退回上级目录时，精确恢复滚动位置与焦点；
 * 4. 完整支持搜索定位跳转（含双向分页加载前页 / 后页）与遥控器菜单键上下文操作。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvVideoScreen(
    host: WebMusicHostState,
    focusMemory: TvFocusMemory,
    viewMode: TvVideoViewMode,
    onChangeViewMode: (TvVideoViewMode) -> Unit,
    firstFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onOpenWorkDetail: (Int) -> Unit = {},
    preferPosterWall: Boolean = true,
    onConsumePreferPosterWall: (Boolean) -> Unit = {},
    onDirectoryPopBack: () -> Unit = { host.library.videoViewModel.popBack() },
    onOpenGlobalSearch: () -> Unit
) {
    val videoVm = host.library.videoViewModel

    LaunchedEffect(host.auth.isAuthenticated) {
        if (host.auth.isAuthenticated) {
            videoVm.onVideoTabActiveChanged(true)
        }
    }

    // 目录钻取栈内按系统返回键：逐级退回上级目录；若由搜索/收藏定位进入，退完该目录后自动回退至原页面与焦点
    BackHandler(enabled = host.video.activeSong == null && videoVm.navStack.canPop) {
        onDirectoryPopBack()
    }

    val currentRoute = videoVm.navStack.current
    val dirState = videoVm.directoryState

    if (currentRoute is VideoRoute.Directory && dirState != null) {
        TvVideoDirectoryDetailPane(
            host = host,
            videoVm = videoVm,
            dirState = dirState,
            focusMemory = focusMemory,
            viewMode = viewMode,
            onChangeViewMode = onChangeViewMode,
            firstFocusRequester = firstFocusRequester,
            leftRailFocusRequester = leftRailFocusRequester,
            focusRestoreToken = focusRestoreToken,
            onDirectoryPopBack = onDirectoryPopBack,
            onOpenGlobalSearch = onOpenGlobalSearch
        )
    } else {
        val activeTab = (currentRoute as? VideoRoute.Home)?.tab ?: VideoHomeTab.DIRECTORY
        TvVideoHomePane(
            host = host,
            videoVm = videoVm,
            activeTab = activeTab,
            showPosterWall = preferPosterWall,
            onSetShowPosterWall = onConsumePreferPosterWall,
            focusMemory = focusMemory,
            viewMode = viewMode,
            onChangeViewMode = onChangeViewMode,
            firstFocusRequester = firstFocusRequester,
            leftRailFocusRequester = leftRailFocusRequester,
            focusRestoreToken = focusRestoreToken,
            onOpenWorkDetail = onOpenWorkDetail,
            onOpenGlobalSearch = onOpenGlobalSearch
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvVideoHomePane(
    host: WebMusicHostState,
    videoVm: VideoViewModel,
    activeTab: VideoHomeTab,
    showPosterWall: Boolean,
    onSetShowPosterWall: (Boolean) -> Unit,
    focusMemory: TvFocusMemory,
    viewMode: TvVideoViewMode,
    onChangeViewMode: (TvVideoViewMode) -> Unit,
    firstFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onOpenWorkDetail: (Int) -> Unit,
    onOpenGlobalSearch: () -> Unit
) {
    var menuVideo by remember { mutableStateOf<MediaFileDto?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 顶部子页签（默认海报墙，保留目录 / 全部视频 / 最近观看）+ 视图切换 + 搜索快捷入口
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvActionChip(
                    label = "海报墙",
                    selected = showPosterWall,
                    modifier = Modifier
                        .focusRequester(firstFocusRequester)
                        .focusProperties { left = leftRailFocusRequester },
                    onClick = { onSetShowPosterWall(true) }
                )
                VideoHomeTab.values().forEach { tab ->
                    val label = when (tab) {
                        VideoHomeTab.DIRECTORY -> "目录"
                        VideoHomeTab.LIST -> "全部视频"
                        VideoHomeTab.RECENT -> "最近观看"
                    }
                    TvActionChip(
                        label = label,
                        selected = !showPosterWall && activeTab == tab,
                        onClick = {
                            onSetShowPosterWall(false)
                            videoVm.selectHomeTab(tab)
                        }
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!showPosterWall && activeTab != VideoHomeTab.DIRECTORY) {
                    TvActionChip(
                        label = if (viewMode == TvVideoViewMode.GRID) "大卡片网格" else "大字列表",
                        icon = if (viewMode == TvVideoViewMode.GRID) Icons.Default.GridView else Icons.AutoMirrored.Filled.FormatListBulleted,
                        onClick = {
                            onChangeViewMode(
                                if (viewMode == TvVideoViewMode.GRID) TvVideoViewMode.LIST else TvVideoViewMode.GRID
                            )
                        }
                    )
                }
                TvActionChip(
                    label = "搜索",
                    icon = Icons.Default.Search,
                    onClick = onOpenGlobalSearch
                )
            }
        }

        if (showPosterWall) {
            TvVideoWorkWallPane(
                host = host,
                workVm = host.library.videoWorkViewModel,
                focusMemory = focusMemory,
                leftRailFocusRequester = leftRailFocusRequester,
                firstFocusRequester = firstFocusRequester,
                focusRestoreToken = focusRestoreToken,
                onOpenWorkDetail = onOpenWorkDetail,
                onSwitchToDirectory = {
                    onSetShowPosterWall(false)
                    videoVm.selectHomeTab(VideoHomeTab.DIRECTORY)
                }
            )
        } else {
            when (activeTab) {
                VideoHomeTab.DIRECTORY -> {
                    TvVideoRootDirectoryList(
                        videoVm = videoVm,
                        focusMemory = focusMemory,
                        leftRailFocusRequester = leftRailFocusRequester,
                        firstFocusRequester = firstFocusRequester,
                        focusRestoreToken = focusRestoreToken
                    )
                }
                VideoHomeTab.LIST -> {
                    TvVideoAllListPane(
                        host = host,
                        videoVm = videoVm,
                        viewMode = viewMode,
                        focusMemory = focusMemory,
                        leftRailFocusRequester = leftRailFocusRequester,
                        firstFocusRequester = firstFocusRequester,
                        focusRestoreToken = focusRestoreToken,
                        onMenuVideo = { menuVideo = it }
                    )
                }
                VideoHomeTab.RECENT -> {
                    TvVideoRecentPane(
                        host = host,
                        videoVm = videoVm,
                        viewMode = viewMode,
                        focusMemory = focusMemory,
                        leftRailFocusRequester = leftRailFocusRequester,
                        firstFocusRequester = firstFocusRequester,
                        focusRestoreToken = focusRestoreToken
                    )
                }
            }
        }
    }

    menuVideo?.let { video ->
        val isFav = host.library.favoriteSongIds.contains(video.id)
        TvContextMenuDialog(
            title = video.title ?: "视频 #${video.id}",
            subtitle = video.parentPath ?: video.filePath,
            actions = listOf(
                TvMenuActionItem("立即播放") {
                    host.video.openVideo(
                        song = video,
                        candidates = listOf(video),
                        playbackContext = VideoPlaybackContext.forMediaItem(video)
                    )
                },
                TvMenuActionItem("定位到所在目录", "直达所属目录并高亮本视频") {
                    videoVm.openVideoParentDirectory(video)
                },
                TvMenuActionItem(if (isFav) "取消收藏" else "加入收藏") {
                    host.library.toggleFavorite(video.id)
                }
            ),
            onDismiss = { menuVideo = null }
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvVideoRootDirectoryList(
    videoVm: VideoViewModel,
    focusMemory: TvFocusMemory,
    leftRailFocusRequester: FocusRequester,
    firstFocusRequester: FocusRequester,
    focusRestoreToken: Long
) {
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val pinned = videoVm.pinnedDirectories
    val sources = videoVm.rootSources
    val gridState = rememberLazyGridState()
    val registry = rememberTvItemFocusRegistry()
    val routeKey = "video_home_root"

    val allKeys = remember(pinned, sources) {
        buildList {
            pinned.forEach { add("pin_${it.stableKey}") }
            sources.forEach { add("src_${it.sourceId}_${it.path}") }
        }
    }

    TvRestoreGridFocusEffect(
        restoreToken = focusRestoreToken,
        gridState = gridState,
        itemKeys = allKeys,
        snapshot = focusMemory.get(routeKey),
        registry = registry,
        fallbackRequester = firstFocusRequester,
        enabled = allKeys.isNotEmpty()
    )

    when {
        videoVm.isRootLoading && sources.isEmpty() -> TvLoadingPane("正在加载 NAS 视频目录...")
        videoVm.rootError != null && sources.isEmpty() -> {
            TvEmptyOrErrorCard(
                title = "加载视频目录失败",
                subtitle = videoVm.rootError ?: "请检查网络连接",
                actionLabel = "重试",
                isError = true,
                icon = Icons.Default.Refresh,
                onAction = { videoVm.loadRootSources() }
            )
        }
        sources.isEmpty() && pinned.isEmpty() -> {
            TvEmptyOrErrorCard(
                title = "暂无视频扫描源",
                subtitle = "请在服务端配置媒体扫描源后刷新",
                actionLabel = "重新加载",
                icon = Icons.Default.Folder,
                onAction = { videoVm.loadRootSources() }
            )
        }
        else -> {
            val cols = layout.videoGridColumns
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(cols),
                contentPadding = PaddingValues(top = 6.dp, bottom = 36.dp),
                horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                verticalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                if (pinned.isNotEmpty()) {
                    item(span = { GridItemSpan(cols) }, key = "hdr_pinned") {
                        Text(text = "常用固定目录（${pinned.size}）", style = typography.sectionTitle)
                    }
                    itemsIndexed(pinned, key = { _, p -> "pin_${p.stableKey}" }) { idx, item ->
                        val itemKey = "pin_${item.stableKey}"
                        TvFolderTileCard(
                            title = item.displayName,
                            subtitle = item.sourceName ?: item.path.ifBlank { "根目录" },
                            isPinned = true,
                            modifier = Modifier
                                .tvFocusItem(registry, itemKey)
                                .focusProperties { if (idx % cols == 0) left = leftRailFocusRequester },
                            onFocused = {
                                focusMemory.save(
                                    TvFocusSnapshot(
                                        routeKey = routeKey,
                                        itemKey = itemKey,
                                        itemIndex = idx,
                                        firstVisibleIndex = gridState.firstVisibleItemIndex,
                                        scrollOffset = gridState.firstVisibleItemScrollOffset
                                    )
                                )
                            },
                            onClick = { videoVm.openDirectory(item.toDirectoryRef()) }
                        )
                    }
                }

                item(span = { GridItemSpan(cols) }, key = "hdr_sources") {
                    Text(
                        text = "NAS 视频源（${sources.size}）",
                        style = typography.sectionTitle,
                        modifier = Modifier.padding(top = if (pinned.isNotEmpty()) 8.dp else 0.dp)
                    )
                }
                itemsIndexed(sources, key = { _, s -> "src_${s.sourceId}_${s.path}" }) { idx, node ->
                    val itemKey = "src_${node.sourceId}_${node.path}"
                    TvFolderTileCard(
                        title = node.name.ifBlank { "扫描源 #${node.sourceId ?: 0}" },
                        subtitle = if (node.count > 0) "${node.count} 部视频" else "点击浏览目录",
                        modifier = Modifier
                            .tvFocusItem(registry, itemKey)
                            .focusProperties { if (idx % cols == 0) left = leftRailFocusRequester },
                        onFocused = {
                            focusMemory.save(
                                TvFocusSnapshot(
                                    routeKey = routeKey,
                                    itemKey = itemKey,
                                    itemIndex = pinned.size + idx,
                                    firstVisibleIndex = gridState.firstVisibleItemIndex,
                                    scrollOffset = gridState.firstVisibleItemScrollOffset
                                )
                            )
                        },
                        onClick = {
                            val ref = DirectoryRef(
                                sourceId = node.sourceId,
                                path = node.dbPath?.takeIf { it.isNotBlank() } ?: "",
                                displayName = node.name,
                                parentPath = null,
                                sourceName = node.name
                            )
                            videoVm.openDirectory(ref)
                        }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvVideoAllListPane(
    host: WebMusicHostState,
    videoVm: VideoViewModel,
    viewMode: TvVideoViewMode,
    focusMemory: TvFocusMemory,
    leftRailFocusRequester: FocusRequester,
    firstFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onMenuVideo: (MediaFileDto) -> Unit
) {
    val layout = TvTheme.layout
    val videos = videoVm.listVideos
    val watchById = videoVm.watchRecordsById
    val routeKey = "video_home_list"

    val gridState = rememberLazyGridState()
    val listState = rememberLazyListState()
    val registry = rememberTvItemFocusRegistry()
    val itemKeys = remember(videos.size, videos.firstOrNull()?.id, videos.lastOrNull()?.id) {
        videos.map { "vlist_${it.id}" }
    }

    // 分类筛选栏 + 排序切换
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TvActionChip(
            label = "全部 (${videoVm.totalVideos})",
            selected = videoVm.selectedCategory == null,
            modifier = Modifier.focusProperties { left = leftRailFocusRequester },
            onClick = {
                videoVm.selectedCategory = null
                videoVm.refreshList(reset = true)
            }
        )
        VideoViewModel.BUILT_IN_CATEGORIES.forEach { cat ->
            TvActionChip(
                label = cat,
                selected = videoVm.selectedCategory == cat,
                onClick = {
                    videoVm.selectedCategory = if (videoVm.selectedCategory == cat) null else cat
                    videoVm.refreshList(reset = true)
                }
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        TvActionChip(
            label = if (videoVm.listSortDescending) "倒序" else "正序",
            icon = Icons.AutoMirrored.Filled.Sort,
            onClick = {
                videoVm.listSortDescending = !videoVm.listSortDescending
                videoVm.refreshList(reset = true)
            }
        )
    }

    if (viewMode == TvVideoViewMode.GRID) {
        TvRestoreGridFocusEffect(
            restoreToken = focusRestoreToken,
            gridState = gridState,
            itemKeys = itemKeys,
            snapshot = focusMemory.get(routeKey),
            registry = registry,
            fallbackRequester = firstFocusRequester,
            enabled = itemKeys.isNotEmpty() && host.video.activeSong == null
        )
    } else {
        TvRestoreListFocusEffect(
            restoreToken = focusRestoreToken,
            listState = listState,
            itemKeys = itemKeys,
            snapshot = focusMemory.get(routeKey),
            registry = registry,
            fallbackRequester = firstFocusRequester,
            enabled = itemKeys.isNotEmpty() && host.video.activeSong == null
        )
    }

    when {
        videoVm.isListLoading && videos.isEmpty() -> TvLoadingPane("正在加载全部视频...")
        videoVm.listError != null && videos.isEmpty() -> {
            TvEmptyOrErrorCard(
                title = "加载视频列表失败",
                subtitle = videoVm.listError ?: "请检查网络",
                actionLabel = "重试",
                isError = true,
                onAction = { videoVm.refreshList(reset = true) }
            )
        }
        videos.isEmpty() -> {
            TvEmptyOrErrorCard(
                title = "没有匹配的视频",
                subtitle = "请切换分类筛选或刷新媒体库",
                actionLabel = "显示全部",
                onAction = {
                    videoVm.selectedCategory = null
                    videoVm.refreshList(reset = true)
                }
            )
        }
        viewMode == TvVideoViewMode.GRID -> {
            val cols = layout.videoGridColumns
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(cols),
                contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 40.dp),
                horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                verticalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(videos, key = { _, v -> "vlist_${v.id}" }) { idx, video ->
                    val itemKey = "vlist_${video.id}"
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
                            if (idx >= videos.size - cols * 2 && videoVm.listError == null) {
                                videoVm.loadMoreList()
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
                if (videos.size < videoVm.totalVideos) {
                    item(span = { GridItemSpan(cols) }, key = "vlist_more") {
                        TvPagingFooterButton(
                            isLoading = videoVm.isListLoading,
                            error = videoVm.listError,
                            loaded = videos.size,
                            total = videoVm.totalVideos,
                            onLoadMore = { videoVm.loadMoreList() }
                        )
                    }
                }
            }
        }
        else -> {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 40.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(videos, key = { _, v -> "vlist_${v.id}" }) { idx, video ->
                    val itemKey = "vlist_${video.id}"
                    val watch = watchById[video.id]
                    val display = remember(video.id, video.title, host.auth.activeServerUrl) {
                        TvVideoCardFormatter.formatMedia(video, host.auth.activeServerUrl)
                    }
                    TvVideoListRow(
                        display = display,
                        watchRecord = watch,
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
                            if (idx >= videos.size - 6 && videoVm.listError == null) {
                                videoVm.loadMoreList()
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
                if (videos.size < videoVm.totalVideos) {
                    item(key = "vlist_more") {
                        TvPagingFooterButton(
                            isLoading = videoVm.isListLoading,
                            error = videoVm.listError,
                            loaded = videos.size,
                            total = videoVm.totalVideos,
                            onLoadMore = { videoVm.loadMoreList() }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvVideoRecentPane(
    host: WebMusicHostState,
    videoVm: VideoViewModel,
    viewMode: TvVideoViewMode,
    focusMemory: TvFocusMemory,
    leftRailFocusRequester: FocusRequester,
    firstFocusRequester: FocusRequester,
    focusRestoreToken: Long
) {
    val layout = TvTheme.layout
    val records = videoVm.watchRecords
    val workVm = host.library.videoWorkViewModel
    val artworkByMediaId = workVm.workArtworkByMediaId
    val routeKey = "video_home_recent"
    val gridState = rememberLazyGridState()
    val listState = rememberLazyListState()
    val registry = rememberTvItemFocusRegistry()
    val itemKeys = remember(records) { records.map { "rec_${it.mediaId}" } }

    LaunchedEffect(host.auth.isAuthenticated, records) {
        if (host.auth.isAuthenticated && records.isNotEmpty()) {
            workVm.loadArtworkForMediaIds(records.map { it.mediaId })
        }
    }

    if (records.isEmpty()) {
        TvEmptyOrErrorCard(
            title = "暂无最近观看记录",
            subtitle = "播放任何剧集或影片后，观看进度将自动保存在这里",
            actionLabel = "浏览目录",
            onAction = { videoVm.selectHomeTab(VideoHomeTab.DIRECTORY) }
        )
        return
    }

    if (viewMode == TvVideoViewMode.GRID) {
        TvRestoreGridFocusEffect(
            restoreToken = focusRestoreToken,
            gridState = gridState,
            itemKeys = itemKeys,
            snapshot = focusMemory.get(routeKey),
            registry = registry,
            fallbackRequester = firstFocusRequester,
            enabled = host.video.activeSong == null
        )
        val cols = layout.videoGridColumns
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(cols),
            contentPadding = PaddingValues(top = 8.dp, bottom = 40.dp),
            horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
            verticalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            itemsIndexed(records, key = { _, r -> "rec_${r.mediaId}" }) { idx, rec ->
                val itemKey = "rec_${rec.mediaId}"
                val artworkPath = artworkByMediaId[rec.mediaId]?.preferredLandscapeArtwork()
                val display = remember(rec.mediaId, rec.title, host.auth.activeServerUrl, artworkPath) {
                    TvVideoCardFormatter.formatWatchRecord(rec, null, host.auth.activeServerUrl, artworkPath)
                }
                val badge = if (rec.status == PersistedWatchStatus.COMPLETED) {
                    "✓ 已看完"
                } else {
                    "看到 ${TvVideoCardFormatter.formatDurationCompact(rec.positionMs)}"
                }
                TvVideoPosterCard(
                    display = display,
                    watchStatusBadge = badge,
                    isCompleted = rec.status == PersistedWatchStatus.COMPLETED,
                    progressFraction = rec.progressFraction,
                    authToken = host.auth.tokenManager.token,
                    serverUrl = host.auth.activeServerUrl,
                    modifier = Modifier
                        .focusRequester(registry.requesterFor(itemKey))
                        .focusProperties { if (idx % cols == 0) left = leftRailFocusRequester },
                    onFocused = {
                        focusMemory.save(
                            TvFocusSnapshot(
                                routeKey = routeKey,
                                itemKey = itemKey,
                                itemIndex = idx,
                                firstVisibleIndex = gridState.firstVisibleItemIndex,
                                scrollOffset = gridState.firstVisibleItemScrollOffset
                            )
                        )
                    },
                    onClick = {
                        val dto = rec.toMediaFileDto()
                        host.video.openVideo(
                            song = dto,
                            candidates = listOf(dto),
                            playbackContext = rec.toPlaybackContext(),
                            startFromBeginning = false
                        )
                    }
                )
            }
        }
    } else {
        TvRestoreListFocusEffect(
            restoreToken = focusRestoreToken,
            listState = listState,
            itemKeys = itemKeys,
            snapshot = focusMemory.get(routeKey),
            registry = registry,
            fallbackRequester = firstFocusRequester,
            enabled = host.video.activeSong == null
        )
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = 6.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            itemsIndexed(records, key = { _, r -> "rec_${r.mediaId}" }) { idx, rec ->
                val itemKey = "rec_${rec.mediaId}"
                val artworkPath = artworkByMediaId[rec.mediaId]?.preferredLandscapeArtwork()
                val display = remember(rec.mediaId, rec.title, host.auth.activeServerUrl, artworkPath) {
                    TvVideoCardFormatter.formatWatchRecord(rec, null, host.auth.activeServerUrl, artworkPath)
                }
                TvVideoListRow(
                    display = display,
                    watchRecord = rec,
                    authToken = host.auth.tokenManager.token,
                    serverUrl = host.auth.activeServerUrl,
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
                    },
                    onClick = {
                        val dto = rec.toMediaFileDto()
                        host.video.openVideo(
                            song = dto,
                            candidates = listOf(dto),
                            playbackContext = rec.toPlaybackContext(),
                            startFromBeginning = false
                        )
                    }
                )
            }
        }
    }
}

/**
 * TV 视频目录内页（支持多级面包屑、大卡网格/列表、递归展开、排序、双向分页与第 300 集返回精确焦点恢复）。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvVideoDirectoryDetailPane(
    host: WebMusicHostState,
    videoVm: VideoViewModel,
    dirState: DirectoryViewState,
    focusMemory: TvFocusMemory,
    viewMode: TvVideoViewMode,
    onChangeViewMode: (TvVideoViewMode) -> Unit,
    firstFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onDirectoryPopBack: () -> Unit,
    onOpenGlobalSearch: () -> Unit
) {
    val context = LocalContext.current
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val routeKey = "video_dir:${dirState.ref.stableKey}"
    val watchById = videoVm.watchRecordsById
    val isPinned = videoVm.isPinned(dirState.ref)
    val resumeAction = remember(dirState.videos, dirState.fullPlaylist, watchById) {
        videoVm.resolveCurrentDirectoryAction()
    }

    var menuVideo by remember { mutableStateOf<MediaFileDto?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var clearAffectedCount by remember { mutableStateOf(0) }

    val gridState = rememberLazyGridState()
    val listState = rememberLazyListState()
    val registry = rememberTvItemFocusRegistry()

    val subfolders = dirState.subfolders
    val videos = dirState.videos

    // 使用 TvDirectoryLayoutMapper 统一构建真实 Compose 布局键序列（含可选前序分页按钮），彻底消除第 300 集深分页索引偏移
    val allItemKeys = remember(dirState.ref.stableKey, subfolders, dirState.hasPrevPage, videos) {
        TvDirectoryLayoutMapper.buildLayoutKeys(
            subfolderKeys = subfolders.map { "dir_${it.sourceId}_${it.path}" },
            hasPrevPage = dirState.hasPrevPage,
            videoKeys = videos.map { "vid_${it.id}" }
        )
    }
    val highlightKey = dirState.highlightMediaId?.let { id ->
        val k = "vid_$id"
        if (k in allItemKeys) k else null
    }
    // 只有首次进入该目录带 highlightMediaId、或者播放器刚退出 / 视图或列数切换时触发滚回
    var consumedHighlightId by remember(dirState.ref.stableKey) { mutableStateOf<Int?>(null) }
    val explicitTargetKey = if (highlightKey != null && consumedHighlightId != dirState.highlightMediaId) {
        highlightKey
    } else null

    val effectiveRestoreToken = remember(
        dirState.ref.stableKey,
        focusRestoreToken,
        explicitTargetKey,
        dirState.isLoading,
        dirState.loadedStartPage,
        viewMode,
        layout.videoGridColumns
    ) {
        "${dirState.ref.stableKey}|$focusRestoreToken|$explicitTargetKey|${dirState.isLoading}|p${dirState.loadedStartPage}|$viewMode|c${layout.videoGridColumns}"
    }

    // 主动切换排序/递归条件时回到顶部
    LaunchedEffect(dirState.scrollToTopEventId) {
        if (dirState.scrollToTopEventId > 0L) {
            runCatching { gridState.scrollToItem(0) }
            runCatching { listState.scrollToItem(0) }
        }
    }

    val playbackContext = remember(dirState.ref, dirState.recursive, dirState.sortDescending) {
        VideoPlaybackContext.forDirectory(
            ref = dirState.ref,
            recursive = dirState.recursive,
            sortDescending = dirState.sortDescending
        )
    }

    if (viewMode == TvVideoViewMode.GRID) {
        TvRestoreGridFocusEffect(
            restoreToken = effectiveRestoreToken,
            gridState = gridState,
            itemKeys = allItemKeys,
            snapshot = focusMemory.get(routeKey),
            explicitTargetKey = explicitTargetKey,
            registry = registry,
            fallbackRequester = firstFocusRequester,
            enabled = !dirState.isLoading && allItemKeys.isNotEmpty() && host.video.activeSong == null,
            onRestored = {
                if (explicitTargetKey != null) {
                    consumedHighlightId = dirState.highlightMediaId
                }
            }
        )
    } else {
        TvRestoreListFocusEffect(
            restoreToken = effectiveRestoreToken,
            listState = listState,
            itemKeys = allItemKeys,
            snapshot = focusMemory.get(routeKey),
            explicitTargetKey = explicitTargetKey,
            registry = registry,
            fallbackRequester = firstFocusRequester,
            enabled = !dirState.isLoading && allItemKeys.isNotEmpty() && host.video.activeSong == null,
            onRestored = {
                if (explicitTargetKey != null) {
                    consumedHighlightId = dirState.highlightMediaId
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 第 1 行：返回上级 + 面包屑层级导航（留足水平内边距，避免首按钮裁切）
        val breadcrumbs = remember(dirState.ref) { dirState.ref.breadcrumbSegments() }
        LazyRow(
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            item(key = "bc_back") {
                TvActionChip(
                    label = "返回上级",
                    icon = Icons.AutoMirrored.Filled.ArrowBack,
                    modifier = Modifier
                        .focusRequester(firstFocusRequester)
                        .focusProperties { left = leftRailFocusRequester },
                    onClick = { onDirectoryPopBack() }
                )
            }
            item(key = "bc_root") {
                TvActionChip(
                    label = "全部源",
                    onClick = { videoVm.navigateToRoot() }
                )
            }
            itemsIndexed(breadcrumbs, key = { idx, seg -> "bc_${idx}_${seg.stableKey}" }) { idx, seg ->
                val isCurrent = idx == breadcrumbs.lastIndex
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(text = "›", style = typography.subtitle.copy(color = TvColors.TextMuted))
                    TvActionChip(
                        label = seg.displayName.ifBlank { "目录" },
                        selected = isCurrent,
                        onClick = { if (!isCurrent) videoVm.navigateToBreadcrumb(seg) }
                    )
                }
            }
        }

        // 第 2 行：目录工具栏（当异步加载完成后首按钮「从头连播 / 继续观看」出现时自动复位至索引 0，杜绝首按钮被顶出左边界）
        val toolbarRowState = rememberLazyListState()
        val hasResumeAction = resumeAction != null
        LaunchedEffect(dirState.ref.stableKey, hasResumeAction) {
            if (hasResumeAction) {
                runCatching { toolbarRowState.scrollToItem(0) }
            }
        }
        LazyRow(
            state = toolbarRowState,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (resumeAction != null) {
                val (resumeLabel, resumeTarget, resumeFromStart) = when (resumeAction) {
                    is DirectoryResumeAction.ResumeInProgress -> Triple(
                        "继续观看 · ${TvVideoCardFormatter.formatDurationCompact(resumeAction.positionMs)}",
                        resumeAction.episode,
                        false
                    )
                    is DirectoryResumeAction.ContinueNextUp -> Triple(
                        "播放下一集",
                        resumeAction.nextEpisode,
                        true
                    )
                    is DirectoryResumeAction.PlayFromStart -> Triple(
                        "从头连播",
                        resumeAction.firstEpisode,
                        true
                    )
                }
                item(key = "act_resume") {
                    TvFocusButton(
                        text = resumeLabel,
                        isPrimary = true,
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null,
                                tint = androidx.compose.ui.graphics.Color.Black,
                                modifier = Modifier.size(22.dp)
                            )
                        },
                        modifier = Modifier.focusProperties { left = leftRailFocusRequester },
                        onClick = {
                            host.video.openVideo(
                                song = resumeTarget,
                                candidates = dirState.fullPlaylist.ifEmpty { videos },
                                playbackContext = playbackContext,
                                startFromBeginning = resumeFromStart
                            )
                        }
                    )
                }
            }
            item(key = "act_view") {
                TvActionChip(
                    label = if (viewMode == TvVideoViewMode.GRID) "网格 (${layout.videoGridColumns}列)" else "大字列表",
                    icon = if (viewMode == TvVideoViewMode.GRID) Icons.Default.GridView else Icons.AutoMirrored.Filled.FormatListBulleted,
                    onClick = {
                        onChangeViewMode(
                            if (viewMode == TvVideoViewMode.GRID) TvVideoViewMode.LIST else TvVideoViewMode.GRID
                        )
                    }
                )
            }
            item(key = "act_recursive") {
                TvActionChip(
                    label = if (dirState.recursive) "含子目录：开" else "含子目录：关",
                    selected = dirState.recursive,
                    icon = Icons.Default.AccountTree,
                    onClick = { videoVm.toggleDirectoryRecursive(!dirState.recursive) }
                )
            }
            item(key = "act_sort") {
                TvActionChip(
                    label = if (dirState.sortDescending) "倒序" else "正序",
                    icon = Icons.AutoMirrored.Filled.Sort,
                    onClick = { videoVm.toggleDirectorySortOrder() }
                )
            }
            item(key = "act_pin") {
                TvActionChip(
                    label = if (isPinned) "已固定首页" else "固定到首页",
                    selected = isPinned,
                    icon = Icons.Default.PushPin,
                    onClick = {
                        val nowPinned = videoVm.togglePin(dirState.ref)
                        Toast.makeText(
                            context,
                            if (nowPinned) "已固定到首页常用目录" else "已取消固定",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                )
            }
            item(key = "act_clear") {
                TvActionChip(
                    label = "清除进度",
                    icon = Icons.Default.DeleteSweep,
                    onClick = {
                        clearAffectedCount = videoVm.countCurrentDirectoryProgress()
                        if (clearAffectedCount <= 0) {
                            Toast.makeText(context, "本目录暂无可清除的观看进度", Toast.LENGTH_SHORT).show()
                        } else {
                            showClearConfirm = true
                        }
                    }
                )
            }
            item(key = "act_search") {
                TvActionChip(
                    label = "搜索",
                    icon = Icons.Default.Search,
                    onClick = onOpenGlobalSearch
                )
            }
            item(key = "act_summary") {
                Text(
                    text = "共 ${dirState.totalVideos} 部视频" +
                        if (subfolders.isNotEmpty()) " · ${subfolders.size} 个子目录" else "",
                    style = typography.subtitle.copy(color = TvColors.TextMuted),
                    modifier = Modifier.padding(horizontal = 8.dp)
                )
            }
        }

        // 目录内容主体
        when {
            dirState.isLoading && videos.isEmpty() && subfolders.isEmpty() -> {
                TvLoadingPane("正在加载「${dirState.ref.displayName}」...")
            }
            dirState.error != null && videos.isEmpty() && subfolders.isEmpty() -> {
                TvEmptyOrErrorCard(
                    title = "目录加载失败",
                    subtitle = dirState.error ?: "请检查网络连接",
                    actionLabel = "重试",
                    isError = true,
                    onAction = { videoVm.reloadCurrentDirectory() }
                )
            }
            videos.isEmpty() && subfolders.isEmpty() -> {
                TvEmptyOrErrorCard(
                    title = "该目录暂无直属视频",
                    subtitle = if (!dirState.recursive) "可开启「含子目录」递归查看下级全部剧集" else "该目录及子目录下未找到视频文件",
                    actionLabel = if (!dirState.recursive) "开启含子目录" else "返回上级",
                    onAction = {
                        if (!dirState.recursive) videoVm.toggleDirectoryRecursive(true)
                        else videoVm.popBack()
                    }
                )
            }
            viewMode == TvVideoViewMode.GRID -> {
                val cols = layout.videoGridColumns
                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Fixed(cols),
                    contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 44.dp),
                    horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                    verticalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    if (subfolders.isNotEmpty()) {
                        itemsIndexed(subfolders, key = { _, f -> "dir_${f.sourceId}_${f.path}" }) { idx, folder ->
                            val itemKey = "dir_${folder.sourceId}_${folder.path}"
                            TvFolderTileCard(
                                title = folder.name.ifBlank { DirectoryRef.leafNameOf(folder.path) },
                                subtitle = if (folder.count > 0) "${folder.count} 部视频" else "子目录",
                                modifier = Modifier
                                    .tvFocusItem(registry, itemKey)
                                    .focusProperties { if (idx % cols == 0) left = leftRailFocusRequester },
                                onFocused = {
                                    registry.markFocused(itemKey)
                                    focusMemory.save(
                                        TvFocusSnapshot(
                                            routeKey = routeKey,
                                            itemKey = itemKey,
                                            itemIndex = TvDirectoryLayoutMapper.subfolderLayoutIndex(idx),
                                            firstVisibleIndex = gridState.firstVisibleItemIndex,
                                            scrollOffset = gridState.firstVisibleItemScrollOffset
                                        )
                                    )
                                },
                                onClick = {
                                    val targetPath = folder.dbPath?.takeIf { it.isNotBlank() } ?: folder.path
                                    val nextRef = DirectoryRef(
                                        sourceId = folder.sourceId ?: dirState.ref.sourceId,
                                        path = targetPath,
                                        displayName = folder.name.ifBlank { DirectoryRef.leafNameOf(targetPath) },
                                        parentPath = dirState.ref.normalizedPath,
                                        sourceName = dirState.ref.sourceName
                                    )
                                    videoVm.openDirectory(nextRef)
                                }
                            )
                        }
                    }

                    if (dirState.hasPrevPage) {
                        item(span = { GridItemSpan(cols) }, key = TvDirectoryLayoutMapper.PREV_PAGE_BANNER_KEY) {
                            TvFocusButton(
                                text = if (dirState.isLoadingPrev) "正在加载前面剧集..." else "▲ 加载前面剧集（当前从第 ${dirState.loadedStartPage} 页起）",
                                enabled = !dirState.isLoadingPrev,
                                onClick = { videoVm.loadPreviousDirectoryPage() },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .tvFocusItem(registry, TvDirectoryLayoutMapper.PREV_PAGE_BANNER_KEY)
                                    .focusProperties { left = leftRailFocusRequester }
                            )
                        }
                    }

                    itemsIndexed(videos, key = { _, v -> "vid_${v.id}" }) { idx, video ->
                        val itemKey = "vid_${video.id}"
                        val watch = watchById[video.id]
                        val display = remember(video.id, video.title, dirState.ref.displayName, host.auth.activeServerUrl) {
                            TvVideoCardFormatter.formatMedia(
                                song = video,
                                serverUrl = host.auth.activeServerUrl,
                                directoryHint = dirState.ref.displayName
                            )
                        }
                        val badge = when {
                            watch?.status == PersistedWatchStatus.COMPLETED -> "✓ 已看完"
                            watch != null && watch.positionMs > 0L -> "看到 ${TvVideoCardFormatter.formatDurationCompact(watch.positionMs)}"
                            dirState.highlightMediaId == video.id -> "已定位"
                            else -> null
                        }
                        TvVideoPosterCard(
                            display = display,
                            watchStatusBadge = badge,
                            isCompleted = watch?.status == PersistedWatchStatus.COMPLETED,
                            progressFraction = watch?.progressFraction ?: 0f,
                            selected = dirState.highlightMediaId == video.id,
                            modifier = Modifier
                                .tvFocusItem(registry, itemKey)
                                .focusProperties { if (idx % cols == 0) left = leftRailFocusRequester },
                            onFocused = {
                                registry.markFocused(itemKey)
                                focusMemory.save(
                                    TvFocusSnapshot(
                                        routeKey = routeKey,
                                        itemKey = itemKey,
                                        itemIndex = TvDirectoryLayoutMapper.videoLayoutIndex(
                                            subfolderCount = subfolders.size,
                                            hasPrevPage = dirState.hasPrevPage,
                                            videoIndex = idx
                                        ),
                                        firstVisibleIndex = gridState.firstVisibleItemIndex,
                                        scrollOffset = gridState.firstVisibleItemScrollOffset
                                    )
                                )
                                if (idx >= videos.size - cols * 2 && dirState.hasNextPage && dirState.error == null) {
                                    videoVm.loadNextDirectoryPage()
                                }
                            },
                            onMenuAction = { menuVideo = video },
                            onClick = {
                                host.video.openVideo(
                                    song = video,
                                    candidates = dirState.fullPlaylist.ifEmpty { videos },
                                    playbackContext = playbackContext,
                                    startFromBeginning = false
                                )
                            }
                        )
                    }

                    if (dirState.hasNextPage || dirState.error != null) {
                        item(span = { GridItemSpan(cols) }, key = "dir_next_page") {
                            TvPagingFooterButton(
                                isLoading = dirState.isLoadingNext,
                                error = dirState.error,
                                loaded = videos.size,
                                total = dirState.totalVideos,
                                onLoadMore = { videoVm.loadNextDirectoryPage() }
                            )
                        }
                    }
                }
            }
            else -> {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 44.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    if (subfolders.isNotEmpty()) {
                        itemsIndexed(subfolders, key = { _, f -> "dir_${f.sourceId}_${f.path}" }) { idx, folder ->
                            val itemKey = "dir_${folder.sourceId}_${folder.path}"
                            TvFolderTileCard(
                                title = folder.name.ifBlank { DirectoryRef.leafNameOf(folder.path) },
                                subtitle = if (folder.count > 0) "${folder.count} 部视频" else "子目录",
                                modifier = Modifier
                                    .tvFocusItem(registry, itemKey)
                                    .focusProperties { left = leftRailFocusRequester },
                                onFocused = {
                                    registry.markFocused(itemKey)
                                    focusMemory.save(
                                        TvFocusSnapshot(
                                            routeKey = routeKey,
                                            itemKey = itemKey,
                                            itemIndex = TvDirectoryLayoutMapper.subfolderLayoutIndex(idx),
                                            firstVisibleIndex = listState.firstVisibleItemIndex,
                                            scrollOffset = listState.firstVisibleItemScrollOffset
                                        )
                                    )
                                },
                                onClick = {
                                    val targetPath = folder.dbPath?.takeIf { it.isNotBlank() } ?: folder.path
                                    val nextRef = DirectoryRef(
                                        sourceId = folder.sourceId ?: dirState.ref.sourceId,
                                        path = targetPath,
                                        displayName = folder.name.ifBlank { DirectoryRef.leafNameOf(targetPath) },
                                        parentPath = dirState.ref.normalizedPath,
                                        sourceName = dirState.ref.sourceName
                                    )
                                    videoVm.openDirectory(nextRef)
                                }
                            )
                        }
                    }

                    if (dirState.hasPrevPage) {
                        item(key = TvDirectoryLayoutMapper.PREV_PAGE_BANNER_KEY) {
                            TvFocusButton(
                                text = if (dirState.isLoadingPrev) "正在加载前面剧集..." else "▲ 加载前面剧集（当前从第 ${dirState.loadedStartPage} 页起）",
                                enabled = !dirState.isLoadingPrev,
                                onClick = { videoVm.loadPreviousDirectoryPage() },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .tvFocusItem(registry, TvDirectoryLayoutMapper.PREV_PAGE_BANNER_KEY)
                                    .focusProperties { left = leftRailFocusRequester }
                            )
                        }
                    }

                    itemsIndexed(videos, key = { _, v -> "vid_${v.id}" }) { idx, video ->
                        val itemKey = "vid_${video.id}"
                        val watch = watchById[video.id]
                        val display = remember(video.id, video.title, dirState.ref.displayName, host.auth.activeServerUrl) {
                            TvVideoCardFormatter.formatMedia(
                                song = video,
                                serverUrl = host.auth.activeServerUrl,
                                directoryHint = dirState.ref.displayName
                            )
                        }
                        TvVideoListRow(
                            display = display,
                            watchRecord = watch,
                            selected = dirState.highlightMediaId == video.id,
                            extraBadge = if (dirState.highlightMediaId == video.id && watch == null) "已定位" else null,
                            modifier = Modifier
                                .focusRequester(registry.requesterFor(itemKey))
                                .focusProperties { left = leftRailFocusRequester },
                            onFocused = {
                                registry.markFocused(itemKey)
                                focusMemory.save(
                                    TvFocusSnapshot(
                                        routeKey = routeKey,
                                        itemKey = itemKey,
                                        itemIndex = TvDirectoryLayoutMapper.videoLayoutIndex(
                                            subfolderCount = subfolders.size,
                                            hasPrevPage = dirState.hasPrevPage,
                                            videoIndex = idx
                                        ),
                                        firstVisibleIndex = listState.firstVisibleItemIndex,
                                        scrollOffset = listState.firstVisibleItemScrollOffset
                                    )
                                )
                                if (idx >= videos.size - 6 && dirState.hasNextPage && dirState.error == null) {
                                    videoVm.loadNextDirectoryPage()
                                }
                            },
                            onMenuAction = { menuVideo = video },
                            onClick = {
                                host.video.openVideo(
                                    song = video,
                                    candidates = dirState.fullPlaylist.ifEmpty { videos },
                                    playbackContext = playbackContext,
                                    startFromBeginning = false
                                )
                            }
                        )
                    }

                    if (dirState.hasNextPage || dirState.error != null) {
                        item(key = "dir_next_page") {
                            TvPagingFooterButton(
                                isLoading = dirState.isLoadingNext,
                                error = dirState.error,
                                loaded = videos.size,
                                total = dirState.totalVideos,
                                onLoadMore = { videoVm.loadNextDirectoryPage() }
                            )
                        }
                    }
                }
            }
        }
    }

    menuVideo?.let { video ->
        val watch = watchById[video.id]
        val isFav = host.library.favoriteSongIds.contains(video.id)
        TvContextMenuDialog(
            title = video.title ?: "视频 #${video.id}",
            subtitle = video.parentPath ?: dirState.ref.displayName,
            actions = buildList {
                add(
                    TvMenuActionItem("从头播放", "从 00:00 重新观看本集") {
                        host.video.openVideo(
                            song = video,
                            candidates = dirState.fullPlaylist.ifEmpty { videos },
                            playbackContext = playbackContext,
                            startFromBeginning = true
                        )
                    }
                )
                if (watch?.status != PersistedWatchStatus.COMPLETED) {
                    add(
                        TvMenuActionItem("标记为已看完") {
                            videoVm.markVideoCompleted(video, playbackContext)
                        }
                    )
                }
                if (watch != null) {
                    add(
                        TvMenuActionItem("清除本集观看进度", isDanger = true) {
                            videoVm.removeVideoWatchRecord(video.id)
                        }
                    )
                }
                add(
                    TvMenuActionItem(if (isFav) "取消收藏" else "加入收藏") {
                        host.library.toggleFavorite(video.id)
                    }
                )
                if (dirState.recursive && !video.parentPath.isNullOrBlank()) {
                    add(
                        TvMenuActionItem("进入实际所属目录", video.parentPath) {
                            videoVm.openVideoParentDirectory(video)
                        }
                    )
                }
            },
            onDismiss = { menuVideo = null }
        )
    }

    if (showClearConfirm) {
        val scopeDesc = if (dirState.recursive) "本目录及全部子目录" else "仅本目录直属视频（不含子目录）"
        TvConfirmDialog(
            title = "清除观看进度",
            message = "确定要清除「${dirState.ref.displayName}」（$scopeDesc）下的 $clearAffectedCount 条观看进度记录吗？\n\n仅清除本机播放进度，不会删除 NAS 上的视频文件。",
            confirmText = "确认清除",
            isDanger = true,
            onConfirm = {
                val removed = videoVm.clearCurrentDirectoryProgress()
                showClearConfirm = false
                Toast.makeText(context, "已清除 $removed 条观看进度", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { showClearConfirm = false }
        )
    }
}

@Composable
internal fun TvPagingFooterButton(
    isLoading: Boolean,
    error: String?,
    loaded: Int,
    total: Int,
    onLoadMore: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        TvFocusButton(
            text = when {
                isLoading -> "正在加载更多..."
                error != null -> "加载失败，按确认键重试（$error）"
                else -> "加载更多（已显示 $loaded / $total）"
            },
            isDanger = error != null,
            enabled = !isLoading,
            onClick = onLoadMore
        )
    }
}
