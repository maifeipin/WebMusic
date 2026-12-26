from __future__ import annotations

import asyncio
from dataclasses import dataclass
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

            # Upstream Douban failed -> preserve existing valid cache as stale if present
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
                    # Stale-safe fallback if prior valid search cache exists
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

                # Local-only enrichment: Wikidata SQLite ID mappings + IMDb SQLite ratings (NEVER Douban HTTP!)
                imdb_ids_to_lookup: list[str] = []
                wikidata_hit = False
                for cand in candidates:
                    if cand.tmdb_id is not None:
                        rows = await self._rt.mapping_repo.find(
                            tmdb_id=cand.tmdb_id,
                            media_type=cand.media_type,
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

                async def _absorb_local_mappings() -> None:
                    nonlocal res_imdb, res_tmdb, res_douban, res_tvdb, res_mt, eff_season
                    rows = await self._rt.mapping_repo.find(
                        imdb_id=res_imdb,
                        tmdb_id=res_tmdb,
                        media_type=res_mt,
                        douban_id=res_douban,
                        season_number=eff_season,
                    )
                    if not rows:
                        return
                    if "wikidata_local" not in providers_used:
                        providers_used.append("wikidata_local")
                    for row in rows:
                        row_season = season_db_to_api(row.season_number)
                        # If caller queried only by doubanId without specifying seasonNumber, preserve mapped season
                        if douban_id and season_number is None and eff_season is None and row_season is not None:
                            eff_season = row_season
                        row_mt = MediaType(row.media_type) if row.media_type in ("movie", "tv") else None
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

                        if row.imdb_id:
                            _add_evidence(
                                "imdb",
                                row.imdb_id,
                                ev_mt=row_mt or res_mt,
                                ev_season=row_season,
                                source=row.source,
                                confidence=row.confidence,
                                verified_at=row.verified_at,
                            )
                        if row.tmdb_id is not None:
                            _add_evidence(
                                "tmdb",
                                str(row.tmdb_id),
                                ev_mt=row_mt or res_mt,
                                ev_season=row_season,
                                source=row.source,
                                confidence=row.confidence,
                                verified_at=row.verified_at,
                            )
                        if row.douban_id:
                            _add_evidence(
                                "douban",
                                row.douban_id,
                                ev_mt=row_mt or res_mt,
                                ev_season=row_season,
                                source=row.source,
                                confidence=row.confidence,
                                verified_at=row.verified_at,
                            )
                        if row.tvdb_id:
                            _add_evidence(
                                "tvdb",
                                row.tvdb_id,
                                ev_mt=row_mt or res_mt,
                                ev_season=row_season,
                                source=row.source,
                                confidence=row.confidence,
                                verified_at=row.verified_at,
                            )

                # Step 1: Local SQLite mappings (Wikidata seed + prior verified mappings)
                await _absorb_local_mappings()

                # If caller requested a specific seasonNumber (>=0) and work-level IMDb/TMDB wasn't on the season row,
                # also consult whole-work mapping (-1) for IMDb <-> TMDB WITHOUT mixing whole-work Douban ID into the season!
                if eff_season is not None and (res_imdb is None or res_tmdb is None):
                    whole_rows = await self._rt.mapping_repo.find(
                        imdb_id=res_imdb,
                        tmdb_id=res_tmdb,
                        media_type=res_mt,
                        season_number=None,
                    )
                    for row in whole_rows:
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

                # Step 2: If only doubanId is known and imdbId is missing, fetch Douban subject to extract IMDb ID
                if res_douban and not res_imdb:
                    db_out = await self._fetch_douban_subject(res_douban, refresh=refresh)
                    if db_out.provider_label and db_out.provider_label not in providers_used:
                        providers_used.append(db_out.provider_label)
                    if db_out.failed:
                        failed_providers.append("douban")
                    if db_out.warning:
                        warnings.append(db_out.warning)
                    if db_out.data and db_out.data.imdb_id:
                        res_imdb = db_out.data.imdb_id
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
                        await self._rt.mapping_repo.upsert(
                            imdb_id=res_imdb,
                            tmdb_id=res_tmdb,
                            media_type=res_mt,
                            season_number=eff_season,
                            episode_number=episode_number,
                            douban_id=res_douban,
                            source=db_out.provider_label or "douban_direct",
                            confidence=0.95,
                            verified_at=now_iso,
                            ttl_seconds=mapping_ttl,
                        )
                        await _absorb_local_mappings()

                # Step 3: TMDB authoritative IMDb <-> TMDB lookup (when configured and needed)
                if self._rt.tmdb_provider.configured:
                    if res_imdb and res_tmdb is None:
                        try:
                            found = await self._rt.tmdb_provider.find_by_imdb_id(res_imdb)
                            if "tmdb" not in providers_used:
                                providers_used.append("tmdb")
                            if found is not None:
                                res_tmdb = found.tmdb_id
                                res_mt = found.media_type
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
                                # Check if newly discovered tmdb_id unlocks a local Wikidata Douban mapping
                                await _absorb_local_mappings()
                        except ProviderError as exc:
                            failed_providers.append("tmdb")
                            warnings.append("tmdb_timeout" if isinstance(exc, ProviderTimeoutError) else "tmdb_unavailable")

                    elif res_tmdb is not None and res_mt is not None and res_imdb is None:
                        try:
                            ext = await self._rt.tmdb_provider.get_external_ids(res_tmdb, res_mt)
                            if "tmdb" not in providers_used:
                                providers_used.append("tmdb")
                            if ext.imdb_id:
                                res_imdb = ext.imdb_id
                                res_tvdb = res_tvdb or ext.tvdb_id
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
                                # Check if newly discovered imdb_id unlocks a local Wikidata Douban mapping
                                await _absorb_local_mappings()
                        except ProviderNotFoundError:
                            if "tmdb" not in providers_used:
                                providers_used.append("tmdb")
                        except ProviderError as exc:
                            failed_providers.append("tmdb")
                            warnings.append("tmdb_timeout" if isinstance(exc, ProviderTimeoutError) else "tmdb_unavailable")
                elif res_tmdb is None or res_imdb is None:
                    warnings.append("tmdb_unconfigured")

                # Did we actually discover at least one target ID beyond what caller supplied, or confirm via a provider?
                resolved_count = sum(1 for v in (res_imdb, res_tmdb, res_douban) if v is not None)
                input_count = sum(1 for v in (imdb_id, tmdb_id, douban_id) if v is not None)
                is_found = len(evidences) > 0 or resolved_count > input_count
                degraded = len(failed_providers) > 0

                if not is_found and not degraded:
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

                # If degraded and valid existing cache exists, serve stale instead of overwriting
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
                # Step 1: Resolve cross-platform IDs first
                resolved = await self.resolve_ids(
                    imdb_id=imdb_id,
                    tmdb_id=tmdb_id,
                    douban_id=douban_id,
                    media_type=media_type,
                    season_number=season_number,
                    episode_number=episode_number,
                    refresh=refresh,
                )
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
                        if tmdb_detail.external_ids.imdb_id and not eff_imdb:
                            eff_imdb = tmdb_detail.external_ids.imdb_id
                        if tmdb_detail.external_ids.tvdb_id and not eff_tvdb:
                            eff_tvdb = tmdb_detail.external_ids.tvdb_id

                        # Persist authoritative TMDB <-> IMDb mapping back into SQLite
                        if eff_imdb:
                            await self._rt.mapping_repo.upsert(
                                imdb_id=eff_imdb,
                                tmdb_id=eff_tmdb,
                                media_type=eff_mt,
                                season_number=None,
                                tvdb_id=eff_tvdb,
                                source="tmdb_external_ids",
                                confidence=1.0,
                                ttl_seconds=self._rt.settings.cache_ttl_id_mapping_days * 86400,
                            )
                            # Re-check local mapping for Douban ID if still missing
                            if eff_douban is None:
                                extra_rows = await self._rt.mapping_repo.find(
                                    imdb_id=eff_imdb,
                                    tmdb_id=eff_tmdb,
                                    media_type=eff_mt,
                                    season_number=eff_season,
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
                    # resolve_ids queried TMDB /find and found nothing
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
                    # Preserve existing valid cache on transient upstream failure!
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

                # Enrich season_detail with season-specific Douban ID & rating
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
                    # Douban-only degraded assembly when TMDB is unconfigured/down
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

                # If degraded and an existing complete cache entry exists, preserve the complete entry!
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
                    # Keep complete valid fields from existing cache while folding in fresh IMDb rating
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
    # 4. POST /v1/videos/ratings/batch (Independent ratings refresh)
    # ------------------------------------------------------------------
    async def get_ratings_batch(self, req: VideoRatingsBatchRequest) -> VideoRatingsBatchResponse:
        if len(req.items) > self._rt.settings.ratings_batch_max_items:
            _raise_structured_error(
                400,
                "INVALID_PARAMETER",
                f"Batch size exceeds maximum of {self._rt.settings.ratings_batch_max_items} items.",
            )

        # Step 1: Local SQLite mapping enrichment + single batched IMDb query (< 1ms)
        resolved_items: list[dict[str, Any]] = []
        imdb_ids: list[str] = []
        for item in req.items:
            i_id = item.imdb_id
            d_id = item.douban_id
            t_id = item.tmdb_id
            mt = item.media_type

            if not i_id or not d_id:
                rows = await self._rt.mapping_repo.find(
                    imdb_id=i_id,
                    tmdb_id=t_id,
                    media_type=mt,
                    douban_id=d_id,
                    season_number=item.season_number,
                )
                for row in rows:
                    if not i_id and row.imdb_id:
                        i_id = row.imdb_id
                    if not d_id and row.douban_id:
                        d_id = row.douban_id
                    if t_id is None and row.tmdb_id is not None:
                        t_id = row.tmdb_id
                    if mt is None and row.media_type in ("movie", "tv"):
                        mt = MediaType(row.media_type)

                # If season-specific lookup didn't carry work-level imdbId, borrow imdbId from whole-work row (-1)
                if not i_id and item.season_number is not None and (t_id is not None or d_id):
                    whole_rows = await self._rt.mapping_repo.find(
                        tmdb_id=t_id, media_type=mt, season_number=None
                    )
                    for row in whole_rows:
                        if row.imdb_id:
                            i_id = row.imdb_id
                            break

            if i_id:
                imdb_ids.append(i_id)
            resolved_items.append(
                {
                    "req": item,
                    "imdb_id": i_id,
                    "tmdb_id": t_id,
                    "douban_id": d_id,
                    "media_type": mt,
                }
            )

        imdb_map = await self._rt.imdb_repo.get_ratings_batch(imdb_ids)

        batch_providers: list[str] = []
        batch_failed: list[str] = []
        batch_warnings: list[str] = []
        all_cache_hit = True
        any_stale = False

        async def _fetch_tmdb_rating(
            tmdb_id: int, media_type: MediaType, season_number: int | None
        ) -> tuple[MediaRating | None, bool, bool, str | None]:
            season_db = season_api_to_db(season_number)
            r_key = f"video:tmdb_rating:{media_type.value}:{tmdb_id}:s{season_db}"
            cached = await self._rt.cache_repo.get(r_key)
            if not req.refresh and cached is not None and cached.is_fresh() and not cached.is_negative:
                self._rt.metrics.record_cache_hit()
                return MediaRating.model_validate(cached.payload), True, False, None

            if not self._rt.tmdb_provider.configured:
                if cached is not None and not cached.is_negative:
                    return MediaRating.model_validate(cached.payload), True, True, "tmdb_unconfigured"
                return None, False, False, "tmdb_unconfigured"

            self._rt.metrics.record_cache_miss()

            async def _do() -> tuple[MediaRating | None, bool, bool, str | None]:
                async with self._rt.metadata_sem:
                    try:
                        rating_obj: MediaRating | None = None
                        if media_type == MediaType.TV and season_number is not None:
                            s_det = await self._rt.tmdb_provider.get_season_details(tmdb_id, season_number)
                            rating_obj = s_det.ratings[0] if s_det.ratings else None
                        else:
                            det = await self._rt.tmdb_provider.get_details(tmdb_id, media_type)
                            rating_obj = det.rating
                        if rating_obj is not None:
                            await self._rt.cache_repo.put(
                                cache_key=r_key,
                                cache_kind="rating",
                                payload=rating_obj.model_dump(by_alias=True),
                                ttl_seconds=self._rt.settings.cache_ttl_douban_rating_days * 86400,
                                preserve_valid_cache=True,
                            )
                        return rating_obj, False, False, None
                    except ProviderError as exc:
                        warn = "tmdb_timeout" if isinstance(exc, ProviderTimeoutError) else "tmdb_unavailable"
                        if cached is not None and not cached.is_negative:
                            stale_r = MediaRating.model_validate(cached.payload)
                            stale_r.status = "stale"
                            return stale_r, True, True, warn
                        return None, False, False, warn

            res, _ = await self._rt.singleflight.do(f"sf:{r_key}:r={int(req.refresh)}", _do)
            return res

        item_responses: list[VideoRatingBatchItemResponse] = []
        for entry in resolved_items:
            item_req = entry["req"]
            i_id: str | None = entry["imdb_id"]
            t_id: int | None = entry["tmdb_id"]
            d_id: str | None = entry["douban_id"]
            mt: MediaType | None = entry["media_type"]

            ratings: list[MediaRating] = []
            item_providers: list[str] = []
            item_failed: list[str] = []
            item_warnings: list[str] = []
            item_cache_hit = True
            item_stale = False

            # IMDb local rating
            if i_id and i_id in imdb_map:
                ratings.append(imdb_map[i_id])
                item_providers.append("imdb_local")

            # Douban rating (serial-throttled & circuit-broken inside _fetch_douban_subject)
            if req.include_douban and d_id:
                db_out = await self._fetch_douban_subject(d_id, refresh=req.refresh)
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

            # TMDB rating
            if req.include_tmdb and t_id is not None and mt is not None:
                t_rating, t_hit, t_stale, t_warn = await _fetch_tmdb_rating(t_id, mt, item_req.season_number)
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
