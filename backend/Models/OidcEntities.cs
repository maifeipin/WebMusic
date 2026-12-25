using System.ComponentModel.DataAnnotations;

namespace WebMusic.Backend.Models;

/// <summary>
/// Ephemeral one-time OIDC authorization transaction stored in PostgreSQL/SQLite.
/// Consumed atomically via single conditional UPDATE on callback or Android exchange.
/// </summary>
public class OidcAuthFlow
{
    [Key]
    [MaxLength(128)]
    public string State { get; set; } = string.Empty;

    [Required]
    [MaxLength(16)]
    public string FlowType { get; set; } = "web"; // "web" | "android"

    /// <summary>
    /// SHA-256 hex digest of the browser flow binding cookie (Web flow only; null for Android).
    /// </summary>
    [MaxLength(64)]
    public string? FlowCookieHash { get; set; }

    [Required]
    [MaxLength(128)]
    public string Nonce { get; set; } = string.Empty;

    [Required]
    [MaxLength(128)]
    public string CodeChallenge { get; set; } = string.Empty;

    /// <summary>
    /// Server-held PKCE code_verifier for Web confidential flow; null for Android (client holds verifier).
    /// </summary>
    [MaxLength(128)]
    public string? CodeVerifier { get; set; }

    [MaxLength(512)]
    public string? ReturnUrl { get; set; }

    public DateTime StartedAtUtc { get; set; }
    public DateTime ExpiresAtUtc { get; set; }
    public DateTime? ConsumedAtUtc { get; set; }
}

/// <summary>
/// Server-side revocable OIDC session for Web (HttpOnly cookie) and Android (opaque Bearer token).
/// Stores only the SHA-256 digest of the raw session token, never the plaintext token.
/// </summary>
public class OidcSession
{
    [Key]
    [MaxLength(64)]
    public string SessionIdHash { get; set; } = string.Empty;

    [Required]
    [MaxLength(16)]
    public string ClientType { get; set; } = "web"; // "web" | "android"

    public int LocalUserId { get; set; }

    [Required]
    [MaxLength(128)]
    public string Username { get; set; } = string.Empty;

    [Required]
    [MaxLength(256)]
    public string Sub { get; set; } = string.Empty;

    [Required]
    [MaxLength(512)]
    public string Issuer { get; set; } = string.Empty;

    [MaxLength(256)]
    public string? IdpSid { get; set; }

    /// <summary>
    /// Session-bound CSRF token for Web cookie sessions (null for Android Bearer sessions).
    /// </summary>
    [MaxLength(128)]
    public string? CsrfToken { get; set; }

    public DateTime? AuthTimeUtc { get; set; }
    public DateTime IdTokenIatUtc { get; set; }
    public DateTime IssuedAtUtc { get; set; }
    public DateTime LastSeenAtUtc { get; set; }
    public DateTime ExpiresAtUtc { get; set; }
    public DateTime AbsoluteExpiresAtUtc { get; set; }
    public DateTime? RevokedAtUtc { get; set; }

    [MaxLength(64)]
    public string? RevokeReason { get; set; }
}

/// <summary>
/// Back-Channel Logout JWT jti anti-replay ledger (written in the same DB transaction as revocation).
/// </summary>
public class OidcRevokedJti
{
    [Key]
    [MaxLength(256)]
    public string Jti { get; set; } = string.Empty;

    public DateTime ExpiresAtUtc { get; set; }
    public DateTime CreatedAtUtc { get; set; }
}

/// <summary>
/// Revocation tombstones for sid-specific and sub-wide Back-Channel Logout events.
/// Prevents late-arriving callbacks or concurrent logins from reviving revoked IdP sessions.
/// </summary>
public class OidcRevocation
{
    [Required]
    [MaxLength(16)]
    public string Scope { get; set; } = string.Empty; // "sid" | "sub"

    [Required]
    [MaxLength(256)]
    public string Target { get; set; } = string.Empty;

    public DateTime RevokedAtUtc { get; set; }
    public DateTime ExpiresAtUtc { get; set; }
}
