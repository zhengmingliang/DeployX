package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.model.HistoryRecord

/**
 * 回滚命令与选项（纯函数）。确认框里展示的命令原文与 [RollbackService] 实际执行的命令同源，
 * 保证「看到的就是要执行的」。
 *
 * @author 郑明亮
 */
object RollbackCommands {

    /** 回滚选项：回滚前先备份当前状态（推荐，默认开）、回滚后执行上传后命令（默认关） */
    data class Options(val backupFirst: Boolean = false, val runPostCommand: Boolean = false)

    /** Shell 单引号转义（与原 RollbackService.shellEscape 一致） */
    fun esc(path: String): String = path.replace("'", "'\\''")

    /**
     * 判断路径是否为"解压目标应为父目录"的形态。
     * 带扩展名的备份文件名提示 targetPath 记录的可能是单个文件（而非目录），
     * 此时 tar/unzip 的 -C/-d 目标必须用其父目录。
     */
    internal fun isFilePathTarget(targetPath: String): Boolean {
        val name = targetPath.trimEnd('/').substringAfterLast('/')
        if (name.isBlank()) return false
        // 无扩展名视为目录；有扩展名（如 .jar / .properties / .yml）视为单文件（点开头如 .bashrc 不算）
        val dot = name.lastIndexOf('.')
        return dot > 0 && name.length - dot in 2..12 &&
            name.substring(dot + 1).lowercase().all { it.isLetterOrDigit() }
    }

    /** 单文件目标时取父目录作为解压目标 */
    internal fun extractionTarget(targetPath: String): String =
        if (isFilePathTarget(targetPath)) targetPath.trimEnd('/').substringBeforeLast('/', targetPath) else targetPath

    /** 按备份文件扩展名选择解压命令（1.1.3 2.4：与列表/预览共用 ArchiveDescriptor；null 表示不支持该格式） */
    internal fun extractCommandFor(backupFile: String): String? =
        ArchiveDescriptor.of(backupFile)?.extractCommand

    /**
     * 还原命令：按备份文件扩展名分流（.zip 走 unzip -o，tar 系列走 tar -x*），
     * 目标为单文件路径时自动降级为其父目录（tar -C / unzip -d 均要求目录）。
     */
    fun restore(backupFile: String, targetDir: String): String {
        val effectiveTarget = extractionTarget(targetDir)
        val cmd = extractCommandFor(backupFile) ?: "tar -xzf"
        return when (cmd) {
            "unzip -o" -> "unzip -o '${esc(backupFile)}' -d '${esc(effectiveTarget)}' 2>&1"
            else -> "$cmd '${esc(backupFile)}' -C '${esc(effectiveTarget)}' 2>&1"
        }
    }

    /**
     * 列出备份文件内容的命令（1.1.3 2.4：与恢复命令共用 ArchiveDescriptor，
     * zip 用 unzip -l，tar.gz/tgz/tar.bz2/tar.xz/tar 各用对应 -t 变体）。
     * 由 [RollbackService] 在远程执行。
     */
    fun listCommand(backupFile: String): String {
        val quoted = "'${esc(backupFile)}'"
        return when (val desc = ArchiveDescriptor.of(backupFile)) {
            ArchiveDescriptor.ZIP -> "unzip -l $quoted 2>/dev/null"
            null -> "tar -tzf $quoted 2>/dev/null"
            else -> "${desc.listCommand} $quoted 2>/dev/null"
        }
    }

    /** 备份当前状态：放在原备份文件同目录，文件名 rollback-pre-<时间戳>.tar.gz */
    fun backupCurrentPath(backupFile: String, timestamp: String): String {
        val dir = backupFile.substringBeforeLast('/', "").ifEmpty { "/tmp" }
        return "$dir/rollback-pre-$timestamp.tar.gz"
    }

    fun backupCurrent(targetDir: String, archive: String): String =
        "tar -czf '${esc(archive)}' -C '${esc(targetDir)}' . 2>&1"

    fun postCommand(targetDir: String, post: String): String = "cd '${esc(targetDir)}' && ${post.trim()}"

    /** 将要执行的命令列表（确认框预览用） */
    fun preview(record: HistoryRecord, options: Options, timestamp: String): List<String> = buildList {
        if (options.backupFirst) add(backupCurrent(record.targetPath, backupCurrentPath(record.backupFilePath, timestamp)))
        add(restore(record.backupFilePath, record.targetPath))
        if (options.runPostCommand && record.postCommand.isNotBlank()) add(postCommand(record.targetPath, record.postCommand))
    }

    /**
     * 回滚写入的历史记录：sourcePath = 使用的备份文件，backupDir = 回滚前备份的当前状态（未备份为空），
     * postCommand = 实际执行了的后置命令（未执行为空）。
     */
    fun historyRecord(
        record: HistoryRecord, status: HistoryRecord.OperationStatus, duration: Long,
        preArchive: String?, postRan: Boolean, files: List<String>, report: String
    ): HistoryRecord = HistoryRecord(
        id = com.alianga.idea.deploy.config.RecordIds.uuid(),
        type = HistoryRecord.OperationType.ROLLBACK,
        sourcePath = record.backupFilePath, serverId = record.serverId, targetPath = record.targetPath,
        fileCount = files.size, duration = duration, status = status,
        backupDir = preArchive.orEmpty(), postCommand = if (postRan) record.postCommand else "",
        transferredFiles = files, serverName = record.serverName, serverAddress = record.serverAddress,
        reportText = report, origin = "rollback"
    )

    /** 此后在同一服务器同一目标上又有多少次成功的部署 / 推送（其结果也会被覆盖） */
    fun newerSuccessfulCount(record: HistoryRecord, all: List<HistoryRecord>): Int = all.count {
        it.id != record.id && it.timestamp > record.timestamp && it.serverId == record.serverId &&
            it.targetPath == record.targetPath && it.status == HistoryRecord.OperationStatus.SUCCESS &&
            it.type in setOf(HistoryRecord.OperationType.DEPLOY, HistoryRecord.OperationType.SYNC, HistoryRecord.OperationType.UPLOAD)
    }
}
