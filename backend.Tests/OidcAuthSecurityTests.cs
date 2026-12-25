using System.IdentityModel.Tokens.Jwt;
using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Security.Claims;
using System.Text;
using System.Text.Json;
using System.Web;
using Microsoft.AspNetCore.Authentication.JwtBearer;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Diagnostics;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;
using Microsoft.IdentityModel.Tokens;
using WebMusic.Backend.Common;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

internal sealed class FakeOidcProviderClient : IOidcProviderClient
{
    public string Authority { get; set; } = "https://auth.maifeipin.com";
    public string SubToReturn { get; set; } = "admin-pocket-sub-001";
    public string? SidToReturn { get; set; } = "idp-sid-web-1";
    public DateTime? IatOverrideUtc { get; set; }
    public bool RejectNextExchange { get; set; }

    public Dictionary<string, OidcValidatedLogoutToken> ValidLogoutTokens { get; } = new(StringComparer.Ordinal);

    public Task<OidcDiscoveryEndpoints> GetEndpointsAsync(CancellationToken ct = default) =>
        Task.FromResult(new OidcDiscoveryEndpoints(
            $"{Authority}/authorize",
            $"{Authority}/api/oidc/token",
            $"{Authority}/api/oidc/end-session"));

    public Task<string> ExchangeAuthorizationCodeAsync(string code, string codeVerifier, string redirectUri, CancellationToken ct = default)
    {
        if (RejectNextExchange)
        {
            RejectNextExchange = false;
            throw new SecurityTokenException("Simulated token exchange failure.");
        }
        return Task.FromResult($"fake-id-token:{code}:{redirectUri}");
    }

    public Task<OidcValidatedIdToken> ValidateIdTokenAsync(string idToken, string expectedNonce, CancellationToken ct = default)
    {
        var iat = IatOverrideUtc ?? DateTime.UtcNow;
        return Task.FromResult(new OidcValidatedIdToken(SubToReturn, Authority, SidToReturn, iat, iat));
    }

    public Task<OidcValidatedLogoutToken> ValidateLogoutTokenAsync(string logoutToken, CancellationToken ct = default)
    {
        if (ValidLogoutTokens.TryGetValue(logoutToken, out var token))
        {
            return Task.FromResult(token);
        }
        throw new SecurityTokenValidationException("Invalid logout token.");
    }
}

internal sealed class CapturingPluginHttpHandler : HttpMessageHandler
{
    public HttpRequestMessage? LastRequest { get; private set; }
    public Dictionary<string, string[]> LastRequestHeaders { get; } = new(StringComparer.OrdinalIgnoreCase);

    protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        LastRequest = request;
        LastRequestHeaders.Clear();
        foreach (var h in request.Headers)
        {
            LastRequestHeaders[h.Key] = h.Value.ToArray();
        }

        var response = new HttpResponseMessage(HttpStatusCode.OK)
        {
            Content = new StringContent("{\"ok\":true}", Encoding.UTF8, "application/json")
        };
        response.Headers.TryAddWithoutValidation("Set-Cookie", "evil_plugin_cookie=1; Path=/");
        return Task.FromResult(response);
    }
}

internal sealed class FakePluginHttpClientFactory : IHttpClientFactory
{
    private readonly CapturingPluginHttpHandler _handler;
    public FakePluginHttpClientFactory(CapturingPluginHttpHandler handler) => _handler = handler;
    public HttpClient CreateClient(string name) => new HttpClient(_handler, disposeHandler: false);
}

internal sealed class OidcTestWebApplicationFactory : WebApplicationFactory<Program>
{
    public const string TestJwtKey = "SUPER_SECURE_OIDC_TEST_JWT_KEY_12345678901234567890";
    public const string TestPublicOrigin = "https://music.maifeipin.com";
    public const string TestAuthority = "https://auth.maifeipin.com";
    public const string TestAdminSub = "admin-pocket-sub-001";
    public const string TestWorkerPassword = "DedicatedWorkerPass12345!";
    public const string TestAdminLegacyPassword = "LegacyAdminPassword12345!";

    private readonly string _dbFilePath;
    public FakeOidcProviderClient FakeOidc { get; } = new();
    public CapturingPluginHttpHandler PluginHandler { get; } = new();

    public OidcTestWebApplicationFactory()
    {
        _dbFilePath = Path.Combine(Path.GetTempPath(), $"webmusic_oidc_test_{Guid.NewGuid():N}.db");
    }

    protected override void ConfigureWebHost(IWebHostBuilder builder)
    {
        builder.UseEnvironment("Development");
        var testSettings = new Dictionary<string, string?>
        {
            ["DatabaseProvider"] = "Sqlite",
            ["ConnectionStrings:Sqlite"] = $"Data Source={_dbFilePath}",
            ["Jwt:Key"] = TestJwtKey,
            ["Jwt:Issuer"] = "WebMusicTest",
            ["Jwt:Audience"] = "WebMusicUserTest",
            ["OidcAuth:Enabled"] = "true",
            ["OidcAuth:LegacyPasswordLoginEnabled"] = "false",
            ["OidcAuth:LegacyJwtEnabled"] = "false",
            ["OidcAuth:Authority"] = TestAuthority,
            ["OidcAuth:ClientId"] = "webmusic-test-client",
            ["OidcAuth:ClientSecret"] = "test-client-secret-value",
            ["OidcAuth:PublicOrigin"] = TestPublicOrigin,
            ["OidcAuth:RedirectUri"] = $"{TestPublicOrigin}/api/auth/oidc/callback",
            ["OidcAuth:AndroidRedirectUri"] = $"{TestPublicOrigin}/android/oauth2redirect",
            ["OidcAuth:AllowedSubsCsv"] = TestAdminSub,
            ["OidcAuth:LocalAdminUsername"] = "admin",
            ["OidcAuth:CookieSecure"] = "false", // TestServer uses http://localhost
            ["OidcAuth:TouchIntervalSeconds"] = "0",
            ["AutomationWorker:Username"] = "catalog-worker-mac",
            ["AutomationWorker:Password"] = TestWorkerPassword,
            ["AutomationBot:Username"] = "enrichment-bot",
            ["AutomationBot:Password"] = "LegacyBotPassword12345!"
        };
        foreach (var kv in testSettings)
        {
            builder.UseSetting(kv.Key, kv.Value);
        }
        builder.ConfigureAppConfiguration((_, config) => config.AddInMemoryCollection(testSettings));

        builder.ConfigureServices(services =>
        {
            var providerDesc = services.SingleOrDefault(d => d.ServiceType == typeof(IOidcProviderClient));
            if (providerDesc != null) services.Remove(providerDesc);
            services.AddSingleton<IOidcProviderClient>(FakeOidc);

            var httpFactoryDescs = services.Where(d => d.ServiceType == typeof(IHttpClientFactory)).ToList();
            foreach (var d in httpFactoryDescs) services.Remove(d);
            services.AddSingleton<IHttpClientFactory>(new FakePluginHttpClientFactory(PluginHandler));

            services.PostConfigure<JwtBearerOptions>(JwtBearerDefaults.AuthenticationScheme, options =>
            {
                options.TokenValidationParameters = new TokenValidationParameters
                {
                    ValidateIssuer = true,
                    ValidateAudience = true,
                    ValidateLifetime = true,
                    ValidateIssuerSigningKey = true,
                    ValidIssuer = "WebMusicTest",
                    ValidAudience = "WebMusicUserTest",
                    IssuerSigningKey = new SymmetricSecurityKey(Encoding.UTF8.GetBytes(TestJwtKey))
                };
            });
        });
    }

    protected override void Dispose(bool disposing)
    {
        base.Dispose(disposing);
        if (disposing)
        {
            SqliteConnection.ClearAllPools();
            try { if (File.Exists(_dbFilePath)) File.Delete(_dbFilePath); } catch { }
        }
    }
}

public sealed class OidcAuthSecurityTests : IAsyncLifetime
{
    private readonly OidcTestWebApplicationFactory _factory = new();
    private HttpClient _client = null!;

    public async Task InitializeAsync()
    {
        _client = _factory.CreateClient(new WebApplicationFactoryClientOptions
        {
            AllowAutoRedirect = false,
            HandleCookies = false
        });

        using var scope = _factory.Services.CreateScope();
        var db = scope.ServiceProvider.GetRequiredService<AppDbContext>();

        // Ensure demo & legacy admin users exist to verify they are blocked by kill-switch
        var admin = await db.Users.FirstAsync(u => u.Username == "admin");
        admin.PasswordHash = PasswordService.Hash(OidcTestWebApplicationFactory.TestAdminLegacyPassword);

        if (!await db.Users.AnyAsync(u => u.Username == "demo"))
        {
            db.Users.Add(new User
            {
                Username = "demo",
                PasswordHash = PasswordService.Hash("DemoPassword12345!"),
                IsAdmin = false,
                Role = "User"
            });
        }

        if (!await db.Plugins.AnyAsync())
        {
            db.Plugins.Add(new PluginDefinition
            {
                Name = "TestNetease",
                Description = "Test",
                BaseUrl = "http://127.0.0.1:3500",
                EntryPath = "/",
                Icon = "music",
                IsEnabled = true
            });
        }

        if (!await db.ScanSources.AnyAsync())
        {
            var src = new ScanSource { Name = "TestSource", Path = "smb://nas/music", Type = "SMB", UserId = admin.Id };
            db.ScanSources.Add(src);
            await db.SaveChangesAsync();

            db.MediaFiles.Add(new MediaFile
            {
                FilePath = "smb://nas/music/track1.flac",
                Title = "Track 1",
                Artist = "Artist 1",
                Album = "Album 1",
                ScanSourceId = src.Id
            });
            db.MediaFiles.Add(new MediaFile
            {
                FilePath = "smb://nas/music/track2.flac",
                Title = "Track 2",
                Artist = "Artist 2",
                Album = "Album 2",
                ScanSourceId = src.Id
            });
        }

        await db.SaveChangesAsync();
    }

    public Task DisposeAsync()
    {
        _client?.Dispose();
        _factory.Dispose();
        return Task.CompletedTask;
    }

    private static string? ExtractCookieValue(HttpResponseMessage response, string cookieName)
    {
        if (!response.Headers.TryGetValues("Set-Cookie", out var values)) return null;
        foreach (var header in values)
        {
            var firstPart = header.Split(';', 2)[0];
            var eq = firstPart.IndexOf('=');
            if (eq <= 0) continue;
            var name = firstPart[..eq].Trim();
            if (string.Equals(name, cookieName, StringComparison.Ordinal))
            {
                return firstPart[(eq + 1)..].Trim();
            }
        }
        return null;
    }

    private async Task<(string SessionCookie, string CsrfToken)> CompleteWebLoginAsync(string sid = "idp-sid-web-1")
    {
        _factory.FakeOidc.SidToReturn = sid;
        _factory.FakeOidc.SubToReturn = OidcTestWebApplicationFactory.TestAdminSub;
        _factory.FakeOidc.IatOverrideUtc = DateTime.UtcNow;

        var loginResp = await _client.GetAsync("/api/auth/oidc/login?returnUrl=/library");
        Assert.Equal(HttpStatusCode.Found, loginResp.StatusCode);

        var flowCookie = ExtractCookieValue(loginResp, "webmusic_oidc_flow");
        Assert.False(string.IsNullOrWhiteSpace(flowCookie));

        var location = loginResp.Headers.Location!;
        var query = HttpUtility.ParseQueryString(location.Query);
        var state = query["state"];
        Assert.False(string.IsNullOrWhiteSpace(state));
        Assert.Equal("S256", query["code_challenge_method"]);
        Assert.False(string.IsNullOrWhiteSpace(query["code_challenge"]));

        var cbReq = new HttpRequestMessage(HttpMethod.Get, $"/api/auth/oidc/callback?code=valid-code&state={Uri.EscapeDataString(state!)}");
        cbReq.Headers.Add("Cookie", $"webmusic_oidc_flow={flowCookie}");
        var cbResp = await _client.SendAsync(cbReq);
        Assert.Equal(HttpStatusCode.Found, cbResp.StatusCode);
        Assert.Equal("/library", cbResp.Headers.Location?.ToString());

        var sessionCookie = ExtractCookieValue(cbResp, "webmusic_session");
        Assert.False(string.IsNullOrWhiteSpace(sessionCookie));

        // Replay of the exact same callback must fail
        var replayReq = new HttpRequestMessage(HttpMethod.Get, $"/api/auth/oidc/callback?code=valid-code&state={Uri.EscapeDataString(state!)}");
        replayReq.Headers.Add("Cookie", $"webmusic_oidc_flow={flowCookie}");
        var replayResp = await _client.SendAsync(replayReq);
        Assert.Equal(HttpStatusCode.Found, replayResp.StatusCode);
        Assert.Contains("/login?error=flow_expired", replayResp.Headers.Location?.ToString());

        // Hydrate /api/auth/me to retrieve CSRF token
        var meReq = new HttpRequestMessage(HttpMethod.Get, "/api/auth/me");
        meReq.Headers.Add("Cookie", $"webmusic_session={sessionCookie}");
        var meResp = await _client.SendAsync(meReq);
        Assert.Equal(HttpStatusCode.OK, meResp.StatusCode);
        var meJson = await meResp.Content.ReadFromJsonAsync<JsonElement>();
        Assert.True(meJson.GetProperty("authenticated").GetBoolean());
        Assert.True(meJson.GetProperty("isAdmin").GetBoolean());
        var csrf = meJson.GetProperty("csrfToken").GetString();
        Assert.False(string.IsNullOrWhiteSpace(csrf));

        return (sessionCookie!, csrf!);
    }

    private async Task<string> CompleteAndroidLoginAsync(string sid = "idp-sid-android-1")
    {
        _factory.FakeOidc.SidToReturn = sid;
        _factory.FakeOidc.SubToReturn = OidcTestWebApplicationFactory.TestAdminSub;
        _factory.FakeOidc.IatOverrideUtc = DateTime.UtcNow;

        var verifier = new string('a', 64);
        var challenge = OidcSessionService.ComputePkceChallenge(verifier);

        var startResp = await _client.PostAsJsonAsync("/api/auth/oidc/android/start", new { codeChallenge = challenge });
        Assert.Equal(HttpStatusCode.OK, startResp.StatusCode);
        var startJson = await startResp.Content.ReadFromJsonAsync<JsonElement>();
        var state = startJson.GetProperty("state").GetString()!;
        Assert.False(startJson.TryGetProperty("clientSecret", out _));
        Assert.False(startJson.TryGetProperty("nonce", out _));

        var exResp = await _client.PostAsJsonAsync("/api/auth/oidc/android/exchange", new
        {
            code = "android-auth-code",
            state,
            codeVerifier = verifier
        });
        Assert.Equal(HttpStatusCode.OK, exResp.StatusCode);
        Assert.False(exResp.Headers.Contains("Set-Cookie"));

        var exJson = await exResp.Content.ReadFromJsonAsync<JsonElement>();
        var token = exJson.GetProperty("token").GetString()!;
        Assert.False(string.IsNullOrWhiteSpace(token));
        Assert.DoesNotContain(".", token); // Opaque revocable token, not JWT

        // Replay must fail with 403
        var replay = await _client.PostAsJsonAsync("/api/auth/oidc/android/exchange", new
        {
            code = "android-auth-code",
            state,
            codeVerifier = verifier
        });
        Assert.Equal(HttpStatusCode.Forbidden, replay.StatusCode);

        return token;
    }

    [Fact]
    public void StartupValidation_InProduction_FailsClosedOnMissingRequiredSettings()
    {
        var invalid = new OidcAuthSettings
        {
            Enabled = true,
            Authority = "http://auth.maifeipin.com",
            ClientId = "",
            ClientSecret = "",
            PublicOrigin = "http://music.maifeipin.com",
            RedirectUri = "http://music.maifeipin.com/callback",
            AndroidRedirectUri = "",
            CookieSecure = false
        };
        Assert.Throws<InvalidOperationException>(() => invalid.ValidateOrThrow(isProduction: true));

        // Even with valid URLs/secrets, Production MUST reject legacy switches when OIDC is enabled.
        var withLegacyOn = new OidcAuthSettings
        {
            Enabled = true,
            LegacyPasswordLoginEnabled = true,
            LegacyJwtEnabled = true,
            Authority = "https://auth.maifeipin.com",
            ClientId = "cid",
            ClientSecret = "csec",
            PublicOrigin = "https://music.maifeipin.com",
            RedirectUri = "https://music.maifeipin.com/api/auth/oidc/callback",
            AndroidRedirectUri = "https://music.maifeipin.com/android/oauth2redirect",
            AllowedSubsCsv = "sub-1",
            CookieSecure = true
        };
        Assert.Throws<InvalidOperationException>(() => withLegacyOn.ValidateOrThrow(isProduction: true));
    }

    [Fact]
    public void SerializationFailureDetector_RecognizesDirectAndEfWrappedPostgres40001()
    {
        var pg40001 = new Npgsql.PostgresException("could not serialize access", "ERROR", "ERROR", Npgsql.PostgresErrorCodes.SerializationFailure);
        var wrapped = new DbUpdateException("EF wrapper", pg40001);
        var agg = new AggregateException(new InvalidOperationException("outer", wrapped));
        var other = new Npgsql.PostgresException("unique violation", "ERROR", "ERROR", Npgsql.PostgresErrorCodes.UniqueViolation);

        Assert.True(OidcSessionService.IsSerializationFailure(pg40001));
        Assert.True(OidcSessionService.IsSerializationFailure(wrapped));
        Assert.True(OidcSessionService.IsSerializationFailure(agg));
        Assert.False(OidcSessionService.IsSerializationFailure(other));
    }

    [Fact]
    public async Task HealthEndpoint_AllowsAnonymousAndReturnsMinimalOkPayload()
    {
        var resp = await _client.GetAsync("/api/health");
        Assert.Equal(HttpStatusCode.OK, resp.StatusCode);
        var json = await resp.Content.ReadFromJsonAsync<JsonElement>();
        Assert.Equal("ok", json.GetProperty("status").GetString());
        Assert.Single(json.EnumerateObject());
    }

    [Fact]
    public async Task WebFlow_EnforcesOriginAndCsrf_AndLogoutCannotResurrectSession()
    {
        var (cookie, csrf) = await CompleteWebLoginAsync("sid-csrf-test");

        // 1. Missing Origin & Referer -> 403
        var noOriginReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/logout");
        noOriginReq.Headers.Add("Cookie", $"webmusic_session={cookie}");
        noOriginReq.Headers.Add("X-CSRF-Token", csrf);
        Assert.Equal(HttpStatusCode.Forbidden, (await _client.SendAsync(noOriginReq)).StatusCode);

        // 2. Wrong Origin -> 403
        var evilOriginReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/logout");
        evilOriginReq.Headers.Add("Cookie", $"webmusic_session={cookie}");
        evilOriginReq.Headers.Add("Origin", "https://evil.example.com");
        evilOriginReq.Headers.Add("X-CSRF-Token", csrf);
        Assert.Equal(HttpStatusCode.Forbidden, (await _client.SendAsync(evilOriginReq)).StatusCode);

        // 3. Valid Origin but missing CSRF -> 403
        var noCsrfReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/logout");
        noCsrfReq.Headers.Add("Cookie", $"webmusic_session={cookie}");
        noCsrfReq.Headers.Add("Origin", OidcTestWebApplicationFactory.TestPublicOrigin);
        Assert.Equal(HttpStatusCode.Forbidden, (await _client.SendAsync(noCsrfReq)).StatusCode);

        // 4. Valid Origin + Valid CSRF -> 200
        var validLogoutReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/logout");
        validLogoutReq.Headers.Add("Cookie", $"webmusic_session={cookie}");
        validLogoutReq.Headers.Add("Origin", OidcTestWebApplicationFactory.TestPublicOrigin);
        validLogoutReq.Headers.Add("X-CSRF-Token", csrf);
        Assert.Equal(HttpStatusCode.OK, (await _client.SendAsync(validLogoutReq)).StatusCode);

        // 5. Revoked cookie is immediately rejected AND cannot be resurrected by touch
        var statsReq = new HttpRequestMessage(HttpMethod.Get, "/api/media/stats");
        statsReq.Headers.Add("Cookie", $"webmusic_session={cookie}");
        Assert.Equal(HttpStatusCode.Unauthorized, (await _client.SendAsync(statsReq)).StatusCode);

        using var scope = _factory.Services.CreateScope();
        var svc = scope.ServiceProvider.GetRequiredService<IOidcSessionService>();
        Assert.Null(await svc.ValidateAndTouchSessionAsync(cookie, "web"));
    }

    [Fact]
    public async Task AndroidFlow_GuardsRejectEvilOriginCookiesAndBadVerifier_AndRefreshLogoutWork()
    {
        var verifier = new string('b', 64);
        var challenge = OidcSessionService.ComputePkceChallenge(verifier);

        // Evil Origin -> 403
        var evilReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/oidc/android/start")
        {
            Content = JsonContent.Create(new { codeChallenge = challenge })
        };
        evilReq.Headers.Add("Origin", "https://evil.example.com");
        Assert.Equal(HttpStatusCode.Forbidden, (await _client.SendAsync(evilReq)).StatusCode);

        // Null Origin -> 403
        var nullOriginReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/oidc/android/start")
        {
            Content = JsonContent.Create(new { codeChallenge = challenge })
        };
        nullOriginReq.Headers.Add("Origin", "null");
        Assert.Equal(HttpStatusCode.Forbidden, (await _client.SendAsync(nullOriginReq)).StatusCode);

        // Request with Cookie header -> 403
        var cookieReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/oidc/android/start")
        {
            Content = JsonContent.Create(new { codeChallenge = challenge })
        };
        cookieReq.Headers.Add("Cookie", "some=cookie");
        Assert.Equal(HttpStatusCode.Forbidden, (await _client.SendAsync(cookieReq)).StatusCode);

        // Wrong PKCE verifier on exchange -> 403
        var startResp = await _client.PostAsJsonAsync("/api/auth/oidc/android/start", new { codeChallenge = challenge });
        Assert.Equal(HttpStatusCode.OK, startResp.StatusCode);
        var state = (await startResp.Content.ReadFromJsonAsync<JsonElement>()).GetProperty("state").GetString()!;

        var badVerifierResp = await _client.PostAsJsonAsync("/api/auth/oidc/android/exchange", new
        {
            code = "c",
            state,
            codeVerifier = new string('z', 64)
        });
        Assert.Equal(HttpStatusCode.Forbidden, badVerifierResp.StatusCode);

        // Full Android login, API access, refresh, and logout
        var androidToken = await CompleteAndroidLoginAsync("sid-android-lifecycle");

        var statsReq = new HttpRequestMessage(HttpMethod.Get, "/api/media/stats");
        statsReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", androidToken);
        Assert.Equal(HttpStatusCode.OK, (await _client.SendAsync(statsReq)).StatusCode);

        var refreshReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/refresh");
        refreshReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", androidToken);
        var refreshResp = await _client.SendAsync(refreshReq);
        Assert.Equal(HttpStatusCode.OK, refreshResp.StatusCode);
        var refreshJson = await refreshResp.Content.ReadFromJsonAsync<JsonElement>();
        Assert.Equal(androidToken, refreshJson.GetProperty("token").GetString());
        Assert.True(refreshJson.GetProperty("expiresAtEpochSec").GetInt64() > DateTimeOffset.UtcNow.ToUnixTimeSeconds());

        var logoutReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/logout");
        logoutReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", androidToken);
        Assert.Equal(HttpStatusCode.OK, (await _client.SendAsync(logoutReq)).StatusCode);

        var afterLogoutReq = new HttpRequestMessage(HttpMethod.Get, "/api/media/stats");
        afterLogoutReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", androidToken);
        Assert.Equal(HttpStatusCode.Unauthorized, (await _client.SendAsync(afterLogoutReq)).StatusCode);
    }

    [Fact]
    public async Task BackchannelLogout_PreciseSidRevocation_ReplayRejection_AndSubGlobalRevocation()
    {
        var (webCookie, _) = await CompleteWebLoginAsync("sid-device-web");
        var androidToken = await CompleteAndroidLoginAsync("sid-device-android");

        // 1. Precise sid BCL revokes ONLY web session, keeping Android session alive
        var bclSidToken = "bcl-token-sid-1";
        _factory.FakeOidc.ValidLogoutTokens[bclSidToken] = new OidcValidatedLogoutToken(
            Jti: "jti-sid-1",
            ExpUtc: DateTime.UtcNow.AddMinutes(2),
            IatUtc: DateTime.UtcNow,
            Sub: OidcTestWebApplicationFactory.TestAdminSub,
            Sid: "sid-device-web");

        var bclResp = await _client.PostAsync("/api/auth/oidc/backchannel-logout",
            new FormUrlEncodedContent(new Dictionary<string, string> { ["logout_token"] = bclSidToken }));
        Assert.Equal(HttpStatusCode.OK, bclResp.StatusCode);

        // Replay same jti -> 400
        var bclReplayResp = await _client.PostAsync("/api/auth/oidc/backchannel-logout",
            new FormUrlEncodedContent(new Dictionary<string, string> { ["logout_token"] = bclSidToken }));
        Assert.Equal(HttpStatusCode.BadRequest, bclReplayResp.StatusCode);

        // Web cookie revoked -> 401
        var webCheck = new HttpRequestMessage(HttpMethod.Get, "/api/media/stats");
        webCheck.Headers.Add("Cookie", $"webmusic_session={webCookie}");
        Assert.Equal(HttpStatusCode.Unauthorized, (await _client.SendAsync(webCheck)).StatusCode);

        // Android token STILL alive -> 200
        var androidCheck = new HttpRequestMessage(HttpMethod.Get, "/api/media/stats");
        androidCheck.Headers.Authorization = new AuthenticationHeaderValue("Bearer", androidToken);
        Assert.Equal(HttpStatusCode.OK, (await _client.SendAsync(androidCheck)).StatusCode);

        // Tombstone blocks late session creation for sid-device-web
        using (var scope = _factory.Services.CreateScope())
        {
            var svc = scope.ServiceProvider.GetRequiredService<IOidcSessionService>();
            var db = scope.ServiceProvider.GetRequiredService<AppDbContext>();
            var admin = await db.Users.FirstAsync(u => u.Username == "admin");
            var lateCreate = await svc.CreateSessionAsync(
                "web", admin, OidcTestWebApplicationFactory.TestAdminSub,
                OidcTestWebApplicationFactory.TestAuthority, "sid-device-web",
                DateTime.UtcNow, DateTime.UtcNow);
            Assert.Equal(SessionCreationStatus.BlockedByTombstone, lateCreate.Status);
        }

        // 2. Sub-only global BCL revokes remaining Android session too
        var bclSubToken = "bcl-token-sub-global";
        var subRevokeTime = DateTime.UtcNow;
        _factory.FakeOidc.ValidLogoutTokens[bclSubToken] = new OidcValidatedLogoutToken(
            Jti: "jti-sub-global-1",
            ExpUtc: DateTime.UtcNow.AddMinutes(2),
            IatUtc: subRevokeTime,
            Sub: OidcTestWebApplicationFactory.TestAdminSub,
            Sid: null);

        var bclSubResp = await _client.PostAsync("/api/auth/oidc/backchannel-logout",
            new FormUrlEncodedContent(new Dictionary<string, string> { ["logout_token"] = bclSubToken }));
        Assert.Equal(HttpStatusCode.OK, bclSubResp.StatusCode);

        var androidAfterSub = new HttpRequestMessage(HttpMethod.Get, "/api/media/stats");
        androidAfterSub.Headers.Authorization = new AuthenticationHeaderValue("Bearer", androidToken);
        Assert.Equal(HttpStatusCode.Unauthorized, (await _client.SendAsync(androidAfterSub)).StatusCode);

        // Stale iat blocked by sub tombstone, fresh iat allowed
        using (var scope = _factory.Services.CreateScope())
        {
            var svc = scope.ServiceProvider.GetRequiredService<IOidcSessionService>();
            var db = scope.ServiceProvider.GetRequiredService<AppDbContext>();
            var admin = await db.Users.FirstAsync(u => u.Username == "admin");

            var staleCreate = await svc.CreateSessionAsync(
                "android", admin, OidcTestWebApplicationFactory.TestAdminSub,
                OidcTestWebApplicationFactory.TestAuthority, "sid-stale",
                subRevokeTime.AddSeconds(-30), subRevokeTime.AddSeconds(-30));
            Assert.Equal(SessionCreationStatus.BlockedByTombstone, staleCreate.Status);

            var freshCreate = await svc.CreateSessionAsync(
                "android", admin, OidcTestWebApplicationFactory.TestAdminSub,
                OidcTestWebApplicationFactory.TestAuthority, "sid-fresh",
                subRevokeTime.AddSeconds(5), subRevokeTime.AddSeconds(5));
            Assert.Equal(SessionCreationStatus.Created, freshCreate.Status);
        }
    }

    [Fact]
    public async Task KillSwitch_BlocksHumanPasswordsAndLegacyAdminJwt_WhileIsolatingWorkerStrictly()
    {
        // 1. Human & bot password logins blocked (403)
        var adminLogin = await _client.PostAsJsonAsync("/api/auth/login", new { username = "admin", password = OidcTestWebApplicationFactory.TestAdminLegacyPassword });
        Assert.Equal(HttpStatusCode.Forbidden, adminLogin.StatusCode);

        var demoLogin = await _client.PostAsJsonAsync("/api/auth/login", new { username = "demo", password = "DemoPassword12345!" });
        Assert.Equal(HttpStatusCode.Forbidden, demoLogin.StatusCode);

        // 2. Legacy Admin JWT rejected (401) on both Authorization header and ?access_token=
        var legacyAdminJwt = MintRawJwt(1, "admin", "Admin");
        var jwtReq = new HttpRequestMessage(HttpMethod.Get, "/api/media/stats");
        jwtReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", legacyAdminJwt);
        Assert.Equal(HttpStatusCode.Unauthorized, (await _client.SendAsync(jwtReq)).StatusCode);

        var queryJwtResp = await _client.GetAsync($"/api/media/stream/1?access_token={Uri.EscapeDataString(legacyAdminJwt)}");
        Assert.Equal(HttpStatusCode.Unauthorized, queryJwtResp.StatusCode);

        // 3. Password management endpoints disabled even for authenticated OIDC admin
        var (webCookie, csrf) = await CompleteWebLoginAsync("sid-killswitch-check");
        var createUserReq = new HttpRequestMessage(HttpMethod.Post, "/api/users")
        {
            Content = JsonContent.Create(new { username = "newuser", password = "NewUserPassword12345!" })
        };
        createUserReq.Headers.Add("Cookie", $"webmusic_session={webCookie}");
        createUserReq.Headers.Add("Origin", OidcTestWebApplicationFactory.TestPublicOrigin);
        createUserReq.Headers.Add("X-CSRF-Token", csrf);
        Assert.Equal(HttpStatusCode.Forbidden, (await _client.SendAsync(createUserReq)).StatusCode);

        // 4. Dedicated Worker CAN login and access /api/enrichment/worker/*, but is FORBIDDEN everywhere else
        var workerLogin = await _client.PostAsJsonAsync("/api/auth/login", new
        {
            username = "catalog-worker-mac",
            password = OidcTestWebApplicationFactory.TestWorkerPassword
        });
        Assert.Equal(HttpStatusCode.OK, workerLogin.StatusCode);
        var workerToken = (await workerLogin.Content.ReadFromJsonAsync<JsonElement>()).GetProperty("token").GetString()!;

        var workerPreviewReq = new HttpRequestMessage(HttpMethod.Get, "/api/enrichment/worker/preview");
        workerPreviewReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", workerToken);
        Assert.Equal(HttpStatusCode.OK, (await _client.SendAsync(workerPreviewReq)).StatusCode);

        foreach (var forbiddenPath in new[] { "/api/media/stats", "/api/files/browse", "/api/credentials", "/api/users" })
        {
            var r = new HttpRequestMessage(HttpMethod.Get, forbiddenPath);
            r.Headers.Authorization = new AuthenticationHeaderValue("Bearer", workerToken);
            Assert.Equal(HttpStatusCode.Forbidden, (await _client.SendAsync(r)).StatusCode);
        }
    }

    [Fact]
    public async Task StreamTicket_IsScopedToSingleMediaAndInvalidatedWhenSessionRevoked()
    {
        var androidToken = await CompleteAndroidLoginAsync("sid-stream-ticket");

        int media1Id;
        int media2Id;
        using (var scope = _factory.Services.CreateScope())
        {
            var db = scope.ServiceProvider.GetRequiredService<AppDbContext>();
            var files = await db.MediaFiles.OrderBy(m => m.Id).Take(2).ToListAsync();
            media1Id = files[0].Id;
            media2Id = files[1].Id;
        }

        // Request ticket for media1
        var ticketReq = new HttpRequestMessage(HttpMethod.Post, $"/api/media/stream/{media1Id}/ticket");
        ticketReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", androidToken);
        var ticketResp = await _client.SendAsync(ticketReq);
        Assert.Equal(HttpStatusCode.OK, ticketResp.StatusCode);
        var ticket = (await ticketResp.Content.ReadFromJsonAsync<JsonElement>()).GetProperty("ticket").GetString()!;

        // Ticket MUST NOT work on media2 -> 401
        var wrongMediaResp = await _client.GetAsync($"/api/media/stream/{media2Id}?stream_ticket={Uri.EscapeDataString(ticket)}");
        Assert.Equal(HttpStatusCode.Unauthorized, wrongMediaResp.StatusCode);

        // Validate ticket directly via service while session is active -> valid
        using (var scope = _factory.Services.CreateScope())
        {
            var svc = scope.ServiceProvider.GetRequiredService<IStreamTicketService>();
            var ok = await svc.ValidateTicketAsync(ticket, media1Id);
            Assert.NotNull(ok);
            Assert.Equal(media1Id, ok!.MediaFileId);
        }

        // Revoke Android session -> ticket immediately invalidated!
        var logoutReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/logout");
        logoutReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", androidToken);
        Assert.Equal(HttpStatusCode.OK, (await _client.SendAsync(logoutReq)).StatusCode);

        var revokedTicketResp = await _client.GetAsync($"/api/media/stream/{media1Id}?stream_ticket={Uri.EscapeDataString(ticket)}");
        Assert.Equal(HttpStatusCode.Unauthorized, revokedTicketResp.StatusCode);
    }

    [Fact]
    public async Task SecurityHardening_PluginProxyStripsCredentialsAndSetCookie_AndCoverRejectsTraversal()
    {
        var (webCookie, csrf) = await CompleteWebLoginAsync("sid-hardening");

        int pluginId;
        using (var scope = _factory.Services.CreateScope())
        {
            var db = scope.ServiceProvider.GetRequiredService<AppDbContext>();
            pluginId = (await db.Plugins.FirstAsync()).Id;
        }

        var proxyReq = new HttpRequestMessage(HttpMethod.Get, $"/api/plugins/{pluginId}/proxy/search?keywords=test");
        proxyReq.Headers.Add("Cookie", $"webmusic_session={webCookie}");
        proxyReq.Headers.Add("X-CSRF-Token", csrf);
        var proxyResp = await _client.SendAsync(proxyReq);
        Assert.Equal(HttpStatusCode.OK, proxyResp.StatusCode);

        Assert.False(_factory.PluginHandler.LastRequestHeaders.ContainsKey("Cookie"));
        Assert.False(_factory.PluginHandler.LastRequestHeaders.ContainsKey("Authorization"));
        Assert.False(_factory.PluginHandler.LastRequestHeaders.ContainsKey("X-CSRF-Token"));
        Assert.False(proxyResp.Headers.Contains("Set-Cookie"));

        // Cover traversal must fail with 400
        var coverReq = new HttpRequestMessage(HttpMethod.Get, "/api/media/cover/..%2Fappsettings.json");
        coverReq.Headers.Add("Cookie", $"webmusic_session={webCookie}");
        var coverResp = await _client.SendAsync(coverReq);
        Assert.Equal(HttpStatusCode.BadRequest, coverResp.StatusCode);
    }

    [Fact]
    public async Task AuthStorageOutage_Returns503OnLogoutProtectedApiAndMe_NeverMisreports401()
    {
        using var outageFactory = _factory.WithWebHostBuilder(builder =>
        {
            builder.ConfigureServices(services =>
            {
                var desc = services.SingleOrDefault(d => d.ServiceType == typeof(IOidcSessionService));
                if (desc != null) services.Remove(desc);
                services.AddScoped<IOidcSessionService, FailingOidcSessionService>();
            });
        });

        using var outageClient = outageFactory.CreateClient(new WebApplicationFactoryClientOptions
        {
            AllowAutoRedirect = false,
            HandleCookies = false
        });

        // 1. Web Cookie logout during DB outage -> MUST return 503 (NOT 401, preventing fake logout)
        var webLogoutReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/logout");
        webLogoutReq.Headers.Add("Cookie", "webmusic_session=opaque-web-token-123");
        webLogoutReq.Headers.Add("Origin", OidcTestWebApplicationFactory.TestPublicOrigin);
        webLogoutReq.Headers.Add("X-CSRF-Token", "csrf-123");
        Assert.Equal(HttpStatusCode.ServiceUnavailable, (await outageClient.SendAsync(webLogoutReq)).StatusCode);

        // 2. Android Bearer logout during DB outage -> MUST return 503 (NOT 401)
        var androidLogoutReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/logout");
        androidLogoutReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", "opaque-android-token-456");
        Assert.Equal(HttpStatusCode.ServiceUnavailable, (await outageClient.SendAsync(androidLogoutReq)).StatusCode);

        // 3. Protected GET endpoint during DB outage -> MUST return 503
        var statsReq = new HttpRequestMessage(HttpMethod.Get, "/api/media/stats");
        statsReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", "opaque-android-token-456");
        Assert.Equal(HttpStatusCode.ServiceUnavailable, (await outageClient.SendAsync(statsReq)).StatusCode);

        // 4. /api/auth/me during DB outage -> MUST return 503 (not false authenticated=false)
        var meReq = new HttpRequestMessage(HttpMethod.Get, "/api/auth/me");
        meReq.Headers.Add("Cookie", "webmusic_session=opaque-web-token-123");
        Assert.Equal(HttpStatusCode.ServiceUnavailable, (await outageClient.SendAsync(meReq)).StatusCode);

        // 5. [AllowAnonymous] GET /api/media/stream/{id} during DB outage -> MUST return 503 (NEVER 401!)
        var streamBearerReq = new HttpRequestMessage(HttpMethod.Get, "/api/media/stream/1");
        streamBearerReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", "opaque-android-token-456");
        Assert.Equal(HttpStatusCode.ServiceUnavailable, (await outageClient.SendAsync(streamBearerReq)).StatusCode);

        var streamCookieReq = new HttpRequestMessage(HttpMethod.Get, "/api/media/stream/1");
        streamCookieReq.Headers.Add("Cookie", "webmusic_session=opaque-web-token-123");
        Assert.Equal(HttpStatusCode.ServiceUnavailable, (await outageClient.SendAsync(streamCookieReq)).StatusCode);

        // 5b. ?stream_ticket= backed by an OIDC session during DB outage -> MUST return 503 (NEVER 401!)
        string signedTicket;
        using (var ticketScope = outageFactory.Services.CreateScope())
        {
            var ticketSvc = ticketScope.ServiceProvider.GetRequiredService<IStreamTicketService>();
            signedTicket = ticketSvc.IssueTicket(1, 1, isAdmin: true, oidcSessionHash: "deadbeef").Ticket;
        }
        var streamTicketResp = await outageClient.GetAsync($"/api/media/stream/1?stream_ticket={Uri.EscapeDataString(signedTicket)}");
        Assert.Equal(HttpStatusCode.ServiceUnavailable, streamTicketResp.StatusCode);

        // 6. [AllowAnonymous] GET /api/files/download during DB outage -> MUST return 503 (NEVER 401!)
        var dlBearerReq = new HttpRequestMessage(HttpMethod.Get, "/api/files/download?sourceId=1&path=track1.flac");
        dlBearerReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", "opaque-android-token-456");
        Assert.Equal(HttpStatusCode.ServiceUnavailable, (await outageClient.SendAsync(dlBearerReq)).StatusCode);

        var dlCookieReq = new HttpRequestMessage(HttpMethod.Get, "/api/files/download?sourceId=1&path=track1.flac");
        dlCookieReq.Headers.Add("Cookie", "webmusic_session=opaque-web-token-123");
        Assert.Equal(HttpStatusCode.ServiceUnavailable, (await outageClient.SendAsync(dlCookieReq)).StatusCode);
    }

    [Fact]
    public async Task OidcSessionService_RetriesAndSucceeds_OnEfWrappedPostgres40001_InCreateSessionAndBcl()
    {
        var tempDbPath = Path.Combine(Path.GetTempPath(), $"webmusic_retry_test_{Guid.NewGuid():N}.db");
        try
        {
            var interceptor = new TransientSerializationFailureInterceptor(failuresToInject: 0);
            var options = new DbContextOptionsBuilder<AppDbContext>()
                .UseSqlite($"Data Source={tempDbPath}")
                .AddInterceptors(interceptor)
                .Options;

            var settings = new OidcAuthSettings
            {
                Enabled = true,
                Authority = OidcTestWebApplicationFactory.TestAuthority,
                ClientId = "cid",
                ClientSecret = "csec",
                PublicOrigin = OidcTestWebApplicationFactory.TestPublicOrigin,
                RedirectUri = $"{OidcTestWebApplicationFactory.TestPublicOrigin}/api/auth/oidc/callback",
                AndroidRedirectUri = $"{OidcTestWebApplicationFactory.TestPublicOrigin}/android/oauth2redirect",
                AllowedSubsCsv = OidcTestWebApplicationFactory.TestAdminSub
            };

            await using var db = new AppDbContext(options);
            await db.Database.EnsureCreatedAsync();

            var admin = new User { Username = "admin", PasswordHash = "hash", IsAdmin = true, Role = "Admin" };
            db.Users.Add(admin);
            await db.SaveChangesAsync();

            var svc = new OidcSessionService(db, new StaticOptionsMonitor<OidcAuthSettings>(settings), NullLogger<OidcSessionService>.Instance);

            // 1. Inject 2 consecutive EF-wrapped Postgres 40001 serialization failures during CreateSessionAsync -> succeeds on 3rd attempt
            interceptor.Arm(failuresToInject: 2);
            var created = await svc.CreateSessionAsync(
                "android", admin, OidcTestWebApplicationFactory.TestAdminSub,
                OidcTestWebApplicationFactory.TestAuthority, "sid-retry-1",
                DateTime.UtcNow, DateTime.UtcNow);
            Assert.Equal(SessionCreationStatus.Created, created.Status);
            Assert.NotNull(created.Session);
            Assert.Equal(2, interceptor.InjectedCount);

            // 2. Inject 2 consecutive EF-wrapped Postgres 40001 serialization failures during ProcessBackchannelLogoutAsync -> succeeds on 3rd attempt
            interceptor.Arm(failuresToInject: 2);
            var bclResult = await svc.ProcessBackchannelLogoutAsync(
                "jti-retry-1", DateTime.UtcNow.AddMinutes(5),
                OidcTestWebApplicationFactory.TestAdminSub, "sid-retry-1",
                DateTime.UtcNow);
            Assert.Equal(BackchannelLogoutStatus.Succeeded, bclResult);
            Assert.Equal(2, interceptor.InjectedCount);

            // Confirm session was actually revoked and jti was recorded cleanly after retries
            Assert.Null(await svc.ValidateAndTouchSessionAsync(created.Session!.RawToken, "android"));
            var replayResult = await svc.ProcessBackchannelLogoutAsync(
                "jti-retry-1", DateTime.UtcNow.AddMinutes(5),
                OidcTestWebApplicationFactory.TestAdminSub, "sid-retry-1",
                DateTime.UtcNow);
            Assert.Equal(BackchannelLogoutStatus.Replay, replayResult);
        }
        finally
        {
            SqliteConnection.ClearAllPools();
            try { if (File.Exists(tempDbPath)) File.Delete(tempDbPath); } catch { }
        }
    }

    private static string MintRawJwt(int userId, string username, string role)
    {
        var key = new SymmetricSecurityKey(Encoding.UTF8.GetBytes(OidcTestWebApplicationFactory.TestJwtKey));
        var creds = new SigningCredentials(key, SecurityAlgorithms.HmacSha256);
        var claims = new[]
        {
            new Claim(JwtRegisteredClaimNames.Sub, userId.ToString()),
            new Claim(JwtRegisteredClaimNames.Name, username),
            new Claim(ClaimTypes.Role, role),
            new Claim(JwtRegisteredClaimNames.Jti, Guid.NewGuid().ToString())
        };
        var token = new JwtSecurityToken(
            issuer: "WebMusicTest",
            audience: "WebMusicUserTest",
            claims: claims,
            expires: DateTime.UtcNow.AddHours(1),
            signingCredentials: creds);
        return new JwtSecurityTokenHandler().WriteToken(token);
    }
}

internal sealed class FailingOidcSessionService : IOidcSessionService
{
    private static Exception Outage() => new InvalidOperationException("Simulated PostgreSQL outage.");

    public Task<CreatedWebFlow?> CreateWebFlowAsync(string? returnUrl, CancellationToken ct = default) => throw Outage();
    public Task<CreatedAndroidFlow?> CreateAndroidFlowAsync(string codeChallenge, CancellationToken ct = default) => throw Outage();
    public Task<OidcAuthFlow?> ConsumeWebFlowAsync(string state, string flowCookie, CancellationToken ct = default) => throw Outage();
    public Task<OidcAuthFlow?> ConsumeAndroidFlowAsync(string state, string codeVerifier, CancellationToken ct = default) => throw Outage();
    public Task<SessionCreationResult> CreateSessionAsync(string clientType, User localUser, string sub, string issuer, string? idpSid, DateTime idTokenIatUtc, DateTime? authTimeUtc, CancellationToken ct = default) => throw Outage();
    public Task<OidcSession?> ValidateAndTouchSessionAsync(string rawToken, string? expectedClientType = null, CancellationToken ct = default) => throw Outage();
    public Task<OidcSession?> ValidateSessionByHashAsync(string sessionIdHash, CancellationToken ct = default) => throw Outage();
    public Task<OidcSession?> RefreshAndroidSessionAsync(string rawToken, CancellationToken ct = default) => throw Outage();
    public Task<bool> RevokeSessionByRawTokenAsync(string rawToken, string reason, CancellationToken ct = default) => throw Outage();
    public Task<bool> RevokeSessionByHashAsync(string sessionIdHash, string reason, CancellationToken ct = default) => throw Outage();
    public Task<BackchannelLogoutStatus> ProcessBackchannelLogoutAsync(string jti, DateTime jtiExpiresAtUtc, string? sub, string? sid, DateTime logoutIatUtc, CancellationToken ct = default) => throw Outage();
    public Task<int> CleanupExpiredAsync(CancellationToken ct = default) => throw Outage();
}

internal sealed class TransientSerializationFailureInterceptor : SaveChangesInterceptor
{
    private int _remainingFailures;
    public int InjectedCount { get; private set; }

    public TransientSerializationFailureInterceptor(int failuresToInject = 0)
    {
        _remainingFailures = failuresToInject;
    }

    public void Arm(int failuresToInject)
    {
        _remainingFailures = failuresToInject;
        InjectedCount = 0;
    }

    public override ValueTask<InterceptionResult<int>> SavingChangesAsync(
        DbContextEventData eventData,
        InterceptionResult<int> result,
        CancellationToken cancellationToken = default)
    {
        if (_remainingFailures > 0)
        {
            _remainingFailures--;
            InjectedCount++;
            var pg = new Npgsql.PostgresException(
                "could not serialize access due to concurrent update",
                "ERROR",
                "ERROR",
                Npgsql.PostgresErrorCodes.SerializationFailure);
            throw new DbUpdateException("Simulated EF-wrapped PostgreSQL serialization failure.", pg);
        }
        return base.SavingChangesAsync(eventData, result, cancellationToken);
    }
}
