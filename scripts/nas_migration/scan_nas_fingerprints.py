#!/usr/bin/env python3
"""
Phase 1 Step 1: Offline NAS / local mount media fingerprint & content-hash scanner.

Reads media files in strict read-only ('rb') mode and writes a resumable JSONL manifest.
NEVER modifies, renames, or deletes any files in the scanned tree.

Features:
- Python 3 stdlib-first: uses optional `blake3` when installed, with automatic SHA-256 fallback.
- Supports `full` content hashing (default) or `fast3` (3-point head+mid+tail + size) mode.
- Optional `fpcalc` (Chromaprint) audio fingerprint extraction when available.
- Extracts media type (Audio/Video/Other), normalized extension, byte size, and mtime.
- Resumable JSONL manifest keyed by (relative_path, size_bytes, mtime_ns, hash_mode, hash_algo).
"""

from __future__ import annotations

import argparse
import concurrent.futures
import hashlib
import json
import os
import shutil
import struct
import subprocess
import sys
import threading
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Set, Tuple

try:
    import blake3 as _blake3_mod  # type: ignore
except ImportError:
    _blake3_mod = None

AUDIO_EXTENSIONS: Set[str] = {
    ".aac",
    ".aif",
    ".aiff",
    ".alac",
    ".ape",
    ".caf",
    ".dff",
    ".dsf",
    ".flac",
    ".m4a",
    ".mka",
    ".mp3",
    ".mpc",
    ".ogg",
    ".opus",
    ".tta",
    ".wav",
    ".wma",
    ".wv",
}

VIDEO_EXTENSIONS: Set[str] = {
    ".3gp",
    ".avi",
    ".flv",
    ".m2ts",
    ".m4v",
    ".mkv",
    ".mov",
    ".mp4",
    ".mpeg",
    ".mpg",
    ".mts",
    ".ogv",
    ".rm",
    ".rmvb",
    ".ts",
    ".vob",
    ".webm",
    ".wmv",
}

DEFAULT_EXCLUDED_DIRS: Set[str] = {
    "@eaDir",
    "#recycle",
    ".Trash",
    ".Trashes",
    ".Spotlight-V100",
    ".fseventsd",
}

DEFAULT_EXCLUDED_PREFIXES: Tuple[str, ...] = ("._",)
DEFAULT_EXCLUDED_FILES: Set[str] = {".DS_Store", "Thumbs.db", "desktop.ini"}

SCHEMA_VERSION = 1
CHUNK_SIZE = 1024 * 1024  # 1 MiB


def resolve_hash_algo(requested: str) -> str:
    if requested == "auto":
        return "blake3" if _blake3_mod is not None else "sha256"
    if requested == "blake3":
        if _blake3_mod is None:
            raise RuntimeError(
                "blake3 Python package is not installed; use --hash-algo auto or --hash-algo sha256"
            )
        return "blake3"
    if requested == "sha256":
        return "sha256"
    raise ValueError(f"Unsupported hash algorithm: {requested}")


def _new_hasher(algo: str) -> Any:
    if algo == "blake3":
        if _blake3_mod is None:
            raise RuntimeError("blake3 is unavailable")
        return _blake3_mod.blake3()
    if algo == "sha256":
        return hashlib.sha256()
    raise ValueError(f"Unsupported hash algorithm: {algo}")


def classify_media_type(ext: str) -> str:
    if ext in AUDIO_EXTENSIONS:
        return "Audio"
    if ext in VIDEO_EXTENSIONS:
        return "Video"
    return "Other"


def compute_content_hash(
    path: Path,
    size_bytes: int,
    hash_mode: str,
    hash_algo: str,
    sample_bytes: int,
) -> str:
    hasher = _new_hasher(hash_algo)
    if hash_mode == "full":
        with path.open("rb") as fh:
            while True:
                buf = fh.read(CHUNK_SIZE)
                if not buf:
                    break
                hasher.update(buf)
        return hasher.hexdigest()

    if hash_mode == "fast3":
        # Domain-separate fast3 digests from full hashes and bind exact byte size.
        hasher.update(b"fast3:v1:")
        hasher.update(struct.pack("<Q", size_bytes))
        with path.open("rb") as fh:
            if size_bytes <= sample_bytes * 3:
                while True:
                    buf = fh.read(CHUNK_SIZE)
                    if not buf:
                        break
                    hasher.update(buf)
            else:
                offsets = (
                    0,
                    max(0, (size_bytes - sample_bytes) // 2),
                    max(0, size_bytes - sample_bytes),
                )
                for offset in offsets:
                    fh.seek(offset)
                    remaining = sample_bytes
                    while remaining > 0:
                        chunk = fh.read(min(remaining, CHUNK_SIZE))
                        if not chunk:
                            break
                        hasher.update(chunk)
                        remaining -= len(chunk)
        return hasher.hexdigest()

    raise ValueError(f"Unsupported hash mode: {hash_mode}")


def run_fpcalc(
    path: Path,
    fpcalc_bin: str,
    timeout_sec: int,
) -> Tuple[Optional[str], Optional[float], str, Optional[str]]:
    """Run Chromaprint fpcalc in read-only mode. Returns (fingerprint, duration_sec, status, error)."""
    try:
        proc = subprocess.run(
            [fpcalc_bin, "-json", str(path)],
            capture_output=True,
            text=True,
            timeout=timeout_sec,
            check=False,
        )
        if proc.returncode == 0 and proc.stdout.strip():
            payload = json.loads(proc.stdout)
            fp = payload.get("fingerprint")
            dur = payload.get("duration")
            if fp:
                return str(fp), float(dur) if dur is not None else None, "ok", None

        # Fallback for older fpcalc builds without -json
        proc_plain = subprocess.run(
            [fpcalc_bin, str(path)],
            capture_output=True,
            text=True,
            timeout=timeout_sec,
            check=False,
        )
        if proc_plain.returncode == 0:
            fp_val: Optional[str] = None
            dur_val: Optional[float] = None
            for line in proc_plain.stdout.splitlines():
                if line.startswith("FINGERPRINT="):
                    fp_val = line.split("=", 1)[1].strip()
                elif line.startswith("DURATION="):
                    raw_dur = line.split("=", 1)[1].strip()
                    if raw_dur:
                        dur_val = float(raw_dur)
            if fp_val:
                return fp_val, dur_val, "ok", None

        err_msg = (proc.stderr or proc_plain.stderr or proc.stdout or "fpcalc failed").strip()
        return None, None, "error", err_msg[:500]
    except subprocess.TimeoutExpired:
        return None, None, "error", f"fpcalc timed out after {timeout_sec}s"
    except Exception as exc:
        return None, None, "error", str(exc)[:500]


def make_resume_key(rec: Dict[str, Any]) -> Tuple[Any, ...]:
    return (
        rec.get("relative_path"),
        rec.get("size_bytes"),
        rec.get("mtime_ns"),
        rec.get("hash_mode"),
        rec.get("hash_algo"),
        rec.get("sample_bytes"),
    )


def load_resume_state(
    manifest_path: Path,
    fpcalc_mode: str,
    recheck_fpcalc: bool,
) -> Tuple[Set[Tuple[Any, ...]], int]:
    """Load already-completed keys from an existing JSONL manifest."""
    completed: Set[Tuple[Any, ...]] = set()
    valid_lines = 0
    if not manifest_path.exists():
        return completed, 0

    with manifest_path.open("r", encoding="utf-8") as fh:
        for line_no, raw in enumerate(fh, start=1):
            stripped = raw.strip()
            if not stripped:
                continue
            try:
                rec = json.loads(stripped)
            except json.JSONDecodeError:
                print(
                    f"[resume] Ignoring malformed JSONL line {line_no} in {manifest_path}",
                    file=sys.stderr,
                )
                continue
            valid_lines += 1
            if rec.get("status") != "ok":
                continue
            if (
                recheck_fpcalc
                and fpcalc_mode == "on"
                and rec.get("media_type") == "Audio"
                and rec.get("fpcalc_status") != "ok"
            ):
                continue
            completed.add(make_resume_key(rec))
    return completed, valid_lines


def iter_candidate_files(
    root: Path,
    include_all_files: bool,
    custom_exts: Optional[Set[str]],
    excluded_dirs: Set[str],
    include_hidden: bool,
    follow_symlinks: bool,
) -> Iterable[Tuple[Path, str]]:
    allowed_exts = custom_exts if custom_exts is not None else (AUDIO_EXTENSIONS | VIDEO_EXTENSIONS)
    for dirpath, dirnames, filenames in os.walk(root, followlinks=follow_symlinks):
        dirnames[:] = sorted(
            d
            for d in dirnames
            if d not in excluded_dirs and (include_hidden or not d.startswith("."))
        )
        for fname in sorted(filenames):
            if not include_hidden:
                if fname in DEFAULT_EXCLUDED_FILES or fname.startswith(DEFAULT_EXCLUDED_PREFIXES):
                    continue
                if fname.startswith("."):
                    continue
            fpath = Path(dirpath) / fname
            ext = fpath.suffix.lower()
            if not include_all_files and ext not in allowed_exts:
                continue
            rel = fpath.relative_to(root).as_posix()
            yield fpath, rel


def scan_single_file(
    root: Path,
    fpath: Path,
    rel_path: str,
    hash_mode: str,
    hash_algo: str,
    sample_bytes: int,
    fpcalc_bin: Optional[str],
    fpcalc_mode: str,
    fpcalc_video: bool,
    fpcalc_timeout: int,
) -> Dict[str, Any]:
    ext = fpath.suffix.lower()
    media_type = classify_media_type(ext)
    now_iso = datetime.now(timezone.utc).isoformat()
    sample_meta = sample_bytes if hash_mode == "fast3" else None

    try:
        st = fpath.stat()
        size_bytes = int(st.st_size)
        mtime_ns = int(st.st_mtime_ns)
        mtime_iso = datetime.fromtimestamp(st.st_mtime, tz=timezone.utc).isoformat()
        content_hash = compute_content_hash(
            fpath,
            size_bytes=size_bytes,
            hash_mode=hash_mode,
            hash_algo=hash_algo,
            sample_bytes=sample_bytes,
        )
    except Exception as exc:
        return {
            "schema_version": SCHEMA_VERSION,
            "scanned_at": now_iso,
            "root": str(root),
            "relative_path": rel_path,
            "file_name": fpath.name,
            "extension": ext,
            "media_type": media_type,
            "size_bytes": None,
            "mtime_ns": None,
            "mtime_iso": None,
            "hash_mode": hash_mode,
            "hash_algo": hash_algo,
            "sample_bytes": sample_meta,
            "content_hash": None,
            "audio_fingerprint": None,
            "fpcalc_duration_sec": None,
            "fpcalc_status": "skipped",
            "fpcalc_error": None,
            "status": "error",
            "error": str(exc)[:500],
        }

    should_fpcalc = (
        fpcalc_mode != "off"
        and fpcalc_bin is not None
        and (media_type == "Audio" or (fpcalc_video and media_type == "Video"))
    )

    if fpcalc_mode == "off":
        fp, fp_dur, fp_status, fp_err = None, None, "disabled", None
    elif fpcalc_bin is None:
        fp, fp_dur, fp_status, fp_err = None, None, "unavailable", None
    elif not should_fpcalc:
        fp, fp_dur, fp_status, fp_err = None, None, "skipped_non_audio", None
    else:
        fp, fp_dur, fp_status, fp_err = run_fpcalc(fpath, fpcalc_bin, fpcalc_timeout)

    return {
        "schema_version": SCHEMA_VERSION,
        "scanned_at": now_iso,
        "root": str(root),
        "relative_path": rel_path,
        "file_name": fpath.name,
        "extension": ext,
        "media_type": media_type,
        "size_bytes": size_bytes,
        "mtime_ns": mtime_ns,
        "mtime_iso": mtime_iso,
        "hash_mode": hash_mode,
        "hash_algo": hash_algo,
        "sample_bytes": sample_meta,
        "content_hash": content_hash,
        "audio_fingerprint": fp,
        "fpcalc_duration_sec": fp_dur,
        "fpcalc_status": fp_status,
        "fpcalc_error": fp_err,
        "status": "ok",
        "error": None,
    }


def parse_args(argv: Optional[List[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Read-only offline NAS media scanner producing a resumable JSONL fingerprint manifest."
    )
    parser.add_argument(
        "--root",
        required=True,
        help="Root directory of local/mounted NAS media tree to scan (read-only).",
    )
    parser.add_argument(
        "--output",
        required=True,
        help="Output JSONL manifest path.",
    )
    parser.add_argument(
        "--hash-mode",
        choices=("full", "fast3"),
        default="full",
        help="full = entire file hash (default); fast3 = 3-point head+mid+tail + byte size.",
    )
    parser.add_argument(
        "--hash-algo",
        choices=("auto", "blake3", "sha256"),
        default="auto",
        help="Hash algorithm: auto (blake3 if installed else sha256), blake3, or sha256.",
    )
    parser.add_argument(
        "--sample-bytes",
        type=int,
        default=65536,
        help="Bytes per sample window in fast3 mode (default: 65536).",
    )
    parser.add_argument(
        "--fpcalc",
        choices=("auto", "on", "off"),
        default="auto",
        help="Chromaprint fpcalc mode: auto (use if installed), on (require), off (disable).",
    )
    parser.add_argument(
        "--fpcalc-video",
        action="store_true",
        help="Also run fpcalc on Video files when fpcalc is active.",
    )
    parser.add_argument(
        "--fpcalc-timeout",
        type=int,
        default=60,
        help="Per-file timeout in seconds for fpcalc (default: 60).",
    )
    parser.add_argument(
        "--recheck-fpcalc",
        action="store_true",
        help="When resuming with --fpcalc on, re-scan Audio entries lacking an ok fingerprint.",
    )
    parser.add_argument(
        "--overwrite",
        action="store_true",
        help="Overwrite output manifest instead of resuming from existing entries.",
    )
    parser.add_argument(
        "--all-files",
        action="store_true",
        help="Include non-audio/non-video files in the manifest as media_type=Other.",
    )
    parser.add_argument(
        "--extensions",
        help="Comma-separated custom extension filter (e.g. .flac,.mp3,.mp4).",
    )
    parser.add_argument(
        "--exclude-dir",
        action="append",
        default=[],
        help="Additional directory basename to exclude (repeatable).",
    )
    parser.add_argument(
        "--no-default-excludes",
        action="store_true",
        help="Do not skip default NAS system directories (@eaDir, #recycle, etc.).",
    )
    parser.add_argument(
        "--include-hidden",
        action="store_true",
        help="Include dotfiles and dot-directories.",
    )
    parser.add_argument(
        "--follow-symlinks",
        action="store_true",
        help="Follow directory symlinks while walking --root.",
    )
    parser.add_argument(
        "--workers",
        type=int,
        default=4,
        help="Concurrent worker threads for read-only hashing/fpcalc (default: 4).",
    )
    parser.add_argument(
        "--limit",
        type=int,
        default=0,
        help="Optional maximum number of new files to scan (0 = unlimited).",
    )
    parser.add_argument(
        "--progress-every",
        type=int,
        default=500,
        help="Print progress summary to stderr every N newly scanned files (default: 500).",
    )
    return parser.parse_args(argv)


def main(argv: Optional[List[str]] = None) -> int:
    args = parse_args(argv)
    root = Path(args.root).resolve()
    if not root.is_dir():
        print(f"ERROR: --root does not exist or is not a directory: {root}", file=sys.stderr)
        return 1
    if args.sample_bytes <= 0:
        print("ERROR: --sample-bytes must be > 0", file=sys.stderr)
        return 1
    if args.workers <= 0:
        print("ERROR: --workers must be > 0", file=sys.stderr)
        return 1

    try:
        hash_algo = resolve_hash_algo(args.hash_algo)
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    fpcalc_bin = None if args.fpcalc == "off" else shutil.which("fpcalc")
    if args.fpcalc == "on" and fpcalc_bin is None:
        print("ERROR: --fpcalc on specified, but 'fpcalc' was not found on PATH", file=sys.stderr)
        return 1

    custom_exts: Optional[Set[str]] = None
    if args.extensions:
        custom_exts = {
            (e.strip().lower() if e.strip().startswith(".") else f".{e.strip().lower()}")
            for e in args.extensions.split(",")
            if e.strip()
        }

    excluded_dirs = set() if args.no_default_excludes else set(DEFAULT_EXCLUDED_DIRS)
    excluded_dirs.update(args.exclude_dir)

    output_path = Path(args.output).resolve()
    output_path.parent.mkdir(parents=True, exist_ok=True)

    completed_keys: Set[Tuple[Any, ...]] = set()
    resumed_count = 0
    if not args.overwrite and output_path.exists():
        completed_keys, resumed_count = load_resume_state(
            output_path,
            fpcalc_mode=args.fpcalc,
            recheck_fpcalc=args.recheck_fpcalc,
        )

    start_ts = time.monotonic()
    candidates: List[Tuple[Path, str]] = []
    skipped_resumed = 0

    for fpath, rel_path in iter_candidate_files(
        root=root,
        include_all_files=args.all_files,
        custom_exts=custom_exts,
        excluded_dirs=excluded_dirs,
        include_hidden=args.include_hidden,
        follow_symlinks=args.follow_symlinks,
    ):
        if completed_keys:
            try:
                st = fpath.stat()
                key = (
                    rel_path,
                    int(st.st_size),
                    int(st.st_mtime_ns),
                    args.hash_mode,
                    hash_algo,
                    args.sample_bytes if args.hash_mode == "fast3" else None,
                )
                if key in completed_keys:
                    skipped_resumed += 1
                    continue
            except OSError:
                pass
        candidates.append((fpath, rel_path))
        if args.limit > 0 and len(candidates) >= args.limit:
            break

    print(
        f"[scan] root={root} mode={args.hash_mode} algo={hash_algo} "
        f"fpcalc={args.fpcalc}({fpcalc_bin or 'none'}) "
        f"resumed_records={resumed_count} skipped={skipped_resumed} queued={len(candidates)}",
        file=sys.stderr,
    )

    mode = "w" if args.overwrite else "a"
    write_lock = threading.Lock()
    scanned_ok = 0
    scanned_err = 0

    with output_path.open(mode, encoding="utf-8") as out_fh:
        with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as pool:
            futures = [
                pool.submit(
                    scan_single_file,
                    root,
                    fpath,
                    rel_path,
                    args.hash_mode,
                    hash_algo,
                    args.sample_bytes,
                    fpcalc_bin,
                    args.fpcalc,
                    args.fpcalc_video,
                    args.fpcalc_timeout,
                )
                for fpath, rel_path in candidates
            ]
            for idx, fut in enumerate(concurrent.futures.as_completed(futures), start=1):
                rec = fut.result()
                line = json.dumps(rec, ensure_ascii=False)
                with write_lock:
                    out_fh.write(line + "\n")
                    out_fh.flush()
                    if rec.get("status") == "ok":
                        scanned_ok += 1
                    else:
                        scanned_err += 1
                if args.progress_every > 0 and idx % args.progress_every == 0:
                    elapsed = time.monotonic() - start_ts
                    print(
                        f"[scan] progress {idx}/{len(candidates)} "
                        f"(ok={scanned_ok}, err={scanned_err}, elapsed={elapsed:.1f}s)",
                        file=sys.stderr,
                    )

    elapsed = time.monotonic() - start_ts
    print(
        f"[scan] done output={output_path} newly_scanned_ok={scanned_ok} "
        f"errors={scanned_err} skipped_resumed={skipped_resumed} elapsed={elapsed:.2f}s",
        file=sys.stderr,
    )
    return 0 if scanned_err == 0 else 2


if __name__ == "__main__":
    raise SystemExit(main())
