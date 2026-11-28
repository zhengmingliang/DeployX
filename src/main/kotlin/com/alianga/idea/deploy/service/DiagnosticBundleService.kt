package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.config.ConfigManager
import com.alianga.idea.deploy.config.FileSyncSettings
import com.alianga.idea.deploy.model.PlanSnapshot
import com.alianga.idea.deploy.util.SecretRedactor
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 1.1.3（docs/1.1.3-预计增强.md 7.4）：一键诊断包。
 *
 * 导出脱敏 ZIP（可独立阅读）：
 * - info.txt：插件/IDE 版本、OS/JDK、有效传输模式、rsync 可用性
 * - servers-structure.json：服务器配置**结构**（不含密码、私钥路径内容；命令经脱敏）
 * - mappings-structure.json：映射结构（前后置命令经脱敏）
 * - recent-runs.jsonl：最近运行事件（最多 500 条，含错误码，经脱敏）
 * - stats.txt：本地可靠性统计摘要
 *
 * 所有文本统一经 [SecretRedactor] 脱敏；[collectManifest] 供导出前预览文件清单。
 *
 * @author 郑明亮
 */
@Service
class DiagnosticBundleService {

    companion object {
        private val LOG = Logger.getInstance(DiagnosticBundleService::class.java)
        private val GSON: Gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
        private const val MAX_RUN_EVENTS = 500

        fun getInstance(): DiagnosticBundleService =
            ApplicationManager.getApplication().getService(DiagnosticBundleService::class.java)

        /** 诊断包内的文件清单（导出前预览用） */
        fun collectManifest(): List<String> = listOf(
            "info.txt", "servers-structure.json", "mappings-structure.json",
            "recent-runs.jsonl", "stats.txt"
        )
    }

    /** 收集各部分文本内容（name → 脱敏后的文本） */
    fun collectParts(): LinkedHashMap<String, String> {
        val parts = LinkedHashMap<String, String>()
        parts["info.txt"] = redact(buildInfoSection(currentInfo()))
        parts["servers-structure.json"] = redact(buildServersSection())
        parts["mappings-structure.json"] = redact(buildMappingsSection())
        parts["recent-runs.jsonl"] = redact(buildRecentRunsSection())
        parts["stats.txt"] = redact(RunStats.formatSummary(RunStats.aggregateDefault()))
        return parts
    }

    /** 版本/环境快照（纯数据，测试可直构） */
    data class DiagnosticInfo(
        val pluginVersion: String = "unknown",
        val ideBuild: String = "unknown",
        val os: String = "unknown",
        val java: String = "unknown",
        val transferMode: String = "AUTO",
        val rsyncAvailable: Boolean = false,
        val rsyncPath: String = "rsync",
        val sshpassAvailable: Boolean = false,
        val autoRollback: Boolean = false,
        val maxBackups: Int = 10,
        val serverCount: Int = 0,
        val hostKeyModes: Map<String, Int> = emptyMap()
    )

    private fun currentInfo(): DiagnosticInfo = try {
        val plugin = com.intellij.openapi.extensions.PluginId.getId("com.alianga.idea.deploy")
            ?.let { com.intellij.ide.plugins.PluginManagerCore.getPlugin(it) }
        val settings = FileSyncSettings.getInstance()
        val servers = ConfigManagerHolder.servers()
        DiagnosticInfo(
            pluginVersion = plugin?.version ?: "unknown",
            ideBuild = com.intellij.openapi.application.ApplicationInfo.getInstance().build.toString(),
            os = "${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})",
            java = "${System.getProperty("java.version")} (${System.getProperty("java.vendor")})",
            transferMode = settings.transferMode,
            rsyncAvailable = com.alianga.idea.deploy.ssh.RsyncWrapper.isRsyncAvailable(),
            rsyncPath = settings.rsyncPath,
            sshpassAvailable = com.alianga.idea.deploy.ssh.RsyncWrapper.isSshpassAvailable(),
            autoRollback = settings.autoRollbackOnFailure,
            maxBackups = settings.maxBackups,
            serverCount = servers.size,
            hostKeyModes = servers.groupingBy { it.hostKeyCheckMode.name }.eachCount()
        )
    } catch (e: Throwable) {
        // IDE 服务不可用（单元测试环境）→ 基础快照
        DiagnosticInfo()
    }

    /** 写 ZIP；返回清单 */
    fun writeZip(target: File, parts: LinkedHashMap<String, String>): List<String> {
        ZipOutputStream(target.outputStream().buffered()).use { zos ->
            parts.forEach { (name, content) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return parts.keys.toList()
    }

    /** 一键导出（默认写到用户选择的路径由 UI 决定；此方法只负责生成） */
    fun export(target: File): List<String> = writeZip(target, collectParts())

    // ==================== 各部分构建 ====================

    internal fun buildInfoSection(info: DiagnosticInfo): String = buildString {
        appendLine("DeployX version: ${info.pluginVersion}")
        appendLine("IDE build: ${info.ideBuild}")
        appendLine("OS: ${info.os}")
        appendLine("Java: ${info.java}")
        appendLine("Transfer mode: ${info.transferMode}")
        appendLine("rsync available: ${info.rsyncAvailable}")
        appendLine("rsync path: ${info.rsyncPath}")
        appendLine("sshpass available: ${info.sshpassAvailable}")
        appendLine("Auto rollback on failure: ${info.autoRollback}")
        appendLine("Max backups: ${info.maxBackups}")
        // 服务器指纹校验模式分布（结构信息，不含指纹内容）
        if (info.serverCount > 0) {
            appendLine("Server count: ${info.serverCount}")
            appendLine("Host key check modes: " + info.hostKeyModes)
        }
    }

    private fun buildServersSection(): String {
        // 结构化导出：剔除密码与私钥内容（keyFile 路径保留——排障需要且非机密本身）
        val servers = ConfigManagerHolder.servers().map { s ->
            mapOf(
                "id" to s.id, "name" to s.name, "type" to s.type.name,
                "host" to s.host, "port" to s.port, "user" to s.user,
                "authType" to s.authType.name,
                "hasKeyFile" to s.keyFile.isNotBlank(),
                "hostKeyCheckMode" to s.hostKeyCheckMode.name,
                "hasPinnedFingerprint" to s.hostFingerprint.isNotBlank(),
                "group" to s.group, "tags" to s.tags
            )
        }
        return GSON.toJson(servers)
    }

    private fun buildMappingsSection(): String {
        val mappings = MappingManager.getInstance().getMappings().map { m ->
            mapOf(
                "id" to m.effectiveId, "name" to m.name,
                "localDir" to m.localDir, "remoteDir" to m.remoteDir,
                "serverId" to m.serverId,
                "backupEnabled" to m.backupEnabled, "backupDir" to m.backupDir,
                "unzipEnabled" to m.unzipEnabled, "unzipDest" to m.unzipDest,
                "exclude" to m.exclude,
                "preCommandEnabled" to m.effectivePreCommandEnabled,
                "postCommandEnabled" to m.effectivePostCommandEnabled,
                // 命令只保留脱敏后的内容（脚本 token 等不外泄）
                "preCommand" to m.preCommand, "postCommand" to m.postCommand
            )
        }
        return GSON.toJson(mappings)
    }

    private fun buildRecentRunsSection(): String {
        val events = RunStats.loadAllEvents(RunStats.defaultRunsDir()).takeLast(MAX_RUN_EVENTS)
        return events.joinToString("\n") { GSON.toJson(it) }
    }

    internal fun redact(text: String): String = SecretRedactor.redact(text) ?: text
}

/** 延迟持有 ConfigManager（保持单测可注入的间接层；生产路径读取 IDE 服务） */
private object ConfigManagerHolder {
    fun servers(): List<com.alianga.idea.deploy.model.ServerConfig> =
        runCatching { ConfigManager.getInstance().loadServers() }
            .getOrDefault(emptyList<com.alianga.idea.deploy.model.ServerConfig>())
}
