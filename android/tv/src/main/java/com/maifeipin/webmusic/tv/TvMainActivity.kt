package com.maifeipin.webmusic.tv

import com.maifeipin.webmusic.ui.BaseWebMusicHostActivity

/**
 * Android TV 独立宿主 Activity：
 * - 复用 :core:ui 的 BaseWebMusicHostActivity（零复制业务逻辑与播放器绑定）；
 * - 关闭手机端浏览器 OIDC App Links（TV 默认启用扫码/登录码授权，由 AppRuntime.buildInfo.isTv=true 驱动）；
 * - 阶段 3.1E 将通过覆写 RenderHostContent 演进为 TV 专属侧边导航、海报墙与遥控器焦点播放器。
 */
class TvMainActivity : BaseWebMusicHostActivity() {
    override val supportsOidcAppLinks: Boolean = false
}
