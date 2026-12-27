package com.maifeipin.webmusic.ui.video

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.DisplayWatchStatus
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.ui.components.CinemaDefaultLandscapeCover
import com.maifeipin.webmusic.ui.components.applyTrustedBearerAuth
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary

/**
 * 精简高效的 16:9 视频条目卡片：
 * - 固定 16:9 缩略块（有封面加载封面，缺失展示集号/格式/时长统一占位 + 进度条）；
 * - 允许两行标题，减少长视频文件名截断；
 * - 行尾仅保留下载中进度与「更多 ⋮」按钮，释放大量横向空间并避免误触。
 */
@Composable
fun VideoListItem(
    video: MediaFileDto,
    activeServerUrl: String,
    watchRecord: VideoWatchRecord?,
    displayStatus: DisplayWatchStatus,
    isFavorite: Boolean,
    isDownloaded: Boolean,
    downloadProgress: Float?,
    showDirectoryChip: Boolean = false,
    isHighlighted: Boolean = false,
    artworkOverrideUrl: String? = null,
    authToken: String? = null,
    onClick: () -> Unit,
    onDirectoryClick: (() -> Unit)? = null,
    onMoreClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val episodeBadge = remember(video.id, video.filePath, video.title) {
        VideoEpisodeSorter.extractEpisodeKey(video.filePath, video.title).badge
    }
    val extBadge = remember(video.id, video.filePath) {
        video.extensionLower().takeIf { it.isNotEmpty() }?.uppercase()
    }
    val resBadge = remember(video.id, video.width, video.height) {
        video.resolutionBadge()
    }
    val durationMs = remember(video.id, video.totalSeconds, video.duration, watchRecord?.durationMs) {
        video.resolvedDurationMs().takeIf { it > 0L } ?: (watchRecord?.durationMs ?: 0L)
    }
    val sizeText = remember(video.id, video.sizeBytes) {
        formatVideoSize(video.sizeBytes)
    }
    val coverUrl = remember(activeServerUrl, artworkOverrideUrl, video.coverArt) {
        artworkOverrideUrl?.takeIf { it.isNotBlank() }
            ?: WebMusicNetwork.buildCoverUrl(activeServerUrl, video.coverArt)
    }
    val dirLabel = remember(video.id, video.parentPath, video.filePath) {
        val dir = video.parentPath?.takeIf { it.isNotBlank() } ?: VideoEpisodeSorter.parentDirectoryOf(video.filePath)
        dir?.let { DirectoryRef.leafNameOf(it, "") }?.ifBlank { null }
    }

    val containerColor = if (isHighlighted) GreenPrimary.copy(alpha = 0.14f) else Color.Transparent
    val borderStroke = if (isHighlighted) BorderStroke(1.dp, GreenPrimary.copy(alpha = 0.65f)) else null

    Surface(
        color = containerColor,
        shape = RoundedCornerShape(12.dp),
        border = borderStroke,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 3.dp)
            .clickable { onClick() }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 16:9 缩略块
            Box(
                modifier = Modifier
                    .width(106.dp)
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(Color(0xFF242A26), Color(0xFF161817))
                        )
                    )
            ) {
                if (!coverUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(coverUrl)
                            .applyTrustedBearerAuth(coverUrl, activeServerUrl, authToken)
                            .crossfade(true)
                            .build(),
                        contentDescription = video.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.2f))
                    )
                } else if (!episodeBadge.isNullOrBlank()) {
                    CinemaDefaultLandscapeCover(
                        title = video.title,
                        seed = video.id,
                        badgeSize = 0.dp,
                        watermarkSize = 36.dp
                    )
                    Text(
                        text = episodeBadge,
                        color = if (displayStatus == DisplayWatchStatus.NEXT_UP || isHighlighted) GreenPrimary else Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.Center)
                    )
                } else {
                    CinemaDefaultLandscapeCover(
                        title = video.title,
                        seed = video.id,
                        badgeSize = 28.dp,
                        badgeFontSize = 10.sp,
                        badgeCornerRadius = 7.dp,
                        watermarkSize = 34.dp
                    )
                }

                // 左上角：有封面时叠集号，否则叠真实分辨率/封装徽章
                val topLeftTag = when {
                    !coverUrl.isNullOrBlank() && !episodeBadge.isNullOrBlank() -> episodeBadge
                    resBadge != null -> resBadge
                    extBadge != null -> extBadge
                    else -> null
                }
                if (topLeftTag != null) {
                    Surface(
                        color = Color.Black.copy(alpha = 0.7f),
                        shape = RoundedCornerShape(4.dp),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(4.dp)
                    ) {
                        Text(
                            text = topLeftTag,
                            color = if (topLeftTag == "4K") GreenPrimary else Color.White,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                        )
                    }
                }

                // 右下角：时长
                if (durationMs > 0L) {
                    Surface(
                        color = Color.Black.copy(alpha = 0.72f),
                        shape = RoundedCornerShape(4.dp),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp)
                    ) {
                        Text(
                            text = VideoProgressStore.formatPosition(durationMs),
                            color = Color.White,
                            fontSize = 9.sp,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                        )
                    }
                }

                // 底部进度条（仅观看中展示）
                val progressFraction = watchRecord?.progressFraction ?: 0f
                if (displayStatus == DisplayWatchStatus.IN_PROGRESS && progressFraction > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .align(Alignment.BottomCenter)
                            .background(Color.White.copy(alpha = 0.22f))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progressFraction.coerceIn(0f, 1f))
                                .fillMaxHeight()
                                .background(GreenPrimary)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(10.dp))

            // 标题 + 元信息 + 观看状态
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = video.title ?: VideoEpisodeSorter.baseNameOf(video.filePath, "未知视频"),
                    color = if (isHighlighted) GreenPrimary else Color.White,
                    fontSize = 14.sp,
                    fontWeight = if (isHighlighted || displayStatus == DisplayWatchStatus.NEXT_UP) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 18.sp
                )

                // 元信息行：体积 · 分辨率/封装 · 标签
                val metaText = remember(video.id, sizeText, resBadge, extBadge, video.genre) {
                    buildList {
                        sizeText?.let { add(it) }
                        resBadge?.let { add(it) } ?: extBadge?.let { add(it) }
                        video.genre?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }?.let { add(it) }
                    }.joinToString(" · ")
                }
                if (metaText.isNotEmpty()) {
                    Text(
                        text = metaText,
                        color = Color.Gray,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // 状态徽标行：观看状态 + 离线/收藏小标识 + 所属目录胶囊（搜索列表态）
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    when (displayStatus) {
                        DisplayWatchStatus.COMPLETED -> {
                            Text(
                                text = "✓ 已看完",
                                color = Color(0xFF81C784),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        DisplayWatchStatus.IN_PROGRESS -> {
                            val posText = watchRecord?.positionMs?.takeIf { it > 0L }?.let {
                                "看到 ${VideoProgressStore.formatPosition(it)}"
                            } ?: "观看中"
                            Text(
                                text = posText,
                                color = GreenPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        DisplayWatchStatus.NEXT_UP -> {
                            Text(
                                text = "▶ 下一集",
                                color = GreenPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        DisplayWatchStatus.UNWATCHED -> Unit
                    }

                    if (isDownloaded) {
                        Icon(
                            imageVector = Icons.Default.DownloadDone,
                            contentDescription = "已离线",
                            tint = GreenPrimary,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                    if (isFavorite) {
                        Icon(
                            imageVector = Icons.Default.Favorite,
                            contentDescription = "已收藏",
                            tint = Color(0xFFE91E63),
                            modifier = Modifier.size(12.dp)
                        )
                    }

                    if (showDirectoryChip && !dirLabel.isNullOrBlank()) {
                        Surface(
                            color = Color.White.copy(alpha = 0.08f),
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier.clickable(enabled = onDirectoryClick != null) {
                                onDirectoryClick?.invoke()
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Folder,
                                    contentDescription = null,
                                    tint = Color(0xFFFFC107),
                                    modifier = Modifier.size(11.dp)
                                )
                                Text(
                                    text = dirLabel,
                                    color = Color.LightGray,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 110.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 行尾：下载中进度 + 唯一「更多 ⋮」按钮
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (downloadProgress != null) {
                    if (downloadProgress < 0.02f) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            color = GreenPrimary,
                            strokeWidth = 2.dp
                        )
                    } else {
                        CircularProgressIndicator(
                            progress = { downloadProgress.coerceIn(0f, 1f) },
                            modifier = Modifier.size(18.dp),
                            color = GreenPrimary,
                            strokeWidth = 2.dp
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                }

                IconButton(
                    onClick = onMoreClick,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "更多操作",
                        tint = Color.LightGray,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

/**
 * 视频条目「更多操作」底部面板，收敛低频操作，释放列表行空间。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoActionSheet(
    video: MediaFileDto,
    watchRecord: VideoWatchRecord?,
    isFavorite: Boolean,
    isDownloaded: Boolean,
    canOpenDirectory: Boolean,
    onDismiss: () -> Unit,
    onOpenDirectory: (() -> Unit)? = null,
    onToggleFavorite: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onStartDownload: () -> Unit,
    onEditTags: () -> Unit,
    onMarkCompleted: () -> Unit,
    onRestartFromBeginning: () -> Unit,
    onRemoveWatchRecord: (() -> Unit)? = null
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = DarkSurface,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Color.Gray) }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp)
        ) {
            Text(
                text = video.title ?: VideoEpisodeSorter.baseNameOf(video.filePath, "未知视频"),
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            val subPath = video.parentPath?.takeIf { it.isNotBlank() } ?: VideoEpisodeSorter.parentDirectoryOf(video.filePath)
            if (!subPath.isNullOrBlank()) {
                Text(
                    text = subPath,
                    color = Color.Gray,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(color = Color(0xFF2E2E2E))

            if (canOpenDirectory && onOpenDirectory != null) {
                ActionSheetRow(
                    icon = Icons.Default.FolderOpen,
                    tint = Color(0xFFFFC107),
                    label = "进入所在目录"
                ) {
                    onDismiss()
                    onOpenDirectory()
                }
            }

            ActionSheetRow(
                icon = if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                tint = if (isFavorite) Color(0xFFE91E63) else Color.White,
                label = if (isFavorite) "取消收藏" else "加入收藏"
            ) {
                onDismiss()
                onToggleFavorite()
            }

            ActionSheetRow(
                icon = Icons.Default.PlaylistAdd,
                tint = Color.White,
                label = "添加到歌单"
            ) {
                onDismiss()
                onAddToPlaylist()
            }

            ActionSheetRow(
                icon = if (isDownloaded) Icons.Default.DownloadDone else Icons.Default.Download,
                tint = if (isDownloaded) GreenPrimary else Color.White,
                label = if (isDownloaded) "已离线到本地" else "下载到本地",
                enabled = !isDownloaded
            ) {
                onDismiss()
                onStartDownload()
            }

            ActionSheetRow(
                icon = Icons.Default.Label,
                tint = Color.White,
                label = "管理标签"
            ) {
                onDismiss()
                onEditTags()
            }

            HorizontalDivider(color = Color(0xFF2E2E2E), modifier = Modifier.padding(vertical = 4.dp))

            ActionSheetRow(
                icon = Icons.Default.CheckCircleOutline,
                tint = GreenPrimary,
                label = "标记为已看完"
            ) {
                onDismiss()
                onMarkCompleted()
            }

            ActionSheetRow(
                icon = Icons.Default.Replay,
                tint = Color.White,
                label = "从头重新观看"
            ) {
                onDismiss()
                onRestartFromBeginning()
            }

            if (watchRecord != null && onRemoveWatchRecord != null) {
                ActionSheetRow(
                    icon = Icons.Default.HistoryToggleOff,
                    tint = Color(0xFFFF6E6E),
                    label = "移除观看记录"
                ) {
                    onDismiss()
                    onRemoveWatchRecord()
                }
            }
        }
    }
}

@Composable
private fun ActionSheetRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) tint else Color.Gray,
            modifier = Modifier.size(21.dp)
        )
        Spacer(modifier = Modifier.width(14.dp))
        Text(
            text = label,
            color = if (enabled) Color.White else Color.Gray,
            fontSize = 14.sp
        )
    }
}

internal fun formatVideoSize(sizeBytes: Long?): String? {
    val b = sizeBytes ?: return null
    if (b <= 0L) return null
    return when {
        b >= 1024L * 1024L * 1024L -> "%.2f GB".format(b / (1024.0 * 1024.0 * 1024.0))
        b >= 1024L * 1024L -> "%.0f MB".format(b / (1024.0 * 1024.0))
        else -> "%.0f KB".format(b / 1024.0)
    }
}
