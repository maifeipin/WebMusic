package com.maifeipin.webmusic.tv.ui.focus

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester

/**
 * 可组合的按稳定键管理的子项 FocusRequester 池：
 * 配合 [TvFocusMemory] 在深分页目录（如第 300 集返回 / 搜后直达定位）精确滚动后再恢复遥控器焦点。
 */
class TvItemFocusRegistry {
    private val map = mutableStateMapOf<String, FocusRequester>()

    fun requesterFor(key: String): FocusRequester =
        map.getOrPut(key) { FocusRequester() }

    fun getOrNull(key: String): FocusRequester? = map[key]

    fun clear() {
        map.clear()
    }
}

@Composable
fun rememberTvItemFocusRegistry(): TvItemFocusRegistry = remember { TvItemFocusRegistry() }

/**
 * 列表深分页焦点恢复器：
 * 1. 先按 [TvFocusMemory.resolveRestorePlan] 滚动 LazyList 至目标位置；
 * 2. 等待最多 8 帧直到目标项完成组合挂载；
 * 3. 请求目标项焦点；若失败安全回落至 [fallbackRequester]。
 */
@Composable
fun TvRestoreListFocusEffect(
    restoreToken: Any?,
    listState: LazyListState,
    itemKeys: List<String>,
    snapshot: TvFocusSnapshot?,
    explicitTargetKey: String? = null,
    registry: TvItemFocusRegistry,
    fallbackRequester: FocusRequester,
    enabled: Boolean = true,
    onRestored: (() -> Unit)? = null
) {
    LaunchedEffect(restoreToken, enabled, itemKeys.size, explicitTargetKey) {
        if (!enabled || itemKeys.isEmpty()) return@LaunchedEffect
        val effectiveSnapshot = if (explicitTargetKey != null && explicitTargetKey in itemKeys) {
            val idx = itemKeys.indexOf(explicitTargetKey)
            TvFocusSnapshot(
                routeKey = snapshot?.routeKey ?: "explicit",
                itemKey = explicitTargetKey,
                itemIndex = idx,
                firstVisibleIndex = (idx - 1).coerceAtLeast(0),
                scrollOffset = 0
            )
        } else {
            snapshot
        }
        val plan = TvFocusMemory.resolveRestorePlan(effectiveSnapshot, itemKeys) ?: return@LaunchedEffect
        runCatching { listState.scrollToItem(plan.scrollToIndex, plan.scrollOffset) }
        var focused = false
        val targetKey = plan.targetKey
        if (targetKey != null) {
            repeat(8) {
                withFrameNanos { }
                val req = registry.getOrNull(targetKey)
                if (req != null && runCatching { req.requestFocus() }.isSuccess) {
                    focused = true
                    return@repeat
                }
            }
        }
        if (!focused) {
            withFrameNanos { }
            runCatching { fallbackRequester.requestFocus() }
        }
        onRestored?.invoke()
    }
}

/**
 * 网格深分页焦点恢复器（适用于 2/3/4 列 16:9 视频目录网格，支持第 300 集退出播放器后原地恢复）：
 * 1. 先按 [TvFocusMemory.resolveRestorePlan] 滚动 LazyGrid 至目标格子；
 * 2. 等待最多 8 帧直到目标卡片挂载 FocusRequester；
 * 3. 请求目标卡片焦点；失败时安全回落至 [fallbackRequester]。
 */
@Composable
fun TvRestoreGridFocusEffect(
    restoreToken: Any?,
    gridState: LazyGridState,
    itemKeys: List<String>,
    snapshot: TvFocusSnapshot?,
    explicitTargetKey: String? = null,
    registry: TvItemFocusRegistry,
    fallbackRequester: FocusRequester,
    enabled: Boolean = true,
    onRestored: (() -> Unit)? = null
) {
    LaunchedEffect(restoreToken, enabled, itemKeys.size, explicitTargetKey) {
        if (!enabled || itemKeys.isEmpty()) return@LaunchedEffect
        val effectiveSnapshot = if (explicitTargetKey != null && explicitTargetKey in itemKeys) {
            val idx = itemKeys.indexOf(explicitTargetKey)
            TvFocusSnapshot(
                routeKey = snapshot?.routeKey ?: "explicit",
                itemKey = explicitTargetKey,
                itemIndex = idx,
                firstVisibleIndex = idx,
                scrollOffset = 0
            )
        } else {
            snapshot
        }
        val plan = TvFocusMemory.resolveRestorePlan(effectiveSnapshot, itemKeys) ?: return@LaunchedEffect
        runCatching { gridState.scrollToItem(plan.scrollToIndex, plan.scrollOffset) }
        var focused = false
        val targetKey = plan.targetKey
        if (targetKey != null) {
            repeat(8) {
                withFrameNanos { }
                val req = registry.getOrNull(targetKey)
                if (req != null && runCatching { req.requestFocus() }.isSuccess) {
                    focused = true
                    return@repeat
                }
            }
        }
        if (!focused) {
            withFrameNanos { }
            runCatching { fallbackRequester.requestFocus() }
        }
        onRestored?.invoke()
    }
}
