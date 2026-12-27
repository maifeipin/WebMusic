using System.Security.Claims;
using System.Text.Json;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Mvc;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;

namespace WebMusic.Backend.Controllers;

[Authorize]
[ApiController]
[Route("api/video-works")]
public class VideoWorksController : ControllerBase
{
    private readonly AppDbContext _db;
    private readonly IMetadataGatewayClient _gateway;
    private readonly VideoWorkMetadataService _metadataService;
    private readonly IHttpClientFactory _httpClientFactory;
    private readonly ILogger<VideoWorksController> _logger;

    public VideoWorksController(
        AppDbContext db,
        IMetadataGatewayClient gateway,
        VideoWorkMetadataService metadataService,
        IHttpClientFactory httpClientFactory,
        ILogger<VideoWorksController> logger)
    {
        _db = db;
        _gateway = gateway;
        _metadataService = metadataService;
        _httpClientFactory = httpClientFactory;
        _logger = logger;
    }

    private int GetUserId()
    {
        var claim = User.FindFirst("sub") ?? User.FindFirst(ClaimTypes.NameIdentifier);
        return claim != null && int.TryParse(claim.Value, out var id) ? id : 0;
    }

    private bool IsAdmin() => User.IsInRole("Admin");

    [HttpGet("gateway/health")]
    public async Task<IActionResult> GetGatewayHealth(CancellationToken ct)
    {
        var health = await _gateway.GetHealthAsync(ct);
        if (health == null)
        {
            return StatusCode(503, new { ok = false, baseUrl = _gateway.BaseUrl, message = "MetadataGateway unreachable" });
        }
        return Ok(new { ok = string.Equals(health.Status, "ok", StringComparison.OrdinalIgnoreCase), baseUrl = _gateway.BaseUrl, health });
    }

    /// <summary>
    /// Poster-wall paged query over VideoWorks accessible to the current user.
    /// Supports data-driven filtering across workType, genre, person+role (director vs actor),
    /// country, decade, year, minScore, search, and universal tag.
    /// </summary>
    [HttpGet]
    public async Task<IActionResult> ListWorks(
        [FromQuery] string? workType = null,
        [FromQuery] string? genre = null,
        [FromQuery] string? person = null,
        [FromQuery] string? role = "any",
        [FromQuery] bool exactPerson = false,
        [FromQuery] string? country = null,
        [FromQuery] int? decade = null,
        [FromQuery] string? tag = null,
        [FromQuery] string? search = null,
        [FromQuery] int? year = null,
        [FromQuery] double? minScore = null,
        [FromQuery] string? sortBy = "composite",
        [FromQuery] string? sortDirection = "desc",
        [FromQuery] int page = 1,
        [FromQuery] int pageSize = 40,
        CancellationToken ct = default)
    {
        page = Math.Max(1, page);
        pageSize = Math.Clamp(pageSize, 1, 100);
        var uid = GetUserId();
        var admin = IsAdmin();

        var query = BuildAccessibleWorksQuery(uid, admin);

        if (!string.IsNullOrWhiteSpace(workType) && !string.Equals(workType, "all", StringComparison.OrdinalIgnoreCase))
        {
            var wt = workType.Trim().ToLowerInvariant();
            query = query.Where(w => w.WorkType == wt);
        }
        if (year.HasValue && year.Value > 1880)
        {
            query = query.Where(w => w.ReleaseYear == year.Value);
        }
        if (decade.HasValue && decade.Value >= 1880)
        {
            var dStart = (decade.Value / 10) * 10;
            var dEnd = dStart + 9;
            query = query.Where(w => w.ReleaseYear >= dStart && w.ReleaseYear <= dEnd);
        }
        if (minScore.HasValue && minScore.Value > 0)
        {
            var min = minScore.Value;
            query = query.Where(w => (w.CompositeScore ?? w.ImdbScore ?? w.DoubanScore ?? w.TmdbScore ?? 0) >= min);
        }
        if (!string.IsNullOrWhiteSpace(search))
        {
            var s = search.Trim().ToLowerInvariant();
            query = query.Where(w =>
                w.Title.ToLower().Contains(s) ||
                (w.OriginalTitle != null && w.OriginalTitle.ToLower().Contains(s)));
        }

        var desc = !string.Equals(sortDirection, "asc", StringComparison.OrdinalIgnoreCase);
        query = ApplySort(query, sortBy, desc);

        var needsMetadataFilter =
            (!string.IsNullOrWhiteSpace(genre) && !string.Equals(genre, "all", StringComparison.OrdinalIgnoreCase)) ||
            !string.IsNullOrWhiteSpace(person) ||
            (!string.IsNullOrWhiteSpace(country) && !string.Equals(country, "all", StringComparison.OrdinalIgnoreCase)) ||
            !string.IsNullOrWhiteSpace(tag);

        List<VideoWork> rows;
        int total;
        if (needsMetadataFilter)
        {
            var genreAliases = !string.IsNullOrWhiteSpace(genre) && !string.Equals(genre, "all", StringComparison.OrdinalIgnoreCase)
                ? ExpandGenreAliases(genre)
                : Array.Empty<string>();
            var personQuery = person?.Trim();
            var normalizedRole = (role ?? "any").Trim().ToLowerInvariant();
            var countryQuery = !string.IsNullOrWhiteSpace(country) && !string.Equals(country, "all", StringComparison.OrdinalIgnoreCase)
                ? country.Trim()
                : null;
            var tagQuery = tag?.Trim();

            var candidates = await query
                .Select(w => new
                {
                    w.Id,
                    w.Title,
                    w.OriginalTitle,
                    w.GenresJson,
                    w.CountriesJson,
                    w.LanguagesJson,
                    w.DirectorsJson,
                    w.ActorsJson
                })
                .ToListAsync(ct);

            var matchedIds = new List<int>();
            foreach (var c in candidates)
            {
                if (genreAliases.Length > 0 && !MatchesAnyGenre(SafeDeserializeList(c.GenresJson), genreAliases))
                    continue;

                if (!string.IsNullOrWhiteSpace(countryQuery) &&
                    !MatchesContainsAny(SafeDeserializeList(c.CountriesJson), countryQuery))
                    continue;

                if (!string.IsNullOrWhiteSpace(personQuery))
                {
                    var directors = SafeDeserializeList(c.DirectorsJson);
                    var actors = SafeDeserializeList(c.ActorsJson);
                    var isDir = exactPerson
                        ? MatchesExactAny(directors, personQuery)
                        : MatchesContainsAny(directors, personQuery);
                    var isAct = exactPerson
                        ? MatchesExactAny(actors, personQuery)
                        : MatchesContainsAny(actors, personQuery);
                    var roleMatch = normalizedRole switch
                    {
                        "director" => isDir,
                        "actor" => isAct,
                        _ => isDir || isAct
                    };
                    if (!roleMatch) continue;
                }

                if (!string.IsNullOrWhiteSpace(tagQuery))
                {
                    var tagLower = tagQuery.ToLowerInvariant();
                    var titleHit = (c.Title?.ToLowerInvariant().Contains(tagLower) ?? false)
                        || (c.OriginalTitle?.ToLowerInvariant().Contains(tagLower) ?? false);
                    var tagHit = titleHit
                        || MatchesAnyGenre(SafeDeserializeList(c.GenresJson), ExpandGenreAliases(tagQuery))
                        || MatchesContainsAny(SafeDeserializeList(c.CountriesJson), tagQuery)
                        || MatchesContainsAny(SafeDeserializeList(c.LanguagesJson), tagQuery)
                        || MatchesContainsAny(SafeDeserializeList(c.DirectorsJson), tagQuery)
                        || MatchesContainsAny(SafeDeserializeList(c.ActorsJson), tagQuery);
                    if (!tagHit) continue;
                }

                matchedIds.Add(c.Id);
            }

            total = matchedIds.Count;
            var pageIds = matchedIds.Skip((page - 1) * pageSize).Take(pageSize).ToList();
            if (pageIds.Count == 0)
            {
                return Ok(new { total, page, pageSize, items = Array.Empty<object>() });
            }
            var unordered = await _db.VideoWorks
                .AsNoTracking()
                .Include(w => w.Ratings)
                .Include(w => w.ExternalIds)
                .Where(w => pageIds.Contains(w.Id))
                .ToListAsync(ct);
            var orderMap = pageIds.Select((id, idx) => (id, idx)).ToDictionary(x => x.id, x => x.idx);
            rows = unordered.OrderBy(w => orderMap[w.Id]).ToList();
        }
        else
        {
            total = await query.CountAsync(ct);
            rows = await query.Skip((page - 1) * pageSize).Take(pageSize).ToListAsync(ct);
        }

        var items = await ProjectWorkSummariesAsync(rows, uid, admin, ct);
        return Ok(new { total, page, pageSize, items });
    }

    /// <summary>
    /// Dynamic person discovery & search across all DirectorsJson and ActorsJson in accessible VideoWorks.
    /// Zero hardcoded names — automatically tracks every director/actor as new works are imported.
    /// </summary>
    [HttpGet("people")]
    public async Task<IActionResult> SearchPeople(
        [FromQuery] string? q = null,
        [FromQuery] string? role = "any",
        [FromQuery] int limit = 24,
        CancellationToken ct = default)
    {
        limit = Math.Clamp(limit, 1, 100);
        var uid = GetUserId();
        var admin = IsAdmin();
        var normalizedRole = (role ?? "any").Trim().ToLowerInvariant();
        var queryText = q?.Trim();

        var rows = await BuildAccessibleWorksQuery(uid, admin)
            .Select(w => new { w.Id, w.DirectorsJson, w.ActorsJson })
            .ToListAsync(ct);

        var stats = new Dictionary<string, (int DirCount, int ActCount)>(StringComparer.OrdinalIgnoreCase);
        var displayName = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);

        void Bump(string raw, bool isDirector)
        {
            var name = raw.Trim();
            if (string.IsNullOrWhiteSpace(name)) return;
            if (!displayName.ContainsKey(name)) displayName[name] = name;
            var (d, a) = stats.TryGetValue(name, out var cur) ? cur : (0, 0);
            stats[name] = isDirector ? (d + 1, a) : (d, a + 1);
        }

        foreach (var row in rows)
        {
            if (normalizedRole != "actor")
            {
                foreach (var d in SafeDeserializeList(row.DirectorsJson).Distinct(StringComparer.OrdinalIgnoreCase))
                    Bump(d, isDirector: true);
            }
            if (normalizedRole != "director")
            {
                foreach (var a in SafeDeserializeList(row.ActorsJson).Distinct(StringComparer.OrdinalIgnoreCase))
                    Bump(a, isDirector: false);
            }
        }

        var filtered = stats.Select(kv =>
        {
            var name = displayName[kv.Key];
            var total = kv.Value.DirCount + kv.Value.ActCount;
            var rank = 0;
            if (!string.IsNullOrWhiteSpace(queryText))
            {
                if (string.Equals(name, queryText, StringComparison.OrdinalIgnoreCase)) rank = 3;
                else if (name.StartsWith(queryText, StringComparison.OrdinalIgnoreCase)) rank = 2;
                else if (name.Contains(queryText, StringComparison.OrdinalIgnoreCase)) rank = 1;
                else rank = -1;
            }
            return new { name, directorCount = kv.Value.DirCount, actorCount = kv.Value.ActCount, totalCount = total, rank };
        })
        .Where(x => string.IsNullOrWhiteSpace(queryText) || x.rank > 0)
        .OrderByDescending(x => x.rank)
        .ThenByDescending(x => x.totalCount)
        .ThenBy(x => x.name, StringComparer.OrdinalIgnoreCase)
        .Take(limit)
        .Select(x => new { x.name, x.directorCount, x.actorCount, x.totalCount })
        .ToList();

        return Ok(new { items = filtered });
    }

    /// <summary>
    /// Fully data-driven facet discovery: automatically exposes all populated genres, countries, decades,
    /// and top directors/actors present in the DB (no hardcoded tag list — new genres appear immediately).
    /// </summary>
    [HttpGet("facets")]
    public async Task<IActionResult> GetFacets(
        [FromQuery] string? workType = null,
        [FromQuery] double? minScore = null,
        CancellationToken ct = default)
    {
        var uid = GetUserId();
        var admin = IsAdmin();
        var baseQuery = BuildAccessibleWorksQuery(uid, admin);

        var allRows = await baseQuery
            .Select(w => new
            {
                w.WorkType, w.GenresJson, w.CountriesJson, w.DirectorsJson, w.ActorsJson,
                w.ReleaseYear, w.CompositeScore, w.ImdbScore, w.DoubanScore, w.TmdbScore
            })
            .ToListAsync(ct);

        var workTypeCounts = allRows
            .GroupBy(r => r.WorkType)
            .Select(g => new { key = g.Key, count = g.Count() })
            .ToList();

        var filtered = allRows.AsEnumerable();
        if (!string.IsNullOrWhiteSpace(workType) && !string.Equals(workType, "all", StringComparison.OrdinalIgnoreCase))
        {
            var wt = workType.Trim().ToLowerInvariant();
            filtered = filtered.Where(r => r.WorkType == wt);
        }
        if (minScore.HasValue && minScore.Value > 0)
        {
            var min = minScore.Value;
            filtered = filtered.Where(r => (r.CompositeScore ?? r.ImdbScore ?? r.DoubanScore ?? r.TmdbScore ?? 0) >= min);
        }

        var scoped = filtered.ToList();
        var genreCounts = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
        var countryCounts = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
        var decadeCounts = new Dictionary<int, int>();
        var directorCounts = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
        var actorCounts = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);

        foreach (var row in scoped)
        {
            foreach (var g in SafeDeserializeList(row.GenresJson).Select(CanonicalizeGenreLabel).Where(x => !string.IsNullOrWhiteSpace(x)).Distinct(StringComparer.OrdinalIgnoreCase))
                genreCounts[g] = genreCounts.TryGetValue(g, out var prev) ? prev + 1 : 1;

            foreach (var c in SafeDeserializeList(row.CountriesJson).Select(x => x.Trim()).Where(x => !string.IsNullOrWhiteSpace(x)).Distinct(StringComparer.OrdinalIgnoreCase))
                countryCounts[c] = countryCounts.TryGetValue(c, out var prev) ? prev + 1 : 1;

            if (row.ReleaseYear.HasValue && row.ReleaseYear.Value > 1880)
            {
                var dec = (row.ReleaseYear.Value / 10) * 10;
                decadeCounts[dec] = decadeCounts.TryGetValue(dec, out var prev) ? prev + 1 : 1;
            }

            foreach (var d in SafeDeserializeList(row.DirectorsJson).Select(x => x.Trim()).Where(x => !string.IsNullOrWhiteSpace(x)).Distinct(StringComparer.OrdinalIgnoreCase))
                directorCounts[d] = directorCounts.TryGetValue(d, out var prev) ? prev + 1 : 1;

            foreach (var a in SafeDeserializeList(row.ActorsJson).Select(x => x.Trim()).Where(x => !string.IsNullOrWhiteSpace(x)).Distinct(StringComparer.OrdinalIgnoreCase))
                actorCounts[a] = actorCounts.TryGetValue(a, out var prev) ? prev + 1 : 1;
        }

        var genres = genreCounts
            .OrderByDescending(kv => kv.Value)
            .ThenBy(kv => kv.Key, StringComparer.OrdinalIgnoreCase)
            .Take(24)
            .Select(kv => new { key = kv.Key, label = kv.Key, count = kv.Value })
            .ToList();

        var countries = countryCounts
            .OrderByDescending(kv => kv.Value)
            .Take(16)
            .Select(kv => new { key = kv.Key, label = kv.Key, count = kv.Value })
            .ToList();

        var decades = decadeCounts
            .OrderByDescending(kv => kv.Key)
            .Select(kv => new { decade = kv.Key, label = $"{kv.Key}年代", count = kv.Value })
            .ToList();

        var years = scoped
            .Where(r => r.ReleaseYear.HasValue && r.ReleaseYear.Value > 1880)
            .GroupBy(r => r.ReleaseYear!.Value)
            .OrderByDescending(g => g.Key)
            .Take(20)
            .Select(g => new { year = g.Key, count = g.Count() })
            .ToList();

        var topDirectors = directorCounts
            .OrderByDescending(kv => kv.Value)
            .Take(12)
            .Select(kv => new { name = kv.Key, count = kv.Value })
            .ToList();

        var topActors = actorCounts
            .OrderByDescending(kv => kv.Value)
            .Take(12)
            .Select(kv => new { name = kv.Key, count = kv.Value })
            .ToList();

        return Ok(new { total = scoped.Count, workTypes = workTypeCounts, genres, countries, decades, years, topDirectors, topActors });
    }

    /// <summary>
    /// Data-driven Emby / Jellyfin / Plex grouped home shelves:
    /// Editorial core rows (高分必看 / 最新上映) + AUTOMATIC top populated genre shelves discovered directly
    /// from DB metadata (any new genre imported in the future automatically earns a shelf without code changes!)
    /// + media-type shelves (热门剧集 / 精选动画 / 人文纪录).
    /// </summary>
    [HttpGet("shelves")]
    public async Task<IActionResult> GetShelves(
        [FromQuery] string? workType = null,
        [FromQuery] int limitPerShelf = 12,
        [FromQuery] int maxGenreShelves = 10,
        CancellationToken ct = default)
    {
        limitPerShelf = Math.Clamp(limitPerShelf, 4, 24);
        maxGenreShelves = Math.Clamp(maxGenreShelves, 2, 20);
        var uid = GetUserId();
        var admin = IsAdmin();

        var baseQuery = BuildAccessibleWorksQuery(uid, admin);
        if (!string.IsNullOrWhiteSpace(workType) && !string.Equals(workType, "all", StringComparison.OrdinalIgnoreCase))
        {
            var wt = workType.Trim().ToLowerInvariant();
            baseQuery = baseQuery.Where(w => w.WorkType == wt);
        }

        var allWorks = await baseQuery
            .Include(w => w.Ratings)
            .Include(w => w.ExternalIds)
            .ToListAsync(ct);

        double EffectiveScore(VideoWork w) => w.CompositeScore ?? w.DoubanScore ?? w.ImdbScore ?? w.TmdbScore ?? 0;

        var selectedRaw = new List<(string Id, string Title, string? FilterWorkType, string? FilterGenre, double? MinScore, string SortBy, int Total, List<VideoWork> Rows)>();

        void TryAddShelf(string id, string title, string? fWorkType, string? fGenre, double? minScore, string sortBy, IEnumerable<VideoWork> matched, bool sortByYear = false)
        {
            var list = matched.ToList();
            if (list.Count == 0) return;
            var ordered = sortByYear
                ? list.OrderByDescending(w => w.ReleaseYear ?? 0).ThenByDescending(EffectiveScore).ThenBy(w => w.Id)
                : list.OrderByDescending(EffectiveScore).ThenByDescending(w => w.ReleaseYear ?? 0).ThenBy(w => w.Id);
            selectedRaw.Add((id, title, fWorkType, fGenre, minScore, sortBy, list.Count, ordered.Take(limitPerShelf).ToList()));
        }

        // 1. Universal editorial shelves (require meaningful vote count for 高分必看 so low-vote 10.0 entries don't crowd classics)
        bool HasMeaningfulVotes(VideoWork w) =>
            (w.DoubanVotes ?? 0) >= 500 || (w.ImdbVotes ?? 0) >= 1000 || (w.TmdbVotes ?? 0) >= 100;
        TryAddShelf("high_score", "高分必看", null, null, 8.2, "composite",
            allWorks.Where(w => EffectiveScore(w) >= 8.2 && HasMeaningfulVotes(w)));
        TryAddShelf("latest", "最新上映", null, null, null, "year", allWorks.Where(w => (w.ReleaseYear ?? 0) >= 2015), sortByYear: true);

        // 2. Work-type shelves when viewing all groups
        if (string.IsNullOrWhiteSpace(workType) || string.Equals(workType, "all", StringComparison.OrdinalIgnoreCase))
        {
            TryAddShelf("type_tv", "热门剧集", "tv", null, null, "composite", allWorks.Where(w => w.WorkType == "tv"));
            TryAddShelf("type_anime", "精选动画", "anime", null, null, "composite", allWorks.Where(w => w.WorkType == "anime"));
            TryAddShelf("type_doc", "人文纪录", "documentary", null, null, "composite", allWorks.Where(w => w.WorkType == "documentary"));
        }

        // 3. Dynamically discovered top genre shelves (ZERO hardcoded genre list — new genres appear automatically!)
        var skipGenreShelves = new HashSet<string>(StringComparer.OrdinalIgnoreCase) { "动画", "纪录" };
        var genreBuckets = new Dictionary<string, List<VideoWork>>(StringComparer.OrdinalIgnoreCase);
        foreach (var w in allWorks)
        {
            var canonicals = SafeDeserializeList(w.GenresJson)
                .Select(CanonicalizeGenreLabel)
                .Where(g => !string.IsNullOrWhiteSpace(g) && !skipGenreShelves.Contains(g))
                .Distinct(StringComparer.OrdinalIgnoreCase);
            foreach (var g in canonicals)
            {
                if (!genreBuckets.TryGetValue(g, out var bucket))
                {
                    bucket = new List<VideoWork>();
                    genreBuckets[g] = bucket;
                }
                bucket.Add(w);
            }
        }

        // Display popular genre rows ordered by count; omit overly generic buckets that duplicate 'high_score' when we have richer tags.
        var topGenreBuckets = genreBuckets
            .Where(kv => kv.Value.Count >= 1)
            .OrderByDescending(kv => kv.Value.Count)
            .ThenBy(kv => kv.Key, StringComparer.OrdinalIgnoreCase)
            .Take(maxGenreShelves);

        foreach (var (genreName, bucket) in topGenreBuckets)
        {
            var displayTitle = GenreShelfTitleMap.TryGetValue(genreName, out var custom) ? custom : genreName;
            var safeId = $"genre_{genreName.ToLowerInvariant()}";
            TryAddShelf(safeId, displayTitle, null, genreName, null, "composite", bucket);
        }

        // Batch-project unique works once (zero N+1 queries)
        var uniqueWorks = selectedRaw.SelectMany(s => s.Rows).DistinctBy(w => w.Id).ToList();
        var projectedList = await ProjectWorkSummariesAsync(uniqueWorks, uid, admin, ct);
        var projectedById = uniqueWorks.Zip(projectedList).ToDictionary(p => p.First.Id, p => p.Second);

        var shelves = selectedRaw.Select(s => new
        {
            id = s.Id,
            title = s.Title,
            workType = s.FilterWorkType,
            genre = s.FilterGenre,
            minScore = s.MinScore,
            sortBy = s.SortBy,
            totalCount = s.Total,
            items = s.Rows.Select(r => projectedById[r.Id]).ToList()
        }).ToList();

        return Ok(new { shelves });
    }

    private IQueryable<VideoWork> BuildAccessibleWorksQuery(int uid, bool admin) =>
        _db.VideoWorks
            .AsNoTracking()
            .Include(w => w.Ratings)
            .Include(w => w.ExternalIds)
            .Where(w => w.MatchStatus != "ignored")
            .Where(w => admin || w.FileLinks.Any(l =>
                l.MediaFile != null && !l.MediaFile.IsDeleted &&
                (l.MediaFile.ScanSource == null || l.MediaFile.ScanSource.UserId == null || l.MediaFile.ScanSource.UserId == uid)));

    private static IQueryable<VideoWork> ApplySort(IQueryable<VideoWork> query, string? sortBy, bool desc) =>
        (sortBy?.ToLowerInvariant()) switch
        {
            "douban" => desc ? query.OrderByDescending(w => w.DoubanScore ?? -1).ThenBy(w => w.Id) : query.OrderBy(w => w.DoubanScore ?? 99).ThenBy(w => w.Id),
            "imdb" => desc ? query.OrderByDescending(w => w.ImdbScore ?? -1).ThenBy(w => w.Id) : query.OrderBy(w => w.ImdbScore ?? 99).ThenBy(w => w.Id),
            "tmdb" => desc ? query.OrderByDescending(w => w.TmdbScore ?? -1).ThenBy(w => w.Id) : query.OrderBy(w => w.TmdbScore ?? 99).ThenBy(w => w.Id),
            "year" => desc ? query.OrderByDescending(w => w.ReleaseYear ?? 0).ThenBy(w => w.Id) : query.OrderBy(w => w.ReleaseYear ?? 9999).ThenBy(w => w.Id),
            "title" => desc ? query.OrderByDescending(w => w.SortTitle).ThenBy(w => w.Id) : query.OrderBy(w => w.SortTitle).ThenBy(w => w.Id),
            _ => desc ? query.OrderByDescending(w => w.CompositeScore ?? -1).ThenByDescending(w => w.ReleaseYear ?? 0).ThenBy(w => w.Id)
                      : query.OrderBy(w => w.CompositeScore ?? 99).ThenBy(w => w.Id)
        };

    private async Task<List<object>> ProjectWorkSummariesAsync(List<VideoWork> rows, int uid, bool admin, CancellationToken ct)
    {
        if (rows.Count == 0) return new List<object>();
        var workIds = rows.Select(w => w.Id).ToList();
        var ownerKeys = rows.Select(w => $"work:{w.Id}").ToList();
        var artworks = await _db.MediaArtworkAssets
            .AsNoTracking()
            .Where(a => a.OwnerType == "work" && ownerKeys.Contains(a.OwnerKey))
            .ToListAsync(ct);
        var artByKey = artworks.GroupBy(a => a.OwnerKey).ToDictionary(g => g.Key, g => g.ToList());

        var linkSummaries = await _db.VideoWorkFileLinks
            .AsNoTracking()
            .Where(l => workIds.Contains(l.VideoWorkId) &&
                l.MediaFile != null && !l.MediaFile.IsDeleted &&
                (admin || l.MediaFile.ScanSource == null || l.MediaFile.ScanSource.UserId == null || l.MediaFile.ScanSource.UserId == uid))
            .Select(l => new
            {
                l.VideoWorkId,
                l.MediaFileId,
                l.ResolutionTag,
                l.HdrTag,
                l.IsPrimaryVersion,
                l.EpisodeStart
            })
            .ToListAsync(ct);
        var linksByWork = linkSummaries.GroupBy(l => l.VideoWorkId).ToDictionary(g => g.Key, g => g.ToList());

        return rows.Select(w =>
        {
            artByKey.TryGetValue($"work:{w.Id}", out var arts);
            linksByWork.TryGetValue(w.Id, out var wLinks);
            var poster = arts?.FirstOrDefault(a => a.ImageType == "POSTER");
            var backdrop = arts?.FirstOrDefault(a => a.ImageType == "BACKDROP");
            var primaryLink = wLinks?
                .OrderByDescending(l => l.IsPrimaryVersion)
                .ThenBy(l => l.EpisodeStart ?? int.MaxValue)
                .FirstOrDefault();
            var bestRes = wLinks?
                .Select(l => l.ResolutionTag)
                .FirstOrDefault(r => string.Equals(r, "4K", StringComparison.OrdinalIgnoreCase))
                ?? wLinks?.Select(l => l.ResolutionTag).FirstOrDefault(r => !string.IsNullOrWhiteSpace(r));
            var bestHdr = wLinks?.Select(l => l.HdrTag).FirstOrDefault(h => !string.IsNullOrWhiteSpace(h));
            var summarySnippet = string.IsNullOrWhiteSpace(w.Summary)
                ? null
                : (w.Summary.Length <= 220 ? w.Summary : w.Summary.Substring(0, 220) + "…");
            return (object)new
            {
                w.Id,
                w.WorkType,
                w.Title,
                w.OriginalTitle,
                w.ReleaseYear,
                w.RuntimeMinutes,
                w.EpisodeCount,
                Genres = SafeDeserializeList(w.GenresJson).Take(4).ToList(),
                Summary = summarySnippet,
                w.MatchStatus,
                w.IsManualLocked,
                w.DoubanScore,
                w.ImdbScore,
                w.TmdbScore,
                w.CompositeScore,
                LinkedFileCount = wLinks?.Count ?? 0,
                FirstMediaFileId = primaryLink?.MediaFileId,
                PrimaryResolutionTag = bestRes,
                PrimaryHdrTag = bestHdr,
                PosterUrl = BuildProxiedArtworkUrl(poster?.SourceUrl),
                BackdropUrl = BuildProxiedArtworkUrl(backdrop?.SourceUrl),
                Ratings = w.Ratings.Select(r => new { r.Provider, r.Score, r.MaxScore, r.VoteCount, r.SeasonNumber, r.ObservedAt })
            };
        }).ToList();
    }

    private static string[] ExpandGenreAliases(string genre)
    {
        var key = genre.Trim().ToLowerInvariant();
        return key switch
        {
            "科幻" or "science fiction" or "sci-fi" => new[] { "科幻", "science fiction", "sci-fi", "sci-fi & fantasy" },
            "悬疑" or "mystery" => new[] { "悬疑", "mystery" },
            "玄幻" or "奇幻" or "仙侠" or "fantasy" => new[] { "玄幻", "奇幻", "仙侠", "fantasy", "sci-fi & fantasy" },
            "动作" or "action" => new[] { "动作", "action", "action & adventure" },
            "冒险" or "adventure" => new[] { "冒险", "adventure", "action & adventure" },
            "惊悚" or "thriller" => new[] { "惊悚", "thriller" },
            "犯罪" or "crime" => new[] { "犯罪", "crime" },
            "剧情" or "drama" => new[] { "剧情", "drama" },
            "喜剧" or "comedy" => new[] { "喜剧", "comedy" },
            "爱情" or "romance" => new[] { "爱情", "romance" },
            "动画" or "animation" => new[] { "动画", "animation" },
            "纪录" or "纪录片" or "documentary" => new[] { "纪录", "纪录片", "documentary" },
            "战争" or "war" => new[] { "战争", "war", "war & politics" },
            "恐怖" or "horror" => new[] { "恐怖", "horror" },
            "历史" or "history" => new[] { "历史", "history" },
            "家庭" or "family" => new[] { "家庭", "family" },
            "灾难" or "disaster" => new[] { "灾难", "disaster" },
            _ => new[] { key }
        };
    }

    private static string CanonicalizeGenreLabel(string raw)
    {
        var t = raw.Trim();
        var lower = t.ToLowerInvariant();
        return lower switch
        {
            "science fiction" or "sci-fi" => "科幻",
            "mystery" => "悬疑",
            "fantasy" or "奇幻" => "奇幻",
            "sci-fi & fantasy" => "科幻奇幻",
            "action & adventure" => "动作冒险",
            "action" => "动作",
            "adventure" => "冒险",
            "thriller" => "惊悚",
            "crime" => "犯罪",
            "drama" => "剧情",
            "comedy" => "喜剧",
            "romance" => "爱情",
            "animation" => "动画",
            "documentary" or "纪录片" => "纪录",
            "war" or "war & politics" => "战争",
            "horror" => "恐怖",
            "history" => "历史",
            "family" => "家庭",
            _ => t
        };
    }

    private static readonly Dictionary<string, string> GenreShelfTitleMap = new(StringComparer.OrdinalIgnoreCase)
    {
        ["科幻"] = "科幻佳作",
        ["悬疑"] = "悬疑烧脑",
        ["奇幻"] = "奇幻玄幻",
        ["玄幻"] = "奇幻玄幻",
        ["动作"] = "动作冒险",
        ["犯罪"] = "犯罪剧情",
        ["惊悚"] = "惊悚震撼",
        ["剧情"] = "口碑剧情",
        ["喜剧"] = "轻松喜剧",
        ["爱情"] = "浪漫爱情",
        ["冒险"] = "史诗冒险",
        ["战争"] = "经典战争",
        ["历史"] = "历史风云",
        ["灾难"] = "震撼灾难"
    };

    private static bool MatchesExactAny(List<string> items, string needle)
    {
        if (items.Count == 0 || string.IsNullOrWhiteSpace(needle)) return false;
        var clean = needle.Trim();
        foreach (var item in items)
        {
            if (string.Equals(item.Trim(), clean, StringComparison.OrdinalIgnoreCase)) return true;
        }
        return false;
    }

    private static bool MatchesContainsAny(List<string> items, string needle)
    {
        if (items.Count == 0 || string.IsNullOrWhiteSpace(needle)) return false;
        foreach (var item in items)
        {
            if (item.Contains(needle, StringComparison.OrdinalIgnoreCase)) return true;
        }
        return false;
    }

    private static bool MatchesAnyGenre(List<string> workGenres, string[] aliases)
    {
        if (workGenres.Count == 0 || aliases.Length == 0) return false;
        foreach (var g in workGenres)
        {
            var gl = g.Trim().ToLowerInvariant();
            foreach (var a in aliases)
            {
                if (gl == a || gl.Contains(a, StringComparison.OrdinalIgnoreCase)) return true;
            }
        }
        return false;
    }

    [HttpGet("{id:int}")]
    public async Task<IActionResult> GetWorkDetail(int id, CancellationToken ct)
    {
        var uid = GetUserId();
        var admin = IsAdmin();

        var work = await _db.VideoWorks
            .AsNoTracking()
            .Include(w => w.Seasons)
            .Include(w => w.ExternalIds)
            .Include(w => w.Ratings)
            .Include(w => w.FileLinks).ThenInclude(l => l.MediaFile).ThenInclude(m => m!.ScanSource)
            .FirstOrDefaultAsync(w => w.Id == id, ct);
        if (work == null) return NotFound();

        var seasonNumberById = work.Seasons.ToDictionary(s => s.Id, s => s.SeasonNumber);
        var accessibleLinks = work.FileLinks
            .Where(l => l.MediaFile != null && !l.MediaFile.IsDeleted &&
                (admin || l.MediaFile.ScanSource == null || l.MediaFile.ScanSource.UserId == null || l.MediaFile.ScanSource.UserId == uid))
            .OrderBy(l => l.SeasonId.HasValue && seasonNumberById.TryGetValue(l.SeasonId.Value, out var sn) ? sn : int.MaxValue)
            .ThenBy(l => l.EpisodeStart ?? int.MaxValue)
            .ThenByDescending(l => l.IsPrimaryVersion)
            .ThenBy(l => l.MediaFile?.FilePath ?? string.Empty, StringComparer.OrdinalIgnoreCase)
            .Select(l => new
            {
                l.Id,
                l.MediaFileId,
                l.SeasonId,
                SeasonNumber = l.SeasonId.HasValue && seasonNumberById.TryGetValue(l.SeasonId.Value, out var sn) ? (int?)sn : null,
                l.EpisodeStart,
                l.EpisodeEnd,
                l.VersionLabel,
                l.ResolutionTag,
                l.HdrTag,
                l.IsPrimaryVersion,
                Title = l.MediaFile?.Title,
                FileName = l.MediaFile?.FilePath != null ? Path.GetFileName(l.MediaFile.FilePath) : null,
                FilePath = l.MediaFile?.FilePath,
                SizeBytes = l.MediaFile?.SizeBytes,
                DurationSeconds = l.MediaFile != null && l.MediaFile.Duration > TimeSpan.Zero ? (double?)l.MediaFile.Duration.TotalSeconds : null,
                VideoCodec = l.MediaFile?.VideoCodec,
                AudioCodec = l.MediaFile?.AudioCodec,
                Width = l.MediaFile?.Width,
                Height = l.MediaFile?.Height,
                ParentPath = l.MediaFile?.ParentPath,
                ScanSourceId = l.MediaFile?.ScanSourceId
            })
            .ToList();

        if (!admin && work.FileLinks.Count > 0 && accessibleLinks.Count == 0)
        {
            return Forbid();
        }

        var artworks = await _db.MediaArtworkAssets
            .AsNoTracking()
            .Where(a => a.OwnerType == "work" && a.OwnerKey == $"work:{id}")
            .ToListAsync(ct);

        return Ok(new
        {
            work.Id,
            work.WorkType,
            work.Title,
            work.OriginalTitle,
            work.ReleaseYear,
            work.RuntimeMinutes,
            work.SeasonCount,
            work.EpisodeCount,
            Genres = SafeDeserializeList(work.GenresJson),
            Countries = SafeDeserializeList(work.CountriesJson),
            Languages = SafeDeserializeList(work.LanguagesJson),
            work.Summary,
            Directors = SafeDeserializeList(work.DirectorsJson),
            Actors = SafeDeserializeList(work.ActorsJson),
            work.MatchStatus,
            work.MatchConfidence,
            work.MatchMethod,
            work.IsManualLocked,
            work.IsDegradedMetadata,
            work.CompositeScore,
            Seasons = work.Seasons
                .OrderBy(s => s.SeasonNumber)
                .Select(s => new { s.Id, s.SeasonNumber, s.Title, s.ReleaseYear, s.EpisodeCount }),
            ExternalIds = work.ExternalIds.Select(e => new { e.Provider, e.ExternalId, e.SeasonNumber, e.CanonicalUrl }),
            Ratings = work.Ratings.Select(r => new { r.Provider, r.Score, r.MaxScore, r.VoteCount, r.SeasonNumber, r.EpisodeNumber, r.ObservedAt }),
            Artworks = artworks.Select(a => new { a.ImageType, a.SourceKind, Url = BuildProxiedArtworkUrl(a.SourceUrl), a.VersionTag }),
            FileLinks = accessibleLinks
        });
    }

    /// <summary>
    /// Safe artwork proxy forwarding through the LAN-only MediaMetadataGateway /v1/images/proxy
    /// so public mobile/web clients never need direct access to port 8095.
    /// </summary>
    [HttpGet("artwork/proxy")]
    public async Task<IActionResult> ProxyArtwork([FromQuery] string url, CancellationToken ct)
    {
        if (string.IsNullOrWhiteSpace(url) || !url.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
        {
            return BadRequest(new { error = "invalid_url" });
        }

        try
        {
            var client = _httpClientFactory.CreateClient();
            client.Timeout = TimeSpan.FromSeconds(15);
            var target = $"{_gateway.BaseUrl}/v1/images/proxy?url={Uri.EscapeDataString(url)}";
            using var req = new HttpRequestMessage(HttpMethod.Get, target);
            if (Request.Headers.TryGetValue("If-None-Match", out var etag))
            {
                req.Headers.TryAddWithoutValidation("If-None-Match", etag.ToString());
            }

            var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct);
            if (resp.StatusCode == System.Net.HttpStatusCode.NotModified)
            {
                resp.Dispose();
                return StatusCode(304);
            }
            if (!resp.IsSuccessStatusCode)
            {
                var status = (int)resp.StatusCode;
                resp.Dispose();
                return StatusCode(status);
            }

            if (resp.Headers.ETag != null)
            {
                Response.Headers["ETag"] = resp.Headers.ETag.ToString();
            }
            Response.Headers["Cache-Control"] = "public, max-age=604800";
            var contentType = resp.Content.Headers.ContentType?.ToString() ?? "image/webp";
            var stream = await resp.Content.ReadAsStreamAsync(ct);
            Response.RegisterForDispose(resp);
            return File(stream, contentType);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Artwork proxy failed for url");
            return StatusCode(502);
        }
    }

    public record GatewaySearchRequest(string Query, int? Year = null, string? MediaType = "any", int Limit = 5, bool Refresh = false);

    [Authorize(Roles = "Admin")]
    [HttpPost("admin/gateway-search")]
    public async Task<IActionResult> AdminGatewaySearch([FromBody] GatewaySearchRequest req, CancellationToken ct)
    {
        if (req == null || string.IsNullOrWhiteSpace(req.Query)) return BadRequest(new { error = "query_required" });
        try
        {
            var res = await _gateway.SearchVideosAsync(req.Query, req.Year, req.MediaType ?? "any", req.Limit, req.Refresh, ct);
            return Ok(res);
        }
        catch (MetadataGatewayException ex)
        {
            return StatusCode((int)ex.StatusCode, new { error = ex.ErrorCode, message = ex.Message });
        }
    }

    public record MatchWorkRequest(
        int? WorkId = null,
        string? ImdbId = null,
        int? TmdbId = null,
        string? DoubanId = null,
        string? MediaType = null,
        int? SeasonNumber = null,
        List<int>? MediaFileIds = null,
        bool Lock = true,
        bool Refresh = false);

    [Authorize(Roles = "Admin")]
    [HttpPost("admin/match")]
    public async Task<IActionResult> AdminMatchWork([FromBody] MatchWorkRequest req, CancellationToken ct)
    {
        if (req == null) return BadRequest();
        try
        {
            var work = await _metadataService.BindAndSyncFromGatewayAsync(
                existingWorkId: req.WorkId,
                imdbId: req.ImdbId,
                tmdbId: req.TmdbId,
                doubanId: req.DoubanId,
                mediaType: req.MediaType,
                seasonNumber: req.SeasonNumber,
                mediaFileIds: req.MediaFileIds,
                isManualLock: req.Lock,
                matchedBy: "admin",
                matchMethod: "manual_bind",
                confidence: 1.0,
                refresh: req.Refresh,
                ct: ct);
            return Ok(new { work.Id, work.Title, work.MatchStatus, work.IsManualLocked, work.CompositeScore, work.IsDegradedMetadata });
        }
        catch (MetadataGatewayException ex)
        {
            return StatusCode((int)ex.StatusCode, new { error = ex.ErrorCode, message = ex.Message });
        }
    }

    public record RefreshRatingsRequest(List<int> WorkIds, bool IncludeDouban = true, bool IncludeTmdb = true, bool Refresh = false);

    [Authorize(Roles = "Admin")]
    [HttpPost("admin/refresh-ratings")]
    public async Task<IActionResult> AdminRefreshRatings([FromBody] RefreshRatingsRequest req, CancellationToken ct)
    {
        if (req == null || req.WorkIds.Count == 0) return BadRequest(new { error = "work_ids_required" });
        try
        {
            var count = await _metadataService.RefreshRatingsBatchAsync(req.WorkIds, req.IncludeDouban, req.IncludeTmdb, req.Refresh, ct);
            return Ok(new { updatedCount = count });
        }
        catch (MetadataGatewayException ex)
        {
            return StatusCode((int)ex.StatusCode, new { error = ex.ErrorCode, message = ex.Message });
        }
    }

    public record ImportBatchRequest(List<VideoWorkImportItem> Works, bool DryRun = false, int DelayMs = 350);

    [Authorize(Roles = "Admin")]
    [HttpPost("admin/import-batch")]
    public async Task<IActionResult> AdminImportBatch([FromBody] ImportBatchRequest req, CancellationToken ct)
    {
        if (req == null || req.Works == null || req.Works.Count == 0)
            return BadRequest(new { error = "works_required" });
        if (req.Works.Count > 500)
            return BadRequest(new { error = "batch_too_large", message = "Max 500 works per import request" });

        var result = await _metadataService.ImportBatchAsync(req.Works, req.DryRun, req.DelayMs, ct);
        return Ok(result);
    }

    public record ArtworkLookupRequest(List<int> MediaFileIds);

    /// <summary>
    /// Batch lookup of linked VideoWork artwork (poster/backdrop) for given MediaFile IDs
    /// so Continue Watching and Recent Videos cards display real artwork instead of generic placeholders.
    /// </summary>
    [HttpPost("artwork-map")]
    public async Task<IActionResult> LookupArtworkMap([FromBody] ArtworkLookupRequest req, CancellationToken ct)
    {
        if (req == null || req.MediaFileIds == null || req.MediaFileIds.Count == 0)
        {
            return Ok(new { items = Array.Empty<object>() });
        }

        var ids = req.MediaFileIds.Where(id => id > 0).Distinct().Take(200).ToList();
        if (ids.Count == 0)
        {
            return Ok(new { items = Array.Empty<object>() });
        }

        var uid = GetUserId();
        var admin = IsAdmin();

        var links = await _db.VideoWorkFileLinks
            .AsNoTracking()
            .Where(l => ids.Contains(l.MediaFileId) &&
                l.MediaFile != null && !l.MediaFile.IsDeleted &&
                (admin || l.MediaFile.ScanSource == null || l.MediaFile.ScanSource.UserId == null || l.MediaFile.ScanSource.UserId == uid))
            .Select(l => new
            {
                l.MediaFileId,
                l.VideoWorkId,
                WorkTitle = l.VideoWork != null ? l.VideoWork.Title : null,
                l.IsPrimaryVersion
            })
            .ToListAsync(ct);

        if (links.Count == 0)
        {
            return Ok(new { items = Array.Empty<object>() });
        }

        var selectedLinks = links
            .GroupBy(l => l.MediaFileId)
            .Select(g => g.OrderByDescending(x => x.IsPrimaryVersion).First())
            .ToList();

        var ownerKeys = selectedLinks.Select(l => $"work:{l.VideoWorkId}").Distinct().ToList();
        var artworks = await _db.MediaArtworkAssets
            .AsNoTracking()
            .Where(a => a.OwnerType == "work" && ownerKeys.Contains(a.OwnerKey) &&
                (a.ImageType == "POSTER" || a.ImageType == "BACKDROP"))
            .ToListAsync(ct);
        var artByKey = artworks.GroupBy(a => a.OwnerKey).ToDictionary(g => g.Key, g => g.ToList());

        var items = selectedLinks.Select(l =>
        {
            artByKey.TryGetValue($"work:{l.VideoWorkId}", out var arts);
            var poster = arts?.FirstOrDefault(a => a.ImageType == "POSTER");
            var backdrop = arts?.FirstOrDefault(a => a.ImageType == "BACKDROP");
            return new
            {
                l.MediaFileId,
                WorkId = l.VideoWorkId,
                l.WorkTitle,
                PosterUrl = BuildProxiedArtworkUrl(poster?.SourceUrl),
                BackdropUrl = BuildProxiedArtworkUrl(backdrop?.SourceUrl)
            };
        }).ToList();

        return Ok(new { items });
    }

    private static string? BuildProxiedArtworkUrl(string? sourceUrl) =>
        string.IsNullOrWhiteSpace(sourceUrl) ? null : $"/api/video-works/artwork/proxy?url={Uri.EscapeDataString(sourceUrl)}";

    private static List<string> SafeDeserializeList(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return new();
        try { return JsonSerializer.Deserialize<List<string>>(json) ?? new(); }
        catch { return new(); }
    }
}
