package com.alianga.idea.deploy.ssh

import com.alianga.idea.deploy.model.ServerConfig
import com.jcraft.jsch.HostKeyRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Base64

/**
 * 1.1.3（docs/1.1.3-预计增强.md 6.6）：SSH 主机指纹信任链。
 *
 * 验收要求的四种路径均有测试：首次主机（ACCEPT_NEW 自动记录）、已信任主机（放行）、
 * 指纹变化（阻断 CHANGED）、STRICT 拒绝未知主机；另覆盖固定指纹与导入 known_hosts。
 *
 * @author 郑明亮
 */
class HostKeyTrustTest {

    @TempDir
    lateinit var dir: File

    private val keyA = bob64("host-key-version-A")
    private val keyB = bob64("host-key-version-B-changed")

    private fun blob(payload: String) = payload.toByteArray(Charsets.US_ASCII)
    private fun bob64(payload: String) = Base64.getDecoder().decode(
        Base64.getEncoder().encodeToString(payload.toByteArray(Charsets.US_ASCII))
    )

    private fun sshConfig(
        mode: ServerConfig.HostKeyCheckMode = ServerConfig.HostKeyCheckMode.ACCEPT_NEW,
        pinned: String = ""
    ) = ServerConfig(id = "s", name = "s", host = "10.0.0.5", user = "u",
        hostKeyCheckMode = mode, hostFingerprint = pinned)

    private fun repo(mode: ServerConfig.HostKeyCheckMode, pinned: String = "") =
        DeployXHostKeyRepository(HostKeyTrustService(File(dir, "trust.json")), sshConfig(mode, pinned))

    @Test
    fun firstHostWithAcceptNewIsAutoTrusted() {
        val r = repo(ServerConfig.HostKeyCheckMode.ACCEPT_NEW)
        assertEquals(HostKeyRepository.OK, r.check("10.0.0.5", blob("host-key-version-A")))
        // 信任库已记录指纹
        val trust = HostKeyTrustService(File(dir, "trust.json"))
        val stored = trust.fingerprintOf("10.0.0.5")
        assertNotNull(stored)
        assertEquals(HostKeyTrustService.sha256Fingerprint(blob("host-key-version-A")), stored!!.fingerprint)
        assertNull(r.rejectionReason)
    }

    @Test
    fun trustedHostWithSameKeyIsAllowed() {
        val trust = HostKeyTrustService(File(dir, "trust.json"))
        trust.trust("10.0.0.5", HostKeyTrustService.sha256Fingerprint(blob("host-key-version-A")), "ssh-ed25519")

        val r = repo(ServerConfig.HostKeyCheckMode.ACCEPT_NEW)
        assertEquals(HostKeyRepository.OK, r.check("10.0.0.5", blob("host-key-version-A")))
    }

    @Test
    fun changedFingerprintIsBlocked() {
        val trust = HostKeyTrustService(File(dir, "trust.json"))
        trust.trust("10.0.0.5", HostKeyTrustService.sha256Fingerprint(blob("host-key-version-A")), "ssh-ed25519")

        val r = repo(ServerConfig.HostKeyCheckMode.ACCEPT_NEW)
        assertEquals(HostKeyRepository.CHANGED, r.check("10.0.0.5", blob("host-key-version-B-changed")))
        assertTrue(r.rejectionReason!!.startsWith("changed"), r.rejectionReason)
    }

    @Test
    fun strictModeRejectsUnknownHost() {
        val r = repo(ServerConfig.HostKeyCheckMode.STRICT)
        assertEquals(HostKeyRepository.NOT_INCLUDED, r.check("10.0.0.5", blob("host-key-version-A")))
        assertTrue(r.rejectionReason!!.startsWith("unknown"), r.rejectionReason)
        // STRICT 模式不得自动写入信任库
        assertTrue(HostKeyTrustService(File(dir, "trust.json")).fingerprintOf("10.0.0.5") == null)
    }

    @Test
    fun strictModeAllowsTrustedHost() {
        val trust = HostKeyTrustService(File(dir, "trust.json"))
        trust.trust("10.0.0.5", HostKeyTrustService.sha256Fingerprint(blob("host-key-version-A")), "ssh-ed25519")
        val r = repo(ServerConfig.HostKeyCheckMode.STRICT)
        assertEquals(HostKeyRepository.OK, r.check("10.0.0.5", blob("host-key-version-A")))
    }

    @Test
    fun pinnedFingerprintHasHighestPriority() {
        val pinnedFp = HostKeyTrustService.sha256Fingerprint(blob("host-key-version-A"))

        // 固定指纹匹配 → 放行（即使信任库为空）
        assertEquals(HostKeyRepository.OK, repo(ServerConfig.HostKeyCheckMode.STRICT, pinnedFp).check("10.0.0.5", blob("host-key-version-A")))

        // 固定指纹不匹配 → 阻断（即使信任库已记录旧指纹）
        val trust = HostKeyTrustService(File(dir, "trust.json"))
        trust.trust("10.0.0.5", pinnedFp, "ssh-ed25519")
        val r = repo(ServerConfig.HostKeyCheckMode.ACCEPT_NEW, pinnedFp)
        assertEquals(HostKeyRepository.CHANGED, r.check("10.0.0.5", blob("host-key-version-B-changed")))
        assertTrue(r.rejectionReason!!.startsWith("pinned-fingerprint-mismatch"), r.rejectionReason)
    }

    @Test
    fun pinnedFingerprintAcceptsCommonFormats() {
        // SHA256:base64 格式
        val fp = HostKeyTrustService.sha256Fingerprint(blob("host-key-version-A"))
        assertEquals(HostKeyRepository.OK, repo(ServerConfig.HostKeyCheckMode.STRICT, fp).check("10.0.0.5", blob("host-key-version-A")))
        // 不带前缀的裸 base64
        val bare = fp.removePrefix("SHA256:")
        assertEquals(HostKeyRepository.OK, repo(ServerConfig.HostKeyCheckMode.STRICT, bare).check("10.0.0.5", blob("host-key-version-A")))
    }

    @Test
    fun noModeStillTrustsAndAllows() {
        val r = repo(ServerConfig.HostKeyCheckMode.NO)
        assertEquals(HostKeyRepository.OK, r.check("10.0.0.5", blob("host-key-version-A")))
        // 兼容模式仍记录指纹（便于后续升级到 ACCEPT_NEW）
        assertNotNull(HostKeyTrustService(File(dir, "trust.json")).fingerprintOf("10.0.0.5"))
    }

    @Test
    fun keyAlgorithmParsedFromBlob() {
        // 构造合法 SSH wire blob：string("ssh-ed25519") + string(payload)
        val name = "ssh-ed25519".toByteArray(Charsets.US_ASCII)
        val payload = "pubkey-material".toByteArray(Charsets.US_ASCII)
        val blob = byteArrayOf(
            (name.size shr 24).toByte(), (name.size shr 16).toByte(), (name.size shr 8).toByte(), name.size.toByte()
        ) + name + byteArrayOf(
            (payload.size shr 24).toByte(), (payload.size shr 16).toByte(), (payload.size shr 8).toByte(), payload.size.toByte()
        ) + payload
        assertEquals("ssh-ed25519", HostKeyTrustService.keyAlgorithmOf(blob))
        assertNull(HostKeyTrustService.keyAlgorithmOf(byteArrayOf(0, 0)))
    }

    @Test
    fun trustStorePersistsAcrossInstances() {
        val file = File(dir, "trust.json")
        HostKeyTrustService(file).trust("host1", "SHA256:abc123", "ssh-rsa")

        val reloaded = HostKeyTrustService(file)
        val entry = reloaded.fingerprintOf("host1")
        assertEquals("SHA256:abc123", entry!!.fingerprint)
        assertEquals("ssh-rsa", entry.algorithm)
    }

    @Test
    fun importsSystemKnownHostsPlainEntries() {
        val knownHosts = File(dir, "known_hosts")
        knownHosts.writeText(
            """
            # comment
            10.0.0.5 ssh-ed25519 ${Base64.getEncoder().encodeToString(blob("host-key-version-A"))}
            10.0.0.6,10.0.0.6-alt ssh-rsa ${Base64.getEncoder().encodeToString(blob("host-key-version-B-changed"))}
            @revoked bad ssh-rsa AAAA
            hashed-host @|1|xxx|yyy|
            """.trimIndent()
        )
        val imported = HostKeyTrustService(File(dir, "trust.json")).importKnownHosts(knownHosts)
        assertEquals(2, imported)
        assertEquals(HostKeyTrustService.sha256Fingerprint(blob("host-key-version-A")), HostKeyTrustService(File(dir, "trust.json")).fingerprintOf("10.0.0.5")!!.fingerprint)
    }

    @Test
    fun fingerprintMatchSupportsHexAndBase64Forms() {
        val blob = blob("host-key-version-A")
        val sha256 = HostKeyTrustService.sha256Fingerprint(blob)
        assertTrue(HostKeyTrustService.fingerprintsMatch(sha256, sha256))
        // 裸 base64 等价
        assertTrue(HostKeyTrustService.fingerprintsMatch(sha256.removePrefix("SHA256:"), sha256))
        // 不同密钥必然不匹配
        assertFalseCompat(HostKeyTrustService.fingerprintsMatch(sha256, HostKeyTrustService.sha256Fingerprint(blob("host-key-version-B-changed"))))
        // MD5 冒号 hex 形式可比较
        val md5 = HostKeyTrustService.md5Fingerprint(blob)
        assertTrue(HostKeyTrustService.fingerprintsMatch(md5, md5))
    }

    private fun assertFalseCompat(actual: Boolean) = org.junit.jupiter.api.Assertions.assertFalse(actual)
}
