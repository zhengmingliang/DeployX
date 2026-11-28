package com.alianga.idea.deploy.ssh

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 1.1.3（docs/1.1.3-预计增强.md 2.5）：rsync 参数统一构造契约测试。
 *
 * 覆盖：默认选项、自定义选项、含引号、含空格、压缩开关、进度开关、out-format 始终存在。
 *
 * @author 郑明亮
 */
class RsyncArgumentsBuilderTest {

    private val outFormat = "::%n::"

    @Test
    fun defaultOptionsAreTyped() {
        val opts = RsyncArgumentsBuilder.buildTransferOptions("", compress = true, showProgress = true, outFormat = outFormat)
        assertEquals(listOf("-a", "-z", "--progress", "--stats", "--out-format=$outFormat"), opts)
    }

    @Test
    fun compressFlagMapsFromSetting() {
        val noCompress = RsyncArgumentsBuilder.buildTransferOptions("", compress = false, showProgress = true, outFormat = outFormat)
        assertFalse(noCompress.contains("-z"), "compress=false 不得生成 -z")
        assertTrue(noCompress.contains("-a"))
        assertTrue(noCompress.contains("--out-format=$outFormat"))
    }

    @Test
    fun progressFlagMapsFromSetting() {
        val opts = RsyncArgumentsBuilder.buildTransferOptions("", compress = true, showProgress = false, outFormat = outFormat)
        assertFalse(opts.contains("--progress"))
        assertTrue(opts.contains("--stats"))
    }

    @Test
    fun customOptionsAreKeptAndOutFormatAlwaysAdded() {
        val opts = RsyncArgumentsBuilder.buildTransferOptions(
            "-avz --delete", compress = true, showProgress = true, outFormat = outFormat
        )
        assertEquals(listOf("-avz", "--delete", "--out-format=$outFormat"), opts)
    }

    @Test
    fun customOwnOutFormatIsRespectedNotDuplicated() {
        val opts = RsyncArgumentsBuilder.buildTransferOptions(
            "--out-format=%f ", compress = true, showProgress = true, outFormat = outFormat
        )
        assertEquals(1, opts.count { it.startsWith("--out-format=") })
        assertEquals("--out-format=%f", opts.first { it.startsWith("--out-format=") })
    }

    @Test
    fun quotedParsingPreservesSpaces() {
        val parsed = RsyncArgumentsBuilder.parseUserOptions("""--exclude='*. log' -avz --other="a b" """)
        assertEquals(listOf("--exclude=*. log", "-avz", "--other=a b"), parsed)
    }

    @Test
    fun lexerHandlesTabsMultipleSpacesAndEscapes() {
        assertEquals(
            listOf("-a", "b c", "x"),
            RsyncArgumentsBuilder.parseUserOptions("  -a\tb\\ c   x  ")
        )
        // 单引号内反斜杠为字面量；引号本身被剥离（token 为参数值本身）
        assertEquals(
            listOf("--x=\\n"),
            RsyncArgumentsBuilder.parseUserOptions("""--x='\n'""")
        )
        // 空输入
        assertTrue(RsyncArgumentsBuilder.parseUserOptions("").isEmpty())
        assertTrue(RsyncArgumentsBuilder.parseUserOptions("   ").isEmpty())
    }

    @Test
    fun outFormatNeverLostEvenWithCustomOptions() {
        // 此前非空自定义参数会跳过内部 --out-format，文件列表退化为启发式
        listOf("-avz", "--delete", "--itemize-changes").forEach { custom ->
            val opts = RsyncArgumentsBuilder.buildTransferOptions(custom, true, true, outFormat)
            assertTrue(opts.contains("--out-format=$outFormat"), "custom=$custom")
        }
    }
}
