package com.maifeipin.webmusic.core.player

import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import org.junit.Assert.*
import org.junit.Test

private class InMemoryKeyValueStore : KeyValueStore {
    val map = LinkedHashMap<String, String>()
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String) {
        map[key] = value
    }
    override fun remove(key: String) {
        map.remove(key)
    }
}

class VideoWatchRepositoryTest {

    private fun episode(id: Int, name: String, dir: String = "超级飞侠/第一季", sourceId: Int = 1, durationSec: Double = 720.0) =
        MediaFileDto(
            id = id,
            filePath = "$dir/$name.mp4",
            title = name,
            artist = null,
            album = null,
            genre = "儿童动画",
            year = null,
            duration = durationSec.toString(),
            sizeBytes = 150_000_000L,
            fileHash = null,
            totalSeconds = durationSec,
            mediaType = "video",
            scanSourceId = sourceId,
            parentPath = dir
        )

    @Test
    fun `strictly isolates watch records and pinned dirs by account and never auto-migrates legacy unscoped keys`() {
        val store = InMemoryKeyValueStore()
        // 模拟存在旧版无账号归属的遗留键：新 Repository 绝不允许自动将其迁移给首次登录用户
        store.putString("legacy_unscoped_key", """[{"id":999,"title":"LegacySecret"}]""")

        var now = 1_000L
        val watchRepo = VideoWatchRepository(store) { now++ }
        val pinRepo = VideoPinnedDirectoryRepository(store) { now++ }
        val server = "https://music.example.com"

        // 首次登录 alice 不应读到任何遗留无归属数据
        assertTrue(watchRepo.getAllRecords(server, "alice").isEmpty())
        assertTrue(watchRepo.getAllRecords(server, "bob").isEmpty())

        val ep1 = episode(1, "第01集")
        val ctx = VideoPlaybackContext.forMediaItem(ep1)
        watchRepo.savePlaybackProgress(server, "alice", ep1, ctx, positionMs = 120_000L, durationMs = 720_000L)
        pinRepo.pin(server, "alice", DirectoryRef(1, "超级飞侠/第一季", "第一季"))

        // alice 可见，bob 完全不可见
        assertEquals(1, watchRepo.getAllRecords(server, "alice").size)
        assertEquals(120_000L, watchRepo.getSavedResumePositionMs(server, "alice", 1))
        assertTrue(watchRepo.getAllRecords(server, "bob").isEmpty())
        assertEquals(0L, watchRepo.getSavedResumePositionMs(server, "bob", 1))

        assertEquals(1, pinRepo.getAll(server, "alice").size)
        assertTrue(pinRepo.getAll(server, "bob").isEmpty())
    }

    @Test
    fun `decouples short video completion from resume thresholds and dynamically derives NEXT_UP`() {
        val store = InMemoryKeyValueStore()
        var now = 10_000L
        val repo = VideoWatchRepository(store) { now += 1_000L; now }
        val server = "https://music.example.com"

        // 不足 3 分钟（90 秒）的儿童动画 / MV：播放到 92%（83 秒）也必须标记为 COMPLETED
        val ep1 = episode(1, "第01集", durationSec = 90.0)
        val ep2 = episode(2, "第02集", durationSec = 90.0)
        val ep3 = episode(3, "第03集", durationSec = 90.0)
        val ctx = VideoPlaybackContext.forDirectory(DirectoryRef(1, "超级飞侠/第一季", "第一季"), recursive = false)

        repo.savePlaybackProgress(server, "alice", ep1, ctx, positionMs = 83_000L, durationMs = 90_000L)
        val rec1 = repo.getRecord(server, "alice", 1)
        assertNotNull(rec1)
        assertEquals(PersistedWatchStatus.COMPLETED, rec1!!.status)
        assertEquals(90_000L, rec1.durationMs)
        assertEquals(0L, repo.getSavedResumePositionMs(server, "alice", 1))

        // 动态推导 NEXT_UP：应指向 ep2
        val recordsMap = repo.getRecordsMap(server, "alice")
        val action1 = VideoWatchRepository.resolveDirectoryAction(listOf(ep1, ep2, ep3), recordsMap)
        assertTrue(action1 is DirectoryResumeAction.ContinueNextUp)
        assertEquals(2, (action1 as DirectoryResumeAction.ContinueNextUp).nextEpisode.id)
        assertEquals(
            DisplayWatchStatus.NEXT_UP,
            VideoWatchRepository.resolveDisplayStatus(2, recordsMap, action1.nextEpisode.id)
        )

        // 若目录中删除了 ep2，动态推导立刻指向 ep3，不存在过期持久化的 NEXT_UP
        val actionAfterDelete = VideoWatchRepository.resolveDirectoryAction(listOf(ep1, ep3), recordsMap)
        assertTrue(actionAfterDelete is DirectoryResumeAction.ContinueNextUp)
        assertEquals(3, (actionAfterDelete as DirectoryResumeAction.ContinueNextUp).nextEpisode.id)
    }

    @Test
    fun `preserves recursive multi-season playback context in continue watching and collapses same series`() {
        val store = InMemoryKeyValueStore()
        var now = 100_000L
        val repo = VideoWatchRepository(store) { now += 1_000L; now }
        val server = "https://music.example.com"

        val rootRef = DirectoryRef(sourceId = 3, path = "超级飞侠", displayName = "超级飞侠")
        val recursiveCtx = VideoPlaybackContext.forDirectory(rootRef, recursive = true)

        val s1e1 = episode(10, "第01集", dir = "超级飞侠/第一季", sourceId = 3)
        val s2e1 = episode(20, "第01集", dir = "超级飞侠/第二季", sourceId = 3)

        repo.markCompleted(server, "alice", s1e1, recursiveCtx, durationMs = 720_000L)
        repo.savePlaybackProgress(server, "alice", s2e1, recursiveCtx, positionMs = 300_000L, durationMs = 720_000L)

        // 首页「继续观看」同剧集聚合只展示最新观看的一张卡（s2e1）
        val cards = repo.getContinueWatchingCards(server, "alice")
        assertEquals(1, cards.size)
        assertEquals(20, cards.first().mediaId)

        // 恢复播放上下文必须完整保留 recursive=true、PATH_EPISODE、sourceId=3、directoryPath="超级飞侠"
        val restoredCtx = cards.first().toPlaybackContext()
        assertTrue(restoredCtx.recursive)
        assertEquals(VideoSortMode.PATH_EPISODE, restoredCtx.sortMode)
        assertEquals(3, restoredCtx.sourceId)
        assertEquals("超级飞侠", restoredCtx.normalizedDirectoryPath)

        // 清除非递归仅清理单季，递归清理整个剧集子树
        val clearedSingle = repo.clearDirectoryProgress(server, "alice", sourceId = 3, dirPath = "超级飞侠/第一季", recursive = false)
        assertEquals(1, clearedSingle)
        assertEquals(1, repo.getAllRecords(server, "alice").size)

        val clearedAll = repo.clearDirectoryProgress(server, "alice", sourceId = 3, dirPath = "超级飞侠", recursive = true)
        assertEquals(1, clearedAll)
        assertTrue(repo.getAllRecords(server, "alice").isEmpty())
    }

    @Test
    fun `pinned directory supports pin rename reorder and unpin`() {
        val store = InMemoryKeyValueStore()
        val repo = VideoPinnedDirectoryRepository(store) { 1000L }
        val server = "https://music.example.com"

        val d1 = DirectoryRef(1, "动画/超级飞侠", "超级飞侠", sourceName = "家庭NAS")
        val d2 = DirectoryRef(1, "演唱会/2025", "2025", sourceName = "家庭NAS")

        repo.pin(server, "alice", d1)
        repo.pin(server, "alice", d2)
        assertEquals(listOf("超级飞侠", "2025"), repo.getAll(server, "alice").map { it.displayName })

        repo.rename(server, "alice", d2.stableKey, "周杰伦演唱会")
        repo.move(server, "alice", d2.stableKey, -1)
        assertEquals(listOf("周杰伦演唱会", "超级飞侠"), repo.getAll(server, "alice").map { it.displayName })

        repo.unpin(server, "alice", d1.stableKey)
        assertEquals(listOf("周杰伦演唱会"), repo.getAll(server, "alice").map { it.displayName })
    }

    @Test
    fun `clearing source root non-recursively only clears root direct files and never touches subdirs or unknown sources`() {
        val store = InMemoryKeyValueStore()
        var now = 200_000L
        val repo = VideoWatchRepository(store) { now += 1_000L; now }
        val server = "https://music.example.com"

        // 1. 扫描源 1 根目录直属视频（parentPath = ""，即使 filePath 含前缀也不应误判为子目录）
        val rootDirectVideo = MediaFileDto(
            id = 101,
            filePath = "smb://home/Media/root_movie.mp4",
            title = "根目录电影",
            artist = null,
            album = null,
            genre = "电影",
            year = null,
            duration = "5400",
            sizeBytes = 2_000_000_000L,
            fileHash = null,
            totalSeconds = 5400.0,
            mediaType = "video",
            scanSourceId = 1,
            parentPath = ""
        )
        // 2. 扫描源 1 子目录视频
        val subDirVideo = episode(102, "第01集", dir = "儿童动画/第一季", sourceId = 1)
        // 3. 扫描源 2 根目录直属视频（另一个 NAS）
        val otherNasRootVideo = MediaFileDto(
            id = 103,
            filePath = "backup_root.mp4",
            title = "备用NAS根目录电影",
            artist = null,
            album = null,
            genre = "电影",
            year = null,
            duration = "3600",
            sizeBytes = 1_500_000_000L,
            fileHash = null,
            totalSeconds = 3600.0,
            mediaType = "video",
            scanSourceId = 2,
            parentPath = ""
        )
        // 4. 未知扫描源（scanSourceId = null）的离线/旧记录
        val unknownSourceVideo = MediaFileDto(
            id = 104,
            filePath = "儿童动画/第一季/离线剧集.mp4",
            title = "未知源视频",
            artist = null,
            album = null,
            genre = null,
            year = null,
            duration = "720",
            sizeBytes = 100_000_000L,
            fileHash = null,
            totalSeconds = 720.0,
            mediaType = "video",
            scanSourceId = null,
            parentPath = "儿童动画/第一季"
        )

        val rootCtx = VideoPlaybackContext.forDirectory(DirectoryRef(1, "", "家庭NAS"), recursive = false)
        repo.savePlaybackProgress(server, "alice", rootDirectVideo, rootCtx, positionMs = 600_000L, durationMs = 5_400_000L)
        repo.savePlaybackProgress(server, "alice", subDirVideo, VideoPlaybackContext.forMediaItem(subDirVideo), positionMs = 120_000L, durationMs = 720_000L)
        repo.savePlaybackProgress(server, "alice", otherNasRootVideo, VideoPlaybackContext.forDirectory(DirectoryRef(2, "", "备用NAS"), false), positionMs = 240_000L, durationMs = 3_600_000L)
        repo.savePlaybackProgress(server, "alice", unknownSourceVideo, VideoPlaybackContext.forOffline(unknownSourceVideo), positionMs = 180_000L, durationMs = 720_000L)

        // 扫描源 1 根目录非递归：受影响条数必须仅为 1（仅根目录直属文件 101）
        assertEquals(1, repo.countDirectoryProgress(server, "alice", sourceId = 1, dirPath = "", recursive = false))
        // 扫描源 1 根目录递归：受影响条数为 2（101 + 102），绝不包含扫描源 2（103）和未知扫描源（104）
        assertEquals(2, repo.countDirectoryProgress(server, "alice", sourceId = 1, dirPath = "", recursive = true))
        // sourceId=null 且 dirPath="" 禁止全量清除
        assertEquals(0, repo.countDirectoryProgress(server, "alice", sourceId = null, dirPath = "", recursive = true))

        // 执行根目录非递归清除：只删除 101，子目录 102、备用 NAS 103、未知源 104 全部保留
        val removedNonRecursive = repo.clearDirectoryProgress(server, "alice", sourceId = 1, dirPath = "", recursive = false)
        assertEquals(1, removedNonRecursive)
        assertNull(repo.getRecord(server, "alice", 101))
        assertNotNull(repo.getRecord(server, "alice", 102))
        assertNotNull(repo.getRecord(server, "alice", 103))
        assertNotNull(repo.getRecord(server, "alice", 104))

        // 清除扫描源 1 的具体子目录时，绝不误删未知扫描源（scanSourceId = null）的同名路径记录 104
        assertEquals(1, repo.countDirectoryProgress(server, "alice", sourceId = 1, dirPath = "儿童动画/第一季", recursive = false))
        val removedSubDir = repo.clearDirectoryProgress(server, "alice", sourceId = 1, dirPath = "儿童动画/第一季", recursive = false)
        assertEquals(1, removedSubDir)
        assertNull(repo.getRecord(server, "alice", 102))
        assertNotNull(repo.getRecord(server, "alice", 103))
        assertNotNull(repo.getRecord(server, "alice", 104))
    }

    @Test
    fun `persists and restores descending playback sort direction in watch context`() {
        val store = InMemoryKeyValueStore()
        var now = 300_000L
        val repo = VideoWatchRepository(store) { now += 1_000L; now }
        val server = "https://music.example.com"

        val dirRef = DirectoryRef(sourceId = 1, path = "超级飞侠/第十季", displayName = "第十季")
        val descCtx = VideoPlaybackContext.forDirectory(dirRef, recursive = false, sortDescending = true)
        val ep5 = episode(5, "第05集", dir = "超级飞侠/第十季", sourceId = 1)

        repo.savePlaybackProgress(server, "alice", ep5, descCtx, positionMs = 300_000L, durationMs = 720_000L)

        // 从持久化存储重新反序列化并恢复播放上下文
        val repoReloaded = VideoWatchRepository(store) { now }
        val restoredRec = repoReloaded.getRecord(server, "alice", 5)
        assertNotNull(restoredRec)
        assertTrue(restoredRec!!.contextSortDescending)

        val restoredCtx = restoredRec.toPlaybackContext()
        assertTrue(restoredCtx.sortDescending)
        assertEquals("desc", restoredCtx.effectiveSortDirection())
        assertEquals(1, restoredCtx.sourceId)
        assertEquals("超级飞侠/第十季", restoredCtx.normalizedDirectoryPath)
    }
}
