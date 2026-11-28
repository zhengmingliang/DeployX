package com.alianga.idea.deploy.service

/**
 * 1.1.3（docs/1.1.3-预计增强.md 6.3）：传输错误码。
 *
 * 重试决策基于错误分类而非 UI 语言文本：结构化信号（退出码、异常类名）优先，
 * 错误文本仅做兜底（同时匹配中英文，保证重试决策不依赖 UI 语言）。
 *
 * @author 郑明亮
 */
enum class TransferErrorKind {
    /** 认证失败（用户名/密码/密钥被拒）—— 不可重试 */
    AUTH,

    /** 文件系统权限不足 —— 不可重试 */
    PERMISSION,

    /** 路径/文件不存在 —— 不可重试 */
    NOT_FOUND,

    /** 磁盘空间不足 —— 不可重试 */
    DISK_FULL,

    /** 超时 —— 可重试（网络类） */
    TIMEOUT,

    /** 网络中断/连接失败 —— 可重试 */
    NETWORK,

    /** 用户取消 —— 不可重试 */
    CANCELLED,

    /** 未识别 —— 不可重试（保守策略，避免非幂等操作被自动重放） */
    UNKNOWN;

    /** 只有网络类错误允许自动重试（且操作需幂等） */
    val retriable: Boolean
        get() = this == NETWORK || this == TIMEOUT

    companion object {

        /**
         * 分类：结构化信号优先，错误文本兜底（中英文）。
         *
         * @param exitCode 远程命令/rsync 退出码（如 rsync 12=网络, 255=SSH, 11=磁盘满）
         * @param exceptionClass 异常类名（SocketTimeoutException / JSchException / SftpException ...）
         * @param errorText 错误文本（兜底；不依赖 UI 语言，中英文关键词同时匹配）
         */
        fun classify(
            exitCode: Int? = null,
            exceptionClass: String? = null,
            errorText: String? = null
        ): TransferErrorKind {
            // 1. 退出码（结构化，最可靠）
            if (exitCode != null) {
                return when (exitCode) {
                    12, 23, 24, 255 -> NETWORK           // rsync 12/23/24 部分传输, 255 SSH 断连
                    11 -> DISK_FULL                       // rsync 11: 磁盘空间不足
                    3 -> NOT_FOUND                        // rsync 3: 输入/输出文件选择错误
                    2 -> UNKNOWN                          // rsync 2: 协议不匹配
                    else -> UNKNOWN
                }
            }

            // 2. 异常类名（结构化）
            when (exceptionClass) {
                "SocketTimeoutException", "SocketConnectException" -> return TIMEOUT
                "DeployCancelledException" -> return CANCELLED
            }

            // 3. 错误文本兜底（中英文）
            val text = errorText ?: return UNKNOWN
            val lower = text.lowercase()

            // 取消优先（中文"终止/已取消/中止"、英文 cancelled/aborted）
            if (lower.contains("cancel") || lower.contains("abort") ||
                text.contains("终止") || text.contains("已取消") || text.contains("中止")
            ) return CANCELLED

            // 认证失败（ssh Permission denied / JSch Auth fail / auth cancel）
            if (lower.contains("auth fail") || lower.contains("auth cancel") ||
                lower.contains("authentication") ||
                text.contains("认证失败")
            ) return AUTH

            // 磁盘满
            if (lower.contains("no space left") || lower.contains("disk quota") ||
                lower.contains("device full") ||
                text.contains("磁盘空间不足") || text.contains("没有剩余空间")
            ) return DISK_FULL

            // 路径不存在
            if (lower.contains("no such file") || lower.contains("not found") ||
                lower.contains("does not exist") ||
                text.contains("不存在") || text.contains("找不到")
            ) return NOT_FOUND

            // 超时（socket/connect/read timeout）
            if (lower.contains("timeout") || lower.contains("timed out") ||
                text.contains("超时")
            ) return TIMEOUT

            // 网络断连（connection reset/refused/broken pipe/session disconnected）
            if (lower.contains("connection") && (lower.contains("reset") || lower.contains("refused") ||
                        lower.contains("closed") || lower.contains("lost") || lower.contains("disconnect")) ||
                lower.contains("broken pipe") || lower.contains("session is down") ||
                lower.contains("socket is not established") || lower.contains("channel is not opened") ||
                text.contains("连接") && (text.contains("重置") || text.contains("断开") || text.contains("被拒"))
            ) return NETWORK

            return UNKNOWN
        }

        /** 便捷判断：给定文本/退出码是否可自动重试 */
        fun isRetriable(exitCode: Int? = null, exceptionClass: String? = null, errorText: String? = null): Boolean =
            classify(exitCode, exceptionClass, errorText).retriable
    }
}
