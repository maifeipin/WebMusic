package com.maifeipin.webmusic.ui.video.player

import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import kotlinx.coroutines.flow.StateFlow

/**
 * 底层视频播放内核标识（Lite 变体仅运行 EXO；Full 变体支持 EXO 与 LIBVLC 智能路由与兜底）。
 */
enum class VideoEngineType(val displayName: String) {
    EXO("Media3 / 系统解码"),
    LIBVLC("LibVLC 兼容播放")
}

/**
 * 单文件成功播放策略（细化到播放内核 + 解码策略）：
 * - EXO_DEFAULT：Media3 / 系统解码 + FFmpeg 音频扩展
 * - VLC_AUTO：LibVLC 默认解码（硬件优先、失败自动回落软解）
 * - VLC_SOFTWARE：LibVLC 强制软解（避免硬解明确拒绝的片源二次打开重踩故障硬解）
 */
enum class SuccessfulPlaybackRoute(
    val engine: VideoEngineType,
    val preferSoftwareVideoDecode: Boolean,
    val displayName: String
) {
    EXO_DEFAULT(VideoEngineType.EXO, false, "Media3 / 系统解码"),
    VLC_AUTO(VideoEngineType.LIBVLC, false, "LibVLC 自动解码"),
    VLC_SOFTWARE(VideoEngineType.LIBVLC, true, "LibVLC 软件解码");

    companion object {
        fun fromEngineAndDecode(
            engine: VideoEngineType,
            preferSoftwareVideoDecode: Boolean
        ): SuccessfulPlaybackRoute = when {
            engine == VideoEngineType.EXO -> EXO_DEFAULT
            preferSoftwareVideoDecode -> VLC_SOFTWARE
            else -> VLC_AUTO
        }
    }
}

/**
 * 播放器内核选择模式：
 * - AUTO：默认走 VideoEngineSelector（记忆内核 + 设备能力 + 媒体编码 + 运行时自动兜底）
 * - FORCE_EXO：手动固定使用 Media3 / ExoPlayer（不自动切 VLC）
 * - FORCE_VLC：手动固定使用 LibVLC（仅 Full 变体有效）
 */
enum class VideoEngineMode(val label: String) {
    AUTO("自动选择（默认）"),
    FORCE_EXO("Media3 / 系统解码"),
    FORCE_VLC("LibVLC 兼容播放")
}

/**
 * 画面比例模式（阶段 3.1B 纳入统一控制接口与内核切换状态继承，阶段 3.1C 开放完整交互面板）。
 */
enum class VideoAspectMode(val label: String) {
    FIT("适应屏幕"),
    FILL("铺满裁剪"),
    RATIO_16_9("16:9"),
    RATIO_4_3("4:3"),
    ORIGINAL("原始比例")
}

/**
 * 播放内核运行时能力声明：
 * 显式区分 ExoPlayer 与 LibVLC 的缓冲语义，避免用 LibVLC 局部缓冲百分比误算整片已缓冲位置。
 */
data class VideoEngineCapabilities(
    val canSeek: Boolean,
    val canChangeSpeed: Boolean,
    val canChangeAspect: Boolean,
    val hasBufferedPosition: Boolean,
    val supportsAudioTracks: Boolean,
    val supportsSubtitles: Boolean
) {
    companion object {
        val EXO_DEFAULT = VideoEngineCapabilities(
            canSeek = true,
            canChangeSpeed = true,
            canChangeAspect = true,
            hasBufferedPosition = true,
            supportsAudioTracks = true,
            supportsSubtitles = true
        )

        val LIBVLC_DEFAULT = VideoEngineCapabilities(
            canSeek = true,
            canChangeSpeed = true,
            canChangeAspect = true,
            hasBufferedPosition = false,
            supportsAudioTracks = true,
            supportsSubtitles = true
        )
    }
}

enum class VideoTrackKind {
    AUDIO,
    SUBTITLE
}

/**
 * 面向控制层的统一音轨 / 字幕轨道描述：
 * [id] 仅限当前活跃内核内部寻址，跨内核切换或跨集继承绝不直接复用另一内核的原始轨道 ID。
 */
data class VideoTrackOption(
    val id: String,
    val kind: VideoTrackKind,
    val label: String,
    val language: String? = null,
    val channelCount: Int = 0,
    val mimeType: String? = null,
    val isSelected: Boolean = false
)

/**
 * 跨内核、跨集保留的语义化轨道偏好：
 * - 音轨按规范化语言码 + 声道数匹配；
 * - 字幕按规范化语言码匹配，并显式区分「用户主动关闭字幕」状态，切核或切集后保持关闭。
 */
data class VideoTrackPreferences(
    val preferredAudioLanguage: String? = null,
    val preferredAudioChannels: Int = 0,
    val preferredSubtitleLanguage: String? = null,
    val subtitlesExplicitlyDisabled: Boolean = false
)

/**
 * 跨内核切换时的实时状态继承快照：
 * 强制读取当前活跃内核的实时播放进度，绝不依赖每 10 秒落盘一次的断点导致切换后倒退数秒。
 */
data class VideoPlaybackSnapshot(
    val positionMs: Long,
    val playWhenReady: Boolean,
    val playbackSpeed: Float,
    val aspectMode: VideoAspectMode,
    val isFullscreen: Boolean,
    val isLocked: Boolean,
    val playbackContext: VideoPlaybackContext,
    val trackPreferences: VideoTrackPreferences = VideoTrackPreferences()
)

/**
 * 传给目标播放内核的启动参数（支持首次打开断点续播与跨内核无缝接续）。
 */
data class VideoSwitchLaunchOptions(
    val startPositionMs: Long? = null,
    val playWhenReady: Boolean = true,
    val playbackSpeed: Float = 1.0f,
    val aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val isEngineSwitch: Boolean = false,
    /** 当因设备硬解拒绝/不支持视频轨自动切入 LibVLC 时，跳过二次探测故障硬解直接走软解加速首帧 */
    val preferSoftwareVideoDecode: Boolean = false,
    val trackPreferences: VideoTrackPreferences = VideoTrackPreferences()
)

/** 低频 UI 状态（不随 300ms 进度轮询频繁变化）。 */
data class VideoUiState(
    val engineType: VideoEngineType = VideoEngineType.EXO,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = true,
    val firstFrameRendered: Boolean = false,
    /** 真正进入可播/在播态（避免仅渲染缓冲首帧但卡死在 STATE_BUFFERING 时误判成功） */
    val playbackConfirmed: Boolean = false,
    val durationMs: Long = 0L,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    /** 像素宽高比（SAR/PAR），兼容老动画、非方形像素 DVD 视频，防止人物拉宽/压扁 */
    val pixelWidthHeightRatio: Float = 1.0f,
    val playbackSpeed: Float = 1.0f,
    val aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val audioTracks: List<VideoTrackOption> = emptyList(),
    val subtitleTracks: List<VideoTrackOption> = emptyList(),
    val subtitlesDisabled: Boolean = false,
    val capabilities: VideoEngineCapabilities = VideoEngineCapabilities.EXO_DEFAULT,
    val error: ClassifiedVideoError? = null
)

/** 高频播放进度快照（bufferedPositionMs 在 !hasBufferedPosition 时恒为 null）。 */
data class VideoProgressSnapshot(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedPositionMs: Long? = null
)

/** 面向播放诊断面板的实时状态汇总。 */
data class VideoDiagnosticsSnapshot(
    val activeEngine: VideoEngineType = VideoEngineType.EXO,
    val engineMode: VideoEngineMode = VideoEngineMode.AUTO,
    val selectionReason: String = "",
    val videoDecoderName: String? = null,
    val audioDecoderName: String? = null,
    val videoMimeType: String? = null,
    val audioMimeType: String? = null,
    val videoResolution: String? = null,
    val audioChannelCount: Int = 0,
    /** null 表示当前内核无法可靠采集丢帧计数，诊断页必须明确显示「未知」而非伪造 0 */
    val droppedFrames: Long? = null,
    val hasBufferedPosition: Boolean = true,
    val isBuffering: Boolean = true,
    val rememberedEngine: VideoEngineType? = null,
    val fallbackHistory: List<String> = emptyList()
)

data class VideoMediaRequest(
    val song: MediaFileDto,
    val serverUrl: String,
    val storageServerUrl: String,
    val username: String?,
    val token: String?,
    val localFilePath: String?,
    val playbackContext: VideoPlaybackContext,
    val startFromBeginning: Boolean,
    val launchOptions: VideoSwitchLaunchOptions,
    val sessionId: Long = 0L,
    val launchNonce: Int = 0
)

/**
 * 阶段 3.1B 统一视频播放器控制契约：
 * ExoPlayer（main/lite/full）与 LibVLC（仅 full）均实现此接口，供阶段 3.1B 引擎调度与阶段 3.1C 统一控制层调用。
 */
interface VideoPlayerController {
    val engineType: VideoEngineType
    val capabilities: VideoEngineCapabilities
    val uiState: StateFlow<VideoUiState>
    val progress: StateFlow<VideoProgressSnapshot>

    fun prepare(request: VideoMediaRequest)
    fun play()
    fun pause()
    fun togglePlayPause()
    fun seekTo(positionMs: Long)
    fun setPlaybackSpeed(speed: Float)
    fun setAspectMode(mode: VideoAspectMode)
    fun selectAudioTrack(trackId: String): Boolean = false
    /** [trackId] 为 null 时显式关闭字幕轨道 */
    fun selectSubtitleTrack(trackId: String?): Boolean = false
    fun applyTrackPreferences(preferences: VideoTrackPreferences) = Unit
    fun currentPositionMs(): Long
    fun currentDurationMs(): Long
    fun captureSnapshot(
        isFullscreen: Boolean,
        isLocked: Boolean,
        playbackContext: VideoPlaybackContext
    ): VideoPlaybackSnapshot

    fun onHostStart()
    fun onHostStop()
    fun release()
}
