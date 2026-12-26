package com.maifeipin.webmusic.ui.video.player

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VlcFallbackProviderTest {

    @Test
    fun fullProviderEnablesVlcWithoutBlindFlvOrAviBypassAndBlocksNetworkFallback() {
        assertTrue(FullVlcFallbackEngineProvider.supportsVlcFallback)
        assertFalse(FullVlcFallbackEngineProvider.isFallbackPreferredFormat("mv/paw.flv"))
        assertFalse(FullVlcFallbackEngineProvider.isFallbackPreferredFormat("movie/sample.avi"))
        assertTrue(FullVlcFallbackEngineProvider.isFallbackPreferredFormat("old/clip.rmvb"))
        assertTrue(FullVlcFallbackEngineProvider.shouldFallbackOnErrorCode(PlaybackException.ERROR_CODE_DECODING_FAILED))
        assertFalse(FullVlcFallbackEngineProvider.shouldFallbackOnErrorCode(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
    }
}
