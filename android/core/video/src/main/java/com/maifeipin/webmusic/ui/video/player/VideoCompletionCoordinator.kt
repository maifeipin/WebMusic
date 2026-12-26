package com.maifeipin.webmusic.ui.video.player

import com.maifeipin.webmusic.core.network.MediaFileDto

/**
 * TV / 移动端统一完播与下一集自动连播倒计时状态（纯 Kotlin 可测）：
 * 统一收口 ExoPlayer STATE_ENDED 与 LibVLC EndReached，彻底杜绝：
 * 1. 倒计时尚未结束时另一回调提前切集；
 * 2. 同一集重复收到完播信号连跳两集；
 * 3. 退出/切集时的断点保存覆盖已写入的 COMPLETED 完播记录；
 * 4. 手动切集、重播或取消后旧倒计时继续触发。
 */
data class NextEpisodeCountdownState(
    val targetEpisode: MediaFileDto,
    val totalSeconds: Int = DEFAULT_COUNTDOWN_SECONDS,
    val remainingSeconds: Int = DEFAULT_COUNTDOWN_SECONDS,
    val sessionId: Long
) {
    companion object {
        const val DEFAULT_COUNTDOWN_SECONDS = 4
    }
}

sealed class VideoCompletionOutcome {
    object IgnoredDuplicate : VideoCompletionOutcome()
    object CompletedNoNext : VideoCompletionOutcome()
    data class AdvanceImmediately(val nextEpisode: MediaFileDto) : VideoCompletionOutcome()
    data class StartCountdown(val state: NextEpisodeCountdownState) : VideoCompletionOutcome()
}

sealed class CountdownTickOutcome {
    object IgnoredStale : CountdownTickOutcome()
    data class Ticked(val state: NextEpisodeCountdownState) : CountdownTickOutcome()
    data class Elapsed(val targetEpisode: MediaFileDto) : CountdownTickOutcome()
}

class VideoCompletionCoordinator(
    private val countdownSeconds: Int = NextEpisodeCountdownState.DEFAULT_COUNTDOWN_SECONDS
) {
    var activeSessionId: Long = 0L
        private set

    var activeMediaId: Int = -1
        private set

    var activeLaunchNonce: Int = 0
        private set

    private var completedSessionId: Long? = null

    var countdownState: NextEpisodeCountdownState? = null
        private set

    /**
     * 切换到新剧集、重播或主动重试时调用：递增会话代际、绑定当前媒体与启动令牌，清空旧倒计时与旧完播标记。
     */
    fun startEpisodeSession(mediaId: Int, launchNonce: Int = 0): Long {
        activeSessionId++
        activeMediaId = mediaId
        activeLaunchNonce = launchNonce
        completedSessionId = null
        countdownState = null
        return activeSessionId
    }

    /**
     * 同集切核或重新提交启动令牌时更新活跃 launchNonce，拒绝旧内核实例延迟发出的过期完播回调。
     */
    fun bindLaunchNonce(sessionId: Long, launchNonce: Int) {
        if (sessionId == activeSessionId) {
            activeLaunchNonce = launchNonce
        }
    }

    /**
     * 查询某会话是否已写入完播态：供 onDispose / 退出断点持久化检查，防止用 IN_PROGRESS 覆盖 COMPLETED。
     */
    fun isSessionCompleted(sessionId: Long = activeSessionId): Boolean =
        completedSessionId != null && completedSessionId == sessionId

    /**
     * 双内核唯一完播出口：
     * 严格校验回调携带的不可变 (sessionId, mediaId, launchNonce) 与当前活跃会话完全一致，
     * 拒绝切集/切核后迟到的旧会话完播信号；同一会话仅接受第一次完播信号，其余幂等忽略。
     */
    fun onPlaybackCompleted(
        sessionId: Long,
        mediaId: Int = activeMediaId,
        launchNonce: Int = activeLaunchNonce,
        nextEpisode: MediaFileDto?,
        enableCountdown: Boolean
    ): VideoCompletionOutcome {
        if (sessionId != activeSessionId ||
            mediaId != activeMediaId ||
            launchNonce != activeLaunchNonce ||
            completedSessionId == sessionId
        ) {
            return VideoCompletionOutcome.IgnoredDuplicate
        }
        completedSessionId = sessionId
        if (nextEpisode == null) {
            countdownState = null
            return VideoCompletionOutcome.CompletedNoNext
        }
        return if (enableCountdown && countdownSeconds > 0) {
            val nextState = NextEpisodeCountdownState(
                targetEpisode = nextEpisode,
                totalSeconds = countdownSeconds,
                remainingSeconds = countdownSeconds,
                sessionId = sessionId
            )
            countdownState = nextState
            VideoCompletionOutcome.StartCountdown(nextState)
        } else {
            countdownState = null
            VideoCompletionOutcome.AdvanceImmediately(nextEpisode)
        }
    }

    /**
     * 每秒推进一次倒计时；若期间已切集、取消或重播，自动忽略旧代际。
     */
    fun tickCountdown(sessionId: Long): CountdownTickOutcome {
        val current = countdownState ?: return CountdownTickOutcome.IgnoredStale
        if (sessionId != activeSessionId || current.sessionId != sessionId) {
            return CountdownTickOutcome.IgnoredStale
        }
        val nextRemaining = current.remainingSeconds - 1
        return if (nextRemaining <= 0) {
            countdownState = null
            CountdownTickOutcome.Elapsed(current.targetEpisode)
        } else {
            val updated = current.copy(remainingSeconds = nextRemaining)
            countdownState = updated
            CountdownTickOutcome.Ticked(updated)
        }
    }

    /**
     * 立即播放倒计时目标下一集（同时清空倒计时避免重复触发）。
     */
    fun consumePlayNow(): MediaFileDto? {
        val target = countdownState?.targetEpisode ?: return null
        countdownState = null
        return target
    }

    /**
     * 取消当前自动连播倒计时（保留完播记录不被覆盖）。
     */
    fun cancelCountdown() {
        countdownState = null
    }

    /**
     * 用户选择重播本集或主动回拖进度时重置当前会话的完播标记，允许本集再次完整播放并保存进度。
     */
    fun resetCompletionForReplay() {
        countdownState = null
        completedSessionId = null
    }
}
