package com.maifeipin.webmusic.core.update

import com.maifeipin.webmusic.BuildConfig
import com.maifeipin.webmusic.core.runtime.AppBuildInfo
import com.maifeipin.webmusic.core.runtime.AppRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppUpdateChannelTest {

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
    }

    @Test
    fun resolvesEightDistinctUpdateChannelsForMobileAndTvFullAndLite() {
        assertEquals("release", AppUpdateManager.resolveUpdateChannel(isDebug = false, playerFlavor = "full", isTv = false))
        assertEquals("release-lite", AppUpdateManager.resolveUpdateChannel(isDebug = false, playerFlavor = "lite", isTv = false))
        assertEquals("debug", AppUpdateManager.resolveUpdateChannel(isDebug = true, playerFlavor = "full", isTv = false))
        assertEquals("debug-lite", AppUpdateManager.resolveUpdateChannel(isDebug = true, playerFlavor = "lite", isTv = false))

        assertEquals("release-tv", AppUpdateManager.resolveUpdateChannel(isDebug = false, playerFlavor = "full", isTv = true))
        assertEquals("release-tv-lite", AppUpdateManager.resolveUpdateChannel(isDebug = false, playerFlavor = "lite", isTv = true))
        assertEquals("debug-tv", AppUpdateManager.resolveUpdateChannel(isDebug = true, playerFlavor = "full", isTv = true))
        assertEquals("debug-tv-lite", AppUpdateManager.resolveUpdateChannel(isDebug = true, playerFlavor = "lite", isTv = true))
    }

    @Test
    fun allEightCloudFeedsAreStrictlyIsolated() {
        val channels = listOf(
            "release", "release-lite", "debug", "debug-lite",
            "release-tv", "release-tv-lite", "debug-tv", "debug-tv-lite"
        )
        val urls = channels.map { ch ->
            val url = AppUpdateManager.resolveCloudFeedUrl(ch)!!
            assertTrue("Expected feed tag android-$ch-latest in $url", url.contains("android-$ch-latest/update.json"))
            url
        }
        assertEquals(channels.size, urls.toSet().size)
        assertNotEquals(AppUpdateManager.resolveCloudFeedUrl("release"), AppUpdateManager.resolveCloudFeedUrl("release-tv"))
        assertNotEquals(AppUpdateManager.resolveCloudFeedUrl("release-lite"), AppUpdateManager.resolveCloudFeedUrl("release-tv-lite"))
        assertNull(AppUpdateManager.resolveCloudFeedUrl("unknown"))
    }

    @Test
    fun activeBuildConfigMatchesFlavorAndChannelContract() {
        val expected = AppUpdateManager.resolveUpdateChannel(BuildConfig.DEBUG, BuildConfig.PLAYER_FLAVOR, BuildConfig.IS_TV)
        assertEquals(expected, AppUpdateManager.channel)
        if (BuildConfig.IS_TV) {
            assertTrue(AppUpdateManager.channel.contains("-tv"))
            assertTrue(AppUpdateManager.flavorLabel.startsWith("TV · "))
        } else {
            assertTrue(!AppUpdateManager.channel.contains("-tv"))
        }
        if (BuildConfig.PLAYER_FLAVOR == "lite") {
            assertTrue(AppUpdateManager.channel.endsWith("-lite"))
            assertTrue(AppUpdateManager.flavorLabel.endsWith("Lite"))
        } else {
            assertTrue(!AppUpdateManager.channel.endsWith("-lite"))
            assertTrue(AppUpdateManager.flavorLabel.endsWith("Full"))
        }
    }
}
