package com.maifeipin.webmusic.core.player

import android.content.Context
import com.maifeipin.webmusic.core.storage.LocalSongDatabase

/**
 * 本地长视频断点续播存储（LRU 封顶 200 条，纯本地 SharedPreferences，零后端依赖）：
 * - 仅记录总时长 >= 3 分钟、且播放位置在 [15s, duration - 20s] 区间内的长视频（短音乐 MV 不打扰）；
 * - 键绑定规范服务器身份哈希（serverUrl），切换内网/公网开关共享同一份续播进度；
 * - 播放结束或拖到片尾 20s 内自动清除记录，下次重看从头起播。
 */
object VideoProgressStore {

    private const val PREFS_NAME = "webmusic_video_progress"
    private const val MAX_ENTRIES = 200
    const val MIN_VIDEO_DURATION_MS = 180_000L
    const val MIN_RESUME_POSITION_MS = 15_000L
    const val END_COMPLETION_MARGIN_MS = 20_000L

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
}
