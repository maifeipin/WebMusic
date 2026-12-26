package com.maifeipin.webmusic.tv.ui.player

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToLong

enum class TvPlayerDrawer {
    NONE,
    EPISODES,
    SETTINGS,
    DIAGNOSTICS
}

/**
 * TV 播放器控制栏自动隐藏、预计播放结束时间与诊断字段格式化纯算法（JVM 单测覆盖）：
 * - 播放中无操作 5 秒自动隐藏；
 * - 暂停状态保留进度与播控信息；
 * - 选集、设置、诊断抽屉操作期间严格禁止自动隐藏；
 * - 按剩余时长与当前倍速实时计算预计播放结束时间（如「预计 21:42 结束」）；
 * - 无法获取的解码器或丢帧数据明确显示「未知」，绝不伪造 0。
 */
object TvPlayerHudMath {

    const val AUTO_HIDE_TIMEOUT_MS: Long = 5_000L

    fun shouldAutoHideControls(
        controlsVisible: Boolean,
        isPlaying: Boolean,
        isBuffering: Boolean,
        hasError: Boolean,
        activeDrawer: TvPlayerDrawer,
        isLocked: Boolean,
        isSeekPreviewing: Boolean,
        hasCountdown: Boolean
    ): Boolean {
        if (!controlsVisible) return false
        if (!isPlaying) return false // 暂停状态保留进度与播控信息
        if (isBuffering || hasError) return false
        if (activeDrawer != TvPlayerDrawer.NONE) return false // 抽屉操作期间禁止隐藏
        if (isLocked || isSeekPreviewing || hasCountdown) return false
        return true
    }

    /**
     * 无论是「倒计时期间打开抽屉」还是「先打开设置/选集/诊断抽屉、随后影片自然完播」，
     * 只要任意抽屉处于打开状态且存在活跃倒计时，均必须立即取消自动连播倒计时，防止后台突然切集。
     */
    fun shouldCancelCountdownForDrawer(
        activeDrawer: TvPlayerDrawer,
        hasActiveCountdown: Boolean
    ): Boolean = activeDrawer != TvPlayerDrawer.NONE && hasActiveCountdown

    /**
     * 计算预计播放结束时间（结合当前倍速）。
     */
    fun formatEstimatedFinishTime(
        positionMs: Long,
        durationMs: Long,
        playbackSpeed: Float,
        nowEpochMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String? {
        if (durationMs <= 0L) return null
        val remainingContentMs = (durationMs - positionMs.coerceAtLeast(0L)).coerceAtLeast(0L)
        if (remainingContentMs < 1_000L) return null
        val safeSpeed = if (playbackSpeed.isFinite() && playbackSpeed > 0.1f) playbackSpeed else 1.0f
        val remainingRealMs = (remainingContentMs.toDouble() / safeSpeed.toDouble()).roundToLong()
        val finishEpochMs = nowEpochMs + remainingRealMs
        val sdf = SimpleDateFormat("HH:mm", Locale.getDefault()).apply {
            this.timeZone = timeZone
        }
        return "预计 ${sdf.format(Date(finishEpochMs))} 结束"
    }

    fun formatSpeedChip(speed: Float): String =
        if (speed % 1f == 0f) "${speed.toInt()}.0x" else "${speed}x"

    fun formatDecoderOrUnknown(raw: String?): String =
        raw?.trim()?.takeIf { it.isNotEmpty() } ?: "未知"

    fun formatDroppedFramesOrUnknown(
        isDroppedFramesKnown: Boolean,
        droppedFrames: Long
    ): String = if (isDroppedFramesKnown) droppedFrames.coerceAtLeast(0L).toString() else "未知"

    fun formatSeekDelta(deltaMs: Long): String {
        val sec = (deltaMs / 1000L)
        return when {
            sec > 0 -> "+${sec}秒"
            sec < 0 -> "${sec}秒"
            else -> "0秒"
        }
    }
}
