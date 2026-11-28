package com.alianga.idea.deploy.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 1.1.3（docs/1.1.3-预计增强.md 8.3）：Windows rsync 下载强制校验。
 *
 * 验收：无哈希拒绝安装、哈希不匹配拒绝安装、恶意 ZIP 条目拒绝解压；
 * 校验失败时旧版本仍可用（先暂存校验再替换）。
 *
 * @author 郑明亮
 */
class RsyncDownloaderSecurityTest {

    @TempDir
    lateinit var dir: File

    private fun makeZip(entries: Map<String, String>): File {
        val zip = File(dir, "test-${entries.hashCode()}.zip")
        ZipOutputStream(zip.outputStream().buffered()).use { zos ->
            entries.forEach { (name, content) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.US_ASCII))
                zos.closeEntry()
            }
        }
        return zip
    }

    @Test
    fun sha256HexMatchesKnownVector() {
        val empty = File(dir, "empty.bin").apply { writeBytes(ByteArray(0)) }
        // SHA-256("") 的已知向量
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", RsyncDownloader.sha256Hex(empty))
        val abc = File(dir, "abc.bin").apply { writeText("abc") }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", RsyncDownloader.sha256Hex(abc))
    }

    @Test
    fun missingHashRefusesToInstall() {
        val zip = makeZip(mapOf("cygwin64/rsync.exe" to "MZfake"))
        val ex = assertThrows(SecurityException::class.java) {
            RsyncDownloader.verifyChecksum(zip, "https://unverified.example/rsync-win.zip")
        }
        assertTrue(ex.message!!.contains("No pinned SHA-256"), ex.message)
    }

    @Test
    fun hashMismatchRefusesToInstall() {
        val zip = makeZip(mapOf("cygwin64/rsync.exe" to "MZfake"))
        val ex = assertThrows(SecurityException::class.java) {
            RsyncDownloader.verifyChecksum(zip, RsyncDownloader.GITHUB_DOWNLOAD_URL, expectedOverride = "deadbeef".repeat(8))
        }
        assertTrue(ex.message!!.contains("failed SHA-256 verification"), ex.message)
    }

    @Test
    fun matchingHashPasses() {
        val zip = makeZip(mapOf("cygwin64/rsync.exe" to "MZfake"))
        val actual = RsyncDownloader.sha256Hex(zip)
        // 与实际哈希一致 → 校验通过（不抛异常）
        RsyncDownloader.verifyChecksum(zip, RsyncDownloader.GITHUB_DOWNLOAD_URL, expectedOverride = actual)
    }

    @Test
    fun officialReleaseDigestIsPinned() {
        // 固定版本 URL 已内置官方 digest（GitHub API 公布值），不再是浮动的 latest
        assertEquals(
            "71aace2c517f2b2d250ab0b30f9e8c9bbb5d7b234fadcfbfae3719fe503efb9d",
            RsyncDownloader.EXPECTED_SHA256[RsyncDownloader.GITHUB_DOWNLOAD_URL]
        )
        assertTrue(RsyncDownloader.GITHUB_DOWNLOAD_URL.contains("/releases/download/v0.1.3/"))
        // 无哈希的镜像源不得进入自动安装链
        assertEquals(null, RsyncDownloader.EXPECTED_SHA256[RsyncDownloader.MIRROR_DOWNLOAD_URL])
    }

    @Test
    fun zipSlipEntryIsRejected() {
        val zip = makeZip(mapOf("../evil.txt" to "malware"))
        val target = File(dir, "target1")
        val ex = assertThrows(SecurityException::class.java) {
            RsyncDownloader.unzipTo(zip, target)
        }
        assertTrue(ex.message!!.contains("outside target dir"), ex.message)
        // 恶意条目没有落到目标目录之外
        assertTrue(!File(dir, "evil.txt").exists())
    }

    @Test
    fun siblingDirectoryPrefixIsNotAcceptedAsInside() {
        // 条目名 ../target1-evil/... 在旧 canonicalPath.startsWith 判断下会误判为目录内
        val zip = makeZip(mapOf("../target2-evil/rsync.exe" to "MZfake"))
        val target = File(dir, "target2")
        val ex = assertThrows(SecurityException::class.java) {
            RsyncDownloader.unzipTo(zip, target)
        }
        assertTrue(ex.message!!.contains("outside target dir"), ex.message)
        assertTrue(!File(dir, "target2-evil").exists())
    }

    @Test
    fun normalZipExtractsAndFindsRsync() {
        val zip = makeZip(
            mapOf(
                "cygwin64/rsync.exe" to "MZrsync",
                "cygwin64/ssh.exe" to "MZssh",
                "readme.txt" to "hi"
            )
        )
        val target = File(dir, "target3")
        val rsync = RsyncDownloader.unzipTo(zip, target)
        assertTrue(rsync.path.contains("cygwin64"), rsync.path)
        assertTrue(rsync.exists())
        assertEquals("MZrsync", rsync.readText())
    }

    @Test
    fun failedInstallKeepsOldVersionIntact() {
        // 旧安装（可用版本）
        val installDir = File(dir, "install")
        File(installDir, "cygwin64").mkdirs()
        val oldRsync = File(installDir, "cygwin64/rsync.exe")
        oldRsync.writeText("MZold-good")

        // 新包缺少 rsync.exe → 安装失败
        val badZip = makeZip(mapOf("cygwin64/ssh.exe" to "MZssh-only"))
        assertThrows(IllegalStateException::class.java) {
            RsyncDownloader.installFrom(badZip, installDir)
        }
        // 旧版本未被破坏
        assertTrue(oldRsync.exists(), "安装失败时旧版本必须仍可用")
        assertEquals("MZold-good", oldRsync.readText())
        // 暂存目录已清理
        assertTrue(!File(dir, "install.staging").exists())
    }

    @Test
    fun successfulInstallReplacesOldVersion() {
        val installDir = File(dir, "install2")
        File(installDir, "cygwin64").mkdirs()
        File(installDir, "cygwin64/rsync.exe").writeText("MZold")

        val newZip = makeZip(mapOf("cygwin64/rsync.exe" to "MZnew"))
        val rsync = RsyncDownloader.installFrom(newZip, installDir)
        assertEquals("MZnew", rsync.readText())
        assertTrue(!File(dir, "install2.staging").exists())
    }
}
