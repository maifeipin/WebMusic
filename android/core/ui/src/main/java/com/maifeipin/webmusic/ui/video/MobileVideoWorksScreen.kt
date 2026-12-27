package com.maifeipin.webmusic.ui.video

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.VideoWorkFormatter
import com.maifeipin.webmusic.core.network.VideoWorkShelfDto
import com.maifeipin.webmusic.core.network.VideoWorkSortOption
import com.maifeipin.webmusic.core.network.VideoWorkSummaryDto
import com.maifeipin.webmusic.core.network.VideoWorkWallFilter
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.ui.components.EmptyStateView
import com.maifeipin.webmusic.ui.components.ErrorRetryView
import com.maifeipin.webmusic.ui.components.LoadingStateView
import com.maifeipin.webmusic.ui.components.applyTrustedBearerAuth
import com.maifeipin.webmusic.ui.components.cinemaPaletteForSeed
import com.maifeipin.webmusic.ui.components.localizeGenreLabel
import com.maifeipin.webmusic.ui.navigation.SubTabPill
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary

/**
 * 手机端 Emby / Jellyfin 现代影院风格「影视」海报墙主界面（阶段 3.3E-Mobile）：
 * - 复用共享 [VideoWorkViewModel]，零独立后端/缓存重复造轮子；
 * - 顶部横排分组胶囊：[精选 | 全部 | 电影 | 剧集 | 纪录片 | 动画 | 高分 8.0+]；
 * - 「精选」分组：顶部「继续观看」（含真实剧照/影院默认封面）+ Hero 焦点大片横幅 + 分类横排海报货架；
 * - 其他分组：动态非空类型筛选（科幻 / 悬疑 / 动作 ... + 计数）+ 排序下拉菜单 + 3 列 2:3 竖版海报无限滚动网格。
 */
@Composable
fun MobileVideoWorksScreen(
    workVm: VideoWorkViewModel,
    videoViewModel: VideoViewModel,
    tokenManager: TokenManager,
    onOpenWorkDetail: (Int) -> Unit,
    onResumeVideo: (VideoWatchRecord, MediaFileDto?) -> Unit,
    onViewAllRecent: () -> Unit,
    onOpenDirectories: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeFilter = workVm.selectedFilter
    val isLoggedIn = !tokenManager.token.isNullOrBlank()

    LaunchedEffect(isLoggedIn, tokenManager.activeServerUrl) {
        if (isLoggedIn) {
            workVm.loadHeroWorksIfNeeded()
            workVm.loadWallIfNeeded()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(DarkBackground)
    ) {
        if (!isLoggedIn) {
            EmptyStateView(message = "请先点击右上角登录服务端\n登录后即可浏览影视海报墙与高清片库")
            return@Column
        }

        // 第 1 行：分组导航胶囊
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            itemsIndexed(VideoWorkWallFilter.values(), key = { _, f -> "wf_${f.key}" }) { _, filter ->
                val label = if (!filter.isShelvesMode && filter == activeFilter && workVm.selectedGenre == null && workVm.totalWorks > 0) {
                    "${filter.label} (${workVm.totalWorks})"
                } else filter.label
                SubTabPill(
                    label = label,
                    selected = activeFilter == filter,
                    onClick = { workVm.selectFilter(filter) }
                )
            }
        }

        if (activeFilter.isShelvesMode) {
            MobilePosterShelvesContent(
                workVm = workVm,
                videoViewModel = videoViewModel,
                serverUrl = tokenManager.activeServerUrl,
                authToken = tokenManager.token,
                onOpenWorkDetail = onOpenWorkDetail,
                onResumeVideo = onResumeVideo,
                onViewAllRecent = onViewAllRecent,
                onOpenShelfMore = { workVm.openShelfMore(it) },
                onOpenDirectories = onOpenDirectories
            )
        } else {
            MobilePosterGridContent(
                workVm = workVm,
                serverUrl = tokenManager.activeServerUrl,
                authToken = tokenManager.token,
                onOpenWorkDetail = onOpenWorkDetail,
                onOpenDirectories = onOpenDirectories
            )
        }
    }
}

@Composable
private fun MobilePosterShelvesContent(
    workVm: VideoWorkViewModel,
    videoViewModel: VideoViewModel,
    serverUrl: String,
    authToken: String?,
    onOpenWorkDetail: (Int) -> Unit,
    onResumeVideo: (VideoWatchRecord, MediaFileDto?) -> Unit,
    onViewAllRecent: () -> Unit,
    onOpenShelfMore: (VideoWorkShelfDto) -> Unit,
    onOpenDirectories: () -> Unit
) {
    val listState = rememberLazyListState()
    val shelves = workVm.shelves
    val heroWork = workVm.heroWorks.firstOrNull()
    val cwCards = videoViewModel.continueWatchingCards

    when {
        workVm.isShelvesLoading && shelves.isEmpty() && cwCards.isEmpty() -> {
            LoadingStateView()
        }
        workVm.shelvesError != null && shelves.isEmpty() && cwCards.isEmpty() -> {
            ErrorRetryView(
                message = workVm.shelvesError ?: "加载影视精选失败",
                onRetry = {
                    workVm.loadHeroWorksIfNeeded(forceRefresh = true)
                    workVm.refreshShelves()
                }
            )
        }
        shelves.isEmpty() && cwCards.isEmpty() && heroWork == null -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Default.Movie,
                    contentDescription = null,
                    tint = Color.Gray,
                    modifier = Modifier.size(48.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "海报墙暂无已关联作品",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "可先前往「目录」或「发现」直接浏览与播放 NAS 视频",
                    color = Color.Gray,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(14.dp))
                Button(
                    onClick = onOpenDirectories,
                    colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary, contentColor = Color.Black)
                ) {
                    Text("前往目录", fontWeight = FontWeight.Bold)
                }
            }
        }
        else -> {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 4.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                if (cwCards.isNotEmpty()) {
                    item(key = "mobile_cw_row") {
                        ContinueWatchingRow(
                            records = cwCards,
                            nextUpByMediaId = videoViewModel.continueWatchingNextUp,
                            activeServerUrl = serverUrl,
                            workArtworkByMediaId = workVm.workArtworkByMediaId,
                            authToken = authToken,
                            onRequestArtworkForMediaIds = { ids -> workVm.loadArtworkForMediaIds(ids) },
                            onResumeRecord = onResumeVideo,
                            onViewAllClick = onViewAllRecent
                        )
                    }
                }

                if (heroWork != null) {
                    item(key = "mobile_hero_${heroWork.id}") {
                        MobileHeroSpotlightCard(
                            work = heroWork,
                            serverUrl = serverUrl,
                            authToken = authToken,
                            onClick = { onOpenWorkDetail(heroWork.id) }
                        )
                    }
                }

                if (workVm.shelvesError != null && shelves.isEmpty()) {
                    item(key = "mobile_shelves_err") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = workVm.shelvesError ?: "货架加载失败",
                                color = Color(0xFFFFB74D),
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { workVm.refreshShelves() }) {
                                Text("重试", color = GreenPrimary)
                            }
                        }
                    }
                } else if (workVm.isShelvesLoading && shelves.isEmpty()) {
                    item(key = "mobile_shelves_loading") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = GreenPrimary, modifier = Modifier.size(26.dp))
                        }
                    }
                }

                itemsIndexed(shelves, key = { _, s -> "mshelf_${s.id}" }) { _, shelf ->
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = shelf.title,
                                    color = Color.White,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "${shelf.totalCount} 部",
                                    color = Color.Gray,
                                    fontSize = 12.sp
                                )
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onOpenShelfMore(shelf) }
                                    .padding(horizontal = 4.dp, vertical = 2.dp)
                            ) {
                                Text("查看全部", color = Color(0xFF9EA6B2), fontSize = 12.sp)
                                Icon(
                                    imageVector = Icons.Default.ChevronRight,
                                    contentDescription = null,
                                    tint = Color(0xFF9EA6B2),
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }

                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            itemsIndexed(shelf.items, key = { _, w -> "${shelf.id}_${w.id}" }) { _, work ->
                                MobileWorkPosterCard(
                                    work = work,
                                    serverUrl = serverUrl,
                                    authToken = authToken,
                                    modifier = Modifier.width(114.dp),
                                    onClick = { onOpenWorkDetail(work.id) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MobileHeroSpotlightCard(
    work: VideoWorkSummaryDto,
    serverUrl: String,
    authToken: String?,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    val palette = cinemaPaletteForSeed(work.id)
    val bgUrl = remember(serverUrl, work.backdropUrl, work.posterUrl) {
        VideoWorkFormatter.resolveFullArtworkUrl(serverUrl, work.backdropUrl ?: work.posterUrl)
    }
    val scoreBadge = remember(work.doubanScore, work.imdbScore, work.tmdbScore, work.compositeScore) {
        VideoWorkFormatter.preferredBadgeText(work)
    }
    val metaText = remember(work) { localizedSummarySubtitle(work) }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(14.dp))
            .background(Brush.linearGradient(listOf(palette.first, palette.second)))
            .clickable { onClick() }
    ) {
        if (!bgUrl.isNullOrBlank()) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(bgUrl)
                    .applyTrustedBearerAuth(bgUrl, serverUrl, authToken)
                    .crossfade(true)
                    .build(),
                contentDescription = work.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.0f to Color.Transparent,
                        0.45f to Color.Black.copy(alpha = 0.30f),
                        1.0f to Color.Black.copy(alpha = 0.88f)
                    )
                )
        )

        Surface(
            color = GreenPrimary.copy(alpha = 0.92f),
            shape = RoundedCornerShape(6.dp),
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(10.dp)
        ) {
            Text(
                text = "今日精选",
                color = Color.Black,
                fontSize = 10.sp,
                fontWeight = FontWeight.ExtraBold,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
            )
        }

        if (!scoreBadge.isNullOrBlank()) {
            Surface(
                color = Color.Black.copy(alpha = 0.72f),
                shape = RoundedCornerShape(6.dp),
                border = BorderStroke(0.6.dp, GreenPrimary.copy(alpha = 0.65f)),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp)
            ) {
                Text(
                    text = scoreBadge,
                    color = GreenPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                )
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = work.title.ifBlank { work.originalTitle ?: "未命名作品" },
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (metaText.isNotBlank()) {
                    Text(
                        text = metaText,
                        color = Color(0xFFD0D5DC),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Surface(
                color = GreenPrimary,
                shape = RoundedCornerShape(20.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = null,
                        tint = Color.Black,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "详情",
                        color = Color.Black,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun MobilePosterGridContent(
    workVm: VideoWorkViewModel,
    serverUrl: String,
    authToken: String?,
    onOpenWorkDetail: (Int) -> Unit,
    onOpenDirectories: () -> Unit
) {
    val gridState = rememberLazyGridState()
    val items = workVm.wallItems
    var showSortMenu by remember { mutableStateOf(false) }

    LaunchedEffect(workVm.selectedFilter, workVm.selectedGenre, workVm.selectedSort, workVm.selectedSortDescending) {
        gridState.scrollToItem(0)
    }

    // 滚动至接近底部时自动加载下一页
    val shouldLoadMore by remember {
        derivedStateOf {
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val totalLoaded = workVm.wallItems.size
            totalLoaded > 0 && lastVisible >= totalLoaded - 6 && totalLoaded < workVm.totalWorks
        }
    }
    LaunchedEffect(shouldLoadMore, workVm.isWallLoading, workVm.isWallLoadingMore, workVm.wallError) {
        if (shouldLoadMore && !workVm.isWallLoading && !workVm.isWallLoadingMore && workVm.wallError == null) {
            workVm.loadMoreWall()
        }
    }

    // 动态分类标签行
    if (workVm.genreFacets.isNotEmpty()) {
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp)
        ) {
            item(key = "mg_all") {
                FilterChip(
                    selected = workVm.selectedGenre == null,
                    onClick = { workVm.selectGenre(null) },
                    label = { Text("全部分类", fontSize = 11.sp) }
                )
            }
            itemsIndexed(workVm.genreFacets, key = { _, g -> "mg_${g.key}" }) { _, facet ->
                val label = localizeGenreLabel(facet.label.ifBlank { facet.key })
                FilterChip(
                    selected = workVm.selectedGenre.equals(facet.key, ignoreCase = true),
                    onClick = { workVm.selectGenre(facet.key) },
                    label = { Text("$label ${facet.count}", fontSize = 11.sp) }
                )
            }
        }
    }

    // 结果计数 + 排序选择 + 刷新
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = if (workVm.totalWorks > 0) "共 ${workVm.totalWorks} 部作品" else " ",
            color = Color.Gray,
            fontSize = 12.sp
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box {
                Surface(
                    color = DarkSurface,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(0.8.dp, Color(0xFF30353D)),
                    modifier = Modifier.clickable { showSortMenu = true }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Sort,
                            contentDescription = null,
                            tint = GreenPrimary,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "${workVm.selectedSort.label}${if (workVm.selectedSortDescending) " ↓" else " ↑"}",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
                DropdownMenu(
                    expanded = showSortMenu,
                    onDismissRequest = { showSortMenu = false },
                    modifier = Modifier.background(Color(0xFF1E2228))
                ) {
                    VideoWorkSortOption.values().forEach { opt ->
                        val isCurrent = workVm.selectedSort == opt
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = if (isCurrent) "${opt.label} ✓" else opt.label,
                                    color = if (isCurrent) GreenPrimary else Color.White,
                                    fontSize = 13.sp
                                )
                            },
                            onClick = {
                                showSortMenu = false
                                selectMobileSort(workVm, opt)
                            }
                        )
                    }
                }
            }
            IconButton(
                onClick = { workVm.refreshCurrent() },
                modifier = Modifier.size(30.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "刷新",
                    tint = Color.LightGray,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }

    when {
        workVm.isWallLoading && items.isEmpty() -> LoadingStateView()
        workVm.wallError != null && items.isEmpty() -> ErrorRetryView(
            message = workVm.wallError ?: "加载海报墙失败",
            onRetry = { workVm.refreshWall(clearExisting = true) }
        )
        items.isEmpty() -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("当前筛选下暂无作品", color = Color.LightGray, fontSize = 14.sp)
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = {
                        if (workVm.selectedGenre != null) workVm.selectGenre(null) else onOpenDirectories()
                    }
                ) {
                    Text(
                        text = if (workVm.selectedGenre != null) "清除分类筛选" else "前往目录浏览",
                        color = GreenPrimary
                    )
                }
            }
        }
        else -> {
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(3),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(items, key = { _, w -> "mw_${w.id}" }) { _, work ->
                    MobileWorkPosterCard(
                        work = work,
                        serverUrl = serverUrl,
                        authToken = authToken,
                        onClick = { onOpenWorkDetail(work.id) }
                    )
                }
                if (items.size < workVm.totalWorks) {
                    item(span = { GridItemSpan(3) }, key = "mw_footer") {
                        MobilePagingFooter(
                            isLoading = workVm.isWallLoadingMore,
                            error = workVm.wallError,
                            loaded = items.size,
                            total = workVm.totalWorks,
                            onLoadMore = { workVm.loadMoreWall() }
                        )
                    }
                }
            }
        }
    }
}

private fun selectMobileSort(workVm: VideoWorkViewModel, target: VideoWorkSortOption) {
    // 复用 VideoWorkViewModel.cycleSortOption 以保持共享状态变更唯一入口，零额外侵入
    var guard = 0
    while (workVm.selectedSort != target && guard < VideoWorkSortOption.values().size) {
        workVm.cycleSortOption()
        guard++
    }
}

fun localizedSummarySubtitle(summary: VideoWorkSummaryDto): String {
    val parts = mutableListOf<String>()
    summary.releaseYear?.takeIf { it > 1880 }?.let { parts.add(it.toString()) }
    parts.add(VideoWorkFormatter.workTypeLabel(summary.workType))
    summary.genres.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
        parts.add(localizeGenreLabel(it))
    }
    return parts.joinToString(" · ")
}

@Composable
fun MobileWorkPosterCard(
    work: VideoWorkSummaryDto,
    serverUrl: String,
    authToken: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val palette = cinemaPaletteForSeed(work.id)
    val fullPosterUrl = remember(serverUrl, work.posterUrl) {
        VideoWorkFormatter.resolveFullArtworkUrl(serverUrl, work.posterUrl)
    }
    val scoreBadge = remember(work.doubanScore, work.imdbScore, work.tmdbScore, work.compositeScore) {
        VideoWorkFormatter.preferredBadgeText(work)
    }
    val scoreColor = remember(work.doubanScore, work.imdbScore) {
        val douban = work.doubanScore
        val imdb = work.imdbScore
        when {
            douban != null && douban > 0 -> Color(0xFF1DB954)
            imdb != null && imdb > 0 -> Color(0xFFF5C518)
            else -> Color(0xFF01B4E4)
        }
    }
    val topLeftBadge = remember(work.workType, work.linkedFileCount, work.primaryResolutionTag, work.primaryHdrTag) {
        VideoWorkFormatter.topLeftBadgeText(work)
    }
    val subtitle = remember(work.releaseYear, work.workType, work.genres) {
        localizedSummarySubtitle(work)
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable { onClick() }
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(10.dp))
                .background(Brush.verticalGradient(listOf(palette.first, palette.second)))
        ) {
            if (!fullPosterUrl.isNullOrBlank()) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(fullPosterUrl)
                        .applyTrustedBearerAuth(fullPosterUrl, serverUrl, authToken)
                        .crossfade(true)
                        .build(),
                    contentDescription = work.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Movie,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.55f),
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = work.title.ifBlank { work.originalTitle ?: "未命名" },
                        color = Color.White.copy(alpha = 0.9f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 3,
                        textAlign = TextAlign.Center,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (!topLeftBadge.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(5.dp),
                    color = Color.Black.copy(alpha = 0.72f),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(5.dp)
                ) {
                    Text(
                        text = topLeftBadge,
                        color = Color.White,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }

            if (!scoreBadge.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(5.dp),
                    color = scoreColor.copy(alpha = 0.94f),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                ) {
                    Text(
                        text = scoreBadge,
                        color = Color.Black,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(5.dp))

        Text(
            text = work.title.ifBlank { work.originalTitle ?: "未命名作品" },
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = subtitle,
            color = Color(0xFF98A0AB),
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun MobilePagingFooter(
    isLoading: Boolean,
    error: String?,
    loaded: Int,
    total: Int,
    onLoadMore: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        when {
            isLoading -> CircularProgressIndicator(color = GreenPrimary, modifier = Modifier.size(24.dp))
            error != null -> TextButton(onClick = onLoadMore) {
                Text("加载失败，点击重试 ($loaded/$total)", color = Color(0xFFFFB74D), fontSize = 12.sp)
            }
            else -> TextButton(onClick = onLoadMore) {
                Text("加载更多 ($loaded/$total)", color = GreenPrimary, fontSize = 12.sp)
            }
        }
    }
}
