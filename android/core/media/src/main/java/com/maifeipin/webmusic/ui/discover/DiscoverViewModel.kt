package com.maifeipin.webmusic.ui.discover

import android.app.Application
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.maifeipin.webmusic.core.directory.DiscoverStateStore
import com.maifeipin.webmusic.core.network.CreateFileShareResponse
import com.maifeipin.webmusic.core.network.DiscoverFileItemDto
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.SyncDirectoryResponse
import com.maifeipin.webmusic.core.network.TokenManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

@Stable
class DiscoverSession(
    val scopeId: String,
    private val scope: CoroutineScope,
    private val stateStore: DiscoverStateStore,
    private val tokenManagerProvider: () -> TokenManager?,
    dataSource: DiscoverRemoteDataSource = RetrofitDiscoverDataSource(tokenManagerProvider),
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    var uiState by mutableStateOf(DiscoverUiState())
        private set

    var hasInitialized by mutableStateOf(false)
        private set

    val coordinator = DiscoverCoordinator(
        scope = scope,
        dataSource = dataSource,
        ioDispatcher = ioDispatcher,
        readState = { uiState },
        writeState = { uiState = it },
        onPersistState = { persisted ->
            val tm = tokenManagerProvider()
            if (tm != null && !tm.token.isNullOrBlank()) {
                stateStore.saveState(tm.serverUrl, tm.username, scopeId, persisted)
            }
        }
    )

    val canNavigateBack: Boolean get() = coordinator.canNavigateBack

    fun ensureInitialized(forceRefresh: Boolean = false) {
        val tm = tokenManagerProvider() ?: return
        if (tm.token.isNullOrBlank()) return
        if (hasInitialized && !forceRefresh && uiState.items.isNotEmpty()) return
        hasInitialized = true
        val persisted = stateStore.loadState(tm.serverUrl, tm.username, scopeId)
        coordinator.initialize(persisted)
    }

    fun resetOnAccountChange() {
        hasInitialized = false
        coordinator.reset()
    }

    fun openLocation(loc: DiscoverLocation, pushHistory: Boolean = true) =
        coordinator.openLocation(loc, pushHistory)

    fun openItemDirectory(item: DiscoverFileItemDto) = coordinator.openItemDirectory(item)

    fun navigateUpOrBack(): Boolean = coordinator.navigateUpOrBack()

    fun refresh() = coordinator.refresh()

    fun cycleSortMode() = coordinator.cycleSortMode()

    fun setSortMode(mode: DiscoverSortMode) = coordinator.setSortMode(mode)

    fun toggleOnlyUnindexed() = coordinator.toggleOnlyUnindexed()

    fun updateFocusKey(key: String?) = coordinator.updateFocusKey(key)

    fun clearStatusNotice() = coordinator.clearStatusNotice()

    suspend fun prepareVideoPlaybackPlan(item: DiscoverFileItemDto): Result<DiscoverDeferredPlaylistPlan> =
        coordinator.prepareVideoPlaybackPlan(item)

    suspend fun resolveDeferredEpisode(target: DeferredDiscoverMediaTarget): Result<MediaFileDto> =
        coordinator.resolveDeferredEpisode(target)

    suspend fun prepareAudioPlaybackSeed(item: DiscoverFileItemDto): Result<Pair<List<MediaFileDto>, Int>> =
        coordinator.prepareAudioPlaybackSeed(item)

    fun notifyPlaybackExited(mediaFileId: Int, playedSeconds: Double) =
        coordinator.notifyPlaybackExited(mediaFileId, playedSeconds)

    fun syncCurrentDirectory(onFinished: ((Result<SyncDirectoryResponse>) -> Unit)? = null) =
        coordinator.syncCurrentDirectory(onFinished)

    suspend fun createPublicShareLink(
        item: DiscoverFileItemDto,
        expiresInHours: Int
    ): Result<Pair<String, CreateFileShareResponse>> {
        val publicUrl = tokenManagerProvider()?.serverUrl.orEmpty()
        return coordinator.createPublicShareLink(item, expiresInHours, publicUrl)
    }
}

class DiscoverViewModel(application: Application) : AndroidViewModel(application) {

    val stateStore: DiscoverStateStore = DiscoverStateStore.create(application)
    private var tokenManager: TokenManager? = null
    private var boundSignature: String? = null

    var pinnedDirectories by mutableStateOf<List<PinnedDiscoverDirectory>>(emptyList())
        private set

    private val sessions = LinkedHashMap<String, DiscoverSession>()

    fun sessionFor(scopeId: String): DiscoverSession =
        sessions.getOrPut(scopeId) {
            DiscoverSession(
                scopeId = scopeId,
                scope = viewModelScope,
                stateStore = stateStore,
                tokenManagerProvider = { tokenManager }
            )
        }

    fun bind(tm: TokenManager) {
        tokenManager = tm
        val sig = "${tm.serverUrl}|${tm.username.orEmpty()}|${tm.token != null}"
        if (boundSignature != sig) {
            boundSignature = sig
            refreshPinned()
            sessions.values.forEach { it.resetOnAccountChange() }
        }
    }

    fun onSessionCleared() {
        boundSignature = null
        pinnedDirectories = emptyList()
        sessions.values.forEach { it.resetOnAccountChange() }
    }

    fun refreshPinned() {
        val tm = tokenManager ?: return
        pinnedDirectories = stateStore.loadPinned(tm.serverUrl, tm.username)
    }

    fun isPinned(loc: DiscoverLocation): Boolean {
        if (loc.isRootOverview) return false
        return pinnedDirectories.any { it.stableKey == loc.stableKey }
    }

    fun togglePin(loc: DiscoverLocation): Boolean {
        val tm = tokenManager ?: return false
        val sid = loc.sourceId ?: return false
        if (loc.isRootOverview) return false
        val current = stateStore.loadPinned(tm.serverUrl, tm.username).toMutableList()
        val existingIdx = current.indexOfFirst { it.stableKey == loc.stableKey }
        val nowPinned = if (existingIdx >= 0) {
            current.removeAt(existingIdx)
            false
        } else {
            current.add(
                0,
                PinnedDiscoverDirectory(
                    sourceId = sid,
                    sourceName = loc.sourceName ?: "扫描源 #$sid",
                    path = loc.normalizedPath,
                    displayName = loc.displayName
                )
            )
            true
        }
        stateStore.savePinned(tm.serverUrl, tm.username, current)
        pinnedDirectories = stateStore.loadPinned(tm.serverUrl, tm.username)
        return nowPinned
    }
}
