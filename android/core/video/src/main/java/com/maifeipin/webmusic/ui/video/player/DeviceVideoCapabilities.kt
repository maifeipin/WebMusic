package com.maifeipin.webmusic.ui.video.player

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build

/**
 * 单个系统解码器的精简描述符，用于纯 JVM 单元测试与运行时能力评估，绝不硬编码设备型号。
 */
data class CodecDescriptor(
    val name: String,
    val isEncoder: Boolean,
    val isHardwareAccelerated: Boolean,
    val supportedTypes: List<String>,
    val avcProfiles: Set<Int> = emptySet(),
    val hevcProfiles: Set<Int> = emptySet()
)

/**
 * 当前设备的视频解码能力画像（启动后动态枚举 MediaCodecList 生成，跨手机/电视通用）。
 */
data class DeviceVideoCapabilities(
    val hasMpeg2Decoder: Boolean,
    val hasHardwareMpeg4Decoder: Boolean,
    val hasSoftwareMpeg4Decoder: Boolean,
    val hasHevc10BitDecoder: Boolean,
    val hasH26410BitDecoder: Boolean,
    val hasDolbyVisionDecoder: Boolean,
    val isTelevision: Boolean,
    val deviceFingerprint: String
) {
    fun toDiagnosticSummary(): String {
        val parts = mutableListOf<String>()
        parts.add(if (hasMpeg2Decoder) "MPEG-2✓" else "MPEG-2✗")
        parts.add(
            when {
                hasHardwareMpeg4Decoder -> "MPEG-4硬解✓"
                hasSoftwareMpeg4Decoder -> "MPEG-4软解"
                else -> "MPEG-4✗"
            }
        )
        parts.add(if (hasHevc10BitDecoder) "HEVC10✓" else "HEVC10✗")
        parts.add(if (hasH26410BitDecoder) "AVC10✓" else "AVC10✗")
        if (hasDolbyVisionDecoder) parts.add("DV✓")
        return parts.joinToString(" · ")
    }

    companion object {
        private const val MIME_AVC = "video/avc"
        private const val MIME_HEVC = "video/hevc"
        private const val MIME_MPEG2 = "video/mpeg2"
        private const val MIME_MPEG4 = "video/mp4v-es"
        private const val MIME_DOLBY_VISION = "video/dolby-vision"

        // 与 MediaCodecInfo.CodecProfileLevel 保持一致的常量值，避免纯 JVM 单元测试依赖 Android Stub
        const val AVC_PROFILE_HIGH_10 = 16
        const val HEVC_PROFILE_MAIN_10 = 2
        const val HEVC_PROFILE_MAIN_10_HDR10 = 4096
        const val HEVC_PROFILE_MAIN_10_HDR10_PLUS = 8192

        fun fromCodecDescriptors(
            descriptors: List<CodecDescriptor>,
            isTelevision: Boolean,
            deviceFingerprint: String
        ): DeviceVideoCapabilities {
            val decoders = descriptors.filter { !it.isEncoder }
            val hasMpeg2 = decoders.any { d -> d.supportedTypes.any { it.equals(MIME_MPEG2, ignoreCase = true) } }
            val mpeg4Decoders = decoders.filter { d -> d.supportedTypes.any { it.equals(MIME_MPEG4, ignoreCase = true) } }
            val hasHwMpeg4 = mpeg4Decoders.any { it.isHardwareAccelerated }
            val hasSwMpeg4 = mpeg4Decoders.any { !it.isHardwareAccelerated }
            val hasHevc10 = decoders.any { d ->
                d.supportedTypes.any { it.equals(MIME_HEVC, ignoreCase = true) } &&
                    d.hevcProfiles.any {
                        it == HEVC_PROFILE_MAIN_10 ||
                            it == HEVC_PROFILE_MAIN_10_HDR10 ||
                            it == HEVC_PROFILE_MAIN_10_HDR10_PLUS
                    }
            }
            val hasAvc10 = decoders.any { d ->
                d.supportedTypes.any { it.equals(MIME_AVC, ignoreCase = true) } &&
                    d.avcProfiles.contains(AVC_PROFILE_HIGH_10)
            }
            val hasDv = decoders.any { d -> d.supportedTypes.any { it.equals(MIME_DOLBY_VISION, ignoreCase = true) } }

            return DeviceVideoCapabilities(
                hasMpeg2Decoder = hasMpeg2,
                hasHardwareMpeg4Decoder = hasHwMpeg4,
                hasSoftwareMpeg4Decoder = hasSwMpeg4,
                hasHevc10BitDecoder = hasHevc10,
                hasH26410BitDecoder = hasAvc10,
                hasDolbyVisionDecoder = hasDv,
                isTelevision = isTelevision,
                deviceFingerprint = deviceFingerprint
            )
        }
    }
}

object DeviceVideoCapabilityProber {
    @Volatile
    private var cached: DeviceVideoCapabilities? = null

    fun probe(context: Context): DeviceVideoCapabilities {
        cached?.let { return it }
        val result = runCatching {
            val uiMode = context.applicationContext.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            val isTv = uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
                com.maifeipin.webmusic.core.runtime.AppRuntime.buildInfo.isTv
            val fingerprint = "${Build.MANUFACTURER}|${Build.MODEL}|sdk${Build.VERSION.SDK_INT}"
            val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
            val descriptors = codecList.codecInfos.map { info ->
                val isHw = isHardwareCodec(info)
                val types = info.supportedTypes.toList()
                val avcProfiles = mutableSetOf<Int>()
                val hevcProfiles = mutableSetOf<Int>()
                if (!info.isEncoder) {
                    if (types.any { it.equals("video/avc", ignoreCase = true) }) {
                        runCatching {
                            info.getCapabilitiesForType("video/avc").profileLevels.forEach { avcProfiles.add(it.profile) }
                        }
                    }
                    if (types.any { it.equals("video/hevc", ignoreCase = true) }) {
                        runCatching {
                            info.getCapabilitiesForType("video/hevc").profileLevels.forEach { hevcProfiles.add(it.profile) }
                        }
                    }
                }
                CodecDescriptor(
                    name = info.name,
                    isEncoder = info.isEncoder,
                    isHardwareAccelerated = isHw,
                    supportedTypes = types,
                    avcProfiles = avcProfiles,
                    hevcProfiles = hevcProfiles
                )
            }
            DeviceVideoCapabilities.fromCodecDescriptors(
                descriptors = descriptors,
                isTelevision = isTv,
                deviceFingerprint = fingerprint
            )
        }.getOrElse {
            DeviceVideoCapabilities(
                hasMpeg2Decoder = false,
                hasHardwareMpeg4Decoder = false,
                hasSoftwareMpeg4Decoder = true,
                hasHevc10BitDecoder = true,
                hasH26410BitDecoder = false,
                hasDolbyVisionDecoder = false,
                isTelevision = com.maifeipin.webmusic.core.runtime.AppRuntime.buildInfo.isTv,
                deviceFingerprint = "fallback"
            )
        }
        cached = result
        return result
    }

    private fun isHardwareCodec(info: MediaCodecInfo): Boolean {
        val lower = info.name.lowercase()
        val looksSoftware = lower.startsWith("c2.android.") ||
            lower.startsWith("omx.google.") ||
            lower.contains(".sw.") ||
            lower.contains("software")
        if (looksSoftware) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated && !info.isSoftwareOnly
        } else {
            true
        }
    }
}
