package com.maifeipin.webmusic.ui.video.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoWatchRepository

/**
 * Lite 变体引擎工厂：
 * - 编译期彻底隔离 LibVLC，不含任何 org.videolan.libvlc 类引用或原生库依赖；
 * - 所有容器与编码均由 Media3 + 内置 FFmpeg 音频扩展真实解码；
 * - MediaSession 直接由原生 ExoPlayer 接入，零额外桥接开销。
 */
object VideoFallbackEngine {

    const val SUPPORTS_VLC_FALLBACK: Boolean = false

    fun isFallbackPreferredFormat(filePath: String?): Boolean = false

    fun shouldFallbackOnError(error: PlaybackException): Boolean = shouldFallbackOnErrorCode(error.errorCode)

    fun shouldFallbackOnErrorCode(errorCode: Int): Boolean = false

    fun createSessionBridge(exoPlayer: ExoPlayer): VideoMediaSessionBridge =
        object : VideoMediaSessionBridge {
            override val sessionPlayer: Player = exoPlayer
            override fun setFallbackActive(active: Boolean) = Unit
        }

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
        // Lite 变体不包含 LibVLC 兜底视图，此分支不会被激活
    }
}
