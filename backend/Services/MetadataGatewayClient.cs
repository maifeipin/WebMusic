using System.Net;
using System.Net.Http.Json;
using System.Text.Json;
using System.Text.Json.Serialization;
using Microsoft.Extensions.Options;

namespace WebMusic.Backend.Services;

public class MetadataGatewayOptions
{
    public const string SectionName = "MetadataGateway";
    public string BaseUrl { get; set; } = "http://10.67.89.105:8095";
    public string? ApiKey { get; set; }
    public int TimeoutSeconds { get; set; } = 15;
}

public class GatewayHealthDto
{
    public string Status { get; set; } = string.Empty;
    public string Service { get; set; } = string.Empty;
    public string Version { get; set; } = string.Empty;
    public bool TmdbConfigured { get; set; }
    public long ImdbTsvRows { get; set; }
    public string? ImdbLastSyncAt { get; set; }
    public long WikidataRows { get; set; }
    public string? DoubanProvider { get; set; }
    public bool DoubanCircuitOpen { get; set; }
    public double UptimeSeconds { get; set; }
}

public class GatewayMetaEnvelope
{
    public string? FetchedAt { get; set; }
    public bool CacheHit { get; set; }
    public bool Stale { get; set; }
    public bool Degraded { get; set; }
    public List<string> ProvidersUsed { get; set; } = new();
    public List<string> FailedProviders { get; set; } = new();
    public List<string> Warnings { get; set; } = new();
}

public class GatewayRatingDto
{
    public string Provider { get; set; } = string.Empty;
    public double Score { get; set; }
    public double MaxScore { get; set; } = 10.0;
    public long? VoteCount { get; set; }
    public int? SeasonNumber { get; set; }
    public int? EpisodeNumber { get; set; }
    public long? UpdatedAt { get; set; }
    public string? ObservedAt { get; set; }
    public string Status { get; set; } = "ok";
}

public class GatewayExternalIdsDto
{
    public string? ImdbId { get; set; }
    public int? TmdbId { get; set; }
    public string? DoubanId { get; set; }
    public string? TvdbId { get; set; }
}

public class GatewayArtworkDto
{
    public string ImageType { get; set; } = string.Empty; // poster | backdrop | logo
    public string Source { get; set; } = string.Empty;
    public string Url { get; set; } = string.Empty;
    public string? ProxyUrl { get; set; }
    public int? Width { get; set; }
    public int? Height { get; set; }
    public string? Language { get; set; }
}

public class GatewaySearchItemDto
{
    public string MediaType { get; set; } = "movie";
    public string WorkType { get; set; } = "movie";
    public int? TmdbId { get; set; }
    public string? ImdbId { get; set; }
    public string? DoubanId { get; set; }
    public string Title { get; set; } = string.Empty;
    public string? OriginalTitle { get; set; }
    public int? ReleaseYear { get; set; }
    public int? RuntimeMinutes { get; set; }
    public int? EpisodeCount { get; set; }
    public string? Overview { get; set; }
    public string? PosterUrl { get; set; }
    public string? PosterProxyUrl { get; set; }
    public string? BackdropUrl { get; set; }
    public string? BackdropProxyUrl { get; set; }
    public List<GatewayRatingDto> Ratings { get; set; } = new();
    public double? Popularity { get; set; }
}

public class GatewaySearchResponse
{
    public string Query { get; set; } = string.Empty;
    public int? Year { get; set; }
    public string MediaType { get; set; } = "any";
    public int Total { get; set; }
    public List<GatewaySearchItemDto> Items { get; set; } = new();
    public GatewayMetaEnvelope? Meta { get; set; }
}

public class GatewayMetadataResponse
{
    public string WorkType { get; set; } = "movie";
    public string MediaType { get; set; } = "movie";
    public int? SeasonNumber { get; set; }
    public int? EpisodeNumber { get; set; }
    public string Title { get; set; } = string.Empty;
    public string? OriginalTitle { get; set; }
    public int? ReleaseYear { get; set; }
    public string? ReleaseDate { get; set; }
    public int? RuntimeMinutes { get; set; }
    public int? SeasonCount { get; set; }
    public int? EpisodeCount { get; set; }
    public List<string> Genres { get; set; } = new();
    public List<string> Countries { get; set; } = new();
    public List<string> Languages { get; set; } = new();
    public string? Summary { get; set; }
    public List<string> Directors { get; set; } = new();
    public List<string> Actors { get; set; } = new();
    public GatewayExternalIdsDto ExternalIds { get; set; } = new();
    public Dictionary<string, string>? CanonicalUrls { get; set; }
    public List<GatewayRatingDto> Ratings { get; set; } = new();
    public List<GatewayArtworkDto> Artworks { get; set; } = new();
    public GatewayMetaEnvelope? Meta { get; set; }
}

public class GatewayBatchRatingRequestItem
{
    [JsonPropertyName("key")]
    public string? Key { get; set; }
    [JsonPropertyName("imdbId")]
    public string? ImdbId { get; set; }
    [JsonPropertyName("tmdbId")]
    public int? TmdbId { get; set; }
    [JsonPropertyName("doubanId")]
    public string? DoubanId { get; set; }
    [JsonPropertyName("mediaType")]
    public string? MediaType { get; set; }
    [JsonPropertyName("seasonNumber")]
    public int? SeasonNumber { get; set; }
}

public class GatewayBatchRatingRequest
{
    [JsonPropertyName("items")]
    public List<GatewayBatchRatingRequestItem> Items { get; set; } = new();
    [JsonPropertyName("includeDouban")]
    public bool IncludeDouban { get; set; } = true;
    [JsonPropertyName("includeTmdb")]
    public bool IncludeTmdb { get; set; } = true;
    [JsonPropertyName("refresh")]
    public bool Refresh { get; set; }
}

public class GatewayBatchRatingResultItem
{
    public string? Key { get; set; }
    public List<GatewayRatingDto> Ratings { get; set; } = new();
    public GatewayMetaEnvelope? Meta { get; set; }
}

public class GatewayBatchRatingResponse
{
    public List<GatewayBatchRatingResultItem> Items { get; set; } = new();
    public GatewayMetaEnvelope? Meta { get; set; }
}

public class MetadataGatewayException : Exception
{
    public HttpStatusCode StatusCode { get; }
    public string ErrorCode { get; }

    public MetadataGatewayException(HttpStatusCode statusCode, string errorCode, string message)
        : base(message)
    {
        StatusCode = statusCode;
        ErrorCode = errorCode;
    }
}

public interface IMetadataGatewayClient
{
    string BaseUrl { get; }
    Task<GatewayHealthDto?> GetHealthAsync(CancellationToken ct = default);
    Task<GatewaySearchResponse> SearchVideosAsync(string query, int? year = null, string mediaType = "any", int limit = 5, bool refresh = false, CancellationToken ct = default);
    Task<GatewayMetadataResponse> GetVideoMetadataAsync(string? imdbId = null, int? tmdbId = null, string? doubanId = null, string? mediaType = null, int? seasonNumber = null, bool refresh = false, CancellationToken ct = default);
    Task<GatewayBatchRatingResponse> GetBatchRatingsAsync(GatewayBatchRatingRequest request, CancellationToken ct = default);
}

/// <summary>
/// Typed LAN HTTP client for AI B's standalone MediaMetadataGateway (frozen contract v0.1.0).
/// </summary>
public class MetadataGatewayClient : IMetadataGatewayClient
{
    private static readonly JsonSerializerOptions JsonOpts = new()
    {
        PropertyNameCaseInsensitive = true
    };

    private readonly HttpClient _http;
    private readonly MetadataGatewayOptions _options;
    private readonly ILogger<MetadataGatewayClient> _logger;

    public string BaseUrl => _options.BaseUrl.TrimEnd('/');

    public MetadataGatewayClient(
        HttpClient http,
        IOptions<MetadataGatewayOptions> options,
        ILogger<MetadataGatewayClient> logger)
    {
        _http = http;
        _options = options.Value;
        _logger = logger;

        if (_http.BaseAddress == null && !string.IsNullOrWhiteSpace(_options.BaseUrl))
        {
            _http.BaseAddress = new Uri(BaseUrl + "/");
        }
        _http.Timeout = TimeSpan.FromSeconds(Math.Clamp(_options.TimeoutSeconds, 3, 60));
        if (!string.IsNullOrWhiteSpace(_options.ApiKey) && !_http.DefaultRequestHeaders.Contains("X-API-Key"))
        {
            _http.DefaultRequestHeaders.Add("X-API-Key", _options.ApiKey);
        }
    }

    public async Task<GatewayHealthDto?> GetHealthAsync(CancellationToken ct = default)
    {
        try
        {
            return await _http.GetFromJsonAsync<GatewayHealthDto>("health", JsonOpts, ct);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "MetadataGateway /health failed at {BaseUrl}", BaseUrl);
            return null;
        }
    }

    public async Task<GatewaySearchResponse> SearchVideosAsync(
        string query,
        int? year = null,
        string mediaType = "any",
        int limit = 5,
        bool refresh = false,
        CancellationToken ct = default)
    {
        var qs = new List<string>
        {
            $"query={Uri.EscapeDataString(query)}",
            $"mediaType={Uri.EscapeDataString(string.IsNullOrWhiteSpace(mediaType) ? "any" : mediaType)}",
            $"limit={Math.Clamp(limit, 1, 20)}",
            $"refresh={(refresh ? "true" : "false")}"
        };
        if (year.HasValue && year.Value > 1880)
        {
            qs.Add($"year={year.Value}");
        }

        using var resp = await _http.GetAsync($"v1/videos/search?{string.Join("&", qs)}", ct);
        return await ReadOrThrowAsync<GatewaySearchResponse>(resp, ct);
    }

    public async Task<GatewayMetadataResponse> GetVideoMetadataAsync(
        string? imdbId = null,
        int? tmdbId = null,
        string? doubanId = null,
        string? mediaType = null,
        int? seasonNumber = null,
        bool refresh = false,
        CancellationToken ct = default)
    {
        if (tmdbId.HasValue && string.IsNullOrWhiteSpace(mediaType))
        {
            throw new MetadataGatewayException(
                HttpStatusCode.BadRequest,
                "INVALID_PARAMETER",
                "mediaType ('movie' or 'tv') is required when tmdbId is specified.");
        }

        var qs = new List<string>();
        if (!string.IsNullOrWhiteSpace(imdbId)) qs.Add($"imdbId={Uri.EscapeDataString(imdbId)}");
        if (tmdbId.HasValue) qs.Add($"tmdbId={tmdbId.Value}");
        if (!string.IsNullOrWhiteSpace(doubanId)) qs.Add($"doubanId={Uri.EscapeDataString(doubanId)}");
        if (!string.IsNullOrWhiteSpace(mediaType)) qs.Add($"mediaType={Uri.EscapeDataString(mediaType)}");
        if (seasonNumber.HasValue) qs.Add($"seasonNumber={seasonNumber.Value}");
        qs.Add($"refresh={(refresh ? "true" : "false")}");

        if (string.IsNullOrWhiteSpace(imdbId) && !tmdbId.HasValue && string.IsNullOrWhiteSpace(doubanId))
        {
            throw new MetadataGatewayException(
                HttpStatusCode.BadRequest,
                "INVALID_PARAMETER",
                "At least one of imdbId, tmdbId, or doubanId is required.");
        }

        using var resp = await _http.GetAsync($"v1/videos/metadata?{string.Join("&", qs)}", ct);
        return await ReadOrThrowAsync<GatewayMetadataResponse>(resp, ct);
    }

    public async Task<GatewayBatchRatingResponse> GetBatchRatingsAsync(
        GatewayBatchRatingRequest request,
        CancellationToken ct = default)
    {
        using var resp = await _http.PostAsJsonAsync("v1/videos/ratings/batch", request, ct);
        return await ReadOrThrowAsync<GatewayBatchRatingResponse>(resp, ct);
    }

    private static async Task<T> ReadOrThrowAsync<T>(HttpResponseMessage resp, CancellationToken ct)
    {
        if (resp.IsSuccessStatusCode)
        {
            var data = await resp.Content.ReadFromJsonAsync<T>(JsonOpts, ct);
            if (data == null)
            {
                throw new MetadataGatewayException(HttpStatusCode.BadGateway, "EMPTY_RESPONSE", "MetadataGateway returned empty JSON body.");
            }
            return data;
        }

        var raw = await resp.Content.ReadAsStringAsync(ct);
        string code = $"HTTP_{(int)resp.StatusCode}";
        string message = string.IsNullOrWhiteSpace(raw) ? resp.ReasonPhrase ?? "Gateway error" : raw;
        try
        {
            using var doc = JsonDocument.Parse(raw);
            if (doc.RootElement.TryGetProperty("error", out var errObj))
            {
                if (errObj.TryGetProperty("code", out var c)) code = c.GetString() ?? code;
                if (errObj.TryGetProperty("message", out var m)) message = m.GetString() ?? message;
            }
        }
        catch
        {
            // Keep fallback message
        }

        throw new MetadataGatewayException(resp.StatusCode, code, message);
    }
}
