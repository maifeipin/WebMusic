package com.maifeipin.webmusic.core.player

import com.maifeipin.webmusic.core.network.MediaFileDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoEpisodeSorterTest {

    private fun video(id: Int, path: String, title: String? = null, album: String? = null) = MediaFileDto(
        id = id,
        filePath = path,
        title = title ?: path.substringAfterLast('/').substringBeforeLast('.'),
        artist = null,
        album = album,
        genre = null,
        year = null,
        duration = null,
        sizeBytes = null,
        fileHash = null,
        mediaType = "video"
    )

    @Test
    fun `sorts E01 E02 E10 ignoring year and resolution noise`() {
        val dir = "pter/Nie.Zhai.1994.576p.WEB-DL.H264.AAC"
        val e10 = video(10, "$dir/Nie.Zhai.E10.576p.WEB-DL.H264.AAC.mp4")
        val e02 = video(2, "$dir/Nie.Zhai.E02.576p.WEB-DL.H264.AAC.mp4")
        val e01 = video(1, "$dir/Nie.Zhai.E01.576p.WEB-DL.H264.AAC.mp4")
        val otherDir = video(99, "pter/OtherShow/Other.E01.mp4")

        val playlist = VideoEpisodeSorter.buildSameDirectoryPlaylist(e02, listOf(e10, otherDir, e02, e01))
        assertEquals(listOf(1, 2, 10), playlist.map { it.id })
        assertEquals("E01", VideoEpisodeSorter.extractEpisodeKey(e01.filePath, e01.title).badge)
    }

    @Test
    fun `sorts season and episode tags including S03_01 and 3x04`() {
        val dir = "pter/Aerial.China.4K"
        val s2e1 = video(21, "$dir/Aerial.China.S02_01.2160p.H265.ts")
        val s1e6 = video(16, "$dir/Aerial.China.S01E06.2160p.H265.ts")
        val s1e1 = video(11, "$dir/Aerial.China.1x01.2160p.H265.ts")

        val playlist = VideoEpisodeSorter.buildSameDirectoryPlaylist(s1e6, listOf(s2e1, s1e6, s1e1))
        assertEquals(listOf(11, 16, 21), playlist.map { it.id })
        assertEquals("S02E01", VideoEpisodeSorter.extractEpisodeKey(s2e1.filePath, s2e1.title).badge)
    }

    @Test
    fun `sorts chinese numerals and arabic episode tags naturally`() {
        val dir = "pter/舌尖上的中国"
        val ep12 = video(12, "$dir/舌尖上的中国 第十二集 自然的馈赠.mkv")
        val ep3 = video(3, "$dir/舌尖上的中国 第三集 转化的灵感.mkv")
        val ep2 = video(2, "$dir/舌尖上的中国 第二集 主食的故事.mkv")
        val ep1 = video(1, "$dir/舌尖上的中国 第一集 开篇.mkv")

        val playlist = VideoEpisodeSorter.buildSameDirectoryPlaylist(ep3, listOf(ep12, ep3, ep2, ep1))
        assertEquals(listOf(1, 2, 3, 12), playlist.map { it.id })
        assertEquals("E12", VideoEpisodeSorter.extractEpisodeKey(ep12.filePath, ep12.title).badge)
    }

    @Test
    fun `avoids false positives on 1280高清 and duplicate copy suffix while keeping natural order`() {
        val dir = "nas/90部高清英语原声动画片"
        val ia4 = video(4, "$dir/冰河世纪4BD中英双字1280高清(1).rmvb")
        val ia2 = video(2, "$dir/冰河世纪2BD中英双字1280高清版(1).rmvb")
        val ia1 = video(1, "$dir/冰河世纪1BD中英双字1280高清.rmvb")
        val ia3 = video(3, "$dir/冰河世纪3BD中英双字1280高清版(1).rmvb")

        val playlist = VideoEpisodeSorter.buildSameDirectoryPlaylist(ia2, listOf(ia4, ia2, ia1, ia3))
        assertEquals(listOf(1, 2, 3, 4), playlist.map { it.id })
        assertFalse(VideoEpisodeSorter.extractEpisodeKey(ia1.filePath, ia1.title).hasExplicitOrder)
    }

    @Test
    fun `sorts leading CJK numbers and 上中下 parts properly`() {
        val dir = "nas/熊出没"
        val p3 = video(3, "$dir/神秘松果（下）_1080p.mp4")
        val p2 = video(2, "$dir/神秘松果（中）_1080p.mp4")
        val p1 = video(1, "$dir/神秘松果（上）_1080p.mp4")
        val lead = video(0, "$dir/01真假相亲_1080p.mp4")

        val playlist = VideoEpisodeSorter.buildSameDirectoryPlaylist(p2, listOf(p3, p2, p1, lead))
        assertEquals(listOf(0, 1, 2, 3), playlist.map { it.id })
        assertEquals("#01", VideoEpisodeSorter.extractEpisodeKey(lead.filePath, lead.title).badge)
    }

    @Test
    fun `video progress thresholds skip short MVs and clear near completion`() {
        // 4 分钟音乐 MV：时长足够，但片头 10 秒与片尾 15 秒不存
        assertFalse(VideoProgressStore.shouldPersistProgress(10_000L, 240_000L))
        assertTrue(VideoProgressStore.shouldPersistProgress(65_000L, 240_000L))
        assertFalse(VideoProgressStore.shouldPersistProgress(225_000L, 240_000L))
        // 2 分钟短 MV：不记录断点续播
        assertFalse(VideoProgressStore.shouldPersistProgress(60_000L, 120_000L))
        assertEquals("01:05", VideoProgressStore.formatPosition(65_000L))
        assertEquals("1:02:03", VideoProgressStore.formatPosition(3_723_000L))
        assertEquals(listOf("影视", "精选", "科幻"), VideoProgressStore.parseTags("影视，精选, 科幻, Unknown, 精选"))
        assertEquals("影视, 精选", VideoProgressStore.joinTags(listOf("影视", " 精选 ", "影视")))
    }

    @Test
    fun `sorts chinese season numerals and recursive multi-season paths accurately`() {
        val seasons = listOf(
            "超级飞侠第十季", "超级飞侠第二季", "超级飞侠第一季",
            "超级飞侠第十一季", "超级飞侠第四季", "超级飞侠第三季",
            "超级飞侠第九季", "超级飞侠第二十季", "超级飞侠第十二季"
        )
        val sorted = seasons.sortedWith(VideoEpisodeSorter::compareNatural)
        assertEquals(
            listOf(
                "超级飞侠第一季", "超级飞侠第二季", "超级飞侠第三季", "超级飞侠第四季",
                "超级飞侠第九季", "超级飞侠第十季", "超级飞侠第十一季", "超级飞侠第十二季", "超级飞侠第二十季"
            ),
            sorted
        )

        // 混合阿拉伯数字与中文季号：第一季 < 第2季 < 第十季
        val mixed = listOf("第十季", "第2季", "第一季").sortedWith(VideoEpisodeSorter::compareNatural)
        assertEquals(listOf("第一季", "第2季", "第十季"), mixed)

        // 递归多季排序：第一季(01,02,10) -> 第二季(01,02) -> 第十季(01)
        val multiSeason = listOf(
            video(6, "超级飞侠/第十季/第01集.mp4"),
            video(5, "超级飞侠/第二季/第02集.mp4"),
            video(4, "超级飞侠/第二季/第01集.mp4"),
            video(3, "超级飞侠/第一季/第10集.mp4"),
            video(2, "超级飞侠/第一季/第02集.mp4"),
            video(1, "超级飞侠/第一季/第01集.mp4")
        ).sortedWith(VideoEpisodeSorter::comparePathThenEpisodes)

        assertEquals(listOf(1, 2, 3, 4, 5, 6), multiSeason.map { it.id })
    }
}
