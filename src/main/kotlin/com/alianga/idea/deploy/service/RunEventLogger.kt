package com.alianga.idea.deploy.service

import com.google.gson.Gson
import java.io.File

/**
 * 1.1.3（docs/1.1.3-预计增强.md 7.1）：全链路运行事件 JSONL 日志。
 *
 * 每次任务生成 runId（=taskId），每个目标 targetRunId（`runId:serverId`）；
 * 异步单线程追加 JSONL，字段包含阶段、状态、耗时、字节数、错误码。
 * 任一错误都可通过 runId 找到对应目标、阶段与终态。
 *
 * 文件轮转与硬上限：单文件超过 [maxFileBytes] 时滚动为 `events-1.jsonl...events-N.jsonl`，
 * 最多保留 [maxFiles] 个分卷（总容量有硬上限），超出删除最旧分卷。
 *
 * @author 郑明亮
 */
class RunEventLogger(
    private val logFile: File,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val maxFiles: Int = DEFAULT_MAX_FILES
) {

    /** 运行事件（JSONL 每行一条） */
    data class RunEvent(
        val runId: String,
        val targetRunId: String,
        val serverId: String,
        val targetPath: String,
        val stage: String,
        val status: String,
        val timestamp: Long = System.currentTimeMillis(),
        val durationMs: Long = 0,
        val bytesDone: Long = 0,
        /** 实际尝试次数（重试后 >1；未知为 null） */
        val attempts: Int? = null,
        /** 传输后端（rsync / SFTP / LOCAL；未知为 null） */
        val backend: String? = null,
        val errorCode: String? = null
    )

    private val gson = Gson()
    private val writeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "DeployX-runlog").apply { isDaemon = true }
    }

    /** 异步追加事件（失败不影响部署流程，仅记日志） */
    fun log(event: RunEvent) {
        runCatching { writeExecutor.execute { append(event) } }
            .onFailure {
                com.intellij.openapi.diagnostic.Logger.getInstance(RunEventLogger::class.java)
                    .warn("Failed to schedule run event", it)
            }
    }

    /** 写线程内：轮转检查 + 追加一行 JSON */
    private fun append(event: RunEvent) {
        runCatching {
            logFile.parentFile?.mkdirs()
            if (logFile.exists() && logFile.length() >= maxFileBytes) {
                rotate()
            }
            logFile.appendText(gson.toJson(event) + "\n")
            // 硬上限：单行超过分卷上限时立即滚动（保证任何时刻主文件 ≤ maxFileBytes）
            if (logFile.length() > maxFileBytes) {
                rotate()
            }
        }.onFailure {
            com.intellij.openapi.diagnostic.Logger.getInstance(RunEventLogger::class.java)
                .warn("Failed to write run event", it)
        }
    }

    /** events.jsonl → events-1.jsonl → ... → events-N.jsonl（N 超限删除最旧） */
    private fun rotate() {
        val base = logFile.nameWithoutExtension
        val ext = logFile.extension
        val parent = logFile.parentFile ?: return
        for (i in (maxFiles - 1) downTo 1) {
            val src = File(parent, "$base-$i.$ext")
            if (src.exists()) {
                if (i == maxFiles - 1) {
                    src.delete()
                } else {
                    src.renameTo(File(parent, "$base-${i + 1}.$ext"))
                }
            }
        }
        logFile.renameTo(File(parent, "$base-1.$ext"))
    }

    /** 刷新并等待写队列清空（测试用） */
    fun flushForTest() {
        val done = java.util.concurrent.CompletableFuture<Void>()
        writeExecutor.execute { done.complete(null) }
        done.get(5, java.util.concurrent.TimeUnit.SECONDS)
    }

    companion object {
        /** 单分卷上限 10MB */
        const val DEFAULT_MAX_FILE_BYTES = 10L * 1024 * 1024
        /** 最多 5 个分卷（总容量硬上限 50MB） */
        const val DEFAULT_MAX_FILES = 5

        private val defaultInstance = RunEventLogger(
            File(File(System.getProperty("user.home"), ".deploy-x"), "runs" + File.separator + "events.jsonl")
        )

        /** IDE 默认实例（~/.deploy-x/runs/events.jsonl） */
        fun getInstance(): RunEventLogger = defaultInstance

        /** 便捷发布：阶段事件同时写入运行日志（DeployService.publishStage 调用；logger 供测试注入） */
        fun fromStageEvent(event: TaskEvent, targetPath: String, backend: String? = null, attempts: Int? = null, logger: RunEventLogger = getInstance()) {
            logger.log(
                RunEvent(
                    runId = event.taskId,
                    targetRunId = "${event.taskId}:${event.serverId}",
                    serverId = event.serverId,
                    targetPath = targetPath,
                    stage = event.stage.historyKey,
                    status = event.status.name.lowercase(),
                    durationMs = event.durationMs,
                    bytesDone = event.bytesDone,
                    attempts = attempts,
                    backend = backend,
                    errorCode = event.errorCode
                )
            )
        }
    }
}
