package com.alianga.idea.deploy.service

import com.alianga.idea.deploy.DeployXBundle
import com.alianga.idea.deploy.model.ServerConfig
import com.alianga.idea.deploy.ssh.RsyncWrapper
import com.alianga.idea.deploy.ssh.SshConnection
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

/**
 * 1.1.3（docs/1.1.3-预计增强.md 3.1）：统一预检服务。
 *
 * 在任何写操作和前置命令之前执行**只读**检查（本地可读、目标/备份目录权限、
 * 磁盘空间、远程工具、归档格式、排除规则、同目标锁、传输模式），
 * 将失败前移到零变更阶段，减少半部署与难诊断的中途错误。
 *
 * 保证：预检失败时服务器上没有任何写操作（所有远程命令均为 test/df/command -v）。
 * 每台服务器的远程检查合并为**一条复合命令**（一次 SSH 往返），按标签解析结果。
 *
 * @author 郑明亮
 */
@Service(Service.Level.APP)
class PreflightService {

    companion object {
        private val LOG = Logger.getInstance(PreflightService::class.java)

        fun getInstance(): PreflightService =
            ApplicationManager.getApplication().getService(PreflightService::class.java)

        private const val KB_PER_MB = 1024L

        /** 预估所需空间 = 本地源大小 × 2（解压副本 + 余量） */
        private const val SIZE_MULTIPLIER = 2.0
    }

    enum class Severity { ERROR, WARNING }

    /** 单条检查结果：目标、检查项、原因与修复建议 */
    data class Check(
        val id: String,
        val severity: Severity,
        val target: String,
        val message: String,
        val fixHint: String
    )

    /** 单台服务器的预检结果 */
    data class Result(
        val serverId: String,
        val serverAddress: String,
        val checks: List<Check>
    ) {
        val blockingErrors: List<Check> get() = checks.filter { it.severity == Severity.ERROR }
        val pass: Boolean get() = blockingErrors.isEmpty()
    }

    /** 预检目标（一组映射根 + 选项） */
    data class Target(
        val localBaseDir: String,
        val remoteBaseDir: String,
        val relativePaths: List<String> = emptyList(),
        val backupDir: String? = null,
        val unzipDest: String? = null,
        val firstArchiveName: String? = null,
        val excludePatterns: List<String> = emptyList(),
        /** 拉取方向时目标是本地目录，远程只做可读检查 */
        val pull: Boolean = false
    )

    /** 同目标互斥注册表（1.1.3 4.2 面板锁与部署锁共用；预检据此报告冲突） */
    object TargetLocks {
        private val inFlight = ConcurrentHashMap<String, Long>()

        fun keyOf(serverId: String, targetPath: String): String = "$serverId@$targetPath"

        fun tryAcquire(key: String): Boolean =
            inFlight.putIfAbsent(key, System.currentTimeMillis()) == null

        fun release(key: String) {
            inFlight.remove(key)
        }

        fun isAcquired(key: String): Boolean = inFlight.containsKey(key)
    }

    /**
     * 执行预检：远程检查合并为一条只读复合命令；LOCAL 服务器跳过远程项。
     */
    fun check(server: ServerConfig, targets: List<Target>): Result {
        val checks = mutableListOf<Check>()

        // ---- 本地检查（每目标） ----
        targets.forEach { t ->
            if (!t.pull) {
                checks += checkLocalReadable(t.localBaseDir, t.relativePaths)
            } else {
                checks += checkLocalWritable(t.localBaseDir)
            }
            checks += checkExcludePatterns(t.excludePatterns, t.remoteBaseDir)
            checks += checkArchiveFormat(t.unzipDest, t.firstArchiveName, t.remoteBaseDir)
            checks += checkSameTargetLock(server.id, t.remoteBaseDir)
        }

        // ---- 传输模式提示 ----
        checks += checkTransferMode(server)

        // ---- 远程检查（一条复合只读命令） ----
        if (!server.isLocal) {
            checks += checkRemote(server, targets)
        }

        return Result(server.id, server.displayAddress, checks)
    }

    /** 把阻断性错误格式化为面向用户的错误文本（写历史与通知用） */
    fun formatFailure(result: Result): String = buildString {
        append(DeployXBundle.message("preflight.failed.header"))
        result.blockingErrors.forEach {
            append("\n").append(
                DeployXBundle.message(
                    "preflight.error.line",
                    it.severity.name, it.target, it.message, it.fixHint
                )
            )
        }
    }

    // ==================== 本地检查 ====================

    internal fun checkLocalReadable(localBaseDir: String, relativePaths: List<String>): Check {
        val base = File(localBaseDir)
        return when {
            !base.exists() -> Check(
                "local-readable", Severity.ERROR, localBaseDir,
                DeployXBundle.message("preflight.local.notFound", localBaseDir),
                DeployXBundle.message("preflight.local.fixPath")
            )
            !base.canRead() -> Check(
                "local-readable", Severity.ERROR, localBaseDir,
                DeployXBundle.message("preflight.local.notReadable", localBaseDir),
                DeployXBundle.message("preflight.local.fixPermission")
            )
            else -> {
                // 相对路径存在性抽查（最多 20 项，避免大列表拖慢预检）
                val missing = relativePaths.take(20)
                    .map { File(base, it.trim('/')) }
                    .filter { !it.exists() }
                    .map { it.path }
                if (missing.isEmpty()) {
                    Check("local-readable", Severity.WARNING, localBaseDir,
                        DeployXBundle.message("preflight.local.ok"), "")
                } else {
                    Check(
                        "local-readable", Severity.ERROR, localBaseDir,
                        DeployXBundle.message("preflight.local.missingPaths", missing.joinToString(", ")),
                        DeployXBundle.message("preflight.local.fixPath")
                    )
                }
            }
        }
    }

    private fun checkLocalWritable(localBaseDir: String): Check {
        val base = File(localBaseDir)
        return if (base.exists() && base.canWrite()) {
            Check("local-writable", Severity.WARNING, localBaseDir,
                DeployXBundle.message("preflight.local.ok"), "")
        } else {
            Check(
                "local-writable", Severity.ERROR, localBaseDir,
                DeployXBundle.message("preflight.local.notWritable", localBaseDir),
                DeployXBundle.message("preflight.local.fixPermission")
            )
        }
    }

    internal fun checkExcludePatterns(patterns: List<String>, target: String): Check {
        val invalid = patterns.filter { it.isNotBlank() }.mapNotNull { p ->
            runCatching { FileSystems.getDefault().getPathMatcher("glob:$p") }.getOrNull() ?: p
        }
        return if (invalid.isEmpty()) {
            Check("exclude-patterns", Severity.WARNING, target,
                DeployXBundle.message("preflight.exclude.ok"), "")
        } else {
            Check(
                "exclude-patterns", Severity.WARNING, target,
                DeployXBundle.message("preflight.exclude.invalid", invalid.joinToString(", ")),
                DeployXBundle.message("preflight.exclude.fix")
            )
        }
    }

    internal fun checkArchiveFormat(unzipDest: String?, archiveName: String?, target: String): Check {
        if (unzipDest.isNullOrBlank()) return Check("archive-format", Severity.WARNING, target,
            DeployXBundle.message("preflight.archive.skipped"), "")
        if (archiveName.isNullOrBlank()) return Check("archive-format", Severity.WARNING, target,
            DeployXBundle.message("preflight.archive.skipped"), "")
        val desc = ArchiveDescriptor.of(archiveName)
        return if (desc != null) {
            val tool = if (desc == ArchiveDescriptor.ZIP) "unzip" else "tar"
            Check("archive-format", Severity.WARNING, target,
                DeployXBundle.message("preflight.archive.ok", desc.name.lowercase(), tool), "")
        } else {
            Check(
                "archive-format", Severity.ERROR, archiveName,
                DeployXBundle.message("preflight.archive.unsupported", archiveName),
                DeployXBundle.message("preflight.archive.fix")
            )
        }
    }

    internal fun checkSameTargetLock(serverId: String, targetPath: String): Check {
        val key = TargetLocks.keyOf(serverId, targetPath)
        return if (TargetLocks.isAcquired(key)) {
            Check(
                "target-lock", Severity.ERROR, "$serverId:$targetPath",
                DeployXBundle.message("preflight.lock.inFlight", "$serverId:$targetPath"),
                DeployXBundle.message("preflight.lock.fix")
            )
        } else {
            Check("target-lock", Severity.WARNING, "$serverId:$targetPath",
                DeployXBundle.message("preflight.lock.ok"), "")
        }
    }

    private fun checkTransferMode(server: ServerConfig): Check = try {
        val settings = com.alianga.idea.deploy.config.FileSyncSettings.getInstance()
        val mode = runCatching { com.alianga.idea.deploy.service.TransferService.TransferMode.valueOf(settings.transferMode) }
            .getOrDefault(com.alianga.idea.deploy.service.TransferService.TransferMode.AUTO)
        if (server.isLocal) return Check("transfer-mode", Severity.WARNING, server.id,
            DeployXBundle.message("preflight.mode.local"), "")
        if (mode == com.alianga.idea.deploy.service.TransferService.TransferMode.RSYNC_ONLY &&
            !RsyncWrapper.isRsyncAvailable()
        ) {
            Check(
                "transfer-mode", Severity.ERROR, server.id,
                DeployXBundle.message("preflight.mode.rsyncOnlyUnavailable"),
                DeployXBundle.message("preflight.mode.fixInstallRsync")
            )
        } else {
            Check("transfer-mode", Severity.WARNING, server.id,
                DeployXBundle.message("preflight.mode.ok", mode.name), "")
        }
    } catch (e: Exception) {
        // IDE 设置服务不可用（如单元测试环境）→ 跳过该项，不阻断
        Check("transfer-mode", Severity.WARNING, server.id, "transfer-mode check skipped: ${e.message}", "")
    }

    // ==================== 远程检查（合并为一条只读命令） ====================

    private fun checkRemote(server: ServerConfig, targets: List<Target>): List<Check> {
        val checks = mutableListOf<Check>()
        val connection = try {
            SshConnection(server).also { conn ->
                val connect = conn.connectWithDetails()
                if (!connect.success) {
                    checks += Check(
                        "remote-connect", Severity.ERROR, server.displayAddress,
                        DeployXBundle.message("preflight.remote.connectFailed", connect.errorMessage ?: ""),
                        DeployXBundle.message("preflight.remote.fixConnect")
                    )
                    return checks
                }
            }
        } catch (e: Exception) {
            LOG.warn("Preflight connect failed for ${server.displayAddress}", e)
            checks += Check(
                "remote-connect", Severity.ERROR, server.displayAddress,
                DeployXBundle.message("preflight.remote.connectFailed", e.message ?: ""),
                DeployXBundle.message("preflight.remote.fixConnect")
            )
            return checks
        }

        try {
            // 目标目录集合（含备份目录）
            val remoteDirs = targets.flatMap { t ->
                listOfNotNull(
                    if (t.pull) null else t.remoteBaseDir,
                    t.backupDir?.takeIf { it.isNotBlank() }
                )
            }.filter { it.isNotBlank() }.distinct()

            val needsTar = targets.any { t ->
                t.unzipDest?.isNotBlank() == true && t.firstArchiveName?.let { ArchiveDescriptor.of(it) != ArchiveDescriptor.ZIP } == true
            }
            val needsUnzip = targets.any { t ->
                t.unzipDest?.isNotBlank() == true && t.firstArchiveName?.endsWith(".zip", true) == true
            }

            val sb = StringBuilder()
            remoteDirs.forEachIndexed { i, dir ->
                val q = RemotePathUtils.shellQuote(dir)
                sb.append("echo \"@@dir:$i\"; ")
                sb.append("if [ -d $q ]; then if [ -w $q ]; then echo writable; else echo not-writable; fi; else echo missing; fi; ")
                sb.append("echo \"@@df:$i\"; ")
                sb.append("df -Pk $q 2>/dev/null | tail -1; ")
                sb.append("echo \"@@path:$i\"; ")
                sb.append("echo \"$dir\"; ")
            }
            sb.append("echo \"@@tool:tar\"; ")
            sb.append("command -v tar >/dev/null 2>&1 && echo yes || echo no; ")
            sb.append("echo \"@@tool:unzip\"; ")
            sb.append("command -v unzip >/dev/null 2>&1 && echo yes || echo no; ")

            val result = connection.executeCommand(sb.toString())
            if (!result.success) {
                checks += Check(
                    "remote-readcheck", Severity.ERROR, server.displayAddress,
                    DeployXBundle.message("preflight.remote.readCheckFailed", result.error.ifBlank { "exit ${result.exitCode}" }),
                    DeployXBundle.message("preflight.remote.fixConnect")
                )
                return checks
            }

            // 解析标签段落
            val sections = parseSections(result.output)
            val toolTar = sections["tool:tar"] == "yes"
            val toolUnzip = sections["tool:unzip"] == "yes"

            if (needsTar && !toolTar) {
                checks += Check(
                    "remote-tool", Severity.ERROR, server.displayAddress,
                    DeployXBundle.message("preflight.remote.toolMissing", "tar"),
                    DeployXBundle.message("preflight.remote.fixTool", "tar")
                )
            }
            if (needsUnzip && !toolUnzip) {
                checks += Check(
                    "remote-tool", Severity.ERROR, server.displayAddress,
                    DeployXBundle.message("preflight.remote.toolMissing", "unzip"),
                    DeployXBundle.message("preflight.remote.fixTool", "unzip")
                )
            }

            val dirCount = remoteDirs.size
            for (i in 0 until dirCount) {
                val dir = sections["path:$i"] ?: remoteDirs[i]
                val state = sections["dir:$i"] ?: continue
                // df -Pk 输出: Filesystem 1024-blocks Used Available Capacity Mounted-on
                // 用 df -Pk + awk 取倒数第 4 列（可用 KB）更稳；这里取整行第 4 列兜底
                val availKb = sections["df:$i"]?.trim()?.split(Regex("\\s+"))?.getOrNull(3)?.toLongOrNull()
                when (state) {
                    "not-writable" -> checks += Check(
                        "remote-target-writable", Severity.ERROR, "${server.displayAddress}:$dir",
                        DeployXBundle.message("preflight.remote.targetNotWritable", dir),
                        DeployXBundle.message("preflight.remote.fixTargetPermission")
                    )
                    "missing" -> checks += Check(
                        "remote-target-writable", Severity.WARNING, "${server.displayAddress}:$dir",
                        DeployXBundle.message("preflight.remote.targetMissing", dir),
                        DeployXBundle.message("preflight.remote.fixMissingDir")
                    )
                }
                // 磁盘空间：与本地源预估大小比较（拉取方向/备份目录不做大小预估）
                if (state != "missing" && availKb != null) {
                    val uploadTarget = targets.firstOrNull { t -> !t.pull && t.remoteBaseDir == dir }
                    if (uploadTarget != null) {
                        val neededKb = (estimateLocalSize(uploadTarget) * SIZE_MULTIPLIER / 1024).toLong()
                        checks += diskSpaceCheck("${server.displayAddress}:$dir", availKb, neededKb)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        return checks
    }

    internal fun diskSpaceCheck(target: String, availKb: Long, neededKb: Long): Check {
        return when {
            neededKb <= 0 -> Check("disk-space", Severity.WARNING, target,
                DeployXBundle.message("preflight.disk.ok", availKb * KB_PER_MB / (1024 * 1024)), "")
            availKb < neededKb -> Check(
                "disk-space", Severity.ERROR, target,
                DeployXBundle.message(
                    "preflight.disk.insufficient", target,
                    availKb * KB_PER_MB / (1024 * 1024), neededKb * KB_PER_MB / (1024 * 1024)
                ),
                DeployXBundle.message("preflight.disk.fix")
            )
            availKb < neededKb * 2 -> Check(
                "disk-space", Severity.WARNING, target,
                DeployXBundle.message(
                    "preflight.disk.tight", target,
                    availKb * KB_PER_MB / (1024 * 1024), neededKb * KB_PER_MB / (1024 * 1024)
                ),
                DeployXBundle.message("preflight.disk.fix")
            )
            else -> Check("disk-space", Severity.WARNING, target,
                DeployXBundle.message("preflight.disk.ok", availKb * KB_PER_MB / (1024 * 1024)), "")
        }
    }

    /** 估算本地源总大小（字节；目录递归，超 5000 文件即停止精细化） */
    internal fun estimateLocalSize(target: Target): Double {
        val base = File(target.localBaseDir)
        if (!base.exists()) return 0.0
        var total = 0L
        var visited = 0
        target.relativePaths.forEach { rel ->
            val f = File(base, rel.trim('/'))
            if (!f.exists()) return@forEach
            if (f.isFile) {
                total += f.length()
            } else {
                f.walkTopDown().take(5000 - visited).forEach { p ->
                    if (p.isFile) total += p.length()
                    visited++
                }
            }
        }
        return total.toDouble()
    }

    /** 解析复合命令输出：`@@key` 标签行 → 紧随其后的一个值行 */
    internal fun parseSections(output: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        var currentKey: String? = null
        output.lines().forEach { raw ->
            val line = raw.trim()
            if (line.startsWith("@@")) {
                currentKey = line.removePrefix("@@").trim()
            } else if (line.isNotBlank() && currentKey != null) {
                map[currentKey!!] = line
                currentKey = null
            }
        }
        return map
    }
}
