from __future__ import annotations

import secrets
from ipaddress import IPv4Address, IPv4Network, IPv6Address, IPv6Network, ip_address

from fastapi import HTTPException, Request

from metadata_gateway.config import Settings
from metadata_gateway.core.rate_limit import SlidingWindowRateLimiter
from metadata_gateway.core.schemas import ErrorDetail, ErrorResponse


def raise_error(
    status_code: int,
    code: str,
    message: str,
    details: dict | None = None,
    headers: dict[str, str] | None = None,
) -> None:
    payload = ErrorResponse(error=ErrorDetail(code=code, message=message, details=details)).model_dump(by_alias=True)
    raise HTTPException(status_code=status_code, detail=payload, headers=headers)


def extract_api_key_from_headers(headers: dict[str, str] | object) -> str | None:
    """Read API key from X-API-Key or Authorization: Bearer <key>."""
    get = headers.get  # type: ignore[attr-defined]
    direct = get("x-api-key") or get("X-API-Key")
    if direct and str(direct).strip():
        return str(direct).strip()
    auth = get("authorization") or get("Authorization")
    if auth:
        text = str(auth).strip()
        if text.lower().startswith("bearer "):
            token = text[7:].strip()
            if token:
                return token
    return None


def get_client_ip(request: Request) -> str:
    """Resolve direct peer IP (never trusting spoofable X-Forwarded-For on LAN)."""
    client = request.client
    if client is None or not client.host:
        return "unknown"
    host = client.host.strip()
    if host == "testclient":
        return "127.0.0.1"
    return host


def is_trusted_lan(host: str, cidrs: list[IPv4Network | IPv6Network]) -> bool:
    try:
        addr = ip_address(host)
    except ValueError:
        return False
    if isinstance(addr, IPv6Address) and addr.ipv4_mapped is not None:
        addr = addr.ipv4_mapped
    for net in cidrs:
        if isinstance(addr, IPv4Address) and isinstance(net, IPv4Network) and addr in net:
            return True
        if isinstance(addr, IPv6Address) and isinstance(net, IPv6Network) and addr in net:
            return True
    return False


def _matches_any_key(provided: str | None, valid_keys: list[str]) -> bool:
    if not provided:
        return False
    for expected in valid_keys:
        if expected and secrets.compare_digest(provided, expected):
            return True
    return False


async def enforce_public_read_auth(
    request: Request,
    settings: Settings,
    refresh_limiter: SlidingWindowRateLimiter,
    is_refresh: bool = False,
) -> str:
    """Enforce trusted-LAN or API-key access on read endpoints and rate-limit refresh=true."""
    client_ip = get_client_ip(request)
    provided = extract_api_key_from_headers(request.headers)
    valid_keys = [k for k in (settings.effective_gateway_api_key, settings.effective_admin_api_key) if k]

    allowed_by_lan = settings.public_read_allow_trusted_lan and is_trusted_lan(client_ip, settings.parsed_trusted_cidrs)
    allowed_by_key = _matches_any_key(provided, valid_keys)

    if not (allowed_by_lan or allowed_by_key):
        if provided:
            raise_error(403, "FORBIDDEN", "Invalid API key.")
        raise_error(401, "UNAUTHORIZED", "API key required for non-trusted client.")

    if is_refresh:
        ok, retry_after = await refresh_limiter.allow(client_ip)
        if not ok:
            raise_error(
                429,
                "RATE_LIMITED",
                "Refresh rate limit exceeded. Please retry later.",
                details={"scope": "refresh", "retryAfterSeconds": retry_after},
                headers={"Retry-After": str(retry_after)},
            )
    return client_ip


async def enforce_image_proxy_auth(
    request: Request,
    settings: Settings,
    image_limiter: SlidingWindowRateLimiter,
    refresh_limiter: SlidingWindowRateLimiter,
    is_refresh: bool = False,
) -> str:
    """Enforce LAN/key auth plus mandatory image-proxy rate limiting."""
    client_ip = await enforce_public_read_auth(request, settings, refresh_limiter, is_refresh=is_refresh)
    ok, retry_after = await image_limiter.allow(client_ip)
    if not ok:
        raise_error(
            429,
            "RATE_LIMITED",
            "Image proxy rate limit exceeded. Please retry later.",
            details={"scope": "image_proxy", "retryAfterSeconds": retry_after},
            headers={"Retry-After": str(retry_after)},
        )
    return client_ip


async def enforce_admin_auth(request: Request, settings: Settings) -> None:
    """Enforce mandatory Admin API key (fail-closed if no admin/gateway key configured)."""
    expected = settings.effective_admin_api_key
    if not expected:
        raise_error(
            503,
            "ADMIN_AUTH_UNCONFIGURED",
            "Admin endpoints are disabled until ADMIN_API_KEY (or GATEWAY_API_KEY) is configured.",
        )
    provided = extract_api_key_from_headers(request.headers)
    if not provided:
        raise_error(401, "UNAUTHORIZED", "Admin API key required.")
    if not secrets.compare_digest(provided, expected):
        raise_error(403, "FORBIDDEN", "Invalid admin API key.")


def validate_mcp_headers(headers: dict[str, str], settings: Settings) -> tuple[bool, int, str]:
    """Validate MCP endpoint API key policy (enabled by default)."""
    if not settings.mcp_require_api_key:
        return True, 200, "ok"
    expected = settings.effective_mcp_api_key
    if not expected:
        return False, 503, "MCP endpoint requires MCP_API_KEY (or GATEWAY_API_KEY) to be configured."
    provided = extract_api_key_from_headers(headers)
    if not provided:
        return False, 401, "MCP API key required."
    if not secrets.compare_digest(provided, expected):
        return False, 403, "Invalid MCP API key."
    return True, 200, "ok"
