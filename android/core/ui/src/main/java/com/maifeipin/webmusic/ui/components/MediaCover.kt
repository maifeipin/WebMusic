package com.maifeipin.webmusic.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.ui.theme.GreenPrimary

/**
 * 统一音频/媒体缩略封面组件（阶段 2）：
 * - 有 coverArt 时使用 Coil 异步加载真实封面；
 * - 无封面或加载中展示柔和深色渐变占位块，彻底告别满屏单调灰圆图标；
 * - 正在播放当前曲目时显示绿色边框与动态音波角标，视觉焦点清晰。
 */
@Composable
fun MediaCover(
    coverUrl: String?,
    isCurrent: Boolean,
    isPlaying: Boolean,
    isVideo: Boolean = false,
    size: Dp = 46.dp,
    cornerRadius: Dp = 8.dp,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(cornerRadius)
    val bgBrush = if (isCurrent) {
        Brush.linearGradient(listOf(Color(0xFF1A3A24), Color(0xFF102418)))
    } else if (isVideo) {
        Brush.linearGradient(listOf(Color(0xFF232933), Color(0xFF171A20)))
    } else {
        Brush.linearGradient(listOf(Color(0xFF272B32), Color(0xFF1A1D22)))
    }

    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(bgBrush)
            .then(
                if (isCurrent) Modifier.border(1.5.dp, GreenPrimary, shape)
                else Modifier.border(0.6.dp, Color(0xFF32373F), shape)
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = if (isVideo) Icons.Default.PlayCircleOutline else Icons.Default.MusicNote,
            contentDescription = null,
            tint = if (isCurrent) GreenPrimary else Color(0xFF7B838E),
            modifier = Modifier.size(size * 0.48f)
        )

        if (!coverUrl.isNullOrBlank()) {
            AsyncImage(
                model = coverUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }

        if (isCurrent) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = if (coverUrl.isNullOrBlank()) 0.15f else 0.45f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Default.Equalizer else Icons.Default.MusicNote,
                    contentDescription = "播放中",
                    tint = GreenPrimary,
                    modifier = Modifier.size(size * 0.48f)
                )
            }
        }
    }
}

/**
 * 紧凑小型状态标识组（音质徽章 + 已离线/本机微型徽章），替代独立常驻下载完成按钮，为标题留出更多空间。
 */
@Composable
fun CompactMediaBadges(
    song: MediaFileDto,
    isDownloaded: Boolean,
    isImported: Boolean = false,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        val badge = song.shortQualityBadge()
        if (badge != null) {
            val isHiRes = badge == "Hi-Res"
            val isLossless = song.isLosslessQuality()
            val accent = when {
                isHiRes -> Color(0xFFFFC107)
                isLossless -> GreenPrimary
                else -> Color(0xFF9EA6B2)
            }
            Surface(
                color = accent.copy(alpha = 0.14f),
                shape = RoundedCornerShape(4.dp),
                border = BorderStroke(0.5.dp, accent.copy(alpha = 0.45f))
            ) {
                Text(
                    text = badge,
                    color = accent,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                )
            }
        }

        if (isImported) {
            Surface(
                color = GreenPrimary.copy(alpha = 0.14f),
                shape = RoundedCornerShape(4.dp),
                border = BorderStroke(0.5.dp, GreenPrimary.copy(alpha = 0.45f))
            ) {
                Text(
                    text = "本机",
                    color = GreenPrimary,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                )
            }
        } else if (isDownloaded) {
            Icon(
                imageVector = Icons.Default.CloudDone,
                contentDescription = "已离线",
                tint = GreenPrimary.copy(alpha = 0.85f),
                modifier = Modifier.size(13.dp)
            )
        }
    }
}
