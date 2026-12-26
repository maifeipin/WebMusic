package com.maifeipin.webmusic.tv.ui.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maifeipin.webmusic.core.network.SmartNetworkRouter
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.focus.TvFocusListRow
import com.maifeipin.webmusic.tv.ui.focus.TvRestoreListFocusEffect
import com.maifeipin.webmusic.tv.ui.focus.rememberTvItemFocusRegistry
import com.maifeipin.webmusic.tv.ui.focus.tvFocusItem
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.components.VideoPlayerCoreHandle
import com.maifeipin.webmusic.ui.video.player.NextEpisodeCountdownState
import com.maifeipin.webmusic.ui.video.player.VideoAspectMode
import com.maifeipin.webmusic.ui.video.player.VideoEngineMode
import com.maifeipin.webmusic.ui.video.player.VideoEngineType
import com.maifeipin.webmusic.ui.video.player.VideoFallbackEngine
import kotlinx.coroutines.delay

enum class TvSettingsSection(val label: String) {
    SPEED("倍速"),
    ASPECT("比例"),
    AUDIO("音轨"),
    SUBTITLE("字幕"),
    ENGINE("内核")
}

/**
 * TV 选集与最近观看侧边抽屉：
 * 打开时自动滚动并将遥控器焦点精准落位在当前播放剧集，操作期间由宿主禁止自动隐藏控制栏。
 */
@Composable
internal fun TvPlayerEpisodeDrawer(
    core: VideoPlayerCoreHandle,
    recentVideos: List<VideoWatchRecord>,
    onClose: () -> Unit,
    onInteraction: () -> Unit
) {
    val typography = TvTheme.typography
    val layout = TvTheme.layout
    var activeTab by remember(core.effectivePlaylist.size) {
        mutableIntStateOf(if (core.effectivePlaylist.size > 1) 0 else 1)
    }
    val listState = rememberLazyListState()
    val registry = rememberTvItemFocusRegistry()
    val fallbackFocus = remember { FocusRequester() }

    val itemKeys = remember(activeTab, core.effectivePlaylist, recentVideos) {
        if (activeTab == 0) core.effectivePlaylist.map { "ep_${it.id}" }
        else recentVideos.map { "rec_${it.mediaId}" }
    }
    val explicitTargetKey = if (activeTab == 0) "ep_${core.song.id}" else "rec_${core.song.id}"

    TvRestoreListFocusEffect(
        restoreToken = "$activeTab|${core.song.id}",
        listState = listState,
        itemKeys = itemKeys,
        snapshot = null,
        explicitTargetKey = explicitTargetKey.takeIf { it in itemKeys } ?: itemKeys.firstOrNull(),
        registry = registry,
        fallbackRequester = fallbackFocus,
        enabled = true
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
    ) {
        Surface(
            color = TvColors.SurfaceElevated.copy(alpha = 0.96f),
            shape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp),
            border = BorderStroke(1.dp, TvColors.SubtleBorder),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .fillMaxWidth(if (layout.videoGridColumns <= 2) 0.56f else 0.46f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 22.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        if (core.effectivePlaylist.size > 1) {
                            item(key = "tab_ep") {
                                TvActionChip(
                                    label = "选集 (${core.currentIndex + 1}/${core.effectivePlaylist.size})",
                                    selected = activeTab == 0,
                                    modifier = Modifier.focusRequester(fallbackFocus),
                                    onFocused = onInteraction,
                                    onClick = {
                                        onInteraction()
                                        activeTab = 0
                                    }
                                )
                            }
                        }
                        item(key = "tab_recent") {
                            TvActionChip(
                                label = "最近观看 (${recentVideos.size})",
                                selected = activeTab == 1,
                                modifier = if (core.effectivePlaylist.size <= 1) Modifier.focusRequester(fallbackFocus) else Modifier,
                                onFocused = onInteraction,
                                onClick = {
                                    onInteraction()
                                    activeTab = 1
                                }
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TvActionChip(
                        label = "关闭",
                        icon = Icons.Default.Close,
                        onFocused = onInteraction,
                        onClick = onClose
                    )
                }

                VideoEpisodeSorter.parentDirectoryOf(core.song.filePath)?.substringAfterLast('/')?.let { dirName ->
                    if (activeTab == 0) {
                        Text(
                            text = dirName,
                            style = typography.subtitle.copy(color = TvColors.TextMuted),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (activeTab == 0) {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        itemsIndexed(core.effectivePlaylist, key = { _, ep -> "ep_${ep.id}" }) { idx, ep ->
                            val itemKey = "ep_${ep.id}"
                            val isCurrent = ep.id == core.song.id
                            val badge = remember(ep.id, ep.filePath, ep.title) {
                                VideoEpisodeSorter.extractEpisodeKey(ep.filePath, ep.title).badge ?: "#${idx + 1}"
                            }
                            TvFocusListRow(
                                selected = isCurrent,
                                modifier = Modifier.tvFocusItem(registry, itemKey),
                                onFocused = onInteraction,
                                onClick = {
                                    onInteraction()
                                    onClose()
                                    core.selectEpisode(ep)
                                }
                            ) { _ ->
                                Surface(
                                    color = if (isCurrent) TvColors.AccentGreen else Color.White.copy(alpha = 0.14f),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        text = badge,
                                        style = typography.badge.copy(
                                            color = if (isCurrent) Color.Black else TvColors.TextPrimary,
                                            fontWeight = FontWeight.Bold
                                        ),
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = ep.title ?: VideoEpisodeSorter.baseNameOf(ep.filePath, null),
                                        style = typography.cardTitle.copy(
                                            color = if (isCurrent) TvColors.AccentGreen else TvColors.TextPrimary
                                        ),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (isCurrent) {
                                        Text(
                                            text = "正在播放",
                                            style = typography.badge.copy(color = TvColors.AccentGreen)
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    if (recentVideos.isEmpty()) {
                        Box(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "暂无最近观看记录",
                                style = typography.subtitle.copy(color = TvColors.TextMuted)
                            )
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            itemsIndexed(recentVideos, key = { _, rec -> "rec_${rec.mediaId}" }) { _, entry ->
                                val itemKey = "rec_${entry.mediaId}"
                                val isCurrent = entry.mediaId == core.song.id
                                val savedPos = if (entry.status == PersistedWatchStatus.IN_PROGRESS) entry.positionMs else 0L
                                TvFocusListRow(
                                    selected = isCurrent,
                                    modifier = Modifier.tvFocusItem(registry, itemKey),
                                    onFocused = onInteraction,
                                    onClick = {
                                        onInteraction()
                                        onClose()
                                        core.selectRecent(entry)
                                    }
                                ) { _ ->
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = entry.title,
                                            style = typography.cardTitle.copy(
                                                color = if (isCurrent) TvColors.AccentGreen else TvColors.TextPrimary
                                            ),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        val sub = when {
                                            isCurrent -> "正在播放"
                                            entry.status == PersistedWatchStatus.COMPLETED -> "✓ 已看完"
                                            savedPos > 0L -> "看到 ${VideoProgressStore.formatPosition(savedPos)}"
                                            else -> "从头播放"
                                        }
                                        Text(
                                            text = sub,
                                            style = typography.subtitle.copy(
                                                color = if (isCurrent || savedPos > 0L) TvColors.AccentGreen else TvColors.TextMuted
                                            ),
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * TV 播放设置侧边抽屉：覆盖倍速、五档真实画面比例、音轨、字幕（含显式关闭）与播放内核切换。
 * 无菜单键遥控器也可从底部快捷栏一键进入任意分区。
 */
@Composable
internal fun TvPlayerSettingsDrawer(
    core: VideoPlayerCoreHandle,
    initialSection: TvSettingsSection,
    onOpenDiagnostics: () -> Unit,
    onClose: () -> Unit,
    onInteraction: () -> Unit
) {
    val typography = TvTheme.typography
    val layout = TvTheme.layout
    var section by remember(initialSection) { mutableStateOf(initialSection) }
    val firstOptionFocus = remember { FocusRequester() }

    LaunchedEffect(section) {
        delay(40L)
        runCatching { firstOptionFocus.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
    ) {
        Surface(
            color = TvColors.SurfaceElevated.copy(alpha = 0.96f),
            shape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp),
            border = BorderStroke(1.dp, TvColors.SubtleBorder),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .fillMaxWidth(if (layout.videoGridColumns <= 2) 0.56f else 0.46f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 22.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "播放设置",
                        style = typography.sectionTitle
                    )
                    TvActionChip(
                        label = "关闭",
                        icon = Icons.Default.Close,
                        onFocused = onInteraction,
                        onClick = onClose
                    )
                }

                // 分区导航（横向滚动，确保超大字号下每个焦点按钮完整可见）
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    itemsIndexed(TvSettingsSection.values().toList(), key = { _, s -> s.name }) { _, item ->
                        val icon = when (item) {
                            TvSettingsSection.SPEED -> Icons.Default.Speed
                            TvSettingsSection.ASPECT -> Icons.Default.AspectRatio
                            TvSettingsSection.AUDIO -> Icons.Default.Audiotrack
                            TvSettingsSection.SUBTITLE -> Icons.Default.Subtitles
                            TvSettingsSection.ENGINE -> Icons.Default.Tune
                        }
                        TvActionChip(
                            label = item.label,
                            icon = icon,
                            selected = section == item,
                            onFocused = onInteraction,
                            onClick = {
                                onInteraction()
                                section = item
                            }
                        )
                    }
                }

                HorizontalDivider(color = TvColors.SubtleBorder)

                LazyColumn(
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    when (section) {
                        TvSettingsSection.SPEED -> {
                            val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
                            itemsIndexed(speeds, key = { _, s -> "spd_$s" }) { idx, spd ->
                                val selected = kotlin.math.abs(core.playbackSpeed - spd) < 0.01f
                                TvSettingsOptionRow(
                                    title = TvPlayerHudMath.formatSpeedChip(spd),
                                    subtitle = when (spd) {
                                        0.75f -> "慢速精听 / 学习"
                                        1.0f -> "标准原速（默认）"
                                        1.25f -> "轻快追剧"
                                        1.5f -> "高效快看"
                                        else -> "极速倍速"
                                    },
                                    selected = selected,
                                    modifier = if (selected || (idx == 1 && speeds.none { kotlin.math.abs(core.playbackSpeed - it) < 0.01f })) {
                                        Modifier.focusRequester(firstOptionFocus)
                                    } else {
                                        Modifier
                                    },
                                    onFocused = onInteraction,
                                    onClick = {
                                        onInteraction()
                                        core.setPlaybackSpeed(spd)
                                    }
                                )
                            }
                        }

                        TvSettingsSection.ASPECT -> {
                            val modes = VideoAspectMode.values().toList()
                            itemsIndexed(modes, key = { _, m -> "asp_${m.name}" }) { _, mode ->
                                val selected = core.aspectMode == mode
                                TvSettingsOptionRow(
                                    title = mode.label,
                                    subtitle = when (mode) {
                                        VideoAspectMode.FIT -> "保持原始显示比例，完整显示不裁切不拉伸"
                                        VideoAspectMode.FILL -> "保持原始比例放大铺满屏幕（居中裁切）"
                                        VideoAspectMode.RATIO_16_9 -> "强制按 16:9 宽屏比例显示"
                                        VideoAspectMode.RATIO_4_3 -> "强制按 4:3 传统电视比例显示"
                                        VideoAspectMode.ORIGINAL -> "按原始显示像素呈现，超屏时等比缩小"
                                    },
                                    selected = selected,
                                    modifier = if (selected) Modifier.focusRequester(firstOptionFocus) else Modifier,
                                    onFocused = onInteraction,
                                    onClick = {
                                        onInteraction()
                                        core.setAspectMode(mode)
                                    }
                                )
                            }
                        }

                        TvSettingsSection.AUDIO -> {
                            if (core.audioTracks.isEmpty()) {
                                item(key = "audio_empty") {
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = Color.White.copy(alpha = 0.05f),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = "当前片源仅有默认单音轨或轨道尚未加载完成",
                                            style = typography.subtitle.copy(color = TvColors.TextMuted),
                                            modifier = Modifier.padding(16.dp)
                                        )
                                    }
                                }
                            } else {
                                itemsIndexed(core.audioTracks, key = { _, t -> t.id }) { idx, track ->
                                    TvSettingsOptionRow(
                                        title = track.label,
                                        subtitle = if (track.isSelected) "当前正在播放（切核与下一集自动继承语言偏好）" else "点击切换音轨",
                                        selected = track.isSelected,
                                        modifier = if (track.isSelected || idx == 0) Modifier.focusRequester(firstOptionFocus) else Modifier,
                                        onFocused = onInteraction,
                                        onClick = {
                                            onInteraction()
                                            core.selectAudioTrack(track.id)
                                        }
                                    )
                                }
                            }
                        }

                        TvSettingsSection.SUBTITLE -> {
                            item(key = "sub_off") {
                                TvSettingsOptionRow(
                                    title = "关闭字幕",
                                    subtitle = "显式关闭字幕，切换播放内核或连播下一集后保持关闭",
                                    selected = core.subtitlesDisabled,
                                    modifier = if (core.subtitlesDisabled || core.subtitleTracks.isEmpty()) {
                                        Modifier.focusRequester(firstOptionFocus)
                                    } else {
                                        Modifier
                                    },
                                    onFocused = onInteraction,
                                    onClick = {
                                        onInteraction()
                                        core.selectSubtitleTrack(null)
                                    }
                                )
                            }
                            if (core.subtitleTracks.isEmpty()) {
                                item(key = "sub_none_note") {
                                    Text(
                                        text = "本片未检测到内封字幕轨道",
                                        style = typography.subtitle.copy(color = TvColors.TextMuted),
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                                    )
                                }
                            } else {
                                itemsIndexed(core.subtitleTracks, key = { _, t -> t.id }) { _, track ->
                                    val selected = !core.subtitlesDisabled && track.isSelected
                                    TvSettingsOptionRow(
                                        title = track.label,
                                        subtitle = if (selected) "当前字幕（切核与下一集自动按语言继承）" else "点击开启此字幕轨",
                                        selected = selected,
                                        modifier = if (selected) Modifier.focusRequester(firstOptionFocus) else Modifier,
                                        onFocused = onInteraction,
                                        onClick = {
                                            onInteraction()
                                            core.selectSubtitleTrack(track.id)
                                        }
                                    )
                                }
                            }
                        }

                        TvSettingsSection.ENGINE -> {
                            val modes = buildList {
                                add(VideoEngineMode.AUTO)
                                add(VideoEngineMode.FORCE_EXO)
                                if (VideoFallbackEngine.SUPPORTS_VLC_FALLBACK) {
                                    add(VideoEngineMode.FORCE_VLC)
                                }
                            }
                            itemsIndexed(modes, key = { _, m -> "eng_${m.name}" }) { _, mode ->
                                val selected = core.engineMode == mode
                                TvSettingsOptionRow(
                                    title = mode.label,
                                    subtitle = when (mode) {
                                        VideoEngineMode.AUTO -> "智能选核 + 记忆策略 + 异常自动兜底"
                                        VideoEngineMode.FORCE_EXO -> "系统硬解优先 + FFmpeg 音频扩展，低内存低延迟"
                                        VideoEngineMode.FORCE_VLC -> "LibVLC 全能兼容播放，适合老旧 AVI / 特殊编码"
                                    },
                                    selected = selected,
                                    modifier = if (selected) Modifier.focusRequester(firstOptionFocus) else Modifier,
                                    onFocused = onInteraction,
                                    onClick = {
                                        onInteraction()
                                        core.setEngineMode(mode)
                                    }
                                )
                            }
                            item(key = "eng_diag_btn") {
                                TvFocusButton(
                                    text = "查看播放诊断信息",
                                    leadingIcon = {
                                        Icon(Icons.Default.Info, null, tint = TvColors.AccentGreen, modifier = Modifier.size(20.dp))
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    onFocused = onInteraction,
                                    onClick = {
                                        onInteraction()
                                        onOpenDiagnostics()
                                    }
                                )
                            }
                            val memRoute = core.rememberedRoute
                            if (memRoute != null) {
                                item(key = "eng_clear_mem") {
                                    TvFocusButton(
                                        text = "清除本片内核记忆（当前：${memRoute.displayName}）",
                                        modifier = Modifier.fillMaxWidth(),
                                        onFocused = onInteraction,
                                        onClick = {
                                            onInteraction()
                                            core.clearRememberedRoute()
                                        }
                                    )
                                }
                            }
                            item(key = "eng_ext_btn") {
                                TvFocusButton(
                                    text = "使用外部播放器打开",
                                    leadingIcon = {
                                        Icon(Icons.Default.OpenInNew, null, tint = TvColors.TextPrimary, modifier = Modifier.size(20.dp))
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    onFocused = onInteraction,
                                    onClick = {
                                        onInteraction()
                                        core.openExternalPlayer()
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvSettingsOptionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onFocused: () -> Unit,
    onClick: () -> Unit
) {
    val typography = TvTheme.typography
    TvFocusListRow(
        selected = selected,
        modifier = modifier,
        onFocused = onFocused,
        onClick = onClick
    ) { _ ->
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = title,
                style = typography.cardTitle.copy(
                    color = if (selected) TvColors.AccentGreen else TvColors.TextPrimary
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = typography.subtitle.copy(color = TvColors.TextMuted),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (selected) {
            Spacer(modifier = Modifier.width(10.dp))
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = "已选中",
                tint = TvColors.AccentGreen,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

/**
 * TV 大屏播放诊断浮层：
 * 严格使用 TvTheme.typography 三档字号适配；无法获取的解码器/丢帧计数明确显示「未知」。
 */
@Composable
internal fun TvPlayerDiagnosticsDrawer(
    core: VideoPlayerCoreHandle,
    onClose: () -> Unit,
    onInteraction: () -> Unit
) {
    val typography = TvTheme.typography
    val layout = TvTheme.layout
    val resolvedNetRoute by SmartNetworkRouter.currentRoute.collectAsState()
    val closeFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(40L)
        runCatching { closeFocus.requestFocus() }
    }

    val vDecLabel = if (core.useNativeFallback) {
        TvPlayerHudMath.formatDecoderOrUnknown(core.vlcVideoCodecLabel)
    } else {
        TvPlayerHudMath.formatDecoderOrUnknown(
            listOfNotNull(core.exoTelemetry.videoDecoderName, core.exoTelemetry.videoMimeType)
                .joinToString(" / ")
        )
    }
    val aDecLabel = if (core.useNativeFallback) {
        TvPlayerHudMath.formatDecoderOrUnknown(core.vlcAudioCodecLabel)
    } else {
        val ch = core.exoTelemetry.audioChannelCount.takeIf { it > 0 }?.let { " · ${it}声道" }.orEmpty()
        val base = listOfNotNull(core.exoTelemetry.audioDecoderName, core.exoTelemetry.audioMimeType)
            .joinToString(" / ")
        TvPlayerHudMath.formatDecoderOrUnknown(if (base.isNotEmpty()) "$base$ch" else null)
    }
    val droppedLabel = TvPlayerHudMath.formatDroppedFramesOrUnknown(
        isDroppedFramesKnown = !core.useNativeFallback,
        droppedFrames = core.exoTelemetry.droppedFrames
    )
    val bufferLabel = if (core.capabilities.hasBufferedPosition) {
        val buf = core.currentBufferedPositionMs() ?: 0L
        val aheadMs = (buf - core.currentPositionMs()).coerceAtLeast(0L)
        "前向缓冲 %.1f 秒".format(aheadMs / 1000.0)
    } else {
        "仅加载状态（LibVLC 不推算总缓冲）"
    }
    val resLabel = core.videoResolutionText?.let {
        if (kotlin.math.abs(core.pixelWidthHeightRatio - 1.0f) > 0.02f) {
            "$it（PAR %.2f）".format(core.pixelWidthHeightRatio)
        } else {
            it
        }
    } ?: "未知"

    val rows = buildList {
        add("播放内核" to "${core.activeEngine.displayName}（${core.engineMode.label}）")
        add("选择依据" to core.activeDecision.detail.ifBlank { "未知" })
        add(
            "网络链路" to if (!core.localFilePath.isNullOrEmpty()) {
                "本机离线文件"
            } else {
                resolvedNetRoute.formatDiagnosticSummary()
            }
        )
        add("画面参数" to "$resLabel · ${core.aspectMode.label} · ${TvPlayerHudMath.formatSpeedChip(core.playbackSpeed)}")
        add("视频解码" to vDecLabel)
        add("音频解码" to aDecLabel)
        add("丢帧统计" to droppedLabel)
        add("缓冲状态" to bufferLabel)
        add("本片记忆" to (core.rememberedRoute?.displayName ?: "无（首次或已清除）"))
        add("设备能力" to core.deviceCapabilities.toDiagnosticSummary())
        val timing = core.vlcStartupTiming
        if (core.useNativeFallback && !timing.isNullOrBlank()) {
            add("起播分段" to timing)
        }
        if (core.fallbackHistory.isNotEmpty()) {
            add("切核轨迹" to core.fallbackHistory.joinToString(" → "))
        }
        add("媒体路径" to (core.song.filePath ?: "未知"))
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
    ) {
        Surface(
            color = TvColors.SurfaceElevated.copy(alpha = 0.96f),
            shape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp),
            border = BorderStroke(1.dp, TvColors.SubtleBorder),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .fillMaxWidth(if (layout.videoGridColumns <= 2) 0.62f else 0.52f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = null,
                            tint = TvColors.AccentGreen,
                            modifier = Modifier.size(26.dp)
                        )
                        Text(text = "播放诊断信息", style = typography.sectionTitle)
                    }
                    TvActionChip(
                        label = "关闭",
                        icon = Icons.Default.Close,
                        modifier = Modifier.focusRequester(closeFocus),
                        onFocused = onInteraction,
                        onClick = onClose
                    )
                }

                HorizontalDivider(color = TvColors.SubtleBorder)

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    itemsIndexed(rows, key = { idx, pair -> "diag_${idx}_${pair.first}" }) { _, (k, v) ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = Color.White.copy(alpha = 0.05f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = k,
                                    style = typography.badge.copy(color = TvColors.AccentGreen)
                                )
                                Text(
                                    text = v,
                                    style = typography.subtitle.copy(color = TvColors.TextPrimary)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * TV 4 秒自动连播下一集倒计时浮卡：支持立即播放、取消、重播本集。
 */
@Composable
internal fun TvNextEpisodeCountdownCard(
    countdown: NextEpisodeCountdownState,
    onPlayNow: () -> Unit,
    onCancel: () -> Unit,
    onReplayCurrent: () -> Unit,
    modifier: Modifier = Modifier
) {
    val typography = TvTheme.typography
    val playNowFocus = remember { FocusRequester() }

    LaunchedEffect(countdown.sessionId) {
        delay(60L)
        runCatching { playNowFocus.requestFocus() }
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = TvColors.SurfaceElevated.copy(alpha = 0.96f),
        border = BorderStroke(2.dp, TvColors.AccentGreen),
        modifier = modifier.widthIn(min = 380.dp, max = 560.dp)
    ) {
        Column(
            modifier = Modifier.padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "${countdown.remainingSeconds} 秒后自动连播下一集",
                style = typography.sectionTitle.copy(color = TvColors.AccentGreen)
            )
            Text(
                text = countdown.targetEpisode.title ?: "下一集",
                style = typography.cardTitle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            LinearProgressIndicator(
                progress = {
                    val frac = countdown.remainingSeconds.toFloat() / countdown.totalSeconds.coerceAtLeast(1).toFloat()
                    frac.coerceIn(0f, 1f)
                },
                color = TvColors.AccentGreen,
                trackColor = Color.White.copy(alpha = 0.16f),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TvFocusButton(
                    text = "立即播放",
                    isPrimary = true,
                    leadingIcon = {
                        Icon(Icons.Default.PlayArrow, null, tint = Color.Black, modifier = Modifier.size(22.dp))
                    },
                    modifier = Modifier.focusRequester(playNowFocus),
                    onClick = onPlayNow
                )
                TvFocusButton(
                    text = "取消",
                    onClick = onCancel
                )
                TvFocusButton(
                    text = "重播本集",
                    leadingIcon = {
                        Icon(Icons.Default.Replay, null, tint = TvColors.TextPrimary, modifier = Modifier.size(20.dp))
                    },
                    onClick = onReplayCurrent
                )
            }
        }
    }
}

/**
 * TV 防误触锁屏浮层：展示 800ms 长按确认键解锁进度条及 1.5 秒连按 3 次返回键解锁提示。
 */
@Composable
internal fun TvPlayerLockOverlay(
    okHoldProgress: OkHoldUnlockProgress,
    hintMessage: String?,
    showHint: Boolean,
    modifier: Modifier = Modifier
) {
    val typography = TvTheme.typography
    Box(modifier = modifier.fillMaxSize()) {
        // 右上角轻量化锁屏徽标
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color.Black.copy(alpha = 0.65f),
            border = BorderStroke(1.dp, TvColors.AccentGreen.copy(alpha = 0.7f)),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(28.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = "已锁屏",
                    tint = TvColors.AccentGreen,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = "已防误触锁定",
                    style = typography.badge.copy(color = TvColors.TextPrimary)
                )
            }
        }

        if (okHoldProgress.isHolding || showHint) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = TvColors.SurfaceElevated.copy(alpha = 0.94f),
                border = BorderStroke(1.5.dp, TvColors.AccentGreen),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 48.dp)
                    .widthIn(min = 360.dp, max = 660.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (okHoldProgress.isHolding) {
                        val pct = (okHoldProgress.progressFraction * 100).toInt().coerceIn(0, 100)
                        Text(
                            text = "按住确认键解锁中... $pct%",
                            style = typography.cardTitle.copy(color = TvColors.AccentGreen)
                        )
                        LinearProgressIndicator(
                            progress = { okHoldProgress.progressFraction },
                            color = TvColors.AccentGreen,
                            trackColor = Color.White.copy(alpha = 0.16f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                        )
                    } else {
                        Text(
                            text = hintMessage ?: "长按确认键 0.8 秒 或 1.5 秒内连按 3 次返回键解锁",
                            style = typography.subtitle.copy(color = TvColors.TextPrimary),
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}

/**
 * TV 大字错误恢复浮层（播放报错时自动解除锁屏并聚焦「重试」，确保绝不锁死）。
 */
@Composable
internal fun TvPlayerErrorOverlay(
    core: VideoPlayerCoreHandle,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val err = core.classifiedError ?: return
    val typography = TvTheme.typography
    val retryFocus = remember { FocusRequester() }

    LaunchedEffect(err) {
        delay(60L)
        runCatching { retryFocus.requestFocus() }
    }

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = TvColors.SurfaceElevated.copy(alpha = 0.96f),
        border = BorderStroke(1.5.dp, TvColors.ErrorRed.copy(alpha = 0.8f)),
        modifier = modifier.widthIn(min = 440.dp, max = 720.dp)
    ) {
        Column(
            modifier = Modifier.padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Icon(
                imageVector = Icons.Default.ErrorOutline,
                contentDescription = null,
                tint = TvColors.ErrorRed,
                modifier = Modifier.size(48.dp)
            )
            Text(
                text = err.headline,
                style = typography.sectionTitle,
                textAlign = TextAlign.Center
            )
            Text(
                text = err.message,
                style = typography.subtitle.copy(color = TvColors.TextSecondary),
                textAlign = TextAlign.Center
            )
            err.codeLabel?.let { code ->
                Text(
                    text = "错误代码：$code",
                    style = typography.subtitle.copy(color = TvColors.TextMuted),
                    textAlign = TextAlign.Center
                )
            }
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
            ) {
                item(key = "err_retry") {
                    TvFocusButton(
                        text = "重试",
                        isPrimary = true,
                        leadingIcon = {
                            Icon(Icons.Default.Refresh, null, tint = Color.Black, modifier = Modifier.size(20.dp))
                        },
                        modifier = Modifier.focusRequester(retryFocus),
                        onClick = { core.retry() }
                    )
                }
                if (VideoFallbackEngine.SUPPORTS_VLC_FALLBACK) {
                    val altEngine = if (core.useNativeFallback) VideoEngineType.EXO else VideoEngineType.LIBVLC
                    item(key = "err_switch") {
                        TvFocusButton(
                            text = "切至 ${if (altEngine == VideoEngineType.LIBVLC) "LibVLC" else "Media3"}",
                            onClick = { core.switchEngineManual(altEngine) }
                        )
                    }
                }
                item(key = "err_ext") {
                    TvFocusButton(
                        text = "外部播放器",
                        leadingIcon = {
                            Icon(Icons.Default.OpenInNew, null, tint = TvColors.TextPrimary, modifier = Modifier.size(20.dp))
                        },
                        onClick = { core.openExternalPlayer() }
                    )
                }
                item(key = "err_exit") {
                    TvFocusButton(
                        text = "返回退出",
                        onClick = onDismiss
                    )
                }
            }
        }
    }
}
