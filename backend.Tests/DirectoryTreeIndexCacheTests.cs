using System;
using System.Collections.Generic;
using System.Linq;
using System.Security.Claims;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Caching.Memory;
using Microsoft.Extensions.Logging.Abstractions;
using Moq;
using WebMusic.Backend.Controllers;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

public class DirectoryTreeIndexCacheTests
{
    private static MediaController CreateController(
        AppDbContext db,
        DirectoryTreeIndexCache treeCache,
        int userId = 1,
        string role = "User")
    {
        var dataService = new DataManagementService(db, NullLogger<DataManagementService>.Instance);
        var pathResolver = new PathResolver();
        var mockSmb = new Mock<ISmbService>();
        var mockShare = new Mock<IShareAccessService>();
        var epCache = new DirectoryEpisodeOrderCache(new MemoryCache(new MemoryCacheOptions()));

        return new MediaController(
            db,
            mockSmb.Object,
            pathResolver,
            dataService,
            mockShare.Object,
            episodeOrderCache: epCache,
            directoryTreeCache: treeCache)
        {
            ControllerContext = new ControllerContext
            {
                HttpContext = new DefaultHttpContext
                {
                    User = new ClaimsPrincipal(new ClaimsIdentity(new[]
                    {
                        new Claim("sub", userId.ToString()),
                        new Claim(ClaimTypes.Role, role)
                    }, "mock"))
                }
            }
        };
    }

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

    private static JsonElement SerializeOk(IActionResult result)
    {
        var ok = Assert.IsType<OkObjectResult>(result);
        var json = JsonSerializer.Serialize(ok.Value);
        using var doc = JsonDocument.Parse(json);
        return doc.RootElement.Clone();
    }

    [Fact]
    public async Task TenConcurrentRequests_ForSameSource_BuildDirectoryTreeOnlyOnce()
    {
        var cache = new DirectoryTreeIndexCache(new PathResolver());
        var started = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var release = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var loaderCalls = 0;

        Task<IReadOnlyList<SourceParentPathCountRow>> Loader()
        {
            return Task.Run<IReadOnlyList<SourceParentPathCountRow>>(async () =>
            {
                Interlocked.Increment(ref loaderCalls);
                started.TrySetResult(true);
                await release.Task;
                return new[]
                {
                    new SourceParentPathCountRow("sharedata/MOVIE/Hot", 10, 10, 0),
                    new SourceParentPathCountRow("media/music/pop", 20, 0, 20)
                };
            });
        }

        var tasks = Enumerable.Range(0, 10)
            .Select(_ => cache.GetOrBuildSourceTreeAsync(22, forceRefresh: false, Loader))
            .ToArray();

        await started.Task.WaitAsync(TimeSpan.FromSeconds(5));
        release.SetResult(true);

        var snapshots = await Task.WhenAll(tasks);
        Assert.Equal(1, loaderCalls);
        Assert.Equal(1, cache.GetSourceBuildCount(22));
        Assert.All(snapshots, snap =>
        {
            Assert.Equal(30, snap.GetRootProjection("all").Count);
            Assert.Equal(10, snap.GetRootProjection("video").Count);
            Assert.Equal(20, snap.GetRootProjection("audio").Count);
        });
    }

    [Fact]
    public async Task DifferentSources_BuildConcurrentlyWithoutBlockingEachOther()
    {
        var cache = new DirectoryTreeIndexCache(new PathResolver());
        var bothEntered = new CountdownEvent(2);
        var release = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);

        async Task<IReadOnlyList<SourceParentPathCountRow>> SlowLoader(int sourceId)
        {
            bothEntered.Signal();
            await release.Task;
            return new[] { new SourceParentPathCountRow($"dir_{sourceId}", 5, 5, 0) };
        }

        var t1 = cache.GetOrBuildSourceTreeAsync(22, forceRefresh: false, () => SlowLoader(22));
        var t2 = cache.GetOrBuildSourceTreeAsync(23, forceRefresh: false, () => SlowLoader(23));

        Assert.True(bothEntered.Wait(TimeSpan.FromSeconds(5)), "Source 22 and 23 must build concurrently.");
        release.SetResult(true);

        var results = await Task.WhenAll(t1, t2);
        Assert.Equal(22, results[0].SourceId);
        Assert.Equal(23, results[1].SourceId);
        Assert.Equal(1, cache.GetSourceBuildCount(22));
        Assert.Equal(1, cache.GetSourceBuildCount(23));
    }

    [Fact]
    public async Task InvalidationDuringInFlightBuild_PreventsStaleResultFromOverwritingCache()
    {
        var cache = new DirectoryTreeIndexCache(new PathResolver());
        var staleStarted = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var releaseStale = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);

        var staleTask = cache.GetOrBuildSourceTreeAsync(22, forceRefresh: false, async () =>
        {
            staleStarted.TrySetResult(true);
            await releaseStale.Task;
            return new[] { new SourceParentPathCountRow("old_dir", 1, 1, 0) };
        });

        await staleStarted.Task.WaitAsync(TimeSpan.FromSeconds(5));

        // Invalidate while stale build is still running
        cache.InvalidateSource(22);

        // Fresh build runs and caches the new state
        var fresh = await cache.GetOrBuildSourceTreeAsync(22, forceRefresh: false, () =>
            Task.FromResult<IReadOnlyList<SourceParentPathCountRow>>(new[]
            {
                new SourceParentPathCountRow("new_dir", 99, 99, 0)
            }));
        Assert.Equal(99, fresh.GetRootProjection("all").Count);

        // Now complete the stale build; it MUST NOT overwrite the fresh cached snapshot
        releaseStale.SetResult(true);
        await staleTask;

        var cachedAfter = await cache.GetOrBuildSourceTreeAsync(22, forceRefresh: false, () =>
            throw new InvalidOperationException("Cache should still hold the fresh snapshot."));
        Assert.Equal(99, cachedAfter.GetRootProjection("all").Count);
        Assert.Single(cachedAfter.GetChildFolders("", "all"));
        Assert.Equal("new_dir", cachedAfter.GetChildFolders("", "all")[0].Name);
    }

    [Fact]
    public async Task ConcurrentForceRefresh_CoalescesIntoSingleFreshBuild()
    {
        var cache = new DirectoryTreeIndexCache(new PathResolver());
        await cache.GetOrBuildSourceTreeAsync(22, forceRefresh: false, () =>
            Task.FromResult<IReadOnlyList<SourceParentPathCountRow>>(new[]
            {
                new SourceParentPathCountRow("v1", 1, 1, 0)
            }));
        Assert.Equal(1, cache.GetSourceBuildCount(22));

        var refreshStarted = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var releaseRefresh = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var refreshCalls = 0;

        Task<IReadOnlyList<SourceParentPathCountRow>> RefreshLoader() => Task.Run<IReadOnlyList<SourceParentPathCountRow>>(async () =>
        {
            Interlocked.Increment(ref refreshCalls);
            refreshStarted.TrySetResult(true);
            await releaseRefresh.Task;
            return new[] { new SourceParentPathCountRow("v2", 7, 7, 0) };
        });

        var tasks = Enumerable.Range(0, 6)
            .Select(_ => cache.GetOrBuildSourceTreeAsync(22, forceRefresh: true, RefreshLoader))
            .ToArray();

        await refreshStarted.Task.WaitAsync(TimeSpan.FromSeconds(5));
        releaseRefresh.SetResult(true);

        var snapshots = await Task.WhenAll(tasks);
        Assert.Equal(1, refreshCalls);
        Assert.Equal(2, cache.GetSourceBuildCount(22));
        Assert.All(snapshots, s => Assert.Equal(7, s.GetRootProjection("all").Count));
    }

    [Fact]
    public async Task RevokingSourcePermissionAfterCacheWarm_ImmediatelyReturnsForbid()
    {
        using var db = CreateSqliteDb();
        var cache = new DirectoryTreeIndexCache(new PathResolver());

        var src = new ScanSource { Id = 22, Name = "SharedNas", Path = "DataSync/media", UserId = null };
        db.Users.Add(new User { Id = 99, Username = "owner99", PasswordHash = "x" });
        db.ScanSources.Add(src);
        db.MediaFiles.Add(new MediaFile
        {
            Id = 1, ScanSourceId = 22, FilePath = "sharedata/MOVIE/a.mp4", ParentPath = "sharedata/MOVIE", Title = "A"
        });
        await db.SaveChangesAsync();

        var userController = CreateController(db, cache, userId: 10, role: "User");

        // Warm cache while source is public
        var warm = SerializeOk(await userController.GetDirectory(path: "", sourceId: 22, mediaType: "all", foldersOnly: true));
        Assert.Single(warm.EnumerateArray());
        Assert.Equal(1, cache.GetSourceBuildCount(22));

        // Revoke access by assigning source exclusively to user 99 WITHOUT clearing cache
        src.UserId = 99;
        await db.SaveChangesAsync();

        // Cached source MUST still be blocked with 403 Forbid immediately
        var forbidden = await userController.GetDirectory(path: "", sourceId: 22, mediaType: "all", foldersOnly: true);
        Assert.IsType<ForbidResult>(forbidden);
    }

    [Fact]
    public async Task GetDirectory_ExposesTreeMetadata_RespectsMixedFilters_AndPreservesMultiPrefixRoot()
    {
        using var db = CreateSqliteDb();
        var cache = new DirectoryTreeIndexCache(new PathResolver());

        db.Users.Add(new User { Id = 1, Username = "admin", PasswordHash = "x" });
        db.ScanSources.AddRange(
            new ScanSource { Id = 19, Name = "mp3", Path = "demo_music/mp3", UserId = 1 },
            new ScanSource { Id = 22, Name = "DSM918-Media", Path = "DataSync/media", UserId = 1 },
            new ScanSource { Id = 23, Name = "DSM918-PT-Pter", Path = "PT/pter", UserId = 1 }
        );

        db.MediaFiles.AddRange(
            new MediaFile { Id = 1, ScanSourceId = 19, FilePath = "mp3/s1.mp3", ParentPath = "mp3", Title = "S1" },
            // Multi-prefix under source 22: sharedata/ + media/ (including mixed audio+video folder)
            new MediaFile { Id = 2, ScanSourceId = 22, FilePath = "sharedata/MOVIE/a.mp4", ParentPath = "sharedata/MOVIE", Title = "Movie A" },
            new MediaFile { Id = 3, ScanSourceId = 22, FilePath = "media/music/mix/mv1.mp4", ParentPath = "media/music/mix", Title = "MV 1" },
            new MediaFile { Id = 4, ScanSourceId = 22, FilePath = "media/music/mix/song1.flac", ParentPath = "media/music/mix", Title = "Song 1" },
            new MediaFile { Id = 5, ScanSourceId = 22, FilePath = "media/music/pure_audio/s2.mp3", ParentPath = "media/music/pure_audio", Title = "Song 2" },
            new MediaFile { Id = 6, ScanSourceId = 22, FilePath = "media/music/mix/deleted.mp4", ParentPath = "media/music/mix", Title = "Deleted", IsDeleted = true },
            new MediaFile { Id = 7, ScanSourceId = 23, FilePath = "pter/ep1.mkv", ParentPath = "pter", Title = "EP1" },
            new MediaFile { Id = 8, ScanSourceId = 23, FilePath = "pter/sub/ep2.mkv", ParentPath = "pter/sub", Title = "EP2" }
        );
        await db.SaveChangesAsync();

        var controller = CreateController(db, cache, userId: 1, role: "Admin");

        // 1. mediaType=all root returns all 3 authorized sources with accurate split counts
        var allRoots = SerializeOk(await controller.GetDirectory(path: "", mediaType: "all", foldersOnly: true));
        Assert.Equal(3, allRoots.GetArrayLength());
        var dsmRoot = allRoots.EnumerateArray().Single(x => x.GetProperty("SourceId").GetInt32() == 22);
        Assert.Equal(4, dsmRoot.GetProperty("Count").GetInt32()); // soft-deleted excluded
        Assert.Equal(2, dsmRoot.GetProperty("VideoCount").GetInt32());
        Assert.Equal(2, dsmRoot.GetProperty("AudioCount").GetInt32());
        Assert.True(dsmRoot.GetProperty("HasSubfolders").GetBoolean());
        Assert.Equal(2, dsmRoot.GetProperty("SubfolderCount").GetInt32()); // media & sharedata

        // 2. sourceId=22, path="" returns both sharedata and media (historic multi-prefix preserved)
        var dsmL1 = SerializeOk(await controller.GetDirectory(path: "", sourceId: 22, mediaType: "all", foldersOnly: true));
        var l1Names = dsmL1.EnumerateArray().Select(x => x.GetProperty("Name").GetString()).ToList();
        Assert.Contains("media", l1Names);
        Assert.Contains("sharedata", l1Names);

        // 3. Under media/music in mediaType=video mode, only 'mix' (1 video) appears; 'pure_audio' is hidden and mix has HasSubfolders=false
        var musicVideoSubs = SerializeOk(await controller.GetDirectory(path: "media/music", sourceId: 22, mediaType: "video", foldersOnly: true));
        var mixNode = Assert.Single(musicVideoSubs.EnumerateArray());
        Assert.Equal("mix", mixNode.GetProperty("Name").GetString());
        Assert.Equal(1, mixNode.GetProperty("Count").GetInt32());
        Assert.Equal(1, mixNode.GetProperty("DirectFileCount").GetInt32());
        Assert.Equal(1, mixNode.GetProperty("VideoCount").GetInt32());
        Assert.Equal(1, mixNode.GetProperty("AudioCount").GetInt32());
        Assert.False(mixNode.GetProperty("HasSubfolders").GetBoolean());

        // 4. sourceId=23, path="pter" reports direct file count = 1 alongside 1 subfolder ('sub')
        var pterRoot = SerializeOk(await controller.GetDirectory(path: "", sourceId: 23, mediaType: "video", foldersOnly: true));
        var pterNode = Assert.Single(pterRoot.EnumerateArray());
        Assert.Equal(2, pterNode.GetProperty("Count").GetInt32());
        Assert.Equal(1, pterNode.GetProperty("DirectFileCount").GetInt32());
        Assert.Equal(1, pterNode.GetProperty("SubfolderCount").GetInt32());
        Assert.True(pterNode.GetProperty("HasSubfolders").GetBoolean());
    }

    [Fact]
    public async Task GetFiles_TitleSortLocateMediaId_StrictlyPreservesOrderForAscDescEmptyDuplicateAndOutOfScope()
    {
        using var db = CreateSqliteDb();
        var cache = new DirectoryTreeIndexCache(new PathResolver());

        db.Users.Add(new User { Id = 1, Username = "admin", PasswordHash = "x" });
        db.ScanSources.Add(new ScanSource { Id = 22, Name = "DSM918-Media", Path = "DataSync/media", UserId = 1 });
        db.MediaFiles.AddRange(
            new MediaFile { Id = 10, ScanSourceId = 22, FilePath = "media/mix/01.mp3", ParentPath = "media/mix", Title = "" },
            new MediaFile { Id = 11, ScanSourceId = 22, FilePath = "media/mix/02.mp3", ParentPath = "media/mix", Title = "Alpha" },
            new MediaFile { Id = 12, ScanSourceId = 22, FilePath = "media/mix/03.mp4", ParentPath = "media/mix", Title = "Beta" },
            new MediaFile { Id = 13, ScanSourceId = 22, FilePath = "media/mix/04.mp3", ParentPath = "media/mix", Title = "Beta" }, // duplicate title
            new MediaFile { Id = 14, ScanSourceId = 22, FilePath = "media/mix/05.mp3", ParentPath = "media/mix", Title = "Gamma" },
            new MediaFile { Id = 15, ScanSourceId = 22, FilePath = "media/mix/06.mp3", ParentPath = "media/mix", Title = "Delta", IsDeleted = true },
            new MediaFile { Id = 16, ScanSourceId = 22, FilePath = "media/other/07.mp3", ParentPath = "media/other", Title = "OtherDir" }
        );
        await db.SaveChangesAsync();

        var controller = CreateController(db, cache, userId: 1, role: "Admin");

        // 1. Ascending title sort with mediaType=all, pageSize=2:
        // Order: ""(10), "Alpha"(11) [page 1] | "Beta"(12), "Beta"(13) [page 2] | "Gamma"(14) [page 3]
        var locateDupAsc = SerializeOk((await controller.GetFiles(
            page: 1, pageSize: 2, sourceId: 22, path: "media/mix", mediaType: "all",
            sortBy: "title", sortDirection: "asc", locateMediaId: 13)).Result!);
        Assert.Equal(5, locateDupAsc.GetProperty("total").GetInt32());
        Assert.Equal(2, locateDupAsc.GetProperty("page").GetInt32());
        Assert.Equal(3, locateDupAsc.GetProperty("locatedIndex").GetInt32());
        var page2Ids = locateDupAsc.GetProperty("files").EnumerateArray().Select(f => f.GetProperty("Id").GetInt32()).ToArray();
        Assert.Equal(new[] { 12, 13 }, page2Ids);

        // 2. Descending title sort with pageSize=2:
        // Order: "Gamma"(14), "Beta"(12) [page 1] | "Beta"(13), "Alpha"(11) [page 2] | ""(10) [page 3]
        // Note: ThenBy(m => m.Id) puts 12 before 13 even in desc title order -> strictly matches list order!
        var locateEmptyDesc = SerializeOk((await controller.GetFiles(
            page: 1, pageSize: 2, sourceId: 22, path: "media/mix", mediaType: "all",
            sortBy: "title", sortDirection: "desc", locateMediaId: 10)).Result!);
        Assert.Equal(3, locateEmptyDesc.GetProperty("page").GetInt32());
        Assert.Equal(4, locateEmptyDesc.GetProperty("locatedIndex").GetInt32());
        Assert.Equal(10, locateEmptyDesc.GetProperty("files")[0].GetProperty("Id").GetInt32());

        // 3. Soft-deleted file (15) MUST NOT mis-locate any other file
        var locateDeleted = SerializeOk((await controller.GetFiles(
            page: 1, pageSize: 2, sourceId: 22, path: "media/mix", mediaType: "all",
            sortBy: "title", sortDirection: "asc", locateMediaId: 15)).Result!);
        Assert.Equal(JsonValueKind.Null, locateDeleted.GetProperty("locatedIndex").ValueKind);
        Assert.Equal(1, locateDeleted.GetProperty("page").GetInt32());

        // 4. File in another directory (16) MUST NOT mis-locate
        var locateOtherDir = SerializeOk((await controller.GetFiles(
            page: 1, pageSize: 2, sourceId: 22, path: "media/mix", mediaType: "all",
            sortBy: "title", sortDirection: "asc", locateMediaId: 16)).Result!);
        Assert.Equal(JsonValueKind.Null, locateOtherDir.GetProperty("locatedIndex").ValueKind);

        // 5. Video file (12) under mediaType=audio filter MUST NOT mis-locate
        var locateWrongMediaType = SerializeOk((await controller.GetFiles(
            page: 1, pageSize: 2, sourceId: 22, path: "media/mix", mediaType: "audio",
            sortBy: "title", sortDirection: "asc", locateMediaId: 12)).Result!);
        Assert.Equal(JsonValueKind.Null, locateWrongMediaType.GetProperty("locatedIndex").ValueKind);

        // 6. GetDirectoryPlaylist with sortBy=title & sortDirection=desc matches exact title desc order
        var playlistDesc = SerializeOk(await controller.GetDirectoryPlaylist(
            sourceId: 22, path: "media/mix", recursive: false, mediaType: "all",
            sortBy: "title", sortDirection: "desc"));
        var plIds = playlistDesc.GetProperty("items").EnumerateArray().Select(i => i.GetProperty("Id").GetInt32()).ToArray();
        Assert.Equal(new[] { 14, 12, 13, 11, 10 }, plIds);
    }
}
