package com.maifeipin.webmusic.tv

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.maifeipin.webmusic.core.network.SmartNetworkRouter
import com.maifeipin.webmusic.core.network.TailscaleVpnGuard
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.runtime.AppBuildInfo
import com.maifeipin.webmusic.core.runtime.AppNavigationProvider
import com.maifeipin.webmusic.core.runtime.AppRuntime
import com.maifeipin.webmusic.ui.video.player.VideoEngineBootstrap

/**
 * Android TV 独立应用入口：
 * - 注入 TV 构建上下文（IS_TV=true、独立包名 com.maifeipin.webmusic.tv、8 渠道隔离）；
 * - 注入 TvMainActivity 作为 PlaybackService 通知与锁屏媒体卡片回跳目标；
 * - 注册对应 Lite / Full 播放内核扩展与智能局域网/Tailscale 选路 + Coil 封面加速。
 */
class TvApplication : Application(), ImageLoaderFactory {

    override fun onCreate() {
        super.onCreate()
        AppRuntime.init(
            info = AppBuildInfo(
                applicationId = BuildConfig.APPLICATION_ID,
                isDebug = BuildConfig.DEBUG,
                isTv = BuildConfig.IS_TV,
                playerFlavor = BuildConfig.PLAYER_FLAVOR,
                hasLibVlc = BuildConfig.HAS_LIBVLC,
                versionCode = BuildConfig.VERSION_CODE,
                versionName = BuildConfig.VERSION_NAME,
                notificationSmallIconRes = R.mipmap.ic_launcher
            ),
            navigationProvider = AppNavigationProvider { ctx ->
                Intent(ctx, TvMainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            }
        )
        VideoEngineBootstrap.register()
        TailscaleVpnGuard.init(this)
        SmartNetworkRouter.init(this)
        createNotificationChannel()
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient { WebMusicNetwork.createCoverClient() }
            .crossfade(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                AppRuntime.PLAYBACK_CHANNEL_ID,
                getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.channel_description)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }
}
