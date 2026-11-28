package com.alianga.idea.deploy.model

/**
 * 批量部署项，用于 Deploy 的完整工作流分组执行。
 */
data class DeployItem(
    val localPath: String,
    val isDirectory: Boolean,
    val serverId: String,
    val mappingId: String,
    val sourceBaseDir: String,
    val remoteBaseDir: String,
    val relativePath: String,
    val excludePatterns: List<String> = emptyList(),
    val backupDir: String? = null,
    val backupSource: String? = null,
    val unzipDest: String? = null,
    val preCommand: String? = null,
    val postCommand: String? = null,
    /** 1.1.3：上传前命令失败语义（FAIL=中止部署 / WARN=仅警告继续） */
    val preCommandFailurePolicy: CommandFailurePolicy = CommandFailurePolicy.FAIL,
    /** 1.1.3：上传后命令失败语义（FAIL=计入整体失败 / WARN=仅警告继续） */
    val postCommandFailurePolicy: CommandFailurePolicy = CommandFailurePolicy.FAIL
)
