package com.alianga.idea.deploy.service

import com.google.gson.Gson
import java.io.File

/**
 * 1.1.3（docs/1.1.3-预计增强.md 7.3）：阶段耗时与可靠性统计。
 *
 * 从运行事件 JSONL（[RunEventLogger]）聚合本地统计：成功率、平均阶段耗时、
 * 后端分布、错误码 Top N、重试次数。默认仅本地保存，不上传任何用户路径。
 *
 * @author 郑明亮
 */
object RunStats {

    /** 聚合结果 */
    data class Stats(
        /** 目标级终态计数（按 targetRunId 的最后终态事件归类） */
        val targetsTotal: Int,
        val targetsSuccess: Int,
        val targetsPartial: Int,
        val targetsFailed: Int,
        val targetsCancelled: Int,
        /** 各阶段平均耗时（毫秒，仅统计终态事件携带的 durationMs） */
        val avgDurationMsByStage: Map<String, Long>,
        /** 后端分布（事件出现次数） */
        val backendDistribution: Map<String, Int>,
        /** 错误码 Top N（按出现次数倒序） */
        val topErrorCodes: List<Pair<String, Int>>,
        /** 重试事件次数（attempts > 1 的事件数） */
        val retryEvents: Int
    ) {
        /** 目标成功率（百分比，0-100；无目标时 -1 表示不适用） */
        val successRatePercent: Int
            get() = if (targetsTotal == 0) -1 else (targetsSuccess * 100) / targetsTotal
    }

    private val gson = Gson()

    /** 从单个 JSONL 文件加载事件（损坏行跳过） */
    fun loadEvents(logFile: File): List<RunEventLogger.RunEvent> {
        if (!logFile.exists()) return emptyList()
        return logFile.readLines().mapNotNull { line ->
            runCatching { gson.fromJson(line, RunEventLogger.RunEvent::class.java) }.getOrNull()
        }
    }

    /** 聚合目录下全部分卷（events.jsonl + events-*.jsonl） */
    fun loadAllEvents(runsDir: File): List<RunEventLogger.RunEvent> =
        runsDir.listFiles { f -> f.name.startsWith("events") && f.extension == "jsonl" }
            .orEmpty()
            .flatMap { loadEvents(it) }

    /** 聚合统计 */
    fun aggregate(events: List<RunEventLogger.RunEvent>): Stats {
        // 目标级终态判定：按 targetRunId 分组，取最后一条终态事件；
        // 失败阶段为解压/后置且上传已成功 → 部分成功（文件已生效但部署未完成）
        var success = 0
        var partial = 0
        var failed = 0
        var cancelled = 0
        var targetsTotal = 0
        events.groupBy { it.targetRunId }.forEach { (_, group) ->
            val lastTerminal = group.lastOrNull { it.status.lowercase() in TERMINAL_STATUSES } ?: return@forEach
            targetsTotal++
            val failedStage = group.firstOrNull { it.status.lowercase() == "fail" }?.stage
            when {
                lastTerminal.status == "cancelled" -> cancelled++
                lastTerminal.status == "ok" -> success++
                failedStage in setOf("unzip", "post") &&
                        group.any { it.stage == "upload" && it.status == "ok" } -> partial++
                else -> failed++
            }
        }

        // 阶段平均耗时
        val durationsByStage = events.filter { it.durationMs > 0 }.groupBy { it.stage }
        val avgDuration = durationsByStage.mapValues { (_, group) ->
            group.sumOf { it.durationMs } / group.size
        }

        // 后端分布
        val backendDist = events.mapNotNull { it.backend }
            .groupingBy { it }.eachCount()

        // 错误码 Top N
        val topErrors = events.mapNotNull { it.errorCode }
            .groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }.take(5)
            .map { it.key to it.value }

        val retries = events.count { (it.attempts ?: 1) > 1 }

        return Stats(
            targetsTotal = targetsTotal,
            targetsSuccess = success,
            targetsPartial = partial,
            targetsFailed = failed,
            targetsCancelled = cancelled,
            avgDurationMsByStage = avgDuration,
            backendDistribution = backendDist,
            topErrorCodes = topErrors,
            retryEvents = retries
        )
    }

    private val TERMINAL_STATUSES = setOf("ok", "fail", "cancelled")

    /** 便捷：聚合默认运行日志目录 */
    fun aggregateDefault(): Stats = aggregate(loadAllEvents(defaultRunsDir()))

    fun defaultRunsDir(): File = File(File(System.getProperty("user.home"), ".deploy-x"), "runs")

    /** 面向用户的统计摘要文本 */
    fun formatSummary(stats: Stats): String = buildString {
        appendLine("Targets: ${stats.targetsTotal} (success ${stats.targetsSuccess}, partial ${stats.targetsPartial}, failed ${stats.targetsFailed}, cancelled ${stats.targetsCancelled})")
        if (stats.successRatePercent >= 0) appendLine("Success rate: ${stats.successRatePercent}%")
        appendLine("Retry events: ${stats.retryEvents}")
        if (stats.avgDurationMsByStage.isNotEmpty()) {
            appendLine("Avg duration by stage: " + stats.avgDurationMsByStage.entries
                .sortedBy { it.key }.joinToString(", ") { "${it.key}=${it.value}ms" })
        }
        if (stats.backendDistribution.isNotEmpty()) {
            appendLine("Backends: " + stats.backendDistribution.entries.joinToString(", ") { "${it.key}=${it.value}" })
        }
        if (stats.topErrorCodes.isNotEmpty()) {
            appendLine("Top error codes: " + stats.topErrorCodes.joinToString(", ") { "${it.first}=${it.second}" })
        }
    }
}
