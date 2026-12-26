package com.maifeipin.webmusic.tv.ui.settings

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.maifeipin.webmusic.core.network.ActiveRouteKind
import com.maifeipin.webmusic.core.network.NetworkRouteMode
import com.maifeipin.webmusic.core.runtime.AppRuntime
import com.maifeipin.webmusic.core.update.AppUpdateManager
import com.maifeipin.webmusic.tv.ui.auth.TvServerConfigDialog
import com.maifeipin.webmusic.tv.ui.focus.TvConfirmDialog
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.focus.TvFocusListRow
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvFontScale
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.host.NetworkLinkMode
import com.maifeipin.webmusic.ui.host.WebMusicHostState
import com.maifeipin.webmusic.ui.video.player.DeviceVideoCapabilityProber
import com.maifeipin.webmusic.ui.video.player.VideoEngineMemoryStore
import com.maifeipin.webmusic.ui.video.player.VideoFallbackEngine
import kotlin.math.roundToInt

/**
 * TV 专属设置页（10-foot 客厅可读 + 实时字号预览 + NAS 连接与解码诊断）：
 * 1. 三档电视字号设置（标准 / 大号 / 超大）及右侧实时卡片预览；
 * 2. NAS 网络链路状态（内网直连 / 公网 HTTPS）与在线切换；
 * 3. 本机硬件解码能力与 TV Full / Lite 内核信息 + 清空解码记忆；
 * 4. TV 独立渠道应用更新检查（release-tv / release-tv-lite）；
 * 5. 安全退出登录（带二次确认与离线强制清理兜底）。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvSettingsScreen(
    host: WebMusicHostState,
    currentFontScale: TvFontScale,
    onChangeFontScale: (TvFontScale) -> Unit,
    firstFocusRequester: FocusRequester,
    leftRailFocusRequester: FocusRequester
) {
    val context = LocalContext.current
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val capabilities = remember(context) { DeviceVideoCapabilityProber.probe(context) }

    var showServerDialog by remember { mutableStateOf(false) }
    var showClearMemoryDialog by remember { mutableStateOf(false) }
    var showLogoutDialog by remember { mutableStateOf(false) }
    var isLoggingOut by remember { mutableStateOf(false) }
    var logoutErrorMsg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        runCatching { firstFocusRequester.requestFocus() }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        // ==================== 1. 三档电视字号 + 右侧实时预览 ====================
        item(key = "font_section") {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.TextFields,
                        contentDescription = null,
                        tint = TvColors.AccentGreen,
                        modifier = Modifier.size(26.dp)
                    )
                    Text(text = "电视字号与远距排版", style = typography.sectionTitle)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "${layout.screenWidthDp.roundToInt()}×${layout.screenHeightDp.roundToInt()}dp · ${layout.screenClass.label}",
                        style = typography.badge.copy(color = TvColors.TextMuted)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(22.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    // 左侧三档选择列表
                    Column(
                        modifier = Modifier.weight(1.15f),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        TvFontScale.values().forEachIndexed { idx, scaleOption ->
                            val isSelected = scaleOption == currentFontScale
                            TvFocusListRow(
                                onClick = { onChangeFontScale(scaleOption) },
                                selected = isSelected,
                                modifier = Modifier
                                    .then(if (idx == 0) Modifier.focusRequester(firstFocusRequester) else Modifier)
                                    .focusProperties { left = leftRailFocusRequester }
                            ) { _ ->
                                Icon(
                                    imageVector = if (isSelected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                                    contentDescription = null,
                                    tint = if (isSelected) TvColors.AccentGreen else TvColors.TextMuted,
                                    modifier = Modifier.size(26.dp)
                                )
                                Spacer(modifier = Modifier.width(14.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${scaleOption.label}（${(scaleOption.multiplier * 100).roundToInt()}%）",
                                        style = typography.cardTitle.copy(
                                            color = if (isSelected) TvColors.AccentGreen else TvColors.TextPrimary
                                        ),
                                        maxLines = 1
                                    )
                                    Text(
                                        text = scaleOption.subtitle,
                                        style = typography.subtitle,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    // 右侧实时视觉预览卡（展示长中文标题、副标题、进度条与网格列数联动）
                    Surface(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp),
                        color = TvColors.Surface,
                        border = BorderStroke(1.5.dp, TvColors.SubtleBorder)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "实时效果预览",
                                    style = typography.badge.copy(color = TvColors.AccentGreen)
                                )
                                Text(
                                    text = "视频目录 ${layout.videoGridColumns} 列 · 首页 ${layout.homeContinueVisibleCount} 卡",
                                    style = typography.badge.copy(color = TvColors.TextSecondary)
                                )
                            }

                            // 模拟 16:9 剧集卡片封面
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(16f / 9f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(
                                        Brush.linearGradient(
                                            listOf(Color(0xFF1A3A2A), Color(0xFF0E1B15))
                                        )
                                    )
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    tint = Color.White.copy(alpha = 0.85f),
                                    modifier = Modifier
                                        .align(Alignment.Center)
                                        .size(48.dp)
                                )
                                Surface(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(10.dp),
                                    shape = RoundedCornerShape(6.dp),
                                    color = Color.Black.copy(alpha = 0.72f)
                                ) {
                                    Text(
                                        text = "看到 12:34",
                                        style = typography.badge.copy(color = TvColors.AccentGreen),
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                                // 底部 5dp 进度条
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .fillMaxWidth()
                                        .height(5.dp)
                                        .background(Color.White.copy(alpha = 0.2f))
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(0.54f)
                                            .height(5.dp)
                                            .background(TvColors.AccentGreen)
                                    )
                                }
                            }

                            Text(
                                text = "米奇妙妙屋 第111集 牧羊女黛西的奇妙冒险",
                                style = typography.cardTitle,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "24:30 · 已看 54%",
                                    style = typography.subtitle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = TvColors.SurfaceSelected,
                                    border = BorderStroke(1.dp, TvColors.AccentGreen.copy(alpha = 0.5f))
                                ) {
                                    Text(
                                        text = "1080P · H.264",
                                        style = typography.badge.copy(color = TvColors.AccentGreen),
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // ==================== 2. NAS 网络连接与智能选路（支持自动 / 强制局域网 / Tailscale / 强制公网测试） ====================
        item(key = "network_section") {
            val resolvedRoute by host.auth.resolvedRouteFlow.collectAsState()
            val routeColor = when (resolvedRoute.activeKind) {
                ActiveRouteKind.LAN_DIRECT -> TvColors.AccentGreen
                ActiveRouteKind.TAILSCALE -> Color(0xFFBA68C8)
                ActiveRouteKind.PUBLIC_HTTPS -> TvColors.LinkPublicBlue
            }

            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Wifi,
                        contentDescription = null,
                        tint = routeColor,
                        modifier = Modifier.size(26.dp)
                    )
                    Text(text = "网络连接与内网直连", style = typography.sectionTitle)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (resolvedRoute.isProbing) "正在探测..." else resolvedRoute.formatDiagnosticSummary(),
                        style = typography.badge.copy(color = routeColor)
                    )
                }

                // 四档模式显式开关（方便随时切换强制公网 HTTPS 做域名公网对照测试）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    NetworkRouteMode.values().forEachIndexed { idx, modeOption ->
                        val isSelected = host.auth.routeMode == modeOption
                        TvFocusButton(
                            text = modeOption.shortLabel,
                            selected = isSelected,
                            onClick = {
                                host.auth.setNetworkRouteMode(modeOption)
                                Toast.makeText(
                                    context,
                                    "连接模式已切换：${modeOption.label}",
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            modifier = Modifier
                                .weight(1f)
                                .focusProperties {
                                    if (idx == 0) left = leftRailFocusRequester
                                }
                        )
                    }
                }

                // 当前生效链路、延迟与三路地址明细卡
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = TvColors.Surface,
                    border = BorderStroke(1.dp, routeColor.copy(alpha = 0.45f))
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(12.dp)
                                        .clip(CircleShape)
                                        .background(routeColor)
                                )
                                Text(
                                    text = "当前连接：${resolvedRoute.activeKind.label}",
                                    style = typography.cardTitle.copy(color = routeColor)
                                )
                            }
                            Text(
                                text = "响应延迟：${resolvedRoute.latencyMs?.let { "${it} ms" } ?: "待检测"}",
                                style = typography.cardTitle
                            )
                        }

                        Text(
                            text = "公网地址：${host.auth.serverUrl}  ·  局域网地址：${host.auth.lanAddress.ifBlank { "未配置" }}  ·  Tailscale：${host.auth.intranetUrl}",
                            style = typography.subtitle,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "当前账号：${host.auth.username ?: "未登录"} · 选路模式：${host.auth.routeMode.label}",
                            style = typography.subtitle.copy(color = TvColors.TextMuted),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        if (resolvedRoute.probeDetails.isNotEmpty()) {
                            Column(
                                modifier = Modifier.padding(top = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                resolvedRoute.probeDetails.forEach { p ->
                                    Text(
                                        text = "${if (p.reachable) "✓" else "✗"} ${p.kind.shortLabel} (${p.targetDisplay})：${p.detail}",
                                        style = typography.badge.copy(
                                            color = if (p.reachable) TvColors.AccentGreen else TvColors.TextMuted
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }

                // [ 测试连接 / 重新检测 ] + [ 编辑地址 ]
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    TvFocusButton(
                        text = if (resolvedRoute.isProbing) "正在检测..." else "测试连接 / 重新检测",
                        isPrimary = true,
                        enabled = !resolvedRoute.isProbing,
                        onClick = {
                            host.auth.reprobeNetwork { r ->
                                Toast.makeText(
                                    context,
                                    "检测完成：${r.formatDiagnosticSummary()}",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        modifier = Modifier.focusProperties { left = leftRailFocusRequester }
                    )
                    TvFocusButton(
                        text = "编辑公网 / 局域网 / Tailscale 地址",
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
                }
            }
        }

        // ==================== 3. 播放内核与硬件解码诊断 ====================
        item(key = "decoder_section") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Memory,
                        contentDescription = null,
                        tint = TvColors.AccentGreen,
                        modifier = Modifier.size(26.dp)
                    )
                    Text(text = "播放内核与硬件解码能力", style = typography.sectionTitle)
                }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = TvColors.Surface,
                    border = BorderStroke(1.dp, TvColors.SubtleBorder)
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val flavorSummary = if (VideoFallbackEngine.SUPPORTS_VLC_FALLBACK) {
                            "TV Full（Media3 硬解优先 + LibVLC 智能兜底）"
                        } else {
                            "TV Lite（纯 Media3 硬解 + FFmpeg 音频扩展，无 LibVLC）"
                        }
                        Text(text = "构建变体：$flavorSummary", style = typography.cardTitle)
                        Text(
                            text = "系统硬解探测：${capabilities.toDiagnosticSummary()}",
                            style = typography.subtitle
                        )
                        Text(
                            text = "设备指纹：${capabilities.deviceFingerprint}",
                            style = typography.badge.copy(color = TvColors.TextMuted)
                        )
                    }
                }

                TvFocusListRow(
                    onClick = { showClearMemoryDialog = true },
                    modifier = Modifier.focusProperties { left = leftRailFocusRequester }
                ) {
                    Icon(
                        imageVector = Icons.Default.DeleteSweep,
                        contentDescription = null,
                        tint = TvColors.WarningAmber,
                        modifier = Modifier.size(26.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = "清除本机视频解码策略记忆", style = typography.cardTitle)
                        Text(
                            text = "重置单文件已记录的 Media3 / LibVLC 优先路径，下次播放重新自动探测",
                            style = typography.subtitle
                        )
                    }
                }
            }
        }

        // ==================== 4. 应用更新与账号登出 ====================
        item(key = "update_and_logout") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(text = "版本与账号", style = typography.sectionTitle)

                TvFocusListRow(
                    onClick = { host.library.updateController.checkManually() },
                    modifier = Modifier.focusProperties { left = leftRailFocusRequester }
                ) {
                    Icon(
                        imageVector = Icons.Default.SystemUpdate,
                        contentDescription = null,
                        tint = TvColors.AccentGreen,
                        modifier = Modifier.size(26.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = "检查 TV 版应用更新", style = typography.cardTitle)
                        Text(
                            text = "当前版本 v${AppUpdateManager.currentVersionName} (${AppUpdateManager.currentVersionCode}) · 更新渠道：${AppUpdateManager.channel} · 变体：${AppRuntime.buildInfo.playerFlavor}",
                            style = typography.subtitle
                        )
                    }
                }

                TvFocusListRow(
                    onClick = {
                        logoutErrorMsg = null
                        showLogoutDialog = true
                    },
                    modifier = Modifier.focusProperties { left = leftRailFocusRequester }
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ExitToApp,
                        contentDescription = null,
                        tint = TvColors.ErrorRed,
                        modifier = Modifier.size(26.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "退出当前账号",
                            style = typography.cardTitle.copy(color = TvColors.ErrorRed)
                        )
                        Text(
                            text = "安全吊销服务端会话并返回 TV 扫码登录页（电视字号与视图偏好将保留）",
                            style = typography.subtitle
                        )
                    }
                }
            }
        }
    }

    if (showServerDialog) {
        TvServerConfigDialog(
            authState = host.auth,
            onSaved = {
                showServerDialog = false
                Toast.makeText(context, "网络配置已保存并生效", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { showServerDialog = false }
        )
    }

    if (showClearMemoryDialog) {
        TvConfirmDialog(
            title = "清除解码策略记忆",
            message = "确定清空本机所有视频的内核与软/硬解记忆记录吗？不会影响观看进度和 NAS 文件。",
            confirmText = "确认清除",
            isDanger = true,
            onConfirm = {
                VideoEngineMemoryStore.getInstance(context).clearAll()
                showClearMemoryDialog = false
                Toast.makeText(context, "已清空本机解码策略记忆", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { showClearMemoryDialog = false }
        )
    }

    if (showLogoutDialog) {
        TvConfirmDialog(
            title = "退出登录",
            message = logoutErrorMsg
                ?: "确定退出账号「${host.auth.username ?: ""}」并返回扫码登录界面吗？电视字号设置会被保留。",
            confirmText = if (logoutErrorMsg != null) "强制清除本机" else "确认退出",
            isDanger = true,
            confirmLoading = isLoggingOut,
            onConfirm = {
                val force = logoutErrorMsg != null
                isLoggingOut = true
                host.auth.performLogout(forceLocal = force) { success, msg, needsForce ->
                    isLoggingOut = false
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    if (success) {
                        showLogoutDialog = false
                        logoutErrorMsg = null
                    } else if (needsForce) {
                        logoutErrorMsg = msg
                    }
                }
            },
            onDismiss = {
                showLogoutDialog = false
                logoutErrorMsg = null
            }
        )
    }
}
