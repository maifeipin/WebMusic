package com.maifeipin.webmusic.ui.video.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoWatchRepository

/**
 * Full 变体引擎工厂（阶段 3.1B）：
 * - 移除对 .flv 与 .avi 的盲目强制 LibVLC 路由，改由 VideoEngineSelector 结合设备能力、记忆内核与运行时兜底统一决策；
 * - 仅将 Media3 缺少稳定解复用器的极老旧传统封装（rmvb / wmv / asf / vob / mpg 等）保留为默认直通 LibVLC；
 * - 完整保留 LibVLC 兜底能力与 MediaSession 双向桥接。
 */
object VideoFallbackEngine {

    const val SUPPORTS_VLC_FALLBACK: Boolean = true

    fun isFallbackPreferredFormat(filePath: String?): Boolean {
        val ext = filePath?.substringAfterLast('.', "")?.lowercase() ?: ""
        return ext in VideoEngineSelector.LEGACY_VLC_ONLY_EXTENSIONS
    }

    fun shouldFallbackOnError(error: PlaybackException): Boolean = shouldFallbackOnErrorCode(error.errorCode)

    fun shouldFallbackOnErrorCode(errorCode: Int): Boolean {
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

    fun createSessionBridge(exoPlayer: ExoPlayer): VideoMediaSessionBridge =
        VlcSessionBridgePlayer(exoPlayer)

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
        onEnded: () -> Unit,
        onError: (message: String, isNetworkError: Boolean) -> Unit,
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
            modifier = modifier
        )
    }
}
