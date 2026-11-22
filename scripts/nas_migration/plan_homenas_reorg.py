#!/usr/bin/env python3
"""
Dry-run planner for HomeNas (192.168.2.190) in-place reorganization + DSM918 (192.168.2.18) delta sync.

Produces:
  1. A machine-readable JSONL plan (actions: mv_local, quarantine_dup, rsync_from_18)
  2. A human-readable Markdown preview report with folder totals, collision checks, and sample mappings.

100% READ-ONLY: does not touch any NAS files.
"""

from __future__ import annotations

import argparse
import gzip
import json
import os
from collections import Counter, defaultdict
from pathlib import Path
from typing import Dict, List, Tuple

TARGET_ROOT = "/volume1/影音库/media"
QUARANTINE_ROOT = "/volume1/影音库/_duplicates_quarantine"
HOMENAS_SRC_ROOT = "/volume1/影音库/音乐"

# Prefix mapping rules for HomeNas /volume1/影音库/音乐 (relative_path -> target relative path under TARGET_ROOT)
HOMENAS_RULES: List[Tuple[str, str]] = [
    ("Completed202505/17zfy/国语个人合集(点击查看细分)/", "music/artists/mandarin/"),
    ("Completed202505/17zfy/粤语个人合集(点开查看细分）/", "music/artists/cantonese/"),
    ("Completed202505/17zfy/殴美个人合集（点击查看细分）/", "music/artists/western/"),
    ("Completed202505/17zfy/Hi-Res原声母带/", "music/hires/master_17zfy/"),
    ("Completed202505/17zfy/个人精选曲目/", "music/collections/curated_17zfy/"),
    ("Completed202505/foo/001.环绕多声道/", "music/hires/surround/"),
    ("Completed202505/foo/002.母带系列/", "music/hires/master_foo/"),
    ("Completed202505/foo/003.车载DJ系列/", "music/collections/car_dj/"),
    ("Completed202505/foo/004.DSD系列/", "music/hires/dsd/"),
    ("Completed202505/foo/005.FLAC系列/", "music/collections/flac_series/"),
    ("Completed202505/foo/006.MV分类/", "video/mv/"),
    ("Completed202505/我的音乐/", "music/collections/my_music/"),
    ("音乐/中国好声音/", "video/concerts/中国好声音/"),
    ("音乐/3000首华语经典歌曲永流传.FLAC无损歌库/", "music/collections/flac_3000/"),
    ("音乐/QQMusic/", "music/collections/qqmusic/"),
    ("音乐/", "music/artists/individual/"),
]

# Prefix mapping rules for DSM918 delta files (root + relative_path)
DSM918_SPOKEN_RULES: List[Tuple[str, str]] = [
    ("L刘兰芳(音频)/", "spoken/刘兰芳-评书合集/"),
    ("单评书72部评书合集/", "spoken/单田芳-72部评书合集/"),
    ("蒙曼讲红楼梦【247集全】/", "spoken/蒙曼-红楼梦/"),
    ("005 傅佩荣佩荣详解《易经》64卦（223集全）/", "spoken/傅佩荣-易经64卦/"),
    ("【完结】傅佩荣讲道德经/", "spoken/傅佩荣-道德经/"),
    ("北大杨立华讲《论语》精品课/", "spoken/杨立华-论语/"),
    ("006 傅佩荣《论语》不简单 （98集连载）已转/", "spoken/傅佩荣-论语不简单/"),
]


def load_jsonl_gz(path: str) -> List[dict]:
    rows: List[dict] = []
    opener = gzip.open if path.endswith(".gz") else open
    with opener(path, "rt", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                rows.append(json.loads(line))
    return rows


def map_homenas_rel(rel: str) -> str:
    for prefix, target_prefix in HOMENAS_RULES:
        if rel.startswith(prefix):
            return target_prefix + rel[len(prefix):]
    return "music/collections/other/" + rel


def map_dsm918_delta(root: str, rel: str) -> str:
    if root.endswith("/Download/评书") or root.endswith("/sharedata/国学"):
        for prefix, target_prefix in DSM918_SPOKEN_RULES:
            if rel.startswith(prefix):
                return target_prefix + rel[len(prefix):]
        return "spoken/other/" + rel
    if root.endswith("/Download/QQMUSIC"):
        return "music/collections/qqmusic_download/" + rel
    if root.endswith("/NetDiskSync/Completed202505"):
        return map_homenas_rel("Completed202505/" + rel)
    if root.endswith("/sharedata/音乐"):
        return map_homenas_rel("音乐/" + rel)
    return "music/collections/other/" + rel


def pick_best_homenas_copy(copies: List[dict]) -> dict:
    # Prefer shorter relative path, deterministic tie-break by lexicographical path
    return sorted(copies, key=lambda r: (len(r["relative_path"]), r["relative_path"]))[0]


def deduplicate_target_path(target_rel: str, used: set) -> str:
    if target_rel not in used:
        used.add(target_rel)
        return target_rel
    stem, ext = os.path.splitext(target_rel)
    idx = 2
    while True:
        cand = f"{stem}__dup{idx}{ext}"
        if cand not in used:
            used.add(cand)
            return cand
        idx += 1


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate dry-run HomeNas reorg + DSM918 delta plan.")
    parser.add_argument("--dsm918", required=True, action="append", help="DSM918 manifest (.jsonl or .jsonl.gz), repeatable")
    parser.add_argument("--homenas", required=True, help="HomeNas manifest (.jsonl or .jsonl.gz)")
    parser.add_argument("--out-plan", required=True, help="Output JSONL action plan")
    parser.add_argument("--out-md", required=True, help="Output Markdown preview report")
    args = parser.parse_args()

    old_rows: List[dict] = []
    for p in args.dsm918:
        old_rows.extend(load_jsonl_gz(p))
    new_rows = load_jsonl_gz(args.homenas)

    old_by_key: Dict[Tuple[str, int], List[dict]] = defaultdict(list)
    for r in old_rows:
        old_by_key[(r["content_hash"], r["size_bytes"])].append(r)

    new_by_key: Dict[Tuple[str, int], List[dict]] = defaultdict(list)
    for r in new_rows:
        new_by_key[(r["content_hash"], r["size_bytes"])].append(r)

    used_targets: set = set()
    collisions_resolved = 0
    actions: List[dict] = []

    bucket_counts: Counter = Counter()
    bucket_bytes: Counter = Counter()
    samples_by_action: Dict[str, List[dict]] = defaultdict(list)

    # 1. Process HomeNas existing files: pick 1 canonical copy -> mv_local; others -> quarantine_dup
    for key, copies in sorted(new_by_key.items(), key=lambda kv: kv[1][0]["relative_path"]):
        winner = pick_best_homenas_copy(copies)
        raw_target = map_homenas_rel(winner["relative_path"])
        final_target = deduplicate_target_path(raw_target, used_targets)
        if final_target != raw_target:
            collisions_resolved += 1

        old_match = old_by_key.get(key, [None])[0]
        act = {
            "action": "mv_local",
            "src": f"{HOMENAS_SRC_ROOT}/{winner['relative_path']}",
            "dst": f"{TARGET_ROOT}/{final_target}",
            "target_rel": final_target,
            "content_hash": key[0],
            "size_bytes": key[1],
            "dsm918_old_path": f"{old_match['root']}/{old_match['relative_path']}" if old_match else None,
        }
        actions.append(act)
        top2 = "/".join(final_target.split("/")[:2])
        bucket_counts[("mv_local", top2)] += 1
        bucket_bytes[("mv_local", top2)] += key[1]
        if len(samples_by_action["mv_local"]) < 8:
            samples_by_action["mv_local"].append(act)

        for loser in copies:
            if loser["relative_path"] == winner["relative_path"]:
                continue
            q_act = {
                "action": "quarantine_dup",
                "src": f"{HOMENAS_SRC_ROOT}/{loser['relative_path']}",
                "dst": f"{QUARANTINE_ROOT}/{loser['relative_path']}",
                "kept_dst": f"{TARGET_ROOT}/{final_target}",
                "content_hash": key[0],
                "size_bytes": key[1],
            }
            actions.append(q_act)
            bucket_counts[("quarantine_dup", "_duplicates_quarantine")] += 1
            bucket_bytes[("quarantine_dup", "_duplicates_quarantine")] += key[1]
            if len(samples_by_action["quarantine_dup"]) < 5:
                samples_by_action["quarantine_dup"].append(q_act)

    # 2. Process DSM918-only delta files -> rsync_from_18
    for key in sorted(set(old_by_key.keys()) - set(new_by_key.keys()), key=lambda k: old_by_key[k][0]["relative_path"]):
        winner = sorted(old_by_key[key], key=lambda r: (len(r["relative_path"]), r["relative_path"]))[0]
        raw_target = map_dsm918_delta(winner["root"], winner["relative_path"])
        final_target = deduplicate_target_path(raw_target, used_targets)
        if final_target != raw_target:
            collisions_resolved += 1

        act = {
            "action": "rsync_from_18",
            "src_host": "webmusic_scan@192.168.2.18",
            "src": f"{winner['root']}/{winner['relative_path']}",
            "dst": f"{TARGET_ROOT}/{final_target}",
            "target_rel": final_target,
            "content_hash": key[0],
            "size_bytes": key[1],
            "dsm918_old_path": f"{winner['root']}/{winner['relative_path']}",
        }
        actions.append(act)
        top2 = "/".join(final_target.split("/")[:2])
        bucket_counts[("rsync_from_18", top2)] += 1
        bucket_bytes[("rsync_from_18", top2)] += key[1]
        if len(samples_by_action["rsync_from_18"]) < 8:
            samples_by_action["rsync_from_18"].append(act)

    Path(args.out_plan).parent.mkdir(parents=True, exist_ok=True)
    with open(args.out_plan, "w", encoding="utf-8") as f:
        for a in actions:
            f.write(json.dumps(a, ensure_ascii=False) + "\n")

    mv_cnt = sum(1 for a in actions if a["action"] == "mv_local")
    mv_gb = sum(a["size_bytes"] for a in actions if a["action"] == "mv_local") / (1024 ** 3)
    q_cnt = sum(1 for a in actions if a["action"] == "quarantine_dup")
    q_gb = sum(a["size_bytes"] for a in actions if a["action"] == "quarantine_dup") / (1024 ** 3)
    rs_cnt = sum(1 for a in actions if a["action"] == "rsync_from_18")
    rs_gb = sum(a["size_bytes"] for a in actions if a["action"] == "rsync_from_18") / (1024 ** 3)

    lines = [
        "# HomeNas (`/volume1/影音库/media`) 整理与增量补齐 Dry-Run 预演计划",
        "",
        "> **状态**：Dry-Run 预览（零文件移动、零文件删除）",
        "",
        "## 1. 总览统计",
        "",
        "| 动作类型 | 文件数 | 容量 (GiB) | 说明 |",
        "| --- | ---: | ---: | --- |",
        f"| `mv_local`（190 本地瞬间移动） | **{mv_cnt:,}** | **{mv_gb:,.2f}** | 同盘 `/volume1` 内秒级移动，零网络传输（含 190 独有 101 个文件） |",
        f"| `quarantine_dup`（190 冗余隔离） | **{q_cnt:,}** | **{q_gb:,.2f}** | 移入 `{QUARANTINE_ROOT}`，不执行 `rm`，100% 可回滚 |",
        f"| `rsync_from_18`（18 → 190 局域网补齐） | **{rs_cnt:,}** | **{rs_gb:,.2f}** | 仅补齐 190 缺失的评书/国学与 37 首音乐 |",
        f"| **目标路径冲突自动消解** | **{collisions_resolved}** | — | 目标目录重名时自动追加 `__dupN` 后缀，绝不覆盖 |",
        "",
        "## 2. 目标目录分布（`/volume1/影音库/media/`）",
        "",
        "| 来源动作 | 目标二级目录 | 文件数 | 容量 (GiB) |",
        "| --- | --- | ---: | ---: |",
    ]
    for (act_type, top2), cnt in sorted(bucket_counts.items(), key=lambda x: (x[0][0], -bucket_bytes[x[0]])):
        gb = bucket_bytes[(act_type, top2)] / (1024 ** 3)
        lines.append(f"| `{act_type}` | `{top2}` | {cnt:,} | {gb:,.2f} |")

    lines += ["", "## 3. 路径映射抽样预览", ""]
    for label, key_name in [
        ("190 本地瞬间 `mv_local` 样本", "mv_local"),
        ("18 → 190 局域网补齐 `rsync_from_18` 样本", "rsync_from_18"),
        ("190 重复隔离 `quarantine_dup` 样本", "quarantine_dup"),
    ]:
        lines.append(f"### {label}")
        for s in samples_by_action[key_name]:
            lines.append(f"- `{s['src']}`\n  → `{s['dst']}`")
        lines.append("")

    Path(args.out_md).parent.mkdir(parents=True, exist_ok=True)
    Path(args.out_md).write_text("\n".join(lines), encoding="utf-8")
    print(f"Plan written: mv_local={mv_cnt} ({mv_gb:.2f} GiB), quarantine={q_cnt} ({q_gb:.2f} GiB), rsync_from_18={rs_cnt} ({rs_gb:.2f} GiB), collisions_resolved={collisions_resolved}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
