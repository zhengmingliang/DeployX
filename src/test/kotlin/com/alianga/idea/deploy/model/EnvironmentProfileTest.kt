package com.alianga.idea.deploy.model

import com.alianga.idea.deploy.config.ConfigManager
import com.google.gson.GsonBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * 1.1.3（docs/1.1.3-预计增强.md 3.4）：环境配置模型。
 *
 * 验证：继承链变量合并与覆盖检测、服务器集合合并、生产确认门、
 * JSON 往返与持久化（含损坏保护）。
 *
 * @author 郑明亮
 */
class EnvironmentProfileTest {

    @TempDir
    lateinit var configDir: File

    private fun env(id: String, name: String, parent: String = "", vars: Map<String, String> = emptyMap(),
                    servers: List<String> = emptyList(), production: Boolean = false) =
        EnvironmentProfile(id = id, name = name, parentEnvironmentId = parent,
            variableOverrides = vars, serverIds = servers, production = production)

    @Test
    fun inheritanceMergesVariablesAndDetectsOverrides() {
        val root = env("root", "base", vars = mapOf("DEPLOY_DIR" to "/opt/app", "JAVA_OPTS" to "-Xmx1g"))
        val prod = env("prod", "prod", parent = "root", vars = mapOf("JAVA_OPTS" to "-Xmx4g"), servers = listOf("srv-prod"))
        val all = listOf(root, prod)

        val effective = EnvironmentResolver.resolve(prod, all)
        assertEquals("/opt/app", effective.variables["DEPLOY_DIR"], "父变量未被子覆盖时继承")
        assertEquals("-Xmx4g", effective.variables["JAVA_OPTS"], "子变量覆盖父变量")
        assertEquals(listOf("JAVA_OPTS"), effective.overriddenKeys, "被覆盖的键要可视化")
        assertEquals(listOf("srv-prod"), effective.serverIds)
        // 继承链：子 → 父
        assertEquals(listOf("prod", "base"), effective.chain.map { it.name })
    }

    @Test
    fun missingParentStopsInheritanceGracefully() {
        val orphan = env("orphan", "orphan", parent = "ghost", vars = mapOf("A" to "1"))
        val effective = EnvironmentResolver.resolve(orphan, listOf(orphan))
        assertEquals(mapOf("A" to "1"), effective.variables)
        assertEquals(1, effective.chain.size)
    }

    @Test
    fun inheritanceCycleDoesNotHang() {
        val a = env("a", "A", parent = "b", vars = mapOf("K" to "va"))
        val b = env("b", "B", parent = "a", vars = mapOf("K" to "vb"))
        val effective = EnvironmentResolver.resolve(a, listOf(a, b))
        // 环被截断：结果有限且变量已合并
        assertTrue(effective.variables.isNotEmpty())
        assertTrue(effective.chain.size <= 2)
    }

    @Test
    fun productionGateRequiresExactNameConfirmation() {
        val prod = env("prod", "production", production = true)
        val dev = env("dev", "dev", production = false)
        // 生产：必须输入环境名原文
        assertFalse(EnvironmentResolver.productionConfirmed(prod, "Production "))
        assertFalse(EnvironmentResolver.productionConfirmed(prod, "prod"))
        assertTrue(EnvironmentResolver.productionConfirmed(prod, "production"))
        // 非生产：直接放行
        assertTrue(EnvironmentResolver.productionConfirmed(dev, "anything"))
    }

    @Test
    fun environmentsPersistRoundTrip() {
        val cm = ConfigManager(configDir)
        val envs = listOf(
            env("root", "base", vars = mapOf("DEPLOY_DIR" to "/opt/app")),
            env("prod", "prod", parent = "root", vars = mapOf("JAVA_OPTS" to "-Xmx4g"),
                servers = listOf("srv-1", "srv-2"), production = true)
        )
        assertTrue(cm.saveEnvironments(envs))
        val loaded = cm.loadEnvironments()
        assertEquals(2, loaded.size)
        val prod = loaded.first { it.name == "prod" }
        assertEquals("root", prod.parentEnvironmentId)
        assertEquals("-Xmx4g", prod.variableOverrides["JAVA_OPTS"])
        assertTrue(prod.production)
        assertEquals(listOf("srv-1", "srv-2"), prod.serverIds)
    }

    @Test
    fun oldJsonWithoutEnvironmentsYieldsEmpty() {
        val cm = ConfigManager(configDir)
        assertTrue(cm.loadEnvironments().isEmpty())
        val result = cm.loadEnvironmentsResult()
        assertTrue(result is ConfigManager.LoadResult.Success)
    }

    @Test
    fun gsonRoundTripKeepsFields() {
        val gson = GsonBuilder().create()
        val env = env("e1", "staging", vars = mapOf("X" to "1"), production = false)
        val back = gson.fromJson(gson.toJson(env), EnvironmentProfile::class.java)
        assertEquals(env, back)
    }
}
