package com.maifeipin.webmusic.ui

import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge

/**
 * 手机端独立宿主 Activity（com.maifeipin.webmusic）：
 * - 复用 :core:ui 的 BaseWebMusicHostActivity，零重复业务与播放调度代码；
 * - 启用手机端边到边系统栏、刘海屏沉浸适配与 Pocket ID 浏览器 OIDC App Links 回调；
 * - 阶段 3.1D 将基于此独立演进手机统一 Compose 播放控制栏、横屏倍速与防误触锁。
 */
class MainActivity : BaseWebMusicHostActivity() {

    override val supportsOidcAppLinks: Boolean = true

    override fun configureHostWindow() {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }
}
