package com.maifeipin.webmusic.core.player

import android.content.Context
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.storage.LocalSongDatabase
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本地长视频断点续播、最近观看历史与自定义视频 Tag 存储（纯本地 SharedPreferences，零后端依赖）：
 * - 仅记录总时长 >= 3 分钟、且播放位置在 [15s, duration - 20s] 区间内的长视频（短音乐 MV 不打扰）；
 * - 键绑定规范服务器身份哈希（serverUrl），切换内网/公网开关共享同一份续播进度与最近历史；
 * - 播放结束或拖到片尾 20s 内自动清除记录，下次重看从头起播。
 */
object VideoProgressStore {

    private const val PREFS_NAME = "webmusic_video_progress"
    private const val RECENT_PREFS_NAME = "webmusic_video_recent"
    private const val TAGS_PREFS_NAME = "webmusic_video_custom_tags"
    private const val MAX_ENTRIES = 200
    private const val MAX_RECENT_VIDEOS = 30
    const val MIN_VIDEO_DURATION_MS = 180_000L
    const val MIN_RESUME_POSITION_MS = 15_000L
    const val END_COMPLETION_MARGIN_MS = 20_000L

    data class RecentVideoEntry(
        val id: Int,
        val title: String,
        val filePath: String?,
        val artist: String?,
        val album: String?,
        val genre: String?,
        val sizeBytes: Long?,
        val watchedAtMs: Long
    ) {
        fun toMediaFileDto(): MediaFileDto = MediaFileDto(
            id = id,
            filePath = filePath,
            title = title,
            artist = artist,
            album = album,
            genre = genre,
            year = null,
            duration = null,
            sizeBytes = sizeBytes,
            fileHash = null,
            mediaType = "video"
        )
    }

    fun parseTags(genre: String?): List<String> {
        if (genre.isNullOrBlank()) return emptyList()
        return genre.split(',', '，', ';', '；')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("Unknown", ignoreCase = true) }
            .distinct()
    }

    fun joinTags(tags: List<String>): String {
        return tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(", ")
    }

    fun shouldPersistProgress(positionMs: Long, durationMs: Long): Boolean {
        if (durationMs < MIN_VIDEO_DURATION_MS) return false
        if (positionMs < MIN_RESUME_POSITION_MS) return false
        if (positionMs >= durationMs - END_COMPLETION_MARGIN_MS) return false
        return true
    }

    fun formatPosition(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L) / 1000L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) {
            "%d:%02d:%02d".format(h, m, s)
        } else {
            "%02d:%02d".format(m, s)
        }
    }

    private fun keyFor(canonicalServerUrl: String, mediaId: Int): String {
        val serverHash = LocalSongDatabase.computeServerHash(canonicalServerUrl.trimEnd('/')).take(16)
        return "${serverHash}_$mediaId"
    }

    fun getSavedPositionMs(context: Context, canonicalServerUrl: String, mediaId: Int): Long {
        if (mediaId <= 0) return 0L
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(keyFor(canonicalServerUrl, mediaId), null) ?: return 0L
        val pos = raw.substringBefore(':').toLongOrNull() ?: return 0L
        return if (pos >= MIN_RESUME_POSITION_MS) pos else 0L
    }

    fun saveOrClearProgress(
        context: Context,
        canonicalServerUrl: String,
        mediaId: Int,
        positionMs: Long,
        durationMs: Long
    ) {
        if (mediaId <= 0) return
        if (durationMs <= 0L) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = keyFor(canonicalServerUrl, mediaId)

        // 短视频不记录；长视频播到片尾 20s 内或回到片头 15s 内则清除旧断点
        if (!shouldPersistProgress(positionMs, durationMs)) {
            if (prefs.contains(key)) {
                prefs.edit().remove(key).apply()
            }
            return
        }

        val now = System.currentTimeMillis()
        val all = prefs.all
        val editor = prefs.edit()
        editor.putString(key, "$positionMs:$now")

        if (all.size >= MAX_ENTRIES && !all.containsKey(key)) {
            val oldestKey = all.entries
                .mapNotNull { (k, v) ->
                    val ts = (v as? String)?.substringAfter(':', "")?.toLongOrNull() ?: 0L
                    k to ts
                }
                .minByOrNull { it.second }
                ?.first
            if (oldestKey != null) {
                editor.remove(oldestKey)
            }
        }
        editor.apply()
    }

    fun clearProgress(context: Context, canonicalServerUrl: String, mediaId: Int) {
        if (mediaId <= 0) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = keyFor(canonicalServerUrl, mediaId)
        if (prefs.contains(key)) {
            prefs.edit().remove(key).apply()
        }
    }

    private fun serverScopeKey(canonicalServerUrl: String): String {
        return LocalSongDatabase.computeServerHash(canonicalServerUrl.trimEnd('/')).take(16)
    }

    fun recordRecentVideo(context: Context, canonicalServerUrl: String, song: MediaFileDto) {
        if (song.id <= 0) return
        val prefs = context.getSharedPreferences(RECENT_PREFS_NAME, Context.MODE_PRIVATE)
        val scopeKey = "recent_${serverScopeKey(canonicalServerUrl)}"
        val existing = getRecentVideos(context, canonicalServerUrl).filter { it.id != song.id }
        val updated = listOf(
            RecentVideoEntry(
                id = song.id,
                title = song.title ?: VideoEpisodeSorter.baseNameOf(song.filePath, "未知视频"),
                filePath = song.filePath,
                artist = song.artist,
                album = song.album,
                genre = song.genre,
                sizeBytes = song.sizeBytes,
                watchedAtMs = System.currentTimeMillis()
            )
        ) + existing.take(MAX_RECENT_VIDEOS - 1)

        val arr = JSONArray()
        for (item in updated) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("title", item.title)
                    put("filePath", item.filePath ?: "")
                    put("artist", item.artist ?: "")
                    put("album", item.album ?: "")
                    put("genre", item.genre ?: "")
                    put("sizeBytes", item.sizeBytes ?: -1L)
                    put("watchedAtMs", item.watchedAtMs)
                }
            )
        }
        prefs.edit().putString(scopeKey, arr.toString()).apply()
    }

    fun getRecentVideos(context: Context, canonicalServerUrl: String): List<RecentVideoEntry> {
        val prefs = context.getSharedPreferences(RECENT_PREFS_NAME, Context.MODE_PRIVATE)
        val scopeKey = "recent_${serverScopeKey(canonicalServerUrl)}"
        val raw = prefs.getString(scopeKey, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optInt("id", -1)
                    if (id <= 0) continue
                    val sz = obj.optLong("sizeBytes", -1L).takeIf { it > 0L }
                    add(
                        RecentVideoEntry(
                            id = id,
                            title = obj.optString("title", "未知视频"),
                            filePath = obj.optString("filePath", "").ifEmpty { null },
                            artist = obj.optString("artist", "").ifEmpty { null },
                            album = obj.optString("album", "").ifEmpty { null },
                            genre = obj.optString("genre", "").ifEmpty { null },
                            sizeBytes = sz,
                            watchedAtMs = obj.optLong("watchedAtMs", 0L)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun getCustomVideoTags(context: Context, canonicalServerUrl: String): List<String> {
        val prefs = context.getSharedPreferences(TAGS_PREFS_NAME, Context.MODE_PRIVATE)
        val scopeKey = "tags_${serverScopeKey(canonicalServerUrl)}"
        val raw = prefs.getString(scopeKey, null) ?: return emptyList()
        return parseTags(raw)
    }

    fun rememberCustomVideoTags(
        context: Context,
        canonicalServerUrl: String,
        tags: List<String>,
        builtInCategories: Set<String>
    ): List<String> {
        val existing = getCustomVideoTags(context, canonicalServerUrl)
        val merged = (existing + tags)
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in builtInCategories }
            .distinct()
            .take(40)
        val prefs = context.getSharedPreferences(TAGS_PREFS_NAME, Context.MODE_PRIVATE)
        val scopeKey = "tags_${serverScopeKey(canonicalServerUrl)}"
        prefs.edit().putString(scopeKey, joinTags(merged)).apply()
        return merged
    }
}
