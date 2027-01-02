using System.Net;
using System.Net.Http.Headers;
using System.Security.Claims;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.AspNetCore.Mvc.Infrastructure;
using Microsoft.AspNetCore.TestHost;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;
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
        IDataProtectionProvider? dataProtectionProvider = null,
        Action<HttpContext>? configureHttpContext = null)
    {
        var smbMock = smbService ?? Mock.Of<ISmbService>();
        var scanner = new ScannerService(
            db,
            smbMock,
            NullLogger<ScannerService>.Instance,
            Mock.Of<IServiceScopeFactory>(),
            new ScanStateService());
        var provider = dataProtectionProvider ?? DataProtectionProvider.Create("WebMusic.Tests");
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

        var dpProvider = DataProtectionProvider.Create("WebMusic.Tests.Shared");
        var authedController = CreateController(db, smbMock.Object, AuthenticatedUser(), dpProvider);
        var shareResult = await authedController.CreateShareLink(new FilesController.CreateFileShareRequest(18, "book.rar"));
        var okResult = Assert.IsType<OkObjectResult>(shareResult);
        var shareToken = okResult.Value!.GetType().GetProperty("shareToken")!.GetValue(okResult.Value)!.ToString()!;
        var shortCode = okResult.Value!.GetType().GetProperty("shortCode")!.GetValue(okResult.Value)!.ToString()!;
        var sharePath = okResult.Value!.GetType().GetProperty("sharePath")!.GetValue(okResult.Value)!.ToString()!;

        Assert.Equal($"/f/{shortCode}", sharePath);
        Assert.InRange(shortCode.Length, 8, 32);

        // Anonymous request with valid shareToken should succeed with Range enabled
        var anonController = CreateController(db, smbMock.Object, dataProtectionProvider: dpProvider);
        var downloadResult = await anonController.Download(18, "book.rar", shareToken);
        var fileResult = Assert.IsType<FileStreamResult>(downloadResult);
        Assert.True(fileResult.EnableRangeProcessing);
        Assert.Equal("book.rar", fileResult.FileDownloadName);
        using (var reader = new StreamReader(fileResult.FileStream))
        {
            Assert.Equal("rar-content", await reader.ReadToEndAsync());
        }

        // Legacy download with inline=true AND inline=1 on video serves inline + Range
        var mp4Share = Assert.IsType<OkObjectResult>(
            await authedController.CreateShareLink(new FilesController.CreateFileShareRequest(18, "clip.mp4")));
        var mp4Token = mp4Share.Value!.GetType().GetProperty("shareToken")!.GetValue(mp4Share.Value)!.ToString()!;

        foreach (var flag in new[] { "true", "1" })
        {
            var inlineController = CreateController(db, smbMock.Object, dataProtectionProvider: dpProvider);
            var inlineRes = Assert.IsType<FileStreamResult>(await inlineController.Download(18, "clip.mp4", mp4Token, inline: flag));
            Assert.True(inlineRes.EnableRangeProcessing);
            Assert.True(string.IsNullOrEmpty(inlineRes.FileDownloadName));
            Assert.StartsWith("inline", inlineController.Response.Headers[HeaderNames.ContentDisposition].ToString());
            await inlineRes.FileStream.DisposeAsync();
        }

        // Invalid inline flag is rejected cleanly with 400
        var badInline = await anonController.Download(18, "clip.mp4", mp4Token, inline: "maybe");
        Assert.IsType<BadRequestObjectResult>(badInline);

        // Mismatched path or tampered token should be rejected
        var wrongPath = await anonController.Download(18, "other.rar", shareToken);
        Assert.IsType<UnauthorizedObjectResult>(wrongPath);

        var tampered = await anonController.Download(18, "book.rar", shareToken + "x");
        Assert.IsType<UnauthorizedObjectResult>(tampered);

        // Historical shareToken without ShortCode (pre-upgrade format) continues working until expiry
        var historicalPayload = JsonSerializer.Serialize(new
        {
            SourceId = 18,
            Path = "book.rar",
            ExpiresAt = DateTimeOffset.UtcNow.AddHours(2).ToUnixTimeSeconds()
        });
        var historicalToken = dpProvider.CreateProtector("WebMusic.FileShare.v1").Protect(historicalPayload);
        var histResult = Assert.IsType<FileStreamResult>(await anonController.Download(18, "book.rar", historicalToken));
        await histResult.FileStream.DisposeAsync();
    }

    [Fact]
    public async Task ShortLink_Meta_StreamRange206_Download_And_UnifiedRevocation_WorkEndToEnd()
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

        var dpProvider = DataProtectionProvider.Create("WebMusic.Tests.Unified");
        var ownerController = CreateController(db, smbMock.Object, AuthenticatedUser(userId: 1), dpProvider);
        var createRes = Assert.IsType<OkObjectResult>(
            await ownerController.CreateShareLink(new FilesController.CreateFileShareRequest(26, "2026-12/测试视频.mp4", 24)));
        var shortCode = createRes.Value!.GetType().GetProperty("shortCode")!.GetValue(createRes.Value)!.ToString()!;
        var shareToken = createRes.Value!.GetType().GetProperty("shareToken")!.GetValue(createRes.Value)!.ToString()!;

        // 1. Anonymous meta returns safe metadata without leaking NAS source name/path
        var anonMetaController = CreateController(db, smbMock.Object, dataProtectionProvider: dpProvider);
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
        var rangeController = CreateController(db, smbMock.Object, dataProtectionProvider: dpProvider, configureHttpContext: ctx =>
        {
            ctx.Request.Method = HttpMethods.Get;
            ctx.Request.Headers[HeaderNames.Range] = "bytes=0-9";
        });
        var streamResult = Assert.IsType<FileStreamResult>(await rangeController.StreamSharedFile(shortCode));
        Assert.True(streamResult.EnableRangeProcessing);
        Assert.Equal("video/mp4", streamResult.ContentType);
        Assert.StartsWith("inline;", rangeController.Response.Headers[HeaderNames.ContentDisposition].ToString());
        Assert.Equal("nosniff", rangeController.Response.Headers["X-Content-Type-Options"].ToString());
        Assert.Equal("private, no-cache", rangeController.Response.Headers[HeaderNames.CacheControl].ToString());

        await streamResult.ExecuteResultAsync(rangeController.ControllerContext);
        Assert.Equal(StatusCodes.Status206PartialContent, rangeController.HttpContext.Response.StatusCode);
        Assert.Equal("bytes", rangeController.HttpContext.Response.Headers[HeaderNames.AcceptRanges].ToString());
        Assert.Equal("bytes 0-9/20", rangeController.HttpContext.Response.Headers[HeaderNames.ContentRange].ToString());
        rangeController.HttpContext.Response.Body.Position = 0;
        var bodySlice = Encoding.ASCII.GetString(((MemoryStream)rangeController.HttpContext.Response.Body).ToArray());
        Assert.Equal("0123456789", bodySlice);

        // Mid-file seek range (bytes=10-19) must not double-count AccessCount
        var seekController = CreateController(db, smbMock.Object, dataProtectionProvider: dpProvider, configureHttpContext: ctx =>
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
        var dlController = CreateController(db, smbMock.Object, dataProtectionProvider: dpProvider);
        var dlResult = Assert.IsType<FileStreamResult>(await dlController.DownloadSharedFile(shortCode));
        Assert.True(dlResult.EnableRangeProcessing);
        Assert.Equal("测试视频.mp4", dlResult.FileDownloadName);
        await dlResult.FileStream.DisposeAsync();

        // 4. Another non-admin user cannot revoke owner's share link
        var otherUserController = CreateController(db, smbMock.Object, AuthenticatedUser(userId: 99, role: "User"), dpProvider);
        Assert.IsType<ForbidResult>(await otherUserController.RevokeShareLink(shortCode));

        // 5. Owner revokes share link -> invalidates BOTH short-link endpoints (410) AND co-generated legacy shareToken (401)
        Assert.IsType<OkObjectResult>(await ownerController.RevokeShareLink(shortCode));

        var afterRevokeMeta = Assert.IsType<ObjectResult>(await anonMetaController.GetSharedFileMeta(shortCode));
        Assert.Equal(StatusCodes.Status410Gone, afterRevokeMeta.StatusCode);

        var afterRevokeStream = Assert.IsType<ObjectResult>(await rangeController.StreamSharedFile(shortCode));
        Assert.Equal(StatusCodes.Status410Gone, afterRevokeStream.StatusCode);

        var afterRevokeLegacy = await anonMetaController.Download(26, "2026-12/测试视频.mp4", shareToken);
        Assert.IsType<UnauthorizedObjectResult>(afterRevokeLegacy);
    }

    [Fact]
    public async Task ShortLink_Expired_UnsafeHtml_MissingFile_And_OrphanRevokeAuth_AreEnforced()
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
                CreatedByUserId = 1,
                CreatedAt = DateTime.UtcNow.AddDays(-2),
                ExpiresAt = DateTime.UtcNow.AddHours(-1),
                IsRevoked = false
            },
            new FileShareLink
            {
                ShortCode = "HtmlTest1234",
                ScanSourceId = 30,
                RelativePath = "page.html",
                CreatedByUserId = null, // Orphaned / legacy record with no creator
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
        Assert.Equal("page.html", htmlStream.FileDownloadName);
        await htmlStream.FileStream.DisposeAsync();

        // Creating a share link without identifiable user id is rejected with 401
        var noSubUser = new ClaimsPrincipal(new ClaimsIdentity(new[] { new Claim(ClaimTypes.Role, "User") }, "Bearer"));
        var noSubController = CreateController(db, smbMock.Object, noSubUser);
        Assert.IsType<UnauthorizedResult>(await noSubController.CreateShareLink(new FilesController.CreateFileShareRequest(30, "page.html", 24)));

        // Creating a share link for a missing file / directory is rejected with 404 (no orphan short code created)
        var owner = CreateController(db, smbMock.Object, AuthenticatedUser(userId: 5));
        var missingShare = await owner.CreateShareLink(new FilesController.CreateFileShareRequest(30, "does-not-exist.mp4", 24));
        Assert.IsType<NotFoundObjectResult>(missingShare);
        Assert.Equal(2, await db.FileShareLinks.CountAsync());

        // Orphaned link (CreatedByUserId == null) on public source CANNOT be revoked by regular users — Admin only
        Assert.IsType<ForbidResult>(await owner.RevokeShareLink("HtmlTest1234"));
        var admin = CreateController(db, smbMock.Object, AuthenticatedUser(userId: 99, role: "Admin"));
        Assert.IsType<OkObjectResult>(await admin.RevokeShareLink("HtmlTest1234"));
    }

    [Fact]
    public async Task SqliteSchemaUpgrader_CreatesFileShareLinksOnExistingDatabase_Idempotently()
    {
        var tempDbPath = Path.Combine(Path.GetTempPath(), $"webmusic_share_upgrade_{Guid.NewGuid():N}.db");
        try
        {
            var options = new DbContextOptionsBuilder<AppDbContext>()
                .UseSqlite($"Data Source={tempDbPath}")
                .Options;

            // Simulate pre-upgrade SQLite DB that already exists without FileShareLinks
            await using (var db = new AppDbContext(options))
            {
                await db.Database.EnsureCreatedAsync();
                db.ScanSources.Add(new ScanSource { Id = 12, Name = "Existing", Path = "smb://nas/existing", UserId = null });
                await db.SaveChangesAsync();
                await db.Database.ExecuteSqlRawAsync(@"DROP TABLE ""FileShareLinks"";");
            }

            // Re-open like an upgraded server startup: EnsureCreated() alone won't recreate the dropped table,
            // so SqliteSchemaUpgrader.EnsureIncrementalTables must create it cleanly & idempotently.
            await using (var db = new AppDbContext(options))
            {
                await db.Database.EnsureCreatedAsync();
                SqliteSchemaUpgrader.EnsureIncrementalTables(db);
                SqliteSchemaUpgrader.EnsureIncrementalTables(db); // idempotent second call

                var smbMock = new Mock<ISmbService>();
                smbMock.Setup(s => s.OpenFile(It.IsAny<ScanSource>(), "demo.mp4"))
                    .Returns(() => new MemoryStream(Encoding.ASCII.GetBytes("video-bytes")));

                var authed = CreateController(db, smbMock.Object, AuthenticatedUser(userId: 1));
                var created = Assert.IsType<OkObjectResult>(
                    await authed.CreateShareLink(new FilesController.CreateFileShareRequest(12, "demo.mp4", 24)));
                var code = created.Value!.GetType().GetProperty("shortCode")!.GetValue(created.Value)!.ToString()!;

                var anon = CreateController(db, smbMock.Object);
                Assert.IsType<OkObjectResult>(await anon.GetSharedFileMeta(code));
                Assert.IsType<OkObjectResult>(await authed.RevokeShareLink(code));
            }
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            if (File.Exists(tempDbPath)) File.Delete(tempDbPath);
        }
    }

    private sealed class TrackingStream : MemoryStream
    {
        private readonly Action _onDispose;
        private int _disposed;
        public TrackingStream(byte[] buffer, Action onDispose) : base(buffer) => _onDispose = onDispose;

        protected override void Dispose(bool disposing)
        {
            if (Interlocked.Exchange(ref _disposed, 1) == 0)
            {
                _onDispose();
            }
            base.Dispose(disposing);
        }
    }

    private sealed class SlowChunkedTrackingStream : Stream
    {
        private readonly long _length;
        private readonly Action _onDispose;
        private long _position;
        private int _disposed;

        public SlowChunkedTrackingStream(long length, Action onDispose)
        {
            _length = length;
            _onDispose = onDispose;
        }

        public override bool CanRead => true;
        public override bool CanSeek => true;
        public override bool CanWrite => false;
        public override long Length => _length;
        public override long Position { get => _position; set => _position = value; }

        public override void Flush() { }
        public override long Seek(long offset, SeekOrigin origin)
        {
            _position = origin switch
            {
                SeekOrigin.Begin => offset,
                SeekOrigin.Current => _position + offset,
                SeekOrigin.End => _length + offset,
                _ => _position
            };
            return _position;
        }
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

        public override int Read(byte[] buffer, int offset, int count) =>
            ReadAsync(buffer, offset, count, CancellationToken.None).GetAwaiter().GetResult();

        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            if (_position >= _length) return 0;
            // First small chunk succeeds immediately; subsequent chunks wait to simulate mid-stream abort
            if (_position > 0)
            {
                await Task.Delay(TimeSpan.FromSeconds(5), cancellationToken);
            }
            var toCopy = (int)Math.Min(Math.Min(buffer.Length, 16), _length - _position);
            buffer.Span[..toCopy].Fill((byte)'X');
            _position += toCopy;
            return toCopy;
        }

        protected override void Dispose(bool disposing)
        {
            if (Interlocked.Exchange(ref _disposed, 1) == 0)
            {
                _onDispose();
            }
            base.Dispose(disposing);
        }
    }

    private sealed class HeaderTestAuthHandler : AuthenticationHandler<AuthenticationSchemeOptions>
    {
        public HeaderTestAuthHandler(
            IOptionsMonitor<AuthenticationSchemeOptions> options,
            ILoggerFactory logger,
            UrlEncoder encoder) : base(options, logger, encoder) { }

        protected override Task<AuthenticateResult> HandleAuthenticateAsync()
        {
            if (!Request.Headers.TryGetValue("X-Test-UserId", out var userIdVal))
            {
                return Task.FromResult(AuthenticateResult.NoResult());
            }
            var role = Request.Headers.TryGetValue("X-Test-Role", out var roleVal) ? roleVal.ToString() : "User";
            var identity = new ClaimsIdentity(new[]
            {
                new Claim("sub", userIdVal.ToString()),
                new Claim(ClaimTypes.Role, role)
            }, "TestScheme");
            return Task.FromResult(AuthenticateResult.Success(new AuthenticationTicket(new ClaimsPrincipal(identity), "TestScheme")));
        }
    }

    [Fact]
    public async Task RealHttpPipeline_Head_Range206_416_InlineBinding_UnifiedRevocation_And_ClientAbort_Work()
    {
        var dbName = $"file:http_share_{Guid.NewGuid():N}?mode=memory&cache=shared";
        // Hold one open connection so shared in-memory SQLite stays alive across requests
        await using var keeper = new Microsoft.Data.Sqlite.SqliteConnection($"Data Source={dbName}");
        await keeper.OpenAsync();

        var openCount = 0;
        var disposeCount = 0;
        var slowOpenCount = 0;
        var slowDisposeCount = 0;
        var videoBytes = Encoding.ASCII.GetBytes("0123456789ABCDEFGHIJ"); // 20 bytes

        var smbMock = new Mock<ISmbService>();
        smbMock.Setup(s => s.OpenFile(It.IsAny<ScanSource>(), "sharedata/yt-dlp/2026-12/clip.mp4"))
            .Returns(() =>
            {
                Interlocked.Increment(ref openCount);
                return new TrackingStream(videoBytes, () => Interlocked.Increment(ref disposeCount));
            });
        smbMock.Setup(s => s.OpenFile(It.IsAny<ScanSource>(), "sharedata/yt-dlp/2026-12/slow.mp4"))
            .Returns(() =>
            {
                Interlocked.Increment(ref slowOpenCount);
                return new SlowChunkedTrackingStream(1024 * 1024, () => Interlocked.Increment(ref slowDisposeCount));
            });

        var builder = WebApplication.CreateBuilder();
        builder.WebHost.UseTestServer();
        builder.Services.AddLogging();
        builder.Services.AddDataProtection();
        builder.Services.AddDbContext<AppDbContext>(o => o.UseSqlite($"Data Source={dbName}"));
        builder.Services.AddSingleton<ISmbService>(smbMock.Object);
        builder.Services.AddSingleton<ScanStateService>();
        builder.Services.AddScoped<ScannerService>();
        builder.Services.AddAuthentication("TestScheme")
            .AddScheme<AuthenticationSchemeOptions, HeaderTestAuthHandler>("TestScheme", _ => { });
        builder.Services.AddAuthorization();
        builder.Services.AddControllers().AddApplicationPart(typeof(FilesController).Assembly);

        await using var app = builder.Build();
        app.UseRouting();
        app.UseAuthentication();
        app.UseAuthorization();
        app.MapControllers();

        using (var scope = app.Services.CreateScope())
        {
            var db = scope.ServiceProvider.GetRequiredService<AppDbContext>();
            await db.Database.EnsureCreatedAsync();
            db.Users.Add(new User { Id = 1, Username = "alice", PasswordHash = "x", Role = "User" });
            db.ScanSources.Add(new ScanSource { Id = 26, Name = "yt-dlp", Path = "DataSync/sharedata/yt-dlp", UserId = 1 });
            await db.SaveChangesAsync();
        }

        await app.StartAsync();
        using var client = app.GetTestClient();

        // 1. Create share over real HTTP
        using var createReq = new HttpRequestMessage(HttpMethod.Post, "/api/files/share")
        {
            Content = new StringContent(
                JsonSerializer.Serialize(new { sourceId = 26, path = "2026-12/clip.mp4", expiresInHours = 24 }),
                Encoding.UTF8,
                "application/json")
        };
        createReq.Headers.Add("X-Test-UserId", "1");
        using var createResp = await client.SendAsync(createReq);
        Assert.Equal(HttpStatusCode.OK, createResp.StatusCode);
        using var createJson = JsonDocument.Parse(await createResp.Content.ReadAsStringAsync());
        var code = createJson.RootElement.GetProperty("shortCode").GetString()!;
        var token = createJson.RootElement.GetProperty("shareToken").GetString()!;

        // 2. Real HTTP HEAD on /stream -> 200, Accept-Ranges: bytes, Content-Length: 20, inline, 0 body bytes, AccessCount unchanged (0)
        using var headStreamResp = await client.SendAsync(new HttpRequestMessage(HttpMethod.Head, $"/api/files/shared/{code}/stream"));
        Assert.Equal(HttpStatusCode.OK, headStreamResp.StatusCode);
        Assert.Equal("bytes", string.Join(",", headStreamResp.Headers.AcceptRanges));
        Assert.Equal(20L, headStreamResp.Content.Headers.ContentLength);
        Assert.StartsWith("inline", headStreamResp.Content.Headers.ContentDisposition?.ToString() ?? string.Empty);
        Assert.Empty(await headStreamResp.Content.ReadAsByteArrayAsync());

        // 3. Real HTTP HEAD on /download -> 200, attachment, Accept-Ranges: bytes
        using var headDlResp = await client.SendAsync(new HttpRequestMessage(HttpMethod.Head, $"/api/files/shared/{code}/download"));
        Assert.Equal(HttpStatusCode.OK, headDlResp.StatusCode);
        Assert.Equal("bytes", string.Join(",", headDlResp.Headers.AcceptRanges));
        Assert.Equal("attachment", headDlResp.Content.Headers.ContentDisposition?.DispositionType);
        Assert.Empty(await headDlResp.Content.ReadAsByteArrayAsync());

        // Verify HEAD requests did NOT increment AccessCount
        using (var checkScope = app.Services.CreateScope())
        {
            var checkDb = checkScope.ServiceProvider.GetRequiredService<AppDbContext>();
            var row = await checkDb.FileShareLinks.AsNoTracking().SingleAsync(l => l.ShortCode == code);
            Assert.Equal(0, row.AccessCount);
        }

        // 4. Real HTTP GET Range: bytes=0-9 -> 206 Partial Content with exact slice
        using var rangeReq = new HttpRequestMessage(HttpMethod.Get, $"/api/files/shared/{code}/stream");
        rangeReq.Headers.Range = new System.Net.Http.Headers.RangeHeaderValue(0, 9);
        using var rangeResp = await client.SendAsync(rangeReq);
        Assert.Equal(HttpStatusCode.PartialContent, rangeResp.StatusCode);
        Assert.Equal("bytes 0-9/20", rangeResp.Content.Headers.ContentRange?.ToString());
        Assert.Equal("0123456789", await rangeResp.Content.ReadAsStringAsync());

        // 5. Real HTTP GET unsatisfiable Range: bytes=999-1000 -> 416 Range Not Satisfiable
        using var badRangeReq = new HttpRequestMessage(HttpMethod.Get, $"/api/files/shared/{code}/stream");
        badRangeReq.Headers.Range = new System.Net.Http.Headers.RangeHeaderValue(999, 1000);
        using var badRangeResp = await client.SendAsync(badRangeReq);
        Assert.Equal(HttpStatusCode.RequestedRangeNotSatisfiable, badRangeResp.StatusCode);
        Assert.Equal("bytes */20", badRangeResp.Content.Headers.ContentRange?.ToString());

        // 6. Real HTTP query model binding for legacy /api/files/download: inline=true, inline=1, inline=invalid
        var encodedPath = Uri.EscapeDataString("2026-12/clip.mp4");
        var encodedToken = Uri.EscapeDataString(token);

        using var inlineTrueResp = await client.GetAsync($"/api/files/download?sourceId=26&path={encodedPath}&shareToken={encodedToken}&inline=true");
        Assert.Equal(HttpStatusCode.OK, inlineTrueResp.StatusCode);
        Assert.StartsWith("inline", inlineTrueResp.Content.Headers.ContentDisposition?.ToString() ?? string.Empty);

        using var inlineOneResp = await client.GetAsync($"/api/files/download?sourceId=26&path={encodedPath}&shareToken={encodedToken}&inline=1");
        Assert.Equal(HttpStatusCode.OK, inlineOneResp.StatusCode);
        Assert.StartsWith("inline", inlineOneResp.Content.Headers.ContentDisposition?.ToString() ?? string.Empty);

        using var inlineInvalidResp = await client.GetAsync($"/api/files/download?sourceId=26&path={encodedPath}&shareToken={encodedToken}&inline=invalid");
        Assert.Equal(HttpStatusCode.BadRequest, inlineInvalidResp.StatusCode);

        // 7. Real HTTP DELETE /api/files/share/{code} revokes BOTH short-code stream (410) AND co-generated shareToken (401)
        using var revokeReq = new HttpRequestMessage(HttpMethod.Delete, $"/api/files/share/{code}");
        revokeReq.Headers.Add("X-Test-UserId", "1");
        using var revokeResp = await client.SendAsync(revokeReq);
        Assert.Equal(HttpStatusCode.OK, revokeResp.StatusCode);

        using var revokedStreamResp = await client.GetAsync($"/api/files/shared/{code}/stream");
        Assert.Equal(HttpStatusCode.Gone, revokedStreamResp.StatusCode);

        using var revokedLegacyResp = await client.GetAsync($"/api/files/download?sourceId=26&path={encodedPath}&shareToken={encodedToken}");
        Assert.Equal(HttpStatusCode.Unauthorized, revokedLegacyResp.StatusCode);

        // Every opened stream on clip.mp4 was cleanly disposed
        Assert.True(openCount > 0);
        Assert.Equal(openCount, disposeCount);

        // 8. Client mid-stream abort / cancellation cleanly disposes underlying storage stream
        using var slowCreateReq = new HttpRequestMessage(HttpMethod.Post, "/api/files/share")
        {
            Content = new StringContent(
                JsonSerializer.Serialize(new { sourceId = 26, path = "2026-12/slow.mp4", expiresInHours = 24 }),
                Encoding.UTF8,
                "application/json")
        };
        slowCreateReq.Headers.Add("X-Test-UserId", "1");
        using var slowCreateResp = await client.SendAsync(slowCreateReq);
        Assert.Equal(HttpStatusCode.OK, slowCreateResp.StatusCode);
        using var slowJson = JsonDocument.Parse(await slowCreateResp.Content.ReadAsStringAsync());
        var slowCode = slowJson.RootElement.GetProperty("shortCode").GetString()!;

        using var abortCts = new CancellationTokenSource(TimeSpan.FromMilliseconds(150));
        await Assert.ThrowsAnyAsync<OperationCanceledException>(async () =>
        {
            using var resp = await client.GetAsync(
                $"/api/files/shared/{slowCode}/stream",
                HttpCompletionOption.ResponseHeadersRead,
                abortCts.Token);
            await using var body = await resp.Content.ReadAsStreamAsync(abortCts.Token);
            var buf = new byte[64];
            while (await body.ReadAsync(buf, abortCts.Token) > 0) { }
        });

        // Give server pipeline brief moment to unwind aborted request and verify stream handle disposed
        var deadline = DateTime.UtcNow.AddSeconds(2);
        while (Volatile.Read(ref slowDisposeCount) < Volatile.Read(ref slowOpenCount) && DateTime.UtcNow < deadline)
        {
            await Task.Delay(25);
        }
        Assert.True(slowOpenCount >= 2); // 1 probe on create + 1 aborted stream
        Assert.Equal(slowOpenCount, slowDisposeCount);

        await app.StopAsync();
    }
}
