package com.maifeipin.webmusic.ui.music

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.storage.DownloadedSong
import com.maifeipin.webmusic.core.storage.LocalMediaImporter
import com.maifeipin.webmusic.core.storage.toMediaFileDto
import com.maifeipin.webmusic.ui.components.AudioRowTrailingActions
import com.maifeipin.webmusic.ui.components.CompactMediaBadges
import com.maifeipin.webmusic.ui.components.EmptyStateView
import com.maifeipin.webmusic.ui.components.MediaCover
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary

enum class OfflineSourceFilter(val label: String) {
    ALL("全部"),
    DOWNLOADED("已下载"),
    IMPORTED("本机导入")
}

/**
 * 离线音乐管理页（阶段 2）：
 * - 存储占用统计卡片（总曲目、已下载/本机导入拆分、总大小、一键全部播放与导入入口）；
 * - 活跃下载任务取消条；
 * - 按来源筛选芯片 + 独立离线搜索；
 * - 行尾统一精简为「更多 ⋮」（删除、详情、加入歌单均在统一操作面板中）。
 */
@Composable
fun OfflineMusicScreen(
    offlineSongs: List<DownloadedSong>,
    offlineSearchQuery: String,
    onOfflineSearchQueryChange: (String) -> Unit,
    activeServerUrl: String,
    currentSongId: Int?,
    isPlaying: Boolean,
    activeDownloadCount: Int,
    isImporting: Boolean,
    importProgress: LocalMediaImporter.ImportProgress?,
    listState: LazyListState,
    onShowImportMenu: () -> Unit,
    onCancelImport: () -> Unit,
    onCancelAllDownloads: () -> Unit,
    onPlayAudioList: (List<MediaFileDto>, Int) -> Unit,
    onPlayOfflineVideo: (DownloadedSong, List<MediaFileDto>) -> Unit,
    onOpenOfflineMore: (DownloadedSong) -> Unit
) {
    var sourceFilter by remember { mutableStateOf(OfflineSourceFilter.ALL) }

    val downloadedCount = remember(offlineSongs) {
        offlineSongs.count { it.source != DownloadedSong.SOURCE_IMPORT }
    }
    val importedCount = remember(offlineSongs) {
        offlineSongs.count { it.source == DownloadedSong.SOURCE_IMPORT }
    }
    val totalBytes = remember(offlineSongs) {
        offlineSongs.sumOf { it.sizeBytes.coerceAtLeast(0L) }
    }
    val totalSizeLabel = remember(totalBytes) {
        val mb = totalBytes / (1024.0 * 1024.0)
        if (mb >= 1024.0) "%.2f GB".format(mb / 1024.0) else "%.1f MB".format(mb)
    }

    val filteredOffline = remember(offlineSongs, offlineSearchQuery, sourceFilter) {
        offlineSongs.filter { song ->
            val matchesSource = when (sourceFilter) {
                OfflineSourceFilter.ALL -> true
                OfflineSourceFilter.DOWNLOADED -> song.source != DownloadedSong.SOURCE_IMPORT
                OfflineSourceFilter.IMPORTED -> song.source == DownloadedSong.SOURCE_IMPORT
            }
            val matchesQuery = offlineSearchQuery.isBlank() ||
                song.title.contains(offlineSearchQuery, ignoreCase = true) ||
                song.artist.contains(offlineSearchQuery, ignoreCase = true) ||
                song.album.contains(offlineSearchQuery, ignoreCase = true)
            matchesSource && matchesQuery
        }
    }

    val filteredDtos = remember(filteredOffline) {
        filteredOffline.map { it.toMediaFileDto() }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 离线搜索框
        OutlinedTextField(
            value = offlineSearchQuery,
            onValueChange = onOfflineSearchQueryChange,
            placeholder = {
                Text(
                    text = "搜索 ${offlineSongs.size} 首本地离线曲目...",
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = "搜索") },
            trailingIcon = {
                if (offlineSearchQuery.isNotEmpty()) {
                    IconButton(onClick = { onOfflineSearchQueryChange("") }) {
                        Icon(Icons.Default.Close, contentDescription = "清空")
                    }
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            shape = RoundedCornerShape(24.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = GreenPrimary,
                unfocusedBorderColor = Color.DarkGray,
                focusedContainerColor = DarkSurface,
                unfocusedContainerColor = DarkSurface
            ),
            singleLine = true
        )

        // 存储概览与主操作卡片
        Surface(
            color = DarkSurface,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, Color(0xFF292E36)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "离线存储 · $totalSizeLabel",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "已下载 $downloadedCount 首 · 本机导入 $importedCount 首",
                            color = Color.Gray,
                            fontSize = 11.sp
                        )
                    }
                    OutlinedButton(
                        onClick = onShowImportMenu,
                        enabled = !isImporting,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = GreenPrimary),
                        border = BorderStroke(1.dp, GreenPrimary.copy(alpha = 0.6f)),
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("导入本机", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OfflineSourceFilter.entries.forEach { filter ->
                        val selected = sourceFilter == filter
                        FilterChip(
                            selected = selected,
                            onClick = { sourceFilter = filter },
                            label = { Text(filter.label, fontSize = 11.sp) }
                        )
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    val playableAudio = remember(filteredDtos) { filteredDtos.filter { !it.isVideo() } }
                    if (playableAudio.isNotEmpty()) {
                        FilledTonalButton(
                            onClick = { onPlayAudioList(playableAudio, 0) },
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = GreenPrimary,
                                contentColor = Color.Black
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(18.dp)
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(2.dp))
                            Text("播全部", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // 进行中的下载任务条
        if (activeDownloadCount > 0) {
            Surface(
                color = GreenPrimary.copy(alpha = 0.12f),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(0.6.dp, GreenPrimary.copy(alpha = 0.4f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(
                            color = GreenPrimary,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "正在后台下载 $activeDownloadCount 项任务",
                            color = Color.White,
                            fontSize = 12.sp
                        )
                    }
                    TextButton(
                        onClick = onCancelAllDownloads,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text("全部取消", color = Color(0xFFFF8A65), fontSize = 12.sp)
                    }
                }
            }
        }

        // 本机导入进度卡片
        if (isImporting) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                colors = CardDefaults.cardColors(containerColor = DarkSurface),
                shape = RoundedCornerShape(10.dp)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "正在导入本机媒体...",
                            color = GreenPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        TextButton(
                            onClick = onCancelImport,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("取消", color = Color(0xFFFF5252), fontSize = 12.sp)
                        }
                    }
                    val total = importProgress?.totalFound ?: 0
                    val processed = importProgress?.processed ?: 0
                    if (total > 0) {
                        LinearProgressIndicator(
                            progress = { processed.toFloat() / total.toFloat() },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp),
                            color = GreenPrimary,
                            trackColor = Color.DarkGray
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp),
                            color = GreenPrimary,
                            trackColor = Color.DarkGray
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = importProgress?.currentTitle ?: "正在扫描文件...",
                            color = Color.LightGray,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (total > 0) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(text = "$processed / $total", color = Color.Gray, fontSize = 11.sp)
                        }
                    }
                }
            }
        }

        if (filteredOffline.isEmpty()) {
            EmptyStateView(
                message = when {
                    offlineSearchQuery.isNotBlank() -> "未找到匹配的离线曲目"
                    sourceFilter != OfflineSourceFilter.ALL -> "当前分类下暂无离线曲目"
                    else -> "暂无离线音乐\n可点击上方「导入本机」或在曲库中下载"
                }
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 16.dp)
            ) {
                itemsIndexed(
                    items = filteredOffline,
                    key = { _, song -> "${song.serverHash}_${song.userHash}_${song.id}" }
                ) { _, song ->
                    val dto = song.toMediaFileDto()
                    val isCurrent = currentSongId == song.id
                    val isImported = song.source == DownloadedSong.SOURCE_IMPORT
                    val sizeMb = song.sizeBytes / (1024f * 1024f)
                    val coverUrl = WebMusicNetwork.buildCoverUrl(activeServerUrl, dto.coverArt)

                    ListItem(
                        headlineContent = {
                            Text(
                                text = song.title,
                                color = if (isCurrent) GreenPrimary else Color.White,
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        supportingContent = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "${song.artist} • ${"%.1f".format(sizeMb)} MB",
                                    color = Color.Gray,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                CompactMediaBadges(
                                    song = dto,
                                    isDownloaded = true,
                                    isImported = isImported
                                )
                            }
                        },
                        leadingContent = {
                            MediaCover(
                                coverUrl = coverUrl,
                                isCurrent = isCurrent,
                                isPlaying = isPlaying,
                                isVideo = song.isVideo(),
                                size = 44.dp
                            )
                        },
                        trailingContent = {
                            AudioRowTrailingActions(
                                isFavorite = false,
                                showFavorite = false,
                                downloadProgress = null,
                                onMoreClick = { onOpenOfflineMore(song) }
                            )
                        },
                        modifier = Modifier
                            .clickable {
                                if (song.isVideo()) {
                                    onPlayOfflineVideo(song, filteredDtos)
                                } else {
                                    val audioList = filteredDtos.filter { !it.isVideo() }
                                    val audioIdx = audioList.indexOfFirst { it.id == song.id }
                                    if (audioIdx >= 0) {
                                        onPlayAudioList(audioList, audioIdx)
                                    }
                                }
                            }
                            .padding(horizontal = 6.dp)
                    )
                }
            }
        }
    }
}
