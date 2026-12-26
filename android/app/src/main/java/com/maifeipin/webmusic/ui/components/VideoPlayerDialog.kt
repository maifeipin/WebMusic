package com.maifeipin.webmusic.ui.components

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.ParcelFileDescriptor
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
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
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
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.AdtsExtractor
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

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

    val vlcBridgePlayer = remember(exoPlayer) { VlcSessionBridgePlayer(exoPlayer) }

    LaunchedEffect(song.id, localFilePath, retryTrigger) {
        playbackError = null
        nativeError = null
        isBuffering = true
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
        // .avi / .flv 等 ExoPlayer 原生不支持的容器直接走内置 LibVLC，避免先报错再切换的等待
        if (isVlcPreferredFormat(localFilePath ?: song.filePath)) {
            exoPlayer.stop()
            // 仅注入单条目 Timeline 与元数据（不调用 prepare），供 PlaybackService 的 MediaSession 渲染锁屏卡片
            exoPlayer.setMediaItem(placeholderItem)
            vlcBridgePlayer.setVlcMode(true)
            useNativeFallback = true
            return@LaunchedEffect
        }
        vlcBridgePlayer.setVlcMode(false)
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
    DisposableEffect(vlcBridgePlayer) {
        PlaybackService.attachVideoPlayer(vlcBridgePlayer)
        onDispose {
            PlaybackService.detachVideoPlayer(vlcBridgePlayer)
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
    DisposableEffect(exoPlayer, song.id) {
        var reachedEnd = false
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

            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    playbackError = null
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
                Log.e(FULLSCREEN_TAG, "video playback error: ${error.errorCodeName}", error)
                isBuffering = false
                isVideoPlaying = false
                if (!useNativeFallback && shouldFallbackToVlc(error)) {
                    Log.w(FULLSCREEN_TAG, "Switching to LibVLC fallback for song=${song.id}")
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
                    vlcBridgePlayer.setVlcMode(true)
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
        // 视频渲染器视图：.avi/.flv 等直走 LibVLC；其余优先 ExoPlayer，遇到编码/容器异常自动切 LibVLC
        if (useNativeFallback) {
            VlcVideoPlayerView(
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
                bridgePlayer = vlcBridgePlayer,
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

        val activeErrorMessage = nativeError ?: playbackError?.let { formatPlaybackErrorMessage(it) }
        if (isBuffering && activeErrorMessage == null) {
            CircularProgressIndicator(
                color = GreenPrimary,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        if (activeErrorMessage != null) {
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
                    text = "视频播放失败",
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = activeErrorMessage,
                    color = Color.LightGray,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
                playbackError?.let { error ->
                    Text(
                        text = "错误代码：${error.errorCodeName}",
                        color = Color.Gray,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center
                    )
                    val causeDetail = remember(error) { formatPlaybackErrorCause(error) }
                    if (causeDetail.isNotEmpty()) {
                        Text(
                            text = causeDetail,
                            color = Color.Gray,
                            fontSize = 11.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                    }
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

/** 将 Media3 PlaybackException 映射为简洁可读的中文错误提示。 */
private fun formatPlaybackErrorMessage(error: PlaybackException): String {
    return when (error.errorCode) {
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ->
            "当前视频封装或编码格式不受内置播放器支持，可尝试使用外部播放器（如 VLC / MX Player）打开。"

        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
            "视频流请求失败或网络超时，请检查网络连接后重试。"

        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
            "视频文件不存在或暂无访问权限。"

        else -> error.localizedMessage ?: "播放遇到未知异常，可尝试重试或使用外部播放器打开。"
    }
}

/** 提取底层异常原因（如 SocketTimeoutException / HttpDataSourceException），方便无 ADB 时直接排查。 */
private fun formatPlaybackErrorCause(error: PlaybackException): String {
    val root = generateSequence<Throwable>(error) { it.cause }.lastOrNull()
    if (root == null || root === error) return ""
    val name = root.javaClass.simpleName
    val msg = root.message?.takeIf { it.isNotBlank() }
    return if (msg != null) "$name: $msg" else name
}

/** 根据文件路径后缀推断视频 MIME 类型，用于拉起外部播放器。 */
private fun resolveVideoMimeType(filePath: String?): String {
    val ext = filePath?.substringAfterLast('.', "")?.lowercase() ?: ""
    return when (ext) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "flv" -> "video/x-flv"
        "ts" -> "video/mp2t"
        else -> "video/*"
    }
}

/**
 * 申请单曲目、短时效、受主会话吊销约束的签名流票据（避免把主会话 Bearer Token 暴露到 URL / 外部播放器 Intent）。
 */
private suspend fun resolveScopedStreamUrl(
    serverUrl: String,
    mediaId: Int,
    token: String?
): Result<String> {
    val base = "${serverUrl.trimEnd('/')}/api/media/stream/$mediaId"
    if (token.isNullOrBlank()) {
        return Result.failure(IllegalStateException("尚未登录，无法播放远端视频"))
    }
    return try {
        val res = withContext(Dispatchers.IO) {
            WebMusicNetwork.createApi(serverUrl, token, readTimeoutSeconds = 15).createStreamTicket(mediaId)
        }
        if (res.ticket.isBlank()) {
            Result.failure(IllegalStateException("服务端未返回有效流媒体票据"))
        } else {
            Result.success("$base?stream_ticket=${Uri.encode(res.ticket)}")
        }
    } catch (ex: Exception) {
        Result.failure(ex)
    }
}

/** 构造本地 FileProvider URI 或带单曲目签名票据的远端流地址，交由系统/第三方播放器打开。 */
private suspend fun openInExternalPlayer(
    context: Context,
    song: MediaFileDto,
    serverUrl: String,
    token: String?,
    localFilePath: String?
) {
    val mimeType = resolveVideoMimeType(localFilePath ?: song.filePath)
    val uri = if (!localFilePath.isNullOrEmpty()) {
        val trimmed = localFilePath.trim()
        if (trimmed.startsWith("content://")) {
            Uri.parse(trimmed)
        } else {
            val file = File(trimmed.removePrefix("file://"))
            try {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            } catch (ex: IllegalArgumentException) {
                Log.w(FULLSCREEN_TAG, "FileProvider failed for $trimmed, fallback to stream", ex)
                null
            }
        }
    } else {
        null
    } ?: run {
        val resolved = resolveScopedStreamUrl(serverUrl, song.id, token)
        val url = resolved.getOrElse { err ->
            Log.e(FULLSCREEN_TAG, "Failed to obtain scoped stream ticket for external player", err)
            Toast.makeText(context, "获取视频播放票据失败：${err.message ?: "请重新登录"}", Toast.LENGTH_SHORT).show()
            return
        }
        Uri.parse(url)
    }

    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mimeType)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(Intent.createChooser(intent, "选择视频播放器"))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "未找到可用的外部视频播放器", Toast.LENGTH_SHORT).show()
    } catch (ex: Exception) {
        Log.e(FULLSCREEN_TAG, "Failed to launch external player", ex)
        Toast.makeText(context, "无法打开外部播放器：${ex.message ?: "未知错误"}", Toast.LENGTH_SHORT).show()
    }
}

/** 判断文件扩展名是否属于 ExoPlayer 原生不支持、应直接交由 LibVLC 播放的容器格式。 */
private fun isVlcPreferredFormat(filePath: String?): Boolean {
    val ext = filePath?.substringAfterLast('.', "")?.lowercase() ?: ""
    return ext in setOf("avi", "flv", "wmv", "rmvb", "rm", "vob", "mpg", "mpeg", "divx", "asf")
}

/** 判断 ExoPlayer 异常是否属于解码/封装/渲染兼容性问题，适合自动切换至 LibVLC 兜底。 */
private fun shouldFallbackToVlc(error: PlaybackException): Boolean {
    return when (error.errorCode) {
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_UNSPECIFIED -> true
        else -> false
    }
}

/**
 * 基于 LibVLC 的全能视频兜底播放器：
 * 内置完整 FFmpeg 解复用与软/硬解能力，通吃 .avi / .mkv / .ts / .flv 等冷门容器与编码。
 */
@Composable
private fun VlcVideoPlayerView(
    song: MediaFileDto,
    serverUrl: String,
    storageServerUrl: String,
    username: String?,
    token: String?,
    localFilePath: String?,
    playbackContext: VideoPlaybackContext,
    watchRepository: VideoWatchRepository,
    startFromBeginning: Boolean,
    retryTrigger: Int,
    playbackSpeed: Float,
    bridgePlayer: VlcSessionBridgePlayer,
    onBufferingChanged: (Boolean) -> Unit,
    onPlayingChanged: (Boolean) -> Unit,
    onVideoSizeKnown: (Int, Int) -> Unit = { _, _ -> },
    onControlsVisibilityChanged: (Boolean) -> Unit = {},
    onProgressSaved: () -> Unit = {},
    onWatchCompletionChanged: () -> Unit = {},
    onEnded: () -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var isPlaying by remember { mutableStateOf(false) }
    var isBufferingLocal by remember { mutableStateOf(true) }
    var showControls by remember { mutableStateOf(true) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var isSeeking by remember { mutableStateOf(false) }
    var savedVideoTrackId by remember { mutableIntStateOf(-1) }
    var surfaceEpoch by remember { mutableIntStateOf(0) }
    var remoteTicketUrl by remember(song.id, localFilePath, retryTrigger, serverUrl, token) {
        mutableStateOf<String?>(null)
    }

    LaunchedEffect(song.id, localFilePath, retryTrigger, serverUrl, token) {
        if (!localFilePath.isNullOrEmpty()) {
            remoteTicketUrl = null
            return@LaunchedEffect
        }
        isBufferingLocal = true
        onBufferingChanged(true)
        val resolved = resolveScopedStreamUrl(serverUrl, song.id, token)
        resolved.onSuccess { url ->
            remoteTicketUrl = url
        }.onFailure { err ->
            Log.e(FULLSCREEN_TAG, "Failed to obtain stream ticket for LibVLC song=${song.id}", err)
            isBufferingLocal = false
            onBufferingChanged(false)
            onError("获取视频流票据失败：${err.message ?: "请检查登录状态"}")
        }
    }

    val libVlc = remember {
        LibVLC(
            context.applicationContext,
            arrayListOf(
                "--no-drop-late-frames",
                "--no-skip-frames",
                "--network-caching=1500"
            )
        )
    }
    val vlcPlayer = remember(libVlc) { VlcMediaPlayer(libVlc) }
    val hostView = LocalView.current
    val latestOnEnded by rememberUpdatedState(onEnded)
    val latestPlaybackSpeed by rememberUpdatedState(playbackSpeed)
    LaunchedEffect(playbackSpeed, song.id, vlcPlayer) {
        runCatching { vlcPlayer.rate = playbackSpeed }
    }

    LaunchedEffect(showControls) {
        onControlsVisibilityChanged(showControls)
    }
    LaunchedEffect(showControls, isPlaying) {
        if (showControls && isPlaying) {
            delay(3500)
            showControls = false
        }
    }

    // 绑定锁屏 MediaSession 控制指令到 LibVLC，并在熄屏/解锁时妥善解绑与重建 Surface
    DisposableEffect(lifecycleOwner, vlcPlayer, bridgePlayer) {
        bridgePlayer.onPlayPauseCommand = { shouldPlay ->
            if (shouldPlay) {
                if (!vlcPlayer.isPlaying) vlcPlayer.play()
            } else {
                if (vlcPlayer.isPlaying) vlcPlayer.pause()
            }
        }
        bridgePlayer.onSeekCommand = { targetMs ->
            val safePos = targetMs.coerceAtLeast(0L)
            positionMs = safePos
            vlcPlayer.time = safePos
            bridgePlayer.updateVlcState(
                isPlaying = isPlaying,
                isBuffering = isBufferingLocal,
                positionMs = safePos,
                durationMs = durationMs,
                notifyTimeline = false
            )
        }

        var wasStopped = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    // 熄屏时 SurfaceView 会被系统销毁：先记住当前视频轨并主动解绑视图，
                    // 让 LibVLC 在后台继续输出音频流并响应锁屏控制，避免持有失效 Surface
                    val curTrack = runCatching { vlcPlayer.videoTrack }.getOrDefault(-1)
                    if (curTrack != -1) {
                        savedVideoTrackId = curTrack
                    }
                    wasStopped = true
                    runCatching { vlcPlayer.detachViews() }
                }
                Lifecycle.Event.ON_START -> {
                    if (wasStopped) {
                        wasStopped = false
                        // 解锁回前台后递增 surfaceEpoch，重建全新的 VLCVideoLayout 并恢复视频轨与画面帧
                        surfaceEpoch++
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            bridgePlayer.onPlayPauseCommand = null
            bridgePlayer.onSeekCommand = null
        }
    }

    // 绑定事件监听并加载媒体（本地文件 / content:// / 带单曲目签名票据的远端流）
    DisposableEffect(song.id, localFilePath, remoteTicketUrl, retryTrigger, vlcPlayer) {
        if (localFilePath.isNullOrEmpty() && remoteTicketUrl.isNullOrBlank()) {
            return@DisposableEffect onDispose { }
        }
        var pfd: ParcelFileDescriptor? = null
        val initialResumeMs = if (startFromBeginning) 0L else watchRepository.getSavedResumePositionMs(storageServerUrl, username, song.id)
        var restoredInitialSeek = false
        var lastSavedWallMs = 0L
        var endedReached = false
        isBufferingLocal = true
        onBufferingChanged(true)
        durationMs = 0L
        positionMs = 0L
        isPlaying = false
        bridgePlayer.updateVlcState(
            isPlaying = false,
            isBuffering = true,
            positionMs = 0L,
            durationMs = 0L,
            notifyTimeline = true
        )

        vlcPlayer.setEventListener { event ->
            when (event.type) {
                VlcMediaPlayer.Event.Opening -> {
                    isBufferingLocal = true
                    onBufferingChanged(true)
                    bridgePlayer.updateVlcState(isPlaying, true, positionMs, durationMs, false)
                }
                VlcMediaPlayer.Event.Buffering -> {
                    val buffering = event.buffering < 100f
                    isBufferingLocal = buffering
                    onBufferingChanged(buffering)
                    bridgePlayer.updateVlcState(isPlaying, buffering, positionMs, durationMs, false)
                }
                VlcMediaPlayer.Event.Playing -> {
                    isPlaying = true
                    isBufferingLocal = false
                    onPlayingChanged(true)
                    onBufferingChanged(false)
                    val curTrack = runCatching { vlcPlayer.videoTrack }.getOrDefault(-1)
                    if (curTrack != -1) {
                        savedVideoTrackId = curTrack
                    }
                    runCatching {
                        vlcPlayer.currentVideoTrack?.let { vt ->
                            if (vt.width > 0 && vt.height > 0) {
                                onVideoSizeKnown(vt.width, vt.height)
                            }
                        }
                    }
                    var timelineChanged = false
                    if (vlcPlayer.length > 0 && vlcPlayer.length != durationMs) {
                        durationMs = vlcPlayer.length
                        timelineChanged = true
                    }
                    if (!restoredInitialSeek && initialResumeMs > 0L) {
                        restoredInitialSeek = true
                        vlcPlayer.time = initialResumeMs
                        positionMs = initialResumeMs
                        hostView.post {
                            Toast.makeText(
                                context,
                                "已续播至 ${VideoProgressStore.formatPosition(initialResumeMs)}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    bridgePlayer.updateVlcState(true, false, positionMs, durationMs, timelineChanged)
                }
                VlcMediaPlayer.Event.Paused,
                VlcMediaPlayer.Event.Stopped -> {
                    isPlaying = false
                    onPlayingChanged(false)
                    bridgePlayer.updateVlcState(false, isBufferingLocal, positionMs, durationMs, false)
                }
                VlcMediaPlayer.Event.EndReached -> {
                    endedReached = true
                    watchRepository.markCompleted(
                        canonicalServerUrl = storageServerUrl,
                        username = username,
                        song = song,
                        playbackContext = playbackContext,
                        durationMs = durationMs.takeIf { it > 0L } ?: song.resolvedDurationMs()
                    )
                    isPlaying = false
                    onPlayingChanged(false)
                    showControls = true
                    bridgePlayer.updateVlcState(false, false, durationMs, durationMs, false)
                    // 投递到下一帧主线程执行切集，避免在 LibVLC 原生事件回调栈内重入 stop/release 造成死锁
                    hostView.post {
                        onWatchCompletionChanged()
                        latestOnEnded()
                    }
                }
                VlcMediaPlayer.Event.TimeChanged -> {
                    if (!isSeeking) {
                        positionMs = event.timeChanged.coerceAtLeast(0L)
                        bridgePlayer.updatePositionOnly(positionMs)
                        val now = System.currentTimeMillis()
                        if (now - lastSavedWallMs >= 10_000L && durationMs > 0L) {
                            lastSavedWallMs = now
                            val snapshotPos = positionMs
                            val snapshotDur = durationMs
                            watchRepository.savePlaybackProgress(
                                canonicalServerUrl = storageServerUrl,
                                username = username,
                                song = song,
                                playbackContext = playbackContext,
                                positionMs = snapshotPos,
                                durationMs = snapshotDur
                            )
                            val completed = VideoWatchRepository.isConsideredCompleted(snapshotPos, snapshotDur)
                            hostView.post {
                                if (completed) onWatchCompletionChanged() else onProgressSaved()
                            }
                        }
                    }
                }
                VlcMediaPlayer.Event.LengthChanged -> {
                    val newLen = event.lengthChanged.coerceAtLeast(0L)
                    if (newLen != durationMs) {
                        durationMs = newLen
                        bridgePlayer.updateVlcState(isPlaying, isBufferingLocal, positionMs, durationMs, true)
                    }
                }
                VlcMediaPlayer.Event.EncounteredError -> {
                    Log.e(FULLSCREEN_TAG, "LibVLC playback encountered error for song=${song.id}")
                    isPlaying = false
                    isBufferingLocal = false
                    onPlayingChanged(false)
                    onBufferingChanged(false)
                    bridgePlayer.updateVlcState(false, false, positionMs, durationMs, false)
                    onError("VLC 内核播放失败，请检查网络或尝试外部播放器打开。")
                }
            }
        }

        try {
            val media = if (!localFilePath.isNullOrEmpty()) {
                val trimmed = localFilePath.trim()
                if (trimmed.startsWith("content://")) {
                    pfd = context.contentResolver.openFileDescriptor(Uri.parse(trimmed), "r")
                    val fd = pfd?.fileDescriptor
                        ?: throw IllegalStateException("无法打开本地视频描述符")
                    Media(libVlc, fd)
                } else {
                    Media(libVlc, trimmed.removePrefix("file://"))
                }
            } else {
                val url = remoteTicketUrl ?: throw IllegalStateException("视频流票据未就绪")
                Media(libVlc, Uri.parse(url))
            }
            media.setHWDecoderEnabled(true, false)
            vlcPlayer.media = media
            media.release()
            vlcPlayer.play()
            runCatching { vlcPlayer.rate = latestPlaybackSpeed }
        } catch (ex: Exception) {
            Log.e(FULLSCREEN_TAG, "LibVLC media init failed", ex)
            isBufferingLocal = false
            onBufferingChanged(false)
            onError("VLC 内核初始化失败：${ex.message ?: "未知错误"}")
        }

        onDispose {
            if (!endedReached && durationMs > 0L) {
                val snapshotPos = positionMs
                val snapshotDur = durationMs
                watchRepository.savePlaybackProgress(
                    canonicalServerUrl = storageServerUrl,
                    username = username,
                    song = song,
                    playbackContext = playbackContext,
                    positionMs = snapshotPos,
                    durationMs = snapshotDur
                )
                val completed = VideoWatchRepository.isConsideredCompleted(snapshotPos, snapshotDur)
                if (completed) onWatchCompletionChanged() else onProgressSaved()
            }
            runCatching { vlcPlayer.setEventListener(null) }
            runCatching { vlcPlayer.stop() }
            runCatching { pfd?.close() }
        }
    }

    DisposableEffect(vlcPlayer, libVlc) {
        onDispose {
            runCatching { vlcPlayer.detachViews() }
            runCatching { vlcPlayer.release() }
            runCatching { libVlc.release() }
        }
    }

    Box(
        modifier = modifier
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { showControls = !showControls },
        contentAlignment = Alignment.Center
    ) {
        key(surfaceEpoch) {
            AndroidView(
                factory = { ctx ->
                    VLCVideoLayout(ctx).also { layout ->
                        runCatching { vlcPlayer.detachViews() }
                        vlcPlayer.attachViews(layout, null, false, false)
                        if (surfaceEpoch > 0) {
                            // 熄屏解锁后重新激活被 LibVLC 自动关闭的视频轨，并强制刷新当前帧消除黑屏
                            val restoreVideoSurface = Runnable {
                                runCatching {
                                    val targetTrack = if (savedVideoTrackId != -1) {
                                        savedVideoTrackId
                                    } else {
                                        vlcPlayer.videoTracks?.firstOrNull { it.id != -1 }?.id ?: -1
                                    }
                                    if (targetTrack != -1 && vlcPlayer.videoTrack != targetTrack) {
                                        vlcPlayer.setVideoTrack(targetTrack)
                                    }
                                    vlcPlayer.updateVideoSurfaces()
                                    val cur = vlcPlayer.time
                                    if (cur > 0L) {
                                        vlcPlayer.time = cur
                                    }
                                }
                            }
                            layout.postDelayed(restoreVideoSurface, 120L)
                            layout.postDelayed(restoreVideoSurface, 350L)
                        }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        if (showControls) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(64.dp)
                    .background(Color.Black.copy(alpha = 0.55f), CircleShape)
            ) {
                IconButton(
                    onClick = {
                        if (vlcPlayer.isPlaying) {
                            vlcPlayer.pause()
                        } else {
                            vlcPlayer.play()
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (isPlaying) "暂停" else "播放",
                        tint = Color.White,
                        modifier = Modifier.size(36.dp)
                    )
                }
            }

            if (durationMs > 0L) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(Color.Black.copy(alpha = 0.65f))
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = VideoProgressStore.formatPosition(positionMs),
                        color = Color.White,
                        fontSize = 12.sp
                    )
                    Slider(
                        value = positionMs.toFloat().coerceIn(0f, durationMs.toFloat()),
                        onValueChange = { value ->
                            isSeeking = true
                            positionMs = value.toLong()
                        },
                        onValueChangeFinished = {
                            vlcPlayer.time = positionMs
                            isSeeking = false
                        },
                        valueRange = 0f..durationMs.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = GreenPrimary,
                            activeTrackColor = GreenPrimary
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp)
                    )
                    Text(
                        text = VideoProgressStore.formatPosition(durationMs),
                        color = Color.White,
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}

/**
 * 统一桥接 ExoPlayer 与 LibVLC 到 PlaybackService 的唯一 MediaSession：
 * - vlcMode = false 时：全部行为直通底层 ExoPlayer；
 * - vlcMode = true 时：将 LibVLC 的播放状态、时长、进度与锁屏 Play/Pause/Seek 指令双向桥接给 MediaSession。
 */
private class VlcSessionBridgePlayer(
    exoPlayer: ExoPlayer
) : ForwardingPlayer(exoPlayer) {

    private val bridgeListeners = CopyOnWriteArraySet<Player.Listener>()

    @Volatile
    private var vlcMode: Boolean = false

    @Volatile
    private var vlcPlaying: Boolean = false

    @Volatile
    private var vlcBuffering: Boolean = true

    @Volatile
    private var vlcPositionMs: Long = 0L

    @Volatile
    private var vlcDurationMs: Long = 0L

    var onPlayPauseCommand: ((Boolean) -> Unit)? = null
    var onSeekCommand: ((Long) -> Unit)? = null

    fun setVlcMode(enabled: Boolean) {
        vlcMode = enabled
        if (!enabled) {
            vlcPlaying = false
            vlcBuffering = false
            vlcPositionMs = 0L
            vlcDurationMs = 0L
        }
        notifyListeners(notifyTimeline = true)
    }

    fun updatePositionOnly(positionMs: Long) {
        vlcPositionMs = positionMs
    }

    fun updateVlcState(
        isPlaying: Boolean,
        isBuffering: Boolean,
        positionMs: Long,
        durationMs: Long,
        notifyTimeline: Boolean
    ) {
        val stateChanged = (vlcPlaying != isPlaying) || (vlcBuffering != isBuffering) || notifyTimeline
        vlcPlaying = isPlaying
        vlcBuffering = isBuffering
        vlcPositionMs = positionMs
        vlcDurationMs = durationMs
        if (vlcMode && stateChanged) {
            notifyListeners(notifyTimeline = notifyTimeline)
        }
    }

    private fun notifyListeners(notifyTimeline: Boolean) {
        val state = playbackState
        val playing = isPlaying
        val timeline = currentTimeline
        for (listener in bridgeListeners) {
            if (notifyTimeline) {
                listener.onTimelineChanged(timeline, Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE)
            }
            listener.onPlaybackStateChanged(state)
            listener.onPlayWhenReadyChanged(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            listener.onIsPlayingChanged(playing)
        }
    }

    override fun addListener(listener: Player.Listener) {
        super.addListener(listener)
        bridgeListeners.add(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        super.removeListener(listener)
        bridgeListeners.remove(listener)
    }

    override fun getAvailableCommands(): Player.Commands {
        if (!vlcMode) return super.getAvailableCommands()
        return super.getAvailableCommands()
            .buildUpon()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA
            )
            .build()
    }

    override fun isCommandAvailable(command: Int): Boolean {
        if (!vlcMode) return super.isCommandAvailable(command)
        return availableCommands.contains(command)
    }

    override fun getPlaybackState(): Int {
        if (!vlcMode) return super.getPlaybackState()
        return if (vlcBuffering && !vlcPlaying) Player.STATE_BUFFERING else Player.STATE_READY
    }

    override fun getPlayWhenReady(): Boolean {
        if (!vlcMode) return super.getPlayWhenReady()
        return vlcPlaying
    }

    override fun isPlaying(): Boolean {
        if (!vlcMode) return super.isPlaying()
        return vlcPlaying
    }

    override fun getCurrentPosition(): Long {
        if (!vlcMode) return super.getCurrentPosition()
        return vlcPositionMs
    }

    override fun getContentPosition(): Long {
        if (!vlcMode) return super.getContentPosition()
        return vlcPositionMs
    }

    override fun getDuration(): Long {
        if (!vlcMode) return super.getDuration()
        return if (vlcDurationMs > 0L) vlcDurationMs else C.TIME_UNSET
    }

    override fun getContentDuration(): Long {
        if (!vlcMode) return super.getContentDuration()
        return if (vlcDurationMs > 0L) vlcDurationMs else C.TIME_UNSET
    }

    override fun isCurrentMediaItemSeekable(): Boolean {
        if (!vlcMode) return super.isCurrentMediaItemSeekable()
        return vlcDurationMs > 0L
    }

    override fun isCurrentWindowSeekable(): Boolean {
        if (!vlcMode) return super.isCurrentWindowSeekable()
        return vlcDurationMs > 0L
    }

    override fun getCurrentTimeline(): Timeline {
        val base = super.getCurrentTimeline()
        if (!vlcMode || base.isEmpty || vlcDurationMs <= 0L) return base
        val durationUs = vlcDurationMs * 1000L
        return object : ForwardingTimeline(base) {
            override fun getWindow(
                windowIndex: Int,
                window: Window,
                defaultPositionProjectionUs: Long
            ): Window {
                super.getWindow(windowIndex, window, defaultPositionProjectionUs)
                window.durationUs = durationUs
                window.isSeekable = true
                return window
            }

            override fun getPeriod(
                periodIndex: Int,
                period: Period,
                setIds: Boolean
            ): Period {
                super.getPeriod(periodIndex, period, setIds)
                period.durationUs = durationUs
                return period
            }
        }
    }

    override fun play() {
        if (vlcMode) {
            onPlayPauseCommand?.invoke(true)
        } else {
            super.play()
        }
    }

    override fun pause() {
        if (vlcMode) {
            onPlayPauseCommand?.invoke(false)
        } else {
            super.pause()
        }
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (vlcMode) {
            onPlayPauseCommand?.invoke(playWhenReady)
        } else {
            super.setPlayWhenReady(playWhenReady)
        }
    }

    override fun seekTo(positionMs: Long) {
        if (vlcMode) {
            onSeekCommand?.invoke(positionMs)
        } else {
            super.seekTo(positionMs)
        }
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        if (vlcMode) {
            onSeekCommand?.invoke(positionMs)
        } else {
            super.seekTo(mediaItemIndex, positionMs)
        }
    }
}
