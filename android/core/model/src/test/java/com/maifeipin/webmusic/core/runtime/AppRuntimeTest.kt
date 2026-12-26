package com.maifeipin.webmusic.core.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRuntimeTest {

    @Test
    fun appRuntimeStoresMobileAndTvBuildInfoIndependently() {
        val mobileLite = AppBuildInfo(
            applicationId = "com.maifeipin.webmusic",
            isDebug = false,
            isTv = false,
            playerFlavor = "lite",
            hasLibVlc = false,
            versionCode = 100081,
            versionName = "1.1.100081"
        )
        AppRuntime.setBuildInfoForTest(mobileLite)
        assertFalse(AppRuntime.buildInfo.isTv)
        assertFalse(AppRuntime.buildInfo.hasLibVlc)
        assertEquals("lite", AppRuntime.buildInfo.playerFlavor)
        assertEquals(100081, AppRuntime.buildInfo.versionCode)

        val tvFull = AppBuildInfo(
            applicationId = "com.maifeipin.webmusic.tv",
            isDebug = false,
            isTv = true,
            playerFlavor = "full",
            hasLibVlc = true,
            versionCode = 100005,
            versionName = "1.1.100005"
        )
        AppRuntime.setBuildInfoForTest(tvFull)
        assertTrue(AppRuntime.buildInfo.isTv)
        assertTrue(AppRuntime.buildInfo.hasLibVlc)
        assertEquals("com.maifeipin.webmusic.tv", AppRuntime.buildInfo.applicationId)
        assertEquals("webmusic_playback_channel", AppRuntime.PLAYBACK_CHANNEL_ID)
    }
}
