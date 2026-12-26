using System.Collections.Concurrent;

namespace WebMusic.Backend.Services;

/// <summary>
/// Per-ParentPath raw aggregation row loaded once per source during cold tree build.
/// Keeps SQL payload compact (~6.7k rows for 137k media files) without reading full MediaFile DTOs.
/// </summary>
public sealed record SourceParentPathCountRow(
    string? ParentPath,
    int TotalCount,
    int VideoCount,
    int AudioCount);

/// <summary>
/// Immutable per-folder node stored inside a cached source directory tree snapshot.
/// </summary>
public sealed class DirectoryFolderAggregate
{
    public string Name { get; }
    public string DbPath { get; }
    public string NormalizedLowerPath { get; }
    public int TotalCount { get; internal set; }
    public int VideoCount { get; internal set; }
    public int AudioCount { get; internal set; }
    public int DirectTotalCount { get; internal set; }
    public int DirectVideoCount { get; internal set; }
    public int DirectAudioCount { get; internal set; }
    public IReadOnlyList<DirectoryFolderAggregate> Children => _children;

    internal readonly List<DirectoryFolderAggregate> _children = new();

    public DirectoryFolderAggregate(string name, string dbPath, string normalizedLowerPath)
    {
        Name = name;
        DbPath = dbPath;
        NormalizedLowerPath = normalizedLowerPath;
    }

    public int CountFor(string mediaType) => mediaType switch
    {
        "video" => VideoCount,
        "audio" => AudioCount,
        _ => TotalCount
    };

    public int DirectCountFor(string mediaType) => mediaType switch
    {
        "video" => DirectVideoCount,
        "audio" => DirectAudioCount,
        _ => DirectTotalCount
    };

    public int SubfolderCountFor(string mediaType)
    {
        var count = 0;
        for (var i = 0; i < _children.Count; i++)
        {
            if (_children[i].CountFor(mediaType) > 0)
            {
                count++;
            }
        }
        return count;
    }
}

/// <summary>
/// Query projection of a single directory folder node for a requested mediaType filter.
/// </summary>
public sealed record DirectoryFolderProjection(
    string Name,
    string DbPath,
    int Count,
    int DirectFileCount,
    int SubfolderCount,
    bool HasSubfolders,
    int VideoCount,
    int AudioCount,
    int DirectVideoCount,
    int DirectAudioCount);

/// <summary>
/// Immutable in-memory directory tree snapshot for a single ScanSource.
/// Built from active (!IsDeleted) MediaFiles only; supports O(1) lookup for any depth.
/// </summary>
public sealed class SourceDirectoryTreeSnapshot
{
    public int SourceId { get; }
    public DateTimeOffset BuiltAtUtc { get; }
    public DirectoryFolderAggregate Root { get; }
    private readonly Dictionary<string, DirectoryFolderAggregate> _byLowerPath;

    public SourceDirectoryTreeSnapshot(
        int sourceId,
        DateTimeOffset builtAtUtc,
        DirectoryFolderAggregate root,
        Dictionary<string, DirectoryFolderAggregate> byLowerPath)
    {
        SourceId = sourceId;
        BuiltAtUtc = builtAtUtc;
        Root = root;
        _byLowerPath = byLowerPath;
    }

    public DirectoryFolderAggregate? FindNode(string? normalizedDbPath)
    {
        var key = string.IsNullOrEmpty(normalizedDbPath)
            ? string.Empty
            : normalizedDbPath.ToLowerInvariant();
        return _byLowerPath.TryGetValue(key, out var node) ? node : null;
    }

    public DirectoryFolderProjection GetRootProjection(string targetMediaType)
    {
        var subCount = Root.SubfolderCountFor(targetMediaType);
        return new DirectoryFolderProjection(
            Name: string.Empty,
            DbPath: string.Empty,
            Count: Root.CountFor(targetMediaType),
            DirectFileCount: Root.DirectCountFor(targetMediaType),
            SubfolderCount: subCount,
            HasSubfolders: subCount > 0,
            VideoCount: Root.VideoCount,
            AudioCount: Root.AudioCount,
            DirectVideoCount: Root.DirectVideoCount,
            DirectAudioCount: Root.DirectAudioCount);
    }

    public List<DirectoryFolderProjection> GetChildFolders(string? normalizedDbPath, string targetMediaType)
    {
        var node = FindNode(normalizedDbPath);
        if (node == null || node.Children.Count == 0)
        {
            return new List<DirectoryFolderProjection>();
        }

        var result = new List<DirectoryFolderProjection>(node.Children.Count);
        for (var i = 0; i < node.Children.Count; i++)
        {
            var child = node.Children[i];
            var count = child.CountFor(targetMediaType);
            if (count <= 0) continue;

            var childSubCount = child.SubfolderCountFor(targetMediaType);
            result.Add(new DirectoryFolderProjection(
                Name: child.Name,
                DbPath: child.DbPath,
                Count: count,
                DirectFileCount: child.DirectCountFor(targetMediaType),
                SubfolderCount: childSubCount,
                HasSubfolders: childSubCount > 0,
                VideoCount: child.VideoCount,
                AudioCount: child.AudioCount,
                DirectVideoCount: child.DirectVideoCount,
                DirectAudioCount: child.DirectAudioCount));
        }
        return result;
    }

    public static SourceDirectoryTreeSnapshot Build(
        int sourceId,
        IReadOnlyList<SourceParentPathCountRow> rows,
        PathResolver pathResolver,
        DateTimeOffset builtAtUtc)
    {
        var root = new DirectoryFolderAggregate(string.Empty, string.Empty, string.Empty);
        var byLowerPath = new Dictionary<string, DirectoryFolderAggregate>(StringComparer.Ordinal)
        {
            [string.Empty] = root
        };

        for (var i = 0; i < rows.Count; i++)
        {
            var row = rows[i];
            if (row.TotalCount <= 0) continue;

            var cleanPath = pathResolver.NormalizePath(row.ParentPath);
            root.TotalCount += row.TotalCount;
            root.VideoCount += row.VideoCount;
            root.AudioCount += row.AudioCount;

            if (string.IsNullOrEmpty(cleanPath))
            {
                root.DirectTotalCount += row.TotalCount;
                root.DirectVideoCount += row.VideoCount;
                root.DirectAudioCount += row.AudioCount;
                continue;
            }

            var segments = cleanPath.Split('/', StringSplitOptions.RemoveEmptyEntries);
            var parentNode = root;
            var currentDbPath = string.Empty;
            var currentLowerPath = string.Empty;

            for (var s = 0; s < segments.Length; s++)
            {
                var seg = segments[s];
                currentDbPath = string.IsNullOrEmpty(currentDbPath) ? seg : $"{currentDbPath}/{seg}";
                currentLowerPath = string.IsNullOrEmpty(currentLowerPath)
                    ? seg.ToLowerInvariant()
                    : $"{currentLowerPath}/{seg.ToLowerInvariant()}";

                if (!byLowerPath.TryGetValue(currentLowerPath, out var childNode))
                {
                    childNode = new DirectoryFolderAggregate(seg, currentDbPath, currentLowerPath);
                    byLowerPath[currentLowerPath] = childNode;
                    parentNode._children.Add(childNode);
                }

                childNode.TotalCount += row.TotalCount;
                childNode.VideoCount += row.VideoCount;
                childNode.AudioCount += row.AudioCount;

                if (s == segments.Length - 1)
                {
                    childNode.DirectTotalCount += row.TotalCount;
                    childNode.DirectVideoCount += row.VideoCount;
                    childNode.DirectAudioCount += row.AudioCount;
                }

                parentNode = childNode;
            }
        }

        // Pre-sort every folder's immediate children using the shared natural episode/season comparer.
        foreach (var node in byLowerPath.Values)
        {
            if (node._children.Count > 1)
            {
                node._children.Sort((a, b) => VideoEpisodeNaturalComparer.CompareNatural(a.Name, b.Name));
            }
        }

        return new SourceDirectoryTreeSnapshot(sourceId, builtAtUtc, root, byLowerPath);
    }
}

/// <summary>
/// Thread-safe per-ScanSource in-memory directory tree cache with:
/// 1. Per-source single-flight request coalescing (10 concurrent callers on the same source build once;
///    different sources build concurrently without blocking each other).
/// 2. Monotonic version protection (stale in-flight builds invalidated mid-flight never overwrite newer cache state).
/// 3. Coalesced manual refresh (concurrent forceRefresh requests share one fresh build).
/// 4. Sliding + absolute TTL and explicit source/global invalidation hooks.
/// NOTE: Callers MUST enforce per-user ScanSource authorization BEFORE reading or building from this cache.
/// </summary>
public class DirectoryTreeIndexCache
{
    private sealed class InFlightBuild
    {
        public long TargetSourceVersion { get; init; }
        public long TargetGlobalVersion { get; init; }
        public bool IsForceRefresh { get; init; }
        public Task<SourceDirectoryTreeSnapshot> Task { get; set; } = null!;
    }

    private sealed class SourceCacheSlot
    {
        public readonly object Sync = new();
        public long SourceVersion;
        public long CachedGlobalVersion;
        public SourceDirectoryTreeSnapshot? CachedSnapshot;
        public DateTimeOffset SlidingExpiresAtUtc;
        public DateTimeOffset AbsoluteExpiresAtUtc;
        public InFlightBuild? ActiveBuild;
    }

    private readonly PathResolver _pathResolver;
    private readonly Func<DateTimeOffset> _utcNow;
    private readonly TimeSpan _slidingTtl;
    private readonly TimeSpan _absoluteTtl;
    private readonly ConcurrentDictionary<int, SourceCacheSlot> _slots = new();
    private readonly ConcurrentDictionary<int, long> _sourceBuildCounts = new();

    private long _globalVersion;
    private long _totalBuildCount;

    public long TotalBuildCount => Interlocked.Read(ref _totalBuildCount);

    public long GetSourceBuildCount(int sourceId) =>
        _sourceBuildCounts.TryGetValue(sourceId, out var c) ? c : 0L;

    public DirectoryTreeIndexCache(
        PathResolver pathResolver,
        TimeSpan? slidingTtl = null,
        TimeSpan? absoluteTtl = null,
        Func<DateTimeOffset>? utcNow = null)
    {
        _pathResolver = pathResolver;
        _slidingTtl = slidingTtl ?? TimeSpan.FromMinutes(2);
        _absoluteTtl = absoluteTtl ?? TimeSpan.FromMinutes(10);
        _utcNow = utcNow ?? (() => DateTimeOffset.UtcNow);
    }

    public void InvalidateSource(int sourceId)
    {
        var slot = _slots.GetOrAdd(sourceId, _ => new SourceCacheSlot());
        lock (slot.Sync)
        {
            slot.SourceVersion++;
            slot.CachedSnapshot = null;
            slot.ActiveBuild = null;
        }
    }

    public void InvalidateAll()
    {
        Interlocked.Increment(ref _globalVersion);
        foreach (var slot in _slots.Values)
        {
            lock (slot.Sync)
            {
                slot.SourceVersion++;
                slot.CachedSnapshot = null;
                slot.ActiveBuild = null;
            }
        }
    }

    public async Task<SourceDirectoryTreeSnapshot> GetOrBuildSourceTreeAsync(
        int sourceId,
        bool forceRefresh,
        Func<Task<IReadOnlyList<SourceParentPathCountRow>>> loader,
        CancellationToken cancellationToken = default)
    {
        var slot = _slots.GetOrAdd(sourceId, _ => new SourceCacheSlot());
        Task<SourceDirectoryTreeSnapshot> buildTask;

        lock (slot.Sync)
        {
            var now = _utcNow();
            var globalVer = Volatile.Read(ref _globalVersion);

            if (!forceRefresh &&
                slot.CachedSnapshot != null &&
                slot.CachedGlobalVersion == globalVer &&
                now < slot.SlidingExpiresAtUtc &&
                now < slot.AbsoluteExpiresAtUtc)
            {
                slot.SlidingExpiresAtUtc = now + _slidingTtl;
                return slot.CachedSnapshot;
            }

            if (slot.ActiveBuild != null &&
                !slot.ActiveBuild.Task.IsCompleted &&
                slot.ActiveBuild.TargetSourceVersion == slot.SourceVersion &&
                slot.ActiveBuild.TargetGlobalVersion == globalVer)
            {
                // Coalesce both normal concurrent callers AND concurrent forceRefresh callers.
                if (!forceRefresh || slot.ActiveBuild.IsForceRefresh)
                {
                    buildTask = slot.ActiveBuild.Task;
                }
                else
                {
                    // A forceRefresh arrives while a non-refresh build is running: bump version so the
                    // older build cannot overwrite our fresh result and start a single coalesced refresh build.
                    slot.SourceVersion++;
                    slot.CachedSnapshot = null;
                    buildTask = StartBuildLocked(slot, sourceId, slot.SourceVersion, globalVer, isForceRefresh: true, loader);
                }
            }
            else
            {
                if (forceRefresh)
                {
                    slot.SourceVersion++;
                    slot.CachedSnapshot = null;
                }
                buildTask = StartBuildLocked(slot, sourceId, slot.SourceVersion, globalVer, isForceRefresh: forceRefresh, loader);
            }
        }

        return cancellationToken.CanBeCanceled
            ? await buildTask.WaitAsync(cancellationToken)
            : await buildTask;
    }

    private Task<SourceDirectoryTreeSnapshot> StartBuildLocked(
        SourceCacheSlot slot,
        int sourceId,
        long capturedSourceVersion,
        long capturedGlobalVersion,
        bool isForceRefresh,
        Func<Task<IReadOnlyList<SourceParentPathCountRow>>> loader)
    {
        var inFlight = new InFlightBuild
        {
            TargetSourceVersion = capturedSourceVersion,
            TargetGlobalVersion = capturedGlobalVersion,
            IsForceRefresh = isForceRefresh
        };
        slot.ActiveBuild = inFlight;

        inFlight.Task = Task.Run(async () =>
        {
            try
            {
                Interlocked.Increment(ref _totalBuildCount);
                _sourceBuildCounts.AddOrUpdate(sourceId, 1L, (_, prev) => prev + 1L);

                var rows = await loader();
                var builtAt = _utcNow();
                var snapshot = SourceDirectoryTreeSnapshot.Build(sourceId, rows, _pathResolver, builtAt);

                lock (slot.Sync)
                {
                    var latestGlobal = Volatile.Read(ref _globalVersion);
                    if (slot.SourceVersion == capturedSourceVersion && latestGlobal == capturedGlobalVersion)
                    {
                        slot.CachedSnapshot = snapshot;
                        slot.CachedGlobalVersion = capturedGlobalVersion;
                        slot.SlidingExpiresAtUtc = builtAt + _slidingTtl;
                        slot.AbsoluteExpiresAtUtc = builtAt + _absoluteTtl;
                    }
                    if (ReferenceEquals(slot.ActiveBuild, inFlight))
                    {
                        slot.ActiveBuild = null;
                    }
                }

                return snapshot;
            }
            catch
            {
                lock (slot.Sync)
                {
                    if (ReferenceEquals(slot.ActiveBuild, inFlight))
                    {
                        slot.ActiveBuild = null;
                    }
                }
                throw;
            }
        });

        return inFlight.Task;
    }
}
