package com.maifeipin.webmusic.core.player

import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.ui.directory.DirectoryRef

enum class VideoPlaybackSource {
    DIRECTORY,
    RECURSIVE_DIRECTORY,
    SEARCH,
    CONTINUE_WATCHING,
    PLAYLIST,
    OFFLINE
}

enum class VideoSortMode(val apiSortBy: String) {
    EPISODE("episode"),
    PATH_EPISODE("path_episode"),
    TITLE("title"),
    ORIGINAL("original");

    companion object {
        fun fromStored(raw: String?): VideoSortMode {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) || it.apiSortBy.equals(raw, ignoreCase = true) }
                ?: EPISODE
        }
    }
}

/**
 * 统一视频播放上下文：记录播放来源、目录范围、递归状态、排序策略与升降序方向。
 * 播放器选集、自动连播以及「继续观看」恢复都基于此上下文，确保跨季递归与倒序连播一致不丢失。
 */
data class VideoPlaybackContext(
    val source: VideoPlaybackSource,
    val sourceId: Int? = null,
    val directoryPath: String? = null,
    val directoryDisplayName: String? = null,
    val recursive: Boolean = false,
    val sortMode: VideoSortMode = if (recursive) VideoSortMode.PATH_EPISODE else VideoSortMode.EPISODE,
    val sortDescending: Boolean = false
) {
    val normalizedDirectoryPath: String?
        get() = directoryPath?.let { DirectoryRef.normalizeDirPath(it) }

    val canFetchServerDirectoryPlaylist: Boolean
        get() = source != VideoPlaybackSource.PLAYLIST &&
            source != VideoPlaybackSource.OFFLINE &&
            (sourceId != null || !normalizedDirectoryPath.isNullOrBlank())

    fun effectiveSortBy(): String = when {
        sortMode == VideoSortMode.TITLE -> VideoSortMode.TITLE.apiSortBy
        sortMode == VideoSortMode.PATH_EPISODE || recursive -> VideoSortMode.PATH_EPISODE.apiSortBy
        else -> VideoSortMode.EPISODE.apiSortBy
    }

    fun effectiveSortDirection(): String = if (sortDescending) "desc" else "asc"

    companion object {
        fun forDirectory(
            ref: DirectoryRef,
            recursive: Boolean,
            sortDescending: Boolean = false,
            sortMode: VideoSortMode = if (recursive) VideoSortMode.PATH_EPISODE else VideoSortMode.EPISODE
        ): VideoPlaybackContext {
            return VideoPlaybackContext(
                source = if (recursive) VideoPlaybackSource.RECURSIVE_DIRECTORY else VideoPlaybackSource.DIRECTORY,
                sourceId = ref.sourceId,
                directoryPath = ref.normalizedPath,
                directoryDisplayName = ref.displayName,
                recursive = recursive,
                sortMode = sortMode,
                sortDescending = sortDescending
            )
        }

        fun forMediaItem(
            song: MediaFileDto,
            source: VideoPlaybackSource = VideoPlaybackSource.SEARCH,
            sortDescending: Boolean = false
        ): VideoPlaybackContext {
            val dir = song.parentPath?.takeIf { it.isNotBlank() }
                ?: VideoEpisodeSorter.parentDirectoryOf(song.filePath)
            return VideoPlaybackContext(
                source = source,
                sourceId = song.scanSourceId,
                directoryPath = dir?.let { DirectoryRef.normalizeDirPath(it) },
                directoryDisplayName = dir?.let { DirectoryRef.leafNameOf(it) },
                recursive = false,
                sortMode = VideoSortMode.EPISODE,
                sortDescending = sortDescending
            )
        }

        fun forPlaylist(): VideoPlaybackContext = VideoPlaybackContext(
            source = VideoPlaybackSource.PLAYLIST,
            recursive = false,
            sortMode = VideoSortMode.ORIGINAL,
            sortDescending = false
        )

        fun forOffline(song: MediaFileDto): VideoPlaybackContext = VideoPlaybackContext(
            source = VideoPlaybackSource.OFFLINE,
            directoryPath = VideoEpisodeSorter.parentDirectoryOf(song.filePath),
            recursive = false,
            sortMode = VideoSortMode.EPISODE,
            sortDescending = false
        )
    }
}
