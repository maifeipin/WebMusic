using System;
using System.Collections.Generic;
using System.Linq;
using System.Security.Claims;
using System.Threading.Tasks;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Controllers;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

/// <summary>
/// Validates RFC v2 orthogonal multi-dimensional recall, hierarchical subtree expansion,
/// synonym normalization, MediaTag numeric range filtering, user-scoped online availability,
/// VirtualCollections (with pinned &amp; excluded overrides), and the Zero-Miss Inbox.
/// </summary>
public class MediaCatalogAndVirtualCollectionTests
{
    private static async Task<AppDbContext> CreateRfcScenarioDbAsync()
    {
        var options = new DbContextOptionsBuilder<AppDbContext>()
            .UseSqlite($"Data Source=file:{Guid.NewGuid():N}?mode=memory&cache=shared")
            .Options;
        var db = new AppDbContext(options);
        db.Database.OpenConnection();
        db.Database.EnsureCreated();

        // Users & StorageEndpoints (User 1 owns Main NAS; User 2 owns Private NAS)
        db.Users.AddRange(
            new User { Id = 1, Username = "alice", PasswordHash = "h" },
            new User { Id = 2, Username = "bob", PasswordHash = "h" });

        db.ScanSources.AddRange(
            new ScanSource { Id = 1, Name = "Alice NAS", Path = "smb://nas/alice", UserId = 1 },
            new ScanSource { Id = 2, Name = "Bob Private NAS", Path = "smb://nas/bob", UserId = 2 });

        db.StorageEndpoints.AddRange(
            new StorageEndpoint { Id = 1, UserId = 1, Name = "Alice NAS", Protocol = "SMB", IsOnline = true, Priority = 10, LegacyScanSourceId = 1 },
            new StorageEndpoint { Id = 2, UserId = 2, Name = "Bob Private NAS", Protocol = "SMB", IsOnline = true, Priority = 10, LegacyScanSourceId = 2 });

        // People with aliases
        db.People.AddRange(
            new Person { Id = 1, Name = "傅佩荣", NormalizedName = "傅佩荣", AliasesJson = "[\"Fu Peirong\", \"傅老师\"]" },
            new Person { Id = 2, Name = "杨立华", NormalizedName = "杨立华", AliasesJson = "[\"Yang Lihua\"]" },
            new Person { Id = 3, Name = "Pink Floyd", NormalizedName = "pink floyd", AliasesJson = "[\"平克弗洛伊德\"]" });

        // Collections
        db.Collections.AddRange(
            new Collection { Id = 1, CollectionType = "Course", Title = "傅佩荣讲易经64卦", NormalizedTitle = "傅佩荣讲易经64卦" },
            new Collection { Id = 2, CollectionType = "Album", Title = "The Dark Side of the Moon", NormalizedTitle = "the dark side of the moon", ReleaseYear = 1973 });

        // Hierarchical TaxonomyNodes with synonyms (materialized paths)
        db.TaxonomyNodes.AddRange(
            new TaxonomyNode { Id = 10, Dimension = "topic", Name = "国学", NormalizedName = "国学", Path = "guoxue", IsSystem = true },
            new TaxonomyNode { Id = 11, Dimension = "topic", Name = "易经", NormalizedName = "易经", AliasesJson = "[\"周易\", \"《易经》\"]", ParentId = 10, Path = "guoxue.yijing", IsSystem = true },
            new TaxonomyNode { Id = 12, Dimension = "topic", Name = "论语", NormalizedName = "论语", AliasesJson = "[\"《论语》\"]", ParentId = 10, Path = "guoxue.lunyu", IsSystem = true },
            new TaxonomyNode { Id = 13, Dimension = "topic", Name = "道德经", NormalizedName = "道德经", AliasesJson = "[\"老子\"]", ParentId = 10, Path = "guoxue.daodejing", IsSystem = true },
            new TaxonomyNode { Id = 20, Dimension = "genre", Name = "Rock", NormalizedName = "rock", AliasesJson = "[\"摇滚\"]", Path = "rock", IsSystem = true },
            new TaxonomyNode { Id = 21, Dimension = "genre", Name = "Post-Rock", NormalizedName = "post-rock", ParentId = 20, Path = "rock.post_rock", IsSystem = true },
            new TaxonomyNode { Id = 30, Dimension = "region", Name = "欧美", NormalizedName = "欧美", AliasesJson = "[\"Western\"]", Path = "western", IsSystem = true });

        await db.SaveChangesAsync();

        // MediaItems matching the exact RFC scenario:
        // 101: 傅佩荣 易经 mp3
        // 102: 傅佩荣 易经 mp4
        // 103: 傅佩荣 论语 mp3
        // 104: 傅佩荣 道德经 mp4
        // 105: 杨立华 易经 mp3 (another lecturer's 易经)
        // 106: Pink Floyd Post-Rock mp3 (欧美, Rock subtree, rating 9.2)
        // 107: Uncategorized item missing Person (Zero-Miss Inbox)
        // 108: Uncategorized item missing Topic/Genre (Zero-Miss Inbox)
        // 109: Bob's private 傅佩荣 易经 mp3 (must NOT leak to Alice!)
        // 110: Alice's offline/missing 傅佩荣 易经 mp3 (excluded when OnlyOnline=true)
        db.MediaItems.AddRange(
            new MediaItem { Id = 101, MediaType = "Audio", ContentKind = "Lecture", CanonicalTitle = "傅佩荣讲易经 第01讲", NormalizedTitle = "傅佩荣讲易经 第01讲", SortTitle = "01", CollectionId = 1, TrackOrEpisodeNumber = 1 },
            new MediaItem { Id = 102, MediaType = "Video", ContentKind = "Lecture", CanonicalTitle = "傅佩荣讲易经 视频版 第01讲", NormalizedTitle = "傅佩荣讲易经 视频版 第01讲", SortTitle = "02", CollectionId = 1, TrackOrEpisodeNumber = 1 },
            new MediaItem { Id = 103, MediaType = "Audio", ContentKind = "Lecture", CanonicalTitle = "傅佩荣讲论语 第01讲", NormalizedTitle = "傅佩荣讲论语 第01讲", SortTitle = "03" },
            new MediaItem { Id = 104, MediaType = "Video", ContentKind = "Lecture", CanonicalTitle = "傅佩荣讲道德经 视频版", NormalizedTitle = "傅佩荣讲道德经 视频版", SortTitle = "04" },
            new MediaItem { Id = 105, MediaType = "Audio", ContentKind = "Lecture", CanonicalTitle = "杨立华讲周易 第01讲", NormalizedTitle = "杨立华讲周易 第01讲", SortTitle = "05" },
            new MediaItem { Id = 106, MediaType = "Audio", ContentKind = "Music", CanonicalTitle = "Time", NormalizedTitle = "time", SortTitle = "06", PrimaryRegion = "欧美", CollectionId = 2, ReleaseYear = 1973 },
            new MediaItem { Id = 107, MediaType = "Audio", ContentKind = "Lecture", CanonicalTitle = "未知主讲人国学录音", NormalizedTitle = "未知主讲人国学录音", SortTitle = "07" },
            new MediaItem { Id = 108, MediaType = "Audio", ContentKind = "Music", CanonicalTitle = "未分类曲目", NormalizedTitle = "未分类曲目", SortTitle = "08" },
            new MediaItem { Id = 109, MediaType = "Audio", ContentKind = "Lecture", CanonicalTitle = "Bob Private 傅佩荣易经", NormalizedTitle = "bob private 傅佩荣易经", SortTitle = "09" },
            new MediaItem { Id = 110, MediaType = "Audio", ContentKind = "Lecture", CanonicalTitle = "离线傅佩荣易经", NormalizedTitle = "离线傅佩荣易经", SortTitle = "10" });

        await db.SaveChangesAsync();

        // Physical MediaFiles
        db.MediaFiles.AddRange(
            new MediaFile { Id = 101, ScanSourceId = 1, StorageEndpointId = 1, MediaItemId = 101, FilePath = "smb://nas/alice/yijing/fu01.mp3", MediaType = "audio", FileStatus = "Online", SizeBytes = 1000 },
            new MediaFile { Id = 102, ScanSourceId = 1, StorageEndpointId = 1, MediaItemId = 102, FilePath = "smb://nas/alice/video/fu_yijing01.mp4", MediaType = "video", FileStatus = "Online", SizeBytes = 5000 },
            new MediaFile { Id = 103, ScanSourceId = 1, StorageEndpointId = 1, MediaItemId = 103, FilePath = "smb://nas/alice/lunyu/fu01.mp3", MediaType = "audio", FileStatus = "Online", SizeBytes = 1000 },
            new MediaFile { Id = 104, ScanSourceId = 1, StorageEndpointId = 1, MediaItemId = 104, FilePath = "smb://nas/alice/video/fu_daodejing.mp4", MediaType = "video", FileStatus = "Online", SizeBytes = 5000 },
            new MediaFile { Id = 105, ScanSourceId = 1, StorageEndpointId = 1, MediaItemId = 105, FilePath = "smb://nas/alice/yijing/yang01.mp3", MediaType = "audio", FileStatus = "Online", SizeBytes = 1000 },
            new MediaFile { Id = 106, ScanSourceId = 1, StorageEndpointId = 1, MediaItemId = 106, FilePath = "smb://nas/alice/rock/time.flac", MediaType = "audio", FileStatus = "Online", SizeBytes = 30000 },
            new MediaFile { Id = 107, ScanSourceId = 1, StorageEndpointId = 1, MediaItemId = 107, FilePath = "smb://nas/alice/inbox/no_person.mp3", MediaType = "audio", FileStatus = "Online", SizeBytes = 1000 },
            new MediaFile { Id = 108, ScanSourceId = 1, StorageEndpointId = 1, MediaItemId = 108, FilePath = "smb://nas/alice/inbox/no_topic.mp3", MediaType = "audio", FileStatus = "Online", SizeBytes = 1000 },
            new MediaFile { Id = 109, ScanSourceId = 2, StorageEndpointId = 2, MediaItemId = 109, FilePath = "smb://nas/bob/fu_private.mp3", MediaType = "audio", FileStatus = "Online", SizeBytes = 1000 },
            new MediaFile { Id = 110, ScanSourceId = 1, StorageEndpointId = 1, MediaItemId = 110, FilePath = "smb://nas/alice/yijing/fu_missing.mp3", MediaType = "audio", FileStatus = "Missing", SizeBytes = 1000 });

        // Person links
        db.MediaItemPeople.AddRange(
            new MediaItemPerson { MediaItemId = 101, PersonId = 1, Role = "Speaker" },
            new MediaItemPerson { MediaItemId = 102, PersonId = 1, Role = "Speaker" },
            new MediaItemPerson { MediaItemId = 103, PersonId = 1, Role = "Speaker" },
            new MediaItemPerson { MediaItemId = 104, PersonId = 1, Role = "Speaker" },
            new MediaItemPerson { MediaItemId = 105, PersonId = 2, Role = "Speaker" },
            new MediaItemPerson { MediaItemId = 106, PersonId = 3, Role = "Singer" },
            new MediaItemPerson { MediaItemId = 108, PersonId = 3, Role = "Singer" }, // Has person, missing topic/genre
            new MediaItemPerson { MediaItemId = 109, PersonId = 1, Role = "Speaker" },
            new MediaItemPerson { MediaItemId = 110, PersonId = 1, Role = "Speaker" });

        // Taxonomy links
        db.MediaItemTaxonomies.AddRange(
            new MediaItemTaxonomy { MediaItemId = 101, TaxonomyNodeId = 11 }, // 易经
            new MediaItemTaxonomy { MediaItemId = 102, TaxonomyNodeId = 11 }, // 易经
            new MediaItemTaxonomy { MediaItemId = 103, TaxonomyNodeId = 12 }, // 论语
            new MediaItemTaxonomy { MediaItemId = 104, TaxonomyNodeId = 13 }, // 道德经
            new MediaItemTaxonomy { MediaItemId = 105, TaxonomyNodeId = 11 }, // 易经 (杨立华)
            new MediaItemTaxonomy { MediaItemId = 106, TaxonomyNodeId = 21 }, // Post-Rock (child of Rock)
            new MediaItemTaxonomy { MediaItemId = 106, TaxonomyNodeId = 30 }, // 欧美
            new MediaItemTaxonomy { MediaItemId = 107, TaxonomyNodeId = 11 }, // Has topic, missing Person
            new MediaItemTaxonomy { MediaItemId = 109, TaxonomyNodeId = 11 }, // Bob's private
            new MediaItemTaxonomy { MediaItemId = 110, TaxonomyNodeId = 11 }); // Alice's missing file

        // Numeric rating tag on Pink Floyd track (106)
        db.MediaTags.Add(new MediaTag
        {
            MediaFileId = 106,
            MediaItemId = 106,
            Namespace = "rating",
            Key = "score",
            Value = "9.2",
            NumericValue = 9.2,
            Status = "approved"
        });

        await db.SaveChangesAsync();
        return db;
    }

    private static ClaimsPrincipal CreateUserPrincipal(int userId, string role = "User") =>
        new(new ClaimsIdentity(new[]
        {
            new Claim("sub", userId.ToString()),
            new Claim(ClaimTypes.Role, role)
        }, "mock"));

    [Fact]
    public async Task OrthogonalRecall_RfcScenario_CoversPersonAliasSubtreeSynonymTagRangeAndUserIsolation()
    {
        await using var db = await CreateRfcScenarioDbAsync();
        var catalog = new MediaCatalogService(db);

        // 1. 傅佩荣全集 (via alias "Fu Peirong"): recalls mp3 + mp4 across 易经/论语/道德经, excludes Bob's 109 & Missing 110
        var fuAll = await catalog.SearchAsync(1, false, new MediaCatalogSearchRequest { Person = "Fu Peirong" });
        Assert.Equal(new[] { 101, 102, 103, 104 }, fuAll.Items.Select(i => i.Id).ToArray());

        // 2. 傅佩荣·视频课: person = 傅佩荣 AND media_type = Video -> 102 (易经 mp4) & 104 (道德经 mp4)
        var fuVideos = await catalog.SearchAsync(1, false, new MediaCatalogSearchRequest { Person = "傅佩荣", MediaType = "Video" });
        Assert.Equal(new[] { 102, 104 }, fuVideos.Items.Select(i => i.Id).ToArray());

        // 3. 诸家讲易经 via synonym "周易": recalls 傅佩荣 (101, 102) + 杨立华 (105) + unattributed 易经 (107)
        var yijingBySynonym = await catalog.SearchAsync(1, false, new MediaCatalogSearchRequest
        {
            Taxonomies = new List<TaxonomyFilterCriterion> { new() { Dimension = "topic", Term = "周易", IncludeSubtree = true } }
        });
        Assert.Equal(new[] { 101, 102, 105, 107 }, yijingBySynonym.Items.Select(i => i.Id).ToArray());

        // 4. 国学音频全集: parent topic 国学 subtree expansion AND media_type = Audio -> 101 (易经), 103 (论语), 105 (杨立华易经), 107 (unattributed 易经)
        var guoxueAudio = await catalog.SearchAsync(1, false, new MediaCatalogSearchRequest
        {
            MediaType = "Audio",
            Taxonomies = new List<TaxonomyFilterCriterion> { new() { Dimension = "topic", Term = "国学", IncludeSubtree = true } }
        });
        Assert.Equal(new[] { 101, 103, 105, 107 }, guoxueAudio.Items.Select(i => i.Id).ToArray());

        // 5. 高分欧美摇滚: region = 欧美 AND genre IN subtree(Rock) AND rating >= 8.5 -> 106 (Post-Rock, rating 9.2)
        var highRatedRock = await catalog.SearchAsync(1, false, new MediaCatalogSearchRequest
        {
            Region = "欧美",
            Taxonomies = new List<TaxonomyFilterCriterion> { new() { Dimension = "genre", Term = "Rock", IncludeSubtree = true } },
            TagRanges = new List<MediaTagRangeFilter> { new() { Namespace = "rating", Key = "score", MinValue = 8.5 } }
        });
        Assert.Equal(new[] { 106 }, highRatedRock.Items.Select(i => i.Id).ToArray());

        // Rating threshold above 9.5 excludes 106
        var tooHighRating = await catalog.SearchAsync(1, false, new MediaCatalogSearchRequest
        {
            TagRanges = new List<MediaTagRangeFilter> { new() { Namespace = "rating", Key = "score", MinValue = 9.5 } }
        });
        Assert.Empty(tooHighRating.Items);

        // 6. Online availability toggle: OnlyOnline=false includes Alice's Missing file 110, still excludes Bob's 109
        var fuIncludingOffline = await catalog.SearchAsync(1, false, new MediaCatalogSearchRequest
        {
            Person = "傅佩荣",
            OnlyOnline = false
        });
        Assert.Equal(new[] { 101, 102, 103, 104, 110 }, fuIncludingOffline.Items.Select(i => i.Id).ToArray());

        // 7. User 2 (Bob) only sees Bob's 109, never Alice's items
        var bobSearch = await catalog.SearchAsync(2, false, new MediaCatalogSearchRequest { Person = "傅佩荣" });
        Assert.Equal(new[] { 109 }, bobSearch.Items.Select(i => i.Id).ToArray());
    }

    [Fact]
    public async Task ZeroMissInbox_ReturnsItemsMissingPersonOrPrimaryTaxonomy()
    {
        await using var db = await CreateRfcScenarioDbAsync();
        var catalog = new MediaCatalogService(db);
        var controller = new MediaCatalogController(catalog)
        {
            ControllerContext = new ControllerContext
            {
                HttpContext = new DefaultHttpContext { User = CreateUserPrincipal(1) }
            }
        };

        var actionResult = await controller.GetZeroMissInbox();
        var ok = Assert.IsType<OkObjectResult>(actionResult.Result);
        var inbox = Assert.IsType<MediaCatalogSearchResult>(ok.Value);

        Assert.Equal(2, inbox.Total);
        var item107 = Assert.Single(inbox.Items, i => i.Id == 107);
        Assert.True(item107.MissingPerson);
        Assert.False(item107.MissingPrimaryTaxonomy);

        var item108 = Assert.Single(inbox.Items, i => i.Id == 108);
        Assert.False(item108.MissingPerson);
        Assert.True(item108.MissingPrimaryTaxonomy);
    }

    [Fact]
    public async Task VirtualCollectionsController_CrudAndExecutionWithPinnedAndExcludedOverrides()
    {
        await using var db = await CreateRfcScenarioDbAsync();
        var catalog = new MediaCatalogService(db);
        var vcService = new VirtualCollectionService(db, catalog);
        var controller = new VirtualCollectionsController(vcService)
        {
            ControllerContext = new ControllerContext
            {
                HttpContext = new DefaultHttpContext { User = CreateUserPrincipal(1) }
            }
        };

        // Create "诸家讲易经" virtual collection using synonym "周易",
        // pinning 106 (Pink Floyd) to the top and excluding 107 (unattributed)
        var createRes = await controller.Create(new VirtualCollectionUpsertRequest
        {
            Name = "诸家讲易经精选",
            Description = "基于周易同义词的动态视图，置顶106，排除107",
            FilterRule = new MediaCatalogSearchRequest
            {
                Taxonomies = new List<TaxonomyFilterCriterion>
                {
                    new() { Dimension = "topic", Term = "周易", IncludeSubtree = true }
                }
            },
            PinnedItemIds = new List<int> { 106 },
            ExcludedItemIds = new List<int> { 107 }
        });

        var createdResult = Assert.IsType<CreatedAtActionResult>(createRes.Result);
        var vc = Assert.IsType<VirtualCollection>(createdResult.Value);
        Assert.Equal(1, vc.UserId);

        // Execute dynamic view
        var execRes = await controller.Execute(vc.Id);
        var execOk = Assert.IsType<OkObjectResult>(execRes.Result);
        var execPayload = Assert.IsType<VirtualCollectionExecutionResult>(execOk.Value);

        // Pinned 106 appears FIRST, followed by 101, 102, 105; 107 is excluded; Bob's 109 is never visible
        Assert.Equal(4, execPayload.Total);
        Assert.Equal(new[] { 106, 101, 102, 105 }, execPayload.Items.Select(i => i.Id).ToArray());

        // User 2 cannot read or execute User 1's VirtualCollection
        controller.ControllerContext.HttpContext.User = CreateUserPrincipal(2);
        var bobExec = await controller.Execute(vc.Id);
        Assert.IsType<NotFoundResult>(bobExec.Result);

        // Switch back to User 1: Update & Delete
        controller.ControllerContext.HttpContext.User = CreateUserPrincipal(1);
        var updateRes = await controller.Update(vc.Id, new VirtualCollectionUpsertRequest
        {
            Name = "诸家讲易经（仅音频）",
            FilterRule = new MediaCatalogSearchRequest
            {
                MediaType = "Audio",
                Taxonomies = new List<TaxonomyFilterCriterion>
                {
                    new() { Dimension = "topic", Term = "易经", IncludeSubtree = true }
                }
            },
            PinnedItemIds = new List<int>(),
            ExcludedItemIds = new List<int> { 107 }
        });
        Assert.IsType<OkObjectResult>(updateRes.Result);

        var execAfterUpdate = Assert.IsType<VirtualCollectionExecutionResult>(
            Assert.IsType<OkObjectResult>((await controller.Execute(vc.Id)).Result).Value);
        Assert.Equal(new[] { 101, 105 }, execAfterUpdate.Items.Select(i => i.Id).ToArray());

        var deleteRes = await controller.Delete(vc.Id);
        Assert.IsType<NoContentResult>(deleteRes);
        Assert.IsType<NotFoundResult>((await controller.GetById(vc.Id)).Result);
    }

    [Fact]
    public async Task TaxonomyController_ResolveSynonymAndSubtree_AndCreateChildNode()
    {
        await using var db = await CreateRfcScenarioDbAsync();
        var catalog = new MediaCatalogService(db);
        var controller = new TaxonomyController(db, catalog)
        {
            ControllerContext = new ControllerContext
            {
                HttpContext = new DefaultHttpContext { User = CreateUserPrincipal(1) }
            }
        };

        // Resolve parent "国学" expands to 10 (国学), 11 (易经), 12 (论语), 13 (道德经)
        var resolveParent = Assert.IsType<TaxonomyResolutionResult>(
            Assert.IsType<OkObjectResult>((await controller.Resolve("国学", "topic")).Result).Value);
        Assert.Equal(new[] { 10, 11, 12, 13 }, resolveParent.ExpandedNodeIds.ToArray());

        // Resolve synonym "周易" maps to node 11 (易经)
        var resolveSynonym = Assert.IsType<TaxonomyResolutionResult>(
            Assert.IsType<OkObjectResult>((await controller.Resolve("周易", "topic")).Result).Value);
        Assert.Equal(new[] { 11 }, resolveSynonym.ExpandedNodeIds.ToArray());

        // Create a child node under 易经 and verify materialized Path
        var createRes = await controller.CreateNode(new TaxonomyController.TaxonomyNodeUpsertRequest
        {
            Dimension = "topic",
            Name = "六十四卦",
            ParentId = 11,
            PathSegment = "64gua",
            Aliases = new List<string> { "64卦" }
        });
        var created = Assert.IsType<TaxonomyNode>(Assert.IsType<CreatedAtActionResult>(createRes.Result).Value);
        Assert.Equal("guoxue.yijing.64gua", created.Path);
        Assert.Equal(1, created.UserId);
    }

    [Fact]
    public async Task MediaCatalogController_ShortChineseQueries_AllFiltersAndSorting_AndGetItem()
    {
        await using var db = await CreateRfcScenarioDbAsync();

        // Add 王菲 (2-char Chinese name + alias "Faye Wong") with language & chart tags
        db.People.Add(new Person
        {
            Id = 4,
            Name = "王菲",
            NormalizedName = "王菲",
            AliasesJson = "[\"Faye Wong\", \"王靖雯\"]"
        });
        db.TaxonomyNodes.Add(new TaxonomyNode
        {
            Id = 40,
            Dimension = "language",
            Name = "粤语",
            NormalizedName = "粤语",
            AliasesJson = "[\"Cantonese\"]",
            Path = "cantonese",
            IsSystem = true
        });
        db.MediaItems.Add(new MediaItem
        {
            Id = 111,
            MediaType = "Audio",
            ContentKind = "Music",
            CanonicalTitle = "红豆",
            NormalizedTitle = "红豆",
            SortTitle = "11",
            DurationMs = 255_000,
            ReleaseYear = 1998,
            PrimaryLanguage = "国语",
            PrimaryRegion = "华语",
            DiscNumber = 1,
            TrackOrEpisodeNumber = 5
        });
        db.MediaFiles.Add(new MediaFile
        {
            Id = 111,
            ScanSourceId = 1,
            StorageEndpointId = 1,
            MediaItemId = 111,
            FilePath = "smb://nas/alice/cpop/hongdou.flac",
            MediaType = "audio",
            FileStatus = "Online",
            SizeBytes = 25_000
        });
        db.MediaItemPeople.Add(new MediaItemPerson { MediaItemId = 111, PersonId = 4, Role = "Singer" });
        db.MediaItemTaxonomies.Add(new MediaItemTaxonomy { MediaItemId = 111, TaxonomyNodeId = 40 });
        db.MediaTags.Add(new MediaTag
        {
            MediaFileId = 111,
            MediaItemId = 111,
            Namespace = "chart",
            Key = "rank",
            Value = "3",
            NumericValue = 3,
            Status = "approved"
        });
        await db.SaveChangesAsync();

        var catalog = new MediaCatalogService(db);
        var controller = new MediaCatalogController(catalog)
        {
            ControllerContext = new ControllerContext
            {
                HttpContext = new DefaultHttpContext { User = CreateUserPrincipal(1) }
            }
        };

        // 1. Short 2-char Chinese query "易经" via GET /api/catalog/search
        var qYijing = Assert.IsType<MediaCatalogSearchResult>(
            Assert.IsType<OkObjectResult>((await controller.SearchGet(q: "易经")).Result).Value);
        Assert.Contains(101, qYijing.Items.Select(i => i.Id));
        Assert.Contains(102, qYijing.Items.Select(i => i.Id));

        // 2. Short 2-char Chinese query "王菲" matches via Person name; alias "王靖雯" also matches
        var qWangFei = Assert.IsType<MediaCatalogSearchResult>(
            Assert.IsType<OkObjectResult>((await controller.SearchGet(q: "王菲")).Result).Value);
        Assert.Equal(new[] { 111 }, qWangFei.Items.Select(i => i.Id).ToArray());

        var qAlias = Assert.IsType<MediaCatalogSearchResult>(
            Assert.IsType<OkObjectResult>((await controller.SearchGet(q: "王靖雯")).Result).Value);
        Assert.Equal(new[] { 111 }, qAlias.Items.Select(i => i.Id).ToArray());

        // 3. GET with taxonomy (with and without dimension prefix) and tagKey numeric range
        var getTaxAndTag = Assert.IsType<MediaCatalogSearchResult>(
            Assert.IsType<OkObjectResult>((await controller.SearchGet(
                taxonomy: new List<string> { "language:Cantonese", "粤语", "  " },
                tagNamespace: "chart",
                tagKey: "rank",
                tagMin: 1,
                tagMax: 10)).Result).Value);
        Assert.Equal(new[] { 111 }, getTaxAndTag.Items.Select(i => i.Id).ToArray());

        // 4. POST /api/catalog/search covering PersonId+PersonRole, CollectionId, Collection, ContentKind/ContentKinds, Language, TaxonomyNodeIds, Sorting
        var postByPersonIdRole = Assert.IsType<MediaCatalogSearchResult>(
            Assert.IsType<OkObjectResult>((await controller.SearchPost(new MediaCatalogSearchRequest
            {
                PersonId = 4,
                PersonRole = "Singer",
                Language = "国语",
                ContentKinds = new List<string> { "Music" },
                SortBy = "year",
                SortDirection = "desc"
            })).Result).Value);
        Assert.Equal(new[] { 111 }, postByPersonIdRole.Items.Select(i => i.Id).ToArray());

        var postByCollection = Assert.IsType<MediaCatalogSearchResult>(
            Assert.IsType<OkObjectResult>((await controller.SearchPost(new MediaCatalogSearchRequest
            {
                Collection = "傅佩荣讲易经",
                SortBy = "episode",
                SortDirection = "asc"
            })).Result).Value);
        Assert.Equal(new[] { 101, 102 }, postByCollection.Items.Select(i => i.Id).ToArray());

        var postByCollectionIdAndNodeIds = Assert.IsType<MediaCatalogSearchResult>(
            Assert.IsType<OkObjectResult>((await controller.SearchPost(new MediaCatalogSearchRequest
            {
                CollectionId = 2,
                TaxonomyNodeIds = new List<int> { 20 }, // Rock -> expands to Post-Rock (21)
                SortBy = "duration",
                SortDirection = "desc"
            })).Result).Value);
        Assert.Equal(new[] { 106 }, postByCollectionIdAndNodeIds.Items.Select(i => i.Id).ToArray());

        // CreatedAt sorting & Person+PersonRole & ContentKind & unknown person/collection/taxonomy empty results
        var postCreatedAt = Assert.IsType<MediaCatalogSearchResult>(
            Assert.IsType<OkObjectResult>((await controller.SearchPost(new MediaCatalogSearchRequest
            {
                Person = "傅佩荣",
                PersonRole = "Speaker",
                ContentKind = "Lecture",
                SortBy = "createdAt",
                SortDirection = "desc"
            })).Result).Value);
        Assert.Equal(4, postCreatedAt.Total);

        var postEmptyPerson = Assert.IsType<MediaCatalogSearchResult>(
            Assert.IsType<OkObjectResult>((await controller.SearchPost(new MediaCatalogSearchRequest { Person = "NoSuchPerson" })).Result).Value);
        Assert.Empty(postEmptyPerson.Items);

        var postEmptyCollection = Assert.IsType<MediaCatalogSearchResult>(
            Assert.IsType<OkObjectResult>((await controller.SearchPost(new MediaCatalogSearchRequest { Collection = "NoSuchCollection" })).Result).Value);
        Assert.Empty(postEmptyCollection.Items);

        var postEmptyTaxonomy = Assert.IsType<MediaCatalogSearchResult>(
            Assert.IsType<OkObjectResult>((await controller.SearchPost(new MediaCatalogSearchRequest
            {
                Taxonomies = new List<TaxonomyFilterCriterion> { new() { Dimension = "topic", Term = "NoSuchTopic" } }
            })).Result).Value);
        Assert.Empty(postEmptyTaxonomy.Items);

        // 5. GetItem: visible item returns Ok, Bob's private item 109 returns NotFound
        var okItem = Assert.IsType<OkObjectResult>((await controller.GetItem(111)).Result);
        var dto = Assert.IsType<CatalogMediaItemDto>(okItem.Value);
        Assert.Equal("红豆", dto.CanonicalTitle);
        Assert.IsType<NotFoundResult>((await controller.GetItem(109)).Result);
    }

    [Fact]
    public async Task TaxonomyController_FullCrud_AttachDetach_ValidationAndAuthorization()
    {
        await using var db = await CreateRfcScenarioDbAsync();
        var catalog = new MediaCatalogService(db);
        var controller = new TaxonomyController(db, catalog)
        {
            ControllerContext = new ControllerContext
            {
                HttpContext = new DefaultHttpContext { User = CreateUserPrincipal(1) }
            }
        };

        // GetNodes: all and filtered by dimension
        var allNodes = Assert.IsType<List<TaxonomyNode>>(
            Assert.IsType<OkObjectResult>((await controller.GetNodes()).Result).Value);
        Assert.True(allNodes.Count >= 7);

        var topicNodes = Assert.IsType<List<TaxonomyNode>>(
            Assert.IsType<OkObjectResult>((await controller.GetNodes(dimension: "topic")).Result).Value);
        Assert.All(topicNodes, n => Assert.Equal("topic", n.Dimension));

        // Resolve empty term -> BadRequest
        Assert.IsType<BadRequestObjectResult>((await controller.Resolve("")).Result);

        // CreateNode validation errors
        Assert.IsType<BadRequestObjectResult>((await controller.CreateNode(new TaxonomyController.TaxonomyNodeUpsertRequest { Name = " " })).Result);
        Assert.IsType<BadRequestObjectResult>((await controller.CreateNode(new TaxonomyController.TaxonomyNodeUpsertRequest { Name = "Orphan", ParentId = 9999 })).Result);

        // Create parent + child node for User 1
        var parentCreated = Assert.IsType<TaxonomyNode>(
            Assert.IsType<CreatedAtActionResult>((await controller.CreateNode(new TaxonomyController.TaxonomyNodeUpsertRequest
            {
                Dimension = "mood",
                Name = "冥想",
                PathSegment = "!!!", // exercises fallback slug "node"
                Aliases = new List<string> { "Meditation" }
            })).Result).Value);
        Assert.Equal("node", parentCreated.Path);

        var childCreated = Assert.IsType<TaxonomyNode>(
            Assert.IsType<CreatedAtActionResult>((await controller.CreateNode(new TaxonomyController.TaxonomyNodeUpsertRequest
            {
                Dimension = "mood",
                Name = "静心",
                ParentId = parentCreated.Id,
                PathSegment = "calm"
            })).Result).Value);

        // UpdateNode: owner succeeds, non-owner gets Forbid, missing gets NotFound
        var updated = Assert.IsType<TaxonomyNode>(
            Assert.IsType<OkObjectResult>((await controller.UpdateNode(childCreated.Id, new TaxonomyController.TaxonomyNodeUpsertRequest
            {
                Name = "深层静心",
                Aliases = new List<string> { "Deep Calm" }
            })).Result).Value);
        Assert.Equal("深层静心", updated.Name);

        Assert.IsType<NotFoundResult>((await controller.UpdateNode(99999, new TaxonomyController.TaxonomyNodeUpsertRequest { Name = "X" })).Result);

        controller.ControllerContext.HttpContext.User = CreateUserPrincipal(2);
        Assert.IsType<ForbidResult>((await controller.UpdateNode(childCreated.Id, new TaxonomyController.TaxonomyNodeUpsertRequest { Name = "Hack" })).Result);
        Assert.IsType<ForbidResult>(await controller.DeleteNode(childCreated.Id));

        // Switch back to User 1: Attach & Detach on item 101
        controller.ControllerContext.HttpContext.User = CreateUserPrincipal(1);
        Assert.IsType<NotFoundObjectResult>(await controller.AttachNodeToItem(99999, childCreated.Id));
        Assert.IsType<NotFoundObjectResult>(await controller.AttachNodeToItem(101, 99999));

        Assert.IsType<OkObjectResult>(await controller.AttachNodeToItem(101, childCreated.Id, source: "Manual"));
        // Idempotent second attach
        Assert.IsType<OkObjectResult>(await controller.AttachNodeToItem(101, childCreated.Id));

        Assert.IsType<NoContentResult>(await controller.DetachNodeFromItem(101, childCreated.Id));
        Assert.IsType<NotFoundResult>(await controller.DetachNodeFromItem(101, childCreated.Id));

        // DeleteNode: parent with child -> Conflict; delete child -> NoContent; delete parent -> NoContent; missing -> NotFound
        Assert.IsType<ConflictObjectResult>(await controller.DeleteNode(parentCreated.Id));
        Assert.IsType<NoContentResult>(await controller.DeleteNode(childCreated.Id));
        Assert.IsType<NoContentResult>(await controller.DeleteNode(parentCreated.Id));
        Assert.IsType<NotFoundResult>(await controller.DeleteNode(99999));
    }

    [Fact]
    public async Task VirtualCollectionsController_List_InvalidJson_MalformedDbRule_AndUserIsolation()
    {
        await using var db = await CreateRfcScenarioDbAsync();
        var catalog = new MediaCatalogService(db);
        var vcService = new VirtualCollectionService(db, catalog);
        var controller = new VirtualCollectionsController(vcService)
        {
            ControllerContext = new ControllerContext
            {
                HttpContext = new DefaultHttpContext { User = CreateUserPrincipal(1) }
            }
        };

        // Empty name -> BadRequest
        Assert.IsType<BadRequestObjectResult>((await controller.Create(new VirtualCollectionUpsertRequest { Name = "  " })).Result);

        // Invalid FilterRuleJson on Create -> BadRequest
        Assert.IsType<BadRequestObjectResult>((await controller.Create(new VirtualCollectionUpsertRequest
        {
            Name = "Bad Json",
            FilterRuleJson = "{not-valid-json"
        })).Result);

        // Valid Create with FilterRuleJson
        var created = Assert.IsType<VirtualCollection>(
            Assert.IsType<CreatedAtActionResult>((await controller.Create(new VirtualCollectionUpsertRequest
            {
                Name = "Raw Json View",
                FilterRuleJson = "{\"mediaType\":\"Video\"}",
                PinnedItemIds = new List<int> { 109, 106 }, // 109 belongs to Bob -> must be filtered out!
                ExcludedItemIds = new List<int> { 104 }
            })).Result).Value);

        // List & GetById
        var list = Assert.IsType<List<VirtualCollection>>(
            Assert.IsType<OkObjectResult>((await controller.List()).Result).Value);
        Assert.Single(list);

        var fetched = Assert.IsType<VirtualCollection>(
            Assert.IsType<OkObjectResult>((await controller.GetById(created.Id)).Result).Value);
        Assert.Equal("Raw Json View", fetched.Name);

        // Execute: Bob's 109 is NOT leaked even though pinned; 106 is pinned first, 102 matches Video, 104 is excluded
        var exec = Assert.IsType<VirtualCollectionExecutionResult>(
            Assert.IsType<OkObjectResult>((await controller.Execute(created.Id)).Result).Value);
        Assert.Equal(new[] { 106, 102 }, exec.Items.Select(i => i.Id).ToArray());

        // Invalid FilterRuleJson on Update -> BadRequest
        Assert.IsType<BadRequestObjectResult>((await controller.Update(created.Id, new VirtualCollectionUpsertRequest
        {
            Name = "Raw Json View",
            FilterRuleJson = "{broken"
        })).Result);

        // Corrupt JSON directly in DB -> Execute gracefully falls back instead of crashing
        var dbRow = await db.VirtualCollections.FirstAsync(v => v.Id == created.Id);
        dbRow.FilterRuleJson = "{corrupted";
        dbRow.PinnedItemIdsJson = "[bad";
        dbRow.ExcludedItemIdsJson = "";
        await db.SaveChangesAsync();

        var fallbackExec = Assert.IsType<VirtualCollectionExecutionResult>(
            Assert.IsType<OkObjectResult>((await controller.Execute(created.Id)).Result).Value);
        Assert.True(fallbackExec.Total > 0);

        // User 2 cannot list, update, or delete User 1's collection
        controller.ControllerContext.HttpContext.User = CreateUserPrincipal(2);
        var bobList = Assert.IsType<List<VirtualCollection>>(
            Assert.IsType<OkObjectResult>((await controller.List()).Result).Value);
        Assert.Empty(bobList);
        Assert.IsType<NotFoundResult>((await controller.Update(created.Id, new VirtualCollectionUpsertRequest { Name = "X" })).Result);
        Assert.IsType<NotFoundResult>(await controller.Delete(created.Id));
    }
}
