using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Logging.Abstractions;
using SMBLibrary;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services.StorageRead;

namespace WebMusic.Backend.Services;

/// <summary>
/// Diagnostic trace emitted per processed file (used for read-only dry-run verification).
/// </summary>
public sealed record AudioBackfillFileTrace(
    long MediaId,
    string FilePath,
    string BackendUsed,
    bool FellBackToSmb,
    string? FallbackReason,
    string? ResolvedPath,
    bool UsedEndpointPath,
    string Outcome,
    string Reason,
    string? Codec,
    int? SampleRateHz,
    int? BitDepth,
    int? Channels,
    int? BitrateKbps);

/// <summary>
/// Resumable audio-metadata backfill for one scan source.
///
/// This is the validated standalone worker, folded into the backend so the HTTP endpoint, the
/// progress API and the UI all drive the same loop.
///
/// Invariants this loop is built around:
///   1. IDEMPOTENT RESTART - the only selection predicate is AudioMetadataCheckedAt IS NULL, and a
///      row is stamped ONLY when the outcome is definitive. Killing the run at any point and
///      restarting it re-does at most the rows that were in flight.
///   2. FAILURES ARE NOT STAMPED - the previous implementation stamped unconditionally, so a
///      transient SMB timeout permanently hid a file. Here a transient failure leaves the row
///      pending and only increments an attempt counter in a side journal.
///   3. BOUNDED RETRIES - a file that keeps failing is parked in a dead-letter set after
///      MaxAttempts, so a permanently unreadable file cannot be retried forever.
///   4. CIRCUIT BREAKER - if the NAS is degraded (40-70% STATUS_IO_TIMEOUT was measured on a sick
///      NAS) the run aborts instead of grinding through 137k files and churning the NAS.
///   5. ONE READ SESSION PER RUN - the shared read-routing layer chooses local mount (when opted in
///      via mode=auto with a verified mapping) or reuses a single SMB session, falling back from
///      local to SMB on mount/read errors without duplicating parse logic.
///   6. A FAILED SAVE ABORTS THE RUN - SaveChanges is transactional, so a failure means nothing was
///      persisted. The loop keeps the tracked changes and returns non-zero. It must never report
///      completion after losing writes. The change tracker is cleared only at page boundaries:
///      clearing it during an in-page save would detach the page's unprocessed entities and their
///      later stamps would be silently dropped by SaveChanges.
/// </summary>
public sealed class AudioBackfillService
{
    private enum Outcome { Ok, NoAudio, Permanent, Missing, Transient }

    /// <summary>Exit codes, surfaced through the progress API as ExitCode.</summary>
    public const int ExitFinished = 0;
    public const int ExitFatal = 1;
    public const int ExitConnectFailed = 2;
    public const int ExitCircuitBreaker = 4;
    public const int ExitStopped = 5;

    // Statuses that mean "the file is gone from the NAS". These are definitive: the tree is
    // connected and the session is fine, the name simply does not exist.
    private static readonly HashSet<string> MissingStatuses = new(StringComparer.Ordinal)
    {
        "STATUS_OBJECT_NAME_NOT_FOUND",
        "STATUS_OBJECT_PATH_NOT_FOUND",
        "STATUS_NO_SUCH_FILE"
    };

    private readonly AudioBackfillOptions _opt;
    private readonly AudioBackfillRun _run;
    private readonly ILogger<AudioBackfillService> _logger;
    private readonly AppDbContext _db;
    private readonly ISmbService _smb;
    private readonly ScanSource _source;
    private readonly AudioBackfillAttemptStore _state;
    private readonly CancellationToken _ct;
    private readonly IStorageReadRouter _readRouter;
    private readonly bool _allowLocalRouting;
    private readonly Action<AudioBackfillFileTrace>? _onFileProcessed;

    private IStorageReadSession? _session;
    private int _sinceReconnect;
    private int _sinceSave;
    private bool _fallbackConnectFailed;

    private readonly Queue<bool> _window = new();
    private int _consecutiveTransient;
    private DateTime _lastProgressLog = DateTime.UtcNow;
    private string? _lastError;
    private bool _saveFailed;
    private string _saveError = "";

    private AudioBackfillCounters Counters => _run.Counters;

    public string? ActiveBackend => _session?.ActiveBackend;
    public string? FallbackReason => _session?.FallbackReason;

    public AudioBackfillService(
        AudioBackfillOptions options,
        AudioBackfillRun run,
        ILogger<AudioBackfillService> logger,
        AppDbContext db,
        ISmbService smb,
        ScanSource source,
        AudioBackfillAttemptStore state,
        CancellationToken ct,
        IStorageReadRouter? readRouter = null,
        bool allowLocalRouting = false,
        Action<AudioBackfillFileTrace>? onFileProcessed = null)
    {
        _opt = options;
        _run = run;
        _logger = logger;
        _db = db;
        _smb = smb;
        _source = source;
        _state = state;
        _ct = ct;
        _readRouter = readRouter ?? CreateDefaultSmbRouter();
        _allowLocalRouting = allowLocalRouting;
        _onFileProcessed = onFileProcessed;
    }

    private static IStorageReadRouter CreateDefaultSmbRouter()
    {
        var opts = new StorageReadOptions { Mode = StorageReadMode.Smb };
        return new StorageReadRouter(
            opts,
            new SystemMountProbe(opts),
            NullLogger<StorageReadRouter>.Instance);
    }

    public async Task<int> RunAsync()
    {
        try
        {
            return await RunCoreAsync();
        }
        finally
        {
            // The read session (and any SMB connection it owns) is scoped to this run.
            _session?.Dispose();
        }
    }

    private async Task<int> RunCoreAsync()
    {
        var pendingTotal = await CountPendingAsync();
        _run.MarkRunning(pendingTotal, _state.DeadCount);

        _logger.LogInformation(
            "Audio backfill start source={SourceId} ({Name}) host={Host} path={Path} batch={Batch} " +
            "maxFiles={MaxFiles} commitEvery={CommitEvery} maxAttempts={MaxAttempts} " +
            "failThreshold={FailThreshold}% window={Window} consecutiveFail={ConsecutiveFail} " +
            "reconnectEvery={ReconnectEvery} retryInRun={RetryInRun} stampMissing={StampMissing} " +
            "mediaType={MediaType} dryRun={DryRun} journal={Journal}",
            _opt.SourceId, _source.Name, _source.StorageCredential?.Host, _source.Path, _opt.Batch,
            _opt.MaxFiles, _opt.CommitEvery, _opt.MaxAttempts, _opt.FailThresholdPct, _opt.WindowSize,
            _opt.ConsecutiveFail, _opt.ReconnectEvery, _opt.RetryInRun, _opt.StampMissing,
            _opt.MediaType ?? "-", _opt.DryRun, _opt.AttemptJournalPath);

        _logger.LogInformation(
            "Audio backfill pending rows (AudioMetadataCheckedAt IS NULL) = {Pending}; dead-lettered in journal = {Dead}",
            pendingTotal, _state.DeadCount);

        if (_opt.MediaType != null)
        {
            _logger.LogWarning(
                "mediaType filter is applied in memory, not in SQL: MediaFile.MediaType falls back to an " +
                "extension-based guess when its column is empty, so an SQL filter would silently skip those " +
                "rows. The pending count above therefore overestimates for this run.");
        }

        _session = _readRouter.OpenReadSession(_source, _smb, _ct, _allowLocalRouting);
        _run.SetBackend(_session.ActiveBackend, _session.FallbackReason);
        if (!EnsureSessionReady("initial", isSessionFailure: false))
        {
            _run.Finish("failed", "SMB connect failed", ExitConnectFailed);
            return ExitConnectFailed;
        }

        var lastId = 0L;
        var stopReason = "completed";

        while (!_ct.IsCancellationRequested)
        {
            if (_opt.MaxFiles > 0 && Counters.Processed >= _opt.MaxFiles)
            {
                stopReason = $"maxFiles {_opt.MaxFiles} reached";
                break;
            }

            var page = await FetchPageAsync(lastId);
            if (page.Count == 0)
            {
                stopReason = "no more pending rows";
                break;
            }

            Counters.Selected += page.Count;

            foreach (var media in page)
            {
                if (_ct.IsCancellationRequested) { stopReason = "stop requested"; break; }
                if (_opt.MaxFiles > 0 && Counters.Processed >= _opt.MaxFiles) break;

                lastId = media.Id;

                if (_state.IsDead(media.Id))
                {
                    Counters.SkippedDead++;
                    continue;
                }

                if (_opt.MediaType != null &&
                    !string.Equals(media.MediaType, _opt.MediaType, StringComparison.OrdinalIgnoreCase))
                {
                    Counters.Filtered++;
                    continue;
                }

                if (_session.ActiveBackend == StorageReadBackend.Smb &&
                    (_session.IsSmbSessionSuspect || _sinceReconnect >= _opt.ReconnectEvery))
                {
                    var isSessionFailure = _session.IsSmbSessionSuspect;
                    var why = isSessionFailure ? "session suspect" : "periodic";
                    if (!EnsureSessionReady(why, isSessionFailure))
                    {
                        if (!await FlushAsync()) return Abort("save failed", ExitFatal);
                        _run.Finish("failed", "SMB connect failed", ExitConnectFailed);
                        LogSummary("aborted: SMB connect failed");
                        return ExitConnectFailed;
                    }
                }

                var outcome = ProcessWithRetry(media, out var reason);
                if (_fallbackConnectFailed)
                {
                    if (!await FlushAsync()) return Abort("save failed", ExitFatal);
                    _run.Finish("failed", "SMB connect failed", ExitConnectFailed);
                    LogSummary("aborted: SMB connect failed");
                    return ExitConnectFailed;
                }

                ApplyOutcome(media, outcome, reason);

                Counters.Processed++;
                _sinceReconnect++;

                if (BreakerTripped(out var breakerReason))
                {
                    if (!await FlushAsync()) return Abort("save failed", ExitFatal);
                    return Abort($"circuit breaker: {breakerReason}", ExitCircuitBreaker);
                }

                if (++_sinceSave >= _opt.CommitEvery)
                {
                    if (!await FlushAsync()) return Abort("save failed", ExitFatal);
                }

                MaybeLogProgress();
            }

            if (!await FlushAsync()) return Abort("save failed", ExitFatal);
            ClearTrackerAfterPage();

            if (_ct.IsCancellationRequested) break;
        }

        var saved = await FlushAsync();
        var cancelled = _ct.IsCancellationRequested;

        if (!saved)
        {
            _logger.LogError("Audio backfill final flush failed - the run did NOT complete");
            LogSummary("aborted: save failed");
            _run.Finish("aborted", "final flush failed", ExitFatal);
            return ExitFatal;
        }

        ClearTrackerAfterPage();

        LogSummary(cancelled ? "stopped" : stopReason);
        _run.Finish(cancelled ? "stopped" : "finished", cancelled ? "stop requested" : stopReason,
                    cancelled ? ExitStopped : ExitFinished);

        return cancelled ? ExitStopped : ExitFinished;
    }

    // ---------------- selection ----------------

    private Task<List<MediaFile>> FetchPageAsync(long afterId) =>
        _db.MediaFiles
            .Include(m => m.StorageEndpoint)
            .Where(m => m.ScanSourceId == _opt.SourceId
                        && !m.IsDeleted
                        && m.AudioMetadataCheckedAt == null
                        && m.Id > afterId)
            .OrderBy(m => m.Id)
            .Take(_opt.Batch)
            .ToListAsync(_ct);

    private Task<int> CountPendingAsync() =>
        _db.MediaFiles.CountAsync(m =>
            m.ScanSourceId == _opt.SourceId && !m.IsDeleted && m.AudioMetadataCheckedAt == null, _ct);

    // ---------------- per file ----------------

    private Outcome ProcessWithRetry(MediaFile media, out string reason)
    {
        var outcome = ProcessOne(media, out reason);
        if (_fallbackConnectFailed || outcome != Outcome.Transient || !_opt.RetryInRun) return outcome;

        _logger.LogDebug("id={Id} retrying once in-run after: {Reason}", media.Id, reason);
        var isSessionFailure = _session != null && _session.IsSmbSessionSuspect;
        if (!EnsureSessionReady("retry-in-run", isSessionFailure)) return outcome;

        var second = ProcessOne(media, out var reason2);
        if (second != Outcome.Transient) reason = reason2;
        return second;
    }

    private Outcome ProcessOne(MediaFile media, out string reason)
    {
        if (_session == null)
        {
            reason = "no storage read session";
            return Outcome.Transient;
        }

        var fellBackToSmb = false;
        string? fallbackReason = null;

        // If the session is currently on "local", try local first; on open or mid-read failure,
        // dispose the local stream, switch the session to SMB, re-open the same file from offset 0,
        // and re-parse through the shared probe pipeline.
        if (_session.ActiveBackend == StorageReadBackend.Local)
        {
            var localResult = TryProcessOnCurrentBackend(
                media,
                out var localOutcome,
                out var localReason,
                out var localAudio,
                out var localResolvedPath,
                out var localUsedEndpoint,
                out var localFailureReason,
                out var invalidateMount);

            if (localResult)
            {
                EmitTrace(media, StorageReadBackend.Local, false, null, localResolvedPath, localUsedEndpoint,
                    localOutcome, localReason, localAudio);
                reason = localReason;
                return localOutcome;
            }

            fellBackToSmb = true;
            fallbackReason = localFailureReason ?? "local read failed";

            if (!_session.FallbackToSmb(fallbackReason, invalidateMount))
            {
                _fallbackConnectFailed = true;
                _run.SetBackend(_session.ActiveBackend, _session.FallbackReason);
                SyncReconnects();
                reason = $"local fallback SMB connect failed ({fallbackReason})";
                EmitTrace(media, StorageReadBackend.Smb, true, fallbackReason, localResolvedPath, localUsedEndpoint,
                    Outcome.Transient, reason, null);
                return Outcome.Transient;
            }

            _run.SetBackend(_session.ActiveBackend, _session.FallbackReason);
            SyncReconnects();
            _sinceReconnect = 0;
        }

        TryProcessOnCurrentBackend(
            media,
            out var smbOutcome,
            out var smbReason,
            out var smbAudio,
            out var smbResolvedPath,
            out var smbUsedEndpoint,
            out _,
            out _);

        EmitTrace(media, _session.ActiveBackend, fellBackToSmb, fallbackReason ?? _session.FallbackReason,
            smbResolvedPath, smbUsedEndpoint, smbOutcome, smbReason, smbAudio);
        reason = smbReason;
        return smbOutcome;
    }

    /// <summary>
    /// Attempts to open and probe <paramref name="media"/> on the session's active backend.
    /// Returns false ONLY when the active backend is "local" and a local open/read failure occurred
    /// so the caller should dispose the local stream, fall back to SMB, and re-open from offset 0.
    /// </summary>
    private bool TryProcessOnCurrentBackend(
        MediaFile media,
        out Outcome outcome,
        out string reason,
        out AudioStreamProbe? parsedAudio,
        out string? resolvedPath,
        out bool usedEndpointPath,
        out string? localFailureReason,
        out bool invalidateMount)
    {
        outcome = Outcome.Transient;
        reason = string.Empty;
        parsedAudio = null;
        resolvedPath = null;
        usedEndpointPath = false;
        localFailureReason = null;
        invalidateMount = false;

        var isLocal = _session!.ActiveBackend == StorageReadBackend.Local;
        Stream? rawStream = null;
        ErrorTrackingReadStream? trackingStream = null;

        try
        {
            var opened = _session.OpenRead(media);
            rawStream = opened.Stream;
            resolvedPath = opened.ResolvedPath;
            usedEndpointPath = opened.UsedEndpointPath;

            Stream probeStream = rawStream;
            if (isLocal)
            {
                trackingStream = new ErrorTrackingReadStream(rawStream);
                probeStream = trackingStream;
            }

            var audio = ProbeAudioStream(probeStream, media.FilePath);
            parsedAudio = audio;

            if (audio != null)
            {
                if (!_opt.DryRun)
                {
                    media.AudioCodec = audio.Codec;
                    if (audio.BitrateKbps.HasValue) media.BitrateKbps = audio.BitrateKbps;
                    if (audio.SampleRateHz.HasValue) media.SampleRateHz = audio.SampleRateHz;
                    if (audio.BitDepth.HasValue) media.BitDepth = audio.BitDepth;
                    if (audio.Channels.HasValue) media.Channels = audio.Channels;
                }
                Stamp(media);
                reason = audio.Codec ?? "audio";
                _logger.LogDebug(
                    "id={Id} OK backend={Backend} codec={Codec} br={Bitrate} sr={SampleRate} bd={BitDepth} ch={Channels}",
                    media.Id, opened.Backend, audio.Codec, audio.BitrateKbps, audio.SampleRateHz, audio.BitDepth, audio.Channels);
                outcome = Outcome.Ok;
                return true;
            }

            // Parsed cleanly, the container simply exposes no audio stream. That is a definitive
            // answer, so stamp it - otherwise such files would be retried on every run forever.
            Stamp(media);
            reason = "no-audio-stream";
            _logger.LogDebug("id={Id} NO_AUDIO backend={Backend}", media.Id, opened.Backend);
            outcome = Outcome.NoAudio;
            return true;
        }
        catch (LocalMountReadException ex) when (isLocal)
        {
            localFailureReason = ex.Message;
            invalidateMount = ex.InvalidateMount;
            return false;
        }
        catch (SmbStatusException ex)
        {
            reason = ex.Status.ToString();
            outcome = ClassifyStatus(ex.Status);
            return true;
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            if (isLocal)
            {
                // If the underlying local stream threw an IO/access error mid-read (even if TagLib
                // caught and wrapped it in CorruptFileException), trigger a clean SMB fallback
                // from offset 0 and invalidate the mount cache.
                if (trackingStream?.LastReadException != null)
                {
                    var ioEx = trackingStream.LastReadException;
                    localFailureReason = $"local mid-read {ioEx.GetType().Name}: {ioEx.Message}";
                    invalidateMount = true;
                    return false;
                }

                if (ex is IOException || ex is UnauthorizedAccessException)
                {
                    localFailureReason = $"local read {ex.GetType().Name}: {ex.Message}";
                    invalidateMount = true;
                    return false;
                }
            }

            // TagLib catches whatever the underlying stream throws and rethrows its own exception
            // type, so a transient SMB timeout can arrive here disguised as CorruptFileException.
            // The stream's own record of an SMB error is authoritative and wins over the wrapper.
            if (rawStream is SmbSessionStream smbStream && smbStream.LastError is NTStatus st)
            {
                reason = st.ToString();
                outcome = ClassifyStatus(st);
                return true;
            }

            if (ex is TagLib.CorruptFileException || ex is TagLib.UnsupportedFormatException)
            {
                // The bytes were read fine and TagLib rejected them: permanent, stop retrying.
                Stamp(media);
                reason = ex.GetType().Name;
                _logger.LogWarning("id={Id} permanent: {Type}: {Message}", media.Id, ex.GetType().Name, ex.Message);
                outcome = Outcome.Permanent;
                return true;
            }

            reason = $"{ex.GetType().Name}: {ex.Message}";
            _logger.LogDebug("id={Id} transient: {Reason}", media.Id, reason);
            outcome = Outcome.Transient;
            return true;
        }
        finally
        {
            // Dispose wrapper (if any) and always close the underlying stream before any SMB fallback.
            trackingStream?.Dispose();
            rawStream?.Dispose();
        }
    }

    /// <summary>
    /// Shared probe pipeline used identically by both local FileStream and SMB SmbSessionStream:
    /// fast header-only WAV/FLAC probe first, falling back to buffered TagLib parsing.
    /// </summary>
    private static AudioStreamProbe? ProbeAudioStream(Stream stream, string filePath)
    {
        if (stream.CanSeek) stream.Seek(0, SeekOrigin.Begin);

        if (AudioHeaderFastProbe.TryRead(stream, filePath, out var audio))
        {
            return audio;
        }

        if (stream.CanSeek) stream.Seek(0, SeekOrigin.Begin);
        // Buffer TagLib's many tiny 4B/18B reads into 64 KB chunks (critical on SMB, cheap locally).
        using var buffered = new BufferedStream(stream, 65536);
        var abstraction = new StreamFileAbstraction(filePath, buffered);
        using var tfile = TagLib.File.Create(abstraction);
        return tfile.Properties != null ? AudioStreamProbe.Read(tfile.Properties) : null;
    }

    private void EmitTrace(
        MediaFile media,
        string backendUsed,
        bool fellBackToSmb,
        string? fallbackReason,
        string? resolvedPath,
        bool usedEndpointPath,
        Outcome outcome,
        string reason,
        AudioStreamProbe? audio)
    {
        _onFileProcessed?.Invoke(new AudioBackfillFileTrace(
            media.Id,
            media.FilePath,
            backendUsed,
            fellBackToSmb,
            fallbackReason,
            resolvedPath,
            usedEndpointPath,
            outcome.ToString(),
            reason,
            audio?.Codec,
            audio?.SampleRateHz,
            audio?.BitDepth,
            audio?.Channels,
            audio?.BitrateKbps));
    }

    private Outcome ClassifyStatus(NTStatus status)
    {
        if (SmbSessionErrorClassifier.IsSessionSuspect(status))
        {
            _session?.MarkSmbSessionSuspect();
            return Outcome.Transient;
        }

        return MissingStatuses.Contains(status.ToString()) ? Outcome.Missing : Outcome.Transient;
    }

    private void Stamp(MediaFile media)
    {
        if (_opt.DryRun) return;
        media.AudioMetadataCheckedAt = DateTime.UtcNow;
        Counters.Stamped++;
    }

    private void ApplyOutcome(MediaFile media, Outcome outcome, string reason)
    {
        switch (outcome)
        {
            case Outcome.Ok:
                Counters.Ok++;
                if (!_opt.DryRun) _state.Clear(media.Id, "ok");
                RecordHealth(false);
                break;

            case Outcome.NoAudio:
                Counters.NoAudio++;
                if (!_opt.DryRun) _state.Clear(media.Id, "no-audio");
                RecordHealth(false);
                break;

            case Outcome.Permanent:
                Counters.Permanent++;
                if (!_opt.DryRun) _state.Clear(media.Id, "permanent:" + reason);
                RecordHealth(false);
                break;

            case Outcome.Missing:
                Counters.Missing++;
                if (_opt.StampMissing)
                {
                    Stamp(media);
                    if (!_opt.DryRun) _state.Clear(media.Id, "missing");
                }
                else
                {
                    BumpAttempts(media, "missing:" + reason);
                }
                RecordHealth(false);
                break;

            case Outcome.Transient:
                Counters.Transient++;
                _lastError = $"id={media.Id} {reason}";
                _logger.LogWarning("id={Id} transient: {Reason}", media.Id, reason);
                BumpAttempts(media, reason);
                RecordHealth(true);
                break;
        }
    }

    private void BumpAttempts(MediaFile media, string reason)
    {
        if (_opt.DryRun) return;
        var attempts = _state.Attempts(media.Id) + 1;
        var dead = attempts >= _opt.MaxAttempts;
        _state.Record(media.Id, attempts, dead, reason);
        if (dead)
        {
            Counters.Dead++;
            _logger.LogWarning(
                "id={Id} parked in dead-letter set after {Attempts} attempts ({Reason}); " +
                "it stays unstamped and pending, and can be revived by clearing its journal record",
                media.Id, attempts, reason);
        }
    }

    // ---------------- circuit breaker ----------------

    private void RecordHealth(bool transientFailure)
    {
        _window.Enqueue(transientFailure);
        while (_window.Count > _opt.WindowSize) _window.Dequeue();

        if (transientFailure) _consecutiveTransient++;
        else _consecutiveTransient = 0;
    }

    private bool BreakerTripped(out string reason)
    {
        if (_consecutiveTransient >= _opt.ConsecutiveFail)
        {
            reason = $"{_consecutiveTransient} transient failures in a row (limit {_opt.ConsecutiveFail})";
            return true;
        }

        if (_window.Count >= _opt.WindowSize)
        {
            var fails = _window.Count(x => x);
            var pct = fails * 100.0 / _window.Count;
            if (pct > _opt.FailThresholdPct)
            {
                reason = $"rolling failure rate {pct:F1}% over last {_window.Count} files " +
                         $"exceeds {_opt.FailThresholdPct}%";
                return true;
            }
        }

        reason = "";
        return false;
    }

    // ---------------- read session ----------------

    private bool EnsureSessionReady(string why, bool isSessionFailure)
    {
        if (_session == null) return false;
        var ok = _session.EnsureReady(why, isSessionFailure);
        SyncReconnects();
        if (ok) _sinceReconnect = 0;
        return ok;
    }

    private void SyncReconnects()
    {
        if (_session != null)
        {
            Counters.Reconnects = _session.ReconnectCount;
        }
    }

    // ---------------- persistence ----------------

    /// <summary>
    /// Persists tracked changes. Deliberately does NOT clear the change tracker.
    ///
    /// This is also called in the middle of a page (every CommitEvery files). Clearing there would
    /// detach the entities of the current page that have not been processed yet; a later stamp on a
    /// detached entity is silently ignored by SaveChanges, so those rows would never be written
    /// while the run still reported success. The tracker is cleared only at page boundaries, by
    /// ClearTrackerAfterPage().
    /// </summary>
    private async Task<bool> FlushAsync()
    {
        _sinceSave = 0;

        if (_opt.DryRun)
        {
            return true;
        }

        try
        {
            await _db.SaveChangesAsync(CancellationToken.None);
            return true;
        }
        catch (Exception ex)
        {
            // SaveChanges is transactional, so nothing from this call reached the database: the
            // rows keep AudioMetadataCheckedAt IS NULL and a restart redoes them. That is the safe
            // outcome, but only if we stop instead of continuing and claiming completion.
            _saveFailed = true;
            _saveError = $"{ex.GetType().Name}: {ex.Message}";
            _lastError = "save: " + ex.Message;
            _logger.LogError(ex, "Audio backfill SaveChanges failed: {Error}", _saveError);
            _logger.LogError("pending updates were NOT discarded and NOT persisted; aborting so a restart can resume");
            return false;
        }
    }

    /// <summary>
    /// Detaches the finished page so memory does not grow across pages. Only safe once the whole
    /// page has been processed AND persisted - never mid-page.
    /// </summary>
    private void ClearTrackerAfterPage()
    {
        _db.ChangeTracker.Clear();
    }

    private int Abort(string why, int code)
    {
        _logger.LogError("Audio backfill ABORT: {Why}", why);
        LogSummary("aborted: " + why);
        _run.Finish("aborted", why, code);
        return code;
    }

    // ---------------- observability ----------------

    private void MaybeLogProgress()
    {
        var due = Counters.Processed % 100 == 0 ||
                  (DateTime.UtcNow - _lastProgressLog).TotalSeconds >= 30;
        if (!due) return;

        _lastProgressLog = DateTime.UtcNow;
        var snapshot = _run.Snapshot();
        var elapsed = snapshot.ElapsedSec;
        var rate = elapsed > 0 ? Counters.Processed / elapsed : 0;
        var eta = rate > 0 ? snapshot.Remaining / rate : 0;

        _logger.LogInformation(
            "Audio backfill progress source={SourceId} backend={Backend} processed={Processed} ok={Ok} noAudio={NoAudio} " +
            "permanent={Permanent} missing={Missing} transient={Transient} dead={Dead} " +
            "skippedDead={SkippedDead} filtered={Filtered} stamped={Stamped} reconnects={Reconnects} " +
            "rate={Rate:F2}/s elapsed={Elapsed:F0}s eta={Eta:F1}h",
            _opt.SourceId, _session?.ActiveBackend ?? "-", Counters.Processed, Counters.Ok, Counters.NoAudio,
            Counters.Permanent, Counters.Missing, Counters.Transient, Counters.Dead, Counters.SkippedDead,
            Counters.Filtered, Counters.Stamped, Counters.Reconnects, rate, elapsed, eta / 3600);

        _run.Touch(_consecutiveTransient, _state.DeadCount, _lastError);
    }

    private void LogSummary(string how)
    {
        var snapshot = _run.Snapshot();
        _logger.LogInformation(
            "Audio backfill SUMMARY ({How}) source={SourceId} backend={Backend} fallbackReason={FallbackReason} elapsed={Elapsed:F0}s rate={Rate:F2}/s",
            how, _opt.SourceId, _session?.ActiveBackend ?? "-", _session?.FallbackReason ?? "-", snapshot.ElapsedSec, snapshot.RatePerSec);
        _logger.LogInformation(
            "  selected={Selected} processed={Processed} stamped={Stamped} ok={Ok} noAudio={NoAudio} " +
            "permanent={Permanent} missing={Missing}",
            Counters.Selected, Counters.Processed, Counters.Stamped, Counters.Ok, Counters.NoAudio,
            Counters.Permanent, Counters.Missing);
        _logger.LogInformation(
            "  transient={Transient} deadLetteredNow={Dead} skippedDead={SkippedDead} filtered={Filtered} " +
            "reconnects={Reconnects}",
            Counters.Transient, Counters.Dead, Counters.SkippedDead, Counters.Filtered, Counters.Reconnects);

        if (Counters.Transient > 0 && !_opt.DryRun)
        {
            _logger.LogInformation(
                "  transient failures were NOT stamped and stay pending; journal={Journal}",
                _opt.AttemptJournalPath);
        }
        if (_saveFailed)
        {
            _logger.LogError("  SAVE FAILED: {Error}", _saveError);
            _logger.LogError("  stamps from the failed batch were NOT persisted; those rows remain pending.");
        }

        _run.Touch(_consecutiveTransient, _state.DeadCount, _lastError);
    }

    /// <summary>
    /// Lightweight wrapper around a local Stream that records mid-read IO/access exceptions so
    /// TagLib wrapping an IOException into CorruptFileException never masks a mount failure.
    /// </summary>
    private sealed class ErrorTrackingReadStream : Stream
    {
        private readonly Stream _inner;

        public Exception? LastReadException { get; private set; }

        public ErrorTrackingReadStream(Stream inner) => _inner = inner;

        public override bool CanRead => _inner.CanRead;
        public override bool CanSeek => _inner.CanSeek;
        public override bool CanWrite => false;
        public override long Length => _inner.Length;
        public override long Position
        {
            get => _inner.Position;
            set
            {
                try { _inner.Position = value; }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
                {
                    LastReadException ??= ex;
                    throw;
                }
            }
        }

        public override void Flush() => _inner.Flush();

        public override int Read(byte[] buffer, int offset, int count)
        {
            try { return _inner.Read(buffer, offset, count); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                LastReadException ??= ex;
                throw;
            }
        }

        public override long Seek(long offset, SeekOrigin origin)
        {
            try { return _inner.Seek(offset, origin); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                LastReadException ??= ex;
                throw;
            }
        }

        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    }
}
