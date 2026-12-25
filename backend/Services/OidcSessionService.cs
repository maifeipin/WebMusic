using System.Data;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Options;
using Npgsql;
using WebMusic.Backend.Common;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services;

public sealed record CreatedWebFlow(
    string State,
    string Nonce,
    string CodeChallenge,
    string FlowCookie);

public sealed record CreatedAndroidFlow(
    string State,
    string Nonce,
    int ExpiresInSeconds);

public sealed record CreatedOidcSession(
    string RawToken,
    OidcSession Session);

public enum SessionCreationStatus
{
    Created,
    BlockedByTombstone
}

public sealed record SessionCreationResult(
    SessionCreationStatus Status,
    CreatedOidcSession? Session = null);

public enum BackchannelLogoutStatus
{
    Succeeded,
    Replay
}

public interface IOidcSessionService
{
    Task<CreatedWebFlow?> CreateWebFlowAsync(string? returnUrl, CancellationToken ct = default);
    Task<CreatedAndroidFlow?> CreateAndroidFlowAsync(string codeChallenge, CancellationToken ct = default);
    Task<OidcAuthFlow?> ConsumeWebFlowAsync(string state, string flowCookie, CancellationToken ct = default);
    Task<OidcAuthFlow?> ConsumeAndroidFlowAsync(string state, string codeVerifier, CancellationToken ct = default);

    Task<SessionCreationResult> CreateSessionAsync(
        string clientType,
        User localUser,
        string sub,
        string issuer,
        string? idpSid,
        DateTime idTokenIatUtc,
        DateTime? authTimeUtc,
        CancellationToken ct = default);

    Task<OidcSession?> ValidateAndTouchSessionAsync(string rawToken, string? expectedClientType = null, CancellationToken ct = default);
    Task<OidcSession?> ValidateSessionByHashAsync(string sessionIdHash, CancellationToken ct = default);
    Task<OidcSession?> RefreshAndroidSessionAsync(string rawToken, CancellationToken ct = default);
    Task<bool> RevokeSessionByRawTokenAsync(string rawToken, string reason, CancellationToken ct = default);
    Task<bool> RevokeSessionByHashAsync(string sessionIdHash, string reason, CancellationToken ct = default);

    Task<BackchannelLogoutStatus> ProcessBackchannelLogoutAsync(
        string jti,
        DateTime jtiExpiresAtUtc,
        string? sub,
        string? sid,
        DateTime logoutIatUtc,
        CancellationToken ct = default);

    Task<int> CleanupExpiredAsync(CancellationToken ct = default);
}

public sealed class OidcSessionService : IOidcSessionService
{
    private static readonly Regex PkceChallengeRegex = new(@"^[A-Za-z0-9_-]{43}$", RegexOptions.Compiled);
    private static readonly Regex PkceVerifierRegex = new(@"^[A-Za-z0-9._~-]{43,128}$", RegexOptions.Compiled);

    private readonly AppDbContext _db;
    private readonly IOptionsMonitor<OidcAuthSettings> _settingsMonitor;
    private readonly ILogger<OidcSessionService> _logger;

    public OidcSessionService(
        AppDbContext db,
        IOptionsMonitor<OidcAuthSettings> settingsMonitor,
        ILogger<OidcSessionService> logger)
    {
        _db = db;
        _settingsMonitor = settingsMonitor;
        _logger = logger;
    }

    private OidcAuthSettings Settings => _settingsMonitor.CurrentValue;

    public static string GenerateRandomToken(int byteLength = 32)
    {
        var bytes = RandomNumberGenerator.GetBytes(byteLength);
        return Base64UrlEncode(bytes);
    }

    public static string ComputeSha256Hex(string input)
    {
        var bytes = SHA256.HashData(Encoding.UTF8.GetBytes(input));
        return Convert.ToHexString(bytes).ToLowerInvariant();
    }

    public static string ComputePkceChallenge(string codeVerifier)
    {
        var hash = SHA256.HashData(Encoding.ASCII.GetBytes(codeVerifier));
        return Base64UrlEncode(hash);
    }

    public static string Base64UrlEncode(byte[] data)
    {
        return Convert.ToBase64String(data)
            .TrimEnd('=')
            .Replace('+', '-')
            .Replace('/', '_');
    }

    public static bool FixedTimeEquals(string? a, string? b)
    {
        if (string.IsNullOrEmpty(a) || string.IsNullOrEmpty(b)) return false;
        var aBytes = Encoding.UTF8.GetBytes(a);
        var bBytes = Encoding.UTF8.GetBytes(b);
        return CryptographicOperations.FixedTimeEquals(aBytes, bBytes);
    }

    public static string SanitizeReturnUrl(string? returnUrl)
    {
        if (string.IsNullOrWhiteSpace(returnUrl)) return "/";
        var trimmed = returnUrl.Trim();
        if (trimmed.Length > 512) return "/";
        if (!trimmed.StartsWith("/", StringComparison.Ordinal)) return "/";
        if (trimmed.StartsWith("//", StringComparison.Ordinal) || trimmed.StartsWith("/\\", StringComparison.Ordinal)) return "/";
        if (trimmed.Any(c => char.IsControl(c) || c == '\\')) return "/";
        return trimmed;
    }

    public async Task<CreatedWebFlow?> CreateWebFlowAsync(string? returnUrl, CancellationToken ct = default)
    {
        var now = DateTime.UtcNow;
        await PruneExpiredFlowsAsync(now, ct);

        var activeCount = await _db.OidcAuthFlows
            .CountAsync(f => f.ConsumedAtUtc == null && f.ExpiresAtUtc > now, ct);
        if (activeCount >= Settings.MaxInFlightFlows)
        {
            _logger.LogWarning("Rejected Web OIDC flow creation: max in-flight flows ({Max}) reached.", Settings.MaxInFlightFlows);
            return null;
        }

        var state = GenerateRandomToken(32);
        var nonce = GenerateRandomToken(32);
        var codeVerifier = GenerateRandomToken(48); // 64 base64url chars
        var codeChallenge = ComputePkceChallenge(codeVerifier);
        var flowCookie = GenerateRandomToken(32);
        var safeReturnUrl = SanitizeReturnUrl(returnUrl);

        _db.OidcAuthFlows.Add(new OidcAuthFlow
        {
            State = state,
            FlowType = "web",
            FlowCookieHash = ComputeSha256Hex(flowCookie),
            Nonce = nonce,
            CodeChallenge = codeChallenge,
            CodeVerifier = codeVerifier,
            ReturnUrl = safeReturnUrl,
            StartedAtUtc = now,
            ExpiresAtUtc = now.AddSeconds(Settings.FlowLifetimeSeconds)
        });

        await _db.SaveChangesAsync(ct);
        return new CreatedWebFlow(state, nonce, codeChallenge, flowCookie);
    }

    public async Task<CreatedAndroidFlow?> CreateAndroidFlowAsync(string codeChallenge, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(codeChallenge) || !PkceChallengeRegex.IsMatch(codeChallenge))
        {
            return null;
        }

        var now = DateTime.UtcNow;
        await PruneExpiredFlowsAsync(now, ct);

        var activeCount = await _db.OidcAuthFlows
            .CountAsync(f => f.ConsumedAtUtc == null && f.ExpiresAtUtc > now, ct);
        if (activeCount >= Settings.MaxInFlightFlows)
        {
            _logger.LogWarning("Rejected Android OIDC flow creation: max in-flight flows ({Max}) reached.", Settings.MaxInFlightFlows);
            return null;
        }

        var state = GenerateRandomToken(32);
        var nonce = GenerateRandomToken(32);
        var lifetime = Settings.FlowLifetimeSeconds;

        _db.OidcAuthFlows.Add(new OidcAuthFlow
        {
            State = state,
            FlowType = "android",
            FlowCookieHash = null,
            Nonce = nonce,
            CodeChallenge = codeChallenge,
            CodeVerifier = null,
            ReturnUrl = null,
            StartedAtUtc = now,
            ExpiresAtUtc = now.AddSeconds(lifetime)
        });

        await _db.SaveChangesAsync(ct);
        return new CreatedAndroidFlow(state, nonce, lifetime);
    }

    public async Task<OidcAuthFlow?> ConsumeWebFlowAsync(string state, string flowCookie, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(state) || string.IsNullOrWhiteSpace(flowCookie))
            return null;

        var now = DateTime.UtcNow;
        var cookieHash = ComputeSha256Hex(flowCookie);

        // Single atomic conditional UPDATE prevents concurrent callback replay.
        var affected = await _db.OidcAuthFlows
            .Where(f => f.State == state
                        && f.FlowType == "web"
                        && f.FlowCookieHash == cookieHash
                        && f.ConsumedAtUtc == null
                        && f.ExpiresAtUtc > now)
            .ExecuteUpdateAsync(s => s.SetProperty(f => f.ConsumedAtUtc, now), ct);

        if (affected != 1)
            return null;

        return await _db.OidcAuthFlows.AsNoTracking().FirstOrDefaultAsync(f => f.State == state, ct);
    }

    public async Task<OidcAuthFlow?> ConsumeAndroidFlowAsync(string state, string codeVerifier, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(state) || string.IsNullOrWhiteSpace(codeVerifier))
            return null;

        if (!PkceVerifierRegex.IsMatch(codeVerifier))
            return null;

        var now = DateTime.UtcNow;
        var expectedChallenge = ComputePkceChallenge(codeVerifier);

        // Single atomic conditional UPDATE verifies state + PKCE challenge and consumes the flow once.
        var affected = await _db.OidcAuthFlows
            .Where(f => f.State == state
                        && f.FlowType == "android"
                        && f.CodeChallenge == expectedChallenge
                        && f.ConsumedAtUtc == null
                        && f.ExpiresAtUtc > now)
            .ExecuteUpdateAsync(s => s.SetProperty(f => f.ConsumedAtUtc, now), ct);

        if (affected != 1)
            return null;

        return await _db.OidcAuthFlows.AsNoTracking().FirstOrDefaultAsync(f => f.State == state, ct);
    }

    public async Task<SessionCreationResult> CreateSessionAsync(
        string clientType,
        User localUser,
        string sub,
        string issuer,
        string? idpSid,
        DateTime idTokenIatUtc,
        DateTime? authTimeUtc,
        CancellationToken ct = default)
    {
        var normalizedType = string.Equals(clientType, "android", StringComparison.OrdinalIgnoreCase)
            ? "android"
            : "web";

        var normalizedIssuer = issuer.Trim().TrimEnd('/');
        var normalizedSub = sub.Trim();
        var normalizedSid = string.IsNullOrWhiteSpace(idpSid) ? null : idpSid.Trim();

        for (var attempt = 0; attempt < 3; attempt++)
        {
            await using var tx = _db.Database.IsNpgsql()
                ? await _db.Database.BeginTransactionAsync(IsolationLevel.Serializable, ct)
                : await _db.Database.BeginTransactionAsync(ct);

            try
            {
                var now = DateTime.UtcNow;

                if (normalizedSid != null)
                {
                    var sidTombstoned = await _db.OidcRevocations.AsNoTracking()
                        .AnyAsync(r => r.Scope == "sid" && r.Target == normalizedSid && r.ExpiresAtUtc > now, ct);
                    if (sidTombstoned)
                    {
                        await tx.RollbackAsync(ct);
                        return new SessionCreationResult(SessionCreationStatus.BlockedByTombstone);
                    }
                }

                var subTombstone = await _db.OidcRevocations.AsNoTracking()
                    .FirstOrDefaultAsync(r => r.Scope == "sub" && r.Target == normalizedSub && r.ExpiresAtUtc > now, ct);
                if (subTombstone != null && subTombstone.RevokedAtUtc >= idTokenIatUtc)
                {
                    await tx.RollbackAsync(ct);
                    return new SessionCreationResult(SessionCreationStatus.BlockedByTombstone);
                }

                var rawToken = GenerateRandomToken(32);
                var sessionHash = ComputeSha256Hex(rawToken);
                var csrfToken = normalizedType == "web" ? GenerateRandomToken(32) : null;

                var idleMinutes = normalizedType == "android"
                    ? Settings.AndroidSessionIdleMinutes
                    : Settings.WebSessionIdleMinutes;
                var absMinutes = normalizedType == "android"
                    ? Settings.AndroidSessionAbsoluteMinutes
                    : Settings.WebSessionAbsoluteMinutes;

                var session = new OidcSession
                {
                    SessionIdHash = sessionHash,
                    ClientType = normalizedType,
                    LocalUserId = localUser.Id,
                    Username = localUser.Username,
                    Sub = normalizedSub,
                    Issuer = normalizedIssuer,
                    IdpSid = normalizedSid,
                    CsrfToken = csrfToken,
                    AuthTimeUtc = authTimeUtc,
                    IdTokenIatUtc = idTokenIatUtc,
                    IssuedAtUtc = now,
                    LastSeenAtUtc = now,
                    ExpiresAtUtc = now.AddMinutes(idleMinutes),
                    AbsoluteExpiresAtUtc = now.AddMinutes(absMinutes)
                };

                _db.OidcSessions.Add(session);
                await _db.SaveChangesAsync(ct);
                await tx.CommitAsync(ct);

                return new SessionCreationResult(
                    SessionCreationStatus.Created,
                    new CreatedOidcSession(rawToken, session));
            }
            catch (Exception ex) when (IsSerializationFailure(ex) && attempt < 2)
            {
                await tx.RollbackAsync(ct);
                _db.ChangeTracker.Clear();
            }
        }

        throw new InvalidOperationException("Failed to create OIDC session due to repeated serialization conflicts.");
    }

    public async Task<OidcSession?> ValidateAndTouchSessionAsync(
        string rawToken,
        string? expectedClientType = null,
        CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(rawToken))
            return null;

        var hash = ComputeSha256Hex(rawToken);
        return await ValidateSessionInternalAsync(hash, expectedClientType, allowTouch: true, ct);
    }

    public async Task<OidcSession?> ValidateSessionByHashAsync(string sessionIdHash, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(sessionIdHash))
            return null;

        return await ValidateSessionInternalAsync(sessionIdHash, expectedClientType: null, allowTouch: false, ct);
    }

    private async Task<OidcSession?> ValidateSessionInternalAsync(
        string sessionIdHash,
        string? expectedClientType,
        bool allowTouch,
        CancellationToken ct)
    {
        var now = DateTime.UtcNow;
        var session = await _db.OidcSessions.AsNoTracking()
            .FirstOrDefaultAsync(s => s.SessionIdHash == sessionIdHash, ct);

        if (session == null) return null;
        if (session.RevokedAtUtc.HasValue) return null;
        if (session.ExpiresAtUtc <= now || session.AbsoluteExpiresAtUtc <= now) return null;

        if (!string.IsNullOrEmpty(expectedClientType) &&
            !string.Equals(session.ClientType, expectedClientType, StringComparison.Ordinal))
        {
            return null;
        }

        // Bind session strictly to current Authority and AllowedSubs allowlist.
        if (!string.Equals(session.Issuer, Settings.NormalizedAuthority, StringComparison.Ordinal))
        {
            return null;
        }
        if (!Settings.IsSubAllowed(session.Sub))
        {
            return null;
        }

        // Enforce active sid/sub tombstones as defense-in-depth.
        if (!string.IsNullOrEmpty(session.IdpSid))
        {
            var sidTombstoned = await _db.OidcRevocations.AsNoTracking()
                .AnyAsync(r => r.Scope == "sid" && r.Target == session.IdpSid && r.ExpiresAtUtc > now, ct);
            if (sidTombstoned) return null;
        }

        var subTombstone = await _db.OidcRevocations.AsNoTracking()
            .FirstOrDefaultAsync(r => r.Scope == "sub" && r.Target == session.Sub && r.ExpiresAtUtc > now, ct);
        if (subTombstone != null && subTombstone.RevokedAtUtc >= session.IdTokenIatUtc)
        {
            return null;
        }

        if (allowTouch && (now - session.LastSeenAtUtc).TotalSeconds >= Settings.TouchIntervalSeconds)
        {
            var idleMinutes = string.Equals(session.ClientType, "android", StringComparison.Ordinal)
                ? Settings.AndroidSessionIdleMinutes
                : Settings.WebSessionIdleMinutes;
            var candidateExp = now.AddMinutes(idleMinutes);
            var newExp = candidateExp < session.AbsoluteExpiresAtUtc ? candidateExp : session.AbsoluteExpiresAtUtc;

            // Conditional UPDATE guarantees a concurrently revoked session is NEVER resurrected.
            var updated = await _db.OidcSessions
                .Where(s => s.SessionIdHash == sessionIdHash
                            && s.RevokedAtUtc == null
                            && s.ExpiresAtUtc > now
                            && s.AbsoluteExpiresAtUtc > now)
                .ExecuteUpdateAsync(u => u
                    .SetProperty(s => s.LastSeenAtUtc, now)
                    .SetProperty(s => s.ExpiresAtUtc, newExp), ct);

            if (updated == 0)
            {
                return null;
            }

            session.LastSeenAtUtc = now;
            session.ExpiresAtUtc = newExp;
        }

        return session;
    }

    public async Task<OidcSession?> RefreshAndroidSessionAsync(string rawToken, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(rawToken))
            return null;

        var hash = ComputeSha256Hex(rawToken);
        var session = await ValidateSessionInternalAsync(hash, expectedClientType: "android", allowTouch: false, ct);
        if (session == null) return null;

        var now = DateTime.UtcNow;
        var candidateExp = now.AddMinutes(Settings.AndroidSessionIdleMinutes);
        var newExp = candidateExp < session.AbsoluteExpiresAtUtc ? candidateExp : session.AbsoluteExpiresAtUtc;

        var updated = await _db.OidcSessions
            .Where(s => s.SessionIdHash == hash
                        && s.ClientType == "android"
                        && s.RevokedAtUtc == null
                        && s.ExpiresAtUtc > now
                        && s.AbsoluteExpiresAtUtc > now)
            .ExecuteUpdateAsync(u => u
                .SetProperty(s => s.LastSeenAtUtc, now)
                .SetProperty(s => s.ExpiresAtUtc, newExp), ct);

        if (updated == 0)
            return null;

        session.LastSeenAtUtc = now;
        session.ExpiresAtUtc = newExp;
        return session;
    }

    public Task<bool> RevokeSessionByRawTokenAsync(string rawToken, string reason, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(rawToken)) return Task.FromResult(false);
        return RevokeSessionByHashAsync(ComputeSha256Hex(rawToken), reason, ct);
    }

    public async Task<bool> RevokeSessionByHashAsync(string sessionIdHash, string reason, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(sessionIdHash)) return false;
        var now = DateTime.UtcNow;
        var affected = await _db.OidcSessions
            .Where(s => s.SessionIdHash == sessionIdHash && s.RevokedAtUtc == null)
            .ExecuteUpdateAsync(u => u
                .SetProperty(s => s.RevokedAtUtc, now)
                .SetProperty(s => s.RevokeReason, reason), ct);
        return affected > 0;
    }

    public async Task<BackchannelLogoutStatus> ProcessBackchannelLogoutAsync(
        string jti,
        DateTime jtiExpiresAtUtc,
        string? sub,
        string? sid,
        DateTime logoutIatUtc,
        CancellationToken ct = default)
    {
        var normalizedJti = jti.Trim();
        var normalizedSub = string.IsNullOrWhiteSpace(sub) ? null : sub.Trim();
        var normalizedSid = string.IsNullOrWhiteSpace(sid) ? null : sid.Trim();

        for (var attempt = 0; attempt < 3; attempt++)
        {
            await using var tx = _db.Database.IsNpgsql()
                ? await _db.Database.BeginTransactionAsync(IsolationLevel.Serializable, ct)
                : await _db.Database.BeginTransactionAsync(ct);

            try
            {
                var now = DateTime.UtcNow;
                var jtiExpiry = jtiExpiresAtUtc > now.AddMinutes(10)
                    ? jtiExpiresAtUtc
                    : now.AddMinutes(10);

                // 1. Record jti inside the same ACID transaction so DB failures never poison retries.
                var alreadySeen = await _db.OidcRevokedJtis.AsNoTracking()
                    .AnyAsync(x => x.Jti == normalizedJti, ct);
                if (alreadySeen)
                {
                    await tx.RollbackAsync(ct);
                    return BackchannelLogoutStatus.Replay;
                }

                _db.OidcRevokedJtis.Add(new OidcRevokedJti
                {
                    Jti = normalizedJti,
                    ExpiresAtUtc = jtiExpiry,
                    CreatedAtUtc = now
                });

                try
                {
                    await _db.SaveChangesAsync(ct);
                }
                catch (DbUpdateException ex) when (IsUniqueConstraintViolation(ex))
                {
                    await tx.RollbackAsync(ct);
                    _db.ChangeTracker.Clear();
                    return BackchannelLogoutStatus.Replay;
                }

                // 2. Write tombstone and revoke matching active sessions atomically.
                var tombstoneExpiry = now.AddMinutes(Math.Max(Settings.RevocationTombstoneMinutes, Settings.FlowLifetimeSeconds / 60 + 15));

                if (normalizedSid != null)
                {
                    await UpsertTombstoneAsync("sid", normalizedSid, now, tombstoneExpiry, ct);

                    var query = _db.OidcSessions
                        .Where(s => s.RevokedAtUtc == null && s.IdpSid == normalizedSid);
                    if (normalizedSub != null)
                    {
                        query = query.Where(s => s.Sub == normalizedSub);
                    }

                    await query.ExecuteUpdateAsync(u => u
                        .SetProperty(s => s.RevokedAtUtc, now)
                        .SetProperty(s => s.RevokeReason, "bcl_sid"), ct);
                }
                else if (normalizedSub != null)
                {
                    var cutoff = logoutIatUtc > now ? logoutIatUtc : now;
                    await UpsertTombstoneAsync("sub", normalizedSub, cutoff, tombstoneExpiry, ct);

                    await _db.OidcSessions
                        .Where(s => s.RevokedAtUtc == null && s.Sub == normalizedSub)
                        .ExecuteUpdateAsync(u => u
                            .SetProperty(s => s.RevokedAtUtc, now)
                            .SetProperty(s => s.RevokeReason, "bcl_sub"), ct);
                }

                await _db.SaveChangesAsync(ct);
                await tx.CommitAsync(ct);
                return BackchannelLogoutStatus.Succeeded;
            }
            catch (Exception ex) when (IsSerializationFailure(ex) && attempt < 2)
            {
                await tx.RollbackAsync(ct);
                _db.ChangeTracker.Clear();
            }
            catch
            {
                await tx.RollbackAsync(ct);
                _db.ChangeTracker.Clear();
                throw;
            }
        }

        throw new InvalidOperationException("Failed to process backchannel logout due to repeated serialization conflicts.");
    }

    private async Task UpsertTombstoneAsync(string scope, string target, DateTime revokedAtUtc, DateTime expiresAtUtc, CancellationToken ct)
    {
        var existing = await _db.OidcRevocations
            .FirstOrDefaultAsync(r => r.Scope == scope && r.Target == target, ct);

        if (existing == null)
        {
            _db.OidcRevocations.Add(new OidcRevocation
            {
                Scope = scope,
                Target = target,
                RevokedAtUtc = revokedAtUtc,
                ExpiresAtUtc = expiresAtUtc
            });
        }
        else
        {
            if (revokedAtUtc > existing.RevokedAtUtc) existing.RevokedAtUtc = revokedAtUtc;
            if (expiresAtUtc > existing.ExpiresAtUtc) existing.ExpiresAtUtc = expiresAtUtc;
        }
    }

    private async Task PruneExpiredFlowsAsync(DateTime now, CancellationToken ct)
    {
        var cutoff = now.AddMinutes(-10);
        await _db.OidcAuthFlows
            .Where(f => f.ExpiresAtUtc <= now || (f.ConsumedAtUtc != null && f.ConsumedAtUtc <= cutoff))
            .ExecuteDeleteAsync(ct);
    }

    public async Task<int> CleanupExpiredAsync(CancellationToken ct = default)
    {
        var now = DateTime.UtcNow;
        var total = 0;

        total += await _db.OidcAuthFlows
            .Where(f => f.ExpiresAtUtc <= now || (f.ConsumedAtUtc != null && f.ConsumedAtUtc <= now.AddMinutes(-10)))
            .ExecuteDeleteAsync(ct);

        total += await _db.OidcSessions
            .Where(s => s.ExpiresAtUtc <= now || s.AbsoluteExpiresAtUtc <= now || (s.RevokedAtUtc != null && s.RevokedAtUtc <= now.AddDays(-7)))
            .ExecuteDeleteAsync(ct);

        total += await _db.OidcRevokedJtis
            .Where(j => j.ExpiresAtUtc <= now)
            .ExecuteDeleteAsync(ct);

        total += await _db.OidcRevocations
            .Where(r => r.ExpiresAtUtc <= now)
            .ExecuteDeleteAsync(ct);

        return total;
    }

    internal static bool IsSerializationFailure(Exception ex)
    {
        var current = ex;
        while (current != null)
        {
            if (current is PostgresException pg && pg.SqlState == PostgresErrorCodes.SerializationFailure)
                return true;
            if (current is AggregateException agg && agg.InnerExceptions.Any(IsSerializationFailure))
                return true;
            current = current.InnerException;
        }
        return false;
    }

    private static bool IsUniqueConstraintViolation(DbUpdateException ex)
    {
        var current = (Exception)ex;
        while (current != null)
        {
            if (current is PostgresException pg && pg.SqlState == PostgresErrorCodes.UniqueViolation)
                return true;
            current = current.InnerException;
        }

        var msg = ex.InnerException?.Message ?? ex.Message;
        return msg.Contains("UNIQUE constraint failed", StringComparison.OrdinalIgnoreCase)
            || msg.Contains("duplicate key value violates unique constraint", StringComparison.OrdinalIgnoreCase);
    }
}

public sealed class OidcCleanupHostedService : BackgroundService
{
    private readonly IServiceScopeFactory _scopeFactory;
    private readonly ILogger<OidcCleanupHostedService> _logger;

    public OidcCleanupHostedService(IServiceScopeFactory scopeFactory, ILogger<OidcCleanupHostedService> logger)
    {
        _scopeFactory = scopeFactory;
        _logger = logger;
    }

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromMinutes(15));
        while (!stoppingToken.IsCancellationRequested)
        {
            try
            {
                await timer.WaitForNextTickAsync(stoppingToken);
                using var scope = _scopeFactory.CreateScope();
                var service = scope.ServiceProvider.GetRequiredService<IOidcSessionService>();
                var deleted = await service.CleanupExpiredAsync(stoppingToken);
                if (deleted > 0)
                {
                    _logger.LogInformation("OIDC cleanup removed {Count} expired records.", deleted);
                }
            }
            catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested)
            {
                break;
            }
            catch (Exception ex)
            {
                _logger.LogWarning(ex, "OIDC periodic cleanup failed.");
            }
        }
    }
}
