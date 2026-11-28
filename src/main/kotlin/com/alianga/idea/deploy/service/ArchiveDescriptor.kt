package com.alianga.idea.deploy.service

/**
 * 1.1.3（docs/1.1.3-预计增强.md 2.4）：归档格式统一描述。
 *
 * 列表（预览/回滚清单）、恢复（解压）共用同一格式定义，消除
 * 「恢复支持多格式、清单固定 tar -tzf」的漂移。
 *
 * @author 郑明亮
 */
enum class ArchiveDescriptor(
    val extensions: List<String>,
    /** 解压命令前缀（文件路径与目标目录由调用方拼接） */
    val extractCommand: String,
    /** 列出内容命令前缀 */
    val listCommand: String
) {
    ZIP(listOf(".zip"), "unzip -o", "unzip -l"),
    TAR_GZ(listOf(".tar.gz", ".tgz"), "tar -xzf", "tar -tzf"),
    TAR_BZ2(listOf(".tar.bz2", ".tbz2"), "tar -xjf", "tar -tjf"),
    TAR_XZ(listOf(".tar.xz", ".txz"), "tar -xJf", "tar -tJf"),
    TAR(listOf(".tar"), "tar -xf", "tar -tf");

    companion object {
        /** 按扩展名识别归档格式；不支持的格式返回 null */
        fun of(path: String): ArchiveDescriptor? {
            val lower = path.lowercase()
            // 长扩展名优先，避免 ".tar.gz" 被 ".tar" 抢先匹配
            return entries.firstOrNull { d -> d.extensions.any { lower.endsWith(it) } }
        }
    }
}
