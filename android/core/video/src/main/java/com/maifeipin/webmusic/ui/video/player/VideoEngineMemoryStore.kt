package com.maifeipin.webmusic.ui.video.player

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.maifeipin.webmusic.core.network.MediaFileDto

/**
 * 持久化记住的单文件上次成功播放策略（细化到 EXO_DEFAULT / VLC_AUTO / VLC_SOFTWARE）。
 * 通过 versionFingerprint（contentVersion / fileHash / sizeBytes / localFilePath）与 deviceFingerprint 联合校验，
 * 文件版本变化或跨设备备份还原时自动失效。
 */
data class RememberedEngineRecord(
    val engineName: String,
    val routeName: String? = null,
    val versionFingerprint: String,
    val deviceFingerprint: String,
    val reason: String,
    val updatedAtMs: Long
) {
    fun engineTypeOrNull(): VideoEngineType? =
        routeOrNull()?.engine ?: runCatching { VideoEngineType.valueOf(engineName) }.getOrNull()

    fun routeOrNull(): SuccessfulPlaybackRoute? {
        val rawRoute = routeName
        if (!rawRoute.isNullOrBlank()) {
            runCatching { SuccessfulPlaybackRoute.valueOf(rawRoute) }.getOrNull()?.let { return it }
        }
        return when (runCatching { VideoEngineType.valueOf(engineName) }.getOrNull()) {
            VideoEngineType.EXO -> SuccessfulPlaybackRoute.EXO_DEFAULT
            VideoEngineType.LIBVLC -> SuccessfulPlaybackRoute.VLC_AUTO
            null -> null
        }
    }
}

interface KeyValueStorage {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

class SharedPrefsKeyValueStorage(
    private val prefs: SharedPreferences
) : KeyValueStorage {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

class VideoEngineMemoryStore(
    private val storage: KeyValueStorage,
    private val maxEntries: Int = MAX_ENTRIES,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val gson = Gson()
    private val mapType = object : TypeToken<LinkedHashMap<String, RememberedEngineRecord>>() {}.type
    private val lock = Any()

    fun getRemembered(
        canonicalServerUrl: String,
        mediaId: Int,
        versionFingerprint: String,
        deviceFingerprint: String
    ): RememberedEngineRecord? = synchronized(lock) {
        val key = buildEntryKey(canonicalServerUrl, mediaId)
        val map = loadMapLocked()
        val record = map[key] ?: return null
        if (record.versionFingerprint != versionFingerprint || record.deviceFingerprint != deviceFingerprint) {
            map.remove(key)
            saveMapLocked(map)
            return null
        }
        if (record.routeOrNull() == null) {
            map.remove(key)
            saveMapLocked(map)
            return null
        }
        return record
    }

    fun recordSuccess(
        canonicalServerUrl: String,
        mediaId: Int,
        versionFingerprint: String,
        deviceFingerprint: String,
        route: SuccessfulPlaybackRoute,
        reason: String
    ) = synchronized(lock) {
        val key = buildEntryKey(canonicalServerUrl, mediaId)
        val map = loadMapLocked()
        map.remove(key)
        map[key] = RememberedEngineRecord(
            engineName = route.engine.name,
            routeName = route.name,
            versionFingerprint = versionFingerprint,
            deviceFingerprint = deviceFingerprint,
            reason = reason,
            updatedAtMs = clockMs()
        )
        while (map.size > maxEntries) {
            val oldestKey = map.entries.minByOrNull { it.value.updatedAtMs }?.key ?: break
            map.remove(oldestKey)
        }
        saveMapLocked(map)
    }

    fun recordSuccess(
        canonicalServerUrl: String,
        mediaId: Int,
        versionFingerprint: String,
        deviceFingerprint: String,
        engine: VideoEngineType,
        reason: String
    ) = recordSuccess(
        canonicalServerUrl = canonicalServerUrl,
        mediaId = mediaId,
        versionFingerprint = versionFingerprint,
        deviceFingerprint = deviceFingerprint,
        route = SuccessfulPlaybackRoute.fromEngineAndDecode(engine, preferSoftwareVideoDecode = false),
        reason = reason
    )

    fun clearForMedia(canonicalServerUrl: String, mediaId: Int) = synchronized(lock) {
        val key = buildEntryKey(canonicalServerUrl, mediaId)
        val map = loadMapLocked()
        if (map.remove(key) != null) {
            saveMapLocked(map)
        }
    }

    fun clearAll() = synchronized(lock) {
        storage.remove(PREF_KEY_RECORDS)
    }

    private fun loadMapLocked(): LinkedHashMap<String, RememberedEngineRecord> {
        val raw = storage.getString(PREF_KEY_RECORDS) ?: return LinkedHashMap()
        return runCatching {
            gson.fromJson<LinkedHashMap<String, RememberedEngineRecord>>(raw, mapType) ?: LinkedHashMap()
        }.getOrElse { LinkedHashMap() }
    }

    private fun saveMapLocked(map: LinkedHashMap<String, RememberedEngineRecord>) {
        storage.putString(PREF_KEY_RECORDS, gson.toJson(map))
    }

    companion object {
        private const val PREF_FILE = "webmusic_video_engine_memory"
        private const val PREF_KEY_RECORDS = "engine_memory_v3"
        private const val MAX_ENTRIES = 500

        @Volatile
        private var instance: VideoEngineMemoryStore? = null

        fun getInstance(context: Context): VideoEngineMemoryStore {
            return instance ?: synchronized(this) {
                instance ?: VideoEngineMemoryStore(
                    SharedPrefsKeyValueStorage(
                        context.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
                    )
                ).also { instance = it }
            }
        }

        fun buildEntryKey(canonicalServerUrl: String, mediaId: Int): String =
            "${canonicalServerUrl.trim().trimEnd('/').lowercase()}|$mediaId"

        /**
         * 生成文件版本指纹：只要 NAS 源文件经过重封装、替换或内容版本更新，旧内核记忆即刻自动失效。
         */
        fun buildVersionFingerprint(song: MediaFileDto, localFilePath: String? = null): String {
            val cv = song.contentVersion?.trim().orEmpty()
            val hash = song.fileHash?.trim().orEmpty()
            val size = song.sizeBytes?.toString().orEmpty()
            val pathPart = localFilePath?.trim().orEmpty().ifEmpty { song.filePath?.trim().orEmpty() }
            return "cv=$cv|h=$hash|sz=$size|p=${pathPart.hashCode()}"
        }
    }
}
