from __future__ import annotations

import asyncio
import logging
import time
import zlib
from collections.abc import AsyncIterator
from typing import Any

import httpx

from metadata_gateway.config import Settings
from metadata_gateway.core.schemas import AdminSyncResponse, utc_now_iso, utc_now_ts
from metadata_gateway.storage.db import SQLiteDatabase
from metadata_gateway.storage.imdb_repo import ImdbRatingsRepository

logger = logging.getLogger(__name__)


async def iter_gzip_tsv_batches(
    byte_chunks: AsyncIterator[bytes],
    *,
    synced_at: str,
    batch_size: int = 10_000,
) -> AsyncIterator[list[tuple[str, float, int, str]]]:
    """Streamingly decompress gzipped IMDb title.ratings.tsv.gz and yield parsed row batches."""
    decompressor = zlib.decompressobj(16 + zlib.MAX_WBITS)
    buffer = ""
    header_seen = False
    batch: list[tuple[str, float, int, str]] = []

    async for raw_chunk in byte_chunks:
        if not raw_chunk:
            continue
        text = decompressor.decompress(raw_chunk).decode("utf-8", errors="replace")
        buffer += text
        lines = buffer.split("\n")
        buffer = lines.pop()
        for line in lines:
            row = _parse_imdb_line(line, header_seen=header_seen, synced_at=synced_at)
            if not header_seen:
                header_seen = True
                if row is None:
                    continue
            if row is not None:
                batch.append(row)
                if len(batch) >= batch_size:
                    yield batch
                    batch = []

    tail = decompressor.flush().decode("utf-8", errors="replace")
    buffer += tail
    if buffer.strip():
        row = _parse_imdb_line(buffer, header_seen=header_seen, synced_at=synced_at)
        if row is not None:
            batch.append(row)
    if batch:
        yield batch


def _parse_imdb_line(
    line: str, *, header_seen: bool, synced_at: str
) -> tuple[str, float, int, str] | None:
    stripped = line.strip()
    if not stripped:
        return None
    parts = stripped.split("\t")
    if len(parts) < 3:
        return None
    tconst = parts[0].strip().lower()
    if not header_seen and tconst == "tconst":
        return None
    if not tconst.startswith("tt"):
        return None
    try:
        rating = float(parts[1])
        votes = int(parts[2])
    except ValueError:
        return None
    return (tconst, rating, votes, synced_at)


class ImdbTsvSyncer:
    """Daily atomic synchronizer for IMDb official non-commercial title.ratings.tsv.gz."""

    def __init__(
        self,
        settings: Settings,
        db: SQLiteDatabase,
        repo: ImdbRatingsRepository,
        *,
        client: httpx.AsyncClient | None = None,
    ) -> None:
        self._settings = settings
        self._db = db
        self._repo = repo
        self._owns_client = client is None
        proxy = settings.http_proxy_url or None
        self._client = client or httpx.AsyncClient(
            timeout=httpx.Timeout(connect=15.0, read=120.0, write=15.0, pool=15.0),
            proxy=proxy,
            follow_redirects=True,
        )
        self._lock = asyncio.Lock()
        self.in_progress: bool = False

    async def close(self) -> None:
        if self._owns_client:
            await self._client.aclose()

    async def should_auto_sync(self) -> bool:
        state = await self._db.get_sync_state("imdb")
        if state is None or int(state["row_count"]) == 0:
            return True
        interval_sec = max(1, self._settings.imdb_sync_interval_hours) * 3600
        return (utc_now_ts() - int(state["updated_at"])) >= interval_sec

    async def sync_once(self, *, force: bool = False) -> AdminSyncResponse:
        if self._lock.locked():
            return AdminSyncResponse(
                dataset="imdb",
                status="already_running",
                message="IMDb dataset sync is already running.",
            )

        async with self._lock:
            self.in_progress = True
            started = time.perf_counter()
            synced_at = utc_now_iso()
            prev_state = await self._db.get_sync_state("imdb")
            prev_rows = int(prev_state["row_count"]) if prev_state else await self._repo.count_rows()

            headers: dict[str, str] = {"User-Agent": "MediaMetadataGateway/0.1.0"}
            if not force and prev_state and prev_rows > 0:
                if prev_state.get("etag"):
                    headers["If-None-Match"] = str(prev_state["etag"])
                if prev_state.get("last_modified"):
                    headers["If-Modified-Since"] = str(prev_state["last_modified"])

            try:
                async with self._client.stream("GET", self._settings.imdb_ratings_tsv_url, headers=headers) as resp:
                    if resp.status_code == 304:
                        elapsed_ms = round((time.perf_counter() - started) * 1000.0, 2)
                        await self._db.upsert_sync_state(
                            "imdb",
                            last_sync_at=synced_at,
                            row_count=prev_rows,
                            status="up_to_date",
                            updated_at=utc_now_ts(),
                            last_error=None,
                        )
                        return AdminSyncResponse(
                            dataset="imdb",
                            status="completed",
                            rows_affected=prev_rows,
                            duration_ms=elapsed_ms,
                            message="IMDb TSV dataset unchanged (HTTP 304).",
                        )

                    if resp.status_code != 200:
                        raise RuntimeError(f"IMDb TSV download returned HTTP {resp.status_code}")

                    etag = resp.headers.get("etag")
                    last_modified = resp.headers.get("last-modified")
                    batches = iter_gzip_tsv_batches(resp.aiter_bytes(chunk_size=65536), synced_at=synced_at)
                    inserted = await self._repo.replace_all_atomic(
                        batches,
                        min_valid_rows=self._settings.imdb_min_valid_rows,
                    )

                elapsed_ms = round((time.perf_counter() - started) * 1000.0, 2)
                await self._db.upsert_sync_state(
                    "imdb",
                    last_sync_at=synced_at,
                    row_count=inserted,
                    status="ok",
                    updated_at=utc_now_ts(),
                    etag=etag,
                    last_modified=last_modified,
                    last_error=None,
                )
                logger.info("IMDb TSV sync completed: %d rows in %.1f ms", inserted, elapsed_ms)
                return AdminSyncResponse(
                    dataset="imdb",
                    status="completed",
                    rows_affected=inserted,
                    duration_ms=elapsed_ms,
                    message=f"Synced {inserted} IMDb rating rows.",
                )
            except Exception as exc:
                elapsed_ms = round((time.perf_counter() - started) * 1000.0, 2)
                err_msg = f"{type(exc).__name__}: {exc}"
                logger.warning("IMDb TSV sync failed (previous %d rows preserved): %s", prev_rows, err_msg)
                await self._db.upsert_sync_state(
                    "imdb",
                    last_sync_at=None,
                    row_count=prev_rows,
                    status="failed",
                    updated_at=utc_now_ts(),
                    last_error=err_msg[:300],
                )
                return AdminSyncResponse(
                    dataset="imdb",
                    status="failed",
                    rows_affected=prev_rows,
                    duration_ms=elapsed_ms,
                    message=err_msg,
                )
            finally:
                self.in_progress = False

    async def trigger(self, *, background: bool, runtime: Any) -> AdminSyncResponse:
        if self._lock.locked():
            return AdminSyncResponse(
                dataset="imdb",
                status="already_running",
                message="IMDb dataset sync is already running.",
            )
        if background:
            runtime.spawn_background(self.sync_once(force=True))
            return AdminSyncResponse(
                dataset="imdb",
                status="started",
                message="IMDb dataset sync started in background.",
            )
        return await self.sync_once(force=True)

    async def periodic_loop(self) -> None:
        interval_sec = max(3600, self._settings.imdb_sync_interval_hours * 3600)
        while True:
            try:
                if await self.should_auto_sync():
                    await self.sync_once(force=False)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                logger.warning("Periodic IMDb sync loop caught error: %s", exc)
            await asyncio.sleep(interval_sec)
