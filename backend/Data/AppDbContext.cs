using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Models;

namespace WebMusic.Backend.Data;

public class AppDbContext : DbContext
{
    public AppDbContext(DbContextOptions<AppDbContext> options) : base(options) { }

    public DbSet<User> Users { get; set; }
    public DbSet<ScanSource> ScanSources { get; set; }
    public DbSet<MediaFile> MediaFiles { get; set; }
    public DbSet<StorageCredential> StorageCredentials { get; set; }
    public DbSet<PlayHistory> PlayHistories { get; set; }
    public DbSet<Favorite> Favorites { get; set; }
    public DbSet<Lyric> Lyrics { get; set; }
    public DbSet<MusicEnrichment> MusicEnrichments { get; set; }
    public DbSet<Playlist> Playlists { get; set; }
    public DbSet<PlaylistSong> PlaylistSongs { get; set; }
    public DbSet<PluginDefinition> Plugins { get; set; }
    public DbSet<EnrichmentJob> EnrichmentJobs { get; set; }
    public DbSet<EnrichmentAttempt> EnrichmentAttempts { get; set; }
    public DbSet<MediaIdentity> MediaIdentities { get; set; }
    public DbSet<MediaTag> MediaTags { get; set; }
    public DbSet<TagEvidence> TagEvidences { get; set; }
    public DbSet<EnrichmentJobItem> EnrichmentJobItems { get; set; }
    public DbSet<ProviderQuotaLedger> ProviderQuotaLedgers { get; set; }
    public DbSet<WorkerSubmission> WorkerSubmissions { get; set; }
    public DbSet<IdentityImportBatch> IdentityImportBatches { get; set; }
    public DbSet<IdentityImportItem> IdentityImportItems { get; set; }
    public DbSet<MediaIdentityScanState> MediaIdentityScanStates { get; set; }
    public DbSet<MediaExternalReference> MediaExternalReferences { get; set; }
    public DbSet<MediaExternalSignal> MediaExternalSignals { get; set; }

    // Three-layer decoupled media architecture entities
    public DbSet<StorageEndpoint> StorageEndpoints { get; set; }
    public DbSet<MediaItem> MediaItems { get; set; }
    public DbSet<Person> People { get; set; }
    public DbSet<MediaItemPerson> MediaItemPeople { get; set; }
    public DbSet<Collection> Collections { get; set; }
    public DbSet<MediaItemRelation> MediaItemRelations { get; set; }
    public DbSet<TaxonomyNode> TaxonomyNodes { get; set; }
    public DbSet<MediaItemTaxonomy> MediaItemTaxonomies { get; set; }
    public DbSet<VirtualCollection> VirtualCollections { get; set; }
    public DbSet<AutoTagRule> AutoTagRules { get; set; }

    // Independent video works & metadata center (Phase 3.3B — decoupled from MusicBrainz music tables)
    public DbSet<VideoWork> VideoWorks { get; set; }
    public DbSet<VideoWorkSeason> VideoWorkSeasons { get; set; }
    public DbSet<VideoWorkFileLink> VideoWorkFileLinks { get; set; }
    public DbSet<VideoWorkExternalId> VideoWorkExternalIds { get; set; }
    public DbSet<VideoWorkRating> VideoWorkRatings { get; set; }
    public DbSet<MediaArtworkAsset> MediaArtworkAssets { get; set; }

    // Pocket ID OIDC server-side auth flows, sessions, and BCL anti-replay/tombstones
    public DbSet<OidcAuthFlow> OidcAuthFlows { get; set; }
    public DbSet<OidcSession> OidcSessions { get; set; }
    public DbSet<OidcRevokedJti> OidcRevokedJtis { get; set; }
    public DbSet<OidcRevocation> OidcRevocations { get; set; }

    // Public short-code file share links (/f/{code})
    public DbSet<FileShareLink> FileShareLinks { get; set; }

    protected override void ConfigureConventions(ModelConfigurationBuilder configurationBuilder)
    {
        base.ConfigureConventions(configurationBuilder);
        configurationBuilder.Properties<DateTime>().HaveColumnType("timestamp with time zone");
        configurationBuilder.Properties<DateTime?>().HaveColumnType("timestamp with time zone");
    }

    protected override void OnModelCreating(ModelBuilder modelBuilder)
    {
        base.OnModelCreating(modelBuilder);
        
        modelBuilder.Entity<Lyric>()
            .Property(l => l.CreatedAt)
            .HasColumnType("timestamp without time zone");

        modelBuilder.Entity<PluginDefinition>()
            .Property(p => p.CreatedAt)
            .HasColumnType("timestamp without time zone");

        modelBuilder.Entity<User>().HasIndex(u => u.Username).IsUnique();
        
        modelBuilder.Entity<MediaFile>()
            .HasIndex(m => m.FilePath).IsUnique();
            
        modelBuilder.Entity<MediaFile>()
            .HasIndex(m => m.Artist);
            
        modelBuilder.Entity<MediaFile>()
            .HasIndex(m => m.Album);

        modelBuilder.Entity<MusicEnrichment>()
            .HasIndex(e => new { e.MediaFileId, e.CreatedAt });

        modelBuilder.Entity<EnrichmentJob>()
            .HasIndex(j => j.Status);

        modelBuilder.Entity<EnrichmentJobItem>()
            .HasIndex(i => new { i.JobId, i.Status });

        modelBuilder.Entity<EnrichmentJobItem>()
            .HasIndex(i => i.MediaFileId);

        modelBuilder.Entity<EnrichmentAttempt>()
            .HasIndex(a => new { a.JobId, a.CreatedAt });

        modelBuilder.Entity<MediaIdentity>()
            .HasIndex(i => new { i.Provider, i.RecordingId });

        modelBuilder.Entity<MediaIdentity>()
            .HasIndex(i => new { i.MediaFileId, i.Provider })
            .IsUnique();

        modelBuilder.Entity<MediaTag>()
            .HasIndex(t => new { t.MediaFileId, t.Namespace, t.Key })
            .IsUnique();

        modelBuilder.Entity<TagEvidence>()
            .HasIndex(e => e.MediaTagId);

        modelBuilder.Entity<ProviderQuotaLedger>()
            .HasKey(p => new { p.Provider, p.Date });

        modelBuilder.Entity<WorkerSubmission>()
            .HasIndex(w => new { w.ItemId, w.SubmissionId })
            .IsUnique();

        modelBuilder.Entity<WorkerSubmission>()
            .HasOne(w => w.Item)
            .WithMany()
            .HasForeignKey(w => w.ItemId)
            .OnDelete(DeleteBehavior.Cascade);

        modelBuilder.Entity<IdentityImportBatch>()
            .HasIndex(b => b.BatchTag)
            .IsUnique();

        modelBuilder.Entity<IdentityImportBatch>()
            .HasIndex(b => b.Status);

        modelBuilder.Entity<IdentityImportItem>()
            .HasIndex(i => new { i.BatchId, i.MediaFileId })
            .IsUnique();

        modelBuilder.Entity<IdentityImportItem>()
            .HasIndex(i => i.MediaFileId);

        modelBuilder.Entity<MediaIdentityScanState>()
            .HasIndex(s => s.MediaFileId)
            .IsUnique();

        modelBuilder.Entity<MediaIdentityScanState>()
            .HasIndex(s => new { s.Outcome, s.RetryAfter });

        modelBuilder.Entity<MediaExternalReference>()
            .HasIndex(r => new { r.MediaFileId, r.Provider, r.SubjectType })
            .IsUnique();

        modelBuilder.Entity<MediaExternalReference>()
            .HasIndex(r => new { r.Provider, r.ExternalId });

        modelBuilder.Entity<MediaExternalSignal>()
            .HasIndex(s => new { s.MediaExternalReferenceId, s.SignalKey })
            .IsUnique();

        modelBuilder.Entity<MediaExternalSignal>()
            .HasOne(s => s.ExternalReference)
            .WithMany(r => r.Signals)
            .HasForeignKey(s => s.MediaExternalReferenceId)
            .OnDelete(DeleteBehavior.Cascade);

        // =========================================================================
        // Three-Layer Decoupled Media Architecture (RFC v2 Phase 2)
        // =========================================================================

        // Layer 1: StorageEndpoint & MediaFile
        modelBuilder.Entity<StorageEndpoint>()
            .HasOne(e => e.User)
            .WithMany()
            .HasForeignKey(e => e.UserId)
            .OnDelete(DeleteBehavior.SetNull);

        modelBuilder.Entity<StorageEndpoint>()
            .HasIndex(e => new { e.UserId, e.Priority });

        modelBuilder.Entity<StorageEndpoint>()
            .HasIndex(e => e.LegacyScanSourceId)
            .IsUnique();

        modelBuilder.Entity<MediaFile>()
            .Property(m => m.MediaType)
            .UsePropertyAccessMode(PropertyAccessMode.Property);

        modelBuilder.Entity<MediaFile>()
            .HasOne(m => m.MediaItem)
            .WithMany(i => i.MediaFiles)
            .HasForeignKey(m => m.MediaItemId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<MediaFile>()
            .HasOne(m => m.StorageEndpoint)
            .WithMany(e => e.MediaFiles)
            .HasForeignKey(m => m.StorageEndpointId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<MediaFile>()
            .HasIndex(m => m.MediaItemId);

        modelBuilder.Entity<MediaFile>()
            .HasIndex(m => m.StorageEndpointId);

        modelBuilder.Entity<MediaFile>()
            .HasIndex(m => new { m.ContentHash, m.SizeBytes });

        modelBuilder.Entity<MediaFile>()
            .HasIndex(m => m.FileStatus);

        modelBuilder.Entity<MediaFile>()
            .HasIndex(m => new { m.StorageEndpointId, m.RelativePath })
            .IsUnique()
            .HasFilter("\"StorageEndpointId\" IS NOT NULL AND \"RelativePath\" IS NOT NULL");

        // Layer 2: MediaItem, Person, MediaItemPerson, Collection, MediaItemRelation
        modelBuilder.Entity<MediaItem>()
            .HasOne(i => i.Collection)
            .WithMany(c => c.MediaItems)
            .HasForeignKey(i => i.CollectionId)
            .OnDelete(DeleteBehavior.SetNull);

        modelBuilder.Entity<MediaItem>()
            .HasIndex(i => new { i.MediaType, i.ContentKind });

        modelBuilder.Entity<MediaItem>()
            .HasIndex(i => i.NormalizedTitle);

        modelBuilder.Entity<MediaItem>()
            .HasIndex(i => i.CollectionId);

        modelBuilder.Entity<Person>()
            .HasIndex(p => p.NormalizedName);

        modelBuilder.Entity<Person>()
            .HasIndex(p => p.ExternalPersonId);

        modelBuilder.Entity<MediaItemPerson>()
            .HasIndex(mp => new { mp.MediaItemId, mp.PersonId, mp.Role })
            .IsUnique();

        modelBuilder.Entity<MediaItemPerson>()
            .HasIndex(mp => mp.PersonId);

        modelBuilder.Entity<MediaItemPerson>()
            .HasOne(mp => mp.MediaItem)
            .WithMany(i => i.People)
            .HasForeignKey(mp => mp.MediaItemId)
            .OnDelete(DeleteBehavior.Cascade);

        modelBuilder.Entity<MediaItemPerson>()
            .HasOne(mp => mp.Person)
            .WithMany(p => p.MediaItems)
            .HasForeignKey(mp => mp.PersonId)
            .OnDelete(DeleteBehavior.Cascade);

        modelBuilder.Entity<Collection>()
            .HasIndex(c => new { c.CollectionType, c.NormalizedTitle });

        modelBuilder.Entity<MediaItemRelation>()
            .HasIndex(r => new { r.SourceItemId, r.TargetItemId, r.RelationType })
            .IsUnique();

        modelBuilder.Entity<MediaItemRelation>()
            .HasOne(r => r.SourceItem)
            .WithMany(i => i.OutgoingRelations)
            .HasForeignKey(r => r.SourceItemId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<MediaItemRelation>()
            .HasOne(r => r.TargetItem)
            .WithMany(i => i.IncomingRelations)
            .HasForeignKey(r => r.TargetItemId)
            .OnDelete(DeleteBehavior.Restrict);

        // Layer 3: TaxonomyNode, MediaItemTaxonomy, VirtualCollection, AutoTagRule
        modelBuilder.Entity<TaxonomyNode>()
            .HasOne(t => t.Parent)
            .WithMany(t => t.Children)
            .HasForeignKey(t => t.ParentId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<TaxonomyNode>()
            .HasOne(t => t.User)
            .WithMany()
            .HasForeignKey(t => t.UserId)
            .OnDelete(DeleteBehavior.SetNull);

        modelBuilder.Entity<TaxonomyNode>()
            .HasIndex(t => new { t.Dimension, t.NormalizedName });

        modelBuilder.Entity<TaxonomyNode>()
            .HasIndex(t => t.Path);

        modelBuilder.Entity<MediaItemTaxonomy>()
            .HasIndex(mt => new { mt.MediaItemId, mt.TaxonomyNodeId })
            .IsUnique();

        modelBuilder.Entity<MediaItemTaxonomy>()
            .HasIndex(mt => mt.TaxonomyNodeId);

        modelBuilder.Entity<MediaItemTaxonomy>()
            .HasOne(mt => mt.MediaItem)
            .WithMany(i => i.Taxonomies)
            .HasForeignKey(mt => mt.MediaItemId)
            .OnDelete(DeleteBehavior.Cascade);

        modelBuilder.Entity<MediaItemTaxonomy>()
            .HasOne(mt => mt.TaxonomyNode)
            .WithMany(t => t.MediaItems)
            .HasForeignKey(mt => mt.TaxonomyNodeId)
            .OnDelete(DeleteBehavior.Cascade);

        modelBuilder.Entity<VirtualCollection>()
            .HasOne(v => v.User)
            .WithMany()
            .HasForeignKey(v => v.UserId)
            .OnDelete(DeleteBehavior.Cascade);

        modelBuilder.Entity<VirtualCollection>()
            .HasIndex(v => v.UserId);

        modelBuilder.Entity<AutoTagRule>()
            .HasOne(r => r.User)
            .WithMany()
            .HasForeignKey(r => r.UserId)
            .OnDelete(DeleteBehavior.SetNull);

        modelBuilder.Entity<AutoTagRule>()
            .HasIndex(r => new { r.UserId, r.Priority });

        // Decouple user & external assets from physical MediaFile cascade deletion
        // and bind optional MediaItemId FKs with ON DELETE RESTRICT.
        modelBuilder.Entity<Favorite>()
            .HasOne(f => f.MediaFile)
            .WithMany(m => m.Favorites)
            .HasForeignKey(f => f.MediaFileId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<Favorite>()
            .HasOne(f => f.MediaItem)
            .WithMany(i => i.Favorites)
            .HasForeignKey(f => f.MediaItemId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<Favorite>()
            .HasIndex(f => new { f.UserId, f.MediaItemId });

        modelBuilder.Entity<PlaylistSong>()
            .HasOne(ps => ps.MediaFile)
            .WithMany(m => m.PlaylistSongs)
            .HasForeignKey(ps => ps.MediaFileId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<PlaylistSong>()
            .HasOne(ps => ps.MediaItem)
            .WithMany(i => i.PlaylistSongs)
            .HasForeignKey(ps => ps.MediaItemId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<PlaylistSong>()
            .HasIndex(ps => new { ps.PlaylistId, ps.MediaItemId });

        modelBuilder.Entity<PlayHistory>()
            .HasOne(ph => ph.MediaFile)
            .WithMany()
            .HasForeignKey(ph => ph.MediaFileId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<PlayHistory>()
            .HasOne(ph => ph.MediaItem)
            .WithMany(i => i.PlayHistories)
            .HasForeignKey(ph => ph.MediaItemId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<PlayHistory>()
            .HasIndex(ph => new { ph.UserId, ph.MediaItemId, ph.PlayedAt });

        modelBuilder.Entity<Lyric>()
            .HasOne(l => l.MediaFile)
            .WithMany()
            .HasForeignKey(l => l.MediaFileId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<Lyric>()
            .HasOne(l => l.MediaItem)
            .WithMany(i => i.Lyrics)
            .HasForeignKey(l => l.MediaItemId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<Lyric>()
            .HasIndex(l => l.MediaItemId);

        modelBuilder.Entity<MediaIdentity>()
            .HasOne(i => i.MediaFile)
            .WithMany()
            .HasForeignKey(i => i.MediaFileId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<MediaIdentity>()
            .HasOne(i => i.MediaItem)
            .WithMany(mi => mi.Identities)
            .HasForeignKey(i => i.MediaItemId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<MediaIdentity>()
            .HasIndex(i => new { i.MediaItemId, i.Provider });

        modelBuilder.Entity<MediaTag>()
            .HasOne(t => t.MediaFile)
            .WithMany()
            .HasForeignKey(t => t.MediaFileId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<MediaTag>()
            .HasOne(t => t.MediaItem)
            .WithMany(mi => mi.Tags)
            .HasForeignKey(t => t.MediaItemId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<MediaTag>()
            .HasIndex(t => new { t.Namespace, t.Key, t.Value, t.MediaItemId });

        modelBuilder.Entity<MediaTag>()
            .HasIndex(t => new { t.Namespace, t.Key, t.NumericValue, t.MediaItemId });

        modelBuilder.Entity<MediaExternalReference>()
            .HasOne(r => r.MediaFile)
            .WithMany()
            .HasForeignKey(r => r.MediaFileId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<MediaExternalReference>()
            .HasOne(r => r.MediaItem)
            .WithMany(mi => mi.ExternalReferences)
            .HasForeignKey(r => r.MediaItemId)
            .OnDelete(DeleteBehavior.Restrict);

        modelBuilder.Entity<MediaExternalReference>()
            .HasIndex(r => new { r.MediaItemId, r.Provider, r.SubjectType });

        // Independent video works & metadata center (Phase 3.3B)
        modelBuilder.Entity<VideoWork>()
            .HasIndex(w => new { w.WorkType, w.MatchStatus });

        modelBuilder.Entity<VideoWork>()
            .HasIndex(w => w.DoubanScore);

        modelBuilder.Entity<VideoWork>()
            .HasIndex(w => w.ImdbScore);

        modelBuilder.Entity<VideoWork>()
            .HasIndex(w => w.TmdbScore);

        modelBuilder.Entity<VideoWork>()
            .HasIndex(w => w.MetadataRefreshAfter);

        modelBuilder.Entity<VideoWorkSeason>()
            .HasIndex(s => new { s.VideoWorkId, s.SeasonNumber })
            .IsUnique();

        modelBuilder.Entity<VideoWorkFileLink>()
            .HasIndex(l => new { l.VideoWorkId, l.MediaFileId })
            .IsUnique();

        modelBuilder.Entity<VideoWorkFileLink>()
            .HasIndex(l => l.MediaFileId);

        modelBuilder.Entity<VideoWorkFileLink>()
            .HasOne(l => l.MediaFile)
            .WithMany()
            .HasForeignKey(l => l.MediaFileId)
            .OnDelete(DeleteBehavior.Cascade);

        modelBuilder.Entity<VideoWorkExternalId>()
            .HasIndex(e => new { e.VideoWorkId, e.Provider, e.SeasonNumber });

        modelBuilder.Entity<VideoWorkExternalId>()
            .HasIndex(e => new { e.Provider, e.ExternalId });

        modelBuilder.Entity<VideoWorkRating>()
            .HasIndex(r => new { r.VideoWorkId, r.Provider, r.SeasonNumber, r.EpisodeNumber });

        modelBuilder.Entity<MediaArtworkAsset>()
            .HasIndex(a => new { a.OwnerType, a.OwnerKey, a.ImageType })
            .IsUnique();

        // Pocket ID OIDC tables
        modelBuilder.Entity<OidcAuthFlow>()
            .HasIndex(f => f.ExpiresAtUtc);

        modelBuilder.Entity<OidcSession>()
            .HasIndex(s => new { s.Sub, s.RevokedAtUtc });

        modelBuilder.Entity<OidcSession>()
            .HasIndex(s => new { s.IdpSid, s.RevokedAtUtc });

        modelBuilder.Entity<OidcSession>()
            .HasIndex(s => s.ExpiresAtUtc);

        modelBuilder.Entity<OidcRevokedJti>()
            .HasIndex(j => j.ExpiresAtUtc);

        modelBuilder.Entity<OidcRevocation>()
            .HasKey(r => new { r.Scope, r.Target });

        modelBuilder.Entity<OidcRevocation>()
            .HasIndex(r => r.ExpiresAtUtc);

        // Public short-code file share links
        modelBuilder.Entity<FileShareLink>()
            .HasIndex(l => l.ShortCode)
            .IsUnique();

        modelBuilder.Entity<FileShareLink>()
            .HasIndex(l => new { l.ScanSourceId, l.ExpiresAt });

        modelBuilder.Entity<FileShareLink>()
            .HasIndex(l => new { l.CreatedByUserId, l.CreatedAt });

        modelBuilder.Entity<FileShareLink>()
            .HasOne(l => l.ScanSource)
            .WithMany()
            .HasForeignKey(l => l.ScanSourceId)
            .OnDelete(DeleteBehavior.Cascade);
    }
}
