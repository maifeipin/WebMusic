using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services.StorageRead;

public sealed record StorageTargetIdentity(
    string Host,
    string Share,
    string BaseDir,
    string ShareRelativePath,
    bool UsedEndpointPath);

public sealed record LocalPathResolution(
    bool Success,
    string? LocalFullPath,
    string? FailureReason,
    StorageTargetIdentity? Identity);

/// <summary>
/// Pure path & identity resolution for read-only storage routing.
/// Supports both decoupled StorageEndpoint (BasePath + RelativePath) records and legacy
/// ScanSource + FilePath records, deduplicates leading baseDir prefixes (such as "media/"),
/// and enforces strict containment inside the canonical mount root including symlink escape checks.
/// </summary>
public static class StoragePathMapper
{
    private static readonly StringComparison PathComparison =
        OperatingSystem.IsWindows() ? StringComparison.OrdinalIgnoreCase : StringComparison.Ordinal;

    public static string NormalizeHost(string? host)
    {
        if (string.IsNullOrWhiteSpace(host)) return string.Empty;
        var trimmed = host.Trim();
        if (trimmed.StartsWith("smb://", StringComparison.OrdinalIgnoreCase))
        {
            if (Uri.TryCreate(trimmed, UriKind.Absolute, out var uri) && !string.IsNullOrEmpty(uri.Host))
            {
                return uri.Host.Trim();
            }
            trimmed = trimmed.Substring("smb://".Length).Trim('/');
        }
        return trimmed.Trim('/', '\\');
    }

    public static string NormalizeShare(string? share)
    {
        if (string.IsNullOrWhiteSpace(share)) return string.Empty;
        return share.Trim().Replace('\\', '/').Trim('/');
    }

    public static string NormalizeRelativePath(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return string.Empty;
        var normalized = path.Trim().Replace('\\', '/');
        while (normalized.StartsWith("/", StringComparison.Ordinal))
        {
            normalized = normalized.Substring(1);
        }
        while (normalized.EndsWith("/", StringComparison.Ordinal))
        {
            normalized = normalized.Substring(0, normalized.Length - 1);
        }
        return normalized;
    }

    /// <summary>
    /// Combines a source base directory (e.g. "media") with a relative file path while avoiding
    /// duplicate prefixing when <paramref name="relativePath"/> already begins with <paramref name="baseDir"/>.
    /// </summary>
    public static string CombineWithoutDuplicateBaseDir(string? baseDir, string? relativePath)
    {
        var normBase = NormalizeRelativePath(baseDir);
        var normRel = NormalizeRelativePath(relativePath);

        if (string.IsNullOrEmpty(normBase)) return normRel;
        if (string.IsNullOrEmpty(normRel)) return normBase;

        if (normRel.Equals(normBase, StringComparison.OrdinalIgnoreCase) ||
            normRel.StartsWith(normBase + "/", StringComparison.OrdinalIgnoreCase))
        {
            return normRel;
        }

        return $"{normBase}/{normRel}";
    }

    /// <summary>
    /// Strips a leading <paramref name="share"/> prefix from <paramref name="basePath"/> when the
    /// stored StorageEndpoint.BasePath includes the share name (e.g. ShareName="DataSync",
    /// BasePath="DataSync/media" -> "media").
    /// </summary>
    public static string StripLeadingShareName(string? share, string? basePath)
    {
        var normShare = NormalizeShare(share);
        var normBase = NormalizeRelativePath(basePath);
        if (string.IsNullOrEmpty(normShare) || string.IsNullOrEmpty(normBase))
        {
            return normBase;
        }

        if (normBase.Equals(normShare, StringComparison.OrdinalIgnoreCase))
        {
            return string.Empty;
        }

        if (normBase.StartsWith(normShare + "/", StringComparison.OrdinalIgnoreCase))
        {
            return normBase.Substring(normShare.Length + 1);
        }

        return normBase;
    }

    /// <summary>
    /// Resolves host, share, baseDir and share-relative path for either a StorageEndpoint-backed
    /// record or a legacy ScanSource record.
    /// </summary>
    /// <summary>
    /// Extracts the effective share name for a StorageEndpoint. When legacy scanner runs left
    /// ShareName empty for non-"smb://" relative paths (e.g. BasePath="PT" or "demo_music/mp3"),
    /// safely derive the leading segment as ShareName while still enforcing exact host/share match.
    /// </summary>
    private static string ResolveEndpointShareName(StorageEndpoint endpoint)
    {
        var explicitShare = NormalizeShare(endpoint.ShareName);
        if (!string.IsNullOrEmpty(explicitShare))
        {
            return explicitShare;
        }

        var normBase = NormalizeRelativePath(endpoint.BasePath);
        if (string.IsNullOrEmpty(normBase))
        {
            return string.Empty;
        }

        var slashIdx = normBase.IndexOf('/');
        return NormalizeShare(slashIdx >= 0 ? normBase[..slashIdx] : normBase);
    }

    public static bool TryResolveTargetIdentity(
        ScanSource source,
        MediaFile media,
        out StorageTargetIdentity? identity,
        out string? failureReason)
    {
        identity = null;

        if (media.StorageEndpoint != null && !string.IsNullOrWhiteSpace(media.RelativePath))
        {
            var host = NormalizeHost(media.StorageEndpoint.Host);
            var share = ResolveEndpointShareName(media.StorageEndpoint);
            var baseDir = StripLeadingShareName(share, media.StorageEndpoint.BasePath);
            var shareRel = CombineWithoutDuplicateBaseDir(baseDir, media.RelativePath);

            if (string.IsNullOrEmpty(host) || string.IsNullOrEmpty(share))
            {
                failureReason = "endpoint missing host or share";
                return false;
            }
            if (string.IsNullOrEmpty(shareRel))
            {
                failureReason = "endpoint relative path is empty";
                return false;
            }

            identity = new StorageTargetIdentity(host, share, baseDir, shareRel, UsedEndpointPath: true);
            failureReason = null;
            return true;
        }

        // Legacy path: reuse SmbService.ParseSourcePath verbatim.
        SmbService.ParseSourcePath(source, out var server, out var legacyShare, out var legacyBaseDir);
        var normHost = NormalizeHost(server);
        var normShare = NormalizeShare(legacyShare);
        var normBaseDir = NormalizeRelativePath(legacyBaseDir);

        if (string.IsNullOrEmpty(normHost) || string.IsNullOrEmpty(normShare))
        {
            failureReason = "scan source missing host or share";
            return false;
        }

        var legacyShareRel = CombineWithoutDuplicateBaseDir(normBaseDir, media.FilePath);
        if (string.IsNullOrEmpty(legacyShareRel))
        {
            failureReason = "legacy media file path is empty";
            return false;
        }

        identity = new StorageTargetIdentity(normHost, normShare, normBaseDir, legacyShareRel, UsedEndpointPath: false);
        failureReason = null;
        return true;
    }

    /// <summary>
    /// Resolves the SMB share-relative path (backslash-delimited) for opening via SmbSessionStream
    /// on the share already connected for <paramref name="source"/>.
    ///
    /// - Legacy records (without StorageEndpoint + RelativePath) preserve the exact existing SMB
    ///   behavior: <c>media.FilePath.Replace('/', '\\')</c> without altering prefixes.
    /// - Endpoint-backed records verify that <c>StorageEndpoint.Host</c> and <c>ShareName</c> match
    ///   <paramref name="source"/> before combining <c>BasePath + RelativePath</c>, preventing reads
    ///   from the wrong share.
    /// </summary>
    public static bool TryResolveSmbPath(
        ScanSource source,
        MediaFile media,
        out string smbPath,
        out bool usedEndpointPath,
        out string? error)
    {
        if (media.StorageEndpoint != null && !string.IsNullOrWhiteSpace(media.RelativePath))
        {
            SmbService.ParseSourcePath(source, out var srcServer, out var srcShare, out _);
            var srcHost = NormalizeHost(srcServer);
            var srcShareNorm = NormalizeShare(srcShare);
            var epHost = NormalizeHost(media.StorageEndpoint.Host);
            var epShare = ResolveEndpointShareName(media.StorageEndpoint);

            if (string.IsNullOrEmpty(epHost) || string.IsNullOrEmpty(epShare))
            {
                smbPath = string.Empty;
                usedEndpointPath = true;
                error = "storage endpoint missing host or share";
                return false;
            }

            if (!string.Equals(epHost, srcHost, StringComparison.OrdinalIgnoreCase) ||
                !string.Equals(epShare, srcShareNorm, StringComparison.OrdinalIgnoreCase))
            {
                smbPath = string.Empty;
                usedEndpointPath = true;
                error = $"endpoint host/share mismatch with connected SMB source: endpoint={epHost}/{epShare} source={srcHost}/{srcShareNorm}";
                return false;
            }

            var shareRelBase = StripLeadingShareName(epShare, media.StorageEndpoint.BasePath);
            var combined = CombineWithoutDuplicateBaseDir(shareRelBase, media.RelativePath);
            if (string.IsNullOrEmpty(combined))
            {
                smbPath = string.Empty;
                usedEndpointPath = true;
                error = "endpoint relative path is empty";
                return false;
            }

            smbPath = combined.Replace('/', '\\');
            usedEndpointPath = true;
            error = null;
            return true;
        }

        // Legacy default SMB behavior: preserve media.FilePath verbatim (slashes normalized to '\').
        smbPath = (media.FilePath ?? string.Empty).Replace('/', '\\');
        usedEndpointPath = false;
        error = null;
        return true;
    }

    /// <summary>
    /// Verifies host/share identity against the configured mapping and maps the file into
    /// <paramref name="canonicalMountRoot"/> while blocking path traversal and symlink escapes.
    /// </summary>
    public static LocalPathResolution ResolveLocalPath(
        ScanSource source,
        MediaFile media,
        LocalMountMapping mapping,
        string canonicalMountRoot) =>
        ResolveLocalPath(source, media, mapping, canonicalMountRoot, resolveLinkTargetOverride: null);

    internal static LocalPathResolution ResolveLocalPath(
        ScanSource source,
        MediaFile media,
        LocalMountMapping mapping,
        string canonicalMountRoot,
        Func<string, string?>? resolveLinkTargetOverride)
    {
        if (!TryResolveTargetIdentity(source, media, out var identity, out var idError) || identity == null)
        {
            return new LocalPathResolution(false, null, idError ?? "unable to resolve target identity", null);
        }

        var expectedHost = NormalizeHost(mapping.ExpectedHost);
        var expectedShare = NormalizeShare(mapping.ExpectedShare);
        if (!string.Equals(identity.Host, expectedHost, StringComparison.OrdinalIgnoreCase) ||
            !string.Equals(identity.Share, expectedShare, StringComparison.OrdinalIgnoreCase))
        {
            return new LocalPathResolution(
                false,
                null,
                $"target identity mismatch: actual={identity.Host}/{identity.Share} expected={expectedHost}/{expectedShare}",
                identity);
        }

        // Apply optional mapping.SourceBaseDir without duplicating if already present.
        var effectiveRel = string.IsNullOrWhiteSpace(mapping.SourceBaseDir)
            ? identity.ShareRelativePath
            : CombineWithoutDuplicateBaseDir(mapping.SourceBaseDir, identity.ShareRelativePath);

        return ResolveValidatedLocalCandidate(effectiveRel, canonicalMountRoot, identity, resolveLinkTargetOverride);
    }

    /// <summary>
    /// Resolves a share-root fallback local path for historical records stored under a sibling
    /// top-level folder on the same Share (e.g. Share="DataSync", BasePath="DataSync/media",
    /// RelativePath="sharedata/MOVIE/..."). Runs the exact same host/share match, traversal check,
    /// and every-segment symlink containment inside <paramref name="canonicalMountRoot"/>.
    /// Returns failure when the raw relative path does not differ from the primary combined path.
    /// </summary>
    public static LocalPathResolution ResolveShareRootFallbackLocalPath(
        ScanSource source,
        MediaFile media,
        LocalMountMapping mapping,
        string canonicalMountRoot) =>
        ResolveShareRootFallbackLocalPath(source, media, mapping, canonicalMountRoot, resolveLinkTargetOverride: null);

    internal static LocalPathResolution ResolveShareRootFallbackLocalPath(
        ScanSource source,
        MediaFile media,
        LocalMountMapping mapping,
        string canonicalMountRoot,
        Func<string, string?>? resolveLinkTargetOverride)
    {
        if (!TryResolveTargetIdentity(source, media, out var identity, out var idError) || identity == null)
        {
            return new LocalPathResolution(false, null, idError ?? "unable to resolve target identity", null);
        }

        var expectedHost = NormalizeHost(mapping.ExpectedHost);
        var expectedShare = NormalizeShare(mapping.ExpectedShare);
        if (!string.Equals(identity.Host, expectedHost, StringComparison.OrdinalIgnoreCase) ||
            !string.Equals(identity.Share, expectedShare, StringComparison.OrdinalIgnoreCase))
        {
            return new LocalPathResolution(
                false,
                null,
                $"target identity mismatch: actual={identity.Host}/{identity.Share} expected={expectedHost}/{expectedShare}",
                identity);
        }

        var primaryRel = string.IsNullOrWhiteSpace(mapping.SourceBaseDir)
            ? identity.ShareRelativePath
            : CombineWithoutDuplicateBaseDir(mapping.SourceBaseDir, identity.ShareRelativePath);

        var rawRel = NormalizeRelativePath(identity.UsedEndpointPath ? media.RelativePath : media.FilePath);
        if (string.IsNullOrEmpty(rawRel) ||
            string.Equals(rawRel, primaryRel, StringComparison.OrdinalIgnoreCase))
        {
            return new LocalPathResolution(false, null, "no distinct share-root fallback path", identity);
        }

        return ResolveValidatedLocalCandidate(
            rawRel,
            canonicalMountRoot,
            identity with { ShareRelativePath = rawRel },
            resolveLinkTargetOverride);
    }

    /// <summary>
    /// Resolves a share-root fallback SMB path when an endpoint-backed record's <c>BasePath + RelativePath</c>
    /// does not exist on the share because <c>RelativePath</c> already starts from a sibling folder at share root.
    /// </summary>
    public static bool TryResolveShareRootFallbackSmbPath(
        ScanSource source,
        MediaFile media,
        string primarySmbPath,
        out string fallbackSmbPath)
    {
        fallbackSmbPath = string.Empty;
        if (media.StorageEndpoint == null || string.IsNullOrWhiteSpace(media.RelativePath))
        {
            return false;
        }

        // Re-verify host/share alignment before authorizing any fallback inside the connected share.
        if (!TryResolveSmbPath(source, media, out _, out _, out _))
        {
            return false;
        }

        var rawRel = NormalizeRelativePath(media.RelativePath);
        if (!TryValidateRelativeSegments(rawRel, out _, out _))
        {
            return false;
        }

        var candidate = rawRel.Replace('/', '\\');
        if (string.Equals(candidate, primarySmbPath, StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        fallbackSmbPath = candidate;
        return true;
    }

    private static LocalPathResolution ResolveValidatedLocalCandidate(
        string effectiveRel,
        string canonicalMountRoot,
        StorageTargetIdentity identity,
        Func<string, string?>? resolveLinkTargetOverride)
    {
        if (!TryValidateRelativeSegments(effectiveRel, out var segments, out var segError))
        {
            return new LocalPathResolution(false, null, segError, identity);
        }

        string normRoot;
        try
        {
            normRoot = EnsureNoTrailingSep(Path.GetFullPath(canonicalMountRoot));
        }
        catch (Exception ex)
        {
            return new LocalPathResolution(false, null, $"invalid canonical mount root: {ex.Message}", identity);
        }

        var candidate = normRoot;
        foreach (var seg in segments)
        {
            candidate = Path.Combine(candidate, seg);
        }

        string fullCandidate;
        try
        {
            fullCandidate = Path.GetFullPath(candidate);
        }
        catch (Exception ex)
        {
            return new LocalPathResolution(false, null, $"invalid local path: {ex.Message}", identity);
        }

        if (!IsPathInsideRoot(fullCandidate, normRoot))
        {
            return new LocalPathResolution(false, null, "resolved path escapes mount root", identity);
        }

        // Walk each existing path segment from mount root down to the target to catch
        // both directory symlinks and file symlinks pointing outside the mount root.
        var current = normRoot;
        for (var i = 0; i < segments.Length; i++)
        {
            current = Path.Combine(current, segments[i]);
            var isLast = i == segments.Length - 1;

            if (resolveLinkTargetOverride != null)
            {
                var overrideTarget = resolveLinkTargetOverride(current);
                if (overrideTarget != null && !IsPathInsideRoot(overrideTarget, normRoot))
                {
                    var kind = isLast ? "file" : "directory";
                    return new LocalPathResolution(false, null, $"{kind} symlink escapes mount root", identity);
                }
            }

            if (Directory.Exists(current))
            {
                var dirInfo = new DirectoryInfo(current);
                var target = ResolveFinalTargetSafe(dirInfo);
                if (target != null && !IsPathInsideRoot(target, normRoot))
                {
                    return new LocalPathResolution(false, null, "directory symlink escapes mount root", identity);
                }
            }
            else if (isLast && File.Exists(current))
            {
                var fileInfo = new FileInfo(current);
                var target = ResolveFinalTargetSafe(fileInfo);
                if (target != null && !IsPathInsideRoot(target, normRoot))
                {
                    return new LocalPathResolution(false, null, "file symlink escapes mount root", identity);
                }
            }
            else if (File.Exists(current))
            {
                // Intermediate segment is a file or broken symlink; check if symlink escapes.
                var fileInfo = new FileInfo(current);
                var target = ResolveFinalTargetSafe(fileInfo);
                if (target != null && !IsPathInsideRoot(target, normRoot))
                {
                    return new LocalPathResolution(false, null, "symlink escapes mount root", identity);
                }
            }
            else
            {
                // Non-existent segment: also check if it's a dangling symlink whose target escapes.
                var linkTarget = TryGetDanglingLinkTarget(current);
                if (linkTarget != null && !IsPathInsideRoot(linkTarget, normRoot))
                {
                    return new LocalPathResolution(false, null, "dangling symlink escapes mount root", identity);
                }
            }
        }

        return new LocalPathResolution(true, fullCandidate, null, identity);
    }

    private static bool TryValidateRelativeSegments(string relPath, out string[] segments, out string? error)
    {
        segments = Array.Empty<string>();
        if (string.IsNullOrWhiteSpace(relPath))
        {
            error = "relative path is empty";
            return false;
        }

        var normalized = relPath.Replace('\\', '/');
        if (normalized.StartsWith("/", StringComparison.Ordinal) ||
            normalized.StartsWith("//", StringComparison.Ordinal) ||
            (normalized.Length >= 2 && normalized[1] == ':'))
        {
            error = "rooted path is not allowed inside mount";
            return false;
        }

        var parts = normalized.Split('/', StringSplitOptions.RemoveEmptyEntries);
        foreach (var part in parts)
        {
            if (part == "." || part == "..")
            {
                error = "path traversal segment is not allowed";
                return false;
            }
            if (part.IndexOf('\0') >= 0)
            {
                error = "null byte in path is not allowed";
                return false;
            }
        }

        segments = parts;
        error = null;
        return true;
    }

    internal static bool IsPathInsideRoot(string fullPath, string canonicalRoot)
    {
        var normPath = EnsureNoTrailingSep(Path.GetFullPath(fullPath));
        var normRoot = EnsureNoTrailingSep(Path.GetFullPath(canonicalRoot));

        if (string.Equals(normPath, normRoot, PathComparison))
        {
            return true;
        }

        var rootWithSep = normRoot + Path.DirectorySeparatorChar;
        return normPath.StartsWith(rootWithSep, PathComparison);
    }

    private static string EnsureNoTrailingSep(string path)
    {
        var trimmed = path.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
        // Preserve root "/" on Unix or "C:\" on Windows if trimming emptied it.
        return string.IsNullOrEmpty(trimmed) ? path : trimmed;
    }

    private static string? ResolveFinalTargetSafe(FileSystemInfo info)
    {
        try
        {
            if (info.LinkTarget == null) return null;
            var final = info.ResolveLinkTarget(returnFinalTarget: true);
            if (final != null)
            {
                return Path.GetFullPath(final.FullName);
            }

            // If ResolveLinkTarget returns null on a broken link, resolve raw LinkTarget relative to parent.
            var parent = Path.GetDirectoryName(info.FullName) ?? string.Empty;
            return Path.GetFullPath(Path.IsPathRooted(info.LinkTarget)
                ? info.LinkTarget
                : Path.Combine(parent, info.LinkTarget));
        }
        catch
        {
            return null;
        }
    }

    private static string? TryGetDanglingLinkTarget(string path)
    {
        try
        {
            var fi = new FileInfo(path);
            if (fi.LinkTarget != null) return ResolveFinalTargetSafe(fi);
            var di = new DirectoryInfo(path);
            if (di.LinkTarget != null) return ResolveFinalTargetSafe(di);
        }
        catch
        {
            // Ignore; path genuinely does not exist.
        }
        return null;
    }
}
