package com.maifeipin.webmusic.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.SmartNetworkRouter
import com.maifeipin.webmusic.core.player.PersistedWatchStatus
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import com.maifeipin.webmusic.ui.theme.GreenPrimary
import com.maifeipin.webmusic.ui.video.player.VideoEngineMode
import com.maifeipin.webmusic.ui.video.player.VideoEngineType
import com.maifeipin.webmusic.ui.video.player.VideoFallbackEngine
import java.io.File

/**
 * 手机端沉浸式 MV 视频播放器：
 * 底层播放内核路由、自动兜底、MediaSession 接管、观看进度与统一完播出口全部委托给共享 [VideoPlayerCoreHost]，
 * 本文件仅负责手机横竖屏切换、系统栏隐藏及手机端触控控制栏 / 抽屉 / 诊断浮层，保持手机端既有交互 100% 兼容。
 */
@Composable
fun VideoPlayerDialog(
    song: MediaFileDto,
    serverUrl: String,
    token: String?,
    username: String? = null,
    localFilePath: String? = null,
    storageServerUrl: String = serverUrl,
    playlist: List<MediaFileDto> = listOf(song),
    playbackContext: VideoPlaybackContext = VideoPlaybackContext.forMediaItem(song),
    watchRepository: VideoWatchRepository? = null,
    startFromBeginning: Boolean = false,
    onSelectEpisode: ((MediaFileDto) -> Unit)? = null,
    onSelectRecent: ((VideoWatchRecord) -> Unit)? = null,
    onProgressSaved: (() -> Unit)? = null,
    onWatchCompletionChanged: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findHostActivity() }
    val composeView = LocalView.current
    val configuration = LocalConfiguration.current

    val originalOrientation = remember(activity) {
        activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
    val wasPortrait = remember(activity) {
        activity?.resources?.configuration?.orientation != Configuration.ORIENTATION_LANDSCAPE
    }

    val hostActivity = activity as? ComponentActivity
    val fullscreenVm = remember(hostActivity) {
        hostActivity?.let { ViewModelProvider(it).get(MvFullscreenState::class.java) }
    }
    val fallbackFullscreen = remember { mutableStateOf(false) }
    val localApplied = remember { mutableStateOf(false) }
    var isFullscreen by (fullscreenVm?.isFullscreen ?: fallbackFullscreen)

    fun isApplied(): Boolean = fullscreenVm?.applied ?: localApplied.value
    fun markApplied(applied: Boolean) {
        val vm = fullscreenVm
        if (vm != null) vm.applied = applied else localApplied.value = applied
    }

    LaunchedEffect(song.id) {
        val vm = fullscreenVm
        if (vm != null && vm.songId != song.id) {
            vm.songId = song.id
        }
        Log.d(FULLSCREEN_TAG, "bound song=${song.id} fullscreen=$isFullscreen applied=${isApplied()}")
    }

    val handleDismiss: () -> Unit = {
        if (isFullscreen || isApplied()) {
            isFullscreen = false
            markApplied(false)
            restoreOrientation(activity, originalOrientation, wasPortrait)
            ViewCompat.getWindowInsetsController(composeView)
                ?.show(WindowInsetsCompat.Type.systemBars())
        }
        onDismiss()
    }

    // 横屏全屏 + 隐藏系统栏（手机端专属行为）
    DisposableEffect(isFullscreen, configuration.orientation, configuration.screenWidthDp) {
        var alive = true
        val applySystemUi = {
            if (alive) {
                if (isFullscreen) {
                    markApplied(true)
                    activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    ViewCompat.getWindowInsetsController(composeView)?.apply {
                        systemBarsBehavior =
                            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        hide(WindowInsetsCompat.Type.systemBars())
                    }
                } else if (isApplied()) {
                    markApplied(false)
                    restoreOrientation(activity, originalOrientation, wasPortrait)
                    ViewCompat.getWindowInsetsController(composeView)
                        ?.show(WindowInsetsCompat.Type.systemBars())
                }
            }
        }
        if (composeView.isAttachedToWindow) {
            applySystemUi()
        } else {
            composeView.post { applySystemUi() }
        }
        onDispose { alive = false }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (!isFullscreen && isApplied()) {
                markApplied(false)
                restoreOrientation(activity, originalOrientation, wasPortrait)
            }
            ViewCompat.getWindowInsetsController(composeView)
                ?.show(WindowInsetsCompat.Type.systemBars())
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    VideoPlayerCoreHost(
        song = song,
        serverUrl = serverUrl,
        token = token,
        username = username,
        localFilePath = localFilePath,
        storageServerUrl = storageServerUrl,
        playlist = playlist,
        playbackContext = playbackContext,
        watchRepository = watchRepository,
        startFromBeginning = startFromBeginning,
        useNativeControls = true,
        enableAutoNextCountdown = false,
        isFullscreenProvider = { isFullscreen },
        onFullscreenRestoredFromSwitch = { restored -> isFullscreen = restored },
        onSelectEpisode = onSelectEpisode,
        onSelectRecent = onSelectRecent,
        onProgressSaved = onProgressSaved,
        onWatchCompletionChanged = onWatchCompletionChanged,
        accentColor = GreenPrimary
    ) { core ->
        val speedOptions = remember { listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f) }
        var showEpisodeSheet by remember { mutableStateOf(false) }
        var episodeDrawerTab by remember { mutableIntStateOf(0) }
        var showInfoHud by remember { mutableStateOf(false) }
        var showEngineMenu by remember { mutableStateOf(false) }

        val recentVideos = remember(showEpisodeSheet, core.song.id, core.storageServerUrl, core.username) {
            core.watchRepository.getAllRecords(core.storageServerUrl, core.username).take(30)
        }

        LaunchedEffect(isFullscreen) {
            if (isFullscreen) {
                core.exoPlayerView?.showController()
            }
        }

        BackHandler(enabled = true) {
            when {
                showEngineMenu -> showEngineMenu = false
                showEpisodeSheet -> showEpisodeSheet = false
                showInfoHud -> showInfoHud = false
                isFullscreen -> isFullscreen = false
                else -> handleDismiss()
            }
        }

        if (core.isBuffering && core.classifiedError == null) {
            CircularProgressIndicator(
                color = GreenPrimary,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        val currentError = core.classifiedError
        if (currentError != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 32.dp)
                    .background(Color.Black.copy(alpha = 0.85f), RoundedCornerShape(16.dp))
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.ErrorOutline,
                    contentDescription = null,
                    tint = Color(0xFFFF6B6B),
                    modifier = Modifier.size(44.dp)
                )
                Text(
                    text = currentError.headline,
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = currentError.message,
                    color = Color.LightGray,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
                currentError.codeLabel?.let { codeLabel ->
                    Text(
                        text = "错误代码：$codeLabel",
                        color = Color.Gray,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center
                    )
                }
                currentError.causeDetail?.let { causeDetail ->
                    Text(
                        text = causeDetail,
                        color = Color.Gray,
                        fontSize = 11.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .horizontalScroll(rememberScrollState())
                ) {
                    OutlinedButton(
                        onClick = { core.retry() },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("重试")
                    }
                    if (VideoFallbackEngine.SUPPORTS_VLC_FALLBACK) {
                        val altEngine = if (core.useNativeFallback) VideoEngineType.EXO else VideoEngineType.LIBVLC
                        OutlinedButton(
                            onClick = { core.switchEngineManual(altEngine) },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = GreenPrimary)
                        ) {
                            Text("切至 ${if (altEngine == VideoEngineType.LIBVLC) "LibVLC" else "Media3"}")
                        }
                    }
                    Button(
                        onClick = { core.openExternalPlayer() },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = GreenPrimary,
                            contentColor = Color.Black
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Default.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("外部播放器打开")
                    }
                }
            }
        }

        if (!isFullscreen) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(Color.Black.copy(alpha = 0.65f))
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = handleDismiss) {
                        Icon(
                            imageVector = Icons.Default.ArrowBack,
                            contentDescription = "返回",
                            tint = Color.White
                        )
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 4.dp)
                    ) {
                        Text(
                            text = core.song.title ?: "未知 MV",
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val subtitleText = remember(core.currentIndex, core.effectivePlaylist.size, core.song.artist, core.song.album) {
                            formatVideoPlayerSubtitle(
                                currentIndex = core.currentIndex,
                                playlistSize = core.effectivePlaylist.size,
                                artist = core.song.artist,
                                album = core.song.album
                            )
                        }
                        if (subtitleText.isNotEmpty()) {
                            Text(
                                text = subtitleText,
                                color = Color.LightGray,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    IconButton(onClick = { core.openExternalPlayer() }) {
                        Icon(
                            imageVector = Icons.Default.OpenInNew,
                            contentDescription = "外部播放器打开",
                            tint = Color.White
                        )
                    }

                    IconButton(onClick = { isFullscreen = true }) {
                        Icon(
                            imageVector = Icons.Default.Fullscreen,
                            contentDescription = "全屏",
                            tint = Color.White
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(start = 8.dp, end = 8.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (core.effectivePlaylist.size > 1 && onSelectEpisode != null) {
                        Surface(
                            color = Color.White.copy(alpha = if (core.previousEpisode != null) 0.14f else 0.06f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.clickable(enabled = core.previousEpisode != null) {
                                core.previousEpisode?.let(core.selectEpisode)
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.SkipPrevious,
                                    contentDescription = "上一集",
                                    tint = if (core.previousEpisode != null) Color.White else Color.White.copy(alpha = 0.35f),
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(2.dp))
                                Text(
                                    text = "上一集",
                                    color = if (core.previousEpisode != null) Color.White else Color.White.copy(alpha = 0.35f),
                                    fontSize = 11.sp
                                )
                            }
                        }

                        Surface(
                            color = Color.White.copy(alpha = if (core.nextEpisode != null) 0.14f else 0.06f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.clickable(enabled = core.nextEpisode != null) {
                                core.nextEpisode?.let(core.selectEpisode)
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.SkipNext,
                                    contentDescription = "下一集",
                                    tint = if (core.nextEpisode != null) Color.White else Color.White.copy(alpha = 0.35f),
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(2.dp))
                                Text(
                                    text = "下一集",
                                    color = if (core.nextEpisode != null) Color.White else Color.White.copy(alpha = 0.35f),
                                    fontSize = 11.sp
                                )
                            }
                        }

                        Surface(
                            color = GreenPrimary.copy(alpha = 0.2f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.clickable {
                                episodeDrawerTab = 0
                                showEpisodeSheet = true
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlaylistPlay,
                                    contentDescription = "选集",
                                    tint = GreenPrimary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                Text(
                                    text = "选集 ${core.currentIndex + 1}/${core.effectivePlaylist.size}",
                                    color = GreenPrimary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    } else if (recentVideos.isNotEmpty() && onSelectEpisode != null) {
                        Surface(
                            color = Color.White.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.clickable {
                                episodeDrawerTab = 1
                                showEpisodeSheet = true
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlaylistPlay,
                                    contentDescription = "最近播放",
                                    tint = Color.White,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                Text(
                                    text = "最近 (${recentVideos.size})",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }

                    Surface(
                        color = if (core.playbackSpeed != 1.0f) GreenPrimary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.clickable {
                            val idx = speedOptions.indexOfFirst { it == core.playbackSpeed }
                            core.setPlaybackSpeed(speedOptions[(idx + 1) % speedOptions.size])
                        }
                    ) {
                        Text(
                            text = if (core.playbackSpeed % 1f == 0f) "${core.playbackSpeed.toInt()}.0x" else "${core.playbackSpeed}x",
                            color = if (core.playbackSpeed != 1.0f) GreenPrimary else Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }

                    Surface(
                        color = if (core.useNativeFallback || core.engineMode != VideoEngineMode.AUTO) {
                            GreenPrimary.copy(alpha = 0.22f)
                        } else {
                            Color.White.copy(alpha = 0.14f)
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.clickable { showEngineMenu = true }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Tune,
                                contentDescription = "切换播放内核",
                                tint = if (core.useNativeFallback || core.engineMode != VideoEngineMode.AUTO) GreenPrimary else Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = when {
                                    core.useNativeFallback && core.engineMode == VideoEngineMode.FORCE_VLC -> "LibVLC·手动"
                                    core.useNativeFallback -> "LibVLC"
                                    core.engineMode == VideoEngineMode.FORCE_EXO -> "Media3·手动"
                                    else -> "Media3"
                                },
                                color = if (core.useNativeFallback || core.engineMode != VideoEngineMode.AUTO) GreenPrimary else Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    Surface(
                        color = if (showInfoHud) GreenPrimary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.clickable { showInfoHud = !showInfoHud }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = "播放诊断",
                                tint = if (showInfoHud) GreenPrimary else Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = "诊断",
                                color = if (showInfoHud) GreenPrimary else Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    if (!core.localFilePath.isNullOrEmpty() && File(core.localFilePath).exists()) {
                        Surface(
                            color = GreenPrimary.copy(alpha = 0.2f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = "已离线",
                                color = GreenPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
        } else if (core.nativeControlsVisible || showEpisodeSheet || showInfoHud) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .displayCutoutPadding()
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if ((core.effectivePlaylist.size > 1 || recentVideos.isNotEmpty()) && onSelectEpisode != null) {
                    if (core.nextEpisode != null) {
                        IconButton(
                            onClick = { core.selectEpisode(core.nextEpisode) },
                            modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Default.SkipNext,
                                contentDescription = "下一集",
                                tint = Color.White
                            )
                        }
                    }
                    IconButton(
                        onClick = {
                            episodeDrawerTab = if (core.effectivePlaylist.size > 1) 0 else 1
                            showEpisodeSheet = true
                        },
                        modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlaylistPlay,
                            contentDescription = "选集与最近播放",
                            tint = Color.White
                        )
                    }
                }
                IconButton(
                    onClick = { showEngineMenu = true },
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Default.Tune,
                        contentDescription = "播放内核",
                        tint = if (core.useNativeFallback) GreenPrimary else Color.White
                    )
                }
                IconButton(
                    onClick = { showInfoHud = !showInfoHud },
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = "播放诊断",
                        tint = if (showInfoHud) GreenPrimary else Color.White
                    )
                }
                IconButton(
                    onClick = { isFullscreen = false },
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Default.FullscreenExit,
                        contentDescription = "退出全屏",
                        tint = Color.White
                    )
                }
            }
        }

        if (showInfoHud) {
            val sizeLabel = core.song.sizeBytes?.takeIf { it > 0L }?.let { bytes ->
                when {
                    bytes >= 1024L * 1024L * 1024L -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
                    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
                    else -> "%.0f KB".format(bytes / 1024.0)
                }
            }
            val dirName = VideoEpisodeSorter.parentDirectoryOf(core.song.filePath)
            val extLabel = core.song.filePath?.substringAfterLast('.', "")?.uppercase()?.takeIf { it.length in 2..5 }
            Surface(
                color = Color(0xB8101010),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(
                        start = 14.dp,
                        end = 14.dp,
                        top = if (isFullscreen) 14.dp else 108.dp
                    )
                    .widthIn(max = 390.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "播放诊断与视频信息",
                            color = GreenPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "关闭信息",
                            tint = Color.LightGray,
                            modifier = Modifier
                                .size(18.dp)
                                .clickable { showInfoHud = false }
                        )
                    }
                    val tags = buildList {
                        core.song.genre?.takeIf { it.isNotBlank() }?.let { add(it) }
                        extLabel?.let { add(it) }
                        core.videoResolutionText?.let { add(it) }
                        sizeLabel?.let { add(it) }
                    }
                    if (tags.isNotEmpty()) {
                        Text(
                            text = "标签：${tags.joinToString(" • ")}",
                            color = Color.White,
                            fontSize = 11.sp
                        )
                    }
                    Text(
                        text = "内核：${core.activeEngine.displayName}（${core.engineMode.label}）• 倍速 ${if (core.playbackSpeed % 1f == 0f) "${core.playbackSpeed.toInt()}.0x" else "${core.playbackSpeed}x"} • ${core.aspectMode.label}",
                        color = Color.White,
                        fontSize = 11.sp
                    )
                    Text(
                        text = "选择依据：${core.activeDecision.detail}",
                        color = GreenPrimary.copy(alpha = 0.9f),
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val vDecText = if (core.useNativeFallback) {
                        core.vlcVideoCodecLabel ?: "未知"
                    } else {
                        listOfNotNull(core.exoTelemetry.videoDecoderName, core.exoTelemetry.videoMimeType)
                            .joinToString(" / ")
                            .ifEmpty { "未知" }
                    }
                    val aDecText = if (core.useNativeFallback) {
                        core.vlcAudioCodecLabel ?: "未知"
                    } else {
                        val ch = core.exoTelemetry.audioChannelCount.takeIf { it > 0 }?.let { " ${it}ch" }.orEmpty()
                        listOfNotNull(core.exoTelemetry.audioDecoderName, core.exoTelemetry.audioMimeType)
                            .joinToString(" / ")
                            .ifEmpty { "未知" } + ch
                    }
                    Text(
                        text = "视频解码：$vDecText • 丢帧 ${if (!core.useNativeFallback) core.exoTelemetry.droppedFrames.toString() else "未知"}",
                        color = Color.LightGray,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val resolvedNetRoute by SmartNetworkRouter.currentRoute.collectAsState()
                    val bufferedAheadLabel = if (core.capabilities.hasBufferedPosition) {
                        val buf = core.currentBufferedPositionMs() ?: 0L
                        val aheadMs = (buf - core.currentPositionMs()).coerceAtLeast(0L)
                        "前向缓冲 %.1fs".format(aheadMs / 1000.0)
                    } else {
                        "仅加载态"
                    }
                    Text(
                        text = "网络链路：${if (!core.localFilePath.isNullOrEmpty()) "本机离线文件" else resolvedNetRoute.formatDiagnosticSummary()}",
                        color = Color(0xFF81C784),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "音频解码：$aDecText • 缓冲：$bufferedAheadLabel",
                        color = Color.LightGray,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "设备能力：${core.deviceCapabilities.toDiagnosticSummary()}",
                        color = Color.LightGray,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    core.rememberedRoute?.let { mem ->
                        Text(
                            text = "本片记忆策略：${mem.displayName}",
                            color = Color.LightGray,
                            fontSize = 11.sp
                        )
                    }
                    if (core.useNativeFallback && !core.vlcStartupTiming.isNullOrBlank()) {
                        Text(
                            text = "起播分段：${core.vlcStartupTiming}",
                            color = Color(0xFF80CBC4),
                            fontSize = 10.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (core.fallbackHistory.isNotEmpty()) {
                        Text(
                            text = "切换轨迹：${core.fallbackHistory.joinToString(" → ")}",
                            color = Color(0xFFFFD54F),
                            fontSize = 10.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (!core.song.album.isNullOrBlank()) {
                        Text(
                            text = "合集：${core.song.album}${if (core.effectivePlaylist.size > 1) "（第 ${core.currentIndex + 1}/${core.effectivePlaylist.size} 集）" else ""}",
                            color = Color.LightGray,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = "位置：${core.song.filePath ?: dirName ?: "未知路径"}",
                        color = Color.LightGray,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        if (showEngineMenu) {
            AlertDialog(
                onDismissRequest = { showEngineMenu = false },
                containerColor = Color(0xFF1A1E1C),
                titleContentColor = Color.White,
                textContentColor = Color.LightGray,
                title = {
                    Text(
                        text = "播放内核与诊断",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val availableModes = buildList {
                            add(VideoEngineMode.AUTO)
                            add(VideoEngineMode.FORCE_EXO)
                            if (VideoFallbackEngine.SUPPORTS_VLC_FALLBACK) {
                                add(VideoEngineMode.FORCE_VLC)
                            }
                        }
                        availableModes.forEach { option ->
                            val selected = core.engineMode == option
                            Surface(
                                color = if (selected) GreenPrimary.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.05f),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        showEngineMenu = false
                                        core.setEngineMode(option)
                                    }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = option.label,
                                            color = if (selected) GreenPrimary else Color.White,
                                            fontSize = 13.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                        )
                                        val desc = when (option) {
                                            VideoEngineMode.AUTO -> "结合记忆内核、设备硬解能力与异常自动兜底"
                                            VideoEngineMode.FORCE_EXO -> "优先硬件解码 + FFmpeg 音频扩展，低内存低延迟"
                                            VideoEngineMode.FORCE_VLC -> "LibVLC 全能兼容解码，适合老旧 AVI/冷门编码"
                                        }
                                        Text(text = desc, color = Color.Gray, fontSize = 11.sp)
                                    }
                                    if (selected) {
                                        Icon(
                                            imageVector = Icons.Default.Check,
                                            contentDescription = "当前选中",
                                            tint = GreenPrimary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = Color.White.copy(alpha = 0.1f))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = {
                                    showEngineMenu = false
                                    showInfoHud = true
                                }
                            ) {
                                Text("查看播放诊断信息", color = GreenPrimary, fontSize = 12.sp)
                            }
                            if (core.rememberedRoute != null) {
                                TextButton(onClick = { core.clearRememberedRoute() }) {
                                    Text("清除本片记忆", color = Color(0xFFFF8A80), fontSize = 12.sp)
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showEngineMenu = false }) {
                        Text("关闭", color = Color.LightGray)
                    }
                }
            )
        }

        if (showEpisodeSheet && (core.effectivePlaylist.size > 1 || recentVideos.isNotEmpty()) && onSelectEpisode != null) {
            val activeTab = if (core.effectivePlaylist.size <= 1) 1 else episodeDrawerTab
            val listState = rememberLazyListState(initialFirstVisibleItemIndex = core.currentIndex.coerceAtLeast(0))
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { showEpisodeSheet = false }
            ) {
                Surface(
                    color = Color(0xEE181818),
                    shape = RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp),
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .fillMaxWidth(if (isFullscreen) 0.48f else 0.84f)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {}
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .navigationBarsPadding()
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (core.effectivePlaylist.size > 1) {
                                    Surface(
                                        color = if (activeTab == 0) GreenPrimary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.clickable { episodeDrawerTab = 0 }
                                    ) {
                                        Text(
                                            text = "选集 (${core.currentIndex + 1}/${core.effectivePlaylist.size})",
                                            color = if (activeTab == 0) GreenPrimary else Color.LightGray,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                                Surface(
                                    color = if (activeTab == 1) GreenPrimary.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.clickable { episodeDrawerTab = 1 }
                                ) {
                                    Text(
                                        text = "最近播放 (${recentVideos.size})",
                                        color = if (activeTab == 1) GreenPrimary else Color.LightGray,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                    )
                                }
                            }
                            IconButton(onClick = { showEpisodeSheet = false }) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "关闭抽屉",
                                    tint = Color.White
                                )
                            }
                        }
                        if (activeTab == 0) {
                            VideoEpisodeSorter.parentDirectoryOf(core.song.filePath)?.substringAfterLast('/')?.let { dirName ->
                                Text(
                                    text = dirName,
                                    color = Color.Gray,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(bottom = 6.dp)
                                )
                            }
                            LazyColumn(
                                state = listState,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                itemsIndexed(core.effectivePlaylist, key = { _, item -> item.id }) { idx, ep ->
                                    val isCurrent = ep.id == core.song.id
                                    val badge = remember(ep.id, ep.filePath, ep.title) {
                                        VideoEpisodeSorter.extractEpisodeKey(ep.filePath, ep.title).badge ?: "#${idx + 1}"
                                    }
                                    Surface(
                                        color = if (isCurrent) GreenPrimary.copy(alpha = 0.2f) else Color.White.copy(alpha = 0.06f),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                showEpisodeSheet = false
                                                core.selectEpisode(ep)
                                            }
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Surface(
                                                color = if (isCurrent) GreenPrimary else Color.White.copy(alpha = 0.14f),
                                                shape = RoundedCornerShape(6.dp)
                                            ) {
                                                Text(
                                                    text = badge,
                                                    color = if (isCurrent) Color.Black else Color.White,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                            Spacer(modifier = Modifier.width(10.dp))
                                            Text(
                                                text = ep.title ?: VideoEpisodeSorter.baseNameOf(ep.filePath, null),
                                                color = if (isCurrent) GreenPrimary else Color.White,
                                                fontSize = 13.sp,
                                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Spacer(modifier = Modifier.height(6.dp))
                            if (recentVideos.isEmpty()) {
                                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    Text("暂无最近观看记录", color = Color.Gray, fontSize = 13.sp)
                                }
                            } else {
                                LazyColumn(
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    itemsIndexed(recentVideos, key = { _, item -> "recent_${item.mediaId}" }) { _, entry ->
                                        val isCurrent = entry.mediaId == core.song.id
                                        val savedPos = if (entry.status == PersistedWatchStatus.IN_PROGRESS) entry.positionMs else 0L
                                        Surface(
                                            color = if (isCurrent) GreenPrimary.copy(alpha = 0.2f) else Color.White.copy(alpha = 0.06f),
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    showEpisodeSheet = false
                                                    core.selectRecent(entry)
                                                }
                                        ) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                                verticalArrangement = Arrangement.spacedBy(3.dp)
                                            ) {
                                                Text(
                                                    text = entry.title,
                                                    color = if (isCurrent) GreenPrimary else Color.White,
                                                    fontSize = 13.sp,
                                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                val subText = buildString {
                                                    when {
                                                        isCurrent -> append("正在播放")
                                                        entry.status == PersistedWatchStatus.COMPLETED -> append("✓ 已看完")
                                                        savedPos > 0L -> append("上次看到 ${VideoProgressStore.formatPosition(savedPos)}")
                                                        else -> append("从头播放")
                                                    }
                                                    if (entry.contextRecursive) append(" • 跨季连播")
                                                    entry.genre?.takeIf { it.isNotBlank() }?.let { append(" • $it") }
                                                }
                                                Text(
                                                    text = subText,
                                                    color = if ((savedPos > 0L || entry.status == PersistedWatchStatus.COMPLETED) && !isCurrent) GreenPrimary else Color.Gray,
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
                    }
                }
            }
        }
    }
}

private const val FULLSCREEN_TAG = "MvFullscreen"

class MvFullscreenState : ViewModel() {
    val isFullscreen = mutableStateOf(false)
    var applied: Boolean = false
    var songId: Int = Int.MIN_VALUE
}

private fun Context.findHostActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

private fun restoreOrientation(activity: Activity?, original: Int, wasPortrait: Boolean) {
    activity ?: return
    if (original != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
        activity.requestedOrientation = original
        return
    }
    val forced = if (wasPortrait) {
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    } else {
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    }
    activity.requestedOrientation = forced
    activity.window?.decorView?.postDelayed({
        if (activity.requestedOrientation == forced) {
            activity.requestedOrientation = original
        }
    }, ORIENTATION_SETTLE_MS)
}

private const val ORIENTATION_SETTLE_MS = 400L
