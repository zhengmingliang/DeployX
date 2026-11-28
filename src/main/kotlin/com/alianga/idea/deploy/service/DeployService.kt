package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.DeployXBundle
import com.alianga.idea.deploy.model.*
import com.alianga.idea.deploy.ssh.RsyncWrapper
import com.alianga.idea.deploy.ssh.SshConnection
import com.alianga.idea.deploy.util.ScriptRefResolver
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import java.io.File
import java.util.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * 部署服务 - 负责完整部署流程（备份 + 上传 + 解压）
 */
@Service
class DeployService {

    companion object {
        private val LOG = Logger.getInstance(DeployService::class.java)

        fun getInstance(): DeployService =
            ApplicationManager.getApplication().getService(DeployService::class.java)
    }

    data class UploadGroupKey(
        val serverId: String,
        val mappingId: String,
        val sourceBaseDir: String,
        val remoteBaseDir: String,
        val excludePatterns: List<String>,
        val preCommand: String?,
        val postCommand: String?,
        val preCommandFailurePolicy: CommandFailurePolicy = CommandFailurePolicy.FAIL,
        val postCommandFailurePolicy: CommandFailurePolicy = CommandFailurePolicy.FAIL
    )

    data class DeployGroupKey(
        val serverId: String,
        val mappingId: String,
        val sourceBaseDir: String,
        val remoteBaseDir: String,
        val excludePatterns: List<String>,
        val backupDir: String?,
        val backupSource: String?,
        val unzipDest: String?,
        val preCommand: String?,
        val postCommand: String?,
        val preCommandFailurePolicy: CommandFailurePolicy = CommandFailurePolicy.FAIL,
        val postCommandFailurePolicy: CommandFailurePolicy = CommandFailurePolicy.FAIL
    )

    data class DownloadGroupKey(
        val serverId: String,
        val mappingId: String,
        val localBaseDir: String,
        val remoteBaseDir: String,
        val excludePatterns: List<String>
    )

    private val transferService = TransferService.getInstance()

    /**
     * Upload-only 批量上传。按 server/mapping/root/excludes/commands 分组，使用 rsync --files-from 合并上传。
     */
    fun uploadBatch(
        items: List<UploadItem>,
        dryRun: Boolean = false,
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        serverLogCallback: ((serverId: String, line: String) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): List<SyncResult> {
        if (items.isEmpty()) return emptyList()

        val groups = items.groupBy {
            UploadGroupKey(
                serverId = it.serverId,
                mappingId = it.mappingId,
                sourceBaseDir = it.sourceBaseDir.trimEnd('/'),
                remoteBaseDir = it.remoteBaseDir.trimEnd('/'),
                excludePatterns = it.excludePatterns,
                preCommand = it.preCommand,
                postCommand = it.postCommand,
                preCommandFailurePolicy = it.preCommandFailurePolicy,
                postCommandFailurePolicy = it.postCommandFailurePolicy
            )
        }

        val results = Collections.synchronizedList(mutableListOf<SyncResult>())
        // 多服务器分组并行执行（每组内部串行，不同服务器并行）
        if (groups.size > 1) {
            val executor = Executors.newFixedThreadPool(groups.size.coerceAtMost(4))
            val latch = CountDownLatch(groups.size)
            groups.forEach { (key, groupItems) ->
                executor.submit {
                    try {
                        processUploadGroup(key, groupItems, results, serverLogCallback, logCallback, progressCallback, dryRun, cancelToken)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            latch.await()
            executor.shutdown()
        } else {
            groups.forEach { (key, groupItems) ->
                processUploadGroup(key, groupItems, results, serverLogCallback, logCallback, progressCallback, dryRun, cancelToken)
            }
        }

        return results
    }

    /**
     * 处理单个上传分组（从 uploadBatch 抽取，支持并行调用）。
     */
    private fun processUploadGroup(
        key: UploadGroupKey,
        groupItems: List<UploadItem>,
        results: MutableList<SyncResult>,
        serverLogCallback: ((serverId: String, line: String) -> Unit)?,
        logCallback: ((String) -> Unit)?,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)?,
        dryRun: Boolean,
        cancelToken: DeployCancelToken? = null
    ) {
        cancelToken?.throwIfCancelled()
        val groupLog: (String) -> Unit = { line ->
            if (serverLogCallback != null) serverLogCallback.invoke(key.serverId, line) else logCallback?.invoke(line)
        }
        val server = ServerManager.getInstance().getServer(key.serverId)
        if (server == null) {
            val result = SyncResult(false, error = DeployXBundle.message("deploy.error.serverNotFound", key.serverId))
            results.add(result)
            groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
            return
        }

        val startTime = System.currentTimeMillis()
        groupLog(DeployXBundle.message(if (dryRun) "deploy.log.previewGroupHeader" else "deploy.log.uploadGroupHeader"))
        groupLog(DeployXBundle.message("deploy.log.server", server.displayAddress))
        groupLog(DeployXBundle.message("deploy.log.pushDirection"))
        groupLog(DeployXBundle.message("deploy.log.localRootDir", key.sourceBaseDir))
        groupLog(DeployXBundle.message("deploy.log.remoteRootDir", key.remoteBaseDir))
        groupLog(DeployXBundle.message("deploy.log.fileCount", groupItems.size))

        // LOCAL 服务器：跳过 SSH 命令执行，直接走本地拷贝（TransferService 内部分流）
        val isLocal = server.isLocal
        val sshConnection = if (!isLocal && !dryRun && (!key.preCommand.isNullOrBlank() || !key.postCommand.isNullOrBlank())) {
            SshConnection(server)
        } else null

        // 1.1.1：记录各步骤真实结果
        val steps = linkedMapOf<String, String>()
        try {
            if (sshConnection != null) {
                groupLog(DeployXBundle.message("deploy.log.connectingServerForCommand", server.displayAddress))
                val connectResult = sshConnection.connectWithDetails()
                if (!connectResult.success) {
                    val errorDetail = if (connectResult.exceptionClass != null) " (${connectResult.exceptionClass})" else ""
                    val result = SyncResult(false, error = DeployXBundle.message("deploy.error.cannotConnectForCommand", "${server.displayAddress}$errorDetail"))
                    results.add(result)
                    groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
                    if (connectResult.errorMessage != null) {
                        groupLog(DeployXBundle.message("deploy.log.detail", connectResult.errorMessage))
                    }
                    return
                }
            }

            // LOCAL 服务器跳过远程前置命令；SSH 服务器执行前置命令
            if (!isLocal && !dryRun && !key.preCommand.isNullOrBlank()) {
                cancelToken?.throwIfCancelled()
                val resolvedPreCommand = ScriptRefResolver.resolve(key.preCommand, server, key.remoteBaseDir)
                groupLog(DeployXBundle.message("deploy.log.preCommand", resolvedPreCommand))
                val conn = sshConnection ?: return
                var streamedPre = false
                val preResult = conn.executeCommand(
                    command = resolvedPreCommand,
                    cancelToken = cancelToken,
                    onOutputLine = { line ->
                        if (line.isNotBlank()) {
                            streamedPre = true
                            groupLog(DeployXBundle.message("deploy.log.preOutput", line))
                        }
                    }
                )
                steps["pre"] = if (preResult.success) "ok" else "fail"
                if (!streamedPre && preResult.output.isNotBlank()) groupLog(DeployXBundle.message("deploy.log.preOutput", preResult.output.trim()))
                if (!preResult.success) {
                    // 1.1.3：FAIL 策略下前置命令失败即中止上传，不再继续写服务器
                    if (key.preCommandFailurePolicy == CommandFailurePolicy.FAIL) {
                        groupLog(DeployXBundle.message("deploy.log.preCommandAborted", preResult.exitCode, preResult.error))
                        val result = SyncResult(
                            false,
                            duration = System.currentTimeMillis() - startTime,
                            error = DeployXBundle.message("deploy.error.preCommandAborted", preResult.exitCode, preResult.error)
                        )
                        results.add(result)
                        if (!dryRun) {
                            saveUploadGroupHistory(key, groupItems, result, result.duration, HistoryRecord.OperationStatus.FAILED, steps)
                        }
                        return
                    }
                    groupLog(DeployXBundle.message("deploy.log.preCommandFailedBatch", preResult.exitCode, preResult.error))
                }
            } else if (isLocal && !dryRun && (!key.preCommand.isNullOrBlank() || !key.postCommand.isNullOrBlank())) {
                groupLog(DeployXBundle.message("deploy.log.skipCommandsForLocal"))
            }

            cancelToken?.throwIfCancelled()
            val relativePaths = groupItems.map { item ->
                if (item.isDirectory) item.relativePath.trimEnd('/') + "/" else item.relativePath.trim('/')
            }.filter { it.isNotBlank() }

            val result = TransferService.getInstance().transferFilesFrom(
                sourceBaseDir = key.sourceBaseDir,
                remoteBaseDir = key.remoteBaseDir,
                relativePaths = relativePaths,
                serverConfig = server,
                options = SyncOptions(excludePatterns = key.excludePatterns, dryRun = dryRun),
                logCallback = groupLog,
                progressCallback = progressCallback,
                cancelToken = cancelToken
            )

            val resultWithReport = result.copy(
                reportGroup = ReportBuilder.buildReportGroup(
                    server = server,
                    sourceBaseDir = key.sourceBaseDir,
                    remoteBaseDir = key.remoteBaseDir,
                    localPaths = groupItems.map { it.localPath },
                    relativePaths = relativePaths,
                    success = result.success,
                    duration = result.duration,
                    totalSize = result.totalSize,
                    output = result.output,
                    transferredFileList = result.transferredFileList
                )
            )
            results.add(resultWithReport)
            steps["upload"] = if (resultWithReport.success) "ok" else "fail"

            if (!isLocal && !dryRun && !key.postCommand.isNullOrBlank()) {
                cancelToken?.throwIfCancelled()
                val resolvedPostCommand = ScriptRefResolver.resolve(key.postCommand, server, key.remoteBaseDir)
                groupLog(DeployXBundle.message("deploy.log.postCommand", resolvedPostCommand))
                val conn = sshConnection ?: return
                var streamedPost = false
                val postResult = conn.executeCommand(
                    command = resolvedPostCommand,
                    cancelToken = cancelToken,
                    onOutputLine = { line ->
                        if (line.isNotBlank()) {
                            streamedPost = true
                            groupLog(DeployXBundle.message("deploy.log.postOutput", line))
                        }
                    }
                )
                steps["post"] = if (postResult.success) "ok" else "fail"
                if (!streamedPost && postResult.output.isNotBlank()) groupLog(DeployXBundle.message("deploy.log.postOutput", postResult.output.trim()))
                if (!postResult.success && key.postCommandFailurePolicy == CommandFailurePolicy.FAIL) {
                    // 1.1.3：FAIL 策略下后置命令失败计入整体失败，结果与历史不得显示成功
                    groupLog(DeployXBundle.message("deploy.log.postCommandFailedOverall", postResult.exitCode, postResult.error))
                    val failedResult = resultWithReport.copy(
                        success = false,
                        error = DeployXBundle.message("deploy.error.postCommandFailed", postResult.exitCode, postResult.error)
                    )
                    results.add(failedResult)
                    saveUploadGroupHistory(key, groupItems, failedResult, System.currentTimeMillis() - startTime, HistoryRecord.OperationStatus.FAILED, steps)
                    return
                }
                if (!postResult.success) groupLog(DeployXBundle.message("deploy.log.postCommandFailedBatch", postResult.exitCode, postResult.error))
            }

            // 仅在实际同步/推送（非 dry-run 预览）成功/失败后记录历史；预览不写历史
            // 1.1.1：移到后置命令之后，步骤链能记录后置命令的真实结果
            if (!dryRun) {
                val duration = System.currentTimeMillis() - startTime
                val status = if (resultWithReport.success) HistoryRecord.OperationStatus.SUCCESS else HistoryRecord.OperationStatus.FAILED
                saveUploadGroupHistory(key, groupItems, resultWithReport, duration, status, steps)
            }
        } catch (e: DeployCancelledException) {
            groupLog(DeployXBundle.message("toolwindow.log.aborted"))
            results.add(SyncResult(false, duration = System.currentTimeMillis() - startTime, error = DeployXBundle.message("transfer.cancelled")))
        } finally {
            sshConnection?.disconnect()
        }
    }

    /**
     * Download-only 批量下载。按 server/mapping/root/excludes 分组，使用 rsync --files-from 合并下载。
     */
    fun downloadBatch(
        items: List<DownloadItem>,
        dryRun: Boolean = false,
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        serverLogCallback: ((serverId: String, line: String) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): List<SyncResult> {
        if (items.isEmpty()) return emptyList()

        val groups = items.groupBy {
            DownloadGroupKey(
                serverId = it.serverId,
                mappingId = it.mappingId,
                localBaseDir = it.localBaseDir.trimEnd('/'),
                remoteBaseDir = it.remoteBaseDir.trimEnd('/'),
                excludePatterns = it.excludePatterns
            )
        }

        val results = Collections.synchronizedList(mutableListOf<SyncResult>())
        // 多服务器分组并行执行（每组内部串行，不同服务器并行）
        if (groups.size > 1) {
            val executor = Executors.newFixedThreadPool(groups.size.coerceAtMost(4))
            val latch = CountDownLatch(groups.size)
            groups.forEach { (key, groupItems) ->
                executor.submit {
                    try {
                        processDownloadGroup(key, groupItems, results, serverLogCallback, logCallback, progressCallback, dryRun, cancelToken)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            latch.await()
            executor.shutdown()
        } else {
            groups.forEach { (key, groupItems) ->
                processDownloadGroup(key, groupItems, results, serverLogCallback, logCallback, progressCallback, dryRun, cancelToken)
            }
        }
        return results
    }

    private fun processDownloadGroup(
        key: DownloadGroupKey,
        groupItems: List<DownloadItem>,
        results: MutableList<SyncResult>,
        serverLogCallback: ((serverId: String, line: String) -> Unit)?,
        logCallback: ((String) -> Unit)?,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)?,
        dryRun: Boolean,
        cancelToken: DeployCancelToken? = null
    ) {
        cancelToken?.throwIfCancelled()
        val server = ServerManager.getInstance().getServer(key.serverId)
        if (server == null) {
            results.add(SyncResult(false, error = DeployXBundle.message("deploy.error.serverNotFound", key.serverId)))
            return
        }

        fun groupLog(line: String) {
            serverLogCallback?.invoke(key.serverId, line)
            logCallback?.invoke(line)
        }

        groupLog(DeployXBundle.message("deploy.log.downloadGroupHeader"))
        groupLog(DeployXBundle.message("deploy.log.server", server.displayAddress))
        groupLog(DeployXBundle.message("deploy.log.pullDirection"))
        groupLog(DeployXBundle.message("deploy.log.pullRemoteSource", key.remoteBaseDir))
        groupLog(DeployXBundle.message("deploy.log.pullLocalTarget", key.localBaseDir))
        groupLog(DeployXBundle.message("deploy.log.fileCount", groupItems.size))

        val relativePaths = groupItems.map { it.relativePath }
        val options = SyncOptions(
            direction = SyncDirection.PULL,
            excludePatterns = key.excludePatterns,
            dryRun = dryRun
        )

        val startTime = System.currentTimeMillis()
        try {
            cancelToken?.throwIfCancelled()
            val syncResult = transferService.downloadFilesFrom(
                localBaseDir = key.localBaseDir,
                remoteBaseDir = key.remoteBaseDir,
                relativePaths = relativePaths,
                serverConfig = server,
                options = options,
                logCallback = { groupLog(it) },
                progressCallback = progressCallback,
                cancelToken = cancelToken
            )
            results.add(syncResult)

            // 仅在实际拉取（非 dry-run 预览）成功/失败后记录历史；预览不写历史
            if (!dryRun) {
                val duration = System.currentTimeMillis() - startTime
                val status = if (syncResult.success) HistoryRecord.OperationStatus.SUCCESS else HistoryRecord.OperationStatus.FAILED
                saveDownloadGroupHistory(key, groupItems, syncResult, duration, status,
                    linkedMapOf("upload" to if (syncResult.success) "ok" else "fail"))
                // 拉取成功后刷新本地 VFS，让项目树/编辑器立即看到新文件（此前拉取后不刷新）
                if (syncResult.success) {
                    refreshLocalVfs(key.localBaseDir, relativePaths)
                }
            }
        } catch (e: DeployCancelledException) {
            groupLog(DeployXBundle.message("toolwindow.log.aborted"))
            results.add(SyncResult(false, duration = System.currentTimeMillis() - startTime, error = DeployXBundle.message("transfer.cancelled")))
        }
    }

    /**
     * 完整部署的批量分组执行：每组 pre/backup/upload/unzip/post 各执行一次。
     */
    fun deployBatch(
        items: List<DeployItem>,
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        serverLogCallback: ((serverId: String, line: String) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): List<DeployResult> {
        if (items.isEmpty()) return emptyList()
        val groups = items.groupBy {
            DeployGroupKey(
                serverId = it.serverId,
                mappingId = it.mappingId,
                sourceBaseDir = it.sourceBaseDir.trimEnd('/'),
                remoteBaseDir = it.remoteBaseDir.trimEnd('/'),
                excludePatterns = it.excludePatterns,
                backupDir = it.backupDir?.trimEnd('/'),
                backupSource = it.backupSource?.trimEnd('/'),
                unzipDest = it.unzipDest?.trimEnd('/'),
                preCommand = it.preCommand?.ifBlank { null },
                postCommand = it.postCommand?.ifBlank { null },
                preCommandFailurePolicy = it.preCommandFailurePolicy,
                postCommandFailurePolicy = it.postCommandFailurePolicy
            )
        }

        val results = mutableListOf<DeployResult>()
        groups.forEach { (key, groupItems) ->
            // 每个分组开始前检查取消状态
            if (cancelToken?.isCancelled() == true) {
                groupLog(serverLogCallback, logCallback, key.serverId, DeployXBundle.message("toolwindow.log.aborted"))
                return@forEach
            }
            val groupLog: (String) -> Unit = { line ->
                if (serverLogCallback != null) serverLogCallback.invoke(key.serverId, line) else logCallback?.invoke(line)
            }
            val startTime = System.currentTimeMillis()
            val taskId = UUID.randomUUID().toString().substring(0, 8)
            val server = ServerManager.getInstance().getServer(key.serverId)
            if (server == null) {
                val result = DeployResult(false, taskId = taskId, error = DeployXBundle.message("deploy.error.serverNotFound", key.serverId))
                results.add(result)
                groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
                return@forEach
            }

            val isLocal = server.isLocal
            groupLog(DeployXBundle.message("deploy.log.deployGroupHeader", taskId))
            groupLog(DeployXBundle.message("deploy.log.server", server.displayAddress))
            groupLog(DeployXBundle.message("deploy.log.localRootDir", key.sourceBaseDir))
            groupLog(DeployXBundle.message("deploy.log.remoteRootDir", key.remoteBaseDir))
            groupLog(DeployXBundle.message("deploy.log.fileCount", groupItems.size))

            // LOCAL 服务器跳过所有 SSH 相关步骤；SSH 服务器按需建立连接
            val needsSshConnection = !isLocal && (
                !key.preCommand.isNullOrBlank() ||
                    !key.backupDir.isNullOrBlank() ||
                    !key.unzipDest.isNullOrBlank() ||
                    !key.postCommand.isNullOrBlank()
            )

            // 相对路径预处理
            val relativePaths = groupItems.map { item ->
                if (item.isDirectory) item.relativePath.trimEnd('/') + "/" else item.relativePath.trim('/')
            }.filter { it.isNotBlank() }

            // LOCAL 服务器跳过 SSH 命令告警
            if (isLocal && (!key.preCommand.isNullOrBlank() || !key.postCommand.isNullOrBlank())) {
                groupLog(DeployXBundle.message("deploy.log.skipCommandsForLocal"))
            }

            // 先建立 SSH 连接（如果需要），确保连接可用后再上传
            val sshConnection = if (needsSshConnection) {
                groupLog(DeployXBundle.message("deploy.log.connectingServer", server.displayAddress))
                val conn = SshConnection(server)
                val connectResult = conn.connectWithDetails()
                if (!connectResult.success) {
                    val errorDetail = if (connectResult.exceptionClass != null) " (${connectResult.exceptionClass})" else ""
                    val result = DeployResult(
                        false,
                        taskId = taskId,
                        error = DeployXBundle.message("deploy.error.cannotConnectToServer", "${server.displayAddress}$errorDetail"),
                        duration = System.currentTimeMillis() - startTime
                    )
                    results.add(result)
                    groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
                    if (connectResult.errorMessage != null) {
                        groupLog(DeployXBundle.message("deploy.log.detail", connectResult.errorMessage))
                    }
                    return@forEach
                }
                groupLog(DeployXBundle.message("deploy.log.sshConnected"))
                conn
            } else null

            // 1.1.1：记录各步骤真实结果
            val steps = linkedMapOf<String, String>()
            try {
                // 步骤 1: 上传前命令（在备份和上传之前执行）
                if (!isLocal && !key.preCommand.isNullOrBlank()) {
                    cancelToken?.throwIfCancelled()
                    val resolvedPreCommand = ScriptRefResolver.resolve(key.preCommand, server, key.remoteBaseDir)
                    groupLog(DeployXBundle.message("deploy.log.preCommand", resolvedPreCommand))
                    val conn = sshConnection ?: return@forEach
                    var streamedPre = false
                    val preResult = conn.executeCommand(
                        command = resolvedPreCommand,
                        cancelToken = cancelToken,
                        onOutputLine = { line ->
                            if (line.isNotBlank()) {
                                streamedPre = true
                                groupLog(DeployXBundle.message("deploy.log.preOutput", line))
                            }
                        }
                    )
                    steps["pre"] = if (preResult.success) "ok" else "fail"
                    if (!streamedPre && preResult.output.isNotBlank()) groupLog(DeployXBundle.message("deploy.log.preOutput", preResult.output.trim()))
                    if (!preResult.success) {
                        // 1.1.3：FAIL 策略下前置命令失败即终止部署，备份和上传均不得执行
                        if (key.preCommandFailurePolicy == CommandFailurePolicy.FAIL) {
                            groupLog(DeployXBundle.message("deploy.log.preCommandAborted", preResult.exitCode, preResult.error))
                            val error = DeployXBundle.message("deploy.error.preCommandAborted", preResult.exitCode, preResult.error)
                            val result = DeployResult(
                                false,
                                taskId = taskId,
                                error = error,
                                duration = System.currentTimeMillis() - startTime
                            )
                            results.add(result)
                            saveGroupHistory(key, groupItems, SyncResult(false, error = error), result.duration, HistoryRecord.OperationStatus.FAILED, steps = steps)
                            return@forEach
                        }
                        groupLog(DeployXBundle.message("deploy.log.preCommandExecuteFailed", preResult.exitCode, preResult.error))
                    } else {
                        groupLog(DeployXBundle.message("deploy.log.preCommandSuccess"))
                    }
                }

                // 步骤 2: 备份（在上传之前执行，确保备份的是旧版本）-- LOCAL 服务器跳过
                var backupPath: String? = null
                val backupDir = key.backupDir
                if (!isLocal && sshConnection != null && !backupDir.isNullOrBlank()) {
                    cancelToken?.throwIfCancelled()
                    val backupResult = if (!key.backupSource.isNullOrBlank()) {
                        groupLog(DeployXBundle.message("deploy.log.backupConfigSource", if (needsSshConnection) 4 else 2, key.backupSource, backupDir))
                        BackupService.doBackup(sshConnection, key.backupSource, backupDir, groupLog, cancelToken)
                    } else {
                        groupLog(DeployXBundle.message("deploy.log.backupSelectedFiles", if (needsSshConnection) 4 else 2, backupDir))
                        BackupService.doBackupSelected(sshConnection, key.remoteBaseDir, groupItems.map { it.relativePath }, backupDir, groupLog, cancelToken)
                    }
                    steps["backup"] = when { !backupResult.success -> "fail"; backupResult.path != null -> "ok"; else -> "skip" }
                    if (!backupResult.success) {
                        val result = DeployResult(
                            false,
                            taskId = taskId,
                            error = DeployXBundle.message("deploy.error.backupFailed", backupResult.error ?: ""),
                            duration = System.currentTimeMillis() - startTime
                        )
                        results.add(result)
                        groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
                        return@forEach
                    }
                    backupPath = backupResult.path
                } else if (isLocal) {
                    groupLog(DeployXBundle.message("deploy.log.skipBackup", if (needsSshConnection) 4 else 2))
                } else {
                    groupLog(DeployXBundle.message("deploy.log.skipBackup", if (needsSshConnection) 4 else 2))
                }

                // 步骤 3: 上传文件（使用 rsync 命令；LOCAL 服务器走本地拷贝）
                cancelToken?.throwIfCancelled()
                val uploadStep = if (needsSshConnection) 2 else 1
                groupLog(DeployXBundle.message("deploy.log.batchUpload", uploadStep, if (needsSshConnection) 4 else 2))
                val syncResult = TransferService.getInstance().transferFilesFrom(
                    sourceBaseDir = key.sourceBaseDir,
                    remoteBaseDir = key.remoteBaseDir,
                    relativePaths = relativePaths,
                    serverConfig = server,
                    options = SyncOptions(excludePatterns = key.excludePatterns),
                    logCallback = groupLog,
                    progressCallback = progressCallback,
                    cancelToken = cancelToken
                )
                steps["upload"] = if (syncResult.success) "ok" else "fail"
                if (!syncResult.success) {
                    val result = DeployResult(
                        false,
                        taskId = taskId,
                        backupPath = backupPath,
                        error = DeployXBundle.message("deploy.error.uploadFailed", syncResult.error ?: ""),
                        duration = System.currentTimeMillis() - startTime
                    )
                    results.add(result)
                    groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
                    return@forEach
                }
                groupLog(DeployXBundle.message("deploy.log.uploadComplete"))

                // 如果不需要 SSH 连接（LOCAL 服务器或无 SSH 步骤），直接完成
                if (!needsSshConnection) {
                    val duration = System.currentTimeMillis() - startTime
                    groupLog(DeployXBundle.message("deploy.log.deployGroupComplete", duration))
                    val reportGroup = ReportBuilder.buildReportGroup(
                        server = server,
                        sourceBaseDir = key.sourceBaseDir,
                        remoteBaseDir = key.remoteBaseDir,
                        localPaths = groupItems.map { it.localPath },
                        relativePaths = groupItems.map { it.relativePath },
                        success = true,
                        duration = duration,
                        totalSize = syncResult.totalSize,
                        output = syncResult.output,
                        transferredFileList = syncResult.transferredFileList
                    )
                    val result = DeployResult(
                        success = true,
                        taskId = taskId,
                        transferredFiles = syncResult.transferredFiles,
                        totalSize = syncResult.totalSize,
                        duration = duration,
                        reportGroup = reportGroup
                    )
                    results.add(result)
                    saveGroupHistory(key, groupItems, syncResult, duration, HistoryRecord.OperationStatus.SUCCESS, steps = steps)
                    return@forEach
                }

                // 步骤 4: 解压（1.1.1：支持 zip/tar.gz/tgz/tar 等多种格式，多压缩包逐个解压，不再直接报错中止）
                if (!key.unzipDest.isNullOrBlank()) {
                    cancelToken?.throwIfCancelled()
                    val archiveItems = groupItems.filter { BackupService.archiveCommandFor(it.relativePath) != null }
                    when {
                        archiveItems.isEmpty() -> groupLog(DeployXBundle.message("deploy.log.skipUnzipNoZip"))
                        else -> {
                            val conn = sshConnection ?: return@forEach
                            var allExtracted = true
                            var firstError = ""
                            for (item in archiveItems) {
                                cancelToken?.throwIfCancelled()
                                val remoteArchive = RemotePathUtils.joinRemotePath(key.remoteBaseDir, item.relativePath)
                                groupLog(DeployXBundle.message("deploy.log.unzipRemoteFile", remoteArchive, key.unzipDest))
                                val unzipResult = BackupService.doUnzip(conn, remoteArchive, key.unzipDest, cancelToken)
                                if (!unzipResult.success) {
                                    allExtracted = false
                                    firstError = unzipResult.error ?: ""
                                    break
                                }
                            }
                            steps["unzip"] = if (allExtracted) "ok" else "fail"
                            if (!allExtracted) {
                                val result = DeployResult(
                                    false,
                                    taskId = taskId,
                                    backupPath = backupPath,
                                    transferredFiles = syncResult.transferredFiles,
                                    totalSize = syncResult.totalSize,
                                    error = DeployXBundle.message("deploy.error.unzipFailed", firstError),
                                    duration = System.currentTimeMillis() - startTime
                                )
                                results.add(result)
                                groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
                                return@forEach
                            }
                            groupLog(DeployXBundle.message("deploy.log.unzipSuccess", key.unzipDest))
                        }
                    }
                } else {
                    groupLog(DeployXBundle.message("deploy.log.skipUnzipNoDest"))
                }

                // 步骤 5: 上传后命令
                if (!key.postCommand.isNullOrBlank()) {
                    cancelToken?.throwIfCancelled()
                    val resolvedPostCommand = ScriptRefResolver.resolve(key.postCommand, server, key.remoteBaseDir)
                    groupLog(DeployXBundle.message("deploy.log.postCommand", resolvedPostCommand))
                    val conn = sshConnection ?: return@forEach
                    var streamedPost = false
                    val postResult = conn.executeCommand(
                        command = resolvedPostCommand,
                        cancelToken = cancelToken,
                        onOutputLine = { line ->
                            if (line.isNotBlank()) {
                                streamedPost = true
                                groupLog(DeployXBundle.message("deploy.log.postOutput", line))
                            }
                        }
                    )
                    steps["post"] = if (postResult.success) "ok" else "fail"
                    if (!streamedPost && postResult.output.isNotBlank()) groupLog(DeployXBundle.message("deploy.log.postOutput", postResult.output.trim()))
                    if (!postResult.success && key.postCommandFailurePolicy == CommandFailurePolicy.FAIL) {
                        // 1.1.3：FAIL 策略下后置命令失败计入整体失败，通知、结果、历史和报告均不得显示完整成功
                        groupLog(DeployXBundle.message("deploy.log.postCommandFailedOverall", postResult.exitCode, postResult.error))
                        val duration = System.currentTimeMillis() - startTime
                        val error = DeployXBundle.message("deploy.error.postCommandFailed", postResult.exitCode, postResult.error)
                        val reportGroup = ReportBuilder.buildReportGroup(
                            server = server,
                            sourceBaseDir = key.sourceBaseDir,
                            remoteBaseDir = key.remoteBaseDir,
                            localPaths = groupItems.map { it.localPath },
                            relativePaths = groupItems.map { it.relativePath },
                            success = false,
                            duration = duration,
                            totalSize = syncResult.totalSize,
                            output = syncResult.output,
                            transferredFileList = syncResult.transferredFileList,
                            backupPath = backupPath
                        )
                        val result = DeployResult(
                            false,
                            taskId = taskId,
                            backupPath = backupPath,
                            transferredFiles = syncResult.transferredFiles,
                            totalSize = syncResult.totalSize,
                            duration = duration,
                            error = error,
                            reportGroup = reportGroup
                        )
                        results.add(result)
                        saveGroupHistory(key, groupItems, syncResult, duration, HistoryRecord.OperationStatus.FAILED, backupPath, steps)
                        return@forEach
                    }
                    if (!postResult.success) groupLog(DeployXBundle.message("deploy.log.postCommandExecuteFailed", postResult.exitCode, postResult.error))
                    else groupLog(DeployXBundle.message("deploy.log.postCommandSuccess"))
                }

                val duration = System.currentTimeMillis() - startTime
                groupLog(DeployXBundle.message("deploy.log.deployGroupComplete", duration))
                val reportGroup = ReportBuilder.buildReportGroup(
                    server = server,
                    sourceBaseDir = key.sourceBaseDir,
                    remoteBaseDir = key.remoteBaseDir,
                    localPaths = groupItems.map { it.localPath },
                    relativePaths = groupItems.map { it.relativePath },
                    success = true,
                    duration = duration,
                    totalSize = syncResult.totalSize,
                    output = syncResult.output,
                    transferredFileList = syncResult.transferredFileList,
                    backupPath = backupPath
                )
                val result = DeployResult(
                    success = true,
                    taskId = taskId,
                    backupPath = backupPath,
                    transferredFiles = syncResult.transferredFiles,
                    totalSize = syncResult.totalSize,
                    duration = duration,
                    reportGroup = reportGroup
                )
                results.add(result)
                saveGroupHistory(key, groupItems, syncResult, duration, HistoryRecord.OperationStatus.SUCCESS, backupPath, steps)
            } catch (e: DeployCancelledException) {
                groupLog(DeployXBundle.message("toolwindow.log.aborted"))
                val result = DeployResult(
                    false,
                    taskId = taskId,
                    error = DeployXBundle.message("deploy.error.cancelled"),
                    duration = System.currentTimeMillis() - startTime
                )
                results.add(result)
            } catch (e: Exception) {
                LOG.error("Batch deploy group failed", e)
                val result = DeployResult(false, taskId = taskId, error = DeployXBundle.message("deploy.error.deployException", e.message ?: ""), duration = System.currentTimeMillis() - startTime)
                results.add(result)
                groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
            } finally {
                sshConnection?.disconnect()
            }
        }

        return results
    }

    /** 工具：按 serverId 输出分组日志（供 cancelToken 提前退出时使用） */
    private fun groupLog(
        serverLogCallback: ((serverId: String, line: String) -> Unit)?,
        logCallback: ((String) -> Unit)?,
        serverId: String,
        line: String
    ) {
        if (serverLogCallback != null) serverLogCallback.invoke(serverId, line) else logCallback?.invoke(line)
    }

    /**
     * 完整部署
     */
    fun deploy(
        request: DeployRequest,
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): DeployResult {
        val startTime = System.currentTimeMillis()
        val taskId = UUID.randomUUID().toString().substring(0, 8)

        LOG.info("Starting deploy task $taskId: ${request.localPath} -> ${request.serverId}:${request.remotePath}")
        logCallback?.invoke(DeployXBundle.message("deploy.log.deployTaskHeader", taskId))
        logCallback?.invoke(DeployXBundle.message("deploy.log.localPath", request.localPath))
        logCallback?.invoke(DeployXBundle.message("deploy.log.remotePath", request.serverId, request.remotePath))

        val server = ServerManager.getInstance().getServer(request.serverId)
            ?: return DeployResult(
                success = false,
                taskId = taskId,
                error = DeployXBundle.message("deploy.error.serverNotFound", request.serverId),
                logs = listOf(DeployXBundle.message("deploy.log.serverNotFoundLog", request.serverId))
            )

        val isLocal = server.isLocal
        // 1.1.1：单路径部署的源 / 目标语义，部署与重新执行同一规则（避免 lib/lib 嵌套）
        val syncContents = SingleDeployPaths.syncContents(request.localPath, File(request.localPath).isDirectory, request.remotePath)
        val steps = linkedMapOf<String, String>()  // 1.1.1：各步骤真实结果
        // LOCAL 服务器跳过所有 SSH 步骤；SSH 服务器按需建立连接
        val needsSshConnection = !isLocal && (
            !request.preCommand.isNullOrBlank() ||
                !request.backupDir.isNullOrBlank() ||
                !request.unzipDest.isNullOrBlank() ||
                !request.postCommand.isNullOrBlank()
        )

        // LOCAL 服务器跳过 SSH 命令告警
        if (isLocal && (!request.preCommand.isNullOrBlank() || !request.postCommand.isNullOrBlank())) {
            logCallback?.invoke(DeployXBundle.message("deploy.log.skipCommandsForLocal"))
        }

        // 先建立 SSH 连接（如果需要），确保连接可用后再上传
        val sshConnection = if (needsSshConnection) {
            logCallback?.invoke(DeployXBundle.message("deploy.log.connectingServer", server.displayAddress))
            val conn = SshConnection(server)
            val connectResult = conn.connectWithDetails()
            if (!connectResult.success) {
                val errorDetail = if (connectResult.exceptionClass != null) " (${connectResult.exceptionClass})" else ""
                logCallback?.invoke(DeployXBundle.message("deploy.log.cannotConnectToServerError", "${server.displayAddress}$errorDetail"))
                if (connectResult.errorMessage != null) {
                    logCallback?.invoke(DeployXBundle.message("deploy.log.detail", connectResult.errorMessage))
                }
                return DeployResult(
                    success = false,
                    taskId = taskId,
                    error = DeployXBundle.message("deploy.error.cannotConnectToServer", "${server.displayAddress}$errorDetail"),
                    logs = listOfNotNull(
                        DeployXBundle.message("deploy.log.cannotConnectServerLog"),
                        connectResult.errorMessage?.let { DeployXBundle.message("deploy.log.detailLog", it) }
                    )
                )
            }
            logCallback?.invoke(DeployXBundle.message("deploy.log.sshConnected"))
            conn
        } else null

        try {
            // 步骤 1: 执行上传前命令（在备份和上传之前执行）-- LOCAL 服务器跳过
            if (!isLocal && !request.preCommand.isNullOrBlank()) {
                cancelToken?.throwIfCancelled()
                val resolvedPreCommand = ScriptRefResolver.resolve(request.preCommand, server, request.remotePath)
                logCallback?.invoke(DeployXBundle.message("deploy.log.preCommand", resolvedPreCommand))
                val conn = requireNotNull(sshConnection) { "SSH connection should not be null at this point" }
                var streamedPre = false
                val preResult = conn.executeCommand(
                    command = resolvedPreCommand,
                    cancelToken = cancelToken,
                    onOutputLine = { line ->
                        if (line.isNotBlank()) {
                            streamedPre = true
                            logCallback?.invoke(DeployXBundle.message("deploy.log.preOutput", line))
                        }
                    }
                )
                steps["pre"] = if (preResult.success) "ok" else "fail"
                if (!streamedPre && preResult.output.isNotBlank()) {
                    logCallback?.invoke(DeployXBundle.message("deploy.log.preOutput", preResult.output.trim()))
                }
                if (!preResult.success) {
                    // 1.1.3：FAIL 策略下前置命令失败即终止部署，备份和上传均不得执行
                    if (request.preCommandFailurePolicy == CommandFailurePolicy.FAIL) {
                        logCallback?.invoke(DeployXBundle.message("deploy.log.preCommandAborted", preResult.exitCode, preResult.error))
                        val error = DeployXBundle.message("deploy.error.preCommandAborted", preResult.exitCode, preResult.error)
                        saveHistory(request, SyncResult(false, error = error), startTime, HistoryRecord.OperationStatus.FAILED, null, steps)
                        return DeployResult(
                            success = false,
                            taskId = taskId,
                            error = error,
                            logs = listOf(DeployXBundle.message("deploy.log.preCommandAborted", preResult.exitCode, preResult.error)),
                            duration = System.currentTimeMillis() - startTime
                        )
                    }
                    logCallback?.invoke(DeployXBundle.message("deploy.log.preCommandFailedExit", preResult.exitCode, preResult.error))
                } else {
                    logCallback?.invoke(DeployXBundle.message("deploy.log.preCommandSuccess"))
                }
            }

            // 步骤 2: 备份（在上传之前执行，确保备份的是旧版本）-- LOCAL 服务器跳过
            var backupPath: String? = null
            if (!isLocal && sshConnection != null && !request.backupDir.isNullOrBlank()) {
                cancelToken?.throwIfCancelled()
                val localFile = File(request.localPath)
                val backupSource = if (!request.backupSource.isNullOrBlank()) {
                    request.backupSource
                } else {
                    SingleDeployPaths.defaultBackupSource(localFile.path, request.remotePath, syncContents)
                }
                val backupDir = requireNotNull(request.backupDir) { "backupDir should not be null at this point" }
                logCallback?.invoke(DeployXBundle.message("deploy.log.backupSingle", if (needsSshConnection) 4 else 2, backupSource, backupDir))
                val backupResult = BackupService.doBackup(sshConnection, backupSource, backupDir, logCallback, cancelToken)
                steps["backup"] = when { !backupResult.success -> "fail"; backupResult.path != null -> "ok"; else -> "skip" }
                if (backupResult.success) {
                    logCallback?.invoke(DeployXBundle.message("deploy.log.backupSuccess", backupResult.path ?: ""))
                    backupPath = backupResult.path
                } else {
                    logCallback?.invoke(DeployXBundle.message("deploy.log.backupFailedErrorLog", backupResult.error ?: ""))
                    return DeployResult(
                        success = false,
                        taskId = taskId,
                        backupPath = backupResult.path,
                        error = DeployXBundle.message("deploy.error.backupFailed", backupResult.error ?: ""),
                        logs = listOf(DeployXBundle.message("deploy.error.backupFailed", backupResult.error ?: "")),
                        duration = System.currentTimeMillis() - startTime
                    )
                }
            } else {
                logCallback?.invoke(DeployXBundle.message("deploy.log.skipBackup", if (needsSshConnection) 4 else 2))
            }

            // 步骤 3: 上传文件（使用 rsync 命令；LOCAL 服务器走本地拷贝）
            cancelToken?.throwIfCancelled()
            val uploadStep = if (needsSshConnection) 2 else 1
            logCallback?.invoke(DeployXBundle.message("deploy.log.uploadFiles", uploadStep, if (needsSshConnection) 4 else 2))
            val syncOptions = SyncOptions(excludePatterns = request.excludePatterns, contentsOnly = syncContents)
            val syncResult = TransferService.getInstance().transfer(
                request.localPath,
                request.remotePath,
                server,
                syncOptions,
                logCallback,
                progressCallback,
                cancelToken
            )

            steps["upload"] = if (syncResult.success) "ok" else "fail"
            if (!syncResult.success) {
                logCallback?.invoke(DeployXBundle.message("deploy.log.uploadFailedErrorLog", syncResult.error ?: ""))
                saveHistory(request, syncResult, startTime, HistoryRecord.OperationStatus.FAILED, null, steps)
                return DeployResult(
                    success = false,
                    taskId = taskId,
                    backupPath = backupPath,
                    error = DeployXBundle.message("deploy.error.uploadFailed", syncResult.error ?: ""),
                    logs = listOf(DeployXBundle.message("deploy.error.uploadFailed", syncResult.error ?: "")),
                    duration = System.currentTimeMillis() - startTime
                )
            }
            logCallback?.invoke(DeployXBundle.message("deploy.log.uploadComplete"))

            // 如果不需要 SSH 连接（LOCAL 服务器或无 SSH 步骤），直接完成
            if (!needsSshConnection) {
                val duration = System.currentTimeMillis() - startTime
                logCallback?.invoke(DeployXBundle.message("deploy.log.deployComplete", duration))
                saveHistory(request, syncResult, startTime, HistoryRecord.OperationStatus.SUCCESS, null, steps)
                val reportGroup = ReportBuilder.buildReportGroup(
                    server = server,
                    sourceBaseDir = request.localPath,
                    remoteBaseDir = request.remotePath,
                    localPaths = listOf(request.localPath),
                    relativePaths = SingleDeployPaths.relativePaths(request.localPath, syncContents),
                    success = true,
                    duration = duration,
                    totalSize = syncResult.totalSize,
                    output = syncResult.output,
                    transferredFileList = syncResult.transferredFileList
                )
                return DeployResult(
                    success = true,
                    taskId = taskId,
                    transferredFiles = syncResult.transferredFiles,
                    totalSize = syncResult.totalSize,
                    duration = duration,
                    reportGroup = reportGroup
                )
            }

            // 步骤 4: 解压（可选）
            if (!request.unzipDest.isNullOrBlank()) {
                cancelToken?.throwIfCancelled()
                logCallback?.invoke(DeployXBundle.message("deploy.log.unzipRemoteFileStart"))
                val filename = File(request.localPath).name
                val remoteFile = "${request.remotePath.trimEnd('/')}/$filename"
                val conn = requireNotNull(sshConnection) { "SSH connection should not be null at this point" }
                val unzipResult = BackupService.doUnzip(conn, remoteFile, request.unzipDest, cancelToken)
                steps["unzip"] = if (unzipResult.success) "ok" else "fail"

                if (unzipResult.success) {
                    logCallback?.invoke(DeployXBundle.message("deploy.log.unzipSuccess", request.unzipDest))
                } else {
                    logCallback?.invoke(DeployXBundle.message("deploy.log.unzipFailedErrorLog", unzipResult.error ?: ""))
                    saveHistory(request, syncResult, startTime, HistoryRecord.OperationStatus.FAILED, backupPath, steps)
                    return DeployResult(
                        success = false,
                        taskId = taskId,
                        backupPath = backupPath,
                        transferredFiles = syncResult.transferredFiles,
                        totalSize = syncResult.totalSize,
                        error = DeployXBundle.message("deploy.error.unzipFailed", unzipResult.error ?: ""),
                        duration = System.currentTimeMillis() - startTime
                    )
                }
            } else {
                logCallback?.invoke(DeployXBundle.message("deploy.log.skipUnzipNoDest"))
            }

            // 步骤 5: 执行上传后命令（可选）
            if (!request.postCommand.isNullOrBlank()) {
                cancelToken?.throwIfCancelled()
                val resolvedPostCommand = ScriptRefResolver.resolve(request.postCommand, server, request.remotePath)
                logCallback?.invoke(DeployXBundle.message("deploy.log.postCommand", resolvedPostCommand))
                val conn = requireNotNull(sshConnection) { "SSH connection should not be null at this point" }
                var streamedPost = false
                val postResult = conn.executeCommand(
                    command = resolvedPostCommand,
                    cancelToken = cancelToken,
                    onOutputLine = { line ->
                        if (line.isNotBlank()) {
                            streamedPost = true
                            logCallback?.invoke(DeployXBundle.message("deploy.log.postOutput", line))
                        }
                    }
                )
                steps["post"] = if (postResult.success) "ok" else "fail"
                if (!streamedPost && postResult.output.isNotBlank()) {
                    logCallback?.invoke(DeployXBundle.message("deploy.log.postOutput", postResult.output.trim()))
                }
                if (!postResult.success && request.postCommandFailurePolicy == CommandFailurePolicy.FAIL) {
                    // 1.1.3：FAIL 策略下后置命令失败计入整体失败，通知、结果、历史和报告均不得显示完整成功
                    logCallback?.invoke(DeployXBundle.message("deploy.log.postCommandFailedOverall", postResult.exitCode, postResult.error))
                    val duration = System.currentTimeMillis() - startTime
                    val error = DeployXBundle.message("deploy.error.postCommandFailed", postResult.exitCode, postResult.error)
                    saveHistory(request, syncResult, startTime, HistoryRecord.OperationStatus.FAILED, backupPath, steps)
                    val reportGroup = ReportBuilder.buildReportGroup(
                        server = server,
                        sourceBaseDir = request.localPath,
                        remoteBaseDir = request.remotePath,
                        localPaths = listOf(request.localPath),
                        relativePaths = SingleDeployPaths.relativePaths(request.localPath, syncContents),
                        success = false,
                        duration = duration,
                        totalSize = syncResult.totalSize,
                        output = syncResult.output,
                        transferredFileList = syncResult.transferredFileList,
                        backupPath = backupPath
                    )
                    return DeployResult(
                        success = false,
                        taskId = taskId,
                        backupPath = backupPath,
                        transferredFiles = syncResult.transferredFiles,
                        totalSize = syncResult.totalSize,
                        duration = duration,
                        error = error,
                        reportGroup = reportGroup
                    )
                }
                if (!postResult.success) {
                    logCallback?.invoke(DeployXBundle.message("deploy.log.postCommandFailedExit", postResult.exitCode, postResult.error))
                } else {
                    logCallback?.invoke(DeployXBundle.message("deploy.log.postCommandSuccess"))
                }
            }

            val duration = System.currentTimeMillis() - startTime
            logCallback?.invoke(DeployXBundle.message("deploy.log.deployComplete", duration))
            saveHistory(request, syncResult, startTime, HistoryRecord.OperationStatus.SUCCESS, backupPath, steps)

            val reportGroup = ReportBuilder.buildReportGroup(
                server = server,
                sourceBaseDir = request.localPath,
                remoteBaseDir = request.remotePath,
                localPaths = listOf(request.localPath),
                relativePaths = SingleDeployPaths.relativePaths(request.localPath, syncContents),
                success = true,
                duration = duration,
                totalSize = syncResult.totalSize,
                output = syncResult.output,
                transferredFileList = syncResult.transferredFileList,
                backupPath = backupPath
            )

            return DeployResult(
                success = true,
                taskId = taskId,
                backupPath = backupPath,
                transferredFiles = syncResult.transferredFiles,
                totalSize = syncResult.totalSize,
                duration = duration,
                reportGroup = reportGroup
            )
        } catch (e: DeployCancelledException) {
            logCallback?.invoke(DeployXBundle.message("toolwindow.log.aborted"))
            return DeployResult(
                success = false,
                taskId = taskId,
                error = DeployXBundle.message("deploy.error.cancelled"),
                duration = System.currentTimeMillis() - startTime
            )
        } catch (e: Exception) {
            LOG.error("Deploy failed", e)
            logCallback?.invoke(DeployXBundle.message("deploy.log.deployExceptionErrorLog", e.message ?: ""))
            return DeployResult(
                success = false,
                taskId = taskId,
                error = DeployXBundle.message("deploy.error.deployException", e.message ?: ""),
                duration = System.currentTimeMillis() - startTime
            )
        } finally {
            sshConnection?.disconnect()
        }
    }

    /**
     * 快速推送
     *
     * @param preferredMappingId 1.0.8：用户手动选择的映射 ID（effectiveId）。
     *   同一本地路径匹配到多条嵌套（父子目录）映射时优先使用；null 表示自动选择
     *   最深层级（子目录）映射。
     */
    fun push(
        localPath: String,
        serverId: String? = null,
        includePreCommand: Boolean = false,
        includePostCommand: Boolean = false,
        preferredMappingId: String? = null,
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): DeployResult {
        LOG.info("Quick push: $localPath")

        val resolvedMappings = MappingManager.getInstance().resolveMappingsByLocalPath(localPath)
        if (resolvedMappings.isEmpty()) {
            logCallback?.invoke(DeployXBundle.message("deploy.log.noMappingErrorLog"))
            return DeployResult(
                success = false,
                error = DeployXBundle.message("deploy.error.noMapping")
            )
        }

        val targetServerId = serverId ?: resolvedMappings.first().mapping.serverId
        // 1.0.8：优先使用用户手动选择的映射；未选择时按最长 localDir 前缀取最具体的映射
        val resolvedMapping = MappingManager.pickResolvedByServer(resolvedMappings, targetServerId, preferredMappingId)
            ?: resolvedMappings.first()
        val mapping = resolvedMapping.mapping

        logCallback?.invoke(DeployXBundle.message("deploy.log.matchedMapping", mapping.name, targetServerId, resolvedMapping.resolvedRemoteDir))

        val request = DeployRequest(
            localPath = localPath,
            serverId = targetServerId,
            remotePath = resolvedMapping.resolvedRemoteDir,
            backupDir = null,
            backupSource = null,
            unzipDest = null,
            excludePatterns = mapping.exclude,
            preCommand = if (includePreCommand && mapping.effectivePreCommandEnabled) mapping.preCommand.ifBlank { null } else null,
            postCommand = if (includePostCommand && mapping.effectivePostCommandEnabled) mapping.postCommand.ifBlank { null } else null
        )

        return deploy(request, logCallback, progressCallback, cancelToken)
    }

    /**
     * 从历史记录重新部署
     */
    fun redeploy(
        record: HistoryRecord,
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): DeployResult {
        logCallback?.invoke(DeployXBundle.message("deploy.log.redeployHeader"))
        logCallback?.invoke(DeployXBundle.message("deploy.log.originalOperation", record.summary))
        return when (record.type) {
            HistoryRecord.OperationType.PULL -> redeployPull(record, logCallback, progressCallback, cancelToken)
            else -> deploy(record.toDeployRequest(), logCallback, progressCallback, cancelToken)
        }
    }

    /**
     * 对「从服务器拉取」历史记录执行重新拉取（远程 -> 本地）。
     * 记录中 sourcePath=本地目标目录、targetPath=远程源目录，relativePaths 为远程相对路径。
     */
    private fun redeployPull(
        record: HistoryRecord,
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): DeployResult {
        val server = ServerManager.getInstance().getServer(record.serverId)
        if (server == null) {
            return DeployResult(
                success = false,
                error = DeployXBundle.message("deploy.error.serverNotFound", record.serverId)
            )
        }
        val options = SyncOptions(direction = SyncDirection.PULL)
        val syncResult = transferService.downloadFilesFrom(
            localBaseDir = record.sourcePath,
            remoteBaseDir = record.targetPath,
            relativePaths = record.relativePaths,
            serverConfig = server,
            options = options,
            logCallback = logCallback,
            progressCallback = progressCallback,
            cancelToken = cancelToken
        )
        // 拉取成功后刷新本地 VFS，让项目树/编辑器立即看到新文件
        if (syncResult.success) {
            refreshLocalVfs(record.sourcePath, record.relativePaths)
        }
        return DeployResult(
            success = syncResult.success,
            transferredFiles = syncResult.transferredFiles,
            totalSize = syncResult.totalSize,
            duration = syncResult.duration,
            error = syncResult.error,
            logs = syncResult.output.lines().filter { it.isNotBlank() }
        )
    }

    /** 拉取结束后刷新本地 VFS（异步，不阻塞调用线程）；targets 是 BASE 目录下各绝对路径文件/目录 */
    private fun refreshLocalVfs(localBaseDir: String, relativePaths: Collection<String>) {
        val targets = relativePaths.mapNotNull { rel ->
            rel.takeIf { it.isNotBlank() }?.let { java.io.File(localBaseDir.trimEnd('/') + "/" + it.trim('/')) }
        }
        if (targets.isEmpty()) return
        com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshIoFiles(targets, true, false, null)
    }

    private fun saveGroupHistory(
        key: DeployGroupKey,
        items: List<DeployItem>,
        syncResult: SyncResult,
        duration: Long,
        status: HistoryRecord.OperationStatus,
        backupFilePath: String? = null,
        steps: Map<String, String> = emptyMap()
    ) {
        val server = ServerManager.getInstance().getServer(key.serverId)
        val reportGroup = if (server != null) {
            ReportBuilder.buildReportGroup(
                server = server,
                sourceBaseDir = key.sourceBaseDir,
                remoteBaseDir = key.remoteBaseDir,
                localPaths = items.map { it.localPath },
                relativePaths = items.map { it.relativePath },
                success = status == HistoryRecord.OperationStatus.SUCCESS,
                duration = duration,
                totalSize = syncResult.totalSize,
                output = syncResult.output,
                transferredFileList = syncResult.transferredFileList,
                backupPath = backupFilePath
            )
        } else null
        val reportText = reportGroup?.let {
            UpdateReportFormatter.format(UpdateReport(operationType = "DEPLOY", groups = listOf(it)))
        } ?: ""
        HistoryManager.getInstance().addRecord(
            HistoryRecord(
                origin = "batch",
                type = HistoryRecord.OperationType.DEPLOY,
                sourcePath = key.sourceBaseDir,
                serverId = key.serverId,
                targetPath = key.remoteBaseDir,
                fileCount = items.size,
                fileSize = syncResult.totalSize,
                duration = duration,
                status = status,
                backupDir = key.backupDir ?: "",
                unzipDest = key.unzipDest ?: "",
                excludePatterns = key.excludePatterns,
                preCommand = key.preCommand ?: "",
                postCommand = key.postCommand ?: "",
                relativePaths = reportGroup?.relativePaths ?: emptyList(),
                remotePaths = reportGroup?.remotePaths ?: emptyList(),
                transferredFiles = reportGroup?.transferredFiles ?: emptyList(),
                serverName = reportGroup?.serverName ?: "",
                serverAddress = reportGroup?.serverAddress ?: "",
                reportText = reportText,
                canRollback = !backupFilePath.isNullOrBlank(),
                backupFilePath = backupFilePath ?: "",
                stepResults = steps,
                mappingId = key.mappingId,
                mappingName = mappingNameOf(key.mappingId)
            )
        )
    }

    /**
     * 保存「从服务器拉取」的历史记录（type = PULL）。
     * 与 saveGroupHistory 对称：source/target 沿用统一约定（sourcePath=本地, targetPath=远程），
     * 方向由 type 区分；报告 operationType 用 "PULL"，本地/远程目录按实际含义展示。
     */
    private fun saveDownloadGroupHistory(
        key: DownloadGroupKey,
        items: List<DownloadItem>,
        syncResult: SyncResult,
        duration: Long,
        status: HistoryRecord.OperationStatus,
        steps: Map<String, String> = emptyMap()
    ) {
        val server = ServerManager.getInstance().getServer(key.serverId)
        val reportGroup = if (server != null) {
            ReportBuilder.buildReportGroup(
                server = server,
                sourceBaseDir = key.localBaseDir,
                remoteBaseDir = key.remoteBaseDir,
                localPaths = items.map { it.localPath },
                relativePaths = items.map { it.relativePath },
                success = status == HistoryRecord.OperationStatus.SUCCESS,
                duration = duration,
                totalSize = syncResult.totalSize,
                output = syncResult.output,
                transferredFileList = syncResult.transferredFileList
            )
        } else null
        val reportText = reportGroup?.let {
            UpdateReportFormatter.format(UpdateReport(operationType = "PULL", groups = listOf(it)))
        } ?: ""
        HistoryManager.getInstance().addRecord(
            HistoryRecord(
                type = HistoryRecord.OperationType.PULL,
                sourcePath = key.localBaseDir,
                serverId = key.serverId,
                targetPath = key.remoteBaseDir,
                fileCount = items.size,
                fileSize = syncResult.totalSize,
                duration = duration,
                status = status,
                excludePatterns = key.excludePatterns,
                relativePaths = reportGroup?.relativePaths ?: emptyList(),
                remotePaths = reportGroup?.remotePaths ?: emptyList(),
                transferredFiles = reportGroup?.transferredFiles ?: emptyList(),
                serverName = reportGroup?.serverName ?: "",
                serverAddress = reportGroup?.serverAddress ?: "",
                reportText = reportText,
                stepResults = steps
            )
        )
    }

    /**
     * 保存「同步到服务器 / 推送到服务器」(upload-only) 的历史记录（type = UPLOAD）。
     * 与 saveGroupHistory / saveDownloadGroupHistory 对称：source/target 沿用统一约定
     * （sourcePath=本地, targetPath=远程，方向由 type 区分）；报告 operationType 用 "UPLOAD"。
     * 仅由 !dryRun 的实际同步/推送路径调用，预览(dry-run)不会写历史。
     */
    private fun saveUploadGroupHistory(
        key: UploadGroupKey,
        items: List<UploadItem>,
        syncResult: SyncResult,
        duration: Long,
        status: HistoryRecord.OperationStatus,
        steps: Map<String, String> = emptyMap()
    ) {
        val server = ServerManager.getInstance().getServer(key.serverId)
        val reportGroup = if (server != null) {
            ReportBuilder.buildReportGroup(
                server = server,
                sourceBaseDir = key.sourceBaseDir,
                remoteBaseDir = key.remoteBaseDir,
                localPaths = items.map { it.localPath },
                relativePaths = items.map { it.relativePath },
                success = status == HistoryRecord.OperationStatus.SUCCESS,
                duration = duration,
                totalSize = syncResult.totalSize,
                output = syncResult.output,
                transferredFileList = syncResult.transferredFileList
            )
        } else null
        val reportText = reportGroup?.let {
            UpdateReportFormatter.format(UpdateReport(operationType = "UPLOAD", groups = listOf(it)))
        } ?: ""
        HistoryManager.getInstance().addRecord(
            HistoryRecord(
                origin = "batch",
                type = HistoryRecord.OperationType.UPLOAD,
                sourcePath = key.sourceBaseDir,
                serverId = key.serverId,
                targetPath = key.remoteBaseDir,
                fileCount = items.size,
                fileSize = syncResult.totalSize,
                duration = duration,
                status = status,
                excludePatterns = key.excludePatterns,
                preCommand = key.preCommand ?: "",
                postCommand = key.postCommand ?: "",
                relativePaths = reportGroup?.relativePaths ?: emptyList(),
                remotePaths = reportGroup?.remotePaths ?: emptyList(),
                transferredFiles = reportGroup?.transferredFiles ?: emptyList(),
                serverName = reportGroup?.serverName ?: "",
                serverAddress = reportGroup?.serverAddress ?: "",
                reportText = reportText,
                stepResults = steps,
                mappingId = key.mappingId,
                mappingName = mappingNameOf(key.mappingId)
            )
        )
    }

    /**
     * 保存历史记录
     */
    private fun saveHistory(
        request: DeployRequest,
        syncResult: com.alianga.idea.deploy.model.SyncResult,
        startTime: Long,
        status: com.alianga.idea.deploy.model.HistoryRecord.OperationStatus,
        backupFilePath: String? = null,
        steps: Map<String, String> = emptyMap()
    ) {
        val syncContents = SingleDeployPaths.syncContents(request.localPath, File(request.localPath).isDirectory, request.remotePath)
        // 1.1.1：单路径部署所属映射（同服务器下最深层级）
        val mapping = MappingManager.getInstance().resolveMappingsByLocalPath(request.localPath)
            .map { it.mapping }.filter { it.serverId == request.serverId }.maxByOrNull { it.localDir.length }
        val server = ServerManager.getInstance().getServer(request.serverId)
        val reportGroup = if (server != null) {
            ReportBuilder.buildReportGroup(
                server = server,
                sourceBaseDir = request.localPath,
                remoteBaseDir = request.remotePath,
                localPaths = listOf(request.localPath),
                relativePaths = SingleDeployPaths.relativePaths(request.localPath, syncContents),
                success = status == HistoryRecord.OperationStatus.SUCCESS,
                duration = System.currentTimeMillis() - startTime,
                totalSize = syncResult.totalSize,
                output = syncResult.output,
                transferredFileList = syncResult.transferredFileList,
                backupPath = backupFilePath
            )
        } else null
        val reportText = reportGroup?.let {
            UpdateReportFormatter.format(UpdateReport(operationType = "DEPLOY", groups = listOf(it)))
        } ?: ""
        HistoryManager.getInstance().addRecord(
            HistoryRecord(
                origin = "single",
                type = HistoryRecord.OperationType.DEPLOY,
                sourcePath = request.localPath,
                serverId = request.serverId,
                targetPath = request.remotePath,
                fileCount = syncResult.transferredFiles,
                fileSize = syncResult.totalSize,
                duration = System.currentTimeMillis() - startTime,
                status = status,
                backupDir = request.backupDir ?: "",
                unzipDest = request.unzipDest ?: "",
                excludePatterns = request.excludePatterns,
                preCommand = request.preCommand ?: "",
                postCommand = request.postCommand ?: "",
                relativePaths = reportGroup?.relativePaths ?: emptyList(),
                remotePaths = reportGroup?.remotePaths ?: emptyList(),
                transferredFiles = reportGroup?.transferredFiles ?: emptyList(),
                serverName = reportGroup?.serverName ?: "",
                serverAddress = reportGroup?.serverAddress ?: "",
                reportText = reportText,
                canRollback = !backupFilePath.isNullOrBlank(),
                backupFilePath = backupFilePath ?: "",
                stepResults = steps,
                mappingId = mapping?.effectiveId.orEmpty(),
                mappingName = mapping?.name.orEmpty()
            )
        )
    }

    /** 1.1.1：映射 id → 名称（写入历史，映射之后被改名 / 删除也能看到当时的名称） */
    private fun mappingNameOf(id: String): String =
        MappingManager.getInstance().getMappingById(id)?.let { it.name.ifBlank { it.localDir } }.orEmpty()
}

