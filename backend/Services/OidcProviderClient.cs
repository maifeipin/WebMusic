using System.IdentityModel.Tokens.Jwt;
using System.Text.Json;
using Microsoft.Extensions.Options;
using Microsoft.IdentityModel.Protocols;
using Microsoft.IdentityModel.Protocols.OpenIdConnect;
using Microsoft.IdentityModel.Tokens;
using WebMusic.Backend.Common;

namespace WebMusic.Backend.Services;

public sealed record OidcDiscoveryEndpoints(
    string AuthorizationEndpoint,
    string TokenEndpoint,
    string? EndSessionEndpoint);

public sealed record OidcValidatedIdToken(
    string Sub,
    string Issuer,
    string? Sid,
    DateTime IatUtc,
    DateTime? AuthTimeUtc);

public sealed record OidcValidatedLogoutToken(
    string Jti,
    DateTime ExpUtc,
    DateTime IatUtc,
    string? Sub,
    string? Sid);

public interface IOidcProviderClient
{
    Task<OidcDiscoveryEndpoints> GetEndpointsAsync(CancellationToken ct = default);
    Task<string> ExchangeAuthorizationCodeAsync(string code, string codeVerifier, string redirectUri, CancellationToken ct = default);
    Task<OidcValidatedIdToken> ValidateIdTokenAsync(string idToken, string expectedNonce, CancellationToken ct = default);
    Task<OidcValidatedLogoutToken> ValidateLogoutTokenAsync(string logoutToken, CancellationToken ct = default);
}

public sealed class OidcProviderClient : IOidcProviderClient
{
    private const string BackchannelLogoutEventUri = "http://schemas.openid.net/event/backchannel-logout";
    public const string HttpClientName = "OidcProvider";

    private readonly IHttpClientFactory _httpClientFactory;
    private readonly IOptionsMonitor<OidcAuthSettings> _settingsMonitor;
    private readonly ILogger<OidcProviderClient> _logger;
    private readonly object _configLock = new();
    private string? _cachedAuthority;
    private ConfigurationManager<OpenIdConnectConfiguration>? _configManager;

    public OidcProviderClient(
        IHttpClientFactory httpClientFactory,
        IOptionsMonitor<OidcAuthSettings> settingsMonitor,
        ILogger<OidcProviderClient> logger)
    {
        _httpClientFactory = httpClientFactory;
        _settingsMonitor = settingsMonitor;
        _logger = logger;
    }

    private OidcAuthSettings Settings => _settingsMonitor.CurrentValue;

    private ConfigurationManager<OpenIdConnectConfiguration> GetConfigManager()
    {
        var authority = Settings.NormalizedAuthority;
        if (string.IsNullOrWhiteSpace(authority))
        {
            throw new InvalidOperationException("OidcAuth:Authority is not configured.");
        }

        lock (_configLock)
        {
            if (_configManager != null && string.Equals(_cachedAuthority, authority, StringComparison.Ordinal))
            {
                return _configManager;
            }

            var metadataAddress = $"{authority}/.well-known/openid-configuration";
            var httpClient = _httpClientFactory.CreateClient(HttpClientName);
            var retriever = new HttpDocumentRetriever(httpClient)
            {
                RequireHttps = authority.StartsWith("https://", StringComparison.OrdinalIgnoreCase)
            };

            _configManager = new ConfigurationManager<OpenIdConnectConfiguration>(
                metadataAddress,
                new OpenIdConnectConfigurationRetriever(),
                retriever)
            {
                RefreshInterval = TimeSpan.FromMinutes(5),
                AutomaticRefreshInterval = TimeSpan.FromHours(12)
            };
            _cachedAuthority = authority;
            return _configManager;
        }
    }

    private async Task<OpenIdConnectConfiguration> GetOpenIdConfigAsync(bool forceRefresh, CancellationToken ct)
    {
        var manager = GetConfigManager();
        if (forceRefresh)
        {
            manager.RequestRefresh();
        }
        return await manager.GetConfigurationAsync(ct);
    }

    public async Task<OidcDiscoveryEndpoints> GetEndpointsAsync(CancellationToken ct = default)
    {
        var config = await GetOpenIdConfigAsync(forceRefresh: false, ct);
        if (string.IsNullOrWhiteSpace(config.AuthorizationEndpoint) || string.IsNullOrWhiteSpace(config.TokenEndpoint))
        {
            throw new InvalidOperationException("OIDC discovery document is missing required endpoints.");
        }

        return new OidcDiscoveryEndpoints(
            config.AuthorizationEndpoint,
            config.TokenEndpoint,
            string.IsNullOrWhiteSpace(config.EndSessionEndpoint) ? null : config.EndSessionEndpoint);
    }

    public async Task<string> ExchangeAuthorizationCodeAsync(string code, string codeVerifier, string redirectUri, CancellationToken ct = default)
    {
        var endpoints = await GetEndpointsAsync(ct);
        var client = _httpClientFactory.CreateClient(HttpClientName);

        using var form = new FormUrlEncodedContent(new Dictionary<string, string>
        {
            ["grant_type"] = "authorization_code",
            ["code"] = code,
            ["redirect_uri"] = redirectUri,
            ["client_id"] = Settings.ClientId,
            ["client_secret"] = Settings.ClientSecret,
            ["code_verifier"] = codeVerifier
        });

        using var response = await client.PostAsync(endpoints.TokenEndpoint, form, ct);
        var body = await response.Content.ReadAsStringAsync(ct);
        if (!response.IsSuccessStatusCode)
        {
            _logger.LogWarning("OIDC token exchange failed with HTTP {StatusCode}.", (int)response.StatusCode);
            throw new SecurityTokenException($"OIDC token exchange failed with HTTP {(int)response.StatusCode}.");
        }

        using var doc = JsonDocument.Parse(body);
        if (!doc.RootElement.TryGetProperty("id_token", out var idTokenEl) ||
            idTokenEl.ValueKind != JsonValueKind.String ||
            string.IsNullOrWhiteSpace(idTokenEl.GetString()))
        {
            throw new SecurityTokenException("OIDC token response did not include an id_token.");
        }

        return idTokenEl.GetString()!;
    }

    public async Task<OidcValidatedIdToken> ValidateIdTokenAsync(string idToken, string expectedNonce, CancellationToken ct = default)
    {
        var jwt = await ValidateJwtSignatureAndCoreClaimsAsync(idToken, requireExp: true, ct);

        // Reject logout tokens or event tokens disguised as ID tokens.
        if (jwt.Payload.ContainsKey("events"))
        {
            throw new SecurityTokenValidationException("ID token must not contain an events claim.");
        }

        // Strict azp validation when present or multiple audiences exist.
        var audiences = jwt.Audiences.ToList();
        var azp = jwt.Payload.TryGetValue("azp", out var azpObj) ? azpObj?.ToString() : null;
        if (audiences.Count > 1 && string.IsNullOrWhiteSpace(azp))
        {
            throw new SecurityTokenValidationException("ID token with multiple audiences must specify azp.");
        }
        if (!string.IsNullOrWhiteSpace(azp) && !string.Equals(azp, Settings.ClientId, StringComparison.Ordinal))
        {
            throw new SecurityTokenValidationException("ID token azp does not match ClientId.");
        }

        // Exact constant-time nonce match.
        var nonce = jwt.Payload.TryGetValue("nonce", out var nonceObj) ? nonceObj?.ToString() : null;
        if (!OidcSessionService.FixedTimeEquals(nonce, expectedNonce))
        {
            throw new SecurityTokenValidationException("ID token nonce mismatch.");
        }

        // Require non-missing, sane iat (used in sub-revocation precedence checks).
        var iatUtc = ExtractRequiredUnixSeconds(jwt, "iat");
        var now = DateTime.UtcNow;
        var skew = TimeSpan.FromSeconds(Math.Max(30, Settings.AuthTimeSkewSeconds));
        if (iatUtc > now + skew)
        {
            throw new SecurityTokenValidationException("ID token iat is in the future.");
        }

        DateTime? authTimeUtc = null;
        if (jwt.Payload.TryGetValue("auth_time", out var authTimeObj) && authTimeObj != null)
        {
            authTimeUtc = ParseUnixSecondsOrThrow(authTimeObj, "auth_time");
            if (authTimeUtc > now + skew)
            {
                throw new SecurityTokenValidationException("ID token auth_time is in the future.");
            }
        }

        var sub = jwt.Subject?.Trim();
        if (string.IsNullOrWhiteSpace(sub))
        {
            throw new SecurityTokenValidationException("ID token sub is missing.");
        }

        if (!Settings.IsSubAllowed(sub))
        {
            throw new UnauthorizedAccessException("Subject is not in AllowedSubs.");
        }

        string? sid = null;
        if (jwt.Payload.TryGetValue("sid", out var sidObj) && sidObj != null)
        {
            if (sidObj is not string sidStr || string.IsNullOrWhiteSpace(sidStr))
            {
                throw new SecurityTokenValidationException("ID token sid claim is malformed.");
            }
            sid = sidStr.Trim();
        }

        var issuer = (jwt.Issuer ?? string.Empty).Trim().TrimEnd('/');
        return new OidcValidatedIdToken(sub, issuer, sid, iatUtc, authTimeUtc);
    }

    public async Task<OidcValidatedLogoutToken> ValidateLogoutTokenAsync(string logoutToken, CancellationToken ct = default)
    {
        var jwt = await ValidateJwtSignatureAndCoreClaimsAsync(logoutToken, requireExp: true, ct);

        // Enforce typ when present (Pocket ID v3.2.0 emits logout+jwt; reject non-logout media types).
        var typ = jwt.Header.Typ;
        if (!string.IsNullOrWhiteSpace(typ) &&
            !string.Equals(typ, "logout+jwt", StringComparison.OrdinalIgnoreCase) &&
            !string.Equals(typ, "application/logout+jwt", StringComparison.OrdinalIgnoreCase))
        {
            throw new SecurityTokenValidationException("Unexpected logout token typ header.");
        }

        // Spec: Logout Token MUST NOT contain a nonce claim.
        if (jwt.Payload.ContainsKey("nonce"))
        {
            throw new SecurityTokenValidationException("Logout token must not contain a nonce claim.");
        }

        // Spec + Pocket ID 3.2.0: require exp, iat, and jti.
        var expUtc = ExtractRequiredUnixSeconds(jwt, "exp");
        var iatUtc = ExtractRequiredUnixSeconds(jwt, "iat");
        var now = DateTime.UtcNow;
        var skew = TimeSpan.FromSeconds(Math.Max(30, Settings.AuthTimeSkewSeconds));
        var maxAge = TimeSpan.FromSeconds(Math.Max(60, Settings.LogoutTokenMaxAgeSeconds));

        if (iatUtc > now + skew || now - iatUtc > maxAge + skew)
        {
            throw new SecurityTokenValidationException("Logout token iat is outside the allowed window.");
        }

        var jti = jwt.Id?.Trim();
        if (string.IsNullOrWhiteSpace(jti))
        {
            throw new SecurityTokenValidationException("Logout token jti is required.");
        }

        // Spec: events claim must be a JSON object with backchannel-logout key mapped to a JSON object.
        if (!HasValidBackchannelLogoutEvent(jwt))
        {
            throw new SecurityTokenValidationException("Logout token is missing the backchannel-logout event.");
        }

        var sub = string.IsNullOrWhiteSpace(jwt.Subject) ? null : jwt.Subject.Trim();
        string? sid = null;
        if (jwt.Payload.TryGetValue("sid", out var sidObj) && sidObj != null)
        {
            if (sidObj is not string sidStr || string.IsNullOrWhiteSpace(sidStr))
            {
                throw new SecurityTokenValidationException("Logout token sid is malformed.");
            }
            sid = sidStr.Trim();
        }

        if (sub == null && sid == null)
        {
            throw new SecurityTokenValidationException("Logout token must include at least sub or sid.");
        }

        return new OidcValidatedLogoutToken(jti, expUtc, iatUtc, sub, sid);
    }

    private async Task<JwtSecurityToken> ValidateJwtSignatureAndCoreClaimsAsync(string rawJwt, bool requireExp, CancellationToken ct)
    {
        if (string.IsNullOrWhiteSpace(rawJwt) || rawJwt.Length > 16384)
        {
            throw new SecurityTokenValidationException("JWT is empty or exceeds maximum length.");
        }

        var handler = new JwtSecurityTokenHandler { MapInboundClaims = false };
        if (!handler.CanReadToken(rawJwt))
        {
            throw new SecurityTokenValidationException("Token is not a valid JWT.");
        }

        var parsed = handler.ReadJwtToken(rawJwt);
        var alg = parsed.Header.Alg;
        if (string.IsNullOrWhiteSpace(alg) ||
            string.Equals(alg, "none", StringComparison.OrdinalIgnoreCase) ||
            alg.StartsWith("HS", StringComparison.OrdinalIgnoreCase))
        {
            throw new SecurityTokenValidationException("Unsupported JWT signature algorithm.");
        }

        for (var attempt = 0; attempt < 2; attempt++)
        {
            var config = await GetOpenIdConfigAsync(forceRefresh: attempt > 0, ct);
            var expectedIssuer = (string.IsNullOrWhiteSpace(config.Issuer) ? Settings.NormalizedAuthority : config.Issuer)
                .Trim()
                .TrimEnd('/');

            var validationParams = new TokenValidationParameters
            {
                ValidateIssuer = true,
                ValidIssuers = new[] { expectedIssuer, expectedIssuer + "/", Settings.NormalizedAuthority, Settings.NormalizedAuthority + "/" },
                ValidateAudience = true,
                ValidAudience = Settings.ClientId,
                ValidateIssuerSigningKey = true,
                IssuerSigningKeys = config.SigningKeys,
                RequireSignedTokens = true,
                RequireExpirationTime = requireExp,
                ValidateLifetime = true,
                ClockSkew = TimeSpan.FromSeconds(Math.Max(30, Settings.AuthTimeSkewSeconds))
            };

            try
            {
                handler.ValidateToken(rawJwt, validationParams, out var validatedToken);
                if (validatedToken is JwtSecurityToken validatedJwt)
                {
                    return validatedJwt;
                }
                throw new SecurityTokenValidationException("Validated token is not a JwtSecurityToken.");
            }
            catch (SecurityTokenInvalidSignatureException) when (attempt == 0)
            {
                // Key rotation fallback: refresh discovery/JWKS once.
                continue;
            }
            catch (SecurityTokenSignatureKeyNotFoundException) when (attempt == 0)
            {
                continue;
            }
        }

        throw new SecurityTokenValidationException("JWT validation failed.");
    }

    private static DateTime ExtractRequiredUnixSeconds(JwtSecurityToken jwt, string claimName)
    {
        if (!jwt.Payload.TryGetValue(claimName, out var value) || value == null)
        {
            throw new SecurityTokenValidationException($"Required claim '{claimName}' is missing.");
        }
        return ParseUnixSecondsOrThrow(value, claimName);
    }

    private static DateTime ParseUnixSecondsOrThrow(object value, string claimName)
    {
        long seconds;
        switch (value)
        {
            case long l:
                seconds = l;
                break;
            case int i:
                seconds = i;
                break;
            case double d when !double.IsNaN(d) && !double.IsInfinity(d):
                seconds = Convert.ToInt64(Math.Truncate(d));
                break;
            case JsonElement je when je.ValueKind == JsonValueKind.Number && je.TryGetInt64(out var jl):
                seconds = jl;
                break;
            case string s when long.TryParse(s, out var parsed):
                seconds = parsed;
                break;
            default:
                throw new SecurityTokenValidationException($"Claim '{claimName}' is not a valid numeric timestamp.");
        }

        if (seconds <= 0)
        {
            throw new SecurityTokenValidationException($"Claim '{claimName}' must be positive.");
        }

        return DateTimeOffset.FromUnixTimeSeconds(seconds).UtcDateTime;
    }

    private static bool HasValidBackchannelLogoutEvent(JwtSecurityToken jwt)
    {
        var rawPayload = jwt.Payload.SerializeToJson();
        using var doc = JsonDocument.Parse(rawPayload);
        if (!doc.RootElement.TryGetProperty("events", out var eventsEl) || eventsEl.ValueKind != JsonValueKind.Object)
        {
            return false;
        }

        return eventsEl.TryGetProperty(BackchannelLogoutEventUri, out var bclEl) &&
               bclEl.ValueKind == JsonValueKind.Object;
    }
}
