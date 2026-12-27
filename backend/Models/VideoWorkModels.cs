using System.ComponentModel.DataAnnotations;
using System.Text.Json.Serialization;

namespace WebMusic.Backend.Models;

/// <summary>
/// Independent internal video work identity (movie / tv / documentary / anime).
/// Never uses TMDB/IMDb/Douban IDs as primary key so multi-provider IDs and multi-version files
/// remain decoupled from physical NAS paths and MusicBrainz music tables.
/// </summary>
public class VideoWork
{
    [Key]
    public int Id { get; set; }

    [Required]
    [MaxLength(32)]
    public string WorkType { get; set; } = "movie"; // movie | tv | documentary | anime

    [Required]
    [MaxLength(512)]
    public string Title { get; set; } = string.Empty;

    [MaxLength(512)]
    public string? OriginalTitle { get; set; }

    [MaxLength(512)]
    public string SortTitle { get; set; } = string.Empty;

    public int? ReleaseYear { get; set; }
    public int? RuntimeMinutes { get; set; }
    public int? SeasonCount { get; set; }
    public int? EpisodeCount { get; set; }

    public string? GenresJson { get; set; }
    public string? CountriesJson { get; set; }
    public string? LanguagesJson { get; set; }
    public string? Summary { get; set; }
    public string? DirectorsJson { get; set; }
    public string? ActorsJson { get; set; }

    // Governance & matching metadata
    [Required]
    [MaxLength(32)]
    public string MatchStatus { get; set; } = "unmatched"; // auto_matched | needs_review | manual_locked | unmatched | ignored

    public double? MatchConfidence { get; set; }

    [MaxLength(64)]
    public string? MatchMethod { get; set; } // local_nfo_imdb | filename_tmdb_exact | manual_bind | ...

    [MaxLength(64)]
    public string? MatchedBy { get; set; } // system | admin

    public string? CandidatesJson { get; set; }
    public bool IsManualLocked { get; set; }

    // Denormalized rating sort/filter accelerators synchronized from VideoWorkRatings
    public double? DoubanScore { get; set; }
    public long? DoubanVotes { get; set; }
    public double? ImdbScore { get; set; }
    public long? ImdbVotes { get; set; }
    public double? TmdbScore { get; set; }
    public long? TmdbVotes { get; set; }
    public double? CompositeScore { get; set; }

    public bool IsDegradedMetadata { get; set; }
    public DateTime? LastMetadataSyncAt { get; set; }
    public DateTime? MetadataRefreshAfter { get; set; }
    public DateTime CreatedAt { get; set; } = DateTime.UtcNow;
    public DateTime UpdatedAt { get; set; } = DateTime.UtcNow;

    public List<VideoWorkSeason> Seasons { get; set; } = new();
    public List<VideoWorkFileLink> FileLinks { get; set; } = new();
    public List<VideoWorkExternalId> ExternalIds { get; set; } = new();
    public List<VideoWorkRating> Ratings { get; set; } = new();
}

/// <summary>
/// Per-season record solving Douban's per-season subject ID & rating model
/// while keeping TMDB/IMDb whole-series IDs under SeasonNumber = null.
/// </summary>
public class VideoWorkSeason
{
    [Key]
    public int Id { get; set; }

    public int VideoWorkId { get; set; }

    [JsonIgnore]
    public VideoWork? VideoWork { get; set; }

    public int SeasonNumber { get; set; } // 0 = specials, 1..N = regular seasons

    [MaxLength(512)]
    public string? Title { get; set; }

    public int? ReleaseYear { get; set; }
    public int? EpisodeCount { get; set; }
    public string? Summary { get; set; }

    public DateTime UpdatedAt { get; set; } = DateTime.UtcNow;
}

/// <summary>
/// Many-to-many link between a logical VideoWork (and optional Season) and physical MediaFiles.
/// Supports multi-version movies (1080P / 4K DV / 4K HDR10) and multi-episode single files (E01-E02).
/// </summary>
public class VideoWorkFileLink
{
    [Key]
    public int Id { get; set; }

    public int VideoWorkId { get; set; }

    [JsonIgnore]
    public VideoWork? VideoWork { get; set; }

    public int? SeasonId { get; set; }

    [JsonIgnore]
    public VideoWorkSeason? Season { get; set; }

    public int MediaFileId { get; set; }

    [JsonIgnore]
    public MediaFile? MediaFile { get; set; }

    public int? EpisodeStart { get; set; }
    public int? EpisodeEnd { get; set; }

    [MaxLength(128)]
    public string? VersionLabel { get; set; }

    [MaxLength(32)]
    public string? ResolutionTag { get; set; } // 4K | 1080P | 720P

    [MaxLength(32)]
    public string? HdrTag { get; set; } // DV | HDR10 | SDR

    public bool IsPrimaryVersion { get; set; }
    public bool IsManualLocked { get; set; }
    public DateTime CreatedAt { get; set; } = DateTime.UtcNow;
}

/// <summary>
/// External provider IDs scoped to whole work (SeasonNumber = null) or specific season (SeasonNumber >= 0).
/// </summary>
public class VideoWorkExternalId
{
    [Key]
    public int Id { get; set; }

    public int VideoWorkId { get; set; }

    [JsonIgnore]
    public VideoWork? VideoWork { get; set; }

    public int? SeasonNumber { get; set; }

    [Required]
    [MaxLength(32)]
    public string Provider { get; set; } = string.Empty; // tmdb | imdb | douban | tvdb

    [Required]
    [MaxLength(128)]
    public string ExternalId { get; set; } = string.Empty;

    [MaxLength(1024)]
    public string? CanonicalUrl { get; set; }

    public DateTime VerifiedAt { get; set; } = DateTime.UtcNow;
}

/// <summary>
/// Structured multi-platform rating entry (mirrors client MediaRating contract).
/// </summary>
public class VideoWorkRating
{
    [Key]
    public int Id { get; set; }

    public int VideoWorkId { get; set; }

    [JsonIgnore]
    public VideoWork? VideoWork { get; set; }

    public int? SeasonNumber { get; set; }
    public int? EpisodeNumber { get; set; }

    [Required]
    [MaxLength(32)]
    public string Provider { get; set; } = string.Empty; // douban | imdb | tmdb

    public double Score { get; set; }
    public double MaxScore { get; set; } = 10.0;
    public long? VoteCount { get; set; }

    [Required]
    [MaxLength(32)]
    public string Status { get; set; } = "ok";

    public DateTime ObservedAt { get; set; } = DateTime.UtcNow;
    public DateTime? RefreshAfter { get; set; }
}

/// <summary>
/// Unified 6-type artwork asset registry (POSTER | BACKDROP | THUMBNAIL | FOLDER | ALBUM | LOGO).
/// </summary>
public class MediaArtworkAsset
{
    [Key]
    public int Id { get; set; }

    [Required]
    [MaxLength(32)]
    public string OwnerType { get; set; } = "work"; // work | season | media_file | directory

    [Required]
    [MaxLength(512)]
    public string OwnerKey { get; set; } = string.Empty; // e.g. work:123 | file:284839 | dir:22:sharedata/movie

    [Required]
    [MaxLength(32)]
    public string ImageType { get; set; } = "POSTER"; // POSTER | BACKDROP | THUMBNAIL | FOLDER | ALBUM | LOGO

    [Required]
    [MaxLength(32)]
    public string SourceKind { get; set; } = "gateway_tmdb"; // local_nas | gateway_tmdb | gateway_douban | ffmpeg_frame

    [MaxLength(2048)]
    public string? SourceUrl { get; set; }

    [MaxLength(1024)]
    public string? StoragePath { get; set; }

    [MaxLength(128)]
    public string? ContentSha256 { get; set; }

    [MaxLength(64)]
    public string VersionTag { get; set; } = "v1";

    public int? Width { get; set; }
    public int? Height { get; set; }
    public DateTime UpdatedAt { get; set; } = DateTime.UtcNow;
}
