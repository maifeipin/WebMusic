using System.Text.Json;

namespace WebMusic.Backend.Services;

/// <summary>
/// Per-file attempt journal, kept OUTSIDE the database on purpose:
///   - no production schema change is required to ship this rework;
///   - a file that keeps failing transiently must not be stamped as checked (that was the bug in the
///     original backfill), yet it also must not be retried forever.
///
/// Format: append-only JSONL, one record per change, last record for a file id wins. Append-only
/// means a crash can never corrupt earlier records, and a truncated final line is simply ignored on
/// load. Losing this file is harmless - the only consequence is that parked files get retried.
///
/// The journal lives inside the backend container unless AUDIO_BACKFILL_STATE_DIR points at a
/// mounted volume. A container recreate therefore resets the journal, which errs towards retrying
/// rather than towards silently skipping files.
/// </summary>
public sealed class AudioBackfillAttemptStore
{
    private sealed record Entry(int Id, int Attempts, bool Dead, string Status, DateTime At);

    private static readonly JsonSerializerOptions JsonOpts = new() { WriteIndented = false };

    private readonly Dictionary<int, Entry> _map = new();
    private readonly string _path;

    public AudioBackfillAttemptStore(string path)
    {
        _path = path;
        try
        {
            var dir = Path.GetDirectoryName(path);
            if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
        }
        catch
        {
            // A missing directory only means the journal cannot be persisted; the run still works,
            // it just cannot remember attempt counts across restarts.
        }
    }

    public int DeadCount => _map.Values.Count(e => e.Dead);

    public void Load()
    {
        _map.Clear();
        if (!File.Exists(_path)) return;

        IEnumerable<string> lines;
        try { lines = File.ReadLines(_path).ToList(); }
        catch { return; }

        foreach (var line in lines)
        {
            if (string.IsNullOrWhiteSpace(line)) continue;
            Entry? e;
            try { e = JsonSerializer.Deserialize<Entry>(line); }
            catch { continue; } // truncated / malformed line: ignore, keep going
            if (e != null) _map[e.Id] = e;
        }
    }

    public bool IsDead(int fileId) => _map.TryGetValue(fileId, out var e) && e.Dead;

    public int Attempts(int fileId) => _map.TryGetValue(fileId, out var e) ? e.Attempts : 0;

    /// <summary>Records a new attempt count for a file and appends it to the journal.</summary>
    public void Record(int fileId, int attempts, bool dead, string status)
    {
        var entry = new Entry(fileId, attempts, dead, status, DateTime.UtcNow);
        _map[fileId] = entry;

        try
        {
            using var w = new StreamWriter(new FileStream(_path, FileMode.Append, FileAccess.Write, FileShare.Read));
            w.WriteLine(JsonSerializer.Serialize(entry, JsonOpts));
        }
        catch
        {
            // Journal is advisory. If it cannot be written the file is simply retried next run.
        }
    }

    /// <summary>Clears a file's history after a successful extraction.</summary>
    public void Clear(int fileId, string status)
    {
        if (!_map.ContainsKey(fileId)) return;
        Record(fileId, 0, false, status);
    }
}
