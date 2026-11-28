package com.alianga.idea.deploy.service

import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * 1.1.3（docs/1.1.3-预计增强.md 7.1）：运行事件 JSONL 日志。
 *
 * 验收：任一错误均可通过 runId 找到对应目标、阶段、终态；日志文件大小有硬上限（轮转）。
 *
 * @author 郑明亮
 */
class RunEventLoggerTest {

    @TempDir
    lateinit var dir: File

    private fun event(runId: String, server: String, stage: String, status: String, filler: String = "") =
        RunEventLogger.RunEvent(
            runId = runId, targetRunId = "$runId:$server", serverId = server, targetPath = "/srv/$server",
            stage = stage, status = status, durationMs = 100, bytesDone = 42, attempts = 2,
            backend = "rsync", errorCode = if (status == "fail") "NETWORK" else null
        ) // filler 字段不直接支持——通过 stage 长度控制行大小

    @Test
    fun eventsAreWrittenAsJsonlAndRetrievableByRunId() {
        val logFile = File(dir, "runs/events.jsonl")
        val logger = RunEventLogger(logFile)
        logger.log(event("run-1", "srvA", "upload", "running"))
        logger.log(event("run-1", "srvA", "upload", "ok", filler = ""))
        logger.log(event("run-1", "srvB", "post", "fail"))
        logger.log(event("run-2", "srvA", "backup", "ok"))
        logger.flushForTest()

        val gson = Gson()
        val lines = logFile.readLines().filter { it.isNotBlank() }
        assertEquals(4, lines.size)
        // 任一错误均可通过 runId 找到目标/阶段/终态/错误码
        val fail = lines.map { gson.fromJson(it, RunEventLogger.RunEvent::class.java) }
            .first { it.runId == "run-1" && it.status == "fail" }
        assertEquals("srvB", fail.serverId)
        assertEquals("run-1:srvB", fail.targetRunId)
        assertEquals("post", fail.stage)
        assertEquals("NETWORK", fail.errorCode)
        assertEquals("rsync", fail.backend)
        assertEquals(2, fail.attempts)
    }

    @Test
    fun rotationKeepsFileUnderHardCap() {
        val logFile = File(dir, "runs/events.jsonl")
        // 小分卷上限（~1KB）+ 最多 3 个分卷 → 总容量硬上限
        val logger = RunEventLogger(logFile, maxFileBytes = 1024, maxFiles = 3)
        val bigPayload = "x".repeat(80)
        repeat(30) { i ->
            logger.log(
                RunEventLogger.RunEvent(
                    runId = "r", targetRunId = "r:s", serverId = "s", targetPath = "/t",
                    stage = "upload", status = "ok", durationMs = 1, bytesDone = 1,
                    backend = bigPayload
                )
            )
        }
        logger.flushForTest()

        // 主文件不超过单分卷上限
        assertTrue(logFile.length() <= 1024, "主文件 ${logFile.length()} 超过上限")
        // 分卷数不超过 3（主 + 2 滚动）
        val rolls = File(dir, "runs").listFiles { f -> f.name.startsWith("events-") }?.size ?: 0
        assertTrue(rolls <= 2, "滚动分卷 $rolls 超过上限")
        // 总容量硬上限 = 3 × 1KB
        val total = File(dir, "runs").listFiles()!!.sumOf { it.length() }
        assertTrue(total <= 1024 * 3 + 64, "总容量 $total 超过硬上限")
    }

    @Test
    fun fromStageEventMapsTaskEventFields() {
        val logFile = File(dir, "runs/events.jsonl")
        val logger = RunEventLogger(logFile)
        RunEventLogger.fromStageEvent(
            TaskEvent("task-9", "srv-1", DeploymentStep.UPLOAD, TaskEvent.StageStatus.OK,
                bytesDone = 1024, durationMs = 500, errorCode = null),
            targetPath = "/srv/app",
            backend = "rsync", attempts = 3, logger = logger
        )
        logger.flushForTest()
        val event = Gson().fromJson(logFile.readLines().first(), RunEventLogger.RunEvent::class.java)
        assertEquals("task-9", event.runId)
        assertEquals("task-9:srv-1", event.targetRunId)
        assertEquals("upload", event.stage)
        assertEquals("ok", event.status)
        assertEquals(1024L, event.bytesDone)
        assertEquals(3, event.attempts)
    }
}
