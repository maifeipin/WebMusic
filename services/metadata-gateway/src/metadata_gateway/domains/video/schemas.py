from __future__ import annotations

import re
from enum import Enum
from typing import Literal

from pydantic import Field, field_validator, model_validator

from metadata_gateway.core.schemas import ArtworkItem, CamelModel, ExternalIds, MediaRating, ResponseMeta

IMDB_ID_PATTERN = re.compile(r"^tt\d{5,10}$")
DOUBAN_ID_PATTERN = re.compile(r"^\d{4,12}$")

# SQLite internal sentinel representing "whole work" (maps to None in API layer)
WHOLE_WORK_SEASON_SENTINEL = -1
NO_EPISODE_SENTINEL = -1


def season_api_to_db(season_number: int | None) -> int:
    """Convert API seasonNumber (None=whole work, 0=Specials, >=1=Season N) to SQLite non-null key."""
    return WHOLE_WORK_SEASON_SENTINEL if season_number is None else season_number


def season_db_to_api(season_db: int) -> int | None:
    """Convert SQLite season key (-1=whole work, 0=Specials, >=1=Season N) back to API representation."""
    return None if season_db == WHOLE_WORK_SEASON_SENTINEL else season_db


def episode_api_to_db(episode_number: int | None) -> int:
    return NO_EPISODE_SENTINEL if episode_number is None else episode_number


def episode_db_to_api(episode_db: int) -> int | None:
    return None if episode_db == NO_EPISODE_SENTINEL else episode_db


class MediaType(str, Enum):
    """Canonical upstream media kind used to disambiguate TMDB movie vs tv IDs."""

    MOVIE = "movie"
    TV = "tv"


class SearchMediaType(str, Enum):
    """Allowed mediaType filter on GET /v1/videos/search."""

    ANY = "any"
    MOVIE = "movie"
    TV = "tv"


class WorkType(str, Enum):
    """High-level work classification aligned with consumer poster walls."""

    MOVIE = "movie"
    TV = "tv"
    DOCUMENTARY = "documentary"
    ANIME = "anime"


class VideoSearchCandidate(CamelModel):
    """Single candidate returned by GET /v1/videos/search (never triggers Douban detail scraping)."""

    media_type: MediaType
    work_type: WorkType
    tmdb_id: int | None = Field(default=None, ge=1)
    imdb_id: str | None = None
    douban_id: str | None = None
    title: str
    original_title: str | None = None
    release_year: int | None = None
    runtime_minutes: int | None = None
    episode_count: int | None = None
    overview: str | None = None
    poster_url: str | None = None
    poster_proxy_url: str | None = None
    backdrop_url: str | None = None
    backdrop_proxy_url: str | None = None
    ratings: list[MediaRating] = Field(default_factory=list)
    popularity: float | None = None


class VideoSearchResponse(CamelModel):
    """Response envelope for GET /v1/videos/search."""

    query: str
    year: int | None = None
    media_type: SearchMediaType
    total: int = Field(ge=0)
    items: list[VideoSearchCandidate] = Field(default_factory=list)
    meta: ResponseMeta


class IdMappingEvidence(CamelModel):
    """Single verified cross-platform ID mapping record with provenance."""

    target_provider: Literal["imdb", "tmdb", "douban", "tvdb"]
    external_id: str
    media_type: MediaType | None = None
    season_number: int | None = Field(default=None, ge=0, description="null=whole work, 0=Specials, 1..N=Season N.")
    episode_number: int | None = Field(default=None, ge=1, description="Reserved for future episode-level mappings.")
    source: str = Field(..., description="Provenance: wikidata_seed | tmdb_find | tmdb_external_ids | douban_direct | douban_ptgen | cache.")
    confidence: float = Field(..., ge=0.0, le=1.0)
    verified_at: str = Field(..., description="ISO-8601 UTC verification timestamp.")


class VideoResolveResponse(CamelModel):
    """Response envelope for GET /v1/videos/resolve."""

    found: bool
    media_type: MediaType | None = None
    season_number: int | None = Field(default=None, ge=0, description="null=whole work, 0=Specials, 1..N=Season N.")
    episode_number: int | None = Field(default=None, ge=1, description="Reserved for future episode-level resolution.")
    external_ids: ExternalIds
    canonical_urls: dict[str, str] = Field(default_factory=dict)
    mappings: list[IdMappingEvidence] = Field(default_factory=list)
    meta: ResponseMeta


class SeasonSummary(CamelModel):
    """Compact season entry included in whole-series VideoMetadataResponse.seasons."""

    season_number: int = Field(..., ge=0, description="0=Specials, 1..N=regular season number.")
    title: str | None = None
    release_year: int | None = None
    air_date: str | None = None
    episode_count: int | None = Field(default=None, ge=0)
    summary: str | None = None
    douban_id: str | None = None
    poster_url: str | None = None
    poster_proxy_url: str | None = None


class SeasonDetail(CamelModel):
    """Detailed single-season payload returned when seasonNumber != null (0 for Specials, 1..N for seasons)."""

    season_number: int = Field(..., ge=0, description="0=Specials, 1..N=regular season number.")
    title: str | None = None
    release_year: int | None = None
    air_date: str | None = None
    episode_count: int | None = Field(default=None, ge=0)
    summary: str | None = None
    douban_id: str | None = None
    poster_url: str | None = None
    poster_proxy_url: str | None = None
    ratings: list[MediaRating] = Field(default_factory=list)


class VideoMetadataResponse(CamelModel):
    """Full metadata response for GET /v1/videos/metadata (movie, whole TV series, or single season)."""

    work_type: WorkType
    media_type: MediaType
    season_number: int | None = Field(default=None, ge=0, description="null=whole work, 0=Specials, 1..N=Season N.")
    episode_number: int | None = Field(default=None, ge=1, description="Reserved for future single-episode detail.")
    title: str
    original_title: str | None = None
    release_year: int | None = None
    release_date: str | None = None
    runtime_minutes: int | None = None
    season_count: int | None = None
    episode_count: int | None = None
    genres: list[str] = Field(default_factory=list)
    countries: list[str] = Field(default_factory=list)
    languages: list[str] = Field(default_factory=list)
    summary: str | None = None
    directors: list[str] = Field(default_factory=list)
    actors: list[str] = Field(default_factory=list)
    external_ids: ExternalIds
    canonical_urls: dict[str, str] = Field(default_factory=dict)
    ratings: list[MediaRating] = Field(default_factory=list)
    artworks: list[ArtworkItem] = Field(default_factory=list)
    seasons: list[SeasonSummary] = Field(default_factory=list)
    season_detail: SeasonDetail | None = None
    meta: ResponseMeta


class VideoRatingBatchItemRequest(CamelModel):
    """Single lookup descriptor inside POST /v1/videos/ratings/batch."""

    key: str | None = Field(default=None, description="Opaque caller correlation key (echoed back unchanged).")
    imdb_id: str | None = None
    tmdb_id: int | None = Field(default=None, ge=1)
    douban_id: str | None = None
    media_type: MediaType | None = None
    season_number: int | None = Field(default=None, ge=0, description="null=whole work, 0=Specials, 1..N=Season N.")
    episode_number: int | None = Field(default=None, ge=1, description="Reserved for future episode ratings.")

    @field_validator("imdb_id")
    @classmethod
    def _validate_imdb_id(cls, value: str | None) -> str | None:
        if value is None or value == "":
            return None
        cleaned = value.strip().lower()
        if not IMDB_ID_PATTERN.match(cleaned):
            raise ValueError("imdbId must match tt followed by 5-10 digits")
        return cleaned

    @field_validator("douban_id")
    @classmethod
    def _validate_douban_id(cls, value: str | None) -> str | None:
        if value is None or value == "":
            return None
        cleaned = value.strip()
        if not DOUBAN_ID_PATTERN.match(cleaned):
            raise ValueError("doubanId must be 4-12 numeric digits")
        return cleaned

    @model_validator(mode="after")
    def _validate_identifiers(self) -> "VideoRatingBatchItemRequest":
        if not any([self.imdb_id, self.tmdb_id, self.douban_id]):
            raise ValueError("At least one of imdbId, tmdbId, or doubanId must be provided")
        if self.tmdb_id is not None and self.media_type is None:
            raise ValueError("mediaType ('movie' or 'tv') is required when tmdbId is specified")
        return self


class VideoRatingsBatchRequest(CamelModel):
    """Request body for POST /v1/videos/ratings/batch."""

    items: list[VideoRatingBatchItemRequest] = Field(..., min_length=1, max_length=50)
    include_douban: bool = Field(default=True, description="Whether to include Douban rating lookup/refresh.")
    include_tmdb: bool = Field(default=True, description="Whether to include TMDB rating lookup/refresh.")
    refresh: bool = Field(default=False, description="Force refresh remote ratings bypassing fresh cache (rate-limited).")


class VideoRatingBatchItemResponse(CamelModel):
    """Single item result inside POST /v1/videos/ratings/batch."""

    key: str | None = None
    imdb_id: str | None = None
    tmdb_id: int | None = None
    douban_id: str | None = None
    media_type: MediaType | None = None
    season_number: int | None = None
    episode_number: int | None = None
    ratings: list[MediaRating] = Field(default_factory=list)
    meta: ResponseMeta


class VideoRatingsBatchResponse(CamelModel):
    """Response envelope for POST /v1/videos/ratings/batch."""

    items: list[VideoRatingBatchItemResponse] = Field(default_factory=list)
    meta: ResponseMeta
