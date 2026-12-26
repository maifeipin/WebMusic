package com.maifeipin.webmusic.ui.video.player

/**
 * TV Full 变体启动期引擎注册：接入独立 :core:video-vlc 扩展模块。
 */
object VideoEngineBootstrap {
    fun register() {
        VideoFallbackEngine.registerProvider(FullVlcFallbackEngineProvider)
    }
}
