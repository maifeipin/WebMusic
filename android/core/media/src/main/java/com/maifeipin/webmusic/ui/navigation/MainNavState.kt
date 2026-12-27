package com.maifeipin.webmusic.ui.navigation

import android.content.Context
import com.maifeipin.webmusic.core.player.KeyValueStore
import com.maifeipin.webmusic.core.player.SharedPreferencesKeyValueStore
import com.maifeipin.webmusic.ui.video.VideoHomeTab

/**
 * 一级底部导航入口（阶段 3.3E-Mobile：四栏主导航 影视 / 音乐 / 目录 / 我的）
 */
enum class RootTab(val label: String) {
    VIDEO("影视"),
    MUSIC("音乐"),
    DIRECTORIES("目录"),
    MINE("我的");

    companion object {
        fun fromStored(raw: String?): RootTab = when (raw?.trim()?.uppercase()) {
            "VIDEO", "MOVIES" -> VIDEO
            "MUSIC" -> MUSIC
            "DIRECTORIES", "DIRECTORY", "DIR" -> DIRECTORIES
            "MINE" -> MINE
            else -> VIDEO
        }
    }
}

/**
 * 「音乐」二级入口：曲库 / 目录 / 离线
 */
enum class MusicSubTab(val label: String) {
    LIBRARY("曲库"),
    DIRECTORY("目录"),
    OFFLINE("离线");

    companion object {
        fun fromStored(raw: String?): MusicSubTab =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: LIBRARY
    }
}

/**
 * 「我的」二级入口：最近播放 / 我的收藏 / 自建歌单
 */
enum class MineSubTab(val label: String) {
    RECENT("最近播放"),
    FAVORITES("收藏"),
    PLAYLISTS("歌单");

    companion object {
        fun fromStored(raw: String?): MineSubTab =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: RECENT
    }
}

data class MainNavSnapshot(
    val rootTab: RootTab = RootTab.VIDEO,
    val musicSubTab: MusicSubTab = MusicSubTab.LIBRARY,
    val videoSubTab: VideoHomeTab = VideoHomeTab.DIRECTORY,
    val mineSubTab: MineSubTab = MineSubTab.RECENT
)

/**
 * 持久化记忆上次访问的一级与二级导航页签（音乐 / 视频 / 我的全覆盖，使用 KeyValueStore 封装，支持纯 JVM 单测）。
 */
class MainNavStateStore(private val store: KeyValueStore) {
    companion object {
        const val PREFS_NAME = "webmusic_nav_state_v1"
        private const val KEY_ROOT = "last_root_tab"
        private const val KEY_MUSIC_SUB = "last_music_sub_tab"
        private const val KEY_VIDEO_SUB = "last_video_sub_tab"
        private const val KEY_MINE_SUB = "last_mine_sub_tab"

        fun create(context: Context): MainNavStateStore =
            MainNavStateStore(SharedPreferencesKeyValueStore(context, PREFS_NAME))

        fun parseVideoSubTab(raw: String?): VideoHomeTab =
            VideoHomeTab.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: VideoHomeTab.DIRECTORY
    }

    fun load(): MainNavSnapshot = MainNavSnapshot(
        rootTab = RootTab.fromStored(store.getString(KEY_ROOT)),
        musicSubTab = MusicSubTab.fromStored(store.getString(KEY_MUSIC_SUB)),
        videoSubTab = parseVideoSubTab(store.getString(KEY_VIDEO_SUB)),
        mineSubTab = MineSubTab.fromStored(store.getString(KEY_MINE_SUB))
    )

    fun saveRoot(tab: RootTab) {
        store.putString(KEY_ROOT, tab.name)
    }

    fun saveMusicSub(tab: MusicSubTab) {
        store.putString(KEY_MUSIC_SUB, tab.name)
    }

    fun saveVideoSub(tab: VideoHomeTab) {
        store.putString(KEY_VIDEO_SUB, tab.name)
    }

    fun saveMineSub(tab: MineSubTab) {
        store.putString(KEY_MINE_SUB, tab.name)
    }
}

