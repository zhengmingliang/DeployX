package com.alianga.idea.deploy.model

/**
 * 1.1.3：前后置命令失败语义（docs/1.1.3-预计增强.md 2.1）。
 *
 * Deploy 默认前置失败即终止、后置失败计入整体失败；只有显式 WARN 才允许继续，
 * 消除「服务未启动但部署成功」的假阳性。单路径、批量和历史重试共用同一策略。
 */
enum class CommandFailurePolicy {
    /** 命令失败时中止部署 / 计入整体失败（默认） */
    FAIL,

    /** 命令失败时仅警告并继续（显式 opt-in，兼容 1.1.2 及之前的行为） */
    WARN;

    companion object {
        /** 按名称解析；null 或未知值回退默认 FAIL（不因旧/坏配置放宽安全语义） */
        fun parseOrDefault(value: String?): CommandFailurePolicy =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: FAIL
    }
}
