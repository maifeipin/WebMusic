package com.maifeipin.webmusic.ui

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import android.os.Build
import android.os.Bundle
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
import com.maifeipin.webmusic.core.player.PlaybackMode
import com.maifeipin.webmusic.core.player.PlaybackTimeline
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoProgressStore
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

class MainActivity : ComponentActivity() {

    private lateinit var tokenManager: TokenManager
    private lateinit var oidcAuthViewModel: OidcAuthViewModel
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

    // 播放队列注入任务（快速连续点击时只保留最后一次）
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
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        tokenManager = TokenManager(this)
        oidcAuthViewModel = ViewModelProvider(this)[OidcAuthViewModel::class.java]
        captureOidcRedirectIntent(intent)
        updateController = UpdateController(this, tokenManager, lifecycleScope) {
            PlaybackService.saveForUpdate()
        }

        initMediaController()

        setContent {
            WebMusicTheme {
                MainAppScreen(
                    tokenManager = tokenManager,
                    updateController = updateController,
                    oidcCallbackState = oidcAuthViewModel.uiState.value,
                    onOidcCallbackReset = { oidcAuthViewModel.resetState() },
                    isPlaying = isPlayingState.value,
                    currentMediaItem = currentMediaItemState.value,
                    progressState = progressState,
                    durationMsState = durationMsState,
                    currentPosMsState = currentPositionMsState,
                    seekEnabledState = seekEnabledState,
                    playbackMode = playbackModeState.value,
                    lyrics = lyricsState.value,
                    queueItems = queueItemsState.value,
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
                        mediaController?.let { c ->
                            if (index in 0 until c.mediaItemCount) {
                                c.removeMediaItem(index)
                                syncQueueItems(c)
                            }
                        }
                    },
                    onClearSession = { clearPlaybackSession() },
                    onPlaySongFromList = { songList, index ->
                        playQueue(songList, index)
                    },
                    onLyricsUpdated = { mediaId, content ->
                        // 歌词在管理面板里被改写后：立刻刷新当前播放器展示，并同步离线库副本
                        if (currentMediaItemState.value?.mediaId?.toIntOrNull() == mediaId) {
                            lyricsState.value = LyricsParser.parse(content)
                        }
                        lifecycleScope.launch(Dispatchers.IO) {
                            runCatching {
                                LocalSongDatabase.getInstance(this@MainActivity).updateLyrics(
                                    LocalSongDatabase.computeServerHash(tokenManager.serverUrl),
                                    LocalSongDatabase.computeUserHash(tokenManager.username),
                                    mediaId,
                                    content
                                )
                            }
                        }
                    },
                    onSelectFolderToImport = { callback ->
                        onTreeUriSelected = callback
                        openDocumentTreeLauncher.launch(null)
                    },
                    onSelectFilesToImport = { callback ->
                        onMultipleDocumentsSelected = callback
                        openMultipleDocumentsLauncher.launch(arrayOf("audio/*", "video/*", "*/*"))
                    }
                )
            }
        }

        startProgressTracker()

        // 启动即静默检查一次更新（失败不打扰用户，登录前也能工作）
        updateController.autoCheckOnce()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureOidcRedirectIntent(intent)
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
                    syncQueueItems(controller)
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
                    syncQueueItems(controller)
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
     * 将整个播放队列交付底层 ExoPlayer 统一管理
     * 解决 Activity 销毁断连、锁屏切歌无感知问题
     * 注入无碰撞 SHA-256 隔离缓存键 (ServerUrl + Username + MediaId + FileHash/SizeBytes)
     *
     * 本地优先：播放队列在入队前先批量查本地离线库，命中且文件仍存在时直接用 file:// 播放，
     * 绕开服务端首包偶发的 SMB 冷读超时（实测单次 5~6 秒，叠加播放器退避会放大到十几秒）。
     */
    private fun playQueue(songList: List<MediaFileDto>, startIndex: Int) {
        PlaybackService.detachVideoPlayer()
        val controller = mediaController ?: return
        if (songList.isEmpty()) return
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
        val storageServerUrl = tokenManager.serverUrl
        val activeServerUrl = tokenManager.activeServerUrl
        val username = tokenManager.username

        // 快速连续点不同歌单时，只保留最后一次队列注入
        playQueueJob?.cancel()
        playQueueJob = lifecycleScope.launch {
            val localPaths = withContext(Dispatchers.IO) {
                runCatching {
                    LocalSongDatabase.getInstance(this@MainActivity).getLocalPathsWithImports(
                        LocalSongDatabase.computeServerHash(storageServerUrl),
                        LocalSongDatabase.computeUserHash(username),
                        audioList.map { it.id }
                    )
                }.getOrDefault(emptyMap())
            }
            // 库里有记录但文件已被清理或不可达时回退网络流
            val verifiedLocalPaths = withContext(Dispatchers.IO) {
                if (localPaths.isEmpty()) {
                    emptyMap<Int, String>()
                } else {
                    localPaths.filterValues { path ->
                        if (path.startsWith("content://")) {
                            runCatching {
                                contentResolver.openInputStream(Uri.parse(path))?.use { true } ?: false
                            }.getOrDefault(false)
                        } else {
                            runCatching { File(path).exists() }.getOrDefault(false)
                        }
                    }
                }
            }

            val mediaItems = audioList.map { song ->
                buildQueueMediaItem(activeServerUrl, storageServerUrl, username, song, verifiedLocalPaths[song.id])
            }
            PlaybackTimeline.onQueueBuilt()

            // 注入默认模式：保证首次播放默认享受列表循环
            if (controller.repeatMode == Player.REPEAT_MODE_OFF && !controller.shuffleModeEnabled) {
                controller.repeatMode = Player.REPEAT_MODE_ALL
            }

            controller.setMediaItems(mediaItems, safeStartIndex, 0L)
            controller.prepare()
            controller.play()
            syncQueueItems(controller)
            PlaybackTimeline.onPrepared()
        }
    }

    private fun buildQueueMediaItem(
        activeServerUrl: String,
        storageServerUrl: String,
        username: String?,
        song: MediaFileDto,
        localPath: String?
    ): MediaItem {
        val coverUrl = WebMusicNetwork.buildCoverUrl(activeServerUrl, song.coverArt)
        val metadata = MediaMetadata.Builder()
            .setTitle(song.title ?: "未知曲目 #${song.id}")
            .setArtist(song.artist ?: "未知艺术家")
            .setAlbumTitle(song.album ?: "未知专辑")
            .apply {
                if (!coverUrl.isNullOrBlank()) {
                    setArtworkUri(Uri.parse(coverUrl))
                }
            }
            .build()

        val uri = if (localPath != null) {
            MediaImportFilter.toPlayableUri(localPath)
        } else {
            Uri.parse(WebMusicNetwork.buildStreamUrl(activeServerUrl, song.id))
        }

        return MediaItem.Builder()
            .setUri(uri)
            .setMediaId(song.id.toString())
            .apply {
                if (localPath == null) {
                    val safeCacheKey = WebMusicNetwork.generateSafeCacheKey(storageServerUrl, username, song)
                    setCustomCacheKey(safeCacheKey)
                }
            }
            .setMediaMetadata(metadata)
            .build()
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
                OfflineDownloadManager.getDownloadedSong(this@MainActivity, tokenManager.serverUrl, tokenManager.username, targetMediaId)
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

    private fun syncQueueItems(controller: MediaController?) {
        if (controller == null) {
            queueItemsState.value = emptyList()
            return
        }
        val count = controller.mediaItemCount
        val currentIdx = controller.currentMediaItemIndex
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

    // MV 视频列表与状态
    val mvList = remember { mutableStateListOf<MediaFileDto>() }
    var currentMvPage by remember { mutableIntStateOf(1) }
    var totalMvs by remember { mutableIntStateOf(0) }
    var isMvLoading by remember { mutableStateOf(false) }
    var mvError by remember { mutableStateOf<String?>(null) }
    var mvSearchQuery by remember { mutableStateOf("") }
    var confirmedMvQuery by remember { mutableStateOf("") }
    var isDebouncingMvSearch by remember { mutableStateOf(false) }
    var mvQueryVersion by remember { mutableLongStateOf(0L) }
    var activeMvFetchJob by remember { mutableStateOf<Job?>(null) }

    // MV 可收缩多条件 / 多 Tag 筛选状态（与后端 criteria 协议对接）
    val builtInMvCategories = remember { listOf("PT剧集", "影视", "PT电影", "儿童动画", "MV") }
    var customMvTags by remember(tokenManager.serverUrl) {
        mutableStateOf(VideoProgressStore.getCustomVideoTags(context, tokenManager.serverUrl))
    }
    var videoToEditTags by remember { mutableStateOf<MediaFileDto?>(null) }
    var mvFilterExpanded by remember { mutableStateOf(false) }
    var mvSelectedCategory by remember { mutableStateOf<String?>(null) }
    var mvSelectedQuality by remember { mutableStateOf<String?>(null) }
    var mvSelectedFormat by remember { mutableStateOf<String?>(null) }
    var mvSortDescending by remember { mutableStateOf(false) }

    fun buildMvCriteria(): List<String>? {
        val list = buildList {
            mvSelectedCategory?.let { add("genre:contains:$it") }
            mvSelectedQuality?.let { add("filename:contains:$it") }
            mvSelectedFormat?.let { add("filename:contains:$it") }
        }
        return list.ifEmpty { null }
    }

    val mvActiveFilterCount = listOfNotNull(mvSelectedCategory, mvSelectedQuality, mvSelectedFormat).size +
        if (mvSortDescending) 1 else 0

    // 当前全屏播放的视频、本地路径与同目录自动选集列表
    var activeVideoSong by remember { mutableStateOf<MediaFileDto?>(null) }
    var activeVideoLocalPath by remember { mutableStateOf<String?>(null) }
    var activeVideoPlaylist by remember { mutableStateOf<List<MediaFileDto>>(emptyList()) }

    fun openVideo(
        song: MediaFileDto,
        candidates: List<MediaFileDto>,
        explicitLocalPath: String? = null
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
        activeVideoPlaylist = VideoEpisodeSorter.buildSameDirectoryPlaylist(song, candidates)
    }

    // 点开任意视频时，按父目录自动拉取该目录全量视频并按自然集号排序（不受分页或搜索关键词限制）
    val activeVideoParentDir = remember(activeVideoSong?.filePath) {
        VideoEpisodeSorter.parentDirectoryOf(activeVideoSong?.filePath)
    }
    val activeVideoRawParentDir = remember(activeVideoSong?.filePath) {
        val raw = activeVideoSong?.filePath?.trim()?.trimEnd('/', '\\')
        val lastSep = raw?.lastIndexOfAny(charArrayOf('/', '\\')) ?: -1
        if (raw != null && lastSep > 0) raw.substring(0, lastSep) else null
    }
    LaunchedEffect(activeVideoParentDir, tokenManager.token, tokenManager.activeServerUrl) {
        val dir = activeVideoParentDir ?: return@LaunchedEffect
        val searchDir = activeVideoRawParentDir ?: dir
        if (tokenManager.token.isNullOrBlank()) return@LaunchedEffect
        try {
            val api = WebMusicNetwork.createApi(tokenManager)
            val res = withContext(Dispatchers.IO) {
                api.getMediaFiles(page = 1, pageSize = 200, search = searchDir, mediaType = "video")
            }
            val latestCurrent = activeVideoSong
            if (latestCurrent != null && VideoEpisodeSorter.parentDirectoryOf(latestCurrent.filePath).equals(dir, ignoreCase = true)) {
                activeVideoPlaylist = VideoEpisodeSorter.buildSameDirectoryPlaylist(
                    latestCurrent,
                    activeVideoPlaylist + res.files
                )
            }
        } catch (_: Throwable) {
            // 离线或弱网时保留当前候选构建出的同目录列表，不打断播放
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

    // 收藏状态 (乐观更新 + 异步持久化)
    var favoriteSongIds by remember { mutableStateOf<Set<Int>>(emptySet()) }
    val favoriteList = remember { mutableStateListOf<FavoriteItem>() }
    var isFavoritesLoading by remember { mutableStateOf(false) }
    var favoritesError by remember { mutableStateOf<String?>(null) }

    // 自建歌单状态
    val playlists = remember { mutableStateListOf<PlaylistSummaryDto>() }
    var isPlaylistsLoading by remember { mutableStateOf(false) }
    var playlistsError by remember { mutableStateOf<String?>(null) }
    var activePlaylistId by remember { mutableStateOf<Int?>(null) }
    var showCreatePlaylistDialog by remember { mutableStateOf(false) }
    var newPlaylistNameInput by remember { mutableStateOf("") }
    var playlistPendingDelete by remember { mutableStateOf<PlaylistSummaryDto?>(null) }
    var isDeletingPlaylist by remember { mutableStateOf(false) }

    // 播放历史状态
    val historyList = remember { mutableStateListOf<HistoryItem>() }
    var isHistoryLoading by remember { mutableStateOf(false) }
    var historyError by remember { mutableStateOf<String?>(null) }

    // 目标待添加到歌单的歌曲
    var songToAddToPlaylist by remember { mutableStateOf<MediaFileDto?>(null) }

    fun toggleFavorite(songId: Int) {
        if (tokenManager.token == null) return
        val wasFav = favoriteSongIds.contains(songId)
        favoriteSongIds = if (wasFav) favoriteSongIds - songId else favoriteSongIds + songId
        scope.launch {
            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                withContext(Dispatchers.IO) {
                    api.toggleFavorite(songId)
                }
            } catch (e: Exception) {
                // 失败回滚
                favoriteSongIds = if (wasFav) favoriteSongIds + songId else favoriteSongIds - songId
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

    fun loadFavoritesList() {
        if (tokenManager.token == null) return
        scope.launch {
            isFavoritesLoading = true
            favoritesError = null
            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                val res = withContext(Dispatchers.IO) { api.getFavorites(page = 1, pageSize = 100) }
                favoriteList.clear()
                favoriteList.addAll(res.items)
                favoriteSongIds = res.items.map { it.mediaFileId }.toSet()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                favoritesError = "加载收藏失败：${e.message ?: "请检查网络连接"}"
            } finally {
                isFavoritesLoading = false
            }
        }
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

    fun loadHistoryList() {
        if (tokenManager.token == null) return
        scope.launch {
            isHistoryLoading = true
            historyError = null
            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                val res = withContext(Dispatchers.IO) { api.getHistory(page = 1, pageSize = 100) }
                historyList.clear()
                historyList.addAll(res.items)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                historyError = "加载播放历史失败：${e.message ?: "请检查网络连接"}"
            } finally {
                isHistoryLoading = false
            }
        }
    }

    // 播放满 3 秒自动记录历史
    LaunchedEffect(currentMediaItem?.mediaId, isPlaying) {
        if (isPlaying && currentMediaItem != null && tokenManager.token != null) {
            val songId = currentMediaItem.mediaId.toIntOrNull()
            if (songId != null && songId > 0) {
                delay(3000)
                if (isActive && isPlaying && currentMediaItem.mediaId.toIntOrNull() == songId) {
                    try {
                        val api = WebMusicNetwork.createApi(tokenManager)
                        withContext(Dispatchers.IO) {
                            api.recordHistory(songId)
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

    fun executeMvQuery(page: Int, search: String?, append: Boolean, targetVersion: Long) {
        if (tokenManager.token == null) return
        activeMvFetchJob?.cancel()
        val criteria = buildMvCriteria()
        val sortBy = if (mvSortDescending) "title" else null
        val sortDirection = if (mvSortDescending) "desc" else null
        activeMvFetchJob = scope.launch {
            isMvLoading = true
            mvError = null
            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                val res = withContext(Dispatchers.IO) {
                    api.getMediaFiles(
                        page = page,
                        pageSize = 40,
                        search = search?.ifEmpty { null },
                        mediaType = "video",
                        criteria = criteria,
                        sortBy = sortBy,
                        sortDirection = sortDirection
                    )
                }
                if (isActive && targetVersion == mvQueryVersion) {
                    totalMvs = res.total
                    if (!append) {
                        mvList.clear()
                    }
                    mvList.addAll(res.files)
                    currentMvPage = page
                    confirmedMvQuery = search ?: ""
                    val discoveredTags = res.files
                        .flatMap { VideoProgressStore.parseTags(it.genre) }
                        .filter { it !in builtInMvCategories }
                        .distinct()
                    if (discoveredTags.any { it !in customMvTags }) {
                        customMvTags = VideoProgressStore.rememberCustomVideoTags(
                            context = context,
                            canonicalServerUrl = tokenManager.serverUrl,
                            tags = discoveredTags,
                            builtInCategories = builtInMvCategories.toSet()
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && targetVersion == mvQueryVersion) {
                    mvError = "加载视频失败：${e.message ?: "请检查网络连接"}"
                }
            } finally {
                if (isActive && targetVersion == mvQueryVersion) {
                    isMvLoading = false
                    isDebouncingMvSearch = false
                }
            }
        }
    }

    // 初始化拉取
    LaunchedEffect(tokenManager.token) {
        if (tokenManager.token != null) {
            loadFavoriteIds()
            if (mediaList.isEmpty()) {
                queryVersion++
                executeQuery(1, null, append = false, queryVersion)
            }
            if (mvList.isEmpty()) {
                mvQueryVersion++
                executeMvQuery(1, null, append = false, mvQueryVersion)
            }
        }
    }

    val updatedCoverUrls = remember { mutableStateMapOf<Int, String>() }
    val knownSongDetails = remember { mutableStateMapOf<Int, MediaFileDto>() }
    var offlineSongs by remember { mutableStateOf<List<DownloadedSong>>(emptyList()) }
    val currentSongDto = remember(
        currentMediaItem,
        knownSongDetails.size,
        mediaList.size,
        favoriteList.size,
        historyList.size,
        offlineSongs.size
    ) {
        if (currentMediaItem == null) null
        else {
            val songId = currentMediaItem.mediaId.toIntOrNull() ?: 0
            val rich = if (songId != 0) {
                knownSongDetails[songId]
                    ?: mediaList.firstOrNull { it.id == songId }
                    ?: favoriteList.firstNotNullOfOrNull { it.mediaFile?.takeIf { m -> m.id == songId }?.toMediaFileDto() }
                    ?: historyList.firstNotNullOfOrNull { it.mediaFile?.takeIf { m -> m.id == songId }?.toMediaFileDto() }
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
                    Text("WebMusic", fontWeight = FontWeight.Bold, color = GreenPrimary)
                },
                actions = {
                    IconButton(onClick = { showLoginDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.AccountCircle,
                            contentDescription = "账号设置",
                            tint = if (tokenManager.token != null) GreenPrimary else Color.LightGray
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = DarkBackground)
            )
        },
        bottomBar = {
            if (currentSongDto != null) {
                MiniPlayerBar(
                    currentSong = currentSongDto,
                    coverUrl = currentCoverUrl,
                    isPlaying = isPlaying,
                    progressProvider = { progressState.value },
                    onPlayPauseClick = onPlayPauseClick,
                    onNextClick = onNextClick,
                    onExpandFullPlayer = { showFullPlayer = true }
                )
            }
        },
        containerColor = DarkBackground
    ) { padding ->
        var selectedTab by remember { mutableIntStateOf(0) } // 0: 最近播放, 1: 我的收藏, 2: 自建歌单, 3: 离线音乐, 4: 全部曲库, 5: MV视频
        // 将各 Tab 的列表滚动状态提升至外层，切换 Tab 后保持原有浏览位置
        val historyListState = rememberLazyListState()
        val favoritesListState = rememberLazyListState()
        val playlistsListState = rememberLazyListState()
        val offlineListState = rememberLazyListState()
        val libraryListState = rememberLazyListState()
        val mvListState = rememberLazyListState()

        val activeListScrolling = when (selectedTab) {
            0 -> historyListState.isScrollInProgress
            1 -> favoritesListState.isScrollInProgress
            2 -> playlistsListState.isScrollInProgress
            3 -> offlineListState.isScrollInProgress
            4 -> libraryListState.isScrollInProgress
            5 -> mvListState.isScrollInProgress
            else -> false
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

        LaunchedEffect(selectedTab, offlineRefreshTrigger, tokenManager.token) {
            when (selectedTab) {
                0 -> {
                    if (tokenManager.token != null) {
                        if (favoriteSongIds.isEmpty()) loadFavoriteIds()
                        loadHistoryList()
                    }
                }
                1 -> if (tokenManager.token != null) loadFavoritesList()
                2 -> if (tokenManager.token != null) loadPlaylists()
                3 -> {
                    withContext(Dispatchers.IO) {
                        offlineSongs = OfflineDownloadManager.getAllDownloaded(context, tokenManager.serverUrl, tokenManager.username)
                    }
                }
                4 -> {
                    if (tokenManager.token != null && favoriteSongIds.isEmpty()) loadFavoriteIds()
                }
                5 -> {
                    if (tokenManager.token != null && mvList.isEmpty()) {
                        mvQueryVersion++
                        executeMvQuery(1, null, append = false, mvQueryVersion)
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // 六大核心业务栏切换 (支持水平滑动，防止小屏截断)
            ScrollableTabRow(
                selectedTabIndex = selectedTab,
                containerColor = DarkBackground,
                contentColor = GreenPrimary,
                edgePadding = 12.dp,
                divider = { HorizontalDivider(color = Color.DarkGray) }
            ) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = {
                        selectedTab = 0
                        loadHistoryList()
                    },
                    text = {
                        Text(
                            text = "最近播放",
                            fontWeight = if (selectedTab == 0) FontWeight.Bold else FontWeight.Normal,
                            color = if (selectedTab == 0) GreenPrimary else Color.Gray
                        )
                    }
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = {
                        selectedTab = 1
                        loadFavoritesList()
                    },
                    text = {
                        Text(
                            text = "我的收藏 (${favoriteSongIds.size})",
                            fontWeight = if (selectedTab == 1) FontWeight.Bold else FontWeight.Normal,
                            color = if (selectedTab == 1) GreenPrimary else Color.Gray
                        )
                    }
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = {
                        selectedTab = 2
                        loadPlaylists()
                    },
                    text = {
                        Text(
                            text = "自建歌单 (${playlists.size})",
                            fontWeight = if (selectedTab == 2) FontWeight.Bold else FontWeight.Normal,
                            color = if (selectedTab == 2) GreenPrimary else Color.Gray
                        )
                    }
                )
                Tab(
                    selected = selectedTab == 3,
                    onClick = {
                        selectedTab = 3
                        offlineRefreshTrigger++
                    },
                    text = {
                        Text(
                            text = "离线音乐 (${offlineSongs.size})",
                            fontWeight = if (selectedTab == 3) FontWeight.Bold else FontWeight.Normal,
                            color = if (selectedTab == 3) GreenPrimary else Color.Gray
                        )
                    }
                )
                Tab(
                    selected = selectedTab == 4,
                    onClick = { selectedTab = 4 },
                    text = {
                        Text(
                            text = "全部曲库 (${totalSongs})",
                            fontWeight = if (selectedTab == 4) FontWeight.Bold else FontWeight.Normal,
                            color = if (selectedTab == 4) GreenPrimary else Color.Gray
                        )
                    }
                )
                Tab(
                    selected = selectedTab == 5,
                    onClick = {
                        selectedTab = 5
                        if (mvList.isEmpty()) {
                            mvQueryVersion++
                            executeMvQuery(1, null, append = false, mvQueryVersion)
                        }
                    },
                    text = {
                        Text(
                            text = "MV视频 (${totalMvs})",
                            fontWeight = if (selectedTab == 5) FontWeight.Bold else FontWeight.Normal,
                            color = if (selectedTab == 5) GreenPrimary else Color.Gray
                        )
                    }
                )
            }

            // 搜索框 (在离线音乐、全部曲库与MV视频展示)
            if (selectedTab == 3 || selectedTab == 4 || selectedTab == 5) {
                val currentQueryText = when (selectedTab) {
                    4 -> searchQuery
                    5 -> mvSearchQuery
                    else -> offlineSearchQuery
                }
                OutlinedTextField(
                    value = currentQueryText,
                    onValueChange = { newQuery ->
                        when (selectedTab) {
                            4 -> {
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
                            }
                            5 -> {
                                mvSearchQuery = newQuery
                                isDebouncingMvSearch = true
                                activeMvFetchJob?.cancel()
                                val version = ++mvQueryVersion
                                scope.launch {
                                    delay(400)
                                    if (isActive && version == mvQueryVersion) {
                                        executeMvQuery(1, newQuery, append = false, version)
                                    }
                                }
                            }
                            3 -> {
                                offlineSearchQuery = newQuery
                            }
                        }
                    },
                    placeholder = {
                        Text(
                            when (selectedTab) {
                                4 -> "搜索全库 $totalSongs 首音乐、歌手、专辑、流派..."
                                5 -> "搜索 $totalMvs 部 MV 视频、歌手..."
                                else -> "搜索 ${offlineSongs.size} 首本地离线音乐..."
                            }
                        )
                    },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = "搜索") },
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (currentQueryText.isNotEmpty()) {
                                IconButton(onClick = {
                                    when (selectedTab) {
                                        4 -> {
                                            searchQuery = ""
                                            isDebouncingSearch = true
                                            activeFetchJob?.cancel()
                                            val version = ++queryVersion
                                            executeQuery(1, null, append = false, version)
                                        }
                                        5 -> {
                                            mvSearchQuery = ""
                                            isDebouncingMvSearch = true
                                            activeMvFetchJob?.cancel()
                                            val version = ++mvQueryVersion
                                            executeMvQuery(1, null, append = false, version)
                                        }
                                        3 -> {
                                            offlineSearchQuery = ""
                                        }
                                    }
                                }) {
                                    Icon(Icons.Default.Close, contentDescription = "清空")
                                }
                            }
                            if (selectedTab == 4) {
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
                            if (selectedTab == 5) {
                                IconButton(onClick = { mvFilterExpanded = !mvFilterExpanded }) {
                                    Box(contentAlignment = Alignment.TopEnd) {
                                        Icon(
                                            imageVector = Icons.Default.Tune,
                                            contentDescription = "展开筛选条件",
                                            tint = if (mvFilterExpanded || mvActiveFilterCount > 0) GreenPrimary else Color.LightGray
                                        )
                                        if (mvActiveFilterCount > 0) {
                                            Box(
                                                modifier = Modifier
                                                    .size(14.dp)
                                                    .clip(CircleShape)
                                                    .background(GreenPrimary),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    text = mvActiveFilterCount.toString(),
                                                    color = Color.Black,
                                                    fontSize = 9.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(24.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = GreenPrimary,
                        unfocusedBorderColor = Color.DarkGray,
                        focusedContainerColor = DarkSurface,
                        unfocusedContainerColor = DarkSurface
                    ),
                    singleLine = true
                )

                // 音频库可收缩多条件筛选区（音质 / 格式 / 流派标签）
                if (selectedTab == 4) {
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
                }

                // MV 可收缩多 Tag 筛选区（Material 3 FilterChip）
                if (selectedTab == 5) {
                    val triggerMvFilterRefresh: () -> Unit = {
                        activeMvFetchJob?.cancel()
                        val version = ++mvQueryVersion
                        executeMvQuery(1, mvSearchQuery, append = false, version)
                    }
                    if (mvFilterExpanded) {
                        val categories = remember(builtInMvCategories, customMvTags) {
                            (builtInMvCategories + customMvTags).distinct()
                        }
                        val qualities = remember { listOf("4K" to "4k", "2160p" to "2160p", "1080p" to "1080p") }
                        val formats = remember { listOf("MP4" to ".mp4", "MKV" to ".mkv", "TS" to ".ts") }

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
                                // 第 1 行：类别 Tag
                                LazyRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    item {
                                        Text("类别", color = Color.Gray, fontSize = 11.sp, modifier = Modifier.padding(end = 2.dp))
                                    }
                                    item {
                                        FilterChip(
                                            selected = mvSelectedCategory == null,
                                            onClick = {
                                                mvSelectedCategory = null
                                                triggerMvFilterRefresh()
                                            },
                                            label = { Text("全部", fontSize = 11.sp) }
                                        )
                                    }
                                    items(categories) { cat ->
                                        FilterChip(
                                            selected = mvSelectedCategory == cat,
                                            onClick = {
                                                mvSelectedCategory = if (mvSelectedCategory == cat) null else cat
                                                triggerMvFilterRefresh()
                                            },
                                            label = { Text(cat, fontSize = 11.sp) }
                                        )
                                    }
                                }

                                // 第 2 行：画质 / 封装 Tag + 排序
                                LazyRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    item {
                                        Text("条件", color = Color.Gray, fontSize = 11.sp, modifier = Modifier.padding(end = 2.dp))
                                    }
                                    items(qualities) { (label, tokenVal) ->
                                        FilterChip(
                                            selected = mvSelectedQuality == tokenVal,
                                            onClick = {
                                                mvSelectedQuality = if (mvSelectedQuality == tokenVal) null else tokenVal
                                                triggerMvFilterRefresh()
                                            },
                                            label = { Text(label, fontSize = 11.sp) }
                                        )
                                    }
                                    items(formats) { (label, tokenVal) ->
                                        FilterChip(
                                            selected = mvSelectedFormat == tokenVal,
                                            onClick = {
                                                mvSelectedFormat = if (mvSelectedFormat == tokenVal) null else tokenVal
                                                triggerMvFilterRefresh()
                                            },
                                            label = { Text(label, fontSize = 11.sp) }
                                        )
                                    }
                                    item {
                                        FilterChip(
                                            selected = mvSortDescending,
                                            onClick = {
                                                mvSortDescending = !mvSortDescending
                                                triggerMvFilterRefresh()
                                            },
                                            label = { Text(if (mvSortDescending) "名称 Z→A" else "名称 A→Z", fontSize = 11.sp) }
                                        )
                                    }
                                    if (mvActiveFilterCount > 0) {
                                        item {
                                            TextButton(
                                                onClick = {
                                                    mvSelectedCategory = null
                                                    mvSelectedQuality = null
                                                    mvSelectedFormat = null
                                                    mvSortDescending = false
                                                    triggerMvFilterRefresh()
                                                },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                            ) {
                                                Text("清空", color = Color(0xFFFF6E6E), fontSize = 11.sp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else if (mvActiveFilterCount > 0) {
                        // 收起态保留一行紧凑已选 Tag 胶囊，点 × 即可单独取消
                        LazyRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                                .padding(bottom = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            mvSelectedCategory?.let { cat ->
                                item {
                                    FilterChip(
                                        selected = true,
                                        onClick = {
                                            mvSelectedCategory = null
                                            triggerMvFilterRefresh()
                                        },
                                        label = { Text("$cat ×", fontSize = 11.sp) }
                                    )
                                }
                            }
                            mvSelectedQuality?.let { q ->
                                item {
                                    FilterChip(
                                        selected = true,
                                        onClick = {
                                            mvSelectedQuality = null
                                            triggerMvFilterRefresh()
                                        },
                                        label = { Text("${if (q == "4k") "4K" else q} ×", fontSize = 11.sp) }
                                    )
                                }
                            }
                            mvSelectedFormat?.let { f ->
                                item {
                                    FilterChip(
                                        selected = true,
                                        onClick = {
                                            mvSelectedFormat = null
                                            triggerMvFilterRefresh()
                                        },
                                        label = { Text("${f.removePrefix(".").uppercase()} ×", fontSize = 11.sp) }
                                    )
                                }
                            }
                            if (mvSortDescending) {
                                item {
                                    FilterChip(
                                        selected = true,
                                        onClick = {
                                            mvSortDescending = false
                                            triggerMvFilterRefresh()
                                        },
                                        label = { Text("Z→A ×", fontSize = 11.sp) }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            when (selectedTab) {
                4 -> {
                    // 全部曲库
                    val listState = libraryListState
                    val shouldLoadMore = remember {
                        derivedStateOf {
                            val lastVisibleIndex = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                            lastVisibleIndex >= mediaList.size - 5 && !isLoading && !isDebouncingSearch && mediaList.size < totalSongs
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
                                        val version = ++queryVersion
                                        executeQuery(1, searchQuery, append = false, version)
                                    }
                                )
                            }
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(bottom = 16.dp)
                            ) {
                            itemsIndexed(mediaList) { index, song ->
                                val isCurrent = currentSongDto?.id == song.id
                                val isFav = favoriteSongIds.contains(song.id)
                                val isDownloaded = remember(song.id, offlineRefreshTrigger, tokenManager.token) {
                                    OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, song.id)
                                }
                                // 任务键算一次即可；downloadStates 是 StateFlow，进度变化能可靠触发重组
                                val downloadTaskKey = remember(song.id, tokenManager.serverUrl, tokenManager.username) {
                                    OfflineDownloadManager.taskKeyFor(tokenManager.serverUrl, tokenManager.username, song.id)
                                }
                                val downloadProgress = downloadStates[downloadTaskKey]

                                ListItem(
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
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            SongQualityBadge(song)
                                        }
                                    },
                                    leadingContent = {
                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(CircleShape)
                                                .background(if (isCurrent) GreenPrimary else DarkSurface),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = if (isCurrent && isPlaying) Icons.Default.VolumeUp else Icons.Default.MusicNote,
                                                contentDescription = null,
                                                tint = if (isCurrent) Color.Black else Color.Gray,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    },
                                    trailingContent = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            IconButton(
                                                onClick = { toggleFavorite(song.id) },
                                                modifier = Modifier.size(36.dp)
                                            ) {
                                                Icon(
                                                    imageVector = if (isFav) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                                    contentDescription = if (isFav) "取消收藏" else "收藏",
                                                    tint = if (isFav) Color(0xFFE91E63) else Color.Gray,
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            }
                                            IconButton(
                                                onClick = { songToAddToPlaylist = song },
                                                modifier = Modifier.size(36.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.PlaylistAdd,
                                                    contentDescription = "添加到歌单",
                                                    tint = Color.Gray,
                                                    modifier = Modifier.size(22.dp)
                                                )
                                            }
                                            SongDownloadAction(
                                                isDownloaded = isDownloaded,
                                                progress = downloadProgress,
                                                onStartDownload = { startDownload(song) }
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .clickable { onPlaySongFromList(mediaList, index) }
                                        .padding(horizontal = 8.dp)
                                )
                            }

                            if (isLoading) {
                                item {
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
                5 -> {
                    // MV视频列表
                    val shouldLoadMoreMv = remember {
                        derivedStateOf {
                            val lastVisibleIndex = mvListState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                            lastVisibleIndex >= mvList.size - 5 && !isMvLoading && !isDebouncingMvSearch && mvList.size < totalMvs
                        }
                    }

                    LaunchedEffect(shouldLoadMoreMv.value) {
                        if (shouldLoadMoreMv.value && !isDebouncingMvSearch) {
                            val version = mvQueryVersion
                            executeMvQuery(currentMvPage + 1, confirmedMvQuery, append = true, version)
                        }
                    }

                    if (isMvLoading && mvList.isEmpty()) {
                        LoadingStateView()
                    } else if (mvError != null && mvList.isEmpty()) {
                        ErrorRetryView(
                            message = mvError!!,
                            onRetry = {
                                val version = ++mvQueryVersion
                                executeMvQuery(1, mvSearchQuery, append = false, version)
                            }
                        )
                    } else if (mvList.isEmpty()) {
                        EmptyStateView(
                            message = if (confirmedMvQuery.isNotEmpty() || mvActiveFilterCount > 0) {
                                "未找到匹配的视频，请调整搜索词或筛选条件"
                            } else {
                                "暂无 MV 视频\n服务端扫描到视频文件后将在此展示"
                            }
                        )
                    } else {
                        Column(modifier = Modifier.fillMaxSize()) {
                            mvError?.let { err ->
                                InlineErrorBanner(
                                    message = err,
                                    onRetry = {
                                        val version = ++mvQueryVersion
                                        executeMvQuery(1, mvSearchQuery, append = false, version)
                                    }
                                )
                            }
                            LazyColumn(
                                state = mvListState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(bottom = 16.dp)
                            ) {
                                itemsIndexed(mvList) { index, mv ->
                                    val isFav = favoriteSongIds.contains(mv.id)
                                    val isDownloaded = remember(mv.id, offlineRefreshTrigger, tokenManager.token) {
                                        OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, mv.id)
                                    }
                                    val downloadTaskKey = remember(mv.id, tokenManager.serverUrl, tokenManager.username) {
                                        OfflineDownloadManager.taskKeyFor(tokenManager.serverUrl, tokenManager.username, mv.id)
                                    }
                                    val downloadProgress = downloadStates[downloadTaskKey]

                                    ListItem(
                                        headlineContent = {
                                            Text(
                                                text = mv.title ?: "未知 MV",
                                                color = Color.White,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        supportingContent = {
                                            val tagPreview = mv.genre?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
                                            Text(
                                                text = buildString {
                                                    append(tagPreview ?: mv.artist ?: "未知艺术家")
                                                    if (!mv.duration.isNullOrEmpty() && mv.duration != "00:00:00") {
                                                        append(" • ${mv.duration}")
                                                    }
                                                },
                                                color = Color.Gray,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        leadingContent = {
                                            Box(
                                                modifier = Modifier
                                                    .size(44.dp)
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .background(DarkSurface),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.PlayCircleOutline,
                                                    contentDescription = "播放 MV",
                                                    tint = GreenPrimary,
                                                    modifier = Modifier.size(26.dp)
                                                )
                                            }
                                        },
                                        trailingContent = {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                IconButton(
                                                    onClick = { videoToEditTags = mv },
                                                    modifier = Modifier.size(34.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.Label,
                                                        contentDescription = "编辑标签",
                                                        tint = if (VideoProgressStore.parseTags(mv.genre).any { it !in builtInMvCategories }) GreenPrimary else Color.Gray,
                                                        modifier = Modifier.size(19.dp)
                                                    )
                                                }
                                                IconButton(
                                                    onClick = { toggleFavorite(mv.id) },
                                                    modifier = Modifier.size(34.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = if (isFav) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                                        contentDescription = if (isFav) "取消收藏" else "收藏",
                                                        tint = if (isFav) Color(0xFFE91E63) else Color.Gray,
                                                        modifier = Modifier.size(20.dp)
                                                    )
                                                }
                                                IconButton(
                                                    onClick = { songToAddToPlaylist = mv },
                                                    modifier = Modifier.size(36.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.PlaylistAdd,
                                                        contentDescription = "添加到歌单",
                                                        tint = Color.Gray,
                                                        modifier = Modifier.size(22.dp)
                                                    )
                                                }
                                                SongDownloadAction(
                                                    isDownloaded = isDownloaded,
                                                    progress = downloadProgress,
                                                    onStartDownload = { startDownload(mv) }
                                                )
                                            }
                                        },
                                        modifier = Modifier
                                            .clickable {
                                                if (isPlaying) {
                                                    onPlayPauseClick()
                                                }
                                                openVideo(mv, mvList)
                                            }
                                            .padding(horizontal = 8.dp)
                                    )
                                }

                                if (isMvLoading) {
                                    item {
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
                1 -> {
                    val favSongDtos = favoriteList.mapNotNull { it.mediaFile?.toMediaFileDto() }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "共 ${favSongDtos.size} 首收藏歌曲",
                            color = Color.LightGray,
                            fontSize = 14.sp
                        )
                        Button(
                            onClick = {
                                val playable = favSongDtos.filter { !it.isVideo() }
                                if (playable.isNotEmpty()) {
                                    onPlaySongFromList(playable, 0)
                                }
                            },
                            enabled = favSongDtos.any { !it.isVideo() },
                            colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary),
                            shape = RoundedCornerShape(20.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null,
                                tint = Color.Black,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("播放全部", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }

                    if (isFavoritesLoading && favoriteList.isEmpty()) {
                        LoadingStateView()
                    } else if (favoritesError != null && favSongDtos.isEmpty()) {
                        ErrorRetryView(
                            message = favoritesError!!,
                            onRetry = { loadFavoritesList() }
                        )
                    } else if (favSongDtos.isEmpty()) {
                        EmptyStateView(message = "暂无收藏歌曲\n在曲库或播放器中点击心形即可收藏")
                    } else {
                        favoritesError?.let { err ->
                            InlineErrorBanner(message = err, onRetry = { loadFavoritesList() })
                        }
                        LazyColumn(
                            state = favoritesListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 16.dp)
                        ) {
                            itemsIndexed(favSongDtos) { index, song ->
                                val isCurrent = currentSongDto?.id == song.id
                                val isDownloaded = remember(song.id, offlineRefreshTrigger, tokenManager.token) {
                                    OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, song.id)
                                }
                                // 任务键算一次即可；downloadStates 是 StateFlow，进度变化能可靠触发重组
                                val downloadTaskKey = remember(song.id, tokenManager.serverUrl, tokenManager.username) {
                                    OfflineDownloadManager.taskKeyFor(tokenManager.serverUrl, tokenManager.username, song.id)
                                }
                                val downloadProgress = downloadStates[downloadTaskKey]

                                ListItem(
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
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            SongQualityBadge(song)
                                        }
                                    },
                                    leadingContent = {
                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(CircleShape)
                                                .background(if (isCurrent) GreenPrimary else DarkSurface),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = if (song.isVideo()) Icons.Default.PlayCircleOutline else if (isCurrent && isPlaying) Icons.Default.VolumeUp else Icons.Default.MusicNote,
                                                contentDescription = null,
                                                tint = if (isCurrent) Color.Black else if (song.isVideo()) GreenPrimary else Color.Gray,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    },
                                    trailingContent = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            IconButton(
                                                onClick = {
                                                    toggleFavorite(song.id)
                                                    favoriteList.removeAll { it.mediaFileId == song.id }
                                                },
                                                modifier = Modifier.size(36.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Favorite,
                                                    contentDescription = "取消收藏",
                                                    tint = Color(0xFFE91E63),
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            }
                                            IconButton(
                                                onClick = { songToAddToPlaylist = song },
                                                modifier = Modifier.size(36.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.PlaylistAdd,
                                                    contentDescription = "添加到歌单",
                                                    tint = Color.Gray,
                                                    modifier = Modifier.size(22.dp)
                                                )
                                            }
                                            SongDownloadAction(
                                                isDownloaded = isDownloaded,
                                                progress = downloadProgress,
                                                onStartDownload = { startDownload(song) }
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .clickable {
                                            if (song.isVideo()) {
                                                if (isPlaying) {
                                                    onPlayPauseClick()
                                                }
                                                openVideo(song, favSongDtos)
                                            } else {
                                                val audioList = favSongDtos.filter { !it.isVideo() }
                                                val audioIndex = audioList.indexOfFirst { it.id == song.id }
                                                if (audioIndex >= 0) {
                                                    onPlaySongFromList(audioList, audioIndex)
                                                }
                                            }
                                        }
                                        .padding(horizontal = 8.dp)
                                )
                            }
                        }
                    }
                }
                2 -> {
                    // 自建歌单
                    if (activePlaylistId != null) {
                        PlaylistDetailView(
                            playlistId = activePlaylistId!!,
                            tokenManager = tokenManager,
                            favoriteSongIds = favoriteSongIds,
                            currentSongId = currentSongDto?.id,
                            isPlaying = isPlaying,
                            offlineRefreshTrigger = offlineRefreshTrigger,
                            onBack = {
                                activePlaylistId = null
                                loadPlaylists()
                            },
                            onPlaySongFromList = { songs, index ->
                                val song = songs.getOrNull(index)
                                if (song != null && song.isVideo()) {
                                    if (isPlaying) {
                                        onPlayPauseClick()
                                    }
                                    openVideo(song, songs)
                                } else {
                                    val audioList = songs.filter { !it.isVideo() }
                                    audioList.forEach { knownSongDetails[it.id] = it }
                                    val audioIndex = audioList.indexOfFirst { it.id == song?.id }
                                    if (audioIndex >= 0) {
                                        onPlaySongFromList(audioList, audioIndex)
                                    }
                                }
                            },
                            onToggleFavorite = { toggleFavorite(it) },
                            onStartDownload = { startDownload(it) }
                        )
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "我的歌单 (${playlists.size})",
                                color = Color.LightGray,
                                fontSize = 14.sp
                            )
                            Button(
                                onClick = { showCreatePlaylistDialog = true },
                                colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary),
                                shape = RoundedCornerShape(20.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Add,
                                    contentDescription = null,
                                    tint = Color.Black,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("新建歌单", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            }
                        }

                        if (isPlaylistsLoading && playlists.isEmpty()) {
                            LoadingStateView()
                        } else if (playlistsError != null && playlists.isEmpty()) {
                            ErrorRetryView(
                                message = playlistsError!!,
                                onRetry = { loadPlaylists() }
                            )
                        } else if (playlists.isEmpty()) {
                            EmptyStateView(message = "暂无自建歌单\n点击右上角新建歌单")
                        } else {
                            playlistsError?.let { err ->
                                InlineErrorBanner(message = err, onRetry = { loadPlaylists() })
                            }
                            LazyColumn(
                                state = playlistsListState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(bottom = 16.dp)
                            ) {
                                itemsIndexed(playlists, key = { _, p -> p.id }) { _, playlist ->
                                    ListItem(
                                        headlineContent = {
                                            Text(
                                                text = playlist.name,
                                                color = Color.White,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        supportingContent = {
                                            Text(
                                                text = "${playlist.count} 首歌曲",
                                                color = Color.Gray,
                                                fontSize = 13.sp
                                            )
                                        },
                                        leadingContent = {
                                            Box(
                                                modifier = Modifier
                                                    .size(44.dp)
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .background(DarkSurface),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.QueueMusic,
                                                    contentDescription = null,
                                                    tint = GreenPrimary,
                                                    modifier = Modifier.size(24.dp)
                                                )
                                            }
                                        },
                                        trailingContent = {
                                            IconButton(
                                                onClick = { playlistPendingDelete = playlist },
                                                modifier = Modifier.size(36.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.DeleteOutline,
                                                    contentDescription = "删除歌单",
                                                    tint = Color(0xFFFF5252),
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            }
                                        },
                                        modifier = Modifier
                                            .clickable { activePlaylistId = playlist.id }
                                            .padding(horizontal = 8.dp)
                                    )
                                }
                            }
                        }
                    }
                }
                0 -> {
                    val historySongDtos = historyList.mapNotNull { it.mediaFile?.toMediaFileDto() }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "最近播放 (${historySongDtos.size})",
                            color = Color.LightGray,
                            fontSize = 14.sp
                        )
                        Button(
                            onClick = {
                                val playable = historySongDtos.filter { !it.isVideo() }
                                if (playable.isNotEmpty()) {
                                    onPlaySongFromList(playable, 0)
                                }
                            },
                            enabled = historySongDtos.any { !it.isVideo() },
                            colors = ButtonDefaults.buttonColors(containerColor = GreenPrimary),
                            shape = RoundedCornerShape(20.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null,
                                tint = Color.Black,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("播放全部", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }

                    if (isHistoryLoading && historyList.isEmpty()) {
                        LoadingStateView()
                    } else if (historyError != null && historySongDtos.isEmpty()) {
                        ErrorRetryView(
                            message = historyError!!,
                            onRetry = { loadHistoryList() }
                        )
                    } else if (historySongDtos.isEmpty()) {
                        EmptyStateView(message = "暂无播放历史\n播放音乐满 3 秒将自动记录")
                    } else {
                        historyError?.let { err ->
                            InlineErrorBanner(message = err, onRetry = { loadHistoryList() })
                        }
                        LazyColumn(
                            state = historyListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 16.dp)
                        ) {
                            itemsIndexed(historySongDtos) { index, song ->
                                val isCurrent = currentSongDto?.id == song.id
                                val isFav = favoriteSongIds.contains(song.id)
                                val isDownloaded = remember(song.id, offlineRefreshTrigger, tokenManager.token) {
                                    OfflineDownloadManager.isDownloaded(context, tokenManager.serverUrl, tokenManager.username, song.id)
                                }
                                // 任务键算一次即可；downloadStates 是 StateFlow，进度变化能可靠触发重组
                                val downloadTaskKey = remember(song.id, tokenManager.serverUrl, tokenManager.username) {
                                    OfflineDownloadManager.taskKeyFor(tokenManager.serverUrl, tokenManager.username, song.id)
                                }
                                val downloadProgress = downloadStates[downloadTaskKey]

                                ListItem(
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
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            SongQualityBadge(song)
                                        }
                                    },
                                    leadingContent = {
                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(CircleShape)
                                                .background(if (isCurrent) GreenPrimary else DarkSurface),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = if (song.isVideo()) Icons.Default.PlayCircleOutline else if (isCurrent && isPlaying) Icons.Default.VolumeUp else Icons.Default.MusicNote,
                                                contentDescription = null,
                                                tint = if (isCurrent) Color.Black else if (song.isVideo()) GreenPrimary else Color.Gray,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    },
                                    trailingContent = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            IconButton(
                                                onClick = { toggleFavorite(song.id) },
                                                modifier = Modifier.size(36.dp)
                                            ) {
                                                Icon(
                                                    imageVector = if (isFav) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                                    contentDescription = if (isFav) "取消收藏" else "收藏",
                                                    tint = if (isFav) Color(0xFFE91E63) else Color.Gray,
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            }
                                            IconButton(
                                                onClick = { songToAddToPlaylist = song },
                                                modifier = Modifier.size(36.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.PlaylistAdd,
                                                    contentDescription = "添加到歌单",
                                                    tint = Color.Gray,
                                                    modifier = Modifier.size(22.dp)
                                                )
                                            }
                                            SongDownloadAction(
                                                isDownloaded = isDownloaded,
                                                progress = downloadProgress,
                                                onStartDownload = { startDownload(song) }
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .clickable {
                                            if (song.isVideo()) {
                                                if (isPlaying) {
                                                    onPlayPauseClick()
                                                }
                                                openVideo(song, historySongDtos)
                                            } else {
                                                val audioList = historySongDtos.filter { !it.isVideo() }
                                                val audioIndex = audioList.indexOfFirst { it.id == song.id }
                                                if (audioIndex >= 0) {
                                                    onPlaySongFromList(audioList, audioIndex)
                                                }
                                            }
                                        }
                                        .padding(horizontal = 8.dp)
                                )
                            }
                        }
                    }
                }
                3 -> {
                    // 离线音乐列表展示
                    val filteredOffline = remember(offlineSongs, offlineSearchQuery) {
                        if (offlineSearchQuery.isEmpty()) offlineSongs
                        else offlineSongs.filter {
                            it.title.contains(offlineSearchQuery, ignoreCase = true) ||
                            it.artist.contains(offlineSearchQuery, ignoreCase = true) ||
                            it.album.contains(offlineSearchQuery, ignoreCase = true)
                        }
                    }

                    // 离线库操作栏：标题数量 + 导入本机音乐按钮
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "离线音乐库 (${filteredOffline.size})",
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold
                        )
                        OutlinedButton(
                            onClick = { showImportMenu = true },
                            enabled = !isImporting,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = GreenPrimary
                            ),
                            border = androidx.compose.foundation.BorderStroke(1.dp, GreenPrimary.copy(alpha = 0.6f)),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("导入本机音乐", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }

                    // 导入进度卡片
                    if (isImporting) {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            colors = CardDefaults.cardColors(containerColor = DarkSurface),
                            shape = RoundedCornerShape(8.dp)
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
                                        onClick = {
                                            importJob?.cancel()
                                        },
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
                                        Text(
                                            text = "$processed / $total",
                                            color = Color.Gray,
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (filteredOffline.isEmpty()) {
                        EmptyStateView(
                            message = if (offlineSearchQuery.isNotEmpty()) "未找到匹配的离线歌曲" else "暂无离线音乐\n可点击上方「导入本机音乐」或在全库中下载"
                        )
                    } else {
                        val offlineDtoList = remember(filteredOffline) {
                            filteredOffline.map { it.toMediaFileDto() }
                        }
                        LazyColumn(
                            state = offlineListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 16.dp)
                        ) {
                            itemsIndexed(
                                items = filteredOffline,
                                key = { _, song -> "${song.serverHash}_${song.userHash}_${song.id}" }
                            ) { index, song ->
                                val isCurrent = currentSongDto?.id == song.id
                                val sizeMb = song.sizeBytes / (1024f * 1024f)
                                val isImported = song.source == DownloadedSong.SOURCE_IMPORT

                                ListItem(
                                    headlineContent = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = song.title,
                                                color = if (isCurrent) GreenPrimary else Color.White,
                                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            if (isImported) {
                                                Spacer(modifier = Modifier.width(6.dp))
                                                Surface(
                                                    color = GreenPrimary.copy(alpha = 0.15f),
                                                    shape = RoundedCornerShape(4.dp),
                                                    border = androidx.compose.foundation.BorderStroke(0.5.dp, GreenPrimary.copy(alpha = 0.5f))
                                                ) {
                                                    Text(
                                                        text = "本机",
                                                        color = GreenPrimary,
                                                        fontSize = 10.sp,
                                                        fontWeight = FontWeight.Medium,
                                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                                    )
                                                }
                                            }
                                        }
                                    },
                                    supportingContent = {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = "${song.artist} • ${song.album} • ${"%.1f".format(sizeMb)} MB",
                                                color = Color.Gray,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            SongQualityBadge(song.toMediaFileDto())
                                        }
                                    },
                                    leadingContent = {
                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(CircleShape)
                                                .background(if (isCurrent) GreenPrimary else DarkSurface),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = if (song.isVideo()) Icons.Default.PlayCircleOutline else if (isCurrent && isPlaying) Icons.Default.VolumeUp else Icons.Default.MusicNote,
                                                contentDescription = null,
                                                tint = if (isCurrent) Color.Black else if (song.isVideo()) GreenPrimary else Color.Gray,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    },
                                    trailingContent = {
                                        IconButton(onClick = {
                                            songPendingDelete = song
                                        }) {
                                            Icon(
                                                imageVector = Icons.Default.DeleteOutline,
                                                contentDescription = if (isImported) "移除本机音乐" else "删除离线文件",
                                                tint = Color(0xFFFF5252),
                                                modifier = Modifier.size(22.dp)
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .clickable {
                                            if (song.isVideo()) {
                                                if (isPlaying) {
                                                    onPlayPauseClick()
                                                }
                                                openVideo(song.toMediaFileDto(), offlineDtoList, explicitLocalPath = song.localFilePath)
                                            } else {
                                                val audioList = offlineDtoList.filter { !it.isVideo() }
                                                val audioIndex = audioList.indexOfFirst { it.id == song.id }
                                                if (audioIndex >= 0) {
                                                    onPlaySongFromList(audioList, audioIndex)
                                                }
                                            }
                                        }
                                        .padding(horizontal = 8.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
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
        searchQuery = ""
        offlineSearchQuery = ""
        confirmedQuery = ""
        isDebouncingSearch = false
        libraryError = null
        mvError = null
        favoritesError = null
        playlistsError = null
        historyError = null
        offlineRefreshTrigger++
        loadFavoriteIds()
        val v = ++queryVersion
        executeQuery(1, null, append = false, v)
        val mvV = ++mvQueryVersion
        executeMvQuery(1, null, append = false, mvV)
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

                activeMvFetchJob?.cancel()
                activeMvFetchJob = null
                mvQueryVersion++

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

                mvList.clear()
                currentMvPage = 1
                totalMvs = 0
                mvSearchQuery = ""
                confirmedMvQuery = ""
                isDebouncingMvSearch = false
                mvError = null
                mvFilterExpanded = false
                mvSelectedCategory = null
                mvSelectedQuality = null
                mvSelectedFormat = null
                mvSortDescending = false
                activeVideoSong = null
                activeVideoLocalPath = null
                activeVideoPlaylist = emptyList()

                offlineRefreshTrigger++
                favoriteSongIds = emptySet()
                favoriteList.clear()
                favoritesError = null
                playlists.clear()
                playlistsError = null
                playlistPendingDelete = null
                historyList.clear()
                historyError = null
                activePlaylistId = null
                songToAddToPlaylist = null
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
        val suggestedTags = remember(customMvTags, editingTags) {
            (listOf("精选", "待看", "下饭", "4K珍藏") + customMvTags)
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
                                    val idx = mvList.indexOfFirst { it.id == targetVideo.id }
                                    if (idx >= 0) {
                                        mvList[idx] = mvList[idx].copy(genre = joined)
                                    }
                                    if (activeVideoSong?.id == targetVideo.id) {
                                        activeVideoSong = activeVideoSong?.copy(genre = joined)
                                    }
                                    customMvTags = VideoProgressStore.rememberCustomVideoTags(
                                        context = context,
                                        canonicalServerUrl = tokenManager.serverUrl,
                                        tags = finalTags,
                                        builtInCategories = builtInMvCategories.toSet()
                                    )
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

    // 全屏 MV 视频播放器
    // 播放器是 Activity 窗口内的一层全屏浮层（不是独立 Dialog 窗口）：
    // Dialog 窗口会被系统 inset 收窄，导致全屏仍有大黑边，详见 VideoPlayerDialog 注释
    if (activeVideoSong != null) {
        Box(modifier = Modifier.fillMaxSize()) {
            VideoPlayerDialog(
                song = activeVideoSong!!,
                serverUrl = tokenManager.activeServerUrl,
                token = tokenManager.token,
                localFilePath = activeVideoLocalPath,
                storageServerUrl = tokenManager.serverUrl,
                playlist = activeVideoPlaylist,
                onSelectEpisode = { next ->
                    openVideo(next, activeVideoPlaylist)
                },
                onDismiss = {
                    activeVideoSong = null
                    activeVideoLocalPath = null
                    activeVideoPlaylist = emptyList()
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
    var useIntranet by remember { mutableStateOf(tokenManager.useIntranet) }
    var intranetUrl by remember { mutableStateOf(tokenManager.intranetUrl) }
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
                        statusText = "拉起 Pocket ID 失败: ${e.message ?: "请检查网络或服务器地址"}"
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
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(if (useIntranet) GreenPrimary else Color(0xFF4CAF50))
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        if (useIntranet) {
                                            Text(
                                                text = "内网",
                                                color = GreenPrimary,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                        }
                                        Text(
                                            text = (if (useIntranet) intranetUrl else tokenManager.serverUrl)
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

                    // 2.15 内网直连加速设置卡片（绕过公网反代与 Nginx，保留登录态与离线库）
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = DarkBackground,
                        border = BorderStroke(
                            1.dp,
                            if (useIntranet) GreenPrimary.copy(alpha = 0.5f) else Color(0xFF2E2E2E)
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
                                            tint = if (useIntranet) GreenPrimary else Color(0xFF888888),
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = "内网直连模式",
                                            color = Color.White,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = "优先推荐 Tailscale HTTPS (https://*.ts.net)；HTTP 仅在活跃 VPN 单播路由校验通过时生效，断开自动回退公网 HTTPS",
                                        color = Color.Gray,
                                        fontSize = 11.sp
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Switch(
                                    checked = useIntranet,
                                    onCheckedChange = { checked ->
                                        val normalized = TokenManager.normalizeIntranetUrl(intranetUrl)
                                        if (checked && !PkceHelper.isTrustedIntranetUrl(normalized)) {
                                            Toast.makeText(
                                                context,
                                                "内网直连仅允许 HTTPS 或 Tailscale (100.64.0.0/10) 地址",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        } else {
                                            intranetUrl = normalized
                                            if (PkceHelper.isTrustedIntranetUrl(normalized)) {
                                                tokenManager.intranetUrl = normalized
                                            }
                                            useIntranet = checked
                                            tokenManager.useIntranet = checked
                                            Toast.makeText(
                                                context,
                                                if (checked) "已切换 Tailscale 直连: $normalized（当前播放列表需重新点播生效）" else "已切回公网 HTTPS 地址（当前播放列表需重新点播生效）",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = Color.Black,
                                        checkedTrackColor = GreenPrimary
                                    )
                                )
                            }

                            OutlinedTextField(
                                value = intranetUrl,
                                onValueChange = {
                                    // 仅更新输入框；按键盘「完成」或拨动开关时才持久化，避免逐字切换生效地址
                                    intranetUrl = it
                                },
                                label = { Text("内网 / Tailscale 地址") },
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
                                                "仅允许 HTTPS 或 Tailscale (100.64.0.0/10) 地址，未保存不安全的明文内网地址",
                                                Toast.LENGTH_LONG
                                            ).show()
                                            intranetUrl = tokenManager.intranetUrl
                                        } else {
                                            intranetUrl = normalized
                                            tokenManager.intranetUrl = normalized
                                            Toast.makeText(context, "Tailscale 直连地址已保存: $normalized", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )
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
                                        text = "WebMusic for Android",
                                        color = Color.White,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = "版本 v${AppUpdateManager.currentVersionName} (${AppUpdateManager.currentVersionCode})",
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
                                text = "WebMusic",
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 20.sp,
                                letterSpacing = 0.5.sp
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "连接私有流媒体服务，同步歌单与喜好",
                                color = Color(0xFF9E9E9E),
                                fontSize = 12.sp
                            )
                        }
                    }

                    // Pocket ID (Passkey) 主登录按钮 + 服务器/内网配置
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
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

                        // 仅当服务端显式开启旧版密码登录（开发调试模式）时展示账号密码表单
                        if (legacyPasswordAllowed) {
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

                        // 3. 服务器地址（Pocket ID 登录固定走此公网 HTTPS 地址）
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
                            text = "WebMusic v${AppUpdateManager.currentVersionName} (${AppUpdateManager.currentVersionCode})",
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
