package com.maifeipin.webmusic.ui.mine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 通用分页列表状态快照（用于收藏与播放历史真分页，消除原 100 条硬截断）。
 */
data class PagedListState<T>(
    val items: List<T> = emptyList(),
    val total: Int = 0,
    val currentPage: Int = 0,
    val isInitialLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val error: String? = null,
    val hasLoadedOnce: Boolean = false
) {
    val hasMore: Boolean
        get() = hasLoadedOnce && items.size < total
}

data class PageFetchResult<T>(
    val total: Int,
    val page: Int,
    val items: List<T>
)

/**
 * 本地乐观删除的回滚快照，记录被移除项的原始索引与列表总数，网络失败时原位无损恢复。
 */
data class RemovalSnapshot<T>(
    val removedEntries: List<Pair<Int, T>>,
    val previousTotal: Int
)

/**
 * 可测试的分页加载协调器（阶段 2.2 并发加固）：
 * - 支持首次加载、下拉/主动刷新与触底追加分页；
 * - 动态删除（如取消收藏）后根据当前已加载条数重新对齐服务端分页偏移，彻底消除跳过边界曲目问题；
 * - 翻页合并仅追加「本次网络新返回且未被并发删除」的条目，杜绝翻页期间取消收藏又将已删曲目复活写回末尾；
 * - 乐观删除支持完整快照回滚（原位置、原条目、原总数）；
 * - 支持将新播放曲目置顶（去重移动至第 0 位），保证最近播放实时更新；
 * - 翻页失败保留已加载数据并记录 error，等待用户显式重试（成功后清零 error）。
 */
class PagedCollectionCoordinator<T>(
    private val scope: CoroutineScope,
    private val pageSize: Int = 50,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val keySelector: (T) -> Any,
    private val errorPrefix: String,
    private val fetcher: suspend (page: Int, pageSize: Int) -> PageFetchResult<T>,
    private val readState: () -> PagedListState<T>,
    private val writeState: (PagedListState<T>) -> Unit
) {
    private var queryVersion: Long = 0L
    private var activeJob: Job? = null

    /**
     * 当前分页会话内被本地移除的键集合（在 refresh / reset 时清空，restoreRemoved / moveOrInsertAtTop 时移出）。
     * 用于拦截并发在途分页响应把已取消收藏的曲目重新写回列表。
     */
    private val removedKeysInSession = HashSet<Any>()

    fun reset() {
        queryVersion++
        activeJob?.cancel()
        activeJob = null
        removedKeysInSession.clear()
        writeState(PagedListState())
    }

    fun loadFirstPageIfNeeded() {
        val cur = readState()
        if (cur.hasLoadedOnce || cur.isInitialLoading) return
        refresh()
    }

    fun refresh() {
        val version = ++queryVersion
        activeJob?.cancel()
        removedKeysInSession.clear()
        val cur = readState()
        writeState(
            cur.copy(
                isInitialLoading = true,
                isLoadingMore = false,
                error = null
            )
        )
        activeJob = scope.launch {
            try {
                val res = withContext(ioDispatcher) { fetcher(1, pageSize) }
                if (isActive && version == queryVersion) {
                    val deduped = dedupe(res.items).filter { keySelector(it) !in removedKeysInSession }
                    val adjustedTotal = (res.total - removedKeysInSession.size).coerceAtLeast(deduped.size)
                    writeState(
                        PagedListState(
                            items = deduped,
                            total = adjustedTotal,
                            currentPage = res.page,
                            isInitialLoading = false,
                            isLoadingMore = false,
                            error = null,
                            hasLoadedOnce = true
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && version == queryVersion) {
                    writeState(
                        readState().copy(
                            isInitialLoading = false,
                            isLoadingMore = false,
                            error = "$errorPrefix：${e.message ?: "请检查网络连接"}"
                        )
                    )
                }
            }
        }
    }

    fun loadNextPage() {
        val cur = readState()
        if (cur.isInitialLoading || cur.isLoadingMore || !cur.hasMore) return
        val version = queryVersion
        val startRemovedCount = removedKeysInSession.size
        // 根据当前本地已加载条数反算目标页码，避免取消收藏后跳过边界曲目（如原第 51 首）
        val startPage = (cur.items.size / pageSize) + 1
        writeState(cur.copy(isLoadingMore = true, error = null))
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                var pageToFetch = startPage
                val seenAtStart = cur.items.mapTo(HashSet()) { keySelector(it) }
                val newlyFetched = mutableListOf<T>()
                var resolvedServerTotal = cur.total
                var reachedServerEnd = false
                var lastFetchedPage = startPage
                var hops = 0

                // 若因删除偏移重拉边界页仅补齐少量跨页条目（或全重叠），最多自动顺延补齐一页完整数据
                while (hops < 2) {
                    val res = withContext(ioDispatcher) { fetcher(pageToFetch, pageSize) }
                    if (!isActive || version != queryVersion) return@launch
                    hops++
                    lastFetchedPage = pageToFetch

                    if (res.items.isEmpty()) {
                        reachedServerEnd = true
                        break
                    }

                    for (item in res.items) {
                        val key = keySelector(item)
                        if (key !in removedKeysInSession && seenAtStart.add(key)) {
                            newlyFetched.add(item)
                        }
                    }

                    resolvedServerTotal = res.total
                    val projectedCount = cur.items.size + newlyFetched.size
                    if (projectedCount >= resolvedServerTotal || res.items.size < pageSize) {
                        reachedServerEnd = true
                        break
                    }

                    if (newlyFetched.size < pageSize / 2) {
                        pageToFetch++
                    } else {
                        break
                    }
                }

                if (isActive && version == queryVersion) {
                    val latest = readState()
                    val latestSeen = latest.items.mapTo(HashSet()) { keySelector(it) }
                    // 仅合并本次网络新拉取且未在请求期间被本地删除的条目，绝不复活已被取消收藏的旧条目
                    val safeNewItems = newlyFetched.filter { item ->
                        val key = keySelector(item)
                        key !in removedKeysInSession && latestSeen.add(key)
                    }
                    val finalItems = latest.items + safeNewItems
                    val concurrentDeletions = (removedKeysInSession.size - startRemovedCount).coerceAtLeast(0)
                    val finalTotal = if (reachedServerEnd) {
                        finalItems.size
                    } else {
                        maxOf(resolvedServerTotal - concurrentDeletions, finalItems.size)
                    }
                    writeState(
                        latest.copy(
                            items = finalItems,
                            total = finalTotal,
                            currentPage = lastFetchedPage,
                            isLoadingMore = false,
                            error = null,
                            hasLoadedOnce = true
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && version == queryVersion) {
                    writeState(
                        readState().copy(
                            isLoadingMore = false,
                            error = "$errorPrefix：${e.message ?: "请检查网络连接"}"
                        )
                    )
                }
            }
        }
    }

    fun removeLocalWhere(predicate: (T) -> Boolean) {
        removeLocalReturningSnapshot(predicate)
    }

    /**
     * 乐观移除匹配条目并返回完整恢复快照（原下标、原数据、原总数），同时登记到会话已删键集防止并发分页写回。
     */
    fun removeLocalReturningSnapshot(predicate: (T) -> Boolean): RemovalSnapshot<T>? {
        val cur = readState()
        val removed = mutableListOf<Pair<Int, T>>()
        val kept = ArrayList<T>(cur.items.size)
        cur.items.forEachIndexed { idx, item ->
            if (predicate(item)) {
                removed.add(idx to item)
                removedKeysInSession.add(keySelector(item))
            } else {
                kept.add(item)
            }
        }
        if (removed.isEmpty()) return null
        val snapshot = RemovalSnapshot(removedEntries = removed, previousTotal = cur.total)
        writeState(
            cur.copy(
                items = kept,
                total = (cur.total - removed.size).coerceAtLeast(kept.size)
            )
        )
        return snapshot
    }

    /**
     * 失败回滚：将被乐观移除的条目插回原位置、移出已删屏蔽集并恢复总数，自动防止重复插入。
     */
    fun restoreRemoved(snapshot: RemovalSnapshot<T>) {
        val cur = readState()
        val existingKeys = cur.items.mapTo(HashSet()) { keySelector(it) }
        val restoredList = cur.items.toMutableList()
        var restoredCount = 0
        for ((origIndex, item) in snapshot.removedEntries.sortedBy { it.first }) {
            val key = keySelector(item)
            removedKeysInSession.remove(key)
            if (existingKeys.add(key)) {
                val targetIndex = origIndex.coerceIn(0, restoredList.size)
                restoredList.add(targetIndex, item)
                restoredCount++
            }
        }
        if (restoredCount > 0) {
            writeState(
                cur.copy(
                    items = restoredList,
                    total = maxOf(snapshot.previousTotal, cur.total + restoredCount, restoredList.size)
                )
            )
        }
    }

    /**
     * 实时置顶（用于播放历史）：
     * - 若该曲目已在已加载列表中，直接移至第 0 位并更新条目数据（不重复、总数不变）；
     * - 若不在已加载列表中，插入第 0 位并在已加载过的情况下同步递增总数。
     */
    fun moveOrInsertAtTop(item: T) {
        val cur = readState()
        val targetKey = keySelector(item)
        removedKeysInSession.remove(targetKey)
        val existingIdx = cur.items.indexOfFirst { keySelector(it) == targetKey }
        val updatedList = ArrayList<T>(cur.items.size + 1)
        updatedList.add(item)
        cur.items.forEachIndexed { idx, existing ->
            if (idx != existingIdx) {
                updatedList.add(existing)
            }
        }
        val nextTotal = when {
            !cur.hasLoadedOnce -> cur.total
            existingIdx >= 0 -> maxOf(cur.total, updatedList.size)
            else -> maxOf(cur.total + 1, updatedList.size)
        }
        writeState(
            cur.copy(
                items = updatedList,
                total = nextTotal
            )
        )
    }

    private fun dedupe(list: List<T>): List<T> {
        val seen = HashSet<Any>(list.size)
        return list.filter { seen.add(keySelector(it)) }
    }
}
