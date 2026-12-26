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
    REMEMBERED_SUCCESS("命中本片上次成功策略"),
    LEGACY_CONTAINER_VLC("传统封装格式，优先 LibVLC"),
    CODEC_CAPABILITY_VLC("设备缺少对应视频硬解，优先 LibVLC"),
    DEFAULT_EXO_FIRST("Media3 / 系统解码优先"),
    FALLBACK_VIDEO_TRACK_UNSUPPORTED("视频轨不被系统解码器支持，自动切换 LibVLC"),
    FALLBACK_VIDEO_DECODE_ERROR("视频解码异常，自动切换 LibVLC"),
    FALLBACK_AUDIO_DECODE_ERROR("音轨解码异常，自动切换 LibVLC"),
    FALLBACK_CONTAINER_DEMUX_ERROR("容器解封装失败，自动切换 LibVLC"),
    FALLBACK_STALLED_BUFFERING("流已就绪但持续异常缓冲无画面，自动切换 LibVLC"),
    FALLBACK_VLC_FAILED_TO_EXO("已记忆 LibVLC 播放异常，清除旧记忆并尝试 Media3 / 系统解码")
}

data class EngineSelectionDecision(
    val engine: VideoEngineType,
    val reason: EngineSelectionReason,
    val detail: String = reason.label,
    val route: SuccessfulPlaybackRoute = SuccessfulPlaybackRoute.fromEngineAndDecode(engine, preferSoftwareVideoDecode = false)
) {
    val preferSoftwareVideoDecode: Boolean
        get() = route.preferSoftwareVideoDecode
}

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
     * 计算打开视频时的初始播放内核与解码策略。
     */
    fun selectInitialEngine(
        hints: VideoMediaHints,
        capabilities: DeviceVideoCapabilities,
        supportsVlcFallback: Boolean,
        mode: VideoEngineMode = VideoEngineMode.AUTO,
        rememberedRoute: SuccessfulPlaybackRoute? = null,
        rememberedEngine: VideoEngineType? = null
    ): EngineSelectionDecision {
        // Lite 变体无 LibVLC，一律返回 EXO_DEFAULT
        if (!supportsVlcFallback) {
            return EngineSelectionDecision(
                engine = VideoEngineType.EXO,
                reason = EngineSelectionReason.LITE_SINGLE_ENGINE,
                route = SuccessfulPlaybackRoute.EXO_DEFAULT
            )
        }

        // 1. 用户手动指定模式优先级最高
        when (mode) {
            VideoEngineMode.FORCE_EXO -> return EngineSelectionDecision(
                engine = VideoEngineType.EXO,
                reason = EngineSelectionReason.MANUAL_OVERRIDE,
                detail = "手动指定 Media3 / 系统解码",
                route = SuccessfulPlaybackRoute.EXO_DEFAULT
            )
            VideoEngineMode.FORCE_VLC -> return EngineSelectionDecision(
                engine = VideoEngineType.LIBVLC,
                reason = EngineSelectionReason.MANUAL_OVERRIDE,
                detail = "手动指定 LibVLC 兼容播放",
                route = SuccessfulPlaybackRoute.VLC_AUTO
            )
            VideoEngineMode.AUTO -> Unit
        }

        // 2. 命中本片已验证成功的历史播放策略（含 VLC_SOFTWARE 软解复用），直接跳过故障硬解探测
        val effectiveRemembered = rememberedRoute
            ?: rememberedEngine?.let { SuccessfulPlaybackRoute.fromEngineAndDecode(it, preferSoftwareVideoDecode = false) }
        if (effectiveRemembered != null) {
            return EngineSelectionDecision(
                engine = effectiveRemembered.engine,
                reason = EngineSelectionReason.REMEMBERED_SUCCESS,
                detail = "命中本片记忆策略（${effectiveRemembered.displayName}）",
                route = effectiveRemembered
            )
        }

        // 3. 传统老旧容器（不含 FLV / AVI）直接交由 LibVLC
        val ext = hints.extension.lowercase()
        if (ext in LEGACY_VLC_ONLY_EXTENSIONS) {
            return EngineSelectionDecision(
                engine = VideoEngineType.LIBVLC,
                reason = EngineSelectionReason.LEGACY_CONTAINER_VLC,
                detail = "传统容器 .$ext 优先使用 LibVLC",
                route = SuccessfulPlaybackRoute.VLC_AUTO
            )
        }

        // 4. 基于媒体编码 + 设备真实解码能力的智能路由（不硬编码设备型号）
        val vCodec = hints.videoCodec?.lowercase().orEmpty()
        val vTag = hints.videoTag?.uppercase().orEmpty()
        val pixFmt = hints.pixelFormat?.lowercase().orEmpty()
        val vProfile = hints.videoProfile?.lowercase().orEmpty()

        // 4a. MPEG-2：设备有硬解（如创维 Realtek）走 Exo，无解码器（如 OnePlus）直通 VLC 软解
        if (vCodec == "mpeg2video" || vCodec == "mpeg2" || vCodec == "video/mpeg2") {
            return if (capabilities.hasMpeg2Decoder) {
                EngineSelectionDecision(
                    engine = VideoEngineType.EXO,
                    reason = EngineSelectionReason.DEFAULT_EXO_FIRST,
                    detail = "设备支持 MPEG-2 解码，优先 Media3",
                    route = SuccessfulPlaybackRoute.EXO_DEFAULT
                )
            } else {
                EngineSelectionDecision(
                    engine = VideoEngineType.LIBVLC,
                    reason = EngineSelectionReason.CODEC_CAPABILITY_VLC,
                    detail = "设备无 MPEG-2 视频解码器，直通 LibVLC 软件解码",
                    route = SuccessfulPlaybackRoute.VLC_SOFTWARE
                )
            }
        }

        // 4b. H.264 10-bit (High 10 / yuv420p10le)：若设备不支持 AVC High10，直通 VLC 软解
        val isH264 = vCodec == "h264" || vCodec == "avc" || vCodec == "video/avc"
        val is10Bit = pixFmt.contains("10") || vProfile.contains("high 10") || vProfile.contains("high10")
        if (isH264 && is10Bit && !capabilities.hasH26410BitDecoder) {
            return EngineSelectionDecision(
                engine = VideoEngineType.LIBVLC,
                reason = EngineSelectionReason.CODEC_CAPABILITY_VLC,
                detail = "设备不支持 H.264 10-bit 硬解，直通 LibVLC 软件解码",
                route = SuccessfulPlaybackRoute.VLC_SOFTWARE
            )
        }

        // 4c. AVI 兼容策略：
        //     - DX50 在缺少硬件 MPEG-4 解码器时直通 VLC 软解；
        //     - 电视端 AVI（尤其 MEncoder 封装的 32kHz MP3 / XVID 动画片，实测 Media3 AviExtractor 存在静音问题）
        //       在 Full 变体下优先走 LibVLC（配合局域网 TLS 桥接起播仅 ~0.9s 且音画完整）；
        //       显式标注 DX50 且具备硬件 MPEG-4 解码器的情况仍保留 Media3 优先。
        if (ext == "avi") {
            if (vTag == "DX50" && !capabilities.hasHardwareMpeg4Decoder) {
                return EngineSelectionDecision(
                    engine = VideoEngineType.LIBVLC,
                    reason = EngineSelectionReason.CODEC_CAPABILITY_VLC,
                    detail = "AVI(DX50) 在无 MPEG-4 硬解设备上直通 LibVLC 软件解码",
                    route = SuccessfulPlaybackRoute.VLC_SOFTWARE
                )
            }
            if (capabilities.isTelevision && vTag != "DX50") {
                return EngineSelectionDecision(
                    engine = VideoEngineType.LIBVLC,
                    reason = EngineSelectionReason.CODEC_CAPABILITY_VLC,
                    detail = "电视端 AVI 优先使用 LibVLC（保障 MEncoder/MP3 音轨完整输出）",
                    route = SuccessfulPlaybackRoute.VLC_AUTO
                )
            }
        }

        // 5. 默认全部优先走 ExoPlayer（含 MP4 / MKV / FLV / TS / 未知 AVI，再由运行时兜底与记忆闭环）
        return EngineSelectionDecision(
            engine = VideoEngineType.EXO,
            reason = EngineSelectionReason.DEFAULT_EXO_FIRST,
            detail = if (ext.isNotBlank()) ".$ext 默认优先 Media3 / 系统解码" else "默认优先 Media3 / 系统解码",
            route = SuccessfulPlaybackRoute.EXO_DEFAULT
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
     * 1. 以 playbackConfirmed（真正进入 STATE_READY / 播放态）而非单帧预览作为成功判据；
     * 2. 仅在无网络加载报错、且已拿到流头/轨道或初始化了解码器时触发；
     * 3. 使用相对当前位置的实际前向缓冲时长 bufferedAheadMs = (bufferedPositionMs - currentPositionMs).coerceAtLeast(0L)，
     *    避免从第 30 分钟续播时绝对 bufferedPositionMs 远超 4s 造成弱网误切内核；
     * 4. 若前向缓冲已 >= 4 秒仍卡死在 STATE_BUFFERING 无法起播，或最近窗口前向缓冲停滞（< 500ms），
     *    即触发自动切至 LibVLC；仅在「前向缓冲 < 4 秒且仍在稳步增长（弱网正常缓冲中）」时继续等待。
     */
    fun shouldTriggerStallFallback(
        extension: String,
        elapsedSinceOpenMs: Long,
        playbackConfirmed: Boolean,
        isBuffering: Boolean,
        hasNetworkLoadError: Boolean,
        hasStreamMetadataOrDecoder: Boolean,
        bufferAdvanceLastWindowMs: Long,
        currentPositionMs: Long = 0L,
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
        val bufferedAheadMs = (bufferedPositionMs - currentPositionMs).coerceAtLeast(0L)
        if (bufferedAheadMs < 4_000L && bufferAdvanceLastWindowMs >= 500L) return false
        return true
    }

    /**
     * 运行时双向受控兜底决策：
     * - 正向：EXO 遇非网络故障且未尝试过 LIBVLC → 切 LIBVLC（硬解故障自动标记 VLC_SOFTWARE）；
     * - 反向：当曾记忆或初始直通 LIBVLC 却遇非网络故障且尚未尝试过 EXO → 清除错误记忆并反向恢复尝试 EXO；
     * - 严格阻止网络异常误切、手动模式误切以及任何二次往返循环（每条路径最多尝试一次）。
     */
    fun decideRuntimeFallback(
        currentEngine: VideoEngineType,
        attemptedEngines: Set<VideoEngineType>,
        mode: VideoEngineMode,
        supportsVlcFallback: Boolean,
        failureKind: RuntimeFailureKind
    ): EngineSelectionDecision? {
        if (mode != VideoEngineMode.AUTO) return null
        if (failureKind == RuntimeFailureKind.NETWORK_OR_SOURCE || failureKind == RuntimeFailureKind.UNKNOWN) {
            return null
        }

        if (currentEngine == VideoEngineType.EXO) {
            if (!supportsVlcFallback) return null
            if (VideoEngineType.LIBVLC in attemptedEngines) return null
            val reason = when (failureKind) {
                RuntimeFailureKind.VIDEO_TRACK_UNSUPPORTED -> EngineSelectionReason.FALLBACK_VIDEO_TRACK_UNSUPPORTED
                RuntimeFailureKind.VIDEO_DECODE_ERROR -> EngineSelectionReason.FALLBACK_VIDEO_DECODE_ERROR
                RuntimeFailureKind.AUDIO_DECODE_ERROR -> EngineSelectionReason.FALLBACK_AUDIO_DECODE_ERROR
                RuntimeFailureKind.CONTAINER_DEMUX_ERROR -> EngineSelectionReason.FALLBACK_CONTAINER_DEMUX_ERROR
                RuntimeFailureKind.STALLED_BUFFERING -> EngineSelectionReason.FALLBACK_STALLED_BUFFERING
                RuntimeFailureKind.NETWORK_OR_SOURCE,
                RuntimeFailureKind.UNKNOWN -> return null
            }
            val route = if (
                reason == EngineSelectionReason.FALLBACK_VIDEO_DECODE_ERROR ||
                reason == EngineSelectionReason.FALLBACK_VIDEO_TRACK_UNSUPPORTED
            ) {
                SuccessfulPlaybackRoute.VLC_SOFTWARE
            } else {
                SuccessfulPlaybackRoute.VLC_AUTO
            }
            return EngineSelectionDecision(
                engine = VideoEngineType.LIBVLC,
                reason = reason,
                route = route
            )
        }

        if (currentEngine == VideoEngineType.LIBVLC) {
            if (VideoEngineType.EXO in attemptedEngines) return null
            return EngineSelectionDecision(
                engine = VideoEngineType.EXO,
                reason = EngineSelectionReason.FALLBACK_VLC_FAILED_TO_EXO,
                route = SuccessfulPlaybackRoute.EXO_DEFAULT
            )
        }

        return null
    }
}

/**
 * LibVLC 稳定播放确认状态机（纯 Kotlin / JVM 可测，零 LibVLC 依赖）：
 * 避免收到首个 Event.Playing 就立刻写成功记忆（防止有声无画、静态首帧、短暂假播污染记忆）。
 * 必须同时满足：
 * 1. 无解码/播放错误且当前处于 playing 且非缓冲态；
 * 2. 已确认有效视频输出（voutCount > 0 或 videoWidth > 0 && videoHeight > 0）；
 * 3. 持续正常播放达到稳定观察期（默认 >= 3.5s）且播放进度推进 >= 1.5s；
 *    针对个别无 PTS 时长信息的原始 MPEG-TS 流，允许持续稳定无缓冲播放 >= 5.0s 且存在有效视频输出作为兜底确认。
 */
class VlcPlaybackConfirmationTracker(
    private val minStableDurationMs: Long = 3_500L,
    private val minPositionAdvanceMs: Long = 1_500L,
    private val noPtsFallbackStableMs: Long = 5_000L
) {
    private var isPlaying: Boolean = false
    private var isBuffering: Boolean = true
    private var hadError: Boolean = false
    private var hasEffectiveVideoOutput: Boolean = false
    private var stableStartWallMs: Long? = null
    private var baselinePositionMs: Long? = null
    private var maxObservedPositionMs: Long = 0L
    private var confirmed: Boolean = false

    val isConfirmed: Boolean
        get() = confirmed

    fun reset() {
        isPlaying = false
        isBuffering = true
        hadError = false
        hasEffectiveVideoOutput = false
        stableStartWallMs = null
        baselinePositionMs = null
        maxObservedPositionMs = 0L
        confirmed = false
    }

    fun onVideoOutputChanged(voutCount: Int, videoWidth: Int, videoHeight: Int) {
        if (voutCount > 0 || (videoWidth > 0 && videoHeight > 0)) {
            hasEffectiveVideoOutput = true
        }
    }

    fun onBufferingChanged(buffering: Boolean, nowWallMs: Long) {
        isBuffering = buffering
        if (buffering) {
            // 重新进入缓冲时重置稳定计时，避免卡缓冲期间累计观察时长
            stableStartWallMs = null
        } else if (isPlaying && stableStartWallMs == null) {
            stableStartWallMs = nowWallMs
        }
    }

    fun onPlaying(positionMs: Long, nowWallMs: Long): Boolean {
        if (hadError) return false
        isPlaying = true
        isBuffering = false
        if (stableStartWallMs == null) {
            stableStartWallMs = nowWallMs
        }
        val safePos = positionMs.coerceAtLeast(0L)
        if (baselinePositionMs == null) {
            baselinePositionMs = safePos
            maxObservedPositionMs = safePos
        } else if (safePos > maxObservedPositionMs) {
            maxObservedPositionMs = safePos
        }
        return evaluate(nowWallMs)
    }

    fun onPausedOrStopped() {
        isPlaying = false
        stableStartWallMs = null
    }

    fun onError() {
        hadError = true
        isPlaying = false
        stableStartWallMs = null
    }

    fun onProgressTick(positionMs: Long, nowWallMs: Long): Boolean {
        if (hadError || !isPlaying) return false
        val safePos = positionMs.coerceAtLeast(0L)
        if (baselinePositionMs == null) {
            baselinePositionMs = safePos
            maxObservedPositionMs = safePos
        } else {
            // 若用户发生前向 Seek 导致位置回退，重设基准点
            if (safePos < (baselinePositionMs ?: 0L)) {
                baselinePositionMs = safePos
                maxObservedPositionMs = safePos
            } else if (safePos > maxObservedPositionMs) {
                maxObservedPositionMs = safePos
            }
        }
        if (!isBuffering && stableStartWallMs == null) {
            stableStartWallMs = nowWallMs
        }
        return evaluate(nowWallMs)
    }

    private fun evaluate(nowWallMs: Long): Boolean {
        if (confirmed || hadError || !isPlaying || isBuffering || !hasEffectiveVideoOutput) {
            return false
        }
        val startWall = stableStartWallMs ?: return false
        val elapsedStableMs = (nowWallMs - startWall).coerceAtLeast(0L)
        val posAdvanceMs = (maxObservedPositionMs - (baselinePositionMs ?: 0L)).coerceAtLeast(0L)
        val confirmedByAdvance = elapsedStableMs >= minStableDurationMs && posAdvanceMs >= minPositionAdvanceMs
        val confirmedByNoPtsStream = elapsedStableMs >= noPtsFallbackStableMs && maxObservedPositionMs == 0L
        if (confirmedByAdvance || confirmedByNoPtsStream) {
            confirmed = true
            return true
        }
        return false
    }
}
