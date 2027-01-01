using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using TagLib;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services.StorageRead;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;

namespace WebMusic.Backend.Services;

public class ScannerService
{
    private const long FullHashThresholdBytes = 2L * 1024 * 1024; // 2 MB
    private const int SampleSegmentBytes = 64 * 1024; // 64 KB per head/mid/tail segment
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

    private readonly AppDbContext _context;
    private readonly ISmbService _smbService;
    private readonly ILogger<ScannerService> _logger;
    private readonly IServiceScopeFactory _scopeFactory;
    private readonly ScanStateService _scanState;
    private readonly IMediaAutoTaggingService _autoTagging;
    private readonly IStorageReadRouter? _readRouter;
    private readonly DirectoryTreeIndexCache? _directoryTreeCache;
    private readonly DirectoryEpisodeOrderCache? _episodeOrderCache;

    public ISmbService SmbService => _smbService;

    public ScannerService(
        AppDbContext context,
        ISmbService smbService,
        ILogger<ScannerService> logger,
        IServiceScopeFactory scopeFactory,
        ScanStateService scanState,
        IMediaAutoTaggingService? autoTagging = null,
        IStorageReadRouter? readRouter = null,
        DirectoryTreeIndexCache? directoryTreeCache = null,
        DirectoryEpisodeOrderCache? episodeOrderCache = null)
    {
        _context = context;
        _smbService = smbService;
        _logger = logger;
        _scopeFactory = scopeFactory;
        _scanState = scanState;
        _autoTagging = autoTagging ?? new MediaAutoTaggingService(context);
        _readRouter = readRouter;
        _directoryTreeCache = directoryTreeCache;
        _episodeOrderCache = episodeOrderCache;
    }

    private Stream? OpenReadStream(ScanSource source, string path) =>
        _readRouter != null
            ? _readRouter.OpenFile(source, path, _smbService)?.Stream
            : _smbService.OpenFile(source, path);

    public async Task<int> ScanSourceAsync(int sourceId)
    {
        int count = 0;
        var source = await _context.ScanSources
            .Include(s => s.StorageCredential)
            .FirstOrDefaultAsync(s => s.Id == sourceId);

        if (source == null) return 0;

        _logger.LogInformation($"Starting scan for source: {source.Name}");

        try
        {
            List<string> filePaths;
            string listBackend = StorageReadBackend.Smb;
            if (_readRouter != null)
            {
                var listResult = _readRouter.ListFiles(source, "", _smbService);
                listBackend = listResult.BackendUsed;
                if (!listResult.Succeeded)
                {
                    _logger.LogError(
                        "Scan aborted for source={SourceId} because file enumeration failed via backend={Backend}: {Reason}",
                        source.Id, listBackend, listResult.FailureReason);
                    return 0;
                }
                filePaths = listResult.Files;
            }
            else
            {
                filePaths = _smbService.ListFiles(source, "").ToList();
            }

            _logger.LogInformation("Scan listed {Count} files for source={SourceId} via backend={Backend}",
                filePaths.Count, source.Id, listBackend);
            var currentSourcePaths = new HashSet<string>(filePaths, StringComparer.Ordinal);

            // Pre-fetch existing online paths for this Source/Credential to avoid N+1 DB calls.
            // IMPORTANT: Pending discovery stubs (FileHash starting with "nohash_discovery_") MUST NOT
            // be skipped — full scans backfill them in-place so short plays or restarts never leave
            // permanent incomplete metadata.
            var existingRows = await _context.MediaFiles
                .AsNoTracking()
                .Where(m => m.ScanSourceId == source.Id || (source.StorageCredentialId != null && m.ScanSource!.StorageCredentialId == source.StorageCredentialId))
                .Where(m => !m.IsDeleted && m.FileStatus == "Online")
                .Select(m => new { m.Id, m.FilePath, m.FileHash, m.ScanSourceId })
                .ToListAsync();

            var existingPaths = new HashSet<string>(StringComparer.Ordinal);
            var pendingDiscoveryByPath = new Dictionary<string, int>(StringComparer.Ordinal);
            foreach (var row in existingRows)
            {
                if (MediaFileFilter.IsDiscoveryPendingHash(row.FileHash))
                {
                    if (row.ScanSourceId == source.Id && !pendingDiscoveryByPath.ContainsKey(row.FilePath))
                    {
                        pendingDiscoveryByPath[row.FilePath] = row.Id;
                    }
                }
                else
                {
                    existingPaths.Add(row.FilePath);
                }
            }

            var addedSinceLastCacheInvalidate = 0;
            var lastCacheInvalidateUtc = DateTime.UtcNow;

            foreach (var path in filePaths)
            {
                if (pendingDiscoveryByPath.TryGetValue(path, out var pendingId))
                {
                    try
                    {
                        var backfillRes = await CompletePendingDiscoveryBackfillAsync(pendingId);
                        if (backfillRes == DiscoveryBackfillOutcome.Completed)
                        {
                            existingPaths.Add(path);
                            count++;
                        }
                    }
                    catch (Exception ex)
                    {
                        _logger.LogWarning(ex, "Full scan failed to backfill pending discovery file {Path} (Id={Id})", path, pendingId);
                    }
                    continue;
                }

                if (existingPaths.Contains(path))
                {
                    continue;
                }

                try
                {
                    bool addedOrRelinked = await ScanFileAsync(source, path, existingPaths, currentSourcePaths);
                    if (addedOrRelinked)
                    {
                        existingPaths.Add(path);
                        count++;
                        addedSinceLastCacheInvalidate++;
                        if (count % 20 == 0)
                        {
                            try
                            {
                                await _context.SaveChangesAsync();
                                _scanState.UpdateProgress(count);

                                // Batch-throttled invalidation during large scans: never invalidate per song.
                                if (_directoryTreeCache != null &&
                                    addedSinceLastCacheInvalidate >= 200 &&
                                    (DateTime.UtcNow - lastCacheInvalidateUtc) >= TimeSpan.FromSeconds(5))
                                {
                                    _directoryTreeCache.InvalidateSource(source.Id);
                                    addedSinceLastCacheInvalidate = 0;
                                    lastCacheInvalidateUtc = DateTime.UtcNow;
                                }
                            }
                            catch (Exception dbEx)
                            {
                                _logger.LogError(dbEx, $"DB Batch Save Failed: {dbEx.InnerException?.Message ?? dbEx.Message}");
                            }
                        }
                    }
                }
                catch (Exception ex)
                {
                    _logger.LogError(ex, $"Error processing file {path}");
                }
            }

            // Mark files on this source that are no longer present as Missing (never physically delete).
            // Safety guard: if enumeration returned 0 files for a source that previously had Online files,
            // treat it as a likely offline/failed enumeration and refuse to mass-mark the whole library Missing.
            var vanishedFiles = await _context.MediaFiles
                .Where(m => m.ScanSourceId == source.Id && !m.IsDeleted && m.FileStatus == "Online")
                .ToListAsync();

            var missingMarkedCount = 0;
            if (currentSourcePaths.Count == 0 && vanishedFiles.Count > 0)
            {
                _logger.LogWarning(
                    "Scan for source={SourceId} via backend={Backend} returned 0 files while {OnlineCount} rows are Online; skipping Missing sweep to avoid mass-marking on failed enumeration.",
                    source.Id, listBackend, vanishedFiles.Count);
            }
            else
            {
                foreach (var vf in vanishedFiles)
                {
                    if (!currentSourcePaths.Contains(vf.FilePath))
                    {
                        vf.FileStatus = "Missing";
                        missingMarkedCount++;
                    }
                }
            }

            try
            {
                await _context.SaveChangesAsync();
                if (count > 0 || missingMarkedCount > 0)
                {
                    _directoryTreeCache?.InvalidateSource(source.Id);
                    _episodeOrderCache?.InvalidateAll();
                }
            }
            catch (Exception dbEx)
            {
                _logger.LogError(dbEx, $"Final DB Save Failed: {dbEx.InnerException?.Message ?? dbEx.Message}");
            }

            _logger.LogInformation($"Scan completed. Added/relinked {count} files.");
            return count;
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Scan failed.");
            return 0;
        }
    }

    public Task<bool> ScanFileAsync(ScanSource source, string path, HashSet<string>? existingPaths = null)
        => ScanFileAsync(source, path, existingPaths, currentSourcePaths: null);

    public async Task<bool> ScanFileAsync(
        ScanSource source,
        string path,
        HashSet<string>? existingPaths,
        HashSet<string>? currentSourcePaths)
    {
        if (!MediaFileFilter.IsSupportedMediaFile(path)) return false;
        if (existingPaths != null && existingPaths.Contains(path)) return false;

        using var stream = OpenReadStream(source, path);
        if (stream == null) return false;

        string normalizedPath = path.Replace('\\', '/');
        string parentPath = Path.GetDirectoryName(normalizedPath)?.Replace('\\', '/') ?? "";
        long sizeBytes = stream.Length;

        // Compute true content hash (full SHA-256 for <= 2MB, head+mid+tail+size SHA-256 for larger seekable files).
        // Must run before TagLib and reset stream position to 0.
        string contentHash = await ComputeContentHashAsync(stream);
        string fileHash = $"{contentHash}_{sizeBytes}";

        var now = DateTime.UtcNow;
        var relativePath = ComputeRelativePath(path, source.Path);

        // Check if an existing MediaFile already matches by ContentHash + SizeBytes
        MediaFile? matchedFile = null;
        if (!string.IsNullOrEmpty(contentHash) && !contentHash.StartsWith("nohash_", StringComparison.Ordinal) && sizeBytes > 0)
        {
            matchedFile = await _context.MediaFiles
                .Where(m => m.ContentHash == contentHash && m.SizeBytes == sizeBytes && m.FilePath != path)
                .OrderByDescending(m => m.MediaItemId.HasValue ? 1 : 0)
                .ThenBy(m => m.IsDeleted ? 1 : 0)
                .ThenBy(m => m.Id)
                .FirstOrDefaultAsync();
        }

        if (matchedFile != null)
        {
            var endpoint = await EnsureStorageEndpointAsync(source);
            var linkedItem = await EnsureMediaItemForExistingFileAsync(matchedFile, now);

            bool isMoveOnSameSource = matchedFile.ScanSourceId == source.Id && IsRelinkableMove(source, matchedFile, currentSourcePaths);
            if (isMoveOnSameSource)
            {
                // Relink in-place: preserves MediaFile.Id and MediaItemId (and all user/external references)
                matchedFile.FilePath = path;
                matchedFile.ParentPath = parentPath;
                matchedFile.RelativePath = relativePath;
                matchedFile.StorageEndpointId = endpoint.Id;
                matchedFile.FileHash = fileHash;
                matchedFile.ContentHash = contentHash;
                matchedFile.FileStatus = "Online";
                matchedFile.IsDeleted = false;
                matchedFile.DeletedAt = null;
                matchedFile.LastSeenAt = now;

                await _autoTagging.ApplyRulesAndInheritanceAsync(linkedItem, path, source.UserId);
                await _context.SaveChangesAsync();
                return true;
            }

            // Otherwise it's a valid replica/copy (e.g., on another StorageEndpoint or original still exists):
            // create a new MediaFile bound to the EXISTING MediaItemId instead of creating a duplicate MediaItem.
            var replica = new MediaFile
            {
                FilePath = path,
                ParentPath = parentPath,
                RelativePath = relativePath,
                FileHash = fileHash,
                ContentHash = contentHash,
                Title = matchedFile.Title,
                Artist = matchedFile.Artist,
                Album = matchedFile.Album,
                Genre = matchedFile.Genre,
                Year = matchedFile.Year,
                Duration = matchedFile.Duration,
                SizeBytes = sizeBytes,
                ScanSourceId = source.Id,
                StorageEndpointId = endpoint.Id,
                MediaItemId = linkedItem.Id,
                MediaType = MediaFileFilter.GetMediaType(path),
                Container = Path.GetExtension(path).TrimStart('.').ToLowerInvariant(),
                // Same ContentHash + SizeBytes means the same audio stream: reuse the probed
                // properties instead of re-reading the replica over SMB.
                AudioCodec = matchedFile.AudioCodec,
                BitrateKbps = matchedFile.BitrateKbps,
                SampleRateHz = matchedFile.SampleRateHz,
                BitDepth = matchedFile.BitDepth,
                Channels = matchedFile.Channels,
                Width = matchedFile.Width,
                Height = matchedFile.Height,
                AudioMetadataCheckedAt = matchedFile.AudioMetadataCheckedAt ?? now,
                FileStatus = "Online",
                LastSeenAt = now,
                AddedAt = now
            };

            _context.MediaFiles.Add(replica);
            await _autoTagging.ApplyRulesAndInheritanceAsync(linkedItem, path, source.UserId);
            await _context.SaveChangesAsync();
            return true;
        }

        // Brand-new file: parse metadata via TagLib
        string title = Path.GetFileNameWithoutExtension(path);
        string artist = "Unknown Artist";
        string album = "Unknown Album";
        string genre = MediaFileFilter.IsSupportedVideoFile(path) ? "MV" : "Unknown Genre";
        int year = 0;
        TimeSpan duration = TimeSpan.Zero;
        int? bitrateKbps = null;
        int? sampleRateHz = null;
        int? channels = null;
        int? width = null;
        int? height = null;
        string? audioCodec = null;
        int? bitDepth = null;

        try
        {
            if (stream.CanSeek)
            {
                stream.Seek(0, SeekOrigin.Begin);
            }
            var fileAbstraction = new StreamFileAbstraction(path, stream);
            using var tfile = TagLib.File.Create(fileAbstraction);
            var tag = tfile.Tag;
            if (!string.IsNullOrWhiteSpace(tag.Title)) title = tag.Title;
            if (!string.IsNullOrWhiteSpace(tag.FirstPerformer)) artist = tag.FirstPerformer;
            if (!string.IsNullOrWhiteSpace(tag.Album)) album = tag.Album;
            if (!string.IsNullOrWhiteSpace(tag.FirstGenre)) genre = tag.FirstGenre;
            if (tag.Year > 0) year = (int)tag.Year;
            if (tfile.Properties != null)
            {
                if (tfile.Properties.Duration.TotalSeconds > 0) duration = tfile.Properties.Duration;
                if (tfile.Properties.AudioBitrate > 0) bitrateKbps = tfile.Properties.AudioBitrate;
                if (tfile.Properties.AudioSampleRate > 0) sampleRateHz = tfile.Properties.AudioSampleRate;
                if (tfile.Properties.AudioChannels > 0) channels = tfile.Properties.AudioChannels;
                if (tfile.Properties.VideoWidth > 0) width = tfile.Properties.VideoWidth;
                if (tfile.Properties.VideoHeight > 0) height = tfile.Properties.VideoHeight;

                var audio = AudioStreamProbe.Read(tfile.Properties);
                audioCodec = audio?.Codec;
                bitDepth = audio?.BitDepth;
            }
        }
        catch (Exception ex)
        {
            if (IsTransientIoException(ex))
            {
                _logger.LogWarning(ex, "Transient IO/network failure while reading metadata for {Path}. Leaving unindexed for retry.", path);
                throw;
            }

            if (!MediaFileFilter.IsSupportedVideoFile(path))
            {
                _logger.LogWarning(ex, "TagLib parsing failed for audio file {Path}. File skipped.", path);
                throw;
            }

            _logger.LogInformation("TagLib did not parse video container metadata for {Path} ({Error}), using filename fallback.", path, ex.GetType().Name);
        }

        var storageEndpoint = await EnsureStorageEndpointAsync(source);
        var (mediaType, contentKind) = InferMediaTypeAndContentKind(path, parentPath, album, genre, artist);

        // Resolve or create Collection if album is known
        int? collectionId = null;
        var normAlbum = NormalizeKey(album);
        if (!IsUnknownPlaceholder(normAlbum, isArtist: false))
        {
            var colType = InferCollectionType(contentKind);
            var existingCol = await _context.Collections
                .FirstOrDefaultAsync(c => c.CollectionType == colType && c.NormalizedTitle == normAlbum);
            if (existingCol == null)
            {
                existingCol = new Collection
                {
                    CollectionType = colType,
                    Title = album.Trim(),
                    NormalizedTitle = normAlbum,
                    ReleaseYear = year > 0 ? year : null,
                    CreatedAt = now,
                    UpdatedAt = now
                };
                _context.Collections.Add(existingCol);
                await _context.SaveChangesAsync();
            }
            collectionId = existingCol.Id;
        }

        // Create Layer 2 MediaItem
        var normalizedTitle = NormalizeKey(title);
        var mediaItem = new MediaItem
        {
            MediaType = mediaType,
            ContentKind = contentKind,
            CanonicalTitle = title.Trim(),
            NormalizedTitle = normalizedTitle,
            SortTitle = normalizedTitle,
            DurationMs = duration > TimeSpan.Zero ? (long)duration.TotalMilliseconds : null,
            ReleaseYear = year > 0 ? year : null,
            CollectionId = collectionId,
            CreatedAt = now,
            UpdatedAt = now
        };
        _context.MediaItems.Add(mediaItem);
        await _context.SaveChangesAsync();

        // Link Person from tag artist if non-placeholder
        var normArtist = NormalizeKey(artist);
        if (!IsUnknownPlaceholder(normArtist, isArtist: true))
        {
            var person = await _context.People.FirstOrDefaultAsync(p => p.NormalizedName == normArtist);
            if (person == null)
            {
                person = new Person
                {
                    Name = artist.Trim(),
                    NormalizedName = normArtist,
                    AliasesJson = "[]",
                    CreatedAt = now,
                    UpdatedAt = now
                };
                _context.People.Add(person);
                await _context.SaveChangesAsync();
            }

            _context.MediaItemPeople.Add(new MediaItemPerson
            {
                MediaItemId = mediaItem.Id,
                PersonId = person.Id,
                Role = InferPersonRole(contentKind),
                OrderIndex = 0
            });
        }

        // Create Layer 1 MediaFile
        var media = new MediaFile
        {
            FilePath = path,
            ParentPath = parentPath,
            RelativePath = relativePath,
            FileHash = fileHash,
            ContentHash = contentHash,
            Title = title,
            Artist = artist,
            Album = album,
            Genre = genre,
            Year = year,
            Duration = duration,
            SizeBytes = sizeBytes,
            ScanSourceId = source.Id,
            StorageEndpointId = storageEndpoint.Id,
            MediaItemId = mediaItem.Id,
            MediaType = MediaFileFilter.GetMediaType(path),
            Container = Path.GetExtension(path).TrimStart('.').ToLowerInvariant(),
            BitrateKbps = bitrateKbps,
            SampleRateHz = sampleRateHz,
            Channels = channels,
            AudioCodec = audioCodec,
            BitDepth = bitDepth,
            AudioMetadataCheckedAt = now,
            Width = width,
            Height = height,
            FileStatus = "Online",
            LastSeenAt = now,
            AddedAt = now
        };

        _context.MediaFiles.Add(media);
        await _context.SaveChangesAsync();

        // Apply AutoTagRules and Collection-level attribute inheritance
        await _autoTagging.ApplyRulesAndInheritanceAsync(mediaItem, path, source.UserId);
        await _context.SaveChangesAsync();

        return true;
    }

    // Overload for single file save (called by Controller)
    public async Task IndexSingleFileAsync(int sourceId, string path)
    {
        if (!MediaFileFilter.IsSupportedMediaFile(path)) return;
        var source = await _context.ScanSources
            .Include(s => s.StorageCredential)
            .FirstOrDefaultAsync(s => s.Id == sourceId);
        if (source == null) return;

        bool added = await ScanFileAsync(source, path);
        if (added) await _context.SaveChangesAsync();
    }

    public sealed record DiscoveryRegisterResult(
        MediaFile? Media,
        bool WasNewlyRegistered,
        bool NeedsBackfill,
        string? ErrorCode = null,
        string? ErrorMessage = null);

    public static string GenerateDiscoveryPendingHash() => $"nohash_discovery_{Guid.NewGuid():N}";

    /// <summary>
    /// Idempotent, fast media registration for live NAS discovery (<c>POST /api/files/prepare-play</c>
    /// and <c>POST /api/files/sync-directory</c>).
    ///
    /// - Zero full-file stream reads, zero hashing, zero TagLib probing on the hot playback path.
    /// - Writes a globally unique <c>nohash_discovery_{guid}</c> FileHash and <c>ContentHash = null</c>
    ///   so pending records never collide in deduplication and survive restarts for guaranteed backfill.
    /// - Respects BOTH unique constraints (<c>FilePath</c> and <c>(StorageEndpointId, RelativePath)</c>),
    ///   recovers cleanly from concurrent insert races (<see cref="DbUpdateException"/>), revives
    ///   soft-deleted rows in-place, rejects zero-byte files, and never leaks rows from unauthorized sources.
    /// </summary>
    public async Task<DiscoveryRegisterResult> EnsureDiscoveredFileRegisteredAsync(
        ScanSource source,
        string shareRelativeFilePath,
        long? sizeBytesHint,
        int callerUserId,
        bool callerIsAdmin,
        CancellationToken cancellationToken = default,
        string? sourceRelativeFilePath = null)
    {
        var normalizedPath = (shareRelativeFilePath ?? string.Empty).Replace('\\', '/').Trim('/');
        if (string.IsNullOrWhiteSpace(normalizedPath))
        {
            return new DiscoveryRegisterResult(null, false, false, "invalid_path", "文件路径不能为空");
        }
        if (MediaFileFilter.IsTemporaryDownloadFile(normalizedPath) || MediaFileFilter.IsIgnoredSystemFile(normalizedPath))
        {
            return new DiscoveryRegisterResult(null, false, false, "temporary_file", "文件正在下载中或为系统隐藏文件，暂无法播放");
        }
        if (!MediaFileFilter.IsSupportedMediaFile(normalizedPath))
        {
            return new DiscoveryRegisterResult(null, false, false, "unsupported_media", "暂不支持播放此文件类型");
        }

        // P0 (3.2A.1): Always verify file existence, type, and real size server-side from storage.
        // Never trust client-supplied sizeBytes to create or mutate MediaFile records.
        var probeItem = TryLookupLiveDirectoryEntry(source, normalizedPath, sourceRelativeFilePath);
        if (probeItem == null)
        {
            return new DiscoveryRegisterResult(null, false, false, "file_not_found", "存储中未找到该文件或无法访问，请刷新目录后重试");
        }
        if (!string.Equals(probeItem.Type, "File", StringComparison.OrdinalIgnoreCase))
        {
            return new DiscoveryRegisterResult(null, false, false, "invalid_path", "目标路径不是普通媒体文件");
        }
        if (!probeItem.SizeBytes.HasValue || probeItem.SizeBytes.Value <= 0)
        {
            return new DiscoveryRegisterResult(null, false, false, "zero_byte_file", "文件大小为 0 字节（可能仍在下载初始化），暂无法播放");
        }
        var verifiedSize = probeItem.SizeBytes.Value;

        var endpoint = await EnsureStorageEndpointAsync(source);
        var relativePath = ComputeRelativePath(normalizedPath, source.Path);
        var parentPath = Path.GetDirectoryName(normalizedPath)?.Replace('\\', '/') ?? string.Empty;

        for (var attempt = 0; attempt < 2; attempt++)
        {
            // Lookup honoring BOTH unique indexes: (StorageEndpointId, RelativePath) and global FilePath.
            var existing = await FindExistingMediaByIdentityAsync(endpoint.Id, relativePath, normalizedPath, cancellationToken);
            if (existing != null)
            {
                // Authorization check: NEVER leak a file belonging to another user's private ScanSource!
                var ownerSource = existing.ScanSource;
                var canAccessExisting = ownerSource == null
                    || ownerSource.UserId == null
                    || ownerSource.UserId == callerUserId
                    || callerIsAdmin;
                if (!canAccessExisting)
                {
                    return new DiscoveryRegisterResult(null, false, false, "path_conflict_unauthorized", "无权访问该路径对应的媒体记录");
                }

                // Cross-source path collision guard: if the hit belongs to a DIFFERENT physical share/host,
                // refuse to hand out the wrong NAS file!
                if (existing.ScanSourceId != source.Id && ownerSource != null)
                {
                    WebMusic.Backend.Services.SmbService.ParseSourcePath(source, out var reqHost, out var reqShare, out _);
                    WebMusic.Backend.Services.SmbService.ParseSourcePath(ownerSource, out var hitHost, out var hitShare, out _);
                    if (!string.Equals(reqHost, hitHost, StringComparison.OrdinalIgnoreCase) ||
                        !string.Equals(reqShare, hitShare, StringComparison.OrdinalIgnoreCase))
                    {
                        return new DiscoveryRegisterResult(null, false, false, "path_conflict_cross_nas", "该路径与另一 NAS 扫描源冲突，请改用唯一目录名");
                    }
                }

                var now = DateTime.UtcNow;
                var mutated = false;
                var needsBackfill = MediaFileFilter.IsDiscoveryPendingHash(existing.FileHash);

                // P0 (3.2A.1): Protect explicitly soft-deleted records from silent auto-revival.
                if (existing.IsDeleted)
                {
                    return new DiscoveryRegisterResult(null, false, false, "soft_deleted_protected", "该文件已在媒体库中被删除（回收站中），请先由管理员恢复后再播放");
                }

                // Revive previously Missing online record safely in-place, preserving MediaFile.Id & watch history.
                if (!string.Equals(existing.FileStatus, "Online", StringComparison.OrdinalIgnoreCase))
                {
                    existing.FileStatus = "Online";
                    existing.FileHash = GenerateDiscoveryPendingHash();
                    existing.ContentHash = null;
                    existing.LastSeenAt = now;
                    existing.SizeBytes = verifiedSize;
                    mutated = true;
                    needsBackfill = true;
                }
                else if (existing.SizeBytes > 0 && existing.SizeBytes != verifiedSize)
                {
                    // Real file on disk changed (e.g. finished downloading or replaced): invalidate hash & trigger re-probe.
                    existing.SizeBytes = verifiedSize;
                    existing.FileHash = GenerateDiscoveryPendingHash();
                    existing.ContentHash = null;
                    existing.LastSeenAt = now;
                    mutated = true;
                    needsBackfill = true;
                }

                if (existing.StorageEndpointId == null && existing.ScanSourceId == source.Id)
                {
                    existing.StorageEndpointId = endpoint.Id;
                    existing.RelativePath = relativePath;
                    mutated = true;
                }

                if (mutated)
                {
                    await _context.SaveChangesAsync(cancellationToken);
                    _directoryTreeCache?.InvalidateSource(existing.ScanSourceId);
                    _episodeOrderCache?.InvalidateAll();
                }

                return new DiscoveryRegisterResult(existing, WasNewlyRegistered: false, NeedsBackfill: needsBackfill);
            }

            // Not present: fast-register lightweight MediaItem + MediaFile in one transaction.
            var regNow = DateTime.UtcNow;
            var title = Path.GetFileNameWithoutExtension(normalizedPath);
            if (string.IsNullOrWhiteSpace(title)) title = Path.GetFileName(normalizedPath);
            var (mediaType, contentKind) = InferMediaTypeAndContentKind(normalizedPath, parentPath, string.Empty, string.Empty, string.Empty);
            var normalizedTitle = NormalizeKey(title);

            try
            {
                var mediaItem = new MediaItem
                {
                    MediaType = mediaType,
                    ContentKind = contentKind,
                    CanonicalTitle = title.Trim(),
                    NormalizedTitle = normalizedTitle,
                    SortTitle = normalizedTitle,
                    CreatedAt = regNow,
                    UpdatedAt = regNow
                };
                _context.MediaItems.Add(mediaItem);
                await _context.SaveChangesAsync(cancellationToken);

                var newMedia = new MediaFile
                {
                    FilePath = normalizedPath,
                    ParentPath = parentPath,
                    RelativePath = relativePath,
                    FileHash = GenerateDiscoveryPendingHash(),
                    ContentHash = null,
                    Title = title.Trim(),
                    Artist = "Unknown Artist",
                    Album = "Unknown Album",
                    Genre = "Unknown",
                    Year = 0,
                    Duration = TimeSpan.Zero,
                    SizeBytes = verifiedSize,
                    ScanSourceId = source.Id,
                    StorageEndpointId = endpoint.Id,
                    MediaItemId = mediaItem.Id,
                    MediaType = MediaFileFilter.GetMediaType(normalizedPath),
                    Container = Path.GetExtension(normalizedPath).TrimStart('.').ToLowerInvariant(),
                    FileStatus = "Online",
                    IsDeleted = false,
                    LastSeenAt = regNow,
                    AddedAt = regNow
                };
                _context.MediaFiles.Add(newMedia);
                await _context.SaveChangesAsync(cancellationToken);

                _directoryTreeCache?.InvalidateSource(source.Id);
                _episodeOrderCache?.InvalidateAll();

                return new DiscoveryRegisterResult(newMedia, WasNewlyRegistered: true, NeedsBackfill: true);
            }
            catch (DbUpdateException ex) when (attempt == 0)
            {
                // Concurrent dual-device click or parallel full scan inserted the same file first.
                // Clear tracked entities and loop once to cleanly load and return the committed record.
                _logger.LogInformation(ex, "Concurrent fast-registration collision for {Path}; re-querying committed row.", normalizedPath);
                _context.ChangeTracker.Clear();
            }
        }

        return new DiscoveryRegisterResult(null, false, false, "registration_conflict", "并发登记冲突，请稍后重试");
    }

    private async Task<MediaFile?> FindExistingMediaByIdentityAsync(
        int storageEndpointId,
        string? relativePath,
        string normalizedFilePath,
        CancellationToken ct)
    {
        MediaFile? found = null;
        if (!string.IsNullOrWhiteSpace(relativePath))
        {
            found = await _context.MediaFiles
                .Include(m => m.ScanSource).ThenInclude(s => s!.StorageCredential)
                .Include(m => m.StorageEndpoint)
                .FirstOrDefaultAsync(m => m.StorageEndpointId == storageEndpointId && m.RelativePath == relativePath, ct);
        }

        if (found == null)
        {
            found = await _context.MediaFiles
                .Include(m => m.ScanSource).ThenInclude(s => s!.StorageCredential)
                .Include(m => m.StorageEndpoint)
                .FirstOrDefaultAsync(m => m.FilePath == normalizedFilePath, ct);
        }

        return found;
    }

    private BrowsableItem? TryLookupLiveDirectoryEntry(
        ScanSource source,
        string shareRelativeFilePath,
        string? sourceRelativeFilePath = null)
    {
        try
        {
            var normShareFile = (shareRelativeFilePath ?? string.Empty).Replace('\\', '/').Trim('/');
            var fileName = Path.GetFileName(normShareFile);
            var shareRelDir = Path.GetDirectoryName(normShareFile)?.Replace('\\', '/').Trim('/') ?? string.Empty;

            // When the caller already knows the source-relative browse path (e.g. PreparePlay / SyncDirectory),
            // use its parent directly so legitimate subfolders matching baseDir (e.g. DataSync/media/media/...)
            // are never over-stripped or double-prefixed.
            string relFromSource;
            if (!string.IsNullOrWhiteSpace(sourceRelativeFilePath))
            {
                var normSrcRel = sourceRelativeFilePath.Replace('\\', '/').Trim('/');
                relFromSource = Path.GetDirectoryName(normSrcRel)?.Replace('\\', '/').Trim('/') ?? string.Empty;
            }
            else
            {
                relFromSource = DeriveSourceRelativeDirectory(source, shareRelDir);
            }

            List<BrowsableItem> entries;
            if (_readRouter != null)
            {
                entries = _readRouter.ListContents(source, relFromSource, _smbService, out _);
            }
            else if (source.StorageCredential != null)
            {
                WebMusic.Backend.Services.SmbService.ParseSourcePath(source, out _, out var share, out _);
                var fullDir = string.IsNullOrEmpty(shareRelDir) ? share : $"{share}/{shareRelDir}";
                entries = _smbService.ListContents(source.StorageCredential, fullDir);
            }
            else
            {
                return null;
            }

            return entries.FirstOrDefault(e =>
                string.Equals(e.Type, "File", StringComparison.OrdinalIgnoreCase) &&
                string.Equals(e.Name, fileName, StringComparison.OrdinalIgnoreCase));
        }
        catch (Exception ex)
        {
            _logger.LogWarning(
                ex,
                "[Discovery] TryLookupLiveDirectoryEntry failed: sourceId={SourceId} shareRelPath={ShareRelPath} srcRelPath={SrcRelPath}",
                source.Id,
                shareRelativeFilePath,
                sourceRelativeFilePath);
            return null;
        }
    }

    internal static string DeriveSourceRelativeDirectory(ScanSource source, string shareRelativeDir)
    {
        var normDir = (shareRelativeDir ?? string.Empty).Replace('\\', '/').Trim('/');
        if (string.IsNullOrEmpty(normDir)) return string.Empty;

        WebMusic.Backend.Services.SmbService.ParseSourcePath(source, out _, out _, out var baseDir);
        var normBase = (baseDir ?? string.Empty).Replace('\\', '/').Trim('/');
        if (!string.IsNullOrEmpty(normBase))
        {
            if (normDir.Equals(normBase, StringComparison.OrdinalIgnoreCase))
            {
                return string.Empty;
            }
            if (normDir.StartsWith(normBase + "/", StringComparison.OrdinalIgnoreCase))
            {
                return normDir[(normBase.Length + 1)..];
            }
        }

        return ComputeRelativePath(normDir, source.Path) ?? string.Empty;
    }

    /// <summary>
    /// Completes full metadata probing (official content hash, TagLib tags/duration/codecs, and
    /// logical MediaItem dedup relinking) for a pending discovery stub (<c>nohash_discovery_*</c>).
    /// Verifies file stability before hashing so in-flight downloads never pollute official hashes.
    /// </summary>
    public async Task<DiscoveryBackfillOutcome> CompletePendingDiscoveryBackfillAsync(
        int mediaFileId,
        TimeSpan? downloadQuietWindow = null,
        CancellationToken cancellationToken = default)
    {
        var media = await _context.MediaFiles
            .Include(m => m.ScanSource).ThenInclude(s => s!.StorageCredential)
            .Include(m => m.StorageEndpoint)
            .Include(m => m.MediaItem)
            .FirstOrDefaultAsync(m => m.Id == mediaFileId, cancellationToken);

        if (media == null || media.IsDeleted || media.ScanSource == null)
        {
            return DiscoveryBackfillOutcome.AlreadyCompletedOrMissing;
        }
        if (!MediaFileFilter.IsDiscoveryPendingHash(media.FileHash))
        {
            return DiscoveryBackfillOutcome.AlreadyCompletedOrMissing;
        }

        var source = media.ScanSource;
        var quiet = downloadQuietWindow ?? TimeSpan.FromSeconds(10);

        // Stability guard (P1-2): check live entry size & LastModifiedUtc quiet window before hashing.
        var liveEntry = TryLookupLiveDirectoryEntry(source, media.FilePath);
        if (liveEntry != null)
        {
            if (liveEntry.SizeBytes.HasValue && liveEntry.SizeBytes.Value <= 0)
            {
                return DiscoveryBackfillOutcome.DeferredUnstableFile;
            }
            if (liveEntry.LastModifiedUtc.HasValue && (DateTime.UtcNow - liveEntry.LastModifiedUtc.Value) < quiet)
            {
                return DiscoveryBackfillOutcome.DeferredUnstableFile;
            }
        }

        Stream? stream;
        if (_readRouter != null)
        {
            stream = _readRouter.OpenFile(source, media, _smbService)?.Stream;
        }
        else
        {
            stream = _smbService.OpenFile(source, media.FilePath);
        }

        if (stream == null)
        {
            return DiscoveryBackfillOutcome.TransientFailure;
        }

        using (stream)
        {
            var initialSize = stream.CanSeek ? stream.Length : (liveEntry?.SizeBytes ?? 0L);
            if (initialSize <= 0)
            {
                return DiscoveryBackfillOutcome.DeferredUnstableFile;
            }

            // Re-verify size didn't change mid-download if liveEntry reported a different size.
            if (liveEntry?.SizeBytes.HasValue == true && liveEntry.SizeBytes.Value != initialSize)
            {
                return DiscoveryBackfillOutcome.DeferredUnstableFile;
            }

            var contentHash = await ComputeContentHashAsync(stream, cancellationToken);
            var finalSize = stream.CanSeek ? stream.Length : initialSize;
            if (finalSize != initialSize)
            {
                return DiscoveryBackfillOutcome.DeferredUnstableFile;
            }

            var fileHash = $"{contentHash}_{finalSize}";
            string title = string.IsNullOrWhiteSpace(media.Title)
                ? Path.GetFileNameWithoutExtension(media.FilePath)
                : media.Title;
            string artist = media.Artist;
            string album = media.Album;
            string genre = media.Genre;
            int year = media.Year;
            TimeSpan duration = media.Duration;
            int? bitrateKbps = media.BitrateKbps;
            int? sampleRateHz = media.SampleRateHz;
            int? channels = media.Channels;
            int? width = media.Width;
            int? height = media.Height;
            string? audioCodec = media.AudioCodec;
            int? bitDepth = media.BitDepth;

            try
            {
                if (stream.CanSeek) stream.Seek(0, SeekOrigin.Begin);
                var fileAbstraction = new StreamFileAbstraction(media.FilePath, stream);
                using var tfile = TagLib.File.Create(fileAbstraction);
                var tag = tfile.Tag;
                if (!string.IsNullOrWhiteSpace(tag.Title)) title = tag.Title;
                if (!string.IsNullOrWhiteSpace(tag.FirstPerformer)) artist = tag.FirstPerformer;
                if (!string.IsNullOrWhiteSpace(tag.Album)) album = tag.Album;
                if (!string.IsNullOrWhiteSpace(tag.FirstGenre)) genre = tag.FirstGenre;
                if (tag.Year > 0) year = (int)tag.Year;
                if (tfile.Properties != null)
                {
                    if (tfile.Properties.Duration.TotalSeconds > 0) duration = tfile.Properties.Duration;
                    if (tfile.Properties.AudioBitrate > 0) bitrateKbps = tfile.Properties.AudioBitrate;
                    if (tfile.Properties.AudioSampleRate > 0) sampleRateHz = tfile.Properties.AudioSampleRate;
                    if (tfile.Properties.AudioChannels > 0) channels = tfile.Properties.AudioChannels;
                    if (tfile.Properties.VideoWidth > 0) width = tfile.Properties.VideoWidth;
                    if (tfile.Properties.VideoHeight > 0) height = tfile.Properties.VideoHeight;
                    var audio = AudioStreamProbe.Read(tfile.Properties);
                    if (audio != null)
                    {
                        audioCodec = audio.Codec;
                        bitDepth = audio.BitDepth;
                    }
                }
            }
            catch (Exception ex)
            {
                if (IsTransientIoException(ex))
                {
                    return DiscoveryBackfillOutcome.TransientFailure;
                }
                // Video containers or partial tags fall back gracefully to filename metadata.
                _logger.LogDebug(ex, "Discovery backfill TagLib fallback for {Path}", media.FilePath);
            }

            var now = DateTime.UtcNow;
            media.Title = title.Trim();
            media.Artist = artist;
            media.Album = album;
            media.Genre = genre;
            media.Year = year;
            media.Duration = duration;
            media.SizeBytes = finalSize;
            media.ContentHash = contentHash;
            media.FileHash = fileHash;
            media.BitrateKbps = bitrateKbps;
            media.SampleRateHz = sampleRateHz;
            media.Channels = channels;
            media.AudioCodec = audioCodec;
            media.BitDepth = bitDepth;
            media.Width = width;
            media.Height = height;
            media.AudioMetadataCheckedAt = now;
            media.LastSeenAt = now;

            // Deduplicate logical MediaItem if an existing completed file has identical ContentHash + SizeBytes.
            if (!string.IsNullOrEmpty(contentHash) && !contentHash.StartsWith("nohash_", StringComparison.Ordinal))
            {
                var matchedPeer = await _context.MediaFiles
                    .AsNoTracking()
                    .Where(m => m.Id != media.Id && !m.IsDeleted && m.ContentHash == contentHash && m.SizeBytes == finalSize && m.MediaItemId != null)
                    .OrderBy(m => m.Id)
                    .Select(m => m.MediaItemId)
                    .FirstOrDefaultAsync(cancellationToken);

                if (matchedPeer.HasValue && matchedPeer.Value != media.MediaItemId)
                {
                    media.MediaItemId = matchedPeer.Value;
                }
            }

            if (media.MediaItem != null && media.MediaItem.Id == media.MediaItemId)
            {
                var (mt, ck) = InferMediaTypeAndContentKind(media.FilePath, media.ParentPath, album, genre, artist);
                media.MediaItem.MediaType = mt;
                media.MediaItem.ContentKind = ck;
                media.MediaItem.CanonicalTitle = media.Title;
                media.MediaItem.NormalizedTitle = NormalizeKey(media.Title);
                media.MediaItem.SortTitle = media.MediaItem.NormalizedTitle;
                if (duration > TimeSpan.Zero) media.MediaItem.DurationMs = (long)duration.TotalMilliseconds;
                if (year > 0) media.MediaItem.ReleaseYear = year;
                media.MediaItem.UpdatedAt = now;
            }

            await _context.SaveChangesAsync(cancellationToken);
            if (media.MediaItem != null)
            {
                await _autoTagging.ApplyRulesAndInheritanceAsync(media.MediaItem, media.FilePath, source.UserId);
                await _context.SaveChangesAsync(cancellationToken);
            }

            _directoryTreeCache?.InvalidateSource(source.Id);
            return DiscoveryBackfillOutcome.Completed;
        }
    }

    /// <summary>
    /// Computes a reliable content hash (SHA-256) for deduplication and file move/relink anchoring:
    /// - Streams &lt;= 2 MB (or non-seekable): full stream SHA-256.
    /// - Larger seekable streams: head (64 KB) + mid (64 KB) + tail (64 KB) + 8-byte length SHA-256.
    /// Always resets seekable streams back to position 0 before returning.
    /// </summary>
    public static async Task<string> ComputeContentHashAsync(Stream stream, CancellationToken cancellationToken = default)
    {
        try
        {
            using var hasher = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            var buffer = new byte[SampleSegmentBytes];

            if (!stream.CanSeek)
            {
                int read;
                while ((read = await stream.ReadAsync(buffer, 0, buffer.Length, cancellationToken)) > 0)
                {
                    hasher.AppendData(buffer, 0, read);
                }
                return "sha256:" + Convert.ToHexString(hasher.GetHashAndReset()).ToLowerInvariant();
            }

            long length = stream.Length;
            stream.Seek(0, SeekOrigin.Begin);

            if (length <= FullHashThresholdBytes)
            {
                int read;
                while ((read = await stream.ReadAsync(buffer, 0, buffer.Length, cancellationToken)) > 0)
                {
                    hasher.AppendData(buffer, 0, read);
                }
                stream.Seek(0, SeekOrigin.Begin);
                return "sha256:" + Convert.ToHexString(hasher.GetHashAndReset()).ToLowerInvariant();
            }

            // Head 64 KB
            await AppendSegmentAsync(stream, hasher, buffer, 0, SampleSegmentBytes, cancellationToken);

            // Mid 64 KB
            long midOffset = Math.Max(0, (length - SampleSegmentBytes) / 2);
            await AppendSegmentAsync(stream, hasher, buffer, midOffset, SampleSegmentBytes, cancellationToken);

            // Tail 64 KB
            long tailOffset = Math.Max(0, length - SampleSegmentBytes);
            await AppendSegmentAsync(stream, hasher, buffer, tailOffset, SampleSegmentBytes, cancellationToken);

            // Bind exact length so differently sized files with matching sample windows cannot collide
            var lengthBytes = BitConverter.GetBytes(length);
            hasher.AppendData(lengthBytes, 0, lengthBytes.Length);

            stream.Seek(0, SeekOrigin.Begin);
            return "sha256s:" + Convert.ToHexString(hasher.GetHashAndReset()).ToLowerInvariant();
        }
        catch (Exception ex)
        {
            if (IsTransientIoException(ex))
            {
                throw;
            }
            return "nohash_" + (stream.CanSeek ? stream.Length : 0);
        }
    }

    private static async Task AppendSegmentAsync(
        Stream stream,
        IncrementalHash hasher,
        byte[] buffer,
        long offset,
        int targetBytes,
        CancellationToken cancellationToken)
    {
        stream.Seek(offset, SeekOrigin.Begin);
        int remaining = targetBytes;
        while (remaining > 0)
        {
            int read = await stream.ReadAsync(buffer, 0, Math.Min(buffer.Length, remaining), cancellationToken);
            if (read <= 0) break;
            hasher.AppendData(buffer, 0, read);
            remaining -= read;
        }
    }

    private bool IsRelinkableMove(ScanSource source, MediaFile existing, HashSet<string>? currentSourcePaths)
    {
        if (existing.IsDeleted ||
            existing.FileStatus.Equals("Missing", StringComparison.OrdinalIgnoreCase) ||
            existing.FileStatus.Equals("Deleted", StringComparison.OrdinalIgnoreCase) ||
            existing.FileStatus.Equals("Offline", StringComparison.OrdinalIgnoreCase))
        {
            return true;
        }

        if (currentSourcePaths != null)
        {
            return !currentSourcePaths.Contains(existing.FilePath);
        }

        try
        {
            using var probe = OpenReadStream(source, existing.FilePath);
            return probe == null;
        }
        catch (Exception ex) when (!IsTransientIoException(ex))
        {
            return true;
        }
    }

    private async Task<StorageEndpoint> EnsureStorageEndpointAsync(ScanSource source)
    {
        var existing = await _context.StorageEndpoints
            .FirstOrDefaultAsync(e => e.LegacyScanSourceId == source.Id);

        if (existing != null)
        {
            if (string.IsNullOrWhiteSpace(existing.ShareName) || string.IsNullOrWhiteSpace(existing.Host))
            {
                var (repairedHost, repairedShare, repairedBase) = ParseStorageLocation(source.Path, source.StorageCredential?.Host);
                var changed = false;
                if (string.IsNullOrWhiteSpace(existing.Host) && !string.IsNullOrWhiteSpace(repairedHost))
                {
                    existing.Host = repairedHost;
                    changed = true;
                }
                if (string.IsNullOrWhiteSpace(existing.ShareName) && !string.IsNullOrWhiteSpace(repairedShare))
                {
                    existing.ShareName = repairedShare;
                    existing.BasePath = repairedBase;
                    changed = true;
                }
                if (changed)
                {
                    existing.UpdatedAt = DateTime.UtcNow;
                    await _context.SaveChangesAsync();
                }
            }
            return existing;
        }

        var now = DateTime.UtcNow;
        var (host, share, basePath) = ParseStorageLocation(source.Path, source.StorageCredential?.Host);
        var endpoint = new StorageEndpoint
        {
            UserId = source.UserId ?? source.StorageCredential?.UserId,
            Name = string.IsNullOrWhiteSpace(source.Name) ? $"Source-{source.Id}" : source.Name,
            Protocol = string.IsNullOrWhiteSpace(source.Type) ? "SMB" : source.Type,
            Host = host,
            ShareName = share,
            BasePath = basePath,
            AuthData = source.StorageCredential?.AuthData ?? "{}",
            Priority = 100,
            IsReadOnly = false,
            IsOnline = true,
            LegacyScanSourceId = source.Id,
            CreatedAt = now,
            UpdatedAt = now
        };
        _context.StorageEndpoints.Add(endpoint);
        await _context.SaveChangesAsync();
        return endpoint;
    }

    private async Task<MediaItem> EnsureMediaItemForExistingFileAsync(MediaFile file, DateTime now)
    {
        if (file.MediaItemId.HasValue)
        {
            var existing = await _context.MediaItems.FirstOrDefaultAsync(i => i.Id == file.MediaItemId.Value);
            if (existing != null) return existing;
        }

        var (mediaType, contentKind) = InferMediaTypeAndContentKind(file.FilePath, file.ParentPath, file.Album, file.Genre, file.Artist);
        var canonicalTitle = string.IsNullOrWhiteSpace(file.Title)
            ? Path.GetFileNameWithoutExtension(file.FilePath)
            : file.Title.Trim();
        var normalizedTitle = NormalizeKey(canonicalTitle);

        var item = new MediaItem
        {
            MediaType = mediaType,
            ContentKind = contentKind,
            CanonicalTitle = canonicalTitle,
            NormalizedTitle = normalizedTitle,
            SortTitle = normalizedTitle,
            DurationMs = file.Duration > TimeSpan.Zero ? (long)file.Duration.TotalMilliseconds : null,
            ReleaseYear = file.Year > 0 ? file.Year : null,
            CreatedAt = now,
            UpdatedAt = now
        };
        _context.MediaItems.Add(item);
        await _context.SaveChangesAsync();

        file.MediaItemId = item.Id;
        await _context.SaveChangesAsync();
        return item;
    }

    private static (string MediaType, string ContentKind) InferMediaTypeAndContentKind(
        string filePath, string parentPath, string album, string genre, string artist)
    {
        var rawType = MediaFileFilter.GetMediaType(filePath);
        var isVideo = string.Equals(rawType, "video", StringComparison.OrdinalIgnoreCase);
        var mediaType = isVideo ? "Video" : "Audio";

        var corpus = $"{filePath} {parentPath} {album} {genre} {artist}";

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
        if (string.IsNullOrWhiteSpace(normalized)) return true;

        return isArtist
            ? normalized is "unknown artist" or "unknown" or "various artists" or "未知歌手" or "未知"
            : normalized is "unknown album" or "unknown" or "未知专辑" or "未知";
    }

    private static string NormalizeKey(string? value)
    {
        if (string.IsNullOrWhiteSpace(value)) return string.Empty;
        var normalized = value.Trim().Normalize(NormalizationForm.FormKC).ToLowerInvariant();
        return WhitespaceRegex.Replace(normalized, " ");
    }

    internal static (string Host, string ShareName, string BasePath) ParseStorageLocation(string sourcePath, string? credentialHost)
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

        // Relative SMB source path (e.g. "PT", "PT/pter", "DataSync/media"):
        // first segment is the SMB ShareName, remaining segments form BasePath.
        var relParts = cleaned.Trim('/').Split('/', StringSplitOptions.RemoveEmptyEntries);
        var relShare = relParts.Length > 0 ? relParts[0] : string.Empty;
        var relBase = relParts.Length > 1 ? string.Join('/', relParts.Skip(1)) : string.Empty;
        return (credentialHost ?? string.Empty, relShare, relBase);
    }

    private static string? ComputeRelativePath(string filePath, string sourcePath)
    {
        if (string.IsNullOrWhiteSpace(filePath)) return null;
        var normFile = filePath.Replace('\\', '/');
        var normSource = (sourcePath ?? string.Empty).Replace('\\', '/').TrimEnd('/');
        if (!string.IsNullOrEmpty(normSource) &&
            normFile.StartsWith(normSource + "/", StringComparison.OrdinalIgnoreCase))
        {
            return normFile[(normSource.Length + 1)..];
        }
        return normFile;
    }

    public static bool IsTransientIoException(Exception ex)
    {
        for (var current = ex; current != null; current = current.InnerException!)
        {
            if (current is IOException ||
                current is TimeoutException ||
                current is System.Net.Sockets.SocketException ||
                current is OperationCanceledException)
            {
                return true;
            }

            var message = current.Message ?? string.Empty;
            if (message.Contains("STATUS_IO_TIMEOUT", StringComparison.OrdinalIgnoreCase) ||
                message.Contains("timed out", StringComparison.OrdinalIgnoreCase) ||
                message.Contains("connection reset", StringComparison.OrdinalIgnoreCase) ||
                message.Contains("STATUS_NETWORK_NAME_DELETED", StringComparison.OrdinalIgnoreCase) ||
                message.Contains("STATUS_USER_SESSION_DELETED", StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }
        }
        return false;
    }
}

/// <summary>
/// Audio stream properties probed from a container via TagLib. Every member is optional:
/// containers may expose no audio stream at all, or only a subset of the properties.
/// </summary>
public sealed record AudioStreamProbe(
    string? Codec,
    int? BitrateKbps,
    int? SampleRateHz,
    int? BitDepth,
    int? Channels)
{
    /// <summary>Matches MediaFile.AudioCodec's MaxLength(32) constraint.</summary>
    public const int MaxCodecLength = 32;

    public static AudioStreamProbe? Read(TagLib.Properties properties)
    {
        if (properties == null) return null;

        string? codec = null;
        try
        {
            var codecs = properties.Codecs;
            if (codecs != null)
            {
                var audioCodec = codecs.FirstOrDefault(c => c is TagLib.IAudioCodec) ?? codecs.FirstOrDefault();
                codec = audioCodec?.Description;
            }
        }
        catch
        {
            // Some containers throw while enumerating codecs; treat the codec as unknown.
        }

        if (string.IsNullOrWhiteSpace(codec)) codec = null;
        if (codec != null && codec.Length > MaxCodecLength) codec = codec[..MaxCodecLength];

        static int? Positive(int value) => value > 0 ? value : null;

        var probe = new AudioStreamProbe(
            codec,
            Positive(properties.AudioBitrate),
            Positive(properties.AudioSampleRate),
            Positive(properties.BitsPerSample),
            Positive(properties.AudioChannels));

        var hasAny = probe.Codec != null || probe.BitrateKbps != null || probe.SampleRateHz != null
            || probe.BitDepth != null || probe.Channels != null;

        return hasAny ? probe : null;
    }
}

