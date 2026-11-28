package com.alianga.idea.deploy.model

/**
 * 批量上传项，用于 Sync / Quick Push 的 upload-only 模式。
 */
data class UploadItem(
    val localPath: String,
    val isDirectory: Boolean,
    val serverId: String,
    val mappingId: String,
    val sourceBaseDir: String,
    val remoteBaseDir: String,
    val relativePath: String,
    val excludePatterns: List<String> = emptyList(),
    val preCommand: String? = null,
    val postCommand: String? = null,
    /** 1.1.3：上传前命令失败语义（FAIL=中止上传 / WARN=仅警告继续） */
    val preCommandFailurePolicy: CommandFailurePolicy = CommandFailurePolicy.FAIL,
    /** 1.1.3：上传后命令失败语义（FAIL=计入整体失败 / WARN=仅警告继续） */
    val postCommandFailurePolicy: CommandFailurePolicy = CommandFailurePolicy.FAIL
)
