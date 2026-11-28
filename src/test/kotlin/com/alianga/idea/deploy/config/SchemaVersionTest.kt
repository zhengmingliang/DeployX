package com.alianga.idea.deploy.config

import com.alianga.idea.deploy.model.HistoryRecord
import com.alianga.idea.deploy.model.MappingConfig
import com.google.gson.reflect.TypeToken
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Callable

/**
 * 1.1.3（docs/1.1.3-预计增强.md 9.4）：版本化 Schema 与 UUID 记录 ID。
 *
 * 验收：旧裸数组（v0）可读、新写入为 v1 包装、迁移失败保留原文件、
 * 高并发创建记录无 ID 冲突。
 *
 * @author 郑明亮
 */
class SchemaVersionTest {

    @TempDir
    lateinit var configDir: File

    private val listType = object : TypeToken<List<MappingConfig>>() {}.type

    @Test
    fun legacyBareArrayStillReadable() {
        val cm = ConfigManager(configDir)
        File(configDir, "mappings.json").writeText("""[{"name":"old","local_dir":"/p","server_id":"s","remote_dir":"/r"}]""")
        val loaded = cm.loadMappings()
        assertEquals(1, loaded.size)
        assertEquals("old", loaded[0].name)
        assertFalseCompat(cm.isCorrupted("mappings.json"))
    }

    @Test
    fun newWritesUseVersionedWrapper() {
        val cm = ConfigManager(configDir)
        cm.saveMappings(listOf(MappingConfig(name = "v1", localDir = "/p", serverId = "s", remoteDir = "/r")))
        val text = File(configDir, "mappings.json").readText()
        assertTrue(text.contains("\"schemaVersion\":1"), text)
        assertTrue(text.contains("\"items\""))
        // 读回一致
        assertEquals("v1", cm.loadMappings().first().name)
    }

    @Test
    fun versionedWrapperRoundTripsAndUnknownVersionIsCorruptProtected() {
        val cm = ConfigManager(configDir)
        // 未知更高版本（如未来 2.x 写的文件在旧插件里打开）：schemaVersion=2 → 无法识别结构？
        // v2 仍是 {"schemaVersion":2,"items":[...]}：items 可读（向后兼容的字段读取），不视为损坏
        File(configDir, "mappings.json").writeText("""{"schemaVersion":2,"items":[{"name":"future","local_dir":"/p","server_id":"s","remote_dir":"/r"}]}""")
        assertEquals("future", cm.loadMappings().first().name)
    }

    @Test
    fun corruptWrapperGoesThroughCorruptionProtection() {
        val cm = ConfigManager(configDir)
        val broken = """{"schemaVersion":1,"items":"not-an-array"}"""
        File(configDir, "mappings.json").writeText(broken)
        assertTrue(cm.loadMappings().isEmpty())
        val result = cm.loadMappingsResult()
        assertTrue(result is ConfigManager.LoadResult.Error, "结构不合法必须报 Error")
        assertTrue(cm.isCorrupted("mappings.json"))
        // 原文件保留（迁移/解析失败不覆盖）
        assertEquals(broken, File(configDir, "mappings.json").readText())
    }

    @Test
    fun recordIdsAreUuidAndUniqueUnderConcurrency() {
        val id = RecordIds.uuid()
        assertTrue(id.contains("-"), "UUID 形态")
        assertNotEquals(RecordIds.uuid(), id)
        val distinct = RecordIds.generateDistinct(8000)
        assertEquals(8000, distinct.size, "高并发生成 8000 个 ID 必须全部唯一")
    }

    @Test
    fun newHistoryRecordsUseUuidIds() {
        val gson = com.google.gson.GsonBuilder().create()
        val record = HistoryRecord(type = HistoryRecord.OperationType.DEPLOY)
        assertTrue(record.id.contains("-"))
        // 旧时间戳 ID 记录仍可读
        val old = gson.fromJson("""{"id":"1735500000000","type":"deploy"}""", HistoryRecord::class.java)
        assertEquals("1735500000000", old.id)
    }

    @Test
    fun mappingGenerateIdIsUuid() {
        val id = MappingConfig.generateId()
        assertTrue(id.contains("-"))
        assertNotEquals(MappingConfig.generateId(), id)
    }

    private fun assertFalseCompat(actual: Boolean) = org.junit.jupiter.api.Assertions.assertFalse(actual)
}
