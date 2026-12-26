from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any

import httpx

from metadata_gateway.config import Settings
from metadata_gateway.core.schemas import (
    ArtworkItem,
    ExternalIds,
    MediaImageType,
    MediaRating,
    ProviderStatusSnapshot,
    utc_now_iso,
    utc_now_ts,
)
from metadata_gateway.domains.video.schemas import (
    MediaType,
    SearchMediaType,
    SeasonDetail,
    SeasonSummary,
    VideoSearchCandidate,
    WorkType,
)
from metadata_gateway.providers.base import (
    ProviderError,
    ProviderNotFoundError,
    ProviderRateLimitError,
    ProviderTimeoutError,
    ProviderUnconfiguredError,
    build_proxy_url,
)

# TMDB standard genre IDs
_GENRE_DOCUMENTARY = 99
_GENRE_ANIMATION = 16


def _extract_year(date_str: str | None) -> int | None:
    if not date_str or len(date_str) < 4:
        return None
    head = date_str[:4]
    return int(head) if head.isdigit() else None


def _infer_work_type(media_type: MediaType, genre_ids: list[int], genre_names: list[str]) -> WorkType:
    lower_names = {g.lower() for g in genre_names}
    if _GENRE_DOCUMENTARY in genre_ids or "纪录" in lower_names or "documentary" in lower_names:
        return WorkType.DOCUMENTARY
    if _GENRE_ANIMATION in genre_ids or "动画" in lower_names or "animation" in lower_names:
        return WorkType.ANIME
    return WorkType.MOVIE if media_type == MediaType.MOVIE else WorkType.TV


@dataclass(slots=True)
class TmdbFindResult:
    tmdb_id: int
    media_type: MediaType
    title: str
    original_title: str | None
    release_year: int | None


@dataclass(slots=True)
class TmdbDetailResult:
    tmdb_id: int
    media_type: MediaType
    work_type: WorkType
    title: str
    original_title: str | None
    release_year: int | None
    release_date: str | None
    runtime_minutes: int | None
    season_count: int | None
    episode_count: int | None
    genres: list[str]
    countries: list[str]
    languages: list[str]
    summary: str | None
    directors: list[str]
    actors: list[str]
    external_ids: ExternalIds
    rating: MediaRating | None
    artworks: list[ArtworkItem]
    seasons: list[SeasonSummary] = field(default_factory=list)


class TmdbProvider:
    """TMDB API v3 async client (primary metadata, credits, seasons, artwork, and ID lookup)."""

    def __init__(self, settings: Settings, *, client: httpx.AsyncClient | None = None) -> None:
        self._settings = settings
        self._owns_client = client is None
        proxy = settings.http_proxy_url or None
        self._client = client or httpx.AsyncClient(
            timeout=httpx.Timeout(settings.tmdb_timeout_seconds),
            proxy=proxy,
            follow_redirects=False,
        )
        self.last_error: str | None = None
        self.consecutive_failures: int = 0

    @property
    def configured(self) -> bool:
        return self._settings.tmdb_configured

    async def close(self) -> None:
        if self._owns_client:
            await self._client.aclose()

    def status_snapshot(self) -> ProviderStatusSnapshot:
        return ProviderStatusSnapshot(
            name="tmdb",
            enabled=True,
            configured=self.configured,
            healthy=self.configured and self.consecutive_failures < 3,
            circuit_open=False,
            consecutive_failures=self.consecutive_failures,
            last_error=self.last_error,
        )

    def _image_url(self, path: str | None, size: str = "original") -> str | None:
        if not path:
            return None
        clean = path if path.startswith("/") else f"/{path}"
        return f"{self._settings.tmdb_image_base_url}/{size}{clean}"

    async def _request_json(self, path: str, params: dict[str, Any] | None = None) -> dict[str, Any]:
        if not self.configured:
            raise ProviderUnconfiguredError("tmdb", "TMDB credentials are not configured.")

        req_params = dict(params or {})
        headers = {"Accept": "application/json"}
        token = self._settings.tmdb_read_access_token.get_secret_value().strip()
        api_key = self._settings.tmdb_api_key.get_secret_value().strip()
        if token:
            headers["Authorization"] = f"Bearer {token}"
        elif api_key:
            req_params["api_key"] = api_key

        url = f"{self._settings.tmdb_base_url}{path}"
        try:
            resp = await self._client.get(url, params=req_params, headers=headers)
        except httpx.TimeoutException as exc:
            self.consecutive_failures += 1
            self.last_error = "timeout"
            raise ProviderTimeoutError("tmdb", f"TMDB request timed out on {path}") from exc
        except httpx.HTTPError as exc:
            self.consecutive_failures += 1
            self.last_error = type(exc).__name__
            raise ProviderError("tmdb", f"TMDB HTTP error on {path}: {type(exc).__name__}") from exc

        if resp.status_code == 404:
            self.consecutive_failures = 0
            self.last_error = None
            raise ProviderNotFoundError("tmdb", f"TMDB resource not found: {path}")
        if resp.status_code == 429:
            self.consecutive_failures += 1
            self.last_error = "http_429"
            raise ProviderRateLimitError("tmdb", "TMDB rate limit exceeded.")
        if resp.status_code >= 400:
            self.consecutive_failures += 1
            self.last_error = f"http_{resp.status_code}"
            raise ProviderError("tmdb", f"TMDB returned HTTP {resp.status_code} on {path}")

        self.consecutive_failures = 0
        self.last_error = None
        return resp.json()

    async def search(
        self,
        query: str,
        *,
        year: int | None = None,
        media_type: SearchMediaType = SearchMediaType.ANY,
        limit: int = 5,
        lang: str | None = None,
    ) -> list[VideoSearchCandidate]:
        language = lang or self._settings.tmdb_default_language
        params: dict[str, Any] = {"query": query, "language": language, "include_adult": "false", "page": 1}

        if media_type == SearchMediaType.MOVIE:
            path = "/search/movie"
            if year is not None:
                params["year"] = year
        elif media_type == SearchMediaType.TV:
            path = "/search/tv"
            if year is not None:
                params["first_air_date_year"] = year
        else:
            path = "/search/multi"

        data = await self._request_json(path, params=params)
        raw_results = data.get("results", [])
        now_iso = utc_now_iso()
        now_ts = utc_now_ts()

        candidates: list[VideoSearchCandidate] = []
        for item in raw_results:
            item_mt_raw = item.get("media_type") if media_type == SearchMediaType.ANY else media_type.value
            if item_mt_raw not in ("movie", "tv"):
                continue
            item_mt = MediaType(item_mt_raw)
            date_val = item.get("release_date") if item_mt == MediaType.MOVIE else item.get("first_air_date")
            rel_year = _extract_year(date_val)
            # For /search/multi, apply optional year filter leniently (+/- 1 year) if caller specified year
            if media_type == SearchMediaType.ANY and year is not None and rel_year is not None:
                if abs(rel_year - year) > 1:
                    continue

            genre_ids = [int(g) for g in item.get("genre_ids", []) if isinstance(g, int)]
            title = (item.get("title") or item.get("name") or item.get("original_title") or item.get("original_name") or "").strip()
            orig_title = (item.get("original_title") or item.get("original_name") or "").strip() or None
            poster_url = self._image_url(item.get("poster_path"), size="w500")
            backdrop_url = self._image_url(item.get("backdrop_path"), size="w780")

            ratings: list[MediaRating] = []
            vote_avg = item.get("vote_average")
            vote_cnt = item.get("vote_count")
            if isinstance(vote_avg, (int, float)) and vote_avg > 0:
                ratings.append(
                    MediaRating(
                        provider="tmdb",
                        score=round(float(vote_avg), 1),
                        max_score=10.0,
                        vote_count=int(vote_cnt) if isinstance(vote_cnt, int) else None,
                        updated_at=now_ts,
                        observed_at=now_iso,
                        status="ok",
                    )
                )

            candidates.append(
                VideoSearchCandidate(
                    media_type=item_mt,
                    work_type=_infer_work_type(item_mt, genre_ids, []),
                    tmdb_id=int(item["id"]),
                    title=title,
                    original_title=orig_title,
                    release_year=rel_year,
                    overview=(item.get("overview") or "").strip() or None,
                    poster_url=poster_url,
                    poster_proxy_url=build_proxy_url(self._settings, poster_url),
                    backdrop_url=backdrop_url,
                    backdrop_proxy_url=build_proxy_url(self._settings, backdrop_url),
                    ratings=ratings,
                    popularity=round(float(item["popularity"]), 2) if isinstance(item.get("popularity"), (int, float)) else None,
                )
            )
            if len(candidates) >= limit:
                break
        return candidates

    async def find_by_imdb_id(self, imdb_id: str, *, lang: str | None = None) -> TmdbFindResult | None:
        language = lang or self._settings.tmdb_default_language
        data = await self._request_json(
            f"/find/{imdb_id}",
            params={"external_source": "imdb_id", "language": language},
        )
        movie_results = data.get("movie_results") or []
        if movie_results:
            m = movie_results[0]
            return TmdbFindResult(
                tmdb_id=int(m["id"]),
                media_type=MediaType.MOVIE,
                title=str(m.get("title") or m.get("original_title") or ""),
                original_title=m.get("original_title"),
                release_year=_extract_year(m.get("release_date")),
            )
        tv_results = data.get("tv_results") or []
        if tv_results:
            t = tv_results[0]
            return TmdbFindResult(
                tmdb_id=int(t["id"]),
                media_type=MediaType.TV,
                title=str(t.get("name") or t.get("original_name") or ""),
                original_title=t.get("original_name"),
                release_year=_extract_year(t.get("first_air_date")),
            )
        return None

    async def get_external_ids(self, tmdb_id: int, media_type: MediaType) -> ExternalIds:
        data = await self._request_json(f"/{media_type.value}/{tmdb_id}/external_ids")
        raw_imdb = (data.get("imdb_id") or "").strip().lower() or None
        raw_tvdb = data.get("tvdb_id")
        return ExternalIds(
            imdb_id=raw_imdb,
            tmdb_id=tmdb_id,
            tvdb_id=str(raw_tvdb) if raw_tvdb is not None else None,
        )

    async def get_details(
        self,
        tmdb_id: int,
        media_type: MediaType,
        *,
        lang: str | None = None,
    ) -> TmdbDetailResult:
        language = lang or self._settings.tmdb_default_language
        data = await self._request_json(
            f"/{media_type.value}/{tmdb_id}",
            params={
                "language": language,
                "append_to_response": "external_ids,credits,images",
                "include_image_language": "zh,en,null",
            },
        )
        now_iso = utc_now_iso()
        now_ts = utc_now_ts()

        genres_raw = data.get("genres") or []
        genre_ids = [int(g["id"]) for g in genres_raw if isinstance(g, dict) and isinstance(g.get("id"), int)]
        genre_names = [str(g["name"]) for g in genres_raw if isinstance(g, dict) and g.get("name")]

        is_movie = media_type == MediaType.MOVIE
        title = str(data.get("title") if is_movie else data.get("name") or "").strip()
        original_title = str(data.get("original_title") if is_movie else data.get("original_name") or "").strip() or None
        if not title and original_title:
            title = original_title

        release_date = (data.get("release_date") if is_movie else data.get("first_air_date")) or None
        release_year = _extract_year(release_date)

        runtime_minutes: int | None = None
        if is_movie:
            rt = data.get("runtime")
            runtime_minutes = int(rt) if isinstance(rt, int) and rt > 0 else None
        else:
            ep_rts = data.get("episode_run_time") or []
            if isinstance(ep_rts, list) and ep_rts and isinstance(ep_rts[0], int) and ep_rts[0] > 0:
                runtime_minutes = int(ep_rts[0])

        countries: list[str] = []
        if data.get("origin_country"):
            countries = [str(c) for c in data["origin_country"] if c]
        elif data.get("production_countries"):
            countries = [str(c["iso_3166_1"]) for c in data["production_countries"] if isinstance(c, dict) and c.get("iso_3166_1")]

        languages: list[str] = []
        if data.get("original_language"):
            languages.append(str(data["original_language"]))
        for sp in data.get("spoken_languages") or []:
            if isinstance(sp, dict) and sp.get("iso_639_1") and sp["iso_639_1"] not in languages:
                languages.append(str(sp["iso_639_1"]))

        credits = data.get("credits") or {}
        directors: list[str] = []
        for crew in credits.get("crew") or []:
            if isinstance(crew, dict) and crew.get("job") == "Director" and crew.get("name"):
                if crew["name"] not in directors:
                    directors.append(str(crew["name"]))
        if not directors and not is_movie:
            for creator in data.get("created_by") or []:
                if isinstance(creator, dict) and creator.get("name") and creator["name"] not in directors:
                    directors.append(str(creator["name"]))

        actors: list[str] = []
        for cast in (credits.get("cast") or [])[:12]:
            if isinstance(cast, dict) and cast.get("name"):
                actors.append(str(cast["name"]))

        ext_raw = data.get("external_ids") or {}
        imdb_id = (ext_raw.get("imdb_id") or data.get("imdb_id") or "").strip().lower() or None
        tvdb_id = str(ext_raw["tvdb_id"]) if ext_raw.get("tvdb_id") is not None else None
        external_ids = ExternalIds(imdb_id=imdb_id, tmdb_id=tmdb_id, tvdb_id=tvdb_id)

        rating: MediaRating | None = None
        vote_avg = data.get("vote_average")
        vote_cnt = data.get("vote_count")
        if isinstance(vote_avg, (int, float)) and vote_avg > 0:
            rating = MediaRating(
                provider="tmdb",
                score=round(float(vote_avg), 1),
                max_score=10.0,
                vote_count=int(vote_cnt) if isinstance(vote_cnt, int) else None,
                season_number=None,
                episode_number=None,
                updated_at=now_ts,
                observed_at=now_iso,
                status="ok",
            )

        artworks: list[ArtworkItem] = []
        seen_urls: set[str] = set()

        def _add_artwork(
            img_type: MediaImageType,
            file_path: str | None,
            width: int | None = None,
            height: int | None = None,
            language_code: str | None = None,
        ) -> None:
            url = self._image_url(file_path, size="original")
            if not url or url in seen_urls:
                return
            seen_urls.add(url)
            artworks.append(
                ArtworkItem(
                    image_type=img_type,
                    source="tmdb",
                    url=url,
                    proxy_url=build_proxy_url(self._settings, url) or "",
                    width=width,
                    height=height,
                    language=language_code,
                )
            )

        _add_artwork(MediaImageType.POSTER, data.get("poster_path"))
        _add_artwork(MediaImageType.BACKDROP, data.get("backdrop_path"))
        images_block = data.get("images") or {}
        for img in (images_block.get("posters") or [])[:3]:
            if isinstance(img, dict):
                _add_artwork(
                    MediaImageType.POSTER,
                    img.get("file_path"),
                    img.get("width"),
                    img.get("height"),
                    img.get("iso_639_1"),
                )
        for img in (images_block.get("backdrops") or [])[:3]:
            if isinstance(img, dict):
                _add_artwork(
                    MediaImageType.BACKDROP,
                    img.get("file_path"),
                    img.get("width"),
                    img.get("height"),
                    img.get("iso_639_1"),
                )
        for img in (images_block.get("logos") or [])[:2]:
            if isinstance(img, dict):
                _add_artwork(
                    MediaImageType.LOGO,
                    img.get("file_path"),
                    img.get("width"),
                    img.get("height"),
                    img.get("iso_639_1"),
                )

        seasons: list[SeasonSummary] = []
        if not is_movie:
            for s in data.get("seasons") or []:
                if not isinstance(s, dict) or not isinstance(s.get("season_number"), int):
                    continue
                s_poster = self._image_url(s.get("poster_path"), size="w500")
                seasons.append(
                    SeasonSummary(
                        season_number=int(s["season_number"]),
                        title=(s.get("name") or "").strip() or None,
                        release_year=_extract_year(s.get("air_date")),
                        air_date=s.get("air_date") or None,
                        episode_count=int(s["episode_count"]) if isinstance(s.get("episode_count"), int) else None,
                        summary=(s.get("overview") or "").strip() or None,
                        poster_url=s_poster,
                        poster_proxy_url=build_proxy_url(self._settings, s_poster),
                    )
                )

        return TmdbDetailResult(
            tmdb_id=tmdb_id,
            media_type=media_type,
            work_type=_infer_work_type(media_type, genre_ids, genre_names),
            title=title,
            original_title=original_title,
            release_year=release_year,
            release_date=release_date,
            runtime_minutes=runtime_minutes,
            season_count=int(data["number_of_seasons"]) if isinstance(data.get("number_of_seasons"), int) else None,
            episode_count=int(data["number_of_episodes"]) if isinstance(data.get("number_of_episodes"), int) else None,
            genres=genre_names,
            countries=countries,
            languages=languages,
            summary=(data.get("overview") or "").strip() or None,
            directors=directors,
            actors=actors,
            external_ids=external_ids,
            rating=rating,
            artworks=artworks,
            seasons=seasons,
        )

    async def get_season_details(
        self,
        tmdb_id: int,
        season_number: int,
        *,
        lang: str | None = None,
    ) -> SeasonDetail:
        language = lang or self._settings.tmdb_default_language
        data = await self._request_json(
            f"/tv/{tmdb_id}/season/{season_number}",
            params={"language": language},
        )
        now_iso = utc_now_iso()
        now_ts = utc_now_ts()
        poster_url = self._image_url(data.get("poster_path"), size="original")
        ratings: list[MediaRating] = []
        vote_avg = data.get("vote_average")
        if isinstance(vote_avg, (int, float)) and vote_avg > 0:
            ratings.append(
                MediaRating(
                    provider="tmdb",
                    score=round(float(vote_avg), 1),
                    max_score=10.0,
                    vote_count=None,
                    season_number=season_number,
                    episode_number=None,
                    updated_at=now_ts,
                    observed_at=now_iso,
                    status="ok",
                )
            )
        episodes = data.get("episodes") or []
        return SeasonDetail(
            season_number=season_number,
            title=(data.get("name") or "").strip() or None,
            release_year=_extract_year(data.get("air_date")),
            air_date=data.get("air_date") or None,
            episode_count=len(episodes) if isinstance(episodes, list) else None,
            summary=(data.get("overview") or "").strip() or None,
            poster_url=poster_url,
            poster_proxy_url=build_proxy_url(self._settings, poster_url),
            ratings=ratings,
        )
