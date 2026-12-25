using Microsoft.Extensions.Caching.Memory;

namespace WebMusic.Backend.Services;

/// <summary>
/// Bounded short-TTL cache of naturally ordered MediaFile IDs for large directories.
/// Eliminates redundant full-directory scans and regex/natural sorting across page turns
/// and locateMediaId jumps while auto-invalidating on count/maxId changes or write mutations.
/// </summary>
public class DirectoryEpisodeOrderCache
{
    private readonly IMemoryCache _memoryCache;
    private long _version;

    // Diagnostics counter exposed for automated performance/cache-hit tests.
    private long _computeCount;
    public long ComputeCount => Interlocked.Read(ref _computeCount);

    public DirectoryEpisodeOrderCache(IMemoryCache memoryCache)
    {
        _memoryCache = memoryCache;
    }

    public void InvalidateAll()
    {
        Interlocked.Increment(ref _version);
    }

    public async Task<IReadOnlyList<int>> GetOrComputeAsync(
        string scopeKey,
        int totalCount,
        int maxId,
        Func<Task<List<int>>> computeOrderedIds)
    {
        var version = Interlocked.Read(ref _version);
        var fullKey = $"dir_ep_order:v{version}:{scopeKey}:n={totalCount}:max={maxId}";

        if (_memoryCache.TryGetValue<IReadOnlyList<int>>(fullKey, out var cached) && cached != null)
        {
            return cached;
        }

        Interlocked.Increment(ref _computeCount);
        var computed = await computeOrderedIds();
        _memoryCache.Set<IReadOnlyList<int>>(
            fullKey,
            computed,
            new MemoryCacheEntryOptions
            {
                SlidingExpiration = TimeSpan.FromSeconds(60),
                AbsoluteExpirationRelativeToNow = TimeSpan.FromMinutes(5)
            });
        return computed;
    }
}
