package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.DeployXBundle
import com.alianga.idea.deploy.config.FileSyncSettings
import com.alianga.idea.deploy.model.ServerConfig
import com.alianga.idea.deploy.model.SyncDirection
import com.alianga.idea.deploy.model.SyncOptions
import com.alianga.idea.deploy.model.SyncResult
import com.alianga.idea.deploy.ssh.RsyncWrapper
import com.alianga.idea.deploy.ssh.SftpTransferClient
import com.alianga.idea.deploy.util.RsyncDownloader
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.SystemInfo

/**
 * 传输服务：根据配置自动选择 rsync 或 SFTP fallback；LOCAL 服务器走本地拷贝。
 *
 * 1.0.6 起：
 * - 新增 [DeployCancelToken] 透传，支持用户终止传输
 * - [ServerConfig.ServerType.LOCAL] 服务器分流到 [LocalTransferService]，不经过 rsync/SFTP
 */
@Service
class TransferService {

    enum class TransferMode { AUTO, RSYNC_ONLY, SFTP_ONLY }

    companion object {
        private val LOG = Logger.getInstance(TransferService::class.java)
        private const val MAX_RETRIES = 3
        private const val RETRY_DELAY_MS = 2000L

        fun getInstance(): TransferService =
            ApplicationManager.getApplication().getService(TransferService::class.java)

        /**
         * 1.1.3 6.5：传输后端决策（纯函数，便于契约测试）。
         * RSYNC_ONLY 严格契约：依赖不满足时返回 null（调用方硬失败并给出修复动作），
         * 绝不静默降级 SFTP；只有 AUTO 才允许降级。
         */
        internal fun decideMethod(mode: TransferMode, rsyncAvailable: Boolean): String? = when (mode) {
            TransferMode.SFTP_ONLY -> "sftp"
            TransferMode.RSYNC_ONLY -> if (rsyncAvailable) "rsync" else null
            TransferMode.AUTO -> if (rsyncAvailable) "rsync" else "sftp"
        }
    }

    private val rsyncWrapper = RsyncWrapper()
    private val sftpClient = SftpTransferClient()

    fun transfer(
        localPath: String,
        remotePath: String,
        serverConfig: ServerConfig,
        options: SyncOptions = SyncOptions(),
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): SyncResult {
        // LOCAL 服务器：直接本地拷贝，不走 SSH/rsync
        if (serverConfig.isLocal) {
            return LocalTransferService.getInstance().copyPath(
                sourcePath = localPath,
                targetDir = remotePath,
                options = options,
                cancelToken = cancelToken,
                logCallback = logCallback,
                progressCallback = progressCallback
            )
        }
        return withRetry(logCallback, cancelToken) {
            when (chooseMethod(serverConfig, logCallback)) {
                "rsync" -> rsyncWrapper.sync(localPath, remotePath, serverConfig, options, logCallback, progressCallback, cancelToken)
                "sftp" -> sftpClient.upload(localPath, remotePath, serverConfig, options, logCallback, progressCallback, cancelToken)
                else -> SyncResult(false, error = DeployXBundle.message("transfer.rsyncOnly.unavailable"))
            }
        }
    }

    fun transferFilesFrom(
        sourceBaseDir: String,
        remoteBaseDir: String,
        relativePaths: List<String>,
        serverConfig: ServerConfig,
        options: SyncOptions = SyncOptions(),
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): SyncResult {
        // LOCAL 服务器：本地拷贝
        if (serverConfig.isLocal) {
            return LocalTransferService.getInstance().copyFilesFrom(
                sourceBaseDir = sourceBaseDir,
                targetBaseDir = remoteBaseDir,
                relativePaths = relativePaths,
                options = options,
                cancelToken = cancelToken,
                logCallback = logCallback,
                progressCallback = progressCallback
            )
        }
        return withRetry(logCallback, cancelToken) {
            when (chooseMethod(serverConfig, logCallback)) {
                "rsync" -> rsyncWrapper.syncFilesFrom(sourceBaseDir, remoteBaseDir, relativePaths, serverConfig, options, logCallback, progressCallback, cancelToken)
                "sftp" -> sftpClient.uploadFilesFrom(sourceBaseDir, remoteBaseDir, relativePaths, serverConfig, options, logCallback, progressCallback, cancelToken)
                else -> SyncResult(false, error = DeployXBundle.message("transfer.rsyncOnly.unavailable"))
            }
        }
    }

    /**
     * 从服务器下载文件到本地（PULL）。
     * rsync 可用时使用 rsync pull，不可用时降级到 SFTP download。
     * LOCAL 服务器：本地拷贝方向对称，直接复用 [LocalTransferService]。
     */
    fun download(
        localPath: String,
        remotePath: String,
        serverConfig: ServerConfig,
        options: SyncOptions = SyncOptions(direction = SyncDirection.PULL),
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): SyncResult {
        // LOCAL 服务器：本地->本地拷贝，方向对称
        if (serverConfig.isLocal) {
            val remoteFile = java.io.File(remotePath)
            val pullContentsOnly = options.contentsOnly ||
                (remoteFile.isDirectory && SingleDeployPaths.syncContents(localPath, true, remotePath))
            return LocalTransferService.getInstance().copyPath(
                sourcePath = remotePath,
                targetDir = localPath,
                options = options.copy(contentsOnly = pullContentsOnly),
                cancelToken = cancelToken,
                logCallback = logCallback,
                progressCallback = progressCallback
            )
        }
        val pullOptions = options.copy(direction = SyncDirection.PULL)
        return withRetry(logCallback, cancelToken) {
            when (chooseMethod(serverConfig, logCallback)) {
                "rsync" -> rsyncWrapper.pull(localPath, remotePath, serverConfig, pullOptions, logCallback, progressCallback, cancelToken)
                "sftp" -> sftpClient.download(localPath, remotePath, serverConfig, pullOptions, logCallback, progressCallback, cancelToken)
                else -> SyncResult(false, error = DeployXBundle.message("transfer.rsyncOnly.unavailable"))
            }
        }
    }

    /**
     * 从服务器批量下载文件（使用相对路径列表）。
     */
    fun downloadFilesFrom(
        localBaseDir: String,
        remoteBaseDir: String,
        relativePaths: List<String>,
        serverConfig: ServerConfig,
        options: SyncOptions = SyncOptions(direction = SyncDirection.PULL),
        logCallback: ((String) -> Unit)? = null,
        progressCallback: ((RsyncWrapper.SyncProgress) -> Unit)? = null,
        cancelToken: DeployCancelToken? = null
    ): SyncResult {
        // LOCAL 服务器：本地拷贝
        if (serverConfig.isLocal) {
            return LocalTransferService.getInstance().copyFilesFrom(
                sourceBaseDir = remoteBaseDir,
                targetBaseDir = localBaseDir,
                relativePaths = relativePaths,
                options = options,
                cancelToken = cancelToken,
                logCallback = logCallback,
                progressCallback = progressCallback
            )
        }
        val pullOptions = options.copy(direction = SyncDirection.PULL)
        return withRetry(logCallback, cancelToken) {
            when (chooseMethod(serverConfig, logCallback)) {
                "rsync" -> rsyncWrapper.pullFilesFrom(localBaseDir, remoteBaseDir, relativePaths, serverConfig, pullOptions, logCallback, progressCallback, cancelToken)
                "sftp" -> sftpClient.downloadFilesFrom(localBaseDir, remoteBaseDir, relativePaths, serverConfig, pullOptions, logCallback, progressCallback, cancelToken)
                else -> SyncResult(false, error = DeployXBundle.message("transfer.rsyncOnly.unavailable"))
            }
        }
    }

    /**
     * 传输重试包装器：对可重试的失败（网络/连接中断）最多重试 [MAX_RETRIES] 次，
     * 间隔 [RETRY_DELAY_MS] 毫秒。认证失败、路径不存在等不可重试的错误直接返回。
     *
     * 用户终止（[DeployCancelledException]）不重试，直接向上抛出。
     */
    private fun withRetry(
        logCallback: ((String) -> Unit)?,
        cancelToken: DeployCancelToken?,
        block: () -> SyncResult
    ): SyncResult {
        var result = block()
        var attempt = 1
        while (!result.success && attempt < MAX_RETRIES && isRetriable(result)) {
            // 重试前检查取消状态
            if (cancelToken?.isCancelled() == true) {
                throw DeployCancelledException()
            }
            attempt++
            logCallback?.invoke(DeployXBundle.message("transfer.retry.attempt", attempt))
            Thread.sleep(RETRY_DELAY_MS)
            result = block()
        }
        return if (result.attempts == 1 && attempt > 1) result.copy(attempts = attempt) else result
    }

    /**
     * 判断失败是否可重试。
     * - rsync exit code 12（连接中断）、255（SSH 错误）可重试
     * - SFTP 连接异常（error 含 "connect" / "session" / "timeout"）可重试
     * - 认证失败（Permission denied）、路径不存在等不可重试
     * - 用户终止不可重试（由 [withRetry] 提前抛出，不会进入此方法）
     */
    private fun isRetriable(result: SyncResult): Boolean {
        val error = result.error ?: return false
        // 认证失败不重试
        if (error.contains("Permission denied", ignoreCase = true) ||
            error.contains("Auth fail", ignoreCase = true)) return false
        // 本地路径不存在不重试
        if (error.contains("not found", ignoreCase = true) ||
            error.contains("不存在", ignoreCase = true)) return false
        // 用户终止不重试
        if (error.contains("cancelled", ignoreCase = true) ||
            error.contains("终止", ignoreCase = true)) return false
        // rsync exit code 12 / 255 可重试
        if (error.contains("code 12") || error.contains("code 255")) return true
        // SFTP 连接/会话/超时异常可重试
        if (error.contains("connect", ignoreCase = true) ||
            error.contains("session", ignoreCase = true) ||
            error.contains("timeout", ignoreCase = true) ||
            error.contains("reset", ignoreCase = true) ||
            error.contains("broken pipe", ignoreCase = true)) return true
        return false
    }

    fun canPreviewWithRsync(): Boolean = RsyncWrapper.isRsyncAvailable()

    private fun chooseMethod(serverConfig: ServerConfig, logCallback: ((String) -> Unit)?): String {
        val settings = FileSyncSettings.getInstance()
        val mode = runCatching { TransferMode.valueOf(settings.transferMode) }.getOrDefault(TransferMode.AUTO)
        var rsyncAvailable = RsyncWrapper.isRsyncAvailable()
        val needsSshpass = serverConfig.authType == ServerConfig.AuthType.PASSWORD && serverConfig.password.isNotBlank()
        val sshpassAvailable = RsyncWrapper.isSshpassAvailable()

        // Windows 下首次检测到 rsync 不可用时，提示用户是否一键安装
        if (!rsyncAvailable && SystemInfo.isWindows && !settings.declinedRsyncAutoInstall) {
            val installed = promptAndInstallRsync(logCallback)
            if (installed) {
                rsyncAvailable = RsyncWrapper.isRsyncAvailable()
            }
        }

        val decided = decideMethod(mode, rsyncAvailable)
        if (decided == null) {
            // 1.1.3 6.5：RSYNC_ONLY 严格契约 —— 依赖不满足时始终失败并给出修复动作，不静默降级
            logCallback?.invoke("[ERROR] ${DeployXBundle.message("transfer.rsyncOnly.unavailable")}")
            return "unavailable"
        }
        return when (mode) {
            TransferMode.SFTP_ONLY -> {
                logCallback?.invoke("[TRANSFER] SFTP_ONLY 模式，使用 SFTP 上传")
                decided
            }
            TransferMode.RSYNC_ONLY -> {
                if (needsSshpass && !sshpassAvailable) {
                    logCallback?.invoke(DeployXBundle.message("ssh.rsync.askpassFallback"))
                } else {
                    logCallback?.invoke("[TRANSFER] RSYNC_ONLY 模式，使用 rsync 上传")
                }
                decided
            }
            TransferMode.AUTO -> {
                if (decided == "sftp") {
                    logCallback?.invoke("[TRANSFER] 未检测到 rsync，AUTO 模式降级为 SFTP 上传")
                } else {
                    if (needsSshpass && !sshpassAvailable) {
                        logCallback?.invoke(DeployXBundle.message("ssh.rsync.askpassFallback"))
                    } else {
                        logCallback?.invoke("[TRANSFER] 使用 rsync 上传")
                    }
                }
                decided
            }
        }
    }

    /**
     * Windows 下首次未检测到 rsync 时，弹窗询问用户是否自动安装。
     *
     * - 用户选"是"：后台下载安装 rsync，成功后更新 rsyncPath 并返回 true
     * - 用户选"否"：标记 declinedRsyncAutoInstall=true，返回 false。
     *   1.1.3 6.5：AUTO 模式自动降级 SFTP；RSYNC_ONLY 模式将硬失败并提示修复动作（不再静默降级）
     *
     * 本方法在后台线程调用，通过 invokeAndWait 弹窗阻塞等待用户选择。
     */
    private fun promptAndInstallRsync(logCallback: ((String) -> Unit)?): Boolean {
        val settings = FileSyncSettings.getInstance()

        // 在 EDT 上弹窗，阻塞等待用户选择
        val userChoice = IntArray(1)
        ApplicationManager.getApplication().invokeAndWait {
            userChoice[0] = Messages.showYesNoDialog(
                DeployXBundle.message("settings.rsync.prompt.message"),
                DeployXBundle.message("settings.rsync.prompt.title"),
                Messages.getQuestionIcon()
            )
        }

        if (userChoice[0] != Messages.YES) {
            // 用户选择"否"，标记不再提示
            settings.declinedRsyncAutoInstall = true
            logCallback?.invoke("[TRANSFER] 用户跳过 rsync 安装，后续将使用 SFTP 上传")
            return false
        }

        // 用户选择"是"，执行下载安装
        logCallback?.invoke(DeployXBundle.message("settings.rsync.download.installing"))
        return try {
            val result = RsyncDownloader.downloadAndInstall()
            result.fold(
                onSuccess = { rsyncExe ->
                    val path = rsyncExe.absolutePath.replace('\\', '/')
                    settings.rsyncPath = path
                    logCallback?.invoke(DeployXBundle.message("settings.rsync.download.success", path))
                    true
                },
                onFailure = { error ->
                    LOG.warn("rsync auto-install failed: ${error.message}")
                    logCallback?.invoke(DeployXBundle.message("settings.rsync.download.failed", error.message ?: ""))
                    // 安装失败也标记为已提示，避免每次传输都弹窗（用户可在设置面板手动重试）
                    settings.declinedRsyncAutoInstall = true
                    false
                }
            )
        } catch (e: Exception) {
            LOG.warn("rsync auto-install exception", e)
            logCallback?.invoke(DeployXBundle.message("settings.rsync.download.failed", e.message ?: ""))
            settings.declinedRsyncAutoInstall = true
            false
        }
    }
}
