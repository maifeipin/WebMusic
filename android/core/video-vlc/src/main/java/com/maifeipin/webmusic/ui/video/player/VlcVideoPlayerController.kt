package com.maifeipin.webmusic.ui.video.player

import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer

/**
 * Full 变体专用：LibVLC 的统一 VideoPlayerController 适配器。
 * - 明确声明 hasBufferedPosition = false，绝不用 event.buffering 百分比伪造影片已缓冲位置；
 * - 统一提供 play / pause / seekTo / setPlaybackSpeed / setAspectMode / captureSnapshot / onHostStart / onHostStop。
 */
internal class VlcVideoPlayerController(
    private val vlcPlayer: VlcMediaPlayer,
    private val onRequestSurfaceReattach: () -> Unit
) : VideoPlayerController {

    override val engineType: VideoEngineType = VideoEngineType.LIBVLC
    override val capabilities: VideoEngineCapabilities = VideoEngineCapabilities.LIBVLC_DEFAULT

    private val _uiState = MutableStateFlow(
        VideoUiState(
            engineType = VideoEngineType.LIBVLC,
            capabilities = capabilities
        )
    )
    override val uiState: StateFlow<VideoUiState> = _uiState.asStateFlow()

    // LibVLC 的 bufferedPositionMs 严格恒为 null（hasBufferedPosition = false）
    private val _progress = MutableStateFlow(VideoProgressSnapshot(bufferedPositionMs = null))
    override val progress: StateFlow<VideoProgressSnapshot> = _progress.asStateFlow()

    private var desiredPlayWhenReady: Boolean = true
    private var wasStoppedByHost: Boolean = false
    private var savedVideoTrackId: Int = -1

    override fun prepare(request: VideoMediaRequest) {
        desiredPlayWhenReady = request.launchOptions.playWhenReady
        _uiState.update {
            it.copy(
                playbackSpeed = request.launchOptions.playbackSpeed,
                aspectMode = request.launchOptions.aspectMode,
                isBuffering = true,
                error = null
            )
        }
    }

    override fun play() {
        desiredPlayWhenReady = true
        runCatching { if (!vlcPlayer.isPlaying) vlcPlayer.play() }
    }

    override fun pause() {
        desiredPlayWhenReady = false
        runCatching { if (vlcPlayer.isPlaying) vlcPlayer.pause() }
    }

    override fun togglePlayPause() {
        if (runCatching { vlcPlayer.isPlaying }.getOrDefault(false)) {
            pause()
        } else {
            play()
        }
    }

    override fun seekTo(positionMs: Long) {
        val safePos = positionMs.coerceAtLeast(0L)
        runCatching { vlcPlayer.time = safePos }
        _progress.update { it.copy(positionMs = safePos, bufferedPositionMs = null) }
    }

    override fun setPlaybackSpeed(speed: Float) {
        _uiState.update { it.copy(playbackSpeed = speed) }
        runCatching { vlcPlayer.rate = speed }
    }

    override fun setAspectMode(mode: VideoAspectMode) {
        _uiState.update { it.copy(aspectMode = mode) }
        applyAspectMode(mode)
    }

    fun applyAspectMode(mode: VideoAspectMode) {
        runCatching {
            when (mode) {
                VideoAspectMode.FIT -> {
                    vlcPlayer.aspectRatio = null
                    vlcPlayer.videoScale = VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT
                }
                VideoAspectMode.FILL -> {
                    vlcPlayer.aspectRatio = null
                    vlcPlayer.videoScale = VlcMediaPlayer.ScaleType.SURFACE_FILL
                }
                VideoAspectMode.RATIO_16_9 -> {
                    vlcPlayer.aspectRatio = "16:9"
                    vlcPlayer.videoScale = VlcMediaPlayer.ScaleType.SURFACE_16_9
                }
                VideoAspectMode.RATIO_4_3 -> {
                    vlcPlayer.aspectRatio = "4:3"
                    vlcPlayer.videoScale = VlcMediaPlayer.ScaleType.SURFACE_4_3
                }
                VideoAspectMode.ORIGINAL -> {
                    vlcPlayer.aspectRatio = null
                    vlcPlayer.videoScale = VlcMediaPlayer.ScaleType.SURFACE_ORIGINAL
                }
            }
        }
    }

    internal fun updateRuntimeState(
        isPlaying: Boolean? = null,
        isBuffering: Boolean? = null,
        firstFrameRendered: Boolean? = null,
        positionMs: Long? = null,
        durationMs: Long? = null,
        videoWidth: Int? = null,
        videoHeight: Int? = null
    ) {
        _uiState.update { cur ->
            cur.copy(
                isPlaying = isPlaying ?: cur.isPlaying,
                isBuffering = isBuffering ?: cur.isBuffering,
                firstFrameRendered = firstFrameRendered ?: cur.firstFrameRendered,
                durationMs = durationMs ?: cur.durationMs,
                videoWidth = videoWidth ?: cur.videoWidth,
                videoHeight = videoHeight ?: cur.videoHeight
            )
        }
        if (positionMs != null || durationMs != null) {
            _progress.update { cur ->
                cur.copy(
                    positionMs = (positionMs ?: cur.positionMs).coerceAtLeast(0L),
                    durationMs = (durationMs ?: cur.durationMs).coerceAtLeast(0L),
                    bufferedPositionMs = null
                )
            }
        }
        if (isPlaying != null) {
            desiredPlayWhenReady = isPlaying
        }
    }

    internal fun rememberVideoTrackId(trackId: Int) {
        if (trackId != -1) savedVideoTrackId = trackId
    }

    internal fun savedVideoTrackIdOrDefault(): Int = savedVideoTrackId

    override fun currentPositionMs(): Long {
        val live = runCatching { vlcPlayer.time }.getOrDefault(-1L)
        return if (live >= 0L) live else _progress.value.positionMs
    }

    override fun currentDurationMs(): Long {
        val live = runCatching { vlcPlayer.length }.getOrDefault(-1L)
        return if (live > 0L) live else _progress.value.durationMs
    }

    override fun captureSnapshot(
        isFullscreen: Boolean,
        isLocked: Boolean,
        playbackContext: VideoPlaybackContext
    ): VideoPlaybackSnapshot {
        val state = _uiState.value
        return VideoPlaybackSnapshot(
            positionMs = currentPositionMs(),
            playWhenReady = runCatching { vlcPlayer.isPlaying }.getOrDefault(desiredPlayWhenReady),
            playbackSpeed = state.playbackSpeed,
            aspectMode = state.aspectMode,
            isFullscreen = isFullscreen,
            isLocked = isLocked,
            playbackContext = playbackContext
        )
    }

    override fun onHostStop() {
        val curTrack = runCatching { vlcPlayer.videoTrack }.getOrDefault(-1)
        if (curTrack != -1) {
            savedVideoTrackId = curTrack
        }
        wasStoppedByHost = true
        runCatching { vlcPlayer.detachViews() }
    }

    override fun onHostStart() {
        if (wasStoppedByHost) {
            wasStoppedByHost = false
            onRequestSurfaceReattach()
        }
    }

    override fun release() {
        runCatching { vlcPlayer.setEventListener(null) }
        runCatching { vlcPlayer.stop() }
        runCatching { vlcPlayer.detachViews() }
    }
}
