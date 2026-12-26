package com.maifeipin.webmusic.ui.directory

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary

/**
 * 手机端左侧滑出式完整 NAS 目录树抽屉：
 * 共享 [DirectoryBrowserUiState.visibleTreeRows]，支持按需懒加载展开/折叠任意深层目录、
 * 三档媒体类型筛选、阶梯封顶缩进与一键定位选中项。
 */
@Composable
fun MobileDirectoryTreeDrawer(
    uiState: DirectoryBrowserUiState,
    onSelectFilter: (DirectoryMediaFilter) -> Unit,
    onToggleExpand: (DirectoryTreeNode) -> Unit,
    onSelectNode: (DirectoryTreeNode) -> Unit,
    onRefreshTree: () -> Unit,
    onDismiss: () -> Unit
) {
    val listState = rememberLazyListState()
    val rows = uiState.visibleTreeRows

    LaunchedEffect(uiState.selectedNodeKey, rows.size) {
        val key = uiState.selectedNodeKey ?: return@LaunchedEffect
        val idx = rows.indexOfFirst { it.node.nodeKey == key }
        if (idx > 2) {
            runCatching { listState.scrollToItem((idx - 2).coerceAtLeast(0)) }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.62f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(0.84f)
                .widthIn(max = 360.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                ),
            color = DarkBackground,
            shape = RoundedCornerShape(topEnd = 18.dp, bottomEnd = 18.dp),
            shadowElevation = 16.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.AccountTree,
                        contentDescription = null,
                        tint = GreenPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "NAS 目录树",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onRefreshTree, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "刷新目录树",
                            tint = Color.LightGray,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "关闭",
                            tint = Color.LightGray,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                // 顶部筛选胶囊：[全部] [视频] [音乐]
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DirectoryMediaFilter.values().forEach { filter ->
                        val active = uiState.mediaFilter == filter
                        Surface(
                            color = if (active) GreenPrimary else DarkSurface,
                            shape = RoundedCornerShape(14.dp),
                            border = if (active) null else BorderStroke(1.dp, Color(0xFF2E2E2E)),
                            modifier = Modifier
                                .weight(1f)
                                .clickable { onSelectFilter(filter) }
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(vertical = 6.dp)
                            ) {
                                Text(
                                    text = filter.label,
                                    color = if (active) Color.Black else Color.LightGray,
                                    fontSize = 12.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = Color(0xFF242424))

                if (uiState.isRootsLoading && rows.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = GreenPrimary, modifier = Modifier.size(28.dp))
                    }
                } else if (rows.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = uiState.rootsError ?: "当前筛选下暂无目录",
                            color = Color.Gray,
                            fontSize = 13.sp
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        items(items = rows, key = { "drawer_${it.node.nodeKey}" }) { row ->
                            val node = row.node
                            // 手机端按 2/3 比例缩放封顶缩进（0..64dp），保证窄屏仍保留充裕目录名宽度
                            val indentDp = ((DirectoryTreeHelpers.computeClampedIndentDp(node.depth) * 2) / 3).coerceAtMost(64)
                            val countText = DirectoryTreeHelpers.formatCompactCount(node.totalCount)

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (row.isSelected) GreenPrimary.copy(alpha = 0.16f) else Color.Transparent)
                                    .clickable {
                                        onSelectNode(node)
                                        onDismiss()
                                    }
                                    .padding(start = (6 + indentDp).dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // 左侧展开/折叠独立点击区（不关闭抽屉，可连续逐层展开）
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable(enabled = node.hasSubfolders) { onToggleExpand(node) },
                                    contentAlignment = Alignment.Center
                                ) {
                                    when {
                                        row.isLoadingChildren -> CircularProgressIndicator(
                                            color = GreenPrimary,
                                            strokeWidth = 2.dp,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        node.hasSubfolders -> Icon(
                                            imageVector = if (row.isExpanded) Icons.Default.ExpandMore else Icons.Default.ChevronRight,
                                            contentDescription = if (row.isExpanded) "折叠" else "展开",
                                            tint = if (row.isSelected) GreenPrimary else Color.LightGray,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        else -> Box(
                                            modifier = Modifier
                                                .size(4.dp)
                                                .clip(RoundedCornerShape(2.dp))
                                                .background(Color.Gray.copy(alpha = 0.5f))
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.width(4.dp))

                                val icon = when {
                                    node.isSourceRoot -> Icons.Default.Storage
                                    row.isPinned -> Icons.Default.Star
                                    row.isExpanded -> Icons.Default.FolderOpen
                                    else -> Icons.Default.Folder
                                }
                                val tint = when {
                                    row.isPinned -> Color(0xFFFFC107)
                                    node.isSourceRoot || row.isSelected -> GreenPrimary
                                    else -> Color(0xFFFFCA28)
                                }
                                Icon(
                                    imageVector = icon,
                                    contentDescription = null,
                                    tint = tint,
                                    modifier = Modifier.size(18.dp)
                                )

                                Spacer(modifier = Modifier.width(8.dp))

                                if (node.depth >= 8) {
                                    Surface(
                                        color = DarkSurface,
                                        shape = RoundedCornerShape(4.dp),
                                        modifier = Modifier.padding(end = 4.dp)
                                    ) {
                                        Text(
                                            text = "L${node.depth}",
                                            color = Color.Gray,
                                            fontSize = 10.sp,
                                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                        )
                                    }
                                }

                                Text(
                                    text = if (row.loadError != null) "${node.ref.displayName} (重试)" else node.ref.displayName,
                                    color = when {
                                        row.loadError != null -> Color(0xFFFF6E6E)
                                        row.isSelected -> GreenPrimary
                                        else -> Color.White
                                    },
                                    fontSize = 13.sp,
                                    fontWeight = if (node.isSourceRoot || row.isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )

                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = countText,
                                    color = if (row.isSelected) GreenPrimary else Color.Gray,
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
