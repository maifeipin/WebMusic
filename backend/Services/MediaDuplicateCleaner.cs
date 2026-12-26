using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services;

public record DedupeCandidateItem(
    int MediaFileId,
    string FilePath,
    string Title,
    string Artist,
    string Album,
    double DurationSeconds,
    long SizeBytes,
    double ApproxBitrateKbps,
    int KeepScore,
    bool IsProtected,
    string Reason
);

public record DedupeGroupItem(
    string Stage,
    string GroupKey,
    int GroupSize,
    int KeptId,
    List<DedupeCandidateItem> Members
);

public record DedupeReport(
    string Stage,
    int TotalFiles,
    int TotalGroups,
    int RemoveCount,
    int ProtectedSkipCount,
    List<DedupeGroupItem> Groups
);

public record DedupeApplyResult(
    int RemovedCount,
    string ReportSha256,
    string RollbackManifestPath,
    int PhysicalFilesDeleted = 0,
    int PhysicalFilesFailed = 0,
    IReadOnlyList<string>? PhysicalDeletionFailedPaths = null
);

/// <summary>
/// Five-stage duplicate cleaner (RFC v2 ON DELETE RESTRICT / MediaItemId safe).
/// All stages preserve logical MediaItems, user assets, and external signals:
/// before marking a duplicate physical file as <c>FileStatus = "Deleted"</c>
/// (with <c>IsDeleted = true</c>), any references on the loser are verified and
/// rebound to the kept <see cref="MediaFile"/> / <see cref="MediaItem"/> rather
/// than hard-deleting rows or cascade-deleting business data.
/// Stage 1 (byte-hash): identical ContentHash/FileHash — byte-identical files.
/// After DB commit, deletes the duplicate physical file via SMB when the winner's
/// physical file is confirmed present, while keeping the loser MediaFile row
/// status-tracked as <c>FileStatus = "Deleted"</c>.
/// Stage 2 (exact-metadata): identical Title+Artist+Album with duration cluster <= 3s.
/// Stage 3 (mbid): identical MusicBrainz RecordingId, conservative album constraint.
/// Stage 4 (fuzzy): normalized Title+Artist with 5s duration bucket — report only.
/// Stage 5 (low-quality-fuzzy): normalized Title with 5s duration bucket, drops only
/// sub-threshold KeepScore losers (default < 60). Designed to catch metadata-less
/// duplicates that the LLM semantic pipeline intentionally leaves untouched
/// (e.g. Artist=Unknown Artist / Album=Unknown Album). Status-delete only.
/// </summary>
public static class MediaDuplicateCleaner
{
    private const double ExactMetadataDurationToleranceSeconds = 3.0;
    private const double FuzzyDurationBucketSeconds = 5.0;
    public const int LowQualityFuzzyScoreThreshold = 60;

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = true
    };

    public static async Task<DedupeReport> RunDryRunAsync(
        AppDbContext db,
        string stage,
        CancellationToken cancellationToken = default)
    {
        Microsoft.EntityFrameworkCore.Storage.IDbContextTransaction? readOnlyTx = null;
        try
        {
            if (db.Database.IsNpgsql())
            {
                readOnlyTx = await db.Database.BeginTransactionAsync(System.Data.IsolationLevel.ReadCommitted, cancellationToken);
                await db.Database.ExecuteSqlRawAsync("SET TRANSACTION READ ONLY;", cancellationToken);
            }

            // Soft-deleted, status-Deleted, and pending discovery fast-registered files (nohash_discovery_*)
            // must NEVER participate in automatic hash/metadata/fuzzy deduplication or cleanup.
            var files = await db.MediaFiles
                .AsNoTracking()
                .Where(m => !m.IsDeleted &&
                            m.FileStatus != "Deleted" &&
                            (m.FileHash == null || !m.FileHash.StartsWith("nohash_discovery_")))
                .Select(m => new
                {
                    m.Id,
                    m.FilePath,
                    m.Title,
                    m.Artist,
                    m.Album,
                    m.Genre,
                    m.Year,
                    m.Duration,
                    m.SizeBytes,
                    m.CoverArt,
                    m.FileHash,
                    m.ContentHash,
                    m.AddedAt,
                    PlaylistCount = m.PlaylistSongs.Count,
                    FavoriteCount = m.Favorites.Count,
                    PlayCount = db.PlayHistories.Count(h => h.MediaFileId == m.Id),
                    HasIdentity = db.MediaIdentities.Any(i => i.MediaFileId == m.Id)
                })
                .ToListAsync(cancellationToken);

            var context = files
                .Select(f => new MediaFileScored(
                    f.Id,
                    f.FilePath,
                    f.Title ?? string.Empty,
                    f.Artist ?? string.Empty,
                    f.Album ?? string.Empty,
                    f.Genre ?? string.Empty,
                    f.Year,
                    f.Duration,
                    f.SizeBytes,
                    f.CoverArt,
                    !string.IsNullOrWhiteSpace(f.ContentHash) ? f.ContentHash : (f.FileHash ?? string.Empty),
                    f.AddedAt,
                    f.PlaylistCount + f.FavoriteCount > 0 || f.PlayCount > 0,
                    f.PlayCount,
                    f.HasIdentity,
                    ComputeKeepScore(f.SizeBytes, f.Duration, f.Album, f.Genre, f.Year, f.CoverArt, f.HasIdentity, f.AddedAt)))
                .ToList();

            List<List<MediaFileScored>> clusters = stage.ToLowerInvariant() switch
            {
                "byte-hash" => ClusterByByteHash(context),
                "exact-metadata" => ClusterByExactMetadata(context),
                "mbid" => await ClusterByMbidAsync(db, context, cancellationToken),
                "fuzzy" => ClusterByFuzzy(context),
                "low-quality-fuzzy" => ClusterByLowQualityFuzzy(context),
                _ => throw new ArgumentException($"Unknown stage '{stage}'. Use byte-hash | exact-metadata | mbid | fuzzy | low-quality-fuzzy.")
            };

            var groups = new List<DedupeGroupItem>();
            var removeCount = 0;
            var protectedSkip = 0;

            foreach (var cluster in clusters)
            {
                var ordered = cluster.OrderByDescending(c => c.KeepScore).ThenBy(c => c.Id).ToList();
                var protectedMembers = ordered.Where(c => c.IsProtected).ToList();

                // If every member is referenced (playlist/favorite/play), keep all.
                if (protectedMembers.Count == ordered.Count)
                {
                    protectedSkip += ordered.Count;
                    continue;
                }

                // Winner: highest-score protected member, else highest-score member overall.
                // Rationale: referenced copies must survive; unreferenced copies are removed.
                var winner = protectedMembers.Count > 0 ? protectedMembers[0] : ordered[0];
                var losers = ordered.Where(c => c.Id != winner.Id && !c.IsProtected).ToList();

                removeCount += losers.Count;
                protectedSkip += protectedMembers.Count(p => p.Id != winner.Id);

                groups.Add(new DedupeGroupItem(
                    Stage: stage,
                    GroupKey: ClusterKey(stage, cluster),
                    GroupSize: cluster.Count,
                    KeptId: winner.Id,
                    Members: cluster.Select(c => new DedupeCandidateItem(
                        MediaFileId: c.Id,
                        FilePath: c.FilePath,
                        Title: c.Title,
                        Artist: c.Artist,
                        Album: c.Album,
                        DurationSeconds: Math.Round(c.Duration.TotalSeconds, 1),
                        SizeBytes: c.SizeBytes,
                        ApproxBitrateKbps: c.ApproxBitrateKbps,
                        KeepScore: c.KeepScore,
                        IsProtected: c.IsProtected,
                        Reason: c.Id == winner.Id ? "KEEP (winner)" : c.IsProtected ? "KEEP (referenced)" : "REMOVE (lower score)"
                    )).OrderByDescending(m => m.KeepScore).ThenBy(m => m.MediaFileId).ToList()
                ));
            }

            return new DedupeReport(
                Stage: stage,
                TotalFiles: context.Count,
                TotalGroups: groups.Count,
                RemoveCount: removeCount,
                ProtectedSkipCount: protectedSkip,
                Groups: groups.OrderByDescending(g => g.Members.Count).ThenBy(g => g.GroupKey).ToList()
            );
        }
        finally
        {
            if (readOnlyTx != null)
            {
                await readOnlyTx.RollbackAsync(cancellationToken);
            }
        }
    }

    public static async Task<string> SaveReportWithSha256Async(DedupeReport report, string outFile, CancellationToken cancellationToken = default)
    {
        var dir = Path.GetDirectoryName(outFile);
        if (!string.IsNullOrWhiteSpace(dir))
        {
            Directory.CreateDirectory(dir);
        }

        var json = JsonSerializer.Serialize(report, JsonOptions);
        await File.WriteAllTextAsync(outFile, json, cancellationToken);

        var fileBytes = await File.ReadAllBytesAsync(outFile, cancellationToken);
        var sha256Hex = Convert.ToHexString(SHA256.HashData(fileBytes)).ToLowerInvariant();
        await File.WriteAllTextAsync(outFile + ".sha256", $"{sha256Hex}  {Path.GetFileName(outFile)}\n", cancellationToken);
        return sha256Hex;
    }

    public static async Task<DedupeApplyResult> ApplyAsync(
        AppDbContext db,
        string reportPath,
        string expectedReportSha,
        int expectedRemoveCount,
        string rollbackManifestPath,
        Func<MediaFile, bool>? physicalFileDeleter = null,
        Func<MediaFile, bool>? winnerFileExists = null,
        CancellationToken cancellationToken = default)
    {
        if (!File.Exists(reportPath))
        {
            throw new FileNotFoundException($"Dedupe dry run report not found: {reportPath}");
        }

        var fileBytes = await File.ReadAllBytesAsync(reportPath, cancellationToken);
        var actualSha = Convert.ToHexString(SHA256.HashData(fileBytes)).ToLowerInvariant();
        if (!string.Equals(actualSha, expectedReportSha.Trim(), StringComparison.OrdinalIgnoreCase))
        {
            throw new InvalidOperationException($"Report SHA-256 verification failed! Expected '{expectedReportSha}', actual '{actualSha}'.");
        }

        var report = JsonSerializer.Deserialize<DedupeReport>(fileBytes, JsonOptions)
                     ?? throw new InvalidOperationException("Failed to deserialize dedupe report.");

        var removeItems = report.Groups
            .SelectMany(g => g.Members)
            .Where(m => m.Reason.StartsWith("REMOVE", StringComparison.OrdinalIgnoreCase))
            .ToList();

        if (removeItems.Count != expectedRemoveCount)
        {
            throw new InvalidOperationException($"Report remove count ({removeItems.Count}) does not match expected count ({expectedRemoveCount}).");
        }

        if (report.Stage == "fuzzy")
        {
            throw new InvalidOperationException("Stage 'fuzzy' is report-only and cannot be applied.");
        }

        var removeIds = removeItems.Select(x => x.MediaFileId).ToList();

        await using var tx = await db.Database.BeginTransactionAsync(System.Data.IsolationLevel.Serializable, cancellationToken);

        if (db.Database.IsNpgsql())
        {
            await db.Database.ExecuteSqlRawAsync("LOCK TABLE \"MediaIdentities\" IN SHARE ROW EXCLUSIVE MODE;", cancellationToken);
            var p0 = new Npgsql.NpgsqlParameter("p0", NpgsqlTypes.NpgsqlDbType.Array | NpgsqlTypes.NpgsqlDbType.Integer) { Value = removeIds.ToArray() };
            await db.Database.ExecuteSqlRawAsync("SELECT \"Id\" FROM \"MediaFiles\" WHERE \"Id\" = ANY(@p0) FOR UPDATE", new[] { p0 }, cancellationToken);
        }

        // Real-time reference check: any new playlist/favorite/play reference aborts the batch.
        var nowReferenced = await db.PlaylistSongs.Where(s => removeIds.Contains(s.MediaFileId)).Select(s => s.MediaFileId).ToListAsync(cancellationToken);
        nowReferenced.AddRange(await db.Favorites.Where(f => removeIds.Contains(f.MediaFileId)).Select(f => f.MediaFileId).ToListAsync(cancellationToken));
        nowReferenced.AddRange(await db.PlayHistories.Where(h => removeIds.Contains(h.MediaFileId)).Select(h => h.MediaFileId).ToListAsync(cancellationToken));
        if (nowReferenced.Count > 0)
        {
            throw new InvalidOperationException($"Cannot apply: remove candidates gained references since dry run: {string.Join(", ", nowReferenced.Distinct().Take(10))}...");
        }

        // Include ScanSource (+StorageCredential) and StorageEndpoint so the byte-hash stage
        // can verify and delete duplicate physical files over SMB after DB commit.
        var mediaList = await db.MediaFiles
            .Include(m => m.StorageEndpoint)
            .Include(m => m.ScanSource!)
            .ThenInclude(s => s.StorageCredential)
            .Where(m => removeIds.Contains(m.Id))
            .ToListAsync(cancellationToken);
        if (mediaList.Count != removeItems.Count)
        {
            throw new InvalidOperationException($"Found {mediaList.Count} MediaFiles, expected {removeItems.Count}.");
        }
        var mediaById = mediaList.ToDictionary(m => m.Id);

        // Winners (kept files) are loaded for MediaItemId verification/rebinding and
        // for the byte-hash physical-deletion guard (loser files are only deleted
        // when the winner's physical file is reachable).
        var keptIds = report.Groups.Select(g => g.KeptId).Distinct().ToList();
        var winnerFiles = await db.MediaFiles
            .Include(m => m.StorageEndpoint)
            .Include(m => m.ScanSource!)
            .ThenInclude(s => s.StorageCredential)
            .Where(m => keptIds.Contains(m.Id))
            .ToListAsync(cancellationToken);
        var winnerById = winnerFiles.ToDictionary(m => m.Id);
        var rollbackEntries = new List<object>();

        var keptIdByRemoveId = report.Groups
            .SelectMany(g => g.Members
                .Where(m => m.Reason.StartsWith("REMOVE", StringComparison.OrdinalIgnoreCase))
                .Select(m => (m.MediaFileId, g.KeptId)))
            .ToDictionary(x => x.MediaFileId, x => x.KeptId);

        // Ensure every loser/winner pair shares the kept MediaItemId when available.
        foreach (var loser in mediaList)
        {
            if (!keptIdByRemoveId.TryGetValue(loser.Id, out var keptId) ||
                !winnerById.TryGetValue(keptId, out var winner))
            {
                throw new InvalidOperationException($"Kept MediaFile {keptId} not found for removal candidate {loser.Id}.");
            }

            var keptMediaItemId = winner.MediaItemId ?? loser.MediaItemId;
            if (keptMediaItemId.HasValue)
            {
                winner.MediaItemId ??= keptMediaItemId;
                loser.MediaItemId ??= keptMediaItemId;
            }
        }

        // Under the RFC v2 ON DELETE RESTRICT / MediaItemId architecture, we NEVER
        // hard-delete MediaFiles or cascade-delete user/external assets. Instead:
        //   1. Rebind all dependant assets (MediaTags, MediaExternalReferences,
        //      MediaIdentities, Lyrics, user assets, scan states) from loser -> winner
        //      and ensure their MediaItemId points to the kept MediaItemId.
        //   2. Mark each loser MediaFile as status-tracked Deleted (FileStatus = "Deleted",
        //      IsDeleted = true, DeletedAt = UtcNow).
        var allParticipantIds = removeIds.Concat(keptIds).Distinct().ToList();

        // 1. MediaTags (unique key: MediaFileId, Namespace, Key)
        var allTags = await db.MediaTags
            .Where(t => allParticipantIds.Contains(t.MediaFileId))
            .ToListAsync(cancellationToken);
        var winnerTagKeys = new HashSet<(int MediaFileId, string Namespace, string Key)>(
            allTags.Where(t => winnerById.ContainsKey(t.MediaFileId))
                   .Select(t => (t.MediaFileId, t.Namespace, t.Key)));
        foreach (var tag in allTags)
        {
            if (winnerById.TryGetValue(tag.MediaFileId, out var ownWinner))
            {
                if (ownWinner.MediaItemId.HasValue && tag.MediaItemId == null)
                {
                    tag.MediaItemId = ownWinner.MediaItemId;
                }
                continue;
            }

            if (keptIdByRemoveId.TryGetValue(tag.MediaFileId, out var keptId) &&
                winnerById.TryGetValue(keptId, out var winner))
            {
                var keptItemId = winner.MediaItemId ?? mediaById[tag.MediaFileId].MediaItemId ?? tag.MediaItemId;
                if (keptItemId.HasValue)
                {
                    tag.MediaItemId = keptItemId;
                }

                if (winnerTagKeys.Add((winner.Id, tag.Namespace, tag.Key)))
                {
                    tag.MediaFileId = winner.Id;
                }
            }
        }

        // 2. MediaExternalReferences + owned MediaExternalSignals (unique key: MediaFileId, Provider, SubjectType)
        var allReferences = await db.MediaExternalReferences
            .Where(r => allParticipantIds.Contains(r.MediaFileId))
            .ToListAsync(cancellationToken);
        var winnerRefKeys = new HashSet<(int MediaFileId, string Provider, string SubjectType)>(
            allReferences.Where(r => winnerById.ContainsKey(r.MediaFileId))
                         .Select(r => (r.MediaFileId, r.Provider, r.SubjectType)));
        foreach (var extRef in allReferences)
        {
            if (winnerById.TryGetValue(extRef.MediaFileId, out var ownWinner))
            {
                if (ownWinner.MediaItemId.HasValue && extRef.MediaItemId == null)
                {
                    extRef.MediaItemId = ownWinner.MediaItemId;
                }
                continue;
            }

            if (keptIdByRemoveId.TryGetValue(extRef.MediaFileId, out var keptId) &&
                winnerById.TryGetValue(keptId, out var winner))
            {
                var keptItemId = winner.MediaItemId ?? mediaById[extRef.MediaFileId].MediaItemId ?? extRef.MediaItemId;
                if (keptItemId.HasValue)
                {
                    extRef.MediaItemId = keptItemId;
                }

                if (winnerRefKeys.Add((winner.Id, extRef.Provider, extRef.SubjectType)))
                {
                    extRef.MediaFileId = winner.Id;
                }
            }
        }

        // 3. MediaIdentities (unique key: MediaFileId, Provider)
        var allIdentities = await db.MediaIdentities
            .Where(i => allParticipantIds.Contains(i.MediaFileId))
            .ToListAsync(cancellationToken);
        var winnerIdentityKeys = new HashSet<(int MediaFileId, string Provider)>(
            allIdentities.Where(i => winnerById.ContainsKey(i.MediaFileId))
                         .Select(i => (i.MediaFileId, i.Provider)));
        foreach (var identity in allIdentities)
        {
            if (winnerById.TryGetValue(identity.MediaFileId, out var ownWinner))
            {
                if (ownWinner.MediaItemId.HasValue && identity.MediaItemId == null)
                {
                    identity.MediaItemId = ownWinner.MediaItemId;
                }
                continue;
            }

            if (keptIdByRemoveId.TryGetValue(identity.MediaFileId, out var keptId) &&
                winnerById.TryGetValue(keptId, out var winner))
            {
                var keptItemId = winner.MediaItemId ?? mediaById[identity.MediaFileId].MediaItemId ?? identity.MediaItemId;
                if (keptItemId.HasValue)
                {
                    identity.MediaItemId = keptItemId;
                }

                if (winnerIdentityKeys.Add((winner.Id, identity.Provider)))
                {
                    identity.MediaFileId = winner.Id;
                }
            }
        }

        // 4. MediaIdentityScanStates (unique key: MediaFileId)
        var allScanStates = await db.MediaIdentityScanStates
            .Where(s => allParticipantIds.Contains(s.MediaFileId))
            .ToListAsync(cancellationToken);
        var winnerScanStateFileIds = new HashSet<int>(
            allScanStates.Where(s => winnerById.ContainsKey(s.MediaFileId))
                         .Select(s => s.MediaFileId));
        foreach (var scanState in allScanStates)
        {
            if (winnerById.ContainsKey(scanState.MediaFileId)) continue;

            if (keptIdByRemoveId.TryGetValue(scanState.MediaFileId, out var keptId) &&
                winnerById.TryGetValue(keptId, out var winner) &&
                winnerScanStateFileIds.Add(winner.Id))
            {
                scanState.MediaFileId = winner.Id;
            }
        }

        // 5. Lyrics
        var allLyrics = await db.Lyrics
            .Where(l => allParticipantIds.Contains(l.MediaFileId))
            .ToListAsync(cancellationToken);
        foreach (var lyric in allLyrics)
        {
            if (winnerById.TryGetValue(lyric.MediaFileId, out var ownWinner))
            {
                if (ownWinner.MediaItemId.HasValue && lyric.MediaItemId == null)
                {
                    lyric.MediaItemId = ownWinner.MediaItemId;
                }
                continue;
            }

            if (keptIdByRemoveId.TryGetValue(lyric.MediaFileId, out var keptId) &&
                winnerById.TryGetValue(keptId, out var winner))
            {
                var keptItemId = winner.MediaItemId ?? mediaById[lyric.MediaFileId].MediaItemId ?? lyric.MediaItemId;
                lyric.MediaFileId = winner.Id;
                if (keptItemId.HasValue)
                {
                    lyric.MediaItemId = keptItemId;
                }
            }
        }

        // 6. User assets on winners: ensure MediaItemId is populated when available.
        // (Losers were verified above to have no newly gained Favorites/PlaylistSongs/PlayHistories.)
        var winnerFavorites = await db.Favorites.Where(f => keptIds.Contains(f.MediaFileId)).ToListAsync(cancellationToken);
        foreach (var fav in winnerFavorites)
        {
            if (winnerById.TryGetValue(fav.MediaFileId, out var ownWinner) && ownWinner.MediaItemId.HasValue && fav.MediaItemId == null)
            {
                fav.MediaItemId = ownWinner.MediaItemId;
            }
        }

        var winnerPlaylistSongs = await db.PlaylistSongs.Where(ps => keptIds.Contains(ps.MediaFileId)).ToListAsync(cancellationToken);
        foreach (var ps in winnerPlaylistSongs)
        {
            if (winnerById.TryGetValue(ps.MediaFileId, out var ownWinner) && ownWinner.MediaItemId.HasValue && ps.MediaItemId == null)
            {
                ps.MediaItemId = ownWinner.MediaItemId;
            }
        }

        var winnerPlayHistories = await db.PlayHistories.Where(ph => keptIds.Contains(ph.MediaFileId)).ToListAsync(cancellationToken);
        foreach (var ph in winnerPlayHistories)
        {
            if (winnerById.TryGetValue(ph.MediaFileId, out var ownWinner) && ownWinner.MediaItemId.HasValue && ph.MediaItemId == null)
            {
                ph.MediaItemId = ownWinner.MediaItemId;
            }
        }

        // 7. Mark loser MediaFiles as status-tracked Deleted (NO hard delete / NO CASCADE).
        var deletedAtUtc = DateTime.UtcNow;
        foreach (var loser in mediaList)
        {
            loser.FileStatus = "Deleted";
            loser.IsDeleted = true;
            loser.DeletedAt = deletedAtUtc;
        }

        foreach (var item in removeItems)
        {
            var media = mediaById[item.MediaFileId];
            var keptId = keptIdByRemoveId[item.MediaFileId];
            var winner = winnerById.GetValueOrDefault(keptId);
            rollbackEntries.Add(new
            {
                MediaFileId = item.MediaFileId,
                MediaItemId = media.MediaItemId,
                FilePath = item.FilePath,
                Title = item.Title,
                Artist = item.Artist,
                Album = item.Album,
                DurationSeconds = item.DurationSeconds,
                SizeBytes = item.SizeBytes,
                FileHash = media.FileHash,
                ContentHash = media.ContentHash,
                FileStatus = media.FileStatus,
                Year = media.Year,
                Genre = media.Genre,
                AddedAt = media.AddedAt,
                KeptId = keptId,
                KeptMediaItemId = winner?.MediaItemId,
                Stage = report.Stage
            });
        }

        var removedRows = await db.SaveChangesAsync(cancellationToken);
        if (removedRows < removeItems.Count)
        {
            throw new InvalidOperationException($"Database updated {removedRows} rows, expected at least {removeItems.Count}. Aborting transaction.");
        }

        await tx.CommitAsync(cancellationToken);

        // Stage byte-hash deletes the duplicate physical file over SMB after the database
        // transaction commits (while keeping the loser MediaFile row status-tracked as
        // FileStatus = "Deleted" so RESTRICT FKs and business assets remain intact).
        var physicalDeleted = 0;
        var physicalFailed = 0;
        var physicalFailedPaths = new List<string>();
        var physicalSkippedGroups = 0;

        var isByteHash = string.Equals(report.Stage, "byte-hash", StringComparison.OrdinalIgnoreCase);
        if (isByteHash && physicalFileDeleter != null)
        {
            foreach (var winnerGroup in removeItems.GroupBy(item => keptIdByRemoveId[item.MediaFileId]))
            {
                var winner = winnerById.GetValueOrDefault(winnerGroup.Key);

                // Guard: only delete loser files when the winner's physical file is
                // confirmed present, so a group never loses its last physical copy.
                if (winnerFileExists != null && (winner == null || !winnerFileExists(winner)))
                {
                    physicalSkippedGroups++;
                    continue;
                }

                foreach (var loser in winnerGroup)
                {
                    if (mediaById.TryGetValue(loser.MediaFileId, out var media) && physicalFileDeleter(media))
                    {
                        physicalDeleted++;
                    }
                    else
                    {
                        physicalFailed++;
                        physicalFailedPaths.Add(loser.FilePath);
                    }
                }
            }
        }

        var manifestDir = Path.GetDirectoryName(rollbackManifestPath);
        if (!string.IsNullOrWhiteSpace(manifestDir))
        {
            Directory.CreateDirectory(manifestDir);
        }
        var manifestJson = JsonSerializer.Serialize(new
        {
            AppliedAt = DateTime.UtcNow,
            Stage = report.Stage,
            ReportSha256 = actualSha,
            TotalRemoved = removeItems.Count,
            PhysicalDeletion = new
            {
                Enabled = isByteHash,
                FilesDeleted = physicalDeleted,
                FilesFailed = physicalFailed,
                GroupsSkippedWinnerMissing = physicalSkippedGroups,
                FailedPaths = physicalFailedPaths
            },
            RollbackEntries = rollbackEntries
        }, JsonOptions);
        var tempPath = rollbackManifestPath + ".tmp." + Guid.NewGuid().ToString("N");
        await File.WriteAllTextAsync(tempPath, manifestJson, cancellationToken);
        File.Move(tempPath, rollbackManifestPath, overwrite: true);

        return new DedupeApplyResult(
            removeItems.Count,
            actualSha,
            rollbackManifestPath,
            PhysicalFilesDeleted: physicalDeleted,
            PhysicalFilesFailed: physicalFailed,
            PhysicalDeletionFailedPaths: physicalFailedPaths);
    }

    private static int ComputeKeepScore(long sizeBytes, TimeSpan duration, string? album, string? genre, int year, string? coverArt, bool hasIdentity, DateTime addedAt)
    {
        int score = 0;

        // Quality dimension: approximate bitrate (SizeBytes*8 / Duration).
        var durationSeconds = duration.TotalSeconds;
        if (durationSeconds > 0)
        {
            var kbps = sizeBytes * 8.0 / durationSeconds / 1000.0;
            score += (int)Math.Round(Math.Min(kbps, 320.0) / 320.0 * 100.0); // 0..100
        }

        // Metadata completeness.
        var albumValue = album ?? string.Empty;
        if (!string.IsNullOrWhiteSpace(albumValue) && !albumValue.Trim().Equals("Unknown Album", StringComparison.OrdinalIgnoreCase)) score += 20;
        var genreValue = genre ?? string.Empty;
        if (!string.IsNullOrWhiteSpace(genreValue)) score += 5;
        if (year > 0) score += 5;
        if (!string.IsNullOrWhiteSpace(coverArt)) score += 10;

        // MusicBrainz identity.
        if (hasIdentity) score += 15;

        // Prefer more recent additions (fresher source).
        var ageDays = (DateTime.UtcNow - addedAt).TotalDays;
        if (ageDays < 90) score += 5;

        return score;
    }

    private static List<List<MediaFileScored>> ClusterByByteHash(List<MediaFileScored> files)
    {
        return files
            .Where(f => !string.IsNullOrWhiteSpace(f.FileHash) && !f.FileHash.StartsWith("nohash", StringComparison.OrdinalIgnoreCase))
            .GroupBy(f => f.FileHash)
            .Where(g => g.Count() > 1)
            .Select(g => g.ToList())
            .ToList();
    }

    private static List<List<MediaFileScored>> ClusterByExactMetadata(List<MediaFileScored> files)
    {
        var clusters = new List<List<MediaFileScored>>();
        foreach (var group in files.GroupBy(f => new { f.Title, f.Artist, f.Album }).Where(g => g.Count() > 1))
        {
            var ordered = group.OrderBy(f => f.Duration.TotalSeconds).ToList();
            var current = new List<MediaFileScored> { ordered[0] };
            for (var i = 1; i < ordered.Count; i++)
            {
                if (ordered[i].Duration.TotalSeconds - current[0].Duration.TotalSeconds <= ExactMetadataDurationToleranceSeconds)
                {
                    current.Add(ordered[i]);
                }
                else
                {
                    if (current.Count > 1) clusters.Add(current);
                    current = new List<MediaFileScored> { ordered[i] };
                }
            }
            if (current.Count > 1) clusters.Add(current);
        }
        return clusters;
    }

    private static async Task<List<List<MediaFileScored>>> ClusterByMbidAsync(AppDbContext db, List<MediaFileScored> files, CancellationToken cancellationToken)
    {
        var recordingIds = await db.MediaIdentities
            .AsNoTracking()
            .Where(i => i.RecordingId != null && i.Provider == "MusicBrainzLocal")
            .Select(i => new { i.MediaFileId, i.RecordingId })
            .ToListAsync(cancellationToken);

        var idToRecording = recordingIds
            .GroupBy(r => r.MediaFileId)
            .ToDictionary(g => g.Key, g => g.First().RecordingId!);

        var byRecording = files
            .Where(f => idToRecording.ContainsKey(f.Id))
            .GroupBy(f => idToRecording[f.Id])
            .Where(g => g.Count() > 1)
            .ToList();

        var clusters = new List<List<MediaFileScored>>();
        foreach (var group in byRecording)
        {
            var members = group.ToList();
            var namedGroups = members
                .Where(m => !IsUnknownAlbum(m.Album))
                .GroupBy(m => m.Album.Trim(), StringComparer.OrdinalIgnoreCase)
                .ToDictionary(g => g.Key, g => g.ToList(), StringComparer.OrdinalIgnoreCase);
            var unknownMembers = members.Where(m => IsUnknownAlbum(m.Album)).ToList();

            if (namedGroups.Count == 0)
            {
                // Only Unknown Album members: one cluster.
                if (members.Count > 1) clusters.Add(members);
                continue;
            }

            foreach (var (albumName, cluster) in namedGroups)
            {
                // Attach each Unknown-album member to the nearest (duration) named cluster.
                var attach = unknownMembers
                    .Where(u => !clusters.Any(c => c.Contains(u)) && !namedGroups.Values.Any(l => l.Contains(u)))
                    .OrderBy(u => Math.Abs(u.Duration.TotalSeconds - cluster.Average(c => c.Duration.TotalSeconds)))
                    .FirstOrDefault();
                var fullCluster = cluster.ToList();
                if (attach != null) fullCluster.Add(attach);
                if (fullCluster.Count > 1) clusters.Add(fullCluster);
            }
        }
        return clusters;
    }

    private static bool IsUnknownAlbum(string album)
    {
        return string.IsNullOrWhiteSpace(album) || album.Trim().Equals("Unknown Album", StringComparison.OrdinalIgnoreCase);
    }

    private static List<List<MediaFileScored>> ClusterByFuzzy(List<MediaFileScored> files)
    {
        var clusters = new List<List<MediaFileScored>>();
        foreach (var group in files.GroupBy(f => new { T = NormalizeFuzzy(f.Title), A = NormalizeFuzzy(f.Artist) }).Where(g => g.Key.T.Length > 0 && g.Count() > 1))
        {
            var ordered = group.OrderBy(f => f.Duration.TotalSeconds).ToList();
            var current = new List<MediaFileScored> { ordered[0] };
            for (var i = 1; i < ordered.Count; i++)
            {
                if (ordered[i].Duration.TotalSeconds - current[0].Duration.TotalSeconds <= FuzzyDurationBucketSeconds)
                {
                    current.Add(ordered[i]);
                }
                else
                {
                    if (current.Count > 1) clusters.Add(current);
                    current = new List<MediaFileScored> { ordered[i] };
                }
            }
            if (current.Count > 1) clusters.Add(current);
        }
        return clusters;
    }

    private static string NormalizeFuzzy(string value)
    {
        var sb = new System.Text.StringBuilder();
        foreach (var ch in (value ?? string.Empty).ToLowerInvariant())
        {
            if (char.IsAsciiLetterOrDigit(ch) || (ch >= '\u4e00' && ch <= '\u9fff'))
            {
                sb.Append(ch);
            }
        }
        return sb.ToString();
    }

    /// <summary>
    /// Stage 5 (low-quality-fuzzy): group by (normalized Title, 5-second duration
    /// bucket), then within each cluster pick the highest-KeepScore winner and
    /// flag only members strictly below <see cref="LowQualityFuzzyScoreThreshold"/>
    /// as REMOVE. Referenced members are protected.
    ///
    /// Deliberately ignores Artist/Album so it can rescue duplicates that the
    /// LLM semantic pipeline left alone (Unknown Artist / Unknown Album spam
    /// copies of a clean studio master).
    /// </summary>
    internal static List<List<MediaFileScored>> ClusterByLowQualityFuzzy(List<MediaFileScored> files)
    {
        var clusters = new List<List<MediaFileScored>>();
        foreach (var group in files
                     .Where(f => !string.IsNullOrEmpty(NormalizeFuzzy(f.Title)))
                     .GroupBy(f => new
                     {
                         T = NormalizeFuzzy(f.Title),
                         Bucket = (int)Math.Floor(f.Duration.TotalSeconds / FuzzyDurationBucketSeconds)
                     })
                     .Where(g => g.Count() > 1))
        {
            var members = group.ToList();
            // Winner = highest KeepScore (or smallest Id as tie-breaker).
            var winner = members
                .OrderByDescending(m => m.KeepScore)
                .ThenBy(m => m.Id)
                .First();
            // Losers: strictly sub-threshold and NOT protected.
            var losers = members
                .Where(m => m.Id != winner.Id && !m.IsProtected && m.KeepScore < LowQualityFuzzyScoreThreshold)
                .ToList();
            if (losers.Count == 0) continue;
            // Cluster contains winner + its eligible losers (so the report shows the
            // full group; the existing winner/loser split already filters by reason).
            clusters.Add(members);
        }
        return clusters;
    }

    private static string ClusterKey(string stage, List<MediaFileScored> cluster) => stage.ToLowerInvariant() switch
    {
        "byte-hash" => cluster[0].FileHash,
        "exact-metadata" => $"{cluster[0].Title} | {cluster[0].Artist} | {cluster[0].Album}",
        "mbid" => cluster[0].Title,
        "low-quality-fuzzy" => $"{NormalizeFuzzy(cluster[0].Title)} | bucket={(int)Math.Floor(cluster[0].Duration.TotalSeconds / FuzzyDurationBucketSeconds)}",
        _ => $"{NormalizeFuzzy(cluster[0].Title)} | {NormalizeFuzzy(cluster[0].Artist)}"
    };

    internal sealed record MediaFileScored(
        int Id,
        string FilePath,
        string Title,
        string Artist,
        string Album,
        string Genre,
        int Year,
        TimeSpan Duration,
        long SizeBytes,
        string? CoverArt,
        string FileHash,
        DateTime AddedAt,
        bool IsProtected,
        int PlayCount,
        bool HasIdentity,
        int KeepScore)
    {
        public double ApproxBitrateKbps => Duration.TotalSeconds > 0 ? Math.Round(SizeBytes * 8.0 / Duration.TotalSeconds / 1000.0, 0) : 0;
    }
}
