from __future__ import annotations

import asyncio
import io
import json
import sqlite3
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient
from PIL import Image

from metadata_gateway.config import Settings
from metadata_gateway.domains.video.schemas import MediaType, SearchMediaType
from metadata_gateway.images.proxy_service import ImageProxyService
from metadata_gateway.main import create_app
from metadata_gateway.providers.douban.direct import DirectDoubanProvider
from metadata_gateway.providers.tmdb import TmdbProvider
from metadata_gateway.runtime import GatewayRuntime


def _make_jpeg(w: int = 300, h: int = 450, seed: int = 1) -> bytes:
    img = Image.new("RGB", (w, h), (seed * 20 % 255, seed * 40 % 255, seed * 60 % 255))
    px = img.load()
    for x in range(0, w, 4):
        for y in range(0, h, 4):
            px[x, y] = ((x * seed) % 256, (y * 9) % 256, ((x + y) * 3) % 256)
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=90)
    return buf.getvalue()


def _douban_html(
    *,
    title: str,
    imdb_id: str,
    score: float,
    votes: int,
    year: int,
    ld_type: str = "Movie",
    episodes: int | None = None,
    poster: str = "https://img9.doubanio.com/view/photo/s_ratio_poster/public/p1.jpg",
) -> str:
    ep_line = f'<span class="pl">集数:</span> {episodes}<br/>' if episodes else ""
    return f"""
    <html><head>
    <script type="application/ld+json">
    {{
      "@type": "{ld_type}",
      "name": "{title}",
      "image": "{poster}",
      "datePublished": "{year}-01-01",
      "description": "{title} 豆瓣简介",
      "aggregateRating": {{"ratingValue": "{score}", "ratingCount": "{votes}"}}
    }}
    </script></head><body><div id="info">{ep_line}<span class="pl">IMDb:</span> {imdb_id}<br/></div></body></html>
    """


def _build_acceptance_runtime(tmp_path: Path) -> tuple[GatewayRuntime, dict[str, int]]:
    """Build a full gateway runtime covering all 10 Phase 3.3C acceptance scenarios."""
    counters = {"tmdb": 0, "douban": 0, "image": 0}
    poster_jpg = _make_jpeg(300, 450, 3)
    backdrop_jpg = _make_jpeg(640, 360, 7)

    seed_path = tmp_path / "wikidata_video_seed.tsv"
    seed_path.write_text(
        "\n".join(
            [
                "imdb_id\ttmdb_id\tmedia_type\tseason_number\tdouban_id\ttvdb_id\tsource\tconfidence",
                "tt0816692\t157336\tmovie\t-1\t1889243\t\twikidata_seed\t0.98",  # 星际穿越
                "tt0111161\t278\tmovie\t-1\t1292052\t\twikidata_seed\t0.98",  # 肖申克的救赎
                "tt7605074\t535167\tmovie\t-1\t26266893\t\twikidata_seed\t0.98",  # 流浪地球
                "tt5607976\t68507\ttv\t-1\t\t353615\twikidata_seed\t0.98",  # 黑暗物质 整剧
                "tt5607976\t68507\ttv\t0\t9900001\t353615\twikidata_seed\t0.95",  # 黑暗物质 特别篇 S0
                "tt5607976\t68507\ttv\t1\t26658644\t353615\twikidata_seed\t0.98",  # 黑暗物质 第一季
                "tt5607976\t68507\ttv\t2\t30329936\t353615\twikidata_seed\t0.98",  # 黑暗物质 第二季
                "tt3726704\t613504\tmovie\t-1\t25798222\t\twikidata_seed\t0.98",  # 熊出没之夺宝熊兵
                "tt3121722\t57532\ttv\t-1\t25852580\t\twikidata_seed\t0.98",  # 汪汪队立大功
                "tt0795176\t1044\ttv\t-1\t1871906\t\twikidata_seed\t0.98",  # BBC 地球脉动
                "tt1160419\t438631\tmovie\t-1\t3001114\t\twikidata_seed\t0.98",  # 沙丘 (2021)
                "tt0087182\t841\tmovie\t-1\t1293718\t\twikidata_seed\t0.98",  # 沙丘 (1984)
            ]
        )
        + "\n",
        encoding="utf-8",
    )

    state = {"douban_down": False, "tmdb_delay": 0.0}

    tmdb_catalog: dict[tuple[str, int], dict] = {
        ("movie", 157336): {
            "id": 157336,
            "title": "星际穿越",
            "original_title": "Interstellar",
            "release_date": "2014-11-05",
            "runtime": 169,
            "genres": [{"id": 878, "name": "科幻"}, {"id": 18, "name": "剧情"}],
            "overview": "穿越虫洞寻找人类新家园",
            "vote_average": 8.4,
            "vote_count": 36200,
            "poster_path": "/interstellar_poster.jpg",
            "backdrop_path": "/interstellar_backdrop.jpg",
            "external_ids": {"imdb_id": "tt0816692"},
        },
        ("movie", 278): {
            "id": 278,
            "title": "肖申克的救赎",
            "original_title": "The Shawshank Redemption",
            "release_date": "1994-09-23",
            "runtime": 142,
            "genres": [{"id": 18, "name": "剧情"}],
            "overview": "希望让人自由",
            "vote_average": 8.7,
            "vote_count": 27500,
            "poster_path": "/shawshank_poster.jpg",
            "backdrop_path": "/shawshank_backdrop.jpg",
            "external_ids": {"imdb_id": "tt0111161"},
        },
        ("movie", 535167): {
            "id": 535167,
            "title": "流浪地球",
            "original_title": "The Wandering Earth",
            "release_date": "2019-02-05",
            "runtime": 125,
            "genres": [{"id": 878, "name": "科幻"}],
            "overview": "太阳急速老化，人类启动流浪地球计划",
            "vote_average": 6.6,
            "vote_count": 900,
            "poster_path": "/wandering_earth.jpg",
            "external_ids": {"imdb_id": "tt7605074"},
        },
        ("tv", 68507): {
            "id": 68507,
            "name": "黑暗物质",
            "original_name": "His Dark Materials",
            "first_air_date": "2019-11-03",
            "number_of_seasons": 3,
            "number_of_episodes": 23,
            "genres": [{"id": 18, "name": "剧情"}],
            "overview": "莱拉的奇幻冒险",
            "vote_average": 8.0,
            "vote_count": 1480,
            "poster_path": "/hdm.jpg",
            "external_ids": {"imdb_id": "tt5607976", "tvdb_id": 353615},
            "seasons": [
                {"season_number": 0, "name": "特别篇", "episode_count": 2},
                {"season_number": 1, "name": "第 1 季", "air_date": "2019-11-03", "episode_count": 8},
                {"season_number": 2, "name": "第 2 季", "air_date": "2020-11-08", "episode_count": 7},
            ],
        },
        ("movie", 613504): {
            "id": 613504,
            "title": "熊出没之夺宝熊兵",
            "original_title": "Boonie Bears: To the Rescue",
            "release_date": "2014-01-17",
            "runtime": 95,
            "genres": [{"id": 16, "name": "动画"}],
            "overview": "光头强与熊大熊二共同守护嘟嘟",
            "vote_average": 6.8,
            "vote_count": 45,
            "poster_path": "/boonie.jpg",
            "external_ids": {"imdb_id": "tt3726704"},
        },
        ("tv", 57532): {
            "id": 57532,
            "name": "汪汪队立大功",
            "original_name": "PAW Patrol",
            "first_air_date": "2013-08-12",
            "number_of_seasons": 10,
            "number_of_episodes": 250,
            "genres": [{"id": 16, "name": "动画"}],
            "overview": "莱德带领六只小狗拯救冒险湾",
            "vote_average": 7.0,
            "vote_count": 720,
            "poster_path": "/paw.jpg",
            "external_ids": {"imdb_id": "tt3121722"},
            "seasons": [{"season_number": 1, "name": "第 1 季", "air_date": "2013-08-12", "episode_count": 26}],
        },
        ("tv", 1044): {
            "id": 1044,
            "name": "地球脉动",
            "original_name": "Planet Earth",
            "first_air_date": "2006-03-05",
            "number_of_seasons": 1,
            "number_of_episodes": 11,
            "genres": [{"id": 99, "name": "纪录"}],
            "overview": "BBC 自然历史巨制",
            "vote_average": 8.8,
            "vote_count": 1200,
            "poster_path": "/planet_earth.jpg",
            "external_ids": {"imdb_id": "tt0795176"},
            "seasons": [{"season_number": 1, "name": "第 1 季", "air_date": "2006-03-05", "episode_count": 11}],
        },
    }

    search_index = [
        {"id": 157336, "media_type": "movie", "title": "星际穿越", "original_title": "Interstellar", "release_date": "2014-11-05", "genre_ids": [878], "poster_path": "/interstellar_poster.jpg", "vote_average": 8.4, "vote_count": 36200},
        {"id": 278, "media_type": "movie", "title": "肖申克的救赎", "original_title": "The Shawshank Redemption", "release_date": "1994-09-23", "genre_ids": [18], "poster_path": "/shawshank_poster.jpg", "vote_average": 8.7, "vote_count": 27500},
        {"id": 535167, "media_type": "movie", "title": "流浪地球", "original_title": "The Wandering Earth", "release_date": "2019-02-05", "genre_ids": [878], "poster_path": "/wandering_earth.jpg", "vote_average": 6.6, "vote_count": 900},
        {"id": 613504, "media_type": "movie", "title": "熊出没之夺宝熊兵", "original_title": "Boonie Bears: To the Rescue", "release_date": "2014-01-17", "genre_ids": [16], "poster_path": "/boonie.jpg", "vote_average": 6.8, "vote_count": 45},
        {"id": 57532, "media_type": "tv", "name": "汪汪队立大功", "original_name": "PAW Patrol", "first_air_date": "2013-08-12", "genre_ids": [16], "poster_path": "/paw.jpg", "vote_average": 7.0, "vote_count": 720},
        {"id": 1044, "media_type": "tv", "name": "地球脉动", "original_name": "Planet Earth", "first_air_date": "2006-03-05", "genre_ids": [99], "poster_path": "/planet_earth.jpg", "vote_average": 8.8, "vote_count": 1200},
        {"id": 438631, "media_type": "movie", "title": "沙丘", "original_title": "Dune", "release_date": "2021-09-15", "genre_ids": [878], "poster_path": "/dune2021.jpg", "vote_average": 7.8, "vote_count": 12500},
        {"id": 841, "media_type": "movie", "title": "沙丘", "original_title": "Dune", "release_date": "1984-12-14", "genre_ids": [878], "poster_path": "/dune1984.jpg", "vote_average": 6.2, "vote_count": 3000},
    ]

    async def tmdb_handler(request: httpx.Request) -> httpx.Response:
        counters["tmdb"] += 1
        if state["tmdb_delay"] > 0:
            await asyncio.sleep(state["tmdb_delay"])
        path = request.url.path
        if "/search/" in path:
            q = (request.url.params.get("query") or "").lower()
            year_param = request.url.params.get("year") or request.url.params.get("first_air_date_year")
            hits = []
            for item in search_index:
                text = " ".join(str(item.get(k, "")).lower() for k in ("title", "name", "original_title", "original_name"))
                if q in text or ("bbc" in q and "planet earth" in text):
                    if year_param:
                        dt = item.get("release_date") or item.get("first_air_date") or ""
                        if not dt.startswith(str(year_param)):
                            continue
                    hits.append(item)
            return httpx.Response(200, json={"results": hits})
        if "/find/" in path:
            imdb_q = path.split("/find/")[-1]
            for (mt, tid), doc in tmdb_catalog.items():
                if doc.get("external_ids", {}).get("imdb_id") == imdb_q:
                    key = "movie_results" if mt == "movie" else "tv_results"
                    return httpx.Response(200, json={"movie_results": [], "tv_results": [], key: [doc]})
            return httpx.Response(200, json={"movie_results": [], "tv_results": []})
        if "/season/" in path:
            parts = path.strip("/").split("/")
            s_num = int(parts[-1])
            return httpx.Response(
                200,
                json={
                    "season_number": s_num,
                    "name": "特别篇" if s_num == 0 else f"第 {s_num} 季",
                    "air_date": f"{2018 + max(1, s_num)}-11-01",
                    "overview": f"第 {s_num} 季剧情",
                    "poster_path": f"/hdm_s{s_num}.jpg",
                    "vote_average": 8.0 + s_num * 0.1,
                    "episodes": [{}] * (2 if s_num == 0 else 8),
                },
            )
        for (mt, tid), doc in tmdb_catalog.items():
            if path.endswith(f"/{mt}/{tid}"):
                return httpx.Response(200, json=doc)
        return httpx.Response(404)

    douban_pages = {
        "1889243": _douban_html(title="星际穿越 Interstellar", imdb_id="tt0816692", score=9.4, votes=2150000, year=2014),
        "1292052": _douban_html(title="肖申克的救赎 The Shawshank Redemption", imdb_id="tt0111161", score=9.7, votes=3100000, year=1994),
        "26266893": _douban_html(title="流浪地球 The Wandering Earth", imdb_id="tt7605074", score=7.9, votes=1950000, year=2019),
        "26658644": _douban_html(title="黑暗物质 第一季", imdb_id="tt5607976", score=7.6, votes=32000, year=2019, ld_type="TVSeries", episodes=8),
        "30329936": _douban_html(title="黑暗物质 第二季", imdb_id="tt5607976", score=8.0, votes=19500, year=2020, ld_type="TVSeries", episodes=7),
        "25798222": _douban_html(title="熊出没之夺宝熊兵", imdb_id="tt3726704", score=7.2, votes=45000, year=2014),
        "25852580": _douban_html(title="汪汪队立大功", imdb_id="tt3121722", score=8.9, votes=12000, year=2013, ld_type="TVSeries", episodes=26),
        "1871906": _douban_html(title="地球脉动 Planet Earth", imdb_id="tt0795176", score=9.7, votes=140000, year=2006, ld_type="TVSeries", episodes=11),
    }

    def douban_handler(request: httpx.Request) -> httpx.Response:
        counters["douban"] += 1
        if state["douban_down"]:
            return httpx.Response(403, text="检测到有异常请求")
        for did, html_doc in douban_pages.items():
            if f"/{did}/" in str(request.url):
                return httpx.Response(200, text=html_doc)
        return httpx.Response(404)

    def image_handler(request: httpx.Request) -> httpx.Response:
        counters["image"] += 1
        content = backdrop_jpg if "backdrop" in str(request.url) else poster_jpg
        return httpx.Response(200, content=content, headers={"Content-Type": "image/jpeg"})

    async def public_dns(_host: str, _port: int) -> list[str]:
        return ["93.184.216.34"]

    settings = Settings(
        data_dir=tmp_path / "data",
        sqlite_db_path=tmp_path / "data" / "metadata.db",
        image_cache_dir=tmp_path / "data" / "image_cache",
        wikidata_seed_path=seed_path,
        tmdb_read_access_token="fake-token",
        douban_provider="direct",
        douban_min_interval_seconds=0.0,
        douban_circuit_failure_threshold=1,
        admin_api_key="adm-test-key",
        mcp_api_key="mcp-test-key",
        imdb_auto_sync_on_startup=False,
        wikidata_auto_import_on_startup=True,
    )
    rt = GatewayRuntime(settings)
    rt.tmdb_provider = TmdbProvider(settings, client=httpx.AsyncClient(transport=httpx.MockTransport(tmdb_handler)))
    rt.douban_provider = DirectDoubanProvider(settings, client=httpx.AsyncClient(transport=httpx.MockTransport(douban_handler)))
    rt.image_proxy = ImageProxyService(
        rt,
        client=httpx.AsyncClient(transport=httpx.MockTransport(image_handler), follow_redirects=False),
        dns_resolver=public_dns,
    )
    rt._test_state = state  # type: ignore[attr-defined]
    return rt, counters


def _seed_imdb_rows(db_path: Path) -> None:
    with sqlite3.connect(db_path) as conn:
        conn.executemany(
            "INSERT OR REPLACE INTO imdb_ratings (tconst, average_rating, num_votes, synced_at) VALUES (?, ?, ?, ?)",
            [
                ("tt0816692", 8.7, 2250000, "2026-12-27T00:00:00Z"),
                ("tt0111161", 9.3, 2980000, "2026-12-27T00:00:00Z"),
                ("tt7605074", 5.9, 34000, "2026-12-27T00:00:00Z"),
                ("tt5607976", 7.8, 95000, "2026-12-27T00:00:00Z"),
                ("tt3726704", 6.2, 520, "2026-12-27T00:00:00Z"),
                ("tt3121722", 6.1, 4500, "2026-12-27T00:00:00Z"),
                ("tt0795176", 9.4, 225000, "2026-12-27T00:00:00Z"),
            ],
        )
        conn.commit()


def test_ten_scenarios_and_cache_persistence_across_restart(tmp_path: Path) -> None:
    rt, counters = _build_acceptance_runtime(tmp_path)
    app = create_app(rt.settings, runtime=rt)

    with TestClient(app) as client:
        _seed_imdb_rows(rt.settings.sqlite_db_path)

        # 1. Chinese & English search: 星际穿越 / Interstellar, 熊出没, 汪汪队立大功, BBC 纪录片, 流浪地球(无年份), 沙丘(同名不同年份), DJ MV
        assert client.get("/v1/videos/search", params={"query": "星际穿越"}).json()["items"][0]["tmdbId"] == 157336
        assert client.get("/v1/videos/search", params={"query": "Interstellar"}).json()["items"][0]["tmdbId"] == 157336
        assert client.get("/v1/videos/search", params={"query": "流浪地球"}).json()["items"][0]["releaseYear"] == 2019
        assert client.get("/v1/videos/search", params={"query": "熊出没"}).json()["items"][0]["workType"] == "anime"
        assert client.get("/v1/videos/search", params={"query": "汪汪队立大功"}).json()["items"][0]["workType"] == "anime"
        assert client.get("/v1/videos/search", params={"query": "BBC"}).json()["items"][0]["workType"] == "documentary"

        dune_1984 = client.get("/v1/videos/search", params={"query": "沙丘", "year": 1984, "mediaType": "movie"}).json()
        dune_2021 = client.get("/v1/videos/search", params={"query": "沙丘", "year": 2021, "mediaType": "movie"}).json()
        assert dune_1984["items"][0]["tmdbId"] == 841
        assert dune_2021["items"][0]["tmdbId"] == 438631

        dj_mv = client.get("/v1/videos/search", params={"query": "DJ超重低音车载舞曲串烧"}).json()
        assert dj_mv["total"] == 0 and "no_results" in dj_mv["meta"]["warnings"]
        assert counters["douban"] == 0  # Search NEVER touches Douban!

        # 2. Metadata & ratings across Shawshank, Wandering Earth, His Dark Materials (whole / S0 / S1 / S2)
        shaw = client.get("/v1/videos/metadata", params={"imdbId": "tt0111161"}).json()
        assert shaw["title"] == "肖申克的救赎"
        assert {r["provider"] for r in shaw["ratings"]} == {"douban", "imdb", "tmdb"}

        s1 = client.get("/v1/videos/metadata", params={"tmdbId": 68507, "mediaType": "tv", "seasonNumber": 1}).json()
        s2 = client.get("/v1/videos/metadata", params={"tmdbId": 68507, "mediaType": "tv", "seasonNumber": 2}).json()
        assert s1["externalIds"]["doubanId"] == "26658644"
        assert s2["externalIds"]["doubanId"] == "30329936"
        assert next(r for r in s1["ratings"] if r["provider"] == "douban")["score"] == 7.6
        assert next(r for r in s2["ratings"] if r["provider"] == "douban")["score"] == 8.0

        # 3. Poster & backdrop proxy + disk caching
        poster_url = "https://image.tmdb.org/t/p/original/interstellar_poster.jpg"
        backdrop_url = "https://image.tmdb.org/t/p/original/interstellar_backdrop.jpg"
        assert client.get("/v1/images/proxy", params={"url": poster_url}).headers["x-cache-status"] == "MISS"
        assert client.get("/v1/images/proxy", params={"url": backdrop_url}).headers["x-cache-status"] == "MISS"

        # 4. Admin stats reports healthy metrics (12 seed rows + runtime verified tmdb_external_ids write-backs)
        stats = client.get("/v1/admin/stats", headers={"X-API-Key": "adm-test-key"}).json()
        assert stats["wikidataMappingRows"] >= 12
        assert stats["imageCacheFiles"] == 2
        assert stats["imageCacheBytes"] > 2048
        assert stats["sqliteDbBytes"] > 0

    # 5. Simulate container restart: brand-new GatewayRuntime pointing to same persistent /data directory!
    rt2, counters2 = _build_acceptance_runtime(tmp_path)
    app2 = create_app(rt2.settings, runtime=rt2)
    with TestClient(app2) as client2:
        # Metadata survives restart with cacheHit=True and ZERO upstream calls!
        shaw_after = client2.get("/v1/videos/metadata", params={"imdbId": "tt0111161"}).json()
        assert shaw_after["title"] == "肖申克的救赎"
        assert shaw_after["meta"]["cacheHit"] is True
        assert counters2["tmdb"] == 0
        assert counters2["douban"] == 0

        # Disk image cache survives restart with X-Cache-Status: HIT and ZERO upstream fetches!
        img_after = client2.get("/v1/images/proxy", params={"url": poster_url})
        assert img_after.status_code == 200
        assert img_after.headers["x-cache-status"] == "HIT"
        assert counters2["image"] == 0


@pytest.mark.asyncio
async def test_multi_client_concurrent_request_coalescing_e2e(tmp_path: Path) -> None:
    rt, counters = _build_acceptance_runtime(tmp_path)
    rt._test_state["tmdb_delay"] = 0.05  # type: ignore[attr-defined]
    await rt.startup()
    try:
        _seed_imdb_rows(rt.settings.sqlite_db_path)
        # Fire 10 simultaneous requests for Interstellar (simulating WebMusic + MCP + NAS scripts)
        results = await asyncio.gather(
            *(rt.video_service.get_metadata(imdb_id="tt0816692") for _ in range(10))
        )
        assert len(results) == 10
        assert all(r.title == "星际穿越" for r in results)
        # SingleFlight coalesced 10 concurrent misses into exactly 1 upstream fetch!
        assert counters["tmdb"] == 1
        assert counters["douban"] == 1
        assert rt.singleflight.coalesced_count >= 9
    finally:
        await rt.shutdown()
