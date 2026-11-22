#!/usr/bin/env python3
"""
Localize smb:// CoverArt references in WebMusic PostgreSQL (MediaFiles & Playlists)
into /root/WebMusic/data/covers/local-<sha256_16><ext> served at /api/media/cover/<filename>.

- Reads source images from DSM918 (192.168.2.18) via SSH read-only `cat` (supports /volume1/<Share>/...).
- Deduplicates identical images by SHA-256.
- Updates MediaFiles.CoverArt and Playlists.CoverArt atomically inside a single DB transaction.
- Default is --dry-run; pass --apply to copy images to `media` and update PostgreSQL.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shlex
import subprocess
from pathlib import Path
from typing import Dict, List, Optional, Tuple


def run_cmd(cmd: List[str], input_bytes: Optional[bytes] = None) -> subprocess.CompletedProcess:
    return subprocess.run(cmd, input=input_bytes, stdout=subprocess.PIPE, stderr=subprocess.PIPE)


def query_smb_covers(media_host: str) -> List[str]:
    sql = (
        'SELECT DISTINCT "CoverArt" FROM ('
        ' SELECT "CoverArt" FROM "MediaFiles" WHERE "CoverArt" LIKE \'smb://%\''
        ' UNION'
        ' SELECT "CoverArt" FROM "Playlists" WHERE "CoverArt" LIKE \'smb://%\''
        ') t ORDER BY 1;\n'
    )
    cmd = [
        "ssh", media_host,
        'docker exec -i webmusic-postgres sh -c "psql -tA -v ON_ERROR_STOP=1 -U \\$POSTGRES_USER -d \\$POSTGRES_DB"'
    ]
    res = run_cmd(cmd, input_bytes=sql.encode("utf-8"))
    if res.returncode != 0:
        raise RuntimeError(f"DB query failed: {res.stderr.decode(errors='ignore')}")
    return [line.strip() for line in res.stdout.decode("utf-8").splitlines() if line.strip()]


def smb_url_to_dsm_path(url: str) -> Optional[str]:
    # smb://192.168.2.18/Share/path -> /volume1/Share/path
    if not url.startswith("smb://"):
        return None
    rest = url[len("smb://"):]
    parts = rest.split("/", 1)
    if len(parts) != 2:
        return None
    host, share_and_rel = parts
    if host == "192.168.2.18":
        return "/volume1/" + share_and_rel
    return None


def fetch_from_dsm18(dsm_ssh: List[str], remote_path: str) -> Optional[bytes]:
    res = run_cmd(dsm_ssh + ["cat " + shlex.quote(remote_path)])
    if res.returncode == 0 and len(res.stdout) > 0:
        return res.stdout
    return None


def main() -> int:
    parser = argparse.ArgumentParser(description="Localize smb:// CoverArt into WebMusic local covers directory.")
    parser.add_argument("--media-host", default="media")
    parser.add_argument("--dsm-host", default="webmusic_scan@192.168.2.18")
    parser.add_argument("--ssh-key", default=os.path.expanduser("~/.ssh/id_ed25519"))
    parser.add_argument("--apply", action="store_true", help="Copy files to media and update PostgreSQL")
    args = parser.parse_args()

    dsm_ssh = ["ssh", "-i", args.ssh_key, "-o", "BatchMode=yes", "-o", "IdentitiesOnly=yes", args.dsm_host]
    urls = query_smb_covers(args.media_host)
    print(f"Found {len(urls)} distinct smb:// CoverArt URLs.")

    # Cache fetched bytes by basename fallback (e.g. Leona Lewis.jpg on 192.168.2.106 matches 192.168.2.18 copy)
    by_basename: Dict[str, Tuple[str, bytes]] = {}
    resolved: Dict[str, Tuple[str, bytes]] = {}
    unresolved: List[str] = []

    for url in urls:
        dsm_path = smb_url_to_dsm_path(url)
        data = fetch_from_dsm18(dsm_ssh, dsm_path) if dsm_path else None
        if data:
            ext = os.path.splitext(url)[1].lower() or ".jpg"
            if ext == ".jpeg":
                ext = ".jpg"
            sha16 = hashlib.sha256(data).hexdigest()[:16]
            fname = f"local-{sha16}{ext}"
            resolved[url] = (fname, data)
            by_basename[os.path.basename(url)] = (fname, data)
            print(f"  [OK] {url} -> /api/media/cover/{fname} ({len(data):,} B)")
        else:
            unresolved.append(url)

    # Fallback: check if unresolved 192.168.2.106 URL shares exact basename with an already-fetched image (e.g. Leona Lewis.jpg)
    still_missing: List[str] = []
    for url in unresolved:
        bn = os.path.basename(url)
        if bn in by_basename:
            fname, data = by_basename[bn]
            resolved[url] = (fname, data)
            print(f"  [MATCH-BY-BASENAME] {url} -> /api/media/cover/{fname}")
        else:
            still_missing.append(url)
            print(f"  [MISSING] {url}")

    if not args.apply:
        print(f"\nDRY-RUN complete: {len(resolved)} localized, {len(still_missing)} unreachable.")
        return 0

    # Upload unique files to media:/root/WebMusic/data/covers/
    uploaded: set = set()
    for url, (fname, data) in resolved.items():
        if fname in uploaded:
            continue
        up = run_cmd(["ssh", args.media_host, f"mkdir -p /root/WebMusic/data/covers && cat > /root/WebMusic/data/covers/{shlex.quote(fname)}"], input_bytes=data)
        if up.returncode != 0:
            raise RuntimeError(f"Failed to upload {fname}: {up.stderr.decode(errors='ignore')}")
        uploaded.add(fname)

    # Update PostgreSQL atomically
    sql_lines = ["BEGIN;"]
    for url, (fname, _) in resolved.items():
        new_val = f"/api/media/cover/{fname}"
        esc_old = url.replace("'", "''")
        esc_new = new_val.replace("'", "''")
        sql_lines.append(f"UPDATE \"MediaFiles\" SET \"CoverArt\" = '{esc_new}' WHERE \"CoverArt\" = '{esc_old}';")
        sql_lines.append(f"UPDATE \"Playlists\" SET \"CoverArt\" = '{esc_new}' WHERE \"CoverArt\" = '{esc_old}';")
    sql_lines.append("COMMIT;")
    sql_payload = "\n".join(sql_lines) + "\n"

    upd = run_cmd(
        ["ssh", args.media_host, 'docker exec -i webmusic-postgres sh -c "psql -v ON_ERROR_STOP=1 -U \\$POSTGRES_USER -d \\$POSTGRES_DB"'],
        input_bytes=sql_payload.encode("utf-8"),
    )
    if upd.returncode != 0:
        raise RuntimeError(f"DB update failed: {upd.stderr.decode(errors='ignore')}")

    print(f"\nAPPLY complete: uploaded {len(uploaded)} unique cover files, updated {len(resolved)} smb:// URLs, {len(still_missing)} unreachable.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
