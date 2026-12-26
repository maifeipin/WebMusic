package com.maifeipin.webmusic.ui.navigation

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maifeipin.webmusic.core.player.KeyValueStore
import com.maifeipin.webmusic.core.player.SharedPreferencesKeyValueStore
import com.maifeipin.webmusic.ui.theme.DarkBackground
import com.maifeipin.webmusic.ui.theme.DarkSurface
import com.maifeipin.webmusic.ui.theme.GreenPrimary
import com.maifeipin.webmusic.ui.video.VideoHomeTab

/**
 * 三栏底部导航栏（音乐 / 视频 / 我的）：
 * 固定位于 MiniPlayerBar 下方，暂不做一级页面左右滑动以避免与横向卡片、MiniPlayer 切歌与系统返回手势冲突。
 */
@Composable
fun MainBottomNavBar(
    selectedRoot: RootTab,
    onSelectRoot: (RootTab) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0xFF141619))
    ) {
        HorizontalDivider(color = Color(0xFF262A30), thickness = 0.6.dp)
        NavigationBar(
            containerColor = Color(0xFF141619),
            contentColor = GreenPrimary,
            tonalElevation = 0.dp,
            windowInsets = WindowInsets.navigationBars
        ) {
            NavItemDef(
                tab = RootTab.MUSIC,
                selectedIcon = Icons.Filled.LibraryMusic,
                unselectedIcon = Icons.Outlined.LibraryMusic
            ).let { def ->
                val selected = selectedRoot == def.tab
                NavigationBarItem(
                    selected = selected,
                    onClick = { onSelectRoot(def.tab) },
                    icon = {
                        Icon(
                            imageVector = if (selected) def.selectedIcon else def.unselectedIcon,
                            contentDescription = def.tab.label
                        )
                    },
                    label = {
                        Text(
                            text = def.tab.label,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                        )
                    },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = GreenPrimary,
                        selectedTextColor = GreenPrimary,
                        unselectedIconColor = Color(0xFF8C939C),
                        unselectedTextColor = Color(0xFF8C939C),
                        indicatorColor = GreenPrimary.copy(alpha = 0.14f)
                    )
                )
            }

            NavItemDef(
                tab = RootTab.VIDEO,
                selectedIcon = Icons.Filled.Movie,
                unselectedIcon = Icons.Outlined.Movie
            ).let { def ->
                val selected = selectedRoot == def.tab
                NavigationBarItem(
                    selected = selected,
                    onClick = { onSelectRoot(def.tab) },
                    icon = {
                        Icon(
                            imageVector = if (selected) def.selectedIcon else def.unselectedIcon,
                            contentDescription = def.tab.label
                        )
                    },
                    label = {
                        Text(
                            text = def.tab.label,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                        )
                    },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = GreenPrimary,
                        selectedTextColor = GreenPrimary,
                        unselectedIconColor = Color(0xFF8C939C),
                        unselectedTextColor = Color(0xFF8C939C),
                        indicatorColor = GreenPrimary.copy(alpha = 0.14f)
                    )
                )
            }

            NavItemDef(
                tab = RootTab.MINE,
                selectedIcon = Icons.Filled.Person,
                unselectedIcon = Icons.Outlined.Person
            ).let { def ->
                val selected = selectedRoot == def.tab
                NavigationBarItem(
                    selected = selected,
                    onClick = { onSelectRoot(def.tab) },
                    icon = {
                        Icon(
                            imageVector = if (selected) def.selectedIcon else def.unselectedIcon,
                            contentDescription = def.tab.label
                        )
                    },
                    label = {
                        Text(
                            text = def.tab.label,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                        )
                    },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = GreenPrimary,
                        selectedTextColor = GreenPrimary,
                        unselectedIconColor = Color(0xFF8C939C),
                        unselectedTextColor = Color(0xFF8C939C),
                        indicatorColor = GreenPrimary.copy(alpha = 0.14f)
                    )
                )
            }
        }
    }
}

private data class NavItemDef(
    val tab: RootTab,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
)

/**
 * 统一二级分段胶囊按钮（与视频首页分段胶囊视觉保持完全一致）。
 */
@Composable
fun SubTabPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = if (selected) GreenPrimary else DarkSurface,
        shape = RoundedCornerShape(18.dp),
        border = if (selected) null else BorderStroke(1.dp, Color(0xFF2E2E2E)),
        modifier = modifier.clickable { onClick() }
    ) {
        Text(
            text = label,
            color = if (selected) Color.Black else Color.LightGray,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
        )
    }
}
