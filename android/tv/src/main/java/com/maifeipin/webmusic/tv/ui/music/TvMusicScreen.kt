package com.maifeipin.webmusic.tv.ui.music

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.PlaylistDetailDto
import com.maifeipin.webmusic.core.network.PlaylistSummaryDto
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvAlbumSquareCard
import com.maifeipin.webmusic.tv.ui.components.TvContextMenuDialog
import com.maifeipin.webmusic.tv.ui.components.TvEmptyOrErrorCard
import com.maifeipin.webmusic.tv.ui.components.TvFolderTileCard
import com.maifeipin.webmusic.tv.ui.components.TvLoadingPane
import com.maifeipin.webmusic.tv.ui.components.TvMenuActionItem
import com.maifeipin.webmusic.tv.ui.components.TvMusicRow
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.focus.TvFocusMemory
import com.maifeipin.webmusic.tv.ui.focus.TvFocusSnapshot
import com.maifeipin.webmusic.tv.ui.focus.TvRestoreListFocusEffect
import com.maifeipin.webmusic.tv.ui.focus.rememberTvItemFocusRegistry
import com.maifeipin.webmusic.tv.ui.focus.tvFocusItem
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.tv.ui.video.TvPagingFooterButton
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.host.WebMusicHostState
import com.maifeipin.webmusic.ui.music.AudioDirectoryViewState
import com.maifeipin.webmusic.ui.music.MusicDirectoryViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class TvMusicSubTab(val label: String) {
    ALL("全部音乐"),
    DIRECTORY("音乐目录"),
    PLAYLISTS("歌单")
}

/**
 * TV 音乐完整页（阶段 3.1E-2）：
 * - 全部音乐（真分页曲库 + 正在播放高亮 + 菜单下一首/收藏/定位目录）；
 * - 音乐目录（多级钻取、面包屑、递归/排序、「播放本目录」调用完整滑动窗口队列、返回键逐级回退并恢复焦点）；
 * - 歌单（方形封面网格 + 歌单详情播放）；
 * - 顶部快捷入口直达全屏大字歌词与播控队列页。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvMusicScreen(
    host: WebMusicHostState,
    activeSubTab: TvMusicSubTab,
    onSelectSubTab: (TvMusicSubTab) -> Unit,
    focusMemory: TvFocusMemory,
    firstFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onAudioDirectoryPopBack: () -> Unit = { host.library.musicDirectoryViewModel.popBack() },
    onOpenFullLyricsPlayer: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val musicDirVm = host.library.musicDirectoryViewModel
    var selectedPlaylist by remember { mutableStateOf<PlaylistSummaryDto?>(null) }
    var playlistDetail by remember { mutableStateOf<PlaylistDetailDto?>(null) }
    var isPlaylistDetailLoading by remember { mutableStateOf(false) }
    var playlistDetailError by remember { mutableStateOf<String?>(null) }
    var menuSong by remember { mutableStateOf<MediaFileDto?>(null) }

    LaunchedEffect(activeSubTab, host.auth.isAuthenticated) {
        if (!host.auth.isAuthenticated) return@LaunchedEffect
        when (activeSubTab) {
            TvMusicSubTab.ALL -> {
                if (!host.library.hasLoadedAudioLibrary && !host.library.isLibraryLoading) {
                    host.library.queryAudioLibrary(page = 1, append = false)
                }
            }
            TvMusicSubTab.DIRECTORY -> {
                musicDirVm.onDirectoryTabActiveChanged(true)
            }
            TvMusicSubTab.PLAYLISTS -> {
                if (host.library.playlists.isEmpty() && !host.library.isPlaylistsLoading) {
                    host.library.loadPlaylists()
                }
            }
        }
    }

    fun openPlaylistDetail(summary: PlaylistSummaryDto) {
        selectedPlaylist = summary
        playlistDetail = null
        playlistDetailError = null
        scope.launch {
            isPlaylistDetailLoading = true
            try {
                val api = WebMusicNetwork.createApi(host.auth.tokenManager)
                playlistDetail = withContext(Dispatchers.IO) { api.getPlaylist(summary.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                playlistDetailError = "加载歌单失败：${e.message ?: "请检查网络"}"
            } finally {
                isPlaylistDetailLoading = false
            }
        }
    }

    // 目录钻取栈 / 歌单详情页按返回键优先回退一层
    BackHandler(
        enabled = host.video.activeSong == null && (
            (activeSubTab == TvMusicSubTab.DIRECTORY && musicDirVm.navStack.canPop) ||
                (activeSubTab == TvMusicSubTab.PLAYLISTS && selectedPlaylist != null)
            )
    ) {
        if (activeSubTab == TvMusicSubTab.PLAYLISTS && selectedPlaylist != null) {
            selectedPlaylist = null
            playlistDetail = null
        } else if (activeSubTab == TvMusicSubTab.DIRECTORY) {
            onAudioDirectoryPopBack()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 顶部子页签 + 全屏歌词播控入口
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvMusicSubTab.values().forEachIndexed { idx, tab ->
                    TvActionChip(
                        label = tab.label,
                        selected = activeSubTab == tab,
                        modifier = Modifier
                            .then(if (idx == 0) Modifier.focusRequester(firstFocusRequester) else Modifier)
                            .focusProperties { if (idx == 0) left = leftRailFocusRequester },
                        onClick = {
                            if (tab != TvMusicSubTab.PLAYLISTS) {
                                selectedPlaylist = null
                            }
                            onSelectSubTab(tab)
                        }
                    )
                }
            }

            if (host.audio.currentMediaItem != null) {
                TvFocusButton(
                    text = if (host.audio.isPlaying) "全屏歌词 · 播放中" else "全屏歌词 · 播控",
                    isPrimary = true,
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Lyrics,
                            contentDescription = null,
                            tint = Color.Black,
                            modifier = Modifier.size(22.dp)
                        )
                    },
                    onClick = onOpenFullLyricsPlayer
                )
            }
        }

        when (activeSubTab) {
            TvMusicSubTab.ALL -> {
                TvMusicAllLibraryPane(
                    host = host,
                    focusMemory = focusMemory,
                    leftRailFocusRequester = leftRailFocusRequester,
                    firstFocusRequester = firstFocusRequester,
                    focusRestoreToken = focusRestoreToken,
                    onMenuSong = { menuSong = it }
                )
            }
            TvMusicSubTab.DIRECTORY -> {
                TvMusicDirectoryPane(
                    host = host,
                    musicDirVm = musicDirVm,
                    focusMemory = focusMemory,
                    leftRailFocusRequester = leftRailFocusRequester,
                    firstFocusRequester = firstFocusRequester,
                    focusRestoreToken = focusRestoreToken,
                    onAudioDirectoryPopBack = onAudioDirectoryPopBack,
                    onMenuSong = { menuSong = it }
                )
            }
            TvMusicSubTab.PLAYLISTS -> {
                val activePl = selectedPlaylist
                if (activePl != null) {
                    TvPlaylistDetailPane(
                        host = host,
                        summary = activePl,
                        detail = playlistDetail,
                        isLoading = isPlaylistDetailLoading,
                        error = playlistDetailError,
                        leftRailFocusRequester = leftRailFocusRequester,
                        onBack = {
                            selectedPlaylist = null
                            playlistDetail = null
                        },
                        onRetry = { openPlaylistDetail(activePl) },
                        onMenuSong = { menuSong = it }
                    )
                } else {
                    TvPlaylistsGridPane(
                        host = host,
                        leftRailFocusRequester = leftRailFocusRequester,
                        onSelectPlaylist = { openPlaylistDetail(it) }
                    )
                }
            }
        }
    }

    menuSong?.let { song ->
        val isFav = host.library.favoriteSongIds.contains(song.id)
        TvContextMenuDialog(
            title = song.title ?: "未知曲目 #${song.id}",
            subtitle = listOfNotNull(song.artist, song.album).joinToString(" · ").ifEmpty { song.filePath },
            actions = buildList {
                add(
                    TvMenuActionItem("下一首播放", "插入到当前播放队列的下一曲") {
                        host.audio.onPlayNextSong(song)
                    }
                )
                add(
                    TvMenuActionItem(if (isFav) "取消收藏" else "加入收藏") {
                        host.library.toggleFavorite(song.id)
                        Toast.makeText(context, if (isFav) "已取消收藏" else "已加入收藏", Toast.LENGTH_SHORT).show()
                    }
                )
                if (!song.parentPath.isNullOrBlank() || !song.filePath.isNullOrBlank()) {
                    add(
                        TvMenuActionItem("定位到所在音频目录") {
                            musicDirVm.openSongParentDirectory(song)
                            onSelectSubTab(TvMusicSubTab.DIRECTORY)
                        }
                    )
                }
                if (host.audio.currentMediaItem != null) {
                    add(
                        TvMenuActionItem("打开全屏歌词与队列") {
                            onOpenFullLyricsPlayer()
                        }
                    )
                }
            },
            onDismiss = { menuSong = null }
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvMusicAllLibraryPane(
    host: WebMusicHostState,
    focusMemory: TvFocusMemory,
    leftRailFocusRequester: FocusRequester,
    firstFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onMenuSong: (MediaFileDto) -> Unit
) {
    val songs = host.library.mediaList
    val currentId = host.audio.currentMediaItem?.mediaId?.toIntOrNull()
    val listState = rememberLazyListState()
    val registry = rememberTvItemFocusRegistry()
    val routeKey = "tv_music_all"
    val itemKeys = remember(songs.size, songs.firstOrNull()?.id, songs.lastOrNull()?.id) {
        songs.map { "ms_${it.id}" }
    }

    TvRestoreListFocusEffect(
        restoreToken = focusRestoreToken,
        listState = listState,
        itemKeys = itemKeys,
        snapshot = focusMemory.get(routeKey),
        registry = registry,
        fallbackRequester = firstFocusRequester,
        enabled = songs.isNotEmpty()
    )

    when {
        host.library.isLibraryLoading && songs.isEmpty() -> TvLoadingPane("正在加载音乐曲库...")
        host.library.libraryError != null && songs.isEmpty() -> {
            TvEmptyOrErrorCard(
                title = "加载音乐曲库失败",
                subtitle = host.library.libraryError ?: "请检查网络",
                actionLabel = "重试",
                isError = true,
                icon = Icons.Default.MusicNote,
                onAction = { host.library.queryAudioLibrary(page = 1, append = false) }
            )
        }
        songs.isEmpty() -> {
            TvEmptyOrErrorCard(
                title = "曲库为空",
                subtitle = "暂无可播放音频曲目",
                actionLabel = "刷新",
                icon = Icons.Default.MusicNote,
                onAction = { host.library.queryAudioLibrary(page = 1, append = false) }
            )
        }
        else -> {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(top = 4.dp, bottom = 44.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(songs, key = { _, s -> "ms_${s.id}" }) { idx, song ->
                    val itemKey = "ms_${song.id}"
                    TvMusicRow(
                        song = song,
                        serverUrl = host.auth.activeServerUrl,
                        isCurrent = currentId == song.id,
                        isPlaying = currentId == song.id && host.audio.isPlaying,
                        isFavorite = host.library.favoriteSongIds.contains(song.id),
                        indexLabel = "${idx + 1}",
                        modifier = Modifier
                            .tvFocusItem(registry, itemKey)
                            .focusProperties { left = leftRailFocusRequester },
                        onFocused = {
                            registry.markFocused(itemKey)
                            focusMemory.save(
                                TvFocusSnapshot(
                                    routeKey = routeKey,
                                    itemKey = itemKey,
                                    itemIndex = idx,
                                    firstVisibleIndex = listState.firstVisibleItemIndex,
                                    scrollOffset = listState.firstVisibleItemScrollOffset
                                )
                            )
                            if (idx >= songs.size - 8 &&
                                songs.size < host.library.totalSongs &&
                                !host.library.isLibraryLoading &&
                                host.library.libraryError == null
                            ) {
                                host.library.queryAudioLibrary(page = host.library.currentPage + 1, append = true)
                            }
                        },
                        onMenuAction = { onMenuSong(song) },
                        onClick = { host.audio.onPlaySongFromList(songs.toList(), idx) }
                    )
                }

                if (songs.size < host.library.totalSongs || host.library.libraryError != null) {
                    item(key = "ms_more") {
                        TvPagingFooterButton(
                            isLoading = host.library.isLibraryLoading,
                            error = host.library.libraryError,
                            loaded = songs.size,
                            total = host.library.totalSongs,
                            onLoadMore = {
                                host.library.queryAudioLibrary(page = host.library.currentPage + 1, append = true)
                            }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvMusicDirectoryPane(
    host: WebMusicHostState,
    musicDirVm: MusicDirectoryViewModel,
    focusMemory: TvFocusMemory,
    leftRailFocusRequester: FocusRequester,
    firstFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onAudioDirectoryPopBack: () -> Unit,
    onMenuSong: (MediaFileDto) -> Unit
) {
    val dirState = musicDirVm.directoryState
    if (dirState == null) {
        val sources = musicDirVm.rootSources
        val layout = TvTheme.layout
        when {
            musicDirVm.isRootLoading && sources.isEmpty() -> TvLoadingPane("正在加载音频目录...")
            musicDirVm.rootError != null && sources.isEmpty() -> {
                TvEmptyOrErrorCard(
                    title = "加载音频目录失败",
                    subtitle = musicDirVm.rootError ?: "请检查网络",
                    actionLabel = "重试",
                    isError = true,
                    icon = Icons.Default.Folder,
                    onAction = { musicDirVm.loadRootSources() }
                )
            }
            sources.isEmpty() -> {
                TvEmptyOrErrorCard(
                    title = "暂无音频扫描源",
                    subtitle = "请在服务端配置音乐目录后刷新",
                    actionLabel = "刷新",
                    icon = Icons.Default.Folder,
                    onAction = { musicDirVm.loadRootSources() }
                )
            }
            else -> {
                val cols = layout.videoGridColumns
                LazyVerticalGrid(
                    columns = GridCells.Fixed(cols),
                    contentPadding = PaddingValues(top = 6.dp, bottom = 40.dp),
                    horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                    verticalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    itemsIndexed(sources, key = { _, n -> "asrc_${n.sourceId}_${n.path}" }) { idx, node ->
                        TvFolderTileCard(
                            title = node.name.ifBlank { "音频源 #${node.sourceId ?: 0}" },
                            subtitle = if (node.count > 0) "${node.count} 首音乐" else "点击浏览音频目录",
                            icon = Icons.Default.MusicNote,
                            modifier = Modifier.focusProperties {
                                if (idx % cols == 0) left = leftRailFocusRequester
                            },
                            onClick = { musicDirVm.openRootSource(node) }
                        )
                    }
                }
            }
        }
    } else {
        TvAudioDirectoryDetail(
            host = host,
            musicDirVm = musicDirVm,
            dirState = dirState,
            focusMemory = focusMemory,
            leftRailFocusRequester = leftRailFocusRequester,
            firstFocusRequester = firstFocusRequester,
            focusRestoreToken = focusRestoreToken,
            onAudioDirectoryPopBack = onAudioDirectoryPopBack,
            onMenuSong = onMenuSong
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvAudioDirectoryDetail(
    host: WebMusicHostState,
    musicDirVm: MusicDirectoryViewModel,
    dirState: AudioDirectoryViewState,
    focusMemory: TvFocusMemory,
    leftRailFocusRequester: FocusRequester,
    firstFocusRequester: FocusRequester,
    focusRestoreToken: Long,
    onAudioDirectoryPopBack: () -> Unit,
    onMenuSong: (MediaFileDto) -> Unit
) {
    val typography = TvTheme.typography
    val currentId = host.audio.currentMediaItem?.mediaId?.toIntOrNull()
    val listState = rememberLazyListState()
    val registry = rememberTvItemFocusRegistry()
    val routeKey = "audio_dir:${dirState.ref.stableKey}"

    val subfolders = dirState.subfolders
    val songs = dirState.songs
    val allKeys = remember(dirState.ref.stableKey, subfolders, songs) {
        buildList {
            subfolders.forEach { add("adir_${it.sourceId}_${it.path}") }
            songs.forEach { add("asong_${it.id}") }
        }
    }

    TvRestoreListFocusEffect(
        restoreToken = "${dirState.ref.stableKey}|$focusRestoreToken|${dirState.isLoading}",
        listState = listState,
        itemKeys = allKeys,
        snapshot = focusMemory.get(routeKey),
        registry = registry,
        fallbackRequester = firstFocusRequester,
        enabled = !dirState.isLoading && allKeys.isNotEmpty()
    )

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 面包屑栏
        val breadcrumbs = remember(dirState.ref) { dirState.ref.breadcrumbSegments() }
        LazyRow(
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            item(key = "abc_back") {
                TvActionChip(
                    label = "返回上级",
                    icon = Icons.AutoMirrored.Filled.ArrowBack,
                    modifier = Modifier.focusProperties { left = leftRailFocusRequester },
                    onClick = { onAudioDirectoryPopBack() }
                )
            }
            item(key = "abc_root") {
                TvActionChip(label = "全部音频源", onClick = { musicDirVm.navigateToRoot() })
            }
            itemsIndexed(breadcrumbs, key = { i, seg -> "abc_${i}_${seg.stableKey}" }) { i, seg ->
                val isCurrent = i == breadcrumbs.lastIndex
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(text = "›", style = typography.subtitle.copy(color = TvColors.TextMuted))
                    TvActionChip(
                        label = seg.displayName.ifBlank { "目录" },
                        selected = isCurrent,
                        onClick = { if (!isCurrent) musicDirVm.navigateToBreadcrumb(seg) }
                    )
                }
            }
        }

        // 操作栏：播放本目录（完整窗口队列）+ 含子目录 + 排序
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (dirState.totalSongs > 0 || songs.isNotEmpty()) {
                item(key = "aact_playall") {
                    TvFocusButton(
                        text = "播放本目录（${maxOf(dirState.totalSongs, songs.size)} 首）",
                        isPrimary = true,
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null,
                                tint = Color.Black,
                                modifier = Modifier.size(22.dp)
                            )
                        },
                        modifier = Modifier.focusProperties { left = leftRailFocusRequester },
                        onClick = { host.audio.onPlayDirectoryQueue(dirState, null) }
                    )
                }
            }
            item(key = "aact_rec") {
                TvActionChip(
                    label = if (dirState.recursive) "含子目录：开" else "含子目录：关",
                    selected = dirState.recursive,
                    icon = Icons.Default.AccountTree,
                    onClick = { musicDirVm.toggleRecursive(!dirState.recursive) }
                )
            }
            item(key = "aact_sort") {
                TvActionChip(
                    label = if (dirState.sortDescending) "倒序" else "正序",
                    icon = Icons.AutoMirrored.Filled.Sort,
                    onClick = { musicDirVm.toggleSortOrder() }
                )
            }
        }

        when {
            dirState.isLoading && songs.isEmpty() && subfolders.isEmpty() -> {
                TvLoadingPane("正在加载「${dirState.ref.displayName}」...")
            }
            dirState.error != null && songs.isEmpty() && subfolders.isEmpty() -> {
                TvEmptyOrErrorCard(
                    title = "目录加载失败",
                    subtitle = dirState.error ?: "请检查网络",
                    actionLabel = "重试",
                    isError = true,
                    onAction = { musicDirVm.reloadCurrentDirectory() }
                )
            }
            songs.isEmpty() && subfolders.isEmpty() -> {
                TvEmptyOrErrorCard(
                    title = "当前目录暂无直属音频",
                    subtitle = if (!dirState.recursive) "可开启「含子目录」递归查看全部歌曲" else "未找到音频文件",
                    actionLabel = if (!dirState.recursive) "开启含子目录" else "返回上级",
                    onAction = {
                        if (!dirState.recursive) musicDirVm.toggleRecursive(true) else musicDirVm.popBack()
                    }
                )
            }
            else -> {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(top = 4.dp, bottom = 44.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    itemsIndexed(subfolders, key = { _, f -> "adir_${f.sourceId}_${f.path}" }) { idx, folder ->
                        val itemKey = "adir_${folder.sourceId}_${folder.path}"
                        TvFolderTileCard(
                            title = folder.name.ifBlank { DirectoryRef.leafNameOf(folder.path) },
                            subtitle = if (folder.count > 0) "${folder.count} 首音乐" else "子目录",
                            icon = Icons.Default.Folder,
                            modifier = Modifier
                                .tvFocusItem(registry, itemKey)
                                .focusProperties { left = leftRailFocusRequester },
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
                            },
                            onClick = {
                                val targetPath = folder.dbPath?.takeIf { it.isNotBlank() } ?: folder.path
                                val nextRef = DirectoryRef(
                                    sourceId = folder.sourceId ?: dirState.ref.sourceId,
                                    path = targetPath,
                                    displayName = folder.name.ifBlank { DirectoryRef.leafNameOf(targetPath) },
                                    parentPath = dirState.ref.normalizedPath,
                                    sourceName = dirState.ref.sourceName
                                )
                                musicDirVm.openDirectory(nextRef)
                            }
                        )
                    }

                    itemsIndexed(songs, key = { _, s -> "asong_${s.id}" }) { idx, song ->
                        val itemKey = "asong_${song.id}"
                        TvMusicRow(
                            song = song,
                            serverUrl = host.auth.activeServerUrl,
                            isCurrent = currentId == song.id,
                            isPlaying = currentId == song.id && host.audio.isPlaying,
                            isFavorite = host.library.favoriteSongIds.contains(song.id),
                            indexLabel = "${idx + 1}",
                            modifier = Modifier
                                .tvFocusItem(registry, itemKey)
                                .focusProperties { left = leftRailFocusRequester },
                            onFocused = {
                                focusMemory.save(
                                    TvFocusSnapshot(
                                        routeKey = routeKey,
                                        itemKey = itemKey,
                                        itemIndex = subfolders.size + idx,
                                        firstVisibleIndex = listState.firstVisibleItemIndex,
                                        scrollOffset = listState.firstVisibleItemScrollOffset
                                    )
                                )
                                if (idx >= songs.size - 8 && dirState.hasMore && !dirState.isLoadingMore && dirState.error == null) {
                                    musicDirVm.loadNextPage()
                                }
                            },
                            onMenuAction = { onMenuSong(song) },
                            onClick = { host.audio.onPlayDirectoryQueue(dirState, song.id) }
                        )
                    }

                    if (dirState.hasMore || dirState.error != null) {
                        item(key = "adir_more") {
                            TvPagingFooterButton(
                                isLoading = dirState.isLoadingMore,
                                error = dirState.error,
                                loaded = songs.size,
                                total = dirState.totalSongs,
                                onLoadMore = { musicDirVm.loadNextPage() }
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvPlaylistsGridPane(
    host: WebMusicHostState,
    leftRailFocusRequester: FocusRequester,
    onSelectPlaylist: (PlaylistSummaryDto) -> Unit
) {
    val layout = TvTheme.layout
    val playlists = host.library.playlists

    when {
        host.library.isPlaylistsLoading && playlists.isEmpty() -> TvLoadingPane("正在加载歌单...")
        host.library.playlistsError != null && playlists.isEmpty() -> {
            TvEmptyOrErrorCard(
                title = "加载歌单失败",
                subtitle = host.library.playlistsError ?: "请检查网络",
                actionLabel = "重试",
                isError = true,
                onAction = { host.library.loadPlaylists() }
            )
        }
        playlists.isEmpty() -> {
            TvEmptyOrErrorCard(
                title = "还没有自建歌单",
                subtitle = "在手机端或 Web 端创建的歌单将同步展示在这里",
                actionLabel = "刷新",
                icon = Icons.AutoMirrored.Filled.QueueMusic,
                onAction = { host.library.loadPlaylists() }
            )
        }
        else -> {
            val cols = layout.albumColumns
            LazyVerticalGrid(
                columns = GridCells.Fixed(cols),
                contentPadding = PaddingValues(top = 6.dp, bottom = 44.dp),
                horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                verticalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(playlists, key = { _, p -> "pl_${p.id}" }) { idx, pl ->
                    TvAlbumSquareCard(
                        title = pl.name,
                        subtitle = "${pl.count} 首曲目",
                        coverUrl = WebMusicNetwork.buildCoverUrl(host.auth.activeServerUrl, pl.coverArt),
                        cardSizeDp = layout.albumCardSizeDp,
                        fallbackIcon = Icons.AutoMirrored.Filled.QueueMusic,
                        modifier = Modifier.focusProperties {
                            if (idx % cols == 0) left = leftRailFocusRequester
                        },
                        onClick = { onSelectPlaylist(pl) }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvPlaylistDetailPane(
    host: WebMusicHostState,
    summary: PlaylistSummaryDto,
    detail: PlaylistDetailDto?,
    isLoading: Boolean,
    error: String?,
    leftRailFocusRequester: FocusRequester,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onMenuSong: (MediaFileDto) -> Unit
) {
    val typography = TvTheme.typography
    val songs = remember(detail) {
        detail?.songs?.mapNotNull { it.song?.toMediaFileDto() }.orEmpty()
    }
    val currentId = host.audio.currentMediaItem?.mediaId?.toIntOrNull()

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            TvActionChip(
                label = "返回歌单",
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                modifier = Modifier.focusProperties { left = leftRailFocusRequester },
                onClick = onBack
            )
            Text(text = summary.name, style = typography.sectionTitle)
            Text(
                text = "共 ${if (detail != null) songs.size else summary.count} 首",
                style = typography.subtitle.copy(color = TvColors.TextMuted)
            )
            Spacer(modifier = Modifier.weight(1f))
            if (songs.isNotEmpty()) {
                TvFocusButton(
                    text = "播放全部",
                    isPrimary = true,
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = Color.Black,
                            modifier = Modifier.size(22.dp)
                        )
                    },
                    onClick = { host.audio.onPlaySongFromList(songs, 0) }
                )
            }
        }

        when {
            isLoading -> TvLoadingPane("正在加载歌单「${summary.name}」...")
            error != null -> TvEmptyOrErrorCard(
                title = "加载歌单详情失败",
                subtitle = error,
                actionLabel = "重试",
                isError = true,
                onAction = onRetry
            )
            songs.isEmpty() -> TvEmptyOrErrorCard(
                title = "该歌单暂无歌曲",
                subtitle = "可在手机或 Web 端向该歌单添加曲目",
                actionLabel = "返回",
                onAction = onBack
            )
            else -> {
                LazyColumn(
                    contentPadding = PaddingValues(top = 4.dp, bottom = 44.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    itemsIndexed(songs, key = { idx, s -> "plsong_${idx}_${s.id}" }) { idx, song ->
                        TvMusicRow(
                            song = song,
                            serverUrl = host.auth.activeServerUrl,
                            isCurrent = currentId == song.id,
                            isPlaying = currentId == song.id && host.audio.isPlaying,
                            isFavorite = host.library.favoriteSongIds.contains(song.id),
                            indexLabel = "${idx + 1}",
                            modifier = Modifier.focusProperties { left = leftRailFocusRequester },
                            onMenuAction = { onMenuSong(song) },
                            onClick = { host.audio.onPlaySongFromList(songs, idx) }
                        )
                    }
                }
            }
        }
    }
}
