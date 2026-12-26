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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import com.maifeipin.webmusic.ui.theme.GreenPrimary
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
    onFirstFrameConfirmed: () -> Unit = {},
    onDiagnosticsUpdated: (videoCodec: String?, audioCodec: String?, audioChannels: Int) -> Unit = { _, _, _ -> },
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
            Log.e(VIDEO_PLAYER_TAG, "Failed to obtain stream ticket for LibVLC song=${song.id}", err)
            isBufferingLocal = false
            onBufferingChanged(false)
            onError("获取视频流票据失败：${err.message ?: "请检查登录状态"}")
        }
    }

    val libVlc = remember {
        LibVLC(
            context.applicationContext,
            arrayListOf(
                "--network-caching=1500"
            )
        )
    }
    val vlcPlayer = remember(libVlc) { VlcMediaPlayer(libVlc) }
    val vlcController = remember(vlcPlayer) {
        VlcVideoPlayerController(
            vlcPlayer = vlcPlayer,
            onRequestSurfaceReattach = { surfaceEpoch++ }
        )
    }

    DisposableEffect(vlcController) {
        onControllerReady(vlcController)
        onDispose {
            onControllerReady(null)
        }
    }

    val hostView = LocalView.current
    val latestOnEnded by rememberUpdatedState(onEnded)
    val latestOnFirstFrameConfirmed by rememberUpdatedState(onFirstFrameConfirmed)
    val latestOnDiagnosticsUpdated by rememberUpdatedState(onDiagnosticsUpdated)
    val latestPlaybackSpeed by rememberUpdatedState(playbackSpeed)
    val latestAspectMode by rememberUpdatedState(aspectMode)
    val latestLaunchOptions by rememberUpdatedState(launchOptions)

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

    // 绑定事件监听并加载媒体（支持跨内核无缝继承位置、暂停态、倍速与画面比例）
    DisposableEffect(song.id, localFilePath, remoteTicketUrl, retryTrigger, vlcPlayer) {
        if (localFilePath.isNullOrEmpty() && remoteTicketUrl.isNullOrBlank()) {
            return@DisposableEffect onDispose { }
        }
        var pfd: ParcelFileDescriptor? = null
        val switchOpts = latestLaunchOptions
        val initialResumeMs = when {
            switchOpts.startPositionMs != null -> switchOpts.startPositionMs.coerceAtLeast(0L)
            startFromBeginning -> 0L
            else -> watchRepository.getSavedResumePositionMs(storageServerUrl, username, song.id)
        }
        val shouldPauseAfterFirstPlay = !switchOpts.playWhenReady
        var restoredInitialSeek = false
        var appliedInitialPause = false
        var lastSavedWallMs = 0L
        var endedReached = false
        val openAtMs = SystemClock.elapsedRealtime()
        var loggedFirstPlay = false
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
            when (event.type) {
                VlcMediaPlayer.Event.Opening -> {
                    isBufferingLocal = true
                    vlcController.updateRuntimeState(isBuffering = true)
                    onBufferingChanged(true)
                    bridgePlayer.updateVlcState(isPlaying, true, positionMs, durationMs, false)
                }
                VlcMediaPlayer.Event.Buffering -> {
                    // 注意：event.buffering 仅代表本次局部缓冲完成度，不用于推算整片已缓冲时间位置
                    val buffering = event.buffering < 100f
                    isBufferingLocal = buffering
                    vlcController.updateRuntimeState(isBuffering = buffering)
                    onBufferingChanged(buffering)
                    bridgePlayer.updateVlcState(isPlaying, buffering, positionMs, durationMs, false)
                }
                VlcMediaPlayer.Event.Playing -> {
                    isPlaying = true
                    isBufferingLocal = false
                    onPlayingChanged(true)
                    onBufferingChanged(false)
                    val vt = runCatching { vlcPlayer.currentVideoTrack }.getOrNull()
                    if (!loggedFirstPlay) {
                        loggedFirstPlay = true
                        val costMs = SystemClock.elapsedRealtime() - openAtMs
                        Log.i(
                            VIDEO_PERF_TAG,
                            "engine=LIBVLC event=first-play song=${song.id} cost=${costMs}ms size=${vt?.width ?: 0}x${vt?.height ?: 0}"
                        )
                        hostView.post {
                            latestOnDiagnosticsUpdated(
                                vt?.codec?.takeIf { it.isNotBlank() } ?: "LibVLC HW/SW",
                                "LibVLC Audio",
                                0
                            )
                            latestOnFirstFrameConfirmed()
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
                    runCatching { vlcPlayer.rate = latestPlaybackSpeed }
                    if (shouldPauseAfterFirstPlay && !appliedInitialPause) {
                        appliedInitialPause = true
                        vlcController.pause()
                    }
                    vlcController.updateRuntimeState(
                        isPlaying = !shouldPauseAfterFirstPlay || appliedInitialPause.not(),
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
                    vlcController.updateRuntimeState(isPlaying = false)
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
                    vlcController.updateRuntimeState(isPlaying = false, isBuffering = false, positionMs = durationMs, durationMs = durationMs)
                    onPlayingChanged(false)
                    showControls = true
                    bridgePlayer.updateVlcState(false, false, durationMs, durationMs, false)
                    hostView.post {
                        onWatchCompletionChanged()
                        latestOnEnded()
                    }
                }
                VlcMediaPlayer.Event.TimeChanged -> {
                    if (!isSeeking) {
                        positionMs = event.timeChanged.coerceAtLeast(0L)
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
                    Log.e(VIDEO_PLAYER_TAG, "LibVLC playback encountered error for song=${song.id}")
                    isPlaying = false
                    isBufferingLocal = false
                    vlcController.updateRuntimeState(isPlaying = false, isBuffering = false)
                    onPlayingChanged(false)
                    onBufferingChanged(false)
                    bridgePlayer.updateVlcState(false, false, positionMs, durationMs, false)
                    onError("LibVLC 内核播放失败，请检查网络或尝试外部播放器打开。")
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
            // 若因系统硬解拒绝/不支持视频轨而切入 LibVLC（如电视播 H.264 10-bit），直接跳过故障硬解走软解加速首帧
            media.setHWDecoderEnabled(!switchOpts.preferSoftwareVideoDecode, false)
            vlcPlayer.media = media
            media.release()
            vlcPlayer.play()
            runCatching { vlcPlayer.rate = latestPlaybackSpeed }
            vlcController.applyAspectMode(latestAspectMode)
        } catch (ex: Exception) {
            Log.e(VIDEO_PLAYER_TAG, "LibVLC media init failed", ex)
            isBufferingLocal = false
            onBufferingChanged(false)
            onError("LibVLC 内核初始化失败：${ex.message ?: "未知错误"}")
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
            vlcController.release()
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

        if (showControls) {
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
