using System.Text;
using System.Text.RegularExpressions;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;

namespace WebMusic.Backend.Services;

public record AutoTaggingResult(
    int RulesMatched,
    int PeopleAdded,
    int TaxonomiesAdded,
    int InheritedPeopleAdded,
    int InheritedTaxonomiesAdded,
    bool CollectionAssigned,
    bool ContentKindUpdated);

public interface IMediaAutoTaggingService
{
    Task<AutoTaggingResult> ApplyRulesAndInheritanceAsync(
        MediaItem item,
        string filePath,
        int? userId,
        CancellationToken cancellationToken = default);
}

/// <summary>
/// Applies path-based AutoTagRules and Collection-level attribute inheritance
/// so newly scanned media items automatically receive Person, Taxonomy, Collection,
/// and ContentKind metadata (RFC v2 §2.3.4).
/// </summary>
public class MediaAutoTaggingService : IMediaAutoTaggingService
{
    private static readonly TimeSpan RegexTimeout = TimeSpan.FromMilliseconds(200);
    private static readonly string[] ValidContentKinds = { "Music", "MusicVideo", "Audiobook", "Lecture", "Video" };

    private readonly AppDbContext _db;

    public MediaAutoTaggingService(AppDbContext db)
    {
        _db = db;
    }

    public async Task<AutoTaggingResult> ApplyRulesAndInheritanceAsync(
        MediaItem item,
        string filePath,
        int? userId,
        CancellationToken cancellationToken = default)
    {
        var normalizedPath = (filePath ?? string.Empty).Replace('\\', '/');
        var rulesMatched = 0;
        var peopleAdded = 0;
        var taxonomiesAdded = 0;
        var inheritedPeopleAdded = 0;
        var inheritedTaxonomiesAdded = 0;
        var collectionAssigned = false;
        var contentKindUpdated = false;

        var existingPersonIds = new HashSet<int>(
            await _db.MediaItemPeople
                .Where(mp => mp.MediaItemId == item.Id)
                .Select(mp => mp.PersonId)
                .ToListAsync(cancellationToken));

        var existingTaxonomyIds = new HashSet<int>(
            await _db.MediaItemTaxonomies
                .Where(mt => mt.MediaItemId == item.Id)
                .Select(mt => mt.TaxonomyNodeId)
                .ToListAsync(cancellationToken));

        // 1. Evaluate enabled AutoTagRules scoped to global (UserId == null) or current user
        var rules = await _db.AutoTagRules
            .AsNoTracking()
            .Where(r => r.IsEnabled && (r.UserId == null || (userId.HasValue && r.UserId == userId.Value)))
            .OrderBy(r => r.Priority)
            .ThenBy(r => r.Id)
            .ToListAsync(cancellationToken);

        var matchedRules = new List<AutoTagRule>();
        foreach (var rule in rules)
        {
            if (string.IsNullOrWhiteSpace(rule.Pattern))
                continue;

            if (IsPathMatch(normalizedPath, rule))
            {
                matchedRules.Add(rule);
            }
        }

        // Apply ContentKind and Collection rules first so Person role & inheritance see the updated values
        foreach (var rule in matchedRules.Where(r => r.TargetType.Equals("ContentKind", StringComparison.OrdinalIgnoreCase)))
        {
            var resolvedKind = ResolveContentKind(rule);
            if (!string.IsNullOrEmpty(resolvedKind) && !string.Equals(item.ContentKind, resolvedKind, StringComparison.Ordinal))
            {
                item.ContentKind = resolvedKind;
                item.UpdatedAt = DateTime.UtcNow;
                contentKindUpdated = true;
            }
            rulesMatched++;
        }

        foreach (var rule in matchedRules.Where(r => r.TargetType.Equals("Collection", StringComparison.OrdinalIgnoreCase)))
        {
            if (rule.TargetId > 0)
            {
                var exists = await _db.Collections.AsNoTracking().AnyAsync(c => c.Id == rule.TargetId, cancellationToken);
                if (exists && !item.CollectionId.HasValue)
                {
                    item.CollectionId = rule.TargetId;
                    item.UpdatedAt = DateTime.UtcNow;
                    collectionAssigned = true;
                }
            }
            rulesMatched++;
        }

        var defaultRole = InferPersonRole(item.ContentKind);

        foreach (var rule in matchedRules.Where(r => r.TargetType.Equals("Person", StringComparison.OrdinalIgnoreCase)))
        {
            if (rule.TargetId > 0 && !existingPersonIds.Contains(rule.TargetId))
            {
                var exists = await _db.People.AsNoTracking().AnyAsync(p => p.Id == rule.TargetId, cancellationToken);
                if (exists)
                {
                    _db.MediaItemPeople.Add(new MediaItemPerson
                    {
                        MediaItemId = item.Id,
                        PersonId = rule.TargetId,
                        Role = defaultRole,
                        OrderIndex = existingPersonIds.Count
                    });
                    existingPersonIds.Add(rule.TargetId);
                    peopleAdded++;
                }
            }
            rulesMatched++;
        }

        foreach (var rule in matchedRules.Where(r => r.TargetType.Equals("TaxonomyNode", StringComparison.OrdinalIgnoreCase)))
        {
            if (rule.TargetId > 0 && !existingTaxonomyIds.Contains(rule.TargetId))
            {
                var exists = await _db.TaxonomyNodes.AsNoTracking().AnyAsync(t => t.Id == rule.TargetId, cancellationToken);
                if (exists)
                {
                    _db.MediaItemTaxonomies.Add(new MediaItemTaxonomy
                    {
                        MediaItemId = item.Id,
                        TaxonomyNodeId = rule.TargetId,
                        Source = "AutoTagRule",
                        Confidence = 1.0,
                        CreatedAt = DateTime.UtcNow
                    });
                    existingTaxonomyIds.Add(rule.TargetId);
                    taxonomiesAdded++;
                }
            }
            rulesMatched++;
        }

        // 2. Collection-level attribute inheritance:
        //    If the item belongs to a Collection, inherit Person and TaxonomyNodes configured on sibling items.
        if (item.CollectionId.HasValue)
        {
            var collection = await _db.Collections
                .AsNoTracking()
                .FirstOrDefaultAsync(c => c.Id == item.CollectionId.Value, cancellationToken);

            if (collection != null)
            {
                if (string.Equals(item.ContentKind, "Music", StringComparison.OrdinalIgnoreCase))
                {
                    if (string.Equals(collection.CollectionType, "Course", StringComparison.OrdinalIgnoreCase))
                    {
                        item.ContentKind = "Lecture";
                        item.UpdatedAt = DateTime.UtcNow;
                        contentKindUpdated = true;
                    }
                    else if (string.Equals(collection.CollectionType, "Audiobook", StringComparison.OrdinalIgnoreCase))
                    {
                        item.ContentKind = "Audiobook";
                        item.UpdatedAt = DateTime.UtcNow;
                        contentKindUpdated = true;
                    }
                }

                var siblingItemIds = await _db.MediaItems
                    .AsNoTracking()
                    .Where(i => i.CollectionId == collection.Id && i.Id != item.Id)
                    .Select(i => i.Id)
                    .ToListAsync(cancellationToken);

                if (siblingItemIds.Count > 0)
                {
                    var siblingPeople = await _db.MediaItemPeople
                        .AsNoTracking()
                        .Where(mp => siblingItemIds.Contains(mp.MediaItemId))
                        .OrderBy(mp => mp.OrderIndex)
                        .ThenBy(mp => mp.Id)
                        .Select(mp => new { mp.PersonId, mp.Role })
                        .Distinct()
                        .ToListAsync(cancellationToken);

                    foreach (var sp in siblingPeople)
                    {
                        if (existingPersonIds.Add(sp.PersonId))
                        {
                            _db.MediaItemPeople.Add(new MediaItemPerson
                            {
                                MediaItemId = item.Id,
                                PersonId = sp.PersonId,
                                Role = string.IsNullOrWhiteSpace(sp.Role) ? InferPersonRole(item.ContentKind) : sp.Role,
                                OrderIndex = existingPersonIds.Count - 1
                            });
                            inheritedPeopleAdded++;
                        }
                    }

                    var siblingTaxonomies = await _db.MediaItemTaxonomies
                        .AsNoTracking()
                        .Where(mt => siblingItemIds.Contains(mt.MediaItemId))
                        .Select(mt => mt.TaxonomyNodeId)
                        .Distinct()
                        .ToListAsync(cancellationToken);

                    foreach (var taxId in siblingTaxonomies)
                    {
                        if (existingTaxonomyIds.Add(taxId))
                        {
                            _db.MediaItemTaxonomies.Add(new MediaItemTaxonomy
                            {
                                MediaItemId = item.Id,
                                TaxonomyNodeId = taxId,
                                Source = "CollectionInherited",
                                Confidence = 0.95,
                                CreatedAt = DateTime.UtcNow
                            });
                            inheritedTaxonomiesAdded++;
                        }
                    }
                }
            }
        }

        return new AutoTaggingResult(
            rulesMatched,
            peopleAdded,
            taxonomiesAdded,
            inheritedPeopleAdded,
            inheritedTaxonomiesAdded,
            collectionAssigned,
            contentKindUpdated);
    }

    private static bool IsPathMatch(string normalizedPath, AutoTagRule rule)
    {
        if (rule.IsRegex)
        {
            try
            {
                return Regex.IsMatch(normalizedPath, rule.Pattern, RegexOptions.IgnoreCase, RegexTimeout);
            }
            catch (Exception ex) when (ex is ArgumentException or RegexMatchTimeoutException)
            {
                return false;
            }
        }

        var normalizedPattern = rule.Pattern.Replace('\\', '/');
        return normalizedPath.Contains(normalizedPattern, StringComparison.OrdinalIgnoreCase);
    }

    private static string? ResolveContentKind(AutoTagRule rule)
    {
        if (rule.TargetId >= 1 && rule.TargetId <= ValidContentKinds.Length)
        {
            return ValidContentKinds[rule.TargetId - 1];
        }

        foreach (var kind in ValidContentKinds)
        {
            if (rule.Name.Equals(kind, StringComparison.OrdinalIgnoreCase))
            {
                return kind;
            }
        }

        return null;
    }

    private static string InferPersonRole(string contentKind) => contentKind switch
    {
        "Lecture" => "Speaker",
        "Audiobook" => "Narrator",
        _ => "Singer"
    };
}
