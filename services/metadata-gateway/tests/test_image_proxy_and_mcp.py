from __future__ import annotations

import io
import json
import sqlite3
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient
from PIL import Image

from metadata_gateway.config import Settings
from metadata_gateway.images.proxy_service import ImageProxyService
from metadata_gateway.main import create_app
from metadata_gateway.providers.douban.direct import DirectDoubanProvider
from metadata_gateway.providers.tmdb import TmdbProvider
from metadata_gateway.runtime import GatewayRuntime


def _make_valid_jpeg(width: int = 240, height: int = 360, color: tuple[int, int, int] = (40, 120, 200)) -> bytes:
    """Generate a valid JPEG > 1024 bytes."""
    img = Image.new("RGB", (width, height), color=color)
    # Add pixel variation so JPEG stays well above 1024 bytes
    px = img.load()
    for x in range(0, width, 3):
        for y in range(0, height, 3):
            px[x, y] = ((x * 7) % 256, (y * 11) % 256, ((x + y) * 5) % 256)
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=92)
    data = buf.getvalue()
    assert len(data) > 1024
    return data


def test_image_proxy_allowlist_ssrf_fake_image_etag_lru_and_stale_fallback(tmp_path: Path) -> None:
    valid_jpg_1 = _make_valid_jpeg(200, 300, (10, 20, 30))
    valid_jpg_2 = _make_valid_jpeg(220, 330, (80, 90, 100))
    calls = {"douban_referer": None, "fetch_count": 0, "fail_upstream": False}

    async def mock_dns(host: str, _port: int) -> list[str]:
        if host == "ssrf-private.doubanio.com":
            return ["127.0.0.1"]
        return ["93.184.216.34"]  # public routable IP

    def handler(request: httpx.Request) -> httpx.Response:
        calls["fetch_count"] += 1
        url_str = str(request.url)
        if calls["fail_upstream"]:
            return httpx.Response(503, text="Upstream down")
        if "img9.doubanio.com" in url_str:
            calls["douban_referer"] = request.headers.get("referer")
            return httpx.Response(200, content=valid_jpg_1, headers={"Content-Type": "image/jpeg"})
        if "poster2.jpg" in url_str:
            return httpx.Response(200, content=valid_jpg_2, headers={"Content-Type": "image/jpeg"})
        if "redirect-internal" in url_str:
            return httpx.Response(302, headers={"Location": "http://127.0.0.1:5080/internal"})
        if "fake-html" in url_str:
            return httpx.Response(200, content=b"<html>Forbidden hotlink</html>" * 100, headers={"Content-Type": "text/html"})
        if "corrupt-bytes" in url_str:
            return httpx.Response(200, content=b"not-a-real-jpeg" * 200, headers={"Content-Type": "image/jpeg"})
        if "tiny-img" in url_str:
            return httpx.Response(200, content=b"\xff\xd8\xff\xd9", headers={"Content-Type": "image/jpeg"})
        return httpx.Response(404)

    settings = Settings(
        data_dir=tmp_path / "data",
        sqlite_db_path=tmp_path / "data" / "metadata.db",
        image_cache_dir=tmp_path / "data" / "image_cache",
        imdb_auto_sync_on_startup=False,
        wikidata_auto_import_on_startup=False,
        image_proxy_rate_limit_per_minute=20,
    )
    rt = GatewayRuntime(settings)
    rt.image_proxy = ImageProxyService(
        rt,
        client=httpx.AsyncClient(transport=httpx.MockTransport(handler), follow_redirects=False),
        dns_resolver=mock_dns,
    )
    app = create_app(settings, runtime=rt)

    with TestClient(app) as client:
        # 1. Valid Douban image -> 200 MISS, Referer auto-injected, real Pillow dimensions returned
        douban_url = "https://img9.doubanio.com/view/photo/s_ratio_poster/public/p1.jpg"
        r1 = client.get("/v1/images/proxy", params={"url": douban_url})
        assert r1.status_code == 200
        assert r1.headers["content-type"] == "image/jpeg"
        assert r1.headers["x-cache-status"] == "MISS"
        assert r1.headers["x-image-width"] == "200"
        assert r1.headers["x-image-height"] == "300"
        assert calls["douban_referer"] == "https://movie.douban.com/"
        etag = r1.headers["etag"]
        assert etag.startswith('"sha256:')

        # 2. Second request hits disk cache (no upstream fetch), and If-None-Match returns 304
        prev_count = calls["fetch_count"]
        r2 = client.get("/v1/images/proxy", params={"url": douban_url})
        assert r2.status_code == 200
        assert r2.headers["x-cache-status"] == "HIT"
        assert calls["fetch_count"] == prev_count

        r304 = client.get("/v1/images/proxy", params={"url": douban_url}, headers={"If-None-Match": etag})
        assert r304.status_code == 304
        assert r304.headers["etag"] == etag

        # 3. Upstream fails on refresh -> preserves & serves existing valid disk cache with STALE
        calls["fail_upstream"] = True
        r_stale = client.get("/v1/images/proxy", params={"url": douban_url, "refresh": True})
        assert r_stale.status_code == 200
        assert r_stale.headers["x-cache-status"] == "STALE"
        assert r_stale.content == valid_jpg_1
        calls["fail_upstream"] = False

        # 4. SSRF & Allowlist rejections
        assert client.get("/v1/images/proxy", params={"url": "http://image.tmdb.org/t/p/w500/a.jpg"}).status_code == 400
        assert client.get("/v1/images/proxy", params={"url": "https://evil.example.com/a.jpg"}).status_code == 400
        assert client.get("/v1/images/proxy", params={"url": "https://ssrf-private.doubanio.com/a.jpg"}).status_code == 400
        assert client.get("/v1/images/proxy", params={"url": "https://image.tmdb.org/redirect-internal"}).status_code == 400

        # 5. Fake HTML / corrupt JPEG / tiny payload rejected with 502 and NEVER cached
        assert client.get("/v1/images/proxy", params={"url": "https://image.tmdb.org/fake-html.jpg"}).status_code == 502
        assert client.get("/v1/images/proxy", params={"url": "https://image.tmdb.org/corrupt-bytes.jpg"}).status_code == 502
        assert client.get("/v1/images/proxy", params={"url": "https://image.tmdb.org/tiny-img.jpg"}).status_code == 502

        # 6. LRU cache eviction when total bytes exceed quota
        # Shrink max quota to slightly above one image size and fetch second image
        one_img_quota = len(valid_jpg_2) + 500
        rt.settings = rt.settings.model_copy(update={"image_cache_max_mb": 0})
        # Override property on proxy settings via tiny max bytes test: patch Settings property indirectly
        object.__setattr__(rt.image_proxy._settings, "image_cache_max_mb", 0)
        # Even at 0MB, newest image stays while all older cached images are evicted
        r_img2 = client.get("/v1/images/proxy", params={"url": "https://image.tmdb.org/t/p/w500/poster2.jpg"})
        assert r_img2.status_code == 200
        with sqlite3.connect(settings.sqlite_db_path) as conn:
            cnt = conn.execute("SELECT COUNT(*) FROM image_cache_entries").fetchone()[0]
            assert cnt == 1


@pytest.mark.asyncio
async def test_mcp_auth_and_http_mcp_consistency(tmp_path: Path) -> None:
    seed_file = tmp_path / "wikidata_video_seed.tsv"
    seed_file.write_text(
        "imdb_id\ttmdb_id\tmedia_type\tseason_number\tdouban_id\ttvdb_id\tsource\tconfidence\n"
        "tt0816692\t157336\tmovie\t-1\t1889243\t\twikidata_seed\t0.98\n",
        encoding="utf-8",
    )

    def tmdb_handler(request: httpx.Request) -> httpx.Response:
        if request.url.path.endswith("/movie/157336"):
            return httpx.Response(
                200,
                json={
                    "id": 157336,
                    "title": "星际穿越",
                    "original_title": "Interstellar",
                    "release_date": "2014-11-05",
                    "runtime": 169,
                    "genres": [{"id": 878, "name": "科幻"}],
                    "overview": "穿越虫洞",
                    "vote_average": 8.4,
                    "vote_count": 36200,
                    "poster_path": "/interstellar.jpg",
                    "external_ids": {"imdb_id": "tt0816692"},
                },
            )
        if request.url.path.endswith("/search/multi"):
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
                            "genre_ids": [878],
                            "poster_path": "/interstellar.jpg",
                            "vote_average": 8.4,
                            "vote_count": 36200,
                        }
                    ]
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
        mcp_require_api_key=True,
        mcp_api_key="mcp-secret-key-888",
        imdb_auto_sync_on_startup=False,
        wikidata_auto_import_on_startup=True,
    )
    rt = GatewayRuntime(settings)
    rt.tmdb_provider = TmdbProvider(settings, client=httpx.AsyncClient(transport=httpx.MockTransport(tmdb_handler)))
    app = create_app(settings, runtime=rt)

    with TestClient(app) as client:
        with sqlite3.connect(settings.sqlite_db_path) as conn:
            conn.execute(
                "INSERT INTO imdb_ratings (tconst, average_rating, num_votes, synced_at) VALUES (?, ?, ?, ?)",
                ("tt0816692", 8.7, 2250000, "2026-12-27T00:00:00Z"),
            )
            conn.commit()

        # 1. /mcp enforces API key by default (401 without key, 403 wrong key)
        r_no_key = client.post("/mcp/", json={"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
        assert r_no_key.status_code == 401
        r_bad_key = client.post(
            "/mcp/",
            headers={"X-API-Key": "wrong"},
            json={"jsonrpc": "2.0", "id": 1, "method": "tools/list"},
        )
        assert r_bad_key.status_code == 403

        # 2. HTTP /v1/videos/metadata response
        http_meta = client.get("/v1/videos/metadata", params={"imdbId": "tt0816692"}).json()

        # 3. FastMCP direct tool calls share identical VideoMetadataService & return consistent schema
        mcp_server = app.state.mcp_server
        tools = await mcp_server.list_tools()
        tool_names = {t.name for t in tools}
        assert {
            "search_video",
            "resolve_video_ids",
            "get_video_metadata",
            "get_video_ratings",
            "get_gateway_health",
        }.issubset(tool_names)

        # Call via MCP HTTP endpoint with valid Bearer key
        init_resp = client.post(
            "/mcp/",
            headers={
                "Authorization": "Bearer mcp-secret-key-888",
                "Accept": "application/json, text/event-stream",
            },
            json={
                "jsonrpc": "2.0",
                "id": 1,
                "method": "tools/call",
                "params": {"name": "get_video_metadata", "arguments": {"imdb_id": "tt0816692"}},
            },
        )
        assert init_resp.status_code == 200
        rpc_body = init_resp.json()
        assert "result" in rpc_body
        # FastMCP returns structuredContent or JSON text content
        content_text = rpc_body["result"]["content"][0]["text"]
        mcp_meta = json.loads(content_text)

        assert mcp_meta["title"] == http_meta["title"] == "星际穿越"
        assert mcp_meta["externalIds"] == http_meta["externalIds"]
        assert mcp_meta["ratings"] == http_meta["ratings"]
        # MCP returns structured artwork proxy URLs only, NEVER raw base64 image data
        assert len(mcp_meta["artworks"]) >= 1
        assert "/v1/images/proxy?url=" in mcp_meta["artworks"][0]["proxyUrl"]
        assert "base64" not in content_text.lower()
