package com.maifeipin.webmusic.ui.video.player

import androidx.media3.common.PlaybackException
import com.maifeipin.webmusic.core.network.MediaFileDto

/**
 * 参与内核初始选择的媒体特征（不依赖 Android Framework，纯 JVM 可测）。
 */
data class VideoMediaHints(
    val extension: String,
    val videoCodec: String? = null,
    val videoProfile: String? = null,
    val pixelFormat: String? = null,
    val videoTag: String? = null,
    val audioCodec: String? = null
)

enum class EngineSelectionReason(val label: String) {
    MANUAL_OVERRIDE("手动指定内核"),
    LITE_SINGLE_ENGINE("Lite 精简版（仅 Media3）"),
    REMEMBERED_SUCCESS("命中本片上次成功内核"),
    LEGACY_CONTAINER_VLC("传统封装格式，优先 LibVLC"),
    CODEC_CAPABILITY_VLC("设备缺少对应视频硬解，优先 LibVLC"),
    DEFAULT_EXO_FIRST("Media3 / 系统解码优先"),
    FALLBACK_VIDEO_TRACK_UNSUPPORTED("视频轨不被系统解码器支持，自动切换 LibVLC"),
    FALLBACK_VIDEO_DECODE_ERROR("视频解码异常，自动切换 LibVLC"),
    FALLBACK_AUDIO_DECODE_ERROR("音轨解码异常，自动切换 LibVLC"),
    FALLBACK_CONTAINER_DEMUX_ERROR("容器解封装失败，自动切换 LibVLC"),
    FALLBACK_STALLED_BUFFERING("流已就绪但持续异常缓冲无画面，自动切换 LibVLC")
}

data class EngineSelectionDecision(
    val engine: VideoEngineType,
    val reason: EngineSelectionReason,
    val detail: String = reason.label
)

enum class RuntimeFailureKind {
    NETWORK_OR_SOURCE,
    VIDEO_TRACK_UNSUPPORTED,
    VIDEO_DECODE_ERROR,
    AUDIO_DECODE_ERROR,
    CONTAINER_DEMUX_ERROR,
    STALLED_BUFFERING,
    UNKNOWN
}

data class VideoTrackGroupSummary(
    val hasTracks: Boolean,
    val hasAnySupportedTrack: Boolean,
    val sampleMimeTypes: List<String> = emptyList()
)

/**
 * 阶段 3.1B 智能内核选择器（纯 Kotlin / JVM 可测）：
 * 1. FLV 默认改走 ExoPlayer（彻底移除旧版按扩展名把 FLV 强行送进 LibVLC 的规则）；
 * 2. 结合用户手动模式、本片记忆成功内核、设备真实 MediaCodec 能力与媒体编码信息做初始路由；
 * 3. 运行时严格区分网络异常、解封装异常、音视频解码失败、无有效视频轨与异常卡缓冲，
 *    避免网络失败误切内核及双内核之间无限循环兜底。
 */
object VideoEngineSelector {

    /**
     * 仅保留 Media3 官方明确缺少稳定解复用器的极老旧封装直通 LibVLC。
     * 注意：.flv 与 .avi 已移除盲目直通规则，统一走能力感知 + 记忆内核 + 运行时兜底。
     */
    val LEGACY_VLC_ONLY_EXTENSIONS: Set<String> = setOf(
        "rmvb", "rm", "wmv", "asf", "vob", "mpg", "mpeg", "divx", "dat"
    )

    fun extractHints(song: MediaFileDto, localFilePath: String? = null): VideoMediaHints {
        val rawPath = localFilePath?.takeIf { it.isNotBlank() } ?: song.filePath.orEmpty()
        val ext = song.container?.trim()?.lowercase()?.removePrefix(".")
            ?.takeIf { it.isNotBlank() }
            ?: rawPath.substringAfterLast('.', "").lowercase()
        val codec = song.videoCodec?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        val audioCodec = song.audioCodec?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        return VideoMediaHints(
            extension = ext,
            videoCodec = codec,
            audioCodec = audioCodec
        )
    }

    /**
     * 计算打开视频时的初始播放内核。
     */
    fun selectInitialEngine(
        hints: VideoMediaHints,
        capabilities: DeviceVideoCapabilities,
        supportsVlcFallback: Boolean,
        mode: VideoEngineMode = VideoEngineMode.AUTO,
        rememberedEngine: VideoEngineType? = null
    ): EngineSelectionDecision {
        // Lite 变体无 LibVLC，一律返回 EXO
        if (!supportsVlcFallback) {
            return EngineSelectionDecision(
                engine = VideoEngineType.EXO,
                reason = EngineSelectionReason.LITE_SINGLE_ENGINE
            )
        }

        // 1. 用户手动指定模式优先级最高
        when (mode) {
            VideoEngineMode.FORCE_EXO -> return EngineSelectionDecision(
                engine = VideoEngineType.EXO,
                reason = EngineSelectionReason.MANUAL_OVERRIDE,
                detail = "手动指定 Media3 / 系统解码"
            )
            VideoEngineMode.FORCE_VLC -> return EngineSelectionDecision(
                engine = VideoEngineType.LIBVLC,
                reason = EngineSelectionReason.MANUAL_OVERRIDE,
                detail = "手动指定 LibVLC 兼容播放"
            )
            VideoEngineMode.AUTO -> Unit
        }

        // 2. 命中本片已验证成功的历史内核，直接复用，避免重复失败或等待
        if (rememberedEngine != null) {
            return EngineSelectionDecision(
                engine = rememberedEngine,
                reason = EngineSelectionReason.REMEMBERED_SUCCESS,
                detail = "命中本片记忆内核（${rememberedEngine.displayName}）"
            )
        }

        // 3. 传统老旧容器（不含 FLV / AVI）直接交由 LibVLC
        val ext = hints.extension.lowercase()
        if (ext in LEGACY_VLC_ONLY_EXTENSIONS) {
            return EngineSelectionDecision(
                engine = VideoEngineType.LIBVLC,
                reason = EngineSelectionReason.LEGACY_CONTAINER_VLC,
                detail = "传统容器 .$ext 优先使用 LibVLC"
            )
        }

        // 4. 基于媒体编码 + 设备真实解码能力的智能路由（不硬编码设备型号）
        val vCodec = hints.videoCodec?.lowercase().orEmpty()
        val vTag = hints.videoTag?.uppercase().orEmpty()
        val pixFmt = hints.pixelFormat?.lowercase().orEmpty()
        val vProfile = hints.videoProfile?.lowercase().orEmpty()

        // 4a. MPEG-2：设备有硬解（如创维 Realtek）走 Exo，无解码器（如 OnePlus）直通 VLC
        if (vCodec == "mpeg2video" || vCodec == "mpeg2" || vCodec == "video/mpeg2") {
            return if (capabilities.hasMpeg2Decoder) {
                EngineSelectionDecision(
                    engine = VideoEngineType.EXO,
                    reason = EngineSelectionReason.DEFAULT_EXO_FIRST,
                    detail = "设备支持 MPEG-2 解码，优先 Media3"
                )
            } else {
                EngineSelectionDecision(
                    engine = VideoEngineType.LIBVLC,
                    reason = EngineSelectionReason.CODEC_CAPABILITY_VLC,
                    detail = "设备无 MPEG-2 视频解码器，直通 LibVLC"
                )
            }
        }

        // 4b. H.264 10-bit (High 10 / yuv420p10le)：若设备不支持 AVC High10，直通 VLC
        val isH264 = vCodec == "h264" || vCodec == "avc" || vCodec == "video/avc"
        val is10Bit = pixFmt.contains("10") || vProfile.contains("high 10") || vProfile.contains("high10")
        if (isH264 && is10Bit && !capabilities.hasH26410BitDecoder) {
            return EngineSelectionDecision(
                engine = VideoEngineType.LIBVLC,
                reason = EngineSelectionReason.CODEC_CAPABILITY_VLC,
                detail = "设备不支持 H.264 10-bit 硬解，直通 LibVLC"
            )
        }

        // 4c. AVI + 已知 FourCC（未来后端元数据回填后自动生效）：
        //     - DX50 在缺少硬件 MPEG-4 解码器时（纯软件解码器易报 CodecException）直通 VLC；
        //     - XVID 在电视端（已知 Media3 AviExtractor 易阻塞同步）优先 VLC，其余设备优先 Exo。
        if (ext == "avi") {
            if (vTag == "DX50" && !capabilities.hasHardwareMpeg4Decoder) {
                return EngineSelectionDecision(
                    engine = VideoEngineType.LIBVLC,
                    reason = EngineSelectionReason.CODEC_CAPABILITY_VLC,
                    detail = "AVI(DX50) 在无 MPEG-4 硬解设备上直通 LibVLC"
                )
            }
            if (vTag == "XVID" && capabilities.isTelevision) {
                return EngineSelectionDecision(
                    engine = VideoEngineType.LIBVLC,
                    reason = EngineSelectionReason.CODEC_CAPABILITY_VLC,
                    detail = "电视端 AVI(XVID) 优先使用 LibVLC"
                )
            }
        }

        // 5. 默认全部优先走 ExoPlayer（含 MP4 / MKV / FLV / TS / 未知 AVI，再由运行时兜底与记忆闭环）
        return EngineSelectionDecision(
            engine = VideoEngineType.EXO,
            reason = EngineSelectionReason.DEFAULT_EXO_FIRST,
            detail = if (ext.isNotBlank()) ".$ext 默认优先 Media3 / 系统解码" else "默认优先 Media3 / 系统解码"
        )
    }

    /**
     * 纯函数检测「存在视频轨但没有任何受支持的视频轨」（如 OnePlus 播放 TS MPEG-2 或 H.264 10bit）。
     * 纯音频文件（videoGroups 为空）不会误触发。
     */
    fun hasUnsupportedOnlyVideoTrack(videoGroups: List<VideoTrackGroupSummary>): Boolean {
        val nonEmptyGroups = videoGroups.filter { it.hasTracks }
        if (nonEmptyGroups.isEmpty()) return false
        return nonEmptyGroups.none { it.hasAnySupportedTrack }
    }

    /**
     * 将已分类的 ExoPlayer 错误映射为运行时故障类型。
     */
    fun classifyRuntimeFailure(error: ClassifiedVideoError, errorCode: Int): RuntimeFailureKind {
        return when (error.category) {
            VideoErrorCategory.NETWORK_OR_FILE_UNAVAILABLE -> RuntimeFailureKind.NETWORK_OR_SOURCE
            VideoErrorCategory.VIDEO_DECODE_UNSUPPORTED -> RuntimeFailureKind.VIDEO_DECODE_ERROR
            VideoErrorCategory.AUDIO_TRACK_UNSUPPORTED -> RuntimeFailureKind.AUDIO_DECODE_ERROR
            VideoErrorCategory.CONTAINER_PARSE_FAILED -> RuntimeFailureKind.CONTAINER_DEMUX_ERROR
            VideoErrorCategory.UNKNOWN -> {
                if (errorCode == PlaybackException.ERROR_CODE_UNSPECIFIED) {
                    RuntimeFailureKind.CONTAINER_DEMUX_ERROR
                } else {
                    RuntimeFailureKind.UNKNOWN
                }
            }
        }
    }

    /**
     * 判断 ExoPlayer 起播阶段持续异常缓冲是否应归因于解复用/音视频同步卡死（而非网络故障）。
     * 关键边界：
     * 1. 以 playbackConfirmed（真正进入 STATE_READY / 播放态）而非单帧预览作为成功判据，
     *    防止电视端 Media3 AviExtractor 渲染出首帧预览后永久卡死在 STATE_BUFFERING 却逃逸守护；
     * 2. 仅在无网络加载报错、且已拿到流头/轨道或初始化了解码器时触发；
     * 3. 若已缓存 >= 4 秒数据仍无法起播（局域网持续拉流却卡死同步）或最近窗口缓冲停滞（< 500ms），
     *    即触发自动切至 LibVLC；仅在「缓冲 < 4 秒且仍在稳步增长（慢网正常缓冲中）」时继续等待。
     */
    fun shouldTriggerStallFallback(
        extension: String,
        elapsedSinceOpenMs: Long,
        playbackConfirmed: Boolean,
        isBuffering: Boolean,
        hasNetworkLoadError: Boolean,
        hasStreamMetadataOrDecoder: Boolean,
        bufferAdvanceLastWindowMs: Long,
        bufferedPositionMs: Long = 0L
    ): Boolean {
        if (playbackConfirmed || !isBuffering || hasNetworkLoadError) return false
        if (!hasStreamMetadataOrDecoder) return false
        val thresholdMs = when (extension.lowercase()) {
            "avi" -> 8_000L
            "ts", "flv" -> 10_000L
            else -> 14_000L
        }
        if (elapsedSinceOpenMs < thresholdMs) return false
        if (bufferedPositionMs < 4_000L && bufferAdvanceLastWindowMs >= 500L) return false
        return true
    }

    /**
     * 运行时兜底决策：严格阻止网络异常误切内核、手动锁定模式下误切以及双内核间无限循环。
     */
    fun decideRuntimeFallback(
        currentEngine: VideoEngineType,
        attemptedEngines: Set<VideoEngineType>,
        mode: VideoEngineMode,
        supportsVlcFallback: Boolean,
        failureKind: RuntimeFailureKind
    ): EngineSelectionDecision? {
        if (!supportsVlcFallback) return null
        if (mode != VideoEngineMode.AUTO) return null
        if (currentEngine != VideoEngineType.EXO) return null
        if (VideoEngineType.LIBVLC in attemptedEngines) return null

        val reason = when (failureKind) {
            RuntimeFailureKind.NETWORK_OR_SOURCE,
            RuntimeFailureKind.UNKNOWN -> return null
            RuntimeFailureKind.VIDEO_TRACK_UNSUPPORTED -> EngineSelectionReason.FALLBACK_VIDEO_TRACK_UNSUPPORTED
            RuntimeFailureKind.VIDEO_DECODE_ERROR -> EngineSelectionReason.FALLBACK_VIDEO_DECODE_ERROR
            RuntimeFailureKind.AUDIO_DECODE_ERROR -> EngineSelectionReason.FALLBACK_AUDIO_DECODE_ERROR
            RuntimeFailureKind.CONTAINER_DEMUX_ERROR -> EngineSelectionReason.FALLBACK_CONTAINER_DEMUX_ERROR
            RuntimeFailureKind.STALLED_BUFFERING -> EngineSelectionReason.FALLBACK_STALLED_BUFFERING
        }
        return EngineSelectionDecision(engine = VideoEngineType.LIBVLC, reason = reason)
    }
}
