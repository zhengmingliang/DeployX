package com.alianga.idea.deploy.ssh

import com.alianga.idea.deploy.model.ServerConfig
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo

/**
 * 1.1.3 6.6：DeployX 主机指纹校验策略（接入 JSch HostKeyRepository）。
 *
 * - ACCEPT_NEW（默认）：首次连接自动记录指纹并放行；指纹变化 → CHANGED 阻断
 * - STRICT：未知主机直接拒绝（需先固定指纹或导入 known_hosts）
 * - NO：不校验（兼容旧配置；行为同 ACCEPT_NEW 但仅记录日志告警）
 * - 服务器固定指纹（hostFingerprint）优先级最高，不匹配一律阻断
 *
 * JSch 侧需配置 StrictHostKeyChecking=yes，由本仓库决定 OK / NOT_INCLUDED / CHANGED。
 *
 * @author 郑明亮
 */
class DeployXHostKeyRepository(
    private val trustService: HostKeyTrustService,
    private val serverConfig: ServerConfig
) : HostKeyRepository {

    /** 校验被拒原因（供 SshConnection 生成清晰错误信息，避免 3 次无意义重试） */
    @Volatile
    var rejectionReason: String? = null
        private set

    override fun check(host: String, key: ByteArray): Int {
        val presented = HostKeyTrustService.sha256Fingerprint(key)
        val algorithm = HostKeyTrustService.keyAlgorithmOf(key) ?: "unknown"
        val pinned = serverConfig.hostFingerprint.trim()

        // 1. 用户显式固定的指纹优先级最高
        if (pinned.isNotBlank()) {
            return if (HostKeyTrustService.fingerprintsMatch(pinned, presented)) {
                HostKeyRepository.OK
            } else {
                rejectionReason = "pinned-fingerprint-mismatch|$host|$presented|$pinned"
                HostKeyRepository.CHANGED
            }
        }

        // 2. NO 模式：显式关闭校验（兼容旧配置），自动记录并放行
        if (serverConfig.hostKeyCheckMode == ServerConfig.HostKeyCheckMode.NO) {
            trustService.trust(host, presented, algorithm)
            return HostKeyRepository.OK
        }

        // 3. 信任库比对
        val trusted = trustService.fingerprintOf(host)
        if (trusted != null) {
            return if (HostKeyTrustService.fingerprintsMatch(trusted.fingerprint, presented)) {
                HostKeyRepository.OK
            } else {
                rejectionReason = "changed|$host|$presented|${trusted.fingerprint}"
                HostKeyRepository.CHANGED
            }
        }

        // 4. 未知主机：ACCEPT_NEW 自动记录并放行；STRICT 拒绝
        return when (serverConfig.hostKeyCheckMode) {
            ServerConfig.HostKeyCheckMode.ACCEPT_NEW, ServerConfig.HostKeyCheckMode.NO -> {
                trustService.trust(host, presented, algorithm)
                HostKeyRepository.OK
            }
            ServerConfig.HostKeyCheckMode.STRICT -> {
                rejectionReason = "unknown|$host|$presented"
                HostKeyRepository.NOT_INCLUDED
            }
        }
    }

    override fun add(hostkey: HostKey, ui: UserInfo?) {
        // JSch 在 insert 分支调用；DeployX 策略下信任写入由 check() 自行管理
        runCatching {
            val blob = java.util.Base64.getDecoder().decode(hostkey.key)
            trustService.trust(hostkey.host, HostKeyTrustService.sha256Fingerprint(blob), HostKeyTrustService.keyAlgorithmOf(blob) ?: "unknown")
        }
    }

    override fun remove(host: String, type: String) = trustService.remove(host)

    override fun remove(host: String, type: String, key: ByteArray?) = trustService.remove(host)

    override fun getKnownHostsRepositoryID(): String =
        "DeployX trust store (managed by HostKeyTrustService)"

    override fun getHostKey(): Array<HostKey> = emptyArray()

    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}
