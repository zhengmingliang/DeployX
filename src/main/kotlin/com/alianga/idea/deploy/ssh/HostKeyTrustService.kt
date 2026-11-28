package com.alianga.idea.deploy.ssh

import com.alianga.idea.deploy.config.ConfigManager
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 1.1.3（docs/1.1.3-预计增强.md 6.6）：SSH 主机指纹信任链。
 *
 * 持久化「主机 → 指纹」信任库（~/.deploy-x/ssh_known_hosts.json）：
 * - ACCEPT_NEW：首次连接自动记录，之后指纹变化必须阻断
 * - STRICT：仅信任库/固定指纹中的主机
 * - NO：不校验（显式 opt-in）
 *
 * 支持导入系统 known_hosts（非 hash 条目），便于把用户已信任的主机带进来。
 *
 * @author 郑明亮
 */
class HostKeyTrustService internal constructor(private val storeFile: File) {

    companion object {
        private val LOG = Logger.getInstance(HostKeyTrustService::class.java)
        private val GSON: Gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

        @Volatile
        private var instance: HostKeyTrustService? = null

        /** IDE 单例：信任库存放在 DeployX 配置目录 */
        fun getInstance(): HostKeyTrustService {
            return instance ?: synchronized(this) {
                instance ?: run {
                    val dir = runCatching { File(ConfigManager.getInstance().getConfigDir()) }
                        .getOrDefault(File(System.getProperty("user.home"), ".deploy-x"))
                    HostKeyTrustService(File(dir, "ssh_known_hosts.json")).also { instance = it }
                }
            }
        }

        /** SHA-256 指纹（OpenSSH 风格 "SHA256:base64(nopad)"），用于展示与固定 */
        fun sha256Fingerprint(blob: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(blob)
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
        }

        /** MD5 指纹（冒号分隔 hex，老版 known_hosts 风格），用于展示 */
        fun md5Fingerprint(blob: ByteArray): String {
            val digest = MessageDigest.getInstance("MD5").digest(blob)
            return digest.joinToString(":") { "%02x".format(it) }
        }

        /**
         * 指纹比对：接受 SHA256:base64、SHA-256 hex、MD5 冒号 hex 等常见格式。
         * 两侧统一归一化后按字节比较，格式不识别时退化为字符串比较。
         */
        fun fingerprintsMatch(pinned: String, presented: String): Boolean {
            val a = fingerprintBytes(pinned) ?: return normalizeText(pinned) == normalizeText(presented)
            val b = fingerprintBytes(presented) ?: return false
            return a.contentEquals(b)
        }

        private fun normalizeText(v: String): String =
            v.trim().removePrefix("SHA256:").removePrefix("sha256:").replace(":", "").lowercase()

        private fun fingerprintBytes(value: String): ByteArray? {
            val trimmed = value.trim()
            if (trimmed.startsWith("SHA256:", true) || trimmed.startsWith("sha256:", true)) {
                val b64 = trimmed.substringAfter(":").trim()
                return runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
            }
            val hex = trimmed.replace(":", "")
            if (hex.matches(Regex("[0-9a-fA-F]{32}")) || hex.matches(Regex("[0-9a-fA-F]{64}"))) {
                return runCatching { hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }.getOrNull()
            }
            return runCatching { Base64.getDecoder().decode(trimmed) }.getOrNull()
        }

        /** 解析主机密钥 blob 中的算法名（SSH wire 格式首字段 string） */
        fun keyAlgorithmOf(blob: ByteArray): String? {
            if (blob.size < 4) return null
            val len = ((blob[0].toInt() and 0xff) shl 24) or
                ((blob[1].toInt() and 0xff) shl 16) or
                ((blob[2].toInt() and 0xff) shl 8) or
                (blob[3].toInt() and 0xff)
            if (len <= 0 || 4 + len > blob.size) return null
            return String(blob, 4, len, Charsets.US_ASCII)
        }
    }

    /** 信任库条目 */
    data class TrustedHost(
        @SerializedName("fingerprint") val fingerprint: String,
        @SerializedName("algorithm") val algorithm: String = "",
        @SerializedName("added_at") val addedAt: Long = 0
    )

    private data class Store(@SerializedName("hosts") val hosts: MutableMap<String, TrustedHost> = mutableMapOf())

    private val lock = ReentrantLock()
    private var cache: Store? = null

    private fun load(): Store {
        cache?.let { return it }
        val store = try {
            if (storeFile.exists()) {
                GSON.fromJson(storeFile.readText(), Store::class.java) ?: Store()
            } else {
                Store()
            }
        } catch (e: Exception) {
            LOG.warn("Failed to load host-key trust store ${storeFile.absolutePath}; starting with empty store", e)
            Store()
        }
        cache = store
        return store
    }

    private fun persist(store: Store) {
        runCatching {
            storeFile.parentFile?.mkdirs()
            storeFile.writeText(GSON.toJson(store))
        }.onFailure { LOG.warn("Failed to persist host-key trust store", it) }
    }

    /** 查询主机（host，JSch check 回调不含端口）的已信任指纹 */
    fun fingerprintOf(host: String): TrustedHost? = lock.withLock { load().hosts[host] }

    /** 记录/覆盖主机指纹 */
    fun trust(host: String, fingerprint: String, algorithm: String) = lock.withLock {
        val store = load()
        val previous = store.hosts[host]
        if (previous?.fingerprint != fingerprint) {
            store.hosts[host] = TrustedHost(fingerprint, algorithm, System.currentTimeMillis())
            persist(store)
        }
    }

    /** 移除主机信任（指纹变化后用户确认新指纹或删除服务器时使用） */
    fun remove(host: String) = lock.withLock {
        val store = load()
        if (store.hosts.remove(host) != null) persist(store)
    }

    /** 全部已信任主机（用于诊断展示） */
    fun allTrustedHosts(): Map<String, TrustedHost> = lock.withLock { load().hosts.toMap() }

    /**
     * 导入系统 known_hosts（非 hash、非 @revoked 条目）：`host keytype base64key`。
     * 仅记录指纹，不覆盖已信任主机。
     * @return 导入的主机数
     */
    fun importKnownHosts(knownHostsFile: File): Int {
        if (!knownHostsFile.exists()) return 0
        var imported = 0
        lock.withLock {
            val store = load()
            knownHostsFile.readLines().forEach { raw ->
                val line = raw.trim()
                if (line.isBlank() || line.startsWith("#") || line.startsWith("@")) return@forEach
                val parts = line.split(Regex("\\s+"))
                if (parts.size < 3) return@forEach
                val host = parts[0].split(",").first().trim()
                val blob = runCatching { Base64.getDecoder().decode(parts[2]) }.getOrNull() ?: return@forEach
                val fp = sha256Fingerprint(blob)
                if (host.isNotBlank() && store.hosts[host] == null) {
                    store.hosts[host] = TrustedHost(fp, parts[1], System.currentTimeMillis())
                    imported++
                }
            }
            if (imported > 0) persist(store)
        }
        return imported
    }
}
