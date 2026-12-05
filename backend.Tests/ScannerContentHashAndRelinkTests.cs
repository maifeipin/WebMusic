using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading.Tasks;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;
using Moq;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

public class ScannerContentHashAndRelinkTests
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
    public async Task ComputeContentHashAsync_DistinguishesFilesWithIdentical8KbHeaderButDifferentPayload()
    {
        // Two 3 MB files sharing an identical 64 KB ID3v2/cover header, differing only in the middle/tail
        var payloadA = new byte[3 * 1024 * 1024];
        var payloadB = new byte[3 * 1024 * 1024];

        for (int i = 0; i < 65536; i++)
        {
            payloadA[i] = (byte)(i % 251);
            payloadB[i] = (byte)(i % 251);
        }

        // Different audio data in the middle and tail
        payloadA[payloadA.Length / 2] = 0xAA;
        payloadB[payloadB.Length / 2] = 0xBB;
        payloadA[^1024] = 0x11;
        payloadB[^1024] = 0x22;

        using var streamA = new MemoryStream(payloadA);
        using var streamB = new MemoryStream(payloadB);

        var hashA = await ScannerService.ComputeContentHashAsync(streamA);
        var hashB = await ScannerService.ComputeContentHashAsync(streamB);

        Assert.NotEqual(hashA, hashB);
        // Must reset seekable stream back to offset 0 for TagLib
        Assert.Equal(0, streamA.Position);
        Assert.Equal(0, streamB.Position);
    }

    [Fact]
    public async Task ScanFileAsync_WhenFileMovedToNewDirectory_RelinksByContentHashAndPreservesMediaItemId()
    {
        await using var db = CreateSqliteDb();

        var user = new User { Id = 1, Username = "u1", PasswordHash = "h" };
        var source = new ScanSource { Id = 1, Name = "NAS", Path = "smb://nas/media", UserId = 1 };
        db.Users.Add(user);
        db.ScanSources.Add(source);
        await db.SaveChangesAsync();

        // Video payload (ScannerService allows filename fallback when TagLib can't parse raw bytes of .mp4)
        var videoBytes = new byte[128 * 1024];
        new Random(42).NextBytes(videoBytes);

        var oldPath = "smb://nas/media/unsorted/yijing_01.mp4";
        var newPath = "smb://nas/media/guoxue/fupeirong/yijing_01.mp4";

        var filesOnSmb = new Dictionary<string, byte[]>(StringComparer.Ordinal)
        {
            [oldPath] = videoBytes
        };

        var mockSmb = new Mock<ISmbService>();
        mockSmb.Setup(s => s.ListFiles(It.IsAny<ScanSource>(), It.IsAny<string>()))
            .Returns(() => filesOnSmb.Keys.ToList());
        mockSmb.Setup(s => s.OpenFile(It.IsAny<ScanSource>(), It.IsAny<string>()))
            .Returns((ScanSource _, string p) => filesOnSmb.TryGetValue(p, out var bytes) ? new MemoryStream(bytes) : null);

        var scanner = new ScannerService(
            db,
            mockSmb.Object,
            NullLogger<ScannerService>.Instance,
            new Mock<IServiceScopeFactory>().Object,
            new ScanStateService());

        // 1. Initial scan ingests oldPath and creates MediaItem + MediaFile
        var initialCount = await scanner.ScanSourceAsync(1);
        Assert.Equal(1, initialCount);

        var originalFile = await db.MediaFiles.AsNoTracking().SingleAsync();
        Assert.Equal(oldPath, originalFile.FilePath);
        Assert.NotNull(originalFile.MediaItemId);
        Assert.StartsWith("sha256:", originalFile.ContentHash);

        var originalFileId = originalFile.Id;
        var originalMediaItemId = originalFile.MediaItemId!.Value;

        // Attach a user Favorite to this MediaItem before the move
        db.Favorites.Add(new Favorite { UserId = 1, MediaFileId = originalFileId, MediaItemId = originalMediaItemId });
        await db.SaveChangesAsync();

        // 2. Simulate NAS directory reorganization: file moves from oldPath -> newPath
        filesOnSmb.Remove(oldPath);
        filesOnSmb[newPath] = videoBytes;

        var rescanCount = await scanner.ScanSourceAsync(1);
        Assert.Equal(1, rescanCount);

        // Must NOT create duplicate MediaFile or MediaItem!
        Assert.Equal(1, await db.MediaFiles.CountAsync());
        Assert.Equal(1, await db.MediaItems.CountAsync());

        var relinkedFile = await db.MediaFiles.AsNoTracking().SingleAsync();
        Assert.Equal(originalFileId, relinkedFile.Id);
        Assert.Equal(originalMediaItemId, relinkedFile.MediaItemId);
        Assert.Equal(newPath, relinkedFile.FilePath);
        Assert.Equal("Online", relinkedFile.FileStatus);
        Assert.False(relinkedFile.IsDeleted);

        // User Favorite remains intact and bound to the exact same MediaItemId
        var fav = await db.Favorites.AsNoTracking().SingleAsync();
        Assert.Equal(originalMediaItemId, fav.MediaItemId);
    }

    [Fact]
    public async Task ScanFileAsync_WhenFileCopiedToBackupSource_AttachesReplicaToExistingMediaItem()
    {
        await using var db = CreateSqliteDb();

        db.Users.Add(new User { Id = 1, Username = "u1", PasswordHash = "h" });
        var primarySource = new ScanSource { Id = 1, Name = "Primary NAS", Path = "smb://nas1/media", UserId = 1 };
        var backupSource = new ScanSource { Id = 2, Name = "Backup NAS", Path = "smb://nas2/backup", UserId = 1 };
        db.ScanSources.AddRange(primarySource, backupSource);
        await db.SaveChangesAsync();

        var videoBytes = new byte[64 * 1024];
        new Random(99).NextBytes(videoBytes);

        var primaryPath = "smb://nas1/media/lectures/ep01.mp4";
        var backupPath = "smb://nas2/backup/lectures/ep01.mp4";

        var mockSmb = new Mock<ISmbService>();
        mockSmb.Setup(s => s.OpenFile(primarySource, primaryPath)).Returns(() => new MemoryStream(videoBytes));
        mockSmb.Setup(s => s.OpenFile(backupSource, backupPath)).Returns(() => new MemoryStream(videoBytes));

        var scanner = new ScannerService(
            db,
            mockSmb.Object,
            NullLogger<ScannerService>.Instance,
            new Mock<IServiceScopeFactory>().Object,
            new ScanStateService());

        Assert.True(await scanner.ScanFileAsync(primarySource, primaryPath));
        Assert.True(await scanner.ScanFileAsync(backupSource, backupPath));

        // 2 physical MediaFiles, but only 1 logical MediaItem!
        Assert.Equal(2, await db.MediaFiles.CountAsync());
        Assert.Equal(1, await db.MediaItems.CountAsync());

        var files = await db.MediaFiles.AsNoTracking().OrderBy(f => f.Id).ToListAsync();
        Assert.NotNull(files[0].MediaItemId);
        Assert.Equal(files[0].MediaItemId, files[1].MediaItemId);
        Assert.NotEqual(files[0].StorageEndpointId, files[1].StorageEndpointId);
    }

    [Fact]
    public async Task ScanFileAsync_AppliesAutoTagRulesAndCollectionInheritance()
    {
        await using var db = CreateSqliteDb();

        db.Users.Add(new User { Id = 1, Username = "u1", PasswordHash = "h" });
        var source = new ScanSource { Id = 1, Name = "Lectures", Path = "smb://nas/lectures", UserId = 1 };
        var fuPeirong = new Person { Id = 1, Name = "傅佩荣", NormalizedName = "傅佩荣" };
        var topicGuoxue = new TaxonomyNode { Id = 1, Dimension = "topic", Name = "国学", NormalizedName = "国学", Path = "guoxue", IsSystem = true };
        var topicYijing = new TaxonomyNode { Id = 2, Dimension = "topic", Name = "易经", NormalizedName = "易经", AliasesJson = "[\"周易\"]", ParentId = 1, Path = "guoxue.yijing", IsSystem = true };
        var course = new Collection { Id = 1, CollectionType = "Course", Title = "傅佩荣讲易经64卦", NormalizedTitle = "傅佩荣讲易经64卦" };

        db.ScanSources.Add(source);
        db.People.Add(fuPeirong);
        db.TaxonomyNodes.AddRange(topicGuoxue, topicYijing);
        db.Collections.Add(course);
        await db.SaveChangesAsync();

        // Seed Episode 1 already in the Course with Person + Topic configured
        var ep1 = new MediaItem
        {
            Id = 1,
            MediaType = "Video",
            ContentKind = "Lecture",
            CanonicalTitle = "第01集 乾卦",
            NormalizedTitle = "第01集 乾卦",
            SortTitle = "第01集 乾卦",
            CollectionId = 1
        };
        db.MediaItems.Add(ep1);
        await db.SaveChangesAsync();

        db.MediaItemPeople.Add(new MediaItemPerson { MediaItemId = 1, PersonId = 1, Role = "Speaker", OrderIndex = 0 });
        db.MediaItemTaxonomies.Add(new MediaItemTaxonomy { MediaItemId = 1, TaxonomyNodeId = 2, Source = "Manual" });

        // Configure AutoTagRule: path matching "傅佩荣讲易经64卦" assigns Collection 1
        db.AutoTagRules.Add(new AutoTagRule
        {
            Name = "Assign Yijing Course",
            Pattern = "傅佩荣讲易经64卦",
            TargetType = "Collection",
            TargetId = 1,
            IsRegex = false,
            Priority = 10,
            IsEnabled = true
        });
        await db.SaveChangesAsync();

        // Scan Episode 2 (no embedded tags — only path matches AutoTagRule -> Collection -> inherits Person & Topic!)
        var ep2Bytes = new byte[32 * 1024];
        new Random(7).NextBytes(ep2Bytes);
        var ep2Path = "smb://nas/lectures/傅佩荣讲易经64卦/第02集_坤卦.mp4";

        var mockSmb = new Mock<ISmbService>();
        mockSmb.Setup(s => s.OpenFile(source, ep2Path)).Returns(() => new MemoryStream(ep2Bytes));

        var scanner = new ScannerService(
            db,
            mockSmb.Object,
            NullLogger<ScannerService>.Instance,
            new Mock<IServiceScopeFactory>().Object,
            new ScanStateService());

        Assert.True(await scanner.ScanFileAsync(source, ep2Path));

        var ep2File = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.FilePath == ep2Path);
        Assert.NotNull(ep2File.MediaItemId);

        var ep2Item = await db.MediaItems
            .AsNoTracking()
            .Include(i => i.People)
            .Include(i => i.Taxonomies)
            .SingleAsync(i => i.Id == ep2File.MediaItemId.Value);

        Assert.Equal(1, ep2Item.CollectionId);
        Assert.Equal("Lecture", ep2Item.ContentKind);
        Assert.Contains(ep2Item.People, p => p.PersonId == 1);
        Assert.Contains(ep2Item.Taxonomies, t => t.TaxonomyNodeId == 2 && t.Source == "CollectionInherited");
    }
}
