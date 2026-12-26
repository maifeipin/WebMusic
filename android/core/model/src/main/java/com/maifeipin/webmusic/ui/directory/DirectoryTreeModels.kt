package com.maifeipin.webmusic.ui.directory

import com.maifeipin.webmusic.core.network.DirectoryNodeDto

/**
 * 阶段 3.3 统一图片用途契约（本阶段只预留协议与占位，不实施 FFmpeg 抽帧与完整图片服务）。
 */
enum class MediaImageType(val wireValue: String) {
    POSTER("poster"),       // 影视海报 2:3
    BACKDROP("backdrop"),   // 首页与详情背景 16:9
    THUMBNAIL("thumbnail"), // 单集 / MV 视频截图 16:9
    FOLDER("folder"),       // 目录封面 自适应
    ALBUM("album"),         // 音乐专辑 1:1
    LOGO("logo");           // 影视透明标题 自适应

    companion object {
        fun fromWire(raw: String?): MediaImageType =
            values().firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: FOLDER
    }
}

/**
 * 阶段 3.3 结构化多平台评分模型（支持豆瓣 / IMDb / TMDB 同时展示、排序与评分人数门槛）。
 */
data class MediaRating(
    val provider: String,
    val score: Double,
    val maxScore: Double = 10.0,
    val voteCount: Long? = null,
    val updatedAt: Long? = null
)

/**
 * 阶段 3.3 目录/媒体封面槽位契约：预留封面地址、版本、缓存键与用途类型。
 */
data class DirectoryCoverAsset(
    val coverUrl: String? = null,
    val coverVersion: String? = null,
    val cacheKey: String? = null,
    val imageType: MediaImageType = MediaImageType.FOLDER
) {
    val hasCover: Boolean get() = !coverUrl.isNullOrBlank()
}

/**
 * 阶段 3.3 作品-物理文件多对多关联提示（避免一对一绑定，支持多版本电影与单文件多集映射）。
 */
data class MediaWorkLinkHint(
    val workId: Long? = null,
    val workKind: String? = null,
    val versionLabel: String? = null,
    val episodeSpanLabel: String? = null
)

/**
 * 目录浏览器媒体类型筛选：
 * 关键约束：ALL 必须显式向后端传递 "all"，绝不可省略（/api/media 默认 audio 而 /api/media/directory 默认 all）。
 */
enum class DirectoryMediaFilter(val apiValue: String, val label: String) {
    ALL("all", "全部"),
    VIDEO("video", "视频"),
    AUDIO("audio", "音乐");

    companion object {
        fun fromKey(raw: String?): DirectoryMediaFilter =
            values().firstOrNull { it.apiValue.equals(raw?.trim(), ignoreCase = true) } ?: ALL
    }
}

/**
 * 目录内排序方式。
 */
enum class DirectorySortField(val storageKey: String, val label: String) {
    EPISODE_NATURAL("episode", "集号自然序"),
    TITLE("title", "名称");

    fun apiSortBy(recursive: Boolean): String = when (this) {
        EPISODE_NATURAL -> if (recursive) "path_episode" else "episode"
        TITLE -> "title"
    }

    companion object {
        fun fromKey(raw: String?): DirectorySortField =
            values().firstOrNull { it.storageKey.equals(raw?.trim(), ignoreCase = true) } ?: EPISODE_NATURAL

        fun defaultFor(filter: DirectoryMediaFilter): DirectorySortField = when (filter) {
            DirectoryMediaFilter.AUDIO -> TITLE
            DirectoryMediaFilter.VIDEO, DirectoryMediaFilter.ALL -> EPISODE_NATURAL
        }
    }
}

/**
 * 目录内容区展示视图模式。
 */
enum class DirectoryContentViewMode(val storageKey: String, val label: String) {
    GRID("grid", "网格"),
    LIST("list", "列表");

    companion object {
        fun fromKey(raw: String?): DirectoryContentViewMode =
            values().firstOrNull { it.storageKey.equals(raw?.trim(), ignoreCase = true) } ?: GRID
    }
}

/**
 * 跨页面统一目录定位请求契约：
 * 复用于全局搜索定位、首页常用目录跳转、继续观看定位以及未来阶段 3.3 影视详情页「查看所在目录」。
 */
data class DirectoryLocateRequest(
    val targetRef: DirectoryRef,
    val highlightMediaId: Int? = null,
    val mediaFilter: DirectoryMediaFilter? = null,
    val originRouteKey: String? = null,
    val initialRecursive: Boolean? = null
)

/**
 * 目录树稳定节点模型：
 * - 扫描源根节点强制 path = ""（严格覆盖历史多前缀，如 DSM918-Media 下的 sharedata/ 与 media/）；
 * - nodeKey 始终使用 "${sourceId}:${normalizedPath.lowercase()}"，杜绝跨 NAS 同名目录串台。
 */
data class DirectoryTreeNode(
    val ref: DirectoryRef,
    val depth: Int,
    val isSourceRoot: Boolean,
    val totalCount: Int,
    val videoCount: Int,
    val audioCount: Int,
    val directFileCount: Int,
    val directVideoCount: Int,
    val directAudioCount: Int,
    val subfolderCount: Int,
    val hasSubfolders: Boolean,
    val coverAsset: DirectoryCoverAsset = DirectoryCoverAsset(),
    val ratings: List<MediaRating> = emptyList()
) {
    val nodeKey: String get() = ref.stableKey

    companion object {
        /**
         * 从后端根节点 DTO 构造扫描源根节点：强制 path = ""，防止误用物理共享前缀导致历史多前缀丢失。
         */
        fun fromRootDto(dto: DirectoryNodeDto): DirectoryTreeNode {
            val displayName = dto.name.ifBlank { "扫描源 #${dto.sourceId ?: 0}" }
            val ref = DirectoryRef(
                sourceId = dto.sourceId,
                path = "",
                displayName = displayName,
                parentPath = null,
                sourceName = displayName
            )
            return DirectoryTreeNode(
                ref = ref,
                depth = 0,
                isSourceRoot = true,
                totalCount = dto.count,
                videoCount = dto.videoCount,
                audioCount = dto.audioCount,
                directFileCount = dto.directFileCount,
                directVideoCount = dto.directVideoCount,
                directAudioCount = dto.directAudioCount,
                subfolderCount = dto.subfolderCount,
                hasSubfolders = dto.hasSubfolders,
                coverAsset = DirectoryCoverAsset(
                    coverUrl = dto.coverArt,
                    coverVersion = dto.coverVersion,
                    cacheKey = dto.coverArt?.let { "dir_${ref.stableKey}_${dto.coverVersion.orEmpty()}" },
                    imageType = MediaImageType.fromWire(dto.coverType)
                )
            )
        }

        /**
         * 从后端子目录 DTO 构造非根节点。
         */
        fun fromChildDto(
            dto: DirectoryNodeDto,
            parent: DirectoryTreeNode
        ): DirectoryTreeNode {
            val targetPath = dto.dbPath?.takeIf { it.isNotBlank() } ?: dto.path
            val normalized = DirectoryRef.normalizeDirPath(targetPath)
            val displayName = dto.name.ifBlank { DirectoryRef.leafNameOf(normalized) }
            val ref = DirectoryRef(
                sourceId = dto.sourceId ?: parent.ref.sourceId,
                path = normalized,
                displayName = displayName,
                parentPath = parent.ref.normalizedPath,
                sourceName = parent.ref.sourceName ?: parent.ref.displayName
            )
            return DirectoryTreeNode(
                ref = ref,
                depth = parent.depth + 1,
                isSourceRoot = false,
                totalCount = dto.count,
                videoCount = dto.videoCount,
                audioCount = dto.audioCount,
                directFileCount = dto.directFileCount,
                directVideoCount = dto.directVideoCount,
                directAudioCount = dto.directAudioCount,
                subfolderCount = dto.subfolderCount,
                hasSubfolders = dto.hasSubfolders,
                coverAsset = DirectoryCoverAsset(
                    coverUrl = dto.coverArt,
                    coverVersion = dto.coverVersion,
                    cacheKey = dto.coverArt?.let { "dir_${ref.stableKey}_${dto.coverVersion.orEmpty()}" },
                    imageType = MediaImageType.fromWire(dto.coverType)
                )
            )
        }
    }
}

/**
 * 扁平投影后的单行可见目录树条目，专供 LazyColumn 稳定 key 差分渲染与焦点导航。
 */
data class VisibleTreeRow(
    val node: DirectoryTreeNode,
    val isExpanded: Boolean,
    val isSelected: Boolean,
    val isLoadingChildren: Boolean,
    val loadError: String?,
    val isPinned: Boolean,
    val parentNodeKey: String?
)

/**
 * 目录树纯 Kotlin 辅助工具（阶梯封顶缩进、祖先链拆解、动态主源选择、树行扁平投影）。
 */
object DirectoryTreeHelpers {
    /**
     * 阶梯封顶缩进（适配最深 10 层 / 178 字符超长路径，保证 360dp 树栏内至少保留 ≥ 210dp 纯文字阅读区）：
     * - depth 0: 0dp
     * - depth 1..4: 每层 +16dp（16 / 32 / 48 / 64dp）
     * - depth 5..7: 每层 +10dp（74 / 84 / 94dp）
     * - depth >= 8: 封顶 96dp（配合层级角标 L8/L9/L10）
     */
    fun computeClampedIndentDp(depth: Int): Int {
        val d = depth.coerceAtLeast(0)
        return when {
            d == 0 -> 0
            d <= 4 -> d * 16
            d <= 7 -> 64 + (d - 4) * 10
            else -> 96
        }
    }

    /**
     * 生成从扫描源根 ("") 逐级到目标目录的完整祖先链（含根节点与目标本身）。
     */
    fun buildAncestorChain(ref: DirectoryRef): List<DirectoryRef> {
        val norm = ref.normalizedPath
        val rootRef = DirectoryRef(
            sourceId = ref.sourceId,
            path = "",
            displayName = ref.sourceName?.takeIf { it.isNotBlank() } ?: "扫描源 #${ref.sourceId ?: 0}",
            parentPath = null,
            sourceName = ref.sourceName
        )
        if (norm.isEmpty()) return listOf(rootRef)

        val segments = norm.split('/').filter { it.isNotBlank() }
        val result = ArrayList<DirectoryRef>(segments.size + 1)
        result.add(rootRef)
        val acc = StringBuilder()
        segments.forEachIndexed { idx, seg ->
            val prev = acc.toString().ifEmpty { null }
            if (acc.isNotEmpty()) acc.append('/')
            acc.append(seg)
            val curPath = acc.toString()
            val name = if (idx == segments.lastIndex && ref.displayName.isNotBlank()) ref.displayName else seg
            result.add(
                DirectoryRef(
                    sourceId = ref.sourceId,
                    path = curPath,
                    displayName = name,
                    parentPath = prev,
                    sourceName = ref.sourceName
                )
            )
        }
        return result
    }

    /**
     * 动态默认主源选择（严禁硬编码 sourceId=22 或 NAS 名称）：
     * 1. 上次访问/用户指定的有效源（若在当前可用源列表中）；
     * 2. 当前筛选下媒体数量最多的扫描源；
     * 3. 第一个可用扫描源。
     */
    fun selectDefaultRootSource(
        roots: List<DirectoryTreeNode>,
        preferredSourceId: Int? = null,
        filter: DirectoryMediaFilter = DirectoryMediaFilter.ALL
    ): DirectoryTreeNode? {
        if (roots.isEmpty()) return null
        if (preferredSourceId != null) {
            roots.firstOrNull { it.ref.sourceId == preferredSourceId }?.let { return it }
        }
        return roots.maxByOrNull { node ->
            when (filter) {
                DirectoryMediaFilter.VIDEO -> if (node.videoCount > 0) node.videoCount else node.totalCount
                DirectoryMediaFilter.AUDIO -> if (node.audioCount > 0) node.audioCount else node.totalCount
                DirectoryMediaFilter.ALL -> node.totalCount
            }
        } ?: roots.first()
    }

    /**
     * 将扫描源根 + 已缓存子树按展开集合投影为扁平可见行列表。
     */
    fun buildVisibleTreeRows(
        roots: List<DirectoryTreeNode>,
        childrenByParentKey: Map<String, List<DirectoryTreeNode>>,
        expandedNodeKeys: Set<String>,
        selectedNodeKey: String?,
        loadingNodeKeys: Set<String>,
        nodeErrors: Map<String, String>,
        pinnedNodeKeys: Set<String>
    ): List<VisibleTreeRow> {
        val out = ArrayList<VisibleTreeRow>(roots.size * 4)

        fun visit(node: DirectoryTreeNode, parentKey: String?) {
            val key = node.nodeKey
            val expanded = key in expandedNodeKeys
            out.add(
                VisibleTreeRow(
                    node = node,
                    isExpanded = expanded,
                    isSelected = key == selectedNodeKey,
                    isLoadingChildren = key in loadingNodeKeys,
                    loadError = nodeErrors[key],
                    isPinned = key in pinnedNodeKeys,
                    parentNodeKey = parentKey
                )
            )
            if (expanded) {
                val children = childrenByParentKey[key].orEmpty()
                for (child in children) {
                    visit(child, key)
                }
            }
        }

        for (root in roots) {
            visit(root, null)
        }
        return out
    }

    /**
     * 紧凑计数格式化（供树节点右侧小徽标，防止 137,487 撑爆行宽）。
     */
    fun formatCompactCount(count: Int): String = when {
        count >= 100_000 -> "${count / 1000}k"
        count >= 10_000 -> String.format(java.util.Locale.US, "%.1fk", count / 1000f)
        count >= 1_000 -> String.format(java.util.Locale.US, "%.1fk", count / 1000f)
        else -> count.toString()
    }
}
