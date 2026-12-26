using System.IdentityModel.Tokens.Jwt;
using System.Security.Claims;
using System.Text;
using System.Web;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Mvc;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Caching.Memory;
using Microsoft.Extensions.Options;
using Microsoft.IdentityModel.Tokens;
using WebMusic.Backend.Common;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;

namespace WebMusic.Backend.Controllers;

[Route("api/[controller]")]
[ApiController]
public class AuthController : ControllerBase
{
    private const int OidcStartRateLimitPerMinute = 20;

    private readonly AppDbContext _context;
    private readonly IConfiguration _configuration;
    private readonly IMemoryCache _cache;
    private readonly IOptionsMonitor<OidcAuthSettings> _oidcSettingsMonitor;
    private readonly IOidcSessionService _oidcSessionService;
    private readonly IOidcProviderClient _oidcProviderClient;
    private readonly IDeviceAuthService _deviceAuthService;
    private readonly ILogger<AuthController> _logger;

    public AuthController(
        AppDbContext context,
        IConfiguration configuration,
        IMemoryCache cache,
        IOptionsMonitor<OidcAuthSettings> oidcSettingsMonitor,
        IOidcSessionService oidcSessionService,
        IOidcProviderClient oidcProviderClient,
        IDeviceAuthService deviceAuthService,
        ILogger<AuthController> logger)
    {
        _context = context;
        _configuration = configuration;
        _cache = cache;
        _oidcSettingsMonitor = oidcSettingsMonitor;
        _oidcSessionService = oidcSessionService;
        _oidcProviderClient = oidcProviderClient;
        _deviceAuthService = deviceAuthService;
        _logger = logger;
    }

    private OidcAuthSettings OidcSettings => _oidcSettingsMonitor.CurrentValue;

    // =========================================================================
    // OIDC Discovery / Session Introspection
    // =========================================================================

    [AllowAnonymous]
    [HttpGet("config")]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public IActionResult GetAuthConfig()
    {
        var s = OidcSettings;
        return Ok(new
        {
            oidcEnabled = s.Enabled,
            legacyPasswordLoginEnabled = s.EffectiveLegacyPasswordLoginEnabled
        });
    }

    [AllowAnonymous]
    [HttpGet("me")]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public IActionResult Me()
    {
        if (HttpContext.Items.ContainsKey(WebMusicAuthSchemes.ItemAuthStoreUnavailable))
        {
            return StatusCode(StatusCodes.Status503ServiceUnavailable, new
            {
                error = "auth_storage_unavailable",
                message = "Authentication storage is temporarily unavailable. Please retry."
            });
        }

        if (User.Identity?.IsAuthenticated != true || User.IsInRole("Worker"))
        {
            return Ok(new
            {
                authenticated = false,
                oidcEnabled = OidcSettings.Enabled,
                legacyPasswordLoginEnabled = OidcSettings.EffectiveLegacyPasswordLoginEnabled
            });
        }

        var username = User.Identity.Name
            ?? User.FindFirst("name")?.Value
            ?? OidcSettings.LocalAdminUsername;
        var isAdmin = User.IsInRole("Admin");
        var authType = User.FindFirst(WebMusicAuthSchemes.ClaimAuthType)?.Value ?? "legacy_jwt";
        var csrfToken = string.Equals(authType, "oidc_web", StringComparison.Ordinal)
            ? User.FindFirst(WebMusicAuthSchemes.ClaimCsrfToken)?.Value
            : null;
        long? expiresAtEpochSec = long.TryParse(
            User.FindFirst(WebMusicAuthSchemes.ClaimSessionExpiresAt)?.Value,
            out var expSec) ? expSec : null;

        return Ok(new
        {
            authenticated = true,
            username,
            role = isAdmin ? "Admin" : "User",
            isAdmin,
            authType,
            csrfToken,
            expiresAtEpochSec,
            oidcEnabled = OidcSettings.Enabled,
            legacyPasswordLoginEnabled = OidcSettings.EffectiveLegacyPasswordLoginEnabled
        });
    }

    // =========================================================================
    // Web OIDC (Pocket ID Confidential Authorization Code + PKCE S256)
    // =========================================================================

    [AllowAnonymous]
    [HttpGet("oidc/login")]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public async Task<IActionResult> OidcLogin([FromQuery] string? returnUrl = null, CancellationToken ct = default)
    {
        if (!OidcSettings.Enabled) return NotFound();
        if (!TryConsumeRateLimit("oidc_web_start"))
        {
            return StatusCode(StatusCodes.Status429TooManyRequests, new { message = "Too many login attempts. Please retry shortly." });
        }

        OidcDiscoveryEndpoints endpoints;
        try
        {
            endpoints = await _oidcProviderClient.GetEndpointsAsync(ct);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to load OIDC discovery metadata for Web login.");
            return Redirect("/login?error=idp_unavailable");
        }

        var flow = await _oidcSessionService.CreateWebFlowAsync(returnUrl, ct);
        if (flow == null)
        {
            return StatusCode(StatusCodes.Status429TooManyRequests, new { message = "Too many active login flows. Please retry shortly." });
        }

        Response.Cookies.Append(OidcSettings.EffectiveFlowCookieName, flow.FlowCookie, BuildFlowCookieOptions(TimeSpan.FromSeconds(OidcSettings.FlowLifetimeSeconds)));

        var authorizeUrl = BuildAuthorizeUrl(
            endpoints.AuthorizationEndpoint,
            OidcSettings.RedirectUri,
            flow.State,
            flow.Nonce,
            flow.CodeChallenge);

        return Redirect(authorizeUrl);
    }

    [AllowAnonymous]
    [HttpGet("oidc/callback")]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public async Task<IActionResult> OidcCallback(
        [FromQuery] string? code = null,
        [FromQuery] string? state = null,
        [FromQuery] string? error = null,
        CancellationToken ct = default)
    {
        if (!OidcSettings.Enabled) return NotFound();

        var flowCookie = Request.Cookies[OidcSettings.EffectiveFlowCookieName];
        // Always clear the single-use flow cookie on every exit path.
        Response.Cookies.Delete(OidcSettings.EffectiveFlowCookieName, BuildFlowCookieOptions(TimeSpan.Zero));

        if (!string.IsNullOrWhiteSpace(error))
        {
            _logger.LogWarning("OIDC callback returned IdP error: {Error}", error);
            return Redirect("/login?error=access_denied");
        }

        if (string.IsNullOrWhiteSpace(code) || string.IsNullOrWhiteSpace(state) || string.IsNullOrWhiteSpace(flowCookie))
        {
            return Redirect("/login?error=invalid_callback");
        }

        var flow = await _oidcSessionService.ConsumeWebFlowAsync(state, flowCookie, ct);
        if (flow == null || string.IsNullOrWhiteSpace(flow.CodeVerifier))
        {
            return Redirect("/login?error=flow_expired");
        }

        OidcValidatedIdToken validated;
        try
        {
            var idToken = await _oidcProviderClient.ExchangeAuthorizationCodeAsync(code, flow.CodeVerifier, OidcSettings.RedirectUri, ct);
            validated = await _oidcProviderClient.ValidateIdTokenAsync(idToken, flow.Nonce, ct);
        }
        catch (UnauthorizedAccessException)
        {
            _logger.LogWarning("OIDC Web login denied: subject is not allowed.");
            return Redirect("/login?error=access_denied");
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "OIDC Web callback token exchange or ID token validation failed.");
            return Redirect("/login?error=auth_failed");
        }

        var adminUser = await ResolveLocalAdminUserAsync(ct);
        if (adminUser == null)
        {
            _logger.LogError("Local admin user '{Username}' was not found during OIDC callback.", OidcSettings.LocalAdminUsername);
            return Redirect("/login?error=auth_failed");
        }

        // Revoke any pre-existing Web session cookie on re-login (session rotation).
        if (Request.Cookies.TryGetValue(OidcSettings.EffectiveCookieName, out var oldCookie) && !string.IsNullOrWhiteSpace(oldCookie))
        {
            try { await _oidcSessionService.RevokeSessionByRawTokenAsync(oldCookie, "relogin", ct); } catch { }
        }

        var created = await _oidcSessionService.CreateSessionAsync(
            "web",
            adminUser,
            validated.Sub,
            validated.Issuer,
            validated.Sid,
            validated.IatUtc,
            validated.AuthTimeUtc,
            ct);

        if (created.Status != SessionCreationStatus.Created || created.Session == null)
        {
            _logger.LogWarning("OIDC Web session creation blocked by active revocation tombstone.");
            return Redirect("/login?error=session_revoked");
        }

        var maxAge = TimeSpan.FromMinutes(OidcSettings.WebSessionAbsoluteMinutes);
        Response.Cookies.Append(OidcSettings.EffectiveCookieName, created.Session.RawToken, BuildSessionCookieOptions(maxAge));

        var returnUrl = OidcSessionService.SanitizeReturnUrl(flow.ReturnUrl);
        return Redirect(returnUrl);
    }

    // =========================================================================
    // Android OIDC (Backend-Mediated Confidential PKCE + App Links)
    // =========================================================================

    [AllowAnonymous]
    [HttpPost("oidc/android/start")]
    [RequestSizeLimit(4096)]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public async Task<IActionResult> AndroidOidcStart([FromBody] AndroidOidcStartRequest request, CancellationToken ct = default)
    {
        if (!OidcSettings.Enabled) return NotFound();
        if (!ValidateAndroidEndpointGuards())
        {
            return StatusCode(StatusCodes.Status403Forbidden, new { message = "Forbidden." });
        }

        if (!TryConsumeRateLimit("oidc_android_start"))
        {
            return StatusCode(StatusCodes.Status429TooManyRequests, new { message = "Too many login attempts. Please retry shortly." });
        }

        if (request == null || string.IsNullOrWhiteSpace(request.CodeChallenge))
        {
            return BadRequest(new { message = "Invalid PKCE codeChallenge." });
        }

        OidcDiscoveryEndpoints endpoints;
        try
        {
            endpoints = await _oidcProviderClient.GetEndpointsAsync(ct);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Failed to load OIDC discovery metadata for Android login.");
            return StatusCode(StatusCodes.Status503ServiceUnavailable, new { message = "Identity provider is currently unavailable." });
        }

        var flow = await _oidcSessionService.CreateAndroidFlowAsync(request.CodeChallenge.Trim(), ct);
        if (flow == null)
        {
            return BadRequest(new { message = "Unable to initialize login flow." });
        }

        var authorizationUrl = BuildAuthorizeUrl(
            endpoints.AuthorizationEndpoint,
            OidcSettings.AndroidRedirectUri,
            flow.State,
            flow.Nonce,
            request.CodeChallenge.Trim());

        return Ok(new
        {
            authorizationUrl,
            state = flow.State,
            expiresInSeconds = flow.ExpiresInSeconds
        });
    }

    [AllowAnonymous]
    [HttpPost("oidc/android/exchange")]
    [RequestSizeLimit(4096)]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public async Task<IActionResult> AndroidOidcExchange([FromBody] AndroidOidcExchangeRequest request, CancellationToken ct = default)
    {
        if (!OidcSettings.Enabled) return NotFound();
        if (!ValidateAndroidEndpointGuards())
        {
            return StatusCode(StatusCodes.Status403Forbidden, new { message = "Forbidden." });
        }

        if (request == null ||
            string.IsNullOrWhiteSpace(request.Code) ||
            string.IsNullOrWhiteSpace(request.State) ||
            string.IsNullOrWhiteSpace(request.CodeVerifier))
        {
            return StatusCode(StatusCodes.Status403Forbidden, new { message = "Invalid exchange request." });
        }

        var flow = await _oidcSessionService.ConsumeAndroidFlowAsync(request.State.Trim(), request.CodeVerifier.Trim(), ct);
        if (flow == null)
        {
            return StatusCode(StatusCodes.Status403Forbidden, new { message = "Login flow expired or invalid." });
        }

        OidcValidatedIdToken validated;
        try
        {
            var idToken = await _oidcProviderClient.ExchangeAuthorizationCodeAsync(
                request.Code.Trim(),
                request.CodeVerifier.Trim(),
                OidcSettings.AndroidRedirectUri,
                ct);
            validated = await _oidcProviderClient.ValidateIdTokenAsync(idToken, flow.Nonce, ct);
        }
        catch (UnauthorizedAccessException)
        {
            _logger.LogWarning("OIDC Android login denied: subject is not allowed.");
            return StatusCode(StatusCodes.Status403Forbidden, new { message = "Account is not authorized for this service." });
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "OIDC Android exchange or ID token validation failed.");
            return StatusCode(StatusCodes.Status403Forbidden, new { message = "Authentication failed." });
        }

        var adminUser = await ResolveLocalAdminUserAsync(ct);
        if (adminUser == null)
        {
            _logger.LogError("Local admin user '{Username}' was not found during Android OIDC exchange.", OidcSettings.LocalAdminUsername);
            return StatusCode(StatusCodes.Status500InternalServerError, new { message = "Server configuration error." });
        }

        var created = await _oidcSessionService.CreateSessionAsync(
            "android",
            adminUser,
            validated.Sub,
            validated.Issuer,
            validated.Sid,
            validated.IatUtc,
            validated.AuthTimeUtc,
            ct);

        if (created.Status != SessionCreationStatus.Created || created.Session == null)
        {
            _logger.LogWarning("OIDC Android session creation blocked by active revocation tombstone.");
            return StatusCode(StatusCodes.Status403Forbidden, new { message = "Session has been revoked." });
        }

        var expiresAtUtc = created.Session.Session.ExpiresAtUtc;
        return Ok(new
        {
            token = created.Session.RawToken,
            username = adminUser.Username,
            role = "Admin",
            expiresAt = expiresAtUtc,
            expiresAtEpochSec = new DateTimeOffset(expiresAtUtc).ToUnixTimeSeconds()
        });
    }

    // =========================================================================
    // TV / Browserless Device QR & Login-Code Authorization (reuses Pocket ID)
    // =========================================================================

    [AllowAnonymous]
    [HttpPost("device/start")]
    [RequestSizeLimit(2048)]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public IActionResult DeviceAuthStart([FromBody] DeviceAuthStartRequest? request)
    {
        if (!ValidateAndroidEndpointGuards())
        {
            return StatusCode(StatusCodes.Status403Forbidden, new { message = "Forbidden." });
        }

        if (!TryConsumeRateLimit("device_auth_start", 15))
        {
            return StatusCode(StatusCodes.Status429TooManyRequests, new { message = "请求过于频繁，请稍后再试。" });
        }

        var clientIp = HttpContext.Connection.RemoteIpAddress?.ToString();
        var started = _deviceAuthService.Start(request?.DeviceName, clientIp);
        if (started == null)
        {
            return StatusCode(StatusCodes.Status503ServiceUnavailable, new { message = "当前等待授权设备过多，请稍后重试。" });
        }

        var publicOrigin = ResolvePublicOrigin();
        var verificationUrl = $"{publicOrigin}/tv-login";
        var verificationUrlComplete = $"{verificationUrl}?code={Uri.EscapeDataString(started.UserCode)}";

        return Ok(new
        {
            deviceCode = started.DeviceCode,
            userCode = started.UserCode,
            verificationUrl,
            verificationUrlComplete,
            expiresInSeconds = started.ExpiresInSeconds,
            intervalSeconds = started.IntervalSeconds,
            expiresAtEpochSec = new DateTimeOffset(started.ExpiresAtUtc).ToUnixTimeSeconds()
        });
    }

    [AllowAnonymous]
    [HttpPost("device/poll")]
    [RequestSizeLimit(2048)]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public async Task<IActionResult> DeviceAuthPoll([FromBody] DeviceAuthPollRequest? request, CancellationToken ct = default)
    {
        if (!ValidateAndroidEndpointGuards())
        {
            return StatusCode(StatusCodes.Status403Forbidden, new { message = "Forbidden." });
        }

        if (!TryConsumeRateLimit("device_auth_poll", 45))
        {
            return StatusCode(StatusCodes.Status429TooManyRequests, new { status = "slow_down", message = "轮询过于频繁。" });
        }

        if (request == null || string.IsNullOrWhiteSpace(request.DeviceCode))
        {
            return BadRequest(new { status = "not_found", message = "Missing deviceCode." });
        }

        var poll = _deviceAuthService.Poll(request.DeviceCode);
        if (poll.Status != DeviceAuthStatus.Approved || poll.Approver == null)
        {
            return Ok(new
            {
                status = ToDeviceStatusString(poll.Status),
                remainingSeconds = poll.RemainingSeconds,
                intervalSeconds = poll.IntervalSeconds
            });
        }

        var approver = poll.Approver;
        if (OidcSettings.Enabled)
        {
            if (!approver.IsOidcSession || string.IsNullOrWhiteSpace(approver.Sub) || string.IsNullOrWhiteSpace(approver.Issuer))
            {
                return Ok(new { status = "denied", message = "Invalid approver session." });
            }

            var adminUser = await ResolveLocalAdminUserAsync(ct);
            if (adminUser == null)
            {
                _logger.LogError("Local admin user '{Username}' not found during TV device auth poll.", OidcSettings.LocalAdminUsername);
                return StatusCode(StatusCodes.Status500InternalServerError, new { message = "Server configuration error." });
            }

            var created = await _oidcSessionService.CreateSessionAsync(
                "android",
                adminUser,
                approver.Sub,
                approver.Issuer,
                approver.IdpSid,
                approver.IdTokenIatUtc ?? DateTime.UtcNow,
                approver.AuthTimeUtc,
                ct);

            if (created.Status != SessionCreationStatus.Created || created.Session == null)
            {
                _logger.LogWarning("TV device auth session creation blocked by active revocation tombstone.");
                return Ok(new { status = "denied", message = "授权会话已吊销，请重新登录。" });
            }

            var expiresAtUtc = created.Session.Session.ExpiresAtUtc;
            return Ok(new
            {
                status = "approved",
                token = created.Session.RawToken,
                username = adminUser.Username,
                role = "Admin",
                expiresAt = expiresAtUtc,
                expiresAtEpochSec = new DateTimeOffset(expiresAtUtc).ToUnixTimeSeconds()
            });
        }
        else
        {
            var user = await _context.Users.FindAsync(new object[] { approver.LocalUserId }, ct);
            if (user == null)
            {
                return Ok(new { status = "denied", message = "Approver user not found." });
            }

            var jwt = GenerateJwtToken(user);
            var expiresAtUtc = DateTime.UtcNow.AddDays(30);
            return Ok(new
            {
                status = "approved",
                token = jwt,
                username = user.Username,
                role = user.Role,
                expiresAt = expiresAtUtc,
                expiresAtEpochSec = new DateTimeOffset(expiresAtUtc).ToUnixTimeSeconds()
            });
        }
    }

    [Authorize(Roles = "Admin")]
    [HttpGet("device/info")]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public IActionResult DeviceAuthInfo([FromQuery] string? code)
    {
        if (!TryConsumeRateLimit("device_auth_info", 30))
        {
            return StatusCode(StatusCodes.Status429TooManyRequests, new { message = "查询过于频繁，请稍后再试。" });
        }

        var info = _deviceAuthService.GetInfoByUserCode(code);
        if (info == null)
        {
            return NotFound(new { status = "not_found", message = "登录码无效或已过期，请刷新电视端二维码后重试。" });
        }

        return Ok(new
        {
            userCode = info.UserCode,
            deviceName = info.DeviceName,
            clientIp = info.ClientIp,
            status = ToDeviceStatusString(info.Status),
            remainingSeconds = info.RemainingSeconds,
            expiresAtEpochSec = new DateTimeOffset(info.ExpiresAtUtc).ToUnixTimeSeconds()
        });
    }

    [Authorize(Roles = "Admin")]
    [HttpPost("device/approve")]
    [RequestSizeLimit(1024)]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public async Task<IActionResult> DeviceAuthApprove([FromBody] DeviceAuthDecisionRequest? request, CancellationToken ct = default)
    {
        if (!TryConsumeRateLimit("device_auth_decision", 20))
        {
            return StatusCode(StatusCodes.Status429TooManyRequests, new { message = "操作过于频繁，请稍后再试。" });
        }

        if (request == null || string.IsNullOrWhiteSpace(request.Code))
        {
            return BadRequest(new { message = "请输入电视端显示的 8 位登录码。" });
        }

        DeviceApproverInfo approver;
        if (OidcSettings.Enabled)
        {
            var authType = User.FindFirst(WebMusicAuthSchemes.ClaimAuthType)?.Value;
            var sessionHash = User.FindFirst(WebMusicAuthSchemes.ClaimSessionHash)?.Value;
            if ((authType != "oidc_web" && authType != "oidc_android") || string.IsNullOrWhiteSpace(sessionHash))
            {
                return Unauthorized(new { message = "请先使用 Pocket ID (Passkey) 完成身份验证。" });
            }

            var liveSession = await _oidcSessionService.ValidateSessionByHashAsync(sessionHash, ct);
            if (liveSession == null)
            {
                return Unauthorized(new { message = "当前登录会话已失效，请重新使用 Pocket ID 登录。" });
            }

            approver = new DeviceApproverInfo(
                LocalUserId: liveSession.LocalUserId,
                Username: liveSession.Username,
                Sub: liveSession.Sub,
                Issuer: liveSession.Issuer,
                IdpSid: liveSession.IdpSid,
                IdTokenIatUtc: liveSession.IdTokenIatUtc,
                AuthTimeUtc: liveSession.AuthTimeUtc,
                IsOidcSession: true);
        }
        else
        {
            var userIdStr = User.FindFirst("sub")?.Value ?? User.FindFirst(ClaimTypes.NameIdentifier)?.Value;
            if (string.IsNullOrWhiteSpace(userIdStr) || !int.TryParse(userIdStr, out var userId))
            {
                return Unauthorized();
            }
            var user = await _context.Users.FindAsync(new object[] { userId }, ct);
            if (user == null) return Unauthorized();

            approver = new DeviceApproverInfo(
                LocalUserId: user.Id,
                Username: user.Username,
                Sub: null,
                Issuer: null,
                IdpSid: null,
                IdTokenIatUtc: null,
                AuthTimeUtc: null,
                IsOidcSession: false);
        }

        var result = _deviceAuthService.Approve(request.Code, approver);
        return result switch
        {
            DeviceAuthStatus.Approved => Ok(new { ok = true, status = "approved" }),
            DeviceAuthStatus.Expired => StatusCode(StatusCodes.Status410Gone, new { status = "expired", message = "登录码已过期，请刷新电视端二维码。" }),
            DeviceAuthStatus.Denied => Conflict(new { status = "denied", message = "该登录请求已被拒绝。" }),
            DeviceAuthStatus.Consumed => Conflict(new { status = "consumed", message = "该登录码已被使用。" }),
            _ => NotFound(new { status = "not_found", message = "登录码无效或已过期。" })
        };
    }

    [Authorize(Roles = "Admin")]
    [HttpPost("device/deny")]
    [RequestSizeLimit(1024)]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public IActionResult DeviceAuthDeny([FromBody] DeviceAuthDecisionRequest? request)
    {
        if (!TryConsumeRateLimit("device_auth_decision", 20))
        {
            return StatusCode(StatusCodes.Status429TooManyRequests, new { message = "操作过于频繁，请稍后再试。" });
        }

        if (request == null || string.IsNullOrWhiteSpace(request.Code))
        {
            return BadRequest(new { message = "缺少登录码。" });
        }

        var result = _deviceAuthService.Deny(request.Code);
        return result switch
        {
            DeviceAuthStatus.Denied => Ok(new { ok = true, status = "denied" }),
            DeviceAuthStatus.Expired => StatusCode(StatusCodes.Status410Gone, new { status = "expired", message = "登录码已过期。" }),
            DeviceAuthStatus.Consumed => Conflict(new { status = "consumed", message = "该登录码已被使用。" }),
            _ => NotFound(new { status = "not_found", message = "登录码无效或已过期。" })
        };
    }

    private string ResolvePublicOrigin()
    {
        if (!string.IsNullOrWhiteSpace(OidcSettings.NormalizedPublicOrigin))
        {
            return OidcSettings.NormalizedPublicOrigin;
        }
        return $"{Request.Scheme}://{Request.Host}".TrimEnd('/');
    }

    private static string ToDeviceStatusString(DeviceAuthStatus status) => status switch
    {
        DeviceAuthStatus.Pending => "pending",
        DeviceAuthStatus.Approved => "approved",
        DeviceAuthStatus.Denied => "denied",
        DeviceAuthStatus.Expired => "expired",
        DeviceAuthStatus.Consumed => "consumed",
        _ => "not_found"
    };

    // =========================================================================
    // OIDC Back-Channel Logout (OP -> RP)
    // =========================================================================

    [AllowAnonymous]
    [HttpPost("oidc/backchannel-logout")]
    [RequestSizeLimit(16384)]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public async Task<IActionResult> BackchannelLogout(CancellationToken ct = default)
    {
        if (!OidcSettings.Enabled) return NotFound();

        if (!Request.HasFormContentType)
        {
            return BadRequest(new { error = "invalid_request" });
        }

        var form = await Request.ReadFormAsync(ct);
        var logoutToken = form["logout_token"].FirstOrDefault();
        if (string.IsNullOrWhiteSpace(logoutToken))
        {
            return BadRequest(new { error = "invalid_request" });
        }

        OidcValidatedLogoutToken validated;
        try
        {
            validated = await _oidcProviderClient.ValidateLogoutTokenAsync(logoutToken, ct);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Rejected invalid OIDC backchannel logout token.");
            return BadRequest(new { error = "invalid_request" });
        }

        try
        {
            var result = await _oidcSessionService.ProcessBackchannelLogoutAsync(
                validated.Jti,
                validated.ExpUtc,
                validated.Sub,
                validated.Sid,
                validated.IatUtc,
                ct);

            if (result == BackchannelLogoutStatus.Replay)
            {
                _logger.LogWarning("Rejected replayed OIDC backchannel logout jti.");
                return BadRequest(new { error = "invalid_request" });
            }

            return Ok(new { ok = true });
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Backchannel logout persistence failed; returning 503 for OP retry.");
            return StatusCode(StatusCodes.Status503ServiceUnavailable, new { error = "temporarily_unavailable" });
        }
    }

    // =========================================================================
    // Unified Logout & Session Refresh
    // =========================================================================

    [Authorize]
    [HttpPost("logout")]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public async Task<IActionResult> Logout(CancellationToken ct = default)
    {
        var authType = User.FindFirst(WebMusicAuthSchemes.ClaimAuthType)?.Value;
        var sessionHash = User.FindFirst(WebMusicAuthSchemes.ClaimSessionHash)?.Value;

        if (!string.IsNullOrEmpty(sessionHash))
        {
            try
            {
                await _oidcSessionService.RevokeSessionByHashAsync(sessionHash, "user_logout", ct);
            }
            catch (Exception ex)
            {
                _logger.LogError(ex, "Failed to revoke OIDC session during logout.");
                return StatusCode(StatusCodes.Status503ServiceUnavailable, new { message = "Logout failed. Please retry." });
            }
        }

        string? endSessionUrl = null;
        if (string.Equals(authType, "oidc_web", StringComparison.Ordinal))
        {
            Response.Cookies.Delete(OidcSettings.EffectiveCookieName, BuildSessionCookieOptions(TimeSpan.Zero));

            if (OidcSettings.EndSessionRedirectEnabled)
            {
                try
                {
                    var endpoints = await _oidcProviderClient.GetEndpointsAsync(ct);
                    if (!string.IsNullOrWhiteSpace(endpoints.EndSessionEndpoint))
                    {
                        var query = HttpUtility.ParseQueryString(string.Empty);
                        query["client_id"] = OidcSettings.ClientId;
                        if (!string.IsNullOrWhiteSpace(OidcSettings.NormalizedPublicOrigin))
                        {
                            query["post_logout_redirect_uri"] = $"{OidcSettings.NormalizedPublicOrigin}/login";
                        }
                        var sep = endpoints.EndSessionEndpoint.Contains('?') ? "&" : "?";
                        endSessionUrl = $"{endpoints.EndSessionEndpoint}{sep}{query}";
                    }
                }
                catch (Exception ex)
                {
                    _logger.LogWarning(ex, "Unable to build OIDC end_session_endpoint URL during logout.");
                }
            }
        }

        return Ok(new { ok = true, endSessionUrl });
    }

    [Authorize]
    [HttpPost("refresh")]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public async Task<IActionResult> Refresh(CancellationToken ct = default)
    {
        var authType = User.FindFirst(WebMusicAuthSchemes.ClaimAuthType)?.Value;

        if (string.Equals(authType, "oidc_android", StringComparison.Ordinal))
        {
            var rawToken = ExtractBearerToken();
            if (string.IsNullOrWhiteSpace(rawToken)) return Unauthorized();

            var refreshed = await _oidcSessionService.RefreshAndroidSessionAsync(rawToken, ct);
            if (refreshed == null) return Unauthorized();

            return Ok(new
            {
                token = rawToken,
                username = refreshed.Username,
                role = "Admin",
                expiresAt = refreshed.ExpiresAtUtc,
                expiresAtEpochSec = new DateTimeOffset(refreshed.ExpiresAtUtc).ToUnixTimeSeconds()
            });
        }

        if (string.Equals(authType, "oidc_web", StringComparison.Ordinal))
        {
            var expStr = User.FindFirst(WebMusicAuthSchemes.ClaimSessionExpiresAt)?.Value;
            long? expSec = long.TryParse(expStr, out var parsed) ? parsed : null;
            return Ok(new
            {
                ok = true,
                csrfToken = User.FindFirst(WebMusicAuthSchemes.ClaimCsrfToken)?.Value,
                expiresAtEpochSec = expSec
            });
        }

        if (!OidcSettings.EffectiveLegacyJwtEnabled)
        {
            return StatusCode(StatusCodes.Status403Forbidden, new { message = "Legacy JWT refresh is disabled." });
        }

        var userIdStr = User.FindFirst("sub")?.Value ?? User.FindFirst(ClaimTypes.NameIdentifier)?.Value;
        if (string.IsNullOrEmpty(userIdStr) || !int.TryParse(userIdStr, out int userId))
        {
            return Unauthorized();
        }

        var user = await _context.Users.FindAsync(new object[] { userId }, ct);
        if (user == null) return Unauthorized();

        var token = GenerateJwtToken(user);
        return Ok(new { token });
    }

    // =========================================================================
    // Password Login (Worker-only when LegacyPasswordLoginEnabled = false)
    // =========================================================================

    [AllowAnonymous]
    [HttpPost("login")]
    [ResponseCache(NoStore = true, Location = ResponseCacheLocation.None)]
    public async Task<IActionResult> Login([FromBody] LoginRequest request)
    {
        var legacyHumanEnabled = OidcSettings.EffectiveLegacyPasswordLoginEnabled;
        var user = await _context.Users.SingleOrDefaultAsync(u => u.Username == request.Username);

        // When human password login is disabled, ONLY least-privilege Worker nodes may authenticate here.
        if (!legacyHumanEnabled && (user == null || !string.Equals(user.Role, "Worker", StringComparison.Ordinal)))
        {
            return StatusCode(StatusCodes.Status403Forbidden, new
            {
                error = "password_login_disabled",
                message = "Password login is disabled. Please sign in with Pocket ID."
            });
        }

        var failKey = $"login_fail_{request.Username}";
        _cache.TryGetValue(failKey, out int failedCount);

        if (failedCount >= 3)
        {
            if (string.IsNullOrEmpty(request.CaptchaId) ||
                string.IsNullOrEmpty(request.CaptchaAnswer))
            {
                return GenerateCaptchaResponse("验证码必填");
            }

            var captchaKey = $"captcha_{request.CaptchaId}";
            if (!_cache.TryGetValue(captchaKey, out int expectedAnswer))
            {
                return GenerateCaptchaResponse("验证码已过期");
            }

            if (!int.TryParse(request.CaptchaAnswer, out int userAnswer) || userAnswer != expectedAnswer)
            {
                return GenerateCaptchaResponse("验证码错误");
            }

            _cache.Remove(captchaKey);
        }

        var needsPasswordUpgrade = false;
        var passwordValid = user != null && PasswordService.Verify(user.PasswordHash, request.Password, out needsPasswordUpgrade);
        if (!passwordValid)
        {
            failedCount++;
            _cache.Set(failKey, failedCount, TimeSpan.FromMinutes(15));

            if (failedCount >= 3)
            {
                return GenerateCaptchaResponse("用户名或密码错误");
            }
            return Unauthorized("Invalid credentials");
        }

        _cache.Remove(failKey);

        if (needsPasswordUpgrade)
        {
            user!.PasswordHash = PasswordService.Hash(request.Password);
            await _context.SaveChangesAsync();
        }

        var token = GenerateJwtToken(user!);
        return Ok(new { token });
    }

    [Authorize]
    [HttpPost("change-password")]
    public async Task<IActionResult> ChangePassword([FromBody] ChangePasswordRequest request)
    {
        if (!OidcSettings.EffectiveLegacyPasswordLoginEnabled)
        {
            return StatusCode(StatusCodes.Status403Forbidden, new
            {
                message = "Password management is disabled while Pocket ID SSO is enabled."
            });
        }

        var userIdStr = User.FindFirst("sub")?.Value ?? User.FindFirst(ClaimTypes.NameIdentifier)?.Value;
        if (string.IsNullOrEmpty(userIdStr) || !int.TryParse(userIdStr, out int userId))
        {
            return Unauthorized();
        }

        var user = await _context.Users.FindAsync(userId);
        if (user == null) return NotFound("User not found");

        if (!PasswordService.Verify(user.PasswordHash, request.OldPassword, out _))
        {
            return BadRequest("Incorrect old password");
        }

        if (request.NewPassword.Length < 12) return BadRequest("Password must be at least 12 characters.");
        user.PasswordHash = PasswordService.Hash(request.NewPassword);
        await _context.SaveChangesAsync();

        return Ok(new { message = "Password updated successfully" });
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private async Task<User?> ResolveLocalAdminUserAsync(CancellationToken ct)
    {
        var targetUsername = OidcSettings.LocalAdminUsername;
        return await _context.Users
            .FirstOrDefaultAsync(u => u.Username == targetUsername && (u.IsAdmin || u.Role == "Admin"), ct);
    }

    private bool ValidateAndroidEndpointGuards()
    {
        if (Request.QueryString.HasValue)
            return false;
        if (Request.Headers.ContainsKey("Cookie") || Request.Cookies.Count > 0)
            return false;
        if (Request.Headers.ContainsKey("Authorization"))
            return false;

        var origin = Request.Headers["Origin"].FirstOrDefault();
        if (!string.IsNullOrWhiteSpace(origin))
        {
            var trimmed = origin.Trim().TrimEnd('/');
            if (string.Equals(trimmed, "null", StringComparison.OrdinalIgnoreCase))
                return false;
            if (!OidcSettings.GetAllowedOriginSet().Contains(trimmed))
                return false;
        }

        return true;
    }

    private bool TryConsumeRateLimit(string bucket, int maxPerMinute = OidcStartRateLimitPerMinute)
    {
        var ip = HttpContext.Connection.RemoteIpAddress?.ToString() ?? "unknown";
        var key = $"rl:{bucket}:{ip}";
        var count = _cache.GetOrCreate(key, entry =>
        {
            entry.AbsoluteExpirationRelativeToNow = TimeSpan.FromMinutes(1);
            return 0;
        });

        if (count >= maxPerMinute)
        {
            return false;
        }

        _cache.Set(key, count + 1, TimeSpan.FromMinutes(1));
        return true;
    }

    private string BuildAuthorizeUrl(
        string authorizationEndpoint,
        string redirectUri,
        string state,
        string nonce,
        string codeChallenge)
    {
        var query = HttpUtility.ParseQueryString(string.Empty);
        query["client_id"] = OidcSettings.ClientId;
        query["redirect_uri"] = redirectUri;
        query["response_type"] = "code";
        query["response_mode"] = "query";
        query["scope"] = "openid profile";
        query["state"] = state;
        query["nonce"] = nonce;
        query["code_challenge"] = codeChallenge;
        query["code_challenge_method"] = "S256";

        var separator = authorizationEndpoint.Contains('?') ? "&" : "?";
        return $"{authorizationEndpoint}{separator}{query}";
    }

    private CookieOptions BuildSessionCookieOptions(TimeSpan maxAge) => new()
    {
        HttpOnly = true,
        Secure = OidcSettings.CookieSecure,
        SameSite = SameSiteMode.Lax,
        Path = "/",
        IsEssential = true,
        MaxAge = maxAge > TimeSpan.Zero ? maxAge : null
    };

    private CookieOptions BuildFlowCookieOptions(TimeSpan maxAge) => new()
    {
        HttpOnly = true,
        Secure = OidcSettings.CookieSecure,
        SameSite = SameSiteMode.Lax,
        Path = "/",
        IsEssential = true,
        MaxAge = maxAge > TimeSpan.Zero ? maxAge : null
    };

    private string? ExtractBearerToken()
    {
        var raw = Request.Headers["Authorization"].FirstOrDefault();
        if (string.IsNullOrWhiteSpace(raw) || !raw.StartsWith("Bearer ", StringComparison.OrdinalIgnoreCase))
            return null;
        return raw.Substring("Bearer ".Length).Trim();
    }

    private IActionResult GenerateCaptchaResponse(string message)
    {
        string[] cnNums = { "零", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十" };
        var rnd = new Random();
        int a = rnd.Next(0, 11);
        int b = rnd.Next(a, 11);

        var answer = b - a;
        var questionText = $"{cnNums[a]} {cnNums[b]}";
        var captchaId = Guid.NewGuid().ToString("N");

        _cache.Set($"captcha_{captchaId}", answer, TimeSpan.FromMinutes(5));

        return Unauthorized(new
        {
            message,
            captchaRequired = true,
            captchaId,
            captchaText = questionText
        });
    }

    private string GenerateJwtToken(User user)
    {
        var keyStr = _configuration["Jwt:Key"] ?? "YOUR_SECURE_SECRET_KEY_MUST_BE_LONG_ENOUGH";
        var key = new SymmetricSecurityKey(Encoding.UTF8.GetBytes(keyStr));
        var creds = new SigningCredentials(key, SecurityAlgorithms.HmacSha256);

        var claims = new List<Claim>
        {
            new Claim(JwtRegisteredClaimNames.Sub, user.Id.ToString()),
            new Claim(JwtRegisteredClaimNames.Name, user.Username),
            new Claim(JwtRegisteredClaimNames.Jti, Guid.NewGuid().ToString())
        };

        if (user.Role == "Worker")
        {
            claims.Add(new Claim(ClaimTypes.Role, "Worker"));
            claims.Add(new Claim("worker_node", user.Username));
        }
        else if (user.Role == "Admin" || user.IsAdmin)
        {
            claims.Add(new Claim(ClaimTypes.Role, "Admin"));
        }
        else if (user.Username == "demo" || user.Role == "Demo")
        {
            claims.Add(new Claim(ClaimTypes.Role, "Demo"));
        }
        else
        {
            claims.Add(new Claim(ClaimTypes.Role, "User"));
        }

        var token = new JwtSecurityToken(
            issuer: _configuration["Jwt:Issuer"],
            audience: _configuration["Jwt:Audience"],
            claims: claims,
            expires: user.Role == "Worker" ? DateTime.UtcNow.AddDays(1) : DateTime.UtcNow.AddDays(30),
            signingCredentials: creds
        );

        return new JwtSecurityTokenHandler().WriteToken(token);
    }
}

public class ChangePasswordRequest
{
    public required string OldPassword { get; set; }
    public required string NewPassword { get; set; }
}

public class LoginRequest
{
    public required string Username { get; set; }
    public required string Password { get; set; }
    public string? CaptchaId { get; set; }
    public string? CaptchaAnswer { get; set; }
}

public class AndroidOidcStartRequest
{
    public required string CodeChallenge { get; set; }
}

public class AndroidOidcExchangeRequest
{
    public required string Code { get; set; }
    public required string State { get; set; }
    public required string CodeVerifier { get; set; }
}

public class DeviceAuthStartRequest
{
    public string? DeviceName { get; set; }
}

public class DeviceAuthPollRequest
{
    public required string DeviceCode { get; set; }
}

public class DeviceAuthDecisionRequest
{
    public required string Code { get; set; }
}
