from __future__ import annotations

import gzip
import sqlite3
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from metadata_gateway.config import Settings
from metadata_gateway.main import create_app
from metadata_gateway.providers.douban.disabled import DisabledDoubanProvider
from metadata_gateway.providers.imdb_tsv import ImdbTsvSyncer
from metadata_gateway.providers.tmdb import TmdbProvider
from metadata_gateway.runtime import GatewayRuntime
from metadata_gateway.storage.db import SQLiteDatabase
from metadata_gateway.storage.imdb_repo import ImdbRatingsRepository


def _gzip_tsv(lines: list[str]) -> bytes:
    return gzip.compress(("\n".join(lines) + "\n").encode("utf-8"))


# ---------------------------------------------------------------------------
# P0: External ID Conflict Guard across resolve, metadata, and ratings/batch
# ---------------------------------------------------------------------------
def test_p0_conflicting_external_ids_return_409_without_polluting_db(tmp_path: Path) -> None:
    """Exact reproduction of reviewer's P0 case:
    Movie A: imdb=tt1000001, tmdb=1, douban=3000001
    Movie B: imdb=tt1000002, tmdb=2, douban=3000002
    Conflicting request: {imdbId: tt1000001, tmdbId: 2, mediaType: movie}
    MUST return 409 EXTERNAL_ID_CONFLICT on /resolve, /metadata, and /ratings/batch
    and NEVER pollute id_mappings or cache_entries.
    """
    seed_file = tmp_path / "wikidata_video_seed.tsv"
    seed_file.write_text(
        "\n".join(
            [
                "imdb_id\ttmdb_id\tmedia_type\tseason_number\tdouban_id\ttvdb_id\tsource\tconfidence",
                "tt1000001\t1\tmovie\t-1\t3000001\t\twikidata_seed\t0.98",
                "tt1000002\t2\tmovie\t-1\t3000002\t\twikidata_seed\t0.98",
                "tt5607976\t68507\ttv\t1\t26658644\t\twikidata_seed\t0.98",
                "tt5607976\t68507\ttv\t2\t30329936\t\twikidata_seed\t0.98",
            ]
        )
        + "\n",
        encoding="utf-8",
    )

    def tmdb_handler(request: httpx.Request) -> httpx.Response:
        path = request.url.path
        if path.endswith("/movie/100/external_ids"):
            return httpx.Response(200, json={"imdb_id": "tt9000100"})
        if path.endswith("/movie/100"):
            return httpx.Response(
                200,
                json={
                    "id": 100,
                    "title": "Movie 100",
                    "release_date": "2020-01-01",
                    "vote_average": 7.5,
                    "vote_count": 500,
                    "external_ids": {"imdb_id": "tt9000100"},
                },
            )
        return httpx.Response(404)

    settings = Settings(
        data_dir=tmp_path / "data",
        sqlite_db_path=tmp_path / "data" / "metadata.db",
        image_cache_dir=tmp_path / "data" / "image_cache",
        wikidata_seed_path=seed_file,
        tmdb_read_access_token="fake-token",
        douban_provider="disabled",
        imdb_auto_sync_on_startup=False,
        wikidata_auto_import_on_startup=True,
    )
    rt = GatewayRuntime(settings)
    rt.tmdb_provider = TmdbProvider(settings, client=httpx.AsyncClient(transport=httpx.MockTransport(tmdb_handler)))
    rt.douban_provider = DisabledDoubanProvider()
    app = create_app(settings, runtime=rt)

    with TestClient(app) as client:
        with sqlite3.connect(settings.sqlite_db_path) as conn:
            conn.executemany(
                "INSERT INTO imdb_ratings (tconst, average_rating, num_votes, synced_at) VALUES (?, ?, ?, ?)",
                [
                    ("tt1000001", 8.1, 10000, "2026-12-27T00:00:00Z"),
                    ("tt1000002", 6.2, 5000, "2026-12-27T00:00:00Z"),
                ],
            )
            conn.commit()
            initial_mapping_count = conn.execute("SELECT COUNT(*) FROM id_mappings").fetchone()[0]
            assert initial_mapping_count == 4

        # 1. Local conflict on /v1/videos/resolve -> 409 EXTERNAL_ID_CONFLICT
        r_res = client.get(
            "/v1/videos/resolve",
            params={"imdbId": "tt1000001", "tmdbId": 2, "mediaType": "movie"},
        )
        assert r_res.status_code == 409
        assert r_res.json()["error"]["code"] == "EXTERNAL_ID_CONFLICT"
        assert len(r_res.json()["error"]["details"]["conflicts"]) >= 1

        # 2. Local conflict on /v1/videos/metadata -> 409 EXTERNAL_ID_CONFLICT
        r_meta = client.get(
            "/v1/videos/metadata",
            params={"imdbId": "tt1000001", "tmdbId": 2, "mediaType": "movie"},
        )
        assert r_meta.status_code == 409
        assert r_meta.json()["error"]["code"] == "EXTERNAL_ID_CONFLICT"

        # 3. Local conflict on /v1/videos/ratings/batch -> 409 EXTERNAL_ID_CONFLICT
        r_batch = client.post(
            "/v1/videos/ratings/batch",
            json={
                "items": [
                    {"key": "conflict_item", "imdbId": "tt1000001", "tmdbId": 2, "mediaType": "movie"},
                ]
            },
        )
        assert r_batch.status_code == 409
        assert r_batch.json()["error"]["code"] == "EXTERNAL_ID_CONFLICT"

        # 4. Douban season mismatch (Season 1 Douban ID passed with seasonNumber=2) -> 409
        r_season_conflict = client.get(
            "/v1/videos/resolve",
            params={"tmdbId": 68507, "mediaType": "tv", "doubanId": "26658644", "seasonNumber": 2},
        )
        assert r_season_conflict.status_code == 409
        assert r_season_conflict.json()["error"]["code"] == "EXTERNAL_ID_CONFLICT"

        # 5. Upstream TMDB authoritative conflict (local DB has no entry for tmdb=100, TMDB says tt9000100 != tt9000999)
        r_up_res = client.get(
            "/v1/videos/resolve",
            params={"imdbId": "tt9000999", "tmdbId": 100, "mediaType": "movie"},
        )
        assert r_up_res.status_code == 409
        assert r_up_res.json()["error"]["code"] == "EXTERNAL_ID_CONFLICT"

        r_up_meta = client.get(
            "/v1/videos/metadata",
            params={"imdbId": "tt9000999", "tmdbId": 100, "mediaType": "movie"},
        )
        assert r_up_meta.status_code == 409
        assert r_up_meta.json()["error"]["code"] == "EXTERNAL_ID_CONFLICT"

        r_up_batch = client.post(
            "/v1/videos/ratings/batch",
            json={
                "items": [
                    {"key": "up_conflict", "imdbId": "tt9000999", "tmdbId": 100, "mediaType": "movie"},
                ],
                "includeTmdb": True,
                "includeDouban": False,
            },
        )
        assert r_up_batch.status_code == 409
        assert r_up_batch.json()["error"]["code"] == "EXTERNAL_ID_CONFLICT"

        # 6. Verify ZERO pollution in id_mappings or cache_entries from any conflicting request!
        with sqlite3.connect(settings.sqlite_db_path) as conn:
            final_mapping_count = conn.execute("SELECT COUNT(*) FROM id_mappings").fetchone()[0]
            assert final_mapping_count == initial_mapping_count
            cache_count = conn.execute(
                "SELECT COUNT(*) FROM cache_entries WHERE cache_key LIKE '%tt1000001%' OR cache_key LIKE '%tt9000999%'"
            ).fetchone()[0]
            assert cache_count == 0

        # 7. Consistent multi-ID input still succeeds cleanly!
        r_ok = client.get(
            "/v1/videos/resolve",
            params={"imdbId": "tt1000001", "tmdbId": 1, "mediaType": "movie"},
        )
        assert r_ok.status_code == 200
        assert r_ok.json()["found"] is True
        assert r_ok.json()["externalIds"]["doubanId"] == "3000001"
        assert "douban" not in r_ok.json()["meta"]["failedProviders"]

        # 8. Single-ID resolve backed by local Wikidata MUST NOT needlessly hit Douban!
        r_single = client.get("/v1/videos/resolve", params={"imdbId": "tt1000001"})
        assert r_single.status_code == 200
        assert r_single.json()["found"] is True
        assert r_single.json()["externalIds"]["doubanId"] == "3000001"
        assert r_single.json()["meta"]["degraded"] is False
        assert r_single.json()["meta"]["failedProviders"] == []


def test_p0_unverified_multi_id_emits_warning_without_mapping_or_caching(tmp_path: Path) -> None:
    """When TMDB is unconfigured and local DB has no link confirming {imdbId, tmdbId} belong together,
    gateway MUST warn (`unverified_multi_id_combination`), MUST NOT guess or auto-create a mapping,
    and MUST NOT cache the unverified combination.
    """
    settings = Settings(
        data_dir=tmp_path / "data",
        sqlite_db_path=tmp_path / "data" / "metadata.db",
        image_cache_dir=tmp_path / "data" / "image_cache",
        imdb_auto_sync_on_startup=False,
        wikidata_auto_import_on_startup=False,
        douban_provider="disabled",
    )
    app = create_app(settings)
    with TestClient(app) as client:
        r = client.get(
            "/v1/videos/resolve",
            params={"imdbId": "tt7770001", "tmdbId": 777001, "mediaType": "movie"},
        )
        assert r.status_code == 200
        body = r.json()
        assert body["found"] is False
        assert "unverified_multi_id_combination" in body["meta"]["warnings"]

        with sqlite3.connect(settings.sqlite_db_path) as conn:
            assert conn.execute("SELECT COUNT(*) FROM id_mappings").fetchone()[0] == 0
            assert conn.execute("SELECT COUNT(*) FROM cache_entries").fetchone()[0] == 0


# ---------------------------------------------------------------------------
# P1: IMDb TSV Integrity Protection (gzip EOF, header, unique count, 90% drop guard)
# ---------------------------------------------------------------------------
@pytest.mark.asyncio
async def test_p1_imdb_tsv_integrity_gzip_eof_header_duplicates_and_drop_guard(tmp_path: Path) -> None:
    db = SQLiteDatabase(tmp_path / "metadata.db")
    await db.initialize()
    repo = ImdbRatingsRepository(db)

    healthy_lines = ["tconst\taverageRating\tnumVotes"] + [
        f"tt{1000000 + i}\t{(i % 9) + 1}.0\t{100 + i}" for i in range(20)
    ]
    healthy_gz = _gzip_tsv(healthy_lines)

    # Case A: Missing 8-byte gzip CRC32/ISIZE trailer (reproduces reviewer's exact P1 finding!)
    truncated_trailer_gz = healthy_gz[:-8]

    # Case B: Missing / invalid TSV header
    bad_header_gz = _gzip_tsv(["bad_col\taverageRating\tnumVotes", "tt1000001\t8.5\t1000"] + [
        f"tt{2000000 + i}\t7.0\t50" for i in range(20)
    ])

    # Case C: Duplicate tconst inflation (25 raw rows, but only 5 unique tconsts < min_valid_rows=10)
    dup_lines = ["tconst\taverageRating\tnumVotes"] + [
        f"tt{3000000 + (i % 5)}\t8.0\t100" for i in range(25)
    ]
    dup_gz = _gzip_tsv(dup_lines)

    # Case D: Sudden >10% drop relative to previous healthy version (20 -> 15 rows = 75% < 90% threshold,
    # even though 15 >= min_valid_rows=10!)
    dropped_lines = ["tconst\taverageRating\tnumVotes"] + [
        f"tt{1000000 + i}\t7.5\t200" for i in range(15)
    ]
    dropped_gz = _gzip_tsv(dropped_lines)

    payload_holder = {"data": healthy_gz}

    def handler(_req: httpx.Request) -> httpx.Response:
        return httpx.Response(200, content=payload_holder["data"])

    settings = Settings(
        sqlite_db_path=tmp_path / "metadata.db",
        imdb_min_valid_rows=10,
        imdb_min_retention_ratio=0.90,
        imdb_auto_sync_on_startup=False,
    )
    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    syncer = ImdbTsvSyncer(settings, db, repo, client=client)
    try:
        # 1. Initial healthy sync (20 unique rows)
        r_ok = await syncer.sync_once(force=True)
        assert r_ok.status == "completed"
        assert r_ok.rows_affected == 20
        assert await repo.count_rows() == 20
        state_ok = await db.get_sync_state("imdb")
        assert state_ok is not None
        good_sync_at = state_ok["last_sync_at"]
        assert good_sync_at is not None

        # 2. Truncated gzip missing trailer -> MUST FAIL and preserve all 20 rows + original last_sync_at!
        payload_holder["data"] = truncated_trailer_gz
        r_trunc = await syncer.sync_once(force=True)
        assert r_trunc.status == "failed"
        assert "eof" in (r_trunc.message or "").lower() or "trailer" in (r_trunc.message or "").lower() or "decompression" in (r_trunc.message or "").lower()
        assert await repo.count_rows() == 20
        st_after_trunc = await db.get_sync_state("imdb")
        assert st_after_trunc is not None and st_after_trunc["last_sync_at"] == good_sync_at

        # 3. Bad TSV header -> MUST FAIL and preserve previous data
        payload_holder["data"] = bad_header_gz
        r_hdr = await syncer.sync_once(force=True)
        assert r_hdr.status == "failed"
        assert "header" in (r_hdr.message or "").lower()
        assert await repo.count_rows() == 20

        # 4. Duplicate rows inflating raw batch count -> MUST FAIL based on unique staging COUNT(*)
        payload_holder["data"] = dup_gz
        r_dup = await syncer.sync_once(force=True)
        assert r_dup.status == "failed"
        assert "unique rows" in (r_dup.message or "").lower()
        assert await repo.count_rows() == 20

        # 5. Sudden drop (20 -> 15 = 75% < 90% retention threshold) -> MUST FAIL and keep old 20 rows & last_sync_at
        payload_holder["data"] = dropped_gz
        r_drop = await syncer.sync_once(force=True)
        assert r_drop.status == "failed"
        assert "dropped" in (r_drop.message or "").lower()
        assert await repo.count_rows() == 20
        st_after_drop = await db.get_sync_state("imdb")
        assert st_after_drop is not None
        assert st_after_drop["row_count"] == 20
        assert st_after_drop["last_sync_at"] == good_sync_at
    finally:
        await client.aclose()
        await db.close()
