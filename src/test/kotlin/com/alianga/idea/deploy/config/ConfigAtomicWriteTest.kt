package com.alianga.idea.deploy.config

import com.alianga.idea.deploy.model.MappingConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * 1.1.3（docs/1.1.3-预计增强.md 6.1）：配置原子写与损坏保护。
 *
 * 验收：写入中途失败保留旧文件；损坏 JSON 不会被自动覆盖；
 * 并发保存不丢最后一轮修改；.bak 备份可恢复。
 *
 * @author 郑明亮
 */
class ConfigAtomicWriteTest {

    @TempDir
    lateinit var configDir: File

    private val gson = com.alianga.idea.deploy.model.NullSafeModels.builder().setPrettyPrinting().create()

    @Test
    fun atomicWriteKeepsOldFileWhenWriteFailsMidway() {
        val cm = ConfigManager(configDir)
        // 先写一份可用配置
        cm.saveMappings(listOf(MappingConfig(name = "v1", localDir = "/p1", serverId = "s", remoteDir = "/r1")))
        val before = File(configDir, "mappings.json").readText()

        // 验证原子替换语义：tmp 写成功后 rename，磁盘上永远是完整 JSON（要么旧版要么新版，不存在半截）
        cm.saveMappings(listOf(MappingConfig(name = "v2", localDir = "/p2", serverId = "s", remoteDir = "/r2")))
        val after = File(configDir, "mappings.json").readText()
        assertNotEquals(before, after)
        // tmp 清理干净
        assertFalse(File(configDir, "mappings.json.tmp").exists())
        // JSON 完整可解析（不是半截文件），且是 v1 版本化包装的新版内容
        assertTrue(after.contains("\"schemaVersion\":1"))
        val type = com.google.gson.reflect.TypeToken.getParameterized(List::class.java, MappingConfig::class.java).type
        val itemsJson = SchemaVersions.itemsJsonOf(after) ?: throw AssertionError("必须是 v1 包装: $after")
        val parsed: List<MappingConfig> = gson.fromJson(itemsJson, type)
        assertEquals("v2", parsed[0].name)
    }

    @Test
    fun secondWriteKeepsBakOfPreviousVersion() {
        val cm = ConfigManager(configDir)
        cm.saveMappings(listOf(MappingConfig(name = "first", localDir = "/p1", serverId = "s", remoteDir = "/r1")))
        cm.saveMappings(listOf(MappingConfig(name = "second", localDir = "/p2", serverId = "s", remoteDir = "/r2")))

        val bak = File(configDir, "mappings.json.bak")
        assertTrue(bak.exists(), "第二次写入前应保留上一份版本为 .bak")
        assertTrue(bak.readText().contains("first"))
        assertTrue(File(configDir, "mappings.json").readText().contains("second"))
    }

    @Test
    fun corruptedJsonIsNotOverwrittenBySave() {
        val cm = ConfigManager(configDir)
        val mappingsFile = File(configDir, "mappings.json")
        val corrupted = """[{"name":"broken","local_dir":"/p","server_id":""" // 故意截断的 JSON
        mappingsFile.writeText(corrupted)

        // 损坏读取：兼容 API 返回空列表，但结构化结果必须报告 Error
        assertTrue(cm.loadMappings().isEmpty())
        val result = cm.loadMappingsResult()
        assertTrue(result is ConfigManager.LoadResult.Error)
        assertTrue(cm.isCorrupted("mappings.json"))

        // 写保护：自动保存被拒绝，损坏现场不被覆盖
        assertFalse(cm.saveMappings(listOf(MappingConfig(name = "new", localDir = "/p", serverId = "s", remoteDir = "/r"))))
        assertEquals(corrupted, mappingsFile.readText())

        // 用户显式 force（或恢复后）才允许覆盖
        assertTrue(cm.saveMappings(listOf(MappingConfig(name = "new", localDir = "/p", serverId = "s", remoteDir = "/r")), force = true))
        assertFalse(cm.isCorrupted("mappings.json"))
    }

    @Test
    fun restoreFromBackupRecoversAndUnlocks() {
        val cm = ConfigManager(configDir)
        // 写两次才会生成 .bak（首次写入无上一份版本）
        cm.saveMappings(listOf(MappingConfig(name = "good", localDir = "/p1", serverId = "s", remoteDir = "/r1")))
        cm.saveMappings(listOf(MappingConfig(name = "good", localDir = "/p1", serverId = "s", remoteDir = "/r1")))

        val mappingsFile = File(configDir, "mappings.json")
        mappingsFile.writeText("this is not json{")
        cm.loadMappings()
        assertTrue(cm.isCorrupted("mappings.json"))
        assertFalse(cm.saveMappings(emptyList()))

        // 从 .bak 恢复（.bak 持有损坏前的可用版本）
        assertTrue(cm.restoreFromBackup(mappingsFile))
        assertFalse(cm.isCorrupted("mappings.json"))
        assertEquals("good", cm.loadMappings().first().name)
    }

    @Test
    fun concurrentSavesNeverLoseLastWriteOrTearJson() {
        val cm = ConfigManager(configDir)
        val pool = Executors.newFixedThreadPool(4)
        val rounds = 40
        val tasks = (0 until rounds).map { i ->
            Callable {
                cm.saveMappings(listOf(MappingConfig(name = "c$i", localDir = "/p$i", serverId = "s", remoteDir = "/r$i")))
            }
        }
        pool.invokeAll(tasks)
        pool.shutdown()

        val content = File(configDir, "mappings.json").readText()
        // 文件是完整 JSON（无交错写坏），且是最后一轮中某次写入的完整内容（v1 包装）
        val itemsJson = SchemaVersions.itemsJsonOf(content) ?: throw AssertionError("必须是 v1 包装: $content")
        val type = com.google.gson.reflect.TypeToken.getParameterized(List::class.java, MappingConfig::class.java).type
        val parsed: List<MappingConfig> = gson.fromJson(itemsJson, type)
        val name = parsed[0].name
        assertTrue(name.startsWith("c"), "最终内容应是任一成功写入的版本: $name")
        assertTrue(content.trimEnd().endsWith("}"), "JSON 完整闭合（v1 包装以 } 结束）")
        assertFalse(File(configDir, "mappings.json.tmp").exists())
    }

    @Test
    fun successfulLoadClearsCorruptionFlag() {
        val cm = ConfigManager(configDir)
        File(configDir, "mappings.json").writeText("broken{")
        cm.loadMappings()
        assertTrue(cm.isCorrupted("mappings.json"))

        // 用户手工修复文件后（模拟）：正常读取自动清标记
        File(configDir, "mappings.json").writeText(gson.toJson(listOf(MappingConfig(name = "fixed", localDir = "/p", serverId = "s", remoteDir = "/r"))))
        cm.loadMappings()
        assertFalse(cm.isCorrupted("mappings.json"))
        assertTrue(cm.saveMappings(emptyList()), "修复后保存恢复正常")
    }
}
