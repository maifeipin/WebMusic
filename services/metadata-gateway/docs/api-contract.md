# MediaMetadataGateway Frozen API Contract (v0.1.0)

> **Audience**: WebMusic Backend (Phase 3.3B / 3.3D), PT managers, NAS organizers, and AI Agents (via FastMCP `/mcp`).  
> **Service Name**: `MediaMetadataGateway`  
> **Default Production Endpoint**: `http://10.67.89.105:8095` (LAN-only, never exposed to public Internet).  
> **Machine-Readable Schema**: [openapi.json](openapi.json)  
> **Canonical Examples**: [examples/](examples/)

---

## 1. Global Conventions

### 1.1 Wire Format & Naming
- All JSON request/response keys use **camelCase** (`imdbId`, `tmdbId`, `doubanId`, `mediaType`, `seasonNumber`, `episodeNumber`, `maxScore`, `voteCount`, `updatedAt`, `observedAt`).
- Timestamps:
  - ISO-8601 UTC with `Z` suffix (`2026-12-27T05:30:00Z`) for `fetchedAt`, `observedAt`, `verifiedAt`, `imdbLastSyncAt`.
  - Integer Unix epoch seconds (`updatedAt`) also populated on `MediaRating` for direct client compatibility.
- **No WebMusic Coupling**: The gateway never requires or stores `MediaFileId`, user IDs, NAS paths, or Pocket ID tokens. Callers pass opaque correlation keys (`key`) when needed.

### 1.2 `seasonNumber` & `episodeNumber` Semantics (Frozen)
| API `seasonNumber` | Meaning | SQLite Internal Sentinel |
| :--- | :--- | :---: |
| `null` or omitted | Whole work (电影或整部剧集) | `-1` |
| `0` | Specials (第 0 季特别篇) | `0` |
| `1`, `2`, ... | Regular season N | `1`, `2`, ... |

- `episodeNumber`: optional positive integer (`>= 1`) reserved across schemas and SQLite keys (`-1` when `null`) for future episode-level metadata/ratings.
- **TMDB Disambiguation Rule**: Whenever `tmdbId` is supplied, `mediaType` (`movie` or `tv`) is **mandatory**; omitting it returns `400 INVALID_PARAMETER`.

### 1.3 Standard `meta` Envelope
Every data endpoint returns a `meta` object:
```json
{
  "fetchedAt": "2026-12-27T05:30:00Z",
  "cacheHit": true,
  "stale": false,
  "degraded": false,
  "providersUsed": ["tmdb", "imdb_local", "wikidata_local"],
  "failedProviders": [],
  "warnings": []
}
```
- **Consumer Policy (WebMusic 3.3D)**:
  - `degraded == false`: cache/persist normally (30d+ refresh horizon).
  - `degraded == true`: persist and display normally, schedule low-priority retry (e.g., 24h).
  - `stale == true`: upstream failed while refreshing; gateway preserved prior valid cache instead of overwriting with incomplete data.

### 1.4 Standard Error Envelope
All 4xx/5xx JSON responses share one uniform structure:
```json
{
  "error": {
    "code": "INVALID_PARAMETER",
    "message": "mediaType ('movie' or 'tv') is required when tmdbId is specified.",
    "details": { "field": "mediaType" }
  },
  "meta": null
}
```
Standard error codes: `INVALID_PARAMETER` (400), `VALIDATION_ERROR` (400), `IMAGE_URL_FORBIDDEN` (400), `UNAUTHORIZED` (401), `FORBIDDEN` (403), `NOT_FOUND` (404), `EXTERNAL_ID_CONFLICT` (409), `RATE_LIMITED` (429), `UPSTREAM_UNAVAILABLE` (502), `IMAGE_INVALID_UPSTREAM` (502), `SERVICE_UNAVAILABLE` (503), `UPSTREAM_TIMEOUT` (504), `IMAGE_UPSTREAM_TIMEOUT` (504).

### 1.5 Multi-ID Consistency Invariant (P0)
Whenever a caller supplies two or more external IDs (`imdbId`, `tmdbId`, `doubanId`) on `/v1/videos/resolve`, `/v1/videos/metadata`, or `/v1/videos/ratings/batch`:
- Each ID is checked independently against local SQLite mappings and upstream authoritative sources.
- If a confirmed conflict exists (different works or mismatched `seasonNumber`), the gateway **immediately returns `409 EXTERNAL_ID_CONFLICT`** and writes **nothing** to `id_mappings` or `cache_entries`.
- If consistency cannot be positively confirmed (e.g., TMDB unconfigured and no local link connects the supplied pair), the gateway returns `warnings: ["unverified_multi_id_combination"]`, does **not** auto-fill missing IDs, does **not** persist any combined mapping, and does **not** cache the unverified combination.
- Example: [11_external_id_conflict.json](examples/11_external_id_conflict.json).

---

## 2. Authentication & Rate Limiting Policy

| Endpoint Group | Default Auth Policy | Rate Limiting |
| :--- | :--- | :--- |
| `GET /health`, `GET /ready` | Public (LAN) | None |
| `GET /v1/videos/*`, `POST /v1/videos/ratings/batch` | Keyless for `TRUSTED_LAN_CIDRS` when `PUBLIC_READ_ALLOW_TRUSTED_LAN=true`; otherwise requires `X-API-Key` or `Authorization: Bearer <key>` | `refresh=true` requests rate-limited (`REFRESH_RATE_LIMIT_PER_MINUTE`) |
| `GET /v1/images/proxy` | Same as above | Always rate-limited (`IMAGE_PROXY_RATE_LIMIT_PER_MINUTE`) |
| `GET/POST /v1/admin/*` | **Always requires `ADMIN_API_KEY`** (fallback `GATEWAY_API_KEY`; fail-closed `503` if unconfigured) | Sync guarded by single-concurrency lock |
| `/mcp` (FastMCP) | **Requires `MCP_API_KEY` by default** (`MCP_REQUIRE_API_KEY=true`, fallback `GATEWAY_API_KEY`) | Shares service-level concurrency & rate limits |

Secrets (`TMDB_*`, `DOUBAN_COOKIE`, `*_API_KEY`, `Authorization`, `Cookie`) are redacted from all logs.

---

## 3. HTTP Endpoints

### 3.1 `GET /health` & `GET /ready`
- `GET /health`: returns `status`, `service`, `version`, `tmdbConfigured`, `imdbTsvRows`, `imdbLastSyncAt`, `wikidataRows`, `doubanProvider`, `doubanCircuitOpen`, `uptimeSeconds`.
- `GET /ready`: checks SQLite WAL writability and image cache directory; returns `200` when ready, `503` otherwise.

### 3.2 `GET /v1/videos/search`
- Query: `query` (required), `year?`, `mediaType=any|movie|tv`, `limit=5` (1..20), `lang=zh-CN`, `refresh=false`.
- **Hard Rule**: Never queries Douban detail pages. Uses TMDB search + local IMDb SQLite + local Wikidata mapping lookup.
- Zero matches returns `200 OK` with `total: 0, items: []` and `warnings: ["no_results"]` (negative-cached for `CACHE_TTL_NEGATIVE_HOURS=6` hours).
- Example: [01_movie_search.json](examples/01_movie_search.json), [09_not_found.json](examples/09_not_found.json).

### 3.3 `GET /v1/videos/resolve`
- Query: at least one of `imdbId`, `tmdbId` (+ `mediaType`), `doubanId`; optional `seasonNumber` (`null`|`0`|`1..N`), `episodeNumber`, `refresh=false`.
- Resolves `IMDb <-> TMDB <-> Douban` via local SQLite mappings (Wikidata seed + verified runtime cache) and TMDB `/find` / `/external_ids` + optional Douban subject metadata.
- **Anti-Guessing Rule**: Unconfirmed target IDs remain `null`; never promotes fuzzy title search hits as authoritative ID links.
- Returns `mappings[]` with `targetProvider`, `externalId`, `source`, `confidence`, `verifiedAt`, `seasonNumber`.
- Example: [05_resolve_ids.json](examples/05_resolve_ids.json).

### 3.4 `GET /v1/videos/metadata`
- Query: at least one of `imdbId`, `tmdbId` (+ `mediaType`), `doubanId`; optional `seasonNumber`, `episodeNumber`, `lang=zh-CN`, `refresh=false`.
- Returns full work metadata (`workType`, `mediaType`, `title`, `originalTitle`, `releaseYear`, `runtimeMinutes`, `genres`, `countries`, `summary`, `directors`, `actors`, `externalIds`, `canonicalUrls`, `ratings[]`, `artworks[]`, `seasons[]`, `seasonDetail`, `meta`).
- When `seasonNumber != null` (e.g., `0` or `1`), populates `seasonDetail` and isolates season-specific Douban subject ID and ratings from whole-series metadata.
- Returns `404 NOT_FOUND` only when no provider can locate the requested ID.
- Examples: [02_movie_detail.json](examples/02_movie_detail.json), [03_tv_detail.json](examples/03_tv_detail.json), [04_season_detail.json](examples/04_season_detail.json), [08_partial_provider_failure.json](examples/08_partial_provider_failure.json).

### 3.5 `POST /v1/videos/ratings/batch`
- Body: `{ items: [{ key?, imdbId?, tmdbId?, doubanId?, mediaType?, seasonNumber?, episodeNumber? }], includeDouban=true, includeTmdb=true, refresh=false }` (`1..50` items).
- Local IMDb SQLite ratings resolve in `< 1 ms`; Douban ratings honor per-item 7-day cache and serial rate-limit / circuit breaker; TMDB ratings honor cache/concurrency bounds.
- Example: [06_ratings_batch.json](examples/06_ratings_batch.json).

### 3.6 `GET /v1/images/proxy`
- Query: `url=<https-encoded-url>`, `refresh=false`.
- Supports `If-None-Match` -> `304 Not Modified`.
- Security: HTTPS-only, strict host allowlist (`image.tmdb.org`, `*.doubanio.com`, `m.media-amazon.com`), hop-by-hop redirect validation blocking private/loopback/reserved IPs.
- Validation: auto-injects `Referer: https://movie.douban.com/` for Douban hosts, enforces `Content-Type: image/*`, `size > 1024 B`, `<= 20 MB`, and real image format/dimension decoding via Pillow.
- Disk Cache: persistent under `/data/image_cache` with LRU eviction (`IMAGE_CACHE_MAX_MB`), `ETag`, and stale fallback if upstream fails while a valid cached image exists.
- Example: [07_image_proxy.json](examples/07_image_proxy.json).

### 3.7 Admin & Operations Endpoints
- `GET /v1/admin/stats`: provider health, request counters, cache hit rate, avg/P95 latency, IMDb rows/sync time, Wikidata rows, image cache disk usage, Douban circuit breaker state, SQLite DB + WAL bytes.
- `POST /v1/admin/sync/imdb?background=true`: trigger atomic streaming IMDb TSV sync.
- `POST /v1/admin/sync/wikidata?background=false`: import/reload offline Wikidata TSV seed.

---

## 4. Cache TTL Matrix (Separated & Stale-Safe)

| Data Class | Default TTL | Environment Variable |
| :--- | :---: | :--- |
| Full video metadata | 30 days | `CACHE_TTL_METADATA_DAYS` |
| External ID mappings | 90 days | `CACHE_TTL_ID_MAPPING_DAYS` |
| Proxied images (disk) | 90 days | `CACHE_TTL_IMAGE_DAYS` |
| IMDb ratings TSV | Daily sync | `IMDB_SYNC_INTERVAL_HOURS` |
| Douban ratings | 7 days | `CACHE_TTL_DOUBAN_RATING_DAYS` |
| Search candidates | 24 hours | `CACHE_TTL_SEARCH_HOURS` |
| Negative (not found / empty) | 6 hours | `CACHE_TTL_NEGATIVE_HOURS` |
| Degraded partial results | 24 hours | `CACHE_TTL_DEGRADED_HOURS` |

**Non-Overwrite Invariant**: When a valid complete cached record exists and an upstream refresh fails or degrades, the gateway preserves the valid cached payload (merging any fresh partial ratings if available) and returns `stale: true` rather than overwriting good data with degraded data.

---

## 5. FastMCP Tool Signatures (`/mcp`)

All MCP tools share `VideoMetadataService` with HTTP endpoints (identical Pydantic schemas & singleflight cache) and **never return raw base64 image payloads**:

1. `search_video(query: str, year: int | None = None, media_type: str = "any", limit: int = 5, lang: str = "zh-CN") -> dict`
2. `resolve_video_ids(imdb_id: str | None = None, tmdb_id: int | None = None, douban_id: str | None = None, media_type: str | None = None, season_number: int | None = None, episode_number: int | None = None, refresh: bool = False) -> dict`
3. `get_video_metadata(imdb_id: str | None = None, tmdb_id: int | None = None, douban_id: str | None = None, media_type: str | None = None, season_number: int | None = None, episode_number: int | None = None, lang: str = "zh-CN", refresh: bool = False) -> dict`
4. `get_video_ratings(items: list[dict], include_douban: bool = True, include_tmdb: bool = True, refresh: bool = False) -> dict`
5. `get_gateway_health() -> dict`
