package com.maifeipin.webmusic.ui.discover

import com.maifeipin.webmusic.core.directory.PersistedDiscoverState
import com.maifeipin.webmusic.core.network.BackfillPriorityRequest
import com.maifeipin.webmusic.core.network.CreateFileShareRequest
import com.maifeipin.webmusic.core.network.CreateFileShareResponse
import com.maifeipin.webmusic.core.network.DiscoverFileItemDto
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.PreparePlayRequest
import com.maifeipin.webmusic.core.network.PreparePlayResponse
import com.maifeipin.webmusic.core.network.SyncDirectoryRequest
import com.maifeipin.webmusic.core.network.SyncDirectoryResponse
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

interface DiscoverRemoteDataSource {
    suspend fun browse(
        sourceId: Int?,
        path: String,
        sortBy: String,
        sortDirection: String
    ): List<DiscoverFileItemDto>

    suspend fun preparePlay(request: PreparePlayRequest): PreparePlayResponse
    suspend fun syncDirectory(request: SyncDirectoryRequest): SyncDirectoryResponse
    suspend fun boostBackfillPriority(request: BackfillPriorityRequest)
    suspend fun createFileShare(request: CreateFileShareRequest): CreateFileShareResponse
}

class RetrofitDiscoverDataSource(
    private val tokenManagerProvider: () -> TokenManager?
) : DiscoverRemoteDataSource {

    private fun requireApi() = WebMusicNetwork.createApi(
        tokenManagerProvider() ?: throw IllegalStateException("TokenManager 未初始化")
    )

    override suspend fun browse(
        sourceId: Int?,
        path: String,
        sortBy: String,
        sortDirection: String
    ): List<DiscoverFileItemDto> = requireApi().browseLiveFiles(
        sourceId = sourceId,
        path = path,
        sortBy = sortBy,
        sortDirection = sortDirection
    )

    override suspend fun preparePlay(request: PreparePlayRequest): PreparePlayResponse =
        requireApi().preparePlay(request)

    override suspend fun syncDirectory(request: SyncDirectoryRequest): SyncDirectoryResponse =
        requireApi().syncLiveDirectory(request)

    override suspend fun boostBackfillPriority(request: BackfillPriorityRequest) {
        requireApi().boostBackfillPriority(request)
    }

    override suspend fun createFileShare(request: CreateFileShareRequest): CreateFileShareResponse =
        requireApi().createFileShare(request)
}

data class DiscoverUiState(
    val location: DiscoverLocation = DiscoverLocation(),
    val sortMode: DiscoverSortMode = DiscoverSortMode.MODIFIED_DESC,
    val onlyUnindexed: Boolean = false,
    val items: List<DiscoverFileItemDto> = emptyList(),
    val isLoading: Boolean = false,
    val error: String? = null,
    val isSyncing: Boolean = false,
    val preparingPath: String? = null,
    val lastFocusedItemKey: String? = null,
    val statusNotice: String? = null
) {
    val visibleItems: List<DiscoverFileItemDto>
        get() = if (!onlyUnindexed || location.isRootOverview) {
            items
        } else {
            items.filter { it.isDirectory() || (!it.isIndexed() && it.isPlayableMedia()) }
        }
    val videoCount: Int get() = items.count { it.isVideoFile() && !it.isZeroSize }
    val audioCount: Int get() = items.count { it.isAudioFile() && !it.isZeroSize }
    val newUnindexedCount: Int get() = items.count { it.isPlayableMedia() && !it.isIndexed() && !it.isZeroSize }
}

/**
 * 手机与 TV 共享的「发现」协调器：
 * - 实时列举 NAS 授权扫描源文件系统（默认最新修改倒序）；
 * - 跨目录切换立即清空旧目录内容并取消过期请求，彻底防止弱网串页；
 * - 统一通过 prepare-play 按需获得正式稳定 mediaId，绝不维护第二套裸流播放链路；
 * - 支持按需逐集登记（点击 E01 只登记 E01，临近完播/切集再登记下一集），绝不一次性注册 50 集或数千首音频；
 * - 退出有效播放（≥30s）自动静默提优后台回填，且使用配置公网地址安全生成外部分享链接。
 */
class DiscoverCoordinator(
    private val scope: CoroutineScope,
    private val dataSource: DiscoverRemoteDataSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val readState: () -> DiscoverUiState,
    private val writeState: (DiscoverUiState) -> Unit,
    private val onPersistState: (PersistedDiscoverState) -> Unit = {}
) {
    private var loadJob: Job? = null
    private var requestVersion: Long = 0L
    private val historyStack = ArrayDeque<DiscoverLocation>()

    // 追踪当前会话中由「发现」轻量预登记的待回填 mediaId，供退出有效播放(>=30s)提优回填
    private val pendingBackfillMediaIds = LinkedHashSet<Int>()

    val canNavigateBack: Boolean get() = historyStack.isNotEmpty() || !readState().location.isRootOverview

    fun initialize(persisted: PersistedDiscoverState) {
        historyStack.clear()
        val loc = persisted.toLocation()
        writeState(
            readState().copy(
                location = loc,
                sortMode = persisted.sortMode,
                error = null,
                statusNotice = null
            )
        )
        loadLocation(loc, sortMode = persisted.sortMode, clearOldItems = true)
    }

    fun reset() {
        loadJob?.cancel()
        requestVersion++
        historyStack.clear()
        synchronized(pendingBackfillMediaIds) { pendingBackfillMediaIds.clear() }
        writeState(DiscoverUiState())
    }

    fun openLocation(target: DiscoverLocation, pushHistory: Boolean = true) {
        val prev = readState().location
        val same = prev.stableKey == target.stableKey
        if (pushHistory && !same) {
            historyStack.addLast(prev)
            if (historyStack.size > 40) historyStack.removeFirst()
        }
        val sort = readState().sortMode
        writeState(
            readState().copy(
                location = target,
                items = if (same) readState().items else emptyList(),
                error = null,
                statusNotice = null,
                lastFocusedItemKey = if (same) readState().lastFocusedItemKey else null
            )
        )
        persistCurrent()
        loadLocation(target, sortMode = sort, clearOldItems = !same)
    }

    fun openItemDirectory(item: DiscoverFileItemDto) {
        val current = readState().location
        val next = if (item.isSource()) {
            DiscoverLocation(sourceId = item.sourceId, sourceName = item.name, path = "")
        } else {
            DiscoverLocation(
                sourceId = item.sourceId.takeIf { it > 0 } ?: current.sourceId,
                sourceName = current.sourceName,
                path = item.path
            )
        }
        openLocation(next, pushHistory = true)
    }

    fun navigateUpOrBack(): Boolean {
        if (historyStack.isNotEmpty()) {
            val prev = historyStack.removeLast()
            openLocation(prev, pushHistory = false)
            return true
        }
        val parent = readState().location.parentLocation() ?: return false
        openLocation(parent, pushHistory = false)
        return true
    }

    fun refresh() {
        val st = readState()
        loadLocation(st.location, sortMode = st.sortMode, clearOldItems = false)
    }

    fun cycleSortMode() {
        val nextSort = readState().sortMode.next()
        writeState(readState().copy(sortMode = nextSort))
        persistCurrent()
        loadLocation(readState().location, sortMode = nextSort, clearOldItems = false)
    }

    fun setSortMode(mode: DiscoverSortMode) {
        if (readState().sortMode == mode) return
        writeState(readState().copy(sortMode = mode))
        persistCurrent()
        loadLocation(readState().location, sortMode = mode, clearOldItems = false)
    }

    fun updateFocusKey(itemKey: String?) {
        if (readState().lastFocusedItemKey != itemKey) {
            writeState(readState().copy(lastFocusedItemKey = itemKey))
        }
    }

    fun clearStatusNotice() {
        if (readState().statusNotice != null) {
            writeState(readState().copy(statusNotice = null))
        }
    }

    fun toggleOnlyUnindexed() {
        val st = readState()
        writeState(st.copy(onlyUnindexed = !st.onlyUnindexed))
    }

    private fun loadLocation(target: DiscoverLocation, sortMode: DiscoverSortMode, clearOldItems: Boolean) {
        loadJob?.cancel()
        val myVersion = ++requestVersion
        writeState(
            readState().copy(
                isLoading = true,
                error = null,
                items = if (clearOldItems) emptyList() else readState().items
            )
        )
        loadJob = scope.launch {
            try {
                val list = withContext(ioDispatcher) {
                    dataSource.browse(
                        sourceId = target.sourceId,
                        path = target.normalizedPath,
                        sortBy = sortMode.apiSortBy,
                        sortDirection = sortMode.apiSortDirection
                    )
                }
                if (!isActive || myVersion != requestVersion) return@launch
                writeState(
                    readState().copy(
                        items = list,
                        isLoading = false,
                        error = null
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isActive || myVersion != requestVersion) return@launch
                // 若上次记住的子目录已被删/不可达，提示错误并支持回根目录或重试
                writeState(
                    readState().copy(
                        isLoading = false,
                        error = e.message?.takeIf { it.isNotBlank() } ?: "加载 NAS 实时目录失败，请重试"
                    )
                )
            }
        }
    }

    /**
     * 按需单文件快登记（统一获得正式稳定 mediaId，绝不走裸流兜底）：
     * - 拦截 0 字节文件（下载初始化中）；
     * - 登记成功后即时更新列表内对应条目的 mediaId / isPendingMetadata；
     * - 若待回填，记入会话追踪集合，待退出有效播放(≥30s)后提优回填。
     */
    suspend fun prepareSingleFileForPlayback(
        sourceId: Int,
        browsePath: String,
        sizeBytes: Long?
    ): Result<PreparePlayResponse> {
        if (sizeBytes != null && sizeBytes <= 0L) {
            return Result.failure(IllegalStateException("文件大小为 0（可能仍在下载中），暂无法播放"))
        }
        writeState(readState().copy(preparingPath = browsePath))
        return try {
            val resp = withContext(ioDispatcher) {
                dataSource.preparePlay(
                    PreparePlayRequest(
                        sourceId = sourceId,
                        path = browsePath,
                        sizeBytes = sizeBytes
                    )
                )
            }
            val media = resp.media
                ?: return Result.failure(IllegalStateException("服务端未返回有效媒体记录，请重试"))

            if (resp.isPendingMetadata && media.id > 0) {
                synchronized(pendingBackfillMediaIds) { pendingBackfillMediaIds.add(media.id) }
            }

            // 同步刷新当前列表项的已入库标记
            val cur = readState()
            val updatedItems = cur.items.map { item ->
                if (item.sourceId == sourceId && item.path == browsePath) {
                    item.copy(mediaId = media.id, isPendingMetadata = resp.isPendingMetadata)
                } else item
            }
            writeState(cur.copy(items = updatedItems, preparingPath = null))
            Result.success(resp)
        } catch (e: CancellationException) {
            writeState(readState().copy(preparingPath = null))
            throw e
        } catch (e: Exception) {
            writeState(readState().copy(preparingPath = null))
            Result.failure(e)
        }
    }

    /**
     * 按需逐集登记入口（点击 E01 时只登记 E01，其余未入库集以负 ID 占位，切集/临近片尾再单集登记）。
     */
    suspend fun prepareVideoPlaybackPlan(item: DiscoverFileItemDto): Result<DiscoverDeferredPlaylistPlan> {
        val size = item.sizeBytes
        if (item.isZeroSize || (size != null && size <= 0L)) {
            return Result.failure(IllegalStateException("文件大小为 0（可能仍在下载中），暂无法播放"))
        }
        val sid = item.sourceId.takeIf { it > 0 } ?: readState().location.sourceId
            ?: return Result.failure(IllegalStateException("缺少扫描源编号"))

        val prep = prepareSingleFileForPlayback(sid, item.path, item.sizeBytes)
        val media = prep.getOrNull()?.media ?: return Result.failure(prep.exceptionOrNull() ?: IllegalStateException("登记失败"))

        val plan = DiscoverPlaylistPlanner.buildDeferredVideoPlan(
            activeMedia = media,
            activeBrowsePath = item.path,
            directoryItems = readState().items
        )
        return Result.success(plan)
    }

    /**
     * 按需将占位剧集解析为正式已登记 MediaFileDto（仅单集，绝不批量）。
     */
    suspend fun resolveDeferredEpisode(target: DeferredDiscoverMediaTarget): Result<MediaFileDto> {
        val resp = prepareSingleFileForPlayback(target.sourceId, target.browsePath, target.sizeBytes)
        val media = resp.getOrNull()?.media
            ?: return Result.failure(resp.exceptionOrNull() ?: IllegalStateException("下一集登记失败"))
        return Result.success(media)
    }

    /**
     * 音频完整范围播放计划（P1 3.2A.1）：
     * - 彻底解除 240 首硬截断！返回当前目录全部已入库音频完整列表；
     * - 当前点击曲目若未入库，立即通过 prepare-play 按需登记单首并起播；
     * - 其余未入库音频绝不一次性阻塞起播，可配合「同步本目录」分批入库后完整滑动窗口连播。
     */
    suspend fun prepareAudioPlaybackSeed(item: DiscoverFileItemDto): Result<Pair<List<MediaFileDto>, Int>> {
        val size = item.sizeBytes
        if (item.isZeroSize || (size != null && size <= 0L)) {
            return Result.failure(IllegalStateException("音频文件大小为 0，暂无法播放"))
        }
        val sid = item.sourceId.takeIf { it > 0 } ?: readState().location.sourceId
            ?: return Result.failure(IllegalStateException("缺少扫描源编号"))

        val prep = prepareSingleFileForPlayback(sid, item.path, item.sizeBytes)
        val active = prep.getOrNull()?.media
            ?: return Result.failure(prep.exceptionOrNull() ?: IllegalStateException("音频登记失败"))

        val seed = mutableListOf<MediaFileDto>()
        val audioItems = readState().items.filter { it.isAudioFile() && !it.isZeroSize }
        for (a in audioItems) {
            if (a.path == item.path || (a.mediaId != null && a.mediaId == active.id)) {
                seed.add(active)
            } else {
                val id = a.mediaId?.takeIf { it > 0 } ?: continue
                seed.add(
                    MediaFileDto(
                        id = id,
                        filePath = a.path,
                        scanSourceId = a.sourceId,
                        parentPath = a.path.substringBeforeLast('/', ""),
                        title = a.name.substringBeforeLast('.').ifBlank { a.name },
                        artist = null,
                        album = null,
                        genre = null,
                        year = null,
                        duration = null,
                        sizeBytes = a.sizeBytes,
                        fileHash = null,
                        totalSeconds = a.durationSeconds,
                        mediaType = "audio",
                        coverArt = null
                    )
                )
            }
        }
        if (seed.none { it.id == active.id }) {
            seed.add(0, active)
        }
        val startIndex = seed.indexOfFirst { it.id == active.id }.coerceAtLeast(0)
        return Result.success(seed to startIndex)
    }

    /**
     * 退出播放后调用：若属于待回填记录且有效播放 ≥ 30 秒，静默提升后台回填优先级；
     * 短时试播（< 30 秒）不提优，交由服务端定期补偿机制低优先级完成。
     */
    fun notifyPlaybackExited(mediaFileId: Int, playedSeconds: Double) {
        if (mediaFileId <= 0 || playedSeconds < 30.0) return
        val isPending = synchronized(pendingBackfillMediaIds) {
            pendingBackfillMediaIds.remove(mediaFileId)
        }
        if (!isPending) return

        scope.launch(ioDispatcher) {
            runCatching {
                dataSource.boostBackfillPriority(
                    BackfillPriorityRequest(mediaFileId = mediaFileId, playedSeconds = playedSeconds)
                )
            }
        }
    }

    /**
     * 用户主动点击「同步本目录」（P1 3.2A.1 解除前 500 项截断）：
     * 循环分批请求（每批 200 项），直到 hasMore == false，实时汇报进度并输出准确汇总结果。
     */
    fun syncCurrentDirectory(onFinished: ((Result<SyncDirectoryResponse>) -> Unit)? = null) {
        val loc = readState().location
        val sid = loc.sourceId
        if (loc.isRootOverview || sid == null || sid <= 0) return
        if (readState().isSyncing) return

        writeState(readState().copy(isSyncing = true, statusNotice = "正在准备分批同步目录..."))
        scope.launch {
            val result = runCatching {
                var offset = 0
                var totalRegistered = 0
                var totalAlready = 0
                var totalSkipped = 0
                var totalQueued = 0
                var totalMedia = 0
                var processedSoFar = 0
                var safetyBatches = 0

                while (safetyBatches < 200) {
                    safetyBatches++
                    val resp = withContext(ioDispatcher) {
                        dataSource.syncDirectory(
                            SyncDirectoryRequest(
                                sourceId = sid,
                                path = loc.normalizedPath,
                                offset = offset,
                                batchSize = 200
                            )
                        )
                    }
                    totalMedia = resp.totalMediaCount
                    totalRegistered += resp.registeredCount
                    totalAlready += resp.alreadyIndexedCount
                    totalSkipped += resp.skippedCount
                    totalQueued += resp.backfillQueuedCount
                    processedSoFar += resp.processedCount

                    if (resp.hasMore) {
                        writeState(
                            readState().copy(
                                isSyncing = true,
                                statusNotice = "正在分批同步... ($processedSoFar / $totalMedia)"
                            )
                        )
                        offset = if (resp.nextOffset > offset) resp.nextOffset else offset + resp.processedCount.coerceAtLeast(1)
                    } else {
                        break
                    }
                }

                SyncDirectoryResponse(
                    registeredCount = totalRegistered,
                    alreadyIndexedCount = totalAlready,
                    skippedCount = totalSkipped,
                    totalMediaCount = totalMedia,
                    processedCount = processedSoFar,
                    offset = offset,
                    nextOffset = processedSoFar,
                    hasMore = false,
                    backfillQueuedCount = totalQueued
                )
            }
            result.onSuccess { resp ->
                val msg = when {
                    resp.totalMediaCount == 0 -> "本目录暂无可同步的音视频文件"
                    resp.registeredCount > 0 && resp.skippedCount > 0 ->
                        "同步完成：新登记 ${resp.registeredCount}，已有 ${resp.alreadyIndexedCount}，跳过 ${resp.skippedCount}（共 ${resp.totalMediaCount}）"
                    resp.registeredCount > 0 ->
                        "同步完成：新登记 ${resp.registeredCount}，已有 ${resp.alreadyIndexedCount}（共 ${resp.totalMediaCount}），后台正在补全元数据"
                    resp.skippedCount > 0 ->
                        "同步完成：已有 ${resp.alreadyIndexedCount}，跳过 ${resp.skippedCount}（共 ${resp.totalMediaCount}）"
                    else -> "本目录 ${resp.alreadyIndexedCount} 个媒体均已完整入库"
                }
                writeState(readState().copy(isSyncing = false, statusNotice = msg))
                refresh()
            }.onFailure { err ->
                writeState(
                    readState().copy(
                        isSyncing = false,
                        statusNotice = "同步失败：${err.message ?: "请检查网络"}"
                    )
                )
            }
            onFinished?.invoke(result)
        }
    }

    /**
     * 生成带签名的公网文件分享链接（严格使用配置的公网地址，绝不使用局域网 IP）。
     */
    suspend fun createPublicShareLink(
        item: DiscoverFileItemDto,
        expiresInHours: Int,
        configuredPublicServerUrl: String
    ): Result<Pair<String, CreateFileShareResponse>> {
        val sid = item.sourceId.takeIf { it > 0 } ?: readState().location.sourceId
            ?: return Result.failure(IllegalStateException("缺少扫描源编号"))
        if (DiscoverShareLinkBuilder.isPrivateLanHost(configuredPublicServerUrl)) {
            return Result.failure(IllegalStateException("当前配置的服务器地址为内网/局域网地址，外部设备无法访问，请在设置中配置公网 HTTPS 地址"))
        }
        return runCatching {
            val resp = withContext(ioDispatcher) {
                dataSource.createFileShare(
                    CreateFileShareRequest(sourceId = sid, path = item.path, expiresInHours = expiresInHours)
                )
            }
            val url = DiscoverShareLinkBuilder.buildDownloadShareUrl(
                configuredPublicServerUrl = configuredPublicServerUrl,
                sourceId = sid,
                browsePath = item.path,
                shareToken = resp.shareToken
            ).getOrThrow()
            url to resp
        }
    }

    private fun persistCurrent() {
        val st = readState()
        onPersistState(
            PersistedDiscoverState(
                lastSourceId = st.location.sourceId,
                lastSourceName = st.location.sourceName,
                lastPath = st.location.normalizedPath,
                sortMode = st.sortMode
            )
        )
    }
}
