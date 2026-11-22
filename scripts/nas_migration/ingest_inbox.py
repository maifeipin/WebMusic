#!/usr/bin/env python3
"""
Automated inbox router for future newly-arriving media under /volume1/影音库/media/inbox/.

Routes files from:
  - inbox/qqmusic_converted/ -> music/collections/qqmusic/
  - inbox/baidu_netdisk/     -> spoken/ | video/ | music/hires/ | music/collections/baidu_netdisk/
  - inbox/manual_drops/      -> spoken/ | video/ | music/hires/ | music/collections/manual/

Deduplicates against an existing fast3/full JSONL manifest by (content_hash, size_bytes):
  - Already in library -> moves to /volume1/影音库/_duplicates_quarantine/inbox_dups/ (never rm)
  - New file           -> moves to matched target directory (default --dry-run unless --apply)
"""

from __future__ import annotations

import argparse
import json
import os
import re
from pathlib import Path
from typing import Set, Tuple

from scan_nas_fingerprints import AUDIO_EXTENSIONS, VIDEO_EXTENSIONS, compute_content_hash

SPOKEN_KEYWORDS = re.compile(r"(傅佩荣|杨立华|蒙曼|刘兰芳|单田芳|评书|国学|易经|周易|道德经|论语|红楼梦|有声书|讲座)")
HIRES_KEYWORDS = re.compile(r"(hi-?res|母带|dsd|环绕|多声道|24bit|192khz|96khz)", re.IGNORECASE)
CONCERT_SIZE_THRESHOLD = 300 * 1024 * 1024  # 300 MiB


def load_known_keys(manifest_path: str | None) -> Set[Tuple[str, int]]:
    keys: Set[Tuple[str, int]] = set()
    if not manifest_path or not os.path.exists(manifest_path):
        return keys
    with open(manifest_path, "r", encoding="utf-8") as f:
        for line in f:
            if not line.strip():
                continue
            r = json.loads(line)
            if r.get("content_hash") and r.get("size_bytes") is not None:
                keys.add((r["content_hash"], int(r["size_bytes"])))
    return keys


def route_inbox_file(rel_from_inbox: str, size_bytes: int, ext: str) -> str:
    parts = rel_from_inbox.split("/", 1)
    source_bucket = parts[0] if len(parts) > 1 else "manual_drops"
    inner = parts[1] if len(parts) > 1 else rel_from_inbox

    if source_bucket == "qqmusic_converted":
        return f"music/collections/qqmusic/{inner}"
    if SPOKEN_KEYWORDS.search(rel_from_inbox):
        return f"spoken/{inner}"
    if ext in VIDEO_EXTENSIONS:
        sub = "concerts" if size_bytes >= CONCERT_SIZE_THRESHOLD else "mv"
        return f"video/{sub}/{inner}"
    if ext in {".dsf", ".dff"} or HIRES_KEYWORDS.search(rel_from_inbox):
        return f"music/hires/{inner}"
    if source_bucket == "baidu_netdisk":
        return f"music/collections/baidu_netdisk/{inner}"
    return f"music/collections/manual/{inner}"


def main() -> int:
    parser = argparse.ArgumentParser(description="Route newly-arriving media from media/inbox into classified folders.")
    parser.add_argument("--media-root", default="/volume1/影音库/media")
    parser.add_argument("--quarantine-root", default="/volume1/影音库/_duplicates_quarantine/inbox_dups")
    parser.add_argument("--known-manifest", help="Optional JSONL manifest of existing library hashes for dedupe")
    parser.add_argument("--apply", action="store_true", help="Actually move files (default is dry-run)")
    args = parser.parse_args()

    inbox_root = Path(args.media_root) / "inbox"
    if not inbox_root.exists():
        print(f"Inbox does not exist: {inbox_root}")
        return 0

    known = load_known_keys(args.known_manifest)
    routed, duped = 0, 0

    for dirpath, dirnames, filenames in os.walk(inbox_root):
        dirnames[:] = [d for d in dirnames if d not in ("@eaDir", "#recycle") and not d.startswith(".")]
        for fname in filenames:
            if fname.startswith("."):
                continue
            ext = os.path.splitext(fname)[1].lower()
            if ext not in AUDIO_EXTENSIONS and ext not in VIDEO_EXTENSIONS:
                continue
            full_path = Path(dirpath) / fname
            rel_from_inbox = full_path.relative_to(inbox_root).as_posix()
            size_bytes = full_path.stat().st_size
            content_hash = compute_content_hash(full_path, hash_mode="fast3", hash_algo="sha256")
            key = (content_hash, size_bytes)

            if key in known:
                dst = Path(args.quarantine_root) / rel_from_inbox
                duped += 1
                tag = "DUP->QUARANTINE"
            else:
                target_rel = route_inbox_file(rel_from_inbox, size_bytes, ext)
                dst = Path(args.media_root) / target_rel
                known.add(key)
                routed += 1
                tag = "ROUTE"

            print(f"[{'APPLY' if args.apply else 'DRY-RUN'}] {tag}: {full_path} -> {dst}")
            if args.apply:
                dst.parent.mkdir(parents=True, exist_ok=True)
                if not dst.exists():
                    os.rename(full_path, dst)

    print(f"Summary ({'APPLY' if args.apply else 'DRY-RUN'}): routed={routed}, duped_to_quarantine={duped}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
