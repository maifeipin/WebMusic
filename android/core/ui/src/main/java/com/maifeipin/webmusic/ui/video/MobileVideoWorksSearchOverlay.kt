package com.maifeipin.webmusic.ui.video

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maifeipin.webmusic.core.network.PersonRoleFilter
import com.maifeipin.webmusic.core.network.TokenManager
import com.maifeipin.webmusic.core.network.VideoWorkPersonDto
import com.maifeipin.webmusic.core.network.VideoWorkSummaryDto
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.ui.components.EmptyStateView
import com.maifeipin.webmusic.ui.components.ErrorRetryView
import com.maifeipin.webmusic.ui.components.LoadingStateView
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 手机端影视搜索全屏浮层（同时匹配人物导演/演员与片名/原名/标签/类型）。
 */
@Composable
fun MobileVideoWorksSearchOverlay(
    tokenManager: TokenManager,
    isChildOverlayOpen: Boolean,
    onOpenWorkDetail: (Int) -> Unit,
    onOpenPerson: (VideoWorkPersonDto, PersonRoleFilter) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember(tokenManager.serverUrl, tokenManager.username) { mutableStateOf("") }
    var people by remember(tokenManager.serverUrl, tokenManager.username) { mutableStateOf<List<VideoWorkPersonDto>>(emptyList()) }
    var works by remember(tokenManager.serverUrl, tokenManager.username) { mutableStateOf<List<VideoWorkSummaryDto>>(emptyList()) }
    var isLoading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var searchNonce by remember { mutableIntStateOf(0) }
    val focusRequester = remember { FocusRequester() }

    BackHandler(enabled = !isChildOverlayOpen) {
        onDismiss()
    }

    LaunchedEffect(Unit) {
        delay(80L)
        runCatching { focusRequester.requestFocus() }
    }

    LaunchedEffect(query, searchNonce, tokenManager.activeServerUrl, tokenManager.token) {
        val clean = query.trim()
        if (clean.isEmpty()) {
            people = emptyList()
            works = emptyList()
            error = null
            isLoading = false
            return@LaunchedEffect
        }
        delay(320L)
        isLoading = true
        error = null
        try {
            val api = WebMusicNetwork.createApi(tokenManager)
            val foundPeople = runCatching {
                withContext(Dispatchers.IO) {
                    api.getVideoWorkPeople(query = clean, role = "any", limit = 12).items
                }
            }.getOrDefault(emptyList())
            val foundWorks = withContext(Dispatchers.IO) {
                api.getVideoWorks(tag = clean, sortBy = "composite", sortDirection = "desc", page = 1, pageSize = 36).items
            }
            people = foundPeople
            works = foundWorks
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = "搜索失败：${e.message ?: "请检查网络"}"
        } finally {
            isLoading = false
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
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(onClick = onDismiss) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = Color.White)
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索片名、导演、演员、类型...", fontSize = 13.sp) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = Color.Gray) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "清空", tint = Color.Gray)
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = GreenPrimary,
                    unfocusedBorderColor = Color(0xFF313740),
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White
                ),
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp)
                    .focusRequester(focusRequester)
            )
        }

        when {
            query.isBlank() -> EmptyStateView(message = "输入片名、原名、导演或演员姓名\n例如：诺兰、周星驰、黑镜、科幻")
            isLoading && works.isEmpty() && people.isEmpty() -> LoadingStateView()
            error != null && works.isEmpty() && people.isEmpty() -> ErrorRetryView(
                message = error ?: "搜索失败",
                onRetry = { searchNonce++ }
            )
            works.isEmpty() && people.isEmpty() -> EmptyStateView(message = "未找到与「${query.trim()}」相关的影视作品或人物")
            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                if (people.isNotEmpty()) {
                    item(span = { GridItemSpan(3) }, key = "srch_people_section") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "相关人物",
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            )
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                itemsIndexed(people, key = { _, p -> "sp_${p.name}" }) { _, person ->
                                    val roleHint = when {
                                        person.directorCount > 0 && person.actorCount > 0 ->
                                            "导${person.directorCount}/演${person.actorCount}"
                                        person.directorCount > 0 -> "导演 ${person.directorCount}"
                                        else -> "参演 ${person.actorCount}"
                                    }
                                    val defaultRole = when {
                                        person.directorCount > 0 && person.actorCount == 0 -> PersonRoleFilter.DIRECTOR
                                        person.actorCount > 0 && person.directorCount == 0 -> PersonRoleFilter.ACTOR
                                        else -> PersonRoleFilter.ALL
                                    }
                                    Surface(
                                        color = DarkSurface,
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(0.8.dp, Color(0xFF343A43)),
                                        modifier = Modifier.clickable { onOpenPerson(person, defaultRole) }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Person,
                                                contentDescription = null,
                                                tint = GreenPrimary,
                                                modifier = Modifier.size(15.dp)
                                            )
                                            Column {
                                                Text(person.name, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                                Text(roleHint, color = Color.Gray, fontSize = 10.sp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (works.isNotEmpty()) {
                    item(span = { GridItemSpan(3) }, key = "srch_works_header") {
                        Text(
                            text = "相关作品 (${works.size})",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    itemsIndexed(works, key = { _, w -> "sw_${w.id}" }) { _, work ->
                        MobileWorkPosterCard(
                            work = work,
                            serverUrl = tokenManager.activeServerUrl,
                            authToken = tokenManager.token,
                            onClick = { onOpenWorkDetail(work.id) }
                        )
                    }
                }
            }
        }
    }
}
