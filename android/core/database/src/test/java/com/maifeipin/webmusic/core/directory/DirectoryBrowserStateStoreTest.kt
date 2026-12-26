package com.maifeipin.webmusic.core.directory

import com.maifeipin.webmusic.core.player.KeyValueStore
import com.maifeipin.webmusic.core.player.VideoPinnedDirectoryRepository
import com.maifeipin.webmusic.ui.directory.DirectoryContentViewMode
import com.maifeipin.webmusic.ui.directory.DirectoryMediaFilter
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.directory.DirectorySortField
import org.junit.Assert.*
import org.junit.Test

private class DirTestKeyValueStore : KeyValueStore {
    val data = LinkedHashMap<String, String>()
    override fun getString(key: String): String? = data[key]
    override fun putString(key: String, value: String) { data[key] = value }
    override fun remove(key: String) { data.remove(key) }
}

class DirectoryBrowserStateStoreTest {

    @Test
    fun `isolates state strictly by server, username, and scopeId`() {
        val kv = DirTestKeyValueStore()
        val store = DirectoryBrowserStateStore(kv)

        val serverA = "https://music.a.example.com"
        val serverB = "https://music.b.example.com"

        // 手机视频目录与手机音乐目录同账号不同 scope 各自独立记忆
        store.save(
            serverA, "admin", DirectoryBrowserStateStore.SCOPE_MOBILE_VIDEO,
            PersistedDirectoryBrowserState(
                selectedSourceId = 22,
                selectedPath = "sharedata/MOVIE/儿童",
                selectedDisplayName = "儿童",
                selectedSourceName = "DSM918-Media",
                expandedNodeKeys = listOf("22:", "22:sharedata", "22:sharedata/movie"),
                mediaFilter = DirectoryMediaFilter.VIDEO,
                recursive = true,
                sortField = DirectorySortField.EPISODE_NATURAL,
                sortDescending = false,
                viewMode = DirectoryContentViewMode.GRID,
                treeCollapsed = false,
                lastFocusedMediaId = 24501
            )
        )
        store.save(
            serverA, "admin", DirectoryBrowserStateStore.SCOPE_MOBILE_MUSIC,
            PersistedDirectoryBrowserState(
                selectedSourceId = 22,
                selectedPath = "media/music/artists/周杰伦",
                selectedDisplayName = "周杰伦",
                selectedSourceName = "DSM918-Media",
                expandedNodeKeys = listOf("22:", "22:media", "22:media/music"),
                mediaFilter = DirectoryMediaFilter.AUDIO,
                recursive = false,
                sortField = DirectorySortField.TITLE,
                sortDescending = true,
                viewMode = DirectoryContentViewMode.LIST,
                treeCollapsed = false,
                lastFocusedMediaId = 88012
            )
        )

        val loadedVideo = store.load(serverA, "admin", DirectoryBrowserStateStore.SCOPE_MOBILE_VIDEO)
        val loadedMusic = store.load(serverA, "admin", DirectoryBrowserStateStore.SCOPE_MOBILE_MUSIC)

        assertEquals("sharedata/MOVIE/儿童", loadedVideo.selectedPath)
        assertEquals(DirectoryMediaFilter.VIDEO, loadedVideo.mediaFilter)
        assertTrue(loadedVideo.recursive)
        assertEquals(24501, loadedVideo.lastFocusedMediaId)

        assertEquals("media/music/artists/周杰伦", loadedMusic.selectedPath)
        assertEquals(DirectoryMediaFilter.AUDIO, loadedMusic.mediaFilter)
        assertFalse(loadedMusic.recursive)
        assertTrue(loadedMusic.sortDescending)
        assertEquals(DirectoryContentViewMode.LIST, loadedMusic.viewMode)
        assertEquals(88012, loadedMusic.lastFocusedMediaId)

        // 切换账号 demo 或切换服务器 serverB 绝不继承 admin@serverA 的任何目录状态
        val otherUser = store.load(serverA, "demo", DirectoryBrowserStateStore.SCOPE_MOBILE_VIDEO, defaultFilter = DirectoryMediaFilter.ALL)
        assertNull(otherUser.selectedSourceId)
        assertNull(otherUser.selectedPath)
        assertTrue(otherUser.expandedNodeKeys.isEmpty())

        val otherServer = store.load(serverB, "admin", DirectoryBrowserStateStore.SCOPE_MOBILE_VIDEO, defaultFilter = DirectoryMediaFilter.ALL)
        assertNull(otherServer.selectedSourceId)
        assertNull(otherServer.selectedPath)
    }

    @Test
    fun `persists tv treeCollapsed state and bounds expandedNodeKeys at 40`() {
        val kv = DirTestKeyValueStore()
        val store = DirectoryBrowserStateStore(kv)
        val manyKeys = (1..60).map { "22:dir/$it" }

        store.save(
            "https://music.example.com", "admin", DirectoryBrowserStateStore.SCOPE_TV_MAIN,
            PersistedDirectoryBrowserState(
                selectedSourceId = 22,
                selectedPath = "sharedata/MOVIE",
                expandedNodeKeys = manyKeys,
                treeCollapsed = true,
                lastFocusedMediaId = 12345,
                lastTreeNodeKey = "22:sharedata/movie"
            )
        )

        val loaded = store.load("https://music.example.com", "admin", DirectoryBrowserStateStore.SCOPE_TV_MAIN)
        assertTrue(loaded.treeCollapsed)
        assertEquals(DirectoryBrowserStateStore.MAX_EXPANDED_KEYS, loaded.expandedNodeKeys.size)
        assertEquals("22:dir/60", loaded.expandedNodeKeys.last())
        assertEquals(12345, loaded.lastFocusedMediaId)
        assertEquals("22:sharedata/movie", loaded.lastTreeNodeKey)
    }

    @Test
    fun `VideoPinnedDirectoryRepository remains backward compatible with legacy json lacking mediaFilter`() {
        val kv = DirTestKeyValueStore()
        val repo = VideoPinnedDirectoryRepository(kv) { 1000L }
        val server = "https://music.example.com"
        val user = "admin"
        val legacyKey = VideoPinnedDirectoryRepository.scopeKey(server, user)
        // 老版本持久化 JSON 中不含 mediaFilter 字段
        kv.putString(
            legacyKey,
            """[{"sourceId":22,"path":"sharedata/MOVIE/Hot","defaultName":"Hot","pinnedAtMs":500}]"""
        )

        val loaded = repo.getAll(server, user)
        assertEquals(1, loaded.size)
        assertEquals("all", loaded[0].mediaFilter)
        assertEquals("22:sharedata/movie/hot", loaded[0].stableKey)

        // 新收藏写入明确 mediaFilter
        val updated = repo.pin(server, user, DirectoryRef(22, "media/music/artists", "artists"), mediaFilter = "audio")
        assertEquals(2, updated.size)
        assertEquals("audio", updated.first { it.path == "media/music/artists" }.mediaFilter)
    }
}
