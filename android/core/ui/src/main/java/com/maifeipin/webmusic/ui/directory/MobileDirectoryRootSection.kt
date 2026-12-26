package com.maifeipin.webmusic.ui.directory

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maifeipin.webmusic.core.player.PinnedVideoDirectory
import com.maifeipin.webmusic.ui.components.EmptyStateView
import com.maifeipin.webmusic.ui.components.ErrorRetryView
import com.maifeipin.webmusic.ui.components.InlineErrorBanner
import com.maifeipin.webmusic.ui.components.LoadingStateView
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary

/**
 * 手机端 NAS 根目录总览区：
 * - 展示全部已授权扫描源（支持 [全部 / 视频 / 音乐] 实时切换）；
 * - 每个扫描源卡片支持原地展开一级子目录快捷胶囊（首次自动展开媒体最多的主源，彻底消除「只见两个根、不知道里面有什么」的困惑）；
 * - 顶部提供「🌳 目录树」一键抽屉入口与常用收藏目录管理。
 */
@Composable
fun MobileDirectoryRootSection(
    uiState: DirectoryBrowserUiState,
    pinnedDirectories: List<PinnedVideoDirectory>,
    listState: LazyListState,
    topHeaderContent: (@Composable () -> Unit)? = null,
    onSelectFilter: (DirectoryMediaFilter) -> Unit,
    onOpenDiscover: (() -> Unit)? = null,
    onOpenTreeDrawer: () -> Unit,
    onRefresh: () -> Unit,
    onToggleExpandRoot: (DirectoryTreeNode) -> Unit,
    onOpenDirectory: (DirectoryRef) -> Unit,
    onOpenPinned: (PinnedVideoDirectory) -> Unit,
    onPinnedMore: ((PinnedVideoDirectory) -> Unit)? = null
) {
    // 首次拿到扫描源且尚无已展开节点时，动态展开媒体最多的默认主源的一级目录预览（严禁硬编码 sourceId/名称）
    LaunchedEffect(uiState.roots, uiState.mediaFilter) {
        if (uiState.roots.isNotEmpty() && uiState.expandedNodeKeys.isEmpty()) {
            val defaultRoot = DirectoryTreeHelpers.selectDefaultRootSource(
                roots = uiState.roots,
                filter = uiState.mediaFilter
            )
            if (defaultRoot != null && defaultRoot.hasSubfolders) {
                onToggleExpandRoot(defaultRoot)
            }
        }
    }

    // 从 visibleTreeRows 提取每个扫描源的一级直属子节点预览（零额外网络请求）
    val childrenByRootKey = remember(uiState.visibleTreeRows) {
        val map = LinkedHashMap<String, MutableList<DirectoryTreeNode>>()
        for (row in uiState.visibleTreeRows) {
            if (row.node.depth == 1 && row.parentNodeKey != null) {
                map.getOrPut(row.parentNodeKey!!) { mutableListOf() }.add(row.node)
            }
        }
        map
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
    ) {
        // 顶部筛选条 + 目录树抽屉 + 刷新
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            DirectoryMediaFilter.values().forEach { filter ->
                val active = uiState.mediaFilter == filter
                Surface(
                    color = if (active) GreenPrimary else DarkSurface,
                    shape = RoundedCornerShape(16.dp),
                    border = if (active) null else BorderStroke(1.dp, Color(0xFF2E2E2E)),
                    modifier = Modifier.clickable { onSelectFilter(filter) }
                ) {
                    Text(
                        text = filter.label,
                        color = if (active) Color.Black else Color.LightGray,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            if (onOpenDiscover != null) {
                Surface(
                    color = Color(0xFF1F3828),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, GreenPrimary.copy(alpha = 0.65f)),
                    modifier = Modifier.clickable { onOpenDiscover() }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Explore,
                            contentDescription = "发现",
                            tint = GreenPrimary,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "发现",
                            color = GreenPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Surface(
                color = GreenPrimary.copy(alpha = 0.14f),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, GreenPrimary.copy(alpha = 0.45f)),
                modifier = Modifier.clickable { onOpenTreeDrawer() }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.AccountTree,
                        contentDescription = "目录树",
                        tint = GreenPrimary,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "目录树",
                        color = GreenPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            IconButton(
                onClick = onRefresh,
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

        if (uiState.isRootsLoading && uiState.roots.isEmpty() && pinnedDirectories.isEmpty()) {
            LoadingStateView()
            return
        }
        if (uiState.rootsError != null && uiState.roots.isEmpty() && pinnedDirectories.isEmpty()) {
            ErrorRetryView(message = uiState.rootsError!!, onRetry = onRefresh)
            return
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp)
        ) {
            uiState.rootsError?.let { err ->
                item(key = "mob_root_err") {
                    InlineErrorBanner(message = err, onRetry = onRefresh)
                }
            }

            if (topHeaderContent != null) {
                item(key = "mob_root_custom_header") {
                    topHeaderContent()
                }
            }

            // 常用收藏目录区
            if (pinnedDirectories.isNotEmpty()) {
                item(key = "mob_pinned_hdr") {
                    Text(
                        text = "常用收藏目录（${pinnedDirectories.size}）",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                    )
                }
                items(pinnedDirectories, key = { "mob_pin_${it.stableKey}" }) { pinned ->
                    DirectoryListItem(
                        name = pinned.displayName,
                        subtitle = listOfNotNull(pinned.sourceName, pinned.path.ifBlank { null }).joinToString(" · ").ifBlank { "根目录" },
                        isPinned = true,
                        trailingAction = onPinnedMore?.let { moreCb ->
                            {
                                IconButton(
                                    onClick = { moreCb(pinned) },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.MoreVert,
                                        contentDescription = "管理收藏目录",
                                        tint = Color.Gray,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        },
                        onClick = { onOpenPinned(pinned) }
                    )
                }
                item(key = "mob_pinned_div") {
                    HorizontalDivider(
                        color = Color(0xFF242424),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                    )
                }
            }

            // 全部授权扫描源标题
            item(key = "mob_sources_hdr") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "全部 NAS 目录源（${uiState.roots.size}）",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    if (uiState.isRootsLoading) {
                        CircularProgressIndicator(
                            color = GreenPrimary,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }

            if (uiState.roots.isEmpty() && !uiState.isRootsLoading) {
                item(key = "mob_sources_empty") {
                    EmptyStateView(
                        message = "当前筛选下暂无目录\n可点击上方切换「全部」查看所有授权扫描源",
                        actionLabel = if (uiState.mediaFilter != DirectoryMediaFilter.ALL) "切到全部" else "刷新",
                        onAction = {
                            if (uiState.mediaFilter != DirectoryMediaFilter.ALL) {
                                onSelectFilter(DirectoryMediaFilter.ALL)
                            } else {
                                onRefresh()
                            }
                        }
                    )
                }
            } else {
                items(uiState.roots, key = { "mob_src_${it.nodeKey}" }) { root ->
                    val expanded = root.nodeKey in uiState.expandedNodeKeys
                    val loadingChildren = root.nodeKey in uiState.loadingNodeKeys
                    val l1Children = childrenByRootKey[root.nodeKey].orEmpty()
                    val nodeErr = uiState.nodeErrors[root.nodeKey]

                    Surface(
                        color = DarkSurface,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, Color(0xFF282828)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 5.dp)
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            // 扫描源头部（点击进入扫描源根，右侧按钮原地展开/折叠一级子目录）
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenDirectory(root.ref) }
                                    .padding(horizontal = 12.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(GreenPrimary.copy(alpha = 0.16f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Storage,
                                        contentDescription = null,
                                        tint = GreenPrimary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }

                                Spacer(modifier = Modifier.width(12.dp))

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = root.ref.displayName,
                                        color = Color.White,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val metaParts = buildList {
                                        if (root.videoCount > 0) add("${root.videoCount} 视频")
                                        if (root.audioCount > 0) add("${root.audioCount} 音乐")
                                        if (root.subfolderCount > 0) add("${root.subfolderCount} 一级目录")
                                    }
                                    Text(
                                        text = metaParts.joinToString(" · ").ifEmpty { "${root.totalCount} 项" },
                                        color = Color.Gray,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                if (root.hasSubfolders) {
                                    IconButton(
                                        onClick = { onToggleExpandRoot(root) },
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        if (loadingChildren) {
                                            CircularProgressIndicator(
                                                color = GreenPrimary,
                                                strokeWidth = 2.dp,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        } else {
                                            Icon(
                                                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                                contentDescription = if (expanded) "收起一级目录" else "展开一级目录",
                                                tint = GreenPrimary,
                                                modifier = Modifier.size(22.dp)
                                            )
                                        }
                                    }
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.ChevronRight,
                                        contentDescription = null,
                                        tint = Color.Gray,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }

                            // 展开态：展示一级直属子目录快捷胶囊（如 sharedata / media），一触即达！
                            if (expanded) {
                                HorizontalDivider(color = Color(0xFF222222))
                                when {
                                    nodeErr != null -> {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { onToggleExpandRoot(root) }
                                                .padding(horizontal = 14.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "加载子目录失败（点击重试）",
                                                color = Color(0xFFFF6E6E),
                                                fontSize = 12.sp
                                            )
                                        }
                                    }
                                    loadingChildren && l1Children.isEmpty() -> {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            CircularProgressIndicator(
                                                color = GreenPrimary,
                                                strokeWidth = 2.dp,
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Text("正在展开目录...", color = Color.Gray, fontSize = 12.sp)
                                        }
                                    }
                                    l1Children.isNotEmpty() -> {
                                        LazyRow(
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            items(l1Children, key = { "l1_${it.nodeKey}" }) { child ->
                                                Surface(
                                                    color = Color.White.copy(alpha = 0.06f),
                                                    shape = RoundedCornerShape(12.dp),
                                                    border = BorderStroke(1.dp, Color(0xFF323232)),
                                                    modifier = Modifier.clickable { onOpenDirectory(child.ref) }
                                                ) {
                                                    Row(
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.Default.Folder,
                                                            contentDescription = null,
                                                            tint = Color(0xFFFFCA28),
                                                            modifier = Modifier.size(16.dp)
                                                        )
                                                        Text(
                                                            text = child.ref.displayName,
                                                            color = Color.White,
                                                            fontSize = 13.sp,
                                                            fontWeight = FontWeight.Medium,
                                                            maxLines = 1
                                                        )
                                                        Text(
                                                            text = DirectoryTreeHelpers.formatCompactCount(child.totalCount),
                                                            color = Color.Gray,
                                                            fontSize = 11.sp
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
        }
    }
}
