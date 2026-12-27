from __future__ import annotations

from typing import Any

from fastapi import HTTPException
from fastmcp import FastMCP

from metadata_gateway import SERVICE_NAME
from metadata_gateway.core.schemas import ErrorDetail, ErrorResponse
from metadata_gateway.domains.video.schemas import (
    DOUBAN_ID_PATTERN,
    IMDB_ID_PATTERN,
    MediaType,
    SearchMediaType,
    VideoRatingBatchItemRequest,
    VideoRatingsBatchRequest,
)


def _format_http_exception(exc: HTTPException) -> dict[str, Any]:
    if isinstance(exc.detail, dict) and "error" in exc.detail:
        return exc.detail
    return ErrorResponse(
        error=ErrorDetail(code=f"HTTP_{exc.status_code}", message=str(exc.detail))
    ).model_dump(by_alias=True)


def _validate_ids(
    imdb_id: str | None,
    tmdb_id: int | None,
    douban_id: str | None,
    media_type: str | None,
) -> tuple[str | None, int | None, str | None, MediaType | None, dict[str, Any] | None]:
    c_imdb = imdb_id.strip().lower() if imdb_id and imdb_id.strip() else None
    c_douban = douban_id.strip() if douban_id and douban_id.strip() else None
    mt_enum: MediaType | None = None

    if media_type is not None and media_type.strip():
        try:
            mt_enum = MediaType(media_type.strip().lower())
        except ValueError:
            return (
                None,
                None,
                None,
                None,
                ErrorResponse(
                    error=ErrorDetail(code="INVALID_PARAMETER", message="media_type must be 'movie' or 'tv'.")
                ).model_dump(by_alias=True),
            )

    if c_imdb and not IMDB_ID_PATTERN.match(c_imdb):
        return (
            None,
            None,
            None,
            None,
            ErrorResponse(
                error=ErrorDetail(code="INVALID_PARAMETER", message="imdb_id must match ^tt\\d{5,10}$")
            ).model_dump(by_alias=True),
        )
    if c_douban and not DOUBAN_ID_PATTERN.match(c_douban):
        return (
            None,
            None,
            None,
            None,
            ErrorResponse(
                error=ErrorDetail(code="INVALID_PARAMETER", message="douban_id must be 4-12 numeric digits")
            ).model_dump(by_alias=True),
        )
    if not any([c_imdb, tmdb_id, c_douban]):
        return (
            None,
            None,
            None,
            None,
            ErrorResponse(
                error=ErrorDetail(
                    code="INVALID_PARAMETER",
                    message="At least one of imdb_id, tmdb_id, or douban_id must be provided.",
                )
            ).model_dump(by_alias=True),
        )
    if tmdb_id is not None and mt_enum is None:
        return (
            None,
            None,
            None,
            None,
            ErrorResponse(
                error=ErrorDetail(
                    code="INVALID_PARAMETER",
                    message="media_type ('movie' or 'tv') is required when tmdb_id is provided.",
                )
            ).model_dump(by_alias=True),
        )
    return c_imdb, tmdb_id, c_douban, mt_enum, None


def build_mcp_server(runtime: Any) -> FastMCP:
    """Create FastMCP thin-shell server delegating directly to GatewayRuntime & VideoMetadataService."""
    mcp = FastMCP(
        name=SERVICE_NAME,
        instructions=(
            "MediaMetadataGateway tools for searching movies/TV shows, resolving IMDb/TMDB/Douban IDs, "
            "fetching full or single-season metadata, and checking multi-platform ratings. "
            "Image tools return structured proxy URLs only (never raw base64 image data)."
        ),
    )

    @mcp.tool(
        name="search_video",
        description=(
            "Search movies and TV series by Chinese or English title (TMDB + local IMDb + local Wikidata; "
            "never scrapes Douban). Returns candidates with ratings and image proxy URLs."
        ),
    )
    async def search_video(
        query: str,
        year: int | None = None,
        media_type: str = "any",
        limit: int = 5,
        lang: str = "zh-CN",
    ) -> dict[str, Any]:
        try:
            mt = SearchMediaType(media_type.strip().lower())
        except ValueError:
            return ErrorResponse(
                error=ErrorDetail(code="INVALID_PARAMETER", message="media_type must be 'any', 'movie', or 'tv'.")
            ).model_dump(by_alias=True)
        clamped_limit = max(1, min(20, int(limit)))
        try:
            resp = await runtime.video_service.search(
                query=query.strip(),
                year=year,
                media_type=mt,
                limit=clamped_limit,
                lang=lang,
                refresh=False,
            )
            return resp.model_dump(by_alias=True)
        except HTTPException as exc:
            return _format_http_exception(exc)

    @mcp.tool(
        name="resolve_video_ids",
        description=(
            "Resolve cross-platform video IDs (IMDb <-> TMDB <-> Douban) with provenance and confidence. "
            "season_number: null=whole work, 0=Specials, 1..N=season N. Never guesses unconfirmed mappings."
        ),
    )
    async def resolve_video_ids(
        imdb_id: str | None = None,
        tmdb_id: int | None = None,
        douban_id: str | None = None,
        media_type: str | None = None,
        season_number: int | None = None,
        episode_number: int | None = None,
        refresh: bool = False,
    ) -> dict[str, Any]:
        c_imdb, c_tmdb, c_douban, mt_enum, err = _validate_ids(imdb_id, tmdb_id, douban_id, media_type)
        if err is not None:
            return err
        try:
            resp = await runtime.video_service.resolve_ids(
                imdb_id=c_imdb,
                tmdb_id=c_tmdb,
                douban_id=c_douban,
                media_type=mt_enum,
                season_number=season_number,
                episode_number=episode_number,
                refresh=refresh,
            )
            return resp.model_dump(by_alias=True)
        except HTTPException as exc:
            return _format_http_exception(exc)

    @mcp.tool(
        name="get_video_metadata",
        description=(
            "Fetch complete movie, whole TV series, or single-season metadata including ratings, credits, "
            "and structured artwork URLs (proxyUrl + url; never raw base64). "
            "season_number: null=whole work, 0=Specials, 1..N=season N."
        ),
    )
    async def get_video_metadata(
        imdb_id: str | None = None,
        tmdb_id: int | None = None,
        douban_id: str | None = None,
        media_type: str | None = None,
        season_number: int | None = None,
        episode_number: int | None = None,
        lang: str = "zh-CN",
        refresh: bool = False,
    ) -> dict[str, Any]:
        c_imdb, c_tmdb, c_douban, mt_enum, err = _validate_ids(imdb_id, tmdb_id, douban_id, media_type)
        if err is not None:
            return err
        try:
            resp = await runtime.video_service.get_metadata(
                imdb_id=c_imdb,
                tmdb_id=c_tmdb,
                douban_id=c_douban,
                media_type=mt_enum,
                season_number=season_number,
                episode_number=episode_number,
                lang=lang,
                refresh=refresh,
            )
            return resp.model_dump(by_alias=True)
        except HTTPException as exc:
            return _format_http_exception(exc)

    @mcp.tool(
        name="get_video_ratings",
        description=(
            "Batch query or refresh multi-platform ratings (IMDb local + Douban + TMDB) for up to 50 works/seasons."
        ),
    )
    async def get_video_ratings(
        items: list[dict[str, Any]],
        include_douban: bool = True,
        include_tmdb: bool = True,
        refresh: bool = False,
    ) -> dict[str, Any]:
        try:
            parsed_items = [VideoRatingBatchItemRequest.model_validate(it) for it in items]
            req = VideoRatingsBatchRequest(
                items=parsed_items,
                include_douban=include_douban,
                include_tmdb=include_tmdb,
                refresh=refresh,
            )
            resp = await runtime.video_service.get_ratings_batch(req)
            return resp.model_dump(by_alias=True)
        except HTTPException as exc:
            return _format_http_exception(exc)
        except Exception as exc:
            return ErrorResponse(
                error=ErrorDetail(code="VALIDATION_ERROR", message=str(exc))
            ).model_dump(by_alias=True)

    @mcp.tool(
        name="get_gateway_health",
        description="Inspect MediaMetadataGateway health, dataset sync counts, and Douban circuit breaker state.",
    )
    async def get_gateway_health() -> dict[str, Any]:
        health = await runtime.get_health()
        return health.model_dump(by_alias=True)

    return mcp


def create_mcp_http_app(mcp_server: FastMCP) -> Any:
    """Create mountable ASGI Streamable HTTP app for FastMCP."""
    return mcp_server.http_app(
        path="/",
        json_response=True,
        stateless_http=True,
        transport="http",
    )
