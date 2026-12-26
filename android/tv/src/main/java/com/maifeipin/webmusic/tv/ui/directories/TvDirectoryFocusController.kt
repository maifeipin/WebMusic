package com.maifeipin.webmusic.tv.ui.directories

import com.maifeipin.webmusic.ui.directory.VisibleTreeRow

/**
 * TV 沉浸式双栏目录浏览器焦点区域定义：
 * 所有焦点流转、返回键逐层回退与防抢焦守卫均由此单一状态机驱动（纯 Kotlin，JVM 单测直验）。
 */
enum class TvDirectoryBrowseMode(val label: String) {
    LIBRARY("目录"),
    DISCOVER("发现")
}

enum class TvDirectoryFocusZone {
    TOP_BAR,
    TREE,
    CONTENT_TOOLBAR,
    CONTENT_BODY
}

enum class TvDirectoryOverlay {
    NONE,
    NAV_RAIL,
    CONTEXT_MENU,
    SEARCH_DIALOG,
    PINNED_SHEET,
    OPTIONS_SHEET,
    DISCOVER_PINNED_SHEET
}

/**
 * 遥控器方向键 / 返回键动作决策结果（无 Compose 副作用，纯数据描述）。
 */
sealed class TvDirectoryKeyAction {
    object None : TvDirectoryKeyAction()
    data class ExpandTreeNode(val nodeKey: String) : TvDirectoryKeyAction()
    data class CollapseTreeNode(val nodeKey: String) : TvDirectoryKeyAction()
    data class JumpToTreeNode(val nodeKey: String) : TvDirectoryKeyAction()
    data class ConfirmAndEnterContent(val nodeKey: String) : TvDirectoryKeyAction()
    object FocusTreeCurrentNode : TvDirectoryKeyAction()
    object FocusContentBody : TvDirectoryKeyAction()
    object OpenNavRailOverlay : TvDirectoryKeyAction()
    object DismissOverlay : TvDirectoryKeyAction()
    object CloseInDirSearch : TvDirectoryKeyAction()
    object NavigateUpOneLevel : TvDirectoryKeyAction()
    object ReturnToOrigin : TvDirectoryKeyAction()
}

/**
 * 遥控器确认键长按识别与松手抑制跟踪器（≥500ms 触发上下文菜单并吞掉后续 KeyUp，防误触发点击）。
 */
class TvLongPressConfirmTracker(
    private val thresholdMs: Long = 500L
) {
    private var downAtMs: Long? = null
    private var triggeredForPress: Boolean = false

    fun onKeyDown(nowMs: Long, isRepeat: Boolean): Boolean {
        if (!isRepeat && downAtMs == null) {
            downAtMs = nowMs
            triggeredForPress = false
            return false
        }
        val started = downAtMs ?: run {
            downAtMs = nowMs
            triggeredForPress = false
            return false
        }
        if (!triggeredForPress && (nowMs - started) >= thresholdMs) {
            triggeredForPress = true
            return true
        }
        return false
    }

    /**
     * 返回 true 表示应执行短按点击；返回 false 表示已消费于长按或被系统取消。
     */
    fun onKeyUp(isCanceled: Boolean): Boolean {
        val wasTriggered = triggeredForPress
        val hadPress = downAtMs != null
        downAtMs = null
        triggeredForPress = false
        if (isCanceled || wasTriggered) return false
        return hadPress
    }

    fun reset() {
        downAtMs = null
        triggeredForPress = false
    }
}

/**
 * TV 目录浏览器纯 Kotlin 焦点与按键路由规则。
 */
object TvDirectoryFocusRules {

    /**
     * 严格防抢焦守卫：
     * 仅当活跃焦点区域在 CONTENT_BODY、未在全屏播放视频且无弹窗遮罩时，
     * 才允许右侧网格/列表执行自动焦点恢复——彻底杜绝左侧目录树防抖预览刷新时抢走左侧焦点！
     */
    fun shouldRestoreContentBodyFocus(
        activeZone: TvDirectoryFocusZone,
        isVideoPlayerActive: Boolean,
        activeOverlay: TvDirectoryOverlay
    ): Boolean = activeZone == TvDirectoryFocusZone.CONTENT_BODY &&
        !isVideoPlayerActive &&
        activeOverlay == TvDirectoryOverlay.NONE

    /**
     * 防止右侧切目录加载瞬间（内容区列表清空换 loading 态）Compose 自动寻焦掠过左侧目录树顶部节点，
     * 进而触发 280ms 预览反杀覆盖刚刚进入的目标目录。
     */
    fun shouldScheduleTreePreview(
        isContentLoading: Boolean,
        activeOverlay: TvDirectoryOverlay,
        nowMs: Long,
        suppressPreviewUntilMs: Long
    ): Boolean = !isContentLoading &&
        activeOverlay == TvDirectoryOverlay.NONE &&
        nowMs >= suppressPreviewUntilMs

    /**
     * 目录树焦点行按【右键】：
     * - 未展开且有子目录 → 原地展开子目录（焦点留在树内，不跳右侧）；
     * - 已展开或叶子目录 → 正式确认选中并切入右侧内容区。
     */
    fun onTreeRightKey(row: VisibleTreeRow): TvDirectoryKeyAction {
        return if (!row.isExpanded && row.node.hasSubfolders) {
            TvDirectoryKeyAction.ExpandTreeNode(row.node.nodeKey)
        } else {
            TvDirectoryKeyAction.ConfirmAndEnterContent(row.node.nodeKey)
        }
    }

    /**
     * 目录树焦点行按【左键】：
     * - 当前节点已展开 → 折叠当前节点（保持焦点稳停在当前节点）；
     * - 当前节点已折叠且有父节点 → 焦点跳至父节点；
     * - 已在折叠的根节点 → 唤出全栏目导航浮层。
     */
    fun onTreeLeftKey(row: VisibleTreeRow): TvDirectoryKeyAction {
        return when {
            row.isExpanded -> TvDirectoryKeyAction.CollapseTreeNode(row.node.nodeKey)
            row.parentNodeKey != null -> TvDirectoryKeyAction.JumpToTreeNode(row.parentNodeKey!!)
            else -> TvDirectoryKeyAction.OpenNavRailOverlay
        }
    }

    /**
     * 右侧内容区第一列（或列表行）按【左键】：
     * - 目录树可见 → 平滑回到左侧目录树当前选中节点；
     * - 目录树已收起（全宽浏览） → 唤出左侧导航浮层，绝不卡死在屏幕左边缘。
     */
    fun onContentBodyLeftBoundary(treeCollapsed: Boolean): TvDirectoryKeyAction {
        return if (!treeCollapsed) {
            TvDirectoryKeyAction.FocusTreeCurrentNode
        } else {
            TvDirectoryKeyAction.OpenNavRailOverlay
        }
    }

    /**
     * 统一系统【返回键】分层回退决策：
     * 1. 任何浮层/弹窗开启 → 关闭浮层；
     * 2. 目录内搜索开启 → 关闭并清空目录内搜索；
     * 3. 由全局搜索/首页/收藏定位进入且位于定位入口目录 → 直接返回原页面并恢复原焦点；
     * 4. 右侧内容区/工具栏 → 若树可见则退回左侧目录树当前节点；若树已收起则优先向上退一级目录，根级再开导航浮层；
     * 5. 左侧目录树 → 若当前聚焦节点非根则跳回父节点；根级再开导航浮层；
     * 6. 顶栏 → 开导航浮层。
     */
    fun onBackPressed(
        activeZone: TvDirectoryFocusZone,
        activeOverlay: TvDirectoryOverlay,
        isInDirSearchActive: Boolean,
        treeCollapsed: Boolean,
        hasReturnOrigin: Boolean,
        isAtReturnEntryDirectory: Boolean,
        focusedTreeParentKey: String?,
        canNavigateUpDirectory: Boolean
    ): TvDirectoryKeyAction {
        if (activeOverlay != TvDirectoryOverlay.NONE) {
            return TvDirectoryKeyAction.DismissOverlay
        }
        if (isInDirSearchActive) {
            return TvDirectoryKeyAction.CloseInDirSearch
        }
        if (hasReturnOrigin && isAtReturnEntryDirectory) {
            return TvDirectoryKeyAction.ReturnToOrigin
        }
        return when (activeZone) {
            TvDirectoryFocusZone.CONTENT_BODY,
            TvDirectoryFocusZone.CONTENT_TOOLBAR -> {
                if (!treeCollapsed) {
                    TvDirectoryKeyAction.FocusTreeCurrentNode
                } else if (canNavigateUpDirectory) {
                    TvDirectoryKeyAction.NavigateUpOneLevel
                } else {
                    TvDirectoryKeyAction.OpenNavRailOverlay
                }
            }
            TvDirectoryFocusZone.TREE -> {
                if (focusedTreeParentKey != null) {
                    TvDirectoryKeyAction.JumpToTreeNode(focusedTreeParentKey)
                } else {
                    TvDirectoryKeyAction.OpenNavRailOverlay
                }
            }
            TvDirectoryFocusZone.TOP_BAR -> TvDirectoryKeyAction.OpenNavRailOverlay
        }
    }

    /**
     * TV「发现」实时浏览模式的返回键决策：
     * 1. 任何浮层开启 → 关闭浮层；
     * 2. 当前不在发现根总览且可退回上一层 → 退回上一层发现目录；
     * 3. 已在发现根总览 → 打开导航侧栏浮层。
     */
    fun onDiscoverBackPressed(
        activeOverlay: TvDirectoryOverlay,
        canNavigateBackInDiscover: Boolean
    ): TvDirectoryKeyAction {
        if (activeOverlay != TvDirectoryOverlay.NONE) {
            return TvDirectoryKeyAction.DismissOverlay
        }
        return if (canNavigateBackInDiscover) {
            TvDirectoryKeyAction.NavigateUpOneLevel
        } else {
            TvDirectoryKeyAction.OpenNavRailOverlay
        }
    }

    /**
     * 切换目录树「收起/展开」后的目标落焦区：
     * - 收起树进入全宽浏览 → 焦点落入右侧内容区（若此前在树内，避免焦点悬空）；
     * - 重新展开树 → 若在全宽内容区可保持在内容区，或通过左键回树。
     */
    fun zoneAfterTreeCollapseToggle(
        previousZone: TvDirectoryFocusZone,
        nowCollapsed: Boolean
    ): TvDirectoryFocusZone {
        return if (nowCollapsed && previousZone == TvDirectoryFocusZone.TREE) {
            TvDirectoryFocusZone.CONTENT_BODY
        } else {
            previousZone
        }
    }
}
