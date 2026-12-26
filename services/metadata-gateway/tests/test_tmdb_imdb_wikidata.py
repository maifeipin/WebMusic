from __future__ import annotations

import gzip
from pathlib import Path

import httpx
import pytest

from metadata_gateway.config import Settings
from metadata_gateway.domains.video.schemas import MediaType, SearchMediaType, WorkType
from metadata_gateway.providers.base import ProviderNotFoundError, ProviderRateLimitError, ProviderTimeoutError
from metadata_gateway.providers.imdb_tsv import ImdbTsvSyncer
from metadata_gateway.providers.tmdb import TmdbProvider
from metadata_gateway.providers.wikidata import WikidataMappingProvider
from metadata_gateway.storage.db import SQLiteDatabase
from metadata_gateway.storage.imdb_repo import ImdbRatingsRepository
from metadata_gateway.storage.mapping_repo import IdMappingRepository


def _make_gzip_tsv(rows: list[tuple[str, float, int]]) -> bytes:
    lines = ["tconst\taverageRating\tnumVotes"]
    for tconst, rating, votes in rows:
        lines.append(f"{tconst}\t{rating}\t{votes}")
    return gzip.compress(("\n".join(lines) + "\n").encode("utf-8"))


@pytest.mark.asyncio
async def test_tmdb_search_details_and_errors() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        path = request.url.path
        if path.endswith("/search/multi"):
            return httpx.Response(
                200,
                json={
                    "results": [
                        {"id": 999, "media_type": "person", "name": "Christopher Nolan"},
                        {
                            "id": 157336,
                            "media_type": "movie",
                            "title": "星际穿越",
                            "original_title": "Interstellar",
                            "release_date": "2014-11-05",
                            "genre_ids": [12, 18, 878],
                            "overview": "穿越虫洞寻找新家园",
                            "poster_path": "/interstellar.jpg",
                            "backdrop_path": "/interstellar_bg.jpg",
                            "vote_average": 8.44,
                            "vote_count": 36200,
                            "popularity": 195.4,
                        },
                        {
                            "id": 1001,
                            "media_type": "tv",
                            "name": "地球脉动",
                            "original_name": "Planet Earth",
                            "first_air_date": "2006-03-05",
                            "genre_ids": [99],
                            "vote_average": 8.8,
                            "vote_count": 1200,
                        },
                    ]
                },
            )
        if path.endswith("/find/tt0816692"):
            return httpx.Response(
                200,
                json={
                    "movie_results": [
                        {"id": 157336, "title": "星际穿越", "original_title": "Interstellar", "release_date": "2014-11-05"}
                    ],
                    "tv_results": [],
                },
            )
        if path.endswith("/tv/68507"):
            return httpx.Response(
                200,
                json={
                    "id": 68507,
                    "name": "黑暗物质",
                    "original_name": "His Dark Materials",
                    "first_air_date": "2019-11-03",
                    "episode_run_time": [60],
                    "number_of_seasons": 3,
                    "number_of_episodes": 23,
                    "genres": [{"id": 18, "name": "剧情"}],
                    "origin_country": ["GB", "US"],
                    "original_language": "en",
                    "overview": "女孩莱拉的奇幻冒险",
                    "vote_average": 8.0,
                    "vote_count": 1480,
                    "poster_path": "/hdm.jpg",
                    "external_ids": {"imdb_id": "tt5607976", "tvdb_id": 353615},
                    "credits": {
                        "cast": [{"name": "Dafne Keen"}, {"name": "Ruth Wilson"}],
                        "crew": [],
                    },
                    "created_by": [{"name": "Jack Thorne"}],
                    "seasons": [
                        {"season_number": 0, "name": "特别篇", "air_date": "2019-11-01", "episode_count": 2},
                        {"season_number": 1, "name": "第 1 季", "air_date": "2019-11-03", "episode_count": 8},
                    ],
                },
            )
        if path.endswith("/tv/68507/season/1"):
            return httpx.Response(
                200,
                json={
                    "season_number": 1,
                    "name": "第 1 季",
                    "air_date": "2019-11-03",
                    "overview": "第一季简介",
                    "poster_path": "/hdm_s1.jpg",
                    "vote_average": 8.1,
                    "episodes": [{"episode_number": i} for i in range(1, 9)],
                },
            )
        if path.endswith("/movie/40404"):
            return httpx.Response(404, json={"status_message": "Not found"})
        if path.endswith("/movie/42900"):
            return httpx.Response(429, json={"status_message": "Rate limited"})
        if path.endswith("/movie/50400"):
            raise httpx.ReadTimeout("timed out")
        return httpx.Response(500)

    settings = Settings(tmdb_read_access_token="fake-tmdb-token-1234")
    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    provider = TmdbProvider(settings, client=client)
    try:
        candidates = await provider.search("星际穿越", media_type=SearchMediaType.ANY, limit=5)
        assert len(candidates) == 2  # person filtered out
        assert candidates[0].tmdb_id == 157336
        assert candidates[0].work_type == WorkType.MOVIE
        assert candidates[0].poster_proxy_url is not None and "/v1/images/proxy?url=" in candidates[0].poster_proxy_url
        assert candidates[1].work_type == WorkType.DOCUMENTARY

        found = await provider.find_by_imdb_id("tt0816692")
        assert found is not None
        assert found.tmdb_id == 157336
        assert found.media_type == MediaType.MOVIE

        tv = await provider.get_details(68507, MediaType.TV)
        assert tv.external_ids.imdb_id == "tt5607976"
        assert tv.external_ids.tvdb_id == "353615"
        assert [s.season_number for s in tv.seasons] == [0, 1]

        s1 = await provider.get_season_details(68507, 1)
        assert s1.season_number == 1
        assert s1.episode_count == 8
        assert s1.ratings and s1.ratings[0].season_number == 1

        with pytest.raises(ProviderNotFoundError):
            await provider.get_details(40404, MediaType.MOVIE)
        with pytest.raises(ProviderRateLimitError):
            await provider.get_details(42900, MediaType.MOVIE)
        with pytest.raises(ProviderTimeoutError):
            await provider.get_details(50400, MediaType.MOVIE)
    finally:
        await client.aclose()


@pytest.mark.asyncio
async def test_imdb_tsv_streaming_atomic_swap_and_failure_safety(tmp_path: Path) -> None:
    db = SQLiteDatabase(tmp_path / "metadata.db")
    await db.initialize()
    repo = ImdbRatingsRepository(db)

    payload_v1 = _make_gzip_tsv(
        [
            ("tt0816692", 8.7, 2250000),
            ("tt0111161", 9.3, 2980000),
            ("tt5607976", 7.8, 95000),
        ]
    )
    payload_tiny_invalid = _make_gzip_tsv([("tt0816692", 1.0, 1)])
    mode = {"step": "v1"}

    def handler(request: httpx.Request) -> httpx.Response:
        if mode["step"] == "v1":
            return httpx.Response(200, content=payload_v1, headers={"ETag": '"imdb-v1"'})
        if mode["step"] == "not_modified":
            assert request.headers.get("If-None-Match") == '"imdb-v1"'
            return httpx.Response(304)
        if mode["step"] == "too_small":
            return httpx.Response(200, content=payload_tiny_invalid)
        return httpx.Response(500)

    settings = Settings(
        sqlite_db_path=tmp_path / "metadata.db",
        imdb_min_valid_rows=3,
        imdb_auto_sync_on_startup=False,
    )
    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    syncer = ImdbTsvSyncer(settings, db, repo, client=client)
    try:
        # 1. Successful atomic sync
        r1 = await syncer.sync_once(force=True)
        assert r1.status == "completed"
        assert r1.rows_affected == 3

        interstellar = await repo.get_rating("tt0816692")
        assert interstellar is not None
        assert interstellar.score == 8.7
        assert interstellar.vote_count == 2250000

        batch = await repo.get_ratings_batch(["tt0816692", "tt0111161", "tt9999999"])
        assert set(batch.keys()) == {"tt0816692", "tt0111161"}

        # 2. Conditional 304 keeps data intact
        mode["step"] = "not_modified"
        r2 = await syncer.sync_once(force=False)
        assert r2.status == "completed"
        assert await repo.count_rows() == 3

        # 3. Failing / truncated TSV (< min_valid_rows) MUST NOT corrupt existing live table
        mode["step"] = "too_small"
        r3 = await syncer.sync_once(force=True)
        assert r3.status == "failed"
        assert await repo.count_rows() == 3
        still_good = await repo.get_rating("tt0816692")
        assert still_good is not None and still_good.score == 8.7
    finally:
        await client.aclose()
        await db.close()


@pytest.mark.asyncio
async def test_wikidata_seed_import_and_season_isolation(tmp_path: Path) -> None:
    seed_file = tmp_path / "wikidata_video_seed.tsv"
    seed_file.write_text(
        "\n".join(
            [
                "imdb_id\ttmdb_id\tmedia_type\tseason_number\tdouban_id\ttvdb_id\tsource\tconfidence",
                "tt0816692\t157336\tmovie\t-1\t1889243\t\twikidata_seed\t0.98",
                "tt5607976\t68507\ttv\t-1\t\t353615\twikidata_seed\t0.98",
                "tt5607976\t68507\ttv\t0\t9900000\t353615\twikidata_seed\t0.95",
                "tt5607976\t68507\ttv\t1\t26658644\t353615\twikidata_seed\t0.98",
                "tt5607976\t68507\ttv\t2\t30329936\t353615\twikidata_seed\t0.98",
            ]
        )
        + "\n",
        encoding="utf-8",
    )

    db = SQLiteDatabase(tmp_path / "metadata.db")
    await db.initialize()
    try:
        repo = IdMappingRepository(db)
        settings = Settings(sqlite_db_path=tmp_path / "metadata.db", wikidata_seed_path=seed_file)
        provider = WikidataMappingProvider(settings, db, repo)

        res = await provider.import_seed_file()
        assert res.status == "completed"
        assert res.rows_affected == 5

        # Whole work (None -> -1) must NOT return Season 0 Specials or Season 1 Douban ID!
        whole = await repo.find(imdb_id="tt5607976", season_number=None)
        assert len(whole) == 1
        assert whole[0].season_number == -1
        assert whole[0].douban_id is None

        # Season 0 Specials strictly isolated from whole work
        specials = await repo.find(imdb_id="tt5607976", season_number=0)
        assert len(specials) == 1
        assert specials[0].season_number == 0
        assert specials[0].douban_id == "9900000"

        # Season 1 and Season 2 strictly isolated
        s1 = await repo.find(tmdb_id=68507, media_type=MediaType.TV, season_number=1)
        assert len(s1) == 1 and s1[0].douban_id == "26658644"

        s2 = await repo.find(tmdb_id=68507, media_type=MediaType.TV, season_number=2)
        assert len(s2) == 1 and s2[0].douban_id == "30329936"

        # Reverse lookup by Douban season ID preserves season_number=1
        rev = await repo.find(douban_id="26658644")
        assert len(rev) == 1
        assert rev[0].imdb_id == "tt5607976"
        assert rev[0].season_number == 1

        seasons_map = await repo.find_seasons_for_work(tmdb_id=68507, media_type=MediaType.TV)
        assert seasons_map == {0: "9900000", 1: "26658644", 2: "30329936"}
    finally:
        await db.close()
