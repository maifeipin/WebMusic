using System;
using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace WebMusic.Backend.Migrations
{
    /// <inheritdoc />
    public partial class AddOidcAuthTables : Migration
    {
        /// <inheritdoc />
        protected override void Up(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.CreateTable(
                name: "OidcAuthFlows",
                columns: table => new
                {
                    State = table.Column<string>(type: "character varying(128)", maxLength: 128, nullable: false),
                    FlowType = table.Column<string>(type: "character varying(16)", maxLength: 16, nullable: false),
                    FlowCookieHash = table.Column<string>(type: "character varying(64)", maxLength: 64, nullable: true),
                    Nonce = table.Column<string>(type: "character varying(128)", maxLength: 128, nullable: false),
                    CodeChallenge = table.Column<string>(type: "character varying(128)", maxLength: 128, nullable: false),
                    CodeVerifier = table.Column<string>(type: "character varying(128)", maxLength: 128, nullable: true),
                    ReturnUrl = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: true),
                    StartedAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    ExpiresAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    ConsumedAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: true)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_OidcAuthFlows", x => x.State);
                });

            migrationBuilder.CreateTable(
                name: "OidcRevocations",
                columns: table => new
                {
                    Scope = table.Column<string>(type: "character varying(16)", maxLength: 16, nullable: false),
                    Target = table.Column<string>(type: "character varying(256)", maxLength: 256, nullable: false),
                    RevokedAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    ExpiresAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_OidcRevocations", x => new { x.Scope, x.Target });
                });

            migrationBuilder.CreateTable(
                name: "OidcRevokedJtis",
                columns: table => new
                {
                    Jti = table.Column<string>(type: "character varying(256)", maxLength: 256, nullable: false),
                    ExpiresAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    CreatedAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_OidcRevokedJtis", x => x.Jti);
                });

            migrationBuilder.CreateTable(
                name: "OidcSessions",
                columns: table => new
                {
                    SessionIdHash = table.Column<string>(type: "character varying(64)", maxLength: 64, nullable: false),
                    ClientType = table.Column<string>(type: "character varying(16)", maxLength: 16, nullable: false),
                    LocalUserId = table.Column<int>(type: "integer", nullable: false),
                    Username = table.Column<string>(type: "character varying(128)", maxLength: 128, nullable: false),
                    Sub = table.Column<string>(type: "character varying(256)", maxLength: 256, nullable: false),
                    Issuer = table.Column<string>(type: "character varying(512)", maxLength: 512, nullable: false),
                    IdpSid = table.Column<string>(type: "character varying(256)", maxLength: 256, nullable: true),
                    CsrfToken = table.Column<string>(type: "character varying(128)", maxLength: 128, nullable: true),
                    AuthTimeUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: true),
                    IdTokenIatUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    IssuedAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    LastSeenAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    ExpiresAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    AbsoluteExpiresAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    RevokedAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: true),
                    RevokeReason = table.Column<string>(type: "character varying(64)", maxLength: 64, nullable: true)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_OidcSessions", x => x.SessionIdHash);
                });

            migrationBuilder.CreateIndex(
                name: "IX_OidcAuthFlows_ExpiresAtUtc",
                table: "OidcAuthFlows",
                column: "ExpiresAtUtc");

            migrationBuilder.CreateIndex(
                name: "IX_OidcRevocations_ExpiresAtUtc",
                table: "OidcRevocations",
                column: "ExpiresAtUtc");

            migrationBuilder.CreateIndex(
                name: "IX_OidcRevokedJtis_ExpiresAtUtc",
                table: "OidcRevokedJtis",
                column: "ExpiresAtUtc");

            migrationBuilder.CreateIndex(
                name: "IX_OidcSessions_ExpiresAtUtc",
                table: "OidcSessions",
                column: "ExpiresAtUtc");

            migrationBuilder.CreateIndex(
                name: "IX_OidcSessions_IdpSid_RevokedAtUtc",
                table: "OidcSessions",
                columns: new[] { "IdpSid", "RevokedAtUtc" });

            migrationBuilder.CreateIndex(
                name: "IX_OidcSessions_Sub_RevokedAtUtc",
                table: "OidcSessions",
                columns: new[] { "Sub", "RevokedAtUtc" });
        }

        /// <inheritdoc />
        protected override void Down(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.DropTable(
                name: "OidcAuthFlows");

            migrationBuilder.DropTable(
                name: "OidcRevocations");

            migrationBuilder.DropTable(
                name: "OidcRevokedJtis");

            migrationBuilder.DropTable(
                name: "OidcSessions");
        }
    }
}
