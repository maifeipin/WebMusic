using System.Security.Claims;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Mvc;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;

namespace WebMusic.Backend.Controllers;

[Route("api/taxonomy")]
[ApiController]
[Authorize]
public class TaxonomyController : ControllerBase
{
    private static readonly Regex SlugRegex = new(@"[^a-z0-9\u4e00-\u9fff]+", RegexOptions.Compiled);

    private readonly AppDbContext _db;
    private readonly IMediaCatalogService _catalog;

    public TaxonomyController(AppDbContext db, IMediaCatalogService catalog)
    {
        _db = db;
        _catalog = catalog;
    }

    private int GetUserId()
    {
        var claim = User.FindFirst("sub") ?? User.FindFirst(ClaimTypes.NameIdentifier);
        return claim != null && int.TryParse(claim.Value, out var userId) ? userId : 0;
    }

    public class TaxonomyNodeUpsertRequest
    {
        public string Dimension { get; set; } = "topic";
        public string Name { get; set; } = string.Empty;
        public List<string>? Aliases { get; set; }
        public int? ParentId { get; set; }
        public string? PathSegment { get; set; }
        public bool IsSystem { get; set; } = false;
    }

    [HttpGet("nodes")]
    public async Task<ActionResult<List<TaxonomyNode>>> GetNodes(
        [FromQuery] string? dimension = null,
        CancellationToken cancellationToken = default)
    {
        var userId = GetUserId();
        var query = _db.TaxonomyNodes
            .AsNoTracking()
            .Where(n => n.UserId == null || n.UserId == userId);

        if (!string.IsNullOrWhiteSpace(dimension))
        {
            var dimLower = dimension.Trim().ToLowerInvariant();
            query = query.Where(n => n.Dimension.ToLower() == dimLower);
        }

        var nodes = await query
            .OrderBy(n => n.Dimension)
            .ThenBy(n => n.Path)
            .ThenBy(n => n.Name)
            .ToListAsync(cancellationToken);

        return Ok(nodes);
    }

    [HttpGet("resolve")]
    public async Task<ActionResult<TaxonomyResolutionResult>> Resolve(
        [FromQuery] string term,
        [FromQuery] string? dimension = null,
        [FromQuery] bool includeSubtree = true,
        CancellationToken cancellationToken = default)
    {
        if (string.IsNullOrWhiteSpace(term))
        {
            return BadRequest("Query parameter 'term' is required.");
        }

        var result = await _catalog.ResolveTaxonomyNodesAsync(GetUserId(), dimension, term, includeSubtree, cancellationToken);
        return Ok(result);
    }

    [HttpPost("nodes")]
    public async Task<ActionResult<TaxonomyNode>> CreateNode(
        [FromBody] TaxonomyNodeUpsertRequest request,
        CancellationToken cancellationToken = default)
    {
        if (string.IsNullOrWhiteSpace(request.Name))
        {
            return BadRequest("Name is required.");
        }

        var userId = GetUserId();
        var isAdmin = User.IsInRole("Admin");
        var isSystem = request.IsSystem && isAdmin;
        var dimension = string.IsNullOrWhiteSpace(request.Dimension) ? "topic" : request.Dimension.Trim().ToLowerInvariant();
        var normalizedName = MediaCatalogService.NormalizeSearchTerm(request.Name);

        TaxonomyNode? parent = null;
        if (request.ParentId.HasValue)
        {
            parent = await _db.TaxonomyNodes
                .AsNoTracking()
                .FirstOrDefaultAsync(n => n.Id == request.ParentId.Value && (n.UserId == null || n.UserId == userId), cancellationToken);
            if (parent == null)
            {
                return BadRequest($"Parent TaxonomyNode {request.ParentId.Value} not found.");
            }
        }

        var segment = BuildPathSegment(request.PathSegment ?? request.Name);
        var path = parent != null && !string.IsNullOrWhiteSpace(parent.Path)
            ? $"{parent.Path}.{segment}"
            : segment;

        var now = DateTime.UtcNow;
        var node = new TaxonomyNode
        {
            Dimension = dimension,
            Name = request.Name.Trim(),
            NormalizedName = normalizedName,
            AliasesJson = JsonSerializer.Serialize((request.Aliases ?? new List<string>()).Where(a => !string.IsNullOrWhiteSpace(a)).Distinct().ToList()),
            ParentId = parent?.Id,
            Path = path,
            IsSystem = isSystem,
            UserId = isSystem ? null : userId,
            CreatedAt = now,
            UpdatedAt = now
        };

        _db.TaxonomyNodes.Add(node);
        await _db.SaveChangesAsync(cancellationToken);
        return CreatedAtAction(nameof(GetNodes), new { dimension = node.Dimension }, node);
    }

    [HttpPut("nodes/{id:int}")]
    public async Task<ActionResult<TaxonomyNode>> UpdateNode(
        int id,
        [FromBody] TaxonomyNodeUpsertRequest request,
        CancellationToken cancellationToken = default)
    {
        var userId = GetUserId();
        var isAdmin = User.IsInRole("Admin");

        var node = await _db.TaxonomyNodes.FirstOrDefaultAsync(n => n.Id == id, cancellationToken);
        if (node == null) return NotFound();
        if (node.UserId != userId && !isAdmin) return Forbid();

        if (!string.IsNullOrWhiteSpace(request.Name))
        {
            node.Name = request.Name.Trim();
            node.NormalizedName = MediaCatalogService.NormalizeSearchTerm(request.Name);
        }

        if (request.Aliases != null)
        {
            node.AliasesJson = JsonSerializer.Serialize(
                request.Aliases.Where(a => !string.IsNullOrWhiteSpace(a)).Distinct().ToList());
        }

        node.UpdatedAt = DateTime.UtcNow;
        await _db.SaveChangesAsync(cancellationToken);
        return Ok(node);
    }

    [HttpDelete("nodes/{id:int}")]
    public async Task<IActionResult> DeleteNode(int id, CancellationToken cancellationToken = default)
    {
        var userId = GetUserId();
        var isAdmin = User.IsInRole("Admin");

        var node = await _db.TaxonomyNodes.FirstOrDefaultAsync(n => n.Id == id, cancellationToken);
        if (node == null) return NotFound();
        if (node.UserId != userId && !isAdmin) return Forbid();

        var hasChildren = await _db.TaxonomyNodes.AnyAsync(n => n.ParentId == id, cancellationToken);
        if (hasChildren)
        {
            return Conflict(new { message = "Cannot delete a TaxonomyNode that still has child nodes." });
        }

        _db.TaxonomyNodes.Remove(node);
        await _db.SaveChangesAsync(cancellationToken);
        return NoContent();
    }

    [HttpPost("items/{mediaItemId:int}/nodes/{taxonomyNodeId:int}")]
    public async Task<IActionResult> AttachNodeToItem(
        int mediaItemId,
        int taxonomyNodeId,
        [FromQuery] string source = "Manual",
        CancellationToken cancellationToken = default)
    {
        var userId = GetUserId();

        var itemExists = await _db.MediaItems.AnyAsync(i => i.Id == mediaItemId, cancellationToken);
        if (!itemExists) return NotFound("MediaItem not found.");

        var nodeExists = await _db.TaxonomyNodes.AnyAsync(
            n => n.Id == taxonomyNodeId && (n.UserId == null || n.UserId == userId),
            cancellationToken);
        if (!nodeExists) return NotFound("TaxonomyNode not found.");

        var existing = await _db.MediaItemTaxonomies
            .FirstOrDefaultAsync(mt => mt.MediaItemId == mediaItemId && mt.TaxonomyNodeId == taxonomyNodeId, cancellationToken);

        if (existing == null)
        {
            _db.MediaItemTaxonomies.Add(new MediaItemTaxonomy
            {
                MediaItemId = mediaItemId,
                TaxonomyNodeId = taxonomyNodeId,
                Source = string.IsNullOrWhiteSpace(source) ? "Manual" : source.Trim(),
                Confidence = 1.0,
                CreatedAt = DateTime.UtcNow
            });
            await _db.SaveChangesAsync(cancellationToken);
        }

        return Ok(new { mediaItemId, taxonomyNodeId, attached = true });
    }

    [HttpDelete("items/{mediaItemId:int}/nodes/{taxonomyNodeId:int}")]
    public async Task<IActionResult> DetachNodeFromItem(
        int mediaItemId,
        int taxonomyNodeId,
        CancellationToken cancellationToken = default)
    {
        var existing = await _db.MediaItemTaxonomies
            .FirstOrDefaultAsync(mt => mt.MediaItemId == mediaItemId && mt.TaxonomyNodeId == taxonomyNodeId, cancellationToken);

        if (existing == null) return NotFound();

        _db.MediaItemTaxonomies.Remove(existing);
        await _db.SaveChangesAsync(cancellationToken);
        return NoContent();
    }

    private static string BuildPathSegment(string raw)
    {
        var normalized = raw.Trim().Normalize(NormalizationForm.FormKC).ToLowerInvariant();
        var slug = SlugRegex.Replace(normalized, "_").Trim('_');
        return string.IsNullOrEmpty(slug) ? "node" : slug;
    }
}
