using System;
using Microsoft.EntityFrameworkCore.Migrations;
using Npgsql.EntityFrameworkCore.PostgreSQL.Metadata;

#nullable disable

namespace WebMusic.Backend.Migrations
{
    /// <inheritdoc />
    public partial class DecoupledMediaArchitecturePhase2 : Migration
    {
        /// <inheritdoc />
        protected override void Up(MigrationBuilder migrationBuilder)
        {
            // Production databases restored from legacy schema may have PostgreSQL-default FK names
            // (e.g. "Lyrics_MediaFileId_fkey") or lack explicit FKs on MediaIdentities/MediaTags.
            // Drop both EF-convention and PostgreSQL-default constraint names idempotently.
            migrationBuilder.Sql(@"
                ALTER TABLE ""Favorites"" DROP CONSTRAINT IF EXISTS ""FK_Favorites_MediaFiles_MediaFileId"";
                ALTER TABLE ""Favorites"" DROP CONSTRAINT IF EXISTS ""Favorites_MediaFileId_fkey"";
                ALTER TABLE ""Lyrics"" DROP CONSTRAINT IF EXISTS ""FK_Lyrics_MediaFiles_MediaFileId"";
                ALTER TABLE ""Lyrics"" DROP CONSTRAINT IF EXISTS ""Lyrics_MediaFileId_fkey"";
                ALTER TABLE ""MediaExternalReferences"" DROP CONSTRAINT IF EXISTS ""FK_MediaExternalReferences_MediaFiles_MediaFileId"";
                ALTER TABLE ""MediaExternalReferences"" DROP CONSTRAINT IF EXISTS ""MediaExternalReferences_MediaFileId_fkey"";
                ALTER TABLE ""MediaIdentities"" DROP CONSTRAINT IF EXISTS ""FK_MediaIdentities_MediaFiles_MediaFileId"";
                ALTER TABLE ""MediaIdentities"" DROP CONSTRAINT IF EXISTS ""MediaIdentities_MediaFileId_fkey"";
                ALTER TABLE ""MediaTags"" DROP CONSTRAINT IF EXISTS ""FK_MediaTags_MediaFiles_MediaFileId"";
                ALTER TABLE ""MediaTags"" DROP CONSTRAINT IF EXISTS ""MediaTags_MediaFileId_fkey"";
                ALTER TABLE ""PlayHistories"" DROP CONSTRAINT IF EXISTS ""FK_PlayHistories_MediaFiles_MediaFileId"";
                ALTER TABLE ""PlayHistories"" DROP CONSTRAINT IF EXISTS ""PlayHistories_MediaFileId_fkey"";
                ALTER TABLE ""PlaylistSongs"" DROP CONSTRAINT IF EXISTS ""FK_PlaylistSongs_MediaFiles_MediaFileId"";
                ALTER TABLE ""PlaylistSongs"" DROP CONSTRAINT IF EXISTS ""PlaylistSongs_MediaFileId_fkey"";
            ");

            migrationBuilder.DropIndex(
                name: "IX_PlaylistSongs_PlaylistId",
                table: "PlaylistSongs");

            migrationBuilder.DropIndex(
                name: "IX_PlayHistories_UserId",
                table: "PlayHistories");

            migrationBuilder.DropIndex(
                name: "IX_Favorites_UserId",
                table: "Favorites");

            migrationBuilder.AddColumn<int>(
                name: "MediaItemId",
                table: "PlaylistSongs",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "MediaItemId",
                table: "PlayHistories",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "MediaItemId",
                table: "MediaTags",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "MediaItemId",
                table: "MediaIdentities",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<string>(
                name: "AudioCodec",
                table: "MediaFiles",
                type: "character varying(32)",
                maxLength: 32,
                nullable: true);

            migrationBuilder.AddColumn<string>(
                name: "AudioFingerprint",
                table: "MediaFiles",
                type: "text",
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "BitDepth",
                table: "MediaFiles",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "BitrateKbps",
                table: "MediaFiles",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "Channels",
                table: "MediaFiles",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<string>(
                name: "Container",
                table: "MediaFiles",
                type: "character varying(32)",
                maxLength: 32,
                nullable: true);

            migrationBuilder.AddColumn<string>(
                name: "ContentHash",
                table: "MediaFiles",
                type: "character varying(128)",
                maxLength: 128,
                nullable: true);

            migrationBuilder.Sql(@"ALTER TABLE ""MediaFiles"" ADD COLUMN IF NOT EXISTS ""DeletedAt"" timestamp with time zone;");

            migrationBuilder.AddColumn<string>(
                name: "FileStatus",
                table: "MediaFiles",
                type: "character varying(16)",
                maxLength: 16,
                nullable: false,
                defaultValue: "");

            migrationBuilder.AddColumn<double>(
                name: "Fps",
                table: "MediaFiles",
                type: "double precision",
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "Height",
                table: "MediaFiles",
                type: "integer",
                nullable: true);

            migrationBuilder.Sql(@"ALTER TABLE ""MediaFiles"" ADD COLUMN IF NOT EXISTS ""IsDeleted"" boolean NOT NULL DEFAULT FALSE;");

            migrationBuilder.AddColumn<DateTime>(
                name: "LastSeenAt",
                table: "MediaFiles",
                type: "timestamp with time zone",
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "MediaItemId",
                table: "MediaFiles",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<string>(
                name: "MediaType",
                table: "MediaFiles",
                type: "character varying(16)",
                maxLength: 16,
                nullable: false,
                defaultValue: "");

            migrationBuilder.AddColumn<string>(
                name: "RelativePath",
                table: "MediaFiles",
                type: "character varying(1024)",
                maxLength: 1024,
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "SampleRateHz",
                table: "MediaFiles",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "StorageEndpointId",
                table: "MediaFiles",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<string>(
                name: "VideoCodec",
                table: "MediaFiles",
                type: "character varying(32)",
                maxLength: 32,
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "Width",
                table: "MediaFiles",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "MediaItemId",
                table: "MediaExternalReferences",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "MediaItemId",
                table: "Lyrics",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "MediaItemId",
                table: "Favorites",
                type: "integer",
                nullable: true);

            migrationBuilder.CreateTable(
                name: "AutoTagRules",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    UserId = table.Column<int>(type: "integer", nullable: true),
                    Name = table.Column<string>(type: "character varying(256)", maxLength: 256, nullable: false),
                    Pattern = table.Column<string>(type: "character varying(1024)", maxLength: 1024, nullable: false),
                    TargetType = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    TargetId = table.Column<int>(type: "integer", nullable: false),
                    IsRegex = table.Column<bool>(type: "boolean", nullable: false),
                    Priority = table.Column<int>(type: "integer", nullable: false),
                    IsEnabled = table.Column<bool>(type: "boolean", nullable: false),
                    CreatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    UpdatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_AutoTagRules", x => x.Id);
                    table.ForeignKey(
                        name: "FK_AutoTagRules_Users_UserId",
                        column: x => x.UserId,
                        principalTable: "Users",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.SetNull);
                });

            migrationBuilder.CreateTable(
                name: "Collections",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    CollectionType = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    Title = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: false),
                    NormalizedTitle = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: false),
                    ReleaseYear = table.Column<int>(type: "integer", nullable: true),
                    CoverAssetId = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: true),
                    CreatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    UpdatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_Collections", x => x.Id);
                });

            migrationBuilder.CreateTable(
                name: "People",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    Name = table.Column<string>(type: "character varying(256)", maxLength: 256, nullable: false),
                    NormalizedName = table.Column<string>(type: "character varying(256)", maxLength: 256, nullable: false),
                    AliasesJson = table.Column<string>(type: "text", nullable: false),
                    Region = table.Column<string>(type: "character varying(64)", maxLength: 64, nullable: true),
                    ExternalPersonId = table.Column<string>(type: "character varying(128)", maxLength: 128, nullable: true),
                    CreatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    UpdatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_People", x => x.Id);
                });

            migrationBuilder.CreateTable(
                name: "StorageEndpoints",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    UserId = table.Column<int>(type: "integer", nullable: true),
                    Name = table.Column<string>(type: "character varying(128)", maxLength: 128, nullable: false),
                    Protocol = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    Host = table.Column<string>(type: "character varying(256)", maxLength: 256, nullable: false),
                    ShareName = table.Column<string>(type: "character varying(256)", maxLength: 256, nullable: false),
                    BasePath = table.Column<string>(type: "character varying(1024)", maxLength: 1024, nullable: false),
                    AuthData = table.Column<string>(type: "text", nullable: false),
                    Priority = table.Column<int>(type: "integer", nullable: false),
                    IsReadOnly = table.Column<bool>(type: "boolean", nullable: false),
                    IsOnline = table.Column<bool>(type: "boolean", nullable: false),
                    LegacyScanSourceId = table.Column<int>(type: "integer", nullable: true),
                    CreatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    UpdatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_StorageEndpoints", x => x.Id);
                    table.ForeignKey(
                        name: "FK_StorageEndpoints_Users_UserId",
                        column: x => x.UserId,
                        principalTable: "Users",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.SetNull);
                });

            migrationBuilder.CreateTable(
                name: "TaxonomyNodes",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    Dimension = table.Column<string>(type: "character varying(64)", maxLength: 64, nullable: false),
                    Name = table.Column<string>(type: "character varying(256)", maxLength: 256, nullable: false),
                    NormalizedName = table.Column<string>(type: "character varying(256)", maxLength: 256, nullable: false),
                    AliasesJson = table.Column<string>(type: "text", nullable: false),
                    ParentId = table.Column<int>(type: "integer", nullable: true),
                    Path = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: false),
                    IsSystem = table.Column<bool>(type: "boolean", nullable: false),
                    UserId = table.Column<int>(type: "integer", nullable: true),
                    CreatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    UpdatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_TaxonomyNodes", x => x.Id);
                    table.ForeignKey(
                        name: "FK_TaxonomyNodes_TaxonomyNodes_ParentId",
                        column: x => x.ParentId,
                        principalTable: "TaxonomyNodes",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Restrict);
                    table.ForeignKey(
                        name: "FK_TaxonomyNodes_Users_UserId",
                        column: x => x.UserId,
                        principalTable: "Users",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.SetNull);
                });

            migrationBuilder.CreateTable(
                name: "VirtualCollections",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    UserId = table.Column<int>(type: "integer", nullable: false),
                    Name = table.Column<string>(type: "character varying(256)", maxLength: 256, nullable: false),
                    Description = table.Column<string>(type: "character varying(1024)", maxLength: 1024, nullable: true),
                    FilterRuleJson = table.Column<string>(type: "text", nullable: false),
                    PinnedItemIdsJson = table.Column<string>(type: "text", nullable: false),
                    ExcludedItemIdsJson = table.Column<string>(type: "text", nullable: false),
                    CreatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    UpdatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_VirtualCollections", x => x.Id);
                    table.ForeignKey(
                        name: "FK_VirtualCollections_Users_UserId",
                        column: x => x.UserId,
                        principalTable: "Users",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Cascade);
                });

            migrationBuilder.CreateTable(
                name: "MediaItems",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    MediaType = table.Column<string>(type: "character varying(16)", maxLength: 16, nullable: false),
                    ContentKind = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    CanonicalTitle = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: false),
                    NormalizedTitle = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: false),
                    SortTitle = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: false),
                    DurationMs = table.Column<long>(type: "bigint", nullable: true),
                    ReleaseYear = table.Column<int>(type: "integer", nullable: true),
                    ReleaseDate = table.Column<DateTime>(type: "timestamp with time zone", nullable: true),
                    PrimaryRegion = table.Column<string>(type: "character varying(64)", maxLength: 64, nullable: true),
                    PrimaryLanguage = table.Column<string>(type: "character varying(64)", maxLength: 64, nullable: true),
                    CollectionId = table.Column<int>(type: "integer", nullable: true),
                    DiscNumber = table.Column<int>(type: "integer", nullable: true),
                    TrackOrEpisodeNumber = table.Column<int>(type: "integer", nullable: true),
                    CreatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    UpdatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_MediaItems", x => x.Id);
                    table.ForeignKey(
                        name: "FK_MediaItems_Collections_CollectionId",
                        column: x => x.CollectionId,
                        principalTable: "Collections",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.SetNull);
                });

            migrationBuilder.CreateTable(
                name: "MediaItemPeople",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    MediaItemId = table.Column<int>(type: "integer", nullable: false),
                    PersonId = table.Column<int>(type: "integer", nullable: false),
                    Role = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    OrderIndex = table.Column<int>(type: "integer", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_MediaItemPeople", x => x.Id);
                    table.ForeignKey(
                        name: "FK_MediaItemPeople_MediaItems_MediaItemId",
                        column: x => x.MediaItemId,
                        principalTable: "MediaItems",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Cascade);
                    table.ForeignKey(
                        name: "FK_MediaItemPeople_People_PersonId",
                        column: x => x.PersonId,
                        principalTable: "People",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Cascade);
                });

            migrationBuilder.CreateTable(
                name: "MediaItemRelations",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    SourceItemId = table.Column<int>(type: "integer", nullable: false),
                    TargetItemId = table.Column<int>(type: "integer", nullable: false),
                    RelationType = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    CreatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_MediaItemRelations", x => x.Id);
                    table.ForeignKey(
                        name: "FK_MediaItemRelations_MediaItems_SourceItemId",
                        column: x => x.SourceItemId,
                        principalTable: "MediaItems",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Restrict);
                    table.ForeignKey(
                        name: "FK_MediaItemRelations_MediaItems_TargetItemId",
                        column: x => x.TargetItemId,
                        principalTable: "MediaItems",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Restrict);
                });

            migrationBuilder.CreateTable(
                name: "MediaItemTaxonomies",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    MediaItemId = table.Column<int>(type: "integer", nullable: false),
                    TaxonomyNodeId = table.Column<int>(type: "integer", nullable: false),
                    Source = table.Column<string>(type: "character varying(64)", maxLength: 64, nullable: false),
                    Confidence = table.Column<double>(type: "double precision", nullable: false),
                    CreatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_MediaItemTaxonomies", x => x.Id);
                    table.ForeignKey(
                        name: "FK_MediaItemTaxonomies_MediaItems_MediaItemId",
                        column: x => x.MediaItemId,
                        principalTable: "MediaItems",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Cascade);
                    table.ForeignKey(
                        name: "FK_MediaItemTaxonomies_TaxonomyNodes_TaxonomyNodeId",
                        column: x => x.TaxonomyNodeId,
                        principalTable: "TaxonomyNodes",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Cascade);
                });

            migrationBuilder.CreateIndex(
                name: "IX_PlaylistSongs_MediaItemId",
                table: "PlaylistSongs",
                column: "MediaItemId");

            migrationBuilder.CreateIndex(
                name: "IX_PlaylistSongs_PlaylistId_MediaItemId",
                table: "PlaylistSongs",
                columns: new[] { "PlaylistId", "MediaItemId" });

            migrationBuilder.CreateIndex(
                name: "IX_PlayHistories_MediaItemId",
                table: "PlayHistories",
                column: "MediaItemId");

            migrationBuilder.CreateIndex(
                name: "IX_PlayHistories_UserId_MediaItemId_PlayedAt",
                table: "PlayHistories",
                columns: new[] { "UserId", "MediaItemId", "PlayedAt" });

            migrationBuilder.CreateIndex(
                name: "IX_MediaTags_MediaItemId",
                table: "MediaTags",
                column: "MediaItemId");

            migrationBuilder.CreateIndex(
                name: "IX_MediaTags_Namespace_Key_NumericValue_MediaItemId",
                table: "MediaTags",
                columns: new[] { "Namespace", "Key", "NumericValue", "MediaItemId" });

            migrationBuilder.CreateIndex(
                name: "IX_MediaTags_Namespace_Key_Value_MediaItemId",
                table: "MediaTags",
                columns: new[] { "Namespace", "Key", "Value", "MediaItemId" });

            migrationBuilder.CreateIndex(
                name: "IX_MediaIdentities_MediaItemId_Provider",
                table: "MediaIdentities",
                columns: new[] { "MediaItemId", "Provider" });

            migrationBuilder.CreateIndex(
                name: "IX_MediaFiles_ContentHash_SizeBytes",
                table: "MediaFiles",
                columns: new[] { "ContentHash", "SizeBytes" });

            migrationBuilder.CreateIndex(
                name: "IX_MediaFiles_FileStatus",
                table: "MediaFiles",
                column: "FileStatus");

            migrationBuilder.CreateIndex(
                name: "IX_MediaFiles_MediaItemId",
                table: "MediaFiles",
                column: "MediaItemId");

            migrationBuilder.CreateIndex(
                name: "IX_MediaFiles_StorageEndpointId",
                table: "MediaFiles",
                column: "StorageEndpointId");

            migrationBuilder.CreateIndex(
                name: "IX_MediaFiles_StorageEndpointId_RelativePath",
                table: "MediaFiles",
                columns: new[] { "StorageEndpointId", "RelativePath" },
                unique: true,
                filter: "\"StorageEndpointId\" IS NOT NULL AND \"RelativePath\" IS NOT NULL");

            migrationBuilder.CreateIndex(
                name: "IX_MediaExternalReferences_MediaItemId_Provider_SubjectType",
                table: "MediaExternalReferences",
                columns: new[] { "MediaItemId", "Provider", "SubjectType" });

            migrationBuilder.CreateIndex(
                name: "IX_Lyrics_MediaItemId",
                table: "Lyrics",
                column: "MediaItemId");

            migrationBuilder.CreateIndex(
                name: "IX_Favorites_MediaItemId",
                table: "Favorites",
                column: "MediaItemId");

            migrationBuilder.CreateIndex(
                name: "IX_Favorites_UserId_MediaItemId",
                table: "Favorites",
                columns: new[] { "UserId", "MediaItemId" });

            migrationBuilder.CreateIndex(
                name: "IX_AutoTagRules_UserId_Priority",
                table: "AutoTagRules",
                columns: new[] { "UserId", "Priority" });

            migrationBuilder.CreateIndex(
                name: "IX_Collections_CollectionType_NormalizedTitle",
                table: "Collections",
                columns: new[] { "CollectionType", "NormalizedTitle" });

            migrationBuilder.CreateIndex(
                name: "IX_MediaItemPeople_MediaItemId_PersonId_Role",
                table: "MediaItemPeople",
                columns: new[] { "MediaItemId", "PersonId", "Role" },
                unique: true);

            migrationBuilder.CreateIndex(
                name: "IX_MediaItemPeople_PersonId",
                table: "MediaItemPeople",
                column: "PersonId");

            migrationBuilder.CreateIndex(
                name: "IX_MediaItemRelations_SourceItemId_TargetItemId_RelationType",
                table: "MediaItemRelations",
                columns: new[] { "SourceItemId", "TargetItemId", "RelationType" },
                unique: true);

            migrationBuilder.CreateIndex(
                name: "IX_MediaItemRelations_TargetItemId",
                table: "MediaItemRelations",
                column: "TargetItemId");

            migrationBuilder.CreateIndex(
                name: "IX_MediaItems_CollectionId",
                table: "MediaItems",
                column: "CollectionId");

            migrationBuilder.CreateIndex(
                name: "IX_MediaItems_MediaType_ContentKind",
                table: "MediaItems",
                columns: new[] { "MediaType", "ContentKind" });

            migrationBuilder.CreateIndex(
                name: "IX_MediaItems_NormalizedTitle",
                table: "MediaItems",
                column: "NormalizedTitle");

            migrationBuilder.CreateIndex(
                name: "IX_MediaItemTaxonomies_MediaItemId_TaxonomyNodeId",
                table: "MediaItemTaxonomies",
                columns: new[] { "MediaItemId", "TaxonomyNodeId" },
                unique: true);

            migrationBuilder.CreateIndex(
                name: "IX_MediaItemTaxonomies_TaxonomyNodeId",
                table: "MediaItemTaxonomies",
                column: "TaxonomyNodeId");

            migrationBuilder.CreateIndex(
                name: "IX_People_ExternalPersonId",
                table: "People",
                column: "ExternalPersonId");

            migrationBuilder.CreateIndex(
                name: "IX_People_NormalizedName",
                table: "People",
                column: "NormalizedName");

            migrationBuilder.CreateIndex(
                name: "IX_StorageEndpoints_LegacyScanSourceId",
                table: "StorageEndpoints",
                column: "LegacyScanSourceId",
                unique: true);

            migrationBuilder.CreateIndex(
                name: "IX_StorageEndpoints_UserId_Priority",
                table: "StorageEndpoints",
                columns: new[] { "UserId", "Priority" });

            migrationBuilder.CreateIndex(
                name: "IX_TaxonomyNodes_Dimension_NormalizedName",
                table: "TaxonomyNodes",
                columns: new[] { "Dimension", "NormalizedName" });

            migrationBuilder.CreateIndex(
                name: "IX_TaxonomyNodes_ParentId",
                table: "TaxonomyNodes",
                column: "ParentId");

            migrationBuilder.CreateIndex(
                name: "IX_TaxonomyNodes_Path",
                table: "TaxonomyNodes",
                column: "Path");

            migrationBuilder.CreateIndex(
                name: "IX_TaxonomyNodes_UserId",
                table: "TaxonomyNodes",
                column: "UserId");

            migrationBuilder.CreateIndex(
                name: "IX_VirtualCollections_UserId",
                table: "VirtualCollections",
                column: "UserId");

            migrationBuilder.AddForeignKey(
                name: "FK_Favorites_MediaFiles_MediaFileId",
                table: "Favorites",
                column: "MediaFileId",
                principalTable: "MediaFiles",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            migrationBuilder.AddForeignKey(
                name: "FK_Favorites_MediaItems_MediaItemId",
                table: "Favorites",
                column: "MediaItemId",
                principalTable: "MediaItems",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            migrationBuilder.AddForeignKey(
                name: "FK_Lyrics_MediaFiles_MediaFileId",
                table: "Lyrics",
                column: "MediaFileId",
                principalTable: "MediaFiles",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            migrationBuilder.AddForeignKey(
                name: "FK_Lyrics_MediaItems_MediaItemId",
                table: "Lyrics",
                column: "MediaItemId",
                principalTable: "MediaItems",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            migrationBuilder.AddForeignKey(
                name: "FK_MediaExternalReferences_MediaFiles_MediaFileId",
                table: "MediaExternalReferences",
                column: "MediaFileId",
                principalTable: "MediaFiles",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            migrationBuilder.AddForeignKey(
                name: "FK_MediaExternalReferences_MediaItems_MediaItemId",
                table: "MediaExternalReferences",
                column: "MediaItemId",
                principalTable: "MediaItems",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            migrationBuilder.AddForeignKey(
                name: "FK_MediaFiles_MediaItems_MediaItemId",
                table: "MediaFiles",
                column: "MediaItemId",
                principalTable: "MediaItems",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            migrationBuilder.AddForeignKey(
                name: "FK_MediaFiles_StorageEndpoints_StorageEndpointId",
                table: "MediaFiles",
                column: "StorageEndpointId",
                principalTable: "StorageEndpoints",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            // Legacy production databases may contain pre-existing MediaIdentities rows
            // whose MediaFileId was hard-deleted before v2. Add the FK as NOT VALID so all
            // new writes are strictly enforced while preserving 100% of legacy rows.
            migrationBuilder.Sql(@"
                ALTER TABLE ""MediaIdentities""
                ADD CONSTRAINT ""FK_MediaIdentities_MediaFiles_MediaFileId""
                FOREIGN KEY (""MediaFileId"") REFERENCES ""MediaFiles"" (""Id"") ON DELETE RESTRICT NOT VALID;
            ");

            migrationBuilder.AddForeignKey(
                name: "FK_MediaIdentities_MediaItems_MediaItemId",
                table: "MediaIdentities",
                column: "MediaItemId",
                principalTable: "MediaItems",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            migrationBuilder.AddForeignKey(
                name: "FK_MediaTags_MediaFiles_MediaFileId",
                table: "MediaTags",
                column: "MediaFileId",
                principalTable: "MediaFiles",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            migrationBuilder.AddForeignKey(
                name: "FK_MediaTags_MediaItems_MediaItemId",
                table: "MediaTags",
                column: "MediaItemId",
                principalTable: "MediaItems",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            migrationBuilder.AddForeignKey(
                name: "FK_PlayHistories_MediaFiles_MediaFileId",
                table: "PlayHistories",
                column: "MediaFileId",
                principalTable: "MediaFiles",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            migrationBuilder.AddForeignKey(
                name: "FK_PlayHistories_MediaItems_MediaItemId",
                table: "PlayHistories",
                column: "MediaItemId",
                principalTable: "MediaItems",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            migrationBuilder.AddForeignKey(
                name: "FK_PlaylistSongs_MediaFiles_MediaFileId",
                table: "PlaylistSongs",
                column: "MediaFileId",
                principalTable: "MediaFiles",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);

            migrationBuilder.AddForeignKey(
                name: "FK_PlaylistSongs_MediaItems_MediaItemId",
                table: "PlaylistSongs",
                column: "MediaItemId",
                principalTable: "MediaItems",
                principalColumn: "Id",
                onDelete: ReferentialAction.Restrict);
        }

        /// <inheritdoc />
        protected override void Down(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.DropForeignKey(
                name: "FK_Favorites_MediaFiles_MediaFileId",
                table: "Favorites");

            migrationBuilder.DropForeignKey(
                name: "FK_Favorites_MediaItems_MediaItemId",
                table: "Favorites");

            migrationBuilder.DropForeignKey(
                name: "FK_Lyrics_MediaFiles_MediaFileId",
                table: "Lyrics");

            migrationBuilder.DropForeignKey(
                name: "FK_Lyrics_MediaItems_MediaItemId",
                table: "Lyrics");

            migrationBuilder.DropForeignKey(
                name: "FK_MediaExternalReferences_MediaFiles_MediaFileId",
                table: "MediaExternalReferences");

            migrationBuilder.DropForeignKey(
                name: "FK_MediaExternalReferences_MediaItems_MediaItemId",
                table: "MediaExternalReferences");

            migrationBuilder.DropForeignKey(
                name: "FK_MediaFiles_MediaItems_MediaItemId",
                table: "MediaFiles");

            migrationBuilder.DropForeignKey(
                name: "FK_MediaFiles_StorageEndpoints_StorageEndpointId",
                table: "MediaFiles");

            migrationBuilder.DropForeignKey(
                name: "FK_MediaIdentities_MediaFiles_MediaFileId",
                table: "MediaIdentities");

            migrationBuilder.DropForeignKey(
                name: "FK_MediaIdentities_MediaItems_MediaItemId",
                table: "MediaIdentities");

            migrationBuilder.DropForeignKey(
                name: "FK_MediaTags_MediaFiles_MediaFileId",
                table: "MediaTags");

            migrationBuilder.DropForeignKey(
                name: "FK_MediaTags_MediaItems_MediaItemId",
                table: "MediaTags");

            migrationBuilder.DropForeignKey(
                name: "FK_PlayHistories_MediaFiles_MediaFileId",
                table: "PlayHistories");

            migrationBuilder.DropForeignKey(
                name: "FK_PlayHistories_MediaItems_MediaItemId",
                table: "PlayHistories");

            migrationBuilder.DropForeignKey(
                name: "FK_PlaylistSongs_MediaFiles_MediaFileId",
                table: "PlaylistSongs");

            migrationBuilder.DropForeignKey(
                name: "FK_PlaylistSongs_MediaItems_MediaItemId",
                table: "PlaylistSongs");

            migrationBuilder.DropTable(
                name: "AutoTagRules");

            migrationBuilder.DropTable(
                name: "MediaItemPeople");

            migrationBuilder.DropTable(
                name: "MediaItemRelations");

            migrationBuilder.DropTable(
                name: "MediaItemTaxonomies");

            migrationBuilder.DropTable(
                name: "StorageEndpoints");

            migrationBuilder.DropTable(
                name: "VirtualCollections");

            migrationBuilder.DropTable(
                name: "People");

            migrationBuilder.DropTable(
                name: "MediaItems");

            migrationBuilder.DropTable(
                name: "TaxonomyNodes");

            migrationBuilder.DropTable(
                name: "Collections");

            migrationBuilder.DropIndex(
                name: "IX_PlaylistSongs_MediaItemId",
                table: "PlaylistSongs");

            migrationBuilder.DropIndex(
                name: "IX_PlaylistSongs_PlaylistId_MediaItemId",
                table: "PlaylistSongs");

            migrationBuilder.DropIndex(
                name: "IX_PlayHistories_MediaItemId",
                table: "PlayHistories");

            migrationBuilder.DropIndex(
                name: "IX_PlayHistories_UserId_MediaItemId_PlayedAt",
                table: "PlayHistories");

            migrationBuilder.DropIndex(
                name: "IX_MediaTags_MediaItemId",
                table: "MediaTags");

            migrationBuilder.DropIndex(
                name: "IX_MediaTags_Namespace_Key_NumericValue_MediaItemId",
                table: "MediaTags");

            migrationBuilder.DropIndex(
                name: "IX_MediaTags_Namespace_Key_Value_MediaItemId",
                table: "MediaTags");

            migrationBuilder.DropIndex(
                name: "IX_MediaIdentities_MediaItemId_Provider",
                table: "MediaIdentities");

            migrationBuilder.DropIndex(
                name: "IX_MediaFiles_ContentHash_SizeBytes",
                table: "MediaFiles");

            migrationBuilder.DropIndex(
                name: "IX_MediaFiles_FileStatus",
                table: "MediaFiles");

            migrationBuilder.DropIndex(
                name: "IX_MediaFiles_MediaItemId",
                table: "MediaFiles");

            migrationBuilder.DropIndex(
                name: "IX_MediaFiles_StorageEndpointId",
                table: "MediaFiles");

            migrationBuilder.DropIndex(
                name: "IX_MediaFiles_StorageEndpointId_RelativePath",
                table: "MediaFiles");

            migrationBuilder.DropIndex(
                name: "IX_MediaExternalReferences_MediaItemId_Provider_SubjectType",
                table: "MediaExternalReferences");

            migrationBuilder.DropIndex(
                name: "IX_Lyrics_MediaItemId",
                table: "Lyrics");

            migrationBuilder.DropIndex(
                name: "IX_Favorites_MediaItemId",
                table: "Favorites");

            migrationBuilder.DropIndex(
                name: "IX_Favorites_UserId_MediaItemId",
                table: "Favorites");

            migrationBuilder.DropColumn(
                name: "MediaItemId",
                table: "PlaylistSongs");

            migrationBuilder.DropColumn(
                name: "MediaItemId",
                table: "PlayHistories");

            migrationBuilder.DropColumn(
                name: "MediaItemId",
                table: "MediaTags");

            migrationBuilder.DropColumn(
                name: "MediaItemId",
                table: "MediaIdentities");

            migrationBuilder.DropColumn(
                name: "AudioCodec",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "AudioFingerprint",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "BitDepth",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "BitrateKbps",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "Channels",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "Container",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "ContentHash",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "DeletedAt",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "FileStatus",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "Fps",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "Height",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "IsDeleted",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "LastSeenAt",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "MediaItemId",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "MediaType",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "RelativePath",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "SampleRateHz",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "StorageEndpointId",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "VideoCodec",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "Width",
                table: "MediaFiles");

            migrationBuilder.DropColumn(
                name: "MediaItemId",
                table: "MediaExternalReferences");

            migrationBuilder.DropColumn(
                name: "MediaItemId",
                table: "Lyrics");

            migrationBuilder.DropColumn(
                name: "MediaItemId",
                table: "Favorites");

            migrationBuilder.CreateIndex(
                name: "IX_PlaylistSongs_PlaylistId",
                table: "PlaylistSongs",
                column: "PlaylistId");

            migrationBuilder.CreateIndex(
                name: "IX_PlayHistories_UserId",
                table: "PlayHistories",
                column: "UserId");

            migrationBuilder.CreateIndex(
                name: "IX_Favorites_UserId",
                table: "Favorites",
                column: "UserId");

            migrationBuilder.AddForeignKey(
                name: "FK_Favorites_MediaFiles_MediaFileId",
                table: "Favorites",
                column: "MediaFileId",
                principalTable: "MediaFiles",
                principalColumn: "Id",
                onDelete: ReferentialAction.Cascade);

            migrationBuilder.AddForeignKey(
                name: "FK_Lyrics_MediaFiles_MediaFileId",
                table: "Lyrics",
                column: "MediaFileId",
                principalTable: "MediaFiles",
                principalColumn: "Id",
                onDelete: ReferentialAction.Cascade);

            migrationBuilder.AddForeignKey(
                name: "FK_MediaExternalReferences_MediaFiles_MediaFileId",
                table: "MediaExternalReferences",
                column: "MediaFileId",
                principalTable: "MediaFiles",
                principalColumn: "Id",
                onDelete: ReferentialAction.Cascade);

            migrationBuilder.AddForeignKey(
                name: "FK_MediaIdentities_MediaFiles_MediaFileId",
                table: "MediaIdentities",
                column: "MediaFileId",
                principalTable: "MediaFiles",
                principalColumn: "Id",
                onDelete: ReferentialAction.Cascade);

            migrationBuilder.AddForeignKey(
                name: "FK_MediaTags_MediaFiles_MediaFileId",
                table: "MediaTags",
                column: "MediaFileId",
                principalTable: "MediaFiles",
                principalColumn: "Id",
                onDelete: ReferentialAction.Cascade);

            migrationBuilder.AddForeignKey(
                name: "FK_PlayHistories_MediaFiles_MediaFileId",
                table: "PlayHistories",
                column: "MediaFileId",
                principalTable: "MediaFiles",
                principalColumn: "Id",
                onDelete: ReferentialAction.Cascade);

            migrationBuilder.AddForeignKey(
                name: "FK_PlaylistSongs_MediaFiles_MediaFileId",
                table: "PlaylistSongs",
                column: "MediaFileId",
                principalTable: "MediaFiles",
                principalColumn: "Id",
                onDelete: ReferentialAction.Cascade);
        }
    }
}
