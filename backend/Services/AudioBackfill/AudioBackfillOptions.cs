namespace WebMusic.Backend.Services;

/// <summary>
/// Configuration for one audio-metadata backfill run. Every value has a safe default; nothing here
/// mutates the production schema.
///
/// These defaults are the ones the standalone worker was validated with on source 22
/// (2.8% timeout rate, 0 lost writes, resumable across restarts).
/// </summary>
public sealed class AudioBackfillOptions
{
    /// <summary>Hard cap for a single run. 0 means "every pending row".</summary>
    public const int MaxFilesHardCap = 200_000;

    /// <summary>Environment variable that relocates the attempt journal.</summary>
    public const string StateDirectoryEnvVar = "AUDIO_BACKFILL_STATE_DIR";

    /// <summary>ScanSource to backfill. Never default to "all sources".</summary>
    public int SourceId { get; set; }

    /// <summary>Rows fetched per DB round-trip. Paging is keyset-based on Id, so this never rescans.</summary>
    public int Batch { get; set; } = 200;

    /// <summary>0 = process every pending file. Non-zero caps this run.</summary>
    public int MaxFiles { get; set; }

    /// <summary>SaveChanges cadence. Bounds how much work is lost if the run is killed.</summary>
    public int CommitEvery { get; set; } = 50;

    /// <summary>
    /// Transient failures allowed per file across runs before it is parked in the dead-letter set.
    /// Tracked in the attempt journal, not in the database.
    /// </summary>
    public int MaxAttempts { get; set; } = 3;

    /// <summary>Circuit breaker: abort if the failure rate over the rolling window exceeds this.</summary>
    public double FailThresholdPct { get; set; } = 30;

    /// <summary>Rolling window size for the failure-rate breaker.</summary>
    public int WindowSize { get; set; } = 50;

    /// <summary>Circuit breaker: abort after this many failures in a row (NAS down / share gone).</summary>
    public int ConsecutiveFail { get; set; } = 15;

    /// <summary>Proactively rebuild the SMB session after this many files.</summary>
    public int ReconnectEvery { get; set; } = 500;

    /// <summary>Retry a file once more inside the same run after a transient failure.</summary>
    public bool RetryInRun { get; set; }

    /// <summary>
    /// When the NAS reports the file no longer exists, stamp it as checked so it stops being
    /// retried forever.
    ///
    /// Defaults to FALSE. A source whose NAS is simply powered off (e.g. a backup NAS) would have
    /// every row permanently stamped as "checked" while holding no data at all, which is exactly
    /// the failure mode this whole rework exists to remove. With the default, such rows accumulate
    /// attempts and land in the dead-letter set instead, and an explicit retry can revive them.
    /// </summary>
    public bool StampMissing { get; set; }

    /// <summary>
    /// Optional exact match on <see cref="MediaFile.MediaType"/> (e.g. "audio"). Applied in memory,
    /// never in SQL: MediaType falls back to an extension-based guess when its column is empty, so
    /// an SQL filter would silently skip those rows.
    /// </summary>
    public string? MediaType { get; set; }

    /// <summary>
    /// Read-only verification mode: performs routing, file open, and audio metadata parsing without
    /// mutating the database or writing to the attempt journal.
    /// </summary>
    public bool DryRun { get; set; }

    /// <summary>Directory holding the per-source attempt journal.</summary>
    public string StateDirectory { get; set; } = DefaultStateDirectory();

    public static string DefaultStateDirectory()
    {
        var configured = Environment.GetEnvironmentVariable(StateDirectoryEnvVar);
        if (!string.IsNullOrWhiteSpace(configured)) return configured.Trim();
        return Path.Combine(Path.GetTempPath(), "webmusic-audio-backfill");
    }

    /// <summary>Journal path, one file per source so runs on different sources cannot interfere.</summary>
    public string AttemptJournalPath => Path.Combine(StateDirectory, $"attempts-source{SourceId}.jsonl");

    /// <summary>Clamps every value into a range the loop can actually honour.</summary>
    public void Normalize()
    {
        Batch = Math.Clamp(Batch, 1, 5000);
        CommitEvery = Math.Clamp(CommitEvery, 1, 5000);
        MaxAttempts = Math.Clamp(MaxAttempts, 1, 100);
        WindowSize = Math.Clamp(WindowSize, 1, 5000);
        ConsecutiveFail = Math.Clamp(ConsecutiveFail, 1, 5000);
        ReconnectEvery = Math.Clamp(ReconnectEvery, 1, 100_000);
        FailThresholdPct = Math.Clamp(FailThresholdPct, 1, 100);
        MaxFiles = MaxFiles <= 0 ? 0 : Math.Min(MaxFiles, MaxFilesHardCap);

        if (string.IsNullOrWhiteSpace(MediaType)) MediaType = null;
        else MediaType = MediaType.Trim();
    }

    public AudioBackfillOptions Clone() => new()
    {
        SourceId = SourceId,
        Batch = Batch,
        MaxFiles = MaxFiles,
        CommitEvery = CommitEvery,
        MaxAttempts = MaxAttempts,
        FailThresholdPct = FailThresholdPct,
        WindowSize = WindowSize,
        ConsecutiveFail = ConsecutiveFail,
        ReconnectEvery = ReconnectEvery,
        RetryInRun = RetryInRun,
        StampMissing = StampMissing,
        MediaType = MediaType,
        DryRun = DryRun,
        StateDirectory = StateDirectory
    };
}
