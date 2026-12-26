package com.maifeipin.webmusic.tv

import androidx.compose.runtime.Composable
import com.maifeipin.webmusic.tv.ui.TvAppRoot
import com.maifeipin.webmusic.ui.BaseWebMusicHostActivity
import com.maifeipin.webmusic.ui.host.WebMusicHostState

/**
 * Android TV 独立宿主 Activity（阶段 3.1E-1）：
 * - 复用 :core:ui 的 BaseWebMusicHostActivity 与 WebMusicHostState（零复制业务逻辑与播放器绑定）；
 * - 启用共享会话副作用（401 自动失效、Token 续活、完整选集补全、播放历史落库）；
 * - 覆写 RenderHostContent 渲染 100% 独立的 TV 10-foot 视觉、三档字号、侧栏导航与焦点体系。
 */
class TvMainActivity : BaseWebMusicHostActivity() {
    override val supportsOidcAppLinks: Boolean = false
    override val enableSharedHostEffects: Boolean = true

    @Composable
    override fun RenderHostContent(host: WebMusicHostState) {
        TvAppRoot(host = host)
    }
}
