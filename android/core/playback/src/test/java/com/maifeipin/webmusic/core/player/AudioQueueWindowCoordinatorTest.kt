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
            prefetchThreshold = 15,
            maxWindowSize = 240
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
            prefetchThreshold = 15,
            maxWindowSize = 240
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
        val tailCommit = coordinator.commitExpansion(tailPlan, tailPlan.ids, currentPlayerIndex = 70, currentPlayerItemCount = 80)
        assertTrue(tailCommit.accepted)
        assertEquals(0, tailCommit.evictCount)
        assertEquals(235, coordinator.windowEnd)

        // Approaching head (index 5 of 130 <= 15): expands [55, 105)
        val headPlan = coordinator.planExpansionIfNeeded(currentPlayerIndex = 5, currentPlayerItemCount = 130)
        assertNotNull(headPlan)
        assertEquals(AudioQueueWindowCoordinator.Direction.HEAD, headPlan!!.direction)
        assertEquals(55, headPlan.rangeStart)
        assertEquals(105, headPlan.rangeEnd)
        val headCommit = coordinator.commitExpansion(headPlan, headPlan.ids, currentPlayerIndex = 5, currentPlayerItemCount = 130)
        assertTrue(headCommit.accepted)
        assertEquals(0, headCommit.evictCount)
        assertEquals(55, coordinator.windowStart)
    }

    @Test
    fun slidingWindowEvictsHeadWhenTailExceedsMaxWindowSize() {
        val coordinator = AudioQueueWindowCoordinator(
            initialWindowSize = 80,
            chunkSize = 50,
            leadingPadding = 15,
            prefetchThreshold = 15,
            maxWindowSize = 240
        )
        coordinator.startSession((1..500).toList(), startSongId = 1)!!
        // Expand tail three times: 80 -> 130 -> 180 -> 230 (no eviction yet)
        var itemCount = 80
        repeat(3) {
            val idx = itemCount - 10
            val p = coordinator.planExpansionIfNeeded(idx, itemCount)!!
            val out = coordinator.commitExpansion(p, p.ids, idx, itemCount)
            assertTrue(out.accepted)
            assertEquals(0, out.evictCount)
            itemCount += p.ids.size
        }
        assertEquals(0, coordinator.windowStart)
        assertEquals(230, coordinator.windowEnd)

        // 4th expansion: 230 + 50 = 280 > 240 -> must evict 40 from HEAD
        val p4 = coordinator.planExpansionIfNeeded(currentPlayerIndex = 220, currentPlayerItemCount = 230)!!
        val out4 = coordinator.commitExpansion(p4, p4.ids, currentPlayerIndex = 220, currentPlayerItemCount = 230)
        assertTrue(out4.accepted)
        assertEquals(AudioQueueWindowCoordinator.Direction.HEAD, out4.evictDirection)
        assertEquals(40, out4.evictCount)
        assertEquals(40, coordinator.windowStart)
        assertEquals(280, coordinator.windowEnd)
        assertEquals(240, coordinator.activeWindowSize)
        assertTrue(coordinator.hasMoreHead)
    }

    @Test
    fun slidingWindowEvictsTailWhenHeadExceedsMaxWindowSize() {
        val coordinator = AudioQueueWindowCoordinator(
            initialWindowSize = 80,
            chunkSize = 50,
            leadingPadding = 15,
            prefetchThreshold = 15,
            maxWindowSize = 240
        )
        // Start near #250 -> window [234, 314)
        coordinator.startSession((1..500).toList(), startSongId = 250)!!
        // Expand tail 3 times: [234, 464), 230 items
        var itemCount = 80
        repeat(3) {
            val idx = itemCount - 10
            val p = coordinator.planExpansionIfNeeded(idx, itemCount)!!
            coordinator.commitExpansion(p, p.ids, idx, itemCount)
            itemCount += p.ids.size
        }
        assertEquals(234, coordinator.windowStart)
        assertEquals(464, coordinator.windowEnd)

        // Now jump near head (index 5 of 230) -> HEAD expansion [184, 234), 230+50=280 -> evicts 40 from TAIL
        val headPlan = coordinator.planExpansionIfNeeded(currentPlayerIndex = 5, currentPlayerItemCount = 230)!!
        assertEquals(AudioQueueWindowCoordinator.Direction.HEAD, headPlan.direction)
        val out = coordinator.commitExpansion(headPlan, headPlan.ids, currentPlayerIndex = 5, currentPlayerItemCount = 230)
        assertTrue(out.accepted)
        assertEquals(AudioQueueWindowCoordinator.Direction.TAIL, out.evictDirection)
        assertEquals(40, out.evictCount)
        assertEquals(184, coordinator.windowStart)
        assertEquals(424, coordinator.windowEnd)
        assertEquals(240, coordinator.activeWindowSize)
    }

    @Test
    fun manualInsertAndRemoveKeepWindowBoundsConsistent() {
        val coordinator = AudioQueueWindowCoordinator(initialWindowSize = 10, chunkSize = 5, maxWindowSize = 20)
        coordinator.startSession((1..30).toList(), startSongId = 1)!!
        assertEquals(10, coordinator.activeWindowSize)

        val insertOut = coordinator.onItemInsertedAt(2, song(999), currentPlayerIndex = 1, currentPlayerItemCount = 10)
        assertTrue(insertOut.accepted)
        assertEquals(0, insertOut.evictCount)
        assertEquals(11, coordinator.activeWindowSize)
        assertEquals(31, coordinator.totalCount)
        assertEquals(999, coordinator.allIds[2])

        coordinator.onItemRemovedAt(2)
        assertEquals(10, coordinator.activeWindowSize)
        assertEquals(30, coordinator.totalCount)
        assertEquals(3, coordinator.allIds[2])
    }

    @Test
    fun manualInsertAtMaxWindowSizeStrictlyEnforces240Cap() {
        val coordinator = AudioQueueWindowCoordinator(
            initialWindowSize = 240,
            chunkSize = 50,
            leadingPadding = 15,
            prefetchThreshold = 15,
            maxWindowSize = 240
        )
        coordinator.startSession((1..500).toList(), startSongId = 1)!!
        assertEquals(240, coordinator.activeWindowSize)

        // Insert while near head (current=2, insert=3): must evict from TAIL so activeWindowSize remains 240
        val outTail = coordinator.onItemInsertedAt(3, song(9001), currentPlayerIndex = 2, currentPlayerItemCount = 240)
        assertTrue(outTail.accepted)
        assertEquals(AudioQueueWindowCoordinator.Direction.TAIL, outTail.evictDirection)
        assertEquals(1, outTail.evictCount)
        assertEquals(240, coordinator.activeWindowSize)

        // Insert while near tail (current=238, insert=239): must evict from HEAD so activeWindowSize remains 240
        val outHead = coordinator.onItemInsertedAt(239, song(9002), currentPlayerIndex = 238, currentPlayerItemCount = 240)
        assertTrue(outHead.accepted)
        assertEquals(AudioQueueWindowCoordinator.Direction.HEAD, outHead.evictDirection)
        assertEquals(1, outHead.evictCount)
        assertEquals(240, coordinator.activeWindowSize)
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
        coordinator.finalizeInitialWindow(plan, resolved.map { it.id })
        assertEquals(4, coordinator.activeWindowSize)
        assertEquals(4, coordinator.totalCount)
    }

    @Test
    fun staleExpansionRejectedAfterResetAndFailureAllowsRetry() {
        val coordinator = AudioQueueWindowCoordinator(initialWindowSize = 20, chunkSize = 10, prefetchThreshold = 5)
        coordinator.startSession((1..50).toList())

        val plan1 = coordinator.planExpansionIfNeeded(currentPlayerIndex = 18, currentPlayerItemCount = 20)!!
        coordinator.failExpansion(plan1)
        // Retry allowed immediately after failure without advancing windowEnd
        assertEquals(20, coordinator.windowEnd)
        val plan2 = coordinator.planExpansionIfNeeded(currentPlayerIndex = 18, currentPlayerItemCount = 20)!!
        assertEquals(plan1.ids, plan2.ids)

        // Resetting session invalidates in-flight expansion commit
        coordinator.reset()
        assertFalse(coordinator.commitExpansion(plan2, plan2.ids, 18, 20).accepted)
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
