using System.Security.Claims;
using System.Text.Encodings.Web;
using Microsoft.AspNetCore.Authentication;
using Microsoft.Extensions.Options;
using WebMusic.Backend.Common;

namespace WebMusic.Backend.Services;

public static class WebMusicAuthSchemes
{
    public const string Smart = "SmartAuth";
    public const string OidcSession = "OidcSession";
    public const string WorkerJwt = "WorkerJwt";
    public const string WorkerOnlyPolicy = "WorkerOnly";

    public const string ClaimAuthType = "auth_type";
    public const string ClaimSessionHash = "oidc_session_hash";
    public const string ClaimCsrfToken = "oidc_csrf";
    public const string ClaimOidcSub = "oidc_sub";
    public const string ClaimSessionExpiresAt = "oidc_session_exp";
    public const string ItemAuthStoreUnavailable = "WebMusic.OidcAuthStoreUnavailable";
}

/// <summary>
/// Authenticates server-side revocable OIDC sessions from either:
/// 1) Web __Host- HttpOnly cookie (ClientType = "web")
/// 2) Android opaque Authorization: Bearer token (ClientType = "android")
/// </summary>
public sealed class OidcSessionAuthenticationHandler : AuthenticationHandler<AuthenticationSchemeOptions>
{
    private readonly IOidcSessionService _sessionService;
    private readonly IOptionsMonitor<OidcAuthSettings> _settingsMonitor;

    public OidcSessionAuthenticationHandler(
        IOptionsMonitor<AuthenticationSchemeOptions> options,
        ILoggerFactory logger,
        UrlEncoder encoder,
        IOidcSessionService sessionService,
        IOptionsMonitor<OidcAuthSettings> settingsMonitor)
        : base(options, logger, encoder)
    {
        _sessionService = sessionService;
        _settingsMonitor = settingsMonitor;
    }

    protected override async Task<AuthenticateResult> HandleAuthenticateAsync()
    {
        var settings = _settingsMonitor.CurrentValue;
        if (!settings.Enabled)
        {
            return AuthenticateResult.NoResult();
        }

        var hasCookie = Request.Cookies.TryGetValue(settings.EffectiveCookieName, out var cookieToken)
                        && !string.IsNullOrWhiteSpace(cookieToken);

        string? bearerToken = null;
        if (Request.Headers.TryGetValue("Authorization", out var authValues))
        {
            var rawAuth = authValues.ToString();
            if (rawAuth.StartsWith("Bearer ", StringComparison.OrdinalIgnoreCase))
            {
                var candidate = rawAuth.Substring("Bearer ".Length).Trim();
                // Opaque session tokens never contain dots (JWTs always have 2 dots).
                if (!string.IsNullOrWhiteSpace(candidate) && !candidate.Contains('.'))
                {
                    bearerToken = candidate;
                }
            }
        }

        var hasBearer = !string.IsNullOrWhiteSpace(bearerToken);

        // Reject ambiguous requests carrying both a Web session cookie and an Android Bearer token.
        if (hasCookie && hasBearer)
        {
            return AuthenticateResult.Fail("Ambiguous authentication credentials.");
        }

        if (!hasCookie && !hasBearer)
        {
            return AuthenticateResult.NoResult();
        }

        var rawToken = hasBearer ? bearerToken! : cookieToken!;
        var expectedType = hasBearer ? "android" : "web";

        Models.OidcSession? session;
        try
        {
            session = await _sessionService.ValidateAndTouchSessionAsync(rawToken, expectedType, Context.RequestAborted);
        }
        catch (Exception ex)
        {
            Logger.LogError(ex, "Failed to validate OIDC session.");
            Context.Items[WebMusicAuthSchemes.ItemAuthStoreUnavailable] = true;
            return AuthenticateResult.Fail("Session validation unavailable.");
        }

        if (session == null)
        {
            return AuthenticateResult.Fail("Invalid or expired session.");
        }

        var claims = new List<Claim>
        {
            new Claim("sub", session.LocalUserId.ToString()),
            new Claim(ClaimTypes.NameIdentifier, session.LocalUserId.ToString()),
            new Claim("name", session.Username),
            new Claim(ClaimTypes.Name, session.Username),
            new Claim(ClaimTypes.Role, "Admin"),
            new Claim(WebMusicAuthSchemes.ClaimAuthType, expectedType == "android" ? "oidc_android" : "oidc_web"),
            new Claim(WebMusicAuthSchemes.ClaimSessionHash, session.SessionIdHash),
            new Claim(WebMusicAuthSchemes.ClaimOidcSub, session.Sub),
            new Claim(WebMusicAuthSchemes.ClaimSessionExpiresAt, new DateTimeOffset(session.ExpiresAtUtc).ToUnixTimeSeconds().ToString())
        };

        if (!string.IsNullOrEmpty(session.CsrfToken))
        {
            claims.Add(new Claim(WebMusicAuthSchemes.ClaimCsrfToken, session.CsrfToken));
        }

        var identity = new ClaimsIdentity(claims, Scheme.Name, ClaimTypes.Name, ClaimTypes.Role);
        var principal = new ClaimsPrincipal(identity);
        var ticket = new AuthenticationTicket(principal, Scheme.Name);
        return AuthenticateResult.Success(ticket);
    }

    protected override async Task HandleChallengeAsync(AuthenticationProperties properties)
    {
        if (Context.Items.ContainsKey(WebMusicAuthSchemes.ItemAuthStoreUnavailable))
        {
            Response.StatusCode = StatusCodes.Status503ServiceUnavailable;
            Response.Headers["Cache-Control"] = "no-store";
            await Response.WriteAsJsonAsync(new
            {
                error = "auth_storage_unavailable",
                message = "Authentication storage is temporarily unavailable. Please retry."
            });
            return;
        }

        await base.HandleChallengeAsync(properties);
    }
}
