package com.alianga.idea.deploy.model

import com.google.gson.annotations.SerializedName

/**
 * 服务器配置
 */
data class ServerConfig(
    @SerializedName("id")
    val id: String,

    @SerializedName("name")
    val name: String,

    @SerializedName("host")
    val host: String,

    @SerializedName("port")
    val port: Int = 22,

    @SerializedName("user")
    val user: String,

    @SerializedName("auth_type")
    val authType: AuthType = AuthType.PASSWORD,

    @SerializedName("password")
    val password: String = "",

    @SerializedName("key_file")
    val keyFile: String = "",

    @SerializedName("is_default")
    val isDefault: Boolean = false,

    @SerializedName("group")
    val group: String = "",

    @SerializedName("tags")
    val tags: List<String> = emptyList(),

    /**
     * 服务器类型：SSH（远程）或 LOCAL（本地目录，用于投产增量文件更新等场景）。
     * 兼容旧配置：缺失时默认为 SSH。
     */
    @SerializedName("type")
    val type: ServerType = ServerType.SSH,

    /**
     * 1.1.3 6.6：主机指纹校验模式。
     * - ACCEPT_NEW（默认）：首次连接自动记录指纹，指纹变化后必须阻断
     * - STRICT：仅信任已固定指纹 / 信任库中的主机
     * - NO：不校验（兼容旧配置，仅限显式 opt-in）
     */
    @SerializedName("host_key_check_mode")
    val hostKeyCheckMode: HostKeyCheckMode = HostKeyCheckMode.ACCEPT_NEW,

    /** 1.1.3 6.6：固定主机指纹（SHA-256，形如 SHA256:... 或裸 base64/hex）；留空则使用信任库 */
    @SerializedName("host_fingerprint")
    val hostFingerprint: String = "",

    /**
     * 1.1.3 8.4：SSH 跳板（OpenSSH ProxyJump 语义，如 user@jump-host:2222）。
     * 仅 rsync（系统 OpenSSH）路径支持；JSch 路径不支持（见 README 能力矩阵）。
     */
    @SerializedName("proxy_jump") val proxyJump: String = ""
) {
    /**
     * 服务器类型。
     * - [ServerType.SSH]：远程服务器，通过 SSH/rsync/SFTP 传输。
     * - [ServerType.LOCAL]：本地目录，直接本地文件拷贝（无需 SSH），用于投产增量文件更新场景。
     */
    enum class ServerType(val value: String) {
        @SerializedName("ssh")
        SSH("ssh"),

        @SerializedName("local")
        LOCAL("local");

        companion object {
            fun fromValue(value: String): ServerType =
                entries.firstOrNull { it.value == value } ?: SSH
        }
    }

    enum class AuthType(val value: String) {
        @SerializedName("password")
        PASSWORD("password"),

        @SerializedName("key")
        KEY("key");

        companion object {
            fun fromValue(value: String): AuthType =
                entries.firstOrNull { it.value == value } ?: PASSWORD
        }
    }

    /**
     * 1.1.3 6.6：主机指纹校验模式（JSch 与 rsync 共用同一策略）。
     */
    enum class HostKeyCheckMode(val value: String) {
        /** 首次自动信任并记录指纹，之后指纹变化必须阻断（OpenSSH accept-new 语义） */
        @SerializedName("accept_new")
        ACCEPT_NEW("accept_new"),

        /** 严格校验：仅接受已固定指纹 / 信任库中的主机 */
        @SerializedName("strict")
        STRICT("strict"),

        /** 不校验（兼容旧行为，需显式配置；日志与预检将提示风险） */
        @SerializedName("no")
        NO("no");

        companion object {
            fun fromValue(value: String): HostKeyCheckMode =
                entries.firstOrNull { it.value == value } ?: ACCEPT_NEW
        }
    }

    /** 是否为本地服务器（无需 SSH） */
    val isLocal: Boolean
        get() = type == ServerType.LOCAL

    /**
     * 展示地址：SSH 类型显示 user@host:port；LOCAL 类型显示 [local] 标记，便于在列表/日志中区分。
     */
    val displayAddress: String
        get() = if (isLocal) "[local] $name" else "$user@$host:$port"
}
