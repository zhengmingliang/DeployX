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
        // 1.1.3 3.1：写操作前统一预检（零写操作），阻断的分组直接终态化
        val preflightBlocked = runPreflightForGroups(
            groups.entries.groupBy(
                keySelector = { it.key.serverId },
                valueTransform = { (key, items) ->
                    key to PreflightService.Target(
                        localBaseDir = key.sourceBaseDir,
                        remoteBaseDir = key.remoteBaseDir,
                        relativePaths = items.map { it.relativePath },
                        excludePatterns = key.excludePatterns
                    )
                }
            )
        )
        preflightBlocked.forEach { (key, error) ->
            val groupItems = groups[key] ?: return@forEach
            results.add(SyncResult(false, error = error))
            saveUploadGroupHistory(key, groupItems, SyncResult(false, error = error), 0, HistoryRecord.OperationStatus.FAILED)
        }
        val runnableGroups = groups.filterKeys { it !in preflightBlocked }

        // 多服务器分组并行执行（每组内部串行，不同服务器并行）
        if (runnableGroups.size > 1) {
            val executor = Executors.newFixedThreadPool(runnableGroups.size.coerceAtMost(4))
            // 1.1.3 6.4：逐组 Future.get 收集终态，任何逃逸异常都不再消失
            val futures = runnableGroups.map { (key, groupItems) ->
                executor.submit {
                    processUploadGroup(key, groupItems, results, serverLogCallback, logCallback, progressCallback, dryRun, cancelToken)
                }
            }
            futures.forEach { future ->
                try {
                    future.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    LOG.error("Upload group worker failed unexpectedly", e.cause ?: e)
                }
            }
            executor.shutdown()
        } else {
            runnableGroups.forEach { (key, groupItems) ->
                processUploadGroup(key, groupItems, results, serverLogCallback, logCallback, progressCallback, dryRun, cancelToken)
            }
        }

        // 1.1.3 2.2：核对「预期分组数 = 实际终态数」
        if (results.size != groups.size) {
            LOG.warn("uploadBatch terminal-state mismatch: expected ${groups.size} groups, got ${results.size} results")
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
        val startTime = System.currentTimeMillis()
        val server = ServerManager.getInstance().getServer(key.serverId)
        // 1.1.3 4.2：同目标锁（实际传输时获取；预览不获取不阻断）
        val uploadLockKey = PreflightService.TargetLocks.keyOf(key.serverId, key.remoteBaseDir)
        val uploadLockAcquired = !dryRun && PreflightService.TargetLocks.tryAcquire(uploadLockKey)
        // 1.1.3 2.2：每组唯一终态出口 —— 结果入列、历史落库一次完成（预览不写历史），
        // 保证每组恰好产生一条终态记录（取消/异常也不例外）
        fun finalizeUploadGroup(
            status: HistoryRecord.OperationStatus,
            error: String?,
            syncResult: SyncResult? = null,
            steps: Map<String, String> = emptyMap()
        ): SyncResult {
            val duration = System.currentTimeMillis() - startTime
            val effectiveSync = syncResult ?: SyncResult(false, duration = duration, error = error ?: "")
            val success = status == HistoryRecord.OperationStatus.SUCCESS
            val reportGroup = server?.let {
                ReportBuilder.buildReportGroup(
                    server = it,
                    sourceBaseDir = key.sourceBaseDir,
                    remoteBaseDir = key.remoteBaseDir,
                    localPaths = groupItems.map { item -> item.localPath },
                    relativePaths = groupItems.map { item ->
                        if (item.isDirectory) item.relativePath.trimEnd('/') + "/" else item.relativePath.trim('/')
                    }.filter { it.isNotBlank() },
                    success = success,
                    duration = duration,
                    totalSize = effectiveSync.totalSize,
                    output = effectiveSync.output,
                    transferredFileList = effectiveSync.transferredFileList
                )
            }
            val result = effectiveSync.copy(success = success, error = error ?: effectiveSync.error, reportGroup = reportGroup)
            results.add(result)
            // 1.1.3 4.2：释放同目标锁（未获取过为 no-op）
            if (uploadLockAcquired) PreflightService.TargetLocks.release(uploadLockKey)
            if (!dryRun) {
                // 1.1.3 3.5：UPLOAD 计划快照
                val snapshot = buildSnapshot(
                    releaseId = java.util.UUID.randomUUID().toString(), type = "UPLOAD",
                    server = server, serverId = key.serverId,
                    sourcePath = key.sourceBaseDir, targetPath = key.remoteBaseDir,
                    mappingId = key.mappingId, mappingName = mappingNameOf(key.mappingId),
                    backupDir = "", backupSource = "", unzipDest = "",
                    preCommand = key.preCommand ?: "", postCommand = key.postCommand ?: "",
                    excludePatterns = key.excludePatterns,
                    relativePaths = groupItems.map { it.relativePath }, withManifest = true
                )
                saveUploadGroupHistory(key, groupItems, result, duration, status, steps, snapshot)
            }
            return result
        }

        val groupLog: (String) -> Unit = { line ->
            if (serverLogCallback != null) serverLogCallback.invoke(key.serverId, line) else logCallback?.invoke(line)
        }
        if (server == null) {
            val result = finalizeUploadGroup(HistoryRecord.OperationStatus.FAILED,
                DeployXBundle.message("deploy.error.serverNotFound", key.serverId))
            groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
            return
        }
        // 1.1.3 4.2：同目标被占用（另一个 DeployX 任务正在写同一 serverId+target）→ 拒绝
        if (!dryRun && !uploadLockAcquired) {
            val result = finalizeUploadGroup(HistoryRecord.OperationStatus.FAILED,
                DeployXBundle.message("deploy.error.targetBusy", key.serverId, key.remoteBaseDir))
            groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
            return
        }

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
            cancelToken?.throwIfCancelled()
            if (sshConnection != null) {
                groupLog(DeployXBundle.message("deploy.log.connectingServerForCommand", server.displayAddress))
                val connectResult = sshConnection.connectWithDetails()
                if (!connectResult.success) {
                    val errorDetail = if (connectResult.exceptionClass != null) " (${connectResult.exceptionClass})" else ""
                    val result = finalizeUploadGroup(HistoryRecord.OperationStatus.FAILED,
                        DeployXBundle.message("deploy.error.cannotConnectForCommand", "${server.displayAddress}$errorDetail"), steps = steps)
                    sshConnection.disconnect()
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
                        finalizeUploadGroup(HistoryRecord.OperationStatus.FAILED,
                            DeployXBundle.message("deploy.error.preCommandAborted", preResult.exitCode, preResult.error), steps = steps)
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

            val transferResult = TransferService.getInstance().transferFilesFrom(
                sourceBaseDir = key.sourceBaseDir,
                remoteBaseDir = key.remoteBaseDir,
                relativePaths = relativePaths,
                serverConfig = server,
                options = SyncOptions(excludePatterns = key.excludePatterns, dryRun = dryRun),
                logCallback = groupLog,
                progressCallback = progressCallback,
                cancelToken = cancelToken
            )
            // 1.1.3 2.2：传输结果先不入列，由终态出口统一入列，保持「每组恰好一条终态记录」
            steps["upload"] = if (transferResult.success) "ok" else "fail"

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
                if (!postResult.success && key.postCommandFailurePolicy == CommandFailurePolicy.FAIL && transferResult.success) {
                    // 1.1.3 2.2：文件已上传但后置命令失败 → 部分成功终态，结果与历史不得显示成功
                    groupLog(DeployXBundle.message("deploy.log.postCommandFailedOverall", postResult.exitCode, postResult.error))
                    finalizeUploadGroup(DeploymentStateMachine.deriveFromStepResultsMap(steps),
                        DeployXBundle.message("deploy.error.postCommandFailed", postResult.exitCode, postResult.error),
                        transferResult, steps)
                    return
                }
                if (!postResult.success) groupLog(DeployXBundle.message("deploy.log.postCommandFailedBatch", postResult.exitCode, postResult.error))
            }

            finalizeUploadGroup(
                if (transferResult.success) HistoryRecord.OperationStatus.SUCCESS else HistoryRecord.OperationStatus.FAILED,
                transferResult.error,
                transferResult,
                steps
            )
        } catch (e: DeployCancelledException) {
            // 1.1.3 2.2：取消写 CANCELLED 终态（预览不写历史）
            groupLog(DeployXBundle.message("toolwindow.log.aborted"))
            finalizeUploadGroup(HistoryRecord.OperationStatus.CANCELLED, DeployXBundle.message("transfer.cancelled"), steps = steps)
        } catch (e: Exception) {
            // 1.1.3 2.2：异常写 FAILED 终态，不再被 worker 静默吞掉
            LOG.error("Upload group failed", e)
            finalizeUploadGroup(HistoryRecord.OperationStatus.FAILED,
                DeployXBundle.message("deploy.error.deployException", e.message ?: ""), steps = steps)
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
        // 1.1.3 3.1：写操作前统一预检（零写操作），阻断的分组直接终态化
        val preflightBlocked = runPreflightForGroups(
            groups.entries.groupBy(
                keySelector = { it.key.serverId },
                valueTransform = { (key, items) ->
                    key to PreflightService.Target(
                        localBaseDir = key.localBaseDir,
                        remoteBaseDir = key.remoteBaseDir,
                        relativePaths = items.map { it.relativePath },
                        excludePatterns = key.excludePatterns,
                        pull = true
                    )
                }
            )
        )
        preflightBlocked.forEach { (key, error) ->
            val groupItems = groups[key] ?: return@forEach
            results.add(SyncResult(false, error = error))
            saveDownloadGroupHistory(key, groupItems, SyncResult(false, error = error), 0, HistoryRecord.OperationStatus.FAILED)
        }
        val runnableGroups = groups.filterKeys { it !in preflightBlocked }

        // 多服务器分组并行执行（每组内部串行，不同服务器并行）
        if (runnableGroups.size > 1) {
            val executor = Executors.newFixedThreadPool(runnableGroups.size.coerceAtMost(4))
            // 1.1.3 6.4：逐组 Future.get 收集终态，任何逃逸异常都不再消失
            val futures = runnableGroups.map { (key, groupItems) ->
                executor.submit {
                    processDownloadGroup(key, groupItems, results, serverLogCallback, logCallback, progressCallback, dryRun, cancelToken)
                }
            }
            futures.forEach { future ->
                try {
                    future.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    LOG.error("Download group worker failed unexpectedly", e.cause ?: e)
                }
            }
            executor.shutdown()
        } else {
            runnableGroups.forEach { (key, groupItems) ->
                processDownloadGroup(key, groupItems, results, serverLogCallback, logCallback, progressCallback, dryRun, cancelToken)
            }
        }
        // 1.1.3 2.2：核对「预期分组数 = 实际终态数」
        if (results.size != groups.size) {
            LOG.warn("downloadBatch terminal-state mismatch: expected ${groups.size} groups, got ${results.size} results")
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
        // 1.1.3 4.2：同目标锁（实际拉取时获取；预览不获取不阻断）
        val downloadLockKey = PreflightService.TargetLocks.keyOf(key.serverId, key.remoteBaseDir)
        val downloadLockAcquired = !dryRun && PreflightService.TargetLocks.tryAcquire(downloadLockKey)

        val startTime = System.currentTimeMillis()
        // 1.1.3 2.2：每组唯一终态出口 —— 结果入列、历史落库一次完成（预览不写历史）
        fun finalizeDownloadGroup(
            status: HistoryRecord.OperationStatus,
            error: String?,
            syncResult: SyncResult? = null,
            steps: Map<String, String> = emptyMap()
        ): SyncResult {
            val duration = System.currentTimeMillis() - startTime
            val effectiveSync = syncResult ?: SyncResult(false, duration = duration, error = error ?: "")
            val success = status == HistoryRecord.OperationStatus.SUCCESS
            val reportGroup = server?.let {
                ReportBuilder.buildReportGroup(
                    server = it,
                    sourceBaseDir = key.localBaseDir,
                    remoteBaseDir = key.remoteBaseDir,
                    localPaths = groupItems.map { item -> item.localPath },
                    relativePaths = groupItems.map { item -> item.relativePath },
                    success = success,
                    duration = duration,
                    totalSize = effectiveSync.totalSize,
                    output = effectiveSync.output,
                    transferredFileList = effectiveSync.transferredFileList
                )
            }
            val result = effectiveSync.copy(success = success, error = error ?: effectiveSync.error, reportGroup = reportGroup)
            results.add(result)
            // 1.1.3 4.2：释放同目标锁（未获取过为 no-op）
            if (downloadLockAcquired) PreflightService.TargetLocks.release(downloadLockKey)
            if (!dryRun) {
                // 1.1.3 3.5：PULL 计划快照（远程文件不做本地哈希清单）
                val snapshot = buildSnapshot(
                    releaseId = java.util.UUID.randomUUID().toString(), type = "PULL",
                    server = server, serverId = key.serverId,
                    sourcePath = key.localBaseDir, targetPath = key.remoteBaseDir,
                    mappingId = key.mappingId, mappingName = mappingNameOf(key.mappingId),
                    backupDir = "", backupSource = "", unzipDest = "",
                    preCommand = "", postCommand = "",
                    excludePatterns = key.excludePatterns,
                    relativePaths = groupItems.map { it.relativePath }, withManifest = false
                )
                saveDownloadGroupHistory(key, groupItems, result, duration, status, steps, snapshot)
            }
            return result
        }

        fun groupLog(line: String) {
            serverLogCallback?.invoke(key.serverId, line)
            logCallback?.invoke(line)
        }

        if (server == null) {
            val result = finalizeDownloadGroup(HistoryRecord.OperationStatus.FAILED,
                DeployXBundle.message("deploy.error.serverNotFound", key.serverId))
            groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
            return
        }
        // 1.1.3 4.2：同目标被占用 → 拒绝
        if (!dryRun && !downloadLockAcquired) {
            val result = finalizeDownloadGroup(HistoryRecord.OperationStatus.FAILED,
                DeployXBundle.message("deploy.error.targetBusy", key.serverId, key.remoteBaseDir))
            groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
            return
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

        val steps = linkedMapOf<String, String>()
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
            steps["download"] = if (syncResult.success) "ok" else "fail"
            finalizeDownloadGroup(
                if (syncResult.success) HistoryRecord.OperationStatus.SUCCESS else HistoryRecord.OperationStatus.FAILED,
                syncResult.error,
                syncResult,
                steps
            )

            // 拉取成功后刷新本地 VFS，让项目树/编辑器立即看到新文件（此前拉取后不刷新）
            if (syncResult.success) {
                refreshLocalVfs(key.localBaseDir, relativePaths)
            }
        } catch (e: DeployCancelledException) {
            // 1.1.3 2.2：取消写 CANCELLED 终态历史（预览不写历史）
            groupLog(DeployXBundle.message("toolwindow.log.aborted"))
            finalizeDownloadGroup(HistoryRecord.OperationStatus.CANCELLED, DeployXBundle.message("transfer.cancelled"), steps = steps)
        } catch (e: Exception) {
            // 1.1.3 2.2：异常写 FAILED 终态历史
            LOG.error("Download group failed", e)
            finalizeDownloadGroup(HistoryRecord.OperationStatus.FAILED,
                DeployXBundle.message("deploy.error.deployException", e.message ?: ""), steps = steps)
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
        // 1.1.3 3.1：写操作前统一预检（零写操作）——阻断错误所在服务器的分组直接终态化
        val preflightBlocked = runPreflightForGroups(
            groups.entries.groupBy(
                keySelector = { it.key.serverId },
                valueTransform = { (key, items) ->
                    key to preflightTargetOfDeployGroup(key, items)
                }
            )
        )

        // 1.1.3（docs/1.1.3-预计增强.md 2.2）：每组唯一终态出口 —— 结果入列、历史落库一次完成，
        // 保证每组恰好产生一条终态历史（失败/取消/异常也不例外）
        fun finalizeGroup(
            key: DeployGroupKey,
            items: List<DeployItem>,
            taskId: String,
            startTime: Long,
            server: com.alianga.idea.deploy.model.ServerConfig?,
            status: HistoryRecord.OperationStatus,
            error: String?,
            backupPath: String? = null,
            steps: Map<String, String> = emptyMap(),
            syncResult: SyncResult? = null
        ): DeployResult {
            val duration = System.currentTimeMillis() - startTime
            val effectiveSync = syncResult ?: SyncResult(false, duration = duration, error = error ?: "")
            val success = status == HistoryRecord.OperationStatus.SUCCESS
            val reportGroup = server?.let {
                ReportBuilder.buildReportGroup(
                    server = it,
                    sourceBaseDir = key.sourceBaseDir,
                    remoteBaseDir = key.remoteBaseDir,
                    localPaths = items.map { item -> item.localPath },
                    relativePaths = items.map { item -> item.relativePath },
                    success = success,
                    duration = duration,
                    totalSize = effectiveSync.totalSize,
                    output = effectiveSync.output,
                    transferredFileList = effectiveSync.transferredFileList,
                    backupPath = backupPath
                )
            }
            val result = DeployResult(
                success = success,
                taskId = taskId,
                backupPath = backupPath,
                transferredFiles = effectiveSync.transferredFiles,
                totalSize = effectiveSync.totalSize,
                duration = duration,
                error = error,
                reportGroup = reportGroup
            )
            results.add(result)
            // 1.1.3 4.2：释放同目标锁（未获取过的 key 为 no-op）
            PreflightService.TargetLocks.release(PreflightService.TargetLocks.keyOf(key.serverId, key.remoteBaseDir))
            // 1.1.3 3.5：计划快照随终态历史固化
            val snapshot = buildSnapshot(
                releaseId = taskId, type = "DEPLOY", server = server, serverId = key.serverId,
                sourcePath = key.sourceBaseDir, targetPath = key.remoteBaseDir,
                mappingId = key.mappingId, mappingName = mappingNameOf(key.mappingId),
                backupDir = key.backupDir ?: "", backupSource = key.backupSource ?: "",
                unzipDest = key.unzipDest ?: "", preCommand = key.preCommand ?: "", postCommand = key.postCommand ?: "",
                excludePatterns = key.excludePatterns, relativePaths = items.map { it.relativePath }, withManifest = true
            )
            saveGroupHistory(key, items, effectiveSync, duration, status, backupPath, steps, reportGroup, snapshot)
            return result
        }
        groups.forEach { (key, groupItems) ->
            val startTime = System.currentTimeMillis()
            val taskId = UUID.randomUUID().toString().substring(0, 8)
            val server = ServerManager.getInstance().getServer(key.serverId)
            // 每个分组开始前检查取消状态（1.1.3：取消同样写 CANCELLED 终态历史）
            if (cancelToken?.isCancelled() == true) {
                groupLog(serverLogCallback, logCallback, key.serverId, DeployXBundle.message("toolwindow.log.aborted"))
                finalizeGroup(key, groupItems, taskId, startTime, server, HistoryRecord.OperationStatus.CANCELLED,
                    DeployXBundle.message("deploy.error.cancelled"))
                return@forEach
            }
            val groupLog: (String) -> Unit = { line ->
                if (serverLogCallback != null) serverLogCallback.invoke(key.serverId, line) else logCallback?.invoke(line)
            }
            if (server == null) {
                val result = finalizeGroup(key, groupItems, taskId, startTime, server, HistoryRecord.OperationStatus.FAILED,
                    DeployXBundle.message("deploy.error.serverNotFound", key.serverId))
                groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
                return@forEach
            }
            // 1.1.3 3.1：预检阻断的分组不执行任何写操作
            preflightBlocked[key]?.let { error ->
                groupLog(DeployXBundle.message("deploy.log.errorLog", error))
                finalizeGroup(key, groupItems, taskId, startTime, server, HistoryRecord.OperationStatus.FAILED, error)
                return@forEach
            }
            // 1.1.3 4.1：预检阶段事件（批量预检已在分组前完成，此处发布其结果）
            publishStage(taskId, key.serverId, DeploymentStep.PREFLIGHT,
                if (preflightBlocked.containsKey(key)) TaskEvent.StageStatus.FAIL else TaskEvent.StageStatus.OK)
            // 1.1.3 4.2：同目标部署锁（跨面板/跨 Action 防并发写同一 serverId+target）
            if (!PreflightService.TargetLocks.tryAcquire(PreflightService.TargetLocks.keyOf(key.serverId, key.remoteBaseDir))) {
                val error = DeployXBundle.message("deploy.error.targetBusy", key.serverId, key.remoteBaseDir)
                groupLog(DeployXBundle.message("deploy.log.errorLog", error))
                finalizeGroup(key, groupItems, taskId, startTime, server, HistoryRecord.OperationStatus.FAILED, error)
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
                    val result = finalizeGroup(key, groupItems, taskId, startTime, server, HistoryRecord.OperationStatus.FAILED,
                        DeployXBundle.message("deploy.error.cannotConnectToServer", "${server.displayAddress}$errorDetail"))
                    conn.disconnect()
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
            // 1.1.3 2.2：提前持有传输结果，取消/异常终态也能把已完成的传输信息写入历史
            var syncResult: SyncResult? = null
            var backupPath: String? = null
            try {
                // 步骤 1: 上传前命令（在备份和上传之前执行）
                if (!isLocal && !key.preCommand.isNullOrBlank()) {
                    cancelToken?.throwIfCancelled()
                    val resolvedPreCommand = ScriptRefResolver.resolve(key.preCommand, server, key.remoteBaseDir)
                    groupLog(DeployXBundle.message("deploy.log.preCommand", resolvedPreCommand))
                    val conn = sshConnection ?: return@forEach
                    var streamedPre = false
                    publishStage(taskId, key.serverId, DeploymentStep.PRE_COMMAND, TaskEvent.StageStatus.RUNNING)
                    val preStart = System.currentTimeMillis()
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
                    publishStage(taskId, key.serverId, DeploymentStep.PRE_COMMAND,
                        if (preResult.success) TaskEvent.StageStatus.OK else TaskEvent.StageStatus.FAIL,
                        errorCode = if (preResult.success) null else TransferErrorKind.classify(errorText = preResult.error).name,
                        durationMs = System.currentTimeMillis() - preStart)
                    if (!streamedPre && preResult.output.isNotBlank()) groupLog(DeployXBundle.message("deploy.log.preOutput", preResult.output.trim()))
                    if (!preResult.success) {
                        // 1.1.3：FAIL 策略下前置命令失败即终止部署，备份和上传均不得执行
                        if (key.preCommandFailurePolicy == CommandFailurePolicy.FAIL) {
                            groupLog(DeployXBundle.message("deploy.log.preCommandAborted", preResult.exitCode, preResult.error))
                            finalizeGroup(key, groupItems, taskId, startTime, server, HistoryRecord.OperationStatus.FAILED,
                                DeployXBundle.message("deploy.error.preCommandAborted", preResult.exitCode, preResult.error), steps = steps)
                            return@forEach
                        }
                        groupLog(DeployXBundle.message("deploy.log.preCommandExecuteFailed", preResult.exitCode, preResult.error))
                    } else {
                        groupLog(DeployXBundle.message("deploy.log.preCommandSuccess"))
                    }
                }

                // 步骤 2: 备份（在上传之前执行，确保备份的是旧版本）-- LOCAL 服务器跳过
                val backupDir = key.backupDir
                if (!isLocal && sshConnection != null && !backupDir.isNullOrBlank()) {
                    cancelToken?.throwIfCancelled()
                    val backupStart = System.currentTimeMillis()
                    publishStage(taskId, key.serverId, DeploymentStep.BACKUP, TaskEvent.StageStatus.RUNNING)
                    val backupResult = if (!key.backupSource.isNullOrBlank()) {
                        groupLog(DeployXBundle.message("deploy.log.backupConfigSource", if (needsSshConnection) 4 else 2, key.backupSource, backupDir))
                        BackupService.doBackup(sshConnection, key.backupSource, backupDir, groupLog, cancelToken, taskTag = taskId)
                    } else {
                        groupLog(DeployXBundle.message("deploy.log.backupSelectedFiles", if (needsSshConnection) 4 else 2, backupDir))
                        BackupService.doBackupSelected(sshConnection, key.remoteBaseDir, groupItems.map { it.relativePath }, backupDir, groupLog, cancelToken, taskTag = taskId)
                    }
                    steps["backup"] = when { !backupResult.success -> "fail"; backupResult.path != null -> "ok"; else -> "skip" }
                    publishStage(taskId, key.serverId, DeploymentStep.BACKUP,
                        when {
                            backupResult.success && backupResult.path != null -> TaskEvent.StageStatus.OK
                            backupResult.success -> TaskEvent.StageStatus.SKIPPED
                            else -> TaskEvent.StageStatus.FAIL
                        },
                        errorCode = if (backupResult.success) null else TransferErrorKind.classify(errorText = backupResult.error).name,
                        durationMs = System.currentTimeMillis() - backupStart)
                    if (!backupResult.success) {
                        // 1.1.3 2.2：备份失败同样写终态历史
                        val result = finalizeGroup(key, groupItems, taskId, startTime, server, HistoryRecord.OperationStatus.FAILED,
                            DeployXBundle.message("deploy.error.backupFailed", backupResult.error ?: ""),
                            backupPath = backupResult.path, steps = steps)
                        groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
                        return@forEach
                    }
                    backupPath = backupResult.path
                } else {
                    // 1.1.3 4.1：备份未启用 → SKIPPED 事件
                    publishStage(taskId, key.serverId, DeploymentStep.BACKUP, TaskEvent.StageStatus.SKIPPED)
                    if (isLocal) {
                        groupLog(DeployXBundle.message("deploy.log.skipBackup", if (needsSshConnection) 4 else 2))
                    } else {
                        groupLog(DeployXBundle.message("deploy.log.skipBackup", if (needsSshConnection) 4 else 2))
                    }
                }

                // 步骤 3: 上传文件（使用 rsync 命令；LOCAL 服务器走本地拷贝）
                cancelToken?.throwIfCancelled()
                val uploadStep = if (needsSshConnection) 2 else 1
                groupLog(DeployXBundle.message("deploy.log.batchUpload", uploadStep, if (needsSshConnection) 4 else 2))
                publishStage(taskId, key.serverId, DeploymentStep.UPLOAD, TaskEvent.StageStatus.RUNNING)
                val uploadStart = System.currentTimeMillis()
                val wrappedProgress = progressCallback?.let { cb ->
                    { p: RsyncWrapper.SyncProgress ->
                        publishStage(taskId, key.serverId, DeploymentStep.UPLOAD, TaskEvent.StageStatus.RUNNING, bytesDone = p.transferredBytes)
                        cb(p)
                    }
                }
                val uploadResult = TransferService.getInstance().transferFilesFrom(
                    sourceBaseDir = key.sourceBaseDir,
                    remoteBaseDir = key.remoteBaseDir,
                    relativePaths = relativePaths,
                    serverConfig = server,
                    options = SyncOptions(excludePatterns = key.excludePatterns),
                    logCallback = groupLog,
                    progressCallback = wrappedProgress,
                    cancelToken = cancelToken
                )
                syncResult = uploadResult
                steps["upload"] = if (uploadResult.success) "ok" else "fail"
                publishStage(taskId, key.serverId, DeploymentStep.UPLOAD,
                    if (uploadResult.success) TaskEvent.StageStatus.OK else TaskEvent.StageStatus.FAIL,
                    errorCode = if (uploadResult.success) null else TransferErrorKind.classify(errorText = uploadResult.error).name,
                    durationMs = System.currentTimeMillis() - uploadStart)
                if (!uploadResult.success) {
                    // 1.1.3 2.2：上传失败也写终态历史
                    val result = finalizeGroup(key, groupItems, taskId, startTime, server, HistoryRecord.OperationStatus.FAILED,
                        DeployXBundle.message("deploy.error.uploadFailed", uploadResult.error ?: ""),
                        backupPath = backupPath, steps = steps, syncResult = uploadResult)
                    groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
                    return@forEach
                }
                groupLog(DeployXBundle.message("deploy.log.uploadComplete"))

                // 如果不需要 SSH 连接（LOCAL 服务器或无 SSH 步骤），直接完成
                if (!needsSshConnection) {
                    val duration = System.currentTimeMillis() - startTime
                    groupLog(DeployXBundle.message("deploy.log.deployGroupComplete", duration))
                    finalizeGroup(key, groupItems, taskId, startTime, server, HistoryRecord.OperationStatus.SUCCESS,
                        error = null, steps = steps, syncResult = uploadResult)
                    return@forEach
                }

                // 步骤 4: 解压（1.1.1：支持 zip/tar.gz/tgz/tar 等多种格式，多压缩包逐个解压，不再直接报错中止）
                if (!key.unzipDest.isNullOrBlank()) {
                    cancelToken?.throwIfCancelled()
                    val archiveItems = groupItems.filter { BackupService.archiveCommandFor(it.relativePath) != null }
                    when {
                        archiveItems.isEmpty() -> {
                            publishStage(taskId, key.serverId, DeploymentStep.UNZIP, TaskEvent.StageStatus.SKIPPED)
                            groupLog(DeployXBundle.message("deploy.log.skipUnzipNoZip"))
                        }
                        else -> {
                            val conn = sshConnection ?: return@forEach
                            val unzipStart = System.currentTimeMillis()
                            publishStage(taskId, key.serverId, DeploymentStep.UNZIP, TaskEvent.StageStatus.RUNNING)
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
                            publishStage(taskId, key.serverId, DeploymentStep.UNZIP,
                                if (allExtracted) TaskEvent.StageStatus.OK else TaskEvent.StageStatus.FAIL,
                                durationMs = System.currentTimeMillis() - unzipStart)
                            if (!allExtracted) {
                                // 1.1.3 2.2：上传已生效但解压失败 → 部分成功终态（不算完整成功）
                                // 1.1.3 3.3：自动补偿（可选配置）——立即用本次备份恢复
                                val compensationNote = tryCompensate(server, backupPath, key.remoteBaseDir, groupLog, steps)
                                // 1.1.3 9.1：终态由状态机按步骤结果统一推导（与单路径一致）
                                val result = finalizeGroup(key, groupItems, taskId, startTime, server,
                                    DeploymentStateMachine.deriveFromStepResultsMap(steps),
                                    DeployXBundle.message("deploy.error.unzipFailed", firstError) + compensationNote,
                                    backupPath = backupPath, steps = steps, syncResult = uploadResult)
                                groupLog(DeployXBundle.message("deploy.log.errorLog", result.error ?: ""))
                                return@forEach
                            }
                            groupLog(DeployXBundle.message("deploy.log.unzipSuccess", key.unzipDest))
                        }
                    }
                } else {
                    publishStage(taskId, key.serverId, DeploymentStep.UNZIP, TaskEvent.StageStatus.SKIPPED)
                    groupLog(DeployXBundle.message("deploy.log.skipUnzipNoDest"))
                }

                // 步骤 5: 上传后命令（未配置 → SKIPPED 事件）
                if (key.postCommand.isNullOrBlank()) {
                    publishStage(taskId, key.serverId, DeploymentStep.POST_COMMAND, TaskEvent.StageStatus.SKIPPED)
                }
                if (!key.postCommand.isNullOrBlank()) {
                    cancelToken?.throwIfCancelled()
                    val resolvedPostCommand = ScriptRefResolver.resolve(key.postCommand, server, key.remoteBaseDir)
                    groupLog(DeployXBundle.message("deploy.log.postCommand", resolvedPostCommand))
                    val conn = sshConnection ?: return@forEach
                    val postStart = System.currentTimeMillis()
                    publishStage(taskId, key.serverId, DeploymentStep.POST_COMMAND, TaskEvent.StageStatus.RUNNING)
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
                    publishStage(taskId, key.serverId, DeploymentStep.POST_COMMAND,
                        if (postResult.success) TaskEvent.StageStatus.OK else TaskEvent.StageStatus.FAIL,
                        errorCode = if (postResult.success) null else TransferErrorKind.classify(errorText = postResult.error).name,
                        durationMs = System.currentTimeMillis() - postStart)
                    if (!streamedPost && postResult.output.isNotBlank()) groupLog(DeployXBundle.message("deploy.log.postOutput", postResult.output.trim()))
                    if (!postResult.success && key.postCommandFailurePolicy == CommandFailurePolicy.FAIL) {
                        // 1.1.3 2.2：文件已生效但后置命令失败 → 部分成功终态，通知、结果、历史和报告均不得显示完整成功
                        groupLog(DeployXBundle.message("deploy.log.postCommandFailedOverall", postResult.exitCode, postResult.error))
                        // 1.1.3 3.3：自动补偿（可选配置）——文件已生效但部署未完成时立即用本次备份恢复
                        val compensationNote = tryCompensate(server, backupPath, key.remoteBaseDir, groupLog, steps)
                        // 1.1.3 9.1：终态由状态机按步骤结果统一推导（与单路径一致）
                        finalizeGroup(key, groupItems, taskId, startTime, server,
                            DeploymentStateMachine.deriveFromStepResultsMap(steps),
                            DeployXBundle.message("deploy.error.postCommandFailed", postResult.exitCode, postResult.error) + compensationNote,
                            backupPath = backupPath, steps = steps, syncResult = uploadResult)
                        return@forEach
                    }
                    if (!postResult.success) groupLog(DeployXBundle.message("deploy.log.postCommandExecuteFailed", postResult.exitCode, postResult.error))
                    else groupLog(DeployXBundle.message("deploy.log.postCommandSuccess"))
                }

                val duration = System.currentTimeMillis() - startTime
                groupLog(DeployXBundle.message("deploy.log.deployGroupComplete", duration))
                finalizeGroup(key, groupItems, taskId, startTime, server, HistoryRecord.OperationStatus.SUCCESS,
                    error = null, backupPath = backupPath, steps = steps, syncResult = uploadResult)
            } catch (e: DeployCancelledException) {
                // 1.1.3 2.2：取消写 CANCELLED 终态历史（含已完成步骤与传输信息）
                groupLog(DeployXBundle.message("toolwindow.log.aborted"))
                // 1.1.3 4.1：执行中的阶段置为 CANCELLED（不显示 100%）
                markRunningStagesTerminal(taskId, TaskEvent.StageStatus.CANCELLED)
                // 1.1.3 3.3：取消补偿——传输已开始（可能有部分文件落地）且启用了备份时恢复现场
                val compensationNote = if (syncResult != null) {
                    tryCompensate(server, backupPath, key.remoteBaseDir, groupLog, steps)
                } else ""
                finalizeGroup(key, groupItems, taskId, startTime, server, HistoryRecord.OperationStatus.CANCELLED,
                    DeployXBundle.message("deploy.error.cancelled") + compensationNote,
                    backupPath = backupPath, steps = steps, syncResult = syncResult)
            } catch (e: Exception) {
                // 1.1.3 2.2：异常写 FAILED 终态历史
                LOG.error("Batch deploy group failed", e)
                // 1.1.3 4.1：执行中的阶段置为 FAIL
                markRunningStagesTerminal(taskId, TaskEvent.StageStatus.FAIL)
                val error = DeployXBundle.message("deploy.error.deployException", e.message ?: "")
                finalizeGroup(key, groupItems, taskId, startTime, server, HistoryRecord.OperationStatus.FAILED,
                    error, backupPath = backupPath, steps = steps, syncResult = syncResult)
                groupLog(DeployXBundle.message("deploy.log.errorLog", error))
            } finally {
                sshConnection?.disconnect()
            }
        }

        // 1.1.3 2.2：核对「预期分组数 = 实际终态数」，任何分组都必须恰好产生一条终态记录
        if (results.size != groups.size) {
            LOG.warn("deployBatch terminal-state mismatch: expected ${groups.size} groups, got ${results.size} results")
        }

        return results
    }

    /**
     * 1.1.3（docs/1.1.3-预计增强.md 3.2）：完整部署预演。
     *
     * 与真实执行共用同一份 [DeploymentPlan] 推导（9.1 状态机），
     * 展示将要发生的全部内容：服务器与传输后端、启用的步骤链、
     * 备份源→目的地、归档→解压目的地、前后置命令、待部署文件清单。
     * **零写操作**：不执行任何命令、不备份、不上传、不解压、不执行 hook。
     */
    fun previewDeployPlan(request: DeployRequest, logCallback: ((String) -> Unit)? = null) {
        val server = ServerManager.getInstance().getServer(request.serverId)
        if (server == null) {
            logCallback?.invoke(DeployXBundle.message("deploy.error.serverNotFound", request.serverId))
            return
        }
        val syncContents = SingleDeployPaths.syncContents(request.localPath, File(request.localPath).isDirectory, request.remotePath)
        val plan = DeploymentPlan(
            preCommand = request.preCommand != null,
            backup = request.backupDir != null,
            upload = true,
            unzip = request.unzipDest != null,
            postCommand = request.postCommand != null
        )

        fun log(line: String) = logCallback?.invoke(line)
        log(DeployXBundle.message("deploy.preview.header"))
        log(DeployXBundle.message("deploy.log.server", server.displayAddress))
        log(DeployXBundle.message("deploy.log.localPath", request.localPath))
        log(DeployXBundle.message("deploy.log.remotePath", request.serverId, request.remotePath))

        // 传输后端（与真实执行同一决策来源）
        val backend = runCatching {
            when (TransferService.decideMethod(
                runCatching { TransferService.TransferMode.valueOf(com.alianga.idea.deploy.config.FileSyncSettings.getInstance().transferMode) }
                    .getOrDefault(TransferService.TransferMode.AUTO),
                RsyncWrapper.isRsyncAvailable()
            ) ?: "unavailable") {
                "rsync" -> "rsync"
                "sftp" -> "SFTP"
                else -> DeployXBundle.message("deploy.preview.backendUnavailable")
            }
        }.getOrDefault("rsync")
        log(DeployXBundle.message("deploy.preview.backend", backend))
        if (server.isLocal) log(DeployXBundle.message("deploy.preview.localServer"))

        // 启用步骤链（与真实执行同一状态机）
        log(DeployXBundle.message("deploy.preview.stepsHeader", plan.enabledSteps.joinToString(" → ") { DeployXBundle.message("task.progress.stage." + it.historyKey) }))

        // 预检
        log(DeployXBundle.message("deploy.preview.step.preflight"))

        // 前置命令
        if (plan.preCommand) {
            log(DeployXBundle.message("deploy.preview.step.preCommand", request.preCommand ?: ""))
        }

        // 备份：源 → 目的地
        if (plan.backup) {
            val backupSource = request.backupSource?.ifBlank { null }
                ?: SingleDeployPaths.defaultBackupSource(request.localPath, request.remotePath, syncContents)
            log(DeployXBundle.message("deploy.preview.step.backup", backupSource, request.backupDir ?: ""))
        } else {
            log(DeployXBundle.message("deploy.preview.step.noBackup"))
        }

        // 上传：文件清单（部署时刻，最多展示 20 项）
        val localFile = File(request.localPath)
        val rels = SingleDeployPaths.relativePaths(request.localPath, syncContents)
        log(DeployXBundle.message("deploy.preview.step.upload", rels.size))
        val manifestBase = if (syncContents) request.localPath else localFile.parent ?: request.localPath
        val manifest = com.alianga.idea.deploy.model.PlanSnapshot.computeManifest(
            manifestBase, if (syncContents) listOf(".") else rels
        )
        manifest.entries.take(20).forEach { (rel, _) ->
            log(DeployXBundle.message("deploy.preview.fileLine", rel))
        }
        if (manifest.size > 20) {
            log(DeployXBundle.message("deploy.preview.moreFiles", manifest.size - 20))
        }
        if (manifest.isEmpty() && rels.isNotEmpty()) {
            log(DeployXBundle.message("deploy.preview.manifestUnavailable"))
        }

        // 解压
        if (plan.unzip) {
            val archiveName = localFile.name
            val desc = com.alianga.idea.deploy.service.ArchiveDescriptor.of(archiveName)
            log(DeployXBundle.message("deploy.preview.step.unzip", archiveName, request.unzipDest ?: "",
                desc?.extractCommand ?: DeployXBundle.message("deploy.preview.unsupportedArchive")))
        } else {
            log(DeployXBundle.message("deploy.preview.step.noUnzip"))
        }

        // 后置命令
        if (plan.postCommand) {
            log(DeployXBundle.message("deploy.preview.step.postCommand", request.postCommand ?: ""))
        }

        log(DeployXBundle.message("deploy.preview.footer"))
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
     * 1.1.3 3.1：批量任务写操作前的统一预检（零写操作）。
     * 返回「分组键 → 预检失败错误文本」；阻断错误所在服务器的分组将被跳过执行。
     */
    private fun <K> runPreflightForGroups(
        byServer: Map<String, List<Pair<K, PreflightService.Target>>>
    ): Map<K, String> {
        val blocked = mutableMapOf<K, String>()
        byServer.forEach { (serverId, entries) ->
            val server = ServerManager.getInstance().getServer(serverId) ?: return@forEach
            val result = try {
                PreflightService.getInstance().check(server, entries.map { it.second })
            } catch (e: Exception) {
                LOG.warn("Preflight failed for $serverId; continuing without blocking", e)
                null
            }
            if (result != null && !result.pass) {
                val message = PreflightService.getInstance().formatFailure(result)
                entries.forEach { blocked[it.first] = message }
            }
        }
        return blocked
    }

    /** 1.1.3 4.1：把该任务所有仍处于 RUNNING 的阶段事件置为指定终态（失败/取消不显示 100%） */
    private fun markRunningStagesTerminal(taskId: String, terminal: TaskEvent.StageStatus) {
        runCatching {
            TaskEventBus.snapshot()[taskId]?.forEach { (serverId, stages) ->
                stages.forEach { (stage, event) ->
                    if (event.status == TaskEvent.StageStatus.RUNNING) {
                        publishStage(taskId, serverId, stage, terminal)
                    }
                }
            }
        }
    }

    /**
     * 1.1.3 4.1：发布阶段事件到任务事件总线（三级进度视图数据源）。
     */
    private fun publishStage(
        taskId: String,
        serverId: String,
        stage: DeploymentStep,
        status: TaskEvent.StageStatus,
        bytesDone: Long = 0,
        bytesTotal: Long = 0,
        errorCode: String? = null,
        durationMs: Long = 0
    ) {
        runCatching {
            TaskEventBus.publish(TaskEvent(taskId, serverId, stage, status, bytesDone, bytesTotal, errorCode, durationMs))
        }
        // 1.1.3 7.1：阶段事件同步写入运行 JSONL（异步落盘，可按 runId 检索）
        runCatching {
            RunEventLogger.fromStageEvent(
                TaskEvent(taskId, serverId, stage, status, bytesDone, bytesTotal, errorCode, durationMs),
                targetPath = ""
            )
        }
    }

    /**
     * 1.1.3（docs/1.1.3-预计增强.md 3.3）：失败/取消自动补偿（可选配置 autoRollbackOnFailure）。
     * 有本次部署备份时立即用备份恢复服务器；结果写入步骤链（compensation=ok/fail/skip）。
     * 返回需附加到错误信息末尾的补偿说明（无补偿时为空串）。
     */
    private fun tryCompensate(
        server: com.alianga.idea.deploy.model.ServerConfig,
        backupPath: String?,
        remoteBaseDir: String,
        log: (String) -> Unit,
        steps: MutableMap<String, String>
    ): String {
        if (!com.alianga.idea.deploy.config.FileSyncSettings.getInstance().autoRollbackOnFailure) return ""
        if (backupPath.isNullOrBlank()) {
            steps["compensation"] = "skip"
            return ""
        }
        log(DeployXBundle.message("deploy.log.compensating", backupPath))
        val (ok, err) = RollbackService.getInstance().compensate(server, backupPath, remoteBaseDir, log)
        steps["compensation"] = if (ok) "ok" else "fail"
        return if (ok) {
            "\n" + DeployXBundle.message("deploy.log.compensated", backupPath)
        } else {
            // 补偿失败升级提示：明确告知现场可能残留本次部署文件，需手动回滚
            "\n" + DeployXBundle.message("deploy.log.compensationFailed", err ?: "")
        }
    }

    /** DeployGroupKey → 预检目标 */
    private fun preflightTargetOfDeployGroup(key: DeployGroupKey, items: List<DeployItem>) = PreflightService.Target(
        localBaseDir = key.sourceBaseDir,
        remoteBaseDir = key.remoteBaseDir,
        relativePaths = items.map { it.relativePath },
        backupDir = key.backupDir,
        unzipDest = key.unzipDest,
        firstArchiveName = items.map { it.relativePath }.firstOrNull { BackupService.archiveCommandFor(it) != null },
        excludePatterns = key.excludePatterns
    )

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
            ?: run {
                // 1.1.3 2.2：服务器不存在也写终态历史
                val error = DeployXBundle.message("deploy.error.serverNotFound", request.serverId)
                saveHistory(request, SyncResult(false, error = error), startTime, HistoryRecord.OperationStatus.FAILED, releaseId = taskId)
                return DeployResult(
                    success = false,
                    taskId = taskId,
                    error = error,
                    logs = listOf(DeployXBundle.message("deploy.log.serverNotFoundLog", request.serverId))
                )
            }

        val isLocal = server.isLocal

        // 1.1.3 3.1：单路径部署写操作前预检（零写操作）
        val preflightResult = try {
            PreflightService.getInstance().check(
                server,
                listOf(
                    PreflightService.Target(
                        localBaseDir = request.localPath,
                        remoteBaseDir = request.remotePath,
                        backupDir = request.backupDir,
                        unzipDest = request.unzipDest,
                        firstArchiveName = if (request.unzipDest.isNullOrBlank()) null else File(request.localPath).name,
                        excludePatterns = request.excludePatterns
                    )
                )
            )
        } catch (e: Exception) {
            LOG.warn("Preflight failed for single deploy; continuing without blocking", e)
            null
        }
        if (preflightResult != null && !preflightResult.pass) {
            val error = PreflightService.getInstance().formatFailure(preflightResult)
            logCallback?.invoke(DeployXBundle.message("deploy.log.errorLog", error))
            saveHistory(request, SyncResult(false, error = error), startTime, HistoryRecord.OperationStatus.FAILED, releaseId = taskId)
            return DeployResult(false, taskId = taskId, error = error, duration = System.currentTimeMillis() - startTime)
        }

        // 1.1.3 4.2：同目标部署锁
        val targetLockKey = PreflightService.TargetLocks.keyOf(request.serverId, request.remotePath)
        if (!PreflightService.TargetLocks.tryAcquire(targetLockKey)) {
            val error = DeployXBundle.message("deploy.error.targetBusy", request.serverId, request.remotePath)
            logCallback?.invoke(DeployXBundle.message("deploy.log.errorLog", error))
            saveHistory(request, SyncResult(false, error = error), startTime, HistoryRecord.OperationStatus.FAILED, releaseId = taskId)
            return DeployResult(false, taskId = taskId, error = error, duration = System.currentTimeMillis() - startTime)
        }

        // 1.1.1：单路径部署的源 / 目标语义，部署与重新执行同一规则（避免 lib/lib 嵌套）
        val syncContents = SingleDeployPaths.syncContents(request.localPath, File(request.localPath).isDirectory, request.remotePath)
        val steps = linkedMapOf<String, String>()  // 1.1.1：各步骤真实结果
        // 1.1.3 2.2：提前持有传输结果与备份路径，取消/异常终态也能把已完成信息写入历史
        var syncResult: SyncResult? = null
        var backupPath: String? = null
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
                // 1.1.3 2.2：连接失败也写终态历史
                val error = DeployXBundle.message("deploy.error.cannotConnectToServer", "${server.displayAddress}$errorDetail")
                saveHistory(request, SyncResult(false, error = error), startTime, HistoryRecord.OperationStatus.FAILED, releaseId = taskId)
                return DeployResult(
                    success = false,
                    taskId = taskId,
                    error = error,
                    logs = listOfNotNull(
                        DeployXBundle.message("deploy.log.cannotConnectServerLog"),
                        connectResult.errorMessage?.let { DeployXBundle.message("deploy.log.detailLog", it) }
                    ),
                    duration = System.currentTimeMillis() - startTime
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
                val backupResult = BackupService.doBackup(sshConnection, backupSource, backupDir, logCallback, cancelToken, taskTag = taskId)
                steps["backup"] = when { !backupResult.success -> "fail"; backupResult.path != null -> "ok"; else -> "skip" }
                if (backupResult.success) {
                    logCallback?.invoke(DeployXBundle.message("deploy.log.backupSuccess", backupResult.path ?: ""))
                    backupPath = backupResult.path
                } else {
                    logCallback?.invoke(DeployXBundle.message("deploy.log.backupFailedErrorLog", backupResult.error ?: ""))
                    // 1.1.3 2.2：备份失败也写终态历史（此前直接返回，历史缺失）
                    saveHistory(request, SyncResult(false, error = DeployXBundle.message("deploy.error.backupFailed", backupResult.error ?: "")),
                        startTime, HistoryRecord.OperationStatus.FAILED, backupResult.path, steps, releaseId = taskId)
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
            val transferResult = TransferService.getInstance().transfer(
                request.localPath,
                request.remotePath,
                server,
                syncOptions,
                logCallback,
                progressCallback,
                cancelToken
            )
            syncResult = transferResult

            steps["upload"] = if (transferResult.success) "ok" else "fail"
            if (!transferResult.success) {
                logCallback?.invoke(DeployXBundle.message("deploy.log.uploadFailedErrorLog", transferResult.error ?: ""))
                saveHistory(request, transferResult, startTime, HistoryRecord.OperationStatus.FAILED, null, steps, releaseId = taskId)
                return DeployResult(
                    success = false,
                    taskId = taskId,
                    backupPath = backupPath,
                    error = DeployXBundle.message("deploy.error.uploadFailed", transferResult.error ?: ""),
                    logs = listOf(DeployXBundle.message("deploy.error.uploadFailed", transferResult.error ?: "")),
                    duration = System.currentTimeMillis() - startTime
                )
            }
            logCallback?.invoke(DeployXBundle.message("deploy.log.uploadComplete"))

            // 如果不需要 SSH 连接（LOCAL 服务器或无 SSH 步骤），直接完成
            if (!needsSshConnection) {
                val duration = System.currentTimeMillis() - startTime
                logCallback?.invoke(DeployXBundle.message("deploy.log.deployComplete", duration))
                saveHistory(request, transferResult, startTime, HistoryRecord.OperationStatus.SUCCESS, null, steps, releaseId = taskId)
                val reportGroup = ReportBuilder.buildReportGroup(
                    server = server,
                    sourceBaseDir = request.localPath,
                    remoteBaseDir = request.remotePath,
                    localPaths = listOf(request.localPath),
                    relativePaths = SingleDeployPaths.relativePaths(request.localPath, syncContents),
                    success = true,
                    duration = duration,
                    totalSize = transferResult.totalSize,
                    output = transferResult.output,
                    transferredFileList = transferResult.transferredFileList
                )
                return DeployResult(
                    success = true,
                    taskId = taskId,
                    transferredFiles = transferResult.transferredFiles,
                    totalSize = transferResult.totalSize,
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
                    // 1.1.3 3.3：自动补偿（可选配置）——立即用本次备份恢复
                    val compensationNote = tryCompensate(server, backupPath, request.remotePath, logCallback ?: {}, steps)
                    // 1.1.3 9.1：终态由状态机按步骤结果统一推导（与批量一致）
                    saveHistory(request, transferResult, startTime, DeploymentStateMachine.deriveFromStepResultsMap(steps), backupPath, steps, releaseId = taskId)
                    return DeployResult(
                        success = false,
                        taskId = taskId,
                        backupPath = backupPath,
                        transferredFiles = transferResult.transferredFiles,
                        totalSize = transferResult.totalSize,
                        error = DeployXBundle.message("deploy.error.unzipFailed", unzipResult.error ?: "") + compensationNote,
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
                    // 1.1.3 2.2：文件已生效但后置命令失败 → 部分成功终态，通知、结果、历史和报告均不得显示完整成功
                    logCallback?.invoke(DeployXBundle.message("deploy.log.postCommandFailedOverall", postResult.exitCode, postResult.error))
                    val duration = System.currentTimeMillis() - startTime
                    val error = DeployXBundle.message("deploy.error.postCommandFailed", postResult.exitCode, postResult.error)
                    // 1.1.3 3.3：自动补偿（可选配置）——文件已生效但部署未完成时立即用本次备份恢复
                    val compensationNote = tryCompensate(server, backupPath, request.remotePath, logCallback ?: {}, steps)
                    // 1.1.3 9.1：终态由状态机按步骤结果统一推导（与批量一致）
                    saveHistory(request, transferResult, startTime, DeploymentStateMachine.deriveFromStepResultsMap(steps), backupPath, steps, releaseId = taskId)
                    val reportGroup = ReportBuilder.buildReportGroup(
                        server = server,
                        sourceBaseDir = request.localPath,
                        remoteBaseDir = request.remotePath,
                        localPaths = listOf(request.localPath),
                        relativePaths = SingleDeployPaths.relativePaths(request.localPath, syncContents),
                        success = false,
                        duration = duration,
                        totalSize = transferResult.totalSize,
                        output = transferResult.output,
                        transferredFileList = transferResult.transferredFileList,
                        backupPath = backupPath
                    )
                    return DeployResult(
                        success = false,
                        taskId = taskId,
                        backupPath = backupPath,
                        transferredFiles = transferResult.transferredFiles,
                        totalSize = transferResult.totalSize,
                        duration = duration,
                        error = error + compensationNote,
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
            saveHistory(request, transferResult, startTime, HistoryRecord.OperationStatus.SUCCESS, backupPath, steps)

            val reportGroup = ReportBuilder.buildReportGroup(
                server = server,
                sourceBaseDir = request.localPath,
                remoteBaseDir = request.remotePath,
                localPaths = listOf(request.localPath),
                relativePaths = SingleDeployPaths.relativePaths(request.localPath, syncContents),
                success = true,
                duration = duration,
                totalSize = transferResult.totalSize,
                output = transferResult.output,
                transferredFileList = transferResult.transferredFileList,
                backupPath = backupPath
            )

            return DeployResult(
                success = true,
                taskId = taskId,
                backupPath = backupPath,
                transferredFiles = transferResult.transferredFiles,
                totalSize = transferResult.totalSize,
                duration = duration,
                reportGroup = reportGroup
            )
        } catch (e: DeployCancelledException) {
            // 1.1.3 2.2：取消写 CANCELLED 终态历史（含已完成步骤与传输信息）
            logCallback?.invoke(DeployXBundle.message("toolwindow.log.aborted"))
            // 1.1.3 3.3：取消补偿——传输已开始且启用了备份时恢复现场
            if (syncResult != null) {
                tryCompensate(server, backupPath, request.remotePath, logCallback ?: {}, steps)
            }
            saveHistory(request, syncResult ?: SyncResult(false, error = DeployXBundle.message("transfer.cancelled")),
                startTime, HistoryRecord.OperationStatus.CANCELLED, backupPath, steps, releaseId = taskId)
            return DeployResult(
                success = false,
                taskId = taskId,
                backupPath = backupPath,
                error = DeployXBundle.message("deploy.error.cancelled"),
                duration = System.currentTimeMillis() - startTime
            )
        } catch (e: Exception) {
            // 1.1.3 2.2：异常写 FAILED 终态历史
            LOG.error("Deploy failed", e)
            saveHistory(request, syncResult ?: SyncResult(false, error = e.message ?: ""),
                startTime, HistoryRecord.OperationStatus.FAILED, backupPath, steps, releaseId = taskId)
            logCallback?.invoke(DeployXBundle.message("deploy.log.deployExceptionErrorLog", e.message ?: ""))
            return DeployResult(
                success = false,
                taskId = taskId,
                backupPath = backupPath,
                error = DeployXBundle.message("deploy.error.deployException", e.message ?: ""),
                duration = System.currentTimeMillis() - startTime
            )
        } finally {
            sshConnection?.disconnect()
            // 1.1.3 4.2：释放同目标锁
            PreflightService.TargetLocks.release(targetLockKey)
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
        steps: Map<String, String> = emptyMap(),
        prebuiltReportGroup: com.alianga.idea.deploy.model.UpdateReportGroup? = null,
        snapshot: com.alianga.idea.deploy.model.PlanSnapshot? = null
    ) {
        val server = ServerManager.getInstance().getServer(key.serverId)
        // 1.1.3 2.2：终态出口已按真实状态构建报告（部分成功/失败不会显示完整成功），此处复用
        val reportGroup = prebuiltReportGroup ?: if (server != null) {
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
                mappingName = mappingNameOf(key.mappingId),
                releaseId = snapshot?.releaseId ?: "",
                planSnapshot = snapshot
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
        steps: Map<String, String> = emptyMap(),
        snapshot: com.alianga.idea.deploy.model.PlanSnapshot? = null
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
                stepResults = steps,
                releaseId = snapshot?.releaseId ?: "",
                planSnapshot = snapshot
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
        steps: Map<String, String> = emptyMap(),
        snapshot: com.alianga.idea.deploy.model.PlanSnapshot? = null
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
                mappingName = mappingNameOf(key.mappingId),
                releaseId = snapshot?.releaseId ?: "",
                planSnapshot = snapshot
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
        steps: Map<String, String> = emptyMap(),
        snapshot: com.alianga.idea.deploy.model.PlanSnapshot? = null,
        releaseId: String = ""
    ) {
        val syncContents = SingleDeployPaths.syncContents(request.localPath, File(request.localPath).isDirectory, request.remotePath)
        // 1.1.1：单路径部署所属映射（同服务器下最深层级）
        val mapping = MappingManager.getInstance().resolveMappingsByLocalPath(request.localPath)
            .map { it.mapping }.filter { it.serverId == request.serverId }.maxByOrNull { it.localDir.length }
        val server = ServerManager.getInstance().getServer(request.serverId)
        // 1.1.3 3.5：未显式传入快照时按请求就地构建（单路径部署全部终态都固化快照）
        val effectiveSnapshot = snapshot ?: buildSnapshot(
            releaseId = releaseId, type = "DEPLOY",
            server = server,
            serverId = request.serverId,
            sourcePath = request.localPath, targetPath = request.remotePath,
            mappingId = mapping?.effectiveId.orEmpty(), mappingName = mapping?.name.orEmpty(),
            backupDir = request.backupDir ?: "", backupSource = request.backupSource ?: "",
            unzipDest = request.unzipDest ?: "", preCommand = request.preCommand ?: "", postCommand = request.postCommand ?: "",
            excludePatterns = request.excludePatterns,
            relativePaths = SingleDeployPaths.relativePaths(request.localPath, syncContents),
            withManifest = true,
            // 1.1.3 3.2 修正：!contents 时源是「父目录下的自身名字」，清单根须为父目录；
            // contents 时清单根为源目录本身，用 "." 扫描
            manifestBase = if (syncContents) request.localPath else File(request.localPath).parent ?: request.localPath,
            manifestRels = if (syncContents) listOf(".") else SingleDeployPaths.relativePaths(request.localPath, syncContents)
        )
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
                mappingName = mapping?.name.orEmpty(),
                releaseId = effectiveSnapshot.releaseId,
                planSnapshot = effectiveSnapshot
            )
        )
    }

    /**
     * 1.1.3 3.5：构建计划快照（部署时刻固化映射/命令/路径/文件清单 SHA-256）。
     * 原映射被修改/删除后，历史详情与重放配置仍以快照为准。
     */
    private fun buildSnapshot(
        releaseId: String,
        type: String,
        server: com.alianga.idea.deploy.model.ServerConfig?,
        serverId: String,
        sourcePath: String,
        targetPath: String,
        mappingId: String,
        mappingName: String,
        backupDir: String,
        backupSource: String,
        unzipDest: String,
        preCommand: String,
        postCommand: String,
        excludePatterns: List<String>,
        relativePaths: List<String>,
        withManifest: Boolean,
        /** 清单扫描根（默认 sourcePath；单路径部署 !contents 时源在父目录下，需显式指定父目录） */
        manifestBase: String? = null,
        /** 清单相对路径（默认 relativePaths；contents 模式用 "." 扫描整个目录） */
        manifestRels: List<String>? = null
    ): com.alianga.idea.deploy.model.PlanSnapshot = com.alianga.idea.deploy.model.PlanSnapshot(
        releaseId = releaseId,
        createdAt = System.currentTimeMillis(),
        type = type,
        serverId = serverId,
        serverAddress = server?.displayAddress ?: serverId,
        sourcePath = sourcePath,
        targetPath = targetPath,
        mappingId = mappingId,
        mappingName = mappingName,
        backupDir = backupDir,
        backupSource = backupSource,
        unzipDest = unzipDest,
        preCommand = preCommand,
        postCommand = postCommand,
        excludePatterns = excludePatterns,
        relativePaths = relativePaths,
        fileManifest = if (withManifest) {
            com.alianga.idea.deploy.model.PlanSnapshot.computeManifest(
                manifestBase ?: sourcePath, manifestRels ?: relativePaths
            )
        } else emptyMap()
    )

    /** 1.1.1：映射 id → 名称（写入历史，映射之后被改名 / 删除也能看到当时的名称） */
    private fun mappingNameOf(id: String): String =
        MappingManager.getInstance().getMappingById(id)?.let { it.name.ifBlank { it.localDir } }.orEmpty()
}

