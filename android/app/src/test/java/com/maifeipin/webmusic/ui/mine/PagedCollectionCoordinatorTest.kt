package com.maifeipin.webmusic.ui.mine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class PagedCollectionCoordinatorTest {

    private data class FakeRow(val id: Int, val label: String)

    @Test
    fun paginatesBeyond100ItemsAcrossMultiplePagesAndStopsAtTotal() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = PagedListState<FakeRow>()
        val totalCount = 125
        val requestedPages = mutableListOf<Int>()

        val coordinator = PagedCollectionCoordinator<FakeRow>(
            scope = scope,
            pageSize = 50,
            ioDispatcher = Dispatchers.Unconfined,
            keySelector = { it.id },
            errorPrefix = "加载失败",
            fetcher = { page, size ->
                requestedPages.add(page)
                val start = (page - 1) * size + 1
                val end = minOf(page * size, totalCount)
                val items = if (start <= end) {
                    (start..end).map { FakeRow(it, "Song $it") }
                } else emptyList()
                PageFetchResult(total = totalCount, page = page, items = items)
            },
            readState = { state },
            writeState = { state = it }
        )

        coordinator.loadFirstPageIfNeeded()
        assertEquals(50, state.items.size)
        assertEquals(125, state.total)
        assertTrue(state.hasMore)

        coordinator.loadNextPage()
        assertEquals(100, state.items.size)
        assertTrue(state.hasMore)

        coordinator.loadNextPage()
        assertEquals(125, state.items.size)
        assertFalse(state.hasMore)
        assertEquals(listOf(1, 2, 3), requestedPages)

        // Reaching total prevents extra requests
        coordinator.loadNextPage()
        assertEquals(listOf(1, 2, 3), requestedPages)

        scope.cancel()
    }

    @Test
    fun deduplicatesOverlappingItemsAcrossPages() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = PagedListState<FakeRow>()

        val coordinator = PagedCollectionCoordinator<FakeRow>(
            scope = scope,
            pageSize = 3,
            ioDispatcher = Dispatchers.Unconfined,
            keySelector = { it.id },
            errorPrefix = "加载失败",
            fetcher = { page, _ ->
                when (page) {
                    1 -> PageFetchResult(5, 1, listOf(FakeRow(1, "A"), FakeRow(2, "B"), FakeRow(3, "C")))
                    2 -> PageFetchResult(5, 2, listOf(FakeRow(3, "C-dup"), FakeRow(4, "D"), FakeRow(5, "E")))
                    else -> PageFetchResult(5, page, emptyList())
                }
            },
            readState = { state },
            writeState = { state = it }
        )

        coordinator.refresh()
        coordinator.loadNextPage()
        assertEquals(listOf(1, 2, 3, 4, 5), state.items.map { it.id })
        assertFalse(state.hasMore)
        scope.cancel()
    }

    @Test
    fun loadNextPageErrorPreservesLoadedItemsAndSupportsRetry() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = PagedListState<FakeRow>()
        val page2Attempts = AtomicInteger(0)

        val coordinator = PagedCollectionCoordinator<FakeRow>(
            scope = scope,
            pageSize = 2,
            ioDispatcher = Dispatchers.Unconfined,
            keySelector = { it.id },
            errorPrefix = "加载收藏失败",
            fetcher = { page, _ ->
                when (page) {
                    1 -> PageFetchResult(4, 1, listOf(FakeRow(1, "A"), FakeRow(2, "B")))
                    2 -> {
                        if (page2Attempts.incrementAndGet() == 1) {
                            throw IOException("timeout")
                        }
                        PageFetchResult(4, 2, listOf(FakeRow(3, "C"), FakeRow(4, "D")))
                    }
                    else -> PageFetchResult(4, page, emptyList())
                }
            },
            readState = { state },
            writeState = { state = it }
        )

        coordinator.refresh()
        assertEquals(2, state.items.size)
        assertNull(state.error)

        // First page-2 attempt fails: page-1 items stay intact, error is set
        coordinator.loadNextPage()
        assertEquals(2, state.items.size)
        assertNotNull(state.error)
        assertTrue(state.error!!.contains("加载收藏失败"))
        assertFalse(state.isLoadingMore)
        assertTrue(state.hasMore)

        // Retry page-2 succeeds cleanly
        coordinator.loadNextPage()
        assertEquals(listOf(1, 2, 3, 4), state.items.map { it.id })
        assertNull(state.error)
        assertFalse(state.hasMore)

        scope.cancel()
    }

    @Test
    fun concurrentRefreshCancelsStalePage2Response() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = PagedListState<FakeRow>()
        val page2Gate = CompletableDeferred<PageFetchResult<FakeRow>>()
        val refreshCount = AtomicInteger(0)

        val coordinator = PagedCollectionCoordinator<FakeRow>(
            scope = scope,
            pageSize = 2,
            ioDispatcher = Dispatchers.Unconfined,
            keySelector = { it.id },
            errorPrefix = "加载失败",
            fetcher = { page, _ ->
                if (page == 1) {
                    val run = refreshCount.incrementAndGet()
                    if (run == 1) {
                        PageFetchResult(4, 1, listOf(FakeRow(1, "Old1"), FakeRow(2, "Old2")))
                    } else {
                        PageFetchResult(2, 1, listOf(FakeRow(10, "New1"), FakeRow(20, "New2")))
                    }
                } else {
                    page2Gate.await()
                }
            },
            readState = { state },
            writeState = { state = it }
        )

        coordinator.refresh()
        assertEquals(listOf(1, 2), state.items.map { it.id })

        // Start page 2 (suspends on gate)
        coordinator.loadNextPage()
        assertTrue(state.isLoadingMore)

        // Trigger a fresh refresh before page 2 resolves
        coordinator.refresh()
        assertEquals(listOf(10, 20), state.items.map { it.id })
        assertFalse(state.isLoadingMore)

        // Even if the stale page 2 resolves late, it must not pollute the refreshed list
        page2Gate.complete(PageFetchResult(4, 2, listOf(FakeRow(3, "Stale3"), FakeRow(4, "Stale4"))))
        assertEquals(listOf(10, 20), state.items.map { it.id })

        scope.cancel()
    }

    @Test
    fun removeLocalWhereUpdatesItemsAndTotalWithoutNegativeCount() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = PagedListState<FakeRow>()

        val coordinator = PagedCollectionCoordinator<FakeRow>(
            scope = scope,
            pageSize = 50,
            ioDispatcher = Dispatchers.Unconfined,
            keySelector = { it.id },
            errorPrefix = "加载失败",
            fetcher = { _, _ ->
                PageFetchResult(10, 1, listOf(FakeRow(1, "A"), FakeRow(2, "B"), FakeRow(3, "C")))
            },
            readState = { state },
            writeState = { state = it }
        )

        coordinator.loadFirstPageIfNeeded()
        assertEquals(10, state.total)

        coordinator.removeLocalWhere { it.id == 2 }
        assertEquals(listOf(1, 3), state.items.map { it.id })
        assertEquals(9, state.total)

        // loadFirstPageIfNeeded does not re-fetch once loaded until reset()
        coordinator.loadFirstPageIfNeeded()
        assertEquals(listOf(1, 3), state.items.map { it.id })

        coordinator.reset()
        assertTrue(state.items.isEmpty())
        assertFalse(state.hasLoadedOnce)

        scope.cancel()
    }

    @Test
    fun unfavoriteThenPaginateBeyond100NeverSkipsBoundaryItems() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = PagedListState<FakeRow>()
        val serverRows = (1..125).map { FakeRow(it, "Fav $it") }.toMutableList()

        val coordinator = PagedCollectionCoordinator<FakeRow>(
            scope = scope,
            pageSize = 50,
            ioDispatcher = Dispatchers.Unconfined,
            keySelector = { it.id },
            errorPrefix = "加载收藏失败",
            fetcher = { page, size ->
                val from = (page - 1) * size
                val slice = if (from < serverRows.size) {
                    serverRows.subList(from, minOf(from + size, serverRows.size)).toList()
                } else emptyList()
                PageFetchResult(total = serverRows.size, page = page, items = slice)
            },
            readState = { state },
            writeState = { state = it }
        )

        // 1. Load page 1: [1..50]
        coordinator.loadFirstPageIfNeeded()
        assertEquals(50, state.items.size)

        // 2. Unfavorite #10, #20, #30 on both local and server (old #51, #52, #53 shift into server page 1!)
        val removedIds = setOf(10, 20, 30)
        for (rid in removedIds) {
            serverRows.removeAll { it.id == rid }
            coordinator.removeLocalReturningSnapshot { it.id == rid }
        }
        assertEquals(47, state.items.size)
        assertEquals(122, state.total)

        // 3. Paginate to the end: every single boundary song (#51, #52, #53) and all remaining songs must be loaded
        while (state.hasMore) {
            coordinator.loadNextPage()
        }

        val expectedIds = (1..125).filter { it !in removedIds }
        assertEquals(expectedIds, state.items.map { it.id })
        assertEquals(122, state.total)
        assertFalse(state.hasMore)

        scope.cancel()
    }

    @Test
    fun unfavoriteFailureRollsBackExactIndexItemAndTotal() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = PagedListState<FakeRow>()

        val coordinator = PagedCollectionCoordinator<FakeRow>(
            scope = scope,
            pageSize = 50,
            ioDispatcher = Dispatchers.Unconfined,
            keySelector = { it.id },
            errorPrefix = "加载收藏失败",
            fetcher = { _, _ ->
                PageFetchResult(10, 1, listOf(FakeRow(1, "A"), FakeRow(2, "B"), FakeRow(3, "C")))
            },
            readState = { state },
            writeState = { state = it }
        )

        coordinator.loadFirstPageIfNeeded()
        val snap = coordinator.removeLocalReturningSnapshot { it.id == 2 }
        assertNotNull(snap)
        assertEquals(listOf(1, 3), state.items.map { it.id })
        assertEquals(9, state.total)

        // Network fails -> restore exact original item at index 1 and total 10
        coordinator.restoreRemoved(snap!!)
        assertEquals(listOf(1, 2, 3), state.items.map { it.id })
        assertEquals(10, state.total)

        scope.cancel()
    }

    @Test
    fun moveOrInsertAtTopUpdatesHistoryRealtimeWithoutDuplicates() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = PagedListState<FakeRow>()

        val coordinator = PagedCollectionCoordinator<FakeRow>(
            scope = scope,
            pageSize = 50,
            ioDispatcher = Dispatchers.Unconfined,
            keySelector = { it.id },
            errorPrefix = "加载播放历史失败",
            fetcher = { _, _ ->
                PageFetchResult(3, 1, listOf(FakeRow(1, "A"), FakeRow(2, "B"), FakeRow(3, "C")))
            },
            readState = { state },
            writeState = { state = it }
        )

        coordinator.loadFirstPageIfNeeded()

        // Replay existing song #3 -> moves to index 0, no duplicate, total unchanged
        coordinator.moveOrInsertAtTop(FakeRow(3, "C-updated"))
        assertEquals(listOf(3, 1, 2), state.items.map { it.id })
        assertEquals("C-updated", state.items.first().label)
        assertEquals(3, state.total)

        // Play brand-new song #99 -> inserted at index 0, total increments to 4
        coordinator.moveOrInsertAtTop(FakeRow(99, "NewSong"))
        assertEquals(listOf(99, 3, 1, 2), state.items.map { it.id })
        assertEquals(4, state.total)

        scope.cancel()
    }

    @Test
    fun unfavoriteDuringInFlightPaginationNeverResurrectsRemovedItem() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var state = PagedListState<FakeRow>()
        val page2Gate = CompletableDeferred<PageFetchResult<FakeRow>>()

        val coordinator = PagedCollectionCoordinator<FakeRow>(
            scope = scope,
            pageSize = 3,
            ioDispatcher = Dispatchers.Unconfined,
            keySelector = { it.id },
            errorPrefix = "加载收藏失败",
            fetcher = { page, _ ->
                when (page) {
                    1 -> PageFetchResult(
                        total = 6,
                        page = 1,
                        items = listOf(FakeRow(1, "S1"), FakeRow(2, "S2"), FakeRow(3, "S3"))
                    )
                    2 -> page2Gate.await()
                    else -> PageFetchResult(total = 6, page = page, items = emptyList())
                }
            },
            readState = { state },
            writeState = { state = it }
        )

        coordinator.loadFirstPageIfNeeded()
        assertEquals(listOf(1, 2, 3), state.items.map { it.id })
        assertEquals(6, state.total)

        // Start loading page 2 (suspends mid-flight)
        coordinator.loadNextPage()
        assertTrue(state.isLoadingMore)

        // While page 2 is in-flight, user unfavorites song #2 (which was inside page 1)
        val snap = coordinator.removeLocalReturningSnapshot { it.id == 2 }
        assertNotNull(snap)
        assertEquals(listOf(1, 3), state.items.map { it.id })
        assertEquals(5, state.total)

        // Now page 2 completes (even including a shifted overlap with #2 or #3):
        // song #2 must NEVER be resurrected at the end of the list!
        page2Gate.complete(
            PageFetchResult(
                total = 6,
                page = 2,
                items = listOf(FakeRow(2, "S2-stale"), FakeRow(4, "S4"), FakeRow(5, "S5"), FakeRow(6, "S6"))
            )
        )

        assertFalse(state.isLoadingMore)
        assertEquals(listOf(1, 3, 4, 5, 6), state.items.map { it.id })
        assertEquals(5, state.total)
        assertFalse(state.items.any { it.id == 2 })

        // If the unfavorite API call later fails, restoreRemoved puts #2 back cleanly at index 1
        coordinator.restoreRemoved(snap!!)
        assertEquals(listOf(1, 2, 3, 4, 5, 6), state.items.map { it.id })
        assertEquals(6, state.total)

        scope.cancel()
    }
}
