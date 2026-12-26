package com.maifeipin.webmusic.ui.video.player

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.AdtsExtractor
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.maifeipin.webmusic.core.cache.MediaCacheManager
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.runtime.AppRuntime
import com.maifeipin.webmusic.core.storage.MediaImportFilter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.IOException

/**
 * 绑定在 Media3 [MediaItem.LocalConfiguration.tag] 上的不可变播放会话身份：
 * 确保 `Player.STATE_ENDED` 回调严格校验真正触发完播的 MediaItem 来源，
 * 杜绝切集或切核期间旧媒体异步事件误读可变成员变量而误标新剧集完播。
 */
data class ExoPlaybackSessionTag(
    val sessionId: Long,
    val mediaId: Int,
    val launchNonce: Int
)

/**
 * ExoPlayer 控制器层事件来源校验器（纯 Kotlin 可测）：
 * 仅当触发 `STATE_ENDED` 的 MediaItem 携带的不可变 [ExoPlaybackSessionTag]
 * 与当前活跃 `(expectedSessionId, expectedMediaId, expectedLaunchNonce)` 完全一致时才允许放行。
 */
internal object ExoSessionIdentityGuard {
    fun verifyEndedSource(
        sourceTag: Any?,
        expectedSessionId: Long,
        expectedMediaId: Int,
        expectedLaunchNonce: Int
    ): ExoPlaybackSessionTag? {
        val tag = sourceTag as? ExoPlaybackSessionTag ?: return null
        if (tag.sessionId <= 0L || tag.mediaId <= 0 || tag.launchNonce <= 0) return null
        if (tag.sessionId != expectedSessionId ||
            tag.mediaId != expectedMediaId ||
            tag.launchNonce != expectedLaunchNonce
        ) {
            return null
        }
        return tag
    }
}

data class ExoRuntimeTelemetry(
    val videoDecoderName: String? = null,
    val audioDecoderName: String? = null,
    val videoMimeType: String? = null,
    val audioMimeType: String? = null,
    val audioChannelCount: Int = 0,
    val droppedFrames: Long = 0L,
    val hasNetworkLoadError: Boolean = false,
    val hasStreamMetadataOrDecoder: Boolean = false,
    val mediaOpenAtMs: Long = 0L
)

/**
 * Media3 / ExoPlayer 统一播放器控制器适配器（Lite 与 Full 共享）：
 * - 统一管理生命周期（prepare / onHostStart / onHostStop / release）；
 * - 实时检测「存在视频轨但不受支持」（如 TS MPEG-2 / H.264 10bit）并上报运行时故障；
 * - 严格区分网络 IO 错误与解复用/解码错误，防止网络故障误触发 LibVLC 兜底；
 * - 跨内核切换时提供精准实时快照（位置 / 播放暂停 / 倍速 / 画面比例）。
 */
@OptIn(UnstableApi::class)
class ExoVideoPlayerController(
    private val appContext: Context,
    private val onPlaybackConfirmed: (songId: Int, width: Int, height: Int) -> Unit = { _, _, _ -> },
    private val onPlaybackEnded: (sessionId: Long, mediaId: Int, launchNonce: Int, durationMs: Long) -> Unit = { _, _, _, _ -> },
    private val onRuntimeFailure: (kind: RuntimeFailureKind, error: ClassifiedVideoError, errorCode: Int) -> Unit = { _, _, _ -> }
) : VideoPlayerController {

    override val engineType: VideoEngineType = VideoEngineType.EXO
    override val capabilities: VideoEngineCapabilities = VideoEngineCapabilities.EXO_DEFAULT

    val exoPlayer: ExoPlayer = buildExoPlayer(appContext)

    private val _uiState = MutableStateFlow(
        VideoUiState(
            engineType = VideoEngineType.EXO,
            capabilities = capabilities
        )
    )
    override val uiState: StateFlow<VideoUiState> = _uiState.asStateFlow()

    private val _progress = MutableStateFlow(VideoProgressSnapshot())
    override val progress: StateFlow<VideoProgressSnapshot> = _progress.asStateFlow()

    private val _telemetry = MutableStateFlow(ExoRuntimeTelemetry())
    val telemetry: StateFlow<ExoRuntimeTelemetry> = _telemetry.asStateFlow()

    private var boundPlayerView: PlayerView? = null
    private var wasStoppedByHost: Boolean = false
    private var activeSongId: Int = -1
    private var activeSessionId: Long = 0L
    private var activeLaunchNonce: Int = 0
    private var firstFrameLogged: Boolean = false
    private var playbackConfirmedReported: Boolean = false
    private var lastVideoWidth: Int = 0
    private var lastVideoHeight: Int = 0
    private var unsupportedVideoTrackReported: Boolean = false
    private var pendingSeekStartMs: Long = 0L
    private var totalDroppedFrames: Long = 0L
    private var isActiveEngine: Boolean = true
    private var released: Boolean = false
    private var currentTrackPreferences: VideoTrackPreferences = VideoTrackPreferences()
    private var trackPreferencesAppliedForMedia: Boolean = false
    private var audioTrackBindings: Map<String, Pair<Tracks.Group, Int>> = emptyMap()
    private var subtitleTrackBindings: Map<String, Pair<Tracks.Group, Int>> = emptyMap()

    private fun tryConfirmPlayback() {
        if (!isActiveEngine || released || playbackConfirmedReported) return
        if (!firstFrameLogged) return
        val ready = exoPlayer.playbackState == Player.STATE_READY
        if (!ready) return
        if (exoPlayer.playWhenReady && !exoPlayer.isPlaying) return
        playbackConfirmedReported = true
        val width = lastVideoWidth.takeIf { it > 0 } ?: exoPlayer.videoFormat?.width ?: 0
        val height = lastVideoHeight.takeIf { it > 0 } ?: exoPlayer.videoFormat?.height ?: 0
        _uiState.update {
            it.copy(
                playbackConfirmed = true,
                isBuffering = false,
                videoWidth = if (width > 0) width else it.videoWidth,
                videoHeight = if (height > 0) height else it.videoHeight
            )
        }
        onPlaybackConfirmed(activeSongId, width, height)
    }

    private val analyticsListener = object : AnalyticsListener {
        override fun onRenderedFirstFrame(
            eventTime: AnalyticsListener.EventTime,
            output: Any,
            renderTimeMs: Long
        ) {
            if (!isActiveEngine || firstFrameLogged) return
            firstFrameLogged = true
            val openAt = _telemetry.value.mediaOpenAtMs
            val costMs = if (openAt > 0L) SystemClock.elapsedRealtime() - openAt else 0L
            val vFmt = exoPlayer.videoFormat
            val aFmt = exoPlayer.audioFormat
            val width = vFmt?.width ?: 0
            val height = vFmt?.height ?: 0
            if (width > 0 && height > 0) {
                lastVideoWidth = width
                lastVideoHeight = height
            }
            Log.i(
                VIDEO_PERF_TAG,
                "flavor=${AppRuntime.buildInfo.playerFlavor} engine=EXO event=first-frame song=$activeSongId cost=${costMs}ms " +
                    "v=${vFmt?.sampleMimeType ?: "none"}(${width}x${height}) " +
                    "a=${aFmt?.sampleMimeType ?: "none"}(ch=${aFmt?.channelCount ?: 0})"
            )
            _telemetry.update {
                it.copy(
                    videoMimeType = vFmt?.sampleMimeType ?: it.videoMimeType,
                    audioMimeType = aFmt?.sampleMimeType ?: it.audioMimeType,
                    audioChannelCount = aFmt?.channelCount?.takeIf { ch -> ch > 0 } ?: it.audioChannelCount,
                    hasNetworkLoadError = false,
                    hasStreamMetadataOrDecoder = true
                )
            }
            _uiState.update {
                it.copy(
                    firstFrameRendered = true,
                    videoWidth = if (width > 0) width else it.videoWidth,
                    videoHeight = if (height > 0) height else it.videoHeight
                )
            }
            // 仅当播放器真实进入 STATE_READY（且 playWhenReady 时已在播）才确认播放成功，
            // 避免渲染出缓冲预览帧却卡死在 STATE_BUFFERING 时被误记为成功内核。
            tryConfirmPlayback()
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long
        ) {
            if (!isActiveEngine || droppedFrames <= 0) return
            totalDroppedFrames += droppedFrames
            _telemetry.update { it.copy(droppedFrames = totalDroppedFrames) }
            Log.i(
                VIDEO_PERF_TAG,
                "flavor=${AppRuntime.buildInfo.playerFlavor} engine=EXO event=dropped-frames song=$activeSongId batch=$droppedFrames total=$totalDroppedFrames"
            )
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            if (!isActiveEngine) return
            _telemetry.update {
                it.copy(
                    videoDecoderName = decoderName,
                    hasStreamMetadataOrDecoder = true
                )
            }
            Log.i(
                VIDEO_PERF_TAG,
                "flavor=${AppRuntime.buildInfo.playerFlavor} engine=EXO event=video-decoder song=$activeSongId name=$decoderName init=${initializationDurationMs}ms"
            )
        }

        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long
        ) {
            if (!isActiveEngine) return
            _telemetry.update {
                it.copy(
                    audioDecoderName = decoderName,
                    hasStreamMetadataOrDecoder = true
                )
            }
            Log.i(
                VIDEO_PERF_TAG,
                "flavor=${AppRuntime.buildInfo.playerFlavor} engine=EXO event=audio-decoder song=$activeSongId name=$decoderName init=${initializationDurationMs}ms"
            )
        }

        override fun onLoadError(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
            error: IOException,
            wasCanceled: Boolean
        ) {
            if (!isActiveEngine || wasCanceled) return
            _telemetry.update { it.copy(hasNetworkLoadError = true) }
        }

        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData
        ) {
            if (!isActiveEngine) return
            if (loadEventInfo.bytesLoaded > 0L) {
                _telemetry.update { it.copy(hasNetworkLoadError = false) }
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (!isActiveEngine) return
            if (videoSize.width > 0 && videoSize.height > 0) {
                val par = videoSize.pixelWidthHeightRatio
                    .takeIf { it.isFinite() && it > 0.1f && it < 10f } ?: 1.0f
                _uiState.update {
                    it.copy(
                        videoWidth = videoSize.width,
                        videoHeight = videoSize.height,
                        pixelWidthHeightRatio = par
                    )
                }
            }
            Log.d(
                VIDEO_PLAYER_TAG,
                "video size=${videoSize.width}x${videoSize.height} par=${videoSize.pixelWidthHeightRatio}"
            )
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isActiveEngine) return
            _uiState.update { it.copy(isPlaying = isPlaying) }
            if (isPlaying) {
                _telemetry.update { it.copy(hasNetworkLoadError = false) }
                tryConfirmPlayback()
            }
            refreshProgress()
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (!isActiveEngine) return
            val videoGroups = tracks.groups
                .filter { it.type == C.TRACK_TYPE_VIDEO }
                .map { group ->
                    val mimes = (0 until group.length).mapNotNull { idx ->
                        group.getTrackFormat(idx).sampleMimeType
                    }
                    val anySupported = (0 until group.length).any { idx -> group.isTrackSupported(idx) }
                    VideoTrackGroupSummary(
                        hasTracks = group.length > 0,
                        hasAnySupportedTrack = anySupported,
                        sampleMimeTypes = mimes
                    )
                }
            val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
            val firstVideoMime = videoGroups.firstOrNull()?.sampleMimeTypes?.firstOrNull()
            val firstAudioFmt = audioGroups.firstOrNull()?.takeIf { it.length > 0 }?.getTrackFormat(0)
            if (videoGroups.isNotEmpty() || audioGroups.isNotEmpty()) {
                _telemetry.update {
                    it.copy(
                        videoMimeType = firstVideoMime ?: it.videoMimeType,
                        audioMimeType = firstAudioFmt?.sampleMimeType ?: it.audioMimeType,
                        audioChannelCount = firstAudioFmt?.channelCount?.takeIf { ch -> ch > 0 } ?: it.audioChannelCount,
                        hasStreamMetadataOrDecoder = true
                    )
                }
            }

            // 采集音轨与字幕轨道列表，并在新片首次轨道就绪时按语义偏好自动恢复跨内核/跨集轨道设置
            val parsedAudio = mutableListOf<VideoTrackOption>()
            val newAudioBindings = LinkedHashMap<String, Pair<Tracks.Group, Int>>()
            audioGroups.forEachIndexed { gIdx, group ->
                for (tIdx in 0 until group.length) {
                    if (!group.isTrackSupported(tIdx)) continue
                    val fmt = group.getTrackFormat(tIdx)
                    val trackId = "exo_a_${gIdx}_$tIdx"
                    val normLang = VideoTrackPreferenceMatcher.normalizeLanguageCode(fmt.language)
                        ?: VideoTrackPreferenceMatcher.normalizeLanguageCode(fmt.label)
                    val option = VideoTrackOption(
                        id = trackId,
                        kind = VideoTrackKind.AUDIO,
                        label = VideoTrackPreferenceMatcher.buildAudioLabel(
                            rawLabel = fmt.label,
                            rawLanguage = fmt.language,
                            channelCount = fmt.channelCount.coerceAtLeast(0),
                            mimeType = fmt.sampleMimeType,
                            fallbackIndex = parsedAudio.size
                        ),
                        language = normLang,
                        channelCount = fmt.channelCount.coerceAtLeast(0),
                        mimeType = fmt.sampleMimeType,
                        isSelected = group.isTrackSelected(tIdx)
                    )
                    parsedAudio.add(option)
                    newAudioBindings[trackId] = group to tIdx
                }
            }

            val parsedSubtitles = mutableListOf<VideoTrackOption>()
            val newSubtitleBindings = LinkedHashMap<String, Pair<Tracks.Group, Int>>()
            textGroups.forEachIndexed { gIdx, group ->
                for (tIdx in 0 until group.length) {
                    if (!group.isTrackSupported(tIdx)) continue
                    val fmt = group.getTrackFormat(tIdx)
                    val trackId = "exo_s_${gIdx}_$tIdx"
                    val normLang = VideoTrackPreferenceMatcher.normalizeLanguageCode(fmt.language)
                        ?: VideoTrackPreferenceMatcher.normalizeLanguageCode(fmt.label)
                    val option = VideoTrackOption(
                        id = trackId,
                        kind = VideoTrackKind.SUBTITLE,
                        label = VideoTrackPreferenceMatcher.buildSubtitleLabel(
                            rawLabel = fmt.label,
                            rawLanguage = fmt.language,
                            mimeType = fmt.sampleMimeType,
                            fallbackIndex = parsedSubtitles.size
                        ),
                        language = normLang,
                        mimeType = fmt.sampleMimeType,
                        isSelected = group.isTrackSelected(tIdx)
                    )
                    parsedSubtitles.add(option)
                    newSubtitleBindings[trackId] = group to tIdx
                }
            }
            audioTrackBindings = newAudioBindings
            subtitleTrackBindings = newSubtitleBindings
            val textTypeDisabled = exoPlayer.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
            val anySubSelected = parsedSubtitles.any { it.isSelected }
            _uiState.update {
                it.copy(
                    audioTracks = parsedAudio,
                    subtitleTracks = parsedSubtitles,
                    subtitlesDisabled = textTypeDisabled || !anySubSelected
                )
            }
            if (!trackPreferencesAppliedForMedia && (parsedAudio.isNotEmpty() || parsedSubtitles.isNotEmpty())) {
                trackPreferencesAppliedForMedia = true
                applyTrackPreferencesInternal(currentTrackPreferences, parsedAudio, parsedSubtitles)
            }

            if (!unsupportedVideoTrackReported && VideoEngineSelector.hasUnsupportedOnlyVideoTrack(videoGroups)) {
                unsupportedVideoTrackReported = true
                val mimeLabel = videoGroups.flatMap { it.sampleMimeTypes }.distinct().joinToString(", ").ifEmpty { "unknown" }
                Log.w(
                    VIDEO_PERF_TAG,
                    "flavor=${AppRuntime.buildInfo.playerFlavor} engine=EXO event=unsupported-video-track song=$activeSongId mime=$mimeLabel"
                )
                val classified = ClassifiedVideoError(
                    category = VideoErrorCategory.VIDEO_DECODE_UNSUPPORTED,
                    headline = "视频轨不被当前设备支持",
                    message = "检测到视频编码（$mimeLabel）超出当前系统硬解/软解支持范围。",
                    codeLabel = "NO_SUPPORTED_VIDEO_TRACK",
                    causeDetail = mimeLabel
                )
                onRuntimeFailure(
                    RuntimeFailureKind.VIDEO_TRACK_UNSUPPORTED,
                    classified,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
                )
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            if (!isActiveEngine) return
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                pendingSeekStartMs = SystemClock.elapsedRealtime()
                Log.i(
                    VIDEO_PERF_TAG,
                    "flavor=${AppRuntime.buildInfo.playerFlavor} engine=EXO event=seek-start song=$activeSongId targetMs=${newPosition.positionMs}"
                )
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (!isActiveEngine) return
            val buffering = playbackState == Player.STATE_BUFFERING
            val dur = exoPlayer.duration.takeIf { it > 0L } ?: 0L
            _uiState.update {
                it.copy(
                    isBuffering = buffering,
                    durationMs = if (dur > 0L) dur else it.durationMs,
                    error = if (playbackState == Player.STATE_READY) null else it.error
                )
            }
            if (playbackState == Player.STATE_READY) {
                tryConfirmPlayback()
                if (pendingSeekStartMs > 0L) {
                    val seekCost = SystemClock.elapsedRealtime() - pendingSeekStartMs
                    pendingSeekStartMs = 0L
                    Log.i(
                        VIDEO_PERF_TAG,
                        "flavor=${AppRuntime.buildInfo.playerFlavor} engine=EXO event=seek-ready song=$activeSongId cost=${seekCost}ms posMs=${exoPlayer.currentPosition}"
                    )
                }
            } else if (playbackState == Player.STATE_ENDED) {
                val verified = ExoSessionIdentityGuard.verifyEndedSource(
                    sourceTag = exoPlayer.currentMediaItem?.localConfiguration?.tag,
                    expectedSessionId = activeSessionId,
                    expectedMediaId = activeSongId,
                    expectedLaunchNonce = activeLaunchNonce
                )
                if (verified != null) {
                    onPlaybackEnded(verified.sessionId, verified.mediaId, verified.launchNonce, currentDurationMs())
                } else {
                    Log.d(
                        VIDEO_PERF_TAG,
                        "engine=EXO event=ignored-unverified-ended tag=${exoPlayer.currentMediaItem?.localConfiguration?.tag} " +
                            "expected=($activeSessionId,$activeSongId,$activeLaunchNonce)"
                    )
                }
            }
            refreshProgress()
        }

        override fun onPlayerError(error: PlaybackException) {
            if (!isActiveEngine) return
            val classified = classifyExoPlaybackError(error)
            val failureKind = VideoEngineSelector.classifyRuntimeFailure(classified, error.errorCode)
            Log.e(
                VIDEO_PERF_TAG,
                "flavor=${AppRuntime.buildInfo.playerFlavor} engine=EXO event=error song=$activeSongId category=${classified.category} kind=$failureKind code=${error.errorCodeName} cause=${classified.causeDetail}",
                error
            )
            _uiState.update {
                it.copy(
                    isBuffering = false,
                    isPlaying = false,
                    error = classified
                )
            }
            onRuntimeFailure(failureKind, classified, error.errorCode)
        }
    }

    init {
        exoPlayer.addAnalyticsListener(analyticsListener)
        exoPlayer.addListener(playerListener)
    }

    fun bindPlayerView(playerView: PlayerView?) {
        boundPlayerView = playerView
        if (playerView != null) {
            applyAspectModeToView(playerView, _uiState.value.aspectMode)
        }
    }

    fun setEngineStandbyWithPlaceholder(song: MediaFileDto) {
        isActiveEngine = false
        activeSongId = song.id
        activeSessionId = 0L
        activeLaunchNonce = 0
        val metadata = buildMediaMetadata(song)
        val placeholderItem = MediaItem.Builder()
            .setUri(Uri.parse("webmusic://video/${song.id}"))
            .setMediaId("video_${song.id}")
            .setMediaMetadata(metadata)
            .build()
        exoPlayer.stop()
        exoPlayer.setMediaItem(placeholderItem)
        _uiState.update {
            it.copy(
                isPlaying = false,
                isBuffering = false,
                firstFrameRendered = false,
                playbackConfirmed = false,
                error = null
            )
        }
    }

    override fun prepare(request: VideoMediaRequest) {
        if (released) return
        isActiveEngine = true
        activeSongId = request.song.id
        activeSessionId = request.sessionId
        activeLaunchNonce = request.launchNonce
        firstFrameLogged = false
        playbackConfirmedReported = false
        lastVideoWidth = 0
        lastVideoHeight = 0
        unsupportedVideoTrackReported = false
        pendingSeekStartMs = 0L
        totalDroppedFrames = 0L
        currentTrackPreferences = request.launchOptions.trackPreferences
        trackPreferencesAppliedForMedia = false
        audioTrackBindings = emptyMap()
        subtitleTrackBindings = emptyMap()

        // 在 prepare 前先清除上一片残留的轨道覆盖，但保留用户显式关闭字幕的语义状态
        runCatching {
            val cleanParams = exoPlayer.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, currentTrackPreferences.subtitlesExplicitlyDisabled)
                .build()
            exoPlayer.trackSelectionParameters = cleanParams
        }

        val openAt = SystemClock.elapsedRealtime()
        val launch = request.launchOptions
        val startPosMs = (launch.startPositionMs ?: 0L).coerceAtLeast(0L)

        _telemetry.value = ExoRuntimeTelemetry(mediaOpenAtMs = openAt)
        _uiState.update {
            it.copy(
                engineType = VideoEngineType.EXO,
                isPlaying = false,
                isBuffering = true,
                firstFrameRendered = false,
                playbackConfirmed = false,
                durationMs = 0L,
                videoWidth = 0,
                videoHeight = 0,
                pixelWidthHeightRatio = 1.0f,
                playbackSpeed = launch.playbackSpeed,
                aspectMode = launch.aspectMode,
                audioTracks = emptyList(),
                subtitleTracks = emptyList(),
                subtitlesDisabled = currentTrackPreferences.subtitlesExplicitlyDisabled,
                error = null
            )
        }
        _progress.value = VideoProgressSnapshot(positionMs = startPosMs, durationMs = 0L, bufferedPositionMs = 0L)

        val metadata = buildMediaMetadata(request.song)
        val sessionTag = ExoPlaybackSessionTag(
            sessionId = request.sessionId,
            mediaId = request.song.id,
            launchNonce = request.launchNonce
        )
        val localPath = request.localFilePath
        if (!localPath.isNullOrEmpty()) {
            val uri = MediaImportFilter.toPlayableUri(localPath)
            val mediaItem = MediaItem.Builder()
                .setUri(uri)
                .setMediaId("video_${request.song.id}_${request.sessionId}_${request.launchNonce}")
                .setTag(sessionTag)
                .setMediaMetadata(metadata)
                .build()
            exoPlayer.setMediaItem(mediaItem, startPosMs)
        } else {
            val streamUrl = "${request.serverUrl.trimEnd('/')}/api/media/stream/${request.song.id}"
            val okHttpClient = WebMusicNetwork.createClientWithToken(request.token ?: "", readTimeoutSeconds = 60)
                .newBuilder()
                .retryOnConnectionFailure(true)
                .build()
            val cacheDataSourceFactory = MediaCacheManager.createCacheDataSourceFactory(
                appContext,
                okHttpClient
            )
            val extractorsFactory = DefaultExtractorsFactory()
                .setConstantBitrateSeekingEnabled(true)
                .setAdtsExtractorFlags(AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
            val mediaSourceFactory = DefaultMediaSourceFactory(appContext, extractorsFactory)
                .setDataSourceFactory(cacheDataSourceFactory)
            val cacheKey = "video_${request.storageServerUrl.trimEnd('/')}_${request.song.id}_${request.song.contentVersion ?: request.song.fileHash ?: ""}"
            val mediaItem = MediaItem.Builder()
                .setUri(Uri.parse(streamUrl))
                .setMediaId("video_${request.song.id}_${request.sessionId}_${request.launchNonce}")
                .setTag(sessionTag)
                .setCustomCacheKey(cacheKey)
                .setMediaMetadata(metadata)
                .build()
            val mediaSource = mediaSourceFactory.createMediaSource(mediaItem)
            exoPlayer.setMediaSource(mediaSource, startPosMs)
        }

        exoPlayer.playWhenReady = launch.playWhenReady
        runCatching { exoPlayer.setPlaybackSpeed(launch.playbackSpeed) }
        boundPlayerView?.let { applyAspectModeToView(it, launch.aspectMode) }
        exoPlayer.prepare()
    }

    override fun play() {
        if (!released && isActiveEngine) exoPlayer.play()
    }

    override fun pause() {
        if (!released && isActiveEngine) exoPlayer.pause()
    }

    override fun togglePlayPause() {
        if (!released && isActiveEngine) {
            if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
        }
    }

    override fun seekTo(positionMs: Long) {
        if (!released && isActiveEngine) {
            exoPlayer.seekTo(positionMs.coerceAtLeast(0L))
            refreshProgress()
        }
    }

    override fun setPlaybackSpeed(speed: Float) {
        _uiState.update { it.copy(playbackSpeed = speed) }
        if (!released) {
            runCatching { exoPlayer.setPlaybackSpeed(speed) }
        }
    }

    override fun setAspectMode(mode: VideoAspectMode) {
        _uiState.update { it.copy(aspectMode = mode) }
        boundPlayerView?.let { applyAspectModeToView(it, mode) }
    }

    override fun selectAudioTrack(trackId: String): Boolean {
        if (released || !isActiveEngine) return false
        val binding = audioTrackBindings[trackId] ?: return false
        val (group, trackIndex) = binding
        runCatching {
            val params = exoPlayer.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(trackIndex)))
                .build()
            exoPlayer.trackSelectionParameters = params
        }
        val selectedOption = _uiState.value.audioTracks.firstOrNull { it.id == trackId }
        if (selectedOption != null) {
            currentTrackPreferences = VideoTrackPreferenceMatcher.updateAudioPreference(
                currentTrackPreferences,
                selectedOption
            )
        }
        _uiState.update { state ->
            state.copy(audioTracks = state.audioTracks.map { it.copy(isSelected = it.id == trackId) })
        }
        return true
    }

    override fun selectSubtitleTrack(trackId: String?): Boolean {
        if (released || !isActiveEngine) return false
        if (trackId == null) {
            currentTrackPreferences = VideoTrackPreferenceMatcher.updateSubtitlePreference(
                currentTrackPreferences,
                null
            )
            runCatching {
                val params = exoPlayer.trackSelectionParameters
                    .buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                exoPlayer.trackSelectionParameters = params
            }
            _uiState.update { state ->
                state.copy(
                    subtitleTracks = state.subtitleTracks.map { it.copy(isSelected = false) },
                    subtitlesDisabled = true
                )
            }
            return true
        }
        val binding = subtitleTrackBindings[trackId] ?: return false
        val (group, trackIndex) = binding
        val selectedOption = _uiState.value.subtitleTracks.firstOrNull { it.id == trackId }
        currentTrackPreferences = VideoTrackPreferenceMatcher.updateSubtitlePreference(
            currentTrackPreferences,
            selectedOption
        )
        runCatching {
            val params = exoPlayer.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(trackIndex)))
                .build()
            exoPlayer.trackSelectionParameters = params
        }
        _uiState.update { state ->
            state.copy(
                subtitleTracks = state.subtitleTracks.map { it.copy(isSelected = it.id == trackId) },
                subtitlesDisabled = false
            )
        }
        return true
    }

    override fun applyTrackPreferences(preferences: VideoTrackPreferences) {
        currentTrackPreferences = preferences
        if (released || !isActiveEngine) return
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

    override fun currentPositionMs(): Long {
        if (released) return _progress.value.positionMs
        return exoPlayer.currentPosition.coerceAtLeast(0L)
    }

    override fun currentDurationMs(): Long {
        if (released) return _progress.value.durationMs
        return exoPlayer.duration.takeIf { it > 0L } ?: _uiState.value.durationMs
    }

    fun currentBufferedPositionMs(): Long {
        if (released) return 0L
        return exoPlayer.bufferedPosition.coerceAtLeast(0L)
    }

    fun refreshProgress() {
        if (released || !isActiveEngine) return
        tryConfirmPlayback()
        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
        val dur = exoPlayer.duration.takeIf { it > 0L } ?: _uiState.value.durationMs
        val buf = exoPlayer.bufferedPosition.coerceAtLeast(0L)
        _progress.value = VideoProgressSnapshot(positionMs = pos, durationMs = dur, bufferedPositionMs = buf)
    }

    override fun captureSnapshot(
        isFullscreen: Boolean,
        isLocked: Boolean,
        playbackContext: VideoPlaybackContext
    ): VideoPlaybackSnapshot {
        val state = _uiState.value
        val livePos = if (isActiveEngine && !released) exoPlayer.currentPosition.coerceAtLeast(0L) else _progress.value.positionMs
        val livePlayWhenReady = if (isActiveEngine && !released) exoPlayer.playWhenReady else state.isPlaying
        return VideoPlaybackSnapshot(
            positionMs = livePos,
            playWhenReady = livePlayWhenReady,
            playbackSpeed = state.playbackSpeed,
            aspectMode = state.aspectMode,
            isFullscreen = isFullscreen,
            isLocked = isLocked,
            playbackContext = playbackContext,
            trackPreferences = currentTrackPreferences
        )
    }

    override fun onHostStop() {
        wasStoppedByHost = true
    }

    override fun onHostStart() {
        if (wasStoppedByHost && isActiveEngine && !released) {
            wasStoppedByHost = false
            boundPlayerView?.let { view ->
                // 锁屏重新亮屏后重绑 Surface 并刷新当前帧，防止 SurfaceView 黑屏
                view.player = null
                view.player = exoPlayer
                if (!exoPlayer.isPlaying && exoPlayer.currentPosition > 0L) {
                    exoPlayer.seekTo(exoPlayer.currentPosition)
                }
            }
        }
    }

    override fun release() {
        if (released) return
        released = true
        isActiveEngine = false
        runCatching { exoPlayer.removeListener(playerListener) }
        runCatching { exoPlayer.removeAnalyticsListener(analyticsListener) }
        runCatching { exoPlayer.stop() }
        runCatching { exoPlayer.release() }
        boundPlayerView = null
    }

    private fun applyAspectModeToView(view: PlayerView, mode: VideoAspectMode) {
        // 五档真实比例由外层 VideoAspectRatioMath 渲染框 + PlayerView resizeMode 协同实现：
        // - FIT / ORIGINAL：保持真实 PAR 等比完整呈现（ORIGINAL 由外层框约束原始像素尺寸，超屏时等比缩小）
        // - FILL：等比放大裁切铺满
        // - RATIO_16_9 / RATIO_4_3：外层框约束为精确 16:9 / 4:3，内层 RESIZE_MODE_FILL 真正呈现目标比例
        view.resizeMode = when (mode) {
            VideoAspectMode.FIT,
            VideoAspectMode.ORIGINAL -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            VideoAspectMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            VideoAspectMode.RATIO_16_9,
            VideoAspectMode.RATIO_4_3 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
    }

    private fun buildMediaMetadata(song: MediaFileDto): MediaMetadata =
        MediaMetadata.Builder()
            .setTitle(song.title ?: "未知 MV")
            .setArtist(song.artist ?: "未知艺术家")
            .setAlbumTitle(song.album ?: "")
            .build()

    companion object {
        private fun buildExoPlayer(appContext: Context): ExoPlayer {
            val renderersFactory = DefaultRenderersFactory(appContext).apply {
                setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            }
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
                .setContentType(C.CONTENT_TYPE_MOVIE)
                .build()
            return ExoPlayer.Builder(appContext, renderersFactory)
                .setLoadControl(loadControl)
                .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build()
                .apply {
                    playWhenReady = true
                }
        }
    }
}
