package com.alianga.idea.deploy.config

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 1.1.3（docs/1.1.3-预计增强.md 9.4）：配置文件版本化 Schema。
 *
 * 磁盘格式：`{"schemaVersion":N,"items":[...]}`（v1 起）；
 * 旧格式（裸数组）作为 v0 继续可读，首次保存时自动迁移到 v1 包装。
 * 迁移失败 → ConfigManager 损坏保护接管（保留原文件、禁止覆盖）。
 *
 * @author 郑明亮
 */
object SchemaVersions {

    /** 当前配置格式版本 */
    const val CURRENT = 1

    /** 判断 JSON 文本是否为旧版裸数组（v0） */
    fun isLegacyArray(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.startsWith("[")
    }

    /** 从文本解析：返回 (schemaVersion, items 数组)；解析失败返回 null（调用方走损坏保护） */
    fun parse(text: String): Pair<Int, JsonArray>? {
        return try {
            val root = JsonParser.parseString(text.trim())
            when {
                root.isJsonArray -> Pair(0, root.asJsonArray)
                root.isJsonObject -> {
                    val obj = root.asJsonObject
                    val version = obj.get("schemaVersion")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                    val items = obj.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?: return null
                    Pair(version, items)
                }
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 构造 v1 包装文本 */
    fun wrap(itemsJson: String): String {
        val obj = JsonObject()
        obj.addProperty("schemaVersion", CURRENT)
        obj.add("items", JsonParser.parseString(itemsJson))
        return obj.toString()
    }

    /** 从包装/裸数组文本提取 items 数组文本（供 GSON 泛型解析） */
    fun itemsJsonOf(text: String): String? {
        val parsed = parse(text) ?: return null
        return parsed.second.toString()
    }
}

/**
 * 1.1.3 9.4：记录 ID 生成 —— 高并发下唯一（UUID），替代毫秒时间戳 ID 的并发冲突风险。
 */
object RecordIds {
    fun uuid(): String = java.util.UUID.randomUUID().toString()

    /** 并发唯一性自检（测试用） */
    fun generateDistinct(count: Int): Set<String> {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        try {
            val ids = java.util.concurrent.Callable { (1..count / 8).map { uuid() } }
            val all = (0 until 8).map { pool.submit(ids) }.flatMap { it.get() }
            return all.toSet()
        } finally {
            pool.shutdown()
        }
    }
}
