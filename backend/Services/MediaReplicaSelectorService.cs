using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services;

/// <summary>
/// Selects the best playable physical <see cref="MediaFile"/> replica for a logical <see cref="MediaItem"/>.
///
/// Priority convention (consistent with <see cref="MediaCatalogService"/> and <see cref="AutoTagRule"/>):
///   Lower numeric <see cref="StorageEndpoint.Priority"/> = higher preference
///   (e.g. 10 = primary NAS, 100 = default / legacy ScanSource fallback, 200 = backup NAS).
///
/// Within the same storage priority, replicas are ranked by descending quality score:
///   - Audio: DSD &gt; Hi-Res Lossless (24-bit or &gt;48kHz FLAC/WAV/ALAC) &gt; Standard Lossless (FLAC/WAV/ALAC)
///            &gt; High-bitrate lossy (Opus/AAC/MP3) &gt; Low-bitrate lossy.
///   - Video: Higher resolution (4K &gt; 1440p &gt; 1080p &gt; 720p &gt; 480p) &gt; higher bitrate &gt; higher FPS.
/// </summary>
public interface IMediaReplicaSelectorService
{
    /// <summary>
    /// Returns the single best online playable <see cref="MediaFile"/> replica for <paramref name="mediaItemId"/>
    /// visible to <paramref name="userId"/>, or <c>null</c> if none is online and accessible.
    /// </summary>
    Task<MediaFile?> SelectBestPlayableFileAsync(
        int mediaItemId,
        int userId,
        bool isAdmin = false,
        CancellationToken cancellationToken = default);

    /// <summary>
    /// Returns all online playable <see cref="MediaFile"/> replicas for <paramref name="mediaItemId"/>
    /// visible to <paramref name="userId"/>, ordered from most preferred to least preferred
    /// so callers can gracefully fall back to a backup NAS replica on runtime open failure.
    /// </summary>
    Task<IReadOnlyList<MediaFile>> GetOrderedPlayableFilesAsync(
        int mediaItemId,
        int userId,
        bool isAdmin = false,
        CancellationToken cancellationToken = default);

    /// <summary>
    /// Resolves the best playable <see cref="MediaFile"/> starting from a legacy <paramref name="mediaFileId"/>.
    /// If the requested file is online and accessible it is returned directly; otherwise, if it belongs
    /// to a <see cref="MediaItem"/>, falls back to the best online replica for that item.
    /// </summary>
    Task<MediaFile?> ResolvePlayableFileForMediaFileAsync(
        int mediaFileId,
        int userId,
        bool isAdmin = false,
        CancellationToken cancellationToken = default);
}

public class MediaReplicaSelectorService : IMediaReplicaSelectorService
{
    /// <summary>
    /// Default priority assigned to legacy <see cref="MediaFile"/> rows whose
    /// <see cref="MediaFile.StorageEndpointId"/> is <c>null</c> (ScanSource fallback).
    /// Lower numeric priority = higher preference.
    /// </summary>
    public const int DefaultLegacyPriority = 100;

    private static readonly HashSet<string> DsdExtensions = new(StringComparer.OrdinalIgnoreCase)
    {
        ".dsf", ".dff", ".dsd"
    };

    private static readonly HashSet<string> LosslessExtensions = new(StringComparer.OrdinalIgnoreCase)
    {
        ".flac", ".wav", ".aiff", ".aif", ".alac", ".ape", ".wv"
    };

    private static readonly HashSet<string> LossyExtensions = new(StringComparer.OrdinalIgnoreCase)
    {
        ".mp3", ".m4a", ".aac", ".ogg", ".opus", ".wma"
    };

    private readonly AppDbContext _db;

    public MediaReplicaSelectorService(AppDbContext db)
    {
        _db = db;
    }

    public async Task<MediaFile?> SelectBestPlayableFileAsync(
        int mediaItemId,
        int userId,
        bool isAdmin = false,
        CancellationToken cancellationToken = default)
    {
        var ordered = await GetOrderedPlayableFilesAsync(mediaItemId, userId, isAdmin, cancellationToken);
        return ordered.Count > 0 ? ordered[0] : null;
    }

    public async Task<IReadOnlyList<MediaFile>> GetOrderedPlayableFilesAsync(
        int mediaItemId,
        int userId,
        bool isAdmin = false,
        CancellationToken cancellationToken = default)
    {
        var candidates = await _db.MediaFiles
            .AsNoTracking()
            .Include(m => m.StorageEndpoint)
            .Include(m => m.ScanSource)
                .ThenInclude(s => s!.StorageCredential)
            .Where(m => m.MediaItemId == mediaItemId && !m.IsDeleted)
            .ToListAsync(cancellationToken);

        return candidates
            .Where(m => IsReplicaOnlineAndAccessible(m, userId, isAdmin))
            .OrderBy(GetEffectivePriority)
            .ThenByDescending(ComputeQualityScore)
            .ThenByDescending(m => m.BitrateKbps ?? 0)
            .ThenByDescending(m => m.SizeBytes)
            .ThenBy(m => m.Id)
            .ToList();
    }

    public async Task<MediaFile?> ResolvePlayableFileForMediaFileAsync(
        int mediaFileId,
        int userId,
        bool isAdmin = false,
        CancellationToken cancellationToken = default)
    {
        var requested = await _db.MediaFiles
            .AsNoTracking()
            .Include(m => m.StorageEndpoint)
            .Include(m => m.ScanSource)
                .ThenInclude(s => s!.StorageCredential)
            .FirstOrDefaultAsync(m => m.Id == mediaFileId, cancellationToken);

        if (requested == null) return null;

        if (IsReplicaOnlineAndAccessible(requested, userId, isAdmin))
        {
            return requested;
        }

        if (requested.MediaItemId.HasValue)
        {
            return await SelectBestPlayableFileAsync(requested.MediaItemId.Value, userId, isAdmin, cancellationToken);
        }

        return null;
    }

    /// <summary>
    /// Checks whether a replica is online (both <see cref="MediaFile.FileStatus"/> == "Online"
    /// and its <see cref="StorageEndpoint.IsOnline"/> == true when bound) and accessible to the user.
    /// </summary>
    public static bool IsReplicaOnlineAndAccessible(MediaFile file, int userId, bool isAdmin)
    {
        if (file.IsDeleted) return false;
        if (!string.Equals(file.FileStatus, "Online", StringComparison.OrdinalIgnoreCase)) return false;

        if (file.StorageEndpointId.HasValue)
        {
            if (file.StorageEndpoint == null) return false;
            if (!file.StorageEndpoint.IsOnline) return false;
            return isAdmin || file.StorageEndpoint.UserId == null || file.StorageEndpoint.UserId == userId;
        }

        // Legacy ScanSource fallback when StorageEndpointId is null
        if (file.ScanSource == null) return false;
        return isAdmin || file.ScanSource.UserId == null || file.ScanSource.UserId == userId;
    }

    /// <summary>
    /// Returns the effective storage priority for ordering (lower numeric value = higher preference).
    /// </summary>
    public static int GetEffectivePriority(MediaFile file)
        => file.StorageEndpoint?.Priority ?? DefaultLegacyPriority;

    /// <summary>
    /// Computes a deterministic quality score for ranking replicas within the same storage priority.
    /// Higher score = higher quality.
    ///
    /// Audio tiers:
    ///   - DSD (.dsf/.dff/.dsd / codec dsd):              1000+
    ///   - Hi-Res Lossless (24-bit+ or &gt;48kHz):         850..999
    ///   - Standard Lossless (FLAC/WAV/ALAC/AIFF/APE/WV): 700..849
    ///   - Lossy (Opus/AAC/M4A/OGG/MP3):                  300..665 (scaled by bitrate + codec efficiency)
    ///   - Unknown audio:                                 100..299
    ///
    /// Video tiers:
    ///   - 4K / 2160p+: 800, 1440p: 650, 1080p: 500, 720p: 350, 480p: 200, SD: 100
    ///   - Plus bitrate bonus (up to +150) and high-FPS bonus (+15 for &gt;= 50fps).
    /// </summary>
    public static int ComputeQualityScore(MediaFile file)
    {
        var isVideo = string.Equals(file.MediaType, "Video", StringComparison.OrdinalIgnoreCase) ||
                      MediaFileFilter.IsSupportedVideoFile(file.FilePath);

        return isVideo ? ComputeVideoQualityScore(file) : ComputeAudioQualityScore(file);
    }

    private static int ComputeAudioQualityScore(MediaFile file)
    {
        var ext = Path.GetExtension(file.FilePath ?? string.Empty).ToLowerInvariant();
        var container = (file.Container ?? string.Empty).Trim().ToLowerInvariant();
        var codec = (file.AudioCodec ?? string.Empty).Trim().ToLowerInvariant();
        var effectiveBitrate = EstimateBitrateKbps(file);

        // 1. DSD
        if (DsdExtensions.Contains(ext) ||
            container is "dsf" or "dff" or "dsd" ||
            codec.Contains("dsd", StringComparison.Ordinal))
        {
            var sampleBonus = file.SampleRateHz.HasValue ? Math.Min(file.SampleRateHz.Value / 100_000, 100) : 0;
            return 1000 + sampleBonus;
        }

        // 2. Lossless (Hi-Res vs Standard)
        var isLossless = LosslessExtensions.Contains(ext) ||
                         container is "flac" or "wav" or "aiff" or "alac" or "ape" or "wv" ||
                         codec is "flac" or "alac" or "pcm" or "ape" or "wavpack" ||
                         codec.StartsWith("pcm_", StringComparison.Ordinal);

        if (isLossless)
        {
            var bitDepth = file.BitDepth ?? 16;
            var sampleRate = file.SampleRateHz ?? 44100;
            var isHiRes = (file.BitDepth.HasValue && file.BitDepth.Value >= 24) ||
                          (file.SampleRateHz.HasValue && file.SampleRateHz.Value > 48000);

            if (isHiRes)
            {
                var rateBonus = Math.Clamp((sampleRate - 48000) / 4000, 0, 80);
                var depthBonus = Math.Clamp((bitDepth - 16) * 2, 0, 32);
                return 850 + rateBonus + depthBonus;
            }

            var bitrateBonus = Math.Clamp(effectiveBitrate / 50, 0, 60);
            return 700 + bitrateBonus;
        }

        // 3. Lossy (Opus / AAC / Vorbis / MP3)
        var isLossy = LossyExtensions.Contains(ext) ||
                      container is "mp3" or "m4a" or "aac" or "ogg" or "opus" or "wma" ||
                      codec is "mp3" or "aac" or "opus" or "vorbis" or "wma";

        if (isLossy)
        {
            var bitrateScore = Math.Clamp(effectiveBitrate, 0, 350);
            var codecBonus = 0;
            if (ext == ".opus" || codec == "opus" || container == "opus")
                codecBonus = 15;
            else if (ext is ".m4a" or ".aac" || codec == "aac" || container is "m4a" or "aac")
                codecBonus = 10;
            else if (ext == ".ogg" || codec == "vorbis" || container == "ogg")
                codecBonus = 5;

            return 300 + bitrateScore + codecBonus;
        }

        // 4. Unknown audio format fallback
        return 100 + Math.Clamp(effectiveBitrate / 2, 0, 150);
    }

    private static int ComputeVideoQualityScore(MediaFile file)
    {
        var height = file.Height ?? 0;
        var width = file.Width ?? 0;
        var pixels = (long)width * height;

        int resolutionScore;
        if (height >= 2160 || pixels >= 7_000_000)
            resolutionScore = 800;
        else if (height >= 1440 || pixels >= 3_200_000)
            resolutionScore = 650;
        else if (height >= 1080 || pixels >= 1_800_000)
            resolutionScore = 500;
        else if (height >= 720 || pixels >= 800_000)
            resolutionScore = 350;
        else if (height >= 480 || pixels >= 250_000)
            resolutionScore = 200;
        else if (height > 0 || width > 0)
            resolutionScore = 100;
        else
            resolutionScore = 50;

        var effectiveBitrate = EstimateBitrateKbps(file);
        var bitrateBonus = Math.Clamp(effectiveBitrate / 100, 0, 150);
        var fpsBonus = file.Fps.HasValue && file.Fps.Value >= 50.0 ? 15 : 0;

        return resolutionScore + bitrateBonus + fpsBonus;
    }

    private static int EstimateBitrateKbps(MediaFile file)
    {
        if (file.BitrateKbps.HasValue && file.BitrateKbps.Value > 0)
        {
            return file.BitrateKbps.Value;
        }

        if (file.Duration.TotalSeconds > 0 && file.SizeBytes > 0)
        {
            return (int)Math.Round(file.SizeBytes * 8.0 / file.Duration.TotalSeconds / 1000.0);
        }

        return 0;
    }
}
