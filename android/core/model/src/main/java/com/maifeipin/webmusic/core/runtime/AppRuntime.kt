package com.maifeipin.webmusic.core.runtime

import android.content.Context
import android.content.Intent

/**
 * 宿主应用（手机 :app / 电视 :tv）在启动期注入的运行时构建与渠道信息。
 * 所有 :core:* 共享模块一律通过 AppRuntime.buildInfo 读取，禁止直接 import 宿主 BuildConfig 或 R。
 */
data class AppBuildInfo(
    val applicationId: String = "com.maifeipin.webmusic",
    val isDebug: Boolean = false,
    val isTv: Boolean = false,
    val playerFlavor: String = "full",
    val hasLibVlc: Boolean = true,
    val versionCode: Int = 1,
    val versionName: String = "1.0.0",
    val notificationSmallIconRes: Int = android.R.drawable.ic_media_play
)

/**
 * 宿主入口导航提供器：
 * 解除 :core:playback 的 PlaybackService 对具体 MainActivity / TvMainActivity 的直接类依赖，
 * 确保点击通知栏或锁屏媒体卡片时准确返回对应的手机或电视宿主 Activity。
 */
fun interface AppNavigationProvider {
    fun createMainIntent(context: Context): Intent
}

object AppRuntime {
    const val PLAYBACK_CHANNEL_ID: String = "webmusic_playback_channel"

    @Volatile
    var buildInfo: AppBuildInfo = AppBuildInfo()
        private set

    @Volatile
    private var navigationProvider: AppNavigationProvider? = null

    fun init(
        info: AppBuildInfo,
        navigationProvider: AppNavigationProvider
    ) {
        this.buildInfo = info
        this.navigationProvider = navigationProvider
    }

    /** 仅用于单元测试重置或覆写构建上下文。 */
    fun setBuildInfoForTest(info: AppBuildInfo, navigationProvider: AppNavigationProvider? = null) {
        this.buildInfo = info
        this.navigationProvider = navigationProvider
    }

    fun createMainIntent(context: Context): Intent {
        navigationProvider?.let { return it.createMainIntent(context) }
        val launch = context.packageManager?.getLaunchIntentForPackage(context.packageName)
        return launch ?: Intent(Intent.ACTION_MAIN).apply {
            setPackage(context.packageName)
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
    }
}
