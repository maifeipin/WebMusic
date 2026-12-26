package com.maifeipin.webmusic.tv.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/**
 * 阶段 3.1E-3 TV 播放器遥控交互控制器全量回归测试：
 * 1. TvRemoteSeekController：短按松键一次提交 ±10s；长按按持续时间加速（10→20→30→60s/s）且松手一次提交；失焦取消；
 * 2. TvLockUnlockController：800ms 长按确认解锁 + 1.5s 内 3 次返回解锁；
 * 3. TvPlayerHudMath：5 秒自动隐藏规则、倍速预计结束时间、未知诊断值显式输出。
 */
class TvPlayerControllersTest {

    @Test
    fun remoteSeek_shortPressCommitsExactlyTenSecondsOnceOnKeyUp() {
        val ctrl = TvRemoteSeekController()
        val duration = 30 * 60_000L // 30 分钟
        val startPos = 10 * 60_000L // 10:00

        // KeyDown 仅进入预览，不提交 Seek
        val down = ctrl.onKeyDown(TvSeekDirection.FORWARD, startPos, duration, nowMs = 1_000L)
        assertTrue(down.isActive)
        assertEquals(startPos + 10_000L, down.previewPositionMs)
        assertFalse(down.isLongPress)

        // 短按在 200ms 后松键：一次提交 +10 秒（不会叠加两次 +10 秒）
        val committed = ctrl.onKeyUp(nowMs = 1_200L)
        assertEquals(startPos + 10_000L, committed)
        assertFalse(ctrl.state.isActive)
        assertNull(ctrl.onKeyUp(nowMs = 1_250L))
    }

    @Test
    fun remoteSeek_longPressAcceleratesByElapsedTimeRegardlessOfRepeatRate() {
        val fastRepeat = TvRemoteSeekController()
        val slowRepeat = TvRemoteSeekController()
        val duration = 2 * 3600_000L // 2 小时
        val start = 300_000L

        fastRepeat.onKeyDown(TvSeekDirection.FORWARD, start, duration, nowMs = 0L)
        slowRepeat.onKeyDown(TvSeekDirection.FORWARD, start, duration, nowMs = 0L)

        // 模拟高频遥控器每 50ms 触发一次重复事件，持续 6500ms
        var t = 50L
        while (t <= 6_500L) {
            fastRepeat.onHoldTick(t)
            t += 50L
        }
        // 模拟低频遥控器仅在关键时间点触发
        for (ts in listOf(350L, 2_000L, 4_000L, 6_000L, 6_500L)) {
            slowRepeat.onHoldTick(ts)
        }

        assertEquals(60, fastRepeat.state.speedTierSecPerSec)
        assertEquals(60, slowRepeat.state.speedTierSecPerSec)
        val fastCommit = fastRepeat.onKeyUp(6_500L)!!
        val slowCommit = slowRepeat.onKeyUp(6_500L)!!
        // 加速严格按持续时间计算：两台不同重复频率的遥控器提交位置基本一致（偏差 <= 3 秒）
        assertTrue(
            "按时间加速应与遥控器重复频率解耦：fast=$fastCommit slow=$slowCommit",
            kotlin.math.abs(fastCommit - slowCommit) <= 3_000L
        )
        assertTrue("长按 6.5 秒应明显快进超过 120 秒", fastCommit - start >= 120_000L)
    }

    @Test
    fun remoteSeek_cancelOnWindowFocusLostDiscardsPreviewAndClampsBounds() {
        val ctrl = TvRemoteSeekController()
        ctrl.onKeyDown(TvSeekDirection.BACKWARD, currentPositionMs = 3_000L, durationMs = 60_000L, nowMs = 100L)
        assertEquals(0L, ctrl.state.previewPositionMs) // 不会小于 0

        ctrl.cancel()
        assertFalse(ctrl.state.isActive)
        assertNull("窗口失焦取消后松键不得提交 Seek", ctrl.onKeyUp(nowMs = 200L))

        // 模拟长按方向键期间按 HOME：Android InputDispatcher 在窗口失焦前先下发 FLAG_CANCELED KeyUp，必须丢弃不得提交 Seek
        ctrl.onKeyDown(TvSeekDirection.FORWARD, currentPositionMs = 10_000L, durationMs = 600_000L, nowMs = 1_000L)
        ctrl.onHoldTick(nowMs = 2_500L)
        assertTrue(ctrl.state.isActive)
        assertNull("FLAG_CANCELED KeyUp 必须丢弃预览绝不提交残留 Seek", ctrl.onKeyUp(nowMs = 2_600L, isCanceled = true))
        assertFalse(ctrl.state.isActive)
    }

    @Test
    fun lockUnlock_okLongPress800msAndTripleBackWithin1500ms() {
        val lock = TvLockUnlockController()

        // 按住 500ms 松开不解锁
        lock.onOkKeyDown(1_000L)
        val mid = lock.updateOkHold(1_500L)
        assertFalse(mid.unlocked)
        assertEquals(0.625f, mid.progressFraction, 0.01f)
        lock.onOkKeyUp()

        // 按住满 800ms 立即解锁，并启动后续按键序列保护（模拟用户持续按住 3 秒再松手）
        lock.onOkKeyDown(2_000L)
        val done = lock.updateOkHold(2_800L)
        assertTrue(done.unlocked)
        assertEquals(1f, done.progressFraction, 0.001f)
        assertTrue(lock.isSuppressingConfirmSequence)

        // 持续按住至 3 秒期间产生的硬件 repeat KeyDown 必须全部被吞掉，不得触发误暂停
        assertTrue(lock.consumePostUnlockConfirmEvent(isDown = true, isUp = false))
        assertTrue(lock.consumePostUnlockConfirmEvent(isDown = true, isUp = false))
        // 3 秒后最终松手 KeyUp 也必须被吞掉，并解除抑制让下一次正常点击生效
        assertTrue(lock.consumePostUnlockConfirmEvent(isDown = false, isUp = true))
        assertFalse(lock.isSuppressingConfirmSequence)
        assertFalse(lock.consumePostUnlockConfirmEvent(isDown = true, isUp = false))

        // 1.5s 内连按 3 次返回解锁
        val b1 = lock.onBackPressed(5_000L)
        assertFalse(b1.unlocked)
        assertEquals(2, b1.remainingPresses)
        val b2 = lock.onBackPressed(5_600L)
        assertFalse(b2.unlocked)
        assertEquals(1, b2.remainingPresses)
        val b3 = lock.onBackPressed(6_400L)
        assertTrue(b3.unlocked)

        // 超过 1.5s 窗口则旧按键过期，不误解锁
        lock.onBackPressed(10_000L)
        lock.onBackPressed(10_500L)
        val expiredThird = lock.onBackPressed(11_800L) // 第 1 次（10000）已过期
        assertFalse(expiredThird.unlocked)
        assertEquals(1, expiredThird.remainingPresses)
    }

    @Test
    fun hudMath_autoHideEstimatedFinishTimeAndUnknownDiagnostics() {
        // 播放中无抽屉允许 5 秒自动隐藏
        assertTrue(
            TvPlayerHudMath.shouldAutoHideControls(
                controlsVisible = true,
                isPlaying = true,
                isBuffering = false,
                hasError = false,
                activeDrawer = TvPlayerDrawer.NONE,
                isLocked = false,
                isSeekPreviewing = false,
                hasCountdown = false
            )
        )
        // 暂停态或打开任意抽屉严格禁止自动隐藏
        assertFalse(
            TvPlayerHudMath.shouldAutoHideControls(
                controlsVisible = true,
                isPlaying = false,
                isBuffering = false,
                hasError = false,
                activeDrawer = TvPlayerDrawer.NONE,
                isLocked = false,
                isSeekPreviewing = false,
                hasCountdown = false
            )
        )
        assertFalse(
            TvPlayerHudMath.shouldAutoHideControls(
                controlsVisible = true,
                isPlaying = true,
                isBuffering = false,
                hasError = false,
                activeDrawer = TvPlayerDrawer.SETTINGS,
                isLocked = false,
                isSeekPreviewing = false,
                hasCountdown = false
            )
        )

        // 预计结束时间：UTC 20:00 + 剩余 60 分钟，1.0x → 21:00，2.0x → 20:30
        val utc = TimeZone.getTimeZone("UTC")
        val baseEpoch2000 = 20L * 3600_000L
        assertEquals(
            "预计 21:00 结束",
            TvPlayerHudMath.formatEstimatedFinishTime(
                positionMs = 0L,
                durationMs = 60L * 60_000L,
                playbackSpeed = 1.0f,
                nowEpochMs = baseEpoch2000,
                timeZone = utc
            )
        )
        assertEquals(
            "预计 20:30 结束",
            TvPlayerHudMath.formatEstimatedFinishTime(
                positionMs = 0L,
                durationMs = 60L * 60_000L,
                playbackSpeed = 2.0f,
                nowEpochMs = baseEpoch2000,
                timeZone = utc
            )
        )

        // 诊断未知值显式显示「未知」
        assertEquals("未知", TvPlayerHudMath.formatDecoderOrUnknown(null))
        assertEquals("未知", TvPlayerHudMath.formatDecoderOrUnknown("   "))
        assertEquals("未知", TvPlayerHudMath.formatDroppedFramesOrUnknown(isDroppedFramesKnown = false, droppedFrames = 0L))
        assertEquals("0", TvPlayerHudMath.formatDroppedFramesOrUnknown(isDroppedFramesKnown = true, droppedFrames = 0L))

        // 抽屉与倒计时双向时序保护（覆盖「先打开抽屉、随后影片完播」与「倒计时中打开抽屉」）
        assertTrue(TvPlayerHudMath.shouldCancelCountdownForDrawer(TvPlayerDrawer.SETTINGS, hasActiveCountdown = true))
        assertTrue(TvPlayerHudMath.shouldCancelCountdownForDrawer(TvPlayerDrawer.EPISODES, hasActiveCountdown = true))
        assertTrue(TvPlayerHudMath.shouldCancelCountdownForDrawer(TvPlayerDrawer.DIAGNOSTICS, hasActiveCountdown = true))
        assertFalse(TvPlayerHudMath.shouldCancelCountdownForDrawer(TvPlayerDrawer.NONE, hasActiveCountdown = true))
        assertFalse(TvPlayerHudMath.shouldCancelCountdownForDrawer(TvPlayerDrawer.SETTINGS, hasActiveCountdown = false))
    }
}
