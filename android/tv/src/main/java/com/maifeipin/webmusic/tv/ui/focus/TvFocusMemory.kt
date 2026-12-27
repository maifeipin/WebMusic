package com.maifeipin.webmusic.tv.ui.focus

/**
 * 焦点记忆快照（复核强化版）：
 * 同时记录稳定条目键、索引与滚动位置，支持第 300 集 / 第 1000 首等深分页场景精确滚回后再请求焦点。
 */
data class TvFocusSnapshot(
    val routeKey: String,
    val itemKey: String?,
    val itemIndex: Int,
    val firstVisibleIndex: Int = 0,
    val scrollOffset: Int = 0
)

/**
 * 焦点恢复计算结果：优先恢复目标 key 对应索引；若原条目已删除，则平稳回落至相邻合法索引。
 */
data class TvFocusRestorePlan(
    val scrollToIndex: Int,
    val scrollOffset: Int,
    val targetIndex: Int,
    val targetKey: String?
)

/**
 * 跨页面/跨目录焦点记忆仓库（有界容量，LRU 淘汰，纯 Kotlin 易于单测）。
 */
class TvFocusMemory(private val maxEntries: Int = 64) {
    private val map = LinkedHashMap<String, TvFocusSnapshot>(16, 0.75f, true)

    fun save(snapshot: TvFocusSnapshot) {
        if (snapshot.routeKey.isBlank()) return
        map[snapshot.routeKey] = snapshot
        while (map.size > maxEntries) {
            val eldest = map.entries.firstOrNull()?.key ?: break
            map.remove(eldest)
        }
    }

    fun get(routeKey: String): TvFocusSnapshot? = map[routeKey]

    fun remove(routeKey: String) {
        map.remove(routeKey)
    }

    fun clear() {
        map.clear()
    }

    fun size(): Int = map.size

    companion object {
        /**
         * 首页「继续观看」专用快照校验：
         * 当用户从其他页面（如影视详情页）观看了更新的影片后，新记录会按时间倒序插到列表头部，
         * 旧快照的 itemKey 索引会后移（keyMatchIndex > snapshot.itemIndex）。
         * 此时若继续按旧 key 恢复滚动位置，会把最新观看的影片挤到左侧画外；
         * 因此检测到「头部有更新影片插入」时丢弃旧快照并重置回 index 0，保证最新观看永远在最左侧可见。
         */
        fun resolveContinueWatchingSnapshot(
            snapshot: TvFocusSnapshot?,
            currentKeys: List<String>
        ): TvFocusSnapshot? {
            if (snapshot == null || currentKeys.isEmpty()) return null
            val key = snapshot.itemKey ?: return snapshot
            val matchIdx = currentKeys.indexOf(key)
            return if (matchIdx > snapshot.itemIndex) null else snapshot
        }

        /**
         * 给定快照与当前已加载的稳定键列表，解析出滚动与焦点恢复目标：
         * 1. 若列表为空，返回 null（由调用方回落至顶栏或左侧导航，绝不产生焦点击空异常）；
         * 2. 若 itemKey 仍存在，精确落回其当前最新索引（兼容排序或增删造成的位移）；
         * 3. 若 itemKey 已被删除（如取消收藏/移除观看记录），回落至原 itemIndex 夹紧后的相邻项；
         * 4. 同步提供 firstVisibleIndex / scrollOffset 供 LazyList / LazyGrid 先滚到位再 requestFocus。
         */
        fun resolveRestorePlan(
            snapshot: TvFocusSnapshot?,
            currentKeys: List<String>
        ): TvFocusRestorePlan? {
            if (currentKeys.isEmpty()) return null
            if (snapshot == null) {
                return TvFocusRestorePlan(
                    scrollToIndex = 0,
                    scrollOffset = 0,
                    targetIndex = 0,
                    targetKey = currentKeys.first()
                )
            }
            val keyMatchIndex = snapshot.itemKey?.let { key -> currentKeys.indexOf(key) } ?: -1
            val targetIdx = if (keyMatchIndex >= 0) {
                keyMatchIndex
            } else {
                snapshot.itemIndex.coerceIn(0, currentKeys.lastIndex)
            }
            val safeFirstVisible = if (keyMatchIndex >= 0 && keyMatchIndex == snapshot.itemIndex) {
                snapshot.firstVisibleIndex.coerceIn(0, currentKeys.lastIndex)
            } else {
                targetIdx
            }
            val safeOffset = if (safeFirstVisible == snapshot.firstVisibleIndex && keyMatchIndex == snapshot.itemIndex) {
                snapshot.scrollOffset.coerceAtLeast(0)
            } else {
                0
            }
            return TvFocusRestorePlan(
                scrollToIndex = safeFirstVisible,
                scrollOffset = safeOffset,
                targetIndex = targetIdx,
                targetKey = currentKeys[targetIdx]
            )
        }
    }
}
