package com.maifeipin.webmusic.core.player

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.maifeipin.webmusic.ui.directory.DirectoryRef

data class PinnedVideoDirectory(
    val sourceId: Int?,
    val path: String,
    val defaultName: String,
    val customName: String? = null,
    val sourceName: String? = null,
    val lastScrollIndex: Int = 0,
    val pinnedAtMs: Long = 0L,
    val mediaFilter: String = "all"
) {
    val displayName: String
        get() = customName?.trim()?.takeIf { it.isNotEmpty() } ?: defaultName

    val stableKey: String
        get() = "${sourceId ?: 0}:${DirectoryRef.normalizeDirPath(path).lowercase()}"

    fun toDirectoryRef(): DirectoryRef = DirectoryRef(
        sourceId = sourceId,
        path = DirectoryRef.normalizeDirPath(path),
        displayName = displayName,
        parentPath = DirectoryRef.normalizeDirPath(path).substringBeforeLast('/', "").ifEmpty { null },
        sourceName = sourceName
    )
}

/**
 * 收藏 / 固定常用视频目录 Repository（SharedPreferences 封装，按 serverHash + userHash 双重隔离）。
 */
class VideoPinnedDirectoryRepository(
    private val store: KeyValueStore,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val PREFS_NAME = "webmusic_video_pinned_dirs_v1"

        fun create(context: Context): VideoPinnedDirectoryRepository {
            return VideoPinnedDirectoryRepository(SharedPreferencesKeyValueStore(context, PREFS_NAME))
        }

        fun scopeKey(canonicalServerUrl: String, username: String?): String {
            val serverHash = VideoWatchRepository.sha256Prefix(canonicalServerUrl.trim().trimEnd('/').lowercase())
            val userKey = username?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "_guest_"
            val userHash = VideoWatchRepository.sha256Prefix(userKey)
            return "pinned_${serverHash}_${userHash}"
        }
    }

    @Synchronized
    fun getAll(canonicalServerUrl: String, username: String?): List<PinnedVideoDirectory> {
        val raw = store.getString(scopeKey(canonicalServerUrl, username)) ?: return emptyList()
        return parse(raw)
    }

    @Synchronized
    fun isPinned(canonicalServerUrl: String, username: String?, ref: DirectoryRef): Boolean {
        val key = ref.stableKey
        return getAll(canonicalServerUrl, username).any { it.stableKey == key }
    }

    @Synchronized
    fun pin(
        canonicalServerUrl: String,
        username: String?,
        ref: DirectoryRef,
        mediaFilter: String = "all"
    ): List<PinnedVideoDirectory> {
        val current = getAll(canonicalServerUrl, username).toMutableList()
        val key = ref.stableKey
        if (current.none { it.stableKey == key }) {
            current.add(
                PinnedVideoDirectory(
                    sourceId = ref.sourceId,
                    path = ref.normalizedPath,
                    defaultName = ref.displayName.ifBlank { DirectoryRef.leafNameOf(ref.path) },
                    sourceName = ref.sourceName,
                    pinnedAtMs = clock(),
                    mediaFilter = mediaFilter.ifBlank { "all" }
                )
            )
            persist(canonicalServerUrl, username, current)
        }
        return current
    }

    @Synchronized
    fun unpin(canonicalServerUrl: String, username: String?, stableKey: String): List<PinnedVideoDirectory> {
        val updated = getAll(canonicalServerUrl, username).filterNot { it.stableKey == stableKey }
        persist(canonicalServerUrl, username, updated)
        return updated
    }

    @Synchronized
    fun rename(
        canonicalServerUrl: String,
        username: String?,
        stableKey: String,
        newCustomName: String?
    ): List<PinnedVideoDirectory> {
        val cleaned = newCustomName?.trim()?.ifEmpty { null }
        val updated = getAll(canonicalServerUrl, username).map { item ->
            if (item.stableKey == stableKey) item.copy(customName = cleaned) else item
        }
        persist(canonicalServerUrl, username, updated)
        return updated
    }

    @Synchronized
    fun move(canonicalServerUrl: String, username: String?, stableKey: String, delta: Int): List<PinnedVideoDirectory> {
        val list = getAll(canonicalServerUrl, username).toMutableList()
        val idx = list.indexOfFirst { it.stableKey == stableKey }
        if (idx < 0) return list
        val target = (idx + delta).coerceIn(0, list.lastIndex)
        if (target == idx) return list
        val item = list.removeAt(idx)
        list.add(target, item)
        persist(canonicalServerUrl, username, list)
        return list
    }

    @Synchronized
    fun saveLastScrollIndex(canonicalServerUrl: String, username: String?, ref: DirectoryRef, index: Int) {
        val list = getAll(canonicalServerUrl, username)
        val key = ref.stableKey
        if (list.none { it.stableKey == key }) return
        val updated = list.map { if (it.stableKey == key) it.copy(lastScrollIndex = index.coerceAtLeast(0)) else it }
        persist(canonicalServerUrl, username, updated)
    }

    private val gson = Gson()

    private fun persist(canonicalServerUrl: String, username: String?, items: List<PinnedVideoDirectory>) {
        val arr = JsonArray()
        for (item in items) {
            arr.add(
                JsonObject().apply {
                    addProperty("sourceId", item.sourceId ?: -1)
                    addProperty("path", item.path)
                    addProperty("defaultName", item.defaultName)
                    addProperty("customName", item.customName ?: "")
                    addProperty("sourceName", item.sourceName ?: "")
                    addProperty("lastScrollIndex", item.lastScrollIndex)
                    addProperty("pinnedAtMs", item.pinnedAtMs)
                    addProperty("mediaFilter", item.mediaFilter)
                }
            )
        }
        store.putString(scopeKey(canonicalServerUrl, username), gson.toJson(arr))
    }

    private fun parse(raw: String): List<PinnedVideoDirectory> {
        return runCatching {
            val arr = gson.fromJson(raw, JsonArray::class.java) ?: return emptyList()
            buildList {
                for (el in arr) {
                    val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val defaultName = obj.strOrDefault("defaultName", "")
                    val path = obj.strOrDefault("path", "")
                    if (defaultName.isBlank() && path.isBlank()) continue
                    add(
                        PinnedVideoDirectory(
                            sourceId = obj.intOrDefault("sourceId", -1).takeIf { it > 0 },
                            path = path,
                            defaultName = defaultName.ifBlank { DirectoryRef.leafNameOf(path) },
                            customName = obj.strOrDefault("customName", "").ifEmpty { null },
                            sourceName = obj.strOrDefault("sourceName", "").ifEmpty { null },
                            lastScrollIndex = obj.intOrDefault("lastScrollIndex", 0).coerceAtLeast(0),
                            pinnedAtMs = obj.longOrDefault("pinnedAtMs", 0L),
                            mediaFilter = obj.strOrDefault("mediaFilter", "all").ifBlank { "all" }
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}
