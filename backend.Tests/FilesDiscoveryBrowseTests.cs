using System.Security.Claims;
using System.Text.Json;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Logging.Abstractions;
using SMBLibrary.Client;
using WebMusic.Backend.Controllers;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using WebMusic.Backend.Services.StorageRead;
using Xunit;

namespace WebMusic.Backend.Tests;

public class FilesDiscoveryBrowseTests
{
    [Fact]
    public void MediaFileFilter_HidesTemporaryDownloadsAndRecycleBin()
    {
        Assert.True(MediaFileFilter.IsTemporaryDownloadFile("Movie.2026.mkv.!qB"));
        Assert.True(MediaFileFilter.IsTemporaryDownloadFile("Series.S01E01.mp4.part"));
        Assert.True(MediaFileFilter.IsTemporaryDownloadFile("file.tmp"));
        Assert.True(MediaFileFilter.IsTemporaryDownloadFile("track.flac.aria2"));
        Assert.True(MediaFileFilter.IsIgnoredSystemFile("#recycle"));
        Assert.True(MediaFileFilter.IsIgnoredSystemFile("@eaDir"));

        Assert.False(MediaFileFilter.IsTemporaryDownloadFile("Movie.2026.2160p.mkv"));
        Assert.False(MediaFileFilter.IsTemporaryDownloadFile("Concert.flac"));
        Assert.True(MediaFileFilter.IsSupportedVideoFile("Movie.2026.2160p.mkv"));
        Assert.False(MediaFileFilter.IsSupportedVideoFile("Movie.2026.mkv.!qB"));
        Assert.True(MediaFileFilter.IsDiscoveryPendingHash("nohash_discovery_1234567890"));
        Assert.False(MediaFileFilter.IsDiscoveryPendingHash("sha256s:abcdef"));
    }

    [Fact]
    public void StorageReadRouter_LocalListContents_PopulatesSizeAndLastModified_AndHidesTempFiles()
    {
        var tempDir = Path.Combine(Path.GetTempPath(), "wm_discover_test_" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(tempDir);
        try
        {
            var ptDir = Path.Combine(tempDir, "Download");
            Directory.CreateDirectory(ptDir);
            Directory.CreateDirectory(Path.Combine(ptDir, "#recycle"));
            Directory.CreateDirectory(Path.Combine(ptDir, "NewShow"));
            var mkvPath = Path.Combine(ptDir, "Movie.2026.mkv");
            File.WriteAllBytes(mkvPath, new byte[4096]);
            var expectedTime = new DateTime(2026, 12, 26, 10, 30, 0, DateTimeKind.Utc);
            File.SetLastWriteTimeUtc(mkvPath, expectedTime);
            File.WriteAllBytes(Path.Combine(ptDir, "Incomplete.mkv.!qB"), new byte[128]);
            File.WriteAllBytes(Path.Combine(ptDir, "Empty.mp4"), Array.Empty<byte>());

            var cred = new StorageCredential { Id = 1, Name = "HomeNAS", Host = "10.67.89.18", AuthData = "{}" };
            var source = new ScanSource { Id = 24, Name = "PT-Home", Path = "PT", StorageCredentialId = 1, StorageCredential = cred };
            var options = new StorageReadOptions
            {
                Mode = StorageReadMode.Auto,
                LocalMounts = new List<LocalMountMapping>
                {
                    new()
                    {
                        ScanSourceId = 24,
                        ExpectedHost = "10.67.89.18",
                        ExpectedShare = "PT",
                        MountRoot = tempDir
                    }
                }
            };
            var router = new StorageReadRouter(options, new AlwaysHealthyProbe(), NullLogger<StorageReadRouter>.Instance);
            var items = router.ListContents(source, "Download", new DummySmbService(), out var backend);

            Assert.Equal(StorageReadBackend.Local, backend);
            Assert.DoesNotContain(items, i => i.Name == "#recycle");
            Assert.DoesNotContain(items, i => i.Name == "Incomplete.mkv.!qB");

            var dirItem = Assert.Single(items, i => i.Name == "NewShow");
            Assert.Equal("Directory", dirItem.Type);
            Assert.Null(dirItem.SizeBytes);
            Assert.NotNull(dirItem.LastModifiedUtc);

            var mkvItem = Assert.Single(items, i => i.Name == "Movie.2026.mkv");
            Assert.Equal(4096L, mkvItem.SizeBytes);
            Assert.NotNull(mkvItem.LastModifiedUtc);
            Assert.True(Math.Abs((mkvItem.LastModifiedUtc!.Value - expectedTime).TotalSeconds) < 2.0);

            var emptyItem = Assert.Single(items, i => i.Name == "Empty.mp4");
            Assert.Equal(0L, emptyItem.SizeBytes);
        }
        finally
        {
            if (Directory.Exists(tempDir)) Directory.Delete(tempDir, recursive: true);
        }
    }

    [Fact]
    public async Task FilesController_Browse_ReturnsUnifiedMediaTypeSizeModifiedMediaId_AndSortsByModifiedDesc()
    {
        await using var conn = new SqliteConnection("Data Source=:memory:");
        await conn.OpenAsync();
        var dbOpts = new DbContextOptionsBuilder<AppDbContext>()
            .UseSqlite(conn)
            .Options;
        await using var db = new AppDbContext(dbOpts);
        await db.Database.EnsureCreatedAsync();

        db.Users.AddRange(
            new User { Id = 1, Username = "u1", PasswordHash = "x", Role = "User" },
            new User { Id = 2, Username = "u2", PasswordHash = "x", Role = "User" });
        var cred = new StorageCredential { Id = 1, Name = "HomeNAS", Host = "10.67.89.18", AuthData = "{}" };
        var source = new ScanSource { Id = 24, Name = "PT-Home", Path = "PT", StorageCredentialId = 1, StorageCredential = cred, UserId = 1 };
        var otherSource = new ScanSource { Id = 25, Name = "PrivateOther", Path = "Private", StorageCredentialId = 1, StorageCredential = cred, UserId = 2 };
        db.StorageCredentials.Add(cred);
        db.ScanSources.AddRange(source, otherSource);
        db.MediaFiles.Add(new MediaFile
        {
            Id = 5001,
            ScanSourceId = 24,
            FilePath = "hdsky/OldMovie.mkv",
            ParentPath = "hdsky",
            Title = "OldMovie",
            FileHash = "nohash_discovery_abc123",
            Duration = TimeSpan.FromMinutes(120),
            IsDeleted = false
        });
        await db.SaveChangesAsync();

        var fakeSmb = new StubBrowseSmbService(new List<BrowsableItem>
        {
            new() { Name = "SubDir", Type = "Directory", Path = "PT/hdsky/SubDir", LastModifiedUtc = new DateTime(2026, 12, 20, 0, 0, 0, DateTimeKind.Utc) },
            new() { Name = "OldMovie.mkv", Type = "File", Path = "PT/hdsky/OldMovie.mkv", SizeBytes = 5_000_000, LastModifiedUtc = new DateTime(2026, 12, 25, 0, 0, 0, DateTimeKind.Utc) },
            new() { Name = "BrandNew.mkv", Type = "File", Path = "PT/hdsky/BrandNew.mkv", SizeBytes = 9_000_000, LastModifiedUtc = new DateTime(2026, 12, 27, 4, 0, 0, DateTimeKind.Utc) },
            new() { Name = "Song.flac", Type = "File", Path = "PT/hdsky/Song.flac", SizeBytes = 50_000, LastModifiedUtc = new DateTime(2026, 12, 26, 0, 0, 0, DateTimeKind.Utc) },
            new() { Name = "Zero.mp4", Type = "File", Path = "PT/hdsky/Zero.mp4", SizeBytes = 0, LastModifiedUtc = new DateTime(2026, 12, 24, 0, 0, 0, DateTimeKind.Utc) },
            new() { Name = "Downloading.mkv.!qB", Type = "File", Path = "PT/hdsky/Downloading.mkv.!qB", SizeBytes = 100, LastModifiedUtc = new DateTime(2026, 12, 27, 5, 0, 0, DateTimeKind.Utc) }
        });

        var controller = new FilesController(
            db,
            fakeSmb,
            scannerService: null!,
            NullLogger<FilesController>.Instance,
            new EphemeralDataProtectionProvider());
        controller.ControllerContext = new ControllerContext
        {
            HttpContext = new DefaultHttpContext
            {
                User = new ClaimsPrincipal(new ClaimsIdentity(new[]
                {
                    new Claim(ClaimTypes.NameIdentifier, "1"),
                    new Claim(ClaimTypes.Role, "User")
                }, "TestAuth"))
            }
        };

        // Unauthorized source returns 403
        var forbidRes = await controller.Browse(sourceId: 25, path: "");
        Assert.IsType<ForbidResult>(forbidRes);

        // Traversal path returns 400
        var badRes = await controller.Browse(sourceId: 24, path: "../secret");
        Assert.IsType<BadRequestObjectResult>(badRes);

        // Authorized browse sorted by modified desc: folders first, then newest file first, temp hidden
        var okRes = Assert.IsType<OkObjectResult>(await controller.Browse(sourceId: 24, path: "hdsky", sortBy: "modified", sortDirection: "desc"));
        var json = JsonSerializer.Serialize(okRes.Value);
        using var doc = JsonDocument.Parse(json);
        var arr = doc.RootElement;
        Assert.Equal(5, arr.GetArrayLength());

        Assert.Equal("SubDir", arr[0].GetProperty("Name").GetString());
        Assert.Equal("folder", arr[0].GetProperty("MediaType").GetString());

        Assert.Equal("BrandNew.mkv", arr[1].GetProperty("Name").GetString());
        Assert.Equal("video", arr[1].GetProperty("MediaType").GetString());
        Assert.Equal(9_000_000L, arr[1].GetProperty("SizeBytes").GetInt64());
        Assert.Equal(JsonValueKind.Null, arr[1].GetProperty("MediaId").ValueKind);

        Assert.Equal("Song.flac", arr[2].GetProperty("Name").GetString());
        Assert.Equal("audio", arr[2].GetProperty("MediaType").GetString());

        Assert.Equal("OldMovie.mkv", arr[3].GetProperty("Name").GetString());
        Assert.Equal(5001, arr[3].GetProperty("MediaId").GetInt32());
        Assert.True(arr[3].GetProperty("IsPendingMetadata").GetBoolean());

        Assert.Equal("Zero.mp4", arr[4].GetProperty("Name").GetString());
        Assert.True(arr[4].GetProperty("IsZeroSize").GetBoolean());
    }

    private sealed class AlwaysHealthyProbe : IMountProbe
    {
        public MountProbeResult CheckMount(string mountRoot, string expectedHost, string expectedShare)
            => new(true, null, mountRoot);
        public void InvalidateMount(string mountRoot, string reason) { }
    }

    private sealed class DummySmbService : ISmbService
    {
        public bool Connect(ScanSource source, out ISMBClient client, out SMB2FileStore fileStore) { client = null!; fileStore = null!; return false; }
        public bool Connect(StorageCredential? credential, string shareName, out ISMBClient client, out SMB2FileStore fileStore) { client = null!; fileStore = null!; return false; }
        public void Disconnect(ISMBClient client) { }
        public IEnumerable<string> ListFiles(ScanSource source, string relativePath) => Array.Empty<string>();
        public List<BrowsableItem> ListContents(StorageCredential credential, string path) => new();
        public Stream? OpenFile(ScanSource source, string filePath) => null;
        public Stream? OpenWriteFile(ScanSource source, string filePath) => null;
        public bool CreateDirectory(ScanSource source, string dirPath) => false;
        public bool Delete(ScanSource source, string path, bool isDirectory) => false;
        public bool TestCredentials(StorageCredential credential) => true;
    }

    private sealed class StubBrowseSmbService : ISmbService
    {
        private readonly List<BrowsableItem> _items;
        public StubBrowseSmbService(List<BrowsableItem> items) => _items = items;
        public bool Connect(ScanSource source, out ISMBClient client, out SMB2FileStore fileStore) { client = null!; fileStore = null!; return false; }
        public bool Connect(StorageCredential? credential, string shareName, out ISMBClient client, out SMB2FileStore fileStore) { client = null!; fileStore = null!; return false; }
        public void Disconnect(ISMBClient client) { }
        public IEnumerable<string> ListFiles(ScanSource source, string relativePath) => Array.Empty<string>();
        public List<BrowsableItem> ListContents(StorageCredential credential, string path) => _items;
        public Stream? OpenFile(ScanSource source, string filePath) => null;
        public Stream? OpenWriteFile(ScanSource source, string filePath) => null;
        public bool CreateDirectory(ScanSource source, string dirPath) => false;
        public bool Delete(ScanSource source, string path, bool isDirectory) => false;
        public bool TestCredentials(StorageCredential credential) => true;
    }
}
