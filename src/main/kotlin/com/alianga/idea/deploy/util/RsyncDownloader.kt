package com.alianga.idea.deploy.util

import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.io.HttpRequests
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipInputStream

/**
 * Windows 下 rsync 一键下载安装工具。
 *
 * 从 GitHub releases（或备用镜像）下载 rsync-win.zip，解压到用户主目录下的
 * `~/.deploy-x/rsync-win/`，并返回其中 rsync.exe 的完整路径。
 *
 * 下载策略：优先 GitHub releases，失败后自动切换备用链接重试。
 */
object RsyncDownloader {

    private val LOG = Logger.getInstance(RsyncDownloader::class.java)

    /**
     * GitHub releases 固定版本下载地址（1.1.3 8.3：不再使用浮动 latest，保证哈希与产物一一对应）。
     */
    const val GITHUB_DOWNLOAD_URL =
        "https://github.com/rn7s2/rsync-win/releases/download/v0.1.3/rsync-win.zip"

    /** GitHub releases 页面（用于手动下载引导） */
    const val GITHUB_RELEASES_PAGE = "https://github.com/rn7s2/rsync-win/releases/"

    /** 备用下载链接（国内镜像，GitHub 不可达时使用） */
    const val MIRROR_DOWNLOAD_URL =
        "https://openi.pcl.ac.cn/zml2015/file/raw/branch/master/att/rsync-win.zip"

    /**
     * 各下载源的 SHA-256 校验和（小写十六进制）。
     *
     * 供应链防护（1.1.3 8.3）：解压执行 exe 前必须校验包体完整性。
     * - [GITHUB_DOWNLOAD_URL]：v0.1.3 官方 release，哈希取自 GitHub API 公布的 asset digest，
     *   并已实际下载核对一致（6332788 字节）。
     * - [MIRROR_DOWNLOAD_URL]：镜像当前未公布可校验的 checksum（实测返回 0 字节文件），
     *   已从自动安装源移除；上游提供固定哈希并实测核对后才能重新启用。
     * - 哈希缺失（null）的源一律禁止自动安装（改引导手动安装或 SFTP）；
     *   哈希存在但不匹配则抛 [SecurityException]，绝不解压执行。
     */
    val EXPECTED_SHA256: Map<String, String?> = mapOf(
        GITHUB_DOWNLOAD_URL to "71aace2c517f2b2d250ab0b30f9e8c9bbb5d7b234fadcfbfae3719fe503efb9d",
        MIRROR_DOWNLOAD_URL to null
    )

    /** 计算文件 SHA-256 并返回小写十六进制串 */
    internal fun sha256Hex(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** 校验下载包完整性；哈希缺失或不匹配时抛 [SecurityException]，绝不解压执行 */
    internal fun verifyChecksum(zipFile: File, url: String, expectedOverride: String? = null) {
        val expected = expectedOverride ?: EXPECTED_SHA256[url]
        if (expected.isNullOrBlank()) {
            // 1.1.3 8.3：缺失哈希 → 禁止安装未校验二进制，引导手动安装或使用 SFTP
            throw SecurityException(
                "No pinned SHA-256 for $url; refusing to install an unverified binary. " +
                    "Manual install from $GITHUB_RELEASES_PAGE (then set rsyncPath in settings), or switch to SFTP fallback."
            )
        }
        val actual = sha256Hex(zipFile)
        if (!actual.equals(expected, ignoreCase = true)) {
            throw SecurityException(
                "Downloaded rsync-win.zip failed SHA-256 verification (expected $expected, got $actual). " +
                    "The file will NOT be extracted. Re-download or update EXPECTED_SHA256 if the upstream release changed."
            )
        }
        LOG.info("SHA-256 verification passed for $url")
    }

    /** 旧版解压根目录：~/.deployx/rsync-win/（用于迁移） */
    private val oldInstallDir: File by lazy {
        File(System.getProperty("user.home"), ".deployx/rsync-win")
    }

    /** 解压根目录：~/.deploy-x/rsync-win/ */
    private val installDir: File by lazy {
        val dir = File(System.getProperty("user.home"), ".deploy-x/rsync-win")
        // 迁移旧的 .deployx 目录到 .deploy-x（如果存在且新目录不存在）
        migrateOldInstallDir(dir)
        dir
    }

    /**
     * 将旧版 `~/.deployx/rsync-win/` 迁移到 `~/.deploy-x/rsync-win/`。
     *
     * 历史版本（1.x）将 rsync 下载到 `.deployx/`（不含连字符），v2.0 后统一为 `.deploy-x/`。
     * 迁移仅在旧目录存在且新目录不存在时执行；若新目录已存在则跳过（避免覆盖已有文件）。
     * 迁移后尝试更新 FileSyncSettings 中的 rsyncPath 为新的路径。
     */
    private fun migrateOldInstallDir(newDir: File) {
        if (!oldInstallDir.exists()) return
        if (newDir.exists()) {
            LOG.info("Old install dir ${oldInstallDir.path} exists but new dir already present, skipping migration")
            return
        }
        try {
            LOG.info("Migrating rsync install from ${oldInstallDir.path} to ${newDir.path}")
            newDir.parentFile?.mkdirs()
            oldInstallDir.renameTo(newDir)
            LOG.info("Migration successful: ${oldInstallDir.path} → ${newDir.path}")
        } catch (e: Exception) {
            LOG.warn("Failed to migrate old install dir ${oldInstallDir.path}", e)
        }
    }

    /**
     * 下载并安装 rsync。
     *
     * @param onProgress 进度回调，参数为 0-100 的百分比（-1 表示无法确定总大小）
     * @return 安装成功时返回 rsync.exe 的 [File]，失败返回包含异常信息的 Result
     */
    fun downloadAndInstall(onProgress: (Int) -> Unit = {}): Result<File> {
        return try {
            val urls = listOf(GITHUB_DOWNLOAD_URL, MIRROR_DOWNLOAD_URL)
            var lastError: Throwable? = null

            for (url in urls) {
                // 1.1.3 8.3：未固定哈希的下载源一律跳过（未校验二进制绝不进入执行链）
                if (EXPECTED_SHA256[url].isNullOrBlank()) {
                    LOG.warn("Skipping $url: no pinned SHA-256; unverified sources are never installed")
                    continue
                }
                try {
                    LOG.info("Downloading rsync-win.zip from: $url")
                    val zipFile = downloadZip(url, onProgress)
                    // 解压执行 exe 前必须校验包体完整性（供应链防护）
                    verifyChecksum(zipFile, url)
                    val rsyncExe = unzipAndFindRsync(zipFile)
                    zipFile.delete()
                    LOG.info("rsync installed at: ${rsyncExe.absolutePath}")
                    return Result.success(rsyncExe)
                } catch (e: Throwable) {
                    LOG.warn("Download from $url failed: ${e.message}")
                    lastError = e
                    // 继续尝试下一个 URL
                }
            }

            val guidance = "All verified download sources failed. " +
                "Manual install from $GITHUB_RELEASES_PAGE (then set rsyncPath in settings), or switch to SFTP fallback."
            Result.failure(lastError ?: IllegalStateException(guidance))
        } catch (e: Throwable) {
            LOG.error("rsync download and install failed", e)
            Result.failure(e)
        }
    }

    /**
     * 下载 zip 文件到临时目录。
     */
    private fun downloadZip(url: String, onProgress: (Int) -> Unit): File {
        val tempFile = Files.createTempFile("deployx_rsync_", ".zip").toFile()
        tempFile.deleteOnExit()

        HttpRequests.request(url)
            .connectTimeout(15000)
            .readTimeout(60000)
            .saveToFile(tempFile, null)

        if (tempFile.length() < 1024) {
            throw IllegalStateException("Downloaded file too small (${tempFile.length()} bytes), possibly an error page")
        }

        onProgress(100)
        return tempFile
    }

    /**
     * 校验后的安装：先解压到暂存目录并确认 rsync.exe 存在，成功后才替换旧安装，
     * 避免下载/解压失败把当前可用版本删掉（1.1.3 8.3）。
     */
    internal fun installFrom(zipFile: File, installDir: File): File {
        val staging = File(installDir.parentFile, installDir.name + ".staging")
        staging.deleteRecursively()
        try {
            val rsyncExe = unzipTo(zipFile, staging)
            if (installDir.exists()) {
                installDir.deleteRecursively()
            }
            if (!staging.renameTo(installDir)) {
                throw IllegalStateException("Failed to swap staged rsync install into $installDir")
            }
            // 目录已改名：把返回路径映射到正式安装位置
            val relative = rsyncExe.relativeTo(staging)
            return File(installDir, relative.path)
        } catch (e: Throwable) {
            staging.deleteRecursively()
            throw e
        }
    }

    /** 校验后的安装（使用默认安装目录） */
    private fun unzipAndFindRsync(zipFile: File): File = installFrom(zipFile, installDir)

    /**
     * 解压 zip 到目标目录并查找 rsync.exe。
     *
     * rsync-win.zip 的结构通常是 cygwin64/ 目录下包含 rsync.exe、ssh.exe 等，
     * 也可能直接在根目录。这里递归查找第一个 rsync.exe。
     *
     * 1.1.3 8.3：zip slip 防护改用 Path.normalize()+startsWith(installDirPath)，
     * 带目录边界比较，避免 `installDir-evil` 这类前缀误判。
     */
    internal fun unzipTo(zipFile: File, targetDir: File): File {
        targetDir.mkdirs()
        val targetPath = targetDir.toPath().normalize().toAbsolutePath()

        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val entryFile = File(targetDir, entry.name)
                if (entry.isDirectory) {
                    entryFile.mkdirs()
                } else {
                    // 防止 zip slip 攻击：确保解压路径在目标目录内（normalize + 目录边界）
                    val destPath = entryFile.toPath().normalize().toAbsolutePath()
                    if (!destPath.startsWith(targetPath)) {
                        throw SecurityException("Zip entry outside target dir: ${entry.name}")
                    }
                    entryFile.parentFile?.mkdirs()
                    Files.copy(zis, entryFile.toPath())
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        // 递归查找 rsync.exe
        return findRsyncExe(targetDir)
            ?: throw IllegalStateException("rsync.exe not found in extracted archive")
    }

    /**
     * 递归查找目录中的 rsync.exe。
     */
    private fun findRsyncExe(dir: File): File? {
        val files = dir.listFiles() ?: return null
        for (file in files) {
            if (file.isFile && file.name.equals("rsync.exe", ignoreCase = true)) {
                return file
            }
        }
        for (file in files) {
            if (file.isDirectory) {
                findRsyncExe(file)?.let { return it }
            }
        }
        return null
    }
}
