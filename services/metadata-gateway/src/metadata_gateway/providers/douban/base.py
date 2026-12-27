from __future__ import annotations

from abc import ABC, abstractmethod
from dataclasses import dataclass, field

from metadata_gateway.core.schemas import ProviderStatusSnapshot
from metadata_gateway.providers.base import ProviderError


class DoubanCircuitOpenError(ProviderError):
    def __init__(self, remaining_seconds: int) -> None:
        super().__init__(
            "douban",
            f"Douban circuit breaker is open (cooldown {remaining_seconds}s remaining).",
            code="DOUBAN_CIRCUIT_OPEN",
        )
        self.remaining_seconds = remaining_seconds


class DoubanBlockedError(ProviderError):
    def __init__(self, reason: str) -> None:
        super().__init__("douban", f"Douban access restricted or challenge detected: {reason}", code="DOUBAN_BLOCKED")


@dataclass(slots=True)
class DoubanSubjectData:
    """Normalized metadata & rating extracted from a Douban subject (movie or single TV season)."""

    douban_id: str
    title: str | None = None
    original_title: str | None = None
    year: int | None = None
    imdb_id: str | None = None
    score: float | None = None
    vote_count: int | None = None
    summary: str | None = None
    poster_url: str | None = None
    directors: list[str] = field(default_factory=list)
    actors: list[str] = field(default_factory=list)
    genres: list[str] = field(default_factory=list)
    countries: list[str] = field(default_factory=list)
    media_type_hint: str | None = None  # "movie" | "tv" | None
    episode_count: int | None = None

    def to_cache_dict(self) -> dict:
        return {
            "douban_id": self.douban_id,
            "title": self.title,
            "original_title": self.original_title,
            "year": self.year,
            "imdb_id": self.imdb_id,
            "score": self.score,
            "vote_count": self.vote_count,
            "summary": self.summary,
            "poster_url": self.poster_url,
            "directors": self.directors,
            "actors": self.actors,
            "genres": self.genres,
            "countries": self.countries,
            "media_type_hint": self.media_type_hint,
            "episode_count": self.episode_count,
        }

    @classmethod
    def from_cache_dict(cls, data: dict) -> "DoubanSubjectData":
        return cls(
            douban_id=str(data["douban_id"]),
            title=data.get("title"),
            original_title=data.get("original_title"),
            year=data.get("year"),
            imdb_id=data.get("imdb_id"),
            score=data.get("score"),
            vote_count=data.get("vote_count"),
            summary=data.get("summary"),
            poster_url=data.get("poster_url"),
            directors=list(data.get("directors") or []),
            actors=list(data.get("actors") or []),
            genres=list(data.get("genres") or []),
            countries=list(data.get("countries") or []),
            media_type_hint=data.get("media_type_hint"),
            episode_count=data.get("episode_count"),
        )


class DoubanProvider(ABC):
    """Pluggable Douban provider interface (never used during candidate search)."""

    provider_name: str = "douban"

    @property
    @abstractmethod
    def enabled(self) -> bool: ...

    @property
    @abstractmethod
    def circuit_open(self) -> bool: ...

    @abstractmethod
    async def get_subject(self, douban_id: str) -> DoubanSubjectData: ...

    @abstractmethod
    def status_snapshot(self) -> ProviderStatusSnapshot: ...

    async def close(self) -> None:
        return None
