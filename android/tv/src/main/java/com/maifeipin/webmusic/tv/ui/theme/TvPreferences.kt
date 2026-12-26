package com.maifeipin.webmusic.tv.ui.theme

import android.content.Context

/**
 * TV 端三档字号设置（独立持久化，退出登录或切账号不重置）。
 */
enum class TvFontScale(
    val storageKey: String,
    val label: String,
    val subtitle: String,
    val multiplier: Float
) {
    STANDARD("standard", "标准", "适合 2–3 米常规客厅距离", 1.00f),
    LARGE("large", "大号", "适合 3–4 米远距观影与大屏阅读", 1.15f),
    EXTRA_LARGE("extra_large", "超大", "适合长辈与儿童远距识别（目录自动 2 列大卡）", 1.30f);

    companion object {
        fun fromKey(key: String?): TvFontScale =
            values().firstOrNull { it.storageKey == key } ?: STANDARD
    }
}

/**
 * TV 视频目录视图偏好（网格 / 大字列表），独立持久化记忆。
 */
enum class TvVideoViewMode(val storageKey: String, val label: String) {
    GRID("grid", "大卡片网格"),
    LIST("list", "大字紧凑列表");

    companion object {
        fun fromKey(key: String?): TvVideoViewMode =
            values().firstOrNull { it.storageKey == key } ?: GRID
    }
}

/**
 * TV 端独立偏好设置存储（不与 TokenManager 共享 Preferences，避免退出登录清除字号/视图偏好）。
 */
class TvPreferences private constructor(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var fontScale: TvFontScale
        get() = TvFontScale.fromKey(prefs.getString(KEY_FONT_SCALE, TvFontScale.STANDARD.storageKey))
        set(value) = prefs.edit().putString(KEY_FONT_SCALE, value.storageKey).apply()

    var videoViewMode: TvVideoViewMode
        get() = TvVideoViewMode.fromKey(prefs.getString(KEY_VIDEO_VIEW_MODE, TvVideoViewMode.GRID.storageKey))
        set(value) = prefs.edit().putString(KEY_VIDEO_VIEW_MODE, value.storageKey).apply()

    fun getRecentSearches(): List<String> {
        val raw = prefs.getString(KEY_RECENT_SEARCHES, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_RECENT_SEARCHES)
    }

    fun recordRecentSearch(query: String): List<String> {
        val clean = query.trim().replace('\n', ' ')
        if (clean.isEmpty()) return getRecentSearches()
        val updated = (listOf(clean) + getRecentSearches().filterNot { it.equals(clean, ignoreCase = true) })
            .take(MAX_RECENT_SEARCHES)
        prefs.edit().putString(KEY_RECENT_SEARCHES, updated.joinToString("\n")).apply()
        return updated
    }

    fun clearRecentSearches() {
        prefs.edit().remove(KEY_RECENT_SEARCHES).apply()
    }

    companion object {
        private const val PREFS_NAME = "webmusic_tv_prefs"
        private const val KEY_FONT_SCALE = "tv_font_scale"
        private const val KEY_VIDEO_VIEW_MODE = "tv_video_view_mode"
        private const val KEY_RECENT_SEARCHES = "tv_recent_searches"
        private const val MAX_RECENT_SEARCHES = 10

        @Volatile
        private var instance: TvPreferences? = null

        fun getInstance(context: Context): TvPreferences {
            return instance ?: synchronized(this) {
                instance ?: TvPreferences(context).also { instance = it }
            }
        }
    }
}
