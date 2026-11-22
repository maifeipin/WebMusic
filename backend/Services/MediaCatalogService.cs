using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services;

public class TaxonomyFilterCriterion
{
    public string? Dimension { get; set; }
    public string? Term { get; set; }
    public int? NodeId { get; set; }
    public bool IncludeSubtree { get; set; } = true;
}

public class MediaTagRangeFilter
{
    public string? Namespace { get; set; }
    public string Key { get; set; } = string.Empty;
    public string? Value { get; set; }
    public double? MinValue { get; set; }
    public double? MaxValue { get; set; }
    public string? Status { get; set; } = "approved";
}

public class MediaCatalogSearchRequest
{
    public string? Query { get; set; }
    public int? PersonId { get; set; }
    public string? Person { get; set; }
    public string? PersonRole { get; set; }
    public int? CollectionId { get; set; }
    public string? Collection { get; set; }
    public string? MediaType { get; set; } // Audio, Video, All
    public string? ContentKind { get; set; }
    public List<string>? ContentKinds { get; set; }
    public string? Region { get; set; }
    public string? Language { get; set; }
    public List<int>? TaxonomyNodeIds { get; set; }
    public List<TaxonomyFilterCriterion>? Taxonomies { get; set; }
    public List<MediaTagRangeFilter>? TagRanges { get; set; }
    public bool OnlyOnline { get; set; } = true;
    public string? SortBy { get; set; } // title, year, duration, createdAt, episode
    public string? SortDirection { get; set; } // asc, desc
    public int Page { get; set; } = 1;
    public int PageSize { get; set; } = 50;
}

public class CatalogPersonDto
{
    public int Id { get; set; }
    public string Name { get; set; } = string.Empty;
    public string Role { get; set; } = string.Empty;
    public int OrderIndex { get; set; }
}

public class CatalogTaxonomyDto
{
    public int Id { get; set; }
    public string Dimension { get; set; } = string.Empty;
    public string Name { get; set; } = string.Empty;
    public string Path { get; set; } = string.Empty;
    public string Source { get; set; } = string.Empty;
}

public class CatalogTagDto
{
    public string Namespace { get; set; } = string.Empty;
    public string Key { get; set; } = string.Empty;
    public string Value { get; set; } = string.Empty;
    public double? NumericValue { get; set; }
    public double Confidence { get; set; }
}

public class CatalogFileSummaryDto
{
    public int Id { get; set; }
    public int? StorageEndpointId { get; set; }
    public int StoragePriority { get; set; }
    public string FilePath { get; set; } = string.Empty;
    public string? RelativePath { get; set; }
    public string MediaType { get; set; } = string.Empty;
    public string? Container { get; set; }
    public int? BitrateKbps { get; set; }
    public long SizeBytes { get; set; }
    public string FileStatus { get; set; } = string.Empty;
}

public class CatalogMediaItemDto
{
    public int Id { get; set; }
    public string MediaType { get; set; } = string.Empty;
    public string ContentKind { get; set; } = string.Empty;
    public string CanonicalTitle { get; set; } = string.Empty;
    public long? DurationMs { get; set; }
    public int? ReleaseYear { get; set; }
    public string? PrimaryRegion { get; set; }
    public string? PrimaryLanguage { get; set; }
    public int? CollectionId { get; set; }
    public string? CollectionTitle { get; set; }
    public string? CollectionType { get; set; }
    public int? DiscNumber { get; set; }
    public int? TrackOrEpisodeNumber { get; set; }
    public int OnlineFileCount { get; set; }
    public bool MissingPerson { get; set; }
    public bool MissingPrimaryTaxonomy { get; set; }
    public List<CatalogPersonDto> People { get; set; } = new();
    public List<CatalogTaxonomyDto> Taxonomies { get; set; } = new();
    public List<CatalogTagDto> Tags { get; set; } = new();
    public List<CatalogFileSummaryDto> Files { get; set; } = new();
}

public class MediaCatalogSearchResult
{
    public int Total { get; set; }
    public int Page { get; set; }
    public int PageSize { get; set; }
    public List<CatalogMediaItemDto> Items { get; set; } = new();
}

public class TaxonomyResolutionResult
{
    public string Query { get; set; } = string.Empty;
    public string? Dimension { get; set; }
    public List<TaxonomyNode> MatchedNodes { get; set; } = new();
    public List<int> ExpandedNodeIds { get; set; } = new();
}

public interface IMediaCatalogService
{
    Task<MediaCatalogSearchResult> SearchAsync(
        int userId,
        bool isAdmin,
        MediaCatalogSearchRequest request,
        CancellationToken cancellationToken = default);

    Task<MediaCatalogSearchResult> GetZeroMissInboxAsync(
        int userId,
        bool isAdmin,
        int page = 1,
        int pageSize = 50,
        bool onlyOnline = true,
        CancellationToken cancellationToken = default);

    Task<CatalogMediaItemDto?> GetItemByIdAsync(
        int userId,
        bool isAdmin,
        int mediaItemId,
        CancellationToken cancellationToken = default);

    Task<TaxonomyResolutionResult> ResolveTaxonomyNodesAsync(
        int userId,
        string? dimension,
        string term,
        bool includeSubtree = true,
        CancellationToken cancellationToken = default);

    Task<List<int>> GetMatchingItemIdsAsync(
        int userId,
        bool isAdmin,
        MediaCatalogSearchRequest request,
        CancellationToken cancellationToken = default);

    Task<List<CatalogMediaItemDto>> LoadItemDtosByIdsAsync(
        int userId,
        IReadOnlyList<int> orderedItemIds,
        CancellationToken cancellationToken = default);
}

public class MediaCatalogService : IMediaCatalogService
{
    private static readonly Regex WhitespaceRegex = new(@"\s+", RegexOptions.Compiled);
    private static readonly Regex BookMarkRegex = new(@"[《》<>「」『』""']", RegexOptions.Compiled);

    private readonly AppDbContext _db;

    public MediaCatalogService(AppDbContext db)
    {
        _db = db;
    }

    public async Task<MediaCatalogSearchResult> SearchAsync(
        int userId,
        bool isAdmin,
        MediaCatalogSearchRequest request,
        CancellationToken cancellationToken = default)
    {
        var page = Math.Max(1, request.Page);
        var pageSize = Math.Clamp(request.PageSize, 1, 200);

        var orderedIds = await GetMatchingItemIdsAsync(userId, isAdmin, request, cancellationToken);
        var total = orderedIds.Count;
        var pageIds = orderedIds.Skip((page - 1) * pageSize).Take(pageSize).ToList();
        var items = await LoadItemDtosByIdsAsync(userId, pageIds, cancellationToken);

        return new MediaCatalogSearchResult
        {
            Total = total,
            Page = page,
            PageSize = pageSize,
            Items = items
        };
    }

    public async Task<MediaCatalogSearchResult> GetZeroMissInboxAsync(
        int userId,
        bool isAdmin,
        int page = 1,
        int pageSize = 50,
        bool onlyOnline = true,
        CancellationToken cancellationToken = default)
    {
        page = Math.Max(1, page);
        pageSize = Math.Clamp(pageSize, 1, 200);

        var baseQuery = await BuildUserScopedItemQueryAsync(userId, onlyOnline, cancellationToken);

        var inboxQuery = baseQuery.Where(m =>
            !m.People.Any() ||
            !m.Taxonomies.Any(mt =>
                mt.TaxonomyNode != null &&
                (mt.TaxonomyNode.Dimension == "topic" || mt.TaxonomyNode.Dimension == "genre")));

        var total = await inboxQuery.CountAsync(cancellationToken);
        var pageIds = await inboxQuery
            .OrderByDescending(m => m.CreatedAt)
            .ThenBy(m => m.Id)
            .Skip((page - 1) * pageSize)
            .Take(pageSize)
            .Select(m => m.Id)
            .ToListAsync(cancellationToken);

        var items = await LoadItemDtosByIdsAsync(userId, pageIds, cancellationToken);
        return new MediaCatalogSearchResult
        {
            Total = total,
            Page = page,
            PageSize = pageSize,
            Items = items
        };
    }

    public async Task<CatalogMediaItemDto?> GetItemByIdAsync(
        int userId,
        bool isAdmin,
        int mediaItemId,
        CancellationToken cancellationToken = default)
    {
        var baseQuery = await BuildUserScopedItemQueryAsync(userId, onlyOnline: false, cancellationToken);
        var visible = await baseQuery.AnyAsync(m => m.Id == mediaItemId, cancellationToken);
        if (!visible) return null;

        var dtos = await LoadItemDtosByIdsAsync(userId, new[] { mediaItemId }, cancellationToken);
        return dtos.FirstOrDefault();
    }

    public async Task<TaxonomyResolutionResult> ResolveTaxonomyNodesAsync(
        int userId,
        string? dimension,
        string term,
        bool includeSubtree = true,
        CancellationToken cancellationToken = default)
    {
        var visibleNodes = await LoadVisibleTaxonomyNodesAsync(userId, cancellationToken);
        var matched = MatchTaxonomyNodes(visibleNodes, dimension, term, nodeId: null);
        var expandedIds = ExpandSubtreeIds(visibleNodes, matched, includeSubtree);

        return new TaxonomyResolutionResult
        {
            Query = term,
            Dimension = dimension,
            MatchedNodes = matched,
            ExpandedNodeIds = expandedIds.OrderBy(id => id).ToList()
        };
    }

    public async Task<List<int>> GetMatchingItemIdsAsync(
        int userId,
        bool isAdmin,
        MediaCatalogSearchRequest request,
        CancellationToken cancellationToken = default)
    {
        var query = await BuildUserScopedItemQueryAsync(userId, request.OnlyOnline, cancellationToken);

        // MediaType filter
        if (!string.IsNullOrWhiteSpace(request.MediaType) &&
            !request.MediaType.Equals("all", StringComparison.OrdinalIgnoreCase))
        {
            var normalizedMediaType = NormalizeMediaType(request.MediaType);
            query = query.Where(m => m.MediaType == normalizedMediaType);
        }

        // ContentKind filter
        var kinds = new List<string>();
        if (!string.IsNullOrWhiteSpace(request.ContentKind))
        {
            kinds.Add(request.ContentKind.Trim());
        }
        if (request.ContentKinds != null && request.ContentKinds.Count > 0)
        {
            kinds.AddRange(request.ContentKinds.Where(k => !string.IsNullOrWhiteSpace(k)).Select(k => k.Trim()));
        }
        if (kinds.Count > 0)
        {
            var lowerKinds = kinds.Select(k => k.ToLowerInvariant()).Distinct().ToList();
            query = query.Where(m => lowerKinds.Contains(m.ContentKind.ToLower()));
        }

        // Person filter (ID and/or name+alias matching)
        if (request.PersonId.HasValue)
        {
            var pid = request.PersonId.Value;
            if (!string.IsNullOrWhiteSpace(request.PersonRole))
            {
                var roleLower = request.PersonRole.Trim().ToLowerInvariant();
                query = query.Where(m => m.People.Any(mp => mp.PersonId == pid && mp.Role.ToLower() == roleLower));
            }
            else
            {
                query = query.Where(m => m.People.Any(mp => mp.PersonId == pid));
            }
        }
        else if (!string.IsNullOrWhiteSpace(request.Person))
        {
            var matchedPersonIds = await ResolvePersonIdsAsync(request.Person, cancellationToken);
            if (matchedPersonIds.Count == 0)
            {
                return new List<int>();
            }

            if (!string.IsNullOrWhiteSpace(request.PersonRole))
            {
                var roleLower = request.PersonRole.Trim().ToLowerInvariant();
                query = query.Where(m => m.People.Any(mp => matchedPersonIds.Contains(mp.PersonId) && mp.Role.ToLower() == roleLower));
            }
            else
            {
                query = query.Where(m => m.People.Any(mp => matchedPersonIds.Contains(mp.PersonId)));
            }
        }

        // Collection filter
        if (request.CollectionId.HasValue)
        {
            var cid = request.CollectionId.Value;
            query = query.Where(m => m.CollectionId == cid);
        }
        else if (!string.IsNullOrWhiteSpace(request.Collection))
        {
            var normCol = NormalizeSearchTerm(request.Collection);
            var matchedColIds = await _db.Collections
                .AsNoTracking()
                .Where(c => c.NormalizedTitle.Contains(normCol) || c.Title.ToLower().Contains(normCol))
                .Select(c => c.Id)
                .ToListAsync(cancellationToken);

            if (matchedColIds.Count == 0) return new List<int>();
            query = query.Where(m => m.CollectionId.HasValue && matchedColIds.Contains(m.CollectionId.Value));
        }

        // Load taxonomy nodes once if any taxonomy, region, or language filter is present
        List<TaxonomyNode>? visibleTaxonomyNodes = null;
        async Task<List<TaxonomyNode>> GetVisibleNodesAsync()
        {
            return visibleTaxonomyNodes ??= await LoadVisibleTaxonomyNodesAsync(userId, cancellationToken);
        }

        // Region filter (matches PrimaryRegion OR region taxonomy node subtree/synonym)
        if (!string.IsNullOrWhiteSpace(request.Region))
        {
            var normRegion = NormalizeSearchTerm(request.Region);
            var nodes = await GetVisibleNodesAsync();
            var matchedRegionNodes = MatchTaxonomyNodes(nodes, "region", request.Region, nodeId: null);
            var regionNodeIds = ExpandSubtreeIds(nodes, matchedRegionNodes, includeSubtree: true).ToList();

            query = query.Where(m =>
                (m.PrimaryRegion != null && m.PrimaryRegion.ToLower() == normRegion) ||
                (regionNodeIds.Count > 0 && m.Taxonomies.Any(mt => regionNodeIds.Contains(mt.TaxonomyNodeId))));
        }

        // Language filter (matches PrimaryLanguage OR language taxonomy node subtree/synonym)
        if (!string.IsNullOrWhiteSpace(request.Language))
        {
            var normLang = NormalizeSearchTerm(request.Language);
            var nodes = await GetVisibleNodesAsync();
            var matchedLangNodes = MatchTaxonomyNodes(nodes, "language", request.Language, nodeId: null);
            var langNodeIds = ExpandSubtreeIds(nodes, matchedLangNodes, includeSubtree: true).ToList();

            query = query.Where(m =>
                (m.PrimaryLanguage != null && m.PrimaryLanguage.ToLower() == normLang) ||
                (langNodeIds.Count > 0 && m.Taxonomies.Any(mt => langNodeIds.Contains(mt.TaxonomyNodeId))));
        }

        // Explicit TaxonomyNodeIds filter (expanded with subtrees)
        if (request.TaxonomyNodeIds != null && request.TaxonomyNodeIds.Count > 0)
        {
            var nodes = await GetVisibleNodesAsync();
            var matched = nodes.Where(n => request.TaxonomyNodeIds.Contains(n.Id)).ToList();
            var expanded = ExpandSubtreeIds(nodes, matched, includeSubtree: true).ToList();
            if (expanded.Count == 0) return new List<int>();
            query = query.Where(m => m.Taxonomies.Any(mt => expanded.Contains(mt.TaxonomyNodeId)));
        }

        // Structured Taxonomy filters (AND across criteria, OR within each criterion's subtree/synonyms)
        if (request.Taxonomies != null && request.Taxonomies.Count > 0)
        {
            var nodes = await GetVisibleNodesAsync();
            foreach (var criterion in request.Taxonomies)
            {
                if (!criterion.NodeId.HasValue && string.IsNullOrWhiteSpace(criterion.Term))
                    continue;

                var matched = MatchTaxonomyNodes(nodes, criterion.Dimension, criterion.Term, criterion.NodeId);
                var expanded = ExpandSubtreeIds(nodes, matched, criterion.IncludeSubtree).ToList();
                if (expanded.Count == 0)
                {
                    return new List<int>();
                }

                query = query.Where(m => m.Taxonomies.Any(mt => expanded.Contains(mt.TaxonomyNodeId)));
            }
        }

        // MediaTag numeric range / exact value filters (AND across criteria)
        if (request.TagRanges != null && request.TagRanges.Count > 0)
        {
            foreach (var tr in request.TagRanges)
            {
                if (string.IsNullOrWhiteSpace(tr.Key)) continue;

                var ns = tr.Namespace?.Trim().ToLowerInvariant();
                var key = tr.Key.Trim().ToLowerInvariant();
                var val = tr.Value?.Trim().ToLowerInvariant();
                var status = string.IsNullOrWhiteSpace(tr.Status) ? null : tr.Status.Trim().ToLowerInvariant();
                var minVal = tr.MinValue;
                var maxVal = tr.MaxValue;

                query = query.Where(m => m.Tags.Any(t =>
                    (ns == null || t.Namespace.ToLower() == ns) &&
                    t.Key.ToLower() == key &&
                    (status == null || t.Status.ToLower() == status) &&
                    (val == null || t.Value.ToLower() == val) &&
                    (!minVal.HasValue || (t.NumericValue.HasValue && t.NumericValue.Value >= minVal.Value)) &&
                    (!maxVal.HasValue || (t.NumericValue.HasValue && t.NumericValue.Value <= maxVal.Value))));
            }
        }

        // Free-text Query filter across Title, Person (incl. aliases), and Collection
        if (!string.IsNullOrWhiteSpace(request.Query))
        {
            var normQ = NormalizeSearchTerm(request.Query);
            var matchedPersonIds = await ResolvePersonIdsAsync(request.Query, cancellationToken);
            query = query.Where(m =>
                m.NormalizedTitle.Contains(normQ) ||
                m.CanonicalTitle.ToLower().Contains(normQ) ||
                (m.Collection != null && m.Collection.NormalizedTitle.Contains(normQ)) ||
                (matchedPersonIds.Count > 0 && m.People.Any(mp => matchedPersonIds.Contains(mp.PersonId))));
        }

        // Sorting
        var desc = string.Equals(request.SortDirection, "desc", StringComparison.OrdinalIgnoreCase);
        var sortBy = (request.SortBy ?? "title").Trim().ToLowerInvariant();

        IOrderedQueryable<MediaItem> ordered = sortBy switch
        {
            "year" => desc
                ? query.OrderByDescending(m => m.ReleaseYear).ThenBy(m => m.Id)
                : query.OrderBy(m => m.ReleaseYear).ThenBy(m => m.Id),
            "duration" => desc
                ? query.OrderByDescending(m => m.DurationMs).ThenBy(m => m.Id)
                : query.OrderBy(m => m.DurationMs).ThenBy(m => m.Id),
            "createdat" => desc
                ? query.OrderByDescending(m => m.CreatedAt).ThenBy(m => m.Id)
                : query.OrderBy(m => m.CreatedAt).ThenBy(m => m.Id),
            "episode" => desc
                ? query.OrderByDescending(m => m.DiscNumber).ThenByDescending(m => m.TrackOrEpisodeNumber).ThenBy(m => m.Id)
                : query.OrderBy(m => m.DiscNumber).ThenBy(m => m.TrackOrEpisodeNumber).ThenBy(m => m.Id),
            _ => desc
                ? query.OrderByDescending(m => m.SortTitle).ThenBy(m => m.Id)
                : query.OrderBy(m => m.SortTitle).ThenBy(m => m.Id)
        };

        return await ordered.Select(m => m.Id).ToListAsync(cancellationToken);
    }

    public async Task<List<CatalogMediaItemDto>> LoadItemDtosByIdsAsync(
        int userId,
        IReadOnlyList<int> orderedItemIds,
        CancellationToken cancellationToken = default)
    {
        if (orderedItemIds.Count == 0) return new List<CatalogMediaItemDto>();

        var idSet = orderedItemIds.Distinct().ToList();
        var (accessibleEndpointIds, accessibleSourceIds) = await GetUserAccessibleStorageAsync(userId, cancellationToken);

        var items = await _db.MediaItems
            .AsNoTracking()
            .Where(m => idSet.Contains(m.Id))
            .Include(m => m.Collection)
            .Include(m => m.People)
                .ThenInclude(mp => mp.Person)
            .Include(m => m.Taxonomies)
                .ThenInclude(mt => mt.TaxonomyNode)
            .Include(m => m.Tags)
            .Include(m => m.MediaFiles)
                .ThenInclude(mf => mf.StorageEndpoint)
            .ToListAsync(cancellationToken);

        var dtoById = new Dictionary<int, CatalogMediaItemDto>(items.Count);
        foreach (var item in items)
        {
            var visibleFiles = item.MediaFiles
                .Where(mf =>
                    (mf.StorageEndpointId.HasValue && accessibleEndpointIds.Contains(mf.StorageEndpointId.Value)) ||
                    (!mf.StorageEndpointId.HasValue && accessibleSourceIds.Contains(mf.ScanSourceId)))
                .OrderBy(mf => mf.FileStatus == "Online" && !mf.IsDeleted ? 0 : 1)
                .ThenBy(mf => mf.StorageEndpoint?.Priority ?? 100)
                .ThenByDescending(mf => mf.BitrateKbps ?? 0)
                .ThenByDescending(mf => mf.SizeBytes)
                .Select(mf => new CatalogFileSummaryDto
                {
                    Id = mf.Id,
                    StorageEndpointId = mf.StorageEndpointId,
                    StoragePriority = mf.StorageEndpoint?.Priority ?? 100,
                    FilePath = mf.FilePath,
                    RelativePath = mf.RelativePath,
                    MediaType = mf.MediaType,
                    Container = mf.Container,
                    BitrateKbps = mf.BitrateKbps,
                    SizeBytes = mf.SizeBytes,
                    FileStatus = mf.FileStatus
                })
                .ToList();

            var onlineCount = visibleFiles.Count(f => f.FileStatus == "Online");
            var people = item.People
                .Where(mp => mp.Person != null)
                .OrderBy(mp => mp.OrderIndex)
                .ThenBy(mp => mp.Id)
                .Select(mp => new CatalogPersonDto
                {
                    Id = mp.PersonId,
                    Name = mp.Person!.Name,
                    Role = mp.Role,
                    OrderIndex = mp.OrderIndex
                })
                .ToList();

            var taxonomies = item.Taxonomies
                .Where(mt => mt.TaxonomyNode != null)
                .OrderBy(mt => mt.TaxonomyNode!.Dimension)
                .ThenBy(mt => mt.TaxonomyNode!.Path)
                .Select(mt => new CatalogTaxonomyDto
                {
                    Id = mt.TaxonomyNodeId,
                    Dimension = mt.TaxonomyNode!.Dimension,
                    Name = mt.TaxonomyNode.Name,
                    Path = mt.TaxonomyNode.Path,
                    Source = mt.Source
                })
                .ToList();

            var tags = item.Tags
                .Where(t => t.Status == "approved")
                .OrderBy(t => t.Namespace)
                .ThenBy(t => t.Key)
                .Select(t => new CatalogTagDto
                {
                    Namespace = t.Namespace,
                    Key = t.Key,
                    Value = t.Value,
                    NumericValue = t.NumericValue,
                    Confidence = t.Confidence
                })
                .ToList();

            var hasPrimaryTaxonomy = taxonomies.Any(t =>
                t.Dimension.Equals("topic", StringComparison.OrdinalIgnoreCase) ||
                t.Dimension.Equals("genre", StringComparison.OrdinalIgnoreCase));

            dtoById[item.Id] = new CatalogMediaItemDto
            {
                Id = item.Id,
                MediaType = item.MediaType,
                ContentKind = item.ContentKind,
                CanonicalTitle = item.CanonicalTitle,
                DurationMs = item.DurationMs,
                ReleaseYear = item.ReleaseYear,
                PrimaryRegion = item.PrimaryRegion,
                PrimaryLanguage = item.PrimaryLanguage,
                CollectionId = item.CollectionId,
                CollectionTitle = item.Collection?.Title,
                CollectionType = item.Collection?.CollectionType,
                DiscNumber = item.DiscNumber,
                TrackOrEpisodeNumber = item.TrackOrEpisodeNumber,
                OnlineFileCount = onlineCount,
                MissingPerson = people.Count == 0,
                MissingPrimaryTaxonomy = !hasPrimaryTaxonomy,
                People = people,
                Taxonomies = taxonomies,
                Tags = tags,
                Files = visibleFiles
            };
        }

        var result = new List<CatalogMediaItemDto>(orderedItemIds.Count);
        foreach (var id in orderedItemIds)
        {
            if (dtoById.TryGetValue(id, out var dto))
            {
                result.Add(dto);
            }
        }
        return result;
    }

    private async Task<IQueryable<MediaItem>> BuildUserScopedItemQueryAsync(
        int userId,
        bool onlyOnline,
        CancellationToken cancellationToken)
    {
        var (accessibleEndpointIds, accessibleSourceIds) = await GetUserAccessibleStorageAsync(userId, cancellationToken);

        var onlineEndpointIds = await _db.StorageEndpoints
            .AsNoTracking()
            .Where(e => (e.UserId == null || e.UserId == userId) && e.IsOnline)
            .Select(e => e.Id)
            .ToListAsync(cancellationToken);

        var query = _db.MediaItems.AsNoTracking();

        if (onlyOnline)
        {
            query = query.Where(m => m.MediaFiles.Any(mf =>
                !mf.IsDeleted &&
                mf.FileStatus == "Online" &&
                ((mf.StorageEndpointId.HasValue && onlineEndpointIds.Contains(mf.StorageEndpointId.Value)) ||
                 (!mf.StorageEndpointId.HasValue && accessibleSourceIds.Contains(mf.ScanSourceId)))));
        }
        else
        {
            query = query.Where(m => m.MediaFiles.Any(mf =>
                (mf.StorageEndpointId.HasValue && accessibleEndpointIds.Contains(mf.StorageEndpointId.Value)) ||
                (!mf.StorageEndpointId.HasValue && accessibleSourceIds.Contains(mf.ScanSourceId))));
        }

        return query;
    }

    private async Task<(List<int> EndpointIds, List<int> SourceIds)> GetUserAccessibleStorageAsync(
        int userId,
        CancellationToken cancellationToken)
    {
        var endpointIds = await _db.StorageEndpoints
            .AsNoTracking()
            .Where(e => e.UserId == null || e.UserId == userId)
            .Select(e => e.Id)
            .ToListAsync(cancellationToken);

        var sourceIds = await _db.ScanSources
            .AsNoTracking()
            .Where(s => s.UserId == null || s.UserId == userId)
            .Select(s => s.Id)
            .ToListAsync(cancellationToken);

        return (endpointIds, sourceIds);
    }

    private async Task<List<int>> ResolvePersonIdsAsync(string personTerm, CancellationToken cancellationToken)
    {
        var normTerm = NormalizeSearchTerm(personTerm);
        if (string.IsNullOrEmpty(normTerm)) return new List<int>();

        var people = await _db.People
            .AsNoTracking()
            .Select(p => new { p.Id, p.Name, p.NormalizedName, p.AliasesJson })
            .ToListAsync(cancellationToken);

        var matched = new List<int>();
        foreach (var p in people)
        {
            if (NormalizeSearchTerm(p.NormalizedName) == normTerm ||
                NormalizeSearchTerm(p.Name) == normTerm ||
                NormalizeSearchTerm(p.Name).Contains(normTerm, StringComparison.Ordinal))
            {
                matched.Add(p.Id);
                continue;
            }

            foreach (var alias in ParseStringArray(p.AliasesJson))
            {
                var normAlias = NormalizeSearchTerm(alias);
                if (!string.IsNullOrEmpty(normAlias) &&
                    (normAlias == normTerm || normAlias.Contains(normTerm, StringComparison.Ordinal)))
                {
                    matched.Add(p.Id);
                    break;
                }
            }
        }

        return matched;
    }

    private async Task<List<TaxonomyNode>> LoadVisibleTaxonomyNodesAsync(int userId, CancellationToken cancellationToken)
    {
        return await _db.TaxonomyNodes
            .AsNoTracking()
            .Where(n => n.UserId == null || n.UserId == userId)
            .ToListAsync(cancellationToken);
    }

    private static List<TaxonomyNode> MatchTaxonomyNodes(
        List<TaxonomyNode> visibleNodes,
        string? dimension,
        string? term,
        int? nodeId)
    {
        var candidates = string.IsNullOrWhiteSpace(dimension)
            ? visibleNodes
            : visibleNodes.Where(n => n.Dimension.Equals(dimension.Trim(), StringComparison.OrdinalIgnoreCase)).ToList();

        if (nodeId.HasValue)
        {
            return candidates.Where(n => n.Id == nodeId.Value).ToList();
        }

        var normTerm = NormalizeSearchTerm(term);
        if (string.IsNullOrEmpty(normTerm)) return new List<TaxonomyNode>();

        var matched = new List<TaxonomyNode>();
        foreach (var node in candidates)
        {
            if (NormalizeSearchTerm(node.NormalizedName) == normTerm ||
                NormalizeSearchTerm(node.Name) == normTerm ||
                node.Path.Equals(normTerm, StringComparison.OrdinalIgnoreCase))
            {
                matched.Add(node);
                continue;
            }

            foreach (var alias in ParseStringArray(node.AliasesJson))
            {
                if (NormalizeSearchTerm(alias) == normTerm)
                {
                    matched.Add(node);
                    break;
                }
            }
        }

        return matched;
    }

    private static HashSet<int> ExpandSubtreeIds(
        List<TaxonomyNode> visibleNodes,
        List<TaxonomyNode> roots,
        bool includeSubtree)
    {
        var result = new HashSet<int>();
        if (roots.Count == 0) return result;

        foreach (var r in roots)
        {
            result.Add(r.Id);
        }

        if (!includeSubtree) return result;

        // 1. Materialized path prefix expansion (e.g., "guoxue" -> "guoxue.yijing", "guoxue.lunyu")
        var rootPaths = roots
            .Where(r => !string.IsNullOrWhiteSpace(r.Path))
            .Select(r => r.Path.TrimEnd('.'))
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToList();

        if (rootPaths.Count > 0)
        {
            foreach (var node in visibleNodes)
            {
                if (string.IsNullOrWhiteSpace(node.Path)) continue;
                foreach (var rp in rootPaths)
                {
                    if (node.Path.Equals(rp, StringComparison.OrdinalIgnoreCase) ||
                        node.Path.StartsWith(rp + ".", StringComparison.OrdinalIgnoreCase))
                    {
                        result.Add(node.Id);
                        break;
                    }
                }
            }
        }

        // 2. ParentId graph traversal fallback (guarantees completeness even if Path was not populated)
        var childrenByParent = visibleNodes
            .Where(n => n.ParentId.HasValue)
            .GroupBy(n => n.ParentId!.Value)
            .ToDictionary(g => g.Key, g => g.Select(n => n.Id).ToList());

        var queue = new Queue<int>(result);
        while (queue.Count > 0)
        {
            var current = queue.Dequeue();
            if (childrenByParent.TryGetValue(current, out var children))
            {
                foreach (var childId in children)
                {
                    if (result.Add(childId))
                    {
                        queue.Enqueue(childId);
                    }
                }
            }
        }

        return result;
    }

    public static string NormalizeSearchTerm(string? value)
    {
        if (string.IsNullOrWhiteSpace(value)) return string.Empty;
        var stripped = BookMarkRegex.Replace(value.Trim(), string.Empty);
        var normalized = stripped.Normalize(NormalizationForm.FormKC).ToLowerInvariant();
        return WhitespaceRegex.Replace(normalized, " ").Trim();
    }

    public static List<string> ParseStringArray(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return new List<string>();
        try
        {
            return JsonSerializer.Deserialize<List<string>>(json) ?? new List<string>();
        }
        catch
        {
            return new List<string>();
        }
    }

    private static string NormalizeMediaType(string raw)
    {
        var lower = raw.Trim().ToLowerInvariant();
        return lower switch
        {
            "video" or "mv" => "Video",
            _ => "Audio"
        };
    }
}
