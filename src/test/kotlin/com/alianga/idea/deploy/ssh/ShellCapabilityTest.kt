package com.alianga.idea.deploy.ssh

import com.alianga.idea.deploy.model.ServerConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * 1.1.3（docs/1.1.3-预计增强.md 8.4）：能力矩阵与参数解析。
 *
 * 验证：无 bash 远端的 sh 回退、引号词法解析对含空格参数（2.5 已覆盖 rsync 侧，
 * 此处验证含空格路径在参数列表模式下不被破坏）、ProxyJump 传递。
 *
 * @author 郑明亮
 */
class ShellCapabilityTest {

    @Test
    fun shellCommandFallsBackToShWhenNoBash() {
        val conn = SshConnection(ServerConfig(id = "s", name = "s", host = "10.0.0.5", user = "u"))
        // 未探测：默认 bash -l -c（历史行为）
        assertEquals("bash -l -c 'echo hi'", conn.shellCommandFor("echo hi"))
        // 探测为无 bash → sh -c（BusyBox/精简容器）
        val field = SshConnection::class.java.getDeclaredField("remoteHasBash")
        field.isAccessible = true
        field.set(conn, false)
        assertEquals("sh -c 'echo hi'", conn.shellCommandFor("echo hi"))
        // 探测为有 bash → bash -l -c
        field.set(conn, true)
        assertEquals("bash -l -c 'echo hi'", conn.shellCommandFor("echo hi"))
    }

    @Test
    fun shellCommandEscapesSingleQuotesConsistently() {
        val conn = SshConnection(ServerConfig(id = "s", name = "s", host = "10.0.0.5", user = "u"))
        val escaped = "echo 'it'\\''s'".let { "echo 'it'\\''s'" }
        val cmd = conn.shellCommandFor(escaped)
        // bash 与 sh 两种包装都保留同样的转义内容
        assertTrue(cmd.startsWith("bash -l -c '"))
        assertTrue(cmd.contains("it'\\''s"))
        val field = SshConnection::class.java.getDeclaredField("remoteHasBash")
        field.isAccessible = true
        field.set(conn, false)
        assertTrue(conn.shellCommandFor(escaped).startsWith("sh -c '"))
    }

    @Test
    fun lexerHandlesSpacesInPathsForLocalCommands() {
        // 2.5 引号词法解析（rsync 参数列表模式）：含空格路径/排除规则不被空白拆分破坏
        val parsed = RsyncArgumentsBuilder.parseUserOptions("""--exclude='my app/*.log' --rsh="ssh -p 22" -a""")
        assertEquals(listOf("--exclude=my app/*.log", "--rsh=ssh -p 22", "-a"), parsed)
    }

    @Test
    fun proxyJumpFieldRoundTripsThroughGson() {
        val gson = com.google.gson.GsonBuilder().create()
        val server = ServerConfig(id = "s", name = "s", host = "10.0.0.5", user = "u", proxyJump = "jump@10.0.0.9:2222")
        val json = gson.toJson(server)
        assertTrue(json.contains("\"proxy_jump\":\"jump@10.0.0.9:2222\""))
        assertEquals("jump@10.0.0.9:2222", gson.fromJson(json, ServerConfig::class.java).proxyJump)
        // 旧 JSON 缺字段 → 空串（生产路径：NullSafeModels + ServerConfigDeserializer，均做缺失兜底）
        val prodGson = com.alianga.idea.deploy.model.NullSafeModels.builder()
            .registerTypeAdapter(ServerConfig::class.java, com.alianga.idea.deploy.model.ServerConfigDeserializer)
            .create()
        assertEquals("", prodGson.fromJson("""{"id":"x"}""", ServerConfig::class.java).proxyJump)
    }
}
