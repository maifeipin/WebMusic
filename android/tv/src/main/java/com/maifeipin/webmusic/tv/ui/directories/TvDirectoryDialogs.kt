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
import com.maifeipin.webmusic.ui.directory.DirectoryContentViewMode
import com.maifeipin.webmusic.ui.directory.DirectorySortField
import com.maifeipin.webmusic.ui.discover.PinnedDiscoverDirectory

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

/**
 * TV 目录浏览器「更多 ⋮」选项抽屉（阶段 3.2A 工具栏瘦身收口）：
 * 将视图模式、递归开关、排序方式/方向、目录收藏、常用目录、刷新与清理已看收口至高对比大字菜单，
 * 释放主屏工具栏密度，支持遥控器确认键点击或菜单键随时呼出。
 */
@Composable
fun TvDirectoryOptionsDialog(
    directoryName: String,
    viewMode: DirectoryContentViewMode,
    recursive: Boolean,
    sortField: DirectorySortField,
    sortDescending: Boolean,
    hasSelectedDir: Boolean,
    isCurrentDirPinned: Boolean,
    pinnedCount: Int,
    watchedCount: Int,
    onToggleViewMode: () -> Unit,
    onToggleRecursive: () -> Unit,
    onCycleSortField: () -> Unit,
    onToggleSortDirection: () -> Unit,
    onTogglePinCurrent: () -> Unit,
    onOpenPinnedSheet: () -> Unit,
    onRefreshCurrent: () -> Unit,
    onRequestClearWatched: () -> Unit,
    onDismiss: () -> Unit
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { firstFocus.requestFocus() }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .widthIn(min = 480.dp, max = 660.dp)
                .padding(24.dp),
            shape = RoundedCornerShape(18.dp),
            color = TvColors.SurfaceElevated,
            border = BorderStroke(2.dp, TvColors.SubtleBorder),
            shadowElevation = 18.dp
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "浏览选项 · $directoryName",
                    style = TvTheme.typography.sectionTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item(key = "opt_view") {
                        TvOptionRow(
                            title = "视图模式",
                            value = if (viewMode == DirectoryContentViewMode.GRID) "网格海报 · 切换为列表" else "紧凑列表 · 切换为网格",
                            modifier = Modifier.focusRequester(firstFocus),
                            onClick = {
                                onToggleViewMode()
                                onDismiss()
                            }
                        )
                    }
                    item(key = "opt_rec") {
                        TvOptionRow(
                            title = "包含子目录（递归）",
                            value = if (recursive) "已开启 · 仅看当前目录" else "已关闭 · 展开全部子目录",
                            highlight = recursive,
                            onClick = {
                                onToggleRecursive()
                                onDismiss()
                            }
                        )
                    }
                    item(key = "opt_sort_field") {
                        TvOptionRow(
                            title = "排序依据",
                            value = "${sortField.label} · 点击切换",
                            onClick = {
                                onCycleSortField()
                                onDismiss()
                            }
                        )
                    }
                    item(key = "opt_sort_dir") {
                        TvOptionRow(
                            title = "排序方向",
                            value = if (sortDescending) "倒序 ↓ · 切换为正序" else "正序 ↑ · 切换为倒序",
                            highlight = sortDescending,
                            onClick = {
                                onToggleSortDirection()
                                onDismiss()
                            }
                        )
                    }
                    if (hasSelectedDir) {
                        item(key = "opt_pin") {
                            TvOptionRow(
                                title = if (isCurrentDirPinned) "取消收藏当前目录" else "收藏当前目录",
                                value = if (isCurrentDirPinned) "已固定到常用目录" else "固定到常用目录方便直达",
                                highlight = isCurrentDirPinned,
                                onClick = {
                                    onTogglePinCurrent()
                                    onDismiss()
                                }
                            )
                        }
                    }
                    item(key = "opt_pinned_sheet") {
                        TvOptionRow(
                            title = "常用收藏目录",
                            value = if (pinnedCount > 0) "查看全部 $pinnedCount 个收藏目录" else "暂无收藏目录",
                            onClick = {
                                onDismiss()
                                onOpenPinnedSheet()
                            }
                        )
                    }
                    item(key = "opt_refresh") {
                        TvOptionRow(
                            title = "刷新当前目录",
                            value = "重新从服务端拉取最新媒体列表",
                            onClick = {
                                onRefreshCurrent()
                                onDismiss()
                            }
                        )
                    }
                    if (watchedCount > 0) {
                        item(key = "opt_clear_watch") {
                            TvOptionRow(
                                title = "清除当前目录已看记录（$watchedCount）",
                                value = "仅清除本地观看断点，不影响 NAS 原文件",
                                isDanger = true,
                                onClick = {
                                    onDismiss()
                                    onRequestClearWatched()
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvOptionRow(
    title: String,
    value: String,
    highlight: Boolean = false,
    isDanger: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    TvFocusListRow(
        onClick = onClick,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
    ) { _ ->
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = TvTheme.typography.cardTitle.copy(
                    color = when {
                        isDanger -> TvColors.ErrorRed
                        highlight -> TvColors.AccentGreen
                        else -> TvColors.TextPrimary
                    }
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = TvTheme.typography.subtitle.copy(color = TvColors.TextMuted),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * TV「发现」常用目录直达弹窗（例如 Download / hdsky，点击直达，菜单键取消收藏）。
 */
@Composable
fun TvPinnedDiscoverDialog(
    pinnedDirectories: List<PinnedDiscoverDirectory>,
    onSelectPinned: (PinnedDiscoverDirectory) -> Unit,
    onUnpin: (PinnedDiscoverDirectory) -> Unit,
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
                    text = "常用发现目录（${pinnedDirectories.size}）",
                    style = TvTheme.typography.sectionTitle
                )
                if (pinnedDirectories.isEmpty()) {
                    Text(
                        text = "暂无收藏的发现目录。进入任意下载目录后点击「收藏」即可固定至此。",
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
                        text = "确认键直达实时目录 · 菜单键取消收藏",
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
                                            append(pinned.sourceName)
                                            if (pinned.normalizedPath.isNotEmpty()) {
                                                append(" / ")
                                                append(pinned.normalizedPath)
                                            }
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
