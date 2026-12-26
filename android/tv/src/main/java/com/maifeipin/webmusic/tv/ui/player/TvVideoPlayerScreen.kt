package com.maifeipin.webmusic.tv.ui.player

import android.os.SystemClock
import android.view.KeyEvent as AndroidKeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistPlay
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.maifeipin.webmusic.core.network.ActiveRouteKind
import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.SmartNetworkRouter
import com.maifeipin.webmusic.core.player.VideoPlaybackContext
import com.maifeipin.webmusic.core.player.VideoProgressStore
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.core.player.VideoWatchRepository
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.components.VideoPlayerCoreHandle
import com.maifeipin.webmusic.ui.components.VideoPlayerCoreHost
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 阶段 3.1E-3 TV 专属全屏遥控器视频播放器：
 * - 100% 复用共享 [VideoPlayerCoreHost]（单一双内核路由、自动兜底、唯一 MediaSession、观看记录与完播协调器）；
 * - 关闭 Exo/VLC 原生触控条，由大屏遥控浮层全权接管；
 * - 左右短按 ±10s / 长按按持续时间分段加速（10→20→30→60s/s），统一松键一次提交；
 * - 5 秒无操作自动隐藏（暂停与抽屉操作期间禁止隐藏），顶部实时展示预计播放结束时间；
 * - 800ms 长按确认键或 1.5s 内连按 3 次返回键解锁，报错时自动解除锁定保障恢复与退出；
 * - 4 秒自动连播下一集倒计时，无菜单键遥控器也能通过底部横向滚动快捷栏触达全部设置。
 */
@Composable
fun TvVideoPlayerScreen(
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
        useNativeControls = false,
        enableAutoNextCountdown = true,
        isFullscreenProvider = { true },
        onSelectEpisode = onSelectEpisode,
        onSelectRecent = onSelectRecent,
        onProgressSaved = onProgressSaved,
        onWatchCompletionChanged = onWatchCompletionChanged,
        accentColor = TvColors.AccentGreen
    ) { core ->
        TvVideoPlayerOverlayRoot(
            core = core,
            onDismiss = onDismiss
        )
    }
}

@Composable
private fun TvVideoPlayerOverlayRoot(
    core: VideoPlayerCoreHandle,
    onDismiss: () -> Unit
) {
    val windowInfo = LocalWindowInfo.current

    var controlsVisible by remember { mutableStateOf(true) }
    var activeDrawer by remember { mutableStateOf(TvPlayerDrawer.NONE) }
    var settingsInitialSection by remember { mutableStateOf(TvSettingsSection.SPEED) }
    var interactionTick by remember { mutableLongStateOf(0L) }
    var isQuickBarFocused by remember { mutableStateOf(false) }

    val rootFocusRequester = remember { FocusRequester() }
    val playPauseChipFocus = remember { FocusRequester() }

    val seekController = remember { TvRemoteSeekController() }
    var seekPreview by remember { mutableStateOf(TvSeekPreviewState()) }

    val lockController = remember { TvLockUnlockController() }
    var okHoldProgress by remember { mutableStateOf(OkHoldUnlockProgress()) }
    var lockHintMessage by remember { mutableStateOf<String?>(null) }
    var lockHintNonce by remember { mutableIntStateOf(0) }
    var showLockHint by remember { mutableStateOf(false) }

    val recentVideos = remember(activeDrawer, core.song.id, core.storageServerUrl, core.username) {
        if (activeDrawer == TvPlayerDrawer.EPISODES) {
            core.watchRepository.getAllRecords(core.storageServerUrl, core.username).take(30)
        } else {
            emptyList()
        }
    }

    fun bumpInteraction() {
        interactionTick++
    }

    fun showControlsAndFocusBar() {
        controlsVisible = true
        bumpInteraction()
    }

    fun openDrawerAndCancelCountdown(drawer: TvPlayerDrawer) {
        if (drawer != TvPlayerDrawer.NONE && core.countdownState != null) {
            core.cancelCountdown()
        }
        activeDrawer = drawer
        controlsVisible = true
        bumpInteraction()
    }

    // 防御性保护：同时监听抽屉状态与倒计时会话代际，同时覆盖「倒计时中打开抽屉」与「先打开抽屉、随后影片完播」两种时序
    LaunchedEffect(activeDrawer, core.countdownState?.sessionId) {
        if (TvPlayerHudMath.shouldCancelCountdownForDrawer(activeDrawer, core.countdownState != null)) {
            core.cancelCountdown()
        }
    }

    // 窗口失焦、Activity 进入后台（如长按期间按 HOME）或切集时立即取消未提交 Seek 预览与解锁计时，绝不产生残留 Seek
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                seekController.cancel()
                seekPreview = TvSeekPreviewState()
                lockController.reset()
                okHoldProgress = OkHoldUnlockProgress()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(windowInfo.isWindowFocused, core.song.id) {
        if (!windowInfo.isWindowFocused) {
            seekController.cancel()
            seekPreview = TvSeekPreviewState()
            lockController.reset()
            okHoldProgress = OkHoldUnlockProgress()
        }
    }
    LaunchedEffect(core.song.id) {
        seekController.cancel()
        seekPreview = TvSeekPreviewState()
        controlsVisible = true
        bumpInteraction()
    }

    // 播放发生致命错误时若处于锁屏态，自动解除锁屏保证用户永远可以重试/切核/退出
    LaunchedEffect(core.classifiedError) {
        if (core.classifiedError != null) {
            if (core.isLocked) {
                core.setLocked(false)
                lockController.reset()
                okHoldProgress = OkHoldUnlockProgress()
            }
            activeDrawer = TvPlayerDrawer.NONE
            controlsVisible = true
        }
    }

    // 控制栏打开/隐藏时的焦点归属管理
    LaunchedEffect(controlsVisible, activeDrawer, core.isLocked, core.classifiedError, core.countdownState) {
        if (core.classifiedError != null || activeDrawer != TvPlayerDrawer.NONE || core.countdownState != null) {
            return@LaunchedEffect
        }
        delay(40L)
        if (controlsVisible && !core.isLocked) {
            runCatching { playPauseChipFocus.requestFocus() }
        } else {
            runCatching { rootFocusRequester.requestFocus() }
        }
    }

    // 暂停态自动唤出进度与播控信息
    LaunchedEffect(core.isPlaying, core.isLocked) {
        if (!core.isPlaying && !core.isLocked && core.classifiedError == null) {
            controlsVisible = true
        }
    }

    // 播放中无操作 5 秒自动隐藏（暂停、缓冲、抽屉、锁屏、Seek 预览、倒计时期间严格禁止隐藏）
    LaunchedEffect(
        controlsVisible,
        interactionTick,
        core.isPlaying,
        core.isBuffering,
        core.classifiedError,
        activeDrawer,
        core.isLocked,
        seekPreview.isActive,
        core.countdownState
    ) {
        val shouldHide = TvPlayerHudMath.shouldAutoHideControls(
            controlsVisible = controlsVisible,
            isPlaying = core.isPlaying,
            isBuffering = core.isBuffering,
            hasError = core.classifiedError != null,
            activeDrawer = activeDrawer,
            isLocked = core.isLocked,
            isSeekPreviewing = seekPreview.isActive,
            hasCountdown = core.countdownState != null
        )
        if (shouldHide) {
            delay(TvPlayerHudMath.AUTO_HIDE_TIMEOUT_MS)
            controlsVisible = false
        }
    }

    // 长按左右键持续时间推进器（与不同品牌遥控器硬件 repeat 频率完全解耦）
    LaunchedEffect(seekPreview.isActive) {
        if (!seekPreview.isActive) return@LaunchedEffect
        while (seekController.state.isActive) {
            delay(60L)
            seekPreview = seekController.onHoldTick(SystemClock.elapsedRealtime())
        }
    }

    // 800ms 长按确认键解锁进度推进器
    LaunchedEffect(okHoldProgress.isHolding, core.isLocked) {
        if (!okHoldProgress.isHolding || !core.isLocked) return@LaunchedEffect
        while (core.isLocked) {
            delay(40L)
            val updated = lockController.updateOkHold(SystemClock.elapsedRealtime())
            okHoldProgress = updated
            if (updated.unlocked) {
                core.setLocked(false)
                showLockHint = false
                controlsVisible = true
                bumpInteraction()
                break
            }
            if (!updated.isHolding) break
        }
    }

    // 锁屏提示条 2.2 秒自动淡出
    LaunchedEffect(lockHintNonce) {
        if (lockHintNonce > 0) {
            showLockHint = true
            delay(2_200L)
            showLockHint = false
        }
    }

    // 统一系统返回键分层处理
    BackHandler(enabled = true) {
        val now = SystemClock.elapsedRealtime()
        when {
            core.classifiedError != null -> onDismiss()
            core.isLocked -> {
                val res = lockController.onBackPressed(now)
                if (res.unlocked) {
                    core.setLocked(false)
                    showLockHint = false
                    controlsVisible = true
                    bumpInteraction()
                } else {
                    lockHintMessage = "1.5 秒内再按 ${res.remainingPresses} 次返回键解锁（或长按确认键 0.8 秒）"
                    lockHintNonce++
                }
            }
            seekPreview.isActive -> {
                seekController.cancel()
                seekPreview = TvSeekPreviewState()
            }
            activeDrawer != TvPlayerDrawer.NONE -> {
                activeDrawer = TvPlayerDrawer.NONE
                controlsVisible = true
                bumpInteraction()
            }
            core.countdownState != null -> {
                core.cancelCountdown()
                controlsVisible = true
                bumpInteraction()
            }
            controlsVisible && core.isPlaying -> {
                controlsVisible = false
            }
            else -> onDismiss()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(rootFocusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                val nativeCode = event.nativeKeyEvent.keyCode
                val isDown = event.type == KeyEventType.KeyDown
                val isUp = event.type == KeyEventType.KeyUp
                val isCanceled = event.nativeKeyEvent.isCanceled ||
                    (event.nativeKeyEvent.flags and AndroidKeyEvent.FLAG_CANCELED) != 0
                val now = SystemClock.elapsedRealtime()

                // 错误恢复态交由错误面板按钮与 BackHandler 处理
                if (core.classifiedError != null) {
                    return@onPreviewKeyEvent false
                }

                // 防误触锁屏态：仅放行确认键 800ms 长按解锁与返回键 3 连击解锁
                if (core.isLocked) {
                    if (nativeCode == AndroidKeyEvent.KEYCODE_BACK) {
                        return@onPreviewKeyEvent false // 交由 BackHandler 统一计数解锁
                    }
                    if (nativeCode == AndroidKeyEvent.KEYCODE_DPAD_CENTER ||
                        nativeCode == AndroidKeyEvent.KEYCODE_ENTER ||
                        nativeCode == AndroidKeyEvent.KEYCODE_NUMPAD_ENTER
                    ) {
                        if (isDown) {
                            val progress = lockController.onOkKeyDown(now)
                            okHoldProgress = progress
                            if (progress.unlocked) {
                                core.setLocked(false)
                                showLockHint = false
                                controlsVisible = true
                                bumpInteraction()
                            }
                        } else if (isUp) {
                            okHoldProgress = lockController.onOkKeyUp()
                            if (core.isLocked) {
                                lockHintMessage = "长按确认键 0.8 秒 或 1.5 秒内连按 3 次返回键解锁"
                                lockHintNonce++
                            }
                        }
                        return@onPreviewKeyEvent true
                    }
                    if (isDown) {
                        lockHintMessage = "已防误触锁定 · 长按确认键 0.8 秒 或 连按 3 次返回键解锁"
                        lockHintNonce++
                    }
                    return@onPreviewKeyEvent true
                }

                // 刚完成长按确认键 800ms 解锁后的按键序列保护：吞掉本次物理长按残余的 repeat KeyDown 与最终 KeyUp，防止误暂停或误触按钮
                if (!core.isLocked && (
                    nativeCode == AndroidKeyEvent.KEYCODE_DPAD_CENTER ||
                        nativeCode == AndroidKeyEvent.KEYCODE_ENTER ||
                        nativeCode == AndroidKeyEvent.KEYCODE_NUMPAD_ENTER
                    ) && lockController.consumePostUnlockConfirmEvent(isDown = isDown, isUp = isUp)
                ) {
                    return@onPreviewKeyEvent true
                }

                if (isDown) {
                    bumpInteraction()
                }

                // 媒体专用键全局生效
                when (nativeCode) {
                    AndroidKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                        if (isDown) {
                            core.togglePlayPause()
                            showControlsAndFocusBar()
                        }
                        return@onPreviewKeyEvent true
                    }
                    AndroidKeyEvent.KEYCODE_MEDIA_PLAY -> {
                        if (isDown) {
                            core.play()
                            showControlsAndFocusBar()
                        }
                        return@onPreviewKeyEvent true
                    }
                    AndroidKeyEvent.KEYCODE_MEDIA_PAUSE -> {
                        if (isDown) {
                            core.pause()
                            showControlsAndFocusBar()
                        }
                        return@onPreviewKeyEvent true
                    }
                    AndroidKeyEvent.KEYCODE_MEDIA_NEXT -> {
                        if (isDown) {
                            core.nextEpisode?.let { core.selectEpisode(it) }
                        }
                        return@onPreviewKeyEvent true
                    }
                    AndroidKeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                        if (isDown) {
                            core.previousEpisode?.let { core.selectEpisode(it) }
                        }
                        return@onPreviewKeyEvent true
                    }
                    AndroidKeyEvent.KEYCODE_MENU,
                    AndroidKeyEvent.KEYCODE_INFO -> {
                        if (isDown) {
                            if (activeDrawer == TvPlayerDrawer.SETTINGS) {
                                activeDrawer = TvPlayerDrawer.NONE
                                controlsVisible = true
                            } else {
                                settingsInitialSection = TvSettingsSection.SPEED
                                openDrawerAndCancelCountdown(TvPlayerDrawer.SETTINGS)
                            }
                        }
                        return@onPreviewKeyEvent true
                    }
                }

                // 抽屉或 4 秒连播倒计时开启期间，不劫持常规方向键与确认键
                if (activeDrawer != TvPlayerDrawer.NONE || core.countdownState != null) {
                    return@onPreviewKeyEvent false
                }

                // 左右键 & 专用快进快退键：统一 KeyDown 预览 + KeyUp 一次提交
                val seekDir = when (nativeCode) {
                    AndroidKeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> TvSeekDirection.FORWARD
                    AndroidKeyEvent.KEYCODE_MEDIA_REWIND -> TvSeekDirection.BACKWARD
                    AndroidKeyEvent.KEYCODE_DPAD_RIGHT ->
                        if (!controlsVisible || !isQuickBarFocused) TvSeekDirection.FORWARD else null
                    AndroidKeyEvent.KEYCODE_DPAD_LEFT ->
                        if (!controlsVisible || !isQuickBarFocused) TvSeekDirection.BACKWARD else null
                    else -> null
                }
                if (seekDir != null && core.capabilities.canSeek) {
                    if (isDown) {
                        seekPreview = seekController.onKeyDown(
                            direction = seekDir,
                            currentPositionMs = core.currentPositionMs(),
                            durationMs = core.currentDurationMs(),
                            nowMs = now
                        )
                    } else if (isUp) {
                        val committed = seekController.onKeyUp(now, isCanceled = isCanceled)
                        seekPreview = TvSeekPreviewState()
                        if (committed != null) {
                            core.seekTo(committed)
                            controlsVisible = true
                            bumpInteraction()
                        }
                    }
                    return@onPreviewKeyEvent true
                }

                // 控制栏隐藏时的快捷遥控映射：确认=暂停/播放，上键=展开控制与快捷栏，下键=直达选集
                if (!controlsVisible) {
                    when (nativeCode) {
                        AndroidKeyEvent.KEYCODE_DPAD_CENTER,
                        AndroidKeyEvent.KEYCODE_ENTER,
                        AndroidKeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            if (isDown) {
                                core.togglePlayPause()
                                showControlsAndFocusBar()
                            }
                            return@onPreviewKeyEvent true
                        }
                        AndroidKeyEvent.KEYCODE_DPAD_UP -> {
                            if (isDown) {
                                showControlsAndFocusBar()
                            }
                            return@onPreviewKeyEvent true
                        }
                        AndroidKeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (isDown) {
                                if (core.effectivePlaylist.size > 1) {
                                    openDrawerAndCancelCountdown(TvPlayerDrawer.EPISODES)
                                } else {
                                    showControlsAndFocusBar()
                                }
                            }
                            return@onPreviewKeyEvent true
                        }
                    }
                }
                false
            }
    ) {
        // 缓冲指示器
        if (core.isBuffering && core.classifiedError == null && !seekPreview.isActive) {
            CircularProgressIndicator(
                color = TvColors.AccentGreen,
                strokeWidth = 4.dp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(56.dp)
            )
        }

        // 左右键 Seek 实时预览居中 HUD（松手才提交 Seek）
        if (seekPreview.isActive) {
            TvSeekPreviewHud(
                preview = seekPreview,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        // 未锁屏且无报错时的顶部 + 底部 TV 遥控播控浮层
        if (controlsVisible && !core.isLocked && core.classifiedError == null && activeDrawer == TvPlayerDrawer.NONE) {
            TvPlayerTopHud(
                core = core,
                modifier = Modifier.align(Alignment.TopCenter)
            )
            TvPlayerBottomHud(
                core = core,
                seekPreview = seekPreview,
                playPauseFocusRequester = playPauseChipFocus,
                onQuickBarFocusChanged = { focused -> isQuickBarFocused = focused },
                onInteraction = ::bumpInteraction,
                onOpenEpisodes = {
                    openDrawerAndCancelCountdown(TvPlayerDrawer.EPISODES)
                },
                onOpenSettings = { sec ->
                    settingsInitialSection = sec
                    openDrawerAndCancelCountdown(TvPlayerDrawer.SETTINGS)
                },
                onOpenDiagnostics = {
                    openDrawerAndCancelCountdown(TvPlayerDrawer.DIAGNOSTICS)
                },
                onLock = {
                    lockController.reset()
                    okHoldProgress = OkHoldUnlockProgress()
                    core.setLocked(true)
                    controlsVisible = false
                    lockHintMessage = "已防误触锁定 · 长按确认键 0.8 秒 或 连按 3 次返回键解锁"
                    lockHintNonce++
                },
                onDismiss = onDismiss,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }

        // 4 秒自动连播下一集倒计时浮卡
        val countdown = core.countdownState
        if (countdown != null && core.classifiedError == null && activeDrawer == TvPlayerDrawer.NONE) {
            TvNextEpisodeCountdownCard(
                countdown = countdown,
                onPlayNow = core.playNextFromCountdownNow,
                onCancel = core.cancelCountdown,
                onReplayCurrent = core.replayCurrent,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 36.dp, bottom = 148.dp)
            )
        }

        // 侧边抽屉（打开期间由 TvPlayerHudMath 严格禁止自动隐藏）
        when (activeDrawer) {
            TvPlayerDrawer.EPISODES -> TvPlayerEpisodeDrawer(
                core = core,
                recentVideos = recentVideos,
                onClose = {
                    activeDrawer = TvPlayerDrawer.NONE
                    bumpInteraction()
                },
                onInteraction = ::bumpInteraction
            )
            TvPlayerDrawer.SETTINGS -> TvPlayerSettingsDrawer(
                core = core,
                initialSection = settingsInitialSection,
                onOpenDiagnostics = {
                    bumpInteraction()
                    activeDrawer = TvPlayerDrawer.DIAGNOSTICS
                },
                onClose = {
                    activeDrawer = TvPlayerDrawer.NONE
                    bumpInteraction()
                },
                onInteraction = ::bumpInteraction
            )
            TvPlayerDrawer.DIAGNOSTICS -> TvPlayerDiagnosticsDrawer(
                core = core,
                onClose = {
                    activeDrawer = TvPlayerDrawer.NONE
                    bumpInteraction()
                },
                onInteraction = ::bumpInteraction
            )
            TvPlayerDrawer.NONE -> Unit
        }

        // 防误触锁屏覆盖层
        if (core.isLocked && core.classifiedError == null) {
            TvPlayerLockOverlay(
                okHoldProgress = okHoldProgress,
                hintMessage = lockHintMessage,
                showHint = showLockHint
            )
        }

        // 致命错误恢复覆盖层
        if (core.classifiedError != null) {
            TvPlayerErrorOverlay(
                core = core,
                onDismiss = onDismiss,
                modifier = Modifier.align(Alignment.Center)
            )
        }
    }
}

@Composable
private fun TvPlayerTopHud(
    core: VideoPlayerCoreHandle,
    modifier: Modifier = Modifier
) {
    val typography = TvTheme.typography
    val resolvedNetRoute by SmartNetworkRouter.currentRoute.collectAsState()
    val progress by core.progressFlow.collectAsState()
    var nowEpochMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(Unit) {
        while (true) {
            nowEpochMs = System.currentTimeMillis()
            delay(15_000L)
        }
    }

    val clockText = remember(nowEpochMs) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nowEpochMs))
    }
    val estimatedFinish = remember(progress.positionMs, progress.durationMs, core.playbackSpeed, nowEpochMs) {
        TvPlayerHudMath.formatEstimatedFinishTime(
            positionMs = progress.positionMs,
            durationMs = progress.durationMs,
            playbackSpeed = core.playbackSpeed,
            nowEpochMs = nowEpochMs
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color.Black.copy(alpha = 0.86f), Color.Transparent)
                )
            )
            .padding(horizontal = 36.dp, vertical = 22.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = core.song.title ?: "未知视频",
                    style = typography.playerTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (core.effectivePlaylist.size > 1) {
                        TvHudBadge(
                            text = "第 ${core.currentIndex + 1}/${core.effectivePlaylist.size} 集",
                            accent = true
                        )
                    }
                    TvHudBadge(
                        text = if (core.useNativeFallback) "LibVLC" else "Media3",
                        accent = core.useNativeFallback
                    )
                    if (kotlin.math.abs(core.playbackSpeed - 1.0f) > 0.01f) {
                        TvHudBadge(
                            text = TvPlayerHudMath.formatSpeedChip(core.playbackSpeed),
                            accent = true
                        )
                    }
                    val routeBadge = if (!core.localFilePath.isNullOrEmpty()) {
                        "离线"
                    } else {
                        val ms = resolvedNetRoute.latencyMs?.let { " ${it}ms" }.orEmpty()
                        when (resolvedNetRoute.activeKind) {
                            ActiveRouteKind.LAN_DIRECT -> "局域网直连$ms"
                            ActiveRouteKind.TAILSCALE -> "Tailscale$ms"
                            ActiveRouteKind.PUBLIC_HTTPS -> "公网 HTTPS$ms"
                        }
                    }
                    TvHudBadge(text = routeBadge, accent = false)
                }
            }

            Spacer(modifier = Modifier.width(20.dp))

            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = clockText,
                    style = typography.sectionTitle.copy(color = TvColors.TextPrimary)
                )
                if (estimatedFinish != null) {
                    Text(
                        text = estimatedFinish,
                        style = typography.subtitle.copy(color = TvColors.AccentGreen)
                    )
                }
            }
        }
    }
}

@Composable
private fun TvHudBadge(text: String, accent: Boolean) {
    val typography = TvTheme.typography
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (accent) TvColors.AccentGreenSoft else Color.White.copy(alpha = 0.14f),
        border = if (accent) BorderStroke(1.dp, TvColors.AccentGreen.copy(alpha = 0.7f)) else null
    ) {
        Text(
            text = text,
            style = typography.badge.copy(
                color = if (accent) TvColors.AccentGreen else TvColors.TextPrimary
            ),
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun TvSeekPreviewHud(
    preview: TvSeekPreviewState,
    modifier: Modifier = Modifier
) {
    val typography = TvTheme.typography
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = TvColors.SurfaceElevated.copy(alpha = 0.92f),
        border = BorderStroke(2.dp, TvColors.AccentGreen),
        modifier = modifier.widthIn(min = 320.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 28.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = if (preview.direction == TvSeekDirection.FORWARD) {
                        Icons.Default.FastForward
                    } else {
                        Icons.Default.FastRewind
                    },
                    contentDescription = null,
                    tint = TvColors.AccentGreen,
                    modifier = Modifier.size(34.dp)
                )
                Text(
                    text = TvPlayerHudMath.formatSeekDelta(preview.deltaMs),
                    style = typography.pageTitle.copy(color = TvColors.AccentGreen)
                )
            }
            Text(
                text = "${VideoProgressStore.formatPosition(preview.previewPositionMs)} / ${VideoProgressStore.formatPosition(preview.durationMs)}",
                style = typography.playerTime
            )
            Text(
                text = if (preview.isLongPress) {
                    "长按加速 ${preview.speedTierSecPerSec}秒/秒 · 松手生效"
                } else {
                    "松手跳转"
                },
                style = typography.subtitle.copy(color = TvColors.TextSecondary)
            )
        }
    }
}

@Composable
private fun TvPlayerBottomHud(
    core: VideoPlayerCoreHandle,
    seekPreview: TvSeekPreviewState,
    playPauseFocusRequester: FocusRequester,
    onQuickBarFocusChanged: (Boolean) -> Unit,
    onInteraction: () -> Unit,
    onOpenEpisodes: () -> Unit,
    onOpenSettings: (TvSettingsSection) -> Unit,
    onOpenDiagnostics: () -> Unit,
    onLock: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    DisposableEffect(Unit) {
        onDispose { onQuickBarFocusChanged(false) }
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f), Color.Black.copy(alpha = 0.94f))
                )
            )
            .padding(horizontal = 32.dp, vertical = 20.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 局部进度条槽位：独立订阅高频 progressFlow，杜绝整页重组
            TvVideoProgressBarSlot(
                core = core,
                seekPreview = seekPreview
            )

            // 底部横向滚动快捷操作栏（无菜单键遥控器也可达全部设置，超大字号下聚焦项完整可见）
            LazyRow(
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { state -> onQuickBarFocusChanged(state.hasFocus) }
            ) {
                item(key = "qa_play_pause") {
                    TvFocusButton(
                        text = if (core.isPlaying) "暂停" else "播放",
                        isPrimary = true,
                        leadingIcon = {
                            Icon(
                                imageVector = if (core.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = null,
                                tint = Color.Black,
                                modifier = Modifier.size(22.dp)
                            )
                        },
                        modifier = Modifier.focusRequester(playPauseFocusRequester),
                        onFocused = onInteraction,
                        onClick = {
                            onInteraction()
                            core.togglePlayPause()
                        }
                    )
                }
                if (core.effectivePlaylist.size > 1) {
                    item(key = "qa_prev") {
                        TvActionChip(
                            label = "上一集",
                            icon = Icons.Default.SkipPrevious,
                            enabled = core.previousEpisode != null,
                            onFocused = onInteraction,
                            onClick = {
                                onInteraction()
                                core.previousEpisode?.let(core.selectEpisode)
                            }
                        )
                    }
                    item(key = "qa_next") {
                        TvActionChip(
                            label = "下一集",
                            icon = Icons.Default.SkipNext,
                            enabled = core.nextEpisode != null,
                            onFocused = onInteraction,
                            onClick = {
                                onInteraction()
                                core.nextEpisode?.let(core.selectEpisode)
                            }
                        )
                    }
                    item(key = "qa_episodes") {
                        TvActionChip(
                            label = "选集 (${core.currentIndex + 1}/${core.effectivePlaylist.size})",
                            icon = Icons.Default.PlaylistPlay,
                            selected = true,
                            onFocused = onInteraction,
                            onClick = onOpenEpisodes
                        )
                    }
                } else {
                    item(key = "qa_recent") {
                        TvActionChip(
                            label = "最近观看",
                            icon = Icons.Default.PlaylistPlay,
                            onFocused = onInteraction,
                            onClick = onOpenEpisodes
                        )
                    }
                }
                item(key = "qa_speed") {
                    TvActionChip(
                        label = "倍速 ${TvPlayerHudMath.formatSpeedChip(core.playbackSpeed)}",
                        icon = Icons.Default.Speed,
                        selected = kotlin.math.abs(core.playbackSpeed - 1.0f) > 0.01f,
                        onFocused = onInteraction,
                        onClick = { onOpenSettings(TvSettingsSection.SPEED) }
                    )
                }
                item(key = "qa_aspect") {
                    TvActionChip(
                        label = core.aspectMode.label,
                        icon = Icons.Default.AspectRatio,
                        selected = core.aspectMode != com.maifeipin.webmusic.ui.video.player.VideoAspectMode.FIT,
                        onFocused = onInteraction,
                        onClick = { onOpenSettings(TvSettingsSection.ASPECT) }
                    )
                }
                item(key = "qa_tracks") {
                    TvActionChip(
                        label = "音轨 / 字幕",
                        icon = Icons.Default.Subtitles,
                        onFocused = onInteraction,
                        onClick = { onOpenSettings(TvSettingsSection.AUDIO) }
                    )
                }
                item(key = "qa_engine") {
                    TvActionChip(
                        label = if (core.useNativeFallback) "内核 · LibVLC" else "内核 · Media3",
                        icon = Icons.Default.Tune,
                        selected = core.useNativeFallback,
                        onFocused = onInteraction,
                        onClick = { onOpenSettings(TvSettingsSection.ENGINE) }
                    )
                }
                item(key = "qa_lock") {
                    TvActionChip(
                        label = "锁屏",
                        icon = Icons.Default.Lock,
                        onFocused = onInteraction,
                        onClick = onLock
                    )
                }
                item(key = "qa_diag") {
                    TvActionChip(
                        label = "诊断",
                        icon = Icons.Default.Info,
                        onFocused = onInteraction,
                        onClick = onOpenDiagnostics
                    )
                }
                item(key = "qa_exit") {
                    TvActionChip(
                        label = "退出",
                        icon = Icons.AutoMirrored.Filled.ArrowBack,
                        onFocused = onInteraction,
                        onClick = onDismiss
                    )
                }
            }
        }
    }
}

/**
 * 独立高频进度条槽位：
 * - 仅在 [VideoEngineCapabilities.hasBufferedPosition] 为 true（Media3）时渲染缓冲轨，LibVLC 明确隐藏缓冲轨；
 * - 遥控器左右键预览期间同步实时显示目标位置与总时长。
 */
@Composable
private fun TvVideoProgressBarSlot(
    core: VideoPlayerCoreHandle,
    seekPreview: TvSeekPreviewState
) {
    val typography = TvTheme.typography
    val snap by core.progressFlow.collectAsState()
    val durationMs = snap.durationMs.coerceAtLeast(0L)
    val displayPosMs = if (seekPreview.isActive) seekPreview.previewPositionMs else snap.positionMs
    val playFraction = if (durationMs > 0L) {
        (displayPosMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val bufferedFraction = if (core.capabilities.hasBufferedPosition && snap.bufferedPositionMs != null && durationMs > 0L) {
        (snap.bufferedPositionMs!!.toFloat() / durationMs.toFloat()).coerceIn(playFraction, 1f)
    } else {
        null
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = VideoProgressStore.formatPosition(displayPosMs),
                style = typography.playerTime.copy(
                    color = if (seekPreview.isActive) TvColors.AccentGreen else TvColors.TextPrimary
                )
            )
            Text(
                text = if (!core.isPlaying && !core.isBuffering) {
                    "已暂停 · 确认键继续 · 左右键快进快退"
                } else {
                    "左右键 ±10s / 长按加速 · 下键选集 · 菜单键设置"
                },
                style = typography.subtitle.copy(color = Color.White.copy(alpha = 0.85f)),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
            Text(
                text = VideoProgressStore.formatPosition(durationMs),
                style = typography.playerTime.copy(color = TvColors.TextSecondary)
            )
        }

        // 自定义高对比大屏进度条（含可选 Media3 真实缓冲轨，LibVLC 隐藏缓冲轨）
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .background(Color.White.copy(alpha = 0.22f), RoundedCornerShape(4.dp))
        ) {
            if (bufferedFraction != null && bufferedFraction > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(bufferedFraction)
                        .height(8.dp)
                        .background(Color.White.copy(alpha = 0.42f), RoundedCornerShape(4.dp))
                )
            }
            if (playFraction > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(playFraction)
                        .height(8.dp)
                        .background(TvColors.AccentGreen, RoundedCornerShape(4.dp))
                )
            }
        }
    }
}
