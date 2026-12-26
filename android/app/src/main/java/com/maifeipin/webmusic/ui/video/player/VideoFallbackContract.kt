package com.maifeipin.webmusic.ui.video.player

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal const val VIDEO_PLAYER_TAG = "MvFullscreen"
internal const val VIDEO_PERF_TAG = "VideoPerf"

/**
 * 面向 Lite / Full 统一的视频错误诊断分类：
 * Lite 模式在无 LibVLC 兜底时，必须向用户清晰区分视频解码、音轨解码、容器解析与网络/文件异常。
 */
enum class VideoErrorCategory {
    VIDEO_DECODE_UNSUPPORTED,
    AUDIO_TRACK_UNSUPPORTED,
    CONTAINER_PARSE_FAILED,
    NETWORK_OR_FILE_UNAVAILABLE,
    UNKNOWN
}

data class ClassifiedVideoError(
    val category: VideoErrorCategory,
    val headline: String,
    val message: String,
    val codeLabel: String? = null,
    val causeDetail: String? = null
)

/**
 * 桥接底层视频播放器至 PlaybackService 唯一 MediaSession 的抽象契约：
 * - Lite 变体直接透传 Media3 ExoPlayer，零中间桥接开销；
 * - Full 变体通过 VlcSessionBridgePlayer 在 ExoPlayer 与 LibVLC 之间无缝切换锁屏控制权。
 */
interface VideoMediaSessionBridge {
    val sessionPlayer: Player
    fun setFallbackActive(active: Boolean)
}

/** 提取底层异常原因（如 SocketTimeoutException / MediaCodecRenderer$DecoderInitializationException），便于排障。 */
internal fun formatPlaybackErrorCause(error: Throwable): String {
    val root = generateSequence(error) { it.cause }.lastOrNull()
    if (root == null || root === error) return ""
    val name = root.javaClass.simpleName
    val msg = root.message?.takeIf { it.isNotBlank() }
    return if (msg != null) "$name: $msg" else name
}

/**
 * 纯函数分类 Media3 PlaybackException，供 Lite/Full 统一展示可读中文诊断。
 */
fun classifyExoPlaybackError(error: PlaybackException): ClassifiedVideoError =
    classifyPlaybackErrorCode(
        errorCode = error.errorCode,
        errorCodeName = error.errorCodeName,
        message = error.localizedMessage ?: error.message,
        cause = error.cause
    )

/**
 * 不依赖 Android Framework 时钟的纯 JVM 错误分类核心，便于单测直接覆盖全部错误码路径。
 */
fun classifyPlaybackErrorCode(
    errorCode: Int,
    errorCodeName: String? = null,
    message: String? = null,
    cause: Throwable? = null
): ClassifiedVideoError {
    val causeDetail = cause?.let { c ->
        val root = generateSequence(c) { it.cause }.lastOrNull() ?: c
        val name = root.javaClass.simpleName
        val msg = root.message?.takeIf { it.isNotBlank() }
        if (msg != null) "$name: $msg" else name
    }
    val combinedTrace = buildString {
        append(message.orEmpty())
        var cur: Throwable? = cause
        while (cur != null) {
            append(' ').append(cur.javaClass.name).append(' ').append(cur.message.orEmpty())
            cur = cur.cause
        }
    }.lowercase()

    val isAudioRelated = combinedTrace.contains("audio/") ||
        combinedTrace.contains("audiorenderer") ||
        combinedTrace.contains("audiosink") ||
        combinedTrace.contains("ffmpegaudio") ||
        combinedTrace.contains("mediacodecaudio")

    val isVideoRelated = combinedTrace.contains("video/") ||
        combinedTrace.contains("videorenderer") ||
        combinedTrace.contains("mediacodecvideo")

    val category = when (errorCode) {
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED ->
            VideoErrorCategory.AUDIO_TRACK_UNSUPPORTED

        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> when {
            isAudioRelated && !isVideoRelated -> VideoErrorCategory.AUDIO_TRACK_UNSUPPORTED
            else -> VideoErrorCategory.VIDEO_DECODE_UNSUPPORTED
        }

        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ->
            VideoErrorCategory.CONTAINER_PARSE_FAILED

        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED ->
            VideoErrorCategory.NETWORK_OR_FILE_UNAVAILABLE

        else -> VideoErrorCategory.UNKNOWN
    }

    val (headline, resolvedMessage) = when (category) {
        VideoErrorCategory.VIDEO_DECODE_UNSUPPORTED ->
            "视频解码不支持" to "当前设备硬件/系统解码器不支持该视频编码格式，可尝试使用外部播放器（如 VLC / MX Player）打开。"

        VideoErrorCategory.AUDIO_TRACK_UNSUPPORTED ->
            "音轨解码不支持" to "该视频的音频轨道格式不受当前内置解码器支持，可尝试使用外部播放器打开。"

        VideoErrorCategory.CONTAINER_PARSE_FAILED ->
            "视频容器解析失败" to "当前视频封装格式（如老旧 AVI/FLV 容器）无法解析，可尝试使用外部播放器打开。"

        VideoErrorCategory.NETWORK_OR_FILE_UNAVAILABLE ->
            "网络或文件不可用" to "视频流请求失败、超时或文件暂不可访问，请检查网络连接后重试。"

        VideoErrorCategory.UNKNOWN ->
            "视频播放失败" to (message ?: "播放遇到未知异常，可尝试重试或使用外部播放器打开。")
    }

    return ClassifiedVideoError(
        category = category,
        headline = headline,
        message = resolvedMessage,
        codeLabel = errorCodeName,
        causeDetail = causeDetail
    )
}

/** 根据文件路径后缀推断视频 MIME 类型，用于拉起外部播放器。 */
internal fun resolveVideoMimeType(filePath: String?): String {
    val ext = filePath?.substringAfterLast('.', "")?.lowercase() ?: ""
    return when (ext) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "flv" -> "video/x-flv"
        "ts" -> "video/mp2t"
        else -> "video/*"
    }
}

/**
 * 申请单曲目、短时效、受主会话吊销约束的签名流票据（避免把主会话 Bearer Token 暴露到 URL / 外部播放器 Intent）。
 */
internal suspend fun resolveScopedStreamUrl(
    serverUrl: String,
    mediaId: Int,
    token: String?
): Result<String> {
    val base = "${serverUrl.trimEnd('/')}/api/media/stream/$mediaId"
    if (token.isNullOrBlank()) {
        return Result.failure(IllegalStateException("尚未登录，无法播放远端视频"))
    }
    return try {
        val res = withContext(Dispatchers.IO) {
            WebMusicNetwork.createApi(serverUrl, token, readTimeoutSeconds = 15).createStreamTicket(mediaId)
        }
        if (res.ticket.isBlank()) {
            Result.failure(IllegalStateException("服务端未返回有效流媒体票据"))
        } else {
            Result.success("$base?stream_ticket=${Uri.encode(res.ticket)}")
        }
    } catch (ex: Exception) {
        Result.failure(ex)
    }
}

/** 构造本地 FileProvider URI 或带单曲目签名票据的远端流地址，交由系统/第三方播放器打开。 */
internal suspend fun openInExternalPlayer(
    context: Context,
    song: MediaFileDto,
    serverUrl: String,
    token: String?,
    localFilePath: String?
) {
    val mimeType = resolveVideoMimeType(localFilePath ?: song.filePath)
    val uri = if (!localFilePath.isNullOrEmpty()) {
        val trimmed = localFilePath.trim()
        if (trimmed.startsWith("content://")) {
            Uri.parse(trimmed)
        } else {
            val file = File(trimmed.removePrefix("file://"))
            try {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            } catch (ex: IllegalArgumentException) {
                Log.w(VIDEO_PLAYER_TAG, "FileProvider failed for $trimmed, fallback to stream", ex)
                null
            }
        }
    } else {
        null
    } ?: run {
        val resolved = resolveScopedStreamUrl(serverUrl, song.id, token)
        val url = resolved.getOrElse { err ->
            Log.e(VIDEO_PLAYER_TAG, "Failed to obtain scoped stream ticket for external player", err)
            Toast.makeText(context, "获取视频播放票据失败：${err.message ?: "请重新登录"}", Toast.LENGTH_SHORT).show()
            return
        }
        Uri.parse(url)
    }

    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mimeType)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(Intent.createChooser(intent, "选择视频播放器"))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "未找到可用的外部视频播放器", Toast.LENGTH_SHORT).show()
    } catch (ex: Exception) {
        Log.e(VIDEO_PLAYER_TAG, "Failed to launch external player", ex)
        Toast.makeText(context, "无法打开外部播放器：${ex.message ?: "未知错误"}", Toast.LENGTH_SHORT).show()
    }
}
