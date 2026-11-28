package com.alianga.idea.deploy.model

import com.google.gson.annotations.SerializedName
import java.io.File
import java.security.MessageDigest

/**
 * 1.1.3（docs/1.1.3-预计增强.md 3.5）：部署计划快照（不可变产物元数据）。
 *
 * 部署执行时随历史记录固化：当时的映射、命令、路径与本地文件清单 SHA-256。
 * 原映射被修改/删除后，历史详情仍显示当时快照；重放时配置取自快照而非当前映射。
 *
 * @author 郑明亮
 */
data class PlanSnapshot(
    /** 发布标识（每次部署任务唯一） */
    @SerializedName("release_id") val releaseId: String,

    @SerializedName("created_at") val createdAt: Long,

    /** 操作类型：DEPLOY / UPLOAD / PULL */
    @SerializedName("type") val type: String,

    @SerializedName("server_id") val serverId: String,

    /** 当时的服务器地址（服务器后来改名/改址也不影响审计） */
    @SerializedName("server_address") val serverAddress: String,

    @SerializedName("source_path") val sourcePath: String,

    @SerializedName("target_path") val targetPath: String,

    @SerializedName("mapping_id") val mappingId: String = "",

    @SerializedName("mapping_name") val mappingName: String = "",

    @SerializedName("backup_dir") val backupDir: String = "",

    @SerializedName("backup_source") val backupSource: String = "",

    @SerializedName("unzip_dest") val unzipDest: String = "",

    @SerializedName("pre_command") val preCommand: String = "",

    @SerializedName("post_command") val postCommand: String = "",

    @SerializedName("exclude_patterns") val excludePatterns: List<String> = emptyList(),

    @SerializedName("relative_paths") val relativePaths: List<String> = emptyList(),

    /** 本地文件清单 SHA-256（部署时刻；key=相对路径，最多 [MANIFEST_MAX_FILES] 项） */
    @SerializedName("file_manifest") val fileManifest: Map<String, String> = emptyMap()
) {
    companion object {
        /** 清单上限：超大目录不全量哈希（前 N 个文件），避免拖慢部署 */
        const val MANIFEST_MAX_FILES = 200

        /** 文件 SHA-256（小写十六进制） */
        fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /**
         * 计算本地文件清单：relativePaths 相对 [sourceBase]，目录递归展开。
         * 超过 [MANIFEST_MAX_FILES] 个文件时截断（保序）。
         */
        fun computeManifest(sourceBase: String, relativePaths: List<String>): Map<String, String> {
            val base = File(sourceBase)
            if (!base.exists()) return emptyMap()
            val manifest = linkedMapOf<String, String>()
            relativePaths.forEach { rel ->
                if (manifest.size >= MANIFEST_MAX_FILES) return manifest
                val f = File(base, rel.trim('/'))
                when {
                    f.isFile && f.exists() -> manifest[rel.trim('/')] = sha256Hex(f)
                    f.isDirectory && f.exists() -> f.walkTopDown().filter { it.isFile }.forEach { p ->
                        if (manifest.size >= MANIFEST_MAX_FILES) return manifest
                        val childRel = base.toPath().relativize(p.toPath()).toString().replace(File.separatorChar, '/')
                        manifest[childRel] = sha256Hex(p)
                    }
                }
            }
            return manifest
        }
    }
}
