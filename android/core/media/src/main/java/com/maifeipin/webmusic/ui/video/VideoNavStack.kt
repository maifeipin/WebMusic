package com.maifeipin.webmusic.ui.video

import com.maifeipin.webmusic.ui.directory.DirectoryRef

enum class VideoHomeTab {
    DIRECTORY,
    LIST,
    RECENT
}

/**
 * 列表搜索页快照：从全库搜索跳转进某视频所在目录后，系统返回时原样恢复搜索词、筛选条件与滚动位置。
 */
data class VideoSearchSnapshot(
    val query: String = "",
    val selectedCategory: String? = null,
    val selectedQuality: String? = null,
    val selectedFormat: String? = null,
    val sortDescending: Boolean = false,
    val firstVisibleItemIndex: Int = 0,
    val firstVisibleItemScrollOffset: Int = 0
)

sealed class VideoRoute {
    data class Home(
        val tab: VideoHomeTab = VideoHomeTab.DIRECTORY,
        val restoredSnapshot: VideoSearchSnapshot? = null
    ) : VideoRoute()

    data class Directory(
        val ref: DirectoryRef,
        val highlightMediaId: Int? = null,
        val initialRecursive: Boolean = false,
        val fromSearch: Boolean = false
    ) : VideoRoute()
}

/**
 * 不可变导航栈，清晰区分两类返回语义：
 * 1. 系统返回键（pop）：按用户实际访问历史退回（例如 搜索 -> 第十季目录 -> 系统返回直接回到搜索结果并恢复滚动位置）；
 * 2. 点击面包屑（navigateToBreadcrumb）：按物理目录层级跳转，同时保留栈底的 Home/Search 锚点。
 */
data class VideoNavStack(
    val entries: List<VideoRoute> = listOf(VideoRoute.Home(VideoHomeTab.DIRECTORY))
) {
    val current: VideoRoute
        get() = entries.lastOrNull() ?: VideoRoute.Home(VideoHomeTab.DIRECTORY)

    val canPop: Boolean
        get() = entries.size > 1

    fun switchHomeTab(tab: VideoHomeTab): VideoNavStack {
        return VideoNavStack(listOf(VideoRoute.Home(tab = tab)))
    }

    fun pushDirectory(
        ref: DirectoryRef,
        highlightMediaId: Int? = null,
        initialRecursive: Boolean = false,
        searchSnapshotToPreserve: VideoSearchSnapshot? = null
    ): VideoNavStack {
        val base = if (searchSnapshotToPreserve != null && entries.lastOrNull() is VideoRoute.Home) {
            val home = entries.last() as VideoRoute.Home
            entries.dropLast(1) + home.copy(restoredSnapshot = searchSnapshotToPreserve)
        } else {
            entries
        }
        val next = VideoRoute.Directory(
            ref = ref,
            highlightMediaId = highlightMediaId,
            initialRecursive = initialRecursive,
            fromSearch = searchSnapshotToPreserve != null
        )
        // 避免重复连续压入同一个目录且无定位变化
        val last = base.lastOrNull() as? VideoRoute.Directory
        if (last != null && last.ref.stableKey == ref.stableKey && highlightMediaId == null) {
            return VideoNavStack(base)
        }
        return VideoNavStack(base + next)
    }

    /**
     * 点击面包屑中的某个目录段：若栈里已有该目录则直接截断至该层；
     * 否则保留栈底锚点并跳转到该目录，确保继续按系统返回仍可回到首页/搜索页。
     */
    fun navigateToBreadcrumb(targetRef: DirectoryRef): VideoNavStack {
        val existingIdx = entries.indexOfLast {
            it is VideoRoute.Directory && it.ref.stableKey == targetRef.stableKey
        }
        if (existingIdx >= 0) {
            return VideoNavStack(entries.take(existingIdx + 1))
        }
        val rootAnchor = entries.firstOrNull() ?: VideoRoute.Home(VideoHomeTab.DIRECTORY)
        return VideoNavStack(listOf(rootAnchor, VideoRoute.Directory(ref = targetRef)))
    }

    fun navigateToRoot(): VideoNavStack {
        return VideoNavStack(listOf(VideoRoute.Home(VideoHomeTab.DIRECTORY)))
    }

    fun pop(): VideoNavStack {
        if (entries.size <= 1) return this
        return VideoNavStack(entries.dropLast(1))
    }
}
