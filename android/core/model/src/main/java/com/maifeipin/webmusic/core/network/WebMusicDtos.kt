package com.maifeipin.webmusic.core.network

data class LoginRequest(val username: String, val password: String)
data class LoginResponse(
    val token: String,
    val username: String? = null,
    val expiresAtEpochSec: Long? = null
)

data class AuthConfigResponse(
    val oidcEnabled: Boolean = false,
    val legacyPasswordLoginEnabled: Boolean = true
)

data class AndroidOidcStartRequest(
    val codeChallenge: String
)

data class AndroidOidcStartResponse(
    val authorizationUrl: String,
    val state: String,
    val expiresInSeconds: Int = 300
)

data class AndroidOidcExchangeRequest(
    val code: String,
    val state: String,
    val codeVerifier: String
)

data class AndroidOidcExchangeResponse(
    val token: String,
    val username: String? = null,
    val role: String? = null,
    val expiresAt: String? = null,
    val expiresAtEpochSec: Long? = null
)

data class DeviceAuthStartRequest(
    val deviceName: String
)

data class DeviceAuthStartResponse(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val verificationUrlComplete: String,
    val expiresInSeconds: Int = 300,
    val intervalSeconds: Int = 3,
    val expiresAtEpochSec: Long? = null
)

data class DeviceAuthPollRequest(
    val deviceCode: String
)

data class DeviceAuthPollResponse(
    val status: String,
    val token: String? = null,
    val username: String? = null,
    val role: String? = null,
    val expiresAt: String? = null,
    val expiresAtEpochSec: Long? = null,
    val remainingSeconds: Int = 0,
    val intervalSeconds: Int = 3,
    val message: String? = null
)

data class StreamTicketResponse(
    val ticket: String,
    val expiresAt: String? = null,
    val expiresAtEpochSec: Long? = null
)

data class UpdateMediaRequest(
    val genre: String? = null
)

data class MediaFileDto(
    val id: Int,
    val filePath: String?,
    val title: String?,
    val artist: String?,
    val album: String?,
    val genre: String?,
    val year: Int?,
    val duration: String?,
    val sizeBytes: Long?,
    val fileHash: String?,
    val contentVersion: String? = null,
    /** 服务端以秒（含小数）返回的曲目时长，网易云歌词匹配按它就近排序 */
    val totalSeconds: Double? = null,
    val mediaType: String? = null,
    val coverArt: String? = null,
    val container: String? = null,
    val audioCodec: String? = null,
    val bitrateKbps: Int? = null,
    val sampleRateHz: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null,
    val scanSourceId: Int? = null,
    val parentPath: String? = null,
    val videoCodec: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val coverVersion: String? = null,
    val ratings: List<com.maifeipin.webmusic.ui.directory.MediaRating>? = null
) {
    fun isVideo(): Boolean {
        if (mediaType.equals("video", ignoreCase = true) || mediaType.equals("mv", ignoreCase = true)) return true
        val path = filePath?.lowercase() ?: ""
        return path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") ||
               path.endsWith(".avi") || path.endsWith(".mov") || path.endsWith(".flv") ||
               path.endsWith(".ts") || path.endsWith(".m4v")
    }

    /** 基于真实视频分辨率元数据的短标签，不从文件名猜测。 */
    fun resolutionBadge(): String? {
        val h = height ?: return null
        if (h <= 0) return null
        return when {
            h >= 2100 || (width ?: 0) >= 3800 -> "4K"
            h >= 1050 -> "1080p"
            h >= 700 -> "720p"
            else -> "${h}p"
        }
    }

    /** 解析可用时长（毫秒）：优先 totalSeconds，其次解析 duration 字符串（秒数或 HH:MM:SS）。 */
    fun resolvedDurationMs(): Long {
        totalSeconds?.takeIf { it > 0.0 }?.let { return (it * 1000.0).toLong() }
        val raw = duration?.trim().orEmpty()
        if (raw.isEmpty()) return 0L
        raw.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { return (it * 1000.0).toLong() }
        val parts = raw.split(':').mapNotNull { it.substringBefore('.').toLongOrNull() }
        return when (parts.size) {
            3 -> ((parts[0] * 3600L) + (parts[1] * 60L) + parts[2]) * 1000L
            2 -> ((parts[0] * 60L) + parts[1]) * 1000L
            else -> 0L
        }
    }

    /** 提取小写文件扩展名（不含点），优先取 filePath，其次 container。 */
    fun extensionLower(): String {
        val fromPath = filePath?.substringAfterLast('.', "")?.lowercase()?.takeIf { it.length in 2..6 }
        if (!fromPath.isNullOrBlank()) return fromPath
        return container?.trim()?.trimStart('.')?.lowercase() ?: ""
    }

    /** 是否为无损音频（按编码或扩展名判断）。 */
    fun isLosslessQuality(): Boolean {
        val ext = extensionLower()
        if (ext in setOf("flac", "wav", "ape", "dsf", "dff", "aiff", "aif")) return true
        val codec = audioCodec?.lowercase() ?: return false
        return codec.contains("flac") || codec.contains("alac") || codec.contains("pcm") ||
               codec.contains("ape") || codec.contains("dsd") || codec.contains("aiff")
    }

    /** 列表行使用的极简音质短标签，例如 Hi-Res / FLAC / MP3 320k / AAC。 */
    fun shortQualityBadge(): String? {
        if (isVideo()) return null
        val ext = extensionLower()
        val codecLower = audioCodec?.lowercase() ?: ""
        val isHiRes = (sampleRateHz != null && sampleRateHz > 48000) || (bitDepth != null && bitDepth > 16)
        if (isHiRes && isLosslessQuality()) return "Hi-Res"

        val shortCodec = when {
            codecLower.contains("flac") || ext == "flac" -> "FLAC"
            codecLower.contains("alac") -> "ALAC"
            codecLower.contains("aiff") || ext in setOf("aiff", "aif") -> "AIFF"
            codecLower.contains("pcm") || ext == "wav" -> "WAV"
            codecLower.contains("ape") || ext == "ape" -> "APE"
            codecLower.contains("dsd") || ext in setOf("dsf", "dff") -> "DSD"
            codecLower.contains("opus") || ext == "opus" -> "OPUS"
            codecLower.contains("vorbis") || ext == "ogg" -> "OGG"
            codecLower.contains("aac") || ext in setOf("m4a", "aac") -> "AAC"
            codecLower.contains("mp3") || codecLower.contains("mpeg") || ext == "mp3" -> "MP3"
            ext.isNotEmpty() -> ext.uppercase()
            codecLower.isNotBlank() -> codecLower.uppercase().take(6)
            else -> return null
        }

        if (!isLosslessQuality() && bitrateKbps != null && bitrateKbps > 0) {
            return "$shortCodec ${bitrateKbps}k"
        }
        return shortCodec
    }

    /** 详情弹窗使用的完整音频技术参数摘要。 */
    fun formatDetailedQuality(): String? {
        val parts = mutableListOf<String>()
        val ext = extensionLower()
        val codecText = audioCodec?.takeIf { it.isNotBlank() } ?: ext.takeIf { it.isNotEmpty() }?.uppercase()
        if (codecText != null) parts.add(codecText)
        sampleRateHz?.takeIf { it > 0 }?.let { hz ->
            val khz = hz / 1000.0
            val formatted = if (khz % 1.0 == 0.0) "${khz.toInt()} kHz" else "%.1f kHz".format(khz)
            parts.add(formatted)
        }
        bitDepth?.takeIf { it > 0 }?.let { parts.add("$it bit") }
        channels?.takeIf { it > 0 }?.let { parts.add("${it}ch") }
        bitrateKbps?.takeIf { it > 0 }?.let { parts.add("$it kbps") }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}

data class PagedResult<T>(
    val total: Int,
    val page: Int,
    val pageSize: Int,
    val files: List<T>,
    val locatedIndex: Int? = null
)

data class DirectoryNodeDto(
    val type: String = "Folder",
    val id: Int = 0,
    val sourceId: Int? = null,
    val name: String = "",
    val path: String = "",
    val dbPath: String? = null,
    val parentPath: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val genre: String? = null,
    val duration: Double? = null,
    val sizeBytes: Long? = null,
    val fileHash: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val videoCodec: String? = null,
    val count: Int = 0,
    val hasSubfolders: Boolean = true,
    val subfolderCount: Int = 0,
    val directFileCount: Int = 0,
    val videoCount: Int = 0,
    val audioCount: Int = 0,
    val directVideoCount: Int = 0,
    val directAudioCount: Int = 0,
    val coverArt: String? = null,
    val coverVersion: String? = null,
    val coverType: String? = null,
    val mediaType: String? = null
) {
    fun isFolder(): Boolean = type.equals("Folder", ignoreCase = true)
}

data class DirectoryPlaylistResponse(
    val total: Int = 0,
    val sourceId: Int? = null,
    val path: String? = null,
    val recursive: Boolean = false,
    val sortBy: String? = null,
    val items: List<MediaFileDto> = emptyList()
)

data class UserMediaItem(
    val id: Int,
    val scanSourceId: Int? = null,
    val parentPath: String? = null,
    val title: String?,
    val artist: String?,
    val album: String?,
    val genre: String? = null,
    val duration: Any? = null,
    val totalSeconds: Double? = null,
    val filePath: String? = null,
    val coverArt: String? = null,
    val mediaType: String? = null,
    val sizeBytes: Long? = null,
    val container: String? = null,
    val audioCodec: String? = null,
    val bitrateKbps: Int? = null,
    val sampleRateHz: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null
) {
    fun toMediaFileDto(): MediaFileDto {
        val seconds = totalSeconds ?: when (val raw = duration) {
            is Number -> raw.toDouble()
            is String -> raw.toDoubleOrNull()
            else -> null
        }
        return MediaFileDto(
            id = id,
            filePath = filePath,
            scanSourceId = scanSourceId,
            parentPath = parentPath,
            title = title,
            artist = artist,
            album = album,
            genre = genre,
            year = null,
            duration = duration?.toString(),
            sizeBytes = sizeBytes,
            fileHash = null,
            contentVersion = null,
            totalSeconds = seconds,
            mediaType = mediaType,
            coverArt = coverArt,
            container = container,
            audioCodec = audioCodec,
            bitrateKbps = bitrateKbps,
            sampleRateHz = sampleRateHz,
            bitDepth = bitDepth,
            channels = channels
        )
    }
}

data class ToggleFavoriteResponse(val isFavorite: Boolean)

data class FavoriteItem(
    val mediaFileId: Int,
    val createdAt: String?,
    val mediaFile: UserMediaItem?
)

data class PagedFavoriteResult(
    val total: Int,
    val page: Int,
    val pageSize: Int,
    val items: List<FavoriteItem>
)

data class HistoryItem(
    val mediaFileId: Int,
    val playedAt: String?,
    val mediaFile: UserMediaItem?
)

data class PagedHistoryResult(
    val total: Int,
    val page: Int,
    val pageSize: Int,
    val items: List<HistoryItem>
)

data class PlaylistSummaryDto(
    val id: Int,
    val name: String,
    val coverArt: String?,
    val createdAt: String?,
    val type: String?,
    val shareToken: String?,
    val count: Int
)

data class CreatePlaylistRequest(val name: String, val coverArt: String? = null)

data class PlaylistSongItem(
    val id: Int,
    val song: UserMediaItem?,
    val addedAt: String?
)

data class PlaylistDetailDto(
    val id: Int,
    val name: String,
    val coverArt: String?,
    val createdAt: String?,
    val songs: List<PlaylistSongItem>
)

/** 服务端已安装的插件（如网易云音乐代理），用于代理搜索与歌词拉取 */
data class PluginDto(
    val id: Int,
    val name: String? = null,
    val baseUrl: String? = null,
    val isEnabled: Boolean = false
)

/** 歌词的直写请求体（后端 /api/lyrics/{id}/save 契约） */
data class SaveLyricsBody(
    val content: String,
    val source: String? = null,
    val version: String? = null
)

data class UpdateMediaCoverBody(
    val coverArt: String
)

data class AiStatusDto(val available: Boolean = false)

// ==================== 阶段 3.2A：实时「发现」NAS 文件系统 DTO ====================

data class DiscoverFileItemDto(
    val name: String = "",
    val type: String = "", // "Source" | "Directory" | "File"
    val path: String = "",
    val sourceId: Int = 0,
    val sizeBytes: Long? = null,
    val lastModifiedUtc: String? = null,
    val mediaType: String = "other", // "folder" | "video" | "audio" | "other"
    val mediaId: Int? = null,
    val isPendingMetadata: Boolean = false,
    val durationSeconds: Double? = null,
    val isZeroSize: Boolean = false
) {
    fun isSource(): Boolean = type.equals("Source", ignoreCase = true)
    fun isDirectory(): Boolean = type.equals("Directory", ignoreCase = true) || isSource() || mediaType.equals("folder", ignoreCase = true)
    fun isVideoFile(): Boolean = !isDirectory() && mediaType.equals("video", ignoreCase = true)
    fun isAudioFile(): Boolean = !isDirectory() && mediaType.equals("audio", ignoreCase = true)
    fun isPlayableMedia(): Boolean = isVideoFile() || isAudioFile()
    fun isIndexed(): Boolean = (mediaId ?: 0) > 0
}

data class PreparePlayRequest(
    val sourceId: Int,
    val path: String,
    val sizeBytes: Long? = null
)

data class PreparePlayResponse(
    val media: MediaFileDto? = null,
    val wasNewlyRegistered: Boolean = false,
    val isPendingMetadata: Boolean = false
)

data class SyncDirectoryRequest(
    val sourceId: Int,
    val path: String = "",
    val maxFiles: Int? = null,
    val offset: Int = 0,
    val batchSize: Int = 200
)

data class SyncDirectoryResponse(
    val registeredCount: Int = 0,
    val alreadyIndexedCount: Int = 0,
    val skippedCount: Int = 0,
    val totalMediaCount: Int = 0,
    val processedCount: Int = 0,
    val offset: Int = 0,
    val nextOffset: Int = 0,
    val hasMore: Boolean = false,
    val backfillQueuedCount: Int = 0
)

data class BackfillPriorityRequest(
    val mediaFileId: Int,
    val playedSeconds: Double
)

data class CreateFileShareRequest(
    val sourceId: Int,
    val path: String,
    val expiresInHours: Int = 24
)

data class CreateFileShareResponse(
    val shareToken: String = "",
    val expiresAt: Long = 0L,
    val shortCode: String? = null,
    val sharePath: String? = null,
    val streamPath: String? = null,
    val downloadPath: String? = null
)


