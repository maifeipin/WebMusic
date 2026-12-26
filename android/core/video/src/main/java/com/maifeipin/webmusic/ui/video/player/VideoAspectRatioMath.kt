package com.maifeipin.webmusic.ui.video.player

import kotlin.math.min

/**
 * 五档画面比例计算结果（供 Media3 PlayerView 与 LibVLC 共享几何语义，纯 Kotlin 可测）：
 * - [widthPx] / [heightPx]：目标视频渲染框的实际宽高（像素）；
 * - [stretchInsideBox]：true 表示内层 Surface 在 [widthPx]×[heightPx] 框内按强制目标比例铺满（16:9 / 4:3）；
 * - [cropToFill]：true 表示按原比例等比放大裁切铺满容器（FILL）。
 */
data class AspectRenderBox(
    val widthPx: Float,
    val heightPx: Float,
    val stretchInsideBox: Boolean = false,
    val cropToFill: Boolean = false
)

/**
 * 真正区分五档画面比例的纯算法计算器（含非方形像素 DVD / 老动画 PAR 校正）：
 * - FIT：保持真实显示比例 (videoWidth * par / videoHeight)，完整显示无裁切无变形；
 * - FILL：保持真实显示比例，等比放大铺满容器（允许居中裁切）；
 * - RATIO_16_9：在容器内按强制 16:9 画面比例完整显示；
 * - RATIO_4_3：在容器内按强制 4:3 画面比例完整显示；
 * - ORIGINAL：按原始显示尺寸 (videoWidth * par × videoHeight) 1:1 呈现；若超出容器则等比缩小，绝不溢出或变形。
 */
object VideoAspectRatioMath {

    fun effectiveDisplayDimensions(
        videoWidth: Int,
        videoHeight: Int,
        pixelWidthHeightRatio: Float = 1.0f
    ): Pair<Float, Float> {
        if (videoWidth <= 0 || videoHeight <= 0) return 0f to 0f
        val safePar = if (pixelWidthHeightRatio.isFinite() && pixelWidthHeightRatio > 0.1f && pixelWidthHeightRatio < 10f) {
            pixelWidthHeightRatio
        } else {
            1.0f
        }
        return (videoWidth * safePar) to videoHeight.toFloat()
    }

    fun computeRenderBox(
        mode: VideoAspectMode,
        containerWidthPx: Float,
        containerHeightPx: Float,
        videoWidth: Int,
        videoHeight: Int,
        pixelWidthHeightRatio: Float = 1.0f
    ): AspectRenderBox {
        if (containerWidthPx <= 0f || containerHeightPx <= 0f) {
            return AspectRenderBox(0f, 0f)
        }
        val (displayW, displayH) = effectiveDisplayDimensions(videoWidth, videoHeight, pixelWidthHeightRatio)
        val hasVideoSize = displayW > 0f && displayH > 0f
        val sourceAspect = if (hasVideoSize) displayW / displayH else containerWidthPx / containerHeightPx

        return when (mode) {
            VideoAspectMode.FIT -> {
                val (w, h) = fitAspectInside(containerWidthPx, containerHeightPx, sourceAspect)
                AspectRenderBox(widthPx = w, heightPx = h, stretchInsideBox = false, cropToFill = false)
            }
            VideoAspectMode.FILL -> {
                AspectRenderBox(
                    widthPx = containerWidthPx,
                    heightPx = containerHeightPx,
                    stretchInsideBox = false,
                    cropToFill = true
                )
            }
            VideoAspectMode.RATIO_16_9 -> {
                val (w, h) = fitAspectInside(containerWidthPx, containerHeightPx, 16f / 9f)
                AspectRenderBox(widthPx = w, heightPx = h, stretchInsideBox = true, cropToFill = false)
            }
            VideoAspectMode.RATIO_4_3 -> {
                val (w, h) = fitAspectInside(containerWidthPx, containerHeightPx, 4f / 3f)
                AspectRenderBox(widthPx = w, heightPx = h, stretchInsideBox = true, cropToFill = false)
            }
            VideoAspectMode.ORIGINAL -> {
                if (!hasVideoSize) {
                    AspectRenderBox(containerWidthPx, containerHeightPx, stretchInsideBox = false, cropToFill = false)
                } else if (displayW <= containerWidthPx && displayH <= containerHeightPx) {
                    AspectRenderBox(widthPx = displayW, heightPx = displayH, stretchInsideBox = false, cropToFill = false)
                } else {
                    val scale = min(containerWidthPx / displayW, containerHeightPx / displayH)
                    AspectRenderBox(
                        widthPx = displayW * scale,
                        heightPx = displayH * scale,
                        stretchInsideBox = false,
                        cropToFill = false
                    )
                }
            }
        }
    }

    /**
     * 判断在 ORIGINAL 模式下，视频原始显示尺寸是否超出容器（用于 LibVLC 避免 4K 视频按 SURFACE_ORIGINAL 被截断）。
     */
    fun exceedsContainer(
        containerWidthPx: Float,
        containerHeightPx: Float,
        videoWidth: Int,
        videoHeight: Int,
        pixelWidthHeightRatio: Float = 1.0f
    ): Boolean {
        if (containerWidthPx <= 0f || containerHeightPx <= 0f) return false
        val (displayW, displayH) = effectiveDisplayDimensions(videoWidth, videoHeight, pixelWidthHeightRatio)
        if (displayW <= 0f || displayH <= 0f) return false
        return displayW > containerWidthPx + 0.5f || displayH > containerHeightPx + 0.5f
    }

    private fun fitAspectInside(
        containerW: Float,
        containerH: Float,
        targetAspect: Float
    ): Pair<Float, Float> {
        val containerAspect = containerW / containerH
        return if (containerAspect > targetAspect) {
            val h = containerH
            val w = h * targetAspect
            w to h
        } else {
            val w = containerW
            val h = w / targetAspect
            w to h
        }
    }
}
