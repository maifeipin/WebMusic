using Microsoft.AspNetCore.Mvc;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Services;
using WebMusic.Backend.Services.StorageRead;
using WebMusic.Backend.Models;
using System.IO;
using System.Security.Cryptography;
using System.Text.Json;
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

    public FilesController(
        AppDbContext context,
        ISmbService smbService,
        ScannerService scannerService,
        ILogger<FilesController> logger,
        IDataProtectionProvider dataProtectionProvider,
        IStorageReadRouter? readRouter = null,
        IHostEnvironment? env = null)
    {
        _context = context;
        _smbService = smbService;
        _scannerService = scannerService;
        _logger = logger;
        _shareProtector = dataProtectionProvider.CreateProtector("WebMusic.FileShare.v1");
        _readRouter = readRouter;
        _env = env;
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

    public record CreateFileShareRequest(int SourceId, string Path, int? ExpiresInHours = 24);
    private record FileSharePayload(int SourceId, string Path, long ExpiresAt);

    [HttpPost("share")]
    public async Task<IActionResult> CreateShareLink([FromBody] CreateFileShareRequest request)
    {
        if (string.IsNullOrWhiteSpace(request.Path) || !IsSafeRelativePath(request.Path))
            return BadRequest("Invalid path.");

        var source = await _context.ScanSources.FirstOrDefaultAsync(s => s.Id == request.SourceId);
        if (source == null) return NotFound("Source not found");
        if (!CanAccess(source)) return Forbid();

        var hours = Math.Clamp(request.ExpiresInHours ?? 24, 1, 24 * 30);
        var expiresAt = DateTimeOffset.UtcNow.AddHours(hours).ToUnixTimeSeconds();
        var payload = JsonSerializer.Serialize(new FileSharePayload(request.SourceId, request.Path, expiresAt));
        var shareToken = _shareProtector.Protect(payload);

        return Ok(new { shareToken, expiresAt });
    }

    [AllowAnonymous]
    [HttpGet("download")]
    public async Task<IActionResult> Download([FromQuery] int sourceId, [FromQuery] string path, [FromQuery] string? shareToken = null)
    {
        if (!IsSafeRelativePath(path)) return BadRequest("Invalid path.");

        if (!string.IsNullOrEmpty(shareToken))
        {
            if (!TryValidateShareToken(shareToken, sourceId, path))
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
            _logger.LogInformation($"Download Request - Source: {source.Name}, Path: {path}");
            
            string properPath = GetRelativePathToShare(source, path);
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
            
            if (stream == null) return NotFound("File not found or access denied");
            Response.Headers["X-WebMusic-Storage-Backend"] = backend;

            string fileName = Path.GetFileName(path);
            string contentType = MediaFileFilter.GetMimeType(fileName);
            if (contentType == "application/octet-stream")
            {
                string ext = Path.GetExtension(fileName).ToLower();
                if (ext == ".jpg" || ext == ".jpeg") contentType = "image/jpeg";
                else if (ext == ".png") contentType = "image/png";
                else if (ext == ".webp") contentType = "image/webp";
                else if (ext == ".txt" || ext == ".lrc") contentType = "text/plain";
            }

            return File(stream, contentType, fileName);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Download Failed");
            return StatusCode(500, SafeErrorMessage(ex, "Download failed."));
        }
    }

    private bool TryValidateShareToken(string shareToken, int sourceId, string path)
    {
        try
        {
            var raw = _shareProtector.Unprotect(shareToken);
            var payload = JsonSerializer.Deserialize<FileSharePayload>(raw);
            if (payload == null) return false;
            return payload.SourceId == sourceId &&
                   string.Equals(payload.Path, path, StringComparison.Ordinal) &&
                   DateTimeOffset.UtcNow.ToUnixTimeSeconds() <= payload.ExpiresAt;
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
