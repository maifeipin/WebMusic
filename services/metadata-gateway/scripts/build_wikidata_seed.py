"""Offline utility to refresh seeds/wikidata_video_seed.tsv from Wikidata SPARQL.

Never called on hot request paths. Run manually or in scheduled offline maintenance:
    python scripts/build_wikidata_seed.py --output seeds/wikidata_video_seed.tsv --limit 50000
"""

from __future__ import annotations

import argparse
from pathlib import Path

import httpx

SPARQL_ENDPOINT = "https://query.wikidata.org/sparql"

MOVIE_QUERY = """
SELECT ?imdb ?tmdbMovie ?douban WHERE {
  ?item wdt:P345 ?imdb ;
        wdt:P4529 ?douban .
  OPTIONAL { ?item wdt:P4947 ?tmdbMovie . }
  FILTER(REGEX(?imdb, "^tt[0-9]+$"))
}
LIMIT __LIMIT__
"""

TV_QUERY = """
SELECT ?imdb ?tmdbTv ?douban ?tvdb WHERE {
  ?item wdt:P345 ?imdb ;
        wdt:P4529 ?douban ;
        wdt:P4983 ?tmdbTv .
  OPTIONAL { ?item wdt:P4835 ?tvdb . }
  FILTER(REGEX(?imdb, "^tt[0-9]+$"))
}
LIMIT __LIMIT__
"""


def run_sparql(query: str, timeout: float = 60.0) -> list[dict]:
    headers = {
        "Accept": "application/sparql-results+json",
        "User-Agent": "MediaMetadataGatewaySeedBuilder/0.1.0 (https://github.com/maifeipin/WebMusic; homelab-offline-seed) httpx",
    }
    with httpx.Client(timeout=timeout) as client:
        resp = client.get(SPARQL_ENDPOINT, params={"query": query}, headers=headers)
        resp.raise_for_status()
        return resp.json().get("results", {}).get("bindings", [])


def main() -> None:
    parser = argparse.ArgumentParser(description="Build offline Wikidata IMDb/TMDB/Douban seed TSV.")
    parser.add_argument(
        "--output",
        type=Path,
        default=Path(__file__).resolve().parent.parent / "seeds" / "wikidata_video_seed.tsv",
    )
    parser.add_argument("--limit", type=int, default=20000)
    args = parser.parse_args()

    rows: dict[tuple[str, str, str, str], tuple[str, str, str, str, str, str, str, str]] = {}

    for b in run_sparql(TV_QUERY.replace("__LIMIT__", str(args.limit))):
        imdb = b.get("imdb", {}).get("value", "").strip().lower()
        tmdb = b.get("tmdbTv", {}).get("value", "").strip()
        douban = b.get("douban", {}).get("value", "").strip()
        tvdb = b.get("tvdb", {}).get("value", "").strip()
        if imdb and douban:
            rows[(imdb, tmdb, "tv", douban)] = (imdb, tmdb, "tv", "-1", douban, tvdb, "wikidata_seed", "0.98")

    for b in run_sparql(MOVIE_QUERY.replace("__LIMIT__", str(args.limit))):
        imdb = b.get("imdb", {}).get("value", "").strip().lower()
        tmdb = b.get("tmdbMovie", {}).get("value", "").strip()
        douban = b.get("douban", {}).get("value", "").strip()
        if imdb and douban:
            key = (imdb, tmdb, "movie" if tmdb else "", douban)
            if key not in rows:
                rows[key] = (imdb, tmdb, "movie" if tmdb else "", "-1", douban, "", "wikidata_seed", "0.98")

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("w", encoding="utf-8", newline="\n") as fh:
        fh.write("imdb_id\ttmdb_id\tmedia_type\tseason_number\tdouban_id\ttvdb_id\tsource\tconfidence\n")
        for row in sorted(rows.values()):
            fh.write("\t".join(row) + "\n")
    print(f"Wrote {len(rows)} Wikidata mappings to {args.output}")


if __name__ == "__main__":
    main()
