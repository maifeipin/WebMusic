using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Mvc;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using System.Security.Claims;

namespace WebMusic.Backend.Controllers;

[Route("api/[controller]")]
[ApiController]
[Authorize]
public class ScanController : ControllerBase
{
    private readonly AppDbContext _context;
    private readonly BackgroundTaskQueue _queue;
    private readonly ScanStateService _scanState;
    private readonly ISmbService _smbService;
    private readonly AudioBackfillHostedService _backfill;
    private readonly AudioBackfillStateService _backfillState;
    private readonly DirectoryTreeIndexCache? _directoryTreeCache;
    private readonly DirectoryEpisodeOrderCache? _episodeOrderCache;

    public ScanController(
        AppDbContext context,
        BackgroundTaskQueue queue,
        ScanStateService scanState,
        ISmbService smbService,
        AudioBackfillHostedService backfill,
        AudioBackfillStateService backfillState,
        DirectoryTreeIndexCache? directoryTreeCache = null,
        DirectoryEpisodeOrderCache? episodeOrderCache = null)
    {
        _context = context;
        _queue = queue;
        _scanState = scanState;
        _smbService = smbService;
        _backfill = backfill;
        _backfillState = backfillState;
        _directoryTreeCache = directoryTreeCache;
        _episodeOrderCache = episodeOrderCache;
    }

    private int GetUserId()
    {
        var claim = User.FindFirst("sub") ?? User.FindFirst(ClaimTypes.NameIdentifier);
        if (claim != null && int.TryParse(claim.Value, out int userId))
        {
            return userId;
        }
        return 0;
    }

    [HttpGet("sources")]
    public async Task<ActionResult<IEnumerable<ScanSource>>> GetSources()
    {
        var userId = GetUserId();
        // Return Public (UserId is null) OR Owned (UserId == current)
        return await _context.ScanSources
            .Where(s => s.UserId == null || s.UserId == userId)
            .ToListAsync();
    }

    [HttpPost("sources")]
    public async Task<ActionResult<ScanSource>> AddSource(ScanSource source, [FromQuery] bool force = false)
    {
        var userId = GetUserId();
        if (!source.StorageCredentialId.HasValue) return BadRequest("A storage credential is required.");

        var credential = await _context.StorageCredentials.FindAsync(source.StorageCredentialId.Value);
        if (credential == null) return BadRequest("Storage credential not found.");
        if (credential.UserId != userId && !(credential.UserId == null && User.IsInRole("Admin"))) return Forbid();

        // 1. Validate duplicates/nesting within the same credential
        if (source.StorageCredentialId.HasValue)
        {
            var existingSources = await _context.ScanSources
                .Where(s => s.StorageCredentialId == source.StorageCredentialId)
                .ToListAsync();

            var newPath = NormalizePath(source.Path);

            foreach (var existing in existingSources)
            {
                var existingPath = NormalizePath(existing.Path);

                // Exact match - Always Block
                if (existingPath.Equals(newPath, StringComparison.OrdinalIgnoreCase))
                {
                    return BadRequest("This path is already added as a source.");
                }

                // Check nesting - Warn if not forced
                bool isNested = IsSubPathOf(newPath, existingPath) || IsSubPathOf(existingPath, newPath);
                
                if (isNested && !force)
                {
                     return Conflict(new { 
                        message = $"Path overlap detected with: {existing.Path}. Continue?",
                        existingSource = existing.Path
                     });
                }
            }
        }

        // Auto-assign owner
        // If user is Admin (Id=1), maybe allow creating public sources? 
        // For now, let's make all created sources Private by default to ensure isolation.
        // Or if you want Admin's sources to be Public by default, check userId == 1.
        // Let's stick to Private for All for consistency in this "Multi-User" phase.
        source.UserId = userId;

        _context.ScanSources.Add(source);
        await _context.SaveChangesAsync();
        _directoryTreeCache?.InvalidateSource(source.Id);
        return CreatedAtAction(nameof(GetSources), new { id = source.Id }, source);
    }
    
    private string NormalizePath(string path)
    {
        return path.Replace('\\', '/').Trim('/');
    }
    
    // Returns true if 'child' is inside 'parent'
    private bool IsSubPathOf(string child, string parent)
    {
        if (string.IsNullOrEmpty(parent)) return true; // Parent is root, Child is sub
        if (child.StartsWith(parent, StringComparison.OrdinalIgnoreCase))
        {
            if (child.Length == parent.Length) return true; // Same
            if (child[parent.Length] == '/') return true; 
        }
        return false;
    }
    
    [HttpDelete("sources/{id}")]
    public async Task<IActionResult> DeleteSource(int id)
    {
        var userId = GetUserId();
        var source = await _context.ScanSources.FindAsync(id);
        
        if (source == null) return NotFound();
        
        // Security Check: Can only delete own source. 
        // If source.UserId is NULL (Public), only Admin (Id=1) should delete it? (Assuming Admin is 1)
        if (source.UserId != null && source.UserId != userId) return Forbid();
        if (source.UserId == null && !User.IsInRole("Admin")) return Forbid();
        
        _context.ScanSources.Remove(source);
        await _context.SaveChangesAsync();
        _directoryTreeCache?.InvalidateSource(id);
        _episodeOrderCache?.InvalidateAll();
        return NoContent();
    }

    [HttpPost("start/{id}")]
    public async Task<IActionResult> StartScan(int id)
    {
        var userId = GetUserId();
        var source = await _context.ScanSources.FindAsync(id);
        if (source == null) return NotFound();
        
        // Check access
        if (source.UserId != null && source.UserId != userId) return Forbid();

        _queue.Enqueue(new ScanJob(id, false));
        
        return Accepted(new { message = "Scan started in background" });
    }

    /// <summary>
    /// Queues a resumable re-probe of audio stream metadata (codec / bitrate / sample rate /
    /// bit depth / channels) for rows of a source that were never probed.
    ///
    /// Returns immediately. The run happens on a dedicated background service, not on this request,
    /// so it is not bound by any HTTP timeout and cannot block the scan / AI / lyrics job queue.
    /// Poll <c>GET backfill-audio-metadata/status/{id}</c> for progress.
    ///
    /// Behaviour differences from the endpoint this replaces:
    ///   - a transient failure (e.g. STATUS_IO_TIMEOUT) does NOT stamp the row, so it stays pending
    ///     and is retried on a later run instead of being permanently hidden;
    ///   - a file is parked in a dead-letter set after <paramref name="maxAttempts"/> failures;
    ///   - the run aborts on its own if the NAS failure rate trips the circuit breaker;
    ///   - a second POST for the same source while a run is active returns 409.
    /// </summary>
    [HttpPost("backfill-audio-metadata/{id:int}")]
    public async Task<IActionResult> BackfillAudioMetadata(
        int id,
        [FromQuery] int maxFiles = 0,
        [FromQuery] int batch = 200,
        [FromQuery] int commitEvery = 50,
        [FromQuery] int maxAttempts = 3,
        [FromQuery] string? mediaType = null,
        [FromQuery] bool stampMissing = false,
        [FromQuery] bool retryInRun = false,
        [FromQuery] bool dryRun = false)
    {
        var userId = GetUserId();
        var source = await _context.ScanSources.FindAsync(id);
        if (source == null) return NotFound();

        // Check access
        if (source.UserId != null && source.UserId != userId) return Forbid();
        if (source.UserId == null && !User.IsInRole("Admin")) return Forbid();

        var options = new AudioBackfillOptions
        {
            SourceId = id,
            MaxFiles = maxFiles,
            Batch = batch,
            CommitEvery = commitEvery,
            MaxAttempts = maxAttempts,
            MediaType = mediaType,
            StampMissing = stampMissing,
            RetryInRun = retryInRun,
            DryRun = dryRun
        };

        var started = _backfill.Start(options);
        if (started == AudioBackfillStartResult.AlreadyRunning)
        {
            return Conflict(new
            {
                message = "An audio metadata backfill is already queued or running for this source.",
                sourceId = id,
                progress = _backfillState.Snapshot(id)
            });
        }
        if (started == AudioBackfillStartResult.ShuttingDown)
        {
            return StatusCode(503, new { message = "Server is shutting down; backfill was not queued.", sourceId = id });
        }

        return Accepted(new
        {
            message = options.DryRun
                ? "Audio metadata backfill dry-run queued in background"
                : "Audio metadata backfill queued in background",
            sourceId = id,
            maxFiles = options.MaxFiles,
            dryRun = options.DryRun,
            progress = _backfillState.Snapshot(id)
        });
    }

    /// <summary>Progress of every backfill run the caller is allowed to see.</summary>
    [HttpGet("backfill-audio-metadata/status")]
    public async Task<IActionResult> GetBackfillStatus()
    {
        var userId = GetUserId();
        var isAdmin = User.IsInRole("Admin");

        // A public source (UserId == null) is admin-only, matching the per-source endpoints.
        var accessible = await _context.ScanSources
            .Where(s => s.UserId == userId || (s.UserId == null && isAdmin))
            .Select(s => s.Id)
            .ToListAsync();

        var snapshots = _backfillState.Snapshot()
            .Where(p => accessible.Contains(p.SourceId))
            .ToList();

        return Ok(snapshots);
    }

    /// <summary>Progress of one source's backfill run.</summary>
    [HttpGet("backfill-audio-metadata/status/{id:int}")]
    public async Task<IActionResult> GetBackfillStatus(int id)
    {
        var userId = GetUserId();
        var source = await _context.ScanSources.FindAsync(id);
        if (source == null) return NotFound();
        if (source.UserId != null && source.UserId != userId) return Forbid();
        if (source.UserId == null && !User.IsInRole("Admin")) return Forbid();

        var progress = _backfillState.Snapshot(id);
        if (progress == null) return Ok(new AudioBackfillProgress { SourceId = id, State = "idle" });
        return Ok(progress);
    }

    /// <summary>
    /// Asks a running backfill to stop. The run flushes what it has and exits resumably; nothing is
    /// rolled back and no row is left half-written.
    /// </summary>
    [HttpPost("backfill-audio-metadata/cancel/{id:int}")]
    public async Task<IActionResult> CancelBackfill(int id)
    {
        var userId = GetUserId();
        var source = await _context.ScanSources.FindAsync(id);
        if (source == null) return NotFound();
        if (source.UserId != null && source.UserId != userId) return Forbid();
        if (source.UserId == null && !User.IsInRole("Admin")) return Forbid();

        var stopped = _backfill.RequestStop(id);
        if (!stopped)
        {
            return Conflict(new { message = "No active backfill for this source.", sourceId = id });
        }

        return Accepted(new { message = "Stop requested; the run will flush and exit resumably.", sourceId = id });
    }

    [HttpGet("status")]
    public ActionResult GetStatus()
    {
        return Ok(new 
        {
            isScanning = _scanState.IsScanning,
            currentSourceId = _scanState.CurrentSourceId,
            itemsProcessed = _scanState.ItemsProcessed,
            statusMessage = _scanState.StatusMessage,
            error = _scanState.LastError
        });
    }

    [HttpPost("browse")]
    public async Task<IActionResult> Browse([FromBody] BrowseRequest request)
    {
        var cred = await _context.StorageCredentials.FindAsync(request.CredentialId);
        if (cred == null) return NotFound("Credential not found");
        var userId = GetUserId();
        if (cred.UserId != userId && !(cred.UserId == null && User.IsInRole("Admin"))) return Forbid();

        var items = ((SmbService)_smbService).ListContents(cred, request.Path ?? "");
        return Ok(items);
    }
}

public class BrowseRequest
{
    public int CredentialId { get; set; }
    public string? Path { get; set; }
}
