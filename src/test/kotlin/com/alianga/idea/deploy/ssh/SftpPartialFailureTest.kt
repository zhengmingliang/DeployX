package com.alianga.idea.deploy.ssh

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 1.1.3（docs/1.1.3-预计增强.md 6.4）：SFTP 单文件失败聚合 —— 任一失败不得整体成功。
 *
 * 验证聚合策略：失败清单格式、展示截断（防连接中断刷屏）、错误文案按方向区分。
 *
 * @author 郑明亮
 */
class SftpPartialFailureTest {

    @Test
    fun failureFormatIncludesPathAndReason() {
        assertEquals("/srv/app/a.jar (Permission denied)", SftpTransferClient.formatFailure("/srv/app/a.jar", "Permission denied"))
        assertEquals("/srv/app/a.jar", SftpTransferClient.formatFailure("/srv/app/a.jar", null))
        assertEquals("/srv/app/a.jar", SftpTransferClient.formatFailure("/srv/app/a.jar", ""))
    }

    @Test
    fun summarizeTruncatesBeyondDisplayLimit() {
        val failures = (1..8).map { "/f/$it.txt (err)" }
        val summary = SftpTransferClient.summarizeFailures(failures)
        assertTrue(summary.contains("/f/1.txt"))
        assertTrue(summary.contains("/f/5.txt"))
        assertFalse(summary.contains("/f/6.txt (err)"))
        assertTrue(summary.contains("(+3)"), "超出展示上限的条数要提示: $summary")

        val short = SftpTransferClient.summarizeFailures(listOf("/a (x)"))
        assertTrue(short.startsWith("/a (x)"))
        assertFalse(short.contains("(+"))
    }

    @Test
    fun messageTextDistinguishesUploadAndDownload() {
        // 不依赖测试运行环境的 locale：只断言方向不同文案不同，且包含数量与失败摘要
        val up = SftpTransferClient.partialFailureMessage(2, "/a; /b", download = false)
        val down = SftpTransferClient.partialFailureMessage(2, "/a; /b", download = true)
        org.junit.jupiter.api.Assertions.assertNotEquals(up, down)
        assertTrue(up.contains("2"))
        assertTrue(up.contains("/a; /b"))
        assertTrue(down.contains("2"))
        assertTrue(down.contains("/a; /b"))
    }
}
