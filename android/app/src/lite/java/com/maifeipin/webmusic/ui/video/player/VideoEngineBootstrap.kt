package com.maifeipin.webmusic.ui.video.player

/**
 * Lite 变体启动期引擎注册：显式绑定纯 Media3 提供器（零 LibVLC 依赖）。
 */
object VideoEngineBootstrap {
    fun register() {
        VideoFallbackEngine.registerProvider(LiteVideoFallbackEngineProvider)
    }
}
