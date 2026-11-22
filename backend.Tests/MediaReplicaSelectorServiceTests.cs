using System.Security.Claims;
using System.Text;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Logging.Abstractions;
using Moq;
using WebMusic.Backend.Controllers;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

public class MediaReplicaSelectorServiceTests
{
    private static AppDbContext CreateDb()
    {
        var options = new DbContextOptionsBuilder<AppDbContext>()
            .UseSqlite($"Data Source=file:replica_{Guid.NewGuid():N}?mode=memory&cache=shared")
            .Options;
        var db = new AppDbContext(options);
        db.Database.OpenConnection();
        db.Database.EnsureCreated();
        db.Users.AddRange(
            new User { Id = 1, Username = "alice", PasswordHash = "x", IsAdmin = false, Role = "User" },
            new User { Id = 2, Username = "bob", PasswordHash = "x", IsAdmin = false, Role = "User" });
        db.SaveChanges();
        return db;
    }

    private static MediaController CreateController(
        AppDbContext db,
        ISmbService smb,
        int userId = 1,
        bool isAdmin = false)
    {
        var selector = new MediaReplicaSelectorService(db);
        var dataService = new DataManagementService(db, NullLogger<DataManagementService>.Instance);
        var pathResolver = new PathResolver();
        var shareAccess = new Mock<IShareAccessService>();

        var claims = new List<Claim>
        {
            new("sub", userId.ToString()),
            new(ClaimTypes.Role, isAdmin ? "Admin" : "User")
        };

        return new MediaController(db, smb, pathResolver, dataService, shareAccess.Object, selector)
        {
            ControllerContext = new ControllerContext
            {
                HttpContext = new DefaultHttpContext
                {
                    User = new ClaimsPrincipal(new ClaimsIdentity(claims, "test"))
                }
            }
        };
    }

    [Fact]
    public async Task SelectBest_OrdersByLowerStoragePriorityFirst_ThenQuality()
    {
        using var db = CreateDb();
        var srcPrimary = new ScanSource { Id = 1, Name = "Primary", Path = "smb://nas1/music", UserId = 1 };
        var srcBackup = new ScanSource { Id = 2, Name = "Backup", Path = "smb://nas2/music", UserId = 1 };
        var epPrimary = new StorageEndpoint { Id = 10, Name = "Primary NAS", UserId = 1, Priority = 10, IsOnline = true };
        var epBackup = new StorageEndpoint { Id = 20, Name = "Backup NAS", UserId = 1, Priority = 200, IsOnline = true };
        var item = new MediaItem { Id = 100, MediaType = "Audio", ContentKind = "Music", CanonicalTitle = "Track", NormalizedTitle = "track" };

        db.ScanSources.AddRange(srcPrimary, srcBackup);
        db.StorageEndpoints.AddRange(epPrimary, epBackup);
        db.MediaItems.Add(item);

        // Backup has higher quality (FLAC), Primary has MP3, but Primary has lower Priority (10 < 200).
        db.MediaFiles.AddRange(
            new MediaFile
            {
                Id = 1,
                MediaItemId = 100,
                ScanSourceId = 1,
                StorageEndpointId = 10,
                FilePath = "smb://nas1/music/track.mp3",
                FileStatus = "Online",
                Container = "mp3",
                AudioCodec = "mp3",
                BitrateKbps = 320,
                SizeBytes = 8_000_000,
                Duration = TimeSpan.FromSeconds(200)
            },
            new MediaFile
            {
                Id = 2,
                MediaItemId = 100,
                ScanSourceId = 2,
                StorageEndpointId = 20,
                FilePath = "smb://nas2/music/track.flac",
                FileStatus = "Online",
                Container = "flac",
                AudioCodec = "flac",
                BitDepth = 24,
                SampleRateHz = 96000,
                BitrateKbps = 2800,
                SizeBytes = 60_000_000,
                Duration = TimeSpan.FromSeconds(200)
            });
        await db.SaveChangesAsync();

        var selector = new MediaReplicaSelectorService(db);
        var best = await selector.SelectBestPlayableFileAsync(100, userId: 1);

        Assert.NotNull(best);
        Assert.Equal(1, best!.Id);
    }

    [Fact]
    public async Task SelectBest_AudioQualityHierarchy_DsdBeatsHiResBeatsFlacBeatsHighMp3BeatsLowMp3()
    {
        using var db = CreateDb();
        var src = new ScanSource { Id = 1, Name = "NAS", Path = "smb://nas/music", UserId = null };
        var ep = new StorageEndpoint { Id = 10, Name = "NAS", UserId = null, Priority = 50, IsOnline = true };
        var item = new MediaItem { Id = 101, MediaType = "Audio", ContentKind = "Music", CanonicalTitle = "Symphony", NormalizedTitle = "symphony" };

        db.ScanSources.Add(src);
        db.StorageEndpoints.Add(ep);
        db.MediaItems.Add(item);

        db.MediaFiles.AddRange(
            new MediaFile { Id = 1, MediaItemId = 101, ScanSourceId = 1, StorageEndpointId = 10, FilePath = "/a/128.mp3", FileStatus = "Online", Container = "mp3", BitrateKbps = 128, Duration = TimeSpan.FromSeconds(200) },
            new MediaFile { Id = 2, MediaItemId = 101, ScanSourceId = 1, StorageEndpointId = 10, FilePath = "/a/320.mp3", FileStatus = "Online", Container = "mp3", BitrateKbps = 320, Duration = TimeSpan.FromSeconds(200) },
            new MediaFile { Id = 3, MediaItemId = 101, ScanSourceId = 1, StorageEndpointId = 10, FilePath = "/a/cd.flac", FileStatus = "Online", Container = "flac", BitDepth = 16, SampleRateHz = 44100, BitrateKbps = 900, Duration = TimeSpan.FromSeconds(200) },
            new MediaFile { Id = 4, MediaItemId = 101, ScanSourceId = 1, StorageEndpointId = 10, FilePath = "/a/hires.flac", FileStatus = "Online", Container = "flac", BitDepth = 24, SampleRateHz = 96000, BitrateKbps = 2900, Duration = TimeSpan.FromSeconds(200) },
            new MediaFile { Id = 5, MediaItemId = 101, ScanSourceId = 1, StorageEndpointId = 10, FilePath = "/a/master.dsf", FileStatus = "Online", Container = "dsf", AudioCodec = "dsd", SampleRateHz = 2822400, Duration = TimeSpan.FromSeconds(200) }
        );
        await db.SaveChangesAsync();

        var selector = new MediaReplicaSelectorService(db);
        var ordered = await selector.GetOrderedPlayableFilesAsync(101, userId: 1);

        Assert.Equal(new[] { 5, 4, 3, 2, 1 }, ordered.Select(f => f.Id).ToArray());
    }

    [Fact]
    public async Task SelectBest_VideoQualityHierarchy_HigherResolutionAndBitrateWins()
    {
        using var db = CreateDb();
        var src = new ScanSource { Id = 1, Name = "NAS", Path = "smb://nas/video", UserId = null };
        var ep = new StorageEndpoint { Id = 10, Name = "NAS", UserId = null, Priority = 50, IsOnline = true };
        var item = new MediaItem { Id = 102, MediaType = "Video", ContentKind = "Lecture", CanonicalTitle = "Yijing Ep1", NormalizedTitle = "yijing ep1" };

        db.ScanSources.Add(src);
        db.StorageEndpoints.Add(ep);
        db.MediaItems.Add(item);

        db.MediaFiles.AddRange(
            new MediaFile { Id = 1, MediaItemId = 102, ScanSourceId = 1, StorageEndpointId = 10, MediaType = "Video", FilePath = "/v/720p.mp4", FileStatus = "Online", Width = 1280, Height = 720, BitrateKbps = 3000 },
            new MediaFile { Id = 2, MediaItemId = 102, ScanSourceId = 1, StorageEndpointId = 10, MediaType = "Video", FilePath = "/v/1080p_low.mp4", FileStatus = "Online", Width = 1920, Height = 1080, BitrateKbps = 4000 },
            new MediaFile { Id = 3, MediaItemId = 102, ScanSourceId = 1, StorageEndpointId = 10, MediaType = "Video", FilePath = "/v/1080p_high.mp4", FileStatus = "Online", Width = 1920, Height = 1080, BitrateKbps = 12000 },
            new MediaFile { Id = 4, MediaItemId = 102, ScanSourceId = 1, StorageEndpointId = 10, MediaType = "Video", FilePath = "/v/4k.mkv", FileStatus = "Online", Width = 3840, Height = 2160, BitrateKbps = 20000 }
        );
        await db.SaveChangesAsync();

        var selector = new MediaReplicaSelectorService(db);
        var ordered = await selector.GetOrderedPlayableFilesAsync(102, userId: 1);

        Assert.Equal(new[] { 4, 3, 2, 1 }, ordered.Select(f => f.Id).ToArray());
    }

    [Fact]
    public async Task SelectBest_FallsBackToBackupNas_WhenPrimaryEndpointOfflineOrFileNotOnline()
    {
        using var db = CreateDb();
        var srcPrimary = new ScanSource { Id = 1, Name = "Primary", Path = "smb://nas1/music", UserId = 1 };
        var srcBackup = new ScanSource { Id = 2, Name = "Backup", Path = "smb://nas2/music", UserId = 1 };
        var epPrimaryOffline = new StorageEndpoint { Id = 10, Name = "Primary NAS", UserId = 1, Priority = 10, IsOnline = false };
        var epPrimaryOnline = new StorageEndpoint { Id = 11, Name = "Primary NAS 2", UserId = 1, Priority = 20, IsOnline = true };
        var epBackup = new StorageEndpoint { Id = 20, Name = "Backup NAS", UserId = 1, Priority = 200, IsOnline = true };
        var item = new MediaItem { Id = 103, MediaType = "Audio", ContentKind = "Music", CanonicalTitle = "Fallback Song", NormalizedTitle = "fallback song" };

        db.ScanSources.AddRange(srcPrimary, srcBackup);
        db.StorageEndpoints.AddRange(epPrimaryOffline, epPrimaryOnline, epBackup);
        db.MediaItems.Add(item);

        db.MediaFiles.AddRange(
            // Primary NAS is offline (IsOnline = false)
            new MediaFile { Id = 1, MediaItemId = 103, ScanSourceId = 1, StorageEndpointId = 10, FilePath = "/nas1/song.flac", FileStatus = "Online" },
            // Secondary primary has FileStatus = Missing
            new MediaFile { Id = 2, MediaItemId = 103, ScanSourceId = 1, StorageEndpointId = 11, FilePath = "/nas1b/song.flac", FileStatus = "Missing" },
            // Backup NAS is online and Online file
            new MediaFile { Id = 3, MediaItemId = 103, ScanSourceId = 2, StorageEndpointId = 20, FilePath = "/nas2/song.mp3", FileStatus = "Online", BitrateKbps = 320 }
        );
        await db.SaveChangesAsync();

        var selector = new MediaReplicaSelectorService(db);
        var best = await selector.SelectBestPlayableFileAsync(103, userId: 1);

        Assert.NotNull(best);
        Assert.Equal(3, best!.Id);
    }

    [Fact]
    public async Task SelectBest_EnforcesUserIsolation_AndSupportsLegacyScanSourceFallback()
    {
        using var db = CreateDb();
        var bobSource = new ScanSource { Id = 1, Name = "Bob Private", Path = "smb://bob/music", UserId = 2 };
        var aliceLegacySource = new ScanSource { Id = 2, Name = "Alice Legacy", Path = "smb://alice/music", UserId = 1 };
        var bobEndpoint = new StorageEndpoint { Id = 10, Name = "Bob NAS", UserId = 2, Priority = 10, IsOnline = true };
        var item = new MediaItem { Id = 104, MediaType = "Audio", ContentKind = "Music", CanonicalTitle = "Shared Work", NormalizedTitle = "shared work" };

        db.ScanSources.AddRange(bobSource, aliceLegacySource);
        db.StorageEndpoints.Add(bobEndpoint);
        db.MediaItems.Add(item);

        db.MediaFiles.AddRange(
            // Bob's higher-priority private replica
            new MediaFile { Id = 1, MediaItemId = 104, ScanSourceId = 1, StorageEndpointId = 10, FilePath = "/bob/song.flac", FileStatus = "Online" },
            // Alice's legacy ScanSource replica (StorageEndpointId == null)
            new MediaFile { Id = 2, MediaItemId = 104, ScanSourceId = 2, StorageEndpointId = null, FilePath = "/alice/song.mp3", FileStatus = "Online" }
        );
        await db.SaveChangesAsync();

        var selector = new MediaReplicaSelectorService(db);

        var aliceBest = await selector.SelectBestPlayableFileAsync(104, userId: 1, isAdmin: false);
        Assert.NotNull(aliceBest);
        Assert.Equal(2, aliceBest!.Id);

        var bobBest = await selector.SelectBestPlayableFileAsync(104, userId: 2, isAdmin: false);
        Assert.NotNull(bobBest);
        Assert.Equal(1, bobBest!.Id);

        var adminBest = await selector.SelectBestPlayableFileAsync(104, userId: 99, isAdmin: true);
        Assert.NotNull(adminBest);
        Assert.Equal(1, adminBest!.Id);
    }

    [Fact]
    public async Task MediaController_StreamFileAndStreamMediaItem_FallbackGracefullyToBackupReplica()
    {
        using var db = CreateDb();
        var srcPrimary = new ScanSource { Id = 1, Name = "Primary", Path = "smb://nas1/music", UserId = 1 };
        var srcBackup = new ScanSource { Id = 2, Name = "Backup", Path = "smb://nas2/music", UserId = 1 };
        var epPrimary = new StorageEndpoint { Id = 10, Name = "Primary NAS", UserId = 1, Priority = 10, IsOnline = false };
        var epBackup = new StorageEndpoint { Id = 20, Name = "Backup NAS", UserId = 1, Priority = 200, IsOnline = true };
        var item = new MediaItem { Id = 105, MediaType = "Audio", ContentKind = "Music", CanonicalTitle = "Resilient", NormalizedTitle = "resilient" };

        db.ScanSources.AddRange(srcPrimary, srcBackup);
        db.StorageEndpoints.AddRange(epPrimary, epBackup);
        db.MediaItems.Add(item);

        db.MediaFiles.AddRange(
            new MediaFile { Id = 1, MediaItemId = 105, ScanSourceId = 1, StorageEndpointId = 10, FilePath = "smb://nas1/music/resilient.flac", FileStatus = "Online" },
            new MediaFile { Id = 2, MediaItemId = 105, ScanSourceId = 2, StorageEndpointId = 20, FilePath = "smb://nas2/music/resilient.mp3", FileStatus = "Online" }
        );
        await db.SaveChangesAsync();

        var mockSmb = new Mock<ISmbService>();
        mockSmb.Setup(s => s.OpenFile(It.Is<ScanSource>(src => src.Id == 2), "smb://nas2/music/resilient.mp3"))
            .Returns(() => new MemoryStream(Encoding.UTF8.GetBytes("backup-audio-bytes")));

        var controller = CreateController(db, mockSmb.Object, userId: 1);

        // 1. Existing MediaFileId endpoint falls back from offline primary (Id=1) to online backup (Id=2).
        var fileResult = await controller.StreamFile(1);
        var streamResult1 = Assert.IsType<FileStreamResult>(fileResult);
        Assert.Equal("audio/mpeg", streamResult1.ContentType);

        // 2. MediaItemId endpoint selects backup (Id=2) directly.
        var itemResult = await controller.StreamMediaItem(105);
        var streamResult2 = Assert.IsType<FileStreamResult>(itemResult);
        Assert.Equal("audio/mpeg", streamResult2.ContentType);
    }

    [Fact]
    public async Task ResolvePlayableFileForMediaFileAsync_DirectOnline_FallbackToSibling_AndNullWhenUnrecoverable()
    {
        using var db = CreateDb();
        var src = new ScanSource { Id = 1, Name = "NAS", Path = "smb://nas/music", UserId = 1 };
        var epOffline = new StorageEndpoint { Id = 10, Name = "Primary", UserId = 1, Priority = 10, IsOnline = false };
        var epOnline = new StorageEndpoint { Id = 20, Name = "Backup", UserId = 1, Priority = 100, IsOnline = true };
        var item = new MediaItem { Id = 200, MediaType = "Audio", ContentKind = "Music", CanonicalTitle = "Song", NormalizedTitle = "song" };

        db.ScanSources.Add(src);
        db.StorageEndpoints.AddRange(epOffline, epOnline);
        db.MediaItems.Add(item);
        db.MediaFiles.AddRange(
            new MediaFile { Id = 1, MediaItemId = 200, ScanSourceId = 1, StorageEndpointId = 10, FilePath = "/p/s.flac", FileStatus = "Online" },
            new MediaFile { Id = 2, MediaItemId = 200, ScanSourceId = 1, StorageEndpointId = 20, FilePath = "/b/s.mp3", FileStatus = "Online" },
            new MediaFile { Id = 3, MediaItemId = null, ScanSourceId = 1, StorageEndpointId = 10, FilePath = "/p/orphan.mp3", FileStatus = "Online" });
        await db.SaveChangesAsync();

        var selector = new MediaReplicaSelectorService(db);

        // Online file returns directly
        var direct = await selector.ResolvePlayableFileForMediaFileAsync(2, userId: 1);
        Assert.NotNull(direct);
        Assert.Equal(2, direct!.Id);

        // Offline primary falls back to online backup via MediaItemId
        var fallback = await selector.ResolvePlayableFileForMediaFileAsync(1, userId: 1);
        Assert.NotNull(fallback);
        Assert.Equal(2, fallback!.Id);

        // Offline orphan without MediaItemId returns null
        Assert.Null(await selector.ResolvePlayableFileForMediaFileAsync(3, userId: 1));

        // Non-existent file returns null
        Assert.Null(await selector.ResolvePlayableFileForMediaFileAsync(999, userId: 1));
    }

    [Fact]
    public void ComputeQualityScore_CoversLossyCodecs_EstimatedBitrate_AndAllVideoResolutionsAndFps()
    {
        // Lossy codec hierarchy at identical bitrate: Opus > AAC/M4A > OGG/Vorbis > MP3 > Unknown
        var opus = new MediaFile { FilePath = "/a/t.opus", BitrateKbps = 192 };
        var aac = new MediaFile { FilePath = "/a/t.m4a", BitrateKbps = 192 };
        var ogg = new MediaFile { FilePath = "/a/t.ogg", BitrateKbps = 192 };
        var mp3 = new MediaFile { FilePath = "/a/t.mp3", BitrateKbps = 192 };
        var unknown = new MediaFile { FilePath = "/a/t.xyz", SizeBytes = 2_400_000, Duration = TimeSpan.FromSeconds(100) };

        Assert.True(MediaReplicaSelectorService.ComputeQualityScore(opus) > MediaReplicaSelectorService.ComputeQualityScore(aac));
        Assert.True(MediaReplicaSelectorService.ComputeQualityScore(aac) > MediaReplicaSelectorService.ComputeQualityScore(ogg));
        Assert.True(MediaReplicaSelectorService.ComputeQualityScore(ogg) > MediaReplicaSelectorService.ComputeQualityScore(mp3));
        Assert.True(MediaReplicaSelectorService.ComputeQualityScore(mp3) > MediaReplicaSelectorService.ComputeQualityScore(unknown));

        // Video resolution tiers + 60fps bonus
        var v1440 = new MediaFile { MediaType = "Video", FilePath = "/v/1440.mp4", Width = 2560, Height = 1440, Fps = 60.0, BitrateKbps = 8000 };
        var v480 = new MediaFile { MediaType = "Video", FilePath = "/v/480.mp4", Width = 854, Height = 480, BitrateKbps = 1500 };
        var vSd = new MediaFile { MediaType = "Video", FilePath = "/v/sd.mp4", Width = 320, Height = 240, BitrateKbps = 500 };
        var vUnknown = new MediaFile { MediaType = "Video", FilePath = "/v/u.mp4" };

        Assert.True(MediaReplicaSelectorService.ComputeQualityScore(v1440) > MediaReplicaSelectorService.ComputeQualityScore(v480));
        Assert.True(MediaReplicaSelectorService.ComputeQualityScore(v480) > MediaReplicaSelectorService.ComputeQualityScore(vSd));
        Assert.True(MediaReplicaSelectorService.ComputeQualityScore(vSd) > MediaReplicaSelectorService.ComputeQualityScore(vUnknown));
    }
}
