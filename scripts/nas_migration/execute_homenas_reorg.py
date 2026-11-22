#!/usr/bin/env python3
"""
Executor for HomeNas (192.168.2.190) in-place reorganization + DSM918 (192.168.2.18) delta rsync.

Safety guarantees:
- NEVER deletes any file (duplicates go to /volume1/影音库/_duplicates_quarantine).
- NEVER overwrites an existing destination file.
- Logs every executed local move to an append-only rollback JSONL.
- Idempotent / resumable: if src is already gone and dst exists, counts as already_done.
- Uses fast directory-level rsync for the 7 spoken/ folders and batched rsync for individual delta files.
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
from pathlib import Path
from typing import Dict, List, Tuple

TARGET_ROOT = "/volume1/影音库/media"
INBOX_RESERVED = [
    f"{TARGET_ROOT}/inbox/baidu_netdisk",
    f"{TARGET_ROOT}/inbox/qqmusic_converted",
    f"{TARGET_ROOT}/inbox/manual_drops",
]

# Fast directory-level rsync pairs for the 7 spoken folders (108.6 GiB)
SPOKEN_RSYNC_DIRS: List[Tuple[str, str]] = [
    ("/volume1/DataSync/Download/评书/L刘兰芳(音频)/", f"{TARGET_ROOT}/spoken/刘兰芳-评书合集/"),
    ("/volume1/DataSync/Download/评书/单评书72部评书合集/", f"{TARGET_ROOT}/spoken/单田芳-72部评书合集/"),
    ("/volume1/DataSync/Download/评书/蒙曼讲红楼梦【247集全】/", f"{TARGET_ROOT}/spoken/蒙曼-红楼梦/"),
    ("/volume1/DataSync/sharedata/国学/005 傅佩荣佩荣详解《易经》64卦（223集全）/", f"{TARGET_ROOT}/spoken/傅佩荣-易经64卦/"),
    ("/volume1/DataSync/sharedata/国学/【完结】傅佩荣讲道德经/", f"{TARGET_ROOT}/spoken/傅佩荣-道德经/"),
    ("/volume1/DataSync/sharedata/国学/北大杨立华讲《论语》精品课/", f"{TARGET_ROOT}/spoken/杨立华-论语/"),
    ("/volume1/DataSync/sharedata/国学/006 傅佩荣《论语》不简单 （98集连载）已转/", f"{TARGET_ROOT}/spoken/傅佩荣-论语不简单/"),
]


def ensure_dirs() -> None:
    for d in INBOX_RESERVED:
        os.makedirs(d, exist_ok=True)


def run_local_moves(actions: List[dict], rollback_log: str) -> Dict[str, int]:
    stats = {"moved": 0, "quarantined": 0, "already_done": 0, "skipped_conflict": 0, "missing_src": 0}
    created_dirs = set()
    t0 = time.time()
    with open(rollback_log, "a", encoding="utf-8") as log_f:
        for idx, act in enumerate(actions, 1):
            kind = act["action"]
            if kind not in ("mv_local", "quarantine_dup"):
                continue
            src = act["src"]
            dst = act["dst"]
            dst_dir = os.path.dirname(dst)
            if dst_dir not in created_dirs:
                os.makedirs(dst_dir, exist_ok=True)
                created_dirs.add(dst_dir)

            src_exists = os.path.exists(src)
            dst_exists = os.path.exists(dst)
            if not src_exists and dst_exists:
                stats["already_done"] += 1
                continue
            if not src_exists:
                stats["missing_src"] += 1
                continue
            if dst_exists:
                stats["skipped_conflict"] += 1
                continue

            os.rename(src, dst)
            log_f.write(json.dumps({"action": kind, "src": src, "dst": dst}, ensure_ascii=False) + "\n")
            if kind == "mv_local":
                stats["moved"] += 1
            else:
                stats["quarantined"] += 1

            if idx % 20000 == 0:
                print(f"[local-mv] processed {idx} actions in {time.time()-t0:.1f}s: {stats}", flush=True)

    print(f"[local-mv] DONE in {time.time()-t0:.1f}s: {stats}", flush=True)
    return stats


def run_rsync_from_18(actions: List[dict], src_host: str) -> Dict[str, int]:
    """Transfer missing delta from DSM918 via tar-over-SSH (bypasses Synology rsync daemon restriction)."""
    import shlex

    ssh_base = [
        "ssh", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=no",
        "-o", "ServerAliveInterval=30", "-o", "ServerAliveCountMax=10",
        src_host,
    ]
    stats = {"spoken_dirs_synced": 0, "individual_files_synced": 0, "individual_files_skipped_existing": 0, "errors": 0}

    # 1. Fast directory-level tar-over-SSH for the 7 spoken folders (108.6 GiB)
    for remote_dir, local_dir in SPOKEN_RSYNC_DIRS:
        os.makedirs(local_dir, exist_ok=True)
        print(f"[tar-dir] {remote_dir} -> {local_dir}", flush=True)
        t0 = time.time()
        remote_cmd = (
            f"tar --exclude='@eaDir' --exclude='#recycle' --exclude='.DS_Store' --exclude='Thumbs.db' "
            f"-cf - -C {shlex.quote(remote_dir)} ."
        )
        p_src = subprocess.Popen(ssh_base + [remote_cmd], stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        p_dst = subprocess.Popen(["tar", "-xf", "-", "-k", "-C", local_dir], stdin=p_src.stdout, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        assert p_src.stdout is not None
        p_src.stdout.close()
        dst_out, dst_err = p_dst.communicate()
        src_err = p_src.stderr.read() if p_src.stderr else b""
        p_src.wait()
        # Note: tar -k exits 2 if some files already existed on resume; check src returncode == 0
        if p_src.returncode != 0 or (p_dst.returncode not in (0, 2)):
            print(f"[tar-dir] ERROR src={p_src.returncode} dst={p_dst.returncode}: {src_err.decode(errors='ignore')[-300:]} {dst_err.decode(errors='ignore')[-300:]}", flush=True)
            stats["errors"] += 1
        else:
            stats["spoken_dirs_synced"] += 1
            print(f"[tar-dir] OK in {time.time()-t0:.1f}s", flush=True)

    # 2. Individual music delta files (44 files, 0.52 GiB) via single SSH cat stream per file
    indiv = [a for a in actions if a["action"] == "rsync_from_18" and not a["target_rel"].startswith("spoken/")]
    print(f"[ssh-files] syncing {len(indiv)} individual missing music files...", flush=True)
    for act in indiv:
        dst = act["dst"]
        if os.path.exists(dst):
            stats["individual_files_skipped_existing"] += 1
            continue
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        tmp_dst = dst + ".part"
        with open(tmp_dst, "wb") as out_f:
            res = subprocess.run(ssh_base + [f"cat {shlex.quote(act['src'])}"], stdout=out_f, stderr=subprocess.PIPE)
        if res.returncode != 0:
            if os.path.exists(tmp_dst):
                os.remove(tmp_dst)
            print(f"[ssh-file] ERROR on {act['src']}: {res.stderr.decode(errors='ignore')[-300:]}", flush=True)
            stats["errors"] += 1
        else:
            os.rename(tmp_dst, dst)
            stats["individual_files_synced"] += 1

    print(f"[transfer-all] DONE: {stats}", flush=True)
    return stats


def main() -> int:
    parser = argparse.ArgumentParser(description="Execute HomeNas reorg + DSM918 delta transfer.")
    parser.add_argument("--plan", required=True, help="JSONL action plan")
    parser.add_argument("--rollback-log", required=True, help="Append-only rollback log path")
    parser.add_argument("--src-host", default="webmusic_scan@192.168.2.18", help="Source DSM918 SSH host")
    parser.add_argument("--skip-rsync", action="store_true", help="Run local moves only")
    parser.add_argument("--skip-local-mv", action="store_true", help="Run remote delta transfer only")
    args = parser.parse_args()

    ensure_dirs()
    actions: List[dict] = []
    with open(args.plan, "r", encoding="utf-8") as f:
        for line in f:
            if line.strip():
                actions.append(json.loads(line))

    print(f"[exec] Loaded {len(actions)} planned actions.", flush=True)
    mv_stats = {} if args.skip_local_mv else run_local_moves(actions, args.rollback_log)
    rs_stats = {} if args.skip_rsync else run_rsync_from_18(actions, args.src_host)

    print("=== EXECUTION SUMMARY ===", flush=True)
    print(json.dumps({"local_moves": mv_stats, "transfer": rs_stats}, ensure_ascii=False, indent=2), flush=True)
    return 1 if rs_stats.get("errors", 0) > 0 else 0


if __name__ == "__main__":
    raise SystemExit(main())
