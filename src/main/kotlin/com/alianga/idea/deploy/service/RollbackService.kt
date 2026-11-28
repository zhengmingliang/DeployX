package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.DeployXBundle
import com.alianga.idea.deploy.model.HistoryRecord
import com.alianga.idea.deploy.model.RollbackRecord
import com.alianga.idea.deploy.model.RollbackResult
import com.alianga.idea.deploy.ssh.SshConnection
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import java.io.ByteArrayOutputStream

/**
 * 回滚服务 - 负责执行部署回滚操作
 *
 * 功能：
 * 1. 检查历史记录是否可回滚
 * 2. 验证备份文件存在
 * 3. 执行 tar 解压恢复
 * 4. 记录回滚历史
 */
@Service(Service.Level.APP)
class RollbackService {

    companion object {
        private val LOG = Logger.getInstance(RollbackService::class.java)

        fun getInstance(): RollbackService =
            ApplicationManager.getApplication().getService(RollbackService::class.java)
    }

    /**
     * 1.1.3（docs/1.1.3-预计增强.md 3.3）：自动补偿 —— 立即使用本次部署的备份恢复服务器状态。
     *
     * 与手动回滚的差异：
     * - 不做回滚前再备份（服务器当前状态即失败部署现场，恢复时保留报告与日志）
     * - 不写独立回滚历史（补偿结果记录在本次部署的终态历史与步骤链中）
     * - 返回 (是否成功, 错误信息)；补偿失败由调用方升级提示并保留现场
     */
    fun compensate(
        server: com.alianga.idea.deploy.model.ServerConfig,
        backupFile: String,
        targetPath: String,
        log: (String) -> Unit
    ): Pair<Boolean, String?> {
        val connection = SshConnection(server)
        return try {
            if (!connection.connect()) {
                log(DeployXBundle.message("deploy.log.compensationConnectFailed"))
                return false to DeployXBundle.message("rollback.error.connectFailed")
            }
            try {
                val cmd = RollbackCommands.restore(backupFile, targetPath)
                log("$ $cmd")
                val result = connection.executeCommand(cmd)
                if (result.success) {
                    log(DeployXBundle.message("deploy.log.compensated", backupFile))
                    true to null
                } else {
                    log(DeployXBundle.message("deploy.log.compensationFailed", result.error.ifBlank { result.output }))
                    false to (result.error.ifBlank { result.output })
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            LOG.warn("Auto-compensation failed for backup $backupFile", e)
            log(DeployXBundle.message("deploy.log.compensationFailed", e.message ?: ""))
            false to (e.message ?: "compensation failed")
        }
    }

    /**
     * 检查一条历史记录是否可以回滚
     *
     * 可回滚条件：
     * 1. 记录类型为 DEPLOY 类型
     * 2. canRollback 标记为 true
     * 3. backupFilePath 不为空
     * 4. 服务器配置存在
     */
    fun canRollback(record: HistoryRecord): Boolean {
        if (record.type != HistoryRecord.OperationType.DEPLOY) return false
        if (!record.canRollback) return false
        if (record.backupFilePath.isBlank()) return false

        val server = ServerManager.getInstance().getServer(record.serverId) ?: return false
        return true
    }

    /**
     * 获取备份文件中的内容列表（用于确认对话框预览）
     */
    fun getBackupFileList(
        record: HistoryRecord,
        logCallback: ((String) -> Unit)? = null
    ): List<String> {
        val server = ServerManager.getInstance().getServer(record.serverId)
            ?: return emptyList()

        logCallback?.invoke(DeployXBundle.message("rollback.log.checkingBackupFile"))

        val connection = SshConnection(server)
        if (!connection.connect()) {
            logCallback?.invoke(DeployXBundle.message("rollback.error.connectFailed"))
            return emptyList()
        }

        return try {
            // 检查备份文件是否存在
            val checkResult = connection.executeCommand("test -f '${shellEscape(record.backupFilePath)}'")
            if (!checkResult.success) {
                logCallback?.invoke(DeployXBundle.message("rollback.error.backupNotFound", record.backupFilePath))
                return emptyList()
            }

            logCallback?.invoke(DeployXBundle.message("rollback.listingBackupContents"))

            // 列出备份文件内容（按扩展名分流：zip 用 unzip -l，tar 系列用 tar -t）
            val listResult = connection.executeCommand(
                RollbackCommands.listCommand(record.backupFilePath) + " | head -100"
            )
            if (!listResult.success) {
                logCallback?.invoke(DeployXBundle.message("rollback.error.listFailed", listResult.error ?: ""))
                return emptyList()
            }

            listResult.output.lines().filter { it.isNotBlank() }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * 执行回滚
     *
     * @param record 要回滚的历史记录
     * @param logCallback 日志回调
     * @param progressCallback 进度回调 (progress 0-100, message)
     */
    fun rollback(
        record: HistoryRecord,
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((progress: Int, message: String) -> Unit)? = null,
        /** 1.1.1：回滚选项（默认与旧版行为一致：不先备份、不执行后置命令） */
        options: RollbackCommands.Options = RollbackCommands.Options()
    ): RollbackResult {
        val startTime = System.currentTimeMillis()
        val logs = mutableListOf<String>()

        fun log(message: String) {
            LOG.info(message)
            logs.add(message)
            logCallback?.invoke(message)
        }

        log(DeployXBundle.message("rollback.log.starting"))
        progressCallback?.invoke(5, DeployXBundle.message("rollback.progress.validating"))

        // 1. 验证服务器配置
        val server = ServerManager.getInstance().getServer(record.serverId)
        if (server == null) {
            val error = DeployXBundle.message("rollback.error.serverNotFound", record.serverId)
            log(error)
            return RollbackResult(
                success = false,
                error = error,
                duration = System.currentTimeMillis() - startTime,
                logs = logs
            )
        }

        log(DeployXBundle.message("rollback.log.serverInfo", server.displayAddress))
        log(DeployXBundle.message("rollback.log.targetPath", record.targetPath))
        log(DeployXBundle.message("rollback.log.backupFile", record.backupFilePath))

        progressCallback?.invoke(10, DeployXBundle.message("rollback.progress.connecting"))

        // 2. 建立 SSH 连接
        val connection = SshConnection(server)
        if (!connection.connect()) {
            val error = DeployXBundle.message("rollback.error.connectFailed")
            log(error)
            return RollbackResult(
                success = false,
                error = error,
                duration = System.currentTimeMillis() - startTime,
                logs = logs
            )
        }

        return try {
            progressCallback?.invoke(20, DeployXBundle.message("rollback.progress.checkingBackup"))

            // 3. 验证备份文件存在
            val checkResult = connection.executeCommand("test -f '${shellEscape(record.backupFilePath)}'")
            if (!checkResult.success) {
                val error = DeployXBundle.message("rollback.error.backupNotFound", record.backupFilePath)
                log(error)
                RollbackResult(
                    success = false,
                    error = error,
                    duration = System.currentTimeMillis() - startTime,
                    logs = logs
                )
            } else {
                log(DeployXBundle.message("rollback.log.backupVerified"))
                progressCallback?.invoke(30, DeployXBundle.message("rollback.progress.listingFiles"))

                // 4. 获取备份文件列表（用于报告，按扩展名分流）
                val listResult = connection.executeCommand(RollbackCommands.listCommand(record.backupFilePath))
                val fileList = if (listResult.success) {
                    listResult.output.lines().filter { it.isNotBlank() }
                } else {
                    emptyList()
                }

                log(DeployXBundle.message("rollback.log.fileCount", fileList.size))
                progressCallback?.invoke(50, DeployXBundle.message("rollback.progress.extracting"))

                // 1.1.1：回滚也写一条历史记录（类型 rollback）
                var preArchive: String? = null
                var postRan = false
                fun addHistory(status: HistoryRecord.OperationStatus, report: String) =
                    HistoryManager.getInstance().addRecord(RollbackCommands.historyRecord(
                        record, status, System.currentTimeMillis() - startTime, preArchive, postRan, fileList,
                        report.ifBlank { logs.joinToString("\n") }))

                // 4.5 1.1.1：回滚前先备份当前状态（可选）
                if (options.backupFirst) {
                    val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(java.util.Date())
                    val archive = RollbackCommands.backupCurrentPath(record.backupFilePath, ts)
                    val cmd = RollbackCommands.backupCurrent(record.targetPath, archive)
                    log("$ $cmd")
                    val r = connection.executeCommand(cmd)
                    if (!r.success) {
                        val error = DeployXBundle.message("rollback.error.backupCurrentFailed", r.error ?: r.output)
                        log(error)
                        addHistory(HistoryRecord.OperationStatus.FAILED, "")
                        return RollbackResult(success = false, error = error, duration = System.currentTimeMillis() - startTime, logs = logs)
                    }
                    preArchive = archive
                    log(DeployXBundle.message("rollback.log.backupCurrentDone", archive))
                }

                // 5. 执行解压恢复
                log(DeployXBundle.message("rollback.log.extracting"))
                val extractResult = connection.executeCommand(
                    RollbackCommands.restore(record.backupFilePath, record.targetPath)
                )

                if (!extractResult.success) {
                    val error = DeployXBundle.message(
                        "rollback.error.extractFailed",
                        extractResult.error ?: extractResult.output
                    )
                    log(error)
                    addHistory(HistoryRecord.OperationStatus.FAILED, "")
                    RollbackResult(
                        success = false,
                        error = error,
                        duration = System.currentTimeMillis() - startTime,
                        logs = logs
                    )
                } else {
                    log(DeployXBundle.message("rollback.log.extractSuccess"))
                    // 1.1.1：回滚后执行上传后命令（可选）
                    // 1.1.3 2.4：后置命令失败 → 终态 PARTIAL_SUCCESS，不再误报全成功
                    var postFailed = false
                    if (options.runPostCommand && record.postCommand.isNotBlank()) {
                        val cmd = RollbackCommands.postCommand(record.targetPath, record.postCommand)
                        log("$ $cmd")
                        val r = connection.executeCommand(cmd)
                        postRan = true
                        if (r.success) {
                            log(r.output.trim())
                        } else {
                            postFailed = true
                            log(DeployXBundle.message("rollback.error.postFailed", r.error ?: r.output))
                        }
                    }
                    progressCallback?.invoke(90, DeployXBundle.message("rollback.progress.recording"))

                    val duration = System.currentTimeMillis() - startTime
                    val finalStatus =
                        if (postFailed) HistoryRecord.OperationStatus.PARTIAL_SUCCESS
                        else HistoryRecord.OperationStatus.SUCCESS

                    // 6. 生成报告
                    val report = generateRollbackReport(record, server, fileList, duration, logs, finalStatus)

                    // 7. 记录回滚历史
                    val rollbackRecord = RollbackRecord(
                        sourceDeployId = record.id,
                        serverId = record.serverId,
                        serverName = record.serverName,
                        serverAddress = record.serverAddress,
                        remoteTargetPath = record.targetPath,
                        backupFileUsed = record.backupFilePath,
                        rolledBackFiles = fileList,
                        status = finalStatus,
                        duration = duration,
                        reportText = report
                    )
                    HistoryManager.getInstance().addRollbackRecord(rollbackRecord)
                    addHistory(finalStatus, report)

                    progressCallback?.invoke(100, DeployXBundle.message("rollback.progress.completed"))
                    log(DeployXBundle.message("rollback.log.completed", duration))

                    RollbackResult(
                        success = true,
                        recordId = rollbackRecord.id,
                        rolledBackFiles = fileList,
                        duration = duration,
                        logs = logs,
                        reportText = report,
                        postCommandFailed = postFailed
                    )
                }
            }
        } catch (e: Exception) {
            val error = DeployXBundle.message("rollback.error.exception", e.message ?: "")
            log(error)
            RollbackResult(
                success = false,
                error = error,
                duration = System.currentTimeMillis() - startTime,
                logs = logs
            )
        } finally {
            connection.disconnect()
        }
    }

    /**
     * 生成回滚报告（1.1.3 2.4：状态按实际终态渲染，不再硬编码"成功"）
     */
    private fun generateRollbackReport(
        record: HistoryRecord,
        server: com.alianga.idea.deploy.model.ServerConfig,
        fileList: List<String>,
        duration: Long,
        logs: List<String>,
        status: HistoryRecord.OperationStatus
    ): String {
        val output = StringBuilder()
        output.append("# ").append(DeployXBundle.message("rollback.report.title")).append("\n\n")

        output.append("## ").append(DeployXBundle.message("rollback.report.basicInfo")).append("\n\n")
        output.append("- **").append(DeployXBundle.message("rollback.report.operationType")).append("**: ROLLBACK\n")
        output.append("- **").append(DeployXBundle.message("rollback.report.executionTime")).append("**: ").append(record.formattedDate).append("\n")
        output.append("- **").append(DeployXBundle.message("rollback.report.duration")).append("**: ").append("${duration}ms\n")
        val statusText = when (status) {
            HistoryRecord.OperationStatus.SUCCESS -> "✅ ${DeployXBundle.message("rollback.report.statusSuccess")}"
            HistoryRecord.OperationStatus.PARTIAL_SUCCESS -> "◐ ${DeployXBundle.message("toolwindow.history.detail.statusPartial")}"
            HistoryRecord.OperationStatus.FAILED -> "❌ ${DeployXBundle.message("rollback.report.statusFailed")}"
            HistoryRecord.OperationStatus.CANCELLED -> "⊘ ${DeployXBundle.message("toolwindow.history.detail.statusCancelled")}"
        }
        output.append("- **").append(DeployXBundle.message("rollback.report.status")).append("**: ").append(statusText).append("\n\n")

        output.append("## ").append(DeployXBundle.message("rollback.report.details")).append("\n\n")
        output.append("- **").append(DeployXBundle.message("rollback.report.sourceDeploy")).append("**: ").append(record.id).append("\n")
        output.append("- **").append(DeployXBundle.message("rollback.report.server")).append("**: ").append(record.serverName).append(" (").append(server.displayAddress).append(")\n")
        output.append("- **").append(DeployXBundle.message("rollback.report.remoteTargetPath")).append("**: ").append(record.targetPath).append("\n")
        output.append("- **").append(DeployXBundle.message("rollback.report.backupFileUsed")).append("**: ").append(record.backupFilePath).append("\n\n")

        output.append("## ").append(DeployXBundle.message("rollback.report.restoredFiles")).append(" (").append(fileList.size).append(")\n\n")
        if (fileList.isEmpty()) {
            output.append("- *").append(DeployXBundle.message("rollback.report.noFiles")).append("*\n")
        } else {
            fileList.take(50).forEach { file ->
                output.append("- ").append(file).append("\n")
            }
            if (fileList.size > 50) {
                output.append("- ... ").append(DeployXBundle.message("rollback.report.moreFiles", fileList.size - 50)).append("\n")
            }
        }

        output.append("\n## ").append(DeployXBundle.message("rollback.report.executionLog")).append("\n\n")
        output.append("```\n")
        logs.takeLast(100).forEach { line ->
            output.append(line).append("\n")
        }
        output.append("```\n")

        return output.toString()
    }

    /**
     * Shell 路径转义，防止路径中的特殊字符（如空格、单引号等导致命令执行失败
     */
    private fun shellEscape(path: String): String {
        return path.replace("'", "'\\''")
    }
}
