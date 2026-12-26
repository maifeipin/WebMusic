package com.maifeipin.webmusic.ui.video.player

import kotlin.math.abs

/**
 * 跨内核、跨集音轨与字幕语义偏好匹配器（纯 Kotlin 可测）：
 * - 绝不跨内核复用另一播放器的原始 Track ID；
 * - 规范化 ISO-639-1 / ISO-639-2 / BCP-47 / 常见中英文描述；
 * - 显式保留「关闭字幕」偏好，避免切核或切下一集后被强行重新打开字幕。
 */
object VideoTrackPreferenceMatcher {

    fun normalizeLanguageCode(raw: String?): String? {
        val cleaned = raw?.trim()?.lowercase()?.replace('_', '-')?.takeIf { it.isNotEmpty() } ?: return null
        if (cleaned == "und" || cleaned == "unknown" || cleaned == "none" || cleaned == "null") return null
        val primary = cleaned.substringBefore('-')
        return when (primary) {
            "zh", "zho", "chi", "cmn", "yue", "chs", "cht", "chinese", "中文", "国语", "粤语", "简体", "繁体" -> "zh"
            "en", "eng", "english", "英语", "英文" -> "en"
            "ja", "jpn", "japanese", "日语", "日文" -> "ja"
            "ko", "kor", "korean", "韩语", "韩文" -> "ko"
            "fr", "fra", "fre", "french", "法语" -> "fr"
            "de", "deu", "ger", "german", "德语" -> "de"
            "es", "spa", "spanish", "西班牙语" -> "es"
            "ru", "rus", "russian", "俄语" -> "ru"
            else -> {
                when {
                    cleaned.contains("chinese") || cleaned.contains("中文") || cleaned.contains("国语") ||
                        cleaned.contains("粤语") || cleaned.contains("简体") || cleaned.contains("繁体") ||
                        cleaned.contains("chs") || cleaned.contains("cht") -> "zh"
                    cleaned.contains("english") || cleaned.contains("英语") || cleaned.contains("英文") -> "en"
                    cleaned.contains("japanese") || cleaned.contains("日语") -> "ja"
                    cleaned.contains("korean") || cleaned.contains("韩语") -> "ko"
                    else -> primary
                }
            }
        }
    }

    fun languageDisplayName(normalizedLang: String?): String? = when (normalizedLang) {
        "zh" -> "中文"
        "en" -> "英语"
        "ja" -> "日语"
        "ko" -> "韩语"
        "fr" -> "法语"
        "de" -> "德语"
        "es" -> "西班牙语"
        "ru" -> "俄语"
        null -> null
        else -> normalizedLang.uppercase()
    }

    fun formatChannelBadge(channelCount: Int): String? = when {
        channelCount >= 8 -> "7.1 声道"
        channelCount == 6 -> "5.1 声道"
        channelCount == 2 -> "立体声"
        channelCount == 1 -> "单声道"
        channelCount > 0 -> "${channelCount} 声道"
        else -> null
    }

    fun buildAudioLabel(
        rawLabel: String?,
        rawLanguage: String?,
        channelCount: Int,
        mimeType: String?,
        fallbackIndex: Int
    ): String {
        val norm = normalizeLanguageCode(rawLanguage) ?: normalizeLanguageCode(rawLabel)
        val langName = languageDisplayName(norm)
        val trimmedLabel = rawLabel?.trim()?.takeIf { it.isNotEmpty() && !it.equals("und", ignoreCase = true) }
        val baseName = when {
            trimmedLabel != null && langName != null && !trimmedLabel.contains(langName, ignoreCase = true) ->
                "$langName · $trimmedLabel"
            trimmedLabel != null -> trimmedLabel
            langName != null -> langName
            else -> "音轨 ${fallbackIndex + 1}"
        }
        val ch = formatChannelBadge(channelCount)
        val codec = shortCodecTag(mimeType)
        return listOfNotNull(baseName, ch, codec).distinct().joinToString(" · ")
    }

    fun buildSubtitleLabel(
        rawLabel: String?,
        rawLanguage: String?,
        mimeType: String?,
        fallbackIndex: Int
    ): String {
        val norm = normalizeLanguageCode(rawLanguage) ?: normalizeLanguageCode(rawLabel)
        val langName = languageDisplayName(norm)
        val trimmedLabel = rawLabel?.trim()?.takeIf { it.isNotEmpty() && !it.equals("und", ignoreCase = true) }
        val baseName = when {
            trimmedLabel != null && langName != null && !trimmedLabel.contains(langName, ignoreCase = true) ->
                "$langName · $trimmedLabel"
            trimmedLabel != null -> trimmedLabel
            langName != null -> langName
            else -> "字幕 ${fallbackIndex + 1}"
        }
        val codec = shortCodecTag(mimeType)
        return listOfNotNull(baseName, codec).distinct().joinToString(" · ")
    }

    private fun shortCodecTag(mimeType: String?): String? {
        val m = mimeType?.lowercase().orEmpty()
        return when {
            m.contains("eac3") || m.contains("ec-3") -> "E-AC3"
            m.contains("ac3") -> "AC3"
            m.contains("dts") -> "DTS"
            m.contains("truehd") -> "TrueHD"
            m.contains("flac") -> "FLAC"
            m.contains("mp4a") || m.contains("aac") -> "AAC"
            m.contains("mpeg") -> "MP3"
            m.contains("opus") -> "Opus"
            m.contains("ssa") || m.contains("ass") -> "ASS"
            m.contains("subrip") || m.contains("srt") -> "SRT"
            m.contains("pgs") -> "PGS"
            m.contains("vtt") -> "VTT"
            else -> null
        }
    }

    /**
     * 按语义偏好匹配目标音轨（语言优先，其次最接近声道数）；无偏好时返回 null 交由播放器默认。
     */
    fun matchBestAudioTrack(
        tracks: List<VideoTrackOption>,
        prefs: VideoTrackPreferences
    ): VideoTrackOption? {
        if (tracks.isEmpty()) return null
        val prefLang = normalizeLanguageCode(prefs.preferredAudioLanguage)
        val prefChannels = prefs.preferredAudioChannels
        if (prefLang == null && prefChannels <= 0) return null

        val langCandidates = if (prefLang != null) {
            tracks.filter {
                val trackLang = normalizeLanguageCode(it.language) ?: normalizeLanguageCode(it.label)
                trackLang == prefLang
            }
        } else {
            emptyList()
        }
        val pool = langCandidates.ifEmpty {
            if (prefLang != null && prefChannels <= 0) return null
            tracks
        }
        if (prefChannels > 0) {
            return pool.minByOrNull { option ->
                if (option.channelCount > 0) abs(option.channelCount - prefChannels) else Int.MAX_VALUE / 2
            }
        }
        return pool.firstOrNull()
    }

    /**
     * 按语义偏好匹配目标字幕轨道：
     * - 若用户显式关闭了字幕（[VideoTrackPreferences.subtitlesExplicitlyDisabled] == true），恒返回 null；
     * - 否则按规范化语言匹配，无匹配或无偏好时返回 null。
     */
    fun matchBestSubtitleTrack(
        tracks: List<VideoTrackOption>,
        prefs: VideoTrackPreferences
    ): VideoTrackOption? {
        if (prefs.subtitlesExplicitlyDisabled) return null
        val prefLang = normalizeLanguageCode(prefs.preferredSubtitleLanguage) ?: return null
        if (tracks.isEmpty()) return null
        return tracks.firstOrNull {
            val trackLang = normalizeLanguageCode(it.language) ?: normalizeLanguageCode(it.label)
            trackLang == prefLang
        }
    }

    /**
     * 用户选择某音轨后，更新语义偏好快照。
     */
    fun updateAudioPreference(
        current: VideoTrackPreferences,
        selected: VideoTrackOption
    ): VideoTrackPreferences = current.copy(
        preferredAudioLanguage = normalizeLanguageCode(selected.language)
            ?: normalizeLanguageCode(selected.label)
            ?: current.preferredAudioLanguage,
        preferredAudioChannels = selected.channelCount.takeIf { it > 0 } ?: current.preferredAudioChannels
    )

    /**
     * 用户选择某字幕轨或关闭字幕后，更新语义偏好快照。
     */
    fun updateSubtitlePreference(
        current: VideoTrackPreferences,
        selected: VideoTrackOption?
    ): VideoTrackPreferences = if (selected == null) {
        current.copy(
            subtitlesExplicitlyDisabled = true
        )
    } else {
        current.copy(
            preferredSubtitleLanguage = normalizeLanguageCode(selected.language)
                ?: normalizeLanguageCode(selected.label)
                ?: current.preferredSubtitleLanguage,
            subtitlesExplicitlyDisabled = false
        )
    }
}
