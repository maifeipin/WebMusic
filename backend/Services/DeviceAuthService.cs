using System.Security.Cryptography;

namespace WebMusic.Backend.Services;

public enum DeviceAuthStatus
{
    Pending,
    Approved,
    Denied,
    Expired,
    Consumed,
    NotFound
}

public sealed record DeviceApproverInfo(
    int LocalUserId,
    string Username,
    string? Sub,
    string? Issuer,
    string? IdpSid,
    DateTime? IdTokenIatUtc,
    DateTime? AuthTimeUtc,
    bool IsOidcSession);

public sealed record StartedDeviceAuthFlow(
    string DeviceCode,
    string UserCode,
    DateTime ExpiresAtUtc,
    int ExpiresInSeconds,
    int IntervalSeconds);

public sealed record DeviceAuthPublicInfo(
    string UserCode,
    string DeviceName,
    string? ClientIp,
    DeviceAuthStatus Status,
    DateTime CreatedAtUtc,
    DateTime ExpiresAtUtc,
    int RemainingSeconds);

public sealed record DeviceAuthPollResult(
    DeviceAuthStatus Status,
    int RemainingSeconds = 0,
    int IntervalSeconds = 3,
    DeviceApproverInfo? Approver = null);

public interface IDeviceAuthService
{
    StartedDeviceAuthFlow? Start(string? deviceName, string? clientIp);
    DeviceAuthPublicInfo? GetInfoByUserCode(string? rawUserCode);
    DeviceAuthStatus Approve(string? rawUserCode, DeviceApproverInfo approver);
    DeviceAuthStatus Deny(string? rawUserCode);
    DeviceAuthPollResult Poll(string? rawDeviceCode);
}

/// <summary>
/// Ephemeral, thread-safe in-memory store for TV QR / Login-Code authorization flows (RFC 8628-inspired).
/// - Stores ONLY SHA-256(deviceCode), never the raw secret.
/// - Strictly enforces 5-minute TTL, bounded concurrency, and single-use atomic consumption.
/// - Final authenticated sessions are minted as durable revocable OidcSession records in the database.
/// </summary>
public sealed class DeviceAuthService : IDeviceAuthService
{
    public const int DefaultLifetimeSeconds = 300;
    public const int DefaultPollIntervalSeconds = 3;
    public const int MaxActiveFlows = 256;

    // Unambiguous Base32 alphabet (excludes 0, O, 1, I, L)
    private const string UserCodeAlphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private sealed class Entry
    {
        public required string DeviceCodeHash { get; init; }
        public required string NormalizedUserCode { get; init; } // "XXXX-XXXX"
        public required string DeviceName { get; init; }
        public string? ClientIp { get; init; }
        public required DateTime CreatedAtUtc { get; init; }
        public required DateTime ExpiresAtUtc { get; init; }
        public DeviceAuthStatus Status { get; set; } = DeviceAuthStatus.Pending;
        public DeviceApproverInfo? Approver { get; set; }
        public DateTime? CompletedAtUtc { get; set; }
    }

    private readonly object _gate = new();
    private readonly Dictionary<string, Entry> _byDeviceHash = new(StringComparer.Ordinal);
    private readonly Dictionary<string, Entry> _byUserCode = new(StringComparer.Ordinal);
    private readonly Func<DateTime> _utcNow;

    public DeviceAuthService() : this(() => DateTime.UtcNow)
    {
    }

    public DeviceAuthService(Func<DateTime> utcNow)
    {
        _utcNow = utcNow;
    }

    public static string? NormalizeUserCode(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return null;
        Span<char> buf = stackalloc char[8];
        var len = 0;
        foreach (var ch in raw.Trim())
        {
            if (ch == '-' || ch == ' ' || ch == '\t') continue;
            var upper = char.ToUpperInvariant(ch);
            if (!UserCodeAlphabet.Contains(upper)) return null;
            if (len >= 8) return null;
            buf[len++] = upper;
        }
        if (len != 8) return null;
        return $"{new string(buf[..4])}-{new string(buf[4..8])}";
    }

    public static string SanitizeDeviceName(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return "Android TV";
        var cleaned = new string(raw.Trim().Where(c => !char.IsControl(c)).Take(80).ToArray()).Trim();
        return string.IsNullOrWhiteSpace(cleaned) ? "Android TV" : cleaned;
    }

    public StartedDeviceAuthFlow? Start(string? deviceName, string? clientIp)
    {
        var now = _utcNow();
        var cleanName = SanitizeDeviceName(deviceName);
        var cleanIp = string.IsNullOrWhiteSpace(clientIp)
            ? null
            : new string(clientIp.Trim().Where(c => !char.IsControl(c)).Take(64).ToArray());

        lock (_gate)
        {
            PruneLocked(now);
            var activeCount = _byDeviceHash.Values.Count(e =>
                (e.Status == DeviceAuthStatus.Pending || e.Status == DeviceAuthStatus.Approved) &&
                e.ExpiresAtUtc > now);
            if (activeCount >= MaxActiveFlows)
            {
                return null;
            }

            string userCode;
            var attempts = 0;
            do
            {
                userCode = GenerateUserCode();
                attempts++;
            } while (_byUserCode.ContainsKey(userCode) && attempts < 16);

            if (_byUserCode.ContainsKey(userCode))
            {
                return null;
            }

            var rawDeviceCode = OidcSessionService.GenerateRandomToken(32);
            var deviceHash = OidcSessionService.ComputeSha256Hex(rawDeviceCode);
            var expiresAt = now.AddSeconds(DefaultLifetimeSeconds);

            var entry = new Entry
            {
                DeviceCodeHash = deviceHash,
                NormalizedUserCode = userCode,
                DeviceName = cleanName,
                ClientIp = cleanIp,
                CreatedAtUtc = now,
                ExpiresAtUtc = expiresAt,
                Status = DeviceAuthStatus.Pending
            };

            _byDeviceHash[deviceHash] = entry;
            _byUserCode[userCode] = entry;

            return new StartedDeviceAuthFlow(
                DeviceCode: rawDeviceCode,
                UserCode: userCode,
                ExpiresAtUtc: expiresAt,
                ExpiresInSeconds: DefaultLifetimeSeconds,
                IntervalSeconds: DefaultPollIntervalSeconds);
        }
    }

    public DeviceAuthPublicInfo? GetInfoByUserCode(string? rawUserCode)
    {
        var normalized = NormalizeUserCode(rawUserCode);
        if (normalized == null) return null;

        var now = _utcNow();
        lock (_gate)
        {
            PruneLocked(now);
            if (!_byUserCode.TryGetValue(normalized, out var entry))
            {
                return null;
            }

            var effectiveStatus = ComputeEffectiveStatus(entry, now);
            var remaining = effectiveStatus == DeviceAuthStatus.Pending
                ? Math.Max(0, (int)Math.Ceiling((entry.ExpiresAtUtc - now).TotalSeconds))
                : 0;

            return new DeviceAuthPublicInfo(
                UserCode: entry.NormalizedUserCode,
                DeviceName: entry.DeviceName,
                ClientIp: entry.ClientIp,
                Status: effectiveStatus,
                CreatedAtUtc: entry.CreatedAtUtc,
                ExpiresAtUtc: entry.ExpiresAtUtc,
                RemainingSeconds: remaining);
        }
    }

    public DeviceAuthStatus Approve(string? rawUserCode, DeviceApproverInfo approver)
    {
        var normalized = NormalizeUserCode(rawUserCode);
        if (normalized == null) return DeviceAuthStatus.NotFound;

        var now = _utcNow();
        lock (_gate)
        {
            PruneLocked(now);
            if (!_byUserCode.TryGetValue(normalized, out var entry))
            {
                return DeviceAuthStatus.NotFound;
            }

            var effective = ComputeEffectiveStatus(entry, now);
            if (effective != DeviceAuthStatus.Pending)
            {
                return effective;
            }

            entry.Status = DeviceAuthStatus.Approved;
            entry.Approver = approver;
            return DeviceAuthStatus.Approved;
        }
    }

    public DeviceAuthStatus Deny(string? rawUserCode)
    {
        var normalized = NormalizeUserCode(rawUserCode);
        if (normalized == null) return DeviceAuthStatus.NotFound;

        var now = _utcNow();
        lock (_gate)
        {
            PruneLocked(now);
            if (!_byUserCode.TryGetValue(normalized, out var entry))
            {
                return DeviceAuthStatus.NotFound;
            }

            var effective = ComputeEffectiveStatus(entry, now);
            if (effective != DeviceAuthStatus.Pending)
            {
                return effective;
            }

            entry.Status = DeviceAuthStatus.Denied;
            entry.Approver = null;
            entry.CompletedAtUtc = now;
            return DeviceAuthStatus.Denied;
        }
    }

    public DeviceAuthPollResult Poll(string? rawDeviceCode)
    {
        if (string.IsNullOrWhiteSpace(rawDeviceCode) || rawDeviceCode.Length < 16 || rawDeviceCode.Length > 256)
        {
            return new DeviceAuthPollResult(DeviceAuthStatus.NotFound);
        }

        var deviceHash = OidcSessionService.ComputeSha256Hex(rawDeviceCode.Trim());
        var now = _utcNow();

        lock (_gate)
        {
            PruneLocked(now);
            if (!_byDeviceHash.TryGetValue(deviceHash, out var entry))
            {
                return new DeviceAuthPollResult(DeviceAuthStatus.NotFound);
            }

            var effective = ComputeEffectiveStatus(entry, now);
            if (effective == DeviceAuthStatus.Pending)
            {
                var remaining = Math.Max(0, (int)Math.Ceiling((entry.ExpiresAtUtc - now).TotalSeconds));
                return new DeviceAuthPollResult(DeviceAuthStatus.Pending, remaining, DefaultPollIntervalSeconds);
            }

            if (effective == DeviceAuthStatus.Approved && entry.Approver != null)
            {
                // Single-use atomic consumption
                var approver = entry.Approver;
                entry.Status = DeviceAuthStatus.Consumed;
                entry.Approver = null;
                entry.CompletedAtUtc = now;
                return new DeviceAuthPollResult(DeviceAuthStatus.Approved, 0, DefaultPollIntervalSeconds, approver);
            }

            return new DeviceAuthPollResult(effective, 0, DefaultPollIntervalSeconds);
        }
    }

    private static DeviceAuthStatus ComputeEffectiveStatus(Entry entry, DateTime now)
    {
        if ((entry.Status == DeviceAuthStatus.Pending || entry.Status == DeviceAuthStatus.Approved) &&
            entry.ExpiresAtUtc <= now)
        {
            entry.Status = DeviceAuthStatus.Expired;
            entry.Approver = null;
            entry.CompletedAtUtc ??= now;
        }
        return entry.Status;
    }

    private void PruneLocked(DateTime now)
    {
        // Keep terminal states briefly (2 min) so clients get a clear "expired/denied/consumed" status
        var retentionCutoff = now.AddMinutes(-2);
        List<Entry>? toRemove = null;
        foreach (var entry in _byDeviceHash.Values)
        {
            ComputeEffectiveStatus(entry, now);
            if (entry.Status != DeviceAuthStatus.Pending &&
                entry.Status != DeviceAuthStatus.Approved &&
                (entry.CompletedAtUtc ?? entry.ExpiresAtUtc) < retentionCutoff)
            {
                toRemove ??= new List<Entry>();
                toRemove.Add(entry);
            }
        }

        if (toRemove != null)
        {
            foreach (var item in toRemove)
            {
                _byDeviceHash.Remove(item.DeviceCodeHash);
                _byUserCode.Remove(item.NormalizedUserCode);
            }
        }
    }

    private static string GenerateUserCode()
    {
        Span<char> chars = stackalloc char[8];
        for (var i = 0; i < 8; i++)
        {
            chars[i] = UserCodeAlphabet[RandomNumberGenerator.GetInt32(UserCodeAlphabet.Length)];
        }
        return $"{new string(chars[..4])}-{new string(chars[4..8])}";
    }
}
