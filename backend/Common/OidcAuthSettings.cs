namespace WebMusic.Backend.Common;

public sealed class OidcAuthSettings
{
    public const string SectionName = "OidcAuth";

    public bool Enabled { get; set; } = false;

    /// <summary>
    /// Controls interactive human password login, change-password, and user password management.
    /// Defaults to true when OIDC is disabled; set false in production once Pocket ID is enabled.
    /// Worker nodes (Role=Worker) remain strictly isolated to WorkerEnrichmentController.
    /// </summary>
    public bool? LegacyPasswordLoginEnabled { get; set; }

    /// <summary>
    /// Controls legacy human (Admin/User/Demo) JWT bearer &amp; query access_token authentication.
    /// Defaults to true when OIDC is disabled; set false in production once Pocket ID is enabled.
    /// </summary>
    public bool? LegacyJwtEnabled { get; set; }

    public string Authority { get; set; } = string.Empty;
    public string ClientId { get; set; } = string.Empty;
    public string ClientSecret { get; set; } = string.Empty;
    public string PublicOrigin { get; set; } = string.Empty;
    public string RedirectUri { get; set; } = string.Empty;
    public string AndroidRedirectUri { get; set; } = string.Empty;

    public List<string> AllowedSubs { get; set; } = new();
    public string? AllowedSubsCsv { get; set; }

    public List<string> AllowedOrigins { get; set; } = new();
    public string? AllowedOriginsCsv { get; set; }

    public string LocalAdminUsername { get; set; } = "admin";
    public bool CookieSecure { get; set; } = true;
    public string CookieName { get; set; } = "__Host-webmusic_session";
    public string FlowCookieName { get; set; } = "__Host-webmusic_oidc_flow";

    public int FlowLifetimeSeconds { get; set; } = 300;
    public int MaxInFlightFlows { get; set; } = 256;
    public int AuthTimeSkewSeconds { get; set; } = 120;
    public int LogoutTokenMaxAgeSeconds { get; set; } = 300;

    public int WebSessionIdleMinutes { get; set; } = 1440;         // 24 hours
    public int WebSessionAbsoluteMinutes { get; set; } = 10080;    // 7 days
    public int AndroidSessionIdleMinutes { get; set; } = 43200;    // 30 days
    public int AndroidSessionAbsoluteMinutes { get; set; } = 129600; // 90 days
    public int TouchIntervalSeconds { get; set; } = 60;
    public int RevocationTombstoneMinutes { get; set; } = 1440;    // 24 hours
    public int StreamTicketLifetimeMinutes { get; set; } = 120;    // 2 hours

    /// <summary>
    /// Controls whether Web logout also returns Pocket ID's end_session_endpoint for IdP-wide logout.
    /// Defaults to false so signing out of WebMusic only revokes the WebMusic session without
    /// terminating other Pocket ID apps (while signing out at Pocket ID revokes WebMusic via BCL).
    /// </summary>
    public bool EndSessionRedirectEnabled { get; set; } = false;

    public bool EffectiveLegacyPasswordLoginEnabled => LegacyPasswordLoginEnabled ?? !Enabled;
    public bool EffectiveLegacyJwtEnabled => LegacyJwtEnabled ?? !Enabled;

    public string NormalizedAuthority => (Authority ?? string.Empty).Trim().TrimEnd('/');
    public string NormalizedPublicOrigin => (PublicOrigin ?? string.Empty).Trim().TrimEnd('/');
    public string EffectiveCookieName => CookieSecure ? CookieName : CookieName.Replace("__Host-", string.Empty, StringComparison.Ordinal);
    public string EffectiveFlowCookieName => CookieSecure ? FlowCookieName : FlowCookieName.Replace("__Host-", string.Empty, StringComparison.Ordinal);

    public HashSet<string> GetAllowedSubSet()
    {
        var result = new HashSet<string>(StringComparer.Ordinal);
        if (AllowedSubs != null)
        {
            foreach (var sub in AllowedSubs)
            {
                if (!string.IsNullOrWhiteSpace(sub))
                    result.Add(sub.Trim());
            }
        }
        if (!string.IsNullOrWhiteSpace(AllowedSubsCsv))
        {
            foreach (var part in AllowedSubsCsv.Split(new[] { ',', ';', ' ' }, StringSplitOptions.RemoveEmptyEntries))
            {
                if (!string.IsNullOrWhiteSpace(part))
                    result.Add(part.Trim());
            }
        }
        return result;
    }

    public bool IsSubAllowed(string? sub)
    {
        if (string.IsNullOrWhiteSpace(sub)) return false;
        return GetAllowedSubSet().Contains(sub.Trim());
    }

    public HashSet<string> GetAllowedOriginSet()
    {
        var result = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        if (!string.IsNullOrWhiteSpace(NormalizedPublicOrigin))
        {
            result.Add(NormalizedPublicOrigin);
        }
        if (AllowedOrigins != null)
        {
            foreach (var origin in AllowedOrigins)
            {
                if (!string.IsNullOrWhiteSpace(origin))
                    result.Add(origin.Trim().TrimEnd('/'));
            }
        }
        if (!string.IsNullOrWhiteSpace(AllowedOriginsCsv))
        {
            foreach (var part in AllowedOriginsCsv.Split(new[] { ',', ';', ' ' }, StringSplitOptions.RemoveEmptyEntries))
            {
                if (!string.IsNullOrWhiteSpace(part))
                    result.Add(part.Trim().TrimEnd('/'));
            }
        }
        return result;
    }

    public void ValidateOrThrow(bool isProduction)
    {
        if (!Enabled) return;

        var errors = new List<string>();

        if (!IsValidHttpUrl(NormalizedAuthority, requireHttps: isProduction))
            errors.Add("OidcAuth:Authority must be a valid HTTPS URL in production.");
        if (string.IsNullOrWhiteSpace(ClientId))
            errors.Add("OidcAuth:ClientId is required.");
        if (string.IsNullOrWhiteSpace(ClientSecret))
            errors.Add("OidcAuth:ClientSecret is required.");
        if (!IsValidHttpUrl(NormalizedPublicOrigin, requireHttps: isProduction))
            errors.Add("OidcAuth:PublicOrigin must be a valid HTTPS origin in production.");
        if (!IsValidHttpUrl(RedirectUri, requireHttps: isProduction))
            errors.Add("OidcAuth:RedirectUri must be a valid HTTPS URL in production.");
        if (!IsValidHttpUrl(AndroidRedirectUri, requireHttps: isProduction))
            errors.Add("OidcAuth:AndroidRedirectUri must be a valid HTTPS URL in production.");
        if (GetAllowedSubSet().Count == 0)
            errors.Add("OidcAuth:AllowedSubs (or AllowedSubsCsv) must contain at least one allowed subject.");
        if (string.IsNullOrWhiteSpace(LocalAdminUsername))
            errors.Add("OidcAuth:LocalAdminUsername is required.");
        if (isProduction && !CookieSecure)
            errors.Add("OidcAuth:CookieSecure must be true in production.");
        if (isProduction && EffectiveLegacyPasswordLoginEnabled)
            errors.Add("OidcAuth:LegacyPasswordLoginEnabled must be false in production when OIDC is enabled.");
        if (isProduction && EffectiveLegacyJwtEnabled)
            errors.Add("OidcAuth:LegacyJwtEnabled must be false in production when OIDC is enabled.");
        if (CookieSecure && (!CookieName.StartsWith("__Host-", StringComparison.Ordinal) || !FlowCookieName.StartsWith("__Host-", StringComparison.Ordinal)))
            errors.Add("OidcAuth cookie names must use the __Host- prefix when CookieSecure is true.");
        if (FlowLifetimeSeconds < 30 || FlowLifetimeSeconds > 900)
            errors.Add("OidcAuth:FlowLifetimeSeconds must be between 30 and 900.");
        if (WebSessionIdleMinutes < 5 || WebSessionAbsoluteMinutes < WebSessionIdleMinutes)
            errors.Add("OidcAuth Web session lifetimes are invalid.");
        if (AndroidSessionIdleMinutes < 5 || AndroidSessionAbsoluteMinutes < AndroidSessionIdleMinutes)
            errors.Add("OidcAuth Android session lifetimes are invalid.");

        if (errors.Count > 0)
        {
            throw new InvalidOperationException("Invalid OidcAuth configuration: " + string.Join(" ", errors));
        }
    }

    private static bool IsValidHttpUrl(string? value, bool requireHttps)
    {
        if (string.IsNullOrWhiteSpace(value)) return false;
        if (!Uri.TryCreate(value.Trim(), UriKind.Absolute, out var uri)) return false;
        if (requireHttps)
            return string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase);
        return string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase)
            || string.Equals(uri.Scheme, Uri.UriSchemeHttp, StringComparison.OrdinalIgnoreCase);
    }
}
