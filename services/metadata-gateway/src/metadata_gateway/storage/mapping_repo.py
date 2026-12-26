from __future__ import annotations

from dataclasses import dataclass

from metadata_gateway.core.schemas import utc_now_iso, utc_now_ts
from metadata_gateway.domains.video.schemas import (
    NO_EPISODE_SENTINEL,
    WHOLE_WORK_SEASON_SENTINEL,
    MediaType,
    episode_api_to_db,
    season_api_to_db,
)
from metadata_gateway.storage.db import SQLiteDatabase


@dataclass(slots=True)
class MappingRow:
    mapping_key: str
    imdb_id: str | None
    tmdb_id: int | None
    media_type: str
    season_number: int  # -1=whole work, 0=Specials, >=1=Season N
    episode_number: int  # -1=none
    douban_id: str | None
    tvdb_id: str | None
    source: str
    confidence: float
    verified_at: str
    updated_at: int
    expires_at: int | None


def build_mapping_key(
    *,
    imdb_id: str | None,
    tmdb_id: int | None,
    media_type: str,
    season_db: int,
    episode_db: int,
    douban_id: str | None,
    source: str,
) -> str:
    return f"{imdb_id or ''}|{media_type}:{tmdb_id or ''}|s{season_db}|e{episode_db}|{douban_id or ''}|{source}"


class IdMappingRepository:
    """SQLite WAL repository for verified cross-platform external ID mappings (with season isolation)."""

    def __init__(self, db: SQLiteDatabase) -> None:
        self._db = db

    @staticmethod
    def _row_to_model(row: object) -> MappingRow:
        return MappingRow(
            mapping_key=str(row["mapping_key"]),  # type: ignore[index]
            imdb_id=row["imdb_id"] or None,  # type: ignore[index]
            tmdb_id=int(row["tmdb_id"]) if row["tmdb_id"] is not None else None,  # type: ignore[index]
            media_type=str(row["media_type"] or ""),  # type: ignore[index]
            season_number=int(row["season_number"]),  # type: ignore[index]
            episode_number=int(row["episode_number"]),  # type: ignore[index]
            douban_id=row["douban_id"] or None,  # type: ignore[index]
            tvdb_id=row["tvdb_id"] or None,  # type: ignore[index]
            source=str(row["source"]),  # type: ignore[index]
            confidence=float(row["confidence"]),  # type: ignore[index]
            verified_at=str(row["verified_at"]),  # type: ignore[index]
            updated_at=int(row["updated_at"]),  # type: ignore[index]
            expires_at=int(row["expires_at"]) if row["expires_at"] is not None else None,  # type: ignore[index]
        )

    async def upsert(
        self,
        *,
        imdb_id: str | None = None,
        tmdb_id: int | None = None,
        media_type: MediaType | str | None = None,
        season_number: int | None = None,
        episode_number: int | None = None,
        douban_id: str | None = None,
        tvdb_id: str | None = None,
        source: str,
        confidence: float = 1.0,
        verified_at: str | None = None,
        ttl_seconds: int | None = None,
    ) -> None:
        norm_imdb = imdb_id.strip().lower() if imdb_id and imdb_id.strip() else None
        norm_douban = douban_id.strip() if douban_id and douban_id.strip() else None
        norm_tvdb = tvdb_id.strip() if tvdb_id and tvdb_id.strip() else None
        norm_media = (
            media_type.value if isinstance(media_type, MediaType) else (media_type.strip().lower() if media_type else "")
        )
        season_db = season_api_to_db(season_number)
        episode_db = episode_api_to_db(episode_number)
        now_ts = utc_now_ts()
        ver_at = verified_at or utc_now_iso()
        expires_at = (now_ts + ttl_seconds) if ttl_seconds is not None else None
        key = build_mapping_key(
            imdb_id=norm_imdb,
            tmdb_id=tmdb_id,
            media_type=norm_media,
            season_db=season_db,
            episode_db=episode_db,
            douban_id=norm_douban,
            source=source,
        )

        async with self._db.write_lock:
            await self._db.conn.execute(
                """
                INSERT INTO id_mappings (
                    mapping_key, imdb_id, tmdb_id, media_type, season_number, episode_number,
                    douban_id, tvdb_id, source, confidence, verified_at, updated_at, expires_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(mapping_key) DO UPDATE SET
                    tvdb_id = COALESCE(excluded.tvdb_id, id_mappings.tvdb_id),
                    confidence = MAX(id_mappings.confidence, excluded.confidence),
                    verified_at = excluded.verified_at,
                    updated_at = excluded.updated_at,
                    expires_at = excluded.expires_at
                """,
                (
                    key,
                    norm_imdb,
                    tmdb_id,
                    norm_media,
                    season_db,
                    episode_db,
                    norm_douban,
                    norm_tvdb,
                    source,
                    confidence,
                    ver_at,
                    now_ts,
                    expires_at,
                ),
            )
            await self._db.conn.commit()

    async def bulk_upsert_seed(
        self,
        rows: list[tuple[str | None, int | None, str, int, int, str | None, str | None, str, float]],
    ) -> int:
        """Bulk insert/update offline seed mappings (permanent, expires_at=NULL)."""
        if not rows:
            return 0
        now_ts = utc_now_ts()
        ver_at = utc_now_iso()
        params = []
        for imdb_id, tmdb_id, media_type, season_db, episode_db, douban_id, tvdb_id, source, confidence in rows:
            norm_imdb = imdb_id.strip().lower() if imdb_id and imdb_id.strip() else None
            norm_douban = douban_id.strip() if douban_id and douban_id.strip() else None
            norm_tvdb = tvdb_id.strip() if tvdb_id and tvdb_id.strip() else None
            norm_media = media_type.strip().lower() if media_type else ""
            key = build_mapping_key(
                imdb_id=norm_imdb,
                tmdb_id=tmdb_id,
                media_type=norm_media,
                season_db=season_db,
                episode_db=episode_db,
                douban_id=norm_douban,
                source=source,
            )
            params.append(
                (
                    key,
                    norm_imdb,
                    tmdb_id,
                    norm_media,
                    season_db,
                    episode_db,
                    norm_douban,
                    norm_tvdb,
                    source,
                    confidence,
                    ver_at,
                    now_ts,
                    None,
                )
            )
        async with self._db.write_lock:
            await self._db.conn.executemany(
                """
                INSERT INTO id_mappings (
                    mapping_key, imdb_id, tmdb_id, media_type, season_number, episode_number,
                    douban_id, tvdb_id, source, confidence, verified_at, updated_at, expires_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(mapping_key) DO UPDATE SET
                    tvdb_id = COALESCE(excluded.tvdb_id, id_mappings.tvdb_id),
                    confidence = MAX(id_mappings.confidence, excluded.confidence),
                    verified_at = excluded.verified_at,
                    updated_at = excluded.updated_at
                """,
                params,
            )
            await self._db.conn.commit()
        return len(params)

    async def find_by_imdb(
        self,
        imdb_id: str,
        *,
        season_number: int | None = None,
        include_expired: bool = False,
    ) -> list[MappingRow]:
        season_db = season_api_to_db(season_number)
        args: list[object] = [imdb_id.strip().lower(), season_db]
        where_expr = "imdb_id = ? AND season_number = ?"
        if not include_expired:
            where_expr += " AND (expires_at IS NULL OR expires_at > ?)"
            args.append(utc_now_ts())
        sql = (
            "SELECT mapping_key, imdb_id, tmdb_id, media_type, season_number, episode_number, "
            "douban_id, tvdb_id, source, confidence, verified_at, updated_at, expires_at "
            f"FROM id_mappings WHERE {where_expr} "
            "ORDER BY confidence DESC, updated_at DESC"
        )
        async with self._db.conn.execute(sql, args) as cursor:
            return [self._row_to_model(row) async for row in cursor]

    async def find_by_tmdb(
        self,
        tmdb_id: int,
        media_type: MediaType | str | None,
        *,
        season_number: int | None = None,
        include_expired: bool = False,
    ) -> list[MappingRow]:
        season_db = season_api_to_db(season_number)
        norm_media = (
            media_type.value if isinstance(media_type, MediaType) else (media_type.strip().lower() if media_type else "")
        )
        args: list[object]
        if norm_media:
            where_expr = "tmdb_id = ? AND media_type = ? AND season_number = ?"
            args = [tmdb_id, norm_media, season_db]
        else:
            where_expr = "tmdb_id = ? AND season_number = ?"
            args = [tmdb_id, season_db]
        if not include_expired:
            where_expr += " AND (expires_at IS NULL OR expires_at > ?)"
            args.append(utc_now_ts())
        sql = (
            "SELECT mapping_key, imdb_id, tmdb_id, media_type, season_number, episode_number, "
            "douban_id, tvdb_id, source, confidence, verified_at, updated_at, expires_at "
            f"FROM id_mappings WHERE {where_expr} "
            "ORDER BY confidence DESC, updated_at DESC"
        )
        async with self._db.conn.execute(sql, args) as cursor:
            return [self._row_to_model(row) async for row in cursor]

    async def find_by_douban(
        self,
        douban_id: str,
        *,
        include_expired: bool = False,
    ) -> list[MappingRow]:
        args: list[object] = [douban_id.strip()]
        where_expr = "douban_id = ?"
        if not include_expired:
            where_expr += " AND (expires_at IS NULL OR expires_at > ?)"
            args.append(utc_now_ts())
        sql = (
            "SELECT mapping_key, imdb_id, tmdb_id, media_type, season_number, episode_number, "
            "douban_id, tvdb_id, source, confidence, verified_at, updated_at, expires_at "
            f"FROM id_mappings WHERE {where_expr} "
            "ORDER BY confidence DESC, updated_at DESC"
        )
        async with self._db.conn.execute(sql, args) as cursor:
            return [self._row_to_model(row) async for row in cursor]

    async def find(
        self,
        *,
        imdb_id: str | None = None,
        tmdb_id: int | None = None,
        media_type: MediaType | str | None = None,
        douban_id: str | None = None,
        season_number: int | None = None,
        include_expired: bool = False,
    ) -> list[MappingRow]:
        """Lookup matching mapping rows respecting seasonNumber (-1 for whole work, 0=Specials, >=1=season).

        Callers supplying multiple external IDs MUST validate consistency across per-ID lookups
        (`find_by_imdb`, `find_by_tmdb`, `find_by_douban`) instead of blindly merging OR results.
        """
        seen: set[str] = set()
        merged: list[MappingRow] = []
        if imdb_id:
            for r in await self.find_by_imdb(imdb_id, season_number=season_number, include_expired=include_expired):
                if r.mapping_key not in seen:
                    seen.add(r.mapping_key)
                    merged.append(r)
        if tmdb_id is not None:
            for r in await self.find_by_tmdb(
                tmdb_id, media_type, season_number=season_number, include_expired=include_expired
            ):
                if r.mapping_key not in seen:
                    seen.add(r.mapping_key)
                    merged.append(r)
        if douban_id:
            for r in await self.find_by_douban(douban_id, include_expired=include_expired):
                if r.mapping_key not in seen:
                    seen.add(r.mapping_key)
                    merged.append(r)
        merged.sort(key=lambda r: (r.confidence, r.updated_at), reverse=True)
        return merged

    async def find_seasons_for_work(
        self,
        *,
        imdb_id: str | None = None,
        tmdb_id: int | None = None,
        media_type: MediaType | str | None = None,
    ) -> dict[int, str]:
        """Return `{season_number: douban_id}` for known individual seasons (>=0) of a TV work."""
        clauses: list[str] = []
        args: list[object] = []
        if imdb_id:
            clauses.append("imdb_id = ?")
            args.append(imdb_id.strip().lower())
        if tmdb_id is not None:
            norm_media = media_type.value if isinstance(media_type, MediaType) else str(media_type or "")
            if norm_media:
                clauses.append("(tmdb_id = ? AND media_type = ?)")
                args.extend([tmdb_id, norm_media])
            else:
                clauses.append("tmdb_id = ?")
                args.append(tmdb_id)
        if not clauses:
            return {}
        now_ts = utc_now_ts()
        where_expr = "(" + " OR ".join(clauses) + ") AND season_number >= 0 AND douban_id IS NOT NULL AND (expires_at IS NULL OR expires_at > ?)"
        args.append(now_ts)
        sql = (
            f"SELECT season_number, douban_id FROM id_mappings WHERE {where_expr} "
            "ORDER BY confidence DESC, updated_at DESC"
        )
        mapping: dict[int, str] = {}
        async with self._db.conn.execute(sql, args) as cursor:
            async for row in cursor:
                s_num = int(row["season_number"])
                if s_num not in mapping and row["douban_id"]:
                    mapping[s_num] = str(row["douban_id"])
        return mapping

    async def count_all(self) -> int:
        async with self._db.conn.execute("SELECT COUNT(*) FROM id_mappings") as cursor:
            row = await cursor.fetchone()
            return int(row[0]) if row else 0
