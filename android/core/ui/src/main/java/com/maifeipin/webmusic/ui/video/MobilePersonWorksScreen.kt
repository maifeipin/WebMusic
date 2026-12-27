package com.maifeipin.webmusic.ui.video

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maifeipin.webmusic.core.network.PersonRoleFilter
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.ui.components.EmptyStateView
import com.maifeipin.webmusic.ui.components.ErrorRetryView
import com.maifeipin.webmusic.ui.components.LoadingStateView
import com.maifeipin.webmusic.ui.navigation.SubTabPill
import com.maifeipin.webmusic.ui.theme.DarkBackground

/**
 * 手机端影视人物作品页（导演 / 演员严格区分，精确姓名匹配 + 分页加载）。
 */
@Composable
fun MobilePersonWorksScreen(
    workVm: VideoWorkViewModel,
    tokenManager: TokenManager,
    isDetailOpen: Boolean,
    isPlayerOpen: Boolean,
    onOpenWorkDetail: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val personName = workVm.activePersonName ?: return
    val role = workVm.activePersonRole
    val profile = workVm.activePersonProfile
    val works = workVm.personWorks
    val gridState = rememberLazyGridState()

    BackHandler(enabled = !isDetailOpen && !isPlayerOpen) {
        onDismiss()
    }

    val shouldLoadMore by remember {
        derivedStateOf {
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val loaded = workVm.personWorks.size
            loaded > 0 && lastVisible >= loaded - 6 && loaded < workVm.personTotalWorks
        }
    }
    LaunchedEffect(shouldLoadMore, workVm.isPersonLoading, workVm.isPersonLoadingMore, workVm.personError) {
        if (shouldLoadMore && !workVm.isPersonLoading && !workVm.isPersonLoadingMore && workVm.personError == null) {
            workVm.loadMorePersonWorks()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onDismiss) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = Color.White)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = personName,
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
                val meta = buildString {
                    if (profile != null) {
                        if (profile.directorCount > 0) append("导演 ${profile.directorCount} 部")
                        if (profile.directorCount > 0 && profile.actorCount > 0) append(" · ")
                        if (profile.actorCount > 0) append("参演 ${profile.actorCount} 部")
                    } else if (workVm.personTotalWorks > 0) {
                        append("共 ${workVm.personTotalWorks} 部相关本地作品")
                    }
                }
                if (meta.isNotBlank()) {
                    Text(text = meta, color = Color.Gray, fontSize = 12.sp)
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            PersonRoleFilter.values().forEach { r ->
                val badge = when {
                    profile != null && r == PersonRoleFilter.DIRECTOR -> " (${profile.directorCount})"
                    profile != null && r == PersonRoleFilter.ACTOR -> " (${profile.actorCount})"
                    r == role && workVm.personTotalWorks > 0 -> " (${workVm.personTotalWorks})"
                    else -> ""
                }
                SubTabPill(
                    label = "${r.label}$badge",
                    selected = role == r,
                    onClick = { workVm.selectPersonRole(r) }
                )
            }
        }

        when {
            workVm.isPersonLoading && works.isEmpty() -> LoadingStateView()
            workVm.personError != null && works.isEmpty() -> ErrorRetryView(
                message = workVm.personError ?: "加载人物作品失败",
                onRetry = { workVm.retryPersonWorks() }
            )
            works.isEmpty() -> EmptyStateView(message = "当前角色下未找到「$personName」的已入库作品")
            else -> LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(3),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(works, key = { _, w -> "mpw_${w.id}" }) { _, work ->
                    MobileWorkPosterCard(
                        work = work,
                        serverUrl = tokenManager.activeServerUrl,
                        authToken = tokenManager.token,
                        onClick = { onOpenWorkDetail(work.id) }
                    )
                }
                if (works.size < workVm.personTotalWorks) {
                    item(span = { GridItemSpan(3) }, key = "mpw_more") {
                        MobilePagingFooter(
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
