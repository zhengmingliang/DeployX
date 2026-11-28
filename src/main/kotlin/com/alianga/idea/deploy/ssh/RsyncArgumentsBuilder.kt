package com.alianga.idea.deploy.ssh

/**
 * 1.1.3（docs/1.1.3-预计增强.md 2.5）：rsync 参数统一构造器。
 *
 * - 类型化生成 -a / -z（compress 配置统一映射）/ --progress / --stats
 * - 机器解析所需的 --out-format **始终独立添加**（此前用户自定义选项会跳过内部
 *   out-format，文件列表只能退化为启发式判断）
 * - 自定义参数使用支持引号的词法解析（此前按空白拆分，含空格路径/排除规则失效）
 *
 * @author 郑明亮
 */
internal object RsyncArgumentsBuilder {

    /**
     * 构造传输选项列表。
     *
     * @param userOptions 用户自定义选项原文（设置面板 rsyncOptions；可含引号）
     * @param compress 压缩开关（FileSyncSettings.compress 的统一映射；仅默认分支生效）
     * @param showProgress 进度开关（仅默认分支生效）
     * @param outFormat 机器解析文件行所需的 --out-format 值（始终独立添加，用户自带时尊重用户值）
     */
    fun buildTransferOptions(
        userOptions: String,
        compress: Boolean,
        showProgress: Boolean,
        outFormat: String
    ): List<String> {
        val parsed = parseUserOptions(userOptions)
        if (parsed.isEmpty()) {
            return buildList {
                add("-a")
                if (compress) add("-z")
                if (showProgress) add("--progress")
                add("--stats")
                add("--out-format=$outFormat")
            }
        }
        return buildList {
            addAll(parsed)
            // 机器解析所需：--out-format 始终独立添加；用户自带时尊重用户值，不重复
            if (parsed.none { it.startsWith("--out-format=") }) add("--out-format=$outFormat")
        }
    }

    /**
     * 支持引号的词法解析：
     * - 单引号内的空白与双引号均为字面量（单引号内反斜杠也是字面量，符合 shell 语义）
     * - 双引号内反斜杠转义下一个字符
     * - 引号外反斜杠转义下一个字符
     * - 空白（空格/Tab）在引号外拆分 token
     */
    fun parseUserOptions(options: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var inSingle = false
        var inDouble = false
        var escaped = false
        var hasToken = false

        fun flush() {
            if (hasToken) {
                result.add(current.toString())
                current.setLength(0)
                hasToken = false
            }
        }

        options.forEach { c ->
            when {
                escaped -> {
                    current.append(c)
                    escaped = false
                }
                c == '\\' && !inSingle -> {
                    escaped = true
                    hasToken = true
                }
                c == '\'' && !inDouble -> {
                    inSingle = !inSingle
                    hasToken = true
                }
                c == '"' && !inSingle -> {
                    inDouble = !inDouble
                    hasToken = true
                }
                c.isWhitespace() && !inSingle && !inDouble -> flush()
                else -> {
                    current.append(c)
                    hasToken = true
                }
            }
        }
        flush()
        return result
    }
}
