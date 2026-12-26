package com.maifeipin.webmusic.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.maifeipin.webmusic.core.lyrics.LyricLine
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.player.PlaybackMode
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.GreenPrimary
import kotlinx.coroutines.isActive

data class PlaybackQueueItem(
    val index: Int,
    val mediaId: String,
    val title: String,
    val artist: String,
    val isCurrent: Boolean
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FullPlayerSheet(
    currentSong: MediaFileDto?,
    coverUrl: String? = null,
    isPlaying: Boolean,
    progressState: State<Float>,
    durationMsState: State<Long>,
    currentPosMsState: State<Long>,
    seekEnabledState: State<Boolean>,
    playbackMode: PlaybackMode,
    lyrics: List<LyricLine>,
    queueItems: List<PlaybackQueueItem> = emptyList(),
    isFavorite: Boolean = false,
    onToggleFavorite: () -> Unit = {},
    onAddToPlaylist: () -> Unit = {},
    onPlayPauseClick: () -> Unit,
    onPreviousClick: () -> Unit,
    onNextClick: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onToggleMode: () -> Unit,
    onPlayQueueIndex: (Int) -> Unit = {},
    onRemoveQueueIndex: (Int) -> Unit = {},
    onManageLyrics: () -> Unit = {},
    onDismiss: () -> Unit
) {
    if (currentSong == null) return

    var showLyrics by remember { mutableStateOf(false) }
    var showEqualizerDialog by remember { mutableStateOf(false) }
    var showQueueSheet by remember { mutableStateOf(false) }
    var showInfoDialog by remember { mutableStateOf(false) }

    val rotation = remember { Animatable(0f) }
    LaunchedEffect(isPlaying) {
        if (isPlaying) {
            while (isActive) {
                val current = rotation.value % 360f
                rotation.snapTo(current)
                rotation.animateTo(
                    targetValue = current + 360f,
                    animationSpec = tween(durationMillis = 15000, easing = LinearEasing)
                )
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = DarkBackground,
        dragHandle = {
            BottomSheetDefaults.DragHandle(color = Color.Gray)
        },
        modifier = Modifier.fillMaxHeight(0.95f)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // 顶部收起、均衡器与副标题
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = "收起", tint = Color.White)
                }
                Text(
                    text = if (showLyrics) "歌词模式" else "播放中",
                    style = MaterialTheme.typography.titleSmall,
                    color = Color.Gray
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onManageLyrics) {
                        Icon(
                            imageVector = Icons.Default.Lyrics,
                            contentDescription = "歌词管理（网易云匹配 / AI 生成）",
                            tint = if (lyrics.isEmpty()) GreenPrimary else Color.White
                        )
                    }
                    IconButton(onClick = { showEqualizerDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.GraphicEq,
                            contentDescription = "音频均衡器",
                            tint = Color.White
                        )
                    }
                    IconButton(onClick = { showLyrics = !showLyrics }) {
                        Icon(
                            imageVector = if (showLyrics) Icons.Default.MusicNote else Icons.Default.FormatQuote,
                            contentDescription = "切换歌词/唱片",
                            tint = if (showLyrics) GreenPrimary else Color.White
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // 中间核心：唱片转盘 或 歌词
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                if (showLyrics) {
                    LyricsSyncContainer(
                        lyrics = lyrics,
                        currentPosMsState = currentPosMsState,
                        onSeekTo = onSeekTo,
                        onRequestLyrics = onManageLyrics
                    )
                } else {
                    // 黑胶大黑胶唱盘
                    Box(
                        modifier = Modifier
                            .size(280.dp)
                            .shadow(16.dp, CircleShape)
                            .clip(CircleShape)
                            .background(
                                Brush.radialGradient(
                                    colors = listOf(Color(0xFF222222), Color(0xFF111111), Color.Black)
                                )
                            )
                            .rotate(rotation.value)
                            .clickable { showLyrics = true },
                        contentAlignment = Alignment.Center
                    ) {
                        // 唱片纹理与中心封面/中心轴
                        if (!coverUrl.isNullOrBlank()) {
                            Box(
                                modifier = Modifier
                                    .size(180.dp)
                                    .clip(CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                AsyncImage(
                                    model = coverUrl,
                                    contentDescription = "专辑封面",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                                Box(
                                    modifier = Modifier
                                        .size(24.dp)
                                        .clip(CircleShape)
                                        .background(DarkBackground)
                                )
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(90.dp)
                                    .clip(CircleShape)
                                    .background(GreenPrimary),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(24.dp)
                                        .clip(CircleShape)
                                        .background(DarkBackground)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            if (showLyrics) {
                // 歌词模式：底部收成一条迷你控制条，把纵向空间整块让给歌词。
                // 之前歌词区和「歌曲信息 + 进度条 + 控制键」共存，当前歌词行会被挤到
                // 底部并与控件重叠；点这条迷你条即可展开回完整播放器。
                CompactPlayerBar(
                    title = currentSong.title ?: "未知曲目",
                    artist = currentSong.artist ?: "未知艺术家",
                    isPlaying = isPlaying,
                    progressProvider = { progressState.value },
                    onPlayPauseClick = onPlayPauseClick,
                    onNextClick = onNextClick,
                    onExpand = { showLyrics = false }
                )
            } else {
                // 歌曲信息与操作栏 (收藏 & 加入歌单)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = currentSong.title ?: "未知曲目",
                            fontWeight = FontWeight.Bold,
                            fontSize = 20.sp,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "${currentSong.artist ?: "未知艺术家"} • ${currentSong.album ?: "未知专辑"}",
                                fontSize = 13.sp,
                                color = Color.LightGray,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            val qualityBadge = currentSong.shortQualityBadge()
                            val lossless = currentSong.isLosslessQuality()
                            Surface(
                                color = if (qualityBadge != null && lossless) GreenPrimary.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.12f),
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier.clickable { showInfoDialog = true }
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Info,
                                        contentDescription = "音频信息",
                                        tint = if (qualityBadge != null && lossless) GreenPrimary else Color.LightGray,
                                        modifier = Modifier.size(11.dp)
                                    )
                                    Text(
                                        text = qualityBadge ?: "详情",
                                        color = if (qualityBadge != null && lossless) GreenPrimary else Color.LightGray,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onToggleFavorite) {
                            Icon(
                                imageVector = if (isFavorite) Icons.Filled.Favorite else Icons.Default.FavoriteBorder,
                                contentDescription = if (isFavorite) "取消收藏" else "加入收藏",
                                tint = if (isFavorite) Color(0xFFE91E63) else Color.LightGray,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                        IconButton(onClick = onAddToPlaylist) {
                            Icon(
                                imageVector = Icons.Default.PlaylistAdd,
                                contentDescription = "添加到歌单",
                                tint = Color.LightGray,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))

                // 进度条与时间（局部读取进度状态，拖动时仅更新预览时间，松手后再真正 Seek）
                PlayerSeekSection(
                    songId = currentSong.id,
                    progressState = progressState,
                    durationMsState = durationMsState,
                    currentPosMsState = currentPosMsState,
                    seekEnabledState = seekEnabledState,
                    onSeekTo = onSeekTo
                )

                Spacer(modifier = Modifier.height(16.dp))

                // 控制按钮行 (循环模式 / 上一曲 / 播放暂停 / 下一曲 / 歌单)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 循环模式切换
                    IconButton(onClick = onToggleMode) {
                        Icon(
                            imageVector = when (playbackMode) {
                                PlaybackMode.SEQUENCE -> Icons.Default.Repeat
                                PlaybackMode.REPEAT_ONE -> Icons.Default.RepeatOne
                                PlaybackMode.SHUFFLE -> Icons.Default.Shuffle
                            },
                            contentDescription = "播放模式",
                            tint = if (playbackMode != PlaybackMode.SEQUENCE) GreenPrimary else Color.White
                        )
                    }

                    // 上一曲
                    IconButton(onClick = onPreviousClick) {
                        Icon(
                            imageVector = Icons.Default.SkipPrevious,
                            contentDescription = "上一首",
                            tint = Color.White,
                            modifier = Modifier.size(36.dp)
                        )
                    }

                    // 大号主播放暂停按钮
                    FloatingActionButton(
                        onClick = onPlayPauseClick,
                        containerColor = GreenPrimary,
                        shape = CircleShape,
                        modifier = Modifier.size(68.dp)
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = "播放/暂停",
                            tint = Color.Black,
                            modifier = Modifier.size(36.dp)
                        )
                    }

                    // 下一曲
                    IconButton(onClick = onNextClick) {
                        Icon(
                            imageVector = Icons.Default.SkipNext,
                            contentDescription = "下一首",
                            tint = Color.White,
                            modifier = Modifier.size(36.dp)
                        )
                    }

                    // 当前播放队列
                    IconButton(onClick = { showQueueSheet = true }) {
                        Icon(
                            imageVector = Icons.Default.QueueMusic,
                            contentDescription = "播放队列",
                            tint = Color.White
                        )
                    }
                }
            }
        }
    }

    if (showEqualizerDialog) {
        com.maifeipin.webmusic.ui.EqualizerDialog(
            onDismiss = { showEqualizerDialog = false }
        )
    }

    if (showQueueSheet) {
        PlaybackQueueSheet(
            queueItems = queueItems,
            onPlayIndex = { index ->
                onPlayQueueIndex(index)
            },
            onRemoveIndex = onRemoveQueueIndex,
            onDismiss = { showQueueSheet = false }
        )
    }

    if (showInfoDialog) {
        AudioInfoDialog(
            song = currentSong,
            onDismiss = { showInfoDialog = false }
        )
    }
}

@Composable
private fun AudioInfoDialog(
    song: MediaFileDto,
    onDismiss: () -> Unit
) {
    val sizeText = song.sizeBytes?.takeIf { it > 0L }?.let { bytes ->
        when {
            bytes >= 1024L * 1024L * 1024L -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
            else -> "%.0f KB".format(bytes / 1024.0)
        }
    }
    val extText = song.extensionLower().takeIf { it.isNotEmpty() }?.uppercase()
    val qualityDetail = song.formatDetailedQuality()

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF1A1A1A),
        titleContentColor = Color.White,
        textContentColor = Color.LightGray,
        title = {
            Text(
                text = "音频信息",
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AudioInfoRow("标题", song.title ?: "未知曲目")
                AudioInfoRow("艺术家", song.artist ?: "未知艺术家")
                AudioInfoRow("专辑", song.album ?: "未知专辑")
                if (!qualityDetail.isNullOrBlank()) {
                    AudioInfoRow("音质参数", qualityDetail, highlight = song.isLosslessQuality())
                }
                if (extText != null) {
                    AudioInfoRow("封装格式", extText)
                }
                song.genre?.takeIf { it.isNotBlank() && it != "Unknown Genre" }?.let {
                    AudioInfoRow("流派 / 标签", it)
                }
                song.year?.takeIf { it > 0 }?.let {
                    AudioInfoRow("年份", it.toString())
                }
                if (sizeText != null) {
                    AudioInfoRow("文件大小", sizeText)
                }
                song.filePath?.takeIf { it.isNotBlank() }?.let {
                    AudioInfoRow("文件路径", it)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = GreenPrimary)
            }
        }
    )
}

@Composable
private fun AudioInfoRow(
    label: String,
    value: String,
    highlight: Boolean = false
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = label, color = Color.Gray, fontSize = 11.sp)
        Text(
            text = value,
            color = if (highlight) GreenPrimary else Color.White,
            fontSize = 13.sp
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaybackQueueSheet(
    queueItems: List<PlaybackQueueItem>,
    onPlayIndex: (Int) -> Unit,
    onRemoveIndex: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val listState = rememberLazyListState()
    LaunchedEffect(queueItems.size) {
        val currentIdx = queueItems.indexOfFirst { it.isCurrent }
        if (currentIdx > 2) {
            listState.scrollToItem((currentIdx - 2).coerceAtLeast(0))
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF161616)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 240.dp, max = 480.dp)
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "当前播放队列 (${queueItems.size})",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp
                )
                TextButton(onClick = onDismiss) {
                    Text("关闭", color = Color.Gray)
                }
            }

            if (queueItems.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("当前队列为空", color = Color.Gray, fontSize = 14.sp)
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(queueItems, key = { "${it.index}_${it.mediaId}" }) { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (item.isCurrent) GreenPrimary.copy(alpha = 0.12f)
                                    else Color.Transparent
                                )
                                .clickable { onPlayIndex(item.index) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (item.isCurrent) {
                                Icon(
                                    imageVector = Icons.Default.GraphicEq,
                                    contentDescription = "正在播放",
                                    tint = GreenPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                            } else {
                                Text(
                                    text = "${item.index + 1}",
                                    color = Color.Gray,
                                    fontSize = 12.sp,
                                    modifier = Modifier.width(28.dp)
                                )
                            }

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.title,
                                    color = if (item.isCurrent) GreenPrimary else Color.White,
                                    fontWeight = if (item.isCurrent) FontWeight.Bold else FontWeight.Normal,
                                    fontSize = 14.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = item.artist,
                                    color = Color.Gray,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            if (!item.isCurrent) {
                                IconButton(
                                    onClick = { onRemoveIndex(item.index) },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "移出队列",
                                        tint = Color.Gray,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 歌词模式下的迷你控制条。
 *
 * 只保留「播放/暂停 + 歌名/歌手 + 下一首」和一条 2dp 的进度指示（不可拖动），
 * 高度约 60dp；相比完整播放器（歌曲信息 + 可拖进度条 + 大号控制键 ≈ 310dp），
 * 让出的空间全部给了歌词区。点条身或右侧向上箭头即可展开回完整播放器。
 */
@Composable
private fun LyricsSyncContainer(
    lyrics: List<LyricLine>,
    currentPosMsState: State<Long>,
    onSeekTo: (Long) -> Unit,
    onRequestLyrics: () -> Unit
) {
    LyricsView(
        lyrics = lyrics,
        currentPositionMs = currentPosMsState.value,
        onSeekTo = onSeekTo,
        onRequestLyrics = onRequestLyrics
    )
}

@Composable
private fun PlayerSeekSection(
    songId: Int,
    progressState: State<Float>,
    durationMsState: State<Long>,
    currentPosMsState: State<Long>,
    seekEnabledState: State<Boolean>,
    onSeekTo: (Long) -> Unit
) {
    var isDraggingProgress by remember { mutableStateOf(false) }
    var dragProgress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(songId) {
        isDraggingProgress = false
    }
    val progress = progressState.value
    val durationMs = durationMsState.value
    val currentPosMs = currentPosMsState.value
    val seekEnabled = seekEnabledState.value
    val displayProgress = if (isDraggingProgress) dragProgress else progress
    val displayPosMs = if (isDraggingProgress && durationMs > 0L) {
        (dragProgress * durationMs).toLong()
    } else {
        currentPosMs
    }

    Slider(
        value = if (displayProgress.isNaN()) 0f else displayProgress.coerceIn(0f, 1f),
        onValueChange = { newProg ->
            isDraggingProgress = true
            dragProgress = newProg.coerceIn(0f, 1f)
        },
        onValueChangeFinished = {
            if (isDraggingProgress) {
                val target = (dragProgress * durationMs).toLong()
                isDraggingProgress = false
                onSeekTo(target)
            }
        },
        modifier = Modifier.fillMaxWidth(),
        enabled = seekEnabled && durationMs > 0L,
        colors = SliderDefaults.colors(
            thumbColor = GreenPrimary,
            activeTrackColor = GreenPrimary,
            inactiveTrackColor = Color.DarkGray
        )
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(formatTime(displayPosMs), style = MaterialTheme.typography.bodySmall, color = Color.Gray)
        Text(formatTime(durationMs), style = MaterialTheme.typography.bodySmall, color = Color.Gray)
    }
}

@Composable
private fun CompactPlayerBar(
    title: String,
    artist: String,
    isPlaying: Boolean,
    progressProvider: () -> Float,
    onPlayPauseClick: () -> Unit,
    onNextClick: () -> Unit,
    onExpand: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF1A1A1A))
            .clickable { onExpand() }
    ) {
        LinearProgressIndicator(
            progress = {
                val p = progressProvider()
                if (p.isNaN()) 0f else p.coerceIn(0f, 1f)
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp),
            color = GreenPrimary,
            trackColor = Color.DarkGray
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onPlayPauseClick) {
                Icon(
                    imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (isPlaying) "暂停" else "播放",
                    tint = GreenPrimary,
                    modifier = Modifier.size(26.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title.ifEmpty { "未知曲目" },
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = artist.ifEmpty { "未知艺术家" },
                    color = Color.Gray,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = onNextClick) {
                Icon(
                    imageVector = Icons.Default.SkipNext,
                    contentDescription = "下一首",
                    tint = Color.White,
                    modifier = Modifier.size(24.dp)
                )
            }
            IconButton(onClick = onExpand) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowUp,
                    contentDescription = "展开播放器",
                    tint = Color.White
                )
            }
        }
    }
}

private fun formatTime(ms: Long): String {
    val totalSeconds = (ms / 1000).toInt()
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format("%02d:%02d", minutes, seconds)
}
