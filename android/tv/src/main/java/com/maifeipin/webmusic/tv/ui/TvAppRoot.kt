package com.maifeipin.webmusic.tv.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.maifeipin.webmusic.core.network.ActiveRouteKind
import com.maifeipin.webmusic.core.network.ResolvedNetworkRoute
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.tv.ui.auth.TvQrLoginScreen
import com.maifeipin.webmusic.tv.ui.directories.TvDirectoriesScreen
import com.maifeipin.webmusic.tv.ui.favorites.TvFavoritesScreen
import com.maifeipin.webmusic.tv.ui.focus.TvFocusMemory
import com.maifeipin.webmusic.tv.ui.home.TvHomePreviewScreen
import com.maifeipin.webmusic.tv.ui.music.TvFullMusicPlayerScreen
import com.maifeipin.webmusic.tv.ui.music.TvMusicScreen
import com.maifeipin.webmusic.tv.ui.music.TvMusicSubTab
import com.maifeipin.webmusic.tv.ui.navigation.TvLeftNavRail
import com.maifeipin.webmusic.tv.ui.navigation.TvNavDestination
import com.maifeipin.webmusic.tv.ui.navigation.TvNavRegistry
import com.maifeipin.webmusic.tv.ui.remote.LocalTvRemoteCommandBus
import com.maifeipin.webmusic.tv.ui.remote.TvRemoteCommandBus
import com.maifeipin.webmusic.tv.ui.search.TvSearchScreen
import com.maifeipin.webmusic.tv.ui.settings.TvSettingsScreen
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvFontScale
import com.maifeipin.webmusic.tv.ui.theme.TvLayoutSpec
import com.maifeipin.webmusic.tv.ui.theme.TvPreferences
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.tv.ui.theme.TvVideoViewMode
import com.maifeipin.webmusic.tv.ui.video.TvVideoScreen
import com.maifeipin.webmusic.ui.components.VideoPlayerDialog
import com.maifeipin.webmusic.ui.host.WebMusicHostState
import com.maifeipin.webmusic.ui.video.VideoHomeTab
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Android TV 独立应用视觉根容器（阶段 3.1E-2 完整全栏目版）：
 * - 自适应 TvLayoutSpec（960×540 / 1280×720 / 1920×1080 4K 电视）+ 三档字号全页面生效；
 * - 固定自适应左侧导航栏 + 7 大完整栏目（首页 / 视频 / 音乐 / 收藏 / 目录 / 搜索 / 设置）；
 * - 全屏视频播放浮层与全屏大字同步歌词浮层均隐藏左侧导航，关闭后自动递增 focusRestoreToken 恢复原目录/原条目焦点；
 * - 完整系统返回逐层退出（全屏播放器/歌词 → 子目录栈 → 内容焦点回侧栏 → 非首页回首页 → 首页双击退出）。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvAppRoot(
    host: WebMusicHostState,
    remoteCommandBus: TvRemoteCommandBus = remember { LocalTvRemoteCommandBus() }
) {
    val context = LocalContext.current
    val tvPrefs = remember(context) { TvPreferences.getInstance(context) }
    var fontScale by remember { mutableStateOf(tvPrefs.fontScale) }
    var videoViewMode by remember { mutableStateOf(tvPrefs.videoViewMode) }
    var showFullMusicPlayer by remember { mutableStateOf(false) }
    var focusRestoreToken by remember { mutableLongStateOf(0L) }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(TvColors.Background)
    ) {
        val layoutSpec = remember(maxWidth, maxHeight, fontScale) {
            TvLayoutSpec.compute(
                widthDp = maxWidth.value,
                heightDp = maxHeight.value,
                fontScale = fontScale
            )
        }

        TvTheme(layoutSpec = layoutSpec) {
            // 未登录态：全屏 TV 扫码登录页（隐藏侧栏）
            if (!host.auth.isAuthenticated) {
                TvQrLoginScreen(
                    authState = host.auth,
                    onCheckUpdate = { host.library.updateController.checkManually() }
                )
            } else {
                TvAuthenticatedShell(
                    host = host,
                    tvPrefs = tvPrefs,
                    fontScale = fontScale,
                    onChangeFontScale = { nextScale ->
                        fontScale = nextScale
                        tvPrefs.fontScale = nextScale
                    },
                    videoViewMode = videoViewMode,
                    onChangeVideoViewMode = { nextMode ->
                        videoViewMode = nextMode
                        tvPrefs.videoViewMode = nextMode
                    },
                    focusRestoreToken = focusRestoreToken,
                    onBumpFocusRestore = { focusRestoreToken++ },
                    onOpenFullMusicPlayer = { showFullMusicPlayer = true }
                )
            }

            // 全屏大字同步歌词与音频播控浮层（隐藏左侧导航栏）
            if (host.auth.isAuthenticated && showFullMusicPlayer && host.video.activeSong == null) {
                TvFullMusicPlayerScreen(
                    host = host,
                    onDismiss = {
                        showFullMusicPlayer = false
                        focusRestoreToken++
                    }
                )
            }

            // 全屏视频播放浮层（阶段 3.1E-3 将升级为 TvVideoPlayerOverlay，本阶段保持双内核播放能力并完善退出焦点恢复）
            val activeVideo = host.video.activeSong
            if (activeVideo != null) {
                val currentCtx = host.video.activeContext ?: VideoPlaybackContext.forMediaItem(activeVideo)
                Box(modifier = Modifier.fillMaxSize()) {
                    VideoPlayerDialog(
                        song = activeVideo,
                        serverUrl = host.auth.activeServerUrl,
                        token = host.auth.tokenManager.token,
                        username = host.auth.username,
                        localFilePath = host.video.activeLocalPath,
                        storageServerUrl = host.auth.serverUrl,
                        playlist = host.video.activePlaylist,
                        playbackContext = currentCtx,
                        watchRepository = host.library.videoViewModel.watchRepository,
                        startFromBeginning = host.video.startFromBeginning,
                        onSelectEpisode = { next -> host.video.selectEpisode(next) },
                        onSelectRecent = { rec ->
                            host.video.openVideo(
                                song = rec.toMediaFileDto(),
                                candidates = listOf(rec.toMediaFileDto()),
                                playbackContext = rec.toPlaybackContext(),
                                startFromBeginning = false
                            )
                        },
                        onProgressSaved = {
                            host.library.videoViewModel.refreshLocalStores(resolveNextUp = false)
                        },
                        onWatchCompletionChanged = {
                            host.library.videoViewModel.refreshLocalStores(resolveNextUp = true)
                        },
                        onDismiss = {
                            host.video.dismiss()
                            host.library.videoViewModel.refreshLocalStores(resolveNextUp = true)
                            focusRestoreToken++
                        }
                    )
                }
            }

            // TV 大字版应用更新弹窗
            TvUpdateDialogHost(controller = host.library.updateController)
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvAuthenticatedShell(
    host: WebMusicHostState,
    tvPrefs: TvPreferences,
    fontScale: TvFontScale,
    onChangeFontScale: (TvFontScale) -> Unit,
    videoViewMode: TvVideoViewMode,
    onChangeVideoViewMode: (TvVideoViewMode) -> Unit,
    focusRestoreToken: Long,
    onBumpFocusRestore: () -> Unit,
    onOpenFullMusicPlayer: () -> Unit
) {
    val context = LocalContext.current
    val layout = TvTheme.layout
    val navItems = remember { TvNavRegistry.defaultItems() }
    var selectedDestination by remember { mutableStateOf(TvNavDestination.HOME) }
    var musicSubTab by remember { mutableStateOf(TvMusicSubTab.ALL) }
    val focusMemory = remember { TvFocusMemory() }

    val railFocusRequesters = remember {
        TvNavDestination.values().associateWith { FocusRequester() }
    }
    val contentFocusRequesters = remember {
        TvNavDestination.values().associateWith { FocusRequester() }
    }
    var isFocusInContent by remember { mutableStateOf(false) }
    var lastBackPressMs by remember { mutableLongStateOf(0L) }

    val currentRailRequester = railFocusRequesters[selectedDestination] ?: remember { FocusRequester() }
    val currentContentRequester = contentFocusRequesters[selectedDestination] ?: remember { FocusRequester() }

    val currentAudioSong = remember(
        host.audio.currentMediaItem,
        host.library.historyState.items.size,
        host.library.mediaList.size
    ) {
        host.library.resolveRichSong(host.audio.currentMediaItem)
    }

    // 实时时钟（每 30 秒刷新一次，零高频重组）
    var clockText by remember { mutableStateOf(formatCurrentClock()) }
    LaunchedEffect(Unit) {
        while (true) {
            clockText = formatCurrentClock()
            delay(30_000L)
        }
    }

    // 分层系统返回键：内容区聚焦 → 先回左侧导航；侧栏非首页 → 回首页；侧栏在首页 → 双击退出
    // 注：视频目录钻取栈、音乐目录钻取栈、歌单详情栈各自内部注册更内层的 BackHandler，会优先拦截逐级返回。
    BackHandler(enabled = host.video.activeSong == null) {
        if (isFocusInContent) {
            runCatching { currentRailRequester.requestFocus() }
        } else if (selectedDestination != TvNavDestination.HOME) {
            selectedDestination = TvNavDestination.HOME
            runCatching { railFocusRequesters[TvNavDestination.HOME]?.requestFocus() }
        } else {
            val now = System.currentTimeMillis()
            if (now - lastBackPressMs <= 2000L) {
                (context as? android.app.Activity)?.finish()
            } else {
                lastBackPressMs = now
                Toast.makeText(context, "再按一次返回键退出 WebMusic TV", Toast.LENGTH_SHORT).show()
            }
        }
    }

    Row(modifier = Modifier.fillMaxSize()) {
        // 左侧固定自适应导航栏（常显图标 + 文字）
        TvLeftNavRail(
            items = navItems,
            selectedDestination = selectedDestination,
            railFocusRequesters = railFocusRequesters,
            currentAudioSong = currentAudioSong,
            isAudioPlaying = host.audio.isPlaying,
            onSelectDestination = { nextDest ->
                selectedDestination = nextDest
                onBumpFocusRestore()
            },
            onMoveFocusToContent = {
                runCatching { currentContentRequester.requestFocus() }
            },
            onMiniPlayerClick = {
                onOpenFullMusicPlayer()
            },
            modifier = Modifier.onFocusChanged { state ->
                if (state.hasFocus) isFocusInContent = false
            }
        )

        // 右侧主内容区
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(
                    top = layout.overscanVerticalDp.dp,
                    end = layout.overscanHorizontalDp.dp,
                    start = (layout.contentGutterDp / 2f).dp
                )
                .onFocusChanged { state ->
                    if (state.hasFocus) isFocusInContent = true
                }
                .focusGroup()
        ) {
            val resolvedRoute by host.auth.resolvedRouteFlow.collectAsState()
            TvTopHeaderBar(
                title = selectedDestination.label,
                resolvedRoute = resolvedRoute,
                username = host.auth.username,
                clockText = clockText
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                when (selectedDestination) {
                    TvNavDestination.HOME -> TvHomePreviewScreen(
                        host = host,
                        focusMemory = focusMemory,
                        firstFocusRequester = currentContentRequester,
                        leftRailFocusRequester = currentRailRequester,
                        focusRestoreToken = focusRestoreToken,
                        onNavigateToVideos = {
                            selectedDestination = TvNavDestination.VIDEO
                            onBumpFocusRestore()
                        },
                        onNavigateToRecentVideos = {
                            host.library.videoViewModel.selectHomeTab(VideoHomeTab.RECENT)
                            selectedDestination = TvNavDestination.VIDEO
                            onBumpFocusRestore()
                        },
                        onOpenVideoDirectory = { ref, highlightId ->
                            host.library.videoViewModel.openDirectory(ref = ref, highlightMediaId = highlightId)
                            selectedDestination = TvNavDestination.VIDEO
                            onBumpFocusRestore()
                        },
                        onNavigateToDirectories = {
                            selectedDestination = TvNavDestination.DIRECTORIES
                            onBumpFocusRestore()
                        },
                        onNavigateToMusic = {
                            selectedDestination = TvNavDestination.MUSIC
                            onBumpFocusRestore()
                        }
                    )
                    TvNavDestination.VIDEO -> TvVideoScreen(
                        host = host,
                        focusMemory = focusMemory,
                        viewMode = videoViewMode,
                        onChangeViewMode = onChangeVideoViewMode,
                        firstFocusRequester = currentContentRequester,
                        leftRailFocusRequester = currentRailRequester,
                        focusRestoreToken = focusRestoreToken,
                        onOpenGlobalSearch = {
                            selectedDestination = TvNavDestination.SEARCH
                        }
                    )
                    TvNavDestination.MUSIC -> TvMusicScreen(
                        host = host,
                        activeSubTab = musicSubTab,
                        onSelectSubTab = { musicSubTab = it },
                        focusMemory = focusMemory,
                        firstFocusRequester = currentContentRequester,
                        leftRailFocusRequester = currentRailRequester,
                        focusRestoreToken = focusRestoreToken,
                        onOpenFullLyricsPlayer = onOpenFullMusicPlayer
                    )
                    TvNavDestination.FAVORITES -> TvFavoritesScreen(
                        host = host,
                        focusMemory = focusMemory,
                        firstFocusRequester = currentContentRequester,
                        leftRailFocusRequester = currentRailRequester,
                        focusRestoreToken = focusRestoreToken,
                        onLocateVideoInDirectory = { video ->
                            host.library.videoViewModel.openVideoParentDirectory(video)
                            selectedDestination = TvNavDestination.VIDEO
                            onBumpFocusRestore()
                        },
                        onLocateAudioInDirectory = { song ->
                            host.library.musicDirectoryViewModel.openSongParentDirectory(song)
                            musicSubTab = TvMusicSubTab.DIRECTORY
                            selectedDestination = TvNavDestination.MUSIC
                            onBumpFocusRestore()
                        }
                    )
                    TvNavDestination.DIRECTORIES -> TvDirectoriesScreen(
                        host = host,
                        firstFocusRequester = currentContentRequester,
                        leftRailFocusRequester = currentRailRequester,
                        onOpenVideoDirectory = { ref ->
                            host.library.videoViewModel.openDirectory(ref = ref)
                            selectedDestination = TvNavDestination.VIDEO
                            onBumpFocusRestore()
                        },
                        onOpenAudioRootSource = { node ->
                            host.library.musicDirectoryViewModel.openRootSource(node)
                            musicSubTab = TvMusicSubTab.DIRECTORY
                            selectedDestination = TvNavDestination.MUSIC
                            onBumpFocusRestore()
                        }
                    )
                    TvNavDestination.SEARCH -> TvSearchScreen(
                        host = host,
                        tvPrefs = tvPrefs,
                        focusMemory = focusMemory,
                        firstFocusRequester = currentContentRequester,
                        leftRailFocusRequester = currentRailRequester,
                        focusRestoreToken = focusRestoreToken,
                        onLocateVideoInDirectory = { video ->
                            host.library.videoViewModel.openVideoParentDirectory(video)
                            selectedDestination = TvNavDestination.VIDEO
                            onBumpFocusRestore()
                        },
                        onLocateAudioInDirectory = { song ->
                            host.library.musicDirectoryViewModel.openSongParentDirectory(song)
                            musicSubTab = TvMusicSubTab.DIRECTORY
                            selectedDestination = TvNavDestination.MUSIC
                            onBumpFocusRestore()
                        }
                    )
                    TvNavDestination.SETTINGS -> TvSettingsScreen(
                        host = host,
                        currentFontScale = fontScale,
                        onChangeFontScale = onChangeFontScale,
                        firstFocusRequester = currentContentRequester,
                        leftRailFocusRequester = currentRailRequester
                    )
                }
            }
        }
    }
}

@Composable
private fun TvTopHeaderBar(
    title: String,
    resolvedRoute: ResolvedNetworkRoute,
    username: String?,
    clockText: String
) {
    val typography = TvTheme.typography
    val linkColor = when (resolvedRoute.activeKind) {
        ActiveRouteKind.LAN_DIRECT -> TvColors.AccentGreen
        ActiveRouteKind.TAILSCALE -> Color(0xFFBA68C8)
        ActiveRouteKind.PUBLIC_HTTPS -> TvColors.LinkPublicBlue
    }
    val linkText = buildString {
        append(resolvedRoute.activeKind.shortLabel)
        resolvedRoute.latencyMs?.let { append(" ${it}ms") }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = title, style = typography.pageTitle)

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 简洁 NAS 连接形态与响应延迟徽章
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = TvColors.Surface,
                border = BorderStroke(1.dp, TvColors.SubtleBorder)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(linkColor)
                    )
                    Text(
                        text = linkText,
                        style = typography.badge.copy(color = linkColor)
                    )
                    if (!username.isNullOrBlank()) {
                        Text(
                            text = "· $username",
                            style = typography.badge.copy(color = TvColors.TextSecondary)
                        )
                    }
                }
            }

            // 客厅大字时钟
            Text(
                text = clockText,
                style = typography.sectionTitle.copy(
                    color = TvColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold
                )
            )
        }
    }
}

private fun formatCurrentClock(): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
