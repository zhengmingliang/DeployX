package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.model.HistoryRecord
import com.alianga.idea.deploy.model.HistoryRecord.OperationStatus
import com.alianga.idea.deploy.model.HistoryRecord.OperationType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 1.1.3（docs/1.1.3-预计增强.md 2.4）：回滚终态与归档清单一致性。
 *
 * 验收：zip/tar.gz/tgz/tar.bz2/tar.xz/tar 六种格式的列表与恢复命令来自同一
 * ArchiveDescriptor（此前清单固定 tar -tzf，bz2/xz/tar 必然列表失败）；
 * 后置命令失败有明确部分成功终态。
 *
 * @author 郑明亮
 */
class ArchiveDescriptorTest {

    @Test
    fun allFormatsRecognized() {
        assertEquals(ArchiveDescriptor.ZIP, ArchiveDescriptor.of("/bak/a.zip"))
        assertEquals(ArchiveDescriptor.TAR_GZ, ArchiveDescriptor.of("/bak/a.tar.gz"))
        assertEquals(ArchiveDescriptor.TAR_GZ, ArchiveDescriptor.of("/bak/a.tgz"))
        assertEquals(ArchiveDescriptor.TAR_BZ2, ArchiveDescriptor.of("/bak/a.tar.bz2"))
        assertEquals(ArchiveDescriptor.TAR_BZ2, ArchiveDescriptor.of("/bak/a.tbz2"))
        assertEquals(ArchiveDescriptor.TAR_XZ, ArchiveDescriptor.of("/bak/a.tar.xz"))
        assertEquals(ArchiveDescriptor.TAR_XZ, ArchiveDescriptor.of("/bak/a.txz"))
        assertEquals(ArchiveDescriptor.TAR, ArchiveDescriptor.of("/bak/a.tar"))
        assertNull(ArchiveDescriptor.of("/bak/a.jar"))
        assertNull(ArchiveDescriptor.of("/bak/noext"))
    }

    @Test
    fun longExtensionsTakePrecedence() {
        // .tar.gz 不能被 .tar 抢先匹配
        assertEquals(ArchiveDescriptor.TAR_GZ, ArchiveDescriptor.of("/bak/a.tar.gz"))
    }

    @Test
    fun listCommandUsesSameDescriptorAsRestore() {
        // 此前非 zip 全部 tar -tzf：bz2/xz/tar 清单必然失败；现在与恢复命令同源
        assertEquals("tar -tjf '/bak/a.tar.bz2' 2>/dev/null", RollbackCommands.listCommand("/bak/a.tar.bz2"))
        assertEquals("tar -tJf '/bak/a.tar.xz' 2>/dev/null", RollbackCommands.listCommand("/bak/a.tar.xz"))
        assertEquals("tar -tf '/bak/a.tar' 2>/dev/null", RollbackCommands.listCommand("/bak/a.tar"))
        assertEquals("tar -tzf '/bak/a.tar.gz' 2>/dev/null", RollbackCommands.listCommand("/bak/a.tar.gz"))
        assertEquals("tar -tzf '/bak/a.tgz' 2>/dev/null", RollbackCommands.listCommand("/bak/a.tgz"))
        assertEquals("unzip -l '/bak/a.zip' 2>/dev/null", RollbackCommands.listCommand("/bak/a.zip"))
    }

    @Test
    fun restoreAndListDispatchConsistently() {
        // 每种格式：恢复命令与列表命令出自同一描述符（前缀对应）
        val samples = listOf(
            "/bak/a.zip" to (ArchiveDescriptor.ZIP),
            "/bak/a.tar.gz" to ArchiveDescriptor.TAR_GZ,
            "/bak/a.tgz" to ArchiveDescriptor.TAR_GZ,
            "/bak/a.tar.bz2" to ArchiveDescriptor.TAR_BZ2,
            "/bak/a.tar.xz" to ArchiveDescriptor.TAR_XZ,
            "/bak/a.tar" to ArchiveDescriptor.TAR
        )
        samples.forEach { (path, desc) ->
            assertEquals(desc, ArchiveDescriptor.of(path), path)
            assertEquals(desc.extractCommand, RollbackCommands.extractCommandFor(path), path)
            assertTrue(RollbackCommands.listCommand(path).startsWith(desc.listCommand), path)
            assertTrue(RollbackCommands.restore(path, "/t").startsWith(desc.extractCommand), path)
        }
    }

    @Test
    fun backupServiceArchiveCommandSharesDescriptor() {
        // BackupService（部署解压）与回滚共用同一格式定义
        assertEquals(ArchiveDescriptor.ZIP.extractCommand, BackupService.archiveCommandFor("/r/pkg.zip"))
        assertEquals(ArchiveDescriptor.TAR_BZ2.extractCommand, BackupService.archiveCommandFor("/r/pkg.tar.bz2"))
        assertEquals(ArchiveDescriptor.TAR_XZ.extractCommand, BackupService.archiveCommandFor("/r/pkg.tar.xz"))
        assertNull(BackupService.archiveCommandFor("/r/app.jar"))
    }

    @Test
    fun postCommandFailureHasPartialTerminalState() {
        // 后置命令失败 → 历史终态为 PARTIAL_SUCCESS，不误报全成功
        val rec = HistoryRecord(id = "d1", type = OperationType.DEPLOY, serverId = "s",
            targetPath = "/app", backupFilePath = "/bak/a.tar.gz", postCommand = "sh restart.sh", canRollback = true)
        val partial = RollbackCommands.historyRecord(rec, OperationStatus.PARTIAL_SUCCESS, 100L, null, true, emptyList(), "report")
        assertEquals(OperationStatus.PARTIAL_SUCCESS, partial.status)
        assertEquals(OperationType.ROLLBACK, partial.type)
        // Gson 序列化后可读回
        val gson = com.google.gson.GsonBuilder().create()
        assertEquals("partial_success", gson.fromJson(gson.toJson(partial), HistoryRecord::class.java).status.value)
    }
}
