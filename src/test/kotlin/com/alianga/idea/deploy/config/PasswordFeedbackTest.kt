package com.alianga.idea.deploy.config

import com.alianga.idea.deploy.model.ServerConfig
import com.google.gson.Gson
import com.intellij.credentialStore.CredentialAttributes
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
        val existing = ServerConfig(id = "srv-old", name = "Existing", host = "10.0.0.4", user = "deploy")
        assertTrue(cm.saveServers(listOf(existing)))
        val serversFile = File(configDir, "servers.json")
        val originalContent = serversFile.readText()

        val server = ServerConfig(id = "srv-1", name = "Prod Web", host = "10.0.0.5", user = "deploy", password = "secret")
        val jsonOk = cm.saveServers(listOf(server))
        // 密码未持久化时整次保存失败，不能用清密码后的 JSON 覆盖最后一份配置。
        assertFalse(jsonOk)
        assertEquals(originalContent, serversFile.readText())

        // 显式反馈：凭据未持久化警告包含服务器名，consume 后清空
        val warning = cm.consumeCredentialWarning()
        assertTrue(warning != null, "凭据库不可用时必须产生显式警告")
        assertTrue(warning!!.contains("Prod Web"), warning)
        assertNull(cm.consumeCredentialWarning())

        // 无密码的服务器不依赖凭据库，仍可正常保存。
        assertTrue(cm.saveServers(listOf(ServerConfig(id = "srv-2", name = "NoPwd", host = "10.0.0.6", user = "deploy"))))
        assertNull(cm.consumeCredentialWarning())
    }

    @Test
    fun persistedPasswordSurvivesConfigManagerRestart() {
        val store = FakeCredentialStore()
        val server = ServerConfig(id = "srv-restart", name = "Restart", host = "10.0.0.7", user = "deploy", password = "secret")

        assertTrue(ConfigManager(configDir) { store }.saveServers(listOf(server)))
        val fileContent = File(configDir, "servers.json").readText()
        assertFalse(fileContent.contains("secret"), "JSON 不得写入明文密码")

        // 新实例没有 passwordCache，等价于关闭并重新打开 IDE。
        val reloaded = ConfigManager(configDir) { store }.loadServers().single()
        assertEquals("secret", reloaded.password)
    }

    @Test
    fun multipleServerPasswordsSurviveRestartWithIndependentServiceNames() {
        val store = FakeCredentialStore()
        val servers = (1..3).map { index ->
            ServerConfig(
                id = "srv-multi-$index",
                name = "Multi $index",
                host = "10.0.1.$index",
                user = "deploy",
                password = "secret-$index"
            )
        }

        assertTrue(ConfigManager(configDir) { store }.saveServers(servers))
        val reloaded = ConfigManager(configDir) { store }.loadServers()
        assertEquals(servers.map { it.password }, reloaded.map { it.password })
    }

    @Test
    fun memoryOnlyAndWriteFailureKeepPreviousConfig() {
        val scenarios = listOf(
            FakeCredentialStore(isMemoryOnly = true),
            FakeCredentialStore(failingServerIds = setOf("srv-new"))
        )
        scenarios.forEachIndexed { index, store ->
            val dir = File(configDir, "scenario-$index").apply { mkdirs() }
            val cm = ConfigManager(dir) { store }
            val existing = ServerConfig(id = "srv-old", name = "Existing", host = "10.0.0.4", user = "deploy")
            assertTrue(cm.saveServers(listOf(existing)))
            val serversFile = File(dir, "servers.json")
            val originalContent = serversFile.readText()
            val updated = ServerConfig(id = "srv-new", name = "New", host = "10.0.0.8", user = "deploy", password = "secret")

            assertFalse(cm.saveServers(listOf(updated)))
            assertEquals(originalContent, serversFile.readText())
            assertTrue(cm.consumeCredentialWarning()!!.contains("New"))
        }
    }

    @Test
    fun plaintextMigrationKeepsOriginalUntilPersistentSaveAndRetries() {
        val server = ServerConfig(id = "srv-legacy", name = "Legacy", host = "10.0.0.9", user = "deploy", password = "legacy-secret")
        val serversFile = File(configDir, "servers.json")
        val originalContent = SchemaVersions.wrap(Gson().toJson(listOf(server)))
        serversFile.writeText(originalContent)

        val unavailable = ConfigManager(configDir)
        assertEquals("legacy-secret", unavailable.loadServers().single().password)
        assertEquals(originalContent, serversFile.readText(), "迁移失败不得清除最后的明文副本")
        assertEquals("legacy-secret", ConfigManager(configDir).loadServers().single().password)

        val store = FakeCredentialStore()
        assertEquals("legacy-secret", ConfigManager(configDir) { store }.loadServers().single().password)
        assertFalse(serversFile.readText().contains("legacy-secret"), "持久化成功后应清洗 JSON 明文")
        assertEquals("legacy-secret", ConfigManager(configDir) { store }.loadServers().single().password)
    }

    @Test
    fun legacySharedServiceNameOnlyRestoresMatchingServerAndMigratesOnSave() {
        val store = FakeCredentialStore()
        val servers = listOf(
            ServerConfig(id = "srv-a", name = "A", host = "10.0.2.1", user = "deploy"),
            ServerConfig(id = "srv-b", name = "B", host = "10.0.2.2", user = "deploy")
        )
        assertTrue(ConfigManager(configDir) { store }.saveServers(servers))
        val legacyAttributes = CredentialAttributes("DeployX.Server.password", "srv-b")
        store.setPassword(legacyAttributes, "legacy-b")

        val loaded = ConfigManager(configDir) { store }.loadServers()
        assertEquals("", loaded.single { it.id == "srv-a" }.password, "不能把其他 ID 的旧密码分配过来")
        assertEquals("legacy-b", loaded.single { it.id == "srv-b" }.password)

        assertTrue(ConfigManager(configDir) { store }.saveServers(loaded))
        store.setPassword(legacyAttributes, null)
        val restarted = ConfigManager(configDir) { store }.loadServers()
        assertEquals("legacy-b", restarted.single { it.id == "srv-b" }.password, "保存后应由独立新键提供密码")
    }

    @Test
    fun partialCredentialFailureDoesNotSanitizeAnyServerConfig() {
        val store = FakeCredentialStore(failingServerIds = setOf("srv-bad"))
        val cm = ConfigManager(configDir) { store }
        assertTrue(cm.saveServers(emptyList()))
        val serversFile = File(configDir, "servers.json")
        val originalContent = serversFile.readText()
        val servers = listOf(
            ServerConfig(id = "srv-good", name = "Good", host = "10.0.0.10", user = "deploy", password = "good-secret"),
            ServerConfig(id = "srv-bad", name = "Bad", host = "10.0.0.11", user = "deploy", password = "bad-secret")
        )

        assertFalse(cm.saveServers(servers))
        assertEquals(originalContent, serversFile.readText())
        assertTrue(cm.consumeCredentialWarning()!!.contains("Bad"))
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

    private data class StoredCredential(val userName: String?, val password: String)

    /** 模拟 KeePass：每个 serviceName 只有一项，读取时 userName 必须匹配。 */
    private class FakeCredentialStore(
        override var isMemoryOnly: Boolean = false,
        private val failingServerIds: Set<String> = emptySet()
    ) : ConfigManager.CredentialStore {
        private val credentials = mutableMapOf<String, StoredCredential>()

        override fun getPassword(attributes: CredentialAttributes): String? {
            val credential = credentials[attributes.serviceName] ?: return null
            return credential.password.takeIf {
                attributes.userName == null || attributes.userName == credential.userName
            }
        }

        override fun setPassword(attributes: CredentialAttributes, password: String?) {
            if (attributes.userName in failingServerIds) {
                throw IllegalStateException("simulated credential write failure")
            }
            if (password == null) {
                val credential = credentials[attributes.serviceName]
                if (attributes.userName == null || attributes.userName == credential?.userName) {
                    credentials.remove(attributes.serviceName)
                }
            } else {
                credentials[attributes.serviceName] = StoredCredential(attributes.userName, password)
            }
        }
    }
}
