using System.Buffers.Binary;
using System.Security.Claims;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Logging.Abstractions;
using Moq;
using SMBLibrary;
using SMBLibrary.Client;
using WebMusic.Backend.Controllers;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using WebMusic.Backend.Services.StorageRead;
using Xunit;

namespace WebMusic.Backend.Tests;

public class StorageReadRouterTests
{
    private const string Source22Host = "192.168.2.18";
    private const string Source22Share = "DataSync";
    private const string Source22BaseDir = "media";

    // ---------------- Path mapping & security ----------------

    [Fact]
    public void ResolveLocalPath_DeduplicatesMediaPrefix_ForLegacySource22FilePath()
    {
        using var temp = new TempDir();
        var source = CreateSource22();
        var mapping = CreateSource22Mapping(temp.Path);

        var withPrefix = new MediaFile
        {
            Id = 101,
            ScanSourceId = 22,
            FilePath = "media/Artist/Song.flac"
        };
        var withoutPrefix = new MediaFile
        {
            Id = 102,
            ScanSourceId = 22,
            FilePath = "Artist/Song.flac"
        };

        var res1 = StoragePathMapper.ResolveLocalPath(source, withPrefix, mapping, temp.Path);
        var res2 = StoragePathMapper.ResolveLocalPath(source, withoutPrefix, mapping, temp.Path);

        Assert.True(res1.Success, res1.FailureReason);
        Assert.True(res2.Success, res2.FailureReason);
        var expected = Path.GetFullPath(Path.Combine(temp.Path, "media", "Artist", "Song.flac"));
        Assert.Equal(expected, res1.LocalFullPath);
        Assert.Equal(expected, res2.LocalFullPath);
        Assert.False(res1.Identity!.UsedEndpointPath);
        Assert.DoesNotContain(
            $"media{Path.DirectorySeparatorChar}media",
            res1.LocalFullPath!,
            StringComparison.OrdinalIgnoreCase);
    }

    [Fact]
    public void ResolveLocalPath_UsesEndpointBasePathAndRelativePath_WhenPresent()
    {
        using var temp = new TempDir();
        var source = CreateSource22();
        var mapping = CreateSource22Mapping(temp.Path, storageEndpointId: 7);

        var endpoint = new StorageEndpoint
        {
            Id = 7,
            Name = "DSM918-DataSync",
            Host = Source22Host,
            ShareName = Source22Share,
            BasePath = Source22BaseDir
        };

        var media = new MediaFile
        {
            Id = 201,
            ScanSourceId = 22,
            StorageEndpointId = 7,
            StorageEndpoint = endpoint,
            RelativePath = "Album/Track.wav",
            FilePath = "legacy/ignored.wav"
        };

        var res = StoragePathMapper.ResolveLocalPath(source, media, mapping, temp.Path);
        Assert.True(res.Success, res.FailureReason);
        Assert.True(res.Identity!.UsedEndpointPath);
        Assert.Equal(
            Path.GetFullPath(Path.Combine(temp.Path, "media", "Album", "Track.wav")),
            res.LocalFullPath);

        // Production DB shape: StorageEndpoint.BasePath includes ShareName ("DataSync/media")
        // AND MediaFile.RelativePath already starts with "media/". Must resolve cleanly without duplication!
        var prodEndpoint = new StorageEndpoint
        {
            Id = 21,
            Name = "DSM918-Media",
            Host = Source22Host,
            ShareName = Source22Share,
            BasePath = "DataSync/media"
        };
        var prodMedia = new MediaFile
        {
            Id = 202,
            ScanSourceId = 22,
            StorageEndpointId = 21,
            StorageEndpoint = prodEndpoint,
            RelativePath = "media/music/song.flac",
            FilePath = "media/music/song.flac"
        };
        var prodMapping = CreateSource22Mapping(temp.Path);
        var prodLocal = StoragePathMapper.ResolveLocalPath(source, prodMedia, prodMapping, temp.Path);
        Assert.True(prodLocal.Success, prodLocal.FailureReason);
        Assert.Equal(
            Path.GetFullPath(Path.Combine(temp.Path, "media", "music", "song.flac")),
            prodLocal.LocalFullPath);

        Assert.True(StoragePathMapper.TryResolveSmbPath(source, prodMedia, out var prodSmbPath, out var usedEp, out var smbErr), smbErr);
        Assert.True(usedEp);
        Assert.Equal(@"media\music\song.flac", prodSmbPath);
    }

    [Fact]
    public void ResolveLocalPath_RejectsHostOrShareMismatch()
    {
        using var temp = new TempDir();
        var source = CreateSource22();
        var wrongMapping = new LocalMountMapping
        {
            ScanSourceId = 22,
            ExpectedHost = "192.168.2.99",
            ExpectedShare = Source22Share,
            MountRoot = temp.Path
        };
        var media = new MediaFile { Id = 1, ScanSourceId = 22, FilePath = "media/a.flac" };

        var res = StoragePathMapper.ResolveLocalPath(source, media, wrongMapping, temp.Path);

        Assert.False(res.Success);
        Assert.Contains("mismatch", res.FailureReason, StringComparison.OrdinalIgnoreCase);
    }

    [Fact]
    public void ResolveLocalPath_RejectsTraversalAndSymlinkEscape()
    {
        using var mountRoot = new TempDir();
        using var outsideDir = new TempDir();
        var outsideFile = Path.Combine(outsideDir.Path, "secret.flac");
        File.WriteAllBytes(outsideFile, BuildValidFlacBytes());

        var source = CreateSource22();
        var mapping = CreateSource22Mapping(mountRoot.Path);

        // 1. Explicit ".." traversal
        var traversalMedia = new MediaFile { Id = 1, ScanSourceId = 22, FilePath = "media/../../secret.flac" };
        var traversalRes = StoragePathMapper.ResolveLocalPath(source, traversalMedia, mapping, mountRoot.Path);
        Assert.False(traversalRes.Success);
        Assert.Contains("traversal", traversalRes.FailureReason, StringComparison.OrdinalIgnoreCase);

        // 2. Symlink escape (directory symlink & file symlink pointing outside mountRoot)
        var mediaDir = Path.Combine(mountRoot.Path, "media");
        Directory.CreateDirectory(mediaDir);

        var linkFile = Path.Combine(mediaDir, "escaped.flac");
        var linkDir = Path.Combine(mediaDir, "escaped-dir");

        bool symlinksSupported = true;
        try
        {
            File.CreateSymbolicLink(linkFile, outsideFile);
            Directory.CreateSymbolicLink(linkDir, outsideDir.Path);
        }
        catch (Exception ex) when (ex is UnauthorizedAccessException or IOException or PlatformNotSupportedException)
        {
            symlinksSupported = false;
        }

        if (symlinksSupported)
        {
            var fileLinkMedia = new MediaFile { Id = 2, ScanSourceId = 22, FilePath = "media/escaped.flac" };
            var fileLinkRes = StoragePathMapper.ResolveLocalPath(source, fileLinkMedia, mapping, mountRoot.Path);
            Assert.False(fileLinkRes.Success);
            Assert.Contains("symlink", fileLinkRes.FailureReason, StringComparison.OrdinalIgnoreCase);

            var dirLinkMedia = new MediaFile { Id = 3, ScanSourceId = 22, FilePath = "media/escaped-dir/secret.flac" };
            var dirLinkRes = StoragePathMapper.ResolveLocalPath(source, dirLinkMedia, mapping, mountRoot.Path);
            Assert.False(dirLinkRes.Success);
            Assert.Contains("symlink", dirLinkRes.FailureReason, StringComparison.OrdinalIgnoreCase);
        }

        // 3. Deterministic symlink-escape check (works regardless of OS symlink creation privileges)
        var simDirMedia = new MediaFile { Id = 4, ScanSourceId = 22, FilePath = "media/linkdir/song.flac" };
        var simDirRes = StoragePathMapper.ResolveLocalPath(
            source, simDirMedia, mapping, mountRoot.Path,
            resolveLinkTargetOverride: p => p.EndsWith("linkdir", StringComparison.OrdinalIgnoreCase) ? outsideDir.Path : null);
        Assert.False(simDirRes.Success);
        Assert.Contains("directory symlink escapes mount root", simDirRes.FailureReason, StringComparison.OrdinalIgnoreCase);

        var simFileMedia = new MediaFile { Id = 5, ScanSourceId = 22, FilePath = "media/linkfile.flac" };
        var simFileRes = StoragePathMapper.ResolveLocalPath(
            source, simFileMedia, mapping, mountRoot.Path,
            resolveLinkTargetOverride: p => p.EndsWith("linkfile.flac", StringComparison.OrdinalIgnoreCase) ? outsideFile : null);
        Assert.False(simFileRes.Success);
        Assert.Contains("file symlink escapes mount root", simFileRes.FailureReason, StringComparison.OrdinalIgnoreCase);
    }

    [Fact]
    public void SystemMountProbe_VerifiesProcMountsHostShare_AndSupportsCacheInvalidation()
    {
        using var mountRoot = new TempDir();
        var procMounts = "//192.168.2.18/DataSync /mnt/datasync cifs rw,relatime 0 0\n";

        Assert.True(SystemMountProbe.VerifyProcMounts(procMounts, "/mnt/datasync", Source22Host, Source22Share, out var okErr));
        Assert.Null(okErr);

        Assert.False(SystemMountProbe.VerifyProcMounts(procMounts, "/mnt/datasync", "192.168.2.99", Source22Share, out var mismatchErr));
        Assert.Contains("mismatch", mismatchErr, StringComparison.OrdinalIgnoreCase);

        Assert.False(SystemMountProbe.VerifyProcMounts(procMounts, "/mnt/other", Source22Host, Source22Share, out var missingErr));
        Assert.Contains("not found", missingErr, StringComparison.OrdinalIgnoreCase);

        // Unmounted CIFS: /mnt/datasync falls through to enclosing /mnt (ext4) or / (overlay) -> MUST reject!
        var unmountedProcMounts =
            "overlay / overlay rw,relatime 0 0\n" +
            "/dev/sda1 /mnt ext4 rw,relatime 0 0\n" +
            "tmpfs /mnt/tmp tmpfs rw 0 0\n";
        Assert.False(SystemMountProbe.VerifyProcMounts(unmountedProcMounts, "/mnt/datasync", Source22Host, Source22Share, out var unmountedErr));
        Assert.Contains("not CIFS/SMB3", unmountedErr, StringComparison.OrdinalIgnoreCase);

        var rootfsOnlyProcMounts = "overlay / overlay rw,relatime 0 0\n";
        Assert.False(SystemMountProbe.VerifyProcMounts(rootfsOnlyProcMounts, "/mnt/datasync", Source22Host, Source22Share, out var rootfsErr));
        Assert.Contains("not CIFS/SMB3", rootfsErr, StringComparison.OrdinalIgnoreCase);

        // Cache invalidation test
        var now = new DateTime(2026, 12, 6, 0, 0, 0, DateTimeKind.Utc);
        var procReads = 0;
        var probe = new SystemMountProbe(
            ttl: TimeSpan.FromMinutes(5),
            utcNow: () => now,
            isLinux: () => false,
            readProcMounts: () => { procReads++; return procMounts; });

        var first = probe.CheckMount(mountRoot.Path, Source22Host, Source22Share);
        Assert.True(first.IsAvailable);

        // Delete dir while cached -> still cached as available until invalidated
        Directory.Delete(mountRoot.Path, recursive: true);
        var cached = probe.CheckMount(mountRoot.Path, Source22Host, Source22Share);
        Assert.True(cached.IsAvailable);

        probe.InvalidateMount(mountRoot.Path, "test mid-read IO error");
        var afterInvalidate = probe.CheckMount(mountRoot.Path, Source22Host, Source22Share);
        Assert.False(afterInvalidate.IsAvailable);
    }

    [Fact]
    public void Router_KeepsUnmappedSourceOnSmb_AndRoutesAnyConfiguredMappedSourceToLocal()
    {
        using var temp = new TempDir();
        var source19 = new ScanSource
        {
            Id = 19,
            Name = "UnmappedSource19",
            Path = "DataSync/media",
            StorageCredential = new StorageCredential { Id = 1, Name = "cred", Host = Source22Host, AuthData = "{}" }
        };
        var source25 = new ScanSource
        {
            Id = 25,
            Name = "MappedSource25",
            Path = "DataSync/media",
            StorageCredential = new StorageCredential { Id = 1, Name = "cred", Host = Source22Host, AuthData = "{}" }
        };

        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping>
            {
                new()
                {
                    ScanSourceId = 25,
                    ExpectedHost = Source22Host,
                    ExpectedShare = Source22Share,
                    MountRoot = temp.Path
                }
            }
        };

        var router = new StorageReadRouter(options, new SystemMountProbe(options), NullLogger<StorageReadRouter>.Instance);

        // Unmapped source 19 stays on SMB automatically
        Assert.False(router.IsLocalRoutingEligible(source19));
        using var session19 = router.OpenReadSession(source19, new FakeSmbService(), CancellationToken.None, allowLocalRouting: true);
        Assert.Equal(StorageReadBackend.Smb, session19.ActiveBackend);
        Assert.Contains("no local mount mapping", session19.FallbackReason, StringComparison.OrdinalIgnoreCase);

        // Any source with a verified mapping (not just source 22) routes to local in auto mode
        Assert.True(router.IsLocalRoutingEligible(source25));
        using var session25 = router.OpenReadSession(source25, new FakeSmbService(), CancellationToken.None, allowLocalRouting: true);
        Assert.Equal(StorageReadBackend.Local, session25.ActiveBackend);
    }

    [Fact]
    public void GlobalOpenFile_UsesLocalMountWhenHealthy_AndFallsBackToSmbOnUnmount()
    {
        using var mountRoot = new TempDir();
        SeedMountFiles(mountRoot.Path);

        var mounted = true;
        var probe = new DynamicMountProbe(mountRoot.Path, () => mounted);
        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(mountRoot.Path, storageEndpointId: 7) }
        };

        var smbOpens = 0;
        var fakeSmb = new FakeSmbService
        {
            OnOpenFile = (_, path) =>
            {
                smbOpens++;
                return OpenFakeSmbPayload(path);
            }
        };
        var router = new StorageReadRouter(options, probe, NullLogger<StorageReadRouter>.Instance);
        var source = CreateSource22();
        var media = new MediaFile { Id = 1, ScanSourceId = 22, FilePath = "media/Artist/song.flac" };

        // 1. Mount healthy -> opens via local FileStream (0 SMB calls)
        using (var localRes = router.OpenFile(source, media, fakeSmb)?.Stream)
        {
            Assert.NotNull(localRes);
            Assert.IsType<FileStream>(localRes);
            Assert.Equal(0, smbOpens);
        }

        // 2. Mount unmounted -> falls back seamlessly to SMB
        mounted = false;
        var smbRes = router.OpenFile(source, media, fakeSmb);
        Assert.NotNull(smbRes);
        Assert.Equal(StorageReadBackend.Smb, smbRes!.Backend);
        Assert.Equal(1, smbOpens);
        smbRes.Stream.Dispose();
    }

    [Fact]
    public void GlobalListFiles_ListsLocalMountShareRelativePaths_AndFallsBackToSmbWhenUnmounted()
    {
        using var mountRoot = new TempDir();
        SeedMountFiles(mountRoot.Path);
        // Add an ignored system file and non-media file to verify filtering matches SmbService.ListFiles
        File.WriteAllText(Path.Combine(mountRoot.Path, "media", ".DS_Store"), "x");
        File.WriteAllText(Path.Combine(mountRoot.Path, "media", "readme.txt"), "x");

        var mounted = true;
        var probe = new DynamicMountProbe(mountRoot.Path, () => mounted);
        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(mountRoot.Path) }
        };

        var smbListCalls = 0;
        var fakeSmb = new FakeSmbService
        {
            OnListFiles = (_, _) =>
            {
                smbListCalls++;
                return new[] { "media/from-smb.mp3" };
            }
        };
        var router = new StorageReadRouter(options, probe, NullLogger<StorageReadRouter>.Instance);
        var source = CreateSource22();

        // 1. Local mount traversal returns share-relative forward-slash paths matching SmbService
        var localRes = router.ListFiles(source, "", fakeSmb);
        Assert.True(localRes.Succeeded);
        Assert.Equal(StorageReadBackend.Local, localRes.BackendUsed);
        Assert.Equal(0, smbListCalls);
        Assert.Contains("media/Artist/song.flac", localRes.Files);
        Assert.Contains("media/Album/track.wav", localRes.Files);
        Assert.Equal(2, localRes.Files.Count);

        // 2. Unmounted -> transparently falls back to SMB ListFiles
        mounted = false;
        var smbRes = router.ListFiles(source, "", fakeSmb);
        Assert.True(smbRes.Succeeded);
        Assert.Equal(StorageReadBackend.Smb, smbRes.BackendUsed);
        Assert.Equal(1, smbListCalls);
        Assert.Single(smbRes.Files, "media/from-smb.mp3");
    }

    [Fact]
    public void SystemMountProbe_LinuxPositiveCache_ImmediatelyDetectsUnmountInsideTtl()
    {
        using var mountRoot = new TempDir();
        var canonicalMount = Path.GetFullPath(mountRoot.Path).Replace('\\', '/');
        var currentProcMounts = $"//192.168.2.18/DataSync {canonicalMount} cifs rw,relatime 0 0\n";
        var now = new DateTime(2026, 12, 6, 0, 0, 0, DateTimeKind.Utc);

        var probe = new SystemMountProbe(
            ttl: TimeSpan.FromMinutes(5),
            utcNow: () => now,
            isLinux: () => true,
            readProcMounts: () => currentProcMounts);

        var first = probe.CheckMount(mountRoot.Path, Source22Host, Source22Share);
        Assert.True(first.IsAvailable);

        // 1 second later (still inside 5-minute TTL), CIFS is unmounted and falls back to enclosing ext4 mount
        now = now.AddSeconds(1);
        var parentMount = Path.GetDirectoryName(mountRoot.Path)!.Replace('\\', '/').TrimEnd('/');
        currentProcMounts = $"/dev/sda1 {parentMount} ext4 rw,relatime 0 0\n";

        var afterUnmount = probe.CheckMount(mountRoot.Path, Source22Host, Source22Share);
        Assert.False(afterUnmount.IsAvailable);
        Assert.Contains("not CIFS/SMB3", afterUnmount.Reason, StringComparison.OrdinalIgnoreCase);
    }

    [Fact]
    public void GlobalListFiles_PreventsDirectorySymlinkLoopInsideMountRoot()
    {
        using var mountRoot = new TempDir();
        SeedMountFiles(mountRoot.Path);

        // Create a symlink loop inside mountRoot/media pointing back to mountRoot/media (if OS permits)
        var mediaDir = Path.Combine(mountRoot.Path, "media");
        var loopLink = Path.Combine(mediaDir, "loop-back");
        try
        {
            Directory.CreateSymbolicLink(loopLink, mediaDir);
        }
        catch (Exception ex) when (ex is UnauthorizedAccessException or IOException or PlatformNotSupportedException)
        {
            // On Windows without symlink privilege, directory junction still exercises reparse-point loop protection
        }

        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(mountRoot.Path) }
        };
        var router = new StorageReadRouter(options, new TrackingMountProbe(mountRoot.Path), NullLogger<StorageReadRouter>.Instance);

        var res = router.ListFiles(CreateSource22(), "", new FakeSmbService());
        Assert.True(res.Succeeded);
        Assert.Equal(StorageReadBackend.Local, res.BackendUsed);
        Assert.Equal(2, res.Files.Count);
    }

    [Fact]
    public async Task ScannerService_EmptyOrFailedEnumeration_NeverMarksExistingOnlineFilesMissing()
    {
        using var env = CreateSqliteTestEnv(withEndpointRecord: true);
        // Ensure both seeded rows are Online
        foreach (var row in env.Db.MediaFiles)
        {
            row.FileStatus = "Online";
        }
        await env.Db.SaveChangesAsync();
        env.Db.ChangeTracker.Clear();

        var options = new StorageReadOptions { Mode = StorageReadMode.Smb };
        var fakeSmb = new FakeSmbService
        {
            // Simulate offline/failed SMB ListFiles returning empty list
            OnListFiles = (_, _) => Array.Empty<string>()
        };
        var router = new StorageReadRouter(options, new SystemMountProbe(options), NullLogger<StorageReadRouter>.Instance);

        var services = new ServiceCollection();
        using var sp = services.BuildServiceProvider();
        var scanner = new ScannerService(
            env.Db,
            fakeSmb,
            NullLogger<ScannerService>.Instance,
            sp.GetRequiredService<IServiceScopeFactory>(),
            new ScanStateService(),
            autoTagging: null,
            readRouter: router);

        var added = await scanner.ScanSourceAsync(22);
        Assert.Equal(0, added);

        env.Db.ChangeTracker.Clear();
        var rows = await env.Db.MediaFiles.AsNoTracking().ToListAsync();
        Assert.Equal(2, rows.Count);
        Assert.All(rows, r => Assert.Equal("Online", r.FileStatus));
    }

    [Fact]
    public async Task ScannerService_SmbListFilesThrowsOnPartialSubdirFailure_AbortsWithoutMarkingOnlineFilesMissing()
    {
        using var env = CreateSqliteTestEnv(withEndpointRecord: true);
        foreach (var row in env.Db.MediaFiles)
        {
            row.FileStatus = "Online";
        }
        await env.Db.SaveChangesAsync();
        env.Db.ChangeTracker.Clear();

        var options = new StorageReadOptions { Mode = StorageReadMode.Smb };
        var fakeSmb = new FakeSmbService
        {
            OnListFiles = (_, _) => throw new IOException("SMB QueryDirectory failed while listing directory 'media/Artist': STATUS_IO_TIMEOUT")
        };
        var router = new StorageReadRouter(options, new SystemMountProbe(options), NullLogger<StorageReadRouter>.Instance);

        var services = new ServiceCollection();
        using var sp = services.BuildServiceProvider();
        var scanner = new ScannerService(
            env.Db,
            fakeSmb,
            NullLogger<ScannerService>.Instance,
            sp.GetRequiredService<IServiceScopeFactory>(),
            new ScanStateService(),
            autoTagging: null,
            readRouter: router);

        var added = await scanner.ScanSourceAsync(22);
        Assert.Equal(0, added);

        env.Db.ChangeTracker.Clear();
        var rows = await env.Db.MediaFiles.AsNoTracking().ToListAsync();
        Assert.Equal(2, rows.Count);
        Assert.All(rows, r => Assert.Equal("Online", r.FileStatus));
    }

    [Fact]
    public void GlobalListFiles_SkipsDirectorySymlinkAlias_PreservingRealDirectoryPath()
    {
        using var mountRoot = new TempDir();
        SeedMountFiles(mountRoot.Path);

        var mediaDir = Path.Combine(mountRoot.Path, "media");
        var realArtistDir = Path.Combine(mediaDir, "Artist");
        var aliasDir = Path.Combine(mediaDir, "000_Alias");
        try
        {
            Directory.CreateSymbolicLink(aliasDir, realArtistDir);
        }
        catch (Exception ex) when (ex is UnauthorizedAccessException or IOException or PlatformNotSupportedException)
        {
            // Skip symlink creation if Windows privilege is unavailable; test still verifies real traversal.
        }

        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(mountRoot.Path) }
        };
        var router = new StorageReadRouter(options, new TrackingMountProbe(mountRoot.Path), NullLogger<StorageReadRouter>.Instance);

        var res = router.ListFiles(CreateSource22(), "", new FakeSmbService());
        Assert.True(res.Succeeded);
        Assert.Contains("media/Artist/song.flac", res.Files);
        Assert.DoesNotContain("media/000_Alias/song.flac", res.Files);
    }

    [Fact]
    public void GlobalListContents_ListsLocalMount_AndFallsBackToSmbWhenUnmounted()
    {
        using var mountRoot = new TempDir();
        SeedMountFiles(mountRoot.Path);
        File.WriteAllText(Path.Combine(mountRoot.Path, "media", ".DS_Store"), "x");
        File.WriteAllText(Path.Combine(mountRoot.Path, "media", "notes.txt"), "hi");

        var mounted = true;
        var probe = new DynamicMountProbe(mountRoot.Path, () => mounted);
        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(mountRoot.Path) }
        };

        var smbListContentCalls = 0;
        var fakeSmb = new FakeSmbService
        {
            OnListContents = (_, path) =>
            {
                smbListContentCalls++;
                return new List<BrowsableItem>
                {
                    new() { Name = "from-smb.flac", Type = "File", Path = $"{path}/from-smb.flac" }
                };
            }
        };
        var router = new StorageReadRouter(options, probe, NullLogger<StorageReadRouter>.Instance);
        var source = CreateSource22();

        // 1. Mounted -> local listing (Directories first, sorted by name, ignores .DS_Store)
        var localItems = router.ListContents(source, "", fakeSmb, out var backend1);
        Assert.Equal(StorageReadBackend.Local, backend1);
        Assert.Equal(0, smbListContentCalls);
        Assert.Equal(3, localItems.Count);
        Assert.Equal("Album", localItems[0].Name);
        Assert.Equal("Directory", localItems[0].Type);
        Assert.Equal("Artist", localItems[1].Name);
        Assert.Equal("Directory", localItems[1].Type);
        Assert.Equal("notes.txt", localItems[2].Name);
        Assert.Equal("File", localItems[2].Type);

        // 2. Unmounted -> seamlessly falls back to SMB ListContents
        mounted = false;
        var smbItems = router.ListContents(source, "", fakeSmb, out var backend2);
        Assert.Equal(StorageReadBackend.Smb, backend2);
        Assert.Equal(1, smbListContentCalls);
        Assert.Single(smbItems);
        Assert.Equal("from-smb.flac", smbItems[0].Name);
    }

    [Fact]
    public void GlobalListContents_AllowsSameNamedSubdirInsideBaseDir_AndBlocksIntermediateSymlinkEscape()
    {
        using var mountRoot = new TempDir();
        using var outsideDir = new TempDir();

        // Create a legitimate subfolder named "media" INSIDE baseDir "media" -> DataSync/media/media/nested.flac
        var nestedMediaDir = Path.Combine(mountRoot.Path, "media", "media");
        Directory.CreateDirectory(nestedMediaDir);
        File.WriteAllBytes(Path.Combine(nestedMediaDir, "nested.flac"), BuildValidFlacBytes());

        // Also create a sibling outside the authorized baseDir ("private" inside mountRoot but outside media/)
        var siblingPrivate = Path.Combine(mountRoot.Path, "private", "sub");
        Directory.CreateDirectory(siblingPrivate);

        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(mountRoot.Path) }
        };

        string? capturedSmbBrowsePath = null;
        var fakeSmb = new FakeSmbService
        {
            OnListContents = (_, path) =>
            {
                capturedSmbBrowsePath = path;
                return new List<BrowsableItem>();
            }
        };

        var source = CreateSource22();

        // 1. Local mount: browsing relativePath="media" must open media/media (NOT deduplicate back to media/)
        var localRouter = new StorageReadRouter(options, new TrackingMountProbe(mountRoot.Path), NullLogger<StorageReadRouter>.Instance);
        var nestedItems = localRouter.ListContents(source, "media", fakeSmb, out var localBackend);
        Assert.Equal(StorageReadBackend.Local, localBackend);
        Assert.Single(nestedItems);
        Assert.Equal("nested.flac", nestedItems[0].Name);

        // 2. SMB fallback: browsing relativePath="media" must pass "DataSync/media/media" (NOT "DataSync/media")
        var smbOptions = new StorageReadOptions { Mode = StorageReadMode.Smb };
        var smbRouter = new StorageReadRouter(smbOptions, new SystemMountProbe(smbOptions), NullLogger<StorageReadRouter>.Instance);
        smbRouter.ListContents(source, "media", fakeSmb, out var smbBackend);
        Assert.Equal(StorageReadBackend.Smb, smbBackend);
        Assert.Equal("DataSync/media/media", capturedSmbBrowsePath);

        // 3. Intermediate symlink escape check: link inside media/ pointing to ../private or outsideDir
        //    must be rejected even when the final segment ("sub") is a normal directory!
        var authorizedSourceRoot = Path.Combine(mountRoot.Path, "media");
        var escapedToSibling = StorageReadRouter.ResolveDirectoryWalkingSegments(
            authorizedSourceRoot,
            "escape_link/sub",
            authorizedSourceRoot,
            resolveLinkTargetOverride: p => p.EndsWith("escape_link", StringComparison.OrdinalIgnoreCase)
                ? Path.Combine(mountRoot.Path, "private")
                : null);
        Assert.Null(escapedToSibling);

        var escapedOutside = StorageReadRouter.ResolveDirectoryWalkingSegments(
            authorizedSourceRoot,
            "escape_link/sub",
            authorizedSourceRoot,
            resolveLinkTargetOverride: p => p.EndsWith("escape_link", StringComparison.OrdinalIgnoreCase)
                ? outsideDir.Path
                : null);
        Assert.Null(escapedOutside);
    }

    // ---------------- Unified reconnect backoff ----------------

    [Fact]
    public async Task AudioBackfillService_RetryInRun_UsesSessionFailureBackoff_WhenSessionSuspect()
    {
        var recordedDelays = new List<int>();
        var smbConnectCalls = 0;

        // First connect succeeds; second connect (retry-in-run after STATUS_IO_TIMEOUT) fails once then succeeds.
        var fakeSmb = new FakeSmbService
        {
            OnConnect = () =>
            {
                smbConnectCalls++;
                return smbConnectCalls != 2; // fail first retry attempt so we observe the retry delay
            }
        };

        var openCalls = 0;
        var flacBytes = BuildValidFlacBytes();
        var options = new StorageReadOptions { Mode = StorageReadMode.Smb };
        var router = new StorageReadRouter(
            options,
            new SystemMountProbe(options),
            NullLogger<StorageReadRouter>.Instance,
            delayAction: (ms, _) => recordedDelays.Add(ms),
            smbStreamFactory: (_, _) =>
            {
                openCalls++;
                if (openCalls == 1)
                {
                    // Trigger session-suspect STATUS_IO_TIMEOUT on first read
                    return new SmbSessionStream(
                        new object(),
                        1024,
                        (_, _, _) => (NTStatus.STATUS_IO_TIMEOUT, Array.Empty<byte>()),
                        _ => { });
                }
                return new MemoryStream(flacBytes);
            });

        using var env = CreateSqliteTestEnv(withEndpointRecord: false);
        var run = new AudioBackfillRun(22);
        var backfillOpt = new AudioBackfillOptions
        {
            SourceId = 22,
            RetryInRun = true,
            DryRun = true,
            StateDirectory = env.TempDir.Path
        };
        var journal = new AudioBackfillAttemptStore(backfillOpt.AttemptJournalPath);

        var service = new AudioBackfillService(
            backfillOpt, run, NullLogger<AudioBackfillService>.Instance,
            env.Db, fakeSmb, env.Source, journal, CancellationToken.None,
            router, allowLocalRouting: false);

        var exitCode = await service.RunAsync();

        Assert.Equal(AudioBackfillService.ExitFinished, exitCode);
        // RetryInRun triggered by STATUS_IO_TIMEOUT MUST use SessionFailureBackoffMs [1000, 3000, 5000, 10000]:
        // attempt 0 waits 1000ms (fails), attempt 1 waits 3000ms (succeeds).
        Assert.Equal(new[] { 1000, 3000 }, recordedDelays);
    }

    // ---------------- Read-only Dry-Run across all routing branches ----------------

    [Fact]
    public async Task DryRun_DefaultSmbMode_UsesSmb_ParsesLegacyAndEndpoint_AndWritesNothing()
    {
        using var mountRoot = new TempDir();
        SeedMountFiles(mountRoot.Path);

        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Smb, // Global default
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(mountRoot.Path, storageEndpointId: 7) }
        };

        var fakeSmb = new FakeSmbService();
        var traces = new List<AudioBackfillFileTrace>();
        var router = new StorageReadRouter(
            options,
            new SystemMountProbe(options),
            NullLogger<StorageReadRouter>.Instance,
            delayAction: (_, _) => { },
            smbStreamFactory: (_, smbPath) => OpenFakeSmbPayload(smbPath));

        using var env = CreateSqliteTestEnv(withEndpointRecord: true);
        var (exitCode, service) = await RunDryRunAsync(env, fakeSmb, router, allowLocalRouting: true, traces);

        Assert.Equal(AudioBackfillService.ExitFinished, exitCode);
        Assert.Equal(StorageReadBackend.Smb, service.ActiveBackend);
        Assert.Equal(1, fakeSmb.ConnectCount);
        Assert.Equal(2, traces.Count);
        Assert.All(traces, t =>
        {
            Assert.Equal(StorageReadBackend.Smb, t.BackendUsed);
            Assert.False(t.FellBackToSmb);
            Assert.Equal("Ok", t.Outcome);
        });
        AssertParsedMetadata(traces);
        await AssertZeroWritesAsync(env);
    }

    [Fact]
    public async Task DryRun_AutoMode_HitsLocalMount_ParsesLegacyAndEndpoint_AndWritesNothing()
    {
        using var mountRoot = new TempDir();
        SeedMountFiles(mountRoot.Path);

        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(mountRoot.Path, storageEndpointId: 7) }
        };

        var fakeSmb = new FakeSmbService();
        var traces = new List<AudioBackfillFileTrace>();
        var router = new StorageReadRouter(
            options,
            new SystemMountProbe(options),
            NullLogger<StorageReadRouter>.Instance,
            delayAction: (_, _) => { });

        using var env = CreateSqliteTestEnv(withEndpointRecord: true);
        var (exitCode, service) = await RunDryRunAsync(env, fakeSmb, router, allowLocalRouting: true, traces);

        Assert.Equal(AudioBackfillService.ExitFinished, exitCode);
        Assert.Equal(StorageReadBackend.Local, service.ActiveBackend);
        Assert.Equal(0, fakeSmb.ConnectCount); // Never even touched SMB
        Assert.Equal(2, traces.Count);
        Assert.All(traces, t =>
        {
            Assert.Equal(StorageReadBackend.Local, t.BackendUsed);
            Assert.False(t.FellBackToSmb);
            Assert.Equal("Ok", t.Outcome);
            Assert.DoesNotContain($"media{Path.DirectorySeparatorChar}media", t.ResolvedPath!, StringComparison.OrdinalIgnoreCase);
        });
        AssertParsedMetadata(traces);
        await AssertZeroWritesAsync(env);
    }

    [Fact]
    public async Task DryRun_AutoMode_UnconfiguredMapping_FallsBackToSmb_AndWritesNothing()
    {
        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping>() // No mapping configured
        };

        var fakeSmb = new FakeSmbService();
        var traces = new List<AudioBackfillFileTrace>();
        var router = new StorageReadRouter(
            options,
            new SystemMountProbe(options),
            NullLogger<StorageReadRouter>.Instance,
            delayAction: (_, _) => { },
            smbStreamFactory: (_, smbPath) => OpenFakeSmbPayload(smbPath));

        using var env = CreateSqliteTestEnv(withEndpointRecord: true);
        var (exitCode, service) = await RunDryRunAsync(env, fakeSmb, router, allowLocalRouting: true, traces);

        Assert.Equal(AudioBackfillService.ExitFinished, exitCode);
        Assert.Equal(StorageReadBackend.Smb, service.ActiveBackend);
        Assert.Contains("no local mount mapping", service.FallbackReason, StringComparison.OrdinalIgnoreCase);
        Assert.Equal(1, fakeSmb.ConnectCount);
        Assert.Equal(2, traces.Count);
        Assert.All(traces, t => Assert.Equal(StorageReadBackend.Smb, t.BackendUsed));
        AssertParsedMetadata(traces);
        await AssertZeroWritesAsync(env);
    }

    [Fact]
    public async Task DryRun_AutoMode_MountUnavailable_FallsBackToSmb_AndWritesNothing()
    {
        var missingDir = Path.Combine(Path.GetTempPath(), "webmusic-nonexistent-mount-" + Guid.NewGuid().ToString("N"));
        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(missingDir, storageEndpointId: 7) }
        };

        var fakeSmb = new FakeSmbService();
        var traces = new List<AudioBackfillFileTrace>();
        var router = new StorageReadRouter(
            options,
            new SystemMountProbe(options),
            NullLogger<StorageReadRouter>.Instance,
            delayAction: (_, _) => { },
            smbStreamFactory: (_, smbPath) => OpenFakeSmbPayload(smbPath));

        using var env = CreateSqliteTestEnv(withEndpointRecord: true);
        var (exitCode, service) = await RunDryRunAsync(env, fakeSmb, router, allowLocalRouting: true, traces);

        Assert.Equal(AudioBackfillService.ExitFinished, exitCode);
        Assert.Equal(StorageReadBackend.Smb, service.ActiveBackend);
        Assert.Contains("mount unavailable", service.FallbackReason, StringComparison.OrdinalIgnoreCase);
        Assert.Equal(1, fakeSmb.ConnectCount);
        Assert.Equal(2, traces.Count);
        Assert.All(traces, t => Assert.Equal(StorageReadBackend.Smb, t.BackendUsed));
        AssertParsedMetadata(traces);
        await AssertZeroWritesAsync(env);
    }

    [Fact]
    public async Task DryRun_AutoMode_MidReadLocalFailure_DisposesLocalStream_InvalidatesCache_AndReopensViaSmbFromZero()
    {
        using var mountRoot = new TempDir();
        SeedMountFiles(mountRoot.Path);

        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(mountRoot.Path, storageEndpointId: 7) }
        };

        var probe = new TrackingMountProbe(mountRoot.Path);
        var fakeSmb = new FakeSmbService();
        var traces = new List<AudioBackfillFileTrace>();
        FaultInjectingMidReadStream? faultStream = null;
        var smbReopenedPaths = new List<string>();

        var router = new StorageReadRouter(
            options,
            probe,
            NullLogger<StorageReadRouter>.Instance,
            delayAction: (_, _) => { },
            localStreamFactory: fullPath =>
            {
                // Fail mid-read on the first file after returning 8 bytes
                faultStream = new FaultInjectingMidReadStream(File.ReadAllBytes(fullPath), failAfterBytes: 8);
                return faultStream;
            },
            smbStreamFactory: (_, smbPath) =>
            {
                smbReopenedPaths.Add(smbPath);
                return OpenFakeSmbPayload(smbPath);
            });

        using var env = CreateSqliteTestEnv(withEndpointRecord: true);
        var (exitCode, service) = await RunDryRunAsync(env, fakeSmb, router, allowLocalRouting: true, traces);

        Assert.Equal(AudioBackfillService.ExitFinished, exitCode);
        Assert.Equal(StorageReadBackend.Smb, service.ActiveBackend);
        Assert.NotNull(faultStream);
        Assert.True(faultStream!.WasDisposed, "Failed local stream must be closed before SMB fallback.");
        Assert.Equal(1, probe.InvalidateCount);
        Assert.Equal(1, fakeSmb.ConnectCount);

        Assert.Equal(2, traces.Count);
        // First file triggered mid-read fallback -> re-opened from offset 0 via SMB and parsed cleanly
        Assert.True(traces[0].FellBackToSmb);
        Assert.Equal(StorageReadBackend.Smb, traces[0].BackendUsed);
        Assert.Contains("mid-read", traces[0].FallbackReason, StringComparison.OrdinalIgnoreCase);
        // Second file ran directly on SMB for the rest of the read session
        Assert.Equal(StorageReadBackend.Smb, traces[1].BackendUsed);
        Assert.Equal(2, smbReopenedPaths.Count);

        AssertParsedMetadata(traces);
        await AssertZeroWritesAsync(env);
    }

    // ---------------- P1 regression: default SMB share safety & legacy path preservation ----------------

    [Fact]
    public async Task DefaultSmb_PreservesLegacyFilePathVerbatim_AndRejectsCrossShareEndpointWithoutStamping()
    {
        var openedSmbPaths = new List<string>();
        var fakeSmb = new FakeSmbService();
        var options = new StorageReadOptions { Mode = StorageReadMode.Smb };
        var router = new StorageReadRouter(
            options,
            new SystemMountProbe(options),
            NullLogger<StorageReadRouter>.Instance,
            delayAction: (_, _) => { },
            smbStreamFactory: (_, smbPath) =>
            {
                openedSmbPaths.Add(smbPath);
                return new MemoryStream(BuildValidFlacBytes());
            });

        using var conn = new SqliteConnection("DataSource=:memory:");
        conn.Open();
        var dbOpts = new DbContextOptionsBuilder<AppDbContext>().UseSqlite(conn).Options;
        using var db = new AppDbContext(dbOpts);
        db.Database.EnsureCreated();

        var cred = new StorageCredential { Id = 1, Name = "dsm918", Host = Source22Host, AuthData = "{}" };
        var source = new ScanSource { Id = 22, Name = "DSM918-Media", Path = "DataSync/media", StorageCredentialId = 1, StorageCredential = cred };
        var otherShareEndpoint = new StorageEndpoint
        {
            Id = 99,
            Name = "OtherShareEndpoint",
            Host = Source22Host,
            ShareName = "DifferentShare",
            BasePath = "music"
        };
        db.StorageCredentials.Add(cred);
        db.ScanSources.Add(source);
        db.StorageEndpoints.Add(otherShareEndpoint);

        // Legacy row whose FilePath does NOT start with "media/" -> must open verbatim on SMB ("custom\track.flac")
        db.MediaFiles.Add(new MediaFile
        {
            Id = 2001,
            ScanSourceId = 22,
            FilePath = "custom/track.flac",
            MediaType = "audio"
        });
        // Row whose StorageEndpoint points to a DIFFERENT share -> must NOT open against DataSync and must NOT be stamped
        db.MediaFiles.Add(new MediaFile
        {
            Id = 2002,
            ScanSourceId = 22,
            StorageEndpointId = 99,
            RelativePath = "song.flac",
            FilePath = "music/song.flac",
            MediaType = "audio"
        });
        db.SaveChanges();
        db.ChangeTracker.Clear();

        using var tempDir = new TempDir();
        var loadedSource = db.ScanSources.Include(s => s.StorageCredential).Single(s => s.Id == 22);
        var opt = new AudioBackfillOptions
        {
            SourceId = 22,
            DryRun = false, // Real write mode to prove cross-share row is NOT stamped!
            StateDirectory = tempDir.Path
        };
        var run = new AudioBackfillRun(22);
        var journal = new AudioBackfillAttemptStore(opt.AttemptJournalPath);

        var service = new AudioBackfillService(
            opt, run, NullLogger<AudioBackfillService>.Instance,
            db, fakeSmb, loadedSource, journal, CancellationToken.None,
            router, allowLocalRouting: true);

        var exitCode = await service.RunAsync();
        Assert.Equal(AudioBackfillService.ExitFinished, exitCode);

        // Legacy row opened verbatim without prepending "media\"
        Assert.Single(openedSmbPaths);
        Assert.Equal(@"custom\track.flac", openedSmbPaths[0]);

        db.ChangeTracker.Clear();
        var legacyRow = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 2001);
        var crossShareRow = await db.MediaFiles.AsNoTracking().SingleAsync(m => m.Id == 2002);

        Assert.NotNull(legacyRow.AudioMetadataCheckedAt);
        Assert.Equal("Flac Audio", legacyRow.AudioCodec);

        // Cross-share endpoint row was NEVER read from DataSync and NEVER stamped
        Assert.Null(crossShareRow.AudioMetadataCheckedAt);
        Assert.Null(crossShareRow.AudioCodec);
        Assert.Equal(1, run.Counters.Transient);
    }

    // ---------------- P2 regression: real ScanController + AudioBackfillHostedService dry-run entrypoint ----------------

    [Theory]
    [InlineData(true)]  // auto + mount available -> local
    [InlineData(false)] // auto + mount missing -> fallback smb
    public async Task ScanController_BackfillAudioMetadata_DryRun_RoutesSource22_AndWritesNothing(bool mountAvailable)
    {
        using var mountRoot = new TempDir();
        using var stateDir = new TempDir();
        if (mountAvailable) SeedMountFiles(mountRoot.Path);

        var configuredMountPath = mountAvailable
            ? mountRoot.Path
            : Path.Combine(mountRoot.Path, "missing-cifs-mount");

        using var conn = new SqliteConnection("DataSource=:memory:");
        conn.Open();
        var dbOpts = new DbContextOptionsBuilder<AppDbContext>().UseSqlite(conn).Options;

        using (var seedDb = new AppDbContext(dbOpts))
        {
            seedDb.Database.EnsureCreated();
            var cred = new StorageCredential { Id = 1, Name = "dsm918", Host = Source22Host, AuthData = "{}" };
            var source = new ScanSource { Id = 22, Name = "DSM918-Media", Path = "DataSync/media", StorageCredentialId = 1, StorageCredential = cred };
            var endpoint = new StorageEndpoint { Id = 7, Name = "DSM918-DataSync", Host = Source22Host, ShareName = Source22Share, BasePath = Source22BaseDir };
            seedDb.StorageCredentials.Add(cred);
            seedDb.ScanSources.Add(source);
            seedDb.StorageEndpoints.Add(endpoint);
            seedDb.MediaFiles.Add(new MediaFile { Id = 1001, ScanSourceId = 22, FilePath = "media/Artist/song.flac", MediaType = "audio" });
            seedDb.MediaFiles.Add(new MediaFile { Id = 1002, ScanSourceId = 22, StorageEndpointId = 7, RelativePath = "Album/track.wav", FilePath = "media/Album/track.wav", MediaType = "audio" });
            seedDb.SaveChanges();
        }

        var fakeSmb = new FakeSmbService();
        var readOptions = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(configuredMountPath, storageEndpointId: 7) }
        };
        var router = new StorageReadRouter(
            readOptions,
            new SystemMountProbe(readOptions),
            NullLogger<StorageReadRouter>.Instance,
            delayAction: (_, _) => { },
            smbStreamFactory: (_, smbPath) => OpenFakeSmbPayload(smbPath));

        var services = new ServiceCollection();
        services.AddScoped(_ => new AppDbContext(dbOpts));
        services.AddScoped<ISmbService>(_ => fakeSmb);
        using var sp = services.BuildServiceProvider();

        var stateService = new AudioBackfillStateService();
        var hostedService = new AudioBackfillHostedService(
            sp.GetRequiredService<IServiceScopeFactory>(),
            stateService,
            router,
            NullLoggerFactory.Instance,
            NullLogger<AudioBackfillHostedService>.Instance);

        var prevStateEnv = Environment.GetEnvironmentVariable(AudioBackfillOptions.StateDirectoryEnvVar);
        Environment.SetEnvironmentVariable(AudioBackfillOptions.StateDirectoryEnvVar, stateDir.Path);
        try
        {
            await hostedService.StartAsync(CancellationToken.None);

            using var controllerDb = new AppDbContext(dbOpts);
            var controller = new ScanController(
                controllerDb,
                new BackgroundTaskQueue(),
                new ScanStateService(),
                fakeSmb,
                hostedService,
                stateService);

            controller.ControllerContext = new ControllerContext
            {
                HttpContext = new DefaultHttpContext
                {
                    User = new ClaimsPrincipal(new ClaimsIdentity(new[]
                    {
                        new Claim(ClaimTypes.NameIdentifier, "1"),
                        new Claim(ClaimTypes.Role, "Admin")
                    }, "TestAuth"))
                }
            };

            var actionResult = await controller.BackfillAudioMetadata(id: 22, maxFiles: 10, dryRun: true);
            Assert.IsType<AcceptedResult>(actionResult);

            var deadline = DateTime.UtcNow.AddSeconds(10);
            AudioBackfillProgress? progress = null;
            while (DateTime.UtcNow < deadline)
            {
                progress = stateService.Snapshot(22);
                if (progress != null && !progress.Active && progress.State != "idle") break;
                await Task.Delay(25);
            }

            Assert.NotNull(progress);
            Assert.Equal("finished", progress!.State);
            Assert.Equal(AudioBackfillService.ExitFinished, progress.ExitCode);
            Assert.True(progress.DryRun);
            Assert.Equal(2, progress.Counters.Ok);
            Assert.Equal(0, progress.Counters.Stamped);

            if (mountAvailable)
            {
                Assert.Equal(StorageReadBackend.Local, progress.ActiveBackend);
                Assert.Equal(0, fakeSmb.ConnectCount);
            }
            else
            {
                Assert.Equal(StorageReadBackend.Smb, progress.ActiveBackend);
                Assert.Contains("mount unavailable", progress.FallbackReason, StringComparison.OrdinalIgnoreCase);
                Assert.Equal(1, fakeSmb.ConnectCount);
            }

            using var verifyDb = new AppDbContext(dbOpts);
            var rows = await verifyDb.MediaFiles.AsNoTracking().ToListAsync();
            Assert.All(rows, r =>
            {
                Assert.Null(r.AudioMetadataCheckedAt);
                Assert.Null(r.AudioCodec);
            });
            Assert.False(File.Exists(Path.Combine(stateDir.Path, "attempts-source22.jsonl")));

            await hostedService.StopAsync(CancellationToken.None);
        }
        finally
        {
            Environment.SetEnvironmentVariable(AudioBackfillOptions.StateDirectoryEnvVar, prevStateEnv);
        }
    }

    // ---------------- Final review regressions: fallback connect abort & mid-run unmount re-check ----------------

    [Fact]
    public async Task FallbackToSmb_ConnectExhausted_AbortsWithExitConnectFailed_WithoutProcessingNextFile()
    {
        using var mountRoot = new TempDir();
        SeedMountFiles(mountRoot.Path);

        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(mountRoot.Path, storageEndpointId: 7) }
        };

        var fakeSmb = new FakeSmbService { OnConnect = () => false }; // SMB fallback connect always fails
        var traces = new List<AudioBackfillFileTrace>();
        var router = new StorageReadRouter(
            options,
            new TrackingMountProbe(mountRoot.Path),
            NullLogger<StorageReadRouter>.Instance,
            delayAction: (_, _) => { },
            localStreamFactory: _ => throw new IOException("simulated CIFS transport error"));

        using var env = CreateSqliteTestEnv(withEndpointRecord: true);
        var (exitCode, _) = await RunDryRunAsync(env, fakeSmb, router, allowLocalRouting: true, traces);

        Assert.Equal(AudioBackfillService.ExitConnectFailed, exitCode);
        // Must abort right after file 1's exhausted fallback connect; file 2 must NOT be processed.
        Assert.Single(traces);
        Assert.Equal(1001, traces[0].MediaId);
        Assert.Equal(StorageReadRouter.NormalConnectBackoffMs.Length, fakeSmb.ConnectCount);
    }

    [Fact]
    public async Task MidRunUnmount_ReverifiesMountProbe_FallsBackToSmb_WithoutReadingUnderlyingFile()
    {
        using var mountRoot = new TempDir();
        SeedMountFiles(mountRoot.Path); // Underlying directory still has BOTH files with identical names!

        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(mountRoot.Path, storageEndpointId: 7) }
        };

        var checkCount = 0;
        var probe = new DynamicMountProbe(
            mountRoot.Path,
            // Check 1 = OpenReadSession, Check 2 = File 1 OpenRead (mounted), Check 3+ = File 2 OpenRead (unmounted!)
            isMounted: () => ++checkCount <= 2);

        var localOpens = 0;
        var fakeSmb = new FakeSmbService();
        var traces = new List<AudioBackfillFileTrace>();
        var router = new StorageReadRouter(
            options,
            probe,
            NullLogger<StorageReadRouter>.Instance,
            delayAction: (_, _) => { },
            localStreamFactory: fullPath =>
            {
                localOpens++;
                return File.OpenRead(fullPath);
            },
            smbStreamFactory: (_, smbPath) => OpenFakeSmbPayload(smbPath));

        using var env = CreateSqliteTestEnv(withEndpointRecord: true);
        var (exitCode, service) = await RunDryRunAsync(env, fakeSmb, router, allowLocalRouting: true, traces);

        Assert.Equal(AudioBackfillService.ExitFinished, exitCode);
        Assert.Equal(StorageReadBackend.Smb, service.ActiveBackend);
        // File 1 opened locally; File 2 detected unmount via live probe and NEVER opened the underlying local file!
        Assert.Equal(1, localOpens);
        Assert.Equal(1, probe.InvalidateCount);
        Assert.Equal(1, fakeSmb.ConnectCount);

        Assert.Equal(2, traces.Count);
        Assert.Equal(StorageReadBackend.Local, traces[0].BackendUsed);
        Assert.False(traces[0].FellBackToSmb);
        Assert.Equal(StorageReadBackend.Smb, traces[1].BackendUsed);
        Assert.True(traces[1].FellBackToSmb);
        Assert.Contains("mount became unavailable", traces[1].FallbackReason, StringComparison.OrdinalIgnoreCase);

        AssertParsedMetadata(traces);
        await AssertZeroWritesAsync(env);
    }

    [Fact]
    public void OpenFile_FallsBackToShareRootSiblingFolder_InLocalAndSmb_WhileBlockingTraversalAndCrossShare()
    {
        using var mountRoot = new TempDir();
        // 物理文件位于共享根同级目录 sharedata/...（而非 media/sharedata/...）
        var sharedataDir = System.IO.Path.Combine(mountRoot.Path, "sharedata", "MOVIE", "Hot");
        Directory.CreateDirectory(sharedataDir);
        var realFile = System.IO.Path.Combine(sharedataDir, "Ancient.E01.mkv");
        var payload = "SHAREDATA_STREAM_OK"u8.ToArray();
        File.WriteAllBytes(realFile, payload);

        var source = CreateSource22();
        var endpoint = new StorageEndpoint
        {
            Id = 21,
            Host = Source22Host,
            ShareName = Source22Share,
            BasePath = "DataSync/media"
        };
        var media = new MediaFile
        {
            Id = 266879,
            ScanSourceId = 22,
            StorageEndpointId = 21,
            StorageEndpoint = endpoint,
            FilePath = "sharedata/MOVIE/Hot/Ancient.E01.mkv",
            RelativePath = "sharedata/MOVIE/Hot/Ancient.E01.mkv"
        };

        // 1. Auto 本地挂载模式：主路径 media/sharedata/... 不存在时，自动回落到同共享根 sharedata/... 且不误失效挂载缓存
        var probe = new DynamicMountProbe(mountRoot.Path, () => true);
        var localRouter = new StorageReadRouter(
            new StorageReadOptions
            {
                Mode = StorageReadMode.Auto,
                LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(mountRoot.Path, storageEndpointId: 21) }
            },
            probe,
            NullLogger<StorageReadRouter>.Instance);

        var mockSmb = new Mock<ISmbService>(MockBehavior.Strict);
        using (var opened = localRouter.OpenFile(source, media, mockSmb.Object)?.Stream)
        {
            Assert.NotNull(opened);
            using var ms = new MemoryStream();
            opened!.CopyTo(ms);
            Assert.Equal(payload, ms.ToArray());
        }
        Assert.Equal(0, probe.InvalidateCount);

        // 2. SMB 模式：主路径明确返回 NotFound（STATUS_OBJECT_PATH_NOT_FOUND）时，回落到同共享根 sharedata\...
        var smbRouter = new StorageReadRouter(
            new StorageReadOptions { Mode = StorageReadMode.Smb },
            probe,
            NullLogger<StorageReadRouter>.Instance);
        var smbCalls = new List<string>();
        var mockSmbFallback = new Mock<ISmbService>();
        mockSmbFallback
            .Setup(s => s.OpenFileWithResult(source, It.IsAny<string>()))
            .Returns((ScanSource _, string p) =>
            {
                smbCalls.Add(p);
                return string.Equals(p, @"sharedata\MOVIE\Hot\Ancient.E01.mkv", StringComparison.OrdinalIgnoreCase)
                    ? new SmbOpenFileResult(new MemoryStream(payload), SmbOpenFailureKind.None, NTStatus.STATUS_SUCCESS)
                    : new SmbOpenFileResult(null, SmbOpenFailureKind.NotFound, NTStatus.STATUS_OBJECT_PATH_NOT_FOUND);
            });

        var smbRes = smbRouter.OpenFile(source, media, mockSmbFallback.Object);
        Assert.NotNull(smbRes);
        Assert.Equal(@"sharedata\MOVIE\Hot\Ancient.E01.mkv", smbRes!.ResolvedPath);
        Assert.Equal(new[] { @"media\sharedata\MOVIE\Hot\Ancient.E01.mkv", @"sharedata\MOVIE\Hot\Ancient.E01.mkv" }, smbCalls);
        smbRes.Stream.Dispose();

        // 3. 安全护栏：路径穿越与跨共享回落仍严格拒绝
        var traversalMedia = new MediaFile
        {
            Id = 999,
            ScanSourceId = 22,
            StorageEndpointId = 21,
            StorageEndpoint = endpoint,
            FilePath = "../other/secret.mkv",
            RelativePath = "../other/secret.mkv"
        };
        Assert.False(StoragePathMapper.ResolveShareRootFallbackLocalPath(source, traversalMedia, CreateSource22Mapping(mountRoot.Path, 21), mountRoot.Path).Success);
        Assert.False(StoragePathMapper.TryResolveShareRootFallbackSmbPath(source, traversalMedia, "media\\..\\other\\secret.mkv", out _));

        var wrongShareMedia = new MediaFile
        {
            Id = 998,
            ScanSourceId = 22,
            StorageEndpointId = 99,
            StorageEndpoint = new StorageEndpoint { Id = 99, Host = Source22Host, ShareName = "OtherShare", BasePath = "OtherShare/media" },
            FilePath = "sharedata/MOVIE/Hot/Ancient.E01.mkv",
            RelativePath = "sharedata/MOVIE/Hot/Ancient.E01.mkv"
        };
        Assert.False(StoragePathMapper.ResolveShareRootFallbackLocalPath(source, wrongShareMedia, CreateSource22Mapping(mountRoot.Path, 21), mountRoot.Path).Success);
        Assert.False(StoragePathMapper.TryResolveShareRootFallbackSmbPath(source, wrongShareMedia, "media\\sharedata\\MOVIE\\Hot\\Ancient.E01.mkv", out _));
    }

    [Theory]
    [InlineData(SmbOpenFailureKind.AccessDenied, NTStatus.STATUS_ACCESS_DENIED)]
    [InlineData(SmbOpenFailureKind.AccessDenied, NTStatus.STATUS_SHARING_VIOLATION)]
    [InlineData(SmbOpenFailureKind.ConnectionOrSession, NTStatus.STATUS_IO_TIMEOUT)]
    [InlineData(SmbOpenFailureKind.ConnectionOrSession, NTStatus.STATUS_NETWORK_NAME_DELETED)]
    [InlineData(SmbOpenFailureKind.ConnectionOrSession, NTStatus.STATUS_USER_SESSION_DELETED)]
    [InlineData(SmbOpenFailureKind.Other, NTStatus.STATUS_DATA_ERROR)]
    public void OpenFile_SmbHistoricalFallback_NeverReadsSameNamedFallbackOnNonNotFoundFailures(
        SmbOpenFailureKind failureKind,
        NTStatus status)
    {
        var source = CreateSource22();
        var endpoint = new StorageEndpoint
        {
            Id = 21,
            Host = Source22Host,
            ShareName = Source22Share,
            BasePath = "DataSync/media"
        };
        var media = new MediaFile
        {
            Id = 50001,
            ScanSourceId = 22,
            StorageEndpointId = 21,
            StorageEndpoint = endpoint,
            FilePath = "sharedata/same-name.mkv",
            RelativePath = "sharedata/same-name.mkv"
        };

        var smbCalls = new List<string>();
        var mockSmb = new Mock<ISmbService>();
        mockSmb
            .Setup(s => s.OpenFileWithResult(source, It.IsAny<string>()))
            .Returns((ScanSource _, string p) =>
            {
                smbCalls.Add(p);
                // Even though a same-named readable file exists at share root, non-NotFound primary
                // failures MUST NEVER trigger fallback reads.
                if (string.Equals(p, @"sharedata\same-name.mkv", StringComparison.OrdinalIgnoreCase))
                {
                    return new SmbOpenFileResult(new MemoryStream("WRONG_FALLBACK"u8.ToArray()), SmbOpenFailureKind.None, NTStatus.STATUS_SUCCESS);
                }
                return new SmbOpenFileResult(null, failureKind, status, $"simulated {status}");
            });

        var router = new StorageReadRouter(
            new StorageReadOptions { Mode = StorageReadMode.Smb },
            new TrackingMountProbe(System.IO.Path.GetTempPath()),
            NullLogger<StorageReadRouter>.Instance);

        var result = router.OpenFile(source, media, mockSmb.Object);
        Assert.Null(result);
        Assert.Single(smbCalls, @"media\sharedata\same-name.mkv");
    }

    [Fact]
    public void OpenFile_LocalPrimaryTakesPrecedenceOverSameNamedFallback_AndAccessDeniedNeverReadsLocalFallback()
    {
        using var mountRoot = new TempDir();
        var primaryDir = System.IO.Path.Combine(mountRoot.Path, "media", "sharedata");
        var fallbackDir = System.IO.Path.Combine(mountRoot.Path, "sharedata");
        Directory.CreateDirectory(primaryDir);
        Directory.CreateDirectory(fallbackDir);

        var primaryPath = System.IO.Path.Combine(primaryDir, "same.mkv");
        var fallbackPath = System.IO.Path.Combine(fallbackDir, "same.mkv");
        var primaryBytes = "PRIMARY_CORRECT"u8.ToArray();
        var fallbackBytes = "FALLBACK_WRONG"u8.ToArray();
        File.WriteAllBytes(primaryPath, primaryBytes);
        File.WriteAllBytes(fallbackPath, fallbackBytes);

        var source = CreateSource22();
        var endpoint = new StorageEndpoint
        {
            Id = 21,
            Host = Source22Host,
            ShareName = Source22Share,
            BasePath = "DataSync/media"
        };
        var media = new MediaFile
        {
            Id = 50002,
            ScanSourceId = 22,
            StorageEndpointId = 21,
            StorageEndpoint = endpoint,
            FilePath = "sharedata/same.mkv",
            RelativePath = "sharedata/same.mkv"
        };

        var options = new StorageReadOptions
        {
            Mode = StorageReadMode.Auto,
            LocalMounts = new List<LocalMountMapping> { CreateSource22Mapping(mountRoot.Path, storageEndpointId: 21) }
        };

        // 1. Both primary and fallback exist: must open primary, never fallback.
        var normalRouter = new StorageReadRouter(options, new TrackingMountProbe(mountRoot.Path), NullLogger<StorageReadRouter>.Instance);
        var strictSmb = new Mock<ISmbService>(MockBehavior.Strict);
        using (var opened = normalRouter.OpenFile(source, media, strictSmb.Object)?.Stream)
        {
            Assert.NotNull(opened);
            using var ms = new MemoryStream();
            opened!.CopyTo(ms);
            Assert.Equal(primaryBytes, ms.ToArray());
        }

        // 2. Local primary throws UnauthorizedAccessException: must NOT open local fallback, and SMB AccessDenied must NOT open SMB fallback.
        var localAttemptedPaths = new List<string>();
        var denyingRouter = new StorageReadRouter(
            options,
            new TrackingMountProbe(mountRoot.Path),
            NullLogger<StorageReadRouter>.Instance,
            localStreamFactory: p =>
            {
                localAttemptedPaths.Add(p);
                throw new UnauthorizedAccessException("permission denied on primary");
            });

        var smbCalls = new List<string>();
        var denyingSmb = new Mock<ISmbService>();
        denyingSmb
            .Setup(s => s.OpenFileWithResult(source, It.IsAny<string>()))
            .Returns((ScanSource _, string p) =>
            {
                smbCalls.Add(p);
                return new SmbOpenFileResult(null, SmbOpenFailureKind.AccessDenied, NTStatus.STATUS_ACCESS_DENIED);
            });

        var deniedResult = denyingRouter.OpenFile(source, media, denyingSmb.Object);
        Assert.Null(deniedResult);
        Assert.Single(localAttemptedPaths);
        Assert.EndsWith(System.IO.Path.Combine("media", "sharedata", "same.mkv"), localAttemptedPaths[0]);
        Assert.Single(smbCalls, @"media\sharedata\same.mkv");
    }

    [Fact]
    public void OpenReadSession_SmbHistoricalFallback_OnlyTriggersOnExplicitNotFoundStatus()
    {
        var source = CreateSource22();
        var endpoint = new StorageEndpoint
        {
            Id = 21,
            Host = Source22Host,
            ShareName = Source22Share,
            BasePath = "DataSync/media"
        };
        var media = new MediaFile
        {
            Id = 50003,
            ScanSourceId = 22,
            StorageEndpointId = 21,
            StorageEndpoint = endpoint,
            FilePath = "sharedata/ep01.mkv",
            RelativePath = "sharedata/ep01.mkv"
        };

        var fakeSmb = new FakeSmbService();
        var options = new StorageReadOptions { Mode = StorageReadMode.Smb };

        // Case A: Explicit STATUS_OBJECT_PATH_NOT_FOUND -> fallback allowed & succeeds
        var notFoundCalls = new List<string>();
        var routerNotFound = new StorageReadRouter(
            options,
            new TrackingMountProbe(System.IO.Path.GetTempPath()),
            NullLogger<StorageReadRouter>.Instance,
            smbStreamFactory: (_, path) =>
            {
                notFoundCalls.Add(path);
                if (string.Equals(path, @"sharedata\ep01.mkv", StringComparison.OrdinalIgnoreCase))
                    return new MemoryStream("FALLBACK_OK"u8.ToArray());
                throw new SmbStatusException(NTStatus.STATUS_OBJECT_PATH_NOT_FOUND, "CreateFile");
            });
        using (var session = routerNotFound.OpenReadSession(source, fakeSmb, CancellationToken.None))
        {
            Assert.True(session.EnsureReady("test"));
            var res = session.OpenRead(media);
            Assert.Equal(@"sharedata\ep01.mkv", res.ResolvedPath);
            res.Stream.Dispose();
        }
        Assert.Equal(new[] { @"media\sharedata\ep01.mkv", @"sharedata\ep01.mkv" }, notFoundCalls);

        // Case B: Permission error / Timeout / Generic IOException -> NEVER falls back to same-named file
        Exception[] blockedExceptions =
        {
            new SmbStatusException(NTStatus.STATUS_ACCESS_DENIED, "CreateFile"),
            new SmbStatusException(NTStatus.STATUS_IO_TIMEOUT, "CreateFile"),
            new SmbStatusException(NTStatus.STATUS_NETWORK_NAME_DELETED, "CreateFile"),
            new SmbStatusException(NTStatus.STATUS_USER_SESSION_DELETED, "CreateFile"),
            new IOException("socket reset by peer")
        };

        foreach (var exToThrow in blockedExceptions)
        {
            var calls = new List<string>();
            var routerBlocked = new StorageReadRouter(
                options,
                new TrackingMountProbe(System.IO.Path.GetTempPath()),
                NullLogger<StorageReadRouter>.Instance,
                smbStreamFactory: (_, path) =>
                {
                    calls.Add(path);
                    if (string.Equals(path, @"sharedata\ep01.mkv", StringComparison.OrdinalIgnoreCase))
                        return new MemoryStream("WRONG_FALLBACK"u8.ToArray());
                    throw exToThrow;
                });

            using var session = routerBlocked.OpenReadSession(source, fakeSmb, CancellationToken.None);
            Assert.True(session.EnsureReady("test"));
            var thrown = Assert.Throws(exToThrow.GetType(), () => session.OpenRead(media));
            Assert.Same(exToThrow, thrown);
            Assert.Single(calls, @"media\sharedata\ep01.mkv");
        }
    }

    private sealed class DynamicMountProbe : IMountProbe
    {
        private readonly string _canonicalRoot;
        private readonly Func<bool> _isMounted;
        public int InvalidateCount { get; private set; }

        public DynamicMountProbe(string canonicalRoot, Func<bool> isMounted)
        {
            _canonicalRoot = System.IO.Path.GetFullPath(canonicalRoot);
            _isMounted = isMounted;
        }

        public MountProbeResult CheckMount(string mountRoot, string expectedHost, string expectedShare) =>
            _isMounted()
                ? new MountProbeResult(true, null, _canonicalRoot)
                : new MountProbeResult(false, "mount point '/mnt' is not CIFS/SMB3 (fsType='ext4')", null);

        public void InvalidateMount(string mountRoot, string reason) => InvalidateCount++;
    }

    // ---------------- Helpers ----------------

    private static async Task<(int ExitCode, AudioBackfillService Service)> RunDryRunAsync(
        SqliteTestEnv env,
        FakeSmbService fakeSmb,
        IStorageReadRouter router,
        bool allowLocalRouting,
        List<AudioBackfillFileTrace> traces)
    {
        var run = new AudioBackfillRun(22);
        var opt = new AudioBackfillOptions
        {
            SourceId = 22,
            DryRun = true,
            StateDirectory = env.TempDir.Path
        };
        var journal = new AudioBackfillAttemptStore(opt.AttemptJournalPath);

        var service = new AudioBackfillService(
            opt, run, NullLogger<AudioBackfillService>.Instance,
            env.Db, fakeSmb, env.Source, journal, CancellationToken.None,
            router, allowLocalRouting, traces.Add);

        var exitCode = await service.RunAsync();
        return (exitCode, service);
    }

    private static void AssertParsedMetadata(List<AudioBackfillFileTrace> traces)
    {
        var flac = traces.Single(t => t.MediaId == 1001);
        Assert.False(flac.UsedEndpointPath);
        Assert.Equal("Flac Audio", flac.Codec);
        Assert.Equal(96000, flac.SampleRateHz);
        Assert.Equal(24, flac.BitDepth);
        Assert.Equal(2, flac.Channels);

        var wav = traces.Single(t => t.MediaId == 1002);
        Assert.True(wav.UsedEndpointPath);
        Assert.Equal("PCM Audio", wav.Codec);
        Assert.Equal(44100, wav.SampleRateHz);
        Assert.Equal(16, wav.BitDepth);
        Assert.Equal(2, wav.Channels);
    }

    private static async Task AssertZeroWritesAsync(SqliteTestEnv env)
    {
        env.Db.ChangeTracker.Clear();
        var rows = await env.Db.MediaFiles.AsNoTracking().OrderBy(m => m.Id).ToListAsync();
        Assert.All(rows, r =>
        {
            Assert.Null(r.AudioMetadataCheckedAt);
            Assert.Null(r.AudioCodec);
            Assert.Null(r.SampleRateHz);
            Assert.Null(r.BitDepth);
            Assert.Null(r.Channels);
        });

        var journalPath = Path.Combine(env.TempDir.Path, "attempts-source22.jsonl");
        Assert.False(File.Exists(journalPath), "Dry-run must not write the attempt journal.");
    }

    private static ScanSource CreateSource22() => new()
    {
        Id = 22,
        Name = "DSM918-Media",
        Path = "DataSync/media",
        StorageCredentialId = 1,
        StorageCredential = new StorageCredential
        {
            Id = 1,
            Name = "dsm918",
            Host = Source22Host,
            AuthData = "{\"username\":\"u\",\"password\":\"super-secret\"}"
        }
    };

    private static LocalMountMapping CreateSource22Mapping(string mountRoot, int? storageEndpointId = null) => new()
    {
        ScanSourceId = 22,
        StorageEndpointId = storageEndpointId,
        ExpectedHost = Source22Host,
        ExpectedShare = Source22Share,
        MountRoot = mountRoot,
        SourceBaseDir = Source22BaseDir
    };

    private static void SeedMountFiles(string mountRoot)
    {
        var flacPath = Path.Combine(mountRoot, "media", "Artist", "song.flac");
        var wavPath = Path.Combine(mountRoot, "media", "Album", "track.wav");
        Directory.CreateDirectory(Path.GetDirectoryName(flacPath)!);
        Directory.CreateDirectory(Path.GetDirectoryName(wavPath)!);
        File.WriteAllBytes(flacPath, BuildValidFlacBytes());
        File.WriteAllBytes(wavPath, BuildValidWavBytes());
    }

    private static Stream OpenFakeSmbPayload(string smbPath)
    {
        if (smbPath.EndsWith(".flac", StringComparison.OrdinalIgnoreCase))
            return new MemoryStream(BuildValidFlacBytes());
        if (smbPath.EndsWith(".wav", StringComparison.OrdinalIgnoreCase))
            return new MemoryStream(BuildValidWavBytes());
        throw new FileNotFoundException(smbPath);
    }

    private static byte[] BuildValidFlacBytes()
    {
        var bytes = new byte[128];
        "fLaC"u8.CopyTo(bytes.AsSpan(0, 4));
        bytes[4] = 0x80; // last metadata block, type 0 (STREAMINFO)
        bytes[7] = 34;

        const int sampleRate = 96000;
        const int channels = 2;
        const int bitDepth = 24;
        const long totalSamples = 960_000;
        var o = 8;
        bytes[o + 10] = (byte)(sampleRate >> 12);
        bytes[o + 11] = (byte)((sampleRate >> 4) & 0xFF);
        bytes[o + 12] = (byte)(((sampleRate & 0x0F) << 4) | (((channels - 1) & 0x07) << 1) | (((bitDepth - 1) >> 4) & 0x01));
        bytes[o + 13] = (byte)((((bitDepth - 1) & 0x0F) << 4) | (int)((totalSamples >> 32) & 0x0F));
        bytes[o + 14] = (byte)((totalSamples >> 24) & 0xFF);
        bytes[o + 15] = (byte)((totalSamples >> 16) & 0xFF);
        bytes[o + 16] = (byte)((totalSamples >> 8) & 0xFF);
        bytes[o + 17] = (byte)(totalSamples & 0xFF);
        return bytes;
    }

    private static byte[] BuildValidWavBytes()
    {
        var bytes = new byte[64];
        "RIFF"u8.CopyTo(bytes.AsSpan(0, 4));
        BinaryPrimitives.WriteUInt32LittleEndian(bytes.AsSpan(4, 4), 56);
        "WAVE"u8.CopyTo(bytes.AsSpan(8, 4));
        "fmt "u8.CopyTo(bytes.AsSpan(12, 4));
        BinaryPrimitives.WriteUInt32LittleEndian(bytes.AsSpan(16, 4), 16);
        BinaryPrimitives.WriteUInt16LittleEndian(bytes.AsSpan(20, 2), 1);
        BinaryPrimitives.WriteUInt16LittleEndian(bytes.AsSpan(22, 2), 2);
        BinaryPrimitives.WriteUInt32LittleEndian(bytes.AsSpan(24, 4), 44100);
        BinaryPrimitives.WriteUInt32LittleEndian(bytes.AsSpan(28, 4), 176400);
        BinaryPrimitives.WriteUInt16LittleEndian(bytes.AsSpan(32, 2), 4);
        BinaryPrimitives.WriteUInt16LittleEndian(bytes.AsSpan(34, 2), 16);
        return bytes;
    }

    private static SqliteTestEnv CreateSqliteTestEnv(bool withEndpointRecord)
    {
        var conn = new SqliteConnection("DataSource=:memory:");
        conn.Open();
        var dbOpts = new DbContextOptionsBuilder<AppDbContext>().UseSqlite(conn).Options;
        var db = new AppDbContext(dbOpts);
        db.Database.EnsureCreated();

        var cred = new StorageCredential
        {
            Id = 1,
            Name = "dsm918",
            Host = Source22Host,
            AuthData = "{\"username\":\"u\",\"password\":\"super-secret\"}"
        };
        var source = new ScanSource
        {
            Id = 22,
            Name = "DSM918-Media",
            Path = "DataSync/media",
            StorageCredentialId = 1,
            StorageCredential = cred
        };
        var endpoint = new StorageEndpoint
        {
            Id = 7,
            Name = "DSM918-DataSync",
            Host = Source22Host,
            ShareName = Source22Share,
            BasePath = Source22BaseDir
        };

        db.StorageCredentials.Add(cred);
        db.ScanSources.Add(source);
        db.StorageEndpoints.Add(endpoint);

        // Record 1: Legacy ScanSource record whose FilePath ALREADY starts with "media/"
        db.MediaFiles.Add(new MediaFile
        {
            Id = 1001,
            ScanSourceId = 22,
            FilePath = "media/Artist/song.flac",
            MediaType = "audio"
        });

        if (withEndpointRecord)
        {
            // Record 2: Decoupled StorageEndpoint record with BasePath + RelativePath
            db.MediaFiles.Add(new MediaFile
            {
                Id = 1002,
                ScanSourceId = 22,
                StorageEndpointId = 7,
                RelativePath = "Album/track.wav",
                FilePath = "media/Album/track.wav",
                MediaType = "audio"
            });
        }

        db.SaveChanges();
        db.ChangeTracker.Clear();

        var loadedSource = db.ScanSources.Include(s => s.StorageCredential).Single(s => s.Id == 22);
        return new SqliteTestEnv(conn, db, loadedSource, new TempDir());
    }

    private sealed class SqliteTestEnv : IDisposable
    {
        public SqliteConnection Connection { get; }
        public AppDbContext Db { get; }
        public ScanSource Source { get; }
        public TempDir TempDir { get; }

        public SqliteTestEnv(SqliteConnection connection, AppDbContext db, ScanSource source, TempDir tempDir)
        {
            Connection = connection;
            Db = db;
            Source = source;
            TempDir = tempDir;
        }

        public void Dispose()
        {
            Db.Dispose();
            Connection.Dispose();
            TempDir.Dispose();
        }
    }

    private sealed class TempDir : IDisposable
    {
        public string Path { get; }

        public TempDir()
        {
            Path = System.IO.Path.Combine(System.IO.Path.GetTempPath(), "webmusic-storage-test-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(Path);
        }

        public void Dispose()
        {
            try
            {
                if (Directory.Exists(Path)) Directory.Delete(Path, recursive: true);
            }
            catch { }
        }
    }

    private sealed class TrackingMountProbe : IMountProbe
    {
        private readonly string _canonicalRoot;
        public int InvalidateCount { get; private set; }

        public TrackingMountProbe(string canonicalRoot) => _canonicalRoot = System.IO.Path.GetFullPath(canonicalRoot);

        public MountProbeResult CheckMount(string mountRoot, string expectedHost, string expectedShare) =>
            new(true, null, _canonicalRoot);

        public void InvalidateMount(string mountRoot, string reason) => InvalidateCount++;
    }

    private sealed class FaultInjectingMidReadStream : Stream
    {
        private readonly byte[] _data;
        private readonly int _failAfterBytes;
        private int _pos;
        private int _bytesRead;

        public bool WasDisposed { get; private set; }

        public FaultInjectingMidReadStream(byte[] data, int failAfterBytes)
        {
            _data = data;
            _failAfterBytes = failAfterBytes;
        }

        public override bool CanRead => true;
        public override bool CanSeek => true;
        public override bool CanWrite => false;
        public override long Length => _data.Length;
        public override long Position { get => _pos; set => _pos = (int)value; }

        public override void Flush() { }

        public override int Read(byte[] buffer, int offset, int count)
        {
            if (_bytesRead >= _failAfterBytes)
            {
                throw new IOException("simulated CIFS mid-read stale handle");
            }

            var toCopy = Math.Min(count, Math.Min(_failAfterBytes - _bytesRead, _data.Length - _pos));
            if (toCopy <= 0) return 0;

            Buffer.BlockCopy(_data, _pos, buffer, offset, toCopy);
            _pos += toCopy;
            _bytesRead += toCopy;
            return toCopy;
        }

        public override long Seek(long offset, SeekOrigin origin)
        {
            _pos = origin switch
            {
                SeekOrigin.Begin => (int)offset,
                SeekOrigin.Current => _pos + (int)offset,
                SeekOrigin.End => _data.Length + (int)offset,
                _ => _pos
            };
            return _pos;
        }

        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

        protected override void Dispose(bool disposing)
        {
            WasDisposed = true;
            base.Dispose(disposing);
        }
    }

    [Fact]
    public void ParseStorageLocation_ExtractsShareName_ForRelativeRootAndSubpathSources()
    {
        var (h1, s1, b1) = ScannerService.ParseStorageLocation("PT", "10.67.89.18");
        Assert.Equal("10.67.89.18", h1);
        Assert.Equal("PT", s1);
        Assert.Equal("", b1);

        var (h2, s2, b2) = ScannerService.ParseStorageLocation("PT/pter", "10.67.89.18");
        Assert.Equal("10.67.89.18", h2);
        Assert.Equal("PT", s2);
        Assert.Equal("pter", b2);

        var (h3, s3, b3) = ScannerService.ParseStorageLocation("smb://10.67.89.18/DataSync/media", "fallback");
        Assert.Equal("10.67.89.18", h3);
        Assert.Equal("DataSync", s3);
        Assert.Equal("media", b3);
    }

    [Fact]
    public void TryResolveSmbPath_AllowsLegacyEmptyShareName_WhenBasePathLeadingSegmentMatchesSourceShare()
    {
        var cred = new StorageCredential { Id = 1, Name = "HomeNAS", Host = "10.67.89.18", AuthData = "{}" };
        var source = new ScanSource { Id = 24, Name = "PT-Home", Path = "PT", StorageCredentialId = 1, StorageCredential = cred };
        var ep = new StorageEndpoint { Id = 23, Name = "PT-Home", Host = "10.67.89.18", ShareName = "", BasePath = "PT" };
        var media = new MediaFile
        {
            Id = 272242,
            ScanSourceId = 24,
            StorageEndpointId = 23,
            StorageEndpoint = ep,
            FilePath = "default/Antihero/ep07.mkv",
            RelativePath = "default/Antihero/ep07.mkv"
        };

        var ok = StoragePathMapper.TryResolveSmbPath(source, media, out var smbPath, out var usedEp, out var err);
        Assert.True(ok, err);
        Assert.True(usedEp);
        Assert.Equal(@"default\Antihero\ep07.mkv", smbPath);

        var idOk = StoragePathMapper.TryResolveTargetIdentity(source, media, out var identity, out var idErr);
        Assert.True(idOk, idErr);
        Assert.Equal("PT", identity!.Share);
        Assert.Equal("default/Antihero/ep07.mkv", identity!.ShareRelativePath);
    }

    [Fact]
    public void TryResolveSmbPath_StillRejects_CrossShareAndCompletelyEmptyEndpoint()
    {
        var cred = new StorageCredential { Id = 1, Name = "HomeNAS", Host = "10.67.89.18", AuthData = "{}" };
        var source = new ScanSource { Id = 24, Name = "PT-Home", Path = "PT", StorageCredentialId = 1, StorageCredential = cred };

        var wrongShareEp = new StorageEndpoint { Id = 99, Host = "10.67.89.18", ShareName = "", BasePath = "DataSync/media" };
        var wrongMedia = new MediaFile { Id = 1, ScanSourceId = 24, StorageEndpoint = wrongShareEp, RelativePath = "a.mkv" };
        Assert.False(StoragePathMapper.TryResolveSmbPath(source, wrongMedia, out _, out _, out var mismatchErr));
        Assert.Contains("mismatch", mismatchErr, StringComparison.OrdinalIgnoreCase);

        var emptyEp = new StorageEndpoint { Id = 100, Host = "10.67.89.18", ShareName = "", BasePath = "" };
        var emptyMedia = new MediaFile { Id = 2, ScanSourceId = 24, StorageEndpoint = emptyEp, RelativePath = "a.mkv" };
        Assert.False(StoragePathMapper.TryResolveSmbPath(source, emptyMedia, out _, out _, out var missingErr));
        Assert.Contains("missing host or share", missingErr, StringComparison.OrdinalIgnoreCase);
    }

    private sealed class FakeSmbService : ISmbService
    {
        public int ConnectCount { get; private set; }
        public Func<bool>? OnConnect { get; set; }
        public Func<ScanSource, string, Stream?>? OnOpenFile { get; set; }
        public Func<ScanSource, string, IEnumerable<string>>? OnListFiles { get; set; }
        public Func<StorageCredential, string, List<BrowsableItem>>? OnListContents { get; set; }

        public bool Connect(ScanSource source, out ISMBClient client, out SMB2FileStore fileStore)
        {
            ConnectCount++;
            client = new SMB2Client();
            fileStore = (SMB2FileStore)System.Runtime.CompilerServices.RuntimeHelpers.GetUninitializedObject(typeof(SMB2FileStore));
            return OnConnect?.Invoke() ?? true;
        }

        public bool Connect(StorageCredential? credential, string shareName, out ISMBClient client, out SMB2FileStore fileStore)
            => Connect((ScanSource)null!, out client, out fileStore);

        public void Disconnect(ISMBClient client) { }
        public IEnumerable<string> ListFiles(ScanSource source, string relativePath) =>
            OnListFiles?.Invoke(source, relativePath) ?? Array.Empty<string>();
        public List<BrowsableItem> ListContents(StorageCredential credential, string path) =>
            OnListContents?.Invoke(credential, path) ?? new List<BrowsableItem>();
        public Stream? OpenFile(ScanSource source, string filePath) =>
            OnOpenFile?.Invoke(source, filePath);
        public Stream? OpenWriteFile(ScanSource source, string filePath) => null;
        public bool CreateDirectory(ScanSource source, string dirPath) => false;
        public bool Delete(ScanSource source, string path, bool isDirectory) => false;
        public bool TestCredentials(StorageCredential credential) => true;
    }
}
