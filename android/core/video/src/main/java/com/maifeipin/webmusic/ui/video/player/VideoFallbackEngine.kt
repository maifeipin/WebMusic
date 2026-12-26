package com.maifeipin.webmusic.ui.video.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoWatchRepository

/**
 * 播放内核兜底扩展 SPI：
 * - Lite 变体使用默认 LiteVideoFallbackEngineProvider（零 LibVLC 依赖、零原生库、零 DEX 引用）；
 * - Full 变体通过 fullImplementation(project(":core:video-vlc")) 注册 FullVlcFallbackEngineProvider。
 */
interface VideoFallbackEngineProvider {
    val supportsVlcFallback: Boolean

    fun isFallbackPreferredFormat(filePath: String?): Boolean

    fun shouldFallbackOnErrorCode(errorCode: Int): Boolean

    fun createSessionBridge(exoPlayer: ExoPlayer): VideoMediaSessionBridge

    @Composable
    fun FallbackVideoPlayerView(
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
        sessionBridge: VideoMediaSessionBridge,
        onControllerReady: (VideoPlayerController?) -> Unit,
        onBufferingChanged: (Boolean) -> Unit,
        onPlayingChanged: (Boolean) -> Unit,
        onVideoSizeKnown: (Int, Int) -> Unit,
        onPlaybackConfirmed: (SuccessfulPlaybackRoute) -> Unit,
        onDiagnosticsUpdated: (videoCodec: String?, audioCodec: String?, audioChannels: Int) -> Unit,
        onStartupTimingUpdated: (String) -> Unit,
        onControlsVisibilityChanged: (Boolean) -> Unit,
        onProgressSaved: () -> Unit,
        onWatchCompletionChanged: () -> Unit,
        onEnded: (sessionId: Long, mediaId: Int, launchNonce: Int, durationMs: Long) -> Unit,
        onError: (message: String, isNetworkError: Boolean) -> Unit,
        accentColor: Color,
        useBuiltInControls: Boolean,
        sessionId: Long,
        launchNonce: Int,
        isSessionAlreadyCompleted: () -> Boolean,
        modifier: Modifier
    )
}

/**
 * 默认纯 Media3（Lite）提供器，不包含任何 LibVLC 类引用。
 */
object LiteVideoFallbackEngineProvider : VideoFallbackEngineProvider {
    override val supportsVlcFallback: Boolean = false

    override fun isFallbackPreferredFormat(filePath: String?): Boolean = false

    override fun shouldFallbackOnErrorCode(errorCode: Int): Boolean = false

    override fun createSessionBridge(exoPlayer: ExoPlayer): VideoMediaSessionBridge =
        object : VideoMediaSessionBridge {
            override val sessionPlayer: Player = exoPlayer
            override fun setFallbackActive(active: Boolean) = Unit
        }

    @Composable
    override fun FallbackVideoPlayerView(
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
        sessionBridge: VideoMediaSessionBridge,
        onControllerReady: (VideoPlayerController?) -> Unit,
        onBufferingChanged: (Boolean) -> Unit,
        onPlayingChanged: (Boolean) -> Unit,
        onVideoSizeKnown: (Int, Int) -> Unit,
        onPlaybackConfirmed: (SuccessfulPlaybackRoute) -> Unit,
        onDiagnosticsUpdated: (videoCodec: String?, audioCodec: String?, audioChannels: Int) -> Unit,
        onStartupTimingUpdated: (String) -> Unit,
        onControlsVisibilityChanged: (Boolean) -> Unit,
        onProgressSaved: () -> Unit,
        onWatchCompletionChanged: () -> Unit,
        onEnded: (sessionId: Long, mediaId: Int, launchNonce: Int, durationMs: Long) -> Unit,
        onError: (message: String, isNetworkError: Boolean) -> Unit,
        accentColor: Color,
        useBuiltInControls: Boolean,
        sessionId: Long,
        launchNonce: Int,
        isSessionAlreadyCompleted: () -> Boolean,
        modifier: Modifier
    ) {
        // Lite 变体不包含 LibVLC 兜底视图，此分支不会被激活
    }
}

/**
 * 面向共享 UI / 编排层的统一兜底引擎门面（兼容既有调用点，底层由宿主按 Lite / Full 注入实现）。
 */
object VideoFallbackEngine {
    @Volatile
    private var provider: VideoFallbackEngineProvider = LiteVideoFallbackEngineProvider

    fun registerProvider(newProvider: VideoFallbackEngineProvider) {
        provider = newProvider
    }

    val SUPPORTS_VLC_FALLBACK: Boolean
        get() = provider.supportsVlcFallback

    fun isFallbackPreferredFormat(filePath: String?): Boolean =
        provider.isFallbackPreferredFormat(filePath)

    fun shouldFallbackOnError(error: PlaybackException): Boolean =
        shouldFallbackOnErrorCode(error.errorCode)

    fun shouldFallbackOnErrorCode(errorCode: Int): Boolean =
        provider.shouldFallbackOnErrorCode(errorCode)

    fun createSessionBridge(exoPlayer: ExoPlayer): VideoMediaSessionBridge =
        provider.createSessionBridge(exoPlayer)

    @Composable
    fun FallbackVideoPlayerView(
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
        sessionBridge: VideoMediaSessionBridge,
        onControllerReady: (VideoPlayerController?) -> Unit,
        onBufferingChanged: (Boolean) -> Unit,
        onPlayingChanged: (Boolean) -> Unit,
        onVideoSizeKnown: (Int, Int) -> Unit,
        onPlaybackConfirmed: (SuccessfulPlaybackRoute) -> Unit,
        onDiagnosticsUpdated: (videoCodec: String?, audioCodec: String?, audioChannels: Int) -> Unit,
        onStartupTimingUpdated: (String) -> Unit,
        onControlsVisibilityChanged: (Boolean) -> Unit,
        onProgressSaved: () -> Unit,
        onWatchCompletionChanged: () -> Unit,
        onEnded: (sessionId: Long, mediaId: Int, launchNonce: Int, durationMs: Long) -> Unit,
        onError: (message: String, isNetworkError: Boolean) -> Unit,
        accentColor: Color = Color(0xFF1DB954),
        useBuiltInControls: Boolean = true,
        sessionId: Long = 0L,
        launchNonce: Int = 0,
        isSessionAlreadyCompleted: () -> Boolean = { false },
        modifier: Modifier = Modifier
    ) {
        provider.FallbackVideoPlayerView(
            song = song,
            serverUrl = serverUrl,
            storageServerUrl = storageServerUrl,
            username = username,
            token = token,
            localFilePath = localFilePath,
            playbackContext = playbackContext,
            watchRepository = watchRepository,
            startFromBeginning = startFromBeginning,
            retryTrigger = retryTrigger,
            launchOptions = launchOptions,
            playbackSpeed = playbackSpeed,
            aspectMode = aspectMode,
            sessionBridge = sessionBridge,
            onControllerReady = onControllerReady,
            onBufferingChanged = onBufferingChanged,
            onPlayingChanged = onPlayingChanged,
            onVideoSizeKnown = onVideoSizeKnown,
            onPlaybackConfirmed = onPlaybackConfirmed,
            onDiagnosticsUpdated = onDiagnosticsUpdated,
            onStartupTimingUpdated = onStartupTimingUpdated,
            onControlsVisibilityChanged = onControlsVisibilityChanged,
            onProgressSaved = onProgressSaved,
            onWatchCompletionChanged = onWatchCompletionChanged,
            onEnded = onEnded,
            onError = onError,
            accentColor = accentColor,
            useBuiltInControls = useBuiltInControls,
            sessionId = sessionId,
            launchNonce = launchNonce,
            isSessionAlreadyCompleted = isSessionAlreadyCompleted,
            modifier = modifier
        )
    }
}
