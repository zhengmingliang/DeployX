package com.alianga.idea.deploy.action

import com.alianga.idea.deploy.DeployXBundle
import com.alianga.idea.deploy.model.ServerConfig
import com.alianga.idea.deploy.model.UploadItem
import com.alianga.idea.deploy.service.MappingManager
import com.alianga.idea.deploy.ui.dialog.ServerSelectionDialog
import com.alianga.idea.deploy.ui.toolwindow.FileSyncToolWindowPanel
import com.intellij.openapi.vfs.VirtualFile

/**
 * 快速推送 Action - upload-only，支持多文件/目录批量上传
 *
 * 与 SyncFileAction 的差异：
 * - 单服务器且无任何命令时跳过服务器选择对话框，直接执行
 * - 仅当存在前/后命令时才显示命令选项勾选框
 */
class QuickPushAction : AbstractDeployAction<UploadItem>() {

    override fun selectServers(
        servers: List<ServerConfig>,
        resolvedByFile: Map<VirtualFile, List<MappingManager.ResolvedMapping>>,
        fileCount: Int,
        context: ActionContext
    ): MultiServerSelectionResult? {
        if (servers.isEmpty()) return null
        val commandAvailability = ActionUtils.buildCommandAvailability(resolvedByFile.values.flatten())
        val hasAnyCommand = commandAvailability.values.any { it.hasPreCommand || it.hasPostCommand }
        val resolvedByServerId = ActionUtils.buildResolvedByServerId(resolvedByFile)
        // 1.0.8：存在嵌套父子映射歧义时必须弹对话框，让用户手动选择使用哪条映射
        val hasMappingChoices = ActionUtils.hasMappingChoices(resolvedByServerId)

        // 单服务器且无任何命令、无映射歧义：直接执行，不弹对话框
        if (servers.size == 1 && !hasAnyCommand && !hasMappingChoices) {
            return MultiServerSelectionResult(
                servers = listOf(servers.first()),
                executePreCommand = false,
                executePostCommand = false
            )
        }

        val dialog = ServerSelectionDialog(
            servers,
            dialogTitle(),
            dialogMessage(fileCount),
            showCommandOptions = hasAnyCommand,
            commandAvailabilityByServerId = commandAvailability,
            resolvedByServerId = resolvedByServerId,
            okText = okText(),
            hiddenServerCount = context.hiddenServerCount,
            selectedPaths = context.selectedPaths
        )
        if (!dialog.showAndGet()) return null
        val selected = dialog.selectedServers.ifEmpty { listOfNotNull(dialog.selectedServer) }
        if (selected.isEmpty()) return null
        return MultiServerSelectionResult(
            selected,
            dialog.executePreCommand,
            dialog.executePostCommand,
            mappingIdsByServerId = dialog.selectedMappingIdsByServerId
        )
    }

    override fun okText(): String = DeployXBundle.message("dialog.server.select.ok.push")

    override fun dialogTitle(): String =
        DeployXBundle.message("dialog.server.select.title.push")

    override fun dialogMessage(fileCount: Int): String =
        DeployXBundle.message("dialog.server.select.message.push", fileCount)

    override fun buildItems(
        resolvedByFile: Map<VirtualFile, List<MappingManager.ResolvedMapping>>,
        targetServer: ServerConfig,
        selection: ServerSelectionResult
    ): List<UploadItem> {
        return resolvedByFile.mapNotNull { (file, resolvedMappings) ->
            // 1.0.8：嵌套映射场景下优先使用用户在对话框中手动选择的映射（selection.mappingId），
            // 未选择时按最长 localDir 前缀选最具体的（最深层级）映射
            val resolved = ActionUtils.pickResolvedByServer(resolvedMappings, targetServer.id, selection.mappingId)
                ?: return@mapNotNull null
            val mapping = resolved.mapping
            UploadItem(
                localPath = file.path,
                isDirectory = file.isDirectory,
                serverId = targetServer.id,
                mappingId = mapping.effectiveId,
                sourceBaseDir = mapping.localDir,
                remoteBaseDir = mapping.remoteDir,
                relativePath = resolved.relativePath,
                excludePatterns = mapping.exclude,
                preCommand = if (selection.executePreCommand && mapping.effectivePreCommandEnabled) mapping.preCommand.ifBlank { null } else null,
                postCommand = if (selection.executePostCommand && mapping.effectivePostCommandEnabled) mapping.postCommand.ifBlank { null } else null,
                preCommandFailurePolicy = mapping.preCommandFailurePolicy,
                postCommandFailurePolicy = mapping.postCommandFailurePolicy
            )
        }
    }

    override fun executeBatch(panel: FileSyncToolWindowPanel, items: List<UploadItem>) {
        panel.executeUploadBatch(items)
    }

    override fun actionText(): String = DeployXBundle.message("action.quickPush.text")
    override fun actionDescription(): String = DeployXBundle.message("action.quickPush.description")
}
