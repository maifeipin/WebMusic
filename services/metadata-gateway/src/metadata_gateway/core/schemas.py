from __future__ import annotations

from datetime import datetime, timezone
from enum import Enum
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field
from pydantic.alias_generators import to_camel


def utc_now_iso() -> str:
    """Return canonical ISO-8601 UTC timestamp with Z suffix."""
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def utc_now_ts() -> int:
    """Return current Unix timestamp in integer seconds."""
    return int(datetime.now(timezone.utc).timestamp())


class CamelModel(BaseModel):
    """Base Pydantic model serializing fields as camelCase while accepting snake_case or camelCase."""

    model_config = ConfigDict(
        alias_generator=to_camel,
        populate_by_name=True,
        extra="ignore",
    )


class MediaImageType(str, Enum):
    """Unified artwork usage contract aligned across MediaMetadataGateway and clients."""

    POSTER = "poster"
    BACKDROP = "backdrop"
    THUMBNAIL = "thumbnail"
    FOLDER = "folder"
    ALBUM = "album"
    LOGO = "logo"


class ResponseMeta(CamelModel):
    """Standard provenance, cache, and degradation metadata attached to gateway responses."""

    fetched_at: str = Field(default_factory=utc_now_iso, description="ISO-8601 UTC timestamp when payload was fetched or assembled.")
    cache_hit: bool = Field(default=False, description="Whether this response was served from local SQLite cache.")
    stale: bool = Field(default=False, description="True when returning stale cached data after upstream failure.")
    degraded: bool = Field(default=False, description="True when one or more upstream providers failed or were circuit-broken.")
    providers_used: list[str] = Field(default_factory=list, description="Providers that contributed data to this response.")
    failed_providers: list[str] = Field(default_factory=list, description="Providers that failed or were skipped due to outage/circuit breaker.")
    warnings: list[str] = Field(default_factory=list, description="Machine-readable diagnostic warnings.")


class ErrorDetail(CamelModel):
    """Machine-readable error payload."""

    code: str = Field(..., description="Stable machine-readable error code.")
    message: str = Field(..., description="Human-readable error description.")
    details: dict[str, Any] | None = Field(default=None, description="Optional structured diagnostic details.")


class ErrorResponse(CamelModel):
    """Standard error envelope returned on 4xx/5xx responses."""

    error: ErrorDetail
    meta: ResponseMeta | None = None


class MediaRating(CamelModel):
    """Structured multi-platform rating entry."""

    provider: str = Field(..., description="Rating source identifier: douban | imdb | tmdb.")
    score: float = Field(..., ge=0.0, le=10.0, description="Numeric score on maxScore scale.")
    max_score: float = Field(default=10.0, gt=0.0, description="Maximum possible score (10.0).")
    vote_count: int | None = Field(default=None, ge=0, description="Total number of user ratings/votes.")
    season_number: int | None = Field(default=None, ge=0, description="null=whole work, 0=Specials, 1..N=season number.")
    episode_number: int | None = Field(default=None, ge=1, description="Reserved for episode-level ratings.")
    updated_at: int | None = Field(default=None, description="Unix timestamp in seconds when rating was observed.")
    observed_at: str | None = Field(default=None, description="ISO-8601 UTC timestamp when rating was observed.")
    status: Literal["ok", "stale", "unavailable"] = Field(default="ok")


class ExternalIds(CamelModel):
    """Cross-platform external identifiers for a work or season."""

    imdb_id: str | None = Field(default=None, description="IMDb title identifier (e.g. tt0816692).")
    tmdb_id: int | None = Field(default=None, ge=1, description="TMDB numeric ID (disambiguated by mediaType).")
    douban_id: str | None = Field(default=None, description="Douban subject ID (whole work or specific season).")
    tvdb_id: str | None = Field(default=None, description="Optional TVDB identifier.")


class ArtworkItem(CamelModel):
    """Metadata for a single artwork asset (poster, backdrop, logo, thumbnail)."""

    image_type: MediaImageType
    source: str = Field(..., description="Origin provider: tmdb | douban | imdb.")
    url: str = Field(..., description="Original upstream HTTPS URL.")
    proxy_url: str = Field(..., description="Gateway safe image proxy URL (/v1/images/proxy?url=...).")
    width: int | None = Field(default=None, ge=1)
    height: int | None = Field(default=None, ge=1)
    language: str | None = Field(default=None)


class ProviderStatusSnapshot(CamelModel):
    """Health and circuit-breaker snapshot for an upstream provider or dataset."""

    name: str
    enabled: bool = True
    configured: bool = True
    healthy: bool = True
    circuit_open: bool = False
    consecutive_failures: int = 0
    last_error: str | None = None
    details: dict[str, Any] = Field(default_factory=dict)


class HealthResponse(CamelModel):
    """Liveness and high-level upstream health response for GET /health."""

    status: Literal["ok", "degraded"] = "ok"
    service: str = "MediaMetadataGateway"
    version: str
    tmdb_configured: bool
    imdb_tsv_rows: int = 0
    imdb_last_sync_at: str | None = None
    wikidata_rows: int = 0
    douban_provider: str = "direct"
    douban_circuit_open: bool = False
    uptime_seconds: float = 0.0


class ReadyResponse(CamelModel):
    """Readiness probe response for GET /ready."""

    ready: bool
    checks: dict[str, str]


class AdminStatsResponse(CamelModel):
    """Operational telemetry snapshot for GET /v1/admin/stats."""

    service: str = "MediaMetadataGateway"
    version: str
    uptime_seconds: float
    providers: list[ProviderStatusSnapshot] = Field(default_factory=list)
    requests_total: int = 0
    requests_by_route: dict[str, int] = Field(default_factory=dict)
    cache_hits: int = 0
    cache_misses: int = 0
    cache_hit_rate: float = 0.0
    avg_latency_ms: float = 0.0
    p95_latency_ms: float = 0.0
    imdb_tsv_rows: int = 0
    imdb_last_sync_at: str | None = None
    imdb_sync_in_progress: bool = False
    wikidata_mapping_rows: int = 0
    douban_provider: str = "direct"
    douban_circuit_open: bool = False
    image_cache_files: int = 0
    image_cache_bytes: int = 0
    image_cache_max_bytes: int = 0
    sqlite_db_bytes: int = 0
    sqlite_wal_bytes: int = 0


class AdminSyncResponse(CamelModel):
    """Response returned by POST /v1/admin/sync/imdb and POST /v1/admin/sync/wikidata."""

    dataset: Literal["imdb", "wikidata"]
    status: Literal["started", "completed", "already_running", "failed"]
    rows_affected: int | None = None
    duration_ms: float | None = None
    message: str | None = None
