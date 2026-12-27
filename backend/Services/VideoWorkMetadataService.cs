using System.Text.Json;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services;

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

        // Link physical MediaFiles if provided (many-to-many)
        if (mediaFileIds != null && mediaFileIds.Count > 0)
        {
            var validIds = await _db.MediaFiles
                .AsNoTracking()
                .Where(m => mediaFileIds.Contains(m.Id) && !m.IsDeleted)
                .Select(m => m.Id)
                .ToListAsync(ct);

            foreach (var mfId in validIds)
            {
                if (work.FileLinks.All(l => l.MediaFileId != mfId))
                {
                    work.FileLinks.Add(new VideoWorkFileLink
                    {
                        VideoWorkId = work.Id,
                        MediaFileId = mfId,
                        IsPrimaryVersion = work.FileLinks.Count == 0,
                        IsManualLocked = isManualLock,
                        CreatedAt = now
                    });
                }
            }
        }

        await _db.SaveChangesAsync(ct);
        _logger.LogInformation(
            "Synced VideoWork #{WorkId} ({Title}, isNew={IsNew}, degraded={Degraded}, ratings={Ratings})",
            work.Id, work.Title, isNew, degraded, work.Ratings.Count);
        return work;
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
