package com.alianga.idea.deploy.service

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * P0-3 回归测试：pruneOldBackups 必须按真实时间戳排序后保留最新 keep 份，
 * 而不是假设 find 输出已按时间排序（实际取决于文件系统遍历顺序）。
 */
class BackupPruneTest {

    @Test
    fun keepsNewestBackupsRegardlessOfFindOutputOrder() {
        // 模拟文件系统按 inode 顺序返回（时间戳乱序）：最新一条排在最后
        val output = """
            1700000000.0000000000	/app/bak/app_bak_20231114_old.tar.gz
            1700000100.0000000000	/app/bak/app_bak_20231114_mid.tar.gz
            1700000200.0000000000	/app/bak/app_bak_20231114_new.tar.gz
        """.trimIndent()

        val stale = BackupService.selectStaleBackups(output, keep = 1)

        // 保留最新的 1 份，删除其余两份（旧的在前：按时间从旧到新返回待删除列表）
        assertEquals(
            listOf("/app/bak/app_bak_20231114_mid.tar.gz", "/app/bak/app_bak_20231114_old.tar.gz"),
            stale
        )
        // 关键断言：最新的备份绝不能出现在删除列表里
        assertFalse(stale.any { it.endsWith("_new.tar.gz") }, "最新备份绝不能被误删")
    }

    @Test
    fun dropsOldestBeyondKeepCount() {
        val output = """
            1700000005.0000000000	/bak/p_bak_e.tar.gz
            1700000001.0000000000	/bak/p_bak_a.tar.gz
            1700000004.0000000000	/bak/p_bak_d.tar.gz
            1700000002.0000000000	/bak/p_bak_b.tar.gz
            1700000003.0000000000	/bak/p_bak_c.tar.gz
        """.trimIndent()

        val stale = BackupService.selectStaleBackups(output, keep = 2)

        // 保留最新的两份 e(05)/d(04)；删除 a/b/c（按时间从新到旧返回，与删除顺序无关紧要）
        assertEquals(
            setOf("/bak/p_bak_a.tar.gz", "/bak/p_bak_b.tar.gz", "/bak/p_bak_c.tar.gz"),
            stale.toSet()
        )
        assertFalse(stale.any { it.endsWith("_d.tar.gz") || it.endsWith("_e.tar.gz") },
            "最新的两份备份必须保留")
    }

    @Test
    fun keepsEverythingWhenUnderLimit() {
        val output = """
            1700000001.0000000000	/bak/p_bak_a.tar.gz
            1700000002.0000000000	/bak/p_bak_b.tar.gz
        """.trimIndent()

        assertTrue(BackupService.selectStaleBackups(output, keep = 5).isEmpty())
    }

    @Test
    fun unparseableOutputIsIgnoredRatherThanDeleted() {
        // BusyBox find 不支持 -printf：输出里没有可解析的 "时间戳<TAB>路径" 行
        val output = """
            find: unknown option -printf
            /bak/p_bak_a.tar.gz
        """.trimIndent()

        assertTrue(BackupService.selectStaleBackups(output, keep = 1).isEmpty(),
            "解析失败时必须放弃清理，绝不能凭空挑文件删除")
    }

    @Test
    fun pathsWithSpacesArePreserved() {
        val output = """
            1700000001.0000000000	/bak/my app_bak_2024 part 1.tar.gz
            1700000002.0000000000	/bak/my app_bak_2024 part 2.tar.gz
        """.trimIndent()

        val stale = BackupService.selectStaleBackups(output, keep = 1)
        assertEquals(listOf("/bak/my app_bak_2024 part 1.tar.gz"), stale)
    }

    @Test
    fun emptyOutputYieldsNoDeletions() {
        assertTrue(BackupService.selectStaleBackups("", keep = 1).isEmpty())
    }

    /** P1-7：批量存在性探测命令组装 */
    @Test
    fun existenceCheckCommandQuotesPathsAndGuardsInjection() {
        val cmd = BackupService.buildExistenceCheckCommand(
            "/opt/app", listOf("lib/a.jar", "my dir/b.conf", "x'; rm -rf /; 'y")
        )
        assertNotNull(cmd)
        // 基础形态：cd 到 baseDir + for 循环逐个 [ -e ]
        assertTrue(cmd!!.startsWith("cd '/opt/app' 2>/dev/null && for f in "))
        // 每个候选都被单引号包裹（防注入/空格破坏）
        assertTrue(cmd.contains("'lib/a.jar'"))
        assertTrue(cmd.contains("'my dir/b.conf'"))
        assertTrue(cmd.contains("'x'\\''; rm -rf /; '\\''y'"))
    }

    @Test
    fun existenceCheckCommandNullForEmptyCandidates() {
        assertNull(BackupService.buildExistenceCheckCommand("/opt/app", emptyList()))
    }

    /** P1-7：批量探测结果解析——仅保留候选集合内的行 */
    @Test
    fun parseExistingPathsFiltersToKnownCandidates() {
        val candidates = listOf("lib/a.jar", "conf/app.properties")
        val result = BackupService.parseExistingPaths(
            com.alianga.idea.deploy.ssh.SshConnection.CommandResult(
                success = true,
                output = "lib/a.jar\nconf/app.properties\ngone/missing.jar\n",
                error = "",
                exitCode = 0
            ),
            candidates
        )
        assertEquals(listOf("lib/a.jar", "conf/app.properties"), result)
    }

    @Test
    fun parseExistingPathsEmptyOnFailure() {
        val result = BackupService.parseExistingPaths(
            com.alianga.idea.deploy.ssh.SshConnection.CommandResult(
                success = false, output = "whatever", error = "cd failed", exitCode = 1
            ),
            listOf("lib/a.jar")
        )
        assertTrue(result.isEmpty())
    }
}
