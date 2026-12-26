package com.maifeipin.webmusic.ui.video

import com.maifeipin.webmusic.ui.directory.DirectoryRef
import org.junit.Assert.*
import org.junit.Test

class VideoNavStackTest {

    @Test
    fun `jumping from search into directory restores query filters and scroll offset on system back`() {
        var stack = VideoNavStack().switchHomeTab(VideoHomeTab.LIST)
        val snapshot = VideoSearchSnapshot(
            query = "超级飞侠",
            selectedCategory = "儿童动画",
            selectedQuality = "1080p",
            firstVisibleItemIndex = 42,
            firstVisibleItemScrollOffset = 128
        )
        val dirRef = DirectoryRef(sourceId = 2, path = "儿童动画/超级飞侠/第十季", displayName = "第十季", sourceName = "家庭NAS")

        // 搜索 -> 定位到第 300 集进入目录
        stack = stack.pushDirectory(
            ref = dirRef,
            highlightMediaId = 300,
            searchSnapshotToPreserve = snapshot
        )
        val currentDir = stack.current as VideoRoute.Directory
        assertEquals(300, currentDir.highlightMediaId)
        assertTrue(currentDir.fromSearch)
        assertTrue(stack.canPop)

        // 系统返回：原路恢复原搜索条件与滚动位置
        stack = stack.pop()
        val restoredHome = stack.current as VideoRoute.Home
        assertEquals(VideoHomeTab.LIST, restoredHome.tab)
        assertEquals(snapshot, restoredHome.restoredSnapshot)
        assertFalse(stack.canPop)
    }

    @Test
    fun `breadcrumb jumps by hierarchy while preserving root return anchor`() {
        val snap = VideoSearchSnapshot(query = "飞侠", firstVisibleItemIndex = 12)
        val s10 = DirectoryRef(1, "儿童动画/超级飞侠/第十季", "第十季", sourceName = "家庭NAS")
        val parent = DirectoryRef(1, "儿童动画/超级飞侠", "超级飞侠", sourceName = "家庭NAS")

        var stack = VideoNavStack()
            .switchHomeTab(VideoHomeTab.LIST)
            .pushDirectory(s10, highlightMediaId = 300, searchSnapshotToPreserve = snap)

        // 点击面包屑跳到父级目录「超级飞侠」
        stack = stack.navigateToBreadcrumb(parent)
        val top = stack.current as VideoRoute.Directory
        assertEquals(parent.stableKey, top.ref.stableKey)

        // 再按系统返回键仍回到栈底搜索页并恢复快照
        stack = stack.pop()
        val home = stack.current as VideoRoute.Home
        assertEquals(VideoHomeTab.LIST, home.tab)
        assertEquals(snap, home.restoredSnapshot)
    }

    @Test
    fun `directory ref builds ordered breadcrumb segments`() {
        val ref = DirectoryRef(
            sourceId = 5,
            path = "影视/儿童动画/超级飞侠第十季",
            displayName = "超级飞侠第十季",
            sourceName = "家庭NAS"
        )
        val segments = ref.breadcrumbSegments()
        assertEquals(listOf("家庭NAS", "影视", "儿童动画", "超级飞侠第十季"), segments.map { it.displayName })
        assertEquals(listOf("", "影视", "影视/儿童动画", "影视/儿童动画/超级飞侠第十季"), segments.map { it.normalizedPath })
        assertTrue(segments.all { it.sourceId == 5 })
    }

    @Test
    fun `source root and legacy path breadcrumb never duplicate source name`() {
        val rootRef = DirectoryRef(
            sourceId = 22,
            path = "",
            displayName = "DSM918-Media",
            sourceName = "DSM918-Media"
        )
        assertEquals(listOf("DSM918-Media"), rootRef.breadcrumbSegments().map { it.displayName })
        assertEquals(listOf(""), rootRef.breadcrumbSegments().map { it.normalizedPath })

        val sharedataRef = DirectoryRef(
            sourceId = 22,
            path = "sharedata/MOVIE",
            displayName = "MOVIE",
            sourceName = "DSM918-Media"
        )
        assertEquals(listOf("DSM918-Media", "sharedata", "MOVIE"), sharedataRef.breadcrumbSegments().map { it.displayName })

        // 历史路径即使 displayName 与 sourceName 同名，也不在子段重复显示源名
        val legacySubRef = DirectoryRef(
            sourceId = 22,
            path = "media",
            displayName = "DSM918-Media",
            sourceName = "DSM918-Media"
        )
        assertEquals(listOf("DSM918-Media", "media"), legacySubRef.breadcrumbSegments().map { it.displayName })
    }
}
