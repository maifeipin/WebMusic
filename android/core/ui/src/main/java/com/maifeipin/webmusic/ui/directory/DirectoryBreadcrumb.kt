package com.maifeipin.webmusic.ui.directory

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.maifeipin.webmusic.ui.theme.GreenPrimary

/**
 * 通用可横滑目录面包屑组件（供视频目录与后续音频目录共享）。
 * 点击任意层级按物理目录层级跳转。
 */
@Composable
fun DirectoryBreadcrumb(
    rootLabel: String,
    currentRef: DirectoryRef,
    onNavigateRoot: () -> Unit,
    onNavigateSegment: (DirectoryRef) -> Unit,
    modifier: Modifier = Modifier
) {
    val segments = currentRef.breadcrumbSegments()
    val scrollState = rememberScrollState()

    // 进入更深目录时自动滚到最右侧以展示当前目录名
    LaunchedEffect(currentRef.stableKey, segments.size) {
        scrollState.animateScrollTo(scrollState.maxValue)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(scrollState)
            .padding(horizontal = 14.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            color = Color.White.copy(alpha = 0.08f),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.clickable { onNavigateRoot() }
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Folder,
                    contentDescription = null,
                    tint = Color.LightGray,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = rootLabel,
                    color = Color.LightGray,
                    fontSize = 12.sp
                )
            }
        }

        segments.forEachIndexed { idx, seg ->
            val isLast = idx == segments.lastIndex
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = Color.Gray,
                modifier = Modifier
                    .padding(horizontal = 2.dp)
                    .size(16.dp)
            )
            Surface(
                color = if (isLast) GreenPrimary.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.06f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.clickable(enabled = !isLast) {
                    onNavigateSegment(seg)
                }
            ) {
                Text(
                    text = seg.displayName,
                    color = if (isLast) GreenPrimary else Color.LightGray,
                    fontSize = 12.sp,
                    fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
    }
}
