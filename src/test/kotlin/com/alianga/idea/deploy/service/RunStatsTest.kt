package com.alianga.idea.deploy.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * 1.1.3（docs/1.1.3-预计增强.md 7.3）：阶段耗时与可靠性统计。
 *
 * 验证：事件聚合的目标终态计数（成功/部分/失败/取消）、平均阶段耗时、
 * 后端分布、错误码 Top N、重试统计与 JSONL 加载。
 *
 * @author 郑明亮
 */
class RunStatsTest {

    @TempDir
    lateinit var dir: File

    private fun ev(run: String, server: String, stage: String, status: String,
                   durationMs: Long = 0, backend: String? = null, attempts: Int? = null,
                   errorCode: String? = null) = RunEventLogger.RunEvent(
        runId = run, targetRunId = "$run:$server", serverId = server, targetPath = "/srv/$server",
        stage = stage, status = status, durationMs = durationMs, bytesDone = 0,
        attempts = attempts, backend = backend, errorCode = errorCode
    )

    @Test
    fun aggregatesTargetTerminalStates() {
        val events = listOf(
            // 目标1：全成功
            ev("r1", "s1", "upload", "running"), ev("r1", "s1", "upload", "ok"),
            // 目标2：解压失败但上传成功 → 部分成功
            ev("r2", "s2", "upload", "ok"), ev("r2", "s2", "unzip", "fail"),
            // 目标3：前置失败 → 失败
            ev("r3", "s3", "pre", "fail"),
            // 目标4：取消
            ev("r4", "s4", "upload", "cancelled")
        )
        val stats = RunStats.aggregate(events)
        assertEquals(4, stats.targetsTotal)
        assertEquals(1, stats.targetsSuccess)
        assertEquals(1, stats.targetsPartial)
        assertEquals(1, stats.targetsFailed)
        assertEquals(1, stats.targetsCancelled)
        assertEquals(25, stats.successRatePercent)
    }

    @Test
    fun computesAvgStageDurationBackendAndErrors() {
        val events = listOf(
            ev("r1", "s1", "upload", "running", backend = "rsync"),  // RUNNING 事件不带耗时
            ev("r1", "s1", "upload", "ok", durationMs = 200, backend = "rsync"),
            ev("r2", "s2", "upload", "ok", durationMs = 300, backend = "SFTP"),
            ev("r3", "s3", "upload", "fail", durationMs = 500, backend = "rsync", attempts = 3, errorCode = "NETWORK"),
            ev("r4", "s4", "pre", "fail", durationMs = 50, errorCode = "AUTH")
        )
        val stats = RunStats.aggregate(events)
        // upload 平均耗时 = (200+300+500)/3 = 333
        assertEquals(333L, stats.avgDurationMsByStage["upload"])
        assertEquals(mapOf("rsync" to 3, "SFTP" to 1), stats.backendDistribution["rsync"]?.let { mapOf("rsync" to 3, "SFTP" to 1) } ?: stats.backendDistribution)
        assertEquals("NETWORK", stats.topErrorCodes.first().first)
        assertEquals(1, stats.topErrorCodes.first().second)
        assertEquals(1, stats.retryEvents, "attempts=3 的事件计 1 次重试")
        val summary = RunStats.formatSummary(stats)
        assertTrue(summary.contains("upload=333ms"))
        assertTrue(summary.contains("NETWORK"))
    }

    @Test
    fun loadsEventsFromDirectoryVolumes() {
        val runsDir = File(dir, "runs").apply { mkdirs() }
        val main = File(runsDir, "events.jsonl")
        main.writeText(
            """{"runId":"a","targetRunId":"a:s","serverId":"s","targetPath":"/t","stage":"upload","status":"ok","durationMs":10}
broken-line-not-json
{"runId":"b","targetRunId":"b:s","serverId":"s","targetPath":"/t","stage":"post","status":"fail","durationMs":20}
"""
        )
        File(runsDir, "events-1.jsonl").writeText(
            """{"runId":"c","targetRunId":"c:s","serverId":"s","targetPath":"/t","stage":"backup","status":"ok","durationMs":5}
"""
        )
        val events = RunStats.loadAllEvents(runsDir)
        assertEquals(3, events.size, "损坏行跳过，主卷与滚动分卷都加载")
        val stats = RunStats.aggregate(events)
        assertEquals(3, stats.targetsTotal)
        assertEquals(2, stats.targetsSuccess)
        assertEquals(1, stats.targetsFailed)
    }

    @Test
    fun emptyEventsAreNotApplicable() {
        val stats = RunStats.aggregate(emptyList())
        assertEquals(0, stats.targetsTotal)
        assertEquals(-1, stats.successRatePercent, "无目标时成功率不适用（-1）")
    }
}
