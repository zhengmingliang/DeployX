package com.alianga.idea.deploy.util

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * P2-16 回归测试：RsyncDownloader 下载包的 SHA-256 完整性校验。
 * 校验失败必须抛 SecurityException（拒绝解压执行），哈希未 pin 时跳过并放行（过渡状态）。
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
        val original = RsyncDownloader.EXPECTED_SHA256
        try {
            replaceExpected(pinned)
            RsyncDownloader.verifyChecksum(f, "https://example/rsync-win.zip") // 不抛即通过
        } finally {
            replaceExpected(original)
        }
    }

    @Test
    fun verifyChecksumThrowsSecurityExceptionOnMismatch() {
        val f = writeZip("tampered-payload")
        val pinned = mapOf("https://example/rsync-win.zip" to "deadbeef".repeat(8))
        val original = RsyncDownloader.EXPECTED_SHA256
        try {
            replaceExpected(pinned)
            val ex = assertThrows(SecurityException::class.java) {
                RsyncDownloader.verifyChecksum(f, "https://example/rsync-win.zip")
            }
            assertTrue(ex.message!!.contains("SHA-256"), "错误信息应指明校验失败原因")
        } finally {
            replaceExpected(original)
        }
    }

    @Test
    fun verifyChecksumSkipsWhenNoPinnedHash() {
        // 当前上游尚未公布 checksum：EXPECTED_SHA256 全为 null，校验应跳过放行（仅告警）
        val f = writeZip("any-content")
        RsyncDownloader.verifyChecksum(f, RsyncDownloader.GITHUB_DOWNLOAD_URL) // 不抛即通过
    }

    private fun replaceExpected(newMap: Map<String, String?>) {
        @Suppress("UNCHECKED_CAST")
        val liveMap = RsyncDownloader.EXPECTED_SHA256 as MutableMap<String, String?>
        liveMap.clear()
        liveMap.putAll(newMap)
    }
}
