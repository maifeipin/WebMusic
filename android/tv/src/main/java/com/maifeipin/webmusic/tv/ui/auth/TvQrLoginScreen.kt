package com.maifeipin.webmusic.tv.ui.auth

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.maifeipin.webmusic.core.auth.QrCodeBitmapGenerator
import com.maifeipin.webmusic.core.network.DeviceAuthPollRequest
import com.maifeipin.webmusic.core.network.DeviceAuthStartRequest
import com.maifeipin.webmusic.core.network.DeviceAuthStartResponse
import com.maifeipin.webmusic.core.network.NetworkRouteMode
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.update.AppUpdateManager
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.focus.TvFocusListRow
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.auth.buildTvDeviceDisplayName
import com.maifeipin.webmusic.ui.host.HostAuthState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * TV 专属全屏 10-Foot 扫码登录页（隐藏左侧导航栏）：
 * - 复用 :core:network / :core:auth 的设备码授权与 Pocket ID Passkey 轮询；
 * - 超大白底二维码 + 超大等宽 8 位登录码 + 大字三步引导，客厅 3 米远距清晰可扫；
 * - 纯遥控器操作（默认聚焦「刷新二维码」，支持进入服务器与内网直连配置及手动检查更新）。
 */
@Composable
fun TvQrLoginScreen(
    authState: HostAuthState,
    onCheckUpdate: () -> Unit
) {
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val normalizedServer = remember(authState.serverUrl) {
        TokenManager.normalizePublicUrl(authState.serverUrl)
    }

    var refreshNonce by remember { mutableIntStateOf(0) }
    var flow by remember { mutableStateOf<DeviceAuthStartResponse?>(null) }
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var pollHint by remember { mutableStateOf("正在向服务端申请登录二维码...") }
    var remainingSeconds by remember { mutableIntStateOf(0) }
    var showServerDialog by remember { mutableStateOf(false) }

    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { primaryFocus.requestFocus() }
    }

    // 倒计时刷新
    LaunchedEffect(flow?.deviceCode) {
        val current = flow ?: return@LaunchedEffect
        remainingSeconds = current.expiresInSeconds
        while (isActive && remainingSeconds > 0 && errorMessage == null) {
            delay(1000L)
            if (remainingSeconds > 0) remainingSeconds -= 1
        }
    }

    // 发起并轮询设备码授权
    LaunchedEffect(normalizedServer, refreshNonce) {
        isLoading = true
        errorMessage = null
        flow = null
        qrBitmap = null
        pollHint = "正在生成登录二维码..."

        val anonApi = try {
            WebMusicNetwork.createAnonymousApi(normalizedServer)
        } catch (e: Exception) {
            isLoading = false
            errorMessage = "服务器地址格式无效：${e.message}"
            return@LaunchedEffect
        }

        val started = try {
            withContext(Dispatchers.IO) {
                anonApi.startDeviceAuth(DeviceAuthStartRequest(buildTvDeviceDisplayName()))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            isLoading = false
            errorMessage = "申请二维码失败：${e.message ?: "请检查网络或服务器地址"}"
            return@LaunchedEffect
        }

        val bmp = withContext(Dispatchers.Default) {
            QrCodeBitmapGenerator.generateBitmap(started.verificationUrlComplete, 560)
        }
        flow = started
        qrBitmap = bmp
        remainingSeconds = started.expiresInSeconds
        isLoading = false
        pollHint = "请用手机扫描左侧二维码，通过 Pocket ID (Passkey) 确认授权"

        var pollIntervalSec = started.intervalSeconds.coerceIn(2, 10)
        while (isActive) {
            delay(pollIntervalSec * 1000L)
            try {
                val res = withContext(Dispatchers.IO) {
                    anonApi.pollDeviceAuth(DeviceAuthPollRequest(started.deviceCode))
                }
                when (res.status.lowercase()) {
                    "pending" -> {
                        if (res.remainingSeconds > 0) remainingSeconds = res.remainingSeconds
                        pollHint = "等待手机扫码确认授权..."
                    }
                    "slow_down" -> pollIntervalSec = (pollIntervalSec + 2).coerceAtMost(10)
                    "approved" -> {
                        val token = res.token.orEmpty()
                        if (token.isNotBlank()) {
                            pollHint = "授权成功，正在进入 WebMusic TV..."
                            authState.applyTvQrLogin(
                                token = token,
                                user = res.username?.ifBlank { "admin" } ?: "admin",
                                expiresAtEpochSec = res.expiresAtEpochSec ?: 0L
                            )
                            return@LaunchedEffect
                        } else {
                            errorMessage = "服务端未返回有效令牌，请按确认键刷新二维码"
                            return@LaunchedEffect
                        }
                    }
                    "denied" -> {
                        errorMessage = res.message?.ifBlank { null } ?: "手机端已拒绝此次登录请求"
                        return@LaunchedEffect
                    }
                    "expired", "consumed", "not_found" -> {
                        remainingSeconds = 0
                        errorMessage = "二维码已过期，请按确认键「刷新二维码」重新获取"
                        return@LaunchedEffect
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                pollHint = "网络波动，正在自动重连轮询..."
            }
        }
    }

    val formattedTimer = remember(remainingSeconds) {
        "%02d:%02d".format(remainingSeconds / 60, remainingSeconds % 60)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TvColors.Background)
            .padding(
                horizontal = (layout.overscanHorizontalDp + 24f).dp,
                vertical = (layout.overscanVerticalDp + 16f).dp
            )
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // 顶部品牌与网络模式徽章
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(TvColors.AccentGreen),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.GraphicEq,
                            contentDescription = null,
                            tint = Color.Black,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                    Column {
                        Text(text = "WebMusic TV", style = typography.pageTitle)
                        Text(
                            text = "私人家庭影音中心 · 扫码免输入密码快捷登录",
                            style = typography.subtitle
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = TvColors.Surface,
                    border = BorderStroke(1.dp, TvColors.SubtleBorder)
                ) {
                    Text(
                        text = "${authState.networkLinkMode.shortLabel} · $normalizedServer",
                        style = typography.badge.copy(color = TvColors.TextSecondary),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }

            // 中央 16:9 左右分栏主卡片
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = TvColors.Surface,
                border = BorderStroke(1.5.dp, TvColors.SubtleBorder)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 36.dp, vertical = 32.dp),
                    horizontalArrangement = Arrangement.spacedBy(42.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 左侧超大白底二维码
                    Box(
                        modifier = Modifier
                            .size(layout.qrSizeDp.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(Color.White)
                            .padding(16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        when {
                            isLoading -> CircularProgressIndicator(
                                color = TvColors.AccentGreen,
                                strokeWidth = 4.dp,
                                modifier = Modifier.size(56.dp)
                            )
                            qrBitmap != null && errorMessage == null -> Image(
                                bitmap = qrBitmap!!.asImageBitmap(),
                                contentDescription = "手机扫码登录二维码",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize()
                            )
                            else -> Icon(
                                imageVector = Icons.Default.QrCode2,
                                contentDescription = null,
                                tint = Color(0xFF9E9E9E),
                                modifier = Modifier.size(96.dp)
                            )
                        }
                    }

                    // 右侧超大登录码与操作按钮
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text(
                            text = "使用手机扫码或输入登录码",
                            style = typography.sectionTitle
                        )

                        if (flow != null) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = TvColors.Background,
                                border = BorderStroke(2.dp, TvColors.AccentGreen.copy(alpha = 0.55f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(20.dp)
                                ) {
                                    Text(
                                        text = flow!!.userCode,
                                        style = typography.codeDisplay
                                    )
                                    Text(
                                        text = "有效 $formattedTimer",
                                        style = typography.subtitle.copy(color = TvColors.TextSecondary)
                                    )
                                }
                            }
                            Text(
                                text = "1. 手机扫描左侧二维码，或浏览器访问 ${flow!!.verificationUrl}\n" +
                                    "2. 使用 Pocket ID (Passkey) 验证并点击确认授权\n" +
                                    "3. 电视自动登录并同步您的观看进度与常用目录",
                                style = typography.subtitle
                            )
                        }

                        // 状态/错误提示条
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (errorMessage != null) Color(0xFF331818) else TvColors.SurfaceSelected,
                            border = BorderStroke(
                                1.dp,
                                if (errorMessage != null) TvColors.ErrorRed.copy(alpha = 0.6f)
                                else TvColors.AccentGreen.copy(alpha = 0.45f)
                            )
                        ) {
                            Text(
                                text = errorMessage ?: pollHint,
                                style = typography.subtitle.copy(
                                    color = if (errorMessage != null) TvColors.ErrorRed else TvColors.AccentGreen,
                                    fontWeight = FontWeight.Medium
                                ),
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                            )
                        }

                        // 遥控器大号操作按钮
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TvFocusButton(
                                text = "刷新二维码",
                                isPrimary = true,
                                enabled = !isLoading,
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = null,
                                        tint = Color.Black,
                                        modifier = Modifier.size(22.dp)
                                    )
                                },
                                onClick = { refreshNonce += 1 },
                                modifier = Modifier.focusRequester(primaryFocus)
                            )
                            TvFocusButton(
                                text = "服务器 / 内网直连",
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Dns,
                                        contentDescription = null,
                                        tint = TvColors.TextPrimary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                },
                                onClick = { showServerDialog = true }
                            )
                            TvFocusButton(
                                text = "检查更新",
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.SystemUpdate,
                                        contentDescription = null,
                                        tint = TvColors.TextPrimary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                },
                                onClick = onCheckUpdate
                            )
                        }
                    }
                }
            }

            // 底部版本信息
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "WebMusic TV v${AppUpdateManager.currentVersionName} (${AppUpdateManager.currentVersionCode}) · ${AppUpdateManager.flavorLabel}",
                    style = typography.badge.copy(color = TvColors.TextMuted)
                )
                Text(
                    text = "遥控器方向键选择 · 确认键触发",
                    style = typography.badge.copy(color = TvColors.TextMuted)
                )
            }
        }
    }

    if (showServerDialog) {
        TvServerConfigDialog(
            authState = authState,
            onSaved = {
                showServerDialog = false
                refreshNonce += 1
            },
            onDismiss = { showServerDialog = false }
        )
    }
}

/**
 * TV 遥控器友好型服务器与智能内网直连配置弹窗（供扫码登录页与设置页复用）。
 */
@Composable
fun TvServerConfigDialog(
    authState: HostAuthState,
    onSaved: () -> Unit,
    onDismiss: () -> Unit
) {
    val typography = TvTheme.typography
    var serverInput by remember { mutableStateOf(authState.serverUrl) }
    var lanInput by remember { mutableStateOf(authState.lanAddress) }
    var tailscaleInput by remember { mutableStateOf(authState.intranetUrl) }
    var selectedMode by remember { mutableStateOf(authState.routeMode) }
    var errorText by remember { mutableStateOf<String?>(null) }

    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { primaryFocus.requestFocus() }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .widthIn(min = 600.dp, max = 820.dp)
                .padding(24.dp),
            shape = RoundedCornerShape(20.dp),
            color = TvColors.SurfaceElevated,
            border = BorderStroke(2.dp, TvColors.SubtleBorder),
            shadowElevation = 18.dp
        ) {
            Column(
                modifier = Modifier.padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(text = "服务器与智能内网直连配置", style = typography.sectionTitle)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    NetworkRouteMode.values().forEachIndexed { idx, m ->
                        TvFocusButton(
                            text = m.shortLabel,
                            selected = selectedMode == m,
                            onClick = { selectedMode = m },
                            modifier = Modifier
                                .weight(1f)
                                .then(if (idx == 0) Modifier.focusRequester(primaryFocus) else Modifier)
                        )
                    }
                }

                OutlinedTextField(
                    value = serverInput,
                    onValueChange = {
                        serverInput = it
                        errorText = null
                    },
                    label = { Text("公网 HTTPS 服务器地址", style = typography.subtitle) },
                    textStyle = typography.cardTitle,
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = TvColors.FocusBorder,
                        unfocusedBorderColor = TvColors.SubtleBorder,
                        focusedTextColor = TvColors.TextPrimary,
                        unfocusedTextColor = TvColors.TextPrimary
                    ),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = lanInput,
                    onValueChange = {
                        lanInput = it
                        errorText = null
                    },
                    label = { Text("局域网直连 IP 或内网 HTTPS 域名（如 10.67.89.105）", style = typography.subtitle) },
                    textStyle = typography.cardTitle,
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = TvColors.FocusBorder,
                        unfocusedBorderColor = TvColors.SubtleBorder,
                        focusedTextColor = TvColors.TextPrimary,
                        unfocusedTextColor = TvColors.TextPrimary
                    ),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = tailscaleInput,
                    onValueChange = {
                        tailscaleInput = it
                        errorText = null
                    },
                    label = { Text("Tailscale VPN 地址（如 http://100.115.42.126:5080）", style = typography.subtitle) },
                    textStyle = typography.cardTitle,
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = TvColors.FocusBorder,
                        unfocusedBorderColor = TvColors.SubtleBorder,
                        focusedTextColor = TvColors.TextPrimary,
                        unfocusedTextColor = TvColors.TextPrimary
                    ),
                    modifier = Modifier.fillMaxWidth()
                )

                if (errorText != null) {
                    Text(
                        text = errorText!!,
                        style = typography.subtitle.copy(color = TvColors.ErrorRed)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.End)
                ) {
                    TvFocusButton(
                        text = "恢复默认",
                        onClick = {
                            serverInput = TokenManager.DEFAULT_PUBLIC_URL
                            lanInput = TokenManager.DEFAULT_LAN_ADDRESS
                            tailscaleInput = TokenManager.DEFAULT_INTRANET_URL
                            selectedMode = NetworkRouteMode.AUTO
                            errorText = null
                        }
                    )
                    TvFocusButton(text = "取消", onClick = onDismiss)
                    TvFocusButton(
                        text = "保存并检测",
                        isPrimary = true,
                        onClick = {
                            val err = authState.updateSmartNetworkConfig(
                                newServerUrl = serverInput,
                                newLanAddress = lanInput,
                                newTailscaleUrl = tailscaleInput,
                                newMode = selectedMode
                            )
                            if (err != null) {
                                errorText = err
                            } else {
                                onSaved()
                            }
                        }
                    )
                }
            }
        }
    }
}
