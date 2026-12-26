package com.maifeipin.webmusic.core.directory

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.maifeipin.webmusic.core.player.KeyValueStore
import com.maifeipin.webmusic.core.player.SharedPreferencesKeyValueStore
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import com.maifeipin.webmusic.ui.directory.DirectoryContentViewMode
import com.maifeipin.webmusic.ui.directory.DirectoryMediaFilter
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.directory.DirectorySortField

/**
 * 持久化目录浏览器状态快照：
 * 严格按 (serverUrl, username, scopeId) 三重隔离，确保：
 * - 切换账号或服务器不继承旧目录状态；
 * - 手机端音乐目录 (mobile_music) 与视频目录 (mobile_video) 互相独立记忆各自路径、筛选、排序与滚动位置；
 * - TV 端记住上次目录、展开节点集合、全宽/双栏状态与焦点媒体 ID。
 */
data class PersistedDirectoryBrowserState(
    val selectedSourceId: Int? = null,
    val selectedPath: String? = null,
    val selectedDisplayName: String? = null,
    val selectedSourceName: String? = null,
    val expandedNodeKeys: List<String> = emptyList(),
    val mediaFilter: DirectoryMediaFilter = DirectoryMediaFilter.ALL,
    val recursive: Boolean = false,
    val sortField: DirectorySortField = DirectorySortField.EPISODE_NATURAL,
    val sortDescending: Boolean = false,
    val viewMode: DirectoryContentViewMode = DirectoryContentViewMode.GRID,
    val treeCollapsed: Boolean = false,
    val lastFocusedMediaId: Int? = null,
    val lastTreeNodeKey: String? = null
) {
    fun toSelectedDirectoryRef(): DirectoryRef? {
        val sid = selectedSourceId ?: return null
        val normPath = DirectoryRef.normalizeDirPath(selectedPath)
        val srcName = selectedSourceName?.takeIf { it.isNotBlank() }
        val disp = selectedDisplayName?.takeIf { it.isNotBlank() }
            ?: if (normPath.isEmpty()) srcName ?: "扫描源 #$sid" else DirectoryRef.leafNameOf(normPath)
        return DirectoryRef(
            sourceId = sid,
            path = normPath,
            displayName = disp,
            parentPath = normPath.substringBeforeLast('/', "").ifEmpty { null },
            sourceName = srcName
        )
    }
}

class DirectoryBrowserStateStore(
    private val store: KeyValueStore
) {
    companion object {
        const val PREFS_NAME = "webmusic_dir_browser_state_v1"
        const val MAX_EXPANDED_KEYS = 40

        const val SCOPE_TV_MAIN = "tv_main"
        const val SCOPE_MOBILE_VIDEO = "mobile_video"
        const val SCOPE_MOBILE_MUSIC = "mobile_music"

        fun create(context: Context): DirectoryBrowserStateStore =
            DirectoryBrowserStateStore(SharedPreferencesKeyValueStore(context, PREFS_NAME))

        fun storageKey(canonicalServerUrl: String, username: String?, scopeId: String): String {
            val serverHash = VideoWatchRepository.sha256Prefix(canonicalServerUrl.trim().trimEnd('/').lowercase())
            val userKey = username?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "_guest_"
            val userHash = VideoWatchRepository.sha256Prefix(userKey)
            val safeScope = scopeId.trim().lowercase().ifEmpty { "default" }
            return "dir_state_${serverHash}_${userHash}_${safeScope}"
        }
    }

    private val gson = Gson()

    @Synchronized
    fun load(
        canonicalServerUrl: String,
        username: String?,
        scopeId: String,
        defaultFilter: DirectoryMediaFilter = DirectoryMediaFilter.ALL,
        defaultViewMode: DirectoryContentViewMode = DirectoryContentViewMode.GRID
    ): PersistedDirectoryBrowserState {
        val raw = store.getString(storageKey(canonicalServerUrl, username, scopeId))
            ?: return PersistedDirectoryBrowserState(
                mediaFilter = defaultFilter,
                sortField = DirectorySortField.defaultFor(defaultFilter),
                viewMode = defaultViewMode
            )
        return parse(raw, defaultFilter, defaultViewMode)
    }

    @Synchronized
    fun save(
        canonicalServerUrl: String,
        username: String?,
        scopeId: String,
        state: PersistedDirectoryBrowserState
    ) {
        val obj = JsonObject().apply {
            state.selectedSourceId?.let { addProperty("selectedSourceId", it) }
            state.selectedPath?.let { addProperty("selectedPath", DirectoryRef.normalizeDirPath(it)) }
            state.selectedDisplayName?.let { addProperty("selectedDisplayName", it) }
            state.selectedSourceName?.let { addProperty("selectedSourceName", it) }
            val arr = JsonArray()
            state.expandedNodeKeys.distinct().takeLast(MAX_EXPANDED_KEYS).forEach { arr.add(it) }
            add("expandedNodeKeys", arr)
            addProperty("mediaFilter", state.mediaFilter.apiValue)
            addProperty("recursive", state.recursive)
            addProperty("sortField", state.sortField.storageKey)
            addProperty("sortDescending", state.sortDescending)
            addProperty("viewMode", state.viewMode.storageKey)
            addProperty("treeCollapsed", state.treeCollapsed)
            state.lastFocusedMediaId?.let { addProperty("lastFocusedMediaId", it) }
            state.lastTreeNodeKey?.let { addProperty("lastTreeNodeKey", it) }
        }
        store.putString(storageKey(canonicalServerUrl, username, scopeId), gson.toJson(obj))
    }

    @Synchronized
    fun clear(canonicalServerUrl: String, username: String?, scopeId: String) {
        store.remove(storageKey(canonicalServerUrl, username, scopeId))
    }

    private fun parse(
        raw: String,
        defaultFilter: DirectoryMediaFilter,
        defaultViewMode: DirectoryContentViewMode
    ): PersistedDirectoryBrowserState {
        return runCatching {
            val obj = gson.fromJson(raw, JsonObject::class.java) ?: return PersistedDirectoryBrowserState(
                mediaFilter = defaultFilter,
                sortField = DirectorySortField.defaultFor(defaultFilter),
                viewMode = defaultViewMode
            )
            val filter = DirectoryMediaFilter.fromKey(obj.optStr("mediaFilter") ?: defaultFilter.apiValue)
            val expanded = buildList {
                val arr = obj.getAsJsonArray("expandedNodeKeys")
                if (arr != null) {
                    for (el in arr) {
                        if (el.isJsonPrimitive) {
                            val v = el.asString.trim()
                            if (v.isNotEmpty()) add(v)
                        }
                    }
                }
            }.distinct().takeLast(MAX_EXPANDED_KEYS)

            PersistedDirectoryBrowserState(
                selectedSourceId = obj.optInt("selectedSourceId")?.takeIf { it > 0 },
                selectedPath = obj.optStr("selectedPath"),
                selectedDisplayName = obj.optStr("selectedDisplayName"),
                selectedSourceName = obj.optStr("selectedSourceName"),
                expandedNodeKeys = expanded,
                mediaFilter = filter,
                recursive = obj.optBool("recursive", false),
                sortField = DirectorySortField.fromKey(obj.optStr("sortField") ?: DirectorySortField.defaultFor(filter).storageKey),
                sortDescending = obj.optBool("sortDescending", false),
                viewMode = DirectoryContentViewMode.fromKey(obj.optStr("viewMode") ?: defaultViewMode.storageKey),
                treeCollapsed = obj.optBool("treeCollapsed", false),
                lastFocusedMediaId = obj.optInt("lastFocusedMediaId")?.takeIf { it > 0 },
                lastTreeNodeKey = obj.optStr("lastTreeNodeKey")
            )
        }.getOrDefault(
            PersistedDirectoryBrowserState(
                mediaFilter = defaultFilter,
                sortField = DirectorySortField.defaultFor(defaultFilter),
                viewMode = defaultViewMode
            )
        )
    }

    private fun JsonObject.optStr(key: String): String? {
        val el = get(key) ?: return null
        return if (el.isJsonNull) null else el.asString
    }

    private fun JsonObject.optInt(key: String): Int? {
        val el = get(key) ?: return null
        return if (el.isJsonNull) null else runCatching { el.asInt }.getOrNull()
    }

    private fun JsonObject.optBool(key: String, default: Boolean): Boolean {
        val el = get(key) ?: return default
        return if (el.isJsonNull) default else runCatching { el.asBoolean }.getOrDefault(default)
    }
}
