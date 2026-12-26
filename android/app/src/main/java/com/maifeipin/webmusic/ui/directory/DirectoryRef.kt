package com.maifeipin.webmusic.ui.directory

/**
 * 显式目录身份模型：始终携带 sourceId，彻底避免多 NAS 同名目录串台。
 *
 * @property sourceId 扫描源 ID（来自服务端 ScanSource.Id；null 仅用于无源信息的本地/历史兜底）
 * @property path 用于向后端传递的目录路径（通常为规范化 DB ParentPath 或源根路径）
 * @property displayName 界面展示名称
 * @property parentPath 父级目录路径（供面包屑回退）
 * @property sourceName 所属 NAS 源名称（供面包屑根段与提示展示）
 */
data class DirectoryRef(
    val sourceId: Int?,
    val path: String,
    val displayName: String,
    val parentPath: String? = null,
    val sourceName: String? = null
) {
    val normalizedPath: String
        get() = normalizeDirPath(path)

    /** 唯一目录标识键，用于收藏目录、继续观看聚合与目录内进度统计。 */
    val stableKey: String
        get() = "${sourceId ?: 0}:${normalizedPath.lowercase()}"

    /** 构建面包屑层级段（从扫描源根到当前目录）。 */
    fun breadcrumbSegments(): List<DirectoryRef> {
        val norm = normalizedPath
        val result = mutableListOf<DirectoryRef>()
        if (!sourceName.isNullOrBlank()) {
            result.add(
                DirectoryRef(
                    sourceId = sourceId,
                    path = "",
                    displayName = sourceName,
                    parentPath = null,
                    sourceName = sourceName
                )
            )
        }
        if (norm.isEmpty()) {
            if (result.isEmpty()) {
                result.add(this)
            }
            return result
        }
        val parts = norm.split('/').filter { it.isNotBlank() }
        val acc = StringBuilder()
        parts.forEachIndexed { index, segment ->
            val prev = acc.toString().ifEmpty { null }
            if (acc.isNotEmpty()) acc.append('/')
            acc.append(segment)
            val currentPath = acc.toString()
            val useLeafDisplayName = index == parts.lastIndex &&
                displayName.isNotBlank() &&
                (sourceName.isNullOrBlank() || !displayName.equals(sourceName, ignoreCase = true) || segment.equals(sourceName, ignoreCase = true))
            result.add(
                DirectoryRef(
                    sourceId = sourceId,
                    path = currentPath,
                    displayName = if (useLeafDisplayName) displayName else segment,
                    parentPath = prev,
                    sourceName = sourceName
                )
            )
        }
        return result
    }

    companion object {
        fun normalizeDirPath(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            val replaced = raw.trim().replace('\\', '/')
            return if (replaced.startsWith("smb://", ignoreCase = true)) {
                "smb://" + replaced.substring(6).trim('/')
            } else {
                replaced.trim('/')
            }
        }

        fun leafNameOf(path: String?, fallback: String = "目录"): String {
            val norm = normalizeDirPath(path)
            if (norm.isEmpty()) return fallback
            return norm.substringAfterLast('/').ifBlank { fallback }
        }
    }
}
