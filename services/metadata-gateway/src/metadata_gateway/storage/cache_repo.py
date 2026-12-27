from __future__ import annotations

import json
from dataclasses import dataclass
from typing import Any

from metadata_gateway.core.schemas import utc_now_iso, utc_now_ts
from metadata_gateway.storage.db import SQLiteDatabase


@dataclass(slots=True)
class CacheRecord:
    cache_key: str
    cache_kind: str
    payload: dict[str, Any]
    degraded: bool
    is_negative: bool
    fetched_at: str
    expires_at: int
    updated_at: int

    def is_fresh(self, now_ts: int | None = None) -> bool:
        now = utc_now_ts() if now_ts is None else now_ts
        return now < self.expires_at


class CacheRepository:
    """Multi-tier JSON cache backed by SQLite WAL with stale-safe non-overwrite protection."""

    def __init__(self, db: SQLiteDatabase) -> None:
        self._db = db

    async def get(self, cache_key: str) -> CacheRecord | None:
        async with self._db.conn.execute(
            """
            SELECT cache_key, cache_kind, payload_json, degraded, is_negative, fetched_at, expires_at, updated_at
            FROM cache_entries
            WHERE cache_key = ?
            """,
            (cache_key,),
        ) as cursor:
            row = await cursor.fetchone()
            if row is None:
                return None
            return CacheRecord(
                cache_key=row["cache_key"],
                cache_kind=row["cache_kind"],
                payload=json.loads(row["payload_json"]),
                degraded=bool(row["degraded"]),
                is_negative=bool(row["is_negative"]),
                fetched_at=row["fetched_at"],
                expires_at=int(row["expires_at"]),
                updated_at=int(row["updated_at"]),
            )

    async def put(
        self,
        *,
        cache_key: str,
        cache_kind: str,
        payload: dict[str, Any],
        ttl_seconds: int,
        degraded: bool = False,
        is_negative: bool = False,
        fetched_at: str | None = None,
        preserve_valid_cache: bool = True,
    ) -> bool:
        """Persist a cache entry.

        Returns True if written, False if skipped to protect an existing complete non-degraded entry
        from being overwritten by a degraded or negative result.
        """
        now_ts = utc_now_ts()
        fetched = fetched_at or utc_now_iso()
        expires_at = now_ts + max(1, ttl_seconds)
        serialized = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))

        async with self._db.write_lock:
            if preserve_valid_cache and (degraded or is_negative):
                async with self._db.conn.execute(
                    "SELECT degraded, is_negative FROM cache_entries WHERE cache_key = ?",
                    (cache_key,),
                ) as cursor:
                    existing = await cursor.fetchone()
                    if existing is not None and not bool(existing["degraded"]) and not bool(existing["is_negative"]):
                        # Never overwrite complete valid metadata with a degraded or empty result!
                        return False

            await self._db.conn.execute(
                """
                INSERT INTO cache_entries (
                    cache_key, cache_kind, payload_json, degraded, is_negative, fetched_at, expires_at, updated_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(cache_key) DO UPDATE SET
                    cache_kind = excluded.cache_kind,
                    payload_json = excluded.payload_json,
                    degraded = excluded.degraded,
                    is_negative = excluded.is_negative,
                    fetched_at = excluded.fetched_at,
                    expires_at = excluded.expires_at,
                    updated_at = excluded.updated_at
                """,
                (
                    cache_key,
                    cache_kind,
                    serialized,
                    1 if degraded else 0,
                    1 if is_negative else 0,
                    fetched,
                    expires_at,
                    now_ts,
                ),
            )
            await self._db.conn.commit()
            return True

    async def delete(self, cache_key: str) -> None:
        async with self._db.write_lock:
            await self._db.conn.execute("DELETE FROM cache_entries WHERE cache_key = ?", (cache_key,))
            await self._db.conn.commit()

    async def count_by_kind(self) -> dict[str, int]:
        counts: dict[str, int] = {}
        async with self._db.conn.execute(
            "SELECT cache_kind, COUNT(*) AS cnt FROM cache_entries GROUP BY cache_kind"
        ) as cursor:
            async for row in cursor:
                counts[str(row["cache_kind"])] = int(row["cnt"])
        return counts
