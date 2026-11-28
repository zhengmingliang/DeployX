package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.DeployXBundle
import com.alianga.idea.deploy.config.FileSyncSettings
import com.alianga.idea.deploy.ssh.SshConnection
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date

/**
 * 备份/解压服务 - 从 DeployService 抽取的远程文件备份与解压逻辑。
 *
 * 仅依赖 [SshConnection]（通过参数传入），无服务单例依赖，便于独立测试与复用。
 */
object BackupService {

    data class BackupResult(val success: Boolean, val path: String? = null, val error: String? = null)
    data class UnzipResult(val success: Boolean, val error: String? = null)

    /**
     * 1.1.3（docs/1.1.3-预计增强.md 2.3）：备份源存在性检查三态。
     * 只有明确的「不存在」才允许跳过备份（视为首次部署）；检查本身失败必须 fail-closed，
     * 避免「启用备份」被权限错误、超时或连接中断静默绕过。
     */
    enum class SourceCheck { EXISTS, NOT_FOUND, CHECK_FAILED }

    /**
     * 分类存在性检查结果：
     * - 命令成功 → EXISTS
     * - 命令已在远端 shell 执行且退出码为 1 → NOT_FOUND（test -e 为假 / cd 失败 / 候选全不存在）
     * - 其余（会话未连接、超时、异常退出码 -1、shell 错误 ≥2）→ CHECK_FAILED
     */
    internal fun classifySourceCheck(result: SshConnection.CommandResult): SourceCheck = when {
        result.success -> SourceCheck.EXISTS
        result.exitCode == 1 -> SourceCheck.NOT_FOUND
        else -> SourceCheck.CHECK_FAILED
    }

    /** 1.1.3 2.3：CHECK_FAILED 时的统一错误文案（fail-closed） */
    internal fun checkFailedError(source: String, result: SshConnection.CommandResult): String =
        DeployXBundle.message(
            "deploy.error.backupCheckFailed", source,
            result.error.ifBlank { "exit code ${result.exitCode}" }
        )

    /** 1.1.3 2.3：准备目录（mkdir -p）失败必须中止，避免备份/解压落到错误路径 */
    internal fun prepareDirError(dir: String, result: SshConnection.CommandResult): String =
        DeployXBundle.message(
            "deploy.error.backupDirPrepareFailed", dir,
            result.error.ifBlank { "exit code ${result.exitCode}" }
        )

    /**
     * 将本次选择的多个远程文件/目录打成一个 tar.gz 备份包。
     *
     * 备份命名规则：以备份文件/目录名（取首个相对路径的末段名，可截断）为前缀 + _bak + 日期，
     * 例如单文件 `updates_bak_20260712_025456.tar.gz`；多文件时为 `dir_2files_bak_<时间戳>.tar.gz`。
     */
    fun doBackupSelected(
        sshConnection: SshConnection,
        remoteBaseDir: String,
        relativePaths: List<String>,
        backupDir: String,
        logCallback: ((String) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null,
        /** 1.1.3 4.2：任务标识（taskId 等）——加入备份文件名，避免并发任务同秒同名碰撞 */
        taskTag: String? = null
    ): BackupResult {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss").format(Date())
        val tagSuffix = taskTag?.takeIf { it.isNotBlank() }?.let { "_$it" } ?: ""

        val candidates = relativePaths.map { it.trim('/') }.filter { it.isNotBlank() }
        // 单条复合命令批量探测存在性：O(1) 次 SSH 往返替代逐文件 test -e 的 O(N) 次往返
        // 1.1.3 2.3：检查失败（连接中断/超时/shell 错误）fail-closed，不得当作首次部署跳过备份
        val checkCmd = buildExistenceCheckCommand(remoteBaseDir, candidates)
        val existingPaths: List<String> = if (checkCmd == null) emptyList() else {
            val checkResult = sshConnection.executeCommand(checkCmd, cancelToken = cancelToken)
            when (classifySourceCheck(checkResult)) {
                SourceCheck.CHECK_FAILED -> {
                    val error = checkFailedError(remoteBaseDir, checkResult)
                    logCallback?.invoke(DeployXBundle.message("deploy.log.errorLog", error))
                    return BackupResult(false, error = error)
                }
                else -> parseExistingPaths(checkResult, candidates)
            }
        }

        if (existingPaths.isEmpty()) {
            logCallback?.invoke(DeployXBundle.message("deploy.log.skipBackupFirstDeploy"))
            return BackupResult(true, null)
        }

        // 备份文件名前缀：取首个已存在路径的末段名（文件名或目录名），
        // 截断过长名称避免文件名超限，并清理特殊字符。
        val firstPath = existingPaths.first()
        val rawName = firstPath.trim('/').substringAfterLast('/').ifBlank { firstPath.trim('/') }
        val cleanName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.', '_').ifBlank { "deploy" }
        val safeName = if (cleanName.length > 32) cleanName.substring(0, 32) else cleanName
        // 单文件直接用其名；多文件用“首个名_nfiles”以体现批量
        val prefix = if (existingPaths.size == 1) safeName else "${safeName}_${existingPaths.size}files"
        val backupFile = "${backupDir.trimEnd('/')}/${prefix}_bak_${timestamp}${tagSuffix}.tar.gz"

        // 1.1.3 2.3：备份目录创建失败必须中止（tar 会把文件写到错误位置）
        val mkdirResult = sshConnection.executeCommand("mkdir -p ${shellQuote(backupDir)}", cancelToken = cancelToken)
        if (!mkdirResult.success) {
            val error = prepareDirError(backupDir, mkdirResult)
            logCallback?.invoke(DeployXBundle.message("deploy.log.errorLog", error))
            return BackupResult(false, error = error)
        }

        logCallback?.invoke(DeployXBundle.message("deploy.log.compressingBackup", existingPaths.size, backupFile))
        existingPaths.forEach { logCallback?.invoke("  $it") }
        val quotedPaths = existingPaths.joinToString(" ") { shellQuote(it) }
        val result = sshConnection.executeCommand(
            "tar -czf ${shellQuote(backupFile)} -C ${shellQuote(remoteBaseDir)} $quotedPaths",
            cancelToken = cancelToken
        )
        return if (result.success) {
            logCallback?.invoke(DeployXBundle.message("deploy.log.backupCompleteFile", backupFile))
            pruneOldBackups(sshConnection, backupDir, prefix, logCallback)
            BackupResult(true, backupFile)
        } else {
            BackupResult(false, error = result.error)
        }
    }

    /**
     * 执行备份
     * - 压缩包文件 -> 加日期后缀直接复制到备份目录
     * - 目录或非压缩文件 -> 压缩为 tar.gz（名称+日期），移动到备份目录
     *
     * @param backupSource 远程源路径（具体的文件或目录）
     * @param backupDir 备份目标目录
     */
    fun doBackup(
        sshConnection: SshConnection,
        backupSource: String,
        backupDir: String,
        logCallback: ((String) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null,
        /** 1.1.3 4.2：任务标识（taskId 等）——加入备份文件名，避免并发任务同秒同名碰撞 */
        taskTag: String? = null
    ): BackupResult {
        // 检查源文件/目录是否存在
        // 1.1.3 2.3：fail-closed —— 权限错误、超时、连接中断不得被当成「首次部署」跳过备份
        val checkResult = sshConnection.executeCommand("test -e ${shellQuote(backupSource)}", cancelToken = cancelToken)
        when (classifySourceCheck(checkResult)) {
            SourceCheck.NOT_FOUND -> {
                logCallback?.invoke(DeployXBundle.message("deploy.log.skipBackupSourceNotFound", backupSource))
                return BackupResult(true, null)
            }
            SourceCheck.CHECK_FAILED -> {
                val error = checkFailedError(backupSource, checkResult)
                logCallback?.invoke(DeployXBundle.message("deploy.log.errorLog", error))
                return BackupResult(false, error = error)
            }
            SourceCheck.EXISTS -> { /* 继续备份 */ }
        }

        // 确保备份目录存在（1.1.3 2.3：mkdir 失败必须中止）
        val mkdirResult = sshConnection.executeCommand("mkdir -p ${shellQuote(backupDir)}", cancelToken = cancelToken)
        if (!mkdirResult.success) {
            val error = prepareDirError(backupDir, mkdirResult)
            logCallback?.invoke(DeployXBundle.message("deploy.log.errorLog", error))
            return BackupResult(false, error = error)
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss").format(Date())
        val tagSuffix = taskTag?.takeIf { it.isNotBlank() }?.let { "_$it" } ?: ""
        val sourceName = File(backupSource).name
        val isCompressed = sourceName.endsWith(".zip", true) ||
                sourceName.endsWith(".tar.gz", true) ||
                sourceName.endsWith(".tgz", true) ||
                sourceName.endsWith(".gz", true) ||
                sourceName.endsWith(".rar", true) ||
                sourceName.endsWith(".7z", true)

        val backupResult = if (isCompressed) {
            // 压缩包：加 _bak + 日期后缀，直接复制，保留原始扩展名（含 .tar.gz 双扩展名）
            val lowerName = sourceName.lowercase()
            val baseName: String
            val ext: String
            when {
                lowerName.endsWith(".tar.gz") -> { baseName = sourceName.removeSuffix(".tar.gz"); ext = "tar.gz" }
                lowerName.endsWith(".tar.bz2") -> { baseName = sourceName.removeSuffix(".tar.bz2"); ext = "tar.bz2" }
                lowerName.endsWith(".tar.xz") -> { baseName = sourceName.removeSuffix(".tar.xz"); ext = "tar.xz" }
                else -> { baseName = sourceName.substringBeforeLast("."); ext = sourceName.substringAfterLast(".") }
            }
            val backupFile = "$backupDir/${baseName}_bak_${timestamp}${tagSuffix}.$ext"
            logCallback?.invoke(DeployXBundle.message("deploy.log.archiveBackup", backupSource, backupFile))
            val copyResult = sshConnection.executeCommand("cp ${shellQuote(backupSource)} ${shellQuote(backupFile)}", cancelToken = cancelToken)
            Pair(copyResult, backupFile)
        } else {
            // 目录或非压缩文件：压缩为 tar.gz，命名统一为 {源名}_bak_{时间戳}.tar.gz
            val tarName = "${sourceName}_bak_${timestamp}${tagSuffix}.tar.gz"
            val tarPath = "$backupDir/$tarName"
            val sourceParent = File(backupSource).parent
            logCallback?.invoke(DeployXBundle.message("deploy.log.compressBackup", backupSource, tarPath))
            val tarResult = sshConnection.executeCommand(
                "tar -czf ${shellQuote(tarPath)} -C ${shellQuote(sourceParent ?: ".")} ${shellQuote(sourceName)}",
                cancelToken = cancelToken
            )
            Pair(tarResult, tarPath)
        }

        return if (backupResult.first.success) {
            logCallback?.invoke(DeployXBundle.message("deploy.log.backupComplete"))
            // 备份文件名形如 {前缀}_bak_时间戳.扩展名，取最后一段 _bak_ 之前的名称作为清理前缀
            val prunePrefix = backupResult.second.substringAfterLast('/').substringBeforeLast("_bak_")
            if (prunePrefix.isNotBlank()) pruneOldBackups(sshConnection, backupDir, prunePrefix, logCallback)
            // 返回具体的备份文件路径（而非备份目录），便于报告与回滚时定位
            BackupResult(true, backupResult.second)
        } else {
            logCallback?.invoke(DeployXBundle.message("deploy.log.backupFailedWarn", backupResult.first.error))
            BackupResult(false, error = backupResult.first.error)
        }
    }

    /**
     * 按扩展名判断归档类型对应的解压命令（null 表示不支持）。
     * 1.1.3 2.4：与回滚列表/恢复共用 ArchiveDescriptor，服务端常见 .tar.gz/.tgz/.tar 一并支持。
     */
    fun archiveCommandFor(path: String): String? = ArchiveDescriptor.of(path)?.extractCommand

    /**
     * 执行解压（1.1.1：按扩展名选择 unzip/tar，不再一侟 unzip，误解压 .jar 等会直接报清晰错误）
     */
    fun doUnzip(
        sshConnection: SshConnection,
        zipPath: String,
        destDir: String,
        cancelToken: DeployCancelToken? = null
    ): UnzipResult {
        val checkResult = sshConnection.executeCommand("test -f ${shellQuote(zipPath)}", cancelToken = cancelToken)
        if (!checkResult.success) {
            return UnzipResult(false, error = DeployXBundle.message("deploy.error.fileNotFound", zipPath))
        }

        val extractCmd = when (val cmd = archiveCommandFor(zipPath)) {
            "unzip -o" -> "unzip -o ${shellQuote(zipPath)} -d ${shellQuote(destDir)}"
            null -> return UnzipResult(false, error = DeployXBundle.message("deploy.error.unsupportedArchive", zipPath.substringAfterLast('/')))
            else -> "$cmd ${shellQuote(zipPath)} -C ${shellQuote(destDir)}"
        }

        // 1.1.3 2.3：解压目标目录创建失败必须中止，不再忽略
        val mkdirResult = sshConnection.executeCommand("mkdir -p ${shellQuote(destDir)}", cancelToken = cancelToken)
        if (!mkdirResult.success) {
            return UnzipResult(false, error = prepareDirError(destDir, mkdirResult))
        }

        val result = sshConnection.executeCommand(extractCmd, cancelToken = cancelToken)
        return if (result.success) {
            UnzipResult(true)
        } else {
            UnzipResult(false, error = result.error)
        }
    }

    /**
     * 备份成功后按设置 maxBackups 清理同一前缀的历史备份（1.1.1 复活死配置）。
     * 用 find + 单引号转义，避免 glob/shell 展开；超出的最旧备份删除，失败仅记日志不中断部署。
     */
    private fun pruneOldBackups(
        sshConnection: SshConnection,
        backupDir: String,
        prefix: String,
        logCallback: ((String) -> Unit)?
    ) {
        val keep = FileSyncSettings.getInstance().maxBackups
        if (keep <= 0 || prefix.isBlank()) return
        // find 的输出顺序取决于文件系统遍历（inode 顺序），并无任何时间排序保证；
        // 必须在应用层按解析出的时间戳显式倒序后，再决定保留/删除，否则会随机误删最新备份。
        val listResult = sshConnection.executeCommand(
            "find ${shellQuote(backupDir)} -maxdepth 1 -type f -name ${shellQuote("${prefix}_bak_*")} -printf '%T@\\t%p\\n'"
        )
        if (!listResult.success) return
        val stale = selectStaleBackups(listResult.output, keep)
        var pruned = 0
        for (path in stale) {
            if (sshConnection.executeCommand("rm -f ${shellQuote(path)}").success) pruned++
        }
        if (pruned > 0) {
            logCallback?.invoke(DeployXBundle.message("deploy.log.pruneBackups", pruned, keep))
        }
    }

    /**
     * 构建批量存在性探测命令：一次 SSH 往返返回所有存在的相对路径（每行一个）。
     * 空列表返回 null（无需探测）。
     */
    internal fun buildExistenceCheckCommand(remoteBaseDir: String, candidates: List<String>): String? {
        if (candidates.isEmpty()) return null
        // for 循环 + [ -e ] 输出存在的项；候选路径经单引号转义，防注入与空格破坏语法
        val quoted = candidates.joinToString(" ") { shellQuote(it) }
        return "cd ${shellQuote(remoteBaseDir)} 2>/dev/null && for f in $quoted; do [ -e \"\$f\" ] && printf '%s\\n' \"\$f\"; done"
    }

    /**
     * 解析批量探测结果：命令成功时输出即存在的相对路径列表；
     * 命令失败（如 baseDir 不存在）返回空列表。
     */
    internal fun parseExistingPaths(
        checkResult: SshConnection.CommandResult,
        candidates: List<String>
    ): List<String> {
        if (!checkResult.success) return emptyList()
        val candidateSet = candidates.toHashSet()
        return checkResult.output.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() && it in candidateSet }
    }

    /**
     * 从 `find -printf '%T@\t%p\n'` 输出中挑选应删除的旧备份。
     * 按时间戳（纳秒精度浮点）从新到旧排序，保留最新 [keep] 份，返回其余路径。
     * 解析失败（非 GNU find / 输出异常）时返回空列表，宁可不清理也不误删。
     */
    internal fun selectStaleBackups(findOutput: String, keep: Int): List<String> {
        if (keep <= 0) return emptyList()
        data class Entry(val timestamp: Double, val path: String)

        val entries = mutableListOf<Entry>()
        findOutput.lines().map { it.trim() }.filter { it.isNotBlank() }.forEach { line ->
            // 输出行形如 "<时间戳>\t<路径>"；以首个 Tab 分割，路径自身可含空格
            val sep = line.indexOf('\t')
            if (sep <= 0) return@forEach
            val ts = line.substring(0, sep).trim().toDoubleOrNull() ?: return@forEach
            val path = line.substring(sep + 1).trim()
            if (path.isNotBlank()) entries.add(Entry(ts, path))
        }
        // 解析结果为空但输出里有内容：说明格式不符合预期（如 BusyBox find 无 -printf），放弃清理
        val rawLineCount = findOutput.lines().count { it.isNotBlank() }
        if (entries.isEmpty() && rawLineCount > 0) return emptyList()
        return entries.sortedByDescending { it.timestamp }.drop(keep).map { it.path }
    }

    /** 单引号转义，用于拼接 shell 命令参数 */
    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
