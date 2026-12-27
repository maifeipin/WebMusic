from __future__ import annotations

from collections.abc import AsyncIterator
from datetime import datetime, timezone

from metadata_gateway.core.schemas import MediaRating
from metadata_gateway.storage.db import SQLiteDatabase


class ImdbSyncValidationError(RuntimeError):
    """Raised when incoming IMDb TSV data fails sanity/minimum-row validation."""


def _iso_to_ts(iso_str: str) -> int:
    try:
        dt = datetime.fromisoformat(iso_str.replace("Z", "+00:00"))
        return int(dt.astimezone(timezone.utc).timestamp())
    except ValueError:
        return int(datetime.now(timezone.utc).timestamp())


class ImdbRatingsRepository:
    """Sub-millisecond indexed local IMDb ratings repository with atomic staging-table swap."""

    def __init__(self, db: SQLiteDatabase) -> None:
        self._db = db

    async def get_rating(self, imdb_id: str) -> MediaRating | None:
        tconst = imdb_id.strip().lower()
        async with self._db.conn.execute(
            "SELECT tconst, average_rating, num_votes, synced_at FROM imdb_ratings WHERE tconst = ?",
            (tconst,),
        ) as cursor:
            row = await cursor.fetchone()
            if row is None:
                return None
            synced_at = str(row["synced_at"])
            return MediaRating(
                provider="imdb",
                score=round(float(row["average_rating"]), 1),
                max_score=10.0,
                vote_count=int(row["num_votes"]),
                season_number=None,
                episode_number=None,
                updated_at=_iso_to_ts(synced_at),
                observed_at=synced_at,
                status="ok",
            )

    async def get_ratings_batch(self, imdb_ids: list[str]) -> dict[str, MediaRating]:
        cleaned = sorted({i.strip().lower() for i in imdb_ids if i and i.strip()})
        if not cleaned:
            return {}
        results: dict[str, MediaRating] = {}
        chunk_size = 500
        for start in range(0, len(cleaned), chunk_size):
            chunk = cleaned[start : start + chunk_size]
            placeholders = ",".join("?" for _ in chunk)
            sql = f"SELECT tconst, average_rating, num_votes, synced_at FROM imdb_ratings WHERE tconst IN ({placeholders})"
            async with self._db.conn.execute(sql, chunk) as cursor:
                async for row in cursor:
                    synced_at = str(row["synced_at"])
                    tconst = str(row["tconst"])
                    results[tconst] = MediaRating(
                        provider="imdb",
                        score=round(float(row["average_rating"]), 1),
                        max_score=10.0,
                        vote_count=int(row["num_votes"]),
                        season_number=None,
                        episode_number=None,
                        updated_at=_iso_to_ts(synced_at),
                        observed_at=synced_at,
                        status="ok",
                    )
        return results

    async def count_rows(self) -> int:
        async with self._db.conn.execute("SELECT COUNT(*) FROM imdb_ratings") as cursor:
            row = await cursor.fetchone()
            return int(row[0]) if row else 0

    async def replace_all_atomic(
        self,
        batches: AsyncIterator[list[tuple[str, float, int, str]]],
        *,
        min_valid_rows: int,
        prev_valid_rows: int = 0,
        min_retention_ratio: float = 0.90,
    ) -> int:
        """Load incoming IMDb TSV batches into a staging table, then atomically swap into `imdb_ratings`.

        Validates:
        - Actual UNIQUE row count inside `imdb_ratings_staging` >= `min_valid_rows`
        - When `prev_valid_rows > 0`, actual UNIQUE row count >= `int(prev_valid_rows * min_retention_ratio)`
          to prevent partial/truncated upstream files from replacing healthy data.
        Existing `imdb_ratings` stays 100% readable while staging runs, and is completely untouched
        if streaming, gzip EOF, header, or row-count validation fails.
        """
        async with self._db.write_lock:
            await self._db.conn.execute("DROP TABLE IF EXISTS imdb_ratings_staging;")
            await self._db.conn.execute(
                """
                CREATE TABLE imdb_ratings_staging (
                    tconst TEXT PRIMARY KEY,
                    average_rating REAL NOT NULL,
                    num_votes INTEGER NOT NULL,
                    synced_at TEXT NOT NULL
                );
                """
            )
            await self._db.conn.commit()

        try:
            async for batch in batches:
                if not batch:
                    continue
                async with self._db.write_lock:
                    await self._db.conn.executemany(
                        """
                        INSERT OR REPLACE INTO imdb_ratings_staging (tconst, average_rating, num_votes, synced_at)
                        VALUES (?, ?, ?, ?)
                        """,
                        batch,
                    )
                    await self._db.conn.commit()

            # Verify actual UNIQUE row count in staging table (resistant to duplicate tconst inflation)
            async with self._db.conn.execute("SELECT COUNT(*) FROM imdb_ratings_staging;") as cursor:
                row = await cursor.fetchone()
                unique_rows = int(row[0]) if row else 0

            if unique_rows < min_valid_rows:
                raise ImdbSyncValidationError(
                    f"IMDb TSV sync produced only {unique_rows} unique rows, below safety threshold {min_valid_rows}."
                )

            if prev_valid_rows > 0 and min_retention_ratio > 0:
                min_expected = int(prev_valid_rows * min_retention_ratio)
                if unique_rows < min_expected:
                    raise ImdbSyncValidationError(
                        f"IMDb TSV unique row count dropped sharply from {prev_valid_rows} to {unique_rows} "
                        f"(below {int(min_retention_ratio * 100)}% retention threshold {min_expected})."
                    )

            # Atomic swap inside single transaction
            async with self._db.write_lock:
                await self._db.conn.execute("BEGIN IMMEDIATE;")
                try:
                    await self._db.conn.execute("DROP TABLE IF EXISTS imdb_ratings_old;")
                    await self._db.conn.execute("ALTER TABLE imdb_ratings RENAME TO imdb_ratings_old;")
                    await self._db.conn.execute("ALTER TABLE imdb_ratings_staging RENAME TO imdb_ratings;")
                    await self._db.conn.execute("DROP TABLE imdb_ratings_old;")
                    await self._db.conn.commit()
                except BaseException:
                    await self._db.conn.rollback()
                    raise
            return unique_rows
        except BaseException:
            # Clean up staging table without ever touching live imdb_ratings
            async with self._db.write_lock:
                await self._db.conn.execute("DROP TABLE IF EXISTS imdb_ratings_staging;")
                await self._db.conn.commit()
            raise
