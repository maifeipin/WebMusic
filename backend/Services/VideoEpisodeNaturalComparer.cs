using System.Text.RegularExpressions;

namespace WebMusic.Backend.Services;

/// <summary>
/// Natural episode & Chinese season/volume sorter mirroring Android's VideoEpisodeSorter.
/// Ensures server-side pagination, directory listings, and full playlist endpoints produce
/// identical ordering across pages (SQLite and PostgreSQL alike).
/// </summary>
public static class VideoEpisodeNaturalComparer
{
    public readonly record struct EpisodeSortKey(
        bool HasExplicitOrder,
        int Season,
        int Episode,
        string? Badge,
        string NormalizedName
    );

    public readonly record struct SortableVideoRecord(
        int Id,
        string? FilePath,
        string? ParentPath,
        string? Title
    );

    private static readonly Regex SeasonEpisodeRegex = new(
        @"(?:^|[^A-Za-z0-9])S(\d{1,2})\s*[.\-_ ]?\s*E(\d{1,4})(?!\d)",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    private static readonly Regex SeasonUnderscoreEpisodeRegex = new(
        @"(?:^|[^A-Za-z0-9])S(\d{1,2})[_\-](\d{1,4})(?=$|[^A-Za-z0-9])",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    private static readonly Regex XFormatRegex = new(
        @"(?:^|[^A-Za-z0-9])(\d{1,2})x(\d{1,4})(?=$|[^A-Za-z0-9])",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    private static readonly Regex ChineseSeasonRegex = new(
        @"第\s*(\d{1,2}|[一二三四五六七八九十两兩零〇]{1,3})\s*季",
        RegexOptions.Compiled);

    private static readonly Regex ChineseEpisodeDigitsRegex = new(
        @"第\s*(\d{1,4})\s*[集话話期回部讲幕节節课課章篇]",
        RegexOptions.Compiled);

    private static readonly Regex ChineseEpisodeHanRegex = new(
        @"第\s*([一二三四五六七八九十百两兩零〇]{1,6})\s*[集话話期回部讲幕节節课課章篇]",
        RegexOptions.Compiled);

    private static readonly Regex EpisodeTagRegex = new(
        @"(?:^|[^A-Za-z0-9])(?:EP?|课时|課時)\s*(\d{1,4})(?=$|[^A-Za-z0-9])",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    private static readonly Regex UnitOrPartTagRegex = new(
        @"(?:^|[^A-Za-z0-9])(?:Unit|Lesson|Lecture|Chapter|Part|Pt|CD|Disc|Vol)\.?\s*(\d{1,3})(?=$|[^A-Za-z0-9])",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    private static readonly Regex LeadingIndexRegex = new(
        @"^\s*[\[【(（]?\s*(\d{1,3})(?=$|[^0-9A-Za-z])",
        RegexOptions.Compiled);

    private static readonly HashSet<int> IgnoredLeadingNumbers = new() { 360, 480, 540, 576, 720 };

    private static readonly HashSet<char> ChineseOrdinalUnits = new()
    {
        '季', '部', '集', '话', '話', '期', '回', '卷', '篇', '章', '节', '節', '课', '課', '讲', '講', '辑', '輯', '册', '冊'
    };

    public static string BaseNameOf(string? filePath, string? fallbackTitle)
    {
        var normalized = filePath?.Trim().Replace('\\', '/');
        string raw;
        if (!string.IsNullOrWhiteSpace(normalized))
        {
            var lastSlash = normalized.LastIndexOf('/');
            var fileName = lastSlash >= 0 ? normalized[(lastSlash + 1)..] : normalized;
            raw = string.IsNullOrWhiteSpace(fileName) ? (fallbackTitle ?? string.Empty).Trim() : fileName;
        }
        else
        {
            raw = (fallbackTitle ?? string.Empty).Trim();
        }

        var dot = raw.LastIndexOf('.');
        return dot > 0 && raw.Length - dot <= 6 ? raw[..dot] : raw;
    }

    public static int? ParseChineseNumber(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return null;
        var s = raw.Trim();
        if (int.TryParse(s, out var parsed)) return parsed;

        static int DigitOf(char c) => c switch
        {
            '零' or '〇' => 0,
            '一' => 1,
            '二' or '两' or '兩' => 2,
            '三' => 3,
            '四' => 4,
            '五' => 5,
            '六' => 6,
            '七' => 7,
            '八' => 8,
            '九' => 9,
            _ => -1
        };

        var total = 0;
        var current = 0;
        var hasAny = false;
        foreach (var ch in s)
        {
            if (ch == '百')
            {
                var b = current == 0 ? 1 : current;
                total += b * 100;
                current = 0;
                hasAny = true;
            }
            else if (ch == '十')
            {
                var b = current == 0 ? 1 : current;
                total += b * 10;
                current = 0;
                hasAny = true;
            }
            else
            {
                var d = DigitOf(ch);
                if (d < 0) return null;
                current = current * 10 + d;
                hasAny = true;
            }
        }

        total += current;
        return hasAny && total > 0 ? total : null;
    }

    public static EpisodeSortKey ExtractEpisodeKey(string? filePath, string? title)
    {
        var name = BaseNameOf(filePath, title);

        var m = SeasonEpisodeRegex.Match(name);
        if (m.Success)
        {
            var s = int.TryParse(m.Groups[1].Value, out var sv) ? sv : 0;
            var e = int.TryParse(m.Groups[2].Value, out var ev) ? ev : 0;
            return new EpisodeSortKey(true, s, e, $"S{s:D2}E{e:D2}", name);
        }

        m = SeasonUnderscoreEpisodeRegex.Match(name);
        if (m.Success)
        {
            var s = int.TryParse(m.Groups[1].Value, out var sv) ? sv : 0;
            var e = int.TryParse(m.Groups[2].Value, out var ev) ? ev : 0;
            return new EpisodeSortKey(true, s, e, $"S{s:D2}E{e:D2}", name);
        }

        m = XFormatRegex.Match(name);
        if (m.Success)
        {
            var s = int.TryParse(m.Groups[1].Value, out var sv) ? sv : 0;
            var e = int.TryParse(m.Groups[2].Value, out var ev) ? ev : 0;
            if (!((s == 16 && e == 9) || (s == 4 && e == 3)))
            {
                return new EpisodeSortKey(true, s, e, $"S{s:D2}E{e:D2}", name);
            }
        }

        var detectedSeason = 0;
        var seasonMatch = ChineseSeasonRegex.Match(name);
        if (seasonMatch.Success)
        {
            detectedSeason = ParseChineseNumber(seasonMatch.Groups[1].Value) ?? 0;
        }

        m = ChineseEpisodeDigitsRegex.Match(name);
        if (m.Success)
        {
            var e = int.TryParse(m.Groups[1].Value, out var ev) ? ev : 0;
            var badge = detectedSeason > 0 ? $"S{detectedSeason:D2}E{e:D2}" : $"E{e:D2}";
            return new EpisodeSortKey(true, detectedSeason, e, badge, name);
        }

        m = ChineseEpisodeHanRegex.Match(name);
        if (m.Success)
        {
            var e = ParseChineseNumber(m.Groups[1].Value);
            if (e.HasValue)
            {
                var badge = detectedSeason > 0 ? $"S{detectedSeason:D2}E{e.Value:D2}" : $"E{e.Value:D2}";
                return new EpisodeSortKey(true, detectedSeason, e.Value, badge, name);
            }
        }

        m = EpisodeTagRegex.Match(name);
        if (m.Success)
        {
            var e = int.TryParse(m.Groups[1].Value, out var ev) ? ev : 0;
            var badge = detectedSeason > 0 ? $"S{detectedSeason:D2}E{e:D2}" : $"E{e:D2}";
            return new EpisodeSortKey(true, detectedSeason, e, badge, name);
        }

        m = UnitOrPartTagRegex.Match(name);
        if (m.Success)
        {
            var e = int.TryParse(m.Groups[1].Value, out var ev) ? ev : 0;
            return new EpisodeSortKey(true, detectedSeason, e, $"P{e:D2}", name);
        }

        m = LeadingIndexRegex.Match(name);
        if (m.Success && int.TryParse(m.Groups[1].Value, out var lead) && !IgnoredLeadingNumbers.Contains(lead))
        {
            var badge = detectedSeason > 0 ? $"S{detectedSeason:D2}E{lead:D2}" : $"#{lead:D2}";
            return new EpisodeSortKey(true, detectedSeason, lead, badge, name);
        }

        return new EpisodeSortKey(false, int.MaxValue, int.MaxValue, null, name);
    }

    public static int CompareEpisodes(SortableVideoRecord a, SortableVideoRecord b)
    {
        var ka = ExtractEpisodeKey(a.FilePath, a.Title);
        var kb = ExtractEpisodeKey(b.FilePath, b.Title);

        if (ka.HasExplicitOrder != kb.HasExplicitOrder)
        {
            return ka.HasExplicitOrder ? -1 : 1;
        }

        if (ka.HasExplicitOrder && kb.HasExplicitOrder)
        {
            var sc = ka.Season.CompareTo(kb.Season);
            if (sc != 0) return sc;
            var ec = ka.Episode.CompareTo(kb.Episode);
            if (ec != 0) return ec;
        }

        var nat = CompareNatural(ka.NormalizedName, kb.NormalizedName);
        if (nat != 0) return nat;
        return a.Id.CompareTo(b.Id);
    }

    /// <summary>
    /// Compares videos across nested folders: orders parent path segments naturally
    /// (including Chinese season numbers such as 第一季 &lt; 第二季 &lt; 第十季) first,
    /// then episodes within each folder, with ID tie-breaker for stable pagination.
    /// </summary>
    public static int ComparePathThenEpisodes(SortableVideoRecord a, SortableVideoRecord b)
    {
        var pathCmp = CompareDirectoryPaths(a.ParentPath, b.ParentPath);
        if (pathCmp != 0) return pathCmp;
        return CompareEpisodes(a, b);
    }

    public static int CompareDirectoryPaths(string? pathA, string? pathB)
    {
        var normA = (pathA ?? string.Empty).Replace('\\', '/').Trim('/');
        var normB = (pathB ?? string.Empty).Replace('\\', '/').Trim('/');
        if (string.Equals(normA, normB, StringComparison.OrdinalIgnoreCase)) return 0;

        var partsA = normA.Length == 0 ? Array.Empty<string>() : normA.Split('/');
        var partsB = normB.Length == 0 ? Array.Empty<string>() : normB.Split('/');
        var minLen = Math.Min(partsA.Length, partsB.Length);
        for (var idx = 0; idx < minLen; idx++)
        {
            var segCmp = CompareNatural(partsA[idx], partsB[idx]);
            if (segCmp != 0) return segCmp;
        }
        return partsA.Length.CompareTo(partsB.Length);
    }

    private static int ChinesePartRank(char ch) => ch switch
    {
        '上' => 1,
        '中' => 2,
        '下' => 3,
        _ => 0
    };

    private static bool IsChineseNumeralChar(char ch) => ch is
        '零' or '〇' or '一' or '二' or '两' or '兩' or '三' or '四' or '五' or '六' or '七' or '八' or '九' or '十' or '百';

    /// <summary>
    /// Attempts to read an ordinal token at <paramref name="index"/> such as:
    /// "第一季", "第2季", "第十季", "第十二集", or "十季" (Chinese numeral immediately followed by a unit).
    /// </summary>
    private static bool TryReadChineseOrdinalToken(
        string s,
        int index,
        out long number,
        out char unit,
        out int nextIndex)
    {
        number = 0;
        unit = '\0';
        nextIndex = index;
        var len = s.Length;
        if (index >= len) return false;

        var pos = index;
        var hasDiPrefix = false;
        if (s[pos] == '第')
        {
            hasDiPrefix = true;
            pos++;
            while (pos < len && char.IsWhiteSpace(s[pos])) pos++;
        }

        if (pos >= len) return false;

        if (hasDiPrefix && char.IsDigit(s[pos]))
        {
            long val = 0;
            while (pos < len && char.IsDigit(s[pos]))
            {
                if (val < 1_000_000_000_000L) val = val * 10 + (s[pos] - '0');
                pos++;
            }
            var afterDigits = pos;
            while (afterDigits < len && char.IsWhiteSpace(s[afterDigits])) afterDigits++;
            if (afterDigits < len && ChineseOrdinalUnits.Contains(s[afterDigits]))
            {
                number = val;
                unit = s[afterDigits];
                nextIndex = afterDigits + 1;
                return true;
            }
            return false;
        }

        if (IsChineseNumeralChar(s[pos]))
        {
            var start = pos;
            while (pos < len && IsChineseNumeralChar(s[pos]) && pos - start < 8) pos++;
            var numStr = s.Substring(start, pos - start);
            var afterNum = pos;
            while (afterNum < len && char.IsWhiteSpace(s[afterNum])) afterNum++;
            if (afterNum < len && ChineseOrdinalUnits.Contains(s[afterNum]))
            {
                var parsed = ParseChineseNumber(numStr);
                if (parsed.HasValue)
                {
                    number = parsed.Value;
                    unit = s[afterNum];
                    nextIndex = afterNum + 1;
                    return true;
                }
            }
        }

        return false;
    }

    /// <summary>
    /// Enhanced natural string comparison:
    /// 1. Chinese ordinal markers (第一季 &lt; 第二季 &lt; 第三季 &lt; 第十季 &lt; 第十二季, also mixed 第2季 vs 第十季);
    /// 2. Arabic digit runs compared numerically (2 &lt; 10);
    /// 3. Chinese volume characters 上 &lt; 中 &lt; 下;
    /// 4. Case-insensitive fallback for remaining characters.
    /// </summary>
    public static int CompareNatural(string a, string b)
    {
        var i = 0;
        var j = 0;
        var lenA = a.Length;
        var lenB = b.Length;

        while (i < lenA && j < lenB)
        {
            if (TryReadChineseOrdinalToken(a, i, out var ordA, out var unitA, out var nextI) &&
                TryReadChineseOrdinalToken(b, j, out var ordB, out var unitB, out var nextJ))
            {
                if (unitA != unitB)
                {
                    var unitCmp = unitA.CompareTo(unitB);
                    if (unitCmp != 0) return unitCmp;
                }
                if (ordA != ordB) return ordA.CompareTo(ordB);
                i = nextI;
                j = nextJ;
                continue;
            }

            var ca = a[i];
            var cb = b[j];
            if (char.IsDigit(ca) && char.IsDigit(cb))
            {
                long numA = 0;
                var startA = i;
                while (i < lenA && char.IsDigit(a[i]))
                {
                    if (numA < 1_000_000_000_000L) numA = numA * 10 + (a[i] - '0');
                    i++;
                }

                long numB = 0;
                var startB = j;
                while (j < lenB && char.IsDigit(b[j]))
                {
                    if (numB < 1_000_000_000_000L) numB = numB * 10 + (b[j] - '0');
                    j++;
                }

                if (numA != numB) return numA.CompareTo(numB);
                var lenCmp = (i - startA).CompareTo(j - startB);
                if (lenCmp != 0) return lenCmp;
            }
            else
            {
                var rankA = ChinesePartRank(ca);
                var rankB = ChinesePartRank(cb);
                if (rankA > 0 && rankB > 0 && rankA != rankB)
                {
                    return rankA.CompareTo(rankB);
                }

                var cmp = char.ToLowerInvariant(ca).CompareTo(char.ToLowerInvariant(cb));
                if (cmp != 0) return cmp;
                i++;
                j++;
            }
        }

        return (lenA - i).CompareTo(lenB - j);
    }
}
