package com.maifeipin.webmusic.core.player

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import java.security.MessageDigest

/**
 * 可测试的键值存储抽象：生产环境由 SharedPreferences 实现，JVM 单元测试由内存实现。
 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

class SharedPreferencesKeyValueStore(
    context: Context,
    prefsName: String
) : KeyValueStore {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

/**
 * 持久化观看状态：仅持久化 IN_PROGRESS 与 COMPLETED；未记录即 UNWATCHED。
 * 注意：NEXT_UP 绝不持久化，由当前目录实时有序剧集列表动态推导。
 */
enum class PersistedWatchStatus {
    IN_PROGRESS,
    COMPLETED;

    companion object {
        fun fromStored(raw: String?): PersistedWatchStatus {
            return if (raw.equals("COMPLETED", ignoreCase = true)) COMPLETED else IN_PROGRESS
        }
    }
}

/**
 * 界面展示的完整四态观看状态（含动态推导的 NEXT_UP）。
 */
enum class DisplayWatchStatus {
    UNWATCHED,
    IN_PROGRESS,
    COMPLETED,
    NEXT_UP
}

data class VideoWatchRecord(
    val mediaId: Int,
    val title: String,
    val filePath: String?,
    val parentPath: String?,
    val scanSourceId: Int?,
    val artist: String?,
    val album: String?,
    val genre: String?,
    val coverArt: String?,
    val sizeBytes: Long?,
    val fileHash: String? = null,
    val contentVersion: String? = null,
    val positionMs: Long,
    val durationMs: Long,
    val status: PersistedWatchStatus,
    val watchedAtMs: Long,
    // 完整保留播放上下文（含递归目录、排序模式与升降序方向），从「继续观看」恢复时不中断跨季或倒序连播
    val contextSourceId: Int? = scanSourceId,
    val contextPath: String? = parentPath,
    val contextDisplayName: String? = null,
    val contextRecursive: Boolean = false,
    val contextSortMode: VideoSortMode = if (contextRecursive) VideoSortMode.PATH_EPISODE else VideoSortMode.EPISODE,
    val contextSortDescending: Boolean = false
) {
    val progressFraction: Float
        get() = when {
            status == PersistedWatchStatus.COMPLETED -> 1f
            durationMs > 0L -> (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }

    fun toMediaFileDto(): MediaFileDto = MediaFileDto(
        id = mediaId,
        filePath = filePath,
        title = title,
        artist = artist,
        album = album,
        genre = genre,
        year = null,
        duration = if (durationMs > 0L) (durationMs / 1000.0).toString() else null,
        sizeBytes = sizeBytes,
        fileHash = fileHash,
        contentVersion = contentVersion,
        totalSeconds = if (durationMs > 0L) durationMs / 1000.0 else null,
        mediaType = "video",
        coverArt = coverArt,
        scanSourceId = scanSourceId,
        parentPath = parentPath
    )

    fun toPlaybackContext(): VideoPlaybackContext {
        val srcId = contextSourceId ?: scanSourceId
        val dirPath = when {
            contextPath != null && (contextPath.isNotBlank() || srcId != null) -> contextPath
            parentPath != null && (parentPath.isNotBlank() || srcId != null) -> parentPath
            else -> VideoEpisodeSorter.parentDirectoryOf(filePath)
        }
        return VideoPlaybackContext(
            source = VideoPlaybackSource.CONTINUE_WATCHING,
            sourceId = srcId,
            directoryPath = dirPath?.let { DirectoryRef.normalizeDirPath(it) },
            directoryDisplayName = contextDisplayName?.takeIf { it.isNotBlank() }
                ?: dirPath?.takeIf { it.isNotBlank() }?.let { DirectoryRef.leafNameOf(it) },
            recursive = contextRecursive,
            sortMode = if (contextRecursive) VideoSortMode.PATH_EPISODE else contextSortMode,
            sortDescending = contextSortDescending
        )
    }

    /** 首页「继续观看」同剧集聚合键：同上下文目录只展示最近观看的一集。 */
    fun seriesGroupKey(): String {
        val ctxDir = contextPath?.let { DirectoryRef.normalizeDirPath(it) }.orEmpty()
        val ctxSrc = contextSourceId ?: scanSourceId ?: 0
        if (ctxDir.isNotBlank()) {
            return "ctx:$ctxSrc:${ctxDir.lowercase()}:rec=$contextRecursive"
        }
        val dir = parentPath?.let { DirectoryRef.normalizeDirPath(it) }
            ?: VideoEpisodeSorter.parentDirectoryOf(filePath).orEmpty()
        if (dir.isNotBlank()) {
            return "dir:$ctxSrc:${dir.lowercase()}"
        }
        return "item:$mediaId"
    }
}

/**
 * 动态推导的目录续播操作：基于当前目录真实有序列表与观看记录实时计算，永不产生过期 NEXT_UP。
 */
sealed class DirectoryResumeAction {
    data class ResumeInProgress(
        val episode: MediaFileDto,
        val positionMs: Long,
        val durationMs: Long
    ) : DirectoryResumeAction()

    data class ContinueNextUp(
        val nextEpisode: MediaFileDto,
        val previousEpisode: MediaFileDto
    ) : DirectoryResumeAction()

    data class PlayFromStart(
        val firstEpisode: MediaFileDto
    ) : DirectoryResumeAction()
}

/**
 * 视频观看进度与历史 Repository：
 * - 严格按 canonicalServerUrl + username 双重隔离，切换账号互不可见；
 * - 禁止将旧版无账号归属的 VideoProgressStore 数据自动迁移给首次登录账号；
 * - 解耦「断点续播」与「已看完」规则：不足 3 分钟的儿童动画/MV 完播也会准确记为 COMPLETED；
 * - 持久化完整播放上下文（含 recursive 与 sortMode），从继续观看恢复时不丢失跨季连播。
 */
class VideoWatchRepository(
    private val store: KeyValueStore,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val PREFS_NAME = "webmusic_video_watch_v2"
        const val MAX_RECORDS = 500
        const val MIN_RESUME_POSITION_MS = 10_000L
        const val SHORT_VIDEO_THRESHOLD_MS = 180_000L
        const val LONG_VIDEO_COMPLETION_MARGIN_MS = 20_000L
        const val SHORT_VIDEO_COMPLETION_RATIO = 0.90

        fun create(context: Context): VideoWatchRepository {
            return VideoWatchRepository(SharedPreferencesKeyValueStore(context, PREFS_NAME))
        }

        fun scopeKey(canonicalServerUrl: String, username: String?): String {
            val serverHash = sha256Prefix(canonicalServerUrl.trim().trimEnd('/').lowercase())
            val userKey = username?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "_guest_"
            val userHash = sha256Prefix(userKey)
            return "watch_${serverHash}_${userHash}"
        }

        internal fun sha256Prefix(raw: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            return md.digest(raw.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(16)
        }

        /**
         * 判断当前进度是否已达到「已看完」门槛（同时支持短视频与长视频）。
         */
        fun isConsideredCompleted(positionMs: Long, durationMs: Long): Boolean {
            if (durationMs <= 0L || positionMs <= 0L) return false
            return if (durationMs >= SHORT_VIDEO_THRESHOLD_MS) {
                positionMs >= (durationMs - LONG_VIDEO_COMPLETION_MARGIN_MS)
            } else {
                positionMs.toDouble() / durationMs.toDouble() >= SHORT_VIDEO_COMPLETION_RATIO
            }
        }

        /**
         * 判断是否值得保存非零续播断点。
         */
        fun shouldPersistResumePosition(positionMs: Long, durationMs: Long): Boolean {
            if (durationMs <= 0L) return false
            if (isConsideredCompleted(positionMs, durationMs)) return false
            return positionMs >= MIN_RESUME_POSITION_MS
        }

        /**
         * 动态推导目录续播主按钮与 NEXT_UP 目标集（永不持久化 NEXT_UP）。
         */
        fun resolveDirectoryAction(
            orderedEpisodes: List<MediaFileDto>,
            recordsById: Map<Int, VideoWatchRecord>
        ): DirectoryResumeAction? {
            if (orderedEpisodes.isEmpty()) return null
            val matched = orderedEpisodes.mapIndexedNotNull { idx, ep ->
                recordsById[ep.id]?.let { rec -> Triple(idx, ep, rec) }
            }
            if (matched.isEmpty()) {
                return DirectoryResumeAction.PlayFromStart(orderedEpisodes.first())
            }

            // 以最近观看的一集为核心锚点
            val latest = matched.maxBy { it.third.watchedAtMs }
            val (latestIdx, latestEp, latestRec) = latest
            return when (latestRec.status) {
                PersistedWatchStatus.IN_PROGRESS -> {
                    DirectoryResumeAction.ResumeInProgress(
                        episode = latestEp,
                        positionMs = latestRec.positionMs,
                        durationMs = latestRec.durationMs.takeIf { it > 0L } ?: latestEp.resolvedDurationMs()
                    )
                }
                PersistedWatchStatus.COMPLETED -> {
                    // 动态查找紧随其后的下一集（若已播完最后一集，则寻找第一集未看完或回到第一集）
                    val nextEp = orderedEpisodes.getOrNull(latestIdx + 1)
                    if (nextEp != null) {
                        DirectoryResumeAction.ContinueNextUp(nextEpisode = nextEp, previousEpisode = latestEp)
                    } else {
                        val firstUncompleted = orderedEpisodes.firstOrNull { ep ->
                            recordsById[ep.id]?.status != PersistedWatchStatus.COMPLETED
                        }
                        if (firstUncompleted != null) {
                            DirectoryResumeAction.ContinueNextUp(nextEpisode = firstUncompleted, previousEpisode = latestEp)
                        } else {
                            DirectoryResumeAction.PlayFromStart(orderedEpisodes.first())
                        }
                    }
                }
            }
        }

        /**
         * 计算某一集在目录中的动态四态展示状态。
         */
        fun resolveDisplayStatus(
            episodeId: Int,
            recordsById: Map<Int, VideoWatchRecord>,
            nextUpEpisodeId: Int?
        ): DisplayWatchStatus {
            val rec = recordsById[episodeId]
            return when {
                rec?.status == PersistedWatchStatus.COMPLETED -> DisplayWatchStatus.COMPLETED
                rec?.status == PersistedWatchStatus.IN_PROGRESS -> DisplayWatchStatus.IN_PROGRESS
                nextUpEpisodeId != null && episodeId == nextUpEpisodeId -> DisplayWatchStatus.NEXT_UP
                else -> DisplayWatchStatus.UNWATCHED
            }
        }
    }

    @Synchronized
    fun getAllRecords(canonicalServerUrl: String, username: String?): List<VideoWatchRecord> {
        val raw = store.getString(scopeKey(canonicalServerUrl, username)) ?: return emptyList()
        return parseRecords(raw).sortedByDescending { it.watchedAtMs }
    }

    @Synchronized
    fun getRecordsMap(canonicalServerUrl: String, username: String?): Map<Int, VideoWatchRecord> {
        return getAllRecords(canonicalServerUrl, username).associateBy { it.mediaId }
    }

    @Synchronized
    fun getRecord(canonicalServerUrl: String, username: String?, mediaId: Int): VideoWatchRecord? {
        if (mediaId <= 0) return null
        return getAllRecords(canonicalServerUrl, username).firstOrNull { it.mediaId == mediaId }
    }

    @Synchronized
    fun getSavedResumePositionMs(canonicalServerUrl: String, username: String?, mediaId: Int): Long {
        val rec = getRecord(canonicalServerUrl, username, mediaId) ?: return 0L
        if (rec.status != PersistedWatchStatus.IN_PROGRESS) return 0L
        return if (rec.positionMs >= MIN_RESUME_POSITION_MS) rec.positionMs else 0L
    }

    /**
     * 首页「继续观看」卡片数据：按剧集/目录聚合，同一剧集只保留最近观看的一条记录。
     */
    @Synchronized
    fun getContinueWatchingCards(
        canonicalServerUrl: String,
        username: String?,
        limit: Int = 15
    ): List<VideoWatchRecord> {
        val all = getAllRecords(canonicalServerUrl, username)
        val seenGroups = HashSet<String>()
        val result = ArrayList<VideoWatchRecord>()
        for (rec in all) {
            val group = rec.seriesGroupKey()
            if (seenGroups.add(group)) {
                result.add(rec)
                if (result.size >= limit) break
            }
        }
        return result
    }

    /**
     * 视频开播时记录最近观看（保留已有进度或上下文）。
     */
    @Synchronized
    fun recordPlaybackStarted(
        canonicalServerUrl: String,
        username: String?,
        song: MediaFileDto,
        playbackContext: VideoPlaybackContext,
        durationMs: Long = song.resolvedDurationMs()
    ) {
        if (song.id <= 0) return
        val existing = getRecord(canonicalServerUrl, username, song.id)
        val effectiveDuration = durationMs.takeIf { it > 0L }
            ?: existing?.durationMs?.takeIf { it > 0L }
            ?: song.resolvedDurationMs()
        val preservedPos = if (existing?.status == PersistedWatchStatus.IN_PROGRESS) existing.positionMs else 0L
        upsertRecord(
            canonicalServerUrl = canonicalServerUrl,
            username = username,
            record = buildRecord(
                song = song,
                playbackContext = playbackContext,
                positionMs = preservedPos,
                durationMs = effectiveDuration,
                status = PersistedWatchStatus.IN_PROGRESS
            )
        )
    }

    /**
     * 播放期间节流保存进度或离场保存：
     * - 达到完播阈值自动升为 COMPLETED；
     * - 未达完播但已超过 10s 则存精确进度；
     * - 不足 10s 时保留观看记录（positionMs = 0，状态 IN_PROGRESS），避免清除历史。
     */
    @Synchronized
    fun savePlaybackProgress(
        canonicalServerUrl: String,
        username: String?,
        song: MediaFileDto,
        playbackContext: VideoPlaybackContext,
        positionMs: Long,
        durationMs: Long
    ) {
        if (song.id <= 0 || durationMs <= 0L) return
        val clampedPos = positionMs.coerceIn(0L, durationMs)
        val isCompleted = isConsideredCompleted(clampedPos, durationMs)
        val status = if (isCompleted) PersistedWatchStatus.COMPLETED else PersistedWatchStatus.IN_PROGRESS
        val storedPos = when {
            isCompleted -> 0L
            shouldPersistResumePosition(clampedPos, durationMs) -> clampedPos
            else -> 0L
        }
        upsertRecord(
            canonicalServerUrl = canonicalServerUrl,
            username = username,
            record = buildRecord(
                song = song,
                playbackContext = playbackContext,
                positionMs = storedPos,
                durationMs = durationMs,
                status = status
            )
        )
    }

    @Synchronized
    fun markCompleted(
        canonicalServerUrl: String,
        username: String?,
        song: MediaFileDto,
        playbackContext: VideoPlaybackContext,
        durationMs: Long = song.resolvedDurationMs()
    ) {
        if (song.id <= 0) return
        val existing = getRecord(canonicalServerUrl, username, song.id)
        val effectiveDuration = durationMs.takeIf { it > 0L }
            ?: existing?.durationMs?.takeIf { it > 0L }
            ?: song.resolvedDurationMs()
        upsertRecord(
            canonicalServerUrl = canonicalServerUrl,
            username = username,
            record = buildRecord(
                song = song,
                playbackContext = playbackContext,
                positionMs = 0L,
                durationMs = effectiveDuration,
                status = PersistedWatchStatus.COMPLETED
            )
        )
    }

    @Synchronized
    fun removeRecord(canonicalServerUrl: String, username: String?, mediaId: Int) {
        if (mediaId <= 0) return
        val filtered = getAllRecords(canonicalServerUrl, username).filter { it.mediaId != mediaId }
        persistRecords(canonicalServerUrl, username, filtered)
    }

    /**
     * 统计指定目录（严格区分直属目录与递归子树，禁止纳入未知扫描源记录）下受影响的观看记录数。
     */
    @Synchronized
    fun countDirectoryProgress(
        canonicalServerUrl: String,
        username: String?,
        sourceId: Int?,
        dirPath: String,
        recursive: Boolean
    ): Int {
        val normTarget = DirectoryRef.normalizeDirPath(dirPath)
        return getAllRecords(canonicalServerUrl, username).count { rec ->
            matchesDirectoryScope(rec, sourceId, normTarget, recursive)
        }
    }

    /**
     * 清除指定目录（可选递归子树）下的所有观看进度与已看完标记：
     * - 指定 sourceId 时，严格只匹配 scanSourceId == sourceId，绝不清除 scanSourceId == null 的未知源记录；
     * - 目标路径为空（扫描源根目录）且 recursive == false 时，仅清除根目录直属文件，绝不误删子目录观看记录。
     */
    @Synchronized
    fun clearDirectoryProgress(
        canonicalServerUrl: String,
        username: String?,
        sourceId: Int?,
        dirPath: String,
        recursive: Boolean
    ): Int {
        val normTarget = DirectoryRef.normalizeDirPath(dirPath)
        val all = getAllRecords(canonicalServerUrl, username)
        val remaining = all.filterNot { rec ->
            matchesDirectoryScope(rec, sourceId, normTarget, recursive)
        }
        val removed = all.size - remaining.size
        if (removed > 0) {
            persistRecords(canonicalServerUrl, username, remaining)
        }
        return removed
    }

    private fun matchesDirectoryScope(
        rec: VideoWatchRecord,
        sourceId: Int?,
        normTarget: String,
        recursive: Boolean
    ): Boolean {
        if (sourceId != null) {
            // 禁止将未知扫描源（scanSourceId == null）纳入指定扫描源的清除范围
            if (rec.scanSourceId != sourceId) return false
        } else {
            // 未指定扫描源时，不允许清除带明确 sourceId 的记录，也不允许空路径全量清除
            if (rec.scanSourceId != null || normTarget.isEmpty()) return false
        }

        val recDir = if (rec.parentPath != null) {
            DirectoryRef.normalizeDirPath(rec.parentPath)
        } else {
            DirectoryRef.normalizeDirPath(VideoEpisodeSorter.parentDirectoryOf(rec.filePath))
        }
        return if (normTarget.isEmpty()) {
            // 根目录：非递归仅清除根目录直属文件，递归才清除整个扫描源子树
            if (recursive) true else recDir.isEmpty()
        } else if (recursive) {
            recDir.equals(normTarget, ignoreCase = true) ||
                recDir.startsWith("$normTarget/", ignoreCase = true)
        } else {
            recDir.equals(normTarget, ignoreCase = true)
        }
    }

    private fun buildRecord(
        song: MediaFileDto,
        playbackContext: VideoPlaybackContext,
        positionMs: Long,
        durationMs: Long,
        status: PersistedWatchStatus
    ): VideoWatchRecord {
        val normParent = if (song.parentPath != null) {
            DirectoryRef.normalizeDirPath(song.parentPath)
        } else {
            VideoEpisodeSorter.parentDirectoryOf(song.filePath)
        }
        val ctxDir = playbackContext.normalizedDirectoryPath ?: normParent
        val ctxSrc = playbackContext.sourceId ?: song.scanSourceId
        return VideoWatchRecord(
            mediaId = song.id,
            title = song.title ?: VideoEpisodeSorter.baseNameOf(song.filePath, "未知视频"),
            filePath = song.filePath,
            parentPath = normParent,
            scanSourceId = song.scanSourceId ?: ctxSrc,
            artist = song.artist,
            album = song.album,
            genre = song.genre,
            coverArt = song.coverArt,
            sizeBytes = song.sizeBytes,
            fileHash = song.fileHash,
            contentVersion = song.contentVersion,
            positionMs = positionMs.coerceAtLeast(0L),
            durationMs = durationMs.coerceAtLeast(0L),
            status = status,
            watchedAtMs = clock(),
            contextSourceId = ctxSrc,
            contextPath = ctxDir,
            contextDisplayName = playbackContext.directoryDisplayName,
            contextRecursive = playbackContext.recursive,
            contextSortMode = playbackContext.sortMode,
            contextSortDescending = playbackContext.sortDescending
        )
    }

    private fun upsertRecord(canonicalServerUrl: String, username: String?, record: VideoWatchRecord) {
        val existing = getAllRecords(canonicalServerUrl, username).filter { it.mediaId != record.mediaId }
        val updated = (listOf(record) + existing).take(MAX_RECORDS)
        persistRecords(canonicalServerUrl, username, updated)
    }

    private val gson = Gson()

    private fun persistRecords(canonicalServerUrl: String, username: String?, records: List<VideoWatchRecord>) {
        val arr = JsonArray()
        for (r in records) {
            arr.add(
                JsonObject().apply {
                    addProperty("mediaId", r.mediaId)
                    addProperty("title", r.title)
                    addProperty("filePath", r.filePath ?: "")
                    if (r.parentPath != null) {
                        addProperty("parentPath", r.parentPath)
                    }
                    addProperty("scanSourceId", r.scanSourceId ?: -1)
                    addProperty("artist", r.artist ?: "")
                    addProperty("album", r.album ?: "")
                    addProperty("genre", r.genre ?: "")
                    addProperty("coverArt", r.coverArt ?: "")
                    addProperty("sizeBytes", r.sizeBytes ?: -1L)
                    if (!r.fileHash.isNullOrBlank()) {
                        addProperty("fileHash", r.fileHash)
                    }
                    if (!r.contentVersion.isNullOrBlank()) {
                        addProperty("contentVersion", r.contentVersion)
                    }
                    addProperty("positionMs", r.positionMs)
                    addProperty("durationMs", r.durationMs)
                    addProperty("status", r.status.name)
                    addProperty("watchedAtMs", r.watchedAtMs)
                    addProperty("contextSourceId", r.contextSourceId ?: -1)
                    if (r.contextPath != null) {
                        addProperty("contextPath", r.contextPath)
                    }
                    addProperty("contextDisplayName", r.contextDisplayName ?: "")
                    addProperty("contextRecursive", r.contextRecursive)
                    addProperty("contextSortMode", r.contextSortMode.name)
                    addProperty("contextSortDescending", r.contextSortDescending)
                }
            )
        }
        store.putString(scopeKey(canonicalServerUrl, username), gson.toJson(arr))
    }

    private fun parseRecords(raw: String): List<VideoWatchRecord> {
        return runCatching {
            val arr = gson.fromJson(raw, JsonArray::class.java) ?: return emptyList()
            buildList {
                for (el in arr) {
                    val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val id = obj.intOrDefault("mediaId", -1)
                    if (id <= 0) continue
                    val srcId = obj.intOrDefault("scanSourceId", -1).takeIf { it > 0 }
                    val ctxSrcId = obj.intOrDefault("contextSourceId", -1).takeIf { it > 0 } ?: srcId
                    val recursive = obj.boolOrDefault("contextRecursive", false)
                    add(
                        VideoWatchRecord(
                            mediaId = id,
                            title = obj.strOrDefault("title", "未知视频"),
                            filePath = obj.strOrDefault("filePath", "").ifEmpty { null },
                            parentPath = obj.nullableStrOrNull("parentPath"),
                            scanSourceId = srcId,
                            artist = obj.strOrDefault("artist", "").ifEmpty { null },
                            album = obj.strOrDefault("album", "").ifEmpty { null },
                            genre = obj.strOrDefault("genre", "").ifEmpty { null },
                            coverArt = obj.strOrDefault("coverArt", "").ifEmpty { null },
                            sizeBytes = obj.longOrDefault("sizeBytes", -1L).takeIf { it > 0L },
                            fileHash = obj.nullableStrOrNull("fileHash")?.ifEmpty { null },
                            contentVersion = obj.nullableStrOrNull("contentVersion")?.ifEmpty { null },
                            positionMs = obj.longOrDefault("positionMs", 0L).coerceAtLeast(0L),
                            durationMs = obj.longOrDefault("durationMs", 0L).coerceAtLeast(0L),
                            status = PersistedWatchStatus.fromStored(obj.strOrDefault("status", "")),
                            watchedAtMs = obj.longOrDefault("watchedAtMs", 0L),
                            contextSourceId = ctxSrcId,
                            contextPath = obj.nullableStrOrNull("contextPath"),
                            contextDisplayName = obj.strOrDefault("contextDisplayName", "").ifEmpty { null },
                            contextRecursive = recursive,
                            contextSortMode = VideoSortMode.fromStored(obj.strOrDefault("contextSortMode", "").ifEmpty { null }),
                            contextSortDescending = obj.boolOrDefault("contextSortDescending", false)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}

internal fun JsonObject.strOrDefault(key: String, default: String): String =
    get(key)?.takeIf { !it.isJsonNull }?.asString ?: default

internal fun JsonObject.nullableStrOrNull(key: String): String? =
    get(key)?.takeIf { !it.isJsonNull }?.asString

internal fun JsonObject.intOrDefault(key: String, default: Int): Int =
    get(key)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asInt }.getOrNull() } ?: default

internal fun JsonObject.longOrDefault(key: String, default: Long): Long =
    get(key)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asLong }.getOrNull() } ?: default

internal fun JsonObject.boolOrDefault(key: String, default: Boolean): Boolean =
    get(key)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asBoolean }.getOrNull() } ?: default
