package com.maifeipin.webmusic.ui.video

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.maifeipin.webmusic.core.network.MediaArtworkLookupItemDto
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.VideoWorkFormatter
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.ui.components.CinemaDefaultLandscapeCover
import com.maifeipin.webmusic.ui.components.applyTrustedBearerAuth
import com.maifeipin.webmusic.ui.theme.GreenPrimary

/**
 * 手机「继续观看」横向 16:9 卡片带（已接入真实影视剧照/海报 + 受信任同源 Bearer 鉴权 + 影院默认封面）。
 */
@Composable
fun ContinueWatchingRow(
    records: List<VideoWatchRecord>,
    nextUpByMediaId: Map<Int, MediaFileDto>,
    activeServerUrl: String,
    workArtworkByMediaId: Map<Int, MediaArtworkLookupItemDto> = emptyMap(),
    authToken: String? = null,
    onRequestArtworkForMediaIds: (Collection<Int>) -> Unit = {},
    onResumeRecord: (VideoWatchRecord, MediaFileDto?) -> Unit,
    onViewAllClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (records.isEmpty()) return

    val context = LocalContext.current
    val mediaIdsKey = remember(records, nextUpByMediaId) {
        buildList {
            for (rec in records) {
                add(rec.mediaId)
                nextUpByMediaId[rec.mediaId]?.id?.let { add(it) }
            }
        }.distinct()
    }
    LaunchedEffect(mediaIdsKey, activeServerUrl, authToken) {
        if (mediaIdsKey.isNotEmpty() && !authToken.isNullOrBlank()) {
            onRequestArtworkForMediaIds(mediaIdsKey)
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "继续观看",
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onViewAllClick() }
                    .padding(horizontal = 4.dp, vertical = 2.dp)
            ) {
                Text("全部", color = Color(0xFF9EA6B2), fontSize = 12.sp)
                Icon(
                    imageVector = Icons.Default.ChevronRight,
                    contentDescription = null,
                    tint = Color(0xFF9EA6B2),
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(records, key = { "cw_${it.mediaId}" }) { rec ->
                val dynamicNext = if (rec.status == PersistedWatchStatus.COMPLETED) nextUpByMediaId[rec.mediaId] else null
                val targetId = dynamicNext?.id ?: rec.mediaId
                val displayTitle = dynamicNext?.title ?: rec.title
                val badge = VideoEpisodeSorter.extractEpisodeKey(
                    dynamicNext?.filePath ?: rec.filePath,
                    displayTitle
                ).badge
                val workArtwork = workArtworkByMediaId[targetId] ?: workArtworkByMediaId[rec.mediaId]
                val coverUrl = remember(activeServerUrl, workArtwork, dynamicNext?.coverArt, rec.coverArt) {
                    VideoWorkFormatter.resolveFullArtworkUrl(
                        activeServerUrl,
                        workArtwork?.preferredLandscapeArtwork()
                    ) ?: WebMusicNetwork.buildCoverUrl(activeServerUrl, dynamicNext?.coverArt ?: rec.coverArt)
                }
                val statusLabel = when {
                    dynamicNext != null -> "继续下一集"
                    rec.status == PersistedWatchStatus.COMPLETED -> "✓ 已看完 · 重看"
                    rec.positionMs > 0L -> "已看 ${VideoProgressStore.formatPosition(rec.positionMs)}"
                    else -> "继续播放"
                }

                Column(
                    modifier = Modifier
                        .width(172.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onResumeRecord(rec, dynamicNext) }
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                            .clip(RoundedCornerShape(10.dp))
                    ) {
                        if (!coverUrl.isNullOrBlank()) {
                            AsyncImage(
                                model = ImageRequest.Builder(context)
                                    .data(coverUrl)
                                    .applyTrustedBearerAuth(coverUrl, activeServerUrl, authToken)
                                    .crossfade(true)
                                    .build(),
                                contentDescription = displayTitle,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(
                                        Brush.verticalGradient(
                                            listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f))
                                        )
                                    )
                            )
                        } else {
                            CinemaDefaultLandscapeCover(
                                title = displayTitle,
                                seed = targetId
                            )
                        }

                        if (!badge.isNullOrBlank()) {
                            Surface(
                                color = Color.Black.copy(alpha = 0.72f),
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(6.dp)
                            ) {
                                Text(
                                    text = badge,
                                    color = Color.White,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                )
                            }
                        }

                        if (rec.contextRecursive) {
                            Surface(
                                color = GreenPrimary.copy(alpha = 0.90f),
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(6.dp)
                            ) {
                                Text(
                                    text = "连播",
                                    color = Color.Black,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                        }

                        // 底部进度条
                        val barFraction = if (dynamicNext != null) 0f else rec.progressFraction
                        if (barFraction > 0f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(3.dp)
                                    .align(Alignment.BottomCenter)
                                    .background(Color.White.copy(alpha = 0.24f))
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(barFraction.coerceIn(0f, 1f))
                                        .fillMaxHeight()
                                        .background(GreenPrimary)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = displayTitle,
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        if (dynamicNext != null) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null,
                                tint = GreenPrimary,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                        Text(
                            text = statusLabel,
                            color = if (dynamicNext != null || rec.status == PersistedWatchStatus.IN_PROGRESS) GreenPrimary else Color.Gray,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}
