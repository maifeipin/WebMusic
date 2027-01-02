package com.maifeipin.webmusic.ui.discover

import com.maifeipin.webmusic.core.network.DiscoverFileItemDto
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class DiscoverSortMode(
    val storageKey: String,
    val label: String,
    val apiSortBy: String,
    val apiSortDirection: String
) {
    MODIFIED_DESC("modified_desc", "最新修改 ↓", "modified", "desc"),
    EPISODE_NATURAL("episode_asc", "集号自然序", "episode", "asc"),
    NAME_ASC("name_asc", "名称 A-Z", "name", "asc"),
    NAME_DESC("name_desc", "名称 Z-A", "name", "desc");

    fun next(): DiscoverSortMode = when (this) {
        MODIFIED_DESC -> EPISODE_NATURAL
        EPISODE_NATURAL -> NAME_ASC
        NAME_ASC -> NAME_DESC
        NAME_DESC -> MODIFIED_DESC
    }

    companion object {
        fun fromStorageKey(key: String?): DiscoverSortMode =
            values().firstOrNull { it.storageKey.equals(key, ignoreCase = true) } ?: MODIFIED_DESC
    }
}

data class DiscoverLocation(
    val sourceId: Int? = null,
    val sourceName: String? = null,
    val path: String = ""
) {
    val normalizedPath: String get() = DirectoryRef.normalizeDirPath(path)
    val isRootOverview: Boolean get() = sourceId == null || sourceId <= 0
    val stableKey: String get() = if (isRootOverview) "root" else "${sourceId}:${normalizedPath}"

    val displayName: String
        get() = when {
            isRootOverview -> "发现"
            normalizedPath.isEmpty() -> sourceName?.takeIf { it.isNotBlank() } ?: "扫描源 #$sourceId"
            else -> DirectoryRef.leafNameOf(normalizedPath)
        }

    fun parentLocation(): DiscoverLocation? {
        if (isRootOverview) return null
        val norm = normalizedPath
        if (norm.isEmpty()) return DiscoverLocation()
        val parentPath = norm.substringBeforeLast('/', "")
        return DiscoverLocation(sourceId = sourceId, sourceName = sourceName, path = parentPath)
    }

    fun breadcrumbs(): List<DiscoverLocation> {
        if (isRootOverview) return emptyList()
        val result = mutableListOf(DiscoverLocation(sourceId = sourceId, sourceName = sourceName, path = ""))
        val norm = normalizedPath
        if (norm.isEmpty()) return result
        val acc = StringBuilder()
        norm.split('/').filter { it.isNotBlank() }.forEach { seg ->
            if (acc.isNotEmpty()) acc.append('/')
            acc.append(seg)
            result.add(DiscoverLocation(sourceId = sourceId, sourceName = sourceName, path = acc.toString()))
        }
        return result
    }
}

data class PinnedDiscoverDirectory(
    val sourceId: Int,
    val sourceName: String,
    val path: String,
    val displayName: String
) {
    val normalizedPath: String get() = DirectoryRef.normalizeDirPath(path)
    val stableKey: String get() = "${sourceId}:${normalizedPath}"
}

/**
 * 延迟按需逐集登记目标：用于「发现」目录下存在大量未入库剧集时，
 * 只在播放当前集 / 临近切下一集 / 用户选集时按需登记单集，绝不一次性批量登记整季 50 集！
 */
data class DeferredDiscoverMediaTarget(
    val placeholderId: Int,
    val sourceId: Int,
    val browsePath: String,
    val sizeBytes: Long?,
    val displayName: String
)

data class DiscoverDeferredPlaylistPlan(
    val activeSong: MediaFileDto,
    val playlist: List<MediaFileDto>,
    val deferredTargetsById: Map<Int, DeferredDiscoverMediaTarget>
)

object DiscoverPlaylistPlanner {

    /**
     * 为「发现」目录下的视频构建按需逐集连播计划：
     * - 用户刚点击的那一集已通过 prepare-play 拿到正式正整数 mediaId；
     * - 同目录下已入库视频直接使用其正式 mediaId；
     * - 同目录下未入库视频仅分配确定性负 ID 占位项（不调用服务端登记），待切集/临近完播时按需登记！
     */
    fun buildDeferredVideoPlan(
        activeMedia: MediaFileDto,
        activeBrowsePath: String,
        directoryItems: List<DiscoverFileItemDto>
    ): DiscoverDeferredPlaylistPlan {
        val normActive = DirectoryRef.normalizeDirPath(activeBrowsePath)
        val videos = directoryItems.filter { it.isVideoFile() && !it.isZeroSize }
        if (videos.isEmpty()) {
            return DiscoverDeferredPlaylistPlan(
                activeSong = activeMedia,
                playlist = listOf(activeMedia),
                deferredTargetsById = emptyMap()
            )
        }

        val playlist = mutableListOf<MediaFileDto>()
        val deferred = LinkedHashMap<Int, DeferredDiscoverMediaTarget>()
        var placeholderSeq = -10_000
        var activeInserted = false

        for (item in videos) {
            val normItem = DirectoryRef.normalizeDirPath(item.path)
            if (normItem.equals(normActive, ignoreCase = true) || (item.mediaId != null && item.mediaId == activeMedia.id)) {
                playlist.add(activeMedia)
                activeInserted = true
                continue
            }

            val existingId = item.mediaId?.takeIf { it > 0 }
            if (existingId != null) {
                playlist.add(
                    MediaFileDto(
                        id = existingId,
                        filePath = item.path,
                        scanSourceId = item.sourceId,
                        parentPath = normItem.substringBeforeLast('/', ""),
                        title = item.name.substringBeforeLast('.').ifBlank { item.name },
                        artist = null,
                        album = null,
                        genre = null,
                        year = null,
                        duration = null,
                        sizeBytes = item.sizeBytes,
                        fileHash = null,
                        totalSeconds = item.durationSeconds,
                        mediaType = "video",
                        coverArt = null
                    )
                )
            } else {
                val negId = placeholderSeq--
                deferred[negId] = DeferredDiscoverMediaTarget(
                    placeholderId = negId,
                    sourceId = item.sourceId,
                    browsePath = item.path,
                    sizeBytes = item.sizeBytes,
                    displayName = item.name
                )
                playlist.add(
                    MediaFileDto(
                        id = negId,
                        filePath = item.path,
                        scanSourceId = item.sourceId,
                        parentPath = normItem.substringBeforeLast('/', ""),
                        title = item.name.substringBeforeLast('.').ifBlank { item.name },
                        artist = null,
                        album = null,
                        genre = null,
                        year = null,
                        duration = null,
                        sizeBytes = item.sizeBytes,
                        fileHash = null,
                        totalSeconds = item.durationSeconds,
                        mediaType = "video",
                        coverArt = null
                    )
                )
            }
        }

        if (!activeInserted) {
            playlist.add(0, activeMedia)
        }

        return DiscoverDeferredPlaylistPlan(
            activeSong = activeMedia,
            playlist = playlist,
            deferredTargetsById = deferred
        )
    }

    /**
     * 查找当前正在播放视频的下一集若为未入库占位项，供播放器临近片尾时提前按需预登记唯一 1 集。
     */
    fun findNextDeferredTarget(
        currentSongId: Int,
        playlist: List<MediaFileDto>,
        deferredTargetsById: Map<Int, DeferredDiscoverMediaTarget>
    ): DeferredDiscoverMediaTarget? {
        val idx = playlist.indexOfFirst { it.id == currentSongId }
        if (idx < 0 || idx + 1 >= playlist.size) return null
        val next = playlist[idx + 1]
        return if (next.id < 0) deferredTargetsById[next.id] else null
    }
}

/**
 * 手机端文件分享外链构造器（严格遵守安全规范）：
 * - 强制使用用户配置的公网服务器地址（tokenManager.serverUrl），严禁使用当前局域网直连 IP；
 * - 严禁硬编码业务域名；
 * - 所有 query 参数严格 UTF-8 URL 编码；
 * - 提供日志脱敏工具，绝不在日志中输出完整 shareToken。
 */
object DiscoverShareLinkBuilder {

    val EXPIRY_OPTIONS_HOURS = listOf(1, 24, 24 * 7)

    fun expiryLabel(hours: Int): String = when (hours) {
        1 -> "1 小时"
        24 -> "24 小时（默认）"
        168 -> "7 天"
        else -> "${hours} 小时"
    }

    private val safeShortCodeRegex = Regex("^[A-Za-z0-9_-]{6,32}$")
    private val ipv4LiteralRegex = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

    fun isPrivateLanHost(baseUrl: String): Boolean {
        val raw = baseUrl.trim()
        if (raw.isEmpty()) return true
        val uri = runCatching {
            val withScheme = if (raw.contains("://")) raw else "https://$raw"
            URI(withScheme)
        }.getOrNull() ?: return true

        val rawHost = uri.host?.trim()?.trim('[', ']')?.substringBefore('%')?.lowercase(Locale.ROOT)
        if (rawHost.isNullOrBlank()) return true

        if (rawHost == "localhost" ||
            rawHost.endsWith(".localhost") ||
            rawHost.endsWith(".local") ||
            rawHost.endsWith(".lan") ||
            rawHost.endsWith(".internal") ||
            rawHost.endsWith(".home.arpa")
        ) {
            return true
        }

        // Pure IPv4 literal check (no DNS lookup)
        val ipv4Match = ipv4LiteralRegex.matchEntire(rawHost)
        if (ipv4Match != null) {
            val octets = (1..4).map { ipv4Match.groupValues[it].toIntOrNull() ?: return true }
            if (octets.any { it !in 0..255 }) return true
            return isNonPublicIpv4(octets[0], octets[1], octets[2], octets[3])
        }

        // Numeric IPv6 literal check (InetAddress.getByName on numeric IPv6 performs zero DNS lookup)
        if (rawHost.contains(':')) {
            val addr = runCatching { InetAddress.getByName(rawHost) }.getOrNull() ?: return true
            return isNonPublicInetAddress(addr)
        }

        return false
    }

    private fun isNonPublicIpv4(a: Int, b: Int, c: Int, @Suppress("UNUSED_PARAMETER") d: Int): Boolean {
        if (a == 0) return true                             // 0.0.0.0/8 unspecified
        if (a == 10) return true                            // 10.0.0.0/8 RFC 1918
        if (a == 100 && b in 64..127) return true           // 100.64.0.0/10 CGNAT / Tailscale
        if (a == 127) return true                           // 127.0.0.0/8 loopback
        if (a == 169 && b == 254) return true               // 169.254.0.0/16 link-local
        if (a == 172 && b in 16..31) return true            // 172.16.0.0/12 RFC 1918
        if (a == 192 && b == 0 && c == 0) return true       // 192.0.0.0/24 IETF protocol assignments
        if (a == 192 && b == 0 && c == 2) return true       // 192.0.2.0/24 TEST-NET-1
        if (a == 192 && b == 168) return true               // 192.168.0.0/16 RFC 1918
        if (a == 198 && b in 18..19) return true            // 198.18.0.0/15 benchmarking
        if (a == 198 && b == 51 && c == 100) return true    // 198.51.100.0/24 TEST-NET-2
        if (a == 203 && b == 0 && c == 113) return true     // 203.0.113.0/24 TEST-NET-3
        if (a >= 224) return true                           // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved
        return false
    }

    private fun isNonPublicInetAddress(addr: InetAddress): Boolean {
        if (addr is Inet4Address) {
            val bytes = addr.address
            return isNonPublicIpv4(
                bytes[0].toInt() and 0xFF,
                bytes[1].toInt() and 0xFF,
                bytes[2].toInt() and 0xFF,
                bytes[3].toInt() and 0xFF
            )
        }
        if (addr is Inet6Address) {
            if (addr.isAnyLocalAddress ||
                addr.isLoopbackAddress ||
                addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress ||
                addr.isMulticastAddress
            ) {
                return true
            }
            val bytes = addr.address
            // Unique Local Address (ULA): fc00::/7
            if ((bytes[0].toInt() and 0xFE) == 0xFC) return true
            // Documentation prefix 2001:db8::/32
            if ((bytes[0].toInt() and 0xFF) == 0x20 &&
                (bytes[1].toInt() and 0xFF) == 0x01 &&
                (bytes[2].toInt() and 0xFF) == 0x0D &&
                (bytes[3].toInt() and 0xFF) == 0xB8
            ) {
                return true
            }
            // IPv4-mapped IPv6 ::ffff:a.b.c.d (RFC 4291)
            val isIpv4Mapped = (0..9).all { bytes[it].toInt() == 0 } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF
            if (isIpv4Mapped) {
                return isNonPublicIpv4(
                    bytes[12].toInt() and 0xFF,
                    bytes[13].toInt() and 0xFF,
                    bytes[14].toInt() and 0xFF,
                    bytes[15].toInt() and 0xFF
                )
            }
        }
        return false
    }

    fun validatePublicBaseUrl(configuredPublicServerUrl: String): Result<String> {
        val trimmed = configuredPublicServerUrl.trim().trimEnd('/')
        if (trimmed.isBlank()) {
            return Result.failure(IllegalStateException("未配置有效的公网服务器地址，无法生成外部分享链接"))
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: return Result.failure(IllegalStateException("公网服务器地址格式无效，请在设置中配置合法的公网 HTTPS 地址"))
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            return Result.failure(IllegalStateException("外部分享链接仅支持公网 HTTPS 地址，请在设置中配置 https:// 域名"))
        }
        if (uri.userInfo != null || uri.query != null || uri.fragment != null) {
            return Result.failure(IllegalStateException("公网服务器地址包含非法凭据或查询参数，请检查服务器设置"))
        }
        val host = uri.host
        if (host.isNullOrBlank()) {
            return Result.failure(IllegalStateException("公网服务器地址缺少有效主机名，请检查服务器设置"))
        }
        if (uri.port != -1 && uri.port !in 1..65535) {
            return Result.failure(IllegalStateException("公网服务器地址端口无效，请检查服务器设置"))
        }
        if (isPrivateLanHost(trimmed)) {
            return Result.failure(IllegalStateException("当前配置的服务器地址为内网/局域网地址，外部设备无法访问，请在设置中配置公网 HTTPS 地址"))
        }
        return Result.success(trimmed)
    }

    /**
     * 优先构造短链落地页地址（https://<public>/f/{shortCode}，支持微信/浏览器直接在线播放与下载）；
     * 若后端为旧版本未返回 shortCode/sharePath，则自动兼容回退为旧版下载外链。
     */
    fun buildPublicShareUrl(
        configuredPublicServerUrl: String,
        sourceId: Int,
        browsePath: String,
        response: com.maifeipin.webmusic.core.network.CreateFileShareResponse
    ): Result<String> {
        val base = validatePublicBaseUrl(configuredPublicServerUrl).getOrElse { return Result.failure(it) }
        val candidateCode = response.shortCode?.trim()
            ?.takeIf { safeShortCodeRegex.matches(it) }
            ?: response.sharePath?.trim()
                ?.takeIf { it.startsWith("/f/") }
                ?.removePrefix("/f/")
                ?.takeIf { safeShortCodeRegex.matches(it) }
        if (!candidateCode.isNullOrBlank()) {
            return Result.success("$base/f/$candidateCode")
        }
        return buildDownloadShareUrl(
            configuredPublicServerUrl = base,
            sourceId = sourceId,
            browsePath = browsePath,
            shareToken = response.shareToken
        )
    }

    fun buildDownloadShareUrl(
        configuredPublicServerUrl: String,
        sourceId: Int,
        browsePath: String,
        shareToken: String
    ): Result<String> {
        val base = validatePublicBaseUrl(configuredPublicServerUrl).getOrElse { return Result.failure(it) }
        if (shareToken.isBlank()) {
            return Result.failure(IllegalStateException("服务端未返回有效分享令牌"))
        }
        val encPath = URLEncoder.encode(browsePath, "UTF-8").replace("+", "%20")
        val encToken = URLEncoder.encode(shareToken, "UTF-8")
        return Result.success("$base/api/files/download?sourceId=$sourceId&path=$encPath&shareToken=$encToken")
    }

    fun maskTokenForLog(token: String?): String {
        if (token.isNullOrBlank()) return "<empty>"
        return if (token.length <= 8) "***" else "${token.take(4)}...${token.takeLast(4)}(len=${token.length})"
    }
}

object DiscoverFormatting {
    private val timeOnlyFmt = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())
    private val monthDayTimeFmt = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())
    private val yearMonthDayFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault())

    fun formatSize(bytes: Long?): String {
        if (bytes == null || bytes < 0L) return ""
        if (bytes == 0L) return "0 B"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.1f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun formatModifiedTime(isoUtc: String?, nowEpochMs: Long = System.currentTimeMillis()): String {
        if (isoUtc.isNullOrBlank()) return ""
        return runCatching {
            val instant = Instant.parse(isoUtc)
            val zone = ZoneId.systemDefault()
            val itemDate = instant.atZone(zone).toLocalDate()
            val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
            when {
                itemDate == today -> "今天 ${timeOnlyFmt.format(instant)}"
                itemDate == today.minusDays(1) -> "昨天 ${timeOnlyFmt.format(instant)}"
                itemDate.year == today.year -> monthDayTimeFmt.format(instant)
                else -> yearMonthDayFmt.format(instant)
            }
        }.getOrDefault("")
    }
}
