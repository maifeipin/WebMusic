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
 * 可测试的分页加载协调器（阶段 2.1 强化）：
 * - 支持首次加载、下拉/主动刷新与触底追加分页；
 * - 动态删除（如取消收藏）后根据当前已加载条数重新对齐服务端分页偏移，彻底消除跳过边界曲目问题；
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

    fun reset() {
        queryVersion++
        activeJob?.cancel()
        activeJob = null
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
                    val deduped = dedupe(res.items)
                    writeState(
                        PagedListState(
                            items = deduped,
                            total = maxOf(res.total, deduped.size),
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
        // 根据当前本地已加载条数反算目标页码，而非盲目 currentPage + 1：
        // 例如取消收藏后 items.size 从 50 降为 49，offset=49 位于服务端第 1 页末尾（原第 51 首前移至此），
        // 重新拉取该边界页去重追加即可无缝补齐原第 51 首，绝不漏项！
        val startPage = (cur.items.size / pageSize) + 1
        writeState(cur.copy(isLoadingMore = true, error = null))
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                var pageToFetch = startPage
                var accumulated = readState().items
                val seen = accumulated.mapTo(HashSet()) { keySelector(it) }
                var totalAddedThisCall = 0
                var resolvedTotal = readState().total
                var lastFetchedPage = startPage
                var hops = 0

                // 若因删除偏移重拉边界页仅补齐少量跨页条目（或全重叠），最多自动顺延补齐一页完整数据
                while (hops < 2) {
                    val res = withContext(ioDispatcher) { fetcher(pageToFetch, pageSize) }
                    if (!isActive || version != queryVersion) return@launch
                    hops++
                    lastFetchedPage = pageToFetch

                    if (res.items.isEmpty()) {
                        resolvedTotal = accumulated.size
                        break
                    }

                    val appended = res.items.filter { seen.add(keySelector(it)) }
                    if (appended.isNotEmpty()) {
                        accumulated = accumulated + appended
                        totalAddedThisCall += appended.size
                    }
                    resolvedTotal = maxOf(res.total, accumulated.size)

                    val reachedServerEnd = accumulated.size >= resolvedTotal || res.items.size < pageSize
                    if (reachedServerEnd) {
                        if (res.items.size < pageSize && accumulated.size < resolvedTotal) {
                            resolvedTotal = accumulated.size
                        }
                        break
                    }

                    // 边界对齐页已补回漏项但新增条数很少时，顺带拉取下一页，避免用户滑到底只看到新增 1~2 首
                    if (totalAddedThisCall < pageSize / 2) {
                        pageToFetch++
                    } else {
                        break
                    }
                }

                if (isActive && version == queryVersion) {
                    val latest = readState()
                    // 合并期间若发生并发本地置顶/删除，以 latest 为基准增量融合
                    val finalItems = if (latest.items.size == cur.items.size) {
                        accumulated
                    } else {
                        val latestSeen = latest.items.mapTo(HashSet()) { keySelector(it) }
                        latest.items + accumulated.filter { latestSeen.add(keySelector(it)) }
                    }
                    writeState(
                        latest.copy(
                            items = finalItems,
                            total = maxOf(resolvedTotal, finalItems.size),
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
     * 乐观移除匹配条目并返回完整恢复快照（原下标、原数据、原总数），用于请求失败时无损回滚。
     */
    fun removeLocalReturningSnapshot(predicate: (T) -> Boolean): RemovalSnapshot<T>? {
        val cur = readState()
        val removed = mutableListOf<Pair<Int, T>>()
        val kept = ArrayList<T>(cur.items.size)
        cur.items.forEachIndexed { idx, item ->
            if (predicate(item)) {
                removed.add(idx to item)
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
     * 失败回滚：将被乐观移除的条目插回原位置并恢复总数，自动防止重复插入。
     */
    fun restoreRemoved(snapshot: RemovalSnapshot<T>) {
        val cur = readState()
        val existingKeys = cur.items.mapTo(HashSet()) { keySelector(it) }
        val restoredList = cur.items.toMutableList()
        var restoredCount = 0
        for ((origIndex, item) in snapshot.removedEntries.sortedBy { it.first }) {
            if (existingKeys.add(keySelector(item))) {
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
