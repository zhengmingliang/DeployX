package com.alianga.idea.deploy.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipFile

/**
 * 1.1.3（docs/1.1.3-预计增强.md 7.4）：一键诊断包。
 *
 * 验收：ZIP 可独立阅读、包含清单文件；敏感信息（密码/私钥/token）不出现；
 * 用户可预览文件清单。
 *
 * @author 郑明亮
 */
class DiagnosticBundleTest {

    @TempDir
    lateinit var dir: File

    @Test
    fun zipContainsManifestFilesAndIsReadable() {
        val service = DiagnosticBundleService()
        // 单元测试无 IDE 服务：用清单同构的合成内容验证 ZIP 写读与清单预览
        val parts = LinkedHashMap<String, String>()
        DiagnosticBundleService.collectManifest().forEach { parts[it] = "synthetic content for $it" }
        // 清单预览与实际文件一致
        assertEquals(DiagnosticBundleService.collectManifest(), parts.keys.toList())

        val zip = File(dir, "diag.zip")
        val manifest = service.writeZip(zip, parts)
        assertEquals(DiagnosticBundleService.collectManifest(), manifest)
        assertTrue(zip.length() > 0)

        ZipFile(zip).use { zf ->
            DiagnosticBundleService.collectManifest().forEach { name ->
                val entry = zf.getEntry(name)
                assertTrue(entry != null, "缺少 $name")
                val text = zf.getInputStream(entry).readBytes().toString(Charsets.UTF_8)
                assertTrue(text.isNotBlank(), "$name 不应为空")
            }
        }
    }

    @Test
    fun infoSectionCarriesVersionsAndTransferMode() {
        val service = DiagnosticBundleService()
        val info = service.buildInfoSection(
            DiagnosticBundleService.DiagnosticInfo(
                pluginVersion = "1.1.3", ideBuild = "IU-263.1", os = "Linux 6.14", java = "17",
                transferMode = "AUTO", rsyncAvailable = true, sshpassAvailable = true,
                serverCount = 2, hostKeyModes = mapOf("ACCEPT_NEW" to 1, "STRICT" to 1)
            )
        )
        assertTrue(info.contains("DeployX version: 1.1.3"))
        assertTrue(info.contains("IDE build: IU-263.1"))
        assertTrue(info.contains("OS: Linux 6.14"))
        assertTrue(info.contains("Java: 17"))
        assertTrue(info.contains("Transfer mode: AUTO"))
        assertTrue(info.contains("Host key check modes: {ACCEPT_NEW=1, STRICT=1}"))
    }

    @Test
    fun secretsNeverAppearInBundle() {
        // 诊断包所有文本统一经 SecretRedactor 脱敏（含 mappings 中的前后置命令）
        val service = DiagnosticBundleService()
        val raw = linkedMapOf(
            "servers-structure.json" to """{"id":"s1","password":"SuperSecret9","pre_command":"curl -H 'token: abc123def' http://x"}""",
            "mappings-structure.json" to """{"name":"m1","post_command":"export SSHPASS=hunter2"}"""
        )
        val redacted = LinkedHashMap<String, String>()
        raw.forEach { (k, v) -> redacted[k] = service.redact(v) }
        val all = redacted.values.joinToString("\n")
        assertFalse(all.contains("SuperSecret9"), "发现未脱敏的密码")
        assertFalse(all.contains("abc123def"), "发现未脱敏的 token")
        assertFalse(all.contains("hunter2"), "发现未脱敏的 SSHPASS")
        assertTrue(all.contains("***"))
    }

    @Test
    fun recentRunsSectionIsBounded() {
        // RunEventLogger 分卷上限（5×10MB）与 MAX_RUN_EVENTS=500 共同保证诊断包体积有界
        assertTrue(RunEventLogger.DEFAULT_MAX_FILES * RunEventLogger.DEFAULT_MAX_FILE_BYTES <= 60L * 1024 * 1024)
        assertTrue(DiagnosticBundleService.collectManifest().contains("recent-runs.jsonl"))
    }
}
