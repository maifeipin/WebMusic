from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any

from fastapi import HTTPException

from metadata_gateway.core.schemas import (
    ArtworkItem,
    ErrorDetail,
    ErrorResponse,
    ExternalIds,
    MediaImageType,
    MediaRating,
    ResponseMeta,
    utc_now_iso,
    utc_now_ts,
)
from metadata_gateway.domains.video.schemas import (
    IdMappingEvidence,
    MediaType,
    SearchMediaType,
    SeasonDetail,
    VideoMetadataResponse,
    VideoRatingBatchItemResponse,
    VideoRatingsBatchRequest,
    VideoRatingsBatchResponse,
    VideoResolveResponse,
    VideoSearchResponse,
    WorkType,
    episode_api_to_db,
    season_api_to_db,
    season_db_to_api,
)
from metadata_gateway.providers.base import (
    ProviderError,
    ProviderNotFoundError,
    ProviderRateLimitError,
    ProviderTimeoutError,
    ProviderUnconfiguredError,
    build_canonical_urls,
    build_proxy_url,
)
from metadata_gateway.providers.douban.base import (
    DoubanBlockedError,
    DoubanCircuitOpenError,
    DoubanSubjectData,
)
from metadata_gateway.storage.mapping_repo import MappingRow


def _raise_structured_error(
    status_code: int,
    code: str,
    message: str,
    *,
    details: dict[str, Any] | None = None,
    meta: ResponseMeta | None = None,
) -> None:
    payload = ErrorResponse(
        error=ErrorDetail(code=code, message=message, details=details),
        meta=meta,
    ).model_dump(by_alias=True)
    raise HTTPException(status_code=status_code, detail=payload)


def _raise_conflict_error(message: str, conflicts: list[dict[str, Any]]) -> None:
    _raise_structured_error(
        409,
        "EXTERNAL_ID_CONFLICT",
        message,
        details={"conflicts": conflicts},
        meta=ResponseMeta(
            fetched_at=utc_now_iso(),
            cache_hit=False,
            stale=False,
            degraded=False,
            warnings=["external_id_conflict"],
        ),
    )


def _are_supplied_ids_connected(
    supplied_nodes: set[str],
    confirmed_edges: set[tuple[str, str]],
) -> bool:
    """Return True iff all supplied external ID types are positively verified to belong to one work."""
    if len(supplied_nodes) <= 1:
        return True
    adjacency: dict[str, set[str]] = {n: set() for n in supplied_nodes}
    for a, b in confirmed_edges:
        if a in adjacency and b in adjacency:
            adjacency[a].add(b)
            adjacency[b].add(a)
        else:
            # Allow transitive link through an intermediate node (e.g. douban <-> imdb <-> tmdb)
            adjacency.setdefault(a, set()).add(b)
            adjacency.setdefault(b, set()).add(a)
    start = next(iter(supplied_nodes))
    visited: set[str] = set()
    stack = [start]
    while stack:
        cur = stack.pop()
        if cur in visited:
            continue
        visited.add(cur)
        stack.extend(adjacency.get(cur, set()) - visited)
    return supplied_nodes.issubset(visited)


@dataclass(slots=True)
class _LocalIdentityCheck:
    imdb_rows: list[MappingRow] = field(default_factory=list)
    imdb_whole_rows: list[MappingRow] = field(default_factory=list)
    tmdb_rows: list[MappingRow] = field(default_factory=list)
    tmdb_whole_rows: list[MappingRow] = field(default_factory=list)
    douban_rows: list[MappingRow] = field(default_factory=list)
    supplied_nodes: set[str] = field(default_factory=set)
    confirmed_edges: set[tuple[str, str]] = field(default_factory=set)
    conflicts: list[dict[str, Any]] = field(default_factory=list)

    def all_rows_deduped(self) -> list[MappingRow]:
        seen: set[str] = set()
        out: list[MappingRow] = []
        for bucket in (self.imdb_rows, self.tmdb_rows, self.douban_rows):
            for r in bucket:
                if r.mapping_key not in seen:
                    seen.add(r.mapping_key)
                    out.append(r)
        out.sort(key=lambda r: (r.confidence, r.updated_at), reverse=True)
        return out

    @property
    def is_multi_id(self) -> bool:
        return len(self.supplied_nodes) > 1

    def is_confirmed(self) -> bool:
        return _are_supplied_ids_connected(self.supplied_nodes, self.confirmed_edges)


@dataclass(slots=True)
class _DoubanFetchOutcome:
    data: DoubanSubjectData | None
    cache_hit: bool = False
    stale: bool = False
    provider_label: str | None = None
    warning: str | None = None
    failed: bool = False


class VideoMetadataService:
    """Single source of truth for video search, ID resolution, metadata aggregation, and batch ratings.

    Shared identically by FastAPI HTTP routes and FastMCP AI tools.
    """

    def __init__(self, runtime: Any) -> None:
        self._rt = runtime

    # ------------------------------------------------------------------
    # Unified External ID Consistency Validation (P0 guard)
    # ------------------------------------------------------------------
    async def _validate_local_ids(
        self,
        *,
        imdb_id: str | None = None,
        tmdb_id: int | None = None,
        douban_id: str | None = None,
        media_type: MediaType | None = None,
        season_number: int | None = None,
    ) -> _LocalIdentityCheck:
        """Query each supplied external ID independently and detect cross-work or cross-season conflicts."""
        check = _LocalIdentityCheck()
        supplied_mt = media_type.value if media_type else None
        season_db = season_api_to_db(season_number)

        if imdb_id:
            check.supplied_nodes.add("imdb")
            check.imdb_rows = await self._rt.mapping_repo.find_by_imdb(imdb_id, season_number=season_number)
            check.imdb_whole_rows = (
                check.imdb_rows
                if season_number is None
                else await self._rt.mapping_repo.find_by_imdb(imdb_id, season_number=None)
            )
        if tmdb_id is not None:
            check.supplied_nodes.add("tmdb")
            check.tmdb_rows = await self._rt.mapping_repo.find_by_tmdb(tmdb_id, media_type, season_number=season_number)
            check.tmdb_whole_rows = (
                check.tmdb_rows
                if season_number is None
                else await self._rt.mapping_repo.find_by_tmdb(tmdb_id, media_type, season_number=None)
            )
        if douban_id:
            check.supplied_nodes.add("douban")
            check.douban_rows = await self._rt.mapping_repo.find_by_douban(douban_id)

        # 1. imdb_id vs tmdb_id (work-level + season-level, deduplicated when season_number is None)
        if imdb_id and tmdb_id is not None:
            imdb_check_rows = check.imdb_rows if season_number is None else [*check.imdb_rows, *check.imdb_whole_rows]
            for row in imdb_check_rows:
                if row.tmdb_id is not None:
                    mt_mismatch = bool(row.media_type and supplied_mt and row.media_type != supplied_mt)
                    if row.tmdb_id != tmdb_id or mt_mismatch:
                        check.conflicts.append(
                            {
                                "reason": "imdb_maps_to_different_tmdb",
                                "imdbId": imdb_id,
                                "expectedTmdbId": row.tmdb_id,
                                "expectedMediaType": row.media_type or None,
                                "suppliedTmdbId": tmdb_id,
                                "suppliedMediaType": supplied_mt,
                                "source": row.source,
                            }
                        )
                    else:
                        check.confirmed_edges.add(("imdb", "tmdb"))

            tmdb_check_rows = check.tmdb_rows if season_number is None else [*check.tmdb_rows, *check.tmdb_whole_rows]
            for row in tmdb_check_rows:
                if row.imdb_id:
                    if row.imdb_id != imdb_id:
                        check.conflicts.append(
                            {
                                "reason": "tmdb_maps_to_different_imdb",
                                "tmdbId": tmdb_id,
                                "mediaType": supplied_mt,
                                "expectedImdbId": row.imdb_id,
                                "suppliedImdbId": imdb_id,
                                "source": row.source,
                            }
                        )
                    else:
                        check.confirmed_edges.add(("imdb", "tmdb"))

            # Cross-check if imdb and tmdb independently map to disjoint Douban IDs at same season
            imdb_doubans = {r.douban_id for r in check.imdb_rows if r.douban_id}
            tmdb_doubans = {r.douban_id for r in check.tmdb_rows if r.douban_id}
            if imdb_doubans and tmdb_doubans and imdb_doubans.isdisjoint(tmdb_doubans):
                check.conflicts.append(
                    {
                        "reason": "imdb_and_tmdb_map_to_different_douban",
                        "imdbId": imdb_id,
                        "tmdbId": tmdb_id,
                        "seasonNumber": season_number,
                        "imdbDoubanIds": sorted(imdb_doubans),
                        "tmdbDoubanIds": sorted(tmdb_doubans),
                    }
                )

        # 2. imdb_id vs douban_id
        if imdb_id and douban_id:
            for row in check.imdb_rows:
                if row.douban_id:
                    if row.douban_id != douban_id:
                        check.conflicts.append(
                            {
                                "reason": "imdb_maps_to_different_douban",
                                "imdbId": imdb_id,
                                "seasonNumber": season_number,
                                "expectedDoubanId": row.douban_id,
                                "suppliedDoubanId": douban_id,
                                "source": row.source,
                            }
                        )
                    else:
                        check.confirmed_edges.add(("imdb", "douban"))
            for row in check.douban_rows:
                if row.imdb_id:
                    if row.imdb_id != imdb_id:
                        check.conflicts.append(
                            {
                                "reason": "douban_maps_to_different_imdb",
                                "doubanId": douban_id,
                                "expectedImdbId": row.imdb_id,
                                "suppliedImdbId": imdb_id,
                                "source": row.source,
                            }
                        )
                    else:
                        check.confirmed_edges.add(("imdb", "douban"))

        # 3. tmdb_id vs douban_id
        if tmdb_id is not None and douban_id:
            for row in check.tmdb_rows:
                if row.douban_id:
                    if row.douban_id != douban_id:
                        check.conflicts.append(
                            {
                                "reason": "tmdb_maps_to_different_douban",
                                "tmdbId": tmdb_id,
                                "mediaType": supplied_mt,
                                "seasonNumber": season_number,
                                "expectedDoubanId": row.douban_id,
                                "suppliedDoubanId": douban_id,
                                "source": row.source,
                            }
                        )
                    else:
                        check.confirmed_edges.add(("tmdb", "douban"))
            for row in check.douban_rows:
                if row.tmdb_id is not None:
                    mt_mismatch = bool(row.media_type and supplied_mt and row.media_type != supplied_mt)
                    if row.tmdb_id != tmdb_id or mt_mismatch:
                        check.conflicts.append(
                            {
                                "reason": "douban_maps_to_different_tmdb",
                                "doubanId": douban_id,
                                "expectedTmdbId": row.tmdb_id,
                                "expectedMediaType": row.media_type or None,
                                "suppliedTmdbId": tmdb_id,
                                "suppliedMediaType": supplied_mt,
                                "source": row.source,
                            }
                        )
                    else:
                        check.confirmed_edges.add(("tmdb", "douban"))

        # 4. Explicit seasonNumber vs known season-specific douban_id
        if douban_id and season_number is not None and check.douban_rows:
            known_seasons = {r.season_number for r in check.douban_rows if r.season_number >= 0}
            if known_seasons and season_db not in known_seasons:
                check.conflicts.append(
                    {
                        "reason": "douban_season_mismatch",
                        "doubanId": douban_id,
                        "expectedSeasonNumbers": sorted(known_seasons),
                        "suppliedSeasonNumber": season_number,
                    }
                )

        return check

    # ------------------------------------------------------------------
    # Internal separated Douban subject/rating cache (7-day TTL)
    # ------------------------------------------------------------------
    async def _fetch_douban_subject(self, douban_id: str, *, refresh: bool = False) -> _DoubanFetchOutcome:
        provider = self._rt.douban_provider
        cache_key = f"video:douban_subject:{douban_id}"
        existing = await self._rt.cache_repo.get(cache_key)

        if not refresh and existing is not None and existing.is_fresh() and not existing.is_negative:
            self._rt.metrics.record_cache_hit()
            return _DoubanFetchOutcome(
                data=DoubanSubjectData.from_cache_dict(existing.payload),
                cache_hit=True,
                stale=False,
                provider_label="douban_cache",
            )

        if provider is None or not provider.enabled:
            if existing is not None and not existing.is_negative:
                return _DoubanFetchOutcome(
                    data=DoubanSubjectData.from_cache_dict(existing.payload),
                    cache_hit=True,
                    stale=True,
                    provider_label="douban_cache",
                    warning="douban_disabled",
                    failed=True,
                )
            return _DoubanFetchOutcome(data=None, warning="douban_disabled", failed=True)

        self._rt.metrics.record_cache_miss()

        async def _do_fetch() -> _DoubanFetchOutcome:
            try:
                subj = await provider.get_subject(douban_id)
                ttl_sec = self._rt.settings.cache_ttl_douban_rating_days * 86400
                await self._rt.cache_repo.put(
                    cache_key=cache_key,
                    cache_kind="rating",
                    payload=subj.to_cache_dict(),
                    ttl_seconds=ttl_sec,
                    degraded=False,
                    is_negative=False,
                    preserve_valid_cache=True,
                )
                return _DoubanFetchOutcome(
                    data=subj,
                    cache_hit=False,
                    stale=False,
                    provider_label=provider.provider_name,
                )
            except DoubanCircuitOpenError:
                warning = "douban_circuit_open"
            except DoubanBlockedError:
                warning = "douban_blocked"
            except ProviderTimeoutError:
                warning = "douban_timeout"
            except ProviderNotFoundError:
                return _DoubanFetchOutcome(data=None, warning="douban_not_found", failed=False)
            except ProviderError:
                warning = "douban_unavailable"

            if existing is not None and not existing.is_negative:
                return _DoubanFetchOutcome(
                    data=DoubanSubjectData.from_cache_dict(existing.payload),
                    cache_hit=True,
                    stale=True,
                    provider_label="douban_cache",
                    warning=warning,
                    failed=True,
                )
            return _DoubanFetchOutcome(data=None, warning=warning, failed=True)

        outcome, _ = await self._rt.singleflight.do(f"sf:{cache_key}:r={int(refresh)}", _do_fetch)
        return outcome

    # ------------------------------------------------------------------
    # 1. GET /v1/videos/search (NEVER queries Douban detail pages)
    # ------------------------------------------------------------------
    async def search(
        self,
        *,
        query: str,
        year: int | None = None,
        media_type: SearchMediaType = SearchMediaType.ANY,
        limit: int = 5,
        lang: str = "zh-CN",
        refresh: bool = False,
    ) -> VideoSearchResponse:
        norm_q = query.strip()
        cache_key = f"video:search:{media_type.value}:{lang}:{year or ''}:{limit}:{norm_q.lower()}"
        existing = await self._rt.cache_repo.get(cache_key)

        if not refresh and existing is not None and existing.is_fresh():
            self._rt.metrics.record_cache_hit()
            resp = VideoSearchResponse.model_validate(existing.payload)
            resp.meta.cache_hit = True
            resp.meta.stale = False
            return resp

        self._rt.metrics.record_cache_miss()

        async def _execute() -> VideoSearchResponse:
            async with self._rt.search_sem:
                providers_used: list[str] = []
                failed_providers: list[str] = []
                warnings: list[str] = []
                try:
                    candidates = await self._rt.tmdb_provider.search(
                        norm_q,
                        year=year,
                        media_type=media_type,
                        limit=limit,
                        lang=lang,
                    )
                    providers_used.append("tmdb")
                except ProviderError as exc:
                    failed_providers.append("tmdb")
                    warning = "tmdb_timeout" if isinstance(exc, ProviderTimeoutError) else exc.code.lower()
                    warnings.append(warning)
                    if existing is not None and not existing.is_negative:
                        stale_resp = VideoSearchResponse.model_validate(existing.payload)
                        stale_resp.meta.cache_hit = True
                        stale_resp.meta.stale = True
                        stale_resp.meta.degraded = True
                        stale_resp.meta.failed_providers = list(dict.fromkeys([*stale_resp.meta.failed_providers, "tmdb"]))
                        stale_resp.meta.warnings = list(dict.fromkeys([*stale_resp.meta.warnings, warning]))
                        return stale_resp

                    meta = ResponseMeta(
                        fetched_at=utc_now_iso(),
                        cache_hit=False,
                        stale=False,
                        degraded=True,
                        providers_used=[],
                        failed_providers=failed_providers,
                        warnings=warnings,
                    )
                    if isinstance(exc, ProviderTimeoutError):
                        _raise_structured_error(504, "UPSTREAM_TIMEOUT", str(exc), details={"failedProviders": failed_providers}, meta=meta)
                    if isinstance(exc, ProviderRateLimitError):
                        _raise_structured_error(429, "UPSTREAM_RATE_LIMITED", str(exc), details={"failedProviders": failed_providers}, meta=meta)
                    if isinstance(exc, ProviderUnconfiguredError):
                        _raise_structured_error(503, "PROVIDER_UNCONFIGURED", str(exc), details={"failedProviders": failed_providers}, meta=meta)
                    _raise_structured_error(502, "UPSTREAM_UNAVAILABLE", str(exc), details={"failedProviders": failed_providers}, meta=meta)

                imdb_ids_to_lookup: list[str] = []
                wikidata_hit = False
                for cand in candidates:
                    if cand.tmdb_id is not None:
                        rows = await self._rt.mapping_repo.find_by_tmdb(
                            cand.tmdb_id,
                            cand.media_type,
                            season_number=None,
                        )
                        for row in rows:
                            wikidata_hit = True
                            if row.imdb_id and not cand.imdb_id:
                                cand.imdb_id = row.imdb_id
                            if row.douban_id and not cand.douban_id:
                                cand.douban_id = row.douban_id
                    if cand.imdb_id:
                        imdb_ids_to_lookup.append(cand.imdb_id)

                if wikidata_hit:
                    providers_used.append("wikidata_local")

                if imdb_ids_to_lookup:
                    imdb_ratings = await self._rt.imdb_repo.get_ratings_batch(imdb_ids_to_lookup)
                    if imdb_ratings:
                        providers_used.append("imdb_local")
                    for cand in candidates:
                        if cand.imdb_id and cand.imdb_id in imdb_ratings:
                            cand.ratings.insert(0, imdb_ratings[cand.imdb_id])

                is_empty = len(candidates) == 0
                if is_empty:
                    warnings.append("no_results")

                now_iso = utc_now_iso()
                resp = VideoSearchResponse(
                    query=norm_q,
                    year=year,
                    media_type=media_type,
                    total=len(candidates),
                    items=candidates,
                    meta=ResponseMeta(
                        fetched_at=now_iso,
                        cache_hit=False,
                        stale=False,
                        degraded=False,
                        providers_used=providers_used,
                        failed_providers=failed_providers,
                        warnings=warnings,
                    ),
                )
                ttl_sec = (
                    self._rt.settings.cache_ttl_negative_hours * 3600
                    if is_empty
                    else self._rt.settings.cache_ttl_search_hours * 3600
                )
                await self._rt.cache_repo.put(
                    cache_key=cache_key,
                    cache_kind="negative" if is_empty else "search",
                    payload=resp.model_dump(by_alias=True),
                    ttl_seconds=ttl_sec,
                    degraded=False,
                    is_negative=is_empty,
                    fetched_at=now_iso,
                    preserve_valid_cache=True,
                )
                return resp

        result, _ = await self._rt.singleflight.do(f"sf:{cache_key}:r={int(refresh)}", _execute)
        return result

    # ------------------------------------------------------------------
    # 2. GET /v1/videos/resolve (Independent IMDb <-> TMDB <-> Douban ID mapping)
    # ------------------------------------------------------------------
    async def resolve_ids(
        self,
        *,
        imdb_id: str | None = None,
        tmdb_id: int | None = None,
        douban_id: str | None = None,
        media_type: MediaType | None = None,
        season_number: int | None = None,
        episode_number: int | None = None,
        refresh: bool = False,
    ) -> VideoResolveResponse:
        # Always run local identity consistency check BEFORE reading cache or merging rows!
        local_check = await self._validate_local_ids(
            imdb_id=imdb_id,
            tmdb_id=tmdb_id,
            douban_id=douban_id,
            media_type=media_type,
            season_number=season_number,
        )
        if local_check.conflicts:
            _raise_conflict_error(
                "Supplied external IDs refer to different works or seasons.",
                local_check.conflicts,
            )

        season_db = season_api_to_db(season_number)
        episode_db = episode_api_to_db(episode_number)
        mt_key = media_type.value if media_type else ""
        cache_key = f"video:resolve:i={imdb_id or ''}:t={mt_key}:{tmdb_id or ''}:d={douban_id or ''}:s={season_db}:e={episode_db}"
        existing = await self._rt.cache_repo.get(cache_key)

        if not refresh and existing is not None and existing.is_fresh():
            self._rt.metrics.record_cache_hit()
            resp = VideoResolveResponse.model_validate(existing.payload)
            resp.meta.cache_hit = True
            resp.meta.stale = False
            return resp

        self._rt.metrics.record_cache_miss()

        async def _execute() -> VideoResolveResponse:
            async with self._rt.metadata_sem:
                res_imdb = imdb_id
                res_tmdb = tmdb_id
                res_douban = douban_id
                res_tvdb: str | None = None
                res_mt = media_type
                eff_season = season_number

                confirmed_edges: set[tuple[str, str]] = set(local_check.confirmed_edges)
                supplied_nodes = set(local_check.supplied_nodes)

                providers_used: list[str] = []
                failed_providers: list[str] = []
                warnings: list[str] = []
                evidences: list[IdMappingEvidence] = []
                seen_ev: set[tuple[str, str, int | None]] = set()
                mapping_ttl = self._rt.settings.cache_ttl_id_mapping_days * 86400

                def _add_evidence(
                    target: str,
                    ext_id: str,
                    *,
                    ev_mt: MediaType | None,
                    ev_season: int | None,
                    source: str,
                    confidence: float,
                    verified_at: str,
                ) -> None:
                    sig = (target, ext_id, ev_season)
                    if sig in seen_ev:
                        return
                    seen_ev.add(sig)
                    evidences.append(
                        IdMappingEvidence(
                            target_provider=target,  # type: ignore[arg-type]
                            external_id=ext_id,
                            media_type=ev_mt,
                            season_number=ev_season,
                            episode_number=episode_number,
                            source=source,
                            confidence=confidence,
                            verified_at=verified_at,
                        )
                    )

                async def _verify_and_absorb_local(*, allow_fill_missing: bool) -> None:
                    nonlocal res_imdb, res_tmdb, res_douban, res_tvdb, res_mt, eff_season
                    chk = await self._validate_local_ids(
                        imdb_id=res_imdb,
                        tmdb_id=res_tmdb,
                        douban_id=res_douban,
                        media_type=res_mt,
                        season_number=eff_season,
                    )
                    if chk.conflicts:
                        _raise_conflict_error(
                            "External IDs conflict with verified local mappings.",
                            chk.conflicts,
                        )
                    confirmed_edges.update(chk.confirmed_edges)

                    rows = chk.all_rows_deduped()
                    if not rows:
                        return
                    if "wikidata_local" not in providers_used:
                        providers_used.append("wikidata_local")

                    # Only fill missing IDs if supplied multi-IDs are already confirmed consistent!
                    can_fill = allow_fill_missing and _are_supplied_ids_connected(supplied_nodes, confirmed_edges)
                    for row in rows:
                        row_season = season_db_to_api(row.season_number)
                        if douban_id and season_number is None and eff_season is None and row_season is not None:
                            eff_season = row_season
                        row_mt = MediaType(row.media_type) if row.media_type in ("movie", "tv") else None
                        if can_fill:
                            if res_mt is None and row_mt is not None:
                                res_mt = row_mt
                            if res_imdb is None and row.imdb_id:
                                res_imdb = row.imdb_id
                            if res_tmdb is None and row.tmdb_id is not None:
                                res_tmdb = row.tmdb_id
                            if res_douban is None and row.douban_id:
                                res_douban = row.douban_id
                            if res_tvdb is None and row.tvdb_id:
                                res_tvdb = row.tvdb_id

                        if row.imdb_id and (can_fill or row.imdb_id == res_imdb):
                            _add_evidence(
                                "imdb",
                                row.imdb_id,
                                ev_mt=row_mt or res_mt,
                                ev_season=row_season,
                                source=row.source,
                                confidence=row.confidence,
                                verified_at=row.verified_at,
                            )
                        if row.tmdb_id is not None and (can_fill or row.tmdb_id == res_tmdb):
                            _add_evidence(
                                "tmdb",
                                str(row.tmdb_id),
                                ev_mt=row_mt or res_mt,
                                ev_season=row_season,
                                source=row.source,
                                confidence=row.confidence,
                                verified_at=row.verified_at,
                            )
                        if row.douban_id and (can_fill or row.douban_id == res_douban):
                            _add_evidence(
                                "douban",
                                row.douban_id,
                                ev_mt=row_mt or res_mt,
                                ev_season=row_season,
                                source=row.source,
                                confidence=row.confidence,
                                verified_at=row.verified_at,
                            )
                        if row.tvdb_id and can_fill:
                            _add_evidence(
                                "tvdb",
                                row.tvdb_id,
                                ev_mt=row_mt or res_mt,
                                ev_season=row_season,
                                source=row.source,
                                confidence=row.confidence,
                                verified_at=row.verified_at,
                            )

                # Step 1: Absorb already-consistent local SQLite mappings
                await _verify_and_absorb_local(allow_fill_missing=True)

                # Season work-level IMDb/TMDB inheritance (never mixes whole-work Douban ID into a season)
                if (
                    eff_season is not None
                    and _are_supplied_ids_connected(supplied_nodes, confirmed_edges)
                    and (res_imdb is None or res_tmdb is None)
                ):
                    whole_chk = await self._validate_local_ids(
                        imdb_id=res_imdb,
                        tmdb_id=res_tmdb,
                        media_type=res_mt,
                        season_number=None,
                    )
                    if whole_chk.conflicts:
                        _raise_conflict_error(
                            "Season work-level external IDs conflict with verified mappings.",
                            whole_chk.conflicts,
                        )
                    for row in whole_chk.all_rows_deduped():
                        if "wikidata_local" not in providers_used:
                            providers_used.append("wikidata_local")
                        row_mt = MediaType(row.media_type) if row.media_type in ("movie", "tv") else None
                        if res_mt is None and row_mt is not None:
                            res_mt = row_mt
                        if res_imdb is None and row.imdb_id:
                            res_imdb = row.imdb_id
                            _add_evidence(
                                "imdb",
                                row.imdb_id,
                                ev_mt=res_mt,
                                ev_season=None,
                                source=row.source,
                                confidence=row.confidence,
                                verified_at=row.verified_at,
                            )
                        if res_tmdb is None and row.tmdb_id is not None:
                            res_tmdb = row.tmdb_id
                            _add_evidence(
                                "tmdb",
                                str(row.tmdb_id),
                                ev_mt=res_mt,
                                ev_season=None,
                                source=row.source,
                                confidence=row.confidence,
                                verified_at=row.verified_at,
                            )
                        if res_tvdb is None and row.tvdb_id:
                            res_tvdb = row.tvdb_id

                # Step 2: Upstream verification & missing-ID resolution via Douban (only when caller supplied doubanId)
                need_douban_verify = bool(
                    res_douban
                    and "douban" in supplied_nodes
                    and (
                        res_imdb is None
                        or ("imdb" in supplied_nodes and ("imdb", "douban") not in confirmed_edges)
                        or ("tmdb" in supplied_nodes and not _are_supplied_ids_connected(supplied_nodes, confirmed_edges))
                    )
                )
                if need_douban_verify and res_douban:
                    db_out = await self._fetch_douban_subject(res_douban, refresh=refresh)
                    if db_out.provider_label and db_out.provider_label not in providers_used:
                        providers_used.append(db_out.provider_label)
                    if db_out.failed:
                        failed_providers.append("douban")
                    if db_out.warning:
                        warnings.append(db_out.warning)
                    if db_out.data and db_out.data.imdb_id:
                        douban_imdb = db_out.data.imdb_id
                        if imdb_id and douban_imdb != imdb_id:
                            _raise_conflict_error(
                                "Douban subject maps to a different IMDb ID than supplied.",
                                [
                                    {
                                        "reason": "douban_upstream_imdb_mismatch",
                                        "doubanId": res_douban,
                                        "expectedImdbId": douban_imdb,
                                        "suppliedImdbId": imdb_id,
                                        "source": db_out.provider_label or "douban_direct",
                                    }
                                ],
                            )
                        if res_imdb is not None and douban_imdb != res_imdb:
                            _raise_conflict_error(
                                "Douban subject IMDb ID conflicts with resolved IMDb ID.",
                                [
                                    {
                                        "reason": "douban_resolved_imdb_mismatch",
                                        "doubanId": res_douban,
                                        "expectedImdbId": douban_imdb,
                                        "resolvedImdbId": res_imdb,
                                    }
                                ],
                            )
                        res_imdb = douban_imdb
                        confirmed_edges.add(("imdb", "douban"))
                        if res_mt is None and db_out.data.media_type_hint in ("movie", "tv"):
                            res_mt = MediaType(db_out.data.media_type_hint)
                        now_iso = utc_now_iso()
                        _add_evidence(
                            "imdb",
                            res_imdb,
                            ev_mt=res_mt,
                            ev_season=eff_season,
                            source=db_out.provider_label or "douban_direct",
                            confidence=0.95,
                            verified_at=now_iso,
                        )
                        # Persist ONLY the authoritative (douban_id <-> douban_imdb) pair, never unverified tmdb_id!
                        await self._rt.mapping_repo.upsert(
                            imdb_id=res_imdb,
                            tmdb_id=None,
                            media_type=res_mt,
                            season_number=eff_season,
                            episode_number=episode_number,
                            douban_id=res_douban,
                            source=db_out.provider_label or "douban_direct",
                            confidence=0.95,
                            verified_at=now_iso,
                            ttl_seconds=mapping_ttl,
                        )
                        await _verify_and_absorb_local(allow_fill_missing=True)

                # Step 3: Upstream TMDB authoritative verification & IMDb <-> TMDB resolution
                need_tmdb_check = (
                    res_tmdb is None
                    or res_imdb is None
                    or (
                        {"imdb", "tmdb"}.issubset(supplied_nodes)
                        and not _are_supplied_ids_connected({"imdb", "tmdb"}, confirmed_edges)
                    )
                )
                if self._rt.tmdb_provider.configured and need_tmdb_check:
                    if res_tmdb is not None and res_mt is not None:
                        try:
                            ext = await self._rt.tmdb_provider.get_external_ids(res_tmdb, res_mt)
                            if "tmdb" not in providers_used:
                                providers_used.append("tmdb")
                            if ext.imdb_id:
                                if res_imdb is not None and ext.imdb_id != res_imdb:
                                    _raise_conflict_error(
                                        "TMDB work maps to a different IMDb ID than supplied/resolved.",
                                        [
                                            {
                                                "reason": "tmdb_upstream_imdb_mismatch",
                                                "tmdbId": res_tmdb,
                                                "mediaType": res_mt.value,
                                                "expectedImdbId": ext.imdb_id,
                                                "suppliedImdbId": res_imdb,
                                                "source": "tmdb_external_ids",
                                            }
                                        ],
                                    )
                                res_imdb = ext.imdb_id
                                res_tvdb = res_tvdb or ext.tvdb_id
                                confirmed_edges.add(("imdb", "tmdb"))
                                now_iso = utc_now_iso()
                                _add_evidence(
                                    "imdb",
                                    res_imdb,
                                    ev_mt=res_mt,
                                    ev_season=None,
                                    source="tmdb_external_ids",
                                    confidence=1.0,
                                    verified_at=now_iso,
                                )
                                await self._rt.mapping_repo.upsert(
                                    imdb_id=res_imdb,
                                    tmdb_id=res_tmdb,
                                    media_type=res_mt,
                                    season_number=None,
                                    tvdb_id=res_tvdb,
                                    source="tmdb_external_ids",
                                    confidence=1.0,
                                    verified_at=now_iso,
                                    ttl_seconds=mapping_ttl,
                                )
                                await _verify_and_absorb_local(allow_fill_missing=True)
                            elif res_imdb is not None:
                                # Fallback verification via TMDB /find/{imdb_id}
                                found = await self._rt.tmdb_provider.find_by_imdb_id(res_imdb)
                                if found is not None:
                                    if found.tmdb_id != res_tmdb or found.media_type != res_mt:
                                        _raise_conflict_error(
                                            "IMDb ID resolves to a different TMDB work than supplied.",
                                            [
                                                {
                                                    "reason": "imdb_upstream_tmdb_mismatch",
                                                    "imdbId": res_imdb,
                                                    "expectedTmdbId": found.tmdb_id,
                                                    "expectedMediaType": found.media_type.value,
                                                    "suppliedTmdbId": res_tmdb,
                                                    "suppliedMediaType": res_mt.value,
                                                    "source": "tmdb_find",
                                                }
                                            ],
                                        )
                                    confirmed_edges.add(("imdb", "tmdb"))
                                    now_iso = utc_now_iso()
                                    _add_evidence(
                                        "tmdb",
                                        str(res_tmdb),
                                        ev_mt=res_mt,
                                        ev_season=None,
                                        source="tmdb_find",
                                        confidence=1.0,
                                        verified_at=now_iso,
                                    )
                                    await self._rt.mapping_repo.upsert(
                                        imdb_id=res_imdb,
                                        tmdb_id=res_tmdb,
                                        media_type=res_mt,
                                        season_number=None,
                                        source="tmdb_find",
                                        confidence=1.0,
                                        verified_at=now_iso,
                                        ttl_seconds=mapping_ttl,
                                    )
                                    await _verify_and_absorb_local(allow_fill_missing=True)
                        except ProviderNotFoundError:
                            if "tmdb" not in providers_used:
                                providers_used.append("tmdb")
                        except ProviderError as exc:
                            failed_providers.append("tmdb")
                            warnings.append("tmdb_timeout" if isinstance(exc, ProviderTimeoutError) else "tmdb_unavailable")

                    elif res_imdb and res_tmdb is None:
                        try:
                            found = await self._rt.tmdb_provider.find_by_imdb_id(res_imdb)
                            if "tmdb" not in providers_used:
                                providers_used.append("tmdb")
                            if found is not None:
                                res_tmdb = found.tmdb_id
                                res_mt = found.media_type
                                confirmed_edges.add(("imdb", "tmdb"))
                                now_iso = utc_now_iso()
                                _add_evidence(
                                    "tmdb",
                                    str(res_tmdb),
                                    ev_mt=res_mt,
                                    ev_season=None,
                                    source="tmdb_find",
                                    confidence=1.0,
                                    verified_at=now_iso,
                                )
                                await self._rt.mapping_repo.upsert(
                                    imdb_id=res_imdb,
                                    tmdb_id=res_tmdb,
                                    media_type=res_mt,
                                    season_number=None,
                                    source="tmdb_find",
                                    confidence=1.0,
                                    verified_at=now_iso,
                                    ttl_seconds=mapping_ttl,
                                )
                                await _verify_and_absorb_local(allow_fill_missing=True)
                        except ProviderError as exc:
                            failed_providers.append("tmdb")
                            warnings.append("tmdb_timeout" if isinstance(exc, ProviderTimeoutError) else "tmdb_unavailable")
                elif need_tmdb_check and not self._rt.tmdb_provider.configured:
                    warnings.append("tmdb_unconfigured")

                # Step 4: Check whether multi-ID input was positively confirmed consistent
                multi_id_unverified = len(supplied_nodes) > 1 and not _are_supplied_ids_connected(
                    supplied_nodes, confirmed_edges
                )
                if multi_id_unverified:
                    warnings.append("unverified_multi_id_combination")

                resolved_count = sum(1 for v in (res_imdb, res_tmdb, res_douban) if v is not None)
                input_count = sum(1 for v in (imdb_id, tmdb_id, douban_id) if v is not None)
                is_found = (not multi_id_unverified) and (len(evidences) > 0 or resolved_count > input_count)
                degraded = len(failed_providers) > 0

                if not is_found and not degraded and not multi_id_unverified:
                    warnings.append("no_mapping_found")

                now_iso = utc_now_iso()
                resp = VideoResolveResponse(
                    found=is_found,
                    media_type=res_mt,
                    season_number=eff_season,
                    episode_number=episode_number,
                    external_ids=ExternalIds(
                        imdb_id=res_imdb,
                        tmdb_id=res_tmdb,
                        douban_id=res_douban,
                        tvdb_id=res_tvdb,
                    ),
                    canonical_urls=build_canonical_urls(
                        imdb_id=res_imdb,
                        tmdb_id=res_tmdb,
                        media_type=res_mt,
                        douban_id=res_douban,
                        season_number=eff_season,
                    ),
                    mappings=evidences,
                    meta=ResponseMeta(
                        fetched_at=now_iso,
                        cache_hit=False,
                        stale=False,
                        degraded=degraded,
                        providers_used=list(dict.fromkeys(providers_used)),
                        failed_providers=list(dict.fromkeys(failed_providers)),
                        warnings=list(dict.fromkeys(warnings)),
                    ),
                )

                # Never cache unverified multi-ID combinations!
                if multi_id_unverified:
                    return resp

                if degraded and not is_found and existing is not None and not existing.degraded and not existing.is_negative:
                    stale_resp = VideoResolveResponse.model_validate(existing.payload)
                    stale_resp.meta.cache_hit = True
                    stale_resp.meta.stale = True
                    stale_resp.meta.degraded = True
                    stale_resp.meta.failed_providers = list(dict.fromkeys([*stale_resp.meta.failed_providers, *failed_providers]))
                    stale_resp.meta.warnings = list(dict.fromkeys([*stale_resp.meta.warnings, *warnings]))
                    return stale_resp

                ttl_sec = (
                    self._rt.settings.cache_ttl_degraded_hours * 3600
                    if degraded
                    else (
                        self._rt.settings.cache_ttl_id_mapping_days * 86400
                        if is_found
                        else self._rt.settings.cache_ttl_negative_hours * 3600
                    )
                )
                await self._rt.cache_repo.put(
                    cache_key=cache_key,
                    cache_kind="negative" if (not is_found and not degraded) else "resolve",
                    payload=resp.model_dump(by_alias=True),
                    ttl_seconds=ttl_sec,
                    degraded=degraded,
                    is_negative=(not is_found and not degraded),
                    fetched_at=now_iso,
                    preserve_valid_cache=True,
                )
                return resp

        result, _ = await self._rt.singleflight.do(f"sf:{cache_key}:r={int(refresh)}", _execute)
        return result

    # ------------------------------------------------------------------
    # 3. GET /v1/videos/metadata (Full work or single-season metadata)
    # ------------------------------------------------------------------
    async def get_metadata(
        self,
        *,
        imdb_id: str | None = None,
        tmdb_id: int | None = None,
        douban_id: str | None = None,
        media_type: MediaType | None = None,
        season_number: int | None = None,
        episode_number: int | None = None,
        lang: str = "zh-CN",
        refresh: bool = False,
    ) -> VideoMetadataResponse:
        # Always run local identity consistency check BEFORE reading cache!
        local_check = await self._validate_local_ids(
            imdb_id=imdb_id,
            tmdb_id=tmdb_id,
            douban_id=douban_id,
            media_type=media_type,
            season_number=season_number,
        )
        if local_check.conflicts:
            _raise_conflict_error(
                "Supplied external IDs refer to different works or seasons.",
                local_check.conflicts,
            )

        season_db = season_api_to_db(season_number)
        episode_db = episode_api_to_db(episode_number)
        mt_key = media_type.value if media_type else ""
        cache_key = f"video:metadata:i={imdb_id or ''}:t={mt_key}:{tmdb_id or ''}:d={douban_id or ''}:s={season_db}:e={episode_db}:{lang}"
        existing = await self._rt.cache_repo.get(cache_key)

        if not refresh and existing is not None and existing.is_fresh():
            self._rt.metrics.record_cache_hit()
            if existing.is_negative:
                _raise_structured_error(
                    404,
                    "NOT_FOUND",
                    "No video metadata found for the supplied identifiers.",
                    details={"imdbId": imdb_id, "tmdbId": tmdb_id, "doubanId": douban_id},
                    meta=ResponseMeta(fetched_at=existing.fetched_at, cache_hit=True, warnings=["no_results"]),
                )
            resp = VideoMetadataResponse.model_validate(existing.payload)
            resp.meta.cache_hit = True
            resp.meta.stale = False
            return resp

        self._rt.metrics.record_cache_miss()

        async def _execute() -> VideoMetadataResponse:
            async with self._rt.metadata_sem:
                # Step 1: Resolve & validate cross-platform IDs first (raises 409 on conflict)
                resolved = await self.resolve_ids(
                    imdb_id=imdb_id,
                    tmdb_id=tmdb_id,
                    douban_id=douban_id,
                    media_type=media_type,
                    season_number=season_number,
                    episode_number=episode_number,
                    refresh=refresh,
                )
                multi_id_unverified = "unverified_multi_id_combination" in resolved.meta.warnings

                eff_imdb = resolved.external_ids.imdb_id or imdb_id
                eff_tmdb = resolved.external_ids.tmdb_id or tmdb_id
                eff_douban = resolved.external_ids.douban_id or douban_id
                eff_tvdb = resolved.external_ids.tvdb_id
                eff_mt = resolved.media_type or media_type
                eff_season = resolved.season_number if resolved.season_number is not None else season_number

                providers_used: list[str] = list(resolved.meta.providers_used)
                failed_providers: list[str] = list(resolved.meta.failed_providers)
                warnings: list[str] = [w for w in resolved.meta.warnings if w != "no_mapping_found"]

                # Step 2: Fetch TMDB primary details (and season details if TV season requested)
                tmdb_detail = None
                season_detail: SeasonDetail | None = None
                tmdb_not_found = False
                tmdb_timed_out = False

                if eff_tmdb is not None and eff_mt is not None and self._rt.tmdb_provider.configured:
                    try:
                        tmdb_detail = await self._rt.tmdb_provider.get_details(eff_tmdb, eff_mt, lang=lang)
                        if "tmdb" not in providers_used:
                            providers_used.append("tmdb")

                        # Double-check TMDB detail's authoritative imdb_id against caller-supplied imdb_id!
                        if tmdb_detail.external_ids.imdb_id:
                            if imdb_id and tmdb_detail.external_ids.imdb_id != imdb_id:
                                _raise_conflict_error(
                                    "TMDB work details map to a different IMDb ID than supplied.",
                                    [
                                        {
                                            "reason": "tmdb_detail_imdb_mismatch",
                                            "tmdbId": eff_tmdb,
                                            "mediaType": eff_mt.value,
                                            "expectedImdbId": tmdb_detail.external_ids.imdb_id,
                                            "suppliedImdbId": imdb_id,
                                        }
                                    ],
                                )
                            if not eff_imdb:
                                eff_imdb = tmdb_detail.external_ids.imdb_id

                        if tmdb_detail.external_ids.tvdb_id and not eff_tvdb:
                            eff_tvdb = tmdb_detail.external_ids.tvdb_id

                        # Persist ONLY verified authoritative TMDB <-> IMDb mapping from TMDB itself
                        if tmdb_detail.external_ids.imdb_id:
                            await self._rt.mapping_repo.upsert(
                                imdb_id=tmdb_detail.external_ids.imdb_id,
                                tmdb_id=eff_tmdb,
                                media_type=eff_mt,
                                season_number=None,
                                tvdb_id=eff_tvdb,
                                source="tmdb_external_ids",
                                confidence=1.0,
                                ttl_seconds=self._rt.settings.cache_ttl_id_mapping_days * 86400,
                            )
                            if eff_douban is None and not multi_id_unverified:
                                extra_rows = await self._rt.mapping_repo.find_by_imdb(
                                    tmdb_detail.external_ids.imdb_id, season_number=eff_season
                                )
                                for row in extra_rows:
                                    if row.douban_id:
                                        eff_douban = row.douban_id
                                        if "wikidata_local" not in providers_used:
                                            providers_used.append("wikidata_local")
                                        break

                        if eff_mt == MediaType.TV and eff_season is not None:
                            try:
                                season_detail = await self._rt.tmdb_provider.get_season_details(
                                    eff_tmdb, eff_season, lang=lang
                                )
                            except ProviderNotFoundError:
                                warnings.append(f"tmdb_season_{eff_season}_not_found")
                            except ProviderError:
                                warnings.append(f"tmdb_season_{eff_season}_unavailable")
                        elif eff_mt == MediaType.TV and eff_season is None and tmdb_detail.seasons:
                            season_douban_map = await self._rt.mapping_repo.find_seasons_for_work(
                                imdb_id=eff_imdb, tmdb_id=eff_tmdb, media_type=eff_mt
                            )
                            for s in tmdb_detail.seasons:
                                if s.season_number in season_douban_map:
                                    s.douban_id = season_douban_map[s.season_number]
                    except ProviderNotFoundError:
                        tmdb_not_found = True
                        if "tmdb" not in providers_used:
                            providers_used.append("tmdb")
                    except ProviderTimeoutError:
                        tmdb_timed_out = True
                        failed_providers.append("tmdb")
                        warnings.append("tmdb_timeout")
                    except ProviderError as exc:
                        failed_providers.append("tmdb")
                        warnings.append(exc.code.lower())
                elif not self._rt.tmdb_provider.configured:
                    if "tmdb_unconfigured" not in warnings:
                        warnings.append("tmdb_unconfigured")
                elif eff_tmdb is None and self._rt.tmdb_provider.configured and "tmdb" in providers_used:
                    tmdb_not_found = True

                # Step 3: Local IMDb rating (< 1ms SQLite lookup)
                imdb_rating: MediaRating | None = None
                if eff_imdb:
                    imdb_rating = await self._rt.imdb_repo.get_rating(eff_imdb)
                    if imdb_rating is not None and "imdb_local" not in providers_used:
                        providers_used.append("imdb_local")

                # Step 4: Douban subject/rating (only when doubanId is known)
                douban_data: DoubanSubjectData | None = None
                douban_rating: MediaRating | None = None
                if eff_douban:
                    db_out = await self._fetch_douban_subject(eff_douban, refresh=refresh)
                    if db_out.provider_label and db_out.provider_label not in providers_used:
                        providers_used.append(db_out.provider_label)
                    if db_out.failed and "douban" not in failed_providers:
                        failed_providers.append("douban")
                    if db_out.warning and db_out.warning not in warnings:
                        warnings.append(db_out.warning)
                    if db_out.data is not None:
                        # Double-check Douban subject's IMDb ID against supplied/TMDB IMDb ID!
                        if db_out.data.imdb_id and eff_imdb and db_out.data.imdb_id != eff_imdb:
                            _raise_conflict_error(
                                "Douban subject maps to a different IMDb ID than supplied/resolved work.",
                                [
                                    {
                                        "reason": "douban_detail_imdb_mismatch",
                                        "doubanId": eff_douban,
                                        "expectedImdbId": db_out.data.imdb_id,
                                        "suppliedOrResolvedImdbId": eff_imdb,
                                    }
                                ],
                            )
                        douban_data = db_out.data
                        if douban_data.score is not None:
                            douban_rating = MediaRating(
                                provider="douban",
                                score=douban_data.score,
                                max_score=10.0,
                                vote_count=douban_data.vote_count,
                                season_number=eff_season,
                                episode_number=episode_number,
                                updated_at=utc_now_ts(),
                                observed_at=utc_now_iso(),
                                status="stale" if db_out.stale else "ok",
                            )

                # Step 5: Handle missing primary metadata (stale-safe fallback vs 404/504/502)
                if tmdb_detail is None and douban_data is None:
                    if existing is not None and not existing.is_negative and not existing.degraded and failed_providers:
                        stale_resp = VideoMetadataResponse.model_validate(existing.payload)
                        if imdb_rating is not None:
                            stale_resp.ratings = [r for r in stale_resp.ratings if r.provider != "imdb"] + [imdb_rating]
                        stale_resp.meta.cache_hit = True
                        stale_resp.meta.stale = True
                        stale_resp.meta.degraded = True
                        stale_resp.meta.failed_providers = list(dict.fromkeys([*stale_resp.meta.failed_providers, *failed_providers]))
                        stale_resp.meta.warnings = list(dict.fromkeys([*stale_resp.meta.warnings, *warnings]))
                        return stale_resp

                    meta = ResponseMeta(
                        fetched_at=utc_now_iso(),
                        cache_hit=False,
                        stale=False,
                        degraded=bool(failed_providers),
                        providers_used=list(dict.fromkeys(providers_used)),
                        failed_providers=list(dict.fromkeys(failed_providers)),
                        warnings=list(dict.fromkeys(warnings)),
                    )
                    if tmdb_timed_out:
                        _raise_structured_error(
                            504,
                            "UPSTREAM_TIMEOUT",
                            "Primary upstream providers timed out and no cached metadata is available.",
                            details={"failedProviders": meta.failed_providers},
                            meta=meta,
                        )
                    if tmdb_not_found or (not failed_providers and self._rt.tmdb_provider.configured):
                        meta.warnings = list(dict.fromkeys([*meta.warnings, "no_results"]))
                        if not multi_id_unverified:
                            await self._rt.cache_repo.put(
                                cache_key=cache_key,
                                cache_kind="negative",
                                payload={"notFound": True},
                                ttl_seconds=self._rt.settings.cache_ttl_negative_hours * 3600,
                                degraded=False,
                                is_negative=True,
                                preserve_valid_cache=True,
                            )
                        _raise_structured_error(
                            404,
                            "NOT_FOUND",
                            "No video metadata found for the supplied identifiers.",
                            details={"imdbId": eff_imdb, "tmdbId": eff_tmdb, "doubanId": eff_douban},
                            meta=meta,
                        )
                    if not self._rt.tmdb_provider.configured:
                        _raise_structured_error(
                            503,
                            "PROVIDER_UNCONFIGURED",
                            "TMDB is not configured and no cached or Douban metadata is available.",
                            details={"imdbId": eff_imdb, "tmdbId": eff_tmdb, "doubanId": eff_douban},
                            meta=meta,
                        )
                    _raise_structured_error(
                        502,
                        "UPSTREAM_UNAVAILABLE",
                        "Upstream providers failed and no cached metadata is available.",
                        details={"failedProviders": meta.failed_providers},
                        meta=meta,
                    )

                # Step 6: Merge TMDB + IMDb local + Douban cleanly
                ratings: list[MediaRating] = []
                if douban_rating is not None:
                    ratings.append(douban_rating)
                if imdb_rating is not None:
                    ratings.append(imdb_rating)
                if tmdb_detail is not None:
                    if season_detail is not None and season_detail.ratings:
                        ratings.extend(season_detail.ratings)
                    elif tmdb_detail.rating is not None:
                        ratings.append(tmdb_detail.rating)

                artworks: list[ArtworkItem] = []
                if season_detail is not None and season_detail.poster_url:
                    artworks.append(
                        ArtworkItem(
                            image_type=MediaImageType.POSTER,
                            source="tmdb",
                            url=season_detail.poster_url,
                            proxy_url=season_detail.poster_proxy_url or "",
                        )
                    )
                if tmdb_detail is not None:
                    existing_urls = {a.url for a in artworks}
                    for a in tmdb_detail.artworks:
                        if a.url not in existing_urls:
                            artworks.append(a)
                            existing_urls.add(a.url)
                if douban_data is not None and douban_data.poster_url:
                    if all(a.url != douban_data.poster_url for a in artworks):
                        artworks.append(
                            ArtworkItem(
                                image_type=MediaImageType.POSTER,
                                source="douban",
                                url=douban_data.poster_url,
                                proxy_url=build_proxy_url(self._rt.settings, douban_data.poster_url) or "",
                            )
                        )

                if eff_season is not None:
                    if season_detail is None:
                        season_detail = SeasonDetail(
                            season_number=eff_season,
                            title=douban_data.title if douban_data else f"第 {eff_season} 季",
                            release_year=douban_data.year if douban_data else None,
                            episode_count=douban_data.episode_count if douban_data else None,
                            summary=douban_data.summary if douban_data else None,
                            douban_id=eff_douban,
                            poster_url=douban_data.poster_url if douban_data else None,
                            poster_proxy_url=build_proxy_url(
                                self._rt.settings, douban_data.poster_url if douban_data else None
                            ),
                            ratings=[douban_rating] if douban_rating is not None else [],
                        )
                    else:
                        season_detail.douban_id = eff_douban
                        if douban_rating is not None:
                            season_detail.ratings = [douban_rating, *[r for r in season_detail.ratings if r.provider != "douban"]]
                        if not season_detail.summary and douban_data and douban_data.summary:
                            season_detail.summary = douban_data.summary

                if tmdb_detail is not None:
                    final_mt = tmdb_detail.media_type
                    final_wt = tmdb_detail.work_type
                    title = tmdb_detail.title or (douban_data.title if douban_data else "") or "Unknown"
                    original_title = tmdb_detail.original_title or (douban_data.original_title if douban_data else None)
                    release_year = (season_detail.release_year if season_detail and season_detail.release_year else tmdb_detail.release_year) or (douban_data.year if douban_data else None)
                    release_date = (season_detail.air_date if season_detail and season_detail.air_date else tmdb_detail.release_date)
                    runtime_minutes = tmdb_detail.runtime_minutes
                    season_count = tmdb_detail.season_count
                    episode_count = season_detail.episode_count if season_detail and season_detail.episode_count else tmdb_detail.episode_count
                    genres = tmdb_detail.genres or (douban_data.genres if douban_data else [])
                    countries = tmdb_detail.countries or (douban_data.countries if douban_data else [])
                    languages = tmdb_detail.languages
                    summary = (
                        (season_detail.summary if season_detail and season_detail.summary else None)
                        or tmdb_detail.summary
                        or (douban_data.summary if douban_data else None)
                    )
                    directors = tmdb_detail.directors or (douban_data.directors if douban_data else [])
                    actors = tmdb_detail.actors or (douban_data.actors if douban_data else [])
                    seasons = [] if eff_season is not None else tmdb_detail.seasons
                else:
                    assert douban_data is not None
                    final_mt = eff_mt or (MediaType.TV if douban_data.media_type_hint == "tv" else MediaType.MOVIE)
                    final_wt = WorkType.TV if final_mt == MediaType.TV else WorkType.MOVIE
                    title = douban_data.title or f"Douban #{douban_data.douban_id}"
                    original_title = douban_data.original_title
                    release_year = douban_data.year
                    release_date = None
                    runtime_minutes = None
                    season_count = None
                    episode_count = douban_data.episode_count
                    genres = douban_data.genres
                    countries = douban_data.countries
                    languages = []
                    summary = douban_data.summary
                    directors = douban_data.directors
                    actors = douban_data.actors
                    seasons = []

                degraded = len(failed_providers) > 0 or (tmdb_detail is None)
                now_iso = utc_now_iso()
                resp = VideoMetadataResponse(
                    work_type=final_wt,
                    media_type=final_mt,
                    season_number=eff_season,
                    episode_number=episode_number,
                    title=title,
                    original_title=original_title,
                    release_year=release_year,
                    release_date=release_date,
                    runtime_minutes=runtime_minutes,
                    season_count=season_count,
                    episode_count=episode_count,
                    genres=genres,
                    countries=countries,
                    languages=languages,
                    summary=summary,
                    directors=directors,
                    actors=actors,
                    external_ids=ExternalIds(
                        imdb_id=eff_imdb,
                        tmdb_id=eff_tmdb,
                        douban_id=eff_douban,
                        tvdb_id=eff_tvdb,
                    ),
                    canonical_urls=build_canonical_urls(
                        imdb_id=eff_imdb,
                        tmdb_id=eff_tmdb,
                        media_type=final_mt,
                        douban_id=eff_douban,
                        season_number=eff_season,
                    ),
                    ratings=ratings,
                    artworks=artworks,
                    seasons=seasons,
                    season_detail=season_detail,
                    meta=ResponseMeta(
                        fetched_at=now_iso,
                        cache_hit=False,
                        stale=False,
                        degraded=degraded,
                        providers_used=list(dict.fromkeys(providers_used)),
                        failed_providers=list(dict.fromkeys(failed_providers)),
                        warnings=list(dict.fromkeys(warnings)),
                    ),
                )

                # Never cache unverified multi-ID combinations!
                if multi_id_unverified:
                    return resp

                ttl_sec = (
                    self._rt.settings.cache_ttl_degraded_hours * 3600
                    if degraded
                    else self._rt.settings.cache_ttl_metadata_days * 86400
                )
                written = await self._rt.cache_repo.put(
                    cache_key=cache_key,
                    cache_kind="metadata",
                    payload=resp.model_dump(by_alias=True),
                    ttl_seconds=ttl_sec,
                    degraded=degraded,
                    is_negative=False,
                    fetched_at=now_iso,
                    preserve_valid_cache=True,
                )
                if not written and degraded and existing is not None and not existing.is_negative:
                    preserved = VideoMetadataResponse.model_validate(existing.payload)
                    if imdb_rating is not None:
                        preserved.ratings = [r for r in preserved.ratings if r.provider != "imdb"] + [imdb_rating]
                    preserved.meta.cache_hit = True
                    preserved.meta.stale = True
                    preserved.meta.degraded = True
                    preserved.meta.failed_providers = list(dict.fromkeys([*preserved.meta.failed_providers, *failed_providers]))
                    preserved.meta.warnings = list(dict.fromkeys([*preserved.meta.warnings, *warnings]))
                    return preserved

                return resp

        result, _ = await self._rt.singleflight.do(f"sf:{cache_key}:r={int(refresh)}", _execute)
        return result

    # ------------------------------------------------------------------
    # 4. POST /v1/videos/ratings/batch (Independent ratings refresh with P0 conflict guard)
    # ------------------------------------------------------------------
    async def get_ratings_batch(self, req: VideoRatingsBatchRequest) -> VideoRatingsBatchResponse:
        if len(req.items) > self._rt.settings.ratings_batch_max_items:
            _raise_structured_error(
                400,
                "INVALID_PARAMETER",
                f"Batch size exceeds maximum of {self._rt.settings.ratings_batch_max_items} items.",
            )

        # Step 1: Validate local external ID consistency across ALL items BEFORE any fetch or merge!
        resolved_items: list[dict[str, Any]] = []
        all_conflicts: list[dict[str, Any]] = []
        imdb_ids: list[str] = []

        for idx, item in enumerate(req.items):
            chk = await self._validate_local_ids(
                imdb_id=item.imdb_id,
                tmdb_id=item.tmdb_id,
                douban_id=item.douban_id,
                media_type=item.media_type,
                season_number=item.season_number,
            )
            if chk.conflicts:
                for c in chk.conflicts:
                    all_conflicts.append({"itemIndex": idx, "key": item.key, **c})
                continue

            unverified_multi = chk.is_multi_id and not chk.is_confirmed()
            i_id = item.imdb_id
            d_id = item.douban_id
            t_id = item.tmdb_id
            mt = item.media_type

            # Only auto-fill missing IDs from local mappings when supplied IDs are consistent & confirmed!
            if not unverified_multi and (not i_id or not d_id):
                for row in chk.all_rows_deduped():
                    if not i_id and row.imdb_id:
                        i_id = row.imdb_id
                    if not d_id and row.douban_id:
                        d_id = row.douban_id
                    if t_id is None and row.tmdb_id is not None:
                        t_id = row.tmdb_id
                    if mt is None and row.media_type in ("movie", "tv"):
                        mt = MediaType(row.media_type)

                if not i_id and item.season_number is not None and (t_id is not None or d_id):
                    whole_rows = (
                        await self._rt.mapping_repo.find_by_tmdb(t_id, mt, season_number=None)
                        if t_id is not None
                        else []
                    )
                    for row in whole_rows:
                        if row.imdb_id:
                            i_id = row.imdb_id
                            break

            if i_id:
                imdb_ids.append(i_id)
            resolved_items.append(
                {
                    "idx": idx,
                    "req": item,
                    "imdb_id": i_id,
                    "tmdb_id": t_id,
                    "douban_id": d_id,
                    "media_type": mt,
                    "unverified_multi": unverified_multi,
                }
            )

        if all_conflicts:
            _raise_conflict_error(
                "One or more batch items contain conflicting external IDs.",
                all_conflicts,
            )

        imdb_map = await self._rt.imdb_repo.get_ratings_batch(imdb_ids)

        batch_providers: list[str] = []
        batch_failed: list[str] = []
        batch_warnings: list[str] = []
        all_cache_hit = True
        any_stale = False

        async def _fetch_tmdb_rating(
            tmdb_id: int,
            media_type: MediaType,
            season_number: int | None,
            expected_imdb_id: str | None,
            item_idx: int,
            item_key: str | None,
        ) -> tuple[MediaRating | None, bool, bool, str | None]:
            season_db = season_api_to_db(season_number)
            r_key = f"video:tmdb_rating:{media_type.value}:{tmdb_id}:s{season_db}"
            cached = await self._rt.cache_repo.get(r_key)
            if not req.refresh and cached is not None and cached.is_fresh() and not cached.is_negative:
                cached_imdb = cached.payload.get("_verifiedImdbId")
                if expected_imdb_id and cached_imdb and cached_imdb != expected_imdb_id:
                    _raise_conflict_error(
                        "Batch item TMDB ID maps to a different IMDb ID than supplied.",
                        [
                            {
                                "itemIndex": item_idx,
                                "key": item_key,
                                "reason": "tmdb_cached_imdb_mismatch",
                                "tmdbId": tmdb_id,
                                "expectedImdbId": cached_imdb,
                                "suppliedImdbId": expected_imdb_id,
                            }
                        ],
                    )
                self._rt.metrics.record_cache_hit()
                return MediaRating.model_validate(cached.payload), True, False, None

            if not self._rt.tmdb_provider.configured:
                if cached is not None and not cached.is_negative:
                    return MediaRating.model_validate(cached.payload), True, True, "tmdb_unconfigured"
                return None, False, False, "tmdb_unconfigured"

            self._rt.metrics.record_cache_miss()

            async def _do() -> tuple[MediaRating | None, str | None, bool, bool, str | None]:
                async with self._rt.metadata_sem:
                    try:
                        rating_obj: MediaRating | None = None
                        verified_imdb: str | None = None
                        if media_type == MediaType.TV and season_number is not None:
                            s_det = await self._rt.tmdb_provider.get_season_details(tmdb_id, season_number)
                            rating_obj = s_det.ratings[0] if s_det.ratings else None
                            if expected_imdb_id:
                                ext = await self._rt.tmdb_provider.get_external_ids(tmdb_id, media_type)
                                verified_imdb = ext.imdb_id
                        else:
                            det = await self._rt.tmdb_provider.get_details(tmdb_id, media_type)
                            rating_obj = det.rating
                            verified_imdb = det.external_ids.imdb_id

                        if rating_obj is not None:
                            payload = rating_obj.model_dump(by_alias=True)
                            if verified_imdb:
                                payload["_verifiedImdbId"] = verified_imdb
                            await self._rt.cache_repo.put(
                                cache_key=r_key,
                                cache_kind="rating",
                                payload=payload,
                                ttl_seconds=self._rt.settings.cache_ttl_douban_rating_days * 86400,
                                preserve_valid_cache=True,
                            )
                        return rating_obj, verified_imdb, False, False, None
                    except ProviderError as exc:
                        warn = "tmdb_timeout" if isinstance(exc, ProviderTimeoutError) else "tmdb_unavailable"
                        if cached is not None and not cached.is_negative:
                            stale_r = MediaRating.model_validate(cached.payload)
                            stale_r.status = "stale"
                            return stale_r, cached.payload.get("_verifiedImdbId"), True, True, warn
                        return None, None, False, False, warn

            (rating_obj, verified_imdb, hit, stale, warn), _ = await self._rt.singleflight.do(
                f"sf:{r_key}:r={int(req.refresh)}", _do
            )
            if expected_imdb_id and verified_imdb and verified_imdb != expected_imdb_id:
                _raise_conflict_error(
                    "Batch item TMDB ID maps to a different IMDb ID than supplied.",
                    [
                        {
                            "itemIndex": item_idx,
                            "key": item_key,
                            "reason": "tmdb_upstream_imdb_mismatch",
                            "tmdbId": tmdb_id,
                            "expectedImdbId": verified_imdb,
                            "suppliedImdbId": expected_imdb_id,
                        }
                    ],
                )
            return rating_obj, hit, stale, warn

        item_responses: list[VideoRatingBatchItemResponse] = []
        for entry in resolved_items:
            idx = entry["idx"]
            item_req = entry["req"]
            i_id: str | None = entry["imdb_id"]
            t_id: int | None = entry["tmdb_id"]
            d_id: str | None = entry["douban_id"]
            mt: MediaType | None = entry["media_type"]
            unverified_multi: bool = entry["unverified_multi"]

            ratings: list[MediaRating] = []
            item_providers: list[str] = []
            item_failed: list[str] = []
            item_warnings: list[str] = []
            item_cache_hit = True
            item_stale = False

            if unverified_multi:
                item_warnings.append("unverified_multi_id_combination")

            if i_id and i_id in imdb_map:
                ratings.append(imdb_map[i_id])
                item_providers.append("imdb_local")

            if req.include_douban and d_id:
                db_out = await self._fetch_douban_subject(d_id, refresh=req.refresh)
                if db_out.data is not None and db_out.data.imdb_id and item_req.imdb_id and db_out.data.imdb_id != item_req.imdb_id:
                    _raise_conflict_error(
                        "Batch item Douban ID maps to a different IMDb ID than supplied.",
                        [
                            {
                                "itemIndex": idx,
                                "key": item_req.key,
                                "reason": "douban_upstream_imdb_mismatch",
                                "doubanId": d_id,
                                "expectedImdbId": db_out.data.imdb_id,
                                "suppliedImdbId": item_req.imdb_id,
                            }
                        ],
                    )
                if db_out.provider_label:
                    item_providers.append(db_out.provider_label)
                if not db_out.cache_hit:
                    item_cache_hit = False
                if db_out.stale:
                    item_stale = True
                if db_out.failed:
                    item_failed.append("douban")
                if db_out.warning:
                    item_warnings.append(db_out.warning)
                if db_out.data is not None and db_out.data.score is not None:
                    ratings.insert(
                        0,
                        MediaRating(
                            provider="douban",
                            score=db_out.data.score,
                            max_score=10.0,
                            vote_count=db_out.data.vote_count,
                            season_number=item_req.season_number,
                            episode_number=item_req.episode_number,
                            updated_at=utc_now_ts(),
                            observed_at=utc_now_iso(),
                            status="stale" if db_out.stale else "ok",
                        ),
                    )

            if req.include_tmdb and t_id is not None and mt is not None:
                t_rating, t_hit, t_stale, t_warn = await _fetch_tmdb_rating(
                    t_id, mt, item_req.season_number, item_req.imdb_id, idx, item_req.key
                )
                if t_rating is not None:
                    ratings.append(t_rating)
                    item_providers.append("tmdb_cache" if t_hit else "tmdb")
                if not t_hit and t_rating is not None:
                    item_cache_hit = False
                if t_stale:
                    item_stale = True
                if t_warn:
                    item_warnings.append(t_warn)
                    if t_warn != "tmdb_unconfigured":
                        item_failed.append("tmdb")

            batch_providers.extend(item_providers)
            batch_failed.extend(item_failed)
            batch_warnings.extend(item_warnings)
            if not item_cache_hit:
                all_cache_hit = False
            if item_stale:
                any_stale = True

            item_responses.append(
                VideoRatingBatchItemResponse(
                    key=item_req.key,
                    imdb_id=i_id,
                    tmdb_id=t_id,
                    douban_id=d_id,
                    media_type=mt,
                    season_number=item_req.season_number,
                    episode_number=item_req.episode_number,
                    ratings=ratings,
                    meta=ResponseMeta(
                        fetched_at=utc_now_iso(),
                        cache_hit=item_cache_hit,
                        stale=item_stale,
                        degraded=len(item_failed) > 0,
                        providers_used=list(dict.fromkeys(item_providers)),
                        failed_providers=list(dict.fromkeys(item_failed)),
                        warnings=list(dict.fromkeys(item_warnings)),
                    ),
                )
            )

        return VideoRatingsBatchResponse(
            items=item_responses,
            meta=ResponseMeta(
                fetched_at=utc_now_iso(),
                cache_hit=all_cache_hit,
                stale=any_stale,
                degraded=len(batch_failed) > 0,
                providers_used=list(dict.fromkeys(batch_providers)),
                failed_providers=list(dict.fromkeys(batch_failed)),
                warnings=list(dict.fromkeys(batch_warnings)),
            ),
        )
