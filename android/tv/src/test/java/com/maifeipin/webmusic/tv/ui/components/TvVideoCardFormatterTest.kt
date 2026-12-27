package com.maifeipin.webmusic.tv.ui.components

import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TV 视频卡片格式化与去重回归测试：
 * - 验证扩展名与压制噪声清理；
 * - 验证 S01E05 / 中文季集号提取；
 * - 验证主标题与副标题严格去重（杜绝重复显示超长目录名/文件名）；
 * - 验证真实缩略图接口预留与分色徽记稳定性。
 */
class TvVideoCardFormatterTest {

    @Test
    fun formatMedia_extractsSeasonEpisodeAndDeduplicatesDirectoryTitle() {
        val dto = MediaFileDto(
            id = 271969,
            filePath = "/sharedata/儿童动画/米奇妙妙屋/米奇妙妙屋.第一季.第12集.avi",
            parentPath = "sharedata/儿童动画/米奇妙妙屋",
            scanSourceId = 19,
            title = "米奇妙妙屋.第一季.第12集.avi",
            artist = null,
            album = null,
            genre = "儿童动画",
            year = null,
            duration = "1445",
            totalSeconds = 1445.0,
            sizeBytes = 180_000_000L,
            fileHash = "abc",
            mediaType = "video",
            coverArt = null,
            container = "avi"
        )

        val display = TvVideoCardFormatter.formatMedia(dto, "https://music.maifeipin.com")
        assertFalse("标题不应残留扩展名", display.primaryTitle.endsWith(".avi", ignoreCase = true))
        assertEquals("第一季 · 第12集", display.episodeBadge)
        assertFalse(
            "主标题已包含「米奇妙妙屋」时，副标题不应重复显示目录名",
            display.secondarySubtitle.contains("米奇妙妙屋")
        )
        assertTrue("副标题应包含时长", display.secondarySubtitle.contains("24:05"))
        assertNull(display.thumbnailUrl)
        assertEquals("米奇", display.monogram)
    }

    @Test
    fun formatMedia_preservesDistinctDirectoryNameAndThumbnailSlot() {
        val dto = MediaFileDto(
            id = 3001,
            filePath = "/media/剧集/射雕英雄传/S01E05.1080p.x265.mkv",
            parentPath = "media/剧集/射雕英雄传",
            scanSourceId = 19,
            title = "S01E05.1080p.x265.mkv",
            artist = null,
            album = null,
            genre = null,
            year = null,
            duration = null,
            totalSeconds = 2700.0,
            sizeBytes = 1_500_000_000L,
            fileHash = "xyz",
            mediaType = "video",
            coverArt = "/api/media/thumb/3001.jpg",
            container = "mkv",
            width = 1920,
            height = 1080
        )

        val display = TvVideoCardFormatter.formatMedia(dto, "https://music.maifeipin.com")
        assertEquals("S01 · E05", display.episodeBadge)
        assertTrue("主标题不含剧名时，副标题应保留所属目录名", display.secondarySubtitle.contains("射雕英雄传"))
        assertTrue(display.secondarySubtitle.contains("45:00"))
        assertEquals("https://music.maifeipin.com/api/media/thumb/3001.jpg", display.thumbnailUrl)
        assertEquals("1080p · MKV", display.formatBadge)
        assertNotNull(display.monogram)
    }

    @Test
    fun formatDurationCompact_handlesHoursAndMinutesCleanly() {
        assertEquals("00:00", TvVideoCardFormatter.formatDurationCompact(0L))
        assertEquals("05:09", TvVideoCardFormatter.formatDurationCompact(309_000L))
        assertEquals("1:12:05", TvVideoCardFormatter.formatDurationCompact(4_325_000L))
    }

    @Test
    fun formatMedia_skipsPureSeasonDirRepetitionAndExtractsShowMonogram() {
        val dto = MediaFileDto(
            id = 271970,
            filePath = "/sharedata/儿童动画/米奇妙妙屋/第一季/111集米奇[迪士尼][牧羊女黛西][01].avi",
            parentPath = "sharedata/儿童动画/米奇妙妙屋/第一季",
            scanSourceId = 19,
            title = "111集米奇[迪士尼][牧羊女黛西][01]",
            artist = null,
            album = null,
            genre = "儿童动画",
            year = null,
            duration = "1382",
            totalSeconds = 1382.0,
            sizeBytes = 120_000_000L,
            fileHash = "m1",
            mediaType = "video",
            coverArt = null,
            container = "avi"
        )

        val display = TvVideoCardFormatter.formatMedia(dto, "https://music.maifeipin.com")
        assertEquals("第一季 · 第01集", display.episodeBadge)
        // 副标题绝不应出现 "第一季 · 第01集 · 第一季 · 23:02" 的重复
        assertEquals("第一季 · 第01集 · 23:02", display.secondarySubtitle)
        // 双字徽记应取剧名「米奇」，而非目录名「第一」或数字「11」
        assertEquals("米奇", display.monogram)
    }

    @Test
    fun formatMedia_deduplicatesReleaseNamedMovieDirectory() {
        val dto = MediaFileDto(
            id = 5002,
            filePath = "/media/电影/Moon.2009.1080p.BluRay.DTS.x264-WiKi/Moon.2009.1080p.BluRay.DTS.x264-WiKi.mkv",
            parentPath = "media/电影/Moon.2009.1080p.BluRay.DTS.x264-WiKi",
            scanSourceId = 19,
            title = "Moon.2009.1080p.BluRay.DTS.x264-WiKi.mkv",
            artist = null,
            album = null,
            genre = "电影",
            year = 2009,
            duration = "5820",
            totalSeconds = 5820.0,
            sizeBytes = 8_000_000_000L,
            fileHash = "moon",
            mediaType = "video",
            coverArt = null,
            container = "mkv"
        )

        val display = TvVideoCardFormatter.formatMedia(dto, "https://music.maifeipin.com")
        assertFalse(
            "去噪后的同名压制目录不应重复出现在副标题中",
            display.secondarySubtitle.contains("BluRay", ignoreCase = true)
        )
        assertTrue(display.secondarySubtitle.contains("1:37:00"))
    }

    @Test
    fun formatWatchRecord_prefersProxiedWorkArtworkAndFallsBackToNullForDefaultCover() {
        val record = VideoWatchRecord(
            mediaId = 280056,
            title = "Black.Mirror.S07E03",
            filePath = "chd/Black.Mirror.S07/Black.Mirror.S07E03.mkv",
            parentPath = "chd/Black.Mirror.S07",
            scanSourceId = 24,
            artist = null,
            album = null,
            genre = null,
            coverArt = null,
            sizeBytes = 4_046_639_464L,
            positionMs = 1_750_000L,
            durationMs = 4_659_000L,
            status = PersistedWatchStatus.IN_PROGRESS,
            watchedAtMs = 1_000L,
            contextDisplayName = "黑镜"
        )
        val withWorkArt = TvVideoCardFormatter.formatWatchRecord(
            record = record,
            nextUpSong = null,
            serverUrl = "https://music.maifeipin.com",
            preferredArtworkPath = "/api/video-works/artwork/proxy?url=https%3A%2F%2Fimage.tmdb.org%2Ft%2Fp%2Fw1280%2Fbm.jpg"
        )
        assertEquals(
            "https://music.maifeipin.com/api/video-works/artwork/proxy?url=https%3A%2F%2Fimage.tmdb.org%2Ft%2Fp%2Fw1280%2Fbm.jpg",
            withWorkArt.thumbnailUrl
        )

        val unmatched = TvVideoCardFormatter.formatWatchRecord(
            record = record,
            nextUpSong = null,
            serverUrl = "https://music.maifeipin.com",
            preferredArtworkPath = null
        )
        assertNull(unmatched.thumbnailUrl)
        assertEquals("黑镜", unmatched.monogram)
    }
}
