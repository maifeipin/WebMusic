package com.maifeipin.webmusic.ui

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.maifeipin.webmusic.core.storage.LocalMediaImporter
import com.maifeipin.webmusic.core.storage.MediaImportFilter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.AutofillNode
import androidx.compose.ui.autofill.AutofillType
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalAutofill
import androidx.compose.ui.platform.LocalAutofillTree
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.maifeipin.webmusic.core.lyrics.LyricLine
import com.maifeipin.webmusic.core.lyrics.LyricsParser
import com.maifeipin.webmusic.core.network.*
import com.maifeipin.webmusic.core.player.AudioQueueItemBuilder
import com.maifeipin.webmusic.core.player.PlaybackMode
import com.maifeipin.webmusic.core.player.PlaybackTimeline
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoPlaybackSource
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.directory.DirectoryBrowserStateStore
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.ui.directory.DirectoryBrowserViewModel
import com.maifeipin.webmusic.ui.directory.DirectoryContentViewMode
import com.maifeipin.webmusic.ui.directory.DirectoryLocateRequest
import com.maifeipin.webmusic.ui.directory.DirectoryMediaFilter
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.discover.DeferredDiscoverMediaTarget
import com.maifeipin.webmusic.ui.discover.DiscoverDeferredPlaylistPlan
import com.maifeipin.webmusic.ui.discover.DiscoverPlaylistPlanner
import com.maifeipin.webmusic.ui.discover.DiscoverViewModel
import com.maifeipin.webmusic.ui.video.MobilePersonWorksScreen
import com.maifeipin.webmusic.ui.video.MobileVideoWorkDetailScreen
import com.maifeipin.webmusic.ui.video.MobileVideoWorksScreen
import com.maifeipin.webmusic.ui.video.MobileVideoWorksSearchOverlay
import com.maifeipin.webmusic.ui.video.VideoHomeTab
import com.maifeipin.webmusic.ui.video.VideoTabContainer
import com.maifeipin.webmusic.ui.video.VideoViewModel
import com.maifeipin.webmusic.ui.video.VideoWorkViewModel
import com.maifeipin.webmusic.ui.navigation.MainBottomNavBar
import com.maifeipin.webmusic.ui.navigation.MainNavStateStore
import com.maifeipin.webmusic.ui.navigation.MineSubTab
import com.maifeipin.webmusic.ui.navigation.MusicSubTab
import com.maifeipin.webmusic.ui.auth.TvQrLoginSection
import com.maifeipin.webmusic.ui.auth.isTelevisionEnvironment
import com.maifeipin.webmusic.ui.navigation.RootTab
import com.maifeipin.webmusic.ui.navigation.SubTabPill
import com.maifeipin.webmusic.ui.components.AudioRowTrailingActions
import com.maifeipin.webmusic.ui.components.CompactMediaBadges
import com.maifeipin.webmusic.ui.components.MediaActionSheet
import com.maifeipin.webmusic.ui.components.MediaCover
import com.maifeipin.webmusic.ui.components.SongDetailsDialog
import com.maifeipin.webmusic.ui.music.AudioDirectoryViewState
import com.maifeipin.webmusic.ui.music.MusicDirectoryScreen
import com.maifeipin.webmusic.ui.music.MusicDirectoryViewModel
import com.maifeipin.webmusic.ui.music.OfflineMusicScreen
import com.maifeipin.webmusic.ui.mine.MineScreen
import com.maifeipin.webmusic.ui.mine.PageFetchResult
import com.maifeipin.webmusic.ui.mine.PagedCollectionCoordinator
import com.maifeipin.webmusic.ui.mine.PagedListState
import com.maifeipin.webmusic.service.PlaybackService
import com.maifeipin.webmusic.ui.components.AddToPlaylistDialog
import com.maifeipin.webmusic.ui.components.EmptyStateView
import com.maifeipin.webmusic.ui.components.ErrorRetryView
import com.maifeipin.webmusic.ui.components.FullPlayerSheet
import com.maifeipin.webmusic.ui.components.InlineErrorBanner
import com.maifeipin.webmusic.ui.components.LoadingStateView
import com.maifeipin.webmusic.ui.components.LyricsManagerSheet
import com.maifeipin.webmusic.ui.components.MiniPlayerBar
import com.maifeipin.webmusic.ui.components.PlaybackQueueItem
import com.maifeipin.webmusic.ui.components.PlaylistDetailView
import com.maifeipin.webmusic.ui.components.SongDownloadAction
import com.maifeipin.webmusic.ui.components.VideoPlayerDialog
import java.util.concurrent.CancellationException
import com.maifeipin.webmusic.ui.host.HostAudioPlaybackState
import com.maifeipin.webmusic.ui.host.WebMusicHostState
import com.maifeipin.webmusic.ui.host.rememberWebMusicHostState
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary
import com.maifeipin.webmusic.ui.theme.WebMusicTheme
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import com.maifeipin.webmusic.core.storage.DownloadedSong
import com.maifeipin.webmusic.core.storage.AppSettings
import com.maifeipin.webmusic.core.storage.AutoOfflineCache
import com.maifeipin.webmusic.core.storage.LocalSongDatabase
import com.maifeipin.webmusic.core.storage.OfflineDownloadManager
import com.maifeipin.webmusic.core.storage.friendlyDownloadError
import com.maifeipin.webmusic.core.storage.toMediaFileDto
import java.io.File
import com.maifeipin.webmusic.core.update.AppUpdateManager
import com.maifeipin.webmusic.core.update.UpdateController
import com.maifeipin.webmusic.ui.components.UpdateDialogHost
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed class OidcCallbackUiState {
    object Idle : OidcCallbackUiState()
    object Exchanging : OidcCallbackUiState()
    data class Success(val seq: Long) : OidcCallbackUiState()
    data class Error(val seq: Long, val message: String) : OidcCallbackUiState()
}

/**
 * Activity-recreation-safe ViewModel owning the Pocket ID authorization code exchange.
 * Duplicate Intent deliveries while an exchange is already in flight are ignored so
 * an active network call is never canceled mid-flight.
 */
class OidcAuthViewModel : ViewModel() {
    val uiState = mutableStateOf<OidcCallbackUiState>(OidcCallbackUiState.Idle)
    private var exchangeJob: Job? = null
    private var seq: Long = 0L

    fun handleRedirect(tokenManager: TokenManager, callbackUri: Uri) {
        if (exchangeJob?.isActive == true) {
            return
        }
        uiState.value = OidcCallbackUiState.Exchanging
        exchangeJob = viewModelScope.launch {
            val result = PocketIdOidcManager.completeCallback(tokenManager, callbackUri)
            val nextSeq = ++seq
            uiState.value = result.fold(
                onSuccess = { OidcCallbackUiState.Success(nextSeq) },
                onFailure = { err ->
                    OidcCallbackUiState.Error(nextSeq, err.message ?: "Pocket ID 登录失败，请重试")
                }
            )
        }
    }

    fun resetState() {
        if (uiState.value !is OidcCallbackUiState.Exchanging) {
            uiState.value = OidcCallbackUiState.Idle
        }
    }
}

abstract class BaseWebMusicHostActivity : ComponentActivity() {

    protected open val supportsOidcAppLinks: Boolean = false

    /**
     * 是否启用 [WebMusicHostState] 托管的统一会话与播放副作用（如 401 监听、启动续活、视频完整选集拉取）。
     * - TV 等新独立宿主覆写为 `true`，直接复用全部共享业务逻辑；
     * - 默认手机过渡页暂保持 `false`，避免与存量 [MainAppScreen] 内置副作用重复挂载（阶段 3.1D 收敛）。
     */
    protected open val enableSharedHostEffects: Boolean = false

    protected open fun configureHostWindow() {}

    /**
     * 宿主视觉层入口：手机端默认渲染 [WebMusicTheme] + [MainAppScreen]；
     * TV 宿主在 `TvMainActivity` 中覆写本方法渲染独立的 `TvTheme` + `TvAppRoot`。
     */
    @Composable
    protected open fun RenderHostContent(host: WebMusicHostState) {
        WebMusicTheme {
            MainAppScreen(
                tokenManager = host.auth.tokenManager,
                videoViewModel = host.library.videoViewModel,
                videoWorkViewModel = host.library.videoWorkViewModel,
                musicDirectoryViewModel = host.library.musicDirectoryViewModel,
                directoryBrowserViewModel = host.library.directoryBrowserViewModel,
                discoverViewModel = host.library.discoverViewModel,
                updateController = host.library.updateController,
                oidcCallbackState = host.auth.oidcCallbackState,
                onOidcCallbackReset = host.auth.onOidcCallbackReset,
                isPlaying = host.audio.isPlaying,
                currentMediaItem = host.audio.currentMediaItem,
                progressState = host.audio.progressState,
                durationMsState = host.audio.durationMsState,
                currentPosMsState = host.audio.currentPosMsState,
                seekEnabledState = host.audio.seekEnabledState,
                playbackMode = host.audio.playbackMode,
                lyrics = host.audio.lyrics,
                queueItems = host.audio.queueItems,
                onPlayPauseClick = host.audio.onPlayPauseClick,
                onPreviousClick = host.audio.onPreviousClick,
                onNextClick = host.audio.onNextClick,
                onSeekTo = host.audio.onSeekTo,
                onToggleMode = host.audio.onToggleMode,
                onPlayQueueIndex = host.audio.onPlayQueueIndex,
                onRemoveQueueIndex = host.audio.onRemoveQueueIndex,
                onClearSession = host.audio.onClearSession,
                onPlaySongFromList = host.audio.onPlaySongFromList,
                onPlayDirectoryQueue = host.audio.onPlayDirectoryQueue,
                onPlayUnifiedDirectoryAudioQueue = host.audio.onPlayUnifiedDirectoryAudioQueue,
                onPlayFavoritesQueue = host.audio.onPlayFavoritesQueue,
                onPlayHistoryQueue = host.audio.onPlayHistoryQueue,
                onPlayNextSong = host.audio.onPlayNextSong,
                onLyricsUpdated = host.audio.onLyricsUpdated,
                onSelectFolderToImport = host.onSelectFolderToImport,
                onSelectFilesToImport = host.onSelectFilesToImport
            )
        }
    }


    private lateinit var tokenManager: TokenManager
    private lateinit var oidcAuthViewModel: OidcAuthViewModel
    private lateinit var videoViewModel: VideoViewModel
    private lateinit var videoWorkViewModel: VideoWorkViewModel
    private lateinit var musicDirectoryViewModel: MusicDirectoryViewModel
    private lateinit var directoryBrowserViewModel: DirectoryBrowserViewModel
    private lateinit var discoverViewModel: DiscoverViewModel
    private lateinit var updateController: UpdateController
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null

    // 播放与进度状态 (底层 MediaController 状态驱动，解耦 Activity 生命周期)
    private val isPlayingState = mutableStateOf(false)
    private val currentMediaItemState = mutableStateOf<MediaItem?>(null)
    private val progressState = mutableStateOf(0f)
    private val durationMsState = mutableStateOf(0L)
    private val seekEnabledState = mutableStateOf(false)
    private val currentPositionMsState = mutableStateOf(0L)
    private val playbackModeState = mutableStateOf(PlaybackMode.SEQUENCE)
    private val lyricsState = mutableStateOf<List<LyricLine>>(emptyList())
    private val queueItemsState = mutableStateOf<List<PlaybackQueueItem>>(emptyList())

    // 歌词防竞态异步 Job
    private var lyricsJob: Job? = null

    // 播放队列兜底注入任务（仅当 PlaybackService 尚未完成绑定时使用）
    private var playQueueJob: Job? = null

    private var onTreeUriSelected: ((Uri) -> Unit)? = null
    private var onMultipleDocumentsSelected: ((List<Uri>) -> Unit)? = null

    private val openDocumentTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
            onTreeUriSelected?.invoke(uri)
        }
    }

    private val openMultipleDocumentsLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (!uris.isNullOrEmpty()) {
            for (uri in uris) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {}
            }
            onMultipleDocumentsSelected?.invoke(uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        configureHostWindow()
        super.onCreate(savedInstanceState)
        tokenManager = TokenManager(this)
        oidcAuthViewModel = ViewModelProvider(this)[OidcAuthViewModel::class.java]
        videoViewModel = ViewModelProvider(this)[VideoViewModel::class.java]
        videoWorkViewModel = ViewModelProvider(this)[VideoWorkViewModel::class.java]
        musicDirectoryViewModel = ViewModelProvider(this)[MusicDirectoryViewModel::class.java]
        directoryBrowserViewModel = ViewModelProvider(this)[DirectoryBrowserViewModel::class.java]
        discoverViewModel = ViewModelProvider(this)[DiscoverViewModel::class.java]
        if (supportsOidcAppLinks) captureOidcRedirectIntent(intent)
        updateController = UpdateController(this, tokenManager, lifecycleScope) {
            PlaybackService.saveForUpdate()
        }

        initMediaController()

        setContent {
            val audioPlayback = remember {
                HostAudioPlaybackState(
                    isPlayingState = isPlayingState,
                    currentMediaItemState = currentMediaItemState,
                    progressState = progressState,
                    durationMsState = durationMsState,
                    currentPosMsState = currentPositionMsState,
                    seekEnabledState = seekEnabledState,
                    playbackModeState = playbackModeState,
                    lyricsState = lyricsState,
                    queueItemsState = queueItemsState,
                    onPlayPauseClick = { togglePlayPause() },
                    onPreviousClick = { mediaController?.seekToPreviousMediaItem() },
                    onNextClick = { mediaController?.seekToNextMediaItem() },
                    onSeekTo = { posMs -> mediaController?.seekTo(posMs) },
                    onToggleMode = { togglePlaybackMode() },
                    onPlayQueueIndex = { index ->
                        mediaController?.let { c ->
                            if (index in 0 until c.mediaItemCount) {
                                c.seekToDefaultPosition(index)
                                c.play()
                                syncQueueItems(c)
                            }
                        }
                    },
                    onRemoveQueueIndex = { index ->
                        if (!PlaybackService.removeQueueItemAt(index)) {
                            mediaController?.let { c ->
                                if (index in 0 until c.mediaItemCount) {
                                    c.removeMediaItem(index)
                                    syncQueueItems(c, forceRebuild = true)
                                }
                            }
                        }
                    },
                    onClearSession = { clearPlaybackSession() },
                    onPlaySongFromList = { songList, index ->
                        playQueue(songList, index)
                    },
                    onPlayDirectoryQueue = { dirState, startSongId ->
                        playQueueFromIdSource(
                            seedSongs = dirState.songs,
                            startSongId = startSongId
                        ) { api ->
                            val q = dirState.searchQuery.trim().ifEmpty { null }
                            api.getDirectoryIds(
                                path = dirState.ref.normalizedPath,
                                sourceId = dirState.ref.sourceId,
                                recursive = dirState.recursive || q != null,
                                mediaType = "audio",
                                search = q,
                                sortBy = "title",
                                sortDirection = if (dirState.sortDescending) "desc" else "asc"
                            )
                        }
                    },
                    onPlayUnifiedDirectoryAudioQueue = { ref, recursive, sortBy, sortDescending, searchQuery, seedSongs, startSongId ->
                        playQueueFromIdSource(
                            seedSongs = seedSongs,
                            startSongId = startSongId
                        ) { api ->
                            val q = searchQuery.trim().ifEmpty { null }
                            api.getDirectoryIds(
                                path = ref.normalizedPath,
                                sourceId = ref.sourceId,
                                recursive = recursive || q != null,
                                mediaType = "audio",
                                search = q,
                                sortBy = sortBy,
                                sortDirection = if (sortDescending) "desc" else "asc"
                            )
                        }
                    },
                    onPlayFavoritesQueue = { seedSongs, startSongId ->
                        playQueueFromIdSource(
                            seedSongs = seedSongs,
                            startSongId = startSongId
                        ) { api ->
                            api.getFavoriteIds(mediaType = "audio")
                        }
                    },
                    onPlayHistoryQueue = { seedSongs, startSongId ->
                        playQueueFromIdSource(
                            seedSongs = seedSongs,
                            startSongId = startSongId
                        ) { api ->
                            api.getHistoryIds(mediaType = "audio")
                        }
                    },
                    onPlayNextSong = { song ->
                        playNextInQueue(song)
                    },
                    onLyricsUpdated = { mediaId, content ->
                        if (currentMediaItemState.value?.mediaId?.toIntOrNull() == mediaId) {
                            lyricsState.value = LyricsParser.parse(content)
                        }
                        lifecycleScope.launch(Dispatchers.IO) {
                            runCatching {
                                LocalSongDatabase.getInstance(this@BaseWebMusicHostActivity).updateLyrics(
                                    LocalSongDatabase.computeServerHash(tokenManager.serverUrl),
                                    LocalSongDatabase.computeUserHash(tokenManager.username),
                                    mediaId,
                                    content
                                )
                            }
                        }
                    }
                )
            }

            val host = rememberWebMusicHostState(
                tokenManager = tokenManager,
                videoViewModel = videoViewModel,
                videoWorkViewModel = videoWorkViewModel,
                musicDirectoryViewModel = musicDirectoryViewModel,
                directoryBrowserViewModel = directoryBrowserViewModel,
                discoverViewModel = discoverViewModel,
                updateController = updateController,
                audioPlayback = audioPlayback,
                oidcCallbackStateProvider = { oidcAuthViewModel.uiState.value },
                onOidcCallbackReset = { oidcAuthViewModel.resetState() },
                onSelectFolderToImport = { callback ->
                    onTreeUriSelected = callback
                    openDocumentTreeLauncher.launch(null)
                },
                onSelectFilesToImport = { callback ->
                    onMultipleDocumentsSelected = callback
                    openMultipleDocumentsLauncher.launch(arrayOf("audio/*", "video/*", "*/*"))
                },
                enableSharedEffects = enableSharedHostEffects
            )
            RenderHostContent(host = host)
        }

        startProgressTracker()

        // 启动即静默检查一次更新（失败不打扰用户，登录前也能工作）
        updateController.autoCheckOnce()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (supportsOidcAppLinks) captureOidcRedirectIntent(intent)
    }

    private fun captureOidcRedirectIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (PocketIdOidcManager.isOidcCallbackUri(data)) {
            // Clear Intent data immediately to prevent replay on Activity recreation
            intent.data = null
            // Delegate exchange to OidcAuthViewModel (survives Activity recreation & ignores duplicate intents)
            oidcAuthViewModel.handleRedirect(tokenManager, data)
        }
    }

    override fun onResume() {
        super.onResume()
        // 从"安装未知应用"授权页返回后自动续接安装
        updateController.onResumed()
    }

    private fun initMediaController() {
        val sessionToken = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, sessionToken).buildAsync()
        controllerFuture?.addListener({
            val controller = controllerFuture?.get()
            mediaController = controller
            controller?.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (PlaybackService.isVideoPlayerActive) {
                        isPlayingState.value = false
                        return
                    }
                    isPlayingState.value = isPlaying
                    if (isPlaying) PlaybackTimeline.onFirstAudio()
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    // 视频接管 MediaSession 期间，冻结主界面音频状态与播放队列，防止被视频条目覆盖
                    if (PlaybackService.isVideoPlayerActive || mediaItem?.mediaId?.startsWith("video_") == true) {
                        return
                    }
                    currentMediaItemState.value = mediaItem
                    syncQueueItems(controller, forceRebuild = false)
                    PlaybackTimeline.onTransition(mediaItem?.mediaId)
                    // 切歌瞬间即时清零：新曲在 prepare 完成前拿不到时长，
                    // 若沿用上一曲的时长/位置，进度条与 seek 计算都会基于错误基准。
                    resetProgressState()
                    val songId = mediaItem?.mediaId?.toIntOrNull()
                    if (songId != null) {
                        fetchLyricsSafely(songId)
                        maybeAutoCache(mediaItem, songId)
                    } else {
                        lyricsState.value = emptyList()
                    }
                }

                override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                    if (PlaybackService.isVideoPlayerActive) return
                    syncQueueItems(controller, forceRebuild = true)
                }

                override fun onRepeatModeChanged(repeatMode: Int) {
                    syncPlaybackMode(controller)
                }

                override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                    syncPlaybackMode(controller)
                }
            })

            // 初始化与 Activity 重建状态恢复
            controller?.let { c ->
                isPlayingState.value = c.isPlaying
                currentMediaItemState.value = c.currentMediaItem

                // 1. 底层默认列表循环：若未设置模式则设为 REPEAT_MODE_ALL，与 UI 默认契约对齐
                if (c.repeatMode == Player.REPEAT_MODE_OFF && !c.shuffleModeEnabled) {
                    c.repeatMode = Player.REPEAT_MODE_ALL
                }
                syncPlaybackMode(c)
                syncQueueItems(c)

                // 2. Activity 重建后主动恢复当前正在播放歌曲的歌词
                c.currentMediaItem?.mediaId?.toIntOrNull()?.let { songId ->
                    fetchLyricsSafely(songId)
                }
            }
        }, MoreExecutors.directExecutor())
    }

    private fun syncPlaybackMode(controller: MediaController) {
        playbackModeState.value = when {
            controller.shuffleModeEnabled -> PlaybackMode.SHUFFLE
            controller.repeatMode == Player.REPEAT_MODE_ONE -> PlaybackMode.REPEAT_ONE
            else -> PlaybackMode.SEQUENCE
        }
    }

    private fun togglePlayPause() {
        mediaController?.let {
            if (it.isPlaying) it.pause() else it.play()
        }
    }

    private fun togglePlaybackMode() {
        val controller = mediaController ?: return
        val nextMode = when (playbackModeState.value) {
            PlaybackMode.SEQUENCE -> PlaybackMode.REPEAT_ONE
            PlaybackMode.REPEAT_ONE -> PlaybackMode.SHUFFLE
            PlaybackMode.SHUFFLE -> PlaybackMode.SEQUENCE
        }
        playbackModeState.value = nextMode

        when (nextMode) {
            PlaybackMode.SEQUENCE -> {
                controller.repeatMode = Player.REPEAT_MODE_ALL
                controller.shuffleModeEnabled = false
            }
            PlaybackMode.REPEAT_ONE -> {
                controller.repeatMode = Player.REPEAT_MODE_ONE
                controller.shuffleModeEnabled = false
            }
            PlaybackMode.SHUFFLE -> {
                controller.repeatMode = Player.REPEAT_MODE_ALL
                controller.shuffleModeEnabled = true
            }
        }
    }

    /**
     * 将普通播放队列交由 [PlaybackService] 统一管理（自动脱离 Activity 生命周期）。
     * 离线优先与无碰撞 SHA-256 缓存键由 [AudioQueueItemBuilder] 统一构造。
     */
    private fun playQueue(songList: List<MediaFileDto>, startIndex: Int) {
        if (songList.isEmpty()) return
        playQueueJob?.cancel()
        if (PlaybackService.playDirectQueue(songList, startIndex)) {
            return
        }
        // 兜底：若前台服务尚未完成 onCreate（极罕见冷启动竞态），通过 MediaController 注入
        PlaybackService.detachVideoPlayer()
        val controller = mediaController ?: return
        val currentSong = songList.getOrNull(startIndex)
        val audioList = songList.filter { !it.isVideo() }
        if (audioList.isEmpty()) return
        val safeStartIndex = if (currentSong != null) {
            val idx = audioList.indexOfFirst { it.id == currentSong.id }
            if (idx >= 0) idx else startIndex.coerceIn(0, audioList.lastIndex)
        } else {
            startIndex.coerceIn(0, audioList.lastIndex)
        }
        PlaybackTimeline.onClick(audioList.size)
        playQueueJob = lifecycleScope.launch {
            val mediaItems = withContext(Dispatchers.IO) {
                AudioQueueItemBuilder.buildMediaItemsWithOfflinePreference(
                    context = this@BaseWebMusicHostActivity,
                    tokenManager = tokenManager,
                    songs = audioList
                )
            }
            PlaybackTimeline.onQueueBuilt()
            if (controller.repeatMode == Player.REPEAT_MODE_OFF && !controller.shuffleModeEnabled) {
                controller.repeatMode = Player.REPEAT_MODE_ALL
            }
            controller.setMediaItems(mediaItems, safeStartIndex, 0L)
            controller.prepare()
            controller.play()
            syncQueueItems(controller, forceRebuild = true)
            PlaybackTimeline.onPrepared()
        }
    }

    /**
     * 轻量 ID 索引有限滑动窗口起播（音乐目录 / 收藏 / 历史）：
     * 队列窗口协调、按需双向扩展、远端淘汰与弱网退避重试均已下沉至 [PlaybackService]，
     * 彻底解耦 MainActivity 生命周期，后台销毁 Activity 后仍可无缝跨窗口连播。
     */
    private fun playQueueFromIdSource(
        seedSongs: List<MediaFileDto>,
        startSongId: Int?,
        idLoader: suspend (WebMusicApi) -> List<Int>
    ) {
        playQueueJob?.cancel()
        if (PlaybackService.playWindowedIdQueue(seedSongs, startSongId, idLoader)) {
            return
        }
        val audioSeeds = seedSongs.filter { !it.isVideo() }
        if (audioSeeds.isNotEmpty()) {
            val idx = startSongId?.let { id -> audioSeeds.indexOfFirst { it.id == id }.takeIf { it >= 0 } } ?: 0
            playQueue(audioSeeds, idx)
        }
    }

    /** 将曲目插入当前播放队列的下一首位置；若当前无队列则直接起播。 */
    private fun playNextInQueue(song: MediaFileDto) {
        if (song.isVideo()) return
        if (PlaybackService.insertNextInQueue(song)) {
            Toast.makeText(this@BaseWebMusicHostActivity, "已添加到下一首播放", Toast.LENGTH_SHORT).show()
            return
        }
        val controller = mediaController ?: return
        if (controller.mediaItemCount == 0) {
            playQueue(listOf(song), 0)
            return
        }
        lifecycleScope.launch {
            val item = withContext(Dispatchers.IO) {
                AudioQueueItemBuilder.buildMediaItemsWithOfflinePreference(
                    context = this@BaseWebMusicHostActivity,
                    tokenManager = tokenManager,
                    songs = listOf(song)
                ).firstOrNull()
            } ?: return@launch
            val insertIdx = (controller.currentMediaItemIndex + 1).coerceIn(0, controller.mediaItemCount)
            controller.addMediaItem(insertIdx, item)
            syncQueueItems(controller, forceRebuild = true)
            Toast.makeText(this@BaseWebMusicHostActivity, "已添加到下一首播放", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 切歌后把当前曲目追加进本地离线库（听过即离线）。
     * 延迟与并发控制都在 [AutoOfflineCache] 内部，此处只负责提供当前曲目快照。
     */
    private fun maybeAutoCache(mediaItem: MediaItem, songId: Int) {
        if (songId <= 0) return // 本机导入曲目无需且不能自动离线
        val uri = mediaItem.localConfiguration?.uri
        if (uri != null && (uri.scheme == "file" || uri.scheme == "content")) return // 已经在播本地文件，无需再缓存

        val metadata = mediaItem.mediaMetadata
        val song = MediaFileDto(
            id = songId,
            filePath = null,
            title = metadata.title?.toString(),
            artist = metadata.artist?.toString(),
            album = metadata.albumTitle?.toString(),
            genre = null,
            year = null,
            duration = null,
            sizeBytes = null,
            fileHash = null,
            contentVersion = null
        )
        AutoOfflineCache.onTrackStarted(this, tokenManager, song) {
            currentMediaItemState.value?.mediaId?.toIntOrNull() == songId
        }
    }


    /**
     * 安全获取歌词：取消旧请求，并严格校验响应 ID 是否匹配当前正在播放的曲目
     */
    private fun fetchLyricsSafely(targetMediaId: Int) {
        lyricsJob?.cancel()
        lyricsState.value = emptyList() // 切歌先清空，防止旧歌词闪烁

        lyricsJob = lifecycleScope.launch {
            if (targetMediaId <= 0) {
                // 本机导入曲目在服务器上不存在，短路网络请求，避免 404 噪音
                lyricsState.value = emptyList()
                return@launch
            }
            // 优先检查本地离线数据库是否已固化该曲目的 LRC 歌词
            val offlineSong = withContext(Dispatchers.IO) {
                OfflineDownloadManager.getDownloadedSong(this@BaseWebMusicHostActivity, tokenManager.serverUrl, tokenManager.username, targetMediaId)
            }
            if (offlineSong?.lyrics != null) {
                if (isActive && currentMediaItemState.value?.mediaId?.toIntOrNull() == targetMediaId) {
                    lyricsState.value = LyricsParser.parse(offlineSong.lyrics)
                }
                return@launch
            }

            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                val resp = withContext(Dispatchers.IO) { api.getLyrics(targetMediaId) }
                if (isActive && currentMediaItemState.value?.mediaId?.toIntOrNull() == targetMediaId) {
                    lyricsState.value = LyricsParser.parse(resp.content)
                }
            } catch (e: Exception) {
                if (isActive) {
                    lyricsState.value = emptyList()
                }
            }
        }
    }

    private fun startProgressTracker() {
        lifecycleScope.launch {
            while (true) {
                if (!PlaybackService.isVideoPlayerActive) {
                    mediaController?.let { controller ->
                        // 暂停态也要同步一次：升级后恢复的队列默认暂停，
                        // 若只在 isPlaying 时刷新，界面会一直停在 00:00 / 00:00，
                        // 而播放器实际已定位到恢复的进度（如 01:54）。
                        val dur = controller.duration
                        if (dur > 0L) {
                            val pos = controller.currentPosition.coerceIn(0L, dur)
                            durationMsState.value = dur
                            currentPositionMsState.value = pos
                            progressState.value = (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
                            seekEnabledState.value = controller.isCurrentMediaItemSeekable
                        } else {
                            // 时长未知（新曲未 prepare 完 / 不可 seek 的流）：
                            // 清零并禁用拖动，绝不沿用上一曲的时长与位置。
                            resetProgressState()
                        }
                    }
                }
                delay(300)
            }
        }
    }

    /** 进度三态统一清零：切歌、清空会话、时长未知时共用，避免各处漏改导致残留旧值。 */
    private fun resetProgressState() {
        progressState.value = 0f
        durationMsState.value = 0L
        currentPositionMsState.value = 0L
        seekEnabledState.value = false
    }

    private fun clearPlaybackSession() {
        getSharedPreferences("upgrade_playback", MODE_PRIVATE).edit().clear().commit()
        lyricsJob?.cancel()
        playQueueJob?.cancel()
        PlaybackService.clearQueueSession()
        mediaController?.let { controller ->
            controller.stop()
            controller.clearMediaItems()
        }
        isPlayingState.value = false
        currentMediaItemState.value = null
        queueItemsState.value = emptyList()
        resetProgressState()
        lyricsState.value = emptyList()
    }

    private fun syncQueueItems(controller: MediaController?, forceRebuild: Boolean = true) {
        if (controller == null) {
            queueItemsState.value = emptyList()
            return
        }
        val count = controller.mediaItemCount
        val currentIdx = controller.currentMediaItemIndex
        val existing = queueItemsState.value
        if (!forceRebuild && existing.size == count && count > 0) {
            val currentMediaId = if (currentIdx in 0 until count) controller.getMediaItemAt(currentIdx).mediaId else null
            if (currentMediaId == null || existing.getOrNull(currentIdx)?.mediaId == currentMediaId) {
                val updated = existing.mapIndexed { idx, item ->
                    val shouldBeCurrent = idx == currentIdx
                    if (item.isCurrent == shouldBeCurrent) item else item.copy(isCurrent = shouldBeCurrent)
                }
                queueItemsState.value = updated
                return
            }
        }
        val list = ArrayList<PlaybackQueueItem>(count)
        for (i in 0 until count) {
            val item = controller.getMediaItemAt(i)
            list.add(
                PlaybackQueueItem(
                    index = i,
                    mediaId = item.mediaId,
                    title = item.mediaMetadata.title?.toString()?.ifBlank { null } ?: "未知曲目",
                    artist = item.mediaMetadata.artist?.toString()?.ifBlank { null } ?: "未知艺术家",
                    isCurrent = i == currentIdx
                )
            )
        }
        queueItemsState.value = list
    }

    override fun onDestroy() {
        OfflineDownloadManager.cancelAllDownloads()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainAppScreen(
    tokenManager: TokenManager,
    videoViewModel: VideoViewModel,
    videoWorkViewModel: VideoWorkViewModel? = null,
    musicDirectoryViewModel: MusicDirectoryViewModel,
    directoryBrowserViewModel: DirectoryBrowserViewModel? = null,
    discoverViewModel: DiscoverViewModel? = null,
    updateController: UpdateController,
    oidcCallbackState: OidcCallbackUiState = OidcCallbackUiState.Idle,
    onOidcCallbackReset: () -> Unit = {},
    isPlaying: Boolean,
    currentMediaItem: MediaItem?,
    progressState: State<Float>,
    durationMsState: State<Long>,
    currentPosMsState: State<Long>,
    seekEnabledState: State<Boolean>,
    playbackMode: PlaybackMode,
    lyrics: List<LyricLine>,
    queueItems: List<PlaybackQueueItem> = emptyList(),
    onPlayPauseClick: () -> Unit,
    onPreviousClick: () -> Unit,
    onNextClick: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onToggleMode: () -> Unit,
    onPlayQueueIndex: (Int) -> Unit = {},
    onRemoveQueueIndex: (Int) -> Unit = {},
    onClearSession: () -> Unit,
    onPlaySongFromList: (List<MediaFileDto>, Int) -> Unit,
    onPlayDirectoryQueue: (AudioDirectoryViewState, Int?) -> Unit = { dir, startId ->
        val idx = startId?.let { id -> dir.songs.indexOfFirst { it.id == id }.takeIf { it >= 0 } } ?: 0
        onPlaySongFromList(dir.songs, idx)
    },
    onPlayUnifiedDirectoryAudioQueue: (
        ref: DirectoryRef,
        recursive: Boolean,
        sortBy: String,
        sortDescending: Boolean,
        searchQuery: String,
        seedSongs: List<MediaFileDto>,
        startSongId: Int?
    ) -> Unit = { _, _, _, _, _, seedSongs, startId ->
        val idx = startId?.let { id -> seedSongs.indexOfFirst { it.id == id }.takeIf { it >= 0 } } ?: 0
        if (seedSongs.isNotEmpty()) onPlaySongFromList(seedSongs, idx)
    },
    onPlayFavoritesQueue: (List<MediaFileDto>, Int?) -> Unit = { list, startId ->
        val idx = startId?.let { id -> list.indexOfFirst { it.id == id }.takeIf { it >= 0 } } ?: 0
        onPlaySongFromList(list, idx)
    },
    onPlayHistoryQueue: (List<MediaFileDto>, Int?) -> Unit = { list, startId ->
        val idx = startId?.let { id -> list.indexOfFirst { it.id == id }.takeIf { it >= 0 } } ?: 0
        onPlaySongFromList(list, idx)
    },
    onPlayNextSong: (MediaFileDto) -> Unit = {},
    onLyricsUpdated: (Int, String) -> Unit,
    onSelectFolderToImport: ((Uri) -> Unit) -> Unit = {},
    onSelectFilesToImport: ((List<Uri>) -> Unit) -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val mediaList = remember { mutableStateListOf<MediaFileDto>() }
    var currentPage by remember { mutableIntStateOf(1) }
    var totalSongs by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(false) }
    var hasLoadedAudioLibrary by remember { mutableStateOf(false) }
    var libraryError by remember { mutableStateOf<String?>(null) }

    // 本机导入状态
    var importJob by remember { mutableStateOf<Job?>(null) }
    var importProgress by remember { mutableStateOf<LocalMediaImporter.ImportProgress?>(null) }
    var isImporting by remember { mutableStateOf(false) }
    var showImportMenu by remember { mutableStateOf(false) }
    var songPendingDelete by remember { mutableStateOf<DownloadedSong?>(null) }

    // 离线库独立搜索词，与全部曲库隔离
    var offlineSearchQuery by remember { mutableStateOf("") }

    var searchQuery by remember { mutableStateOf("") }
    var confirmedQuery by remember { mutableStateOf("") }
    var isDebouncingSearch by remember { mutableStateOf(false) }
    var queryVersion by remember { mutableLongStateOf(0L) }

    // 音频库可收缩多条件筛选状态（与后端 criteria 协议对接）
    var audioFilterExpanded by remember { mutableStateOf(false) }
    var audioSelectedQuality by remember { mutableStateOf<String?>(null) } // "lossless" | "hires"
    var audioSelectedFormat by remember { mutableStateOf<String?>(null) }  // ".flac" | ".mp3" | ...
    var audioSelectedGenre by remember { mutableStateOf<String?>(null) }
    var confirmedAudioCriteria by remember { mutableStateOf<List<String>?>(null) }

    fun buildAudioCriteria(): List<String>? {
        val list = buildList {
            audioSelectedQuality?.let { add("quality:is:$it") }
            audioSelectedFormat?.let { add("filename:endswith:$it") }
            audioSelectedGenre?.let { add("genre:contains:$it") }
        }
        return list.ifEmpty { null }
    }

    val audioActiveFilterCount = listOfNotNull(audioSelectedQuality, audioSelectedFormat, audioSelectedGenre).size

    // 阶段 3.3E-Mobile 四栏底部导航 + 二级页签持久化记忆（影视 / 音乐 / 目录 / 我的）
    val navStateStore = remember(context) { MainNavStateStore.create(context) }
    val initialNav = remember(navStateStore) { navStateStore.load() }
    var selectedRootTab by remember { mutableStateOf(initialNav.rootTab) }
    var selectedMusicSubTab by remember { mutableStateOf(initialNav.musicSubTab) }
    var selectedMineSubTab by remember { mutableStateOf(initialNav.mineSubTab) }
    var showVideoWorksSearch by remember { mutableStateOf(false) }

    fun selectRootTab(tab: RootTab) {
        selectedRootTab = tab
        navStateStore.saveRoot(tab)
    }

    fun selectMusicSubTab(tab: MusicSubTab) {
        selectedMusicSubTab = tab
        navStateStore.saveMusicSub(tab)
    }

    fun selectMineSubTab(tab: MineSubTab) {
        selectedMineSubTab = tab
        navStateStore.saveMineSub(tab)
    }

    // 统一音频「更多 ⋮」面板与详情弹窗目标
    var actionSheetSong by remember { mutableStateOf<MediaFileDto?>(null) }
    var actionSheetOfflineSong by remember { mutableStateOf<DownloadedSong?>(null) }
    var songForDetails by remember { mutableStateOf<MediaFileDto?>(null) }
    var songForDetailsIsImported by remember { mutableStateOf(false) }

    // 视频与影视作品模块绑定（随 serverUrl / username / token 切换自动隔离刷新，仅在「目录」Tab 激活时预拉取目录/视频列表）
    LaunchedEffect(tokenManager.serverUrl, tokenManager.username, tokenManager.token) {
        videoViewModel.bind(tokenManager, isVideoTabActive = (selectedRootTab == RootTab.DIRECTORIES))
        videoWorkViewModel?.bind(tokenManager)
        musicDirectoryViewModel.bind(
            tokenManager,
            directoryTabActive = (selectedRootTab == RootTab.MUSIC && selectedMusicSubTab == MusicSubTab.DIRECTORY)
        )
        directoryBrowserViewModel?.bind(tokenManager)
        discoverViewModel?.bind(tokenManager)
    }
    // 仅在真正进入「目录」一级页时按需懒加载目录/列表（影视/音乐/我的页零冗余视频列表请求）
    LaunchedEffect(selectedRootTab, tokenManager.token) {
        videoViewModel.onVideoTabActiveChanged(selectedRootTab == RootTab.DIRECTORIES)
    }
    // 仅在进入「音乐 → 目录」时按需懒加载音频根目录
    LaunchedEffect(selectedRootTab, selectedMusicSubTab, tokenManager.token) {
        musicDirectoryViewModel.onDirectoryTabActiveChanged(
            selectedRootTab == RootTab.MUSIC && selectedMusicSubTab == MusicSubTab.DIRECTORY
        )
    }

    var videoToEditTags by remember { mutableStateOf<MediaFileDto?>(null) }

    // 当前全屏播放的视频、本地路径、统一播放上下文与完整选集列表
    var activeVideoSong by remember { mutableStateOf<MediaFileDto?>(null) }
    var activeVideoLocalPath by remember { mutableStateOf<String?>(null) }
    var activeVideoPlaylist by remember { mutableStateOf<List<MediaFileDto>>(emptyList()) }
    var activeVideoContext by remember { mutableStateOf<VideoPlaybackContext?>(null) }
    var activeVideoStartFromBeginning by remember { mutableStateOf(false) }

    // 手机端「发现」按需逐集登记会话状态（与 TV 共享同一语义）
    val mobileDeferredTargets = remember { LinkedHashMap<Int, DeferredDiscoverMediaTarget>() }
    val mobileInFlightDeferred = remember { LinkedHashMap<Int, Deferred<Result<MediaFileDto>>>() }
    var mobileDeferredResolver by remember { mutableStateOf<(suspend (DeferredDiscoverMediaTarget) -> Result<MediaFileDto>)?>(null) }
    var mobileDiscoverExitCallback by remember { mutableStateOf<((Int, Double) -> Unit)?>(null) }
    var mobileDiscoveredMediaId by remember { mutableStateOf<Int?>(null) }
    var mobileDiscoveredStartedAtMs by remember { mutableLongStateOf(0L) }
    var mobileVideoSessionNonce by remember { mutableLongStateOf(0L) }
    var mobileSelectEpisodeJob by remember { mutableStateOf<Job?>(null) }

    fun flushMobileDiscoverExit() {
        val mid = mobileDiscoveredMediaId ?: return
        val cb = mobileDiscoverExitCallback
        val elapsedSec = if (mobileDiscoveredStartedAtMs > 0L) {
            ((SystemClock.elapsedRealtime() - mobileDiscoveredStartedAtMs).coerceAtLeast(0L)) / 1000.0
        } else 0.0
        mobileDiscoveredMediaId = null
        mobileDiscoveredStartedAtMs = 0L
        if (mid > 0 && cb != null) cb(mid, elapsedSec)
    }

    fun clearMobileDiscoverHooks() {
        mobileSelectEpisodeJob?.cancel()
        mobileSelectEpisodeJob = null
        mobileInFlightDeferred.values.forEach { it.cancel() }
        mobileInFlightDeferred.clear()
        mobileDeferredTargets.clear()
        mobileDeferredResolver = null
        mobileDiscoverExitCallback = null
    }

    fun openVideoInternal(
        song: MediaFileDto,
        candidates: List<MediaFileDto>,
        explicitLocalPath: String? = null,
        playbackContext: VideoPlaybackContext = VideoPlaybackContext.forMediaItem(song),
        startFromBeginning: Boolean = false
    ) {
        val localPath = explicitLocalPath ?: run {
            val downloaded = OfflineDownloadManager.getDownloadedSong(
                context,
                tokenManager.serverUrl,
                tokenManager.username,
                song.id
            )
            if (downloaded != null && File(downloaded.localFilePath).exists()) downloaded.localFilePath else null
        }
        activeVideoSong = song
        activeVideoLocalPath = localPath
        activeVideoContext = playbackContext
        activeVideoStartFromBeginning = startFromBeginning
        activeVideoPlaylist = when (playbackContext.source) {
            VideoPlaybackSource.PLAYLIST -> {
                val vids = candidates.filter { it.isVideo() }
                if (vids.any { it.id == song.id }) vids else listOf(song)
            }
            VideoPlaybackSource.DIRECTORY,
            VideoPlaybackSource.RECURSIVE_DIRECTORY -> {
                if (candidates.any { it.id == song.id }) candidates else listOf(song)
            }
            else -> VideoEpisodeSorter.buildSameDirectoryPlaylist(song, candidates)
                .let { if (playbackContext.sortDescending) it.reversed() else it }
        }
    }

    fun openVideo(
        song: MediaFileDto,
        candidates: List<MediaFileDto>,
        explicitLocalPath: String? = null,
        playbackContext: VideoPlaybackContext = VideoPlaybackContext.forMediaItem(song),
        startFromBeginning: Boolean = false
    ) {
        flushMobileDiscoverExit()
        clearMobileDiscoverHooks()
        mobileVideoSessionNonce++
        openVideoInternal(song, candidates, explicitLocalPath, playbackContext, startFromBeginning)
    }

    fun startMobileDeferredResolution(
        target: DeferredDiscoverMediaTarget,
        expectedNonce: Long
    ): Deferred<Result<MediaFileDto>>? {
        val resolver = mobileDeferredResolver ?: return null
        val existing = mobileInFlightDeferred[target.placeholderId]
        if (existing != null && !existing.isCancelled) return existing
        val job = scope.async {
            val res = resolver(target)
            res.onSuccess { resolved ->
                if (mobileVideoSessionNonce == expectedNonce) {
                    mobileDeferredTargets.remove(target.placeholderId)
                    activeVideoPlaylist = activeVideoPlaylist.map { e ->
                        if (e.id == target.placeholderId) resolved else e
                    }
                }
            }
            mobileInFlightDeferred.remove(target.placeholderId)
            res
        }
        mobileInFlightDeferred[target.placeholderId] = job
        return job
    }

    fun openDiscoveredVideoPlan(
        plan: DiscoverDeferredPlaylistPlan,
        onResolveDeferred: suspend (DeferredDiscoverMediaTarget) -> Result<MediaFileDto>,
        onPlaybackExited: (Int, Double) -> Unit
    ) {
        if (isPlaying) onPlayPauseClick()
        flushMobileDiscoverExit()
        clearMobileDiscoverHooks()
        mobileVideoSessionNonce++
        mobileDeferredTargets.putAll(plan.deferredTargetsById)
        mobileDeferredResolver = onResolveDeferred
        mobileDiscoverExitCallback = onPlaybackExited
        mobileDiscoveredMediaId = plan.activeSong.id
        mobileDiscoveredStartedAtMs = SystemClock.elapsedRealtime()
        openVideoInternal(
            song = plan.activeSong,
            candidates = plan.playlist,
            explicitLocalPath = null,
            playbackContext = VideoPlaybackContext(
                source = VideoPlaybackSource.PLAYLIST,
                sourceId = plan.activeSong.scanSourceId,
                directoryPath = plan.activeSong.parentPath,
                directoryDisplayName = "发现"
            ),
            startFromBeginning = false
        )
    }

    fun handleMobileDiscoverProgressHeartbeat() {
        val current = activeVideoSong ?: return
        if (mobileDeferredTargets.isEmpty() || mobileDeferredResolver == null) return
        val record = videoViewModel.watchRecordsById[current.id] ?: return
        val dur = record.durationMs
        if (dur <= 0L) return
        val remaining = dur - record.positionMs
        val ratio = record.positionMs.toFloat() / dur.toFloat()
        if (remaining <= 45_000L || ratio >= 0.85f) {
            val nextTarget = DiscoverPlaylistPlanner.findNextDeferredTarget(
                currentSongId = current.id,
                playlist = activeVideoPlaylist,
                deferredTargetsById = mobileDeferredTargets
            ) ?: return
            startMobileDeferredResolution(nextTarget, mobileVideoSessionNonce)
        }
    }

    // 统一通过 VideoViewModel 缓存协调器获取完整有序选集（无 200 条截断、透传 sortDirection 并复用内存缓存）
    LaunchedEffect(activeVideoContext, activeVideoSong?.id, tokenManager.token, tokenManager.activeServerUrl) {
        val ctx = activeVideoContext ?: return@LaunchedEffect
        val current = activeVideoSong ?: return@LaunchedEffect
        if (!ctx.canFetchServerDirectoryPlaylist || tokenManager.token.isNullOrBlank()) return@LaunchedEffect
        try {
            val items = videoViewModel.getOrFetchContextPlaylist(ctx)
            if (activeVideoContext == ctx && items.isNotEmpty()) {
                activeVideoPlaylist = if (items.any { it.id == current.id }) {
                    items
                } else {
                    listOf(current) + items
                }
            }
        } catch (_: Throwable) {
            // 离线或弱网时保留当前候选列表，不打断播放
        }
    }

    var showFullPlayer by remember { mutableStateOf(false) }
    // 歌词管理面板的目标曲目（网易云匹配 / AI 生成）
    var lyricsManagerSong by remember { mutableStateOf<MediaFileDto?>(null) }
    var showLoginDialog by remember {
        mutableStateOf(tokenManager.token == null)
    }
    var oidcLoginError by remember { mutableStateOf<String?>(null) }
    val isCompletingOidcLogin = oidcCallbackState is OidcCallbackUiState.Exchanging

    // 全局 401 监听：任意接口返回 401（Token 失效）时自动清理过期凭据并弹出登录框
    LaunchedEffect(Unit) {
        SessionAuthEvents.unauthorizedEvents.collect {
            if (!showLoginDialog) {
                // 仅清除 Token，保留用户名以便界面提示
                tokenManager.token = null
                tokenManager.tokenExpiresAtEpochSec = 0L
                onClearSession()
                showLoginDialog = true
                Toast.makeText(context, "登录已过期，请重新登录", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // 启动自动续活：始终优先向服务端请求 /api/auth/refresh 同步最新滑动过期时间；
    // 仅在服务端明确返回 401 时清理本地凭据（离线或临时 5xx 不误删仍有效的会话）。
    LaunchedEffect(Unit) {
        val currentToken = tokenManager.token ?: return@LaunchedEffect
        try {
            val api = WebMusicNetwork.createApi(tokenManager)
            val refreshed = withContext(Dispatchers.IO) { api.refreshToken() }
            if (refreshed.token.isNotBlank()) {
                tokenManager.token = refreshed.token
                refreshed.expiresAtEpochSec?.let { tokenManager.tokenExpiresAtEpochSec = it }
                refreshed.username?.takeIf { it.isNotBlank() }?.let { tokenManager.username = it }
            }
        } catch (e: retrofit2.HttpException) {
            if (e.code() == 401) {
                tokenManager.token = null
                tokenManager.tokenExpiresAtEpochSec = 0L
                onClearSession()
                showLoginDialog = true
                Toast.makeText(context, "登录已过期，请重新登录", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Throwable) {
            // 离线或临时网络异常：保留本地会话以支持离线曲库播放，待联网后由服务端裁决
        }
    }

    // 活跃请求 Job，保证单一请求链路
    var activeFetchJob by remember { mutableStateOf<Job?>(null) }
    var offlineRefreshTrigger by remember { mutableIntStateOf(0) }

    // 下载进度快照：0% 的确定进度环在深色背景上等于空白，必须靠状态驱动重组才有反馈
    val downloadStates by OfflineDownloadManager.downloadStates.collectAsState()

    /**
     * 手动下载单曲：显式给出开始 / 成功 / 失败的提示。
     * 服务端读 SMB 偶发超时（5xx），[OfflineDownloadManager.downloadSong] 内部已做退避重试，
     * 走到这里失败就是真的失败了，绝不能再静默吞掉。
     */
    fun startDownload(song: MediaFileDto) {
        val label = song.title ?: "该曲目"
        scope.launch {
            Toast.makeText(context, "开始下载：$label", Toast.LENGTH_SHORT).show()
            try {
                val result = OfflineDownloadManager.downloadSong(context, tokenManager, song)
                result.fold(
                    onSuccess = {
                        Toast.makeText(context, "已离线：$label", Toast.LENGTH_SHORT).show()
                    },
                    onFailure = { e ->
                        Toast.makeText(
                            context,
                            "$label 下载失败：${friendlyDownloadError(e)}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                )
            } catch (e: CancellationException) {
                // 退出登录 / 切账号导致的取消，不打扰用户
            } finally {
                offlineRefreshTrigger++
            }
        }
    }

    // 收藏状态 (乐观更新 + 完整 ID 集合 + 真分页加载，彻底消除 100 条截断)
    var favoriteSongIds by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var favoritesState by remember { mutableStateOf(PagedListState<FavoriteItem>()) }
    val favoritesCoordinator = remember(scope) {
        PagedCollectionCoordinator<FavoriteItem>(
            scope = scope,
            pageSize = 50,
            keySelector = { it.mediaFileId },
            errorPrefix = "加载收藏失败",
            fetcher = { page, size ->
                val api = WebMusicNetwork.createApi(tokenManager)
                val res = api.getFavorites(page = page, pageSize = size)
                PageFetchResult(total = res.total, page = res.page, items = res.items)
            },
            readState = { favoritesState },
            writeState = { favoritesState = it }
        )
    }

    // 自建歌单状态
    val playlists = remember { mutableStateListOf<PlaylistSummaryDto>() }
    var isPlaylistsLoading by remember { mutableStateOf(false) }
    var playlistsError by remember { mutableStateOf<String?>(null) }
    var activePlaylistId by remember { mutableStateOf<Int?>(null) }
    var showCreatePlaylistDialog by remember { mutableStateOf(false) }
    var newPlaylistNameInput by remember { mutableStateOf("") }
    var playlistPendingDelete by remember { mutableStateOf<PlaylistSummaryDto?>(null) }
    var isDeletingPlaylist by remember { mutableStateOf(false) }

    // 播放历史状态（真分页加载，按 mediaFileId 去重以匹配服务端 Upsert 语义）
    var historyState by remember { mutableStateOf(PagedListState<HistoryItem>()) }
    val historyCoordinator = remember(scope) {
        PagedCollectionCoordinator<HistoryItem>(
            scope = scope,
            pageSize = 50,
            keySelector = { it.mediaFileId },
            errorPrefix = "加载播放历史失败",
            fetcher = { page, size ->
                val api = WebMusicNetwork.createApi(tokenManager)
                val res = api.getHistory(page = page, pageSize = size)
                PageFetchResult(total = res.total, page = res.page, items = res.items)
            },
            readState = { historyState },
            writeState = { historyState = it }
        )
    }

    // 目标待添加到歌单的歌曲
    var songToAddToPlaylist by remember { mutableStateOf<MediaFileDto?>(null) }

    fun toggleFavorite(songId: Int) {
        if (tokenManager.token == null) return
        val wasFav = favoriteSongIds.contains(songId)
        favoriteSongIds = if (wasFav) favoriteSongIds - songId else favoriteSongIds + songId
        val removalSnapshot = if (wasFav) {
            favoritesCoordinator.removeLocalReturningSnapshot { it.mediaFileId == songId }
        } else null
        scope.launch {
            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                withContext(Dispatchers.IO) {
                    api.toggleFavorite(songId)
                }
            } catch (e: Exception) {
                // 失败完整回滚：恢复收藏 ID、原列表条目、原位置与总数
                favoriteSongIds = if (wasFav) favoriteSongIds + songId else favoriteSongIds - songId
                removalSnapshot?.let { favoritesCoordinator.restoreRemoved(it) }
                Toast.makeText(
                    context,
                    "收藏操作失败，已恢复原状态：${e.message ?: "网络异常"}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    fun loadFavoriteIds() {
        if (tokenManager.token == null) return
        scope.launch {
            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                val ids = withContext(Dispatchers.IO) { api.getFavoriteIds() }
                favoriteSongIds = ids.toSet()
            } catch (e: Exception) {
            }
        }
    }

    fun loadFavoritesList(forceRefresh: Boolean = true) {
        if (tokenManager.token == null) return
        if (forceRefresh) favoritesCoordinator.refresh() else favoritesCoordinator.loadFirstPageIfNeeded()
    }

    fun loadPlaylists() {
        if (tokenManager.token == null) return
        scope.launch {
            isPlaylistsLoading = true
            playlistsError = null
            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                val res = withContext(Dispatchers.IO) { api.getPlaylists() }
                playlists.clear()
                playlists.addAll(res)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                playlistsError = "加载歌单失败：${e.message ?: "请检查网络连接"}"
            } finally {
                isPlaylistsLoading = false
            }
        }
    }

    fun loadHistoryList(forceRefresh: Boolean = true) {
        if (tokenManager.token == null) return
        if (forceRefresh) historyCoordinator.refresh() else historyCoordinator.loadFirstPageIfNeeded()
    }

    // 播放满 3 秒自动记录历史，成功后实时将对应曲目移至最近播放顶部（避免重复记录，保留合理滚动位置）
    val updatedCoverUrls = remember { mutableStateMapOf<Int, String>() }
    val knownSongDetails = remember { mutableStateMapOf<Int, MediaFileDto>() }
    var offlineSongs by remember { mutableStateOf<List<DownloadedSong>>(emptyList()) }

    LaunchedEffect(currentMediaItem?.mediaId, isPlaying) {
        if (isPlaying && currentMediaItem != null && tokenManager.token != null) {
            val songId = currentMediaItem.mediaId.toIntOrNull()
            if (songId != null && songId > 0) {
                delay(3000)
                if (isActive && isPlaying && currentMediaItem.mediaId.toIntOrNull() == songId) {
                    try {
                        val api = WebMusicNetwork.createApi(tokenManager)
                        val resp = withContext(Dispatchers.IO) {
                            api.recordHistory(songId)
                        }
                        if (resp.isSuccessful && historyState.hasLoadedOnce) {
                            val rich = knownSongDetails[songId]
                                ?: mediaList.firstOrNull { it.id == songId }
                                ?: favoritesState.items.firstNotNullOfOrNull { it.mediaFile?.takeIf { m -> m.id == songId }?.toMediaFileDto() }
                                ?: historyState.items.firstNotNullOfOrNull { it.mediaFile?.takeIf { m -> m.id == songId }?.toMediaFileDto() }
                                ?: offlineSongs.firstOrNull { it.id == songId }?.toMediaFileDto()
                            val mediaEntry = UserMediaItem(
                                id = songId,
                                scanSourceId = rich?.scanSourceId,
                                parentPath = rich?.parentPath,
                                title = currentMediaItem.mediaMetadata.title?.toString() ?: rich?.title,
                                artist = currentMediaItem.mediaMetadata.artist?.toString() ?: rich?.artist,
                                album = currentMediaItem.mediaMetadata.albumTitle?.toString() ?: rich?.album,
                                genre = rich?.genre,
                                duration = rich?.duration,
                                totalSeconds = rich?.totalSeconds,
                                filePath = rich?.filePath,
                                coverArt = currentMediaItem.mediaMetadata.artworkUri?.toString() ?: rich?.coverArt,
                                mediaType = rich?.mediaType ?: "audio",
                                sizeBytes = rich?.sizeBytes,
                                container = rich?.container,
                                audioCodec = rich?.audioCodec,
                                bitrateKbps = rich?.bitrateKbps,
                                sampleRateHz = rich?.sampleRateHz,
                                bitDepth = rich?.bitDepth,
                                channels = rich?.channels
                            )
                            historyCoordinator.moveOrInsertAtTop(
                                HistoryItem(
                                    mediaFileId = songId,
                                    playedAt = System.currentTimeMillis().toString(),
                                    mediaFile = mediaEntry
                                )
                            )
                        }
                    } catch (e: Exception) {
                    }
                }
            }
        }
    }

    fun executeQuery(
        page: Int,
        search: String?,
        append: Boolean,
        targetVersion: Long,
        criteriaOverride: List<String>? = buildAudioCriteria()
    ) {
        if (tokenManager.token == null) return
        activeFetchJob?.cancel()
        val criteria = criteriaOverride
        activeFetchJob = scope.launch {
            isLoading = true
            libraryError = null
            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                val res = withContext(Dispatchers.IO) {
                    api.getMediaFiles(
                        page = page,
                        pageSize = 40,
                        search = search?.ifEmpty { null },
                        criteria = criteria
                    )
                }
                // 严格校验请求版本：过时的搜索响应或不同关键词的旧页响应直接作废
                if (isActive && targetVersion == queryVersion) {
                    totalSongs = res.total
                    hasLoadedAudioLibrary = true
                    if (!append) {
                        mediaList.clear()
                    }
                    mediaList.addAll(res.files)
                    currentPage = page
                    confirmedQuery = search ?: ""
                    confirmedAudioCriteria = criteria
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && targetVersion == queryVersion) {
                    libraryError = "加载曲库失败：${e.message ?: "请检查网络连接"}"
                }
            } finally {
                if (isActive && targetVersion == queryVersion) {
                    isLoading = false
                    isDebouncingSearch = false
                }
            }
        }
    }

    // 初始化拉取：始终只拉取轻量收藏 ID；音乐曲库改为进入「音乐 → 曲库」时按需加载
    LaunchedEffect(tokenManager.token) {
        if (tokenManager.token != null) {
            loadFavoriteIds()
        }
    }

    val currentSongDto = remember(
        currentMediaItem,
        knownSongDetails.size,
        mediaList.size,
        favoritesState.items.size,
        historyState.items.size,
        offlineSongs.size
    ) {
        if (currentMediaItem == null) null
        else {
            val songId = currentMediaItem.mediaId.toIntOrNull() ?: 0
            val rich = if (songId != 0) {
                knownSongDetails[songId]
                    ?: mediaList.firstOrNull { it.id == songId }
                    ?: favoritesState.items.firstNotNullOfOrNull { it.mediaFile?.takeIf { m -> m.id == songId }?.toMediaFileDto() }
                    ?: historyState.items.firstNotNullOfOrNull { it.mediaFile?.takeIf { m -> m.id == songId }?.toMediaFileDto() }
                    ?: offlineSongs.firstOrNull { it.id == songId }?.toMediaFileDto()
            } else {
                null
            }
            MediaFileDto(
                id = songId,
                filePath = rich?.filePath,
                title = currentMediaItem.mediaMetadata.title?.toString() ?: rich?.title,
                artist = currentMediaItem.mediaMetadata.artist?.toString() ?: rich?.artist,
                album = currentMediaItem.mediaMetadata.albumTitle?.toString() ?: rich?.album,
                genre = rich?.genre,
                year = rich?.year,
                duration = rich?.duration,
                sizeBytes = rich?.sizeBytes,
                fileHash = rich?.fileHash,
                totalSeconds = rich?.totalSeconds,
                mediaType = rich?.mediaType,
                coverArt = currentMediaItem.mediaMetadata.artworkUri?.toString() ?: rich?.coverArt,
                container = rich?.container,
                audioCodec = rich?.audioCodec,
                bitrateKbps = rich?.bitrateKbps,
                sampleRateHz = rich?.sampleRateHz,
                bitDepth = rich?.bitDepth,
                channels = rich?.channels
            )
        }
    }
    val currentCoverUrl = currentSongDto?.let { song ->
        updatedCoverUrls[song.id] ?: WebMusicNetwork.buildCoverUrl(tokenManager.activeServerUrl, song.coverArt)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = when (selectedRootTab) {
                            RootTab.VIDEO -> "影视"
                            RootTab.MUSIC -> "WebMusic"
                            RootTab.DIRECTORIES -> "目录"
                            RootTab.MINE -> "我的"
                        },
                        fontWeight = FontWeight.Bold,
                        color = GreenPrimary
                    )
                },
                actions = {
                    if (selectedRootTab == RootTab.VIDEO && !tokenManager.token.isNullOrBlank() && videoWorkViewModel != null) {
                        IconButton(onClick = { showVideoWorksSearch = true }) {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = "搜索影视或人物",
                                tint = Color.LightGray
                            )
                        }
                    }
                    IconButton(onClick = { showLoginDialog = true }) {
                        Icon(
                            imageVector = if (selectedRootTab == RootTab.MINE) {
                                Icons.Default.Settings
                            } else {
                                Icons.Default.AccountCircle
                            },
                            contentDescription = if (selectedRootTab == RootTab.MINE) "设置" else "账号设置",
                            tint = if (tokenManager.token != null) GreenPrimary else Color.LightGray
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = DarkBackground)
            )
        },
        bottomBar = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (currentSongDto != null) {
                    MiniPlayerBar(
                        currentSong = currentSongDto,
                        coverUrl = currentCoverUrl,
                        isPlaying = isPlaying,
                        progressProvider = { progressState.value },
                        onPlayPauseClick = onPlayPauseClick,
                        onNextClick = onNextClick,
                        onExpandFullPlayer = { showFullPlayer = true },
                        applyNavigationBarsPadding = false
                    )
                }
                MainBottomNavBar(
                    selectedRoot = selectedRootTab,
                    onSelectRoot = { selectRootTab(it) }
                )
            }
        },
        containerColor = DarkBackground
    ) { padding ->
        // 将各页面列表滚动状态提升至外层，切换一级/二级 Tab 后保持原有浏览位置
        val historyListState = rememberLazyListState()
        val favoritesListState = rememberLazyListState()
        val playlistsListState = rememberLazyListState()
        val offlineListState = rememberLazyListState()
        val libraryListState = rememberLazyListState()

        val activeListScrolling = when (selectedRootTab) {
            RootTab.MUSIC -> when (selectedMusicSubTab) {
                MusicSubTab.LIBRARY -> libraryListState.isScrollInProgress
                MusicSubTab.OFFLINE -> offlineListState.isScrollInProgress
                MusicSubTab.DIRECTORY -> false
            }
            RootTab.MINE -> when (selectedMineSubTab) {
                MineSubTab.RECENT -> historyListState.isScrollInProgress
                MineSubTab.FAVORITES -> favoritesListState.isScrollInProgress
                MineSubTab.PLAYLISTS -> playlistsListState.isScrollInProgress
            }
            RootTab.VIDEO -> false
            RootTab.DIRECTORIES -> false
        }
        LaunchedEffect(activeListScrolling) {
            if (activeListScrolling) {
                focusManager.clearFocus()
                keyboardController?.hide()
            }
        }

        // 自动缓存有新曲目落盘后，刷新离线列表计数与内容
        val autoCachedIds by AutoOfflineCache.cachedSongIds.collectAsState()
        LaunchedEffect(autoCachedIds.size) {
            if (autoCachedIds.isNotEmpty()) offlineRefreshTrigger++
        }

        // 本地离线曲库始终按本地 SQLite 刷新（零网络开销），保持「离线 (N)」计数实时准确
        LaunchedEffect(offlineRefreshTrigger, tokenManager.serverUrl, tokenManager.username) {
            withContext(Dispatchers.IO) {
                offlineSongs = OfflineDownloadManager.getAllDownloaded(
                    context,
                    tokenManager.serverUrl,
                    tokenManager.username
                )
            }
        }

        // 严格按需懒加载：冷启动或切页时只加载当前激活页面所需数据，绝不在非视频页触发视频接口
        LaunchedEffect(selectedRootTab, selectedMusicSubTab, selectedMineSubTab, tokenManager.token) {
            when (selectedRootTab) {
                RootTab.MUSIC -> {
                    when (selectedMusicSubTab) {
                        MusicSubTab.LIBRARY -> {
                            if (tokenManager.token != null) {
                                if (favoriteSongIds.isEmpty()) loadFavoriteIds()
                                if (!hasLoadedAudioLibrary && !isLoading && libraryError == null) {
                                    val v = ++queryVersion
                                    executeQuery(1, searchQuery.ifEmpty { null }, append = false, v)
                                }
                            }
                        }
                        MusicSubTab.DIRECTORY -> {
                            if (tokenManager.token != null && favoriteSongIds.isEmpty()) {
                                loadFavoriteIds()
                            }
                        }
                        MusicSubTab.OFFLINE -> Unit
                    }
                }
                RootTab.VIDEO -> {
                    videoViewModel.refreshLocalStores(resolveNextUp = true)
                    if (tokenManager.token != null) {
                        if (favoriteSongIds.isEmpty()) loadFavoriteIds()
                        videoWorkViewModel?.loadHeroWorksIfNeeded()
                        videoWorkViewModel?.loadWallIfNeeded()
                    }
                }
                RootTab.DIRECTORIES -> {
                    videoViewModel.refreshLocalStores(resolveNextUp = true)
                    if (tokenManager.token != null && favoriteSongIds.isEmpty()) {
                        loadFavoriteIds()
                    }
                }
                RootTab.MINE -> {
                    if (tokenManager.token != null) {
                        if (favoriteSongIds.isEmpty()) loadFavoriteIds()
                        when (selectedMineSubTab) {
                            MineSubTab.RECENT -> loadHistoryList(forceRefresh = false)
                            MineSubTab.FAVORITES -> {
                                val favCountChanged = favoritesState.hasLoadedOnce &&
                                    favoriteSongIds.isNotEmpty() &&
                                    favoritesState.total != favoriteSongIds.size
                                loadFavoritesList(forceRefresh = favCountChanged)
                            }
                            MineSubTab.PLAYLISTS -> {
                                if (playlists.isEmpty() && !isPlaylistsLoading && playlistsError == null) {
                                    loadPlaylists()
                                }
                            }
                        }
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when (selectedRootTab) {
                RootTab.MUSIC -> {
                    // 音乐二级分段胶囊：[ 曲库 | 目录 | 离线 ]
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SubTabPill(
                            label = if (totalSongs > 0) "曲库 ($totalSongs)" else "曲库",
                            selected = selectedMusicSubTab == MusicSubTab.LIBRARY,
                            onClick = { selectMusicSubTab(MusicSubTab.LIBRARY) }
                        )
                        SubTabPill(
                            label = "目录",
                            selected = selectedMusicSubTab == MusicSubTab.DIRECTORY,
                            onClick = { selectMusicSubTab(MusicSubTab.DIRECTORY) }
                        )
                        SubTabPill(
                            label = if (offlineSongs.isNotEmpty()) "离线 (${offlineSongs.size})" else "离线",
                            selected = selectedMusicSubTab == MusicSubTab.OFFLINE,
                            onClick = {
                                selectMusicSubTab(MusicSubTab.OFFLINE)
                                offlineRefreshTrigger++
                            }
                        )
                    }

                    when (selectedMusicSubTab) {
                        MusicSubTab.LIBRARY -> {
                            // 曲库搜索框 + 音质/格式/流派筛选
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { newQuery ->
                                    searchQuery = newQuery
                                    isDebouncingSearch = true
                                    activeFetchJob?.cancel()
                                    val version = ++queryVersion
                                    scope.launch {
                                        delay(400)
                                        if (isActive && version == queryVersion) {
                                            executeQuery(1, newQuery, append = false, version)
                                        }
                                    }
                                },
                                placeholder = {
                                    Text(
                                        text = if (totalSongs > 0) "搜索全库 $totalSongs 首音乐、歌手、专辑、流派..."
                                        else "搜索音乐、歌手、专辑、流派...",
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                leadingIcon = { Icon(Icons.Default.Search, contentDescription = "搜索") },
                                trailingIcon = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (searchQuery.isNotEmpty()) {
                                            IconButton(onClick = {
                                                searchQuery = ""
                                                isDebouncingSearch = true
                                                activeFetchJob?.cancel()
                                                val version = ++queryVersion
                                                executeQuery(1, null, append = false, version)
                                            }) {
                                                Icon(Icons.Default.Close, contentDescription = "清空")
                                            }
                                        }
                                        IconButton(onClick = { audioFilterExpanded = !audioFilterExpanded }) {
                                            Box(contentAlignment = Alignment.TopEnd) {
                                                Icon(
                                                    imageVector = Icons.Default.Tune,
                                                    contentDescription = "展开筛选条件",
                                                    tint = if (audioFilterExpanded || audioActiveFilterCount > 0) GreenPrimary else Color.LightGray
                                                )
                                                if (audioActiveFilterCount > 0) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(14.dp)
                                                            .clip(CircleShape)
                                                            .background(GreenPrimary),
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        Text(
                                                            text = audioActiveFilterCount.toString(),
                                                            color = Color.Black,
                                                            fontSize = 9.sp,
                                                            fontWeight = FontWeight.Bold
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(24.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = GreenPrimary,
                                    unfocusedBorderColor = Color.DarkGray,
                                    focusedContainerColor = DarkSurface,
                                    unfocusedContainerColor = DarkSurface
                                ),
                                singleLine = true
                            )

                            val triggerAudioFilterRefresh: () -> Unit = {
                                activeFetchJob?.cancel()
                                val version = ++queryVersion
                                executeQuery(1, searchQuery, append = false, version)
                            }
                            if (audioFilterExpanded) {
                                val audioQualities = remember { listOf("无损" to "lossless", "Hi-Res" to "hires") }
                                val audioFormats = remember {
                                    listOf("FLAC" to ".flac", "MP3" to ".mp3", "WAV" to ".wav", "M4A" to ".m4a", "OGG" to ".ogg", "OPUS" to ".opus")
                                }
                                val audioGenres = remember { listOf("Pop", "Rock", "DJ", "Live", "纯音乐") }

                                Surface(
                                    color = DarkSurface,
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, Color(0xFF2E2E2E)),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp)
                                        .padding(bottom = 8.dp)
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        LazyRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            item { Text("音质", color = Color.Gray, fontSize = 11.sp, modifier = Modifier.padding(end = 2.dp)) }
                                            item {
                                                FilterChip(
                                                    selected = audioSelectedQuality == null,
                                                    onClick = {
                                                        audioSelectedQuality = null
                                                        triggerAudioFilterRefresh()
                                                    },
                                                    label = { Text("全部", fontSize = 11.sp) }
                                                )
                                            }
                                            items(audioQualities) { (label, value) ->
                                                FilterChip(
                                                    selected = audioSelectedQuality == value,
                                                    onClick = {
                                                        audioSelectedQuality = if (audioSelectedQuality == value) null else value
                                                        triggerAudioFilterRefresh()
                                                    },
                                                    label = { Text(label, fontSize = 11.sp) }
                                                )
                                            }
                                            item { Text("格式", color = Color.Gray, fontSize = 11.sp, modifier = Modifier.padding(start = 4.dp, end = 2.dp)) }
                                            items(audioFormats) { (label, ext) ->
                                                FilterChip(
                                                    selected = audioSelectedFormat == ext,
                                                    onClick = {
                                                        audioSelectedFormat = if (audioSelectedFormat == ext) null else ext
                                                        triggerAudioFilterRefresh()
                                                    },
                                                    label = { Text(label, fontSize = 11.sp) }
                                                )
                                            }
                                        }
                                        LazyRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            item { Text("流派", color = Color.Gray, fontSize = 11.sp, modifier = Modifier.padding(end = 2.dp)) }
                                            item {
                                                FilterChip(
                                                    selected = audioSelectedGenre == null,
                                                    onClick = {
                                                        audioSelectedGenre = null
                                                        triggerAudioFilterRefresh()
                                                    },
                                                    label = { Text("全部", fontSize = 11.sp) }
                                                )
                                            }
                                            items(audioGenres) { g ->
                                                FilterChip(
                                                    selected = audioSelectedGenre == g,
                                                    onClick = {
                                                        audioSelectedGenre = if (audioSelectedGenre == g) null else g
                                                        triggerAudioFilterRefresh()
                                                    },
                                                    label = { Text(g, fontSize = 11.sp) }
                                                )
                                            }
                                            if (audioActiveFilterCount > 0) {
                                                item {
                                                    FilterChip(
                                                        selected = false,
                                                        onClick = {
                                                            audioSelectedQuality = null
                                                            audioSelectedFormat = null
                                                            audioSelectedGenre = null
                                                            triggerAudioFilterRefresh()
                                                        },
                                                        label = { Text("重置", fontSize = 11.sp, color = GreenPrimary) }
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            } else if (audioActiveFilterCount > 0) {
                                LazyRow(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp)
                                        .padding(bottom = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    audioSelectedQuality?.let { q ->
                                        val label = if (q == "hires") "Hi-Res" else "无损"
                                        item {
                                            FilterChip(
                                                selected = true,
                                                onClick = {
                                                    audioSelectedQuality = null
                                                    triggerAudioFilterRefresh()
                                                },
                                                label = { Text("$label ×", fontSize = 11.sp) }
                                            )
                                        }
                                    }
                                    audioSelectedFormat?.let { f ->
                                        item {
                                            FilterChip(
                                                selected = true,
                                                onClick = {
                                                    audioSelectedFormat = null
                                                    triggerAudioFilterRefresh()
                                                },
                                                label = { Text("${f.removePrefix(".").uppercase()} ×", fontSize = 11.sp) }
                                            )
                                        }
                                    }
                                    audioSelectedGenre?.let { g ->
                                        item {
                                            FilterChip(
                                                selected = true,
                                                onClick = {
                                                    audioSelectedGenre = null
                                                    triggerAudioFilterRefresh()
                                                },
                                                label = { Text("$g ×", fontSize = 11.sp) }
                                            )
                                        }
                                    }
                                }
                            }

                            val listState = libraryListState
                            val shouldLoadMore = remember {
                                derivedStateOf {
                                    val lastVisibleIndex = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                                    lastVisibleIndex >= mediaList.size - 5 &&
                                        !isLoading &&
                                        !isDebouncingSearch &&
                                        libraryError == null &&
                                        mediaList.size < totalSongs
                                }
                            }

                            LaunchedEffect(shouldLoadMore.value) {
                                if (shouldLoadMore.value && !isDebouncingSearch) {
                                    val version = queryVersion
                                    executeQuery(
                                        page = currentPage + 1,
                                        search = confirmedQuery,
                                        append = true,
                                        targetVersion = version,
                                        criteriaOverride = confirmedAudioCriteria
                                    )
                                }
                            }

                            if (isLoading && mediaList.isEmpty()) {
                                LoadingStateView()
                            } else if (libraryError != null && mediaList.isEmpty()) {
                                ErrorRetryView(
                                    message = libraryError!!,
                                    onRetry = {
                                        val version = ++queryVersion
                                        executeQuery(1, searchQuery, append = false, version)
                                    }
                                )
                            } else if (mediaList.isEmpty()) {
                                EmptyStateView(
                                    message = if (confirmedQuery.isNotEmpty() || audioActiveFilterCount > 0) {
                                        "未找到匹配的歌曲，请调整搜索词或筛选条件"
                                    } else {
                                        "暂无音乐曲目"
                                    }
                                )
                            } else {
                                Column(modifier = Modifier.fillMaxSize()) {
                                    libraryError?.let { err ->
                                        InlineErrorBanner(
                                            message = err,
                                            onRetry = {
                                                if (mediaList.isNotEmpty() && mediaList.size < totalSongs) {
                                                    val version = queryVersion
                                                    executeQuery(
                                                        page = currentPage + 1,
                                                        search = confirmedQuery,
                                                        append = true,
                                                        targetVersion = version,
                                                        criteriaOverride = confirmedAudioCriteria
                                                    )
                                                } else {
                                                    val version = ++queryVersion
                                                    executeQuery(1, searchQuery, append = false, version)
                                                }
                                            }
                                        )
                                    }
                                    LazyColumn(
                                        state = listState,
                                        modifier = Modifier.fillMaxSize(),
                                        contentPadding = PaddingValues(bottom = 16.dp)
                                    ) {
                                        itemsIndexed(
                                            items = mediaList,
                                            key = { idx, song -> "lib_${song.id}_$idx" },
                                            contentType = { _, _ -> "audio_library_item" }
                                        ) { index, song ->
                                            val isCurrent = currentSongDto?.id == song.id
                                            val isFav = favoriteSongIds.contains(song.id)
                                            val isDownloaded = remember(song.id, offlineRefreshTrigger, tokenManager.token) {
                                                OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, song.id)
                                            }
                                            val downloadTaskKey = remember(song.id, tokenManager.serverUrl, tokenManager.username) {
                                                OfflineDownloadManager.taskKeyFor(tokenManager.serverUrl, tokenManager.username, song.id)
                                            }
                                            val downloadProgress = downloadStates[downloadTaskKey]
                                            val coverUrl = updatedCoverUrls[song.id]
                                                ?: WebMusicNetwork.buildCoverUrl(tokenManager.activeServerUrl, song.coverArt)

                                            ListItem(
                                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                                headlineContent = {
                                                    Text(
                                                        text = song.title ?: "未知标题",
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
                                                            text = "${song.artist ?: "未知艺术家"} • ${song.album ?: "未知专辑"}",
                                                            color = Color.Gray,
                                                            fontSize = 12.sp,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                            modifier = Modifier.weight(1f, fill = false)
                                                        )
                                                        CompactMediaBadges(song = song, isDownloaded = isDownloaded)
                                                    }
                                                },
                                                leadingContent = {
                                                    MediaCover(
                                                        coverUrl = coverUrl,
                                                        isCurrent = isCurrent,
                                                        isPlaying = isPlaying,
                                                        size = 46.dp,
                                                        cornerRadius = 8.dp
                                                    )
                                                },
                                                trailingContent = {
                                                    AudioRowTrailingActions(
                                                        isFavorite = isFav,
                                                        showFavorite = true,
                                                        downloadProgress = downloadProgress,
                                                        onToggleFavorite = { toggleFavorite(song.id) },
                                                        onCancelDownload = {
                                                            OfflineDownloadManager.cancelDownload(
                                                                tokenManager.serverUrl,
                                                                tokenManager.username,
                                                                song.id
                                                            )
                                                        },
                                                        onMoreClick = { actionSheetSong = song }
                                                    )
                                                },
                                                modifier = Modifier
                                                    .clickable { onPlaySongFromList(mediaList, index) }
                                                    .padding(horizontal = 4.dp)
                                            )
                                        }

                                        if (isLoading) {
                                            item(key = "lib_loading_more") {
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(16.dp),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    CircularProgressIndicator(color = GreenPrimary, modifier = Modifier.size(28.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        MusicSubTab.DIRECTORY -> {
                            MusicDirectoryScreen(
                                viewModel = musicDirectoryViewModel,
                                directoryBrowserViewModel = directoryBrowserViewModel,
                                discoverViewModel = discoverViewModel,
                                videoViewModel = videoViewModel,
                                tokenManager = tokenManager,
                                favoriteSongIds = favoriteSongIds,
                                currentSongId = currentSongDto?.id,
                                isPlaying = isPlaying,
                                offlineRefreshTrigger = offlineRefreshTrigger,
                                downloadStates = downloadStates,
                                updatedCoverUrls = updatedCoverUrls,
                                onPlayDirectoryQueue = { dirState, startSongId ->
                                    dirState.songs.forEach { knownSongDetails[it.id] = it }
                                    onPlayDirectoryQueue(dirState, startSongId)
                                },
                                onPlayUnifiedDirectoryAudioQueue = { ref, rec, sortBy, desc, q, seeds, startId ->
                                    seeds.forEach { knownSongDetails[it.id] = it }
                                    onPlayUnifiedDirectoryAudioQueue(ref, rec, sortBy, desc, q, seeds, startId)
                                },
                                onPlayVideo = { mv, ctx, candidates ->
                                    if (isPlaying) onPlayPauseClick()
                                    openVideo(
                                        song = mv,
                                        candidates = candidates,
                                        playbackContext = ctx,
                                        startFromBeginning = false
                                    )
                                },
                                onRestartVideo = { mv, ctx, candidates ->
                                    if (isPlaying) onPlayPauseClick()
                                    openVideo(
                                        song = mv,
                                        candidates = candidates,
                                        playbackContext = ctx,
                                        startFromBeginning = true
                                    )
                                },
                                onPlayDiscoveredVideoPlan = { plan, resolve, onExit ->
                                    openDiscoveredVideoPlan(plan, resolve, onExit)
                                },
                                onPlayDiscoveredAudioSeed = { songs, idx ->
                                    songs.forEach { knownSongDetails[it.id] = it }
                                    onPlaySongFromList(songs, idx)
                                },
                                onToggleFavorite = { toggleFavorite(it) },
                                onAddToPlaylist = { songToAddToPlaylist = it },
                                onStartDownload = { startDownload(it) },
                                onCancelDownload = { song ->
                                    OfflineDownloadManager.cancelDownload(
                                        tokenManager.serverUrl,
                                        tokenManager.username,
                                        song.id
                                    )
                                },
                                onEditTags = { videoToEditTags = it },
                                onOpenSongMore = { actionSheetSong = it }
                            )
                        }

                        MusicSubTab.OFFLINE -> {
                            OfflineMusicScreen(
                                offlineSongs = offlineSongs,
                                offlineSearchQuery = offlineSearchQuery,
                                onOfflineSearchQueryChange = { offlineSearchQuery = it },
                                activeServerUrl = tokenManager.activeServerUrl,
                                currentSongId = currentSongDto?.id,
                                isPlaying = isPlaying,
                                activeDownloadCount = downloadStates.size,
                                isImporting = isImporting,
                                importProgress = importProgress,
                                listState = offlineListState,
                                onShowImportMenu = { showImportMenu = true },
                                onCancelImport = { importJob?.cancel() },
                                onCancelAllDownloads = { OfflineDownloadManager.cancelAllDownloads() },
                                onPlayAudioList = { songs, idx ->
                                    songs.forEach { knownSongDetails[it.id] = it }
                                    onPlaySongFromList(songs, idx)
                                },
                                onPlayOfflineVideo = { dl, allDtos ->
                                    if (isPlaying) onPlayPauseClick()
                                    val dto = dl.toMediaFileDto()
                                    openVideo(
                                        song = dto,
                                        candidates = allDtos,
                                        explicitLocalPath = dl.localFilePath,
                                        playbackContext = VideoPlaybackContext.forOffline(dto)
                                    )
                                },
                                onOpenOfflineMore = { actionSheetOfflineSong = it }
                            )
                        }
                    }
                }

                RootTab.VIDEO -> {
                    if (videoWorkViewModel != null) {
                        MobileVideoWorksScreen(
                            workVm = videoWorkViewModel,
                            videoViewModel = videoViewModel,
                            tokenManager = tokenManager,
                            onOpenWorkDetail = { workId -> videoWorkViewModel.openWorkDetail(workId) },
                            onResumeVideo = { rec, dynamicNext ->
                                val ctx = rec.toPlaybackContext()
                                val targetSong = dynamicNext ?: rec.toMediaFileDto()
                                if (isPlaying) onPlayPauseClick()
                                openVideo(
                                    song = targetSong,
                                    candidates = listOf(targetSong),
                                    playbackContext = ctx,
                                    startFromBeginning = (dynamicNext == null && rec.status == PersistedWatchStatus.COMPLETED)
                                )
                            },
                            onViewAllRecent = {
                                selectRootTab(RootTab.DIRECTORIES)
                                videoViewModel.selectHomeTab(VideoHomeTab.RECENT)
                            },
                            onOpenDirectories = {
                                selectRootTab(RootTab.DIRECTORIES)
                                videoViewModel.selectHomeTab(VideoHomeTab.DIRECTORY)
                            }
                        )
                    }
                }

                RootTab.DIRECTORIES -> {
                    VideoTabContainer(
                        viewModel = videoViewModel,
                        videoWorkViewModel = videoWorkViewModel,
                        directoryBrowserViewModel = directoryBrowserViewModel,
                        discoverViewModel = discoverViewModel,
                        tokenManager = tokenManager,
                        favoriteSongIds = favoriteSongIds,
                        currentSongId = currentSongDto?.id,
                        isAudioPlaying = isPlaying,
                        offlineRefreshTrigger = offlineRefreshTrigger,
                        downloadStates = downloadStates,
                        updatedCoverUrls = updatedCoverUrls,
                        onPlayVideo = { mv, ctx, candidates ->
                            if (isPlaying) onPlayPauseClick()
                            openVideo(
                                song = mv,
                                candidates = candidates,
                                playbackContext = ctx,
                                startFromBeginning = false
                            )
                        },
                        onRestartVideo = { mv, ctx, candidates ->
                            if (isPlaying) onPlayPauseClick()
                            openVideo(
                                song = mv,
                                candidates = candidates,
                                playbackContext = ctx,
                                startFromBeginning = true
                            )
                        },
                        onPlayDiscoveredVideoPlan = { plan, resolve, onExit ->
                            openDiscoveredVideoPlan(plan, resolve, onExit)
                        },
                        onPlayDiscoveredAudioSeed = { songs, idx ->
                            songs.forEach { knownSongDetails[it.id] = it }
                            onPlaySongFromList(songs, idx)
                        },
                        onPlayUnifiedDirectoryAudioQueue = { ref, rec, sortBy, desc, q, seeds, startId ->
                            seeds.forEach { knownSongDetails[it.id] = it }
                            onPlayUnifiedDirectoryAudioQueue(ref, rec, sortBy, desc, q, seeds, startId)
                        },
                        onToggleFavorite = { toggleFavorite(it) },
                        onAddToPlaylist = { songToAddToPlaylist = it },
                        onStartDownload = { startDownload(it) },
                        onCancelDownload = { song ->
                            OfflineDownloadManager.cancelDownload(
                                tokenManager.serverUrl,
                                tokenManager.username,
                                song.id
                            )
                        },
                        onEditTags = { videoToEditTags = it },
                        onOpenAudioMore = { actionSheetSong = it }
                    )
                }

                RootTab.MINE -> {
                    MineScreen(
                        selectedSubTab = selectedMineSubTab,
                        onSelectSubTab = { selectMineSubTab(it) },
                        tokenManager = tokenManager,
                        favoriteSongIds = favoriteSongIds,
                        favoritesState = favoritesState,
                        historyState = historyState,
                        playlists = playlists,
                        isPlaylistsLoading = isPlaylistsLoading,
                        playlistsError = playlistsError,
                        activePlaylistId = activePlaylistId,
                        currentSongId = currentSongDto?.id,
                        isPlaying = isPlaying,
                        offlineRefreshTrigger = offlineRefreshTrigger,
                        downloadStates = downloadStates,
                        updatedCoverUrls = updatedCoverUrls,
                        historyListState = historyListState,
                        favoritesListState = favoritesListState,
                        playlistsListState = playlistsListState,
                        onRefreshFavorites = { loadFavoritesList(forceRefresh = true) },
                        onLoadMoreFavorites = { favoritesCoordinator.loadNextPage() },
                        onRefreshHistory = { loadHistoryList(forceRefresh = true) },
                        onLoadMoreHistory = { historyCoordinator.loadNextPage() },
                        onRefreshPlaylists = { loadPlaylists() },
                        onOpenPlaylist = { activePlaylistId = it },
                        onClosePlaylist = { activePlaylistId = null },
                        onCreatePlaylistClick = { showCreatePlaylistDialog = true },
                        onDeletePlaylistRequest = { playlistPendingDelete = it },
                        onPlayAudioFromList = { songs, idx ->
                            songs.forEach { knownSongDetails[it.id] = it }
                            onPlaySongFromList(songs, idx)
                        },
                        onPlayFavoritesQueue = { seedSongs, startSongId ->
                            seedSongs.forEach { knownSongDetails[it.id] = it }
                            onPlayFavoritesQueue(seedSongs, startSongId)
                        },
                        onPlayHistoryQueue = { seedSongs, startSongId ->
                            seedSongs.forEach { knownSongDetails[it.id] = it }
                            onPlayHistoryQueue(seedSongs, startSongId)
                        },
                        onPlayVideo = { mv, all, ctx ->
                            if (isPlaying) onPlayPauseClick()
                            openVideo(
                                song = mv,
                                candidates = all,
                                playbackContext = ctx ?: VideoPlaybackContext.forMediaItem(mv)
                            )
                        },
                        onToggleFavorite = { toggleFavorite(it) },
                        onRemoveFavoriteItem = { toggleFavorite(it) },
                        onStartDownload = { startDownload(it) },
                        onCancelDownload = { song ->
                            OfflineDownloadManager.cancelDownload(
                                tokenManager.serverUrl,
                                tokenManager.username,
                                song.id
                            )
                        },
                        onOpenSongMore = { actionSheetSong = it }
                    )
                }
            }
        }
    }

    // 统一音频「更多 ⋮」操作面板（曲库 / 音频目录 / 收藏 / 历史 / 歌单）
    actionSheetSong?.let { target ->
        val isFav = favoriteSongIds.contains(target.id)
        val downloaded = remember(target.id, offlineRefreshTrigger, tokenManager.token) {
            OfflineDownloadManager.getDownloadedSong(
                context,
                tokenManager.serverUrl,
                tokenManager.username,
                target.id
            )
        }
        val taskKey = remember(target.id, tokenManager.serverUrl, tokenManager.username) {
            OfflineDownloadManager.taskKeyFor(tokenManager.serverUrl, tokenManager.username, target.id)
        }
        val dlProgress = downloadStates[taskKey]
        val coverUrl = updatedCoverUrls[target.id]
            ?: WebMusicNetwork.buildCoverUrl(tokenManager.activeServerUrl, target.coverArt)
        val hasDirHint = !target.isVideo() &&
            (!target.parentPath.isNullOrBlank() || !target.filePath.isNullOrBlank())

        MediaActionSheet(
            song = target,
            coverUrl = coverUrl,
            isFavorite = isFav,
            isDownloaded = downloaded != null,
            isImported = downloaded?.source == DownloadedSong.SOURCE_IMPORT,
            downloadProgress = dlProgress,
            onDismiss = { actionSheetSong = null },
            onPlayNext = if (!target.isVideo()) {
                {
                    knownSongDetails[target.id] = target
                    onPlayNextSong(target)
                }
            } else null,
            onToggleFavorite = { toggleFavorite(target.id) },
            onAddToPlaylist = { songToAddToPlaylist = target },
            onStartDownload = { startDownload(target) },
            onCancelDownload = {
                OfflineDownloadManager.cancelDownload(
                    tokenManager.serverUrl,
                    tokenManager.username,
                    target.id
                )
            },
            onDeleteOffline = if (downloaded != null) {
                { songPendingDelete = downloaded }
            } else null,
            onOpenDirectory = if (hasDirHint) {
                {
                    selectRootTab(RootTab.MUSIC)
                    selectMusicSubTab(MusicSubTab.DIRECTORY)
                    if (directoryBrowserViewModel != null) {
                        directoryBrowserViewModel.sessionFor(
                            scopeId = DirectoryBrowserStateStore.SCOPE_MOBILE_MUSIC,
                            defaultFilter = DirectoryMediaFilter.AUDIO,
                            defaultViewMode = DirectoryContentViewMode.LIST,
                            autoSelectDefaultSource = false
                        ).openMediaParentDirectory(target, mediaFilter = DirectoryMediaFilter.AUDIO)
                    } else {
                        musicDirectoryViewModel.openSongParentDirectory(target)
                    }
                }
            } else null,
            onShowDetails = {
                songForDetails = target
                songForDetailsIsImported = downloaded?.source == DownloadedSong.SOURCE_IMPORT
            }
        )
    }

    // 离线曲目「更多 ⋮」操作面板
    actionSheetOfflineSong?.let { dl ->
        val dto = remember(dl) { dl.toMediaFileDto() }
        val isImported = dl.source == DownloadedSong.SOURCE_IMPORT
        val coverUrl = WebMusicNetwork.buildCoverUrl(tokenManager.activeServerUrl, dto.coverArt)

        MediaActionSheet(
            song = dto,
            coverUrl = coverUrl,
            isFavorite = favoriteSongIds.contains(dl.id),
            isDownloaded = true,
            isImported = isImported,
            downloadProgress = null,
            onDismiss = { actionSheetOfflineSong = null },
            onPlayNext = if (!dl.isVideo()) {
                {
                    knownSongDetails[dto.id] = dto
                    onPlayNextSong(dto)
                }
            } else null,
            onToggleFavorite = if (!isImported && tokenManager.token != null && dl.id > 0) {
                { toggleFavorite(dl.id) }
            } else null,
            onAddToPlaylist = if (!isImported && tokenManager.token != null && dl.id > 0) {
                { songToAddToPlaylist = dto }
            } else null,
            onDeleteOffline = { songPendingDelete = dl },
            onShowDetails = {
                songForDetails = dto
                songForDetailsIsImported = isImported
            }
        )
    }

    // 曲目与音质详情弹窗
    songForDetails?.let { detailSong ->
        val isDl = remember(detailSong.id, offlineRefreshTrigger, tokenManager.token) {
            OfflineDownloadManager.isDownloaded(
                context,
                tokenManager.serverUrl,
                tokenManager.username,
                detailSong.id
            )
        }
        SongDetailsDialog(
            song = detailSong,
            isDownloaded = isDl,
            isImported = songForDetailsIsImported,
            onDismiss = { songForDetails = null }
        )
    }

    // 本机导入方式选择弹窗
    if (showImportMenu) {
        AlertDialog(
            onDismissRequest = { showImportMenu = false },
            title = { Text("导入本机媒体", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "从本地存储导入音乐或视频到离线音乐库（原地引用，不额外占用磁盘空间）：",
                        fontSize = 13.sp,
                        color = Color.LightGray
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    OutlinedButton(
                        onClick = {
                            showImportMenu = false
                            onSelectFolderToImport { treeUri ->
                                isImporting = true
                                importProgress = null
                                importJob = scope.launch {
                                    try {
                                        val importer = LocalMediaImporter(context)
                                        val result = importer.importDirectoryTree(treeUri) { p ->
                                            importProgress = p
                                        }
                                        Toast.makeText(
                                            context,
                                            MediaImportFilter.formatImportSummary(
                                                result.added,
                                                result.skippedDuplicate,
                                                result.unsupported,
                                                result.failed
                                            ),
                                            Toast.LENGTH_LONG
                                        ).show()
                                        offlineRefreshTrigger++
                                    } catch (e: Exception) {
                                        if (e is CancellationException) {
                                            Toast.makeText(context, "已取消导入", Toast.LENGTH_SHORT).show()
                                        } else {
                                            Toast.makeText(context, "导入失败: ${e.message}", Toast.LENGTH_LONG).show()
                                        }
                                    } finally {
                                        isImporting = false
                                        importProgress = null
                                        importJob = null
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("选择整个文件夹（推荐递归扫描）")
                    }
                    OutlinedButton(
                        onClick = {
                            showImportMenu = false
                            onSelectFilesToImport { uris ->
                                isImporting = true
                                importProgress = null
                                importJob = scope.launch {
                                    try {
                                        val importer = LocalMediaImporter(context)
                                        val result = importer.importDocumentUris(uris) { p ->
                                            importProgress = p
                                        }
                                        Toast.makeText(
                                            context,
                                            MediaImportFilter.formatImportSummary(
                                                result.added,
                                                result.skippedDuplicate,
                                                result.unsupported,
                                                result.failed
                                            ),
                                            Toast.LENGTH_LONG
                                        ).show()
                                        offlineRefreshTrigger++
                                    } catch (e: Exception) {
                                        if (e is CancellationException) {
                                            Toast.makeText(context, "已取消导入", Toast.LENGTH_SHORT).show()
                                        } else {
                                            Toast.makeText(context, "导入失败: ${e.message}", Toast.LENGTH_LONG).show()
                                        }
                                    } finally {
                                        isImporting = false
                                        importProgress = null
                                        importJob = null
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("多选媒体文件")
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showImportMenu = false }) {
                    Text("取消")
                }
            }
        )
    }

    // 删除/移除离线曲目确认弹窗
    if (songPendingDelete != null) {
        val song = songPendingDelete!!
        val isImported = song.source == DownloadedSong.SOURCE_IMPORT
        AlertDialog(
            onDismissRequest = { songPendingDelete = null },
            title = {
                Text(if (isImported) "移除本机音乐" else "删除离线文件")
            },
            text = {
                Text(
                    if (isImported) {
                        "确定将《${song.title}》从离线音乐库中移除？\n\n提示：此操作仅删除应用内索引，绝不会删除您手机上的原始文件。"
                    } else {
                        "确定删除《${song.title}》的本地离线缓存吗？"
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            OfflineDownloadManager.deleteDownload(
                                context,
                                tokenManager.serverUrl,
                                tokenManager.username,
                                song.id
                            )
                            withContext(Dispatchers.Main) {
                                offlineRefreshTrigger++
                                songPendingDelete = null
                            }
                        }
                    }
                ) {
                    Text(if (isImported) "移除" else "删除", color = Color(0xFFFF5252))
                }
            },
            dismissButton = {
                TextButton(onClick = { songPendingDelete = null }) {
                    Text("取消")
                }
            }
        )
    }

    // 删除歌单二次确认弹窗
    playlistPendingDelete?.let { targetPlaylist ->
        AlertDialog(
            onDismissRequest = { if (!isDeletingPlaylist) playlistPendingDelete = null },
            containerColor = DarkSurface,
            title = { Text("删除歌单", fontWeight = FontWeight.Bold, color = Color.White) },
            text = {
                Text(
                    text = "确定删除歌单《${targetPlaylist.name}》（共 ${targetPlaylist.count} 首）吗？\n\n提示：仅删除该歌单，不会删除曲库中的原始歌曲。",
                    color = Color.LightGray,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !isDeletingPlaylist,
                    onClick = {
                        scope.launch {
                            isDeletingPlaylist = true
                            try {
                                val api = WebMusicNetwork.createApi(tokenManager)
                                withContext(Dispatchers.IO) {
                                    api.deletePlaylist(targetPlaylist.id)
                                }
                                if (activePlaylistId == targetPlaylist.id) {
                                    activePlaylistId = null
                                }
                                Toast.makeText(context, "已删除歌单：${targetPlaylist.name}", Toast.LENGTH_SHORT).show()
                                playlistPendingDelete = null
                                loadPlaylists()
                            } catch (e: Exception) {
                                Toast.makeText(context, "删除失败：${e.message ?: "网络异常"}", Toast.LENGTH_LONG).show()
                            } finally {
                                isDeletingPlaylist = false
                            }
                        }
                    }
                ) {
                    Text(if (isDeletingPlaylist) "删除中..." else "删除", color = Color(0xFFFF5252))
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isDeletingPlaylist,
                    onClick = { playlistPendingDelete = null }
                ) {
                    Text("取消", color = Color.LightGray)
                }
            }
        )
    }

    // 新建歌单对话框
    if (showCreatePlaylistDialog) {
        AlertDialog(
            onDismissRequest = {
                showCreatePlaylistDialog = false
                newPlaylistNameInput = ""
            },
            title = { Text("新建歌单") },
            text = {
                OutlinedTextField(
                    value = newPlaylistNameInput,
                    onValueChange = { newPlaylistNameInput = it },
                    label = { Text("歌单名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val name = newPlaylistNameInput.trim()
                        if (name.isNotEmpty()) {
                            scope.launch {
                                try {
                                    val api = WebMusicNetwork.createApi(tokenManager)
                                    withContext(Dispatchers.IO) {
                                        api.createPlaylist(CreatePlaylistRequest(name = name))
                                    }
                                    loadPlaylists()
                                } catch (e: Exception) {
                                }
                                showCreatePlaylistDialog = false
                                newPlaylistNameInput = ""
                            }
                        }
                    },
                    enabled = newPlaylistNameInput.isNotBlank()
                ) {
                    Text("创建")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showCreatePlaylistDialog = false
                    newPlaylistNameInput = ""
                }) {
                    Text("取消")
                }
            }
        )
    }

    // 添加到歌单对话框
    if (songToAddToPlaylist != null) {
        AddToPlaylistDialog(
            songId = songToAddToPlaylist!!.id,
            songTitle = songToAddToPlaylist!!.title ?: "未知歌曲",
            tokenManager = tokenManager,
            onDismiss = { songToAddToPlaylist = null },
            onSuccess = { _ ->
                songToAddToPlaylist = null
                loadPlaylists()
            }
        )
    }

    // 全屏沉浸播放器
    if (showFullPlayer && currentSongDto != null) {
        FullPlayerSheet(
            currentSong = currentSongDto,
            coverUrl = currentCoverUrl,
            isPlaying = isPlaying,
            progressState = progressState,
            durationMsState = durationMsState,
            currentPosMsState = currentPosMsState,
            seekEnabledState = seekEnabledState,
            playbackMode = playbackMode,
            lyrics = lyrics,
            queueItems = queueItems,
            isFavorite = currentSongDto.id != 0 && favoriteSongIds.contains(currentSongDto.id),
            onToggleFavorite = { toggleFavorite(currentSongDto.id) },
            onAddToPlaylist = { songToAddToPlaylist = currentSongDto },
            onPlayPauseClick = onPlayPauseClick,
            onPreviousClick = onPreviousClick,
            onNextClick = onNextClick,
            onSeekTo = onSeekTo,
            onToggleMode = onToggleMode,
            onPlayQueueIndex = onPlayQueueIndex,
            onRemoveQueueIndex = onRemoveQueueIndex,
            onManageLyrics = { lyricsManagerSong = currentSongDto },
            onDismiss = { showFullPlayer = false }
        )
    }

    // 歌词管理：网易云搜索匹配 / AI 生成（对齐 Web 版 LyricsPanel 能力）
    val lyricsManagerTarget = lyricsManagerSong
    if (lyricsManagerTarget != null) {
        LyricsManagerSheet(
            song = lyricsManagerTarget,
            tokenManager = tokenManager,
            knownDurationMs = durationMsState.value,
            onDismiss = { lyricsManagerSong = null },
            onSaved = { content -> onLyricsUpdated(lyricsManagerTarget.id, content) },
            onCoverUpdated = { coverUrl ->
                updatedCoverUrls[lyricsManagerTarget.id] = coverUrl
                val idx = mediaList.indexOfFirst { it.id == lyricsManagerTarget.id }
                if (idx >= 0) {
                    mediaList[idx] = mediaList[idx].copy(coverArt = coverUrl)
                }
            }
        )
    }

    val onPostLoginRefresh: () -> Unit = {
        showLoginDialog = false
        oidcLoginError = null
        onClearSession()
        mediaList.clear()
        currentPage = 1
        totalSongs = 0
        hasLoadedAudioLibrary = false
        searchQuery = ""
        offlineSearchQuery = ""
        confirmedQuery = ""
        isDebouncingSearch = false
        libraryError = null
        favoritesCoordinator.reset()
        historyCoordinator.reset()
        playlists.clear()
        playlistsError = null
        activePlaylistId = null
        offlineRefreshTrigger++
        loadFavoriteIds()
        if (selectedRootTab == RootTab.MUSIC && selectedMusicSubTab == MusicSubTab.LIBRARY) {
            val v = ++queryVersion
            executeQuery(1, null, append = false, v)
        } else if (selectedRootTab == RootTab.MINE) {
            when (selectedMineSubTab) {
                MineSubTab.RECENT -> loadHistoryList(forceRefresh = true)
                MineSubTab.FAVORITES -> loadFavoritesList(forceRefresh = true)
                MineSubTab.PLAYLISTS -> loadPlaylists()
            }
        }
        videoViewModel.bind(tokenManager, isVideoTabActive = (selectedRootTab == RootTab.DIRECTORIES))
        videoWorkViewModel?.bind(tokenManager)
        musicDirectoryViewModel.bind(
            tokenManager,
            directoryTabActive = (selectedRootTab == RootTab.MUSIC && selectedMusicSubTab == MusicSubTab.DIRECTORY)
        )
        directoryBrowserViewModel?.bind(tokenManager)
        discoverViewModel?.bind(tokenManager)
    }

    // 观察 Activity lifecycleScope 完成的 Pocket ID 回调结果（不会因重组取消兑换）
    LaunchedEffect(oidcCallbackState) {
        when (val st = oidcCallbackState) {
            is OidcCallbackUiState.Success -> {
                onOidcCallbackReset()
                Toast.makeText(context, "Pocket ID 登录成功", Toast.LENGTH_SHORT).show()
                onPostLoginRefresh()
            }
            is OidcCallbackUiState.Error -> {
                onOidcCallbackReset()
                oidcLoginError = st.message
                showLoginDialog = true
            }
            else -> Unit
        }
    }

    // 登录与设置对话框 (Pocket ID Passkey + 服务器/内网设置)
    if (showLoginDialog) {
        LoginSettingDialog(
            tokenManager = tokenManager,
            externalError = oidcLoginError,
            isCompletingOidcLogin = isCompletingOidcLogin,
            onClearExternalError = { oidcLoginError = null },
            onDismiss = { showLoginDialog = false },
            onLoginSuccess = onPostLoginRefresh,
            onLogout = {
                // 1. 取消在途列表请求并递增版本，防止旧响应在退出后回填
                activeFetchJob?.cancel()
                activeFetchJob = null
                queryVersion++

                // 2. 取消所有在途下载任务，阻断旧会话网络与写入
                OfflineDownloadManager.cancelAllDownloads()

                // 3. 清理登录凭据
                tokenManager.clear()

                // 4. 清理播放会话（停止 ExoPlayer、清空 MediaItems、重置播放状态）
                onClearSession()

                // 5. 清空曲库与状态
                mediaList.clear()
                currentPage = 1
                totalSongs = 0
                hasLoadedAudioLibrary = false
                searchQuery = ""
                offlineSearchQuery = ""
                confirmedQuery = ""
                isDebouncingSearch = false
                libraryError = null
                audioFilterExpanded = false
                audioSelectedQuality = null
                audioSelectedFormat = null
                audioSelectedGenre = null
                confirmedAudioCriteria = null
                knownSongDetails.clear()

                videoViewModel.onSessionCleared()
                videoWorkViewModel?.onSessionCleared()
                showVideoWorksSearch = false
                musicDirectoryViewModel.onSessionCleared()
                directoryBrowserViewModel?.onSessionCleared()
                discoverViewModel?.onSessionCleared()
                flushMobileDiscoverExit()
                clearMobileDiscoverHooks()
                mobileVideoSessionNonce++
                activeVideoSong = null
                activeVideoLocalPath = null
                activeVideoPlaylist = emptyList()
                activeVideoContext = null
                activeVideoStartFromBeginning = false

                offlineRefreshTrigger++
                favoriteSongIds = emptySet()
                favoritesCoordinator.reset()
                historyCoordinator.reset()
                playlists.clear()
                playlistsError = null
                playlistPendingDelete = null
                activePlaylistId = null
                songToAddToPlaylist = null
                actionSheetSong = null
                actionSheetOfflineSong = null
                songForDetails = null
            },
            onStopPlaybackForCacheClear = {
                onClearSession()
            },
            onCheckUpdate = {
                // 关闭设置弹窗，避免两层 Dialog 叠加
                showLoginDialog = false
                updateController.checkManually()
            }
        )
    }

    // 视频自定义 Tag 编辑弹窗（调用 PUT /api/media/{id} 写入 Genre，并同步进搜索筛选栏）
    videoToEditTags?.let { targetVideo ->
        var editingTags by remember(targetVideo.id) {
            mutableStateOf(VideoProgressStore.parseTags(targetVideo.genre))
        }
        var newTagText by remember(targetVideo.id) { mutableStateOf("") }
        var isSavingTags by remember(targetVideo.id) { mutableStateOf(false) }
        val suggestedTags = remember(videoViewModel.customTags, editingTags) {
            (listOf("精选", "待看", "下饭", "4K珍藏") + videoViewModel.customTags)
                .distinct()
                .filter { it !in editingTags }
        }

        AlertDialog(
            onDismissRequest = { if (!isSavingTags) videoToEditTags = null },
            containerColor = DarkSurface,
            title = {
                Text(
                    text = "管理视频标签",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = targetVideo.title ?: "未知视频",
                        color = Color.LightGray,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (editingTags.isNotEmpty()) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(editingTags) { tag ->
                                FilterChip(
                                    selected = true,
                                    onClick = { editingTags = editingTags - tag },
                                    label = { Text("$tag ×", fontSize = 11.sp) }
                                )
                            }
                        }
                    } else {
                        Text("暂无标签，可输入或点下方快捷标签添加", color = Color.Gray, fontSize = 11.sp)
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedTextField(
                            value = newTagText,
                            onValueChange = { newTagText = it },
                            placeholder = { Text("输入自定义标签...", fontSize = 13.sp, color = Color.Gray) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = GreenPrimary,
                                unfocusedBorderColor = Color(0xFF3A3A3A),
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White
                            )
                        )
                        Button(
                            onClick = {
                                val cleaned = newTagText.trim().replace(",", "").replace("，", "")
                                if (cleaned.isNotEmpty() && cleaned !in editingTags) {
                                    editingTags = editingTags + cleaned
                                }
                                newTagText = ""
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary, contentColor = Color.Black),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Text("添加", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }

                    if (suggestedTags.isNotEmpty()) {
                        Text("快捷标签（点击添加）", color = Color.Gray, fontSize = 11.sp)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(suggestedTags) { sug ->
                                FilterChip(
                                    selected = false,
                                    onClick = { editingTags = editingTags + sug },
                                    label = { Text("+ $sug", fontSize = 11.sp) }
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !isSavingTags,
                    onClick = {
                        val finalTags = (editingTags + listOfNotNull(
                            newTagText.trim().replace(",", "").replace("，", "").takeIf { it.isNotEmpty() }
                        )).distinct()
                        val joined = VideoProgressStore.joinTags(finalTags)
                        scope.launch {
                            isSavingTags = true
                            try {
                                val api = WebMusicNetwork.createApi(tokenManager)
                                val resp = withContext(Dispatchers.IO) {
                                    api.updateMedia(targetVideo.id, UpdateMediaRequest(genre = joined))
                                }
                                if (resp.isSuccessful) {
                                    videoViewModel.onVideoTagsUpdated(targetVideo.id, joined, finalTags)
                                    if (activeVideoSong?.id == targetVideo.id) {
                                        activeVideoSong = activeVideoSong?.copy(genre = joined)
                                    }
                                    Toast.makeText(context, "标签已保存", Toast.LENGTH_SHORT).show()
                                    videoToEditTags = null
                                } else {
                                    Toast.makeText(context, "保存失败: HTTP ${resp.code()}", Toast.LENGTH_SHORT).show()
                                }
                            } catch (e: Exception) {
                                Toast.makeText(context, "保存失败: ${e.message ?: "网络异常"}", Toast.LENGTH_SHORT).show()
                            } finally {
                                isSavingTags = false
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary, contentColor = Color.Black)
                ) {
                    Text(if (isSavingTags) "保存中..." else "保存")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isSavingTags,
                    onClick = { videoToEditTags = null }
                ) {
                    Text("取消", color = Color.LightGray)
                }
            }
        )
    }

    // 手机端影视搜索 / 人物作品 / 作品详情全屏浮层（位于 Scaffold 之上、播放器之下）
    if (showVideoWorksSearch && videoWorkViewModel != null) {
        MobileVideoWorksSearchOverlay(
            tokenManager = tokenManager,
            isChildOverlayOpen = (videoWorkViewModel.activeWorkId != null || videoWorkViewModel.activePersonName != null || activeVideoSong != null),
            onOpenWorkDetail = { workId -> videoWorkViewModel.openWorkDetail(workId) },
            onOpenPerson = { person, role -> videoWorkViewModel.openPerson(person.name, role, person) },
            onDismiss = { showVideoWorksSearch = false }
        )
    }

    if (videoWorkViewModel?.activePersonName != null) {
        MobilePersonWorksScreen(
            workVm = videoWorkViewModel,
            tokenManager = tokenManager,
            isDetailOpen = (videoWorkViewModel.activeWorkId != null),
            isPlayerOpen = (activeVideoSong != null),
            onOpenWorkDetail = { workId -> videoWorkViewModel.openWorkDetail(workId) },
            onDismiss = { videoWorkViewModel.dismissPerson() }
        )
    }

    if (videoWorkViewModel?.activeWorkId != null) {
        MobileVideoWorkDetailScreen(
            workVm = videoWorkViewModel,
            videoViewModel = videoViewModel,
            tokenManager = tokenManager,
            favoriteSongIds = favoriteSongIds,
            isPlayerOpen = (activeVideoSong != null),
            onToggleFavorite = { toggleFavorite(it) },
            onPlayVideo = { mv, ctx, candidates, restart ->
                if (isPlaying) onPlayPauseClick()
                openVideo(
                    song = mv,
                    candidates = candidates,
                    playbackContext = ctx,
                    startFromBeginning = restart
                )
            },
            onOpenPerson = { name, role -> videoWorkViewModel.openPerson(name, role) },
            onLocateDirectory = { ref, highlightMediaId ->
                showVideoWorksSearch = false
                videoWorkViewModel.dismissPerson()
                videoWorkViewModel.dismissWorkDetail()
                selectRootTab(RootTab.DIRECTORIES)
                videoViewModel.selectHomeTab(VideoHomeTab.DIRECTORY)
                val sess = directoryBrowserViewModel?.sessionFor(
                    scopeId = DirectoryBrowserStateStore.SCOPE_MOBILE_VIDEO,
                    defaultFilter = DirectoryMediaFilter.ALL,
                    defaultViewMode = DirectoryContentViewMode.LIST,
                    autoSelectDefaultSource = false
                )
                if (sess != null) {
                    sess.revealAndSelectDirectory(
                        DirectoryLocateRequest(
                            targetRef = ref,
                            highlightMediaId = highlightMediaId,
                            mediaFilter = DirectoryMediaFilter.ALL
                        )
                    )
                } else {
                    videoViewModel.openDirectory(ref = ref, highlightMediaId = highlightMediaId)
                }
            },
            onDismiss = { videoWorkViewModel.dismissWorkDetail() }
        )
    }

    // 全屏 MV 视频播放器
    // 播放器是 Activity 窗口内的一层全屏浮层（不是独立 Dialog 窗口）：
    // Dialog 窗口会被系统 inset 收窄，导致全屏仍有大黑边，详见 VideoPlayerDialog 注释
    if (activeVideoSong != null) {
        val currentVideo = activeVideoSong!!
        val currentCtx = activeVideoContext ?: VideoPlaybackContext.forMediaItem(currentVideo)
        Box(modifier = Modifier.fillMaxSize()) {
            VideoPlayerDialog(
                song = currentVideo,
                serverUrl = tokenManager.activeServerUrl,
                token = tokenManager.token,
                username = tokenManager.username,
                localFilePath = activeVideoLocalPath,
                storageServerUrl = tokenManager.serverUrl,
                playlist = activeVideoPlaylist,
                playbackContext = currentCtx,
                watchRepository = videoViewModel.watchRepository,
                startFromBeginning = activeVideoStartFromBeginning,
                onSelectEpisode = { next ->
                    if (next.id < 0) {
                        val target = mobileDeferredTargets[next.id]
                        if (target == null) {
                            Toast.makeText(context, "该剧集尚未登记完成，请重试", Toast.LENGTH_SHORT).show()
                        } else {
                            val expectedNonce = mobileVideoSessionNonce
                            mobileSelectEpisodeJob?.cancel()
                            mobileSelectEpisodeJob = scope.launch {
                                val res = startMobileDeferredResolution(target, expectedNonce)?.await()
                                if (mobileVideoSessionNonce != expectedNonce || res == null) return@launch
                                res.onSuccess { resolved ->
                                    flushMobileDiscoverExit()
                                    mobileDiscoveredMediaId = resolved.id
                                    mobileDiscoveredStartedAtMs = SystemClock.elapsedRealtime()
                                    openVideoInternal(
                                        song = resolved,
                                        candidates = activeVideoPlaylist,
                                        explicitLocalPath = null,
                                        playbackContext = currentCtx,
                                        startFromBeginning = false
                                    )
                                }.onFailure { err ->
                                    Toast.makeText(
                                        context,
                                        "登记下一集失败：${err.message ?: "请检查网络"}",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        }
                    } else if (mobileDiscoverExitCallback != null) {
                        flushMobileDiscoverExit()
                        mobileDiscoveredMediaId = next.id
                        mobileDiscoveredStartedAtMs = SystemClock.elapsedRealtime()
                        openVideoInternal(
                            song = next,
                            candidates = activeVideoPlaylist,
                            explicitLocalPath = null,
                            playbackContext = currentCtx,
                            startFromBeginning = false
                        )
                    } else {
                        openVideoInternal(
                            song = next,
                            candidates = activeVideoPlaylist,
                            explicitLocalPath = null,
                            playbackContext = currentCtx,
                            startFromBeginning = false
                        )
                    }
                },
                onSelectRecent = { recentRecord ->
                    openVideo(
                        song = recentRecord.toMediaFileDto(),
                        candidates = listOf(recentRecord.toMediaFileDto()),
                        playbackContext = recentRecord.toPlaybackContext(),
                        startFromBeginning = false
                    )
                },
                onProgressSaved = {
                    // 仅刷新本地进度，不触发网络选集请求；若属「发现」临近片尾则静默预登记唯一 1 集下一集
                    videoViewModel.refreshLocalStores(resolveNextUp = false)
                    handleMobileDiscoverProgressHeartbeat()
                },
                onWatchCompletionChanged = {
                    videoViewModel.refreshLocalStores(
                        resolveNextUp = (selectedRootTab == RootTab.VIDEO || selectedRootTab == RootTab.DIRECTORIES)
                    )
                },
                onDismiss = {
                    flushMobileDiscoverExit()
                    clearMobileDiscoverHooks()
                    mobileVideoSessionNonce++
                    activeVideoSong = null
                    activeVideoLocalPath = null
                    activeVideoPlaylist = emptyList()
                    activeVideoContext = null
                    activeVideoStartFromBeginning = false
                    videoViewModel.refreshLocalStores(
                        resolveNextUp = (selectedRootTab == RootTab.VIDEO || selectedRootTab == RootTab.DIRECTORIES)
                    )
                }
            )
        }
    }

    // 应用内更新流程（检查 / 下载 / 安装 状态机驱动）
    UpdateDialogHost(controller = updateController)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun LoginSettingDialog(
    tokenManager: TokenManager,
    externalError: String? = null,
    isCompletingOidcLogin: Boolean = false,
    onClearExternalError: () -> Unit = {},
    onDismiss: () -> Unit,
    onLoginSuccess: () -> Unit,
    onLogout: () -> Unit,
    onStopPlaybackForCacheClear: () -> Unit,
    onCheckUpdate: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember { AppSettings.getInstance(context) }

    var serverUrl by remember { mutableStateOf(tokenManager.serverUrl) }
    var routeMode by remember { mutableStateOf(tokenManager.routeMode) }
    var lanAddress by remember { mutableStateOf(tokenManager.lanAddress) }
    var useIntranet by remember { mutableStateOf(tokenManager.useIntranet) }
    var intranetUrl by remember { mutableStateOf(tokenManager.intranetUrl) }
    val resolvedRoute by SmartNetworkRouter.currentRoute.collectAsState()
    var username by remember { mutableStateOf(tokenManager.username ?: "") }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf(externalError ?: "") }
    var isLoggingIn by remember { mutableStateOf(false) }
    var isLoggingOut by remember { mutableStateOf(false) }
    var logoutFailedNeedsForce by remember { mutableStateOf(false) }
    var legacyPasswordAllowed by remember { mutableStateOf(false) }
    var isClearingCache by remember { mutableStateOf(false) }

    var isLoggedIn by remember { mutableStateOf(tokenManager.token != null) }
    val defaultQrMode = remember(context) { isTelevisionEnvironment(context) }
    var showQrLogin by remember { mutableStateOf(defaultQrMode) }
    var showServerAdvanced by remember { mutableStateOf(!defaultQrMode) }

    LaunchedEffect(externalError) {
        if (!externalError.isNullOrBlank()) {
            statusText = externalError
        }
    }

    LaunchedEffect(isLoggedIn, serverUrl) {
        if (!isLoggedIn && PkceHelper.isAllowedPublicHttpsOrigin(serverUrl)) {
            runCatching {
                val cfg = withContext(Dispatchers.IO) {
                    WebMusicNetwork.createAnonymousApi(serverUrl).getAuthConfig()
                }
                legacyPasswordAllowed = cfg.legacyPasswordLoginEnabled
            }
        }
    }

    var autoCacheEnabled by remember { mutableStateOf(settings.autoCacheEnabled) }
    var autoCacheWifiOnly by remember { mutableStateOf(settings.autoCacheWifiOnly) }

    var cacheSizeBytes by remember {
        mutableLongStateOf(com.maifeipin.webmusic.core.cache.MediaCacheManager.getCacheSizeBytes(context))
    }

    val doPocketIdLogin: () -> Unit = {
        onClearExternalError()
        var finalServerUrl = serverUrl.trim()
        if (finalServerUrl.isEmpty()) {
            finalServerUrl = TokenManager.DEFAULT_PUBLIC_URL
            serverUrl = finalServerUrl
        } else if (!finalServerUrl.startsWith("http://") && !finalServerUrl.startsWith("https://")) {
            finalServerUrl = "https://$finalServerUrl"
            serverUrl = finalServerUrl
        }
        val finalIntranetUrl = TokenManager.normalizeIntranetUrl(intranetUrl)
        intranetUrl = finalIntranetUrl

        if (!PkceHelper.isAllowedPublicHttpsOrigin(finalServerUrl)) {
            statusText = "服务器地址必须使用 HTTPS（如 https://music.maifeipin.com）"
        } else if (useIntranet && !PkceHelper.isTrustedIntranetUrl(finalIntranetUrl)) {
            statusText = "内网直连仅允许 HTTPS 或 Tailscale (100.64.0.0/10) 地址，禁止普通局域网明文 HTTP"
        } else {
            scope.launch {
                isLoggingIn = true
                statusText = "正在拉起 Pocket ID (Passkey)..."
                tokenManager.serverUrl = finalServerUrl
                if (PkceHelper.isTrustedIntranetUrl(finalIntranetUrl)) {
                    tokenManager.intranetUrl = finalIntranetUrl
                }
                tokenManager.useIntranet = useIntranet

                val res = PocketIdOidcManager.startLogin(context, tokenManager, finalServerUrl)
                isLoggingIn = false
                res.fold(
                    onSuccess = {
                        statusText = "请在浏览器中完成 Passkey 验证，完成后将自动返回应用"
                    },
                    onFailure = { e ->
                        if (e is android.content.ActivityNotFoundException) {
                            showQrLogin = true
                            statusText = "当前设备无浏览器，已自动切换为扫码登录"
                        } else {
                            statusText = "拉起 Pocket ID 失败: ${e.message ?: "请检查网络或服务器地址"}"
                        }
                    }
                )
            }
        }
    }

    val doServerLogout: (Boolean) -> Unit = { forceLocal ->
        scope.launch {
            isLoggingOut = true
            logoutFailedNeedsForce = false
            var canClearLocal = forceLocal
            if (!forceLocal) {
                try {
                    val api = WebMusicNetwork.createApi(tokenManager)
                    val resp = withContext(Dispatchers.IO) { api.logout() }
                    if (resp.isSuccessful || resp.code() == 401) {
                        canClearLocal = true
                    } else {
                        statusText = "服务端退出失败 (HTTP ${resp.code()})，会话可能仍有效，请重试"
                        logoutFailedNeedsForce = true
                    }
                } catch (e: Exception) {
                    statusText = "无法连接服务端吊销会话（${e.message ?: "网络异常"}），可重试或强制清除本机"
                    logoutFailedNeedsForce = true
                }
            }
            isLoggingOut = false
            if (canClearLocal) {
                onLogout()
                isLoggedIn = false
                statusText = if (forceLocal) "已清除本机登录态（若需吊销服务端会话请在 Pocket ID 注销）" else "已安全退出登录"
            }
        }
    }

    val doLogin: () -> Unit = {
        val trimmedUser = username.trim()
        val trimmedPass = password.trim()
        var finalServerUrl = serverUrl.trim()

        if (trimmedUser.isEmpty() || trimmedPass.isEmpty()) {
            statusText = "请输入账号和密码"
        } else {
            if (finalServerUrl.isEmpty()) {
                finalServerUrl = TokenManager.DEFAULT_PUBLIC_URL
                serverUrl = finalServerUrl
            } else if (!finalServerUrl.startsWith("http://") && !finalServerUrl.startsWith("https://")) {
                finalServerUrl = "https://$finalServerUrl"
                serverUrl = finalServerUrl
            }
            val finalIntranetUrl = TokenManager.normalizeIntranetUrl(intranetUrl)
            intranetUrl = finalIntranetUrl

            scope.launch {
                isLoggingIn = true
                statusText = if (useIntranet) "正在通过内网直连登录..." else "正在连接登录..."
                try {
                    tokenManager.serverUrl = finalServerUrl
                    tokenManager.intranetUrl = finalIntranetUrl
                    tokenManager.useIntranet = useIntranet
                    val api = WebMusicNetwork.createApi(tokenManager)
                    val res = withContext(Dispatchers.IO) {
                        api.login(LoginRequest(trimmedUser, trimmedPass))
                    }
                    tokenManager.token = res.token
                    tokenManager.tokenExpiresAtEpochSec = res.expiresAtEpochSec ?: 0L
                    tokenManager.username = res.username?.ifBlank { trimmedUser } ?: trimmedUser
                    isLoggedIn = true
                    statusText = "登录成功！"
                    delay(350)
                    onLoginSuccess()
                } catch (e: Exception) {
                    statusText = "登录失败: ${e.message ?: "网络异常"}"
                } finally {
                    isLoggingIn = false
                }
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = if (!isLoggedIn && showQrLogin) 760.dp else 540.dp)
                .padding(horizontal = 20.dp, vertical = 24.dp)
                .wrapContentHeight(),
            shape = RoundedCornerShape(22.dp),
            color = DarkSurface,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (isLoggedIn) {
                    // ========================= 已登录视图 =========================
                    // 1. 顶部 Header
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(GreenPrimary.copy(alpha = 0.15f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AccountCircle,
                                    contentDescription = null,
                                    tint = GreenPrimary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = "账号与全局设置",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 17.sp
                                )
                                Text(
                                    text = "管理连接与本地偏好",
                                    color = Color.Gray,
                                    fontSize = 11.sp
                                )
                            }
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "关闭",
                                tint = Color.Gray
                            )
                        }
                    }

                    HorizontalDivider(color = Color(0xFF2E2E2E))

                    // 2.1 账号身份卡片
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = DarkBackground,
                        border = BorderStroke(1.dp, Color(0xFF2E2E2E))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(GreenPrimary.copy(alpha = 0.2f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Person,
                                        contentDescription = null,
                                        tint = GreenPrimary,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = tokenManager.username ?: "已登录用户",
                                        color = Color.White,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 15.sp
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        val linkDotColor = when (resolvedRoute.activeKind) {
                                            ActiveRouteKind.LAN_DIRECT -> GreenPrimary
                                            ActiveRouteKind.TAILSCALE -> Color(0xFFBA68C8)
                                            ActiveRouteKind.PUBLIC_HTTPS -> Color(0xFF64B5F6)
                                        }
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(linkDotColor)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = resolvedRoute.activeKind.shortLabel +
                                                (resolvedRoute.latencyMs?.let { " ${it}ms" } ?: ""),
                                            color = linkDotColor,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = resolvedRoute.activeBaseUrl
                                                .removePrefix("https://")
                                                .removePrefix("http://"),
                                            color = Color.Gray,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                            OutlinedButton(
                                onClick = { doServerLogout(false) },
                                enabled = !isLoggingOut,
                                shape = RoundedCornerShape(8.dp),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = Color(0xFFFF5252)
                                ),
                                border = BorderStroke(1.dp, Color(0xFFFF5252).copy(alpha = 0.5f)),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(if (isLoggingOut) "退出中..." else "退出", fontSize = 12.sp)
                            }
                        }
                    }

                    if (logoutFailedNeedsForce) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = Color(0xFF2B1616),
                            border = BorderStroke(1.dp, Color(0xFF6B2B2B))
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = statusText,
                                    color = Color(0xFFFF8A80),
                                    fontSize = 12.sp
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = { doServerLogout(false) }) {
                                        Text("重试退出", color = GreenPrimary, fontSize = 12.sp)
                                    }
                                    TextButton(onClick = { doServerLogout(true) }) {
                                        Text("强制清除本机", color = Color(0xFFFF5252), fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }

                    // 2.15 智能网络选路与内网直连设置卡片（局域网 HTTPS 分流 → Tailscale → 公网 HTTPS，保留显式切换便于公网对照测试）
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = DarkBackground,
                        border = BorderStroke(
                            1.dp,
                            if (resolvedRoute.activeKind != ActiveRouteKind.PUBLIC_HTTPS) GreenPrimary.copy(alpha = 0.5f) else Color(0xFF2E2E2E)
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            imageVector = Icons.Default.Speed,
                                            contentDescription = null,
                                            tint = GreenPrimary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = "网络连接与内网直连",
                                            color = Color.White,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(2.dp))
                                    val activeColor = when (resolvedRoute.activeKind) {
                                        ActiveRouteKind.LAN_DIRECT -> GreenPrimary
                                        ActiveRouteKind.TAILSCALE -> Color(0xFFBA68C8)
                                        ActiveRouteKind.PUBLIC_HTTPS -> Color(0xFF64B5F6)
                                    }
                                    Text(
                                        text = "当前：${resolvedRoute.formatDiagnosticSummary()}${if (resolvedRoute.isProbing) " · 检测中..." else ""}",
                                        color = activeColor,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            val r = SmartNetworkRouter.probeNow(context)
                                            Toast.makeText(
                                                context,
                                                "检测完成：${r.formatDiagnosticSummary()}",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    },
                                    enabled = !resolvedRoute.isProbing,
                                    shape = RoundedCornerShape(8.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = GreenPrimary),
                                    border = BorderStroke(1.dp, GreenPrimary.copy(alpha = 0.5f)),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text(if (resolvedRoute.isProbing) "检测中" else "测试连接", fontSize = 11.sp)
                                }
                            }

                            // 四档选路模式切换（支持随时切回强制公网 HTTPS 方便域名公网测试）
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(NetworkRouteMode.values().toList()) { modeOption ->
                                    val selected = routeMode == modeOption
                                    FilterChip(
                                        selected = selected,
                                        onClick = {
                                            routeMode = modeOption
                                            tokenManager.routeMode = modeOption
                                            useIntranet = tokenManager.useIntranet
                                            SmartNetworkRouter.onConfigChanged(context)
                                            Toast.makeText(
                                                context,
                                                "连接模式已切换：${modeOption.label}",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        },
                                        label = {
                                            Text(
                                                text = modeOption.shortLabel,
                                                fontSize = 11.sp,
                                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                                            )
                                        }
                                    )
                                }
                            }

                            // 局域网直连地址（私有 IP 走同域名 TLS 443 分流，或独立内网 HTTPS 域名；禁止明文 HTTP）
                            OutlinedTextField(
                                value = lanAddress,
                                onValueChange = { lanAddress = it },
                                label = { Text("局域网直连 IP / HTTPS 地址") },
                                placeholder = {
                                    Text(
                                        TokenManager.DEFAULT_LAN_ADDRESS,
                                        color = Color(0xFF666666),
                                        fontSize = 13.sp
                                    )
                                },
                                trailingIcon = {
                                    if (lanAddress.trim().trimEnd('/') != TokenManager.DEFAULT_LAN_ADDRESS) {
                                        TextButton(
                                            onClick = {
                                                lanAddress = TokenManager.DEFAULT_LAN_ADDRESS
                                                tokenManager.lanAddress = TokenManager.DEFAULT_LAN_ADDRESS
                                                SmartNetworkRouter.onConfigChanged(context)
                                            },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                        ) {
                                            Text("恢复默认", color = GreenPrimary, fontSize = 11.sp)
                                        }
                                    }
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(10.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = GreenPrimary,
                                    unfocusedBorderColor = Color(0xFF2E2E2E),
                                    focusedContainerColor = Color(0xFF1E1E1E),
                                    unfocusedContainerColor = Color(0xFF161616),
                                    focusedTextColor = Color.White,
                                    unfocusedTextColor = Color.White,
                                    cursorColor = GreenPrimary,
                                    focusedLabelColor = GreenPrimary,
                                    unfocusedLabelColor = Color(0xFF888888)
                                ),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Uri,
                                    imeAction = ImeAction.Done
                                ),
                                keyboardActions = KeyboardActions(
                                    onDone = {
                                        val cleaned = lanAddress.trim().trimEnd('/')
                                        if (cleaned.isNotEmpty() && SmartNetworkSelector.parseLanTarget(cleaned, tokenManager.serverUrl) == null) {
                                            Toast.makeText(
                                                context,
                                                "局域网直连仅允许私有 IP（如 10.67.89.105，走同证书 HTTPS）或内网 HTTPS 域名，禁止明文 HTTP",
                                                Toast.LENGTH_LONG
                                            ).show()
                                            lanAddress = tokenManager.lanAddress
                                        } else {
                                            lanAddress = cleaned
                                            tokenManager.lanAddress = cleaned
                                            SmartNetworkRouter.onConfigChanged(context)
                                            Toast.makeText(context, "局域网直连地址已保存，正在探测...", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )

                            OutlinedTextField(
                                value = intranetUrl,
                                onValueChange = { intranetUrl = it },
                                label = { Text("Tailscale 直连地址") },
                                placeholder = {
                                    Text(
                                        TokenManager.DEFAULT_INTRANET_URL,
                                        color = Color(0xFF666666),
                                        fontSize = 13.sp
                                    )
                                },
                                trailingIcon = {
                                    if (intranetUrl.trim().trimEnd('/') != TokenManager.DEFAULT_INTRANET_URL) {
                                        TextButton(
                                            onClick = {
                                                intranetUrl = TokenManager.DEFAULT_INTRANET_URL
                                                tokenManager.intranetUrl = TokenManager.DEFAULT_INTRANET_URL
                                                SmartNetworkRouter.onConfigChanged(context)
                                            },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                        ) {
                                            Text("恢复默认", color = GreenPrimary, fontSize = 11.sp)
                                        }
                                    }
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(10.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = GreenPrimary,
                                    unfocusedBorderColor = Color(0xFF2E2E2E),
                                    focusedContainerColor = Color(0xFF1E1E1E),
                                    unfocusedContainerColor = Color(0xFF161616),
                                    focusedTextColor = Color.White,
                                    unfocusedTextColor = Color.White,
                                    cursorColor = GreenPrimary,
                                    focusedLabelColor = GreenPrimary,
                                    unfocusedLabelColor = Color(0xFF888888)
                                ),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Uri,
                                    imeAction = ImeAction.Done
                                ),
                                keyboardActions = KeyboardActions(
                                    onDone = {
                                        val normalized = TokenManager.normalizeIntranetUrl(intranetUrl)
                                        if (!PkceHelper.isTrustedIntranetUrl(normalized)) {
                                            Toast.makeText(
                                                context,
                                                "Tailscale 仅允许 HTTPS 或 100.64.0.0/10 地址，未保存不安全的明文地址",
                                                Toast.LENGTH_LONG
                                            ).show()
                                            intranetUrl = tokenManager.intranetUrl
                                        } else {
                                            intranetUrl = normalized
                                            tokenManager.intranetUrl = normalized
                                            SmartNetworkRouter.onConfigChanged(context)
                                            Toast.makeText(context, "Tailscale 地址已保存，正在探测...", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )

                            if (resolvedRoute.probeDetails.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    resolvedRoute.probeDetails.forEach { p ->
                                        Text(
                                            text = "${if (p.reachable) "●" else "○"} ${p.kind.shortLabel} (${p.targetDisplay}): ${p.detail}",
                                            color = if (p.reachable) GreenPrimary.copy(alpha = 0.85f) else Color.Gray,
                                            fontSize = 10.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 2.2 全局离线与缓存设置卡片
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = DarkBackground,
                        border = BorderStroke(1.dp, Color(0xFF2E2E2E))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.CloudDownload,
                                    contentDescription = null,
                                    tint = GreenPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "全局自动离线",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "播放即自动离线",
                                        color = Color.White,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = if (autoCacheEnabled) "播过的音频自动存到本地，下次免流秒播"
                                               else "已关闭：播放不向本地存储写入歌曲",
                                        color = Color.Gray,
                                        fontSize = 11.sp
                                    )
                                }
                                Switch(
                                    checked = autoCacheEnabled,
                                    onCheckedChange = {
                                        autoCacheEnabled = it
                                        settings.autoCacheEnabled = it
                                    },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = Color.Black,
                                        checkedTrackColor = GreenPrimary
                                    )
                                )
                            }

                            if (autoCacheEnabled) {
                                HorizontalDivider(color = Color(0xFF262626))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "仅在 Wi-Fi 下自动离线",
                                            color = Color.White,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Text(
                                            text = "移动蜂窝网络下不自动下载缓存音频",
                                            color = Color.Gray,
                                            fontSize = 11.sp
                                        )
                                    }
                                    Switch(
                                        checked = autoCacheWifiOnly,
                                        onCheckedChange = {
                                            autoCacheWifiOnly = it
                                            settings.autoCacheWifiOnly = it
                                        },
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color.Black,
                                            checkedTrackColor = GreenPrimary
                                        )
                                    )
                                }
                            }

                            Text(
                                text = "💡 仅对音频生效；MV 视频绝不自动落盘，避免撑满手机存储空间。",
                                color = Color(0xFF81C784),
                                fontSize = 11.sp
                            )
                        }
                    }

                    // 2.3 存储分片与临时缓存
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = DarkBackground,
                        border = BorderStroke(1.dp, Color(0xFF2E2E2E))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Storage,
                                    contentDescription = null,
                                    tint = Color.Gray,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    Text(
                                        text = "播放器临时分片缓存",
                                        color = Color.White,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = "临时占用: ${"%.1f".format(cacheSizeBytes / (1024f * 1024f))} MB (LRU自动滚动)",
                                        color = Color.Gray,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                            OutlinedButton(
                                enabled = !isClearingCache,
                                onClick = {
                                    scope.launch {
                                        isClearingCache = true
                                        onStopPlaybackForCacheClear()
                                        withContext(Dispatchers.IO) {
                                            com.maifeipin.webmusic.core.cache.MediaCacheManager.clearAllCache(context)
                                        }
                                        cacheSizeBytes = withContext(Dispatchers.IO) {
                                            com.maifeipin.webmusic.core.cache.MediaCacheManager.getCacheSizeBytes(context)
                                        }
                                        statusText = "已停止播放并清空临时缓存"
                                        isClearingCache = false
                                    }
                                },
                                shape = RoundedCornerShape(8.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFF5252)),
                                border = BorderStroke(1.dp, Color(0xFFFF5252).copy(alpha = 0.5f)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                if (isClearingCache) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(14.dp),
                                        color = Color(0xFFFF5252),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    Text("清空缓存", fontSize = 12.sp)
                                }
                            }
                        }
                    }

                    // 2.4 版本信息与更新检查
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = DarkBackground,
                        border = BorderStroke(1.dp, Color(0xFF2E2E2E))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Info,
                                    contentDescription = null,
                                    tint = Color.Gray,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    Text(
                                        text = if (AppUpdateManager.isTvFlavor) "WebMusic TV" else "WebMusic for Android",
                                        color = Color.White,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = "版本 v${AppUpdateManager.currentVersionName} (${AppUpdateManager.currentVersionCode}) · ${AppUpdateManager.flavorLabel}",
                                        color = Color.Gray,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                            Button(
                                onClick = onCheckUpdate,
                                shape = RoundedCornerShape(8.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = GreenPrimary.copy(alpha = 0.15f),
                                    contentColor = GreenPrimary
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("检查更新", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    if (statusText.isNotEmpty()) {
                        Text(
                            text = statusText,
                            color = GreenPrimary,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        )
                    }

                    // 完成关闭按钮
                    Button(
                        onClick = onDismiss,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = GreenPrimary,
                            contentColor = Color.Black
                        )
                    ) {
                        Text("完成", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    }

                } else {
                    // ========================= 未登录界面 (美学重构与合理布局) =========================
                    // 顶部关闭按钮（右上角）
                    Box(modifier = Modifier.fillMaxWidth()) {
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .size(32.dp)
                                .background(Color.White.copy(alpha = 0.08f), CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "关闭",
                                tint = Color(0xFFB0B0B0),
                                modifier = Modifier.size(18.dp)
                            )
                        }

                        // 居中品牌区域
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp, bottom = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(
                                        Brush.linearGradient(
                                            colors = listOf(GreenPrimary, Color(0xFF0F7A36))
                                        )
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MusicNote,
                                    contentDescription = null,
                                    tint = Color.Black,
                                    modifier = Modifier.size(32.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = if (AppUpdateManager.isTvFlavor) "WebMusic TV" else "WebMusic",
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 20.sp,
                                letterSpacing = 0.5.sp
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = if (showQrLogin) "手机扫码复核 Pocket ID (Passkey)，安全快速登录电视" else "连接私有流媒体服务，同步歌单与喜好",
                                color = Color(0xFF9E9E9E),
                                fontSize = 12.sp
                            )
                        }
                    }

                    // TV 扫码 / 登录码快捷登录 或 Pocket ID (Passkey) 浏览器登录
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (showQrLogin) {
                            TvQrLoginSection(
                                serverUrl = serverUrl,
                                onApproved = { token, approvedUsername, expiresAtEpochSec ->
                                    val normalizedServer = TokenManager.normalizePublicUrl(serverUrl)
                                    val normalizedIntranet = TokenManager.normalizeIntranetUrl(intranetUrl)
                                    tokenManager.serverUrl = normalizedServer
                                    if (PkceHelper.isTrustedIntranetUrl(normalizedIntranet)) {
                                        tokenManager.intranetUrl = normalizedIntranet
                                    }
                                    tokenManager.useIntranet = useIntranet
                                    tokenManager.token = token
                                    tokenManager.username = approvedUsername
                                    tokenManager.tokenExpiresAtEpochSec = expiresAtEpochSec
                                    isLoggedIn = true
                                    statusText = "扫码授权成功！"
                                    onLoginSuccess()
                                },
                                onStatusMessage = { msg -> statusText = msg }
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(
                                    onClick = { showServerAdvanced = !showServerAdvanced },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = if (showServerAdvanced) "收起服务器与内网配置" else "服务器与内网配置",
                                        color = Color(0xFF9E9E9E),
                                        fontSize = 12.sp
                                    )
                                }
                                if (!defaultQrMode) {
                                    TextButton(
                                        onClick = { showQrLogin = false },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = "切换为本机 Pocket ID 登录",
                                            color = GreenPrimary,
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                            }
                        } else {
                            Button(
                                onClick = { doPocketIdLogin() },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = GreenPrimary,
                                    contentColor = Color.Black
                                ),
                                enabled = !isLoggingIn && !isCompletingOidcLogin
                            ) {
                                if (isLoggingIn || isCompletingOidcLogin) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        color = Color.Black,
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        if (isCompletingOidcLogin) "正在完成登录..." else "正在连接 Pocket ID...",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.Key,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("使用 Pocket ID (Passkey) 登录", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                }
                            }

                            OutlinedButton(
                                onClick = { showQrLogin = true },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(42.dp),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                                border = BorderStroke(1.dp, Color(0xFF333333))
                            ) {
                                Icon(
                                    imageVector = Icons.Default.QrCode2,
                                    contentDescription = null,
                                    tint = GreenPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("手机扫码 / 登录码登录（TV 或无浏览器设备）", fontSize = 13.sp)
                            }
                        }

                        // 仅当服务端显式开启旧版密码登录（开发调试模式）时展示账号密码表单
                        if (!showQrLogin && legacyPasswordAllowed) {
                            OutlinedTextField(
                                value = username,
                                onValueChange = {
                                    username = it
                                    if (statusText.isNotEmpty()) statusText = ""
                                },
                                label = { Text("账号") },
                                placeholder = { Text("请输入用户名", color = Color(0xFF666666), fontSize = 14.sp) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Person,
                                        contentDescription = null,
                                        tint = if (username.isNotEmpty()) GreenPrimary else Color(0xFF888888),
                                        modifier = Modifier.size(20.dp)
                                    )
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = GreenPrimary,
                                    unfocusedBorderColor = Color(0xFF2E2E2E),
                                    focusedContainerColor = Color(0xFF1E1E1E),
                                    unfocusedContainerColor = Color(0xFF161616),
                                    focusedTextColor = Color.White,
                                    unfocusedTextColor = Color.White,
                                    cursorColor = GreenPrimary,
                                    focusedLabelColor = GreenPrimary,
                                    unfocusedLabelColor = Color(0xFF888888)
                                ),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Text,
                                    imeAction = ImeAction.Next
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .autofill(
                                        autofillTypes = listOf(AutofillType.Username),
                                        onFill = {
                                            username = it
                                            if (statusText.isNotEmpty()) statusText = ""
                                        }
                                    )
                            )

                            OutlinedTextField(
                                value = password,
                                onValueChange = {
                                    password = it
                                    if (statusText.isNotEmpty()) statusText = ""
                                },
                                label = { Text("密码") },
                                placeholder = { Text("请输入登录密码", color = Color(0xFF666666), fontSize = 14.sp) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Lock,
                                        contentDescription = null,
                                        tint = if (password.isNotEmpty()) GreenPrimary else Color(0xFF888888),
                                        modifier = Modifier.size(20.dp)
                                    )
                                },
                                trailingIcon = {
                                    IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                        Icon(
                                            imageVector = if (passwordVisible) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                                            contentDescription = if (passwordVisible) "隐藏密码" else "显示密码",
                                            tint = if (passwordVisible) GreenPrimary else Color(0xFF888888),
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = GreenPrimary,
                                    unfocusedBorderColor = Color(0xFF2E2E2E),
                                    focusedContainerColor = Color(0xFF1E1E1E),
                                    unfocusedContainerColor = Color(0xFF161616),
                                    focusedTextColor = Color.White,
                                    unfocusedTextColor = Color.White,
                                    cursorColor = GreenPrimary,
                                    focusedLabelColor = GreenPrimary,
                                    unfocusedLabelColor = Color(0xFF888888)
                                ),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Password,
                                    imeAction = ImeAction.Done
                                ),
                                keyboardActions = KeyboardActions(
                                    onDone = { doLogin() }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .autofill(
                                        autofillTypes = listOf(AutofillType.Password),
                                        onFill = {
                                            password = it
                                            if (statusText.isNotEmpty()) statusText = ""
                                        }
                                    )
                            )

                            OutlinedButton(
                                onClick = { doLogin() },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                enabled = !isLoggingIn
                            ) {
                                Text("使用密码登录（调试模式）", fontSize = 13.sp)
                            }
                        }

                        // 3. 服务器地址（Pocket ID 登录与扫码授权均走此公网 HTTPS 地址）
                        if (showServerAdvanced) {
                        OutlinedTextField(
                            value = serverUrl,
                            onValueChange = {
                                serverUrl = it
                                if (statusText.isNotEmpty()) statusText = ""
                            },
                            label = { Text("服务器地址 (HTTPS)") },
                            placeholder = { Text("https://music.maifeipin.com", color = Color(0xFF666666), fontSize = 14.sp) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Dns,
                                    contentDescription = null,
                                    tint = if (serverUrl != "https://music.maifeipin.com") GreenPrimary else Color(0xFF888888),
                                    modifier = Modifier.size(20.dp)
                                )
                            },
                            trailingIcon = {
                                if (serverUrl.trim() != "https://music.maifeipin.com") {
                                    TextButton(
                                        onClick = { serverUrl = "https://music.maifeipin.com" },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                    ) {
                                        Text("恢复默认", color = GreenPrimary, fontSize = 11.sp)
                                    }
                                }
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = GreenPrimary,
                                unfocusedBorderColor = Color(0xFF2E2E2E),
                                focusedContainerColor = Color(0xFF1E1E1E),
                                unfocusedContainerColor = Color(0xFF161616),
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White,
                                cursorColor = GreenPrimary,
                                focusedLabelColor = GreenPrimary,
                                unfocusedLabelColor = Color(0xFF888888)
                            ),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Done
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = { doPocketIdLogin() }
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )

                        // 3.5 登录前即可选择内网直连开关
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "内网直连模式（Tailscale / 局域网）",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "登录走公网 HTTPS，曲库与无损播放直连内网后端端口",
                                    color = Color.Gray,
                                    fontSize = 11.sp
                                )
                            }
                            Switch(
                                checked = useIntranet,
                                onCheckedChange = { useIntranet = it },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.Black,
                                    checkedTrackColor = GreenPrimary
                                )
                            )
                        }

                        if (useIntranet) {
                            OutlinedTextField(
                                value = intranetUrl,
                                onValueChange = {
                                    intranetUrl = it
                                    if (statusText.isNotEmpty()) statusText = ""
                                },
                                label = { Text("内网直连地址") },
                                placeholder = {
                                    Text(
                                        TokenManager.DEFAULT_INTRANET_URL,
                                        color = Color(0xFF666666),
                                        fontSize = 14.sp
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Speed,
                                        contentDescription = null,
                                        tint = GreenPrimary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                },
                                trailingIcon = {
                                    if (intranetUrl.trim().trimEnd('/') != TokenManager.DEFAULT_INTRANET_URL) {
                                        TextButton(
                                            onClick = { intranetUrl = TokenManager.DEFAULT_INTRANET_URL },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                        ) {
                                            Text("恢复默认", color = GreenPrimary, fontSize = 11.sp)
                                        }
                                    }
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = GreenPrimary,
                                    unfocusedBorderColor = Color(0xFF2E2E2E),
                                    focusedContainerColor = Color(0xFF1E1E1E),
                                    unfocusedContainerColor = Color(0xFF161616),
                                    focusedTextColor = Color.White,
                                    unfocusedTextColor = Color.White,
                                    cursorColor = GreenPrimary,
                                    focusedLabelColor = GreenPrimary,
                                    unfocusedLabelColor = Color(0xFF888888)
                                ),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Uri,
                                    imeAction = ImeAction.Done
                                ),
                                keyboardActions = KeyboardActions(
                                    onDone = { doPocketIdLogin() }
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        }
                    }

                    // 状态与错误提示横幅
                    if (statusText.isNotEmpty()) {
                        val isError = statusText.contains("失败") || statusText.contains("错误") || statusText.contains("取消") || statusText.contains("超时") || statusText.contains("不匹配") || statusText.contains("无权")
                        val bannerBg = if (isError) Color(0xFF2B1616) else Color(0xFF132A1A)
                        val bannerBorder = if (isError) Color(0xFF6B2B2B) else Color(0xFF1E6030)
                        val bannerContentColor = if (isError) Color(0xFFFF6B6B) else GreenPrimary
                        val bannerIcon = if (isError) Icons.Default.ErrorOutline else Icons.Default.CheckCircleOutline

                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = bannerBg,
                            border = BorderStroke(1.dp, bannerBorder)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = bannerIcon,
                                    contentDescription = null,
                                    tint = bannerContentColor,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = statusText,
                                    color = bannerContentColor,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }

                    // 操作按钮区
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        TextButton(
                            onClick = onDismiss,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "暂不登录，使用离线模式",
                                color = Color(0xFF9E9E9E),
                                fontSize = 12.sp
                            )
                        }
                    }

                    // 底部优雅居中信息与检查更新
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "WebMusic v${AppUpdateManager.currentVersionName} (${AppUpdateManager.currentVersionCode}) · ${AppUpdateManager.flavorLabel}",
                            color = Color(0xFF666666),
                            fontSize = 11.sp
                        )
                        Text(
                            text = "  ·  ",
                            color = Color(0xFF444444),
                            fontSize = 11.sp
                        )
                        Text(
                            text = "检查更新",
                            color = GreenPrimary.copy(alpha = 0.85f),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.clickable { onCheckUpdate() }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.autofill(
    autofillTypes: List<AutofillType>,
    onFill: (String) -> Unit
): Modifier = composed {
    val autofill = LocalAutofill.current
    val autofillNode = remember(autofillTypes) {
        AutofillNode(onFill = onFill, autofillTypes = autofillTypes)
    }
    LocalAutofillTree.current += autofillNode
    this
        .onGloballyPositioned { coordinates ->
            autofillNode.boundingBox = coordinates.boundsInWindow()
        }
        .onFocusChanged { focusState ->
            autofill?.run {
                if (focusState.isFocused) {
                    requestAutofillForNode(autofillNode)
                } else {
                    cancelAutofillForNode(autofillNode)
                }
            }
        }
}

@Composable
internal fun SongQualityBadge(song: MediaFileDto) {
    val badge = song.shortQualityBadge() ?: return
    val lossless = song.isLosslessQuality()
    Surface(
        color = if (lossless) GreenPrimary.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.08f),
        shape = RoundedCornerShape(4.dp),
        border = BorderStroke(
            0.5.dp,
            if (lossless) GreenPrimary.copy(alpha = 0.45f) else Color.Gray.copy(alpha = 0.35f)
        )
    ) {
        Text(
            text = badge,
            color = if (lossless) GreenPrimary else Color.LightGray,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
        )
    }
}
