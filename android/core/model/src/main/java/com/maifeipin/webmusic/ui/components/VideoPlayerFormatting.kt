package com.maifeipin.webmusic.ui.components

/**
 * 格式化视频播放器顶部副标题：
 * - 自动去除首尾空格并过滤空白字段；
 * - artist 与 album 忽略大小写判重（相同时仅展示一次）；
 * - 两者均为空时不再拼接“未知艺术家”，全空返回空串以隐藏副标题。
 */
fun formatVideoPlayerSubtitle(
    currentIndex: Int,
    playlistSize: Int,
    artist: String?,
    album: String?
): String {
    val parts = ArrayList<String>(3)
    if (playlistSize > 1 && currentIndex in 0 until playlistSize) {
        parts.add("第 ${currentIndex + 1}/$playlistSize 集")
    }
    val seenLower = HashSet<String>()
    for (raw in listOf(artist, album)) {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isNotEmpty() && seenLower.add(trimmed.lowercase())) {
            parts.add(trimmed)
        }
    }
    return parts.joinToString(" • ")
}
