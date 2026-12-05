# WebMusic 媒体库架构重构、多维分类与 SMB NAS 整理迁移方案（RFC v2）

> **状态**：复核定稿（v2 — 已融合源码与生产库实测复核修正及多维虚拟分类设计）  
> **背景**：在不对历史表结构做兼容束缚的前提下，面向长期演进重构媒体库数据模型，一次性解决：
> 1. SMB NAS 物理文件去重整理与跨机器备份/迁移时的逻辑关系映射；
> 2. 音视频元数据、人物/主讲人、流派、风格、地区、语言、社区评价、榜单与自定义虚拟分类的**零遗漏多维检索**。

---

## 1. 现状诊断与复核发现（基于源码与 `media` 生产库实测）

### 1.1 `webmusic-postgres` 实测数据基线

| 表名 | 规模 | 实测关键约束与现状 |
| --- | --- | --- |
| `MediaFiles` | **115,416** 行（74 MB） | 活跃 **80,889** 行（音频 **80,131** + 视频 **758**）；软删 **34,527** 行，其中 **7,136** 行仍被业务表或识别表引用 |
| `MediaIdentities` | **19,412** 行（5 MB） | 约占活跃文件 24%，外键 `MediaFileId` |
| `MediaIdentityScanStates` | 31 MB | 外键 `MediaFileId` |
| `MediaExternalReferences` | 15 MB | 已有完整 `Provider / SubjectType / ExternalId / MetadataFingerprint / MetadataJson`，外键 `MediaFileId`（`ON DELETE CASCADE`） |
| `MediaExternalSignals` | 11 MB | 挂在 `MediaExternalReferences(Id)` 下，已有 `SignalKey / RawValue / NormalizedScore / SampleSize / AlgorithmVersion / RefreshAfter` |
| `ScanSources` | **20** 行 | 全部为 `SMB`，含多用户（`UserId = 1, 2`）及 4 个评书/国学讲座源（红楼梦、道德经、论语、易经） |
| `PlaylistSongs` / `PlayHistories` | **2,642** / **1,094** 行 | 外键 `MediaFileId`（`ON DELETE CASCADE`） |
| `Favorites` / `Lyrics` | 各 **193** 行 | 外键 `MediaFileId`（`ON DELETE CASCADE`） |

### 1.2 复核确认的 5 个核心隐患（动手前必须解决）

1. **物理路径与逻辑实体强耦合 + 级联删除高危**：所有用户资产与 26 MB 外部信号均外键指向 `MediaFiles.Id` 且 `ON DELETE CASCADE`。目录重组、跨机备份或执行 `MediaDuplicateCleaner` Stage 1 物理硬删均会导致关系断裂或数据蒸发。
2. **现有 `FileHash` 不可直接用于物理删重与搬家锚点**：实测 `backend/Services/ScannerService.cs`（`ComputePartialHash`）**仅读取文件头 8KB 计算 MD5 并拼接 `_stream.Length`**（未读取文件尾）。音频文件前 8KB 大多为 ID3v2/FLAC 内嵌封面头，存在同专辑碰撞风险，且改一个标签字节即完全失配。
3. **7,136 条软删记录仍被引用**：迁移时不可简单丢弃 `IsDeleted = true` 行，必须纳入归并或保留为离线逻辑条目。
4. **多用户隔离与非音乐内容（评书/国学/视频）缺失**：生产库存在多 `UserId` 及大量国学讲座/有声书，若不区分 `ContentKind` 并保留存储/资产的 `UserId` 边界，会造成权限越界及 MusicBrainz/榜单检索污染。
5. **物理目录树无法满足交叉多维召回**：例如「傅佩荣」同时拥有 `mp3` 与 `mp4`，分布在《易经》《论语》《道德经》多个目录，而其他主讲人也有《易经》《道德经》内容；单一物理目录树必然导致按人、按书目或按媒体类型召回时遗漏。

---

## 2. 目标架构：三层解耦 + 正交多维分类模型

```mermaid
flowchart TB
    subgraph L1["第一层：物理存储与文件实例（可随时增删/迁移/多副本）"]
        SE["StorageEndpoints (含 UserId / 协议 / 优先级 / 在线状态)"]
        MF["MediaFiles (FileId, MediaItemId, StorageId, RelativePath, ContentHash, AudioFingerprint, 音视频物理规格, Status)"]
        SE --> MF
    end

    subgraph L2["第二层：逻辑作品与规范化实体（永久稳定 ID）"]
        MI["MediaItems (MediaItemId, MediaType, ContentKind, CanonicalTitle, DurationMs, ReleaseYear, Region, Language, CollectionId)"]
        PP["People & MediaItemPeople (歌手/主讲人/播讲人/作者 + 别名)"]
        CO["Collections (专辑 / 课程系列 / 有声书合集 + 集数排序)"]
        REL["MediaItemRelations (同曲MV / Live / Remix / 音视频互链)"]
        ID["MediaIdentities (MusicBrainz / AcoustID / ISRC / TMDB)"]
        UA["用户资产 (按 UserId 隔离): Favorites / Playlists / PlayHistories / Lyrics"]
        MI --- PP
        MI --- CO
        MI --- REL
        MI --- ID
        MI --- UA
    end

    subgraph L3["第三层：外部信号、层级分类词表与虚拟视图"]
        ER["MediaExternalReferences + MediaExternalSignals (复用现有 26MB 体系, 改挂 MediaItemId)"]
        TN["TaxonomyNodes (多维度层级树 + 同义词 + 自定义维度)"]
        MT["MediaTags (统一检索标签/分面层, 挂 MediaItemId) + TagEvidences"]
        VC["VirtualCollections (动态规则虚拟分类 + 置顶/排除例外)"]
        ER -.派生/同步.-> MT
        TN --- MT
        VC -.动态查询.-> MI
    end

    L2 --> L1
    L2 --> L3
```

---

### 2.1 第一层：物理存储与文件层（`StorageEndpoints` + `MediaFiles`）

只负责描述“文件在哪里、是什么封装规格、是否可访问”，**不再作为任何业务表外键**：

- **`StorageEndpoints`**（整合 `StorageCredentials` + `ScanSources`）：
  - `Id`, `UserId`（保留多用户归属/可见性）, `Name`, `Protocol` (`SMB` / `Local` / `WebDAV`), `Host`, `ShareName`, `BasePath`, `AuthData`, `Priority`（多副本播放优先级）, `IsReadOnly`, `IsOnline`
- **`MediaFiles`**：
  - `Id` (PK), `MediaItemId` (FK -> `MediaItems.Id`, `ON DELETE RESTRICT`)
  - `StorageEndpointId` (FK), `RelativePath`（唯一约束 `(StorageEndpointId, RelativePath)`）
  - **可靠重定位与去重锚点**：
    - `SizeBytes`
    - `ContentHash`：**全量 `BLAKE3` 或 `SHA-256`**（或头/中/尾三段采样哈希，彻底替代原前 8KB `FileHash`）
    - `AudioFingerprint`：Chromaprint（用于同曲不同码率/封装/修改标签后的内容归并）
  - **音视频物理规格**：`MediaType` (`Audio` / `Video`), `Container`, `AudioCodec`, `BitrateKbps`, `SampleRateHz`, `BitDepth`, `Channels`, `VideoCodec`, `Width`, `Height`, `Fps`
  - **状态**：`Status` (`Online` / `Offline` / `Missing` / `Deleted`), `LastSeenAt`

> **硬约束**：物理文件缺失或删除仅更新 `MediaFiles.Status`，**严禁 `ON DELETE CASCADE` 级联删除 `MediaItems` 或任何用户/识别/标签数据**。

---

### 2.2 第二层：逻辑作品与实体层（`MediaItems` + `People` + `Collections`）

- **`MediaItems`**（永久稳定 ID，不因删重、改名、跨机迁移变化）：
  - `Id` (PK), `MediaType` (`Audio` / `Video`)
  - **`ContentKind`**：`Music` / `MusicVideo` / `Audiobook` / `Lecture` / `Video`（隔离国学/评书与音乐检索及外部音乐 API 抓取）
  - `CanonicalTitle`, `NormalizedTitle`, `SortTitle`, `DurationMs`, `ReleaseYear`, `ReleaseDate`
  - `PrimaryRegion`, `PrimaryLanguage`, `CollectionId` (可空), `DiscNumber`, `TrackOrEpisodeNumber`
- **泛化人物模型（`People` + `MediaItemPeople`）**：
  - `People` (`Id`, `Name`, `NormalizedName`, `AliasesJson`, `Region`, `ExternalPersonId`)
  - `MediaItemPeople` (`MediaItemId`, `PersonId`, `Role`: `Singer` / `Featured` / `Composer` / `Speaker` / `Narrator` / `Author`, `OrderIndex`)
  - 统一覆盖多歌手合唱（Feat）以及讲座主讲人（如「傅佩荣」「杨立华」「蒙曼」）。
- **泛化合集/系列模型（`Collections`）**：
  - `Id`, `CollectionType` (`Album` / `Course` / `Audiobook` / `Concert`), `Title`, `NormalizedTitle`, `ReleaseYear`, `CoverAssetId`
  - 支持将「傅佩荣讲《易经》64卦（223集）」作为独立课程合集按集数顺序续播，同时允许合集内既有 `mp3` 也有 `mp4`。
- **作品间关联（`MediaItemRelations`）**：
  - `SourceItemId`, `TargetItemId`, `RelationType` (`AudioOfVideo` / `LiveVersion` / `Remix` / `Instrumental`)
  - 用于同曲音频与 MV 互链，以及同一讲座的 `mp4` 视频版与抽离 `mp3` 音频版互链。
- **权限与共享边界**：
  - `MediaItems`、`People`、`Collections`、`MediaIdentities`、`MediaExternalReferences`、`MediaExternalSignals`、`MediaTags` **全局共享**（避免多用户重复抓取外部 API）；
  - `StorageEndpoints`、`Favorites`、`Playlists`、`PlayHistories`、`VirtualCollections` **按 `UserId` 隔离**；前端查询曲库时按用户可访问的 `StorageEndpoint` 过滤可见 `MediaItems`。

---

### 2.3 第三层：外部信号、层级词表与虚拟分类

#### 1. 复用现有外部信号体系（不重复造轮子）
- 将现有 **`MediaExternalReferences`（15 MB）** 的外键由 `MediaFileId` 直接改为 `MediaItemId`；
- 保留 **`MediaExternalSignals`（11 MB）** 存放原始与归一化数值信号（榜单排名、豆瓣/RYM/Last.fm 评分、听众数、算法版本、刷新时间）；
- 通过派生同步规则将可检索维度写入 `MediaTags`，实现「原始信号可溯源、检索标签高性能」。

#### 2. 可扩展层级分类词表（`TaxonomyNodes` + `MediaItemTaxonomies`）
解决“**多维度交叉归属**”“**父查子自动展开**”和“**同义词归一化**”：
- **`TaxonomyNodes`**：
  - `Id`, `Dimension`（内置 `topic` / `genre` / `style` / `region` / `language` / `mood`，支持用户任意新增自定义维度如 `scene` / `custom`）
  - `Name`, `NormalizedName`, `AliasesJson`（如 `周易` / `易经` / `《易经》` 归一化为同一节点）
  - `ParentId`, `Path`（PostgreSQL `ltree`，如 `guoxue.yijing`、`guoxue.lunyu`、`guoxue.daodejing`、`rock.post_rock`）
  - `IsSystem`, `UserId`（自定义维度可按用户隔离）
- **`MediaTags`**（继续复用 `Namespace / Key / Value / NumericValue / Confidence / Status` + `TagEvidences`，外键改挂 `MediaItemId`，用于榜单峰值、社区评分、热度等带数值排序的标签）。

#### 3. 虚拟分类 / 动态智能视图（`VirtualCollections`）
不移动任何物理文件，保存结构化过滤规则 JSON + 可选 `PinnedItemIds` / `ExcludedItemIds`：

| 场景示例 | 规则表达式 | 召回效果 |
| --- | --- | --- |
| **傅佩荣全集** | `person = 傅佩荣` | 召回全部 mp3 + mp4（易经 + 道德经 + 论语），无视目录位置 |
| **傅佩荣·视频课** | `person = 傅佩荣 AND media_type = Video` | 仅召回傅佩荣的 mp4 |
| **诸家讲易经** | `topic IN subtree(易经)` | 召回傅佩荣及其他所有主讲人的《易经》（含同义词“周易”），支持按主讲人/合集二次分组 |
| **国学音频全集** | `topic IN subtree(国学) AND media_type = Audio` | 自动递归展开子树，召回所有易经/论语/道德经/红楼梦 mp3 |
| **高分欧美摇滚** | `region = 欧美 AND genre IN subtree(Rock) AND rating >= 8.5` | 跨目录、跨格式自动聚合 |

#### 4. 召回「零遗漏」的 3 道工程保障
1. **目录/路径自动打标规则（Auto-Tag Rules）**：为路径前缀或正则配置自动映射（如路径含 `傅佩荣` → 绑定 `Person:傅佩荣`；含 `易经|周易` → 绑定 `Topic:易经`），新文件入库自动补全维度。
2. **合集级属性继承（Collection Inheritance）**：给合集（如《傅佩荣讲易经64卦》）配置一次 `Person` 与 `Topic`，旗下 223 集自动继承，杜绝单集漏标。
3. **未归类巡检视图（Zero-Miss Inbox）**：系统内置动态视图 `缺少 Person OR 缺少主分类(Topic/Genre)`，所有未被规则覆盖的文件自动浮现待人工补标。

---

## 3. PostgreSQL 15 多维检索与性能设计

在现有 8~10 万级曲库规模下，继续使用 PostgreSQL 15（不引入 Elasticsearch）：

1. **中英文与短词检索**：
   - 启用 `pg_trgm` 在 `CanonicalTitle`、`People.Name`、`Collections.Title` 建 GIN 索引支撑长词模糊匹配；
   - 针对 `pg_trgm` 对 **1~2 字中文短词**（如“王菲”“易经”“摇滚”）命中率低的盲区，同步建立 `LOWER(NormalizedName) text_pattern_ops` 前缀索引（或启用 `pg_bigm`）及别名表精确匹配。
2. **多维组合过滤与排序**：
   - `TaxonomyNodes.Path` 建 `GiST` 索引（`ltree` 子树查询 `<@` 毫秒级）；
   - `MediaTags` 建 `(Namespace, Key, Value, MediaItemId)` 与 `(Namespace, Key, NumericValue, MediaItemId)` 复合索引；
   - 在线可用过滤通过 `EXISTS (SELECT 1 FROM MediaFiles f WHERE f.MediaItemId = m.Id AND f.Status = 'Online' AND f.StorageEndpointId = ANY($user_endpoints))` 实现。
3. **分面计数（Faceted Counts）**：
   - 侧边栏各维度数量分布采用定时刷新的 `MATERIALIZED VIEW` 或后端缓存，避免每次请求全表 `GROUP BY`。

---

## 4. SMB NAS 整理、去重与跨机迁移执行流水线

### Step 1：全库快照 + NAS 本地离线算哈希与指纹（动文件前）
1. 对 `webmusic-postgres` 执行完整 `pg_dump` 备份。
2. **关键优化（避免 SMB 远程拉流瓶颈）**：不要通过后端 SMB 远程拉取 8 万个文件算指纹；直接在 **NAS 本机或本地挂载宿主机**运行批处理脚本，对全部音视频计算 **`BLAKE3/SHA-256`（真内容哈希）+ `fpcalc`（Chromaprint 音频指纹）**，导出离线清单（CSV/JSONL）后一次性导入数据库。

### Step 2：数据库先行重构与全量资产归并
1. 建立新表并解除物理文件表的 `ON DELETE CASCADE`。
2. 归并现有 115,416 条 `MediaFiles`（**特别注意：必须纳入 7,136 条仍被引用的 `IsDeleted = true` 记录**；其余 27,391 条无任何引用的软删记录归档备份后清理）：
   - 归并优先级：`MediaIdentities`（高置信度 `RecordingId`/`AcoustId`）→ `ContentHash + SizeBytes` → `AudioFingerprint` 相似度 → 规范化元数据（仅报告/人工确认）。
   - 无法匹配到活跃文件的被引用软删记录，保留为 `MediaFiles.Status = Missing` 的逻辑条目，确保歌单/历史/收藏零丢失。
3. 将 `Favorites`、`PlaylistSongs`、`PlayHistories`、`Lyrics`、`MediaIdentities`、`MediaExternalReferences`（15 MB）及 `MediaExternalSignals`（11 MB）全量重绑至 `MediaItemId`。

### Step 3：逻辑感知下的 NAS 去重整理
- 基于 `MediaItemId` 下的多副本生成 **Dry-Run 决策清单**，按音画质评分保留最优副本（如 `DSD / Hi-Res FLAC > 标准 FLAC > 320k MP3`；视频按分辨率/码率）。
- 人工确认清单后再执行物理删除，并将被删副本标记 `MediaFiles.Status = Deleted`——上层逻辑关系、歌单、Tag 与信号零影响。

### Step 4：NAS 跨机备份与目录迁移
- **原样目录同步到新机器**：在 `StorageEndpoints` 更新或新增新机器 SMB 配置（可设为备用只读副本），无需重跑元数据抓取。
- **目录打散重组后再扫描**：新扫描器计算 `ContentHash + SizeBytes`（及必要时 `AudioFingerprint`），命中已有 `MediaFiles` / `MediaItems` 后自动重定位或挂载新副本，完整继承所有分类、Tag 与用户资产。

---

## 5. 已拍板的核心架构决策

| 决策项 | 定稿结论 |
| --- | --- |
| **版本归并粒度** | 不同演绎版本（Studio / Live / Remix / Instrumental）拆分为独立 `MediaItem` 并通过 `MediaItemRelations` 关联；仅**同源不同码率/封装/存储位置**归并到同一 `MediaItem` 下的多个 `MediaFiles`。 |
| **软删历史数据** | **7,136 条有引用的软删记录**必须纳入归并或以 `Missing` 状态保留；其余 **27,391 条无引用软删记录**归档备份后清理。 |
| **多存储源播放调度** | 默认按「`Online` + 高优先级 `StorageEndpoint` + 最高可用音画质」自动选源；主 NAS 离线时无缝降级至备份机副本。 |
| **音视频与讲座边界** | 音乐、MV、有声书/讲座统一进入 `MediaItems`，通过 `MediaType` + `ContentKind` 区分，复用同一套存储、人物、层级词表与虚拟分类引擎；未来若扩展长片影视剧（季/集层级），再增设剧集父表。 |
