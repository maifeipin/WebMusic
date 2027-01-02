using Microsoft.EntityFrameworkCore;

namespace WebMusic.Backend.Data;

/// <summary>
/// Idempotent incremental schema helpers for existing SQLite databases where
/// EF Core's EnsureCreated() does not add newly introduced tables.
/// PostgreSQL environments continue to use EF Core Migrations via Database.Migrate().
/// </summary>
public static class SqliteSchemaUpgrader
{
    public static void EnsureIncrementalTables(AppDbContext db)
    {
        if (!db.Database.IsSqlite()) return;

        db.Database.ExecuteSqlRaw("""
            CREATE TABLE IF NOT EXISTS "FileShareLinks" (
                "Id" INTEGER NOT NULL CONSTRAINT "PK_FileShareLinks" PRIMARY KEY AUTOINCREMENT,
                "ShortCode" TEXT NOT NULL,
                "ScanSourceId" INTEGER NOT NULL,
                "RelativePath" TEXT NOT NULL,
                "CreatedByUserId" INTEGER NULL,
                "CreatedAt" TEXT NOT NULL,
                "ExpiresAt" TEXT NOT NULL,
                "IsRevoked" INTEGER NOT NULL DEFAULT 0,
                "RevokedAt" TEXT NULL,
                "AccessCount" INTEGER NOT NULL DEFAULT 0,
                "LastAccessedAt" TEXT NULL,
                CONSTRAINT "FK_FileShareLinks_ScanSources_ScanSourceId"
                    FOREIGN KEY ("ScanSourceId") REFERENCES "ScanSources" ("Id") ON DELETE CASCADE
            );
            CREATE UNIQUE INDEX IF NOT EXISTS "IX_FileShareLinks_ShortCode"
                ON "FileShareLinks" ("ShortCode");
            CREATE INDEX IF NOT EXISTS "IX_FileShareLinks_ScanSourceId_ExpiresAt"
                ON "FileShareLinks" ("ScanSourceId", "ExpiresAt");
            CREATE INDEX IF NOT EXISTS "IX_FileShareLinks_CreatedByUserId_CreatedAt"
                ON "FileShareLinks" ("CreatedByUserId", "CreatedAt");
            """);
    }
}
