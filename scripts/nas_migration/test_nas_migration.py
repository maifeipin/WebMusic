#!/usr/bin/env python3
"""
Unit & integration tests for Phase 1 NAS migration scripts:
- scan_nas_fingerprints.py
- dedupe_dryrun_report.py
"""

from __future__ import annotations

import hashlib
import json
import os
import struct
import sys
import tempfile
import time
import unittest
from pathlib import Path
from typing import Dict, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import dedupe_dryrun_report as dedupe_mod  # noqa: E402
import scan_nas_fingerprints as scan_mod  # noqa: E402


def _snapshot_tree(root: Path) -> Dict[str, Tuple[bytes, int, int]]:
    """Capture {relative_posix_path: (bytes, size, mtime_ns)} for every file under root."""
    snap: Dict[str, Tuple[bytes, int, int]] = {}
    for dirpath, _, filenames in os.walk(root):
        for fname in sorted(filenames):
            fpath = Path(dirpath) / fname
            st = fpath.stat()
            snap[fpath.relative_to(root).as_posix()] = (
                fpath.read_bytes(),
                int(st.st_size),
                int(st.st_mtime_ns),
            )
    return snap


def _read_jsonl(path: Path) -> list[dict]:
    lines = [line.strip() for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    return [json.loads(line) for line in lines]


class ScanNasFingerprintsTests(unittest.TestCase):
    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.tmp_path = Path(self._tmpdir.name)
        self.nas_root = self.tmp_path / "nas_media"
        self.nas_root.mkdir(parents=True, exist_ok=True)

    def tearDown(self) -> None:
        self._tmpdir.cleanup()

    def test_full_sha256_hashing_matches_stdlib(self) -> None:
        small_file = self.nas_root / "track.flac"
        small_payload = b"fLaC-audio-payload-" * 500
        small_file.write_bytes(small_payload)

        # Multi-chunk file (> 1 MiB CHUNK_SIZE) to exercise chunked streaming loop
        large_file = self.nas_root / "concert.mkv"
        large_payload = os.urandom(scan_mod.CHUNK_SIZE + 4096)
        large_file.write_bytes(large_payload)

        expected_small = hashlib.sha256(small_payload).hexdigest()
        expected_large = hashlib.sha256(large_payload).hexdigest()

        actual_small = scan_mod.compute_content_hash(
            small_file, len(small_payload), hash_mode="full", hash_algo="sha256", sample_bytes=65536
        )
        actual_large = scan_mod.compute_content_hash(
            large_file, len(large_payload), hash_mode="full", hash_algo="sha256", sample_bytes=65536
        )

        self.assertEqual(actual_small, expected_small)
        self.assertEqual(actual_large, expected_large)

    def test_fast3_head_mid_tail_size_hashing(self) -> None:
        sample_bytes = 64

        # Case 1: file smaller than or equal to 3 * sample_bytes hashes all bytes with domain prefix + size
        small_file = self.nas_root / "short.mp3"
        small_bytes = b"A" * 100
        small_file.write_bytes(small_bytes)

        expected_small = hashlib.sha256(
            b"fast3:v1:" + struct.pack("<Q", len(small_bytes)) + small_bytes
        ).hexdigest()
        actual_small = scan_mod.compute_content_hash(
            small_file, len(small_bytes), hash_mode="fast3", hash_algo="sha256", sample_bytes=sample_bytes
        )
        self.assertEqual(actual_small, expected_small)
        self.assertNotEqual(actual_small, hashlib.sha256(small_bytes).hexdigest())

        # Case 2: large file (> 3 * sample_bytes) samples exact head, mid, and tail windows + size
        total_size = 1024
        buf = bytearray(b"0" * total_size)
        mid_offset = (total_size - sample_bytes) // 2
        tail_offset = total_size - sample_bytes
        buf[0:sample_bytes] = b"H" * sample_bytes
        buf[mid_offset : mid_offset + sample_bytes] = b"M" * sample_bytes
        buf[tail_offset : tail_offset + sample_bytes] = b"T" * sample_bytes

        large_file = self.nas_root / "movie.mp4"
        large_file.write_bytes(bytes(buf))

        expected_large = hashlib.sha256(
            b"fast3:v1:"
            + struct.pack("<Q", total_size)
            + (b"H" * sample_bytes)
            + (b"M" * sample_bytes)
            + (b"T" * sample_bytes)
        ).hexdigest()
        actual_large = scan_mod.compute_content_hash(
            large_file, total_size, hash_mode="fast3", hash_algo="sha256", sample_bytes=sample_bytes
        )
        self.assertEqual(actual_large, expected_large)

        # Mutating an unsampled gap byte keeps fast3 hash identical, while mutating mid changes it
        gap_file = self.nas_root / "movie_gap.mp4"
        gap_buf = bytearray(buf)
        gap_buf[sample_bytes + 10] = ord("X")
        gap_file.write_bytes(bytes(gap_buf))
        self.assertEqual(
            scan_mod.compute_content_hash(
                gap_file, total_size, hash_mode="fast3", hash_algo="sha256", sample_bytes=sample_bytes
            ),
            actual_large,
        )

        mid_changed_file = self.nas_root / "movie_mid.mp4"
        mid_buf = bytearray(buf)
        mid_buf[mid_offset + 5] = ord("Z")
        mid_changed_file.write_bytes(bytes(mid_buf))
        self.assertNotEqual(
            scan_mod.compute_content_hash(
                mid_changed_file, total_size, hash_mode="fast3", hash_algo="sha256", sample_bytes=sample_bytes
            ),
            actual_large,
        )

    def test_audio_vs_video_classification_and_excludes(self) -> None:
        self.assertEqual(scan_mod.classify_media_type(".flac"), "Audio")
        self.assertEqual(scan_mod.classify_media_type(".mp3"), "Audio")
        self.assertEqual(scan_mod.classify_media_type(".dsf"), "Audio")
        self.assertEqual(scan_mod.classify_media_type(".mkv"), "Video")
        self.assertEqual(scan_mod.classify_media_type(".mp4"), "Video")
        self.assertEqual(scan_mod.classify_media_type(".txt"), "Other")

        (self.nas_root / "albums").mkdir()
        (self.nas_root / "videos").mkdir()
        (self.nas_root / "@eaDir").mkdir()
        (self.nas_root / "#recycle").mkdir()

        (self.nas_root / "albums" / "song.FLAC").write_bytes(b"flac-data")
        (self.nas_root / "videos" / "clip.MP4").write_bytes(b"mp4-data")
        (self.nas_root / "readme.txt").write_bytes(b"notes")
        (self.nas_root / ".DS_Store").write_bytes(b"junk")
        (self.nas_root / "._song.flac").write_bytes(b"appledouble")
        (self.nas_root / "@eaDir" / "thumb.mp3").write_bytes(b"synology-thumb")
        (self.nas_root / "#recycle" / "deleted.mp3").write_bytes(b"recycled")

        manifest = self.tmp_path / "manifest.jsonl"
        rc = scan_mod.main([
            "--root", str(self.nas_root),
            "--output", str(manifest),
            "--hash-mode", "full",
            "--hash-algo", "sha256",
            "--fpcalc", "off",
            "--workers", "2",
        ])
        self.assertEqual(rc, 0)

        records = _read_jsonl(manifest)
        by_rel = {r["relative_path"]: r for r in records}
        self.assertEqual(set(by_rel.keys()), {"albums/song.FLAC", "videos/clip.MP4"})
        self.assertEqual(by_rel["albums/song.FLAC"]["media_type"], "Audio")
        self.assertEqual(by_rel["albums/song.FLAC"]["extension"], ".flac")
        self.assertEqual(by_rel["videos/clip.MP4"]["media_type"], "Video")
        self.assertEqual(by_rel["videos/clip.MP4"]["extension"], ".mp4")

        # Verify --all-files includes Other files while still respecting NAS excludes
        manifest_all = self.tmp_path / "manifest_all.jsonl"
        rc_all = scan_mod.main([
            "--root", str(self.nas_root),
            "--output", str(manifest_all),
            "--hash-mode", "full",
            "--hash-algo", "sha256",
            "--fpcalc", "off",
            "--all-files",
        ])
        self.assertEqual(rc_all, 0)
        by_rel_all = {r["relative_path"]: r for r in _read_jsonl(manifest_all)}
        self.assertEqual(set(by_rel_all.keys()), {"albums/song.FLAC", "videos/clip.MP4", "readme.txt"})
        self.assertEqual(by_rel_all["readme.txt"]["media_type"], "Other")

    def test_resume_checkpoint_skips_unchanged_and_rescans_modified(self) -> None:
        a = self.nas_root / "a.flac"
        b = self.nas_root / "b.mp3"
        a.write_bytes(b"alpha-audio")
        b.write_bytes(b"beta-audio")

        manifest = self.tmp_path / "resume_manifest.jsonl"
        base_args = [
            "--root", str(self.nas_root),
            "--output", str(manifest),
            "--hash-mode", "full",
            "--hash-algo", "sha256",
            "--fpcalc", "off",
            "--workers", "1",
        ]

        self.assertEqual(scan_mod.main(base_args), 0)
        first_records = _read_jsonl(manifest)
        self.assertEqual(len(first_records), 2)

        # Second run with no changes must skip both files and append zero lines
        self.assertEqual(scan_mod.main(base_args), 0)
        second_records = _read_jsonl(manifest)
        self.assertEqual(len(second_records), 2)
        self.assertEqual(second_records, first_records)

        # Modify b.mp3 content and bump mtime_ns explicitly (deterministic across fast filesystems)
        old_st = b.stat()
        b.write_bytes(b"beta-audio-updated-version")
        os.utime(b, ns=(old_st.st_atime_ns, old_st.st_mtime_ns + 1_000_000_000))

        # Also add a new file c.mkv
        c = self.nas_root / "c.mkv"
        c.write_bytes(b"gamma-video")

        self.assertEqual(scan_mod.main(base_args), 0)
        third_records = _read_jsonl(manifest)
        # 2 original lines + 2 newly scanned lines (b.mp3 + c.mkv); a.flac was skipped
        self.assertEqual(len(third_records), 4)
        self.assertEqual(
            [r["relative_path"] for r in third_records],
            sorted([r["relative_path"] for r in first_records]) + ["b.mp3", "c.mkv"],
        )
        self.assertEqual(
            third_records[2]["content_hash"],
            hashlib.sha256(b"beta-audio-updated-version").hexdigest(),
        )

    def test_read_only_invariant_preserves_contents_and_mtimes(self) -> None:
        sub = self.nas_root / "Artist" / "Album"
        sub.mkdir(parents=True)
        f1 = sub / "01 - Track.flac"
        f2 = sub / "02 - Live.mkv"
        f1.write_bytes(b"flac-immutable-bytes-12345")
        f2.write_bytes(b"mkv-immutable-bytes-67890" * 50)

        # Pin known mtimes in the past to verify scanner does not touch mtime
        fixed_ns = 1_700_000_000_000_000_000
        os.utime(f1, ns=(fixed_ns, fixed_ns))
        os.utime(f2, ns=(fixed_ns, fixed_ns))

        before = _snapshot_tree(self.nas_root)
        manifest = self.tmp_path / "readonly_manifest.jsonl"

        for mode in ("full", "fast3"):
            rc = scan_mod.main([
                "--root", str(self.nas_root),
                "--output", str(manifest),
                "--hash-mode", mode,
                "--hash-algo", "sha256",
                "--sample-bytes", "64",
                "--fpcalc", "off",
                "--overwrite",
            ])
            self.assertEqual(rc, 0)

        # Small pause to ensure any accidental write would have a distinct timestamp
        time.sleep(0.01)
        after = _snapshot_tree(self.nas_root)
        self.assertEqual(before, after)


class DedupeDryrunReportTests(unittest.TestCase):
    def setUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.tmp_path = Path(self._tmpdir.name)

    def tearDown(self) -> None:
        self._tmpdir.cleanup()

    def _make_record(
        self,
        rel_path: str,
        ext: str,
        media_type: str,
        size_bytes: int,
        content_hash: str,
        *,
        root: str = "/nas/music",
        hash_mode: str = "full",
        hash_algo: str = "sha256",
        sample_bytes: int | None = None,
        audio_fingerprint: str | None = None,
        fpcalc_duration_sec: float | None = None,
    ) -> dict:
        return {
            "schema_version": 1,
            "scanned_at": "2026-11-22T12:00:00+00:00",
            "root": root,
            "relative_path": rel_path,
            "file_name": Path(rel_path).name,
            "extension": ext,
            "media_type": media_type,
            "size_bytes": size_bytes,
            "mtime_ns": 1_700_000_000_000_000_000,
            "mtime_iso": "2023-11-14T22:13:20+00:00",
            "hash_mode": hash_mode,
            "hash_algo": hash_algo,
            "sample_bytes": sample_bytes,
            "content_hash": content_hash,
            "audio_fingerprint": audio_fingerprint,
            "fpcalc_duration_sec": fpcalc_duration_sec,
            "fpcalc_status": "ok" if audio_fingerprint else "disabled",
            "fpcalc_error": None,
            "status": "ok",
            "error": None,
        }

    def test_exact_content_hash_duplicate_grouping(self) -> None:
        dup_hash = "a" * 64
        uniq_hash = "b" * 64
        fast3_hash = "c" * 64

        records = [
            self._make_record("Library/Song.flac", ".flac", "Audio", 30_000_000, dup_hash),
            self._make_record("Downloads/Song (1).flac", ".flac", "Audio", 30_000_000, dup_hash),
            self._make_record("Backup/Song_copy.flac", ".flac", "Audio", 30_000_000, dup_hash),
            self._make_record("Library/Unique.flac", ".flac", "Audio", 25_000_000, uniq_hash),
            self._make_record(
                "Movies/Clip.mkv", ".mkv", "Video", 500_000_000, fast3_hash, hash_mode="fast3", sample_bytes=65536
            ),
            self._make_record(
                "Movies/Clip (1).mkv", ".mkv", "Video", 500_000_000, fast3_hash, hash_mode="fast3", sample_bytes=65536
            ),
        ]

        report = dedupe_mod.build_report(records, error_records=[], raw_lines=len(records))
        summary = report["summary"]

        self.assertTrue(report["dry_run"])
        self.assertEqual(report["files_modified"], 0)
        self.assertEqual(report["files_deleted"], 0)
        self.assertEqual(summary["unique_ok_files"], 6)
        self.assertEqual(summary["exact_duplicate_groups"], 2)
        self.assertEqual(summary["exact_duplicate_losers"], 3)
        self.assertEqual(summary["exact_reclaimable_bytes"], 500_000_000 + 2 * 30_000_000)

        groups_by_hash = {g["content_hash"]: g for g in report["exact_duplicate_groups"]}
        flac_grp = groups_by_hash[dup_hash]
        self.assertEqual(flac_grp["match_type"], "exact_content_hash")
        self.assertEqual(flac_grp["confidence"], "high")
        self.assertEqual(flac_grp["winner"]["relative_path"], "Library/Song.flac")
        self.assertEqual(
            {l["relative_path"] for l in flac_grp["losers"]},
            {"Downloads/Song (1).flac", "Backup/Song_copy.flac"},
        )

        mkv_grp = groups_by_hash[fast3_hash]
        self.assertEqual(mkv_grp["match_type"], "fast3_sample_hash")
        self.assertEqual(mkv_grp["confidence"], "medium_verify_full_hash")
        self.assertEqual(mkv_grp["winner"]["relative_path"], "Movies/Clip.mkv")

    def test_quality_ranking_winner_selection_flac_vs_mp3_and_bitrate_size(self) -> None:
        # 1. Cross-format: FLAC must beat high-bitrate MP3 and low-bitrate MP3
        flac = self._make_record(
            "Music/Track.flac",
            ".flac",
            "Audio",
            32_000_000,
            "h1",
            audio_fingerprint="FP_SHARED_01",
            fpcalc_duration_sec=240.0,
        )
        mp3_320 = self._make_record(
            "Music/Track_320.mp3",
            ".mp3",
            "Audio",
            9_600_000,
            "h2",
            audio_fingerprint="FP_SHARED_01",
            fpcalc_duration_sec=240.0,
        )
        mp3_128 = self._make_record(
            "Music/Track_128.mp3",
            ".mp3",
            "Audio",
            3_840_000,
            "h3",
            audio_fingerprint="FP_SHARED_01",
            fpcalc_duration_sec=240.0,
        )

        winner, losers = dedupe_mod.rank_group_members([mp3_128, mp3_320, flac])
        self.assertEqual(winner["relative_path"], "Music/Track.flac")
        self.assertEqual(
            [l["relative_path"] for l in losers],
            ["Music/Track_320.mp3", "Music/Track_128.mp3"],
        )
        self.assertGreater(winner["quality_score"], losers[0]["quality_score"])
        self.assertGreater(losers[0]["quality_score"], losers[1]["quality_score"])

        # 2. Same format without duration: larger size wins over smaller size
        mp3_big = self._make_record("a/big.mp3", ".mp3", "Audio", 12_000_000, "h4")
        mp3_small = self._make_record("a/small.mp3", ".mp3", "Audio", 4_000_000, "h5")
        w2, l2 = dedupe_mod.rank_group_members([mp3_small, mp3_big])
        self.assertEqual(w2["relative_path"], "a/big.mp3")
        self.assertEqual(l2[0]["relative_path"], "a/small.mp3")

        # 3. Same format with duration: higher bitrate/size wins
        mp3_high = self._make_record("b/hi.mp3", ".mp3", "Audio", 8_000_000, "h6", fpcalc_duration_sec=200.0)
        mp3_low = self._make_record("b/lo.mp3", ".mp3", "Audio", 3_200_000, "h7", fpcalc_duration_sec=200.0)
        w3, l3 = dedupe_mod.rank_group_members([mp3_low, mp3_high])
        self.assertEqual(w3["relative_path"], "b/hi.mp3")
        self.assertEqual(l3[0]["relative_path"], "b/lo.mp3")

    def test_json_markdown_report_and_zero_physical_file_deletion(self) -> None:
        media_root = self.tmp_path / "nas_live"
        (media_root / "Clean").mkdir(parents=True)
        (media_root / "Dupes").mkdir(parents=True)

        payload_exact = b"identical-lossless-audio-stream-" * 2000
        f_keep = media_root / "Clean" / "Anthem.flac"
        f_drop = media_root / "Dupes" / "Anthem (1).flac"
        f_uniq = media_root / "Clean" / "Solo.mp3"
        f_keep.write_bytes(payload_exact)
        f_drop.write_bytes(payload_exact)
        f_uniq.write_bytes(b"unique-mp3-stream-" * 500)

        before_files = _snapshot_tree(media_root)

        manifest_path = self.tmp_path / "scan.jsonl"
        scan_rc = scan_mod.main([
            "--root", str(media_root),
            "--output", str(manifest_path),
            "--hash-mode", "full",
            "--hash-algo", "sha256",
            "--fpcalc", "off",
        ])
        self.assertEqual(scan_rc, 0)

        # Append a cross-format fingerprint pair + an error record to a second manifest to test multi-manifest + markdown
        manifest_extra = self.tmp_path / "scan_extra.jsonl"
        extra_lines = [
            json.dumps(
                self._make_record(
                    "HQ/Ballad.flac",
                    ".flac",
                    "Audio",
                    20_000_000,
                    "hash_flac_ballad",
                    root=str(media_root),
                    audio_fingerprint="FP_BALLAD_999",
                    fpcalc_duration_sec=180.0,
                )
            ),
            json.dumps(
                self._make_record(
                    "LQ/Ballad.mp3",
                    ".mp3",
                    "Audio",
                    4_000_000,
                    "hash_mp3_ballad",
                    root=str(media_root),
                    audio_fingerprint="FP_BALLAD_999",
                    fpcalc_duration_sec=180.0,
                )
            ),
            json.dumps({"relative_path": "Bad/corrupt.flac", "status": "error", "error": "permission denied"}),
        ]
        manifest_extra.write_text("\n".join(extra_lines) + "\n", encoding="utf-8")

        out_json = self.tmp_path / "reports" / "dryrun.json"
        out_md = self.tmp_path / "reports" / "dryrun.md"

        dedupe_rc = dedupe_mod.main([
            "--manifest", str(manifest_path),
            "--manifest", str(manifest_extra),
            "--out-json", str(out_json),
            "--out-md", str(out_md),
            "--top", "10",
        ])
        self.assertEqual(dedupe_rc, 0)

        # Verify JSON report contents
        self.assertTrue(out_json.is_file())
        report = json.loads(out_json.read_text(encoding="utf-8"))
        self.assertTrue(report["dry_run"])
        self.assertEqual(report["files_modified"], 0)
        self.assertEqual(report["files_deleted"], 0)
        self.assertEqual(report["summary"]["unique_ok_files"], 5)
        self.assertEqual(report["summary"]["error_records"], 1)
        self.assertEqual(report["summary"]["exact_duplicate_groups"], 1)
        self.assertEqual(report["summary"]["exact_duplicate_losers"], 1)
        self.assertEqual(report["summary"]["exact_reclaimable_bytes"], len(payload_exact))
        self.assertEqual(report["summary"]["fingerprint_cross_format_groups"], 1)
        self.assertEqual(
            report["fingerprint_duplicate_groups"][0]["winner"]["relative_path"],
            "HQ/Ballad.flac",
        )
        self.assertEqual(
            report["fingerprint_duplicate_groups"][0]["losers"][0]["relative_path"],
            "LQ/Ballad.mp3",
        )

        # Verify Markdown report contents
        self.assertTrue(out_md.is_file())
        md = out_md.read_text(encoding="utf-8")
        self.assertIn("# NAS Migration Phase 1 — Dry-Run Dedupe & Quality-Ranking Report", md)
        self.assertIn("SAFE DRY-RUN ONLY", md)
        self.assertIn("**KEEP**: `Clean/Anthem.flac`", md)
        self.assertIn("**DROP (dry-run)**: `Dupes/Anthem (1).flac`", md)
        self.assertIn("**KEEP**: `HQ/Ballad.flac`", md)
        self.assertIn("**DROP (dry-run)**: `LQ/Ballad.mp3`", md)
        self.assertIn("Bad/corrupt.flac", md)

        # Critical invariant: ZERO physical files deleted or modified
        after_files = _snapshot_tree(media_root)
        self.assertEqual(before_files, after_files)
        self.assertTrue(f_keep.exists())
        self.assertTrue(f_drop.exists())
        self.assertTrue(f_uniq.exists())


if __name__ == "__main__":
    unittest.main()
