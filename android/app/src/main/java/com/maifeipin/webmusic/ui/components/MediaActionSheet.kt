package com.maifeipin.webmusic.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary

/**
 * 音乐条目行尾精简操作组（阶段 2）：
 * - 在线音乐场景（曲库/音频目录/收藏/历史）：展示「收藏 ♥」+「更多 ⋮」；若正在下载则显示确定进度环（可点取消）+「更多 ⋮」；
 * - 离线音乐场景（showFavorite = false）：仅展示「更多 ⋮」。
 */
@Composable
fun AudioRowTrailingActions(
    isFavorite: Boolean,
    showFavorite: Boolean,
    downloadProgress: Float?,
    onToggleFavorite: (() -> Unit)? = null,
    onCancelDownload: (() -> Unit)? = null,
    onMoreClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (downloadProgress != null) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clickable(enabled = onCancelDownload != null) { onCancelDownload?.invoke() },
                contentAlignment = Alignment.Center
            ) {
                if (downloadProgress <= 0.01f) {
                    CircularProgressIndicator(
                        color = GreenPrimary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp)
                    )
                } else {
                    CircularProgressIndicator(
                        progress = { downloadProgress.coerceIn(0f, 1f) },
                        color = GreenPrimary,
                        trackColor = Color(0xFF333840),
                        strokeWidth = 2.2.dp,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "取消下载",
                    tint = Color.LightGray,
                    modifier = Modifier.size(10.dp)
                )
            }
        } else if (showFavorite && onToggleFavorite != null) {
            IconButton(
                onClick = onToggleFavorite,
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                    contentDescription = if (isFavorite) "取消收藏" else "收藏",
                    tint = if (isFavorite) Color(0xFFE91E63) else Color(0xFF8C939C),
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        IconButton(
            onClick = onMoreClick,
            modifier = Modifier.size(36.dp)
        ) {
            Icon(
                imageVector = Icons.Default.MoreVert,
                contentDescription = "更多操作",
                tint = Color(0xFF9EA6B2),
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

/**
 * 统一音乐条目「更多 ⋮」操作面板（ModalBottomSheet）。
 * 覆盖：下一首播放、添加到歌单、收藏/取消收藏、下载/取消下载/删除离线、进入所在目录、查看详情。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaActionSheet(
    song: MediaFileDto,
    coverUrl: String?,
    isFavorite: Boolean,
    isDownloaded: Boolean,
    isImported: Boolean = false,
    downloadProgress: Float? = null,
    onDismiss: () -> Unit,
    onPlayNext: (() -> Unit)? = null,
    onToggleFavorite: (() -> Unit)? = null,
    onAddToPlaylist: (() -> Unit)? = null,
    onStartDownload: (() -> Unit)? = null,
    onCancelDownload: (() -> Unit)? = null,
    onDeleteOffline: (() -> Unit)? = null,
    onOpenDirectory: (() -> Unit)? = null,
    onShowDetails: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = DarkSurface,
        shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = 20.dp)
        ) {
            // 顶部曲目头
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                MediaCover(
                    coverUrl = coverUrl,
                    isCurrent = false,
                    isPlaying = false,
                    isVideo = song.isVideo(),
                    size = 48.dp,
                    cornerRadius = 8.dp
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = song.title ?: "未知曲目",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = listOfNotNull(
                                song.artist?.trim()?.takeIf { it.isNotEmpty() },
                                song.album?.trim()?.takeIf { it.isNotEmpty() }
                            ).joinToString(" • ").ifEmpty { "未知艺术家" },
                            color = Color.Gray,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        CompactMediaBadges(song = song, isDownloaded = isDownloaded, isImported = isImported)
                    }
                }
            }

            HorizontalDivider(color = Color(0xFF2B3038), modifier = Modifier.padding(vertical = 6.dp))

            if (onPlayNext != null && !song.isVideo()) {
                SheetActionRow(
                    icon = Icons.AutoMirrored.Filled.QueueMusic,
                    label = "下一首播放",
                    tint = GreenPrimary,
                    onClick = {
                        onDismiss()
                        onPlayNext()
                    }
                )
            }

            if (onToggleFavorite != null) {
                SheetActionRow(
                    icon = if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                    label = if (isFavorite) "取消收藏" else "加入我的收藏",
                    tint = if (isFavorite) Color(0xFFE91E63) else Color.White,
                    onClick = {
                        onDismiss()
                        onToggleFavorite()
                    }
                )
            }

            if (onAddToPlaylist != null) {
                SheetActionRow(
                    icon = Icons.AutoMirrored.Filled.PlaylistAdd,
                    label = "添加到歌单",
                    onClick = {
                        onDismiss()
                        onAddToPlaylist()
                    }
                )
            }

            if (downloadProgress != null && onCancelDownload != null) {
                val pct = (downloadProgress * 100f).toInt().coerceIn(0, 100)
                SheetActionRow(
                    icon = Icons.Default.Cancel,
                    label = "取消下载（$pct%）",
                    tint = Color(0xFFFF8A65),
                    onClick = {
                        onDismiss()
                        onCancelDownload()
                    }
                )
            } else if (!isDownloaded && onStartDownload != null) {
                SheetActionRow(
                    icon = Icons.Default.Download,
                    label = "下载到本地离线",
                    onClick = {
                        onDismiss()
                        onStartDownload()
                    }
                )
            } else if (isDownloaded && onDeleteOffline != null) {
                SheetActionRow(
                    icon = Icons.Default.DeleteOutline,
                    label = if (isImported) "从离线库移除本机曲目" else "删除离线缓存文件",
                    tint = Color(0xFFFF6E6E),
                    onClick = {
                        onDismiss()
                        onDeleteOffline()
                    }
                )
            }

            if (onOpenDirectory != null) {
                SheetActionRow(
                    icon = Icons.Default.FolderOpen,
                    label = "进入所在目录",
                    onClick = {
                        onDismiss()
                        onOpenDirectory()
                    }
                )
            }

            SheetActionRow(
                icon = Icons.Default.Info,
                label = "查看曲目与音质详情",
                onClick = {
                    onDismiss()
                    onShowDetails()
                }
            )
        }
    }
}

@Composable
private fun SheetActionRow(
    icon: ImageVector,
    label: String,
    tint: Color = Color.White,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 20.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(21.dp)
        )
        Text(
            text = label,
            color = if (tint == Color(0xFFFF6E6E) || tint == Color(0xFFFF8A65)) tint else Color.White,
            fontSize = 14.sp
        )
    }
}

/**
 * 曲目技术参数与文件路径详情弹窗。
 */
@Composable
fun SongDetailsDialog(
    song: MediaFileDto,
    isDownloaded: Boolean,
    isImported: Boolean = false,
    onDismiss: () -> Unit
) {
    val sizeText = song.sizeBytes?.takeIf { it > 0L }?.let { bytes ->
        val mb = bytes / (1024.0 * 1024.0)
        if (mb >= 1024.0) "%.2f GB".format(mb / 1024.0) else "%.1f MB".format(mb)
    }
    val qualityText = song.formatDetailedQuality()
    val durationMs = song.resolvedDurationMs()
    val durationText = if (durationMs > 0L) {
        val totalSec = durationMs / 1000L
        val m = totalSec / 60L
        val s = totalSec % 60L
        "%02d:%02d".format(m, s)
    } else null

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DarkSurface,
        title = {
            Text(
                text = song.title ?: "曲目详情",
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DetailRow("艺术家", song.artist?.takeIf { it.isNotBlank() } ?: "未知")
                DetailRow("专辑", song.album?.takeIf { it.isNotBlank() } ?: "未知")
                song.genre?.takeIf { it.isNotBlank() }?.let { DetailRow("流派/标签", it) }
                durationText?.let { DetailRow("时长", it) }
                qualityText?.let { DetailRow("音质参数", it) }
                sizeText?.let { DetailRow("文件大小", it) }
                DetailRow(
                    "离线状态",
                    when {
                        isImported -> "本机导入（原地引用）"
                        isDownloaded -> "已下载离线"
                        else -> "在线流式"
                    }
                )
                song.filePath?.takeIf { it.isNotBlank() }?.let { DetailRow("文件路径", it) }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = GreenPrimary, fontWeight = FontWeight.Bold)
            }
        }
    )
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(text = label, color = Color.Gray, fontSize = 11.sp)
        Text(text = value, color = Color(0xFFE2E6EC), fontSize = 13.sp)
    }
}
