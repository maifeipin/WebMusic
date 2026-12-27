using System.Collections.Concurrent;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Services.StorageRead;

namespace WebMusic.Backend.Services;

/// <summary>
/// Lock-free tracker of active streaming connections and recently streamed MediaFile IDs across
/// all clients (TV / mobile / web). Uses reference-counted connection leases so long movies
/// streaming over a single open HTTP connection are NEVER misclassified as idle mid-playback.
/// </summary>
public class ActivePlaybackTracker
{
    private readonly ConcurrentDictionary<int, int> _activeConnections = new();
    private readonly ConcurrentDictionary<int, DateTime> _lastStreamedUtc = new();
    private readonly Func<DateTime> _utcNow;

    public ActivePlaybackTracker() : this(() => DateTime.UtcNow) { }

    internal ActivePlaybackTracker(Func<DateTime> utcNow)
    {
        _utcNow = utcNow;
    }

    /// <summary>
    /// Acquires an active-stream lease for the lifetime of an HTTP streaming response.
    /// Register the returned <see cref="IDisposable"/> via <c>Response.RegisterForDispose</c>.
    /// </summary>
    public IDisposable TrackStream(int mediaFileId)
    {
        if (mediaFileId <= 0) return NoopDisposable.Instance;
        _activeConnections.AddOrUpdate(mediaFileId, 1, (_, count) => count + 1);
        _lastStreamedUtc[mediaFileId] = _utcNow();
        return new StreamLease(this, mediaFileId);
    }

    public int GetActiveConnectionCount(int mediaFileId) =>
        _activeConnections.TryGetValue(mediaFileId, out var count) ? count : 0;

    public void MarkStreaming(int mediaFileId)
    {
        if (mediaFileId <= 0) return;
        _lastStreamedUtc[mediaFileId] = _utcNow();
    }

    public bool IsActivelyStreaming(int mediaFileId, TimeSpan? quietWindow = null)
    {
        if (GetActiveConnectionCount(mediaFileId) > 0)
        {
            return true;
        }
        if (!_lastStreamedUtc.TryGetValue(mediaFileId, out var ts)) return false;
        var window = quietWindow ?? TimeSpan.FromSeconds(90);
        if (_utcNow() - ts <= window)
        {
            return true;
        }
        // Opportunistic cleanup of stale entries (only when no active connections exist)
        if (GetActiveConnectionCount(mediaFileId) == 0)
        {
            _lastStreamedUtc.TryRemove(new KeyValuePair<int, DateTime>(mediaFileId, ts));
        }
        return false;
    }

    private void ReleaseStream(int mediaFileId)
    {
        _lastStreamedUtc[mediaFileId] = _utcNow();
        while (true)
        {
            if (!_activeConnections.TryGetValue(mediaFileId, out var current))
            {
                break;
            }
            if (current <= 1)
            {
                if (_activeConnections.TryRemove(new KeyValuePair<int, int>(mediaFileId, current)))
                {
                    break;
                }
            }
            else if (_activeConnections.TryUpdate(mediaFileId, current - 1, current))
            {
                break;
            }
        }
    }

    private sealed class StreamLease : IDisposable
    {
        private readonly ActivePlaybackTracker _owner;
        private readonly int _mediaFileId;
        private int _disposed;

        public StreamLease(ActivePlaybackTracker owner, int mediaFileId)
        {
            _owner = owner;
            _mediaFileId = mediaFileId;
        }

        public void Dispose()
        {
            if (Interlocked.Exchange(ref _disposed, 1) == 0)
            {
                _owner.ReleaseStream(_mediaFileId);
            }
        }
    }

    private sealed class NoopDisposable : IDisposable
    {
        public static readonly NoopDisposable Instance = new();
        public void Dispose() { }
    }
}

/// <summary>
/// Dedicated, bounded, low-priority, single-worker, restart-recoverable background metadata backfill
/// service for fast-registered discovery files (<c>nohash_discovery_*</c>).
///
/// Guarantees:
/// 1. Single-worker serialized execution to protect NAS I/O.
/// 2. Bounded deduplicated high/low priority queues (30s+ played files get priority; short plays
///    and crash/disconnect orphans are still guaranteed completion via startup + periodic DB sweep).
/// 3. Active playback deferral via <see cref="ActivePlaybackTracker"/> so streaming never stutters.
/// 4. In-flight download stability check (size > 0 and unchanged across short probe / mtime quiet
///    window) so partial downloads never poison official content hashes or deduplication.
/// 5. Exponential backoff on transient failures.
/// </summary>
public class DiscoveryBackfillHostedService : BackgroundService
{
    public const int MaxQueueCapacity = 4096;
    private static readonly TimeSpan StartupSweepDelay = TimeSpan.FromSeconds(15);
    private static readonly TimeSpan PeriodicSweepInterval = TimeSpan.FromMinutes(5);
    private static readonly TimeSpan ActiveStreamDeferWindow = TimeSpan.FromSeconds(90);
    private static readonly TimeSpan ActiveStreamRetryDelay = TimeSpan.FromSeconds(60);
    private static readonly TimeSpan DownloadQuietWindow = TimeSpan.FromSeconds(10);
    private static readonly TimeSpan[] FailureBackoffSteps =
    {
        TimeSpan.FromSeconds(30),
        TimeSpan.FromMinutes(2),
        TimeSpan.FromMinutes(5),
        TimeSpan.FromMinutes(15)
    };

    internal sealed class BackfillScheduleState
    {
        public bool HighPriority { get; set; }
        public int FailureCount { get; set; }
        public DateTime NotBeforeUtc { get; set; }
    }

    private readonly IServiceScopeFactory _scopeFactory;
    private readonly ActivePlaybackTracker _playbackTracker;
    private readonly ILogger<DiscoveryBackfillHostedService> _logger;
    private readonly Func<DateTime> _utcNow;

    private readonly object _queueLock = new();
    private readonly LinkedList<int> _highQueue = new();
    private readonly LinkedList<int> _lowQueue = new();
    private readonly Dictionary<int, BackfillScheduleState> _pending = new();
    private readonly SemaphoreSlim _signal = new(0, int.MaxValue);

    public DiscoveryBackfillHostedService(
        IServiceScopeFactory scopeFactory,
        ActivePlaybackTracker playbackTracker,
        ILogger<DiscoveryBackfillHostedService> logger)
        : this(scopeFactory, playbackTracker, logger, () => DateTime.UtcNow)
    {
    }

    internal DiscoveryBackfillHostedService(
        IServiceScopeFactory scopeFactory,
        ActivePlaybackTracker playbackTracker,
        ILogger<DiscoveryBackfillHostedService> logger,
        Func<DateTime> utcNow)
    {
        _scopeFactory = scopeFactory;
        _playbackTracker = playbackTracker;
        _logger = logger;
        _utcNow = utcNow;
    }

    public int QueuedCount
    {
        get
        {
            lock (_queueLock) return _pending.Count;
        }
    }

    /// <summary>
    /// Enqueues a pending discovery file for low-priority background metadata completion.
    /// Safe to call repeatedly; deduplicates by <paramref name="mediaFileId"/> and upgrades
    /// priority when <paramref name="highPriority"/> is true.
    /// </summary>
    public bool Enqueue(int mediaFileId, bool highPriority = false, TimeSpan? initialDelay = null)
    {
        if (mediaFileId <= 0) return false;
        var now = _utcNow();
        var notBefore = initialDelay.HasValue ? now + initialDelay.Value : now;
        var shouldSignal = false;

        lock (_queueLock)
        {
            if (_pending.TryGetValue(mediaFileId, out var existing))
            {
                if (highPriority && !existing.HighPriority)
                {
                    existing.HighPriority = true;
                    existing.NotBeforeUtc = notBefore;
                    _lowQueue.Remove(mediaFileId);
                    _highQueue.AddLast(mediaFileId);
                    shouldSignal = true;
                }
                else if (highPriority && notBefore < existing.NotBeforeUtc)
                {
                    existing.NotBeforeUtc = notBefore;
                    shouldSignal = true;
                }
                else
                {
                    return false;
                }
            }
            else
            {
                if (_pending.Count >= MaxQueueCapacity)
                {
                    // Bounded queue protection: drop lowest-priority tail only if highPriority arrives,
                    // otherwise rely on periodic DB sweep to pick up remaining pending rows.
                    if (!highPriority || _lowQueue.Count == 0)
                    {
                        return false;
                    }
                    var evicted = _lowQueue.Last!.Value;
                    _lowQueue.RemoveLast();
                    _pending.Remove(evicted);
                }

                _pending[mediaFileId] = new BackfillScheduleState
                {
                    HighPriority = highPriority,
                    FailureCount = 0,
                    NotBeforeUtc = notBefore
                };
                if (highPriority) _highQueue.AddLast(mediaFileId);
                else _lowQueue.AddLast(mediaFileId);
                shouldSignal = true;
            }
        }

        if (shouldSignal)
        {
            _signal.Release();
        }
        return true;
    }

    /// <summary>
    /// Scans the database for any persisted <c>nohash_discovery_*</c> records (survives restarts,
    /// short plays, network drops, and TV power-offs) and feeds them into the bounded low-priority queue.
    /// </summary>
    public async Task<int> RecoverPendingFromDatabaseAsync(CancellationToken ct)
    {
        using var scope = _scopeFactory.CreateScope();
        var db = scope.ServiceProvider.GetRequiredService<AppDbContext>();

        var pendingIds = await db.MediaFiles
            .AsNoTracking()
            .Where(m => !m.IsDeleted &&
                        m.FileStatus == "Online" &&
                        m.FileHash != null &&
                        m.FileHash.StartsWith("nohash_discovery_"))
            .OrderBy(m => m.AddedAt)
            .Select(m => m.Id)
            .Take(MaxQueueCapacity)
            .ToListAsync(ct);

        var enqueued = 0;
        foreach (var id in pendingIds)
        {
            if (Enqueue(id, highPriority: false))
            {
                enqueued++;
            }
        }
        return enqueued;
    }

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        _logger.LogInformation("DiscoveryBackfillHostedService started.");

        // Initial startup recovery after short grace delay so app boot stays crisp
        try
        {
            await Task.Delay(StartupSweepDelay, stoppingToken);
            var recovered = await RecoverPendingFromDatabaseAsync(stoppingToken);
            if (recovered > 0)
            {
                _logger.LogInformation("DiscoveryBackfill recovered {Count} pending discovery records on startup.", recovered);
            }
        }
        catch (OperationCanceledException)
        {
            return;
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "DiscoveryBackfill startup recovery failed; will retry on periodic sweep.");
        }

        var nextSweepUtc = _utcNow() + PeriodicSweepInterval;

        while (!stoppingToken.IsCancellationRequested)
        {
            try
            {
                var now = _utcNow();
                if (now >= nextSweepUtc)
                {
                    nextSweepUtc = now + PeriodicSweepInterval;
                    var swept = await RecoverPendingFromDatabaseAsync(stoppingToken);
                    if (swept > 0)
                    {
                        _logger.LogInformation("DiscoveryBackfill periodic sweep recovered {Count} pending records.", swept);
                    }
                }

                if (TryDequeueReady(out var mediaId, out var state, out var waitDelay))
                {
                    await ProcessItemWithGuardsAsync(mediaId, state!, stoppingToken);
                    // Gentle yield between items to keep NAS I/O low-priority
                    await Task.Delay(TimeSpan.FromMilliseconds(250), stoppingToken);
                }
                else
                {
                    var untilSweep = nextSweepUtc - _utcNow();
                    var sleep = waitDelay.HasValue && waitDelay.Value < untilSweep
                        ? waitDelay.Value
                        : untilSweep;
                    if (sleep < TimeSpan.FromMilliseconds(500)) sleep = TimeSpan.FromMilliseconds(500);
                    if (sleep > TimeSpan.FromSeconds(30)) sleep = TimeSpan.FromSeconds(30);
                    await _signal.WaitAsync(sleep, stoppingToken);
                }
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Unexpected error in DiscoveryBackfillHostedService loop.");
                try { await Task.Delay(TimeSpan.FromSeconds(5), stoppingToken); } catch (OperationCanceledException) { break; }
            }
        }
    }

    private bool TryDequeueReady(out int mediaFileId, out BackfillScheduleState? state, out TimeSpan? minDelay)
    {
        var now = _utcNow();
        minDelay = null;
        mediaFileId = 0;
        state = null;

        lock (_queueLock)
        {
            if (TryPopReadyFrom(_highQueue, now, out mediaFileId, out state, ref minDelay))
            {
                return true;
            }
            if (TryPopReadyFrom(_lowQueue, now, out mediaFileId, out state, ref minDelay))
            {
                return true;
            }
            return false;
        }
    }

    private bool TryPopReadyFrom(
        LinkedList<int> list,
        DateTime now,
        out int mediaFileId,
        out BackfillScheduleState? state,
        ref TimeSpan? minDelay)
    {
        var node = list.First;
        while (node != null)
        {
            var id = node.Value;
            if (_pending.TryGetValue(id, out var st))
            {
                if (st.NotBeforeUtc <= now)
                {
                    list.Remove(node);
                    _pending.Remove(id);
                    mediaFileId = id;
                    state = st;
                    return true;
                }
                var remaining = st.NotBeforeUtc - now;
                if (!minDelay.HasValue || remaining < minDelay.Value)
                {
                    minDelay = remaining;
                }
            }
            else
            {
                var toRemove = node;
                node = node.Next;
                list.Remove(toRemove);
                continue;
            }
            node = node.Next;
        }

        mediaFileId = 0;
        state = null;
        return false;
    }

    private void RequeueWithDelay(int mediaFileId, BackfillScheduleState state, TimeSpan delay, bool incrementFailure)
    {
        if (incrementFailure)
        {
            state.FailureCount++;
            if (state.FailureCount > FailureBackoffSteps.Length + 2)
            {
                // Stop tight retrying; periodic DB sweep will pick it up again later once NAS/file recovers.
                return;
            }
        }
        state.HighPriority = false;
        state.NotBeforeUtc = _utcNow() + delay;

        lock (_queueLock)
        {
            if (_pending.ContainsKey(mediaFileId) || _pending.Count >= MaxQueueCapacity) return;
            _pending[mediaFileId] = state;
            _lowQueue.AddLast(mediaFileId);
        }
    }

    internal async Task<DiscoveryBackfillOutcome> ProcessItemWithGuardsAsync(
        int mediaFileId,
        BackfillScheduleState? state,
        CancellationToken ct)
    {
        state ??= new BackfillScheduleState();

        // Guard 1: Defer if ANY device is currently streaming this exact file.
        if (_playbackTracker.IsActivelyStreaming(mediaFileId, ActiveStreamDeferWindow))
        {
            _logger.LogDebug("DiscoveryBackfill deferring mediaFileId={Id}: actively streaming.", mediaFileId);
            RequeueWithDelay(mediaFileId, state, ActiveStreamRetryDelay, incrementFailure: false);
            return DiscoveryBackfillOutcome.DeferredStreaming;
        }

        try
        {
            using var scope = _scopeFactory.CreateScope();
            var scanner = scope.ServiceProvider.GetRequiredService<ScannerService>();
            var outcome = await scanner.CompletePendingDiscoveryBackfillAsync(
                mediaFileId,
                downloadQuietWindow: DownloadQuietWindow,
                cancellationToken: ct);

            if (outcome == DiscoveryBackfillOutcome.DeferredUnstableFile)
            {
                var delay = FailureBackoffSteps[Math.Min(state.FailureCount, FailureBackoffSteps.Length - 1)];
                _logger.LogInformation("DiscoveryBackfill deferred mediaFileId={Id}: file still downloading/changing; retry in {Delay}.", mediaFileId, delay);
                RequeueWithDelay(mediaFileId, state, delay, incrementFailure: true);
            }
            else if (outcome == DiscoveryBackfillOutcome.TransientFailure)
            {
                var delay = FailureBackoffSteps[Math.Min(state.FailureCount, FailureBackoffSteps.Length - 1)];
                RequeueWithDelay(mediaFileId, state, delay, incrementFailure: true);
            }

            return outcome;
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        {
            var delay = FailureBackoffSteps[Math.Min(state.FailureCount, FailureBackoffSteps.Length - 1)];
            _logger.LogWarning(ex, "DiscoveryBackfill failed for mediaFileId={Id}; backing off {Delay}.", mediaFileId, delay);
            RequeueWithDelay(mediaFileId, state, delay, incrementFailure: true);
            return DiscoveryBackfillOutcome.TransientFailure;
        }
    }
}

public enum DiscoveryBackfillOutcome
{
    Completed,
    AlreadyCompletedOrMissing,
    DeferredStreaming,
    DeferredUnstableFile,
    TransientFailure
}
