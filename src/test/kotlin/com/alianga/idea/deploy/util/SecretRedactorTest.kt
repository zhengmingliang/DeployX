package com.alianga.idea.deploy.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 1.1.3（docs/1.1.3-预计增强.md 7.2）：敏感信息脱敏回归测试。
 *
 * 验收：预定义敏感样本（密码、私钥、SSHPASS、认证头、URL 凭据）在输出中不再出现；
 * 正常错误定位信息（路径、退出码、指纹等）保留。
 *
 * @author 郑明亮
 */
class SecretRedactorTest {

    @Test
    fun keyValueSecretsAreMasked() {
        val input = "systemctl stop app --password=SuperSecret123 && echo done"
        val out = SecretRedactor.redact(input)!!
        assertFalse(out.contains("SuperSecret123"), out)
        assertTrue(out.contains("--password=***"), out)
        // 保留正常定位信息
        assertTrue(out.contains("systemctl stop app"))
        assertTrue(out.contains("echo done"))
    }

    @Test
    fun multipleKeyStylesAreMasked() {
        val input = """
            export DB_PASSWORD='p@ss w0rd'
            token: abc123def
            API_KEY "secret-key-42"
            secret=value9
        """.trimIndent()
        val out = SecretRedactor.redact(input)!!
        assertFalse(out.contains("p@ss w0rd"))
        assertFalse(out.contains("abc123def"))
        assertFalse(out.contains("secret-key-42"))
        assertFalse(out.contains("value9"))
        // 键名保留，便于定位
        assertTrue(out.contains("DB_PASSWORD=***"))
        assertTrue(out.contains("token: ***"))
        assertTrue(out.contains("API_KEY ***"))
        assertTrue(out.contains("secret=***"))
    }

    @Test
    fun sshpassEnvAndFlagAreMasked() {
        val input = "sshpass -p 'my-plain-pass' rsync -a ./src host:/dst && export SSHPASS=hunter2"
        val out = SecretRedactor.redact(input)!!
        assertFalse(out.contains("my-plain-pass"), out)
        assertFalse(out.contains("hunter2"), out)
        assertTrue(out.contains("sshpass -p ***"), out)
        assertTrue(out.contains("SSHPASS=***"), out)
    }

    @Test
    fun authorizationHeaderIsMasked() {
        val out = SecretRedactor.redact("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig")!!
        assertFalse(out.contains("eyJhbGciOiJIUzI1NiJ9"), out)
        assertTrue(out.contains("Authorization: Bearer ***"))
    }

    @Test
    fun urlCredentialsAreMasked() {
        val input = "cloning https://deploy-user:S3cretPass@example.com/repo.git and ssh://root:Hunter2@10.0.0.5:22/x"
        val out = SecretRedactor.redact(input)!!
        assertFalse(out.contains("S3cretPass"), out)
        assertFalse(out.contains("Hunter2"), out)
        assertTrue(out.contains("https://deploy-user:***@example.com/repo.git"), out)
        assertTrue(out.contains("ssh://root:***@10.0.0.5:22/x"), out)
        // 用户名与主机保留，便于定位
        assertTrue(out.contains("deploy-user"))
        assertTrue(out.contains("root"))
    }

    @Test
    fun privateKeyBlockIsRedacted() {
        val input = """
            -----BEGIN OPENSSH PRIVATE KEY-----
            b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZW
            QyNTUxOQAAACBzdXBlcnNlY3JldGtleW1hdGVyaWFsZXhhbXBsZXN0dWZmAAAAAg==
            -----END OPENSSH PRIVATE KEY-----
        """.trimIndent()
        val out = SecretRedactor.redact(input)!!
        assertFalse(out.contains("b3BlbnNzaC1rZXktdjE"), out)
        assertTrue(out.contains("-----PRIVATE-KEY-REDACTED-----"), out)
    }

    @Test
    fun normalDiagnosticsArePreserved() {
        val input = "exit code 1: /srv/app not found; host fingerprint SHA256:AbCdEf123456/xyz"
        assertEquals(input, SecretRedactor.redact(input))
    }

    @Test
    fun jsonQuotedKeysAreMasked() {
        // 1.1.3 7.4：诊断包内的 JSON 键值对（"password":"..."）也必须脱敏
        val input = """{"id":"s1","password":"SuperSecret9","pre_command":"curl -H 'token: abc123def' x"}"""
        val out = SecretRedactor.redact(input)!!
        assertFalse(out.contains("SuperSecret9"), out)
        assertFalse(out.contains("abc123def"), out)
        assertTrue(out.contains("***"))
        // 正常 JSON 字段名（id/pre_command）保留
        assertTrue(out.contains("\"id\":\"s1\""))
    }

    @Test
    fun nullAndEmptyPassThrough() {
        assertNull(SecretRedactor.redact(null))
        assertEquals("", SecretRedactor.redact(""))
    }

    @Test
    fun redactionIsIdempotent() {
        val input = "password=hunter2 SSHPASS=hunter2 https://u:p@h/x"
        val once = SecretRedactor.redact(input)!!
        val twice = SecretRedactor.redact(once)!!
        assertEquals(once, twice)
    }
}
