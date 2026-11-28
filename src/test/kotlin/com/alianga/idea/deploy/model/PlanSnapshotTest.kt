package com.alianga.idea.deploy.model

import com.google.gson.GsonBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * 1.1.3（docs/1.1.3-预计增强.md 3.5）：releaseId 与计划快照。
 *
 * 验证：文件清单 SHA-256 计算、目录递归、清单上限、JSON 往返、旧记录兼容。
 *
 * @author 郑明亮
 */
class PlanSnapshotTest {

    @TempDir
    lateinit var dir: File

    @Test
    fun manifestHashesFilesAndDirectories() {
        val base = File(dir, "base")
        File(base, "sub").mkdirs()
        File(base, "a.txt").writeText("hello")
        File(base, "sub/b.txt").writeText("world")

        val manifest = PlanSnapshot.computeManifest(base.absolutePath, listOf("a.txt", "sub"))
        assertEquals(2, manifest.size)
        // 单文件哈希与预期一致
        assertEquals(PlanSnapshot.sha256Hex(File(base, "a.txt")), manifest["a.txt"])
        // 目录递归展开为相对路径
        assertEquals(PlanSnapshot.sha256Hex(File(base, "sub/b.txt")), manifest["sub/b.txt"])
        // 已知向量
        assertEquals(
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
            manifest["a.txt"]
        )
    }

    @Test
    fun manifestIsCapped() {
        File(dir, "many").mkdirs()
        repeat(PlanSnapshot.MANIFEST_MAX_FILES + 10) { i ->
            File(dir, "many/f$i.txt").writeText("x$i")
        }
        val manifest = PlanSnapshot.computeManifest(dir.absolutePath, listOf("many"))
        assertEquals(PlanSnapshot.MANIFEST_MAX_FILES, manifest.size, "清单不得超过上限")
    }

    @Test
    fun snapshotRoundTripsThroughGson() {
        val snapshot = PlanSnapshot(
            releaseId = "rel-123", createdAt = 1000L, type = "DEPLOY",
            serverId = "srv", serverAddress = "deploy@10.0.0.5:22",
            sourcePath = "/proj/dist", targetPath = "/srv/app",
            mappingId = "m1", mappingName = "web", backupDir = "/bak",
            preCommand = "systemctl stop app", postCommand = "systemctl start app",
            excludePatterns = listOf("*.log"), relativePaths = listOf("app.jar"),
            fileManifest = mapOf("app.jar" to "abc123")
        )
        val gson = GsonBuilder().create()
        val json = gson.toJson(snapshot)
        assertTrue(json.contains("\"release_id\":\"rel-123\""))
        val back = gson.fromJson(json, PlanSnapshot::class.java)
        assertEquals(snapshot, back)
    }

    @Test
    fun oldHistoryRecordsWithoutSnapshotAreCompatible() {
        val gson = GsonBuilder().create()
        val record = gson.fromJson(
            """{"id":"1","type":"deploy","status":"success"}""",
            HistoryRecord::class.java
        )
        assertEquals("", record.releaseId)
        assertNull(record.planSnapshot)
        // 摘要/详情路径不抛异常
        record.summary
    }

    @Test
    fun newRecordCarriesReleaseAndSnapshot() {
        val snapshot = PlanSnapshot(releaseId = "r1", createdAt = 1L, type = "DEPLOY",
            serverId = "s", serverAddress = "s", sourcePath = "/p", targetPath = "/r")
        val record = HistoryRecord(id = "1", type = HistoryRecord.OperationType.DEPLOY,
            releaseId = snapshot.releaseId, planSnapshot = snapshot)
        val gson = GsonBuilder().create()
        val back = gson.fromJson(gson.toJson(record), HistoryRecord::class.java)
        assertEquals("r1", back.releaseId)
        assertEquals("r1", back.planSnapshot?.releaseId)
    }
}
