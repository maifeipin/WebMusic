from __future__ import annotations

import asyncio
import time
from typing import Any

from fastapi import Request

from metadata_gateway import SERVICE_NAME, __version__
from metadata_gateway.config import Settings
from metadata_gateway.core.logging import configure_logging
from metadata_gateway.core.metrics import GatewayMetrics
from metadata_gateway.core.rate_limit import SlidingWindowRateLimiter
from metadata_gateway.core.schemas import (
    AdminStatsResponse,
    AdminSyncResponse,
    HealthResponse,
    ProviderStatusSnapshot,
    ReadyResponse,
)
from metadata_gateway.core.security import (
    enforce_admin_auth,
    enforce_image_proxy_auth,
    enforce_public_read_auth,
    raise_error,
)
from metadata_gateway.core.singleflight import SingleFlight
from metadata_gateway.domains.video.service import VideoMetadataService
from metadata_gateway.images.proxy_service import ImageProxyService
from metadata_gateway.providers.douban import create_douban_provider
from metadata_gateway.providers.imdb_tsv import ImdbTsvSyncer
from metadata_gateway.providers.tmdb import TmdbProvider
from metadata_gateway.providers.wikidata import WikidataMappingProvider
from metadata_gateway.storage.cache_repo import CacheRepository
from metadata_gateway.storage.db import SQLiteDatabase
from metadata_gateway.storage.imdb_repo import ImdbRatingsRepository
from metadata_gateway.storage.mapping_repo import IdMappingRepository


class GatewayRuntime:
    """Centralized runtime container owning SQLite WAL, caches, limiters, providers, and services."""

    def __init__(self, settings: Settings) -> None:
        self.settings = settings
        self.started_at = time.monotonic()
        self.redactor = configure_logging(settings.gateway_log_level, settings.secret_values())

        self.db = SQLiteDatabase(settings.sqlite_db_path)
        self.cache_repo = CacheRepository(self.db)
        self.singleflight = SingleFlight()
        self.metrics = GatewayMetrics()

        # Per-capability concurrency semaphores
        self.search_sem = asyncio.Semaphore(max(1, settings.max_concurrency_search))
        self.metadata_sem = asyncio.Semaphore(max(1, settings.max_concurrency_metadata))
        self.image_sem = asyncio.Semaphore(max(1, settings.max_concurrency_images))
        self.sync_sem = asyncio.Semaphore(max(1, settings.max_concurrency_sync))

        # Per-client sliding-window rate limiters
        self.image_limiter = SlidingWindowRateLimiter(settings.image_proxy_rate_limit_per_minute)
        self.refresh_limiter = SlidingWindowRateLimiter(settings.refresh_rate_limit_per_minute)

        # Repositories & core providers (3.3C-3)
        self.imdb_repo = ImdbRatingsRepository(self.db)
        self.mapping_repo = IdMappingRepository(self.db)
        self.tmdb_provider = TmdbProvider(settings)
        self.imdb_syncer = ImdbTsvSyncer(settings, self.db, self.imdb_repo)
        self.wikidata_provider = WikidataMappingProvider(settings, self.db, self.mapping_repo)

        # Douban pluggable provider & video aggregator service (3.3C-4)
        self.douban_provider = create_douban_provider(settings)
        self.video_service = VideoMetadataService(self)

        # SSRF-safe disk-cached image proxy (3.3C-5)
        self.image_proxy = ImageProxyService(self)

        self._background_tasks: set[asyncio.Task[Any]] = set()
        self._initialized: bool = False

    async def startup(self) -> None:
        if self._initialized:
            return
        self.settings.data_dir.mkdir(parents=True, exist_ok=True)
        self.settings.image_cache_dir.mkdir(parents=True, exist_ok=True)
        self._assert_writable_dir(self.settings.data_dir)
        self._assert_writable_dir(self.settings.image_cache_dir)
        await self.db.initialize()

        if self.settings.wikidata_auto_import_on_startup and self.settings.wikidata_seed_path.exists():
            if await self.mapping_repo.count_all() == 0:
                await self.wikidata_provider.import_seed_file()

        if self.settings.imdb_auto_sync_on_startup:
            self.spawn_background(self.imdb_syncer.periodic_loop())

        self._initialized = True

    @staticmethod
    def _assert_writable_dir(directory: Any) -> None:
        probe = directory / ".write_probe"
        try:
            probe.write_text("ok", encoding="utf-8")
            probe.unlink(missing_ok=True)
        except OSError as exc:
            raise PermissionError(
                f"Persistent directory '{directory}' is not writable by current process "
                f"(ensure host mount ownership matches container UID 1000:1000): {exc}"
            ) from exc

    async def shutdown(self) -> None:
        for task in list(self._background_tasks):
            task.cancel()
        if self._background_tasks:
            await asyncio.gather(*self._background_tasks, return_exceptions=True)
        self._background_tasks.clear()

        for closable in (self.tmdb_provider, self.douban_provider, self.imdb_syncer, self.image_proxy):
            if closable is not None and hasattr(closable, "close"):
                await closable.close()

        await self.db.close()
        self._initialized = False

    def spawn_background(self, coro: Any) -> asyncio.Task[Any]:
        task = asyncio.create_task(coro)
        self._background_tasks.add(task)
        task.add_done_callback(self._background_tasks.discard)
        return task

    async def enforce_public_read(self, request: Request, *, is_refresh: bool = False) -> str:
        return await enforce_public_read_auth(request, self.settings, self.refresh_limiter, is_refresh=is_refresh)

    async def enforce_image_proxy(self, request: Request, *, is_refresh: bool = False) -> str:
        return await enforce_image_proxy_auth(
            request, self.settings, self.image_limiter, self.refresh_limiter, is_refresh=is_refresh
        )

    async def enforce_admin(self, request: Request) -> None:
        await enforce_admin_auth(request, self.settings)

    async def get_ready(self) -> ReadyResponse:
        sqlite_ok, sqlite_msg = await self.db.check_ready()
        img_dir = self.settings.image_cache_dir
        img_ok = False
        img_msg = "missing"
        if img_dir.exists() and img_dir.is_dir():
            try:
                self._assert_writable_dir(img_dir)
                img_ok = True
                img_msg = "ok (writable)"
            except PermissionError:
                img_msg = "not_writable"
        checks = {
            "sqlite": sqlite_msg,
            "imageCacheDir": img_msg,
        }
        return ReadyResponse(ready=sqlite_ok and img_ok, checks=checks)

    async def _get_imdb_stats(self) -> tuple[int, str | None, bool]:
        state = await self.db.get_sync_state("imdb") if self._initialized else None
        rows = int(state["row_count"]) if state else 0
        last_sync = state["last_sync_at"] if state else None
        in_progress = bool(getattr(self.imdb_syncer, "in_progress", False))
        return rows, last_sync, in_progress

    async def _get_wikidata_rows(self) -> int:
        if not self._initialized:
            return 0
        if self.mapping_repo is not None:
            return await self.mapping_repo.count_all()
        async with self.db.conn.execute("SELECT COUNT(*) FROM id_mappings") as cur:
            row = await cur.fetchone()
            return int(row[0]) if row else 0

    def _get_douban_circuit_open(self) -> bool:
        if self.douban_provider is None:
            return False
        return bool(getattr(self.douban_provider, "circuit_open", False))

    async def get_health(self) -> HealthResponse:
        imdb_rows, imdb_last_sync, _ = await self._get_imdb_stats()
        wikidata_rows = await self._get_wikidata_rows()
        douban_open = self._get_douban_circuit_open()
        status = "degraded" if (not self.settings.tmdb_configured or douban_open) else "ok"
        return HealthResponse(
            status=status,
            service=SERVICE_NAME,
            version=__version__,
            tmdb_configured=self.settings.tmdb_configured,
            imdb_tsv_rows=imdb_rows,
            imdb_last_sync_at=imdb_last_sync,
            wikidata_rows=wikidata_rows,
            douban_provider=self.settings.douban_provider,
            douban_circuit_open=douban_open,
            uptime_seconds=round(max(0.0, time.monotonic() - self.started_at), 2),
        )

    async def _get_image_cache_usage(self) -> tuple[int, int]:
        if not self._initialized:
            return 0, 0
        async with self.db.conn.execute(
            "SELECT COUNT(*) AS cnt, COALESCE(SUM(size_bytes), 0) AS total FROM image_cache_entries"
        ) as cur:
            row = await cur.fetchone()
            if not row:
                return 0, 0
            return int(row["cnt"]), int(row["total"])

    async def _collect_provider_snapshots(self) -> list[ProviderStatusSnapshot]:
        imdb_rows, imdb_last_sync, imdb_running = await self._get_imdb_stats()
        wikidata_rows = await self._get_wikidata_rows()
        snapshots: list[ProviderStatusSnapshot] = []

        if self.tmdb_provider is not None and hasattr(self.tmdb_provider, "status_snapshot"):
            snapshots.append(self.tmdb_provider.status_snapshot())
        else:
            snapshots.append(
                ProviderStatusSnapshot(
                    name="tmdb",
                    enabled=True,
                    configured=self.settings.tmdb_configured,
                    healthy=self.settings.tmdb_configured,
                )
            )

        snapshots.append(
            ProviderStatusSnapshot(
                name="imdb_local",
                enabled=True,
                configured=True,
                healthy=imdb_rows > 0 or not imdb_running,
                details={"rows": imdb_rows, "lastSyncAt": imdb_last_sync, "syncInProgress": imdb_running},
            )
        )
        snapshots.append(
            ProviderStatusSnapshot(
                name="wikidata_local",
                enabled=True,
                configured=True,
                healthy=True,
                details={"rows": wikidata_rows},
            )
        )

        if self.douban_provider is not None and hasattr(self.douban_provider, "status_snapshot"):
            snapshots.append(self.douban_provider.status_snapshot())
        else:
            snapshots.append(
                ProviderStatusSnapshot(
                    name=f"douban_{self.settings.douban_provider}",
                    enabled=self.settings.douban_provider != "disabled",
                    configured=self.settings.douban_provider != "disabled",
                    healthy=not self._get_douban_circuit_open(),
                    circuit_open=self._get_douban_circuit_open(),
                )
            )
        return snapshots

    async def get_admin_stats(self) -> AdminStatsResponse:
        imdb_rows, imdb_last_sync, imdb_running = await self._get_imdb_stats()
        wikidata_rows = await self._get_wikidata_rows()
        img_files, img_bytes = await self._get_image_cache_usage()
        db_bytes, wal_bytes = self.db.get_file_sizes()
        providers = await self._collect_provider_snapshots()

        return AdminStatsResponse(
            service=SERVICE_NAME,
            version=__version__,
            uptime_seconds=round(max(0.0, time.monotonic() - self.started_at), 2),
            providers=providers,
            requests_total=self.metrics.requests_total,
            requests_by_route=dict(self.metrics.requests_by_route),
            cache_hits=self.metrics.cache_hits,
            cache_misses=self.metrics.cache_misses,
            cache_hit_rate=self.metrics.cache_hit_rate,
            avg_latency_ms=self.metrics.avg_latency_ms,
            p95_latency_ms=self.metrics.p95_latency_ms,
            imdb_tsv_rows=imdb_rows,
            imdb_last_sync_at=imdb_last_sync,
            imdb_sync_in_progress=imdb_running,
            wikidata_mapping_rows=wikidata_rows,
            douban_provider=self.settings.douban_provider,
            douban_circuit_open=self._get_douban_circuit_open(),
            image_cache_files=img_files,
            image_cache_bytes=img_bytes,
            image_cache_max_bytes=self.settings.image_cache_max_bytes,
            sqlite_db_bytes=db_bytes,
            sqlite_wal_bytes=wal_bytes,
        )

    async def trigger_imdb_sync(self, *, background: bool = True) -> AdminSyncResponse:
        if self.imdb_syncer is None:
            raise_error(501, "NOT_IMPLEMENTED", "IMDb syncer is not initialized yet.")
        return await self.imdb_syncer.trigger(background=background, runtime=self)

    async def trigger_wikidata_sync(self, *, background: bool = False) -> AdminSyncResponse:
        if self.wikidata_provider is None:
            raise_error(501, "NOT_IMPLEMENTED", "Wikidata provider is not initialized yet.")
        return await self.wikidata_provider.trigger_import(background=background, runtime=self)
