using System.ComponentModel.DataAnnotations;

namespace WebMusic.Backend.Models;

/// <summary>
/// Persistent short-code file share record backing public /f/{code} playback/download pages
/// with independent expiry, revocation, and access tracking (no NAS path exposed publicly).
/// </summary>
public class FileShareLink
{
    public int Id { get; set; }

    [Required]
    [MaxLength(32)]
    public string ShortCode { get; set; } = string.Empty;

    public int ScanSourceId { get; set; }
    public ScanSource? ScanSource { get; set; }

    /// <summary>Normalized forward-slash path relative to ScanSource browse root.</summary>
    [Required]
    [MaxLength(2048)]
    public string RelativePath { get; set; } = string.Empty;

    public int? CreatedByUserId { get; set; }

    public DateTime CreatedAt { get; set; } = DateTime.UtcNow;
    public DateTime ExpiresAt { get; set; }

    public bool IsRevoked { get; set; }
    public DateTime? RevokedAt { get; set; }

    public int AccessCount { get; set; }
    public DateTime? LastAccessedAt { get; set; }
}
