using SMBLibrary.Client;
using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services.StorageRead;

public sealed record StorageOpenResult(
    Stream Stream,
    string Backend,
    string ResolvedPath,
    bool UsedEndpointPath);

public sealed record StorageListResult(
    bool Succeeded,
    List<string> Files,
    string BackendUsed,
    string? FailureReason = null);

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
    /// Returns true when the source has a configured local mount mapping in auto mode.
    /// Unmapped sources automatically stay on SMB without hardcoding source IDs.
    /// </summary>
    bool IsLocalRoutingEligible(ScanSource source);

    /// <summary>Opens a reusable read session (used by batch jobs such as AudioBackfillService).</summary>
    IStorageReadSession OpenReadSession(
        ScanSource source,
        ISmbService smb,
        CancellationToken ct,
        bool allowLocalRouting = true);

    /// <summary>
    /// Opens a single readable stream for a MediaFile (used by streaming, download, etc.),
    /// preferring verified local mount in auto mode and transparently falling back to SMB.
    /// </summary>
    StorageOpenResult? OpenFile(ScanSource source, MediaFile media, ISmbService smb);

    /// <summary>
    /// Opens a single readable stream by share-relative path (used by scanner, file download, SMB image),
    /// preferring verified local mount in auto mode and transparently falling back to SMB.
    /// </summary>
    StorageOpenResult? OpenFile(ScanSource source, string filePath, ISmbService smb);

    /// <summary>
    /// Lists supported media files under <paramref name="source"/> (used by ScannerService),
    /// preferring verified local mount traversal in auto mode and falling back to SMB on mount error.
    /// Returns share-relative forward-slash paths matching <see cref="ISmbService.ListFiles"/>,
    /// along with whether enumeration completed reliably.
    /// </summary>
    StorageListResult ListFiles(ScanSource source, string relativePath, ISmbService smb);

    /// <summary>
    /// Lists one directory level under <paramref name="source"/> for the file browser (FilesController),
    /// preferring verified local mount in auto mode and falling back to SMB on mount error.
    /// </summary>
    List<BrowsableItem> ListContents(ScanSource source, string relativePath, ISmbService smb, out string backendUsed);
}

public sealed class StorageReadRouter : IStorageReadRouter
{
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
        _options.IsAutoMode && FindMapping(source) != null;

    public IStorageReadSession OpenReadSession(
        ScanSource source,
        ISmbService smb,
        CancellationToken ct,
        bool allowLocalRouting = true)
    {
        string initialBackend = StorageReadBackend.Smb;
        string? fallbackReason = null;
        LocalMountMapping? matchedMapping = null;
        string? canonicalMountRoot = null;

        if (!allowLocalRouting)
        {
            fallbackReason = "local routing not enabled for caller";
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

    public StorageOpenResult? OpenFile(ScanSource source, MediaFile media, ISmbService smb)
    {
        if (TryOpenLocal(source, media, out var localResult))
        {
            return localResult;
        }

        if (!StoragePathMapper.TryResolveSmbPath(source, media, out var smbPath, out var usedEndpoint, out var smbError))
        {
            _logger.LogWarning(
                "Storage read OpenFile rejected SMB fallback: source={SourceId} media={MediaId} reason={Reason}",
                source.Id, media.Id, smbError);
            return null;
        }

        var primary = smb.OpenFileWithResult(source, smbPath);
        if (primary.Stream != null)
        {
            return new StorageOpenResult(primary.Stream, StorageReadBackend.Smb, smbPath, usedEndpoint);
        }

        // Historical share-root fallback is strictly restricted to explicit file/path NotFound.
        // Permission denials, sharing violations, network/session drops, or unclassified errors
        // MUST NOT fall back to an alternate path (prevents reading a wrong same-named file).
        if (primary.FailureKind == SmbOpenFailureKind.NotFound &&
            StoragePathMapper.TryResolveShareRootFallbackSmbPath(source, media, smbPath, out var fallbackSmbPath))
        {
            _logger.LogInformation(
                "Storage read OpenFile attempting historical share-root SMB fallback: source={SourceId} media={MediaId} primary={Primary} fallback={Fallback} primaryStatus={Status}",
                source.Id, media.Id, smbPath, fallbackSmbPath, primary.Status);
            var fallback = smb.OpenFileWithResult(source, fallbackSmbPath);
            if (fallback.Stream != null)
            {
                return new StorageOpenResult(fallback.Stream, StorageReadBackend.Smb, fallbackSmbPath, usedEndpoint);
            }
        }
        else if (primary.FailureKind != SmbOpenFailureKind.NotFound)
        {
            _logger.LogWarning(
                "Storage read OpenFile skipped historical share-root SMB fallback due to non-NotFound failure: source={SourceId} media={MediaId} primary={Primary} failureKind={FailureKind} status={Status}",
                source.Id, media.Id, smbPath, primary.FailureKind, primary.Status);
        }

        return null;
    }

    public StorageOpenResult? OpenFile(ScanSource source, string filePath, ISmbService smb)
    {
        var synthetic = new MediaFile
        {
            ScanSourceId = source.Id,
            FilePath = filePath
        };

        if (TryOpenLocal(source, synthetic, out var localResult))
        {
            return localResult;
        }

        var smbStream = smb.OpenFile(source, filePath);
        if (smbStream == null) return null;
        return new StorageOpenResult(smbStream, StorageReadBackend.Smb, filePath.Replace('/', '\\'), UsedEndpointPath: false);
    }

    public StorageListResult ListFiles(ScanSource source, string relativePath, ISmbService smb)
    {
        if (TryGetVerifiedMount(source, out var mapping, out var canonicalMountRoot, out _))
        {
            try
            {
                SmbService.ParseSourcePath(source, out _, out _, out var baseDir);
                var effectiveBase = !string.IsNullOrWhiteSpace(mapping!.SourceBaseDir)
                    ? StoragePathMapper.CombineWithoutDuplicateBaseDir(mapping.SourceBaseDir, baseDir)
                    : StoragePathMapper.NormalizeRelativePath(baseDir);

                var startShareRel = StoragePathMapper.CombineWithoutDuplicateBaseDir(effectiveBase, relativePath);
                var startDir = string.IsNullOrEmpty(startShareRel)
                    ? canonicalMountRoot!
                    : Path.GetFullPath(Path.Combine(canonicalMountRoot!, startShareRel.Replace('/', Path.DirectorySeparatorChar)));

                var canonicalStartDir = ResolveCanonicalDirectoryInsideRoot(startDir, canonicalMountRoot!);
                if (canonicalStartDir != null && Directory.Exists(canonicalStartDir))
                {
                    var results = new List<string>();
                    var visitedDirs = new HashSet<string>(
                        OperatingSystem.IsWindows() ? StringComparer.OrdinalIgnoreCase : StringComparer.Ordinal)
                    {
                        canonicalStartDir
                    };

                    EnumerateLocalMediaRecursive(canonicalMountRoot!, startDir, startShareRel, visitedDirs, results);

                    // Re-verify mount health after traversal so a mid-scan unmount never produces
                    // a truncated listing that would mark healthy files as Missing.
                    var postProbe = _mountProbe.CheckMount(mapping.MountRoot, mapping.ExpectedHost, mapping.ExpectedShare);
                    if (postProbe.IsAvailable)
                    {
                        _logger.LogInformation(
                            "Storage read ListFiles completed via local mount: source={SourceId} mountRoot={MountRoot} count={Count}",
                            source.Id, canonicalMountRoot, results.Count);
                        return new StorageListResult(true, results, StorageReadBackend.Local);
                    }

                    _mountProbe.InvalidateMount(mapping.MountRoot, $"mount lost during ListFiles ({postProbe.Reason ?? "unknown"})");
                    _logger.LogWarning(
                        "Storage read ListFiles falling back to smb: source={SourceId} reason=mount lost during traversal ({Reason})",
                        source.Id, postProbe.Reason);
                }
                else
                {
                    _mountProbe.InvalidateMount(mapping.MountRoot, $"list root directory missing or invalid: {startDir}");
                    _logger.LogWarning(
                        "Storage read ListFiles falling back to smb: source={SourceId} reason=directory missing ({Dir})",
                        source.Id, startDir);
                }
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                _mountProbe.InvalidateMount(mapping!.MountRoot, $"local ListFiles failed: {ex.Message}");
                _logger.LogWarning(
                    "Storage read ListFiles falling back to smb: source={SourceId} reason={Error}",
                    source.Id, ex.Message);
            }
        }

        try
        {
            var smbFiles = smb.ListFiles(source, relativePath).ToList();
            return new StorageListResult(true, smbFiles, StorageReadBackend.Smb);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Storage read ListFiles failed on SMB fallback: source={SourceId}", source.Id);
            return new StorageListResult(false, new List<string>(), StorageReadBackend.Smb, ex.Message);
        }
    }

    public List<BrowsableItem> ListContents(ScanSource source, string relativePath, ISmbService smb, out string backendUsed)
    {
        var normRel = StoragePathMapper.NormalizeRelativePath(relativePath);
        var relSegments = normRel.Split('/', StringSplitOptions.RemoveEmptyEntries);
        var hasTraversal = relSegments.Any(seg => seg == "." || seg == "..");
        if (hasTraversal)
        {
            backendUsed = StorageReadBackend.Smb;
            return new List<BrowsableItem>();
        }

        if (TryGetVerifiedMount(source, out var mapping, out var canonicalMountRoot, out _))
        {
            try
            {
                SmbService.ParseSourcePath(source, out _, out var share, out var baseDir);
                var effectiveBase = !string.IsNullOrWhiteSpace(mapping!.SourceBaseDir)
                    ? StoragePathMapper.CombineWithoutDuplicateBaseDir(mapping.SourceBaseDir, baseDir)
                    : StoragePathMapper.NormalizeRelativePath(baseDir);

                // Resolve the authorized source root (<mountRoot>/<effectiveBase>), checking every segment.
                var canonicalSourceRoot = ResolveDirectoryWalkingSegments(canonicalMountRoot!, effectiveBase, canonicalMountRoot!);
                if (canonicalSourceRoot != null && Directory.Exists(canonicalSourceRoot))
                {
                    // Walk every segment of relativePath from canonicalSourceRoot so intermediate
                    // symlinks escaping the authorized source root are caught and blocked.
                    var canonicalTarget = ResolveDirectoryWalkingSegments(canonicalSourceRoot, normRel, canonicalSourceRoot);
                    if (canonicalTarget == null)
                    {
                        // Path escaped authorized source root (e.g. intermediate symlink); do not fall back to SMB.
                        backendUsed = StorageReadBackend.Local;
                        return new List<BrowsableItem>();
                    }

                    if (Directory.Exists(canonicalTarget))
                    {
                        // Direct join without deduplicating baseDir: a legitimate subfolder named
                        // e.g. "media" inside baseDir "media" must resolve to "media/media".
                        var targetShareRel = JoinRelativeStrict(effectiveBase, normRel);
                        var sharePrefix = StoragePathMapper.NormalizeShare(share);
                        var browseBase = string.IsNullOrEmpty(targetShareRel)
                            ? sharePrefix
                            : $"{sharePrefix}/{targetShareRel}";

                        var items = new List<BrowsableItem>();
                        var dirInfo = new DirectoryInfo(canonicalTarget);
                        foreach (var fsInfo in dirInfo.EnumerateFileSystemInfos())
                        {
                            var name = fsInfo.Name;
                            if (string.IsNullOrEmpty(name) || name == "." || name == ".." ||
                                MediaFileFilter.IsIgnoredSystemFile(name) ||
                                MediaFileFilter.IsTemporaryDownloadFile(name))
                            {
                                continue;
                            }

                            var isDir = fsInfo is DirectoryInfo;
                            long? sizeBytes = null;
                            DateTime? lastModUtc = null;
                            try
                            {
                                lastModUtc = fsInfo.LastWriteTimeUtc > DateTime.MinValue ? fsInfo.LastWriteTimeUtc : null;
                            }
                            catch (IOException) { /* ignore unreadable timestamp */ }

                            if (isDir)
                            {
                                if (ResolveCanonicalDirectoryInsideRoot(fsInfo.FullName, canonicalSourceRoot) == null)
                                {
                                    continue;
                                }
                            }
                            else if (fsInfo is FileInfo fileInfo)
                            {
                                if (fileInfo.LinkTarget != null)
                                {
                                    var target = fileInfo.ResolveLinkTarget(returnFinalTarget: true);
                                    if (target == null || !StoragePathMapper.IsPathInsideRoot(target.FullName, canonicalSourceRoot))
                                    {
                                        continue;
                                    }
                                }
                                try
                                {
                                    sizeBytes = fileInfo.Length;
                                }
                                catch (IOException) { /* ignore unreadable size */ }
                            }

                            items.Add(new BrowsableItem
                            {
                                Name = name,
                                Type = isDir ? "Directory" : "File",
                                Path = $"{browseBase}/{name}",
                                SizeBytes = sizeBytes,
                                LastModifiedUtc = lastModUtc
                            });
                        }

                        var postProbe = _mountProbe.CheckMount(mapping.MountRoot, mapping.ExpectedHost, mapping.ExpectedShare);
                        if (postProbe.IsAvailable)
                        {
                            backendUsed = StorageReadBackend.Local;
                            return items
                                .OrderByDescending(x => x.Type == "Directory")
                                .ThenBy(x => x.Name)
                                .ToList();
                        }

                        _mountProbe.InvalidateMount(mapping.MountRoot, $"mount lost during ListContents ({postProbe.Reason ?? "unknown"})");
                    }
                    else
                    {
                        // Missing subfolder on mount: fall back to SMB to confirm.
                    }
                }
                else
                {
                    _mountProbe.InvalidateMount(mapping.MountRoot, $"ListContents source root missing or invalid: {effectiveBase}");
                }
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                _mountProbe.InvalidateMount(mapping!.MountRoot, $"local ListContents failed: {ex.Message}");
                _logger.LogWarning(
                    "Storage read ListContents falling back to smb: source={SourceId} reason={Error}",
                    source.Id, ex.Message);
            }
        }

        backendUsed = StorageReadBackend.Smb;
        SmbService.ParseSourcePath(source, out _, out var smbShare, out var smbBaseDir);
        var smbShareNorm = StoragePathMapper.NormalizeShare(smbShare);
        // Direct join without deduplication so a legitimate subfolder matching baseDir (e.g. media/media) works.
        var smbRel = JoinRelativeStrict(StoragePathMapper.NormalizeRelativePath(smbBaseDir), normRel);
        var fullSmbPath = string.IsNullOrEmpty(smbRel) ? smbShareNorm : $"{smbShareNorm}/{smbRel}";
        return smb.ListContents(source.StorageCredential!, fullSmbPath);
    }

    private static string JoinRelativeStrict(string baseDir, string rel)
    {
        if (string.IsNullOrEmpty(baseDir)) return rel;
        if (string.IsNullOrEmpty(rel)) return baseDir;
        return $"{baseDir}/{rel}";
    }

    /// <summary>
    /// Walks every segment of <paramref name="relativePath"/> from <paramref name="startDir"/>,
    /// verifying at EVERY intermediate and leaf segment that no symlink escapes <paramref name="authorizedRoot"/>.
    /// Returns the canonical path if safe, or null if any segment escapes.
    /// </summary>
    internal static string? ResolveDirectoryWalkingSegments(
        string startDir,
        string relativePath,
        string authorizedRoot,
        Func<string, string?>? resolveLinkTargetOverride = null)
    {
        try
        {
            var current = Path.GetFullPath(startDir);
            var normAuthRoot = Path.GetFullPath(authorizedRoot)
                .TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);

            if (!StoragePathMapper.IsPathInsideRoot(current, normAuthRoot)) return null;

            var segments = StoragePathMapper.NormalizeRelativePath(relativePath)
                .Split('/', StringSplitOptions.RemoveEmptyEntries);

            foreach (var seg in segments)
            {
                if (seg == "." || seg == "..") return null;
                current = Path.GetFullPath(Path.Combine(current, seg));
                if (!StoragePathMapper.IsPathInsideRoot(current, normAuthRoot)) return null;

                if (resolveLinkTargetOverride != null)
                {
                    var overrideTarget = resolveLinkTargetOverride(current);
                    if (overrideTarget != null)
                    {
                        var resolved = Path.GetFullPath(overrideTarget);
                        if (!StoragePathMapper.IsPathInsideRoot(resolved, normAuthRoot)) return null;
                        current = resolved;
                        continue;
                    }
                }

                if (Directory.Exists(current))
                {
                    var dirInfo = new DirectoryInfo(current);
                    if (dirInfo.LinkTarget != null)
                    {
                        var target = dirInfo.ResolveLinkTarget(returnFinalTarget: true);
                        if (target == null) return null;
                        var resolved = Path.GetFullPath(target.FullName);
                        if (!StoragePathMapper.IsPathInsideRoot(resolved, normAuthRoot)) return null;
                        current = resolved;
                    }
                }
                else if (File.Exists(current))
                {
                    var fileInfo = new FileInfo(current);
                    if (fileInfo.LinkTarget != null)
                    {
                        var target = fileInfo.ResolveLinkTarget(returnFinalTarget: true);
                        if (target == null || !StoragePathMapper.IsPathInsideRoot(target.FullName, normAuthRoot))
                        {
                            return null;
                        }
                    }
                }
            }

            return current.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
        }
        catch
        {
            return null;
        }
    }

    private bool TryOpenLocal(ScanSource source, MediaFile media, out StorageOpenResult? result)
    {
        result = null;
        if (!TryGetVerifiedMount(source, out var mapping, out var canonicalMountRoot, out _))
        {
            return false;
        }

        // Enforce StorageEndpointId binding when configured on the mapping.
        if (mapping!.StorageEndpointId.HasValue)
        {
            if (!mapping.ScanSourceId.HasValue && media.StorageEndpointId != mapping.StorageEndpointId.Value)
            {
                return false;
            }
            if (media.StorageEndpointId.HasValue && media.StorageEndpointId.Value != mapping.StorageEndpointId.Value)
            {
                return false;
            }
        }

        var resolution = StoragePathMapper.ResolveLocalPath(source, media, mapping, canonicalMountRoot!);
        if (!resolution.Success || string.IsNullOrEmpty(resolution.LocalFullPath))
        {
            _logger.LogDebug(
                "Storage read OpenFile skipping local mount: source={SourceId} reason={Reason}",
                source.Id, resolution.FailureReason);
            return false;
        }

        try
        {
            var stream = _localStreamFactory(resolution.LocalFullPath);
            result = new StorageOpenResult(
                stream,
                StorageReadBackend.Local,
                resolution.LocalFullPath,
                resolution.Identity?.UsedEndpointPath ?? false);
            return true;
        }
        catch (Exception ex) when (ex is FileNotFoundException or DirectoryNotFoundException)
        {
            // Historical sibling-prefix records under the same Share (e.g. DataSync/media source holding
            // sharedata/... paths): try share-root relative path inside the same verified mount before
            // invalidating mount cache or falling back to SMB.
            var fallbackRes = StoragePathMapper.ResolveShareRootFallbackLocalPath(source, media, mapping, canonicalMountRoot!);
            if (fallbackRes.Success && !string.IsNullOrEmpty(fallbackRes.LocalFullPath))
            {
                try
                {
                    var fallbackStream = _localStreamFactory(fallbackRes.LocalFullPath);
                    _logger.LogInformation(
                        "Storage read OpenFile succeeded via historical share-root local fallback: source={SourceId} media={MediaId} primary={Primary} fallback={Fallback}",
                        source.Id, media.Id, resolution.LocalFullPath, fallbackRes.LocalFullPath);
                    result = new StorageOpenResult(
                        fallbackStream,
                        StorageReadBackend.Local,
                        fallbackRes.LocalFullPath,
                        fallbackRes.Identity?.UsedEndpointPath ?? false);
                    return true;
                }
                catch (FileNotFoundException)
                {
                    return false;
                }
                catch (Exception fallbackEx) when (fallbackEx is DirectoryNotFoundException or IOException or UnauthorizedAccessException)
                {
                    _mountProbe.InvalidateMount(mapping.MountRoot, $"local OpenFile failed: {fallbackEx.Message}");
                    _logger.LogWarning(
                        "Storage read OpenFile falling back to smb: source={SourceId} reason={Error}",
                        source.Id, fallbackEx.Message);
                    return false;
                }
            }

            if (ex is FileNotFoundException)
            {
                // Confirm against authoritative SMB before returning 404.
                return false;
            }

            _mountProbe.InvalidateMount(mapping.MountRoot, $"local OpenFile failed: {ex.Message}");
            _logger.LogWarning(
                "Storage read OpenFile falling back to smb: source={SourceId} reason={Error}",
                source.Id, ex.Message);
            return false;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            _mountProbe.InvalidateMount(mapping.MountRoot, $"local OpenFile failed: {ex.Message}");
            _logger.LogWarning(
                "Storage read OpenFile falling back to smb: source={SourceId} reason={Error}",
                source.Id, ex.Message);
            return false;
        }
    }

    private bool TryGetVerifiedMount(
        ScanSource source,
        out LocalMountMapping? mapping,
        out string? canonicalMountRoot,
        out string? reason)
    {
        mapping = null;
        canonicalMountRoot = null;

        if (!_options.IsAutoMode)
        {
            reason = $"storage read mode is '{_options.NormalizedMode}'";
            return false;
        }

        mapping = FindMapping(source);
        if (mapping == null)
        {
            reason = $"no local mount mapping configured for source {source.Id}";
            return false;
        }

        if (!VerifySourceMatchesMapping(source, mapping, out var mismatchReason))
        {
            mapping = null;
            reason = mismatchReason;
            return false;
        }

        var probe = _mountProbe.CheckMount(mapping.MountRoot, mapping.ExpectedHost, mapping.ExpectedShare);
        if (!probe.IsAvailable || string.IsNullOrEmpty(probe.CanonicalMountRoot))
        {
            reason = $"mount unavailable ({probe.Reason ?? "unknown"})";
            return false;
        }

        canonicalMountRoot = probe.CanonicalMountRoot;
        reason = null;
        return true;
    }

    private static string? ResolveCanonicalDirectoryInsideRoot(string dirPath, string canonicalMountRoot)
    {
        try
        {
            var full = Path.GetFullPath(dirPath);
            if (!StoragePathMapper.IsPathInsideRoot(full, canonicalMountRoot)) return null;

            var dirInfo = new DirectoryInfo(full);
            if (dirInfo.LinkTarget != null)
            {
                var target = dirInfo.ResolveLinkTarget(returnFinalTarget: true);
                if (target == null) return null;
                full = Path.GetFullPath(target.FullName);
                if (!StoragePathMapper.IsPathInsideRoot(full, canonicalMountRoot)) return null;
            }

            return full.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
        }
        catch
        {
            return null;
        }
    }

    private static void EnumerateLocalMediaRecursive(
        string canonicalMountRoot,
        string currentDir,
        string shareRelativeDir,
        HashSet<string> visitedDirs,
        List<string> results)
    {
        foreach (var entryPath in Directory.EnumerateFileSystemEntries(currentDir))
        {
            var name = Path.GetFileName(entryPath);
            if (string.IsNullOrEmpty(name) || name == "." || name == ".." || MediaFileFilter.IsIgnoredSystemFile(name))
            {
                continue;
            }

            var shareRelPath = string.IsNullOrEmpty(shareRelativeDir) ? name : $"{shareRelativeDir}/{name}";

            if (Directory.Exists(entryPath))
            {
                // Skip directory symlinks during recursive scan: prevents both infinite loops
                // and symlink aliases from hijacking a real directory's canonical scan path.
                var dirInfo = new DirectoryInfo(entryPath);
                if (dirInfo.LinkTarget != null)
                {
                    continue;
                }

                var canonicalSubDir = ResolveCanonicalDirectoryInsideRoot(entryPath, canonicalMountRoot);
                if (canonicalSubDir == null)
                {
                    continue;
                }
                if (!visitedDirs.Add(canonicalSubDir))
                {
                    continue;
                }
                EnumerateLocalMediaRecursive(canonicalMountRoot, entryPath, shareRelPath, visitedDirs, results);
            }
            else if (MediaFileFilter.IsSupportedMediaFile(name))
            {
                var fileInfo = new FileInfo(entryPath);
                if (fileInfo.LinkTarget != null)
                {
                    var target = fileInfo.ResolveLinkTarget(returnFinalTarget: true);
                    if (target == null || !StoragePathMapper.IsPathInsideRoot(target.FullName, canonicalMountRoot))
                    {
                        continue; // Skip symlinks escaping mount root
                    }
                }
                results.Add(shareRelPath);
            }
        }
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
                catch (Exception ex) when (ex is FileNotFoundException or DirectoryNotFoundException)
                {
                    var fallbackRes = StoragePathMapper.ResolveShareRootFallbackLocalPath(_source, media, _mapping, activeCanonicalRoot);
                    if (fallbackRes.Success && !string.IsNullOrEmpty(fallbackRes.LocalFullPath))
                    {
                        try
                        {
                            var fallbackStream = _localStreamFactory(fallbackRes.LocalFullPath);
                            _logger.LogInformation(
                                "Storage read session succeeded via historical share-root local fallback: source={SourceId} media={MediaId} primary={Primary} fallback={Fallback}",
                                _source.Id, media.Id, resolution.LocalFullPath, fallbackRes.LocalFullPath);
                            return new StorageOpenResult(
                                fallbackStream,
                                StorageReadBackend.Local,
                                fallbackRes.LocalFullPath,
                                fallbackRes.Identity?.UsedEndpointPath ?? false);
                        }
                        catch (FileNotFoundException)
                        {
                            throw new LocalMountReadException(
                                $"local file not found: {fallbackRes.LocalFullPath}",
                                invalidateMount: false);
                        }
                        catch (DirectoryNotFoundException)
                        {
                            throw new LocalMountReadException(
                                $"local directory not found: {fallbackRes.LocalFullPath}",
                                invalidateMount: true);
                        }
                    }

                    if (ex is FileNotFoundException)
                    {
                        // File missing on local mount: could be stale mount or missing file; fallback to SMB
                        // to confirm against authoritative NAS before declaring missing.
                        throw new LocalMountReadException(
                            $"local file not found: {resolution.LocalFullPath}",
                            invalidateMount: false);
                    }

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

            try
            {
                var smbStream = _smbStreamFactory(_store, smbPath);
                return new StorageOpenResult(smbStream, StorageReadBackend.Smb, smbPath, usedEndpoint);
            }
            catch (SmbStatusException ex) when (
                SmbSessionErrorClassifier.IsNotFound(ex.Status) &&
                StoragePathMapper.TryResolveShareRootFallbackSmbPath(_source, media, smbPath, out var fallbackSmbPath))
            {
                _logger.LogInformation(
                    "Storage read session attempting historical share-root SMB fallback: source={SourceId} media={MediaId} primary={Primary} fallback={Fallback} primaryStatus={Status}",
                    _source.Id, media.Id, smbPath, fallbackSmbPath, ex.Status);
                var fallbackStream = _smbStreamFactory(_store, fallbackSmbPath);
                return new StorageOpenResult(fallbackStream, StorageReadBackend.Smb, fallbackSmbPath, usedEndpoint);
            }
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
