package com.maifeipin.webmusic.tv.ui.directories

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maifeipin.webmusic.core.network.DiscoverFileItemDto
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvEmptyOrErrorCard
import com.maifeipin.webmusic.tv.ui.components.TvLoadingPane
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.focus.TvFocusListRow
import com.maifeipin.webmusic.tv.ui.focus.TvFocusMemory
import com.maifeipin.webmusic.tv.ui.focus.TvFocusSnapshot
import com.maifeipin.webmusic.tv.ui.focus.TvRestoreListFocusEffect
import com.maifeipin.webmusic.tv.ui.focus.rememberTvItemFocusRegistry
import com.maifeipin.webmusic.tv.ui.focus.tvFocusItem
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.discover.DiscoverFormatting
import com.maifeipin.webmusic.ui.discover.DiscoverUiState
import com.maifeipin.webmusic.ui.discover.PinnedDiscoverDirectory

/**
 * TV「发现」实时 NAS 文件浏览器（阶段 3.2A-4）：
 * - 默认全宽紧凑列表，聚焦展示文件名、大小、修改时间；
 * - 突出「新」未入库文件，弱化已入库标识；0 字节/下载中文件清晰标注并禁止误播；
 * - 支持独立路径/排序/焦点记忆（与媒体库「目录」模式严格隔离）；
 * - 混合目录提供独立播放视频、播放音乐入口；已入库文件按菜单键可一键「定位到媒体库」。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvDiscoverPane(
    uiState: DiscoverUiState,
    pinnedDirectories: List<PinnedDiscoverDirectory>,
    isCurrentPinned: Boolean,
    focusMemory: TvFocusMemory,
    activeZone: TvDirectoryFocusZone,
    activeOverlay: TvDirectoryOverlay,
    isVideoPlayerActive: Boolean,
    restoreToken: Long,
    toolbarFirstRequester: FocusRequester,
    topBarFocusRequester: FocusRequester,
    onZoneChanged: (TvDirectoryFocusZone) -> Unit,
    onLeftBoundary: () -> Unit,
    onRefresh: () -> Unit,
    onCycleSort: () -> Unit,
    onToggleOnlyUnindexed: () -> Unit,
    onSyncDirectory: () -> Unit,
    onTogglePinCurrent: () -> Unit,
    onOpenPinnedDialog: () -> Unit,
    onOpenPinnedShortcut: (PinnedDiscoverDirectory) -> Unit,
    onDismissNotice: () -> Unit,
    onClickItem: (DiscoverFileItemDto) -> Unit,
    onPlayFirstVideo: (DiscoverFileItemDto) -> Unit,
    onPlayFirstAudio: (DiscoverFileItemDto) -> Unit,
    onItemMenu: (DiscoverFileItemDto) -> Unit,
    onFocusedItemKeyChanged: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val typography = TvTheme.typography
    val listState = rememberLazyListState()
    val itemRegistry = rememberTvItemFocusRegistry()
    val routeKey = remember(uiState.location.stableKey, uiState.sortMode) {
        "tv_discover_${uiState.location.stableKey}_${uiState.sortMode.storageKey}"
    }

    val displayItems = uiState.visibleItems
    val itemKeys = remember(displayItems) {
        displayItems.map { "disc_${it.sourceId}_${it.path}" }
    }

    val playableVideos = remember(uiState.items) {
        uiState.items.filter { it.isVideoFile() && !it.isZeroSize }
    }
    val playableAudios = remember(uiState.items) {
        uiState.items.filter { it.isAudioFile() && !it.isZeroSize }
    }

    val allowRestore = TvDirectoryFocusRules.shouldRestoreContentBodyFocus(
        activeZone = activeZone,
        isVideoPlayerActive = isVideoPlayerActive,
        activeOverlay = activeOverlay
    ) && !uiState.isLoading && itemKeys.isNotEmpty()

    TvRestoreListFocusEffect(
        restoreToken = restoreToken,
        listState = listState,
        itemKeys = itemKeys,
        snapshot = focusMemory.get(routeKey),
        explicitTargetKey = uiState.lastFocusedItemKey?.let { key ->
            val wrapped = if (key.startsWith("disc_")) key else "disc_$key"
            if (wrapped in itemKeys) wrapped else null
        },
        registry = itemRegistry,
        fallbackRequester = toolbarFirstRequester,
        enabled = allowRestore
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .focusGroup(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // ==================== 1. 精简 4~6 项发现工具栏 ====================
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { if (it.hasFocus) onZoneChanged(TvDirectoryFocusZone.CONTENT_TOOLBAR) },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            item(key = "disc_tb_refresh") {
                TvActionChip(
                    label = "刷新",
                    icon = Icons.Default.Refresh,
                    modifier = Modifier
                        .focusRequester(toolbarFirstRequester)
                        .focusProperties { up = topBarFocusRequester }
                        .onPreviewKeyEvent { ev ->
                            if (ev.key == Key.DirectionLeft && ev.type == KeyEventType.KeyDown) {
                                onLeftBoundary()
                                true
                            } else false
                        },
                    onClick = onRefresh
                )
            }

            item(key = "disc_tb_sort") {
                TvActionChip(
                    label = uiState.sortMode.label,
                    icon = Icons.AutoMirrored.Filled.Sort,
                    selected = true,
                    modifier = Modifier.focusProperties { up = topBarFocusRequester },
                    onClick = onCycleSort
                )
            }

            if (!uiState.location.isRootOverview) {
                item(key = "disc_tb_unindexed") {
                    TvActionChip(
                        label = if (uiState.onlyUnindexed) "仅新 (${uiState.newUnindexedCount})" else "仅新",
                        selected = uiState.onlyUnindexed,
                        modifier = Modifier.focusProperties { up = topBarFocusRequester },
                        onClick = onToggleOnlyUnindexed
                    )
                }

                item(key = "disc_tb_sync") {
                    TvActionChip(
                        label = if (uiState.isSyncing) "同步中..." else "同步本目录",
                        icon = Icons.Default.CloudSync,
                        enabled = !uiState.isSyncing,
                        modifier = Modifier.focusProperties { up = topBarFocusRequester },
                        onClick = onSyncDirectory
                    )
                }

                item(key = "disc_tb_pin") {
                    TvActionChip(
                        label = if (isCurrentPinned) "已收藏" else "收藏",
                        icon = if (isCurrentPinned) Icons.Default.Star else Icons.Default.PushPin,
                        selected = isCurrentPinned,
                        modifier = Modifier.focusProperties { up = topBarFocusRequester },
                        onClick = onTogglePinCurrent
                    )
                }
            }

            if (pinnedDirectories.isNotEmpty()) {
                item(key = "disc_tb_pinned_list") {
                    TvActionChip(
                        label = "常用 (${pinnedDirectories.size})",
                        icon = Icons.Default.Star,
                        modifier = Modifier.focusProperties { up = topBarFocusRequester },
                        onClick = onOpenPinnedDialog
                    )
                }
            }

            if (playableVideos.isNotEmpty()) {
                item(key = "disc_tb_play_v") {
                    TvFocusButton(
                        text = "播放视频 ${playableVideos.size}",
                        isPrimary = true,
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null,
                                tint = Color.Black,
                                modifier = Modifier.size(20.dp)
                            )
                        },
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
                        modifier = Modifier.focusProperties { up = topBarFocusRequester },
                        onClick = { onPlayFirstVideo(playableVideos.first()) }
                    )
                }
            }

            if (playableAudios.isNotEmpty()) {
                item(key = "disc_tb_play_a") {
                    TvActionChip(
                        label = "播放音乐 ${playableAudios.size}",
                        icon = Icons.Default.MusicNote,
                        selected = true,
                        modifier = Modifier.focusProperties { up = topBarFocusRequester },
                        onClick = { onPlayFirstAudio(playableAudios.first()) }
                    )
                }
            }
        }

        // ==================== 2. 发现根快捷收藏条（如 Download / hdsky） ====================
        if (uiState.location.isRootOverview && pinnedDirectories.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                item(key = "disc_pin_lbl") {
                    Text(
                        text = "常用发现：",
                        style = typography.subtitle.copy(color = TvColors.TextMuted)
                    )
                }
                items(pinnedDirectories, key = { "disc_quick_${it.stableKey}" }) { pinned ->
                    TvActionChip(
                        label = pinned.displayName,
                        icon = Icons.Default.Star,
                        onClick = { onOpenPinnedShortcut(pinned) }
                    )
                }
            }
        }

        // ==================== 3. 状态/同步/登记提示条 ====================
        uiState.statusNotice?.let { notice ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = TvColors.SurfaceSelected,
                border = BorderStroke(1.dp, TvColors.AccentGreen.copy(alpha = 0.55f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = null,
                        tint = TvColors.AccentGreen,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = notice,
                        style = typography.subtitle.copy(color = TvColors.TextPrimary),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TvActionChip(label = "知道了", onClick = onDismissNotice)
                }
            }
        }

        // ==================== 4. 实时 NAS 文件列表主区 ====================
        val loadingAnchor = remember { FocusRequester() }
        LaunchedEffect(uiState.isLoading, activeZone, activeOverlay, isVideoPlayerActive) {
            if (uiState.isLoading && uiState.items.isEmpty() &&
                TvDirectoryFocusRules.shouldRestoreContentBodyFocus(activeZone, isVideoPlayerActive, activeOverlay)
            ) {
                runCatching { loadingAnchor.requestFocus() }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onFocusChanged { if (it.hasFocus) onZoneChanged(TvDirectoryFocusZone.CONTENT_BODY) }
        ) {
            when {
                uiState.isLoading && uiState.items.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .focusRequester(loadingAnchor)
                            .focusable()
                    ) {
                        TvLoadingPane("正在实时读取 NAS 目录...")
                    }
                }

                uiState.error != null && uiState.items.isEmpty() -> {
                    TvEmptyOrErrorCard(
                        title = "读取实时目录失败",
                        subtitle = uiState.error ?: "请检查 NAS 连接或网络状态",
                        actionLabel = "重试",
                        isError = true,
                        icon = Icons.Default.Refresh,
                        onAction = onRefresh
                    )
                }

                displayItems.isEmpty() -> {
                    TvEmptyOrErrorCard(
                        title = if (uiState.location.isRootOverview) "暂无可用扫描源" else if (uiState.onlyUnindexed) "本目录没有未入库的新文件" else "此目录暂无媒体或子目录",
                        subtitle = if (uiState.location.isRootOverview) {
                            "请先在 Web 管理台配置 NAS 扫描源"
                        } else if (uiState.onlyUnindexed) {
                            "可关闭「仅新」查看全部已入库媒体"
                        } else {
                            "临时下载文件（.part / .!qB / .tmp）及回收站已自动隐藏"
                        },
                        actionLabel = if (uiState.onlyUnindexed) "显示全部" else "刷新",
                        icon = Icons.Default.Explore,
                        onAction = { if (uiState.onlyUnindexed) onToggleOnlyUnindexed() else onRefresh() }
                    )
                }

                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = 4.dp, bottom = 44.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (uiState.error != null) {
                            item(key = "disc_inline_err") {
                                TvEmptyOrErrorCard(
                                    title = "刷新异常",
                                    subtitle = uiState.error ?: "网络异常",
                                    actionLabel = "重试",
                                    isError = true,
                                    icon = Icons.Default.Refresh,
                                    onAction = onRefresh
                                )
                            }
                        }

                        itemsIndexed(
                            items = displayItems,
                            key = { _, it -> "disc_${it.sourceId}_${it.path}" }
                        ) { idx, item ->
                            val itemKey = "disc_${item.sourceId}_${item.path}"
                            val isPreparing = uiState.preparingPath != null && uiState.preparingPath == item.path
                            TvDiscoverFileRow(
                                item = item,
                                isRootOverview = uiState.location.isRootOverview,
                                isPreparing = isPreparing,
                                modifier = Modifier
                                    .tvFocusItem(itemRegistry, itemKey)
                                    .onPreviewKeyEvent { ev ->
                                        if (ev.key == Key.DirectionLeft && ev.type == KeyEventType.KeyDown) {
                                            onLeftBoundary()
                                            true
                                        } else false
                                    },
                                onFocused = {
                                    focusMemory.save(
                                        TvFocusSnapshot(
                                            routeKey = routeKey,
                                            itemKey = itemKey,
                                            itemIndex = idx,
                                            firstVisibleIndex = listState.firstVisibleItemIndex,
                                            scrollOffset = listState.firstVisibleItemScrollOffset
                                        )
                                    )
                                    onFocusedItemKeyChanged(itemKey)
                                },
                                onMenuAction = { onItemMenu(item) },
                                onClick = { onClickItem(item) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvDiscoverFileRow(
    item: DiscoverFileItemDto,
    isRootOverview: Boolean,
    isPreparing: Boolean,
    modifier: Modifier = Modifier,
    onFocused: () -> Unit,
    onMenuAction: () -> Unit,
    onClick: () -> Unit
) {
    val typography = TvTheme.typography
    val isFolder = item.isDirectory()
    val isVideo = item.isVideoFile()
    val isAudio = item.isAudioFile()
    val isIndexed = item.isIndexed()
    val isNewMedia = !isFolder && (isVideo || isAudio) && !isIndexed && !item.isZeroSize

    val sizeText = remember(item.sizeBytes) { DiscoverFormatting.formatSize(item.sizeBytes) }
    val timeText = remember(item.lastModifiedUtc) { DiscoverFormatting.formatModifiedTime(item.lastModifiedUtc) }

    val leadingIcon = when {
        isRootOverview -> Icons.Default.Storage
        isFolder -> Icons.Default.Folder
        isVideo -> Icons.Default.Movie
        isAudio -> Icons.Default.MusicNote
        else -> Icons.AutoMirrored.Filled.InsertDriveFile
    }
    val iconTint = when {
        item.isZeroSize -> TvColors.TextMuted
        isRootOverview -> TvColors.AccentGreen
        isFolder -> TvColors.WarningAmber
        isVideo -> TvColors.AccentGreen
        isAudio -> Color(0xFF4FC3F7)
        else -> TvColors.TextMuted
    }

    TvFocusListRow(
        onClick = onClick,
        onFocused = onFocused,
        onMenuAction = onMenuAction,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
    ) { isFocused ->
        if (isPreparing) {
            CircularProgressIndicator(
                color = TvColors.AccentGreen,
                strokeWidth = 2.5.dp,
                modifier = Modifier.size(24.dp)
            )
        } else {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(26.dp)
            )
        }

        Spacer(modifier = Modifier.width(14.dp))

        Text(
            text = item.name,
            style = typography.cardTitle.copy(
                color = when {
                    item.isZeroSize -> TvColors.TextMuted
                    isFocused -> TvColors.TextPrimary
                    else -> TvColors.TextPrimary.copy(alpha = 0.92f)
                },
                fontWeight = if (isFocused || isFolder) FontWeight.SemiBold else FontWeight.Normal
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )

        Spacer(modifier = Modifier.width(12.dp))

        if (sizeText.isNotEmpty() && !isFolder) {
            Text(
                text = sizeText,
                style = typography.subtitle.copy(color = TvColors.TextSecondary),
                maxLines = 1
            )
            Spacer(modifier = Modifier.width(14.dp))
        }

        if (timeText.isNotEmpty()) {
            Text(
                text = timeText,
                style = typography.subtitle.copy(color = TvColors.TextMuted),
                maxLines = 1
            )
            Spacer(modifier = Modifier.width(10.dp))
        }

        when {
            item.isZeroSize -> {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = TvColors.Surface,
                    border = BorderStroke(1.dp, TvColors.SubtleBorder)
                ) {
                    Text(
                        text = "下载中",
                        style = typography.badge.copy(color = TvColors.TextMuted),
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            }
            isNewMedia -> {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = TvColors.AccentGreen
                ) {
                    Text(
                        text = "新",
                        style = typography.badge.copy(
                            color = Color.Black,
                            fontWeight = FontWeight.Bold
                        ),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
            isIndexed && !isFolder && item.isPendingMetadata -> {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = TvColors.Surface,
                    border = BorderStroke(1.dp, TvColors.AccentGreen.copy(alpha = 0.45f))
                ) {
                    Text(
                        text = "补齐中",
                        style = typography.badge.copy(color = TvColors.AccentGreen),
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            }
            // 已完整入库文件弱化标识，避免与「新」争抢视觉注意力
            else -> Unit
        }
    }
}
