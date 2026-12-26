package com.maifeipin.webmusic.ui.video.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoWatchRepository

/**
 * Full 变体引擎工厂：完整保留既有 ExoPlayer + LibVLC 自动兜底能力，确保存量用户零回归。
 */
object VideoFallbackEngine {

    const val SUPPORTS_VLC_FALLBACK: Boolean = true

    fun isFallbackPreferredFormat(filePath: String?): Boolean {
        val ext = filePath?.substringAfterLast('.', "")?.lowercase() ?: ""
        return ext in setOf("avi", "flv", "wmv", "rmvb", "rm", "vob", "mpg", "mpeg", "divx", "asf")
    }

    fun shouldFallbackOnError(error: PlaybackException): Boolean = shouldFallbackOnErrorCode(error.errorCode)

    fun shouldFallbackOnErrorCode(errorCode: Int): Boolean {
        return when (errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_UNSPECIFIED -> true
            else -> false
        }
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
            playbackSpeed = playbackSpeed,
            bridgePlayer = bridgePlayer,
            onBufferingChanged = onBufferingChanged,
            onPlayingChanged = onPlayingChanged,
            onVideoSizeKnown = onVideoSizeKnown,
            onControlsVisibilityChanged = onControlsVisibilityChanged,
            onProgressSaved = onProgressSaved,
            onWatchCompletionChanged = onWatchCompletionChanged,
            onEnded = onEnded,
            onError = onError,
            modifier = modifier
        )
    }
}
