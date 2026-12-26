package com.maifeipin.webmusic.core.directory

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.maifeipin.webmusic.core.player.KeyValueStore
import com.maifeipin.webmusic.core.player.SharedPreferencesKeyValueStore
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import com.maifeipin.webmusic.ui.discover.DiscoverLocation
import com.maifeipin.webmusic.ui.discover.DiscoverSortMode
import com.maifeipin.webmusic.ui.discover.PinnedDiscoverDirectory

data class PersistedDiscoverState(
    val lastSourceId: Int? = null,
    val lastSourceName: String? = null,
    val lastPath: String = "",
    val sortMode: DiscoverSortMode = DiscoverSortMode.MODIFIED_DESC
) {
    fun toLocation(): DiscoverLocation = DiscoverLocation(
        sourceId = lastSourceId,
        sourceName = lastSourceName,
        path = lastPath
    )
}

/**
 * 「发现」模块独立状态与收藏持久化（严格按 serverUrl + username + scope 隔离，
 * 与媒体库「目录」状态完全分离，切换账号/服务器绝不泄漏）。
 */
class DiscoverStateStore(
    private val store: KeyValueStore
) {
    companion object {
        const val PREFS_NAME = "webmusic_discover_state_v1"
        const val SCOPE_TV_DISCOVER = "tv_discover"
        const val SCOPE_MOBILE_DISCOVER = "mobile_discover"
        const val MAX_PINNED_DIRS = 20

        fun create(context: Context): DiscoverStateStore =
            DiscoverStateStore(SharedPreferencesKeyValueStore(context, PREFS_NAME))

        fun stateKey(canonicalServerUrl: String, username: String?, scopeId: String): String {
            val sHash = VideoWatchRepository.sha256Prefix(canonicalServerUrl.trim().trimEnd('/').lowercase())
            val uHash = VideoWatchRepository.sha256Prefix(username?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "_guest_")
            return "discover_state_${sHash}_${uHash}_${scopeId.trim().lowercase()}"
        }

        fun pinnedKey(canonicalServerUrl: String, username: String?): String {
            val sHash = VideoWatchRepository.sha256Prefix(canonicalServerUrl.trim().trimEnd('/').lowercase())
            val uHash = VideoWatchRepository.sha256Prefix(username?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "_guest_")
            return "discover_pinned_${sHash}_${uHash}"
        }
    }

    private val gson = Gson()

    @Synchronized
    fun loadState(canonicalServerUrl: String, username: String?, scopeId: String): PersistedDiscoverState {
        val raw = store.getString(stateKey(canonicalServerUrl, username, scopeId))
            ?: return PersistedDiscoverState()
        return runCatching {
            val obj = JsonParser.parseString(raw).asJsonObject
            val sid = obj.get("lastSourceId")?.takeIf { !it.isJsonNull }?.asInt
            val sName = obj.get("lastSourceName")?.takeIf { !it.isJsonNull }?.asString
            val path = obj.get("lastPath")?.takeIf { !it.isJsonNull }?.asString ?: ""
            val sort = DiscoverSortMode.fromStorageKey(obj.get("sortMode")?.takeIf { !it.isJsonNull }?.asString)
            PersistedDiscoverState(sid, sName, path, sort)
        }.getOrDefault(PersistedDiscoverState())
    }

    @Synchronized
    fun saveState(
        canonicalServerUrl: String,
        username: String?,
        scopeId: String,
        state: PersistedDiscoverState
    ) {
        val obj = JsonObject().apply {
            state.lastSourceId?.let { addProperty("lastSourceId", it) }
            state.lastSourceName?.let { addProperty("lastSourceName", it) }
            addProperty("lastPath", state.lastPath)
            addProperty("sortMode", state.sortMode.storageKey)
        }
        store.putString(stateKey(canonicalServerUrl, username, scopeId), gson.toJson(obj))
    }

    @Synchronized
    fun loadPinned(canonicalServerUrl: String, username: String?): List<PinnedDiscoverDirectory> {
        val raw = store.getString(pinnedKey(canonicalServerUrl, username)) ?: return emptyList()
        return runCatching {
            val arr = JsonParser.parseString(raw).asJsonArray
            arr.mapNotNull { el ->
                if (!el.isJsonObject) return@mapNotNull null
                val o = el.asJsonObject
                val sid = o.get("sourceId")?.asInt ?: return@mapNotNull null
                val sName = o.get("sourceName")?.asString ?: ""
                val path = o.get("path")?.asString ?: ""
                val disp = o.get("displayName")?.asString ?: sName
                PinnedDiscoverDirectory(sid, sName, path, disp)
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun savePinned(canonicalServerUrl: String, username: String?, dirs: List<PinnedDiscoverDirectory>) {
        val arr = JsonArray()
        dirs.distinctBy { it.stableKey }.take(MAX_PINNED_DIRS).forEach { d ->
            arr.add(JsonObject().apply {
                addProperty("sourceId", d.sourceId)
                addProperty("sourceName", d.sourceName)
                addProperty("path", d.normalizedPath)
                addProperty("displayName", d.displayName)
            })
        }
        store.putString(pinnedKey(canonicalServerUrl, username), gson.toJson(arr))
    }
}
