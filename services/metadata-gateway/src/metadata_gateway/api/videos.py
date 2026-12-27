from __future__ import annotations

from fastapi import APIRouter, HTTPException, Query, Request

from metadata_gateway.core.schemas import ErrorDetail, ErrorResponse
from metadata_gateway.domains.video.schemas import (
    DOUBAN_ID_PATTERN,
    IMDB_ID_PATTERN,
    MediaType,
    SearchMediaType,
    VideoMetadataResponse,
    VideoRatingsBatchRequest,
    VideoRatingsBatchResponse,
    VideoResolveResponse,
    VideoSearchResponse,
)

router = APIRouter(prefix="/v1/videos", tags=["Videos"])


def _raise_api_error(status_code: int, code: str, message: str, details: dict | None = None) -> None:
    raise HTTPException(
        status_code=status_code,
        detail=ErrorResponse(error=ErrorDetail(code=code, message=message, details=details)).model_dump(by_alias=True),
    )


def _validate_video_ids(
    imdb_id: str | None,
    tmdb_id: int | None,
    douban_id: str | None,
    media_type: MediaType | None,
) -> tuple[str | None, int | None, str | None]:
    cleaned_imdb = imdb_id.strip().lower() if imdb_id and imdb_id.strip() else None
    cleaned_douban = douban_id.strip() if douban_id and douban_id.strip() else None

    if cleaned_imdb and not IMDB_ID_PATTERN.match(cleaned_imdb):
        _raise_api_error(400, "INVALID_PARAMETER", "imdbId must match pattern ^tt\\d{5,10}$", {"field": "imdbId"})
    if cleaned_douban and not DOUBAN_ID_PATTERN.match(cleaned_douban):
        _raise_api_error(400, "INVALID_PARAMETER", "doubanId must be 4-12 numeric digits", {"field": "doubanId"})
    if not any([cleaned_imdb, tmdb_id, cleaned_douban]):
        _raise_api_error(400, "INVALID_PARAMETER", "At least one of imdbId, tmdbId, or doubanId must be provided.")
    if tmdb_id is not None and media_type is None:
        _raise_api_error(
            400,
            "INVALID_PARAMETER",
            "mediaType ('movie' or 'tv') is required when tmdbId is specified to avoid TMDB movie/tv ID collisions.",
            {"field": "mediaType"},
        )
    return cleaned_imdb, tmdb_id, cleaned_douban


@router.get(
    "/search",
    response_model=VideoSearchResponse,
    responses={
        400: {"model": ErrorResponse},
        401: {"model": ErrorResponse},
        429: {"model": ErrorResponse},
        502: {"model": ErrorResponse},
        504: {"model": ErrorResponse},
    },
    summary="Search video candidates (TMDB + local IMDb + local Wikidata; never scrapes Douban)",
)
async def search_videos(
    request: Request,
    query: str = Query(..., min_length=1, max_length=200, description="Movie or TV title query in Chinese or English."),
    year: int | None = Query(default=None, ge=1880, le=2100, description="Optional release year filter."),
    media_type: SearchMediaType = Query(default=SearchMediaType.ANY, alias="mediaType", description="Filter: any | movie | tv."),
    limit: int = Query(default=5, ge=1, le=20, description="Maximum number of candidates to return."),
    lang: str = Query(default="zh-CN", min_length=2, max_length=16, description="Preferred metadata language."),
    refresh: bool = Query(default=False, description="Bypass fresh cache and force upstream search (rate-limited)."),
) -> VideoSearchResponse:
    runtime = getattr(request.app.state, "runtime", None)
    if runtime is None:
        _raise_api_error(501, "NOT_IMPLEMENTED", "Video service runtime is not initialized yet.")
    await runtime.enforce_public_read(request, is_refresh=refresh)
    return await runtime.video_service.search(
        query=query.strip(),
        year=year,
        media_type=media_type,
        limit=limit,
        lang=lang,
        refresh=refresh,
    )


@router.get(
    "/resolve",
    response_model=VideoResolveResponse,
    responses={
        400: {"model": ErrorResponse},
        401: {"model": ErrorResponse},
        409: {"model": ErrorResponse, "description": "Supplied external IDs refer to different works or seasons."},
        429: {"model": ErrorResponse},
    },
    summary="Resolve cross-platform external IDs (IMDb <-> TMDB <-> Douban)",
)
async def resolve_video_ids(
    request: Request,
    imdb_id: str | None = Query(default=None, alias="imdbId", description="IMDb ID, e.g. tt0816692."),
    tmdb_id: int | None = Query(default=None, ge=1, alias="tmdbId", description="TMDB numeric ID (requires mediaType)."),
    douban_id: str | None = Query(default=None, alias="doubanId", description="Douban subject ID."),
    media_type: MediaType | None = Query(default=None, alias="mediaType", description="movie | tv (required if tmdbId is set)."),
    season_number: int | None = Query(default=None, ge=0, alias="seasonNumber", description="null=whole work, 0=Specials, 1..N=Season N."),
    episode_number: int | None = Query(default=None, ge=1, alias="episodeNumber", description="Reserved for episode-level mappings."),
    refresh: bool = Query(default=False, description="Force upstream re-resolution (rate-limited)."),
) -> VideoResolveResponse:
    cleaned_imdb, cleaned_tmdb, cleaned_douban = _validate_video_ids(imdb_id, tmdb_id, douban_id, media_type)
    runtime = getattr(request.app.state, "runtime", None)
    if runtime is None:
        _raise_api_error(501, "NOT_IMPLEMENTED", "Video service runtime is not initialized yet.")
    await runtime.enforce_public_read(request, is_refresh=refresh)
    return await runtime.video_service.resolve_ids(
        imdb_id=cleaned_imdb,
        tmdb_id=cleaned_tmdb,
        douban_id=cleaned_douban,
        media_type=media_type,
        season_number=season_number,
        episode_number=episode_number,
        refresh=refresh,
    )


@router.get(
    "/metadata",
    response_model=VideoMetadataResponse,
    responses={
        400: {"model": ErrorResponse},
        401: {"model": ErrorResponse},
        404: {"model": ErrorResponse},
        409: {"model": ErrorResponse, "description": "Supplied external IDs refer to different works or seasons."},
        429: {"model": ErrorResponse},
        502: {"model": ErrorResponse},
        504: {"model": ErrorResponse},
    },
    summary="Get full video or single-season metadata with multi-platform ratings & artwork",
)
async def get_video_metadata(
    request: Request,
    imdb_id: str | None = Query(default=None, alias="imdbId", description="IMDb ID, e.g. tt0816692."),
    tmdb_id: int | None = Query(default=None, ge=1, alias="tmdbId", description="TMDB numeric ID (requires mediaType)."),
    douban_id: str | None = Query(default=None, alias="doubanId", description="Douban subject ID."),
    media_type: MediaType | None = Query(default=None, alias="mediaType", description="movie | tv (required if tmdbId is set)."),
    season_number: int | None = Query(default=None, ge=0, alias="seasonNumber", description="null=whole work, 0=Specials, 1..N=Season N."),
    episode_number: int | None = Query(default=None, ge=1, alias="episodeNumber", description="Reserved for future single-episode detail."),
    lang: str = Query(default="zh-CN", min_length=2, max_length=16, description="Preferred metadata language."),
    refresh: bool = Query(default=False, description="Force refresh from upstream (rate-limited; never overwrites valid cache with degraded failure)."),
) -> VideoMetadataResponse:
    cleaned_imdb, cleaned_tmdb, cleaned_douban = _validate_video_ids(imdb_id, tmdb_id, douban_id, media_type)
    runtime = getattr(request.app.state, "runtime", None)
    if runtime is None:
        _raise_api_error(501, "NOT_IMPLEMENTED", "Video service runtime is not initialized yet.")
    await runtime.enforce_public_read(request, is_refresh=refresh)
    return await runtime.video_service.get_metadata(
        imdb_id=cleaned_imdb,
        tmdb_id=cleaned_tmdb,
        douban_id=cleaned_douban,
        media_type=media_type,
        season_number=season_number,
        episode_number=episode_number,
        lang=lang,
        refresh=refresh,
    )


@router.post(
    "/ratings/batch",
    response_model=VideoRatingsBatchResponse,
    responses={
        400: {"model": ErrorResponse},
        401: {"model": ErrorResponse},
        409: {"model": ErrorResponse, "description": "One or more batch items supplied conflicting external IDs."},
        429: {"model": ErrorResponse},
    },
    summary="Batch query or refresh multi-platform ratings (local IMDb + cached/queued Douban & TMDB)",
)
async def batch_video_ratings(
    request: Request,
    body: VideoRatingsBatchRequest,
) -> VideoRatingsBatchResponse:
    runtime = getattr(request.app.state, "runtime", None)
    if runtime is None:
        _raise_api_error(501, "NOT_IMPLEMENTED", "Video service runtime is not initialized yet.")
    await runtime.enforce_public_read(request, is_refresh=body.refresh)
    return await runtime.video_service.get_ratings_batch(body)
