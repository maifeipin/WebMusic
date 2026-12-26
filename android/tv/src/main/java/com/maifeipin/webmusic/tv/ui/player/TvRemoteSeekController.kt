package com.maifeipin.webmusic.tv.ui.player

import kotlin.math.roundToLong

enum class TvSeekDirection(val sign: Int) {
    BACKWARD(-1),
    FORWARD(1)
}

/**
 * TV 遥控器左右键 Seek 实时预览态（供居中 HUD 展示）。
 */
data class TvSeekPreviewState(
    val isActive: Boolean = false,
    val direction: TvSeekDirection = TvSeekDirection.FORWARD,
    val basePositionMs: Long = 0L,
    val previewPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isLongPress: Boolean = false,
    val speedTierSecPerSec: Int = 10
) {
    val deltaMs: Long
        get() = previewPositionMs - basePositionMs
}

/**
 * TV 遥控器左右键统一松键提交 Seek 控制器（纯 Kotlin 可测）：
 * - KeyDown 仅进入预览态（初始步进 ±10 秒），绝不在按下阶段重复触发播放器 seekTo；
 * - 短按（< 350ms）松键一次提交 ±10 秒；
 * - 长按期间严格按「持续按住时间」分段加速（10→20→30→60 秒/秒），不受不同电视遥控器重复键频率影响；
 * - 长按期间仅更新预览位置，松键时一次提交最终目标位置；
 * - 窗口失焦 / 切集 / 锁屏调用 [cancel] 立即清空未提交预览，绝不误 Seek。
 */
class TvRemoteSeekController {

    companion object {
        const val SHORT_STEP_MS: Long = 10_000L
        const val LONG_PRESS_THRESHOLD_MS: Long = 350L
        const val TIER2_MS: Long = 2_000L
        const val TIER3_MS: Long = 4_000L
        const val TIER4_MS: Long = 6_000L

        fun speedTierSecPerSecForHold(holdMs: Long): Int = when {
            holdMs >= TIER4_MS -> 60
            holdMs >= TIER3_MS -> 30
            holdMs >= TIER2_MS -> 20
            else -> 10
        }

        /**
         * 严格按持续按住时间 [holdMs] 分段精确积分计算累计跳转偏移量（毫秒）：
         * 与遥控器重复事件间隔彻底解耦，无论 50ms 高频遥控还是 1000ms 低频遥控结果完全一致。
         * - 0 .. <350ms：固定短按步进 10s
         * - 350ms .. 2s：10s/s
         * - 2s .. 4s：20s/s
         * - 4s .. 6s：30s/s
         * - 6s+：60s/s
         */
        fun integratedOffsetMs(holdMs: Long): Long {
            if (holdMs < LONG_PRESS_THRESHOLD_MS) return SHORT_STEP_MS
            var total = SHORT_STEP_MS.toDouble()
            val s1 = (minOf(holdMs, TIER2_MS) - LONG_PRESS_THRESHOLD_MS).coerceAtLeast(0L)
            total += s1 * 10.0
            val s2 = (minOf(holdMs, TIER3_MS) - TIER2_MS).coerceAtLeast(0L)
            total += s2 * 20.0
            val s3 = (minOf(holdMs, TIER4_MS) - TIER3_MS).coerceAtLeast(0L)
            total += s3 * 30.0
            val s4 = (holdMs - TIER4_MS).coerceAtLeast(0L)
            total += s4 * 60.0
            return total.roundToLong()
        }
    }

    var state: TvSeekPreviewState = TvSeekPreviewState()
        private set

    private var pressStartMs: Long = 0L

    /**
     * 按下左/右键开始预览（重复下发的 KeyDown 自动路由为 [onHoldTick]，绝不重置起点）。
     */
    fun onKeyDown(
        direction: TvSeekDirection,
        currentPositionMs: Long,
        durationMs: Long,
        nowMs: Long
    ): TvSeekPreviewState {
        if (state.isActive && state.direction == direction) {
            return onHoldTick(nowMs)
        }
        val safeDuration = durationMs.coerceAtLeast(0L)
        val safeBase = clampPos(currentPositionMs, safeDuration)
        val initialTarget = clampPos(safeBase + direction.sign * SHORT_STEP_MS, safeDuration)
        pressStartMs = nowMs
        state = TvSeekPreviewState(
            isActive = true,
            direction = direction,
            basePositionMs = safeBase,
            previewPositionMs = initialTarget,
            durationMs = safeDuration,
            isLongPress = false,
            speedTierSecPerSec = 10
        )
        return state
    }

    /**
     * 按住期间按墙钟持续时间精确积分推进预览位置（与遥控器硬件 repeat 频率完全解耦）。
     */
    fun onHoldTick(nowMs: Long): TvSeekPreviewState {
        if (!state.isActive) return state
        val holdMs = (nowMs - pressStartMs).coerceAtLeast(0L)
        if (holdMs < LONG_PRESS_THRESHOLD_MS) {
            return state
        }
        val tierSecPerSec = speedTierSecPerSecForHold(holdMs)
        val offsetMs = integratedOffsetMs(holdMs) * state.direction.sign
        val target = clampPos(state.basePositionMs + offsetMs, state.durationMs)
        state = state.copy(
            previewPositionMs = target,
            isLongPress = true,
            speedTierSecPerSec = tierSecPerSec
        )
        return state
    }

    /**
     * 松键一次性提交最终位置并退出预览态；若当前未处于预览态或系统下发了 FLAG_CANCELED（例如长按期间按 HOME），
     * 立即丢弃预览并返回 null，绝不产生残留 Seek。
     */
    fun onKeyUp(nowMs: Long, isCanceled: Boolean = false): Long? {
        if (!state.isActive) return null
        if (isCanceled) {
            resetInternal()
            return null
        }
        val holdMs = (nowMs - pressStartMs).coerceAtLeast(0L)
        if (holdMs >= LONG_PRESS_THRESHOLD_MS) {
            onHoldTick(nowMs)
        }
        val committed = state.previewPositionMs
        resetInternal()
        return committed
    }

    /**
     * 窗口失焦 / 销毁 / 锁屏 / 切集时取消未提交操作，绝不触发误 Seek。
     */
    fun cancel() {
        resetInternal()
    }

    private fun resetInternal() {
        state = TvSeekPreviewState()
        pressStartMs = 0L
    }

    private fun clampPos(posMs: Long, durationMs: Long): Long =
        if (durationMs > 0L) posMs.coerceIn(0L, durationMs) else posMs.coerceAtLeast(0L)
}
