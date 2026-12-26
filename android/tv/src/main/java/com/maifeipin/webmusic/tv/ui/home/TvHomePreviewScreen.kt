package com.maifeipin.webmusic.tv.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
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
import androidx.compose.ui.unit.dp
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
import com.maifeipin.webmusic.tv.ui.focus.TvFocusMemory
import com.maifeipin.webmusic.tv.ui.focus.TvFocusSnapshot
import com.maifeipin.webmusic.tv.ui.focus.TvRestoreListFocusEffect
import com.maifeipin.webmusic.tv.ui.focus.rememberTvItemFocusRegistry
import com.maifeipin.webmusic.tv.ui.focus.tvFocusItem
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.host.WebMusicHostState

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
    onOpenVideoDirectory: (DirectoryRef, Int?) -> Unit = { _, _ -> onNavigateToVideos() },
    onNavigateToDirectories: () -> Unit = onNavigateToVideos,
    onNavigateToMusic: () -> Unit
) {
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val videoVm = host.library.videoViewModel

    val continueCards = videoVm.continueWatchingCards
    val nextUpMap = videoVm.continueWatchingNextUp
    val pinnedDirs = videoVm.pinnedDirectories
    val rootSources = videoVm.rootSources
    val recentMusic = host.library.historyState.items.filter { it.mediaFile != null }

    var menuRecord by remember { mutableStateOf<VideoWatchRecord?>(null) }

    LaunchedEffect(host.auth.isAuthenticated, host.auth.activeServerUrl) {
        if (host.auth.isAuthenticated) {
            videoVm.refreshLocalStores(resolveNextUp = true)
            if (videoVm.rootSources.isEmpty() && !videoVm.isRootLoading) {
                videoVm.loadRootSources()
            }
            host.library.loadHistoryList(forceRefresh = false)
        }
    }

    val continueRowState = rememberLazyListState()
    val dirRowState = rememberLazyListState()
    val musicRowState = rememberLazyListState()
    val continueRegistry = rememberTvItemFocusRegistry()

    val hasContinue = continueCards.isNotEmpty()
    val hasPinned = pinnedDirs.isNotEmpty()
    val hasRootFallback = !hasPinned && rootSources.isNotEmpty()
    val continueKeys = remember(continueCards) { continueCards.map { "cw_${it.mediaId}" } }

    // 播放器退出或切回首页时恢复继续观看焦点
    TvRestoreListFocusEffect(
        restoreToken = focusRestoreToken,
        listState = continueRowState,
        itemKeys = continueKeys,
        snapshot = focusMemory.get("home_continue"),
        registry = continueRegistry,
        fallbackRequester = firstFocusRequester,
        enabled = hasContinue && host.video.activeSong == null
    )

    LaunchedEffect(hasContinue, hasPinned, hasRootFallback, recentMusic.isNotEmpty()) {
        if (!hasContinue) {
            val requested = runCatching { firstFocusRequester.requestFocus() }.isSuccess
            if (!requested && !hasPinned && !hasRootFallback && recentMusic.isEmpty()) {
                runCatching { leftRailFocusRequester.requestFocus() }
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = 8.dp,
            bottom = (layout.overscanVerticalDp + 24f).dp
        ),
        verticalArrangement = Arrangement.spacedBy(layout.shelfSpacingDp.dp)
    ) {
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
                            val display = remember(record.mediaId, record.title, nextUp?.id, host.auth.activeServerUrl) {
                                TvVideoCardFormatter.formatWatchRecord(
                                    record = record,
                                    nextUpSong = if (isNextUp) nextUp else null,
                                    serverUrl = host.auth.activeServerUrl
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
                                modifier = Modifier
                                    .tvFocusItem(continueRegistry, itemKey)
                                    .then(if (index == 0) Modifier.focusRequester(firstFocusRequester) else Modifier)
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
