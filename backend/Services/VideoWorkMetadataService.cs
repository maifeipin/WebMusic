using System.Text.Json;
using System.Text.RegularExpressions;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services;

public record VideoWorkImportItem(
    string? Title = null,
    string? ImdbId = null,
    int? TmdbId = null,
    string? DoubanId = null,
    string? MediaType = null,
    string? WorkType = null,
    int? SeasonNumber = null,
    List<int>? MediaFileIds = null,
    double? Confidence = null,
    bool Lock = true,
    string? MatchMethod = null,
    bool Refresh = false);

public record VideoWorkImportItemResult(
    string? InputTitle,
    int? WorkId,
    string? Title,
    string Status,
    int LinkedFiles,
    bool Degraded,
    string? Error = null);

public record VideoWorkImportBatchResult(
    bool DryRun,
    int Total,
    int Succeeded,
    int Failed,
    int Skipped,
    int TotalLinkedFiles,
    List<VideoWorkImportItemResult> Items);

/// <summary>
/// Orchestrates integration between WebMusic's independent VideoWork domain tables and AI B's
/// standalone MediaMetadataGateway (frozen contract v0.1.0).
///
/// Guarantees:
/// - Internal stable workId (never keyed by TMDB/IMDb/Douban ID).
/// - Strict respect for IsManualLocked: automated sync never overwrites manual admin binds.
/// - Degraded-aware refresh TTL: complete metadata = 30 days, degraded partial = 24 hours.
/// - Preserves seasonNumber isolation for Douban per-season IDs & ratings.
/// </summary>
public class VideoWorkMetadataService
{
    private static readonly TimeSpan FullMetadataRefreshTtl = TimeSpan.FromDays(30);
    private static readonly TimeSpan DegradedMetadataRefreshTtl = TimeSpan.FromHours(24);
    private static readonly TimeSpan RatingRefreshTtl = TimeSpan.FromDays(7);

    private readonly AppDbContext _db;
    private readonly IMetadataGatewayClient _gateway;
    private readonly ILogger<VideoWorkMetadataService> _logger;

    public VideoWorkMetadataService(
        AppDbContext db,
        IMetadataGatewayClient gateway,
        ILogger<VideoWorkMetadataService> logger)
    {
        _db = db;
        _gateway = gateway;
        _logger = logger;
    }

    public async Task<VideoWork> BindAndSyncFromGatewayAsync(
        int? existingWorkId,
        string? imdbId,
        int? tmdbId,
        string? doubanId,
        string? mediaType,
        int? seasonNumber,
        IReadOnlyCollection<int>? mediaFileIds,
        bool isManualLock,
        string matchedBy,
        string matchMethod,
        double? confidence,
        bool refresh = false,
        CancellationToken ct = default)
    {
        var meta = await _gateway.GetVideoMetadataAsync(
            imdbId: imdbId,
            tmdbId: tmdbId,
            doubanId: doubanId,
            mediaType: mediaType,
            seasonNumber: seasonNumber,
            refresh: refresh,
            ct: ct);

        VideoWork? work = null;
        if (existingWorkId.HasValue && existingWorkId.Value > 0)
        {
            work = await _db.VideoWorks
                .Include(w => w.ExternalIds)
                .Include(w => w.Ratings)
                .Include(w => w.FileLinks)
                .FirstOrDefaultAsync(w => w.Id == existingWorkId.Value, ct);
        }

        if (work == null && (!string.IsNullOrWhiteSpace(meta.ExternalIds.ImdbId) || meta.ExternalIds.TmdbId.HasValue))
        {
            var matchedId = await _db.VideoWorkExternalIds
                .AsNoTracking()
                .Where(e => e.SeasonNumber == null &&
                    ((meta.ExternalIds.ImdbId != null && e.Provider == "imdb" && e.ExternalId == meta.ExternalIds.ImdbId) ||
                     (meta.ExternalIds.TmdbId.HasValue && e.Provider == "tmdb" && e.ExternalId == meta.ExternalIds.TmdbId.Value.ToString())))
                .Select(e => (int?)e.VideoWorkId)
                .FirstOrDefaultAsync(ct);

            if (matchedId.HasValue)
            {
                work = await _db.VideoWorks
                    .Include(w => w.ExternalIds)
                    .Include(w => w.Ratings)
                    .Include(w => w.FileLinks)
                    .FirstOrDefaultAsync(w => w.Id == matchedId.Value, ct);
            }
        }

        var now = DateTime.UtcNow;
        var isNew = work == null;
        if (work == null)
        {
            work = new VideoWork
            {
                CreatedAt = now
            };
            _db.VideoWorks.Add(work);
        }

        // Respect manual lock: only an explicit manual operation may alter a locked work's identity.
        if (!work.IsManualLocked || isManualLock)
        {
            work.WorkType = NormalizeWorkType(meta.WorkType, meta.MediaType);
            work.Title = string.IsNullOrWhiteSpace(meta.Title) ? (meta.OriginalTitle ?? work.Title) : meta.Title.Trim();
            work.OriginalTitle = meta.OriginalTitle?.Trim();
            work.SortTitle = work.Title.ToLowerInvariant();
            work.ReleaseYear = meta.ReleaseYear;
            work.RuntimeMinutes = meta.RuntimeMinutes;
            work.SeasonCount = meta.SeasonCount;
            work.EpisodeCount = meta.EpisodeCount;
            work.GenresJson = JsonSerializer.Serialize(meta.Genres);
            work.CountriesJson = JsonSerializer.Serialize(meta.Countries);
            work.LanguagesJson = JsonSerializer.Serialize(meta.Languages);
            work.Summary = meta.Summary;
            work.DirectorsJson = JsonSerializer.Serialize(meta.Directors);
            work.ActorsJson = JsonSerializer.Serialize(meta.Actors);

            work.IsManualLocked = isManualLock || work.IsManualLocked;
            work.MatchStatus = work.IsManualLocked ? "manual_locked" : "auto_matched";
            work.MatchMethod = matchMethod;
            work.MatchedBy = matchedBy;
            work.MatchConfidence = confidence ?? 1.0;
        }

        var degraded = meta.Meta?.Degraded ?? false;
        work.IsDegradedMetadata = degraded;
        work.LastMetadataSyncAt = now;
        work.MetadataRefreshAfter = now + (degraded ? DegradedMetadataRefreshTtl : FullMetadataRefreshTtl);
        work.UpdatedAt = now;

        await _db.SaveChangesAsync(ct);

        // Upsert external IDs (whole work or specific seasonNumber)
        UpsertExternalId(work, "imdb", meta.ExternalIds.ImdbId, meta.CanonicalUrls?.GetValueOrDefault("imdb"), null, now);
        UpsertExternalId(work, "tmdb", meta.ExternalIds.TmdbId?.ToString(), meta.CanonicalUrls?.GetValueOrDefault("tmdb"), null, now);
        UpsertExternalId(work, "tvdb", meta.ExternalIds.TvdbId, meta.CanonicalUrls?.GetValueOrDefault("tvdb"), null, now);
        UpsertExternalId(work, "douban", meta.ExternalIds.DoubanId, meta.CanonicalUrls?.GetValueOrDefault("douban"), seasonNumber, now);

        // Upsert structured multi-platform ratings & sync denormalized sort columns
        foreach (var r in meta.Ratings)
        {
            UpsertRating(work, r, now);
        }
        RecomputeDenormalizedRatings(work);

        // Upsert artworks (POSTER / BACKDROP / LOGO)
        await UpsertArtworksAsync(work.Id, meta.Artworks, now, ct);

        // Link physical MediaFiles if provided (many-to-many, auto-deriving resolution/HDR/season/episode tags)
        if (mediaFileIds != null && mediaFileIds.Count > 0)
        {
            var distinctIds = mediaFileIds.Where(id => id > 0).Distinct().ToList();
            var validFiles = await _db.MediaFiles
                .AsNoTracking()
                .Where(m => distinctIds.Contains(m.Id) && !m.IsDeleted)
                .Select(m => new MediaFileLinkSource(
                    m.Id, m.Title, m.FilePath, m.Width, m.Height, m.VideoCodec, m.AudioCodec, m.SizeBytes))
                .ToListAsync(ct);

            var existingSeasons = await _db.VideoWorkSeasons
                .Where(s => s.VideoWorkId == work.Id)
                .ToListAsync(ct);
            var seasonsByNum = existingSeasons.ToDictionary(s => s.SeasonNumber);
            var isEpisodic = work.WorkType is "tv" or "documentary" or "anime";

            foreach (var mf in validFiles.OrderBy(f => f.FilePath, StringComparer.OrdinalIgnoreCase))
            {
                var hints = DeriveFileLinkHints(mf, isEpisodic, seasonNumber);
                int? resolvedSeasonId = null;
                if (isEpisodic && hints.SeasonNumber.HasValue)
                {
                    if (!seasonsByNum.TryGetValue(hints.SeasonNumber.Value, out var seasonRow))
                    {
                        seasonRow = new VideoWorkSeason
                        {
                            VideoWorkId = work.Id,
                            SeasonNumber = hints.SeasonNumber.Value,
                            Title = hints.SeasonNumber.Value == 0 ? "特别篇" : $"第 {hints.SeasonNumber.Value} 季",
                            UpdatedAt = now
                        };
                        _db.VideoWorkSeasons.Add(seasonRow);
                        await _db.SaveChangesAsync(ct);
                        seasonsByNum[hints.SeasonNumber.Value] = seasonRow;
                    }
                    resolvedSeasonId = seasonRow.Id;
                }

                var existingLink = work.FileLinks.FirstOrDefault(l => l.MediaFileId == mf.Id);
                if (existingLink == null)
                {
                    work.FileLinks.Add(new VideoWorkFileLink
                    {
                        VideoWorkId = work.Id,
                        SeasonId = resolvedSeasonId,
                        MediaFileId = mf.Id,
                        EpisodeStart = hints.EpisodeStart,
                        EpisodeEnd = hints.EpisodeEnd,
                        VersionLabel = hints.VersionLabel,
                        ResolutionTag = hints.ResolutionTag,
                        HdrTag = hints.HdrTag,
                        IsPrimaryVersion = work.FileLinks.Count == 0,
                        IsManualLocked = isManualLock,
                        CreatedAt = now
                    });
                }
                else
                {
                    if (!existingLink.SeasonId.HasValue && resolvedSeasonId.HasValue) existingLink.SeasonId = resolvedSeasonId;
                    if (!existingLink.EpisodeStart.HasValue && hints.EpisodeStart.HasValue) existingLink.EpisodeStart = hints.EpisodeStart;
                    if (!existingLink.EpisodeEnd.HasValue && hints.EpisodeEnd.HasValue) existingLink.EpisodeEnd = hints.EpisodeEnd;
                    if (string.IsNullOrWhiteSpace(existingLink.ResolutionTag)) existingLink.ResolutionTag = hints.ResolutionTag;
                    if (string.IsNullOrWhiteSpace(existingLink.HdrTag)) existingLink.HdrTag = hints.HdrTag;
                    if (string.IsNullOrWhiteSpace(existingLink.VersionLabel)) existingLink.VersionLabel = hints.VersionLabel;
                }
            }
        }

        await _db.SaveChangesAsync(ct);
        _logger.LogInformation(
            "Synced VideoWork #{WorkId} ({Title}, isNew={IsNew}, degraded={Degraded}, ratings={Ratings}, links={Links})",
            work.Id, work.Title, isNew, degraded, work.Ratings.Count, work.FileLinks.Count);
        return work;
    }

    public async Task<VideoWorkImportBatchResult> ImportBatchAsync(
        IReadOnlyList<VideoWorkImportItem> items,
        bool dryRun = false,
        int delayMs = 350,
        CancellationToken ct = default)
    {
        var results = new List<VideoWorkImportItemResult>(items.Count);
        var succeeded = 0;
        var failed = 0;
        var skipped = 0;
        var totalLinked = 0;
        var safeDelayMs = Math.Clamp(delayMs, 0, 5000);

        for (var i = 0; i < items.Count; i++)
        {
            ct.ThrowIfCancellationRequested();
            var item = items[i];
            if (string.IsNullOrWhiteSpace(item.ImdbId) && !item.TmdbId.HasValue && string.IsNullOrWhiteSpace(item.DoubanId))
            {
                skipped++;
                results.Add(new VideoWorkImportItemResult(item.Title, null, null, "skipped_no_id", 0, false, "Missing imdbId/tmdbId/doubanId"));
                continue;
            }

            if (dryRun)
            {
                var validCount = item.MediaFileIds is { Count: > 0 }
                    ? await _db.MediaFiles.AsNoTracking().CountAsync(m => item.MediaFileIds.Contains(m.Id) && !m.IsDeleted, ct)
                    : 0;
                succeeded++;
                totalLinked += validCount;
                results.Add(new VideoWorkImportItemResult(item.Title, null, item.Title, "dry_run_ok", validCount, false));
                continue;
            }

            try
            {
                var mediaType = !string.IsNullOrWhiteSpace(item.MediaType)
                    ? item.MediaType
                    : (string.Equals(item.WorkType, "tv", StringComparison.OrdinalIgnoreCase) ||
                       string.Equals(item.WorkType, "documentary", StringComparison.OrdinalIgnoreCase) ||
                       string.Equals(item.WorkType, "anime", StringComparison.OrdinalIgnoreCase) ? "tv" : "movie");

                var work = await BindAndSyncFromGatewayAsync(
                    existingWorkId: null,
                    imdbId: item.ImdbId,
                    tmdbId: item.TmdbId,
                    doubanId: item.DoubanId,
                    mediaType: mediaType,
                    seasonNumber: item.SeasonNumber,
                    mediaFileIds: item.MediaFileIds,
                    isManualLock: item.Lock,
                    matchedBy: "seed_import",
                    matchMethod: string.IsNullOrWhiteSpace(item.MatchMethod) ? "batch_import" : item.MatchMethod,
                    confidence: item.Confidence ?? 0.95,
                    refresh: item.Refresh,
                    ct: ct);

                var linked = work.FileLinks.Count;
                succeeded++;
                totalLinked += linked;
                results.Add(new VideoWorkImportItemResult(item.Title, work.Id, work.Title, "ok", linked, work.IsDegradedMetadata));
            }
            catch (Exception ex)
            {
                failed++;
                _logger.LogWarning(ex, "Batch import failed for {Title} (imdb={Imdb}, tmdb={Tmdb}, douban={Douban})",
                    item.Title, item.ImdbId, item.TmdbId, item.DoubanId);
                results.Add(new VideoWorkImportItemResult(item.Title, null, null, "failed", 0, false, ex.Message));
            }

            if (safeDelayMs > 0 && i + 1 < items.Count)
            {
                await Task.Delay(safeDelayMs, ct);
            }
        }

        return new VideoWorkImportBatchResult(dryRun, items.Count, succeeded, failed, skipped, totalLinked, results);
    }

    internal sealed record MediaFileLinkSource(
        int Id,
        string Title,
        string FilePath,
        int? Width,
        int? Height,
        string? VideoCodec,
        string? AudioCodec,
        long SizeBytes);

    internal sealed record FileLinkHints(
        int? SeasonNumber,
        int? EpisodeStart,
        int? EpisodeEnd,
        string? ResolutionTag,
        string? HdrTag,
        string? VersionLabel);

    private static readonly Regex SeasonEpisodeRegex = new(@"(?i)(?:^|[^a-z0-9])S(\d{1,2})\s*E(\d{1,4})(?:\s*[-~]\s*E?(\d{1,4}))?", RegexOptions.Compiled);
    private static readonly Regex EpisodeOnlyRegex = new(@"(?i)(?:^|[^a-z0-9])EP?(\d{1,4})(?:[^0-9]|$)", RegexOptions.Compiled);
    private static readonly Regex ChineseEpisodeRegex = new(@"第\s*(\d{1,4})\s*[集话期]", RegexOptions.Compiled);
    private static readonly Regex SeasonFolderRegex = new(@"(?i)(?:^|[\\/\s._-])(?:S(\d{1,2})|Season\s*(\d{1,2}))(?:$|[\\/\s._-])", RegexOptions.Compiled);
    private static readonly Regex TrailingDigitsEpisodeRegex = new(@"(?:^|[\s._\-【\[（(])(\d{1,3})(?:\s*(?:v\d|x264|x265|hevc|1080p|2160p|720p|web|bdrip))", RegexOptions.Compiled | RegexOptions.IgnoreCase);

    internal static FileLinkHints DeriveFileLinkHints(MediaFileLinkSource mf, bool isEpisodic, int? fallbackSeasonNumber)
    {
        var fileName = Path.GetFileNameWithoutExtension(mf.FilePath ?? string.Empty);
        var hay = $"{mf.FilePath} {mf.Title}";
        var lower = hay.ToLowerInvariant();

        string? res = mf.Height switch
        {
            >= 1900 => "4K",
            >= 900 => "1080P",
            >= 600 => "720P",
            >= 400 => "480P",
            _ => mf.Width switch
            {
                >= 3200 => "4K",
                >= 1700 => "1080P",
                >= 1100 => "720P",
                _ => null
            }
        };
        if (res == null)
        {
            if (lower.Contains("2160p") || lower.Contains("4k") || lower.Contains("uhd")) res = "4K";
            else if (lower.Contains("1080p") || lower.Contains("1080i")) res = "1080P";
            else if (lower.Contains("720p")) res = "720P";
        }

        string? hdr = null;
        if (lower.Contains("dovi") || Regex.IsMatch(hay, @"(?i)(?:^|[^a-z0-9])DV(?:[^a-z0-9]|$)") || lower.Contains("dolby vision") || lower.Contains("dolby.vision"))
            hdr = "DV";
        else if (lower.Contains("hdr10+"))
            hdr = "HDR10+";
        else if (lower.Contains("hdr10") || Regex.IsMatch(hay, @"(?i)(?:^|[^a-z0-9])HDR(?:[^a-z0-9]|$)"))
            hdr = "HDR10";

        int? seasonNum = fallbackSeasonNumber;
        int? epStart = null;
        int? epEnd = null;
        if (isEpisodic)
        {
            var se = SeasonEpisodeRegex.Match(fileName);
            if (!se.Success) se = SeasonEpisodeRegex.Match(mf.Title ?? string.Empty);
            if (se.Success)
            {
                seasonNum = int.TryParse(se.Groups[1].Value, out var s) ? s : seasonNum;
                epStart = int.TryParse(se.Groups[2].Value, out var e1) ? e1 : null;
                if (se.Groups[3].Success && int.TryParse(se.Groups[3].Value, out var e2) && e2 >= (epStart ?? 0))
                    epEnd = e2;
            }
            else
            {
                var ce = ChineseEpisodeRegex.Match(fileName);
                if (!ce.Success) ce = ChineseEpisodeRegex.Match(mf.Title ?? string.Empty);
                if (ce.Success && int.TryParse(ce.Groups[1].Value, out var e1))
                {
                    epStart = e1;
                }
                else
                {
                    var eo = EpisodeOnlyRegex.Match(fileName);
                    if (eo.Success && int.TryParse(eo.Groups[1].Value, out var e2))
                        epStart = e2;
                }

                if (!seasonNum.HasValue)
                {
                    var sf = SeasonFolderRegex.Match(mf.FilePath ?? string.Empty);
                    if (sf.Success)
                    {
                        var val = sf.Groups[1].Success ? sf.Groups[1].Value : sf.Groups[2].Value;
                        if (int.TryParse(val, out var parsedS)) seasonNum = parsedS;
                    }
                }
            }
        }

        var parts = new List<string>(4);
        if (!string.IsNullOrWhiteSpace(res)) parts.Add(res);
        if (!string.IsNullOrWhiteSpace(hdr)) parts.Add(hdr);
        if (!string.IsNullOrWhiteSpace(mf.VideoCodec))
        {
            var vc = mf.VideoCodec.Trim().ToUpperInvariant() switch
            {
                "HEVC" => "HEVC",
                "H265" => "HEVC",
                "H264" => "H.264",
                "AVC" => "H.264",
                "AV1" => "AV1",
                var other => other
            };
            parts.Add(vc);
        }
        else if (lower.Contains("hevc") || lower.Contains("x265") || lower.Contains("h.265") || lower.Contains("h265"))
        {
            parts.Add("HEVC");
        }
        else if (lower.Contains("x264") || lower.Contains("h.264") || lower.Contains("h264"))
        {
            parts.Add("H.264");
        }

        if (parts.Count == 0 && lower.Contains("bluray")) parts.Add("BluRay");
        else if (parts.Count == 0 && lower.Contains("remux")) parts.Add("REMUX");
        else if (parts.Count == 0 && lower.Contains("web-dl")) parts.Add("WEB-DL");

        if (mf.SizeBytes > 0)
        {
            var gb = mf.SizeBytes / (1024.0 * 1024.0 * 1024.0);
            if (gb >= 1.0) parts.Add($"{gb:F1}GB");
            else if (mf.SizeBytes >= 1024 * 1024) parts.Add($"{mf.SizeBytes / (1024.0 * 1024.0):F0}MB");
        }

        var versionLabel = parts.Count > 0 ? string.Join(" · ", parts) : null;
        return new FileLinkHints(seasonNum, epStart, epEnd, res, hdr, versionLabel);
    }

    public async Task<int> RefreshRatingsBatchAsync(IReadOnlyCollection<int> workIds, bool includeDouban = true, bool includeTmdb = true, bool refresh = false, CancellationToken ct = default)
    {
        if (workIds.Count == 0) return 0;

        var works = await _db.VideoWorks
            .Include(w => w.ExternalIds)
            .Include(w => w.Ratings)
            .Where(w => workIds.Contains(w.Id))
            .ToListAsync(ct);

        if (works.Count == 0) return 0;

        var reqItems = new List<GatewayBatchRatingRequestItem>();
        var workByKey = new Dictionary<string, VideoWork>(StringComparer.Ordinal);
        foreach (var w in works)
        {
            var imdb = w.ExternalIds.FirstOrDefault(e => e.Provider == "imdb" && e.SeasonNumber == null)?.ExternalId;
            var tmdbRaw = w.ExternalIds.FirstOrDefault(e => e.Provider == "tmdb" && e.SeasonNumber == null)?.ExternalId;
            int? tmdb = int.TryParse(tmdbRaw, out var parsed) ? parsed : null;
            var douban = w.ExternalIds.FirstOrDefault(e => e.Provider == "douban" && e.SeasonNumber == null)?.ExternalId;
            if (string.IsNullOrWhiteSpace(imdb) && !tmdb.HasValue && string.IsNullOrWhiteSpace(douban)) continue;

            var key = w.Id.ToString();
            workByKey[key] = w;
            reqItems.Add(new GatewayBatchRatingRequestItem
            {
                Key = key,
                ImdbId = imdb,
                TmdbId = tmdb,
                DoubanId = douban,
                MediaType = w.WorkType == "tv" ? "tv" : "movie"
            });
        }

        if (reqItems.Count == 0) return 0;

        var updatedCount = 0;
        var now = DateTime.UtcNow;
        foreach (var chunk in reqItems.Chunk(50))
        {
            var resp = await _gateway.GetBatchRatingsAsync(new GatewayBatchRatingRequest
            {
                Items = chunk.ToList(),
                IncludeDouban = includeDouban,
                IncludeTmdb = includeTmdb,
                Refresh = refresh
            }, ct);

            foreach (var item in resp.Items)
            {
                if (item.Key == null || !workByKey.TryGetValue(item.Key, out var work)) continue;
                foreach (var r in item.Ratings)
                {
                    UpsertRating(work, r, now);
                }
                RecomputeDenormalizedRatings(work);
                work.UpdatedAt = now;
                updatedCount++;
            }
        }

        await _db.SaveChangesAsync(ct);
        return updatedCount;
    }

    private static string NormalizeWorkType(string? workType, string? mediaType)
    {
        var raw = (workType ?? mediaType ?? "movie").Trim().ToLowerInvariant();
        return raw is "movie" or "tv" or "documentary" or "anime" ? raw : "movie";
    }

    private void UpsertExternalId(VideoWork work, string provider, string? externalId, string? canonicalUrl, int? seasonNumber, DateTime now)
    {
        if (string.IsNullOrWhiteSpace(externalId)) return;
        var trimmed = externalId.Trim();
        var existing = work.ExternalIds.FirstOrDefault(e =>
            string.Equals(e.Provider, provider, StringComparison.OrdinalIgnoreCase) &&
            e.SeasonNumber == seasonNumber);
        if (existing == null)
        {
            work.ExternalIds.Add(new VideoWorkExternalId
            {
                VideoWorkId = work.Id,
                Provider = provider.ToLowerInvariant(),
                ExternalId = trimmed,
                CanonicalUrl = canonicalUrl,
                SeasonNumber = seasonNumber,
                VerifiedAt = now
            });
        }
        else
        {
            existing.ExternalId = trimmed;
            if (!string.IsNullOrWhiteSpace(canonicalUrl)) existing.CanonicalUrl = canonicalUrl;
            existing.VerifiedAt = now;
        }
    }

    private static void UpsertRating(VideoWork work, GatewayRatingDto dto, DateTime now)
    {
        if (string.IsNullOrWhiteSpace(dto.Provider) || dto.Score <= 0) return;
        var provider = dto.Provider.Trim().ToLowerInvariant();
        var existing = work.Ratings.FirstOrDefault(r =>
            r.Provider == provider &&
            r.SeasonNumber == dto.SeasonNumber &&
            r.EpisodeNumber == dto.EpisodeNumber);

        var observedAt = now;
        if (!string.IsNullOrWhiteSpace(dto.ObservedAt) && DateTime.TryParse(dto.ObservedAt, out var parsedUtc))
        {
            observedAt = DateTime.SpecifyKind(parsedUtc, DateTimeKind.Utc);
        }

        if (existing == null)
        {
            work.Ratings.Add(new VideoWorkRating
            {
                VideoWorkId = work.Id,
                Provider = provider,
                SeasonNumber = dto.SeasonNumber,
                EpisodeNumber = dto.EpisodeNumber,
                Score = dto.Score,
                MaxScore = dto.MaxScore > 0 ? dto.MaxScore : 10.0,
                VoteCount = dto.VoteCount,
                Status = string.IsNullOrWhiteSpace(dto.Status) ? "ok" : dto.Status,
                ObservedAt = observedAt,
                RefreshAfter = now + RatingRefreshTtl
            });
        }
        else
        {
            existing.Score = dto.Score;
            existing.MaxScore = dto.MaxScore > 0 ? dto.MaxScore : 10.0;
            existing.VoteCount = dto.VoteCount;
            existing.Status = string.IsNullOrWhiteSpace(dto.Status) ? "ok" : dto.Status;
            existing.ObservedAt = observedAt;
            existing.RefreshAfter = now + RatingRefreshTtl;
        }
    }

    private static void RecomputeDenormalizedRatings(VideoWork work)
    {
        var wholeWork = work.Ratings.Where(r => r.SeasonNumber == null && r.EpisodeNumber == null).ToList();
        var douban = wholeWork.FirstOrDefault(r => r.Provider == "douban");
        var imdb = wholeWork.FirstOrDefault(r => r.Provider == "imdb");
        var tmdb = wholeWork.FirstOrDefault(r => r.Provider == "tmdb");

        work.DoubanScore = douban?.Score;
        work.DoubanVotes = douban?.VoteCount;
        work.ImdbScore = imdb?.Score;
        work.ImdbVotes = imdb?.VoteCount;
        work.TmdbScore = tmdb?.Score;
        work.TmdbVotes = tmdb?.VoteCount;

        var weighted = new List<(double Score, double Weight)>();
        if (douban != null) weighted.Add((douban.Score, 0.50));
        if (imdb != null) weighted.Add((imdb.Score, 0.35));
        if (tmdb != null) weighted.Add((tmdb.Score, 0.15));
        if (weighted.Count == 0)
        {
            work.CompositeScore = null;
        }
        else
        {
            var weightSum = weighted.Sum(x => x.Weight);
            work.CompositeScore = Math.Round(weighted.Sum(x => x.Score * x.Weight) / weightSum, 2);
        }
    }

    private async Task UpsertArtworksAsync(int workId, List<GatewayArtworkDto> artworks, DateTime now, CancellationToken ct)
    {
        if (artworks.Count == 0) return;
        var ownerKey = $"work:{workId}";
        var existing = await _db.MediaArtworkAssets
            .Where(a => a.OwnerType == "work" && a.OwnerKey == ownerKey)
            .ToListAsync(ct);

        var pickedByType = new Dictionary<string, GatewayArtworkDto>(StringComparer.OrdinalIgnoreCase);
        foreach (var art in artworks)
        {
            var type = art.ImageType.Trim().ToUpperInvariant();
            if (type is not ("POSTER" or "BACKDROP" or "LOGO")) continue;
            if (!pickedByType.ContainsKey(type) && !string.IsNullOrWhiteSpace(art.Url))
            {
                pickedByType[type] = art;
            }
        }

        foreach (var (type, art) in pickedByType)
        {
            var row = existing.FirstOrDefault(e => e.ImageType == type);
            if (row == null)
            {
                _db.MediaArtworkAssets.Add(new MediaArtworkAsset
                {
                    OwnerType = "work",
                    OwnerKey = ownerKey,
                    ImageType = type,
                    SourceKind = $"gateway_{art.Source.ToLowerInvariant()}",
                    SourceUrl = art.Url,
                    Width = art.Width,
                    Height = art.Height,
                    VersionTag = "v1",
                    UpdatedAt = now
                });
            }
            else if (row.SourceKind != "local_nas")
            {
                row.SourceUrl = art.Url;
                row.SourceKind = $"gateway_{art.Source.ToLowerInvariant()}";
                row.Width = art.Width;
                row.Height = art.Height;
                row.UpdatedAt = now;
            }
        }
    }
}
