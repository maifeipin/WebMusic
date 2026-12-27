from __future__ import annotations

import sqlite3
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from metadata_gateway.config import Settings
from metadata_gateway.domains.video.schemas import MediaType
from metadata_gateway.main import create_app
from metadata_gateway.providers.douban.direct import DirectDoubanProvider, parse_douban_subject_html
from metadata_gateway.providers.douban.disabled import DisabledDoubanProvider
from metadata_gateway.providers.douban.ptgen import PtGenDoubanProvider
from metadata_gateway.providers.tmdb import TmdbProvider
from metadata_gateway.runtime import GatewayRuntime

SAMPLE_DOUBAN_HTML_MOVIE = """
<html><head>
<script type="application/ld+json">
{
  "@type": "Movie",
  "name": "星际穿越 Interstellar",
  "image": "https://img9.doubanio.com/view/photo/s_ratio_poster/public/p2614988097.jpg",
  "datePublished": "2014-11-12",
  "director": [{"name": "克里斯托弗·诺兰"}],
  "actor": [{"name": "马修·麦康纳"}, {"name": "安妮·海瑟薇"}],
  "genre": ["剧情", "科幻", "冒险"],
  "description": "近未来的地球黄沙遍野，人类穿越虫洞寻找新家园。",
  "aggregateRating": {"ratingValue": "9.4", "ratingCount": "2150000"}
}
</script>
</head><body>
<div id="info">
<span class="pl">制片国家/地区:</span> 美国 / 英国<br/>
<span class="pl">IMDb:</span> tt0816692<br/>
</div>
</body></html>
"""

SAMPLE_DOUBAN_HTML_SEASON1 = """
<html><head>
<script type="application/ld+json">
{
  "@type": "TVSeries",
  "name": "黑暗物质 第一季 His Dark Materials Season 1",
  "image": "https://img1.doubanio.com/view/photo/s_ratio_poster/public/p2572000001.jpg",
  "datePublished": "2019-11-03",
  "genre": ["剧情", "奇幻"],
  "description": "第一季豆瓣简介。",
  "aggregateRating": {"ratingValue": "7.6", "ratingCount": "32000"}
}
</script>
</head><body>
<div id="info">
<span class="pl">集数:</span> 8<br/>
<span class="pl">IMDb:</span> tt5607976<br/>
</div>
</body></html>
"""

SAMPLE_DOUBAN_HTML_SEASON2 = """
<html><head>
<script type="application/ld+json">
{
  "@type": "TVSeries",
  "name": "黑暗物质 第二季 His Dark Materials Season 2",
  "datePublished": "2020-11-08",
  "description": "第二季豆瓣简介。",
  "aggregateRating": {"ratingValue": "8.0", "ratingCount": "19500"}
}
</script>
</head><body>
<div id="info">
<span class="pl">集数:</span> 7<br/>
<span class="pl">IMDb:</span> tt5607976<br/>
</div>
</body></html>
"""


def test_parse_douban_html_movie_and_season() -> None:
    movie = parse_douban_subject_html("1889243", SAMPLE_DOUBAN_HTML_MOVIE)
    assert movie.title == "星际穿越"
    assert movie.original_title == "Interstellar"
    assert movie.imdb_id == "tt0816692"
    assert movie.score == 9.4
    assert movie.vote_count == 2150000
    assert movie.countries == ["美国", "英国"]

    s1 = parse_douban_subject_html("26658644", SAMPLE_DOUBAN_HTML_SEASON1)
    assert s1.score == 7.6
    assert s1.episode_count == 8
    assert s1.media_type_hint == "tv"


@pytest.mark.asyncio
async def test_douban_providers_circuit_breaker_ptgen_and_disabled() -> None:
    # 1. Disabled
    disabled = DisabledDoubanProvider()
    assert disabled.enabled is False
    assert disabled.circuit_open is False

    # 2. Direct provider trips circuit breaker on repeated 403/captcha without bypassing
    calls = {"n": 0}

    def blocked_handler(_req: httpx.Request) -> httpx.Response:
        calls["n"] += 1
        return httpx.Response(403, text="检测到有异常请求")

    settings = Settings(
        douban_provider="direct",
        douban_min_interval_seconds=0.0,
        douban_circuit_failure_threshold=2,
        douban_circuit_cooldown_seconds=300,
    )
    client = httpx.AsyncClient(transport=httpx.MockTransport(blocked_handler))
    direct = DirectDoubanProvider(settings, client=client)
    try:
        for _ in range(2):
            with pytest.raises(Exception):
                await direct.get_subject("1889243")
        assert direct.circuit_open is True
        # 3rd call must short-circuit immediately without hitting HTTP
        with pytest.raises(Exception) as exc_info:
            await direct.get_subject("1889243")
        assert "circuit breaker" in str(exc_info.value).lower()
        assert calls["n"] == 2
    finally:
        await client.aclose()

    # 3. PT-Gen provider parses JSON
    def ptgen_handler(_req: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            json={
                "success": True,
                "chinese_title": "肖申克的救赎",
                "foreign_title": "The Shawshank Redemption",
                "year": "1994",
                "imdb_id": "tt0111161",
                "douban_rating_average": "9.7",
                "douban_votes": "3100000",
                "introduction": "希望让人自由。",
            },
        )

    pt_settings = Settings(
        douban_provider="ptgen",
        douban_ptgen_base_url="http://ptgen.local:8096",
        douban_min_interval_seconds=0.0,
    )
    pt_client = httpx.AsyncClient(transport=httpx.MockTransport(ptgen_handler))
    ptgen = PtGenDoubanProvider(pt_settings, client=pt_client)
    try:
        subj = await ptgen.get_subject("1292052")
        assert subj.title == "肖申克的救赎"
        assert subj.score == 9.7
        assert subj.vote_count == 3100000
        assert subj.imdb_id == "tt0111161"
    finally:
        await pt_client.aclose()


def _build_full_test_runtime(tmp_path: Path, *, douban_mode: str = "ok", tmdb_mode: str = "ok") -> tuple[GatewayRuntime, dict[str, int]]:
    counters = {"tmdb_calls": 0, "douban_calls": 0}
    seed_file = tmp_path / "wikidata_video_seed.tsv"
    seed_file.write_text(
        "\n".join(
            [
                "imdb_id\ttmdb_id\tmedia_type\tseason_number\tdouban_id\ttvdb_id\tsource\tconfidence",
                "tt0816692\t157336\tmovie\t-1\t1889243\t\twikidata_seed\t0.98",
                "tt5607976\t68507\ttv\t-1\t\t353615\twikidata_seed\t0.98",
                "tt5607976\t68507\ttv\t1\t26658644\t353615\twikidata_seed\t0.98",
                "tt5607976\t68507\ttv\t2\t30329936\t353615\twikidata_seed\t0.98",
            ]
        )
        + "\n",
        encoding="utf-8",
    )

    state = {"douban_mode": douban_mode, "tmdb_mode": tmdb_mode}

    def tmdb_handler(request: httpx.Request) -> httpx.Response:
        counters["tmdb_calls"] += 1
        if state["tmdb_mode"] == "timeout":
            raise httpx.ReadTimeout("tmdb timeout")
        path = request.url.path
        if path.endswith("/search/movie") or path.endswith("/search/multi"):
            q = request.url.params.get("query", "")
            if "DJ" in q:
                return httpx.Response(200, json={"results": []})
            return httpx.Response(
                200,
                json={
                    "results": [
                        {
                            "id": 157336,
                            "media_type": "movie",
                            "title": "星际穿越",
                            "original_title": "Interstellar",
                            "release_date": "2014-11-05",
                            "genre_ids": [12, 18, 878],
                            "poster_path": "/interstellar.jpg",
                            "vote_average": 8.4,
                            "vote_count": 36200,
                        }
                    ]
                },
            )
        if path.endswith("/find/tt0816692"):
            return httpx.Response(200, json={"movie_results": [{"id": 157336, "title": "星际穿越"}], "tv_results": []})
        if path.endswith("/find/tt99999999"):
            return httpx.Response(200, json={"movie_results": [], "tv_results": []})
        if path.endswith("/movie/157336"):
            return httpx.Response(
                200,
                json={
                    "id": 157336,
                    "title": "星际穿越",
                    "original_title": "Interstellar",
                    "release_date": "2014-11-05",
                    "runtime": 169,
                    "genres": [{"id": 878, "name": "科幻"}],
                    "production_countries": [{"iso_3166_1": "US"}],
                    "original_language": "en",
                    "overview": "TMDB 剧情简介",
                    "vote_average": 8.4,
                    "vote_count": 36200,
                    "poster_path": "/interstellar.jpg",
                    "backdrop_path": "/interstellar_bg.jpg",
                    "external_ids": {"imdb_id": "tt0816692"},
                    "credits": {"crew": [{"job": "Director", "name": "Christopher Nolan"}], "cast": [{"name": "Matthew McConaughey"}]},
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
                    "number_of_seasons": 3,
                    "number_of_episodes": 23,
                    "genres": [{"id": 18, "name": "剧情"}],
                    "overview": "整剧简介",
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
            )
        if path.endswith("/tv/68507/season/1"):
            return httpx.Response(
                200,
                json={"season_number": 1, "name": "第 1 季", "air_date": "2019-11-03", "overview": "S1", "vote_average": 8.1, "episodes": [{}] * 8},
            )
        if path.endswith("/tv/68507/season/2"):
            return httpx.Response(
                200,
                json={"season_number": 2, "name": "第 2 季", "air_date": "2020-11-08", "overview": "S2", "vote_average": 8.2, "episodes": [{}] * 7},
            )
        return httpx.Response(404)

    def douban_handler(request: httpx.Request) -> httpx.Response:
        counters["douban_calls"] += 1
        if state["douban_mode"] == "blocked":
            return httpx.Response(403, text="检测到有异常请求")
        if "/1889243/" in str(request.url):
            return httpx.Response(200, text=SAMPLE_DOUBAN_HTML_MOVIE)
        if "/26658644/" in str(request.url):
            return httpx.Response(200, text=SAMPLE_DOUBAN_HTML_SEASON1)
        if "/30329936/" in str(request.url):
            return httpx.Response(200, text=SAMPLE_DOUBAN_HTML_SEASON2)
        return httpx.Response(404)

    settings = Settings(
        data_dir=tmp_path / "data",
        sqlite_db_path=tmp_path / "data" / "metadata.db",
        image_cache_dir=tmp_path / "data" / "image_cache",
        wikidata_seed_path=seed_file,
        tmdb_read_access_token="fake-tmdb-token",
        douban_provider="direct",
        douban_min_interval_seconds=0.0,
        douban_circuit_failure_threshold=1,
        imdb_auto_sync_on_startup=False,
        wikidata_auto_import_on_startup=True,
    )
    rt = GatewayRuntime(settings)
    rt.tmdb_provider = TmdbProvider(settings, client=httpx.AsyncClient(transport=httpx.MockTransport(tmdb_handler)))
    rt.douban_provider = DirectDoubanProvider(settings, client=httpx.AsyncClient(transport=httpx.MockTransport(douban_handler)))
    rt._test_state = state  # type: ignore[attr-defined]
    return rt, counters


def test_end_to_end_search_resolve_metadata_seasons_ratings_and_degradation(tmp_path: Path) -> None:
    rt, counters = _build_full_test_runtime(tmp_path)
    app = create_app(rt.settings, runtime=rt)

    with TestClient(app) as client:
        # Seed local IMDb table directly via SQLite WAL (safe across connections)
        with sqlite3.connect(rt.settings.sqlite_db_path) as conn:
            conn.executemany(
                "INSERT INTO imdb_ratings (tconst, average_rating, num_votes, synced_at) VALUES (?, ?, ?, ?)",
                [
                    ("tt0816692", 8.7, 2250000, "2026-12-27T00:00:00Z"),
                    ("tt5607976", 7.8, 95000, "2026-12-27T00:00:00Z"),
                ],
            )
            conn.commit()

        # 1. Search MUST NOT call Douban, and enriches local Wikidata + IMDb
        s_resp = client.get("/v1/videos/search", params={"query": "星际穿越", "mediaType": "movie"})
        assert s_resp.status_code == 200
        s_body = s_resp.json()
        assert s_body["total"] == 1
        assert s_body["items"][0]["imdbId"] == "tt0816692"
        assert s_body["items"][0]["doubanId"] == "1889243"
        assert any(r["provider"] == "imdb" and r["score"] == 8.7 for r in s_body["items"][0]["ratings"])
        assert counters["douban_calls"] == 0

        # Unrecognized DJ MV returns 200 empty list + no_results warning
        dj_resp = client.get("/v1/videos/search", params={"query": "DJ超重低音车载串烧"})
        assert dj_resp.status_code == 200
        assert dj_resp.json()["total"] == 0
        assert "no_results" in dj_resp.json()["meta"]["warnings"]

        # 2. Missing mediaType with tmdbId -> 400 INVALID_PARAMETER
        bad_tmdb = client.get("/v1/videos/metadata", params={"tmdbId": 157336})
        assert bad_tmdb.status_code == 400
        assert bad_tmdb.json()["error"]["code"] == "INVALID_PARAMETER"

        # 3. Full movie metadata -> TMDB + IMDb local + Douban (all 3 ratings!)
        m_resp = client.get("/v1/videos/metadata", params={"imdbId": "tt0816692"})
        assert m_resp.status_code == 200
        m_body = m_resp.json()
        assert m_body["title"] == "星际穿越"
        assert m_body["meta"]["degraded"] is False
        assert {r["provider"] for r in m_body["ratings"]} == {"douban", "imdb", "tmdb"}
        assert counters["douban_calls"] == 1

        # Second call hits cache (no extra upstream calls)
        prev_tmdb = counters["tmdb_calls"]
        m_cached = client.get("/v1/videos/metadata", params={"imdbId": "tt0816692"})
        assert m_cached.status_code == 200
        assert m_cached.json()["meta"]["cacheHit"] is True
        assert counters["tmdb_calls"] == prev_tmdb

        # 4. Stale-safe non-overwrite: force refresh while TMDB times out -> preserves valid cached data!
        rt._test_state["tmdb_mode"] = "timeout"  # type: ignore[attr-defined]
        rt._test_state["douban_mode"] = "blocked"  # type: ignore[attr-defined]
        m_stale = client.get("/v1/videos/metadata", params={"imdbId": "tt0816692", "refresh": True})
        assert m_stale.status_code == 200
        stale_body = m_stale.json()
        assert stale_body["title"] == "星际穿越"
        assert stale_body["meta"]["stale"] is True
        assert stale_body["meta"]["degraded"] is True

        # Restore upstreams and test TV whole series vs Season 1 vs Season 2 isolation!
        rt._test_state["tmdb_mode"] = "ok"  # type: ignore[attr-defined]
        rt._test_state["douban_mode"] = "ok"  # type: ignore[attr-defined]
        rt.douban_provider._breaker.reset()  # type: ignore[attr-defined]

        tv_whole = client.get("/v1/videos/metadata", params={"tmdbId": 68507, "mediaType": "tv"})
        assert tv_whole.status_code == 200
        tv_body = tv_whole.json()
        assert tv_body["seasonNumber"] is None
        assert any(s["seasonNumber"] == 0 for s in tv_body["seasons"])
        s1_summary = next(s for s in tv_body["seasons"] if s["seasonNumber"] == 1)
        s2_summary = next(s for s in tv_body["seasons"] if s["seasonNumber"] == 2)
        assert s1_summary["doubanId"] == "26658644"
        assert s2_summary["doubanId"] == "30329936"

        tv_s1 = client.get("/v1/videos/metadata", params={"tmdbId": 68507, "mediaType": "tv", "seasonNumber": 1})
        assert tv_s1.status_code == 200
        s1_body = tv_s1.json()
        assert s1_body["seasonNumber"] == 1
        assert s1_body["externalIds"]["doubanId"] == "26658644"
        assert any(r["provider"] == "douban" and r["score"] == 7.6 and r["seasonNumber"] == 1 for r in s1_body["ratings"])

        tv_s2 = client.get("/v1/videos/metadata", params={"tmdbId": 68507, "mediaType": "tv", "seasonNumber": 2})
        assert tv_s2.status_code == 200
        s2_body = tv_s2.json()
        assert s2_body["seasonNumber"] == 2
        assert s2_body["externalIds"]["doubanId"] == "30329936"
        assert any(r["provider"] == "douban" and r["score"] == 8.0 and r["seasonNumber"] == 2 for r in s2_body["ratings"])

        # 5. Independent ID resolve endpoint
        r_resp = client.get("/v1/videos/resolve", params={"imdbId": "tt0816692"})
        assert r_resp.status_code == 200
        assert r_resp.json()["found"] is True
        assert r_resp.json()["externalIds"]["doubanId"] == "1889243"

        # 6. Batch ratings endpoint
        b_resp = client.post(
            "/v1/videos/ratings/batch",
            json={
                "items": [
                    {"key": "w1", "imdbId": "tt0816692", "tmdbId": 157336, "mediaType": "movie"},
                    {"key": "w2s1", "tmdbId": 68507, "mediaType": "tv", "seasonNumber": 1},
                    {"key": "w2s2", "tmdbId": 68507, "mediaType": "tv", "seasonNumber": 2},
                ]
            },
        )
        assert b_resp.status_code == 200
        b_items = {it["key"]: it for it in b_resp.json()["items"]}
        assert any(r["provider"] == "douban" and r["score"] == 9.4 for r in b_items["w1"]["ratings"])
        assert any(r["provider"] == "douban" and r["score"] == 7.6 and r["seasonNumber"] == 1 for r in b_items["w2s1"]["ratings"])
        assert any(r["provider"] == "douban" and r["score"] == 8.0 and r["seasonNumber"] == 2 for r in b_items["w2s2"]["ratings"])

        # 7. Not found -> 404
        nf = client.get("/v1/videos/metadata", params={"imdbId": "tt99999999"})
        assert nf.status_code == 404
        assert nf.json()["error"]["code"] == "NOT_FOUND"
