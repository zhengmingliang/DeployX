package com.alianga.idea.deploy.action

import com.alianga.idea.deploy.DeployXBundle
import com.alianga.idea.deploy.model.ServerConfig
import com.alianga.idea.deploy.model.UploadItem
import com.alianga.idea.deploy.service.MappingManager
import com.alianga.idea.deploy.ui.toolwindow.FileSyncToolWindowPanel
import com.intellij.openapi.vfs.VirtualFile

/**
 * 同步文件 Action - upload-only，支持多文件/目录批量上传
 *
 * 用户可在服务器选择对话框中手动勾选执行映射中的上传前/后命令。
 */
class SyncFileAction : AbstractDeployAction<UploadItem>() {

    override fun okText(): String = DeployXBundle.message("dialog.server.select.ok.push")

    override fun dialogTitle(): String =
        DeployXBundle.message("dialog.server.select.title")

    override fun dialogMessage(fileCount: Int): String =
        DeployXBundle.message("dialog.server.select.messageWithCount", fileCount)

    override fun showCommandOptions(): Boolean = true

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

    override fun actionText(): String = DeployXBundle.message("action.syncFile.text")
    override fun actionDescription(): String = DeployXBundle.message("action.syncFile.description")
}
