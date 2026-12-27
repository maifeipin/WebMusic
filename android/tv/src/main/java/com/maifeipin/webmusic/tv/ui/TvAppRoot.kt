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
import androidx.compose.runtime.rememberCoroutineScope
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
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.ui.directory.DirectoryLocateRequest
import com.maifeipin.webmusic.ui.directory.DirectoryMediaFilter
import com.maifeipin.webmusic.ui.directory.DirectoryRef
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
import com.maifeipin.webmusic.tv.ui.player.TvVideoPlayerScreen
import com.maifeipin.webmusic.tv.ui.remote.LocalTvRemoteCommandBus
import com.maifeipin.webmusic.tv.ui.remote.TvRemoteCommandBus
import com.maifeipin.webmusic.tv.ui.search.TvSearchScreen
import com.maifeipin.webmusic.tv.ui.search.TvSearchStateHolder
import com.maifeipin.webmusic.tv.ui.settings.TvSettingsScreen
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvFontScale
import com.maifeipin.webmusic.tv.ui.theme.TvLayoutSpec
import com.maifeipin.webmusic.tv.ui.theme.TvPreferences
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.tv.ui.theme.TvVideoViewMode
import com.maifeipin.webmusic.tv.ui.video.TvPersonWorksScreen
import com.maifeipin.webmusic.tv.ui.video.TvVideoScreen
import com.maifeipin.webmusic.tv.ui.video.TvVideoWorkDetailScreen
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

            // TV 专属全屏遥控视频播放器（复用共享 VideoPlayerCoreHost，双内核/MediaSession/进度/完播统一收口）
            val activeVideo = host.video.activeSong
            if (activeVideo != null) {
                val currentCtx = host.video.activeContext ?: VideoPlaybackContext.forMediaItem(activeVideo)
                Box(modifier = Modifier.fillMaxSize()) {
                    TvVideoPlayerScreen(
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
                            host.video.onPlaybackProgressHeartbeat()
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
    val shellScope = rememberCoroutineScope()
    val navItems = remember { TvNavRegistry.defaultItems() }
    var selectedDestination by remember { mutableStateOf(TvNavDestination.HOME) }
    var preferVideoPosterWall by remember { mutableStateOf(true) }
    var musicSubTab by remember { mutableStateOf(TvMusicSubTab.ALL) }
    val focusMemory = remember { TvFocusMemory() }
    val searchState = remember(tvPrefs) { TvSearchStateHolder(shellScope, tvPrefs) }

    // 记录从「搜索 / 收藏 / 首页」定位进入视频、音频或统一目录浏览器时的返回锚点，形成完整闭环：
    // 搜索 → 定位目录 → 自动展开祖先并高亮 → 播放 → 返回目录 → 返回原搜索结果及焦点
    var videoReturnOrigin by remember { mutableStateOf<Pair<TvNavDestination, Int>?>(null) }
    var audioReturnOrigin by remember { mutableStateOf<Pair<TvNavDestination, Int>?>(null) }
    var pendingDirectoryLocate by remember { mutableStateOf<DirectoryLocateRequest?>(null) }
    var directoryReturnOrigin by remember { mutableStateOf<TvNavDestination?>(null) }
    var directoryReturnEntryKey by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(host.auth.sessionRevision) {
        if (!host.auth.isAuthenticated) {
            searchState.resetOnSessionCleared()
            videoReturnOrigin = null
            audioReturnOrigin = null
            pendingDirectoryLocate = null
            directoryReturnOrigin = null
            directoryReturnEntryKey = null
        }
    }

    fun locateMediaInDirectoryBrowser(
        origin: TvNavDestination,
        media: com.maifeipin.webmusic.core.network.MediaFileDto,
        preferredFilter: DirectoryMediaFilter
    ) {
        val rawDir = media.parentPath?.takeIf { it.isNotBlank() }
            ?: VideoEpisodeSorter.parentDirectoryOf(media.filePath)
            ?: ""
        val norm = DirectoryRef.normalizeDirPath(rawDir)
        val ref = DirectoryRef(
            sourceId = media.scanSourceId,
            path = norm,
            displayName = if (norm.isEmpty()) "根目录" else DirectoryRef.leafNameOf(norm),
            parentPath = norm.substringBeforeLast('/', "").ifEmpty { null }
        )
        directoryReturnOrigin = origin
        directoryReturnEntryKey = ref.stableKey
        pendingDirectoryLocate = DirectoryLocateRequest(
            targetRef = ref,
            highlightMediaId = media.id,
            mediaFilter = preferredFilter,
            originRouteKey = origin.id
        )
        selectedDestination = TvNavDestination.DIRECTORIES
        onBumpFocusRestore()
    }

    fun openDirectoryRefFrom(
        origin: TvNavDestination,
        ref: DirectoryRef,
        highlightId: Int? = null,
        preferredFilter: DirectoryMediaFilter = DirectoryMediaFilter.ALL
    ) {
        directoryReturnOrigin = origin
        directoryReturnEntryKey = ref.stableKey
        pendingDirectoryLocate = DirectoryLocateRequest(
            targetRef = ref,
            highlightMediaId = highlightId,
            mediaFilter = preferredFilter,
            originRouteKey = origin.id
        )
        selectedDestination = TvNavDestination.DIRECTORIES
        onBumpFocusRestore()
    }

    fun locateVideoFrom(origin: TvNavDestination, video: com.maifeipin.webmusic.core.network.MediaFileDto) {
        locateMediaInDirectoryBrowser(origin, video, DirectoryMediaFilter.ALL)
    }

    fun locateAudioFrom(origin: TvNavDestination, song: com.maifeipin.webmusic.core.network.MediaFileDto) {
        locateMediaInDirectoryBrowser(origin, song, DirectoryMediaFilter.ALL)
    }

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

    // 分层系统返回键：详情页、人物页与目录浏览器自行接管返回栈；其余栏目维持既有逐层退出逻辑
    val hasActiveWorkDetail = host.library.videoWorkViewModel.activeWorkId != null
    val hasActivePersonOverlay = host.library.videoWorkViewModel.activePersonName != null
    BackHandler(enabled = host.video.activeSong == null && !hasActiveWorkDetail && !hasActivePersonOverlay && selectedDestination != TvNavDestination.DIRECTORIES) {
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

    // 全屏 Emby / Jellyfin 风格影视详情页浮层（位于人物页与主框架上方、视频播放器下方）
    if (hasActiveWorkDetail) {
        TvVideoWorkDetailScreen(
            host = host,
            onLocateDirectory = { ref, highlightId ->
                val origin = selectedDestination
                host.library.videoWorkViewModel.dismissPerson()
                host.library.videoWorkViewModel.dismissWorkDetail()
                openDirectoryRefFrom(
                    origin = origin,
                    ref = ref,
                    highlightId = highlightId,
                    preferredFilter = DirectoryMediaFilter.ALL
                )
            },
            onOpenPerson = { personName, role ->
                host.library.videoWorkViewModel.openPerson(personName, role)
            },
            onDismiss = {
                host.library.videoWorkViewModel.dismissWorkDetail()
                onBumpFocusRestore()
            }
        )
        return
    }

    // 全屏影视人物作品页浮层（区分 全部 / 导演作品 / 参演作品）
    if (hasActivePersonOverlay) {
        TvPersonWorksScreen(
            host = host,
            onOpenWorkDetail = { workId ->
                host.library.videoWorkViewModel.openWorkDetail(workId)
            },
            onDismiss = {
                host.library.videoWorkViewModel.dismissPerson()
                onBumpFocusRestore()
            }
        )
        return
    }

    // 「目录」栏目进入沉浸式双栏画布（自动隐藏 208dp 固定侧栏，内部顶栏 ☰ 与左键可随时呼出全栏目导航浮层）
    if (selectedDestination == TvNavDestination.DIRECTORIES) {
        TvDirectoriesScreen(
            host = host,
            navItems = navItems,
            railFocusRequesters = railFocusRequesters,
            currentAudioSong = currentAudioSong,
            clockText = clockText,
            focusMemory = focusMemory,
            focusRestoreToken = focusRestoreToken,
            pendingLocateRequest = pendingDirectoryLocate,
            hasReturnOrigin = directoryReturnOrigin != null,
            returnEntryNodeKey = directoryReturnEntryKey,
            onConsumePendingLocate = { pendingDirectoryLocate = null },
            onReturnToOrigin = {
                val origin = directoryReturnOrigin ?: TvNavDestination.HOME
                directoryReturnOrigin = null
                directoryReturnEntryKey = null
                selectedDestination = origin
                onBumpFocusRestore()
            },
            onSelectDestination = { nextDest ->
                directoryReturnOrigin = null
                directoryReturnEntryKey = null
                videoReturnOrigin = null
                audioReturnOrigin = null
                selectedDestination = nextDest
                onBumpFocusRestore()
            },
            onOpenGlobalSearch = {
                directoryReturnOrigin = null
                directoryReturnEntryKey = null
                selectedDestination = TvNavDestination.SEARCH
                onBumpFocusRestore()
            },
            onOpenFullMusicPlayer = onOpenFullMusicPlayer
        )
        return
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
                videoReturnOrigin = null
                audioReturnOrigin = null
                directoryReturnOrigin = null
                directoryReturnEntryKey = null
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
                            preferVideoPosterWall = true
                            selectedDestination = TvNavDestination.VIDEO
                            onBumpFocusRestore()
                        },
                        onNavigateToRecentVideos = {
                            preferVideoPosterWall = false
                            host.library.videoViewModel.selectHomeTab(VideoHomeTab.RECENT)
                            selectedDestination = TvNavDestination.VIDEO
                            onBumpFocusRestore()
                        },
                        onOpenWorkDetail = { workId ->
                            host.library.videoWorkViewModel.openWorkDetail(workId)
                        },
                        onOpenVideoDirectory = { ref, highlightId ->
                            openDirectoryRefFrom(
                                origin = TvNavDestination.HOME,
                                ref = ref,
                                highlightId = highlightId,
                                preferredFilter = DirectoryMediaFilter.ALL
                            )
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
                        onOpenWorkDetail = { workId ->
                            host.library.videoWorkViewModel.openWorkDetail(workId)
                        },
                        preferPosterWall = preferVideoPosterWall,
                        onConsumePreferPosterWall = { preferVideoPosterWall = it },
                        onDirectoryPopBack = {
                            val videoVm = host.library.videoViewModel
                            videoVm.popBack()
                            val origin = videoReturnOrigin
                            if (origin != null && videoVm.navStack.entries.size <= origin.second) {
                                videoReturnOrigin = null
                                selectedDestination = origin.first
                                onBumpFocusRestore()
                            }
                        },
                        onOpenGlobalSearch = {
                            videoReturnOrigin = null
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
                        onAudioDirectoryPopBack = {
                            val musicDirVm = host.library.musicDirectoryViewModel
                            val popped = musicDirVm.popBack()
                            val origin = audioReturnOrigin
                            if (origin != null && (!popped || musicDirVm.navStack.entries.size <= origin.second)) {
                                audioReturnOrigin = null
                                selectedDestination = origin.first
                                onBumpFocusRestore()
                            }
                        },
                        onOpenFullLyricsPlayer = onOpenFullMusicPlayer
                    )
                    TvNavDestination.FAVORITES -> TvFavoritesScreen(
                        host = host,
                        focusMemory = focusMemory,
                        firstFocusRequester = currentContentRequester,
                        leftRailFocusRequester = currentRailRequester,
                        focusRestoreToken = focusRestoreToken,
                        onLocateVideoInDirectory = { video ->
                            locateVideoFrom(TvNavDestination.FAVORITES, video)
                        },
                        onLocateAudioInDirectory = { song ->
                            locateAudioFrom(TvNavDestination.FAVORITES, song)
                        }
                    )
                    TvNavDestination.DIRECTORIES -> Unit
                    TvNavDestination.SEARCH -> TvSearchScreen(
                        host = host,
                        searchState = searchState,
                        focusMemory = focusMemory,
                        firstFocusRequester = currentContentRequester,
                        leftRailFocusRequester = currentRailRequester,
                        focusRestoreToken = focusRestoreToken,
                        onLocateVideoInDirectory = { video ->
                            locateVideoFrom(TvNavDestination.SEARCH, video)
                        },
                        onLocateAudioInDirectory = { song ->
                            locateAudioFrom(TvNavDestination.SEARCH, song)
                        },
                        onOpenWorkDetail = { workId ->
                            host.library.videoWorkViewModel.openWorkDetail(workId)
                        },
                        onOpenPerson = { person, role ->
                            host.library.videoWorkViewModel.openPerson(person.name, role, person)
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
            // 实时时钟已在 TvTopHeaderBar 渲染
        }
    }

    // 全屏 Emby / Jellyfin 风格影视详情页浮层（位于视频播放器下方、主框架上方，退出播放器自动回到原详情页）
    if (host.library.videoWorkViewModel.activeWorkId != null && host.video.activeSong == null) {
        TvVideoWorkDetailScreen(
            host = host,
            onLocateDirectory = { ref, highlightId ->
                val origin = selectedDestination
                host.library.videoWorkViewModel.dismissWorkDetail()
                openDirectoryRefFrom(
                    origin = origin,
                    ref = ref,
                    highlightId = highlightId,
                    preferredFilter = DirectoryMediaFilter.ALL
                )
            },
            onDismiss = {
                host.library.videoWorkViewModel.dismissWorkDetail()
                onBumpFocusRestore()
            }
        )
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
