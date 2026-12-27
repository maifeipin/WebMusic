package com.maifeipin.webmusic.core.network

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import okhttp3.ConnectionPool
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
        @Query("foldersOnly") foldersOnly: Boolean = false,
        @Query("refresh") refresh: Boolean? = null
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

    // --- 影视作品与海报墙（Phase 3.3B / 3.3E — 数据驱动分组、分类与演职员检索） ---
    @GET("api/video-works")
    suspend fun getVideoWorks(
        @Query("workType") workType: String? = null,
        @Query("genre") genre: String? = null,
        @Query("person") person: String? = null,
        @Query("role") role: String? = null,
        @Query("exactPerson") exactPerson: Boolean? = null,
        @Query("country") country: String? = null,
        @Query("decade") decade: Int? = null,
        @Query("tag") tag: String? = null,
        @Query("search") search: String? = null,
        @Query("year") year: Int? = null,
        @Query("minScore") minScore: Double? = null,
        @Query("sortBy") sortBy: String = "composite",
        @Query("sortDirection") sortDirection: String = "desc",
        @Query("page") page: Int = 1,
        @Query("pageSize") pageSize: Int = 40
    ): PagedVideoWorksResponse

    @GET("api/video-works/people")
    suspend fun getVideoWorkPeople(
        @Query("q") query: String? = null,
        @Query("role") role: String = "any",
        @Query("limit") limit: Int = 24
    ): VideoWorkPeopleResponse

    @GET("api/video-works/facets")
    suspend fun getVideoWorkFacets(
        @Query("workType") workType: String? = null,
        @Query("minScore") minScore: Double? = null
    ): VideoWorkFacetsResponse

    @GET("api/video-works/shelves")
    suspend fun getVideoWorkShelves(
        @Query("workType") workType: String? = null,
        @Query("limitPerShelf") limitPerShelf: Int = 12
    ): VideoWorkShelvesResponse

    @GET("api/video-works/{id}")
    suspend fun getVideoWorkDetail(
        @Path("id") id: Int
    ): VideoWorkDetailDto

    @POST("api/video-works/artwork-map")
    suspend fun lookupVideoWorkArtwork(
        @Body request: MediaArtworkLookupRequest
    ): MediaArtworkLookupResponse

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

    // --- 阶段 3.2A：实时「发现」NAS 文件系统与分享 ---
    @GET("api/files/browse")
    suspend fun browseLiveFiles(
        @Query("sourceId") sourceId: Int? = null,
        @Query("path") path: String = "",
        @Query("sortBy") sortBy: String? = null,
        @Query("sortDirection") sortDirection: String? = null
    ): List<DiscoverFileItemDto>

    @POST("api/files/prepare-play")
    suspend fun preparePlay(
        @Body req: PreparePlayRequest
    ): PreparePlayResponse

    @POST("api/files/sync-directory")
    suspend fun syncLiveDirectory(
        @Body req: SyncDirectoryRequest
    ): SyncDirectoryResponse

    @POST("api/files/backfill-priority")
    suspend fun boostBackfillPriority(
        @Body req: BackfillPriorityRequest
    ): retrofit2.Response<Unit>

    @POST("api/files/share")
    suspend fun createFileShare(
        @Body req: CreateFileShareRequest
    ): CreateFileShareResponse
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

    /** 业务链路健康观测拦截器：同网络下直连入口故障时向 SmartNetworkRouter 上报传输层异常；401/403 等 HTTP 响应不切线。 */
    private class RouteHealthInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            return try {
                val response = chain.proceed(chain.request())
                SmartNetworkRouter.reportHttpResponse(response.code)
                response
            } catch (e: java.io.IOException) {
                SmartNetworkRouter.reportTransportFailure(e, callCanceled = chain.call().isCanceled())
                throw e
            }
        }
    }

    /** 跨 API / 封面 / Media3 共享的 TLS 长连接池，避免电视端每次请求重复支付 ~120ms 冷 TLS 握手耗时；切网时自动清理。 */
    private val sharedConnectionPool = ConnectionPool(12, 5, TimeUnit.MINUTES)

    fun evictConnectionPool() {
        runCatching { sharedConnectionPool.evictAll() }
    }

    fun createClientWithToken(token: String?, readTimeoutSeconds: Long = 30): OkHttpClient {
        val logging = HttpLoggingInterceptor().apply {
            level = HttpLoggingInterceptor.Level.HEADERS
            redactHeader("Authorization")
            redactHeader("Cookie")
        }
        return OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .connectionPool(sharedConnectionPool)
            .dns(SmartNetworkRouter.createDns())
            .socketFactory(TailscaleVpnGuard.createVpnPinnedSocketFactory())
            .addInterceptor(RouteHealthInterceptor())
            .addInterceptor(StaticAuthInterceptor(token))
            .addInterceptor(logging)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .build()
    }

    /** 供 Coil 专辑与视频封面加载器共享的 OkHttpClient（复用智能局域网 DNS、共享连接池与 Tailscale VPN 绑定）。 */
    fun createCoverClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .connectionPool(sharedConnectionPool)
            .dns(SmartNetworkRouter.createDns())
            .socketFactory(TailscaleVpnGuard.createVpnPinnedSocketFactory())
            .addInterceptor(RouteHealthInterceptor())
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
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
            .connectionPool(sharedConnectionPool)
            .dns(SmartNetworkRouter.createDns())
            .socketFactory(TailscaleVpnGuard.createVpnPinnedSocketFactory())
            .addInterceptor(RouteHealthInterceptor())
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
            .proxy(java.net.Proxy.NO_PROXY)
            .connectionPool(sharedConnectionPool)
            .dns(SmartNetworkRouter.createDns())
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
