from __future__ import annotations

from urllib.parse import quote

from metadata_gateway.config import Settings
from metadata_gateway.domains.video.schemas import MediaType


class ProviderError(RuntimeError):
    """Base error raised by upstream metadata providers."""

    def __init__(self, provider: str, message: str, *, code: str = "UPSTREAM_UNAVAILABLE") -> None:
        super().__init__(message)
        self.provider = provider
        self.code = code


class ProviderUnconfiguredError(ProviderError):
    def __init__(self, provider: str, message: str) -> None:
        super().__init__(provider, message, code="PROVIDER_UNCONFIGURED")


class ProviderTimeoutError(ProviderError):
    def __init__(self, provider: str, message: str) -> None:
        super().__init__(provider, message, code="UPSTREAM_TIMEOUT")


class ProviderNotFoundError(ProviderError):
    def __init__(self, provider: str, message: str) -> None:
        super().__init__(provider, message, code="NOT_FOUND")


class ProviderRateLimitError(ProviderError):
    def __init__(self, provider: str, message: str) -> None:
        super().__init__(provider, message, code="UPSTREAM_RATE_LIMITED")


def build_proxy_url(settings: Settings, upstream_url: str | None) -> str | None:
    if not upstream_url:
        return None
    encoded = quote(upstream_url, safe="")
    prefix = settings.gateway_public_base_url
    return f"{prefix}/v1/images/proxy?url={encoded}" if prefix else f"/v1/images/proxy?url={encoded}"


def build_canonical_urls(
    *,
    imdb_id: str | None = None,
    tmdb_id: int | None = None,
    media_type: MediaType | None = None,
    douban_id: str | None = None,
    season_number: int | None = None,
) -> dict[str, str]:
    urls: dict[str, str] = {}
    if imdb_id:
        urls["imdb"] = f"https://www.imdb.com/title/{imdb_id}/"
    if tmdb_id is not None and media_type is not None:
        if media_type == MediaType.TV and season_number is not None:
            urls["tmdb"] = f"https://www.themoviedb.org/tv/{tmdb_id}/season/{season_number}"
        else:
            urls["tmdb"] = f"https://www.themoviedb.org/{media_type.value}/{tmdb_id}"
    if douban_id:
        urls["douban"] = f"https://movie.douban.com/subject/{douban_id}/"
    return urls
