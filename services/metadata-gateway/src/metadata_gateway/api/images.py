from __future__ import annotations

from fastapi import APIRouter, Header, HTTPException, Query, Request
from fastapi.responses import Response

from metadata_gateway.core.schemas import ErrorDetail, ErrorResponse

router = APIRouter(prefix="/v1/images", tags=["Images"])


@router.get(
    "/proxy",
    responses={
        200: {
            "description": "Validated raw binary image stream with ETag & cache headers.",
            "content": {
                "image/jpeg": {},
                "image/png": {},
                "image/webp": {},
            },
        },
        304: {"description": "Not Modified (ETag matched If-None-Match)."},
        400: {"model": ErrorResponse, "description": "URL blocked by HTTPS/host allowlist or anti-SSRF rules."},
        401: {"model": ErrorResponse},
        429: {"model": ErrorResponse, "description": "Image proxy rate limit exceeded."},
        502: {"model": ErrorResponse, "description": "Upstream returned non-image, fake/tiny payload, or unreadable image."},
        504: {"model": ErrorResponse, "description": "Upstream image download timed out."},
    },
    summary="SSRF-safe allowlisted image proxy with persistent disk cache, ETag, and format verification",
)
async def proxy_image(
    request: Request,
    url: str = Query(..., min_length=10, max_length=2048, description="HTTPS image URL on an allowlisted upstream host."),
    refresh: bool = Query(default=False, description="Force re-fetch from upstream (falls back to valid disk cache on error)."),
    if_none_match: str | None = Header(default=None, alias="If-None-Match"),
) -> Response:
    runtime = getattr(request.app.state, "runtime", None)
    if runtime is None:
        raise HTTPException(
            status_code=501,
            detail=ErrorResponse(
                error=ErrorDetail(code="NOT_IMPLEMENTED", message="Image proxy service is not initialized yet.")
            ).model_dump(by_alias=True),
        )
    await runtime.enforce_image_proxy(request, is_refresh=refresh)
    return await runtime.image_proxy.fetch_response(url=url, if_none_match=if_none_match, refresh=refresh)
