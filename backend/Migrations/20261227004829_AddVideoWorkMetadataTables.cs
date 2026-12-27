using System;
using Microsoft.EntityFrameworkCore.Migrations;
using Npgsql.EntityFrameworkCore.PostgreSQL.Metadata;

#nullable disable

namespace WebMusic.Backend.Migrations
{
    /// <inheritdoc />
    public partial class AddVideoWorkMetadataTables : Migration
    {
        /// <inheritdoc />
        protected override void Up(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.CreateTable(
                name: "MediaArtworkAssets",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    OwnerType = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    OwnerKey = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: false),
                    ImageType = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    SourceKind = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    SourceUrl = table.Column<string>(type: "character varying(2048)", maxLength: 2048, nullable: true),
                    StoragePath = table.Column<string>(type: "character varying(1024)", maxLength: 1024, nullable: true),
                    ContentSha256 = table.Column<string>(type: "character varying(128)", maxLength: 128, nullable: true),
                    VersionTag = table.Column<string>(type: "character varying(64)", maxLength: 64, nullable: false),
                    Width = table.Column<int>(type: "integer", nullable: true),
                    Height = table.Column<int>(type: "integer", nullable: true),
                    UpdatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_MediaArtworkAssets", x => x.Id);
                });

            migrationBuilder.CreateTable(
                name: "VideoWorks",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    WorkType = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    Title = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: false),
                    OriginalTitle = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: true),
                    SortTitle = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: false),
                    ReleaseYear = table.Column<int>(type: "integer", nullable: true),
                    RuntimeMinutes = table.Column<int>(type: "integer", nullable: true),
                    SeasonCount = table.Column<int>(type: "integer", nullable: true),
                    EpisodeCount = table.Column<int>(type: "integer", nullable: true),
                    GenresJson = table.Column<string>(type: "text", nullable: true),
                    CountriesJson = table.Column<string>(type: "text", nullable: true),
                    LanguagesJson = table.Column<string>(type: "text", nullable: true),
                    Summary = table.Column<string>(type: "text", nullable: true),
                    DirectorsJson = table.Column<string>(type: "text", nullable: true),
                    ActorsJson = table.Column<string>(type: "text", nullable: true),
                    MatchStatus = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    MatchConfidence = table.Column<double>(type: "double precision", nullable: true),
                    MatchMethod = table.Column<string>(type: "character varying(64)", maxLength: 64, nullable: true),
                    MatchedBy = table.Column<string>(type: "character varying(64)", maxLength: 64, nullable: true),
                    CandidatesJson = table.Column<string>(type: "text", nullable: true),
                    IsManualLocked = table.Column<bool>(type: "boolean", nullable: false),
                    DoubanScore = table.Column<double>(type: "double precision", nullable: true),
                    DoubanVotes = table.Column<long>(type: "bigint", nullable: true),
                    ImdbScore = table.Column<double>(type: "double precision", nullable: true),
                    ImdbVotes = table.Column<long>(type: "bigint", nullable: true),
                    TmdbScore = table.Column<double>(type: "double precision", nullable: true),
                    TmdbVotes = table.Column<long>(type: "bigint", nullable: true),
                    CompositeScore = table.Column<double>(type: "double precision", nullable: true),
                    IsDegradedMetadata = table.Column<bool>(type: "boolean", nullable: false),
                    LastMetadataSyncAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: true),
                    MetadataRefreshAfter = table.Column<DateTime>(type: "timestamp with time zone", nullable: true),
                    CreatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    UpdatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_VideoWorks", x => x.Id);
                });

            migrationBuilder.CreateTable(
                name: "VideoWorkExternalIds",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    VideoWorkId = table.Column<int>(type: "integer", nullable: false),
                    SeasonNumber = table.Column<int>(type: "integer", nullable: true),
                    Provider = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    ExternalId = table.Column<string>(type: "character varying(128)", maxLength: 128, nullable: false),
                    CanonicalUrl = table.Column<string>(type: "character varying(1024)", maxLength: 1024, nullable: true),
                    VerifiedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_VideoWorkExternalIds", x => x.Id);
                    table.ForeignKey(
                        name: "FK_VideoWorkExternalIds_VideoWorks_VideoWorkId",
                        column: x => x.VideoWorkId,
                        principalTable: "VideoWorks",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Cascade);
                });

            migrationBuilder.CreateTable(
                name: "VideoWorkRatings",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    VideoWorkId = table.Column<int>(type: "integer", nullable: false),
                    SeasonNumber = table.Column<int>(type: "integer", nullable: true),
                    EpisodeNumber = table.Column<int>(type: "integer", nullable: true),
                    Provider = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    Score = table.Column<double>(type: "double precision", nullable: false),
                    MaxScore = table.Column<double>(type: "double precision", nullable: false),
                    VoteCount = table.Column<long>(type: "bigint", nullable: true),
                    Status = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: false),
                    ObservedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    RefreshAfter = table.Column<DateTime>(type: "timestamp with time zone", nullable: true)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_VideoWorkRatings", x => x.Id);
                    table.ForeignKey(
                        name: "FK_VideoWorkRatings_VideoWorks_VideoWorkId",
                        column: x => x.VideoWorkId,
                        principalTable: "VideoWorks",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Cascade);
                });

            migrationBuilder.CreateTable(
                name: "VideoWorkSeasons",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    VideoWorkId = table.Column<int>(type: "integer", nullable: false),
                    SeasonNumber = table.Column<int>(type: "integer", nullable: false),
                    Title = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: true),
                    ReleaseYear = table.Column<int>(type: "integer", nullable: true),
                    EpisodeCount = table.Column<int>(type: "integer", nullable: true),
                    Summary = table.Column<string>(type: "text", nullable: true),
                    UpdatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_VideoWorkSeasons", x => x.Id);
                    table.ForeignKey(
                        name: "FK_VideoWorkSeasons_VideoWorks_VideoWorkId",
                        column: x => x.VideoWorkId,
                        principalTable: "VideoWorks",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Cascade);
                });

            migrationBuilder.CreateTable(
                name: "VideoWorkFileLinks",
                columns: table => new
                {
                    Id = table.Column<int>(type: "integer", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    VideoWorkId = table.Column<int>(type: "integer", nullable: false),
                    SeasonId = table.Column<int>(type: "integer", nullable: true),
                    MediaFileId = table.Column<int>(type: "integer", nullable: false),
                    EpisodeStart = table.Column<int>(type: "integer", nullable: true),
                    EpisodeEnd = table.Column<int>(type: "integer", nullable: true),
                    VersionLabel = table.Column<string>(type: "character varying(128)", maxLength: 128, nullable: true),
                    ResolutionTag = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: true),
                    HdrTag = table.Column<string>(type: "character varying(32)", maxLength: 32, nullable: true),
                    IsPrimaryVersion = table.Column<bool>(type: "boolean", nullable: false),
                    IsManualLocked = table.Column<bool>(type: "boolean", nullable: false),
                    CreatedAt = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_VideoWorkFileLinks", x => x.Id);
                    table.ForeignKey(
                        name: "FK_VideoWorkFileLinks_MediaFiles_MediaFileId",
                        column: x => x.MediaFileId,
                        principalTable: "MediaFiles",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Cascade);
                    table.ForeignKey(
                        name: "FK_VideoWorkFileLinks_VideoWorkSeasons_SeasonId",
                        column: x => x.SeasonId,
                        principalTable: "VideoWorkSeasons",
                        principalColumn: "Id");
                    table.ForeignKey(
                        name: "FK_VideoWorkFileLinks_VideoWorks_VideoWorkId",
                        column: x => x.VideoWorkId,
                        principalTable: "VideoWorks",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Cascade);
                });

            migrationBuilder.CreateIndex(
                name: "IX_MediaArtworkAssets_OwnerType_OwnerKey_ImageType",
                table: "MediaArtworkAssets",
                columns: new[] { "OwnerType", "OwnerKey", "ImageType" },
                unique: true);

            migrationBuilder.CreateIndex(
                name: "IX_VideoWorkExternalIds_Provider_ExternalId",
                table: "VideoWorkExternalIds",
                columns: new[] { "Provider", "ExternalId" });

            migrationBuilder.CreateIndex(
                name: "IX_VideoWorkExternalIds_VideoWorkId_Provider_SeasonNumber",
                table: "VideoWorkExternalIds",
                columns: new[] { "VideoWorkId", "Provider", "SeasonNumber" });

            migrationBuilder.CreateIndex(
                name: "IX_VideoWorkFileLinks_MediaFileId",
                table: "VideoWorkFileLinks",
                column: "MediaFileId");

            migrationBuilder.CreateIndex(
                name: "IX_VideoWorkFileLinks_SeasonId",
                table: "VideoWorkFileLinks",
                column: "SeasonId");

            migrationBuilder.CreateIndex(
                name: "IX_VideoWorkFileLinks_VideoWorkId_MediaFileId",
                table: "VideoWorkFileLinks",
                columns: new[] { "VideoWorkId", "MediaFileId" },
                unique: true);

            migrationBuilder.CreateIndex(
                name: "IX_VideoWorkRatings_VideoWorkId_Provider_SeasonNumber_EpisodeN~",
                table: "VideoWorkRatings",
                columns: new[] { "VideoWorkId", "Provider", "SeasonNumber", "EpisodeNumber" });

            migrationBuilder.CreateIndex(
                name: "IX_VideoWorks_DoubanScore",
                table: "VideoWorks",
                column: "DoubanScore");

            migrationBuilder.CreateIndex(
                name: "IX_VideoWorks_ImdbScore",
                table: "VideoWorks",
                column: "ImdbScore");

            migrationBuilder.CreateIndex(
                name: "IX_VideoWorks_MetadataRefreshAfter",
                table: "VideoWorks",
                column: "MetadataRefreshAfter");

            migrationBuilder.CreateIndex(
                name: "IX_VideoWorks_TmdbScore",
                table: "VideoWorks",
                column: "TmdbScore");

            migrationBuilder.CreateIndex(
                name: "IX_VideoWorks_WorkType_MatchStatus",
                table: "VideoWorks",
                columns: new[] { "WorkType", "MatchStatus" });

            migrationBuilder.CreateIndex(
                name: "IX_VideoWorkSeasons_VideoWorkId_SeasonNumber",
                table: "VideoWorkSeasons",
                columns: new[] { "VideoWorkId", "SeasonNumber" },
                unique: true);
        }

        /// <inheritdoc />
        protected override void Down(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.DropTable(
                name: "MediaArtworkAssets");

            migrationBuilder.DropTable(
                name: "VideoWorkExternalIds");

            migrationBuilder.DropTable(
                name: "VideoWorkFileLinks");

            migrationBuilder.DropTable(
                name: "VideoWorkRatings");

            migrationBuilder.DropTable(
                name: "VideoWorkSeasons");

            migrationBuilder.DropTable(
                name: "VideoWorks");
        }
    }
}
