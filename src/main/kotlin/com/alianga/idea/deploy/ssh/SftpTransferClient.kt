package com.alianga.idea.deploy.ssh

import com.alianga.idea.deploy.DeployXBundle
import com.alianga.idea.deploy.model.ServerConfig
import com.alianga.idea.deploy.model.SyncOptions
import com.alianga.idea.deploy.model.SyncResult
import com.alianga.idea.deploy.service.DeployCancelToken
import com.alianga.idea.deploy.service.DeployCancelledException
import com.jcraft.jsch.ChannelSftp
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.Paths
import java.util.*

/**
 * SFTP fallback 上传客户端。
 */
class SftpTransferClient {

    companion object {
        /**
         * 1.1.3 6.4：部分失败的聚合策略 —— 任一文件失败都不得整体成功；
         * 错误信息只展示前 N 条，避免连接中断时刷屏。
         */
        internal const val FAILURE_DISPLAY_LIMIT = 5

        /** 1.1.3 5.4：SFTP 分块传输块大小（64KB）——逐块检查取消并上报进度 */
        internal const val CHUNK_SIZE = 64 * 1024

        internal fun formatFailure(path: String, error: String?): String =
            path + (error?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "")

        internal fun summarizeFailures(failedPaths: List<String>): String =
            failedPaths.take(FAILURE_DISPLAY_LIMIT).joinToString("; ") +
                if (failedPaths.size > FAILURE_DISPLAY_LIMIT) " ...(+${failedPaths.size - FAILURE_DISPLAY_LIMIT})" else ""

        internal fun partialFailureMessage(failedCount: Int, summary: String, download: Boolean): String =
            DeployXBundle.message(
                if (download) "ssh.sftp.downloadPartialFailed" else "ssh.sftp.uploadPartialFailed",
                failedCount, summary
            )
    }

    fun upload(
        localPath: String,
        remotePath: String,
        serverConfig: ServerConfig,
        options: SyncOptions = SyncOptions(),
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): SyncResult {
        val localFile = File(localPath)
        if (!localFile.exists()) return SyncResult(false, error = DeployXBundle.message("ssh.sftp.localPathNotFound", localPath))
        val remoteBase = remotePath.trimEnd('/')
        // 1.1.1：contentsOnly 时只上传目录内容（与 rsync 源加结尾斜杠一致）
        if (options.contentsOnly && localFile.isDirectory) {
            val children = localFile.list()?.sorted().orEmpty()
            return uploadFilesFrom(localFile.path, remoteBase, children, serverConfig, options, logCallback, progressCallback, cancelToken)
        }
        val relative = localFile.name + if (localFile.isDirectory) "/" else ""
        return uploadFilesFrom(localFile.parent ?: ".", remoteBase, listOf(relative), serverConfig, options, logCallback, progressCallback, cancelToken)
    }

    fun uploadFilesFrom(
        sourceBaseDir: String,
        remoteBaseDir: String,
        relativePaths: List<String>,
        serverConfig: ServerConfig,
        options: SyncOptions = SyncOptions(),
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): SyncResult {
        val startTime = System.currentTimeMillis()

        // dry-run 模式：遍历本地文件列表，收集待上传文件，不实际传输
        if (options.dryRun) {
            return dryRunFilesFrom(sourceBaseDir, remoteBaseDir, relativePaths, options, logCallback, startTime, cancelToken)
        }

        val connection = SshConnection(serverConfig)
        return try {
            logCallback?.invoke(DeployXBundle.message("ssh.sftp.usingFallback"))
            if (!connection.connect()) {
                return SyncResult(false, error = DeployXBundle.message("ssh.sftp.connectFailed", serverConfig.displayAddress))
            }
            val channel = connection.openSftpChannel()
            try {
                val sourceBase = Paths.get(sourceBaseDir)
                val remoteBase = remoteBaseDir.trimEnd('/')
                val matchers = createMatchers(options.excludePatterns)
                var count = 0
                var totalSize = 0L
                val transferredFiles = mutableListOf<String>()
                // 1.1.3 6.4：聚合每个文件的失败（路径 + 原因），任一失败都不允许整体成功
                val failedPaths = mutableListOf<String>()
                // 本次上传会话内已确认存在的远程目录缓存（跨 relativePaths 共享）
                val knownDirs = mutableSetOf<String>()

                relativePaths.forEach { rawRelative ->
                    cancelToken?.throwIfCancelled()
                    val relative = rawRelative.trim('/').replace("\\", "/")
                    if (relative.isBlank()) return@forEach
                    val source = sourceBase.resolve(relative).normalize()
                    if (!Files.exists(source)) {
                        logCallback?.invoke(DeployXBundle.message("ssh.sftp.skipLocalNotFound", source))
                        failedPaths.add(formatFailure(source.toString(), "local file not found"))
                        return@forEach
                    }
                    val uploaded = uploadPath(channel, sourceBase, source, remoteBase, matchers, logCallback, progressCallback, transferredFiles, failedPaths, cancelToken, knownDirs)
                    count += uploaded.first
                    totalSize += uploaded.second
                }

                return if (failedPaths.isEmpty()) {
                    SyncResult(
                        success = true,
                        transferredFiles = count,
                        transferredFileList = transferredFiles,
                        totalSize = totalSize,
                        duration = System.currentTimeMillis() - startTime,
                        output = "SFTP uploaded $count file(s)"
                    )
                } else {
                    // 1.1.3 6.4：部分文件失败 → 整体失败并携带失败清单（已上传的文件数如实展示）
                    SyncResult(
                        success = false,
                        transferredFiles = count,
                        transferredFileList = transferredFiles,
                        totalSize = totalSize,
                        duration = System.currentTimeMillis() - startTime,
                        error = partialFailureMessage(failedPaths.size, summarizeFailures(failedPaths), download = false),
                        output = "SFTP uploaded $count file(s), ${failedPaths.size} failed"
                    )
                }
            } finally {
                channel.disconnect()
            }
        } catch (e: DeployCancelledException) {
            logCallback?.invoke(DeployXBundle.message("toolwindow.log.aborted"))
            SyncResult(false, duration = System.currentTimeMillis() - startTime, error = DeployXBundle.message("transfer.cancelled"))
        } catch (e: Exception) {
            SyncResult(false, duration = System.currentTimeMillis() - startTime, error = DeployXBundle.message("ssh.sftp.uploadFailed", e.message ?: ""))
        } finally {
            connection.disconnect()
        }
    }

    /**
     * dry-run 模式：遍历本地文件，收集待上传的文件列表和总大小，不实际传输。
     * 不需要 SSH 连接，仅扫描本地文件系统。
     */
    private fun dryRunFilesFrom(
        sourceBaseDir: String,
        remoteBaseDir: String,
        relativePaths: List<String>,
        options: SyncOptions,
        logCallback: ((String) -> Unit)?,
        startTime: Long,
        cancelToken: DeployCancelToken? = null
    ): SyncResult {
        val sourceBase = Paths.get(sourceBaseDir)
        val remoteBase = remoteBaseDir.trimEnd('/')
        val matchers = createMatchers(options.excludePatterns)
        val transferredFiles = mutableListOf<String>()
        var totalSize = 0L

        logCallback?.invoke(DeployXBundle.message("ssh.sftp.dryRunPreview"))

        try {
            relativePaths.forEach { rawRelative ->
                cancelToken?.throwIfCancelled()
                val relative = rawRelative.trim('/').replace("\\", "/")
                if (relative.isBlank()) return@forEach
                val source = sourceBase.resolve(relative).normalize()
                if (!Files.exists(source)) {
                    logCallback?.invoke(DeployXBundle.message("ssh.sftp.skipLocalNotFound", source))
                    return@forEach
                }
                collectFiles(sourceBase, source, remoteBase, matchers, logCallback, transferredFiles, cancelToken) { size ->
                    totalSize += size
                }
            }
        } catch (e: DeployCancelledException) {
            return SyncResult(false, duration = System.currentTimeMillis() - startTime, error = DeployXBundle.message("transfer.cancelled"))
        }

        return SyncResult(
            success = true,
            transferredFiles = transferredFiles.size,
            transferredFileList = transferredFiles,
            totalSize = totalSize,
            duration = System.currentTimeMillis() - startTime,
            output = "SFTP dry-run: ${transferredFiles.size} file(s) would be uploaded"
        )
    }

    /**
     * 递归收集待上传的文件（dry-run 用），不实际传输。
     */
    private fun collectFiles(
        sourceBase: Path,
        source: Path,
        remoteBase: String,
        matchers: List<PathMatcher>,
        logCallback: ((String) -> Unit)?,
        transferredFiles: MutableList<String>,
        cancelToken: DeployCancelToken? = null,
        onSize: (Long) -> Unit
    ) {
        if (Files.isDirectory(source)) {
            Files.walk(source).use { stream ->
                stream.filter { !Files.isDirectory(it) }.forEach { path ->
                    cancelToken?.throwIfCancelled()
                    val rel = sourceBase.relativize(path).toString().replace(File.separatorChar, '/')
                    if (rel.isBlank() || isExcluded(rel, matchers)) return@forEach
                    val remotePath = joinRemotePath(remoteBase, rel)
                    logCallback?.invoke("[DRY-RUN] $path -> $remotePath")
                    transferredFiles.add(rel)
                    onSize(Files.size(path))
                }
            }
        } else {
            val rel = sourceBase.relativize(source).toString().replace(File.separatorChar, '/')
            if (!isExcluded(rel, matchers)) {
                val remotePath = joinRemotePath(remoteBase, rel)
                logCallback?.invoke("[DRY-RUN] $source -> $remotePath")
                transferredFiles.add(rel)
                onSize(Files.size(source))
            }
        }
    }

    private fun uploadPath(
        channel: ChannelSftp,
        sourceBase: Path,
        source: Path,
        remoteBase: String,
        matchers: List<PathMatcher>,
        logCallback: ((String) -> Unit)?,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)?,
        transferredFiles: MutableList<String> = mutableListOf(),
        failedPaths: MutableList<String> = mutableListOf(),
        cancelToken: DeployCancelToken? = null,
        knownDirs: MutableSet<String> = mutableSetOf()
    ): Pair<Int, Long> {
        var count = 0
        var totalSize = 0L
        if (Files.isDirectory(source)) {
            Files.walk(source).use { stream ->
                stream.forEach { path ->
                    cancelToken?.throwIfCancelled()
                    val rel = sourceBase.relativize(path).toString().replace(File.separatorChar, '/')
                    if (rel.isBlank() || isExcluded(rel, matchers)) return@forEach
                    val remotePath = joinRemotePath(remoteBase, rel)
                    if (Files.isDirectory(path)) {
                        try {
                            ensureRemoteDir(channel, remotePath, knownDirs)
                        } catch (e: DeployCancelledException) {
                            throw e
                        } catch (e: Exception) {
                            // 1.1.3 6.4：目录创建失败也聚合上报，不再让整棵树静默丢失
                            logCallback?.invoke("[WARN] Cannot create remote dir: $remotePath, error: ${e.message}")
                            failedPaths.add(formatFailure(remotePath, e.message))
                        }
                    } else {
                        try {
                            ensureRemoteDir(channel, remotePath.substringBeforeLast('/', remoteBase), knownDirs)
                            logCallback?.invoke("[SFTP] $path -> $remotePath")
                            putWithProgress(channel, path, remotePath, rel, progressCallback, cancelToken)
                            count++
                            totalSize += Files.size(path)
                            transferredFiles.add(rel)
                            progressCallback?.invoke(RsyncWrapper.SyncProgress(currentFile = rel, transferredBytes = Files.size(path), percentage = 100))
                        } catch (e: DeployCancelledException) {
                            throw e
                        } catch (e: Exception) {
                            // 1.1.3 6.4：单文件上传失败聚合上报，继续处理其余文件
                            logCallback?.invoke("[WARN] Cannot upload file: $remotePath, error: ${e.message}")
                            failedPaths.add(formatFailure(remotePath, e.message))
                        }
                    }
                }
            }
        } else {
            val rel = sourceBase.relativize(source).toString().replace(File.separatorChar, '/')
            if (!isExcluded(rel, matchers)) {
                val remotePath = joinRemotePath(remoteBase, rel)
                try {
                    ensureRemoteDir(channel, remotePath.substringBeforeLast('/', remoteBase), knownDirs)
                    logCallback?.invoke("[SFTP] $source -> $remotePath")
                    putWithProgress(channel, source, remotePath, rel, progressCallback, cancelToken)
                    count++
                    totalSize += Files.size(source)
                    transferredFiles.add(rel)
                    progressCallback?.invoke(RsyncWrapper.SyncProgress(currentFile = rel, transferredBytes = Files.size(source), percentage = 100))
                } catch (e: DeployCancelledException) {
                    throw e
                } catch (e: Exception) {
                    logCallback?.invoke("[WARN] Cannot upload file: $remotePath, error: ${e.message}")
                    failedPaths.add(formatFailure(remotePath, e.message))
                }
            }
        }
        return count to totalSize
    }

    /**
     * 确保远程目录存在。
     *
     * [knownDirs] 为本次传输会话内已确认存在的目录缓存：已确认的整条路径直接跳过逐级 cd 探测，
     * 避免对同一目录树下的每个文件重复发起 O(depth) 次 SFTP 协议往返。
     * 缓存生命周期与单次上传任务一致（调用方每次上传新建一个 Set），不存在跨任务过期问题。
     */
    private fun ensureRemoteDir(channel: ChannelSftp, remoteDir: String, knownDirs: MutableSet<String> = mutableSetOf()) {
        val normalized = remoteDir.replace("\\", "/").trimEnd('/')
        if (normalized.isBlank() || normalized == "/") return
        // 整条路径已在本次会话中确认过（或刚创建），无需再逐级探测
        if (normalized in knownDirs) return
        var current = if (normalized.startsWith('/')) "/" else ""
        normalized.trim('/').split('/').filter { it.isNotBlank() }.forEach { part ->
            current = if (current == "/" || current.isBlank()) "$current$part" else "$current/$part"
            if (current in knownDirs) return@forEach
            try {
                channel.cd(current)
            } catch (_: Exception) {
                channel.mkdir(current)
            }
            knownDirs.add(current)
        }
    }

    /**
     * 1.1.3 5.4：分块上传 —— 逐块检查取消令牌并上报真实字节进度。
     * 此前 channel.put(path, remotePath) 单文件期间无法更新进度、无法响应取消。
     */
    private fun putWithProgress(
        channel: ChannelSftp,
        localPath: Path,
        remotePath: String,
        currentFile: String,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)?,
        cancelToken: DeployCancelToken?
    ) {
        val totalSize = Files.size(localPath)
        val out = channel.put(remotePath, ChannelSftp.OVERWRITE)
        try {
            Files.newInputStream(localPath).use { src ->
                val buf = ByteArray(CHUNK_SIZE)
                var written = 0L
                while (true) {
                    cancelToken?.throwIfCancelled()
                    val n = src.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    written += n
                    progressCallback?.invoke(
                        RsyncWrapper.SyncProgress(
                            currentFile = currentFile,
                            transferredBytes = written,
                            percentage = if (totalSize > 0) ((written * 100) / totalSize).toInt().coerceIn(0, 100) else 0
                        )
                    )
                }
                out.flush()
            }
        } catch (e: Throwable) {
            runCatching { out.close() }
            throw e
        }
        out.close()
    }

    /**
     * 1.1.3 5.4：分块下载 —— 逐块检查取消令牌并上报真实字节进度。
     * 此前 channel.get(remotePath, local) 单文件期间无法更新进度、无法响应取消。
     */
    private fun getWithProgress(
        channel: ChannelSftp,
        remotePath: String,
        localPath: Path,
        totalSize: Long,
        currentFile: String,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)?,
        cancelToken: DeployCancelToken?
    ) {
        val input = channel.get(remotePath)
        val out = Files.newOutputStream(
            localPath,
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
            java.nio.file.StandardOpenOption.WRITE
        )
        try {
            val buf = ByteArray(CHUNK_SIZE)
            var read = 0L
            while (true) {
                cancelToken?.throwIfCancelled()
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                read += n
                progressCallback?.invoke(
                    RsyncWrapper.SyncProgress(
                        currentFile = currentFile,
                        transferredBytes = read,
                        percentage = if (totalSize > 0) ((read * 100) / totalSize).toInt().coerceIn(0, 100) else 0
                    )
                )
            }
            out.flush()
        } catch (e: Throwable) {
            runCatching { out.close() }
            throw e
        }
        out.close()
        input.close()
    }

    private fun joinRemotePath(base: String, relative: String): String {
        val normalizedBase = base.trimEnd('/')
        val normalizedRelative = relative.trim('/')
        return if (normalizedRelative.isBlank()) normalizedBase else "$normalizedBase/$normalizedRelative"
    }

    private fun createMatchers(patterns: List<String>): List<PathMatcher> {
        return patterns.filter { it.isNotBlank() }.mapNotNull { pattern ->
            runCatching { FileSystems.getDefault().getPathMatcher("glob:$pattern") }.getOrNull()
        }
    }

    private fun isExcluded(relativePath: String, matchers: List<PathMatcher>): Boolean {
        if (matchers.isEmpty()) return false
        val path = Paths.get(relativePath)
        return matchers.any { matcher -> matcher.matches(path) || matcher.matches(path.fileName) }
    }

    /**
     * 从服务器下载文件到本地（PULL）
     */
    fun download(
        localPath: String,
        remotePath: String,
        serverConfig: ServerConfig,
        options: SyncOptions = SyncOptions(),
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): SyncResult {
        val localFile = File(localPath)
        // 确保本地父目录存在
        localFile.parentFile?.mkdirs()
        val relative = localFile.name
        return downloadFilesFrom(localFile.parent ?: ".", remotePath, listOf(relative), serverConfig, options, logCallback, progressCallback, cancelToken)
    }

    /**
     * 从服务器批量下载文件到本地（使用相对路径列表）
     */
    fun downloadFilesFrom(
        localBaseDir: String,
        remoteBaseDir: String,
        relativePaths: List<String>,
        serverConfig: ServerConfig,
        options: SyncOptions = SyncOptions(),
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): SyncResult {
        val startTime = System.currentTimeMillis()

        // dry-run 模式：遍历远程文件列表，收集待下载文件，不实际传输
        if (options.dryRun) {
            return dryRunDownloadFilesFrom(localBaseDir, remoteBaseDir, relativePaths, serverConfig, options, logCallback, startTime, cancelToken)
        }

        val connection = SshConnection(serverConfig)
        return try {
            logCallback?.invoke(DeployXBundle.message("ssh.sftp.downloadUsingFallback"))
            if (!connection.connect()) {
                return SyncResult(false, error = DeployXBundle.message("ssh.sftp.connectFailed", serverConfig.displayAddress))
            }
            val channel = connection.openSftpChannel()
            try {
                val localBase = Paths.get(localBaseDir)
                val remoteBase = remoteBaseDir.trimEnd('/')
                val matchers = createMatchers(options.excludePatterns)
                var count = 0
                var totalSize = 0L
                val transferredFiles = mutableListOf<String>()
                // 1.1.3 6.4：聚合每个文件的失败（路径 + 原因），任一失败都不允许整体成功
                val failedPaths = mutableListOf<String>()

                relativePaths.forEach { rawRelative ->
                    cancelToken?.throwIfCancelled()
                    val relative = rawRelative.trim('/').replace("\\", "/")
                    // 空相对路径表示“整目录拉取”：downloadPath 会递归下载 remoteBase 下的全部内容
                    val downloaded = downloadPath(channel, localBase, remoteBase, relative, matchers, logCallback, progressCallback, transferredFiles, failedPaths, cancelToken)
                    count += downloaded.first
                    totalSize += downloaded.second
                }

                return if (failedPaths.isEmpty()) {
                    SyncResult(
                        success = true,
                        transferredFiles = count,
                        transferredFileList = transferredFiles,
                        totalSize = totalSize,
                        duration = System.currentTimeMillis() - startTime,
                        output = "SFTP downloaded $count file(s)"
                    )
                } else {
                    SyncResult(
                        success = false,
                        transferredFiles = count,
                        transferredFileList = transferredFiles,
                        totalSize = totalSize,
                        duration = System.currentTimeMillis() - startTime,
                        error = partialFailureMessage(failedPaths.size, summarizeFailures(failedPaths), download = true),
                        output = "SFTP downloaded $count file(s), ${failedPaths.size} failed"
                    )
                }
            } finally {
                channel.disconnect()
            }
        } catch (e: DeployCancelledException) {
            logCallback?.invoke(DeployXBundle.message("toolwindow.log.aborted"))
            SyncResult(false, duration = System.currentTimeMillis() - startTime, error = DeployXBundle.message("transfer.cancelled"))
        } catch (e: Exception) {
            SyncResult(false, duration = System.currentTimeMillis() - startTime, error = DeployXBundle.message("ssh.sftp.downloadFailed", e.message ?: ""))
        } finally {
            connection.disconnect()
        }
    }

    /**
     * dry-run 模式：遍历远程文件，收集待下载的文件列表和总大小，不实际传输。
     */
    private fun dryRunDownloadFilesFrom(
        localBaseDir: String,
        remoteBaseDir: String,
        relativePaths: List<String>,
        serverConfig: ServerConfig,
        options: SyncOptions,
        logCallback: ((String) -> Unit)?,
        startTime: Long,
        cancelToken: DeployCancelToken? = null
    ): SyncResult {
        val localBase = Paths.get(localBaseDir)
        val remoteBase = remoteBaseDir.trimEnd('/')
        val matchers = createMatchers(options.excludePatterns)
        val transferredFiles = mutableListOf<String>()
        // 1.1.3 6.4：预览阶段同样聚合不可访问路径，不静默跳过
        val failedPaths = mutableListOf<String>()
        var totalSize = 0L

        logCallback?.invoke(DeployXBundle.message("ssh.sftp.dryRunPreview"))

        val connection = SshConnection(serverConfig)
        return try {
            if (!connection.connect()) {
                return SyncResult(false, error = DeployXBundle.message("ssh.sftp.connectFailed", serverConfig.displayAddress))
            }
            val channel = connection.openSftpChannel()
            try {
                relativePaths.forEach { rawRelative ->
                    cancelToken?.throwIfCancelled()
                    val relative = rawRelative.trim('/').replace("\\", "/")
                    // 空相对路径表示“整目录拉取”：collectRemoteFiles 会递归收集 remoteBase 下的全部文件
                    val remotePath = joinRemotePath(remoteBase, relative)
                    collectRemoteFiles(channel, localBase, remoteBase, relative, remotePath, matchers, logCallback, transferredFiles, failedPaths, cancelToken) { size ->
                        totalSize += size
                    }
                }

                return if (failedPaths.isEmpty()) {
                    SyncResult(
                        success = true,
                        transferredFiles = transferredFiles.size,
                        transferredFileList = transferredFiles,
                        totalSize = totalSize,
                        duration = System.currentTimeMillis() - startTime,
                        output = "SFTP dry-run: ${transferredFiles.size} file(s) would be downloaded"
                    )
                } else {
                    // 1.1.3 6.4：预览阶段也要如实报告不可访问的路径，不得静默成功
                    SyncResult(
                        success = false,
                        transferredFiles = transferredFiles.size,
                        transferredFileList = transferredFiles,
                        totalSize = totalSize,
                        duration = System.currentTimeMillis() - startTime,
                        error = partialFailureMessage(failedPaths.size, summarizeFailures(failedPaths), download = true),
                        output = "SFTP dry-run: ${transferredFiles.size} file(s) would be downloaded, ${failedPaths.size} path(s) inaccessible"
                    )
                }
            } finally {
                channel.disconnect()
            }
        } catch (e: DeployCancelledException) {
            logCallback?.invoke(DeployXBundle.message("toolwindow.log.aborted"))
            SyncResult(false, duration = System.currentTimeMillis() - startTime, error = DeployXBundle.message("transfer.cancelled"))
        } catch (e: Exception) {
            SyncResult(false, duration = System.currentTimeMillis() - startTime, error = DeployXBundle.message("ssh.sftp.downloadFailed", e.message ?: ""))
        } finally {
            connection.disconnect()
        }
    }

    /**
     * 递归收集待下载的远程文件（dry-run 用），不实际传输。
     * 1.1.3 6.4：无法访问的路径聚合到 [failedPaths]，预览结果不得静默成功。
     */
    private fun collectRemoteFiles(
        channel: ChannelSftp,
        localBase: Path,
        remoteBase: String,
        relative: String,
        remotePath: String,
        matchers: List<PathMatcher>,
        logCallback: ((String) -> Unit)?,
        transferredFiles: MutableList<String>,
        failedPaths: MutableList<String>,
        cancelToken: DeployCancelToken? = null,
        onSize: (Long) -> Unit
    ) {
        try {
            val attrs = channel.stat(remotePath)
            if (attrs.isDir) {
                // 目录：递归遍历
                @Suppress("UNCHECKED_CAST")
                val entries = channel.ls(remotePath) as Vector<ChannelSftp.LsEntry>
                entries.forEach { entry ->
                    cancelToken?.throwIfCancelled()
                    val name = entry.filename
                    if (name != "." && name != "..") {
                        val subRelative = if (relative.isBlank()) name else "$relative/$name"
                        val subRemotePath = joinRemotePath(remoteBase, subRelative)
                        collectRemoteFiles(channel, localBase, remoteBase, subRelative, subRemotePath, matchers, logCallback, transferredFiles, failedPaths, cancelToken, onSize)
                    }
                }
            } else {
                // 文件
                if (!isExcluded(relative, matchers)) {
                    val localPath = localBase.resolve(relative)
                    logCallback?.invoke("[DRY-RUN] $remotePath -> $localPath")
                    transferredFiles.add(relative)
                    onSize(attrs.size)
                }
            }
        } catch (e: DeployCancelledException) {
            throw e
        } catch (e: Exception) {
            logCallback?.invoke("[WARN] Cannot stat remote path, skipped: $remotePath")
            failedPaths.add(formatFailure(remotePath, e.message))
        }
    }

    /**
     * 下载单个路径（文件或目录）。
     * 1.1.3 6.4：单文件失败不再仅 WARN 后整体成功 —— 聚合到 [failedPaths]，由调用方返回失败结果。
     * @return (下载文件数量, 总大小)
     */
    private fun downloadPath(
        channel: ChannelSftp,
        localBase: Path,
        remoteBase: String,
        relative: String,
        matchers: List<PathMatcher>,
        logCallback: ((String) -> Unit)?,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)?,
        transferredFiles: MutableList<String> = mutableListOf(),
        failedPaths: MutableList<String> = mutableListOf(),
        cancelToken: DeployCancelToken? = null
    ): Pair<Int, Long> {
        var count = 0
        var totalSize = 0L
        val remotePath = joinRemotePath(remoteBase, relative)

        try {
            val attrs = channel.stat(remotePath)
            if (attrs.isDir) {
                // 目录：递归下载
                @Suppress("UNCHECKED_CAST")
                val entries = channel.ls(remotePath) as Vector<ChannelSftp.LsEntry>
                entries.forEach { entry ->
                    cancelToken?.throwIfCancelled()
                    val name = entry.filename
                    if (name != "." && name != "..") {
                        val subRelative = if (relative.isBlank()) name else "$relative/$name"
                        val downloaded = downloadPath(channel, localBase, remoteBase, subRelative, matchers, logCallback, progressCallback, transferredFiles, failedPaths, cancelToken)
                        count += downloaded.first
                        totalSize += downloaded.second
                    }
                }
            } else {
                // 文件
                if (!isExcluded(relative, matchers)) {
                    val localPath = localBase.resolve(relative)
                    // 确保本地目录存在
                    Files.createDirectories(localPath.parent)
                    logCallback?.invoke("[SFTP] $remotePath -> $localPath")
                    // 1.1.3 5.4：分块下载，逐块检查取消并上报字节进度
                    getWithProgress(channel, remotePath, localPath, attrs.size, relative, progressCallback, cancelToken)
                    count++
                    totalSize += attrs.size
                    transferredFiles.add(relative)
                    progressCallback?.invoke(RsyncWrapper.SyncProgress(currentFile = relative, transferredBytes = attrs.size, percentage = 100))
                }
            }
        } catch (e: DeployCancelledException) {
            throw e
        } catch (e: Exception) {
            logCallback?.invoke("[WARN] Cannot download path: $remotePath, error: ${e.message}")
            failedPaths.add(formatFailure(remotePath, e.message))
        }

        return count to totalSize
    }
}
