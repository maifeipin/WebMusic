package com.maifeipin.webmusic.core.player

import com.maifeipin.webmusic.core.network.MediaFileDto

/**
 * 同目录视频自动选集与自然序列号解析工具：
 * 1. 按父目录自动聚合同一剧集/合集下的视频；
 * 2. 精准识别明确剧集/课程标记（S01E02 / S03_01 / 3x04 / E01 / EP02 / 第01集 / 第一集 / 课时01 / Unit 7 / Part 2 / 纯开头序号），
 *    避免提取文件名中间/末尾的宽泛裸数字（防止将 1280高清 或副本后缀 (1) 误判为集号）；
 * 3. 同前缀带数字序号（如 超级飞侠第十季01 / 冰河世纪1）与无集号 MV 统一走增强自然排序（Natural Sort + 上/中/下分卷序）。
 */
object VideoEpisodeSorter {

    data class EpisodeSortKey(
        val hasExplicitOrder: Boolean,
        val season: Int,
        val episode: Int,
        val badge: String?,
        val normalizedName: String
    )

    private val seasonEpisodeRegex = Regex(
        pattern = """(?i)(?:^|[^A-Za-z0-9])S(\d{1,2})\s*[.\-_ ]?\s*E(\d{1,4})(?!\d)"""
    )

    private val seasonUnderscoreEpisodeRegex = Regex(
        pattern = """(?i)(?:^|[^A-Za-z0-9])S(\d{1,2})[_\-](\d{1,4})(?=$|[^A-Za-z0-9])"""
    )

    private val xFormatRegex = Regex(
        pattern = """(?i)(?:^|[^A-Za-z0-9])(\d{1,2})x(\d{1,4})(?=$|[^A-Za-z0-9])"""
    )

    private val chineseSeasonRegex = Regex(
        pattern = """第\s*(\d{1,2}|[一二三四五六七八九十两兩零〇]{1,3})\s*季"""
    )

    private val chineseEpisodeDigitsRegex = Regex(
        pattern = """第\s*(\d{1,4})\s*[集话話期回部讲幕节節课課章篇]"""
    )

    private val chineseEpisodeHanRegex = Regex(
        pattern = """第\s*([一二三四五六七八九十百两兩零〇]{1,6})\s*[集话話期回部讲幕节節课課章篇]"""
    )

    private val episodeTagRegex = Regex(
        pattern = """(?i)(?:^|[^A-Za-z0-9])(?:EP?|课时|課時)\s*(\d{1,4})(?=$|[^A-Za-z0-9])"""
    )

    private val unitOrPartTagRegex = Regex(
        pattern = """(?i)(?:^|[^A-Za-z0-9])(?:Unit|Lesson|Lecture|Chapter|Part|Pt|CD|Disc|Vol)\.?\s*(\d{1,3})(?=$|[^A-Za-z0-9])"""
    )

    private val leadingIndexRegex = Regex(
        pattern = """^\s*[\[【(（]?\s*(\d{1,3})(?=$|[^0-9A-Za-z])"""
    )

    private val ignoredLeadingNumbers = setOf(360, 480, 540, 576, 720)

    private val chineseOrdinalUnits = setOf(
        '季', '部', '集', '话', '話', '期', '回', '卷', '篇', '章', '节', '節', '课', '課', '讲', '講', '辑', '輯', '册', '冊'
    )

    private fun isChineseNumeralChar(ch: Char): Boolean = ch in setOf(
        '零', '〇', '一', '二', '两', '兩', '三', '四', '五', '六', '七', '八', '九', '十', '百'
    )

    private data class ChineseOrdinalToken(val number: Long, val unit: Char, val nextIndex: Int)

    private fun tryReadChineseOrdinalToken(s: String, index: Int): ChineseOrdinalToken? {
        val len = s.length
        if (index >= len) return null
        var pos = index
        var hasDiPrefix = false
        if (s[pos] == '第') {
            hasDiPrefix = true
            pos++
            while (pos < len && s[pos].isWhitespace()) pos++
        }
        if (pos >= len) return null

        if (hasDiPrefix && s[pos].isDigit()) {
            var value = 0L
            while (pos < len && s[pos].isDigit()) {
                if (value < 1_000_000_000_000L) value = value * 10 + (s[pos] - '0')
                pos++
            }
            var afterDigits = pos
            while (afterDigits < len && s[afterDigits].isWhitespace()) afterDigits++
            if (afterDigits < len && s[afterDigits] in chineseOrdinalUnits) {
                return ChineseOrdinalToken(value, s[afterDigits], afterDigits + 1)
            }
            return null
        }

        if (isChineseNumeralChar(s[pos])) {
            val start = pos
            while (pos < len && isChineseNumeralChar(s[pos]) && pos - start < 8) pos++
            val numStr = s.substring(start, pos)
            var afterNum = pos
            while (afterNum < len && s[afterNum].isWhitespace()) afterNum++
            if (afterNum < len && s[afterNum] in chineseOrdinalUnits) {
                val parsed = parseChineseNumber(numStr) ?: return null
                return ChineseOrdinalToken(parsed.toLong(), s[afterNum], afterNum + 1)
            }
        }
        return null
    }

    /**
     * 提取统一斜杠规范化后的父目录路径；若无目录层级则返回 null。
     */
    fun parentDirectoryOf(filePath: String?): String? {
        if (filePath.isNullOrBlank()) return null
        val normalized = filePath.trim().replace('\\', '/').trimEnd('/')
        val idx = normalized.lastIndexOf('/')
        if (idx <= 0) return null
        return normalized.substring(0, idx)
    }

    /**
     * 提取去掉目录与扩展名后的文件名。
     */
    fun baseNameOf(filePath: String?, fallbackTitle: String?): String {
        val raw = filePath?.trim()?.replace('\\', '/')?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
            ?: fallbackTitle.orEmpty().trim()
        val dot = raw.lastIndexOf('.')
        return if (dot > 0 && raw.length - dot <= 6) raw.substring(0, dot) else raw
    }

    /**
     * 解析中文数字（支持 零/一..九/十/百，如 "一"->1, "十二"->12, "二十"->20, "一百零八"->108）。
     */
    fun parseChineseNumber(raw: String): Int? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        s.toIntOrNull()?.let { return it }

        fun digitOf(c: Char): Int = when (c) {
            '零', '〇' -> 0
            '一' -> 1
            '二', '两', '兩' -> 2
            '三' -> 3
            '四' -> 4
            '五' -> 5
            '六' -> 6
            '七' -> 7
            '八' -> 8
            '九' -> 9
            else -> -1
        }

        var total = 0
        var current = 0
        var hasAny = false
        for (ch in s) {
            when (ch) {
                '百' -> {
                    val base = if (current == 0) 1 else current
                    total += base * 100
                    current = 0
                    hasAny = true
                }
                '十' -> {
                    val base = if (current == 0) 1 else current
                    total += base * 10
                    current = 0
                    hasAny = true
                }
                else -> {
                    val d = digitOf(ch)
                    if (d < 0) return null
                    current = current * 10 + d
                    hasAny = true
                }
            }
        }
        total += current
        return if (hasAny && total > 0) total else null
    }

    /**
     * 从文件名或标题中解析排序键与短标签（如 S01E02 / E01 / #01）。
     */
    fun extractEpisodeKey(filePath: String?, title: String?): EpisodeSortKey {
        val name = baseNameOf(filePath, title)

        seasonEpisodeRegex.find(name)?.let { m ->
            val s = m.groupValues[1].toIntOrNull() ?: 0
            val e = m.groupValues[2].toIntOrNull() ?: 0
            return EpisodeSortKey(true, s, e, "S%02dE%02d".format(s, e), name)
        }

        seasonUnderscoreEpisodeRegex.find(name)?.let { m ->
            val s = m.groupValues[1].toIntOrNull() ?: 0
            val e = m.groupValues[2].toIntOrNull() ?: 0
            return EpisodeSortKey(true, s, e, "S%02dE%02d".format(s, e), name)
        }

        xFormatRegex.find(name)?.let { m ->
            val s = m.groupValues[1].toIntOrNull() ?: 0
            val e = m.groupValues[2].toIntOrNull() ?: 0
            // 排除常见画幅比（16x9 / 4x3）误判
            if (!((s == 16 && e == 9) || (s == 4 && e == 3))) {
                return EpisodeSortKey(true, s, e, "S%02dE%02d".format(s, e), name)
            }
        }

        val detectedSeason = chineseSeasonRegex.find(name)?.let { m ->
            parseChineseNumber(m.groupValues[1]) ?: 0
        } ?: 0

        chineseEpisodeDigitsRegex.find(name)?.let { m ->
            val e = m.groupValues[1].toIntOrNull() ?: 0
            val badge = if (detectedSeason > 0) "S%02dE%02d".format(detectedSeason, e) else "E%02d".format(e)
            return EpisodeSortKey(true, detectedSeason, e, badge, name)
        }

        chineseEpisodeHanRegex.find(name)?.let { m ->
            val e = parseChineseNumber(m.groupValues[1])
            if (e != null) {
                val badge = if (detectedSeason > 0) "S%02dE%02d".format(detectedSeason, e) else "E%02d".format(e)
                return EpisodeSortKey(true, detectedSeason, e, badge, name)
            }
        }

        episodeTagRegex.find(name)?.let { m ->
            val e = m.groupValues[1].toIntOrNull() ?: 0
            val badge = if (detectedSeason > 0) "S%02dE%02d".format(detectedSeason, e) else "E%02d".format(e)
            return EpisodeSortKey(true, detectedSeason, e, badge, name)
        }

        unitOrPartTagRegex.find(name)?.let { m ->
            val e = m.groupValues[1].toIntOrNull() ?: 0
            return EpisodeSortKey(true, detectedSeason, e, "P%02d".format(e), name)
        }

        leadingIndexRegex.find(name)?.let { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null && e !in ignoredLeadingNumbers) {
                val badge = if (detectedSeason > 0) "S%02dE%02d".format(detectedSeason, e) else "#%02d".format(e)
                return EpisodeSortKey(true, detectedSeason, e, badge, name)
            }
        }

        return EpisodeSortKey(false, Int.MAX_VALUE, Int.MAX_VALUE, null, name)
    }

    /**
     * 比较两部视频的剧集顺序。
     */
    fun compareEpisodes(a: MediaFileDto, b: MediaFileDto): Int {
        val ka = extractEpisodeKey(a.filePath, a.title)
        val kb = extractEpisodeKey(b.filePath, b.title)

        if (ka.hasExplicitOrder != kb.hasExplicitOrder) {
            return if (ka.hasExplicitOrder) -1 else 1
        }
        if (ka.hasExplicitOrder && kb.hasExplicitOrder) {
            if (ka.season != kb.season) return ka.season.compareTo(kb.season)
            if (ka.episode != kb.episode) return ka.episode.compareTo(kb.episode)
        }
        val nat = compareNatural(ka.normalizedName, kb.normalizedName)
        if (nat != 0) return nat
        return a.id.compareTo(b.id)
    }

    private fun chinesePartRank(ch: Char): Int = when (ch) {
        '上' -> 1
        '中' -> 2
        '下' -> 3
        else -> 0
    }

    /**
     * 比较两部视频的目录路径顺序（按路径段逐级做增强自然排序，支持中文季号如 第一季 < 第二季 < 第十季）。
     */
    fun compareDirectoryPaths(pathA: String?, pathB: String?): Int {
        val normA = pathA.orEmpty().trim().replace('\\', '/').trim('/')
        val normB = pathB.orEmpty().trim().replace('\\', '/').trim('/')
        if (normA.equals(normB, ignoreCase = true)) return 0
        val partsA = if (normA.isEmpty()) emptyList() else normA.split('/')
        val partsB = if (normB.isEmpty()) emptyList() else normB.split('/')
        val minLen = minOf(partsA.size, partsB.size)
        for (idx in 0 until minLen) {
            val cmp = compareNatural(partsA[idx], partsB[idx])
            if (cmp != 0) return cmp
        }
        return partsA.size.compareTo(partsB.size)
    }

    /**
     * 递归子树排序：先按父目录自然序（确保 第一季 全部排在 第二季 之前），再按集号自然序，最后按 ID 兜底。
     */
    fun comparePathThenEpisodes(a: MediaFileDto, b: MediaFileDto): Int {
        val dirA = a.parentPath ?: parentDirectoryOf(a.filePath)
        val dirB = b.parentPath ?: parentDirectoryOf(b.filePath)
        val dirCmp = compareDirectoryPaths(dirA, dirB)
        if (dirCmp != 0) return dirCmp
        return compareEpisodes(a, b)
    }

    /**
     * 增强自然排序：
     * 1. 中文序数标记按数值比较（如 第一季 < 第二季 < 第三季 < 第十季 < 第十二季，兼容 第2季 vs 第十季）；
     * 2. 数字段按数值比较（确保 2 < 10）；
     * 3. 同位置遇到中文分卷字「上 / 中 / 下」时按 1 / 2 / 3 排序（修复 UTF-16 中 '中' 排在 '下' 之后的问题）；
     * 4. 其余字符忽略大小写比较。
     */
    fun compareNatural(a: String, b: String): Int {
        var i = 0
        var j = 0
        val lenA = a.length
        val lenB = b.length
        while (i < lenA && j < lenB) {
            val ordA = tryReadChineseOrdinalToken(a, i)
            val ordB = tryReadChineseOrdinalToken(b, j)
            if (ordA != null && ordB != null) {
                if (ordA.unit != ordB.unit) {
                    val unitCmp = ordA.unit.compareTo(ordB.unit)
                    if (unitCmp != 0) return unitCmp
                }
                if (ordA.number != ordB.number) {
                    return ordA.number.compareTo(ordB.number)
                }
                i = ordA.nextIndex
                j = ordB.nextIndex
                continue
            }

            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var numA = 0L
                val startA = i
                while (i < lenA && a[i].isDigit()) {
                    numA = if (numA < 1_000_000_000_000L) numA * 10 + (a[i] - '0') else numA
                    i++
                }
                var numB = 0L
                val startB = j
                while (j < lenB && b[j].isDigit()) {
                    numB = if (numB < 1_000_000_000_000L) numB * 10 + (b[j] - '0') else numB
                    j++
                }
                if (numA != numB) return numA.compareTo(numB)
                val digitLenCmp = (i - startA).compareTo(j - startB)
                if (digitLenCmp != 0) return digitLenCmp
            } else {
                val rankA = chinesePartRank(ca)
                val rankB = chinesePartRank(cb)
                if (rankA > 0 && rankB > 0 && rankA != rankB) {
                    return rankA.compareTo(rankB)
                }
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                i++
                j++
            }
        }
        return (lenA - i).compareTo(lenB - j)
    }

    /**
     * 根据当前视频，从候选列表中筛选同一目录（无目录时退回同专辑）的所有视频，
     * 去重并按剧集自然顺序排列。
     */
    fun buildSameDirectoryPlaylist(
        current: MediaFileDto,
        candidates: List<MediaFileDto>
    ): List<MediaFileDto> {
        val targetDir = parentDirectoryOf(current.filePath)
        val targetAlbum = current.album?.trim()?.takeIf { it.isNotEmpty() }

        val merged = LinkedHashMap<Int, MediaFileDto>()
        merged[current.id] = current

        for (item in candidates) {
            if (!item.isVideo()) continue
            val matched = when {
                targetDir != null -> parentDirectoryOf(item.filePath).equals(targetDir, ignoreCase = true)
                targetAlbum != null -> item.album?.trim().equals(targetAlbum, ignoreCase = true)
                else -> false
            }
            if (matched) {
                merged[item.id] = item
            }
        }

        return merged.values.sortedWith(::compareEpisodes)
    }
}
