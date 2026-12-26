package com.maifeipin.webmusic.core.update

import com.maifeipin.webmusic.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateChannelTest {

    @Test
    fun resolvesFourDistinctUpdateChannelsForFullAndLite() {
        assertEquals("release", AppUpdateManager.resolveUpdateChannel(isDebug = false, playerFlavor = "full"))
        assertEquals("release-lite", AppUpdateManager.resolveUpdateChannel(isDebug = false, playerFlavor = "lite"))
        assertEquals("debug", AppUpdateManager.resolveUpdateChannel(isDebug = true, playerFlavor = "full"))
        assertEquals("debug-lite", AppUpdateManager.resolveUpdateChannel(isDebug = true, playerFlavor = "lite"))
    }

    @Test
    fun liteAndFullCloudFeedsAreStrictlyIsolated() {
        val fullReleaseUrl = AppUpdateManager.resolveCloudFeedUrl("release")!!
        val liteReleaseUrl = AppUpdateManager.resolveCloudFeedUrl("release-lite")!!
        val fullDebugUrl = AppUpdateManager.resolveCloudFeedUrl("debug")!!
        val liteDebugUrl = AppUpdateManager.resolveCloudFeedUrl("debug-lite")!!

        assertTrue(fullReleaseUrl.contains("android-release-latest/update.json"))
        assertTrue(liteReleaseUrl.contains("android-release-lite-latest/update.json"))
        assertTrue(fullDebugUrl.contains("android-debug-latest/update.json"))
        assertTrue(liteDebugUrl.contains("android-debug-lite-latest/update.json"))
        assertNotEquals(fullReleaseUrl, liteReleaseUrl)
        assertNotEquals(fullDebugUrl, liteDebugUrl)
        assertNull(AppUpdateManager.resolveCloudFeedUrl("unknown"))
    }

    @Test
    fun activeBuildConfigMatchesFlavorAndChannelContract() {
        val expected = AppUpdateManager.resolveUpdateChannel(BuildConfig.DEBUG, BuildConfig.PLAYER_FLAVOR)
        assertEquals(expected, AppUpdateManager.channel)
        if (BuildConfig.PLAYER_FLAVOR == "lite") {
            assertEquals("Lite", AppUpdateManager.flavorLabel)
            assertTrue(AppUpdateManager.channel.endsWith("-lite"))
        } else {
            assertEquals("Full", AppUpdateManager.flavorLabel)
            assertTrue(AppUpdateManager.channel == "debug" || AppUpdateManager.channel == "release")
        }
    }
}
