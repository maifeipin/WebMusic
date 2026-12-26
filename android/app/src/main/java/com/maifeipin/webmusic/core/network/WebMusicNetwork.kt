package com.maifeipin.webmusic.core.network

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query
import java.util.concurrent.TimeUnit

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
    val height: Int? = null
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
    val coverArt: String? = null,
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

interface WebMusicApi {
    @GET("api/auth/config")
    suspend fun getAuthConfig(): AuthConfigResponse

    @POST("api/auth/oidc/android/start")
    suspend fun startAndroidOidc(@Body req: AndroidOidcStartRequest): AndroidOidcStartResponse

    @POST("api/auth/oidc/android/exchange")
    suspend fun exchangeAndroidOidc(@Body req: AndroidOidcExchangeRequest): AndroidOidcExchangeResponse

    @POST("api/auth/device/start")
    suspend fun startDeviceAuth(@Body req: DeviceAuthStartRequest): DeviceAuthStartResponse

    @POST("api/auth/device/poll")
    suspend fun pollDeviceAuth(@Body req: DeviceAuthPollRequest): DeviceAuthPollResponse

    @POST("api/auth/logout")
    suspend fun logout(): retrofit2.Response<Unit>

    @POST("api/media/stream/{id}/ticket")
    suspend fun createStreamTicket(@Path("id") id: Int): StreamTicketResponse

    @POST("api/auth/login")
    suspend fun login(@Body req: LoginRequest): LoginResponse

    @POST("api/auth/refresh")
    suspend fun refreshToken(): LoginResponse

    @GET("api/media")
    suspend fun getMediaFiles(
        @Query("page") page: Int = 1,
        @Query("pageSize") pageSize: Int = 50,
        @Query("search") search: String? = null,
        @Query("mediaType") mediaType: String? = null,
        @Query("sourceId") sourceId: Int? = null,
        @Query("path") path: String? = null,
        @Query("recursive") recursive: Boolean? = null,
        @Query("criteria") criteria: List<String>? = null,
        @Query("sortBy") sortBy: String? = null,
        @Query("sortDirection") sortDirection: String? = null,
        @Query("locateMediaId") locateMediaId: Int? = null
    ): PagedResult<MediaFileDto>

    @GET("api/media/directory")
    suspend fun getDirectory(
        @Query("path") path: String? = "",
        @Query("sourceId") sourceId: Int? = null,
        @Query("mediaType") mediaType: String? = null,
        @Query("foldersOnly") foldersOnly: Boolean = false
    ): List<DirectoryNodeDto>

    @GET("api/media/directory/playlist")
    suspend fun getDirectoryPlaylist(
        @Query("sourceId") sourceId: Int? = null,
        @Query("path") path: String? = null,
        @Query("recursive") recursive: Boolean = false,
        @Query("mediaType") mediaType: String = "video",
        @Query("sortBy") sortBy: String? = null,
        @Query("sortDirection") sortDirection: String? = null
    ): DirectoryPlaylistResponse

    @GET("api/media/directory/ids")
    suspend fun getDirectoryIds(
        @Query("path") path: String? = null,
        @Query("sourceId") sourceId: Int? = null,
        @Query("recursive") recursive: Boolean = true,
        @Query("mediaType") mediaType: String? = null,
        @Query("search") search: String? = null,
        @Query("sortBy") sortBy: String? = null,
        @Query("sortDirection") sortDirection: String? = null
    ): List<Int>

    @POST("api/media/list/ids")
    suspend fun getSongsByIds(
        @Body ids: List<Int>
    ): List<MediaFileDto>

    @PUT("api/media/{id}")
    suspend fun updateMedia(
        @Path("id") id: Int,
        @Body req: UpdateMediaRequest
    ): retrofit2.Response<Unit>

    @GET("api/lyrics/{mediaId}")
    suspend fun getLyrics(
        @Path("mediaId") mediaId: Int
    ): com.maifeipin.webmusic.core.lyrics.LyricsResponse

    // --- 歌词管理（网易云匹配 / AI 生成） ---
    @GET("api/plugins")
    suspend fun getPlugins(): List<PluginDto>

    /** 通过服务端插件代理搜索网易云歌曲；返回原始 JSON，字段随上游变化，调用方自行解析 */
    @GET("api/plugins/{pluginId}/proxy/search")
    suspend fun searchNeteaseSongs(
        @Path("pluginId") pluginId: Int,
        @Query("keywords") keywords: String
    ): com.google.gson.JsonObject

    /** 通过服务端插件代理拉取指定网易云歌曲的 LRC 歌词 */
    @GET("api/plugins/{pluginId}/proxy/lyric")
    suspend fun getNeteaseLyric(
        @Path("pluginId") pluginId: Int,
        @Query("id") neteaseSongId: Long
    ): com.google.gson.JsonObject

    /** 通过服务端插件代理拉取网易云歌曲详情（获取高清专辑封面） */
    @GET("api/plugins/{pluginId}/proxy/song/detail")
    suspend fun getNeteaseSongDetail(
        @Path("pluginId") pluginId: Int,
        @Query("ids") ids: Long
    ): com.google.gson.JsonObject

    /** 更新曲目元数据（如封面 URL） */
    @PUT("api/media/{mediaId}")
    suspend fun updateMediaMetadata(
        @Path("mediaId") mediaId: Int,
        @Body body: UpdateMediaCoverBody
    ): retrofit2.Response<com.google.gson.JsonObject>

    /** 直写歌词库（需管理员），失败时返回非 2xx 供上层提示 */
    @POST("api/lyrics/{mediaId}/save")
    suspend fun saveLyrics(
        @Path("mediaId") mediaId: Int,
        @Body body: SaveLyricsBody
    ): retrofit2.Response<com.google.gson.JsonObject>

    /** 触发服务端 AI 生成歌词（同步返回，耗时较长，需长超时客户端） */
    @POST("api/lyrics/{mediaId}/generate")
    suspend fun generateLyrics(
        @Path("mediaId") mediaId: Int,
        @Query("lang") lang: String? = null,
        @Query("prompt") prompt: String? = null
    ): com.maifeipin.webmusic.core.lyrics.LyricsResponse

    @GET("api/lyrics/status")
    suspend fun getAiStatus(): AiStatusDto

    // --- 收藏夹 Favorites ---
    @GET("api/user/favorites/ids")
    suspend fun getFavoriteIds(
        @Query("mediaType") mediaType: String? = null
    ): List<Int>

    @POST("api/user/favorite/{mediaId}")
    suspend fun toggleFavorite(
        @Path("mediaId") mediaId: Int
    ): ToggleFavoriteResponse

    @GET("api/user/favorites")
    suspend fun getFavorites(
        @Query("page") page: Int = 1,
        @Query("pageSize") pageSize: Int = 50
    ): PagedFavoriteResult

    // --- 播放历史 History ---
    @POST("api/user/history/{mediaId}")
    suspend fun recordHistory(
        @Path("mediaId") mediaId: Int
    ): retrofit2.Response<Unit>

    @GET("api/user/history/ids")
    suspend fun getHistoryIds(
        @Query("mediaType") mediaType: String? = null
    ): List<Int>

    @GET("api/user/history")
    suspend fun getHistory(
        @Query("page") page: Int = 1,
        @Query("pageSize") pageSize: Int = 50
    ): PagedHistoryResult

    // --- 自建歌单 Playlists ---
    @GET("api/playlist")
    suspend fun getPlaylists(
        @Query("type") type: String = "normal"
    ): List<PlaylistSummaryDto>

    @POST("api/playlist")
    suspend fun createPlaylist(
        @Body req: CreatePlaylistRequest
    ): PlaylistSummaryDto

    @GET("api/playlist/{id}")
    suspend fun getPlaylist(
        @Path("id") id: Int
    ): PlaylistDetailDto

    @POST("api/playlist/{id}/songs")
    suspend fun addSongsToPlaylist(
        @Path("id") id: Int,
        @Body mediaFileIds: List<Int>
    ): retrofit2.Response<Unit>

    @DELETE("api/playlist/{id}/songs")
    suspend fun removeSongsFromPlaylist(
        @Path("id") id: Int,
        @Query("ids") ids: String
    ): retrofit2.Response<Unit>

    @DELETE("api/playlist/{id}")
    suspend fun deletePlaylist(
        @Path("id") id: Int
    ): retrofit2.Response<Unit>
}

object SessionAuthEvents {
    private val _unauthorizedEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val unauthorizedEvents = _unauthorizedEvents.asSharedFlow()

    @Volatile
    private var lastNotifyMs: Long = 0L

    fun notifyUnauthorized() {
        val now = System.currentTimeMillis()
        if (now - lastNotifyMs < 2000L) return
        lastNotifyMs = now
        _unauthorizedEvents.tryEmit(Unit)
    }
}

object WebMusicNetwork {

    /**
     * 检查本地会话是否已过期：
     * 1) 优先使用服务端下发的 opaque session 过期时间戳（expiresAtEpochSec）；
     * 2) 兼容旧版 3 段 JWT 时按 exp 声明判断；
     * 3) 无本地过期时间戳的 opaque token 交由服务端 401 兜底。
     */
    fun isTokenExpired(token: String?, expiresAtEpochSec: Long = 0L): Boolean {
        if (token.isNullOrBlank()) return true
        if (expiresAtEpochSec > 0L) {
            return (System.currentTimeMillis() / 1000L) >= (expiresAtEpochSec - 30L)
        }
        return try {
            val parts = token.split(".")
            if (parts.size != 3) return false
            val payloadBytes = android.util.Base64.decode(
                parts[1],
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
            )
            val json = org.json.JSONObject(String(payloadBytes, Charsets.UTF_8))
            val exp = json.optLong("exp", 0L)
            if (exp <= 0L) false else (System.currentTimeMillis() / 1000L) >= (exp - 30L)
        } catch (_: Throwable) {
            false
        }
    }

    private fun handleUnauthorizedIfNeeded(requestPath: String, response: Response): Response {
        val ignored = requestPath.endsWith("/api/auth/login", ignoreCase = true) ||
            requestPath.contains("/api/auth/oidc/", ignoreCase = true) ||
            requestPath.endsWith("/api/auth/logout", ignoreCase = true)
        if (response.code == 401 && !ignored) {
            SessionAuthEvents.notifyUnauthorized()
        }
        return response
    }

    private class AuthInterceptor(private val tokenManager: TokenManager) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val original = chain.request()
            val token = tokenManager.token
            val requestBuilder = original.newBuilder()
            if (!token.isNullOrEmpty()) {
                val configuredHost = TailscaleVpnGuard.extractHost(tokenManager.intranetUrl)
                val allowed = PkceHelper.isTrustedBearerTarget(
                    scheme = original.url.scheme,
                    host = original.url.host,
                    configuredIntranetHost = configuredHost,
                    isVpnRouteVerified = { h -> TailscaleVpnGuard.isHostRoutedOverTailscaleVpn(h) }
                )
                if (!allowed) {
                    throw java.io.IOException("拒绝在未验证 HTTPS / Tailscale VPN 路由的明文链路发送管理员会话令牌: ${original.url.host}")
                }
                requestBuilder.header("Authorization", "Bearer $token")
            }
            val response = chain.proceed(requestBuilder.build())
            return handleUnauthorizedIfNeeded(original.url.encodedPath, response)
        }
    }

    private class StaticAuthInterceptor(private val token: String?) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val original = chain.request()
            val requestBuilder = original.newBuilder()
            if (!token.isNullOrEmpty()) {
                val configuredHost = TailscaleVpnGuard.currentConfiguredIntranetHost()
                val allowed = PkceHelper.isTrustedBearerTarget(
                    scheme = original.url.scheme,
                    host = original.url.host,
                    configuredIntranetHost = configuredHost,
                    isVpnRouteVerified = { h -> TailscaleVpnGuard.isHostRoutedOverTailscaleVpn(h) }
                )
                if (!allowed) {
                    throw java.io.IOException("拒绝在未验证 HTTPS / Tailscale VPN 路由的明文链路发送管理员会话令牌: ${original.url.host}")
                }
                requestBuilder.header("Authorization", "Bearer $token")
            }
            val response = chain.proceed(requestBuilder.build())
            return handleUnauthorizedIfNeeded(original.url.encodedPath, response)
        }
    }

    fun createClientWithToken(token: String?, readTimeoutSeconds: Long = 30): OkHttpClient {
        val logging = HttpLoggingInterceptor().apply {
            level = HttpLoggingInterceptor.Level.HEADERS
            redactHeader("Authorization")
            redactHeader("Cookie")
        }
        return OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .socketFactory(TailscaleVpnGuard.createVpnPinnedSocketFactory())
            .addInterceptor(StaticAuthInterceptor(token))
            .addInterceptor(logging)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .build()
    }

    fun createClient(tokenManager: TokenManager): OkHttpClient {
        val logging = HttpLoggingInterceptor().apply {
            level = HttpLoggingInterceptor.Level.HEADERS
            // 严格脱敏 Authorization 与 Cookie，防止 Token 泄漏到 Logcat
            redactHeader("Authorization")
            redactHeader("Cookie")
        }
        return OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .socketFactory(TailscaleVpnGuard.createVpnPinnedSocketFactory())
            .addInterceptor(AuthInterceptor(tokenManager))
            .addInterceptor(logging)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    fun createApi(serverUrl: String, token: String?, readTimeoutSeconds: Long = 30): WebMusicApi {
        val baseUrl = if (serverUrl.endsWith("/")) serverUrl else "$serverUrl/"
        val client = createClientWithToken(token, readTimeoutSeconds)
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(WebMusicApi::class.java)
    }

    /**
     * 匿名无 Cookie、无 Authorization 客户端：专用于 Pocket ID Android PKCE start/exchange
     * 与 /api/auth/config（绝不记录敏感响应体，且不附带任何凭据头）。
     */
    fun createAnonymousApi(serverUrl: String): WebMusicApi {
        val baseUrl = if (serverUrl.endsWith("/")) serverUrl else "$serverUrl/"
        val logging = HttpLoggingInterceptor().apply {
            level = HttpLoggingInterceptor.Level.BASIC
            redactHeader("Authorization")
            redactHeader("Cookie")
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(logging)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(WebMusicApi::class.java)
    }

    fun createApi(tokenManager: TokenManager): WebMusicApi {
        return createApi(tokenManager.activeServerUrl, tokenManager.token)
    }

    /** AI 生成歌词是同步长任务，单独给足读超时（默认 30s 不够） */
    fun createLongTimeoutApi(tokenManager: TokenManager): WebMusicApi {
        return createApi(tokenManager.activeServerUrl, tokenManager.token, readTimeoutSeconds = 180)
    }

    /**
     * 生成原文件媒体流 URL
     * 规范：使用服务端真实路由 /api/media/stream/{id}
     * Token 不拼接到 Query 参数中，由 OkHttp 拦截器在 Header 中安全承载
     */
    fun buildStreamUrl(serverUrl: String, mediaId: Int): String {
        val base = serverUrl.trimEnd('/')
        return "$base/api/media/stream/$mediaId"
    }

    /**
     * 生成专辑封面图片完整 URL
     */
    fun buildCoverUrl(serverUrl: String, coverArt: String?): String? {
        if (coverArt.isNullOrEmpty()) return null
        val base = serverUrl.trimEnd('/')
        return if (coverArt.startsWith("http://") || coverArt.startsWith("https://")) {
            coverArt
        } else {
            val clean = coverArt.trimStart('/')
            "$base/$clean"
        }
    }

    /**
     * 生成安全强隔离缓存键
     * 结合：ServerUrl 完整 256 位 SHA-256 散列（极低碰撞概率，移除异常降级硬编码）+ 用户身份 + 媒体ID + 内容版本/哈希/大小
     * 优先采用服务端独立 ContentVersion；若未提供则降级至 FileHash，最后降级至 SizeBytes
     */
    fun generateSafeCacheKey(serverUrl: String, username: String?, song: MediaFileDto): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(serverUrl.trimEnd('/').toByteArray(Charsets.UTF_8))
        val serverHash = bytes.joinToString("") { "%02x".format(it) }

        val safeUser = username?.ifEmpty { "anon" } ?: "anon"
        val versionTag = song.contentVersion?.ifEmpty { null }
            ?: song.fileHash?.ifEmpty { null }
            ?: "sz_${song.sizeBytes ?: 0L}"
        return "wm_${serverHash}_${safeUser}_${song.id}_${versionTag}"
    }
}
