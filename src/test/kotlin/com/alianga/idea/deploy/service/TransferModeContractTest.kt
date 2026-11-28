package com.alianga.idea.deploy.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * 1.1.3（docs/1.1.3-预计增强.md 6.5）：RSYNC_ONLY 严格契约。
 *
 * 严格模式下任何环境都不得隐式切换 SFTP；只有 AUTO 才允许降级。
 *
 * @author 郑明亮
 */
class TransferModeContractTest {

    @Test
    fun rsyncOnlyNeverDegradesWhenUnavailable() {
        // 用户拒绝安装 rsync 后曾静默降级 SFTP，现在必须硬失败（null → 调用方失败）
        assertNull(TransferService.decideMethod(TransferService.TransferMode.RSYNC_ONLY, rsyncAvailable = false))
        // 可用时正常使用 rsync
        assertEquals("rsync", TransferService.decideMethod(TransferService.TransferMode.RSYNC_ONLY, rsyncAvailable = true))
    }

    @Test
    fun autoModeIsTheOnlyDegradingMode() {
        assertEquals("sftp", TransferService.decideMethod(TransferService.TransferMode.AUTO, rsyncAvailable = false))
        assertEquals("rsync", TransferService.decideMethod(TransferService.TransferMode.AUTO, rsyncAvailable = true))
    }

    @Test
    fun sftpOnlyAlwaysUsesSftp() {
        assertEquals("sftp", TransferService.decideMethod(TransferService.TransferMode.SFTP_ONLY, rsyncAvailable = false))
        assertEquals("sftp", TransferService.decideMethod(TransferService.TransferMode.SFTP_ONLY, rsyncAvailable = true))
    }
}
