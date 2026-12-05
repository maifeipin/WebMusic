using System.Text.Json;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services;

public class VirtualCollectionUpsertRequest
{
    public string Name { get; set; } = string.Empty;
    public string? Description { get; set; }
    public MediaCatalogSearchRequest? FilterRule { get; set; }
    public string? FilterRuleJson { get; set; }
    public List<int>? PinnedItemIds { get; set; }
    public List<int>? ExcludedItemIds { get; set; }
}

public class VirtualCollectionExecutionResult
{
    public VirtualCollection Collection { get; set; } = null!;
    public int Total { get; set; }
    public int Page { get; set; }
    public int PageSize { get; set; }
    public List<CatalogMediaItemDto> Items { get; set; } = new();
}

public interface IVirtualCollectionService
{
    Task<List<VirtualCollection>> ListAsync(int userId, CancellationToken cancellationToken = default);
    Task<VirtualCollection?> GetByIdAsync(int userId, int id, CancellationToken cancellationToken = default);
    Task<VirtualCollection> CreateAsync(int userId, VirtualCollectionUpsertRequest request, CancellationToken cancellationToken = default);
    Task<VirtualCollection?> UpdateAsync(int userId, int id, VirtualCollectionUpsertRequest request, CancellationToken cancellationToken = default);
    Task<bool> DeleteAsync(int userId, int id, CancellationToken cancellationToken = default);
    Task<VirtualCollectionExecutionResult?> ExecuteAsync(
        int userId,
        bool isAdmin,
        int id,
        int page = 1,
        int pageSize = 50,
        CancellationToken cancellationToken = default);
}

public class VirtualCollectionService : IVirtualCollectionService
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNameCaseInsensitive = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase
    };

    private readonly AppDbContext _db;
    private readonly IMediaCatalogService _catalog;

    public VirtualCollectionService(AppDbContext db, IMediaCatalogService catalog)
    {
        _db = db;
        _catalog = catalog;
    }

    public async Task<List<VirtualCollection>> ListAsync(int userId, CancellationToken cancellationToken = default)
    {
        return await _db.VirtualCollections
            .AsNoTracking()
            .Where(v => v.UserId == userId)
            .OrderByDescending(v => v.UpdatedAt)
            .ThenBy(v => v.Id)
            .ToListAsync(cancellationToken);
    }

    public async Task<VirtualCollection?> GetByIdAsync(int userId, int id, CancellationToken cancellationToken = default)
    {
        return await _db.VirtualCollections
            .AsNoTracking()
            .FirstOrDefaultAsync(v => v.Id == id && v.UserId == userId, cancellationToken);
    }

    public async Task<VirtualCollection> CreateAsync(
        int userId,
        VirtualCollectionUpsertRequest request,
        CancellationToken cancellationToken = default)
    {
        var now = DateTime.UtcNow;
        var entity = new VirtualCollection
        {
            UserId = userId,
            Name = request.Name.Trim(),
            Description = request.Description?.Trim(),
            FilterRuleJson = SerializeFilterRule(request),
            PinnedItemIdsJson = JsonSerializer.Serialize((request.PinnedItemIds ?? new List<int>()).Distinct().ToList()),
            ExcludedItemIdsJson = JsonSerializer.Serialize((request.ExcludedItemIds ?? new List<int>()).Distinct().ToList()),
            CreatedAt = now,
            UpdatedAt = now
        };

        _db.VirtualCollections.Add(entity);
        await _db.SaveChangesAsync(cancellationToken);
        return entity;
    }

    public async Task<VirtualCollection?> UpdateAsync(
        int userId,
        int id,
        VirtualCollectionUpsertRequest request,
        CancellationToken cancellationToken = default)
    {
        var entity = await _db.VirtualCollections
            .FirstOrDefaultAsync(v => v.Id == id && v.UserId == userId, cancellationToken);
        if (entity == null) return null;

        if (!string.IsNullOrWhiteSpace(request.Name))
        {
            entity.Name = request.Name.Trim();
        }
        entity.Description = request.Description?.Trim();

        if (request.FilterRule != null || !string.IsNullOrWhiteSpace(request.FilterRuleJson))
        {
            entity.FilterRuleJson = SerializeFilterRule(request);
        }
        if (request.PinnedItemIds != null)
        {
            entity.PinnedItemIdsJson = JsonSerializer.Serialize(request.PinnedItemIds.Distinct().ToList());
        }
        if (request.ExcludedItemIds != null)
        {
            entity.ExcludedItemIdsJson = JsonSerializer.Serialize(request.ExcludedItemIds.Distinct().ToList());
        }

        entity.UpdatedAt = DateTime.UtcNow;
        await _db.SaveChangesAsync(cancellationToken);
        return entity;
    }

    public async Task<bool> DeleteAsync(int userId, int id, CancellationToken cancellationToken = default)
    {
        var entity = await _db.VirtualCollections
            .FirstOrDefaultAsync(v => v.Id == id && v.UserId == userId, cancellationToken);
        if (entity == null) return false;

        _db.VirtualCollections.Remove(entity);
        await _db.SaveChangesAsync(cancellationToken);
        return true;
    }

    public async Task<VirtualCollectionExecutionResult?> ExecuteAsync(
        int userId,
        bool isAdmin,
        int id,
        int page = 1,
        int pageSize = 50,
        CancellationToken cancellationToken = default)
    {
        var vc = await _db.VirtualCollections
            .AsNoTracking()
            .FirstOrDefaultAsync(v => v.Id == id && v.UserId == userId, cancellationToken);
        if (vc == null) return null;

        page = Math.Max(1, page);
        pageSize = Math.Clamp(pageSize, 1, 200);

        var filterRule = DeserializeFilterRule(vc.FilterRuleJson);
        var matchedIds = await _catalog.GetMatchingItemIdsAsync(userId, isAdmin, filterRule, cancellationToken);

        var pinnedIds = ParseIntList(vc.PinnedItemIdsJson);
        var excludedIds = new HashSet<int>(ParseIntList(vc.ExcludedItemIdsJson));

        // Verify pinned items are actually visible to this user (respecting OnlyOnline = false visibility)
        var validPinnedIds = new List<int>();
        if (pinnedIds.Count > 0)
        {
            var visiblePinned = await FilterVisibleItemIdsAsync(userId, pinnedIds, cancellationToken);
            foreach (var pid in pinnedIds)
            {
                if (visiblePinned.Contains(pid) && !excludedIds.Contains(pid))
                {
                    validPinnedIds.Add(pid);
                }
            }
        }

        // Compose final ordered ID list: Pinned first (in pin order), then dynamic matches excluding pinned & excluded
        var finalIds = new List<int>(validPinnedIds.Count + matchedIds.Count);
        var seen = new HashSet<int>();

        foreach (var pid in validPinnedIds)
        {
            if (seen.Add(pid))
            {
                finalIds.Add(pid);
            }
        }

        foreach (var mid in matchedIds)
        {
            if (!excludedIds.Contains(mid) && seen.Add(mid))
            {
                finalIds.Add(mid);
            }
        }

        var total = finalIds.Count;
        var pageIds = finalIds.Skip((page - 1) * pageSize).Take(pageSize).ToList();
        var items = await _catalog.LoadItemDtosByIdsAsync(userId, pageIds, cancellationToken);

        return new VirtualCollectionExecutionResult
        {
            Collection = vc,
            Total = total,
            Page = page,
            PageSize = pageSize,
            Items = items
        };
    }

    private async Task<HashSet<int>> FilterVisibleItemIdsAsync(
        int userId,
        List<int> candidateIds,
        CancellationToken cancellationToken)
    {
        var accessibleEndpointIds = await _db.StorageEndpoints
            .AsNoTracking()
            .Where(e => e.UserId == null || e.UserId == userId)
            .Select(e => e.Id)
            .ToListAsync(cancellationToken);

        var accessibleSourceIds = await _db.ScanSources
            .AsNoTracking()
            .Where(s => s.UserId == null || s.UserId == userId)
            .Select(s => s.Id)
            .ToListAsync(cancellationToken);

        var visible = await _db.MediaItems
            .AsNoTracking()
            .Where(m => candidateIds.Contains(m.Id))
            .Where(m => m.MediaFiles.Any(mf =>
                (mf.StorageEndpointId.HasValue && accessibleEndpointIds.Contains(mf.StorageEndpointId.Value)) ||
                (!mf.StorageEndpointId.HasValue && accessibleSourceIds.Contains(mf.ScanSourceId))))
            .Select(m => m.Id)
            .ToListAsync(cancellationToken);

        return new HashSet<int>(visible);
    }

    private static string SerializeFilterRule(VirtualCollectionUpsertRequest request)
    {
        if (request.FilterRule != null)
        {
            return JsonSerializer.Serialize(request.FilterRule, JsonOptions);
        }

        if (!string.IsNullOrWhiteSpace(request.FilterRuleJson))
        {
            // Validate JSON parses cleanly
            using var doc = JsonDocument.Parse(request.FilterRuleJson);
            return doc.RootElement.GetRawText();
        }

        return "{}";
    }

    private static MediaCatalogSearchRequest DeserializeFilterRule(string? json)
    {
        if (string.IsNullOrWhiteSpace(json))
        {
            return new MediaCatalogSearchRequest();
        }

        try
        {
            return JsonSerializer.Deserialize<MediaCatalogSearchRequest>(json, JsonOptions)
                   ?? new MediaCatalogSearchRequest();
        }
        catch
        {
            return new MediaCatalogSearchRequest();
        }
    }

    private static List<int> ParseIntList(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return new List<int>();
        try
        {
            return JsonSerializer.Deserialize<List<int>>(json) ?? new List<int>();
        }
        catch
        {
            return new List<int>();
        }
    }
}
