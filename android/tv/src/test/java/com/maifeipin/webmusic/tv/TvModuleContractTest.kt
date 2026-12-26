package com.maifeipin.webmusic.tv

import androidx.media3.common.PlaybackException
import com.maifeipin.webmusic.core.runtime.AppBuildInfo
import com.maifeipin.webmusic.core.runtime.AppRuntime
import com.maifeipin.webmusic.core.update.AppUpdateManager
import com.maifeipin.webmusic.ui.video.player.VideoEngineBootstrap
import com.maifeipin.webmusic.ui.video.player.VideoFallbackEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TvModuleContractTest {

    @Before
    fun setUp() {
        AppRuntime.setBuildInfoForTest(
            AppBuildInfo(
                applicationId = BuildConfig.APPLICATION_ID,
                isDebug = BuildConfig.DEBUG,
                isTv = BuildConfig.IS_TV,
                playerFlavor = BuildConfig.PLAYER_FLAVOR,
                hasLibVlc = BuildConfig.HAS_LIBVLC,
                versionCode = BuildConfig.VERSION_CODE,
                versionName = BuildConfig.VERSION_NAME
            )
        )
        VideoEngineBootstrap.register()
    }

    @Test
    fun tvBuildConfigAndUpdateChannelsStayStrictlyIsolated() {
        assertTrue(BuildConfig.IS_TV)
        assertTrue(BuildConfig.APPLICATION_ID.startsWith("com.maifeipin.webmusic.tv"))
        assertTrue(AppUpdateManager.isTvFlavor)
        val expected = AppUpdateManager.resolveUpdateChannel(
            isDebug = BuildConfig.DEBUG,
            playerFlavor = BuildConfig.PLAYER_FLAVOR,
            isTv = true
        )
        assertEquals(expected, AppUpdateManager.channel)
        assertTrue(AppUpdateManager.channel.contains("-tv"))
        assertTrue(AppUpdateManager.flavorLabel.startsWith("TV · "))
    }

    @Test
    fun tvFlavorEngineRegistrationMatchesLiteOrFullContract() {
        assertEquals(BuildConfig.HAS_LIBVLC, VideoFallbackEngine.SUPPORTS_VLC_FALLBACK)
        assertFalse(VideoFallbackEngine.isFallbackPreferredFormat("mv/paw_patrol.flv"))
        assertFalse(VideoFallbackEngine.isFallbackPreferredFormat("movie/sample.avi"))
        if (BuildConfig.HAS_LIBVLC) {
            assertTrue(VideoFallbackEngine.isFallbackPreferredFormat("old/classic.rmvb"))
            assertTrue(VideoFallbackEngine.shouldFallbackOnErrorCode(PlaybackException.ERROR_CODE_DECODING_FAILED))
            assertFalse(VideoFallbackEngine.shouldFallbackOnErrorCode(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        } else {
            assertFalse(VideoFallbackEngine.isFallbackPreferredFormat("old/classic.rmvb"))
            assertFalse(VideoFallbackEngine.shouldFallbackOnErrorCode(PlaybackException.ERROR_CODE_DECODING_FAILED))
        }
    }
}
