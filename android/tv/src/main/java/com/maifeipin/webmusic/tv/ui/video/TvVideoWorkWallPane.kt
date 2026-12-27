package com.maifeipin.webmusic.tv.ui.video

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
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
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
import com.maifeipin.webmusic.core.network.VideoWorkFormatter
import com.maifeipin.webmusic.core.network.VideoWorkShelfDto
import com.maifeipin.webmusic.core.network.VideoWorkSummaryDto
import com.maifeipin.webmusic.core.network.VideoWorkWallFilter
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvEmptyOrErrorCard
import com.maifeipin.webmusic.tv.ui.components.TvLoadingPane
import com.maifeipin.webmusic.tv.ui.focus.TvFocusCard
import com.maifeipin.webmusic.tv.ui.focus.TvFocusMemory
import com.maifeipin.webmusic.tv.ui.focus.TvFocusSnapshot
import com.maifeipin.webmusic.tv.ui.focus.TvRestoreGridFocusEffect
import com.maifeipin.webmusic.tv.ui.focus.rememberTvItemFocusRegistry
import com.maifeipin.webmusic.tv.ui.focus.tvFocusItem
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvCoverSizing
import com.maifeipin.webmusic.tv.ui.theme.TvFontScale
import com.maifeipin.webmusic.tv.ui.theme.TvScreenClass
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.host.WebMusicHostState
import com.maifeipin.webmusic.ui.video.VideoWorkViewModel

private val PosterFallbackPalettes = listOf(
    Color(0xFF1D4433) to Color(0xFF0C1813),
    Color(0xFF1D3557) to Color(0xFF0D1624),
    Color(0xFF4A2F1D) to Color(0xFF1A110B),
    Color(0xFF3C234B) to Color(0xFF150D1B),
    Color(0xFF4B242B) to Color(0xFF1A0E11),
    Color(0xFF1C4348) to Color(0xFF0C191B)
)

/**
 * TV Emby / Jellyfin / Infuse 成熟风格 2:3 竖版影视海报墙：
 * - 第一行：分组导航（精选 / 全部 / 电影 / 剧集 / 纪录片 / 动画 / 高分 8.0+），切换分组立即取消旧请求并清空旧组数据重新加载；
 * - 「精选」分组模式：单屏纵向滚动的横排分类货架（高分必看 / 最新上映 / 科幻佳作 / 悬疑烧脑 / 奇幻玄幻 / 动作冒险 / 热门剧集 ...），每行支持「查看全部 ›」直达对应单屏分页网格；
 * - 其他分组模式：第二行动态加载该分组真实非空分类胶囊（科幻 / 悬疑 / 奇幻 / 动作 / 犯罪 / 剧情 ... + 实时计数），下方单屏滚动分页加载 2:3 海报网格；
 * - Coil 强制按显示像素缩放（maxLongEdgePx=420）并禁用 crossfade，保护创维 1.6GB/32 位电视内存。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvVideoWorkWallPane(
    host: WebMusicHostState,
    workVm: VideoWorkViewModel,
    focusMemory: TvFocusMemory,
    leftRailFocusRequester: FocusRequester,
    firstFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onOpenWorkDetail: (Int) -> Unit,
    onSwitchToDirectory: () -> Unit
) {
    val layout = TvTheme.layout
    val activeFilter = workVm.selectedFilter

    LaunchedEffect(host.auth.isAuthenticated, host.auth.activeServerUrl) {
        if (host.auth.isAuthenticated) {
            workVm.loadWallIfNeeded()
        }
    }

    val isExtraLarge = layout.fontScale == TvFontScale.EXTRA_LARGE
    val cols = when (layout.screenClass) {
        TvScreenClass.COMPACT -> if (isExtraLarge) 3 else 4
        TvScreenClass.STANDARD -> if (isExtraLarge) 4 else 5
        TvScreenClass.WIDE -> if (isExtraLarge) 5 else 6
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 第 1 行：分组导航 + 排序（网格模式） + 刷新
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            LazyRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(VideoWorkWallFilter.values()) { idx, filter ->
                    val label = if (!filter.isShelvesMode && filter == activeFilter && workVm.selectedGenre == null && workVm.totalWorks > 0) {
                        "${filter.label} (${workVm.totalWorks})"
                    } else filter.label
                    TvActionChip(
                        label = label,
                        selected = activeFilter == filter,
                        modifier = Modifier.focusProperties { if (idx == 0) left = leftRailFocusRequester },
                        onClick = { workVm.selectFilter(filter) }
                    )
                }
            }

            if (!activeFilter.isShelvesMode) {
                TvActionChip(
                    label = "${workVm.selectedSort.label}${if (workVm.selectedSortDescending) " ↓" else " ↑"}",
                    icon = Icons.AutoMirrored.Filled.Sort,
                    onClick = { workVm.cycleSortOption() }
                )
            }
            TvActionChip(
                label = "刷新",
                icon = Icons.Default.Refresh,
                onClick = { workVm.refreshCurrent() }
            )
        }

        if (activeFilter.isShelvesMode) {
            TvPosterShelvesPane(
                host = host,
                workVm = workVm,
                leftRailFocusRequester = leftRailFocusRequester,
                firstFocusRequester = firstFocusRequester,
                onOpenWorkDetail = onOpenWorkDetail,
                onOpenShelfMore = { workVm.openShelfMore(it) },
                onSwitchToDirectory = onSwitchToDirectory
            )
        } else {
            // 第 2 行：当前分组下的动态非空分类标签（悬疑 / 奇幻 / 科幻 / 动作 / 犯罪 ...）
            if (workVm.genreFacets.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item(key = "genre_all") {
                        TvActionChip(
                            label = "全部分类",
                            selected = workVm.selectedGenre == null,
                            modifier = Modifier.focusProperties { left = leftRailFocusRequester },
                            onClick = { workVm.selectGenre(null) }
                        )
                    }
                    itemsIndexed(workVm.genreFacets, key = { _, g -> "g_${g.key}" }) { _, facet ->
                        TvActionChip(
                            label = "${facet.label} ${facet.count}",
                            selected = workVm.selectedGenre.equals(facet.key, ignoreCase = true),
                            onClick = { workVm.selectGenre(facet.key) }
                        )
                    }
                }
            }

            TvPosterPagedGridPane(
                host = host,
                workVm = workVm,
                cols = cols,
                focusMemory = focusMemory,
                leftRailFocusRequester = leftRailFocusRequester,
                firstFocusRequester = firstFocusRequester,
                focusRestoreToken = focusRestoreToken,
                onOpenWorkDetail = onOpenWorkDetail,
                onSwitchToDirectory = onSwitchToDirectory
            )
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvPosterShelvesPane(
    host: WebMusicHostState,
    workVm: VideoWorkViewModel,
    leftRailFocusRequester: FocusRequester,
    firstFocusRequester: FocusRequester,
    onOpenWorkDetail: (Int) -> Unit,
    onOpenShelfMore: (VideoWorkShelfDto) -> Unit,
    onSwitchToDirectory: () -> Unit
) {
    val typography = TvTheme.typography
    val shelves = workVm.shelves
    val listState = rememberLazyListState()

    when {
        workVm.isShelvesLoading && shelves.isEmpty() -> {
            TvLoadingPane("正在按分类加载影视货架...")
        }
        workVm.shelvesError != null && shelves.isEmpty() -> {
            TvEmptyOrErrorCard(
                title = "加载精选分组失败",
                subtitle = workVm.shelvesError ?: "请检查网络与后端服务状态",
                actionLabel = "重试",
                isError = true,
                icon = Icons.Default.Refresh,
                modifier = Modifier.focusProperties { left = leftRailFocusRequester },
                onAction = { workVm.refreshShelves() }
            )
        }
        shelves.isEmpty() -> {
            TvEmptyOrErrorCard(
                title = "海报墙暂无已关联作品",
                subtitle = "可先在「目录」或「发现」中直接浏览 NAS 视频文件，或在 Web 管理后台导入影视元数据",
                actionLabel = "前往目录",
                icon = Icons.Default.Movie,
                modifier = Modifier.focusProperties { left = leftRailFocusRequester },
                onAction = onSwitchToDirectory
            )
        }
        else -> {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(top = 4.dp, bottom = 36.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(shelves, key = { _, s -> "shelf_${s.id}" }) { shelfIdx, shelf ->
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(text = shelf.title, style = typography.sectionTitle)
                                Text(
                                    text = "${shelf.totalCount} 部",
                                    style = typography.badge.copy(
                                        color = TvColors.TextMuted,
                                        fontWeight = FontWeight.Normal
                                    )
                                )
                            }
                            TvActionChip(
                                label = "查看全部",
                                icon = Icons.Default.ChevronRight,
                                onClick = { onOpenShelfMore(shelf) }
                            )
                        }

                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            itemsIndexed(shelf.items, key = { _, w -> "${shelf.id}_${w.id}" }) { idx, work ->
                                TvWorkPosterCard(
                                    work = work,
                                    serverUrl = host.auth.activeServerUrl,
                                    authToken = host.auth.tokenManager.token,
                                    modifier = Modifier
                                        .width(162.dp)
                                        .then(
                                            if (shelfIdx == 0 && idx == 0) Modifier.focusRequester(firstFocusRequester)
                                            else Modifier
                                        )
                                        .focusProperties { if (idx == 0) left = leftRailFocusRequester },
                                    onClick = { onOpenWorkDetail(work.id) }
                                )
                            }
                            if (shelf.totalCount > shelf.items.size) {
                                item(key = "${shelf.id}_more_card") {
                                    TvFocusCard(
                                        onClick = { onOpenShelfMore(shelf) },
                                        modifier = Modifier
                                            .width(132.dp)
                                            .height(243.dp)
                                    ) { _ ->
                                        Column(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .padding(12.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.ChevronRight,
                                                contentDescription = null,
                                                tint = TvColors.AccentGreen,
                                                modifier = Modifier.size(34.dp)
                                            )
                                            Spacer(modifier = Modifier.height(6.dp))
                                            Text(
                                                text = "更多 ${shelf.title}",
                                                style = typography.subtitle.copy(
                                                    color = TvColors.TextPrimary,
                                                    fontWeight = FontWeight.Bold
                                                ),
                                                textAlign = TextAlign.Center
                                            )
                                            Text(
                                                text = "共 ${shelf.totalCount} 部",
                                                style = typography.badge.copy(
                                                    color = TvColors.TextMuted,
                                                    fontWeight = FontWeight.Normal
                                                )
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
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvPosterPagedGridPane(
    host: WebMusicHostState,
    workVm: VideoWorkViewModel,
    cols: Int,
    focusMemory: TvFocusMemory,
    leftRailFocusRequester: FocusRequester,
    firstFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onOpenWorkDetail: (Int) -> Unit,
    onSwitchToDirectory: () -> Unit
) {
    val layout = TvTheme.layout
    val items = workVm.wallItems
    val routeKey = "video_wall_${workVm.selectedFilter.key}_${workVm.selectedGenre ?: "all"}"
    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = 0,
        initialFirstVisibleItemScrollOffset = 0
    )
    val registry = rememberTvItemFocusRegistry()

    // 切换分组或分类时平滑回到顶部，避免停留在上一组滚出的空位置
    LaunchedEffect(workVm.selectedFilter, workVm.selectedGenre, workVm.selectedSort, workVm.selectedSortDescending) {
        gridState.scrollToItem(0)
    }

    val itemKeys = remember(routeKey, items.size, items.firstOrNull()?.id, items.lastOrNull()?.id) {
        items.map { "work_${it.id}" }
    }

    TvRestoreGridFocusEffect(
        restoreToken = focusRestoreToken,
        gridState = gridState,
        itemKeys = itemKeys,
        snapshot = focusMemory.get(routeKey),
        registry = registry,
        fallbackRequester = firstFocusRequester,
        enabled = itemKeys.isNotEmpty() && host.video.activeSong == null && workVm.activeWorkId == null
    )

    when {
        workVm.isWallLoading && items.isEmpty() -> {
            val label = workVm.selectedGenre?.let { "正在加载「${workVm.selectedFilter.label} · $it」..." }
                ?: "正在加载「${workVm.selectedFilter.label}」..."
            TvLoadingPane(label)
        }
        workVm.wallError != null && items.isEmpty() -> {
            TvEmptyOrErrorCard(
                title = "加载分类内容失败",
                subtitle = workVm.wallError ?: "请检查网络与后端服务状态",
                actionLabel = "重试",
                isError = true,
                icon = Icons.Default.Refresh,
                modifier = Modifier.focusProperties { left = leftRailFocusRequester },
                onAction = { workVm.refreshWall(clearExisting = true) }
            )
        }
        items.isEmpty() -> {
            TvEmptyOrErrorCard(
                title = "该分组/分类下暂无作品",
                subtitle = "请切换分类胶囊或返回「精选」查看其他分类",
                actionLabel = if (workVm.selectedGenre != null) "清除分类筛选" else "前往目录",
                icon = Icons.Default.Movie,
                modifier = Modifier.focusProperties { left = leftRailFocusRequester },
                onAction = {
                    if (workVm.selectedGenre != null) workVm.selectGenre(null)
                    else onSwitchToDirectory()
                }
            )
        }
        else -> {
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(cols),
                contentPadding = PaddingValues(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 36.dp),
                horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                verticalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(items, key = { _, w -> "work_${w.id}" }) { idx, work ->
                    val itemKey = "work_${work.id}"
                    TvWorkPosterCard(
                        work = work,
                        serverUrl = host.auth.activeServerUrl,
                        authToken = host.auth.tokenManager.token,
                        modifier = Modifier
                            .tvFocusItem(registry, itemKey)
                            .then(if (idx == 0) Modifier.focusRequester(firstFocusRequester) else Modifier)
                            .focusProperties { if (idx % cols == 0) left = leftRailFocusRequester },
                        onFocused = {
                            registry.markFocused(itemKey)
                            focusMemory.save(
                                TvFocusSnapshot(
                                    routeKey = routeKey,
                                    itemKey = itemKey,
                                    itemIndex = idx,
                                    firstVisibleIndex = gridState.firstVisibleItemIndex,
                                    scrollOffset = gridState.firstVisibleItemScrollOffset
                                )
                            )
                            if (idx >= items.size - cols * 2 && workVm.wallError == null) {
                                workVm.loadMoreWall()
                            }
                        },
                        onClick = { onOpenWorkDetail(work.id) }
                    )
                }

                if (items.size < workVm.totalWorks) {
                    item(span = { GridItemSpan(cols) }, key = "work_wall_more") {
                        TvPagingFooterButton(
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

@Composable
internal fun TvWorkPosterCard(
    work: VideoWorkSummaryDto,
    serverUrl: String,
    authToken: String? = null,
    modifier: Modifier = Modifier,
    onFocused: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val typography = TvTheme.typography
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val palette = PosterFallbackPalettes[kotlin.math.abs(work.id) % PosterFallbackPalettes.size]
    val fullPosterUrl = remember(serverUrl, work.posterUrl) {
        VideoWorkFormatter.resolveFullArtworkUrl(serverUrl, work.posterUrl)
    }
    val scoreBadge = remember(work.doubanScore, work.imdbScore, work.tmdbScore, work.compositeScore) {
        VideoWorkFormatter.preferredBadgeText(work)
    }
    val scoreColor = remember(work.doubanScore, work.imdbScore, work.tmdbScore) {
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
        VideoWorkFormatter.summarySubtitle(work)
    }

    TvFocusCard(
        onClick = onClick,
        onFocused = onFocused,
        modifier = modifier.fillMaxWidth()
    ) { isFocused ->
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f)
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                if (isFocused) palette.first.copy(alpha = 0.95f) else palette.first,
                                palette.second
                            )
                        )
                    )
            ) {
                if (!fullPosterUrl.isNullOrBlank()) {
                    val targetPx = remember(density) {
                        TvCoverSizing.computeTargetPx(
                            widthDp = 180f,
                            heightDp = 270f,
                            density = density,
                            maxLongEdgePx = 420
                        )
                    }
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(fullPosterUrl)
                            .apply {
                                if (!authToken.isNullOrBlank() && fullPosterUrl.startsWith(serverUrl.trimEnd('/'), ignoreCase = true)) {
                                    addHeader("Authorization", "Bearer $authToken")
                                }
                            }
                            .size(targetPx.widthPx, targetPx.heightPx)
                            .crossfade(false)
                            .build(),
                        contentDescription = work.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Movie,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.55f),
                            modifier = Modifier.size(36.dp)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = work.title,
                            style = typography.subtitle.copy(
                                color = Color.White.copy(alpha = 0.88f),
                                fontWeight = FontWeight.Bold
                            ),
                            maxLines = 3,
                            textAlign = TextAlign.Center,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Black.copy(alpha = 0.65f), Color.Transparent)
                            )
                        )
                )

                if (!topLeftBadge.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = Color.Black.copy(alpha = 0.72f),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.2f)),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                    ) {
                        Text(
                            text = topLeftBadge,
                            style = typography.badge.copy(color = Color.White),
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }

                if (!scoreBadge.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = scoreColor.copy(alpha = 0.92f),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                    ) {
                        Text(
                            text = scoreBadge,
                            style = typography.badge.copy(
                                color = Color.Black,
                                fontWeight = FontWeight.ExtraBold
                            ),
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (isFocused) TvColors.SurfaceFocused else TvColors.Surface)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = work.title.ifBlank { work.originalTitle ?: "未命名作品" },
                    style = typography.subtitle.copy(
                        color = TvColors.TextPrimary,
                        fontWeight = FontWeight.Bold
                    ),
                    minLines = 1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = typography.badge.copy(
                        color = TvColors.TextSecondary,
                        fontWeight = FontWeight.Normal
                    ),
                    minLines = 1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
