using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace WebMusic.Backend.Migrations
{
    /// <inheritdoc />
    public partial class AddMediaFilesNormParentPathIndex : Migration
    {
        /// <inheritdoc />
        protected override void Up(MigrationBuilder migrationBuilder)
        {
            if (ActiveProvider.Contains("Npgsql", StringComparison.OrdinalIgnoreCase))
            {
                // Non-blocking expression + covering partial index for PostgreSQL:
                // 1. Matches exact & recursive prefix predicates on lower(replace("ParentPath", '\', '/'))
                //    via text_pattern_ops;
                // 2. Covers ("ParentPath", "FilePath") via INCLUDE so cold DirectoryTreeIndexCache builds
                //    can run as Index-Only Scans without reading the full ~250MB MediaFiles heap;
                // 3. Uses suppressTransaction: true so CREATE INDEX CONCURRENTLY never locks writes.
                migrationBuilder.Sql(
                    @"CREATE INDEX CONCURRENTLY IF NOT EXISTS ""IX_MediaFiles_Source_NormParentPath_Active""
                      ON ""MediaFiles"" (""ScanSourceId"", (lower(replace(""ParentPath"", '\', '/'))) text_pattern_ops)
                      INCLUDE (""ParentPath"", ""FilePath"")
                      WHERE NOT ""IsDeleted"";",
                    suppressTransaction: true);
            }
            else
            {
                migrationBuilder.CreateIndex(
                    name: "IX_MediaFiles_ScanSourceId_IsDeleted_ParentPath",
                    table: "MediaFiles",
                    columns: new[] { "ScanSourceId", "IsDeleted", "ParentPath" });
            }
        }

        /// <inheritdoc />
        protected override void Down(MigrationBuilder migrationBuilder)
        {
            if (ActiveProvider.Contains("Npgsql", StringComparison.OrdinalIgnoreCase))
            {
                migrationBuilder.Sql(
                    @"DROP INDEX CONCURRENTLY IF EXISTS ""IX_MediaFiles_Source_NormParentPath_Active"";",
                    suppressTransaction: true);
            }
            else
            {
                migrationBuilder.DropIndex(
                    name: "IX_MediaFiles_ScanSourceId_IsDeleted_ParentPath",
                    table: "MediaFiles");
            }
        }
    }
}
