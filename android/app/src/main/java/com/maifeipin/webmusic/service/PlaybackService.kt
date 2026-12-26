package com.maifeipin.webmusic.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.maifeipin.webmusic.R
import com.maifeipin.webmusic.WebMusicApplication
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.WebMusicApi
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.AudioQueueItemBuilder
import com.maifeipin.webmusic.core.player.AudioQueueWindowSnapshot
import com.maifeipin.webmusic.core.player.BackgroundAudioQueueManager
import com.maifeipin.webmusic.core.player.Media3AudioQueuePlayerPort
import com.maifeipin.webmusic.core.player.Media3PlayerAdapter
import com.maifeipin.webmusic.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    lateinit var playerAdapter: Media3PlayerAdapter
        private set

    private lateinit var tokenManager: TokenManager
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var queueManager: BackgroundAudioQueueManager<MediaItem>

    override fun onCreate() {
        super.onCreate()
        tokenManager = TokenManager(this)
        val okHttpClient = WebMusicNetwork.createClient(tokenManager)
        playerAdapter = Media3PlayerAdapter(this, okHttpClient)
        activeService = this

        queueManager = BackgroundAudioQueueManager(
            serviceScope = serviceScope,
            playerPort = Media3AudioQueuePlayerPort(playerAdapter.getPlayer()),
            fetchSongsByIds = { ids -> AudioQueueItemBuilder.fetchSongsByIdsWithApi(tokenManager, ids) },
            buildItems = { songs -> AudioQueueItemBuilder.buildMediaItemsWithOfflinePreference(applicationContext, tokenManager, songs) },
            onQueueMutated = {
                _queueWindowState.value = queueManager.currentSnapshot
            }
        )

        com.maifeipin.webmusic.core.update.PlaybackSnapshot.restore(this, playerAdapter.getPlayer())

        val sessionActivityIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            sessionActivityIntent,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        )

        mediaSession = MediaSession.Builder(this, playerAdapter.getPlayer())
            .setSessionActivity(pendingIntent)
            .build()

        // 绑定音频均衡器与前台服务级队列自动扩展监听（MainActivity 被系统销毁后仍可靠跨窗口连播）
        com.maifeipin.webmusic.core.audio.EqualizerManager.attachAudioSession(this, playerAdapter.audioSessionId)
        playerAdapter.getPlayer().addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                com.maifeipin.webmusic.core.audio.EqualizerManager.attachAudioSession(this@PlaybackService, audioSessionId)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (isVideoPlayerActive || mediaItem?.mediaId?.startsWith("video_") == true) return
                queueManager.onPlayerPositionChanged()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying && !isVideoPlayerActive) {
                    queueManager.retryPendingExpansionIfNeeded()
                }
            }
        })

        startForegroundNotification()
    }

    private fun startForegroundNotification() {
        val notification = NotificationCompat.Builder(this, WebMusicApplication.CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("WebMusic 播放服务就绪")
            .setContentText("准备播放流媒体...")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        // 启动前台服务，保证后台运行不被系统回收
        startForeground(NOTIFICATION_ID, notification)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onDestroy() {
        if (activeService === this) activeService = null
        isVideoPlayerActive = false
        activeVideoPlayer = null
        if (::queueManager.isInitialized) {
            queueManager.reset()
        }
        _queueWindowState.value = AudioQueueWindowSnapshot()
        serviceScope.cancel()
        // 统一所有权释放，避免重复 release
        mediaSession?.run {
            runCatching { player = playerAdapter.getPlayer() }
            release()
            mediaSession = null
        }
        com.maifeipin.webmusic.core.audio.EqualizerManager.release()
        playerAdapter.release()
        super.onDestroy()
    }

    companion object {
        private var activeService: PlaybackService? = null
        private var activeVideoPlayer: Player? = null

        private val _queueWindowState = MutableStateFlow(AudioQueueWindowSnapshot())
        val queueWindowState: StateFlow<AudioQueueWindowSnapshot> = _queueWindowState.asStateFlow()

        @Volatile
        var isVideoPlayerActive: Boolean = false
            private set

        /**
         * 交由前台服务直接起播普通队列（曲库 / 离线 / 歌单），自动重置旧滑动窗口。
         * @return true 表示服务已接管；false 表示服务尚未就绪（调用方可走兜底）。
         */
        fun playDirectQueue(songs: List<MediaFileDto>, startIndex: Int): Boolean {
            val service = activeService ?: return false
            detachVideoPlayer()
            service.queueManager.playDirectQueue(songs, startIndex)
            return true
        }

        /**
         * 交由前台服务启动轻量 ID 索引有限滑动窗口播放（目录 / 收藏 / 历史）。
         * 扩展与淘汰完全托管在 PlaybackService 内部，Activity 被销毁后后台仍无缝连播。
         */
        fun playWindowedIdQueue(
            seedSongs: List<MediaFileDto>,
            startSongId: Int?,
            idLoader: suspend (WebMusicApi) -> List<Int>
        ): Boolean {
            val service = activeService ?: return false
            detachVideoPlayer()
            service.queueManager.playWindowedIdQueue(
                seedSongs = seedSongs,
                startSongId = startSongId,
                idLoader = {
                    val tm = service.tokenManager
                    if (tm.token.isNullOrBlank()) emptyList()
                    else idLoader(WebMusicNetwork.createApi(tm))
                }
            )
            return true
        }

        /** 退出登录或清空会话时重置服务级队列窗口与在途扩展任务。 */
        fun clearQueueSession() {
            activeService?.queueManager?.reset()
            _queueWindowState.value = AudioQueueWindowSnapshot()
        }

        /** 插入到当前播放队列的下一首位置（由服务统一维护滑动窗口不变量）。 */
        fun insertNextInQueue(song: MediaFileDto): Boolean {
            val service = activeService ?: return false
            detachVideoPlayer()
            service.queueManager.insertNextInQueue(song)
            return true
        }

        /** 手动移除当前播放队列指定位置条目（由服务统一维护滑动窗口不变量）。 */
        fun removeQueueItemAt(index: Int): Boolean {
            val service = activeService ?: return false
            service.queueManager.removeItemAt(index)
            return true
        }

        /**
         * 视频播放器打开时接管唯一 MediaSession：
         * 1. 强制暂停后台音频播放器（保留其播放列表与当前进度）；
         * 2. 将系统锁屏/通知栏控制卡片切换至当前视频播放器（支持 ExoPlayer 与 LibVLC 桥接器）。
         */
        fun attachVideoPlayer(videoPlayer: Player) {
            val service = activeService ?: return
            val audioPlayer = service.playerAdapter.getPlayer()
            if (audioPlayer.isPlaying || audioPlayer.playWhenReady) {
                audioPlayer.pause()
            }
            activeVideoPlayer = videoPlayer
            isVideoPlayerActive = true
            service.mediaSession?.player = videoPlayer
        }

        /**
         * 视频播放器关闭（或音频重新发起播放）时归还 MediaSession 给音频播放器，
         * 保持音频队列与暂停位置不变。
         */
        fun detachVideoPlayer(videoPlayer: Player? = null) {
            val service = activeService ?: run {
                isVideoPlayerActive = false
                activeVideoPlayer = null
                return
            }
            if (videoPlayer != null && activeVideoPlayer != null && activeVideoPlayer !== videoPlayer) {
                return
            }
            isVideoPlayerActive = false
            activeVideoPlayer = null
            val audioPlayer = service.playerAdapter.getPlayer()
            if (service.mediaSession?.player !== audioPlayer) {
                service.mediaSession?.player = audioPlayer
            }
        }

        fun saveForUpdate() {
            val service = activeService ?: error("播放服务尚未连接，请稍后重试")
            com.maifeipin.webmusic.core.update.PlaybackSnapshot.save(service, service.playerAdapter.getPlayer())
        }

        const val NOTIFICATION_ID = 1001
    }
}
