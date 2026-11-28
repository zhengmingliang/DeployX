package com.alianga.idea.deploy.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.concurrent.thread

/**
 * 1.1.3（docs/1.1.3-预计增强.md 6.3）：错误码与幂等重试。
 *
 * 验收：重试决策不依赖 UI 语言（中英文等价）；只有网络类错误可重试；
 * 非幂等/认证/权限/不存在/取消不被自动重放。
 *
 * @author 郑明亮
 */
class TransferErrorKindTest {

    @Test
    fun structuredExitCodesClassifiedFirst() {
        assertEquals(TransferErrorKind.NETWORK, TransferErrorKind.classify(exitCode = 12))
        assertEquals(TransferErrorKind.NETWORK, TransferErrorKind.classify(exitCode = 255))
        assertEquals(TransferErrorKind.NETWORK, TransferErrorKind.classify(exitCode = 23))
        assertEquals(TransferErrorKind.DISK_FULL, TransferErrorKind.classify(exitCode = 11))
        assertEquals(TransferErrorKind.NOT_FOUND, TransferErrorKind.classify(exitCode = 3))
        assertEquals(TransferErrorKind.UNKNOWN, TransferErrorKind.classify(exitCode = 2))
        // 退出码优先于文本（即使文本像超时也不覆盖结构化信号）
        assertEquals(TransferErrorKind.NETWORK, TransferErrorKind.classify(exitCode = 12, errorText = "timeout"))
    }

    @Test
    fun languageIndependentClassification() {
        // 英文
        assertEquals(TransferErrorKind.AUTH, TransferErrorKind.classify(errorText = "Auth fail [ssh://host]"))
        assertEquals(TransferErrorKind.CANCELLED, TransferErrorKind.classify(errorText = "Transfer cancelled"))
        assertEquals(TransferErrorKind.NOT_FOUND, TransferErrorKind.classify(errorText = "No such file or directory"))
        assertEquals(TransferErrorKind.DISK_FULL, TransferErrorKind.classify(errorText = "No space left on device"))
        assertEquals(TransferErrorKind.TIMEOUT, TransferErrorKind.classify(errorText = "Read timed out"))
        assertEquals(TransferErrorKind.NETWORK, TransferErrorKind.classify(errorText = "Connection reset"))
        // 中文（同一语义，同分类）
        assertEquals(TransferErrorKind.CANCELLED, TransferErrorKind.classify(errorText = "传输已被用户终止"))
        assertEquals(TransferErrorKind.NOT_FOUND, TransferErrorKind.classify(errorText = "远程路径不存在"))
        assertEquals(TransferErrorKind.DISK_FULL, TransferErrorKind.classify(errorText = "磁盘空间不足"))
        assertEquals(TransferErrorKind.TIMEOUT, TransferErrorKind.classify(errorText = "命令执行超时"))
        assertEquals(TransferErrorKind.NETWORK, TransferErrorKind.classify(errorText = "连接被重置"))
        // 认证失败（中英）
        assertEquals(TransferErrorKind.AUTH, TransferErrorKind.classify(errorText = "认证失败，请检查用户名密码"))
    }

    @Test
    fun onlyNetworkKindsAreRetriable() {
        assertTrue(TransferErrorKind.NETWORK.retriable)
        assertTrue(TransferErrorKind.TIMEOUT.retriable)
        listOf(
            TransferErrorKind.AUTH, TransferErrorKind.PERMISSION, TransferErrorKind.NOT_FOUND,
            TransferErrorKind.DISK_FULL, TransferErrorKind.CANCELLED, TransferErrorKind.UNKNOWN
        ).forEach { assertFalse(it.retriable, it.name) }
        // 便捷方法
        assertTrue(TransferErrorKind.isRetriable(errorText = "Connection reset"))
        assertFalse(TransferErrorKind.isRetriable(errorText = "Auth fail"))
        assertFalse(TransferErrorKind.isRetriable())
    }

    @Test
    fun exceptionClassNameIsStructuredSignal() {
        assertEquals(TransferErrorKind.TIMEOUT, TransferErrorKind.classify(exceptionClass = "SocketTimeoutException"))
        assertEquals(TransferErrorKind.CANCELLED, TransferErrorKind.classify(exceptionClass = "DeployCancelledException"))
        // 类名 + 文本兜底
        assertEquals(TransferErrorKind.NETWORK, TransferErrorKind.classify(exceptionClass = "SftpException", errorText = "Connection closed"))
    }

    @Test
    fun unknownTextIsNotRetriable() {
        assertEquals(TransferErrorKind.UNKNOWN, TransferErrorKind.classify(errorText = "weird gibberish failure"))
        assertFalse(TransferErrorKind.isRetriable(errorText = "weird gibberish failure"))
        assertEquals(TransferErrorKind.UNKNOWN, TransferErrorKind.classify())
    }

    @Test
    fun backoffYieldsPromptlyOnCancel() {
        // 模拟退避等待：直接测 backoff 的取消打断语义（100ms 内响应，不等待完整退避时长）
        val token = DeployCancelToken()
        thread(start = true) {
            Thread.sleep(150)
            token.cancel()
        }
        val start = System.currentTimeMillis()
        org.junit.jupiter.api.assertThrows<DeployCancelledException> {
            TransferService().backoffWithCancellation(3, token) // attempt=3 → 理论退避 8 秒
        }
        assertTrue(System.currentTimeMillis() - start < 3000, "取消应在退避等待中及时生效")
    }
}
