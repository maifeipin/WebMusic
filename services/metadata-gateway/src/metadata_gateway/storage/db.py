from __future__ import annotations

import asyncio
from pathlib import Path

import aiosqlite

SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS cache_entries (
    cache_key TEXT PRIMARY KEY,
    cache_kind TEXT NOT NULL,
    payload_json TEXT NOT NULL,
    degraded INTEGER NOT NULL DEFAULT 0,
    is_negative INTEGER NOT NULL DEFAULT 0,
    fetched_at TEXT NOT NULL,
    expires_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_cache_entries_kind_exp
    ON cache_entries(cache_kind, expires_at);

CREATE TABLE IF NOT EXISTS id_mappings (
    mapping_key TEXT PRIMARY KEY,
    imdb_id TEXT,
    tmdb_id INTEGER,
    media_type TEXT NOT NULL DEFAULT '',
    season_number INTEGER NOT NULL DEFAULT -1,
    episode_number INTEGER NOT NULL DEFAULT -1,
    douban_id TEXT,
    tvdb_id TEXT,
    source TEXT NOT NULL,
    confidence REAL NOT NULL DEFAULT 1.0,
    verified_at TEXT NOT NULL,
    updated_at INTEGER NOT NULL,
    expires_at INTEGER
);
CREATE INDEX IF NOT EXISTS idx_id_mappings_imdb
    ON id_mappings(imdb_id, season_number);
CREATE INDEX IF NOT EXISTS idx_id_mappings_tmdb
    ON id_mappings(tmdb_id, media_type, season_number);
CREATE INDEX IF NOT EXISTS idx_id_mappings_douban
    ON id_mappings(douban_id);

CREATE TABLE IF NOT EXISTS imdb_ratings (
    tconst TEXT PRIMARY KEY,
    average_rating REAL NOT NULL,
    num_votes INTEGER NOT NULL,
    synced_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS image_cache_entries (
    url_hash TEXT PRIMARY KEY,
    url TEXT NOT NULL,
    host TEXT NOT NULL,
    content_type TEXT NOT NULL,
    etag TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    width INTEGER NOT NULL,
    height INTEGER NOT NULL,
    file_path TEXT NOT NULL,
    cached_at INTEGER NOT NULL,
    last_accessed_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_image_cache_lru
    ON image_cache_entries(last_accessed_at);

CREATE TABLE IF NOT EXISTS sync_state (
    dataset TEXT PRIMARY KEY,
    last_sync_at TEXT,
    row_count INTEGER NOT NULL DEFAULT 0,
    status TEXT NOT NULL DEFAULT 'never',
    etag TEXT,
    last_modified TEXT,
    last_error TEXT,
    updated_at INTEGER NOT NULL
);
"""


class SQLiteDatabase:
    """Async SQLite WAL database manager with serialized write lock and concurrent read safety."""

    def __init__(self, db_path: Path) -> None:
        self.db_path = Path(db_path)
        self._conn: aiosqlite.Connection | None = None
        self._write_lock = asyncio.Lock()

    @property
    def conn(self) -> aiosqlite.Connection:
        if self._conn is None:
            raise RuntimeError("SQLiteDatabase is not initialized. Call initialize() first.")
        return self._conn

    @property
    def write_lock(self) -> asyncio.Lock:
        return self._write_lock

    async def initialize(self) -> None:
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        conn = await aiosqlite.connect(str(self.db_path), timeout=30.0)
        conn.row_factory = aiosqlite.Row
        await conn.execute("PRAGMA journal_mode=WAL;")
        await conn.execute("PRAGMA synchronous=NORMAL;")
        await conn.execute("PRAGMA busy_timeout=10000;")
        await conn.execute("PRAGMA foreign_keys=ON;")
        await conn.execute("PRAGMA temp_store=MEMORY;")
        await conn.executescript(SCHEMA_SQL)
        await conn.commit()
        self._conn = conn

    async def close(self) -> None:
        if self._conn is not None:
            try:
                await self._conn.commit()
            finally:
                await self._conn.close()
                self._conn = None

    async def get_journal_mode(self) -> str:
        async with self.conn.execute("PRAGMA journal_mode;") as cursor:
            row = await cursor.fetchone()
            return str(row[0]).lower() if row else "unknown"

    async def check_ready(self) -> tuple[bool, str]:
        if self._conn is None:
            return False, "not_initialized"
        try:
            async with self._conn.execute("SELECT 1;") as cursor:
                row = await cursor.fetchone()
                if not row or row[0] != 1:
                    return False, "query_failed"
            mode = await self.get_journal_mode()
            return True, f"ok ({mode})"
        except Exception as exc:
            return False, f"error: {type(exc).__name__}"

    def get_file_sizes(self) -> tuple[int, int]:
        """Return `(sqlite_db_bytes, sqlite_wal_bytes)` on disk."""
        db_bytes = self.db_path.stat().st_size if self.db_path.exists() else 0
        wal_path = Path(f"{self.db_path}-wal")
        wal_bytes = wal_path.stat().st_size if wal_path.exists() else 0
        return db_bytes, wal_bytes

    async def get_sync_state(self, dataset: str) -> dict | None:
        async with self.conn.execute(
            "SELECT dataset, last_sync_at, row_count, status, etag, last_modified, last_error, updated_at "
            "FROM sync_state WHERE dataset = ?",
            (dataset,),
        ) as cursor:
            row = await cursor.fetchone()
            return dict(row) if row else None

    async def upsert_sync_state(
        self,
        dataset: str,
        *,
        last_sync_at: str | None,
        row_count: int,
        status: str,
        updated_at: int,
        etag: str | None = None,
        last_modified: str | None = None,
        last_error: str | None = None,
    ) -> None:
        async with self._write_lock:
            await self.conn.execute(
                """
                INSERT INTO sync_state (dataset, last_sync_at, row_count, status, etag, last_modified, last_error, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(dataset) DO UPDATE SET
                    last_sync_at = COALESCE(excluded.last_sync_at, sync_state.last_sync_at),
                    row_count = excluded.row_count,
                    status = excluded.status,
                    etag = COALESCE(excluded.etag, sync_state.etag),
                    last_modified = COALESCE(excluded.last_modified, sync_state.last_modified),
                    last_error = excluded.last_error,
                    updated_at = excluded.updated_at
                """,
                (dataset, last_sync_at, row_count, status, etag, last_modified, last_error, updated_at),
            )
            await self.conn.commit()
