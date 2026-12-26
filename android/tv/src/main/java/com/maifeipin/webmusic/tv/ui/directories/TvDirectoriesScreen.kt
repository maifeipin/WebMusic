package com.maifeipin.webmusic.tv.ui.directories

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.maifeipin.webmusic.core.network.DirectoryNodeDto
import com.maifeipin.webmusic.core.player.PinnedVideoDirectory
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvContextMenuDialog
import com.maifeipin.webmusic.tv.ui.components.TvEmptyOrErrorCard
import com.maifeipin.webmusic.tv.ui.components.TvFolderTileCard
import com.maifeipin.webmusic.tv.ui.components.TvLoadingPane
import com.maifeipin.webmusic.tv.ui.components.TvMenuActionItem
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.host.WebMusicHostState

/**
 * TV 统一目录总览页（对应左侧导航「目录」栏目）：
 * 聚合展示：已固定常用视频目录、NAS 视频扫描源、NAS 音频扫描源，点击直达对应目录钻取页。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvDirectoriesScreen(
    host: WebMusicHostState,
    firstFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester,
    onOpenVideoDirectory: (DirectoryRef) -> Unit,
    onOpenAudioRootSource: (DirectoryNodeDto) -> Unit
) {
    val context = LocalContext.current
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val videoVm = host.library.videoViewModel
    val musicDirVm = host.library.musicDirectoryViewModel
    var menuPinned by remember { mutableStateOf<PinnedVideoDirectory?>(null) }

    LaunchedEffect(host.auth.isAuthenticated) {
        if (!host.auth.isAuthenticated) return@LaunchedEffect
        videoVm.refreshLocalStores(resolveNextUp = false)
        if (videoVm.rootSources.isEmpty() && !videoVm.isRootLoading) {
            videoVm.loadRootSources()
        }
        musicDirVm.onDirectoryTabActiveChanged(true)
    }

    val pinnedDirs = videoVm.pinnedDirectories
    val videoSources = videoVm.rootSources
    val audioSources = musicDirVm.rootSources
    val cols = layout.videoGridColumns

    LaunchedEffect(pinnedDirs.size, videoSources.size, audioSources.size) {
        if (pinnedDirs.isNotEmpty() || videoSources.isNotEmpty() || audioSources.isNotEmpty()) {
            runCatching { firstFocusRequester.requestFocus() }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "按物理 NAS 扫描源与常用固定目录直达浏览（保留多源隔离）",
                style = typography.subtitle.copy(color = TvColors.TextMuted)
            )
            TvActionChip(
                label = "刷新全部源",
                icon = Icons.Default.Refresh,
                onClick = {
                    videoVm.loadRootSources()
                    musicDirVm.loadRootSources()
                }
            )
        }

        if (videoVm.isRootLoading && musicDirVm.isRootLoading && videoSources.isEmpty() && audioSources.isEmpty()) {
            TvLoadingPane("正在扫描 NAS 视频与音频目录...")
        } else {
            var assignedFirst = false
            LazyVerticalGrid(
                columns = GridCells.Fixed(cols),
                contentPadding = PaddingValues(top = 6.dp, bottom = 44.dp),
                horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                verticalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                if (pinnedDirs.isNotEmpty()) {
                    item(span = { GridItemSpan(cols) }, key = "hub_hdr_pinned") {
                        Text(text = "常用固定目录（${pinnedDirs.size}）· 菜单键可取消固定", style = typography.sectionTitle)
                    }
                    itemsIndexed(pinnedDirs, key = { _, p -> "hub_pin_${p.stableKey}" }) { idx, pinned ->
                        val isFirst = !assignedFirst && idx == 0
                        if (isFirst) assignedFirst = true
                        TvFolderTileCard(
                            title = pinned.displayName,
                            subtitle = pinned.sourceName ?: pinned.path.ifBlank { "根目录" },
                            isPinned = true,
                            modifier = Modifier
                                .then(if (isFirst) Modifier.focusRequester(firstFocusRequester) else Modifier)
                                .focusProperties { if (idx % cols == 0) left = leftRailFocusRequester },
                            onMenuAction = { menuPinned = pinned },
                            onClick = { onOpenVideoDirectory(pinned.toDirectoryRef()) }
                        )
                    }
                }

                item(span = { GridItemSpan(cols) }, key = "hub_hdr_video") {
                    Text(
                        text = "NAS 视频目录源（${videoSources.size}）",
                        style = typography.sectionTitle,
                        modifier = Modifier.padding(top = if (pinnedDirs.isNotEmpty()) 8.dp else 0.dp)
                    )
                }
                if (videoSources.isEmpty()) {
                    item(span = { GridItemSpan(cols) }, key = "hub_video_empty") {
                        TvEmptyOrErrorCard(
                            title = if (videoVm.rootError != null) "视频目录加载失败" else "暂无视频扫描源",
                            subtitle = videoVm.rootError ?: "未发现可用视频目录",
                            actionLabel = "重试",
                            isError = videoVm.rootError != null,
                            icon = Icons.Default.Movie,
                            onAction = { videoVm.loadRootSources() }
                        )
                    }
                } else {
                    itemsIndexed(videoSources, key = { _, n -> "hub_vsrc_${n.sourceId}_${n.path}" }) { idx, node ->
                        val isFirst = !assignedFirst && idx == 0
                        if (isFirst) assignedFirst = true
                        TvFolderTileCard(
                            title = node.name.ifBlank { "视频源 #${node.sourceId ?: 0}" },
                            subtitle = if (node.count > 0) "${node.count} 部视频" else "点击浏览视频目录",
                            icon = Icons.Default.Movie,
                            modifier = Modifier
                                .then(if (isFirst) Modifier.focusRequester(firstFocusRequester) else Modifier)
                                .focusProperties { if (idx % cols == 0) left = leftRailFocusRequester },
                            onClick = {
                                val ref = DirectoryRef(
                                    sourceId = node.sourceId,
                                    path = node.dbPath?.takeIf { it.isNotBlank() } ?: "",
                                    displayName = node.name,
                                    parentPath = null,
                                    sourceName = node.name
                                )
                                onOpenVideoDirectory(ref)
                            }
                        )
                    }
                }

                item(span = { GridItemSpan(cols) }, key = "hub_hdr_audio") {
                    Text(
                        text = "NAS 音频目录源（${audioSources.size}）",
                        style = typography.sectionTitle,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                if (audioSources.isEmpty()) {
                    item(span = { GridItemSpan(cols) }, key = "hub_audio_empty") {
                        TvEmptyOrErrorCard(
                            title = if (musicDirVm.rootError != null) "音频目录加载失败" else "暂无音频扫描源",
                            subtitle = musicDirVm.rootError ?: "未发现可用音频目录",
                            actionLabel = "重试",
                            isError = musicDirVm.rootError != null,
                            icon = Icons.Default.MusicNote,
                            onAction = { musicDirVm.loadRootSources() }
                        )
                    }
                } else {
                    itemsIndexed(audioSources, key = { _, n -> "hub_asrc_${n.sourceId}_${n.path}" }) { idx, node ->
                        val isFirst = !assignedFirst && idx == 0
                        if (isFirst) assignedFirst = true
                        TvFolderTileCard(
                            title = node.name.ifBlank { "音频源 #${node.sourceId ?: 0}" },
                            subtitle = if (node.count > 0) "${node.count} 首音乐" else "点击浏览音频目录",
                            icon = Icons.Default.Folder,
                            accentColor = TvColors.LinkPublicBlue,
                            modifier = Modifier
                                .then(if (isFirst) Modifier.focusRequester(firstFocusRequester) else Modifier)
                                .focusProperties { if (idx % cols == 0) left = leftRailFocusRequester },
                            onClick = { onOpenAudioRootSource(node) }
                        )
                    }
                }
            }
        }
    }

    menuPinned?.let { pinned ->
        TvContextMenuDialog(
            title = pinned.displayName,
            subtitle = pinned.sourceName ?: pinned.path,
            actions = listOf(
                TvMenuActionItem("进入该目录") {
                    onOpenVideoDirectory(pinned.toDirectoryRef())
                },
                TvMenuActionItem("取消固定", isDanger = true) {
                    videoVm.unpinDirectory(pinned.stableKey)
                    Toast.makeText(context, "已取消固定「${pinned.displayName}」", Toast.LENGTH_SHORT).show()
                }
            ),
            onDismiss = { menuPinned = null }
        )
    }
}
