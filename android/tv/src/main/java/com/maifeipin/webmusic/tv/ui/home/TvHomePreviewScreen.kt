package com.maifeipin.webmusic.tv.ui.home

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.maifeipin.webmusic.core.network.VideoWorkFormatter
import com.maifeipin.webmusic.core.network.VideoWorkSummaryDto
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvAlbumSquareCard
import com.maifeipin.webmusic.tv.ui.components.TvContextMenuDialog
import com.maifeipin.webmusic.tv.ui.components.TvEmptyOrErrorCard
import com.maifeipin.webmusic.tv.ui.components.TvFolderTileCard
import com.maifeipin.webmusic.tv.ui.components.TvMenuActionItem
import com.maifeipin.webmusic.tv.ui.components.TvVideoCardFormatter
import com.maifeipin.webmusic.tv.ui.components.TvVideoPosterCard
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.focus.TvFocusMemory
import com.maifeipin.webmusic.tv.ui.focus.TvFocusSnapshot
import com.maifeipin.webmusic.tv.ui.focus.TvRestoreListFocusEffect
import com.maifeipin.webmusic.tv.ui.focus.rememberTvItemFocusRegistry
import com.maifeipin.webmusic.tv.ui.focus.tvFocusItem
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvCoverSizing
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.host.WebMusicHostState
import kotlinx.coroutines.delay

/**
 * TV 首页（阶段 3.1E-2 完整交互版）：
 * - 统一等高 16:9 继续观看卡片（固定 2 行主标题 + 1 行去重副标题 + 剧集分色海报 + 预留缩略图槽位）；
 * - 默认焦点优先恢复上次焦点或落于继续观看第 1 张卡片，支持开机一键续播；
 * - 常用固定目录与扫描源卡片直接钻入对应视频目录；最近播放音乐一键起播完整历史队列；
 * - 遥控器菜单键支持「从头播放 / 定位到所在目录 / 移除观看记录」。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvHomePreviewScreen(
    host: WebMusicHostState,
    focusMemory: TvFocusMemory,
    firstFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester,
    focusRestoreToken: Long = 0L,
    onNavigateToVideos: () -> Unit,
    onNavigateToRecentVideos: () -> Unit = onNavigateToVideos,
    onOpenWorkDetail: (Int) -> Unit = {},
    onOpenVideoDirectory: (DirectoryRef, Int?) -> Unit = { _, _ -> onNavigateToVideos() },
    onNavigateToDirectories: () -> Unit = onNavigateToVideos,
    onNavigateToMusic: () -> Unit
) {
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val videoVm = host.library.videoViewModel
    val workVm = host.library.videoWorkViewModel

    val heroWorks = workVm.heroWorks
    val continueCards = videoVm.continueWatchingCards
    val nextUpMap = videoVm.continueWatchingNextUp
    val artworkByMediaId = workVm.workArtworkByMediaId
    val pinnedDirs = videoVm.pinnedDirectories
    val rootSources = videoVm.rootSources
    val recentMusic = host.library.historyState.items.filter { it.mediaFile != null }

    var menuRecord by remember { mutableStateOf<VideoWatchRecord?>(null) }

    LaunchedEffect(host.auth.isAuthenticated, host.auth.activeServerUrl) {
        if (host.auth.isAuthenticated) {
            workVm.loadHeroWorksIfNeeded()
            videoVm.refreshLocalStores(resolveNextUp = true)
            if (videoVm.rootSources.isEmpty() && !videoVm.isRootLoading) {
                videoVm.loadRootSources()
            }
            host.library.loadHistoryList(forceRefresh = false)
        }
    }

    LaunchedEffect(host.auth.isAuthenticated, continueCards) {
        if (host.auth.isAuthenticated && continueCards.isNotEmpty()) {
            workVm.loadArtworkForMediaIds(continueCards.map { it.mediaId })
        }
    }

    val homeColumnState = rememberLazyListState()
    val continueRowState = rememberLazyListState()
    val dirRowState = rememberLazyListState()
    val musicRowState = rememberLazyListState()
    val continueRegistry = rememberTvItemFocusRegistry()

    val hasHero = heroWorks.isNotEmpty()
    val hasContinue = continueCards.isNotEmpty()
    val hasPinned = pinnedDirs.isNotEmpty()
    val hasRootFallback = !hasPinned && rootSources.isNotEmpty()
    val continueKeys = remember(continueCards) { continueCards.map { "cw_${it.mediaId}" } }
    val continueSnapshot = remember(focusMemory, continueKeys, focusRestoreToken) {
        TvFocusMemory.resolveContinueWatchingSnapshot(focusMemory.get("home_continue"), continueKeys)
    }
    val hasContinueRestoreSnapshot = continueSnapshot != null && focusRestoreToken > 0L

    // 若最新观看影片插入头部导致旧焦点快照失效，自动滚动回最左侧确保新剧（如《黑镜》）首屏可见
    val latestContinueMediaId = continueCards.firstOrNull()?.mediaId
    LaunchedEffect(latestContinueMediaId, continueSnapshot == null) {
        if (latestContinueMediaId != null && continueSnapshot == null) {
            continueRowState.scrollToItem(0)
        }
    }

    // 仅在退出播放器/明确需要恢复继续观看焦点时聚焦继续观看；首次打开首页优先让 Hero 完整展示在首屏
    TvRestoreListFocusEffect(
        restoreToken = focusRestoreToken,
        listState = continueRowState,
        itemKeys = continueKeys,
        snapshot = continueSnapshot,
        registry = continueRegistry,
        fallbackRequester = firstFocusRequester,
        enabled = hasContinue && host.video.activeSong == null && (hasContinueRestoreSnapshot || !hasHero)
    )

    LaunchedEffect(hasHero, hasContinueRestoreSnapshot) {
        if (hasHero && !hasContinueRestoreSnapshot) {
            homeColumnState.scrollToItem(0)
            runCatching { firstFocusRequester.requestFocus() }
        }
    }

    LaunchedEffect(hasContinue, hasHero, hasPinned, hasRootFallback, recentMusic.isNotEmpty()) {
        if (!hasContinue && !hasHero) {
            val requested = runCatching { firstFocusRequester.requestFocus() }.isSuccess
            if (!requested && !hasPinned && !hasRootFallback && recentMusic.isEmpty()) {
                runCatching { leftRailFocusRequester.requestFocus() }
            }
        }
    }

    LazyColumn(
        state = homeColumnState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = 8.dp,
            bottom = (layout.overscanVerticalDp + 24f).dp
        ),
        verticalArrangement = Arrangement.spacedBy(layout.shelfSpacingDp.dp)
    ) {
        // ==================== Shelf 0: 轻量 Emby 风格静态 Hero 横幅（500ms 焦点防抖、零预告片） ====================
        if (hasHero) {
            item(key = "shelf_hero") {
                TvHomeHeroBanner(
                    works = heroWorks,
                    serverUrl = host.auth.activeServerUrl,
                    authToken = host.auth.tokenManager.token,
                    primaryFocusRequester = firstFocusRequester,
                    leftRailFocusRequester = leftRailFocusRequester,
                    onOpenDetail = onOpenWorkDetail,
                    onOpenPosterWall = onNavigateToVideos
                )
            }
        }

        // ==================== Shelf 1: 继续观看 ====================
        item(key = "shelf_continue") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(text = "继续观看", style = typography.sectionTitle)
                        if (continueCards.isNotEmpty()) {
                            Text(
                                text = "确认键续播 · 菜单键更多 · 共 ${continueCards.size} 部",
                                style = typography.subtitle.copy(color = TvColors.TextMuted)
                            )
                        }
                    }
                    TvActionChip(
                        label = "全部 ›",
                        onClick = onNavigateToRecentVideos
                    )
                }

                if (continueCards.isEmpty()) {
                    TvEmptyOrErrorCard(
                        title = "还没有观看记录",
                        subtitle = "按确认键前往视频目录选择动画、电影或演唱会，观看后将自动出现在这里",
                        actionLabel = "浏览视频目录",
                        icon = Icons.Default.Movie,
                        modifier = Modifier
                            .padding(horizontal = 20.dp)
                            .then(
                                if (!hasPinned && !hasRootFallback) Modifier.focusRequester(firstFocusRequester)
                                else Modifier
                            )
                            .focusProperties { left = leftRailFocusRequester },
                        onAction = onNavigateToVideos
                    )
                } else {
                    LazyRow(
                        state = continueRowState,
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp)
                    ) {
                        itemsIndexed(
                            items = continueCards,
                            key = { _, rec -> "cw_${rec.mediaId}" }
                        ) { index, record ->
                            val itemKey = "cw_${record.mediaId}"
                            val nextUp = nextUpMap[record.mediaId]
                            val isNextUp = record.status == PersistedWatchStatus.COMPLETED && nextUp != null
                            val targetSong = if (isNextUp) nextUp!! else record.toMediaFileDto()
                            val artwork = artworkByMediaId[targetSong.id] ?: artworkByMediaId[record.mediaId]
                            val artworkPath = artwork?.preferredLandscapeArtwork()
                            val display = remember(record.mediaId, record.title, nextUp?.id, host.auth.activeServerUrl, artworkPath) {
                                TvVideoCardFormatter.formatWatchRecord(
                                    record = record,
                                    nextUpSong = if (isNextUp) nextUp else null,
                                    serverUrl = host.auth.activeServerUrl,
                                    preferredArtworkPath = artworkPath
                                )
                            }
                            val statusBadge = when {
                                isNextUp -> "▶ 下一集"
                                record.status == PersistedWatchStatus.COMPLETED -> "✓ 已看完"
                                record.positionMs > 0L -> "看到 ${TvVideoCardFormatter.formatDurationCompact(record.positionMs)}"
                                else -> "继续观看"
                            }

                            TvVideoPosterCard(
                                display = display,
                                watchStatusBadge = statusBadge,
                                isCompleted = record.status == PersistedWatchStatus.COMPLETED && !isNextUp,
                                progressFraction = if (isNextUp) 0f else record.progressFraction,
                                posterWidthDp = layout.continueCardWidthDp,
                                posterHeightDp = layout.continueCardHeightDp,
                                authToken = host.auth.tokenManager.token,
                                serverUrl = host.auth.activeServerUrl,
                                modifier = Modifier
                                    .tvFocusItem(continueRegistry, itemKey)
                                    .then(if (!hasHero && index == 0) Modifier.focusRequester(firstFocusRequester) else Modifier)
                                    .focusProperties {
                                        if (index == 0) left = leftRailFocusRequester
                                    },
                                onFocused = {
                                    continueRegistry.markFocused(itemKey)
                                    focusMemory.save(
                                        TvFocusSnapshot(
                                            routeKey = "home_continue",
                                            itemKey = itemKey,
                                            itemIndex = index,
                                            firstVisibleIndex = continueRowState.firstVisibleItemIndex,
                                            scrollOffset = continueRowState.firstVisibleItemScrollOffset
                                        )
                                    )
                                },
                                onMenuAction = { menuRecord = record },
                                onClick = {
                                    host.video.openVideo(
                                        song = targetSong,
                                        candidates = listOf(targetSong),
                                        playbackContext = record.toPlaybackContext(),
                                        startFromBeginning = isNextUp
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }

        // ==================== Shelf 2: 常用目录 / 视频根目录 ====================
        item(key = "shelf_directories") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = if (hasPinned) "常用目录" else "我的媒体目录",
                            style = typography.sectionTitle
                        )
                        Text(
                            text = if (hasPinned) "已固定 ${pinnedDirs.size} 个常用目录" else "视频扫描源直达",
                            style = typography.subtitle.copy(color = TvColors.TextMuted)
                        )
                    }
                    TvActionChip(
                        label = "全部目录 ›",
                        onClick = onNavigateToDirectories
                    )
                }

                when {
                    hasPinned -> {
                        LazyRow(
                            state = dirRowState,
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp)
                        ) {
                            itemsIndexed(
                                items = pinnedDirs,
                                key = { _, p -> "pin_${p.stableKey}" }
                            ) { index, pinned ->
                                TvFolderTileCard(
                                    title = pinned.displayName,
                                    subtitle = pinned.sourceName?.takeIf { it.isNotBlank() }
                                        ?: pinned.path.ifBlank { "扫描源根目录" },
                                    isPinned = true,
                                    tileWidthDp = layout.pinnedTileWidthDp,
                                    tileHeightDp = layout.pinnedTileHeightDp,
                                    modifier = Modifier
                                        .then(
                                            if (!hasContinue && index == 0) Modifier.focusRequester(firstFocusRequester)
                                            else Modifier
                                        )
                                        .focusProperties {
                                            if (index == 0) left = leftRailFocusRequester
                                        },
                                    onClick = {
                                        onOpenVideoDirectory(pinned.toDirectoryRef(), null)
                                    }
                                )
                            }
                        }
                    }
                    hasRootFallback -> {
                        LazyRow(
                            state = dirRowState,
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp)
                        ) {
                            itemsIndexed(
                                items = rootSources,
                                key = { _, node -> "src_${node.sourceId}_${node.path}" }
                            ) { index, node ->
                                TvFolderTileCard(
                                    title = node.name.ifBlank { "扫描源 #${node.sourceId ?: 0}" },
                                    subtitle = if (node.count > 0) "${node.count} 部视频" else "视频目录",
                                    icon = Icons.Default.Folder,
                                    tileWidthDp = layout.pinnedTileWidthDp,
                                    tileHeightDp = layout.pinnedTileHeightDp,
                                    modifier = Modifier
                                        .then(
                                            if (!hasContinue && index == 0) Modifier.focusRequester(firstFocusRequester)
                                            else Modifier
                                        )
                                        .focusProperties {
                                            if (index == 0) left = leftRailFocusRequester
                                        },
                                    onClick = {
                                        val ref = DirectoryRef(
                                            sourceId = node.sourceId,
                                            path = node.dbPath?.takeIf { it.isNotBlank() } ?: "",
                                            displayName = node.name,
                                            parentPath = null,
                                            sourceName = node.name
                                        )
                                        onOpenVideoDirectory(ref, null)
                                    }
                                )
                            }
                        }
                    }
                    else -> {
                        TvEmptyOrErrorCard(
                            title = "正在读取媒体目录...",
                            subtitle = "稍后将展示您的 NAS 视频扫描源与收藏固定目录",
                            actionLabel = "进入视频",
                            icon = Icons.Default.Folder,
                            modifier = Modifier
                                .padding(horizontal = 20.dp)
                                .focusProperties { left = leftRailFocusRequester },
                            onAction = onNavigateToVideos
                        )
                    }
                }
            }
        }

        // ==================== Shelf 3: 最近播放音乐 ====================
        item(key = "shelf_recent_music") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(text = "最近播放音乐", style = typography.sectionTitle)
                        if (recentMusic.isNotEmpty()) {
                            Text(
                                text = "按确认键起播完整历史队列",
                                style = typography.subtitle.copy(color = TvColors.TextMuted)
                            )
                        }
                    }
                    TvActionChip(
                        label = "全部音乐 ›",
                        onClick = onNavigateToMusic
                    )
                }

                if (recentMusic.isEmpty()) {
                    TvEmptyOrErrorCard(
                        title = "去音乐曲库听首歌",
                        subtitle = "播放过的无损专辑与单曲将展示在这里",
                        actionLabel = "打开音乐",
                        icon = Icons.Default.MusicNote,
                        modifier = Modifier
                            .padding(horizontal = 20.dp)
                            .focusProperties { left = leftRailFocusRequester },
                        onAction = onNavigateToMusic
                    )
                } else {
                    val historyDtos = remember(recentMusic) {
                        recentMusic.mapNotNull { it.mediaFile?.toMediaFileDto() }
                    }
                    LazyRow(
                        state = musicRowState,
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp)
                    ) {
                        itemsIndexed(
                            items = recentMusic.take(16),
                            key = { _, item -> "rm_${item.mediaFileId}" }
                        ) { index, item ->
                            val mf = item.mediaFile
                            val coverUrl = WebMusicNetwork.buildCoverUrl(host.auth.activeServerUrl, mf?.coverArt)
                            TvAlbumSquareCard(
                                title = mf?.title?.takeIf { it.isNotBlank() } ?: "未知曲目",
                                subtitle = mf?.artist?.takeIf { it.isNotBlank() } ?: "未知艺术家",
                                coverUrl = coverUrl,
                                cardSizeDp = layout.albumCardSizeDp,
                                modifier = Modifier.focusProperties {
                                    if (index == 0) left = leftRailFocusRequester
                                },
                                onClick = {
                                    host.audio.onPlayHistoryQueue(historyDtos, item.mediaFileId)
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    // 遥控器菜单键：继续观看上下文操作
    menuRecord?.let { rec ->
        val nextUp = nextUpMap[rec.mediaId]
        val isNextUp = rec.status == PersistedWatchStatus.COMPLETED && nextUp != null
        val targetSong = if (isNextUp) nextUp!! else rec.toMediaFileDto()
        TvContextMenuDialog(
            title = rec.title,
            subtitle = rec.contextDisplayName ?: rec.parentPath ?: "继续观看",
            actions = buildList {
                add(
                    TvMenuActionItem(
                        label = "从头开始播放",
                        description = "忽略当前观看断点，从 00:00 重新播放"
                    ) {
                        host.video.openVideo(
                            song = rec.toMediaFileDto(),
                            candidates = listOf(rec.toMediaFileDto()),
                            playbackContext = rec.toPlaybackContext(),
                            startFromBeginning = true
                        )
                    }
                )
                val targetDirPath = targetSong.parentPath?.takeIf { it.isNotBlank() }
                    ?: rec.contextPath?.takeIf { it.isNotBlank() }
                    ?: rec.parentPath
                if (!targetDirPath.isNullOrBlank() || targetSong.scanSourceId != null) {
                    add(
                        TvMenuActionItem(
                            label = "定位到所在目录",
                            description = "直达该集所在文件夹并聚焦到对应剧集"
                        ) {
                            val norm = DirectoryRef.normalizeDirPath(targetDirPath)
                            val ref = DirectoryRef(
                                sourceId = targetSong.scanSourceId ?: rec.scanSourceId,
                                path = norm,
                                displayName = DirectoryRef.leafNameOf(norm, rec.contextDisplayName ?: "目录"),
                                parentPath = norm.substringBeforeLast('/', "").ifEmpty { null }
                            )
                            onOpenVideoDirectory(ref, targetSong.id)
                        }
                    )
                }
                add(
                    TvMenuActionItem(
                        label = "移除此观看记录",
                        description = "仅清除本机继续观看进度，不删除 NAS 影片",
                        isDanger = true
                    ) {
                        videoVm.removeVideoWatchRecord(rec.mediaId)
                    }
                )
            },
            onDismiss = { menuRecord = null }
        )
    }
}

/**
 * 轻量级 Emby / Jellyfin 风格首页静态 Hero 推荐横幅：
 * - 严格遵守 32 位低内存电视（1.6GB RAM）约束：焦点切换 500ms 防抖后才解码 960px 限幅静态剧照；
 * - 不自动播放预告片，零额外解码器占用；提供「查看详情 / 切换精选 / 全部海报」入口。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvHomeHeroBanner(
    works: List<VideoWorkSummaryDto>,
    serverUrl: String,
    authToken: String?,
    primaryFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester,
    onOpenDetail: (Int) -> Unit,
    onOpenPosterWall: () -> Unit
) {
    val typography = TvTheme.typography
    val context = LocalContext.current
    val density = LocalDensity.current.density
    var selectedIdx by remember(works.size) { mutableIntStateOf(0) }
    val safeIdx = selectedIdx.coerceIn(0, works.lastIndex)
    val activeWork = works[safeIdx]
    var displayedWork by remember { mutableStateOf(activeWork) }

    // 500ms 焦点切换防抖，避免快速左右切换时连续解码多张高清横幅图
    LaunchedEffect(activeWork.id) {
        if (displayedWork.id == activeWork.id) return@LaunchedEffect
        delay(500L)
        displayedWork = activeWork
    }

    val backdropUrl = remember(serverUrl, displayedWork.backdropUrl) {
        VideoWorkFormatter.resolveFullArtworkUrl(serverUrl, displayedWork.backdropUrl)
    }
    val ratingText = remember(activeWork) { VideoWorkFormatter.preferredBadgeText(activeWork) }
    val metaLine = remember(activeWork) { VideoWorkFormatter.summarySubtitle(activeWork) }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = TvColors.Surface,
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .height(252.dp)
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Crossfade(
                targetState = backdropUrl,
                animationSpec = tween(durationMillis = 360),
                label = "heroBackdrop"
            ) { url ->
                if (!url.isNullOrBlank()) {
                    val bgPx = remember(density) {
                        TvCoverSizing.computeTargetPx(
                            widthDp = 960f,
                            heightDp = 320f,
                            density = density,
                            maxLongEdgePx = 960
                        )
                    }
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(url)
                            .apply {
                                if (!authToken.isNullOrBlank() && url.startsWith(serverUrl.trimEnd('/'), ignoreCase = true)) {
                                    addHeader("Authorization", "Bearer $authToken")
                                }
                            }
                            .size(bgPx.widthPx, bgPx.heightPx)
                            .crossfade(false)
                            .build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.linearGradient(
                                    listOf(Color(0xFF1D4433), TvColors.Background)
                                )
                            )
                    )
                }
            }

            // 左侧与底部暗色遮罩，保证高对比远距可读
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            0.0f to TvColors.Background.copy(alpha = 0.94f),
                            0.55f to TvColors.Background.copy(alpha = 0.68f),
                            1.0f to Color.Transparent
                        )
                    )
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color.Transparent,
                            0.72f to TvColors.Background.copy(alpha = 0.55f),
                            1.0f to TvColors.Background.copy(alpha = 0.88f)
                        )
                    )
            )

            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth(0.72f)
                    .padding(horizontal = 24.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = TvColors.AccentGreen.copy(alpha = 0.9f)
                    ) {
                        Text(
                            text = "精选推荐",
                            style = typography.badge.copy(color = Color.Black),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    if (!ratingText.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = Color.Black.copy(alpha = 0.65f),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f))
                        ) {
                            Text(
                                text = ratingText,
                                style = typography.badge.copy(color = Color(0xFFF5C518)),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                    Text(
                        text = metaLine,
                        style = typography.badge.copy(
                            color = TvColors.TextSecondary,
                            fontWeight = FontWeight.Normal
                        ),
                        maxLines = 1
                    )
                }

                Text(
                    text = activeWork.title.ifBlank { activeWork.originalTitle ?: "未命名作品" },
                    style = typography.pageTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                val heroSummary = activeWork.summary
                if (!heroSummary.isNullOrBlank()) {
                    Text(
                        text = heroSummary,
                        style = typography.subtitle.copy(color = TvColors.TextPrimary.copy(alpha = 0.85f)),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 4.dp)
                ) {
                    TvFocusButton(
                        text = "查看详情",
                        isPrimary = true,
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null,
                                tint = Color.Black
                            )
                        },
                        modifier = Modifier
                            .focusRequester(primaryFocusRequester)
                            .focusProperties { left = leftRailFocusRequester },
                        onClick = { onOpenDetail(activeWork.id) }
                    )
                    TvFocusButton(
                        text = "海报墙",
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = null,
                                tint = TvColors.TextPrimary
                            )
                        },
                        onClick = onOpenPosterWall
                    )
                    if (works.size > 1) {
                        TvActionChip(
                            label = "上一部",
                            icon = Icons.Default.ChevronLeft,
                            onClick = {
                                selectedIdx = (safeIdx - 1 + works.size) % works.size
                            }
                        )
                        TvActionChip(
                            label = "下一部",
                            icon = Icons.Default.ChevronRight,
                            onClick = {
                                selectedIdx = (safeIdx + 1) % works.size
                            }
                        )
                    }
                }
            }

            // 右下角页码指示点
            if (works.size > 1) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(horizontal = 22.dp, vertical = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    works.forEachIndexed { idx, _ ->
                        Box(
                            modifier = Modifier
                                .width(if (idx == safeIdx) 22.dp else 8.dp)
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(
                                    if (idx == safeIdx) TvColors.AccentGreen
                                    else Color.White.copy(alpha = 0.35f)
                                )
                        )
                    }
                }
            }
        }
    }
}
