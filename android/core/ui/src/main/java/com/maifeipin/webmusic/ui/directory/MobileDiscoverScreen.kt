package com.maifeipin.webmusic.ui.directory

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maifeipin.webmusic.core.directory.DiscoverStateStore
import com.maifeipin.webmusic.core.network.DiscoverFileItemDto
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.ui.components.EmptyStateView
import com.maifeipin.webmusic.ui.components.ErrorRetryView
import com.maifeipin.webmusic.ui.components.InlineErrorBanner
import com.maifeipin.webmusic.ui.components.LoadingStateView
import com.maifeipin.webmusic.ui.discover.DeferredDiscoverMediaTarget
import com.maifeipin.webmusic.ui.discover.DiscoverDeferredPlaylistPlan
import com.maifeipin.webmusic.ui.discover.DiscoverFormatting
import com.maifeipin.webmusic.ui.discover.DiscoverLocation
import com.maifeipin.webmusic.ui.discover.DiscoverShareLinkBuilder
import com.maifeipin.webmusic.ui.discover.DiscoverViewModel
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary
import kotlinx.coroutines.launch

/**
 * 手机端「发现」实时 NAS 文件浏览器（阶段 3.2A-4）：
 * - 实时读取授权扫描源下的最新目录与文件，无需等待全盘扫描即可点播新下载的音视频；
 * - 默认按「最新修改 ↓」排序，突出「新」未入库文件并自动过滤临时下载文件；
 * - 支持手机文件公网有效期分享链接（1 小时 / 24 小时默认 / 7 天），强制使用配置的公网 HTTPS 地址并需用户确认；
 * - 支持「同步本目录」、常用发现目录收藏以及已入库文件一键「定位到媒体库」。
 */
@Composable
fun MobileDiscoverScreen(
    discoverViewModel: DiscoverViewModel,
    tokenManager: TokenManager,
    onClose: () -> Unit,
    onPlayDiscoveredVideoPlan: (
        plan: DiscoverDeferredPlaylistPlan,
        onResolveDeferred: suspend (DeferredDiscoverMediaTarget) -> Result<MediaFileDto>,
        onPlaybackExited: (mediaId: Int, playedSeconds: Double) -> Unit
    ) -> Unit,
    onPlayDiscoveredAudioSeed: (List<MediaFileDto>, Int) -> Unit,
    onLocateInLibrary: (DiscoverFileItemDto) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session = remember(discoverViewModel) {
        discoverViewModel.sessionFor(DiscoverStateStore.SCOPE_MOBILE_DISCOVER)
    }
    val uiState = session.uiState
    val pinnedDirs = discoverViewModel.pinnedDirectories
    val isCurrentPinned = discoverViewModel.isPinned(uiState.location)
    val listState = rememberLazyListState()

    var actionItem by remember { mutableStateOf<DiscoverFileItemDto?>(null) }
    var shareTargetItem by remember { mutableStateOf<DiscoverFileItemDto?>(null) }

    LaunchedEffect(tokenManager.token, tokenManager.activeServerUrl) {
        if (!tokenManager.token.isNullOrBlank()) {
            discoverViewModel.refreshPinned()
            session.ensureInitialized()
        }
    }

    fun handleBack() {
        if (!session.navigateUpOrBack()) {
            onClose()
        }
    }

    BackHandler {
        handleBack()
    }

    fun playVideoItem(item: DiscoverFileItemDto) {
        scope.launch {
            val res = session.prepareVideoPlaybackPlan(item)
            res.onSuccess { plan ->
                onPlayDiscoveredVideoPlan(
                    plan,
                    { target -> session.resolveDeferredEpisode(target) },
                    { mediaId, playedSeconds -> session.notifyPlaybackExited(mediaId, playedSeconds) }
                )
            }.onFailure { err ->
                Toast.makeText(context, err.message ?: "无法播放该文件", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun playAudioItem(item: DiscoverFileItemDto) {
        scope.launch {
            val res = session.prepareAudioPlaybackSeed(item)
            res.onSuccess { (songs, idx) ->
                onPlayDiscoveredAudioSeed(songs, idx)
            }.onFailure { err ->
                Toast.makeText(context, err.message ?: "无法播放该音频", Toast.LENGTH_SHORT).show()
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
    ) {
        // 1. 顶部栏：返回 + 标题 + 收藏 + 刷新 + 关闭
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { handleBack() }) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回",
                    tint = Color.White
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (uiState.location.isRootOverview) "发现 · 实时 NAS" else uiState.location.displayName,
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!uiState.location.isRootOverview) {
                    Text(
                        text = buildString {
                            append(uiState.location.sourceName ?: "扫描源")
                            if (uiState.location.normalizedPath.isNotEmpty()) {
                                append(" / ")
                                append(uiState.location.normalizedPath)
                            }
                        },
                        color = Color.Gray,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (!uiState.location.isRootOverview) {
                IconButton(
                    onClick = {
                        val pinned = discoverViewModel.togglePin(uiState.location)
                        Toast.makeText(
                            context,
                            if (pinned) "已收藏常用发现目录" else "已取消收藏",
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(
                        imageVector = if (isCurrentPinned) Icons.Default.Star else Icons.Default.StarOutline,
                        contentDescription = if (isCurrentPinned) "取消收藏" else "收藏发现目录",
                        tint = if (isCurrentPinned) Color(0xFFFFC107) else Color.LightGray,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            IconButton(
                onClick = { session.refresh() },
                modifier = Modifier.size(38.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "刷新",
                    tint = Color.LightGray,
                    modifier = Modifier.size(20.dp)
                )
            }
            IconButton(
                onClick = onClose,
                modifier = Modifier.size(38.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "返回目录库",
                    tint = Color.LightGray,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // 2. 横滑面包屑
        val crumbs = remember(uiState.location) { uiState.location.breadcrumbs() }
        if (crumbs.isNotEmpty()) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                item(key = "mob_disc_root") {
                    Text(
                        text = "全部源",
                        color = GreenPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { session.openLocation(DiscoverLocation(), pushHistory = true) }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    )
                }
                itemsIndexed(crumbs, key = { idx, c -> "mbc_${idx}_${c.stableKey}" }) { idx, seg ->
                    val isLast = idx == crumbs.lastIndex
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.ChevronRight,
                            contentDescription = null,
                            tint = Color.Gray,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = seg.displayName,
                            color = if (isLast) Color.White else GreenPrimary,
                            fontSize = 12.sp,
                            fontWeight = if (isLast) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = !isLast) { session.openLocation(seg, pushHistory = true) }
                                .padding(horizontal = 6.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }

        // 3. 排序 + 同步本目录操作条
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                color = GreenPrimary.copy(alpha = 0.14f),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, GreenPrimary.copy(alpha = 0.45f)),
                modifier = Modifier.clickable { session.cycleSortMode() }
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
                        text = uiState.sortMode.label,
                        color = GreenPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (!uiState.location.isRootOverview) {
                Surface(
                    color = if (uiState.onlyUnindexed) GreenPrimary else DarkSurface,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, if (uiState.onlyUnindexed) GreenPrimary else Color(0xFF2E2E2E)),
                    modifier = Modifier.clickable { session.toggleOnlyUnindexed() }
                ) {
                    Text(
                        text = if (uiState.onlyUnindexed) "仅新 (${uiState.newUnindexedCount})" else "仅新",
                        color = if (uiState.onlyUnindexed) Color.Black else Color.LightGray,
                        fontSize = 12.sp,
                        fontWeight = if (uiState.onlyUnindexed) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }

                Surface(
                    color = DarkSurface,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Color(0xFF2E2E2E)),
                    modifier = Modifier.clickable(enabled = !uiState.isSyncing) {
                        session.syncCurrentDirectory { res ->
                            res.onSuccess { resp ->
                                Toast.makeText(
                                    context,
                                    "已登记 ${resp.registeredCount} 个新文件（已有 ${resp.alreadyIndexedCount} 个）",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }.onFailure { err ->
                                Toast.makeText(context, "同步失败：${err.message ?: "请重试"}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (uiState.isSyncing) {
                            CircularProgressIndicator(
                                color = GreenPrimary,
                                strokeWidth = 1.8.dp,
                                modifier = Modifier.size(13.dp)
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.CloudSync,
                                contentDescription = null,
                                tint = Color.LightGray,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                        Text(
                            text = if (uiState.isSyncing) "同步中..." else "同步本目录",
                            color = Color.White,
                            fontSize = 12.sp
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.weight(1f))
            if (uiState.items.isNotEmpty()) {
                val newCount = remember(uiState.items) {
                    uiState.items.count { !it.isDirectory() && (it.isVideoFile() || it.isAudioFile()) && !it.isIndexed() && !it.isZeroSize }
                }
                Text(
                    text = if (newCount > 0) "${uiState.items.size} 项 · $newCount 新" else "${uiState.items.size} 项",
                    color = if (newCount > 0) GreenPrimary else Color.Gray,
                    fontSize = 11.sp
                )
            }
        }

        // 4. 根总览快捷收藏发现目录
        if (uiState.location.isRootOverview && pinnedDirs.isNotEmpty()) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
                contentPadding = PaddingValues(horizontal = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(pinnedDirs, key = { "mpin_${it.stableKey}" }) { pinned ->
                    Surface(
                        color = DarkSurface,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, Color(0xFF333333)),
                        modifier = Modifier.clickable {
                            session.openLocation(
                                DiscoverLocation(
                                    sourceId = pinned.sourceId,
                                    sourceName = pinned.sourceName,
                                    path = pinned.normalizedPath
                                ),
                                pushHistory = true
                            )
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Star,
                                contentDescription = null,
                                tint = Color(0xFFFFC107),
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = pinned.displayName,
                                color = Color.White,
                                fontSize = 12.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        uiState.statusNotice?.let { notice ->
            Surface(
                color = GreenPrimary.copy(alpha = 0.14f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = notice,
                        color = Color.White,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { session.clearStatusNotice() },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "关闭提示",
                            tint = Color.LightGray,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }
        }

        HorizontalDivider(color = Color(0xFF222222))

        // 5. 列表主体
        val displayItems = uiState.visibleItems
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                uiState.isLoading && uiState.items.isEmpty() -> LoadingStateView()
                uiState.error != null && uiState.items.isEmpty() -> ErrorRetryView(
                    message = uiState.error!!,
                    onRetry = { session.refresh() }
                )
                displayItems.isEmpty() -> EmptyStateView(
                    message = if (uiState.location.isRootOverview) {
                        "暂无可用扫描源\n请先在服务端配置 NAS 扫描源"
                    } else if (uiState.onlyUnindexed) {
                        "本目录没有未入库的新文件\n可关闭「仅新」查看全部媒体"
                    } else {
                        "当前目录暂无可见文件\n临时下载文件与回收站已自动过滤"
                    },
                    actionLabel = if (uiState.onlyUnindexed) "显示全部" else "刷新",
                    onAction = { if (uiState.onlyUnindexed) session.toggleOnlyUnindexed() else session.refresh() }
                )
                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 28.dp)
                    ) {
                        uiState.error?.let { err ->
                            item(key = "mob_disc_err") {
                                InlineErrorBanner(message = err, onRetry = { session.refresh() })
                            }
                        }
                        items(
                            items = displayItems,
                            key = { "md_${it.sourceId}_${it.path}" }
                        ) { item ->
                            MobileDiscoverRow(
                                item = item,
                                isRootOverview = uiState.location.isRootOverview,
                                isPreparing = uiState.preparingPath != null && uiState.preparingPath == item.path,
                                onClick = {
                                    when {
                                        item.isDirectory() -> session.openItemDirectory(item)
                                        item.isZeroSize -> Toast.makeText(
                                            context,
                                            "文件大小为 0（可能仍在下载中），暂无法播放",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        item.isVideoFile() -> playVideoItem(item)
                                        item.isAudioFile() -> playAudioItem(item)
                                        else -> actionItem = item
                                    }
                                },
                                onMoreClick = { actionItem = item }
                            )
                        }
                    }
                }
            }
        }
    }

    // 单文件操作菜单（分享链接 / 定位到媒体库 / 播放）
    actionItem?.let { target ->
        AlertDialog(
            onDismissRequest = { actionItem = null },
            containerColor = DarkSurface,
            title = {
                Text(
                    text = target.name,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!target.isDirectory()) {
                        if (target.isVideoFile() && !target.isZeroSize) {
                            TextButton(
                                onClick = {
                                    actionItem = null
                                    playVideoItem(target)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = if (target.isIndexed()) "立即播放视频" else "立即播放（快速登记入库）",
                                    color = GreenPrimary,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        } else if (target.isAudioFile() && !target.isZeroSize) {
                            TextButton(
                                onClick = {
                                    actionItem = null
                                    playAudioItem(target)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = if (target.isIndexed()) "立即播放音频" else "立即播放（快速登记入库）",
                                    color = GreenPrimary,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }

                        TextButton(
                            onClick = {
                                actionItem = null
                                shareTargetItem = target
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("分享公网下载链接...", color = Color.White, modifier = Modifier.fillMaxWidth())
                        }

                        if (target.isIndexed()) {
                            TextButton(
                                onClick = {
                                    actionItem = null
                                    onLocateInLibrary(target)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("定位到媒体库目录", color = Color.White, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    } else {
                        val loc = DiscoverLocation(
                            sourceId = target.sourceId,
                            sourceName = if (uiState.location.isRootOverview) target.name else uiState.location.sourceName,
                            path = if (uiState.location.isRootOverview) "" else target.path
                        )
                        val pinned = discoverViewModel.isPinned(loc)
                        TextButton(
                            onClick = {
                                actionItem = null
                                val nowPinned = discoverViewModel.togglePin(loc)
                                Toast.makeText(
                                    context,
                                    if (nowPinned) "已收藏常用发现目录" else "已取消收藏",
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = if (pinned) "取消收藏发现目录" else "收藏为常用发现目录",
                                color = Color.White,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { actionItem = null }) {
                    Text("取消", color = Color.Gray)
                }
            }
        )
    }

    // 公网有效期分享链接确认弹窗（显式预览文件名 + 有效期 + 公网域名校验，用户主动点击后才生成）
    shareTargetItem?.let { item ->
        MobileShareFileDialog(
            item = item,
            configuredPublicServerUrl = tokenManager.serverUrl,
            onGenerateShare = { hours -> session.createPublicShareLink(item, hours) },
            onDismiss = { shareTargetItem = null }
        )
    }
}

@Composable
private fun MobileDiscoverRow(
    item: DiscoverFileItemDto,
    isRootOverview: Boolean,
    isPreparing: Boolean,
    onClick: () -> Unit,
    onMoreClick: () -> Unit
) {
    val isFolder = item.isDirectory()
    val isVideo = item.isVideoFile()
    val isAudio = item.isAudioFile()
    val isIndexed = item.isIndexed()
    val isNewMedia = !isFolder && (isVideo || isAudio) && !isIndexed && !item.isZeroSize

    val sizeText = remember(item.sizeBytes) { DiscoverFormatting.formatSize(item.sizeBytes) }
    val timeText = remember(item.lastModifiedUtc) { DiscoverFormatting.formatModifiedTime(item.lastModifiedUtc) }
    val subtitle = remember(sizeText, timeText, isFolder, isIndexed, item.isZeroSize) {
        buildList {
            if (!isFolder && sizeText.isNotEmpty()) add(sizeText)
            if (timeText.isNotEmpty()) add(timeText)
            if (item.isZeroSize) add("下载中/0 字节")
        }.joinToString(" · ")
    }

    val icon = when {
        isRootOverview -> Icons.Default.Storage
        isFolder -> Icons.Default.Folder
        isVideo -> Icons.Default.Movie
        isAudio -> Icons.Default.MusicNote
        else -> Icons.AutoMirrored.Filled.InsertDriveFile
    }
    val tint = when {
        item.isZeroSize -> Color.Gray
        isRootOverview -> GreenPrimary
        isFolder -> Color(0xFFFFCA28)
        isVideo -> GreenPrimary
        isAudio -> Color(0xFF4FC3F7)
        else -> Color.LightGray
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(tint.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center
        ) {
            if (isPreparing) {
                CircularProgressIndicator(
                    color = GreenPrimary,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(20.dp)
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = item.name,
                    color = if (item.isZeroSize) Color.Gray else Color.White,
                    fontSize = 14.sp,
                    fontWeight = if (isFolder) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (isNewMedia) {
                    Surface(
                        color = GreenPrimary,
                        shape = RoundedCornerShape(4.dp)
                    ) {
                        Text(
                            text = "新",
                            color = Color.Black,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                        )
                    }
                } else if (isIndexed && !isFolder && item.isPendingMetadata) {
                    Surface(
                        color = DarkSurface,
                        shape = RoundedCornerShape(4.dp),
                        border = BorderStroke(1.dp, GreenPrimary.copy(alpha = 0.45f))
                    ) {
                        Text(
                            text = "补齐中",
                            color = GreenPrimary,
                            fontSize = 10.sp,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                        )
                    }
                }
            }
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    color = Color.Gray,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (isFolder) {
            IconButton(onClick = onMoreClick, modifier = Modifier.size(34.dp)) {
                Icon(
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = "目录操作",
                    tint = Color.Gray,
                    modifier = Modifier.size(18.dp)
                )
            }
        } else {
            IconButton(onClick = onMoreClick, modifier = Modifier.size(34.dp)) {
                Icon(
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = "更多与分享",
                    tint = Color.LightGray,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
    HorizontalDivider(color = Color(0xFF1E1E1E), modifier = Modifier.padding(start = 66.dp))
}

/**
 * 手机端文件公网有效期分享弹窗（严格遵循安全契约）：
 * - 强制使用设置的公网服务器地址（绝不取当前局域网直连地址，绝不硬编码域名）；
 * - 分享前清晰预览文件名称、大小与有效期（1 小时 / 24 小时默认 / 7 天），由用户主动点击后生成；
 * - 绝不在日志中打印完整分享令牌。
 */
@Composable
private fun MobileShareFileDialog(
    item: DiscoverFileItemDto,
    configuredPublicServerUrl: String,
    onGenerateShare: suspend (expiresInHours: Int) -> Result<Pair<String, com.maifeipin.webmusic.core.network.CreateFileShareResponse>>,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedHours by remember { mutableIntStateOf(24) }
    var isGenerating by remember { mutableStateOf(false) }
    var generatedUrl by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val isLanOnlyConfig = remember(configuredPublicServerUrl) {
        configuredPublicServerUrl.isBlank() || DiscoverShareLinkBuilder.isPrivateLanHost(configuredPublicServerUrl)
    }
    val sizeText = remember(item.sizeBytes) { DiscoverFormatting.formatSize(item.sizeBytes) }

    AlertDialog(
        onDismissRequest = { if (!isGenerating) onDismiss() },
        containerColor = DarkSurface,
        title = {
            Text(
                text = "分享公网播放 / 下载链接",
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // 文件名称与大小预览
                Surface(
                    color = DarkBackground,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, Color(0xFF2B2B2B)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = item.name,
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        val meta = buildList {
                            if (sizeText.isNotEmpty()) add(sizeText)
                            add("公网入口：${configuredPublicServerUrl.trimEnd('/')}")
                        }.joinToString(" · ")
                        Text(
                            text = meta,
                            color = Color.Gray,
                            fontSize = 11.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (isLanOnlyConfig) {
                    Text(
                        text = "当前配置的服务器地址为内网/局域网地址，外部设备无法打开。请先在「我的 → 服务器设置」中配置公网 HTTPS 域名后再生成分享链接。",
                        color = Color(0xFFFF6E6E),
                        fontSize = 12.sp
                    )
                } else if (generatedUrl == null) {
                    Text(
                        text = "选择分享有效期：",
                        color = Color.LightGray,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DiscoverShareLinkBuilder.EXPIRY_OPTIONS_HOURS.forEach { hours ->
                            val selected = selectedHours == hours
                            Surface(
                                color = if (selected) GreenPrimary.copy(alpha = 0.16f) else DarkBackground,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) GreenPrimary else Color(0xFF2E2E2E)
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !isGenerating) { selectedHours = hours }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(
                                        selected = selected,
                                        onClick = { if (!isGenerating) selectedHours = hours },
                                        colors = RadioButtonDefaults.colors(selectedColor = GreenPrimary)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = DiscoverShareLinkBuilder.expiryLabel(hours),
                                        color = if (selected) GreenPrimary else Color.White,
                                        fontSize = 13.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        text = "链接已生成（有效期：${DiscoverShareLinkBuilder.expiryLabel(selectedHours)}）：",
                        color = GreenPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Surface(
                        color = DarkBackground,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, GreenPrimary.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = generatedUrl!!,
                            color = Color.LightGray,
                            fontSize = 11.sp,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("WebMusic Share", generatedUrl))
                                Toast.makeText(context, "已复制公网分享链接", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("复制", fontSize = 13.sp)
                        }
                        Button(
                            onClick = {
                                val shareText = "${item.name}\n${generatedUrl!!}\n（有效期：${DiscoverShareLinkBuilder.expiryLabel(selectedHours)}）"
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_SUBJECT, item.name)
                                    putExtra(Intent.EXTRA_TEXT, shareText)
                                }
                                context.startActivity(Intent.createChooser(sendIntent, "分享文件链接"))
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary, contentColor = Color.Black),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("系统分享", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                errorMsg?.let { err ->
                    Text(
                        text = err,
                        color = Color(0xFFFF6E6E),
                        fontSize = 12.sp
                    )
                }
            }
        },
        confirmButton = {
            if (generatedUrl == null) {
                Button(
                    enabled = !isGenerating && !isLanOnlyConfig,
                    onClick = {
                        isGenerating = true
                        errorMsg = null
                        scope.launch {
                            val res = onGenerateShare(selectedHours)
                            isGenerating = false
                            res.onSuccess { (url, _) ->
                                generatedUrl = url
                            }.onFailure { err ->
                                errorMsg = err.message ?: "生成分享链接失败，请重试"
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary, contentColor = Color.Black)
                ) {
                    if (isGenerating) {
                        CircularProgressIndicator(
                            color = Color.Black,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text(if (isGenerating) "生成中..." else "生成链接")
                }
            } else {
                TextButton(onClick = onDismiss) {
                    Text("完成", color = GreenPrimary, fontWeight = FontWeight.Bold)
                }
            }
        },
        dismissButton = {
            if (generatedUrl == null) {
                TextButton(enabled = !isGenerating, onClick = onDismiss) {
                    Text("取消", color = Color.Gray)
                }
            }
        }
    )
}
