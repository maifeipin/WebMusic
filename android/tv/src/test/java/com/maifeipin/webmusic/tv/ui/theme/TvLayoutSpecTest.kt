package com.maifeipin.webmusic.tv.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖 960×540dp（4K@640dpi）、1280×720dp（创维 1080p@240dpi / 4K@480dpi）、
 * 1920×1080dp（4K@320dpi）三档电视画布 × 三档手动字号的自适应布局与 4K 封面尺寸回归测试。
 */
class TvLayoutSpecTest {

    @Test
    fun compactTv_960x540_adaptsRailColumnsAndFont() {
        val std = TvLayoutSpec.compute(960f, 540f, TvFontScale.STANDARD)
        assertEquals(TvScreenClass.COMPACT, std.screenClass)
        assertEquals(176f, std.railWidthDp, 0.01f)
        assertEquals(2, std.videoGridColumns)
        assertEquals(3, std.homeContinueVisibleCount)
        assertEquals(4, std.albumColumns)
        assertEquals(18f, std.baseBodySp, 0.01f)
        assertTrue(std.contentWidthDp > 600f)
    }

    @Test
    fun standardTv_1280x720_matchesSkyworthBaselineAndExtraLargeDropsTo2Cols() {
        val std = TvLayoutSpec.compute(1280f, 720f, TvFontScale.STANDARD)
        assertEquals(TvScreenClass.STANDARD, std.screenClass)
        assertEquals(208f, std.railWidthDp, 0.01f)
        assertEquals(3, std.videoGridColumns)
        assertEquals(4, std.homeContinueVisibleCount)
        assertEquals(5, std.albumColumns)
        assertEquals(20f, std.baseBodySp, 0.01f)

        val large = TvLayoutSpec.compute(1280f, 720f, TvFontScale.LARGE)
        assertEquals(3, large.videoGridColumns)
        assertTrue(large.effectiveFontMultiplier > std.effectiveFontMultiplier)

        val xl = TvLayoutSpec.compute(1280f, 720f, TvFontScale.EXTRA_LARGE)
        assertEquals(2, xl.videoGridColumns)
        assertEquals(3, xl.homeContinueVisibleCount)
        assertTrue(xl.effectiveFontMultiplier > large.effectiveFontMultiplier)
    }

    @Test
    fun wide4kTv_1920x1080_scalesUpRailColumnsAndTypography() {
        val std = TvLayoutSpec.compute(1920f, 1080f, TvFontScale.STANDARD)
        assertEquals(TvScreenClass.WIDE, std.screenClass)
        assertEquals(240f, std.railWidthDp, 0.01f)
        assertEquals(4, std.videoGridColumns)
        assertEquals(5, std.homeContinueVisibleCount)
        assertEquals(6, std.albumColumns)
        assertEquals(22f, std.baseBodySp, 0.01f)

        val xl = TvLayoutSpec.compute(1920f, 1080f, TvFontScale.EXTRA_LARGE)
        assertEquals(3, xl.videoGridColumns)
    }

    @Test
    fun typography_scalesMonotonicallyAcrossThreeFontTiersAndRespectsReadabilityFloor() {
        val std = TvTypography.fromSpec(TvLayoutSpec.compute(1280f, 720f, TvFontScale.STANDARD))
        val large = TvTypography.fromSpec(TvLayoutSpec.compute(1280f, 720f, TvFontScale.LARGE))
        val xl = TvTypography.fromSpec(TvLayoutSpec.compute(1280f, 720f, TvFontScale.EXTRA_LARGE))

        assertTrue(std.pageTitle.fontSize.value >= 28f)
        assertTrue(std.sectionTitle.fontSize.value >= 22f)
        assertTrue(std.navLabel.fontSize.value >= 18f)
        assertTrue(std.cardTitle.fontSize.value >= 18f)
        assertTrue(std.subtitle.fontSize.value >= 15f)
        assertTrue(std.badge.fontSize.value >= 13f)

        assertTrue(large.cardTitle.fontSize.value > std.cardTitle.fontSize.value)
        assertTrue(xl.cardTitle.fontSize.value > large.cardTitle.fontSize.value)
        assertTrue(xl.pageTitle.fontSize.value > large.pageTitle.fontSize.value)
    }

    @Test
    fun coverSizing_caps4kDensityBitmapDecodeToProtectTvMemory() {
        // 4K 电视 density=4.0f 时，320x180dp 原始为 1280x720px，应被安全封顶在 640px 长边内
        val capped = TvCoverSizing.computeTargetPx(
            widthDp = 320f,
            heightDp = 180f,
            density = 4.0f,
            maxLongEdgePx = 640
        )
        assertEquals(640, capped.widthPx)
        assertEquals(360, capped.heightPx)

        // 1080p 创维电视 density=1.5f 时，180x180dp 为 270x270px，保持原精度
        val normal = TvCoverSizing.computeTargetPx(
            widthDp = 180f,
            heightDp = 180f,
            density = 1.5f,
            maxLongEdgePx = 400
        )
        assertEquals(270, normal.widthPx)
        assertEquals(270, normal.heightPx)
    }

    @Test
    fun directoryBrowserSpec_adaptsTreeWidthAndFullWidthColumnsAcrossCanvasAndFontTiers() {
        val skyStd = TvLayoutSpec.compute(1280f, 720f, TvFontScale.STANDARD)
        assertEquals(360f, skyStd.directoryTreeWidthDp, 0.01f)
        assertEquals(3, skyStd.directoryContentGridColumns)
        assertEquals(4, skyStd.directoryFullWidthGridColumns)

        val skyXl = TvLayoutSpec.compute(1280f, 720f, TvFontScale.EXTRA_LARGE)
        assertEquals(380f, skyXl.directoryTreeWidthDp, 0.01f)
        assertEquals(2, skyXl.directoryContentGridColumns)
        assertEquals(3, skyXl.directoryFullWidthGridColumns)

        val compactXl = TvLayoutSpec.compute(960f, 540f, TvFontScale.EXTRA_LARGE)
        assertEquals(300f, compactXl.directoryTreeWidthDp, 0.01f)
        assertEquals(1, compactXl.directoryContentGridColumns)
        assertEquals(2, compactXl.directoryFullWidthGridColumns)

        val wideStd = TvLayoutSpec.compute(1920f, 1080f, TvFontScale.STANDARD)
        assertEquals(420f, wideStd.directoryTreeWidthDp, 0.01f)
        assertEquals(4, wideStd.directoryContentGridColumns)
        assertEquals(5, wideStd.directoryFullWidthGridColumns)
    }
}
