using System.Security.Claims;
using System.Text.Json;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;
using SMBLibrary.Client;
using WebMusic.Backend.Controllers;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

public class DiscoveryRegistrationAndBackfillTests
{
    private static async Task<(SqliteConnection Conn, AppDbContext Db)> CreateSqliteDbAsync()
    {
        var conn = new SqliteConnection("Data Source=:memory:");
        await conn.OpenAsync();
        var opts = new DbContextOptionsBuilder<AppDbContext>().UseSqlite(conn).Options;
        var db = new AppDbContext(opts);
        await db.Database.EnsureCreatedAsync();

        db.Users.AddRange(
            new User { Id = 1, Username = "admin", PasswordHash = "x", Role = "Admin", IsAdmin = true },
            new User { Id = 2, Username = "alice", PasswordHash = "x", Role = "User" },
            new User { Id = 3, Username = "bob", PasswordHash = "x", Role = "User" });
        await db.SaveChangesAsync();
        return (conn, db);
    }

    private static ClaimsPrincipal MakeUser(int id, string role = "User") =>
        new(new ClaimsIdentity(new[]
        {
            new Claim(ClaimTypes.NameIdentifier, id.ToString()),
            new Claim(ClaimTypes.Role, role)
        }, "TestAuth"));

    [Fact]
    public async Task FastRegisteredDiscoveryFiles_UseUniquePendingHash_AndAreExcludedFromDuplicateCleaner()
    {
        var (conn, db) = await CreateSqliteDbAsync();
        await using var _ = conn;
        await using var __ = db;

        var cred = new StorageCredential { Id = 1, Name = "HomeNAS", Host = "10.67.89.18", AuthData = "{}" };
        var source = new ScanSource { Id = 24, Name = "PT-Home", Path = "PT", StorageCredentialId = 1, StorageCredential = cred, UserId = 2 };
        db.StorageCredentials.Add(cred);
        db.ScanSources.Add(source);
        await db.SaveChangesAsync();

        var smb = new MemorySmbService();
        var scanner = new ScannerService(db, smb, NullLogger<ScannerService>.Instance, scopeFactory: null!, new ScanStateService());

        var r1 = await scanner.EnsureDiscoveredFileRegisteredAsync(source, "hdsky/MovieA.mkv", 2_000_000, callerUserId: 2, callerIsAdmin: false);
        var r2 = await scanner.EnsureDiscoveredFileRegisteredAsync(source, "hdsky/MovieB.mkv", 3_000_000, callerUserId: 2, callerIsAdmin: false);

        Assert.NotNull(r1.Media);
        Assert.NotNull(r2.Media);
        Assert.True(r1.WasNewlyRegistered);
        Assert.True(r2.WasNewlyRegistered);
        Assert.StartsWith("nohash_discovery_", r1.Media!.FileHash);
        Assert.StartsWith("nohash_discovery_", r2.Media!.FileHash);
        Assert.NotEqual(r1.Media.FileHash, r2.Media.FileHash);
        Assert.Null(r1.Media.ContentHash);
        Assert.Null(r2.Media.ContentHash);

        // Even if two pending stubs share identical title/artist/album/duration (0s), MediaDuplicateCleaner MUST exclude them!
        r2.Media.Title = r1.Media.Title;
        await db.SaveChangesAsync();

        var hashReport = await MediaDuplicateCleaner.RunDryRunAsync(db, "byte-hash");
        var metaReport = await MediaDuplicateCleaner.RunDryRunAsync(db, "exact-metadata");
        Assert.Empty(hashReport.Groups);
        Assert.Empty(metaReport.Groups);
    }

    [Fact]
    public async Task PreparePlay_IsIdempotent_RevivesSoftDeleted_RejectsZeroByteAndTemp_AndEnforcesAuth()
    {
        var (conn, db) = await CreateSqliteDbAsync();
        await using var _ = conn;
        await using var __ = db;

        var cred = new StorageCredential { Id = 1, Name = "HomeNAS", Host = "10.67.89.18", AuthData = "{}" };
        var sourceAlice = new ScanSource { Id = 24, Name = "PT-Alice", Path = "PT", StorageCredentialId = 1, StorageCredential = cred, UserId = 2 };
        db.StorageCredentials.Add(cred);
        db.ScanSources.Add(sourceAlice);
        await db.SaveChangesAsync();

        var smb = new MemorySmbService();
        var scanner = new ScannerService(db, smb, NullLogger<ScannerService>.Instance, scopeFactory: null!, new ScanStateService());
        var controller = new FilesController(db, smb, scanner, NullLogger<FilesController>.Instance, new EphemeralDataProtectionProvider());

        // Bob cannot prepare-play Alice's private source
        controller.ControllerContext = new ControllerContext { HttpContext = new DefaultHttpContext { User = MakeUser(3) } };
        Assert.IsType<ForbidResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/Ep01.mkv", 1024), CancellationToken.None));

        // Alice calling prepare-play
        controller.ControllerContext = new ControllerContext { HttpContext = new DefaultHttpContext { User = MakeUser(2) } };

        // 0-byte and temp download files rejected with 409 Conflict
        Assert.IsType<ConflictObjectResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/Empty.mkv", 0), CancellationToken.None));
        Assert.IsType<ConflictObjectResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/Down.mkv.!qB", 5000), CancellationToken.None));

        // First call registers; second call is strictly idempotent and returns exact same MediaFile.Id
        var firstOk = Assert.IsType<OkObjectResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/Ep01.mkv", 10_000), CancellationToken.None));
        var secondOk = Assert.IsType<OkObjectResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/Ep01.mkv", 10_000), CancellationToken.None));

        using var doc1 = JsonDocument.Parse(JsonSerializer.Serialize(firstOk.Value));
        using var doc2 = JsonDocument.Parse(JsonSerializer.Serialize(secondOk.Value));
        var id1 = doc1.RootElement.GetProperty("media").GetProperty("Id").GetInt32();
        var id2 = doc2.RootElement.GetProperty("media").GetProperty("Id").GetInt32();
        Assert.Equal(id1, id2);
        Assert.True(doc1.RootElement.GetProperty("wasNewlyRegistered").GetBoolean());
        Assert.False(doc2.RootElement.GetProperty("wasNewlyRegistered").GetBoolean());

        // Soft-delete the file, then prepare-play again -> revives same Id in-place with fresh pending hash
        var entity = await db.MediaFiles.FindAsync(id1);
        entity!.IsDeleted = true;
        entity.DeletedAt = DateTime.UtcNow;
        entity.FileHash = "old_completed_hash";
        await db.SaveChangesAsync();

        var reviveOk = Assert.IsType<OkObjectResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/Ep01.mkv", 12_000), CancellationToken.None));
        using var doc3 = JsonDocument.Parse(JsonSerializer.Serialize(reviveOk.Value));
        Assert.Equal(id1, doc3.RootElement.GetProperty("media").GetProperty("Id").GetInt32());
        Assert.True(doc3.RootElement.GetProperty("isPendingMetadata").GetBoolean());

        var revived = await db.MediaFiles.AsNoTracking().FirstAsync(m => m.Id == id1);
        Assert.False(revived.IsDeleted);
        Assert.Equal("Online", revived.FileStatus);
        Assert.Equal(12_000L, revived.SizeBytes);
        Assert.StartsWith("nohash_discovery_", revived.FileHash);
    }

    [Fact]
    public async Task ActiveStreamingDefersBackfill_UnstableMtimeDefersBackfill_AndFullScanCompletesPendingInPlace()
    {
        var (conn, db) = await CreateSqliteDbAsync();
        await using var _ = conn;
        await using var __ = db;

        var cred = new StorageCredential { Id = 1, Name = "HomeNAS", Host = "10.67.89.18", AuthData = "{}" };
        var source = new ScanSource { Id = 24, Name = "PT-Home", Path = "PT", StorageCredentialId = 1, StorageCredential = cred, UserId = 1 };
        db.StorageCredentials.Add(cred);
        db.ScanSources.Add(source);
        await db.SaveChangesAsync();

        var smb = new MemorySmbService();
        var payload = new byte[4096];
        new Random(42).NextBytes(payload);
        smb.Files["hdsky/NewShow.S01E01.mkv"] = payload;
        smb.DirectoryEntries["PT/hdsky"] = new List<BrowsableItem>
        {
            // Initially modified 1 second ago -> looks like still downloading!
            new() { Name = "NewShow.S01E01.mkv", Type = "File", Path = "PT/hdsky/NewShow.S01E01.mkv", SizeBytes = payload.Length, LastModifiedUtc = DateTime.UtcNow }
        };

        var scanner = new ScannerService(db, smb, NullLogger<ScannerService>.Instance, scopeFactory: null!, new ScanStateService());
        var reg = await scanner.EnsureDiscoveredFileRegisteredAsync(source, "hdsky/NewShow.S01E01.mkv", payload.Length, callerUserId: 1, callerIsAdmin: true);
        var mediaId = reg.Media!.Id;

        // Build DI scope provider for DiscoveryBackfillHostedService
        var services = new ServiceCollection();
        services.AddScoped(_ => new AppDbContext(new DbContextOptionsBuilder<AppDbContext>().UseSqlite(conn).Options));
        services.AddScoped<ISmbService>(_ => smb);
        services.AddScoped(sp => new ScannerService(
            sp.GetRequiredService<AppDbContext>(),
            smb,
            NullLogger<ScannerService>.Instance,
            sp.GetRequiredService<IServiceScopeFactory>(),
            new ScanStateService()));
        await using var sp = services.BuildServiceProvider();

        var now = DateTime.UtcNow;
        var tracker = new ActivePlaybackTracker(() => now);
        var hosted = new DiscoveryBackfillHostedService(
            sp.GetRequiredService<IServiceScopeFactory>(),
            tracker,
            NullLogger<DiscoveryBackfillHostedService>.Instance,
            () => now);

        // 1) Restart recovery picks up persisted nohash_discovery_* record from DB
        var recovered = await hosted.RecoverPendingFromDatabaseAsync(CancellationToken.None);
        Assert.Equal(1, recovered);

        // 2) Active playback deferral: while streaming, backfill MUST defer
        tracker.MarkStreaming(mediaId);
        var deferredStream = await hosted.ProcessItemWithGuardsAsync(mediaId, state: null, CancellationToken.None);
        Assert.Equal(DiscoveryBackfillOutcome.DeferredStreaming, deferredStream);

        // 3) Advance past active playback quiet window -> file still modified 1s ago -> deferred as unstable download
        now = now.AddMinutes(3);
        var deferredUnstable = await hosted.ProcessItemWithGuardsAsync(mediaId, state: null, CancellationToken.None);
        Assert.Equal(DiscoveryBackfillOutcome.DeferredUnstableFile, deferredUnstable);

        // 4) Once file mtime settles (e.g. 5 min ago), full scan does NOT skip pending discovery row — completes in-place!
        smb.DirectoryEntries["PT/hdsky"][0].LastModifiedUtc = DateTime.UtcNow.AddMinutes(-5);
        smb.ListedFiles = new List<string> { "hdsky/NewShow.S01E01.mkv" };
        var scanProcessed = await scanner.ScanSourceAsync(24);
        Assert.Equal(1, scanProcessed);

        var completed = await db.MediaFiles.AsNoTracking().FirstAsync(m => m.Id == mediaId);
        Assert.NotNull(completed.ContentHash);
        Assert.StartsWith("sha256:", completed.ContentHash);
        Assert.False(MediaFileFilter.IsDiscoveryPendingHash(completed.FileHash));
        Assert.Equal(payload.Length, completed.SizeBytes);
    }

    private sealed class MemorySmbService : ISmbService
    {
        public Dictionary<string, byte[]> Files { get; } = new(StringComparer.OrdinalIgnoreCase);
        public Dictionary<string, List<BrowsableItem>> DirectoryEntries { get; } = new(StringComparer.OrdinalIgnoreCase);
        public List<string> ListedFiles { get; set; } = new();

        public bool Connect(ScanSource source, out ISMBClient client, out SMB2FileStore fileStore) { client = null!; fileStore = null!; return false; }
        public bool Connect(StorageCredential? credential, string shareName, out ISMBClient client, out SMB2FileStore fileStore) { client = null!; fileStore = null!; return false; }
        public void Disconnect(ISMBClient client) { }
        public IEnumerable<string> ListFiles(ScanSource source, string relativePath) => ListedFiles;
        public List<BrowsableItem> ListContents(StorageCredential credential, string path)
        {
            var norm = path.Replace('\\', '/').Trim('/');
            return DirectoryEntries.TryGetValue(norm, out var list) ? list : new List<BrowsableItem>();
        }
        public Stream? OpenFile(ScanSource source, string filePath)
        {
            var norm = filePath.Replace('\\', '/').Trim('/');
            return Files.TryGetValue(norm, out var bytes) ? new MemoryStream(bytes, writable: false) : null;
        }
        public Stream? OpenWriteFile(ScanSource source, string filePath) => null;
        public bool CreateDirectory(ScanSource source, string dirPath) => false;
        public bool Delete(ScanSource source, string path, bool isDirectory) => false;
        public bool TestCredentials(StorageCredential credential) => true;
    }
}
