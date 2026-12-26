using Microsoft.Extensions.Options;
using WebMusic.Backend.Common;
using WebMusic.Backend.Services;

namespace WebMusic.Backend.Middleware;

/// <summary>
/// Enforces Origin/Referer and session-bound X-CSRF-Token protection for state-changing requests.
/// - Web cookie sessions: require matching Origin (or Referer when Origin absent; fail-closed if both absent)
///   AND valid X-CSRF-Token header.
/// - Bearer sessions (Android/Worker): reject cross-origin browser requests carrying an untrusted Origin.
/// - Back-Channel Logout &amp; Android PKCE endpoints are handled explicitly (rejecting cookies / bad origins).
/// </summary>
public sealed class OidcCsrfMiddleware
{
    private readonly RequestDelegate _next;
    private readonly IOptionsMonitor<OidcAuthSettings> _settingsMonitor;

    public OidcCsrfMiddleware(RequestDelegate next, IOptionsMonitor<OidcAuthSettings> settingsMonitor)
    {
        _next = next;
        _settingsMonitor = settingsMonitor;
    }

    public async Task InvokeAsync(HttpContext context)
    {
        // Always surface 503 storage-unavailable from OidcSessionAuthenticationHandler BEFORE
        // safe-method short-circuiting or [AllowAnonymous] controllers (e.g. /api/media/stream, /api/files/download)
        // can convert an auth-store outage into a misleading 401.
        if (context.Items.ContainsKey(WebMusicAuthSchemes.ItemAuthStoreUnavailable))
        {
            context.Response.StatusCode = StatusCodes.Status503ServiceUnavailable;
            context.Response.Headers["Cache-Control"] = "no-store";
            await context.Response.WriteAsJsonAsync(new
            {
                error = "auth_storage_unavailable",
                message = "Authentication storage is temporarily unavailable. Please retry."
            });
            return;
        }

        var settings = _settingsMonitor.CurrentValue;
        if (!settings.Enabled || IsSafeMethod(context.Request.Method))
        {
            await _next(context);
            return;
        }

        var path = NormalizePath(context.Request.Path.Value);

        // Back-Channel Logout is OP-to-RP server call protected by Logout Token JWT + Nginx IP allowlist.
        if (string.Equals(path, "/api/auth/oidc/backchannel-logout", StringComparison.OrdinalIgnoreCase))
        {
            await _next(context);
            return;
        }

        // Android PKCE & TV device-code start/poll endpoints enforce their own strict checks in AuthController
        // (no Cookie, no Authorization, Origin absent or PublicOrigin).
        if (string.Equals(path, "/api/auth/oidc/android/start", StringComparison.OrdinalIgnoreCase) ||
            string.Equals(path, "/api/auth/oidc/android/exchange", StringComparison.OrdinalIgnoreCase) ||
            string.Equals(path, "/api/auth/device/start", StringComparison.OrdinalIgnoreCase) ||
            string.Equals(path, "/api/auth/device/poll", StringComparison.OrdinalIgnoreCase))
        {
            await _next(context);
            return;
        }

        var allowedOrigins = settings.GetAllowedOriginSet();
        var authType = context.User.FindFirst(WebMusicAuthSchemes.ClaimAuthType)?.Value;
        var hasSessionCookie = context.Request.Cookies.ContainsKey(settings.EffectiveCookieName);

        // If the request is authenticated via Web OIDC session cookie OR carries the session cookie:
        if (string.Equals(authType, "oidc_web", StringComparison.Ordinal) || hasSessionCookie)
        {
            if (!IsTrustedOriginOrReferer(context.Request, allowedOrigins))
            {
                context.Response.StatusCode = StatusCodes.Status403Forbidden;
                await context.Response.WriteAsJsonAsync(new { message = "Forbidden: invalid or missing origin." });
                return;
            }

            if (string.Equals(authType, "oidc_web", StringComparison.Ordinal))
            {
                var expectedCsrf = context.User.FindFirst(WebMusicAuthSchemes.ClaimCsrfToken)?.Value;
                var providedCsrf = context.Request.Headers["X-CSRF-Token"].FirstOrDefault();
                if (!OidcSessionService.FixedTimeEquals(expectedCsrf, providedCsrf))
                {
                    context.Response.StatusCode = StatusCodes.Status403Forbidden;
                    await context.Response.WriteAsJsonAsync(new { message = "Forbidden: invalid or missing CSRF token." });
                    return;
                }
            }
        }
        else
        {
            // Non-cookie requests (Android Bearer, Worker JWT, or anonymous public share unlock):
            // If a browser Origin header is present, it MUST be in the allowed origins set.
            var originHeader = context.Request.Headers["Origin"].FirstOrDefault();
            if (!string.IsNullOrWhiteSpace(originHeader) && !IsOriginAllowed(originHeader, allowedOrigins))
            {
                context.Response.StatusCode = StatusCodes.Status403Forbidden;
                await context.Response.WriteAsJsonAsync(new { message = "Forbidden: cross-origin request rejected." });
                return;
            }
        }

        await _next(context);
    }

    private static bool IsSafeMethod(string method) =>
        HttpMethods.IsGet(method) || HttpMethods.IsHead(method) || HttpMethods.IsOptions(method) || HttpMethods.IsTrace(method);

    private static string NormalizePath(string? rawPath)
    {
        if (string.IsNullOrEmpty(rawPath)) return "/";
        return rawPath.Length > 1 ? rawPath.TrimEnd('/') : rawPath;
    }

    private static bool IsTrustedOriginOrReferer(HttpRequest request, HashSet<string> allowedOrigins)
    {
        var origin = request.Headers["Origin"].FirstOrDefault();
        if (!string.IsNullOrWhiteSpace(origin))
        {
            return IsOriginAllowed(origin, allowedOrigins);
        }

        var referer = request.Headers["Referer"].FirstOrDefault();
        if (!string.IsNullOrWhiteSpace(referer) && Uri.TryCreate(referer, UriKind.Absolute, out var refUri))
        {
            var refOrigin = refUri.GetLeftPart(UriPartial.Authority).TrimEnd('/');
            return allowedOrigins.Contains(refOrigin);
        }

        // Fail closed when both Origin and Referer are missing.
        return false;
    }

    private static bool IsOriginAllowed(string origin, HashSet<string> allowedOrigins)
    {
        var trimmed = origin.Trim().TrimEnd('/');
        if (string.Equals(trimmed, "null", StringComparison.OrdinalIgnoreCase))
            return false;
        return allowedOrigins.Contains(trimmed);
    }
}
