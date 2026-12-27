using System.Net;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

public class VideoWorkMetadataIntegrationTests
{
    private static async Task<(SqliteConnection Conn, AppDbContext Db)> CreateDbAsync()
    {
        var conn = new SqliteConnection("Data Source=:memory:");
        await conn.OpenAsync();
        var db = new AppDbContext(new DbContextOptionsBuilder<AppDbContext>().UseSqlite(conn).Options);
        await db.Database.EnsureCreatedAsync();
        db.Users.Add(new User { Id = 1, Username = "admin", PasswordHash = "x", Role = "Admin", IsAdmin = true });
        await db.SaveChangesAsync();
        return (conn, db);
    }

    [Fact]
    public async Task BindAndSync_PersistsRatingsExternalIdsArtworks_RespectsManualLock_AndSetsDegradedTtl()
    {
        var (conn, db) = await CreateDbAsync();
        await using var _ = conn;
        await using var __ = db;

        var fakeGateway = new FakeGatewayClient
        {
            NextMetadata = new GatewayMetadataResponse
            {
                WorkType = "movie",
                MediaType = "movie",
                Title = "星际穿越",
                OriginalTitle = "Interstellar",
                ReleaseYear = 2014,
                RuntimeMinutes = 169,
                Genres = new() { "科幻", "剧情" },
                ExternalIds = new GatewayExternalIdsDto { ImdbId = "tt0816692", TmdbId = 157336, DoubanId = "1889243" },
                Ratings = new()
                {
                    new() { Provider = "imdb", Score = 8.7, VoteCount = 2_651_562 },
                    new() { Provider = "tmdb", Score = 8.5, VoteCount = 42_422 }
                },
                Artworks = new()
                {
                    new() { ImageType = "poster", Source = "tmdb", Url = "https://image.tmdb.org/t/p/original/poster.jpg" },
                    new() { ImageType = "backdrop", Source = "tmdb", Url = "https://image.tmdb.org/t/p/original/backdrop.jpg" }
                },
                Meta = new GatewayMetaEnvelope { Degraded = true, FailedProviders = new() { "douban" } }
            }
        };

        var svc = new VideoWorkMetadataService(db, fakeGateway, NullLogger<VideoWorkMetadataService>.Instance);

        // 1) Initial degraded sync sets 24h refresh horizon and stores artworks/ratings/externalIds
        var work = await svc.BindAndSyncFromGatewayAsync(
            existingWorkId: null, imdbId: "tt0816692", tmdbId: null, doubanId: null, mediaType: "movie",
            seasonNumber: null, mediaFileIds: null, isManualLock: true, matchedBy: "admin", matchMethod: "manual_bind", confidence: 1.0);

        Assert.True(work.Id > 0);
        Assert.Equal("星际穿越", work.Title);
        Assert.True(work.IsManualLocked);
        Assert.True(work.IsDegradedMetadata);
        Assert.InRange((work.MetadataRefreshAfter!.Value - work.LastMetadataSyncAt!.Value).TotalHours, 23.9, 24.1);
        Assert.Equal(8.7, work.ImdbScore);
        Assert.Equal(8.5, work.TmdbScore);
        Assert.Equal(3, work.ExternalIds.Count);
        Assert.Equal(2, await db.MediaArtworkAssets.CountAsync(a => a.OwnerKey == $"work:{work.Id}"));

        // 2) Automated non-manual re-sync MUST NOT overwrite Title of a manual-locked work,
        //    but CAN refresh ratings and extend TTL to 30 days once non-degraded!
        fakeGateway.NextMetadata = new GatewayMetadataResponse
        {
            WorkType = "movie",
            MediaType = "movie",
            Title = "Wrong Automated Title",
            ExternalIds = new GatewayExternalIdsDto { ImdbId = "tt0816692", TmdbId = 157336, DoubanId = "1889243" },
            Ratings = new()
            {
                new() { Provider = "douban", Score = 9.4, VoteCount = 2_000_000 },
                new() { Provider = "imdb", Score = 8.7, VoteCount = 2_651_562 },
                new() { Provider = "tmdb", Score = 8.5, VoteCount = 42_422 }
            },
            Meta = new GatewayMetaEnvelope { Degraded = false }
        };

        var updated = await svc.BindAndSyncFromGatewayAsync(
            existingWorkId: work.Id, imdbId: "tt0816692", tmdbId: null, doubanId: null, mediaType: "movie",
            seasonNumber: null, mediaFileIds: null, isManualLock: false, matchedBy: "system", matchMethod: "auto_refresh", confidence: 0.9);

        Assert.Equal("星际穿越", updated.Title);
        Assert.False(updated.IsDegradedMetadata);
        Assert.InRange((updated.MetadataRefreshAfter!.Value - updated.LastMetadataSyncAt!.Value).TotalDays, 29.9, 30.1);
        Assert.Equal(9.4, updated.DoubanScore);
        Assert.NotNull(updated.CompositeScore);

        // 3) Batch rating refresh updates ratings independently without calling GetVideoMetadataAsync
        fakeGateway.BatchResult = new GatewayBatchRatingResponse
        {
            Items = new()
            {
                new()
                {
                    Key = work.Id.ToString(),
                    Ratings = new() { new() { Provider = "imdb", Score = 8.8, VoteCount = 2_700_000 } }
                }
            }
        };
        var refreshedCount = await svc.RefreshRatingsBatchAsync(new[] { work.Id });
        Assert.Equal(1, refreshedCount);
        Assert.Equal(8.8, (await db.VideoWorks.AsNoTracking().FirstAsync(w => w.Id == work.Id)).ImdbScore);
    }

    [Fact]
    public async Task MetadataGatewayClient_RequiresMediaTypeWhenTmdbIdSupplied()
    {
        var client = new MetadataGatewayClient(
            new HttpClient(),
            Options.Create(new MetadataGatewayOptions { BaseUrl = "http://127.0.0.1:8095" }),
            NullLogger<MetadataGatewayClient>.Instance);

        var ex = await Assert.ThrowsAsync<MetadataGatewayException>(() =>
            client.GetVideoMetadataAsync(tmdbId: 157336, mediaType: null));
        Assert.Equal(HttpStatusCode.BadRequest, ex.StatusCode);
        Assert.Equal("INVALID_PARAMETER", ex.ErrorCode);
    }

    [Fact]
    public async Task ImportBatch_LinksMultiVersionMovieAndTvSeasonsWithDerivedTags()
    {
        var (conn, db) = await CreateDbAsync();
        await using var _ = conn;
        await using var __ = db;

        var src = new ScanSource { Id = 22, Name = "DSM918-Media", Path = "/mnt/media", UserId = 1 };
        db.ScanSources.Add(src);
        db.MediaFiles.AddRange(
            new MediaFile
            {
                Id = 101,
                ScanSourceId = 22,
                FilePath = "sharedata/MOVIE/Matrix/The.Matrix.1999.2160p.DV.HEVC.mkv",
                FileHash = "hash101",
                ParentPath = "sharedata/MOVIE/Matrix",
                Title = "The Matrix",
                Width = 3840,
                Height = 2160,
                VideoCodec = "hevc",
                SizeBytes = 32L * 1024 * 1024 * 1024,
                MediaType = "video"
            },
            new MediaFile
            {
                Id = 102,
                ScanSourceId = 22,
                FilePath = "sharedata/MOVIE/Matrix/The.Matrix.1999.1080p.x264.mkv",
                FileHash = "hash102",
                ParentPath = "sharedata/MOVIE/Matrix",
                Title = "The Matrix",
                Width = 1920,
                Height = 1080,
                VideoCodec = "h264",
                SizeBytes = 10L * 1024 * 1024 * 1024,
                MediaType = "video"
            },
            new MediaFile
            {
                Id = 201,
                ScanSourceId = 22,
                FilePath = "hdsky/Breaking.Bad/Season 2/Breaking.Bad.S02E03.1080p.mkv",
                FileHash = "hash201",
                ParentPath = "hdsky/Breaking.Bad/Season 2",
                Title = "Bit by a Dead Bee",
                Width = 1920,
                Height = 1080,
                VideoCodec = "h264",
                SizeBytes = 2L * 1024 * 1024 * 1024,
                MediaType = "video"
            });
        await db.SaveChangesAsync();

        var fakeGateway = new FakeGatewayClient();
        var svc = new VideoWorkMetadataService(db, fakeGateway, NullLogger<VideoWorkMetadataService>.Instance);

        // Movie multi-version import
        fakeGateway.NextMetadata = new GatewayMetadataResponse
        {
            WorkType = "movie",
            MediaType = "movie",
            Title = "黑客帝国",
            ExternalIds = new GatewayExternalIdsDto { ImdbId = "tt0133093", TmdbId = 603 },
            Ratings = new() { new() { Provider = "imdb", Score = 8.7, VoteCount = 2_000_000 } }
        };
        var movieRes = await svc.ImportBatchAsync(new[]
        {
            new VideoWorkImportItem(Title: "The Matrix", ImdbId: "tt0133093", TmdbId: 603, MediaType: "movie", MediaFileIds: new() { 101, 102 })
        }, dryRun: false, delayMs: 0);

        Assert.Equal(1, movieRes.Succeeded);
        Assert.Equal(2, movieRes.TotalLinkedFiles);
        var movieLinks = await db.VideoWorkFileLinks.Where(l => l.VideoWorkId == movieRes.Items[0].WorkId).OrderBy(l => l.MediaFileId).ToListAsync();
        Assert.Equal("4K", movieLinks[0].ResolutionTag);
        Assert.Equal("DV", movieLinks[0].HdrTag);
        Assert.Contains("HEVC", movieLinks[0].VersionLabel);
        Assert.Equal("1080P", movieLinks[1].ResolutionTag);
        Assert.Null(movieLinks[1].HdrTag);

        // TV season & episode parsing
        fakeGateway.NextMetadata = new GatewayMetadataResponse
        {
            WorkType = "tv",
            MediaType = "tv",
            Title = "绝命毒师",
            ExternalIds = new GatewayExternalIdsDto { ImdbId = "tt0903747", TmdbId = 1396 },
            Ratings = new() { new() { Provider = "imdb", Score = 9.5, VoteCount = 2_300_000 } }
        };
        var tvRes = await svc.ImportBatchAsync(new[]
        {
            new VideoWorkImportItem(Title: "Breaking Bad", ImdbId: "tt0903747", TmdbId: 1396, MediaType: "tv", WorkType: "tv", MediaFileIds: new() { 201 }),
            new VideoWorkImportItem(Title: "Skipped Item")
        }, dryRun: false, delayMs: 0);

        Assert.Equal(1, tvRes.Succeeded);
        Assert.Equal(1, tvRes.Skipped);
        var tvWorkId = tvRes.Items[0].WorkId!.Value;
        var season = await db.VideoWorkSeasons.SingleAsync(s => s.VideoWorkId == tvWorkId);
        Assert.Equal(2, season.SeasonNumber);
        var tvLink = await db.VideoWorkFileLinks.SingleAsync(l => l.VideoWorkId == tvWorkId);
        Assert.Equal(season.Id, tvLink.SeasonId);
        Assert.Equal(3, tvLink.EpisodeStart);
    }

    [Fact]
    public async Task VideoWorksController_SupportsGenreAliasFilter_Facets_AndNonEmptyShelves()
    {
        var (conn, db) = await CreateDbAsync();
        await using var _ = conn;
        await using var __ = db;

        db.VideoWorks.AddRange(
            new VideoWork
            {
                Id = 1,
                WorkType = "movie",
                Title = "星际穿越",
                SortTitle = "星际穿越",
                ReleaseYear = 2014,
                GenresJson = "[\"科幻\",\"剧情\"]",
                ImdbScore = 8.7,
                ImdbVotes = 50000,
                CompositeScore = 8.7,
                MatchStatus = "manual_locked"
            },
            new VideoWork
            {
                Id = 2,
                WorkType = "movie",
                Title = "记忆碎片",
                SortTitle = "记忆碎片",
                ReleaseYear = 2000,
                GenresJson = "[\"悬疑\",\"惊悚\"]",
                ImdbScore = 8.4,
                ImdbVotes = 40000,
                CompositeScore = 8.4,
                MatchStatus = "manual_locked"
            },
            new VideoWork
            {
                Id = 3,
                WorkType = "anime",
                Title = "剑来",
                SortTitle = "剑来",
                ReleaseYear = 2024,
                GenresJson = "[\"奇幻\",\"动画\"]",
                ImdbScore = 8.3,
                ImdbVotes = 5000,
                CompositeScore = 8.3,
                MatchStatus = "manual_locked"
            });
        await db.SaveChangesAsync();

        var controller = new WebMusic.Backend.Controllers.VideoWorksController(
            db,
            new FakeGatewayClient(),
            new VideoWorkMetadataService(db, new FakeGatewayClient(), NullLogger<VideoWorkMetadataService>.Instance),
            new DummyHttpClientFactory(),
            NullLogger<WebMusic.Backend.Controllers.VideoWorksController>.Instance)
        {
            ControllerContext = new Microsoft.AspNetCore.Mvc.ControllerContext
            {
                HttpContext = new Microsoft.AspNetCore.Http.DefaultHttpContext
                {
                    User = new System.Security.Claims.ClaimsPrincipal(
                        new System.Security.Claims.ClaimsIdentity(new[]
                        {
                            new System.Security.Claims.Claim("sub", "1"),
                            new System.Security.Claims.Claim(System.Security.Claims.ClaimTypes.Role, "Admin")
                        }, "test"))
                }
            }
        };

        var unescapedOpts = new System.Text.Json.JsonSerializerOptions
        {
            Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping
        };

        // 玄幻 aliases to 奇幻/Fantasy
        var fantasyRes = Assert.IsType<Microsoft.AspNetCore.Mvc.OkObjectResult>(
            await controller.ListWorks(genre: "玄幻"));
        var fantasyJson = System.Text.Json.JsonSerializer.Serialize(fantasyRes.Value, unescapedOpts);
        Assert.Contains("剑来", fantasyJson);
        Assert.DoesNotContain("星际穿越", fantasyJson);

        // Facets only returns populated genres
        var facetsRes = Assert.IsType<Microsoft.AspNetCore.Mvc.OkObjectResult>(
            await controller.GetFacets(workType: "movie"));
        var facetsJson = System.Text.Json.JsonSerializer.Serialize(facetsRes.Value, unescapedOpts);
        Assert.Contains("科幻", facetsJson);
        Assert.Contains("悬疑", facetsJson);
        Assert.DoesNotContain("纪录", facetsJson);

        // Shelves omits empty shelves (e.g. no documentary rows)
        var shelvesRes = Assert.IsType<Microsoft.AspNetCore.Mvc.OkObjectResult>(
            await controller.GetShelves(limitPerShelf: 8));
        var shelvesJson = System.Text.Json.JsonSerializer.Serialize(shelvesRes.Value, unescapedOpts);
        Assert.Contains("high_score", shelvesJson);
        Assert.Contains("genre_科幻", shelvesJson);
        Assert.Contains("genre_悬疑", shelvesJson);
        Assert.Contains("genre_奇幻", shelvesJson);
        Assert.DoesNotContain("type_doc", shelvesJson);
    }

    [Fact]
    public async Task VideoWorksController_SupportsPersonRoleSplit_AndDynamicNewGenreDiscovery()
    {
        var (conn, db) = await CreateDbAsync();
        await using var _ = conn;
        await using var __ = db;

        db.VideoWorks.AddRange(
            new VideoWork
            {
                Id = 10, WorkType = "movie", Title = "功夫", SortTitle = "功夫", ReleaseYear = 2004,
                GenresJson = "[\"喜剧\",\"动作\",\"赛博朋克\"]", // verify brand-new genre auto-discovers with zero code edits!
                CountriesJson = "[\"中国香港\"]",
                DirectorsJson = "[\"周星驰\"]",
                ActorsJson = "[\"周星驰\",\"元秋\"]",
                CompositeScore = 8.8, MatchStatus = "manual_locked"
            },
            new VideoWork
            {
                Id = 11, WorkType = "movie", Title = "美人鱼", SortTitle = "美人鱼", ReleaseYear = 2016,
                GenresJson = "[\"喜剧\",\"爱情\"]",
                CountriesJson = "[\"中国大陆\"]",
                DirectorsJson = "[\"周星驰\"]",
                ActorsJson = "[\"邓超\",\"林允\"]",
                CompositeScore = 7.2, MatchStatus = "manual_locked"
            },
            new VideoWork
            {
                Id = 12, WorkType = "movie", Title = "星际穿越", SortTitle = "星际穿越", ReleaseYear = 2014,
                GenresJson = "[\"科幻\",\"剧情\"]",
                CountriesJson = "[\"美国\"]",
                DirectorsJson = "[\"克里斯托弗·诺兰\"]",
                ActorsJson = "[\"马修·麦康纳\"]",
                CompositeScore = 9.4, MatchStatus = "manual_locked"
            });
        await db.SaveChangesAsync();

        var controller = new WebMusic.Backend.Controllers.VideoWorksController(
            db,
            new FakeGatewayClient(),
            new VideoWorkMetadataService(db, new FakeGatewayClient(), NullLogger<VideoWorkMetadataService>.Instance),
            new DummyHttpClientFactory(),
            NullLogger<WebMusic.Backend.Controllers.VideoWorksController>.Instance)
        {
            ControllerContext = new Microsoft.AspNetCore.Mvc.ControllerContext
            {
                HttpContext = new Microsoft.AspNetCore.Http.DefaultHttpContext
                {
                    User = new System.Security.Claims.ClaimsPrincipal(
                        new System.Security.Claims.ClaimsIdentity(new[]
                        {
                            new System.Security.Claims.Claim("sub", "1"),
                            new System.Security.Claims.Claim(System.Security.Claims.ClaimTypes.Role, "Admin")
                        }, "test"))
                }
            }
        };

        var unescapedOpts = new System.Text.Json.JsonSerializerOptions
        {
            Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping
        };

        // 1) 周星驰 as ACTOR -> ONLY 功夫 (excludes 美人鱼 where he only directed!)
        var actorJson = System.Text.Json.JsonSerializer.Serialize(
            Assert.IsType<Microsoft.AspNetCore.Mvc.OkObjectResult>(
                await controller.ListWorks(person: "周星驰", role: "actor")).Value, unescapedOpts);
        Assert.Contains("功夫", actorJson);
        Assert.DoesNotContain("美人鱼", actorJson);

        // 2) 周星驰 as DIRECTOR -> BOTH 功夫 and 美人鱼
        var dirJson = System.Text.Json.JsonSerializer.Serialize(
            Assert.IsType<Microsoft.AspNetCore.Mvc.OkObjectResult>(
                await controller.ListWorks(person: "周星驰", role: "director")).Value, unescapedOpts);
        Assert.Contains("功夫", dirJson);
        Assert.Contains("美人鱼", dirJson);

        // 3) People search finds 诺兰 & reports exact directorCount / actorCount
        var peopleJson = System.Text.Json.JsonSerializer.Serialize(
            Assert.IsType<Microsoft.AspNetCore.Mvc.OkObjectResult>(
                await controller.SearchPeople(q: "诺兰")).Value, unescapedOpts);
        Assert.Contains("克里斯托弗·诺兰", peopleJson);
        Assert.Contains("\"directorCount\":1", peopleJson);
        Assert.Contains("\"actorCount\":0", peopleJson);

        // 4) Brand-new genre "赛博朋克" automatically shows up in /facets AND /shelves with ZERO hardcoded code
        var facetsJson = System.Text.Json.JsonSerializer.Serialize(
            Assert.IsType<Microsoft.AspNetCore.Mvc.OkObjectResult>(
                await controller.GetFacets()).Value, unescapedOpts);
        Assert.Contains("赛博朋克", facetsJson);
        var shelvesJson = System.Text.Json.JsonSerializer.Serialize(
            Assert.IsType<Microsoft.AspNetCore.Mvc.OkObjectResult>(
                await controller.GetShelves(maxGenreShelves: 15)).Value, unescapedOpts);
        Assert.Contains("赛博朋克", shelvesJson);

        // 5) exactPerson=true eliminates substring collision ("周星" must NOT match "周星驰")
        var exactMissJson = System.Text.Json.JsonSerializer.Serialize(
            Assert.IsType<Microsoft.AspNetCore.Mvc.OkObjectResult>(
                await controller.ListWorks(person: "周星", exactPerson: true)).Value, unescapedOpts);
        Assert.Contains("\"total\":0", exactMissJson);
        var exactHitJson = System.Text.Json.JsonSerializer.Serialize(
            Assert.IsType<Microsoft.AspNetCore.Mvc.OkObjectResult>(
                await controller.ListWorks(person: "周星驰", exactPerson: true)).Value, unescapedOpts);
        Assert.Contains("\"total\":2", exactHitJson);
    }

    [Fact]
    public async Task BindAndSync_IsolatesTmdbMovieTvNamespaces_RejectsConflicts_ProtectsLockedIds_AndTracksIdempotentDelta()
    {
        var (conn, db) = await CreateDbAsync();
        await using var _ = conn;
        await using var __ = db;

        var fakeGateway = new FakeGatewayClient();
        var svc = new VideoWorkMetadataService(db, fakeGateway, NullLogger<VideoWorkMetadataService>.Instance);

        // 1) TMDB movie/100 and tv/100 MUST remain two separate VideoWorks
        fakeGateway.NextMetadata = new GatewayMetadataResponse
        {
            WorkType = "movie", MediaType = "movie", Title = "电影100",
            ExternalIds = new GatewayExternalIdsDto { ImdbId = "tt0000100", TmdbId = 100 }
        };
        var movieWork = await svc.BindAndSyncFromGatewayAsync(
            null, "tt0000100", 100, null, "movie", null, null, true, "admin", "manual_bind", 1.0);

        fakeGateway.NextMetadata = new GatewayMetadataResponse
        {
            WorkType = "tv", MediaType = "tv", Title = "剧集100",
            ExternalIds = new GatewayExternalIdsDto { ImdbId = "tt9990100", TmdbId = 100 }
        };
        var tvWork = await svc.BindAndSyncFromGatewayAsync(
            null, "tt9990100", 100, null, "tv", null, null, true, "admin", "manual_bind", 1.0);

        Assert.NotEqual(movieWork.Id, tvWork.Id);
        Assert.Equal(2, await db.VideoWorks.CountAsync());

        // 2) IMDb pointing to movieWork + TMDB pointing to a third movieWork MUST refuse auto-merge
        fakeGateway.NextMetadata = new GatewayMetadataResponse
        {
            WorkType = "movie", MediaType = "movie", Title = "另一电影",
            ExternalIds = new GatewayExternalIdsDto { ImdbId = "tt0000200", TmdbId = 200 }
        };
        var otherMovie = await svc.BindAndSyncFromGatewayAsync(
            null, "tt0000200", 200, null, "movie", null, null, true, "admin", "manual_bind", 1.0);

        fakeGateway.NextMetadata = new GatewayMetadataResponse
        {
            WorkType = "movie", MediaType = "movie", Title = "冲突条目",
            ExternalIds = new GatewayExternalIdsDto { ImdbId = "tt0000100", TmdbId = 200 }
        };
        var conflictBatch = await svc.ImportBatchAsync(new[]
        {
            new VideoWorkImportItem(Title: "冲突测试", ImdbId: "tt0000100", TmdbId: 200, MediaType: "movie")
        }, dryRun: false, delayMs: 0);
        Assert.Equal(1, conflictBatch.Conflicts);
        Assert.Equal(0, conflictBatch.Succeeded);
        Assert.Equal("conflict_needs_review", conflictBatch.Items[0].Status);
        Assert.Equal("电影100", (await db.VideoWorks.AsNoTracking().FirstAsync(w => w.Id == movieWork.Id)).Title);
        Assert.Equal("另一电影", (await db.VideoWorks.AsNoTracking().FirstAsync(w => w.Id == otherMovie.Id)).Title);

        // 3) Manual-locked work protects existing IMDb/TMDB external IDs from automated overwrite
        fakeGateway.NextMetadata = new GatewayMetadataResponse
        {
            WorkType = "movie", MediaType = "movie", Title = "篡改片名",
            ExternalIds = new GatewayExternalIdsDto { ImdbId = "tt7777777", TmdbId = 777, DoubanId = "1291543" }
        };
        await svc.BindAndSyncFromGatewayAsync(
            movieWork.Id, "tt0000100", 100, null, "movie", null, null, isManualLock: false, "system", "auto_refresh", 0.8);
        var lockedIds = await db.VideoWorkExternalIds.AsNoTracking().Where(e => e.VideoWorkId == movieWork.Id).ToListAsync();
        Assert.Equal("tt0000100", lockedIds.Single(e => e.Provider == "imdb").ExternalId);
        Assert.Equal("100", lockedIds.Single(e => e.Provider == "tmdb").ExternalId);
        Assert.Equal("1291543", lockedIds.Single(e => e.Provider == "douban").ExternalId); // missing provider CAN be filled

        // 4) Idempotent re-import counts Updated=1, Created=0, AddedFileLinks=0
        var src = new ScanSource { Id = 22, Name = "DSM918-Media", Path = "/mnt/media", UserId = 1 };
        db.ScanSources.Add(src);
        db.MediaFiles.Add(new MediaFile
        {
            Id = 9001, ScanSourceId = 22, FilePath = "sharedata/MOVIE/m100.mkv", FileHash = "h9001",
            ParentPath = "sharedata/MOVIE", Title = "Movie 100", MediaType = "video"
        });
        await db.SaveChangesAsync();

        fakeGateway.NextMetadata = new GatewayMetadataResponse
        {
            WorkType = "movie", MediaType = "movie", Title = "电影100",
            ExternalIds = new GatewayExternalIdsDto { ImdbId = "tt0000100", TmdbId = 100 }
        };
        var firstLink = await svc.ImportBatchAsync(new[]
        {
            new VideoWorkImportItem(Title: "电影100", ImdbId: "tt0000100", TmdbId: 100, MediaType: "movie", MediaFileIds: new() { 9001 })
        }, dryRun: false, delayMs: 0);
        Assert.Equal(0, firstLink.Created);
        Assert.Equal(1, firstLink.Updated);
        Assert.Equal(1, firstLink.AddedFileLinks);

        var secondLink = await svc.ImportBatchAsync(new[]
        {
            new VideoWorkImportItem(Title: "电影100", ImdbId: "tt0000100", TmdbId: 100, MediaType: "movie", MediaFileIds: new() { 9001 })
        }, dryRun: false, delayMs: 0);
        Assert.Equal(0, secondLink.Created);
        Assert.Equal(1, secondLink.Updated);
        Assert.Equal(0, secondLink.AddedFileLinks);
        Assert.Equal(1, secondLink.TotalLinkedFiles);
    }

    [Fact]
    public async Task LookupArtworkMap_ReturnsProxiedPosterAndBackdrop_AndRespectsPermissions()
    {
        var (conn, db) = await CreateDbAsync();
        await using var _ = conn;
        await using var __ = db;

        db.Users.Add(new User { Id = 99, Username = "other", PasswordHash = "x", Role = "User", IsAdmin = false });
        var adminSource = new ScanSource { Id = 1, Name = "AdminSrc", Path = "p1", UserId = 1 };
        var otherSource = new ScanSource { Id = 2, Name = "OtherSrc", Path = "p2", UserId = 99 };
        db.ScanSources.AddRange(adminSource, otherSource);
        var mf1 = new MediaFile { Id = 101, Title = "Black Mirror S07E03", FilePath = "bm/s07e03.mkv", FileHash = "h101", ScanSourceId = 1, MediaType = "video" };
        var mf2 = new MediaFile { Id = 102, Title = "Private Video", FilePath = "priv/v.mkv", FileHash = "h102", ScanSourceId = 2, MediaType = "video" };
        var mfUnlinked = new MediaFile { Id = 103, Title = "No Work", FilePath = "x/y.mkv", FileHash = "h103", ScanSourceId = 1, MediaType = "video" };
        db.MediaFiles.AddRange(mf1, mf2, mfUnlinked);

        var work = new VideoWork { Id = 33, WorkType = "tv", Title = "黑镜", SortTitle = "黑镜" };
        db.VideoWorks.Add(work);
        db.VideoWorkFileLinks.AddRange(
            new VideoWorkFileLink { VideoWorkId = 33, MediaFileId = 101, IsPrimaryVersion = true },
            new VideoWorkFileLink { VideoWorkId = 33, MediaFileId = 102, IsPrimaryVersion = true }
        );
        db.MediaArtworkAssets.AddRange(
            new MediaArtworkAsset { OwnerType = "work", OwnerKey = "work:33", ImageType = "POSTER", SourceKind = "tmdb", SourceUrl = "https://image.tmdb.org/t/p/w780/poster.jpg", VersionTag = "v1" },
            new MediaArtworkAsset { OwnerType = "work", OwnerKey = "work:33", ImageType = "BACKDROP", SourceKind = "tmdb", SourceUrl = "https://image.tmdb.org/t/p/w1280/backdrop.jpg", VersionTag = "v1" }
        );
        await db.SaveChangesAsync();

        var fakeGateway = new FakeGatewayClient();
        var svc = new VideoWorkMetadataService(db, fakeGateway, NullLogger<VideoWorkMetadataService>.Instance);
        var controller = new WebMusic.Backend.Controllers.VideoWorksController(db, fakeGateway, svc, new DummyHttpClientFactory(), NullLogger<WebMusic.Backend.Controllers.VideoWorksController>.Instance);
        controller.ControllerContext = new Microsoft.AspNetCore.Mvc.ControllerContext
        {
            HttpContext = new Microsoft.AspNetCore.Http.DefaultHttpContext
            {
                User = new System.Security.Claims.ClaimsPrincipal(new System.Security.Claims.ClaimsIdentity(new[]
                {
                    new System.Security.Claims.Claim(System.Security.Claims.ClaimTypes.NameIdentifier, "1"),
                    new System.Security.Claims.Claim(System.Security.Claims.ClaimTypes.Role, "User")
                }, "test"))
            }
        };

        var result = Assert.IsType<Microsoft.AspNetCore.Mvc.OkObjectResult>(
            await controller.LookupArtworkMap(new WebMusic.Backend.Controllers.VideoWorksController.ArtworkLookupRequest(new List<int> { 101, 102, 103 }), CancellationToken.None));
        var json = System.Text.Json.JsonSerializer.Serialize(result.Value, new System.Text.Json.JsonSerializerOptions
        {
            Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping
        });
        Assert.Contains("\"MediaFileId\":101", json);
        Assert.Contains("\"WorkTitle\":\"黑镜\"", json);
        Assert.Contains("poster.jpg", json);
        Assert.Contains("backdrop.jpg", json);
        Assert.DoesNotContain("\"MediaFileId\":102", json); // non-admin must NOT see other user's source
        Assert.DoesNotContain("\"MediaFileId\":103", json); // unlinked file omitted cleanly
    }

    [Fact]
    public void ComputeBayesianCompositeScore_DemotesLowVoteTmdb10_PreservesClassics()
    {
        // 熊出没之怪兽计划: TMDB 10.0 with only 1 vote
        var lowVote = VideoWorkMetadataService.ComputeBayesianCompositeScore(null, null, null, null, 10.0, 1);
        Assert.NotNull(lowVote);
        Assert.InRange(lowVote!.Value, 7.0, 7.3);

        // 绝命毒师: IMDb 9.5 (2.7M) + TMDB 9.0 (19k)
        var breakingBad = VideoWorkMetadataService.ComputeBayesianCompositeScore(null, null, 9.5, 2_719_811, 9.0, 19_413);
        Assert.NotNull(breakingBad);
        Assert.InRange(breakingBad!.Value, 9.3, 9.4);

        // 肖申克的救赎: IMDb 9.3 (3.27M) + TMDB 8.7 (32k)
        var shawshank = VideoWorkMetadataService.ComputeBayesianCompositeScore(null, null, 9.3, 3_278_123, 8.7, 32_213);
        Assert.NotNull(shawshank);
        Assert.InRange(shawshank!.Value, 9.1, 9.2);

        // 大明王朝1566: IMDb 9.1 (645) + TMDB 9.6 (39) stays high!
        var ming = VideoWorkMetadataService.ComputeBayesianCompositeScore(null, null, 9.1, 645, 9.6, 39);
        Assert.NotNull(ming);
        Assert.True(ming!.Value > 8.6 && ming.Value < breakingBad.Value);

        Assert.True(breakingBad > shawshank && shawshank > ming && ming > lowVote);
    }

    private sealed class DummyHttpClientFactory : IHttpClientFactory
    {
        public HttpClient CreateClient(string name) => new();
    }

    private sealed class FakeGatewayClient : IMetadataGatewayClient
    {
        public string BaseUrl => "http://10.67.89.105:8095";
        public GatewayMetadataResponse NextMetadata { get; set; } = new();
        public GatewayBatchRatingResponse BatchResult { get; set; } = new();

        public Task<GatewayHealthDto?> GetHealthAsync(CancellationToken ct = default) =>
            Task.FromResult<GatewayHealthDto?>(new GatewayHealthDto { Status = "ok" });

        public Task<GatewaySearchResponse> SearchVideosAsync(string query, int? year = null, string mediaType = "any", int limit = 5, bool refresh = false, CancellationToken ct = default) =>
            Task.FromResult(new GatewaySearchResponse { Query = query });

        public Task<GatewayMetadataResponse> GetVideoMetadataAsync(string? imdbId = null, int? tmdbId = null, string? doubanId = null, string? mediaType = null, int? seasonNumber = null, bool refresh = false, CancellationToken ct = default) =>
            Task.FromResult(NextMetadata);

        public Task<GatewayBatchRatingResponse> GetBatchRatingsAsync(GatewayBatchRatingRequest request, CancellationToken ct = default) =>
            Task.FromResult(BatchResult);
    }
}
