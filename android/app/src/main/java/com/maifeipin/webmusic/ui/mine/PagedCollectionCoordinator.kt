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
 * 可测试的分页加载协调器：
 * - 支持首次加载、下拉/主动刷新与触底追加分页；
 * - 通过 queryVersion 防止刷新与翻页并发时旧页回写；
 * - 自动按稳定键去重，避免跨页重复；
 * - 翻页失败保留已加载数据，仅设置错误提示供内联重试。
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
        val nextPage = cur.currentPage + 1
        writeState(cur.copy(isLoadingMore = true, error = null))
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                val res = withContext(ioDispatcher) { fetcher(nextPage, pageSize) }
                if (isActive && version == queryVersion) {
                    val latest = readState()
                    val seen = latest.items.mapTo(HashSet()) { keySelector(it) }
                    val appended = res.items.filter { seen.add(keySelector(it)) }
                    val merged = latest.items + appended
                    // 若服务端返回空页（例如尾部记录被删除），用实际总数收敛，避免死循环触底请求
                    val resolvedTotal = if (res.items.isEmpty()) merged.size else maxOf(res.total, merged.size)
                    writeState(
                        latest.copy(
                            items = merged,
                            total = resolvedTotal,
                            currentPage = nextPage,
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
        val cur = readState()
        val filtered = cur.items.filterNot(predicate)
        val removed = cur.items.size - filtered.size
        if (removed > 0) {
            writeState(
                cur.copy(
                    items = filtered,
                    total = (cur.total - removed).coerceAtLeast(filtered.size)
                )
            )
        }
    }

    private fun dedupe(list: List<T>): List<T> {
        val seen = HashSet<Any>(list.size)
        return list.filter { seen.add(keySelector(it)) }
    }
}
