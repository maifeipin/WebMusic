package com.maifeipin.webmusic.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.request.ImageRequest
import com.maifeipin.webmusic.core.network.VideoWorkFormatter
import com.maifeipin.webmusic.ui.theme.GreenPrimary
import java.util.Locale
import kotlin.math.abs

/**
 * 统一受信任服务端图片 Bearer 鉴权构建器（:core:ui 共享工具）：
 * 严格校验 URI Origin（协议 + 小写主机 + 有效端口）完全一致，杜绝前缀域名欺骗或协议降级泄露 Token。
 */
fun ImageRequest.Builder.applyTrustedBearerAuth(
    imageUrl: String?,
    serverUrl: String?,
    authToken: String?
): ImageRequest.Builder {
    if (!authToken.isNullOrBlank() && VideoWorkFormatter.isSameTrustedOrigin(imageUrl, serverUrl)) {
        addHeader("Authorization", "Bearer $authToken")
    }
    return this
}

private val CinemaFallbackPalettes = listOf(
    Color(0xFF1D4433) to Color(0xFF0C1813),
    Color(0xFF1D3557) to Color(0xFF0D1624),
    Color(0xFF4A2F1D) to Color(0xFF1A110B),
    Color(0xFF3C234B) to Color(0xFF150D1B),
    Color(0xFF4B242B) to Color(0xFF1A0E11),
    Color(0xFF1C4348) to Color(0xFF0C191B)
)

fun cinemaPaletteForSeed(seed: Int): Pair<Color, Color> =
    CinemaFallbackPalettes[abs(seed) % CinemaFallbackPalettes.size]

fun cinemaMonogramOf(title: String?): String {
    val clean = title?.trim().orEmpty()
    if (clean.isEmpty()) return "影"
    val stripped = clean.replace(Regex("^[^\\p{L}\\p{N}]+"), "").ifEmpty { clean }
    return stripped.take(2).uppercase(Locale.US)
}

/**
 * 影院风格默认横版封面占位（层次渐变 + 胶片水印 + 圆角双字徽记），与 TV 端视觉体系保持一致。
 */
@Composable
fun CinemaDefaultLandscapeCover(
    title: String?,
    seed: Int,
    badgeSize: Dp = 42.dp,
    badgeFontSize: TextUnit = 14.sp,
    badgeCornerRadius: Dp = 12.dp,
    watermarkSize: Dp = 52.dp,
    modifier: Modifier = Modifier
) {
    val palette = cinemaPaletteForSeed(seed)
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.linearGradient(
                    listOf(palette.first.copy(alpha = 0.85f), palette.second)
                )
            )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        listOf(Color.White.copy(alpha = 0.10f), Color.Transparent)
                    )
                )
        )
        Icon(
            imageVector = Icons.Default.Movie,
            contentDescription = null,
            tint = Color.White.copy(alpha = 0.11f),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 6.dp, bottom = 4.dp)
                .size(watermarkSize)
        )
        if (badgeSize > 0.dp) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(badgeSize)
                    .clip(RoundedCornerShape(badgeCornerRadius))
                    .background(Color.Black.copy(alpha = 0.34f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = cinemaMonogramOf(title),
                    color = GreenPrimary.copy(alpha = 0.92f),
                    fontSize = badgeFontSize,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1
                )
            }
        }
    }
}

private val GenreZhMap = mapOf(
    "action" to "动作",
    "adventure" to "冒险",
    "action & adventure" to "动作冒险",
    "animation" to "动画",
    "comedy" to "喜剧",
    "crime" to "犯罪",
    "documentary" to "纪录",
    "drama" to "剧情",
    "family" to "家庭",
    "fantasy" to "奇幻",
    "history" to "历史",
    "horror" to "恐怖",
    "kids" to "少儿",
    "music" to "音乐",
    "mystery" to "悬疑",
    "news" to "新闻",
    "reality" to "真人秀",
    "romance" to "爱情",
    "science fiction" to "科幻",
    "sci-fi" to "科幻",
    "sci-fi & fantasy" to "科幻奇幻",
    "soap" to "肥皂剧",
    "talk" to "脱口秀",
    "thriller" to "惊悚",
    "tv movie" to "电视电影",
    "war" to "战争",
    "war & politics" to "战争政治",
    "western" to "西部"
)

fun localizeGenreLabel(raw: String?): String {
    val clean = raw?.trim().orEmpty()
    if (clean.isEmpty()) return ""
    return GenreZhMap[clean.lowercase(Locale.US)] ?: clean
}
