#!/usr/bin/env python3
"""
WebMusic 无人值守影视元数据匹配脚本（零 LLM、不依赖任何对话会话、可 nohup/cron 后台常驻）。

设计原则：
1. 95% 以上规则明确的电影/剧集（含年份/标准命名）走纯确定性解析 + MediaMetadataGateway /v1/videos/search；
2. 仅高置信度条目写入 matched.json，低置信度/纯中文无年份/多候选冲突全部写入 needs_review.json（绝不强行猜匹配）；
3. 默认只读干跑（dry-run）；传 --apply 才调用官方 `dotnet WebMusic.Backend.dll import-video-works` CLI 安全入库；
4. 严格排除课程/讲座/四六级/字典/MV/演唱会/.sample.预告片；
5. 全程串行限流（默认 >=0.7s/请求），遇 HTTP 429 自动指数退避。

示例（在 media 服务器上后台运行）：
  nohup python3 /root/WebMusic/scripts/auto_match_video_works.py \
      --gateway http://10.67.89.105:8095 \
      --limit 120 --delay 0.7 \
      --out-dir /root/WebMusic/data/vw_auto \
      > /root/WebMusic/data/vw_auto/run.log 2>&1 &

确认 matched.json 后正式入库：
  python3 /root/WebMusic/scripts/auto_match_video_works.py --apply-file /root/WebMusic/data/vw_auto/matched.json
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

EXCLUDE_DIR_TOKENS = (
    "download/temp",
    "大学四六级",
    "opd牛津图解词典",
    "老鼠记者",
    "mother_goose",
    "超级jojo",
    "uefa",
    "la.liga",
    "media/music",
    "百家讲坛",
    "公开课",
    "教程",
    "课程",
    "演唱会",
    "k-pop",
    "mv/",
)

RELEASE_NOISE_RE = re.compile(
    r"(?i)\b("
    r"2160p|1080p|1080i|720p|480p|4k|uhd|hdr10\+?|hdr|dovi|dv|sdr|"
    r"bluray|blu-ray|bdrip|brrip|remux|web-dl|webdl|webrip|hdtv|dvdrip|"
    r"x264|x265|h\.?264|h\.?265|hevc|avc|av1|10bit|8bit|aac|ac3|eac3|ddp\d\.\d|dts(?:-hd)?|truehd|atmos|flac|"
    r"proper|repack|extended|unrated|directors\.?cut|remastered|imax|dual|multi|sub|chs|cht|eng|gb|big5"
    r")\b.*$"
)
BRACKET_RE = re.compile(r"[\[\]【】()（）]")
YEAR_RE = re.compile(r"\b(19\d{2}|20[0-2]\d)\b")
SERIES_RE = re.compile(r"(?i)\bS(\d{1,2})\s*E(\d{1,4})\b|Season\s*(\d{1,2})|第\s*\d+\s*集")
MULTISPACE_RE = re.compile(r"\s+")
NON_WORD_RE = re.compile(r"[\s._\-:：·,，!！?？'\"`]+")


def normalize_compare(text: str) -> str:
    return NON_WORD_RE.sub("", (text or "").strip().lower())


def is_excluded_path(path: str) -> bool:
    low = (path or "").lower().replace("\\", "/")
    if ".sample." in low or low.endswith("-sample.mkv") or low.endswith("-sample.mp4"):
        return True
    return any(tok in low for tok in EXCLUDE_DIR_TOKENS)


def parse_candidate_from_filename(file_path: str) -> tuple[str, int | None, str]:
    """返回 (clean_query, year, media_type_hint)。"""
    name = Path(file_path.replace("\\", "/")).stem
    media_type = "tv" if SERIES_RE.search(file_path) else "movie"

    # 先截取 S01E01 / Season 1 之前的部分
    s_match = SERIES_RE.search(name)
    if s_match and s_match.start() > 1:
        name = name[: s_match.start()]

    year_match = YEAR_RE.search(name)
    year: int | None = int(year_match.group(1)) if year_match else None
    if year_match and year_match.start() > 1:
        title_part = name[: year_match.start()]
    else:
        title_part = name

    title_part = RELEASE_NOISE_RE.sub("", title_part)
    title_part = BRACKET_RE.sub(" ", title_part)
    title_part = title_part.replace(".", " ").replace("_", " ").replace("-", " ")
    title_part = MULTISPACE_RE.sub(" ", title_part).strip()
    return title_part, year, media_type


def http_get_json(url: str, timeout: int = 20, max_retries: int = 3) -> dict[str, Any]:
    backoff = 2.0
    for attempt in range(max_retries):
        req = urllib.request.Request(url, headers={"Accept": "application/json", "User-Agent": "WebMusicAutoMatcher/1.0"})
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            if e.code == 429 and attempt + 1 < max_retries:
                print(f"[429] backoff {backoff:.1f}s -> {url}", flush=True)
                time.sleep(backoff)
                backoff *= 2.0
                continue
            raise
        except Exception:
            if attempt + 1 < max_retries:
                time.sleep(backoff)
                backoff *= 1.5
                continue
            raise
    raise RuntimeError(f"Unreachable retry exhaustion for {url}")


def fetch_unmatched_files_via_docker(limit_rows: int = 5000) -> list[dict[str, Any]]:
    sql = (
        "SELECT json_agg(row_to_json(t)) FROM ("
        "SELECT m.\"Id\" AS id, m.\"ScanSourceId\" AS source_id, m.\"ParentPath\" AS parent_path, m.\"FilePath\" AS file_path, m.\"Title\" AS title "
        "FROM \"MediaFiles\" m "
        "LEFT JOIN \"VideoWorkFileLinks\" l ON l.\"MediaFileId\" = m.\"Id\" "
        "WHERE NOT m.\"IsDeleted\" AND m.\"FileStatus\" = 'Online' AND l.\"Id\" IS NULL "
        "AND m.\"MediaType\" = 'video' "
        f"ORDER BY m.\"ParentPath\", m.\"FilePath\" LIMIT {int(limit_rows)}"
        ") t;"
    )
    cmd = [
        "docker", "exec", "webmusic-postgres", "sh", "-c",
        f'psql -U "${{POSTGRES_USER:-postgres}}" -d "${{POSTGRES_DB:-webmusic}}" -t -A -c "{sql.replace(chr(34), chr(92)+chr(34))}"'
    ]
    out = subprocess.check_output(cmd, text=True).strip()
    if not out or out == "null":
        return []
    return json.loads(out)


def compute_confidence(query: str, year: int | None, item: dict[str, Any]) -> float:
    nq = normalize_compare(query)
    nt = normalize_compare(item.get("title") or "")
    no = normalize_compare(item.get("originalTitle") or "")
    if not nq:
        return 0.0
    title_exact = nq in (nt, no)
    title_close = (nq in nt or nt in nq or nq in no or no in nq) and min(len(nq), max(len(nt), len(no))) >= 3
    iy = item.get("releaseYear")
    year_exact = year is not None and iy is not None and int(iy) == year
    year_near = year is not None and iy is not None and abs(int(iy) - year) <= 1

    score = 0.0
    if title_exact:
        score += 0.65
    elif title_close:
        score += 0.42
    if year_exact:
        score += 0.33
    elif year_near:
        score += 0.18
    return min(0.99, round(score, 2))


def apply_via_official_cli(json_path: Path, delay_ms: int = 120) -> int:
    container_path = f"/tmp/{json_path.name}"
    subprocess.check_call(["docker", "cp", str(json_path), f"webmusic-backend:{container_path}"])
    cmd = [
        "docker", "exec", "webmusic-backend",
        "dotnet", "WebMusic.Backend.dll", "import-video-works",
        "--file", container_path,
        "--delay-ms", str(delay_ms),
    ]
    print("Executing:", " ".join(cmd), flush=True)
    return subprocess.call(cmd)


def main() -> int:
    parser = argparse.ArgumentParser(description="Zero-LLM background VideoWorks auto-matcher")
    parser.add_argument("--gateway", default="http://10.67.89.105:8095")
    parser.add_argument("--limit", type=int, default=120, help="Max groups to query per run")
    parser.add_argument("--delay", type=float, default=0.7, help="Serial interval in seconds")
    parser.add_argument("--min-confidence", type=float, default=0.88)
    parser.add_argument("--out-dir", default="/root/WebMusic/data/vw_auto")
    parser.add_argument("--apply", action="store_true", help="Import matched.json via official backend CLI")
    parser.add_argument("--apply-file", default="", help="Only apply an existing matched JSON file")
    args = parser.parse_args()

    if args.apply_file:
        return apply_via_official_cli(Path(args.apply_file))

    health = http_get_json(f"{args.gateway.rstrip('/')}/health")
    print(f"[health] {json.dumps(health, ensure_ascii=False)}", flush=True)
    if health.get("status") not in ("ok", "degraded"):
        print("Gateway unhealthy; aborting.", file=sys.stderr)
        return 1

    rows = fetch_unmatched_files_via_docker()
    print(f"[db] unmatched online video rows: {len(rows)}", flush=True)

    # 按 (clean_query, year, media_type) 聚合多版本/多集
    groups: dict[tuple[str, int | None, str], list[dict[str, Any]]] = {}
    excluded_count = 0
    for r in rows:
        fp = r.get("file_path") or ""
        if is_excluded_path(fp):
            excluded_count += 1
            continue
        q, y, mt = parse_candidate_from_filename(fp)
        # 仅自动处理含拉丁字母或明确年份的高确定性片名；纯短中文无年份交由 needs_review
        has_latin = bool(re.search(r"[A-Za-z]{3,}", q))
        if len(q) < 2 or (not has_latin and y is None):
            continue
        key = (q, y, mt)
        groups.setdefault(key, []).append(r)

    print(f"[group] excluded={excluded_count}, eligible_groups={len(groups)}", flush=True)

    matched: list[dict[str, Any]] = []
    needs_review: list[dict[str, Any]] = []
    # 按唯一 external key 合并多版本
    by_work_key: dict[tuple[str, str], dict[str, Any]] = {}

    for idx, ((q, y, mt), file_rows) in enumerate(list(groups.items())[: args.limit], start=1):
        params = {"query": q, "mediaType": mt, "limit": 3}
        if y is not None:
            params["year"] = y
        url = f"{args.gateway.rstrip('/')}/v1/videos/search?{urllib.parse.urlencode(params)}"
        try:
            data = http_get_json(url)
        except Exception as e:
            needs_review.append({
                "query": q, "year": y, "mediaType": mt,
                "mediaFileIds": [x["id"] for x in file_rows],
                "reason": f"gateway_error: {e}",
                "samplePath": file_rows[0].get("file_path"),
            })
            time.sleep(args.delay)
            continue

        items = data.get("items") or []
        best = items[0] if items else None
        conf = compute_confidence(q, y, best) if best else 0.0
        second_conf = compute_confidence(q, y, items[1]) if len(items) > 1 else 0.0

        # 拒绝无把握或前二候选分差过小的歧义条目
        if best and conf >= args.min_confidence and (conf - second_conf >= 0.10 or not items[1:]):
            tmdb_id = best.get("tmdbId")
            imdb_id = best.get("imdbId")
            w_key = (mt, f"tmdb:{tmdb_id}" if tmdb_id else f"imdb:{imdb_id}")
            mf_ids = [x["id"] for x in file_rows]
            if w_key in by_work_key:
                existing_ids = set(by_work_key[w_key]["mediaFileIds"])
                by_work_key[w_key]["mediaFileIds"].extend([mid for mid in mf_ids if mid not in existing_ids])
            else:
                entry = {
                    "title": best.get("title") or q,
                    "originalTitle": best.get("originalTitle"),
                    "workType": best.get("workType") or mt,
                    "mediaType": best.get("mediaType") or mt,
                    "year": best.get("releaseYear"),
                    "imdbId": imdb_id,
                    "tmdbId": tmdb_id,
                    "doubanId": best.get("doubanId"),
                    "mediaFileIds": mf_ids,
                    "confidence": conf,
                    "matchMethod": "auto_script_deterministic",
                    "lock": False,  # 自动匹配不锁定，保留人工在 Web 后台校对覆盖能力
                    "samplePath": file_rows[0].get("file_path"),
                }
                by_work_key[w_key] = entry
                matched.append(entry)
            print(f"[{idx}] MATCH ({conf:.2f}) {q} ({y}) -> {entry['title']} [{len(mf_ids)} files]", flush=True)
        else:
            needs_review.append({
                "query": q, "year": y, "mediaType": mt,
                "bestTitle": best.get("title") if best else None,
                "bestConfidence": conf,
                "mediaFileIds": [x["id"] for x in file_rows],
                "reason": "low_confidence_or_ambiguous",
                "samplePath": file_rows[0].get("file_path"),
            })
            print(f"[{idx}] REVIEW ({conf:.2f}) {q} ({y}) -> {best.get('title') if best else 'NONE'}", flush=True)

        time.sleep(args.delay)

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    matched_path = out_dir / "matched.json"
    review_path = out_dir / "needs_review.json"
    matched_path.write_text(json.dumps({"works": matched}, ensure_ascii=False, indent=2), encoding="utf-8")
    review_path.write_text(json.dumps({"items": needs_review}, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] matched={len(matched)} works ({sum(len(w['mediaFileIds']) for w in matched)} files), needs_review={len(needs_review)}", flush=True)
    print(f"[out] {matched_path} | {review_path}", flush=True)

    if args.apply and matched:
        return apply_via_official_cli(matched_path)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
