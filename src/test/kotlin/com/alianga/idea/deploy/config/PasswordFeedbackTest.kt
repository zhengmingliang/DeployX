package com.alianga.idea.deploy.config

import com.alianga.idea.deploy.model.ServerConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * 1.1.3（docs/1.1.3-预计增强.md 6.2）：PasswordSafe 保存失败必须显式反馈。
 *
 * 验收（单元测试覆盖「凭据库不可用」场景；仅内存与异常场景同路径）：
 * - 凭据库不可用时保存密码 → MEMORY_ONLY，不得静默当作已持久化
 * - 保存服务器配置后 warning 可被 UI 消费（含服务器名与状态），consume 后清空
 * - passwordCache 并发读写安全
 *
 * @author 郑明亮
 */
class PasswordFeedbackTest {

    @TempDir
    lateinit var configDir: File

    @Test
    fun savePasswordWithoutKeychainReportsMemoryOnly() {
        val cm = ConfigManager(configDir)
        // 单元测试环境无 IDE Application → PasswordSafe 不可用 → 必须报告 MEMORY_ONLY
        val result = cm.savePassword("srv-feedback", "pw-123")
        assertEquals(ConfigManager.PasswordSaveState.MEMORY_ONLY, result.state)
        assertFalse(result.persisted)
        // 会话内仍然可用（内存缓存）
        assertEquals("pw-123", cm.loadPassword("srv-feedback"))
    }

    @Test
    fun saveServersSurfacesCredentialWarningForUi() {
        val cm = ConfigManager(configDir)
        val server = ServerConfig(id = "srv-1", name = "Prod Web", host = "10.0.0.5", user = "deploy", password = "secret")
        val jsonOk = cm.saveServers(listOf(server))
        // 服务器结构本身已保存（原子写）
        assertTrue(jsonOk)
        val fileContent = File(configDir, "servers.json").readText()
        assertFalse(fileContent.contains("secret"), "JSON 不得写入明文密码")

        // 显式反馈：凭据未持久化警告包含服务器名，consume 后清空
        val warning = cm.consumeCredentialWarning()
        assertTrue(warning != null, "凭据库不可用时必须产生显式警告")
        assertTrue(warning!!.contains("Prod Web"), warning)
        assertNull(cm.consumeCredentialWarning())

        // 无密码的服务器不应产生警告
        cm.saveServers(listOf(ServerConfig(id = "srv-2", name = "NoPwd", host = "10.0.0.6", user = "deploy")))
        assertNull(cm.consumeCredentialWarning())
    }

    @Test
    fun concurrentPasswordAccessIsThreadSafe() {
        val cm = ConfigManager(configDir)
        val pool = Executors.newFixedThreadPool(4)
        val tasks = (0 until 200).map { i ->
            Callable { cm.savePassword("srv-$i", "pw-$i").state; cm.loadPassword("srv-$i") }
        }
        val results = pool.invokeAll(tasks).map { it.get() }
        pool.shutdown()
        // 每个线程读回的密码与写入一致（无交错损坏）
        results.forEachIndexed { i, pwd -> assertEquals("pw-$i", pwd) }
    }

    @Test
    fun memoryOnlyResultCarriesDetailMessage() {
        val cm = ConfigManager(configDir)
        val result = cm.savePassword("srv-detail", "pw")
        assertTrue(!result.detail.isNullOrBlank(), "MEMORY_ONLY 需要携带原因说明供 UI 展示")
    }
}
