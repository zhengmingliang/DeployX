package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.service.BackupService.SourceCheck
import com.alianga.idea.deploy.ssh.SshConnection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 1.1.3（docs/1.1.3-预计增强.md 2.3）：备份检查 fail-closed。
 *
 * 只有明确的「源不存在」才允许跳过备份（首次部署）；
 * 权限错误、连接中断、超时、shell 错误必须判定为 CHECK_FAILED 并中止部署。
 *
 * @author 郑明亮
 */
class BackupFailClosedTest {

    private fun result(success: Boolean, exitCode: Int, error: String = "", output: String = "", timedOut: Boolean = false) =
        SshConnection.CommandResult(success, output, error, exitCode, timedOut)

    @Test
    fun successMeansExists() {
        assertEquals(SourceCheck.EXISTS, BackupService.classifySourceCheck(result(success = true, exitCode = 0)))
    }

    @Test
    fun exitCodeOneMeansNotFound() {
        // test -e 为假：命令确实执行了，只是路径不存在 —— 唯一允许跳过备份的情况
        assertEquals(SourceCheck.NOT_FOUND, BackupService.classifySourceCheck(result(success = false, exitCode = 1)))
    }

    @Test
    fun infrastructureFailuresAreCheckFailed() {
        // 会话未连接
        assertEquals(SourceCheck.CHECK_FAILED, BackupService.classifySourceCheck(result(false, -1, "SSH session not connected")))
        // 命令超时
        assertEquals(SourceCheck.CHECK_FAILED, BackupService.classifySourceCheck(result(false, -1, "Command timed out after 30s", timedOut = true)))
        // 执行异常（如连接中断）
        assertEquals(SourceCheck.CHECK_FAILED, BackupService.classifySourceCheck(result(false, -1, "Connection reset")))
        // shell 错误（语法错误 / 权限拒绝等退出码 ≥ 2）
        assertEquals(SourceCheck.CHECK_FAILED, BackupService.classifySourceCheck(result(false, 2, "syntax error")))
        assertEquals(SourceCheck.CHECK_FAILED, BackupService.classifySourceCheck(result(false, 126, "Permission denied")))
    }

    @Test
    fun checkFailedErrorCarriesPathAndReason() {
        val msg = BackupService.checkFailedError("/srv/app", result(false, -1, "SSH session not connected"))
        assertTrue(msg.contains("/srv/app"), msg)
        assertTrue(msg.contains("SSH session not connected"), msg)
        val fallback = BackupService.checkFailedError("/srv/app", result(false, 7, ""))
        assertTrue(fallback.contains("7"), fallback)
    }

    @Test
    fun prepareDirErrorCarriesDirAndReason() {
        val msg = BackupService.prepareDirError("/backups", result(false, -1, "disk full"))
        assertTrue(msg.contains("/backups"), msg)
        assertTrue(msg.contains("disk full"), msg)
    }

    @Test
    fun existenceCheckCommandStillParsesExistingPaths() {
        val cmd = BackupService.buildExistenceCheckCommand("/srv", listOf("a", "b"))
        assertTrue(cmd!!.contains("[ -e "))
        val parsed = BackupService.parseExistingPaths(
            SshConnection.CommandResult(true, "a\n", "", 0), listOf("a", "b")
        )
        assertEquals(listOf("a"), parsed)
    }
}
