#!/usr/bin/env python3
"""
WebMusic 无人值守影视元数据匹配脚本（零 LLM、不依赖任何对话会话、可 nohup/cron 后台常驻）。

设计原则：
1. 95% 以上规则明确的电影/剧集（含年份/标准命名/中英双语命名）走纯确定性解析 + MediaMetadataGateway /v1/videos/search；
2. 候选打分严格校验 mediaType 一致性，且要求 tmdbId/imdbId 至少存在其一才允许入 matched 合并；
3. 仅高置信度条目写入 matched.json（默认 lock=False 保留人工后台覆写能力），低置信度/多候选冲突全部写入 needs_review.json；
4. 默认只读干跑（dry-run）；传 --apply 或 --apply-file 才调用官方 `dotnet WebMusic.Backend.dll import-video-works` CLI 安全入库；
5. 排除课程/MV/演唱会/K-pop/体育录像/.sample./回收站，不排除《熊出没》等正常儿童动画；个人或敏感目录排除词可通过 --exclude-file 外部加载；
6. 支持 --ignore-file 跳过历史 needs_review，支持 --path-prefix 指定目录分批执行，全程串行限流 + 429 指数退避。
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

# 通用非影视排除词（仅包含系统回收站、样本、课程、音乐现场/MV、体育赛事）；
# 个人目录或敏感短片排除词请通过 --exclude-file 从本机私有文件加载，勿写入公开脚本源码。
# 保留《熊出没》《超级JOJO》等正常儿童动画与动画电影。
EXCLUDE_DIR_TOKENS = (
    "#recycle/",
    "@eadir/",
    "/sample/",
    "公开课",
    "教程",
    "课程",
    "精读课",
    "全程班",
    "冲刺班",
    "media/music",
    "演唱会",
    "巡回演唱",
    "k-pop",
    "mv/",
    "-ptermv",
    "gayo.daejeon",
    "entertainment.awards",
    "unplugged",
    "uefa",
    "la.liga",
    "premier.league",
    "champions.league",
)

GENERIC_PARENT_DIRS = {
    "",
    ".",
    "default",
    "movie",
    "movies",
    "hot",
    "tv",
    "series",
    "video",
    "videos",
    "ptfolder",
    "ptmove",
    "sharedata",
    "chd",
    "hhanclub",
    "mteam",
    "pter",
    "ourbits",
    "剧集",
    "电影",
    "儿童",
    "animation movies",
}

NOISY_SHORT_QUERIES = {
    "sample",
    "trailer",
    "bonus",
    "extra",
    "extras",
    "video",
    "movie",
    "part1",
    "part2",
    "disc1",
    "disc2",
    "cd1",
    "cd2",
    "test",
    "clip",
    "intro",
    "outro",
    "preview",
    "making",
    "featurette",
    "interview",
    "interviews",
}

RELEASE_NOISE_RE = re.compile(
    r"(?i)(?:^|[\s._\-\[\(])("
    r"2160p|1080p|1080i|720p|480p|4k|uhd|hdr10\+?|hdr|dovi|dv|sdr|"
    r"bluray|blu-ray|bdrip|brrip|remux|web-dl|webdl|webrip|hdtv|dvdrip|hq|"
    r"x264|x265|h\.?264|h\.?265|hevc|avc|av1|10bit|8bit|aac\d*(?:\.\d)?|ac3|eac3|ddp\.?\d\.\d|dd\.?\d\.\d|dts(?:-hd)?|truehd|atmos|flac|2audio|"
    r"proper|repack|extended|unrated|directors\.?cut|remastered|imax|dual|multi|complete|"
    r"chinese\.?voice|mandarin|cantonese|"
    r"sub|chs|cht|eng|gb|big5|v2|"
    r"nf|iq|max|viu|crave|hamivideo|friday|catchplay|myvideo|crunchyroll|amzn|dsnp|atvp"
    r")(?=$|[\s._\-\]\)]).*$"
)

# 同时支持 S01E01 / S01 / Season 1 / E01 / 第X集
SERIES_RE = re.compile(
    r"(?i)(?:^|[\s._\-\[\(])("
    r"S\d{1,2}\s*E\d{1,4}"
    r"|S\d{1,2}(?=$|[\s._\-\]\)])"
    r"|Season\s*\d{1,2}"
    r"|EP?\d{1,4}(?=$|[\s._\-\]\)])"
    r"|第\s*\d+\s*[集季话期]"
    r")"
)

YEAR_RE = re.compile(r"(?<!\d)(19\d{2}|20[0-2]\d)(?![piPI\d])")
BRACKET_RE = re.compile(r"[\[\]【】()（）]")
EDITION_NOISE_RE = re.compile(
    r"(?i)(?:[-_.\s]*(?:重制版|国语版|粤语版|未删减版|完整版|导演剪辑版|中英文字幕|中英字幕|外挂字幕|双语字幕|全集|完结|￡.*$))"
)
TRAILING_EP_RANGE_RE = re.compile(r"\s+\d{1,3}\s*[-–—]{1,2}\s*\d{1,3}\s*$")
BROADCASTER_PREFIX_RE = re.compile(r"(?i)^(?:bbc|nhk|cctv\d*|tvb|discovery|natgeo)[\s._\-]+")
MULTISPACE_RE = re.compile(r"\s+")
NON_WORD_RE = re.compile(r"[\s._\-:：·,，!！?？'\"`~～/\\]+")
CJK_RE = re.compile(r"[\u4e00-\u9fff]")
LATIN_WORD_RE = re.compile(r"[A-Za-z]{2,}")
LATIN_3_RE = re.compile(r"[A-Za-z]{3,}")
PURE_DIGITS_RE = re.compile(r"^\d+$")


def normalize_compare(text: str) -> str:
    return NON_WORD_RE.sub("", (text or "").strip().lower())


def normalize_media_type(value: str | None) -> str:
    low = (value or "").strip().lower()
    if low in ("movie", "film"):
        return "movie"
    if low in ("tv", "series", "show", "anime", "tv_series", "tvseries"):
        return "tv"
    return low


def load_exclude_tokens(exclude_files: list[str]) -> tuple[str, ...]:
    tokens: list[str] = list(EXCLUDE_DIR_TOKENS)
    seen: set[str] = set(tokens)
    for path_str in exclude_files:
        if not path_str:
            continue
        p = Path(path_str)
        if not p.exists():
            print(f"[warn] exclude file not found: {p}", file=sys.stderr)
            continue
        for raw_line in p.read_text(encoding="utf-8").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("#"):
                continue
            tok = line.lower().replace("\\", "/")
            if tok and tok not in seen:
                seen.add(tok)
                tokens.append(tok)
    return tuple(tokens)


def is_excluded_path(path: str, exclude_tokens: tuple[str, ...] = EXCLUDE_DIR_TOKENS) -> bool:
    low = (path or "").lower().replace("\\", "/")
    if (
        ".sample." in low
        or "-sample." in low
        or "_sample." in low
        or low.endswith("sample.mkv")
        or low.endswith("sample.mp4")
    ):
        return True
    return any(tok in low for tok in exclude_tokens)


def is_non_noisy_query(query: str) -> bool:
    norm = normalize_compare(query)
    if not norm or norm in NOISY_SHORT_QUERIES or PURE_DIGITS_RE.match(norm):
        return False
    has_cjk = bool(CJK_RE.search(norm))
    if has_cjk:
        return len(norm) >= 2
    # 纯拉丁字母至少 4 个有效字符（避免 "Up"/"It"/"Her" 等超短词在仅靠年份时误判）
    return len(norm) >= 4


def _clean_title_segment(raw: str) -> tuple[str, int | None]:
    """从单个名称段（文件名 stem 或父目录名）提取清洗后的标题文本与年份。"""
    text = (raw or "").strip()
    if not text:
        return "", None

    # 1) 在截断 S01/S01E01 之前先提取年份，避免 S01.2024 的年份被裁掉
    years = [int(m.group(1)) for m in YEAR_RE.finditer(text)]
    year: int | None = years[0] if years else None

    # 2) 先截断 S01 / S01E01 / Season 1 之后的部分
    s_match = SERIES_RE.search(text)
    if s_match and s_match.start() > 1:
        text = text[: s_match.start()]

    # 3) 若年份仍在剩余标题中，截取年份之前的部分
    y_match = YEAR_RE.search(text)
    if y_match and y_match.start() > 1:
        text = text[: y_match.start()]

    # 4) 清理清晰度/编码/压制组/版次噪声
    text = EDITION_NOISE_RE.sub("", text)
    text = RELEASE_NOISE_RE.sub("", text)
    text = BRACKET_RE.sub(" ", text)
    text = text.replace(".", " ").replace("_", " ").replace("-", " ")
    text = TRAILING_EP_RANGE_RE.sub("", text)
    text = BROADCASTER_PREFIX_RE.sub("", text)
    text = MULTISPACE_RE.sub(" ", text).strip()
    return text, year


def split_bilingual_variants(text: str) -> list[str]:
    """
    若清洗后的标题同时包含中文段与英文段（如 '颜心记 Follow Your Heart'、'素媛 Hope'、
    '哪吒之魔童降世 Ne Zha'），拆分为 [中文段, 英文段] 优先分别检索并交叉打分。
    """
    cleaned = MULTISPACE_RE.sub(" ", (text or "").strip())
    if not cleaned:
        return []

    has_cjk = bool(CJK_RE.search(cleaned))
    has_latin = bool(LATIN_WORD_RE.search(cleaned))
    if not (has_cjk and has_latin):
        return [cleaned]

    # 按首段中文 + 后续英文拆（PT 最常见格式：<中文名>.<English.Title>）
    m_zh_en = re.match(r"^([^\x00-\x7f][\u4e00-\u9fff\d\s·：:《》\-]*?)\s+([A-Za-z][A-Za-z0-9\s'&:!\-]+)$", cleaned)
    if m_zh_en:
        zh = MULTISPACE_RE.sub(" ", m_zh_en.group(1)).strip()
        en = BROADCASTER_PREFIX_RE.sub("", MULTISPACE_RE.sub(" ", m_zh_en.group(2)).strip()).strip()
        if len(CJK_RE.findall(zh)) >= 2 and len(re.findall(r"[A-Za-z]", en)) >= 3:
            return [zh, en]

    # 反向格式：<English Title> <中文名>
    m_en_zh = re.match(r"^([A-Za-z][A-Za-z0-9\s'&:!\-]+?)\s+([^\x00-\x7f][\u4e00-\u9fff\d\s·：:《》\-]*)$", cleaned)
    if m_en_zh:
        en = BROADCASTER_PREFIX_RE.sub("", MULTISPACE_RE.sub(" ", m_en_zh.group(1)).strip()).strip()
        zh = MULTISPACE_RE.sub(" ", m_en_zh.group(2)).strip()
        if len(CJK_RE.findall(zh)) >= 2 and len(re.findall(r"[A-Za-z]", en)) >= 3:
            return [zh, en]

    return [cleaned]


def _dedupe_variants(variants: list[str]) -> list[str]:
    seen: set[str] = set()
    out: list[str] = []
    for v in variants:
        v = MULTISPACE_RE.sub(" ", (v or "").strip())
        nv = normalize_compare(v)
        if not nv or nv in seen or nv in NOISY_SHORT_QUERIES or PURE_DIGITS_RE.match(nv):
            continue
        seen.add(nv)
        out.append(v)
    return out


def parse_candidate_from_path(file_path: str, parent_path: str = "") -> tuple[str, list[str], int | None, str]:
    """
    结合文件名与直接父目录提取：
      (primary_query, all_variants, year, media_type_hint)
    - 文件名缺年份或仅含英文时，自动从有效父目录补齐中文名与年份；
    - 中文段优先排在 variants 首位，便于 TMDB zh-CN / 豆瓣精准命中。
    """
    norm_fp = (file_path or "").replace("\\", "/")
    p = Path(norm_fp)
    stem = p.stem
    parent_name = p.parent.name if str(p.parent) not in ("", ".") else ""
    if not parent_name and parent_path:
        parent_name = Path(parent_path.replace("\\", "/")).name

    # 检测剧集标识（同时看文件名与直接父目录）
    mt = "tv" if (SERIES_RE.search(stem) or SERIES_RE.search(parent_name)) else "movie"

    stem_clean, stem_year = _clean_title_segment(stem)
    stem_variants = split_bilingual_variants(stem_clean)

    parent_variants: list[str] = []
    parent_year: int | None = None
    parent_low = parent_name.strip().lower()
    is_usable_parent = (
        bool(parent_name)
        and parent_low not in GENERIC_PARENT_DIRS
        and "合集" not in parent_name
        and "全集" not in parent_name
        and "专题" not in parent_name
        and "pack" not in parent_low
        and not parent_name.startswith("🎬")
    )
    if is_usable_parent:
        parent_clean, parent_year = _clean_title_segment(parent_name)
        parent_variants = split_bilingual_variants(parent_clean)

    year = stem_year if stem_year is not None else parent_year

    # 决定是否合并父目录提供的标题变体：
    # 1) 文件名过短/纯编号（如 CD1 / 01 / E01），直接以父目录为主；
    # 2) 父目录与文件名共享年份或共享英文变体（如父目录是 `哪吒之魔童降世.Ne.Zha.2019...`，文件是 `Ne.Zha.2019...`），合并变体。
    combined: list[str] = []
    if not stem_variants or not is_non_noisy_query(stem_variants[0]):
        combined.extend(parent_variants)
        combined.extend(stem_variants)
    else:
        stem_norms = {normalize_compare(v) for v in stem_variants}
        parent_norms = {normalize_compare(v) for v in parent_variants}
        same_work_parent = bool(stem_norms & parent_norms) or (
            stem_year is not None and parent_year is not None and stem_year == parent_year
        )
        if same_work_parent:
            # 优先放中文变体，再放英文变体
            zh_first = [v for v in (parent_variants + stem_variants) if CJK_RE.search(v)]
            rest = [v for v in (stem_variants + parent_variants) if not CJK_RE.search(v)]
            combined.extend(zh_first)
            combined.extend(rest)
        else:
            combined.extend(stem_variants)

    variants = _dedupe_variants(combined)
    primary = variants[0] if variants else ""
    return primary, variants, year, mt


def http_get_json(url: str, timeout: int = 20, max_retries: int = 3) -> dict[str, Any]:
    backoff = 2.0
    for attempt in range(max_retries):
        req = urllib.request.Request(
            url,
            headers={"Accept": "application/json", "User-Agent": "WebMusicAutoMatcher/1.1"},
        )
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


def fetch_unmatched_files_via_docker(limit_rows: int = 0) -> list[dict[str, Any]]:
    limit_clause = f" LIMIT {int(limit_rows)}" if limit_rows and limit_rows > 0 else ""
    sql = (
        "SELECT json_agg(row_to_json(t)) FROM ("
        "SELECT m.\"Id\" AS id, m.\"ScanSourceId\" AS source_id, "
        "m.\"ParentPath\" AS parent_path, m.\"FilePath\" AS file_path, m.\"Title\" AS title "
        "FROM \"MediaFiles\" m "
        "LEFT JOIN \"VideoWorkFileLinks\" l ON l.\"MediaFileId\" = m.\"Id\" "
        "WHERE NOT m.\"IsDeleted\" AND m.\"FileStatus\" = 'Online' AND l.\"Id\" IS NULL "
        "AND m.\"MediaType\" = 'video' "
        f"ORDER BY m.\"ParentPath\", m.\"FilePath\"{limit_clause}"
        ") t;"
    )
    cmd = [
        "docker",
        "exec",
        "webmusic-postgres",
        "sh",
        "-c",
        f'psql -U "${{POSTGRES_USER:-postgres}}" -d "${{POSTGRES_DB:-webmusic}}" -t -A -c "{sql.replace(chr(34), chr(92) + chr(34))}"',
    ]
    out = subprocess.check_output(cmd, text=True).strip()
    if not out or out == "null":
        return []
    return json.loads(out)


def load_ignore_rules(ignore_files: list[str]) -> tuple[set[tuple[str, int | None, str]], set[str], set[int]]:
    ignore_keys: set[tuple[str, int | None, str]] = set()
    ignore_paths: set[str] = set()
    ignore_file_ids: set[int] = set()

    for path_str in ignore_files:
        if not path_str:
            continue
        p = Path(path_str)
        if not p.exists():
            print(f"[warn] ignore file not found: {p}", file=sys.stderr)
            continue
        payload = json.loads(p.read_text(encoding="utf-8"))
        entries = (
            payload.get("items")
            if isinstance(payload, dict) and isinstance(payload.get("items"), list)
            else payload.get("works")
            if isinstance(payload, dict) and isinstance(payload.get("works"), list)
            else payload
            if isinstance(payload, list)
            else []
        )
        for entry in entries:
            if not isinstance(entry, dict):
                continue
            q = entry.get("query") or entry.get("title")
            mt = normalize_media_type(entry.get("mediaType") or entry.get("workType") or "")
            y = entry.get("year")
            if q and mt:
                ignore_keys.add((normalize_compare(str(q)), int(y) if y is not None else None, mt))
            sp = entry.get("samplePath")
            if sp:
                ignore_paths.add(str(sp).replace("\\", "/"))
            for mid in entry.get("mediaFileIds") or []:
                try:
                    ignore_file_ids.add(int(mid))
                except (TypeError, ValueError):
                    pass

    return ignore_keys, ignore_paths, ignore_file_ids


def score_candidate(
    variants: list[str],
    year: int | None,
    expected_mt: str,
    item: dict[str, Any],
    same_type_count: int,
    same_type_exact_count: int,
) -> tuple[float, str, bool]:
    """
    返回 (confidence, match_method, is_title_exact)。
    强制校验 mediaType 一致性：不一致直接返回 0.0。
    """
    item_mt = normalize_media_type(item.get("mediaType") or item.get("workType"))
    if item_mt != expected_mt:
        return 0.0, "media_type_mismatch", False

    nt = normalize_compare(item.get("title") or "")
    no = normalize_compare(item.get("originalTitle") or "")
    norm_variants = [normalize_compare(v) for v in variants if normalize_compare(v)]
    if not norm_variants or (not nt and not no):
        return 0.0, "empty_title", False

    exact_variant: str | None = None
    title_close = False
    for nv in norm_variants:
        if len(nv) >= 2 and nv in (nt, no):
            exact_variant = nv
            break
    if exact_variant is None:
        for nv in norm_variants:
            for target in (nt, no):
                if not target:
                    continue
                if (nv in target or target in nv) and min(len(nv), len(target)) >= 4:
                    ratio = min(len(nv), len(target)) / max(len(nv), len(target))
                    if ratio >= 0.65:
                        title_close = True
                        break
            if title_close:
                break

    iy = item.get("releaseYear")
    year_exact = year is not None and iy is not None and int(iy) == year
    year_near = year is not None and iy is not None and abs(int(iy) - year) <= 1

    # 1) 标题精确命中 + 年份精确命中 -> 最高置信度
    if exact_variant is not None and year_exact:
        return 0.98, "auto_script_exact_year", True

    # 2) 无年份剧集：同 mediaType 精确标题命中、唯一精确命中（无同名冲突）、且标题非过短词
    if (
        exact_variant is not None
        and year is None
        and expected_mt == "tv"
        and same_type_exact_count == 1
        and (len(exact_variant) >= 5 or (bool(CJK_RE.search(exact_variant)) and len(exact_variant) >= 3))
    ):
        return 0.90, "auto_script_tv_exact_unique", True

    # 3) 唯一同类型候选 + 年份精确一致（用于英文文件名匹配华语/日韩原名条目，如 Ne Zha (2019) -> 哪吒之魔童降世）
    #    必须满足非短噪声 query（>=5 有效字符，或 >=2 个词且总长 >=4）
    primary_q = variants[0] if variants else ""
    primary_norm = normalize_compare(primary_q)
    primary_words = [w for w in primary_q.split() if len(w) >= 2]
    non_short_for_unique = is_non_noisy_query(primary_q) and (
        len(primary_norm) >= 5 or len(primary_words) >= 2
    )
    if year_exact and same_type_count == 1 and non_short_for_unique:
        return 0.90, "auto_script_unique_year", False

    # 常规分值计算（用于留档 needs_review 参考）
    score = 0.0
    if exact_variant is not None:
        score += 0.65
    elif title_close:
        score += 0.42
    if year_exact:
        score += 0.33
    elif year_near:
        score += 0.18
    return min(0.87, round(score, 2)), "auto_script_partial", exact_variant is not None


def select_best_candidate(
    variants: list[str],
    year: int | None,
    expected_mt: str,
    items: list[dict[str, Any]],
) -> tuple[dict[str, Any] | None, float, float, str, int]:
    """
    先严格过滤 mediaType 一致的候选，再对所有同类型候选打分排序。
    返回 (best_item, best_conf, second_conf, match_method, same_type_count)。
    """
    typed_items = [
        it for it in items if normalize_media_type(it.get("mediaType") or it.get("workType")) == expected_mt
    ]
    if not typed_items:
        return None, 0.0, 0.0, "no_matching_media_type", 0

    norm_variants = [normalize_compare(v) for v in variants if normalize_compare(v)]
    exact_count = 0
    for it in typed_items:
        nt = normalize_compare(it.get("title") or "")
        no = normalize_compare(it.get("originalTitle") or "")
        if any(len(nv) >= 2 and nv in (nt, no) for nv in norm_variants):
            exact_count += 1

    scored: list[tuple[float, float, dict[str, Any], str]] = []
    for it in typed_items:
        conf, method, _ = score_candidate(
            variants=variants,
            year=year,
            expected_mt=expected_mt,
            item=it,
            same_type_count=len(typed_items),
            same_type_exact_count=exact_count,
        )
        pop = float(it.get("popularity") or 0.0)
        scored.append((conf, pop, it, method))

    scored.sort(key=lambda x: (x[0], x[1]), reverse=True)
    best_conf, _, best_item, best_method = scored[0]
    second_conf = scored[1][0] if len(scored) > 1 else 0.0
    return best_item, best_conf, second_conf, best_method, len(typed_items)


def apply_via_official_cli(json_path: Path, delay_ms: int = 120) -> int:
    container_path = f"/tmp/{json_path.name}"
    subprocess.check_call(["docker", "cp", str(json_path), f"webmusic-backend:{container_path}"])
    cmd = [
        "docker",
        "exec",
        "webmusic-backend",
        "dotnet",
        "WebMusic.Backend.dll",
        "import-video-works",
        "--file",
        container_path,
        "--delay-ms",
        str(delay_ms),
    ]
    print("Executing:", " ".join(cmd), flush=True)
    return subprocess.call(cmd)


def main() -> int:
    parser = argparse.ArgumentParser(description="Zero-LLM background VideoWorks auto-matcher")
    parser.add_argument("--gateway", default="http://10.67.89.105:8095")
    parser.add_argument("--limit", type=int, default=120, help="Max groups to query per run")
    parser.add_argument("--db-limit", type=int, default=0, help="SQL row limit (0 = fetch all unmatched)")
    parser.add_argument("--delay", type=float, default=0.7, help="Serial interval in seconds")
    parser.add_argument("--min-confidence", type=float, default=0.88)
    parser.add_argument("--out-dir", default="/root/WebMusic/data/vw_auto")
    parser.add_argument(
        "--path-prefix",
        action="append",
        default=[],
        help="Only process files matching prefix (repeatable, e.g. --path-prefix sharedata/MOVIE --path-prefix default/)",
    )
    parser.add_argument(
        "--ignore-file",
        action="append",
        default=[],
        help="Optional historical needs_review.json/matched.json to skip (repeatable)",
    )
    parser.add_argument(
        "--exclude-file",
        action="append",
        default=[],
        help="Optional newline-separated private path exclusion tokens file (repeatable)",
    )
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

    exclude_tokens = load_exclude_tokens(args.exclude_file)
    if args.exclude_file:
        print(
            f"[exclude] builtin={len(EXCLUDE_DIR_TOKENS)}, total={len(exclude_tokens)}",
            flush=True,
        )

    ignore_keys, ignore_paths, ignore_file_ids = load_ignore_rules(args.ignore_file)
    if args.ignore_file:
        print(
            f"[ignore] keys={len(ignore_keys)}, paths={len(ignore_paths)}, file_ids={len(ignore_file_ids)}",
            flush=True,
        )

    rows = fetch_unmatched_files_via_docker(limit_rows=args.db_limit)
    print(f"[db] unmatched online video rows: {len(rows)}", flush=True)

    prefixes = [p.replace("\\", "/").lstrip("/") for p in args.path_prefix if p]

    # 按 (primary_query_norm, year, media_type) 聚合多版本/多集
    groups: dict[tuple[str, int | None, str], dict[str, Any]] = {}
    excluded_count = 0
    prefix_skipped_count = 0
    unparseable_count = 0

    for r in rows:
        fp = (r.get("file_path") or "").replace("\\", "/")
        pp = (r.get("parent_path") or "").replace("\\", "/")
        if prefixes and not any(fp.startswith(pref) for pref in prefixes):
            prefix_skipped_count += 1
            continue
        if is_excluded_path(fp, exclude_tokens):
            excluded_count += 1
            continue

        primary, variants, y, mt = parse_candidate_from_path(fp, pp)
        if not primary or not is_non_noisy_query(primary):
            unparseable_count += 1
            continue

        # 无年份且纯中文（无拉丁标题）时不盲目自动猜，留给人工或后续规则
        has_latin = any(bool(LATIN_3_RE.search(v)) for v in variants)
        if y is None and not has_latin:
            unparseable_count += 1
            continue

        key = (normalize_compare(primary), y, mt)
        grp = groups.get(key)
        if grp is None:
            groups[key] = {
                "primary": primary,
                "variants": list(variants),
                "year": y,
                "mediaType": mt,
                "rows": [r],
            }
        else:
            grp["rows"].append(r)
            for v in variants:
                if normalize_compare(v) not in {normalize_compare(x) for x in grp["variants"]}:
                    grp["variants"].append(v)

    # 过滤 --ignore-file 命中的历史分组
    active_groups: list[dict[str, Any]] = []
    ignored_group_count = 0
    for (norm_q, y, mt), grp in groups.items():
        file_ids = [x["id"] for x in grp["rows"]]
        sample_fp = (grp["rows"][0].get("file_path") or "").replace("\\", "/")
        if (
            (norm_q, y, mt) in ignore_keys
            or sample_fp in ignore_paths
            or (file_ids and all(fid in ignore_file_ids for fid in file_ids))
        ):
            ignored_group_count += 1
            continue
        active_groups.append(grp)

    print(
        f"[group] prefix_skipped={prefix_skipped_count}, excluded={excluded_count}, "
        f"unparseable={unparseable_count}, ignored_groups={ignored_group_count}, "
        f"eligible_groups={len(active_groups)}",
        flush=True,
    )

    matched: list[dict[str, Any]] = []
    needs_review: list[dict[str, Any]] = []
    by_work_key: dict[tuple[str, str], dict[str, Any]] = {}

    for idx, grp in enumerate(active_groups[: args.limit], start=1):
        q = grp["primary"]
        variants: list[str] = grp["variants"]
        y: int | None = grp["year"]
        mt: str = grp["mediaType"]
        file_rows: list[dict[str, Any]] = grp["rows"]

        best: dict[str, Any] | None = None
        conf = 0.0
        second_conf = 0.0
        match_method = "none"
        same_type_count = 0
        queried_text = q
        gateway_err: str | None = None

        # 依次尝试最多 2 个有效变体（例如先查中文段，未达标再试英文段）
        for attempt_q in variants[:2]:
            queried_text = attempt_q
            params: dict[str, Any] = {"query": attempt_q, "mediaType": mt, "limit": 5}
            if y is not None:
                params["year"] = y
            url = f"{args.gateway.rstrip('/')}/v1/videos/search?{urllib.parse.urlencode(params)}"
            try:
                data = http_get_json(url)
            except Exception as e:
                gateway_err = str(e)
                time.sleep(args.delay)
                continue

            items = data.get("items") or []
            cand, c_conf, c_second, c_method, c_same_cnt = select_best_candidate(
                variants=variants, year=y, expected_mt=mt, items=items
            )
            if c_conf > conf or (best is None and cand is not None):
                best, conf, second_conf, match_method, same_type_count = (
                    cand,
                    c_conf,
                    c_second,
                    c_method,
                    c_same_cnt,
                )
            time.sleep(args.delay)
            if best and conf >= args.min_confidence and (conf - second_conf >= 0.10 or same_type_count == 1):
                break

        if best is None and gateway_err:
            needs_review.append(
                {
                    "query": q,
                    "variants": variants,
                    "year": y,
                    "mediaType": mt,
                    "mediaFileIds": [x["id"] for x in file_rows],
                    "reason": f"gateway_error: {gateway_err}",
                    "samplePath": file_rows[0].get("file_path"),
                }
            )
            print(f"[{idx}] ERROR {q} ({y}) -> {gateway_err}", flush=True)
            continue

        # 强约束：达到置信度 + 显著领先（或同类型唯一）+ mediaType 严格一致 + 至少有 tmdbId 或 imdbId
        tmdb_id = best.get("tmdbId") if best else None
        imdb_id = best.get("imdbId") if best else None
        has_valid_ext_id = bool(tmdb_id) or bool(imdb_id)
        item_mt = normalize_media_type(best.get("mediaType") or best.get("workType")) if best else ""

        if (
            best
            and item_mt == mt
            and has_valid_ext_id
            and conf >= args.min_confidence
            and (conf - second_conf >= 0.10 or same_type_count == 1)
        ):
            w_key = (mt, f"tmdb:{tmdb_id}" if tmdb_id else f"imdb:{imdb_id}")
            mf_ids = [x["id"] for x in file_rows]
            if w_key in by_work_key:
                existing_ids = set(by_work_key[w_key]["mediaFileIds"])
                by_work_key[w_key]["mediaFileIds"].extend([mid for mid in mf_ids if mid not in existing_ids])
                entry = by_work_key[w_key]
            else:
                entry = {
                    "title": best.get("title") or q,
                    "originalTitle": best.get("originalTitle"),
                    "workType": best.get("workType") or mt,
                    "mediaType": item_mt,
                    "year": best.get("releaseYear"),
                    "imdbId": imdb_id,
                    "tmdbId": tmdb_id,
                    "doubanId": best.get("doubanId"),
                    "mediaFileIds": mf_ids,
                    "confidence": conf,
                    "matchMethod": match_method,
                    "lock": False,  # 自动匹配不锁定，保留人工在 Web 后台校对覆盖能力
                    "samplePath": file_rows[0].get("file_path"),
                }
                by_work_key[w_key] = entry
                matched.append(entry)
            print(
                f"[{idx}] MATCH ({conf:.2f}, {match_method}) [{mt}] {q} ({y}) -> "
                f"{entry['title']} ({entry['year']}, tmdb={tmdb_id}, imdb={imdb_id}) [{len(mf_ids)} files]",
                flush=True,
            )
        else:
            if best and not has_valid_ext_id:
                reason = "missing_external_ids"
            elif best and item_mt != mt:
                reason = f"media_type_mismatch:{item_mt}!={mt}"
            elif best and conf >= args.min_confidence and (conf - second_conf < 0.10):
                reason = f"ambiguous_top2(conf={conf:.2f},second={second_conf:.2f})"
            else:
                reason = "low_confidence_or_no_candidate"

            needs_review.append(
                {
                    "query": q,
                    "queried": queried_text,
                    "variants": variants,
                    "year": y,
                    "mediaType": mt,
                    "bestTitle": best.get("title") if best else None,
                    "bestOriginalTitle": best.get("originalTitle") if best else None,
                    "bestYear": best.get("releaseYear") if best else None,
                    "bestMediaType": item_mt or None,
                    "bestTmdbId": tmdb_id,
                    "bestImdbId": imdb_id,
                    "bestConfidence": conf,
                    "secondConfidence": second_conf,
                    "mediaFileIds": [x["id"] for x in file_rows],
                    "reason": reason,
                    "samplePath": file_rows[0].get("file_path"),
                }
            )
            print(
                f"[{idx}] REVIEW ({conf:.2f}, {reason}) [{mt}] {q} ({y}) -> "
                f"{best.get('title') if best else 'NONE'}",
                flush=True,
            )

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    matched_path = out_dir / "matched.json"
    review_path = out_dir / "needs_review.json"
    matched_path.write_text(json.dumps({"works": matched}, ensure_ascii=False, indent=2), encoding="utf-8")
    review_path.write_text(json.dumps({"items": needs_review}, ensure_ascii=False, indent=2), encoding="utf-8")
    print(
        f"[done] matched={len(matched)} works ({sum(len(w['mediaFileIds']) for w in matched)} files), "
        f"needs_review={len(needs_review)}",
        flush=True,
    )
    print(f"[out] {matched_path} | {review_path}", flush=True)

    if args.apply and matched:
        return apply_via_official_cli(matched_path)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
