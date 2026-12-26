from __future__ import annotations

import json
from pathlib import Path

from metadata_gateway.core.schemas import ErrorResponse
from metadata_gateway.domains.video.schemas import (
    VideoMetadataResponse,
    VideoRatingsBatchRequest,
    VideoRatingsBatchResponse,
    VideoResolveResponse,
    VideoSearchResponse,
    season_api_to_db,
    season_db_to_api,
)
from metadata_gateway.main import create_app

ROOT_DIR = Path(__file__).resolve().parent.parent
DOCS_DIR = ROOT_DIR / "docs"
EXAMPLES_DIR = DOCS_DIR / "examples"


def test_season_sentinel_roundtrip() -> None:
    # Whole work is None in API and -1 in SQLite; 0 is strictly Specials.
    assert season_api_to_db(None) == -1
    assert season_db_to_api(-1) is None
    assert season_api_to_db(0) == 0
    assert season_db_to_api(0) == 0
    assert season_api_to_db(1) == 1
    assert season_db_to_api(1) == 1


def test_openapi_matches_live_app() -> None:
    openapi_path = DOCS_DIR / "openapi.json"
    assert openapi_path.exists(), "docs/openapi.json must be exported"
    saved = json.loads(openapi_path.read_text(encoding="utf-8"))
    live = create_app().openapi()
    assert saved == live

    required_paths = {
        "/health",
        "/ready",
        "/v1/videos/search",
        "/v1/videos/resolve",
        "/v1/videos/metadata",
        "/v1/videos/ratings/batch",
        "/v1/images/proxy",
        "/v1/admin/stats",
        "/v1/admin/sync/imdb",
        "/v1/admin/sync/wikidata",
    }
    assert required_paths.issubset(set(live["paths"].keys()))


def test_all_ten_contract_examples_validate() -> None:
    expected_files = [
        "01_movie_search.json",
        "02_movie_detail.json",
        "03_tv_detail.json",
        "04_season_detail.json",
        "05_resolve_ids.json",
        "06_ratings_batch.json",
        "07_image_proxy.json",
        "08_partial_provider_failure.json",
        "09_not_found.json",
        "10_upstream_timeout_rate_limit.json",
    ]
    for name in expected_files:
        assert (EXAMPLES_DIR / name).exists(), f"Missing example {name}"

    ex01 = json.loads((EXAMPLES_DIR / "01_movie_search.json").read_text(encoding="utf-8"))
    VideoSearchResponse.model_validate(ex01["response"]["body"])

    ex02 = json.loads((EXAMPLES_DIR / "02_movie_detail.json").read_text(encoding="utf-8"))
    VideoMetadataResponse.model_validate(ex02["response"]["body"])

    ex03 = json.loads((EXAMPLES_DIR / "03_tv_detail.json").read_text(encoding="utf-8"))
    tv_whole = VideoMetadataResponse.model_validate(ex03["response"]["body"])
    assert tv_whole.season_number is None
    assert any(s.season_number == 0 for s in tv_whole.seasons)

    ex04 = json.loads((EXAMPLES_DIR / "04_season_detail.json").read_text(encoding="utf-8"))
    tv_s1 = VideoMetadataResponse.model_validate(ex04["response"]["body"])
    assert tv_s1.season_number == 1
    assert tv_s1.season_detail is not None
    assert tv_s1.season_detail.douban_id == "26658644"

    ex05 = json.loads((EXAMPLES_DIR / "05_resolve_ids.json").read_text(encoding="utf-8"))
    VideoResolveResponse.model_validate(ex05["response"]["body"])

    ex06 = json.loads((EXAMPLES_DIR / "06_ratings_batch.json").read_text(encoding="utf-8"))
    VideoRatingsBatchRequest.model_validate(ex06["request"]["body"])
    VideoRatingsBatchResponse.model_validate(ex06["response"]["body"])

    ex07 = json.loads((EXAMPLES_DIR / "07_image_proxy.json").read_text(encoding="utf-8"))
    ErrorResponse.model_validate(ex07["cases"][2]["response"]["body"])

    ex08 = json.loads((EXAMPLES_DIR / "08_partial_provider_failure.json").read_text(encoding="utf-8"))
    degraded = VideoMetadataResponse.model_validate(ex08["response"]["body"])
    assert degraded.meta.degraded is True
    assert "douban" in degraded.meta.failed_providers

    ex09 = json.loads((EXAMPLES_DIR / "09_not_found.json").read_text(encoding="utf-8"))
    no_res = VideoSearchResponse.model_validate(ex09["cases"][0]["response"]["body"])
    assert no_res.total == 0
    ErrorResponse.model_validate(ex09["cases"][1]["response"]["body"])

    ex10 = json.loads((EXAMPLES_DIR / "10_upstream_timeout_rate_limit.json").read_text(encoding="utf-8"))
    ErrorResponse.model_validate(ex10["cases"][0]["response"]["body"])
    ErrorResponse.model_validate(ex10["cases"][1]["response"]["body"])

    ex11 = json.loads((EXAMPLES_DIR / "11_external_id_conflict.json").read_text(encoding="utf-8"))
    conflict_err = ErrorResponse.model_validate(ex11["cases"][0]["response"]["body"])
    assert conflict_err.error.code == "EXTERNAL_ID_CONFLICT"
