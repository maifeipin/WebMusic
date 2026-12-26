package com.maifeipin.webmusic.tv.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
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
import com.maifeipin.webmusic.core.network.DirectoryNodeDto
import com.maifeipin.webmusic.core.network.HistoryItem
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.PinnedVideoDirectory
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.tv.ui.focus.TvFocusCard
import com.maifeipin.webmusic.tv.ui.focus.TvFocusMemory
import com.maifeipin.webmusic.tv.ui.focus.TvFocusSnapshot
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvCoverSizing
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.host.WebMusicHostState

/**
 * TV 首页（阶段 3.1E-1 首屏骨架与真机视觉验收基线，阶段 3.1E-2 将补齐跳目录与上下文操作）：
 * - 整体纵向滚动，优先完整展示前两排（继续观看 + 常用目录），绝不为了硬塞三排而缩小字体；
 * - 默认焦点优先级：上次记忆焦点 → 继续观看第 1 张卡片 → 常用目录第 1 项 → 左侧首页导航，支持开机一键续播；
 * - 封面按 TvCoverSizing 精确目标像素解码，适配 4K 电视内存控制。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvHomePreviewScreen(
    host: WebMusicHostState,
    focusMemory: TvFocusMemory,
    firstFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester,
    onNavigateToVideos: () -> Unit,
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

    // 进入首页按需加载继续观看本地快照、视频根目录（若无固定目录）及一页最近播放音乐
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

    val hasContinue = continueCards.isNotEmpty()
    val hasPinned = pinnedDirs.isNotEmpty()
    val hasRootFallback = !hasPinned && rootSources.isNotEmpty()

    // 默认焦点自动落在最高优先级卡片（继续观看首卡 > 常用目录首项 > 侧栏）
    LaunchedEffect(hasContinue, hasPinned, hasRootFallback, recentMusic.isNotEmpty()) {
        val requested = runCatching { firstFocusRequester.requestFocus() }.isSuccess
        if (!requested && !hasContinue && !hasPinned && !hasRootFallback && recentMusic.isEmpty()) {
            runCatching { leftRailFocusRequester.requestFocus() }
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
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(text = "继续观看", style = typography.sectionTitle)
                    if (continueCards.isNotEmpty()) {
                        Text(
                            text = "按确认键立即续播 · 共 ${continueCards.size} 部",
                            style = typography.subtitle.copy(color = TvColors.TextMuted)
                        )
                    }
                }

                if (continueCards.isEmpty()) {
                    TvHomeEmptyShelfHint(
                        title = "还没有观看记录",
                        subtitle = "按确认键前往视频目录选择动画、电影或演唱会，观看后将自动出现在这里",
                        modifier = Modifier
                            .padding(horizontal = 20.dp)
                            .then(
                                if (!hasPinned && !hasRootFallback) Modifier.focusRequester(firstFocusRequester)
                                else Modifier
                            )
                            .focusProperties { left = leftRailFocusRequester },
                        onClick = onNavigateToVideos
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
                            val nextUp = nextUpMap[record.mediaId]
                            val targetSong = if (record.status == PersistedWatchStatus.COMPLETED && nextUp != null) {
                                nextUp
                            } else {
                                record.toMediaFileDto()
                            }
                            TvContinueWatchingCard(
                                record = record,
                                nextUpTitle = nextUp?.title,
                                modifier = Modifier
                                    .then(if (index == 0) Modifier.focusRequester(firstFocusRequester) else Modifier)
                                    .focusProperties {
                                        if (index == 0) left = leftRailFocusRequester
                                    },
                                onFocused = {
                                    focusMemory.save(
                                        TvFocusSnapshot(
                                            routeKey = "home_continue",
                                            itemKey = "cw_${record.mediaId}",
                                            itemIndex = index,
                                            firstVisibleIndex = continueRowState.firstVisibleItemIndex,
                                            scrollOffset = continueRowState.firstVisibleItemScrollOffset
                                        )
                                    )
                                },
                                onClick = {
                                    host.video.openVideo(
                                        song = targetSong,
                                        candidates = listOf(targetSong),
                                        playbackContext = record.toPlaybackContext(),
                                        startFromBeginning = (record.status == PersistedWatchStatus.COMPLETED && nextUp != null)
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
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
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
                                TvPinnedDirectoryTile(
                                    pinned = pinned,
                                    modifier = Modifier
                                        .then(
                                            if (!hasContinue && index == 0) Modifier.focusRequester(firstFocusRequester)
                                            else Modifier
                                        )
                                        .focusProperties {
                                            if (index == 0) left = leftRailFocusRequester
                                        },
                                    onClick = onNavigateToVideos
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
                                TvSourceDirectoryTile(
                                    node = node,
                                    modifier = Modifier
                                        .then(
                                            if (!hasContinue && index == 0) Modifier.focusRequester(firstFocusRequester)
                                            else Modifier
                                        )
                                        .focusProperties {
                                            if (index == 0) left = leftRailFocusRequester
                                        },
                                    onClick = onNavigateToVideos
                                )
                            }
                        }
                    }
                    else -> {
                        TvHomeEmptyShelfHint(
                            title = "正在读取媒体目录...",
                            subtitle = "稍后将展示您的 NAS 视频扫描源与收藏固定目录",
                            modifier = Modifier
                                .padding(horizontal = 20.dp)
                                .focusProperties { left = leftRailFocusRequester },
                            onClick = onNavigateToVideos
                        )
                    }
                }
            }
        }

        // ==================== Shelf 3: 最近播放音乐（纵向滚入，绝不挤压首屏字号） ====================
        item(key = "shelf_recent_music") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(text = "最近播放音乐", style = typography.sectionTitle)
                    if (recentMusic.isNotEmpty()) {
                        Text(
                            text = "按确认键立即起播完整历史队列",
                            style = typography.subtitle.copy(color = TvColors.TextMuted)
                        )
                    }
                }

                if (recentMusic.isEmpty()) {
                    TvHomeEmptyShelfHint(
                        title = "去音乐曲库听首歌",
                        subtitle = "播放过的无损专辑与单曲将展示在这里",
                        modifier = Modifier
                            .padding(horizontal = 20.dp)
                            .focusProperties { left = leftRailFocusRequester },
                        onClick = onNavigateToMusic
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
                            TvRecentMusicAlbumCard(
                                item = item,
                                serverUrl = host.auth.activeServerUrl,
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
}

@Composable
private fun TvContinueWatchingCard(
    record: VideoWatchRecord,
    nextUpTitle: String?,
    modifier: Modifier = Modifier,
    onFocused: () -> Unit,
    onClick: () -> Unit
) {
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val isNextUp = record.status == PersistedWatchStatus.COMPLETED && nextUpTitle != null
    val progress = if (record.durationMs > 0L) {
        (record.positionMs.toFloat() / record.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    val badgeLabel = when {
        isNextUp -> "▶ 下一集"
        record.status == PersistedWatchStatus.COMPLETED -> "✓ 已看完"
        record.positionMs > 0L -> "看到 ${formatShortDuration(record.positionMs)}"
        else -> "继续观看"
    }

    TvFocusCard(
        onClick = onClick,
        onFocused = onFocused,
        modifier = modifier.width(layout.continueCardWidthDp.dp)
    ) { isFocused ->
        Column(modifier = Modifier.fillMaxWidth()) {
            // 16:9 封面槽位
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(layout.continueCardHeightDp.dp)
                    .background(
                        Brush.linearGradient(
                            listOf(
                                if (isFocused) Color(0xFF1F4732) else Color(0xFF192B22),
                                Color(0xFF0E1612)
                            )
                        )
                    )
            ) {
                Icon(
                    imageVector = if (isFocused) Icons.Default.PlayArrow else Icons.Default.Movie,
                    contentDescription = null,
                    tint = if (isFocused) TvColors.AccentGreen else TvColors.TextSecondary.copy(alpha = 0.55f),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(if (isFocused) 52.dp else 40.dp)
                )

                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp),
                    shape = RoundedCornerShape(6.dp),
                    color = Color.Black.copy(alpha = 0.76f)
                ) {
                    Text(
                        text = badgeLabel,
                        style = typography.badge.copy(
                            color = if (isNextUp || record.status == PersistedWatchStatus.COMPLETED) {
                                TvColors.AccentGreen
                            } else {
                                TvColors.TextPrimary
                            }
                        ),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                // 底部 5dp 醒目播放进度条
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(5.dp)
                        .background(Color.White.copy(alpha = 0.18f))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(if (isNextUp) 1f else progress)
                            .height(5.dp)
                            .background(TvColors.AccentGreen)
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = (if (isNextUp) nextUpTitle else record.title)?.ifBlank { null } ?: "未命名视频",
                    style = typography.cardTitle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val subLabel = record.contextDisplayName?.takeIf { it.isNotBlank() }
                    ?: record.parentPath?.trim('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                    ?: record.artist?.takeIf { it.isNotBlank() }
                    ?: "视频库"
                Text(
                    text = subLabel,
                    style = typography.subtitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun TvPinnedDirectoryTile(
    pinned: PinnedVideoDirectory,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    TvFocusCard(
        onClick = onClick,
        modifier = modifier
            .width(layout.pinnedTileWidthDp.dp)
            .height(layout.pinnedTileHeightDp.dp)
    ) { _ ->
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(TvColors.AccentGreenSoft),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Star,
                    contentDescription = null,
                    tint = TvColors.WarningAmber,
                    modifier = Modifier.size(26.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = pinned.displayName,
                    style = typography.cardTitle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "常用目录",
                    style = typography.badge.copy(color = TvColors.AccentGreen),
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun TvSourceDirectoryTile(
    node: DirectoryNodeDto,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    TvFocusCard(
        onClick = onClick,
        modifier = modifier
            .width(layout.pinnedTileWidthDp.dp)
            .height(layout.pinnedTileHeightDp.dp)
    ) { _ ->
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(TvColors.AccentGreenSoft),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Folder,
                    contentDescription = null,
                    tint = TvColors.AccentGreen,
                    modifier = Modifier.size(26.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = node.name.ifBlank { "媒体库" },
                    style = typography.cardTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${node.count} 部视频",
                    style = typography.subtitle,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun TvRecentMusicAlbumCard(
    item: HistoryItem,
    serverUrl: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val media = item.mediaFile ?: return
    val coverUrl = remember(serverUrl, media.coverArt) {
        WebMusicNetwork.buildCoverUrl(serverUrl, media.coverArt)
    }
    val pxSize = remember(layout.albumCardSizeDp, density) {
        TvCoverSizing.computeTargetPx(
            widthDp = layout.albumCardSizeDp,
            heightDp = layout.albumCardSizeDp,
            density = density,
            maxLongEdgePx = 400
        )
    }

    TvFocusCard(
        onClick = onClick,
        modifier = modifier.width(layout.albumCardSizeDp.dp)
    ) { _ ->
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(layout.albumCardSizeDp.dp)
                    .background(TvColors.SurfaceElevated),
                contentAlignment = Alignment.Center
            ) {
                if (coverUrl != null) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(coverUrl)
                            .size(pxSize.widthPx, pxSize.heightPx)
                            .crossfade(true)
                            .build(),
                        contentDescription = media.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.MusicNote,
                        contentDescription = null,
                        tint = TvColors.TextMuted,
                        modifier = Modifier.size(48.dp)
                    )
                }
            }
            Column(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = media.title?.ifBlank { null } ?: "未知曲目",
                    style = typography.cardTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = media.artist?.ifBlank { null } ?: media.album?.ifBlank { null } ?: "未知歌手",
                    style = typography.subtitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun TvHomeEmptyShelfHint(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val typography = TvTheme.typography
    TvFocusCard(
        onClick = onClick,
        modifier = modifier.fillMaxWidth()
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(text = title, style = typography.cardTitle)
            Text(text = subtitle, style = typography.subtitle)
        }
    }
}

private fun formatShortDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
