package com.maifeipin.webmusic.tv.ui.navigation

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.tv.ui.focus.TvFocusDefaults
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme

/**
 * TV 左侧 7 大固定导航目标（可扩展结构，预留后续 IPTV / 直播入口）。
 */
enum class TvNavDestination(
    val id: String,
    val label: String,
    val icon: ImageVector
) {
    HOME("home", "首页", Icons.Default.Home),
    VIDEO("video", "视频", Icons.Default.Movie),
    MUSIC("music", "音乐", Icons.Default.MusicNote),
    FAVORITES("favorites", "收藏", Icons.Default.Star),
    DIRECTORIES("directories", "目录", Icons.Default.Folder),
    SEARCH("search", "搜索", Icons.Default.Search),
    SETTINGS("settings", "设置", Icons.Default.Settings);

    companion object {
        fun fromId(id: String): TvNavDestination? = values().firstOrNull { it.id == id }
    }
}

/**
 * 可扩展导航描述项：未来接入 Dispatcharr IPTV / EPG 直播时，只需注册新项即可挂载到侧栏，
 * 无需重构导航框架与焦点路由。
 */
data class TvNavItem(
    val id: String,
    val label: String,
    val icon: ImageVector,
    val destination: TvNavDestination? = null
)

object TvNavRegistry {
    fun defaultItems(): List<TvNavItem> = TvNavDestination.values().map {
        TvNavItem(id = it.id, label = it.label, icon = it.icon, destination = it)
    }
}

/**
 * TV 常显自适应左侧导航栏：
 * - 宽度随 TvLayoutSpec 自适应（176dp / 208dp / 240dp），图标与文字常显，左右切焦画面零抖动；
 * - 严格区分 普通态 / 当前页面选中态（绿字+淡绿底+左绿条） / 遥控器焦点态（提亮底+3dp描边+1.03x放大）；
 * - 侧栏上下方向键仅移动焦点，按「确认键」才真正切换页面（避免快速经过多个栏目反复触发网络请求）；
 * - 顶/底边界 Clamp 防逃逸；右键平滑将焦点移回右侧内容区。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvLeftNavRail(
    items: List<TvNavItem>,
    selectedDestination: TvNavDestination,
    railFocusRequesters: Map<TvNavDestination, FocusRequester>,
    currentAudioSong: MediaFileDto?,
    isAudioPlaying: Boolean,
    onSelectDestination: (TvNavDestination) -> Unit,
    onMoveFocusToContent: () -> Unit,
    onMiniPlayerClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val miniPlayerFocusRequester = remember { FocusRequester() }

    Column(
        modifier = modifier
            .width(layout.railWidthDp.dp)
            .fillMaxHeight()
            .background(TvColors.RailBackground)
            .padding(
                top = layout.overscanVerticalDp.dp,
                bottom = layout.overscanVerticalDp.dp,
                start = 14.dp,
                end = 14.dp
            )
            .focusGroup(),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // 顶部品牌标识
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(TvColors.AccentGreen),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.GraphicEq,
                        contentDescription = null,
                        tint = Color.Black,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column {
                    Text(
                        text = "WebMusic",
                        style = typography.navLabel.copy(
                            color = TvColors.TextPrimary,
                            fontWeight = FontWeight.ExtraBold
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "TV",
                        style = typography.badge.copy(color = TvColors.AccentGreen),
                        maxLines = 1
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // 7 大导航项
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items.forEachIndexed { idx, item ->
                    val dest = item.destination ?: return@forEachIndexed
                    val isSelected = dest == selectedDestination
                    val requester = railFocusRequesters[dest] ?: remember(dest) { FocusRequester() }
                    val isFirst = idx == 0
                    val isLast = idx == items.lastIndex && currentAudioSong == null

                    TvNavRailRow(
                        item = item,
                        selected = isSelected,
                        modifier = Modifier
                            .focusRequester(requester)
                            .focusProperties {
                                left = FocusRequester.Cancel
                                if (isFirst) up = FocusRequester.Cancel
                                if (isLast) down = FocusRequester.Cancel
                                if (idx == items.lastIndex && currentAudioSong != null) {
                                    down = miniPlayerFocusRequester
                                }
                            },
                        onConfirm = { onSelectDestination(dest) },
                        onMoveRight = onMoveFocusToContent
                    )
                }
            }
        }

        // 侧栏底部：有音频会话时常驻迷你播控卡
        if (currentAudioSong != null) {
            Column(modifier = Modifier.fillMaxWidth()) {
                HorizontalDivider(
                    color = TvColors.SubtleBorder,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
                TvRailMiniPlayerCard(
                    song = currentAudioSong,
                    isPlaying = isAudioPlaying,
                    modifier = Modifier
                        .focusRequester(miniPlayerFocusRequester)
                        .focusProperties {
                            left = FocusRequester.Cancel
                            down = FocusRequester.Cancel
                        },
                    onConfirm = onMiniPlayerClick,
                    onMoveRight = onMoveFocusToContent
                )
            }
        }
    }
}

@Composable
private fun TvNavRailRow(
    item: TvNavItem,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onConfirm: () -> Unit,
    onMoveRight: () -> Unit
) {
    var isFocused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (isFocused) TvFocusDefaults.RAIL_FOCUS_SCALE else 1f,
        animationSpec = tween(durationMillis = TvFocusDefaults.FOCUS_ANIM_DURATION_MS),
        label = "railScale"
    )
    val interactionSource = remember { MutableInteractionSource() }

    val bgColor = when {
        isFocused -> TvColors.SurfaceFocused
        selected -> TvColors.SurfaceSelected
        else -> Color.Transparent
    }
    val border = when {
        isFocused -> BorderStroke(TvFocusDefaults.FOCUS_BORDER_WIDTH, TvColors.FocusBorder)
        selected -> BorderStroke(1.dp, TvColors.AccentGreen.copy(alpha = 0.45f))
        else -> null
    }
    val contentColor = when {
        isFocused -> TvColors.TextPrimary
        selected -> TvColors.AccentGreen
        else -> TvColors.TextSecondary
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .zIndex(if (isFocused) 1f else 0f)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .onFocusChanged { isFocused = it.isFocused }
            .onPreviewKeyEvent { event ->
                when (event.key) {
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (event.type == KeyEventType.KeyUp) onConfirm()
                        true
                    }
                    Key.DirectionRight -> {
                        if (event.type == KeyEventType.KeyDown) onMoveRight()
                        true
                    }
                    else -> false
                }
            }
            .focusable(interactionSource = interactionSource)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onConfirm
            ),
        shape = RoundedCornerShape(12.dp),
        color = bgColor,
        border = border
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 左侧当前页面指示条（区分当前页面选中态与焦点态）
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(22.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (selected) TvColors.AccentGreen else Color.Transparent)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Icon(
                imageVector = item.icon,
                contentDescription = item.label,
                tint = contentColor,
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = item.label,
                style = TvTheme.typography.navLabel.copy(
                    color = contentColor,
                    fontWeight = if (selected || isFocused) FontWeight.Bold else FontWeight.Medium
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TvRailMiniPlayerCard(
    song: MediaFileDto,
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
    onConfirm: () -> Unit,
    onMoveRight: () -> Unit
) {
    var isFocused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { isFocused = it.isFocused }
            .onPreviewKeyEvent { event ->
                when (event.key) {
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (event.type == KeyEventType.KeyUp) onConfirm()
                        true
                    }
                    Key.DirectionRight -> {
                        if (event.type == KeyEventType.KeyDown) onMoveRight()
                        true
                    }
                    else -> false
                }
            }
            .focusable(interactionSource = interactionSource)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onConfirm
            ),
        shape = RoundedCornerShape(12.dp),
        color = if (isFocused) TvColors.SurfaceFocused else TvColors.Surface,
        border = BorderStroke(
            width = if (isFocused) TvFocusDefaults.FOCUS_BORDER_WIDTH else 1.dp,
            color = if (isFocused) TvColors.FocusBorder else TvColors.AccentGreen.copy(alpha = 0.45f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(TvColors.AccentGreen),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (isPlaying) "正在播放" else "已暂停",
                    tint = Color.Black,
                    modifier = Modifier.size(20.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = song.title?.ifBlank { null } ?: "正在播放",
                    style = TvTheme.typography.subtitle.copy(
                        color = TvColors.TextPrimary,
                        fontWeight = FontWeight.SemiBold
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (isPlaying) "播放中 · 确认开全屏歌词" else "已暂停 · 确认开全屏歌词",
                    style = TvTheme.typography.badge.copy(color = TvColors.AccentGreen),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
