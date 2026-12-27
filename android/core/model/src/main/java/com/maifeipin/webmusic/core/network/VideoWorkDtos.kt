package com.maifeipin.webmusic.core.network

import java.util.Locale

data class VideoWorkRatingDto(
    val provider: String = "",
    val score: Double = 0.0,
    val maxScore: Double = 10.0,
    val voteCount: Long? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val observedAt: String? = null
)

data class VideoWorkExternalIdDto(
    val provider: String = "",
    val externalId: String = "",
    val seasonNumber: Int? = null,
    val canonicalUrl: String? = null
)

data class VideoWorkSeasonDto(
    val id: Int = 0,
    val seasonNumber: Int = 0,
    val title: String? = null,
    val releaseYear: Int? = null,
    val episodeCount: Int? = null
)

data class VideoWorkArtworkDto(
    val imageType: String = "",
    val sourceKind: String = "",
    val url: String? = null,
    val versionTag: String? = null
)

data class MediaArtworkLookupRequest(
    val mediaFileIds: List<Int>
)

data class MediaArtworkLookupItemDto(
    val mediaFileId: Int = 0,
    val workId: Int = 0,
    val workTitle: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null
) {
    /** 16:9 横卡优先使用 backdrop，无剧照时退回 poster。 */
    fun preferredLandscapeArtwork(): String? =
        backdropUrl?.takeIf { it.isNotBlank() } ?: posterUrl?.takeIf { it.isNotBlank() }
}

data class MediaArtworkLookupResponse(
    val items: List<MediaArtworkLookupItemDto> = emptyList()
)

data class VideoWorkFileLinkDto(
    val id: Int = 0,
    val mediaFileId: Int = 0,
    val seasonId: Int? = null,
    val seasonNumber: Int? = null,
    val episodeStart: Int? = null,
    val episodeEnd: Int? = null,
    val versionLabel: String? = null,
    val resolutionTag: String? = null,
    val hdrTag: String? = null,
    val isPrimaryVersion: Boolean = false,
    val title: String? = null,
    val fileName: String? = null,
    val filePath: String? = null,
    val sizeBytes: Long? = null,
    val durationSeconds: Double? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val parentPath: String? = null,
    val scanSourceId: Int? = null
) {
    fun toMediaFileDto(fallbackTitle: String? = null): MediaFileDto = MediaFileDto(
        id = mediaFileId,
        filePath = filePath ?: fileName ?: parentPath,
        title = title?.takeIf { it.isNotBlank() } ?: fallbackTitle ?: fileName ?: "视频 #$mediaFileId",
        artist = null,
        album = null,
        genre = null,
        year = null,
        duration = null,
        sizeBytes = sizeBytes,
        fileHash = null,
        totalSeconds = durationSeconds,
        mediaType = "video",
        coverArt = null,
        container = null,
        audioCodec = audioCodec,
        bitrateKbps = null,
        sampleRateHz = null,
        bitDepth = null,
        channels = null,
        scanSourceId = scanSourceId,
        parentPath = parentPath,
        videoCodec = videoCodec,
        width = width,
        height = height
    )

    fun displayEpisodeLabel(indexFallback: Int): String {
        val ep = episodeStart
        return when {
            ep != null && episodeEnd != null && episodeEnd > ep -> "E%02d-E%02d".format(ep, episodeEnd)
            ep != null -> "E%02d".format(ep)
            else -> "第 ${indexFallback + 1} 项"
        }
    }

    fun displayVersionText(): String {
        val parts = mutableListOf<String>()
        if (!versionLabel.isNullOrBlank()) {
            return versionLabel
        }
        resolutionTag?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        hdrTag?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        videoCodec?.takeIf { it.isNotBlank() }?.let { parts.add(it.uppercase(Locale.US)) }
        sizeBytes?.takeIf { it > 0L }?.let { parts.add(VideoWorkFormatter.formatSizeCompact(it)) }
        return if (parts.isNotEmpty()) parts.joinToString(" · ") else (fileName ?: "默认版本")
    }
}

data class VideoWorkSummaryDto(
    val id: Int = 0,
    val workType: String = "movie",
    val title: String = "",
    val originalTitle: String? = null,
    val releaseYear: Int? = null,
    val runtimeMinutes: Int? = null,
    val episodeCount: Int? = null,
    val genres: List<String> = emptyList(),
    val summary: String? = null,
    val matchStatus: String = "auto_matched",
    val isManualLocked: Boolean = false,
    val doubanScore: Double? = null,
    val imdbScore: Double? = null,
    val tmdbScore: Double? = null,
    val compositeScore: Double? = null,
    val linkedFileCount: Int = 0,
    val firstMediaFileId: Int? = null,
    val primaryResolutionTag: String? = null,
    val primaryHdrTag: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val ratings: List<VideoWorkRatingDto> = emptyList()
)

data class VideoWorkDetailDto(
    val id: Int = 0,
    val workType: String = "movie",
    val title: String = "",
    val originalTitle: String? = null,
    val releaseYear: Int? = null,
    val runtimeMinutes: Int? = null,
    val seasonCount: Int? = null,
    val episodeCount: Int? = null,
    val genres: List<String> = emptyList(),
    val countries: List<String> = emptyList(),
    val languages: List<String> = emptyList(),
    val summary: String? = null,
    val directors: List<String> = emptyList(),
    val actors: List<String> = emptyList(),
    val matchStatus: String = "auto_matched",
    val matchConfidence: Double? = null,
    val matchMethod: String? = null,
    val isManualLocked: Boolean = false,
    val isDegradedMetadata: Boolean = false,
    val compositeScore: Double? = null,
    val seasons: List<VideoWorkSeasonDto> = emptyList(),
    val externalIds: List<VideoWorkExternalIdDto> = emptyList(),
    val ratings: List<VideoWorkRatingDto> = emptyList(),
    val artworks: List<VideoWorkArtworkDto> = emptyList(),
    val fileLinks: List<VideoWorkFileLinkDto> = emptyList()
) {
    val posterUrl: String?
        get() = artworks.firstOrNull { it.imageType.equals("POSTER", ignoreCase = true) }?.url

    val backdropUrl: String?
        get() = artworks.firstOrNull { it.imageType.equals("BACKDROP", ignoreCase = true) }?.url

    val isEpisodic: Boolean
        get() = workType.equals("tv", ignoreCase = true) ||
            workType.equals("documentary", ignoreCase = true) ||
            workType.equals("anime", ignoreCase = true) && fileLinks.size > 1 && fileLinks.any { it.episodeStart != null }
}

data class PagedVideoWorksResponse(
    val total: Int = 0,
    val page: Int = 1,
    val pageSize: Int = 40,
    val items: List<VideoWorkSummaryDto> = emptyList()
)

data class VideoWorkGenreFacetDto(
    val key: String = "",
    val label: String = "",
    val count: Int = 0
)

data class VideoWorkCountryFacetDto(
    val key: String = "",
    val label: String = "",
    val count: Int = 0
)

data class VideoWorkDecadeFacetDto(
    val decade: Int = 0,
    val label: String = "",
    val count: Int = 0
)

data class VideoWorkPersonDto(
    val name: String = "",
    val directorCount: Int = 0,
    val actorCount: Int = 0,
    val totalCount: Int = 0
)

data class VideoWorkPeopleResponse(
    val items: List<VideoWorkPersonDto> = emptyList()
)

data class VideoWorkFacetsResponse(
    val total: Int = 0,
    val genres: List<VideoWorkGenreFacetDto> = emptyList(),
    val countries: List<VideoWorkCountryFacetDto> = emptyList(),
    val decades: List<VideoWorkDecadeFacetDto> = emptyList()
)

enum class PersonRoleFilter(val apiValue: String, val label: String) {
    ALL("any", "全部"),
    DIRECTOR("director", "导演作品"),
    ACTOR("actor", "参演作品")
}

data class VideoWorkShelfDto(
    val id: String = "",
    val title: String = "",
    val workType: String? = null,
    val genre: String? = null,
    val minScore: Double? = null,
    val sortBy: String? = null,
    val totalCount: Int = 0,
    val items: List<VideoWorkSummaryDto> = emptyList()
)

data class VideoWorkShelvesResponse(
    val shelves: List<VideoWorkShelfDto> = emptyList()
)

enum class VideoWorkWallFilter(
    val key: String,
    val label: String,
    val apiWorkType: String?,
    val apiMinScore: Double? = null,
    val isShelvesMode: Boolean = false
) {
    FEATURED("featured", "精选", null, isShelvesMode = true),
    ALL("all", "全部", null),
    MOVIE("movie", "电影", "movie"),
    TV("tv", "剧集", "tv"),
    DOCUMENTARY("documentary", "纪录片", "documentary"),
    ANIME("anime", "动画", "anime"),
    HIGH_SCORE("high_score", "高分 8.0+", null, apiMinScore = 8.0)
}

enum class VideoWorkSortOption(
    val apiSortBy: String,
    val label: String
) {
    COMPOSITE("composite", "综合评分"),
    DOUBAN("douban", "豆瓣评分"),
    IMDB("imdb", "IMDb 评分"),
    TMDB("tmdb", "TMDB 评分"),
    YEAR("year", "上映年份"),
    TITLE("title", "名称排序")
}

object VideoWorkFormatter {
    fun workTypeLabel(workType: String?): String = when (workType?.lowercase(Locale.US)) {
        "tv" -> "剧集"
        "documentary" -> "纪录片"
        "anime" -> "动画"
        else -> "电影"
    }

    fun providerLabel(provider: String?): String = when (provider?.lowercase(Locale.US)) {
        "douban" -> "豆瓣"
        "imdb" -> "IMDb"
        "tmdb" -> "TMDB"
        else -> provider?.uppercase(Locale.US).orEmpty()
    }

    fun preferredBadgeText(summary: VideoWorkSummaryDto): String? = when {
        summary.doubanScore != null && summary.doubanScore > 0 -> "豆 %.1f".format(Locale.US, summary.doubanScore)
        summary.imdbScore != null && summary.imdbScore > 0 -> "IMDb %.1f".format(Locale.US, summary.imdbScore)
        summary.tmdbScore != null && summary.tmdbScore > 0 -> "TMDB %.1f".format(Locale.US, summary.tmdbScore)
        summary.compositeScore != null && summary.compositeScore > 0 -> "★ %.1f".format(Locale.US, summary.compositeScore)
        else -> null
    }

    fun topLeftBadgeText(summary: VideoWorkSummaryDto): String? {
        val isSeriesLike = summary.workType.equals("tv", ignoreCase = true) ||
            summary.workType.equals("documentary", ignoreCase = true) ||
            (summary.workType.equals("anime", ignoreCase = true) && summary.linkedFileCount > 3)
        return when {
            isSeriesLike && summary.linkedFileCount > 0 -> "${summary.linkedFileCount}集"
            !summary.primaryResolutionTag.isNullOrBlank() && !summary.primaryHdrTag.isNullOrBlank() ->
                "${summary.primaryResolutionTag} ${summary.primaryHdrTag}"
            !summary.primaryResolutionTag.isNullOrBlank() -> summary.primaryResolutionTag
            summary.linkedFileCount > 1 -> "${summary.linkedFileCount}版"
            else -> null
        }
    }

    fun formatVoteCount(votes: Long?): String? {
        if (votes == null || votes <= 0L) return null
        return when {
            votes >= 100_000 -> "${votes / 10_000}万"
            votes >= 10_000 -> "%.1f万".format(Locale.US, votes / 10_000.0)
            votes >= 1_000 -> "%.1fk".format(Locale.US, votes / 1_000.0)
            else -> votes.toString()
        }
    }

    fun formatScore(score: Double): String = "%.1f".format(Locale.US, score)

    fun formatSizeCompact(sizeBytes: Long): String {
        if (sizeBytes <= 0L) return ""
        val gb = sizeBytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) "%.1fGB".format(Locale.US, gb)
        else "%.0fMB".format(Locale.US, sizeBytes / (1024.0 * 1024.0))
    }

    fun summarySubtitle(summary: VideoWorkSummaryDto): String {
        val parts = mutableListOf<String>()
        summary.releaseYear?.takeIf { it > 1880 }?.let { parts.add(it.toString()) }
        parts.add(workTypeLabel(summary.workType))
        summary.genres.firstOrNull()?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        return parts.joinToString(" · ")
    }

    fun detailMetaLine(detail: VideoWorkDetailDto): String {
        val parts = mutableListOf<String>()
        detail.releaseYear?.takeIf { it > 1880 }?.let { parts.add(it.toString()) }
        detail.countries.firstOrNull()?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        parts.add(workTypeLabel(detail.workType))
        if (detail.genres.isNotEmpty()) parts.add(detail.genres.take(3).joinToString(" / "))
        detail.runtimeMinutes?.takeIf { it > 0 }?.let { parts.add("${it}分钟") }
        detail.episodeCount?.takeIf { it > 0 && detail.isEpisodic }?.let { parts.add("共${it}集") }
        return parts.joinToString(" · ")
    }

    fun resolveFullArtworkUrl(serverUrl: String, relativeOrAbsolute: String?): String? {
        if (relativeOrAbsolute.isNullOrBlank()) return null
        if (relativeOrAbsolute.startsWith("http://") || relativeOrAbsolute.startsWith("https://")) {
            return relativeOrAbsolute
        }
        val base = serverUrl.trimEnd('/')
        val path = relativeOrAbsolute.trimStart('/')
        return "$base/$path"
    }

    /**
     * 严格按 URI Origin（协议 + 小写主机 + 有效端口）校验图片请求是否与当前受信任服务端同源，
     * 防止前缀欺骗（如 `music.maifeipin.com.evil.com`）、协议降级、端口不同或 userinfo 伪装泄露 Bearer Token。
     */
    fun isSameTrustedOrigin(imageUrl: String?, serverUrl: String?): Boolean {
        if (imageUrl.isNullOrBlank() || serverUrl.isNullOrBlank()) return false
        return try {
            val target = java.net.URI(imageUrl.trim())
            val trusted = java.net.URI(serverUrl.trim())
            val targetScheme = target.scheme?.lowercase(Locale.US) ?: return false
            val trustedScheme = trusted.scheme?.lowercase(Locale.US) ?: return false
            if (targetScheme != "http" && targetScheme != "https") return false
            if (targetScheme != trustedScheme) return false
            if (!target.userInfo.isNullOrEmpty() || !trusted.userInfo.isNullOrEmpty()) return false
            val targetHost = target.host?.lowercase(Locale.US) ?: return false
            val trustedHost = trusted.host?.lowercase(Locale.US) ?: return false
            if (targetHost != trustedHost) return false
            effectivePort(targetScheme, target.port) == effectivePort(trustedScheme, trusted.port)
        } catch (_: Exception) {
            false
        }
    }

    private fun effectivePort(scheme: String, explicitPort: Int): Int =
        if (explicitPort > 0) explicitPort else if (scheme == "https") 443 else 80

    /** Pick the best initial version/episode link (prefer primary version, otherwise first). */
    fun pickPrimaryLink(links: List<VideoWorkFileLinkDto>): VideoWorkFileLinkDto? =
        links.firstOrNull { it.isPrimaryVersion } ?: links.firstOrNull()

    /** Ordered whole-work ratings (Douban -> IMDb -> TMDB). */
    fun orderedWholeWorkRatings(ratings: List<VideoWorkRatingDto>): List<VideoWorkRatingDto> {
        val order = mapOf("douban" to 0, "imdb" to 1, "tmdb" to 2)
        return ratings
            .filter { it.seasonNumber == null && it.episodeNumber == null && it.score > 0.0 }
            .sortedBy { order[it.provider.lowercase(Locale.US)] ?: 9 }
    }
}

/**
 * 剧集选季筛选芯片模型：完整覆盖「全部剧集 / 特别篇 (0) / 第 1..N 季 / 未分季 (null)」，
 * 杜绝混合分季作品（如《米奇妙妙屋》118 集未分季、《汪汪队》104 集未分季）出现选集不可见问题。
 */
sealed class VideoWorkSeasonFilter(val key: String, val label: String) {
    data object All : VideoWorkSeasonFilter("all", "全部剧集")
    data class Season(val number: Int) : VideoWorkSeasonFilter(
        key = "s_$number",
        label = if (number == 0) "特别篇" else "第 $number 季"
    )
    data object Unseasoned : VideoWorkSeasonFilter("unseasoned", "未分季")

    fun matches(link: VideoWorkFileLinkDto): Boolean = when (this) {
        All -> true
        is Season -> link.seasonNumber == number
        Unseasoned -> link.seasonNumber == null
    }
}

/** 轻量跨模块播放进度提示（隔离 :core:model 与 :core:database）。 */
data class WorkEpisodeWatchHint(
    val positionMs: Long,
    val isCompleted: Boolean,
    val watchedAtMs: Long
)

data class WorkResumePlan(
    val targetLink: VideoWorkFileLinkDto?,
    val initialSeasonFilter: VideoWorkSeasonFilter,
    val isNextUp: Boolean,
    val isInProgress: Boolean,
    val allCompleted: Boolean
)

object VideoWorkEpisodeSelectionHelper {
    /**
     * 生成完整分季筛选列表：仅当存在多种分季状态（如多季、含特别篇、或混有未分季文件）时返回「全部剧集 + 各季 + 未分季」。
     */
    fun buildSeasonFilters(links: List<VideoWorkFileLinkDto>): List<VideoWorkSeasonFilter> {
        if (links.isEmpty()) return emptyList()
        val distinctSeasons = links.mapNotNull { it.seasonNumber }.distinct().sorted()
        val hasUnseasoned = links.any { it.seasonNumber == null }
        val buckets = distinctSeasons.size + (if (hasUnseasoned) 1 else 0)
        if (buckets <= 1) {
            return when {
                distinctSeasons.size == 1 -> listOf(VideoWorkSeasonFilter.Season(distinctSeasons[0]))
                else -> emptyList()
            }
        }
        return buildList {
            add(VideoWorkSeasonFilter.All)
            for (sn in distinctSeasons) {
                add(VideoWorkSeasonFilter.Season(sn))
            }
            if (hasUnseasoned) {
                add(VideoWorkSeasonFilter.Unseasoned)
            }
        }
    }

    /**
     * 统一解析作品详情的续播目标与默认选中季（复用 NEXT_UP 语义）：
     * 1. 若存在「未看完且已观看 >0ms」的剧集，优先续播最近观看到的那一集；
     * 2. 否则若存在「已看完」的剧集，自动推进到紧随其后的下一集（NEXT_UP）；
     * 3. 若全部已看完，回到第 1 集并标记 allCompleted=true；
     * 4. 默认选中季自动对齐 targetLink 所在季（未分季则选「未分季」，杜绝跨季错位）。
     */
    fun resolveResumePlan(
        links: List<VideoWorkFileLinkDto>,
        watchByMediaId: Map<Int, WorkEpisodeWatchHint>,
        isEpisodic: Boolean
    ): WorkResumePlan {
        if (links.isEmpty()) {
            return WorkResumePlan(null, VideoWorkSeasonFilter.All, false, false, false)
        }
        val filters = buildSeasonFilters(links)

        fun seasonFilterFor(link: VideoWorkFileLinkDto?): VideoWorkSeasonFilter {
            if (!isEpisodic || filters.isEmpty() || link == null) return filters.firstOrNull() ?: VideoWorkSeasonFilter.All
            val targetFilter = link.seasonNumber?.let { VideoWorkSeasonFilter.Season(it) } ?: VideoWorkSeasonFilter.Unseasoned
            return if (filters.any { it.key == targetFilter.key }) targetFilter else VideoWorkSeasonFilter.All
        }

        if (!isEpisodic) {
            val inProgress = links
                .mapNotNull { l -> watchByMediaId[l.mediaFileId]?.takeIf { it.positionMs > 0L && !it.isCompleted }?.let { l to it } }
                .maxByOrNull { it.second.watchedAtMs }?.first
            val primary = inProgress ?: VideoWorkFormatter.pickPrimaryLink(links)
            val hint = primary?.let { watchByMediaId[it.mediaFileId] }
            return WorkResumePlan(
                targetLink = primary,
                initialSeasonFilter = VideoWorkSeasonFilter.All,
                isNextUp = false,
                isInProgress = hint != null && hint.positionMs > 0L && !hint.isCompleted,
                allCompleted = links.all { watchByMediaId[it.mediaFileId]?.isCompleted == true }
            )
        }

        val inProgress = links
            .mapNotNull { l -> watchByMediaId[l.mediaFileId]?.takeIf { it.positionMs > 0L && !it.isCompleted }?.let { l to it } }
            .maxByOrNull { it.second.watchedAtMs }?.first
        if (inProgress != null) {
            return WorkResumePlan(
                targetLink = inProgress,
                initialSeasonFilter = seasonFilterFor(inProgress),
                isNextUp = false,
                isInProgress = true,
                allCompleted = false
            )
        }

        val lastCompleted = links.withIndex()
            .mapNotNull { (idx, l) -> watchByMediaId[l.mediaFileId]?.takeIf { it.isCompleted }?.let { Triple(idx, l, it) } }
            .maxByOrNull { it.third.watchedAtMs }
        if (lastCompleted != null) {
            val nextAfter = links.drop(lastCompleted.first + 1)
                .firstOrNull { watchByMediaId[it.mediaFileId]?.isCompleted != true }
            val fallbackUnwatched = nextAfter ?: links.firstOrNull { watchByMediaId[it.mediaFileId]?.isCompleted != true }
            return if (fallbackUnwatched != null) {
                WorkResumePlan(
                    targetLink = fallbackUnwatched,
                    initialSeasonFilter = seasonFilterFor(fallbackUnwatched),
                    isNextUp = true,
                    isInProgress = false,
                    allCompleted = false
                )
            } else {
                val first = links.first()
                WorkResumePlan(
                    targetLink = first,
                    initialSeasonFilter = seasonFilterFor(first),
                    isNextUp = false,
                    isInProgress = false,
                    allCompleted = true
                )
            }
        }

        val first = VideoWorkFormatter.pickPrimaryLink(links) ?: links.first()
        return WorkResumePlan(
            targetLink = first,
            initialSeasonFilter = seasonFilterFor(first),
            isNextUp = false,
            isInProgress = false,
            allCompleted = false
        )
    }
}
