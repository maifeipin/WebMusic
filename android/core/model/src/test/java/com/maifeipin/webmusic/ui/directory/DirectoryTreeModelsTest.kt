package com.maifeipin.webmusic.ui.directory

import com.maifeipin.webmusic.core.network.DirectoryNodeDto
import org.junit.Assert.*
import org.junit.Test

class DirectoryTreeModelsTest {

    private fun rootDto(
        sourceId: Int,
        name: String,
        path: String,
        count: Int,
        videoCount: Int = 0,
        audioCount: Int = 0,
        subfolderCount: Int = 1,
        hasSubfolders: Boolean = true,
        coverArt: String? = null,
        coverVersion: String? = null,
        coverType: String? = null
    ) = DirectoryNodeDto(
        name = name,
        path = path,
        type = "folder",
        count = count,
        sourceId = sourceId,
        hasSubfolders = hasSubfolders,
        subfolderCount = subfolderCount,
        videoCount = videoCount,
        audioCount = audioCount,
        coverArt = coverArt,
        coverVersion = coverVersion,
        coverType = coverType
    )

    @Test
    fun `fromRootDto enforces empty root path regardless of physical share path and preserves 3_3 cover contract`() {
        val dto = rootDto(
            sourceId = 22,
            name = "DSM918-Media",
            path = "DataSync/media", // 历史物理路径绝不可被替换到根节点 path，否则会丢失 sharedata/ 多前缀
            count = 137487,
            videoCount = 6411,
            audioCount = 131076,
            subfolderCount = 2,
            coverArt = "/api/covers/dir/22",
            coverVersion = "v1",
            coverType = "folder"
        )
        val node = DirectoryTreeNode.fromRootDto(dto)

        assertEquals(22, node.ref.sourceId)
        assertEquals("", node.ref.normalizedPath)
        assertEquals("22:", node.nodeKey)
        assertTrue(node.isSourceRoot)
        assertEquals(0, node.depth)
        assertEquals("DSM918-Media", node.ref.displayName)
        assertEquals("DSM918-Media", node.ref.sourceName)
        assertTrue(node.coverAsset.hasCover)
        assertEquals(MediaImageType.FOLDER, node.coverAsset.imageType)
        assertEquals("dir_22:_v1", node.coverAsset.cacheKey)
    }

    @Test
    fun `computeClampedIndentDp follows stepped clamp from depth 0 to depth 10`() {
        assertEquals(0, DirectoryTreeHelpers.computeClampedIndentDp(0))
        assertEquals(16, DirectoryTreeHelpers.computeClampedIndentDp(1))
        assertEquals(32, DirectoryTreeHelpers.computeClampedIndentDp(2))
        assertEquals(48, DirectoryTreeHelpers.computeClampedIndentDp(3))
        assertEquals(64, DirectoryTreeHelpers.computeClampedIndentDp(4))
        assertEquals(74, DirectoryTreeHelpers.computeClampedIndentDp(5))
        assertEquals(84, DirectoryTreeHelpers.computeClampedIndentDp(6))
        assertEquals(94, DirectoryTreeHelpers.computeClampedIndentDp(7))
        assertEquals(96, DirectoryTreeHelpers.computeClampedIndentDp(8))
        assertEquals(96, DirectoryTreeHelpers.computeClampedIndentDp(9))
        assertEquals(96, DirectoryTreeHelpers.computeClampedIndentDp(10))
        assertEquals(0, DirectoryTreeHelpers.computeClampedIndentDp(-3))
    }

    @Test
    fun `buildAncestorChain produces complete root-to-leaf chain for 5-level path`() {
        val target = DirectoryRef(
            sourceId = 22,
            path = "sharedata/MOVIE/剧集/四大名著/红楼梦",
            displayName = "红楼梦",
            sourceName = "DSM918-Media"
        )
        val chain = DirectoryTreeHelpers.buildAncestorChain(target)
        assertEquals(6, chain.size)
        assertEquals("", chain[0].normalizedPath)
        assertEquals("DSM918-Media", chain[0].displayName)
        assertEquals("sharedata", chain[1].normalizedPath)
        assertEquals("sharedata/MOVIE", chain[2].normalizedPath)
        assertEquals("sharedata/MOVIE/剧集", chain[3].normalizedPath)
        assertEquals("sharedata/MOVIE/剧集/四大名著", chain[4].normalizedPath)
        assertEquals("sharedata/MOVIE/剧集/四大名著/红楼梦", chain[5].normalizedPath)
        assertTrue(chain.all { it.sourceId == 22 })
    }

    @Test
    fun `selectDefaultRootSource chooses dynamically by preferred or largest count without hardcoding`() {
        val srcA = DirectoryTreeNode.fromRootDto(rootDto(101, "Alpha", "", count = 50, videoCount = 50, audioCount = 0))
        val srcB = DirectoryTreeNode.fromRootDto(rootDto(202, "Beta", "", count = 800, videoCount = 10, audioCount = 790))
        val srcC = DirectoryTreeNode.fromRootDto(rootDto(303, "Gamma", "", count = 300, videoCount = 290, audioCount = 10))
        val roots = listOf(srcA, srcB, srcC)

        // 全部模式下选总媒体数最多的 Beta (800)
        assertEquals(202, DirectoryTreeHelpers.selectDefaultRootSource(roots, filter = DirectoryMediaFilter.ALL)?.ref?.sourceId)
        // 视频模式下选视频数最多的 Gamma (290)
        assertEquals(303, DirectoryTreeHelpers.selectDefaultRootSource(roots, filter = DirectoryMediaFilter.VIDEO)?.ref?.sourceId)
        // 音频模式下选音频数最多的 Beta (790)
        assertEquals(202, DirectoryTreeHelpers.selectDefaultRootSource(roots, filter = DirectoryMediaFilter.AUDIO)?.ref?.sourceId)
        // 指定偏好源优先命中
        assertEquals(101, DirectoryTreeHelpers.selectDefaultRootSource(roots, preferredSourceId = 101, filter = DirectoryMediaFilter.ALL)?.ref?.sourceId)
        // 偏好源已不可用时回退到最大源
        assertEquals(202, DirectoryTreeHelpers.selectDefaultRootSource(roots, preferredSourceId = 999, filter = DirectoryMediaFilter.ALL)?.ref?.sourceId)
    }

    @Test
    fun `media filter and image types preserve explicit wire values`() {
        assertEquals("all", DirectoryMediaFilter.ALL.apiValue)
        assertEquals("video", DirectoryMediaFilter.VIDEO.apiValue)
        assertEquals("audio", DirectoryMediaFilter.AUDIO.apiValue)

        assertEquals(MediaImageType.POSTER, MediaImageType.fromWire("poster"))
        assertEquals(MediaImageType.BACKDROP, MediaImageType.fromWire("BACKDROP"))
        assertEquals(MediaImageType.THUMBNAIL, MediaImageType.fromWire("thumbnail"))
        assertEquals(MediaImageType.FOLDER, MediaImageType.fromWire("folder"))
        assertEquals(MediaImageType.ALBUM, MediaImageType.fromWire("album"))
        assertEquals(MediaImageType.LOGO, MediaImageType.fromWire("logo"))

        val rating = MediaRating(provider = "douban", score = 9.7, maxScore = 10.0, voteCount = 3100000L, updatedAt = 1700000000L)
        assertEquals("douban", rating.provider)
        assertEquals(9.7, rating.score, 0.001)
    }
}
