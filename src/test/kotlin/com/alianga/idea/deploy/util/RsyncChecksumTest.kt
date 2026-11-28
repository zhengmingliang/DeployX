package com.alianga.idea.deploy.util

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * P2-16 回归测试：RsyncDownloader 下载包的 SHA-256 完整性校验。
 * 1.1.3 8.3 更新契约：校验失败或哈希未 pin 均必须抛 SecurityException（拒绝解压执行），
 * 不再「未 pin 时跳过放行」。
 */
class RsyncChecksumTest {

    @TempDir
    lateinit var tmp: File

    private fun writeZip(content: String): File =
        File(tmp, "rsync-win-${System.nanoTime()}.zip").apply { writeText(content) }

    @Test
    fun sha256HexProducesStableKnownDigest() {
        val f = writeZip("hello")
        // "hello" 的 SHA-256 标准测试向量
        assertEquals(
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
            RsyncDownloader.sha256Hex(f)
        )
    }

    @Test
    fun verifyChecksumPassesWhenHashMatches() {
        val f = writeZip("payload")
        val digest = RsyncDownloader.sha256Hex(f)
        // pin 上该文件的哈希后校验必须通过
        val pinned = mapOf("https://example/rsync-win.zip" to digest)
        replaceExpected(pinned)
        try {
            RsyncDownloader.verifyChecksum(f, "https://example/rsync-win.zip") // 不抛即通过
        } finally {
            restoreExpected()
        }
    }

    @Test
    fun verifyChecksumThrowsSecurityExceptionOnMismatch() {
        val f = writeZip("tampered-payload")
        val pinned = mapOf("https://example/rsync-win.zip" to "deadbeef".repeat(8))
        replaceExpected(pinned)
        try {
            val ex = assertThrows(SecurityException::class.java) {
                RsyncDownloader.verifyChecksum(f, "https://example/rsync-win.zip")
            }
            assertTrue(ex.message!!.contains("SHA-256"), "错误信息应指明校验失败原因")
        } finally {
            restoreExpected()
        }
    }

    @Test
    fun missingPinnedHashRefusesToInstall() {
        // 1.1.3 8.3：哈希未 pin → 拒绝安装未校验二进制（改引导手动安装或 SFTP），不再跳过放行
        val f = writeZip("any-content")
        replaceExpected(mapOf("https://example/rsync-win.zip" to null))
        try {
            val ex = assertThrows(SecurityException::class.java) {
                RsyncDownloader.verifyChecksum(f, "https://example/rsync-win.zip")
            }
            assertTrue(ex.message!!.contains("No pinned SHA-256"), ex.message)
        } finally {
            restoreExpected()
        }
    }

    /** 测试期间保存的 pin 表快照栈（恢复源必须是真实快照，不能是同一实例引用） */
    private val snapshots = ArrayDeque<Map<String, String?>>()

    private fun replaceExpected(newMap: Map<String, String?>) {
        // 快照真实的当前内容（同一实例引用的 clear 会把恢复源也清空）
        @Suppress("UNCHECKED_CAST")
        val liveMap = RsyncDownloader.EXPECTED_SHA256 as MutableMap<String, String?>
        snapshots.addLast(HashMap(liveMap))
        liveMap.clear()
        liveMap.putAll(newMap)
    }

    private fun restoreExpected() {
        val snapshot = snapshots.removeLastOrNull() ?: return
        @Suppress("UNCHECKED_CAST")
        val liveMap = RsyncDownloader.EXPECTED_SHA256 as MutableMap<String, String?>
        liveMap.clear()
        liveMap.putAll(snapshot)
    }
}
