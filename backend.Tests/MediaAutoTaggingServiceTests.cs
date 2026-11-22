using System;
using System.Linq;
using System.Threading.Tasks;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

public class MediaAutoTaggingServiceTests
{
    private static AppDbContext CreateSqliteDb()
    {
        var options = new DbContextOptionsBuilder<AppDbContext>()
            .UseSqlite($"Data Source=file:autotag_{Guid.NewGuid():N}?mode=memory&cache=shared")
            .Options;
        var db = new AppDbContext(options);
        db.Database.OpenConnection();
        db.Database.EnsureCreated();
        db.Users.AddRange(
            new User { Id = 1, Username = "alice", PasswordHash = "h" },
            new User { Id = 2, Username = "bob", PasswordHash = "h" });
        db.SaveChanges();
        return db;
    }

    [Fact]
    public async Task ApplyRulesAndInheritance_PrefixAndRegexRules_PriorityAndUserIsolation()
    {
        await using var db = CreateSqliteDb();

        db.People.AddRange(
            new Person { Id = 1, Name = "傅佩荣", NormalizedName = "傅佩荣" },
            new Person { Id = 2, Name = "Bob Private Speaker", NormalizedName = "bob private speaker" });
        db.Collections.AddRange(
            new Collection { Id = 10, CollectionType = "Course", Title = "傅佩荣讲易经", NormalizedTitle = "傅佩荣讲易经" },
            new Collection { Id = 11, CollectionType = "Course", Title = "备用课程", NormalizedTitle = "备用课程" });
        db.TaxonomyNodes.AddRange(
            new TaxonomyNode { Id = 20, Dimension = "topic", Name = "易经", NormalizedName = "易经", Path = "guoxue.yijing", IsSystem = true },
            new TaxonomyNode { Id = 21, Dimension = "topic", Name = "国学", NormalizedName = "国学", Path = "guoxue", IsSystem = true });

        var item = new MediaItem
        {
            Id = 100,
            MediaType = "Audio",
            ContentKind = "Music",
            CanonicalTitle = "易经第01讲",
            NormalizedTitle = "易经第01讲"
        };
        db.MediaItems.Add(item);

        // Rules with priorities, prefix, regex, invalid regex, disabled rule, and other-user rule
        db.AutoTagRules.AddRange(
            // Priority 10: Regex matches /lectures/fupeirong/ -> ContentKind = Lecture (TargetId = 4)
            new AutoTagRule
            {
                Name = "Lecture Regex",
                Pattern = @"/lectures/fupeirong/\d+.*\.mp3$",
                IsRegex = true,
                TargetType = "ContentKind",
                TargetId = 4, // Lecture
                Priority = 10,
                IsEnabled = true,
                UserId = null
            },
            // Priority 20: Prefix rule assigns Collection 10 first (wins over Priority 30)
            new AutoTagRule
            {
                Name = "Primary Course",
                Pattern = @"\lectures\fupeirong\",
                IsRegex = false,
                TargetType = "Collection",
                TargetId = 10,
                Priority = 20,
                IsEnabled = true,
                UserId = 1
            },
            // Priority 30: Second Collection rule should not overwrite already-assigned CollectionId
            new AutoTagRule
            {
                Name = "Fallback Course",
                Pattern = "/lectures/",
                IsRegex = false,
                TargetType = "Collection",
                TargetId = 11,
                Priority = 30,
                IsEnabled = true,
                UserId = 1
            },
            // Priority 40: Person rule (should infer Role = "Speaker" because ContentKind was updated to Lecture)
            new AutoTagRule
            {
                Name = "Assign Fu",
                Pattern = "/lectures/fupeirong/",
                IsRegex = false,
                TargetType = "Person",
                TargetId = 1,
                Priority = 40,
                IsEnabled = true,
                UserId = null
            },
            // Priority 50: TaxonomyNode rule
            new AutoTagRule
            {
                Name = "Assign Yijing",
                Pattern = "yijing|fupeirong",
                IsRegex = true,
                TargetType = "TaxonomyNode",
                TargetId = 20,
                Priority = 50,
                IsEnabled = true,
                UserId = 1
            },
            // Invalid regex must be safely ignored without throwing
            new AutoTagRule
            {
                Name = "Broken Regex",
                Pattern = "[unclosed(",
                IsRegex = true,
                TargetType = "TaxonomyNode",
                TargetId = 21,
                Priority = 55,
                IsEnabled = true,
                UserId = 1
            },
            // Empty pattern ignored
            new AutoTagRule
            {
                Name = "Empty Pattern",
                Pattern = "   ",
                IsRegex = false,
                TargetType = "TaxonomyNode",
                TargetId = 21,
                Priority = 56,
                IsEnabled = true,
                UserId = 1
            },
            // Disabled rule must not fire
            new AutoTagRule
            {
                Name = "Disabled Rule",
                Pattern = "/lectures/",
                IsRegex = false,
                TargetType = "TaxonomyNode",
                TargetId = 21,
                Priority = 60,
                IsEnabled = false,
                UserId = 1
            },
            // Bob's user-scoped rule must NOT fire for Alice (userId = 1)
            new AutoTagRule
            {
                Name = "Bob Only",
                Pattern = "/lectures/",
                IsRegex = false,
                TargetType = "Person",
                TargetId = 2,
                Priority = 5,
                IsEnabled = true,
                UserId = 2
            });

        await db.SaveChangesAsync();

        var service = new MediaAutoTaggingService(db);
        var result = await service.ApplyRulesAndInheritanceAsync(
            item,
            @"smb://nas/lectures\fupeirong\01_qian.mp3",
            userId: 1);
        await db.SaveChangesAsync();

        Assert.True(result.ContentKindUpdated);
        Assert.Equal("Lecture", item.ContentKind);
        Assert.True(result.CollectionAssigned);
        Assert.Equal(10, item.CollectionId);
        Assert.Equal(1, result.PeopleAdded);
        Assert.Equal(1, result.TaxonomiesAdded);
        Assert.Equal(5, result.RulesMatched);

        var people = await db.MediaItemPeople.Where(mp => mp.MediaItemId == 100).ToListAsync();
        var link = Assert.Single(people);
        Assert.Equal(1, link.PersonId);
        Assert.Equal("Speaker", link.Role);

        var taxes = await db.MediaItemTaxonomies.Where(mt => mt.MediaItemId == 100).ToListAsync();
        var tax = Assert.Single(taxes);
        Assert.Equal(20, tax.TaxonomyNodeId);
        Assert.Equal("AutoTagRule", tax.Source);

        // Re-running is idempotent (no duplicate People/Taxonomies)
        var second = await service.ApplyRulesAndInheritanceAsync(
            item,
            "smb://nas/lectures/fupeirong/01_qian.mp3",
            userId: 1);
        Assert.Equal(0, second.PeopleAdded);
        Assert.Equal(0, second.TaxonomiesAdded);
        Assert.False(second.CollectionAssigned);
        Assert.False(second.ContentKindUpdated);
    }

    [Fact]
    public async Task ApplyRulesAndInheritance_ContentKindResolvedByNameFallback_AndAudiobookCollectionInheritance()
    {
        await using var db = CreateSqliteDb();

        db.People.AddRange(
            new Person { Id = 1, Name = "播讲人甲", NormalizedName = "播讲人甲" },
            new Person { Id = 2, Name = "播讲人乙", NormalizedName = "播讲人乙" });
        db.Collections.Add(new Collection
        {
            Id = 10,
            CollectionType = "Audiobook",
            Title = "三体有声书",
            NormalizedTitle = "三体有声书"
        });
        db.TaxonomyNodes.Add(new TaxonomyNode
        {
            Id = 20,
            Dimension = "genre",
            Name = "科幻",
            NormalizedName = "科幻",
            Path = "scifi",
            IsSystem = true
        });

        // Existing sibling in the audiobook collection
        var sibling = new MediaItem
        {
            Id = 101,
            MediaType = "Audio",
            ContentKind = "Audiobook",
            CanonicalTitle = "三体 第01集",
            NormalizedTitle = "三体 第01集",
            CollectionId = 10
        };
        // Newly scanned item in the same collection with default ContentKind = "Music"
        var newEpisode = new MediaItem
        {
            Id = 102,
            MediaType = "Audio",
            ContentKind = "Music",
            CanonicalTitle = "三体 第02集",
            NormalizedTitle = "三体 第02集",
            CollectionId = 10
        };
        db.MediaItems.AddRange(sibling, newEpisode);
        db.MediaItemPeople.AddRange(
            new MediaItemPerson { MediaItemId = 101, PersonId = 1, Role = "Narrator", OrderIndex = 0 },
            new MediaItemPerson { MediaItemId = 101, PersonId = 2, Role = "", OrderIndex = 1 });
        db.MediaItemTaxonomies.Add(new MediaItemTaxonomy
        {
            MediaItemId = 101,
            TaxonomyNodeId = 20,
            Source = "Manual",
            Confidence = 1.0
        });
        await db.SaveChangesAsync();

        var service = new MediaAutoTaggingService(db);
        var result = await service.ApplyRulesAndInheritanceAsync(
            newEpisode,
            "smb://nas/audiobooks/santi/02.mp3",
            userId: 1);
        await db.SaveChangesAsync();

        Assert.True(result.ContentKindUpdated);
        Assert.Equal("Audiobook", newEpisode.ContentKind);
        Assert.Equal(2, result.InheritedPeopleAdded);
        Assert.Equal(1, result.InheritedTaxonomiesAdded);

        var inheritedPeople = await db.MediaItemPeople
            .Where(mp => mp.MediaItemId == 102)
            .OrderBy(mp => mp.OrderIndex)
            .ToListAsync();
        Assert.Equal(2, inheritedPeople.Count);
        Assert.All(inheritedPeople, p => Assert.Equal("Narrator", p.Role));

        var inheritedTax = await db.MediaItemTaxonomies.SingleAsync(mt => mt.MediaItemId == 102);
        Assert.Equal(20, inheritedTax.TaxonomyNodeId);
        Assert.Equal("CollectionInherited", inheritedTax.Source);
    }

    [Fact]
    public async Task ApplyRulesAndInheritance_CourseCollectionUpdatesMusicToLecture_AndNameBasedContentKindRule()
    {
        await using var db = CreateSqliteDb();

        db.Collections.Add(new Collection
        {
            Id = 10,
            CollectionType = "Course",
            Title = "国学精讲",
            NormalizedTitle = "国学精讲"
        });

        var courseItem = new MediaItem
        {
            Id = 201,
            MediaType = "Audio",
            ContentKind = "Music",
            CanonicalTitle = "导论",
            NormalizedTitle = "导论",
            CollectionId = 10
        };
        var mvItem = new MediaItem
        {
            Id = 202,
            MediaType = "Video",
            ContentKind = "Video",
            CanonicalTitle = "MV Track",
            NormalizedTitle = "mv track"
        };
        db.MediaItems.AddRange(courseItem, mvItem);

        // ContentKind rule with TargetId = 0 resolved by rule Name = "MusicVideo"
        db.AutoTagRules.AddRange(
            new AutoTagRule
            {
                Name = "MusicVideo",
                Pattern = "/mv/",
                IsRegex = false,
                TargetType = "ContentKind",
                TargetId = 0,
                Priority = 10,
                IsEnabled = true
            },
            new AutoTagRule
            {
                Name = "UnknownKind",
                Pattern = "/mv/",
                IsRegex = false,
                TargetType = "ContentKind",
                TargetId = 0,
                Priority = 20,
                IsEnabled = true
            });
        await db.SaveChangesAsync();

        var service = new MediaAutoTaggingService(db);

        var courseRes = await service.ApplyRulesAndInheritanceAsync(courseItem, "/courses/01.mp3", userId: 1);
        Assert.True(courseRes.ContentKindUpdated);
        Assert.Equal("Lecture", courseItem.ContentKind);

        var mvRes = await service.ApplyRulesAndInheritanceAsync(mvItem, "/media/mv/song.mp4", userId: 1);
        Assert.True(mvRes.ContentKindUpdated);
        Assert.Equal("MusicVideo", mvItem.ContentKind);
        Assert.Equal(2, mvRes.RulesMatched);
    }
}
