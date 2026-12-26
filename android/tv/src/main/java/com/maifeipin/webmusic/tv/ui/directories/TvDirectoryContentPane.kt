package com.maifeipin.webmusic.tv.ui.directories

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MenuOpen
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.ViewSidebar
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.player.DirectoryResumeAction
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvEmptyOrErrorCard
import com.maifeipin.webmusic.tv.ui.components.TvFolderTileCard
import com.maifeipin.webmusic.tv.ui.components.TvLoadingPane
import com.maifeipin.webmusic.tv.ui.components.TvMusicRow
import com.maifeipin.webmusic.tv.ui.components.TvVideoCardFormatter
import com.maifeipin.webmusic.tv.ui.components.TvVideoListRow
import com.maifeipin.webmusic.tv.ui.components.TvVideoPosterCard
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
import com.maifeipin.webmusic.tv.ui.video.TvPagingFooterButton
import com.maifeipin.webmusic.ui.directory.DirectoryBrowserUiState
import com.maifeipin.webmusic.ui.directory.DirectoryContentViewMode
import com.maifeipin.webmusic.ui.directory.DirectorySortField
import com.maifeipin.webmusic.ui.directory.DirectoryTreeNode

/**
 * TV 沉浸式目录浏览器右侧内容区：
 * - 工具栏支持一键「收起/展开目录树」、混合目录双独立播放按钮（[▶ 播放视频 N] / [♫ 播放音乐 M]，明确区分是否含子目录）、
 *   网格/列表视图、递归开关、排序、目录内搜索、收藏与常用目录直达、清除观看记录；
 * - 严格按 [TvDirectoryFocusRules.shouldRestoreContentBodyFocus] 门控自动焦点恢复，
 *   确保左侧目录树上下防抖预览时绝不抢走左侧焦点；
 * - 网格模式自动随目录树收起/展开在 [directoryContentGridColumns] 与 [directoryFullWidthGridColumns] 之间切换。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvDirectoryContentPane(
    uiState: DirectoryBrowserUiState,
    activeServerUrl: String,
    watchRecordsById: Map<Int, VideoWatchRecord>,
    favoriteSongIds: Set<Int>,
    currentAudioId: Int?,
    isAudioPlaying: Boolean,
    isCurrentDirPinned: Boolean,
    pinnedCount: Int,
    focusMemory: TvFocusMemory,
    activeZone: TvDirectoryFocusZone,
    activeOverlay: TvDirectoryOverlay,
    isVideoPlayerActive: Boolean,
    contentFocusRestoreToken: Long,
    toolbarFirstFocusRequester: FocusRequester,
    topBarFocusRequester: FocusRequester,
    onZoneChanged: (TvDirectoryFocusZone) -> Unit,
    onContentLeftBoundary: () -> Unit,
    onToggleTreeCollapsed: () -> Unit,
    onPlayDirectoryVideos: (MediaFileDto?, Boolean) -> Unit,
    onPlayDirectoryAudio: (MediaFileDto?) -> Unit,
    onToggleViewMode: () -> Unit,
    onToggleRecursive: () -> Unit,
    onToggleSortDirection: () -> Unit,
    onCycleSortField: () -> Unit,
    onOpenInDirSearch: () -> Unit,
    onClearInDirSearch: () -> Unit,
    onTogglePinCurrent: () -> Unit,
    onOpenPinnedSheet: () -> Unit,
    onRefreshCurrent: () -> Unit,
    onRequestClearWatchRecords: (List<MediaFileDto>) -> Unit,
    onDismissFallbackNotice: () -> Unit,
    onOpenSubfolder: (DirectoryTreeNode) -> Unit,
    onSubfolderMenu: (DirectoryTreeNode) -> Unit,
    onClickVideo: (MediaFileDto) -> Unit,
    onClickAudio: (MediaFileDto) -> Unit,
    onMediaMenu: (MediaFileDto) -> Unit,
    onLoadPreviousPage: () -> Unit,
    onLoadNextPage: () -> Unit,
    onFocusedMediaChanged: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val currentRef = uiState.selectedRef
    val routeKey = remember(currentRef?.stableKey, uiState.mediaFilter, uiState.recursive, uiState.inDirSearch) {
        "tv_dir_${currentRef?.stableKey ?: "none"}_${uiState.mediaFilter.apiValue}_${uiState.recursive}_${uiState.inDirSearch}"
    }

    val gridCols = if (uiState.treeCollapsed) {
        layout.directoryFullWidthGridColumns
    } else {
        layout.directoryContentGridColumns
    }

    val gridState = rememberLazyGridState()
    val listState = rememberLazyListState()
    val itemRegistry = rememberTvItemFocusRegistry()

    // 计算视频续播动作与已看数（仅正式选集可用时，预览态不提前触发完整选集请求）
    val effectiveVideos = remember(uiState.videoFullPlaylist, uiState.contentItems) {
        uiState.videoFullPlaylist.ifEmpty { uiState.contentItems.filter { it.isVideo() } }
    }
    val resumeAction = remember(effectiveVideos, watchRecordsById) {
        VideoWatchRepository.resolveDirectoryAction(effectiveVideos, watchRecordsById)
    }
    val nextUpId = (resumeAction as? DirectoryResumeAction.ContinueNextUp)?.nextEpisode?.id
    val watchedVideos = remember(effectiveVideos, watchRecordsById) {
        effectiveVideos.filter { watchRecordsById[it.id]?.status == PersistedWatchStatus.COMPLETED }
    }

    val subfolderKeys = remember(uiState.contentSubfolders) {
        uiState.contentSubfolders.map { "sub_${it.nodeKey}" }
    }
    val mediaKeys = remember(uiState.contentItems) {
        uiState.contentItems.map { "media_${it.id}" }
    }
    val layoutKeys = remember(subfolderKeys, uiState.hasPrevPage, mediaKeys) {
        TvDirectoryLayoutMapper.buildLayoutKeys(
            subfolderKeys = subfolderKeys,
            hasPrevPage = uiState.hasPrevPage,
            videoKeys = mediaKeys
        )
    }

    val explicitHighlightKey = remember(uiState.highlightMediaId, mediaKeys) {
        uiState.highlightMediaId?.let { id ->
            val key = "media_$id"
            if (key in mediaKeys) key else null
        }
    }

    // 主动切换排序/递归/搜索词后回顶
    var handledScrollTopId by remember(routeKey) { mutableLongStateOf(uiState.scrollToTopEventId) }
    LaunchedEffect(uiState.scrollToTopEventId, uiState.isContentLoading) {
        if (uiState.scrollToTopEventId > handledScrollTopId && !uiState.isContentLoading && uiState.contentError == null) {
            handledScrollTopId = uiState.scrollToTopEventId
            runCatching { gridState.scrollToItem(0) }
            runCatching { listState.scrollToItem(0) }
        }
    }

    // 严格按状态机门控焦点恢复：在左侧目录树预览期间绝对不抢走焦点！
    val allowBodyRestore = TvDirectoryFocusRules.shouldRestoreContentBodyFocus(
        activeZone = activeZone,
        isVideoPlayerActive = isVideoPlayerActive,
        activeOverlay = activeOverlay
    ) && !uiState.isContentLoading && layoutKeys.isNotEmpty()

    if (uiState.viewMode == DirectoryContentViewMode.GRID) {
        TvRestoreGridFocusEffect(
            restoreToken = contentFocusRestoreToken,
            gridState = gridState,
            itemKeys = layoutKeys,
            snapshot = focusMemory.get(routeKey),
            explicitTargetKey = explicitHighlightKey,
            registry = itemRegistry,
            fallbackRequester = toolbarFirstFocusRequester,
            enabled = allowBodyRestore
        )
    } else {
        TvRestoreListFocusEffect(
            restoreToken = contentFocusRestoreToken,
            listState = listState,
            itemKeys = layoutKeys,
            snapshot = focusMemory.get(routeKey),
            explicitTargetKey = explicitHighlightKey,
            registry = itemRegistry,
            fallbackRequester = toolbarFirstFocusRequester,
            enabled = allowBodyRestore
        )
    }

    val scopeTag = if (uiState.recursive || uiState.inDirSearch.isNotBlank()) "含子目录" else "本目录"

    Column(
        modifier = modifier
            .fillMaxHeight()
            .focusGroup(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // ==================== 1. 紧凑操作工具栏 ====================
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { if (it.hasFocus) onZoneChanged(TvDirectoryFocusZone.CONTENT_TOOLBAR) },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 1) 一键收起/展开目录树（阶段 3.1E-4 复核新增亮点：全宽海报墙预览）
            item(key = "tb_tree_toggle") {
                TvActionChip(
                    label = if (uiState.treeCollapsed) "展开目录树" else "收起目录树",
                    icon = if (uiState.treeCollapsed) Icons.Default.ViewSidebar else Icons.Default.MenuOpen,
                    selected = uiState.treeCollapsed,
                    modifier = Modifier
                        .focusRequester(toolbarFirstFocusRequester)
                        .focusProperties { up = topBarFocusRequester }
                        .onPreviewKeyEvent { ev ->
                            if (ev.key == Key.DirectionLeft && ev.type == KeyEventType.KeyDown) {
                                onContentLeftBoundary()
                                true
                            } else false
                        },
                    onClick = onToggleTreeCollapsed
                )
            }

            // 2) 混合目录独立播放视频按钮（明确标出当前操作范围：本目录 vs 含子目录）
            if (uiState.playableVideoCount > 0) {
                item(key = "tb_play_video") {
                    val primaryLabel = when (val act = resumeAction) {
                        is DirectoryResumeAction.ResumeInProgress ->
                            "续播视频 · ${uiState.playableVideoCount}（$scopeTag）"
                        is DirectoryResumeAction.ContinueNextUp ->
                            "播下一集 · ${uiState.playableVideoCount}（$scopeTag）"
                        else ->
                            "播放视频 ${uiState.playableVideoCount}（$scopeTag）"
                    }
                    TvFocusButton(
                        text = primaryLabel,
                        isPrimary = true,
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null,
                                tint = Color.Black,
                                modifier = Modifier.size(20.dp)
                            )
                        },
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 9.dp),
                        modifier = Modifier.focusProperties { up = topBarFocusRequester },
                        onClick = {
                            val target = when (val act = resumeAction) {
                                is DirectoryResumeAction.ResumeInProgress -> act.episode
                                is DirectoryResumeAction.ContinueNextUp -> act.nextEpisode
                                else -> effectiveVideos.firstOrNull()
                            }
                            onPlayDirectoryVideos(target, false)
                        }
                    )
                }
            }

            // 3) 混合目录独立播放音乐按钮（直连 240 首有界滑动窗口队列，绝不与视频混淆）
            if (uiState.playableAudioCount > 0) {
                item(key = "tb_play_audio") {
                    TvActionChip(
                        label = "播放音乐 ${uiState.playableAudioCount}（$scopeTag）",
                        icon = Icons.Default.MusicNote,
                        selected = true,
                        modifier = Modifier.focusProperties { up = topBarFocusRequester },
                        onClick = { onPlayDirectoryAudio(null) }
                    )
                }
            }

            // 4) 网格 / 列表视图切换
            item(key = "tb_view_mode") {
                TvActionChip(
                    label = if (uiState.viewMode == DirectoryContentViewMode.GRID) "网格" else "列表",
                    icon = if (uiState.viewMode == DirectoryContentViewMode.GRID) Icons.Default.GridView else Icons.AutoMirrored.Filled.FormatListBulleted,
                    modifier = Modifier.focusProperties { up = topBarFocusRequester },
                    onClick = onToggleViewMode
                )
            }

            // 5) 递归包含子目录
            item(key = "tb_recursive") {
                TvActionChip(
                    label = "含子目录",
                    icon = Icons.Default.AccountTree,
                    selected = uiState.recursive,
                    modifier = Modifier.focusProperties { up = topBarFocusRequester },
                    onClick = onToggleRecursive
                )
            }

            // 6) 排序字段 + 正序/倒序
            item(key = "tb_sort_field") {
                TvActionChip(
                    label = uiState.sortField.label,
                    modifier = Modifier.focusProperties { up = topBarFocusRequester },
                    onClick = onCycleSortField
                )
            }
            item(key = "tb_sort_dir") {
                TvActionChip(
                    label = if (uiState.sortDescending) "倒序" else "正序",
                    icon = Icons.AutoMirrored.Filled.Sort,
                    modifier = Modifier.focusProperties { up = topBarFocusRequester },
                    onClick = onToggleSortDirection
                )
            }

            // 7) 目录内搜索
            item(key = "tb_search") {
                TvActionChip(
                    label = if (uiState.inDirSearch.isNotBlank()) "搜索: ${uiState.inDirSearch}" else "目录内搜索",
                    icon = Icons.Default.Search,
                    selected = uiState.inDirSearch.isNotBlank(),
                    modifier = Modifier.focusProperties { up = topBarFocusRequester },
                    onClick = onOpenInDirSearch
                )
            }
            if (uiState.inDirSearch.isNotBlank()) {
                item(key = "tb_search_clear") {
                    TvActionChip(
                        label = "清除搜索",
                        icon = Icons.Default.Close,
                        modifier = Modifier.focusProperties { up = topBarFocusRequester },
                        onClick = onClearInDirSearch
                    )
                }
            }

            // 8) 收藏当前目录 + 常用收藏目录快捷列表
            if (currentRef != null) {
                item(key = "tb_pin") {
                    TvActionChip(
                        label = if (isCurrentDirPinned) "已收藏目录" else "收藏目录",
                        icon = if (isCurrentDirPinned) Icons.Default.Star else Icons.Default.PushPin,
                        selected = isCurrentDirPinned,
                        modifier = Modifier.focusProperties { up = topBarFocusRequester },
                        onClick = onTogglePinCurrent
                    )
                }
            }
            item(key = "tb_pinned_list") {
                TvActionChip(
                    label = if (pinnedCount > 0) "常用目录 ($pinnedCount)" else "常用目录",
                    icon = Icons.Default.Star,
                    modifier = Modifier.focusProperties { up = topBarFocusRequester },
                    onClick = onOpenPinnedSheet
                )
            }

            // 9) 清除目录观看记录（带确认弹窗）
            if (watchedVideos.isNotEmpty()) {
                item(key = "tb_clear_watch") {
                    TvActionChip(
                        label = "清除已看 (${watchedVideos.size})",
                        icon = Icons.Default.DeleteSweep,
                        modifier = Modifier.focusProperties { up = topBarFocusRequester },
                        onClick = { onRequestClearWatchRecords(watchedVideos) }
                    )
                }
            }

            // 10) 刷新
            item(key = "tb_refresh") {
                TvActionChip(
                    label = "刷新",
                    icon = Icons.Default.Refresh,
                    modifier = Modifier.focusProperties { up = topBarFocusRequester },
                    onClick = onRefreshCurrent
                )
            }
        }

        // ==================== 2. 删目录回退祖先提示条 ====================
        uiState.fallbackNotice?.let { notice ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = TvColors.SurfaceSelected,
                border = BorderStroke(1.dp, TvColors.AccentGreen.copy(alpha = 0.55f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = null,
                        tint = TvColors.AccentGreen,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = notice,
                        style = typography.subtitle.copy(color = TvColors.TextPrimary),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TvActionChip(label = "知道了", onClick = onDismissFallbackNotice)
                }
            }
        }

        // ==================== 3. 主内容独立滚动区 ====================
        val loadingAnchorRequester = remember { FocusRequester() }
        LaunchedEffect(uiState.isContentLoading, activeZone, activeOverlay, isVideoPlayerActive) {
            if (uiState.isContentLoading &&
                uiState.contentSubfolders.isEmpty() &&
                uiState.contentItems.isEmpty() &&
                TvDirectoryFocusRules.shouldRestoreContentBodyFocus(activeZone, isVideoPlayerActive, activeOverlay)
            ) {
                runCatching { loadingAnchorRequester.requestFocus() }
            }
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onFocusChanged { if (it.hasFocus) onZoneChanged(TvDirectoryFocusZone.CONTENT_BODY) }
        ) {
            when {
                currentRef == null && !uiState.isRootsLoading -> {
                    TvEmptyOrErrorCard(
                        title = "请选择左侧扫描源或目录",
                        subtitle = "按左键回到目录树，或打开常用收藏目录直达浏览",
                        actionLabel = "打开常用目录",
                        icon = Icons.Default.Folder,
                        onAction = onOpenPinnedSheet
                    )
                }
                uiState.isContentLoading && uiState.contentSubfolders.isEmpty() && uiState.contentItems.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .focusRequester(loadingAnchorRequester)
                            .focusable()
                    ) {
                        TvLoadingPane("正在加载目录内容...")
                    }
                }
                uiState.contentError != null && uiState.contentSubfolders.isEmpty() && uiState.contentItems.isEmpty() -> {
                    TvEmptyOrErrorCard(
                        title = "加载目录内容失败",
                        subtitle = uiState.contentError ?: "请检查网络连接",
                        actionLabel = "重试",
                        isError = true,
                        icon = Icons.Default.Refresh,
                        onAction = onRefreshCurrent
                    )
                }
                uiState.contentSubfolders.isEmpty() && uiState.contentItems.isEmpty() -> {
                    val emptyMsg = when {
                        uiState.inDirSearch.isNotBlank() -> "当前目录及子目录内未找到匹配「${uiState.inDirSearch}」的文件"
                        !uiState.recursive -> "当前目录暂无直属媒体文件，可尝试开启「含子目录」或切换媒体筛选"
                        else -> "当前筛选条件下暂无媒体文件"
                    }
                    TvEmptyOrErrorCard(
                        title = "此目录暂无匹配内容",
                        subtitle = emptyMsg,
                        actionLabel = if (uiState.inDirSearch.isNotBlank()) "清除搜索" else if (!uiState.recursive) "开启含子目录" else "刷新",
                        icon = Icons.Default.Folder,
                        onAction = {
                            when {
                                uiState.inDirSearch.isNotBlank() -> onClearInDirSearch()
                                !uiState.recursive -> onToggleRecursive()
                                else -> onRefreshCurrent()
                            }
                        }
                    )
                }
                uiState.viewMode == DirectoryContentViewMode.GRID -> {
                    LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Fixed(gridCols),
                        contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 44.dp),
                        horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                        verticalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        if (uiState.contentError != null) {
                            item(span = { GridItemSpan(gridCols) }, key = "content_inline_err") {
                                TvEmptyOrErrorCard(
                                    title = "部分请求异常",
                                    subtitle = uiState.contentError ?: "网络异常",
                                    actionLabel = "重试",
                                    isError = true,
                                    icon = Icons.Default.Refresh,
                                    onAction = onRefreshCurrent
                                )
                            }
                        }

                        // 子目录分区
                        if (uiState.contentSubfolders.isNotEmpty()) {
                            item(span = { GridItemSpan(gridCols) }, key = "sec_subfolders") {
                                Text(
                                    text = "子目录（${uiState.contentSubfolders.size}）",
                                    style = typography.sectionTitle
                                )
                            }
                            itemsIndexed(
                                items = uiState.contentSubfolders,
                                key = { _, f -> "sub_${f.nodeKey}" }
                            ) { idx, folder ->
                                val itemKey = "sub_${folder.nodeKey}"
                                val layoutIndex = TvDirectoryLayoutMapper.subfolderLayoutIndex(idx)
                                val subtitle = buildSubfolderSubtitle(folder)
                                TvFolderTileCard(
                                    title = folder.ref.displayName,
                                    subtitle = subtitle,
                                    modifier = Modifier
                                        .tvFocusItem(itemRegistry, itemKey)
                                        .onPreviewKeyEvent { ev ->
                                            if (ev.key == Key.DirectionLeft && ev.type == KeyEventType.KeyDown && idx % gridCols == 0) {
                                                onContentLeftBoundary()
                                                true
                                            } else false
                                        },
                                    onFocused = {
                                        focusMemory.save(
                                            TvFocusSnapshot(
                                                routeKey = routeKey,
                                                itemKey = itemKey,
                                                itemIndex = layoutIndex,
                                                firstVisibleIndex = gridState.firstVisibleItemIndex,
                                                scrollOffset = gridState.firstVisibleItemScrollOffset
                                            )
                                        )
                                    },
                                    onMenuAction = { onSubfolderMenu(folder) },
                                    onClick = { onOpenSubfolder(folder) }
                                )
                            }
                        }

                        // 媒体文件分区（音视频混合无缝展示）
                        if (uiState.contentItems.isNotEmpty() || uiState.hasPrevPage) {
                            item(span = { GridItemSpan(gridCols) }, key = "sec_media") {
                                Text(
                                    text = buildMediaSectionTitle(uiState),
                                    style = typography.sectionTitle,
                                    modifier = Modifier.padding(top = if (uiState.contentSubfolders.isNotEmpty()) 6.dp else 0.dp)
                                )
                            }
                        }

                        if (uiState.hasPrevPage) {
                            item(span = { GridItemSpan(gridCols) }, key = TvDirectoryLayoutMapper.PREV_PAGE_BANNER_KEY) {
                                Box(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    TvFocusButton(
                                        text = if (uiState.isLoadingPrev) "正在加载前面条目..."
                                        else "▲ 加载前面条目（当前从第 ${uiState.loadedStartPage} 页起）",
                                        enabled = !uiState.isLoadingPrev,
                                        modifier = Modifier
                                            .tvFocusItem(itemRegistry, TvDirectoryLayoutMapper.PREV_PAGE_BANNER_KEY)
                                            .onPreviewKeyEvent { ev ->
                                                if (ev.key == Key.DirectionLeft && ev.type == KeyEventType.KeyDown) {
                                                    onContentLeftBoundary()
                                                    true
                                                } else false
                                            },
                                        onClick = onLoadPreviousPage
                                    )
                                }
                            }
                        }

                        // 混合列表：视频占 1 格大海报卡，音频自动占整行（GridItemSpan(gridCols)）保证音质/歌手信息清晰不挤占
                        itemsIndexed(
                            items = uiState.contentItems,
                            key = { _, m -> "media_${m.id}" },
                            span = { _, m -> GridItemSpan(if (m.isVideo()) 1 else gridCols) }
                        ) { idx, media ->
                            val itemKey = "media_${media.id}"
                            val layoutIndex = TvDirectoryLayoutMapper.videoLayoutIndex(
                                subfolderCount = uiState.contentSubfolders.size,
                                hasPrevPage = uiState.hasPrevPage,
                                videoIndex = idx
                            )
                            val isLeftmost = if (!media.isVideo()) true else isVideoGridLeftColumn(uiState.contentItems, idx, gridCols)

                            if (media.isVideo()) {
                                val watch = watchRecordsById[media.id]
                                val display = remember(media.id, media.title, media.coverArt, activeServerUrl) {
                                    TvVideoCardFormatter.formatMedia(media, activeServerUrl)
                                }
                                val badge = buildVideoWatchBadge(watch, isNextUp = (media.id == nextUpId), isHighlighted = (media.id == uiState.highlightMediaId))
                                TvVideoPosterCard(
                                    display = display,
                                    watchStatusBadge = badge,
                                    isCompleted = watch?.status == PersistedWatchStatus.COMPLETED,
                                    progressFraction = watch?.progressFraction ?: 0f,
                                    selected = media.id == uiState.highlightMediaId,
                                    modifier = Modifier
                                        .tvFocusItem(itemRegistry, itemKey)
                                        .onPreviewKeyEvent { ev ->
                                            if (ev.key == Key.DirectionLeft && ev.type == KeyEventType.KeyDown && isLeftmost) {
                                                onContentLeftBoundary()
                                                true
                                            } else false
                                        },
                                    onFocused = {
                                        onFocusedMediaChanged(media.id)
                                        focusMemory.save(
                                            TvFocusSnapshot(
                                                routeKey = routeKey,
                                                itemKey = itemKey,
                                                itemIndex = layoutIndex,
                                                firstVisibleIndex = gridState.firstVisibleItemIndex,
                                                scrollOffset = gridState.firstVisibleItemScrollOffset
                                            )
                                        )
                                    },
                                    onMenuAction = { onMediaMenu(media) },
                                    onClick = { onClickVideo(media) }
                                )
                            } else {
                                val absIdx = ((uiState.loadedStartPage - 1) * 40) + idx + 1
                                TvMusicRow(
                                    song = media,
                                    serverUrl = activeServerUrl,
                                    isCurrent = currentAudioId == media.id,
                                    isPlaying = currentAudioId == media.id && isAudioPlaying,
                                    isFavorite = media.id in favoriteSongIds,
                                    indexLabel = "$absIdx",
                                    modifier = Modifier
                                        .tvFocusItem(itemRegistry, itemKey)
                                        .onPreviewKeyEvent { ev ->
                                            if (ev.key == Key.DirectionLeft && ev.type == KeyEventType.KeyDown) {
                                                onContentLeftBoundary()
                                                true
                                            } else false
                                        },
                                    onFocused = {
                                        onFocusedMediaChanged(media.id)
                                        focusMemory.save(
                                            TvFocusSnapshot(
                                                routeKey = routeKey,
                                                itemKey = itemKey,
                                                itemIndex = layoutIndex,
                                                firstVisibleIndex = gridState.firstVisibleItemIndex,
                                                scrollOffset = gridState.firstVisibleItemScrollOffset
                                            )
                                        )
                                    },
                                    onMenuAction = { onMediaMenu(media) },
                                    onClick = { onClickAudio(media) }
                                )
                            }
                        }

                        if (uiState.hasNextPage) {
                            item(span = { GridItemSpan(gridCols) }, key = "dir_next_page") {
                                TvPagingFooterButton(
                                    isLoading = uiState.isLoadingNext,
                                    error = uiState.contentError,
                                    loaded = uiState.contentItems.size,
                                    total = uiState.totalItems,
                                    onLoadMore = onLoadNextPage
                                )
                            }
                        }
                    }
                }
                else -> {
                    // 列表视图（大字紧凑行，适合超长中文文件名与 300+ 集剧集浏览）
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 44.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        if (uiState.contentError != null) {
                            item(key = "content_inline_err_list") {
                                TvEmptyOrErrorCard(
                                    title = "部分请求异常",
                                    subtitle = uiState.contentError ?: "网络异常",
                                    actionLabel = "重试",
                                    isError = true,
                                    icon = Icons.Default.Refresh,
                                    onAction = onRefreshCurrent
                                )
                            }
                        }

                        if (uiState.contentSubfolders.isNotEmpty()) {
                            item(key = "sec_subfolders_list") {
                                Text(
                                    text = "子目录（${uiState.contentSubfolders.size}）",
                                    style = typography.sectionTitle
                                )
                            }
                            itemsIndexed(
                                items = uiState.contentSubfolders,
                                key = { _, f -> "sub_${f.nodeKey}" }
                            ) { idx, folder ->
                                val itemKey = "sub_${folder.nodeKey}"
                                val layoutIndex = TvDirectoryLayoutMapper.subfolderLayoutIndex(idx)
                                TvFolderTileCard(
                                    title = folder.ref.displayName,
                                    subtitle = buildSubfolderSubtitle(folder),
                                    modifier = Modifier
                                        .tvFocusItem(itemRegistry, itemKey)
                                        .onPreviewKeyEvent { ev ->
                                            if (ev.key == Key.DirectionLeft && ev.type == KeyEventType.KeyDown) {
                                                onContentLeftBoundary()
                                                true
                                            } else false
                                        },
                                    onFocused = {
                                        focusMemory.save(
                                            TvFocusSnapshot(
                                                routeKey = routeKey,
                                                itemKey = itemKey,
                                                itemIndex = layoutIndex,
                                                firstVisibleIndex = listState.firstVisibleItemIndex,
                                                scrollOffset = listState.firstVisibleItemScrollOffset
                                            )
                                        )
                                    },
                                    onMenuAction = { onSubfolderMenu(folder) },
                                    onClick = { onOpenSubfolder(folder) }
                                )
                            }
                        }

                        if (uiState.contentItems.isNotEmpty() || uiState.hasPrevPage) {
                            item(key = "sec_media_list") {
                                Text(
                                    text = buildMediaSectionTitle(uiState),
                                    style = typography.sectionTitle,
                                    modifier = Modifier.padding(top = if (uiState.contentSubfolders.isNotEmpty()) 6.dp else 0.dp)
                                )
                            }
                        }

                        if (uiState.hasPrevPage) {
                            item(key = TvDirectoryLayoutMapper.PREV_PAGE_BANNER_KEY) {
                                Box(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    TvFocusButton(
                                        text = if (uiState.isLoadingPrev) "正在加载前面条目..."
                                        else "▲ 加载前面条目（当前从第 ${uiState.loadedStartPage} 页起）",
                                        enabled = !uiState.isLoadingPrev,
                                        modifier = Modifier
                                            .tvFocusItem(itemRegistry, TvDirectoryLayoutMapper.PREV_PAGE_BANNER_KEY)
                                            .onPreviewKeyEvent { ev ->
                                                if (ev.key == Key.DirectionLeft && ev.type == KeyEventType.KeyDown) {
                                                    onContentLeftBoundary()
                                                    true
                                                } else false
                                            },
                                        onClick = onLoadPreviousPage
                                    )
                                }
                            }
                        }

                        itemsIndexed(
                            items = uiState.contentItems,
                            key = { _, m -> "media_${m.id}" }
                        ) { idx, media ->
                            val itemKey = "media_${media.id}"
                            val layoutIndex = TvDirectoryLayoutMapper.videoLayoutIndex(
                                subfolderCount = uiState.contentSubfolders.size,
                                hasPrevPage = uiState.hasPrevPage,
                                videoIndex = idx
                            )
                            if (media.isVideo()) {
                                val watch = watchRecordsById[media.id]
                                val display = remember(media.id, media.title, media.coverArt, activeServerUrl) {
                                    TvVideoCardFormatter.formatMedia(media, activeServerUrl)
                                }
                                val extraBadge = buildVideoWatchBadge(
                                    watch = watch,
                                    isNextUp = (media.id == nextUpId),
                                    isHighlighted = (media.id == uiState.highlightMediaId)
                                )
                                TvVideoListRow(
                                    display = display,
                                    watchRecord = watch,
                                    selected = media.id == uiState.highlightMediaId,
                                    extraBadge = extraBadge,
                                    modifier = Modifier
                                        .tvFocusItem(itemRegistry, itemKey)
                                        .onPreviewKeyEvent { ev ->
                                            if (ev.key == Key.DirectionLeft && ev.type == KeyEventType.KeyDown) {
                                                onContentLeftBoundary()
                                                true
                                            } else false
                                        },
                                    onFocused = {
                                        onFocusedMediaChanged(media.id)
                                        focusMemory.save(
                                            TvFocusSnapshot(
                                                routeKey = routeKey,
                                                itemKey = itemKey,
                                                itemIndex = layoutIndex,
                                                firstVisibleIndex = listState.firstVisibleItemIndex,
                                                scrollOffset = listState.firstVisibleItemScrollOffset
                                            )
                                        )
                                    },
                                    onMenuAction = { onMediaMenu(media) },
                                    onClick = { onClickVideo(media) }
                                )
                            } else {
                                val absIdx = ((uiState.loadedStartPage - 1) * 40) + idx + 1
                                TvMusicRow(
                                    song = media,
                                    serverUrl = activeServerUrl,
                                    isCurrent = currentAudioId == media.id,
                                    isPlaying = currentAudioId == media.id && isAudioPlaying,
                                    isFavorite = media.id in favoriteSongIds,
                                    indexLabel = "$absIdx",
                                    modifier = Modifier
                                        .tvFocusItem(itemRegistry, itemKey)
                                        .onPreviewKeyEvent { ev ->
                                            if (ev.key == Key.DirectionLeft && ev.type == KeyEventType.KeyDown) {
                                                onContentLeftBoundary()
                                                true
                                            } else false
                                        },
                                    onFocused = {
                                        onFocusedMediaChanged(media.id)
                                        focusMemory.save(
                                            TvFocusSnapshot(
                                                routeKey = routeKey,
                                                itemKey = itemKey,
                                                itemIndex = layoutIndex,
                                                firstVisibleIndex = listState.firstVisibleItemIndex,
                                                scrollOffset = listState.firstVisibleItemScrollOffset
                                            )
                                        )
                                    },
                                    onMenuAction = { onMediaMenu(media) },
                                    onClick = { onClickAudio(media) }
                                )
                            }
                        }

                        if (uiState.hasNextPage) {
                            item(key = "dir_next_page_list") {
                                TvPagingFooterButton(
                                    isLoading = uiState.isLoadingNext,
                                    error = uiState.contentError,
                                    loaded = uiState.contentItems.size,
                                    total = uiState.totalItems,
                                    onLoadMore = onLoadNextPage
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun buildSubfolderSubtitle(folder: DirectoryTreeNode): String {
    val parts = buildList {
        if (folder.videoCount > 0) add("${folder.videoCount} 视频")
        if (folder.audioCount > 0) add("${folder.audioCount} 音乐")
        if (folder.subfolderCount > 0) add("${folder.subfolderCount} 子目录")
    }
    return if (parts.isNotEmpty()) parts.joinToString(" · ") else "${folder.totalCount} 项"
}

private fun buildMediaSectionTitle(uiState: DirectoryBrowserUiState): String {
    val scopeDesc = when {
        uiState.inDirSearch.isNotBlank() -> "目录内搜索结果"
        uiState.recursive -> "全部媒体（含子目录）"
        else -> "直属媒体文件"
    }
    return "$scopeDesc（共 ${uiState.totalItems} 项）"
}

private fun buildVideoWatchBadge(
    watch: VideoWatchRecord?,
    isNextUp: Boolean,
    isHighlighted: Boolean
): String? = when {
    isHighlighted && watch == null -> "★ 已定位"
    watch?.status == PersistedWatchStatus.COMPLETED -> "✓ 已看完"
    watch != null && watch.positionMs > 0L -> "看到 ${TvVideoCardFormatter.formatDurationCompact(watch.positionMs)}"
    isNextUp -> "▶ 下一集"
    else -> null
}

/**
 * 混合网格中（视频 1 列、音频跨整行）精确判断某视频卡是否处于该行最左列，
 * 用于遥控器按左键时精准平滑回到左侧目录树。
 */
private fun isVideoGridLeftColumn(items: List<MediaFileDto>, index: Int, cols: Int): Boolean {
    if (cols <= 1) return true
    var col = 0
    for (i in 0 until index) {
        if (items[i].isVideo()) {
            col = (col + 1) % cols
        } else {
            col = 0
        }
    }
    return col == 0
}
