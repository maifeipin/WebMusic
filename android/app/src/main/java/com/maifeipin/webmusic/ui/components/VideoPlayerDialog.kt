package com.maifeipin.webmusic.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.AdtsExtractor
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.maifeipin.webmusic.BuildConfig
import com.maifeipin.webmusic.core.cache.MediaCacheManager
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import com.maifeipin.webmusic.service.PlaybackService
import com.maifeipin.webmusic.ui.theme.GreenPrimary
import com.maifeipin.webmusic.ui.video.player.ClassifiedVideoError
import com.maifeipin.webmusic.ui.video.player.VIDEO_PERF_TAG
import com.maifeipin.webmusic.ui.video.player.VideoFallbackEngine
import com.maifeipin.webmusic.ui.video.player.classifyExoPlaybackError
import com.maifeipin.webmusic.ui.video.player.openInExternalPlayer
import java.io.File

/**
 * 格式化视频播放器顶部副标题：
 * - 自动去除首尾空格并过滤空白字段；
 * - artist 与 album 忽略大小写判重（相同时仅展示一次）；
 * - 两者均为空时不再拼接“未知艺术家”，全空返回空串以隐藏副标题。
 */
internal fun formatVideoPlayerSubtitle(
    currentIndex: Int,
    playlistSize: Int,
    artist: String?,
    album: String?
): String {
    val parts = ArrayList<String>(3)
    if (playlistSize > 1 && currentIndex in 0 until playlistSize) {
        parts.add("第 ${currentIndex + 1}/$playlistSize 集")
    }
    val seenLower = HashSet<String>()
    for (raw in listOf(artist, album)) {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isNotEmpty() && seenLower.add(trimmed.lowercase())) {
            parts.add(trimmed)
        }
    }
    return parts.joinToString(" • ")
}

/**
 * 沉浸式 MV 视频播放器。
 *
 * 注意：这里**不再用 Compose `Dialog` 承载**。Dialog 是独立窗口，实测（一加 9 / ColorOS 14）
 * 即使 `usePlatformDefaultWidth = false`，窗口依然被系统按 `fitTypes=STATUS_BARS|NAVIGATION_BARS`
 * 收成 2298x930（四边各让出 51~99px），于是 16:9 画面在窗口里再按适应缩放，左右各留 367px 黑边，
 * 全屏看起来和竖屏一样「黑边很大」。
 *
 * 改成 Activity 自身窗口里的一层全屏浮层后，窗口就是真实的 2400x1080（边到边），
 * 画面按视频原始比例居中显示（PlayerView 默认 RESIZE_MODE_FIT），不做裁剪或拉伸。
 */
@Composable
fun VideoPlayerDialog(
    song: MediaFileDto,
    serverUrl: String,
    token: String?,
    username: String? = null,
    localFilePath: String? = null,
    storageServerUrl: String = serverUrl,
    playlist: List<MediaFileDto> = listOf(song),
    playbackContext: VideoPlaybackContext = VideoPlaybackContext.forMediaItem(song),
    watchRepository: VideoWatchRepository? = null,
    startFromBeginning: Boolean = false,
    onSelectEpisode: ((MediaFileDto) -> Unit)? = null,
    onSelectRecent: ((VideoWatchRecord) -> Unit)? = null,
    /** 周期性断点/开播本地保存（只刷本地进度，绝不触发网络选集请求） */
    onProgressSaved: (() -> Unit)? = null,
    /** 真正达到完播态时触发（允许按需推导动态 NEXT_UP） */
    onWatchCompletionChanged: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val repo = remember(context, watchRepository) {
        watchRepository ?: VideoWatchRepository.create(context)
    }
    val latestPlaybackContext by rememberUpdatedState(playbackContext)
    val latestOnProgressSaved by rememberUpdatedState(onProgressSaved)
    val latestOnWatchCompletionChanged by rememberUpdatedState(onWatchCompletionChanged)
    val scope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    // 打开视频播放器时自动收起搜索框软键盘，避免键盘遮挡底部画面与控制栏
    LaunchedEffect(Unit) {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }
    // 顺着 ContextWrapper 链找宿主 Activity（这一层现在可能被主题包了一层）
    val activity = remember(context) { context.findHostActivity() }
    val composeView = LocalView.current
    val configuration = LocalConfiguration.current

    // 记住进入播放器前的方向，退出全屏时原样恢复，避免覆盖用户自己锁定的屏幕方向
    val originalOrientation = remember(activity) {
        activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
    // 原值是 UNSPECIFIED 时，恢复要靠「进入前实际是横还是竖」，而不是那个值本身
    val wasPortrait = remember(activity) {
        activity?.resources?.configuration?.orientation != Configuration.ORIENTATION_LANDSCAPE
    }

    // 全屏状态挂在 Activity 作用域：极端情况下（如系统重建）会丢失组合状态，
    // 挂在 ViewModel 上可以保证「全屏 + 旋转」时不会莫名其妙退回竖屏
    val hostActivity = activity as? ComponentActivity
    val fullscreenVm = remember(hostActivity) {
        hostActivity?.let { ViewModelProvider(it).get(MvFullscreenState::class.java) }
    }
    val fallbackFullscreen = remember { mutableStateOf(false) }
    val localApplied = remember { mutableStateOf(false) }
    var isFullscreen by (fullscreenVm?.isFullscreen ?: fallbackFullscreen)

    fun isApplied(): Boolean = fullscreenVm?.applied ?: localApplied.value
    fun markApplied(applied: Boolean) {
        val vm = fullscreenVm
        if (vm != null) vm.applied = applied else localApplied.value = applied
    }

    LaunchedEffect(song.id, storageServerUrl, username) {
        val vm = fullscreenVm
        if (vm != null && vm.songId != song.id) {
            vm.songId = song.id
        }
        repo.recordPlaybackStarted(storageServerUrl, username, song, latestPlaybackContext)
        latestOnProgressSaved?.invoke()
        Log.d(FULLSCREEN_TAG, "bound song=${song.id} fullscreen=$isFullscreen applied=${isApplied()}")
    }

    val effectivePlaylist = remember(playlist, song) {
        if (playlist.any { it.id == song.id }) playlist else listOf(song)
    }
    val currentIndex = remember(effectivePlaylist, song.id) {
        effectivePlaylist.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
    }
    val previousEpisode = if (currentIndex > 0) effectivePlaylist[currentIndex - 1] else null
    val nextEpisode = if (currentIndex + 1 < effectivePlaylist.size) effectivePlaylist[currentIndex + 1] else null
    val latestCurrentIndex by rememberUpdatedState(currentIndex)
    val latestNextEpisode by rememberUpdatedState(nextEpisode)
    val latestOnSelectEpisode by rememberUpdatedState(onSelectEpisode)

    val handleDismiss: () -> Unit = {
        if (isFullscreen || isApplied()) {
            isFullscreen = false
            markApplied(false)
            restoreOrientation(activity, originalOrientation, wasPortrait)
            ViewCompat.getWindowInsetsController(composeView)
                ?.show(WindowInsetsCompat.Type.systemBars())
        }
        onDismiss()
    }

    val speedOptions = remember { listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f) }
    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }
    var showEpisodeSheet by remember { mutableStateOf(false) }
    var episodeDrawerTab by remember { mutableIntStateOf(0) } // 0 = 同目录选集, 1 = 最近播放
    var showInfoHud by remember { mutableStateOf(false) }
    var fullscreenControlsVisible by remember { mutableStateOf(true) }
    var exoPlayerView by remember { mutableStateOf<PlayerView?>(null) }
    var videoResolutionText by remember(song.id) { mutableStateOf<String?>(null) }
    val recentVideos = remember(showEpisodeSheet, song.id, storageServerUrl, username) {
        repo.getAllRecords(storageServerUrl, username).take(30)
    }
    LaunchedEffect(isFullscreen) {
        if (isFullscreen) {
            fullscreenControlsVisible = true
            exoPlayerView?.showController()
        }
    }

    var isBuffering by remember { mutableStateOf(true) }
    var isVideoPlaying by remember { mutableStateOf(false) }
    var playbackError by remember { mutableStateOf<PlaybackException?>(null) }
    var useNativeFallback by remember { mutableStateOf(false) }
    var nativeError by remember { mutableStateOf<String?>(null) }
    var retryTrigger by remember { mutableIntStateOf(0) }

    val exoPlayer = remember {
        // 优先硬件解码，不支持的音频/封装格式（如 AC-3/DTS/EAC-3 等）自动回退至 FFmpeg 软解扩展
        val renderersFactory = DefaultRenderersFactory(context.applicationContext).apply {
            setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        }
        // 针对 NAS/SMB 大视频流调优缓冲窗口与回溯缓存，加快起播并减少回拖重新拉流
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 60_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 3_000
            )
            .setBackBuffer(/* backBufferDurationMs = */ 10_000, /* retainBackBufferFromKeyframe = */ true)
            .build()
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        ExoPlayer.Builder(context, renderersFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .apply {
                playWhenReady = true
            }
    }

    val sessionBridge = remember(exoPlayer) { VideoFallbackEngine.createSessionBridge(exoPlayer) }
    var mediaOpenAtMs by remember(song.id, retryTrigger) { mutableLongStateOf(SystemClock.elapsedRealtime()) }

    LaunchedEffect(song.id, localFilePath, retryTrigger) {
        playbackError = null
        nativeError = null
        isBuffering = true
        mediaOpenAtMs = SystemClock.elapsedRealtime()
        Log.i(
            VIDEO_PERF_TAG,
            "flavor=${BuildConfig.PLAYER_FLAVOR} event=open song=${song.id} ext=${song.filePath?.substringAfterLast('.', "")?.lowercase().orEmpty()}"
        )
        val metadata = MediaMetadata.Builder()
            .setTitle(song.title ?: "未知 MV")
            .setArtist(song.artist ?: "未知艺术家")
            .setAlbumTitle(song.album ?: "")
            .build()
        val placeholderItem = MediaItem.Builder()
            .setUri(Uri.parse("webmusic://video/${song.id}"))
            .setMediaId("video_${song.id}")
            .setMediaMetadata(metadata)
            .build()
        // Full 变体：.avi / .flv 等旧规则直通 LibVLC；Lite 变体：一律交由 Media3 真实尝试解码
        if (VideoFallbackEngine.SUPPORTS_VLC_FALLBACK && VideoFallbackEngine.isFallbackPreferredFormat(localFilePath ?: song.filePath)) {
            exoPlayer.stop()
            exoPlayer.setMediaItem(placeholderItem)
            sessionBridge.setFallbackActive(true)
            useNativeFallback = true
            return@LaunchedEffect
        }
        sessionBridge.setFallbackActive(false)
        useNativeFallback = false
        val resumePosMs = if (startFromBeginning) 0L else repo.getSavedResumePositionMs(storageServerUrl, username, song.id)
        if (!localFilePath.isNullOrEmpty()) {
            val uri = com.maifeipin.webmusic.core.storage.MediaImportFilter.toPlayableUri(localFilePath)
            val mediaItem = MediaItem.Builder()
                .setUri(uri)
                .setMediaId("video_${song.id}")
                .setMediaMetadata(metadata)
                .build()
            exoPlayer.setMediaItem(mediaItem, resumePosMs)
        } else {
            val streamUrl = "${serverUrl.trimEnd('/')}/api/media/stream/${song.id}"
            val okHttpClient = WebMusicNetwork.createClientWithToken(token ?: "", readTimeoutSeconds = 60)
                .newBuilder()
                .retryOnConnectionFailure(true)
                .build()
            val cacheDataSourceFactory = MediaCacheManager.createCacheDataSourceFactory(
                context.applicationContext,
                okHttpClient
            )
            // 启用恒定码率 Seek 兜底，提升 TS / ADTS 等容器的解复用与拖动兼容性
            val extractorsFactory = DefaultExtractorsFactory()
                .setConstantBitrateSeekingEnabled(true)
                .setAdtsExtractorFlags(AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
            val mediaSourceFactory = DefaultMediaSourceFactory(context.applicationContext, extractorsFactory)
                .setDataSourceFactory(cacheDataSourceFactory)
            val cacheKey = "video_${storageServerUrl.trimEnd('/')}_${song.id}_${song.contentVersion ?: song.fileHash ?: ""}"
            val mediaItem = MediaItem.Builder()
                .setUri(Uri.parse(streamUrl))
                .setMediaId("video_${song.id}")
                .setCustomCacheKey(cacheKey)
                .setMediaMetadata(metadata)
                .build()
            val mediaSource = mediaSourceFactory.createMediaSource(mediaItem)
            exoPlayer.setMediaSource(mediaSource, resumePosMs)
        }
        exoPlayer.prepare()
        if (resumePosMs > 0L) {
            Toast.makeText(
                context,
                "已续播至 ${VideoProgressStore.formatPosition(resumePosMs)}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    // 接入 PlaybackService 的唯一 MediaSession：
    // 1. 打开视频时自动暂停后台音频并由视频播放器接管系统锁屏/通知栏控制卡片；
    // 2. 关闭视频时自动将 MediaSession 归还给音频播放器，保留原音频队列与进度。
    DisposableEffect(sessionBridge) {
        PlaybackService.attachVideoPlayer(sessionBridge.sessionPlayer)
        onDispose {
            PlaybackService.detachVideoPlayer(sessionBridge.sessionPlayer)
        }
    }

    // 先声明 exoPlayer 生命周期释放，保证反序（LIFO）销毁时下方的监听与断点保存先执行、最后再 stop/release
    DisposableEffect(exoPlayer) {
        onDispose {
            exoPlayer.stop()
            exoPlayer.release()
        }
    }

    // 记录一次真实视频尺寸，并监听缓冲/播放/错误状态，避免不支持的视频静默黑屏或卡死
    val latestUseNativeFallback by rememberUpdatedState(useNativeFallback)
    val latestMediaOpenAtMs by rememberUpdatedState(mediaOpenAtMs)
    DisposableEffect(exoPlayer, song.id) {
        var reachedEnd = false
        var firstFrameLogged = false
        var pendingSeekStartMs = 0L
        var totalDroppedFrames = 0L

        val analyticsListener = object : AnalyticsListener {
            override fun onRenderedFirstFrame(
                eventTime: AnalyticsListener.EventTime,
                output: Any,
                renderTimeMs: Long
            ) {
                if (!firstFrameLogged) {
                    firstFrameLogged = true
                    val costMs = SystemClock.elapsedRealtime() - latestMediaOpenAtMs
                    val vFmt = exoPlayer.videoFormat
                    val aFmt = exoPlayer.audioFormat
                    Log.i(
                        VIDEO_PERF_TAG,
                        "flavor=${BuildConfig.PLAYER_FLAVOR} engine=EXO event=first-frame song=${song.id} cost=${costMs}ms " +
                            "v=${vFmt?.sampleMimeType ?: "none"}(${vFmt?.width ?: 0}x${vFmt?.height ?: 0}) " +
                            "a=${aFmt?.sampleMimeType ?: "none"}(ch=${aFmt?.channelCount ?: 0})"
                    )
                }
            }

            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long
            ) {
                totalDroppedFrames += droppedFrames
                if (droppedFrames > 0) {
                    Log.i(
                        VIDEO_PERF_TAG,
                        "flavor=${BuildConfig.PLAYER_FLAVOR} engine=EXO event=dropped-frames song=${song.id} batch=$droppedFrames total=$totalDroppedFrames"
                    )
                }
            }

            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                Log.i(
                    VIDEO_PERF_TAG,
                    "flavor=${BuildConfig.PLAYER_FLAVOR} engine=EXO event=video-decoder song=${song.id} name=$decoderName init=${initializationDurationMs}ms"
                )
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                Log.i(
                    VIDEO_PERF_TAG,
                    "flavor=${BuildConfig.PLAYER_FLAVOR} engine=EXO event=audio-decoder song=${song.id} name=$decoderName init=${initializationDurationMs}ms"
                )
            }
        }
        exoPlayer.addAnalyticsListener(analyticsListener)

        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoResolutionText = "${videoSize.width}×${videoSize.height}"
                }
                Log.d(
                    FULLSCREEN_TAG,
                    "video size=${videoSize.width}x${videoSize.height} par=${videoSize.pixelWidthHeightRatio}"
                )
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                isVideoPlaying = isPlaying
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    pendingSeekStartMs = SystemClock.elapsedRealtime()
                    Log.i(
                        VIDEO_PERF_TAG,
                        "flavor=${BuildConfig.PLAYER_FLAVOR} engine=EXO event=seek-start song=${song.id} targetMs=${newPosition.positionMs}"
                    )
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    playbackError = null
                    if (pendingSeekStartMs > 0L) {
                        val seekCost = SystemClock.elapsedRealtime() - pendingSeekStartMs
                        pendingSeekStartMs = 0L
                        Log.i(
                            VIDEO_PERF_TAG,
                            "flavor=${BuildConfig.PLAYER_FLAVOR} engine=EXO event=seek-ready song=${song.id} cost=${seekCost}ms posMs=${exoPlayer.currentPosition}"
                        )
                    }
                } else if (playbackState == Player.STATE_ENDED) {
                    reachedEnd = true
                    repo.markCompleted(
                        canonicalServerUrl = storageServerUrl,
                        username = username,
                        song = song,
                        playbackContext = latestPlaybackContext,
                        durationMs = exoPlayer.duration.takeIf { it > 0L } ?: song.resolvedDurationMs()
                    )
                    latestOnWatchCompletionChanged?.invoke()
                    val next = latestNextEpisode
                    val selector = latestOnSelectEpisode
                    if (next != null && selector != null) {
                        Toast.makeText(
                            context,
                            "自动连播下一集：${next.title ?: "第 ${latestCurrentIndex + 2} 集"}",
                            Toast.LENGTH_SHORT
                        ).show()
                        selector(next)
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val classified = classifyExoPlaybackError(error)
                Log.e(
                    VIDEO_PERF_TAG,
                    "flavor=${BuildConfig.PLAYER_FLAVOR} engine=EXO event=error song=${song.id} category=${classified.category} code=${error.errorCodeName} cause=${classified.causeDetail}",
                    error
                )
                isBuffering = false
                isVideoPlaying = false
                if (!useNativeFallback && VideoFallbackEngine.SUPPORTS_VLC_FALLBACK && VideoFallbackEngine.shouldFallbackOnError(error)) {
                    Log.w(FULLSCREEN_TAG, "Switching to fallback decoder for song=${song.id}")
                    val metadata = MediaMetadata.Builder()
                        .setTitle(song.title ?: "未知 MV")
                        .setArtist(song.artist ?: "未知艺术家")
                        .setAlbumTitle(song.album ?: "")
                        .build()
                    val placeholderItem = MediaItem.Builder()
                        .setUri(Uri.parse("webmusic://video/${song.id}"))
                        .setMediaId("video_${song.id}")
                        .setMediaMetadata(metadata)
                        .build()
                    exoPlayer.stop()
                    exoPlayer.setMediaItem(placeholderItem)
                    sessionBridge.setFallbackActive(true)
                    playbackError = null
                    nativeError = null
                    isBuffering = true
                    useNativeFallback = true
                } else {
                    playbackError = error
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            runCatching {
                if (!latestUseNativeFallback && !reachedEnd) {
                    val pos = exoPlayer.currentPosition
                    val dur = exoPlayer.duration
                    repo.savePlaybackProgress(
                        canonicalServerUrl = storageServerUrl,
                        username = username,
                        song = song,
                        playbackContext = latestPlaybackContext,
                        positionMs = pos,
                        durationMs = dur
                    )
                    if (VideoWatchRepository.isConsideredCompleted(pos, dur)) {
                        latestOnWatchCompletionChanged?.invoke()
                    } else {
                        latestOnProgressSaved?.invoke()
                    }
                }
            }
            runCatching { exoPlayer.removeListener(listener) }
            runCatching { exoPlayer.removeAnalyticsListener(analyticsListener) }
        }
    }

    // ExoPlayer 播放期间每 10 秒异步节流保存一次观看进度（仅更新本地进度，不触发网络选集拉取）
    LaunchedEffect(exoPlayer, song.id, isVideoPlaying, useNativeFallback) {
        if (!useNativeFallback && isVideoPlaying) {
            while (true) {
                delay(10_000L)
                val pos = exoPlayer.currentPosition
                val dur = exoPlayer.duration
                repo.savePlaybackProgress(
                    canonicalServerUrl = storageServerUrl,
                    username = username,
                    song = song,
                    playbackContext = latestPlaybackContext,
                    positionMs = pos,
                    durationMs = dur
                )
                if (VideoWatchRepository.isConsideredCompleted(pos, dur)) {
                    latestOnWatchCompletionChanged?.invoke()
                } else {
                    latestOnProgressSaved?.invoke()
                }
            }
        }
    }

    LaunchedEffect(playbackSpeed, song.id, exoPlayer) {
        runCatching { exoPlayer.setPlaybackSpeed(playbackSpeed) }
    }

    // 无论横屏全屏还是竖屏播放，只要正在播放且无报错就保持屏幕常亮
    DisposableEffect(isVideoPlaying, playbackError, nativeError, activity) {
        if (isVideoPlaying && playbackError == null && nativeError == null) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose { }
    }

    // 全屏 = 横向 + 隐藏系统栏 + 屏幕常亮。
    // 现在播放器就在 Activity 窗口里，方向与系统栏都直接作用于这个窗口。
    DisposableEffect(isFullscreen, configuration.orientation, configuration.screenWidthDp) {
        var alive = true
        val applySystemUi = {
            if (alive) {
                if (isFullscreen) {
                    markApplied(true)
                    activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    ViewCompat.getWindowInsetsController(composeView)?.apply {
                        // 用户从边缘滑动可以临时唤出系统栏，转瞬后自动再隐藏
                        systemBarsBehavior =
                            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        hide(WindowInsetsCompat.Type.systemBars())
                    }
                } else if (isApplied()) {
                    // 只有真正应用过全屏才回退；首次组合不该动用户既有的屏幕方向
                    markApplied(false)
                    restoreOrientation(activity, originalOrientation, wasPortrait)
                    ViewCompat.getWindowInsetsController(composeView)
                        ?.show(WindowInsetsCompat.Type.systemBars())
                }
                Log.d(
                    FULLSCREEN_TAG,
                    "apply fullscreen=$isFullscreen applied=${isApplied()} " +
                        "orientation=${configuration.orientation}"
                )
            }
        }
        // 首次组合时 view 可能还没 attach，insets controller 会是 null，等一帧再试
        if (composeView.isAttachedToWindow) {
            applySystemUi()
        } else {
            composeView.post { applySystemUi() }
        }
        onDispose { alive = false }
    }

    // 兜底：播放器真的被销毁时清掉系统栏与常亮
    DisposableEffect(Unit) {
        onDispose {
            if (!isFullscreen && isApplied()) {
                markApplied(false)
                restoreOrientation(activity, originalOrientation, wasPortrait)
            }
            ViewCompat.getWindowInsetsController(composeView)
                ?.show(WindowInsetsCompat.Type.systemBars())
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            Log.d(FULLSCREEN_TAG, "dispose song=${song.id} fullscreen=$isFullscreen applied=${isApplied()}")
        }
    }

    // 返回键：全屏时先退出全屏，再按才关闭播放器（原来由 Dialog 的 onDismissRequest 兜住，
    // 现在播放器是 Activity 里的浮层，得自己接管返回）
    BackHandler(enabled = true) {
        when {
            showEpisodeSheet -> showEpisodeSheet = false
            showInfoHud -> showInfoHud = false
            isFullscreen -> isFullscreen = false
            else -> handleDismiss()
        }
    }

    // 画面一律按视频原始比例显示（media3 PlayerView 默认的 RESIZE_MODE_FIT），
    // 不做裁剪或拉伸：20:9 屏幕看 16:9 视频左右留下的黑边属于正常比例留白，不额外处理。
    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(1f)
            .background(Color.Black)
    ) {
        // 视频渲染器视图：Full 变体保留 LibVLC 兜底；Lite 变体全程纯 Media3 + FFmpeg 音频扩展
        if (useNativeFallback && VideoFallbackEngine.SUPPORTS_VLC_FALLBACK) {
            VideoFallbackEngine.FallbackVideoPlayerView(
                song = song,
                serverUrl = serverUrl,
                storageServerUrl = storageServerUrl,
                username = username,
                token = token,
                localFilePath = localFilePath,
                playbackContext = latestPlaybackContext,
                watchRepository = repo,
                startFromBeginning = startFromBeginning,
                retryTrigger = retryTrigger,
                playbackSpeed = playbackSpeed,
                sessionBridge = sessionBridge,
                onBufferingChanged = { isBuffering = it },
                onPlayingChanged = { isVideoPlaying = it },
                onVideoSizeKnown = { w, h ->
                    if (w > 0 && h > 0) {
                        videoResolutionText = "${w}×${h}"
                    }
                },
                onControlsVisibilityChanged = { visible ->
                    fullscreenControlsVisible = visible
                },
                onProgressSaved = { latestOnProgressSaved?.invoke() },
                onWatchCompletionChanged = { latestOnWatchCompletionChanged?.invoke() },
                onEnded = {
                    val next = latestNextEpisode
                    val selector = latestOnSelectEpisode
                    if (next != null && selector != null) {
                        Toast.makeText(
                            context,
                            "自动连播下一集：${next.title ?: "第 ${latestCurrentIndex + 2} 集"}",
                            Toast.LENGTH_SHORT
                        ).show()
                        selector(next)
                    }
                },
                onError = { msg ->
                    isBuffering = false
                    isVideoPlaying = false
                    nativeError = msg
                },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner, exoPlayer) {
                var wasStopped = false
                val observer = LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_STOP -> wasStopped = true
                        Lifecycle.Event.ON_START -> {
                            if (wasStopped) {
                                wasStopped = false
                                exoPlayerView?.let { view ->
                                    // 锁屏重新亮屏后重绑 Surface 并刷新当前帧，防止 SurfaceView 黑屏
                                    view.player = null
                                    view.player = exoPlayer
                                    if (!exoPlayer.isPlaying && exoPlayer.currentPosition > 0L) {
                                        exoPlayer.seekTo(exoPlayer.currentPosition)
                                    }
                                }
                            }
                        }
                        else -> Unit
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = exoPlayer
                        useController = true
                        setShowNextButton(false)
                        setShowPreviousButton(false)
                        controllerAutoShow = true
                        controllerShowTimeoutMs = 3500
                        setControllerVisibilityListener(
                            PlayerView.ControllerVisibilityListener { visibility ->
                                fullscreenControlsVisible = (visibility == android.view.View.VISIBLE)
                            }
                        )
                        exoPlayerView = this
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        val classifiedError: ClassifiedVideoError? = remember(playbackError, nativeError) {
            when {
                nativeError != null -> ClassifiedVideoError(
                    category = com.maifeipin.webmusic.ui.video.player.VideoErrorCategory.UNKNOWN,
                    headline = "视频播放失败",
                    message = nativeError!!
                )
                playbackError != null -> classifyExoPlaybackError(playbackError!!)
                else -> null
            }
        }
        if (isBuffering && classifiedError == null) {
            CircularProgressIndicator(
                color = GreenPrimary,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        if (classifiedError != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 32.dp)
                    .background(Color.Black.copy(alpha = 0.85f), RoundedCornerShape(16.dp))
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.ErrorOutline,
                    contentDescription = null,
                    tint = Color(0xFFFF6B6B),
                    modifier = Modifier.size(44.dp)
                )
                Text(
                    text = classifiedError.headline,
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = classifiedError.message,
                    color = Color.LightGray,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
                classifiedError.codeLabel?.let { codeLabel ->
                    Text(
                        text = "错误代码：$codeLabel",
                        color = Color.Gray,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center
                    )
                }
                classifiedError.causeDetail?.let { causeDetail ->
                    Text(
                        text = causeDetail,
                        color = Color.Gray,
                        fontSize = 11.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(top = 4.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            playbackError = null
                            nativeError = null
                            isBuffering = true
                            retryTrigger++
                        },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("重试")
                    }
                    Button(
                        onClick = {
                            exoPlayer.pause()
                            scope.launch {
                                openInExternalPlayer(
                                    context = context,
                                    song = song,
                                    serverUrl = serverUrl,
                                    token = token,
                                    localFilePath = localFilePath
                                )
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = GreenPrimary,
                            contentColor = Color.Black
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Default.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("外部播放器打开")
                    }
                }
            }
        }

        if (!isFullscreen) {
            // 顶部两行信息与控制栏：第一行保留完整标题宽度，第二行放选集/切集/倍速胶囊，避免小屏挤压标题为 0 宽
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(Color.Black.copy(alpha = 0.65f))
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = handleDismiss) {
                        Icon(
                            imageVector = Icons.Default.ArrowBack,
                            contentDescription = "返回",
                            tint = Color.White
                        )
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 4.dp)
                    ) {
                        Text(
                            text = song.title ?: "未知 MV",
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val subtitleText = remember(currentIndex, effectivePlaylist.size, song.artist, song.album) {
                            formatVideoPlayerSubtitle(
                                currentIndex = currentIndex,
                                playlistSize = effectivePlaylist.size,
                                artist = song.artist,
                                album = song.album
                            )
                        }
                        if (subtitleText.isNotEmpty()) {
                            Text(
                                text = subtitleText,
                                color = Color.LightGray,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    IconButton(
                        onClick = {
                            exoPlayer.pause()
                            scope.launch {
                                openInExternalPlayer(
                                    context = context,
                                    song = song,
                                    serverUrl = serverUrl,
                                    token = token,
                                    localFilePath = localFilePath
                                )
                            }
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Default.OpenInNew,
                            contentDescription = "外部播放器打开",
                            tint = Color.White
                        )
                    }

                    IconButton(onClick = { isFullscreen = true }) {
                        Icon(
                            imageVector = Icons.Default.Fullscreen,
                            contentDescription = "全屏",
                            tint = Color.White
                        )
                    }
                }

                // 第二行：切集、选集、倍速、信息、内核/离线状态胶囊（支持横向滚动，防止小屏溢出折行）
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(start = 8.dp, end = 8.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (effectivePlaylist.size > 1 && onSelectEpisode != null) {
                        Surface(
                            color = Color.White.copy(alpha = if (previousEpisode != null) 0.14f else 0.06f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.clickable(enabled = previousEpisode != null) {
                                previousEpisode?.let(onSelectEpisode)
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.SkipPrevious,
                                    contentDescription = "上一集",
                                    tint = if (previousEpisode != null) Color.White else Color.White.copy(alpha = 0.35f),
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(2.dp))
                                Text(
                                    text = "上一集",
                                    color = if (previousEpisode != null) Color.White else Color.White.copy(alpha = 0.35f),
                                    fontSize = 11.sp
                                )
                            }
                        }

                        Surface(
                            color = Color.White.copy(alpha = if (nextEpisode != null) 0.14f else 0.06f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.clickable(enabled = nextEpisode != null) {
                                nextEpisode?.let(onSelectEpisode)
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.SkipNext,
                                    contentDescription = "下一集",
                                    tint = if (nextEpisode != null) Color.White else Color.White.copy(alpha = 0.35f),
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(2.dp))
                                Text(
                                    text = "下一集",
                                    color = if (nextEpisode != null) Color.White else Color.White.copy(alpha = 0.35f),
                                    fontSize = 11.sp
                                )
                            }
                        }

                        Surface(
                            color = GreenPrimary.copy(alpha = 0.2f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.clickable {
                                episodeDrawerTab = 0
                                showEpisodeSheet = true
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlaylistPlay,
                                    contentDescription = "选集",
                                    tint = GreenPrimary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                Text(
                                    text = "选集 ${currentIndex + 1}/${effectivePlaylist.size}",
                                    color = GreenPrimary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    } else if (recentVideos.isNotEmpty() && onSelectEpisode != null) {
                        Surface(
                            color = Color.White.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.clickable {
                                episodeDrawerTab = 1
                                showEpisodeSheet = true
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlaylistPlay,
                                    contentDescription = "最近播放",
                                    tint = Color.White,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                Text(
                                    text = "最近 (${recentVideos.size})",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }

                    // 倍速切换胶囊（1.0x -> 1.25x -> 1.5x -> 2.0x -> 0.75x）
                    Surface(
                        color = if (playbackSpeed != 1.0f) GreenPrimary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.clickable {
                            val idx = speedOptions.indexOfFirst { it == playbackSpeed }
                            playbackSpeed = speedOptions[(idx + 1) % speedOptions.size]
                        }
                    ) {
                        Text(
                            text = if (playbackSpeed % 1f == 0f) "${playbackSpeed.toInt()}.0x" else "${playbackSpeed}x",
                            color = if (playbackSpeed != 1.0f) GreenPrimary else Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }

                    // 元数据透明画布开关
                    Surface(
                        color = if (showInfoHud) GreenPrimary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.clickable { showInfoHud = !showInfoHud }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = "视频信息",
                                tint = if (showInfoHud) GreenPrimary else Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = "信息",
                                color = if (showInfoHud) GreenPrimary else Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    if (useNativeFallback) {
                        Surface(
                            color = Color.White.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = "VLC 内核",
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    if (!localFilePath.isNullOrEmpty() && File(localFilePath).exists()) {
                        Surface(
                            color = GreenPrimary.copy(alpha = 0.2f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = "已离线",
                                color = GreenPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
        } else if (fullscreenControlsVisible || showEpisodeSheet || showInfoHud) {
            // 全屏时右上角按钮与底部进度条同步自动隐藏，点击画面随控制栏一起唤回
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .displayCutoutPadding()
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if ((effectivePlaylist.size > 1 || recentVideos.isNotEmpty()) && onSelectEpisode != null) {
                    if (nextEpisode != null) {
                        IconButton(
                            onClick = { onSelectEpisode(nextEpisode) },
                            modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Default.SkipNext,
                                contentDescription = "下一集",
                                tint = Color.White
                            )
                        }
                    }
                    IconButton(
                        onClick = {
                            episodeDrawerTab = if (effectivePlaylist.size > 1) 0 else 1
                            showEpisodeSheet = true
                        },
                        modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlaylistPlay,
                            contentDescription = "选集与最近播放",
                            tint = Color.White
                        )
                    }
                }
                IconButton(
                    onClick = { showInfoHud = !showInfoHud },
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = "视频信息",
                        tint = if (showInfoHud) GreenPrimary else Color.White
                    )
                }
                IconButton(
                    onClick = { isFullscreen = false },
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Default.FullscreenExit,
                        contentDescription = "退出全屏",
                        tint = Color.White
                    )
                }
            }
        }

        // 元数据透明画布（按需开关，不打断播放：展示类别 Tag、路径、分辨率、体积、链路与内核）
        if (showInfoHud) {
            val isLocalOffline = !localFilePath.isNullOrEmpty() && File(localFilePath).exists()
            val isIntranetRoute = !isLocalOffline && serverUrl.trimEnd('/') != storageServerUrl.trimEnd('/')
            val routeLabel = when {
                isLocalOffline -> "本地离线"
                isIntranetRoute -> "内网直连 (${serverUrl.removePrefix("http://").removePrefix("https://")})"
                else -> "公网 (${serverUrl.removePrefix("https://").removePrefix("http://")})"
            }
            val sizeLabel = song.sizeBytes?.takeIf { it > 0L }?.let { bytes ->
                when {
                    bytes >= 1024L * 1024L * 1024L -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
                    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
                    else -> "%.0f KB".format(bytes / 1024.0)
                }
            }
            val dirName = VideoEpisodeSorter.parentDirectoryOf(song.filePath)
            val extLabel = song.filePath?.substringAfterLast('.', "")?.uppercase()?.takeIf { it.length in 2..5 }
            Surface(
                color = Color(0xB8101010),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(
                        start = 14.dp,
                        end = 14.dp,
                        top = if (isFullscreen) 14.dp else 108.dp
                    )
                    .widthIn(max = 360.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "视频元数据",
                            color = GreenPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "关闭信息",
                            tint = Color.LightGray,
                            modifier = Modifier
                                .size(18.dp)
                                .clickable { showInfoHud = false }
                        )
                    }
                    val tags = buildList {
                        song.genre?.takeIf { it.isNotBlank() }?.let { add(it) }
                        extLabel?.let { add(it) }
                        videoResolutionText?.let { add(it) }
                        sizeLabel?.let { add(it) }
                    }
                    if (tags.isNotEmpty()) {
                        Text(
                            text = "标签：${tags.joinToString(" • ")}",
                            color = Color.White,
                            fontSize = 11.sp
                        )
                    }
                    if (!song.album.isNullOrBlank()) {
                        Text(
                            text = "合集：${song.album}${if (effectivePlaylist.size > 1) "（第 ${currentIndex + 1}/${effectivePlaylist.size} 集）" else ""}",
                            color = Color.LightGray,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = "位置：${song.filePath ?: dirName ?: "未知路径"}",
                        color = Color.LightGray,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "链路：$routeLabel",
                        color = Color.LightGray,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "内核：${if (useNativeFallback) "LibVLC" else "ExoPlayer"} • 倍速 ${if (playbackSpeed % 1f == 0f) "${playbackSpeed.toInt()}.0x" else "${playbackSpeed}x"}",
                        color = Color.LightGray,
                        fontSize = 11.sp
                    )
                }
            }
        }

        // 同目录选集 + 最近播放双标签抽屉浮层（竖屏/横屏全屏均可用）
        if (showEpisodeSheet && (effectivePlaylist.size > 1 || recentVideos.isNotEmpty()) && onSelectEpisode != null) {
            val activeTab = if (effectivePlaylist.size <= 1) 1 else episodeDrawerTab
            val listState = rememberLazyListState(initialFirstVisibleItemIndex = currentIndex.coerceAtLeast(0))
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { showEpisodeSheet = false }
            ) {
                Surface(
                    color = Color(0xEE181818),
                    shape = RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp),
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .fillMaxWidth(if (isFullscreen) 0.48f else 0.84f)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {}
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .navigationBarsPadding()
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (effectivePlaylist.size > 1) {
                                    Surface(
                                        color = if (activeTab == 0) GreenPrimary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.clickable { episodeDrawerTab = 0 }
                                    ) {
                                        Text(
                                            text = "选集 (${currentIndex + 1}/${effectivePlaylist.size})",
                                            color = if (activeTab == 0) GreenPrimary else Color.LightGray,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                                Surface(
                                    color = if (activeTab == 1) GreenPrimary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.clickable { episodeDrawerTab = 1 }
                                ) {
                                    Text(
                                        text = "最近播放 (${recentVideos.size})",
                                        color = if (activeTab == 1) GreenPrimary else Color.LightGray,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                    )
                                }
                            }
                            IconButton(onClick = { showEpisodeSheet = false }) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "关闭抽屉",
                                    tint = Color.White
                                )
                            }
                        }
                        if (activeTab == 0) {
                            VideoEpisodeSorter.parentDirectoryOf(song.filePath)?.substringAfterLast('/')?.let { dirName ->
                                Text(
                                    text = dirName,
                                    color = Color.Gray,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(bottom = 6.dp)
                                )
                            }
                            LazyColumn(
                                state = listState,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                itemsIndexed(effectivePlaylist, key = { _, item -> item.id }) { idx, ep ->
                                    val isCurrent = ep.id == song.id
                                    val badge = remember(ep.id, ep.filePath, ep.title) {
                                        VideoEpisodeSorter.extractEpisodeKey(ep.filePath, ep.title).badge ?: "#${idx + 1}"
                                    }
                                    Surface(
                                        color = if (isCurrent) GreenPrimary.copy(alpha = 0.2f) else Color.White.copy(alpha = 0.06f),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                showEpisodeSheet = false
                                                if (!isCurrent) {
                                                    onSelectEpisode(ep)
                                                }
                                            }
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Surface(
                                                color = if (isCurrent) GreenPrimary else Color.White.copy(alpha = 0.14f),
                                                shape = RoundedCornerShape(6.dp)
                                            ) {
                                                Text(
                                                    text = badge,
                                                    color = if (isCurrent) Color.Black else Color.White,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                            Spacer(modifier = Modifier.width(10.dp))
                                            Text(
                                                text = ep.title ?: VideoEpisodeSorter.baseNameOf(ep.filePath, null),
                                                color = if (isCurrent) GreenPrimary else Color.White,
                                                fontSize = 13.sp,
                                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Spacer(modifier = Modifier.height(6.dp))
                            if (recentVideos.isEmpty()) {
                                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    Text("暂无最近观看记录", color = Color.Gray, fontSize = 13.sp)
                                }
                            } else {
                                LazyColumn(
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    itemsIndexed(recentVideos, key = { _, item -> "recent_${item.mediaId}" }) { _, entry ->
                                        val isCurrent = entry.mediaId == song.id
                                        val savedPos = if (entry.status == PersistedWatchStatus.IN_PROGRESS) entry.positionMs else 0L
                                        Surface(
                                            color = if (isCurrent) GreenPrimary.copy(alpha = 0.2f) else Color.White.copy(alpha = 0.06f),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    showEpisodeSheet = false
                                                    if (!isCurrent) {
                                                        if (onSelectRecent != null) {
                                                            onSelectRecent(entry)
                                                        } else {
                                                            onSelectEpisode(entry.toMediaFileDto())
                                                        }
                                                    }
                                                }
                                        ) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                                verticalArrangement = Arrangement.spacedBy(3.dp)
                                            ) {
                                                Text(
                                                    text = entry.title,
                                                    color = if (isCurrent) GreenPrimary else Color.White,
                                                    fontSize = 13.sp,
                                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                val subText = buildString {
                                                    when {
                                                        isCurrent -> append("正在播放")
                                                        entry.status == PersistedWatchStatus.COMPLETED -> append("✓ 已看完")
                                                        savedPos > 0L -> append("上次看到 ${VideoProgressStore.formatPosition(savedPos)}")
                                                        else -> append("从头播放")
                                                    }
                                                    if (entry.contextRecursive) append(" • 跨季连播")
                                                    entry.genre?.takeIf { it.isNotBlank() }?.let { append(" • $it") }
                                                }
                                                Text(
                                                    text = subText,
                                                    color = if ((savedPos > 0L || entry.status == PersistedWatchStatus.COMPLETED) && !isCurrent) GreenPrimary else Color.Gray,
                                                    fontSize = 11.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val FULLSCREEN_TAG = "MvFullscreen"

/**
 * MV 播放器的全屏状态，挂在 Activity 作用域上。
 *
 * 播放器已经是 Activity 里的浮层，正常旋转不会丢状态；但 Activity 重建、进程恢复之类的情形
 * 仍可能让 `remember` 归零，那会让「刚进全屏就自己退出来」再次出现。ViewModel 跟随 Activity，
 * 换曲时才重置。
 */
class MvFullscreenState : ViewModel() {
    val isFullscreen = mutableStateOf(false)

    /** 是否已经把全屏效果应用到系统，用来区分「退出全屏」和「首次组合」 */
    var applied: Boolean = false

    /** 上一次绑定的曲目，换曲时才重置全屏 */
    var songId: Int = Int.MIN_VALUE
}

/** 顺着 ContextWrapper 链向上找到宿主 Activity（Compose 的 context 只是层包装）。 */
private fun Context.findHostActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

/**
 * 恢复进入播放器前的屏幕方向。
 *
 * 若原值是一个明确方向，直接写回即可。麻烦的是 `SCREEN_ORIENTATION_UNSPECIFIED`：
 * 实测一加 / ColorOS 14（Android 14）上，把请求值从强制横屏改回 UNSPECIFIED **不会**
 * 触发方向重新评估 —— dumpsys 里 `requestedOrientation` 已经是 UNSPECIFIED，
 * 屏幕却一直停在横屏。换成 `SENSOR` 也一样，因为传感器静止时系统不会给出新建议。
 *
 * 所以这里先写一个**明确**方向，让系统立刻转回 [wasPortrait] 对应的方向；
 * 等布局稳定后再恢复 UNSPECIFIED，把自动旋转的选择权交还用户
 * （此时方向已经对了，UNSPECIFIED 不会再把它掰回去）。
 */
private fun restoreOrientation(activity: Activity?, original: Int, wasPortrait: Boolean) {
    activity ?: return
    if (original != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
        activity.requestedOrientation = original
        return
    }
    val forced = if (wasPortrait) {
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    } else {
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    }
    activity.requestedOrientation = forced
    activity.window?.decorView?.postDelayed({
        // 期间用户可能又点了全屏，只有值仍是我们设的那个才交还控制权
        if (activity.requestedOrientation == forced) {
            activity.requestedOrientation = original
        }
    }, ORIENTATION_SETTLE_MS)
}

private const val ORIENTATION_SETTLE_MS = 400L
