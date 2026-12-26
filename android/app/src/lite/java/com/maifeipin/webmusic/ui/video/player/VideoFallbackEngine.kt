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
 * - 取消按扩展名强行绕过 Media3 的旧规则，所有封装（含 AVI / FLV / TS / MKV / MP4）均由 Media3 真实尝试硬解与内置 FFmpeg 音频软解；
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
        playbackSpeed: Float,
        sessionBridge: VideoMediaSessionBridge,
        onBufferingChanged: (Boolean) -> Unit,
        onPlayingChanged: (Boolean) -> Unit,
        onVideoSizeKnown: (Int, Int) -> Unit,
        onControlsVisibilityChanged: (Boolean) -> Unit,
        onProgressSaved: () -> Unit,
        onWatchCompletionChanged: () -> Unit,
        onEnded: () -> Unit,
        onError: (String) -> Unit,
        modifier: Modifier
    ) {
        // Lite 变体不包含 LibVLC 兜底视图，此分支不会被激活
    }
}
