using System.ComponentModel.DataAnnotations;
using System.Text.Json.Serialization;

namespace WebMusic.Backend.Models;

/// <summary>
/// Layer 1: Physical storage endpoint (consolidates StorageCredential + ScanSource).
/// Scoped by UserId for multi-user visibility and priority-based playback routing.
/// </summary>
public class StorageEndpoint
{
    [Key]
    public int Id { get; set; }

    public int? UserId { get; set; }

    [JsonIgnore]
    public User? User { get; set; }

    [Required]
    [MaxLength(128)]
    public string Name { get; set; } = string.Empty;

    [Required]
    [MaxLength(32)]
    public string Protocol { get; set; } = "SMB"; // SMB, Local, WebDAV

    [MaxLength(256)]
    public string Host { get; set; } = string.Empty;

    [MaxLength(256)]
    public string ShareName { get; set; } = string.Empty;

    [MaxLength(1024)]
    public string BasePath { get; set; } = string.Empty;

    public string AuthData { get; set; } = "{}";

    public int Priority { get; set; } = 100;
    public bool IsReadOnly { get; set; } = false;
    public bool IsOnline { get; set; } = true;

    /// <summary>
    /// Transitional bridge back to legacy ScanSource.Id for idempotent reconciliation.
    /// </summary>
    public int? LegacyScanSourceId { get; set; }

    public DateTime CreatedAt { get; set; } = DateTime.UtcNow;
    public DateTime UpdatedAt { get; set; } = DateTime.UtcNow;

    [JsonIgnore]
    public List<MediaFile> MediaFiles { get; set; } = new();
}

/// <summary>
/// Layer 2: Logical media work with a permanent stable ID, decoupled from physical file paths.
/// </summary>
public class MediaItem
{
    [Key]
    public int Id { get; set; }

    [Required]
    [MaxLength(16)]
    public string MediaType { get; set; } = "Audio"; // Audio, Video

    [Required]
    [MaxLength(32)]
    public string ContentKind { get; set; } = "Music"; // Music, MusicVideo, Audiobook, Lecture, Video

    [Required]
    [MaxLength(512)]
    public string CanonicalTitle { get; set; } = string.Empty;

    [Required]
    [MaxLength(512)]
    public string NormalizedTitle { get; set; } = string.Empty;

    [MaxLength(512)]
    public string SortTitle { get; set; } = string.Empty;

    public long? DurationMs { get; set; }
    public int? ReleaseYear { get; set; }
    public DateTime? ReleaseDate { get; set; }

    [MaxLength(64)]
    public string? PrimaryRegion { get; set; }

    [MaxLength(64)]
    public string? PrimaryLanguage { get; set; }

    public int? CollectionId { get; set; }
    public Collection? Collection { get; set; }

    public int? DiscNumber { get; set; }
    public int? TrackOrEpisodeNumber { get; set; }

    public DateTime CreatedAt { get; set; } = DateTime.UtcNow;
    public DateTime UpdatedAt { get; set; } = DateTime.UtcNow;

    [JsonIgnore]
    public List<MediaFile> MediaFiles { get; set; } = new();

    [JsonIgnore]
    public List<MediaItemPerson> People { get; set; } = new();

    [JsonIgnore]
    public List<MediaItemTaxonomy> Taxonomies { get; set; } = new();

    [JsonIgnore]
    public List<MediaItemRelation> OutgoingRelations { get; set; } = new();

    [JsonIgnore]
    public List<MediaItemRelation> IncomingRelations { get; set; } = new();

    [JsonIgnore]
    public List<MediaIdentity> Identities { get; set; } = new();

    [JsonIgnore]
    public List<MediaTag> Tags { get; set; } = new();

    [JsonIgnore]
    public List<MediaExternalReference> ExternalReferences { get; set; } = new();

    [JsonIgnore]
    public List<Favorite> Favorites { get; set; } = new();

    [JsonIgnore]
    public List<PlaylistSong> PlaylistSongs { get; set; } = new();

    [JsonIgnore]
    public List<PlayHistory> PlayHistories { get; set; } = new();

    [JsonIgnore]
    public List<Lyric> Lyrics { get; set; } = new();
}

/// <summary>
/// Generalized person entity covering singers, featured artists, composers, speakers, narrators, and authors.
/// </summary>
public class Person
{
    [Key]
    public int Id { get; set; }

    [Required]
    [MaxLength(256)]
    public string Name { get; set; } = string.Empty;

    [Required]
    [MaxLength(256)]
    public string NormalizedName { get; set; } = string.Empty;

    public string AliasesJson { get; set; } = "[]";

    [MaxLength(64)]
    public string? Region { get; set; }

    [MaxLength(128)]
    public string? ExternalPersonId { get; set; }

    public DateTime CreatedAt { get; set; } = DateTime.UtcNow;
    public DateTime UpdatedAt { get; set; } = DateTime.UtcNow;

    [JsonIgnore]
    public List<MediaItemPerson> MediaItems { get; set; } = new();
}

/// <summary>
/// Join entity linking a MediaItem to a Person with an explicit role and ordering.
/// </summary>
public class MediaItemPerson
{
    [Key]
    public int Id { get; set; }

    public int MediaItemId { get; set; }

    [JsonIgnore]
    public MediaItem? MediaItem { get; set; }

    public int PersonId { get; set; }
    public Person? Person { get; set; }

    [Required]
    [MaxLength(32)]
    public string Role { get; set; } = "Singer"; // Singer, Featured, Composer, Speaker, Narrator, Author

    public int OrderIndex { get; set; } = 0;
}

/// <summary>
/// Generalized collection/series entity: Album, Course, Audiobook, or Concert.
/// </summary>
public class Collection
{
    [Key]
    public int Id { get; set; }

    [Required]
    [MaxLength(32)]
    public string CollectionType { get; set; } = "Album"; // Album, Course, Audiobook, Concert

    [Required]
    [MaxLength(512)]
    public string Title { get; set; } = string.Empty;

    [Required]
    [MaxLength(512)]
    public string NormalizedTitle { get; set; } = string.Empty;

    public int? ReleaseYear { get; set; }

    [MaxLength(512)]
    public string? CoverAssetId { get; set; }

    public DateTime CreatedAt { get; set; } = DateTime.UtcNow;
    public DateTime UpdatedAt { get; set; } = DateTime.UtcNow;

    [JsonIgnore]
    public List<MediaItem> MediaItems { get; set; } = new();
}

/// <summary>
/// Explicit directed relation between distinct MediaItems (e.g. AudioOfVideo, LiveVersion, Remix, Instrumental).
/// </summary>
public class MediaItemRelation
{
    [Key]
    public int Id { get; set; }

    public int SourceItemId { get; set; }

    [JsonIgnore]
    public MediaItem? SourceItem { get; set; }

    public int TargetItemId { get; set; }

    [JsonIgnore]
    public MediaItem? TargetItem { get; set; }

    [Required]
    [MaxLength(32)]
    public string RelationType { get; set; } = "AudioOfVideo"; // AudioOfVideo, LiveVersion, Remix, Instrumental

    public DateTime CreatedAt { get; set; } = DateTime.UtcNow;
}

/// <summary>
/// Layer 3: Extensible hierarchical taxonomy node with synonym aliases and materialized path.
/// </summary>
public class TaxonomyNode
{
    [Key]
    public int Id { get; set; }

    [Required]
    [MaxLength(64)]
    public string Dimension { get; set; } = "topic"; // topic, genre, style, region, language, mood, custom

    [Required]
    [MaxLength(256)]
    public string Name { get; set; } = string.Empty;

    [Required]
    [MaxLength(256)]
    public string NormalizedName { get; set; } = string.Empty;

    public string AliasesJson { get; set; } = "[]";

    public int? ParentId { get; set; }

    [JsonIgnore]
    public TaxonomyNode? Parent { get; set; }

    [JsonIgnore]
    public List<TaxonomyNode> Children { get; set; } = new();

    [Required]
    [MaxLength(512)]
    public string Path { get; set; } = string.Empty; // Dot-separated materialized path, e.g. guoxue.yijing

    public bool IsSystem { get; set; } = false;

    public int? UserId { get; set; }

    [JsonIgnore]
    public User? User { get; set; }

    public DateTime CreatedAt { get; set; } = DateTime.UtcNow;
    public DateTime UpdatedAt { get; set; } = DateTime.UtcNow;

    [JsonIgnore]
    public List<MediaItemTaxonomy> MediaItems { get; set; } = new();
}

/// <summary>
/// Join entity attaching a TaxonomyNode to a MediaItem.
/// </summary>
public class MediaItemTaxonomy
{
    [Key]
    public int Id { get; set; }

    public int MediaItemId { get; set; }

    [JsonIgnore]
    public MediaItem? MediaItem { get; set; }

    public int TaxonomyNodeId { get; set; }
    public TaxonomyNode? TaxonomyNode { get; set; }

    [MaxLength(64)]
    public string Source { get; set; } = "Manual"; // Manual, AutoTagRule, CollectionInherited, ExternalSignal

    public double Confidence { get; set; } = 1.0;

    public DateTime CreatedAt { get; set; } = DateTime.UtcNow;
}

/// <summary>
/// User-scoped dynamic virtual collection / smart view with structured filter rules and pin/exclude overrides.
/// </summary>
public class VirtualCollection
{
    [Key]
    public int Id { get; set; }

    public int UserId { get; set; }

    [JsonIgnore]
    public User? User { get; set; }

    [Required]
    [MaxLength(256)]
    public string Name { get; set; } = string.Empty;

    [MaxLength(1024)]
    public string? Description { get; set; }

    [Required]
    public string FilterRuleJson { get; set; } = "{}";

    public string PinnedItemIdsJson { get; set; } = "[]";
    public string ExcludedItemIdsJson { get; set; } = "[]";

    public DateTime CreatedAt { get; set; } = DateTime.UtcNow;
    public DateTime UpdatedAt { get; set; } = DateTime.UtcNow;
}

/// <summary>
/// Directory/path-based automatic tagging rule for zero-miss ingestion.
/// </summary>
public class AutoTagRule
{
    [Key]
    public int Id { get; set; }

    public int? UserId { get; set; }

    [JsonIgnore]
    public User? User { get; set; }

    [MaxLength(256)]
    public string Name { get; set; } = string.Empty;

    [Required]
    [MaxLength(1024)]
    public string Pattern { get; set; } = string.Empty;

    [Required]
    [MaxLength(32)]
    public string TargetType { get; set; } = "TaxonomyNode"; // Person, TaxonomyNode, Collection, ContentKind

    public int TargetId { get; set; }
    public bool IsRegex { get; set; } = false;
    public int Priority { get; set; } = 100;
    public bool IsEnabled { get; set; } = true;

    public DateTime CreatedAt { get; set; } = DateTime.UtcNow;
    public DateTime UpdatedAt { get; set; } = DateTime.UtcNow;
}
