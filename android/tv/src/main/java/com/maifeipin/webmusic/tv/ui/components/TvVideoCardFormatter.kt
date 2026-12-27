package com.maifeipin.webmusic.tv.ui.components

import com.maifeipin.webmusic.core.network.MediaFileDto
import com.maifeipin.webmusic.core.network.VideoWorkFormatter
import com.maifeipin.webmusic.core.network.WebMusicNetwork
import com.maifeipin.webmusic.core.player.VideoEpisodeSorter
import com.maifeipin.webmusic.core.player.VideoWatchRecord
import com.maifeipin.webmusic.ui.directory.DirectoryRef
import kotlin.math.abs

/**
 * TV 视频卡片标准化展示模型：
 * - 统一主标题与副标题去重（忽略纯季目录如「第一季」与同义压制目录名，避免重复显示超长文件名）；
 * - 优先提取剧名、季号（S01 / 第一季）、集号（E05 / 第05集），便于客厅长辈和儿童远距识别；
 * - 预留真实缩略图接口（thumbnailUrl），供阶段 3.3 FFmpeg 视频抽帧缩略图零改造接入；
 * - 在尚无缩略图时按剧集名稳定分配色板索引与视觉徽记（优先取剧名双字，不取「第一」或纯数字前缀）。
 */
data class TvVideoCardDisplay(
    val primaryTitle: String,
    val secondarySubtitle: String,
    val episodeBadge: String?,
    val formatBadge: String?,
    val durationLabel: String?,
    val thumbnailUrl: String?,
    val monogram: String,
    val paletteIndex: Int
)

object TvVideoCardFormatter {

    private val VIDEO_EXT_REGEX = Regex("\\.(mp4|mkv|avi|flv|ts|rmvb|wmv|mov|webm|m4v|mpg|mpeg)$", RegexOption.IGNORE_CASE)
    private val SXX_EXX_REGEX = Regex("(?i)\\bS(\\d{1,2})\\s*[._-]?\\s*E(?:P)?(\\d{1,4})\\b")
    private val EP_ONLY_REGEX = Regex("(?i)(?:^|[\\s._\\-\\[（(])E(?:P)?(\\d{1,4})(?:$|[\\s._\\-\\]）)])")
    private val CN_SEASON_REGEX = Regex("第([0-9一二三四五六七八九十百零两]{1,4})季")
    private val CN_EPISODE_REGEX = Regex("第([0-9一二三四五六七八九十百零两]{1,4})[集话話期回]")
    private val PURE_SEASON_DIR_REGEX = Regex(
        "^(?:第[0-9一二三四五六七八九十百零两]{1,4}季|S\\d{1,2}|Season\\s*\\d{1,2})$",
        RegexOption.IGNORE_CASE
    )
    private val LEADING_INDEX_NOISE_REGEX = Regex("^(?:\\d{1,4}\\s*[集话期、._\\-\\s]+|!\\s*HR[^:：]*[:：]?\\s*)")
    private val BRACKET_NUM_REGEX = Regex("(?:\\[|【|\\(|（)(\\d{1,3})(?:\\]|】|\\)|）)")
    private val RELEASE_NOISE_REGEX = Regex(
        "(?i)(?:\\b(?:1080p|2160p|4k|720p|480p|x264|x265|h264|h265|hevc|avc|aac|ac3|dts|web-?dl|bluray|bdrip|dvdrip|hdrip|remux|10bit|8bit|mp3|flac)\\b)"
    )
    private val MULTI_SPACE_REGEX = Regex("[\\s._]+")

    fun formatMedia(
        song: MediaFileDto,
        serverUrl: String,
        directoryHint: String? = null
    ): TvVideoCardDisplay {
        val rawTitle = song.title?.takeIf { it.isNotBlank() }
            ?: DirectoryRef.leafNameOf(song.filePath, fallback = "视频 #${song.id}")
        val dirLeaf = directoryHint?.takeIf { it.isNotBlank() }
            ?: song.parentPath?.takeIf { it.isNotBlank() }?.let { DirectoryRef.leafNameOf(it, "") }
            ?: VideoEpisodeSorter.parentDirectoryOf(song.filePath)?.let { DirectoryRef.leafNameOf(it, "") }
        val durationMs = song.resolvedDurationMs()
        val formatBadge = buildList {
            song.resolutionBadge()?.let { add(it) }
            song.extensionLower().takeIf { it.isNotEmpty() }?.uppercase()?.let { add(it) }
        }.take(2).joinToString(" · ").ifEmpty { null }
        val thumbUrl = WebMusicNetwork.buildCoverUrl(serverUrl, song.coverArt)

        return buildDisplay(
            rawTitle = rawTitle,
            dirLeaf = dirLeaf,
            durationMs = durationMs,
            formatBadge = formatBadge,
            thumbnailUrl = thumbUrl
        )
    }

    fun formatWatchRecord(
        record: VideoWatchRecord,
        nextUpSong: MediaFileDto?,
        serverUrl: String,
        preferredArtworkPath: String? = null
    ): TvVideoCardDisplay {
        val effectiveTitle = nextUpSong?.title?.takeIf { it.isNotBlank() } ?: record.title
        val effectivePath = nextUpSong?.filePath ?: record.filePath
        val effectiveParent = nextUpSong?.parentPath ?: record.contextPath ?: record.parentPath
        val dirLeaf = record.contextDisplayName?.takeIf { it.isNotBlank() }
            ?: effectiveParent?.takeIf { it.isNotBlank() }?.let { DirectoryRef.leafNameOf(it, "") }
            ?: VideoEpisodeSorter.parentDirectoryOf(effectivePath)?.let { DirectoryRef.leafNameOf(it, "") }
        val durationMs = nextUpSong?.resolvedDurationMs()?.takeIf { it > 0L } ?: record.durationMs
        val formatBadge = nextUpSong?.extensionLower()?.takeIf { it.isNotEmpty() }?.uppercase()
            ?: effectivePath?.substringAfterLast('.', "")?.lowercase()?.takeIf { it.length in 2..5 }?.uppercase()
        val thumbUrl = VideoWorkFormatter.resolveFullArtworkUrl(serverUrl, preferredArtworkPath)
            ?: WebMusicNetwork.buildCoverUrl(serverUrl, nextUpSong?.coverArt ?: record.coverArt)

        return buildDisplay(
            rawTitle = effectiveTitle,
            dirLeaf = dirLeaf,
            durationMs = durationMs,
            formatBadge = formatBadge,
            thumbnailUrl = thumbUrl
        )
    }

    internal fun buildDisplay(
        rawTitle: String,
        dirLeaf: String?,
        durationMs: Long,
        formatBadge: String?,
        thumbnailUrl: String?
    ): TvVideoCardDisplay {
        val stripped = stripExtension(rawTitle)
        val cleanDir = dirLeaf?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals("目录", ignoreCase = true) && !it.equals("sharedata", ignoreCase = true) && !it.equals("media", ignoreCase = true)
        }
        val isPureSeasonDir = cleanDir != null && PURE_SEASON_DIR_REGEX.matches(cleanDir)
        val cleanedDirReadable = cleanDir?.let { cleanupReadableTitle(stripExtension(it)) }

        val parsed = parseSeasonEpisode(stripped, cleanDir)
        val episodeBadge = formatEpisodeBadge(parsed.season, parsed.episode)

        // 主标题：优先整洁可读，去除扩展名与多余连接符
        val displayTitle = cleanupReadableTitle(stripped).ifEmpty { stripped.ifEmpty { "未命名视频" } }

        val durationLabel = if (durationMs > 0L) formatDurationCompact(durationMs) else null

        // 副标题严格去重：
        // 1. 纯季名目录（如「第一季」/ S01）已归入 episodeBadge，不再重复追加；
        // 2. 目录名或其去噪后名称与主标题重叠（如 Moon.2009.1080p.BluRay.DTS.x264-WiKi vs Moon 2009 -WiKi），不再重复拼接。
        val subtitleParts = mutableListOf<String>()
        if (episodeBadge != null && !containsTokenLoose(displayTitle, episodeBadge)) {
            subtitleParts.add(episodeBadge)
        }
        val dirDuplicatesBadge = isPureSeasonDir && episodeBadge != null && containsTokenLoose(episodeBadge, cleanDir!!)
        val dirDuplicatesTitle = cleanDir != null && (
            containsTokenLoose(displayTitle, cleanDir) ||
                containsTokenLoose(cleanDir, displayTitle) ||
                (cleanedDirReadable != null && (
                    containsTokenLoose(displayTitle, cleanedDirReadable) ||
                        containsTokenLoose(cleanedDirReadable, displayTitle)
                    ))
            )
        if (cleanDir != null && !dirDuplicatesBadge && !dirDuplicatesTitle) {
            subtitleParts.add(cleanDir)
        }
        if (durationLabel != null) {
            subtitleParts.add(durationLabel)
        }
        if (subtitleParts.isEmpty() && !formatBadge.isNullOrBlank()) {
            subtitleParts.add(formatBadge)
        }
        val secondarySubtitle = subtitleParts.distinctBy { it.lowercase() }.joinToString(" · ")
            .ifEmpty { "视频" }

        val meaningfulSeriesLabel = when {
            cleanDir != null && !isPureSeasonDir && !dirDuplicatesTitle -> cleanDir
            else -> displayTitle
        }
        val seedSource = meaningfulSeriesLabel.lowercase()
        val paletteIndex = abs(seedSource.hashCode()) % 6
        val monogram = extractMonogram(meaningfulSeriesLabel, episodeBadge)

        return TvVideoCardDisplay(
            primaryTitle = displayTitle,
            secondarySubtitle = secondarySubtitle,
            episodeBadge = episodeBadge,
            formatBadge = formatBadge,
            durationLabel = durationLabel,
            thumbnailUrl = thumbnailUrl,
            monogram = monogram,
            paletteIndex = paletteIndex
        )
    }

    private data class SeasonEpisode(val season: String?, val episode: String?)

    private fun parseSeasonEpisode(title: String, dirLeaf: String?): SeasonEpisode {
        SXX_EXX_REGEX.find(title)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()?.let { "S%02d".format(it) } ?: "S${m.groupValues[1]}"
            val e = m.groupValues[2].toIntOrNull()?.let { "E%02d".format(it) } ?: "E${m.groupValues[2]}"
            return SeasonEpisode(s, e)
        }

        val seasonFromTitle = CN_SEASON_REGEX.find(title)?.groupValues?.get(1)?.let { "第${it}季" }
            ?: dirLeaf?.let { CN_SEASON_REGEX.find(it)?.groupValues?.get(1)?.let { s -> "第${s}季" } }
            ?: dirLeaf?.let { Regex("(?i)\\bS(\\d{1,2})\\b").find(it)?.groupValues?.get(1)?.toIntOrNull()?.let { n -> "S%02d".format(n) } }

        val epFromCn = CN_EPISODE_REGEX.find(title)?.groupValues?.get(1)?.let { "第${it}集" }
        if (epFromCn != null) return SeasonEpisode(seasonFromTitle, epFromCn)

        val epFromTag = EP_ONLY_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()?.let { "E%02d".format(it) }
        if (epFromTag != null) return SeasonEpisode(seasonFromTitle, epFromTag)

        val epFromBracket = BRACKET_NUM_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()?.let { "第%02d集".format(it) }
        if (epFromBracket != null) return SeasonEpisode(seasonFromTitle, epFromBracket)

        return SeasonEpisode(seasonFromTitle, null)
    }

    private fun formatEpisodeBadge(season: String?, episode: String?): String? {
        return when {
            season != null && episode != null -> "$season · $episode"
            episode != null -> episode
            season != null -> season
            else -> null
        }
    }

    private fun stripExtension(raw: String): String =
        VIDEO_EXT_REGEX.replace(raw.trim(), "").trim()

    private fun cleanupReadableTitle(stripped: String): String {
        val noNoise = RELEASE_NOISE_REGEX.replace(stripped, " ")
        val collapsed = MULTI_SPACE_REGEX.replace(noNoise, " ").trim(' ', '-', '_', '.', '·')
        return if (collapsed.length >= 2) collapsed else stripped
    }

    private fun containsTokenLoose(haystack: String, needle: String): Boolean {
        val h = haystack.lowercase().replace(Regex("[\\s._\\-·]"), "")
        val n = needle.lowercase().replace(Regex("[\\s._\\-·]"), "")
        if (n.isEmpty()) return true
        return h.contains(n)
    }

    private fun extractMonogram(label: String, episodeBadge: String?): String {
        val withoutPrefix = LEADING_INDEX_NOISE_REGEX.replace(label.trim(), "")
        val cleaned = withoutPrefix.replace(Regex("[\\s\\-_\\[\\]()（）【】.·、:：!]"), "")
        val candidate = if (cleaned.length >= 2) cleaned else label.replace(Regex("[\\s\\-_\\[\\]()（）【】.·]"), "")
        if (candidate.isNotEmpty()) {
            return candidate.take(2).uppercase()
        }
        return episodeBadge?.take(4) ?: "TV"
    }

    fun formatDurationCompact(durationMs: Long): String {
        if (durationMs <= 0L) return "00:00"
        val totalSec = durationMs / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
