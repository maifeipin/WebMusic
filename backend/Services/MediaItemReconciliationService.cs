using System.Diagnostics;
using System.Text;
using System.Text.RegularExpressions;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services;

public record MediaItemReconciliationOptions(
    bool DryRun = true,
    int BatchSize = 1000,
    double HighConfidenceIdentityThreshold = 0.85
);

public class MediaItemReconciliationReport
{
    public bool DryRun { get; set; }
    public bool Applied { get; set; }
    public DateTime StartedAtUtc { get; set; }
    public long ElapsedMs { get; set; }

    // Inventory breakdown
    public int TotalMediaFiles { get; set; }
    public int ActiveMediaFiles { get; set; }
    public int ReferencedDeletedMediaFiles { get; set; }
    public int UnreferencedDeletedMediaFiles { get; set; }
    public int EligibleMediaFiles => ActiveMediaFiles + ReferencedDeletedMediaFiles;

    // Layer 1 storage endpoints
    public int StorageEndpointsExisting { get; set; }
    public int StorageEndpointsPlanned { get; set; }
    public int StorageEndpointsCreated { get; set; }

    // Layer 2 reconciliation grouping stats
    public int AlreadyLinkedMediaFiles { get; set; }
    public int MediaItemsPlanned { get; set; }
    public int MediaItemsCreated { get; set; }
    public int MatchedByIdentity { get; set; }
    public int MatchedByContentHash { get; set; }
    public int MatchedByAudioFingerprint { get; set; }
    public int MatchedBySingleton { get; set; }

    // Referenced soft-deleted files (e.g. 7,136-row scenario)
    public int ReferencedDeletedMergedToActiveItem { get; set; }
    public int ReferencedDeletedPreservedAsMissing { get; set; }

    // Supporting normalized entities
    public int PeoplePlanned { get; set; }
    public int PeopleCreated { get; set; }
    public int CollectionsPlanned { get; set; }
    public int CollectionsCreated { get; set; }

    // Asset rebinding counts (zero-loss verification)
    public int FavoritesToRebind { get; set; }
    public int PlaylistSongsToRebind { get; set; }
    public int PlayHistoriesToRebind { get; set; }
    public int LyricsToRebind { get; set; }
    public int MediaIdentitiesToRebind { get; set; }
    public int MediaTagsToRebind { get; set; }
    public int MediaExternalReferencesToRebind { get; set; }

    public int FavoritesRebound { get; set; }
    public int PlaylistSongsRebound { get; set; }
    public int PlayHistoriesRebound { get; set; }
    public int LyricsRebound { get; set; }
    public int MediaIdentitiesRebound { get; set; }
    public int MediaTagsRebound { get; set; }
    public int MediaExternalReferencesRebound { get; set; }

    public List<string> Notes { get; set; } = new();
}

public interface IMediaItemReconciliationService
{
    Task<MediaItemReconciliationReport> ReconcileAsync(
        MediaItemReconciliationOptions? options = null,
        CancellationToken cancellationToken = default);
}

/// <summary>
/// Reconciles legacy MediaFiles (both active and referenced IsDeleted=true rows) into
/// three-layer decoupled StorageEndpoints, MediaItems, People, and Collections, and
/// rebinds all user and external assets to MediaItemId without losing any references.
/// </summary>
public class MediaItemReconciliationService : IMediaItemReconciliationService
{
    private static readonly Regex WhitespaceRegex = new(@"\s+", RegexOptions.Compiled);

    private static readonly string[] LectureKeywords =
    {
        "讲坛", "讲座", "评书", "国学", "易经", "周易", "论语", "道德经", "红楼梦",
        "庄子", "孟子", "史记", "资治通鉴", "傅佩荣", "杨立华", "蒙曼", "lecture", "course"
    };

    private static readonly string[] AudiobookKeywords =
    {
        "有声书", "有声小说", "听书", "播讲", "audiobook"
    };

    private readonly AppDbContext _db;

    public MediaItemReconciliationService(AppDbContext db)
    {
        _db = db;
    }

    public async Task<MediaItemReconciliationReport> ReconcileAsync(
        MediaItemReconciliationOptions? options = null,
        CancellationToken cancellationToken = default)
    {
        options ??= new MediaItemReconciliationOptions();
        var batchSize = Math.Clamp(options.BatchSize, 100, 10000);
        var sw = Stopwatch.StartNew();

        var report = new MediaItemReconciliationReport
        {
            DryRun = options.DryRun,
            Applied = false,
            StartedAtUtc = DateTime.UtcNow
        };

        // 1. Discover all MediaFileIds referenced by user or external asset tables.
        var referencedFileIds = await LoadReferencedMediaFileIdsAsync(cancellationToken);

        // 2. Load lightweight projection of all MediaFiles to classify active vs referenced-deleted vs unreferenced-deleted.
        var allFiles = await _db.MediaFiles
            .AsNoTracking()
            .OrderBy(m => m.Id)
            .Select(m => new MediaFileSnapshot(
                m.Id,
                m.FilePath,
                m.ParentPath,
                m.Title,
                m.Artist,
                m.Album,
                m.Genre,
                m.Year,
                m.Duration,
                m.SizeBytes,
                m.IsDeleted,
                m.ScanSourceId,
                m.MediaItemId,
                m.StorageEndpointId,
                m.ContentHash,
                m.AudioFingerprint,
                m.FileStatus))
            .ToListAsync(cancellationToken);

        report.TotalMediaFiles = allFiles.Count;

        var eligibleFiles = new List<MediaFileSnapshot>(allFiles.Count);
        var unreferencedDeletedIds = new List<int>();

        foreach (var file in allFiles)
        {
            if (!file.IsDeleted)
            {
                report.ActiveMediaFiles++;
                eligibleFiles.Add(file);
            }
            else if (referencedFileIds.Contains(file.Id))
            {
                report.ReferencedDeletedMediaFiles++;
                eligibleFiles.Add(file);
            }
            else
            {
                report.UnreferencedDeletedMediaFiles++;
                unreferencedDeletedIds.Add(file.Id);
            }
        }

        // 3. Plan StorageEndpoint reconciliation from ScanSources.
        var scanSources = await _db.ScanSources
            .AsNoTracking()
            .Include(s => s.StorageCredential)
            .OrderBy(s => s.Id)
            .ToListAsync(cancellationToken);

        var existingEndpointsByLegacySource = await _db.StorageEndpoints
            .AsNoTracking()
            .Where(e => e.LegacyScanSourceId != null)
            .ToDictionaryAsync(e => e.LegacyScanSourceId!.Value, e => e.Id, cancellationToken);

        report.StorageEndpointsExisting = existingEndpointsByLegacySource.Count;
        var scanSourcesToCreate = scanSources
            .Where(s => !existingEndpointsByLegacySource.ContainsKey(s.Id))
            .ToList();
        report.StorageEndpointsPlanned = scanSourcesToCreate.Count;

        // 4. Load high-confidence approved MediaIdentities for Priority 1 grouping.
        var highConfIdentities = await _db.MediaIdentities
            .AsNoTracking()
            .Where(i => i.Status == "approved" && i.Confidence >= options.HighConfidenceIdentityThreshold)
            .OrderByDescending(i => i.Confidence)
            .ThenBy(i => i.Id)
            .Select(i => new { i.MediaFileId, i.RecordingId, i.AcoustId })
            .ToListAsync(cancellationToken);

        var identityKeyByFileId = new Dictionary<int, string>();
        foreach (var ident in highConfIdentities)
        {
            if (identityKeyByFileId.ContainsKey(ident.MediaFileId))
            {
                continue;
            }

            if (!string.IsNullOrWhiteSpace(ident.RecordingId))
            {
                identityKeyByFileId[ident.MediaFileId] = $"mb:{ident.RecordingId.Trim().ToLowerInvariant()}";
            }
            else if (!string.IsNullOrWhiteSpace(ident.AcoustId))
            {
                identityKeyByFileId[ident.MediaFileId] = $"acoustid:{ident.AcoustId.Trim().ToLowerInvariant()}";
            }
        }

        // 5. Group eligible files according to RFC §4 Step 2 priority:
        //    Existing MediaItemId -> Identity -> ContentHash+SizeBytes -> AudioFingerprint -> Singleton
        var groupsByKey = new Dictionary<string, ReconciliationGroup>(StringComparer.Ordinal);
        var existingLinkedGroups = new Dictionary<int, ReconciliationGroup>();

        foreach (var file in eligibleFiles)
        {
            if (file.MediaItemId.HasValue)
            {
                report.AlreadyLinkedMediaFiles++;
                var key = $"existing:{file.MediaItemId.Value}";
                if (!existingLinkedGroups.TryGetValue(file.MediaItemId.Value, out var existingGroup))
                {
                    existingGroup = new ReconciliationGroup(key, "Existing", file.MediaItemId.Value);
                    existingLinkedGroups[file.MediaItemId.Value] = existingGroup;
                    groupsByKey[key] = existingGroup;
                }
                existingGroup.Files.Add(file);
                continue;
            }

            string groupKey;
            string reason;

            if (identityKeyByFileId.TryGetValue(file.Id, out var identKey))
            {
                groupKey = identKey;
                reason = "Identity";
                report.MatchedByIdentity++;
            }
            else if (!string.IsNullOrWhiteSpace(file.ContentHash) && file.SizeBytes > 0)
            {
                groupKey = $"hash:{file.ContentHash.Trim().ToLowerInvariant()}:{file.SizeBytes}";
                reason = "ContentHash";
                report.MatchedByContentHash++;
            }
            else if (!string.IsNullOrWhiteSpace(file.AudioFingerprint))
            {
                groupKey = $"fp:{file.AudioFingerprint.Trim()}";
                reason = "AudioFingerprint";
                report.MatchedByAudioFingerprint++;
            }
            else
            {
                groupKey = $"file:{file.Id}";
                reason = "Singleton";
                report.MatchedBySingleton++;
            }

            if (!groupsByKey.TryGetValue(groupKey, out var group))
            {
                group = new ReconciliationGroup(groupKey, reason, existingMediaItemId: null);
                groupsByKey[groupKey] = group;
            }

            group.Files.Add(file);
        }

        // Classify referenced soft-deleted files and compute planned People / Collections.
        var existingPeopleNormalized = new HashSet<string>(
            await _db.People.AsNoTracking().Select(p => p.NormalizedName).ToListAsync(cancellationToken),
            StringComparer.Ordinal);

        var existingCollectionsKey = new HashSet<string>(
            await _db.Collections.AsNoTracking()
                .Select(c => c.CollectionType + "|" + c.NormalizedTitle)
                .ToListAsync(cancellationToken),
            StringComparer.Ordinal);

        var plannedPeople = new HashSet<string>(StringComparer.Ordinal);
        var plannedCollections = new HashSet<string>(StringComparer.Ordinal);

        foreach (var group in groupsByKey.Values)
        {
            var hasActive = group.Files.Any(f => !f.IsDeleted);
            foreach (var f in group.Files)
            {
                if (f.IsDeleted)
                {
                    if (hasActive)
                        report.ReferencedDeletedMergedToActiveItem++;
                    else
                        report.ReferencedDeletedPreservedAsMissing++;
                }
            }

            if (!group.ExistingMediaItemId.HasValue)
            {
                report.MediaItemsPlanned++;
                var rep = ChooseRepresentative(group.Files);
                var (_, contentKind) = InferMediaTypeAndContentKind(rep);

                var normArtist = NormalizeKey(rep.Artist);
                if (!IsUnknownPlaceholder(normArtist, isArtist: true) && !existingPeopleNormalized.Contains(normArtist))
                {
                    plannedPeople.Add(normArtist);
                }

                var normAlbum = NormalizeKey(rep.Album);
                if (!IsUnknownPlaceholder(normAlbum, isArtist: false))
                {
                    var collectionType = InferCollectionType(contentKind);
                    var colKey = collectionType + "|" + normAlbum;
                    if (!existingCollectionsKey.Contains(colKey))
                    {
                        plannedCollections.Add(colKey);
                    }
                }
            }
        }

        report.PeoplePlanned = plannedPeople.Count;
        report.CollectionsPlanned = plannedCollections.Count;

        // 6. Count asset rows that currently lack MediaItemId (for DryRun visibility).
        report.FavoritesToRebind = await _db.Favorites.AsNoTracking().CountAsync(x => x.MediaItemId == null, cancellationToken);
        report.PlaylistSongsToRebind = await _db.PlaylistSongs.AsNoTracking().CountAsync(x => x.MediaItemId == null, cancellationToken);
        report.PlayHistoriesToRebind = await _db.PlayHistories.AsNoTracking().CountAsync(x => x.MediaItemId == null, cancellationToken);
        report.LyricsToRebind = await _db.Lyrics.AsNoTracking().CountAsync(x => x.MediaItemId == null, cancellationToken);
        report.MediaIdentitiesToRebind = await _db.MediaIdentities.AsNoTracking().CountAsync(x => x.MediaItemId == null, cancellationToken);
        report.MediaTagsToRebind = await _db.MediaTags.AsNoTracking().CountAsync(x => x.MediaItemId == null, cancellationToken);
        report.MediaExternalReferencesToRebind = await _db.MediaExternalReferences.AsNoTracking().CountAsync(x => x.MediaItemId == null, cancellationToken);

        if (options.DryRun)
        {
            report.Notes.Add("DryRun mode: zero database writes performed.");
            sw.Stop();
            report.ElapsedMs = sw.ElapsedMilliseconds;
            return report;
        }

        // =========================================================================
        // APPLY MODE (Transactional, zero-loss, idempotent)
        // =========================================================================
        var now = DateTime.UtcNow;
        await using var tx = await _db.Database.BeginTransactionAsync(cancellationToken);

        // Step A: Create missing StorageEndpoints from ScanSources.
        var endpointIdByScanSourceId = new Dictionary<int, int>(existingEndpointsByLegacySource);
        var scanSourceById = scanSources.ToDictionary(s => s.Id);

        if (scanSourcesToCreate.Count > 0)
        {
            var newEndpoints = new List<StorageEndpoint>(scanSourcesToCreate.Count);
            foreach (var src in scanSourcesToCreate)
            {
                var (host, share, basePath) = ParseStorageLocation(src.Path, src.StorageCredential?.Host);
                newEndpoints.Add(new StorageEndpoint
                {
                    UserId = src.UserId ?? src.StorageCredential?.UserId,
                    Name = string.IsNullOrWhiteSpace(src.Name) ? $"Source-{src.Id}" : src.Name,
                    Protocol = string.IsNullOrWhiteSpace(src.Type) ? "SMB" : src.Type,
                    Host = host,
                    ShareName = share,
                    BasePath = basePath,
                    AuthData = src.StorageCredential?.AuthData ?? "{}",
                    Priority = 100,
                    IsReadOnly = false,
                    IsOnline = true,
                    LegacyScanSourceId = src.Id,
                    CreatedAt = now,
                    UpdatedAt = now
                });
            }

            _db.StorageEndpoints.AddRange(newEndpoints);
            await _db.SaveChangesAsync(cancellationToken);

            foreach (var ep in newEndpoints)
            {
                if (ep.LegacyScanSourceId.HasValue)
                {
                    endpointIdByScanSourceId[ep.LegacyScanSourceId.Value] = ep.Id;
                }
            }
            report.StorageEndpointsCreated = newEndpoints.Count;
        }

        // Step B: Ensure People & Collections exist.
        var personByNormalizedName = await _db.People
            .ToDictionaryAsync(p => p.NormalizedName, p => p, StringComparer.Ordinal, cancellationToken);

        var collectionByKey = await _db.Collections
            .ToDictionaryAsync(c => c.CollectionType + "|" + c.NormalizedTitle, c => c, StringComparer.Ordinal, cancellationToken);

        var newPeople = new List<Person>();
        var newCollections = new List<Collection>();

        foreach (var group in groupsByKey.Values)
        {
            if (group.ExistingMediaItemId.HasValue)
                continue;

            var rep = ChooseRepresentative(group.Files);
            var (_, contentKind) = InferMediaTypeAndContentKind(rep);

            var normArtist = NormalizeKey(rep.Artist);
            if (!IsUnknownPlaceholder(normArtist, isArtist: true) && !personByNormalizedName.ContainsKey(normArtist))
            {
                var person = new Person
                {
                    Name = rep.Artist.Trim(),
                    NormalizedName = normArtist,
                    AliasesJson = "[]",
                    CreatedAt = now,
                    UpdatedAt = now
                };
                personByNormalizedName[normArtist] = person;
                newPeople.Add(person);
            }

            var normAlbum = NormalizeKey(rep.Album);
            if (!IsUnknownPlaceholder(normAlbum, isArtist: false))
            {
                var collectionType = InferCollectionType(contentKind);
                var colKey = collectionType + "|" + normAlbum;
                if (!collectionByKey.ContainsKey(colKey))
                {
                    var collection = new Collection
                    {
                        CollectionType = collectionType,
                        Title = rep.Album.Trim(),
                        NormalizedTitle = normAlbum,
                        ReleaseYear = rep.Year > 0 ? rep.Year : null,
                        CreatedAt = now,
                        UpdatedAt = now
                    };
                    collectionByKey[colKey] = collection;
                    newCollections.Add(collection);
                }
            }
        }

        if (newPeople.Count > 0)
        {
            _db.People.AddRange(newPeople);
            await _db.SaveChangesAsync(cancellationToken);
            report.PeopleCreated = newPeople.Count;
        }

        if (newCollections.Count > 0)
        {
            _db.Collections.AddRange(newCollections);
            await _db.SaveChangesAsync(cancellationToken);
            report.CollectionsCreated = newCollections.Count;
        }

        // Step C: Create MediaItems and MediaItemPeople in batches.
        var fileIdToMediaItemId = new Dictionary<int, int>(eligibleFiles.Count);
        var pendingGroups = groupsByKey.Values.Where(g => !g.ExistingMediaItemId.HasValue).ToList();

        foreach (var group in groupsByKey.Values.Where(g => g.ExistingMediaItemId.HasValue))
        {
            foreach (var f in group.Files)
            {
                fileIdToMediaItemId[f.Id] = group.ExistingMediaItemId!.Value;
            }
        }

        for (var offset = 0; offset < pendingGroups.Count; offset += batchSize)
        {
            var chunk = pendingGroups.Skip(offset).Take(batchSize).ToList();
            var createdItems = new List<(ReconciliationGroup Group, MediaItem Item, MediaFileSnapshot Rep)>(chunk.Count);

            foreach (var group in chunk)
            {
                var rep = ChooseRepresentative(group.Files);
                var (mediaType, contentKind) = InferMediaTypeAndContentKind(rep);
                var canonicalTitle = string.IsNullOrWhiteSpace(rep.Title)
                    ? Path.GetFileNameWithoutExtension(rep.FilePath)
                    : rep.Title.Trim();
                var normalizedTitle = NormalizeKey(canonicalTitle);

                int? collectionId = null;
                var normAlbum = NormalizeKey(rep.Album);
                if (!IsUnknownPlaceholder(normAlbum, isArtist: false))
                {
                    var colKey = InferCollectionType(contentKind) + "|" + normAlbum;
                    if (collectionByKey.TryGetValue(colKey, out var col))
                    {
                        collectionId = col.Id;
                    }
                }

                var item = new MediaItem
                {
                    MediaType = mediaType,
                    ContentKind = contentKind,
                    CanonicalTitle = canonicalTitle,
                    NormalizedTitle = normalizedTitle,
                    SortTitle = normalizedTitle,
                    DurationMs = rep.Duration > TimeSpan.Zero ? (long)rep.Duration.TotalMilliseconds : null,
                    ReleaseYear = rep.Year > 0 ? rep.Year : null,
                    CollectionId = collectionId,
                    CreatedAt = now,
                    UpdatedAt = now
                };

                _db.MediaItems.Add(item);
                createdItems.Add((group, item, rep));
            }

            await _db.SaveChangesAsync(cancellationToken);
            report.MediaItemsCreated += createdItems.Count;

            var personLinks = new List<MediaItemPerson>();
            foreach (var (group, item, rep) in createdItems)
            {
                foreach (var f in group.Files)
                {
                    fileIdToMediaItemId[f.Id] = item.Id;
                }

                var normArtist = NormalizeKey(rep.Artist);
                if (!IsUnknownPlaceholder(normArtist, isArtist: true) &&
                    personByNormalizedName.TryGetValue(normArtist, out var person))
                {
                    personLinks.Add(new MediaItemPerson
                    {
                        MediaItemId = item.Id,
                        PersonId = person.Id,
                        Role = InferPersonRole(item.ContentKind),
                        OrderIndex = 0
                    });
                }
            }

            if (personLinks.Count > 0)
            {
                _db.MediaItemPeople.AddRange(personLinks);
                await _db.SaveChangesAsync(cancellationToken);
            }

            _db.ChangeTracker.Clear();
        }

        // Step D: Update MediaFiles with MediaItemId, StorageEndpointId, RelativePath, MediaType, Container, FileStatus, LastSeenAt.
        var activeItemIds = new HashSet<int>();
        foreach (var file in eligibleFiles)
        {
            if (!file.IsDeleted && fileIdToMediaItemId.TryGetValue(file.Id, out var itemId))
            {
                activeItemIds.Add(itemId);
            }
        }

        var eligibleIds = eligibleFiles.Select(f => f.Id).ToList();
        for (var offset = 0; offset < eligibleIds.Count; offset += batchSize)
        {
            var idChunk = eligibleIds.Skip(offset).Take(batchSize).ToList();
            var trackedFiles = await _db.MediaFiles
                .Where(m => idChunk.Contains(m.Id))
                .ToListAsync(cancellationToken);

            foreach (var mf in trackedFiles)
            {
                if (fileIdToMediaItemId.TryGetValue(mf.Id, out var itemId))
                {
                    mf.MediaItemId = itemId;
                }

                if (!mf.StorageEndpointId.HasValue && endpointIdByScanSourceId.TryGetValue(mf.ScanSourceId, out var epId))
                {
                    mf.StorageEndpointId = epId;
                }

                if (string.IsNullOrWhiteSpace(mf.RelativePath) && scanSourceById.TryGetValue(mf.ScanSourceId, out var src))
                {
                    mf.RelativePath = ComputeRelativePath(mf.FilePath, src.Path);
                }

                var detectedType = MediaFileFilter.GetMediaType(mf.FilePath);
                mf.MediaType = detectedType;

                if (string.IsNullOrWhiteSpace(mf.Container))
                {
                    var ext = Path.GetExtension(mf.FilePath).TrimStart('.').ToLowerInvariant();
                    if (!string.IsNullOrEmpty(ext))
                    {
                        mf.Container = ext;
                    }
                }

                if (!mf.IsDeleted)
                {
                    mf.FileStatus = "Online";
                    mf.LastSeenAt ??= now;
                }
                else
                {
                    // Referenced soft-deleted file: if merged into an item with an active copy, mark Deleted;
                    // otherwise preserve as Missing so user assets remain intact and visibly offline.
                    mf.FileStatus = mf.MediaItemId.HasValue && activeItemIds.Contains(mf.MediaItemId.Value)
                        ? "Deleted"
                        : "Missing";
                }
            }

            await _db.SaveChangesAsync(cancellationToken);
            _db.ChangeTracker.Clear();
        }

        // Mark unreferenced soft-deleted rows as FileStatus = "Deleted" without physically deleting them.
        for (var offset = 0; offset < unreferencedDeletedIds.Count; offset += batchSize)
        {
            var idChunk = unreferencedDeletedIds.Skip(offset).Take(batchSize).ToList();
            var deletedFiles = await _db.MediaFiles
                .Where(m => idChunk.Contains(m.Id) && m.FileStatus != "Deleted")
                .ToListAsync(cancellationToken);

            if (deletedFiles.Count > 0)
            {
                foreach (var mf in deletedFiles)
                {
                    mf.FileStatus = "Deleted";
                }
                await _db.SaveChangesAsync(cancellationToken);
                _db.ChangeTracker.Clear();
            }
        }

        // Step E: Rebind all 7 user & external asset tables to MediaItemId (zero-loss).
        report.FavoritesRebound = await RebindAssetsAsync(
            _db.Favorites.Where(x => x.MediaItemId == null),
            x => x.MediaFileId,
            (x, itemId) => x.MediaItemId = itemId,
            fileIdToMediaItemId,
            batchSize,
            cancellationToken);

        report.PlaylistSongsRebound = await RebindAssetsAsync(
            _db.PlaylistSongs.Where(x => x.MediaItemId == null),
            x => x.MediaFileId,
            (x, itemId) => x.MediaItemId = itemId,
            fileIdToMediaItemId,
            batchSize,
            cancellationToken);

        report.PlayHistoriesRebound = await RebindAssetsAsync(
            _db.PlayHistories.Where(x => x.MediaItemId == null),
            x => x.MediaFileId,
            (x, itemId) => x.MediaItemId = itemId,
            fileIdToMediaItemId,
            batchSize,
            cancellationToken);

        report.LyricsRebound = await RebindAssetsAsync(
            _db.Lyrics.Where(x => x.MediaItemId == null),
            x => x.MediaFileId,
            (x, itemId) => x.MediaItemId = itemId,
            fileIdToMediaItemId,
            batchSize,
            cancellationToken);

        report.MediaIdentitiesRebound = await RebindAssetsAsync(
            _db.MediaIdentities.Where(x => x.MediaItemId == null),
            x => x.MediaFileId,
            (x, itemId) => x.MediaItemId = itemId,
            fileIdToMediaItemId,
            batchSize,
            cancellationToken);

        // Step E2: Recover any legacy orphaned MediaIdentities whose MediaFileId was hard-deleted
        // before v2 (so zero rows remain with MediaItemId == null).
        var orphanIdentities = await _db.MediaIdentities
            .Where(x => x.MediaItemId == null)
            .OrderBy(x => x.Id)
            .ToListAsync(cancellationToken);

        if (orphanIdentities.Count > 0)
        {
            var boundByKey = new Dictionary<string, int>(StringComparer.Ordinal);
            var existingBoundIdentities = await _db.MediaIdentities
                .AsNoTracking()
                .Where(x => x.MediaItemId != null)
                .OrderByDescending(x => x.Confidence)
                .ThenBy(x => x.Id)
                .Select(x => new { x.MediaItemId, x.RecordingId, x.AcoustId })
                .ToListAsync(cancellationToken);

            foreach (var b in existingBoundIdentities)
            {
                if (!string.IsNullOrWhiteSpace(b.RecordingId))
                {
                    var key = $"mb:{b.RecordingId.Trim().ToLowerInvariant()}";
                    boundByKey.TryAdd(key, b.MediaItemId!.Value);
                }
                if (!string.IsNullOrWhiteSpace(b.AcoustId))
                {
                    var key = $"acoustid:{b.AcoustId.Trim().ToLowerInvariant()}";
                    boundByKey.TryAdd(key, b.MediaItemId!.Value);
                }
            }

            var orphanMerged = 0;
            var orphanCreated = 0;
            foreach (var orphan in orphanIdentities)
            {
                string? key = null;
                if (!string.IsNullOrWhiteSpace(orphan.RecordingId))
                {
                    key = $"mb:{orphan.RecordingId.Trim().ToLowerInvariant()}";
                }
                else if (!string.IsNullOrWhiteSpace(orphan.AcoustId))
                {
                    key = $"acoustid:{orphan.AcoustId.Trim().ToLowerInvariant()}";
                }

                if (key != null && boundByKey.TryGetValue(key, out var existingItemId))
                {
                    orphan.MediaItemId = existingItemId;
                    orphanMerged++;
                    report.MediaIdentitiesRebound++;
                    continue;
                }

                var label = !string.IsNullOrWhiteSpace(orphan.RecordingId)
                    ? $"Recovered Identity ({orphan.Provider}:{orphan.RecordingId.Trim()})"
                    : $"Recovered Identity ({orphan.Provider}:#{orphan.Id})";
                var normalized = NormalizeKey(label);
                var recoveredItem = new MediaItem
                {
                    MediaType = "Audio",
                    ContentKind = "Music",
                    CanonicalTitle = label,
                    NormalizedTitle = normalized,
                    SortTitle = normalized,
                    CreatedAt = now,
                    UpdatedAt = now
                };
                _db.MediaItems.Add(recoveredItem);
                await _db.SaveChangesAsync(cancellationToken);

                orphan.MediaItemId = recoveredItem.Id;
                if (key != null)
                {
                    boundByKey[key] = recoveredItem.Id;
                }
                orphanCreated++;
                report.MediaItemsCreated++;
                report.MediaIdentitiesRebound++;
            }

            await _db.SaveChangesAsync(cancellationToken);
            _db.ChangeTracker.Clear();
            report.Notes.Add($"Recovered {orphanIdentities.Count} legacy orphaned MediaIdentities (merged={orphanMerged}, createdMediaItems={orphanCreated}).");
        }

        report.MediaTagsRebound = await RebindAssetsAsync(
            _db.MediaTags.Where(x => x.MediaItemId == null),
            x => x.MediaFileId,
            (x, itemId) => x.MediaItemId = itemId,
            fileIdToMediaItemId,
            batchSize,
            cancellationToken);

        report.MediaExternalReferencesRebound = await RebindAssetsAsync(
            _db.MediaExternalReferences.Where(x => x.MediaItemId == null),
            x => x.MediaFileId,
            (x, itemId) => x.MediaItemId = itemId,
            fileIdToMediaItemId,
            batchSize,
            cancellationToken);

        await tx.CommitAsync(cancellationToken);

        report.Applied = true;
        sw.Stop();
        report.ElapsedMs = sw.ElapsedMilliseconds;
        return report;
    }

    private async Task<HashSet<int>> LoadReferencedMediaFileIdsAsync(CancellationToken cancellationToken)
    {
        var ids = new HashSet<int>();

        foreach (var id in await _db.Favorites.AsNoTracking().Select(x => x.MediaFileId).Distinct().ToListAsync(cancellationToken))
            ids.Add(id);
        foreach (var id in await _db.PlaylistSongs.AsNoTracking().Select(x => x.MediaFileId).Distinct().ToListAsync(cancellationToken))
            ids.Add(id);
        foreach (var id in await _db.PlayHistories.AsNoTracking().Select(x => x.MediaFileId).Distinct().ToListAsync(cancellationToken))
            ids.Add(id);
        foreach (var id in await _db.Lyrics.AsNoTracking().Select(x => x.MediaFileId).Distinct().ToListAsync(cancellationToken))
            ids.Add(id);
        foreach (var id in await _db.MediaIdentities.AsNoTracking().Select(x => x.MediaFileId).Distinct().ToListAsync(cancellationToken))
            ids.Add(id);
        foreach (var id in await _db.MediaTags.AsNoTracking().Select(x => x.MediaFileId).Distinct().ToListAsync(cancellationToken))
            ids.Add(id);
        foreach (var id in await _db.MediaExternalReferences.AsNoTracking().Select(x => x.MediaFileId).Distinct().ToListAsync(cancellationToken))
            ids.Add(id);

        return ids;
    }

    private async Task<int> RebindAssetsAsync<TEntity>(
        IQueryable<TEntity> query,
        Func<TEntity, int> getMediaFileId,
        Action<TEntity, int> setMediaItemId,
        Dictionary<int, int> fileIdToMediaItemId,
        int batchSize,
        CancellationToken cancellationToken) where TEntity : class
    {
        var rows = await query.ToListAsync(cancellationToken);
        var updated = 0;
        var pendingInBatch = 0;

        foreach (var row in rows)
        {
            if (fileIdToMediaItemId.TryGetValue(getMediaFileId(row), out var itemId))
            {
                setMediaItemId(row, itemId);
                updated++;
                pendingInBatch++;

                if (pendingInBatch >= batchSize)
                {
                    await _db.SaveChangesAsync(cancellationToken);
                    pendingInBatch = 0;
                }
            }
        }

        if (pendingInBatch > 0)
        {
            await _db.SaveChangesAsync(cancellationToken);
        }

        _db.ChangeTracker.Clear();
        return updated;
    }

    private static MediaFileSnapshot ChooseRepresentative(List<MediaFileSnapshot> files)
    {
        return files
            .OrderBy(f => f.IsDeleted ? 1 : 0)
            .ThenByDescending(f => !string.IsNullOrWhiteSpace(f.Title) ? 1 : 0)
            .ThenByDescending(f => !IsUnknownPlaceholder(NormalizeKey(f.Artist), isArtist: true) ? 1 : 0)
            .ThenByDescending(f => f.SizeBytes)
            .ThenBy(f => f.Id)
            .First();
    }

    private static (string MediaType, string ContentKind) InferMediaTypeAndContentKind(MediaFileSnapshot file)
    {
        var rawType = MediaFileFilter.GetMediaType(file.FilePath);
        var isVideo = string.Equals(rawType, "video", StringComparison.OrdinalIgnoreCase);
        var mediaType = isVideo ? "Video" : "Audio";

        var corpus = $"{file.FilePath} {file.ParentPath} {file.Album} {file.Genre} {file.Artist}";

        foreach (var kw in LectureKeywords)
        {
            if (corpus.Contains(kw, StringComparison.OrdinalIgnoreCase))
            {
                return (mediaType, "Lecture");
            }
        }

        foreach (var kw in AudiobookKeywords)
        {
            if (corpus.Contains(kw, StringComparison.OrdinalIgnoreCase))
            {
                return (mediaType, "Audiobook");
            }
        }

        if (isVideo)
        {
            var isMv = corpus.Contains("/mv/", StringComparison.OrdinalIgnoreCase)
                       || corpus.Contains("\\mv\\", StringComparison.OrdinalIgnoreCase)
                       || corpus.Contains("music video", StringComparison.OrdinalIgnoreCase);
            return (mediaType, isMv ? "MusicVideo" : "Video");
        }

        return (mediaType, "Music");
    }

    private static string InferCollectionType(string contentKind) => contentKind switch
    {
        "Lecture" => "Course",
        "Audiobook" => "Audiobook",
        _ => "Album"
    };

    private static string InferPersonRole(string contentKind) => contentKind switch
    {
        "Lecture" => "Speaker",
        "Audiobook" => "Narrator",
        _ => "Singer"
    };

    private static bool IsUnknownPlaceholder(string normalized, bool isArtist)
    {
        if (string.IsNullOrWhiteSpace(normalized))
            return true;

        return isArtist
            ? normalized is "unknown artist" or "unknown" or "various artists" or "未知歌手" or "未知"
            : normalized is "unknown album" or "unknown" or "未知专辑" or "未知";
    }

    private static string NormalizeKey(string? value)
    {
        if (string.IsNullOrWhiteSpace(value))
            return string.Empty;

        var normalized = value.Trim().Normalize(NormalizationForm.FormKC).ToLowerInvariant();
        return WhitespaceRegex.Replace(normalized, " ");
    }

    private static (string Host, string ShareName, string BasePath) ParseStorageLocation(string sourcePath, string? credentialHost)
    {
        if (string.IsNullOrWhiteSpace(sourcePath))
            return (credentialHost ?? string.Empty, string.Empty, string.Empty);

        var cleaned = sourcePath.Replace('\\', '/').Trim();
        if (cleaned.StartsWith("smb://", StringComparison.OrdinalIgnoreCase))
        {
            var withoutScheme = cleaned["smb://".Length..].TrimStart('/');
            var parts = withoutScheme.Split('/', StringSplitOptions.RemoveEmptyEntries);
            var host = parts.Length > 0 ? parts[0] : (credentialHost ?? string.Empty);
            var share = parts.Length > 1 ? parts[1] : string.Empty;
            var basePath = parts.Length > 2 ? string.Join('/', parts.Skip(2)) : string.Empty;
            return (host, share, basePath);
        }

        return (credentialHost ?? string.Empty, string.Empty, cleaned);
    }

    private static string? ComputeRelativePath(string filePath, string sourcePath)
    {
        if (string.IsNullOrWhiteSpace(filePath))
            return null;

        var normFile = filePath.Replace('\\', '/');
        var normSource = (sourcePath ?? string.Empty).Replace('\\', '/').TrimEnd('/');

        if (!string.IsNullOrEmpty(normSource) &&
            normFile.StartsWith(normSource + "/", StringComparison.OrdinalIgnoreCase))
        {
            return normFile[(normSource.Length + 1)..];
        }

        return normFile;
    }

    private sealed record MediaFileSnapshot(
        int Id,
        string FilePath,
        string ParentPath,
        string Title,
        string Artist,
        string Album,
        string Genre,
        int Year,
        TimeSpan Duration,
        long SizeBytes,
        bool IsDeleted,
        int ScanSourceId,
        int? MediaItemId,
        int? StorageEndpointId,
        string? ContentHash,
        string? AudioFingerprint,
        string FileStatus);

    private sealed class ReconciliationGroup
    {
        public ReconciliationGroup(string key, string reason, int? existingMediaItemId)
        {
            Key = key;
            Reason = reason;
            ExistingMediaItemId = existingMediaItemId;
        }

        public string Key { get; }
        public string Reason { get; }
        public int? ExistingMediaItemId { get; }
        public List<MediaFileSnapshot> Files { get; } = new();
    }
}
