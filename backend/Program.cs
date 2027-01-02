using System.Net;
using System.Text;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Authentication.JwtBearer;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.AspNetCore.HttpOverrides;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Options;
using Microsoft.IdentityModel.Tokens;
using WebMusic.Backend.Common;
using WebMusic.Backend.Data;
using WebMusic.Backend.Services;

// EF tooling must not execute migration/bootstrap code from this top-level
// program. AppDbContextFactory supplies the design-time context instead.
if (string.Equals(Environment.GetEnvironmentVariable("WEBMUSIC_EF_DESIGN_TIME"), "1", StringComparison.Ordinal))
{
    return;
}

// Disable default claim mapping to keep claims as 'sub', 'name', etc.
System.IdentityModel.Tokens.Jwt.JwtSecurityTokenHandler.DefaultInboundClaimTypeMap.Clear();
// Fix for Npgsql 6.0+ forcing UTC. Enable legacy behavior to simplify migration.
AppContext.SetSwitch("Npgsql.EnableLegacyTimestampBehavior", true);

var builder = WebApplication.CreateBuilder(args);

// Suppress verbose EF Core SQL logs and HttpClient URI parameter query logs in console
builder.Logging.AddFilter("Microsoft.EntityFrameworkCore.Database.Command", LogLevel.Warning);
builder.Logging.AddFilter("System.Net.Http.HttpClient", LogLevel.Warning);

// Configure Logs with Timestamp
builder.Logging.AddSimpleConsole(options =>
{
    options.IncludeScopes = false;
    options.SingleLine = false;
    options.TimestampFormat = "yyyy-MM-dd HH:mm:ss ";
});

// Add services to the container.

builder.Services.AddControllers(options =>
{
    // Global exception filter for unified API error responses
    options.Filters.Add<WebMusic.Backend.Filters.GlobalExceptionFilter>();
});

// Allow large uploads
builder.Services.Configure<Microsoft.AspNetCore.Http.Features.FormOptions>(options =>
{
    options.MultipartBodyLengthLimit = 10L * 1024 * 1024 * 1024;
    options.ValueLengthLimit = 1024 * 1024;
    options.MemoryBufferThreshold = 1024 * 1024;
});

builder.Services.AddEndpointsApiExplorer();
builder.Services.AddSwaggerGen();

// Database
builder.Services.AddDbContext<AppDbContext>(options =>
{
    var provider = builder.Configuration["DatabaseProvider"] ?? "Sqlite";
    var connectionString = builder.Configuration.GetConnectionString(provider);

    // Fallback: Check DefaultConnection if specific provider string not found
    if (string.IsNullOrEmpty(connectionString))
    {
        connectionString = builder.Configuration.GetConnectionString("DefaultConnection");
        if (string.IsNullOrEmpty(connectionString)) throw new InvalidOperationException($"No connection string found for provider '{provider}' and 'DefaultConnection' is missing.");
    }

    if (provider.Equals("Postgres", StringComparison.OrdinalIgnoreCase))
    {
        options.UseNpgsql(connectionString);
    }
    else
    {
        options.UseSqlite(connectionString);
    }
});

// Configuration
var jwtKey = builder.Configuration["Jwt:Key"] ?? throw new InvalidOperationException("Jwt:Key is missing");
var jwtIssuer = builder.Configuration["Jwt:Issuer"];
var jwtAudience = builder.Configuration["Jwt:Audience"];

if (builder.Environment.IsProduction() && (jwtKey.Length < 32 || jwtKey.StartsWith("ChangeThisSecretKey", StringComparison.Ordinal)))
{
    throw new InvalidOperationException("A unique JWT_KEY of at least 32 characters is required in production.");
}

// Pocket ID OIDC Settings + startup fail-closed validation
builder.Services.Configure<OidcAuthSettings>(builder.Configuration.GetSection(OidcAuthSettings.SectionName));
var oidcStartupSettings = builder.Configuration.GetSection(OidcAuthSettings.SectionName).Get<OidcAuthSettings>() ?? new OidcAuthSettings();
oidcStartupSettings.ValidateOrThrow(builder.Environment.IsProduction());

// Reverse proxy headers (trusted loopback, RFC1918 private networks, and Tailscale CGNAT 100.64.0.0/10)
builder.Services.Configure<ForwardedHeadersOptions>(options =>
{
    options.ForwardedHeaders = ForwardedHeaders.XForwardedFor | ForwardedHeaders.XForwardedProto | ForwardedHeaders.XForwardedHost;
    options.ForwardLimit = 2;
    options.KnownNetworks.Add(new Microsoft.AspNetCore.HttpOverrides.IPNetwork(IPAddress.Parse("10.0.0.0"), 8));
    options.KnownNetworks.Add(new Microsoft.AspNetCore.HttpOverrides.IPNetwork(IPAddress.Parse("172.16.0.0"), 12));
    options.KnownNetworks.Add(new Microsoft.AspNetCore.HttpOverrides.IPNetwork(IPAddress.Parse("192.168.0.0"), 16));
    options.KnownNetworks.Add(new Microsoft.AspNetCore.HttpOverrides.IPNetwork(IPAddress.Parse("100.64.0.0"), 10));
});

// Authentication: Smart policy scheme routes opaque OIDC session tokens/cookies to OidcSession
// and JWT tokens (Worker-only when LegacyJwtEnabled=false) to JwtBearer.
builder.Services.AddAuthentication(options =>
    {
        options.DefaultScheme = WebMusicAuthSchemes.Smart;
        options.DefaultAuthenticateScheme = WebMusicAuthSchemes.Smart;
        options.DefaultChallengeScheme = WebMusicAuthSchemes.Smart;
    })
    .AddPolicyScheme(WebMusicAuthSchemes.Smart, "Smart OIDC/Worker Auth", options =>
    {
        options.ForwardDefaultSelector = context =>
        {
            var settings = context.RequestServices.GetRequiredService<IOptionsMonitor<OidcAuthSettings>>().CurrentValue;
            if (!settings.Enabled)
            {
                return JwtBearerDefaults.AuthenticationScheme;
            }

            if (context.Request.Headers.TryGetValue("Authorization", out var authValues))
            {
                var raw = authValues.ToString();
                if (raw.StartsWith("Bearer ", StringComparison.OrdinalIgnoreCase))
                {
                    var token = raw.Substring("Bearer ".Length).Trim();
                    if (token.Contains('.'))
                    {
                        return JwtBearerDefaults.AuthenticationScheme;
                    }
                    return WebMusicAuthSchemes.OidcSession;
                }
            }

            if (settings.EffectiveLegacyJwtEnabled && !string.IsNullOrEmpty(context.Request.Query["access_token"]))
            {
                return JwtBearerDefaults.AuthenticationScheme;
            }

            return WebMusicAuthSchemes.OidcSession;
        };
    })
    .AddScheme<AuthenticationSchemeOptions, OidcSessionAuthenticationHandler>(WebMusicAuthSchemes.OidcSession, _ => { })
    .AddJwtBearer(JwtBearerDefaults.AuthenticationScheme, options =>
    {
        options.TokenValidationParameters = new TokenValidationParameters
        {
            ValidateIssuer = true,
            ValidateAudience = true,
            ValidateLifetime = true,
            ValidateIssuerSigningKey = true,
            ValidIssuer = jwtIssuer,
            ValidAudience = jwtAudience,
            IssuerSigningKey = new SymmetricSecurityKey(Encoding.UTF8.GetBytes(jwtKey))
        };

        options.Events = new JwtBearerEvents
        {
            OnMessageReceived = context =>
            {
                var settings = context.HttpContext.RequestServices.GetRequiredService<IOptionsMonitor<OidcAuthSettings>>().CurrentValue;
                if (!settings.EffectiveLegacyJwtEnabled)
                {
                    return Task.CompletedTask;
                }

                var accessToken = context.Request.Query["access_token"];
                var path = context.HttpContext.Request.Path;

                // Legacy query token is strictly limited to LegacyJwtEnabled=true mode
                if (!string.IsNullOrEmpty(accessToken) &&
                    (path.StartsWithSegments("/api/media/stream") || path.StartsWithSegments("/api/files/download")))
                {
                    context.Token = accessToken;
                }
                return Task.CompletedTask;
            },
            OnTokenValidated = context =>
            {
                var settings = context.HttpContext.RequestServices.GetRequiredService<IOptionsMonitor<OidcAuthSettings>>().CurrentValue;
                if (!settings.EffectiveLegacyJwtEnabled)
                {
                    var isWorker = context.Principal?.IsInRole("Worker") == true
                                   && !string.IsNullOrWhiteSpace(context.Principal.FindFirst("worker_node")?.Value);
                    if (!isWorker)
                    {
                        context.Fail("Legacy JWT authentication is disabled.");
                    }
                }
                return Task.CompletedTask;
            }
        };
    });

// Authorization: strictly isolate Worker nodes to WorkerEnrichmentController only.
builder.Services.AddAuthorization(options =>
{
    options.DefaultPolicy = new AuthorizationPolicyBuilder()
        .RequireAuthenticatedUser()
        .RequireAssertion(ctx => !ctx.User.IsInRole("Worker"))
        .Build();

    options.AddPolicy(WebMusicAuthSchemes.WorkerOnlyPolicy, policy =>
    {
        policy.AddAuthenticationSchemes(JwtBearerDefaults.AuthenticationScheme);
        policy.RequireAuthenticatedUser();
        policy.RequireRole("Worker");
    });
});

// CORS: lock down origins when OIDC cookie auth is enabled.
builder.Services.AddCors(options =>
{
    if (oidcStartupSettings.Enabled)
    {
        var origins = oidcStartupSettings.GetAllowedOriginSet();
        if (builder.Environment.IsDevelopment())
        {
            origins.Add("http://localhost:5173");
            origins.Add("http://127.0.0.1:5173");
        }

        options.AddPolicy("WebMusicCors", policy =>
        {
            if (origins.Count > 0)
            {
                policy.WithOrigins(origins.ToArray())
                      .AllowAnyMethod()
                      .AllowAnyHeader()
                      .AllowCredentials();
            }
        });
    }
    else
    {
        options.AddPolicy("WebMusicCors", policy =>
        {
            policy.AllowAnyOrigin()
                  .AllowAnyMethod()
                  .AllowAnyHeader();
        });
    }
});

// Pocket ID OIDC Services
builder.Services.AddHttpClient(OidcProviderClient.HttpClientName, client =>
    {
        client.Timeout = TimeSpan.FromSeconds(15);
    })
    .ConfigurePrimaryHttpMessageHandler(() => new SocketsHttpHandler
    {
        AllowAutoRedirect = false
    });
builder.Services.AddScoped<IOidcSessionService, OidcSessionService>();
builder.Services.AddSingleton<IOidcProviderClient, OidcProviderClient>();
builder.Services.AddSingleton<IDeviceAuthService, DeviceAuthService>();
builder.Services.AddScoped<IStreamTicketService, StreamTicketService>();
builder.Services.AddHostedService<OidcCleanupHostedService>();

// Services
builder.Services.AddScoped<WebMusic.Backend.Services.ISmbService, WebMusic.Backend.Services.SmbService>();
builder.Services.AddSingleton(sp =>
    WebMusic.Backend.Services.StorageRead.StorageReadOptions.LoadFromConfiguration(
        sp.GetRequiredService<IConfiguration>(),
        sp.GetRequiredService<ILoggerFactory>().CreateLogger("StorageReadOptions")));
builder.Services.AddSingleton<WebMusic.Backend.Services.StorageRead.IMountProbe, WebMusic.Backend.Services.StorageRead.SystemMountProbe>();
builder.Services.AddSingleton<WebMusic.Backend.Services.StorageRead.IStorageReadRouter, WebMusic.Backend.Services.StorageRead.StorageReadRouter>();
builder.Services.AddMemoryCache();
builder.Services.AddScoped<WebMusic.Backend.Services.ScannerService>();
builder.Services.AddSingleton<WebMusic.Backend.Services.BackgroundTaskQueue>();
builder.Services.AddSingleton<WebMusic.Backend.Services.ScanStateService>();
// Audio metadata backfill: singleton state registry + a dedicated hosted service. Registered as a
// singleton first so the controller can inject the same instance the host runs.
builder.Services.AddSingleton<WebMusic.Backend.Services.AudioBackfillStateService>();
builder.Services.AddSingleton<WebMusic.Backend.Services.AudioBackfillHostedService>();
builder.Services.AddHostedService(sp => sp.GetRequiredService<WebMusic.Backend.Services.AudioBackfillHostedService>());
// Discovery fast-registration low-priority backfill & active-playback deferral tracker.
builder.Services.AddSingleton<WebMusic.Backend.Services.ActivePlaybackTracker>();
builder.Services.AddSingleton<WebMusic.Backend.Services.DiscoveryBackfillHostedService>();
builder.Services.AddHostedService(sp => sp.GetRequiredService<WebMusic.Backend.Services.DiscoveryBackfillHostedService>());
builder.Services.AddScoped<WebMusic.Backend.Services.TagService>();
builder.Services.AddSingleton<WebMusic.Backend.Services.PathResolver>(); // Centralized path resolution
builder.Services.AddSingleton<WebMusic.Backend.Services.DirectoryEpisodeOrderCache>(); // Bounded cache for naturally sorted directory IDs
builder.Services.AddSingleton<WebMusic.Backend.Services.DirectoryTreeIndexCache>(); // Per-source coalesced directory tree cache

// Phase 3.3B: Standalone LAN MediaMetadataGateway HTTP client & video work metadata service
builder.Services.Configure<WebMusic.Backend.Services.MetadataGatewayOptions>(
    builder.Configuration.GetSection(WebMusic.Backend.Services.MetadataGatewayOptions.SectionName));
builder.Services.AddHttpClient<WebMusic.Backend.Services.IMetadataGatewayClient, WebMusic.Backend.Services.MetadataGatewayClient>();
builder.Services.AddScoped<WebMusic.Backend.Services.VideoWorkMetadataService>();
builder.Services.AddSingleton<WebMusic.Backend.Services.AppReleaseStore>(); // In-app update APK manifest
builder.Services.AddScoped<WebMusic.Backend.Services.DataManagementService>();
builder.Services.AddScoped<WebMusic.Backend.Services.LyricsService>();
builder.Services.AddScoped<WebMusic.Backend.Services.IIdentityImportService, WebMusic.Backend.Services.IdentityImportService>();
builder.Services.AddHttpClient<WebMusic.Backend.Services.ILocalMusicBrainzService, WebMusic.Backend.Services.LocalMusicBrainzService>()
    .ConfigurePrimaryHttpMessageHandler(() => new SocketsHttpHandler
    {
        AllowAutoRedirect = false,
        ConnectCallback = async (context, cancellationToken) =>
        {
            var host = context.DnsEndPoint.Host;
            if (host.StartsWith('[') && host.EndsWith(']'))
            {
                host = host.Substring(1, host.Length - 2);
            }

            if (!System.Net.IPAddress.TryParse(host, out var ip) || !WebMusic.Backend.Services.LocalMusicBrainzService.IsPrivateOrLoopbackIp(ip))
            {
                throw new InvalidOperationException($"Outbound connection to '{context.DnsEndPoint.Host}' is strictly prohibited. Only private or loopback IP literals are allowed.");
            }

            var socket = new System.Net.Sockets.Socket(System.Net.Sockets.SocketType.Stream, System.Net.Sockets.ProtocolType.Tcp);
            try
            {
                await socket.ConnectAsync(ip, context.DnsEndPoint.Port, cancellationToken);
                return new System.Net.Sockets.NetworkStream(socket, ownsSocket: true);
            }
            catch
            {
                socket.Dispose();
                throw;
            }
        }
    });
builder.Services.AddHttpClient<WebMusic.Backend.Services.ILocalMusicBrainzDetailService, WebMusic.Backend.Services.LocalMusicBrainzDetailService>()
    .ConfigurePrimaryHttpMessageHandler(() => new SocketsHttpHandler
    {
        AllowAutoRedirect = false,
        ConnectCallback = async (context, cancellationToken) =>
        {
            var host = context.DnsEndPoint.Host.Trim('[', ']');
            if (!System.Net.IPAddress.TryParse(host, out var ip) || !WebMusic.Backend.Services.LocalMusicBrainzService.IsPrivateOrLoopbackIp(ip))
            {
                throw new InvalidOperationException($"Outbound connection to '{context.DnsEndPoint.Host}' is strictly prohibited. Only private or loopback IP literals are allowed.");
            }

            var socket = new System.Net.Sockets.Socket(System.Net.Sockets.SocketType.Stream, System.Net.Sockets.ProtocolType.Tcp);
            try
            {
                await socket.ConnectAsync(ip, context.DnsEndPoint.Port, cancellationToken);
                return new System.Net.Sockets.NetworkStream(socket, ownsSocket: true);
            }
            catch
            {
                socket.Dispose();
                throw;
            }
        }
    });
builder.Services.AddScoped<WebMusic.Backend.Services.ILocalIdentityAutoScanService, WebMusic.Backend.Services.LocalIdentityAutoScanService>();
builder.Services.AddScoped<WebMusic.Backend.Services.IMusicBrainzCommunitySignalService, WebMusic.Backend.Services.MusicBrainzCommunitySignalService>();
builder.Services.AddHttpClient<WebMusic.Backend.Services.ILastFmTrackInfoClient, WebMusic.Backend.Services.LastFmTrackInfoClient>(client =>
    client.BaseAddress = new Uri("https://ws.audioscrobbler.com/"));
builder.Services.AddScoped<WebMusic.Backend.Services.ILastFmGlobalPopularityService, WebMusic.Backend.Services.LastFmGlobalPopularityService>();
builder.Services.AddScoped<WebMusic.Backend.Services.IExternalSignalRefreshService, WebMusic.Backend.Services.ExternalSignalRefreshService>();
builder.Services.AddScoped<WebMusic.Backend.Services.IMediaItemReconciliationService, WebMusic.Backend.Services.MediaItemReconciliationService>();
builder.Services.AddScoped<WebMusic.Backend.Services.IMediaAutoTaggingService, WebMusic.Backend.Services.MediaAutoTaggingService>();
builder.Services.AddScoped<WebMusic.Backend.Services.IMediaCatalogService, WebMusic.Backend.Services.MediaCatalogService>();
builder.Services.AddScoped<WebMusic.Backend.Services.IMediaReplicaSelectorService, WebMusic.Backend.Services.MediaReplicaSelectorService>();
builder.Services.AddScoped<WebMusic.Backend.Services.IVirtualCollectionService, WebMusic.Backend.Services.VirtualCollectionService>();
builder.Services.AddHttpClient(); // Required for IHttpClientFactory
builder.Services.AddDataProtection().PersistKeysToFileSystem(new DirectoryInfo(Path.Combine(builder.Environment.ContentRootPath, "data", "data-protection-keys")));
builder.Services.AddSingleton<WebMusic.Backend.Services.IShareAccessService, WebMusic.Backend.Services.ShareAccessService>();
builder.Services.AddHostedService<WebMusic.Backend.Services.JobWorker>();

var app = builder.Build();

// Configure the HTTP request pipeline.
if (app.Environment.IsDevelopment())
{
    app.UseSwagger();
    app.UseSwaggerUI();
}

// Schema Baseline Verification CLI Mode
if (args.Contains("verify-baseline"))
{
    using var verifyScope = app.Services.CreateScope();
    var db = verifyScope.ServiceProvider.GetRequiredService<AppDbContext>();
    Console.WriteLine("=== 🔍 Schema Fingerprint Verification ===");
    var result = WebMusic.Backend.Services.SchemaFingerprintVerifier.VerifyFingerprint(db);
    if (!result.Success)
    {
        Console.WriteLine($"❌ Schema fingerprint verification failed with {result.Errors.Count} error(s):");
        foreach (var err in result.Errors)
        {
            Console.WriteLine($"  - {err}");
        }
        Environment.Exit(1);
    }

    Console.WriteLine($"✅ Verified all {result.VerifiedTables.Count} required tables, primary keys, and column datatypes.");

    if (args.Contains("--apply"))
    {
        WebMusic.Backend.Services.SchemaFingerprintVerifier.ApplyBaseline(db);
        Console.WriteLine($"🎉 Baseline migration '{WebMusic.Backend.Services.SchemaFingerprintVerifier.BaselineMigrationId}' recorded in __EFMigrationsHistory successfully.");
    }
    else
    {
        Console.WriteLine("ℹ️ Pass '--apply' to record baseline migration once schema verification passes.");
    }
    return;
}

// Local identity auto-scan CLI. It is deliberately before account bootstrap
// and cleanup. Dry-run remains physically read-only; explicit persistence is a
// bounded (max 100) operational command with its own transaction and gates.
if (args.Contains("local-identity-auto-scan", StringComparer.OrdinalIgnoreCase))
{
    using var scanScope = app.Services.CreateScope();
    var scanner = scanScope.ServiceProvider.GetRequiredService<WebMusic.Backend.Services.ILocalIdentityAutoScanService>();
    var count = 100;
    int? afterId = null;
    string? outFile = null;
    string? mirrorVersion = null;

    for (var index = 0; index < args.Length; index++)
    {
        static int? ReadIntArgument(string[] source, ref int i, string name)
        {
            if (source[i].Equals(name, StringComparison.OrdinalIgnoreCase) && i + 1 < source.Length && int.TryParse(source[i + 1], out var spaced))
            {
                i++;
                return spaced;
            }
            return source[i].StartsWith(name + "=", StringComparison.OrdinalIgnoreCase) && int.TryParse(source[i][(name.Length + 1)..], out var equals) ? equals : null;
        }

        var parsedCount = ReadIntArgument(args, ref index, "--count");
        if (parsedCount.HasValue) { count = parsedCount.Value; continue; }
        var parsedAfter = ReadIntArgument(args, ref index, "--after-id");
        if (parsedAfter.HasValue) { afterId = parsedAfter; continue; }
        if (args[index].Equals("--out", StringComparison.OrdinalIgnoreCase) && index + 1 < args.Length) { outFile = args[++index]; continue; }
        if (args[index].StartsWith("--out=", StringComparison.OrdinalIgnoreCase)) { outFile = args[index]["--out=".Length..]; continue; }
        if (args[index].Equals("--mirror-version", StringComparison.OrdinalIgnoreCase) && index + 1 < args.Length) { mirrorVersion = args[++index]; continue; }
        if (args[index].StartsWith("--mirror-version=", StringComparison.OrdinalIgnoreCase)) { mirrorVersion = args[index]["--mirror-version=".Length..]; continue; }
    }

    var persistState = args.Contains("--persist-state", StringComparer.OrdinalIgnoreCase);
    var applyIdentities = args.Contains("--apply-identities", StringComparer.OrdinalIgnoreCase);
    if (applyIdentities && !persistState)
    {
        throw new InvalidOperationException("--apply-identities requires --persist-state so every decision has durable scan provenance.");
    }

    var effectiveMirrorVersion = !string.IsNullOrWhiteSpace(mirrorVersion)
        ? mirrorVersion
        : app.Configuration["MusicBrainz:MirrorVersion"];

    if (string.IsNullOrWhiteSpace(effectiveMirrorVersion))
    {
        throw new InvalidOperationException("Local identity auto scan requires a non-empty mirror version. Provide '--mirror-version <version>' or configure 'MusicBrainz:MirrorVersion'.");
    }

    var request = new WebMusic.Backend.Services.LocalIdentityAutoScanRequest(
        args.Contains("--incremental", StringComparer.OrdinalIgnoreCase)
            ? WebMusic.Backend.Services.LocalIdentityScanMode.Incremental
            : WebMusic.Backend.Services.LocalIdentityScanMode.Full,
        count,
        afterId,
        DryRun: !persistState,
        PersistState: persistState,
        MirrorVersion: effectiveMirrorVersion,
        ApplyMatchedIdentities: applyIdentities);
    var report = await scanner.ScanAsync(request);
    Console.WriteLine($"Local identity auto scan completed: evaluated={report.Evaluated}, matched={report.Matched}, unmatched={report.Unmatched}, skipped={report.Skipped}, failed={report.Failed}, identitiesCreated={report.IdentitiesCreated}, signalsUpdated={report.SignalsUpdated}");
    Console.WriteLine($"Input SHA-256: {report.InputSha256}");
    Console.WriteLine($"Result SHA-256: {report.ResultSha256}");
    if (!string.IsNullOrWhiteSpace(outFile))
    {
        var directory = Path.GetDirectoryName(outFile);
        if (!string.IsNullOrWhiteSpace(directory)) Directory.CreateDirectory(directory);
        await File.WriteAllTextAsync(outFile, System.Text.Json.JsonSerializer.Serialize(report, new System.Text.Json.JsonSerializerOptions { WriteIndented = true }));
        Console.WriteLine($"Saved report -> {outFile}");
    }

    if (report.Failed > 0 && !args.Contains("--allow-partial", StringComparer.OrdinalIgnoreCase))
    {
        Console.Error.WriteLine($"Scan completed with {report.Failed} failure(s). Exiting with code 1. Pass '--allow-partial' to exit 0.");
        Environment.ExitCode = 1;
    }
    return;
}

// Title Prefix Normalizer CLI (Physical zero-write DryRun and certified Apply)
if (args.Contains("normalize-title-prefixes", StringComparer.OrdinalIgnoreCase))
{
    using var scope = app.Services.CreateScope();
    var db = scope.ServiceProvider.GetRequiredService<AppDbContext>();

    var count = 1750;
    var filterAlbum = "Unknown Album";
    int? afterId = null;
    string? outFile = null;
    string? reportSha = null;
    int? expectedCount = null;
    string? rollbackOut = null;
    var apply = args.Contains("--apply", StringComparer.OrdinalIgnoreCase);

    for (var index = 0; index < args.Length; index++)
    {
        static int? ReadIntArgument(string[] source, ref int i, string name)
        {
            if (source[i].Equals(name, StringComparison.OrdinalIgnoreCase) && i + 1 < source.Length && int.TryParse(source[i + 1], out var spaced))
            {
                i++;
                return spaced;
            }
            return source[i].StartsWith(name + "=", StringComparison.OrdinalIgnoreCase) && int.TryParse(source[i][(name.Length + 1)..], out var equals) ? equals : null;
        }

        static string? ReadStringArgument(string[] source, ref int i, string name)
        {
            if (source[i].Equals(name, StringComparison.OrdinalIgnoreCase) && i + 1 < source.Length)
            {
                return source[++i];
            }
            return source[i].StartsWith(name + "=", StringComparison.OrdinalIgnoreCase) ? source[i][(name.Length + 1)..] : null;
        }

        var parsedCount = ReadIntArgument(args, ref index, "--count");
        if (parsedCount.HasValue) { count = parsedCount.Value; continue; }
        var parsedAfter = ReadIntArgument(args, ref index, "--after-id");
        if (parsedAfter.HasValue) { afterId = parsedAfter; continue; }
        var parsedExpected = ReadIntArgument(args, ref index, "--expected-count");
        if (parsedExpected.HasValue) { expectedCount = parsedExpected; continue; }

        var parsedOut = ReadStringArgument(args, ref index, "--out");
        if (parsedOut != null) { outFile = parsedOut; continue; }
        var parsedAlbum = ReadStringArgument(args, ref index, "--filter-album");
        if (parsedAlbum != null) { filterAlbum = parsedAlbum; continue; }
        var parsedSha = ReadStringArgument(args, ref index, "--report-sha");
        if (parsedSha != null) { reportSha = parsedSha; continue; }
        var parsedRollback = ReadStringArgument(args, ref index, "--rollback-out");
        if (parsedRollback != null) { rollbackOut = parsedRollback; continue; }
    }

    if (apply)
    {
        if (string.IsNullOrWhiteSpace(outFile))
            throw new InvalidOperationException("Apply mode requires '--out <report-path>' to specify the dry run report.");
        if (string.IsNullOrWhiteSpace(reportSha))
            throw new InvalidOperationException("Apply mode requires '--report-sha <hex>' to verify report integrity.");
        if (!expectedCount.HasValue)
            throw new InvalidOperationException("Apply mode requires '--expected-count <n>' to assert exact update count.");

        Console.WriteLine($"=== 🚀 Applying Title Prefix Normalization ({expectedCount.Value} items expected) ===");
        var result = await WebMusic.Backend.Services.MediaTitlePrefixCleaner.ApplyAsync(
            db, outFile, reportSha, expectedCount.Value, rollbackOut);
        Console.WriteLine($"✅ Successfully updated exactly {result.UpdatedCount} rows in a single transaction.");
        Console.WriteLine($"Rollback manifest saved -> {result.RollbackManifestPath}");
    }
    else
    {
        Console.WriteLine($"=== 🧪 Dry Run: Title Prefix Normalization (Physical Read-Only) ===");
        Console.WriteLine($"Scope: FilterAlbum='{filterAlbum}', Count={count}, AfterId={afterId?.ToString() ?? "None"}");
        var report = await WebMusic.Backend.Services.MediaTitlePrefixCleaner.RunDryRunAsync(
            db, count, filterAlbum, afterId);

        Console.WriteLine($"Evaluated:                   {report.TotalEvaluated}");
        Console.WriteLine($"Admitted for clean:          {report.AdmittedCount}");
        Console.WriteLine($"Manual review candidates:    {report.ManualReviewCandidateCount}");
        Console.WriteLine($"Skipped/Normal:              {report.SkippedOrNormalCount}");
        Console.WriteLine();
        Console.WriteLine("Rule Breakdown:");
        foreach (var (r, cnt) in report.RuleBreakdown)
        {
            Console.WriteLine($"  - {r,-30}: {cnt} items");
        }

        if (!string.IsNullOrWhiteSpace(outFile))
        {
            var sha = await WebMusic.Backend.Services.MediaTitlePrefixCleaner.SaveReportWithSha256Async(report, outFile);
            Console.WriteLine($"\nReport saved -> {outFile}");
            Console.WriteLine($"File SHA-256 -> {sha}");
            Console.WriteLine($"SHA file     -> {outFile}.sha256");
        }
    }
    return;
}

// Duplicate Cleaner CLI (four stages: byte-hash | exact-metadata | mbid | fuzzy)
if (args.Contains("dedupe-media", StringComparer.OrdinalIgnoreCase))
{
    using var scope = app.Services.CreateScope();
    var db = scope.ServiceProvider.GetRequiredService<AppDbContext>();

    var stage = "byte-hash";
    string? outFile = null;
    string? reportSha = null;
    int? expectedCount = null;
    string? rollbackOut = null;
    var apply = args.Contains("--apply", StringComparer.OrdinalIgnoreCase);

    for (var index = 0; index < args.Length; index++)
    {
        if (args[index].Equals("--stage", StringComparison.OrdinalIgnoreCase) && index + 1 < args.Length) { stage = args[++index]; continue; }
        if (args[index].StartsWith("--stage=", StringComparison.OrdinalIgnoreCase)) { stage = args[index]["--stage=".Length..]; continue; }
        if (args[index].Equals("--out", StringComparison.OrdinalIgnoreCase) && index + 1 < args.Length) { outFile = args[++index]; continue; }
        if (args[index].StartsWith("--out=", StringComparison.OrdinalIgnoreCase)) { outFile = args[index]["--out=".Length..]; continue; }
        if (args[index].Equals("--report-sha", StringComparison.OrdinalIgnoreCase) && index + 1 < args.Length) { reportSha = args[++index]; continue; }
        if (args[index].StartsWith("--report-sha=", StringComparison.OrdinalIgnoreCase)) { reportSha = args[index]["--report-sha=".Length..]; continue; }
        if (args[index].Equals("--rollback-out", StringComparison.OrdinalIgnoreCase) && index + 1 < args.Length) { rollbackOut = args[++index]; continue; }
        if (args[index].StartsWith("--rollback-out=", StringComparison.OrdinalIgnoreCase)) { rollbackOut = args[index]["--rollback-out=".Length..]; continue; }
        if (args[index].Equals("--expected-count", StringComparison.OrdinalIgnoreCase) && index + 1 < args.Length && int.TryParse(args[index + 1], out var ec)) { expectedCount = ec; index++; continue; }
        if (args[index].StartsWith("--expected-count=", StringComparison.OrdinalIgnoreCase) && int.TryParse(args[index]["--expected-count=".Length..], out var ec2)) { expectedCount = ec2; continue; }
    }

    if (apply)
    {
        if (string.IsNullOrWhiteSpace(outFile)) throw new InvalidOperationException("Apply mode requires '--out <report-path>'.");
        if (string.IsNullOrWhiteSpace(reportSha)) throw new InvalidOperationException("Apply mode requires '--report-sha <hex>'.");
        if (!expectedCount.HasValue) throw new InvalidOperationException("Apply mode requires '--expected-count <n>'.");

        Console.WriteLine($"=== 🚀 Applying Dedupe ({stage}, {expectedCount.Value} removals expected) ===");

        // Stage byte-hash performs a PHYSICAL deletion: the byte-identical duplicate
        // files themselves are removed over SMB after the database commit. Other
        // stages only remove database rows and never touch physical files.
        Func<WebMusic.Backend.Models.MediaFile, bool>? physicalDeleter = null;
        Func<WebMusic.Backend.Models.MediaFile, bool>? winnerExists = null;
        if (stage.Equals("byte-hash", StringComparison.OrdinalIgnoreCase))
        {
            var smb = scope.ServiceProvider.GetRequiredService<WebMusic.Backend.Services.ISmbService>();
            physicalDeleter = m =>
            {
                if (m.ScanSource == null) return false;
                try { return smb.Delete(m.ScanSource, m.FilePath, false); }
                catch (Exception ex)
                {
                    Console.Error.WriteLine($"Physical delete failed for {m.FilePath}: {ex.Message}");
                    return false;
                }
            };
            winnerExists = m =>
            {
                if (m.ScanSource == null) return false;
                try
                {
                    var stream = smb.OpenFile(m.ScanSource, m.FilePath);
                    stream?.Dispose();
                    return stream != null;
                }
                catch { return false; }
            };
            Console.WriteLine("Mode: PHYSICAL deletion (duplicate files will be deleted from storage).");
        }

        var result = await WebMusic.Backend.Services.MediaDuplicateCleaner.ApplyAsync(
            db, outFile, reportSha, expectedCount.Value, rollbackOut ?? "/reports/dedupe_rollback_manifest.json",
            physicalDeleter, winnerExists);
        Console.WriteLine($"✅ Successfully removed {result.RemovedCount} duplicate rows.");
        if (stage.Equals("byte-hash", StringComparison.OrdinalIgnoreCase))
        {
            Console.WriteLine($"Physical files deleted: {result.PhysicalFilesDeleted}, failed: {result.PhysicalFilesFailed}");
            foreach (var failed in result.PhysicalDeletionFailedPaths ?? Array.Empty<string>())
            {
                Console.WriteLine($"  ⚠️ physical delete failed (orphan file remains, re-cleanup later): {failed}");
            }
        }
        Console.WriteLine($"Rollback manifest saved -> {result.RollbackManifestPath}");
    }
    else
    {
        Console.WriteLine($"=== 🧪 Dry Run: Dedupe Stage '{stage}' (Physical Read-Only) ===");
        var report = await WebMusic.Backend.Services.MediaDuplicateCleaner.RunDryRunAsync(db, stage);
        Console.WriteLine($"Total files scanned:        {report.TotalFiles}");
        Console.WriteLine($"Duplicate groups:           {report.TotalGroups}");
        Console.WriteLine($"Removal candidates:         {report.RemoveCount}");
        Console.WriteLine($"Protected members kept:     {report.ProtectedSkipCount}");

        if (!string.IsNullOrWhiteSpace(outFile))
        {
            var sha = await WebMusic.Backend.Services.MediaDuplicateCleaner.SaveReportWithSha256Async(report, outFile);
            Console.WriteLine($"\nReport saved -> {outFile}");
            Console.WriteLine($"File SHA-256 -> {sha}");
        }
    }
    return;
}

// External Signal Refresh CLI Mode (Controlled pipeline for MusicBrainz and Last.fm score refreshes)
if (args.Contains("external-signal-refresh", StringComparer.OrdinalIgnoreCase))
{
    using var refreshScope = app.Services.CreateScope();
    var refresher = refreshScope.ServiceProvider.GetRequiredService<WebMusic.Backend.Services.IExternalSignalRefreshService>();
    var provider = "musicbrainz";
    var count = 100;
    int? afterId = null;
    var force = args.Contains("--force", StringComparer.OrdinalIgnoreCase);
    var dryRun = args.Contains("--dry-run", StringComparer.OrdinalIgnoreCase);
    var allowPartial = args.Contains("--allow-partial", StringComparer.OrdinalIgnoreCase);
    string? outFile = null;

    for (var index = 0; index < args.Length; index++)
    {
        static int? ReadIntArgument(string[] source, ref int i, string name)
        {
            if (source[i].Equals(name, StringComparison.OrdinalIgnoreCase) && i + 1 < source.Length && int.TryParse(source[i + 1], out var spaced))
            {
                i++;
                return spaced;
            }
            return source[i].StartsWith(name + "=", StringComparison.OrdinalIgnoreCase) && int.TryParse(source[i][(name.Length + 1)..], out var equals) ? equals : null;
        }

        if (args[index].Equals("--provider", StringComparison.OrdinalIgnoreCase) && index + 1 < args.Length)
        {
            provider = args[++index];
            continue;
        }
        if (args[index].StartsWith("--provider=", StringComparison.OrdinalIgnoreCase))
        {
            provider = args[index]["--provider=".Length..];
            continue;
        }

        var parsedCount = ReadIntArgument(args, ref index, "--count");
        if (parsedCount.HasValue) { count = parsedCount.Value; continue; }
        var parsedAfter = ReadIntArgument(args, ref index, "--after-id");
        if (parsedAfter.HasValue) { afterId = parsedAfter; continue; }
        if (args[index].Equals("--out", StringComparison.OrdinalIgnoreCase) && index + 1 < args.Length) { outFile = args[++index]; continue; }
        if (args[index].StartsWith("--out=", StringComparison.OrdinalIgnoreCase)) outFile = args[index]["--out=".Length..];
    }

    var request = new WebMusic.Backend.Services.ExternalSignalRefreshRequest(provider, count, afterId, force, dryRun);
    var report = await refresher.RefreshAsync(request);
    Console.WriteLine($"External signal refresh completed for {report.Provider}: evaluated={report.Evaluated}, updated={report.Updated}, skipped={report.Skipped}, failed={report.Failed}, continuationId={report.ContinuationAfterMediaFileId}");
    if (report.Aborted)
    {
        Console.WriteLine($"Batch aborted early: {report.StopReason}");
    }
    if (!string.IsNullOrWhiteSpace(outFile))
    {
        var directory = Path.GetDirectoryName(outFile);
        if (!string.IsNullOrWhiteSpace(directory)) Directory.CreateDirectory(directory);
        await File.WriteAllTextAsync(outFile, System.Text.Json.JsonSerializer.Serialize(report, new System.Text.Json.JsonSerializerOptions { WriteIndented = true }));
        Console.WriteLine($"Saved report -> {outFile}");
    }

    if ((report.Failed > 0 || report.Aborted) && !allowPartial)
    {
        Console.Error.WriteLine($"External signal refresh completed with failures or abort ({report.Failed} failure(s), aborted={report.Aborted}). Exiting with code 1. Pass '--allow-partial' to exit 0.");
        Environment.ExitCode = 1;
    }
    return;
}

// Local MusicBrainz Shadow Run CLI Mode (ZERO-WRITE: executed BEFORE any migrations, user bootstrap, or cleanup)
if (args.Contains("shadow-run-local") || args.Any(a => a.Equals("--shadow-run", StringComparison.OrdinalIgnoreCase) || a.Equals("--shadow-run-local", StringComparison.OrdinalIgnoreCase)))
{
    using var shadowScope = app.Services.CreateScope();
    var db = shadowScope.ServiceProvider.GetRequiredService<AppDbContext>();
    var localMb = shadowScope.ServiceProvider.GetRequiredService<WebMusic.Backend.Services.ILocalMusicBrainzService>();

    int count = 1000;
    string? outFile = null;

    // Support both '--count 1000' and '--count=1000', '--out file' and '--out=file'
    for (int i = 0; i < args.Length; i++)
    {
        var arg = args[i];
        if (arg.Equals("--count", StringComparison.OrdinalIgnoreCase) && i + 1 < args.Length && int.TryParse(args[i + 1], out var parsedCount))
        {
            count = parsedCount;
        }
        else if (arg.StartsWith("--count=", StringComparison.OrdinalIgnoreCase) && int.TryParse(arg["--count=".Length..], out var eqCount))
        {
            count = eqCount;
        }

        if (arg.Equals("--out", StringComparison.OrdinalIgnoreCase) && i + 1 < args.Length)
        {
            outFile = args[i + 1];
        }
        else if (arg.StartsWith("--out=", StringComparison.OrdinalIgnoreCase))
        {
            outFile = arg["--out=".Length..];
        }
    }

    if (count <= 0 || count > 1000)
    {
        Console.WriteLine($"❌ Error: --count must be between 1 and 1000 (received: {count})");
        Environment.Exit(1);
    }

    bool onlyUnidentified = !args.Contains("--all");
    bool includeAll = args.Contains("--include-all") || !string.IsNullOrEmpty(outFile);

    Console.WriteLine("=== 🧪 Shadow Run: Local MusicBrainz Identity Scanner (ZERO WRITE) ===");
    Console.WriteLine($"Target Node: {localMb.BaseUrl}");
    Console.WriteLine($"Batch Count: {count} (Max: 1000)");
    Console.WriteLine($"Filter:      {(onlyUnidentified ? "Only tracks lacking MusicBrainzLocal identity" : "All tracks")}");
    Console.WriteLine("Mode:        生产数据库、封面、歌词和身份表零写入（SET TRANSACTION READ ONLY 物理门禁）");
    Console.WriteLine();

    var sw = System.Diagnostics.Stopwatch.StartNew();
    var report = await WebMusic.Backend.Services.LocalMusicBrainzShadowRunner.RunAsync(
        db,
        localMb,
        count: count,
        onlyUnidentified: onlyUnidentified,
        includeAllItemsInReport: includeAll,
        progressCallback: (done, total) =>
        {
            if (done % 50 == 0 || done == total)
            {
                Console.WriteLine($"  [{done}/{total}] tracks evaluated ({Math.Round((double)done / total * 100, 1)}%)...");
            }
        }
    );
    sw.Stop();

    Console.WriteLine();
    Console.WriteLine("=== 📊 Shadow Run Summary ===");
    Console.WriteLine($"Total Evaluated:            {report.Summary.TotalEvaluated}");
    Console.WriteLine($"High Confidence (>=0.85):   {report.Summary.HighConfidence} ({report.Summary.HighConfidenceRate:P1})");
    Console.WriteLine($"Proposed Match (0.70-0.85): {report.Summary.Proposed} ({report.Summary.ProposedRate:P1})");
    Console.WriteLine($"Unmatched (<0.70):          {report.Summary.Unmatched} ({report.Summary.UnmatchedRate:P1})");
    Console.WriteLine($"Failed / Errors:            {report.Summary.Failed}");
    Console.WriteLine($"Clips / Derivatives:        {report.Summary.DerivativeOrClip}");
    Console.WriteLine($"Average Response Time:      {report.Summary.AverageElapsedMs} ms/track");
    Console.WriteLine($"Total Wall Time:            {sw.Elapsed.TotalSeconds:F2} s");
    if (!string.IsNullOrEmpty(report.HighConfidenceSha256))
    {
        Console.WriteLine($"HighConfidence SHA-256:     {report.HighConfidenceSha256}");
    }
    Console.WriteLine();

    if (!string.IsNullOrEmpty(outFile))
    {
        var outDir = Path.GetDirectoryName(outFile);
        if (!string.IsNullOrEmpty(outDir)) Directory.CreateDirectory(outDir);
        var jsonOptions = new System.Text.Json.JsonSerializerOptions
        {
            WriteIndented = true,
            Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping
        };
        var json = System.Text.Json.JsonSerializer.Serialize(report, jsonOptions);
        await System.IO.File.WriteAllTextAsync(outFile, json);
        Console.WriteLine($"💾 Saved full shadow run report -> {outFile}");
    }

    return;
}

// MediaItem Reconciliation CLI (DryRun by default; pass --apply to execute transactional reconciliation)
if (args.Contains("reconcile-media-items", StringComparer.OrdinalIgnoreCase))
{
    using var reconcileScope = app.Services.CreateScope();
    var reconciler = reconcileScope.ServiceProvider.GetRequiredService<WebMusic.Backend.Services.IMediaItemReconciliationService>();
    var apply = args.Contains("--apply", StringComparer.OrdinalIgnoreCase);
    var batchSize = 1000;
    string? outFile = null;

    for (var index = 0; index < args.Length; index++)
    {
        if (args[index].Equals("--batch-size", StringComparison.OrdinalIgnoreCase) && index + 1 < args.Length && int.TryParse(args[index + 1], out var bs))
        {
            batchSize = bs;
            index++;
            continue;
        }
        if (args[index].StartsWith("--batch-size=", StringComparison.OrdinalIgnoreCase) && int.TryParse(args[index]["--batch-size=".Length..], out var bs2))
        {
            batchSize = bs2;
            continue;
        }
        if (args[index].Equals("--out", StringComparison.OrdinalIgnoreCase) && index + 1 < args.Length)
        {
            outFile = args[++index];
            continue;
        }
        if (args[index].StartsWith("--out=", StringComparison.OrdinalIgnoreCase))
        {
            outFile = args[index]["--out=".Length..];
        }
    }

    var report = await reconciler.ReconcileAsync(new WebMusic.Backend.Services.MediaItemReconciliationOptions(
        DryRun: !apply,
        BatchSize: batchSize));

    Console.WriteLine($"=== MediaItem Reconciliation ({(report.DryRun ? "DRY-RUN" : "APPLIED")}) ===");
    Console.WriteLine($"Total MediaFiles: {report.TotalMediaFiles} (Active={report.ActiveMediaFiles}, ReferencedDeleted={report.ReferencedDeletedMediaFiles}, UnreferencedDeleted={report.UnreferencedDeletedMediaFiles})");
    Console.WriteLine($"MediaItems: Planned={report.MediaItemsPlanned}, Created={report.MediaItemsCreated} (Identity={report.MatchedByIdentity}, Hash={report.MatchedByContentHash}, Fingerprint={report.MatchedByAudioFingerprint}, Singleton={report.MatchedBySingleton}, AlreadyLinked={report.AlreadyLinkedMediaFiles})");
    Console.WriteLine($"Referenced Deleted: MergedToActive={report.ReferencedDeletedMergedToActiveItem}, PreservedAsMissing={report.ReferencedDeletedPreservedAsMissing}");
    Console.WriteLine($"Elapsed: {report.ElapsedMs} ms");

    if (!string.IsNullOrWhiteSpace(outFile))
    {
        var directory = Path.GetDirectoryName(outFile);
        if (!string.IsNullOrWhiteSpace(directory)) Directory.CreateDirectory(directory);
        await File.WriteAllTextAsync(outFile, System.Text.Json.JsonSerializer.Serialize(report, new System.Text.Json.JsonSerializerOptions { WriteIndented = true }));
        Console.WriteLine($"Saved reconciliation report -> {outFile}");
    }

    return;
}

// Official VideoWorks Seed Batch Importer CLI (calls VideoWorkMetadataService via MetadataGateway; zero raw SQL inserts)
if (args.Contains("import-video-works", StringComparer.OrdinalIgnoreCase))
{
    string? filePath = null;
    var dryRun = args.Contains("--dry-run", StringComparer.OrdinalIgnoreCase);
    var delayMs = 350;

    for (var i = 0; i < args.Length; i++)
    {
        if (args[i].Equals("--file", StringComparison.OrdinalIgnoreCase) && i + 1 < args.Length)
        {
            filePath = args[++i];
        }
        else if (args[i].StartsWith("--file=", StringComparison.OrdinalIgnoreCase))
        {
            filePath = args[i]["--file=".Length..];
        }
        else if (args[i].Equals("--delay-ms", StringComparison.OrdinalIgnoreCase) && i + 1 < args.Length && int.TryParse(args[++i], out var d1))
        {
            delayMs = d1;
        }
        else if (args[i].StartsWith("--delay-ms=", StringComparison.OrdinalIgnoreCase) && int.TryParse(args[i]["--delay-ms=".Length..], out var d2))
        {
            delayMs = d2;
        }
    }

    if (string.IsNullOrWhiteSpace(filePath) || !File.Exists(filePath))
    {
        Console.WriteLine($"❌ Error: --file must point to an existing JSON file (received: '{filePath}')");
        Environment.Exit(1);
    }

    var rawJson = await File.ReadAllTextAsync(filePath);
    var jsonOpts = new System.Text.Json.JsonSerializerOptions { PropertyNameCaseInsensitive = true };
    List<WebMusic.Backend.Services.VideoWorkImportItem> items;
    using (var doc = System.Text.Json.JsonDocument.Parse(rawJson))
    {
        if (doc.RootElement.ValueKind == System.Text.Json.JsonValueKind.Array)
        {
            items = System.Text.Json.JsonSerializer.Deserialize<List<WebMusic.Backend.Services.VideoWorkImportItem>>(rawJson, jsonOpts) ?? new();
        }
        else if (doc.RootElement.TryGetProperty("works", out var worksEl) && worksEl.ValueKind == System.Text.Json.JsonValueKind.Array)
        {
            items = System.Text.Json.JsonSerializer.Deserialize<List<WebMusic.Backend.Services.VideoWorkImportItem>>(worksEl.GetRawText(), jsonOpts) ?? new();
        }
        else
        {
            throw new InvalidOperationException("Unsupported JSON format: expected array or object containing 'works' array.");
        }
    }

    using var importScope = app.Services.CreateScope();
    var db = importScope.ServiceProvider.GetRequiredService<AppDbContext>();
    if (db.Database.IsSqlite())
    {
        db.Database.EnsureCreated();
        SqliteSchemaUpgrader.EnsureIncrementalTables(db);
    }
    else db.Database.Migrate();

    var importer = importScope.ServiceProvider.GetRequiredService<WebMusic.Backend.Services.VideoWorkMetadataService>();
    Console.WriteLine($"=== VideoWorks Official Import (dryRun={dryRun}, count={items.Count}, delayMs={delayMs}) ===");
    var result = await importer.ImportBatchAsync(items, dryRun: dryRun, delayMs: delayMs);
    Console.WriteLine($"Done: Succeeded={result.Succeeded} (Created={result.Created}, Updated={result.Updated}), Conflicts={result.Conflicts}, Failed={result.Failed}, Skipped={result.Skipped}, AddedFileLinks={result.AddedFileLinks}, TotalLinkedFiles={result.TotalLinkedFiles}");
    foreach (var r in result.Items)
    {
        Console.WriteLine($"  [{r.Status}] #{r.WorkId?.ToString() ?? "-"} {r.Title ?? r.InputTitle} (added={r.AddedFileLinks}, links={r.LinkedFiles}, degraded={r.Degraded}){(r.Error != null ? " ERROR=" + r.Error : "")}");
    }
    if (result.Failed > 0 || result.Conflicts > 0) Environment.ExitCode = 2;
    return;
}

// Recompute Bayesian composite scores locally from existing VideoWorkRatings (0 external requests)
if (args.Contains("recompute-video-scores", StringComparer.OrdinalIgnoreCase))
{
    using var scoreScope = app.Services.CreateScope();
    var db = scoreScope.ServiceProvider.GetRequiredService<AppDbContext>();
    if (db.Database.IsSqlite())
    {
        db.Database.EnsureCreated();
        SqliteSchemaUpgrader.EnsureIncrementalTables(db);
    }
    else db.Database.Migrate();
    var svc = scoreScope.ServiceProvider.GetRequiredService<WebMusic.Backend.Services.VideoWorkMetadataService>();
    var updated = await svc.RecomputeAllCompositeScoresAsync();
    Console.WriteLine($"Recomputed Bayesian composite scores for {updated} VideoWorks.");
    return;
}

// Database Migration
using (var scope = app.Services.CreateScope())
{
    var db = scope.ServiceProvider.GetRequiredService<AppDbContext>();
    if (db.Database.IsSqlite())
    {
        db.Database.EnsureCreated();
        SqliteSchemaUpgrader.EnsureIncrementalTables(db);
    }
    else
    {
        db.Database.Migrate();
    }

    if (!db.Users.Any())
    {
        if (oidcStartupSettings.Enabled && !oidcStartupSettings.EffectiveLegacyPasswordLoginEnabled)
        {
            // SSO-only fresh bootstrap: create the local admin record with a random unusable password hash.
            db.Users.Add(new WebMusic.Backend.Models.User
            {
                Username = oidcStartupSettings.LocalAdminUsername,
                PasswordHash = WebMusic.Backend.Services.PasswordService.Hash(OidcSessionService.GenerateRandomToken(48)),
                IsAdmin = true,
                Role = "Admin"
            });
            db.SaveChanges();
        }
        else
        {
            var adminUsername = builder.Configuration["BootstrapAdmin:Username"];
            var adminPassword = builder.Configuration["BootstrapAdmin:Password"];
            if (string.IsNullOrWhiteSpace(adminUsername) || string.IsNullOrWhiteSpace(adminPassword) || adminPassword.Length < 12)
            {
                throw new InvalidOperationException("The first startup requires BOOTSTRAP_ADMIN_USERNAME and a BOOTSTRAP_ADMIN_PASSWORD of at least 12 characters.");
            }

            db.Users.Add(new WebMusic.Backend.Models.User
            {
                Username = adminUsername,
                PasswordHash = WebMusic.Backend.Services.PasswordService.Hash(adminPassword),
                IsAdmin = true,
                Role = "Admin"
            });
            db.SaveChanges();
        }
    }

    // 1. Maintain Legacy Enrichment Bot as Admin ONLY when legacy password login is still enabled
    if (oidcStartupSettings.EffectiveLegacyPasswordLoginEnabled)
    {
        var botUsername = builder.Configuration["AutomationBot:Username"] ?? "enrichment-bot";
        var botPassword = builder.Configuration["AutomationBot:Password"] ?? Environment.GetEnvironmentVariable("ENRICHMENT_BOT_PASSWORD");
        if (!string.IsNullOrWhiteSpace(botPassword) && botPassword.Length >= 12)
        {
            var botUser = db.Users.FirstOrDefault(u => u.Username == botUsername);
            if (botUser == null)
            {
                db.Users.Add(new WebMusic.Backend.Models.User
                {
                    Username = botUsername,
                    PasswordHash = WebMusic.Backend.Services.PasswordService.Hash(botPassword),
                    IsAdmin = true,
                    Role = "Admin"
                });
                db.SaveChanges();
            }
            else
            {
                botUser.PasswordHash = WebMusic.Backend.Services.PasswordService.Hash(botPassword);
                botUser.Role = "Admin";
                botUser.IsAdmin = true;
                db.SaveChanges();
            }
        }
    }

    // 2. Bootstrap Dedicated Catalog Worker Nodes (least privilege, Role="Worker", IsAdmin=false)
    // Server-registered independent credentials per node. NEVER falls back to admin bot credentials.
    var defaultWorkerUsername = builder.Configuration["AutomationWorker:Username"] ?? "catalog-worker";
    var defaultWorkerPassword = builder.Configuration["AutomationWorker:Password"]
        ?? Environment.GetEnvironmentVariable("ENRICHMENT_WORKER_SECRET");

    if (!string.IsNullOrWhiteSpace(defaultWorkerPassword) && defaultWorkerPassword.Length >= 12)
    {
        BootstrapWorkerNodeUser(db, defaultWorkerUsername, defaultWorkerPassword);
    }

    // Support multiple server-registered worker nodes via ENRICHMENT_WORKER_NODES or configuration
    // Format: "mac=secret1;nas=secret2" or "catalog-worker-mac:secret1,catalog-worker-nas:secret2"
    var workerNodesConfig = builder.Configuration["AutomationWorker:Nodes"]
        ?? Environment.GetEnvironmentVariable("ENRICHMENT_WORKER_NODES");
    if (!string.IsNullOrWhiteSpace(workerNodesConfig))
    {
        var nodeEntries = workerNodesConfig.Split(new[] { ';', ',' }, StringSplitOptions.RemoveEmptyEntries);
        foreach (var entry in nodeEntries)
        {
            var parts = entry.Split(new[] { '=', ':' }, 2);
            if (parts.Length == 2)
            {
                var nodeName = parts[0].Trim();
                var nodeSecret = parts[1].Trim();
                if (!string.IsNullOrEmpty(nodeName) && nodeSecret.Length >= 12)
                {
                    var uName = nodeName.StartsWith("catalog-worker", StringComparison.OrdinalIgnoreCase)
                        ? nodeName
                        : $"catalog-worker-{nodeName}";
                    BootstrapWorkerNodeUser(db, uName, nodeSecret);
                }
            }
        }
    }

    // 3. Startup reconciliation: clean any orphaned cover files from uncommitted crashes
    WebMusic.Backend.Services.CoverPromotionReconciler.ReconcileOrphanCoversAsync(db, app.Environment).GetAwaiter().GetResult();
}

static void BootstrapWorkerNodeUser(WebMusic.Backend.Data.AppDbContext db, string username, string password)
{
    var workerUser = db.Users.FirstOrDefault(u => u.Username == username);
    if (workerUser == null)
    {
        db.Users.Add(new WebMusic.Backend.Models.User
        {
            Username = username,
            PasswordHash = WebMusic.Backend.Services.PasswordService.Hash(password),
            IsAdmin = false,
            Role = "Worker"
        });
        db.SaveChanges();
    }
    else
    {
        workerUser.PasswordHash = WebMusic.Backend.Services.PasswordService.Hash(password);
        workerUser.Role = "Worker";
        workerUser.IsAdmin = false;
        db.SaveChanges();
    }
}

app.UseForwardedHeaders();

app.UseCors("WebMusicCors");

app.UseAuthentication();
app.UseMiddleware<WebMusic.Backend.Middleware.OidcCsrfMiddleware>();
app.UseAuthorization();

// Optional: API Logging Middleware (Configurable)
if (app.Configuration.GetValue<bool>("EnableApiRequestLogging"))
{
    app.UseMiddleware<WebMusic.Backend.Middleware.ApiLoggingMiddleware>();
}

app.MapControllers();

// Check for FFmpeg presence
try
{
    var process = new System.Diagnostics.Process
    {
        StartInfo = new System.Diagnostics.ProcessStartInfo
        {
            FileName = "ffmpeg",
            Arguments = "-version",
            RedirectStandardOutput = true,
            UseShellExecute = false,
            CreateNoWindow = true
        }
    };
    process.Start();
    process.WaitForExit();
    Console.WriteLine("FFmpeg functionality check: PASS");
}
catch
{
    Console.WriteLine("WARNING: FFmpeg not found in PATH. Transcoding feature will fail.");
}

app.Run();

public partial class Program { }
