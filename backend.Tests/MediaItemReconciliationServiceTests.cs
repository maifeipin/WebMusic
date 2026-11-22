using System;
using System.Linq;
using System.Threading.Tasks;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

public class MediaItemReconciliationServiceTests
{
    private static AppDbContext CreateSqliteDb()
    {
        var options = new DbContextOptionsBuilder<AppDbContext>()
            .UseSqlite($"Data Source=file:{Guid.NewGuid():N}?mode=memory&cache=shared")
            .Options;
        var db = new AppDbContext(options);
        db.Database.OpenConnection();
        db.Database.EnsureCreated();
        return db;
    }

    [Fact]
    public async Task ReconcileAsync_ActiveAndReferencedSoftDeletedFiles_PreservesAllAssetsWithZeroLoss()
    {
        await using var db = CreateSqliteDb();

        var user = new User { Id = 1, Username = "alice", PasswordHash = "hash" };
        var cred = new StorageCredential { Id = 1, Name = "Main NAS", ProviderType = "SMB", Host = "192.168.1.10", UserId = 1 };
        var source = new ScanSource { Id = 1, Name = "Music Share", Path = "smb://192.168.1.10/music", Type = "SMB", StorageCredentialId = 1, UserId = 1 };
        var playlist = new Playlist { Id = 1, Name = "My Favorites Mix", UserId = 1 };
        db.Users.Add(user);
        db.StorageCredentials.Add(cred);
        db.ScanSources.Add(source);
        db.Playlists.Add(playlist);

        // 1. Active file A (with ContentHash H1)
        var activeFileA = new MediaFile
        {
            Id = 10,
            ScanSourceId = 1,
            FilePath = "smb://192.168.1.10/music/rock/bohemian.flac",
            Title = "Bohemian Rhapsody",
            Artist = "Queen",
            Album = "A Night at the Opera",
            Genre = "Rock",
            Year = 1975,
            Duration = TimeSpan.FromSeconds(355),
            SizeBytes = 42_000_000,
            ContentHash = "sha256:aaa111",
            IsDeleted = false
        };

        // 2. Soft-deleted duplicate of A (same ContentHash H1, referenced by Favorite + Lyric)
        //    Must merge into activeFileA's MediaItem and have its Favorite + Lyric rebound to that MediaItemId!
        var deletedMergedFileA = new MediaFile
        {
            Id = 11,
            ScanSourceId = 1,
            FilePath = "smb://192.168.1.10/music/old_copy/bohemian.flac",
            Title = "Bohemian Rhapsody",
            Artist = "Queen",
            Album = "A Night at the Opera",
            SizeBytes = 42_000_000,
            ContentHash = "sha256:aaa111",
            IsDeleted = true,
            DeletedAt = DateTime.UtcNow.AddDays(-5)
        };

        // 3. Soft-deleted orphan file B (no active copy, referenced by PlaylistSong + PlayHistory + MediaExternalReference)
        //    Must be preserved as a MediaItem with FileStatus = "Missing" so zero assets are lost!
        var deletedOrphanReferencedB = new MediaFile
        {
            Id = 12,
            ScanSourceId = 1,
            FilePath = "smb://192.168.1.10/music/rare/deleted_song.mp3",
            Title = "Rare Demo",
            Artist = "Indie Band",
            Album = "Lost Tapes",
            SizeBytes = 5_100_000,
            ContentHash = "sha256:bbb222",
            IsDeleted = true,
            DeletedAt = DateTime.UtcNow.AddDays(-10)
        };

        // 4. Unreferenced soft-deleted file C (no references anywhere)
        //    Must NOT create a MediaItem; should only be marked FileStatus = "Deleted".
        var deletedUnreferencedC = new MediaFile
        {
            Id = 13,
            ScanSourceId = 1,
            FilePath = "smb://192.168.1.10/music/trash/unreferenced.mp3",
            Title = "Junk Track",
            Artist = "Unknown Artist",
            Album = "Unknown Album",
            SizeBytes = 1_000_000,
            IsDeleted = true,
            DeletedAt = DateTime.UtcNow.AddDays(-30)
        };

        db.MediaFiles.AddRange(activeFileA, deletedMergedFileA, deletedOrphanReferencedB, deletedUnreferencedC);
        await db.SaveChangesAsync();

        // Attach all asset types across active & soft-deleted files
        var fav = new Favorite { UserId = 1, MediaFileId = 11 };
        var lyric = new Lyric { MediaFileId = 11, Content = "[00:00.00] Is this the real life?", Language = "en", Source = "Manual" };
        var ps = new PlaylistSong { PlaylistId = 1, MediaFileId = 12 };
        var hist = new PlayHistory { UserId = 1, MediaFileId = 12, PlayedAt = DateTime.UtcNow.AddHours(-2) };
        var extRef = new MediaExternalReference
        {
            MediaFileId = 12,
            Provider = "lastfm",
            SubjectType = "track",
            ExternalId = "mbid-rare-demo",
            MetadataFingerprint = "fp-12",
            MetadataJson = "{}"
        };
        var ident = new MediaIdentity
        {
            MediaFileId = 10,
            Provider = "MusicBrainz",
            RecordingId = "rec-bohemian",
            Confidence = 0.98,
            Status = "approved"
        };
        var tag = new MediaTag
        {
            MediaFileId = 10,
            Namespace = "rating",
            Key = "community",
            Value = "9.6",
            NumericValue = 9.6,
            Status = "approved"
        };

        db.Favorites.Add(fav);
        db.Lyrics.Add(lyric);
        db.PlaylistSongs.Add(ps);
        db.PlayHistories.Add(hist);
        db.MediaExternalReferences.Add(extRef);
        db.MediaIdentities.Add(ident);
        db.MediaTags.Add(tag);
        await db.SaveChangesAsync();

        var service = new MediaItemReconciliationService(db);

        // Phase A: DryRun must be strictly read-only
        var dryReport = await service.ReconcileAsync(new MediaItemReconciliationOptions(DryRun: true));
        Assert.True(dryReport.DryRun);
        Assert.False(dryReport.Applied);
        Assert.Equal(4, dryReport.TotalMediaFiles);
        Assert.Equal(1, dryReport.ActiveMediaFiles);
        Assert.Equal(2, dryReport.ReferencedDeletedMediaFiles);
        Assert.Equal(1, dryReport.UnreferencedDeletedMediaFiles);
        Assert.Equal(0, await db.MediaItems.CountAsync());
        Assert.Equal(0, await db.StorageEndpoints.CountAsync());

        // Phase B: Apply mode
        var applyReport = await service.ReconcileAsync(new MediaItemReconciliationOptions(DryRun: false));
        Assert.False(applyReport.DryRun);
        Assert.True(applyReport.Applied);
        Assert.Equal(1, applyReport.StorageEndpointsCreated);
        Assert.Equal(1, applyReport.FavoritesRebound);
        Assert.Equal(1, applyReport.LyricsRebound);
        Assert.Equal(1, applyReport.PlaylistSongsRebound);
        Assert.Equal(1, applyReport.PlayHistoriesRebound);
        Assert.Equal(1, applyReport.MediaExternalReferencesRebound);
        Assert.Equal(1, applyReport.MediaIdentitiesRebound);
        Assert.Equal(1, applyReport.MediaTagsRebound);

        // Reload and verify MediaFile links & statuses
        var mf10 = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 10);
        var mf11 = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 11);
        var mf12 = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 12);
        var mf13 = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 13);

        Assert.NotNull(mf10.MediaItemId);
        Assert.NotNull(mf11.MediaItemId);
        Assert.NotNull(mf12.MediaItemId);
        Assert.Null(mf13.MediaItemId);

        Assert.Equal("Online", mf10.FileStatus);
        Assert.Equal("Missing", mf12.FileStatus);
        Assert.Equal("Deleted", mf13.FileStatus);

        // Verify zero-loss asset rebinding to MediaItemId
        var reloadedFav = await db.Favorites.AsNoTracking().SingleAsync();
        var reloadedLyric = await db.Lyrics.AsNoTracking().SingleAsync();
        var reloadedPs = await db.PlaylistSongs.AsNoTracking().SingleAsync();
        var reloadedHist = await db.PlayHistories.AsNoTracking().SingleAsync();
        var reloadedExtRef = await db.MediaExternalReferences.AsNoTracking().SingleAsync();
        var reloadedIdent = await db.MediaIdentities.AsNoTracking().SingleAsync();
        var reloadedTag = await db.MediaTags.AsNoTracking().SingleAsync();

        Assert.Equal(mf11.MediaItemId, reloadedFav.MediaItemId);
        Assert.Equal(mf11.MediaItemId, reloadedLyric.MediaItemId);
        Assert.Equal(mf12.MediaItemId, reloadedPs.MediaItemId);
        Assert.Equal(mf12.MediaItemId, reloadedHist.MediaItemId);
        Assert.Equal(mf12.MediaItemId, reloadedExtRef.MediaItemId);
        Assert.Equal(mf10.MediaItemId, reloadedIdent.MediaItemId);
        Assert.Equal(mf10.MediaItemId, reloadedTag.MediaItemId);

        // Phase C: Re-running Apply is idempotent (creates zero duplicates)
        var secondRun = await service.ReconcileAsync(new MediaItemReconciliationOptions(DryRun: false));
        Assert.Equal(0, secondRun.MediaItemsCreated);
        Assert.Equal(0, secondRun.StorageEndpointsCreated);
        Assert.Equal(0, secondRun.FavoritesRebound);
        Assert.Equal(0, secondRun.PlaylistSongsRebound);
    }

    [Fact]
    public async Task ReconcileAsync_SoftDeletedFileSharingContentHashWithActiveFile_MergesIntoSameMediaItem()
    {
        await using var db = CreateSqliteDb();

        db.Users.Add(new User { Id = 1, Username = "bob", PasswordHash = "hash" });
        db.ScanSources.Add(new ScanSource { Id = 1, Name = "NAS", Path = "smb://nas/audio", UserId = 1 });
        db.MediaFiles.AddRange(
            new MediaFile
            {
                Id = 1,
                ScanSourceId = 1,
                FilePath = "smb://nas/audio/new/song.mp3",
                Title = "Shared Song",
                Artist = "Singer X",
                Album = "Album X",
                SizeBytes = 123456,
                ContentHash = "sha256:samehash",
                IsDeleted = false
            },
            new MediaFile
            {
                Id = 2,
                ScanSourceId = 1,
                FilePath = "smb://nas/audio/old/song.mp3",
                Title = "Shared Song",
                Artist = "Singer X",
                Album = "Album X",
                SizeBytes = 123456,
                ContentHash = "sha256:samehash",
                IsDeleted = true
            });
        await db.SaveChangesAsync();

        // Favorite points to the soft-deleted old copy (Id = 2)
        db.Favorites.Add(new Favorite { UserId = 1, MediaFileId = 2 });
        await db.SaveChangesAsync();

        var service = new MediaItemReconciliationService(db);
        var report = await service.ReconcileAsync(new MediaItemReconciliationOptions(DryRun: false));

        Assert.Equal(1, report.MediaItemsCreated);
        Assert.Equal(1, report.ReferencedDeletedMergedToActiveItem);
        Assert.Equal(0, report.ReferencedDeletedPreservedAsMissing);

        var mf1 = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 1);
        var mf2 = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 2);
        var fav = await db.Favorites.AsNoTracking().SingleAsync();

        Assert.NotNull(mf1.MediaItemId);
        Assert.Equal(mf1.MediaItemId, mf2.MediaItemId);
        Assert.Equal(mf1.MediaItemId, fav.MediaItemId);
        Assert.Equal("Online", mf1.FileStatus);
        Assert.Equal("Deleted", mf2.FileStatus);
    }

    [Fact]
    public async Task ReconcileAsync_MultiUserIsolation_AcoustIdAndFingerprintGrouping_AndContentKindInference()
    {
        await using var db = CreateSqliteDb();

        db.Users.AddRange(
            new User { Id = 1, Username = "alice", PasswordHash = "h" },
            new User { Id = 2, Username = "bob", PasswordHash = "h" });
        db.ScanSources.AddRange(
            new ScanSource { Id = 1, Name = "Alice Local", Path = "/mnt/alice/media", Type = "Local", UserId = 1 },
            new ScanSource { Id = 2, Name = "Bob NAS", Path = "smb://10.0.0.2/bobshare/lib", Type = "SMB", UserId = 2 });

        // 1 & 2: Grouped by AcoustId (no RecordingId) + duplicate lower-confidence identity ignored
        var acoustA = new MediaFile
        {
            Id = 101,
            ScanSourceId = 1,
            FilePath = "/mnt/alice/media/lectures/yijing01.mp3",
            ParentPath = "/mnt/alice/media/lectures",
            Title = "易经第1讲",
            Artist = "傅佩荣",
            Album = "国学易经",
            SizeBytes = 10_000,
            IsDeleted = false
        };
        var acoustB = new MediaFile
        {
            Id = 102,
            ScanSourceId = 1,
            FilePath = "/mnt/alice/media/lectures/yijing01_copy.mp3",
            ParentPath = "/mnt/alice/media/lectures",
            Title = "易经第1讲",
            Artist = "傅佩荣",
            Album = "国学易经",
            SizeBytes = 8_000,
            IsDeleted = false
        };
        // 3 & 4: Grouped by AudioFingerprint (Audiobook)
        var fpA = new MediaFile
        {
            Id = 103,
            ScanSourceId = 2,
            FilePath = "smb://10.0.0.2/bobshare/lib/有声书/book01.mp3",
            ParentPath = "smb://10.0.0.2/bobshare/lib/有声书",
            Title = "三体第1集",
            Artist = "播讲者",
            Album = "三体有声书",
            AudioFingerprint = "fp-santi-01",
            SizeBytes = 20_000,
            IsDeleted = false
        };
        var fpB = new MediaFile
        {
            Id = 104,
            ScanSourceId = 2,
            FilePath = "smb://10.0.0.2/bobshare/lib/有声书/book01_alt.mp3",
            ParentPath = "smb://10.0.0.2/bobshare/lib/有声书",
            Title = "三体第1集",
            Artist = "播讲者",
            Album = "三体有声书",
            AudioFingerprint = "fp-santi-01",
            SizeBytes = 15_000,
            IsDeleted = false
        };
        // 5: Singleton MusicVideo
        var mvFile = new MediaFile
        {
            Id = 105,
            ScanSourceId = 2,
            FilePath = "smb://10.0.0.2/bobshare/lib/mv/concert.mp4",
            ParentPath = "smb://10.0.0.2/bobshare/lib/mv",
            Title = "",
            Artist = "",
            Album = "",
            SizeBytes = 50_000,
            IsDeleted = false
        };
        // 6: Singleton Video (non-MV) with MediaExternalReference + MediaExternalSignals on soft-deleted row
        var videoDeletedReferenced = new MediaFile
        {
            Id = 106,
            ScanSourceId = 1,
            FilePath = "/other/path/doc.mkv",
            Title = "Documentary",
            Artist = "Director",
            Album = "Docs",
            SizeBytes = 90_000,
            IsDeleted = true
        };

        db.MediaFiles.AddRange(acoustA, acoustB, fpA, fpB, mvFile, videoDeletedReferenced);
        await db.SaveChangesAsync();

        db.MediaIdentities.AddRange(
            new MediaIdentity { MediaFileId = 101, Provider = "AcoustId", AcoustId = "AID-1", Confidence = 0.95, Status = "approved" },
            new MediaIdentity { MediaFileId = 101, Provider = "AcoustId2", AcoustId = "AID-OLD", Confidence = 0.88, Status = "approved" },
            new MediaIdentity { MediaFileId = 102, Provider = "AcoustId", AcoustId = "AID-1", Confidence = 0.92, Status = "approved" });

        var extRef = new MediaExternalReference
        {
            MediaFileId = 106,
            Provider = "douban",
            SubjectType = "video",
            ExternalId = "db-106",
            MetadataFingerprint = "fp-106",
            MetadataJson = "{\"title\":\"Documentary\"}"
        };
        db.MediaExternalReferences.Add(extRef);
        await db.SaveChangesAsync();

        db.MediaExternalSignals.Add(new MediaExternalSignal
        {
            MediaExternalReferenceId = extRef.Id,
            SignalKey = "rating",
            RawValue = 9.1,
            NormalizedScore = 0.91
        });
        await db.SaveChangesAsync();

        var service = new MediaItemReconciliationService(db);
        var report = await service.ReconcileAsync(new MediaItemReconciliationOptions(DryRun: false, BatchSize: 100));

        Assert.True(report.Applied);
        Assert.Equal(2, report.StorageEndpointsCreated);
        Assert.Equal(2, report.MatchedByIdentity);
        Assert.Equal(2, report.MatchedByAudioFingerprint);
        Assert.Equal(2, report.MatchedBySingleton);
        Assert.Equal(4, report.MediaItemsCreated);
        Assert.Equal(1, report.ReferencedDeletedPreservedAsMissing);

        // Verify StorageEndpoint user isolation
        var epAlice = await db.StorageEndpoints.AsNoTracking().SingleAsync(e => e.LegacyScanSourceId == 1);
        var epBob = await db.StorageEndpoints.AsNoTracking().SingleAsync(e => e.LegacyScanSourceId == 2);
        Assert.Equal(1, epAlice.UserId);
        Assert.Equal(2, epBob.UserId);
        Assert.Equal("10.0.0.2", epBob.Host);
        Assert.Equal("bobshare", epBob.ShareName);
        Assert.Equal("lib", epBob.BasePath);

        // Verify ContentKind & CollectionType inference
        var mf101 = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 101);
        var mf102 = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 102);
        Assert.Equal(mf101.MediaItemId, mf102.MediaItemId);
        var lectureItem = await db.MediaItems.AsNoTracking().SingleAsync(i => i.Id == mf101.MediaItemId);
        Assert.Equal("Lecture", lectureItem.ContentKind);

        var mf103 = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 103);
        var mf104 = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 104);
        Assert.Equal(mf103.MediaItemId, mf104.MediaItemId);
        var audiobookItem = await db.MediaItems.AsNoTracking().SingleAsync(i => i.Id == mf103.MediaItemId);
        Assert.Equal("Audiobook", audiobookItem.ContentKind);

        var mf105 = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 105);
        var mvItem = await db.MediaItems.AsNoTracking().SingleAsync(i => i.Id == mf105.MediaItemId);
        Assert.Equal("Video", mvItem.MediaType);
        Assert.Equal("MusicVideo", mvItem.ContentKind);

        var mf106 = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 106);
        Assert.Equal("Missing", mf106.FileStatus);
        var docItem = await db.MediaItems.AsNoTracking().SingleAsync(i => i.Id == mf106.MediaItemId);
        Assert.Equal("Video", docItem.MediaType);
        Assert.Equal("Video", docItem.ContentKind);

        // Verify MediaExternalReference + MediaExternalSignals preserved intact
        var reloadedRef = await db.MediaExternalReferences.Include(r => r.Signals).SingleAsync(r => r.Id == extRef.Id);
        Assert.Equal(mf106.MediaItemId, reloadedRef.MediaItemId);
        var signal = Assert.Single(reloadedRef.Signals);
        Assert.Equal("rating", signal.SignalKey);
        Assert.Equal(9.1, signal.RawValue);

        // Idempotency check: second Apply run creates 0 items/endpoints/people/collections
        var secondRun = await service.ReconcileAsync(new MediaItemReconciliationOptions(DryRun: false));
        Assert.Equal(0, secondRun.MediaItemsCreated);
        Assert.Equal(0, secondRun.StorageEndpointsCreated);
        Assert.Equal(0, secondRun.PeopleCreated);
        Assert.Equal(0, secondRun.CollectionsCreated);
    }
}
