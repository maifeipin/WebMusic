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
    fun ignoresStaleSessionAndStaleLaunchNonceCompletionAfterFastSwitch() {
        val coord = VideoCompletionCoordinator(countdownSeconds = 4)
        val s1 = coord.startEpisodeSession(mediaId = 101, launchNonce = 1)

        // 用户在完播前快速手动切到第 102 集
        val s2 = coord.startEpisodeSession(mediaId = 102, launchNonce = 2)

        // 上一集（101, s1, nonce=1）的异步 EndReached / STATE_ENDED 迟到：必须被彻底拒绝，绝不误标 102 完播或跳过 102！
        val stale = coord.onPlaybackCompleted(
            sessionId = s1,
            mediaId = 101,
            launchNonce = 1,
            nextEpisode = fakeEp(103),
            enableCountdown = true
        )
        assertTrue(stale is VideoCompletionOutcome.IgnoredDuplicate)
        assertFalse("旧集完播回调绝不可误标新集已完成", coord.isSessionCompleted(s2))
        assertNull(coord.countdownState)

        // 同集手动切换内核（launchNonce 升为 3），旧内核（nonce=2）迟到完播同样必须被拒绝
        coord.bindLaunchNonce(s2, launchNonce = 3)
        val staleEngine = coord.onPlaybackCompleted(
            sessionId = s2,
            mediaId = 102,
            launchNonce = 2,
            nextEpisode = fakeEp(103),
            enableCountdown = true
        )
        assertTrue(staleEngine is VideoCompletionOutcome.IgnoredDuplicate)
        assertFalse(coord.isSessionCompleted(s2))
    }

    @Test
    fun lastSecondPlayNowSwitchesOnlyOnce() {
        val coord = VideoCompletionCoordinator(countdownSeconds = 4)
        val s1 = coord.startEpisodeSession(mediaId = 50, launchNonce = 1)
        val ep51 = fakeEp(51)
        coord.onPlaybackCompleted(
            sessionId = s1,
            mediaId = 50,
            launchNonce = 1,
            nextEpisode = ep51,
            enableCountdown = true
        )
        // 倒计时推进至最后 1 秒
        coord.tickCountdown(s1) // 3
        coord.tickCountdown(s1) // 2
        val lastSec = coord.tickCountdown(s1) as CountdownTickOutcome.Ticked
        assertEquals(1, lastSec.state.remainingSeconds)

        // 用户在最后一秒按下「立即播放」
        val chosen = coord.consumePlayNow()
        assertEquals(51, chosen?.id)
        assertNull(coord.countdownState)

        // 即使旧倒计时协程紧接着再 tick 一次或再次调用 consumePlayNow，绝不二次切集
        assertTrue(coord.tickCountdown(s1) is CountdownTickOutcome.IgnoredStale)
        assertNull(coord.consumePlayNow())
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
