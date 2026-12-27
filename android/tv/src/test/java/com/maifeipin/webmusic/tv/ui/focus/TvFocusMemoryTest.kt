package com.maifeipin.webmusic.tv.ui.focus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * TV 焦点快照记忆与深分页恢复回归测试（覆盖第 300 集、第 1000 首、删除回落与 LRU 上限）。
 */
class TvFocusMemoryTest {

    @Test
    fun restoreDeepPagedEpisode300_preservesExactIndexAndScrollOffset() {
        val memory = TvFocusMemory()
        val keys = (1..350).map { "ep_$it" }
        val saved = TvFocusSnapshot(
            routeKey = "video_dir:19:children/mickey",
            itemKey = "ep_300",
            itemIndex = 299,
            firstVisibleIndex = 294,
            scrollOffset = 42
        )
        memory.save(saved)

        val plan = TvFocusMemory.resolveRestorePlan(memory.get(saved.routeKey), keys)
        assertNotNull(plan)
        assertEquals(299, plan!!.targetIndex)
        assertEquals("ep_300", plan.targetKey)
        assertEquals(294, plan.scrollToIndex)
        assertEquals(42, plan.scrollOffset)
    }

    @Test
    fun restoreSong1000_followsMovedKeyAfterInsertAtTop() {
        val keys = listOf("song_new") + (1..1000).map { "song_$it" }
        val saved = TvFocusSnapshot(
            routeKey = "music_favorites",
            itemKey = "song_1000",
            itemIndex = 999,
            firstVisibleIndex = 990,
            scrollOffset = 18
        )

        val plan = TvFocusMemory.resolveRestorePlan(saved, keys)
        assertNotNull(plan)
        assertEquals(1000, plan!!.targetIndex)
        assertEquals("song_1000", plan.targetKey)
        // 条目索引已发生位移，滚动位置应直接对齐到最新索引避免焦点不可见
        assertEquals(1000, plan.scrollToIndex)
        assertEquals(0, plan.scrollOffset)
    }

    @Test
    fun restoreAfterItemDeleted_clampsToAdjacentValidIndexWithoutLosingFocus() {
        val keys = listOf("a", "b", "c")
        val saved = TvFocusSnapshot(
            routeKey = "favs",
            itemKey = "deleted_last",
            itemIndex = 5,
            firstVisibleIndex = 2,
            scrollOffset = 30
        )

        val plan = TvFocusMemory.resolveRestorePlan(saved, keys)
        assertNotNull(plan)
        assertEquals(2, plan!!.targetIndex)
        assertEquals("c", plan.targetKey)
    }

    @Test
    fun restoreOnEmptyList_returnsNullSafely() {
        val saved = TvFocusSnapshot("empty", "k1", 0, 0, 0)
        assertNull(TvFocusMemory.resolveRestorePlan(saved, emptyList()))
    }

    @Test
    fun focusMemory_evictsEldestWhenExceedingCapacity() {
        val memory = TvFocusMemory(maxEntries = 2)
        memory.save(TvFocusSnapshot("r1", "k1", 0))
        memory.save(TvFocusSnapshot("r2", "k2", 1))
        // 访问 r1 使其变为最近使用，r2 成为最旧项
        assertNotNull(memory.get("r1"))
        memory.save(TvFocusSnapshot("r3", "k3", 2))

        assertEquals(2, memory.size())
        assertNotNull(memory.get("r1"))
        assertNull(memory.get("r2"))
        assertNotNull(memory.get("r3"))
    }

    @Test
    fun resolveContinueWatchingSnapshot_invalidatesWhenNewerShowsPrepended() {
        val oldSnapshot = TvFocusSnapshot(
            routeKey = "home_continue",
            itemKey = "cw_280372",
            itemIndex = 0,
            firstVisibleIndex = 0,
            scrollOffset = 0
        )
        // 黑镜与七个世界插入头部，阳光下的罪恶从 index 0 后移到 index 3
        val updatedKeys = listOf("cw_280056", "cw_280054", "cw_260001", "cw_280372", "cw_267784")
        assertNull(TvFocusMemory.resolveContinueWatchingSnapshot(oldSnapshot, updatedKeys))

        // 无新增影片插入（用户只是切去音乐再回首页浏览原位置），保留原快照
        val unchangedSnapshot = TvFocusSnapshot(
            routeKey = "home_continue",
            itemKey = "cw_280372",
            itemIndex = 3,
            firstVisibleIndex = 1,
            scrollOffset = 0
        )
        assertEquals(unchangedSnapshot, TvFocusMemory.resolveContinueWatchingSnapshot(unchangedSnapshot, updatedKeys))

        // 用户直接从首页点击第 3 项观看，该项升至 index 0（0 < 3），允许恢复到头部 index 0
        val promotedKeys = listOf("cw_280372", "cw_280056", "cw_280054")
        assertEquals(unchangedSnapshot, TvFocusMemory.resolveContinueWatchingSnapshot(unchangedSnapshot, promotedKeys))
    }
}
