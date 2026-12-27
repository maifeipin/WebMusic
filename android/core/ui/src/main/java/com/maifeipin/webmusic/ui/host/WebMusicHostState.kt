package com.maifeipin.webmusic.ui.host

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.MediaItem
import com.maifeipin.webmusic.core.lyrics.LyricLine
import com.maifeipin.webmusic.core.network.ActiveRouteKind
import com.maifeipin.webmusic.core.network.FavoriteItem
import com.maifeipin.webmusic.core.network.HistoryItem
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.NetworkRouteMode
import com.maifeipin.webmusic.core.network.PkceHelper
import com.maifeipin.webmusic.core.network.PlaylistSummaryDto
import com.maifeipin.webmusic.core.network.ResolvedNetworkRoute
import com.maifeipin.webmusic.core.network.SessionAuthEvents
import com.maifeipin.webmusic.core.network.SmartNetworkRouter
import com.maifeipin.webmusic.core.network.SmartNetworkSelector
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.UserMediaItem
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.PlaybackMode
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoPlaybackSource
import com.maifeipin.webmusic.core.storage.DownloadedSong
import com.maifeipin.webmusic.core.storage.OfflineDownloadManager
import com.maifeipin.webmusic.core.storage.toMediaFileDto
import com.maifeipin.webmusic.core.update.UpdateController
import com.maifeipin.webmusic.ui.OidcCallbackUiState
import com.maifeipin.webmusic.ui.components.PlaybackQueueItem
import com.maifeipin.webmusic.ui.directory.DirectoryBrowserViewModel
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.discover.DeferredDiscoverMediaTarget
import com.maifeipin.webmusic.ui.discover.DiscoverDeferredPlaylistPlan
import com.maifeipin.webmusic.ui.discover.DiscoverPlaylistPlanner
import com.maifeipin.webmusic.ui.discover.DiscoverViewModel
import com.maifeipin.webmusic.ui.mine.PageFetchResult
import com.maifeipin.webmusic.ui.mine.PagedCollectionCoordinator
import com.maifeipin.webmusic.ui.mine.PagedListState
import com.maifeipin.webmusic.ui.music.AudioDirectoryViewState
import com.maifeipin.webmusic.ui.music.MusicDirectoryViewModel
import com.maifeipin.webmusic.ui.video.VideoViewModel
import com.maifeipin.webmusic.ui.video.VideoWorkViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 当前网络连接形态：供设置页、顶栏状态图标与播放诊断页统一展示。
 */
enum class NetworkLinkMode(val shortLabel: String, val detailLabel: String) {
    INTRANET_DIRECT("内网直连", "内网直连（Tailscale / 局域网）"),
    PUBLIC_HTTPS("公网 HTTPS", "公网 HTTPS 中转访问")
}

/**
 * 1) 认证与网络连接子状态（手机与 TV 100% 共享）：
 * 统一封装会话状态、Token 静默续活、401 自动失效、扫码登录写入与安全登出。
 */
@Stable
class HostAuthState(
    val tokenManager: TokenManager,
    oidcCallbackStateProvider: () -> OidcCallbackUiState,
    val onOidcCallbackReset: () -> Unit,
    private val scope: CoroutineScope,
    private val context: Context,
    private val onSessionInvalidated: () -> Unit,
    private val onSessionEstablished: () -> Unit
) {
    private val _oidcCallbackStateProvider = oidcCallbackStateProvider

    val oidcCallbackState: OidcCallbackUiState
        get() = _oidcCallbackStateProvider()

    var isAuthenticated by mutableStateOf(tokenManager.token != null)
        private set

    var username by mutableStateOf(tokenManager.username)
        private set

    var serverUrl by mutableStateOf(tokenManager.serverUrl)
        private set

    var routeMode by mutableStateOf(tokenManager.routeMode)
        private set

    var lanAddress by mutableStateOf(tokenManager.lanAddress)
        private set

    var useIntranet by mutableStateOf(tokenManager.useIntranet)
        private set

    var intranetUrl by mutableStateOf(tokenManager.intranetUrl)
        private set

    var activeServerUrl by mutableStateOf(tokenManager.activeServerUrl)
        private set

    var sessionRevision by mutableIntStateOf(0)
        private set

    val resolvedRouteFlow: StateFlow<ResolvedNetworkRoute>
        get() = SmartNetworkRouter.currentRoute

    val networkLinkMode: NetworkLinkMode
        get() = when (SmartNetworkRouter.currentRoute.value.activeKind) {
            ActiveRouteKind.LAN_DIRECT, ActiveRouteKind.TAILSCALE -> NetworkLinkMode.INTRANET_DIRECT
            ActiveRouteKind.PUBLIC_HTTPS -> NetworkLinkMode.PUBLIC_HTTPS
        }

    fun syncFromTokenManager() {
        isAuthenticated = tokenManager.token != null
        username = tokenManager.username
        serverUrl = tokenManager.serverUrl
        routeMode = tokenManager.routeMode
        lanAddress = tokenManager.lanAddress
        useIntranet = tokenManager.useIntranet
        intranetUrl = tokenManager.intranetUrl
        activeServerUrl = tokenManager.activeServerUrl
    }

    fun setNetworkRouteMode(mode: NetworkRouteMode) {
        tokenManager.routeMode = mode
        SmartNetworkRouter.onConfigChanged(context)
        syncFromTokenManager()
    }

    fun reprobeNetwork(onDone: ((ResolvedNetworkRoute) -> Unit)? = null) {
        scope.launch {
            val res = SmartNetworkRouter.probeNow(context)
            syncFromTokenManager()
            onDone?.invoke(res)
        }
    }

    fun applyTvQrLogin(token: String, user: String, expiresAtEpochSec: Long) {
        tokenManager.token = token
        tokenManager.username = user.ifBlank { "admin" }
        tokenManager.tokenExpiresAtEpochSec = expiresAtEpochSec
        syncFromTokenManager()
        sessionRevision++
        onSessionEstablished()
    }

    /**
     * 更新智能选路配置（公网 HTTPS + 局域网 HTTPS/IP + Tailscale + 选路模式），保留严格凭据安全边界。
     * 返回 null 表示保存成功，否则返回中文错误提示。
     */
    fun updateSmartNetworkConfig(
        newServerUrl: String,
        newLanAddress: String,
        newTailscaleUrl: String,
        newMode: NetworkRouteMode
    ): String? {
        var finalServer = newServerUrl.trim()
        if (finalServer.isEmpty()) {
            finalServer = TokenManager.DEFAULT_PUBLIC_URL
        } else if (!finalServer.startsWith("http://") && !finalServer.startsWith("https://")) {
            finalServer = "https://$finalServer"
        }
        val trimmedLan = newLanAddress.trim().trimEnd('/')
        val finalTailscale = TokenManager.normalizeIntranetUrl(newTailscaleUrl)

        if (!PkceHelper.isAllowedPublicHttpsOrigin(finalServer)) {
            return "公网服务器地址必须使用 HTTPS（如 https://music.maifeipin.com）"
        }
        if (trimmedLan.isNotEmpty() && SmartNetworkSelector.parseLanTarget(trimmedLan, finalServer) == null) {
            return "局域网直连请填内网私有 IP（如 10.67.89.105，走同证书 HTTPS）或内网 HTTPS 域名，禁止明文 HTTP"
        }
        if (newTailscaleUrl.trim().isNotEmpty() && !PkceHelper.isTrustedIntranetUrl(finalTailscale)) {
            return "Tailscale 地址仅允许 HTTPS（https://*.ts.net）或 100.64.0.0/10 CGNAT 地址"
        }

        tokenManager.serverUrl = finalServer
        tokenManager.lanAddress = trimmedLan
        if (PkceHelper.isTrustedIntranetUrl(finalTailscale)) {
            tokenManager.intranetUrl = finalTailscale
        }
        tokenManager.routeMode = newMode
        SmartNetworkRouter.onConfigChanged(context)
        syncFromTokenManager()
        sessionRevision++
        return null
    }

    fun updateConnectionConfig(
        newServerUrl: String,
        newUseIntranet: Boolean,
        newIntranetUrl: String
    ): String? {
        val nextMode = if (newUseIntranet) NetworkRouteMode.AUTO else NetworkRouteMode.FORCE_PUBLIC
        return updateSmartNetworkConfig(
            newServerUrl = newServerUrl,
            newLanAddress = lanAddress,
            newTailscaleUrl = newIntranetUrl,
            newMode = nextMode
        )
    }

    fun handleUnauthorized() {
        if (!isAuthenticated) return
        tokenManager.token = null
        tokenManager.tokenExpiresAtEpochSec = 0L
        syncFromTokenManager()
        sessionRevision++
        onSessionInvalidated()
        Toast.makeText(context, "登录已过期，请重新登录", Toast.LENGTH_SHORT).show()
    }

    fun performLogout(
        forceLocal: Boolean = false,
        onComplete: (success: Boolean, message: String, needsForceRetry: Boolean) -> Unit
    ) {
        scope.launch {
            var canClearLocal = forceLocal
            var errorMsg = ""
            if (!forceLocal) {
                try {
                    val api = WebMusicNetwork.createApi(tokenManager)
                    val resp = withContext(Dispatchers.IO) { api.logout() }
                    if (resp.isSuccessful || resp.code() == 401) {
                        canClearLocal = true
                    } else {
                        errorMsg = "服务端退出失败 (HTTP ${resp.code()})，可重试或强制清除本机登录态"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    errorMsg = "无法连接服务端吊销会话（${e.message ?: "网络异常"}），可重试或强制清除本机"
                }
            }
            if (canClearLocal) {
                OfflineDownloadManager.cancelAllDownloads()
                tokenManager.clear()
                syncFromTokenManager()
                sessionRevision++
                onSessionInvalidated()
                onComplete(
                    true,
                    if (forceLocal) "已清除本机登录态" else "已安全退出登录",
                    false
                )
            } else {
                onComplete(false, errorMsg, true)
            }
        }
    }

    suspend fun refreshSessionOnStart() {
        if (tokenManager.token.isNullOrBlank()) return
        try {
            val api = WebMusicNetwork.createApi(tokenManager)
            val refreshed = withContext(Dispatchers.IO) { api.refreshToken() }
            if (refreshed.token.isNotBlank()) {
                tokenManager.token = refreshed.token
                refreshed.expiresAtEpochSec?.let { tokenManager.tokenExpiresAtEpochSec = it }
                refreshed.username?.takeIf { it.isNotBlank() }?.let { tokenManager.username = it }
                syncFromTokenManager()
            }
        } catch (e: retrofit2.HttpException) {
            if (e.code() == 401) {
                handleUnauthorized()
            }
        } catch (_: Throwable) {
            // 离线或临时网络异常：保留本地会话
        }
    }
}

/**
 * 2) 音频播放子状态（手机与 TV 100% 共享）：
 * 低频元数据（曲目/播放态/歌词/队列）与高频进度（progressState/durationMsState/currentPosMsState）严格分离，
 * 避免 300ms 进度轮询触发整棵 UI 树重组。
 */
@Stable
class HostAudioPlaybackState(
    val isPlayingState: State<Boolean>,
    val currentMediaItemState: State<MediaItem?>,
    val progressState: State<Float>,
    val durationMsState: State<Long>,
    val currentPosMsState: State<Long>,
    val seekEnabledState: State<Boolean>,
    val playbackModeState: State<PlaybackMode>,
    val lyricsState: State<List<LyricLine>>,
    val queueItemsState: State<List<PlaybackQueueItem>>,
    val onPlayPauseClick: () -> Unit,
    val onPreviousClick: () -> Unit,
    val onNextClick: () -> Unit,
    val onSeekTo: (Long) -> Unit,
    val onToggleMode: () -> Unit,
    val onPlayQueueIndex: (Int) -> Unit,
    val onRemoveQueueIndex: (Int) -> Unit,
    val onClearSession: () -> Unit,
    val onPlaySongFromList: (List<MediaFileDto>, Int) -> Unit,
    val onPlayDirectoryQueue: (AudioDirectoryViewState, Int?) -> Unit,
    val onPlayUnifiedDirectoryAudioQueue: (
        ref: DirectoryRef,
        recursive: Boolean,
        sortBy: String,
        sortDescending: Boolean,
        searchQuery: String,
        seedSongs: List<MediaFileDto>,
        startSongId: Int?
    ) -> Unit = { _, _, _, _, _, seedSongs, startSongId ->
        val idx = startSongId?.let { id -> seedSongs.indexOfFirst { it.id == id }.takeIf { it >= 0 } } ?: 0
        if (seedSongs.isNotEmpty()) onPlaySongFromList(seedSongs, idx)
    },
    val onPlayFavoritesQueue: (List<MediaFileDto>, Int?) -> Unit,
    val onPlayHistoryQueue: (List<MediaFileDto>, Int?) -> Unit,
    val onPlayNextSong: (MediaFileDto) -> Unit,
    val onLyricsUpdated: (Int, String) -> Unit
) {
    val isPlaying: Boolean get() = isPlayingState.value
    val currentMediaItem: MediaItem? get() = currentMediaItemState.value
    val playbackMode: PlaybackMode get() = playbackModeState.value
    val lyrics: List<LyricLine> get() = lyricsState.value
    val queueItems: List<PlaybackQueueItem> get() = queueItemsState.value
}

/**
 * 3) 视频播放会话子状态（手机与 TV 100% 共享）：
 * 统一托管当前播放视频、离线文件命中、完整目录选集缓存拉取与断点续播入口。
 */
@Stable
class HostVideoSessionState(
    private val context: Context,
    private val tokenManager: TokenManager,
    private val videoViewModel: VideoViewModel,
    private val scope: CoroutineScope
) {
    var activeSong by mutableStateOf<MediaFileDto?>(null)
        private set
    var activeLocalPath by mutableStateOf<String?>(null)
        private set
    var activePlaylist by mutableStateOf<List<MediaFileDto>>(emptyList())
        private set
    var activeContext by mutableStateOf<VideoPlaybackContext?>(null)
        private set
    var startFromBeginning by mutableStateOf(false)
        private set
    var isResolvingDeferredEpisode by mutableStateOf(false)
        private set

    // 「发现」按需逐集登记会话状态：仅对当前集/下一集/用户点击集调用 prepare-play，绝不批量登记整季
    private var deferredTargetsById: MutableMap<Int, DeferredDiscoverMediaTarget> = LinkedHashMap()
    private var deferredResolver: (suspend (DeferredDiscoverMediaTarget) -> Result<MediaFileDto>)? = null
    private var playbackExitCallback: ((mediaId: Int, playedSeconds: Double) -> Unit)? = null
    private var activeDiscoveredMediaId: Int? = null
    private var activeDiscoveredStartedAtMs: Long = 0L
    private var sessionNonce: Long = 0L
    private val inFlightDeferred = LinkedHashMap<Int, Deferred<Result<MediaFileDto>>>()
    private var selectEpisodeJob: Job? = null

    private fun flushDiscoveredPlaybackExit() {
        val mediaId = activeDiscoveredMediaId ?: return
        val cb = playbackExitCallback
        val elapsedSec = if (activeDiscoveredStartedAtMs > 0L) {
            ((SystemClock.elapsedRealtime() - activeDiscoveredStartedAtMs).coerceAtLeast(0L)) / 1000.0
        } else 0.0
        activeDiscoveredMediaId = null
        activeDiscoveredStartedAtMs = 0L
        if (mediaId > 0 && cb != null) {
            cb(mediaId, elapsedSec)
        }
    }

    private fun clearDiscoverSessionHooks() {
        selectEpisodeJob?.cancel()
        selectEpisodeJob = null
        inFlightDeferred.values.forEach { it.cancel() }
        inFlightDeferred.clear()
        deferredTargetsById.clear()
        deferredResolver = null
        playbackExitCallback = null
        isResolvingDeferredEpisode = false
    }

    fun openVideo(
        song: MediaFileDto,
        candidates: List<MediaFileDto> = listOf(song),
        explicitLocalPath: String? = null,
        playbackContext: VideoPlaybackContext = VideoPlaybackContext.forMediaItem(song),
        startFromBeginning: Boolean = false
    ) {
        flushDiscoveredPlaybackExit()
        clearDiscoverSessionHooks()
        sessionNonce++
        openVideoInternal(
            song = song,
            candidates = candidates,
            explicitLocalPath = explicitLocalPath,
            playbackContext = playbackContext,
            startFromBeginning = startFromBeginning
        )
    }

    /**
     * 打开「发现」实时文件播放计划（P0-4 / P1-3）：
     * - activeSong 已拿到正式 mediaId，直接走现有 /api/media/stream/{id} 双内核播放器；
     * - 同目录其余未入库视频仅作负 ID 占位，临近片尾或用户选集时按需登记唯一单集；
     * - 切集或退出时按实际观看时长通知后端提升回填优先级（≥30s）。
     */
    fun openDiscoveredVideoPlan(
        plan: DiscoverDeferredPlaylistPlan,
        onResolveDeferred: suspend (DeferredDiscoverMediaTarget) -> Result<MediaFileDto>,
        onPlaybackExited: (mediaId: Int, playedSeconds: Double) -> Unit
    ) {
        flushDiscoveredPlaybackExit()
        clearDiscoverSessionHooks()
        sessionNonce++
        deferredTargetsById.putAll(plan.deferredTargetsById)
        deferredResolver = onResolveDeferred
        playbackExitCallback = onPlaybackExited
        activeDiscoveredMediaId = plan.activeSong.id
        activeDiscoveredStartedAtMs = SystemClock.elapsedRealtime()
        openVideoInternal(
            song = plan.activeSong,
            candidates = plan.playlist,
            explicitLocalPath = null,
            playbackContext = VideoPlaybackContext(
                source = VideoPlaybackSource.PLAYLIST,
                sourceId = plan.activeSong.scanSourceId,
                directoryPath = plan.activeSong.parentPath,
                directoryDisplayName = "发现"
            ),
            startFromBeginning = false
        )
    }

    private fun openVideoInternal(
        song: MediaFileDto,
        candidates: List<MediaFileDto>,
        explicitLocalPath: String?,
        playbackContext: VideoPlaybackContext,
        startFromBeginning: Boolean
    ) {
        val localPath = explicitLocalPath ?: run {
            val downloaded = OfflineDownloadManager.getDownloadedSong(
                context,
                tokenManager.serverUrl,
                tokenManager.username,
                song.id
            )
            if (downloaded != null && File(downloaded.localFilePath).exists()) downloaded.localFilePath else null
        }
        activeSong = song
        activeLocalPath = localPath
        activeContext = playbackContext
        this.startFromBeginning = startFromBeginning
        activePlaylist = when (playbackContext.source) {
            VideoPlaybackSource.PLAYLIST -> {
                val vids = candidates.filter { it.isVideo() }
                if (vids.any { it.id == song.id }) vids else listOf(song)
            }
            VideoPlaybackSource.DIRECTORY,
            VideoPlaybackSource.RECURSIVE_DIRECTORY -> {
                if (candidates.any { it.id == song.id }) candidates else listOf(song)
            }
            else -> VideoEpisodeSorter.buildSameDirectoryPlaylist(song, candidates)
                .let { if (playbackContext.sortDescending) it.reversed() else it }
        }
    }

    private fun getOrStartDeferredResolution(
        target: DeferredDiscoverMediaTarget,
        expectedNonce: Long
    ): Deferred<Result<MediaFileDto>>? {
        val resolver = deferredResolver ?: return null
        val existing = inFlightDeferred[target.placeholderId]
        if (existing != null && !existing.isCancelled) return existing
        val job = scope.async {
            val res = resolver(target)
            res.onSuccess { resolved ->
                if (sessionNonce == expectedNonce) {
                    deferredTargetsById.remove(target.placeholderId)
                    activePlaylist = activePlaylist.map { entry ->
                        if (entry.id == target.placeholderId) resolved else entry
                    }
                }
            }
            inFlightDeferred.remove(target.placeholderId)
            res
        }
        inFlightDeferred[target.placeholderId] = job
        return job
    }

    /**
     * 播放器周期保存进度时触发：若当前正播的「发现」剧集已临近片尾（剩余 ≤45 秒或进度 ≥85%），
     * 静默按需预登记「仅下一集」（1 次 prepare-play），避免完播连播卡顿，且绝不预登记其余未入库集。
     */
    fun onPlaybackProgressHeartbeat() {
        val current = activeSong ?: return
        if (deferredTargetsById.isEmpty() || deferredResolver == null) return
        val record = videoViewModel.watchRecordsById[current.id] ?: return
        val dur = record.durationMs
        if (dur <= 0L) return
        val remaining = dur - record.positionMs
        val ratio = record.positionMs.toFloat() / dur.toFloat()
        if (remaining <= 45_000L || ratio >= 0.85f) {
            preRegisterNextDeferredEpisodeIfNeeded()
        }
    }

    fun preRegisterNextDeferredEpisodeIfNeeded() {
        val current = activeSong ?: return
        val nextTarget = DiscoverPlaylistPlanner.findNextDeferredTarget(
            currentSongId = current.id,
            playlist = activePlaylist,
            deferredTargetsById = deferredTargetsById
        ) ?: return
        getOrStartDeferredResolution(nextTarget, sessionNonce)
    }

    fun selectEpisode(next: MediaFileDto) {
        val ctx = activeContext ?: VideoPlaybackContext.forMediaItem(next)
        if (next.id < 0) {
            val target = deferredTargetsById[next.id]
            if (target == null) {
                Toast.makeText(context, "该剧集尚未登记完成，请重试", Toast.LENGTH_SHORT).show()
                return
            }
            val expectedNonce = sessionNonce
            selectEpisodeJob?.cancel()
            selectEpisodeJob = scope.launch {
                isResolvingDeferredEpisode = true
                val res = getOrStartDeferredResolution(target, expectedNonce)?.await()
                isResolvingDeferredEpisode = false
                if (sessionNonce != expectedNonce || res == null) return@launch
                res.onSuccess { resolved ->
                    flushDiscoveredPlaybackExit()
                    activeDiscoveredMediaId = resolved.id
                    activeDiscoveredStartedAtMs = SystemClock.elapsedRealtime()
                    openVideoInternal(
                        song = resolved,
                        candidates = activePlaylist,
                        explicitLocalPath = null,
                        playbackContext = ctx,
                        startFromBeginning = false
                    )
                }.onFailure { err ->
                    Toast.makeText(
                        context,
                        "登记下一集失败：${err.message ?: "请检查网络"}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            return
        }

        if (playbackExitCallback != null) {
            flushDiscoveredPlaybackExit()
            activeDiscoveredMediaId = next.id
            activeDiscoveredStartedAtMs = SystemClock.elapsedRealtime()
            openVideoInternal(
                song = next,
                candidates = activePlaylist,
                explicitLocalPath = null,
                playbackContext = ctx,
                startFromBeginning = false
            )
            return
        }

        openVideoInternal(
            song = next,
            candidates = activePlaylist,
            explicitLocalPath = null,
            playbackContext = ctx,
            startFromBeginning = false
        )
    }

    fun updateActiveSong(updated: MediaFileDto) {
        if (activeSong?.id == updated.id) {
            activeSong = updated
        }
    }

    fun dismiss() {
        flushDiscoveredPlaybackExit()
        clearDiscoverSessionHooks()
        sessionNonce++
        activeSong = null
        activeLocalPath = null
        activePlaylist = emptyList()
        activeContext = null
        startFromBeginning = false
    }

    suspend fun hydrateActivePlaylistIfNeeded() {
        val ctx = activeContext ?: return
        val current = activeSong ?: return
        if (!ctx.canFetchServerDirectoryPlaylist || tokenManager.token.isNullOrBlank()) return
        try {
            val items = videoViewModel.getOrFetchContextPlaylist(ctx)
            if (activeContext == ctx && items.isNotEmpty()) {
                activePlaylist = if (items.any { it.id == current.id }) {
                    items
                } else {
                    listOf(current) + items
                }
            }
        } catch (_: Throwable) {
            // 离线或弱网时保留当前候选列表，不打断播放
        }
    }
}

/**
 * 4) 曲库与收藏/历史/歌单子状态（手机与 TV 100% 共享）：
 * 封装收藏真分页协调器、播放历史真分页协调器、歌单列表、曲库分页检索及 ViewModel 引用。
 */
@Stable
class HostLibraryState(
    val videoViewModel: VideoViewModel,
    val videoWorkViewModel: VideoWorkViewModel,
    val musicDirectoryViewModel: MusicDirectoryViewModel,
    val directoryBrowserViewModel: DirectoryBrowserViewModel,
    val discoverViewModel: DiscoverViewModel,
    val updateController: UpdateController,
    private val tokenManager: TokenManager,
    private val scope: CoroutineScope,
    private val context: Context
) {
    var favoriteSongIds by mutableStateOf<Set<Int>>(emptySet())
        private set

    var favoritesState by mutableStateOf(PagedListState<FavoriteItem>())
        private set

    var historyState by mutableStateOf(PagedListState<HistoryItem>())
        private set

    val playlists = mutableStateListOf<PlaylistSummaryDto>()
    var isPlaylistsLoading by mutableStateOf(false)
        private set
    var playlistsError by mutableStateOf<String?>(null)
        private set

    val mediaList = mutableStateListOf<MediaFileDto>()
    var currentPage by mutableIntStateOf(1)
        private set
    var totalSongs by mutableIntStateOf(0)
        private set
    var hasLoadedAudioLibrary by mutableStateOf(false)
        private set
    var isLibraryLoading by mutableStateOf(false)
        private set
    var libraryError by mutableStateOf<String?>(null)
        private set

    var offlineSongs by mutableStateOf<List<DownloadedSong>>(emptyList())
        private set

    private var activeLibraryJob: Job? = null
    private var libraryQueryVersion by mutableLongStateOf(0L)

    val favoritesCoordinator = PagedCollectionCoordinator<FavoriteItem>(
        scope = scope,
        pageSize = 50,
        keySelector = { it.mediaFileId },
        errorPrefix = "加载收藏失败",
        fetcher = { page, size ->
            val api = WebMusicNetwork.createApi(tokenManager)
            val res = api.getFavorites(page = page, pageSize = size)
            PageFetchResult(total = res.total, page = res.page, items = res.items)
        },
        readState = { favoritesState },
        writeState = { favoritesState = it }
    )

    val historyCoordinator = PagedCollectionCoordinator<HistoryItem>(
        scope = scope,
        pageSize = 50,
        keySelector = { it.mediaFileId },
        errorPrefix = "加载播放历史失败",
        fetcher = { page, size ->
            val api = WebMusicNetwork.createApi(tokenManager)
            val res = api.getHistory(page = page, pageSize = size)
            PageFetchResult(total = res.total, page = res.page, items = res.items)
        },
        readState = { historyState },
        writeState = { historyState = it }
    )

    fun loadFavoriteIds() {
        if (tokenManager.token.isNullOrBlank()) return
        scope.launch {
            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                val ids = withContext(Dispatchers.IO) { api.getFavoriteIds() }
                favoriteSongIds = ids.toSet()
            } catch (_: Exception) {
            }
        }
    }

    fun toggleFavorite(songId: Int) {
        if (tokenManager.token.isNullOrBlank()) return
        val wasFav = favoriteSongIds.contains(songId)
        favoriteSongIds = if (wasFav) favoriteSongIds - songId else favoriteSongIds + songId
        val removalSnapshot = if (wasFav) {
            favoritesCoordinator.removeLocalReturningSnapshot { it.mediaFileId == songId }
        } else null
        scope.launch {
            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                withContext(Dispatchers.IO) { api.toggleFavorite(songId) }
            } catch (e: Exception) {
                favoriteSongIds = if (wasFav) favoriteSongIds + songId else favoriteSongIds - songId
                removalSnapshot?.let { favoritesCoordinator.restoreRemoved(it) }
                Toast.makeText(
                    context,
                    "收藏操作失败，已恢复原状态：${e.message ?: "网络异常"}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    fun loadFavoritesList(forceRefresh: Boolean = false) {
        if (tokenManager.token.isNullOrBlank()) return
        if (forceRefresh) favoritesCoordinator.refresh() else favoritesCoordinator.loadFirstPageIfNeeded()
    }

    fun loadMoreFavorites() {
        if (tokenManager.token.isNullOrBlank()) return
        favoritesCoordinator.loadNextPage()
    }

    fun loadHistoryList(forceRefresh: Boolean = false) {
        if (tokenManager.token.isNullOrBlank()) return
        if (forceRefresh) historyCoordinator.refresh() else historyCoordinator.loadFirstPageIfNeeded()
    }

    fun loadMoreHistory() {
        if (tokenManager.token.isNullOrBlank()) return
        historyCoordinator.loadNextPage()
    }

    fun loadPlaylists() {
        if (tokenManager.token.isNullOrBlank()) return
        scope.launch {
            isPlaylistsLoading = true
            playlistsError = null
            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                val res = withContext(Dispatchers.IO) { api.getPlaylists() }
                playlists.clear()
                playlists.addAll(res)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                playlistsError = "加载歌单失败：${e.message ?: "请检查网络连接"}"
            } finally {
                isPlaylistsLoading = false
            }
        }
    }

    fun queryAudioLibrary(
        page: Int,
        search: String? = null,
        append: Boolean = false,
        criteria: List<String>? = null
    ) {
        if (tokenManager.token.isNullOrBlank()) return
        activeLibraryJob?.cancel()
        val targetVersion = ++libraryQueryVersion
        activeLibraryJob = scope.launch {
            isLibraryLoading = true
            libraryError = null
            try {
                val api = WebMusicNetwork.createApi(tokenManager)
                val res = withContext(Dispatchers.IO) {
                    api.getMediaFiles(
                        page = page,
                        pageSize = 40,
                        search = search?.trim()?.ifEmpty { null },
                        criteria = criteria
                    )
                }
                if (isActive && targetVersion == libraryQueryVersion) {
                    totalSongs = res.total
                    hasLoadedAudioLibrary = true
                    if (!append) mediaList.clear()
                    mediaList.addAll(res.files)
                    currentPage = page
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && targetVersion == libraryQueryVersion) {
                    libraryError = "加载曲库失败：${e.message ?: "请检查网络连接"}"
                }
            } finally {
                if (isActive && targetVersion == libraryQueryVersion) {
                    isLibraryLoading = false
                }
            }
        }
    }

    fun refreshOfflineSongs() {
        scope.launch {
            offlineSongs = withContext(Dispatchers.IO) {
                OfflineDownloadManager.getAllDownloaded(
                    context,
                    tokenManager.serverUrl,
                    tokenManager.username
                )
            }
        }
    }

    fun resolveRichSong(mediaItem: MediaItem?): MediaFileDto? {
        if (mediaItem == null) return null
        val songId = mediaItem.mediaId.toIntOrNull() ?: 0
        val rich = if (songId != 0) {
            mediaList.firstOrNull { it.id == songId }
                ?: favoritesState.items.firstNotNullOfOrNull { it.mediaFile?.takeIf { m -> m.id == songId }?.toMediaFileDto() }
                ?: historyState.items.firstNotNullOfOrNull { it.mediaFile?.takeIf { m -> m.id == songId }?.toMediaFileDto() }
                ?: offlineSongs.firstOrNull { it.id == songId }?.toMediaFileDto()
        } else null
        return MediaFileDto(
            id = songId,
            filePath = rich?.filePath,
            title = mediaItem.mediaMetadata.title?.toString() ?: rich?.title,
            artist = mediaItem.mediaMetadata.artist?.toString() ?: rich?.artist,
            album = mediaItem.mediaMetadata.albumTitle?.toString() ?: rich?.album,
            genre = rich?.genre,
            year = rich?.year,
            duration = rich?.duration,
            sizeBytes = rich?.sizeBytes,
            fileHash = rich?.fileHash,
            totalSeconds = rich?.totalSeconds,
            mediaType = rich?.mediaType,
            coverArt = mediaItem.mediaMetadata.artworkUri?.toString() ?: rich?.coverArt,
            container = rich?.container,
            audioCodec = rich?.audioCodec,
            bitrateKbps = rich?.bitrateKbps,
            sampleRateHz = rich?.sampleRateHz,
            bitDepth = rich?.bitDepth,
            channels = rich?.channels
        )
    }

    suspend fun recordPlaybackHistory(mediaItem: MediaItem) {
        if (tokenManager.token.isNullOrBlank()) return
        val songId = mediaItem.mediaId.toIntOrNull() ?: return
        if (songId <= 0) return
        try {
            val api = WebMusicNetwork.createApi(tokenManager)
            val resp = withContext(Dispatchers.IO) { api.recordHistory(songId) }
            if (resp.isSuccessful && historyState.hasLoadedOnce) {
                val rich = resolveRichSong(mediaItem)
                val entry = UserMediaItem(
                    id = songId,
                    scanSourceId = rich?.scanSourceId,
                    parentPath = rich?.parentPath,
                    title = rich?.title,
                    artist = rich?.artist,
                    album = rich?.album,
                    genre = rich?.genre,
                    duration = rich?.duration,
                    totalSeconds = rich?.totalSeconds,
                    filePath = rich?.filePath,
                    coverArt = rich?.coverArt,
                    mediaType = rich?.mediaType ?: "audio",
                    sizeBytes = rich?.sizeBytes,
                    container = rich?.container,
                    audioCodec = rich?.audioCodec,
                    bitrateKbps = rich?.bitrateKbps,
                    sampleRateHz = rich?.sampleRateHz,
                    bitDepth = rich?.bitDepth,
                    channels = rich?.channels
                )
                historyCoordinator.moveOrInsertAtTop(
                    HistoryItem(
                        mediaFileId = songId,
                        playedAt = System.currentTimeMillis().toString(),
                        mediaFile = entry
                    )
                )
            }
        } catch (_: Exception) {
        }
    }

    fun resetOnSessionCleared() {
        activeLibraryJob?.cancel()
        activeLibraryJob = null
        libraryQueryVersion++
        mediaList.clear()
        currentPage = 1
        totalSongs = 0
        hasLoadedAudioLibrary = false
        isLibraryLoading = false
        libraryError = null
        favoriteSongIds = emptySet()
        favoritesCoordinator.reset()
        historyCoordinator.reset()
        playlists.clear()
        playlistsError = null
        videoViewModel.onSessionCleared()
        videoWorkViewModel.onSessionCleared()
        musicDirectoryViewModel.onSessionCleared()
        directoryBrowserViewModel.onSessionCleared()
        discoverViewModel.onSessionCleared()
    }
}

/**
 * 宿主共享状态聚合根（按 认证 / 音频播放 / 视频会话 / 曲库 四大子状态拆分，避免巨型 God State）。
 * 手机端 :app 与电视端 :tv 通过覆写 BaseWebMusicHostActivity.RenderHostContent(host) 消费同一业务底座。
 */
@Stable
class WebMusicHostState(
    val auth: HostAuthState,
    val audio: HostAudioPlaybackState,
    val video: HostVideoSessionState,
    val library: HostLibraryState,
    val onSelectFolderToImport: ((Uri) -> Unit) -> Unit,
    val onSelectFilesToImport: ((List<Uri>) -> Unit) -> Unit
)

@Composable
fun rememberWebMusicHostState(
    tokenManager: TokenManager,
    videoViewModel: VideoViewModel,
    videoWorkViewModel: VideoWorkViewModel,
    musicDirectoryViewModel: MusicDirectoryViewModel,
    directoryBrowserViewModel: DirectoryBrowserViewModel,
    discoverViewModel: DiscoverViewModel,
    updateController: UpdateController,
    audioPlayback: HostAudioPlaybackState,
    oidcCallbackStateProvider: () -> OidcCallbackUiState,
    onOidcCallbackReset: () -> Unit,
    onSelectFolderToImport: ((Uri) -> Unit) -> Unit,
    onSelectFilesToImport: ((List<Uri>) -> Unit) -> Unit,
    enableSharedEffects: Boolean
): WebMusicHostState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val host = remember(tokenManager, videoViewModel, videoWorkViewModel, musicDirectoryViewModel, directoryBrowserViewModel, discoverViewModel, updateController, audioPlayback) {
        val library = HostLibraryState(
            videoViewModel = videoViewModel,
            videoWorkViewModel = videoWorkViewModel,
            musicDirectoryViewModel = musicDirectoryViewModel,
            directoryBrowserViewModel = directoryBrowserViewModel,
            discoverViewModel = discoverViewModel,
            updateController = updateController,
            tokenManager = tokenManager,
            scope = scope,
            context = context
        )
        val video = HostVideoSessionState(
            context = context,
            tokenManager = tokenManager,
            videoViewModel = videoViewModel,
            scope = scope
        )
        val auth = HostAuthState(
            tokenManager = tokenManager,
            oidcCallbackStateProvider = oidcCallbackStateProvider,
            onOidcCallbackReset = onOidcCallbackReset,
            scope = scope,
            context = context,
            onSessionInvalidated = {
                audioPlayback.onClearSession()
                video.dismiss()
                library.resetOnSessionCleared()
            },
            onSessionEstablished = {
                audioPlayback.onClearSession()
                library.resetOnSessionCleared()
                library.loadFavoriteIds()
                library.refreshOfflineSongs()
                videoViewModel.bind(tokenManager, isVideoTabActive = true)
                videoWorkViewModel.bind(tokenManager)
                musicDirectoryViewModel.bind(tokenManager, directoryTabActive = false)
                directoryBrowserViewModel.bind(tokenManager)
                discoverViewModel.bind(tokenManager)
            }
        )
        WebMusicHostState(
            auth = auth,
            audio = audioPlayback,
            video = video,
            library = library,
            onSelectFolderToImport = onSelectFolderToImport,
            onSelectFilesToImport = onSelectFilesToImport
        )
    }

    if (enableSharedEffects) {
        // 全局 401 失效拦截
        LaunchedEffect(host) {
            SessionAuthEvents.unauthorizedEvents.collect {
                host.auth.handleUnauthorized()
            }
        }
        // 启动自动续活滑动过期会话
        LaunchedEffect(host) {
            host.auth.refreshSessionOnStart()
        }
        // 会话或服务器变化时按需绑定 ViewModel 与基础收藏 ID
        LaunchedEffect(host.auth.sessionRevision, host.auth.isAuthenticated, host.auth.activeServerUrl) {
            host.library.videoViewModel.bind(
                host.auth.tokenManager,
                isVideoTabActive = host.auth.isAuthenticated
            )
            host.library.videoWorkViewModel.bind(host.auth.tokenManager)
            host.library.musicDirectoryViewModel.bind(
                host.auth.tokenManager,
                directoryTabActive = false
            )
            host.library.directoryBrowserViewModel.bind(host.auth.tokenManager)
            host.library.discoverViewModel.bind(host.auth.tokenManager)
            if (host.auth.isAuthenticated) {
                host.library.loadFavoriteIds()
                host.library.refreshOfflineSongs()
            }
        }
        // 视频会话活跃时异步补齐完整目录有序选集
        LaunchedEffect(
            host.video.activeContext,
            host.video.activeSong?.id,
            host.auth.isAuthenticated,
            host.auth.activeServerUrl
        ) {
            host.video.hydrateActivePlaylistIfNeeded()
        }
        // 音频播放满 3 秒自动写入最近播放历史
        val activeAudioItem = host.audio.currentMediaItem
        val isAudioPlaying = host.audio.isPlaying
        LaunchedEffect(activeAudioItem?.mediaId, isAudioPlaying, host.auth.isAuthenticated) {
            if (isAudioPlaying && activeAudioItem != null && host.auth.isAuthenticated) {
                val songId = activeAudioItem.mediaId.toIntOrNull()
                if (songId != null && songId > 0) {
                    delay(3000)
                    if (isActive && host.audio.isPlaying &&
                        host.audio.currentMediaItem?.mediaId?.toIntOrNull() == songId
                    ) {
                        host.library.recordPlaybackHistory(activeAudioItem)
                    }
                }
            }
        }
    }

    return host
}
