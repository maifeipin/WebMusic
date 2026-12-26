from __future__ import annotations

import html
import json
import re
from typing import Any

import httpx

from metadata_gateway.config import Settings
from metadata_gateway.core.rate_limit import CircuitBreaker, SerialIntervalLimiter
from metadata_gateway.core.schemas import ProviderStatusSnapshot
from metadata_gateway.providers.base import ProviderError, ProviderNotFoundError, ProviderTimeoutError
from metadata_gateway.providers.douban.base import (
    DoubanBlockedError,
    DoubanCircuitOpenError,
    DoubanProvider,
    DoubanSubjectData,
)

_LD_JSON_RE = re.compile(
    r'<script[^>]+type=["\']application/ld\+json["\'][^>]*>(.*?)</script>',
    re.IGNORECASE | re.DOTALL,
)
_IMDB_RE = re.compile(r"IMDb:</span>\s*(tt\d{5,10})", re.IGNORECASE)
_IMDB_FALLBACK_RE = re.compile(r"\b(tt\d{6,10})\b")
_YEAR_RE = re.compile(r'<span\s+class="year">\(?(\d{4})\)?</span>')
_TITLE_H1_RE = re.compile(r'<span\s+property="v:itemreviewed">(.*?)</span>', re.DOTALL)
_EPISODES_RE = re.compile(r"集数:</span>\s*(\d+)")
_COUNTRY_RE = re.compile(r"制片国家/地区:</span>\s*([^<\n]+)")

_CHALLENGE_MARKERS = (
    "sec.douban.com",
    "accounts.douban.com/passport/login",
    "检测到有异常请求",
    "请完成安全验证",
    "请输入验证码",
)


def parse_douban_subject_html(douban_id: str, page_html: str) -> DoubanSubjectData:
    """Extract structured public metadata & rating from a Douban subject HTML page."""
    ld_data: dict[str, Any] = {}
    ld_match = _LD_JSON_RE.search(page_html)
    if ld_match:
        raw_json = ld_match.group(1).strip()
        try:
            parsed = json.loads(raw_json)
            if isinstance(parsed, dict):
                ld_data = parsed
        except json.JSONDecodeError:
            # Douban ld+json occasionally contains unescaped newlines inside description
            cleaned = re.sub(r"[\r\n]+", " ", raw_json)
            try:
                parsed = json.loads(cleaned)
                if isinstance(parsed, dict):
                    ld_data = parsed
            except json.JSONDecodeError:
                ld_data = {}

    raw_title = str(ld_data.get("name") or "").strip()
    if not raw_title:
        h1 = _TITLE_H1_RE.search(page_html)
        if h1:
            raw_title = html.unescape(re.sub(r"<[^>]+>", "", h1.group(1))).strip()

    # Douban title often combines Chinese + original title separated by space
    title = raw_title or None
    original_title: str | None = None
    if raw_title and " " in raw_title:
        first, rest = raw_title.split(" ", 1)
        if any("\u4e00" <= ch <= "\u9fff" for ch in first) and any(ch.isascii() and ch.isalpha() for ch in rest):
            title = first.strip()
            original_title = rest.strip()

    score: float | None = None
    vote_count: int | None = None
    agg = ld_data.get("aggregateRating")
    if isinstance(agg, dict):
        rv = agg.get("ratingValue")
        rc = agg.get("ratingCount")
        try:
            if rv not in (None, ""):
                val = float(rv)
                if 0.0 < val <= 10.0:
                    score = round(val, 1)
        except (TypeError, ValueError):
            pass
        try:
            if rc not in (None, ""):
                vote_count = int(rc)
        except (TypeError, ValueError):
            pass

    year: int | None = None
    pub = str(ld_data.get("datePublished") or "")
    if len(pub) >= 4 and pub[:4].isdigit():
        year = int(pub[:4])
    else:
        ym = _YEAR_RE.search(page_html)
        if ym:
            year = int(ym.group(1))

    imdb_id: str | None = None
    im = _IMDB_RE.search(page_html) or _IMDB_FALLBACK_RE.search(page_html)
    if im:
        imdb_id = im.group(1).lower()

    def _extract_names(entries: Any) -> list[str]:
        out: list[str] = []
        if isinstance(entries, dict):
            entries = [entries]
        if isinstance(entries, list):
            for entry in entries:
                if isinstance(entry, dict) and entry.get("name"):
                    name = str(entry["name"]).strip()
                    if name and name not in out:
                        out.append(name)
                elif isinstance(entry, str) and entry.strip():
                    out.append(entry.strip())
        return out

    directors = _extract_names(ld_data.get("director"))
    actors = _extract_names(ld_data.get("actor"))[:12]
    genres_raw = ld_data.get("genre")
    genres = [str(g).strip() for g in (genres_raw if isinstance(genres_raw, list) else ([genres_raw] if genres_raw else [])) if g]

    countries: list[str] = []
    cm = _COUNTRY_RE.search(page_html)
    if cm:
        countries = [c.strip() for c in html.unescape(cm.group(1)).split("/") if c.strip()]

    ep_count: int | None = None
    em = _EPISODES_RE.search(page_html)
    if em:
        ep_count = int(em.group(1))

    ld_type = str(ld_data.get("@type") or "").lower()
    media_type_hint: str | None = None
    if ld_type == "tvseries" or ep_count is not None:
        media_type_hint = "tv"
    elif ld_type == "movie":
        media_type_hint = "movie"

    poster_url = str(ld_data.get("image") or "").strip() or None
    if poster_url and poster_url.startswith("http://"):
        poster_url = "https://" + poster_url[len("http://") :]

    summary = str(ld_data.get("description") or "").strip() or None
    if summary:
        summary = html.unescape(summary)

    return DoubanSubjectData(
        douban_id=douban_id,
        title=title,
        original_title=original_title,
        year=year,
        imdb_id=imdb_id,
        score=score,
        vote_count=vote_count,
        summary=summary,
        poster_url=poster_url,
        directors=directors,
        actors=actors,
        genres=genres,
        countries=countries,
        media_type_hint=media_type_hint,
        episode_count=ep_count,
    )


class DirectDoubanProvider(DoubanProvider):
    """Direct public Douban subject provider with strict serial rate-limiting and circuit breaker.

    Never bypasses CAPTCHAs, anti-bot challenges, or login walls; immediately trips/records
    circuit breaker failure and lets callers degrade cleanly.
    """

    provider_name = "douban_direct"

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
        return True

    @property
    def circuit_open(self) -> bool:
        return self._breaker.is_open

    async def close(self) -> None:
        if self._owns_client:
            await self._client.aclose()

    def status_snapshot(self) -> ProviderStatusSnapshot:
        return ProviderStatusSnapshot(
            name=self.provider_name,
            enabled=True,
            configured=True,
            healthy=not self._breaker.is_open,
            circuit_open=self._breaker.is_open,
            consecutive_failures=self._breaker.consecutive_failures,
            last_error=self._breaker.last_error,
            details={
                "mode": "direct",
                "cookieConfigured": bool(self._settings.douban_cookie.get_secret_value().strip()),
                "minIntervalSeconds": self._settings.douban_min_interval_seconds,
                "cooldownRemainingSeconds": self._breaker.remaining_cooldown_seconds,
            },
        )

    async def get_subject(self, douban_id: str) -> DoubanSubjectData:
        if self._breaker.is_open:
            raise DoubanCircuitOpenError(self._breaker.remaining_cooldown_seconds)

        await self._limiter.acquire()

        headers = {
            "User-Agent": (
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            ),
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
            "Referer": "https://movie.douban.com/",
        }
        cookie = self._settings.douban_cookie.get_secret_value().strip()
        if cookie:
            headers["Cookie"] = cookie

        url = f"https://movie.douban.com/subject/{douban_id}/"
        try:
            resp = await self._client.get(url, headers=headers)
        except httpx.TimeoutException as exc:
            self._breaker.record_failure("timeout")
            raise ProviderTimeoutError("douban", f"Douban request timed out for {douban_id}") from exc
        except httpx.HTTPError as exc:
            self._breaker.record_failure(type(exc).__name__)
            raise ProviderError("douban", f"Douban HTTP error for {douban_id}: {type(exc).__name__}") from exc

        # Detect redirects to login/security verification without bypassing
        if resp.status_code in (301, 302, 303, 307, 308):
            location = resp.headers.get("location", "")
            if any(marker in location.lower() for marker in ("sec.douban.com", "accounts.douban.com", "login")):
                self._breaker.record_failure("redirect_challenge")
                raise DoubanBlockedError("redirected to security verification or login")
            self._breaker.record_failure(f"http_{resp.status_code}")
            raise ProviderError("douban", f"Unexpected redirect {resp.status_code} from Douban")

        if resp.status_code == 404:
            self._breaker.record_success()
            raise ProviderNotFoundError("douban", f"Douban subject {douban_id} not found.")

        if resp.status_code in (403, 418, 429):
            self._breaker.record_failure(f"http_{resp.status_code}")
            raise DoubanBlockedError(f"HTTP {resp.status_code}")

        if resp.status_code >= 400:
            self._breaker.record_failure(f"http_{resp.status_code}")
            raise ProviderError("douban", f"Douban returned HTTP {resp.status_code}")

        body = resp.text
        if any(marker in body for marker in _CHALLENGE_MARKERS):
            self._breaker.record_failure("challenge_page")
            raise DoubanBlockedError("security/captcha/login page returned")

        parsed = parse_douban_subject_html(douban_id, body)
        if not parsed.title and parsed.score is None and not parsed.imdb_id:
            self._breaker.record_failure("empty_subject_parse")
            raise ProviderError("douban", f"Unable to parse Douban subject {douban_id}")

        self._breaker.record_success()
        return parsed
