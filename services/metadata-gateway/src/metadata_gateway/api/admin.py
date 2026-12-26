from __future__ import annotations

from fastapi import APIRouter, HTTPException, Query, Request

from metadata_gateway.core.schemas import AdminStatsResponse, AdminSyncResponse, ErrorDetail, ErrorResponse

router = APIRouter(prefix="/v1/admin", tags=["Admin"])


def _not_implemented() -> None:
    raise HTTPException(
        status_code=501,
        detail=ErrorResponse(
            error=ErrorDetail(code="NOT_IMPLEMENTED", message="Admin runtime is not initialized yet.")
        ).model_dump(by_alias=True),
    )


@router.get(
    "/stats",
    response_model=AdminStatsResponse,
    responses={401: {"model": ErrorResponse}, 403: {"model": ErrorResponse}, 503: {"model": ErrorResponse}},
    summary="Operational metrics, provider health, cache hit rate, latency P95, and disk usage (Admin API Key required)",
)
async def get_admin_stats(request: Request) -> AdminStatsResponse:
    runtime = getattr(request.app.state, "runtime", None)
    if runtime is None:
        _not_implemented()
    await runtime.enforce_admin(request)
    return await runtime.get_admin_stats()


@router.post(
    "/sync/imdb",
    response_model=AdminSyncResponse,
    responses={401: {"model": ErrorResponse}, 403: {"model": ErrorResponse}, 503: {"model": ErrorResponse}},
    summary="Trigger IMDb daily ratings TSV dataset synchronization (Admin API Key required)",
)
async def trigger_imdb_sync(
    request: Request,
    background: bool = Query(default=True, description="Run synchronization asynchronously in background."),
) -> AdminSyncResponse:
    runtime = getattr(request.app.state, "runtime", None)
    if runtime is None:
        _not_implemented()
    await runtime.enforce_admin(request)
    return await runtime.trigger_imdb_sync(background=background)


@router.post(
    "/sync/wikidata",
    response_model=AdminSyncResponse,
    responses={401: {"model": ErrorResponse}, 403: {"model": ErrorResponse}, 503: {"model": ErrorResponse}},
    summary="Import/reload Wikidata offline ID mapping seed into SQLite (Admin API Key required)",
)
async def trigger_wikidata_sync(
    request: Request,
    background: bool = Query(default=False, description="Run import asynchronously in background."),
) -> AdminSyncResponse:
    runtime = getattr(request.app.state, "runtime", None)
    if runtime is None:
        _not_implemented()
    await runtime.enforce_admin(request)
    return await runtime.trigger_wikidata_sync(background=background)
