package com.maifeipin.webmusic.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.ui.PlayerView
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import com.maifeipin.webmusic.core.runtime.AppRuntime
import com.maifeipin.webmusic.service.PlaybackService
import com.maifeipin.webmusic.ui.theme.GreenPrimary
import com.maifeipin.webmusic.ui.video.player.ClassifiedVideoError
import com.maifeipin.webmusic.ui.video.player.CountdownTickOutcome
import com.maifeipin.webmusic.ui.video.player.DeviceVideoCapabilities
import com.maifeipin.webmusic.ui.video.player.DeviceVideoCapabilityProber
import com.maifeipin.webmusic.ui.video.player.EngineSelectionDecision
import com.maifeipin.webmusic.ui.video.player.EngineSelectionReason
import com.maifeipin.webmusic.ui.video.player.ExoRuntimeTelemetry
import com.maifeipin.webmusic.ui.video.player.ExoVideoPlayerController
import com.maifeipin.webmusic.ui.video.player.NextEpisodeCountdownState
import com.maifeipin.webmusic.ui.video.player.RuntimeFailureKind
import com.maifeipin.webmusic.ui.video.player.SuccessfulPlaybackRoute
import com.maifeipin.webmusic.ui.video.player.VIDEO_PERF_TAG
import com.maifeipin.webmusic.ui.video.player.VideoAspectMode
import com.maifeipin.webmusic.ui.video.player.VideoAspectRatioMath
import com.maifeipin.webmusic.ui.video.player.VideoCompletionCoordinator
import com.maifeipin.webmusic.ui.video.player.VideoCompletionOutcome
import com.maifeipin.webmusic.ui.video.player.VideoEngineCapabilities
import com.maifeipin.webmusic.ui.video.player.VideoEngineMemoryStore
import com.maifeipin.webmusic.ui.video.player.VideoEngineMode
import com.maifeipin.webmusic.ui.video.player.VideoEngineSelector
import com.maifeipin.webmusic.ui.video.player.VideoEngineType
import com.maifeipin.webmusic.ui.video.player.VideoErrorCategory
import com.maifeipin.webmusic.ui.video.player.VideoFallbackEngine
import com.maifeipin.webmusic.ui.video.player.VideoMediaRequest
import com.maifeipin.webmusic.ui.video.player.VideoPlayerController
import com.maifeipin.webmusic.ui.video.player.VideoProgressSnapshot
import com.maifeipin.webmusic.ui.video.player.VideoSwitchLaunchOptions
import com.maifeipin.webmusic.ui.video.player.VideoTrackOption
import com.maifeipin.webmusic.ui.video.player.VideoTrackPreferenceMatcher
import com.maifeipin.webmusic.ui.video.player.VideoTrackPreferences
import com.maifeipin.webmusic.ui.video.player.openInExternalPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private data class CoreCommittedEngineLaunch(
    val sessionId: Long,
    val mediaId: Int,
    val nonce: Int,
    val decision: EngineSelectionDecision,
    val launchOptions: VideoSwitchLaunchOptions,
    val rememberedRoute: SuccessfulPlaybackRoute?
)

/**
 * 手机与 TV 共享的唯一视频播放核心句柄：
 * 统一对外暴露播放状态、高频独立进度流（不引发整页重组）、轨道/比例/倍速/切核/完播倒计时操作。
 */
@Stable
class VideoPlayerCoreHandle internal constructor(
    val song: MediaFileDto,
    val serverUrl: String,
    val storageServerUrl: String,
    val localFilePath: String?,
    val effectivePlaylist: List<MediaFileDto>,
    val currentIndex: Int,
    val previousEpisode: MediaFileDto?,
    val nextEpisode: MediaFileDto?,
    val watchRepository: VideoWatchRepository,
    val username: String?,
    val activeEngine: VideoEngineType,
    val useNativeFallback: Boolean,
    val engineMode: VideoEngineMode,
    val activeDecision: EngineSelectionDecision,
    val rememberedRoute: SuccessfulPlaybackRoute?,
    val fallbackHistory: List<String>,
    val deviceCapabilities: DeviceVideoCapabilities,
    val capabilities: VideoEngineCapabilities,
    val isPlaying: Boolean,
    val isBuffering: Boolean,
    val classifiedError: ClassifiedVideoError?,
    val playbackSpeed: Float,
    val aspectMode: VideoAspectMode,
    val isLocked: Boolean,
    val trackPreferences: VideoTrackPreferences,
    val audioTracks: List<VideoTrackOption>,
    val subtitleTracks: List<VideoTrackOption>,
    val subtitlesDisabled: Boolean,
    val videoWidth: Int,
    val videoHeight: Int,
    val pixelWidthHeightRatio: Float,
    val videoResolutionText: String?,
    val exoTelemetry: ExoRuntimeTelemetry,
    val vlcVideoCodecLabel: String?,
    val vlcAudioCodecLabel: String?,
    val vlcStartupTiming: String?,
    val countdownState: NextEpisodeCountdownState?,
    val nativeControlsVisible: Boolean,
    val exoPlayerView: PlayerView?,
    val progressFlow: StateFlow<VideoProgressSnapshot>,
    val play: () -> Unit,
    val pause: () -> Unit,
    val togglePlayPause: () -> Unit,
    val seekTo: (Long) -> Unit,
    val setPlaybackSpeed: (Float) -> Unit,
    val setAspectMode: (VideoAspectMode) -> Unit,
    val setLocked: (Boolean) -> Unit,
    val selectAudioTrack: (String) -> Unit,
    val selectSubtitleTrack: (String?) -> Unit,
    val setEngineMode: (VideoEngineMode) -> Unit,
    val switchEngineManual: (VideoEngineType) -> Unit,
    val clearRememberedRoute: () -> Unit,
    val retry: () -> Unit,
    val replayCurrent: () -> Unit,
    val playNextFromCountdownNow: () -> Unit,
    val cancelCountdown: () -> Unit,
    val selectEpisode: (MediaFileDto) -> Unit,
    val selectRecent: (VideoWatchRecord) -> Unit,
    val openExternalPlayer: () -> Unit,
    val currentPositionMs: () -> Long,
    val currentDurationMs: () -> Long,
    val currentBufferedPositionMs: () -> Long?
)

/**
 * 手机端（[VideoPlayerDialog]）与电视端（TvVideoPlayerScreen）唯一的共享视频播放核心宿主：
 * - 单一双内核路由（[VideoEngineSelector]）、自动兜底（Exo ↔ LibVLC）、单文件策略记忆与卡顿守护；
 * - 单一 MediaSession 桥接（[PlaybackService.attachVideoPlayer] / [PlaybackService.detachVideoPlayer]）；
 * - 单一观看进度持久化与 [VideoCompletionCoordinator] 统一完播出口（杜绝双次切集与覆盖 COMPLETED）；
 * - 跨内核、跨集保留音轨/字幕/关闭字幕语义偏好、倍速、五档真实画面比例与锁屏态；
 * - [useNativeControls] 为 true 时供手机端保留既有 PlayerView / LibVLC 触控条；为 false 时供 TV 端由 Compose 遥控浮层全权接管。
 */
@Composable
fun VideoPlayerCoreHost(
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
    useNativeControls: Boolean = true,
    enableAutoNextCountdown: Boolean = false,
    isFullscreenProvider: () -> Boolean = { true },
    onFullscreenRestoredFromSwitch: ((Boolean) -> Unit)? = null,
    onSelectEpisode: ((MediaFileDto) -> Unit)? = null,
    onSelectRecent: ((VideoWatchRecord) -> Unit)? = null,
    onProgressSaved: (() -> Unit)? = null,
    onWatchCompletionChanged: (() -> Unit)? = null,
    onNativeControlsVisibilityChanged: ((Boolean) -> Unit)? = null,
    accentColor: Color = GreenPrimary,
    overlay: @Composable BoxScope.(VideoPlayerCoreHandle) -> Unit
) {
    val context = LocalContext.current
    val repo = remember(context, watchRepository) {
        watchRepository ?: VideoWatchRepository.create(context)
    }
    val activity = remember(context) { context.findCoreHostActivity() }
    val scope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    LaunchedEffect(Unit) {
        if (useNativeControls) {
            focusManager.clearFocus(force = true)
        }
        keyboardController?.hide()
    }

    val latestPlaybackContext by rememberUpdatedState(playbackContext)
    val latestOnProgressSaved by rememberUpdatedState(onProgressSaved)
    val latestOnWatchCompletionChanged by rememberUpdatedState(onWatchCompletionChanged)
    val latestEnableCountdown by rememberUpdatedState(enableAutoNextCountdown)
    val latestIsFullscreenProvider by rememberUpdatedState(isFullscreenProvider)
    val latestOnFullscreenRestored by rememberUpdatedState(onFullscreenRestoredFromSwitch)
    val latestOnSelectEpisode by rememberUpdatedState(onSelectEpisode)
    val latestOnSelectRecent by rememberUpdatedState(onSelectRecent)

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

    val completionCoordinator = remember { VideoCompletionCoordinator() }
    var activeSessionId by remember { mutableLongStateOf(0L) }
    var countdownState by remember { mutableStateOf<NextEpisodeCountdownState?>(null) }

    // 跨内核、跨集保留的用户播放偏好（倍速、五档比例、锁屏态、语义音轨/字幕/关闭字幕偏好）
    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }
    var aspectMode by remember { mutableStateOf(VideoAspectMode.FIT) }
    var isLockedState by remember { mutableStateOf(false) }
    var trackPreferences by remember { mutableStateOf(VideoTrackPreferences()) }
    var nativeControlsVisible by remember { mutableStateOf(true) }
    var exoPlayerView by remember { mutableStateOf<PlayerView?>(null) }
    var videoResolutionText by remember(song.id) { mutableStateOf<String?>(null) }

    val deviceCapabilities = remember(context) { DeviceVideoCapabilityProber.probe(context) }
    val engineMemoryStore = remember(context) { VideoEngineMemoryStore.getInstance(context) }
    val versionFingerprint = remember(song.id, song.contentVersion, song.fileHash, song.sizeBytes, localFilePath, song.filePath) {
        VideoEngineMemoryStore.buildVersionFingerprint(song, localFilePath)
    }
    val mediaHints = remember(song.id, song.container, song.videoCodec, song.audioCodec, song.filePath, localFilePath) {
        VideoEngineSelector.extractHints(song, localFilePath)
    }

    var engineMode by remember(song.id) { mutableStateOf(VideoEngineMode.AUTO) }
    var rememberedRoute by remember(song.id, versionFingerprint, storageServerUrl) {
        mutableStateOf(
            engineMemoryStore.getRemembered(
                canonicalServerUrl = storageServerUrl,
                mediaId = song.id,
                versionFingerprint = versionFingerprint,
                deviceFingerprint = deviceCapabilities.deviceFingerprint
            )?.routeOrNull()
        )
    }
    var activeDecision by remember(song.id) {
        mutableStateOf(
            VideoEngineSelector.selectInitialEngine(
                hints = mediaHints,
                capabilities = deviceCapabilities,
                supportsVlcFallback = VideoFallbackEngine.SUPPORTS_VLC_FALLBACK,
                mode = VideoEngineMode.AUTO,
                rememberedRoute = rememberedRoute
            )
        )
    }
    var attemptedEngines by remember(song.id) { mutableStateOf(setOf(activeDecision.engine)) }
    var fallbackHistory by remember(song.id) { mutableStateOf<List<String>>(emptyList()) }
    var launchOptions by remember(song.id) {
        mutableStateOf(
            VideoSwitchLaunchOptions(
                startPositionMs = null,
                playWhenReady = true,
                playbackSpeed = playbackSpeed,
                aspectMode = aspectMode,
                isEngineSwitch = false,
                preferSoftwareVideoDecode = activeDecision.preferSoftwareVideoDecode,
                trackPreferences = trackPreferences
            )
        )
    }
    var initialRequestedResumeMs by remember(song.id) { mutableLongStateOf(0L) }
    var retryTrigger by remember { mutableIntStateOf(0) }
    var launchNonceCounter by remember(song.id, localFilePath) { mutableIntStateOf(0) }
    var committedLaunch by remember(song.id, localFilePath) { mutableStateOf<CoreCommittedEngineLaunch?>(null) }

    var isBuffering by remember { mutableStateOf(true) }
    var isVideoPlaying by remember { mutableStateOf(false) }
    var classifiedError by remember { mutableStateOf<ClassifiedVideoError?>(null) }
    var vlcController by remember { mutableStateOf<VideoPlayerController?>(null) }
    var vlcVideoCodecLabel by remember(song.id) { mutableStateOf<String?>(null) }
    var vlcAudioCodecLabel by remember(song.id) { mutableStateOf<String?>(null) }
    var vlcStartupTiming by remember(song.id) { mutableStateOf<String?>(null) }

    val activeEngine = activeDecision.engine
    val useNativeFallback = activeEngine == VideoEngineType.LIBVLC && VideoFallbackEngine.SUPPORTS_VLC_FALLBACK

    val unifiedProgressFlow = remember { MutableStateFlow(VideoProgressSnapshot()) }
    val exoControllerHolder = remember { arrayOfNulls<ExoVideoPlayerController>(1) }
    val triggerEngineSwitchRef = remember { arrayOfNulls<(VideoEngineType, EngineSelectionDecision, Boolean) -> Unit>(1) }

    val latestSong by rememberUpdatedState(song)
    val latestStorageServerUrl by rememberUpdatedState(storageServerUrl)
    val latestVersionFingerprint by rememberUpdatedState(versionFingerprint)
    val latestEngineMode by rememberUpdatedState(engineMode)
    val latestActiveDecision by rememberUpdatedState(activeDecision)
    val latestAttemptedEngines by rememberUpdatedState(attemptedEngines)
    val latestActiveSessionId by rememberUpdatedState(activeSessionId)
    val latestUseNativeFallback by rememberUpdatedState(useNativeFallback)
    val latestVlcController by rememberUpdatedState(vlcController)

    // 双内核唯一完播出口：严格校验回调携带的不可变 (endedSessionId, endedMediaId, endedLaunchNonce)，
    // 彻底杜绝切集/切核后迟到的旧会话异步完播事件误标新集完播或跳过新集
    val handleUnifiedPlaybackCompleted by rememberUpdatedState<(Long, Int, Int, Long) -> Unit> { endedSessionId, endedMediaId, endedLaunchNonce, knownDurationMs ->
        val outcome = completionCoordinator.onPlaybackCompleted(
            sessionId = endedSessionId,
            mediaId = endedMediaId,
            launchNonce = endedLaunchNonce,
            nextEpisode = latestNextEpisode,
            enableCountdown = latestEnableCountdown && latestOnSelectEpisode != null
        )
        if (outcome is VideoCompletionOutcome.IgnoredDuplicate) {
            Log.d(
                VIDEO_PERF_TAG,
                "event=ignored-stale-or-dup-ended endedSid=$endedSessionId endedMedia=$endedMediaId endedNonce=$endedLaunchNonce " +
                    "activeSid=${completionCoordinator.activeSessionId} activeMedia=${completionCoordinator.activeMediaId} activeNonce=${completionCoordinator.activeLaunchNonce}"
            )
            return@rememberUpdatedState
        }
        val dur = knownDurationMs.takeIf { it > 0L } ?: latestSong.resolvedDurationMs()
        repo.markCompleted(
            canonicalServerUrl = latestStorageServerUrl,
            username = username,
            song = latestSong,
            playbackContext = latestPlaybackContext,
            durationMs = dur
        )
        latestOnWatchCompletionChanged?.invoke()
        when (outcome) {
            is VideoCompletionOutcome.AdvanceImmediately -> {
                countdownState = null
                Toast.makeText(
                    context,
                    "自动连播下一集：${outcome.nextEpisode.title ?: "第 ${latestCurrentIndex + 2} 集"}",
                    Toast.LENGTH_SHORT
                ).show()
                latestOnSelectEpisode?.invoke(outcome.nextEpisode)
            }
            is VideoCompletionOutcome.StartCountdown -> {
                countdownState = outcome.state
            }
            VideoCompletionOutcome.CompletedNoNext,
            VideoCompletionOutcome.IgnoredDuplicate -> {
                countdownState = null
            }
        }
    }

    // 4 秒自动连播倒计时驱动（仅 TV 等开启 enableAutoNextCountdown 时生效；代际变化自动取消）
    val activeCountdownSessionId = countdownState?.sessionId
    LaunchedEffect(activeCountdownSessionId) {
        val sid = activeCountdownSessionId ?: return@LaunchedEffect
        while (true) {
            delay(1_000L)
            when (val tick = completionCoordinator.tickCountdown(sid)) {
                is CountdownTickOutcome.Ticked -> {
                    countdownState = tick.state
                }
                is CountdownTickOutcome.Elapsed -> {
                    countdownState = null
                    latestOnSelectEpisode?.invoke(tick.targetEpisode)
                    break
                }
                CountdownTickOutcome.IgnoredStale -> {
                    if (completionCoordinator.countdownState == null) {
                        countdownState = null
                    }
                    break
                }
            }
        }
    }

    val latestOnPlaybackConfirmed by rememberUpdatedState<(Int, Int, Int) -> Unit> { confirmedSongId, width, height ->
        if (confirmedSongId == latestSong.id) {
            if (width > 0 && height > 0) {
                videoResolutionText = "${width}×${height}"
            }
            engineMemoryStore.recordSuccess(
                canonicalServerUrl = latestStorageServerUrl,
                mediaId = latestSong.id,
                versionFingerprint = latestVersionFingerprint,
                deviceFingerprint = deviceCapabilities.deviceFingerprint,
                route = SuccessfulPlaybackRoute.EXO_DEFAULT,
                reason = latestActiveDecision.reason.name
            )
            rememberedRoute = SuccessfulPlaybackRoute.EXO_DEFAULT
        }
    }

    val latestOnRuntimeFailure by rememberUpdatedState<(RuntimeFailureKind, ClassifiedVideoError, Int) -> Unit> { failureKind, error, _ ->
        val fallbackDecision = VideoEngineSelector.decideRuntimeFallback(
            currentEngine = latestActiveDecision.engine,
            attemptedEngines = latestAttemptedEngines,
            mode = latestEngineMode,
            supportsVlcFallback = VideoFallbackEngine.SUPPORTS_VLC_FALLBACK,
            failureKind = failureKind
        )
        if (fallbackDecision != null) {
            Log.w(
                VIDEO_PERF_TAG,
                "flavor=${AppRuntime.buildInfo.playerFlavor} engine=EXO event=auto-fallback song=${latestSong.id} kind=$failureKind target=${fallbackDecision.engine} reason=${fallbackDecision.reason}"
            )
            triggerEngineSwitchRef[0]?.invoke(fallbackDecision.engine, fallbackDecision, false)
        } else {
            classifiedError = error
            isBuffering = false
            isVideoPlaying = false
        }
    }

    val exoController = remember {
        ExoVideoPlayerController(
            appContext = context.applicationContext,
            onPlaybackConfirmed = { confirmedSongId, width, height ->
                latestOnPlaybackConfirmed(confirmedSongId, width, height)
            },
            onPlaybackEnded = { endedSid, endedMediaId, endedNonce, dur ->
                handleUnifiedPlaybackCompleted(endedSid, endedMediaId, endedNonce, dur)
            },
            onRuntimeFailure = { failureKind, error, errorCode ->
                latestOnRuntimeFailure(failureKind, error, errorCode)
            }
        )
    }
    exoControllerHolder[0] = exoController

    val exoUiState by exoController.uiState.collectAsState()
    val exoTelemetry by exoController.telemetry.collectAsState()
    val vlcUiStateState = vlcController?.uiState?.collectAsState()
    val vlcUiState = vlcUiStateState?.value
    val exoPlayer = exoController.exoPlayer
    val sessionBridge = remember(exoPlayer) { VideoFallbackEngine.createSessionBridge(exoPlayer) }

    val triggerEngineSwitch: (VideoEngineType, EngineSelectionDecision, Boolean) -> Unit = { targetEngine, decision, isManual ->
        val currentCtrl: VideoPlayerController =
            if (activeDecision.engine == VideoEngineType.LIBVLC && vlcController != null) {
                vlcController!!
            } else {
                exoController
            }
        val snapshot = currentCtrl.captureSnapshot(
            isFullscreen = latestIsFullscreenProvider(),
            isLocked = isLockedState,
            playbackContext = latestPlaybackContext
        )
        val inheritedPosMs = snapshot.positionMs.takeIf { it > 0L } ?: initialRequestedResumeMs
        val note = if (isManual) {
            "手动切换：${activeDecision.engine.displayName} → ${targetEngine.displayName}"
        } else {
            "自动兜底：${decision.reason.label}"
        }
        if (!isManual && rememberedRoute?.engine == activeDecision.engine) {
            engineMemoryStore.clearForMedia(storageServerUrl, song.id)
            rememberedRoute = null
        }
        val preferSwDecode = decision.preferSoftwareVideoDecode || (
            !isManual && targetEngine == VideoEngineType.LIBVLC && (
                decision.reason == EngineSelectionReason.FALLBACK_VIDEO_DECODE_ERROR ||
                    decision.reason == EngineSelectionReason.FALLBACK_VIDEO_TRACK_UNSUPPORTED
                )
            )
        fallbackHistory = (fallbackHistory + note).takeLast(6)
        attemptedEngines = attemptedEngines + targetEngine
        playbackSpeed = snapshot.playbackSpeed
        aspectMode = snapshot.aspectMode
        isLockedState = snapshot.isLocked
        trackPreferences = snapshot.trackPreferences
        latestOnFullscreenRestored?.invoke(snapshot.isFullscreen)

        val nextLaunchOpts = VideoSwitchLaunchOptions(
            startPositionMs = inheritedPosMs,
            playWhenReady = if (isManual) snapshot.playWhenReady else true,
            playbackSpeed = snapshot.playbackSpeed,
            aspectMode = snapshot.aspectMode,
            isEngineSwitch = true,
            preferSoftwareVideoDecode = preferSwDecode,
            trackPreferences = trackPreferences
        )
        launchOptions = nextLaunchOpts
        classifiedError = null
        isBuffering = true
        isVideoPlaying = false
        completionCoordinator.cancelCountdown()
        countdownState = null
        if (targetEngine == VideoEngineType.LIBVLC) {
            exoController.pause()
        } else {
            vlcController?.pause()
        }
        activeDecision = decision
        val nextNonce = launchNonceCounter + 1
        launchNonceCounter = nextNonce
        val currentSid = latestActiveSessionId
        completionCoordinator.bindLaunchNonce(currentSid, nextNonce)
        committedLaunch = CoreCommittedEngineLaunch(
            sessionId = currentSid,
            mediaId = song.id,
            nonce = nextNonce,
            decision = decision,
            launchOptions = nextLaunchOpts,
            rememberedRoute = rememberedRoute
        )
        if (!isManual) {
            Toast.makeText(context, "已自动切换至 ${targetEngine.displayName}", Toast.LENGTH_SHORT).show()
        }
    }
    triggerEngineSwitchRef[0] = triggerEngineSwitch

    // 记录开播
    LaunchedEffect(song.id, storageServerUrl, username) {
        repo.recordPlaybackStarted(storageServerUrl, username, song, latestPlaybackContext)
        latestOnProgressSaved?.invoke()
    }

    // 同步 ExoPlayer UI 状态（仅当 Exo 为当前活跃内核时）
    LaunchedEffect(exoUiState, useNativeFallback) {
        if (!useNativeFallback) {
            isBuffering = exoUiState.isBuffering
            isVideoPlaying = exoUiState.isPlaying
            if (exoUiState.videoWidth > 0 && exoUiState.videoHeight > 0) {
                videoResolutionText = "${exoUiState.videoWidth}×${exoUiState.videoHeight}"
            }
        }
    }

    // 切集或主动重试：重置会话代际并由 VideoEngineSelector 决策（不可变绑定 sessionId+mediaId+launchNonce）
    LaunchedEffect(song.id, localFilePath, retryTrigger) {
        val nextNonce = launchNonceCounter + 1
        launchNonceCounter = nextNonce
        val newSid = completionCoordinator.startEpisodeSession(song.id, launchNonce = nextNonce)
        activeSessionId = newSid
        countdownState = null
        classifiedError = null
        isBuffering = true
        isVideoPlaying = false
        vlcVideoCodecLabel = null
        vlcAudioCodecLabel = null
        vlcStartupTiming = null

        val remembered = engineMemoryStore.getRemembered(
            canonicalServerUrl = storageServerUrl,
            mediaId = song.id,
            versionFingerprint = versionFingerprint,
            deviceFingerprint = deviceCapabilities.deviceFingerprint
        )?.routeOrNull()
        rememberedRoute = remembered

        val decision = VideoEngineSelector.selectInitialEngine(
            hints = mediaHints,
            capabilities = deviceCapabilities,
            supportsVlcFallback = VideoFallbackEngine.SUPPORTS_VLC_FALLBACK,
            mode = engineMode,
            rememberedRoute = remembered
        )
        val savedResume = if (startFromBeginning) {
            0L
        } else {
            repo.getSavedResumePositionMs(storageServerUrl, username, song.id)
        }
        initialRequestedResumeMs = savedResume
        activeDecision = decision
        attemptedEngines = setOf(decision.engine)
        fallbackHistory = emptyList()
        val initialOpts = VideoSwitchLaunchOptions(
            startPositionMs = savedResume,
            playWhenReady = true,
            playbackSpeed = playbackSpeed,
            aspectMode = aspectMode,
            isEngineSwitch = false,
            preferSoftwareVideoDecode = decision.preferSoftwareVideoDecode,
            trackPreferences = trackPreferences
        )
        launchOptions = initialOpts
        unifiedProgressFlow.value = VideoProgressSnapshot(
            positionMs = savedResume,
            durationMs = song.resolvedDurationMs(),
            bufferedPositionMs = if (decision.engine == VideoEngineType.EXO) 0L else null
        )
        committedLaunch = CoreCommittedEngineLaunch(
            sessionId = newSid,
            mediaId = song.id,
            nonce = nextNonce,
            decision = decision,
            launchOptions = initialOpts,
            rememberedRoute = remembered
        )
    }

    // 按不可变启动令牌提交引擎加载（杜绝首帧双次 prepare）
    val activeLaunch = committedLaunch
    LaunchedEffect(song.id, localFilePath, activeLaunch) {
        if (activeLaunch == null) return@LaunchedEffect
        val decision = activeLaunch.decision
        val currentLaunch = activeLaunch.launchOptions
        Log.i(
            VIDEO_PERF_TAG,
            "flavor=${AppRuntime.buildInfo.playerFlavor} event=open song=${song.id} ext=${mediaHints.extension} " +
                "selected=${decision.engine} route=${decision.route} preferSw=${currentLaunch.preferSoftwareVideoDecode} " +
                "reason=${decision.reason} mode=$engineMode remembered=${activeLaunch.rememberedRoute} " +
                "startMs=${currentLaunch.startPositionMs ?: 0L} switch=${currentLaunch.isEngineSwitch}"
        )
        if (decision.engine == VideoEngineType.LIBVLC && VideoFallbackEngine.SUPPORTS_VLC_FALLBACK) {
            exoController.setEngineStandbyWithPlaceholder(song)
            sessionBridge.setFallbackActive(true)
            return@LaunchedEffect
        }

        sessionBridge.setFallbackActive(false)
        val startMs = (currentLaunch.startPositionMs ?: 0L).coerceAtLeast(0L)
        exoController.prepare(
            VideoMediaRequest(
                song = song,
                serverUrl = serverUrl,
                storageServerUrl = storageServerUrl,
                username = username,
                token = token,
                localFilePath = localFilePath,
                playbackContext = latestPlaybackContext,
                startFromBeginning = startFromBeginning,
                launchOptions = currentLaunch.copy(startPositionMs = startMs),
                sessionId = activeLaunch.sessionId,
                launchNonce = activeLaunch.nonce
            )
        )
        if (!currentLaunch.isEngineSwitch && startMs > 0L) {
            Toast.makeText(
                context,
                "已续播至 ${VideoProgressStore.formatPosition(startMs)}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    // 独立高频进度轮询（仅更新 StateFlow，由进度条局部槽订阅，零顶层整树重组）
    LaunchedEffect(song.id, useNativeFallback, vlcController, isVideoPlaying, isBuffering) {
        while (true) {
            if (useNativeFallback) {
                val ctrl = vlcController
                if (ctrl != null) {
                    val pos = ctrl.currentPositionMs()
                    val dur = ctrl.currentDurationMs().takeIf { it > 0L } ?: song.resolvedDurationMs()
                    unifiedProgressFlow.value = VideoProgressSnapshot(
                        positionMs = pos,
                        durationMs = dur,
                        bufferedPositionMs = null
                    )
                }
            } else {
                exoController.refreshProgress()
                val snap = exoController.progress.value
                val dur = snap.durationMs.takeIf { it > 0L } ?: song.resolvedDurationMs()
                unifiedProgressFlow.value = snap.copy(durationMs = dur)
            }
            delay(if (isVideoPlaying) 300L else 600L)
        }
    }

    // ExoPlayer 持续异常缓冲守护（按相对当前位置的前向缓冲时长判断）
    LaunchedEffect(song.id, activeEngine, activeLaunch?.nonce, engineMode) {
        if (activeLaunch == null ||
            activeEngine != VideoEngineType.EXO ||
            !VideoFallbackEngine.SUPPORTS_VLC_FALLBACK ||
            engineMode != VideoEngineMode.AUTO
        ) {
            return@LaunchedEffect
        }
        val windowStartWall = SystemClock.elapsedRealtime()
        var lastAheadMs = (exoController.currentBufferedPositionMs() - exoController.currentPositionMs()).coerceAtLeast(0L)
        var lastWindowAheadMs = lastAheadMs
        var ticks = 0
        while (true) {
            delay(2_000L)
            ticks++
            exoController.refreshProgress()
            val ui = exoController.uiState.value
            val tel = exoController.telemetry.value
            if (ui.playbackConfirmed || ui.error != null) {
                break
            }
            val now = SystemClock.elapsedRealtime()
            val curPos = exoController.currentPositionMs()
            val curBuffered = exoController.currentBufferedPositionMs()
            val curAhead = (curBuffered - curPos).coerceAtLeast(0L)
            val advance = (curAhead - lastWindowAheadMs).coerceAtLeast(0L)
            if (ticks % 2 == 0) {
                lastWindowAheadMs = lastAheadMs
                lastAheadMs = curAhead
            }
            val elapsed = now - (tel.mediaOpenAtMs.takeIf { it > 0L } ?: windowStartWall)
            val shouldFallback = VideoEngineSelector.shouldTriggerStallFallback(
                extension = mediaHints.extension,
                elapsedSinceOpenMs = elapsed,
                playbackConfirmed = ui.playbackConfirmed,
                isBuffering = ui.isBuffering,
                hasNetworkLoadError = tel.hasNetworkLoadError,
                hasStreamMetadataOrDecoder = tel.hasStreamMetadataOrDecoder,
                bufferAdvanceLastWindowMs = advance,
                currentPositionMs = curPos,
                bufferedPositionMs = curBuffered
            )
            if (shouldFallback) {
                val decision = VideoEngineSelector.decideRuntimeFallback(
                    currentEngine = VideoEngineType.EXO,
                    attemptedEngines = latestAttemptedEngines,
                    mode = latestEngineMode,
                    supportsVlcFallback = VideoFallbackEngine.SUPPORTS_VLC_FALLBACK,
                    failureKind = RuntimeFailureKind.STALLED_BUFFERING
                )
                if (decision != null) {
                    Log.w(
                        VIDEO_PERF_TAG,
                        "flavor=${AppRuntime.buildInfo.playerFlavor} engine=EXO event=stall-fallback song=${song.id} ext=${mediaHints.extension} elapsed=${elapsed}ms pos=${curPos}ms ahead=${curAhead}ms"
                    )
                    triggerEngineSwitchRef[0]?.invoke(decision.engine, decision, false)
                }
                break
            }
        }
    }

    // 唯一 MediaSession 接管
    DisposableEffect(sessionBridge) {
        PlaybackService.attachVideoPlayer(sessionBridge.sessionPlayer)
        onDispose {
            PlaybackService.detachVideoPlayer(sessionBridge.sessionPlayer)
        }
    }

    // 先声明 exoController 释放，确保 LIFO 销毁时先落盘断点再 release
    DisposableEffect(exoController) {
        onDispose {
            exoController.release()
        }
    }

    // 切集或退出时保存 ExoPlayer 断点（严格检查 VideoCompletionCoordinator，绝不覆盖已写入的 COMPLETED）
    DisposableEffect(exoController, song.id) {
        onDispose {
            runCatching {
                if (!latestUseNativeFallback && !completionCoordinator.isSessionCompleted(latestActiveSessionId)) {
                    val pos = exoController.currentPositionMs()
                    val dur = exoController.currentDurationMs()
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
    }

    // ExoPlayer 每 10 秒节流保存进度（仅写本地，不触发网络选集拉取）
    LaunchedEffect(exoController, song.id, isVideoPlaying, useNativeFallback) {
        if (!useNativeFallback && isVideoPlaying) {
            while (true) {
                delay(10_000L)
                if (completionCoordinator.isSessionCompleted(latestActiveSessionId)) continue
                exoController.refreshProgress()
                val pos = exoController.currentPositionMs()
                val dur = exoController.currentDurationMs()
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

    LaunchedEffect(playbackSpeed, song.id, exoController) {
        exoController.setPlaybackSpeed(playbackSpeed)
    }
    LaunchedEffect(aspectMode, song.id, exoController) {
        exoController.setAspectMode(aspectMode)
    }

    // 播放中且无报错时保持屏幕常亮
    DisposableEffect(isVideoPlaying, classifiedError, activity) {
        if (isVideoPlaying && classifiedError == null) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    val activeUiState = if (useNativeFallback) vlcUiState else exoUiState
    val activeCapabilities = if (useNativeFallback) {
        VideoEngineCapabilities.LIBVLC_DEFAULT
    } else {
        exoController.capabilities
    }
    val activeVideoW = activeUiState?.videoWidth ?: 0
    val activeVideoH = activeUiState?.videoHeight ?: 0
    val activePar = activeUiState?.pixelWidthHeightRatio ?: 1.0f

    val activeAudioTracks = activeUiState?.audioTracks.orEmpty()
    val activeSubtitleTracks = activeUiState?.subtitleTracks.orEmpty()
    val activeSubtitlesDisabled = activeUiState?.subtitlesDisabled ?: trackPreferences.subtitlesExplicitlyDisabled

    val handle = VideoPlayerCoreHandle(
        song = song,
        serverUrl = serverUrl,
        storageServerUrl = storageServerUrl,
        localFilePath = localFilePath,
        effectivePlaylist = effectivePlaylist,
        currentIndex = currentIndex,
        previousEpisode = previousEpisode,
        nextEpisode = nextEpisode,
        watchRepository = repo,
        username = username,
        activeEngine = activeEngine,
        useNativeFallback = useNativeFallback,
        engineMode = engineMode,
        activeDecision = activeDecision,
        rememberedRoute = rememberedRoute,
        fallbackHistory = fallbackHistory,
        deviceCapabilities = deviceCapabilities,
        capabilities = activeCapabilities,
        isPlaying = isVideoPlaying,
        isBuffering = isBuffering,
        classifiedError = classifiedError,
        playbackSpeed = playbackSpeed,
        aspectMode = aspectMode,
        isLocked = isLockedState,
        trackPreferences = trackPreferences,
        audioTracks = activeAudioTracks,
        subtitleTracks = activeSubtitleTracks,
        subtitlesDisabled = activeSubtitlesDisabled,
        videoWidth = activeVideoW,
        videoHeight = activeVideoH,
        pixelWidthHeightRatio = activePar,
        videoResolutionText = videoResolutionText,
        exoTelemetry = exoTelemetry,
        vlcVideoCodecLabel = vlcVideoCodecLabel,
        vlcAudioCodecLabel = vlcAudioCodecLabel,
        vlcStartupTiming = vlcStartupTiming,
        countdownState = countdownState,
        nativeControlsVisible = nativeControlsVisible,
        exoPlayerView = exoPlayerView,
        progressFlow = unifiedProgressFlow.asStateFlow(),
        play = {
            if (completionCoordinator.countdownState != null) {
                completionCoordinator.cancelCountdown()
                countdownState = null
            }
            if (latestUseNativeFallback) latestVlcController?.play() else exoController.play()
        },
        pause = {
            if (completionCoordinator.countdownState != null) {
                completionCoordinator.cancelCountdown()
                countdownState = null
            }
            if (latestUseNativeFallback) latestVlcController?.pause() else exoController.pause()
        },
        togglePlayPause = {
            if (completionCoordinator.countdownState != null) {
                completionCoordinator.cancelCountdown()
                countdownState = null
            }
            if (latestUseNativeFallback) latestVlcController?.togglePlayPause() else exoController.togglePlayPause()
        },
        seekTo = { targetMs ->
            val safe = targetMs.coerceAtLeast(0L)
            val dur = (if (latestUseNativeFallback) latestVlcController?.currentDurationMs() else exoController.currentDurationMs())
                ?.takeIf { it > 0L } ?: song.resolvedDurationMs()
            val clamped = if (dur > 0L) safe.coerceIn(0L, dur) else safe
            if (completionCoordinator.countdownState != null || completionCoordinator.isSessionCompleted(latestActiveSessionId)) {
                completionCoordinator.resetCompletionForReplay()
                countdownState = null
            }
            if (latestUseNativeFallback) {
                latestVlcController?.seekTo(clamped)
            } else {
                exoController.seekTo(clamped)
            }
            unifiedProgressFlow.value = unifiedProgressFlow.value.copy(positionMs = clamped)
        },
        setPlaybackSpeed = { speed ->
            if (completionCoordinator.countdownState != null) {
                completionCoordinator.cancelCountdown()
                countdownState = null
            }
            playbackSpeed = speed
            if (latestUseNativeFallback) latestVlcController?.setPlaybackSpeed(speed)
            else exoController.setPlaybackSpeed(speed)
        },
        setAspectMode = { mode ->
            if (completionCoordinator.countdownState != null) {
                completionCoordinator.cancelCountdown()
                countdownState = null
            }
            aspectMode = mode
            if (latestUseNativeFallback) latestVlcController?.setAspectMode(mode)
            else exoController.setAspectMode(mode)
        },
        setLocked = { locked -> isLockedState = locked },
        selectAudioTrack = { trackId ->
            if (completionCoordinator.countdownState != null) {
                completionCoordinator.cancelCountdown()
                countdownState = null
            }
            val ctrl = if (latestUseNativeFallback) latestVlcController else exoController
            val chosen = activeAudioTracks.firstOrNull { it.id == trackId }
            if (chosen != null) {
                trackPreferences = VideoTrackPreferenceMatcher.updateAudioPreference(trackPreferences, chosen)
            }
            ctrl?.selectAudioTrack(trackId)
        },
        selectSubtitleTrack = { trackId ->
            if (completionCoordinator.countdownState != null) {
                completionCoordinator.cancelCountdown()
                countdownState = null
            }
            val ctrl = if (latestUseNativeFallback) latestVlcController else exoController
            val chosen = trackId?.let { id -> activeSubtitleTracks.firstOrNull { it.id == id } }
            trackPreferences = VideoTrackPreferenceMatcher.updateSubtitlePreference(trackPreferences, chosen)
            ctrl?.selectSubtitleTrack(trackId)
        },
        setEngineMode = { option ->
            if (completionCoordinator.countdownState != null) {
                completionCoordinator.cancelCountdown()
                countdownState = null
            }
            if (engineMode != option) {
                engineMode = option
                val newDecision = VideoEngineSelector.selectInitialEngine(
                    hints = mediaHints,
                    capabilities = deviceCapabilities,
                    supportsVlcFallback = VideoFallbackEngine.SUPPORTS_VLC_FALLBACK,
                    mode = option,
                    rememberedRoute = rememberedRoute
                )
                if (newDecision.engine != activeEngine) {
                    triggerEngineSwitch(newDecision.engine, newDecision, true)
                } else {
                    activeDecision = newDecision
                }
            }
        },
        switchEngineManual = { altEngine ->
            engineMode = if (altEngine == VideoEngineType.LIBVLC) {
                VideoEngineMode.FORCE_VLC
            } else {
                VideoEngineMode.FORCE_EXO
            }
            triggerEngineSwitch(
                altEngine,
                EngineSelectionDecision(
                    engine = altEngine,
                    reason = EngineSelectionReason.MANUAL_OVERRIDE,
                    detail = "手动切换至 ${altEngine.displayName}"
                ),
                true
            )
        },
        clearRememberedRoute = {
            engineMemoryStore.clearForMedia(storageServerUrl, song.id)
            rememberedRoute = null
            Toast.makeText(context, "已清除本片内核记忆", Toast.LENGTH_SHORT).show()
        },
        retry = {
            completionCoordinator.cancelCountdown()
            countdownState = null
            classifiedError = null
            isBuffering = true
            retryTrigger++
        },
        replayCurrent = {
            completionCoordinator.resetCompletionForReplay()
            countdownState = null
            classifiedError = null
            if (latestUseNativeFallback) {
                latestVlcController?.seekTo(0L)
                latestVlcController?.play()
            } else {
                exoController.seekTo(0L)
                exoController.play()
            }
            unifiedProgressFlow.value = unifiedProgressFlow.value.copy(positionMs = 0L)
        },
        playNextFromCountdownNow = {
            // 严格依赖协调器原子消费，移除 ?: latestNextEpisode 回退，杜绝最后一秒并发/连点触发重复切集
            val target = completionCoordinator.consumePlayNow()
            countdownState = null
            if (target != null) {
                latestOnSelectEpisode?.invoke(target)
            }
        },
        cancelCountdown = {
            completionCoordinator.cancelCountdown()
            countdownState = null
        },
        selectEpisode = { ep ->
            completionCoordinator.cancelCountdown()
            countdownState = null
            if (ep.id != song.id) {
                latestOnSelectEpisode?.invoke(ep)
            }
        },
        selectRecent = { entry ->
            completionCoordinator.cancelCountdown()
            countdownState = null
            if (entry.mediaId != song.id) {
                val cb = latestOnSelectRecent
                if (cb != null) {
                    cb(entry)
                } else {
                    latestOnSelectEpisode?.invoke(entry.toMediaFileDto())
                }
            }
        },
        openExternalPlayer = {
            if (latestUseNativeFallback) latestVlcController?.pause() else exoController.pause()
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
        currentPositionMs = {
            if (latestUseNativeFallback) latestVlcController?.currentPositionMs() ?: 0L
            else exoController.currentPositionMs()
        },
        currentDurationMs = {
            (if (latestUseNativeFallback) latestVlcController?.currentDurationMs() else exoController.currentDurationMs())
                ?.takeIf { it > 0L } ?: song.resolvedDurationMs()
        },
        currentBufferedPositionMs = {
            if (latestUseNativeFallback) null else exoController.currentBufferedPositionMs()
        }
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(1f)
            .background(Color.Black)
    ) {
        // 视频渲染表面层（LibVLC 或 Media3），五档真实画面比例由此统一几何呈现
        if (activeLaunch != null && useNativeFallback && VideoFallbackEngine.SUPPORTS_VLC_FALLBACK) {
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
                retryTrigger = retryTrigger + activeLaunch.nonce * 1000,
                launchOptions = activeLaunch.launchOptions,
                playbackSpeed = playbackSpeed,
                aspectMode = aspectMode,
                sessionBridge = sessionBridge,
                onControllerReady = { ctrl -> vlcController = ctrl },
                onBufferingChanged = { isBuffering = it },
                onPlayingChanged = { isVideoPlaying = it },
                onVideoSizeKnown = { w, h ->
                    if (w > 0 && h > 0) {
                        videoResolutionText = "${w}×${h}"
                    }
                },
                onPlaybackConfirmed = { confirmedRoute ->
                    engineMemoryStore.recordSuccess(
                        canonicalServerUrl = latestStorageServerUrl,
                        mediaId = latestSong.id,
                        versionFingerprint = latestVersionFingerprint,
                        deviceFingerprint = deviceCapabilities.deviceFingerprint,
                        route = confirmedRoute,
                        reason = latestActiveDecision.reason.name
                    )
                    rememberedRoute = confirmedRoute
                },
                onDiagnosticsUpdated = { vCodec, aCodec, _ ->
                    vlcVideoCodecLabel = vCodec
                    vlcAudioCodecLabel = aCodec
                },
                onStartupTimingUpdated = { timingSummary ->
                    vlcStartupTiming = timingSummary
                },
                onControlsVisibilityChanged = { visible ->
                    nativeControlsVisible = visible
                    onNativeControlsVisibilityChanged?.invoke(visible)
                },
                onProgressSaved = { latestOnProgressSaved?.invoke() },
                onWatchCompletionChanged = { latestOnWatchCompletionChanged?.invoke() },
                onEnded = { endedSid, endedMediaId, endedNonce, dur ->
                    handleUnifiedPlaybackCompleted(endedSid, endedMediaId, endedNonce, dur)
                },
                onError = { msg, isNetworkError ->
                    val failureKind = if (isNetworkError) {
                        RuntimeFailureKind.NETWORK_OR_SOURCE
                    } else {
                        RuntimeFailureKind.VIDEO_DECODE_ERROR
                    }
                    val reverseDecision = VideoEngineSelector.decideRuntimeFallback(
                        currentEngine = VideoEngineType.LIBVLC,
                        attemptedEngines = latestAttemptedEngines,
                        mode = latestEngineMode,
                        supportsVlcFallback = VideoFallbackEngine.SUPPORTS_VLC_FALLBACK,
                        failureKind = failureKind
                    )
                    if (reverseDecision != null) {
                        Log.w(
                            VIDEO_PERF_TAG,
                            "flavor=${AppRuntime.buildInfo.playerFlavor} engine=LIBVLC event=reverse-fallback song=${latestSong.id} target=${reverseDecision.engine} reason=${reverseDecision.reason}"
                        )
                        triggerEngineSwitchRef[0]?.invoke(reverseDecision.engine, reverseDecision, false)
                    } else {
                        isBuffering = false
                        isVideoPlaying = false
                        classifiedError = ClassifiedVideoError(
                            category = if (isNetworkError) {
                                VideoErrorCategory.NETWORK_OR_FILE_UNAVAILABLE
                            } else {
                                VideoErrorCategory.UNKNOWN
                            },
                            headline = if (isNetworkError) "网络或文件不可用" else "LibVLC 播放失败",
                            message = msg
                        )
                    }
                },
                accentColor = accentColor,
                useBuiltInControls = useNativeControls,
                sessionId = activeLaunch.sessionId,
                launchNonce = activeLaunch.nonce,
                isSessionAlreadyCompleted = { completionCoordinator.isSessionCompleted(activeLaunch.sessionId) },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(lifecycleOwner, exoController) {
                val observer = LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_STOP -> exoController.onHostStop()
                        Lifecycle.Event.ON_START -> exoController.onHostStart()
                        else -> Unit
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }
            val density = LocalDensity.current
            BoxWithConstraints(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                val containerW = constraints.maxWidth.toFloat()
                val containerH = constraints.maxHeight.toFloat()
                val renderModifier = if (
                    aspectMode == VideoAspectMode.RATIO_16_9 ||
                    aspectMode == VideoAspectMode.RATIO_4_3 ||
                    aspectMode == VideoAspectMode.ORIGINAL
                ) {
                    val box = VideoAspectRatioMath.computeRenderBox(
                        mode = aspectMode,
                        containerWidthPx = containerW,
                        containerHeightPx = containerH,
                        videoWidth = activeVideoW,
                        videoHeight = activeVideoH,
                        pixelWidthHeightRatio = activePar
                    )
                    if (box.widthPx > 0f && box.heightPx > 0f) {
                        with(density) { Modifier.size(box.widthPx.toDp(), box.heightPx.toDp()) }
                    } else {
                        Modifier.fillMaxSize()
                    }
                } else {
                    Modifier.fillMaxSize()
                }
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            player = exoPlayer
                            useController = useNativeControls
                            setShowNextButton(false)
                            setShowPreviousButton(false)
                            controllerAutoShow = useNativeControls
                            controllerShowTimeoutMs = 3500
                            if (useNativeControls) {
                                setControllerVisibilityListener(
                                    PlayerView.ControllerVisibilityListener { visibility ->
                                        val vis = (visibility == android.view.View.VISIBLE)
                                        nativeControlsVisible = vis
                                        onNativeControlsVisibilityChanged?.invoke(vis)
                                    }
                                )
                            } else {
                                isFocusable = false
                                isFocusableInTouchMode = false
                            }
                            exoPlayerView = this
                            exoController.bindPlayerView(this)
                        }
                    },
                    update = { view ->
                        if (view.useController != useNativeControls) {
                            view.useController = useNativeControls
                        }
                        exoController.bindPlayerView(view)
                    },
                    modifier = renderModifier
                )
            }
        }

        // 宿主专属控制浮层（手机端 MobileControlsOverlay / TV 端 TvControlsOverlay）
        overlay(handle)
    }
}

private fun Context.findCoreHostActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}
