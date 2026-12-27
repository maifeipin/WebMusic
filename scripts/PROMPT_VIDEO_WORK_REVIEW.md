# 影视元数据歧义项人工/LLM 复核提示词模板（可复用）

> **说明**：日常 95%+ 的规则影片请直接运行**零 LLM 后台脚本** [auto_match_video_works.py](file:///C:/Projects/WebMusic/scripts/auto_match_video_works.py)，**只有脚本筛出的 `needs_review.json` 疑难/纯中文无年份片单**才需要把本提示词连同 JSON 交给任意 LLM 处理。

---

## 直接复制给任意 LLM 的提示词

```text
你是 WebMusic 的影视元数据校对助手。请只针对我提供的 `needs_review.json`（低置信度/纯中文无年份/多候选冲突影片）进行精准判别，并输出可直接交给 WebMusic 官方导入 CLI 的标准 JSON 清单。

### 严格约束
1. 禁止直接修改 PostgreSQL 或网关 SQLite，仅输出 JSON 清单文件。
2. 禁止将课程、讲座、四六级、字典、MV、演唱会、儿歌、预告片（.sample.）、体育赛事强行匹配为电影/剧集，一律放入 `excluded`。
3. 必须区分 TMDB 的 `movie` 与 `tv` 命名空间（两者数字 ID 会撞号）；每条匹配结果必须显式指定 `mediaType`（`"movie"` 或 `"tv"`）。
4. 遇到同片多版本（1080P/4K/DV）或多季文件时，合并到同一个条目的 `mediaFileIds` 数组里。
5. 仍然无法 100% 确定的条目保留在 `unresolved` 并说明原因，严禁靠猜测硬填 ID。
6. 调用网关 `http://10.67.89.105:8095/v1/videos/search` 必须串行、间隔 >= 0.7s；遇 HTTP 429 立即退避停止。

### 输出 JSON 结构
{
  "works": [
    {
      "title": "规范中文片名",
      "originalTitle": "原名",
      "workType": "movie | tv | documentary | anime",
      "mediaType": "movie | tv",
      "year": 2004,
      "imdbId": "tt0373074",
      "tmdbId": 9470,
      "doubanId": null,
      "mediaFileIds": [123, 456],
      "confidence": 0.96,
      "matchMethod": "llm_review",
      "lock": true,
      "reason": "简明核验依据"
    }
  ],
  "excluded": [ { "mediaFileIds": [], "reason": "..." } ],
  "unresolved": [ { "mediaFileIds": [], "reason": "..." } ]
}

### 核验并导入命令（仅在用户确认 JSON 后执行）
docker cp review_matched.json webmusic-backend:/tmp/review_matched.json
docker exec webmusic-backend dotnet WebMusic.Backend.dll import-video-works --file /tmp/review_matched.json --dry-run
docker exec webmusic-backend dotnet WebMusic.Backend.dll import-video-works --file /tmp/review_matched.json --delay-ms 120
```
