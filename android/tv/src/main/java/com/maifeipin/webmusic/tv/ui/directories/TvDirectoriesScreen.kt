package com.maifeipin.webmusic.tv.ui.directories

import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maifeipin.webmusic.core.directory.DirectoryBrowserStateStore
import com.maifeipin.webmusic.core.directory.DiscoverStateStore
import com.maifeipin.webmusic.core.network.ActiveRouteKind
import com.maifeipin.webmusic.core.network.DiscoverFileItemDto
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.ResolvedNetworkRoute
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoSortMode
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvContextMenuDialog
import com.maifeipin.webmusic.tv.ui.components.TvMenuActionItem
import com.maifeipin.webmusic.tv.ui.focus.TvConfirmDialog
import com.maifeipin.webmusic.tv.ui.focus.TvFocusMemory
import com.maifeipin.webmusic.tv.ui.focus.rememberTvItemFocusRegistry
import com.maifeipin.webmusic.tv.ui.navigation.TvLeftNavRail
import com.maifeipin.webmusic.tv.ui.navigation.TvNavDestination
import com.maifeipin.webmusic.tv.ui.navigation.TvNavItem
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.directory.DirectoryContentViewMode
import com.maifeipin.webmusic.ui.directory.DirectoryLocateRequest
import com.maifeipin.webmusic.ui.directory.DirectoryMediaFilter
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.directory.DirectorySortField
import com.maifeipin.webmusic.ui.directory.DirectoryTreeNode
import com.maifeipin.webmusic.ui.directory.VisibleTreeRow
import com.maifeipin.webmusic.ui.directory.resolveBrowserVideoPlayback
import com.maifeipin.webmusic.ui.discover.DiscoverLocation
import com.maifeipin.webmusic.ui.host.WebMusicHostState
import kotlinx.coroutines.launch

/**
 * TV 沉浸式双栏 NAS 完整目录浏览器（阶段 3.1E-4B）：
 * - 进入即自动收起 208dp 一级固定导航栏，将整块 1280×720dp（或 4K）画布留给「左侧目录树 + 右侧内容区」；
 * - 支持一键收起目录树实现全宽海报墙浏览，退出全屏播放器后精确恢复全宽/双栏布局及原条目焦点；
 * - 音视频混合直播，绝不强行跳转至视频或音乐一级栏目；
 * - 完整闭环：全局搜索/首页/收藏 → 定位并展开全部祖先目录 → 高亮播放 → 退出回目录 → 按返回回到原来源页与原焦点。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvDirectoriesScreen(
    host: WebMusicHostState,
    navItems: List<TvNavItem>,
    railFocusRequesters: Map<TvNavDestination, FocusRequester>,
    currentAudioSong: MediaFileDto?,
    clockText: String,
    focusMemory: TvFocusMemory,
    focusRestoreToken: Long,
    pendingLocateRequest: DirectoryLocateRequest?,
    hasReturnOrigin: Boolean,
    returnEntryNodeKey: String?,
    onConsumePendingLocate: () -> Unit,
    onReturnToOrigin: () -> Unit,
    onSelectDestination: (TvNavDestination) -> Unit,
    onOpenGlobalSearch: () -> Unit,
    onOpenFullMusicPlayer: () -> Unit
) {
    val context = LocalContext.current
    val layout = TvTheme.layout
    val scope = rememberCoroutineScope()

    val dirVm = host.library.directoryBrowserViewModel
    val discoverVm = host.library.discoverViewModel
    val videoVm = host.library.videoViewModel
    val session = remember(dirVm) {
        dirVm.sessionFor(
            scopeId = DirectoryBrowserStateStore.SCOPE_TV_MAIN,
            defaultFilter = DirectoryMediaFilter.ALL,
            defaultViewMode = DirectoryContentViewMode.GRID,
            autoSelectDefaultSource = true
        )
    }
    val discoverSession = remember(discoverVm) {
        discoverVm.sessionFor(DiscoverStateStore.SCOPE_TV_DISCOVER)
    }
    val uiState = session.uiState
    val discoverUiState = discoverSession.uiState

    var browseMode by remember { mutableStateOf(TvDirectoryBrowseMode.LIBRARY) }
    var activeZone by remember { mutableStateOf(TvDirectoryFocusZone.TREE) }
    var activeOverlay by remember { mutableStateOf(TvDirectoryOverlay.NONE) }
    var zoneBeforeOverlay by remember { mutableStateOf(TvDirectoryFocusZone.TREE) }
    var focusedTreeRow by remember { mutableStateOf<VisibleTreeRow?>(null) }

    var menuTreeNode by remember { mutableStateOf<DirectoryTreeNode?>(null) }
    var menuMedia by remember { mutableStateOf<MediaFileDto?>(null) }
    var menuDiscoverItem by remember { mutableStateOf<DiscoverFileItemDto?>(null) }
    var pendingClearWatched by remember { mutableStateOf<List<MediaFileDto>?>(null) }

    val topNavBtnRequester = remember { FocusRequester() }
    val toolbarFirstRequester = remember { FocusRequester() }
    val discoverToolbarFirstRequester = remember { FocusRequester() }
    val treeRegistry = rememberTvItemFocusRegistry()
    var treeFocusTrigger by remember { mutableLongStateOf(0L) }
    var pendingJumpNodeKey by remember { mutableStateOf<String?>(null) }
    var localContentRestoreToken by remember { mutableLongStateOf(0L) }
    var localDiscoverRestoreToken by remember { mutableLongStateOf(0L) }

    val combinedContentRestoreToken = focusRestoreToken + localContentRestoreToken
    val combinedDiscoverRestoreToken = focusRestoreToken + localDiscoverRestoreToken
    val isVideoPlayerActive = host.video.activeSong != null

    fun openOverlay(overlay: TvDirectoryOverlay) {
        if (activeOverlay == TvDirectoryOverlay.NONE) {
            zoneBeforeOverlay = activeZone
        }
        activeOverlay = overlay
    }

    fun dismissOverlay() {
        val prev = zoneBeforeOverlay
        activeOverlay = TvDirectoryOverlay.NONE
        menuTreeNode = null
        menuMedia = null
        menuDiscoverItem = null
        activeZone = prev
        if (browseMode == TvDirectoryBrowseMode.DISCOVER) {
            when (prev) {
                TvDirectoryFocusZone.TOP_BAR -> runCatching { topNavBtnRequester.requestFocus() }
                TvDirectoryFocusZone.CONTENT_TOOLBAR -> runCatching { discoverToolbarFirstRequester.requestFocus() }
                else -> localDiscoverRestoreToken++
            }
            return
        }
        when (prev) {
            TvDirectoryFocusZone.TREE -> treeFocusTrigger++
            TvDirectoryFocusZone.CONTENT_BODY -> localContentRestoreToken++
            TvDirectoryFocusZone.CONTENT_TOOLBAR -> runCatching { toolbarFirstRequester.requestFocus() }
            TvDirectoryFocusZone.TOP_BAR -> runCatching { topNavBtnRequester.requestFocus() }
        }
    }

    fun switchBrowseMode(target: TvDirectoryBrowseMode) {
        if (browseMode == target) return
        browseMode = target
        activeOverlay = TvDirectoryOverlay.NONE
        if (target == TvDirectoryBrowseMode.DISCOVER) {
            discoverVm.refreshPinned()
            discoverSession.ensureInitialized()
            activeZone = TvDirectoryFocusZone.CONTENT_BODY
            localDiscoverRestoreToken++
        } else {
            if (uiState.treeCollapsed) {
                activeZone = TvDirectoryFocusZone.CONTENT_BODY
                localContentRestoreToken++
            } else {
                activeZone = TvDirectoryFocusZone.TREE
                treeFocusTrigger++
            }
        }
    }

    fun focusTreeOn(nodeKey: String? = null) {
        if (uiState.treeCollapsed) {
            session.setTreeCollapsed(false)
        }
        activeZone = TvDirectoryFocusZone.TREE
        pendingJumpNodeKey = nodeKey ?: uiState.selectedNodeKey ?: uiState.lastTreeNodeKey
        treeFocusTrigger++
    }

    var suppressTreePreviewUntilMs by remember { mutableLongStateOf(0L) }

    fun enterContentBody() {
        session.cancelPendingPreview()
        suppressTreePreviewUntilMs = SystemClock.uptimeMillis() + 700L
        activeZone = TvDirectoryFocusZone.CONTENT_BODY
        localContentRestoreToken++
    }

    // 首次挂载初始化 + 刷新本地观看进度与收藏目录
    LaunchedEffect(host.auth.isAuthenticated, host.auth.activeServerUrl) {
        if (!host.auth.isAuthenticated) return@LaunchedEffect
        videoVm.refreshLocalStores(resolveNextUp = false)
        dirVm.refreshPinned()
        if (pendingLocateRequest == null) {
            session.ensureInitialized()
        }
    }

    // 处理来自全局搜索 / 首页 / 收藏的目录定位直达请求
    LaunchedEffect(pendingLocateRequest, host.auth.isAuthenticated) {
        val req = pendingLocateRequest ?: return@LaunchedEffect
        if (!host.auth.isAuthenticated) return@LaunchedEffect
        browseMode = TvDirectoryBrowseMode.LIBRARY
        session.cancelPendingPreview()
        suppressTreePreviewUntilMs = SystemClock.uptimeMillis() + 900L
        session.revealAndSelectDirectory(req)
        onConsumePendingLocate()
        // 定位后焦点直接落在右侧目标文件上（若带 highlightMediaId）或内容区
        activeZone = TvDirectoryFocusZone.CONTENT_BODY
        localContentRestoreToken++
    }

    // 首次加载完成且未处于定位直达时，将焦点平稳落在目录树（或全宽模式的内容区）
    var didInitialFocus by remember { mutableStateOf(false) }
    LaunchedEffect(uiState.visibleTreeRows.size, uiState.treeCollapsed, uiState.isContentLoading) {
        if (!didInitialFocus && uiState.visibleTreeRows.isNotEmpty() && pendingLocateRequest == null) {
            didInitialFocus = true
            if (uiState.treeCollapsed) {
                enterContentBody()
            } else {
                focusTreeOn(uiState.selectedNodeKey ?: uiState.visibleTreeRows.first().node.nodeKey)
            }
        }
    }

    // 导航浮层打开时自动聚焦到当前「目录」项
    LaunchedEffect(activeOverlay) {
        if (activeOverlay == TvDirectoryOverlay.NAV_RAIL) {
            runCatching { railFocusRequesters[TvNavDestination.DIRECTORIES]?.requestFocus() }
        }
    }

    // 统一系统返回键（严格由 TvDirectoryFocusRules 状态机驱动，目录/发现独立分层回退）
    BackHandler(enabled = !isVideoPlayerActive) {
        if (browseMode == TvDirectoryBrowseMode.DISCOVER) {
            when (
                TvDirectoryFocusRules.onDiscoverBackPressed(
                    activeOverlay = activeOverlay,
                    canNavigateBackInDiscover = discoverSession.canNavigateBack
                )
            ) {
                TvDirectoryKeyAction.DismissOverlay -> dismissOverlay()
                TvDirectoryKeyAction.NavigateUpOneLevel -> {
                    if (!discoverSession.navigateUpOrBack()) {
                        openOverlay(TvDirectoryOverlay.NAV_RAIL)
                    } else {
                        activeZone = TvDirectoryFocusZone.CONTENT_BODY
                        localDiscoverRestoreToken++
                    }
                }
                TvDirectoryKeyAction.OpenNavRailOverlay -> openOverlay(TvDirectoryOverlay.NAV_RAIL)
                else -> Unit
            }
            return@BackHandler
        }
        val action = TvDirectoryFocusRules.onBackPressed(
            activeZone = activeZone,
            activeOverlay = activeOverlay,
            isInDirSearchActive = uiState.inDirSearch.isNotBlank(),
            treeCollapsed = uiState.treeCollapsed,
            hasReturnOrigin = hasReturnOrigin,
            isAtReturnEntryDirectory = returnEntryNodeKey == null || uiState.selectedNodeKey == returnEntryNodeKey,
            focusedTreeParentKey = focusedTreeRow?.parentNodeKey,
            canNavigateUpDirectory = (uiState.selectedRef?.normalizedPath?.isNotEmpty() == true)
        )
        when (action) {
            TvDirectoryKeyAction.DismissOverlay -> dismissOverlay()
            TvDirectoryKeyAction.CloseInDirSearch -> {
                session.setSearchActive(false)
                enterContentBody()
            }
            TvDirectoryKeyAction.ReturnToOrigin -> onReturnToOrigin()
            TvDirectoryKeyAction.FocusTreeCurrentNode -> focusTreeOn(uiState.selectedNodeKey)
            TvDirectoryKeyAction.NavigateUpOneLevel -> {
                if (!session.navigateUpOneLevel()) {
                    openOverlay(TvDirectoryOverlay.NAV_RAIL)
                }
            }
            is TvDirectoryKeyAction.JumpToTreeNode -> focusTreeOn(action.nodeKey)
            TvDirectoryKeyAction.OpenNavRailOverlay -> openOverlay(TvDirectoryOverlay.NAV_RAIL)
            else -> Unit
        }
    }

    fun playVideoInCurrentBrowser(video: MediaFileDto, fromBeginning: Boolean = false) {
        activeZone = TvDirectoryFocusZone.CONTENT_BODY
        session.updateFocusMemory(focusedMediaId = video.id)
        val (ctx, candidates) = resolveBrowserVideoPlayback(uiState, video)
        host.video.openVideo(
            song = video,
            candidates = candidates,
            playbackContext = ctx,
            startFromBeginning = fromBeginning
        )
    }

    fun playAllVideosInCurrentBrowser(target: MediaFileDto?, fromBeginning: Boolean) {
        val ref = uiState.selectedRef ?: return
        activeZone = TvDirectoryFocusZone.CONTENT_BODY
        scope.launch {
            val playlist = uiState.videoFullPlaylist.ifEmpty {
                runCatching {
                    session.getOrFetchVideoPlaylist(ref, uiState.recursive, uiState.sortDescending, uiState.sortField)
                }.getOrDefault(uiState.contentItems.filter { it.isVideo() })
            }
            val startVideo = target ?: playlist.firstOrNull() ?: return@launch
            val sortMode = when (uiState.sortField) {
                DirectorySortField.TITLE -> VideoSortMode.TITLE
                DirectorySortField.EPISODE_NATURAL -> if (uiState.recursive) VideoSortMode.PATH_EPISODE else VideoSortMode.EPISODE
            }
            val ctx = VideoPlaybackContext.forDirectory(
                ref = ref,
                recursive = uiState.recursive,
                sortDescending = uiState.sortDescending,
                sortMode = sortMode
            )
            host.video.openVideo(
                song = startVideo,
                candidates = playlist,
                playbackContext = ctx,
                startFromBeginning = fromBeginning
            )
        }
    }

    fun playAudioInCurrentBrowser(startSong: MediaFileDto?) {
        val ref = uiState.selectedRef ?: return
        val audioSeeds = uiState.contentItems.filter { !it.isVideo() }
        val effRec = uiState.recursive || uiState.inDirSearch.isNotBlank()
        val sortBy = uiState.sortField.apiSortBy(effRec)
        if (startSong != null) {
            session.updateFocusMemory(focusedMediaId = startSong.id)
        }
        host.audio.onPlayUnifiedDirectoryAudioQueue(
            ref,
            uiState.recursive,
            sortBy,
            uiState.sortDescending,
            uiState.inDirSearch,
            audioSeeds,
            startSong?.id
        )
        if (startSong == null) {
            val scopeLabel = if (uiState.recursive) "含子目录" else "当前目录"
            Toast.makeText(context, "开始播放音乐（$scopeLabel）", Toast.LENGTH_SHORT).show()
        }
    }

    fun playDiscoveredVideo(item: DiscoverFileItemDto) {
        activeZone = TvDirectoryFocusZone.CONTENT_BODY
        scope.launch {
            val res = discoverSession.prepareVideoPlaybackPlan(item)
            res.onSuccess { plan ->
                host.video.openDiscoveredVideoPlan(
                    plan = plan,
                    onResolveDeferred = { target -> discoverSession.resolveDeferredEpisode(target) },
                    onPlaybackExited = { mediaId, playedSeconds ->
                        discoverSession.notifyPlaybackExited(mediaId, playedSeconds)
                    }
                )
            }.onFailure { err ->
                Toast.makeText(
                    context,
                    err.message ?: "无法播放该实时文件，请重试",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    fun playDiscoveredAudio(item: DiscoverFileItemDto) {
        activeZone = TvDirectoryFocusZone.CONTENT_BODY
        scope.launch {
            val res = discoverSession.prepareAudioPlaybackSeed(item)
            res.onSuccess { (songs, idx) ->
                host.audio.onPlaySongFromList(songs, idx)
            }.onFailure { err ->
                Toast.makeText(
                    context,
                    err.message ?: "无法播放该音频文件，请重试",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    fun locateDiscoveredItemInLibrary(item: DiscoverFileItemDto) {
        val mediaId = item.mediaId ?: return
        val normPath = DirectoryRef.normalizeDirPath(item.path)
        val parentDir = normPath.substringBeforeLast('/', "")
        val ref = DirectoryRef(
            sourceId = item.sourceId,
            path = parentDir,
            displayName = if (parentDir.isEmpty()) discoverUiState.location.sourceName ?: "根目录" else DirectoryRef.leafNameOf(parentDir),
            parentPath = parentDir.substringBeforeLast('/', "").ifEmpty { null }
        )
        browseMode = TvDirectoryBrowseMode.LIBRARY
        session.cancelPendingPreview()
        suppressTreePreviewUntilMs = SystemClock.uptimeMillis() + 900L
        session.revealAndSelectDirectory(
            DirectoryLocateRequest(
                targetRef = ref,
                highlightMediaId = mediaId,
                mediaFilter = DirectoryMediaFilter.ALL
            )
        )
        enterContentBody()
    }

    val resolvedRoute by host.auth.resolvedRouteFlow.collectAsState()
    val isCurrentPinned = uiState.selectedRef?.let { dirVm.isPinned(it) } == true
    val isCurrentDiscoverPinned = discoverVm.isPinned(discoverUiState.location)

    val effectiveVideosForOptions = remember(uiState.videoFullPlaylist, uiState.contentItems) {
        uiState.videoFullPlaylist.ifEmpty { uiState.contentItems.filter { it.isVideo() } }
    }
    val watchedVideosForOptions = remember(effectiveVideosForOptions, videoVm.watchRecordsById) {
        effectiveVideosForOptions.filter { videoVm.watchRecordsById[it.id]?.status == PersistedWatchStatus.COMPLETED }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    horizontal = layout.overscanHorizontalDp.dp,
                    vertical = layout.overscanVerticalDp.dp
                ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // ==================== 顶部沉浸条：[☰ 导航] + [目录 | 发现] + 面包屑 + 状态/时钟 ====================
            TvDirectoryTopBar(
                browseMode = browseMode,
                currentRef = uiState.selectedRef,
                discoverLocation = discoverUiState.location,
                resolvedRoute = resolvedRoute,
                clockText = clockText,
                navBtnFocusRequester = topNavBtnRequester,
                onZoneEntered = { activeZone = TvDirectoryFocusZone.TOP_BAR },
                onOpenNavOverlay = { openOverlay(TvDirectoryOverlay.NAV_RAIL) },
                onSwitchMode = { target -> switchBrowseMode(target) },
                onClickLibraryBreadcrumb = { seg ->
                    session.selectDirectory(seg, pushToHistory = true, alsoExpandInTree = true)
                    enterContentBody()
                },
                onClickLibraryAllRoot = {
                    focusTreeOn(uiState.roots.firstOrNull()?.nodeKey)
                },
                onClickDiscoverBreadcrumb = { loc ->
                    discoverSession.openLocation(loc, pushHistory = true)
                    activeZone = TvDirectoryFocusZone.CONTENT_BODY
                    localDiscoverRestoreToken++
                },
                onClickDiscoverAllRoot = {
                    discoverSession.openLocation(DiscoverLocation(), pushHistory = true)
                    activeZone = TvDirectoryFocusZone.CONTENT_BODY
                    localDiscoverRestoreToken++
                }
            )

            // ==================== 主内容区：目录双栏 vs 发现实时列表 ====================
            if (browseMode == TvDirectoryBrowseMode.DISCOVER) {
                TvDiscoverPane(
                    uiState = discoverUiState,
                    pinnedDirectories = discoverVm.pinnedDirectories,
                    isCurrentPinned = isCurrentDiscoverPinned,
                    focusMemory = focusMemory,
                    activeZone = activeZone,
                    activeOverlay = activeOverlay,
                    isVideoPlayerActive = isVideoPlayerActive,
                    restoreToken = combinedDiscoverRestoreToken,
                    toolbarFirstRequester = discoverToolbarFirstRequester,
                    topBarFocusRequester = topNavBtnRequester,
                    onZoneChanged = { z -> activeZone = z },
                    onLeftBoundary = { openOverlay(TvDirectoryOverlay.NAV_RAIL) },
                    onRefresh = { discoverSession.refresh() },
                    onCycleSort = { discoverSession.cycleSortMode() },
                    onToggleOnlyUnindexed = { discoverSession.toggleOnlyUnindexed() },
                    onSyncDirectory = {
                        discoverSession.syncCurrentDirectory { result ->
                            result.onSuccess { resp ->
                                Toast.makeText(
                                    context,
                                    "已登记 ${resp.registeredCount} 个新文件（已有 ${resp.alreadyIndexedCount} 个）",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }.onFailure { err ->
                                Toast.makeText(
                                    context,
                                    "同步失败：${err.message ?: "请稍后重试"}",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    },
                    onTogglePinCurrent = {
                        val loc = discoverUiState.location
                        if (!loc.isRootOverview) {
                            val pinned = discoverVm.togglePin(loc)
                            Toast.makeText(
                                context,
                                if (pinned) "已收藏常用发现目录「${loc.displayName}」" else "已取消收藏「${loc.displayName}」",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    },
                    onOpenPinnedDialog = { openOverlay(TvDirectoryOverlay.DISCOVER_PINNED_SHEET) },
                    onOpenPinnedShortcut = { pinned ->
                        discoverSession.openLocation(
                            DiscoverLocation(
                                sourceId = pinned.sourceId,
                                sourceName = pinned.sourceName,
                                path = pinned.normalizedPath
                            ),
                            pushHistory = true
                        )
                        activeZone = TvDirectoryFocusZone.CONTENT_BODY
                        localDiscoverRestoreToken++
                    },
                    onDismissNotice = { discoverSession.clearStatusNotice() },
                    onClickItem = { item ->
                        when {
                            item.isDirectory() -> {
                                discoverSession.openItemDirectory(item)
                                activeZone = TvDirectoryFocusZone.CONTENT_BODY
                                localDiscoverRestoreToken++
                            }
                            item.isZeroSize -> {
                                Toast.makeText(context, "文件大小为 0（可能仍在下载中），暂无法播放", Toast.LENGTH_SHORT).show()
                            }
                            item.isVideoFile() -> playDiscoveredVideo(item)
                            item.isAudioFile() -> playDiscoveredAudio(item)
                            else -> {
                                Toast.makeText(context, "暂不支持直接播放此类文件：${item.name}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onPlayFirstVideo = { first -> playDiscoveredVideo(first) },
                    onPlayFirstAudio = { first -> playDiscoveredAudio(first) },
                    onItemMenu = { item ->
                        menuDiscoverItem = item
                        openOverlay(TvDirectoryOverlay.CONTEXT_MENU)
                    },
                    onFocusedItemKeyChanged = { k -> discoverSession.updateFocusKey(k) },
                    modifier = Modifier.weight(1f)
                )
            } else {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    if (!uiState.treeCollapsed) {
                        TvDirectoryTreePane(
                            uiState = uiState,
                            treeRegistry = treeRegistry,
                            topBarFocusRequester = topNavBtnRequester,
                            treeFocusTrigger = treeFocusTrigger,
                            pendingJumpNodeKey = pendingJumpNodeKey,
                            onConsumedJumpNode = { pendingJumpNodeKey = null },
                            onSelectFilter = { filter -> session.setMediaFilter(filter) },
                            onRetryRoots = { session.refreshAll() },
                            onRowFocused = { row ->
                                focusedTreeRow = row
                                // 280ms 防抖预览：绝不提前加载播放队列、绝不抢焦点、绝不覆写正式历史；
                                // 同时在右侧子目录钻取/加载保护期内屏蔽 Compose 焦点逃逸引发的误预览
                                if (TvDirectoryFocusRules.shouldScheduleTreePreview(
                                        isContentLoading = uiState.isContentLoading,
                                        activeOverlay = activeOverlay,
                                        nowMs = SystemClock.uptimeMillis(),
                                        suppressPreviewUntilMs = suppressTreePreviewUntilMs
                                    )
                                ) {
                                    session.scheduleFocusPreview(row.node, delayMs = 280L)
                                }
                            },
                            onRowConfirm = { row ->
                                session.selectDirectory(row.node.ref, pushToHistory = true, alsoExpandInTree = true)
                                enterContentBody()
                            },
                            onRowRightKey = { row ->
                                when (val act = TvDirectoryFocusRules.onTreeRightKey(row)) {
                                    is TvDirectoryKeyAction.ExpandTreeNode -> session.expandNode(act.nodeKey)
                                    is TvDirectoryKeyAction.ConfirmAndEnterContent -> {
                                        session.selectDirectory(row.node.ref, pushToHistory = true)
                                        enterContentBody()
                                    }
                                    else -> Unit
                                }
                            },
                            onRowLeftKey = { row ->
                                when (val act = TvDirectoryFocusRules.onTreeLeftKey(row)) {
                                    is TvDirectoryKeyAction.CollapseTreeNode -> session.collapseNode(act.nodeKey)
                                    is TvDirectoryKeyAction.JumpToTreeNode -> focusTreeOn(act.nodeKey)
                                    TvDirectoryKeyAction.OpenNavRailOverlay -> openOverlay(TvDirectoryOverlay.NAV_RAIL)
                                    else -> Unit
                                }
                            },
                            onRowMenuOrLongPress = { row ->
                                menuTreeNode = row.node
                                openOverlay(TvDirectoryOverlay.CONTEXT_MENU)
                            },
                            onRetryNode = { row -> session.expandNode(row.node.nodeKey, forceRefresh = true) },
                            onZoneEntered = { activeZone = TvDirectoryFocusZone.TREE }
                        )
                    }

                    TvDirectoryContentPane(
                        uiState = uiState,
                        activeServerUrl = host.auth.activeServerUrl,
                        watchRecordsById = videoVm.watchRecordsById,
                        favoriteSongIds = host.library.favoriteSongIds,
                        currentAudioId = host.audio.currentMediaItem?.mediaId?.toIntOrNull(),
                        isAudioPlaying = host.audio.isPlaying,
                        isCurrentDirPinned = isCurrentPinned,
                        pinnedCount = dirVm.pinnedDirectories.size,
                        focusMemory = focusMemory,
                        activeZone = activeZone,
                        activeOverlay = activeOverlay,
                        isVideoPlayerActive = isVideoPlayerActive,
                        contentFocusRestoreToken = combinedContentRestoreToken,
                        toolbarFirstFocusRequester = toolbarFirstRequester,
                        topBarFocusRequester = topNavBtnRequester,
                        onZoneChanged = { z -> activeZone = z },
                        onContentLeftBoundary = {
                            when (TvDirectoryFocusRules.onContentBodyLeftBoundary(uiState.treeCollapsed)) {
                                TvDirectoryKeyAction.FocusTreeCurrentNode -> focusTreeOn(uiState.selectedNodeKey)
                                TvDirectoryKeyAction.OpenNavRailOverlay -> openOverlay(TvDirectoryOverlay.NAV_RAIL)
                                else -> Unit
                            }
                        },
                        onToggleTreeCollapsed = {
                            val nextCollapsed = !uiState.treeCollapsed
                            session.setTreeCollapsed(nextCollapsed)
                            activeZone = TvDirectoryFocusRules.zoneAfterTreeCollapseToggle(activeZone, nextCollapsed)
                            if (nextCollapsed) {
                                localContentRestoreToken++
                            }
                        },
                        onPlayDirectoryVideos = { target, fromBegin -> playAllVideosInCurrentBrowser(target, fromBegin) },
                        onPlayDirectoryAudio = { startSong -> playAudioInCurrentBrowser(startSong) },
                        onToggleRecursive = { session.toggleRecursive(!uiState.recursive) },
                        onOpenInDirSearch = { openOverlay(TvDirectoryOverlay.SEARCH_DIALOG) },
                        onClearInDirSearch = { session.setSearchActive(false) },
                        onOpenOptionsSheet = { openOverlay(TvDirectoryOverlay.OPTIONS_SHEET) },
                        onOpenPinnedSheet = { openOverlay(TvDirectoryOverlay.PINNED_SHEET) },
                        onRefreshCurrent = { session.reloadCurrentDirectory(forceRefresh = true) },
                        onDismissFallbackNotice = { session.clearFallbackNotice() },
                        onOpenSubfolder = { folder ->
                            session.openChildFolder(folder)
                            enterContentBody()
                        },
                        onSubfolderMenu = { folder ->
                            menuTreeNode = folder
                            openOverlay(TvDirectoryOverlay.CONTEXT_MENU)
                        },
                        onClickVideo = { video -> playVideoInCurrentBrowser(video, fromBeginning = false) },
                        onClickAudio = { song -> playAudioInCurrentBrowser(song) },
                        onMediaMenu = { media ->
                            menuMedia = media
                            openOverlay(TvDirectoryOverlay.CONTEXT_MENU)
                        },
                        onLoadPreviousPage = { session.loadPreviousPage() },
                        onLoadNextPage = { session.loadNextPage() },
                        onFocusedMediaChanged = { id -> session.updateFocusMemory(focusedMediaId = id) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // ==================== 一级侧栏抽屉浮层（不占常驻宽度，随时按 ☰ / 左键唤出） ====================
        if (activeOverlay == TvDirectoryOverlay.NAV_RAIL) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.65f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { dismissOverlay() }
                    )
            ) {
                TvLeftNavRail(
                    items = navItems,
                    selectedDestination = TvNavDestination.DIRECTORIES,
                    railFocusRequesters = railFocusRequesters,
                    currentAudioSong = currentAudioSong,
                    isAudioPlaying = host.audio.isPlaying,
                    onSelectDestination = { dest ->
                        activeOverlay = TvDirectoryOverlay.NONE
                        if (dest != TvNavDestination.DIRECTORIES) {
                            onSelectDestination(dest)
                        } else {
                            dismissOverlay()
                        }
                    },
                    onMoveFocusToContent = { dismissOverlay() },
                    onMiniPlayerClick = {
                        activeOverlay = TvDirectoryOverlay.NONE
                        onOpenFullMusicPlayer()
                    }
                )
            }
        }
    }

    // ==================== 目录内搜索弹窗 ====================
    if (activeOverlay == TvDirectoryOverlay.SEARCH_DIALOG) {
        TvDirectorySearchDialog(
            directoryName = uiState.selectedRef?.displayName ?: "当前目录",
            initialQuery = uiState.inDirSearch,
            onSubmit = { q ->
                session.submitInDirectorySearchImmediately(q)
                enterContentBody()
            },
            onClear = {
                session.setSearchActive(false)
                enterContentBody()
            },
            onOpenGlobalSearch = {
                activeOverlay = TvDirectoryOverlay.NONE
                onOpenGlobalSearch()
            },
            onDismiss = { dismissOverlay() }
        )
    }

    // ==================== 浏览选项弹窗（工具栏 [更多 ⋮] 或菜单键呼出） ====================
    if (activeOverlay == TvDirectoryOverlay.OPTIONS_SHEET) {
        TvDirectoryOptionsDialog(
            directoryName = uiState.selectedRef?.displayName ?: "当前目录",
            viewMode = uiState.viewMode,
            recursive = uiState.recursive,
            sortField = uiState.sortField,
            sortDescending = uiState.sortDescending,
            hasSelectedDir = uiState.selectedRef != null,
            isCurrentDirPinned = isCurrentPinned,
            pinnedCount = dirVm.pinnedDirectories.size,
            watchedCount = watchedVideosForOptions.size,
            onToggleViewMode = {
                val next = if (uiState.viewMode == DirectoryContentViewMode.GRID) {
                    DirectoryContentViewMode.LIST
                } else {
                    DirectoryContentViewMode.GRID
                }
                session.setViewMode(next)
            },
            onToggleRecursive = { session.toggleRecursive(!uiState.recursive) },
            onCycleSortField = {
                val next = if (uiState.sortField == DirectorySortField.EPISODE_NATURAL) {
                    DirectorySortField.TITLE
                } else {
                    DirectorySortField.EPISODE_NATURAL
                }
                session.setSort(next, uiState.sortDescending)
            },
            onToggleSortDirection = { session.toggleSortDirection() },
            onTogglePinCurrent = {
                val ref = uiState.selectedRef ?: return@TvDirectoryOptionsDialog
                val pinned = dirVm.togglePin(ref, uiState.mediaFilter)
                videoVm.refreshLocalStores(resolveNextUp = false)
                Toast.makeText(
                    context,
                    if (pinned) "已收藏常用目录「${ref.displayName}」" else "已取消收藏「${ref.displayName}」",
                    Toast.LENGTH_SHORT
                ).show()
            },
            onOpenPinnedSheet = { openOverlay(TvDirectoryOverlay.PINNED_SHEET) },
            onRefreshCurrent = { session.reloadCurrentDirectory(forceRefresh = true) },
            onRequestClearWatched = { pendingClearWatched = watchedVideosForOptions },
            onDismiss = { dismissOverlay() }
        )
    }

    // ==================== 常用发现目录弹窗 ====================
    if (activeOverlay == TvDirectoryOverlay.DISCOVER_PINNED_SHEET) {
        TvPinnedDiscoverDialog(
            pinnedDirectories = discoverVm.pinnedDirectories,
            onSelectPinned = { pinned ->
                activeOverlay = TvDirectoryOverlay.NONE
                discoverSession.openLocation(
                    DiscoverLocation(
                        sourceId = pinned.sourceId,
                        sourceName = pinned.sourceName,
                        path = pinned.normalizedPath
                    ),
                    pushHistory = true
                )
                activeZone = TvDirectoryFocusZone.CONTENT_BODY
                localDiscoverRestoreToken++
            },
            onUnpin = { pinned ->
                discoverVm.togglePin(
                    DiscoverLocation(
                        sourceId = pinned.sourceId,
                        sourceName = pinned.sourceName,
                        path = pinned.normalizedPath
                    )
                )
                Toast.makeText(context, "已取消收藏「${pinned.displayName}」", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { dismissOverlay() }
        )
    }

    // ==================== 发现条目上下文菜单 ====================
    if (activeOverlay == TvDirectoryOverlay.CONTEXT_MENU && menuDiscoverItem != null) {
        val item = menuDiscoverItem!!
        val actions = buildList {
            if (item.isDirectory()) {
                add(
                    TvMenuActionItem("进入目录") {
                        discoverSession.openItemDirectory(item)
                        activeZone = TvDirectoryFocusZone.CONTENT_BODY
                        localDiscoverRestoreToken++
                    }
                )
                val targetLoc = DiscoverLocation(
                    sourceId = item.sourceId,
                    sourceName = if (discoverUiState.location.isRootOverview) item.name else discoverUiState.location.sourceName,
                    path = if (discoverUiState.location.isRootOverview) "" else item.path
                )
                val isItemPinned = discoverVm.isPinned(targetLoc)
                add(
                    TvMenuActionItem(if (isItemPinned) "取消收藏发现目录" else "收藏为常用发现目录") {
                        val pinned = discoverVm.togglePin(targetLoc)
                        Toast.makeText(
                            context,
                            if (pinned) "已收藏「${targetLoc.displayName}」" else "已取消收藏",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                )
            } else {
                if (item.isVideoFile() && !item.isZeroSize) {
                    add(
                        TvMenuActionItem(if (item.isIndexed()) "立即播放" else "立即播放（快速登记）") {
                            playDiscoveredVideo(item)
                        }
                    )
                } else if (item.isAudioFile() && !item.isZeroSize) {
                    add(
                        TvMenuActionItem(if (item.isIndexed()) "立即播放音频" else "立即播放（快速登记）") {
                            playDiscoveredAudio(item)
                        }
                    )
                }
                if (item.isIndexed()) {
                    add(
                        TvMenuActionItem("定位到媒体库", "切换至「目录」模式并自动展开所在路径") {
                            locateDiscoveredItemInLibrary(item)
                        }
                    )
                }
                if (!discoverUiState.location.isRootOverview) {
                    add(
                        TvMenuActionItem("同步本目录全部新文件入库") {
                            discoverSession.syncCurrentDirectory()
                        }
                    )
                }
            }
        }
        if (actions.isNotEmpty()) {
            TvContextMenuDialog(
                title = item.name,
                subtitle = item.path.ifBlank { "扫描源根目录" },
                actions = actions,
                onDismiss = { dismissOverlay() }
            )
        }
    }

    // ==================== 常用收藏目录直达弹窗 ====================
    if (activeOverlay == TvDirectoryOverlay.PINNED_SHEET) {
        TvPinnedDirectoriesDialog(
            pinnedDirectories = dirVm.pinnedDirectories,
            onSelectPinned = { pinned ->
                activeOverlay = TvDirectoryOverlay.NONE
                session.revealAndSelectDirectory(
                    DirectoryLocateRequest(
                        targetRef = pinned.toDirectoryRef(),
                        mediaFilter = DirectoryMediaFilter.fromKey(pinned.mediaFilter)
                    )
                )
                enterContentBody()
            },
            onUnpin = { pinned ->
                dirVm.unpin(pinned.stableKey)
                videoVm.refreshLocalStores(resolveNextUp = false)
                Toast.makeText(context, "已取消收藏「${pinned.displayName}」", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { dismissOverlay() }
        )
    }

    // ==================== 文件夹上下文菜单 ====================
    if (activeOverlay == TvDirectoryOverlay.CONTEXT_MENU && menuTreeNode != null) {
        val node = menuTreeNode!!
        val isNodeExpanded = node.nodeKey in uiState.expandedNodeKeys
        val isNodePinned = dirVm.isPinned(node.ref)
        val actions = buildList {
            add(
                TvMenuActionItem("打开并进入此目录") {
                    session.selectDirectory(node.ref, pushToHistory = true, alsoExpandInTree = true)
                    enterContentBody()
                }
            )
            if (node.hasSubfolders) {
                add(
                    TvMenuActionItem(if (isNodeExpanded) "折叠子目录" else "展开子目录") {
                        session.toggleNodeExpanded(node.nodeKey)
                    }
                )
            }
            if (node.videoCount > 0) {
                add(
                    TvMenuActionItem("播放目录全部视频（含子目录 ${node.videoCount}）") {
                        session.selectDirectory(node.ref, pushToHistory = true)
                        scope.launch {
                            val list = runCatching {
                                session.getOrFetchVideoPlaylist(node.ref, recursive = true, sortDescending = uiState.sortDescending, sortField = uiState.sortField)
                            }.getOrDefault(emptyList())
                            val first = list.firstOrNull() ?: return@launch
                            val sortMode = if (uiState.sortField == DirectorySortField.TITLE) VideoSortMode.TITLE else VideoSortMode.PATH_EPISODE
                            host.video.openVideo(
                                song = first,
                                candidates = list,
                                playbackContext = VideoPlaybackContext.forDirectory(node.ref, recursive = true, sortDescending = uiState.sortDescending, sortMode = sortMode)
                            )
                        }
                    }
                )
            }
            if (node.audioCount > 0) {
                add(
                    TvMenuActionItem("播放目录全部音乐（含子目录 ${node.audioCount}）") {
                        host.audio.onPlayUnifiedDirectoryAudioQueue(
                            node.ref,
                            true,
                            uiState.sortField.apiSortBy(recursive = true),
                            uiState.sortDescending,
                            "",
                            emptyList(),
                            null
                        )
                    }
                )
            }
            add(
                TvMenuActionItem(if (isNodePinned) "取消收藏目录" else "收藏为常用目录") {
                    val nowPinned = dirVm.togglePin(node.ref, uiState.mediaFilter)
                    videoVm.refreshLocalStores(resolveNextUp = false)
                    Toast.makeText(
                        context,
                        if (nowPinned) "已收藏「${node.ref.displayName}」" else "已取消收藏「${node.ref.displayName}」",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            )
            add(
                TvMenuActionItem("刷新该节点") {
                    session.expandNode(node.nodeKey, forceRefresh = true)
                }
            )
        }
        TvContextMenuDialog(
            title = node.ref.displayName,
            subtitle = node.ref.normalizedPath.ifEmpty { "扫描源根目录" },
            actions = actions,
            onDismiss = { dismissOverlay() }
        )
    }

    // ==================== 媒体文件上下文菜单 ====================
    if (activeOverlay == TvDirectoryOverlay.CONTEXT_MENU && menuMedia != null) {
        val media = menuMedia!!
        val isFav = media.id in host.library.favoriteSongIds
        val actions = buildList {
            if (media.isVideo()) {
                add(TvMenuActionItem("立即播放 / 续播") { playVideoInCurrentBrowser(media, fromBeginning = false) })
                add(TvMenuActionItem("从头播放") { playVideoInCurrentBrowser(media, fromBeginning = true) })
                if (videoVm.watchRecordsById[media.id] != null) {
                    add(
                        TvMenuActionItem("清除本集观看记录", isDanger = true) {
                            videoVm.removeVideoWatchRecord(media.id)
                            Toast.makeText(context, "已清除观看记录", Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            } else {
                add(TvMenuActionItem("从本首起播目录音乐队列") { playAudioInCurrentBrowser(media) })
                add(
                    TvMenuActionItem("加入下一首播放") {
                        host.audio.onPlayNextSong(media)
                        Toast.makeText(context, "已加入下一首播放", Toast.LENGTH_SHORT).show()
                    }
                )
            }
            add(
                TvMenuActionItem(if (isFav) "取消收藏" else "加入收藏") {
                    host.library.toggleFavorite(media.id)
                }
            )
        }
        TvContextMenuDialog(
            title = media.title?.ifBlank { null } ?: "媒体 #${media.id}",
            subtitle = media.parentPath ?: media.filePath,
            actions = actions,
            onDismiss = { dismissOverlay() }
        )
    }

    // ==================== 清除目录观看记录二次确认 ====================
    pendingClearWatched?.let { list ->
        TvConfirmDialog(
            title = "清除当前目录观看记录？",
            message = "将清除当前目录内 ${list.size} 个已看视频的本地观看状态与断点记录，不影响 NAS 原文件。",
            confirmText = "确认清除",
            isDanger = true,
            onConfirm = {
                list.forEach { videoVm.removeVideoWatchRecord(it.id) }
                pendingClearWatched = null
                Toast.makeText(context, "已清除 ${list.size} 条观看记录", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { pendingClearWatched = null }
        )
    }
}

@Composable
private fun TvDirectoryTopBar(
    browseMode: TvDirectoryBrowseMode,
    currentRef: DirectoryRef?,
    discoverLocation: DiscoverLocation,
    resolvedRoute: ResolvedNetworkRoute,
    clockText: String,
    navBtnFocusRequester: FocusRequester,
    onZoneEntered: () -> Unit,
    onOpenNavOverlay: () -> Unit,
    onSwitchMode: (TvDirectoryBrowseMode) -> Unit,
    onClickLibraryBreadcrumb: (DirectoryRef) -> Unit,
    onClickLibraryAllRoot: () -> Unit,
    onClickDiscoverBreadcrumb: (DiscoverLocation) -> Unit,
    onClickDiscoverAllRoot: () -> Unit
) {
    val typography = TvTheme.typography
    val linkColor = when (resolvedRoute.activeKind) {
        ActiveRouteKind.LAN_DIRECT -> TvColors.AccentGreen
        ActiveRouteKind.TAILSCALE -> Color(0xFFBA68C8)
        ActiveRouteKind.PUBLIC_HTTPS -> TvColors.LinkPublicBlue
    }
    val linkText = buildString {
        append(resolvedRoute.activeKind.shortLabel)
        resolvedRoute.latencyMs?.let { append(" ${it}ms") }
    }
    val libraryBreadcrumbs = remember(currentRef) { currentRef?.breadcrumbSegments().orEmpty() }
    val discoverBreadcrumbs = remember(discoverLocation) { discoverLocation.breadcrumbs() }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { if (it.hasFocus) onZoneEntered() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        TvActionChip(
            label = "导航",
            icon = Icons.Default.Menu,
            modifier = Modifier.focusRequester(navBtnFocusRequester),
            onClick = onOpenNavOverlay
        )

        // [目录] [发现] 双模式简洁切换
        TvActionChip(
            label = TvDirectoryBrowseMode.LIBRARY.label,
            selected = browseMode == TvDirectoryBrowseMode.LIBRARY,
            onClick = { onSwitchMode(TvDirectoryBrowseMode.LIBRARY) }
        )
        TvActionChip(
            label = TvDirectoryBrowseMode.DISCOVER.label,
            selected = browseMode == TvDirectoryBrowseMode.DISCOVER,
            onClick = { onSwitchMode(TvDirectoryBrowseMode.DISCOVER) }
        )

        // 可横滑面包屑（随 [目录] / [发现] 切换展示对应路径）
        LazyRow(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (browseMode == TvDirectoryBrowseMode.LIBRARY) {
                item(key = "bc_all") {
                    TvActionChip(
                        label = "全部目录",
                        selected = currentRef == null,
                        onClick = onClickLibraryAllRoot
                    )
                }
                itemsIndexed(libraryBreadcrumbs, key = { idx, seg -> "bc_${idx}_${seg.stableKey}" }) { idx, seg ->
                    val isLast = idx == libraryBreadcrumbs.lastIndex
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ChevronRight,
                            contentDescription = null,
                            tint = TvColors.TextMuted,
                            modifier = Modifier.size(18.dp)
                        )
                        TvActionChip(
                            label = if (seg.displayName.length > 22) seg.displayName.take(20) + "…" else seg.displayName,
                            selected = isLast,
                            modifier = Modifier.widthIn(max = 260.dp),
                            onClick = { if (!isLast) onClickLibraryBreadcrumb(seg) }
                        )
                    }
                }
            } else {
                item(key = "bc_disc_root") {
                    TvActionChip(
                        label = "全部源",
                        selected = discoverLocation.isRootOverview,
                        onClick = onClickDiscoverAllRoot
                    )
                }
                itemsIndexed(discoverBreadcrumbs, key = { idx, seg -> "bcd_${idx}_${seg.stableKey}" }) { idx, seg ->
                    val isLast = idx == discoverBreadcrumbs.lastIndex
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ChevronRight,
                            contentDescription = null,
                            tint = TvColors.TextMuted,
                            modifier = Modifier.size(18.dp)
                        )
                        TvActionChip(
                            label = if (seg.displayName.length > 22) seg.displayName.take(20) + "…" else seg.displayName,
                            selected = isLast,
                            modifier = Modifier.widthIn(max = 260.dp),
                            onClick = { if (!isLast) onClickDiscoverBreadcrumb(seg) }
                        )
                    }
                }
            }
        }

        // 右侧精简网络延迟与时钟徽章
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = TvColors.Surface,
            border = BorderStroke(1.dp, TvColors.SubtleBorder)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(linkColor)
                )
                Text(
                    text = linkText,
                    style = typography.badge.copy(color = linkColor),
                    maxLines = 1
                )
            }
        }

        Spacer(modifier = Modifier.width(2.dp))
        Text(
            text = clockText,
            style = typography.cardTitle.copy(
                color = TvColors.TextPrimary,
                fontWeight = FontWeight.SemiBold
            ),
            maxLines = 1
        )
    }
}
