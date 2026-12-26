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
import androidx.compose.material.icons.filled.Check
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
import androidx.compose.material.icons.filled.Tune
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
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.maifeipin.webmusic.core.runtime.AppRuntime
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.SmartNetworkRouter
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import com.maifeipin.webmusic.service.PlaybackService
import com.maifeipin.webmusic.ui.theme.GreenPrimary
import com.maifeipin.webmusic.ui.video.player.ClassifiedVideoError
import com.maifeipin.webmusic.ui.video.player.DeviceVideoCapabilityProber
import com.maifeipin.webmusic.ui.video.player.EngineSelectionDecision
import com.maifeipin.webmusic.ui.video.player.EngineSelectionReason
import com.maifeipin.webmusic.ui.video.player.ExoVideoPlayerController
import com.maifeipin.webmusic.ui.video.player.RuntimeFailureKind
import com.maifeipin.webmusic.ui.video.player.SuccessfulPlaybackRoute
import com.maifeipin.webmusic.ui.video.player.VIDEO_PERF_TAG
import com.maifeipin.webmusic.ui.video.player.VideoAspectMode
import com.maifeipin.webmusic.ui.video.player.VideoEngineMemoryStore
import com.maifeipin.webmusic.ui.video.player.VideoEngineMode
import com.maifeipin.webmusic.ui.video.player.VideoEngineSelector
import com.maifeipin.webmusic.ui.video.player.VideoEngineType
import com.maifeipin.webmusic.ui.video.player.VideoErrorCategory
import com.maifeipin.webmusic.ui.video.player.VideoFallbackEngine
import com.maifeipin.webmusic.ui.video.player.VideoMediaRequest
import com.maifeipin.webmusic.ui.video.player.VideoPlayerController
import com.maifeipin.webmusic.ui.video.player.VideoSwitchLaunchOptions
import com.maifeipin.webmusic.ui.video.player.openInExternalPlayer
import java.io.File

private data class CommittedEngineLaunch(
    val nonce: Int,
    val decision: EngineSelectionDecision,
    val launchOptions: VideoSwitchLaunchOptions,
    val rememberedRoute: SuccessfulPlaybackRoute?
)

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
    var aspectMode by remember { mutableStateOf(VideoAspectMode.FIT) }
    var isLockedState by remember { mutableStateOf(false) }
    var showEpisodeSheet by remember { mutableStateOf(false) }
    var episodeDrawerTab by remember { mutableIntStateOf(0) } // 0 = 同目录选集, 1 = 最近播放
    var showInfoHud by remember { mutableStateOf(false) }
    var showEngineMenu by remember { mutableStateOf(false) }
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
                preferSoftwareVideoDecode = activeDecision.preferSoftwareVideoDecode
            )
        )
    }
    var initialRequestedResumeMs by remember(song.id) { mutableLongStateOf(0L) }
    var retryTrigger by remember { mutableIntStateOf(0) }
    var launchNonceCounter by remember(song.id, localFilePath) { mutableIntStateOf(0) }
    var committedLaunch by remember(song.id, localFilePath) { mutableStateOf<CommittedEngineLaunch?>(null) }

    var isBuffering by remember { mutableStateOf(true) }
    var isVideoPlaying by remember { mutableStateOf(false) }
    var classifiedError by remember { mutableStateOf<ClassifiedVideoError?>(null) }
    var vlcController by remember { mutableStateOf<VideoPlayerController?>(null) }
    var vlcVideoCodecLabel by remember(song.id) { mutableStateOf<String?>(null) }
    var vlcAudioCodecLabel by remember(song.id) { mutableStateOf<String?>(null) }
    var vlcStartupTiming by remember(song.id) { mutableStateOf<String?>(null) }
    var reachedEnd by remember(song.id) { mutableStateOf(false) }

    val activeEngine = activeDecision.engine
    val useNativeFallback = activeEngine == VideoEngineType.LIBVLC && VideoFallbackEngine.SUPPORTS_VLC_FALLBACK

    // 使用 rememberUpdatedState 代理所有跨集回调，避免 remember { ExoVideoPlayerController } 捕获到上一集的 remember(song.id) 状态
    val exoControllerHolder = remember { arrayOfNulls<ExoVideoPlayerController>(1) }
    val triggerEngineSwitchRef = remember { arrayOfNulls<(VideoEngineType, EngineSelectionDecision, Boolean) -> Unit>(1) }

    val latestOnPlaybackConfirmed by rememberUpdatedState<(Int, Int, Int) -> Unit> { confirmedSongId, width, height ->
        if (confirmedSongId == song.id) {
            if (width > 0 && height > 0) {
                videoResolutionText = "${width}×${height}"
            }
            engineMemoryStore.recordSuccess(
                canonicalServerUrl = storageServerUrl,
                mediaId = song.id,
                versionFingerprint = versionFingerprint,
                deviceFingerprint = deviceCapabilities.deviceFingerprint,
                route = SuccessfulPlaybackRoute.EXO_DEFAULT,
                reason = activeDecision.reason.name
            )
            rememberedRoute = SuccessfulPlaybackRoute.EXO_DEFAULT
        }
    }
    val latestOnPlaybackEnded by rememberUpdatedState<() -> Unit> {
        reachedEnd = true
        val dur = exoControllerHolder[0]?.currentDurationMs()?.takeIf { it > 0L } ?: song.resolvedDurationMs()
        repo.markCompleted(
            canonicalServerUrl = storageServerUrl,
            username = username,
            song = song,
            playbackContext = latestPlaybackContext,
            durationMs = dur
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
    val latestOnRuntimeFailure by rememberUpdatedState<(RuntimeFailureKind, ClassifiedVideoError, Int) -> Unit> { failureKind, error, _ ->
        val fallbackDecision = VideoEngineSelector.decideRuntimeFallback(
            currentEngine = activeDecision.engine,
            attemptedEngines = attemptedEngines,
            mode = engineMode,
            supportsVlcFallback = VideoFallbackEngine.SUPPORTS_VLC_FALLBACK,
            failureKind = failureKind
        )
        if (fallbackDecision != null) {
            Log.w(
                VIDEO_PERF_TAG,
                "flavor=${AppRuntime.buildInfo.playerFlavor} engine=EXO event=auto-fallback song=${song.id} kind=$failureKind target=${fallbackDecision.engine} reason=${fallbackDecision.reason}"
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
            onPlaybackEnded = { latestOnPlaybackEnded() },
            onRuntimeFailure = { failureKind, error, errorCode ->
                latestOnRuntimeFailure(failureKind, error, errorCode)
            }
        )
    }
    exoControllerHolder[0] = exoController

    val exoUiState by exoController.uiState.collectAsState()
    val exoTelemetry by exoController.telemetry.collectAsState()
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
            isFullscreen = isFullscreen,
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
            // 若上次记忆的策略实际播放失败或卡死，立即清除失效记忆，避免下次打开重复踩坑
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
        isFullscreen = snapshot.isFullscreen
        isLockedState = snapshot.isLocked
        val nextLaunchOpts = VideoSwitchLaunchOptions(
            startPositionMs = inheritedPosMs,
            playWhenReady = if (isManual) snapshot.playWhenReady else true,
            playbackSpeed = snapshot.playbackSpeed,
            aspectMode = snapshot.aspectMode,
            isEngineSwitch = true,
            preferSoftwareVideoDecode = preferSwDecode
        )
        launchOptions = nextLaunchOpts
        classifiedError = null
        isBuffering = true
        isVideoPlaying = false
        if (targetEngine == VideoEngineType.LIBVLC) {
            exoController.pause()
        } else {
            vlcController?.pause()
        }
        activeDecision = decision
        val nextNonce = launchNonceCounter + 1
        launchNonceCounter = nextNonce
        committedLaunch = CommittedEngineLaunch(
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

    // 保留给长生命周期协程（如 stall watchdog / VLC 回调）读取最新值的状态引用
    val latestSong by rememberUpdatedState(song)
    val latestStorageServerUrl by rememberUpdatedState(storageServerUrl)
    val latestVersionFingerprint by rememberUpdatedState(versionFingerprint)
    val latestEngineMode by rememberUpdatedState(engineMode)
    val latestActiveDecision by rememberUpdatedState(activeDecision)
    val latestAttemptedEngines by rememberUpdatedState(attemptedEngines)

    // 同步 ExoPlayer UI 状态（仅当 ExoPlayer 为当前活跃内核时）
    LaunchedEffect(exoUiState, useNativeFallback) {
        if (!useNativeFallback) {
            isBuffering = exoUiState.isBuffering
            isVideoPlaying = exoUiState.isPlaying
            if (exoUiState.videoWidth > 0 && exoUiState.videoHeight > 0) {
                videoResolutionText = "${exoUiState.videoWidth}×${exoUiState.videoHeight}"
            }
        }
    }

    // 当切集或主动重试时重置每片会话状态并重新通过 VideoEngineSelector 决策
    LaunchedEffect(song.id, localFilePath, retryTrigger) {
        reachedEnd = false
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
            preferSoftwareVideoDecode = decision.preferSoftwareVideoDecode
        )
        launchOptions = initialOpts
        val nextNonce = launchNonceCounter + 1
        launchNonceCounter = nextNonce
        committedLaunch = CommittedEngineLaunch(
            nonce = nextNonce,
            decision = decision,
            launchOptions = initialOpts,
            rememberedRoute = remembered
        )
    }

    // 在组合期按值捕获不可变启动令牌：杜绝首帧两个 LaunchedEffect 同帧串联导致双次 event=open / 双次 prepare()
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
                launchOptions = currentLaunch.copy(startPositionMs = startMs)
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

    // 持续异常缓冲守护（采用相对当前播放位置的实际前向缓冲时长，避免 30 分钟断点续播时弱网误判）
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

    // 接入 PlaybackService 的唯一 MediaSession：
    // 1. 打开视频时自动暂停后台音频并由视频播放器接管系统锁屏/通知栏控制卡片；
    // 2. 关闭视频时自动将 MediaSession 归还给音频播放器，保留原音频队列与进度。
    DisposableEffect(sessionBridge) {
        PlaybackService.attachVideoPlayer(sessionBridge.sessionPlayer)
        onDispose {
            PlaybackService.detachVideoPlayer(sessionBridge.sessionPlayer)
        }
    }

    // 先声明 exoController 生命周期释放，保证反序（LIFO）销毁时下方的断点保存先执行、最后再 stop/release
    DisposableEffect(exoController) {
        onDispose {
            exoController.release()
        }
    }

    // 切集或销毁时为 ExoPlayer 保存当前播放断点（LibVLC 在 VlcVideoPlayerView 内部对称保存）
    val latestUseNativeFallback by rememberUpdatedState(useNativeFallback)
    val latestReachedEnd by rememberUpdatedState(reachedEnd)
    DisposableEffect(exoController, song.id) {
        onDispose {
            runCatching {
                if (!latestUseNativeFallback && !latestReachedEnd) {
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

    // ExoPlayer 播放期间每 10 秒异步节流保存一次观看进度（仅更新本地进度，不触发网络选集拉取）
    LaunchedEffect(exoController, song.id, isVideoPlaying, useNativeFallback) {
        if (!useNativeFallback && isVideoPlaying) {
            while (true) {
                delay(10_000L)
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

    // 无论横屏全屏还是竖屏播放，只要正在播放且无报错就保持屏幕常亮
    DisposableEffect(isVideoPlaying, classifiedError, activity) {
        if (isVideoPlaying && classifiedError == null) {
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
            showEngineMenu -> showEngineMenu = false
            showEpisodeSheet -> showEpisodeSheet = false
            showInfoHud -> showInfoHud = false
            isFullscreen -> isFullscreen = false
            else -> handleDismiss()
        }
    }

    // 画面一律按当前 aspectMode 渲染（默认 FIT 居中不裁剪，跨内核切换完整继承）。
    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(1f)
            .background(Color.Black)
    ) {
        // 视频渲染器视图：Full 变体由 VideoEngineSelector 智能调度 ExoPlayer / LibVLC；Lite 变体全程纯 Media3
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
                accentColor = GreenPrimary,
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
                        exoController.bindPlayerView(this)
                    }
                },
                update = { view ->
                    exoController.bindPlayerView(view)
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        if (isBuffering && classifiedError == null) {
            CircularProgressIndicator(
                color = GreenPrimary,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        val currentError = classifiedError
        if (currentError != null) {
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
                    text = currentError.headline,
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = currentError.message,
                    color = Color.LightGray,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
                currentError.codeLabel?.let { codeLabel ->
                    Text(
                        text = "错误代码：$codeLabel",
                        color = Color.Gray,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center
                    )
                }
                currentError.causeDetail?.let { causeDetail ->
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
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .horizontalScroll(rememberScrollState())
                ) {
                    OutlinedButton(
                        onClick = {
                            classifiedError = null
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
                    if (VideoFallbackEngine.SUPPORTS_VLC_FALLBACK) {
                        val altEngine = if (useNativeFallback) VideoEngineType.EXO else VideoEngineType.LIBVLC
                        OutlinedButton(
                            onClick = {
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
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = GreenPrimary)
                        ) {
                            Text("切至 ${if (altEngine == VideoEngineType.LIBVLC) "LibVLC" else "Media3"}")
                        }
                    }
                    Button(
                        onClick = {
                            if (useNativeFallback) vlcController?.pause() else exoController.pause()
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
                            if (useNativeFallback) vlcController?.pause() else exoController.pause()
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

                    // 内核选择与诊断胶囊（Full 支持手动切换 Media3 / LibVLC / 自动；Lite 仅展示 Media3 与诊断）
                    Surface(
                        color = if (useNativeFallback || engineMode != VideoEngineMode.AUTO) {
                            GreenPrimary.copy(alpha = 0.22f)
                        } else {
                            Color.White.copy(alpha = 0.14f)
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.clickable { showEngineMenu = true }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Tune,
                                contentDescription = "切换播放内核",
                                tint = if (useNativeFallback || engineMode != VideoEngineMode.AUTO) GreenPrimary else Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = when {
                                    useNativeFallback && engineMode == VideoEngineMode.FORCE_VLC -> "LibVLC·手动"
                                    useNativeFallback -> "LibVLC"
                                    engineMode == VideoEngineMode.FORCE_EXO -> "Media3·手动"
                                    else -> "Media3"
                                },
                                color = if (useNativeFallback || engineMode != VideoEngineMode.AUTO) GreenPrimary else Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    // 播放诊断透明画布开关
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
                                contentDescription = "播放诊断",
                                tint = if (showInfoHud) GreenPrimary else Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = "诊断",
                                color = if (showInfoHud) GreenPrimary else Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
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
                    onClick = { showEngineMenu = true },
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Default.Tune,
                        contentDescription = "播放内核",
                        tint = if (useNativeFallback) GreenPrimary else Color.White
                    )
                }
                IconButton(
                    onClick = { showInfoHud = !showInfoHud },
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = "播放诊断",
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
                    .widthIn(max = 390.dp)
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
                            text = "播放诊断与视频信息",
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
                    val activeCap = if (useNativeFallback) {
                        com.maifeipin.webmusic.ui.video.player.VideoEngineCapabilities.LIBVLC_DEFAULT
                    } else {
                        exoController.capabilities
                    }
                    Text(
                        text = "内核：${activeEngine.displayName}（${engineMode.label}）• 倍速 ${if (playbackSpeed % 1f == 0f) "${playbackSpeed.toInt()}.0x" else "${playbackSpeed}x"} • ${aspectMode.label}",
                        color = Color.White,
                        fontSize = 11.sp
                    )
                    Text(
                        text = "选择依据：${activeDecision.detail}",
                        color = GreenPrimary.copy(alpha = 0.9f),
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val vDecText = if (useNativeFallback) {
                        vlcVideoCodecLabel ?: "LibVLC HW/SW"
                    } else {
                        listOfNotNull(exoTelemetry.videoDecoderName, exoTelemetry.videoMimeType)
                            .joinToString(" / ")
                            .ifEmpty { "等待视频解码器..." }
                    }
                    val aDecText = if (useNativeFallback) {
                        vlcAudioCodecLabel ?: "LibVLC Audio"
                    } else {
                        val ch = exoTelemetry.audioChannelCount.takeIf { it > 0 }?.let { " ${it}ch" }.orEmpty()
                        listOfNotNull(exoTelemetry.audioDecoderName, exoTelemetry.audioMimeType)
                            .joinToString(" / ")
                            .ifEmpty { "无音轨/待初始化" } + ch
                    }
                    Text(
                        text = "视频解码：$vDecText${if (!useNativeFallback) " • 丢帧 ${exoTelemetry.droppedFrames}" else ""}",
                        color = Color.LightGray,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val resolvedNetRoute by SmartNetworkRouter.currentRoute.collectAsState()
                    val bufferedAheadLabel = if (activeCap.hasBufferedPosition) {
                        val aheadMs = (exoPlayer.bufferedPosition - exoPlayer.currentPosition).coerceAtLeast(0L)
                        "前向缓冲 %.1fs".format(aheadMs / 1000.0)
                    } else {
                        "仅加载态"
                    }
                    Text(
                        text = "网络链路：${if (!localFilePath.isNullOrEmpty()) "本机离线文件" else resolvedNetRoute.formatDiagnosticSummary()}",
                        color = Color(0xFF81C784),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "音频解码：$aDecText • 缓冲：$bufferedAheadLabel",
                        color = Color.LightGray,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "设备能力：${deviceCapabilities.toDiagnosticSummary()}",
                        color = Color.LightGray,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    rememberedRoute?.let { mem ->
                        Text(
                            text = "本片记忆策略：${mem.displayName}",
                            color = Color.LightGray,
                            fontSize = 11.sp
                        )
                    }
                    if (useNativeFallback && !vlcStartupTiming.isNullOrBlank()) {
                        Text(
                            text = "起播分段：$vlcStartupTiming",
                            color = Color(0xFF80CBC4),
                            fontSize = 10.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (fallbackHistory.isNotEmpty()) {
                        Text(
                            text = "切换轨迹：${fallbackHistory.joinToString(" → ")}",
                            color = Color(0xFFFFD54F),
                            fontSize = 10.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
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
                }
            }
        }

        // 内核选择与诊断菜单弹窗（Lite 不展示任何 LibVLC 入口）
        if (showEngineMenu) {
            AlertDialog(
                onDismissRequest = { showEngineMenu = false },
                containerColor = Color(0xFF1A1E1C),
                titleContentColor = Color.White,
                textContentColor = Color.LightGray,
                title = {
                    Text(
                        text = "播放内核与诊断",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val availableModes = buildList {
                            add(VideoEngineMode.AUTO)
                            add(VideoEngineMode.FORCE_EXO)
                            if (VideoFallbackEngine.SUPPORTS_VLC_FALLBACK) {
                                add(VideoEngineMode.FORCE_VLC)
                            }
                        }
                        availableModes.forEach { option ->
                            val selected = engineMode == option
                            Surface(
                                color = if (selected) GreenPrimary.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.05f),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        showEngineMenu = false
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
                                    }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = option.label,
                                            color = if (selected) GreenPrimary else Color.White,
                                            fontSize = 13.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                        )
                                        val desc = when (option) {
                                            VideoEngineMode.AUTO -> "结合记忆内核、设备硬解能力与异常自动兜底"
                                            VideoEngineMode.FORCE_EXO -> "优先硬件解码 + FFmpeg 音频扩展，低内存低延迟"
                                            VideoEngineMode.FORCE_VLC -> "LibVLC 全能兼容解码，适合老旧 AVI/冷门编码"
                                        }
                                        Text(text = desc, color = Color.Gray, fontSize = 11.sp)
                                    }
                                    if (selected) {
                                        Icon(
                                            imageVector = Icons.Default.Check,
                                            contentDescription = "当前选中",
                                            tint = GreenPrimary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = Color.White.copy(alpha = 0.1f))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = {
                                    showEngineMenu = false
                                    showInfoHud = true
                                }
                            ) {
                                Text("查看播放诊断信息", color = GreenPrimary, fontSize = 12.sp)
                            }
                            if (rememberedRoute != null) {
                                TextButton(
                                    onClick = {
                                        engineMemoryStore.clearForMedia(storageServerUrl, song.id)
                                        rememberedRoute = null
                                        Toast.makeText(context, "已清除本片内核记忆", Toast.LENGTH_SHORT).show()
                                    }
                                ) {
                                    Text("清除本片记忆", color = Color(0xFFFF8A80), fontSize = 12.sp)
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showEngineMenu = false }) {
                        Text("关闭", color = Color.LightGray)
                    }
                }
            )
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
