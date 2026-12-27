from __future__ import annotations

import logging
import time
from pathlib import Path
from typing import Any

from metadata_gateway.config import Settings
from metadata_gateway.core.schemas import AdminSyncResponse, utc_now_iso, utc_now_ts
from metadata_gateway.domains.video.schemas import WHOLE_WORK_SEASON_SENTINEL, NO_EPISODE_SENTINEL
from metadata_gateway.storage.db import SQLiteDatabase
from metadata_gateway.storage.mapping_repo import IdMappingRepository

logger = logging.getLogger(__name__)


class WikidataMappingProvider:
    """Offline Wikidata seed loader and local SQLite ID mapping store (never hits SPARQL on hot path)."""

    def __init__(self, settings: Settings, db: SQLiteDatabase, repo: IdMappingRepository) -> None:
        self._settings = settings
        self._db = db
        self._repo = repo

    async def import_seed_file(self, seed_path: Path | None = None) -> AdminSyncResponse:
        started = time.perf_counter()
        target = Path(seed_path) if seed_path is not None else self._settings.wikidata_seed_path
        if not target.exists():
            return AdminSyncResponse(
                dataset="wikidata",
                status="failed",
                rows_affected=0,
                duration_ms=round((time.perf_counter() - started) * 1000.0, 2),
                message=f"Wikidata seed file not found: {target}",
            )

        rows: list[tuple[str | None, int | None, str, int, int, str | None, str | None, str, float]] = []
        with target.open("r", encoding="utf-8") as fh:
            header = fh.readline()
            if not header:
                return AdminSyncResponse(
                    dataset="wikidata",
                    status="completed",
                    rows_affected=0,
                    duration_ms=round((time.perf_counter() - started) * 1000.0, 2),
                    message="Empty Wikidata seed file.",
                )
            for line in fh:
                stripped = line.strip()
                if not stripped or stripped.startswith("#"):
                    continue
                parts = line.rstrip("\r\n").split("\t")
                if len(parts) < 5:
                    continue
                imdb_id = parts[0].strip().lower() or None
                tmdb_raw = parts[1].strip()
                tmdb_id = int(tmdb_raw) if tmdb_raw.isdigit() else None
                media_type = parts[2].strip().lower()
                season_raw = parts[3].strip()
                try:
                    season_db = int(season_raw) if season_raw else WHOLE_WORK_SEASON_SENTINEL
                except ValueError:
                    season_db = WHOLE_WORK_SEASON_SENTINEL
                douban_id = parts[4].strip() or None
                tvdb_id = parts[5].strip() if len(parts) > 5 and parts[5].strip() else None
                source = parts[6].strip() if len(parts) > 6 and parts[6].strip() else "wikidata_seed"
                try:
                    confidence = float(parts[7].strip()) if len(parts) > 7 and parts[7].strip() else 0.98
                except ValueError:
                    confidence = 0.98
                if not any([imdb_id, tmdb_id, douban_id]):
                    continue
                rows.append(
                    (
                        imdb_id,
                        tmdb_id,
                        media_type,
                        season_db,
                        NO_EPISODE_SENTINEL,
                        douban_id,
                        tvdb_id,
                        source,
                        confidence,
                    )
                )

        imported = await self._repo.bulk_upsert_seed(rows)
        total_rows = await self._repo.count_all()
        elapsed_ms = round((time.perf_counter() - started) * 1000.0, 2)
        await self._db.upsert_sync_state(
            "wikidata",
            last_sync_at=utc_now_iso(),
            row_count=total_rows,
            status="ok",
            updated_at=utc_now_ts(),
            last_error=None,
        )
        logger.info("Imported %d Wikidata mapping rows (total=%d) in %.1f ms", imported, total_rows, elapsed_ms)
        return AdminSyncResponse(
            dataset="wikidata",
            status="completed",
            rows_affected=imported,
            duration_ms=elapsed_ms,
            message=f"Imported {imported} rows from {target.name} (total mappings={total_rows}).",
        )

    async def trigger_import(self, *, background: bool, runtime: Any) -> AdminSyncResponse:
        if background:
            runtime.spawn_background(self.import_seed_file())
            return AdminSyncResponse(
                dataset="wikidata",
                status="started",
                message="Wikidata seed import started in background.",
            )
        return await self.import_seed_file()
