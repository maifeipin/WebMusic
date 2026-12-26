package com.maifeipin.webmusic.tv.ui.focus

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阶段 3.1E-2.1 焦点恢复与深分页布局索引回归测试：
 * 1. 验证 TvFocusRestoreLoop 聚焦成功后立刻退出循环，绝不连续 8 帧重复抢焦点；
 * 2. 验证用户手动遥控移焦后立即让出控制权，绝不拉回焦点；
 * 3. 验证存在「加载前面剧集」前序分页项时，第 300 集逻辑键与真实 Compose 布局索引严格对齐，无 1 项偏移；
 * 4. 验证加载前序分页（列表前插 + 取消前序按钮）后仍能精确按 key 对齐第 300 集。
 */
class TvFocusHelpersTest {

    @Test
    fun focusRestoreLoop_stopsImmediatelyOnceRequestIssuedOrFocused() = runBlocking {
        var requestCalls = 0
        var targetFocused = false

        val result = TvFocusRestoreLoop.run(
            maxAttempts = 8,
            awaitFrame = {},
            isTargetFocused = { targetFocused },
            hasUserMovedFocus = { false },
            tryRequestFocus = {
                requestCalls++
                targetFocused = true
                true
            }
        )

        assertTrue(result)
        assertEquals("成功获焦后必须立刻退出循环，绝不重复抢焦 8 帧", 1, requestCalls)
    }

    @Test
    fun focusRestoreLoop_yieldsImmediatelyWhenUserManuallyMovesFocus() = runBlocking {
        var requestCalls = 0
        var frame = 0

        val result = TvFocusRestoreLoop.run(
            maxAttempts = 8,
            awaitFrame = { frame++ },
            isTargetFocused = { false },
            hasUserMovedFocus = { frame >= 2 },
            tryRequestFocus = {
                requestCalls++
                false // 首帧尚未挂载，次帧用户已手动按键移焦
            }
        )

        assertTrue(result)
        assertEquals("检测到用户手动移焦后必须立即让权，不再继续请求焦点", 1, requestCalls)
    }

    @Test
    fun focusRestoreLoop_retriesUntilItemAttachedThenStops() = runBlocking {
        var requestCalls = 0
        var frames = 0

        val result = TvFocusRestoreLoop.run(
            maxAttempts = 8,
            awaitFrame = { frames++ },
            isTargetFocused = { false },
            hasUserMovedFocus = { false },
            tryRequestFocus = {
                requestCalls++
                requestCalls == 3 // 第 3 帧目标条目才完成组合挂载
            }
        )

        assertTrue(result)
        assertEquals(3, requestCalls)
    }

    @Test
    fun focusRestoreLoop_returnsFalseWhenNeverAttached() = runBlocking {
        var requestCalls = 0
        val result = TvFocusRestoreLoop.run(
            maxAttempts = 8,
            awaitFrame = {},
            isTargetFocused = { false },
            hasUserMovedFocus = { false },
            tryRequestFocus = {
                requestCalls++
                false
            }
        )
        assertFalse(result)
        assertEquals(8, requestCalls)
    }

    @Test
    fun directoryLayoutMapper_alignsEpisode300AcrossPrevPageLoadAndBannerRemoval() {
        // 场景 A：从搜索直达第 8 页（第 281..320 集），存在 2 个子目录 + 1 个「加载前面剧集」按钮
        val subfolders = listOf("dir_s1", "dir_s2")
        val page8Videos = (281..320).map { "vid_$it" }
        val keysWithPrev = TvDirectoryLayoutMapper.buildLayoutKeys(
            subfolderKeys = subfolders,
            hasPrevPage = true,
            videoKeys = page8Videos
        )

        val ep300InPage8 = page8Videos.indexOf("vid_300") // 19
        val expectedLayoutIdx = TvDirectoryLayoutMapper.videoLayoutIndex(
            subfolderCount = 2,
            hasPrevPage = true,
            videoIndex = ep300InPage8
        )
        assertEquals(22, expectedLayoutIdx)
        assertEquals("vid_300", keysWithPrev[expectedLayoutIdx])
        assertEquals(TvDirectoryLayoutMapper.PREV_PAGE_BANNER_KEY, keysWithPrev[2])

        val memory = TvFocusMemory()
        val routeKey = "video_dir:19:mickey"
        memory.save(
            TvFocusSnapshot(
                routeKey = routeKey,
                itemKey = "vid_300",
                itemIndex = expectedLayoutIdx,
                firstVisibleIndex = 20,
                scrollOffset = 16
            )
        )

        // 1. 退出播放器原地恢复：严格落回真实布局索引 22（不再偏移成 21！）
        val planBeforePrev = TvFocusMemory.resolveRestorePlan(memory.get(routeKey), keysWithPrev)
        assertNotNull(planBeforePrev)
        assertEquals(22, planBeforePrev!!.targetIndex)
        assertEquals("vid_300", planBeforePrev.targetKey)
        assertEquals(20, planBeforePrev.scrollToIndex)
        assertEquals(16, planBeforePrev.scrollOffset)

        // 场景 B：加载前序分页（第 7 页 241..280 前插），仍有前序按钮
        val page7And8Videos = (241..320).map { "vid_$it" }
        val keysAfterPrevLoad = TvDirectoryLayoutMapper.buildLayoutKeys(
            subfolderKeys = subfolders,
            hasPrevPage = true,
            videoKeys = page7And8Videos
        )
        val planAfterPrev = TvFocusMemory.resolveRestorePlan(memory.get(routeKey), keysAfterPrevLoad)
        assertNotNull(planAfterPrev)
        assertEquals(62, planAfterPrev!!.targetIndex) // 2 + 1 + 59
        assertEquals("vid_300", keysAfterPrevLoad[planAfterPrev.targetIndex])
        assertEquals(62, planAfterPrev.scrollToIndex)

        // 场景 C：继续加载直到第 1 页（hasPrevPage 变为 false，前序按钮消失）
        val fullVideos = (1..320).map { "vid_$it" }
        val keysNoPrev = TvDirectoryLayoutMapper.buildLayoutKeys(
            subfolderKeys = subfolders,
            hasPrevPage = false,
            videoKeys = fullVideos
        )
        val planNoPrev = TvFocusMemory.resolveRestorePlan(memory.get(routeKey), keysNoPrev)
        assertNotNull(planNoPrev)
        assertEquals(301, planNoPrev!!.targetIndex) // 2 + 0 + 299
        assertEquals("vid_300", keysNoPrev[planNoPrev.targetIndex])
    }
}
