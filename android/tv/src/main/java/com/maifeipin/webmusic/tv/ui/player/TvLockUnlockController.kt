package com.maifeipin.webmusic.tv.ui.player

/**
 * TV 遥控器防误触锁屏与双路径可靠解锁控制器（纯 Kotlin 可测）：
 * 1. 长按确认键（OK / DPAD_CENTER / ENTER）满 800ms 解锁；
 * 2. 1.5 秒内连续按 3 次返回键（BACK）解锁（兼容屏蔽长按事件的部分遥控器）；
 * 3. 发生播放错误时由外部调用 [reset] 并放开恢复/退出操作，杜绝锁死。
 */
data class OkHoldUnlockProgress(
    val isHolding: Boolean = false,
    val progressFraction: Float = 0f,
    val unlocked: Boolean = false
)

data class BackTripleUnlockResult(
    val unlocked: Boolean,
    val pressCountInWindow: Int,
    val remainingPresses: Int
)

class TvLockUnlockController(
    private val okHoldDurationMs: Long = DEFAULT_OK_HOLD_MS,
    private val backWindowMs: Long = DEFAULT_BACK_WINDOW_MS,
    private val requiredBackPresses: Int = DEFAULT_REQUIRED_BACK_PRESSES
) {
    companion object {
        const val DEFAULT_OK_HOLD_MS: Long = 800L
        const val DEFAULT_BACK_WINDOW_MS: Long = 1_500L
        const val DEFAULT_REQUIRED_BACK_PRESSES: Int = 3
    }

    private var okPressStartMs: Long? = null
    private val backTimestamps = ArrayDeque<Long>()

    /**
     * 长按确认键满 800ms 解锁后，持续消费同一次物理按键后续的重复 KeyDown 与最终 KeyUp，
     * 避免用户持续按住 3 秒后解锁瞬间误暂停或误点播控按钮（suppressNextConfirmKeyUp）。
     */
    var isSuppressingConfirmSequence: Boolean = false
        private set

    fun onOkKeyDown(nowMs: Long): OkHoldUnlockProgress {
        if (okPressStartMs == null) {
            okPressStartMs = nowMs
        }
        return updateOkHold(nowMs)
    }

    fun updateOkHold(nowMs: Long): OkHoldUnlockProgress {
        val start = okPressStartMs ?: return OkHoldUnlockProgress()
        val elapsed = (nowMs - start).coerceAtLeast(0L)
        val fraction = (elapsed.toFloat() / okHoldDurationMs.toFloat()).coerceIn(0f, 1f)
        val unlocked = elapsed >= okHoldDurationMs
        if (unlocked) {
            okPressStartMs = null
            backTimestamps.clear()
            isSuppressingConfirmSequence = true
        }
        return OkHoldUnlockProgress(
            isHolding = !unlocked,
            progressFraction = fraction,
            unlocked = unlocked
        )
    }

    fun onOkKeyUp(): OkHoldUnlockProgress {
        okPressStartMs = null
        return OkHoldUnlockProgress(isHolding = false, progressFraction = 0f, unlocked = false)
    }

    /**
     * 解锁后在非锁屏分支最前方调用：消费同一次长按解锁残余的 KeyDown repeat 及 KeyUp。
     * 返回 true 表示该确认键事件属于刚才长按解锁的尾部序列，必须直接吞掉。
     */
    fun consumePostUnlockConfirmEvent(isDown: Boolean, isUp: Boolean): Boolean {
        if (!isSuppressingConfirmSequence) return false
        if (isUp) {
            isSuppressingConfirmSequence = false
            return true
        }
        if (isDown) {
            return true
        }
        return false
    }

    fun onBackPressed(nowMs: Long): BackTripleUnlockResult {
        val cutoff = nowMs - backWindowMs
        while (backTimestamps.isNotEmpty() && backTimestamps.first() < cutoff) {
            backTimestamps.removeFirst()
        }
        backTimestamps.addLast(nowMs)
        val count = backTimestamps.size
        val unlocked = count >= requiredBackPresses
        if (unlocked) {
            reset()
        }
        return BackTripleUnlockResult(
            unlocked = unlocked,
            pressCountInWindow = count,
            remainingPresses = (requiredBackPresses - count).coerceAtLeast(0)
        )
    }

    fun reset() {
        okPressStartMs = null
        backTimestamps.clear()
        isSuppressingConfirmSequence = false
    }
}
