package com.maifeipin.webmusic.tv.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * TV 客厅远距暗环境专属高对比色彩令牌：
 * 明确区分 普通态 / 当前页面选中态 / 遥控器焦点态 / 正在播放态 / 已看完态。
 */
object TvColors {
    val Background = Color(0xFF0B0F0D)
    val RailBackground = Color(0xFF111714)
    val Surface = Color(0xFF18201C)
    val SurfaceElevated = Color(0xFF1F2A24)
    val SurfaceFocused = Color(0xFF25352C)
    val SurfaceSelected = Color(0xFF142B1D)

    val AccentGreen = Color(0xFF1DB954)
    val AccentGreenSoft = Color(0x2E1DB954)
    val FocusBorder = Color(0xFF22E066)
    val FocusBorderOnAccent = Color(0xFFFFFFFF)
    val SubtleBorder = Color(0xFF28352E)

    val TextPrimary = Color(0xFFF5F8F6)
    val TextSecondary = Color(0xFFB5C2BA)
    val TextMuted = Color(0xFF818F87)

    val WarningAmber = Color(0xFFF5A623)
    val ErrorRed = Color(0xFFFF6B6B)
    val LinkPublicBlue = Color(0xFF64B5F6)
}

@Immutable
data class TvTypography(
    val pageTitle: TextStyle,
    val sectionTitle: TextStyle,
    val navLabel: TextStyle,
    val cardTitle: TextStyle,
    val subtitle: TextStyle,
    val badge: TextStyle,
    val playerTitle: TextStyle,
    val playerTime: TextStyle,
    val codeDisplay: TextStyle
) {
    companion object {
        fun fromSpec(spec: TvLayoutSpec): TvTypography {
            val m = spec.effectiveFontMultiplier
            fun scaled(baseSp: Float) = (baseSp * m).roundToInt().coerceAtLeast(13).sp
            fun lh(baseSp: Float, ratio: Float) = (baseSp * m * ratio).roundToInt().coerceAtLeast(16).sp

            return TvTypography(
                pageTitle = TextStyle(
                    fontSize = scaled(28f),
                    lineHeight = lh(28f, 1.22f),
                    fontWeight = FontWeight.Bold,
                    color = TvColors.TextPrimary
                ),
                sectionTitle = TextStyle(
                    fontSize = scaled(22f),
                    lineHeight = lh(22f, 1.25f),
                    fontWeight = FontWeight.Bold,
                    color = TvColors.TextPrimary
                ),
                navLabel = TextStyle(
                    fontSize = scaled(18f),
                    lineHeight = lh(18f, 1.22f),
                    fontWeight = FontWeight.SemiBold,
                    color = TvColors.TextSecondary
                ),
                cardTitle = TextStyle(
                    fontSize = scaled(19f),
                    lineHeight = lh(19f, 1.28f),
                    fontWeight = FontWeight.SemiBold,
                    color = TvColors.TextPrimary
                ),
                subtitle = TextStyle(
                    fontSize = scaled(15f),
                    lineHeight = lh(15f, 1.32f),
                    fontWeight = FontWeight.Normal,
                    color = TvColors.TextSecondary
                ),
                badge = TextStyle(
                    fontSize = scaled(13f),
                    lineHeight = lh(13f, 1.18f),
                    fontWeight = FontWeight.Bold,
                    color = TvColors.TextPrimary
                ),
                playerTitle = TextStyle(
                    fontSize = scaled(25f),
                    lineHeight = lh(25f, 1.22f),
                    fontWeight = FontWeight.Bold,
                    color = TvColors.TextPrimary
                ),
                playerTime = TextStyle(
                    fontSize = scaled(19f),
                    lineHeight = lh(19f, 1.20f),
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = TvColors.TextPrimary
                ),
                codeDisplay = TextStyle(
                    fontSize = scaled(36f),
                    lineHeight = lh(36f, 1.15f),
                    fontWeight = FontWeight.ExtraBold,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 3.sp,
                    color = TvColors.AccentGreen
                )
            )
        }
    }
}

private val TvDarkColorScheme = darkColorScheme(
    primary = TvColors.AccentGreen,
    background = TvColors.Background,
    surface = TvColors.Surface,
    onPrimary = Color.Black,
    onBackground = TvColors.TextPrimary,
    onSurface = TvColors.TextPrimary,
    error = TvColors.ErrorRed
)

val LocalTvLayoutSpec = staticCompositionLocalOf {
    TvLayoutSpec.compute(1280f, 720f, TvFontScale.STANDARD)
}

val LocalTvTypography = staticCompositionLocalOf {
    TvTypography.fromSpec(TvLayoutSpec.compute(1280f, 720f, TvFontScale.STANDARD))
}

val LocalTvFontScale = staticCompositionLocalOf {
    TvFontScale.STANDARD
}

object TvTheme {
    val layout: TvLayoutSpec
        @Composable get() = LocalTvLayoutSpec.current

    val typography: TvTypography
        @Composable get() = LocalTvTypography.current

    val fontScale: TvFontScale
        @Composable get() = LocalTvFontScale.current
}

@Composable
fun TvTheme(
    layoutSpec: TvLayoutSpec,
    content: @Composable () -> Unit
) {
    val typography = TvTypography.fromSpec(layoutSpec)
    CompositionLocalProvider(
        LocalTvLayoutSpec provides layoutSpec,
        LocalTvTypography provides typography,
        LocalTvFontScale provides layoutSpec.fontScale
    ) {
        MaterialTheme(
            colorScheme = TvDarkColorScheme,
            content = content
        )
    }
}
