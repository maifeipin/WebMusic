from __future__ import annotations

import httpx

from metadata_gateway.config import Settings
from metadata_gateway.core.rate_limit import CircuitBreaker, SerialIntervalLimiter
from metadata_gateway.core.schemas import ProviderStatusSnapshot
from metadata_gateway.providers.base import (
    ProviderError,
    ProviderNotFoundError,
    ProviderTimeoutError,
    ProviderUnconfiguredError,
)
from metadata_gateway.providers.douban.base import (
    DoubanBlockedError,
    DoubanCircuitOpenError,
    DoubanProvider,
    DoubanSubjectData,
)


class PtGenDoubanProvider(DoubanProvider):
    """Douban adapter targeting a self-hosted PT-Gen / PT-Gen-Refactor JSON endpoint."""

    provider_name = "douban_ptgen"

    def __init__(self, settings: Settings, *, client: httpx.AsyncClient | None = None) -> None:
        self._settings = settings
        self._owns_client = client is None
        proxy = settings.http_proxy_url or None
        self._client = client or httpx.AsyncClient(
            timeout=httpx.Timeout(settings.douban_timeout_seconds),
            proxy=proxy,
            follow_redirects=False,
        )
        self._limiter = SerialIntervalLimiter(settings.douban_min_interval_seconds)
        self._breaker = CircuitBreaker(
            failure_threshold=settings.douban_circuit_failure_threshold,
            cooldown_seconds=settings.douban_circuit_cooldown_seconds,
        )

    @property
    def enabled(self) -> bool:
        return bool(self._settings.douban_ptgen_base_url)

    @property
    def circuit_open(self) -> bool:
        return self._breaker.is_open

    async def close(self) -> None:
        if self._owns_client:
            await self._client.aclose()

    def status_snapshot(self) -> ProviderStatusSnapshot:
        return ProviderStatusSnapshot(
            name=self.provider_name,
            enabled=self.enabled,
            configured=self.enabled,
            healthy=self.enabled and not self._breaker.is_open,
            circuit_open=self._breaker.is_open,
            consecutive_failures=self._breaker.consecutive_failures,
            last_error=self._breaker.last_error,
            details={
                "mode": "ptgen",
                "baseUrlConfigured": self.enabled,
                "cooldownRemainingSeconds": self._breaker.remaining_cooldown_seconds,
            },
        )

    async def get_subject(self, douban_id: str) -> DoubanSubjectData:
        if not self.enabled:
            raise ProviderUnconfiguredError("douban", "DOUBAN_PTGEN_BASE_URL is not configured.")
        if self._breaker.is_open:
            raise DoubanCircuitOpenError(self._breaker.remaining_cooldown_seconds)

        await self._limiter.acquire()
        target_url = f"https://movie.douban.com/subject/{douban_id}/"
        try:
            resp = await self._client.get(self._settings.douban_ptgen_base_url, params={"url": target_url})
        except httpx.TimeoutException as exc:
            self._breaker.record_failure("timeout")
            raise ProviderTimeoutError("douban", f"PT-Gen request timed out for {douban_id}") from exc
        except httpx.HTTPError as exc:
            self._breaker.record_failure(type(exc).__name__)
            raise ProviderError("douban", f"PT-Gen HTTP error for {douban_id}: {type(exc).__name__}") from exc

        if resp.status_code == 404:
            self._breaker.record_success()
            raise ProviderNotFoundError("douban", f"Douban subject {douban_id} not found via PT-Gen.")
        if resp.status_code in (403, 429):
            self._breaker.record_failure(f"http_{resp.status_code}")
            raise DoubanBlockedError(f"PT-Gen HTTP {resp.status_code}")
        if resp.status_code >= 400:
            self._breaker.record_failure(f"http_{resp.status_code}")
            raise ProviderError("douban", f"PT-Gen returned HTTP {resp.status_code}")

        data = resp.json()
        if data.get("success") is False:
            msg = str(data.get("error") or "PT-Gen reported failure")
            if "not found" in msg.lower():
                self._breaker.record_success()
                raise ProviderNotFoundError("douban", msg)
            self._breaker.record_failure(msg[:120])
            raise ProviderError("douban", msg)

        score: float | None = None
        raw_score = data.get("douban_rating_average") or data.get("rating")
        try:
            if raw_score not in (None, ""):
                val = float(raw_score)
                if 0.0 < val <= 10.0:
                    score = round(val, 1)
        except (TypeError, ValueError):
            pass

        vote_count: int | None = None
        raw_votes = data.get("douban_votes") or data.get("votes")
        try:
            if raw_votes not in (None, ""):
                vote_count = int(raw_votes)
        except (TypeError, ValueError):
            pass

        year: int | None = None
        raw_year = str(data.get("year") or "")
        if len(raw_year) >= 4 and raw_year[:4].isdigit():
            year = int(raw_year[:4])

        imdb_raw = str(data.get("imdb_id") or "").strip().lower()
        imdb_id = imdb_raw if imdb_raw.startswith("tt") else None

        self._breaker.record_success()
        return DoubanSubjectData(
            douban_id=douban_id,
            title=(data.get("chinese_title") or data.get("title") or "").strip() or None,
            original_title=(data.get("foreign_title") or "").strip() or None,
            year=year,
            imdb_id=imdb_id,
            score=score,
            vote_count=vote_count,
            summary=(data.get("introduction") or "").strip() or None,
            poster_url=(data.get("poster") or "").strip() or None,
            directors=[str(d.get("name", d)) for d in (data.get("director") or []) if d],
            actors=[str(a.get("name", a)) for a in (data.get("cast") or [])[:12] if a],
            genres=[str(g) for g in (data.get("genre") or []) if g],
            countries=[str(c) for c in (data.get("region") or []) if c],
            episode_count=int(data["episodes"]) if str(data.get("episodes", "")).isdigit() else None,
        )
