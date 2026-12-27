FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    DATA_DIR=/data \
    SQLITE_DB_PATH=/data/metadata.db \
    IMAGE_CACHE_DIR=/data/image_cache \
    WIKIDATA_SEED_PATH=/app/seeds/wikidata_video_seed.tsv

WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

# Install locked runtime dependencies first for reproducible builds & layer caching
COPY requirements.lock pyproject.toml README.md ./
RUN pip install --upgrade pip \
    && pip install --no-cache-dir -r requirements.lock

COPY src ./src
COPY seeds ./seeds

RUN pip install --no-cache-dir --no-deps . \
    && pip check \
    && groupadd -g 1000 gateway \
    && useradd -u 1000 -g gateway -m -s /bin/sh gateway \
    && mkdir -p /data/image_cache \
    && chown -R gateway:gateway /app /data

USER gateway

VOLUME ["/data"]
EXPOSE 8095

HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8095/ready || exit 1

# Single-worker enforcement avoids duplicate daily IMDb TSV sync jobs and guarantees clean SQLite WAL writes
CMD ["uvicorn", "metadata_gateway.main:app", "--host", "0.0.0.0", "--port", "8095", "--workers", "1"]
