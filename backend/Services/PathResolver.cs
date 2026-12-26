using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services;

/// <summary>
/// Centralized path resolution service.
/// Handles the mapping between frontend paths (which may include Share Names or smb:// prefixes)
/// and database paths (ParentPath stored per ScanSource).
/// </summary>
public class PathResolver
{
    public class ResolveResult
    {
        /// <summary>
        /// The path as stored in the database (ParentPath normalized with forward slashes, trimmed).
        /// Empty string means root of the matched source.
        /// </summary>
        public string DbPath { get; set; } = string.Empty;

        /// <summary>
        /// The matched ScanSource, if any. Null if no source matches.
        /// </summary>
        public ScanSource? MatchedSource { get; set; }

        /// <summary>
        /// Frontend prefix to use when constructing child folder Path values in GetDirectory.
        /// </summary>
        public string FrontendPrefix { get; set; } = string.Empty;

        /// <summary>
        /// True when a caller requested an explicit source or invalid traversal that cannot be resolved.
        /// Callers must treat this as an empty result (never fall back to querying the entire library).
        /// </summary>
        public bool IsInvalid { get; set; }

        public bool HasMatch => MatchedSource != null;
    }

    /// <summary>
    /// Normalizes a path by replacing backslashes with forward slashes
    /// and trimming leading/trailing slashes (preserving "smb://" scheme prefix when present).
    /// </summary>
    public string NormalizePath(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return string.Empty;
        var norm = path.Trim().Replace('\\', '/');
        if (norm.StartsWith("smb://", StringComparison.OrdinalIgnoreCase))
        {
            return "smb://" + norm.Substring(6).Trim('/');
        }
        return norm.Trim('/');
    }

    public static bool HasPathTraversal(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return false;
        var norm = path.Replace('\\', '/');
        return norm.Split('/', StringSplitOptions.RemoveEmptyEntries)
            .Any(segment => segment == "..");
    }

    /// <summary>
    /// Returns the default DB ParentPath prefix implied by a ScanSource's own Path definition.
    /// Example:
    /// - ScanSource.Path = "DataSync/Music" -> "Music"
    /// - ScanSource.Path = "DataSync"       -> ""
    /// - ScanSource.Path = "smb://nas/media" -> ""
    /// </summary>
    public string GetSourceRootDbPath(ScanSource source)
    {
        var normSource = NormalizePath(source.Path);
        if (string.IsNullOrEmpty(normSource)) return string.Empty;
        if (normSource.StartsWith("smb://", StringComparison.OrdinalIgnoreCase))
        {
            // smb://host/share[/sub/...]
            var rest = normSource.Substring(6);
            var parts = rest.Split('/', StringSplitOptions.RemoveEmptyEntries);
            if (parts.Length <= 2) return string.Empty;
            return string.Join('/', parts.Skip(2));
        }

        var slashIdx = normSource.IndexOf('/');
        return slashIdx >= 0 ? normSource[(slashIdx + 1)..] : string.Empty;
    }

    /// <summary>
    /// Resolves an optional explicit <paramref name="sourceId"/> and <paramref name="frontendPath"/>
    /// against the caller's accessible <paramref name="sources"/>.
    /// Enforces strict path segment boundaries (preventing "Movies" from matching "Movies2").
    /// </summary>
    public ResolveResult ResolveSourcePath(int? sourceId, string? frontendPath, IEnumerable<ScanSource> sources)
    {
        var sourceList = sources as IList<ScanSource> ?? sources.ToList();
        var cleanPath = NormalizePath(frontendPath);

        if (HasPathTraversal(cleanPath))
        {
            return new ResolveResult { IsInvalid = true };
        }

        if (sourceId.HasValue)
        {
            var matched = sourceList.FirstOrDefault(s => s.Id == sourceId.Value);
            if (matched == null)
            {
                return new ResolveResult { IsInvalid = true };
            }

            if (string.IsNullOrEmpty(cleanPath))
            {
                // Explicit sourceId with empty path always represents the complete root of that ScanSource,
                // covering all historical/mixed ParentPath prefixes under this source (e.g. sharedata/ and media/).
                return new ResolveResult
                {
                    MatchedSource = matched,
                    DbPath = string.Empty,
                    FrontendPrefix = string.Empty
                };
            }

            var dbPath = StripSourceSharePrefix(cleanPath, matched);
            return new ResolveResult
            {
                MatchedSource = matched,
                DbPath = dbPath,
                FrontendPrefix = cleanPath
            };
        }

        return ResolveFrontendToDbPath(cleanPath, sourceList);
    }

    /// <summary>
    /// Resolves a frontend path to a database path without an explicit sourceId.
    /// Uses strict segment boundary matching (exact match OR followed by "/").
    /// </summary>
    public ResolveResult ResolveFrontendToDbPath(string? frontendPath, IEnumerable<ScanSource> sources)
    {
        var result = new ResolveResult();
        var cleanPath = NormalizePath(frontendPath);

        if (HasPathTraversal(cleanPath))
        {
            result.IsInvalid = true;
            return result;
        }

        if (string.IsNullOrEmpty(cleanPath))
        {
            result.DbPath = string.Empty;
            return result;
        }

        result.FrontendPrefix = cleanPath;

        // Find the best matching source using strict segment boundary (exact OR prefix + "/")
        var matchedSource = sources
            .Select(s => new { Source = s, NormPath = NormalizePath(s.Path) })
            .Where(x => !string.IsNullOrEmpty(x.NormPath) &&
                        (string.Equals(cleanPath, x.NormPath, StringComparison.OrdinalIgnoreCase) ||
                         cleanPath.StartsWith(x.NormPath + "/", StringComparison.OrdinalIgnoreCase)))
            .OrderByDescending(x => x.NormPath.Length)
            .FirstOrDefault();

        if (matchedSource != null)
        {
            result.MatchedSource = matchedSource.Source;
            result.DbPath = StripSourceSharePrefix(cleanPath, matchedSource.Source);
        }
        else
        {
            // No ScanSource prefix matched; treat cleanPath as a raw DB ParentPath candidate
            // (callers will still strictly match ParentPath == DbPath and never fall back to full library).
            result.DbPath = cleanPath;
        }

        return result;
    }

    private string StripSourceSharePrefix(string cleanPath, ScanSource source)
    {
        var normSource = NormalizePath(source.Path);
        if (string.IsNullOrEmpty(normSource)) return cleanPath;

        if (normSource.StartsWith("smb://", StringComparison.OrdinalIgnoreCase))
        {
            // Format: smb://host/share[/base]
            var sourceParts = normSource.Substring(6).Split('/', StringSplitOptions.RemoveEmptyEntries);
            if (sourceParts.Length >= 2)
            {
                var shareUriPrefix = $"smb://{sourceParts[0]}/{sourceParts[1]}";
                if (string.Equals(cleanPath, shareUriPrefix, StringComparison.OrdinalIgnoreCase))
                {
                    return string.Empty;
                }
                if (cleanPath.StartsWith(shareUriPrefix + "/", StringComparison.OrdinalIgnoreCase))
                {
                    return cleanPath[(shareUriPrefix.Length + 1)..];
                }
            }
            return cleanPath;
        }

        var shareName = normSource.Split('/')[0];
        if (string.Equals(cleanPath, shareName, StringComparison.OrdinalIgnoreCase))
        {
            return string.Empty;
        }
        if (cleanPath.StartsWith(shareName + "/", StringComparison.OrdinalIgnoreCase))
        {
            return cleanPath[(shareName.Length + 1)..];
        }

        return cleanPath;
    }

    /// <summary>
    /// Converts a database path back to a frontend path by prepending the share name.
    /// </summary>
    public string ResolveDbToFrontendPath(string? dbPath, ScanSource? source)
    {
        var cleanDbPath = NormalizePath(dbPath);
        if (source == null) return cleanDbPath;

        var sourcePath = NormalizePath(source.Path);
        if (sourcePath.StartsWith("smb://", StringComparison.OrdinalIgnoreCase))
        {
            var parts = sourcePath.Substring(6).Split('/', StringSplitOptions.RemoveEmptyEntries);
            if (parts.Length >= 2)
            {
                var shareUri = $"smb://{parts[0]}/{parts[1]}";
                return string.IsNullOrEmpty(cleanDbPath) ? shareUri : $"{shareUri}/{cleanDbPath}";
            }
            return string.IsNullOrEmpty(cleanDbPath) ? sourcePath : $"{sourcePath}/{cleanDbPath}";
        }

        var shareName = sourcePath.Split('/')[0];
        if (string.IsNullOrEmpty(cleanDbPath)) return shareName;
        return $"{shareName}/{cleanDbPath}";
    }

    public bool IsPathMatch(string? dbParentPath, string targetDbPath, bool recursive)
    {
        var normalizedDbPath = NormalizePath(dbParentPath);
        var normalizedTarget = NormalizePath(targetDbPath);

        if (recursive)
        {
            if (string.IsNullOrEmpty(normalizedTarget)) return true;
            return string.Equals(normalizedDbPath, normalizedTarget, StringComparison.OrdinalIgnoreCase) ||
                   normalizedDbPath.StartsWith(normalizedTarget + "/", StringComparison.OrdinalIgnoreCase);
        }

        return string.Equals(normalizedDbPath, normalizedTarget, StringComparison.OrdinalIgnoreCase);
    }
}
