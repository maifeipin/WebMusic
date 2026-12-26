package com.maifeipin.webmusic.ui.music

import com.maifeipin.webmusic.core.network.DirectoryNodeDto
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.PagedResult
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

private class FakeAudioDirectoryDataSource : AudioDirectoryRemoteDataSource {
    var onGetDirectories: suspend (path: String?, sourceId: Int?) -> List<DirectoryNodeDto> = { _, _ -> emptyList() }
    var onGetAudioFiles: suspend (
        page: Int,
        pageSize: Int,
        search: String?,
        sourceId: Int?,
        path: String?,
        recursive: Boolean,
        sortDirection: String?
    ) -> PagedResult<MediaFileDto> = { page, pageSize, _, _, _, _, _ ->
        PagedResult(total = 0, page = page, pageSize = pageSize, files = emptyList())
    }

    override suspend fun getAudioDirectories(path: String?, sourceId: Int?): List<DirectoryNodeDto> =
        onGetDirectories(path, sourceId)

    override suspend fun getAudioFiles(
        page: Int,
        pageSize: Int,
        search: String?,
        sourceId: Int?,
        path: String?,
        recursive: Boolean,
        sortDirection: String?
    ): PagedResult<MediaFileDto> = onGetAudioFiles(page, pageSize, search, sourceId, path, recursive, sortDirection)
}

class MusicDirectoryCoordinatorTest {

    private fun sampleSong(id: Int, title: String, mediaType: String = "audio"): MediaFileDto =
        MediaFileDto(
            id = id,
            filePath = "Music/Albums/$title.flac",
            title = title,
            artist = "Artist",
            album = "Album",
            genre = null,
            year = 2024,
            duration = null,
            sizeBytes = 10_000_000L,
            fileHash = "h$id",
            mediaType = mediaType
        )

    private fun sampleFolder(name: String, path: String, sourceId: Int = 5): DirectoryNodeDto =
        DirectoryNodeDto(
            name = name,
            path = path,
            type = "folder",
            count = 12,
            sourceId = sourceId
        )

    @Test
    fun fetchCurrentDirectoryLoadsFoldersAndAudioOnlyExcludingVideos() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val ds = FakeAudioDirectoryDataSource()
        val ref = DirectoryRef(sourceId = 5, path = "Lossless", displayName = "Lossless", sourceName = "NAS-Music")
        var state: AudioDirectoryViewState? = AudioDirectoryViewState(ref = ref)

        ds.onGetDirectories = { _, _ ->
            listOf(
                sampleFolder("Jay Chou", "Lossless/Jay Chou"),
                DirectoryNodeDto(name = "file.flac", path = "Lossless/file.flac", type = "file", sourceId = 5)
            )
        }
        ds.onGetAudioFiles = { _, _, _, _, _, _, _ ->
            PagedResult(
                total = 2,
                page = 1,
                pageSize = 50,
                files = listOf(
                    sampleSong(1, "Track 01", "audio"),
                    sampleSong(2, "Concert MV", "video"),
                    sampleSong(3, "Track 02", "audio")
                )
            )
        }

        val coordinator = MusicDirectoryCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )

        coordinator.fetchCurrentDirectory(state!!)
        assertEquals(1, state!!.subfolders.size)
        assertEquals("Jay Chou", state!!.subfolders.first().name)
        assertEquals(listOf(1, 3), state!!.songs.map { it.id })
        assertNull(state!!.error)
        assertFalse(state!!.isLoading)

        scope.cancel()
    }

    @Test
    fun partialDirectoryApiFailureDoesNotCancelParentScopeAndRetriesCleanly() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val ds = FakeAudioDirectoryDataSource()
        val ref = DirectoryRef(sourceId = 5, path = "Jazz", displayName = "Jazz")
        var state: AudioDirectoryViewState? = AudioDirectoryViewState(ref = ref)
        val attempts = AtomicInteger(0)

        ds.onGetDirectories = { _, _ ->
            if (attempts.incrementAndGet() == 1) throw IOException("network down")
            listOf(sampleFolder("Miles", "Jazz/Miles"))
        }
        ds.onGetAudioFiles = { _, _, _, _, _, _, _ ->
            PagedResult(total = 1, page = 1, pageSize = 50, files = listOf(sampleSong(10, "So What")))
        }

        val coordinator = MusicDirectoryCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )

        coordinator.fetchCurrentDirectory(state!!)
        assertTrue(scope.isActive)
        assertNotNull(state!!.error)
        assertFalse(state!!.isLoading)

        // Retry succeeds cleanly on the same surviving scope
        coordinator.fetchCurrentDirectory(state!!)
        assertNull(state!!.error)
        assertEquals(1, state!!.subfolders.size)
        assertEquals(listOf(10), state!!.songs.map { it.id })

        scope.cancel()
    }

    @Test
    fun rapidSortToggleCancelsStalePage2AndIncrementsScrollToTopEvent() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val ds = FakeAudioDirectoryDataSource()
        val ref = DirectoryRef(sourceId = 5, path = "Pop", displayName = "Pop")
        var state: AudioDirectoryViewState? = AudioDirectoryViewState(ref = ref)
        val stalePage2Gate = CompletableDeferred<PagedResult<MediaFileDto>>()

        ds.onGetAudioFiles = { page, _, _, _, _, _, sortDir ->
            if (sortDir == "asc" && page == 1) {
                PagedResult(4, 1, 2, listOf(sampleSong(1, "A"), sampleSong(2, "B")))
            } else if (sortDir == "asc" && page == 2) {
                stalePage2Gate.await()
            } else {
                PagedResult(2, 1, 2, listOf(sampleSong(9, "Z"), sampleSong(8, "Y")))
            }
        }

        val coordinator = MusicDirectoryCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            pageSize = 2,
            readState = { state },
            writeState = { state = it }
        )

        coordinator.fetchCurrentDirectory(state!!)
        assertEquals(listOf(1, 2), state!!.songs.map { it.id })
        assertEquals(0L, state!!.scrollToTopEventId)

        // Trigger page 2 load (suspends)
        coordinator.loadNextPage()
        assertTrue(state!!.isLoadingMore)

        // Switch sort to descending before page 2 completes
        coordinator.toggleSortOrder()
        assertTrue(state!!.sortDescending)
        assertEquals(1L, state!!.scrollToTopEventId)
        assertEquals(listOf(9, 8), state!!.songs.map { it.id })
        assertFalse(state!!.isLoadingMore)

        // Late arrival from stale asc page 2 must be ignored
        stalePage2Gate.complete(PagedResult(4, 2, 2, listOf(sampleSong(3, "C"), sampleSong(4, "D"))))
        assertEquals(listOf(9, 8), state!!.songs.map { it.id })

        scope.cancel()
    }

    @Test
    fun recursiveToggleAndSearchExitMaintainConsistentState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val ds = FakeAudioDirectoryDataSource()
        val ref = DirectoryRef(sourceId = 5, path = "Rock", displayName = "Rock")
        var state: AudioDirectoryViewState? = AudioDirectoryViewState(ref = ref)
        val recordedCalls = mutableListOf<Pair<Boolean, String?>>()

        ds.onGetAudioFiles = { _, _, search, _, _, recursive, _ ->
            recordedCalls.add(recursive to search)
            PagedResult(1, 1, 50, listOf(sampleSong(100, search ?: "Direct")))
        }

        val coordinator = MusicDirectoryCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            readState = { state },
            writeState = { state = it }
        )

        coordinator.fetchCurrentDirectory(state!!)
        assertEquals(false to null, recordedCalls.last())

        // Directory search automatically forces recursive = true
        coordinator.applySearchQuery("Queen")
        assertEquals(true to "Queen", recordedCalls.last())
        assertEquals(0L, state!!.scrollToTopEventId)

        // Exiting search restores non-recursive direct listing
        coordinator.exitSearch()
        assertEquals("", state!!.searchQuery)
        assertFalse(state!!.searchActive)
        assertEquals(false to null, recordedCalls.last())

        // Explicit recursive toggle increments scrollToTopEventId
        coordinator.toggleRecursive(true)
        assertTrue(state!!.recursive)
        assertEquals(1L, state!!.scrollToTopEventId)
        assertEquals(true to null, recordedCalls.last())

        scope.cancel()
    }

    @Test
    fun audioDirectoryNavStackPushBreadcrumbPopAndClear() {
        val root = DirectoryRef(sourceId = 1, path = "", displayName = "MusicNAS")
        val rock = DirectoryRef(sourceId = 1, path = "Rock", displayName = "Rock")
        val album = DirectoryRef(sourceId = 1, path = "Rock/PinkFloyd", displayName = "PinkFloyd")

        var stack = AudioDirectoryNavStack()
        assertFalse(stack.canPop)
        assertNull(stack.current)

        stack = stack.push(root).push(rock).push(album)
        assertEquals(album, stack.current)
        assertEquals(3, stack.entries.size)

        stack = stack.navigateToBreadcrumb(rock)
        assertEquals(rock, stack.current)
        assertEquals(2, stack.entries.size)

        stack = stack.pop()
        assertEquals(root, stack.current)

        stack = stack.clear()
        assertFalse(stack.canPop)
    }

    @Test
    fun loadNextPageErrorRetainsLoadedSongsAndManualRetryClearsError() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val ds = FakeAudioDirectoryDataSource()
        val ref = DirectoryRef(sourceId = 5, path = "Classical", displayName = "Classical")
        var state: AudioDirectoryViewState? = AudioDirectoryViewState(ref = ref)
        val page2Attempts = AtomicInteger(0)

        ds.onGetAudioFiles = { page, _, _, _, _, _, _ ->
            when (page) {
                1 -> PagedResult(4, 1, 2, listOf(sampleSong(1, "Nocturne 1"), sampleSong(2, "Nocturne 2")))
                2 -> {
                    if (page2Attempts.incrementAndGet() == 1) {
                        throw IOException("weak network")
                    }
                    PagedResult(4, 2, 2, listOf(sampleSong(3, "Nocturne 3"), sampleSong(4, "Nocturne 4")))
                }
                else -> PagedResult(4, page, 2, emptyList())
            }
        }

        val coordinator = MusicDirectoryCoordinator(
            scope = scope,
            dataSource = ds,
            ioDispatcher = Dispatchers.Unconfined,
            pageSize = 2,
            readState = { state },
            writeState = { state = it }
        )

        coordinator.fetchCurrentDirectory(state!!)
        assertEquals(listOf(1, 2), state!!.songs.map { it.id })
        assertNull(state!!.error)

        // Page 2 fails: existing items stay intact, error is populated (UI auto-load stops when error != null)
        coordinator.loadNextPage()
        assertEquals(listOf(1, 2), state!!.songs.map { it.id })
        assertNotNull(state!!.error)
        assertFalse(state!!.isLoadingMore)

        // Manual retry clears error and loads page 2 cleanly
        coordinator.loadNextPage()
        assertNull(state!!.error)
        assertEquals(listOf(1, 2, 3, 4), state!!.songs.map { it.id })
        assertFalse(state!!.hasMore)

        scope.cancel()
    }
}
