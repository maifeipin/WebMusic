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
    private var containerWidthPx: Float = 0f
    private var containerHeightPx: Float = 0f
    private var currentTrackPreferences: VideoTrackPreferences = VideoTrackPreferences()
    private var trackPreferencesAppliedForMedia: Boolean = false
    private var audioTrackIdMap: Map<String, Int> = emptyMap()
    private var subtitleTrackIdMap: Map<String, Int> = emptyMap()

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

    fun updateContainerSize(widthPx: Float, heightPx: Float) {
        containerWidthPx = widthPx
        containerHeightPx = heightPx
        if (_uiState.value.aspectMode == VideoAspectMode.ORIGINAL) {
            applyAspectMode(VideoAspectMode.ORIGINAL)
        }
    }

    fun resetMediaTracks(preferences: VideoTrackPreferences) {
        currentTrackPreferences = preferences
        trackPreferencesAppliedForMedia = false
        audioTrackIdMap = emptyMap()
        subtitleTrackIdMap = emptyMap()
        _uiState.update {
            it.copy(
                audioTracks = emptyList(),
                subtitleTracks = emptyList(),
                subtitlesDisabled = preferences.subtitlesExplicitlyDisabled
            )
        }
    }

    fun refreshTracksFromVlc() {
        runCatching {
            val currentAudioId = vlcPlayer.audioTrack
            val rawAudio = vlcPlayer.audioTracks?.filter { it.id != -1 }.orEmpty()
            val newAudioMap = LinkedHashMap<String, Int>()
            val parsedAudio = rawAudio.mapIndexed { idx, desc ->
                val optionId = "vlc_a_${desc.id}"
                newAudioMap[optionId] = desc.id
                VideoTrackOption(
                    id = optionId,
                    kind = VideoTrackKind.AUDIO,
                    label = VideoTrackPreferenceMatcher.buildAudioLabel(
                        rawLabel = desc.name,
                        rawLanguage = null,
                        channelCount = 0,
                        mimeType = null,
                        fallbackIndex = idx
                    ),
                    language = VideoTrackPreferenceMatcher.normalizeLanguageCode(desc.name),
                    channelCount = 0,
                    isSelected = desc.id == currentAudioId
                )
            }

            val currentSpuId = vlcPlayer.spuTrack
            val rawSpu = vlcPlayer.spuTracks?.filter { it.id != -1 }.orEmpty()
            val newSpuMap = LinkedHashMap<String, Int>()
            val parsedSpu = rawSpu.mapIndexed { idx, desc ->
                val optionId = "vlc_s_${desc.id}"
                newSpuMap[optionId] = desc.id
                VideoTrackOption(
                    id = optionId,
                    kind = VideoTrackKind.SUBTITLE,
                    label = VideoTrackPreferenceMatcher.buildSubtitleLabel(
                        rawLabel = desc.name,
                        rawLanguage = null,
                        mimeType = null,
                        fallbackIndex = idx
                    ),
                    language = VideoTrackPreferenceMatcher.normalizeLanguageCode(desc.name),
                    isSelected = desc.id == currentSpuId
                )
            }

            audioTrackIdMap = newAudioMap
            subtitleTrackIdMap = newSpuMap
            _uiState.update {
                it.copy(
                    audioTracks = parsedAudio,
                    subtitleTracks = parsedSpu,
                    subtitlesDisabled = currentSpuId == -1
                )
            }
            if (!trackPreferencesAppliedForMedia && (parsedAudio.isNotEmpty() || parsedSpu.isNotEmpty())) {
                trackPreferencesAppliedForMedia = true
                applyTrackPreferencesInternal(currentTrackPreferences, parsedAudio, parsedSpu)
            }
        }
    }

    override fun selectAudioTrack(trackId: String): Boolean {
        val vlcId = audioTrackIdMap[trackId] ?: return false
        val ok = runCatching { vlcPlayer.setAudioTrack(vlcId) }.getOrDefault(false)
        val selected = _uiState.value.audioTracks.firstOrNull { it.id == trackId }
        if (selected != null) {
            currentTrackPreferences = VideoTrackPreferenceMatcher.updateAudioPreference(
                currentTrackPreferences,
                selected
            )
        }
        _uiState.update { state ->
            state.copy(audioTracks = state.audioTracks.map { it.copy(isSelected = it.id == trackId) })
        }
        return ok
    }

    override fun selectSubtitleTrack(trackId: String?): Boolean {
        if (trackId == null) {
            currentTrackPreferences = VideoTrackPreferenceMatcher.updateSubtitlePreference(
                currentTrackPreferences,
                null
            )
            runCatching { vlcPlayer.setSpuTrack(-1) }
            _uiState.update { state ->
                state.copy(
                    subtitleTracks = state.subtitleTracks.map { it.copy(isSelected = false) },
                    subtitlesDisabled = true
                )
            }
            return true
        }
        val vlcId = subtitleTrackIdMap[trackId] ?: return false
        val selected = _uiState.value.subtitleTracks.firstOrNull { it.id == trackId }
        currentTrackPreferences = VideoTrackPreferenceMatcher.updateSubtitlePreference(
            currentTrackPreferences,
            selected
        )
        val ok = runCatching { vlcPlayer.setSpuTrack(vlcId) }.getOrDefault(false)
        _uiState.update { state ->
            state.copy(
                subtitleTracks = state.subtitleTracks.map { it.copy(isSelected = it.id == trackId) },
                subtitlesDisabled = false
            )
        }
        return ok
    }

    override fun applyTrackPreferences(preferences: VideoTrackPreferences) {
        currentTrackPreferences = preferences
        val state = _uiState.value
        if (state.audioTracks.isNotEmpty() || state.subtitleTracks.isNotEmpty() || preferences.subtitlesExplicitlyDisabled) {
            applyTrackPreferencesInternal(preferences, state.audioTracks, state.subtitleTracks)
        }
    }

    private fun applyTrackPreferencesInternal(
        preferences: VideoTrackPreferences,
        audioTracks: List<VideoTrackOption>,
        subtitleTracks: List<VideoTrackOption>
    ) {
        val matchedAudio = VideoTrackPreferenceMatcher.matchBestAudioTrack(audioTracks, preferences)
        if (matchedAudio != null && !matchedAudio.isSelected) {
            selectAudioTrack(matchedAudio.id)
        }
        if (preferences.subtitlesExplicitlyDisabled) {
            selectSubtitleTrack(null)
        } else {
            val matchedSub = VideoTrackPreferenceMatcher.matchBestSubtitleTrack(subtitleTracks, preferences)
            if (matchedSub != null && !matchedSub.isSelected) {
                selectSubtitleTrack(matchedSub.id)
            }
        }
    }

    fun applyAspectMode(mode: VideoAspectMode) {
        runCatching {
            val ui = _uiState.value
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
                    // 原始尺寸若超出屏幕（如 4K 片源播在 1080p 电视），自动退回等比缩小防止裁剪溢出
                    val exceeds = VideoAspectRatioMath.exceedsContainer(
                        containerWidthPx = containerWidthPx,
                        containerHeightPx = containerHeightPx,
                        videoWidth = ui.videoWidth,
                        videoHeight = ui.videoHeight,
                        pixelWidthHeightRatio = ui.pixelWidthHeightRatio
                    )
                    vlcPlayer.videoScale = if (exceeds) {
                        VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT
                    } else {
                        VlcMediaPlayer.ScaleType.SURFACE_ORIGINAL
                    }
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
            playbackContext = playbackContext,
            trackPreferences = currentTrackPreferences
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
