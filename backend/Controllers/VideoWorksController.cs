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
    /// </summary>
    [HttpGet]
    public async Task<IActionResult> ListWorks(
        [FromQuery] string? workType = null,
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

        var query = _db.VideoWorks
            .AsNoTracking()
            .Include(w => w.Ratings)
            .Include(w => w.ExternalIds)
            .Where(w => w.MatchStatus != "ignored")
            .Where(w => admin || w.FileLinks.Any(l =>
                l.MediaFile != null && !l.MediaFile.IsDeleted &&
                (l.MediaFile.ScanSource == null || l.MediaFile.ScanSource.UserId == null || l.MediaFile.ScanSource.UserId == uid)));

        if (!string.IsNullOrWhiteSpace(workType) && !string.Equals(workType, "all", StringComparison.OrdinalIgnoreCase))
        {
            var wt = workType.Trim().ToLowerInvariant();
            query = query.Where(w => w.WorkType == wt);
        }
        if (year.HasValue && year.Value > 1880)
        {
            query = query.Where(w => w.ReleaseYear == year.Value);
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

        var total = await query.CountAsync(ct);
        var desc = !string.Equals(sortDirection, "asc", StringComparison.OrdinalIgnoreCase);

        query = (sortBy?.ToLowerInvariant()) switch
        {
            "douban" => desc ? query.OrderByDescending(w => w.DoubanScore ?? -1).ThenBy(w => w.Id) : query.OrderBy(w => w.DoubanScore ?? 99).ThenBy(w => w.Id),
            "imdb" => desc ? query.OrderByDescending(w => w.ImdbScore ?? -1).ThenBy(w => w.Id) : query.OrderBy(w => w.ImdbScore ?? 99).ThenBy(w => w.Id),
            "tmdb" => desc ? query.OrderByDescending(w => w.TmdbScore ?? -1).ThenBy(w => w.Id) : query.OrderBy(w => w.TmdbScore ?? 99).ThenBy(w => w.Id),
            "year" => desc ? query.OrderByDescending(w => w.ReleaseYear ?? 0).ThenBy(w => w.Id) : query.OrderBy(w => w.ReleaseYear ?? 9999).ThenBy(w => w.Id),
            "title" => desc ? query.OrderByDescending(w => w.SortTitle).ThenBy(w => w.Id) : query.OrderBy(w => w.SortTitle).ThenBy(w => w.Id),
            _ => desc ? query.OrderByDescending(w => w.CompositeScore ?? -1).ThenByDescending(w => w.ReleaseYear ?? 0).ThenBy(w => w.Id)
                      : query.OrderBy(w => w.CompositeScore ?? 99).ThenBy(w => w.Id)
        };

        var rows = await query.Skip((page - 1) * pageSize).Take(pageSize).ToListAsync(ct);
        var ownerKeys = rows.Select(w => $"work:{w.Id}").ToList();
        var artworks = await _db.MediaArtworkAssets
            .AsNoTracking()
            .Where(a => a.OwnerType == "work" && ownerKeys.Contains(a.OwnerKey))
            .ToListAsync(ct);
        var artByKey = artworks.GroupBy(a => a.OwnerKey).ToDictionary(g => g.Key, g => g.ToList());

        var items = rows.Select(w =>
        {
            artByKey.TryGetValue($"work:{w.Id}", out var arts);
            var poster = arts?.FirstOrDefault(a => a.ImageType == "POSTER");
            var backdrop = arts?.FirstOrDefault(a => a.ImageType == "BACKDROP");
            return new
            {
                w.Id,
                w.WorkType,
                w.Title,
                w.OriginalTitle,
                w.ReleaseYear,
                w.RuntimeMinutes,
                w.EpisodeCount,
                w.MatchStatus,
                w.IsManualLocked,
                w.DoubanScore,
                w.ImdbScore,
                w.TmdbScore,
                w.CompositeScore,
                PosterUrl = BuildProxiedArtworkUrl(poster?.SourceUrl),
                BackdropUrl = BuildProxiedArtworkUrl(backdrop?.SourceUrl),
                Ratings = w.Ratings.Select(r => new { r.Provider, r.Score, r.MaxScore, r.VoteCount, r.SeasonNumber, r.ObservedAt })
            };
        });

        return Ok(new { total, page, pageSize, items });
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

        var accessibleLinks = work.FileLinks
            .Where(l => l.MediaFile != null && !l.MediaFile.IsDeleted &&
                (admin || l.MediaFile.ScanSource == null || l.MediaFile.ScanSource.UserId == null || l.MediaFile.ScanSource.UserId == uid))
            .OrderBy(l => l.EpisodeStart ?? int.MaxValue)
            .ThenByDescending(l => l.IsPrimaryVersion)
            .Select(l => new
            {
                l.Id,
                l.MediaFileId,
                l.SeasonId,
                l.EpisodeStart,
                l.EpisodeEnd,
                l.VersionLabel,
                l.ResolutionTag,
                l.HdrTag,
                l.IsPrimaryVersion,
                Title = l.MediaFile?.Title,
                SizeBytes = l.MediaFile?.SizeBytes,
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

    private static string? BuildProxiedArtworkUrl(string? sourceUrl) =>
        string.IsNullOrWhiteSpace(sourceUrl) ? null : $"/api/video-works/artwork/proxy?url={Uri.EscapeDataString(sourceUrl)}";

    private static List<string> SafeDeserializeList(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return new();
        try { return JsonSerializer.Deserialize<List<string>>(json) ?? new(); }
        catch { return new(); }
    }
}
