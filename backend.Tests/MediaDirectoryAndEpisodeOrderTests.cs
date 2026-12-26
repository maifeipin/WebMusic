using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Security.Claims;
using System.Text.Json;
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

public class MediaDirectoryAndEpisodeOrderTests
{
    private static (AppDbContext db, MediaController controller, DirectoryEpisodeOrderCache cache) CreateSetup(
        int userId = 1,
        string role = "User")
    {
        var options = new DbContextOptionsBuilder<AppDbContext>()
            .UseSqlite($"Data Source=file:{Guid.NewGuid():N}?mode=memory&cache=shared")
            .Options;
        var db = new AppDbContext(options);
        db.Database.OpenConnection();
        db.Database.EnsureCreated();

        var dataService = new DataManagementService(db, NullLogger<DataManagementService>.Instance);
        var pathResolver = new PathResolver();
        var mockSmb = new Mock<ISmbService>();
        var mockShare = new Mock<IShareAccessService>();
        var cache = new DirectoryEpisodeOrderCache(new MemoryCache(new MemoryCacheOptions()));

        var controller = new MediaController(
            db,
            mockSmb.Object,
            pathResolver,
            dataService,
            mockShare.Object,
            episodeOrderCache: cache)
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

        return (db, controller, cache);
    }

    private static JsonElement SerializeOk(IActionResult result)
    {
        var ok = Assert.IsType<OkObjectResult>(result);
        var json = JsonSerializer.Serialize(ok.Value);
        using var doc = JsonDocument.Parse(json);
        return doc.RootElement.Clone();
    }

    [Fact]
    public void PathResolver_EnforcesSegmentBoundary_MoviesDoesNotMatchMovies2()
    {
        var resolver = new PathResolver();
        var sources = new[]
        {
            new ScanSource { Id = 1, Name = "Movies", Path = "DataSync/Movies" },
            new ScanSource { Id = 2, Name = "Movies2", Path = "DataSync/Movies2" }
        };

        var res = resolver.ResolveFrontendToDbPath("DataSync/Movies2/Action", sources);
        Assert.Equal(2, res.MatchedSource?.Id);
        Assert.Equal("Movies2/Action", res.DbPath);

        // Even when only "DataSync/Movies" exists, "DataSync/Movies2/Action" must NOT bind to source 1
        var onlyOne = new[] { sources[0] };
        var resNoMatch = resolver.ResolveFrontendToDbPath("DataSync/Movies2/Action", onlyOne);
        Assert.Null(resNoMatch.MatchedSource);
        Assert.Equal("DataSync/Movies2/Action", resNoMatch.DbPath);
    }

    [Fact]
    public void VideoEpisodeNaturalComparer_HandlesChineseSeasonsAndMatchesAndroidCases()
    {
        // Chinese seasons must sort numerically, NOT by UTF-16 code point order
        var seasons = new[]
        {
            "超级飞侠第十季", "超级飞侠第二季", "超级飞侠第一季",
            "超级飞侠第十一季", "超级飞侠第四季", "超级飞侠第三季",
            "超级飞侠第九季", "超级飞侠第二十季", "超级飞侠第十二季"
        };
        var sortedSeasons = seasons.OrderBy(s => s, Comparer<string>.Create(VideoEpisodeNaturalComparer.CompareNatural)).ToList();
        Assert.Equal(
            new[]
            {
                "超级飞侠第一季", "超级飞侠第二季", "超级飞侠第三季", "超级飞侠第四季",
                "超级飞侠第九季", "超级飞侠第十季", "超级飞侠第十一季", "超级飞侠第十二季", "超级飞侠第二十季"
            },
            sortedSeasons);

        // Mixed Arabic + Chinese season labels: 第一季 < 第2季 < 第十季
        var mixed = new[] { "第十季", "第2季", "第一季" }
            .OrderBy(s => s, Comparer<string>.Create(VideoEpisodeNaturalComparer.CompareNatural))
            .ToList();
        Assert.Equal(new[] { "第一季", "第2季", "第十季" }, mixed);

        // Recursive multi-season order: 第一季 1..10 -> 第二季 1..2 -> 第十季 1
        var multiSeason = new List<VideoEpisodeNaturalComparer.SortableVideoRecord>
        {
            new(5, "Videos/超级飞侠/第十季/第01集.mp4", "Videos/超级飞侠/第十季", "第01集"),
            new(4, "Videos/超级飞侠/第二季/第02集.mp4", "Videos/超级飞侠/第二季", "第02集"),
            new(3, "Videos/超级飞侠/第二季/第01集.mp4", "Videos/超级飞侠/第二季", "第01集"),
            new(2, "Videos/超级飞侠/第一季/第10集.mp4", "Videos/超级飞侠/第一季", "第10集"),
            new(1, "Videos/超级飞侠/第一季/第02集.mp4", "Videos/超级飞侠/第一季", "第02集"),
            new(0, "Videos/超级飞侠/第一季/第01集.mp4", "Videos/超级飞侠/第一季", "第01集")
        };
        multiSeason.Sort(VideoEpisodeNaturalComparer.ComparePathThenEpisodes);
        Assert.Equal(new[] { 0, 1, 2, 3, 4, 5 }, multiSeason.Select(x => x.Id).ToArray());

        // Android parity cases: S01E06 / S02_01 / 1x01
        var sList = new List<VideoEpisodeNaturalComparer.SortableVideoRecord>
        {
            new(21, "pter/Aerial.China.S02_01.2160p.H265.ts", "pter", "Aerial.China.S02_01"),
            new(16, "pter/Aerial.China.S01E06.2160p.H265.ts", "pter", "Aerial.China.S01E06"),
            new(11, "pter/Aerial.China.1x01.2160p.H265.ts", "pter", "Aerial.China.1x01")
        };
        sList.Sort(VideoEpisodeNaturalComparer.CompareEpisodes);
        Assert.Equal(new[] { 11, 16, 21 }, sList.Select(x => x.Id).ToArray());

        // Android parity: 冰河世纪 1..4 with 1280高清 & 上/中/下
        var parts = new List<VideoEpisodeNaturalComparer.SortableVideoRecord>
        {
            new(3, "nas/神秘松果（下）_1080p.mp4", "nas", "神秘松果（下）"),
            new(2, "nas/神秘松果（中）_1080p.mp4", "nas", "神秘松果（中）"),
            new(1, "nas/神秘松果（上）_1080p.mp4", "nas", "神秘松果（上）"),
            new(0, "nas/01真假相亲_1080p.mp4", "nas", "01真假相亲")
        };
        parts.Sort(VideoEpisodeNaturalComparer.CompareEpisodes);
        Assert.Equal(new[] { 0, 1, 2, 3 }, parts.Select(x => x.Id).ToArray());
    }

    [Fact]
    public async Task TwoNasSourcesWithSameFolderName_KeepPhysicalReplicasIsolated_WhileGlobalDedupes()
    {
        var (db, controller, _) = CreateSetup();
        await using (db)
        {
            var epHome = new StorageEndpoint { Id = 1, Name = "HomeNas", Host = "10.0.0.1", ShareName = "Media", Priority = 1, IsOnline = true };
            var epBackup = new StorageEndpoint { Id = 2, Name = "BackupNas", Host = "10.0.0.2", ShareName = "Media", Priority = 100, IsOnline = true };
            db.StorageEndpoints.AddRange(epHome, epBackup);

            var srcHome = new ScanSource { Id = 1, Name = "家庭NAS", Path = "Media/Videos" };
            var srcBackup = new ScanSource { Id = 2, Name = "备用NAS", Path = "Media/Videos" };
            var srcMusicOnly = new ScanSource { Id = 3, Name = "纯音乐NAS", Path = "Music" };
            db.ScanSources.AddRange(srcHome, srcBackup, srcMusicOnly);

            var item = new MediaItem { Id = 500, CanonicalTitle = "动画第01集", MediaType = "Video" };
            db.MediaItems.Add(item);

            db.MediaFiles.AddRange(
                // Same logical MediaItem replicated on Home NAS & Backup NAS inside identical folder "Videos/动画片"
                new MediaFile
                {
                    Id = 10, ScanSourceId = 1, StorageEndpointId = 1, MediaItemId = 500,
                    FilePath = "Videos/动画片/第01集.mp4", ParentPath = "Videos/动画片",
                    Title = "第01集", Duration = TimeSpan.FromMinutes(24), FileStatus = "Online"
                },
                new MediaFile
                {
                    Id = 11, ScanSourceId = 1, StorageEndpointId = 1,
                    FilePath = "Videos/动画片/第02集.mp4", ParentPath = "Videos/动画片",
                    Title = "第02集", Duration = TimeSpan.FromMinutes(24), FileStatus = "Online"
                },
                // Soft-deleted video on Home NAS: must NOT appear in counts or listings
                new MediaFile
                {
                    Id = 12, ScanSourceId = 1, StorageEndpointId = 1,
                    FilePath = "Videos/动画片/已删除.mp4", ParentPath = "Videos/动画片",
                    Title = "已删除", IsDeleted = true, FileStatus = "Online"
                },
                // Backup NAS replica + unique file (distinct physical FilePath under same folder name)
                new MediaFile
                {
                    Id = 20, ScanSourceId = 2, StorageEndpointId = 2, MediaItemId = 500,
                    FilePath = "smb://backup/Media/Videos/动画片/第01集.mp4", ParentPath = "Videos/动画片",
                    Title = "第01集", Duration = TimeSpan.FromMinutes(24), FileStatus = "Online"
                },
                // Audio-only source & audio inside video folder: must NOT leak into video directory
                new MediaFile
                {
                    Id = 30, ScanSourceId = 3,
                    FilePath = "Pop/song1.flac", ParentPath = "Pop",
                    Title = "Song 1", Duration = TimeSpan.FromMinutes(4), FileStatus = "Online"
                },
                new MediaFile
                {
                    Id = 31, ScanSourceId = 1,
                    FilePath = "Videos/动画片/bgm.mp3", ParentPath = "Videos/动画片",
                    Title = "BGM", Duration = TimeSpan.FromMinutes(3), FileStatus = "Online"
                }
            );
            await db.SaveChangesAsync();

            // 1. Global video list deduplicates logical item 500 -> returns Id 10 (HomeNas priority 1) + Id 11 (total 2)
            var globalRes = SerializeOk((await controller.GetFiles(mediaType: "video")).Result!);
            Assert.Equal(2, globalRes.GetProperty("total").GetInt32());
            var globalIds = globalRes.GetProperty("files").EnumerateArray().Select(f => f.GetProperty("Id").GetInt32()).ToList();
            Assert.Contains(10, globalIds);
            Assert.Contains(11, globalIds);
            Assert.DoesNotContain(20, globalIds);

            // 2. Video root directory hides pure-audio source 3 and excludes soft-deleted + audio from counts
            var rootDir = SerializeOk(await controller.GetDirectory(path: "", mediaType: "video"));
            var rootItems = rootDir.EnumerateArray().ToList();
            Assert.Equal(2, rootItems.Count);
            Assert.Equal(2, rootItems.First(x => x.GetProperty("SourceId").GetInt32() == 1).GetProperty("Count").GetInt32());
            Assert.Equal(1, rootItems.First(x => x.GetProperty("SourceId").GetInt32() == 2).GetProperty("Count").GetInt32());

            // 3. Backup NAS physical directory MUST retain its real replica (Id 20) and NOT pull Home NAS files
            var backupFiles = SerializeOk((await controller.GetFiles(
                sourceId: 2, path: "Videos/动画片", mediaType: "video", sortBy: "episode")).Result!);
            Assert.Equal(1, backupFiles.GetProperty("total").GetInt32());
            Assert.Equal(20, backupFiles.GetProperty("files")[0].GetProperty("Id").GetInt32());

            // 4. Home NAS physical directory sees exactly its 2 non-deleted videos (10, 11)
            var homeFiles = SerializeOk((await controller.GetFiles(
                sourceId: 1, path: "Videos/动画片", mediaType: "video", sortBy: "episode")).Result!);
            Assert.Equal(2, homeFiles.GetProperty("total").GetInt32());
            Assert.Equal(new[] { 10, 11 }, homeFiles.GetProperty("files").EnumerateArray().Select(f => f.GetProperty("Id").GetInt32()).ToArray());

            // 5. Legacy Web call (no mediaType, no sourceId) keeps compatibility and still excludes soft-deleted
            var legacyRoot = SerializeOk(await controller.GetDirectory(path: ""));
            Assert.Equal(3, legacyRoot.GetArrayLength());
            Assert.Equal(3, legacyRoot.EnumerateArray().First(x => x.GetProperty("SourceId").GetInt32() == 1).GetProperty("Count").GetInt32());
        }
    }

    [Fact]
    public async Task InvalidOrUnauthorizedSourceOrPath_NeverFallsBackToFullLibrary()
    {
        var (db, controller, _) = CreateSetup(userId: 1, role: "User");
        await using (db)
        {
            db.Users.AddRange(
                new User { Id = 1, Username = "alice", PasswordHash = "x" },
                new User { Id = 99, Username = "bob", PasswordHash = "x" }
            );
            db.ScanSources.AddRange(
                new ScanSource { Id = 1, Name = "Public", Path = "Media", UserId = null },
                new ScanSource { Id = 2, Name = "OtherPrivate", Path = "Private", UserId = 99 }
            );
            db.MediaFiles.AddRange(
                new MediaFile { Id = 1, ScanSourceId = 1, FilePath = "Show/E01.mp4", ParentPath = "Show", Title = "E01" },
                new MediaFile { Id = 2, ScanSourceId = 2, FilePath = "Secret/E01.mp4", ParentPath = "Secret", Title = "Secret" }
            );
            await db.SaveChangesAsync();

            // Non-existent sourceId -> empty, NEVER returns Id 1
            var missingSrcFiles = SerializeOk((await controller.GetFiles(sourceId: 999, mediaType: "video")).Result!);
            Assert.Equal(0, missingSrcFiles.GetProperty("total").GetInt32());

            var missingSrcDir = SerializeOk(await controller.GetDirectory(sourceId: 999, mediaType: "video"));
            Assert.Equal(0, missingSrcDir.GetArrayLength());

            var missingSrcPlaylist = SerializeOk(await controller.GetDirectoryPlaylist(sourceId: 999, path: "Show", mediaType: "video"));
            Assert.Equal(0, missingSrcPlaylist.GetProperty("total").GetInt32());

            // Unauthorized private sourceId -> 403 Forbid across all directory endpoints
            Assert.IsType<ForbidResult>((await controller.GetFiles(sourceId: 2, mediaType: "video")).Result);
            Assert.IsType<ForbidResult>(await controller.GetDirectory(sourceId: 2, mediaType: "video"));
            Assert.IsType<ForbidResult>(await controller.GetDirectoryPlaylist(sourceId: 2, path: "Secret", mediaType: "video"));
            Assert.IsType<ForbidResult>((await controller.GetDirectoryIds(sourceId: 2, path: "Secret", mediaType: "video")).Result);

            // Unmatched non-existent path -> empty, NEVER full library
            var badPath = SerializeOk((await controller.GetFiles(sourceId: 1, path: "NoSuchDir", mediaType: "video")).Result!);
            Assert.Equal(0, badPath.GetProperty("total").GetInt32());

            // Traversal attempt -> 400 BadRequest
            Assert.IsType<BadRequestObjectResult>((await controller.GetFiles(sourceId: 1, path: "../Secret", mediaType: "video")).Result);
            Assert.IsType<BadRequestObjectResult>(await controller.GetDirectory(sourceId: 1, path: "../Secret", mediaType: "video"));
        }
    }

    [Fact]
    public async Task LargeDirectory_EpisodeOrder_Pagination_Locate300_CacheHit_AndPerformance()
    {
        var (db, controller, cache) = CreateSetup();
        await using (db)
        {
            db.ScanSources.Add(new ScanSource { Id = 1, Name = "KidsNAS", Path = "PT" });

            // Insert 2,000 episodes in reverse/scrambled order to exercise sorting, pagination, cache, and performance
            const int totalEpisodes = 2000;
            var batch = new List<MediaFile>(totalEpisodes);
            for (var ep = totalEpisodes; ep >= 1; ep--)
            {
                batch.Add(new MediaFile
                {
                    Id = ep, // ID equals true episode number for easy assertion
                    ScanSourceId = 1,
                    FilePath = $"Anime/LongShow/LongShow 第{ep}集.mp4",
                    ParentPath = "Anime/LongShow",
                    Title = $"LongShow 第{ep}集",
                    Duration = TimeSpan.FromMinutes(12),
                    SizeBytes = 120_000_000,
                    Width = 1920,
                    Height = 1080,
                    VideoCodec = "h264"
                });
            }
            db.MediaFiles.AddRange(batch);
            await db.SaveChangesAsync();

            var sw = Stopwatch.StartNew();

            // Page 1 (pageSize=40): Episode 2 must come before Episode 10 (cross-page stability!)
            var page1 = SerializeOk((await controller.GetFiles(
                page: 1, pageSize: 40, sourceId: 1, path: "Anime/LongShow", mediaType: "video", sortBy: "episode")).Result!);
            sw.Stop();

            Assert.Equal(totalEpisodes, page1.GetProperty("total").GetInt32());
            var p1Ids = page1.GetProperty("files").EnumerateArray().Select(f => f.GetProperty("Id").GetInt32()).ToList();
            Assert.Equal(Enumerable.Range(1, 40).ToList(), p1Ids);
            Assert.Equal(1, cache.ComputeCount);
            Assert.True(sw.ElapsedMilliseconds < 2000, $"2,000-episode directory sort took {sw.ElapsedMilliseconds}ms");

            // Page 2 must hit cache (ComputeCount stays 1!)
            var page2 = SerializeOk((await controller.GetFiles(
                page: 2, pageSize: 40, sourceId: 1, path: "Anime/LongShow", mediaType: "video", sortBy: "episode")).Result!);
            Assert.Equal(Enumerable.Range(41, 40).ToList(), page2.GetProperty("files").EnumerateArray().Select(f => f.GetProperty("Id").GetInt32()).ToList());
            Assert.Equal(1, cache.ComputeCount);

            // Locate Episode #300 directly without loading pages 1..7 -> resolves to page 8 (index 299), still hitting cache!
            var locate300 = SerializeOk((await controller.GetFiles(
                page: 1, pageSize: 40, sourceId: 1, path: "Anime/LongShow", mediaType: "video", sortBy: "episode", locateMediaId: 300)).Result!);
            Assert.Equal(8, locate300.GetProperty("page").GetInt32());
            Assert.Equal(299, locate300.GetProperty("locatedIndex").GetInt32());
            var p8Ids = locate300.GetProperty("files").EnumerateArray().Select(f => f.GetProperty("Id").GetInt32()).ToList();
            Assert.Equal(Enumerable.Range(281, 40).ToList(), p8Ids);
            Assert.Contains(300, p8Ids);
            Assert.Equal(1, cache.ComputeCount);

            // Complete directory playlist returns ALL 2,000 items (no 200 cap!) in exact episode order
            var playlist = SerializeOk(await controller.GetDirectoryPlaylist(
                sourceId: 1, path: "Anime/LongShow", recursive: false, mediaType: "video"));
            Assert.Equal(totalEpisodes, playlist.GetProperty("total").GetInt32());
            var plItems = playlist.GetProperty("items").EnumerateArray().Select(x => x.GetProperty("Id").GetInt32()).ToList();
            Assert.Equal(1, plItems.First());
            Assert.Equal(totalEpisodes, plItems.Last());
            Assert.Equal(300, plItems[299]);
        }
    }

    [Fact]
    public async Task RecursiveMultiSeasonDirectory_OrdersSeasonsNaturallyAcrossPagesAndPlaylist()
    {
        var (db, controller, _) = CreateSetup();
        await using (db)
        {
            db.ScanSources.Add(new ScanSource { Id = 1, Name = "KidsNAS", Path = "PT" });
            db.MediaFiles.AddRange(
                new MediaFile { Id = 1, ScanSourceId = 1, FilePath = "超级飞侠/第十季/第01集.mp4", ParentPath = "超级飞侠/第十季", Title = "第01集" },
                new MediaFile { Id = 2, ScanSourceId = 1, FilePath = "超级飞侠/第二季/第02集.mp4", ParentPath = "超级飞侠/第二季", Title = "第02集" },
                new MediaFile { Id = 3, ScanSourceId = 1, FilePath = "超级飞侠/第二季/第01集.mp4", ParentPath = "超级飞侠/第二季", Title = "第01集" },
                new MediaFile { Id = 4, ScanSourceId = 1, FilePath = "超级飞侠/第一季/第10集.mp4", ParentPath = "超级飞侠/第一季", Title = "第10集" },
                new MediaFile { Id = 5, ScanSourceId = 1, FilePath = "超级飞侠/第一季/第02集.mp4", ParentPath = "超级飞侠/第一季", Title = "第02集" },
                new MediaFile { Id = 6, ScanSourceId = 1, FilePath = "超级飞侠/第一季/第01集.mp4", ParentPath = "超级飞侠/第一季", Title = "第01集" }
            );
            await db.SaveChangesAsync();

            // Subfolder list in GetDirectory must be ordered 第一季 < 第二季 < 第十季
            var dirFolders = SerializeOk(await controller.GetDirectory(sourceId: 1, path: "超级飞侠", mediaType: "video", foldersOnly: true));
            var folderNames = dirFolders.EnumerateArray().Select(x => x.GetProperty("Name").GetString()).ToList();
            Assert.Equal(new[] { "第一季", "第二季", "第十季" }, folderNames);

            // Recursive playlist must keep season grouping: 第一季(6,5,4) -> 第二季(3,2) -> 第十季(1)
            var playlist = SerializeOk(await controller.GetDirectoryPlaylist(
                sourceId: 1, path: "超级飞侠", recursive: true, mediaType: "video"));
            var ids = playlist.GetProperty("items").EnumerateArray().Select(x => x.GetProperty("Id").GetInt32()).ToArray();
            Assert.Equal(new[] { 6, 5, 4, 3, 2, 1 }, ids);

            // Cross-page recursive GetFiles (pageSize=2) preserves exact same order
            var rPage1 = SerializeOk((await controller.GetFiles(
                page: 1, pageSize: 2, sourceId: 1, path: "超级飞侠", recursive: true, mediaType: "video", sortBy: "path_episode")).Result!);
            var rPage2 = SerializeOk((await controller.GetFiles(
                page: 2, pageSize: 2, sourceId: 1, path: "超级飞侠", recursive: true, mediaType: "video", sortBy: "path_episode")).Result!);
            var rPage3 = SerializeOk((await controller.GetFiles(
                page: 3, pageSize: 2, sourceId: 1, path: "超级飞侠", recursive: true, mediaType: "video", sortBy: "path_episode")).Result!);

            var combined = rPage1.GetProperty("files").EnumerateArray()
                .Concat(rPage2.GetProperty("files").EnumerateArray())
                .Concat(rPage3.GetProperty("files").EnumerateArray())
                .Select(x => x.GetProperty("Id").GetInt32())
                .ToArray();
            Assert.Equal(new[] { 6, 5, 4, 3, 2, 1 }, combined);
        }
    }

    [Fact]
    public async Task DirectoryOrder_DescendingSort_MatchesAcrossFilesAndPlaylistAndCachesIndependently()
    {
        var (db, controller, cache) = CreateSetup();
        await using (db)
        {
            db.ScanSources.Add(new ScanSource { Id = 1, Name = "KidsNAS", Path = "PT" });
            for (var ep = 1; ep <= 10; ep++)
            {
                db.MediaFiles.Add(new MediaFile
                {
                    Id = ep,
                    ScanSourceId = 1,
                    FilePath = $"超级飞侠/第十季/第{ep}集.mp4",
                    ParentPath = "超级飞侠/第十季",
                    Title = $"第{ep}集",
                    Duration = TimeSpan.FromMinutes(12)
                });
            }
            await db.SaveChangesAsync();

            // 1. 正序请求（建立 asc 缓存）
            var ascFiles = SerializeOk((await controller.GetFiles(
                page: 1, pageSize: 10, sourceId: 1, path: "超级飞侠/第十季",
                mediaType: "video", sortBy: "episode", sortDirection: "asc")).Result!);
            var ascIds = ascFiles.GetProperty("files").EnumerateArray().Select(f => f.GetProperty("Id").GetInt32()).ToArray();
            Assert.Equal(Enumerable.Range(1, 10).ToArray(), ascIds);
            Assert.Equal(1, cache.ComputeCount);

            // 2. 倒序分页与倒序完整选集必须完全一致（10..1），且独立于 asc 缓存
            var descPage1 = SerializeOk((await controller.GetFiles(
                page: 1, pageSize: 4, sourceId: 1, path: "超级飞侠/第十季",
                mediaType: "video", sortBy: "episode", sortDirection: "desc")).Result!);
            var descPage2 = SerializeOk((await controller.GetFiles(
                page: 2, pageSize: 4, sourceId: 1, path: "超级飞侠/第十季",
                mediaType: "video", sortBy: "episode", sortDirection: "desc")).Result!);
            var descPage3 = SerializeOk((await controller.GetFiles(
                page: 3, pageSize: 4, sourceId: 1, path: "超级飞侠/第十季",
                mediaType: "video", sortBy: "episode", sortDirection: "desc")).Result!);

            var pagedDescIds = descPage1.GetProperty("files").EnumerateArray()
                .Concat(descPage2.GetProperty("files").EnumerateArray())
                .Concat(descPage3.GetProperty("files").EnumerateArray())
                .Select(f => f.GetProperty("Id").GetInt32())
                .ToArray();
            var expectedDesc = Enumerable.Range(1, 10).Reverse().ToArray();
            Assert.Equal(expectedDesc, pagedDescIds);
            // asc 与 desc 独立缓存，desc 翻页 2/3 均命中缓存
            Assert.Equal(2, cache.ComputeCount);

            var descPlaylist = SerializeOk(await controller.GetDirectoryPlaylist(
                sourceId: 1, path: "超级飞侠/第十季", recursive: false,
                mediaType: "video", sortBy: "episode", sortDirection: "desc"));
            var playlistDescIds = descPlaylist.GetProperty("items").EnumerateArray()
                .Select(x => x.GetProperty("Id").GetInt32())
                .ToArray();
            Assert.Equal(expectedDesc, playlistDescIds);
            Assert.Equal(3, cache.ComputeCount);

            // 再次请求同一倒序选集命中 playlist 缓存（不重复排序）
            var descPlaylistCached = SerializeOk(await controller.GetDirectoryPlaylist(
                sourceId: 1, path: "超级飞侠/第十季", recursive: false,
                mediaType: "video", sortBy: "episode", sortDirection: "desc"));
            Assert.Equal(expectedDesc, descPlaylistCached.GetProperty("items").EnumerateArray().Select(x => x.GetProperty("Id").GetInt32()).ToArray());
            Assert.Equal(3, cache.ComputeCount);
        }
    }

    [Fact]
    public async Task MixedHistoricalParentPathPrefixesUnderSameSource_ConsistentAcrossAllFourEndpointsAndLegacyWeb()
    {
        var (db, controller, _) = CreateSetup();
        await using (db)
        {
            // 模拟真实生产场景：ScanSource 22 Path="DataSync/media"，库内并存 sharedata/...、media/... 与根直属视频
            db.ScanSources.Add(new ScanSource { Id = 22, Name = "DSM918-Media", Path = "DataSync/media" });
            db.MediaFiles.AddRange(
                // sharedata 历史前缀（3 部视频 + 1 部已软删）
                new MediaFile { Id = 101, ScanSourceId = 22, FilePath = "sharedata/MOVIE/Hot/Show.S01E01.mkv", ParentPath = "sharedata/MOVIE/Hot", Title = "Show E01", Duration = TimeSpan.FromMinutes(45) },
                new MediaFile { Id = 102, ScanSourceId = 22, FilePath = "sharedata/MOVIE/Hot/Show.S01E02.mkv", ParentPath = "sharedata/MOVIE/Hot", Title = "Show E02", Duration = TimeSpan.FromMinutes(45) },
                new MediaFile { Id = 103, ScanSourceId = 22, FilePath = "sharedata/MOVIE/Hot/Show.S01E03.mkv", ParentPath = "sharedata/MOVIE/Hot", Title = "Show E03", Duration = TimeSpan.FromMinutes(45) },
                new MediaFile { Id = 104, ScanSourceId = 22, FilePath = "sharedata/MOVIE/Hot/Deleted.mkv", ParentPath = "sharedata/MOVIE/Hot", Title = "Deleted", IsDeleted = true },
                // media 前缀（2 部视频 + 1 首音频）
                new MediaFile { Id = 201, ScanSourceId = 22, FilePath = "media/video/mv/MV01.mp4", ParentPath = "media/video/mv", Title = "MV 01", Duration = TimeSpan.FromMinutes(4) },
                new MediaFile { Id = 202, ScanSourceId = 22, FilePath = "media/video/mv/MV02.mp4", ParentPath = "media/video/mv", Title = "MV 02", Duration = TimeSpan.FromMinutes(4) },
                new MediaFile { Id = 203, ScanSourceId = 22, FilePath = "media/music/song.flac", ParentPath = "media/music", Title = "Song", Duration = TimeSpan.FromMinutes(4) },
                // 扫描源根目录直属视频（1 部）
                new MediaFile { Id = 301, ScanSourceId = 22, FilePath = "root_demo.mp4", ParentPath = "", Title = "Root Demo", Duration = TimeSpan.FromMinutes(10) }
            );
            await db.SaveChangesAsync();

            // 1. 根目录源列表：源 22 总计 6 部视频（3 + 2 + 1），DbPath 为 ""，Path 仍保留 "DataSync/media" 供旧 Web 兼容
            var roots = SerializeOk(await controller.GetDirectory(path: "", mediaType: "video", foldersOnly: true));
            Assert.Equal(1, roots.GetArrayLength());
            var srcNode = roots[0];
            Assert.Equal(22, srcNode.GetProperty("SourceId").GetInt32());
            Assert.Equal(6, srcNode.GetProperty("Count").GetInt32());
            Assert.Equal("", srcNode.GetProperty("DbPath").GetString());
            Assert.Equal("DataSync/media", srcNode.GetProperty("Path").GetString());

            // 2. 扫描源根目录（sourceId=22, path=""）四个接口一致性验证：子目录计数之和(2+3) + 根直属视频数(1) == 源总数(6)
            var rootFolders = SerializeOk(await controller.GetDirectory(sourceId: 22, path: "", mediaType: "video", foldersOnly: true));
            var folderCounts = rootFolders.EnumerateArray().ToDictionary(
                x => x.GetProperty("Name").GetString()!,
                x => x.GetProperty("Count").GetInt32());
            Assert.Equal(2, folderCounts.Count);
            Assert.Equal(2, folderCounts["media"]);
            Assert.Equal(3, folderCounts["sharedata"]);

            var rootDirectFiles = SerializeOk((await controller.GetFiles(sourceId: 22, path: "", recursive: false, mediaType: "video", sortBy: "episode")).Result!);
            Assert.Equal(1, rootDirectFiles.GetProperty("total").GetInt32());
            Assert.Equal(301, rootDirectFiles.GetProperty("files")[0].GetProperty("Id").GetInt32());
            Assert.Equal(6, folderCounts.Values.Sum() + rootDirectFiles.GetProperty("total").GetInt32());

            var rootRecursiveFiles = SerializeOk((await controller.GetFiles(sourceId: 22, path: "", recursive: true, mediaType: "video", sortBy: "path_episode")).Result!);
            Assert.Equal(6, rootRecursiveFiles.GetProperty("total").GetInt32());

            var rootDirectPlaylist = SerializeOk(await controller.GetDirectoryPlaylist(sourceId: 22, path: "", recursive: false, mediaType: "video"));
            Assert.Equal(1, rootDirectPlaylist.GetProperty("total").GetInt32());
            var rootRecursivePlaylist = SerializeOk(await controller.GetDirectoryPlaylist(sourceId: 22, path: "", recursive: true, mediaType: "video"));
            Assert.Equal(6, rootRecursivePlaylist.GetProperty("total").GetInt32());

            var rootDirectIds = SerializeOk((await controller.GetDirectoryIds(sourceId: 22, path: "", recursive: false, mediaType: "video")).Result!);
            Assert.Equal(new[] { 301 }, rootDirectIds.EnumerateArray().Select(x => x.GetInt32()).ToArray());
            var rootRecursiveIds = SerializeOk((await controller.GetDirectoryIds(sourceId: 22, path: "", recursive: true, mediaType: "video")).Result!);
            Assert.Equal(6, rootRecursiveIds.GetArrayLength());

            // 3. sharedata 与 media 两棵子树均可正常进入、搜索、拿选集与目录 ID
            var sharedataFolders = SerializeOk(await controller.GetDirectory(sourceId: 22, path: "sharedata", mediaType: "video", foldersOnly: true));
            Assert.Equal("MOVIE", sharedataFolders[0].GetProperty("Name").GetString());
            Assert.Equal(3, sharedataFolders[0].GetProperty("Count").GetInt32());

            var sharedataSearch = SerializeOk((await controller.GetFiles(sourceId: 22, path: "sharedata", recursive: true, search: "E02", mediaType: "video", sortBy: "path_episode")).Result!);
            Assert.Equal(1, sharedataSearch.GetProperty("total").GetInt32());
            Assert.Equal(102, sharedataSearch.GetProperty("files")[0].GetProperty("Id").GetInt32());

            var sharedataPlaylist = SerializeOk(await controller.GetDirectoryPlaylist(sourceId: 22, path: "sharedata/MOVIE/Hot", recursive: false, mediaType: "video"));
            Assert.Equal(new[] { 101, 102, 103 }, sharedataPlaylist.GetProperty("items").EnumerateArray().Select(x => x.GetProperty("Id").GetInt32()).ToArray());

            var sharedataIds = SerializeOk((await controller.GetDirectoryIds(sourceId: 22, path: "sharedata", recursive: true, mediaType: "video", sortBy: "path_episode")).Result!);
            Assert.Equal(new[] { 101, 102, 103 }, sharedataIds.EnumerateArray().Select(x => x.GetInt32()).ToArray());

            var mediaPlaylist = SerializeOk(await controller.GetDirectoryPlaylist(sourceId: 22, path: "media/video/mv", recursive: false, mediaType: "video"));
            Assert.Equal(new[] { 201, 202 }, mediaPlaylist.GetProperty("items").EnumerateArray().Select(x => x.GetProperty("Id").GetInt32()).ToArray());

            var mediaIds = SerializeOk((await controller.GetDirectoryIds(sourceId: 22, path: "media", recursive: true, mediaType: "video", sortBy: "path_episode")).Result!);
            Assert.Equal(new[] { 201, 202 }, mediaIds.EnumerateArray().Select(x => x.GetInt32()).ToArray());

            // 4. 旧 Web 路径兼容性验证（不传 sourceId，沿用 node.Path = "DataSync/media"）
            var legacyWebDir = SerializeOk(await controller.GetDirectory(path: "DataSync/media"));
            var legacyNames = legacyWebDir.EnumerateArray().Select(x => x.GetProperty("Name").GetString()).OrderBy(x => x).ToArray();
            Assert.Equal(new[] { "music", "video" }, legacyNames);
        }
    }
}
