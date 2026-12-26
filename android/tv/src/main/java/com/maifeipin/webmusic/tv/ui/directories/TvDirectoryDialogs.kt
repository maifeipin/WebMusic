package com.maifeipin.webmusic.tv.ui.directories

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.maifeipin.webmusic.core.player.PinnedVideoDirectory
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.focus.TvFocusButton
import com.maifeipin.webmusic.tv.ui.focus.TvFocusListRow
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvTheme

/**
 * TV 目录内搜索弹窗：
 * 支持当前目录（自动递归子树）检索，并一键跳转至全库搜索。
 */
@Composable
fun TvDirectorySearchDialog(
    directoryName: String,
    initialQuery: String,
    onSubmit: (String) -> Unit,
    onClear: () -> Unit,
    onOpenGlobalSearch: () -> Unit,
    onDismiss: () -> Unit
) {
    var draft by remember(initialQuery) { mutableStateOf(initialQuery) }
    val fieldFocus = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        runCatching { fieldFocus.requestFocus() }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .widthIn(min = 520.dp, max = 720.dp)
                .padding(24.dp),
            shape = RoundedCornerShape(18.dp),
            color = TvColors.SurfaceElevated,
            border = BorderStroke(2.dp, TvColors.SubtleBorder),
            shadowElevation = 18.dp
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    text = "目录内搜索 · $directoryName",
                    style = TvTheme.typography.sectionTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "自动在当前目录及全部子目录内匹配视频与音频文件",
                    style = TvTheme.typography.subtitle.copy(color = TvColors.TextMuted)
                )

                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    singleLine = true,
                    placeholder = {
                        Text(
                            text = "输入片名、集号、歌手或曲名...",
                            style = TvTheme.typography.cardTitle.copy(color = TvColors.TextMuted)
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = TvColors.AccentGreen
                        )
                    },
                    textStyle = TvTheme.typography.cardTitle.copy(color = TvColors.TextPrimary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(
                        onSearch = {
                            keyboardController?.hide()
                            onSubmit(draft.trim())
                            onDismiss()
                        }
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = TvColors.AccentGreen,
                        unfocusedBorderColor = TvColors.SubtleBorder,
                        focusedContainerColor = TvColors.Surface,
                        unfocusedContainerColor = TvColors.Surface,
                        cursorColor = TvColors.AccentGreen
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(fieldFocus)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TvFocusButton(
                        text = "搜索当前目录",
                        isPrimary = true,
                        onClick = {
                            keyboardController?.hide()
                            onSubmit(draft.trim())
                            onDismiss()
                        }
                    )
                    if (draft.isNotBlank() || initialQuery.isNotBlank()) {
                        TvActionChip(
                            label = "清空搜索",
                            icon = Icons.Default.Clear,
                            onClick = {
                                draft = ""
                                onClear()
                                onDismiss()
                            }
                        )
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    TvActionChip(
                        label = "去全库搜索 ›",
                        onClick = {
                            keyboardController?.hide()
                            onDismiss()
                            onOpenGlobalSearch()
                        }
                    )
                }
            }
        }
    }
}

/**
 * TV 常用收藏目录直达弹窗（点击直达并自动展开左侧目录树全部祖先节点，菜单键可取消收藏）。
 */
@Composable
fun TvPinnedDirectoriesDialog(
    pinnedDirectories: List<PinnedVideoDirectory>,
    onSelectPinned: (PinnedVideoDirectory) -> Unit,
    onUnpin: (PinnedVideoDirectory) -> Unit,
    onDismiss: () -> Unit
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(pinnedDirectories.size) {
        if (pinnedDirectories.isNotEmpty()) {
            runCatching { firstFocus.requestFocus() }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .widthIn(min = 500.dp, max = 700.dp)
                .padding(24.dp),
            shape = RoundedCornerShape(18.dp),
            color = TvColors.SurfaceElevated,
            border = BorderStroke(2.dp, TvColors.SubtleBorder),
            shadowElevation = 18.dp
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "常用收藏目录（${pinnedDirectories.size}）",
                    style = TvTheme.typography.sectionTitle
                )
                if (pinnedDirectories.isEmpty()) {
                    Text(
                        text = "暂无收藏目录。在任意目录工具栏点击「收藏目录」或按菜单键即可固定至此。",
                        style = TvTheme.typography.subtitle.copy(color = TvColors.TextMuted)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    TvFocusButton(
                        text = "知道了",
                        isPrimary = true,
                        modifier = Modifier.focusRequester(firstFocus),
                        onClick = onDismiss
                    )
                } else {
                    Text(
                        text = "确认键直达并展开目录树 · 菜单键取消收藏",
                        style = TvTheme.typography.subtitle.copy(color = TvColors.TextMuted)
                    )
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        itemsIndexed(pinnedDirectories, key = { _, p -> p.stableKey }) { idx, pinned ->
                            TvFocusListRow(
                                onClick = {
                                    onDismiss()
                                    onSelectPinned(pinned)
                                },
                                onMenuAction = { onUnpin(pinned) },
                                modifier = if (idx == 0) Modifier.focusRequester(firstFocus) else Modifier,
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
                            ) { _ ->
                                Icon(
                                    imageVector = Icons.Default.Star,
                                    contentDescription = null,
                                    tint = TvColors.WarningAmber,
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(modifier = Modifier.size(12.dp))
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = pinned.displayName,
                                        style = TvTheme.typography.cardTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = buildString {
                                            pinned.sourceName?.takeIf { it.isNotBlank() }?.let {
                                                append(it)
                                                if (pinned.path.isNotBlank()) append(" / ")
                                            }
                                            append(pinned.path.ifBlank { "根目录" })
                                        },
                                        style = TvTheme.typography.subtitle,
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
