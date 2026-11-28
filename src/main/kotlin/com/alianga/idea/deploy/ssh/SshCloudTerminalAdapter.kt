package com.alianga.idea.deploy.ssh

import com.intellij.openapi.project.Project
import com.intellij.remoteServer.agent.util.log.TerminalListener
import org.jetbrains.plugins.terminal.cloud.CloudTerminalProcess
import org.jetbrains.plugins.terminal.cloud.CloudTerminalRunner
import java.awt.Dimension

/**
 * 包装 SshTtyConnector 的 CloudTerminalProcess。
 *
 * 继承 CloudTerminalProcess 以接入 IDEA 终端：
 * - 构造时传入 SSH Shell 的输出流（本地 -> 远程）和输入流（远程 -> 本地）
 * - destroy() 时关闭底层 SSH channel，避免连接泄漏
 */
class SshCloudTerminalProcess(
    private val sshTtyConnector: SshTtyConnector
) : CloudTerminalProcess(sshTtyConnector.getOutputStream(), sshTtyConnector.getInputStream()) {

    override fun destroy() {
        super.destroy()
        sshTtyConnector.close()
    }
}

/**
 * 终端 resize 回调，适配 IDEA 的 TerminalListener.TtyResizeHandler 接口。
 */
private fun interface TtyResizeHandler : TerminalListener.TtyResizeHandler {
    override fun onTtyResizeRequest(width: Int, height: Int)
}

/**
 * 基于 SSH 的 CloudTerminalRunner。
 *
 * 【版本兼容性说明】
 * 使用三参数构造函数，确保在新旧 IDEA 版本都能正常运行：
 * - IDEA 2022.3 (223) - 2024.1 (241): 同时支持三参数和四参数构造函数
 * - IDEA 2024.2 (242)+: 可能移除了四参数构造函数
 *
 * 通过覆盖 createTtyConnector 方法来注入 resize handler 功能，
 * 避免直接依赖可能变化的构造函数签名。
 */
class SshCloudTerminalRunner(
    project: Project,
    pipeName: String,
    process: CloudTerminalProcess,
    private val sshTtyConnector: SshTtyConnector
) : CloudTerminalRunner(project, pipeName, process) {

    // 静态工厂方法，便于未来扩展更多兼容逻辑
    companion object {
        fun create(
            project: Project,
            pipeName: String,
            process: CloudTerminalProcess,
            sshTtyConnector: SshTtyConnector
        ): SshCloudTerminalRunner {
            return SshCloudTerminalRunner(project, pipeName, process, sshTtyConnector)
        }
    }

    /**
     * 创建 TtyConnector。
     *
     * 1.1.3 8.2：移除原先"尝试反射注入 resize handler"的空实现块（该块从未产生任何实际调用）。
     * resize 功能由 [SshTtyConnector.resize] 直接实现（转发 SSH PTY setPtySize），
     * jediterm 终端在窗口尺寸变化时会自动调用 TtyConnector.resize，无需额外接线。
     */
    @Suppress("DEPRECATION")
    override fun createTtyConnector(process: CloudTerminalProcess): com.jediterm.terminal.TtyConnector =
        super.createTtyConnector(process)
}
