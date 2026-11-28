package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.DeployXBundle
import com.alianga.idea.deploy.model.ServerConfig
import com.alianga.idea.deploy.ssh.SshCloudTerminalProcess
import com.alianga.idea.deploy.ssh.SshCloudTerminalRunner
import com.alianga.idea.deploy.ssh.SshConnection
import com.alianga.idea.deploy.ssh.SshTtyConnector
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import org.jetbrains.plugins.terminal.TerminalTabState
import org.jetbrains.plugins.terminal.TerminalToolWindowManager

/**
 * 终端服务 - 通过建立真实的 SSH 连接（协议层认证，免密）打开 IDEA 终端。
 *
 * 流程参考 easy-deploy：用 JSch 建立 SSH 连接并打开 Shell channel，
 * 包装成 CloudTerminalProcess/CloudTerminalRunner 后通过 TerminalView.createNewSession
 * 创建终端会话。认证在 SSH 协议层完成，终端连接建立后即为已登录状态。
 */
class TerminalService : Disposable {

    companion object {
        private val LOG = Logger.getInstance(TerminalService::class.java)

        fun getInstance(): TerminalService =
            com.intellij.openapi.application.ApplicationManager.getApplication()
                .getService(TerminalService::class.java)
    }

    /**
     * 为指定服务器打开 SSH 终端（免密，认证在协议层完成）。
     *
     * 注意：LOCAL 类型服务器不支持 SSH 终端，调用此方法会返回 false。
     * 调用方应在调用前判断 [ServerConfig.isLocal] 并提示用户。
     */
    fun openTerminal(project: Project, serverConfig: ServerConfig): Boolean {
        // LOCAL 服务器不支持 SSH 终端
        if (serverConfig.isLocal) {
            LOG.warn("Local server does not support SSH terminal: ${serverConfig.id}")
            return false
        }
        LOG.info("========================================")
        LOG.info("Opening SSH terminal (password-free) for server: ${serverConfig.name} (${serverConfig.displayAddress})")
        LOG.info("========================================")

        val title = "SSH: ${serverConfig.name} - ${serverConfig.user}@${serverConfig.host}"
        val pipeName = "${serverConfig.host}:${serverConfig.port}"

        // SSH 连接是阻塞操作，放在后台线程执行；createNewSession 必须在 EDT
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, DeployXBundle.message("terminal.opening.title", serverConfig.displayAddress), true) {
            private var opened = false
            private var errorMessage: String? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                indicator.text = DeployXBundle.message("terminal.connecting", serverConfig.displayAddress)

                try {
                    // 1. 建立 SSH 连接（密码/密钥认证在此完成 = 免密基础）
                    val connection = SshConnection(serverConfig)
                    val connectResult = connection.connectWithDetails()
                    if (!connectResult.success) {
                        errorMessage = connectResult.errorMessage ?: "SSH connection failed"
                        LOG.error("❌ SSH connection failed: ${connectResult.errorMessage}")
                        return
                    }
                    indicator.fraction = 0.5

                    // 2. 打开 Shell channel（已启用 PTY）
                    indicator.text = DeployXBundle.message("terminal.openingShell")
                    val channel = connection.openShellChannel()
                    indicator.fraction = 0.8

                    // 3. 构建 TtyConnector + CloudTerminal 适配
                    // 使用工厂方法创建 SshCloudTerminalRunner，确保新旧 IDEA 版本兼容
                    val ttyConnector = SshTtyConnector(serverConfig, channel, title) {
                        connection.disconnect()
                    }
                    val cloudProcess = SshCloudTerminalProcess(ttyConnector)
                    val runner = SshCloudTerminalRunner.create(project, pipeName, cloudProcess, ttyConnector)

                    // 4. 在 EDT 创建终端会话（1.1.3 8.2：UI 创建成功才算成功，失败释放底层连接）
                    val sessionResult = BooleanArray(1)
                    ApplicationManager.getApplication().invokeAndWait {
                        createTerminalSession(project, runner, ttyConnector, title) { ok, err ->
                            sessionResult[0] = ok
                            if (!ok) errorMessage = err
                        }
                    }
                    opened = sessionResult[0]
                    if (opened) indicator.fraction = 1.0
                } catch (e: Exception) {
                    LOG.error("❌ Failed to open SSH terminal", e)
                    errorMessage = e.message ?: "Unknown error"
                }
            }

            override fun onFinished() {
                if (opened) {
                    LOG.info("✅ SSH terminal opened successfully for: ${serverConfig.displayAddress}")
                } else {
                    LOG.warn("❌ SSH terminal opening failed")
                    val msg = errorMessage ?: DeployXBundle.message("notification.sshTerminalConnectFailed", serverConfig.displayAddress)
                    com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(project, msg, DeployXBundle.message("notification.sshTerminalTitle"))
                    }
                }
                LOG.info("========================================")
            }
        })

        return true
    }

    /**
     * 打开 SSH 终端并自动切换到指定目录。
     */
    fun openTerminalInDir(project: Project, serverConfig: ServerConfig, initialDirectory: String): Boolean {
        // LOCAL 服务器不支持 SSH 终端
        if (serverConfig.isLocal) {
            LOG.warn("Local server does not support SSH terminal: ${serverConfig.id}")
            return false
        }
        LOG.info("Opening SSH terminal with cd to: $initialDirectory for ${serverConfig.displayAddress}")
        val title = "SSH: ${serverConfig.name} - ${serverConfig.user}@${serverConfig.host}"
        val pipeName = "${serverConfig.host}:${serverConfig.port}"
        val quotedDir = RemotePathUtils.shellQuote(initialDirectory)

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, DeployXBundle.message("terminal.opening.title", serverConfig.displayAddress), true) {
            private var opened = false
            private var errorMessage: String? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                indicator.text = DeployXBundle.message("terminal.connecting", serverConfig.displayAddress)
                try {
                    val connection = SshConnection(serverConfig)
                    val connectResult = connection.connectWithDetails()
                    if (!connectResult.success) {
                        errorMessage = connectResult.errorMessage ?: "SSH connection failed"
                        return
                    }
                    indicator.fraction = 0.5
                    indicator.text = DeployXBundle.message("terminal.openingShell")
                    val channel = connection.openShellChannel()
                    indicator.fraction = 0.7

                    // 1.1.3 8.2：初始 cd 直接写入 shell channel（shell 按序执行，天然先于任何
                    // 后续输入），删除原先固定 sleep(600) 盲等终端初始化的竞态做法
                    runCatching {
                        channel.outputStream.write("cd -- $quotedDir 2>/dev/null\n".toByteArray(Charsets.UTF_8))
                        channel.outputStream.flush()
                    }.onFailure { LOG.warn("Failed to send initial cd command to shell channel", it) }

                    val ttyConnector = SshTtyConnector(serverConfig, channel, title) {
                        connection.disconnect()
                    }
                    val cloudProcess = SshCloudTerminalProcess(ttyConnector)
                    val runner = SshCloudTerminalRunner.create(project, pipeName, cloudProcess, ttyConnector)

                    // UI 创建成功才算成功，失败释放底层连接
                    val sessionResult = BooleanArray(1)
                    ApplicationManager.getApplication().invokeAndWait {
                        createTerminalSession(project, runner, ttyConnector, title) { ok, err ->
                            sessionResult[0] = ok
                            if (!ok) errorMessage = err
                        }
                    }
                    opened = sessionResult[0]
                    if (opened) indicator.fraction = 1.0
                } catch (e: Exception) {
                    LOG.error("Failed to open SSH terminal", e)
                    errorMessage = e.message ?: "Unknown error"
                }
            }

            override fun onFinished() {
                if (opened) LOG.info("SSH terminal with cd opened: ${serverConfig.displayAddress}")
                else {
                    val msg = errorMessage ?: "Cannot connect to ${serverConfig.displayAddress}"
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(project, msg, DeployXBundle.message("notification.sshTerminalTitle"))
                    }
                }
            }
        })
        return true
    }

    /**
     * 在 IDEA 终端工具窗口中创建新会话。
     *
     * 1.1.3 8.2：通过回调返回真实创建结果——UI 创建失败时关闭底层 SSH 连接，
     * 不再把失败静默吞掉后仍宣称打开成功。
     */
    private fun createTerminalSession(
        project: Project,
        runner: SshCloudTerminalRunner,
        ttyConnector: com.alianga.idea.deploy.ssh.SshTtyConnector,
        title: String,
        onResult: (success: Boolean, error: String?) -> Unit
    ) {
        val ok = try {
            val manager = TerminalToolWindowManager.getInstance(project)
            val tabState = TerminalTabState().apply {
                myTabName = title
            }
            manager.createNewSession(runner, tabState)
            LOG.info("✅ Terminal session created: $title")
            true
        } catch (e: Exception) {
            LOG.error("❌ Failed to create terminal session", e)
            // UI 创建失败：释放底层 channel/session，避免连接泄漏
            runCatching { ttyConnector.close() }.onFailure {
                LOG.warn("Failed to close SSH channel after terminal session creation failure", it)
            }
            false
        }
        onResult(ok, if (ok) null else DeployXBundle.message("notification.sshTerminalConnectFailed", title))
    }

    override fun dispose() {
        LOG.info("TerminalService disposed")
    }
}
