package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.model.ServerConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * 1.1.3（docs/1.1.3-预计增强.md 3.1）：统一预检服务。
 *
 * 验证本地/纯逻辑检查项与结果协议：本地可读、排除规则、归档格式、
 * 同目标锁、磁盘空间判定、复合命令输出解析。
 * 预检的核心保证：所有远程命令均为只读（test/df/command -v），失败零写操作。
 *
 * @author 郑明亮
 */
class PreflightServiceTest {

    @TempDir
    lateinit var dir: File

    private val service = PreflightService()
    private val localServer = ServerConfig(id = "local", name = "local", host = "localhost", port = 0,
        user = "", type = ServerConfig.ServerType.LOCAL)

    @Test
    fun localReadableCheckReportsMissingPath() {
        File(dir, "a.txt").writeText("x")
        val ok = service.checkLocalReadable(dir.absolutePath, listOf("a.txt"))
        assertEquals(PreflightService.Severity.WARNING, ok.severity)

        val missing = service.checkLocalReadable("/nonexistent/deployx-base", emptyList())
        assertEquals(PreflightService.Severity.ERROR, missing.severity)

        val missingChild = service.checkLocalReadable(dir.absolutePath, listOf("a.txt", "gone.txt"))
        assertEquals(PreflightService.Severity.ERROR, missingChild.severity)
        assertTrue(missingChild.message.contains("gone.txt"))
    }

    @Test
    fun invalidExcludePatternIsWarning() {
        val good = service.checkExcludePatterns(listOf("*.log", "target/"), "/srv/app")
        assertEquals(PreflightService.Severity.WARNING, good.severity)
        // glob 有效 → 无阻断
        assertFalse(good.id == "exclude-patterns" && good.severity == PreflightService.Severity.ERROR)

        val bad = service.checkExcludePatterns(listOf("*.log", "[invalid"), "/srv/app")
        assertEquals(PreflightService.Severity.WARNING, bad.severity)
    }

    @Test
    fun unsupportedArchiveFormatBlocks() {
        val err = service.checkArchiveFormat("/deploy", "app.jar", "/srv/app")
        assertEquals(PreflightService.Severity.ERROR, err.severity)
        assertTrue(err.message.contains("app.jar"))

        val ok = service.checkArchiveFormat("/deploy", "app.tar.gz", "/srv/app")
        assertEquals(PreflightService.Severity.WARNING, ok.severity)

        val skipped = service.checkArchiveFormat(null, null, "/srv/app")
        assertEquals(PreflightService.Severity.WARNING, skipped.severity)
    }

    @Test
    fun sameTargetLockBlocksWhenAcquired() {
        val key = PreflightService.TargetLocks.keyOf("srv", "/srv/app")
        assertFalse(PreflightService.TargetLocks.isAcquired(key))
        assertTrue(PreflightService.TargetLocks.tryAcquire(key))
        // 二次获取失败（互斥）
        assertFalse(PreflightService.TargetLocks.tryAcquire(key))
        assertTrue(PreflightService.TargetLocks.isAcquired(key))
        assertTrue(PreflightService.TargetLocks.isAcquired(PreflightService.TargetLocks.keyOf("srv", "/srv/app")))

        val check = service.checkSameTargetLock("srv", "/srv/app")
        assertEquals(PreflightService.Severity.ERROR, check.severity)
        PreflightService.TargetLocks.release(key)
        assertFalse(PreflightService.TargetLocks.isAcquired(key))
        assertEquals(PreflightService.Severity.WARNING, service.checkSameTargetLock("srv", "/srv/app").severity)
    }

    @Test
    fun diskSpaceCheckJudgesByThreshold() {
        // 需要 100 MB
        val insufficient = service.diskSpaceCheck("t", availKb = 50L * 1024, neededKb = 100L * 1024)
        assertEquals(PreflightService.Severity.ERROR, insufficient.severity)

        val tight = service.diskSpaceCheck("t", availKb = 150L * 1024, neededKb = 100L * 1024)
        assertEquals(PreflightService.Severity.WARNING, tight.severity)

        val ok = service.diskSpaceCheck("t", availKb = 500L * 1024, neededKb = 100L * 1024)
        assertEquals(PreflightService.Severity.WARNING, ok.severity)
    }

    @Test
    fun parseSectionsHandlesLabeledProtocol() {
        val output = """
            @@dir:0
            writable
            @@df:0
            /dev/sda1 10240000 5120000 5120000 50% /
            @@path:0
            /srv/app
            @@tool:tar
            yes
            @@tool:unzip
            no
        """.trimIndent()
        val sections = PreflightService().parseSections(output)
        assertEquals("writable", sections["dir:0"])
        assertEquals("/srv/app", sections["path:0"])
        assertEquals("yes", sections["tool:tar"])
        assertEquals("no", sections["tool:unzip"])
        // df 行的第 4 列为可用 KB
        assertEquals(5120000L, sections["df:0"]?.trim()?.split(Regex("\\s+"))?.getOrNull(3)?.toLongOrNull())
    }

    @Test
    fun estimateLocalSizeSumsFiles() {
        File(dir, "base/sub").mkdirs()
        File(dir, "base/a.txt").writeText("12345")
        File(dir, "base/sub/b.txt").writeText("1234567890")
        val size = service.estimateLocalSize(
            PreflightService.Target(
                localBaseDir = File(dir, "base").absolutePath,
                remoteBaseDir = "/srv",
                relativePaths = listOf("a.txt", "sub")
            )
        )
        assertEquals(15.0, size)
    }

    @Test
    fun localServerPreflightSkipsRemoteChecks() {
        File(dir, "src").mkdirs()
        val result = service.check(
            localServer,
            listOf(PreflightService.Target(localBaseDir = File(dir, "src").absolutePath, remoteBaseDir = "/data"))
        )
        // 本地服务器没有远程连接类错误
        assertFalse(result.blockingErrors.any { it.id == "remote-connect" })
        assertTrue(result.pass)
    }

    @Test
    fun formatFailureListsAllBlockingErrors() {
        File(dir, "empty").mkdirs()
        val bad = service.check(
            localServer,
            listOf(
                PreflightService.Target(localBaseDir = "/nonexistent-src", remoteBaseDir = "/data", unzipDest = "/deploy", firstArchiveName = "app.jar")
            )
        )
        assertFalse(bad.pass)
        assertTrue(bad.blockingErrors.size >= 2)
        val text = PreflightService().formatFailure(bad)
        assertTrue(text.contains("/nonexistent-src"))
        assertTrue(text.contains("app.jar"))
    }
}
