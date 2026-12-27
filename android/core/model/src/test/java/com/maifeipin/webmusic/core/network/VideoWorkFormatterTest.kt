package com.maifeipin.webmusic.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoWorkFormatterTest {

    @Test
    fun preferredBadgeText_prioritizesDoubanThenImdbThenTmdb() {
        val allThree = VideoWorkSummaryDto(
            doubanScore = 9.4,
            imdbScore = 8.7,
            tmdbScore = 8.5,
            compositeScore = 9.0
        )
        assertEquals("豆 9.4", VideoWorkFormatter.preferredBadgeText(allThree))

        val imdbOnly = VideoWorkSummaryDto(imdbScore = 8.7, tmdbScore = 8.5)
        assertEquals("IMDb 8.7", VideoWorkFormatter.preferredBadgeText(imdbOnly))

        val tmdbOnly = VideoWorkSummaryDto(tmdbScore = 7.9)
        assertEquals("TMDB 7.9", VideoWorkFormatter.preferredBadgeText(tmdbOnly))

        val none = VideoWorkSummaryDto()
        assertNull(VideoWorkFormatter.preferredBadgeText(none))
    }

    @Test
    fun topLeftBadgeText_formatsSeriesEpisodesResolutionAndMultiVersion() {
        val series = VideoWorkSummaryDto(workType = "tv", linkedFileCount = 62)
        assertEquals("62集", VideoWorkFormatter.topLeftBadgeText(series))

        val movie4kDv = VideoWorkSummaryDto(
            workType = "movie",
            linkedFileCount = 2,
            primaryResolutionTag = "4K",
            primaryHdrTag = "DV"
        )
        assertEquals("4K DV", VideoWorkFormatter.topLeftBadgeText(movie4kDv))

        val movieMulti = VideoWorkSummaryDto(workType = "movie", linkedFileCount = 3)
        assertEquals("3版", VideoWorkFormatter.topLeftBadgeText(movieMulti))
    }

    @Test
    fun formatVoteCount_formatsChineseCompactThresholds() {
        assertEquals("200万", VideoWorkFormatter.formatVoteCount(2_000_000))
        assertEquals("2.3万", VideoWorkFormatter.formatVoteCount(23_260))
        assertEquals("2.9k", VideoWorkFormatter.formatVoteCount(2_900))
        assertEquals("420", VideoWorkFormatter.formatVoteCount(420))
        assertNull(VideoWorkFormatter.formatVoteCount(0))
    }

    @Test
    fun resolveFullArtworkUrl_handlesRelativeAndAbsolutePaths() {
        assertEquals(
            "https://music.maifeipin.com/api/video-works/artwork/proxy?url=x",
            VideoWorkFormatter.resolveFullArtworkUrl(
                "https://music.maifeipin.com/",
                "/api/video-works/artwork/proxy?url=x"
            )
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w500/abc.jpg",
            VideoWorkFormatter.resolveFullArtworkUrl(
                "https://music.maifeipin.com",
                "https://image.tmdb.org/t/p/w500/abc.jpg"
            )
        )
        assertNull(VideoWorkFormatter.resolveFullArtworkUrl("https://music.maifeipin.com", null))
    }

    @Test
    fun orderedWholeWorkRatings_excludesSeasonScopedAndOrdersProviders() {
        val ratings = listOf(
            VideoWorkRatingDto(provider = "tmdb", score = 8.5),
            VideoWorkRatingDto(provider = "douban", score = 9.2, seasonNumber = 1),
            VideoWorkRatingDto(provider = "imdb", score = 8.7),
            VideoWorkRatingDto(provider = "douban", score = 9.4)
        )
        val ordered = VideoWorkFormatter.orderedWholeWorkRatings(ratings)
        assertEquals(listOf("douban", "imdb", "tmdb"), ordered.map { it.provider })
        assertEquals(9.4, ordered.first().score, 0.001)
    }

    @Test
    fun pickPrimaryLink_prefersPrimaryFlagElseFirst() {
        val a = VideoWorkFileLinkDto(id = 1, mediaFileId = 10, isPrimaryVersion = false)
        val b = VideoWorkFileLinkDto(id = 2, mediaFileId = 20, isPrimaryVersion = true)
        assertEquals(20, VideoWorkFormatter.pickPrimaryLink(listOf(a, b))?.mediaFileId)
        assertEquals(10, VideoWorkFormatter.pickPrimaryLink(listOf(a))?.mediaFileId)
    }

    @Test
    fun buildSeasonFilters_exposesAllSpecialSeasonsAndUnseasoned() {
        val links = listOf(
            VideoWorkFileLinkDto(id = 1, mediaFileId = 1, seasonNumber = 0, episodeStart = 1),
            VideoWorkFileLinkDto(id = 2, mediaFileId = 2, seasonNumber = 1, episodeStart = 1),
            VideoWorkFileLinkDto(id = 3, mediaFileId = 3, seasonNumber = 2, episodeStart = 1),
            VideoWorkFileLinkDto(id = 4, mediaFileId = 4, seasonNumber = null, episodeStart = 5)
        )
        val filters = VideoWorkEpisodeSelectionHelper.buildSeasonFilters(links)
        assertEquals(
            listOf("全部剧集", "特别篇", "第 1 季", "第 2 季", "未分季"),
            filters.map { it.label }
        )
        assertEquals(4, filters.first().let { f -> links.count { f.matches(it) } })
        assertEquals(1, filters.last().let { f -> links.count { f.matches(it) } })
    }

    @Test
    fun resolveResumePlan_alignsSeasonToResumeTarget_AndUsesNextUpAfterCompletion() {
        val links = listOf(
            VideoWorkFileLinkDto(id = 1, mediaFileId = 101, seasonNumber = 1, episodeStart = 1),
            VideoWorkFileLinkDto(id = 2, mediaFileId = 102, seasonNumber = 1, episodeStart = 2),
            VideoWorkFileLinkDto(id = 3, mediaFileId = 103, seasonNumber = 2, episodeStart = 1),
            VideoWorkFileLinkDto(id = 4, mediaFileId = 104, seasonNumber = null, episodeStart = 99)
        )

        // 1) In-progress S02E01 -> selects Season(2)
        val inProg = VideoWorkEpisodeSelectionHelper.resolveResumePlan(
            links,
            mapOf(103 to WorkEpisodeWatchHint(positionMs = 60_000L, isCompleted = false, watchedAtMs = 500L)),
            isEpisodic = true
        )
        assertEquals(103, inProg.targetLink?.mediaFileId)
        assertEquals("s_2", inProg.initialSeasonFilter.key)
        assertEquals(true, inProg.isInProgress)

        // 2) Completed S01E02 -> NEXT_UP advances to S02E01 and selects Season(2)
        val nextUp = VideoWorkEpisodeSelectionHelper.resolveResumePlan(
            links,
            mapOf(
                101 to WorkEpisodeWatchHint(positionMs = 1000L, isCompleted = true, watchedAtMs = 100L),
                102 to WorkEpisodeWatchHint(positionMs = 1000L, isCompleted = true, watchedAtMs = 200L)
            ),
            isEpisodic = true
        )
        assertEquals(103, nextUp.targetLink?.mediaFileId)
        assertEquals("s_2", nextUp.initialSeasonFilter.key)
        assertEquals(true, nextUp.isNextUp)

        // 3) Completed S02E01 -> NEXT_UP advances to unseasoned #104 and selects Unseasoned
        val unseasonedNext = VideoWorkEpisodeSelectionHelper.resolveResumePlan(
            links,
            mapOf(103 to WorkEpisodeWatchHint(positionMs = 1000L, isCompleted = true, watchedAtMs = 300L)),
            isEpisodic = true
        )
        assertEquals(104, unseasonedNext.targetLink?.mediaFileId)
        assertEquals("unseasoned", unseasonedNext.initialSeasonFilter.key)

        // 4) All completed -> restarts first link
        val allDone = VideoWorkEpisodeSelectionHelper.resolveResumePlan(
            links,
            links.associate { it.mediaFileId to WorkEpisodeWatchHint(1000L, true, 100L) },
            isEpisodic = true
        )
        assertEquals(101, allDone.targetLink?.mediaFileId)
        assertEquals(true, allDone.allCompleted)
    }

    @Test
    fun isSameTrustedOrigin_enforcesExactSchemeHostAndEffectivePort() {
        val trusted = "https://music.maifeipin.com"
        assertTrue(VideoWorkFormatter.isSameTrustedOrigin("https://music.maifeipin.com/api/video-works/artwork/proxy?url=x", trusted))
        assertTrue(VideoWorkFormatter.isSameTrustedOrigin("HTTPS://MUSIC.MAIFEIPIN.COM:443/api/video-works/artwork/proxy?url=x", trusted))
        assertTrue(VideoWorkFormatter.isSameTrustedOrigin("http://10.67.89.105:80/api/img", "http://10.67.89.105"))

        // Prefix spoofing, userinfo trick, scheme downgrade, port mismatch, third-party domain MUST be rejected
        assertFalse(VideoWorkFormatter.isSameTrustedOrigin("https://music.maifeipin.com.evil.com/api/x", trusted))
        assertFalse(VideoWorkFormatter.isSameTrustedOrigin("https://music.maifeipin.com@evil.com/api/x", trusted))
        assertFalse(VideoWorkFormatter.isSameTrustedOrigin("http://music.maifeipin.com/api/x", trusted))
        assertFalse(VideoWorkFormatter.isSameTrustedOrigin("https://music.maifeipin.com:8443/api/x", trusted))
        assertFalse(VideoWorkFormatter.isSameTrustedOrigin("https://image.tmdb.org/t/p/w780/poster.jpg", trusted))
        assertFalse(VideoWorkFormatter.isSameTrustedOrigin("", trusted))
        assertFalse(VideoWorkFormatter.isSameTrustedOrigin(null, trusted))
    }
}
