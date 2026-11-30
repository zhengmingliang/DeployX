package com.alianga.idea.deploy.config

import com.alianga.idea.deploy.DeployXBundle
import com.alianga.idea.deploy.model.EnvironmentProfile
import com.alianga.idea.deploy.model.HistoryRecord
import com.alianga.idea.deploy.model.MappingConfig
import com.alianga.idea.deploy.model.RollbackRecord
import com.alianga.idea.deploy.model.ScriptConfig
import com.alianga.idea.deploy.model.ServerConfig
import com.alianga.idea.deploy.model.ServerConfigDeserializer
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Type
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 配置管理器 - 负责 JSON 配置文件的读写
 * 配置存储目录: ~/.deploy-x/
 *
 * 服务器密码安全存储：
 * - 密码通过 IntelliJ PasswordSafe 加密存储，不写入 JSON 明文
 * - 兼容旧版 servers.json 中的明文密码：首次加载时自动迁移到 PasswordSafe
 * - 内存中 ServerConfig.password 始终持有真实密码，调用方无感知
 */
@Service
class ConfigManager internal constructor(
    private val configDir: File,
    private val credentialStoreProvider: (() -> CredentialStore?)? = null
) {

    constructor() : this(File(System.getProperty("user.home"), ".deploy-x"))

    /** PasswordSafe 的内部适配边界，便于用独立凭据库验证重启后的读取行为。 */
    internal interface CredentialStore {
        val isMemoryOnly: Boolean
        fun getPassword(attributes: CredentialAttributes): String?
        fun setPassword(attributes: CredentialAttributes, password: String?)
    }

    private val serversFile = File(configDir, "servers.json")
    private val mappingsFile = File(configDir, "mappings.json")
    private val historyFile = File(configDir, "history.json")
    private val rollbackHistoryFile = File(configDir, "rollback_history.json")
    private val scriptsFile = File(configDir, "scripts.json")
    /** 1.1.3 3.4：环境配置 */
    private val environmentsFile = File(configDir, "environments.json")
    /** 旧版密码备份仅在成功迁移到持久化 PasswordSafe 后删除。 */
    private val passwordBackupFile = File(configDir, ".passwords.dat")

    /** 1.1.3 6.1：全局写锁 —— 并发保存串行化，避免交错写坏 JSON / 丢最后一轮修改 */
    private val writeLock = ReentrantLock()

    /** 1.1.3 6.1：损坏文件状态：文件名 → 错误信息；损坏期间禁止自动保存覆盖现场 */
    private val corruptedFiles = ConcurrentHashMap<String, String>()

    companion object {
        private val LOG = Logger.getInstance(ConfigManager::class.java)

        /** 每台服务器使用独立 serviceName，避免 KeePass 等后端按服务名互相覆盖。 */
        private const val PASSWORD_SERVICE_SUBSYSTEM = "DeployX.Server"

        /** 1.1.3 早期版本共用的旧服务名，仅用于兼容读取和迁移。 */
        private const val LEGACY_PASSWORD_SERVICE_NAME = "DeployX.Server.password"

        /** 加密密钥派生盐（用于废弃文件的单向兼容解密迁移） */
        private val ENCRYPTION_SALT = "DeployX-Plugin-Secret-Key-2024".toByteArray()

        private val GSON: Gson = com.alianga.idea.deploy.model.NullSafeModels.builder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .registerTypeAdapter(ServerConfig::class.java, ServerConfigDeserializer)
            .create()

        fun getInstance(): ConfigManager =
            ApplicationManager.getApplication().getService(ConfigManager::class.java)

        // ==================== AES 加密工具 ====================

        /** 从用户唯一标识派生加密密钥 */
        private fun getEncryptionKey(): SecretKeySpec {
            // 使用 user.home + user.name 作为基础，每个用户有不同的加密密钥
            val userKey = (System.getProperty("user.home") + System.getProperty("user.name")).toByteArray()
            val md = MessageDigest.getInstance("SHA-256")
            val keyBytes = md.digest(userKey + ENCRYPTION_SALT)
            return SecretKeySpec(keyBytes, "AES")
        }

        /** AES 加密字符串 */
        private fun encrypt(value: String): String {
            return try {
                val cipher = Cipher.getInstance("AES")
                cipher.init(Cipher.ENCRYPT_MODE, getEncryptionKey())
                val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
                Base64.getEncoder().encodeToString(encrypted)
            } catch (e: Exception) {
                LOG.error("Encryption failed", e)
                ""
            }
        }

        /** AES 解密字符串 */
        private fun decrypt(encrypted: String): String? {
            return try {
                val cipher = Cipher.getInstance("AES")
                cipher.init(Cipher.DECRYPT_MODE, getEncryptionKey())
                val decoded = Base64.getDecoder().decode(encrypted)
                val decrypted = cipher.doFinal(decoded)
                String(decrypted, Charsets.UTF_8)
            } catch (e: Exception) {
                LOG.warn("Decryption failed, data may be corrupted or from another user", e)
                null
            }
        }
    }

    /** 从旧版加密备份文件加载密码（仅用于单向迁移） */
    private fun loadPasswordBackup(): Map<String, String> {
        return try {
            if (!passwordBackupFile.exists()) {
                emptyMap()
            } else {
                val content = passwordBackupFile.readText()
                val decrypted = decrypt(content)
                if (decrypted != null) {
                    GSON.fromJson(decrypted, object : TypeToken<Map<String, String>>() {}.type) ?: emptyMap()
                } else {
                    emptyMap()
                }
            }
        } catch (e: Exception) {
            LOG.warn("Failed to load legacy password backup", e)
            emptyMap()
        }
    }

    /** 内存密码缓存（加速频繁访问）。1.1.3 6.2：并发读写的线程安全容器 */
    private val passwordCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 1.1.3 6.2：最近一次保存时凭据未能持久化的警告（null = 全部已持久化；consume 后清空） */
    @Volatile
    private var credentialWarning: String? = null

    init {
        ensureConfigDir()
        migrateLegacyPasswordBackup()
    }

    /**
     * 单向兼容迁移：全部密码写入持久化 PasswordSafe 后才删除旧备份。
     * PasswordSafe 不可用、仅内存存储或任一密码保存失败时，保留备份以防凭据丢失。
     */
    private fun migrateLegacyPasswordBackup() {
        if (!passwordBackupFile.exists()) return
        try {
            val backups = loadPasswordBackup()
            if (backups.isEmpty()) {
                LOG.warn("Legacy password backup is empty or unreadable; keeping ${passwordBackupFile.absolutePath}")
                return
            }

            // 即使迁移失败，也让当前 IDE 会话继续使用旧密码。
            passwordCache.putAll(backups)

            val store = credentialStore
            if (store == null || store.isMemoryOnly) {
                LOG.warn("PasswordSafe is unavailable or memory-only; keeping legacy password backup to prevent credential loss")
                return
            }

            LOG.info("Migrating ${backups.size} legacy passwords from .passwords.dat to PasswordSafe...")
            val allSaved = backups.all { (serverId, backupPassword) ->
                val existingPassword = try {
                    store.getPassword(passwordAttributes(serverId))
                } catch (e: Exception) {
                    LOG.warn("Failed to check existing PasswordSafe credential for server $serverId", e)
                    null
                }
                if (existingPassword != null) {
                    // 独立新键中的密码优先，避免残留旧备份覆盖用户修改。
                    passwordCache[serverId] = existingPassword
                    true
                } else {
                    val oldKeyPassword = try {
                        store.getPassword(legacyPasswordAttributes(serverId))
                    } catch (e: Exception) {
                        LOG.warn("Failed to check legacy PasswordSafe credential for server $serverId", e)
                        null
                    }
                    // PasswordSafe 中按 ID 匹配的旧键比 .passwords.dat 更新，优先迁移它。
                    if (oldKeyPassword != null) passwordCache[serverId] = oldKeyPassword
                    savePasswordToKeychain(serverId, oldKeyPassword ?: backupPassword).persisted
                }
            }
            if (!allSaved) {
                LOG.warn("Not all legacy passwords could be saved to PasswordSafe; keeping legacy password backup")
                return
            }

            if (passwordBackupFile.delete()) {
                LOG.info("Legacy insecure .passwords.dat deleted successfully after verified migration")
            } else {
                LOG.warn("Passwords migrated, but legacy password backup could not be deleted: ${passwordBackupFile.absolutePath}")
            }
        } catch (e: Exception) {
            LOG.warn("Failed to migrate legacy password backup; keeping the backup file", e)
        }
    }

    /**
     * 确保配置目录存在
     */
    private fun ensureConfigDir() {
        if (!configDir.exists()) {
            configDir.mkdirs()
            LOG.info("Created config directory: ${configDir.absolutePath}")
        }
    }

    // ==================== 密码安全存储 ====================

    /**
     * 1.1.3 6.2：密码保存结果状态。
     * 持久化失败必须显式反馈，不得静默当作已保存（否则重启后凭据丢失）。
     */
    enum class PasswordSaveState {
        /** 已写入持久化凭据库 */
        PERSISTED,

        /** PasswordSafe 不可用或仅内存存储 —— 密码仅本次会话有效 */
        MEMORY_ONLY,

        /** 写入凭据库时异常 */
        FAILED
    }

    /** 1.1.3 6.2：结构化密码保存结果 */
    data class PasswordSaveResult(val state: PasswordSaveState, val detail: String? = null) {
        val persisted: Boolean get() = state == PasswordSaveState.PERSISTED
    }

    /**
     * 构建服务器密码的 CredentialAttributes
     * @param serverId 服务器 ID，作为凭据的唯一标识
     */
    private fun passwordAttributes(serverId: String): CredentialAttributes =
        CredentialAttributes(generateServiceName(PASSWORD_SERVICE_SUBSYSTEM, serverId), serverId)

    /** 旧键只能在 serverId 匹配时读取；同一旧服务名中其余 ID 的密码已被覆盖，不能猜测恢复。 */
    private fun legacyPasswordAttributes(serverId: String): CredentialAttributes =
        CredentialAttributes(LEGACY_PASSWORD_SERVICE_NAME, serverId)

    /**
     * 获取 PasswordSafe 实例（通过 Application Service）
     */
    private val passwordSafe: PasswordSafe?
        get() = runCatching { ApplicationManager.getApplication()?.getService(PasswordSafe::class.java) }.getOrNull()

    private val credentialStore: CredentialStore?
        get() {
            credentialStoreProvider?.let { return it() }
            val ps = passwordSafe ?: return null
            return object : CredentialStore {
                override val isMemoryOnly: Boolean get() = ps.isMemoryOnly
                override fun getPassword(attributes: CredentialAttributes): String? = ps.getPassword(attributes)
                override fun setPassword(attributes: CredentialAttributes, password: String?) =
                    ps.setPassword(attributes, password)
            }
        }

    /**
     * 从 PasswordSafe 加载服务器密码
     * 策略：
     * 1. 优先从内存缓存加载
     * 2. 按独立 serviceName 从系统凭据库加载
     * 3. 新键不存在时，按 serverId 兼容读取旧版共用服务名条目
     */
    fun loadPassword(serverId: String): String? {
        // 1. 优先从内存缓存加载
        passwordCache[serverId]?.let {
            LOG.debug("Loaded password for server $serverId from memory cache")
            return it
        }

        // 2. 尝试从系统密钥链加载
        var password: String? = null
        try {
            val store = credentialStore
            if (store != null) {
                password = store.getPassword(passwordAttributes(serverId))
                if (password == null) {
                    password = store.getPassword(legacyPasswordAttributes(serverId))
                    if (password != null) {
                        LOG.info("Loaded legacy PasswordSafe credential for server $serverId; it will use the independent key on next save")
                    }
                }
                if (password != null) {
                    LOG.debug("Loaded password for server $serverId from PasswordSafe (system keychain)")
                }
            }
        } catch (e: Exception) {
            LOG.warn("Failed to load password from PasswordSafe for server $serverId", e)
        }

        // 缓存到内存
        if (password != null) {
            passwordCache[serverId] = password
        }

        return password
    }

    /**
     * 保存密码到系统密钥链 (PasswordSafe)，返回结构化结果（1.1.3 6.2）。
     * 不可用/仅内存 → MEMORY_ONLY；写入异常 → FAILED；成功 → PERSISTED。
     */
    private fun savePasswordToKeychain(serverId: String, password: String): PasswordSaveResult {
        return try {
            val store = credentialStore
            when {
                store == null -> PasswordSaveResult(
                    PasswordSaveState.MEMORY_ONLY,
                    DeployXBundle.message("config.password.keychainUnavailable")
                )
                store.isMemoryOnly -> PasswordSaveResult(
                    PasswordSaveState.MEMORY_ONLY,
                    DeployXBundle.message("config.password.keychainMemoryOnly")
                )
                else -> {
                    store.setPassword(passwordAttributes(serverId), password)
                    LOG.debug("Password saved to PasswordSafe for server $serverId")
                    PasswordSaveResult(PasswordSaveState.PERSISTED)
                }
            }
        } catch (e: Exception) {
            LOG.warn("Failed to save password to PasswordSafe for server $serverId", e)
            PasswordSaveResult(PasswordSaveState.FAILED, e.message)
        }
    }

    /**
     * 保存服务器密码：
     * 1. 保存到系统密钥链 (PasswordSafe)
     * 2. 更新内存缓存
     * （不向磁盘写弱加密的 .passwords.dat，确保凭据安全）
     *
     * 1.1.3 6.2：返回结构化结果 —— MEMORY_ONLY / FAILED 由调用方（saveServers、UI）显式反馈，
     * 不再静默当作已保存。
     */
    fun savePassword(serverId: String, password: String): PasswordSaveResult {
        val result = savePasswordToKeychain(serverId, password)
        passwordCache[serverId] = password
        return result
    }

    /** 1.1.3 6.2：最近一次保存后凭据未能持久化的警告（读取即清空，供 UI 显式反馈） */
    fun consumeCredentialWarning(): String? {
        val warning = credentialWarning
        credentialWarning = null
        return warning
    }

    /**
     * 删除服务器密码（删除服务器时调用）
     * 1. 从系统密钥链删除
     * 2. 从内存缓存删除
     */
    fun removePassword(serverId: String) {
        try {
            val store = credentialStore
            if (store != null) {
                listOf(passwordAttributes(serverId), legacyPasswordAttributes(serverId)).forEach { attributes ->
                    runCatching { store.setPassword(attributes, null) }
                        .onFailure { LOG.warn("Failed to remove PasswordSafe credential for server $serverId", it) }
                }
            }
        } catch (e: Exception) {
            LOG.warn("Failed to remove password from PasswordSafe for server $serverId", e)
        }

        passwordCache.remove(serverId)
        LOG.debug("Password removed from PasswordSafe and cache for server $serverId")
    }

    // ==================== 1.1.3 6.1：原子写、损坏保护与结构化读取 ====================

    /**
     * 配置读取结果。解析失败不再等同「空配置」：损坏文件被标记保护，
     * 禁止后续自动保存覆盖现场，直到用户显式恢复。
     */
    sealed class LoadResult<out T> {
        data class Success<T>(val data: T) : LoadResult<T>()
        data class Error(val file: String, val error: String) : LoadResult<Nothing>()
    }

    /** 指定配置文件是否处于「已损坏、写保护」状态 */
    fun isCorrupted(fileName: String): Boolean = corruptedFiles.containsKey(fileName)

    /** 用户显式选择覆盖 / 已恢复后解除写保护 */
    fun clearCorrupted(fileName: String) {
        corruptedFiles.remove(fileName)
    }

    private fun bakFileOf(file: File) = File(file.parentFile, file.name + ".bak")

    /**
     * 原子写入：同目录临时文件 + flush + fsync + 原子 rename；
     * 替换前把上一份可用版本保留为 `<name>.json.bak` 供恢复。
     */
    private fun atomicWrite(file: File, content: String) {
        writeLock.withLock {
            val tmp = File(file.parentFile, file.name + ".tmp")
            try {
                if (file.exists()) {
                    runCatching { file.copyTo(bakFileOf(file), overwrite = true) }
                        .onFailure { LOG.warn("Failed to back up ${file.name}", it) }
                }
                FileOutputStream(tmp).use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                // 成功写入新内容后解除该文件的损坏写保护（内容已是可信的新版本）
                corruptedFiles.remove(file.name)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    private fun markCorrupted(file: File, error: String) {
        // 仅首次进入损坏态时提示，避免每次读取重复弹通知
        if (corruptedFiles.putIfAbsent(file.name, error) == null) {
            notifyConfigCorrupted(file, error)
        }
    }

    private fun notifyConfigCorrupted(file: File, error: String) {
        // 仅在 IDE 内提示；单元测试无 Application 环境时跳过
        val app = ApplicationManager.getApplication() ?: return
        app.invokeLater {
            runCatching {
                NotificationGroupManager.getInstance()
                    .getNotificationGroup("DeployX")
                    .createNotification(
                        DeployXBundle.message("config.corrupted.notification", file.name, error),
                        NotificationType.WARNING
                    )
                    .addAction(
                        NotificationAction.createSimpleExpiring(
                            DeployXBundle.message("config.corrupted.recoverFromBak")
                        ) { restoreFromBackup(file) }
                    )
                    .notify(null)
            }.onFailure { LOG.warn("Failed to show corrupted-config notification", it) }
        }
    }

    /**
     * 从 `.bak` 恢复损坏的配置文件（用户显式操作：通知里的「从备份恢复」按钮）。
     * 恢复成功后解除写保护。
     */
    fun restoreFromBackup(file: File): Boolean {
        val bak = bakFileOf(file)
        if (!bak.exists()) return false
        val copied = writeLock.withLock {
            runCatching { bak.copyTo(file, overwrite = true) }.isSuccess
        }
        if (copied) clearCorrupted(file.name)
        return copied
    }

    /**
     * 通用列表读取（1.1.3 9.4：版本化 Schema —— 旧裸数组 v0 与 v1 包装均可读）。
     * 成功清空损坏标记；解析失败返回 Error 并标记写保护（原文件不被覆盖）。
     */
    private fun <T> readList(file: File, type: Type): LoadResult<List<T>> {
        if (!file.exists()) return LoadResult.Success(emptyList())
        return try {
            val text = file.readText()
            // 1.1.3 9.4：v0 裸数组先提取 items 再解析；v1 包装校验版本
            val itemsJson = SchemaVersions.itemsJsonOf(text)
                ?: throw IllegalStateException("unrecognized config schema in ${file.name}")
            val data: List<T> = GSON.fromJson(itemsJson, type) ?: emptyList()
            corruptedFiles.remove(file.name)
            LoadResult.Success(data)
        } catch (e: Exception) {
            LOG.warn("Failed to parse ${file.name}; file kept untouched and write-protected", e)
            markCorrupted(file, e.message ?: e.javaClass.simpleName)
            LoadResult.Error(file.absolutePath, e.message ?: e.javaClass.simpleName)
        }
    }

    /** 损坏文件的写保护：非 force 保存一律拒绝，防止故障配置被空列表覆盖 */
    private fun ensureWritable(file: File, force: Boolean): Boolean {
        if (force || !corruptedFiles.containsKey(file.name)) return true
        // 预期内的保护行为，用 warn 而非 error（不触发 IDE 错误上报）
        LOG.warn("Refusing to overwrite corrupted ${file.name}; restore or clearCorrupted() first")
        return false
    }

    // ==================== 服务器配置 ====================

    /**
     * 结构化读取服务器配置（1.1.3 6.1）：解析失败返回 LoadResult.Error，不再等同空配置。
     *
     * 兼容逻辑：
     * - 旧版 servers.json 中可能存有明文 password 字段，首次加载时自动迁移到 PasswordSafe
     * - 迁移后 JSON 中的 password 被清空（通过触发 saveServers 重新写入）
     * - 新版 JSON 中 password 为空，密码从 PasswordSafe 加载
     */
    fun loadServersResult(): LoadResult<List<ServerConfig>> {
        val type = object : TypeToken<List<ServerConfig>>() {}.type
        val loaded = readList<ServerConfig>(serversFile, type)
        if (loaded !is LoadResult.Success) return loaded
        val rawList = loaded.data

        var needsMigration = false
        val result = rawList.map { server ->
            if (server.password.isNotEmpty()) {
                // 旧版明文密码：迁移到 PasswordSafe
                LOG.info("Migrating password for server ${server.id} from plaintext to PasswordSafe")
                savePassword(server.id, server.password)
                needsMigration = true
                server  // 内存中保持原密码，调用方无感知
            } else {
                // 新版：从 PasswordSafe 加载密码
                val pwd = loadPassword(server.id)
                if (pwd != null) server.copy(password = pwd) else server
            }
        }

        // 只有凭据全部持久化后才能清洗原文；失败时保留文件供下次启动重试。
        if (needsMigration) {
            if (saveServers(result)) {
                LOG.info("Password migration completed, removed plaintext passwords from servers.json")
            } else {
                LOG.warn("Password migration deferred; original servers.json kept unchanged to prevent credential loss")
            }
        }

        return LoadResult.Success(result)
    }

    /**
     * 读取所有服务器配置（兼容 API）。损坏时返回空列表；请配合 [isCorrupted] / [loadServersResult] 使用。
     */
    fun loadServers(): List<ServerConfig> =
        (loadServersResult() as? LoadResult.Success)?.data ?: emptyList()

    /**
     * 保存所有服务器配置（1.1.3 6.1：原子写；损坏写保护期间拒绝覆盖，返回 false）。
     *
     * 密码处理：
     * - 密码单独存到 PasswordSafe，不写入 JSON 明文
     * - 写入 JSON 时 password 字段置空，避免明文存储
     * - 1.1.3 6.2：任一凭据持久化失败时记录显式警告并返回 false，不写入清密码后的 JSON
     */
    fun saveServers(servers: List<ServerConfig>, force: Boolean = false): Boolean {
        if (!ensureWritable(serversFile, force)) return false
        return try {
            // 1.1.3 6.2：逐台保存凭据并收集持久化结果
            val notPersisted = mutableListOf<String>()
            servers.forEach { server ->
                if (server.password.isNotEmpty()) {
                    val result = savePassword(server.id, server.password)
                    if (!result.persisted) {
                        notPersisted += "${server.name.ifBlank { server.id }} [${result.state}]" +
                            (result.detail?.let { " — $it" } ?: "")
                    }
                }
            }
            credentialWarning = if (notPersisted.isEmpty()) null
            else DeployXBundle.message("config.password.notPersisted.notification", notPersisted.joinToString("; "))
            if (credentialWarning != null) notifyCredentialWarning()
            if (notPersisted.isNotEmpty()) {
                LOG.warn("Server config was not saved because one or more passwords could not be persisted")
                return false
            }

            // 仅当全部密码都已持久化，才清空 JSON 中的 password 字段。
            val sanitized = servers.map { it.copy(password = "") }
            atomicWrite(serversFile, SchemaVersions.wrap(GSON.toJson(sanitized)))
            LOG.info("Saved ${servers.size} servers to config")
            true
        } catch (e: Exception) {
            LOG.error("Failed to save servers config", e)
            false
        }
    }

    /** 1.1.3 6.2：凭据未持久化的显式通知（避免「保存成功」的假象） */
    private fun notifyCredentialWarning() {
        val app = ApplicationManager.getApplication() ?: return
        val warning = credentialWarning ?: return
        app.invokeLater {
            runCatching {
                NotificationGroupManager.getInstance()
                    .getNotificationGroup("DeployX")
                    .createNotification(warning, NotificationType.WARNING)
                    .notify(null)
            }.onFailure { LOG.warn("Failed to show credential warning notification", it) }
        }
    }

    // ==================== 映射配置 ====================

    /** 结构化读取映射配置（1.1.3 6.1） */
    fun loadMappingsResult(): LoadResult<List<MappingConfig>> {
        val type = object : TypeToken<List<MappingConfig>>() {}.type
        return readList(mappingsFile, type)
    }

    /**
     * 读取所有映射配置（兼容 API）。损坏时返回空列表；请配合 [isCorrupted] 使用。
     */
    fun loadMappings(): List<MappingConfig> =
        (loadMappingsResult() as? LoadResult.Success)?.data ?: emptyList()

    /**
     * 保存所有映射配置（原子写；损坏写保护期间拒绝覆盖，返回 false）
     */
    fun saveMappings(mappings: List<MappingConfig>, force: Boolean = false): Boolean {
        if (!ensureWritable(mappingsFile, force)) return false
        return try {
            atomicWrite(mappingsFile, SchemaVersions.wrap(GSON.toJson(mappings)))
            LOG.info("Saved ${mappings.size} mappings to config")
            true
        } catch (e: Exception) {
            LOG.error("Failed to save mappings config", e)
            false
        }
    }

    // ==================== 历史记录 ====================

    /** 结构化读取历史记录（1.1.3 6.1） */
    fun loadHistoryResult(): LoadResult<List<HistoryRecord>> {
        val type = object : TypeToken<List<HistoryRecord>>() {}.type
        return readList(historyFile, type)
    }

    /**
     * 读取历史记录（兼容 API）。损坏时返回空列表；请配合 [isCorrupted] 使用。
     */
    fun loadHistory(): List<HistoryRecord> =
        (loadHistoryResult() as? LoadResult.Success)?.data ?: emptyList()

    /**
     * 保存历史记录（原子写；损坏写保护期间拒绝覆盖，返回 false）
     */
    fun saveHistory(records: List<HistoryRecord>, force: Boolean = false): Boolean {
        if (!ensureWritable(historyFile, force)) return false
        return try {
            atomicWrite(historyFile, SchemaVersions.wrap(GSON.toJson(records)))
            LOG.info("Saved ${records.size} history records")
            true
        } catch (e: Exception) {
            LOG.error("Failed to save history", e)
            false
        }
    }

    // ==================== 回滚记录 ====================

    /** 结构化读取回滚历史记录（1.1.3 6.1） */
    fun loadRollbackHistoryResult(): LoadResult<List<RollbackRecord>> {
        val type = object : TypeToken<List<RollbackRecord>>() {}.type
        return readList(rollbackHistoryFile, type)
    }

    /**
     * 读取回滚历史记录（兼容 API）。损坏时返回空列表；请配合 [isCorrupted] 使用。
     */
    fun loadRollbackHistory(): List<RollbackRecord> =
        (loadRollbackHistoryResult() as? LoadResult.Success)?.data ?: emptyList()

    /**
     * 保存回滚历史记录（原子写；损坏写保护期间拒绝覆盖，返回 false）
     */
    fun saveRollbackHistory(records: List<RollbackRecord>, force: Boolean = false): Boolean {
        if (!ensureWritable(rollbackHistoryFile, force)) return false
        return try {
            atomicWrite(rollbackHistoryFile, SchemaVersions.wrap(GSON.toJson(records)))
            LOG.info("Saved ${records.size} rollback records")
            true
        } catch (e: Exception) {
            LOG.error("Failed to save rollback history", e)
            false
        }
    }

    // ==================== 脚本配置 ====================

    /** 结构化读取脚本配置（1.1.3 6.1） */
    fun loadScriptsResult(): LoadResult<List<ScriptConfig>> {
        val type = object : TypeToken<List<ScriptConfig>>() {}.type
        return readList(scriptsFile, type)
    }

    /**
     * 读取所有脚本配置（兼容 API）。损坏时返回空列表；请配合 [isCorrupted] 使用。
     */
    fun loadScripts(): List<ScriptConfig> =
        (loadScriptsResult() as? LoadResult.Success)?.data ?: emptyList()

    /**
     * 保存所有脚本配置（原子写；损坏写保护期间拒绝覆盖，返回 false）
     */
    fun saveScripts(scripts: List<ScriptConfig>, force: Boolean = false): Boolean {
        if (!ensureWritable(scriptsFile, force)) return false
        return try {
            atomicWrite(scriptsFile, SchemaVersions.wrap(GSON.toJson(scripts)))
            LOG.info("Saved ${scripts.size} scripts to config")
            true
        } catch (e: Exception) {
            LOG.error("Failed to save scripts config", e)
            false
        }
    }

    // ==================== 环境配置（1.1.3 3.4） ====================

    /** 结构化读取环境配置 */
    fun loadEnvironmentsResult(): LoadResult<List<EnvironmentProfile>> {
        val type = object : TypeToken<List<EnvironmentProfile>>() {}.type
        return readList(environmentsFile, type)
    }

    /** 读取所有环境配置（兼容 API）。损坏时返回空列表；请配合 [isCorrupted] 使用。 */
    fun loadEnvironments(): List<EnvironmentProfile> =
        (loadEnvironmentsResult() as? LoadResult.Success)?.data ?: emptyList()

    /** 保存环境配置（原子写；损坏写保护期间拒绝覆盖，返回 false） */
    fun saveEnvironments(environments: List<EnvironmentProfile>, force: Boolean = false): Boolean {
        if (!ensureWritable(environmentsFile, force)) return false
        return try {
            atomicWrite(environmentsFile, SchemaVersions.wrap(GSON.toJson(environments)))
            LOG.info("Saved ${environments.size} environments to config")
            true
        } catch (e: Exception) {
            LOG.error("Failed to save environments config", e)
            false
        }
    }

    /**
     * 获取配置目录路径
     */
    fun getConfigDir(): String = configDir.absolutePath
}
