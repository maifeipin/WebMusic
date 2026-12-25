using System.Security.Cryptography;
using System.Text.Json;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.Extensions.Options;
using WebMusic.Backend.Common;

namespace WebMusic.Backend.Services;

public sealed record StreamTicketGrant(string Ticket, DateTime ExpiresAtUtc);

public sealed record ValidatedStreamTicket(int MediaFileId, int UserId, bool IsAdmin);

public interface IStreamTicketService
{
    StreamTicketGrant IssueTicket(int mediaFileId, int userId, bool isAdmin, string? oidcSessionHash);
    Task<ValidatedStreamTicket?> ValidateTicketAsync(string ticket, int expectedMediaFileId, CancellationToken ct = default);
}

/// <summary>
/// Issues short-lived, single-resource signed stream tickets for players that cannot attach
/// Authorization headers (e.g. Android LibVLC fallback or external video players).
/// Tickets minted from an OIDC session remain bound to that session's live unrevoked state.
/// </summary>
public sealed class StreamTicketService : IStreamTicketService
{
    private sealed record Payload(
        int MediaFileId,
        int UserId,
        bool IsAdmin,
        string? OidcSessionHash,
        long ExpiresAtUnix);

    private readonly IDataProtector _protector;
    private readonly IOidcSessionService _sessionService;
    private readonly IOptionsMonitor<OidcAuthSettings> _settingsMonitor;

    public StreamTicketService(
        IDataProtectionProvider dataProtectionProvider,
        IOidcSessionService sessionService,
        IOptionsMonitor<OidcAuthSettings> settingsMonitor)
    {
        _protector = dataProtectionProvider.CreateProtector("WebMusic.MediaStreamTicket.v1");
        _sessionService = sessionService;
        _settingsMonitor = settingsMonitor;
    }

    public StreamTicketGrant IssueTicket(int mediaFileId, int userId, bool isAdmin, string? oidcSessionHash)
    {
        var lifetimeMinutes = Math.Clamp(_settingsMonitor.CurrentValue.StreamTicketLifetimeMinutes, 5, 480);
        var expiresAt = DateTime.UtcNow.AddMinutes(lifetimeMinutes);
        var payload = new Payload(
            mediaFileId,
            userId,
            isAdmin,
            string.IsNullOrWhiteSpace(oidcSessionHash) ? null : oidcSessionHash,
            new DateTimeOffset(expiresAt).ToUnixTimeSeconds());

        var ticket = _protector.Protect(JsonSerializer.Serialize(payload));
        return new StreamTicketGrant(ticket, expiresAt);
    }

    public async Task<ValidatedStreamTicket?> ValidateTicketAsync(string ticket, int expectedMediaFileId, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(ticket))
            return null;

        Payload? payload;
        try
        {
            var raw = _protector.Unprotect(ticket);
            payload = JsonSerializer.Deserialize<Payload>(raw);
        }
        catch (Exception ex) when (ex is CryptographicException or JsonException)
        {
            return null;
        }

        if (payload == null)
            return null;

        if (payload.MediaFileId != expectedMediaFileId)
            return null;

        if (DateTimeOffset.UtcNow.ToUnixTimeSeconds() > payload.ExpiresAtUnix)
            return null;

        // If bound to an OIDC session (or OIDC is active without legacy JWT), verify the session is still live.
        var settings = _settingsMonitor.CurrentValue;
        if (!string.IsNullOrEmpty(payload.OidcSessionHash))
        {
            var session = await _sessionService.ValidateSessionByHashAsync(payload.OidcSessionHash, ct);
            if (session == null)
                return null;
        }
        else if (settings.Enabled && !settings.EffectiveLegacyJwtEnabled)
        {
            return null;
        }

        return new ValidatedStreamTicket(payload.MediaFileId, payload.UserId, payload.IsAdmin);
    }
}
