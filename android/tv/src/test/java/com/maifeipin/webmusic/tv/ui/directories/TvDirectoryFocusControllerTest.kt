package com.maifeipin.webmusic.tv.ui.directories

import com.maifeipin.webmusic.ui.directory.DirectoryRef
import com.maifeipin.webmusic.ui.directory.DirectoryTreeNode
import com.maifeipin.webmusic.ui.directory.VisibleTreeRow
import org.junit.Assert.*
import org.junit.Test

class TvDirectoryFocusControllerTest {

    private fun row(
        sourceId: Int,
        path: String,
        depth: Int,
        hasSubfolders: Boolean,
        isExpanded: Boolean,
        parentKey: String?
    ): VisibleTreeRow {
        val ref = DirectoryRef(sourceId, path, path.ifEmpty { "Source$sourceId" })
        val node = DirectoryTreeNode(
            ref = ref,
            depth = depth,
            isSourceRoot = depth == 0,
            totalCount = 10,
            videoCount = 10,
            audioCount = 0,
            directFileCount = 2,
            directVideoCount = 2,
            directAudioCount = 0,
            subfolderCount = if (hasSubfolders) 2 else 0,
            hasSubfolders = hasSubfolders
        )
        return VisibleTreeRow(
            node = node,
            isExpanded = isExpanded,
            isSelected = false,
            isLoadingChildren = false,
            loadError = null,
            isPinned = false,
            parentNodeKey = parentKey
        )
    }

    @Test
    fun `tree right key expands collapsed parent first and enters content only when already expanded or leaf`() {
        val collapsedParent = row(22, "sharedata", 1, hasSubfolders = true, isExpanded = false, parentKey = "22:")
        assertEquals(
            TvDirectoryKeyAction.ExpandTreeNode("22:sharedata"),
            TvDirectoryFocusRules.onTreeRightKey(collapsedParent)
        )

        val expandedParent = row(22, "sharedata", 1, hasSubfolders = true, isExpanded = true, parentKey = "22:")
        assertEquals(
            TvDirectoryKeyAction.ConfirmAndEnterContent("22:sharedata"),
            TvDirectoryFocusRules.onTreeRightKey(expandedParent)
        )

        val leaf = row(22, "sharedata/movie/hot", 3, hasSubfolders = false, isExpanded = false, parentKey = "22:sharedata/movie")
        assertEquals(
            TvDirectoryKeyAction.ConfirmAndEnterContent("22:sharedata/movie/hot"),
            TvDirectoryFocusRules.onTreeRightKey(leaf)
        )
    }

    @Test
    fun `tree left key collapses expanded node, jumps to parent when collapsed, and opens nav rail at collapsed root`() {
        val expanded = row(22, "sharedata", 1, hasSubfolders = true, isExpanded = true, parentKey = "22:")
        assertEquals(
            TvDirectoryKeyAction.CollapseTreeNode("22:sharedata"),
            TvDirectoryFocusRules.onTreeLeftKey(expanded)
        )

        val collapsedChild = row(22, "sharedata", 1, hasSubfolders = true, isExpanded = false, parentKey = "22:")
        assertEquals(
            TvDirectoryKeyAction.JumpToTreeNode("22:"),
            TvDirectoryFocusRules.onTreeLeftKey(collapsedChild)
        )

        val collapsedRoot = row(22, "", 0, hasSubfolders = true, isExpanded = false, parentKey = null)
        assertEquals(
            TvDirectoryKeyAction.OpenNavRailOverlay,
            TvDirectoryFocusRules.onTreeLeftKey(collapsedRoot)
        )
    }

    @Test
    fun `content body auto-focus restore is strictly blocked while user navigates left tree or overlay is open`() {
        assertFalse(
            TvDirectoryFocusRules.shouldRestoreContentBodyFocus(
                activeZone = TvDirectoryFocusZone.TREE,
                isVideoPlayerActive = false,
                activeOverlay = TvDirectoryOverlay.NONE
            )
        )
        assertFalse(
            TvDirectoryFocusRules.shouldRestoreContentBodyFocus(
                activeZone = TvDirectoryFocusZone.CONTENT_BODY,
                isVideoPlayerActive = true,
                activeOverlay = TvDirectoryOverlay.NONE
            )
        )
        assertFalse(
            TvDirectoryFocusRules.shouldRestoreContentBodyFocus(
                activeZone = TvDirectoryFocusZone.CONTENT_BODY,
                isVideoPlayerActive = false,
                activeOverlay = TvDirectoryOverlay.CONTEXT_MENU
            )
        )
        assertTrue(
            TvDirectoryFocusRules.shouldRestoreContentBodyFocus(
                activeZone = TvDirectoryFocusZone.CONTENT_BODY,
                isVideoPlayerActive = false,
                activeOverlay = TvDirectoryOverlay.NONE
            )
        )
    }

    @Test
    fun `back key handles overlay, search, search-origin return, full-width tree collapse, and normal step-back`() {
        // 1) 浮层优先关闭
        assertEquals(
            TvDirectoryKeyAction.DismissOverlay,
            TvDirectoryFocusRules.onBackPressed(
                activeZone = TvDirectoryFocusZone.CONTENT_BODY,
                activeOverlay = TvDirectoryOverlay.NAV_RAIL,
                isInDirSearchActive = true,
                treeCollapsed = false,
                hasReturnOrigin = true,
                isAtReturnEntryDirectory = true,
                focusedTreeParentKey = "22:",
                canNavigateUpDirectory = true
            )
        )
        // 2) 目录内搜索次优先关闭
        assertEquals(
            TvDirectoryKeyAction.CloseInDirSearch,
            TvDirectoryFocusRules.onBackPressed(
                activeZone = TvDirectoryFocusZone.CONTENT_BODY,
                activeOverlay = TvDirectoryOverlay.NONE,
                isInDirSearchActive = true,
                treeCollapsed = false,
                hasReturnOrigin = true,
                isAtReturnEntryDirectory = true,
                focusedTreeParentKey = "22:",
                canNavigateUpDirectory = true
            )
        )
        // 3) 全局搜索定位入口目录：一键直接回搜索结果
        assertEquals(
            TvDirectoryKeyAction.ReturnToOrigin,
            TvDirectoryFocusRules.onBackPressed(
                activeZone = TvDirectoryFocusZone.CONTENT_BODY,
                activeOverlay = TvDirectoryOverlay.NONE,
                isInDirSearchActive = false,
                treeCollapsed = false,
                hasReturnOrigin = true,
                isAtReturnEntryDirectory = true,
                focusedTreeParentKey = "22:sharedata/movie",
                canNavigateUpDirectory = true
            )
        )
        // 4) 常规双栏模式：内容区按返回先回左侧目录树
        assertEquals(
            TvDirectoryKeyAction.FocusTreeCurrentNode,
            TvDirectoryFocusRules.onBackPressed(
                activeZone = TvDirectoryFocusZone.CONTENT_BODY,
                activeOverlay = TvDirectoryOverlay.NONE,
                isInDirSearchActive = false,
                treeCollapsed = false,
                hasReturnOrigin = false,
                isAtReturnEntryDirectory = false,
                focusedTreeParentKey = "22:sharedata",
                canNavigateUpDirectory = true
            )
        )
        // 5) 目录树收起（全宽浏览）模式：内容区按返回先退上一级目录，根级再开导航
        assertEquals(
            TvDirectoryKeyAction.NavigateUpOneLevel,
            TvDirectoryFocusRules.onBackPressed(
                activeZone = TvDirectoryFocusZone.CONTENT_BODY,
                activeOverlay = TvDirectoryOverlay.NONE,
                isInDirSearchActive = false,
                treeCollapsed = true,
                hasReturnOrigin = false,
                isAtReturnEntryDirectory = false,
                focusedTreeParentKey = null,
                canNavigateUpDirectory = true
            )
        )
        assertEquals(
            TvDirectoryKeyAction.OpenNavRailOverlay,
            TvDirectoryFocusRules.onBackPressed(
                activeZone = TvDirectoryFocusZone.CONTENT_BODY,
                activeOverlay = TvDirectoryOverlay.NONE,
                isInDirSearchActive = false,
                treeCollapsed = true,
                hasReturnOrigin = false,
                isAtReturnEntryDirectory = false,
                focusedTreeParentKey = null,
                canNavigateUpDirectory = false
            )
        )
    }

    @Test
    fun `long press confirm tracker fires once at 500ms and suppresses subsequent KeyUp`() {
        val tracker = TvLongPressConfirmTracker(thresholdMs = 500L)
        assertFalse(tracker.onKeyDown(1000L, isRepeat = false))
        assertFalse(tracker.onKeyDown(1300L, isRepeat = true))
        assertTrue(tracker.onKeyDown(1500L, isRepeat = true))
        // 后续重复按下不重复触发
        assertFalse(tracker.onKeyDown(1600L, isRepeat = true))
        // 松手时必须被吞掉，不得触发短按点击
        assertFalse(tracker.onKeyUp(isCanceled = false))

        // 正常短按释放应返回 true
        assertFalse(tracker.onKeyDown(2000L, isRepeat = false))
        assertTrue(tracker.onKeyUp(isCanceled = false))

        // 被系统取消（FLAG_CANCELED）不得触发点击
        assertFalse(tracker.onKeyDown(3000L, isRepeat = false))
        assertFalse(tracker.onKeyUp(isCanceled = true))
    }

    @Test
    fun `collapsing tree while focused in tree moves focus safely to content body`() {
        assertEquals(
            TvDirectoryFocusZone.CONTENT_BODY,
            TvDirectoryFocusRules.zoneAfterTreeCollapseToggle(TvDirectoryFocusZone.TREE, nowCollapsed = true)
        )
        assertEquals(
            TvDirectoryFocusZone.CONTENT_BODY,
            TvDirectoryFocusRules.zoneAfterTreeCollapseToggle(TvDirectoryFocusZone.CONTENT_BODY, nowCollapsed = false)
        )
    }

    @Test
    fun `tree focus preview is suppressed during content loading, overlay, or right-pane drill-in grace window`() {
        assertFalse(
            TvDirectoryFocusRules.shouldScheduleTreePreview(
                isContentLoading = true,
                activeOverlay = TvDirectoryOverlay.NONE,
                nowMs = 2000L,
                suppressPreviewUntilMs = 0L
            )
        )
        assertFalse(
            TvDirectoryFocusRules.shouldScheduleTreePreview(
                isContentLoading = false,
                activeOverlay = TvDirectoryOverlay.CONTEXT_MENU,
                nowMs = 2000L,
                suppressPreviewUntilMs = 0L
            )
        )
        assertFalse(
            TvDirectoryFocusRules.shouldScheduleTreePreview(
                isContentLoading = false,
                activeOverlay = TvDirectoryOverlay.NONE,
                nowMs = 1500L,
                suppressPreviewUntilMs = 1700L
            )
        )
        assertTrue(
            TvDirectoryFocusRules.shouldScheduleTreePreview(
                isContentLoading = false,
                activeOverlay = TvDirectoryOverlay.NONE,
                nowMs = 1700L,
                suppressPreviewUntilMs = 1700L
            )
        )
    }

    @Test
    fun `discover mode back key closes overlay first, navigates up inside discover, and opens nav rail at root`() {
        assertEquals(
            TvDirectoryKeyAction.DismissOverlay,
            TvDirectoryFocusRules.onDiscoverBackPressed(
                activeOverlay = TvDirectoryOverlay.OPTIONS_SHEET,
                canNavigateBackInDiscover = true
            )
        )
        assertEquals(
            TvDirectoryKeyAction.DismissOverlay,
            TvDirectoryFocusRules.onDiscoverBackPressed(
                activeOverlay = TvDirectoryOverlay.DISCOVER_PINNED_SHEET,
                canNavigateBackInDiscover = false
            )
        )
        assertEquals(
            TvDirectoryKeyAction.NavigateUpOneLevel,
            TvDirectoryFocusRules.onDiscoverBackPressed(
                activeOverlay = TvDirectoryOverlay.NONE,
                canNavigateBackInDiscover = true
            )
        )
        assertEquals(
            TvDirectoryKeyAction.OpenNavRailOverlay,
            TvDirectoryFocusRules.onDiscoverBackPressed(
                activeOverlay = TvDirectoryOverlay.NONE,
                canNavigateBackInDiscover = false
            )
        )
    }
}
