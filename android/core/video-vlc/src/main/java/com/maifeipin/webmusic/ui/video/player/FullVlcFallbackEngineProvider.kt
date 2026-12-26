package com.maifeipin.webmusic.ui.video.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.media3.exoplayer.ExoPlayer
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoWatchRepository

/**
 * Full 变体专用 LibVLC 兜底引擎提供器（位于独立 :core:video-vlc 模块）。
 * 仅由 :app 与 :tv 的 fullImplementation 引入，不依赖 :core:ui（主题色通过参数传入）。
 */
object FullVlcFallbackEngineProvider : VideoFallbackEngineProvider {

    override val supportsVlcFallback: Boolean = true

    override fun isFallbackPreferredFormat(filePath: String?): Boolean {
        val ext = filePath?.substringAfterLast('.', "")?.lowercase() ?: ""
        return ext in VideoEngineSelector.LEGACY_VLC_ONLY_EXTENSIONS
    }

    override fun shouldFallbackOnErrorCode(errorCode: Int): Boolean {
        val classified = classifyPlaybackErrorCode(errorCode = errorCode)
        val kind = VideoEngineSelector.classifyRuntimeFailure(classified, errorCode)
        return VideoEngineSelector.decideRuntimeFallback(
            currentEngine = VideoEngineType.EXO,
            attemptedEngines = setOf(VideoEngineType.EXO),
            mode = VideoEngineMode.AUTO,
            supportsVlcFallback = true,
            failureKind = kind
        ) != null
    }

    override fun createSessionBridge(exoPlayer: ExoPlayer): VideoMediaSessionBridge =
        VlcSessionBridgePlayer(exoPlayer)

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
        val bridgePlayer = sessionBridge as? VlcSessionBridgePlayer ?: return
        VlcVideoPlayerView(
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
            bridgePlayer = bridgePlayer,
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
