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
        var targetFocused = false

        val result = TvFocusRestoreLoop.run(
            maxAttempts = 12,
            awaitFrame = {},
            isTargetFocused = { targetFocused },
            hasUserMovedFocus = { false },
            tryRequestFocus = {
                requestCalls++
                if (requestCalls == 3) {
                    targetFocused = true // 第 3 帧目标条目才完成组合挂载并真正获焦
                    true
                } else {
                    false
                }
            }
        )

        assertTrue(result)
        assertEquals(3, requestCalls)
    }

    @Test
    fun focusRestoreLoop_retriesWhenDialogWindowFocusDelaysConfirmation() = runBlocking {
        var requestCalls = 0
        var targetFocused = false

        val result = TvFocusRestoreLoop.run(
            maxAttempts = 12,
            awaitFrame = {},
            isTargetFocused = { targetFocused },
            hasUserMovedFocus = { false },
            tryRequestFocus = {
                requestCalls++
                // 第 1 帧全屏视频 Dialog 窗口尚未完全归还窗口焦点，requestFocus 不抛异常但未真正获焦；
                // 第 2 帧窗口焦点归还后真实获焦并立即停止重试
                if (requestCalls >= 2) {
                    targetFocused = true
                }
                true
            }
        )

        assertTrue(result)
        assertEquals("Dialog 关闭窗口焦点延迟 1 帧时应重试到真实获焦后立刻中止", 2, requestCalls)
    }

    @Test
    fun itemFocusRegistry_clearsActiveKeyOnBlurForDialogDismiss() {
        val registry = TvItemFocusRegistry()
        registry.markFocused("vid_267292")
        assertEquals("vid_267292", registry.activeFocusedKey)
        val revAfterFocus = registry.focusChangeRevision

        // 打开视频播放 Dialog 时，底页卡片失焦必须清空 activeFocusedKey，避免关闭 Dialog 后误判仍持焦而跳过恢复
        registry.markUnfocused("vid_267292")
        assertEquals(null, registry.activeFocusedKey)
        assertEquals("失焦不应伪造用户移动焦点版本", revAfterFocus, registry.focusChangeRevision)

        // 另一条目已聚焦时，旧条目的迟到失焦回调不得误清当前焦点
        registry.markFocused("vid_267293")
        registry.markUnfocused("vid_267292")
        assertEquals("vid_267293", registry.activeFocusedKey)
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
