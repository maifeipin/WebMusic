package com.maifeipin.webmusic.tv.ui.theme

import kotlin.math.roundToInt

/**
 * TV 逻辑画布分档（兼容 1080p 与 65"/75"/85" 4K 电视在各种系统 density 下的逻辑 dp 空间）：
 * - COMPACT: < 1100dp（如 4K@640dpi = 960×540dp）
 * - STANDARD: 1100dp..1500dp（如创维 1080p@240dpi = 1280×720dp，或 4K@480dpi = 1280×720dp）
 * - WIDE: > 1500dp（如 4K@320dpi = 1920×1080dp）
 */
enum class TvScreenClass(val label: String) {
    COMPACT("紧凑型 TV (<1100dp)"),
    STANDARD("标准型 TV (1100–1500dp)"),
    WIDE("宽屏型 TV (>1500dp)")
}

/**
 * 自适应 TV 布局规格：禁止写死全局画布尺寸，所有侧栏、列数、卡片尺寸、安全区与基础字号均由此派生。
 */
data class TvLayoutSpec(
    val screenWidthDp: Float,
    val screenHeightDp: Float,
    val screenClass: TvScreenClass,
    val fontScale: TvFontScale,
    val railWidthDp: Float,
    val overscanHorizontalDp: Float,
    val overscanVerticalDp: Float,
    val contentGutterDp: Float,
    val contentWidthDp: Float,
    val itemSpacingDp: Float,
    val shelfSpacingDp: Float,
    val videoGridColumns: Int,
    val homeContinueVisibleCount: Int,
    val continueCardWidthDp: Float,
    val continueCardHeightDp: Float,
    val pinnedTileWidthDp: Float,
    val pinnedTileHeightDp: Float,
    val albumColumns: Int,
    val albumCardSizeDp: Float,
    val listRowMinHeightDp: Float,
    val qrSizeDp: Float,
    val baseBodySp: Float,
    val screenFontFactor: Float,
    val directoryTreeWidthDp: Float,
    val directoryContentGridColumns: Int,
    val directoryFullWidthGridColumns: Int
) {
    /** 最终字号缩放倍率 = 画布密度补偿 × 用户三档手动字号。 */
    val effectiveFontMultiplier: Float
        get() = screenFontFactor * fontScale.multiplier

    companion object {
        fun compute(
            widthDp: Float,
            heightDp: Float,
            fontScale: TvFontScale = TvFontScale.STANDARD
        ): TvLayoutSpec {
            val safeW = widthDp.coerceAtLeast(640f)
            val safeH = heightDp.coerceAtLeast(360f)

            val screenClass = when {
                safeW < 1100f -> TvScreenClass.COMPACT
                safeW <= 1500f -> TvScreenClass.STANDARD
                else -> TvScreenClass.WIDE
            }

            val railWidth = when (screenClass) {
                TvScreenClass.COMPACT -> 176f
                TvScreenClass.STANDARD -> 208f
                TvScreenClass.WIDE -> 240f
            }
            val overscanH = when (screenClass) {
                TvScreenClass.COMPACT -> 20f
                TvScreenClass.STANDARD -> 28f
                TvScreenClass.WIDE -> 40f
            }
            val overscanV = when (screenClass) {
                TvScreenClass.COMPACT -> 14f
                TvScreenClass.STANDARD -> 18f
                TvScreenClass.WIDE -> 24f
            }
            val gutter = when (screenClass) {
                TvScreenClass.COMPACT -> 16f
                TvScreenClass.STANDARD -> 22f
                TvScreenClass.WIDE -> 28f
            }
            val itemSpacing = when (screenClass) {
                TvScreenClass.COMPACT -> 14f
                TvScreenClass.STANDARD -> 18f
                TvScreenClass.WIDE -> 22f
            }
            val shelfSpacing = when (screenClass) {
                TvScreenClass.COMPACT -> 20f
                TvScreenClass.STANDARD -> 26f
                TvScreenClass.WIDE -> 32f
            }

            val contentWidth = (safeW - railWidth - overscanH * 2f - gutter).coerceAtLeast(380f)
            val isExtraLarge = fontScale == TvFontScale.EXTRA_LARGE

            val videoGridColumns = when (screenClass) {
                TvScreenClass.COMPACT -> 2
                TvScreenClass.STANDARD -> if (isExtraLarge) 2 else 3
                TvScreenClass.WIDE -> if (isExtraLarge) 3 else 4
            }
            val homeContinueCount = when (screenClass) {
                TvScreenClass.COMPACT -> 3
                TvScreenClass.STANDARD -> if (isExtraLarge) 3 else 4
                TvScreenClass.WIDE -> if (isExtraLarge) 4 else 5
            }
            val albumColumns = when (screenClass) {
                TvScreenClass.COMPACT -> 4
                TvScreenClass.STANDARD -> if (isExtraLarge) 4 else 5
                TvScreenClass.WIDE -> if (isExtraLarge) 5 else 6
            }

            // 预留少量右侧余量使横向 Shelf 露出下一张卡片边缘，视觉上提示可继续右滑
            val continueCardWidth = ((contentWidth - itemSpacing * (homeContinueCount - 1) - 36f) / homeContinueCount)
                .coerceIn(190f, 340f)
            val continueCardHeight = (continueCardWidth * 9f / 16f)

            val pinnedCount = (homeContinueCount).coerceIn(3, 5)
            val pinnedTileWidth = ((contentWidth - itemSpacing * (pinnedCount - 1) - 24f) / pinnedCount)
                .coerceIn(180f, 290f)
            val pinnedTileHeight = (92f + (fontScale.multiplier - 1f) * 34f).coerceIn(92f, 118f)

            val albumCardSize = ((contentWidth - itemSpacing * (albumColumns - 1) - 32f) / albumColumns)
                .coerceIn(136f, 220f)

            val baseBodySp = when (screenClass) {
                TvScreenClass.COMPACT -> 18f
                TvScreenClass.STANDARD -> 20f
                TvScreenClass.WIDE -> 22f
            }
            val screenFontFactor = baseBodySp / 20f

            val listRowMinHeight = (72f * screenFontFactor * fontScale.multiplier).coerceIn(68f, 108f)
            val qrSize = (safeH * 0.44f).coerceIn(220f, 360f)

            // 沉浸式目录浏览器布局（严格按逻辑画布与字号档位派生，绝不硬编码物理分辨率或电视英寸）
            val directoryTreeWidth = when (screenClass) {
                TvScreenClass.COMPACT -> if (isExtraLarge) 300f else 280f
                TvScreenClass.STANDARD -> if (isExtraLarge) 380f else 360f
                TvScreenClass.WIDE -> if (isExtraLarge) 450f else 420f
            }
            val directoryContentGridColumns = when (screenClass) {
                TvScreenClass.COMPACT -> if (isExtraLarge) 1 else 2
                TvScreenClass.STANDARD -> if (isExtraLarge) 2 else 3
                TvScreenClass.WIDE -> if (isExtraLarge) 3 else 4
            }
            val directoryFullWidthGridColumns = when (screenClass) {
                TvScreenClass.COMPACT -> if (fontScale == TvFontScale.STANDARD) 3 else 2
                TvScreenClass.STANDARD -> if (fontScale == TvFontScale.STANDARD) 4 else 3
                TvScreenClass.WIDE -> if (isExtraLarge) 4 else 5
            }

            return TvLayoutSpec(
                screenWidthDp = safeW,
                screenHeightDp = safeH,
                screenClass = screenClass,
                fontScale = fontScale,
                railWidthDp = railWidth,
                overscanHorizontalDp = overscanH,
                overscanVerticalDp = overscanV,
                contentGutterDp = gutter,
                contentWidthDp = contentWidth,
                itemSpacingDp = itemSpacing,
                shelfSpacingDp = shelfSpacing,
                videoGridColumns = videoGridColumns,
                homeContinueVisibleCount = homeContinueCount,
                continueCardWidthDp = continueCardWidth,
                continueCardHeightDp = continueCardHeight,
                pinnedTileWidthDp = pinnedTileWidth,
                pinnedTileHeightDp = pinnedTileHeight,
                albumColumns = albumColumns,
                albumCardSizeDp = albumCardSize,
                listRowMinHeightDp = listRowMinHeight,
                qrSizeDp = qrSize,
                baseBodySp = baseBodySp,
                screenFontFactor = screenFontFactor,
                directoryTreeWidthDp = directoryTreeWidth,
                directoryContentGridColumns = directoryContentGridColumns,
                directoryFullWidthGridColumns = directoryFullWidthGridColumns
            )
        }
    }
}

/**
 * 封面按实际显示像素尺寸解码（4K 电视防 OOM 与过度纹理占用）。
 */
object TvCoverSizing {
    data class PixelSize(val widthPx: Int, val heightPx: Int)

    fun computeTargetPx(
        widthDp: Float,
        heightDp: Float,
        density: Float,
        maxLongEdgePx: Int = 640
    ): PixelSize {
        val rawW = (widthDp * density).roundToInt().coerceAtLeast(64)
        val rawH = (heightDp * density).roundToInt().coerceAtLeast(64)
        val longEdge = maxOf(rawW, rawH)
        if (longEdge <= maxLongEdgePx) {
            return PixelSize(rawW, rawH)
        }
        val ratio = maxLongEdgePx.toFloat() / longEdge.toFloat()
        return PixelSize(
            widthPx = (rawW * ratio).roundToInt().coerceAtLeast(64),
            heightPx = (rawH * ratio).roundToInt().coerceAtLeast(64)
        )
    }
}
