using System.Diagnostics;
using Microsoft.EntityFrameworkCore;
using SMBLibrary;
using SMBLibrary.Client;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services;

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
///   5. ONE SMB SESSION PER BATCH - ISmbService.OpenFile() connects per file; that was ~3 s/file
///      and a 40-70% timeout rate. Reusing one session measured 2.8% on the same file set.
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

    // Statuses where rebuilding the SMB session is worth trying before the next file.
    // Compared by name rather than by enum member so this does not depend on which NTStatus
    // members the pinned SMBLibrary version happens to expose.
    private static readonly HashSet<string> SessionSuspectStatuses = new(StringComparer.Ordinal)
    {
        "STATUS_IO_TIMEOUT",
        "STATUS_IO_DEVICE_ERROR",
        "STATUS_BAD_NETWORK_PATH",
        "STATUS_NETWORK_NAME_DELETED",
        "STATUS_NETWORK_UNREACHABLE",
        "STATUS_CONNECTION_DISCONNECTED",
        "STATUS_USER_SESSION_DELETED",
        "STATUS_UNEXPECTED_NETWORK_ERROR"
    };

    private readonly AudioBackfillOptions _opt;
    private readonly AudioBackfillRun _run;
    private readonly ILogger<AudioBackfillService> _logger;
    private readonly AppDbContext _db;
    private readonly ISmbService _smb;
    private readonly ScanSource _source;
    private readonly AudioBackfillAttemptStore _state;
    private readonly CancellationToken _ct;

    private ISMBClient? _client;
    private SMB2FileStore? _store;
    private int _sinceReconnect;
    private bool _sessionSuspect;
    private int _sinceSave;

    private readonly Queue<bool> _window = new();
    private int _consecutiveTransient;
    private DateTime _lastProgressLog = DateTime.UtcNow;
    private string? _lastError;
    private bool _saveFailed;
    private string _saveError = "";

    private AudioBackfillCounters Counters => _run.Counters;

    public AudioBackfillService(
        AudioBackfillOptions options,
        AudioBackfillRun run,
        ILogger<AudioBackfillService> logger,
        AppDbContext db,
        ISmbService smb,
        ScanSource source,
        AudioBackfillAttemptStore state,
        CancellationToken ct)
    {
        _opt = options;
        _run = run;
        _logger = logger;
        _db = db;
        _smb = smb;
        _source = source;
        _state = state;
        _ct = ct;
    }

    public async Task<int> RunAsync()
    {
        try
        {
            return await RunCoreAsync();
        }
        finally
        {
            // The SMB session is owned by this run, not by the scoped SmbService: leaving it open
            // would leak a tree connect for the lifetime of the process.
            Disconnect();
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
            "mediaType={MediaType} journal={Journal}",
            _opt.SourceId, _source.Name, _source.StorageCredential?.Host, _source.Path, _opt.Batch,
            _opt.MaxFiles, _opt.CommitEvery, _opt.MaxAttempts, _opt.FailThresholdPct, _opt.WindowSize,
            _opt.ConsecutiveFail, _opt.ReconnectEvery, _opt.RetryInRun, _opt.StampMissing,
            _opt.MediaType ?? "-", _opt.AttemptJournalPath);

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

        if (!ConnectWithRetry("initial"))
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

                if (_sessionSuspect || _sinceReconnect >= _opt.ReconnectEvery)
                {
                    if (!ConnectWithRetry(_sessionSuspect ? "session suspect" : "periodic"))
                    {
                        if (!await FlushAsync()) return Abort("save failed", ExitFatal);
                        _run.Finish("failed", "SMB connect failed", ExitConnectFailed);
                        LogSummary("aborted: SMB connect failed");
                        return ExitConnectFailed;
                    }
                }

                var outcome = ProcessWithRetry(media, out var reason);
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
        if (outcome != Outcome.Transient || !_opt.RetryInRun) return outcome;

        _logger.LogDebug("id={Id} retrying once in-run after: {Reason}", media.Id, reason);
        if (!ConnectWithRetry("retry-in-run")) return outcome;

        var second = ProcessOne(media, out var reason2);
        if (second != Outcome.Transient) reason = reason2;
        return second;
    }

    private Outcome ProcessOne(MediaFile media, out string reason)
    {
        SmbSessionStream? stream = null;
        try
        {
            if (_store == null)
            {
                reason = "no SMB session";
                return Outcome.Transient;
            }

            stream = new SmbSessionStream(_store, media.FilePath.Replace('/', '\\'));
            if (stream.CanSeek) stream.Seek(0, SeekOrigin.Begin);

            AudioStreamProbe? audio = null;
            if (!AudioHeaderFastProbe.TryRead(stream, media.FilePath, out audio))
            {
                if (stream.CanSeek) stream.Seek(0, SeekOrigin.Begin);
                // Buffer TagLib's many tiny 4B/18B reads into 64 KB SMB2 RPCs.
                using var buffered = new BufferedStream(stream, 65536);
                var abstraction = new StreamFileAbstraction(media.FilePath, buffered);
                using var tfile = TagLib.File.Create(abstraction);
                audio = tfile.Properties != null ? AudioStreamProbe.Read(tfile.Properties) : null;
            }

            if (audio != null)
            {
                media.AudioCodec = audio.Codec;
                if (audio.BitrateKbps.HasValue) media.BitrateKbps = audio.BitrateKbps;
                if (audio.SampleRateHz.HasValue) media.SampleRateHz = audio.SampleRateHz;
                if (audio.BitDepth.HasValue) media.BitDepth = audio.BitDepth;
                if (audio.Channels.HasValue) media.Channels = audio.Channels;
                Stamp(media);
                reason = audio.Codec ?? "audio";
                _logger.LogDebug("id={Id} OK codec={Codec} br={Bitrate} sr={SampleRate} bd={BitDepth} ch={Channels}",
                    media.Id, audio.Codec, audio.BitrateKbps, audio.SampleRateHz, audio.BitDepth, audio.Channels);
                return Outcome.Ok;
            }

            // Parsed cleanly, the container simply exposes no audio stream. That is a definitive
            // answer, so stamp it - otherwise such files would be retried on every run forever.
            Stamp(media);
            reason = "no-audio-stream";
            _logger.LogDebug("id={Id} NO_AUDIO", media.Id);
            return Outcome.NoAudio;
        }
        catch (SmbStatusException ex)
        {
            reason = ex.Status.ToString();
            return ClassifyStatus(ex.Status);
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            // TagLib catches whatever the underlying stream throws and rethrows its own exception
            // type, so a transient SMB timeout can arrive here disguised as CorruptFileException.
            // The stream's own record of an SMB error is authoritative and wins over the wrapper.
            if (stream?.LastError is NTStatus st)
            {
                reason = st.ToString();
                return ClassifyStatus(st);
            }

            if (ex is TagLib.CorruptFileException || ex is TagLib.UnsupportedFormatException)
            {
                // The bytes were read fine and TagLib rejected them: permanent, stop retrying.
                Stamp(media);
                reason = ex.GetType().Name;
                _logger.LogWarning("id={Id} permanent: {Type}: {Message}", media.Id, ex.GetType().Name, ex.Message);
                return Outcome.Permanent;
            }

            reason = $"{ex.GetType().Name}: {ex.Message}";
            _logger.LogDebug("id={Id} transient: {Reason}", media.Id, reason);
            return Outcome.Transient;
        }
        finally
        {
            stream?.Dispose();
        }
    }

    private Outcome ClassifyStatus(NTStatus status)
    {
        var name = status.ToString();

        if (SessionSuspectStatuses.Contains(name))
        {
            _sessionSuspect = true;
            return Outcome.Transient;
        }

        return MissingStatuses.Contains(name) ? Outcome.Missing : Outcome.Transient;
    }

    private void Stamp(MediaFile media)
    {
        media.AudioMetadataCheckedAt = DateTime.UtcNow;
        Counters.Stamped++;
    }

    private void ApplyOutcome(MediaFile media, Outcome outcome, string reason)
    {
        switch (outcome)
        {
            case Outcome.Ok:
                Counters.Ok++;
                _state.Clear(media.Id, "ok");
                RecordHealth(false);
                break;

            case Outcome.NoAudio:
                Counters.NoAudio++;
                _state.Clear(media.Id, "no-audio");
                RecordHealth(false);
                break;

            case Outcome.Permanent:
                Counters.Permanent++;
                _state.Clear(media.Id, "permanent:" + reason);
                RecordHealth(false);
                break;

            case Outcome.Missing:
                Counters.Missing++;
                if (_opt.StampMissing)
                {
                    Stamp(media);
                    _state.Clear(media.Id, "missing");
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

    // ---------------- SMB session ----------------

    private bool ConnectWithRetry(string why)
    {
        Disconnect();

        var delays = why == "session suspect"
            ? new[] { 1000, 3000, 5000, 10000 }
            : new[] { 0, 2000, 5000, 10000 };
        for (var attempt = 0; attempt < delays.Length; attempt++)
        {
            if (delays[attempt] > 0)
            {
                _logger.LogWarning("SMB connect retry {Attempt}/{Total} in {Delay} ms ({Why})",
                    attempt, delays.Length - 1, delays[attempt], why);
                try { Task.Delay(delays[attempt], _ct).GetAwaiter().GetResult(); }
                catch { return false; }
            }

            try
            {
                if (_smb.Connect(_source, out var client, out var store))
                {
                    _client = client;
                    _store = store;
                    _sinceReconnect = 0;
                    _sessionSuspect = false;
                    Counters.Reconnects++;
                    _logger.LogInformation("SMB session established ({Why})", why);
                    return true;
                }
            }
            catch (Exception ex)
            {
                _logger.LogWarning("SMB connect threw ({Why}): {Type}: {Message}", why, ex.GetType().Name, ex.Message);
            }
        }

        _logger.LogError("SMB connect failed after {Attempts} attempts ({Why})", delays.Length, why);
        return false;
    }

    private void Disconnect()
    {
        if (_client == null) return;
        try { _smb.Disconnect(_client); }
        catch (Exception ex) { _logger.LogDebug("disconnect threw: {Message}", ex.Message); }
        _client = null;
        _store = null;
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
            "Audio backfill progress source={SourceId} processed={Processed} ok={Ok} noAudio={NoAudio} " +
            "permanent={Permanent} missing={Missing} transient={Transient} dead={Dead} " +
            "skippedDead={SkippedDead} filtered={Filtered} stamped={Stamped} reconnects={Reconnects} " +
            "rate={Rate:F2}/s elapsed={Elapsed:F0}s eta={Eta:F1}h",
            _opt.SourceId, Counters.Processed, Counters.Ok, Counters.NoAudio, Counters.Permanent,
            Counters.Missing, Counters.Transient, Counters.Dead, Counters.SkippedDead, Counters.Filtered,
            Counters.Stamped, Counters.Reconnects, rate, elapsed, eta / 3600);

        _run.Touch(_consecutiveTransient, _state.DeadCount, _lastError);
    }

    private void LogSummary(string how)
    {
        var snapshot = _run.Snapshot();
        _logger.LogInformation(
            "Audio backfill SUMMARY ({How}) source={SourceId} elapsed={Elapsed:F0}s rate={Rate:F2}/s",
            how, _opt.SourceId, snapshot.ElapsedSec, snapshot.RatePerSec);
        _logger.LogInformation(
            "  selected={Selected} processed={Processed} stamped={Stamped} ok={Ok} noAudio={NoAudio} " +
            "permanent={Permanent} missing={Missing}",
            Counters.Selected, Counters.Processed, Counters.Stamped, Counters.Ok, Counters.NoAudio,
            Counters.Permanent, Counters.Missing);
        _logger.LogInformation(
            "  transient={Transient} deadLetteredNow={Dead} skippedDead={SkippedDead} filtered={Filtered} " +
            "reconnects={Reconnects}",
            Counters.Transient, Counters.Dead, Counters.SkippedDead, Counters.Filtered, Counters.Reconnects);

        if (Counters.Transient > 0)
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
}
