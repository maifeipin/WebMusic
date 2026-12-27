package com.maifeipin.webmusic.tv.ui.video

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.maifeipin.webmusic.core.network.PersonRoleFilter
import com.maifeipin.webmusic.tv.ui.components.TvActionChip
import com.maifeipin.webmusic.tv.ui.components.TvEmptyOrErrorCard
import com.maifeipin.webmusic.tv.ui.components.TvLoadingPane
import com.maifeipin.webmusic.tv.ui.theme.TvColors
import com.maifeipin.webmusic.tv.ui.theme.TvFontScale
import com.maifeipin.webmusic.tv.ui.theme.TvScreenClass
import com.maifeipin.webmusic.tv.ui.theme.TvTheme
import com.maifeipin.webmusic.ui.host.WebMusicHostState

/**
 * TV 影视人物作品页（导演 / 演员严格区分，零硬编码，直接由后端 DirectorsJson / ActorsJson 驱动）：
 * 例如查看「周星驰」时，切到「参演作品」仅展示其参演影片，切到「导演作品」仅展示其执导影片。
 */
@Composable
fun TvPersonWorksScreen(
    host: WebMusicHostState,
    onOpenWorkDetail: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val workVm = host.library.videoWorkViewModel
    val layout = TvTheme.layout
    val typography = TvTheme.typography
    val personName = workVm.activePersonName ?: return
    val role = workVm.activePersonRole
    val profile = workVm.activePersonProfile
    val works = workVm.personWorks

    BackHandler(enabled = host.video.activeSong == null && workVm.activeWorkId == null) {
        onDismiss()
    }

    val isExtraLarge = layout.fontScale == TvFontScale.EXTRA_LARGE
    val cols = when (layout.screenClass) {
        TvScreenClass.COMPACT -> if (isExtraLarge) 3 else 4
        TvScreenClass.STANDARD -> if (isExtraLarge) 4 else 5
        TvScreenClass.WIDE -> if (isExtraLarge) 5 else 6
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TvColors.Background)
            .padding(horizontal = 32.dp, vertical = 22.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            TvActionChip(
                label = "返回",
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                onClick = onDismiss
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(text = personName, style = typography.pageTitle)
                val meta = buildString {
                    if (profile != null) {
                        if (profile.directorCount > 0) append("导演 ${profile.directorCount} 部")
                        if (profile.directorCount > 0 && profile.actorCount > 0) append(" · ")
                        if (profile.actorCount > 0) append("参演 ${profile.actorCount} 部")
                    } else {
                        append("共 ${workVm.personTotalWorks} 部相关本地作品")
                    }
                }
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        style = typography.subtitle.copy(color = TvColors.TextSecondary)
                    )
                }
            }
        }

        // 严格角色切换：全部 / 导演作品 / 参演作品
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PersonRoleFilter.values().forEach { r ->
                val badge = when {
                    profile != null && r == PersonRoleFilter.DIRECTOR -> " (${profile.directorCount})"
                    profile != null && r == PersonRoleFilter.ACTOR -> " (${profile.actorCount})"
                    r == role && workVm.personTotalWorks > 0 -> " (${workVm.personTotalWorks})"
                    else -> ""
                }
                TvActionChip(
                    label = "${r.label}$badge",
                    selected = role == r,
                    onClick = { workVm.selectPersonRole(r) }
                )
            }
        }

        when {
            workVm.isPersonLoading && works.isEmpty() -> TvLoadingPane("正在查询「$personName」的${role.label}...")
            workVm.personError != null && works.isEmpty() -> TvEmptyOrErrorCard(
                title = "加载人物作品失败",
                subtitle = workVm.personError ?: "请检查网络",
                actionLabel = "重试",
                isError = true,
                icon = Icons.Default.Refresh,
                onAction = { workVm.retryPersonWorks() }
            )
            works.isEmpty() -> TvEmptyOrErrorCard(
                title = "暂无符合条件的本地作品",
                subtitle = "当前角色「${role.label}」下未找到「$personName」的已入库影片",
                actionLabel = if (role != PersonRoleFilter.ALL) "查看全部角色" else null,
                icon = Icons.Default.Movie,
                onAction = if (role != PersonRoleFilter.ALL) {
                    { workVm.selectPersonRole(PersonRoleFilter.ALL) }
                } else null
            )
            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(cols),
                contentPadding = PaddingValues(top = 6.dp, bottom = 36.dp),
                horizontalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                verticalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(works, key = { _, w -> "pw_${w.id}" }) { idx, work ->
                    TvWorkPosterCard(
                        work = work,
                        serverUrl = host.auth.activeServerUrl,
                        authToken = host.auth.tokenManager.token,
                        onFocused = {
                            if (idx >= works.size - cols * 2 && workVm.personError == null) {
                                workVm.loadMorePersonWorks()
                            }
                        },
                        onClick = { onOpenWorkDetail(work.id) }
                    )
                }
                if (works.size < workVm.personTotalWorks) {
                    item(span = { GridItemSpan(cols) }, key = "pw_load_more") {
                        TvPagingFooterButton(
                            isLoading = workVm.isPersonLoadingMore,
                            error = workVm.personError,
                            loaded = works.size,
                            total = workVm.personTotalWorks,
                            onLoadMore = { workVm.loadMorePersonWorks() }
                        )
                    }
                }
            }
        }
    }
}
