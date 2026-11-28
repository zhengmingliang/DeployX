package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.DeployXBundle
import com.alianga.idea.deploy.model.*
import com.alianga.idea.deploy.service.SingleDeployPaths
import com.intellij.openapi.diagnostic.Logger
import java.io.File

/**
 * 1.1.3（docs/1.1.3-预计增强.md 9.2）：部署历史写入统一出口（从 DeployService 拆出）。
 *
 * 单路径与批量部署共用同一组 save 系列 / buildSnapshot 函数，保证：
 * - stepResults / 计划快照 / 报告文本的生成规则只有一份
 * - DeployService 不再直接操作 HistoryManager 与报告格式化细节
 *
 * @author 郑明亮
 */
internal object DeployHistoryWriter {

    internal fun saveGroupHistory(
        key: DeployService.DeployGroupKey,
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
    internal fun saveDownloadGroupHistory(
        key: DeployService.DownloadGroupKey,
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
    internal fun saveUploadGroupHistory(
        key: DeployService.UploadGroupKey,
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
    internal fun saveHistory(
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
    internal fun buildSnapshot(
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
    internal fun mappingNameOf(id: String): String =
        MappingManager.getInstance().getMappingById(id)?.let { it.name.ifBlank { it.localDir } }.orEmpty()
}