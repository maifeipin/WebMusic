from __future__ import annotations

import asyncio
import logging
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from metadata_gateway.config import Settings
from metadata_gateway.core.logging import SecretRedactionFilter
from metadata_gateway.core.rate_limit import CircuitBreaker, SlidingWindowRateLimiter
from metadata_gateway.core.singleflight import SingleFlight
from metadata_gateway.main import create_app
from metadata_gateway.storage.cache_repo import CacheRepository
from metadata_gateway.storage.db import SQLiteDatabase


@pytest.mark.asyncio
async def test_sqlite_wal_and_cache_non_overwrite(tmp_path: Path) -> None:
    db = SQLiteDatabase(tmp_path / "metadata.db")
    await db.initialize()
    try:
        assert await db.get_journal_mode() == "wal"
        ready, msg = await db.check_ready()
        assert ready is True
        assert "wal" in msg

        repo = CacheRepository(db)
        written = await repo.put(
            cache_key="video:metadata:imdb:tt0816692:s-1",
            cache_kind="metadata",
            payload={"title": "星际穿越", "complete": True},
            ttl_seconds=3600,
            degraded=False,
        )
        assert written is True

        # Attempt to overwrite valid cache with degraded partial data -> MUST BE BLOCKED
        overwritten = await repo.put(
            cache_key="video:metadata:imdb:tt0816692:s-1",
            cache_kind="metadata",
            payload={"title": "星际穿越", "complete": False},
            ttl_seconds=60,
            degraded=True,
            preserve_valid_cache=True,
        )
        assert overwritten is False

        rec = await repo.get("video:metadata:imdb:tt0816692:s-1")
        assert rec is not None
        assert rec.payload["complete"] is True
        assert rec.degraded is False
        assert rec.is_fresh() is True

        # Negative result must also not overwrite complete valid data
        overwritten_neg = await repo.put(
            cache_key="video:metadata:imdb:tt0816692:s-1",
            cache_kind="negative",
            payload={"items": []},
            ttl_seconds=60,
            is_negative=True,
            preserve_valid_cache=True,
        )
        assert overwritten_neg is False

        # Brand new key CAN store degraded result
        wrote_new_degraded = await repo.put(
            cache_key="video:metadata:imdb:tt9990001:s-1",
            cache_kind="metadata",
            payload={"title": "Partial"},
            ttl_seconds=60,
            degraded=True,
        )
        assert wrote_new_degraded is True
    finally:
        await db.close()


@pytest.mark.asyncio
async def test_singleflight_coalesces_concurrent_requests() -> None:
    sf = SingleFlight()
    call_count = 0

    async def slow_upstream() -> dict:
        nonlocal call_count
        call_count += 1
        await asyncio.sleep(0.05)
        return {"id": "tt0816692", "calls": call_count}

    results = await asyncio.gather(*(sf.do("video:tt0816692", slow_upstream) for _ in range(10)))
    assert call_count == 1
    assert sf.coalesced_count == 9
    assert sf.inflight_count == 0
    assert all(r[0]["id"] == "tt0816692" for r in results)

    # Distinct keys run concurrently
    async def keyed_fetch(key: str) -> str:
        await asyncio.sleep(0.02)
        return key

    distinct = await asyncio.gather(sf.do("k1", lambda: keyed_fetch("k1")), sf.do("k2", lambda: keyed_fetch("k2")))
    assert [d[0] for d in distinct] == ["k1", "k2"]


@pytest.mark.asyncio
async def test_rate_limiter_and_circuit_breaker() -> None:
    limiter = SlidingWindowRateLimiter(max_requests_per_minute=3)
    assert (await limiter.allow("10.67.89.10"))[0] is True
    assert (await limiter.allow("10.67.89.10"))[0] is True
    assert (await limiter.allow("10.67.89.10"))[0] is True
    allowed, retry_after = await limiter.allow("10.67.89.10")
    assert allowed is False
    assert retry_after >= 1
    # Different IP still allowed
    assert (await limiter.allow("10.67.89.11"))[0] is True

    cb = CircuitBreaker(failure_threshold=2, cooldown_seconds=60)
    assert cb.is_open is False
    cb.record_failure("403 forbidden")
    assert cb.is_open is False
    cb.record_failure("403 forbidden")
    assert cb.is_open is True
    cb.reset()
    assert cb.is_open is False


def test_secret_redaction_filter() -> None:
    redactor = SecretRedactionFilter(["super-secret-tmdb-token", "bid=abc123cookie"])
    record = logging.LogRecord(
        name="test",
        level=logging.INFO,
        pathname=__file__,
        lineno=1,
        msg="Token super-secret-tmdb-token Authorization: Bearer xyz123456 Cookie: bid=abc123cookie api_key=abc999",
        args=(),
        exc_info=None,
    )
    redactor.filter(record)
    assert "super-secret-tmdb-token" not in str(record.msg)
    assert "xyz123456" not in str(record.msg)
    assert "bid=abc123cookie" not in str(record.msg)
    assert "abc999" not in str(record.msg)
    assert "[REDACTED]" in str(record.msg)


def test_health_ready_and_admin_auth_fail_closed(tmp_path: Path) -> None:
    # 1. Without ADMIN_API_KEY configured, /v1/admin/stats MUST fail closed (503)
    settings_no_key = Settings(
        data_dir=tmp_path / "data",
        sqlite_db_path=tmp_path / "data" / "metadata.db",
        image_cache_dir=tmp_path / "data" / "image_cache",
        imdb_auto_sync_on_startup=False,
        wikidata_auto_import_on_startup=False,
    )
    app = create_app(settings_no_key)
    with TestClient(app) as client:
        h = client.get("/health")
        assert h.status_code == 200
        h_json = h.json()
        assert h_json["service"] == "MediaMetadataGateway"
        assert h_json["doubanProvider"] == "direct"
        assert h_json["doubanCircuitOpen"] is False

        r = client.get("/ready")
        assert r.status_code == 200
        assert r.json()["ready"] is True
        assert "wal" in r.json()["checks"]["sqlite"]

        stats_unconfigured = client.get("/v1/admin/stats")
        assert stats_unconfigured.status_code == 503
        assert stats_unconfigured.json()["error"]["code"] == "ADMIN_AUTH_UNCONFIGURED"

    # 2. With ADMIN_API_KEY configured, missing key -> 401, wrong key -> 403, valid key -> 200
    settings_with_key = Settings(
        data_dir=tmp_path / "data2",
        sqlite_db_path=tmp_path / "data2" / "metadata.db",
        image_cache_dir=tmp_path / "data2" / "image_cache",
        admin_api_key="adm-secret-key-999",
        imdb_auto_sync_on_startup=False,
        wikidata_auto_import_on_startup=False,
    )
    app2 = create_app(settings_with_key)
    with TestClient(app2) as client:
        assert client.get("/v1/admin/stats").status_code == 401
        assert client.get("/v1/admin/stats", headers={"X-API-Key": "wrong"}).status_code == 403
        ok = client.get("/v1/admin/stats", headers={"Authorization": "Bearer adm-secret-key-999"})
        assert ok.status_code == 200
        body = ok.json()
        assert body["requestsTotal"] >= 2
        assert body["sqliteDbBytes"] > 0
        assert body["doubanProvider"] == "direct"
        assert len(body["providers"]) >= 4
