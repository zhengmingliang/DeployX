package com.alianga.idea.deploy.model

/**
 * 部署请求
 */
data class DeployRequest(
    val localPath: String,
    val serverId: String,
    val remotePath: String,
    /** 备份目录（备份到哪里） */
    val backupDir: String? = null,
    /** 备份源（备份什么，可选，不填则自动推断） */
    val backupSource: String? = null,
    val unzipDest: String? = null,
    val excludePatterns: List<String> = emptyList(),
    /** 上传前在远程服务器执行的命令 */
    val preCommand: String? = null,
    /** 上传后在远程服务器执行的命令 */
    val postCommand: String? = null,
    /** 1.1.3：上传前命令失败语义（FAIL=中止部署 / WARN=仅警告继续） */
    val preCommandFailurePolicy: CommandFailurePolicy = CommandFailurePolicy.FAIL,
    /** 1.1.3：上传后命令失败语义（FAIL=计入整体失败 / WARN=仅警告继续） */
    val postCommandFailurePolicy: CommandFailurePolicy = CommandFailurePolicy.FAIL
)
