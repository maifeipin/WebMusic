#!/usr/bin/env python3
"""
Phase 1 Step 3: Dry-run deduplication & quality-ranking report generator.

Reads one or more JSONL manifests produced by scan_nas_fingerprints.py and outputs
a structured JSON report plus a human-readable Markdown summary.
NEVER modifies or deletes any files.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

COPY_MARKER_RE = re.compile(
    r"(\(\d+\)|\[\d+\]|副本|重复|[-_\s]copy\b|\.bak\b|\bbackup\b)",
    re.IGNORECASE,
)

AUDIO_TIER_SCORES: Dict[str, Tuple[str, float]] = {
    ".dsf": ("DSD", 1000.0),
    ".dff": ("DSD", 1000.0),
    ".flac": ("Lossless-FLAC", 860.0),
    ".wav": ("Lossless-PCM", 810.0),
    ".aiff": ("Lossless-PCM", 810.0),
    ".aif": ("Lossless-PCM", 810.0),
    ".alac": ("Lossless-PCM", 805.0),
    ".wv": ("Lossless-Compressed", 795.0),
    ".ape": ("Lossless-Compressed", 790.0),
    ".tta": ("Lossless-Compressed", 785.0),
    ".opus": ("Lossy-Modern", 430.0),
    ".m4a": ("Lossy-AAC/Container", 425.0),
    ".aac": ("Lossy-AAC", 420.0),
    ".ogg": ("Lossy-Vorbis", 415.0),
    ".mp3": ("Lossy-MP3", 410.0),
    ".mpc": ("Lossy-MPC", 405.0),
    ".wma": ("Lossy-WMA", 380.0),
    ".caf": ("Audio-CAF", 450.0),
    ".mka": ("Audio-MKA", 450.0),
}

VIDEO_TIER_SCORES: Dict[str, Tuple[str, float]] = {
    ".mkv": ("Video-Modern", 700.0),
    ".mp4": ("Video-Modern", 695.0),
    ".mov": ("Video-Modern", 690.0),
    ".m4v": ("Video-Standard", 660.0),
    ".webm": ("Video-Standard", 655.0),
    ".ts": ("Video-Stream", 640.0),
    ".m2ts": ("Video-Stream", 640.0),
    ".mts": ("Video-Stream", 635.0),
    ".avi": ("Video-Legacy", 580.0),
    ".mpg": ("Video-Legacy", 575.0),
    ".mpeg": ("Video-Legacy", 575.0),
    ".vob": ("Video-Legacy", 570.0),
    ".wmv": ("Video-Legacy", 560.0),
    ".flv": ("Video-Legacy", 540.0),
    ".rmvb": ("Video-Legacy", 520.0),
    ".rm": ("Video-Legacy", 515.0),
    ".3gp": ("Video-Legacy", 500.0),
    ".ogv": ("Video-Legacy", 540.0),
}


def format_bytes(num_bytes: int) -> str:
    value = float(num_bytes)
    for unit in ("B", "KiB", "MiB", "GiB", "TiB"):
        if value < 1024.0 or unit == "TiB":
            return f"{value:.2f} {unit}" if unit != "B" else f"{int(value)} B"
        value /= 1024.0
    return f"{num_bytes} B"


def score_record(rec: Dict[str, Any]) -> Dict[str, Any]:
    ext = (rec.get("extension") or "").lower()
    media_type = rec.get("media_type") or "Other"
    size_bytes = int(rec.get("size_bytes") or 0)
    rel_path = rec.get("relative_path") or rec.get("file_name") or ""
    duration_sec = rec.get("fpcalc_duration_sec")

    reasons: List[str] = []
    if media_type == "Audio" and ext in AUDIO_TIER_SCORES:
        tier, base_score = AUDIO_TIER_SCORES[ext]
        reasons.append(f"format={tier}({base_score:.0f})")
    elif media_type == "Video" and ext in VIDEO_TIER_SCORES:
        tier, base_score = VIDEO_TIER_SCORES[ext]
        reasons.append(f"format={tier}({base_score:.0f})")
    else:
        tier = f"{media_type}-Other"
        base_score = 200.0
        reasons.append(f"format={tier}({base_score:.0f})")

    score = base_score

    est_kbps: Optional[float] = None
    if isinstance(duration_sec, (int, float)) and duration_sec > 0 and size_bytes > 0:
        est_kbps = (size_bytes * 8.0) / float(duration_sec) / 1000.0
        if tier.startswith("Lossy"):
            bitrate_bonus = min(est_kbps, 500.0) * 0.4
            score += bitrate_bonus
            reasons.append(f"est_kbps={est_kbps:.1f}(+{bitrate_bonus:.1f})")
        elif tier.startswith("Lossless"):
            # Distinguishes Hi-Res FLAC/PCM from standard 16-bit/44.1kHz within same container tier.
            hires_bonus = min(est_kbps, 6000.0) * 0.005
            score += hires_bonus
            reasons.append(f"est_kbps={est_kbps:.1f}(+{hires_bonus:.2f})")
        elif tier.startswith("Video"):
            vbitrate_bonus = min(est_kbps, 25000.0) * 0.004
            score += vbitrate_bonus
            reasons.append(f"est_kbps={est_kbps:.1f}(+{vbitrate_bonus:.2f})")

    size_mb = size_bytes / (1024.0 * 1024.0)
    size_bonus = min(size_mb, 10000.0) * 0.01
    score += size_bonus
    reasons.append(f"size_mb={size_mb:.2f}(+{size_bonus:.3f})")

    if COPY_MARKER_RE.search(rel_path):
        score -= 50.0
        reasons.append("copy_marker(-50)")
    else:
        score += 10.0
        reasons.append("clean_path(+10)")

    path_len_penalty = len(rel_path) * 0.001
    score -= path_len_penalty

    return {
        "quality_score": round(score, 4),
        "quality_tier": tier,
        "estimated_kbps": round(est_kbps, 2) if est_kbps is not None else None,
        "reasons": reasons,
    }


def rank_group_members(members: List[Dict[str, Any]]) -> Tuple[Dict[str, Any], List[Dict[str, Any]]]:
    enriched: List[Tuple[Tuple[float, int, str], Dict[str, Any]]] = []
    for m in members:
        scoring = score_record(m)
        item = {
            "relative_path": m.get("relative_path"),
            "root": m.get("root"),
            "media_type": m.get("media_type"),
            "extension": m.get("extension"),
            "size_bytes": m.get("size_bytes"),
            "mtime_iso": m.get("mtime_iso"),
            "hash_mode": m.get("hash_mode"),
            "hash_algo": m.get("hash_algo"),
            "content_hash": m.get("content_hash"),
            "audio_fingerprint": m.get("audio_fingerprint"),
            "fpcalc_duration_sec": m.get("fpcalc_duration_sec"),
            **scoring,
        }
        # Deterministic sort: highest quality_score, largest size, then earliest lexicographical path.
        sort_key = (
            float(scoring["quality_score"]),
            int(m.get("size_bytes") or 0),
            # Negate string ordering by inverting character code points is awkward; sort in two passes below.
        )
        enriched.append((sort_key, item))

    # Sort path ascending first so ties preserve lexicographically smallest path when reversed on score/size.
    enriched.sort(key=lambda pair: str(pair[1].get("relative_path") or ""))
    enriched.sort(key=lambda pair: (pair[0][0], pair[0][1]), reverse=True)

    ordered = [pair[1] for pair in enriched]
    return ordered[0], ordered[1:]


def load_manifests(manifest_paths: List[Path]) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]], int]:
    latest_by_path: Dict[Tuple[str, str], Dict[str, Any]] = {}
    error_records: List[Dict[str, Any]] = []
    raw_lines = 0

    for mpath in manifest_paths:
        with mpath.open("r", encoding="utf-8") as fh:
            for line_no, raw in enumerate(fh, start=1):
                stripped = raw.strip()
                if not stripped:
                    continue
                raw_lines += 1
                try:
                    rec = json.loads(stripped)
                except json.JSONDecodeError as exc:
                    error_records.append(
                        {
                            "manifest": str(mpath),
                            "line": line_no,
                            "error": f"invalid_json: {exc}",
                        }
                    )
                    continue

                if rec.get("status") != "ok":
                    error_records.append(
                        {
                            "manifest": str(mpath),
                            "line": line_no,
                            "relative_path": rec.get("relative_path"),
                            "error": rec.get("error") or "status_not_ok",
                        }
                    )
                    continue

                key = (str(rec.get("root") or ""), str(rec.get("relative_path") or ""))
                latest_by_path[key] = rec

    return list(latest_by_path.values()), error_records, raw_lines


def build_report(records: List[Dict[str, Any]], error_records: List[Dict[str, Any]], raw_lines: int) -> Dict[str, Any]:
    exact_buckets: Dict[Tuple[Any, ...], List[Dict[str, Any]]] = defaultdict(list)
    fp_buckets: Dict[str, List[Dict[str, Any]]] = defaultdict(list)

    total_bytes = 0
    by_media_type: Dict[str, int] = defaultdict(int)
    hash_modes_seen: set[str] = set()
    hash_algos_seen: set[str] = set()
    fp_populated = 0

    for rec in records:
        size_b = int(rec.get("size_bytes") or 0)
        total_bytes += size_b
        by_media_type[str(rec.get("media_type") or "Other")] += 1
        if rec.get("hash_mode"):
            hash_modes_seen.add(str(rec["hash_mode"]))
        if rec.get("hash_algo"):
            hash_algos_seen.add(str(rec["hash_algo"]))

        if rec.get("content_hash"):
            ekey = (
                rec.get("hash_mode"),
                rec.get("hash_algo"),
                rec.get("sample_bytes"),
                size_b,
                rec.get("content_hash"),
            )
            exact_buckets[ekey].append(rec)

        fp = rec.get("audio_fingerprint")
        if fp:
            fp_populated += 1
            fp_buckets[str(fp)].append(rec)

    exact_groups: List[Dict[str, Any]] = []
    exact_loser_keys: set[Tuple[str, str]] = set()
    exact_reclaimable_bytes = 0
    exact_loser_count = 0

    for ekey, members in exact_buckets.items():
        if len(members) < 2:
            continue
        winner, losers = rank_group_members(members)
        reclaim = sum(int(l.get("size_bytes") or 0) for l in losers)
        exact_reclaimable_bytes += reclaim
        exact_loser_count += len(losers)
        for l in losers:
            exact_loser_keys.add((str(l.get("root") or ""), str(l.get("relative_path") or "")))

        hash_mode = ekey[0]
        exact_groups.append(
            {
                "group_id": f"exact-{len(exact_groups) + 1:05d}",
                "match_type": "exact_content_hash" if hash_mode == "full" else "fast3_sample_hash",
                "confidence": "high" if hash_mode == "full" else "medium_verify_full_hash",
                "hash_mode": hash_mode,
                "hash_algo": ekey[1],
                "size_bytes": ekey[3],
                "content_hash": ekey[4],
                "member_count": len(members),
                "reclaimable_bytes": reclaim,
                "winner": winner,
                "losers": losers,
            }
        )

    exact_groups.sort(key=lambda g: g["reclaimable_bytes"], reverse=True)

    fingerprint_groups: List[Dict[str, Any]] = []
    fp_additional_reclaimable_bytes = 0
    fp_additional_loser_count = 0

    for fp_val, members in fp_buckets.items():
        if len(members) < 2:
            continue
        # Skip groups that are already 100% covered by a single exact content hash.
        distinct_content_sigs = {
            (m.get("hash_mode"), m.get("hash_algo"), m.get("size_bytes"), m.get("content_hash"))
            for m in members
        }
        if len(distinct_content_sigs) <= 1:
            continue

        winner, losers = rank_group_members(members)
        group_reclaim = sum(int(l.get("size_bytes") or 0) for l in losers)
        additional_reclaim = 0
        additional_losers = 0
        for l in losers:
            lkey = (str(l.get("root") or ""), str(l.get("relative_path") or ""))
            if lkey not in exact_loser_keys:
                additional_reclaim += int(l.get("size_bytes") or 0)
                additional_losers += 1

        fp_additional_reclaimable_bytes += additional_reclaim
        fp_additional_loser_count += additional_losers

        fingerprint_groups.append(
            {
                "group_id": f"fp-{len(fingerprint_groups) + 1:05d}",
                "match_type": "audio_fingerprint_cross_format",
                "confidence": "review_recommended",
                "audio_fingerprint_prefix": fp_val[:32],
                "member_count": len(members),
                "distinct_content_signatures": len(distinct_content_sigs),
                "group_reclaimable_bytes": group_reclaim,
                "additional_reclaimable_bytes": additional_reclaim,
                "winner": winner,
                "losers": losers,
            }
        )

    fingerprint_groups.sort(key=lambda g: g["additional_reclaimable_bytes"], reverse=True)

    total_reclaimable_bytes = exact_reclaimable_bytes + fp_additional_reclaimable_bytes
    total_duplicate_files = exact_loser_count + fp_additional_loser_count

    return {
        "schema_version": 1,
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "dry_run": True,
        "files_modified": 0,
        "files_deleted": 0,
        "summary": {
            "raw_manifest_lines": raw_lines,
            "unique_ok_files": len(records),
            "error_records": len(error_records),
            "total_scanned_bytes": total_bytes,
            "total_scanned_human": format_bytes(total_bytes),
            "media_type_counts": dict(sorted(by_media_type.items())),
            "hash_modes": sorted(hash_modes_seen),
            "hash_algos": sorted(hash_algos_seen),
            "audio_fingerprints_present": fp_populated,
            "exact_duplicate_groups": len(exact_groups),
            "exact_duplicate_losers": exact_loser_count,
            "exact_reclaimable_bytes": exact_reclaimable_bytes,
            "exact_reclaimable_human": format_bytes(exact_reclaimable_bytes),
            "fingerprint_cross_format_groups": len(fingerprint_groups),
            "fingerprint_additional_losers": fp_additional_loser_count,
            "fingerprint_additional_reclaimable_bytes": fp_additional_reclaimable_bytes,
            "fingerprint_additional_reclaimable_human": format_bytes(fp_additional_reclaimable_bytes),
            "total_reclaimable_losers": total_duplicate_files,
            "total_reclaimable_bytes": total_reclaimable_bytes,
            "total_reclaimable_human": format_bytes(total_reclaimable_bytes),
        },
        "exact_duplicate_groups": exact_groups,
        "fingerprint_duplicate_groups": fingerprint_groups,
        "errors": error_records,
    }


def render_markdown(report: Dict[str, Any], top_n: int) -> str:
    s = report["summary"]
    lines: List[str] = [
        "# NAS Migration Phase 1 — Dry-Run Dedupe & Quality-Ranking Report",
        "",
        f"- **Generated At (UTC)**: `{report['generated_at']}`",
        f"- **Dry Run**: `{report['dry_run']}` (`files_modified={report['files_modified']}`, `files_deleted={report['files_deleted']}`)",
        "",
        "> **SAFE DRY-RUN ONLY**: Zero NAS or local media files were modified or deleted.",
        "",
        "## Overview",
        "",
        "| Metric | Value |",
        "| --- | --- |",
        f"| Unique Scanned Files (`status=ok`) | {s['unique_ok_files']} |",
        f"| Total Scanned Size | {s['total_scanned_human']} ({s['total_scanned_bytes']} B) |",
        f"| Media Types | {', '.join(f'{k}: {v}' for k, v in s['media_type_counts'].items()) or 'none'} |",
        f"| Hash Mode / Algo | {', '.join(s['hash_modes']) or 'n/a'} / {', '.join(s['hash_algos']) or 'n/a'} |",
        f"| Audio Fingerprints Present | {s['audio_fingerprints_present']} |",
        f"| Exact Hash Duplicate Groups | {s['exact_duplicate_groups']} ({s['exact_duplicate_losers']} losers, {s['exact_reclaimable_human']}) |",
        f"| Cross-Format Fingerprint Groups | {s['fingerprint_cross_format_groups']} ({s['fingerprint_additional_losers']} additional losers, {s['fingerprint_additional_reclaimable_human']}) |",
        f"| **Total Reclaimable (Dry-Run)** | **{s['total_reclaimable_human']}** ({s['total_reclaimable_losers']} files) |",
        f"| Manifest / Scan Errors | {s['error_records']} |",
        "",
    ]

    exact_groups = report["exact_duplicate_groups"]
    lines.append(f"## Top Exact Content-Hash Duplicate Groups (showing up to {top_n} of {len(exact_groups)})")
    lines.append("")
    if not exact_groups:
        lines.append("_No exact content-hash duplicate groups detected._")
        lines.append("")
    else:
        for grp in exact_groups[:top_n]:
            w = grp["winner"]
            lines.append(
                f"### `{grp['group_id']}` — {grp['member_count']} copies, "
                f"reclaimable `{format_bytes(grp['reclaimable_bytes'])}` (`{grp['confidence']}`)"
            )
            lines.append(
                f"- **KEEP**: `{w['relative_path']}` "
                f"(tier=`{w['quality_tier']}`, score=`{w['quality_score']}`, size=`{format_bytes(int(w['size_bytes'] or 0))}`)"
            )
            for loser in grp["losers"]:
                lines.append(
                    f"- **DROP (dry-run)**: `{loser['relative_path']}` "
                    f"(tier=`{loser['quality_tier']}`, score=`{loser['quality_score']}`, size=`{format_bytes(int(loser['size_bytes'] or 0))}`)"
                )
            lines.append("")

    fp_groups = report["fingerprint_duplicate_groups"]
    lines.append(
        f"## Top Audio-Fingerprint Cross-Format Groups (showing up to {top_n} of {len(fp_groups)})"
    )
    lines.append("")
    if not fp_groups:
        lines.append("_No cross-format audio fingerprint duplicate groups detected._")
        lines.append("")
    else:
        for grp in fp_groups[:top_n]:
            w = grp["winner"]
            lines.append(
                f"### `{grp['group_id']}` — {grp['member_count']} variants, "
                f"additional reclaimable `{format_bytes(grp['additional_reclaimable_bytes'])}`"
            )
            lines.append(
                f"- **KEEP**: `{w['relative_path']}` "
                f"(tier=`{w['quality_tier']}`, score=`{w['quality_score']}`, "
                f"est_kbps=`{w['estimated_kbps']}`, size=`{format_bytes(int(w['size_bytes'] or 0))}`)"
            )
            for loser in grp["losers"]:
                lines.append(
                    f"- **DROP (dry-run)**: `{loser['relative_path']}` "
                    f"(tier=`{loser['quality_tier']}`, score=`{loser['quality_score']}`, "
                    f"est_kbps=`{loser['estimated_kbps']}`, size=`{format_bytes(int(loser['size_bytes'] or 0))}`)"
                )
            lines.append("")

    if report["errors"]:
        lines.append(f"## Scan / Manifest Errors ({len(report['errors'])})")
        lines.append("")
        for err in report["errors"][:top_n]:
            lines.append(f"- `{err.get('relative_path') or err.get('manifest')}`: `{err.get('error')}`")
        lines.append("")

    return "\n".join(lines)


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Read-only dry-run dedupe & quality-ranking report generator from scan JSONL manifest(s)."
    )
    parser.add_argument(
        "--manifest",
        action="append",
        required=True,
        help="Input JSONL manifest path produced by scan_nas_fingerprints.py (repeatable).",
    )
    parser.add_argument(
        "--out-json",
        required=True,
        help="Output path for the detailed dry-run JSON report.",
    )
    parser.add_argument(
        "--out-md",
        required=True,
        help="Output path for the human-readable Markdown summary.",
    )
    parser.add_argument(
        "--top",
        type=int,
        default=25,
        help="Maximum duplicate groups per section in Markdown output (default: 25).",
    )
    return parser.parse_args(argv)


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
    manifest_paths = [Path(p).resolve() for p in args.manifest]
    for mp in manifest_paths:
        if not mp.is_file():
            print(f"ERROR: manifest not found: {mp}", file=sys.stderr)
            return 1

    records, error_records, raw_lines = load_manifests(manifest_paths)
    report = build_report(records, error_records, raw_lines)

    out_json = Path(args.out_json).resolve()
    out_md = Path(args.out_md).resolve()
    out_json.parent.mkdir(parents=True, exist_ok=True)
    out_md.parent.mkdir(parents=True, exist_ok=True)

    out_json.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    out_md.write_text(render_markdown(report, top_n=args.top), encoding="utf-8")

    s = report["summary"]
    print(
        f"[dry-run] unique_files={s['unique_ok_files']} "
        f"exact_groups={s['exact_duplicate_groups']} "
        f"fp_groups={s['fingerprint_cross_format_groups']} "
        f"reclaimable={s['total_reclaimable_human']} "
        f"json={out_json} md={out_md}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
