using Microsoft.AspNetCore.Mvc;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.EntityFrameworkCore;
using Microsoft.Net.Http.Headers;
using WebMusic.Backend.Data;
using WebMusic.Backend.Services;
using WebMusic.Backend.Services.StorageRead;
using WebMusic.Backend.Models;
using System.IO;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Security.Claims;

namespace WebMusic.Backend.Controllers;

[ApiController]
[Route("api/files")]
[Authorize]
public class FilesController : ControllerBase
{
    private const long MaxUploadBytes = 10L * 1024 * 1024 * 1024;
    private static readonly HashSet<string> AllowedUploadExtensions = new(StringComparer.OrdinalIgnoreCase)
    {
        ".mp3", ".flac", ".m4a", ".wav", ".ogg", ".opus",
        ".mp4", ".mkv", ".webm", ".avi", ".mov", ".flv", ".ts", ".m4v",
        ".jpg", ".jpeg", ".png", ".webp", ".lrc", ".txt"
    };
    private readonly AppDbContext _context;
    private readonly ISmbService _smbService;
    private readonly ScannerService _scannerService;
    private readonly ILogger<FilesController> _logger;
    private readonly IDataProtector _shareProtector;
    private readonly IStorageReadRouter? _readRouter;
    private readonly IHostEnvironment? _env;
    private readonly DiscoveryBackfillHostedService? _discoveryBackfill;

    public FilesController(
        AppDbContext context,
        ISmbService smbService,
        ScannerService scannerService,
        ILogger<FilesController> logger,
        IDataProtectionProvider dataProtectionProvider,
        IStorageReadRouter? readRouter = null,
        IHostEnvironment? env = null,
        DiscoveryBackfillHostedService? discoveryBackfill = null)
    {
        _context = context;
        _smbService = smbService;
        _scannerService = scannerService;
        _logger = logger;
        _shareProtector = dataProtectionProvider.CreateProtector("WebMusic.FileShare.v1");
        _readRouter = readRouter;
        _env = env;
        _discoveryBackfill = discoveryBackfill;
    }

    private string SafeErrorMessage(Exception ex, string fallback) =>
        _env?.IsDevelopment() == true ? ex.Message : fallback;

    private int GetUserId() => int.TryParse(User.FindFirst("sub")?.Value ?? User.FindFirst(ClaimTypes.NameIdentifier)?.Value, out var userId) ? userId : 0;
    private bool CanAccess(ScanSource source) => source.UserId == null || source.UserId == GetUserId() || User.IsInRole("Admin");
    private static bool IsSafeRelativePath(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return true;
        var normalized = path.Replace('\\', '/');
        return !normalized.StartsWith('/') &&
               !System.Text.RegularExpressions.Regex.IsMatch(normalized, "^[a-zA-Z]:") &&
               normalized.Split('/', StringSplitOptions.RemoveEmptyEntries).All(segment => segment != "..");
    }

    [HttpGet("browse")]
    public async Task<IActionResult> Browse(
        [FromQuery] int? sourceId,
        [FromQuery] string path = "",
        [FromQuery] string? sortBy = null,
        [FromQuery] string? sortDirection = null)
    {
        if (!IsSafeRelativePath(path)) return BadRequest("Invalid path.");
        if (sourceId == null || sourceId == 0)
        {
            // List authorized ScanSources as root entries.
            var userId = GetUserId();
            var isAdmin = User.IsInRole("Admin");
            var sources = await _context.ScanSources
                .AsNoTracking()
                .Where(s => s.UserId == null || s.UserId == userId || isAdmin)
                .OrderBy(s => s.Id)
                .ToListAsync();
            var items = sources.Select(s => new
            {
                Name = s.Name,
                Type = "Source",
                Path = s.Path,
                SourceId = s.Id,
                SizeBytes = (long?)null,
                LastModifiedUtc = (DateTime?)null,
                MediaType = "folder",
                MediaId = (int?)null,
                IsPendingMetadata = false,
                DurationSeconds = (double?)null,
                IsZeroSize = false
            }).ToList();
            return Ok(items);
        }

        var source = await _context.ScanSources
            .Include(s => s.StorageCredential)
            .FirstOrDefaultAsync(s => s.Id == sourceId);

        if (source == null) return NotFound("Source not found");
        if (!CanAccess(source)) return Forbid();

        try
        {
            List<BrowsableItem> items;
            string backend = StorageReadBackend.Smb;
            if (_readRouter != null)
            {
                items = _readRouter.ListContents(source, path, _smbService, out backend);
            }
            else
            {
                string fullPath = GetFullPath(source, path);
                items = _smbService.ListContents(source.StorageCredential!, fullPath);
            }
            Response.Headers["X-WebMusic-Storage-Backend"] = backend;

            var normPath = (path ?? string.Empty).Replace('\\', '/').Trim('/');
            var shareRelParent = GetRelativePathToShare(source, normPath).Replace('\\', '/').Trim('/');
            var lowerShareRelParent = shareRelParent.ToLowerInvariant();
            var lowerRelParent = normPath.ToLowerInvariant();

            // Single indexed lookup for already-indexed media inside this exact directory
            // (matches both legacy share-relative ParentPath and relative ParentPath).
            var indexedLookup = new Dictionary<string, (int Id, bool IsPending, double DurationSeconds)>(StringComparer.OrdinalIgnoreCase);
            var existingInDir = await _context.MediaFiles
                .AsNoTracking()
                .Where(m => m.ScanSourceId == source.Id && !m.IsDeleted)
                .Where(m =>
                    m.ParentPath.Replace("\\", "/").ToLower() == lowerShareRelParent ||
                    m.ParentPath.Replace("\\", "/").ToLower() == lowerRelParent)
                .Select(m => new { m.Id, m.FilePath, m.FileHash, m.Duration })
                .ToListAsync();

            foreach (var row in existingInDir)
            {
                var fileName = Path.GetFileName((row.FilePath ?? string.Empty).Replace('\\', '/'));
                if (!string.IsNullOrEmpty(fileName) && !indexedLookup.ContainsKey(fileName))
                {
                    indexedLookup[fileName] = (
                        row.Id,
                        MediaFileFilter.IsDiscoveryPendingHash(row.FileHash),
                        row.Duration.TotalSeconds
                    );
                }
            }

            var projected = items
                .Where(i => !MediaFileFilter.IsIgnoredSystemFile(i.Name) && !MediaFileFilter.IsTemporaryDownloadFile(i.Name))
                .Select(i =>
                {
                    var isDir = string.Equals(i.Type, "Directory", StringComparison.OrdinalIgnoreCase);
                    var mediaType = isDir
                        ? "folder"
                        : MediaFileFilter.GetMediaType(i.Name) switch
                        {
                            "video" => "video",
                            "audio" => "audio",
                            _ => "other"
                        };
                    (int Id, bool IsPending, double DurationSeconds)? match =
                        !isDir && indexedLookup.TryGetValue(i.Name, out var found) ? found : null;

                    return new
                    {
                        i.Name,
                        i.Type,
                        Path = string.IsNullOrEmpty(normPath) ? i.Name : $"{normPath}/{i.Name}",
                        SourceId = source.Id,
                        i.SizeBytes,
                        i.LastModifiedUtc,
                        MediaType = mediaType,
                        MediaId = match?.Id,
                        IsPendingMetadata = match?.IsPending ?? false,
                        DurationSeconds = match?.DurationSeconds,
                        IsZeroSize = !isDir && i.SizeBytes.HasValue && i.SizeBytes.Value <= 0
                    };
                })
                .ToList();

            var naturalComparer = Comparer<string>.Create(VideoEpisodeNaturalComparer.CompareNatural);
            var desc = string.Equals(sortDirection, "desc", StringComparison.OrdinalIgnoreCase);
            var ordered = string.Equals(sortBy, "modified", StringComparison.OrdinalIgnoreCase)
                ? (desc
                    ? projected
                        .OrderByDescending(x => x.MediaType == "folder")
                        .ThenByDescending(x => x.LastModifiedUtc ?? DateTime.MinValue)
                        .ThenBy(x => x.Name, naturalComparer)
                        .ToList()
                    : projected
                        .OrderByDescending(x => x.MediaType == "folder")
                        .ThenBy(x => x.LastModifiedUtc ?? DateTime.MaxValue)
                        .ThenBy(x => x.Name, naturalComparer)
                        .ToList())
                : (desc
                    ? projected
                        .OrderByDescending(x => x.MediaType == "folder")
                        .ThenByDescending(x => x.Name, naturalComparer)
                        .ToList()
                    : projected
                        .OrderByDescending(x => x.MediaType == "folder")
                        .ThenBy(x => x.Name, naturalComparer)
                        .ToList());

            return Ok(ordered);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Browse Failed for source {SourceId}", sourceId);
            return StatusCode(500, SafeErrorMessage(ex, "Failed to browse directory."));
        }
    }

    public record PreparePlayRequest(int SourceId, string Path, long? SizeBytes = null);
    public record SyncDirectoryRequest(int SourceId, string? Path = "", int? MaxFiles = null, int? Offset = 0, int? BatchSize = 200);
    public record BackfillPriorityRequest(int MediaFileId, double PlayedSeconds = 0);

    /// <summary>
    /// On-demand idempotent fast-registration for live-discovered media files.
    /// Returns a standard MediaFile DTO with a stable <c>id</c> so TV/mobile clients reuse the exact
    /// existing <c>/api/media/stream/{id}</c> pipeline (Media3/LibVLC fallback, stream tickets, resume,
    /// MediaSession, and watch history) without maintaining a separate raw-stream player path.
    /// </summary>
    [HttpPost("prepare-play")]
    public async Task<IActionResult> PreparePlay([FromBody] PreparePlayRequest request, CancellationToken ct)
    {
        if (request == null || request.SourceId <= 0 || string.IsNullOrWhiteSpace(request.Path) || !IsSafeRelativePath(request.Path))
        {
            return BadRequest(new { error = "invalid_path", message = "无效的文件路径或扫描源" });
        }

        var source = await _context.ScanSources
            .Include(s => s.StorageCredential)
            .FirstOrDefaultAsync(s => s.Id == request.SourceId, ct);
        if (source == null) return NotFound(new { error = "source_not_found", message = "扫描源不存在" });
        if (!CanAccess(source)) return Forbid();

        var sourceRelPath = request.Path.Replace('\\', '/').Trim('/');
        var shareRelPath = GetRelativePathToShare(source, sourceRelPath);
        // P0 (3.2A.1): Ignore client-supplied sizeBytes; ScannerService verifies real file & size on storage.
        var result = await _scannerService.EnsureDiscoveredFileRegisteredAsync(
            source,
            shareRelPath,
            null,
            GetUserId(),
            User.IsInRole("Admin"),
            ct,
            sourceRelativeFilePath: sourceRelPath);

        if (result.Media == null)
        {
            return result.ErrorCode switch
            {
                "path_conflict_unauthorized" => Forbid(),
                "file_not_found" => NotFound(new { error = result.ErrorCode, message = result.ErrorMessage }),
                "zero_byte_file" or "temporary_file" or "soft_deleted_protected" or "path_conflict_cross_nas" or "registration_conflict"
                    => Conflict(new { error = result.ErrorCode, message = result.ErrorMessage }),
                _ => BadRequest(new { error = result.ErrorCode ?? "prepare_failed", message = result.ErrorMessage ?? "登记失败" })
            };
        }

        if (result.NeedsBackfill)
        {
            // Schedule low-priority background backfill with short initial delay so immediate playback gets full NAS bandwidth.
            _discoveryBackfill?.Enqueue(result.Media.Id, highPriority: false, initialDelay: TimeSpan.FromSeconds(120));
        }

        var m = result.Media;
        return Ok(new
        {
            media = new
            {
                m.Id,
                m.MediaItemId,
                m.ScanSourceId,
                m.ParentPath,
                m.Title,
                m.Artist,
                m.Album,
                m.Genre,
                TotalSeconds = m.Duration.TotalSeconds,
                m.Year,
                m.FilePath,
                m.CoverArt,
                m.SizeBytes,
                m.FileHash,
                m.Container,
                m.AudioCodec,
                m.BitrateKbps,
                m.SampleRateHz,
                m.BitDepth,
                m.Channels,
                m.VideoCodec,
                m.Width,
                m.Height,
                m.IsDeleted,
                isFavorite = false
            },
            wasNewlyRegistered = result.WasNewlyRegistered,
            isPendingMetadata = result.NeedsBackfill
        });
    }

    /// <summary>
    /// User-initiated single-directory fast sync: registers supported non-zero media files inside
    /// the current live directory (bounded batch) and queues low-priority background metadata backfill.
    /// </summary>
    [HttpPost("sync-directory")]
    public async Task<IActionResult> SyncDirectory([FromBody] SyncDirectoryRequest request, CancellationToken ct)
    {
        if (request == null || request.SourceId <= 0 || !IsSafeRelativePath(request.Path))
        {
            return BadRequest(new { error = "invalid_path", message = "无效的目录路径" });
        }

        var source = await _context.ScanSources
            .Include(s => s.StorageCredential)
            .FirstOrDefaultAsync(s => s.Id == request.SourceId, ct);
        if (source == null) return NotFound(new { error = "source_not_found", message = "扫描源不存在" });
        if (!CanAccess(source)) return Forbid();

        var normPath = (request.Path ?? string.Empty).Replace('\\', '/').Trim('/');
        List<BrowsableItem> entries;
        if (_readRouter != null)
        {
            entries = _readRouter.ListContents(source, normPath, _smbService, out _);
        }
        else
        {
            entries = _smbService.ListContents(source.StorageCredential!, GetFullPath(source, normPath));
        }

        var naturalComparer = Comparer<string>.Create(VideoEpisodeNaturalComparer.CompareNatural);
        var mediaEntries = entries
            .Where(e => string.Equals(e.Type, "File", StringComparison.OrdinalIgnoreCase) &&
                        !MediaFileFilter.IsIgnoredSystemFile(e.Name) &&
                        !MediaFileFilter.IsTemporaryDownloadFile(e.Name) &&
                        MediaFileFilter.IsSupportedMediaFile(e.Name))
            .OrderBy(e => e.Name, naturalComparer)
            .ToList();

        var totalMedia = mediaEntries.Count;
        var offset = Math.Max(0, request.Offset ?? 0);
        var batchSize = Math.Clamp(request.BatchSize ?? request.MaxFiles ?? 200, 1, 500);
        var slice = mediaEntries.Skip(offset).Take(batchSize).ToList();

        var callerId = GetUserId();
        var isAdmin = User.IsInRole("Admin");

        var registered = 0;
        var alreadyIndexed = 0;
        var skipped = 0;
        var queuedIds = new List<int>();

        foreach (var entry in slice)
        {
            if (!entry.SizeBytes.HasValue || entry.SizeBytes.Value <= 0)
            {
                skipped++;
                continue;
            }

            var itemBrowseRel = string.IsNullOrEmpty(normPath) ? entry.Name : $"{normPath}/{entry.Name}";
            var shareRel = GetRelativePathToShare(source, itemBrowseRel);
            var reg = await _scannerService.EnsureDiscoveredFileRegisteredAsync(
                source, shareRel, null, callerId, isAdmin, ct, sourceRelativeFilePath: itemBrowseRel);

            if (reg.Media == null)
            {
                skipped++;
                continue;
            }
            if (reg.WasNewlyRegistered) registered++;
            else alreadyIndexed++;

            if (reg.NeedsBackfill)
            {
                queuedIds.Add(reg.Media.Id);
            }
        }

        foreach (var id in queuedIds)
        {
            _discoveryBackfill?.Enqueue(id, highPriority: false);
        }

        var processedCount = slice.Count;
        var nextOffset = offset + processedCount;
        var hasMore = nextOffset < totalMedia;

        return Ok(new
        {
            registeredCount = registered,
            alreadyIndexedCount = alreadyIndexed,
            skippedCount = skipped,
            totalMediaCount = totalMedia,
            processedCount,
            offset,
            nextOffset,
            hasMore,
            backfillQueuedCount = queuedIds.Count
        });
    }

    /// <summary>
    /// Optional client hint on playback exit: upgrades a pending discovery record to high-priority
    /// backfill when meaningfully played (>= 30s). Even if never called, server-side recovery sweeps
    /// guarantee eventual metadata completion.
    /// </summary>
    [HttpPost("backfill-priority")]
    public async Task<IActionResult> BoostBackfillPriority([FromBody] BackfillPriorityRequest request, CancellationToken ct)
    {
        if (request == null || request.MediaFileId <= 0) return BadRequest();

        var media = await _context.MediaFiles
            .AsNoTracking()
            .Include(m => m.ScanSource)
            .FirstOrDefaultAsync(m => m.Id == request.MediaFileId && !m.IsDeleted, ct);
        if (media == null || media.ScanSource == null) return NotFound();
        if (!CanAccess(media.ScanSource)) return Forbid();

        if (!MediaFileFilter.IsDiscoveryPendingHash(media.FileHash))
        {
            return Ok(new { queued = false, alreadyCompleted = true });
        }

        var high = request.PlayedSeconds >= 30.0;
        var queued = _discoveryBackfill?.Enqueue(media.Id, highPriority: high) ?? false;
        return Ok(new { queued, highPriority = high, alreadyCompleted = false });
    }

    private const string ShortCodeAlphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz";
    private const int ShortCodeLength = 12;
    private static readonly Regex ShortCodePattern = new("^[A-Za-z0-9_-]{6,32}$", RegexOptions.Compiled);

    public record CreateFileShareRequest(int SourceId, string Path, int? ExpiresInHours = 24);
    private record FileSharePayload(int SourceId, string Path, long ExpiresAt, string? ShortCode = null);

    [HttpPost("share")]
    public async Task<IActionResult> CreateShareLink([FromBody] CreateFileShareRequest request)
    {
        if (User.IsInRole("Worker")) return Forbid();
        var callerId = GetUserId();
        if (callerId <= 0) return Unauthorized();

        if (request == null || string.IsNullOrWhiteSpace(request.Path) || !IsSafeRelativePath(request.Path))
            return BadRequest("Invalid path.");

        var normalizedPath = request.Path.Replace('\\', '/').Trim('/');
        if (string.IsNullOrWhiteSpace(normalizedPath) || !IsSafeRelativePath(normalizedPath))
            return BadRequest("Invalid path.");

        var source = await _context.ScanSources
            .Include(s => s.StorageCredential)
            .FirstOrDefaultAsync(s => s.Id == request.SourceId);
        if (source == null) return NotFound("Source not found");
        if (!CanAccess(source)) return Forbid();

        // Verify the target file actually exists and is readable (rejects directories / missing paths)
        var (probeStream, _) = OpenSourceFileStream(source, normalizedPath);
        if (probeStream == null)
            return NotFound("File not found or access denied");
        probeStream.Dispose();

        var hours = Math.Clamp(request.ExpiresInHours ?? 24, 1, 24 * 30);
        var nowUtc = DateTime.UtcNow;
        var expiresAtUtc = nowUtc.AddHours(hours);
        var expiresAt = new DateTimeOffset(expiresAtUtc).ToUnixTimeSeconds();

        string? shortCode = null;
        for (int attempt = 0; attempt < 5; attempt++)
        {
            var candidate = GenerateShortCode();
            var exists = await _context.FileShareLinks.AsNoTracking().AnyAsync(l => l.ShortCode == candidate);
            if (!exists)
            {
                shortCode = candidate;
                break;
            }
        }
        if (string.IsNullOrEmpty(shortCode))
        {
            return StatusCode(500, "Failed to allocate share code.");
        }

        // Bind legacy signed shareToken to the same shortCode so revoking the share revokes both credentials.
        // Historical shareTokens generated prior to this change (ShortCode == null) remain backward-compatible.
        var payload = JsonSerializer.Serialize(new FileSharePayload(request.SourceId, request.Path, expiresAt, shortCode));
        var shareToken = _shareProtector.Protect(payload);

        _context.FileShareLinks.Add(new FileShareLink
        {
            ShortCode = shortCode,
            ScanSourceId = source.Id,
            RelativePath = normalizedPath,
            CreatedByUserId = callerId,
            CreatedAt = nowUtc,
            ExpiresAt = expiresAtUtc,
            IsRevoked = false
        });
        await _context.SaveChangesAsync();

        return Ok(new
        {
            shareToken,
            expiresAt,
            shortCode,
            sharePath = $"/f/{shortCode}",
            streamPath = $"/api/files/shared/{shortCode}/stream",
            downloadPath = $"/api/files/shared/{shortCode}/download"
        });
    }

    [HttpDelete("share/{code}")]
    public async Task<IActionResult> RevokeShareLink(string code)
    {
        if (User.IsInRole("Worker")) return Forbid();
        if (string.IsNullOrWhiteSpace(code) || !ShortCodePattern.IsMatch(code))
            return NotFound(new { error = "not_found", message = "分享链接不存在" });

        var link = await _context.FileShareLinks
            .FirstOrDefaultAsync(l => l.ShortCode == code);
        if (link == null)
            return NotFound(new { error = "not_found", message = "分享链接不存在" });

        var userId = GetUserId();
        var canRevoke = User.IsInRole("Admin")
            || (userId > 0 && link.CreatedByUserId.HasValue && link.CreatedByUserId.Value == userId);
        if (!canRevoke) return Forbid();

        if (!link.IsRevoked)
        {
            link.IsRevoked = true;
            link.RevokedAt = DateTime.UtcNow;
            await _context.SaveChangesAsync();
        }

        return Ok(new { revoked = true, shortCode = link.ShortCode });
    }

    [AllowAnonymous]
    [HttpGet("shared/{code}/meta")]
    public async Task<IActionResult> GetSharedFileMeta(string code)
    {
        var (link, errorResult) = await ResolveActiveShareLinkAsync(code, includeCredential: true);
        if (errorResult != null) return errorResult;

        try
        {
            var (stream, _) = OpenSourceFileStream(link!.ScanSource!, link.RelativePath);
            if (stream == null)
                return NotFound(new { error = "file_not_found", message = "原文件不存在或暂不可访问" });

            long? sizeBytes;
            using (stream)
            {
                sizeBytes = stream.CanSeek ? stream.Length : null;
            }

            var fileName = Path.GetFileName(link.RelativePath);
            var contentType = ResolveFileContentType(fileName);
            var mediaKind = ResolveShareMediaKind(contentType);

            Response.Headers["Cache-Control"] = "no-store";
            return Ok(new
            {
                shortCode = link.ShortCode,
                fileName,
                sizeBytes,
                contentType,
                mediaKind,
                expiresAt = new DateTimeOffset(link.ExpiresAt).ToUnixTimeSeconds(),
                expiresAtUtc = link.ExpiresAt,
                streamUrl = $"/api/files/shared/{link.ShortCode}/stream",
                downloadUrl = $"/api/files/shared/{link.ShortCode}/download"
            });
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Shared file meta lookup failed for {MaskedCode}", MaskShortCodeForLog(code));
            return StatusCode(500, SafeErrorMessage(ex, "Failed to load shared file metadata."));
        }
    }

    [AllowAnonymous]
    [HttpGet("shared/{code}/stream")]
    [HttpHead("shared/{code}/stream")]
    public Task<IActionResult> StreamSharedFile(string code) =>
        ServeSharedFileAsync(code, preferInline: true);

    [AllowAnonymous]
    [HttpGet("shared/{code}/download")]
    [HttpHead("shared/{code}/download")]
    public Task<IActionResult> DownloadSharedFile(string code) =>
        ServeSharedFileAsync(code, preferInline: false);

    private async Task<IActionResult> ServeSharedFileAsync(string code, bool preferInline)
    {
        var (link, errorResult) = await ResolveActiveShareLinkAsync(code, includeCredential: true);
        if (errorResult != null) return errorResult;

        try
        {
            var (stream, backend) = OpenSourceFileStream(link!.ScanSource!, link.RelativePath);
            if (stream == null)
                return NotFound(new { error = "file_not_found", message = "原文件不存在或暂不可访问" });

            if (ShouldRecordShareAccess())
            {
                await RecordShareAccessBestEffortAsync(link.Id);
            }

            Response.Headers["X-WebMusic-Storage-Backend"] = backend;
            Response.Headers["X-Content-Type-Options"] = "nosniff";
            Response.Headers["Cache-Control"] = "private, no-cache";

            var fileName = Path.GetFileName(link.RelativePath);
            var contentType = ResolveFileContentType(fileName);
            var mediaKind = ResolveShareMediaKind(contentType);

            if (preferInline && IsSafeInlineMediaKind(mediaKind))
            {
                Response.Headers[HeaderNames.ContentDisposition] = BuildInlineContentDisposition(fileName);
                return File(stream, contentType, enableRangeProcessing: true);
            }

            return File(stream, contentType, fileName, enableRangeProcessing: true);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Shared file transfer failed for {MaskedCode}", MaskShortCodeForLog(code));
            return StatusCode(500, SafeErrorMessage(ex, "File transfer failed."));
        }
    }

    [AllowAnonymous]
    [HttpGet("download")]
    [HttpHead("download")]
    public async Task<IActionResult> Download(
        [FromQuery] int sourceId,
        [FromQuery] string path,
        [FromQuery] string? shareToken = null,
        [FromQuery(Name = "inline")] string? inline = null)
    {
        if (!IsSafeRelativePath(path)) return BadRequest("Invalid path.");
        if (!TryParseInlineFlag(inline, out var isInline))
            return BadRequest("Invalid inline parameter.");

        if (!string.IsNullOrEmpty(shareToken))
        {
            if (!await TryValidateShareTokenAsync(shareToken, sourceId, path))
            {
                return Unauthorized("Invalid or expired share link.");
            }
        }
        else if (User.Identity?.IsAuthenticated != true || User.IsInRole("Worker"))
        {
            return Unauthorized();
        }

        var source = await _context.ScanSources
            .Include(s => s.StorageCredential)
            .FirstOrDefaultAsync(s => s.Id == sourceId);
        if (source == null) return NotFound("Source not found");
        if (string.IsNullOrEmpty(shareToken) && !CanAccess(source)) return Forbid();

        try
        {
            _logger.LogInformation("Download Request - Source: {SourceName}, Path: {Path}, Inline: {Inline}", source.Name, path, isInline);

            var (stream, backend) = OpenSourceFileStream(source, path);
            if (stream == null) return NotFound("File not found or access denied");

            Response.Headers["X-WebMusic-Storage-Backend"] = backend;
            Response.Headers["X-Content-Type-Options"] = "nosniff";
            if (!string.IsNullOrEmpty(shareToken))
            {
                Response.Headers["Cache-Control"] = "private, no-cache";
            }

            string fileName = Path.GetFileName(path);
            string contentType = ResolveFileContentType(fileName);
            string mediaKind = ResolveShareMediaKind(contentType);

            if (isInline && IsSafeInlineMediaKind(mediaKind))
            {
                Response.Headers[HeaderNames.ContentDisposition] = BuildInlineContentDisposition(fileName);
                return File(stream, contentType, enableRangeProcessing: true);
            }

            return File(stream, contentType, fileName, enableRangeProcessing: true);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Download Failed");
            return StatusCode(500, SafeErrorMessage(ex, "Download failed."));
        }
    }

    private async Task<(FileShareLink? Link, IActionResult? ErrorResult)> ResolveActiveShareLinkAsync(
        string code,
        bool includeCredential)
    {
        if (string.IsNullOrWhiteSpace(code) || !ShortCodePattern.IsMatch(code))
        {
            return (null, NotFound(new { error = "not_found", message = "分享链接不存在" }));
        }

        IQueryable<FileShareLink> query = _context.FileShareLinks.AsNoTracking();
        query = includeCredential
            ? query.Include(l => l.ScanSource).ThenInclude(s => s!.StorageCredential)
            : query.Include(l => l.ScanSource);

        var link = await query.FirstOrDefaultAsync(l => l.ShortCode == code);
        if (link == null || link.ScanSource == null)
        {
            return (null, NotFound(new { error = "not_found", message = "分享链接不存在" }));
        }
        if (link.IsRevoked)
        {
            return (null, StatusCode(StatusCodes.Status410Gone, new { error = "revoked", message = "该分享链接已被撤销" }));
        }
        if (DateTime.UtcNow > link.ExpiresAt)
        {
            return (null, StatusCode(StatusCodes.Status410Gone, new { error = "expired", message = "该分享链接已过期" }));
        }
        if (!IsSafeRelativePath(link.RelativePath))
        {
            return (null, NotFound(new { error = "not_found", message = "分享链接无效" }));
        }
        return (link, null);
    }

    private (Stream? Stream, string Backend) OpenSourceFileStream(ScanSource source, string browseRelativePath)
    {
        string properPath = GetRelativePathToShare(source, browseRelativePath);
        Stream? stream;
        string backend = StorageReadBackend.Smb;
        if (_readRouter != null)
        {
            var opened = _readRouter.OpenFile(source, properPath, _smbService);
            stream = opened?.Stream;
            if (opened != null) backend = opened.Backend;
        }
        else
        {
            stream = _smbService.OpenFile(source, properPath);
        }
        return (stream, backend);
    }

    private static string GenerateShortCode()
    {
        Span<char> chars = stackalloc char[ShortCodeLength];
        for (int i = 0; i < ShortCodeLength; i++)
        {
            chars[i] = ShortCodeAlphabet[RandomNumberGenerator.GetInt32(ShortCodeAlphabet.Length)];
        }
        return new string(chars);
    }

    private static string ResolveFileContentType(string fileName)
    {
        var contentType = MediaFileFilter.GetMimeType(fileName);
        if (contentType != "application/octet-stream") return contentType;

        var ext = Path.GetExtension(fileName).ToLowerInvariant();
        return ext switch
        {
            ".jpg" or ".jpeg" => "image/jpeg",
            ".png" => "image/png",
            ".webp" => "image/webp",
            ".gif" => "image/gif",
            ".bmp" => "image/bmp",
            ".txt" or ".lrc" or ".srt" or ".ass" or ".vtt" => "text/plain; charset=utf-8",
            ".pdf" => "application/pdf",
            // Intentionally keep .svg, .html, .js, etc. as application/octet-stream to avoid same-origin XSS.
            _ => "application/octet-stream"
        };
    }

    private static string ResolveShareMediaKind(string contentType)
    {
        if (contentType.StartsWith("video/", StringComparison.OrdinalIgnoreCase)) return "video";
        if (contentType.StartsWith("audio/", StringComparison.OrdinalIgnoreCase)) return "audio";
        if (contentType is "image/jpeg" or "image/png" or "image/webp" or "image/gif" or "image/bmp") return "image";
        return "other";
    }

    private static bool IsSafeInlineMediaKind(string mediaKind) =>
        mediaKind is "video" or "audio" or "image";

    private static string BuildInlineContentDisposition(string fileName)
    {
        var cd = new ContentDispositionHeaderValue("inline");
        cd.SetHttpFileName(fileName);
        return cd.ToString();
    }

    private bool ShouldRecordShareAccess()
    {
        if (!HttpMethods.IsGet(Request.Method)) return false;
        if (!Request.Headers.TryGetValue(HeaderNames.Range, out var rangeValues)) return true;
        var raw = rangeValues.ToString().Trim();
        return string.IsNullOrEmpty(raw) || raw.StartsWith("bytes=0-", StringComparison.OrdinalIgnoreCase);
    }

    private async Task RecordShareAccessBestEffortAsync(int shareLinkId)
    {
        try
        {
            var now = DateTime.UtcNow;
            await _context.FileShareLinks
                .Where(l => l.Id == shareLinkId)
                .ExecuteUpdateAsync(s => s
                    .SetProperty(l => l.AccessCount, l => l.AccessCount + 1)
                    .SetProperty(l => l.LastAccessedAt, now));
        }
        catch (Exception ex)
        {
            _logger.LogDebug(ex, "Non-fatal failure updating FileShareLink access stats for {ShareId}", shareLinkId);
        }
    }

    private static bool TryParseInlineFlag(string? raw, out bool isInline)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            isInline = false;
            return true;
        }
        var trimmed = raw.Trim();
        if (string.Equals(trimmed, "true", StringComparison.OrdinalIgnoreCase) || trimmed == "1")
        {
            isInline = true;
            return true;
        }
        if (string.Equals(trimmed, "false", StringComparison.OrdinalIgnoreCase) || trimmed == "0")
        {
            isInline = false;
            return true;
        }
        isInline = false;
        return false;
    }

    private static string MaskShortCodeForLog(string? code)
    {
        if (string.IsNullOrEmpty(code)) return "<empty>";
        return code.Length <= 6 ? "***" : $"{code[..3]}***{code[^2..]}";
    }

    private async Task<bool> TryValidateShareTokenAsync(string shareToken, int sourceId, string path)
    {
        try
        {
            var raw = _shareProtector.Unprotect(shareToken);
            var payload = JsonSerializer.Deserialize<FileSharePayload>(raw);
            if (payload == null) return false;
            if (payload.SourceId != sourceId ||
                !string.Equals(payload.Path, path, StringComparison.Ordinal) ||
                DateTimeOffset.UtcNow.ToUnixTimeSeconds() > payload.ExpiresAt)
            {
                return false;
            }

            // If this shareToken was issued alongside a FileShareLink shortCode, honor revocation/expiry in DB.
            // Historical tokens issued before ShortCode existed (payload.ShortCode == null) remain valid until expiry.
            if (!string.IsNullOrWhiteSpace(payload.ShortCode))
            {
                var link = await _context.FileShareLinks
                    .AsNoTracking()
                    .FirstOrDefaultAsync(l => l.ShortCode == payload.ShortCode);
                if (link == null || link.IsRevoked || DateTime.UtcNow > link.ExpiresAt)
                {
                    return false;
                }
            }

            return true;
        }
        catch (Exception ex) when (ex is CryptographicException or JsonException)
        {
            return false;
        }
    }

    [HttpPost("delete")]
    public async Task<IActionResult> Delete([FromBody] FileOpRequest request)
    {
        if (!IsSafeRelativePath(request.Path)) return BadRequest("Invalid path.");
        var source = await _context.ScanSources
            .Include(s => s.StorageCredential)
            .FirstOrDefaultAsync(s => s.Id == request.SourceId);
        if (source == null) return NotFound("Source not found");
        if (!CanAccess(source)) return Forbid();

        try
        {
             string properPath = GetRelativePathToShare(source, request.Path);
             _logger.LogInformation($"Delete Request - Source: {source.Name}, RelPath: {request.Path}, FullRel: {properPath}, IsDir: {request.IsDirectory}");
             
             if (_smbService.Delete(source, properPath, request.IsDirectory)) return Ok(new { success = true });
             return BadRequest("Failed to delete item (It might be non-empty or locked)");
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Delete Failed");
            return StatusCode(500, SafeErrorMessage(ex, "Delete failed."));
        }
    }
    
    [HttpPost("mkdir")]
    public async Task<IActionResult> Mkdir([FromBody] FileOpRequest request)
    {
        if (!IsSafeRelativePath(request.Path)) return BadRequest("Invalid path.");
        var source = await _context.ScanSources
            .Include(s => s.StorageCredential)
            .FirstOrDefaultAsync(s => s.Id == request.SourceId);
        if (source == null) return NotFound();
        if (!CanAccess(source)) return Forbid();

        try
        {
            _logger.LogInformation($"Mkdir Request - Source: {source.Name}, RawPath: {source.Path}, RequestPath: {request.Path}");
            
            string properPath = GetRelativePathToShare(source, request.Path);
            _logger.LogInformation($"Computed Relative Path to Share: {properPath}");
            
            if (_smbService.CreateDirectory(source, properPath)) return Ok();
            return BadRequest("Failed to create directory");
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Mkdir Failed");
            return StatusCode(500, SafeErrorMessage(ex, "Create directory failed."));
        }
    }

    [HttpPost("upload")]
    [RequestFormLimits(MultipartBodyLengthLimit = MaxUploadBytes)]
    public async Task<IActionResult> Upload([FromQuery] int sourceId, [FromQuery] string? path, [FromForm] IFormFile file)
    {
        if (file == null || file.Length == 0) return BadRequest("No file");
        if (file.Length > MaxUploadBytes) return BadRequest("File exceeds the 10 GB upload limit.");
        if (!IsSafeRelativePath(path)) return BadRequest("Invalid path.");
        if (Path.GetFileName(file.FileName) != file.FileName || !AllowedUploadExtensions.Contains(Path.GetExtension(file.FileName)))
            return BadRequest("Unsupported file type.");

        var source = await _context.ScanSources
            .Include(s => s.StorageCredential)
            .FirstOrDefaultAsync(s => s.Id == sourceId);
        if (source == null) return NotFound("Source not found");
        if (!CanAccess(source)) return Forbid();
        
        path = path ?? "";

        // Target Path
        string properPath = GetRelativePathToShare(source, path);
        // properPath is directory. Append filename.
        string filePath;
        if (string.IsNullOrEmpty(properPath)) filePath = file.FileName;
        else filePath = $"{properPath}/{file.FileName}";
        
        _logger.LogInformation($"Uploading to {filePath}...");

        using var smbStream = _smbService.OpenWriteFile(source, filePath);
        if (smbStream == null) 
        {
             _logger.LogError($"OpenWriteFile returned null for {filePath}");
             return StatusCode(500, "Failed to open SMB stream (Null)");
        }

        try {
            // Copy
            await file.CopyToAsync(smbStream);
        }
        catch (Exception ex)
        {
             _logger.LogError(ex, "Upload CopyToAsync Failed");
             return StatusCode(500, SafeErrorMessage(ex, "Upload failed."));
        }
        finally
        {
            smbStream.Close();
        }
        
        // Smart Indexing
        if (IsMediaFile(file.FileName))
        {
            // Fire and forget indexing? Or await?
            // Await is prompt.
            // We need to index this file.
            // ScanFileAsync expects path relative to what?
            // SmbService.OpenFile takes path. It does Connect(source).
            // So we pass filePath (Relative to Share).
            await _scannerService.IndexSingleFileAsync(sourceId, filePath);
        }

        return Ok(new { success = true });
    }

    // Helper to resolve paths
    // Source Path: smb://server/share/base
    // Browse Path (from client): sub/folder
    // We need: base/sub/folder (Relative to Share) OR Share/base/sub/folder (Full SMB)
    // SmbService methods vary.
    // ListContents takes (Credential, FullPathIncludingShare).
    // OpenWriteFile/CreateDirectory takes (ScanSource, PathRelativeToShare).
    
    private string GetFullPath(ScanSource source, string relativePath)
    {
        // For ListContents (Raw SMB)
        string baseUri = source.Path;
        if (baseUri.StartsWith("smb://")) {
             baseUri = baseUri.Substring(6); // server/share/base
             var parts = baseUri.Split(new[] { '/' }, StringSplitOptions.RemoveEmptyEntries);
             // parts[0] is server. 
             // We need Share/...
             string sharePath = string.Join("/", parts.Skip(1)); // share/base
             baseUri = sharePath;
        }
        else 
        {
             // If "Download", it is share. return as is.
             // If "Download/Sub", return as is.
             baseUri = baseUri.Replace('\\', '/');
        }

        string full = baseUri;
        if (!string.IsNullOrEmpty(relativePath))
        {
             full = string.IsNullOrEmpty(full) ? relativePath : $"{full}/{relativePath}";
        }
        return full;
    }

    private string GetRelativePathToShare(ScanSource source, string relativePath)
    {
        // Source: smb://server/share/base
        // Request: sub
        // Result: base/sub
        
        string raw = source.Path;
        string baseDir = "";
        
        if (raw.StartsWith("smb://"))
        {
             var uri = new Uri(raw);
             if (uri.Segments.Length > 2)
             {
                 baseDir = string.Join("", uri.Segments.Skip(2)).Trim('/');
             }
        }
        else
        {
            // Handle "Share/Dir" format to match SmbService logic
            // Normalize slashes
            var norm = raw.Replace('\\', '/');
            if (norm.Contains('/'))
            {
                var parts = norm.Split('/', 2, StringSplitOptions.RemoveEmptyEntries);
                if (parts.Length > 1) 
                {
                    baseDir = parts[1];
                }
            }
        }

        baseDir = baseDir.Replace('\\', '/'); // Ensure forward slash for composition


        if (string.IsNullOrEmpty(baseDir)) return relativePath;
        if (string.IsNullOrEmpty(relativePath)) return baseDir;
        
        return $"{baseDir}/{relativePath}";
    }
    
    private bool IsMediaFile(string fileName)
    {
        return MediaFileFilter.IsSupportedMediaFile(fileName);
    }
}

public class FileOpRequest
{
    public int SourceId { get; set; }
    public string Path { get; set; } = "";
    public bool IsDirectory { get; set; } // Added for Delete operation
}
