package com.maifeipin.webmusic.ui.video.player

import com.maifeipin.webmusic.core.network.MediaFileDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 双内核统一完播与 4 秒连播倒计时回归测试：
 * 验证幂等防抖（绝不连跳两集）、防退出覆盖 COMPLETED、以及手动切集/取消/重播时旧倒计时完全失效。
 */
class VideoCompletionCoordinatorTest {

    private fun fakeEp(id: Int) = MediaFileDto(
        id = id,
        filePath = "/video/ep_$id.mp4",
        title = "第 ${id} 集",
        artist = null,
        album = "测试合集",
        genre = null,
        year = null,
        duration = "20:00",
        sizeBytes = 100_000_000L,
        fileHash = "hash_$id",
        mediaType = "video"
    )

    @Test
    fun ignoresDuplicateCompletionAndProtectsCompletedStatus() {
        val coord = VideoCompletionCoordinator(countdownSeconds = 4)
        val ep1 = fakeEp(1)
        val ep2 = fakeEp(2)
        val s1 = coord.startEpisodeSession(ep1.id)

        val first = coord.onPlaybackCompleted(s1, nextEpisode = ep2, enableCountdown = true)
        assertTrue(first is VideoCompletionOutcome.StartCountdown)
        assertEquals(4, (first as VideoCompletionOutcome.StartCountdown).state.remainingSeconds)
        assertTrue(coord.isSessionCompleted(s1))

        // 同一集第二次收到完播信号（如底层重复回调）：必须幂等忽略，绝不切两集
        val second = coord.onPlaybackCompleted(s1, nextEpisode = ep2, enableCountdown = true)
        assertTrue(second is VideoCompletionOutcome.IgnoredDuplicate)
    }

    @Test
    fun countdownTicksFourSecondsThenElapsesAndManualSwitchInvalidatesOldTimer() {
        val coord = VideoCompletionCoordinator(countdownSeconds = 4)
        val s1 = coord.startEpisodeSession(10)
        val ep11 = fakeEp(11)
        coord.onPlaybackCompleted(s1, nextEpisode = ep11, enableCountdown = true)

        // 3 步倒数：4 -> 3 -> 2 -> 1 -> Elapsed
        assertEquals(3, (coord.tickCountdown(s1) as CountdownTickOutcome.Ticked).state.remainingSeconds)
        assertEquals(2, (coord.tickCountdown(s1) as CountdownTickOutcome.Ticked).state.remainingSeconds)
        assertEquals(1, (coord.tickCountdown(s1) as CountdownTickOutcome.Ticked).state.remainingSeconds)
        val elapsed = coord.tickCountdown(s1)
        assertTrue(elapsed is CountdownTickOutcome.Elapsed)
        assertEquals(11, (elapsed as CountdownTickOutcome.Elapsed).targetEpisode.id)
        assertNull(coord.countdownState)

        // 模拟手动切集后旧会话倒计时回调仍延迟到达：必须彻底忽略
        val s2 = coord.startEpisodeSession(20)
        coord.onPlaybackCompleted(s2, nextEpisode = fakeEp(21), enableCountdown = true)
        val s3 = coord.startEpisodeSession(30) // 手动切到第 30 集
        assertNull(coord.countdownState)
        assertFalse(coord.isSessionCompleted(s3))
        assertTrue(coord.tickCountdown(s2) is CountdownTickOutcome.IgnoredStale)
    }

    @Test
    fun cancelAndReplayBehaveCleanly() {
        val coord = VideoCompletionCoordinator(countdownSeconds = 4)
        val s1 = coord.startEpisodeSession(1)
        coord.onPlaybackCompleted(s1, nextEpisode = fakeEp(2), enableCountdown = true)

        // 取消倒计时：不切集，但仍保持已完成状态防止退出时覆盖 COMPLETED
        coord.cancelCountdown()
        assertNull(coord.countdownState)
        assertTrue(coord.isSessionCompleted(s1))

        // 用户选择重播本集：清空已完成标记，允许再次正常播完
        coord.resetCompletionForReplay()
        assertFalse(coord.isSessionCompleted(s1))
    }
}
