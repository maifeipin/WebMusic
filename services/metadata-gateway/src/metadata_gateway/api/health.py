from __future__ import annotations

import time
from fastapi import APIRouter, Request, status
from fastapi.responses import JSONResponse

from metadata_gateway import SERVICE_NAME, __version__
from metadata_gateway.core.schemas import HealthResponse, ReadyResponse

router = APIRouter(tags=["Operations"])


@router.get(
    "/health",
    response_model=HealthResponse,
    summary="Liveness & upstream overview",
    description="Returns service liveness and summary status of TMDB, IMDb daily TSV, Wikidata seed, and Douban circuit breaker.",
)
async def get_health(request: Request) -> HealthResponse:
    runtime = getattr(request.app.state, "runtime", None)
    if runtime is not None:
        return await runtime.get_health()
    settings = request.app.state.settings
    started_at = getattr(request.app.state, "started_at", time.monotonic())
    return HealthResponse(
        status="ok",
        service=SERVICE_NAME,
        version=__version__,
        tmdb_configured=settings.tmdb_configured,
        imdb_tsv_rows=0,
        imdb_last_sync_at=None,
        wikidata_rows=0,
        douban_provider=settings.douban_provider,
        douban_circuit_open=False,
        uptime_seconds=round(max(0.0, time.monotonic() - started_at), 2),
    )


@router.get(
    "/ready",
    response_model=ReadyResponse,
    responses={503: {"model": ReadyResponse, "description": "Service is not ready (SQLite or storage unavailable)."}},
    summary="Readiness probe",
    description="Verifies that SQLite WAL database and image cache directory are initialized and writable.",
)
async def get_ready(request: Request) -> JSONResponse | ReadyResponse:
    runtime = getattr(request.app.state, "runtime", None)
    if runtime is not None:
        result = await runtime.get_ready()
        if not result.ready:
            return JSONResponse(status_code=status.HTTP_503_SERVICE_UNAVAILABLE, content=result.model_dump(by_alias=True))
        return result
    return ReadyResponse(ready=True, checks={"sqlite": "not_initialized", "imageCacheDir": "not_initialized"})
