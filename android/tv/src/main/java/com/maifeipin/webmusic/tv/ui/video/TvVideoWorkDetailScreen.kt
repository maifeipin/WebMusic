package com.maifeipin.webmusic.tv.ui.video

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.maifeipin.webmusic.core.network.PersonRoleFilter
import com.maifeipin.webmusic.core.network.VideoWorkDetailDto
import com.maifeipin.webmusic.core.network.VideoWorkEpisodeSelectionHelper
import com.maifeipin.webmusic.core.network.VideoWorkFileLinkDto
import com.maifeipin.webmusic.core.network.VideoWorkFormatter
import com.maifeipin.webmusic.core.network.VideoWorkRatingDto
import com.maifeipin.webmusic.core.network.VideoWorkSeasonFilter
import com.maifeipin.webmusic.core.network.WorkEpisodeWatchHint
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoPlaybackSource
import com.maifeipin.webmusic.core.player.VideoSortMode
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvEmptyOrErrorCard
import com.maifeipin.webmusic.tv.ui.components.TvLoadingPane
import com.maifeipin.webmusic.tv.ui.components.TvVideoCardFormatter
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.focus.TvFocusCard
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvCoverSizing
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.host.WebMusicHostState
import kotlinx.coroutines.delay

/**
 * TV Emby / Jellyfin 现代影院风格影视详情页（全屏浮层，隐藏左侧固定导航栏）：
 * - 16:9 静态背景剧照（限幅 960px 解码，零内存压力）+ 多段深色遮罩；
 * - 2:3 高清海报 + 标题 / 原名 / 元信息行 + 多平台结构化评分徽章（豆瓣 / IMDb / TMDB + 评分人数）；
 * - 电影支持多版本选择（4K DV / 1080P 等）；剧集 / 纪录片 / 动漫支持按季切换 + 选集卡片 + 观看进度条；
 * - 完整保留「定位到目录」回到 NAS 物理目录浏览器的闭环。
 */
@Composable
fun TvVideoWorkDetailScreen(
    host: WebMusicHostState,
    onLocateDirectory: (DirectoryRef, Int?) -> Unit,
    onOpenPerson: (String, PersonRoleFilter) -> Unit = { _, _ -> },
    onDismiss: () -> Unit
) {
    val workVm = host.library.videoWorkViewModel
    val detail = workVm.activeDetail
    val isLoading = workVm.isDetailLoading
    val error = workVm.detailError

    BackHandler(enabled = host.video.activeSong == null) {
        onDismiss()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TvColors.Background)
    ) {
        when {
            detail != null -> TvVideoWorkDetailContent(
                host = host,
                detail = detail,
                onLocateDirectory = onLocateDirectory,
                onOpenPerson = onOpenPerson,
                onDismiss = onDismiss
            )
            isLoading -> {
                Column(modifier = Modifier.fillMaxSize()) {
                    Box(modifier = Modifier.padding(24.dp)) {
                        TvActionChip(
                            label = "返回",
                            icon = Icons.AutoMirrored.Filled.ArrowBack,
                            onClick = onDismiss
                        )
                    }
                    TvLoadingPane("正在加载影视详情...")
                }
            }
            else -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    TvActionChip(
                        label = "返回",
                        icon = Icons.AutoMirrored.Filled.ArrowBack,
                        onClick = onDismiss
                    )
                    TvEmptyOrErrorCard(
                        title = "无法打开影视详情",
                        subtitle = error ?: "请检查网络后重试",
                        actionLabel = "重试",
                        isError = true,
                        icon = Icons.Default.Refresh,
                        onAction = { workVm.retryActiveDetail() }
                    )
                }
            }
        }
    }
}

@Composable
private fun TvVideoWorkDetailContent(
    host: WebMusicHostState,
    detail: VideoWorkDetailDto,
    onLocateDirectory: (DirectoryRef, Int?) -> Unit,
    onOpenPerson: (String, PersonRoleFilter) -> Unit,
    onDismiss: () -> Unit
) {
    val typography = TvTheme.typography
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val videoVm = host.library.videoViewModel
    val watchById = videoVm.watchRecordsById
    val primaryBtnRequester = remember(detail.id) { FocusRequester() }

    val fullBackdropUrl = remember(host.auth.activeServerUrl, detail.backdropUrl) {
        VideoWorkFormatter.resolveFullArtworkUrl(host.auth.activeServerUrl, detail.backdropUrl)
    }
    val fullPosterUrl = remember(host.auth.activeServerUrl, detail.posterUrl) {
        VideoWorkFormatter.resolveFullArtworkUrl(host.auth.activeServerUrl, detail.posterUrl)
    }
    val orderedRatings = remember(detail.ratings) {
        VideoWorkFormatter.orderedWholeWorkRatings(detail.ratings)
    }
    val metaLine = remember(detail) { VideoWorkFormatter.detailMetaLine(detail) }

    val allLinks = detail.fileLinks
    val seasonFilters = remember(allLinks) {
        VideoWorkEpisodeSelectionHelper.buildSeasonFilters(allLinks)
    }
    val watchHints = remember(watchById) {
        watchById.mapValues { (_, rec) ->
            WorkEpisodeWatchHint(
                positionMs = rec.positionMs,
                isCompleted = rec.status == PersistedWatchStatus.COMPLETED,
                watchedAtMs = rec.watchedAtMs
            )
        }
    }
    // 统一续播目标与默认季（复用 NEXT_UP：跳过已完播集，默认选中续播目标所在季或「未分季」）
    val resumePlan = remember(allLinks, watchHints, detail.isEpisodic) {
        VideoWorkEpisodeSelectionHelper.resolveResumePlan(allLinks, watchHints, detail.isEpisodic)
    }
    var selectedSeasonFilter by remember(detail.id, seasonFilters) {
        mutableStateOf(resumePlan.initialSeasonFilter)
    }
    val visibleLinks = remember(allLinks, selectedSeasonFilter, detail.isEpisodic) {
        if (detail.isEpisodic && seasonFilters.isNotEmpty()) {
            allLinks.filter { selectedSeasonFilter.matches(it) }
        } else allLinks
    }

    val resumeLink = resumePlan.targetLink
    val resumeRecord = resumeLink?.let { watchById[it.mediaFileId] }
    val isFav = resumeLink?.let { host.library.favoriteSongIds.contains(it.mediaFileId) } == true

    LaunchedEffect(detail.id) {
        delay(80L)
        runCatching { primaryBtnRequester.requestFocus() }
    }

    fun playLink(link: VideoWorkFileLinkDto, restart: Boolean = false) {
        // 使用作品级 PLAYLIST 播放上下文，禁止物理目录（19 个多作品混放目录）重新加载覆盖作品选集队列
        val playlistLinks = if (detail.isEpisodic) {
            if (visibleLinks.any { it.mediaFileId == link.mediaFileId }) visibleLinks else allLinks
        } else listOf(link)
        val dtos = playlistLinks.map { it.toMediaFileDto(fallbackTitle = detail.title) }
        val targetDto = dtos.firstOrNull { it.id == link.mediaFileId } ?: link.toMediaFileDto(detail.title)
        host.video.openVideo(
            song = targetDto,
            candidates = dtos,
            playbackContext = VideoPlaybackContext(
                source = VideoPlaybackSource.PLAYLIST,
                sourceId = targetDto.scanSourceId,
                directoryPath = targetDto.parentPath,
                directoryDisplayName = detail.title,
                recursive = false,
                sortMode = VideoSortMode.ORIGINAL,
                sortDescending = false
            ),
            startFromBeginning = restart
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // 16:9 静态背景剧照（限幅 960px 解码，适配创维 1.6GB/32 位电视）
        if (!fullBackdropUrl.isNullOrBlank()) {
            val bgPx = remember(density) {
                TvCoverSizing.computeTargetPx(
                    widthDp = 960f,
                    heightDp = 540f,
                    density = density,
                    maxLongEdgePx = 960
                )
            }
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(fullBackdropUrl)
                    .apply {
                        val tok = host.auth.tokenManager.token
                        if (!tok.isNullOrBlank() && fullBackdropUrl.startsWith(host.auth.activeServerUrl.trimEnd('/'), ignoreCase = true)) {
                            addHeader("Authorization", "Bearer $tok")
                        }
                    }
                    .size(bgPx.widthPx, bgPx.heightPx)
                    .crossfade(true)
                    .build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .align(Alignment.TopCenter)
            )
            // 多段暗色渐变遮罩：左侧与底部保持极高文字可读性
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            0.0f to TvColors.Background.copy(alpha = 0.96f),
                            0.45f to TvColors.Background.copy(alpha = 0.82f),
                            1.0f to TvColors.Background.copy(alpha = 0.55f)
                        )
                    )
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to TvColors.Background.copy(alpha = 0.45f),
                            0.55f to TvColors.Background.copy(alpha = 0.80f),
                            1.0f to TvColors.Background
                        )
                    )
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 36.dp, vertical = 22.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp)
        ) {
            // 顶栏返回 + 状态角标
            item(key = "detail_topbar") {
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
                    if (detail.isDegradedMetadata) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = TvColors.WarningAmber.copy(alpha = 0.22f),
                            border = BorderStroke(1.dp, TvColors.WarningAmber.copy(alpha = 0.6f))
                        ) {
                            Text(
                                text = "部分评分源暂未同步（将在后台自动补齐）",
                                style = typography.badge.copy(color = TvColors.WarningAmber),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
            }

            // Hero 详情主区（海报 + 标题 + 评分 + 操作 + 演职员 + 简介）
            item(key = "detail_hero") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    // 2:3 竖版海报
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = TvColors.Surface,
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
                        modifier = Modifier
                            .width(184.dp)
                            .aspectRatio(2f / 3f)
                    ) {
                        if (!fullPosterUrl.isNullOrBlank()) {
                            val posterPx = remember(density) {
                                TvCoverSizing.computeTargetPx(
                                    widthDp = 184f,
                                    heightDp = 276f,
                                    density = density,
                                    maxLongEdgePx = 480
                                )
                            }
                            AsyncImage(
                                model = ImageRequest.Builder(context)
                                    .data(fullPosterUrl)
                                    .apply {
                                        val tok = host.auth.tokenManager.token
                                        if (!tok.isNullOrBlank() && fullPosterUrl.startsWith(host.auth.activeServerUrl.trimEnd('/'), ignoreCase = true)) {
                                            addHeader("Authorization", "Bearer $tok")
                                        }
                                    }
                                    .size(posterPx.widthPx, posterPx.heightPx)
                                    .crossfade(false)
                                    .build(),
                                contentDescription = detail.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.Movie,
                                    contentDescription = null,
                                    tint = TvColors.TextMuted,
                                    modifier = Modifier.size(56.dp)
                                )
                            }
                        }
                    }

                    // 右侧文本与操作区
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = detail.title.ifBlank { detail.originalTitle ?: "未命名作品" },
                                style = typography.pageTitle,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            val originalTitle = detail.originalTitle
                            if (!originalTitle.isNullOrBlank() && originalTitle != detail.title) {
                                Text(
                                    text = originalTitle,
                                    style = typography.subtitle.copy(color = TvColors.TextSecondary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (metaLine.isNotBlank()) {
                                Text(
                                    text = metaLine,
                                    style = typography.subtitle.copy(color = TvColors.TextMuted),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        // 结构化多平台评分条
                        if (orderedRatings.isNotEmpty()) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                orderedRatings.forEach { rating ->
                                    TvRatingBadgePill(rating = rating)
                                }
                            }
                        }

                        // 主操作按钮组
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (resumeLink != null) {
                                val epTag = if (detail.isEpisodic && resumeLink.episodeStart != null) {
                                    "E%02d".format(resumeLink.episodeStart)
                                } else ""
                                val playLabel = when {
                                    resumePlan.isInProgress && resumeRecord != null -> {
                                        val prefix = if (epTag.isNotEmpty()) "$epTag · " else ""
                                        "续播 $prefix${TvVideoCardFormatter.formatDurationCompact(resumeRecord.positionMs)}"
                                    }
                                    resumePlan.isNextUp ->
                                        if (epTag.isNotEmpty()) "下一集 $epTag" else "播放下一集"
                                    resumePlan.allCompleted ->
                                        if (epTag.isNotEmpty()) "重温 $epTag" else "重温影片"
                                    epTag.isNotEmpty() -> "播放 $epTag"
                                    else -> "立即播放"
                                }
                                TvFocusButton(
                                    text = playLabel,
                                    isPrimary = true,
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Default.PlayArrow,
                                            contentDescription = null,
                                            tint = Color.Black,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    },
                                    modifier = Modifier.focusRequester(primaryBtnRequester),
                                    onClick = { playLink(resumeLink, restart = false) }
                                )
                                if (resumeRecord != null && resumeRecord.positionMs > 0L) {
                                    TvFocusButton(
                                        text = "从头播放",
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Default.Replay,
                                                contentDescription = null,
                                                tint = TvColors.TextPrimary,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        },
                                        onClick = { playLink(resumeLink, restart = true) }
                                    )
                                }
                                TvFocusButton(
                                    text = if (isFav) "已收藏" else "收藏",
                                    leadingIcon = {
                                        Icon(
                                            imageVector = if (isFav) Icons.Default.Star else Icons.Default.StarBorder,
                                            contentDescription = null,
                                            tint = if (isFav) TvColors.AccentGreen else TvColors.TextPrimary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    },
                                    onClick = { host.library.toggleFavorite(resumeLink.mediaFileId) }
                                )
                                val dirPath = resumeLink.parentPath?.takeIf { it.isNotBlank() }
                                if (dirPath != null || resumeLink.scanSourceId != null) {
                                    TvFocusButton(
                                        text = "定位到目录",
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Default.FolderOpen,
                                                contentDescription = null,
                                                tint = TvColors.TextPrimary,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        },
                                        onClick = {
                                            val norm = DirectoryRef.normalizeDirPath(dirPath)
                                            onLocateDirectory(
                                                DirectoryRef(
                                                    sourceId = resumeLink.scanSourceId,
                                                    path = norm,
                                                    displayName = DirectoryRef.leafNameOf(norm, detail.title),
                                                    parentPath = norm.substringBeforeLast('/', "").ifEmpty { null }
                                                ),
                                                resumeLink.mediaFileId
                                            )
                                        }
                                    )
                                }
                            } else {
                                Text(
                                    text = "暂未关联可播放的 NAS 视频文件",
                                    style = typography.subtitle.copy(color = TvColors.WarningAmber)
                                )
                            }
                        }

                        // 导演 / 主演（可点击反查该人物的全部导演作品 / 参演作品）
                        if (detail.directors.isNotEmpty() || detail.actors.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (detail.directors.isNotEmpty()) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = "导演：",
                                            style = typography.badge.copy(color = TvColors.TextMuted)
                                        )
                                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            itemsIndexed(detail.directors.take(5), key = { _, n -> "dir_$n" }) { _, director ->
                                                TvActionChip(
                                                    label = director,
                                                    onClick = { onOpenPerson(director, PersonRoleFilter.DIRECTOR) }
                                                )
                                            }
                                        }
                                    }
                                }
                                if (detail.actors.isNotEmpty()) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = "主演：",
                                            style = typography.badge.copy(color = TvColors.TextMuted)
                                        )
                                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            itemsIndexed(detail.actors.take(10), key = { _, n -> "act_$n" }) { _, actor ->
                                                TvActionChip(
                                                    label = actor,
                                                    onClick = { onOpenPerson(actor, PersonRoleFilter.ACTOR) }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // 剧情简介
                        val summaryText = detail.summary
                        if (!summaryText.isNullOrBlank()) {
                            Text(
                                text = summaryText,
                                style = typography.subtitle.copy(color = TvColors.TextPrimary.copy(alpha = 0.9f)),
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // 下部内容：电影多版本选择 OR 剧集季切换 + 选集
            if (allLinks.isNotEmpty()) {
                if (detail.isEpisodic) {
                    item(key = "detail_episodes_header") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "选集（共 ${allLinks.size} 集）",
                                style = typography.sectionTitle
                            )
                            if (seasonFilters.size > 1) {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    itemsIndexed(seasonFilters, key = { _, sf -> sf.key }) { _, sf ->
                                        val count = allLinks.count { sf.matches(it) }
                                        TvActionChip(
                                            label = "${sf.label} ($count)",
                                            selected = selectedSeasonFilter.key == sf.key,
                                            onClick = { selectedSeasonFilter = sf }
                                        )
                                    }
                                }
                            }
                        }
                    }
                    item(key = "detail_episodes_row") {
                        LazyRow(
                            contentPadding = PaddingValues(vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            itemsIndexed(visibleLinks, key = { _, l -> "ep_${l.id}" }) { idx, link ->
                                val rec = watchById[link.mediaFileId]
                                TvEpisodeSelectCard(
                                    link = link,
                                    indexFallback = idx,
                                    progressFraction = rec?.progressFraction ?: 0f,
                                    isCompleted = rec?.status == PersistedWatchStatus.COMPLETED,
                                    onClick = { playLink(link, restart = false) }
                                )
                            }
                        }
                    }
                } else {
                    item(key = "detail_versions_header") {
                        Text(
                            text = if (allLinks.size > 1) "选择播放版本（共 ${allLinks.size} 个版本）" else "文件信息",
                            style = typography.sectionTitle
                        )
                    }
                    item(key = "detail_versions_row") {
                        LazyRow(
                            contentPadding = PaddingValues(vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            itemsIndexed(allLinks, key = { _, l -> "ver_${l.id}" }) { _, link ->
                                TvVersionSelectCard(
                                    link = link,
                                    onClick = { playLink(link, restart = false) }
                                )
                            }
                        }
                    }
                }
            }

            // 底部 NAS 文件位置提示
            resumeLink?.parentPath?.takeIf { it.isNotBlank() }?.let { path ->
                item(key = "detail_footer_path") {
                    Text(
                        text = "NAS 文件位置：$path",
                        style = typography.badge.copy(
                            color = TvColors.TextMuted,
                            fontWeight = FontWeight.Normal
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun TvRatingBadgePill(rating: VideoWorkRatingDto) {
    val typography = TvTheme.typography
    val accent = when (rating.provider.lowercase()) {
        "douban" -> Color(0xFF1DB954)
        "imdb" -> Color(0xFFF5C518)
        "tmdb" -> Color(0xFF01B4E4)
        else -> TvColors.AccentGreen
    }
    val votes = VideoWorkFormatter.formatVoteCount(rating.voteCount)

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = accent.copy(alpha = 0.16f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.65f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = VideoWorkFormatter.providerLabel(rating.provider),
                style = typography.badge.copy(color = accent)
            )
            Text(
                text = VideoWorkFormatter.formatScore(rating.score),
                style = typography.subtitle.copy(
                    color = TvColors.TextPrimary,
                    fontWeight = FontWeight.ExtraBold
                )
            )
            if (!votes.isNullOrBlank()) {
                Text(
                    text = "${votes}评",
                    style = typography.badge.copy(
                        color = TvColors.TextSecondary,
                        fontWeight = FontWeight.Normal
                    )
                )
            }
        }
    }
}

@Composable
private fun TvEpisodeSelectCard(
    link: VideoWorkFileLinkDto,
    indexFallback: Int,
    progressFraction: Float,
    isCompleted: Boolean,
    onClick: () -> Unit
) {
    val typography = TvTheme.typography
    val epLabel = link.displayEpisodeLabel(indexFallback)
    val resTag = listOfNotNull(link.resolutionTag, link.hdrTag).joinToString(" ").ifBlank { null }

    TvFocusCard(
        onClick = onClick,
        modifier = Modifier.width(210.dp)
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = epLabel,
                    style = typography.cardTitle.copy(color = if (isCompleted) TvColors.AccentGreen else TvColors.TextPrimary),
                    maxLines = 1
                )
                if (isCompleted) {
                    Text(text = "✓ 已看", style = typography.badge.copy(color = TvColors.AccentGreen))
                } else if (!resTag.isNullOrBlank()) {
                    Text(text = resTag, style = typography.badge.copy(color = TvColors.TextMuted))
                }
            }
            Text(
                text = link.title?.takeIf { it.isNotBlank() } ?: link.fileName ?: epLabel,
                style = typography.badge.copy(
                    color = TvColors.TextSecondary,
                    fontWeight = FontWeight.Normal
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (progressFraction > 0f && !isCompleted) {
                LinearProgressIndicator(
                    progress = { progressFraction.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = TvColors.AccentGreen,
                    trackColor = TvColors.SubtleBorder
                )
            }
        }
    }
}

@Composable
private fun TvVersionSelectCard(
    link: VideoWorkFileLinkDto,
    onClick: () -> Unit
) {
    val typography = TvTheme.typography
    TvFocusCard(
        onClick = onClick,
        modifier = Modifier.width(280.dp)
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = link.displayVersionText(),
                    style = typography.subtitle.copy(
                        color = TvColors.TextPrimary,
                        fontWeight = FontWeight.Bold
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (link.isPrimaryVersion) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "默认",
                        style = typography.badge.copy(color = TvColors.AccentGreen)
                    )
                }
            }
            Text(
                text = link.fileName ?: link.title ?: "视频 #${link.mediaFileId}",
                style = typography.badge.copy(
                    color = TvColors.TextMuted,
                    fontWeight = FontWeight.Normal
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
