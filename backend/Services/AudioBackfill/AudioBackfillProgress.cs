using System.Collections.Concurrent;
using System.Diagnostics;

namespace WebMusic.Backend.Services;

/// <summary>Mutable tallies for one backfill run. Mutated only by the run itself.</summary>
public sealed class AudioBackfillCounters
{
    public int Selected { get; set; }
    public int Processed { get; set; }
    public int Ok { get; set; }
    public int NoAudio { get; set; }
    public int Permanent { get; set; }
    public int Missing { get; set; }
    public int Transient { get; set; }
    public int Dead { get; set; }
    public int SkippedDead { get; set; }
    public int Filtered { get; set; }
    public int Stamped { get; set; }
    public int Reconnects { get; set; }
}

/// <summary>Immutable snapshot handed to the API and the UI. Safe to serialize.</summary>
public sealed class AudioBackfillProgress
{
    public int SourceId { get; init; }
    public string State { get; init; } = "idle";
    public bool Active { get; init; }
    public int MaxFiles { get; init; }
    public string? MediaType { get; init; }
    public bool DryRun { get; init; }
    public string? ActiveBackend { get; init; }
    public string? FallbackReason { get; init; }
    public DateTime? StartedAt { get; init; }
    public DateTime UpdatedAt { get; init; }
    public DateTime? FinishedAt { get; init; }
    public double ElapsedSec { get; init; }
    public double RatePerSec { get; init; }
    public long PendingTotal { get; init; }
    public long Remaining { get; init; }
    public double? EtaSec { get; init; }
    public AudioBackfillCounters Counters { get; init; } = new();
    public int ConsecutiveTransient { get; init; }
    public int DeadLettered { get; init; }
    public int MaxAttempts { get; init; }
    public string? LastError { get; init; }
    public string? StopReason { get; init; }
    public int? ExitCode { get; init; }
}

/// <summary>
/// Live state of one source's backfill run. Also the single-instance guard: <see cref="TryBegin"/>
/// refuses while a run is queued/running/stopping, so a second POST cannot stack a second worker on
/// the same NAS share.
/// </summary>
public sealed class AudioBackfillRun
{
    private static readonly HashSet<string> ActiveStates = new(StringComparer.Ordinal)
    {
        "queued", "running", "stopping"
    };

    private readonly object _gate = new();
    private readonly Stopwatch _watch = new();
    private CancellationTokenSource _cts = new();

    private AudioBackfillOptions? _options;
    private string _state = "idle";
    private DateTime? _startedAt;
    private DateTime? _finishedAt;
    private DateTime _updatedAt = DateTime.UtcNow;
    private long _pendingTotal;
    private int _consecutiveTransient;
    private int _deadLettered;
    private string? _lastError;
    private string? _stopReason;
    private string? _activeBackend;
    private string? _fallbackReason;
    private int? _exitCode;
    private bool _finalized;

    public AudioBackfillRun(int sourceId)
    {
        SourceId = sourceId;
    }

    public int SourceId { get; }

    public CancellationToken Token
    {
        get { lock (_gate) return _cts.Token; }
    }

    public bool IsActive
    {
        get { lock (_gate) return ActiveStates.Contains(_state); }
    }

    /// <summary>
    /// Claims this source for a new run. Returns false when a run is already queued or running, so
    /// the caller can answer 409 instead of starting a second worker.
    /// </summary>
    public bool TryBegin(AudioBackfillOptions options)
    {
        lock (_gate)
        {
            if (ActiveStates.Contains(_state)) return false;

            // A previous run may have been cancelled, which leaves its token permanently cancelled.
            // A fresh source is required or every later run on this source would stop immediately.
            try { _cts.Dispose(); } catch (ObjectDisposedException) { }
            _cts = new CancellationTokenSource();

            _options = options;
            _state = "queued";
            _finalized = false;
            _startedAt = null;
            _finishedAt = null;
            _stopReason = null;
            _exitCode = null;
            _lastError = null;
            _activeBackend = null;
            _fallbackReason = null;
            _pendingTotal = 0;
            _consecutiveTransient = 0;
            _deadLettered = 0;
            _updatedAt = DateTime.UtcNow;
            _watch.Reset();
            Counters = new AudioBackfillCounters();
            return true;
        }
    }

    public AudioBackfillCounters Counters { get; private set; } = new();

    public void MarkRunning(long pendingTotal, int deadLettered)
    {
        lock (_gate)
        {
            _state = "running";
            _startedAt = DateTime.UtcNow;
            _pendingTotal = pendingTotal;
            _deadLettered = deadLettered;
            _updatedAt = DateTime.UtcNow;
            _watch.Restart();
        }
    }

    /// <summary>Records the active storage read backend and any fallback reason (never credentials).</summary>
    public void SetBackend(string? activeBackend, string? fallbackReason)
    {
        lock (_gate)
        {
            _activeBackend = activeBackend;
            _fallbackReason = fallbackReason;
            _updatedAt = DateTime.UtcNow;
        }
    }

    /// <summary>Publishes the live tallies. Called every few files, never on the hot path per byte.</summary>
    public void Touch(int consecutiveTransient, int deadLettered, string? lastError)
    {
        lock (_gate)
        {
            _consecutiveTransient = consecutiveTransient;
            _deadLettered = deadLettered;
            if (lastError != null) _lastError = lastError;
            _updatedAt = DateTime.UtcNow;
        }
    }

    public void MarkStopping()
    {
        lock (_gate)
        {
            if (ActiveStates.Contains(_state)) _state = "stopping";
            _updatedAt = DateTime.UtcNow;
        }
    }

    public void Finish(string state, string reason, int exitCode)
    {
        lock (_gate)
        {
            // Finalising twice would let a late exception handler overwrite a clean "finished" with
            // "failed". The first finalisation wins.
            if (_finalized) return;
            _finalized = true;

            _state = state;
            _stopReason = reason;
            _exitCode = exitCode;
            _finishedAt = DateTime.UtcNow;
            _updatedAt = DateTime.UtcNow;
            _watch.Stop();
        }
    }

    /// <summary>Requests a graceful stop. The loop observes the token, flushes and exits resumably.</summary>
    public void RequestStop()
    {
        MarkStopping();
        CancellationTokenSource cts;
        lock (_gate) cts = _cts;
        try { cts.Cancel(); }
        catch (ObjectDisposedException) { /* already torn down */ }
    }

    public AudioBackfillProgress Snapshot()
    {
        lock (_gate)
        {
            var elapsed = _watch.Elapsed.TotalSeconds;
            var rate = elapsed > 0 ? Counters.Processed / elapsed : 0;
            var accounted = Counters.Processed + Counters.SkippedDead + Counters.Filtered;
            var remaining = Math.Max(0, _pendingTotal - accounted);

            return new AudioBackfillProgress
            {
                SourceId = SourceId,
                State = _state,
                Active = ActiveStates.Contains(_state),
                MaxFiles = _options?.MaxFiles ?? 0,
                MediaType = _options?.MediaType,
                DryRun = _options?.DryRun ?? false,
                ActiveBackend = _activeBackend,
                FallbackReason = _fallbackReason,
                StartedAt = _startedAt,
                UpdatedAt = _updatedAt,
                FinishedAt = _finishedAt,
                ElapsedSec = Math.Round(elapsed, 1),
                RatePerSec = Math.Round(rate, 3),
                PendingTotal = _pendingTotal,
                Remaining = remaining,
                EtaSec = rate > 0 ? Math.Round(remaining / rate, 0) : null,
                Counters = new AudioBackfillCounters
                {
                    Selected = Counters.Selected,
                    Processed = Counters.Processed,
                    Ok = Counters.Ok,
                    NoAudio = Counters.NoAudio,
                    Permanent = Counters.Permanent,
                    Missing = Counters.Missing,
                    Transient = Counters.Transient,
                    Dead = Counters.Dead,
                    SkippedDead = Counters.SkippedDead,
                    Filtered = Counters.Filtered,
                    Stamped = Counters.Stamped,
                    Reconnects = Counters.Reconnects
                },
                ConsecutiveTransient = _consecutiveTransient,
                DeadLettered = _deadLettered,
                MaxAttempts = _options?.MaxAttempts ?? 0,
                LastError = _lastError,
                StopReason = _stopReason,
                ExitCode = _exitCode
            };
        }
    }
}

/// <summary>
/// Registry of per-source backfill runs. Singleton: the HTTP layer reads progress from it and the
/// hosted service claims runs through it.
/// </summary>
public sealed class AudioBackfillStateService
{
    private readonly ConcurrentDictionary<int, AudioBackfillRun> _runs = new();

    public AudioBackfillRun Get(int sourceId) =>
        _runs.GetOrAdd(sourceId, id => new AudioBackfillRun(id));

    public AudioBackfillProgress? Snapshot(int sourceId) =>
        _runs.TryGetValue(sourceId, out var run) ? run.Snapshot() : null;

    public IReadOnlyList<AudioBackfillProgress> Snapshot() =>
        _runs.Values.Select(r => r.Snapshot()).OrderBy(p => p.SourceId).ToList();
}
