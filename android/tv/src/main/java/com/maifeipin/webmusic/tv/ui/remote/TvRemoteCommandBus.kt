package com.maifeipin.webmusic.tv.ui.remote

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 为阶段 3.2（手机局域网遥控器 / 中文文本推送 / 投屏选片）与后续 IPTV 预留的统一指令协议。
 * 本阶段（3.1E）仅定义纯接口与事件契约，不引入网络服务、SignalR 或后端新依赖。
 */
sealed interface TvRemoteCommand {
    data class Navigate(val destinationId: String) : TvRemoteCommand

    enum class FocusDirection { UP, DOWN, LEFT, RIGHT }
    data class MoveFocus(val direction: FocusDirection) : TvRemoteCommand

    data object Confirm : TvRemoteCommand
    data object Back : TvRemoteCommand

    data class SubmitText(val text: String, val autoSearch: Boolean = true) : TvRemoteCommand

    data class PlayMedia(
        val mediaId: Int,
        val mediaType: String,
        val startPositionMs: Long? = null
    ) : TvRemoteCommand

    data class PlayDirectory(
        val sourceId: Int?,
        val path: String,
        val mediaType: String,
        val recursive: Boolean = false
    ) : TvRemoteCommand

    data class SeekTo(val positionMs: Long) : TvRemoteCommand
    data class SetVolume(val volumePercent: Int) : TvRemoteCommand
    data object GetPlaybackState : TvRemoteCommand
}

/**
 * TV 遥控器命令总线接口：未来局域网接收服务、实体遥控器扩展、IPTV 模块均可复用同一入口。
 */
interface TvRemoteCommandBus {
    val commands: SharedFlow<TvRemoteCommand>
    fun dispatch(command: TvRemoteCommand): Boolean
}

/**
 * 默认本地空总线（阶段 3.1E 不监听任何网络端口）。
 */
class LocalTvRemoteCommandBus : TvRemoteCommandBus {
    private val _commands = MutableSharedFlow<TvRemoteCommand>(extraBufferCapacity = 16)
    override val commands: SharedFlow<TvRemoteCommand> = _commands.asSharedFlow()

    override fun dispatch(command: TvRemoteCommand): Boolean = _commands.tryEmit(command)
}

/**
 * 为阶段 3.2 手机局域网中文输入预留的 TV 文本接收口。
 */
interface TvInputFocusPort {
    fun onExternalTextSubmitted(text: String, autoTriggerSearch: Boolean = true)
}
