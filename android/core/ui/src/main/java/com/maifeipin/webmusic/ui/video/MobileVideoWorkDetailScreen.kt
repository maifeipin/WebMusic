package com.maifeipin.webmusic.ui.video

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.PersonRoleFilter
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.VideoWorkDetailDto
import com.maifeipin.webmusic.core.network.VideoWorkEpisodeSelectionHelper
import com.maifeipin.webmusic.core.network.VideoWorkFileLinkDto
import com.maifeipin.webmusic.core.network.VideoWorkFormatter
import com.maifeipin.webmusic.core.network.VideoWorkRatingDto
import com.maifeipin.webmusic.core.network.WorkEpisodeWatchHint
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoPlaybackSource
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoSortMode
import com.maifeipin.webmusic.ui.components.ErrorRetryView
import com.maifeipin.webmusic.ui.components.LoadingStateView
import com.maifeipin.webmusic.ui.components.applyTrustedBearerAuth
import com.maifeipin.webmusic.ui.components.localizeGenreLabel
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary

/**
 * 手机端 Emby / Jellyfin 风格影视作品详情全屏浮层（阶段 3.3E-Mobile）：
 * - 16:9 剧照头图 + 2:3 竖版海报 + 多平台结构化评分徽章（豆瓣 / IMDb / TMDB）；
 * - 统一续播目标与默认季（复用 [VideoWorkEpisodeSelectionHelper]：跳过已完播集、支持「未分季」与特别篇）；
 * - 导演/主演点击反查精确人物作品页；「定位到目录」一键跳回「目录」Tab 展开真实 NAS 目录；
 * - 播放时固定使用作品级 [VideoPlaybackSource.PLAYLIST] 队列上下文，绝不被混放物理目录覆盖。
 */
@Composable
fun MobileVideoWorkDetailScreen(
    workVm: VideoWorkViewModel,
    videoViewModel: VideoViewModel,
    tokenManager: TokenManager,
    favoriteSongIds: Set<Int>,
    isPlayerOpen: Boolean,
    onToggleFavorite: (Int) -> Unit,
    onPlayVideo: (MediaFileDto, VideoPlaybackContext, List<MediaFileDto>, Boolean) -> Unit,
    onOpenPerson: (String, PersonRoleFilter) -> Unit,
    onLocateDirectory: (DirectoryRef, Int?) -> Unit,
    onDismiss: () -> Unit
) {
    val detail = workVm.activeDetail
    val isLoading = workVm.isDetailLoading
    val error = workVm.detailError

    BackHandler(enabled = !isPlayerOpen) {
        onDismiss()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
    ) {
        when {
            detail != null -> MobileVideoWorkDetailBody(
                detail = detail,
                videoViewModel = videoViewModel,
                serverUrl = tokenManager.activeServerUrl,
                authToken = tokenManager.token,
                favoriteSongIds = favoriteSongIds,
                onToggleFavorite = onToggleFavorite,
                onPlayVideo = onPlayVideo,
                onOpenPerson = onOpenPerson,
                onLocateDirectory = onLocateDirectory,
                onDismiss = onDismiss
            )
            isLoading -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
            ) {
                IconButton(onClick = onDismiss, modifier = Modifier.padding(8.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = Color.White)
                }
                LoadingStateView()
            }
            else -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
            ) {
                IconButton(onClick = onDismiss, modifier = Modifier.padding(8.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = Color.White)
                }
                ErrorRetryView(
                    message = error ?: "无法打开影视详情",
                    onRetry = { workVm.retryActiveDetail() }
                )
            }
        }
    }
}

@Composable
private fun MobileVideoWorkDetailBody(
    detail: VideoWorkDetailDto,
    videoViewModel: VideoViewModel,
    serverUrl: String,
    authToken: String?,
    favoriteSongIds: Set<Int>,
    onToggleFavorite: (Int) -> Unit,
    onPlayVideo: (MediaFileDto, VideoPlaybackContext, List<MediaFileDto>, Boolean) -> Unit,
    onOpenPerson: (String, PersonRoleFilter) -> Unit,
    onLocateDirectory: (DirectoryRef, Int?) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val watchById = videoViewModel.watchRecordsById

    val backdropUrl = remember(serverUrl, detail.backdropUrl) {
        VideoWorkFormatter.resolveFullArtworkUrl(serverUrl, detail.backdropUrl)
    }
    val posterUrl = remember(serverUrl, detail.posterUrl) {
        VideoWorkFormatter.resolveFullArtworkUrl(serverUrl, detail.posterUrl)
    }
    val ratings = remember(detail.ratings) {
        VideoWorkFormatter.orderedWholeWorkRatings(detail.ratings)
    }
    val metaLine = remember(detail) {
        buildList {
            detail.releaseYear?.takeIf { it > 1880 }?.let { add(it.toString()) }
            detail.countries.firstOrNull()?.takeIf { it.isNotBlank() }?.let { add(it) }
            add(VideoWorkFormatter.workTypeLabel(detail.workType))
            if (detail.genres.isNotEmpty()) {
                add(detail.genres.take(3).joinToString(" / ") { localizeGenreLabel(it) })
            }
            detail.runtimeMinutes?.takeIf { it > 0 }?.let { add("${it}分钟") }
            detail.episodeCount?.takeIf { it > 0 && detail.isEpisodic }?.let { add("共${it}集") }
        }.joinToString(" · ")
    }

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
    val isFav = resumeLink?.let { favoriteSongIds.contains(it.mediaFileId) } == true
    var expandSummary by remember(detail.id) { mutableStateOf(false) }

    fun playLink(link: VideoWorkFileLinkDto, restart: Boolean) {
        val playlistLinks = if (detail.isEpisodic) {
            if (visibleLinks.any { it.mediaFileId == link.mediaFileId }) visibleLinks else allLinks
        } else listOf(link)
        val dtos = playlistLinks.map { it.toMediaFileDto(fallbackTitle = detail.title) }
        val targetDto = dtos.firstOrNull { it.id == link.mediaFileId } ?: link.toMediaFileDto(detail.title)
        onPlayVideo(
            targetDto,
            VideoPlaybackContext(
                source = VideoPlaybackSource.PLAYLIST,
                sourceId = targetDto.scanSourceId,
                directoryPath = targetDto.parentPath,
                directoryDisplayName = detail.title,
                recursive = false,
                sortMode = VideoSortMode.ORIGINAL,
                sortDescending = false
            ),
            dtos,
            restart
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(bottom = 28.dp)
        ) {
        // 顶部 16:9 剧照 + 悬浮返回按钮 + 底部叠压海报与标题
        item(key = "md_header") {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(250.dp)
            ) {
                if (!backdropUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(backdropUrl)
                            .applyTrustedBearerAuth(backdropUrl, serverUrl, authToken)
                            .crossfade(true)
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
                                Brush.linearGradient(listOf(Color(0xFF1F2B24), DarkBackground))
                            )
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color.Black.copy(alpha = 0.45f),
                                0.55f to DarkBackground.copy(alpha = 0.60f),
                                1.0f to DarkBackground
                            )
                        )
                )

                // 返回按钮
                Surface(
                    color = Color.Black.copy(alpha = 0.52f),
                    shape = CircleShape,
                    modifier = Modifier
                        .statusBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                        .align(Alignment.TopStart)
                ) {
                    IconButton(onClick = onDismiss, modifier = Modifier.size(38.dp)) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                            tint = Color.White
                        )
                    }
                }

                if (detail.isDegradedMetadata) {
                    Surface(
                        color = Color(0xFFFFB74D).copy(alpha = 0.20f),
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(0.8.dp, Color(0xFFFFB74D).copy(alpha = 0.6f)),
                        modifier = Modifier
                            .statusBarsPadding()
                            .padding(horizontal = 14.dp, vertical = 14.dp)
                            .align(Alignment.TopEnd)
                    ) {
                        Text(
                            text = "部分评分待补齐",
                            color = Color(0xFFFFB74D),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }

                // 海报 + 核心信息
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.Bottom
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = DarkSurface,
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
                        modifier = Modifier
                            .width(102.dp)
                            .aspectRatio(2f / 3f)
                    ) {
                        if (!posterUrl.isNullOrBlank()) {
                            AsyncImage(
                                model = ImageRequest.Builder(context)
                                    .data(posterUrl)
                                    .applyTrustedBearerAuth(posterUrl, serverUrl, authToken)
                                    .crossfade(true)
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
                                    tint = Color.Gray,
                                    modifier = Modifier.size(34.dp)
                                )
                            }
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = detail.title.ifBlank { detail.originalTitle ?: "未命名作品" },
                            color = Color.White,
                            fontSize = 21.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            lineHeight = 26.sp
                        )
                        if (!detail.originalTitle.isNullOrBlank() && detail.originalTitle != detail.title) {
                            Text(
                                text = detail.originalTitle!!,
                                color = Color(0xFFB4BBC5),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (metaLine.isNotBlank()) {
                            Text(
                                text = metaLine,
                                color = Color(0xFF9EA6B2),
                                fontSize = 11.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // 多平台评分徽章
        if (ratings.isNotEmpty()) {
            item(key = "md_ratings") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(ratings, key = { _, r -> "mr_${r.provider}" }) { _, rating ->
                        MobileRatingBadge(rating)
                    }
                }
            }
        }

        // 操作按钮组
        item(key = "md_actions") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (resumeLink != null) {
                    val epTag = if (detail.isEpisodic && resumeLink.episodeStart != null) {
                        "E%02d".format(resumeLink.episodeStart)
                    } else ""
                    val playLabel = when {
                        resumePlan.isInProgress && resumeRecord != null -> {
                            val prefix = if (epTag.isNotEmpty()) "$epTag · " else ""
                            "续播 $prefix${VideoProgressStore.formatPosition(resumeRecord.positionMs)}"
                        }
                        resumePlan.isNextUp -> if (epTag.isNotEmpty()) "播放下一集 $epTag" else "播放下一集"
                        resumePlan.allCompleted -> if (epTag.isNotEmpty()) "重温 $epTag" else "重温影片"
                        epTag.isNotEmpty() -> "立即播放 $epTag"
                        else -> "立即播放"
                    }
                    Button(
                        onClick = { playLink(resumeLink, false) },
                        colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary, contentColor = Color.Black),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(playLabel, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (resumeRecord != null && resumeRecord.positionMs > 0L) {
                            OutlinedButton(
                                onClick = { playLink(resumeLink, true) },
                                border = BorderStroke(0.8.dp, Color(0xFF3A4049)),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Replay, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("从头播放", color = Color.White, fontSize = 12.sp, maxLines = 1)
                            }
                        }
                        OutlinedButton(
                            onClick = { onToggleFavorite(resumeLink.mediaFileId) },
                            border = BorderStroke(0.8.dp, if (isFav) GreenPrimary else Color(0xFF3A4049)),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = if (isFav) Icons.Default.Star else Icons.Default.StarBorder,
                                contentDescription = null,
                                tint = if (isFav) GreenPrimary else Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (isFav) "已收藏" else "收藏", color = if (isFav) GreenPrimary else Color.White, fontSize = 12.sp, maxLines = 1)
                        }
                        val dirPath = resumeLink.parentPath?.takeIf { it.isNotBlank() }
                        if (dirPath != null || resumeLink.scanSourceId != null) {
                            OutlinedButton(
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
                                },
                                border = BorderStroke(0.8.dp, Color(0xFF3A4049)),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.FolderOpen, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("定位目录", color = Color.White, fontSize = 12.sp, maxLines = 1)
                            }
                        }
                    }
                } else {
                    Text(
                        text = "暂未关联可播放的 NAS 视频文件",
                        color = Color(0xFFFFB74D),
                        fontSize = 13.sp
                    )
                }
            }
        }

        // 剧情简介（支持点击展开/收起）
        val summaryText = detail.summary
        if (!summaryText.isNullOrBlank()) {
            item(key = "md_summary") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { expandSummary = !expandSummary }
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = "剧情简介",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = summaryText,
                        color = Color(0xFFCBD2DC),
                        fontSize = 13.sp,
                        lineHeight = 20.sp,
                        maxLines = if (expandSummary) Int.MAX_VALUE else 4,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (summaryText.length > 90) {
                        Text(
                            text = if (expandSummary) "收起" else "展开全文",
                            color = GreenPrimary,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }
            }
        }

        // 导演与主演（点击精确反查人物作品页）
        if (detail.directors.isNotEmpty() || detail.actors.isNotEmpty()) {
            item(key = "md_people") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (detail.directors.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(start = 16.dp)
                        ) {
                            Text("导演", color = Color.Gray, fontSize = 12.sp, modifier = Modifier.width(38.dp))
                            LazyRow(
                                contentPadding = PaddingValues(end = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                itemsIndexed(detail.directors.take(8), key = { _, n -> "mdir_$n" }) { _, director ->
                                    AssistChip(
                                        onClick = { onOpenPerson(director, PersonRoleFilter.DIRECTOR) },
                                        label = { Text(director, color = Color.White, fontSize = 12.sp) }
                                    )
                                }
                            }
                        }
                    }
                    if (detail.actors.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(start = 16.dp)
                        ) {
                            Text("主演", color = Color.Gray, fontSize = 12.sp, modifier = Modifier.width(38.dp))
                            LazyRow(
                                contentPadding = PaddingValues(end = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                itemsIndexed(detail.actors.take(15), key = { _, n -> "mact_$n" }) { _, actor ->
                                    AssistChip(
                                        onClick = { onOpenPerson(actor, PersonRoleFilter.ACTOR) },
                                        label = { Text(actor, color = Color.White, fontSize = 12.sp) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 剧集选集 OR 电影多版本
        if (allLinks.isNotEmpty()) {
            if (detail.isEpisodic) {
                item(key = "md_ep_header") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp, bottom = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "选集（共 ${allLinks.size} 集）",
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                        if (seasonFilters.size > 1) {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                itemsIndexed(seasonFilters, key = { _, sf -> sf.key }) { _, sf ->
                                    val count = allLinks.count { sf.matches(it) }
                                    FilterChip(
                                        selected = selectedSeasonFilter.key == sf.key,
                                        onClick = { selectedSeasonFilter = sf },
                                        label = { Text("${sf.label} ($count)", fontSize = 12.sp) }
                                    )
                                }
                            }
                        }
                    }
                }
                itemsIndexed(visibleLinks, key = { _, l -> "mep_${l.id}" }) { idx, link ->
                    val rec = watchById[link.mediaFileId]
                    val isDone = rec?.status == PersistedWatchStatus.COMPLETED
                    val progress = rec?.progressFraction ?: 0f
                    val resTag = listOfNotNull(link.resolutionTag, link.hdrTag).joinToString(" ").ifBlank { null }
                    Surface(
                        color = DarkSurface,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(
                            width = if (resumeLink?.mediaFileId == link.mediaFileId) 1.dp else 0.5.dp,
                            color = if (resumeLink?.mediaFileId == link.mediaFileId) GreenPrimary else Color(0xFF2B3038)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                            .clickable { playLink(link, false) }
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = link.displayEpisodeLabel(idx),
                                    color = if (isDone || resumeLink?.mediaFileId == link.mediaFileId) GreenPrimary else Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (!resTag.isNullOrBlank()) {
                                        Text(text = resTag, color = Color.Gray, fontSize = 11.sp)
                                    }
                                    if (isDone) {
                                        Text(text = "✓ 已看", color = GreenPrimary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                    } else if (rec != null && rec.positionMs > 0L) {
                                        Text(text = "看到 ${VideoProgressStore.formatPosition(rec.positionMs)}", color = GreenPrimary, fontSize = 11.sp)
                                    }
                                }
                            }
                            Text(
                                text = link.title?.takeIf { it.isNotBlank() } ?: link.fileName ?: "视频 #${link.mediaFileId}",
                                color = Color(0xFFB4BBC5),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (progress > 0f && !isDone) {
                                LinearProgressIndicator(
                                    progress = { progress.coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(3.dp)
                                        .clip(RoundedCornerShape(2.dp)),
                                    color = GreenPrimary,
                                    trackColor = Color(0xFF313740)
                                )
                            }
                        }
                    }
                }
            } else {
                item(key = "md_ver_header") {
                    Text(
                        text = if (allLinks.size > 1) "选择播放版本（共 ${allLinks.size} 个）" else "文件版本信息",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp)
                    )
                }
                itemsIndexed(allLinks, key = { _, l -> "mver_${l.id}" }) { _, link ->
                    Surface(
                        color = DarkSurface,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(
                            width = if (link.isPrimaryVersion) 1.dp else 0.5.dp,
                            color = if (link.isPrimaryVersion) GreenPrimary.copy(alpha = 0.7f) else Color(0xFF2B3038)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                            .clickable { playLink(link, false) }
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = link.displayVersionText(),
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (link.isPrimaryVersion) {
                                    Text(
                                        text = "默认",
                                        color = GreenPrimary,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(start = 6.dp)
                                    )
                                }
                            }
                            Text(
                                text = link.fileName ?: link.title ?: "视频 #${link.mediaFileId}",
                                color = Color.Gray,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        resumeLink?.parentPath?.takeIf { it.isNotBlank() }?.let { path ->
            item(key = "md_footer") {
                Text(
                    text = "NAS 位置：$path",
                    color = Color(0xFF7D8590),
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
                )
            }
        }
        }

        // 固定顶部状态栏渐变遮罩：详情滚动时防止正文直接透到系统时间/图标后方
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 18.dp)
                .background(
                    Brush.verticalGradient(
                        0.0f to DarkBackground.copy(alpha = 0.94f),
                        0.65f to DarkBackground.copy(alpha = 0.72f),
                        1.0f to Color.Transparent
                    )
                )
        )
    }
}

@Composable
private fun MobileRatingBadge(rating: VideoWorkRatingDto) {
    val accent = when (rating.provider.lowercase()) {
        "douban" -> Color(0xFF1DB954)
        "imdb" -> Color(0xFFF5C518)
        "tmdb" -> Color(0xFF01B4E4)
        else -> GreenPrimary
    }
    val votes = VideoWorkFormatter.formatVoteCount(rating.voteCount)
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = accent.copy(alpha = 0.14f),
        border = BorderStroke(0.8.dp, accent.copy(alpha = 0.65f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                text = VideoWorkFormatter.providerLabel(rating.provider),
                color = accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = VideoWorkFormatter.formatScore(rating.score),
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.ExtraBold
            )
            if (!votes.isNullOrBlank()) {
                Text(text = "${votes}评", color = Color(0xFFB4BBC5), fontSize = 10.sp)
            }
        }
    }
}
