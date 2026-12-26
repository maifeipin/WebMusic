package com.maifeipin.webmusic.service

import androidx.annotation.OptIn
import androidx.media3.common.FlagSet
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import com.maifeipin.webmusic.core.player.AudioQueuePlayerPort
import com.maifeipin.webmusic.core.player.BackgroundAudioQueueManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * 防止 KT-18324 回归：Kotlin `by target` 委托含 Java default 方法的 [Player.Listener] 时不会生成转发桩，
 * 会静默吞掉 `onIsPlayingChanged` / `onPlaybackStateChanged` / `onMediaMetadataChanged` 等事件，
 * 导致 MiniPlayer 按钮停留在播放图标、MediaSession 长期停留在 STATE_BUFFERING 且 metadata 为空。
 */
@OptIn(UnstableApi::class)
class WindowedQueueForwardingPlayerTest {

    @Test
    fun filteredListener_explicitlyDeclaresEveryPlayerListenerMethod() {
        val listenerMethods = Player.Listener::class.java.declaredMethods
            .filter { !it.isSynthetic }
        val declaredSignatures = PlaybackService.WindowedQueueForwardingPlayer.FilteredListener::class.java
            .declaredMethods
            .filter { !it.isSynthetic }
            .map { "${it.name}(${it.parameterTypes.joinToString(",") { p -> p.name }})" }
            .toSet()

        val missing = listenerMethods.mapNotNull { method ->
            val sig = "${method.name}(${method.parameterTypes.joinToString(",") { p -> p.name }})"
            if (sig in declaredSignatures) null else sig
        }

        assertTrue(
            "FilteredListener must explicitly override every Player.Listener callback; missing: $missing",
            missing.isEmpty()
        )
    }

    @Test
    fun forwardingPlayer_forwardsIsPlayingPlaybackStateMetadataAndFiltersMode() {
        val registered = mutableListOf<Player.Listener>()
        var wrappedRepeatMode = Player.REPEAT_MODE_OFF
        var wrappedShuffle = false
        val baseCommands = Player.Commands.EMPTY

        val fakePlayer = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java)
        ) { _, method, args ->
            when (method.name) {
                "addListener" -> {
                    val l = args[0] as Player.Listener
                    if (!registered.contains(l)) registered.add(l)
                    null
                }
                "removeListener" -> {
                    registered.remove(args[0] as Player.Listener)
                    null
                }
                "getRepeatMode" -> wrappedRepeatMode
                "setRepeatMode" -> {
                    wrappedRepeatMode = args[0] as Int
                    null
                }
                "getShuffleModeEnabled" -> wrappedShuffle
                "setShuffleModeEnabled" -> {
                    wrappedShuffle = args[0] as Boolean
                    null
                }
                "getAvailableCommands" -> baseCommands
                "isCommandAvailable" -> baseCommands.contains(args[0] as Int)
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    else -> null
                }
            }
        } as Player

        val scope = CoroutineScope(SupervisorJob())
        try {
            val noopPort = object : AudioQueuePlayerPort<MediaItem> {
                override val currentIndex: Int = 0
                override val itemCount: Int = 0
                override val isPlaying: Boolean = false
                override val currentMediaId: String? = null
                override fun setItemsAndPlay(items: List<MediaItem>, startIndex: Int) = Unit
                override fun appendTail(items: List<MediaItem>) = Unit
                override fun prependHead(items: List<MediaItem>) = Unit
                override fun removeHead(count: Int) = Unit
                override fun removeTail(count: Int) = Unit
                override fun insertAt(index: Int, item: MediaItem) = Unit
                override fun removeAt(index: Int) = Unit
                override fun replaceSurroundingItems(beforeItems: List<MediaItem>, afterItems: List<MediaItem>) = Unit
                override fun seekToIndexAndPlay(index: Int) = Unit
                override fun setNativePlaybackMode(repeatMode: Int, shuffleEnabled: Boolean) = Unit
            }
            val queueManager = BackgroundAudioQueueManager(
                serviceScope = scope,
                playerPort = noopPort,
                fetchSongsByIds = { emptyList() },
                buildItems = { emptyList() }
            )
            val forwarding = PlaybackService.WindowedQueueForwardingPlayer(
                wrapped = fakePlayer,
                queueManager = queueManager,
                isVideoActiveProvider = { false }
            )

            val receivedIsPlaying = mutableListOf<Boolean>()
            val receivedStates = mutableListOf<Int>()
            val receivedPlayWhenReady = mutableListOf<Pair<Boolean, Int>>()
            val receivedMetadataTitles = mutableListOf<String>()
            val receivedTransitions = mutableListOf<String?>()
            val receivedTimelines = mutableListOf<Int>()
            val receivedVolumes = mutableListOf<Float>()
            val receivedSpeeds = mutableListOf<Float>()
            val receivedRepeatModes = mutableListOf<Int>()
            val receivedShuffleModes = mutableListOf<Boolean>()
            val receivedEventPlayers = mutableListOf<Player>()

            val observer = object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    receivedIsPlaying += isPlaying
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    receivedStates += playbackState
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    receivedPlayWhenReady += (playWhenReady to reason)
                }

                override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                    receivedMetadataTitles += mediaMetadata.title?.toString().orEmpty()
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    receivedTransitions += mediaItem?.mediaId
                }

                override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                    receivedTimelines += reason
                }

                override fun onVolumeChanged(volume: Float) {
                    receivedVolumes += volume
                }

                override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                    receivedSpeeds += playbackParameters.speed
                }

                override fun onRepeatModeChanged(repeatMode: Int) {
                    receivedRepeatModes += repeatMode
                }

                override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                    receivedShuffleModes += shuffleModeEnabled
                }

                override fun onEvents(player: Player, events: Player.Events) {
                    receivedEventPlayers += player
                }
            }

            // Duplicate addListener must be idempotent
            forwarding.addListener(observer)
            forwarding.addListener(observer)
            assertEquals(1, registered.size)

            val wrappedListener = registered.single()
            val sampleItem = MediaItem.Builder().setMediaId("244478").build()
            val sampleMeta = MediaMetadata.Builder().setTitle("秋决").build()

            wrappedListener.onMediaItemTransition(sampleItem, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
            wrappedListener.onTimelineChanged(Timeline.EMPTY, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED)
            wrappedListener.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            wrappedListener.onPlaybackStateChanged(Player.STATE_READY)
            wrappedListener.onIsPlayingChanged(true)
            wrappedListener.onIsPlayingChanged(false)
            wrappedListener.onMediaMetadataChanged(sampleMeta)
            wrappedListener.onPlaybackParametersChanged(PlaybackParameters(1.25f))
            wrappedListener.onVolumeChanged(0.75f)
            wrappedRepeatMode = Player.REPEAT_MODE_ALL
            wrappedShuffle = true
            wrappedListener.onRepeatModeChanged(Player.REPEAT_MODE_OFF)
            wrappedListener.onShuffleModeEnabledChanged(false)
            wrappedListener.onEvents(
                fakePlayer,
                Player.Events(FlagSet.Builder().build())
            )

            assertEquals(listOf(true, false), receivedIsPlaying)
            assertEquals(listOf(Player.STATE_READY), receivedStates)
            assertEquals(listOf(true to Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST), receivedPlayWhenReady)
            assertEquals(listOf("秋决"), receivedMetadataTitles)
            assertEquals(listOf("244478"), receivedTransitions)
            assertEquals(listOf(Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED), receivedTimelines)
            assertEquals(listOf(1.25f), receivedSpeeds)
            assertEquals(listOf(0.75f), receivedVolumes)
            assertEquals(listOf(Player.REPEAT_MODE_ALL), receivedRepeatModes)
            assertEquals(listOf(true), receivedShuffleModes)
            assertEquals(1, receivedEventPlayers.size)
            assertTrue("onEvents must report forwarding player instance", receivedEventPlayers.single() === forwarding)

            forwarding.removeListener(observer)
            assertEquals(0, registered.size)
        } finally {
            scope.cancel()
        }
    }
}
