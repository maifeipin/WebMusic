package com.maifeipin.webmusic.tv.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.maifeipin.webmusic.core.update.UpdateController
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme

/**
 * TV 端大字遥控器更新弹窗（复用共享 UpdateController 状态机）。
 */
@Composable
fun TvUpdateDialogHost(controller: UpdateController) {
    val state by controller.state.collectAsState()
    if (state is UpdateController.State.Idle) return

    val typography = TvTheme.typography
    val primaryFocus = remember(state) { FocusRequester() }
    LaunchedEffect(state) {
        runCatching { primaryFocus.requestFocus() }
    }

    Dialog(
        onDismissRequest = {
            if (state !is UpdateController.State.Downloading) controller.dismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .widthIn(min = 480.dp, max = 680.dp)
                .padding(24.dp),
            shape = RoundedCornerShape(20.dp),
            color = TvColors.SurfaceElevated,
            border = BorderStroke(2.dp, TvColors.SubtleBorder),
            shadowElevation = 18.dp
        ) {
            Column(
                modifier = Modifier.padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                when (val s = state) {
                    is UpdateController.State.Checking -> {
                        Text(text = "正在检查 TV 版更新...", style = typography.sectionTitle)
                        LinearProgressIndicator(
                            color = TvColors.AccentGreen,
                            trackColor = TvColors.Surface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                        )
                    }
                    is UpdateController.State.Available -> {
                        Text(
                            text = "发现新版本 v${s.info.versionName ?: s.info.versionCode}",
                            style = typography.sectionTitle
                        )
                        val sizeMb = "%.1f MB".format(s.info.sizeBytes / 1048576.0)
                        Text(
                            text = "渠道：${s.info.channel ?: controller.channel} · 安装包大小：$sizeMb\n" +
                                (s.info.changelog?.takeIf { it.isNotBlank() } ?: "包含体验优化与稳定性修复"),
                            style = typography.subtitle
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End)
                        ) {
                            if (!s.info.forceUpdate) {
                                TvFocusButton(text = "稍后提醒", onClick = { controller.dismiss() })
                            }
                            TvFocusButton(
                                text = "立即更新",
                                isPrimary = true,
                                onClick = { controller.download() },
                                modifier = Modifier.focusRequester(primaryFocus)
                            )
                        }
                    }
                    is UpdateController.State.Downloading -> {
                        val pct = s.progress.fraction
                        Text(
                            text = "正在下载更新（${(pct * 100).toInt()}%）",
                            style = typography.sectionTitle
                        )
                        LinearProgressIndicator(
                            progress = { pct },
                            color = TvColors.AccentGreen,
                            trackColor = TvColors.Surface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(10.dp)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TvFocusButton(
                                text = "取消下载",
                                onClick = { controller.cancelDownload() },
                                modifier = Modifier.focusRequester(primaryFocus)
                            )
                        }
                    }
                    is UpdateController.State.ReadyToInstall -> {
                        Text(
                            text = if (s.needsPermission) "需要授权安装应用" else "下载完成，准备安装",
                            style = typography.sectionTitle
                        )
                        Text(
                            text = if (s.needsPermission) {
                                "请在系统设置中允许 WebMusic TV 安装更新包，返回后将自动继续安装。"
                            } else {
                                "安装包校验通过，按确认键调起系统安装界面（保留当前登录与设置）。"
                            },
                            style = typography.subtitle
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End)
                        ) {
                            TvFocusButton(text = "取消", onClick = { controller.dismiss() })
                            TvFocusButton(
                                text = if (s.needsPermission) "前往授权" else "立即安装",
                                isPrimary = true,
                                onClick = { controller.install() },
                                modifier = Modifier.focusRequester(primaryFocus)
                            )
                        }
                    }
                    is UpdateController.State.UpToDate -> {
                        Text(text = "已是最新版本", style = typography.sectionTitle)
                        Text(
                            text = "当前版本 v${s.versionName}（渠道 ${controller.channel}）已是最新。",
                            style = typography.subtitle
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TvFocusButton(
                                text = "知道了",
                                isPrimary = true,
                                onClick = { controller.dismiss() },
                                modifier = Modifier.focusRequester(primaryFocus)
                            )
                        }
                    }
                    is UpdateController.State.Failed -> {
                        Text(text = "更新失败", style = typography.sectionTitle)
                        Text(
                            text = s.message,
                            style = typography.subtitle.copy(color = TvColors.ErrorRed)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End)
                        ) {
                            TvFocusButton(text = "关闭", onClick = { controller.dismiss() })
                            TvFocusButton(
                                text = "重试",
                                isPrimary = true,
                                onClick = {
                                    if (s.info != null) controller.download() else controller.checkManually()
                                },
                                modifier = Modifier.focusRequester(primaryFocus)
                            )
                        }
                    }
                    UpdateController.State.Idle -> Unit
                }
            }
        }
    }
}
