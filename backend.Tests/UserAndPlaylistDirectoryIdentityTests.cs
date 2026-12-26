using System;
using System.Collections.Generic;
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

public class UserAndPlaylistDirectoryIdentityTests
{
    private static ControllerContext CreateUserContext(int userId = 1, string role = "User") =>
        new()
        {
            HttpContext = new DefaultHttpContext
            {
                User = new ClaimsPrincipal(new ClaimsIdentity(new[]
                {
                    new Claim("sub", userId.ToString()),
                    new Claim(ClaimTypes.Role, role)
                }, "mock"))
            }
        };

    private static AppDbContext CreateDb()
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
    public async Task FavoritesHistoryAndPlaylist_ReturnScanSourceIdAndNormalizedParentPath_DistinguishingSameFolderAcrossNas()
    {
        using var db = CreateDb();
        var user = new User { Id = 1, Username = "tester", PasswordHash = "x", Role = "User" };
        var nasA = new ScanSource { Id = 10, Name = "MainNAS", Path = "Music/Lossless", UserId = 1 };
        var nasB = new ScanSource { Id = 20, Name = "BackupNAS", Path = "Music/Lossless", UserId = 1 };
        db.Users.Add(user);
        db.ScanSources.AddRange(nasA, nasB);

        var songA = new MediaFile
        {
            Id = 101,
            ScanSourceId = 10,
            Title = "Track A",
            Artist = "Artist",
            Album = "Album",
            FilePath = "Lossless\\Jay\\TrackA.flac",
            ParentPath = "Lossless\\Jay\\",
            Duration = TimeSpan.FromSeconds(210),
            MediaType = "audio"
        };
        var songB = new MediaFile
        {
            Id = 202,
            ScanSourceId = 20,
            Title = "Track B",
            Artist = "Artist",
            Album = "Album",
            FilePath = "Lossless/Jay/TrackB.flac",
            ParentPath = "/Lossless/Jay/",
            Duration = TimeSpan.FromSeconds(220),
            MediaType = "audio"
        };
        db.MediaFiles.AddRange(songA, songB);

        var t0 = new DateTime(2026, 12, 20, 10, 0, 0, DateTimeKind.Utc);
        db.Favorites.AddRange(
            new Favorite { UserId = 1, MediaFileId = 101, CreatedAt = t0 },
            new Favorite { UserId = 1, MediaFileId = 202, CreatedAt = t0.AddMinutes(5) });
        db.PlayHistories.AddRange(
            new PlayHistory { UserId = 1, MediaFileId = 101, PlayedAt = t0 },
            new PlayHistory { UserId = 1, MediaFileId = 202, PlayedAt = t0.AddMinutes(10) });

        var playlist = new Playlist { Id = 5, Name = "Mix", UserId = 1, CreatedAt = t0 };
        db.Playlists.Add(playlist);
        db.PlaylistSongs.AddRange(
            new PlaylistSong { PlaylistId = 5, MediaFileId = 101, AddedAt = t0 },
            new PlaylistSong { PlaylistId = 5, MediaFileId = 202, AddedAt = t0.AddMinutes(1) });
        await db.SaveChangesAsync();

        var userController = new UserController(db) { ControllerContext = CreateUserContext(1) };
        var playlistController = new PlaylistController(db, new Mock<IShareAccessService>().Object)
        {
            ControllerContext = CreateUserContext(1)
        };

        // 1. Favorites includes ScanSourceId and normalized ParentPath
        var favJson = SerializeOk(await userController.GetFavorites(page: 1, pageSize: 50));
        var favItems = favJson.GetProperty("items");
        Assert.Equal(2, favItems.GetArrayLength());
        // Most recently favorited (202 on NAS B) first
        Assert.Equal(20, favItems[0].GetProperty("MediaFile").GetProperty("ScanSourceId").GetInt32());
        Assert.Equal("Lossless/Jay", favItems[0].GetProperty("MediaFile").GetProperty("ParentPath").GetString());
        Assert.Equal(10, favItems[1].GetProperty("MediaFile").GetProperty("ScanSourceId").GetInt32());
        Assert.Equal("Lossless/Jay", favItems[1].GetProperty("MediaFile").GetProperty("ParentPath").GetString());

        // 2. History includes ScanSourceId and normalized ParentPath
        var histJson = SerializeOk(await userController.GetHistory(page: 1, pageSize: 50));
        var histItems = histJson.GetProperty("items");
        Assert.Equal(2, histItems.GetArrayLength());
        Assert.Equal(20, histItems[0].GetProperty("MediaFile").GetProperty("ScanSourceId").GetInt32());
        Assert.Equal("Lossless/Jay", histItems[0].GetProperty("MediaFile").GetProperty("ParentPath").GetString());
        Assert.Equal(10, histItems[1].GetProperty("MediaFile").GetProperty("ScanSourceId").GetInt32());
        Assert.Equal("Lossless/Jay", histItems[1].GetProperty("MediaFile").GetProperty("ParentPath").GetString());

        // 3. Playlist detail includes ScanSourceId and normalized ParentPath
        var plResult = await playlistController.GetPlaylist(5);
        var plJson = SerializeOk(plResult.Result!);
        var plSongs = plJson.GetProperty("Songs");
        Assert.Equal(2, plSongs.GetArrayLength());
        Assert.Equal(10, plSongs[0].GetProperty("Song").GetProperty("ScanSourceId").GetInt32());
        Assert.Equal("Lossless/Jay", plSongs[0].GetProperty("Song").GetProperty("ParentPath").GetString());
        Assert.Equal(20, plSongs[1].GetProperty("Song").GetProperty("ScanSourceId").GetInt32());
        Assert.Equal("Lossless/Jay", plSongs[1].GetProperty("Song").GetProperty("ParentPath").GetString());
    }

    [Fact]
    public async Task FavoriteIdsAndHistoryIds_PreserveExactOrder_FilterAudioOnly_AndExcludeDeleted()
    {
        using var db = CreateDb();
        db.Users.Add(new User { Id = 1, Username = "tester", PasswordHash = "x", Role = "User" });
        db.ScanSources.Add(new ScanSource { Id = 10, Name = "MainNAS", Path = "Media", UserId = 1 });
        db.MediaFiles.AddRange(
            new MediaFile { Id = 1, ScanSourceId = 10, Title = "Audio1", FilePath = "a1.flac", MediaType = "audio" },
            new MediaFile { Id = 2, ScanSourceId = 10, Title = "Video1", FilePath = "v1.mp4", MediaType = "video" },
            new MediaFile { Id = 3, ScanSourceId = 10, Title = "Audio2", FilePath = "a2.mp3", MediaType = "audio" },
            new MediaFile { Id = 4, ScanSourceId = 10, Title = "DeletedAudio", FilePath = "a3.flac", MediaType = "audio", IsDeleted = true });

        var t0 = new DateTime(2026, 12, 20, 10, 0, 0, DateTimeKind.Utc);
        db.Favorites.AddRange(
            new Favorite { UserId = 1, MediaFileId = 1, CreatedAt = t0 },
            new Favorite { UserId = 1, MediaFileId = 2, CreatedAt = t0.AddMinutes(1) },
            new Favorite { UserId = 1, MediaFileId = 3, CreatedAt = t0.AddMinutes(2) },
            new Favorite { UserId = 1, MediaFileId = 4, CreatedAt = t0.AddMinutes(3) });
        db.PlayHistories.AddRange(
            new PlayHistory { UserId = 1, MediaFileId = 1, PlayedAt = t0 },
            new PlayHistory { UserId = 1, MediaFileId = 2, PlayedAt = t0.AddMinutes(1) },
            new PlayHistory { UserId = 1, MediaFileId = 3, PlayedAt = t0.AddMinutes(2) },
            new PlayHistory { UserId = 1, MediaFileId = 4, PlayedAt = t0.AddMinutes(3) });
        await db.SaveChangesAsync();

        var controller = new UserController(db) { ControllerContext = CreateUserContext(1) };

        var allFavIds = Assert.IsType<List<int>>(Assert.IsType<OkObjectResult>(await controller.GetFavoriteIds()).Value);
        Assert.Equal(new[] { 3, 2, 1 }, allFavIds);

        var audioFavIds = Assert.IsType<List<int>>(Assert.IsType<OkObjectResult>(await controller.GetFavoriteIds("audio")).Value);
        Assert.Equal(new[] { 3, 1 }, audioFavIds);

        var audioHistIds = Assert.IsType<List<int>>(Assert.IsType<OkObjectResult>(await controller.GetHistoryIds("audio")).Value);
        Assert.Equal(new[] { 3, 1 }, audioHistIds);
    }

    [Fact]
    public async Task DirectoryIdsWithSearchAndSort_MatchesDirectoryOrder_AndListIdsHydratesMetadata()
    {
        using var db = CreateDb();
        db.Users.Add(new User { Id = 1, Username = "tester", PasswordHash = "x", Role = "User" });
        db.ScanSources.Add(new ScanSource { Id = 10, Name = "MusicNAS", Path = "DataSync/music", UserId = 1 });
        db.MediaFiles.AddRange(
            new MediaFile { Id = 11, ScanSourceId = 10, Title = "Alpha Night", Artist = "Jay", Album = "A1", FilePath = "music/Pop/Alpha.flac", ParentPath = "music/Pop", MediaType = "audio" },
            new MediaFile { Id = 12, ScanSourceId = 10, Title = "Beta Day", Artist = "Other", Album = "A2", FilePath = "music/Pop/Beta.flac", ParentPath = "music/Pop", MediaType = "audio" },
            new MediaFile { Id = 13, ScanSourceId = 10, Title = "Gamma Night", Artist = "Jay", Album = "A3", FilePath = "music/Pop/Sub/Gamma.flac", ParentPath = "music/Pop/Sub", MediaType = "audio" },
            new MediaFile { Id = 14, ScanSourceId = 10, Title = "Delta Night MV", Artist = "Jay", Album = "A4", FilePath = "music/Pop/Delta.mp4", ParentPath = "music/Pop", MediaType = "video" });
        await db.SaveChangesAsync();

        var mediaController = new MediaController(
            db,
            new Mock<ISmbService>().Object,
            new PathResolver(),
            new DataManagementService(db, NullLogger<DataManagementService>.Instance),
            new Mock<IShareAccessService>().Object,
            episodeOrderCache: new DirectoryEpisodeOrderCache(new MemoryCache(new MemoryCacheOptions())))
        {
            ControllerContext = CreateUserContext(1)
        };

        // Recursive search "Night" descending, audio only -> [13 (Gamma Night), 11 (Alpha Night)] (video 14 excluded)
        var idsRes = await mediaController.GetDirectoryIds(
            path: "music/Pop",
            sourceId: 10,
            recursive: true,
            mediaType: "audio",
            search: "Night",
            sortBy: "title",
            sortDirection: "desc");
        var ids = Assert.IsType<List<int>>(Assert.IsType<OkObjectResult>(idsRes.Result).Value);
        Assert.Equal(new[] { 13, 11 }, ids);

        // Batch hydration preserves exact input order and returns ScanSourceId + normalized ParentPath
        var hydratedRes = await mediaController.GetSongsByIds(ids);
        var hydrated = SerializeOk(hydratedRes.Result!);
        Assert.Equal(2, hydrated.GetArrayLength());
        Assert.Equal(13, hydrated[0].GetProperty("Id").GetInt32());
        Assert.Equal(10, hydrated[0].GetProperty("ScanSourceId").GetInt32());
        Assert.Equal("music/Pop/Sub", hydrated[0].GetProperty("parentPath").GetString());
        Assert.Equal(11, hydrated[1].GetProperty("Id").GetInt32());
        Assert.Equal("music/Pop", hydrated[1].GetProperty("parentPath").GetString());
    }

    [Fact]
    public async Task GetSongsByIds_SupportsOver1000IdsInExactOrder_ForLegacyAndBatchedClients()
    {
        using var db = CreateDb();
        db.Users.Add(new User { Id = 1, Username = "tester", PasswordHash = "x", Role = "User" });
        db.ScanSources.Add(new ScanSource { Id = 10, Name = "MusicNAS", Path = "DataSync/music", UserId = 1 });

        const int totalSeeded = 1050;
        var files = new List<MediaFile>(totalSeeded);
        for (var i = 1; i <= totalSeeded; i++)
        {
            files.Add(new MediaFile
            {
                Id = i,
                ScanSourceId = 10,
                Title = $"Song {i}",
                Artist = "Artist",
                Album = "Album",
                FilePath = $"music/Album/song_{i}.flac",
                ParentPath = "music/Album",
                Duration = TimeSpan.FromSeconds(180),
                MediaType = "audio"
            });
        }
        db.MediaFiles.AddRange(files);
        await db.SaveChangesAsync();

        var mediaController = new MediaController(
            db,
            new Mock<ISmbService>().Object,
            new PathResolver(),
            new DataManagementService(db, NullLogger<DataManagementService>.Instance),
            new Mock<IShareAccessService>().Object,
            episodeOrderCache: new DirectoryEpisodeOrderCache(new MemoryCache(new MemoryCacheOptions())))
        {
            ControllerContext = CreateUserContext(1)
        };

        // Request 1,000 IDs in descending order so track #800 sits at index 799 (ID 201)
        var requestedIds = Enumerable.Range(1, 1000).Reverse().ToList();
        var res = await mediaController.GetSongsByIds(requestedIds);
        var arr = SerializeOk(res.Result!);

        Assert.Equal(1000, arr.GetArrayLength());
        Assert.Equal(1000, arr[0].GetProperty("Id").GetInt32());
        Assert.Equal(requestedIds[799], arr[799].GetProperty("Id").GetInt32());
        Assert.Equal(1, arr[999].GetProperty("Id").GetInt32());
    }
}
