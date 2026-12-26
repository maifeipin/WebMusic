from __future__ import annotations

import time
from typing import Any

from fastapi import FastAPI, HTTPException, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from metadata_gateway import SERVICE_NAME, __version__
from metadata_gateway.api.router import api_router
from metadata_gateway.config import Settings
from metadata_gateway.core.schemas import ErrorDetail, ErrorResponse


def create_app(settings: Settings | None = None) -> FastAPI:
    """Create the MediaMetadataGateway FastAPI application."""
    cfg = settings or Settings()

    app = FastAPI(
        title=SERVICE_NAME,
        version=__version__,
        description=(
            "Standalone homelab media metadata HTTP + MCP gateway with SQLite WAL caching, "
            "TMDB v3, IMDb daily TSV, Wikidata ID resolution, pluggable Douban provider, and "
            "SSRF-safe disk-cached image proxy."
        ),
        openapi_tags=[
            {"name": "Operations", "description": "Liveness and readiness probes."},
            {"name": "Videos", "description": "Video search, cross-platform ID resolution, full/season metadata, and batch ratings."},
            {"name": "Images", "description": "SSRF-safe allowlisted image proxy with ETag and disk cache."},
            {"name": "Admin", "description": "Protected operational metrics and dataset synchronization endpoints."},
        ],
    )
    app.state.settings = cfg
    app.state.started_at = time.monotonic()
    app.state.runtime = None

    @app.exception_handler(HTTPException)
    async def _http_exception_handler(_request: Request, exc: HTTPException) -> JSONResponse:
        if isinstance(exc.detail, dict) and "error" in exc.detail:
            return JSONResponse(status_code=exc.status_code, content=exc.detail, headers=exc.headers)
        payload = ErrorResponse(
            error=ErrorDetail(code=f"HTTP_{exc.status_code}", message=str(exc.detail))
        ).model_dump(by_alias=True)
        return JSONResponse(status_code=exc.status_code, content=payload, headers=exc.headers)

    @app.exception_handler(RequestValidationError)
    async def _validation_exception_handler(_request: Request, exc: RequestValidationError) -> JSONResponse:
        errors: list[dict[str, Any]] = []
        for err in exc.errors():
            errors.append(
                {
                    "loc": [str(part) for part in err.get("loc", [])],
                    "msg": err.get("msg", "Invalid value"),
                    "type": err.get("type", "validation_error"),
                }
            )
        payload = ErrorResponse(
            error=ErrorDetail(
                code="VALIDATION_ERROR",
                message="Request validation failed.",
                details={"errors": errors},
            )
        ).model_dump(by_alias=True)
        return JSONResponse(status_code=400, content=payload)

    app.include_router(api_router)
    return app


app = create_app()
