package com.maifeipin.webmusic.tv.ui.music

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.maifeipin.webmusic.core.lyrics.LyricLine
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.PlaybackMode
import com.maifeipin.webmusic.service.PlaybackService
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvVideoCardFormatter
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.focus.TvFocusListRow
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvCoverSizing
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.host.WebMusicHostState

/**
 * TV 全屏大字同步歌词与音频播控页（阶段 3.1E-2）：
 * - 全屏覆盖隐藏左侧导航栏，系统返回键平滑关闭并交回原页面焦点；
 * - 左侧：大尺寸高清封面 + 曲目/歌手/音质徽标 + 局部读取高频进度条（零整页重组）+ 遥控器大按钮播控；
 * - 右侧：三档字号全适配的大字自动居中同步 LRC 歌词，支持一键切换「当前播放队列」切歌/删歌。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TvFullMusicPlayerScreen(
    host: WebMusicHostState,
    onDismiss: () -> Unit
) {
    BackHandler { onDismiss() }

    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val context = LocalContext.current
    val density = LocalDensity.current.density

    val currentSong = remember(
        host.audio.currentMediaItem,
        host.library.mediaList.size,
        host.library.historyState.items.size
    ) {
        host.library.resolveRichSong(host.audio.currentMediaItem)
    }
    val coverUrl = WebMusicNetwork.buildCoverUrl(host.auth.activeServerUrl, currentSong?.coverArt)
    val isPlaying = host.audio.isPlaying
    val mode = host.audio.playbackMode
    val lyrics = host.audio.lyrics
    val queueItems = host.audio.queueItems
    val queueWindow by PlaybackService.queueWindowState.collectAsState()
    val songId = currentSong?.id ?: 0
    val isFav = songId > 0 && host.library.favoriteSongIds.contains(songId)

    var showQueuePane by remember { mutableStateOf(false) }
    val playPauseFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { playPauseFocus.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0xFF0E1B14), TvColors.Background, Color(0xFF0A0D0C))
                )
            )
            .padding(
                horizontal = (layout.overscanHorizontalDp + 12f).dp,
                vertical = (layout.overscanVerticalDp + 8f).dp
            )
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 顶栏：返回 + 队列总量信息 + 歌词/队列切换
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TvActionChip(
                    label = "返回",
                    icon = Icons.AutoMirrored.Filled.ArrowBack,
                    onClick = onDismiss
                )

                val queueCountLabel = if (queueWindow.isActive && queueWindow.totalCount > 0) {
                    "当前播放队列 · 共 ${queueWindow.totalCount} 首"
                } else {
                    "当前播放队列 · ${queueItems.size} 首"
                }
                Text(
                    text = queueCountLabel,
                    style = typography.subtitle.copy(color = TvColors.TextSecondary)
                )

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvActionChip(
                        label = "大字歌词",
                        selected = !showQueuePane,
                        icon = Icons.Default.Lyrics,
                        onClick = { showQueuePane = false }
                    )
                    TvActionChip(
                        label = "播放队列 (${queueItems.size})",
                        selected = showQueuePane,
                        icon = Icons.AutoMirrored.Filled.QueueMusic,
                        onClick = { showQueuePane = true }
                    )
                }
            }

            // 主体双栏：左 44% 封面与播控，右 56% 同步歌词 / 播放队列
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(28.dp)
            ) {
                // 左侧封面 + 曲目信息 + 进度 + 播控按钮
                Column(
                    modifier = Modifier
                        .weight(0.44f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    val coverSizeDp = (layout.screenHeightDp * 0.36f).coerceIn(180f, 300f)
                    val targetPx = remember(coverSizeDp, density) {
                        TvCoverSizing.computeTargetPx(coverSizeDp, coverSizeDp, density, maxLongEdgePx = 720)
                    }
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = TvColors.SurfaceElevated,
                        border = BorderStroke(2.dp, TvColors.SubtleBorder),
                        shadowElevation = 14.dp,
                        modifier = Modifier.size(coverSizeDp.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (!coverUrl.isNullOrBlank()) {
                                AsyncImage(
                                    model = ImageRequest.Builder(context)
                                        .data(coverUrl)
                                        .size(targetPx.widthPx, targetPx.heightPx)
                                        .crossfade(false)
                                        .build(),
                                    contentDescription = currentSong?.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.MusicNote,
                                    contentDescription = null,
                                    tint = TvColors.AccentGreen,
                                    modifier = Modifier.size(72.dp)
                                )
                            }
                        }
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = currentSong?.title?.takeIf { it.isNotBlank() } ?: "未在播放",
                            style = typography.playerTitle,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                        val metaLine = listOfNotNull(
                            currentSong?.artist?.takeIf { it.isNotBlank() },
                            currentSong?.album?.takeIf { it.isNotBlank() }
                        ).joinToString(" · ").ifEmpty { "WebMusic 无损音频" }
                        Text(
                            text = metaLine,
                            style = typography.subtitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                        currentSong?.formatDetailedQuality()?.let { q ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = TvColors.AccentGreenSoft,
                                border = BorderStroke(1.dp, TvColors.AccentGreen.copy(alpha = 0.6f))
                            ) {
                                Text(
                                    text = q,
                                    style = typography.badge.copy(color = TvColors.AccentGreen),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }

                    // 局部进度槽（300ms 刷新只重组这一小块）
                    TvMusicProgressSlot(host = host)

                    // 主播控按钮行
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TvFocusButton(
                                text = "上一曲",
                                leadingIcon = {
                                    Icon(Icons.Default.SkipPrevious, null, tint = TvColors.TextPrimary, modifier = Modifier.size(22.dp))
                                },
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                onClick = host.audio.onPreviousClick
                            )
                            TvFocusButton(
                                text = if (isPlaying) "暂停" else "播放",
                                isPrimary = true,
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        tint = Color.Black,
                                        modifier = Modifier.size(24.dp)
                                    )
                                },
                                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
                                modifier = Modifier.focusRequester(playPauseFocus),
                                onClick = host.audio.onPlayPauseClick
                            )
                            TvFocusButton(
                                text = "下一曲",
                                leadingIcon = {
                                    Icon(Icons.Default.SkipNext, null, tint = TvColors.TextPrimary, modifier = Modifier.size(22.dp))
                                },
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                onClick = host.audio.onNextClick
                            )
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            TvActionChip(
                                label = "-15秒",
                                icon = Icons.Default.FastRewind,
                                enabled = host.audio.seekEnabledState.value,
                                onClick = {
                                    val target = (host.audio.currentPosMsState.value - 15_000L).coerceAtLeast(0L)
                                    host.audio.onSeekTo(target)
                                }
                            )
                            TvActionChip(
                                label = "+15秒",
                                icon = Icons.Default.FastForward,
                                enabled = host.audio.seekEnabledState.value,
                                onClick = {
                                    val dur = host.audio.durationMsState.value
                                    val target = (host.audio.currentPosMsState.value + 15_000L).coerceAtMost(dur)
                                    host.audio.onSeekTo(target)
                                }
                            )
                            val (modeLabel, modeIcon) = when (mode) {
                                PlaybackMode.SEQUENCE -> "列表循环" to Icons.Default.Repeat
                                PlaybackMode.REPEAT_ONE -> "单曲循环" to Icons.Default.RepeatOne
                                PlaybackMode.SHUFFLE -> "随机播放" to Icons.Default.Shuffle
                            }
                            TvActionChip(
                                label = modeLabel,
                                icon = modeIcon,
                                onClick = host.audio.onToggleMode
                            )
                            if (songId > 0) {
                                TvActionChip(
                                    label = if (isFav) "已收藏" else "收藏",
                                    selected = isFav,
                                    icon = if (isFav) Icons.Default.Star else Icons.Default.StarBorder,
                                    onClick = { host.library.toggleFavorite(songId) }
                                )
                            }
                        }
                    }
                }

                // 右侧：大字同步歌词 或 播放队列
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = TvColors.Surface.copy(alpha = 0.85f),
                    border = BorderStroke(1.dp, TvColors.SubtleBorder),
                    modifier = Modifier
                        .weight(0.56f)
                        .fillMaxHeight()
                ) {
                    if (!showQueuePane) {
                        TvSyncedLyricsPane(
                            lyrics = lyrics,
                            currentPosMsProvider = { host.audio.currentPosMsState.value }
                        )
                    } else {
                        TvAudioQueuePane(host = host)
                    }
                }
            }
        }
    }
}

@Composable
private fun TvMusicProgressSlot(host: WebMusicHostState) {
    val typography = TvTheme.typography
    val progress = host.audio.progressState.value.let { if (it.isNaN()) 0f else it.coerceIn(0f, 1f) }
    val posMs = host.audio.currentPosMsState.value
    val durMs = host.audio.durationMsState.value

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp)),
            color = TvColors.AccentGreen,
            trackColor = Color.White.copy(alpha = 0.16f)
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = TvVideoCardFormatter.formatDurationCompact(posMs),
                style = typography.playerTime
            )
            Text(
                text = TvVideoCardFormatter.formatDurationCompact(durMs),
                style = typography.playerTime.copy(color = TvColors.TextSecondary)
            )
        }
    }
}

@Composable
private fun TvSyncedLyricsPane(
    lyrics: List<LyricLine>,
    currentPosMsProvider: () -> Long
) {
    val typography = TvTheme.typography
    if (lyrics.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Lyrics,
                    contentDescription = null,
                    tint = TvColors.TextMuted,
                    modifier = Modifier.size(48.dp)
                )
                Text(text = "暂无同步歌词", style = typography.sectionTitle)
                Text(
                    text = "可在手机端或 Web 端匹配网易云歌词 / AI 生成歌词",
                    style = typography.subtitle,
                    textAlign = TextAlign.Center
                )
            }
        }
        return
    }

    val activeIndex by remember(lyrics) {
        derivedStateOf {
            val pos = currentPosMsProvider()
            var idx = -1
            for (i in lyrics.indices) {
                if (lyrics[i].timeMs <= pos + 200L) idx = i else break
            }
            idx
        }
    }
    val listState = rememberLazyListState()

    LaunchedEffect(activeIndex, lyrics.size) {
        if (activeIndex in lyrics.indices) {
            val scrollTarget = (activeIndex - 2).coerceAtLeast(0)
            runCatching { listState.animateScrollToItem(scrollTarget) }
        }
    }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(horizontal = 28.dp, vertical = 48.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        itemsIndexed(lyrics, key = { idx, line -> "lrc_${idx}_${line.timeMs}" }) { idx, line ->
            val isCurrent = idx == activeIndex
            Text(
                text = line.text,
                style = if (isCurrent) {
                    typography.pageTitle.copy(color = TvColors.AccentGreen, fontWeight = FontWeight.ExtraBold)
                } else {
                    typography.sectionTitle.copy(
                        color = if (idx < activeIndex) TvColors.TextMuted else TvColors.TextSecondary,
                        fontWeight = FontWeight.Medium
                    )
                },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun TvAudioQueuePane(host: WebMusicHostState) {
    val typography = TvTheme.typography
    val items = host.audio.queueItems
    val listState = rememberLazyListState()

    LaunchedEffect(items.size) {
        val currentIdx = items.indexOfFirst { it.isCurrent }
        if (currentIdx > 0) {
            runCatching { listState.scrollToItem((currentIdx - 2).coerceAtLeast(0)) }
        }
    }

    if (items.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(text = "当前播放队列为空", style = typography.sectionTitle)
        }
        return
    }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        itemsIndexed(items, key = { idx, q -> "q_${idx}_${q.mediaId}" }) { idx, item ->
            TvFocusListRow(
                selected = item.isCurrent,
                onClick = { host.audio.onPlayQueueIndex(idx) },
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
            ) { _ ->
                if (item.isCurrent) {
                    Icon(
                        imageVector = Icons.Default.GraphicEq,
                        contentDescription = null,
                        tint = TvColors.AccentGreen,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                } else {
                    Text(
                        text = "${idx + 1}",
                        style = typography.subtitle.copy(color = TvColors.TextMuted),
                        modifier = Modifier.width(36.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        style = typography.cardTitle.copy(
                            color = if (item.isCurrent) TvColors.AccentGreen else TvColors.TextPrimary
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = item.artist,
                        style = typography.subtitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
