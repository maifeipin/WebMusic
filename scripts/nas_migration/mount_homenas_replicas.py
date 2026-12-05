#!/usr/bin/env python3
"""
Mount HomeNas (192.168.2.190 /volume1/影音库/media) as Priority=1 StorageEndpoint in WebMusic v2
and attach all aligned HomeNas MediaFiles replicas to existing MediaItemIds without losing any assets.

Also backfills true ContentHash onto the matching DSM918 MediaFiles rows.
Idempotent: safe to re-run (uses ON CONFLICT ("FilePath") DO NOTHING).
"""

from __future__ import annotations

import gzip
import io
import json
import os
import subprocess
from pathlib import Path
from typing import Dict, List, Tuple

BASE_DIFF_DIR = Path("/Users/lilee/.gemini/antigravity/brain/68176f4b-cd3f-4973-acd9-fe4e07080df7/scratch/nas_diff")

# Post-Pass-1 folder renames applied on HomeNas /volume1/影音库/media/
RENAME_PREFIXES: List[Tuple[str, str]] = [
    ("music/collections/my_music/UPLOAD/QQVIP/", "music/collections/我的音乐/"),
    ("music/artists/mandarin/", "music/artists/华语-国语/"),
    ("music/artists/cantonese/", "music/artists/华语-粤语/"),
    ("music/artists/western/", "music/artists/欧美/"),
    ("music/artists/individual/", "music/artists/独立歌手/"),
    ("music/hires/master_17zfy/", "music/hires/原声母带/"),
    ("music/hires/master_foo/", "music/hires/母带合集/"),
    ("music/hires/dsd/", "music/hires/DSD/"),
    ("music/hires/surround/", "music/hires/环绕多声道/"),
    ("music/collections/curated_17zfy/", "music/collections/个人精选/"),
    ("music/collections/flac_series/", "music/collections/FLAC合集/"),
    ("music/collections/flac_3000/", "music/collections/华语经典3000/"),
    ("music/collections/car_dj/", "music/collections/车载DJ/"),
    ("music/collections/qqmusic/", "music/collections/QQ音乐/"),
    ("music/collections/qqmusic_download/", "music/collections/QQ音乐-转换/"),
    ("music/collections/my_music/", "music/collections/我的音乐/"),
]


def apply_renames(target_rel: str) -> str:
    for old_p, new_p in RENAME_PREFIXES:
        if target_rel.startswith(old_p):
            return new_p + target_rel[len(old_p):]
    return target_rel


def run_psql(sql: str, media_host: str = "media") -> str:
    res = subprocess.run(
        ["ssh", media_host, 'docker exec -i webmusic-postgres sh -c "psql -tA -v ON_ERROR_STOP=1 -U \\$POSTGRES_USER -d \\$POSTGRES_DB"'],
        input=sql.encode("utf-8"),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    if res.returncode != 0:
        raise RuntimeError(f"psql failed:\n{res.stderr.decode(errors='ignore')}")
    return res.stdout.decode("utf-8")


def main() -> int:
    # 1. Load DSM918 path -> (content_hash, size_bytes)
    dsm18_by_path: Dict[str, Tuple[str, int]] = {}
    for fn in ("dsm918_all.jsonl.gz", "dsm918_qqmusic.jsonl.gz"):
        with gzip.open(BASE_DIFF_DIR / fn, "rt", encoding="utf-8") as f:
            for line in f:
                r = json.loads(line)
                dsm18_by_path[f"{r['root']}/{r['relative_path']}"] = (r["content_hash"], int(r["size_bytes"]))

    # 2. Load HomeNas key -> renamed target_rel (under /volume1/影音库/media/)
    homenas_by_key: Dict[Tuple[str, int], str] = {}
    with open(BASE_DIFF_DIR / "reorg_actions.jsonl", "r", encoding="utf-8") as f:
        for line in f:
            a = json.loads(line)
            if a["action"] in ("mv_local", "rsync_from_18"):
                k = (a["content_hash"], int(a["size_bytes"]))
                homenas_by_key[k] = apply_renames(a["target_rel"])

    # 3. Export current active DB MediaFiles with MediaItemId from production
    export_sql = """
SELECT m."Id", m."MediaItemId", s."Path", m."FilePath", m."SizeBytes"
FROM "MediaFiles" m
JOIN "ScanSources" s ON s."Id" = m."ScanSourceId"
WHERE m."IsDeleted" = false AND m."MediaItemId" IS NOT NULL AND s."UserId" = 1;
"""
    raw_rows = run_psql(export_sql)

    # Build TSV rows: old_mf_id \t media_item_id \t homenas_filepath \t parent_path \t content_hash
    tsv_buf = io.StringIO()
    matched = 0
    seen_target_paths = set()
    for line in raw_rows.splitlines():
        if not line.strip():
            continue
        parts = line.split("|")
        if len(parts) != 5:
            continue
        old_id, item_id, src_path, fp, sz = parts
        fp_norm = fp.replace("\\", "/").lstrip("/")
        sp_norm = src_path.replace("\\", "/").lstrip("/")
        if sp_norm.startswith("DataSync/"):
            p18 = "/volume1/DataSync/" + fp_norm
        elif sp_norm == "Download":
            p18 = "/volume1/Download/" + fp_norm
        else:
            continue

        k = dsm18_by_path.get(p18)
        if not k or k not in homenas_by_key:
            continue

        rel_under_media = homenas_by_key[k]
        # SMB share is '影音库', so FilePath inside share is 'media/' + rel_under_media
        smb_file_path = "media/" + rel_under_media
        if smb_file_path in seen_target_paths:
            continue
        seen_target_paths.add(smb_file_path)
        parent_path = os.path.dirname(smb_file_path)

        def esc(s: str) -> str:
            return s.replace("\\", "\\\\").replace("\t", " ").replace("\n", " ").replace("\r", "")

        tsv_buf.write(f"{old_id}\t{item_id}\t{esc(smb_file_path)}\t{esc(parent_path)}\t{k[0]}\n")
        matched += 1

    print(f"Prepared {matched:,} HomeNas replica mappings for bulk mount.")

    # 4. Create StorageCredential + ScanSource + StorageEndpoint (Priority=1) + bulk insert replicas in one transaction
    setup_and_copy_sql = """
BEGIN;

-- Ensure StorageCredential for 192.168.2.190 (copy AuthData from Id=1)
INSERT INTO "StorageCredentials" ("Name", "ProviderType", "Host", "AuthData", "UserId")
SELECT 'HomeNas-190', 'SMB', '192.168.2.190', c."AuthData", 1
FROM "StorageCredentials" c
WHERE c."Id" = 1
  AND NOT EXISTS (SELECT 1 FROM "StorageCredentials" WHERE "Host" = '192.168.2.190' AND "UserId" = 1);

-- Ensure ScanSource for 192.168.2.190 -> 影音库/media
INSERT INTO "ScanSources" ("Name", "Path", "Type", "StorageCredentialId", "UserId")
SELECT 'HomeNas-Media', '影音库/media', 'SMB', c."Id", 1
FROM "StorageCredentials" c
WHERE c."Host" = '192.168.2.190' AND c."UserId" = 1
  AND NOT EXISTS (SELECT 1 FROM "ScanSources" WHERE "Name" = 'HomeNas-Media' AND "UserId" = 1);

-- Ensure StorageEndpoint with Priority=1 (highest priority over legacy 192.168.2.18 Priority=100)
INSERT INTO "StorageEndpoints" ("UserId", "Name", "Protocol", "Host", "ShareName", "BasePath", "AuthData", "Priority", "IsReadOnly", "IsOnline", "LegacyScanSourceId", "CreatedAt", "UpdatedAt")
SELECT 1, 'HomeNas-Media', 'SMB', '192.168.2.190', '影音库', '影音库/media', c."AuthData", 1, false, true, s."Id", NOW(), NOW()
FROM "StorageCredentials" c
JOIN "ScanSources" s ON s."StorageCredentialId" = c."Id" AND s."Name" = 'HomeNas-Media'
WHERE c."Host" = '192.168.2.190' AND c."UserId" = 1
  AND NOT EXISTS (SELECT 1 FROM "StorageEndpoints" WHERE "Host" = '192.168.2.190' AND "BasePath" = '影音库/media');

CREATE TEMP TABLE tmp_homenas_map (
    old_mf_id integer NOT NULL,
    media_item_id integer NOT NULL,
    smb_file_path text NOT NULL,
    parent_path text NOT NULL,
    content_hash text NOT NULL
) ON COMMIT DROP;

COPY tmp_homenas_map (old_mf_id, media_item_id, smb_file_path, parent_path, content_hash) FROM STDIN;
""" + tsv_buf.getvalue() + """\\.

-- Backfill true ContentHash onto existing DSM918 MediaFiles rows
UPDATE "MediaFiles" m
SET "ContentHash" = t.content_hash
FROM tmp_homenas_map t
WHERE m."Id" = t.old_mf_id
  AND (m."ContentHash" IS NULL OR m."ContentHash" = '');

-- Bulk insert HomeNas replicas linked to the exact same MediaItemId
WITH target_ep AS (
    SELECT ep."Id" AS endpoint_id, ep."LegacyScanSourceId" AS scan_source_id
    FROM "StorageEndpoints" ep
    WHERE ep."Host" = '192.168.2.190' AND ep."BasePath" = '影音库/media'
    LIMIT 1
)
INSERT INTO "MediaFiles" (
    "FilePath", "Title", "Artist", "Album", "Genre", "Year", "Duration",
    "SizeBytes", "FileHash", "ParentPath", "AddedAt", "ScanSourceId",
    "CoverArt", "IsDeleted", "DeletedAt",
    "MediaItemId", "StorageEndpointId", "RelativePath", "ContentHash",
    "MediaType", "Container", "FileStatus", "LastSeenAt"
)
SELECT
    t.smb_file_path,
    old."Title", old."Artist", old."Album", old."Genre", old."Year", old."Duration",
    old."SizeBytes", old."FileHash", t.parent_path, NOW(), ep.scan_source_id,
    old."CoverArt", false, NULL,
    t.media_item_id, ep.endpoint_id, t.smb_file_path, t.content_hash,
    old."MediaType", old."Container", 'Online', NOW()
FROM tmp_homenas_map t
JOIN "MediaFiles" old ON old."Id" = t.old_mf_id
CROSS JOIN target_ep ep
ON CONFLICT ("FilePath") DO NOTHING;

COMMIT;

SELECT 'HomeNas_StorageEndpoint_Id' AS metric, "Id"::text AS val FROM "StorageEndpoints" WHERE "Host" = '192.168.2.190' AND "BasePath" = '影音库/media'
UNION ALL
SELECT 'HomeNas_Replicas_Online', count(*)::text FROM "MediaFiles" m JOIN "StorageEndpoints" ep ON ep."Id" = m."StorageEndpointId" WHERE ep."Host" = '192.168.2.190'
UNION ALL
SELECT 'DSM918_ContentHash_Backfilled', count(*)::text FROM "MediaFiles" m JOIN "StorageEndpoints" ep ON ep."Id" = m."StorageEndpointId" WHERE ep."Host" = '192.168.2.18' AND m."ContentHash" IS NOT NULL AND m."ContentHash" <> '';
"""
    out = run_psql(setup_and_copy_sql)
    print("=== MOUNT RESULT ===")
    print(out)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
