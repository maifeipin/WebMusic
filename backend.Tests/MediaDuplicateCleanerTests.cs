using System.Security.Cryptography;
using System.Text.Json;
using Microsoft.EntityFrameworkCore;
using WebMusic.Backend.Data;
using WebMusic.Backend.Models;
using WebMusic.Backend.Services;
using Xunit;

namespace WebMusic.Backend.Tests;

public class MediaDuplicateCleanerTests : IDisposable
{
    private readonly string _tempDir;

    public MediaDuplicateCleanerTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), "webmusic_dedupe_tests_" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        if (Directory.Exists(_tempDir))
        {
            try { Directory.Delete(_tempDir, true); } catch { }
        }
    }

    private AppDbContext CreateInMemoryDbContext(string dbName)
    {
        var options = new DbContextOptionsBuilder<AppDbContext>()
            .UseSqlite($"Data Source=file:{dbName}?mode=memory&cache=shared")
            .Options;
        var context = new AppDbContext(options);
        context.Database.OpenConnection();
        context.Database.EnsureCreated();
        context.ScanSources.Add(new ScanSource { Id = 1, Name = "Test", Path = "/music", Type = "local" });
        context.Users.Add(new User { Id = 1, Username = "u" + Guid.NewGuid().ToString("N")[..12], PasswordHash = "x", IsAdmin = false });
        context.SaveChanges();
        return context;
    }

    private MediaFile NewMedia(int id, string title, string artist, string album, int seconds, long size, string hash, string path = "")
        => new()
        {
            Id = id,
            ScanSourceId = 1,
            FilePath = path.Length > 0 ? path : $"/music/{id}.mp3",
            Title = title,
            Artist = artist,
            Album = album,
            Duration = TimeSpan.FromSeconds(seconds),
            SizeBytes = size,
            FileHash = hash,
            Genre = "Pop",
            Year = 2020
        };

    [Fact]
    public async Task ByteHash_IdenticalHash_ClustersAndPicksHighestScore()
    {
        var db = CreateInMemoryDbContext("dedupe_byte_" + Guid.NewGuid().ToString("N"));
        var low = NewMedia(1, "Song", "A", "Album", 200, 3_200_000, "hash1"); // 128kbps
        var high = NewMedia(2, "Song", "A", "Album", 200, 8_000_000, "hash1"); // 320kbps
        db.MediaFiles.AddRange(low, high);
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "byte-hash");

        Assert.Equal(1, report.TotalGroups);
        Assert.Equal(1, report.RemoveCount);
        Assert.Equal(2, report.KeptTotalMembers());
        var group = report.Groups[0];
        Assert.Equal(high.Id, group.KeptId); // keep higher bitrate copy
        Assert.Contains(group.Members, m => m.MediaFileId == low.Id && m.Reason.StartsWith("REMOVE"));
    }

    [Fact]
    public async Task ByteHash_ReferencedMember_SurvivesAndUnreferencedCopyRemoved()
    {
        var db = CreateInMemoryDbContext("dedupe_prot_" + Guid.NewGuid().ToString("N"));
        var loser = NewMedia(1, "Song", "A", "Album", 200, 3_200_000, "hash1");
        var winner = NewMedia(2, "Song", "A", "Album", 200, 8_000_000, "hash1");
        db.MediaFiles.AddRange(loser, winner);
        db.Favorites.Add(new Favorite { UserId = 1, MediaFileId = loser.Id });
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "byte-hash");

        // The favorited copy survives (protection), the unreferenced byte-identical copy is removed.
        Assert.Equal(1, report.TotalGroups);
        Assert.Equal(1, report.RemoveCount);
        var group = report.Groups[0];
        Assert.Equal(loser.Id, group.KeptId);
        Assert.Contains(group.Members, m => m.MediaFileId == winner.Id && m.Reason.StartsWith("REMOVE"));
    }

    [Fact]
    public async Task ExactMetadata_SameTitleArtistAlbum_DurationClusterWithin3s()
    {
        var db = CreateInMemoryDbContext("dedupe_exact_" + Guid.NewGuid().ToString("N"));
        db.MediaFiles.AddRange(
            NewMedia(1, "晴天", "周杰伦", "叶惠美", 200, 6_400_000, "h1"),
            NewMedia(2, "晴天", "周杰伦", "叶惠美", 202, 3_200_000, "h2"), // within 3s -> same cluster
            NewMedia(3, "晴天", "周杰伦", "叶惠美", 250, 6_400_000, "h3")  // 50s away -> separate cluster
        );
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "exact-metadata");

        Assert.Equal(1, report.TotalGroups);
        Assert.Equal(1, report.RemoveCount); // only 1 loser from the {1,2} cluster
        var group = report.Groups[0];
        Assert.Equal(2, group.GroupSize);
        Assert.DoesNotContain(group.Members, m => m.MediaFileId == 3);
    }

    [Fact]
    public async Task MbId_SameRecording_ConservativeAlbumConstraint()
    {
        var db = CreateInMemoryDbContext("dedupe_mbid_" + Guid.NewGuid().ToString("N"));
        var f1 = NewMedia(1, "Song", "A", "Album X", 200, 6_400_000, "h1");
        var f2 = NewMedia(2, "Song", "A", "Unknown Album", 200, 3_200_000, "h2");
        var f3 = NewMedia(3, "Song", "A", "Album Y", 200, 6_400_000, "h3"); // different named album
        db.MediaFiles.AddRange(f1, f2, f3);
        foreach (var f in new[] { f1, f2, f3 })
        {
            db.MediaIdentities.Add(new MediaIdentity
            {
                MediaFileId = f.Id,
                Provider = "MusicBrainzLocal",
                RecordingId = "same-recording",
                MatchMethod = "test",
                Status = "approved"
            });
        }
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "mbid");

        // Only {f1, f2} cluster (one named album + one unknown). f3 (Album Y) excluded.
        Assert.Equal(1, report.TotalGroups);
        Assert.Equal(2, report.Groups[0].GroupSize);
        Assert.Equal(1, report.RemoveCount);
    }

    [Fact]
    public async Task Fuzzy_NormalizedTitleArtist_BucketsBy5s()
    {
        var db = CreateInMemoryDbContext("dedupe_fuzzy_" + Guid.NewGuid().ToString("N"));
        db.MediaFiles.AddRange(
            NewMedia(1, "Sunny Day!", "THE artist", "Album1", 200, 6_400_000, "h1"),
            NewMedia(2, "sunny day", "The Artist", "Album2", 201, 3_200_000, "h2") // normalized identical, dur within 5s
        );
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "fuzzy");

        Assert.Equal(1, report.TotalGroups);
        Assert.Equal(1, report.RemoveCount);
    }

    [Fact]
    public async Task ByteHash_SoftDeletedMember_ExcludedFromClustering()
    {
        var db = CreateInMemoryDbContext("dedupe_softdel_" + Guid.NewGuid().ToString("N"));
        var visible = NewMedia(1, "Song", "A", "Album", 200, 3_200_000, "hash1");
        var softDeleted = NewMedia(2, "Song", "A", "Album", 200, 8_000_000, "hash1");
        softDeleted.IsDeleted = true;
        softDeleted.DeletedAt = DateTime.UtcNow;
        db.MediaFiles.AddRange(visible, softDeleted);
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "byte-hash");

        // The soft-deleted copy is invisible to the library and must not join the
        // cluster (otherwise it could win and remove the visible copy).
        Assert.Equal(0, report.TotalGroups);
        Assert.Equal(0, report.RemoveCount);
    }

    [Fact]
    public async Task Apply_RemovesOnlyLoserRowsAndDependants_AndWritesManifest()
    {
        var db = CreateInMemoryDbContext("dedupe_apply_" + Guid.NewGuid().ToString("N"));
        var loser = NewMedia(1, "Song", "A", "Album", 200, 3_200_000, "hash1");
        var winner = NewMedia(2, "Song", "A", "Album", 200, 8_000_000, "hash1");
        db.MediaFiles.AddRange(loser, winner);
        db.MediaIdentities.Add(new MediaIdentity
        {
            MediaFileId = loser.Id,
            Provider = "MusicBrainzLocal",
            RecordingId = "rec1",
            MatchMethod = "test",
            Status = "approved"
        });
        db.MediaIdentityScanStates.Add(new MediaIdentityScanState { MediaFileId = loser.Id, Outcome = "Matched" });
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "byte-hash");
        Assert.Equal(1, report.RemoveCount);

        var reportPath = Path.Combine(_tempDir, "dedupe_report.json");
        var sha = await MediaDuplicateCleaner.SaveReportWithSha256Async(report, reportPath);
        var manifestPath = Path.Combine(_tempDir, "rollback.json");

        var result = await MediaDuplicateCleaner.ApplyAsync(db, reportPath, sha, 1, manifestPath);

        Assert.Equal(1, result.RemovedCount);
        Assert.True(File.Exists(manifestPath));
        var updatedLoser = await db.MediaFiles.FindAsync(loser.Id);
        Assert.NotNull(updatedLoser);
        Assert.Equal("Deleted", updatedLoser!.FileStatus);
        Assert.True(updatedLoser.IsDeleted);
        Assert.NotNull(updatedLoser.DeletedAt);
        var updatedWinner = await db.MediaFiles.FindAsync(winner.Id);
        Assert.NotNull(updatedWinner);
        Assert.Equal("Online", updatedWinner!.FileStatus);
        Assert.False(updatedWinner.IsDeleted);
        // Dependants were rebound to winner rather than lost.
        Assert.Equal(0, await db.MediaIdentities.CountAsync(i => i.MediaFileId == loser.Id));
        Assert.Equal(1, await db.MediaIdentities.CountAsync(i => i.MediaFileId == winner.Id && i.RecordingId == "rec1"));
        Assert.Equal(0, await db.MediaIdentityScanStates.CountAsync(s => s.MediaFileId == loser.Id));
        Assert.Equal(1, await db.MediaIdentityScanStates.CountAsync(s => s.MediaFileId == winner.Id));
        var manifest = await File.ReadAllTextAsync(manifestPath);
        Assert.Contains("\"KeptId\": 2", manifest);
        Assert.Contains("/music/1.mp3", manifest);
    }

    [Fact]
    public async Task Apply_ByteHash_PhysicallyDeletesLoserFilesAfterCommit()
    {
        var db = CreateInMemoryDbContext("dedupe_phys_" + Guid.NewGuid().ToString("N"));
        var loser = NewMedia(1, "Song", "A", "Album", 200, 3_200_000, "hash1");
        var winner = NewMedia(2, "Song", "A", "Album", 200, 8_000_000, "hash1");
        db.MediaFiles.AddRange(loser, winner);
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "byte-hash");
        Assert.Equal(1, report.RemoveCount);
        var reportPath = Path.Combine(_tempDir, "dedupe_phys.json");
        var sha = await MediaDuplicateCleaner.SaveReportWithSha256Async(report, reportPath);

        var deletedPaths = new List<string>();
        Func<MediaFile, bool> deleter = m => { deletedPaths.Add(m.FilePath); return true; };
        Func<MediaFile, bool> exists = _ => true;

        var result = await MediaDuplicateCleaner.ApplyAsync(
            db, reportPath, sha, 1, Path.Combine(_tempDir, "rb_phys.json"), deleter, exists);

        Assert.Equal(1, result.RemovedCount);
        Assert.Equal(1, result.PhysicalFilesDeleted);
        Assert.Equal(0, result.PhysicalFilesFailed);
        // Only the loser's physical file was deleted; the winner survives.
        // Loser DB row is status-tracked as FileStatus = "Deleted" (never hard-deleted).
        Assert.Equal(new List<string> { loser.FilePath }, deletedPaths);
        var loserRow = await db.MediaFiles.FindAsync(loser.Id);
        Assert.NotNull(loserRow);
        Assert.Equal("Deleted", loserRow!.FileStatus);
        Assert.True(loserRow.IsDeleted);
        Assert.NotNull(await db.MediaFiles.FindAsync(winner.Id));
    }

    [Fact]
    public async Task Apply_ByteHash_WinnerFileMissing_SkipsPhysicalDeletion()
    {
        var db = CreateInMemoryDbContext("dedupe_phys2_" + Guid.NewGuid().ToString("N"));
        var loser = NewMedia(1, "Song", "A", "Album", 200, 3_200_000, "hash1");
        var winner = NewMedia(2, "Song", "A", "Album", 200, 8_000_000, "hash1");
        db.MediaFiles.AddRange(loser, winner);
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "byte-hash");
        var reportPath = Path.Combine(_tempDir, "dedupe_phys2.json");
        var sha = await MediaDuplicateCleaner.SaveReportWithSha256Async(report, reportPath);

        var deletedPaths = new List<string>();
        Func<MediaFile, bool> deleter = m => { deletedPaths.Add(m.FilePath); return true; };
        // Winner's physical file is gone: the loser is the last physical copy.
        Func<MediaFile, bool> exists = m => m.Id == loser.Id;

        var result = await MediaDuplicateCleaner.ApplyAsync(
            db, reportPath, sha, 1, Path.Combine(_tempDir, "rb_phys2.json"), deleter, exists);

        // DB rows still removed, but no physical file was touched.
        Assert.Equal(1, result.RemovedCount);
        Assert.Equal(0, result.PhysicalFilesDeleted);
        Assert.Empty(deletedPaths);
    }

    [Fact]
    public async Task Apply_ByteHash_PhysicalDeleteFailure_RecordedAsOrphan()
    {
        var db = CreateInMemoryDbContext("dedupe_phys3_" + Guid.NewGuid().ToString("N"));
        var loser = NewMedia(1, "Song", "A", "Album", 200, 3_200_000, "hash1");
        var winner = NewMedia(2, "Song", "A", "Album", 200, 8_000_000, "hash1");
        db.MediaFiles.AddRange(loser, winner);
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "byte-hash");
        var reportPath = Path.Combine(_tempDir, "dedupe_phys3.json");
        var sha = await MediaDuplicateCleaner.SaveReportWithSha256Async(report, reportPath);

        Func<MediaFile, bool> deleter = _ => false; // simulate SMB failure
        Func<MediaFile, bool> exists = _ => true;

        var result = await MediaDuplicateCleaner.ApplyAsync(
            db, reportPath, sha, 1, Path.Combine(_tempDir, "rb_phys3.json"), deleter, exists);

        Assert.Equal(1, result.RemovedCount);
        Assert.Equal(0, result.PhysicalFilesDeleted);
        Assert.Equal(1, result.PhysicalFilesFailed);
        Assert.Contains(loser.FilePath, result.PhysicalDeletionFailedPaths!);

        var manifest = await File.ReadAllTextAsync(Path.Combine(_tempDir, "rb_phys3.json"));
        Assert.Contains("\"FilesFailed\": 1", manifest);
    }

    [Fact]
    public async Task Apply_NonByteHashStage_NeverCallsPhysicalDeleter()
    {
        var db = CreateInMemoryDbContext("dedupe_phys4_" + Guid.NewGuid().ToString("N"));
        db.MediaFiles.AddRange(
            NewMedia(1, "晴天", "周杰伦", "叶惠美", 200, 6_400_000, "h1"),
            NewMedia(2, "晴天", "周杰伦", "叶惠美", 202, 3_200_000, "h2"));
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "exact-metadata");
        Assert.Equal(1, report.RemoveCount);
        var reportPath = Path.Combine(_tempDir, "dedupe_phys4.json");
        var sha = await MediaDuplicateCleaner.SaveReportWithSha256Async(report, reportPath);

        var called = false;
        Func<MediaFile, bool> deleter = _ => { called = true; return true; };

        var result = await MediaDuplicateCleaner.ApplyAsync(
            db, reportPath, sha, 1, Path.Combine(_tempDir, "rb_phys4.json"), deleter, _ => true);

        Assert.Equal(1, result.RemovedCount);
        Assert.Equal(0, result.PhysicalFilesDeleted);
        Assert.False(called); // non-byte-hash stages keep physical files untouched
    }

    [Fact]
    public async Task Apply_ShaMismatch_Aborts()
    {
        var db = CreateInMemoryDbContext("dedupe_sha_" + Guid.NewGuid().ToString("N"));
        db.MediaFiles.AddRange(
            NewMedia(1, "Song", "A", "Album", 200, 3_200_000, "hash1"),
            NewMedia(2, "Song", "A", "Album", 200, 8_000_000, "hash1"));
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "byte-hash");
        var reportPath = Path.Combine(_tempDir, "dedupe_report.json");
        await MediaDuplicateCleaner.SaveReportWithSha256Async(report, reportPath);

        var ex = await Assert.ThrowsAsync<InvalidOperationException>(() =>
            MediaDuplicateCleaner.ApplyAsync(db, reportPath, "bad_sha", 1, Path.Combine(_tempDir, "rb.json")));
        Assert.Contains("SHA-256 verification failed", ex.Message);
    }

    [Fact]
    public async Task Apply_GainedReferenceAfterDryRun_Aborts()
    {
        var db = CreateInMemoryDbContext("dedupe_ref_" + Guid.NewGuid().ToString("N"));
        db.MediaFiles.AddRange(
            NewMedia(1, "Song", "A", "Album", 200, 3_200_000, "hash1"),
            NewMedia(2, "Song", "A", "Album", 200, 8_000_000, "hash1"));
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "byte-hash");
        Assert.Equal(1, report.RemoveCount);
        var reportPath = Path.Combine(_tempDir, "dedupe_report.json");
        var sha = await MediaDuplicateCleaner.SaveReportWithSha256Async(report, reportPath);

        // Simulate a favorite added after the dry run on the removal candidate.
        db.Favorites.Add(new Favorite { UserId = 1, MediaFileId = 1 });
        await db.SaveChangesAsync();

        var ex = await Assert.ThrowsAsync<InvalidOperationException>(() =>
            MediaDuplicateCleaner.ApplyAsync(db, reportPath, sha, 1, Path.Combine(_tempDir, "rb.json")));
        Assert.Contains("gained references", ex.Message);

        // Nothing was removed.
        Assert.NotNull(await db.MediaFiles.FindAsync(1));
    }

    [Fact]
    public async Task Apply_FuzzyStage_IsRejected()
    {
        var db = CreateInMemoryDbContext("dedupe_fzapply_" + Guid.NewGuid().ToString("N"));
        db.MediaFiles.AddRange(
            NewMedia(1, "Sunny Day!", "THE artist", "Album1", 200, 6_400_000, "h1"),
            NewMedia(2, "sunny day", "The Artist", "Album2", 201, 3_200_000, "h2"));
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "fuzzy");
        var reportPath = Path.Combine(_tempDir, "dedupe_fuzzy.json");
        var sha = await MediaDuplicateCleaner.SaveReportWithSha256Async(report, reportPath);

        var ex = await Assert.ThrowsAsync<InvalidOperationException>(() =>
            MediaDuplicateCleaner.ApplyAsync(db, reportPath, sha, report.RemoveCount, Path.Combine(_tempDir, "rb.json")));
        Assert.Contains("report-only", ex.Message);
    }

    // ---- Stage 5: low-quality-fuzzy ----

    [Fact]
    public async Task LowQualityFuzzy_DropsOnlySubThresholdLosers_PreservesHighScore()
    {
        var db = CreateInMemoryDbContext("dedupe_lqf1_" + Guid.NewGuid().ToString("N"));
        // Winner: high quality, full metadata — should stay.
        var winner = NewMedia(1, "2002年的第一场雪", "刀郎", "2002年的第一场雪", 255, 8_000_000, "h_win");
        winner.Genre = "Blues";
        winner.Year = 2002;
        // Loser #1: same title, same duration, NO artist, NO album, NO genre, NO year
        // → all metadata bonuses dropped → score stays low (< 60).
        var spam = NewMedia(2, "2002年的第一场雪", "Unknown Artist", "Unknown Album", 255, 1_500_000, "h_spam");
        spam.Genre = "Unknown Genre";
        spam.Year = 0;
        // Loser #2: spam genre + missing everything — even lower score.
        var spam2 = NewMedia(3, "2002年的第一场雪", "Unknown Artist", "Unknown Album", 256, 1_500_000, "h_spam2");
        spam2.Genre = "[wusunk.com分享]";
        spam2.Year = 0;

        db.MediaFiles.AddRange(winner, spam, spam2);
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "low-quality-fuzzy");

        Assert.Equal(1, report.TotalGroups);
        Assert.Equal(2, report.RemoveCount);            // both low-score copies removed
        Assert.Equal(winner.Id, report.Groups[0].KeptId); // winner kept
        var removedIds = report.Groups[0].Members.Where(m => m.Reason.StartsWith("REMOVE")).Select(m => m.MediaFileId).ToList();
        Assert.Contains(spam.Id, removedIds);
        Assert.Contains(spam2.Id, removedIds);
        Assert.DoesNotContain(winner.Id, removedIds);
    }

    [Fact]
    public async Task LowQualityFuzzy_ReferencedSubThresholdCopy_IsProtected()
    {
        var db = CreateInMemoryDbContext("dedupe_lqf2_" + Guid.NewGuid().ToString("N"));
        var winner = NewMedia(1, "Song", "A", "Album", 200, 8_000_000, "h_win");
        winner.Genre = "Blues";
        winner.Year = 2020;
        var orphan = NewMedia(2, "Song", "Unknown Artist", "Unknown Album", 200, 1_500_000, "h_o");
        orphan.Genre = "Unknown Genre";
        orphan.Year = 0;
        db.MediaFiles.AddRange(winner, orphan);
        await db.SaveChangesAsync();

        // Mark the sub-threshold loser as referenced AFTER it's been added.
        db.Favorites.Add(new Favorite { UserId = 1, MediaFileId = orphan.Id });
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "low-quality-fuzzy");
        // Both are protected (winner: via score; orphan: via favorite). Cluster is
        // suppressed — group NOT emitted because every member is protected.
        Assert.Equal(0, report.TotalGroups);
        Assert.Equal(0, report.RemoveCount);
    }

    [Fact]
    public async Task LowQualityFuzzy_DoesNotClusterAcrossDifferentTitles()
    {
        var db = CreateInMemoryDbContext("dedupe_lqf3_" + Guid.NewGuid().ToString("N"));
        // Same duration, different titles → must not cluster together.
        var a = NewMedia(1, "Song A", "A", "Album", 200, 1_500_000, "h1");
        var b = NewMedia(2, "Song B", "B", "Album", 200, 1_500_000, "h2");
        a.Genre = "Unknown Genre"; a.Year = 0;
        b.Genre = "Unknown Genre"; b.Year = 0;
        db.MediaFiles.AddRange(a, b);
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "low-quality-fuzzy");
        Assert.Equal(0, report.TotalGroups); // different titles → 0 groups
    }

    [Fact]
    public async Task LowQualityFuzzy_DurationBucketIsRespected()
    {
        var db = CreateInMemoryDbContext("dedupe_lqf4_" + Guid.NewGuid().ToString("N"));
        var winner = NewMedia(1, "Song", "A", "Album", 200, 8_000_000, "h1");
        winner.Genre = "Pop"; winner.Year = 2020;
        // 200s vs 210s → diff 10s > 5s bucket → not in same cluster.
        var far = NewMedia(2, "Song", "Unknown Artist", "Unknown Album", 210, 1_500_000, "h2");
        far.Genre = "Unknown Genre"; far.Year = 0;
        db.MediaFiles.AddRange(winner, far);
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "low-quality-fuzzy");
        Assert.Equal(0, report.TotalGroups);
    }

    [Fact]
    public async Task LowQualityFuzzy_Apply_SoftDeletesAndEmitsRollbackManifest()
    {
        var db = CreateInMemoryDbContext("dedupe_lqf_apply_" + Guid.NewGuid().ToString("N"));
        var winner = NewMedia(1, "2002年的第一场雪", "刀郎", "2002年的第一场雪", 255, 8_000_000, "h_win");
        winner.Genre = "Blues"; winner.Year = 2002;
        var spam = NewMedia(2, "2002年的第一场雪", "Unknown Artist", "Unknown Album", 255, 1_500_000, "h_spam");
        spam.Genre = "Unknown Genre"; spam.Year = 0;
        db.MediaFiles.AddRange(winner, spam);
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "low-quality-fuzzy");
        Assert.Equal(1, report.RemoveCount);
        var reportPath = Path.Combine(_tempDir, "dedupe_lqf_apply.json");
        var sha = await MediaDuplicateCleaner.SaveReportWithSha256Async(report, reportPath);
        var rbPath = Path.Combine(_tempDir, "dedupe_lqf_apply_rb.json");

        // Pass a deleter that MUST NOT be called for this stage.
        var called = false;
        Func<MediaFile, bool> physicalDeleter = _ => { called = true; return true; };

        var result = await MediaDuplicateCleaner.ApplyAsync(
            db, reportPath, sha, 1, rbPath, physicalDeleter, _ => true);

        Assert.Equal(1, result.RemovedCount);
        Assert.Equal(0, result.PhysicalFilesDeleted); // soft-delete only
        Assert.False(called);
        var spamRow = await db.MediaFiles.FindAsync(spam.Id);
        Assert.NotNull(spamRow);
        Assert.Equal("Deleted", spamRow!.FileStatus);
        Assert.True(spamRow.IsDeleted);
        Assert.NotNull(await db.MediaFiles.FindAsync(winner.Id));
        // Rollback manifest must point at the winner so a rollback can re-insert.
        var manifestJson = await File.ReadAllTextAsync(rbPath);
        Assert.Contains($"\"KeptId\": {winner.Id}", manifestJson);
    }

    [Fact]
    public async Task Apply_UnderRestrictFkAndMediaItemModel_RebindsAssetsAndPreservesBusinessData()
    {
        var db = CreateInMemoryDbContext("dedupe_restrict_" + Guid.NewGuid().ToString("N"));

        var mediaItem = new MediaItem
        {
            Id = 500,
            MediaType = "Audio",
            ContentKind = "Music",
            CanonicalTitle = "Restricted Song",
            NormalizedTitle = "restricted song"
        };
        db.MediaItems.Add(mediaItem);

        var loser = NewMedia(10, "Restricted Song", "Artist", "Album", 200, 3_200_000, "hash_restrict");
        loser.ContentHash = "sha256-same-bytes";
        loser.MediaItemId = mediaItem.Id;

        var winner = NewMedia(11, "Restricted Song", "Artist", "Album", 200, 8_000_000, "hash_restrict");
        winner.ContentHash = "sha256-same-bytes";
        winner.MediaItemId = mediaItem.Id;

        db.MediaFiles.AddRange(loser, winner);
        await db.SaveChangesAsync();

        // Attach external reference + signal, tag, lyric, and identity to the loser.
        var extRef = new MediaExternalReference
        {
            MediaFileId = loser.Id,
            MediaItemId = mediaItem.Id,
            Provider = "MusicBrainz",
            SubjectType = "Recording",
            ExternalId = "mb-rec-500"
        };
        db.MediaExternalReferences.Add(extRef);
        await db.SaveChangesAsync();

        db.MediaExternalSignals.Add(new MediaExternalSignal
        {
            MediaExternalReferenceId = extRef.Id,
            SignalKey = "CommunityScore",
            RawValue = 4.8,
            NormalizedScore = 0.96
        });
        db.MediaTags.Add(new MediaTag
        {
            MediaFileId = loser.Id,
            Namespace = "genre",
            Key = "rock",
            Value = "Rock"
        });
        db.Lyrics.Add(new Lyric
        {
            MediaFileId = loser.Id,
            Content = "[00:01.00]Hello world"
        });
        db.MediaIdentities.Add(new MediaIdentity
        {
            MediaFileId = loser.Id,
            Provider = "MusicBrainzLocal",
            RecordingId = "mb-rec-500",
            MatchMethod = "exact",
            Status = "approved"
        });
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "byte-hash");
        Assert.Equal(1, report.RemoveCount);
        Assert.Equal(winner.Id, report.Groups[0].KeptId);

        var reportPath = Path.Combine(_tempDir, "dedupe_restrict.json");
        var sha = await MediaDuplicateCleaner.SaveReportWithSha256Async(report, reportPath);
        var manifestPath = Path.Combine(_tempDir, "dedupe_restrict_rb.json");

        var result = await MediaDuplicateCleaner.ApplyAsync(
            db, reportPath, sha, 1, manifestPath, _ => true, _ => true);

        Assert.Equal(1, result.RemovedCount);
        Assert.Equal(1, result.PhysicalFilesDeleted);

        // Loser is status-tracked Deleted, NOT hard-deleted (no RESTRICT FK violation).
        var loserAfter = await db.MediaFiles.FindAsync(loser.Id);
        Assert.NotNull(loserAfter);
        Assert.Equal("Deleted", loserAfter!.FileStatus);
        Assert.True(loserAfter.IsDeleted);
        Assert.Equal(mediaItem.Id, loserAfter.MediaItemId);

        // MediaItem and all external/user assets survive and are rebound to winner + kept MediaItemId.
        Assert.NotNull(await db.MediaItems.FindAsync(mediaItem.Id));

        var refAfter = await db.MediaExternalReferences.Include(r => r.Signals).SingleAsync();
        Assert.Equal(winner.Id, refAfter.MediaFileId);
        Assert.Equal(mediaItem.Id, refAfter.MediaItemId);
        Assert.Single(refAfter.Signals);

        var tagAfter = await db.MediaTags.SingleAsync();
        Assert.Equal(winner.Id, tagAfter.MediaFileId);
        Assert.Equal(mediaItem.Id, tagAfter.MediaItemId);

        var lyricAfter = await db.Lyrics.SingleAsync();
        Assert.Equal(winner.Id, lyricAfter.MediaFileId);
        Assert.Equal(mediaItem.Id, lyricAfter.MediaItemId);

        var identityAfter = await db.MediaIdentities.SingleAsync();
        Assert.Equal(winner.Id, identityAfter.MediaFileId);
        Assert.Equal(mediaItem.Id, identityAfter.MediaItemId);

        // Subsequent dry-run excludes the status-Deleted loser.
        var rerun = await MediaDuplicateCleaner.RunDryRunAsync(db, "byte-hash");
        Assert.Equal(0, rerun.TotalGroups);
        Assert.Equal(0, rerun.RemoveCount);
    }

    [Fact]
    public async Task LowQualityFuzzy_Apply_BadSha_Aborts()
    {
        var db = CreateInMemoryDbContext("dedupe_lqf_sha_" + Guid.NewGuid().ToString("N"));
        var winner = NewMedia(1, "Song", "A", "Album", 200, 8_000_000, "h1");
        winner.Genre = "Pop"; winner.Year = 2020;
        var spam = NewMedia(2, "Song", "Unknown Artist", "Unknown Album", 200, 1_500_000, "h2");
        spam.Genre = "Unknown Genre"; spam.Year = 0;
        db.MediaFiles.AddRange(winner, spam);
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "low-quality-fuzzy");
        var reportPath = Path.Combine(_tempDir, "dedupe_lqf_sha.json");
        await MediaDuplicateCleaner.SaveReportWithSha256Async(report, reportPath);

        var ex = await Assert.ThrowsAsync<InvalidOperationException>(() =>
            MediaDuplicateCleaner.ApplyAsync(db, reportPath, "deadbeef", 1, Path.Combine(_tempDir, "rb.json")));
        Assert.Contains("SHA-256 verification failed", ex.Message);
        Assert.NotNull(await db.MediaFiles.FindAsync(spam.Id)); // nothing removed
    }

    [Fact]
    public async Task Apply_UnderRestrictFk_PropagatesMediaItemIdToWinnerUserAssetsAndHandlesKeyCollisions()
    {
        var db = CreateInMemoryDbContext("dedupe_restrict_collide_" + Guid.NewGuid().ToString("N"));

        var mediaItem = new MediaItem
        {
            Id = 600,
            MediaType = "Audio",
            ContentKind = "Music",
            CanonicalTitle = "Colliding Assets Song",
            NormalizedTitle = "colliding assets song"
        };
        db.MediaItems.Add(mediaItem);
        db.Playlists.Add(new Playlist { Id = 1, Name = "P1", UserId = 1 });

        var loser = NewMedia(20, "Colliding Assets Song", "Artist", "Album", 200, 3_200_000, "hash_collide");
        loser.MediaItemId = mediaItem.Id;
        var winner = NewMedia(21, "Colliding Assets Song", "Artist", "Album", 200, 8_000_000, "hash_collide");
        winner.MediaItemId = null; // must inherit loser's MediaItemId

        db.MediaFiles.AddRange(loser, winner);
        await db.SaveChangesAsync();

        // Winner has user assets lacking MediaItemId + colliding tag/identity/reference/scanState
        db.Favorites.Add(new Favorite { UserId = 1, MediaFileId = winner.Id, MediaItemId = null });
        db.PlaylistSongs.Add(new PlaylistSong { PlaylistId = 1, MediaFileId = winner.Id, MediaItemId = null });
        db.PlayHistories.Add(new PlayHistory { UserId = 1, MediaFileId = winner.Id, MediaItemId = null, PlayedAt = DateTime.UtcNow });
        db.MediaTags.AddRange(
            new MediaTag { MediaFileId = winner.Id, Namespace = "genre", Key = "pop", Value = "Pop" },
            new MediaTag { MediaFileId = loser.Id, Namespace = "genre", Key = "pop", Value = "Pop" });
        db.MediaIdentities.AddRange(
            new MediaIdentity { MediaFileId = winner.Id, Provider = "MusicBrainzLocal", RecordingId = "r1", Status = "approved" },
            new MediaIdentity { MediaFileId = loser.Id, Provider = "MusicBrainzLocal", RecordingId = "r1", Status = "approved" });
        db.MediaIdentityScanStates.AddRange(
            new MediaIdentityScanState { MediaFileId = winner.Id, Outcome = "Matched" },
            new MediaIdentityScanState { MediaFileId = loser.Id, Outcome = "Matched" });
        await db.SaveChangesAsync();

        var report = await MediaDuplicateCleaner.RunDryRunAsync(db, "byte-hash");
        Assert.Equal(1, report.RemoveCount);
        Assert.Equal(winner.Id, report.Groups[0].KeptId);

        var reportPath = Path.Combine(_tempDir, "dedupe_collide.json");
        var sha = await MediaDuplicateCleaner.SaveReportWithSha256Async(report, reportPath);

        var result = await MediaDuplicateCleaner.ApplyAsync(
            db, reportPath, sha, 1, Path.Combine(_tempDir, "rb_collide.json"));

        Assert.Equal(1, result.RemovedCount);

        var winnerAfter = await db.MediaFiles.FindAsync(winner.Id);
        Assert.Equal(mediaItem.Id, winnerAfter!.MediaItemId);

        Assert.Equal(mediaItem.Id, (await db.Favorites.SingleAsync()).MediaItemId);
        Assert.Equal(mediaItem.Id, (await db.PlaylistSongs.SingleAsync()).MediaItemId);
        Assert.Equal(mediaItem.Id, (await db.PlayHistories.SingleAsync()).MediaItemId);
    }
}

internal static class DedupeReportTestExtensions
{
    public static int KeptTotalMembers(this DedupeReport report) => report.Groups.Sum(g => g.Members.Count);
}
