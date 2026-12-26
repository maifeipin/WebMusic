package com.maifeipin.webmusic.core.player

import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.UserMediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioQueueWindowCoordinatorTest {

    private fun song(id: Int, mediaType: String = "audio"): MediaFileDto = MediaFileDto(
        id = id,
        filePath = "Music/Track_$id.${if (mediaType == "video") "mp4" else "flac"}",
        scanSourceId = 22,
        parentPath = "Music",
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        genre = null,
        year = 2025,
        duration = null,
        sizeBytes = 10_000_000L,
        fileHash = "h_$id",
        mediaType = mediaType
    )

    @Test
    fun startSessionWith131kTracksOnlyBuildsBoundedInitialWindow() {
        val coordinator = AudioQueueWindowCoordinator(
            initialWindowSize = 80,
            chunkSize = 50,
            leadingPadding = 15,
            prefetchThreshold = 15
        )
        val allIds = (1..131_076).toList()
        val plan = coordinator.startSession(orderedIds = allIds, startSongId = null)

        assertNotNull(plan)
        assertEquals(0, plan!!.windowStart)
        assertEquals(80, plan.windowEnd)
        assertEquals(80, plan.windowIds.size)
        assertEquals(0, plan.localStartIndex)
        assertEquals(131_076, plan.totalCount)
        assertTrue(coordinator.hasMoreTail)
        assertFalse(coordinator.hasMoreHead)
    }

    @Test
    fun startSessionFromMiddleExpandsBothTailAndHeadOnDemand() {
        val coordinator = AudioQueueWindowCoordinator(
            initialWindowSize = 80,
            chunkSize = 50,
            leadingPadding = 15,
            prefetchThreshold = 15
        )
        val allIds = (1..500).toList()
        // Clicked song #121 (0-based index 120)
        val init = coordinator.startSession(orderedIds = allIds, startSongId = 121)!!
        assertEquals(105, init.windowStart)
        assertEquals(185, init.windowEnd)
        assertEquals(15, init.localStartIndex)
        assertEquals(121, init.windowIds[init.localStartIndex])
        assertTrue(coordinator.hasMoreHead)
        assertTrue(coordinator.hasMoreTail)

        // Playing in middle (index 40 of 80): neither boundary reached
        assertNull(coordinator.planExpansionIfNeeded(currentPlayerIndex = 40, currentPlayerItemCount = 80))

        // Approaching tail (index 70 of 80 -> distance 9 <= 15): expands [185, 235)
        val tailPlan = coordinator.planExpansionIfNeeded(currentPlayerIndex = 70, currentPlayerItemCount = 80)
        assertNotNull(tailPlan)
        assertEquals(AudioQueueWindowCoordinator.Direction.TAIL, tailPlan!!.direction)
        assertEquals(185, tailPlan.rangeStart)
        assertEquals(235, tailPlan.rangeEnd)
        assertEquals(50, tailPlan.ids.size)
        // Duplicate call while in-flight is suppressed
        assertNull(coordinator.planExpansionIfNeeded(currentPlayerIndex = 71, currentPlayerItemCount = 80))
        assertTrue(coordinator.commitExpansion(tailPlan))
        assertEquals(235, coordinator.windowEnd)

        // Approaching head (index 5 of 130 <= 15): expands [55, 105)
        val headPlan = coordinator.planExpansionIfNeeded(currentPlayerIndex = 5, currentPlayerItemCount = 130)
        assertNotNull(headPlan)
        assertEquals(AudioQueueWindowCoordinator.Direction.HEAD, headPlan!!.direction)
        assertEquals(55, headPlan.rangeStart)
        assertEquals(105, headPlan.rangeEnd)
        assertTrue(coordinator.commitExpansion(headPlan))
        assertEquals(55, coordinator.windowStart)
    }

    @Test
    fun reusesSeedMetadataHydratesOnlyMissingAndExcludesVideos() {
        val coordinator = AudioQueueWindowCoordinator()
        val seeds = (1..3).map { song(it) }
        val plan = coordinator.startSession(
            orderedIds = listOf(1, 2, 3, 4, 5),
            startSongId = 2,
            seedSongs = seeds
        )!!

        assertEquals(listOf(4, 5), coordinator.missingMetadataIds(plan.windowIds))
        val resolved = coordinator.resolveOrderedSongs(
            ids = plan.windowIds,
            fetched = listOf(song(4, mediaType = "video"), song(5, mediaType = "audio"))
        )
        assertEquals(listOf(1, 2, 3, 5), resolved.map { it.id })
    }

    @Test
    fun staleExpansionRejectedAfterResetAndFailureAllowsRetry() {
        val coordinator = AudioQueueWindowCoordinator(initialWindowSize = 20, chunkSize = 10, prefetchThreshold = 5)
        coordinator.startSession((1..50).toList())

        val plan1 = coordinator.planExpansionIfNeeded(currentPlayerIndex = 18, currentPlayerItemCount = 20)!!
        coordinator.failExpansion(plan1)
        // Retry allowed immediately after failure
        val plan2 = coordinator.planExpansionIfNeeded(currentPlayerIndex = 18, currentPlayerItemCount = 20)!!
        assertEquals(plan1.ids, plan2.ids)

        // Resetting session invalidates in-flight expansion commit
        coordinator.reset()
        assertFalse(coordinator.commitExpansion(plan2))
    }

    @Test
    fun userMediaItemPreservesScanSourceIdAndParentPath() {
        val item = UserMediaItem(
            id = 777,
            scanSourceId = 22,
            parentPath = "Lossless/Jay",
            title = "Track",
            artist = "Jay",
            album = "Fantasy",
            filePath = "Lossless/Jay/Track.flac",
            mediaType = "audio"
        )
        val dto = item.toMediaFileDto()
        assertEquals(22, dto.scanSourceId)
        assertEquals("Lossless/Jay", dto.parentPath)
        assertEquals("Lossless/Jay/Track.flac", dto.filePath)
    }
}
