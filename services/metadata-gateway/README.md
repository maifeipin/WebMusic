# MediaMetadataGateway

Standalone homelab media metadata gateway (`services/metadata-gateway/`) providing unified **FastAPI HTTP API**, **FastMCP AI tools**, **SQLite WAL multi-tier caching**, **IMDb daily dataset sync**, **Wikidata ID resolution**, **pluggable Douban provider**, and **SSRF-safe disk-cached image proxy**.

Designed to run as an independent Docker container on `media` (`10.67.89.105:8095`) and remain 100% self-contained (zero dependency on WebMusic PostgreSQL, NAS paths, or Pocket ID) so it can be split into a standalone repository at any time and serve WebMusic, PT tools, NAS organizers, and AI Agents alike.

## Domain Architecture

- `domains/video/` — Implemented in Phase 3.3C (movies, TV series, seasons, ratings, ID resolution, posters/backdrops).
- `domains/music/`, `domains/artist/`, `domains/album/`, `domains/audiobook/` — Reserved extension points sharing `core/`, `storage/`, and `images/`.

## Quick Start (Local Development with Locked Dependencies)

```bash
cd services/metadata-gateway
python -m venv .venv
# Windows PowerShell: .\.venv\Scripts\Activate.ps1
# Linux/macOS: source .venv/bin/activate
pip install -r requirements-dev.lock
pip install --no-deps -e .
cp .env.example .env
uvicorn metadata_gateway.main:app --host 127.0.0.1 --port 8095 --workers 1
```

## Frozen API Contract

- Human-readable contract: [docs/api-contract.md](docs/api-contract.md)
- Machine-readable OpenAPI schema: [docs/openapi.json](docs/openapi.json)
- Canonical request/response examples: [docs/examples/](docs/examples/)
- Independent CI workflow: `../../.github/workflows/metadata-gateway.yml` (path-filtered to `services/metadata-gateway/**`)

## Independent Docker Deployment (`media`)

```bash
cd /opt/metadata-gateway
cp .env.example .env
# Edit .env: set GATEWAY_BIND_IP=10.67.89.105, GATEWAY_DATA_DIR=/opt/metadata-gateway/data,
#            ADMIN_API_KEY, MCP_API_KEY, and (when ready) TMDB_READ_ACCESS_TOKEN.
chmod 600 .env
bash scripts/check_deploy_env.sh .env
docker compose up -d --build
```
