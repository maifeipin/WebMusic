package com.maifeipin.webmusic.ui.video.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 五档画面比例几何算法回归测试（涵盖非方形像素老动画 / DVD PAR 与 4K 超屏原尺寸等比缩小）。
 */
class VideoAspectRatioMathTest {

    @Test
    fun fitAndFill_preserveRealDisplayAspectWithNonSquarePixels() {
        // 典型 PAL 4:3 DVD（720x576，PAR ≈ 1.0667 → 真实显示尺寸 768x576 = 4:3）在 1920x1080 电视上
        val fit = VideoAspectRatioMath.computeRenderBox(
            mode = VideoAspectMode.FIT,
            containerWidthPx = 1920f,
            containerHeightPx = 1080f,
            videoWidth = 720,
            videoHeight = 576,
            pixelWidthHeightRatio = 768f / 720f
        )
        assertEquals(1440f, fit.widthPx, 0.5f)
        assertEquals(1080f, fit.heightPx, 0.5f)
        assertFalse(fit.stretchInsideBox)
        assertFalse(fit.cropToFill)

        val fill = VideoAspectRatioMath.computeRenderBox(
            mode = VideoAspectMode.FILL,
            containerWidthPx = 1920f,
            containerHeightPx = 1080f,
            videoWidth = 720,
            videoHeight = 576,
            pixelWidthHeightRatio = 768f / 720f
        )
        assertEquals(1920f, fill.widthPx, 0.5f)
        assertEquals(1080f, fill.heightPx, 0.5f)
        assertTrue(fill.cropToFill)
    }

    @Test
    fun forced16x9And4x3_trulyDifferFromFit() {
        // 2.39:1 宽银幕电影（1920x800）在 1920x1080 电视上
        val fit = VideoAspectRatioMath.computeRenderBox(
            mode = VideoAspectMode.FIT,
            containerWidthPx = 1920f,
            containerHeightPx = 1080f,
            videoWidth = 1920,
            videoHeight = 800
        )
        val r169 = VideoAspectRatioMath.computeRenderBox(
            mode = VideoAspectMode.RATIO_16_9,
            containerWidthPx = 1920f,
            containerHeightPx = 1080f,
            videoWidth = 1920,
            videoHeight = 800
        )
        val r43 = VideoAspectRatioMath.computeRenderBox(
            mode = VideoAspectMode.RATIO_4_3,
            containerWidthPx = 1920f,
            containerHeightPx = 1080f,
            videoWidth = 1920,
            videoHeight = 800
        )

        assertEquals(1920f, fit.widthPx, 0.5f)
        assertEquals(800f, fit.heightPx, 0.5f)

        assertEquals(1920f, r169.widthPx, 0.5f)
        assertEquals(1080f, r169.heightPx, 0.5f)
        assertTrue(r169.stretchInsideBox)

        assertEquals(1440f, r43.widthPx, 0.5f)
        assertEquals(1080f, r43.heightPx, 0.5f)
        assertTrue(r43.stretchInsideBox)
    }

    @Test
    fun original_keepsExactPixelsWhenSmallerAndDownscalesWhenExceedingScreen() {
        // 小尺寸标清老动画（640x480）在 1920x1080 上按 1:1 原始像素居中显示
        val small = VideoAspectRatioMath.computeRenderBox(
            mode = VideoAspectMode.ORIGINAL,
            containerWidthPx = 1920f,
            containerHeightPx = 1080f,
            videoWidth = 640,
            videoHeight = 480
        )
        assertEquals(640f, small.widthPx, 0.5f)
        assertEquals(480f, small.heightPx, 0.5f)
        assertFalse(VideoAspectRatioMath.exceedsContainer(1920f, 1080f, 640, 480))

        // 4K 宽屏（3840x1600）在 1920x1080 上超屏：必须等比缩小至 1920x800，绝不裁切或变形
        val uhd = VideoAspectRatioMath.computeRenderBox(
            mode = VideoAspectMode.ORIGINAL,
            containerWidthPx = 1920f,
            containerHeightPx = 1080f,
            videoWidth = 3840,
            videoHeight = 1600
        )
        assertEquals(1920f, uhd.widthPx, 0.5f)
        assertEquals(800f, uhd.heightPx, 0.5f)
        assertTrue(VideoAspectRatioMath.exceedsContainer(1920f, 1080f, 3840, 1600))
    }
}
