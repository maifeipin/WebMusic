package com.maifeipin.webmusic.ui.navigation

import com.maifeipin.webmusic.core.player.KeyValueStore
import com.maifeipin.webmusic.ui.video.VideoHomeTab
import org.junit.Assert.assertEquals
import org.junit.Test

private class InMemoryNavKeyValueStore : KeyValueStore {
    private val map = linkedMapOf<String, String>()
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String) {
        map[key] = value
    }
    override fun remove(key: String) {
        map.remove(key)
    }
}

class MainNavStateStoreTest {

    @Test
    fun defaultLoadReturnsMoviesLibraryVideoDirectoryAndMineRecent() {
        val store = MainNavStateStore(InMemoryNavKeyValueStore())
        val snap = store.load()
        assertEquals(RootTab.VIDEO, snap.rootTab)
        assertEquals(MusicSubTab.LIBRARY, snap.musicSubTab)
        assertEquals(VideoHomeTab.DIRECTORY, snap.videoSubTab)
        assertEquals(MineSubTab.RECENT, snap.mineSubTab)
    }

    @Test
    fun saveAndReloadPersistsAllFourRootTabsAndSubTabs() {
        val kv = InMemoryNavKeyValueStore()
        val store = MainNavStateStore(kv)

        store.saveRoot(RootTab.MINE)
        store.saveMusicSub(MusicSubTab.DIRECTORY)
        store.saveVideoSub(VideoHomeTab.LIST)
        store.saveMineSub(MineSubTab.FAVORITES)

        val reloaded = MainNavStateStore(kv).load()
        assertEquals(RootTab.MINE, reloaded.rootTab)
        assertEquals(MusicSubTab.DIRECTORY, reloaded.musicSubTab)
        assertEquals(VideoHomeTab.LIST, reloaded.videoSubTab)
        assertEquals(MineSubTab.FAVORITES, reloaded.mineSubTab)

        store.saveRoot(RootTab.DIRECTORIES)
        store.saveMusicSub(MusicSubTab.OFFLINE)
        store.saveVideoSub(VideoHomeTab.RECENT)
        store.saveMineSub(MineSubTab.PLAYLISTS)

        val reloaded2 = MainNavStateStore(kv).load()
        assertEquals(RootTab.DIRECTORIES, reloaded2.rootTab)
        assertEquals(MusicSubTab.OFFLINE, reloaded2.musicSubTab)
        assertEquals(VideoHomeTab.RECENT, reloaded2.videoSubTab)
        assertEquals(MineSubTab.PLAYLISTS, reloaded2.mineSubTab)

        store.saveRoot(RootTab.MUSIC)
        assertEquals(RootTab.MUSIC, MainNavStateStore(kv).load().rootTab)
    }

    @Test
    fun legacyAndAliasRootTabValuesMapCorrectly() {
        assertEquals(RootTab.VIDEO, RootTab.fromStored("VIDEO"))
        assertEquals(RootTab.VIDEO, RootTab.fromStored("video"))
        assertEquals(RootTab.VIDEO, RootTab.fromStored("MOVIES"))
        assertEquals(RootTab.DIRECTORIES, RootTab.fromStored("DIRECTORIES"))
        assertEquals(RootTab.DIRECTORIES, RootTab.fromStored("directory"))
        assertEquals(RootTab.DIRECTORIES, RootTab.fromStored("DIR"))
        assertEquals(RootTab.MUSIC, RootTab.fromStored("MUSIC"))
        assertEquals(RootTab.MINE, RootTab.fromStored("MINE"))
    }

    @Test
    fun invalidStoredValuesFallbackSafely() {
        val kv = InMemoryNavKeyValueStore().apply {
            putString("last_root_tab", "UNKNOWN_ROOT")
            putString("last_music_sub_tab", "BAD_SUB")
            putString("last_video_sub_tab", "INVALID_VIDEO_TAB")
            putString("last_mine_sub_tab", "")
        }
        val snap = MainNavStateStore(kv).load()
        assertEquals(RootTab.VIDEO, snap.rootTab)
        assertEquals(MusicSubTab.LIBRARY, snap.musicSubTab)
        assertEquals(VideoHomeTab.DIRECTORY, snap.videoSubTab)
        assertEquals(MineSubTab.RECENT, snap.mineSubTab)
    }
}
