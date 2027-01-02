using System.Security.Claims;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.AspNetCore.Mvc.Infrastructure;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Net.Http.Headers;
using Moq;
using WebMusic.Backend.Controllers;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

public class FilesControllerShareTests
{
    private static AppDbContext CreateInMemoryDb()
    {
        var options = new DbContextOptionsBuilder<AppDbContext>()
            .UseSqlite($"Data Source=file:{Guid.NewGuid():N}?mode=memory&cache=shared")
            .Options;
        var db = new AppDbContext(options);
        db.Database.OpenConnection();
        db.Database.EnsureCreated();
        return db;
    }

    private static FilesController CreateController(
        AppDbContext db,
        ISmbService? smbService = null,
        ClaimsPrincipal? user = null,
        Action<HttpContext>? configureHttpContext = null)
    {
        var smbMock = smbService ?? Mock.Of<ISmbService>();
        var scanner = new ScannerService(
            db,
            smbMock,
            NullLogger<ScannerService>.Instance,
            Mock.Of<IServiceScopeFactory>(),
            new ScanStateService());
        var provider = DataProtectionProvider.Create("WebMusic.Tests");
        var controller = new FilesController(
            db,
            smbMock,
            scanner,
            NullLogger<FilesController>.Instance,
            provider);

        var services = new ServiceCollection();
        services.AddLogging();
        services.AddSingleton<IActionResultExecutor<FileStreamResult>, FileStreamResultExecutor>();

        var httpContext = new DefaultHttpContext
        {
            User = user ?? new ClaimsPrincipal(new ClaimsIdentity()),
            RequestServices = services.BuildServiceProvider()
        };
        httpContext.Request.Method = HttpMethods.Get;
        httpContext.Response.Body = new MemoryStream();
        configureHttpContext?.Invoke(httpContext);

        controller.ControllerContext = new ControllerContext
        {
            HttpContext = httpContext
        };
        return controller;
    }

    private static ClaimsPrincipal AuthenticatedUser(int userId = 1, string role = "User")
    {
        var identity = new ClaimsIdentity(new[]
        {
            new Claim("sub", userId.ToString()),
            new Claim(ClaimTypes.Role, role)
        }, "Bearer");
        return new ClaimsPrincipal(identity);
    }

    [Fact]
    public async Task Download_WithoutAuthAndWithoutShareToken_ReturnsUnauthorized()
    {
        using var db = CreateInMemoryDb();
        var controller = CreateController(db);

        var result = await controller.Download(18, "book.rar");

        Assert.IsType<UnauthorizedResult>(result);
    }

    [Fact]
    public async Task CreateShareLink_ThenAnonymousDownload_Succeeds_AndSupportsRangeAndInline()
    {
        using var db = CreateInMemoryDb();
        db.ScanSources.Add(new ScanSource
        {
            Id = 18,
            Name = "TestSource",
            Path = "smb://nas/share",
            UserId = null
        });
        await db.SaveChangesAsync();

        var smbMock = new Mock<ISmbService>();
        smbMock.Setup(s => s.OpenFile(It.IsAny<ScanSource>(), "book.rar"))
            .Returns(() => new MemoryStream(Encoding.UTF8.GetBytes("rar-content")));
        smbMock.Setup(s => s.OpenFile(It.IsAny<ScanSource>(), "clip.mp4"))
            .Returns(() => new MemoryStream(Encoding.UTF8.GetBytes("0123456789ABCDEF")));

        var authedController = CreateController(db, smbMock.Object, AuthenticatedUser());
        var shareResult = await authedController.CreateShareLink(new FilesController.CreateFileShareRequest(18, "book.rar"));
        var okResult = Assert.IsType<OkObjectResult>(shareResult);
        var shareToken = okResult.Value!.GetType().GetProperty("shareToken")!.GetValue(okResult.Value)!.ToString()!;
        var shortCode = okResult.Value!.GetType().GetProperty("shortCode")!.GetValue(okResult.Value)!.ToString()!;
        var sharePath = okResult.Value!.GetType().GetProperty("sharePath")!.GetValue(okResult.Value)!.ToString()!;

        Assert.Equal($"/f/{shortCode}", sharePath);
        Assert.InRange(shortCode.Length, 8, 32);

        // Anonymous request with valid shareToken should succeed with Range enabled
        var anonController = CreateController(db, smbMock.Object);
        var downloadResult = await anonController.Download(18, "book.rar", shareToken);
        var fileResult = Assert.IsType<FileStreamResult>(downloadResult);
        Assert.True(fileResult.EnableRangeProcessing);
        Assert.Equal("book.rar", fileResult.FileDownloadName);
        using (var reader = new StreamReader(fileResult.FileStream))
        {
            Assert.Equal("rar-content", await reader.ReadToEndAsync());
        }

        // Legacy download with inline=true on video serves inline + Range
        var mp4Share = Assert.IsType<OkObjectResult>(
            await authedController.CreateShareLink(new FilesController.CreateFileShareRequest(18, "clip.mp4")));
        var mp4Token = mp4Share.Value!.GetType().GetProperty("shareToken")!.GetValue(mp4Share.Value)!.ToString()!;
        var inlineController = CreateController(db, smbMock.Object);
        var inlineRes = Assert.IsType<FileStreamResult>(await inlineController.Download(18, "clip.mp4", mp4Token, inline: true));
        Assert.True(inlineRes.EnableRangeProcessing);
        Assert.True(string.IsNullOrEmpty(inlineRes.FileDownloadName));
        Assert.StartsWith("inline", inlineController.Response.Headers[HeaderNames.ContentDisposition].ToString());
        await inlineRes.FileStream.DisposeAsync();

        // Mismatched path or tampered token should be rejected
        var wrongPath = await anonController.Download(18, "other.rar", shareToken);
        Assert.IsType<UnauthorizedObjectResult>(wrongPath);

        var tampered = await anonController.Download(18, "book.rar", shareToken + "x");
        Assert.IsType<UnauthorizedObjectResult>(tampered);
    }

    [Fact]
    public async Task ShortLink_Meta_StreamRange206_Download_And_Revocation_WorkEndToEnd()
    {
        using var db = CreateInMemoryDb();
        db.Users.Add(new User
        {
            Id = 1,
            Username = "owner",
            PasswordHash = "hash",
            Role = "User"
        });
        db.ScanSources.Add(new ScanSource
        {
            Id = 26,
            Name = "SecretNasSource",
            Path = "DataSync/sharedata/yt-dlp",
            UserId = 1
        });
        await db.SaveChangesAsync();

        var videoBytes = Encoding.ASCII.GetBytes("0123456789ABCDEFGHIJ"); // 20 bytes
        var smbMock = new Mock<ISmbService>();
        smbMock.Setup(s => s.OpenFile(It.IsAny<ScanSource>(), "sharedata/yt-dlp/2026-12/测试视频.mp4"))
            .Returns(() => new MemoryStream(videoBytes));

        var ownerController = CreateController(db, smbMock.Object, AuthenticatedUser(userId: 1));
        var createRes = Assert.IsType<OkObjectResult>(
            await ownerController.CreateShareLink(new FilesController.CreateFileShareRequest(26, "2026-12/测试视频.mp4", 24)));
        var shortCode = createRes.Value!.GetType().GetProperty("shortCode")!.GetValue(createRes.Value)!.ToString()!;

        // 1. Anonymous meta returns safe metadata without leaking NAS source name/path
        var anonMetaController = CreateController(db, smbMock.Object);
        var metaOk = Assert.IsType<OkObjectResult>(await anonMetaController.GetSharedFileMeta(shortCode));
        var metaJson = JsonSerializer.Serialize(metaOk.Value);
        using (var metaDoc = JsonDocument.Parse(metaJson))
        {
            var root = metaDoc.RootElement;
            Assert.Equal("测试视频.mp4", root.GetProperty("fileName").GetString());
            Assert.Equal("video", root.GetProperty("mediaKind").GetString());
            Assert.Equal(20L, root.GetProperty("sizeBytes").GetInt64());
            Assert.Equal($"/api/files/shared/{shortCode}/stream", root.GetProperty("streamUrl").GetString());
            Assert.Equal($"/api/files/shared/{shortCode}/download", root.GetProperty("downloadUrl").GetString());
        }
        Assert.DoesNotContain("SecretNasSource", metaJson);
        Assert.DoesNotContain("DataSync", metaJson);
        Assert.DoesNotContain("2026-12", metaJson);

        // 2. Anonymous stream with Range: bytes=0-9 executes real HTTP 206 Partial Content + inline disposition
        var rangeController = CreateController(db, smbMock.Object, configureHttpContext: ctx =>
        {
            ctx.Request.Method = HttpMethods.Get;
            ctx.Request.Headers[HeaderNames.Range] = "bytes=0-9";
        });
        var streamResult = Assert.IsType<FileStreamResult>(await rangeController.StreamSharedFile(shortCode));
        Assert.True(streamResult.EnableRangeProcessing);
        Assert.Equal("video/mp4", streamResult.ContentType);
        Assert.StartsWith("inline;", rangeController.Response.Headers[HeaderNames.ContentDisposition].ToString());
        Assert.Equal("nosniff", rangeController.Response.Headers["X-Content-Type-Options"].ToString());

        await streamResult.ExecuteResultAsync(rangeController.ControllerContext);
        Assert.Equal(StatusCodes.Status206PartialContent, rangeController.HttpContext.Response.StatusCode);
        Assert.Equal("bytes", rangeController.HttpContext.Response.Headers[HeaderNames.AcceptRanges].ToString());
        Assert.Equal("bytes 0-9/20", rangeController.HttpContext.Response.Headers[HeaderNames.ContentRange].ToString());
        rangeController.HttpContext.Response.Body.Position = 0;
        var bodySlice = Encoding.ASCII.GetString(((MemoryStream)rangeController.HttpContext.Response.Body).ToArray());
        Assert.Equal("0123456789", bodySlice);

        // Mid-file seek range (bytes=10-19) must not double-count AccessCount
        var seekController = CreateController(db, smbMock.Object, configureHttpContext: ctx =>
        {
            ctx.Request.Method = HttpMethods.Get;
            ctx.Request.Headers[HeaderNames.Range] = "bytes=10-19";
        });
        var seekResult = Assert.IsType<FileStreamResult>(await seekController.StreamSharedFile(shortCode));
        await seekResult.FileStream.DisposeAsync();

        var persisted = await db.FileShareLinks.AsNoTracking().SingleAsync(l => l.ShortCode == shortCode);
        Assert.Equal(1, persisted.AccessCount);
        Assert.NotNull(persisted.LastAccessedAt);

        // 3. Anonymous download endpoint forces attachment + supports Range
        var dlController = CreateController(db, smbMock.Object);
        var dlResult = Assert.IsType<FileStreamResult>(await dlController.DownloadSharedFile(shortCode));
        Assert.True(dlResult.EnableRangeProcessing);
        Assert.Equal("测试视频.mp4", dlResult.FileDownloadName);
        await dlResult.FileStream.DisposeAsync();

        // 4. Another non-admin user cannot revoke owner's share link
        var otherUserController = CreateController(db, smbMock.Object, AuthenticatedUser(userId: 99, role: "User"));
        Assert.IsType<ForbidResult>(await otherUserController.RevokeShareLink(shortCode));

        // 5. Owner revokes share link -> subsequent meta & stream return 410 Gone
        Assert.IsType<OkObjectResult>(await ownerController.RevokeShareLink(shortCode));

        var afterRevokeMeta = Assert.IsType<ObjectResult>(await anonMetaController.GetSharedFileMeta(shortCode));
        Assert.Equal(StatusCodes.Status410Gone, afterRevokeMeta.StatusCode);

        var afterRevokeStream = Assert.IsType<ObjectResult>(await rangeController.StreamSharedFile(shortCode));
        Assert.Equal(StatusCodes.Status410Gone, afterRevokeStream.StatusCode);
    }

    [Fact]
    public async Task ShortLink_Expired_Returns410_And_UnsafeHtmlOrSvg_ForcesAttachment()
    {
        using var db = CreateInMemoryDb();
        db.ScanSources.Add(new ScanSource
        {
            Id = 30,
            Name = "Docs",
            Path = "smb://nas/docs",
            UserId = null
        });
        db.FileShareLinks.AddRange(
            new FileShareLink
            {
                ShortCode = "Expired12345",
                ScanSourceId = 30,
                RelativePath = "old.mp4",
                CreatedAt = DateTime.UtcNow.AddDays(-2),
                ExpiresAt = DateTime.UtcNow.AddHours(-1),
                IsRevoked = false
            },
            new FileShareLink
            {
                ShortCode = "HtmlTest1234",
                ScanSourceId = 30,
                RelativePath = "page.html",
                CreatedAt = DateTime.UtcNow,
                ExpiresAt = DateTime.UtcNow.AddHours(12),
                IsRevoked = false
            });
        await db.SaveChangesAsync();

        var smbMock = new Mock<ISmbService>();
        smbMock.Setup(s => s.OpenFile(It.IsAny<ScanSource>(), "page.html"))
            .Returns(() => new MemoryStream(Encoding.UTF8.GetBytes("<script>alert(1)</script>")));

        var anon = CreateController(db, smbMock.Object);

        // Expired link -> 410 Gone
        var expiredRes = Assert.IsType<ObjectResult>(await anon.GetSharedFileMeta("Expired12345"));
        Assert.Equal(StatusCodes.Status410Gone, expiredRes.StatusCode);

        // HTML file on /stream MUST NOT be served inline (prevents same-origin XSS)
        var htmlStream = Assert.IsType<FileStreamResult>(await anon.StreamSharedFile("HtmlTest1234"));
        Assert.Equal("application/octet-stream", htmlStream.ContentType);
        Assert.Equal("page.html", htmlStream.FileDownloadName); // forces attachment disposition
        await htmlStream.FileStream.DisposeAsync();

        // Creating a share link for a missing file / directory is rejected with 404 (no orphan short code created)
        var owner = CreateController(db, smbMock.Object, AuthenticatedUser());
        var missingShare = await owner.CreateShareLink(new FilesController.CreateFileShareRequest(30, "does-not-exist.mp4", 24));
        Assert.IsType<NotFoundObjectResult>(missingShare);
        Assert.Equal(2, await db.FileShareLinks.CountAsync());
    }
}
