using SMBLibrary.Client;
using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services.StorageRead;

public sealed record StorageOpenResult(
    Stream Stream,
    string Backend,
    string ResolvedPath,
    bool UsedEndpointPath);

/// <summary>
/// Disposable read-only storage session for a batch/run. Owns backend selection ("local" vs "smb"),
/// SMB session lifecycle and backoff, and per-session fallback from local mount to SMB.
/// </summary>
public interface IStorageReadSession : IDisposable
{
    /// <summary>Currently active backend for this session: "local" or "smb".</summary>
    string ActiveBackend { get; }

    /// <summary>Human-readable reason why SMB was chosen or fallen back to (never contains credentials).</summary>
    string? FallbackReason { get; }

    /// <summary>Number of SMB session connects/reconnects performed by this session.</summary>
    int ReconnectCount { get; }

    /// <summary>True when the underlying SMB session experienced a session-level error and needs rebuild.</summary>
    bool IsSmbSessionSuspect { get; }

    /// <summary>
    /// Ensures the active backend is ready. For "local" returns true immediately; for "smb" connects
    /// or rebuilds the SMB session using unified backoff (session failures use [1000,3000,5000,10000]).
    /// </summary>
    bool EnsureReady(string why, bool isSessionFailure = false);

    /// <summary>Opens a readable stream for the given media file on the session's active backend.</summary>
    StorageOpenResult OpenRead(MediaFile media);

    /// <summary>Marks the current SMB session as suspect so the next reconnect uses session-failure backoff.</summary>
    void MarkSmbSessionSuspect();

    /// <summary>
    /// Switches this session from "local" to "smb", optionally invalidating the mount health cache
    /// so future sessions re-check mount health, then establishes an SMB session.
    /// </summary>
    bool FallbackToSmb(string reason, bool invalidateMount = true);
}

public interface IStorageReadRouter
{
    /// <summary>
    /// V1 eligibility guard: only source 22 is eligible for local read routing; source 19 and all
    /// other sources are explicitly excluded and always stay on SMB.
    /// </summary>
    bool IsLocalRoutingEligible(ScanSource source);

    IStorageReadSession OpenReadSession(
        ScanSource source,
        ISmbService smb,
        CancellationToken ct,
        bool allowLocalRouting = false);
}

public sealed class StorageReadRouter : IStorageReadRouter
{
    public const int V1EligibleSourceId = 22;
    public const int ExplicitlyExcludedSourceId = 19;

    internal static readonly int[] SessionFailureBackoffMs = { 1000, 3000, 5000, 10000 };
    internal static readonly int[] NormalConnectBackoffMs = { 0, 2000, 5000, 10000 };

    private readonly StorageReadOptions _options;
    private readonly IMountProbe _mountProbe;
    private readonly ILogger<StorageReadRouter> _logger;
    private readonly Action<int, CancellationToken> _delayAction;
    private readonly Func<string, Stream> _localStreamFactory;
    private readonly Func<SMB2FileStore, string, Stream> _smbStreamFactory;

    public StorageReadRouter(
        StorageReadOptions options,
        IMountProbe mountProbe,
        ILogger<StorageReadRouter> logger)
        : this(
            options,
            mountProbe,
            logger,
            DefaultDelay,
            DefaultLocalStreamFactory,
            DefaultSmbStreamFactory)
    {
    }

    internal StorageReadRouter(
        StorageReadOptions options,
        IMountProbe mountProbe,
        ILogger<StorageReadRouter> logger,
        Action<int, CancellationToken>? delayAction = null,
        Func<string, Stream>? localStreamFactory = null,
        Func<SMB2FileStore, string, Stream>? smbStreamFactory = null)
    {
        _options = options;
        _mountProbe = mountProbe;
        _logger = logger;
        _delayAction = delayAction ?? DefaultDelay;
        _localStreamFactory = localStreamFactory ?? DefaultLocalStreamFactory;
        _smbStreamFactory = smbStreamFactory ?? DefaultSmbStreamFactory;
    }

    public bool IsLocalRoutingEligible(ScanSource source) =>
        source.Id == V1EligibleSourceId && source.Id != ExplicitlyExcludedSourceId;

    public IStorageReadSession OpenReadSession(
        ScanSource source,
        ISmbService smb,
        CancellationToken ct,
        bool allowLocalRouting = false)
    {
        string initialBackend = StorageReadBackend.Smb;
        string? fallbackReason = null;
        LocalMountMapping? matchedMapping = null;
        string? canonicalMountRoot = null;

        if (!allowLocalRouting)
        {
            fallbackReason = "local routing not enabled for caller";
        }
        else if (!IsLocalRoutingEligible(source))
        {
            fallbackReason = $"source {source.Id} excluded from v1 local routing";
        }
        else if (!_options.IsAutoMode)
        {
            fallbackReason = $"storage read mode is '{_options.NormalizedMode}'";
        }
        else
        {
            matchedMapping = FindMapping(source);
            if (matchedMapping == null)
            {
                fallbackReason = $"no local mount mapping configured for source {source.Id}";
            }
            else if (!VerifySourceMatchesMapping(source, matchedMapping, out var mismatchReason))
            {
                fallbackReason = mismatchReason;
                matchedMapping = null;
            }
            else
            {
                var probe = _mountProbe.CheckMount(
                    matchedMapping.MountRoot,
                    matchedMapping.ExpectedHost,
                    matchedMapping.ExpectedShare);

                if (probe.IsAvailable && !string.IsNullOrEmpty(probe.CanonicalMountRoot))
                {
                    initialBackend = StorageReadBackend.Local;
                    canonicalMountRoot = probe.CanonicalMountRoot;
                }
                else
                {
                    fallbackReason = $"mount unavailable ({probe.Reason ?? "unknown"})";
                }
            }
        }

        if (initialBackend == StorageReadBackend.Local)
        {
            _logger.LogInformation(
                "Storage read session opened: source={SourceId} mode={Mode} backend={Backend} mountRoot={MountRoot} target={Host}/{Share}",
                source.Id, _options.NormalizedMode, initialBackend, canonicalMountRoot,
                StoragePathMapper.NormalizeHost(matchedMapping!.ExpectedHost),
                StoragePathMapper.NormalizeShare(matchedMapping.ExpectedShare));
        }
        else
        {
            _logger.LogInformation(
                "Storage read session opened: source={SourceId} mode={Mode} backend={Backend} reason={Reason}",
                source.Id, _options.NormalizedMode, initialBackend, fallbackReason ?? "default smb");
        }

        return new StorageReadSession(
            source,
            smb,
            _mountProbe,
            _logger,
            ct,
            initialBackend,
            fallbackReason,
            matchedMapping,
            canonicalMountRoot,
            _delayAction,
            _localStreamFactory,
            _smbStreamFactory);
    }

    private LocalMountMapping? FindMapping(ScanSource source)
    {
        if (_options.LocalMounts == null || _options.LocalMounts.Count == 0) return null;

        // First match by explicit ScanSourceId; endpoint-level matching is also checked per-file
        // when StorageEndpointId is configured on the mapping.
        foreach (var mapping in _options.LocalMounts)
        {
            if (mapping.ScanSourceId.HasValue && mapping.ScanSourceId.Value == source.Id)
            {
                return mapping;
            }
        }

        // If a mapping is bound only by StorageEndpointId, allow matching when host/share match source.
        SmbService.ParseSourcePath(source, out var server, out var share, out _);
        var sourceHost = StoragePathMapper.NormalizeHost(server);
        var sourceShare = StoragePathMapper.NormalizeShare(share);

        foreach (var mapping in _options.LocalMounts)
        {
            if (mapping.StorageEndpointId.HasValue && !mapping.ScanSourceId.HasValue)
            {
                var expHost = StoragePathMapper.NormalizeHost(mapping.ExpectedHost);
                var expShare = StoragePathMapper.NormalizeShare(mapping.ExpectedShare);
                if (string.Equals(sourceHost, expHost, StringComparison.OrdinalIgnoreCase) &&
                    string.Equals(sourceShare, expShare, StringComparison.OrdinalIgnoreCase))
                {
                    return mapping;
                }
            }
        }

        return null;
    }

    private static bool VerifySourceMatchesMapping(
        ScanSource source,
        LocalMountMapping mapping,
        out string? mismatchReason)
    {
        SmbService.ParseSourcePath(source, out var server, out var share, out _);
        var actualHost = StoragePathMapper.NormalizeHost(server);
        var actualShare = StoragePathMapper.NormalizeShare(share);
        var expectedHost = StoragePathMapper.NormalizeHost(mapping.ExpectedHost);
        var expectedShare = StoragePathMapper.NormalizeShare(mapping.ExpectedShare);

        if (string.IsNullOrEmpty(expectedHost) || string.IsNullOrEmpty(expectedShare))
        {
            mismatchReason = "mount mapping missing expected host or share";
            return false;
        }

        if (!string.Equals(actualHost, expectedHost, StringComparison.OrdinalIgnoreCase) ||
            !string.Equals(actualShare, expectedShare, StringComparison.OrdinalIgnoreCase))
        {
            mismatchReason = $"source host/share mismatch: actual={actualHost}/{actualShare} expected={expectedHost}/{expectedShare}";
            return false;
        }

        mismatchReason = null;
        return true;
    }

    private static void DefaultDelay(int delayMs, CancellationToken ct) =>
        Task.Delay(delayMs, ct).GetAwaiter().GetResult();

    private static Stream DefaultLocalStreamFactory(string fullPath) =>
        new FileStream(
            fullPath,
            FileMode.Open,
            FileAccess.Read,
            FileShare.ReadWrite | FileShare.Delete,
            bufferSize: 65536,
            FileOptions.SequentialScan);

    private static Stream DefaultSmbStreamFactory(SMB2FileStore store, string smbPath) =>
        new SmbSessionStream(store, smbPath);

    private sealed class StorageReadSession : IStorageReadSession
    {
        private readonly ScanSource _source;
        private readonly ISmbService _smb;
        private readonly IMountProbe _mountProbe;
        private readonly ILogger _logger;
        private readonly CancellationToken _ct;
        private readonly LocalMountMapping? _mapping;
        private readonly string? _canonicalMountRoot;
        private readonly Action<int, CancellationToken> _delayAction;
        private readonly Func<string, Stream> _localStreamFactory;
        private readonly Func<SMB2FileStore, string, Stream> _smbStreamFactory;

        private ISMBClient? _client;
        private SMB2FileStore? _store;
        private bool _disposed;

        public string ActiveBackend { get; private set; }
        public string? FallbackReason { get; private set; }
        public int ReconnectCount { get; private set; }
        public bool IsSmbSessionSuspect { get; private set; }

        public StorageReadSession(
            ScanSource source,
            ISmbService smb,
            IMountProbe mountProbe,
            ILogger logger,
            CancellationToken ct,
            string initialBackend,
            string? fallbackReason,
            LocalMountMapping? mapping,
            string? canonicalMountRoot,
            Action<int, CancellationToken> delayAction,
            Func<string, Stream> localStreamFactory,
            Func<SMB2FileStore, string, Stream> smbStreamFactory)
        {
            _source = source;
            _smb = smb;
            _mountProbe = mountProbe;
            _logger = logger;
            _ct = ct;
            ActiveBackend = initialBackend;
            FallbackReason = fallbackReason;
            _mapping = mapping;
            _canonicalMountRoot = canonicalMountRoot;
            _delayAction = delayAction;
            _localStreamFactory = localStreamFactory;
            _smbStreamFactory = smbStreamFactory;
        }

        public bool EnsureReady(string why, bool isSessionFailure = false)
        {
            if (ActiveBackend == StorageReadBackend.Local)
            {
                return true;
            }

            return ConnectSmbWithRetry(why, isSessionFailure);
        }

        public StorageOpenResult OpenRead(MediaFile media)
        {
            if (ActiveBackend == StorageReadBackend.Local)
            {
                if (_mapping == null || string.IsNullOrEmpty(_canonicalMountRoot))
                {
                    throw new LocalMountReadException("local mount mapping missing in session", invalidateMount: true);
                }

                // Re-check mount health via the TTL-cached probe before opening each local file so
                // a mid-run CIFS unmount cannot silently read an underlying local file of the same name.
                var liveProbe = _mountProbe.CheckMount(
                    _mapping.MountRoot,
                    _mapping.ExpectedHost,
                    _mapping.ExpectedShare);
                if (!liveProbe.IsAvailable || string.IsNullOrEmpty(liveProbe.CanonicalMountRoot))
                {
                    throw new LocalMountReadException(
                        $"mount became unavailable during session ({liveProbe.Reason ?? "unknown"})",
                        invalidateMount: true);
                }
                var activeCanonicalRoot = liveProbe.CanonicalMountRoot;

                // Enforce StorageEndpointId binding:
                // - If mapping is bound ONLY by StorageEndpointId (no ScanSourceId), require media to carry that exact StorageEndpointId.
                // - If mapping has StorageEndpointId and media also has StorageEndpointId, require them to match.
                if (_mapping.StorageEndpointId.HasValue)
                {
                    if (!_mapping.ScanSourceId.HasValue && media.StorageEndpointId != _mapping.StorageEndpointId.Value)
                    {
                        throw new LocalMountReadException(
                            $"endpoint-only mapping requires StorageEndpointId={_mapping.StorageEndpointId.Value} (media has {media.StorageEndpointId?.ToString() ?? "null"})",
                            invalidateMount: false);
                    }
                    if (media.StorageEndpointId.HasValue && media.StorageEndpointId.Value != _mapping.StorageEndpointId.Value)
                    {
                        throw new LocalMountReadException(
                            $"endpoint id mismatch: media={media.StorageEndpointId.Value} mapping={_mapping.StorageEndpointId.Value}",
                            invalidateMount: false);
                    }
                }

                var resolution = StoragePathMapper.ResolveLocalPath(_source, media, _mapping, activeCanonicalRoot);
                if (!resolution.Success || string.IsNullOrEmpty(resolution.LocalFullPath))
                {
                    throw new LocalMountReadException(
                        resolution.FailureReason ?? "local path resolution failed",
                        invalidateMount: false);
                }

                try
                {
                    var stream = _localStreamFactory(resolution.LocalFullPath);
                    return new StorageOpenResult(
                        stream,
                        StorageReadBackend.Local,
                        resolution.LocalFullPath,
                        resolution.Identity?.UsedEndpointPath ?? false);
                }
                catch (FileNotFoundException)
                {
                    // File missing on local mount: could be stale mount or missing file; fallback to SMB
                    // to confirm against authoritative NAS before declaring missing.
                    throw new LocalMountReadException(
                        $"local file not found: {resolution.LocalFullPath}",
                        invalidateMount: false);
                }
                catch (DirectoryNotFoundException)
                {
                    throw new LocalMountReadException(
                        $"local directory not found: {resolution.LocalFullPath}",
                        invalidateMount: true);
                }
                catch (IOException ex)
                {
                    throw new LocalMountReadException(
                        $"local open IO failure: {ex.Message}",
                        invalidateMount: true,
                        innerException: ex);
                }
                catch (UnauthorizedAccessException ex)
                {
                    throw new LocalMountReadException(
                        $"local open access denied: {ex.Message}",
                        invalidateMount: true,
                        innerException: ex);
                }
            }

            if (_store == null)
            {
                throw new InvalidOperationException("no SMB session");
            }

            if (!StoragePathMapper.TryResolveSmbPath(_source, media, out var smbPath, out var usedEndpoint, out var smbError))
            {
                throw new IOException(smbError ?? "unable to resolve SMB path");
            }

            var smbStream = _smbStreamFactory(_store, smbPath);
            return new StorageOpenResult(smbStream, StorageReadBackend.Smb, smbPath, usedEndpoint);
        }

        public void MarkSmbSessionSuspect()
        {
            IsSmbSessionSuspect = true;
        }

        public bool FallbackToSmb(string reason, bool invalidateMount = true)
        {
            if (ActiveBackend == StorageReadBackend.Smb)
            {
                return _store != null || ConnectSmbWithRetry("fallback-ensure", isSessionFailure: false);
            }

            ActiveBackend = StorageReadBackend.Smb;
            FallbackReason = reason;

            if (invalidateMount && _mapping != null && !string.IsNullOrWhiteSpace(_mapping.MountRoot))
            {
                _mountProbe.InvalidateMount(_mapping.MountRoot, reason);
            }

            _logger.LogWarning(
                "Storage read session falling back from local to smb: source={SourceId} invalidateMountCache={Invalidate} reason={Reason}",
                _source.Id, invalidateMount, reason);

            return ConnectSmbWithRetry("local-fallback", isSessionFailure: false);
        }

        private bool ConnectSmbWithRetry(string why, bool isSessionFailure)
        {
            DisconnectSmb();

            var delays = isSessionFailure ? SessionFailureBackoffMs : NormalConnectBackoffMs;
            for (var attempt = 0; attempt < delays.Length; attempt++)
            {
                if (delays[attempt] > 0)
                {
                    _logger.LogWarning(
                        "SMB connect retry {Attempt}/{Total} in {Delay} ms ({Why})",
                        attempt, delays.Length - 1, delays[attempt], why);
                    try
                    {
                        _delayAction(delays[attempt], _ct);
                    }
                    catch
                    {
                        return false;
                    }
                }

                try
                {
                    if (_smb.Connect(_source, out var client, out var store))
                    {
                        _client = client;
                        _store = store;
                        IsSmbSessionSuspect = false;
                        ReconnectCount++;
                        _logger.LogInformation("SMB session established ({Why})", why);
                        return true;
                    }
                }
                catch (Exception ex)
                {
                    _logger.LogWarning(
                        "SMB connect threw ({Why}): {Type}: {Message}",
                        why, ex.GetType().Name, ex.Message);
                }
            }

            _logger.LogError("SMB connect failed after {Attempts} attempts ({Why})", delays.Length, why);
            return false;
        }

        private void DisconnectSmb()
        {
            if (_client == null) return;
            try
            {
                _smb.Disconnect(_client);
            }
            catch (Exception ex)
            {
                _logger.LogDebug("disconnect threw: {Message}", ex.Message);
            }
            _client = null;
            _store = null;
        }

        public void Dispose()
        {
            if (_disposed) return;
            _disposed = true;
            DisconnectSmb();
        }
    }
}

public sealed class LocalMountReadException : IOException
{
    public bool InvalidateMount { get; }

    public LocalMountReadException(string message, bool invalidateMount, Exception? innerException = null)
        : base(message, innerException)
    {
        InvalidateMount = invalidateMount;
    }
}
