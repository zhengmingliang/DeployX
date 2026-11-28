package com.alianga.idea.deploy.util

import java.util.regex.Pattern

/**
 * 1.1.3 7.2：敏感信息脱敏统一组件。
 *
 * 所有进入 IDE 日志 / UI 日志 / 导出内容的文本统一经过 [redact]：
 * 密码/密钥字段、SSHPASS、Authorization 头、URL 凭据、私钥块、sshpass -p 参数。
 * 正常错误定位信息（路径、退出码、异常类名）保留。
 *
 * @author 郑明亮
 */
object SecretRedactor {

    private const val MASK = "***"

    /**
     * key=value / key: value / key value 形式的敏感字段。
     * key 覆盖：password、passwd、pwd、secret、token、api_key、apikey、access_key、accessKey、auth。
     * 前缀允许下划线/连字符（DB_PASSWORD、auth-token 等），但不匹配 myPassword1 之类嵌在标识符中间的词。
     */
    private val KEY_VALUE: Pattern = Pattern.compile(
        """(?i)(?<![A-Za-z0-9])(password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|auth)(?-i)\b["']?(\s*[:=]\s*|\s+)["']?("[^"]*"|'[^']*'|[^\s"',;&|]+)"""
    )

    /** SSHPASS 环境变量赋值（export SSHPASS=xxx / SSHPASS=xxx） */
    private val SSHPASS: Pattern = Pattern.compile("""(?i)\b(export\s+)?SSHPASS\s*=\s*("[^"]*"|'[^']*'|\S+)""")

    /** sshpass -p 参数（明文密码直传） */
    private val SSHPASS_P: Pattern = Pattern.compile("""(?i)(sshpass\s+-[a-z]*p\s*)("[^"]*"|'[^']*'|\S+)""")

    /** Authorization 头（Bearer/Basic/Digest + 凭据） */
    private val AUTHORIZATION: Pattern = Pattern.compile("""(?i)\b(authorization)\b(\s*[=:]\s*|\s+)("?)(bearer|basic|digest|token)\s+[^\s"',;&|]+""")

    /** URL 凭据：scheme://user:password@host → scheme://user:***@host */
    private val URL_CREDENTIALS: Pattern = Pattern.compile(
        """(?i)\b(https?|ssh|sftp|ftp|rsync)://([^\s@/:"']+):([^\s@/]+)@"""
    )

    /** PEM 私钥块（BEGIN … PRIVATE KEY … 到 END 的多行内容） */
    private val PRIVATE_KEY_BLOCK: Pattern = Pattern.compile(
        """(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.+?-----END [A-Z ]*PRIVATE KEY-----""",
        Pattern.DOTALL
    )

    /**
     * 脱敏输入文本（多行安全；幂等：已脱敏内容再次脱敏结果不变）。
     */
    fun redact(text: String?): String? {
        if (text.isNullOrEmpty()) return text
        var out = text
        out = PRIVATE_KEY_BLOCK.matcher(out).replaceAll("-----PRIVATE-KEY-REDACTED-----")
        out = KEY_VALUE.matcher(out).replaceAll("\$1\$2$MASK")
        out = SSHPASS.matcher(out).replaceAll("\$1SSHPASS=$MASK")
        out = SSHPASS_P.matcher(out).replaceAll("\$1$MASK")
        out = AUTHORIZATION.matcher(out).replaceAll("\$1\$2\$3\$4 $MASK")
        out = URL_CREDENTIALS.matcher(out).replaceAll("\$1://\$2:$MASK@")
        return out
    }
}
