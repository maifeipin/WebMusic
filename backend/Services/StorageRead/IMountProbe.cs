using System.Collections.Concurrent;

namespace WebMusic.Backend.Services.StorageRead;

public sealed record MountProbeResult(bool IsAvailable, string? Reason, string? CanonicalMountRoot);

/// <summary>
/// Read-only probe that verifies an existing OS mount point. Supports TTL caching and explicit
/// invalidation when a local read fails so subsequent sessions fall back cleanly.
/// </summary>
public interface IMountProbe
{
    MountProbeResult CheckMount(string mountRoot, string expectedHost, string expectedShare);
    void InvalidateMount(string mountRoot, string reason);
}

public sealed class SystemMountProbe : IMountProbe
{
    private sealed record CachedEntry(MountProbeResult Result, DateTime ExpiresAtUtc);

    private readonly ConcurrentDictionary<string, CachedEntry> _cache = new(StringComparer.Ordinal);
    private readonly Func<DateTime> _utcNow;
    private readonly Func<bool> _isLinux;
    private readonly Func<string?> _readProcMounts;
    private readonly TimeSpan _ttl;
    private readonly ILogger<SystemMountProbe>? _logger;

    public SystemMountProbe(
        StorageReadOptions options,
        ILogger<SystemMountProbe>? logger = null)
        : this(
            TimeSpan.FromSeconds(Math.Clamp(options.MountHealthCacheTtlSeconds, 1, 3600)),
            () => DateTime.UtcNow,
            OperatingSystem.IsLinux,
            ReadLinuxProcMounts,
            logger)
    {
    }

    internal SystemMountProbe(
        TimeSpan ttl,
        Func<DateTime> utcNow,
        Func<bool> isLinux,
        Func<string?> readProcMounts,
        ILogger<SystemMountProbe>? logger = null)
    {
        _ttl = ttl;
        _utcNow = utcNow;
        _isLinux = isLinux;
        _readProcMounts = readProcMounts;
        _logger = logger;
    }

    public MountProbeResult CheckMount(string mountRoot, string expectedHost, string expectedShare)
    {
        if (string.IsNullOrWhiteSpace(mountRoot))
        {
            return new MountProbeResult(false, "mount root is empty", null);
        }

        string fullRoot;
        try
        {
            fullRoot = Path.GetFullPath(mountRoot.Trim());
        }
        catch (Exception ex)
        {
            return new MountProbeResult(false, $"invalid mount root: {ex.Message}", null);
        }

        var cacheKey = BuildCacheKey(fullRoot, expectedHost, expectedShare);
        var now = _utcNow();
        if (_cache.TryGetValue(cacheKey, out var cached) && cached.ExpiresAtUtc > now)
        {
            // Negative results can be served from TTL cache (cleared via InvalidateMount).
            // Positive results on Linux MUST still re-verify /proc/mounts live so an in-flight
            // CIFS unmount is detected immediately with zero stale-cache window.
            if (!cached.Result.IsAvailable)
            {
                return cached.Result;
            }

            if (_isLinux())
            {
                var procMounts = _readProcMounts();
                string? liveErr = null;
                if (string.IsNullOrWhiteSpace(procMounts) ||
                    !VerifyProcMounts(procMounts, cached.Result.CanonicalMountRoot ?? fullRoot, expectedHost, expectedShare, out liveErr))
                {
                    var unmounted = new MountProbeResult(false, liveErr ?? "/proc/mounts unavailable", null);
                    _cache[cacheKey] = new CachedEntry(unmounted, now.Add(_ttl));
                    return unmounted;
                }
            }

            return cached.Result;
        }

        var fresh = ProbeUncached(fullRoot, expectedHost, expectedShare);
        _cache[cacheKey] = new CachedEntry(fresh, now.Add(_ttl));
        return fresh;
    }

    public void InvalidateMount(string mountRoot, string reason)
    {
        if (string.IsNullOrWhiteSpace(mountRoot)) return;

        string normalizedPrefix;
        try
        {
            normalizedPrefix = Path.GetFullPath(mountRoot.Trim())
                .TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) + "|";
        }
        catch
        {
            normalizedPrefix = mountRoot.Trim() + "|";
        }

        var removed = 0;
        foreach (var key in _cache.Keys)
        {
            if (key.StartsWith(normalizedPrefix, StringComparison.Ordinal))
            {
                if (_cache.TryRemove(key, out _)) removed++;
            }
        }

        _logger?.LogWarning(
            "Invalidated local mount cache for root={MountRoot} (entriesRemoved={Removed}, reason={Reason})",
            mountRoot, removed, reason);
    }

    private MountProbeResult ProbeUncached(string fullRoot, string expectedHost, string expectedShare)
    {
        if (!Directory.Exists(fullRoot))
        {
            return new MountProbeResult(false, $"mount directory missing: {fullRoot}", null);
        }

        // Resolve canonical root in case mountRoot itself is a symlink.
        var canonicalRoot = fullRoot;
        try
        {
            var resolved = new DirectoryInfo(fullRoot).ResolveLinkTarget(returnFinalTarget: true);
            if (resolved != null)
            {
                canonicalRoot = Path.GetFullPath(resolved.FullName);
            }
        }
        catch (Exception ex)
        {
            return new MountProbeResult(false, $"cannot resolve mount root: {ex.Message}", null);
        }

        // Verify directory is readable without writing anything.
        try
        {
            using var _ = Directory.EnumerateFileSystemEntries(canonicalRoot).GetEnumerator();
        }
        catch (Exception ex)
        {
            return new MountProbeResult(false, $"mount directory unreadable: {ex.Message}", null);
        }

        if (_isLinux())
        {
            var procMounts = _readProcMounts();
            if (string.IsNullOrWhiteSpace(procMounts))
            {
                return new MountProbeResult(false, "/proc/mounts unavailable", null);
            }

            if (!VerifyProcMounts(procMounts, canonicalRoot, expectedHost, expectedShare, out var mountError))
            {
                return new MountProbeResult(false, mountError, null);
            }
        }

        return new MountProbeResult(true, null, canonicalRoot);
    }

    internal static bool VerifyProcMounts(
        string procMountsContent,
        string canonicalMountRoot,
        string expectedHost,
        string expectedShare,
        out string? error)
    {
        var normalizedTarget = canonicalMountRoot.Replace('\\', '/').TrimEnd('/');
        if (string.IsNullOrEmpty(normalizedTarget)) normalizedTarget = "/";

        string? bestMountPoint = null;
        string? bestDevice = null;
        string? bestFsType = null;

        using var reader = new StringReader(procMountsContent);
        string? line;
        while ((line = reader.ReadLine()) != null)
        {
            if (string.IsNullOrWhiteSpace(line)) continue;
            var parts = line.Split(' ', StringSplitOptions.RemoveEmptyEntries);
            if (parts.Length < 3) continue;

            var device = UnescapeProcMountField(parts[0]);
            var mountPoint = UnescapeProcMountField(parts[1]).TrimEnd('/');
            if (string.IsNullOrEmpty(mountPoint)) mountPoint = "/";
            var fsType = parts[2];

            // Match exact mount point or any enclosing mount point (including "/"),
            // preferring the longest mount point so an unmounted CIFS target resolves to its
            // underlying filesystem (e.g. ext4/overlay) and is rejected below.
            var exactMatch = string.Equals(normalizedTarget, mountPoint, StringComparison.Ordinal);
            var parentMatch = mountPoint == "/"
                ? normalizedTarget.StartsWith("/", StringComparison.Ordinal)
                : normalizedTarget.StartsWith(mountPoint + "/", StringComparison.Ordinal);
            if (!exactMatch && !parentMatch) continue;

            if (bestMountPoint == null || mountPoint.Length > bestMountPoint.Length)
            {
                bestMountPoint = mountPoint;
                bestDevice = device;
                bestFsType = fsType;
            }
        }

        if (bestMountPoint == null || bestDevice == null || bestFsType == null)
        {
            error = $"mount point not found in /proc/mounts for {canonicalMountRoot}";
            return false;
        }

        // Require an active CIFS/SMB3 mount; never accept an underlying local filesystem
        // (such as ext4, overlay, or tmpfs) after a CIFS share has been unmounted.
        if (!bestFsType.Equals("cifs", StringComparison.OrdinalIgnoreCase) &&
            !bestFsType.Equals("smb3", StringComparison.OrdinalIgnoreCase))
        {
            error = $"mount point '{bestMountPoint}' for '{canonicalMountRoot}' is not CIFS/SMB3 (fsType='{bestFsType}')";
            return false;
        }

        if (!TryParseUncHostShare(bestDevice, out var mountedHost, out var mountedShare))
        {
            error = $"unrecognized cifs mount device '{bestDevice}'";
            return false;
        }

        var normExpectedHost = StoragePathMapper.NormalizeHost(expectedHost);
        var normExpectedShare = StoragePathMapper.NormalizeShare(expectedShare);
        if (!string.Equals(mountedHost, normExpectedHost, StringComparison.OrdinalIgnoreCase) ||
            !string.Equals(mountedShare, normExpectedShare, StringComparison.OrdinalIgnoreCase))
        {
            error = $"mount target mismatch: mounted={mountedHost}/{mountedShare} expected={normExpectedHost}/{normExpectedShare}";
            return false;
        }

        error = null;
        return true;
    }

    private static bool TryParseUncHostShare(string device, out string host, out string share)
    {
        host = string.Empty;
        share = string.Empty;
        var trimmed = device.Replace('\\', '/').Trim();
        if (!trimmed.StartsWith("//", StringComparison.Ordinal)) return false;

        var parts = trimmed.Substring(2).Split('/', StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length < 2) return false;

        host = parts[0];
        share = parts[1];
        return true;
    }

    private static string UnescapeProcMountField(string field) =>
        field.Replace("\\040", " ")
             .Replace("\\011", "\t")
             .Replace("\\012", "\n")
             .Replace("\\134", "\\");

    private static string? ReadLinuxProcMounts()
    {
        try
        {
            return File.Exists("/proc/mounts") ? File.ReadAllText("/proc/mounts") : null;
        }
        catch
        {
            return null;
        }
    }

    private static string BuildCacheKey(string fullRoot, string expectedHost, string expectedShare)
    {
        var normRoot = fullRoot.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
        var normHost = StoragePathMapper.NormalizeHost(expectedHost).ToLowerInvariant();
        var normShare = StoragePathMapper.NormalizeShare(expectedShare).ToLowerInvariant();
        return $"{normRoot}|{normHost}|{normShare}";
    }
}
