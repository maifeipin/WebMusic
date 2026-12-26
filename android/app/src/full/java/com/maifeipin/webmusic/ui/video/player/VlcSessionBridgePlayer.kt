package com.maifeipin.webmusic.ui.video.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ForwardingTimeline
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Full 变体专用：统一桥接 ExoPlayer 与 LibVLC 到 PlaybackService 的唯一 MediaSession：
 * - vlcMode = false 时：全部行为直通底层 ExoPlayer；
 * - vlcMode = true 时：将 LibVLC 的播放状态、时长、进度与锁屏 Play/Pause/Seek 指令双向桥接给 MediaSession。
 */
internal class VlcSessionBridgePlayer(
    exoPlayer: ExoPlayer
) : ForwardingPlayer(exoPlayer), VideoMediaSessionBridge {

    private val bridgeListeners = CopyOnWriteArraySet<Player.Listener>()

    @Volatile
    private var vlcMode: Boolean = false

    @Volatile
    private var vlcPlaying: Boolean = false

    @Volatile
    private var vlcBuffering: Boolean = true

    @Volatile
    private var vlcPositionMs: Long = 0L

    @Volatile
    private var vlcDurationMs: Long = 0L

    var onPlayPauseCommand: ((Boolean) -> Unit)? = null
    var onSeekCommand: ((Long) -> Unit)? = null

    override val sessionPlayer: Player
        get() = this

    override fun setFallbackActive(active: Boolean) {
        setVlcMode(active)
    }

    fun setVlcMode(enabled: Boolean) {
        vlcMode = enabled
        if (!enabled) {
            vlcPlaying = false
            vlcBuffering = false
            vlcPositionMs = 0L
            vlcDurationMs = 0L
        }
        notifyListeners(notifyTimeline = true)
    }

    fun updatePositionOnly(positionMs: Long) {
        vlcPositionMs = positionMs
    }

    fun updateVlcState(
        isPlaying: Boolean,
        isBuffering: Boolean,
        positionMs: Long,
        durationMs: Long,
        notifyTimeline: Boolean
    ) {
        val stateChanged = (vlcPlaying != isPlaying) || (vlcBuffering != isBuffering) || notifyTimeline
        vlcPlaying = isPlaying
        vlcBuffering = isBuffering
        vlcPositionMs = positionMs
        vlcDurationMs = durationMs
        if (vlcMode && stateChanged) {
            notifyListeners(notifyTimeline = notifyTimeline)
        }
    }

    @OptIn(UnstableApi::class)
    private fun notifyListeners(notifyTimeline: Boolean) {
        val state = playbackState
        val playing = isPlaying
        val timeline = currentTimeline
        val currentErr = playerError
        val eventFlags = FlagSet.Builder()
            .add(Player.EVENT_PLAYBACK_STATE_CHANGED)
            .add(Player.EVENT_PLAY_WHEN_READY_CHANGED)
            .add(Player.EVENT_IS_PLAYING_CHANGED)
            .apply {
                if (notifyTimeline) {
                    add(Player.EVENT_PLAYER_ERROR)
                    add(Player.EVENT_TIMELINE_CHANGED)
                    add(Player.EVENT_AVAILABLE_COMMANDS_CHANGED)
                }
            }
            .build()
        val events = Player.Events(eventFlags)
        for (listener in bridgeListeners) {
            if (notifyTimeline) {
                listener.onPlayerErrorChanged(currentErr)
                listener.onTimelineChanged(timeline, Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE)
            }
            listener.onPlaybackStateChanged(state)
            listener.onPlayWhenReadyChanged(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            listener.onIsPlayingChanged(playing)
            listener.onEvents(this, events)
        }
    }

    override fun addListener(listener: Player.Listener) {
        super.addListener(listener)
        bridgeListeners.add(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        super.removeListener(listener)
        bridgeListeners.remove(listener)
    }

    override fun getAvailableCommands(): Player.Commands {
        if (!vlcMode) return super.getAvailableCommands()
        return super.getAvailableCommands()
            .buildUpon()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA
            )
            .build()
    }

    override fun isCommandAvailable(command: Int): Boolean {
        if (!vlcMode) return super.isCommandAvailable(command)
        return availableCommands.contains(command)
    }

    override fun getPlayerError(): PlaybackException? {
        if (vlcMode) return null
        return super.getPlayerError()
    }

    override fun getPlaybackState(): Int {
        if (!vlcMode) return super.getPlaybackState()
        return if (vlcBuffering && !vlcPlaying) Player.STATE_BUFFERING else Player.STATE_READY
    }

    override fun getPlayWhenReady(): Boolean {
        if (!vlcMode) return super.getPlayWhenReady()
        return vlcPlaying
    }

    override fun isPlaying(): Boolean {
        if (!vlcMode) return super.isPlaying()
        return vlcPlaying
    }

    override fun getCurrentPosition(): Long {
        if (!vlcMode) return super.getCurrentPosition()
        return vlcPositionMs
    }

    override fun getContentPosition(): Long {
        if (!vlcMode) return super.getContentPosition()
        return vlcPositionMs
    }

    override fun getDuration(): Long {
        if (!vlcMode) return super.getDuration()
        return if (vlcDurationMs > 0L) vlcDurationMs else C.TIME_UNSET
    }

    override fun getContentDuration(): Long {
        if (!vlcMode) return super.getContentDuration()
        return if (vlcDurationMs > 0L) vlcDurationMs else C.TIME_UNSET
    }

    override fun isCurrentMediaItemSeekable(): Boolean {
        if (!vlcMode) return super.isCurrentMediaItemSeekable()
        return vlcDurationMs > 0L
    }

    override fun isCurrentWindowSeekable(): Boolean {
        if (!vlcMode) return super.isCurrentWindowSeekable()
        return vlcDurationMs > 0L
    }

    override fun getCurrentTimeline(): Timeline {
        val base = super.getCurrentTimeline()
        if (!vlcMode || base.isEmpty || vlcDurationMs <= 0L) return base
        val durationUs = vlcDurationMs * 1000L
        return object : ForwardingTimeline(base) {
            override fun getWindow(
                windowIndex: Int,
                window: Window,
                defaultPositionProjectionUs: Long
            ): Window {
                super.getWindow(windowIndex, window, defaultPositionProjectionUs)
                window.durationUs = durationUs
                window.isSeekable = true
                return window
            }

            override fun getPeriod(
                periodIndex: Int,
                period: Period,
                setIds: Boolean
            ): Period {
                super.getPeriod(periodIndex, period, setIds)
                period.durationUs = durationUs
                return period
            }
        }
    }

    override fun play() {
        if (vlcMode) {
            onPlayPauseCommand?.invoke(true)
        } else {
            super.play()
        }
    }

    override fun pause() {
        if (vlcMode) {
            onPlayPauseCommand?.invoke(false)
        } else {
            super.pause()
        }
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (vlcMode) {
            onPlayPauseCommand?.invoke(playWhenReady)
        } else {
            super.setPlayWhenReady(playWhenReady)
        }
    }

    override fun seekTo(positionMs: Long) {
        if (vlcMode) {
            onSeekCommand?.invoke(positionMs)
        } else {
            super.seekTo(positionMs)
        }
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        if (vlcMode) {
            onSeekCommand?.invoke(positionMs)
        } else {
            super.seekTo(mediaItemIndex, positionMs)
        }
    }
}
