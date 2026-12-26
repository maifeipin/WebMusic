package com.maifeipin.webmusic.tv.ui.directories

import android.os.SystemClock
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvEmptyOrErrorCard
import com.maifeipin.webmusic.tv.ui.components.TvLoadingPane
import com.maifeipin.webmusic.tv.ui.focus.TvFocusDefaults
import com.maifeipin.webmusic.tv.ui.focus.TvItemFocusRegistry
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.directory.DirectoryBrowserUiState
import com.maifeipin.webmusic.ui.directory.DirectoryMediaFilter
import com.maifeipin.webmusic.ui.directory.DirectoryTreeHelpers
import com.maifeipin.webmusic.ui.directory.VisibleTreeRow
import kotlinx.coroutines.launch

/**
 * TV 左侧可独立滚动 NAS 目录树栏：
 * - 顶部固定 [全部 / 视频 / 音乐] 三档媒体类型切换；
 * - 阶梯封顶缩进（0..96dp）+ 8层以上 L8/L9/L10 层级徽标，兼顾 10 层 178 字符超长路径；
 * - 严格区分 普通态 / 当前选中态（左绿条+绿字） / 遥控器焦点态（3dp 高对比描边+微放大）；
 * - 右键按状态机先展开折叠父节点、已展开或叶子再进入右侧内容区；左键折叠/跳父节点/开导航；
 * - 确认键短按正式选中进入，长按确认（≥500ms）或菜单键弹出上下文操作；
 * - 底部常驻完整路径与音视频数量预览条，超长目录名也清晰可读。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvDirectoryTreePane(
    uiState: DirectoryBrowserUiState,
    treeRegistry: TvItemFocusRegistry,
    topBarFocusRequester: FocusRequester,
    treeFocusTrigger: Long,
    pendingJumpNodeKey: String?,
    onConsumedJumpNode: () -> Unit,
    onSelectFilter: (DirectoryMediaFilter) -> Unit,
    onRetryRoots: () -> Unit,
    onRowFocused: (VisibleTreeRow) -> Unit,
    onRowConfirm: (VisibleTreeRow) -> Unit,
    onRowRightKey: (VisibleTreeRow) -> Unit,
    onRowLeftKey: (VisibleTreeRow) -> Unit,
    onRowMenuOrLongPress: (VisibleTreeRow) -> Unit,
    onRetryNode: (VisibleTreeRow) -> Unit,
    onZoneEntered: () -> Unit,
    modifier: Modifier = Modifier
) {
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val listState = rememberLazyListState()
    var focusedRow by remember { mutableStateOf<VisibleTreeRow?>(null) }

    val rows = uiState.visibleTreeRows

    // 深层定位 / 点子目录 / 按左键跳父节点后，自动将目录树滚至目标行并按需请求焦点
    LaunchedEffect(uiState.treeScrollEventId, uiState.treeScrollToNodeKey, rows.size) {
        val key = uiState.treeScrollToNodeKey ?: return@LaunchedEffect
        val idx = rows.indexOfFirst { it.node.nodeKey == key }
        if (idx >= 0) {
            runCatching { listState.scrollToItem((idx - 2).coerceAtLeast(0)) }
        }
    }

    LaunchedEffect(treeFocusTrigger, pendingJumpNodeKey) {
        val targetKey = pendingJumpNodeKey
            ?: uiState.lastTreeNodeKey
            ?: uiState.selectedNodeKey
            ?: rows.firstOrNull()?.node?.nodeKey
            ?: return@LaunchedEffect
        if (treeFocusTrigger <= 0L && pendingJumpNodeKey == null) return@LaunchedEffect
        val idx = rows.indexOfFirst { it.node.nodeKey == targetKey }.takeIf { it >= 0 } ?: 0
        val effectiveKey = rows.getOrNull(idx)?.node?.nodeKey ?: return@LaunchedEffect
        runCatching { listState.scrollToItem((idx - 2).coerceAtLeast(0)) }
        withFrameNanos { }
        val focused = runCatching { treeRegistry.requesterFor(effectiveKey).requestFocus(); true }.getOrDefault(false)
        if (!focused) {
            withFrameNanos { }
            runCatching { treeRegistry.requesterFor(effectiveKey).requestFocus() }
        }
        if (pendingJumpNodeKey != null) {
            onConsumedJumpNode()
        }
    }

    Surface(
        modifier = modifier
            .width(layout.directoryTreeWidthDp.dp)
            .fillMaxHeight()
            .onFocusChanged { if (it.hasFocus) onZoneEntered() }
            .focusGroup(),
        shape = RoundedCornerShape(16.dp),
        color = TvColors.RailBackground,
        border = BorderStroke(1.dp, TvColors.SubtleBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 顶部三档筛选：[全部] [视频] [音乐]
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                DirectoryMediaFilter.values().forEachIndexed { idx, filter ->
                    TvActionChip(
                        label = filter.label,
                        selected = uiState.mediaFilter == filter,
                        modifier = Modifier
                            .weight(1f)
                            .focusProperties {
                                up = topBarFocusRequester
                                if (idx == 0) left = FocusRequester.Cancel
                            },
                        onClick = { onSelectFilter(filter) }
                    )
                }
            }

            HorizontalDivider(color = TvColors.SubtleBorder)

            // 主目录树独立滚动区
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    uiState.isRootsLoading && rows.isEmpty() -> {
                        TvLoadingPane(message = "正在加载扫描源...", minHeight = 140.dp)
                    }
                    uiState.rootsError != null && rows.isEmpty() -> {
                        TvEmptyOrErrorCard(
                            title = "加载目录源失败",
                            subtitle = uiState.rootsError ?: "请检查网络",
                            actionLabel = "重试",
                            isError = true,
                            icon = Icons.Default.Refresh,
                            onAction = onRetryRoots
                        )
                    }
                    rows.isEmpty() -> {
                        TvEmptyOrErrorCard(
                            title = "当前筛选下无目录",
                            subtitle = "切换至「全部」或刷新目录树",
                            actionLabel = "切到全部",
                            icon = Icons.Default.Folder,
                            onAction = { onSelectFilter(DirectoryMediaFilter.ALL) }
                        )
                    }
                    else -> {
                        LazyColumn(
                            state = listState,
                            contentPadding = PaddingValues(vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.fillMaxHeight()
                        ) {
                            itemsIndexed(
                                items = rows,
                                key = { _, row -> "tree_${row.node.nodeKey}" }
                            ) { idx, row ->
                                TvDirectoryTreeRowItem(
                                    row = row,
                                    isLastRow = idx == rows.lastIndex,
                                    registry = treeRegistry,
                                    onFocused = {
                                        focusedRow = row
                                        onRowFocused(row)
                                    },
                                    onConfirm = {
                                        if (row.loadError != null) {
                                            onRetryNode(row)
                                        } else {
                                            onRowConfirm(row)
                                        }
                                    },
                                    onRightKey = { onRowRightKey(row) },
                                    onLeftKey = { onRowLeftKey(row) },
                                    onMenuOrLongPress = { onRowMenuOrLongPress(row) }
                                )
                            }
                        }
                    }
                }
            }

            // 底部完整路径与数量预览条（保证深层/超长路径完整可读）
            val previewNode = focusedRow?.node ?: uiState.selectedNode
            if (previewNode != null) {
                HorizontalDivider(color = TvColors.SubtleBorder)
                val fullPathDisplay = buildString {
                    append(previewNode.ref.sourceName ?: previewNode.ref.displayName)
                    if (previewNode.ref.normalizedPath.isNotEmpty()) {
                        append(" / ")
                        append(previewNode.ref.normalizedPath.replace("/", " / "))
                    }
                }
                val statsDisplay = buildList {
                    if (previewNode.videoCount > 0) add("视频 ${previewNode.videoCount}")
                    if (previewNode.audioCount > 0) add("音乐 ${previewNode.audioCount}")
                    if (previewNode.subfolderCount > 0) add("子目录 ${previewNode.subfolderCount}")
                }.joinToString(" · ").ifEmpty { "共 ${previewNode.totalCount} 项" }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(TvColors.Surface)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = fullPathDisplay,
                        style = typography.badge.copy(
                            color = TvColors.TextPrimary,
                            fontWeight = FontWeight.Medium
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "$statsDisplay · 右键展开/进入 · 长按/菜单更多",
                        style = typography.badge.copy(color = TvColors.TextMuted),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
private fun TvDirectoryTreeRowItem(
    row: VisibleTreeRow,
    isLastRow: Boolean,
    registry: TvItemFocusRegistry,
    onFocused: () -> Unit,
    onConfirm: () -> Unit,
    onRightKey: () -> Unit,
    onLeftKey: () -> Unit,
    onMenuOrLongPress: () -> Unit
) {
    val typography = TvTheme.typography
    var isFocused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (isFocused) TvFocusDefaults.ROW_FOCUS_SCALE else 1f,
        animationSpec = tween(durationMillis = TvFocusDefaults.FOCUS_ANIM_DURATION_MS),
        label = "treeRowScale"
    )
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    val interactionSource = remember { MutableInteractionSource() }
    val longPressTracker = remember(row.node.nodeKey) { TvLongPressConfirmTracker(thresholdMs = 500L) }

    val node = row.node
    val indentDp = DirectoryTreeHelpers.computeClampedIndentDp(node.depth)
    val bgColor = when {
        isFocused -> TvColors.SurfaceFocused
        row.isSelected -> TvColors.SurfaceSelected
        else -> Color.Transparent
    }
    val border = when {
        isFocused -> BorderStroke(TvFocusDefaults.FOCUS_BORDER_WIDTH, TvColors.FocusBorder)
        row.isSelected -> BorderStroke(1.dp, TvColors.AccentGreen.copy(alpha = 0.55f))
        else -> null
    }
    val textColor = when {
        row.loadError != null -> TvColors.ErrorRed
        isFocused -> TvColors.TextPrimary
        row.isSelected -> TvColors.AccentGreen
        else -> TvColors.TextSecondary
    }
    val countText = remember(node.totalCount) { DirectoryTreeHelpers.formatCompactCount(node.totalCount) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .zIndex(if (isFocused) 1f else 0f)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .bringIntoViewRequester(bringIntoViewRequester)
            .focusRequester(registry.requesterFor(node.nodeKey))
            .focusProperties {
                if (isLastRow) down = FocusRequester.Cancel
            }
            .onFocusChanged { state ->
                val nowFocused = state.isFocused
                if (nowFocused && !isFocused) {
                    registry.markFocused(node.nodeKey)
                    onFocused()
                    scope.launch { bringIntoViewRequester.bringIntoView() }
                } else if (!nowFocused && isFocused) {
                    registry.markUnfocused(node.nodeKey)
                    longPressTracker.reset()
                }
                isFocused = nowFocused
            }
            .onPreviewKeyEvent { event ->
                val native = event.nativeKeyEvent
                when (event.key) {
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (event.type == KeyEventType.KeyDown) {
                            val firedLong = longPressTracker.onKeyDown(
                                nowMs = SystemClock.uptimeMillis(),
                                isRepeat = native.repeatCount > 0
                            )
                            if (firedLong) onMenuOrLongPress()
                        } else if (event.type == KeyEventType.KeyUp) {
                            val canceled = (native.flags and AndroidKeyEvent.FLAG_CANCELED) != 0
                            if (longPressTracker.onKeyUp(canceled)) {
                                onConfirm()
                            }
                        }
                        true
                    }
                    Key.DirectionRight -> {
                        if (event.type == KeyEventType.KeyDown) onRightKey()
                        true
                    }
                    Key.DirectionLeft -> {
                        if (event.type == KeyEventType.KeyDown) onLeftKey()
                        true
                    }
                    Key.Menu -> {
                        if (event.type == KeyEventType.KeyUp) onMenuOrLongPress()
                        true
                    }
                    else -> false
                }
            }
            .focusable(interactionSource = interactionSource)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onConfirm
            ),
        shape = RoundedCornerShape(10.dp),
        color = bgColor,
        border = border
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = (6 + indentDp).dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 当前选中目录左绿条（明确区别于焦点白绿框）
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(20.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (row.isSelected) TvColors.AccentGreen else Color.Transparent)
            )
            Spacer(modifier = Modifier.width(4.dp))

            // 展开/折叠箭头或加载指示器
            Box(
                modifier = Modifier.size(18.dp),
                contentAlignment = Alignment.Center
            ) {
                when {
                    row.isLoadingChildren -> {
                        CircularProgressIndicator(
                            color = TvColors.AccentGreen,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                    row.loadError != null -> {
                        Icon(
                            imageVector = Icons.Default.ErrorOutline,
                            contentDescription = "加载失败",
                            tint = TvColors.ErrorRed,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    node.hasSubfolders -> {
                        Icon(
                            imageVector = if (row.isExpanded) Icons.Default.ExpandMore else Icons.Default.ChevronRight,
                            contentDescription = null,
                            tint = if (isFocused || row.isSelected) TvColors.AccentGreen else TvColors.TextMuted,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    else -> {
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(TvColors.TextMuted.copy(alpha = 0.5f))
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(4.dp))

            // 目录图标（扫描源 / 收藏星标 / 展开文件夹 / 折叠文件夹）
            val folderIcon = when {
                node.isSourceRoot -> Icons.Default.Storage
                row.isPinned -> Icons.Default.Star
                row.isExpanded -> Icons.Default.FolderOpen
                else -> Icons.Default.Folder
            }
            val iconTint = when {
                row.isPinned -> TvColors.WarningAmber
                node.isSourceRoot -> TvColors.AccentGreen
                isFocused || row.isSelected -> TvColors.AccentGreen
                else -> Color(0xFFFFCA28)
            }
            Icon(
                imageVector = folderIcon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(19.dp)
            )

            Spacer(modifier = Modifier.width(6.dp))

            // 深层目录层级角标（depth >= 8）
            if (node.depth >= 8) {
                Surface(
                    shape = RoundedCornerShape(5.dp),
                    color = TvColors.SurfaceElevated,
                    border = BorderStroke(1.dp, TvColors.SubtleBorder),
                    modifier = Modifier.padding(end = 5.dp)
                ) {
                    Text(
                        text = "L${node.depth}",
                        style = typography.badge.copy(color = TvColors.TextMuted),
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }

            Text(
                text = if (row.loadError != null) "${node.ref.displayName} (重试)" else node.ref.displayName,
                style = typography.subtitle.copy(
                    color = textColor,
                    fontWeight = if (node.isSourceRoot || row.isSelected || isFocused) FontWeight.SemiBold else FontWeight.Normal
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            Spacer(modifier = Modifier.width(6.dp))

            Text(
                text = countText,
                style = typography.badge.copy(
                    color = if (row.isSelected || isFocused) TvColors.AccentGreen else TvColors.TextMuted
                ),
                maxLines = 1,
                softWrap = false
            )
        }
    }
}
