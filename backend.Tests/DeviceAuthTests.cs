using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Text.Json;
using System.Web;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.Extensions.DependencyInjection;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

public sealed class DeviceAuthServiceUnitTests
{
    [Fact]
    public void NormalizeUserCode_HandlesCaseSpacesHyphensAndInvalidChars()
    {
        Assert.Equal("ABCD-EFGH", DeviceAuthService.NormalizeUserCode("abcdefgh"));
        Assert.Equal("ABCD-EFGH", DeviceAuthService.NormalizeUserCode(" abcd - efgh "));
        Assert.Equal("2345-6789", DeviceAuthService.NormalizeUserCode("2345-6789"));
        Assert.Null(DeviceAuthService.NormalizeUserCode("0000-0000")); // 0 excluded
        Assert.Null(DeviceAuthService.NormalizeUserCode("OOOO-1111")); // O/1 excluded
        Assert.Null(DeviceAuthService.NormalizeUserCode("ABC-DEF"));   // wrong length
        Assert.Null(DeviceAuthService.NormalizeUserCode(""));
    }

    [Fact]
    public void Lifecycle_StartApproveSingleUseConsumeAndReplayRejected()
    {
        var now = new DateTime(2026, 12, 26, 4, 0, 0, DateTimeKind.Utc);
        var svc = new DeviceAuthService(() => now);

        var started = svc.Start("Skyworth 7R301_A5P", "10.67.89.151");
        Assert.NotNull(started);
        Assert.Matches("^[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}$", started!.UserCode);
        Assert.True(started.DeviceCode.Length >= 32);

        // Pending before approval
        var p1 = svc.Poll(started.DeviceCode);
        Assert.Equal(DeviceAuthStatus.Pending, p1.Status);
        Assert.Null(p1.Approver);

        var info = svc.GetInfoByUserCode(started.UserCode.Replace("-", "").ToLowerInvariant());
        Assert.NotNull(info);
        Assert.Equal("Skyworth 7R301_A5P", info!.DeviceName);
        Assert.Equal(DeviceAuthStatus.Pending, info.Status);

        // Approve
        var approver = new DeviceApproverInfo(1, "admin", "sub-1", "https://auth.maifeipin.com", "sid-1", now, now, true);
        Assert.Equal(DeviceAuthStatus.Approved, svc.Approve(started.UserCode, approver));

        // First poll consumes atomically
        var p2 = svc.Poll(started.DeviceCode);
        Assert.Equal(DeviceAuthStatus.Approved, p2.Status);
        Assert.NotNull(p2.Approver);
        Assert.Equal("sub-1", p2.Approver!.Sub);

        // Replay poll rejected as consumed
        var p3 = svc.Poll(started.DeviceCode);
        Assert.Equal(DeviceAuthStatus.Consumed, p3.Status);
        Assert.Null(p3.Approver);

        // Re-approving consumed code fails
        Assert.Equal(DeviceAuthStatus.Consumed, svc.Approve(started.UserCode, approver));
    }

    [Fact]
    public void ExpiryAndDeny_EnforcedDeterministically()
    {
        var now = new DateTime(2026, 12, 26, 4, 0, 0, DateTimeKind.Utc);
        var svc = new DeviceAuthService(() => now);

        var s1 = svc.Start("TV-1", null)!;
        Assert.Equal(DeviceAuthStatus.Denied, svc.Deny(s1.UserCode));
        Assert.Equal(DeviceAuthStatus.Denied, svc.Poll(s1.DeviceCode).Status);
        var approver = new DeviceApproverInfo(1, "admin", "sub-1", "https://auth.maifeipin.com", null, now, now, true);
        Assert.Equal(DeviceAuthStatus.Denied, svc.Approve(s1.UserCode, approver));

        var s2 = svc.Start("TV-2", null)!;
        now = now.AddSeconds(DeviceAuthService.DefaultLifetimeSeconds + 1);
        Assert.Equal(DeviceAuthStatus.Expired, svc.Poll(s2.DeviceCode).Status);
        Assert.Equal(DeviceAuthStatus.Expired, svc.Approve(s2.UserCode, approver));
    }
}

public sealed class DeviceAuthIntegrationTests : IAsyncLifetime
{
    private readonly OidcTestWebApplicationFactory _factory = new();
    private HttpClient _client = null!;

    public Task InitializeAsync()
    {
        _client = _factory.CreateClient(new WebApplicationFactoryClientOptions
        {
            AllowAutoRedirect = false,
            HandleCookies = false
        });
        return Task.CompletedTask;
    }

    public Task DisposeAsync()
    {
        _client.Dispose();
        _factory.Dispose();
        return Task.CompletedTask;
    }

    private async Task<(string sessionCookie, string csrfToken)> SignInWebAdminAsync()
    {
        var loginResp = await _client.GetAsync("/api/auth/oidc/login?returnUrl=%2Ftv-login");
        Assert.Equal(HttpStatusCode.Redirect, loginResp.StatusCode);

        var flowCookie = ExtractCookiePair(loginResp, "webmusic_oidc_flow");
        var authLocation = loginResp.Headers.Location!;
        var query = HttpUtility.ParseQueryString(authLocation.Query);
        var state = query["state"]!;

        using var cbReq = new HttpRequestMessage(HttpMethod.Get, $"/api/auth/oidc/callback?code=tv-passkey-code&state={Uri.EscapeDataString(state)}");
        cbReq.Headers.Add("Cookie", flowCookie);
        var cbResp = await _client.SendAsync(cbReq);
        Assert.Equal(HttpStatusCode.Redirect, cbResp.StatusCode);
        Assert.Equal("/tv-login", cbResp.Headers.Location!.OriginalString);

        var sessionCookie = ExtractCookiePair(cbResp, "webmusic_session");

        using var meReq = new HttpRequestMessage(HttpMethod.Get, "/api/auth/me");
        meReq.Headers.Add("Cookie", sessionCookie);
        var meResp = await _client.SendAsync(meReq);
        meResp.EnsureSuccessStatusCode();
        using var meDoc = JsonDocument.Parse(await meResp.Content.ReadAsStringAsync());
        var csrfToken = meDoc.RootElement.GetProperty("csrfToken").GetString()!;
        return (sessionCookie, csrfToken);
    }

    private static string ExtractCookiePair(HttpResponseMessage response, string cookieName)
    {
        Assert.True(response.Headers.TryGetValues("Set-Cookie", out var values));
        foreach (var raw in values!)
        {
            var firstPart = raw.Split(';')[0].Trim();
            if (firstPart.StartsWith(cookieName + "=", StringComparison.Ordinal))
            {
                return firstPart;
            }
        }
        throw new InvalidOperationException($"Cookie {cookieName} not found.");
    }

    [Fact]
    public async Task EndToEnd_TvStart_WebPasskeyApprove_TvPollReceivesUsableOidcSession()
    {
        // 1. TV starts device auth flow (no Cookie / Authorization)
        var startResp = await _client.PostAsJsonAsync("/api/auth/device/start", new { deviceName = "Skyworth 7R301_A5P" });
        Assert.Equal(HttpStatusCode.OK, startResp.StatusCode);
        using var startDoc = JsonDocument.Parse(await startResp.Content.ReadAsStringAsync());
        var deviceCode = startDoc.RootElement.GetProperty("deviceCode").GetString()!;
        var userCode = startDoc.RootElement.GetProperty("userCode").GetString()!;
        var verifyUrlComplete = startDoc.RootElement.GetProperty("verificationUrlComplete").GetString()!;
        Assert.Equal($"{OidcTestWebApplicationFactory.TestPublicOrigin}/tv-login?code={Uri.EscapeDataString(userCode)}", verifyUrlComplete);

        // 2. TV polls while pending
        var pollPendingResp = await _client.PostAsJsonAsync("/api/auth/device/poll", new { deviceCode });
        Assert.Equal(HttpStatusCode.OK, pollPendingResp.StatusCode);
        using var pollPendingDoc = JsonDocument.Parse(await pollPendingResp.Content.ReadAsStringAsync());
        Assert.Equal("pending", pollPendingDoc.RootElement.GetProperty("status").GetString());

        // 3. Unauthenticated info/approve rejected with 401
        var unauthInfo = await _client.GetAsync($"/api/auth/device/info?code={Uri.EscapeDataString(userCode)}");
        Assert.Equal(HttpStatusCode.Unauthorized, unauthInfo.StatusCode);

        // 4. Phone signs in with Web Pocket ID Passkey
        var (sessionCookie, csrfToken) = await SignInWebAdminAsync();

        // 5. Phone queries device info
        using (var infoReq = new HttpRequestMessage(HttpMethod.Get, $"/api/auth/device/info?code={Uri.EscapeDataString(userCode)}"))
        {
            infoReq.Headers.Add("Cookie", sessionCookie);
            var infoResp = await _client.SendAsync(infoReq);
            Assert.Equal(HttpStatusCode.OK, infoResp.StatusCode);
            using var infoDoc = JsonDocument.Parse(await infoResp.Content.ReadAsStringAsync());
            Assert.Equal("Skyworth 7R301_A5P", infoDoc.RootElement.GetProperty("deviceName").GetString());
            Assert.Equal("pending", infoDoc.RootElement.GetProperty("status").GetString());
        }

        // 6. Approve WITHOUT CSRF header must fail with 403
        using (var badApproveReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/device/approve")
        {
            Content = JsonContent.Create(new { code = userCode })
        })
        {
            badApproveReq.Headers.Add("Cookie", sessionCookie);
            badApproveReq.Headers.Add("Origin", OidcTestWebApplicationFactory.TestPublicOrigin);
            var badResp = await _client.SendAsync(badApproveReq);
            Assert.Equal(HttpStatusCode.Forbidden, badResp.StatusCode);
        }

        // 7. Approve WITH valid Cookie + Origin + X-CSRF-Token succeeds
        using (var approveReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/device/approve")
        {
            Content = JsonContent.Create(new { code = userCode })
        })
        {
            approveReq.Headers.Add("Cookie", sessionCookie);
            approveReq.Headers.Add("Origin", OidcTestWebApplicationFactory.TestPublicOrigin);
            approveReq.Headers.Add("X-CSRF-Token", csrfToken);
            var approveResp = await _client.SendAsync(approveReq);
            Assert.Equal(HttpStatusCode.OK, approveResp.StatusCode);
        }

        // 8. TV polls -> receives real revocable opaque OIDC session token
        var pollApprovedResp = await _client.PostAsJsonAsync("/api/auth/device/poll", new { deviceCode });
        Assert.Equal(HttpStatusCode.OK, pollApprovedResp.StatusCode);
        using var pollApprovedDoc = JsonDocument.Parse(await pollApprovedResp.Content.ReadAsStringAsync());
        Assert.Equal("approved", pollApprovedDoc.RootElement.GetProperty("status").GetString());
        var tvToken = pollApprovedDoc.RootElement.GetProperty("token").GetString()!;
        Assert.False(string.IsNullOrWhiteSpace(tvToken));
        Assert.DoesNotContain('.', tvToken); // opaque OIDC session token, not legacy JWT

        // 9. Replay poll with same deviceCode must be rejected as consumed
        var replayResp = await _client.PostAsJsonAsync("/api/auth/device/poll", new { deviceCode });
        Assert.Equal(HttpStatusCode.OK, replayResp.StatusCode);
        using var replayDoc = JsonDocument.Parse(await replayResp.Content.ReadAsStringAsync());
        Assert.Equal("consumed", replayDoc.RootElement.GetProperty("status").GetString());

        // 10. TV token authenticates against /api/auth/me as Admin (oidc_android)
        using var tvMeReq = new HttpRequestMessage(HttpMethod.Get, "/api/auth/me");
        tvMeReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", tvToken);
        var tvMeResp = await _client.SendAsync(tvMeReq);
        Assert.Equal(HttpStatusCode.OK, tvMeResp.StatusCode);
        using var tvMeDoc = JsonDocument.Parse(await tvMeResp.Content.ReadAsStringAsync());
        Assert.True(tvMeDoc.RootElement.GetProperty("authenticated").GetBoolean());
        Assert.Equal("oidc_android", tvMeDoc.RootElement.GetProperty("authType").GetString());
        Assert.Equal("admin", tvMeDoc.RootElement.GetProperty("username").GetString());
    }

    [Fact]
    public async Task DeviceStartAndPoll_RejectCookiesAndUntrustedOrigin()
    {
        using var reqWithCookie = new HttpRequestMessage(HttpMethod.Post, "/api/auth/device/start")
        {
            Content = JsonContent.Create(new { deviceName = "BadTV" })
        };
        reqWithCookie.Headers.Add("Cookie", "webmusic_session=abc");
        var resp1 = await _client.SendAsync(reqWithCookie);
        Assert.Equal(HttpStatusCode.Forbidden, resp1.StatusCode);

        using var reqBadOrigin = new HttpRequestMessage(HttpMethod.Post, "/api/auth/device/poll")
        {
            Content = JsonContent.Create(new { deviceCode = "0123456789abcdef0123456789abcdef" })
        };
        reqBadOrigin.Headers.Add("Origin", "https://evil.example.com");
        var resp2 = await _client.SendAsync(reqBadOrigin);
        Assert.Equal(HttpStatusCode.Forbidden, resp2.StatusCode);
    }

    [Fact]
    public async Task WebDeny_PropagatesDeniedToTvPoll()
    {
        var startResp = await _client.PostAsJsonAsync("/api/auth/device/start", new { deviceName = "Unknown TV" });
        using var startDoc = JsonDocument.Parse(await startResp.Content.ReadAsStringAsync());
        var deviceCode = startDoc.RootElement.GetProperty("deviceCode").GetString()!;
        var userCode = startDoc.RootElement.GetProperty("userCode").GetString()!;

        var (sessionCookie, csrfToken) = await SignInWebAdminAsync();
        using var denyReq = new HttpRequestMessage(HttpMethod.Post, "/api/auth/device/deny")
        {
            Content = JsonContent.Create(new { code = userCode })
        };
        denyReq.Headers.Add("Cookie", sessionCookie);
        denyReq.Headers.Add("Origin", OidcTestWebApplicationFactory.TestPublicOrigin);
        denyReq.Headers.Add("X-CSRF-Token", csrfToken);
        var denyResp = await _client.SendAsync(denyReq);
        Assert.Equal(HttpStatusCode.OK, denyResp.StatusCode);

        var pollResp = await _client.PostAsJsonAsync("/api/auth/device/poll", new { deviceCode });
        using var pollDoc = JsonDocument.Parse(await pollResp.Content.ReadAsStringAsync());
        Assert.Equal("denied", pollDoc.RootElement.GetProperty("status").GetString());
    }
}
