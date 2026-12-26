package com.maifeipin.webmusic.ui.auth

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maifeipin.webmusic.core.runtime.AppRuntime
import com.maifeipin.webmusic.core.auth.QrCodeBitmapGenerator
import com.maifeipin.webmusic.core.network.DeviceAuthPollRequest
import com.maifeipin.webmusic.core.network.DeviceAuthStartRequest
import com.maifeipin.webmusic.core.network.DeviceAuthStartResponse
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.ui.theme.GreenPrimary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

fun isTelevisionEnvironment(context: Context): Boolean {
    if (AppRuntime.buildInfo.isTv) return true
    val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
    return uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
}

fun buildTvDeviceDisplayName(): String {
    val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
    val model = Build.MODEL?.trim().orEmpty()
    val combined = when {
        manufacturer.isEmpty() && model.isEmpty() -> "Android TV"
        model.startsWith(manufacturer, ignoreCase = true) -> model
        manufacturer.isEmpty() -> model
        else -> "$manufacturer $model"
    }
    return combined.take(80)
}

/**
 * TV / 无浏览器设备扫码登录面板：
 * - 自动请求 POST /api/auth/device/start 生成二维码与 8 位登录码；
 * - 手机扫码打开 https://music.maifeipin.com/tv-login?code=XXXX-XXXX，复用 Pocket ID (Passkey) 验证并确认；
 * - 电视端自动轮询 POST /api/auth/device/poll，拿到独立可吊销 OIDC 会话令牌后立即登录。
 */
@Composable
fun TvQrLoginSection(
    serverUrl: String,
    onApproved: (token: String, username: String, expiresAtEpochSec: Long) -> Unit,
    onStatusMessage: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val normalizedServer = remember(serverUrl) { TokenManager.normalizePublicUrl(serverUrl) }
    var refreshNonce by remember { mutableIntStateOf(0) }
    var flow by remember { mutableStateOf<DeviceAuthStartResponse?>(null) }
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var pollHint by remember { mutableStateOf("正在向服务端申请登录二维码...") }
    var remainingSeconds by remember { mutableIntStateOf(0) }

    // 倒计时器（每秒刷新剩余有效期）
    LaunchedEffect(flow?.deviceCode) {
        val current = flow ?: return@LaunchedEffect
        remainingSeconds = current.expiresInSeconds
        while (isActive && remainingSeconds > 0 && errorMessage == null) {
            delay(1000L)
            if (remainingSeconds > 0) remainingSeconds -= 1
        }
    }

    // 发起设备授权并轮询状态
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
            errorMessage = "申请二维码失败：${e.message ?: "请检查网络连接"}"
            return@LaunchedEffect
        }

        val bmp = withContext(Dispatchers.Default) {
            QrCodeBitmapGenerator.generateBitmap(started.verificationUrlComplete, 480)
        }

        flow = started
        qrBitmap = bmp
        remainingSeconds = started.expiresInSeconds
        isLoading = false
        pollHint = "请用手机扫码，通过 Pocket ID (Passkey) 确认授权"

        var pollIntervalSec = started.intervalSeconds.coerceIn(2, 10)
        while (isActive) {
            delay(pollIntervalSec * 1000L)
            try {
                val res = withContext(Dispatchers.IO) {
                    anonApi.pollDeviceAuth(DeviceAuthPollRequest(started.deviceCode))
                }
                when (res.status.lowercase()) {
                    "pending" -> {
                        if (res.remainingSeconds > 0) {
                            remainingSeconds = res.remainingSeconds
                        }
                        pollHint = "等待手机扫码确认授权..."
                    }
                    "slow_down" -> {
                        pollIntervalSec = (pollIntervalSec + 2).coerceAtMost(10)
                    }
                    "approved" -> {
                        val token = res.token.orEmpty()
                        if (token.isNotBlank()) {
                            pollHint = "授权成功，正在进入 WebMusic..."
                            onStatusMessage("扫码授权成功")
                            onApproved(
                                token,
                                res.username?.ifBlank { "admin" } ?: "admin",
                                res.expiresAtEpochSec ?: 0L
                            )
                            return@LaunchedEffect
                        } else {
                            errorMessage = "服务端未返回有效登录令牌，请刷新二维码重试"
                            return@LaunchedEffect
                        }
                    }
                    "denied" -> {
                        errorMessage = res.message?.ifBlank { null } ?: "手机端已拒绝此次登录请求"
                        return@LaunchedEffect
                    }
                    "expired", "consumed", "not_found" -> {
                        remainingSeconds = 0
                        errorMessage = "二维码已过期，请点击「刷新二维码」重新获取"
                        return@LaunchedEffect
                    }
                    else -> {
                        pollHint = "等待手机确认..."
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 网络瞬断不中断轮询，继续重试
                pollHint = "网络波动，正在自动重连轮询..."
            }
        }
    }

    val formattedTimer = remember(remainingSeconds) {
        val m = remainingSeconds / 60
        val s = remainingSeconds % 60
        "%02d:%02d".format(m, s)
    }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val isWide = maxWidth >= 520.dp

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFF141816),
            border = BorderStroke(1.dp, Color(0xFF26332B))
        ) {
            if (isWide) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(18.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    QrBoxContent(
                        isLoading = isLoading,
                        qrBitmap = qrBitmap,
                        hasError = errorMessage != null,
                        sizeDp = 188
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        QrInstructionDetails(
                            flow = flow,
                            formattedTimer = formattedTimer,
                            pollHint = pollHint,
                            errorMessage = errorMessage,
                            isLoading = isLoading,
                            onRefresh = { refreshNonce += 1 }
                        )
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    QrBoxContent(
                        isLoading = isLoading,
                        qrBitmap = qrBitmap,
                        hasError = errorMessage != null,
                        sizeDp = 180
                    )
                    QrInstructionDetails(
                        flow = flow,
                        formattedTimer = formattedTimer,
                        pollHint = pollHint,
                        errorMessage = errorMessage,
                        isLoading = isLoading,
                        onRefresh = { refreshNonce += 1 },
                        centered = true
                    )
                }
            }
        }
    }
}

@Composable
private fun QrBoxContent(
    isLoading: Boolean,
    qrBitmap: Bitmap?,
    hasError: Boolean,
    sizeDp: Int
) {
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White)
            .padding(10.dp),
        contentAlignment = Alignment.Center
    ) {
        when {
            isLoading -> {
                CircularProgressIndicator(
                    color = GreenPrimary,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(36.dp)
                )
            }
            qrBitmap != null && !hasError -> {
                Image(
                    bitmap = qrBitmap.asImageBitmap(),
                    contentDescription = "扫码登录二维码",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }
            else -> {
                Icon(
                    imageVector = Icons.Default.QrCode2,
                    contentDescription = null,
                    tint = Color(0xFFBDBDBD),
                    modifier = Modifier.size(64.dp)
                )
            }
        }
    }
}

@Composable
private fun QrInstructionDetails(
    flow: DeviceAuthStartResponse?,
    formattedTimer: String,
    pollHint: String,
    errorMessage: String?,
    isLoading: Boolean,
    onRefresh: () -> Unit,
    centered: Boolean = false
) {
    val align = if (centered) Alignment.CenterHorizontally else Alignment.Start
    val textAlign = if (centered) TextAlign.Center else TextAlign.Start

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = align,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Tv,
                contentDescription = null,
                tint = GreenPrimary,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = "手机扫码 / 登录码快捷登录",
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold
            )
        }

        if (flow != null) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Color(0xFF0B120E),
                border = BorderStroke(1.dp, GreenPrimary.copy(alpha = 0.4f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = flow.userCode,
                        color = GreenPrimary,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 2.sp
                    )
                    Text(
                        text = "剩余 $formattedTimer",
                        color = Color(0xFF9E9E9E),
                        fontSize = 11.sp
                    )
                }
            }

            Text(
                text = "1. 手机扫描左侧二维码，或打开 ${flow.verificationUrl}\n2. 呼起 Pocket ID (Passkey) 验证并点击确认授权\n3. 电视端将自动进入，无需输入密码",
                color = Color(0xFFB5BEB8),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                textAlign = textAlign
            )
        }

        if (errorMessage != null) {
            Text(
                text = errorMessage,
                color = Color(0xFFFF6B6B),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                textAlign = textAlign
            )
        } else {
            Text(
                text = pollHint,
                color = GreenPrimary.copy(alpha = 0.9f),
                fontSize = 12.sp,
                textAlign = textAlign
            )
        }

        OutlinedButton(
            onClick = onRefresh,
            enabled = !isLoading,
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = GreenPrimary),
            border = BorderStroke(1.dp, GreenPrimary.copy(alpha = 0.6f)),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text("刷新二维码", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}
