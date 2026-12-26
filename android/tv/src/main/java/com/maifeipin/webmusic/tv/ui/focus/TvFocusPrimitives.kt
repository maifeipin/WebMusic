package com.maifeipin.webmusic.tv.ui.focus

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import kotlinx.coroutines.launch

/**
 * TV 遥控器统一焦点交互基建：
 * - 普通卡片放大 1.06f（GPU graphicsLayer 零重排）+ 3dp 高对比描边 + 120ms 动画 + 自动 BringIntoView；
 * - 长列表行放大 1.018f（严格落在 1.015f–1.02f，约 1000dp 行宽左右仅各扩 ~9dp，彻底杜绝边缘裁切）；
 * - 明确区分 普通 / 选中 / 聚焦 视觉层级，兼容实体遥控器确认键与触控/ADB 点击。
 */
object TvFocusDefaults {
    const val CARD_FOCUS_SCALE = 1.06f
    const val ROW_FOCUS_SCALE = 1.018f
    const val BUTTON_FOCUS_SCALE = 1.05f
    const val RAIL_FOCUS_SCALE = 1.03f
    const val FOCUS_ANIM_DURATION_MS = 120
    val FOCUS_BORDER_WIDTH = 3.dp
}

private fun isConfirmKey(key: Key): Boolean =
    key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter

private fun isMenuKey(key: Key): Boolean =
    key == Key.Menu

/**
 * TV 大卡片基础容器（用于继续观看、视频网格卡、常用目录瓷砖、专辑封面卡）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TvFocusCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onMenuAction: (() -> Unit)? = null,
    selected: Boolean = false,
    enabled: Boolean = true,
    focusedScale: Float = TvFocusDefaults.CARD_FOCUS_SCALE,
    shape: Shape = RoundedCornerShape(14.dp),
    containerColor: Color = TvColors.Surface,
    selectedContainerColor: Color = TvColors.SurfaceSelected,
    focusedContainerColor: Color = TvColors.SurfaceFocused,
    focusBorderColor: Color = TvColors.FocusBorder,
    unfocusedBorderColor: Color = if (selected) TvColors.AccentGreen.copy(alpha = 0.65f) else TvColors.SubtleBorder,
    onFocused: (() -> Unit)? = null,
    content: @Composable BoxScope.(isFocused: Boolean) -> Unit
) {
    var isFocused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (isFocused && enabled) focusedScale else 1f,
        animationSpec = tween(durationMillis = TvFocusDefaults.FOCUS_ANIM_DURATION_MS),
        label = "tvCardScale"
    )
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    val interactionSource = remember { MutableInteractionSource() }

    val bg = when {
        isFocused -> focusedContainerColor
        selected -> selectedContainerColor
        else -> containerColor
    }
    val border = if (isFocused) {
        BorderStroke(TvFocusDefaults.FOCUS_BORDER_WIDTH, focusBorderColor)
    } else {
        BorderStroke(if (selected) 2.dp else 1.dp, unfocusedBorderColor)
    }

    Surface(
        modifier = modifier
            .zIndex(if (isFocused) 1f else 0f)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .bringIntoViewRequester(bringIntoViewRequester)
            .onFocusChanged { state ->
                val nowFocused = state.isFocused
                if (nowFocused && !isFocused) {
                    onFocused?.invoke()
                    scope.launch { bringIntoViewRequester.bringIntoView() }
                }
                isFocused = nowFocused
            }
            .onPreviewKeyEvent { event ->
                if (!enabled) return@onPreviewKeyEvent false
                when {
                    isConfirmKey(event.key) -> {
                        if (event.type == KeyEventType.KeyUp) {
                            onClick()
                        }
                        true
                    }
                    isMenuKey(event.key) && onMenuAction != null -> {
                        if (event.type == KeyEventType.KeyUp) {
                            onMenuAction()
                        }
                        true
                    }
                    else -> false
                }
            }
            .focusable(enabled = enabled, interactionSource = interactionSource)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            ),
        shape = shape,
        color = bg,
        border = border,
        shadowElevation = if (isFocused) 12.dp else 2.dp
    ) {
        Box {
            content(isFocused)
        }
    }
}

/**
 * TV 长列表行容器：
 * 放大倍率严格控制在 1.018f（~1000dp 行宽左右各扩展 ~9dp），在 18dp+ 外边距下绝不裁切。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TvFocusListRow(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onMenuAction: (() -> Unit)? = null,
    selected: Boolean = false,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
    onFocused: (() -> Unit)? = null,
    content: @Composable RowScope.(isFocused: Boolean) -> Unit
) {
    TvFocusCard(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        onMenuAction = onMenuAction,
        selected = selected,
        enabled = enabled,
        focusedScale = TvFocusDefaults.ROW_FOCUS_SCALE,
        shape = RoundedCornerShape(12.dp),
        onFocused = onFocused
    ) { isFocused ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(contentPadding),
            verticalAlignment = Alignment.CenterVertically
        ) {
            content(isFocused)
        }
    }
}

/**
 * TV 遥控器操作按钮（支持主绿色按钮配白色强对比描边 / 暗色次按钮配绿色描边）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TvFocusButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isPrimary: Boolean = false,
    isDanger: Boolean = false,
    selected: Boolean = false,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(horizontal = 22.dp, vertical = 12.dp),
    onFocused: (() -> Unit)? = null
) {
    val containerColor = when {
        !enabled -> TvColors.Surface.copy(alpha = 0.5f)
        isPrimary -> TvColors.AccentGreen
        isDanger -> Color(0xFF3A1A1A)
        selected -> TvColors.SurfaceSelected
        else -> TvColors.SurfaceElevated
    }
    val focusedBg = when {
        isPrimary -> TvColors.FocusBorder
        isDanger -> Color(0xFF5A2020)
        else -> TvColors.SurfaceFocused
    }
    val borderColor = when {
        isPrimary -> TvColors.FocusBorderOnAccent
        isDanger -> TvColors.ErrorRed
        else -> TvColors.FocusBorder
    }
    val textColor = when {
        !enabled -> TvColors.TextMuted
        isPrimary -> Color.Black
        isDanger -> TvColors.ErrorRed
        selected -> TvColors.AccentGreen
        else -> TvColors.TextPrimary
    }

    TvFocusCard(
        onClick = onClick,
        modifier = modifier,
        selected = selected,
        enabled = enabled,
        focusedScale = TvFocusDefaults.BUTTON_FOCUS_SCALE,
        shape = RoundedCornerShape(12.dp),
        containerColor = containerColor,
        selectedContainerColor = containerColor,
        focusedContainerColor = focusedBg,
        focusBorderColor = borderColor,
        unfocusedBorderColor = when {
            isPrimary -> TvColors.AccentGreen
            isDanger -> TvColors.ErrorRed.copy(alpha = 0.5f)
            selected -> TvColors.AccentGreen.copy(alpha = 0.7f)
            else -> TvColors.SubtleBorder
        },
        onFocused = onFocused
    ) { _ ->
        Row(
            modifier = Modifier.padding(contentPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (leadingIcon != null) {
                leadingIcon()
                Spacer(modifier = Modifier.width(10.dp))
            }
            Text(
                text = text,
                style = TvTheme.typography.navLabel.copy(color = textColor),
                maxLines = 1
            )
        }
    }
}

/**
 * TV 遥控器友好型二次确认弹窗（自动捕获焦点、方向键切换取消/确认、返回键关闭）。
 */
@Composable
fun TvConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    cancelText: String = "取消",
    isDanger: Boolean = false,
    confirmLoading: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { cancelFocus.requestFocus() }
    }
    Dialog(
        onDismissRequest = { if (!confirmLoading) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .widthIn(min = 440.dp, max = 640.dp)
                .padding(24.dp),
            shape = RoundedCornerShape(18.dp),
            color = TvColors.SurfaceElevated,
            border = BorderStroke(2.dp, TvColors.SubtleBorder),
            shadowElevation = 16.dp
        ) {
            Column(
                modifier = Modifier.padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                Text(text = title, style = TvTheme.typography.sectionTitle)
                Text(text = message, style = TvTheme.typography.subtitle)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End)
                ) {
                    TvFocusButton(
                        text = cancelText,
                        enabled = !confirmLoading,
                        onClick = onDismiss,
                        modifier = Modifier.focusRequester(cancelFocus)
                    )
                    TvFocusButton(
                        text = if (confirmLoading) "处理中..." else confirmText,
                        isPrimary = !isDanger,
                        isDanger = isDanger,
                        enabled = !confirmLoading,
                        onClick = onConfirm
                    )
                }
            }
        }
    }
}
