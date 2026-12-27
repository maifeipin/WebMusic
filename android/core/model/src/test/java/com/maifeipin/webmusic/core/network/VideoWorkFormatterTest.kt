package com.maifeipin.webmusic.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
