#!/usr/bin/env python3
"""
Automated line coverage gate for WebMusic v2 decoupled media backend logic.

Parses the latest Cobertura `coverage.cobertura.xml` produced by:
    dotnet test backend.Tests/WebMusic.Backend.Tests.csproj --collect:"XPlat Code Coverage"

Computes line coverage per v2 class (aggregating compiler-generated async state
machines and closure nested types while deduplicating by file + line number) and
exits non-zero if aggregate coverage < --min-line (default 85.0%) or any single
class < --min-class-line (default 75.0%).
"""

from __future__ import annotations

import argparse
import glob
import json
import os
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Dict, List, Optional, Tuple

V2_TARGET_CLASSES: List[str] = [
    "MediaItemReconciliationService",
    "MediaAutoTaggingService",
    "MediaCatalogService",
    "VirtualCollectionService",
    "MediaReplicaSelectorService",
    "MediaCatalogController",
    "TaxonomyController",
    "VirtualCollectionsController",
]


def find_latest_cobertura_xml(search_roots: List[Path]) -> Optional[Path]:
    candidates: List[Path] = []
    for root in search_roots:
        if not root.exists():
            continue
        for match in root.rglob("coverage.cobertura.xml"):
            if match.is_file():
                candidates.append(match)
    if not candidates:
        return None
    candidates.sort(key=lambda p: p.stat().st_mtime, reverse=True)
    return candidates[0]


def match_target_class(class_name: str, target: str) -> bool:
    """Match exact class or its compiler-generated / nested types (e.g. Foo/<Bar>d__1)."""
    suffix = f".{target}"
    nested = f".{target}/"
    return (
        class_name == target
        or class_name.startswith(f"{target}/")
        or class_name.endswith(suffix)
        or nested in class_name
    )


def compute_v2_coverage(cobertura_path: Path, targets: List[str]) -> Dict[str, Dict[str, object]]:
    tree = ET.parse(cobertura_path)
    root = tree.getroot()

    # For each target class, track unique (filename, line_number) -> max hits
    line_hits_by_target: Dict[str, Dict[Tuple[str, int], int]] = {t: {} for t in targets}

    for pkg in root.findall(".//packages/package"):
        pkg_name = pkg.attrib.get("name", "")
        # Only inspect the backend assembly (ignore test assembly if present)
        if pkg_name.endswith(".Tests"):
            continue

        for cls in pkg.findall(".//classes/class"):
            cls_name = cls.attrib.get("name", "")
            filename = cls.attrib.get("filename", "")

            matched_target: Optional[str] = None
            for target in targets:
                if match_target_class(cls_name, target):
                    matched_target = target
                    break

            if matched_target is None:
                continue

            line_map = line_hits_by_target[matched_target]
            for line in cls.findall("./lines/line"):
                num_str = line.attrib.get("number")
                hits_str = line.attrib.get("hits", "0")
                if num_str is None:
                    continue
                key = (filename, int(num_str))
                hits = int(hits_str)
                if key not in line_map or hits > line_map[key]:
                    line_map[key] = hits

    results: Dict[str, Dict[str, object]] = {}
    for target in targets:
        line_map = line_hits_by_target[target]
        total = len(line_map)
        covered = sum(1 for h in line_map.values() if h > 0)
        pct = (covered / total * 100.0) if total > 0 else 0.0
        uncovered_lines = sorted(
            line_num for (_, line_num), hits in line_map.items() if hits == 0
        )
        results[target] = {
            "covered": covered,
            "total": total,
            "line_rate_pct": round(pct, 2),
            "uncovered_lines": uncovered_lines,
        }
    return results


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Verify line coverage gate for WebMusic v2 backend services & controllers."
    )
    parser.add_argument(
        "--coverage-file",
        type=Path,
        default=None,
        help="Explicit path to coverage.cobertura.xml (defaults to latest under backend.Tests/TestResults).",
    )
    parser.add_argument(
        "--min-line",
        type=float,
        default=85.0,
        help="Minimum aggregate line coverage percentage across all v2 classes (default: 85.0).",
    )
    parser.add_argument(
        "--min-class-line",
        type=float,
        default=75.0,
        help="Minimum line coverage percentage for each individual v2 class (default: 75.0).",
    )
    parser.add_argument(
        "--show-uncovered",
        action="store_true",
        help="Print uncovered line numbers per class for debugging.",
    )
    parser.add_argument(
        "--json",
        action="store_true",
        dest="as_json",
        help="Also emit machine-readable JSON summary.",
    )
    args = parser.parse_args()

    repo_root = Path(__file__).resolve().parents[2]
    if args.coverage_file is not None:
        cobertura_path = args.coverage_file
        if not cobertura_path.exists():
            print(f"ERROR: Coverage file not found: {cobertura_path}", file=sys.stderr)
            return 2
    else:
        cobertura_path = find_latest_cobertura_xml(
            [
                repo_root / "backend.Tests" / "TestResults",
                Path.cwd() / "backend.Tests" / "TestResults",
                Path.cwd() / "TestResults",
            ]
        )
        if cobertura_path is None:
            print(
                "ERROR: No coverage.cobertura.xml found. Run:\n"
                '  dotnet test backend.Tests/WebMusic.Backend.Tests.csproj --collect:"XPlat Code Coverage"',
                file=sys.stderr,
            )
            return 2

    per_class = compute_v2_coverage(cobertura_path, V2_TARGET_CLASSES)

    total_covered = sum(int(v["covered"]) for v in per_class.values())
    total_lines = sum(int(v["total"]) for v in per_class.values())
    aggregate_pct = (total_covered / total_lines * 100.0) if total_lines > 0 else 0.0

    print(f"Coverage file: {cobertura_path}")
    print(f"Thresholds: aggregate >= {args.min_line:.1f}%, per-class >= {args.min_class_line:.1f}%\n")

    header = f"{'Class':<34} {'Covered':>8} {'Total':>8} {'Line %':>9}  {'Status'}"
    print(header)
    print("-" * len(header))

    failed_classes: List[str] = []
    for target in V2_TARGET_CLASSES:
        stats = per_class[target]
        covered = int(stats["covered"])
        total = int(stats["total"])
        pct = float(stats["line_rate_pct"])
        if total == 0 or pct < args.min_class_line:
            status = "FAIL"
            failed_classes.append(f"{target} ({pct:.2f}% < {args.min_class_line:.1f}%)")
        else:
            status = "PASS"
        print(f"{target:<34} {covered:>8} {total:>8} {pct:>8.2f}%  {status}")
        if args.show_uncovered and stats["uncovered_lines"]:
            unc = ", ".join(str(n) for n in stats["uncovered_lines"][:40])
            suffix = " ..." if len(stats["uncovered_lines"]) > 40 else ""
            print(f"    uncovered lines: {unc}{suffix}")

    print("-" * len(header))
    agg_ok = total_lines > 0 and aggregate_pct >= args.min_line
    agg_status = "PASS" if agg_ok else "FAIL"
    print(f"{'AGGREGATE (v2)':<34} {total_covered:>8} {total_lines:>8} {aggregate_pct:>8.2f}%  {agg_status}\n")

    passed = agg_ok and len(failed_classes) == 0

    if args.as_json:
        payload = {
            "coverage_file": str(cobertura_path),
            "min_line": args.min_line,
            "min_class_line": args.min_class_line,
            "aggregate_covered": total_covered,
            "aggregate_total": total_lines,
            "aggregate_line_pct": round(aggregate_pct, 2),
            "passed": passed,
            "classes": {
                k: {
                    "covered": v["covered"],
                    "total": v["total"],
                    "line_pct": v["line_rate_pct"],
                }
                for k, v in per_class.items()
            },
        }
        print(json.dumps(payload, indent=2))

    if not passed:
        if not agg_ok:
            print(
                f"GATE FAILED: Aggregate v2 line coverage {aggregate_pct:.2f}% is below {args.min_line:.1f}%.",
                file=sys.stderr,
            )
        if failed_classes:
            print(
                "GATE FAILED: Classes below minimum threshold: " + ", ".join(failed_classes),
                file=sys.stderr,
            )
        return 1

    print("GATE PASSED: All v2 coverage thresholds satisfied.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
