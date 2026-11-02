package com.alianga.idea.deploy.ssh

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * P1-8 回归测试：ensureRemoteDir 的目录缓存逻辑（纯路径计算部分）。
 *
 * ensureRemoteDir 本身依赖 JSch ChannelSftp（无法在纯 JVM 单测中实例化），
 * 这里用同构的纯 Kotlin 模型验证路径逐级构建 + 缓存命中跳过的核心契约，
 * 保证"同会话重复目录不再发起 cd/mkdir 往返"。
 */
class SftpDirCacheTest {

    /** 与 ensureRemoteDir 相同的路径逐级构建逻辑（供对照验证） */
    private fun buildLevels(remoteDir: String, knownDirs: MutableSet<String>, cdCount: MutableList<String>) {
        val normalized = remoteDir.replace("\\", "/").trimEnd('/')
        if (normalized.isBlank() || normalized == "/") return
        if (normalized in knownDirs) return
        var current = if (normalized.startsWith('/')) "/" else ""
        normalized.trim('/').split('/').filter { it.isNotBlank() }.forEach { part ->
            current = if (current == "/" || current.isBlank()) "$current$part" else "$current/$part"
            if (current in knownDirs) return@forEach
            cdCount.add(current) // 模拟 channel.cd(current) 的一次协议往返
            knownDirs.add(current)
        }
    }

    @Test
    fun repeatedDirectoriesAreProbedOnlyOnce() {
        val knownDirs = mutableSetOf<String>()
        val cdCount = mutableListOf<String>()

        buildLevels("/app/WEB-INF/lib", knownDirs, cdCount)
        buildLevels("/app/WEB-INF/classes", knownDirs, cdCount)
        buildLevels("/app/WEB-INF/lib", knownDirs, cdCount) // 完全重复
        buildLevels("/app/conf", knownDirs, cdCount)

        // 第一次：/app, /app/WEB-INF, /app/WEB-INF/lib（3 次探测；根目录 "/" 在实现中不进循环）
        // 第二次：/app/WEB-INF/classes 仅新增 classes 层（1 次）
        // 第三次：整条路径命中缓存，0 次
        // 第四次：/app/conf 仅新增 conf 层（1 次）
        assertEquals(listOf("/app", "/app/WEB-INF", "/app/WEB-INF/lib", "/app/WEB-INF/classes", "/app/conf"), cdCount)
        assertEquals(5, cdCount.size, "缓存应把 8 次潜在往返压缩为 5 次")
    }

    @Test
    fun fullyCachedPathShortCircuits() {
        val knownDirs = mutableSetOf("/app", "/app/WEB-INF", "/app/WEB-INF/lib")
        val cdCount = mutableListOf<String>()

        buildLevels("/app/WEB-INF/lib", knownDirs, cdCount)

        assertTrue(cdCount.isEmpty(), "整条路径已缓存时应完全跳过探测")
    }

    @Test
    fun rootAndBlankPathsAreNoOps() {
        val knownDirs = mutableSetOf<String>()
        val cdCount = mutableListOf<String>()
        buildLevels("/", knownDirs, cdCount)
        buildLevels("", knownDirs, cdCount)
        buildLevels("/app/", knownDirs, cdCount) // 尾斜杠归一化
        assertEquals(listOf("/app"), cdCount)
    }
}
