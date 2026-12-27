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
