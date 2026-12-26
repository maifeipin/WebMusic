package com.maifeipin.webmusic.tv.ui.focus

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged

/**
 * 目录页面布局索引映射单源真理（纯 Kotlin，JVM 单测直验）：
 * 当目录存在前序分页（如从搜索直达第 300 集）时，Compose LazyGrid / LazyColumn 会在子目录之后、视频之前
 * 插入「加载前面剧集」项（[PREV_PAGE_BANNER_KEY]）。
 * 所有焦点记忆写入（itemIndex）与焦点恢复（layoutKeys）必须统一经由本映射器，杜绝 1 项偏移。
 */
object TvDirectoryLayoutMapper {
    const val PREV_PAGE_BANNER_KEY = "dir_prev_page"

    fun buildLayoutKeys(
        subfolderKeys: List<String>,
        hasPrevPage: Boolean,
        videoKeys: List<String>
    ): List<String> = buildList(subfolderKeys.size + (if (hasPrevPage) 1 else 0) + videoKeys.size) {
        addAll(subfolderKeys)
        if (hasPrevPage) add(PREV_PAGE_BANNER_KEY)
        addAll(videoKeys)
    }

    fun subfolderLayoutIndex(subfolderIndex: Int): Int = subfolderIndex

    fun videoLayoutIndex(
        subfolderCount: Int,
        hasPrevPage: Boolean,
        videoIndex: Int
    ): Int = subfolderCount + (if (hasPrevPage) 1 else 0) + videoIndex
}

/**
 * 纯 Kotlin 可测焦点重试协调器：
 * - 一旦目标已实际获得焦点（[isTargetFocused] == true）立即中止，绝不继续抢焦点；
 * - 若期间用户手动操作遥控器改变了焦点（[hasUserMovedFocus] == true），立即让出控制权，不拉回焦点；
 * - 最多尝试 [maxAttempts] 帧，仅在目标条目尚未挂载或 requestFocus 尚未生效时继续等待下一帧。
 */
internal object TvFocusRestoreLoop {
    suspend fun run(
        maxAttempts: Int = 12,
        awaitFrame: suspend () -> Unit,
        isTargetFocused: () -> Boolean,
        hasUserMovedFocus: () -> Boolean,
        tryRequestFocus: () -> Boolean
    ): Boolean {
        for (attempt in 0 until maxAttempts) {
            awaitFrame()
            if (isTargetFocused()) {
                return true
            }
            if (hasUserMovedFocus()) {
                return true
            }
            val issued = tryRequestFocus()
            if (issued) {
                // 等待一帧确认真实 Compose 焦点已落位：
                // - 常规页面切换：下一帧 isTargetFocused() 立即为 true 并立刻退出，绝不连续抢焦；
                // - VideoPlayerDialog 关闭：Android 窗口焦点可能滞后 1-2 帧返回，未真实落位则继续重试直到获焦。
                awaitFrame()
                if (isTargetFocused() || hasUserMovedFocus()) {
                    return true
                }
            }
        }
        return false
    }
}

/**
 * 可组合的按稳定键管理的子项 FocusRequester 池：
 * 同时记录当前实际获得焦点的 itemKey 与焦点变更版本号，防止恢复逻辑与用户快速遥控操作抢焦点；
 * 失焦（如打开全屏视频 Dialog 窗口）时经由 [markUnfocused] 及时清空，杜绝退出 Dialog 后误判仍持焦。
 */
class TvItemFocusRegistry {
    private val map = mutableStateMapOf<String, FocusRequester>()

    @Volatile
    var activeFocusedKey: String? = null
        private set

    @Volatile
    var focusChangeRevision: Long = 0L
        private set

    fun requesterFor(key: String): FocusRequester =
        map.getOrPut(key) { FocusRequester() }

    fun getOrNull(key: String): FocusRequester? = map[key]

    fun markFocused(key: String) {
        if (activeFocusedKey != key) {
            activeFocusedKey = key
            focusChangeRevision++
        }
    }

    fun markUnfocused(key: String) {
        if (activeFocusedKey == key) {
            activeFocusedKey = null
        }
    }

    fun clear() {
        map.clear()
        activeFocusedKey = null
    }
}

/**
 * 为列表/网格子项统一绑定 [FocusRequester] 与真实获焦/失焦追踪，确保 Dialog 窗口切换后焦点状态准确。
 */
fun Modifier.tvFocusItem(
    registry: TvItemFocusRegistry,
    key: String
): Modifier = this
    .focusRequester(registry.requesterFor(key))
    .onFocusChanged { state ->
        if (state.isFocused || state.hasFocus) {
            registry.markFocused(key)
        } else {
            registry.markUnfocused(key)
        }
    }

@Composable
fun rememberTvItemFocusRegistry(): TvItemFocusRegistry = remember { TvItemFocusRegistry() }

/**
 * 列表深分页焦点恢复器：
 * 1. 先按 [TvFocusMemory.resolveRestorePlan] 滚动 LazyList 至目标真实布局索引；
 * 2. 通过 [TvFocusRestoreLoop] 最多等待 8 帧挂载，一旦聚焦成功或用户主动移动焦点立即 break 退出；
 * 3. 若目标不可达，安全回落至 [fallbackRequester]。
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
        val baselineRevision = registry.focusChangeRevision
        runCatching { listState.scrollToItem(plan.scrollToIndex, plan.scrollOffset) }
        val targetKey = plan.targetKey
        val focused = if (targetKey != null) {
            TvFocusRestoreLoop.run(
                maxAttempts = 12,
                awaitFrame = { withFrameNanos { } },
                isTargetFocused = { registry.activeFocusedKey == targetKey },
                hasUserMovedFocus = {
                    registry.focusChangeRevision != baselineRevision &&
                        registry.activeFocusedKey != null &&
                        registry.activeFocusedKey != targetKey
                },
                tryRequestFocus = {
                    val req = registry.getOrNull(targetKey)
                    req != null && runCatching { req.requestFocus() }.isSuccess
                }
            )
        } else {
            false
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
 * 1. 先按 [TvFocusMemory.resolveRestorePlan] 滚动 LazyGrid 至目标真实布局索引；
 * 2. 通过 [TvFocusRestoreLoop] 最多等待 8 帧挂载，成功后或用户主动移焦后立刻 break，绝不连续抢焦；
 * 3. 若目标不可达，安全回落至 [fallbackRequester]。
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
        val baselineRevision = registry.focusChangeRevision
        runCatching { gridState.scrollToItem(plan.scrollToIndex, plan.scrollOffset) }
        val targetKey = plan.targetKey
        val focused = if (targetKey != null) {
            TvFocusRestoreLoop.run(
                maxAttempts = 12,
                awaitFrame = { withFrameNanos { } },
                isTargetFocused = { registry.activeFocusedKey == targetKey },
                hasUserMovedFocus = {
                    registry.focusChangeRevision != baselineRevision &&
                        registry.activeFocusedKey != null &&
                        registry.activeFocusedKey != targetKey
                },
                tryRequestFocus = {
                    val req = registry.getOrNull(targetKey)
                    req != null && runCatching { req.requestFocus() }.isSuccess
                }
            )
        } else {
            false
        }
        if (!focused) {
            withFrameNanos { }
            runCatching { fallbackRequester.requestFocus() }
        }
        onRestored?.invoke()
    }
}
