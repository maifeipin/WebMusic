using System.Text.Json;

namespace WebMusic.Backend.Services.StorageRead;

public static class StorageReadMode
{
    public const string Smb = "smb";
    public const string Auto = "auto";
}

public static class StorageReadBackend
{
    public const string Smb = "smb";
    public const string Local = "local";
}

/// <summary>
/// Deployment-level mapping from a logical storage source (bound by StorageEndpointId or
/// explicit ScanSourceId) to an existing OS mount point. The application never mounts shares;
/// it only inspects whether the configured mount exists and matches the expected host/share.
/// </summary>
public sealed class LocalMountMapping
{
    public int? StorageEndpointId { get; set; }
    public int? ScanSourceId { get; set; }
    public string ExpectedHost { get; set; } = string.Empty;
    public string ExpectedShare { get; set; } = string.Empty;
    public string MountRoot { get; set; } = string.Empty;
    public string? SourceBaseDir { get; set; }
}

/// <summary>
/// Global configuration for read-only storage backend routing.
/// Defaults to "smb" so no local mount is ever attempted unless explicitly opted in with "auto"
/// and a verified mount mapping.
/// </summary>
public sealed class StorageReadOptions
{
    public const string ModeEnvVar = "STORAGE_READ_MODE";
    public const string MountsJsonEnvVar = "STORAGE_LOCAL_MOUNTS_JSON";
    public const string MountCacheTtlEnvVar = "STORAGE_MOUNT_CACHE_TTL_SECONDS";

    /// <summary>
    /// Routing mode: "smb" (global default) or "auto" (try verified local mount, fallback to SMB).
    /// </summary>
    public string Mode { get; set; } = StorageReadMode.Smb;

    /// <summary>Mount health cache TTL in seconds.</summary>
    public int MountHealthCacheTtlSeconds { get; set; } = 30;

    /// <summary>Explicit deployment-configured local mount mappings.</summary>
    public List<LocalMountMapping> LocalMounts { get; set; } = new();

    public bool IsAutoMode =>
        string.Equals(Mode?.Trim(), StorageReadMode.Auto, StringComparison.OrdinalIgnoreCase);

    public string NormalizedMode => IsAutoMode ? StorageReadMode.Auto : StorageReadMode.Smb;

    public static StorageReadOptions LoadFromConfiguration(IConfiguration configuration, ILogger? logger = null)
    {
        var options = new StorageReadOptions();
        configuration.GetSection("StorageRead").Bind(options);

        var envMode = Environment.GetEnvironmentVariable(ModeEnvVar);
        if (!string.IsNullOrWhiteSpace(envMode))
        {
            options.Mode = envMode.Trim();
        }

        var envTtl = Environment.GetEnvironmentVariable(MountCacheTtlEnvVar);
        if (!string.IsNullOrWhiteSpace(envTtl) && int.TryParse(envTtl.Trim(), out var ttl))
        {
            options.MountHealthCacheTtlSeconds = ttl;
        }

        var envMounts = Environment.GetEnvironmentVariable(MountsJsonEnvVar);
        if (!string.IsNullOrWhiteSpace(envMounts))
        {
            try
            {
                var parsed = JsonSerializer.Deserialize<List<LocalMountMapping>>(
                    envMounts,
                    new JsonSerializerOptions { PropertyNameCaseInsensitive = true });
                if (parsed != null)
                {
                    options.LocalMounts = parsed;
                }
            }
            catch (Exception ex)
            {
                logger?.LogWarning(
                    "Failed to parse {EnvVar}; ignoring local mount mappings and staying on SMB ({Error})",
                    MountsJsonEnvVar, ex.Message);
                options.LocalMounts = new List<LocalMountMapping>();
            }
        }

        options.Mode = options.NormalizedMode;
        options.MountHealthCacheTtlSeconds = Math.Clamp(options.MountHealthCacheTtlSeconds, 1, 3600);
        options.LocalMounts ??= new List<LocalMountMapping>();
        return options;
    }
}
