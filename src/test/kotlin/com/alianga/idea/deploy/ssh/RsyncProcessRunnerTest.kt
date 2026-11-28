package com.alianga.idea.deploy.ssh

import com.alianga.idea.deploy.service.DeployCancelToken
import com.alianga.idea.deploy.service.DeployCancelledException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.concurrent.thread

/**
 * 1.1.3（docs/1.1.3-预计增强.md 5.4）：rsync 统一读循环的可取消性。
 *
 * 验收：进程无输出时（网络挂起模拟）取消依然即时生效；进程异常退出码如实收集。
 *
 * @author 郑明亮
 */
class RsyncProcessRunnerTest {

    private fun auth() = RsyncWrapper.AuthContext(commandPrefix = emptyList(), environment = emptyMap())
    private val wrapper = RsyncWrapper()

    @Test
    fun cancelDuringSilenceUnblocksPromptly() {
        // 无任何输出的长进程（模拟网络挂起）；旧实现阻塞在 readLine 上永远无法响应取消
        val token = DeployCancelToken()
        thread(start = true) {
            Thread.sleep(500)
            token.cancel()
        }
        val start = System.currentTimeMillis()
        assertThrows<DeployCancelledException> {
            wrapper.runRsyncProcess(listOf("sleep", "30"), auth(), token, null, null)
        }
        val elapsed = System.currentTimeMillis() - start
        assertTrue(elapsed < 10_000, "取消应在 10 秒内生效（轮询间隔 100ms），实际 ${elapsed}ms")
    }

    @Test
    fun collectsOutputFilesAndExitCode() {
        val cmd = listOf("sh", "-c", "echo ::build/a.txt::; echo ::build/b.txt::; echo 'sent 100 bytes  received 50 bytes'; exit 3")
        val result = wrapper.runRsyncProcess(cmd, auth(), null, null, null)
        assertEquals(3, result.exitCode)
        assertTrue(result.output.contains("::build/a.txt::"))
        assertTrue(result.transferredFiles.contains("build/a.txt"))
        assertTrue(result.transferredFiles.contains("build/b.txt"))
        assertEquals(150L, result.totalSize)
    }

    @Test
    fun normalExitZeroAndCallbacksFire() {
        val lines = mutableListOf<String>()
        val cmd = listOf("sh", "-c", "echo one; echo two")
        val result = wrapper.runRsyncProcess(cmd, auth(), null, { line -> lines.add(line) }, null)
        assertEquals(0, result.exitCode)
        assertTrue(result.output.contains("one"))
        assertTrue(lines.contains("one"))
    }
}
