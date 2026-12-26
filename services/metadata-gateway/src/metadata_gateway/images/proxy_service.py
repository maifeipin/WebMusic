from __future__ import annotations

import asyncio
import hashlib
import io
import os
import socket
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from ipaddress import IPv6Address, ip_address
from pathlib import Path
from urllib.parse import urljoin, urlparse

import httpx
from fastapi.responses import Response
from PIL import Image, UnidentifiedImageError

from metadata_gateway.config import Settings
from metadata_gateway.core.schemas import utc_now_ts
from metadata_gateway.core.security import raise_error

DnsResolver = Callable[[str, int], Awaitable[list[str]]]

_FORMAT_TO_MEDIA_TYPE = {
    "JPEG": ("image/jpeg", "jpg"),
    "PNG": ("image/png", "png"),
    "WEBP": ("image/webp", "webp"),
    "GIF": ("image/gif", "gif"),
}


async def default_dns_resolver(host: str, port: int) -> list[str]:
    loop = asyncio.get_running_loop()
    infos = await loop.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    ips: list[str] = []
    for info in infos:
        sockaddr = info[4]
        if sockaddr and sockaddr[0] not in ips:
            ips.append(str(sockaddr[0]))
    return ips


def _host_matches_allowlist(host: str, allowed_patterns: list[str]) -> bool:
    h = host.lower().rstrip(".")
    for pat in allowed_patterns:
        p = pat.lower().rstrip(".")
        if p.startswith("*."):
            suffix = p[2:]
            if h == suffix or h.endswith(f".{suffix}"):
                return True
        elif h == p:
            return True
    return False


def _is_public_routable_ip(raw_ip: str) -> bool:
    try:
        addr = ip_address(raw_ip)
    except ValueError:
        return False
    if isinstance(addr, IPv6Address) and addr.ipv4_mapped is not None:
        addr = addr.ipv4_mapped
    if (
        addr.is_private
        or addr.is_loopback
        or addr.is_link_local
        or addr.is_multicast
        or addr.is_reserved
        or addr.is_unspecified
    ):
        return False
    return bool(addr.is_global)


def _etag_matches(if_none_match: str | None, etag: str) -> bool:
    if not if_none_match:
        return False
    target = etag.strip().removeprefix("W/").strip()
    for part in if_none_match.split(","):
        token = part.strip()
        if token == "*":
            return True
        if token.removeprefix("W/").strip() == target:
            return True
    return False


@dataclass(slots=True)
class _CachedImage:
    url_hash: str
    url: str
    host: str
    content_type: str
    etag: str
    size_bytes: int
    width: int
    height: int
    file_path: Path
    expires_at: int

    def is_fresh(self) -> bool:
        return utc_now_ts() < self.expires_at


class ImageProxyService:
    """SSRF-safe allowlisted image proxy with Pillow format/dimension verification and LRU disk cache."""

    def __init__(
        self,
        runtime: object,
        *,
        client: httpx.AsyncClient | None = None,
        dns_resolver: DnsResolver | None = None,
    ) -> None:
        self._rt = runtime
        self._settings: Settings = runtime.settings  # type: ignore[attr-defined]
        self._owns_client = client is None
        proxy = self._settings.http_proxy_url or None
        self._client = client or httpx.AsyncClient(
            timeout=httpx.Timeout(connect=10.0, read=25.0, write=10.0, pool=10.0),
            proxy=proxy,
            follow_redirects=False,
        )
        self._dns_resolver: DnsResolver = dns_resolver or default_dns_resolver

    async def close(self) -> None:
        if self._owns_client:
            await self._client.aclose()

    async def _validate_url_and_host(self, url: str) -> tuple[str, str]:
        parsed = urlparse(url)
        if parsed.scheme.lower() != "https":
            raise_error(
                400,
                "IMAGE_URL_FORBIDDEN",
                "Only HTTPS URLs on allowlisted hosts are permitted.",
                details={"scheme": parsed.scheme, "host": parsed.hostname},
            )
        if parsed.username or parsed.password:
            raise_error(400, "IMAGE_URL_FORBIDDEN", "Credentials in image URLs are forbidden.")
        host = (parsed.hostname or "").strip().lower()
        if not host:
            raise_error(400, "IMAGE_URL_FORBIDDEN", "Image URL must contain a valid hostname.")
        if not _host_matches_allowlist(host, self._settings.parsed_image_allowed_hosts):
            raise_error(
                400,
                "IMAGE_URL_FORBIDDEN",
                f"Host '{host}' is not on the image proxy allowlist.",
                details={"host": host},
            )

        # Anti-SSRF DNS resolution check: block any private/loopback/link-local/reserved IP!
        port = parsed.port or 443
        try:
            ips = await self._dns_resolver(host, port)
        except Exception as exc:
            raise_error(
                502,
                "IMAGE_UPSTREAM_DNS_ERROR",
                f"Unable to resolve upstream host '{host}'.",
                details={"host": host, "reason": type(exc).__name__},
            )
        if not ips or any(not _is_public_routable_ip(ip) for ip in ips):
            raise_error(
                400,
                "IMAGE_URL_FORBIDDEN",
                "Upstream image host resolved to a non-public IP address (SSRF protection).",
                details={"host": host},
            )
        return url, host

    async def _get_cached_record(self, url_hash: str) -> _CachedImage | None:
        db = self._rt.db  # type: ignore[attr-defined]
        async with db.conn.execute(
            """
            SELECT url_hash, url, host, content_type, etag, size_bytes, width, height, file_path, expires_at
            FROM image_cache_entries
            WHERE url_hash = ?
            """,
            (url_hash,),
        ) as cur:
            row = await cur.fetchone()
            if row is None:
                return None
            fpath = Path(str(row["file_path"]))
            if not fpath.exists() or not fpath.is_file():
                return None
            return _CachedImage(
                url_hash=str(row["url_hash"]),
                url=str(row["url"]),
                host=str(row["host"]),
                content_type=str(row["content_type"]),
                etag=str(row["etag"]),
                size_bytes=int(row["size_bytes"]),
                width=int(row["width"]),
                height=int(row["height"]),
                file_path=fpath,
                expires_at=int(row["expires_at"]),
            )

    async def _touch_cache_access(self, url_hash: str) -> None:
        db = self._rt.db  # type: ignore[attr-defined]
        async with db.write_lock:
            await db.conn.execute(
                "UPDATE image_cache_entries SET last_accessed_at = ? WHERE url_hash = ?",
                (utc_now_ts(), url_hash),
            )
            await db.conn.commit()

    async def _store_and_evict(
        self,
        *,
        url_hash: str,
        url: str,
        host: str,
        content_type: str,
        ext: str,
        etag: str,
        data: bytes,
        width: int,
        height: int,
    ) -> _CachedImage:
        cache_dir = self._settings.image_cache_dir / url_hash[:2]
        cache_dir.mkdir(parents=True, exist_ok=True)
        target_path = cache_dir / f"{url_hash}.{ext}"
        tmp_path = cache_dir / f"{url_hash}.{ext}.tmp.{os.getpid()}"
        tmp_path.write_bytes(data)
        os.replace(tmp_path, target_path)

        now_ts = utc_now_ts()
        expires_at = now_ts + self._settings.cache_ttl_image_days * 86400
        size_bytes = len(data)
        db = self._rt.db  # type: ignore[attr-defined]

        async with db.write_lock:
            await db.conn.execute(
                """
                INSERT INTO image_cache_entries (
                    url_hash, url, host, content_type, etag, size_bytes, width, height,
                    file_path, cached_at, last_accessed_at, expires_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(url_hash) DO UPDATE SET
                    host = excluded.host,
                    content_type = excluded.content_type,
                    etag = excluded.etag,
                    size_bytes = excluded.size_bytes,
                    width = excluded.width,
                    height = excluded.height,
                    file_path = excluded.file_path,
                    cached_at = excluded.cached_at,
                    last_accessed_at = excluded.last_accessed_at,
                    expires_at = excluded.expires_at
                """,
                (
                    url_hash,
                    url,
                    host,
                    content_type,
                    etag,
                    size_bytes,
                    width,
                    height,
                    str(target_path),
                    now_ts,
                    now_ts,
                    expires_at,
                ),
            )
            await db.conn.commit()

            # Enforce max disk cache quota via LRU eviction
            max_bytes = self._settings.image_cache_max_bytes
            async with db.conn.execute("SELECT COALESCE(SUM(size_bytes), 0) FROM image_cache_entries") as cur:
                row = await cur.fetchone()
                total_bytes = int(row[0]) if row else 0

            if total_bytes > max_bytes:
                to_delete: list[tuple[str, str, int]] = []
                async with db.conn.execute(
                    "SELECT url_hash, file_path, size_bytes FROM image_cache_entries "
                    "WHERE url_hash != ? ORDER BY last_accessed_at ASC",
                    (url_hash,),
                ) as cur:
                    async for r in cur:
                        to_delete.append((str(r["url_hash"]), str(r["file_path"]), int(r["size_bytes"])))
                        total_bytes -= int(r["size_bytes"])
                        if total_bytes <= max_bytes:
                            break

                for del_hash, del_path, _ in to_delete:
                    await db.conn.execute("DELETE FROM image_cache_entries WHERE url_hash = ?", (del_hash,))
                    try:
                        p = Path(del_path)
                        if p.exists():
                            p.unlink()
                    except OSError:
                        pass
                await db.conn.commit()

        return _CachedImage(
            url_hash=url_hash,
            url=url,
            host=host,
            content_type=content_type,
            etag=etag,
            size_bytes=size_bytes,
            width=width,
            height=height,
            file_path=target_path,
            expires_at=expires_at,
        )

    def _decode_and_verify_image(self, data: bytes) -> tuple[str, str, int, int]:
        if len(data) <= self._settings.image_min_bytes:
            raise_error(
                502,
                "IMAGE_INVALID_UPSTREAM",
                f"Upstream image too small ({len(data)} bytes <= {self._settings.image_min_bytes} bytes).",
            )
        if len(data) > self._settings.image_max_bytes:
            raise_error(
                502,
                "IMAGE_INVALID_UPSTREAM",
                f"Upstream image exceeds maximum allowed size ({self._settings.image_max_bytes} bytes).",
            )
        try:
            with Image.open(io.BytesIO(data)) as img:
                img.verify()
            with Image.open(io.BytesIO(data)) as img2:
                fmt = (img2.format or "").upper()
                width, height = img2.size
        except (UnidentifiedImageError, OSError, ValueError) as exc:
            raise_error(
                502,
                "IMAGE_INVALID_UPSTREAM",
                f"Upstream payload failed real image verification: {type(exc).__name__}",
            )

        if width <= 0 or height <= 0 or fmt not in _FORMAT_TO_MEDIA_TYPE:
            raise_error(
                502,
                "IMAGE_INVALID_UPSTREAM",
                f"Unsupported or invalid decoded image format '{fmt}' ({width}x{height}).",
            )
        media_type, ext = _FORMAT_TO_MEDIA_TYPE[fmt]
        return media_type, ext, int(width), int(height)

    async def _download_with_redirect_guards(self, initial_url: str) -> tuple[bytes, str, str]:
        current_url = initial_url
        current_host = ""

        for _hop in range(4):
            current_url, current_host = await self._validate_url_and_host(current_url)
            headers = {
                "User-Agent": (
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                ),
                "Accept": "image/avif,image/webp,image/apng,image/*,*/*;q=0.8",
            }
            if current_host == "doubanio.com" or current_host.endswith(".doubanio.com"):
                headers["Referer"] = "https://movie.douban.com/"

            try:
                async with self._client.stream("GET", current_url, headers=headers) as resp:
                    if resp.status_code in (301, 302, 303, 307, 308):
                        loc = resp.headers.get("location")
                        if not loc:
                            raise_error(502, "IMAGE_INVALID_UPSTREAM", "Upstream redirect missing Location header.")
                        current_url = urljoin(current_url, loc)
                        continue

                    if resp.status_code >= 400:
                        raise_error(
                            502,
                            "IMAGE_INVALID_UPSTREAM",
                            f"Upstream image server returned HTTP {resp.status_code}.",
                            details={"status": resp.status_code, "host": current_host},
                        )

                    ct = (resp.headers.get("content-type") or "").split(";")[0].strip().lower()
                    if not ct.startswith("image/"):
                        raise_error(
                            502,
                            "IMAGE_INVALID_UPSTREAM",
                            f"Upstream returned non-image Content-Type '{ct or 'missing'}'.",
                            details={"contentType": ct, "host": current_host},
                        )

                    content_len_hdr = resp.headers.get("content-length")
                    if content_len_hdr and content_len_hdr.isdigit():
                        declared = int(content_len_hdr)
                        if declared <= self._settings.image_min_bytes:
                            raise_error(502, "IMAGE_INVALID_UPSTREAM", "Upstream image Content-Length below minimum threshold.")
                        if declared > self._settings.image_max_bytes:
                            raise_error(502, "IMAGE_INVALID_UPSTREAM", "Upstream image Content-Length exceeds maximum limit.")

                    buf = bytearray()
                    async for chunk in resp.aiter_bytes(chunk_size=65536):
                        buf.extend(chunk)
                        if len(buf) > self._settings.image_max_bytes:
                            raise_error(502, "IMAGE_INVALID_UPSTREAM", "Upstream image exceeded maximum byte limit while streaming.")
                    return bytes(buf), current_host, ct
            except httpx.TimeoutException:
                raise_error(504, "IMAGE_UPSTREAM_TIMEOUT", f"Upstream image fetch timed out on host '{current_host}'.")
            except httpx.HTTPError as exc:
                raise_error(
                    502,
                    "IMAGE_INVALID_UPSTREAM",
                    f"Upstream image HTTP error: {type(exc).__name__}",
                    details={"host": current_host},
                )

        raise_error(502, "IMAGE_INVALID_UPSTREAM", "Too many redirects while fetching upstream image.")
        raise AssertionError("unreachable")

    def _build_response(self, entry: _CachedImage, *, cache_status: str, if_none_match: str | None) -> Response:
        ttl_sec = self._settings.cache_ttl_image_days * 86400
        base_headers = {
            "ETag": entry.etag,
            "Cache-Control": f"public, max-age={ttl_sec}",
            "X-Cache-Status": cache_status,
            "X-Image-Width": str(entry.width),
            "X-Image-Height": str(entry.height),
            "X-Image-Source-Host": entry.host,
        }
        if _etag_matches(if_none_match, entry.etag):
            return Response(status_code=304, headers=base_headers)
        return Response(
            content=entry.file_path.read_bytes(),
            status_code=200,
            media_type=entry.content_type,
            headers=base_headers,
        )

    async def fetch_response(
        self,
        *,
        url: str,
        if_none_match: str | None = None,
        refresh: bool = False,
    ) -> Response:
        # Always validate URL/allowlist/SSRF before even looking up cache!
        clean_url, _host = await self._validate_url_and_host(url.strip())
        url_hash = hashlib.sha256(clean_url.encode("utf-8")).hexdigest()
        cached = await self._get_cached_record(url_hash)

        if not refresh and cached is not None and cached.is_fresh():
            self._rt.metrics.record_cache_hit()  # type: ignore[attr-defined]
            await self._touch_cache_access(url_hash)
            return self._build_response(cached, cache_status="HIT", if_none_match=if_none_match)

        self._rt.metrics.record_cache_miss()  # type: ignore[attr-defined]

        async def _do_fetch() -> tuple[_CachedImage, str]:
            async with self._rt.image_sem:  # type: ignore[attr-defined]
                try:
                    raw_bytes, final_host, _ct = await self._download_with_redirect_guards(clean_url)
                    media_type, ext, width, height = await asyncio.to_thread(self._decode_and_verify_image, raw_bytes)
                    digest = hashlib.sha256(raw_bytes).hexdigest()[:32]
                    etag = f'"sha256:{digest}"'
                    stored = await self._store_and_evict(
                        url_hash=url_hash,
                        url=clean_url,
                        host=final_host,
                        content_type=media_type,
                        ext=ext,
                        etag=etag,
                        data=raw_bytes,
                        width=width,
                        height=height,
                    )
                    return stored, "MISS"
                except Exception:
                    # Stale-safe fallback: if upstream failed/returned fake image, preserve & serve valid disk cache!
                    if cached is not None and cached.file_path.exists():
                        await self._touch_cache_access(url_hash)
                        return cached, "STALE"
                    raise

        (entry, status_label), _ = await self._rt.singleflight.do(  # type: ignore[attr-defined]
            f"sf:image:{url_hash}:r={int(refresh)}", _do_fetch
        )
        return self._build_response(entry, cache_status=status_label, if_none_match=if_none_match)
