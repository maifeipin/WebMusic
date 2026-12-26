package com.maifeipin.webmusic.ui.video.player

/**
 * TV Lite 变体启动期引擎注册：纯 Media3 + FFmpeg 音频扩展（零 LibVLC 依赖）。
 */
object VideoEngineBootstrap {
    fun register() {
        VideoFallbackEngine.registerProvider(LiteVideoFallbackEngineProvider)
    }
}
