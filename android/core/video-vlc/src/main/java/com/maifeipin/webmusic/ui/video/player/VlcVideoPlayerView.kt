package com.maifeipin.webmusic.ui.video.player

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.maifeipin.webmusic.core.network.LocalTlsStreamProxy
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.SmartNetworkRouter
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import kotlinx.coroutines.delay
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * Full 变体专用：基于 LibVLC 的全能视频兜底播放器（阶段 3.1B）：
 * - 对接统一 VlcVideoPlayerController 契约（支持实时状态继承、倍速、画面比例、生命周期托管）；
 * - 修正 LibVLC 缓冲语义（仅展示 isBuffering 加载态，绝不伪造整片 bufferedPositionMs）；
 * - 首帧播放确认后上报成功，供 VideoEngineMemoryStore 记住本片最佳内核。
 */
@Composable
internal fun VlcVideoPlayerView(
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
    launchOptions: VideoSwitchLaunchOptions,
    playbackSpeed: Float,
    aspectMode: VideoAspectMode,
    bridgePlayer: VlcSessionBridgePlayer,
    onControllerReady: (VideoPlayerController?) -> Unit,
    onBufferingChanged: (Boolean) -> Unit,
    onPlayingChanged: (Boolean) -> Unit,
    onVideoSizeKnown: (Int, Int) -> Unit = { _, _ -> },
    onPlaybackConfirmed: (SuccessfulPlaybackRoute) -> Unit = {},
    onDiagnosticsUpdated: (videoCodec: String?, audioCodec: String?, audioChannels: Int) -> Unit = { _, _, _ -> },
    onStartupTimingUpdated: (String) -> Unit = {},
    onControlsVisibilityChanged: (Boolean) -> Unit = {},
    onProgressSaved: () -> Unit = {},
    onWatchCompletionChanged: () -> Unit = {},
    onEnded: (sessionId: Long, mediaId: Int, launchNonce: Int, durationMs: Long) -> Unit,
    onError: (message: String, isNetworkError: Boolean) -> Unit,
    accentColor: Color = Color(0xFF1DB954),
    useBuiltInControls: Boolean = true,
    sessionId: Long = 0L,
    launchNonce: Int = 0,
    isSessionAlreadyCompleted: () -> Boolean = { false },
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val viewMountAtMs = remember { SystemClock.elapsedRealtime() }
    var isPlaying by remember { mutableStateOf(false) }
    var isBufferingLocal by remember { mutableStateOf(true) }
    var showControls by remember { mutableStateOf(true) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var isSeeking by remember { mutableStateOf(false) }
    var surfaceEpoch by remember { mutableIntStateOf(0) }
    var ticketCostMs by remember(song.id, localFilePath, retryTrigger) { mutableLongStateOf(-1L) }
    var remoteTicketUrl by remember(song.id, localFilePath, retryTrigger, serverUrl, token) {
        mutableStateOf<String?>(null)
    }

    LaunchedEffect(song.id, localFilePath, retryTrigger, serverUrl, token) {
        if (!localFilePath.isNullOrEmpty()) {
            remoteTicketUrl = null
            ticketCostMs = 0L
            return@LaunchedEffect
        }
        isBufferingLocal = true
        onBufferingChanged(true)
        val t0 = SystemClock.elapsedRealtime()
        val resolved = resolveScopedStreamUrl(serverUrl, song.id, token)
        ticketCostMs = SystemClock.elapsedRealtime() - t0
        resolved.onSuccess { url ->
            val route = SmartNetworkRouter.currentRoute.value
            val effectiveUrl = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                LocalTlsStreamProxy.wrapIfNeeded(url)
            }
            Log.i(
                VIDEO_PERF_TAG,
                "engine=LIBVLC event=stream-url-resolved song=${song.id} route=${route.activeKind} " +
                    "lanIp=${route.lanDnsOverrideIp} relay=${effectiveUrl != url} ticketMs=$ticketCostMs"
            )
            remoteTicketUrl = effectiveUrl
        }.onFailure { err ->
            Log.e(VIDEO_PLAYER_TAG, "Failed to obtain stream ticket for LibVLC song=${song.id}", err)
            isBufferingLocal = false
            onBufferingChanged(false)
            onError("获取视频流票据失败：${err.message ?: "请检查登录状态"}", true)
        }
    }

    val libVlcInitPair = remember {
        val t0 = SystemClock.elapsedRealtime()
        val instance = LibVLC(
            context.applicationContext,
            arrayListOf(
                "--network-caching=1500"
            )
        )
        instance to (SystemClock.elapsedRealtime() - t0)
    }
    val libVlc = libVlcInitPair.first
    val libVlcInitMs = libVlcInitPair.second
    val vlcPlayer = remember(libVlc) { VlcMediaPlayer(libVlc) }
    val vlcController = remember(vlcPlayer) {
        VlcVideoPlayerController(
            vlcPlayer = vlcPlayer,
            onRequestSurfaceReattach = { surfaceEpoch++ }
        )
    }
    val confirmationTracker = remember(song.id, localFilePath, retryTrigger) {
        VlcPlaybackConfirmationTracker()
    }

    DisposableEffect(vlcController) {
        onControllerReady(vlcController)
        onDispose {
            onControllerReady(null)
        }
    }

    val hostView = LocalView.current
    val latestOnEnded by rememberUpdatedState(onEnded)
    val latestOnPlaybackConfirmed by rememberUpdatedState(onPlaybackConfirmed)
    val latestOnDiagnosticsUpdated by rememberUpdatedState(onDiagnosticsUpdated)
    val latestOnStartupTimingUpdated by rememberUpdatedState(onStartupTimingUpdated)
    val latestOnError by rememberUpdatedState(onError)
    val latestPlaybackSpeed by rememberUpdatedState(playbackSpeed)
    val latestAspectMode by rememberUpdatedState(aspectMode)
    val latestLaunchOptions by rememberUpdatedState(launchOptions)
    val latestIsSessionAlreadyCompleted by rememberUpdatedState(isSessionAlreadyCompleted)

    // 定期评估 LibVLC 稳定播放观察期（兼容无 PTS 时长信息的原始 TS 流，并防止短暂假播污染记忆）
    LaunchedEffect(song.id, localFilePath, retryTrigger, isPlaying, isBufferingLocal) {
        if (!isPlaying || isBufferingLocal) return@LaunchedEffect
        val route = SuccessfulPlaybackRoute.fromEngineAndDecode(
            engine = VideoEngineType.LIBVLC,
            preferSoftwareVideoDecode = latestLaunchOptions.preferSoftwareVideoDecode
        )
        while (!confirmationTracker.isConfirmed) {
            delay(1_000L)
            val livePos = runCatching { vlcPlayer.time }.getOrDefault(positionMs).coerceAtLeast(0L)
            val vt = runCatching { vlcPlayer.currentVideoTrack }.getOrNull()
            if (vt != null && vt.width > 0 && vt.height > 0) {
                confirmationTracker.onVideoOutputChanged(voutCount = 0, videoWidth = vt.width, videoHeight = vt.height)
            }
            if (confirmationTracker.onProgressTick(livePos, SystemClock.elapsedRealtime())) {
                Log.i(
                    VIDEO_PERF_TAG,
                    "engine=LIBVLC event=playback-confirmed song=${song.id} route=$route posMs=$livePos"
                )
                latestOnPlaybackConfirmed(route)
                break
            }
        }
    }

    LaunchedEffect(playbackSpeed, song.id, vlcController) {
        vlcController.setPlaybackSpeed(playbackSpeed)
    }
    LaunchedEffect(aspectMode, song.id, vlcController) {
        vlcController.setAspectMode(aspectMode)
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

    // 绑定锁屏 MediaSession 控制指令到统一 VlcVideoPlayerController，并在熄屏/解锁时妥善解绑与重建 Surface
    DisposableEffect(lifecycleOwner, vlcController, bridgePlayer) {
        bridgePlayer.onPlayPauseCommand = { shouldPlay ->
            if (shouldPlay) vlcController.play() else vlcController.pause()
        }
        bridgePlayer.onSeekCommand = { targetMs ->
            val safePos = targetMs.coerceAtLeast(0L)
            positionMs = safePos
            vlcController.seekTo(safePos)
            bridgePlayer.updateVlcState(
                isPlaying = isPlaying,
                isBuffering = isBufferingLocal,
                positionMs = safePos,
                durationMs = durationMs,
                notifyTimeline = false
            )
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> vlcController.onHostStop()
                Lifecycle.Event.ON_START -> vlcController.onHostStart()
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

    // 绑定事件监听并加载媒体（支持跨内核无缝继承位置、暂停态、倍速与画面比例；不可变绑定 sessionId+mediaId+launchNonce）
    DisposableEffect(song.id, localFilePath, remoteTicketUrl, retryTrigger, sessionId, launchNonce, vlcPlayer) {
        if (localFilePath.isNullOrEmpty() && remoteTicketUrl.isNullOrBlank()) {
            return@DisposableEffect onDispose { }
        }
        val boundSessionId = sessionId
        val boundMediaId = song.id
        val boundLaunchNonce = launchNonce
        var pfd: ParcelFileDescriptor? = null
        val switchOpts = latestLaunchOptions
        val explicitStartMs = switchOpts.startPositionMs
        val initialResumeMs = when {
            explicitStartMs != null -> explicitStartMs.coerceAtLeast(0L)
            startFromBeginning -> 0L
            else -> watchRepository.getSavedResumePositionMs(storageServerUrl, username, song.id)
        }
        val shouldPauseAfterFirstPlay = !switchOpts.playWhenReady
        var restoredInitialSeek = false
        var appliedInitialPause = false
        var lastSavedWallMs = 0L
        var endedReached = false
        val openAtMs = SystemClock.elapsedRealtime()
        var playCalledAtMs = openAtMs
        var openingDeltaMs = -1L
        var firstBufDeltaMs = -1L
        var buf100DeltaMs = -1L
        var voutDeltaMs = -1L
        var playingDeltaMs = -1L
        var firstAdvanceDeltaMs = -1L
        var loggedFirstPlay = false
        val activeRoute = SuccessfulPlaybackRoute.fromEngineAndDecode(
            engine = VideoEngineType.LIBVLC,
            preferSoftwareVideoDecode = switchOpts.preferSoftwareVideoDecode
        )
        confirmationTracker.reset()
        vlcController.resetMediaTracks(switchOpts.trackPreferences)

        fun publishStartupTiming(tag: String) {
            val parts = buildList {
                if (ticketCostMs >= 0L) add("票据 ${ticketCostMs}ms")
                add("VLC初始化 ${libVlcInitMs}ms")
                add("挂载到Play ${(playCalledAtMs - viewMountAtMs).coerceAtLeast(0L)}ms")
                if (openingDeltaMs >= 0L) add("开流 ${openingDeltaMs}ms")
                if (firstBufDeltaMs >= 0L) add("首缓冲 ${firstBufDeltaMs}ms")
                if (buf100DeltaMs >= 0L) add("满缓冲 ${buf100DeltaMs}ms")
                if (voutDeltaMs >= 0L) add("首画(Vout) ${voutDeltaMs}ms")
                if (playingDeltaMs >= 0L) add("起播 ${playingDeltaMs}ms")
                if (firstAdvanceDeltaMs >= 0L) add("推进 ${firstAdvanceDeltaMs}ms")
            }
            val summary = parts.joinToString(" · ")
            Log.i(
                VIDEO_PERF_TAG,
                "engine=LIBVLC event=startup-stage stage=$tag song=${song.id} route=$activeRoute summary=\"$summary\""
            )
            hostView.post { latestOnStartupTimingUpdated(summary) }
        }

        isBufferingLocal = true
        onBufferingChanged(true)
        durationMs = 0L
        positionMs = initialResumeMs
        isPlaying = false
        vlcController.updateRuntimeState(
            isPlaying = false,
            isBuffering = true,
            firstFrameRendered = false,
            positionMs = initialResumeMs,
            durationMs = 0L
        )
        bridgePlayer.updateVlcState(
            isPlaying = false,
            isBuffering = true,
            positionMs = initialResumeMs,
            durationMs = 0L,
            notifyTimeline = true
        )

        vlcPlayer.setEventListener { event ->
            val nowWall = SystemClock.elapsedRealtime()
            when (event.type) {
                VlcMediaPlayer.Event.Opening -> {
                    if (openingDeltaMs < 0L) {
                        openingDeltaMs = (nowWall - playCalledAtMs).coerceAtLeast(0L)
                        publishStartupTiming("opening")
                    }
                    isBufferingLocal = true
                    confirmationTracker.onBufferingChanged(true, nowWall)
                    vlcController.updateRuntimeState(isBuffering = true)
                    onBufferingChanged(true)
                    bridgePlayer.updateVlcState(isPlaying, true, positionMs, durationMs, false)
                }
                VlcMediaPlayer.Event.Buffering -> {
                    // 注意：event.buffering 仅代表本次局部缓冲完成度，不用于推算整片已缓冲时间位置
                    val buffering = event.buffering < 100f
                    if (firstBufDeltaMs < 0L) {
                        firstBufDeltaMs = (nowWall - playCalledAtMs).coerceAtLeast(0L)
                    }
                    if (!buffering && buf100DeltaMs < 0L) {
                        buf100DeltaMs = (nowWall - playCalledAtMs).coerceAtLeast(0L)
                        publishStartupTiming("buf100")
                    }
                    isBufferingLocal = buffering
                    confirmationTracker.onBufferingChanged(buffering, nowWall)
                    vlcController.updateRuntimeState(isBuffering = buffering)
                    onBufferingChanged(buffering)
                    bridgePlayer.updateVlcState(isPlaying, buffering, positionMs, durationMs, false)
                }
                VlcMediaPlayer.Event.Vout -> {
                    val voutCount = event.voutCount
                    val vt = runCatching { vlcPlayer.currentVideoTrack }.getOrNull()
                    if (voutCount > 0 && voutDeltaMs < 0L) {
                        voutDeltaMs = (nowWall - playCalledAtMs).coerceAtLeast(0L)
                        publishStartupTiming("vout")
                    }
                    confirmationTracker.onVideoOutputChanged(
                        voutCount = voutCount,
                        videoWidth = vt?.width ?: 0,
                        videoHeight = vt?.height ?: 0
                    )
                    if (vt != null && vt.width > 0 && vt.height > 0) {
                        onVideoSizeKnown(vt.width, vt.height)
                    }
                }
                VlcMediaPlayer.Event.Playing -> {
                    isPlaying = true
                    isBufferingLocal = false
                    onPlayingChanged(true)
                    onBufferingChanged(false)
                    val vt = runCatching { vlcPlayer.currentVideoTrack }.getOrNull()
                    confirmationTracker.onVideoOutputChanged(
                        voutCount = 0,
                        videoWidth = vt?.width ?: 0,
                        videoHeight = vt?.height ?: 0
                    )
                    if (!loggedFirstPlay) {
                        loggedFirstPlay = true
                        playingDeltaMs = (nowWall - playCalledAtMs).coerceAtLeast(0L)
                        val costMs = nowWall - openAtMs
                        Log.i(
                            VIDEO_PERF_TAG,
                            "engine=LIBVLC event=first-play song=${song.id} route=$activeRoute cost=${costMs}ms size=${vt?.width ?: 0}x${vt?.height ?: 0}"
                        )
                        publishStartupTiming("playing")
                        hostView.post {
                            latestOnDiagnosticsUpdated(
                                vt?.codec?.takeIf { it.isNotBlank() }
                                    ?: if (switchOpts.preferSoftwareVideoDecode) "LibVLC SW" else "LibVLC HW/SW",
                                "LibVLC Audio",
                                0
                            )
                        }
                    }
                    val curTrack = runCatching { vlcPlayer.videoTrack }.getOrDefault(-1)
                    vlcController.rememberVideoTrackId(curTrack)
                    if (vt != null && vt.width > 0 && vt.height > 0) {
                        onVideoSizeKnown(vt.width, vt.height)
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
                        if (!switchOpts.isEngineSwitch) {
                            hostView.post {
                                Toast.makeText(
                                    context,
                                    "已续播至 ${VideoProgressStore.formatPosition(initialResumeMs)}",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                    vlcController.applyAspectMode(latestAspectMode)
                    vlcController.refreshTracksFromVlc()
                    runCatching { vlcPlayer.rate = latestPlaybackSpeed }
                    if (shouldPauseAfterFirstPlay && !appliedInitialPause) {
                        appliedInitialPause = true
                        vlcController.pause()
                    }
                    val actuallyPlaying = !shouldPauseAfterFirstPlay || !appliedInitialPause
                    if (actuallyPlaying && confirmationTracker.onPlaying(positionMs, nowWall)) {
                        hostView.post { latestOnPlaybackConfirmed(activeRoute) }
                    }
                    vlcController.updateRuntimeState(
                        isPlaying = actuallyPlaying,
                        isBuffering = false,
                        firstFrameRendered = true,
                        positionMs = positionMs,
                        durationMs = durationMs,
                        videoWidth = vt?.width?.takeIf { it > 0 },
                        videoHeight = vt?.height?.takeIf { it > 0 }
                    )
                    bridgePlayer.updateVlcState(isPlaying, false, positionMs, durationMs, timelineChanged)
                }
                VlcMediaPlayer.Event.Paused,
                VlcMediaPlayer.Event.Stopped -> {
                    isPlaying = false
                    confirmationTracker.onPausedOrStopped()
                    vlcController.updateRuntimeState(isPlaying = false)
                    onPlayingChanged(false)
                    bridgePlayer.updateVlcState(false, isBufferingLocal, positionMs, durationMs, false)
                }
                VlcMediaPlayer.Event.ESAdded,
                VlcMediaPlayer.Event.ESSelected -> {
                    vlcController.refreshTracksFromVlc()
                }
                VlcMediaPlayer.Event.EndReached -> {
                    // 统一完播出口：携带本次启动不可变绑定的 (boundSessionId, boundMediaId, boundLaunchNonce)，
                    // 杜绝异步 post 回主线程时因用户已切集而误标新集完播或跳过新集
                    endedReached = true
                    val endedDurationMs = durationMs
                    isPlaying = false
                    vlcController.updateRuntimeState(isPlaying = false, isBuffering = false, positionMs = endedDurationMs, durationMs = endedDurationMs)
                    onPlayingChanged(false)
                    if (useBuiltInControls) {
                        showControls = true
                    }
                    bridgePlayer.updateVlcState(false, false, endedDurationMs, endedDurationMs, false)
                    hostView.post {
                        latestOnEnded(boundSessionId, boundMediaId, boundLaunchNonce, endedDurationMs)
                    }
                }
                VlcMediaPlayer.Event.TimeChanged -> {
                    if (!isSeeking) {
                        val nextPos = event.timeChanged.coerceAtLeast(0L)
                        if (firstAdvanceDeltaMs < 0L && nextPos > initialResumeMs) {
                            firstAdvanceDeltaMs = (nowWall - playCalledAtMs).coerceAtLeast(0L)
                            publishStartupTiming("advance")
                        }
                        positionMs = nextPos
                        val vt = runCatching { vlcPlayer.currentVideoTrack }.getOrNull()
                        if (vt != null && vt.width > 0 && vt.height > 0) {
                            confirmationTracker.onVideoOutputChanged(0, vt.width, vt.height)
                            onVideoSizeKnown(vt.width, vt.height)
                        }
                        if (confirmationTracker.onProgressTick(positionMs, nowWall)) {
                            Log.i(
                                VIDEO_PERF_TAG,
                                "engine=LIBVLC event=playback-confirmed song=${song.id} route=$activeRoute posMs=$positionMs"
                            )
                            hostView.post { latestOnPlaybackConfirmed(activeRoute) }
                        }
                        vlcController.updateRuntimeState(positionMs = positionMs)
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
                        vlcController.updateRuntimeState(durationMs = durationMs)
                        bridgePlayer.updateVlcState(isPlaying, isBufferingLocal, positionMs, durationMs, true)
                    }
                }
                VlcMediaPlayer.Event.EncounteredError -> {
                    Log.e(VIDEO_PLAYER_TAG, "LibVLC playback encountered error for song=${song.id} route=$activeRoute")
                    confirmationTracker.onError()
                    isPlaying = false
                    isBufferingLocal = false
                    vlcController.updateRuntimeState(isPlaying = false, isBuffering = false)
                    onPlayingChanged(false)
                    onBufferingChanged(false)
                    bridgePlayer.updateVlcState(false, false, positionMs, durationMs, false)
                    hostView.post {
                        latestOnError("LibVLC 内核播放失败，请检查网络或尝试外部播放器打开。", false)
                    }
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
            // 若因系统硬解拒绝/不支持视频轨（或命中 VLC_SOFTWARE 记忆策略）进入 LibVLC，直接跳过故障硬解走软解
            media.setHWDecoderEnabled(!switchOpts.preferSoftwareVideoDecode, false)
            vlcPlayer.media = media
            media.release()
            playCalledAtMs = SystemClock.elapsedRealtime()
            vlcPlayer.play()
            runCatching { vlcPlayer.rate = latestPlaybackSpeed }
            vlcController.applyAspectMode(latestAspectMode)
        } catch (ex: Exception) {
            Log.e(VIDEO_PLAYER_TAG, "LibVLC media init failed", ex)
            confirmationTracker.onError()
            isBufferingLocal = false
            onBufferingChanged(false)
            latestOnError("LibVLC 内核初始化失败：${ex.message ?: "未知错误"}", false)
        }

        onDispose {
            if (!endedReached && !latestIsSessionAlreadyCompleted() && durationMs > 0L) {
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
            vlcController.release()
            runCatching { vlcPlayer.release() }
            runCatching { libVlc.release() }
        }
    }

    Box(
        modifier = modifier
            .background(Color.Black)
            .onSizeChanged { size ->
                vlcController.updateContainerSize(size.width.toFloat(), size.height.toFloat())
            }
            .then(
                if (useBuiltInControls) {
                    Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { showControls = !showControls }
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        key(surfaceEpoch) {
            AndroidView(
                factory = { ctx ->
                    VLCVideoLayout(ctx).also { layout ->
                        runCatching { vlcPlayer.detachViews() }
                        vlcPlayer.attachViews(layout, null, false, false)
                        vlcController.applyAspectMode(latestAspectMode)
                        if (surfaceEpoch > 0) {
                            val restoreVideoSurface = Runnable {
                                runCatching {
                                    val savedId = vlcController.savedVideoTrackIdOrDefault()
                                    val targetTrack = if (savedId != -1) {
                                        savedId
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

        if (useBuiltInControls && showControls) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(64.dp)
                    .background(Color.Black.copy(alpha = 0.55f), CircleShape)
            ) {
                IconButton(
                    onClick = { vlcController.togglePlayPause() },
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
                            vlcController.seekTo(positionMs)
                            isSeeking = false
                        },
                        valueRange = 0f..durationMs.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = accentColor,
                            activeTrackColor = accentColor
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
