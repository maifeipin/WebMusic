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
using WebMusic.Backend.Services.StorageRead;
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
        smb.DirectoryEntries["PT/hdsky"] = new List<BrowsableItem>
        {
            new() { Name = "MovieA.mkv", Type = "File", Path = "PT/hdsky/MovieA.mkv", SizeBytes = 2_000_000, LastModifiedUtc = DateTime.UtcNow },
            new() { Name = "MovieB.mkv", Type = "File", Path = "PT/hdsky/MovieB.mkv", SizeBytes = 3_000_000, LastModifiedUtc = DateTime.UtcNow }
        };
        var scanner = new ScannerService(db, smb, NullLogger<ScannerService>.Instance, scopeFactory: null!, new ScanStateService());

        var r1 = await scanner.EnsureDiscoveredFileRegisteredAsync(source, "hdsky/MovieA.mkv", null, callerUserId: 2, callerIsAdmin: false);
        var r2 = await scanner.EnsureDiscoveredFileRegisteredAsync(source, "hdsky/MovieB.mkv", null, callerUserId: 2, callerIsAdmin: false);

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
    public async Task PreparePlay_VerifiesRealFile_ProtectsSoftDeleted_RejectsSpoofedSize_AndEnforcesAuth()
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
        smb.DirectoryEntries["PT/hdsky"] = new List<BrowsableItem>
        {
            new() { Name = "Ep01.mkv", Type = "File", Path = "PT/hdsky/Ep01.mkv", SizeBytes = 10_000, LastModifiedUtc = DateTime.UtcNow },
            new() { Name = "Empty.mkv", Type = "File", Path = "PT/hdsky/Empty.mkv", SizeBytes = 0, LastModifiedUtc = DateTime.UtcNow }
        };
        var scanner = new ScannerService(db, smb, NullLogger<ScannerService>.Instance, scopeFactory: null!, new ScanStateService());
        var controller = new FilesController(db, smb, scanner, NullLogger<FilesController>.Instance, new EphemeralDataProtectionProvider());

        // Bob cannot prepare-play Alice's private source
        controller.ControllerContext = new ControllerContext { HttpContext = new DefaultHttpContext { User = MakeUser(3) } };
        Assert.IsType<ForbidResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/Ep01.mkv", 1024), CancellationToken.None));

        // Alice calling prepare-play
        controller.ControllerContext = new ControllerContext { HttpContext = new DefaultHttpContext { User = MakeUser(2) } };

        // P0: Missing file on storage rejected with 404 even if client supplies fake positive sizeBytes
        Assert.IsType<NotFoundObjectResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/DoesNotExist.mkv", 999_999), CancellationToken.None));

        // 0-byte and temp download files rejected with 409 Conflict (even with spoofed positive sizeBytes)
        Assert.IsType<ConflictObjectResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/Empty.mkv", 999_999), CancellationToken.None));
        Assert.IsType<ConflictObjectResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/Down.mkv.!qB", 5000), CancellationToken.None));

        // First call registers with REAL storage size (10_000), ignoring spoofed client size (888_888)
        var firstOk = Assert.IsType<OkObjectResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/Ep01.mkv", 888_888), CancellationToken.None));
        var secondOk = Assert.IsType<OkObjectResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/Ep01.mkv", 777_777), CancellationToken.None));

        using var doc1 = JsonDocument.Parse(JsonSerializer.Serialize(firstOk.Value));
        using var doc2 = JsonDocument.Parse(JsonSerializer.Serialize(secondOk.Value));
        var id1 = doc1.RootElement.GetProperty("media").GetProperty("Id").GetInt32();
        var id2 = doc2.RootElement.GetProperty("media").GetProperty("Id").GetInt32();
        Assert.Equal(id1, id2);
        Assert.Equal(10_000L, doc1.RootElement.GetProperty("media").GetProperty("SizeBytes").GetInt64());
        Assert.True(doc1.RootElement.GetProperty("wasNewlyRegistered").GetBoolean());
        Assert.False(doc2.RootElement.GetProperty("wasNewlyRegistered").GetBoolean());
        Assert.False(doc2.RootElement.GetProperty("media").GetProperty("SizeBytes").GetInt64() == 777_777L);

        // P0: Explicitly soft-deleted records MUST be protected from silent auto-revival (409 Conflict)
        var entity = await db.MediaFiles.FindAsync(id1);
        entity!.IsDeleted = true;
        entity.DeletedAt = DateTime.UtcNow;
        entity.FileHash = "old_completed_hash";
        await db.SaveChangesAsync();

        var softDeletedRes = Assert.IsType<ConflictObjectResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/Ep01.mkv", 12_000), CancellationToken.None));
        Assert.Contains("soft_deleted_protected", JsonSerializer.Serialize(softDeletedRes.Value));

        var stillDeleted = await db.MediaFiles.AsNoTracking().FirstAsync(m => m.Id == id1);
        Assert.True(stillDeleted.IsDeleted);
        Assert.Equal("old_completed_hash", stillDeleted.FileHash);

        // Whereas a non-deleted Missing record IS safely revived in-place
        entity.IsDeleted = false;
        entity.DeletedAt = null;
        entity.FileStatus = "Missing";
        await db.SaveChangesAsync();

        var reviveOk = Assert.IsType<OkObjectResult>(await controller.PreparePlay(new FilesController.PreparePlayRequest(24, "hdsky/Ep01.mkv", null), CancellationToken.None));
        using var doc3 = JsonDocument.Parse(JsonSerializer.Serialize(reviveOk.Value));
        Assert.Equal(id1, doc3.RootElement.GetProperty("media").GetProperty("Id").GetInt32());
        Assert.True(doc3.RootElement.GetProperty("isPendingMetadata").GetBoolean());
        var revived = await db.MediaFiles.AsNoTracking().FirstAsync(m => m.Id == id1);
        Assert.Equal("Online", revived.FileStatus);
        Assert.Equal(10_000L, revived.SizeBytes);
        Assert.StartsWith("nohash_discovery_", revived.FileHash);
    }

    [Fact]
    public void ActivePlaybackTracker_HoldsActiveUntilAllConnectionLeasesDispose_EvenAfterLongDuration()
    {
        var now = DateTime.UtcNow;
        var tracker = new ActivePlaybackTracker(() => now);

        var lease1 = tracker.TrackStream(42);
        var lease2 = tracker.TrackStream(42);
        Assert.Equal(2, tracker.GetActiveConnectionCount(42));
        Assert.True(tracker.IsActivelyStreaming(42));

        // 2 hours pass on a long movie over the same open HTTP connection -> MUST still report active!
        now = now.AddHours(2);
        Assert.True(tracker.IsActivelyStreaming(42));

        // One connection closes; the other is still active -> MUST still report active!
        lease1.Dispose();
        Assert.Equal(1, tracker.GetActiveConnectionCount(42));
        Assert.True(tracker.IsActivelyStreaming(42));

        // Disposing the same lease twice must not decrement below 1
        lease1.Dispose();
        Assert.Equal(1, tracker.GetActiveConnectionCount(42));

        // Final connection closes -> stays active during quiet window, then releases cleanly
        lease2.Dispose();
        Assert.Equal(0, tracker.GetActiveConnectionCount(42));
        Assert.True(tracker.IsActivelyStreaming(42, TimeSpan.FromSeconds(30)));

        now = now.AddMinutes(2);
        Assert.False(tracker.IsActivelyStreaming(42, TimeSpan.FromSeconds(30)));
    }

    [Fact]
    public async Task SyncDirectory_PaginatesFullDirectoryBeyond500_WithoutPermanentTruncation()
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
        var list = new List<BrowsableItem>();
        for (int i = 1; i <= 520; i++)
        {
            list.Add(new BrowsableItem
            {
                Name = $"Track_{i:D3}.flac",
                Type = "File",
                Path = $"PT/bigalbum/Track_{i:D3}.flac",
                SizeBytes = 10_000 + i,
                LastModifiedUtc = DateTime.UtcNow.AddMinutes(-10)
            });
        }
        smb.DirectoryEntries["PT/bigalbum"] = list;

        var scanner = new ScannerService(db, smb, NullLogger<ScannerService>.Instance, scopeFactory: null!, new ScanStateService());
        var controller = new FilesController(db, smb, scanner, NullLogger<FilesController>.Instance, new EphemeralDataProtectionProvider())
        {
            ControllerContext = new ControllerContext { HttpContext = new DefaultHttpContext { User = MakeUser(1, "Admin") } }
        };

        int offset = 0;
        int totalRegistered = 0;
        int batches = 0;
        bool hasMore;
        do
        {
            batches++;
            var res = Assert.IsType<OkObjectResult>(await controller.SyncDirectory(
                new FilesController.SyncDirectoryRequest(24, "bigalbum", Offset: offset, BatchSize: 200),
                CancellationToken.None));
            using var doc = JsonDocument.Parse(JsonSerializer.Serialize(res.Value));
            Assert.Equal(520, doc.RootElement.GetProperty("totalMediaCount").GetInt32());
            totalRegistered += doc.RootElement.GetProperty("registeredCount").GetInt32();
            hasMore = doc.RootElement.GetProperty("hasMore").GetBoolean();
            offset = doc.RootElement.GetProperty("nextOffset").GetInt32();
        } while (hasMore);

        Assert.Equal(3, batches);
        Assert.Equal(520, totalRegistered);
        Assert.Equal(520, await db.MediaFiles.CountAsync(m => m.ScanSourceId == 24 && !m.IsDeleted));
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

    [Fact]
    public async Task PreparePlay_SyncDirectory_AndBackfill_WorkForSubdirScanSource_WithStorageReadRouterLocalAndSmb()
    {
        var tempRoot = Path.Combine(Path.GetTempPath(), "wm_subdir_prep_" + Guid.NewGuid().ToString("N"));
        try
        {
            var mediaDir = Path.Combine(tempRoot, "media");
            var inboxDir = Path.Combine(mediaDir, "inbox");
            var nestedMediaDir = Path.Combine(mediaDir, "media");
            Directory.CreateDirectory(inboxDir);
            Directory.CreateDirectory(nestedMediaDir);

            var inboxFileName = "超經典好聽的佛歌《大悲咒》[SYUYu-2TOwM].mp4";
            var inboxPayload = new byte[8192];
            new Random(7).NextBytes(inboxPayload);
            var inboxFull = Path.Combine(inboxDir, inboxFileName);
            await File.WriteAllBytesAsync(inboxFull, inboxPayload);
            File.SetLastWriteTimeUtc(inboxFull, DateTime.UtcNow); // fresh mtime to test backfill stability check

            var rootFull = Path.Combine(mediaDir, "root_clip.mp4");
            await File.WriteAllBytesAsync(rootFull, new byte[4096]);

            var nestedFull = Path.Combine(nestedMediaDir, "nested_same_name.mp4");
            await File.WriteAllBytesAsync(nestedFull, new byte[6144]);

            var (conn, db) = await CreateSqliteDbAsync();
            await using var _ = conn;
            await using var __ = db;

            var cred = new StorageCredential { Id = 1, Name = "HomeNAS", Host = "10.67.89.18", AuthData = "{}" };
            var source = new ScanSource
            {
                Id = 22,
                Name = "DSM918-Media",
                Path = "DataSync/media",
                StorageCredentialId = 1,
                StorageCredential = cred,
                UserId = 1
            };
            db.StorageCredentials.Add(cred);
            db.ScanSources.Add(source);
            await db.SaveChangesAsync();

            var localOptions = new StorageReadOptions
            {
                Mode = StorageReadMode.Auto,
                LocalMounts = new List<LocalMountMapping>
                {
                    new()
                    {
                        ScanSourceId = 22,
                        ExpectedHost = "10.67.89.18",
                        ExpectedShare = "DataSync",
                        MountRoot = tempRoot,
                        SourceBaseDir = "media"
                    }
                }
            };
            var localRouter = new StorageReadRouter(localOptions, new AlwaysHealthyProbe(), NullLogger<StorageReadRouter>.Instance);
            var smb = new MemorySmbService();
            var scanner = new ScannerService(db, smb, NullLogger<ScannerService>.Instance, scopeFactory: null!, new ScanStateService(), readRouter: localRouter);
            var controller = new FilesController(db, smb, scanner, NullLogger<FilesController>.Instance, new EphemeralDataProtectionProvider(), readRouter: localRouter)
            {
                ControllerContext = new ControllerContext { HttpContext = new DefaultHttpContext { User = MakeUser(1, "Admin") } }
            };

            // 1) File inside inbox/ under DataSync/media MUST succeed (no duplicate DataSync/media/media/inbox!)
            var inboxRes = Assert.IsType<OkObjectResult>(await controller.PreparePlay(
                new FilesController.PreparePlayRequest(22, $"inbox/{inboxFileName}", null),
                CancellationToken.None));
            using var inboxDoc = JsonDocument.Parse(JsonSerializer.Serialize(inboxRes.Value));
            var inboxMediaId = inboxDoc.RootElement.GetProperty("media").GetProperty("Id").GetInt32();
            Assert.Equal($"media/inbox/{inboxFileName}", inboxDoc.RootElement.GetProperty("media").GetProperty("FilePath").GetString());
            Assert.Equal("media/inbox", inboxDoc.RootElement.GetProperty("media").GetProperty("ParentPath").GetString());
            Assert.Equal((long)inboxPayload.Length, inboxDoc.RootElement.GetProperty("media").GetProperty("SizeBytes").GetInt64());

            // Streaming OpenFile via StorageReadRouter MUST open the newly registered media cleanly on local mount
            var savedInbox = await db.MediaFiles.Include(m => m.StorageEndpoint).FirstAsync(m => m.Id == inboxMediaId);
            var openRes = localRouter.OpenFile(source, savedInbox, smb);
            Assert.NotNull(openRes);
            Assert.Equal(StorageReadBackend.Local, openRes!.Backend);
            using (openRes.Stream)
            {
                Assert.Equal(inboxPayload.Length, openRes.Stream.Length);
            }

            // 2) File directly at source root (DataSync/media/root_clip.mp4) MUST succeed
            var rootRes = Assert.IsType<OkObjectResult>(await controller.PreparePlay(
                new FilesController.PreparePlayRequest(22, "root_clip.mp4", null),
                CancellationToken.None));
            using var rootDoc = JsonDocument.Parse(JsonSerializer.Serialize(rootRes.Value));
            Assert.Equal("media/root_clip.mp4", rootDoc.RootElement.GetProperty("media").GetProperty("FilePath").GetString());
            Assert.Equal(4096L, rootDoc.RootElement.GetProperty("media").GetProperty("SizeBytes").GetInt64());

            // 3) Legitimate subfolder sharing baseDir name (DataSync/media/media/nested_same_name.mp4) MUST NOT be over-stripped!
            var nestedRes = Assert.IsType<OkObjectResult>(await controller.PreparePlay(
                new FilesController.PreparePlayRequest(22, "media/nested_same_name.mp4", null),
                CancellationToken.None));
            using var nestedDoc = JsonDocument.Parse(JsonSerializer.Serialize(nestedRes.Value));
            Assert.Equal("media/media/nested_same_name.mp4", nestedDoc.RootElement.GetProperty("media").GetProperty("FilePath").GetString());
            Assert.Equal(6144L, nestedDoc.RootElement.GetProperty("media").GetProperty("SizeBytes").GetInt64());

            // 4) CompletePendingDiscoveryBackfillAsync (calls TryLookupLiveDirectoryEntry with share-relative FilePath only)
            //    MUST find the live file and honor quiet window -> DeferredUnstableFile (instead of missing it!)
            var outcomeFresh = await scanner.CompletePendingDiscoveryBackfillAsync(inboxMediaId, downloadQuietWindow: TimeSpan.FromMinutes(5));
            Assert.Equal(DiscoveryBackfillOutcome.DeferredUnstableFile, outcomeFresh);

            // 5) SyncDirectory on DataSync/media + "inbox" MUST register/recognize without 404/skipping
            var syncRes = Assert.IsType<OkObjectResult>(await controller.SyncDirectory(
                new FilesController.SyncDirectoryRequest(22, "inbox"),
                CancellationToken.None));
            using var syncDoc = JsonDocument.Parse(JsonSerializer.Serialize(syncRes.Value));
            Assert.Equal(1, syncDoc.RootElement.GetProperty("alreadyIndexedCount").GetInt32());
            Assert.Equal(0, syncDoc.RootElement.GetProperty("skippedCount").GetInt32());

            // 6) SMB-only mode via StorageReadRouter MUST query exact "DataSync/media/inbox" (NEVER "DataSync/media/media/inbox")
            var smbOnlyRouter = new StorageReadRouter(new StorageReadOptions { Mode = StorageReadMode.Smb }, new AlwaysHealthyProbe(), NullLogger<StorageReadRouter>.Instance);
            smb.DirectoryEntries["DataSync/media/inbox"] = new List<BrowsableItem>
            {
                new() { Name = "smb_only.mp4", Type = "File", Path = "DataSync/media/inbox/smb_only.mp4", SizeBytes = 12_345, LastModifiedUtc = DateTime.UtcNow.AddMinutes(-10) }
            };
            var smbScanner = new ScannerService(db, smb, NullLogger<ScannerService>.Instance, scopeFactory: null!, new ScanStateService(), readRouter: smbOnlyRouter);
            var smbController = new FilesController(db, smb, smbScanner, NullLogger<FilesController>.Instance, new EphemeralDataProtectionProvider(), readRouter: smbOnlyRouter)
            {
                ControllerContext = new ControllerContext { HttpContext = new DefaultHttpContext { User = MakeUser(1, "Admin") } }
            };
            var smbOk = Assert.IsType<OkObjectResult>(await smbController.PreparePlay(
                new FilesController.PreparePlayRequest(22, "inbox/smb_only.mp4", null),
                CancellationToken.None));
            using var smbDoc = JsonDocument.Parse(JsonSerializer.Serialize(smbOk.Value));
            Assert.Equal("media/inbox/smb_only.mp4", smbDoc.RootElement.GetProperty("media").GetProperty("FilePath").GetString());
            Assert.Equal(12_345L, smbDoc.RootElement.GetProperty("media").GetProperty("SizeBytes").GetInt64());
        }
        finally
        {
            if (Directory.Exists(tempRoot)) Directory.Delete(tempRoot, recursive: true);
        }
    }

    private sealed class AlwaysHealthyProbe : IMountProbe
    {
        public MountProbeResult CheckMount(string mountRoot, string expectedHost, string expectedShare)
            => new(true, null, mountRoot);
        public void InvalidateMount(string mountRoot, string reason) { }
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
