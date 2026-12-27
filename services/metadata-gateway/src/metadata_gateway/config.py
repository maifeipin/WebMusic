from __future__ import annotations

from ipaddress import IPv4Network, IPv6Network, ip_network
from pathlib import Path
from typing import Literal

from pydantic import Field, SecretStr, field_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """Typed runtime settings loaded from environment variables or local .env file."""

    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
        case_sensitive=False,
    )

    # Server & Network
    gateway_bind_ip: str = "127.0.0.1"
    gateway_port: int = 8095
    gateway_log_level: str = "INFO"
    gateway_public_base_url: str = ""

    # Security & Auth
    public_read_allow_trusted_lan: bool = True
    trusted_lan_cidrs: str = "127.0.0.1/32,::1/128,10.67.89.0/24,172.18.0.0/16,172.28.89.0/24"
    gateway_api_key: SecretStr = Field(default=SecretStr(""))
    admin_api_key: SecretStr = Field(default=SecretStr(""))
    mcp_require_api_key: bool = True
    mcp_api_key: SecretStr = Field(default=SecretStr(""))

    # Rate Limiting
    image_proxy_rate_limit_per_minute: int = 120
    refresh_rate_limit_per_minute: int = 30

    # Persistent Storage
    data_dir: Path = Path("./data")
    sqlite_db_path: Path = Path("./data/metadata.db")
    image_cache_dir: Path = Path("./data/image_cache")
    wikidata_seed_path: Path = Path("./seeds/wikidata_video_seed.tsv")

    # TMDB Provider
    tmdb_read_access_token: SecretStr = Field(default=SecretStr(""))
    tmdb_api_key: SecretStr = Field(default=SecretStr(""))
    tmdb_base_url: str = "https://api.themoviedb.org/3"
    tmdb_image_base_url: str = "https://image.tmdb.org/t/p"
    tmdb_default_language: str = "zh-CN"
    tmdb_timeout_seconds: float = 12.0

    # IMDb Daily TSV Dataset
    imdb_ratings_tsv_url: str = "https://datasets.imdbws.com/title.ratings.tsv.gz"
    imdb_auto_sync_on_startup: bool = True
    imdb_sync_interval_hours: int = 24
    imdb_min_valid_rows: int = 1_000_000
    imdb_min_retention_ratio: float = 0.90

    # Wikidata Offline Seed
    wikidata_auto_import_on_startup: bool = True

    # Douban Pluggable Provider
    douban_provider: Literal["direct", "ptgen", "disabled"] = "direct"
    douban_min_interval_seconds: float = 2.5
    douban_timeout_seconds: float = 10.0
    douban_cookie: SecretStr = Field(default=SecretStr(""))
    douban_circuit_failure_threshold: int = 3
    douban_circuit_cooldown_seconds: int = 900
    douban_ptgen_base_url: str = ""

    # Optional outbound HTTP proxy
    http_proxy_url: str = ""

    # Cache TTLs
    cache_ttl_metadata_days: int = 30
    cache_ttl_id_mapping_days: int = 90
    cache_ttl_image_days: int = 90
    cache_ttl_douban_rating_days: int = 7
    cache_ttl_search_hours: int = 24
    cache_ttl_negative_hours: int = 6
    cache_ttl_degraded_hours: int = 24

    # Concurrency & Batch Controls
    max_concurrency_search: int = 8
    max_concurrency_metadata: int = 6
    max_concurrency_images: int = 8
    max_concurrency_sync: int = 1
    ratings_batch_max_items: int = 50

    # Image Proxy & Disk Cache
    image_cache_max_mb: int = 1024
    image_min_bytes: int = 1024
    image_max_bytes: int = 20 * 1024 * 1024
    image_allowed_hosts: str = "image.tmdb.org,*.doubanio.com,m.media-amazon.com"

    @field_validator("tmdb_base_url", "tmdb_image_base_url", "douban_ptgen_base_url", "gateway_public_base_url")
    @classmethod
    def _strip_trailing_slash(cls, v: str) -> str:
        return v.strip().rstrip("/")

    @property
    def tmdb_configured(self) -> bool:
        return bool(self.tmdb_read_access_token.get_secret_value().strip() or self.tmdb_api_key.get_secret_value().strip())

    @property
    def effective_admin_api_key(self) -> str:
        return self.admin_api_key.get_secret_value().strip() or self.gateway_api_key.get_secret_value().strip()

    @property
    def effective_mcp_api_key(self) -> str:
        return self.mcp_api_key.get_secret_value().strip() or self.gateway_api_key.get_secret_value().strip()

    @property
    def effective_gateway_api_key(self) -> str:
        return self.gateway_api_key.get_secret_value().strip()

    @property
    def parsed_trusted_cidrs(self) -> list[IPv4Network | IPv6Network]:
        networks: list[IPv4Network | IPv6Network] = []
        for raw in self.trusted_lan_cidrs.split(","):
            item = raw.strip()
            if item:
                networks.append(ip_network(item, strict=False))
        return networks

    @property
    def parsed_image_allowed_hosts(self) -> list[str]:
        return [h.strip().lower() for h in self.image_allowed_hosts.split(",") if h.strip()]

    @property
    def image_cache_max_bytes(self) -> int:
        return self.image_cache_max_mb * 1024 * 1024

    def secret_values(self) -> list[str]:
        """Return non-empty secret strings for log redaction."""
        candidates = [
            self.gateway_api_key.get_secret_value(),
            self.admin_api_key.get_secret_value(),
            self.mcp_api_key.get_secret_value(),
            self.tmdb_read_access_token.get_secret_value(),
            self.tmdb_api_key.get_secret_value(),
            self.douban_cookie.get_secret_value(),
        ]
        return [s for s in candidates if s and len(s) >= 4]
