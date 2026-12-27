# Offline Mapping Seeds

Place offline Wikidata video ID mapping seeds (`wikidata_video_seed.tsv`) in this directory.

## TSV Format (Tab-Separated, UTF-8, with header)

```text
imdb_id	tmdb_id	media_type	season_number	douban_id	tvdb_id	source	confidence
tt0816692	157336	movie	-1	1889243		wikidata_seed	0.98
```

- `season_number`: `-1` for whole work (`null` in HTTP API), `0` for Specials, `1..N` for individual seasons.
- Use `scripts/build_wikidata_seed.py` to refresh/generate seeds from Wikidata SPARQL offline (never called on hot request paths).
