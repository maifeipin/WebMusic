package com.maifeipin.webmusic.tv.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.focus.TvFocusCard
import com.maifeipin.webmusic.tv.ui.focus.TvFocusListRow
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvCoverSizing
import com.maifeipin.webmusic.tv.ui.theme.TvTheme

/** 6 组暗环境柔和剧集色板：无缩略图时按剧集名稳定染色，提升老人/儿童远距辨识度。 */
private val PosterPalettes = listOf(
    Pair(Color(0xFF1F4732), Color(0xFF0E1A14)), // 祖母绿
    Pair(Color(0xFF1E3A5F), Color(0xFF0E1624)), // 深海蓝
    Pair(Color(0xFF4A331C), Color(0xFF1B140C)), // 琥珀金
    Pair(Color(0xFF3E244D), Color(0xFF170F1E)), // 暮光紫
    Pair(Color(0xFF4D242C), Color(0xFF1C0E12)), // 绯红棕
    Pair(Color(0xFF1B454A), Color(0xFF0C1A1C))  // 青碧蓝
)

/**
 * 统一等高 16:9 TV 视频海报卡（用于首页继续观看、视频目录大卡网格、搜索结果与收藏网格）：
 * - 主标题严格预留 2 行（minLines = 2, maxLines = 2），副标题固定 1 行（minLines = 1, maxLines = 1），
 *   确保任意字号档位下整排卡片底部严丝合缝、绝不参差不齐；
 * - 预留真实缩略图槽位（display.thumbnailUrl），无缩略图时展示按剧集分色的 16:9 视觉海报与双字徽记；
 * - 支持遥控器确认键播放、菜单键呼出上下文操作面板。
 */
@Composable
fun TvVideoPosterCard(
    display: TvVideoCardDisplay,
    watchStatusBadge: String? = null,
    isCompleted: Boolean = false,
    progressFraction: Float = 0f,
    selected: Boolean = false,
    posterWidthDp: Float? = null,
    posterHeightDp: Float? = null,
    authToken: String? = null,
    serverUrl: String? = null,
    modifier: Modifier = Modifier,
    onFocused: (() -> Unit)? = null,
    onMenuAction: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val typography = TvTheme.typography
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val palette = PosterPalettes[display.paletteIndex % PosterPalettes.size]

    TvFocusCard(
        onClick = onClick,
        onFocused = onFocused,
        onMenuAction = onMenuAction,
        selected = selected,
        modifier = if (posterWidthDp != null) modifier.width(posterWidthDp.dp) else modifier.fillMaxWidth()
    ) { isFocused ->
        Column(modifier = Modifier.fillMaxWidth()) {
            val posterModifier = if (posterHeightDp != null) {
                Modifier
                    .fillMaxWidth()
                    .height(posterHeightDp.dp)
            } else {
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
            }

            Box(
                modifier = posterModifier.background(
                    Brush.linearGradient(
                        listOf(
                            if (isFocused) palette.first.copy(alpha = 0.95f) else palette.first.copy(alpha = 0.78f),
                            palette.second
                        )
                    )
                )
            ) {
                if (!display.thumbnailUrl.isNullOrBlank()) {
                    val targetPx = remember(posterWidthDp, posterHeightDp, density) {
                        TvCoverSizing.computeTargetPx(
                            widthDp = posterWidthDp ?: 320f,
                            heightDp = posterHeightDp ?: 180f,
                            density = density
                        )
                    }
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(display.thumbnailUrl)
                            .apply {
                                val trusted = serverUrl?.trimEnd('/')
                                if (!authToken.isNullOrBlank() && !trusted.isNullOrBlank() &&
                                    display.thumbnailUrl.startsWith(trusted, ignoreCase = true)
                                ) {
                                    addHeader("Authorization", "Bearer $authToken")
                                }
                            }
                            .size(targetPx.widthPx, targetPx.heightPx)
                            .crossfade(false)
                            .build(),
                        contentDescription = display.primaryTitle,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    // 底部轻压暗确保文字与进度条高对比
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f))
                                )
                            )
                    )
                } else {
                    // 默认影院风格占位封面（层次渐变 + 胶片水印 + 中央徽记/聚焦播放图标），避免空白圆圈感
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.radialGradient(
                                    colors = listOf(
                                        Color.White.copy(alpha = if (isFocused) 0.16f else 0.08f),
                                        Color.Transparent
                                    )
                                )
                            )
                    )
                    Icon(
                        imageVector = Icons.Default.Movie,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = if (isFocused) 0.16f else 0.10f),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 8.dp, bottom = 6.dp)
                            .size(72.dp)
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(if (isFocused) 64.dp else 58.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(
                                if (isFocused) TvColors.AccentGreen
                                else Color.Black.copy(alpha = 0.34f)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isFocused) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null,
                                tint = Color.Black,
                                modifier = Modifier.size(36.dp)
                            )
                        } else {
                            Text(
                                text = display.monogram,
                                style = typography.sectionTitle.copy(
                                    color = TvColors.TextPrimary.copy(alpha = 0.94f),
                                    fontWeight = FontWeight.ExtraBold
                                ),
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.42f))
                                )
                            )
                    )
                }

                // 左上角：集号或格式徽标
                val topLeftTag = display.episodeBadge ?: display.formatBadge
                if (!topLeftTag.isNullOrBlank()) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp),
                        shape = RoundedCornerShape(7.dp),
                        color = Color.Black.copy(alpha = 0.72f)
                    ) {
                        Text(
                            text = topLeftTag,
                            style = typography.badge.copy(color = TvColors.TextPrimary),
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }

                // 右上角：观看进度 / 已看完 / 下一集徽标
                if (!watchStatusBadge.isNullOrBlank()) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp),
                        shape = RoundedCornerShape(7.dp),
                        color = if (isCompleted) TvColors.AccentGreen.copy(alpha = 0.90f)
                        else Color.Black.copy(alpha = 0.76f)
                    ) {
                        Text(
                            text = watchStatusBadge,
                            style = typography.badge.copy(
                                color = if (isCompleted) Color.Black else TvColors.AccentGreen
                            ),
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }

                // 底部观看进度条
                if (progressFraction > 0f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .height(5.dp)
                            .background(Color.White.copy(alpha = 0.22f))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progressFraction.coerceIn(0.04f, 1f))
                                .height(5.dp)
                                .background(TvColors.AccentGreen)
                        )
                    }
                }
            }

            // 严格固定行数文本槽位（2 行主标题 + 1 行去重副标题 = 绝对等高）
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = display.primaryTitle,
                    style = typography.cardTitle,
                    minLines = 2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = display.secondarySubtitle,
                    style = typography.subtitle,
                    minLines = 1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * TV 大字视频列表行（网格/列表一键切换、搜索结果列表、最近观看全部页）：
 * 采用 1.018f 焦点缩放，边缘留白充足，绝不裁切。
 */
@Composable
fun TvVideoListRow(
    display: TvVideoCardDisplay,
    watchRecord: VideoWatchRecord? = null,
    selected: Boolean = false,
    extraBadge: String? = null,
    authToken: String? = null,
    serverUrl: String? = null,
    modifier: Modifier = Modifier,
    onFocused: (() -> Unit)? = null,
    onMenuAction: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val typography = TvTheme.typography
    val palette = PosterPalettes[display.paletteIndex % PosterPalettes.size]
    val statusBadge = extraBadge ?: when {
        watchRecord?.status == PersistedWatchStatus.COMPLETED -> "✓ 已看完"
        watchRecord != null && watchRecord.positionMs > 0L ->
            "看到 ${TvVideoCardFormatter.formatDurationCompact(watchRecord.positionMs)}"
        else -> null
    }
    val progress = watchRecord?.progressFraction ?: 0f

    TvFocusListRow(
        onClick = onClick,
        onFocused = onFocused,
        onMenuAction = onMenuAction,
        selected = selected,
        modifier = modifier
    ) { isFocused ->
        // 16:9 迷你海报槽
        Box(
            modifier = Modifier
                .width(116.dp)
                .height(66.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Brush.linearGradient(listOf(palette.first, palette.second))),
            contentAlignment = Alignment.Center
        ) {
            if (!display.thumbnailUrl.isNullOrBlank()) {
                val context = LocalContext.current
                val density = LocalDensity.current.density
                val px = remember(density) { TvCoverSizing.computeTargetPx(116f, 66f, density) }
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(display.thumbnailUrl)
                        .apply {
                            val trusted = serverUrl?.trimEnd('/')
                            if (!authToken.isNullOrBlank() && !trusted.isNullOrBlank() &&
                                display.thumbnailUrl.startsWith(trusted, ignoreCase = true)
                            ) {
                                addHeader("Authorization", "Bearer $authToken")
                            }
                        }
                        .size(px.widthPx, px.heightPx)
                        .crossfade(false)
                        .build(),
                    contentDescription = display.primaryTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else if (isFocused) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = null,
                    tint = TvColors.AccentGreen,
                    modifier = Modifier.size(34.dp)
                )
            } else {
                Icon(
                    imageVector = Icons.Default.Movie,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.14f),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 2.dp, bottom = 2.dp)
                        .size(34.dp)
                )
                Text(
                    text = display.monogram,
                    style = typography.navLabel.copy(color = TvColors.TextPrimary, fontWeight = FontWeight.Bold),
                    maxLines = 1
                )
            }

            if (progress > 0f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(4.dp)
                        .background(Color.White.copy(alpha = 0.25f))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress.coerceIn(0.05f, 1f))
                            .height(4.dp)
                            .background(TvColors.AccentGreen)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.width(16.dp))

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = display.primaryTitle,
                style = typography.cardTitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = display.secondarySubtitle,
                style = typography.subtitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (!display.episodeBadge.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(12.dp))
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = TvColors.SurfaceElevated,
                border = BorderStroke(1.dp, TvColors.SubtleBorder)
            ) {
                Text(
                    text = display.episodeBadge,
                    style = typography.badge.copy(color = TvColors.TextPrimary),
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }

        if (!statusBadge.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(10.dp))
            val completed = watchRecord?.status == PersistedWatchStatus.COMPLETED
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = if (completed) TvColors.AccentGreenSoft else TvColors.SurfaceElevated,
                border = BorderStroke(1.dp, if (completed) TvColors.AccentGreen else TvColors.SubtleBorder)
            ) {
                Text(
                    text = statusBadge,
                    style = typography.badge.copy(
                        color = if (completed) TvColors.AccentGreen else TvColors.TextSecondary
                    ),
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }
    }
}

/**
 * TV 目录瓷砖卡（用于视频扫描源、子文件夹、音频目录与固定常用目录）。
 */
@Composable
fun TvFolderTileCard(
    title: String,
    subtitle: String,
    isPinned: Boolean = false,
    icon: ImageVector = Icons.Default.Folder,
    accentColor: Color = TvColors.AccentGreen,
    tileWidthDp: Float? = null,
    tileHeightDp: Float? = null,
    modifier: Modifier = Modifier,
    onFocused: (() -> Unit)? = null,
    onMenuAction: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val typography = TvTheme.typography
    val sizeMod = modifier
        .then(if (tileWidthDp != null) Modifier.width(tileWidthDp.dp) else Modifier.fillMaxWidth())
        .then(if (tileHeightDp != null) Modifier.height(tileHeightDp.dp) else Modifier)

    TvFocusCard(
        onClick = onClick,
        onFocused = onFocused,
        onMenuAction = onMenuAction,
        modifier = sizeMod
    ) { isFocused ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isFocused) accentColor else TvColors.SurfaceElevated),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isPinned) Icons.Default.Star else icon,
                    contentDescription = null,
                    tint = if (isFocused) Color.Black else accentColor,
                    modifier = Modifier.size(26.dp)
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = title,
                    style = typography.cardTitle,
                    minLines = 1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = typography.subtitle,
                    minLines = 1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * TV 大字音乐列表行（曲库、音频目录、收藏、历史、歌单详情统一复用）：
 * 明确区分当前正在播放（绿色跳动标识 + 淡绿底）与遥控器焦点态。
 */
@Composable
fun TvMusicRow(
    song: MediaFileDto,
    serverUrl: String,
    isCurrent: Boolean,
    isPlaying: Boolean,
    isFavorite: Boolean,
    indexLabel: String? = null,
    modifier: Modifier = Modifier,
    onFocused: (() -> Unit)? = null,
    onMenuAction: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val typography = TvTheme.typography
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val coverUrl = WebMusicNetwork.buildCoverUrl(serverUrl, song.coverArt)
    val qualityBadge = remember(song.id, song.audioCodec, song.sampleRateHz, song.bitDepth, song.bitrateKbps, song.filePath) {
        song.shortQualityBadge()
    }
    val durationText = remember(song.id, song.totalSeconds, song.duration) {
        val ms = song.resolvedDurationMs()
        if (ms > 0L) TvVideoCardFormatter.formatDurationCompact(ms) else null
    }
    val subtitleText = buildList {
        song.artist?.takeIf { it.isNotBlank() }?.let { add(it) }
        song.album?.takeIf { it.isNotBlank() && !it.equals(song.title, ignoreCase = true) }?.let { add(it) }
    }.joinToString(" · ").ifEmpty { "未知艺术家" }

    TvFocusListRow(
        onClick = onClick,
        onFocused = onFocused,
        onMenuAction = onMenuAction,
        selected = isCurrent,
        modifier = modifier
    ) { isFocused ->
        if (indexLabel != null) {
            Text(
                text = indexLabel,
                style = typography.subtitle.copy(
                    color = if (isCurrent) TvColors.AccentGreen else TvColors.TextMuted,
                    fontWeight = FontWeight.SemiBold
                ),
                maxLines = 1,
                modifier = Modifier.width(44.dp)
            )
        }

        // 方形封面槽（按实际像素解码）
        Box(
            modifier = Modifier
                .size(54.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (isCurrent) TvColors.SurfaceSelected else TvColors.SurfaceElevated),
            contentAlignment = Alignment.Center
        ) {
            if (!coverUrl.isNullOrBlank()) {
                val px = remember(density) { TvCoverSizing.computeTargetPx(54f, 54f, density) }
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(coverUrl)
                        .size(px.widthPx, px.heightPx)
                        .crossfade(false)
                        .build(),
                    contentDescription = song.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Icon(
                    imageVector = Icons.Default.MusicNote,
                    contentDescription = null,
                    tint = if (isCurrent || isFocused) TvColors.AccentGreen else TvColors.TextMuted,
                    modifier = Modifier.size(28.dp)
                )
            }
            if (isCurrent) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.45f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.GraphicEq else Icons.Default.PlayArrow,
                        contentDescription = null,
                        tint = TvColors.AccentGreen,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.width(16.dp))

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = song.title?.takeIf { it.isNotBlank() } ?: "未知曲目 #${song.id}",
                style = typography.cardTitle.copy(
                    color = if (isCurrent) TvColors.AccentGreen else TvColors.TextPrimary
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitleText,
                style = typography.subtitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (isFavorite) {
            Spacer(modifier = Modifier.width(10.dp))
            Icon(
                imageVector = Icons.Default.Star,
                contentDescription = "已收藏",
                tint = TvColors.WarningAmber,
                modifier = Modifier.size(22.dp)
            )
        }

        if (!qualityBadge.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(12.dp))
            Surface(
                shape = RoundedCornerShape(7.dp),
                color = if (song.isLosslessQuality()) TvColors.AccentGreenSoft else TvColors.SurfaceElevated,
                border = BorderStroke(
                    1.dp,
                    if (song.isLosslessQuality()) TvColors.AccentGreen.copy(alpha = 0.7f) else TvColors.SubtleBorder
                )
            ) {
                Text(
                    text = qualityBadge,
                    style = typography.badge.copy(
                        color = if (song.isLosslessQuality()) TvColors.AccentGreen else TvColors.TextSecondary
                    ),
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }

        if (!durationText.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(14.dp))
            Text(
                text = durationText,
                style = typography.subtitle.copy(color = TvColors.TextMuted),
                maxLines = 1
            )
        }
    }
}

/**
 * TV 方形专辑/歌单等高卡片（主标题固定 2 行，副标题固定 1 行）。
 */
@Composable
fun TvAlbumSquareCard(
    title: String,
    subtitle: String,
    coverUrl: String?,
    cardSizeDp: Float,
    fallbackIcon: ImageVector = Icons.Default.MusicNote,
    modifier: Modifier = Modifier,
    onFocused: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val typography = TvTheme.typography
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val targetPx = remember(cardSizeDp, density) {
        TvCoverSizing.computeTargetPx(cardSizeDp, cardSizeDp, density)
    }

    TvFocusCard(
        onClick = onClick,
        onFocused = onFocused,
        modifier = modifier.width(cardSizeDp.dp)
    ) { isFocused ->
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(cardSizeDp.dp)
                    .background(TvColors.SurfaceElevated),
                contentAlignment = Alignment.Center
            ) {
                if (!coverUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(coverUrl)
                            .size(targetPx.widthPx, targetPx.heightPx)
                            .crossfade(false)
                            .build(),
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = fallbackIcon,
                        contentDescription = null,
                        tint = if (isFocused) TvColors.AccentGreen else TvColors.TextMuted,
                        modifier = Modifier.size(48.dp)
                    )
                }
            }
            Column(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = title,
                    style = typography.cardTitle,
                    minLines = 2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = typography.subtitle,
                    minLines = 1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * TV 顶部筛选 / 分段 / 排序胶囊按钮（紧凑高对比，遥控器方向键友好）。
 */
@Composable
fun TvActionChip(
    label: String,
    selected: Boolean = false,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onFocused: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    TvFocusButton(
        text = label,
        onClick = onClick,
        selected = selected,
        enabled = enabled,
        modifier = modifier,
        onFocused = onFocused,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 9.dp),
        leadingIcon = icon?.let { ic ->
            {
                Icon(
                    imageVector = ic,
                    contentDescription = null,
                    tint = if (selected) TvColors.AccentGreen else TvColors.TextPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    )
}

/**
 * TV 空态 / 错误重试卡片（可获焦重试或返回）。
 */
@Composable
fun TvEmptyOrErrorCard(
    title: String,
    subtitle: String,
    actionLabel: String? = null,
    isError: Boolean = false,
    icon: ImageVector = Icons.Default.Movie,
    modifier: Modifier = Modifier,
    onAction: (() -> Unit)? = null
) {
    val typography = TvTheme.typography
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = TvColors.Surface,
        border = BorderStroke(1.dp, if (isError) TvColors.ErrorRed.copy(alpha = 0.5f) else TvColors.SubtleBorder)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 22.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (isError) TvColors.ErrorRed else TvColors.AccentGreen,
                modifier = Modifier.size(38.dp)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = title,
                    style = typography.sectionTitle.copy(
                        color = if (isError) TvColors.ErrorRed else TvColors.TextPrimary
                    )
                )
                Text(text = subtitle, style = typography.subtitle)
            }
            if (actionLabel != null && onAction != null) {
                TvFocusButton(
                    text = actionLabel,
                    isPrimary = !isError,
                    onClick = onAction
                )
            }
        }
    }
}

@Composable
fun TvLoadingPane(
    message: String = "正在加载...",
    minHeight: Dp = 200.dp
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(minHeight),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            CircularProgressIndicator(
                color = TvColors.AccentGreen,
                strokeWidth = 3.dp,
                modifier = Modifier.size(32.dp)
            )
            Text(text = message, style = TvTheme.typography.sectionTitle)
        }
    }
}

/**
 * TV 遥控器上下文操作菜单弹窗（按菜单键或点击更多操作呼出，首项自动聚焦，返回键关闭）。
 */
data class TvMenuActionItem(
    val label: String,
    val description: String? = null,
    val isDanger: Boolean = false,
    val onClick: () -> Unit
)

@Composable
fun TvContextMenuDialog(
    title: String,
    subtitle: String? = null,
    actions: List<TvMenuActionItem>,
    onDismiss: () -> Unit
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { firstFocus.requestFocus() }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .widthIn(min = 420.dp, max = 620.dp)
                .padding(24.dp),
            shape = RoundedCornerShape(18.dp),
            color = TvColors.SurfaceElevated,
            border = BorderStroke(2.dp, TvColors.SubtleBorder),
            shadowElevation = 18.dp
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = title,
                    style = TvTheme.typography.sectionTitle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = TvTheme.typography.subtitle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                actions.forEachIndexed { idx, action ->
                    TvFocusListRow(
                        onClick = {
                            onDismiss()
                            action.onClick()
                        },
                        modifier = if (idx == 0) Modifier.focusRequester(firstFocus) else Modifier,
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)
                    ) { _ ->
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = action.label,
                                style = TvTheme.typography.cardTitle.copy(
                                    color = if (action.isDanger) TvColors.ErrorRed else TvColors.TextPrimary
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (!action.description.isNullOrBlank()) {
                                Text(
                                    text = action.description,
                                    style = TvTheme.typography.subtitle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
