using System.IdentityModel.Tokens.Jwt;
using System.Net;
using System.Security.Claims;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;
using Microsoft.IdentityModel.Tokens;
using WebMusic.Backend.Common;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

internal sealed class StaticOptionsMonitor<T> : IOptionsMonitor<T>
{
    public StaticOptionsMonitor(T value) => CurrentValue = value;
    public T CurrentValue { get; }
    public T Get(string? name) => CurrentValue;
    public IDisposable? OnChange(Action<T, string?> listener) => null;
}

internal sealed class MockOidcDiscoveryHandler : HttpMessageHandler
{
    private readonly string _authority;
    private readonly string _jwksJson;

    public MockOidcDiscoveryHandler(string authority, JsonWebKey publicJwk)
    {
        _authority = authority.TrimEnd('/');
        _jwksJson = JsonSerializer.Serialize(new
        {
            keys = new[]
            {
                new
                {
                    kty = publicJwk.Kty,
                    use = "sig",
                    kid = publicJwk.Kid,
                    alg = "RS256",
                    n = publicJwk.N,
                    e = publicJwk.E
                }
            }
        });
    }

    protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        var url = request.RequestUri?.ToString() ?? string.Empty;
        if (url.EndsWith("/.well-known/openid-configuration", StringComparison.Ordinal))
        {
            var doc = JsonSerializer.Serialize(new
            {
                issuer = _authority,
                authorization_endpoint = $"{_authority}/authorize",
                token_endpoint = $"{_authority}/api/oidc/token",
                jwks_uri = $"{_authority}/.well-known/jwks.json",
                end_session_endpoint = $"{_authority}/api/oidc/end-session"
            });
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new StringContent(doc, Encoding.UTF8, "application/json")
            });
        }

        if (url.EndsWith("/.well-known/jwks.json", StringComparison.Ordinal))
        {
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new StringContent(_jwksJson, Encoding.UTF8, "application/json")
            });
        }

        return Task.FromResult(new HttpResponseMessage(HttpStatusCode.NotFound));
    }
}

internal sealed class SingleHandlerHttpClientFactory : IHttpClientFactory
{
    private readonly HttpMessageHandler _handler;
    public SingleHandlerHttpClientFactory(HttpMessageHandler handler) => _handler = handler;
    public HttpClient CreateClient(string name) => new HttpClient(_handler, disposeHandler: false);
}

public sealed class OidcProviderClientJwtValidationTests : IDisposable
{
    private const string Authority = "https://auth.maifeipin.com";
    private const string ClientId = "webmusic-client-id";
    private const string AllowedSub = "pocket-admin-sub";

    private readonly RSA _rsa;
    private readonly RsaSecurityKey _signingKey;
    private readonly OidcProviderClient _client;

    public OidcProviderClientJwtValidationTests()
    {
        _rsa = RSA.Create(2048);
        _signingKey = new RsaSecurityKey(_rsa) { KeyId = "test-rsa-key-1" };
        var publicJwk = JsonWebKeyConverter.ConvertFromRSASecurityKey(new RsaSecurityKey(_rsa.ExportParameters(false)) { KeyId = "test-rsa-key-1" });

        var settings = new OidcAuthSettings
        {
            Enabled = true,
            Authority = Authority,
            ClientId = ClientId,
            ClientSecret = "secret",
            PublicOrigin = "https://music.maifeipin.com",
            RedirectUri = "https://music.maifeipin.com/api/auth/oidc/callback",
            AndroidRedirectUri = "https://music.maifeipin.com/android/oauth2redirect",
            AllowedSubsCsv = AllowedSub
        };

        var handler = new MockOidcDiscoveryHandler(Authority, publicJwk);
        _client = new OidcProviderClient(
            new SingleHandlerHttpClientFactory(handler),
            new StaticOptionsMonitor<OidcAuthSettings>(settings),
            NullLogger<OidcProviderClient>.Instance);
    }

    public void Dispose() => _rsa.Dispose();

    private string SignRs256(Dictionary<string, object> payloadClaims, string typ = "JWT")
    {
        var creds = new SigningCredentials(_signingKey, SecurityAlgorithms.RsaSha256);
        var header = new JwtHeader(creds) { ["typ"] = typ };
        var payload = new JwtPayload();
        foreach (var kv in payloadClaims)
        {
            payload[kv.Key] = kv.Value;
        }
        return new JwtSecurityTokenHandler().WriteToken(new JwtSecurityToken(header, payload));
    }

    [Fact]
    public async Task ValidateIdToken_AcceptsValidRs256_AndRejectsMissingIatWrongNonceEventsAndUnauthorizedSub()
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var validToken = SignRs256(new Dictionary<string, object>
        {
            ["iss"] = Authority,
            ["aud"] = ClientId,
            ["sub"] = AllowedSub,
            ["sid"] = "sid-123",
            ["nonce"] = "expected-nonce",
            ["iat"] = now,
            ["exp"] = now + 300
        });

        var validated = await _client.ValidateIdTokenAsync(validToken, "expected-nonce");
        Assert.Equal(AllowedSub, validated.Sub);
        Assert.Equal("sid-123", validated.Sid);

        // Wrong nonce -> rejected
        await Assert.ThrowsAsync<SecurityTokenValidationException>(() =>
            _client.ValidateIdTokenAsync(validToken, "wrong-nonce"));

        // Missing iat -> rejected
        var missingIat = SignRs256(new Dictionary<string, object>
        {
            ["iss"] = Authority,
            ["aud"] = ClientId,
            ["sub"] = AllowedSub,
            ["nonce"] = "n1",
            ["exp"] = now + 300
        });
        await Assert.ThrowsAsync<SecurityTokenValidationException>(() =>
            _client.ValidateIdTokenAsync(missingIat, "n1"));

        // Disallowed sub -> UnauthorizedAccessException
        var strangerSub = SignRs256(new Dictionary<string, object>
        {
            ["iss"] = Authority,
            ["aud"] = ClientId,
            ["sub"] = "stranger-sub",
            ["nonce"] = "n1",
            ["iat"] = now,
            ["exp"] = now + 300
        });
        await Assert.ThrowsAsync<UnauthorizedAccessException>(() =>
            _client.ValidateIdTokenAsync(strangerSub, "n1"));

        // Logout token passed as ID token (contains events) -> rejected
        var withEvents = SignRs256(new Dictionary<string, object>
        {
            ["iss"] = Authority,
            ["aud"] = ClientId,
            ["sub"] = AllowedSub,
            ["nonce"] = "n1",
            ["iat"] = now,
            ["exp"] = now + 300,
            ["events"] = new Dictionary<string, object>
            {
                ["http://schemas.openid.net/event/backchannel-logout"] = new Dictionary<string, object>()
            }
        });
        await Assert.ThrowsAsync<SecurityTokenValidationException>(() =>
            _client.ValidateIdTokenAsync(withEvents, "n1"));
    }

    [Fact]
    public async Task ValidateLogoutToken_AcceptsValidLogoutJwt_AndRejectsMissingExpNonceWrongTypAndHs256()
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var bclEvents = new Dictionary<string, object>
        {
            ["http://schemas.openid.net/event/backchannel-logout"] = new Dictionary<string, object>()
        };

        var validLogout = SignRs256(new Dictionary<string, object>
        {
            ["iss"] = Authority,
            ["aud"] = ClientId,
            ["sub"] = AllowedSub,
            ["sid"] = "sid-xyz",
            ["jti"] = "logout-jti-1",
            ["iat"] = now,
            ["exp"] = now + 120,
            ["events"] = bclEvents
        }, typ: "logout+jwt");

        var parsed = await _client.ValidateLogoutTokenAsync(validLogout);
        Assert.Equal("logout-jti-1", parsed.Jti);
        Assert.Equal("sid-xyz", parsed.Sid);

        // Missing exp -> MUST be rejected
        var missingExp = SignRs256(new Dictionary<string, object>
        {
            ["iss"] = Authority,
            ["aud"] = ClientId,
            ["sub"] = AllowedSub,
            ["jti"] = "logout-jti-2",
            ["iat"] = now,
            ["events"] = bclEvents
        }, typ: "logout+jwt");
        await Assert.ThrowsAnyAsync<SecurityTokenException>(() =>
            _client.ValidateLogoutTokenAsync(missingExp));

        // Contains nonce -> MUST be rejected
        var withNonce = SignRs256(new Dictionary<string, object>
        {
            ["iss"] = Authority,
            ["aud"] = ClientId,
            ["sub"] = AllowedSub,
            ["jti"] = "logout-jti-3",
            ["nonce"] = "forbidden",
            ["iat"] = now,
            ["exp"] = now + 120,
            ["events"] = bclEvents
        }, typ: "logout+jwt");
        await Assert.ThrowsAsync<SecurityTokenValidationException>(() =>
            _client.ValidateLogoutTokenAsync(withNonce));

        // Wrong typ header -> rejected
        var wrongTyp = SignRs256(new Dictionary<string, object>
        {
            ["iss"] = Authority,
            ["aud"] = ClientId,
            ["sub"] = AllowedSub,
            ["jti"] = "logout-jti-4",
            ["iat"] = now,
            ["exp"] = now + 120,
            ["events"] = bclEvents
        }, typ: "at+jwt");
        await Assert.ThrowsAsync<SecurityTokenValidationException>(() =>
            _client.ValidateLogoutTokenAsync(wrongTyp));

        // Symmetric HS256 downgrade -> rejected
        var symKey = new SymmetricSecurityKey(Encoding.UTF8.GetBytes("01234567890123456789012345678901"));
        var hsToken = new JwtSecurityTokenHandler().WriteToken(new JwtSecurityToken(
            issuer: Authority,
            audience: ClientId,
            claims: new[] { new Claim("sub", AllowedSub), new Claim("jti", "hs-jti") },
            expires: DateTime.UtcNow.AddMinutes(2),
            signingCredentials: new SigningCredentials(symKey, SecurityAlgorithms.HmacSha256)));
        await Assert.ThrowsAsync<SecurityTokenValidationException>(() =>
            _client.ValidateLogoutTokenAsync(hsToken));
    }
}
