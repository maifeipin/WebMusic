package com.maifeipin.webmusic.ui.video.player

import androidx.media3.common.PlaybackException
import com.maifeipin.webmusic.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VideoErrorClassificationTest {

    @Before
    fun setUp() {
        VideoEngineBootstrap.register()
    }

    @Test
    fun classifiesVideoAudioContainerAndNetworkErrorsDistinctly() {
        val videoErr = classifyPlaybackErrorCode(
            errorCode = PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            errorCodeName = "ERROR_CODE_DECODING_FORMAT_UNSUPPORTED",
            cause = RuntimeException("MediaCodecVideoRenderer: video/hevc unsupported")
        )
        assertEquals(VideoErrorCategory.VIDEO_DECODE_UNSUPPORTED, videoErr.category)
        assertTrue(videoErr.headline.contains("视频解码"))

        val audioErr = classifyPlaybackErrorCode(
            errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            errorCodeName = "ERROR_CODE_DECODER_INIT_FAILED",
            cause = RuntimeException("MediaCodecAudioRenderer: audio/vnd.dts init failed")
        )
        assertEquals(VideoErrorCategory.AUDIO_TRACK_UNSUPPORTED, audioErr.category)
        assertTrue(audioErr.headline.contains("音轨"))

        val containerErr = classifyPlaybackErrorCode(
            errorCode = PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            errorCodeName = "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED"
        )
        assertEquals(VideoErrorCategory.CONTAINER_PARSE_FAILED, containerErr.category)
        assertTrue(containerErr.headline.contains("容器"))

        val netErr = classifyPlaybackErrorCode(
            errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            errorCodeName = "ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT"
        )
        assertEquals(VideoErrorCategory.NETWORK_OR_FILE_UNAVAILABLE, netErr.category)
        assertTrue(netErr.headline.contains("网络"))
    }

    @Test
    fun flavorFallbackPolicyRemovesFlvAndAviBlindBypassAndPreservesLegacyAndErrorGuards() {
        assertEquals(BuildConfig.HAS_LIBVLC, VideoFallbackEngine.SUPPORTS_VLC_FALLBACK)
        // 阶段 3.1B：无论 Lite 还是 Full，FLV 与常规 MP4 均不再盲目绕过 Media3
        assertFalse(VideoFallbackEngine.isFallbackPreferredFormat("mv/paw_patrol.flv"))
        assertFalse(VideoFallbackEngine.isFallbackPreferredFormat("movie/sample.avi"))
        assertFalse(VideoFallbackEngine.isFallbackPreferredFormat("movie/normal.mp4"))

        if (BuildConfig.HAS_LIBVLC) {
            assertTrue(VideoFallbackEngine.isFallbackPreferredFormat("old/classic.rmvb"))
            assertTrue(VideoFallbackEngine.isFallbackPreferredFormat("old/classic.wmv"))
            assertTrue(VideoFallbackEngine.shouldFallbackOnErrorCode(PlaybackException.ERROR_CODE_DECODING_FAILED))
            assertTrue(VideoFallbackEngine.shouldFallbackOnErrorCode(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED))
            assertFalse(VideoFallbackEngine.shouldFallbackOnErrorCode(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
            assertFalse(VideoFallbackEngine.shouldFallbackOnErrorCode(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        } else {
            assertFalse(VideoFallbackEngine.isFallbackPreferredFormat("old/classic.rmvb"))
            assertFalse(VideoFallbackEngine.shouldFallbackOnErrorCode(PlaybackException.ERROR_CODE_DECODING_FAILED))
        }
    }
}
