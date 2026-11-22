using System.Security.Claims;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Mvc;
using WebMusic.Backend.Services;

namespace WebMusic.Backend.Controllers;

[Route("api/catalog")]
[ApiController]
[Authorize]
public class MediaCatalogController : ControllerBase
{
    private readonly IMediaCatalogService _catalog;

    public MediaCatalogController(IMediaCatalogService catalog)
    {
        _catalog = catalog;
    }

    private int GetUserId()
    {
        var claim = User.FindFirst("sub") ?? User.FindFirst(ClaimTypes.NameIdentifier);
        return claim != null && int.TryParse(claim.Value, out var userId) ? userId : 0;
    }

    /// <summary>
    /// Multi-dimensional catalog search supporting Person (with aliases), Collection,
    /// MediaType, ContentKind, hierarchical TaxonomyNodes (with subtree + synonym expansion),
    /// MediaTags numeric ranges, and user-scoped online availability.
    /// </summary>
    [HttpGet("search")]
    public async Task<ActionResult<MediaCatalogSearchResult>> SearchGet(
        [FromQuery] string? q = null,
        [FromQuery] int? personId = null,
        [FromQuery] string? person = null,
        [FromQuery] string? personRole = null,
        [FromQuery] int? collectionId = null,
        [FromQuery] string? collection = null,
        [FromQuery] string? mediaType = null,
        [FromQuery] string? contentKind = null,
        [FromQuery] string? region = null,
        [FromQuery] string? language = null,
        [FromQuery] List<int>? taxonomyNodeId = null,
        [FromQuery] List<string>? taxonomy = null,
        [FromQuery] bool includeSubtree = true,
        [FromQuery] string? tagNamespace = null,
        [FromQuery] string? tagKey = null,
        [FromQuery] string? tagValue = null,
        [FromQuery] double? tagMin = null,
        [FromQuery] double? tagMax = null,
        [FromQuery] bool onlyOnline = true,
        [FromQuery] string? sortBy = null,
        [FromQuery] string? sortDirection = null,
        [FromQuery] int page = 1,
        [FromQuery] int pageSize = 50,
        CancellationToken cancellationToken = default)
    {
        var request = new MediaCatalogSearchRequest
        {
            Query = q,
            PersonId = personId,
            Person = person,
            PersonRole = personRole,
            CollectionId = collectionId,
            Collection = collection,
            MediaType = mediaType,
            ContentKind = contentKind,
            Region = region,
            Language = language,
            TaxonomyNodeIds = taxonomyNodeId,
            OnlyOnline = onlyOnline,
            SortBy = sortBy,
            SortDirection = sortDirection,
            Page = page,
            PageSize = pageSize
        };

        if (taxonomy != null && taxonomy.Count > 0)
        {
            request.Taxonomies = new List<TaxonomyFilterCriterion>();
            foreach (var raw in taxonomy)
            {
                if (string.IsNullOrWhiteSpace(raw)) continue;
                var idx = raw.IndexOf(':');
                if (idx > 0 && idx < raw.Length - 1)
                {
                    request.Taxonomies.Add(new TaxonomyFilterCriterion
                    {
                        Dimension = raw[..idx].Trim(),
                        Term = raw[(idx + 1)..].Trim(),
                        IncludeSubtree = includeSubtree
                    });
                }
                else
                {
                    request.Taxonomies.Add(new TaxonomyFilterCriterion
                    {
                        Term = raw.Trim(),
                        IncludeSubtree = includeSubtree
                    });
                }
            }
        }

        if (!string.IsNullOrWhiteSpace(tagKey))
        {
            request.TagRanges = new List<MediaTagRangeFilter>
            {
                new()
                {
                    Namespace = tagNamespace,
                    Key = tagKey,
                    Value = tagValue,
                    MinValue = tagMin,
                    MaxValue = tagMax
                }
            };
        }

        var result = await _catalog.SearchAsync(GetUserId(), User.IsInRole("Admin"), request, cancellationToken);
        return Ok(result);
    }

    /// <summary>
    /// Structured multi-dimensional search supporting arbitrary combinations of
    /// taxonomy criteria and numeric tag ranges.
    /// </summary>
    [HttpPost("search")]
    public async Task<ActionResult<MediaCatalogSearchResult>> SearchPost(
        [FromBody] MediaCatalogSearchRequest request,
        CancellationToken cancellationToken = default)
    {
        request ??= new MediaCatalogSearchRequest();
        var result = await _catalog.SearchAsync(GetUserId(), User.IsInRole("Admin"), request, cancellationToken);
        return Ok(result);
    }

    /// <summary>
    /// Built-in Zero-Miss Inbox returning user-visible MediaItems missing a Person
    /// or missing a primary Topic/Genre taxonomy node.
    /// </summary>
    [HttpGet("inbox/zero-miss")]
    public async Task<ActionResult<MediaCatalogSearchResult>> GetZeroMissInbox(
        [FromQuery] int page = 1,
        [FromQuery] int pageSize = 50,
        [FromQuery] bool onlyOnline = true,
        CancellationToken cancellationToken = default)
    {
        var result = await _catalog.GetZeroMissInboxAsync(
            GetUserId(),
            User.IsInRole("Admin"),
            page,
            pageSize,
            onlyOnline,
            cancellationToken);
        return Ok(result);
    }

    [HttpGet("items/{id:int}")]
    public async Task<ActionResult<CatalogMediaItemDto>> GetItem(int id, CancellationToken cancellationToken = default)
    {
        var item = await _catalog.GetItemByIdAsync(GetUserId(), User.IsInRole("Admin"), id, cancellationToken);
        if (item == null) return NotFound();
        return Ok(item);
    }
}
